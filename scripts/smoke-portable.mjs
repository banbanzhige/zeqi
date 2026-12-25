#!/usr/bin/env node
/**
 * 择栖 ZeQi Windows 便携分发包独立冒烟验收脚本（SOP 步骤 5 标准化入口）。
 *
 * 推荐用便携包自带 runtime/node/node.exe 执行，同时覆盖：
 *   1. 自带 runtime/jre + app/zeqi.jar + 脱敏模板库在独立端口与系统临时目录启动；
 *   2. 校验 /api/health（UP / ready / DESKTOP / 期望版本号）、/api/auth/status 与嵌入式前端首页；
 *   3. 若为全内置包（存在 runtime/chrome/chrome.exe），使用自带 runtime/node + runtime/patchright-driver
 *      拉起内置开源 Chromium 实测渲染工作台并核验 navigator.webdriver === false；
 *   4. 结束前自动回收 Java 子进程并清理临时目录，不写入仓库或用户真实数据目录。
 *
 * 用法：
 *   & "<便携包目录>\runtime\node\node.exe" scripts\smoke-portable.mjs --portable-dir "<便携包目录>" [--expected-version 1.2.8] [--port 19548]
 */

import { spawn } from 'node:child_process';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import os from 'node:os';
import path from 'node:path';

const require = createRequire(import.meta.url);

