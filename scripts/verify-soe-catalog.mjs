#!/usr/bin/env node
/**
 * 择栖（ZeQi）央国企内置官方源目录体检脚本（发版前 / 日常维护一键验活）。
 * 用法：node scripts/verify-soe-catalog.mjs
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const catalogPath = path.resolve(__dirname, '../src/main/resources/soe/soe-source-catalog.json');
const catalog = JSON.parse(fs.readFileSync(catalogPath, 'utf8'));
const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36';

async function fetchCheck(url, options = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 12000);
  try {
    const res = await fetch(url, {
      ...options,
      redirect: 'follow',
      signal: controller.signal,
      headers: { 'User-Agent': UA, 'Accept-Language': 'zh-CN,zh;q=0.9', ...(options.headers || {}) },
    });
    const text = await res.text();
    return { ok: true, status: res.status, text };
  } catch (e) {
    return { ok: false, error: e.message };
  } finally {
    clearTimeout(timer);
  }
}

let pass = 0;
let warn = 0;
let fail = 0;

console.log(`开始校验央国企内置目录 v${catalog.catalogVersion}（共 ${catalog.sources.length} 个数据源）...\n`);

async function checkSource(src) {
  let result;
  if (src.engine === 'IGUOPIN') {
    const r = await fetchCheck('https://gp-api.iguopin.com/api/jobs/v1/list', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json;charset=UTF-8', Device: 'pc', Subsite: 'cujiuye', Version: '5.0.0' },
      body: JSON.stringify({ page: 1, page_size: 1, keyword: '' }),
    });
    const j = r.ok && r.status === 200 ? JSON.parse(r.text) : null;
    result = j?.code === 200 ? { state: 'PASS', info: `total=${j.data?.total}` } : { state: 'FAIL', info: r.error || `HTTP ${r.status}` };
  } else if (src.engine === 'NCSS_24365') {
    const r = await fetchCheck('https://www.ncss.cn/student/jobs/jobslist/ajax/?offset=1&limit=1', {
      headers: { Referer: 'https://www.ncss.cn/student/jobs/index.html', 'X-Requested-With': 'XMLHttpRequest' },
    });
    const j = r.ok && r.status === 200 ? JSON.parse(r.text) : null;
    result = j?.flag ? { state: 'PASS', info: `sample=${j.data?.list?.[0]?.recName || 'ok'}` } : { state: 'FAIL', info: r.error || `HTTP ${r.status}` };
  } else if (src.engine === 'BEISEN_ZHIYE') {
    const r = await fetchCheck(`https://${src.tenant}.zhiye.com/api/Jobad/GetJobAdPageList`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json;charset=UTF-8' },
      body: JSON.stringify({ PageIndex: 0, PageSize: 1, KeyWords: '', SpecialType: 0, PortalId: '' }),
    });
    const j = r.ok && r.status === 200 ? JSON.parse(r.text) : null;
    if (j?.Code === 200) {
      result = j.Count > 0 ? { state: 'PASS', info: `Count=${j.Count}` } : { state: 'WARN', info: 'Count=0（当前暂无在招）' };
    } else {
      result = { state: 'FAIL', info: r.error || `HTTP ${r.status}` };
    }
  } else if (src.engine === 'DAYEE_WECRUIT') {
    const r = await fetchCheck(`https://wecruit.hotjob.cn/wecruit/positionInfo/listPosition/${src.tenant}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json;charset=UTF-8' },
      body: JSON.stringify({ curPage: 1, pageSize: 1, recruitType: '' }),
    });
    const j = r.ok && r.status === 200 ? JSON.parse(r.text) : null;
    const data = j?.data ?? j?.result ?? j;
    const items = ['pageData', 'list', 'rows', 'records', 'positions'].map((key) => data?.[key]).find(Array.isArray);
    const total = data?.totalCount ?? data?.total;
    if (j && [0, 200].includes(Number(j.code ?? 0)) && j.success !== false && (items || Number(total) === 0)) {
      const count = total ?? items.length;
      result = { state: count > 0 ? 'PASS' : 'WARN', info: `total=${count}` };
    } else {
      result = { state: 'FAIL', info: r.error || (j ? '业务错误或缺少岗位列表' : `HTTP ${r.status}`) };
    }
  } else if (src.engine === 'HTML_NOTICE') {
    const r = await fetchCheck(src.listUrl || src.homeUrl);
    const isRuishu = Boolean(r.text?.includes('$_ts'));
    const isHuaweiWaf = Boolean(r.text?.includes('HuaweiCloudWAF') && r.text?.includes('Please Enable JavaScript'));
    if (r.ok && r.status === 200 && !isRuishu && !isHuaweiWaf) {
      result = { state: 'PASS', info: `HTML len=${r.text.length}` };
    } else {
      const wafTag = isRuishu ? ' (Ruishu WAF)' : (isHuaweiWaf ? ' (HuaweiCloudWAF)' : '');
      result = { state: 'FAIL', info: r.error || `HTTP ${r.status}${wafTag}` };
    }
  } else {
    result = { state: 'WARN', info: `未知引擎 ${src.engine}` };
  }

  return result;
}

for (const src of catalog.sources) {
  let result;
  try {
    result = await checkSource(src);
  } catch (error) {
    result = { state: 'FAIL', info: `响应解析失败：${error.message}` };
  }
  if (result.state === 'PASS') pass++;
  else if (result.state === 'WARN') warn++;
  else fail++;
  console.log(`[${result.state}] ${src.id.padEnd(22)} | ${src.name} | ${result.info}`);
}

console.log(`\n校验汇总：PASS=${pass} | WARN=${warn} | FAIL=${fail}`);
if (fail > 0) process.exit(1);