function parseArgs(argv) {
  const opts = {
    portableDir: '',
    templateDb: '',
    expectedVersion: '',
    port: 19548,
    timeoutSec: 45,
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--portable-dir' && argv[i + 1]) opts.portableDir = argv[++i];
    else if (a === '--template-db' && argv[i + 1]) opts.templateDb = argv[++i];
    else if (a === '--expected-version' && argv[i + 1]) opts.expectedVersion = argv[++i].replace(/^[vV]/, '');
    else if (a === '--port' && argv[i + 1]) opts.port = Number(argv[++i]);
    else if (a === '--timeout-sec' && argv[i + 1]) opts.timeoutSec = Number(argv[++i]);
  }
  if (!opts.portableDir) {
    throw new Error('缺少必需参数 --portable-dir <ZeQi-Portable-Full 目录>');
  }
  return opts;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const portableRoot = path.resolve(opts.portableDir);
  const jreJava = path.join(portableRoot, 'runtime', 'jre', 'bin', 'java.exe');
  const appJar = path.join(portableRoot, 'app', 'zeqi.jar');
  const runtimeDir = path.join(portableRoot, 'runtime');
  const chromeExe = path.join(runtimeDir, 'chrome', 'chrome.exe');
  const patchrightPkg = path.join(runtimeDir, 'patchright-driver', 'package');
  const templateDb = opts.templateDb
    ? path.resolve(opts.templateDb)
    : path.join(portableRoot, 'app', 'template', 'zeqi.db');

  for (const required of [jreJava, appJar, templateDb]) {
    if (!fs.existsSync(required)) {
      throw new Error(`便携包缺少必需文件: ${required}`);
    }
  }

  const baseUrl = `http://127.0.0.1:${opts.port}`;
  const tempRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'zeqi-portable-smoke-'));
  const dataDir = path.join(tempRoot, 'data');
  const dbDir = path.join(dataDir, 'db');
  const chromeProfile = path.join(tempRoot, 'chrome-profile');
  fs.mkdirSync(dbDir, { recursive: true });
  fs.copyFileSync(templateDb, path.join(dbDir, 'zeqi.db'));
  const dbUrl = `jdbc:sqlite:${path.join(dbDir, 'zeqi.db').replace(/\\/g, '/')}?busy_timeout=5000&journal_mode=WAL`;

  console.log(`[smoke] node=${process.execPath}`);
  console.log(`[smoke] portable=${portableRoot} port=${opts.port}`);

  const child = spawn(
    jreJava,
    [
      '-Dfile.encoding=UTF-8',
      `-Dserver.port=${opts.port}`,
      '-Dserver.address=127.0.0.1',
      '-Dzeqi.run-mode=desktop',
      '-Dzeqi.browser.auto-open-ui=false',
      `-Dzeqi.data-dir=${dataDir}`,
      `-Dzeqi.runtime-dir=${runtimeDir}`,
      `-Dspring.datasource.url=${dbUrl}`,
      '-jar',
      appJar,
    ],
    { stdio: ['ignore', 'pipe', 'pipe'] },
  );

  let tailLog = '';
  child.stdout.on('data', (d) => {
    tailLog = (tailLog + d.toString()).slice(-4000);
  });
  child.stderr.on('data', (d) => {
    tailLog = (tailLog + d.toString()).slice(-4000);
  });

  let context = null;
  try {
    let health = null;
    for (let i = 0; i < opts.timeoutSec; i++) {
      if (child.exitCode !== null) {
        throw new Error(`便携包后端进程提前退出 (code=${child.exitCode})\n${tailLog}`);
      }
      try {
        const res = await fetch(`${baseUrl}/api/health`);
        if (res.ok) {
          health = await res.json();
          break;
        }
      } catch {
        // 等待服务监听就绪
      }
      await sleep(1000);
    }
    if (!health) {
      throw new Error(`健康检查超时 (${opts.timeoutSec}s)\n${tailLog}`);
    }
    console.log('[smoke] health:', JSON.stringify(health));
    if (health.status !== 'UP' || !health.ready) {
      throw new Error(`健康检查状态异常: ${JSON.stringify(health)}`);
    }
    if (opts.expectedVersion && health.version !== opts.expectedVersion) {
      throw new Error(`版本号不匹配: expected=${opts.expectedVersion}, actual=${health.version}`);
    }

    const authRes = await fetch(`${baseUrl}/api/auth/status`);
    const authJson = await authRes.json();
    console.log('[smoke] auth:', authRes.status, JSON.stringify({
      success: authJson?.success,
      runMode: authJson?.data?.runMode,
      authenticated: authJson?.data?.authenticated,
    }));
    if (!authRes.ok || !authJson?.success) {
      throw new Error(`/api/auth/status 校验失败: status=${authRes.status}`);
    }

    const htmlRes = await fetch(`${baseUrl}/`);
    const htmlText = await htmlRes.text();
    console.log(`[smoke] frontend: status=${htmlRes.status} bytes=${htmlText.length}`);
    if (!htmlRes.ok || !htmlText.includes('择栖')) {
      throw new Error('嵌入式前端首页内容校验失败');
    }

    if (fs.existsSync(chromeExe)) {
      if (!fs.existsSync(patchrightPkg)) {
        throw new Error(`缺少内置 patchright-driver: ${patchrightPkg}`);
      }
      const patchright = require(patchrightPkg);
      context = await patchright.chromium.launchPersistentContext(chromeProfile, {
        executablePath: chromeExe,
        headless: true,
        viewport: { width: 1280, height: 800 },
        locale: 'zh-CN',
      });
      const page = context.pages()[0] || (await context.newPage());
      await page.goto(`${baseUrl}/`, { waitUntil: 'domcontentloaded', timeout: 25000 });
      await page.waitForTimeout(1200);
      const uiInfo = await page.evaluate(() => ({
        title: document.title,
        ua: navigator.userAgent,
        webdriver: navigator.webdriver,
        hasBrand: (document.body.innerText || '').includes('择栖'),
        bodyLen: (document.body.innerText || '').length,
      }));
      console.log('[smoke] chromium:', JSON.stringify(uiInfo));
      if (!uiInfo.hasBrand || uiInfo.bodyLen < 50 || uiInfo.webdriver !== false) {
        throw new Error(`内置开源 Chromium 渲染或指纹校验失败: ${JSON.stringify(uiInfo)}`);
      }
    } else {
      console.log('[smoke] chromium: 轻量版不含内置 Chromium，已跳过浏览器拉起校验');
    }

    console.log('PORTABLE_SMOKE_OK');
  } finally {
    if (context) {
      await context.close().catch(() => {});
    }
    if (child.exitCode === null && !child.killed) {
      const exited = new Promise((resolve) => child.once('exit', resolve));
      child.kill();
      await Promise.race([exited, sleep(4000)]);
    }
    for (let i = 0; i < 4; i++) {
      try {
        fs.rmSync(tempRoot, { recursive: true, force: true });
        break;
      } catch {
        await sleep(500);
      }
    }
  }
}

main().catch((err) => {
  console.error('[smoke] FAILED:', err?.message || err);
  process.exit(1);
});
