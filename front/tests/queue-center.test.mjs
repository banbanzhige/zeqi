import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { test } from 'node:test'
import path from 'node:path'
import { stat } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../out', import.meta.url))
const origin = 'http://zeqi.test'
const executablePath = process.env.ZEQI_TEST_CHROMIUM

// 使用构建后的静态资源。所有请求由当前浏览器上下文拦截，禁止访问真实招聘服务。
test('任务中心七平台计划、切页、断线、隐私、停止、移出和核对', { skip: !executablePath }, async t => {
  const { chromium } = createRequire(import.meta.url)('../../build/patchright-driver/package')
  const browser = await chromium.launch({ executablePath, headless: true })
  t.after(() => browser.close())
  const context = await browser.newContext({ viewport: { width: 1400, height: 950 } })
  await context.addInitScript(() => {
    window.closeDecisions = []
    document.addEventListener('zeqi-test-exit', () => {
      const root = document.documentElement
      window.__zeqiRequestClosePrompt(root.dataset.exitId, root.dataset.tray === 'yes')
    })
    window.__TAURI__ = { core: { invoke: async (cmd, args) => {
      if (cmd === 'perform_window_close') {
        window.closeDecisions.push(args)
        document.documentElement.dataset.closeDecisions = JSON.stringify(window.closeDecisions)
      }
      return cmd === 'get_close_behavior' ? 'exit' : null
    } } }
  })
  const page = await context.newPage()
  page.setDefaultTimeout(7000)
  const errors = []
  const writes = []
  const nativeDialogs = []
  page.on('pageerror', e => errors.push(e.message))
  page.on('dialog', async d => {
    nativeDialogs.push(d.message())
    await d.dismiss()
  })
  const platforms = ['boss', 'zhilian', 'liepin', 'job51', 'wpin', 'gxrc', 'soe']
  const ids = platforms.map((platform, index) => ({
    platform, snapshot: {
      isRunning: index === 5, runId: index === 5 ? 'scan-gxrc-001' : null,
      currentTriggerSource: 'MANUAL', currentProgressMessage: '模拟岗位方向',
      currentActiveTrackId: index === 5 ? 42 : null, currentActiveTrackName: index === 5 ? '活动策划' : null,
      currentActiveTrackIndex: index === 5 ? 1 : null, currentTotalActiveTracks: index === 5 ? 2 : null,
      recentRuns: [{ finishedAt: '2026-12-20 10:30:00', status: 'COMPLETED', summaryMessage: '采集结束', scannedCount: 8, newJobCount: 3 }],
    },
  }))
  const plans = Object.fromEntries(platforms.map((platform, index) => [platform, {
    platform, enabled: index !== 3, intervalMinutes: 60, activeHours: index === 0 ? '9：00～21：00' : '09:00-21:00', minMinutes: 10, maxMinutes: 360,
  }]))
  const items = ['SENDING', 'PENDING', 'PENDING'].map((status, i) => ({
    platform: 'boss', jobId: i + 1, requestId: 'request-' + i, runId: 'run-101', itemId: 'item-' + i,
    jobName: '模拟岗位' + i, jobKey: 'key' + i, status, updatedAt: '2026-12-20T02:00:00Z',
  }))
  const issue = { ...items[0], jobId: 99, itemId: 'review-99', status: 'UNCONFIRMED', sequence: 99 }
  const batch = { platform: 'boss', runId: 'run-101', state: 'RUNNING', total: 3, processed: 0, items }
  const snapshot = {
    success: true, version: 1, instanceId: 'sample', zoneId: 'Asia/Shanghai', plans, activities: ids,
    deliveries: [{ platform: 'boss', snapshot: batch }], coordinator: { browserUsed: 1, browserCapacity: 1 },
    notifications: { digest: { revision: 4, enabled: false, globalEnabled: true, subscribed: true, times: ['08:30'],
      recent: [{ id: 7, status: 'SENT', eventType: 'DAILY_DIGEST', channelType: 'EMAIL_SMTP', createdAt: '2026-12-20 08:30' }] } },
    latestDeliveries: [issue, ...items], issues: [issue], pendingCount: { runningTasks: 2, needsAction: 1 },
  }
  const failedAiTasks = [
    {
      id: 701, platform: 'boss', trackId: 42, jobName: '活动运营经理', companyName: '星海文化',
      status: 'FAILED', taskSource: 'MANUAL', errorMessage: 'AI 接口限流或余额不足，请稍后重试或检查账户额度',
    },
    {
      id: 702, platform: 'zhilian', trackId: 43, jobName: '产品经理', companyName: '云舟科技',
      status: 'FAILED', taskSource: 'AUTO', errorMessage: 'AI 接口密钥无效或无权限，请检查 API Key',
    },
  ]
  let reconnects = 0
  await context.route('**/*', async route => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.origin !== origin) return route.abort()
    const endpoint = url.pathname
    if (!endpoint.startsWith('/api/')) {
      const name = endpoint === '/' ? '/index.html' : path.extname(endpoint) ? endpoint : endpoint + '.html'
      const filename = path.resolve(root, '.' + name)
      if (!filename.startsWith(root + path.sep)) return route.abort()
      const file = await stat(filename).catch(() => null)
      return file?.isFile() ? route.fulfill({ path: filename }) : route.fulfill({ status: 404 })
    }
    if (endpoint === '/api/auth/status') return route.fulfill({ json: { success: true, data: { lockEnabled: false, authenticated: true, runMode: 'DESKTOP' } } })
    if (endpoint === '/api/config/disclaimer') return route.fulfill({ json: { success: true, data: { accepted: true } } })
    if (endpoint === '/api/tracks') return route.fulfill({ json: {
      success: true, tracks: [{ id: 42, name: '活动策划' }, { id: 43, name: '产品运营' }],
    } })
    if (endpoint === '/api/scoring/analysis/policy') return route.fulfill({ json: {
      success: true, configured: true, policy: { dailyLimit: 20, todayQuotaUsed: 3 },
    } })
    if (endpoint === '/api/queue-center/analysis/selected' && request.method() === 'POST') {
      const body = request.postDataJSON()
      writes.push({ endpoint, body })
      return route.fulfill({ json: { success: true, changed: body.ids.length, skipped: {} } })
    }
    if (endpoint === '/api/queue-center/stream') {
      reconnects++
      // 主动结束连接，下一次由共享的退避客户端恢复。
      return route.fulfill({
        contentType: 'text/event-stream',
        body: 'event: snapshot\ndata: ' + JSON.stringify(snapshot) + '\n\n'
          + 'event: ai-snapshot\ndata: ' + JSON.stringify({ tasks: failedAiTasks }) + '\n\n',
      })
    }
    if (endpoint.endsWith('/stream')) return route.fulfill({ status: 204 })
    if (endpoint === '/api/queue-center/overview') return route.fulfill({ json: snapshot })
    if (endpoint.endsWith('/digest/preview')) return route.fulfill({ json: { success: true, hasContent: true, newJobs: 8, highScores: 1, changes: 0, alerts: 0 } })
    if (endpoint.endsWith('/auto-sync/config') && request.method() === 'GET') return route.fulfill({ json: {
      success: true, config: { periodicEnabled: true, intervalMinutes: 30, activeHours: '09:00-21:00' },
    } })
    if (request.method() !== 'GET') {
      const body = request.postData() ? request.postDataJSON() : null
      writes.push({ endpoint, body })
      if (endpoint.startsWith('/api/queue-center/plans/') && request.method() === 'PUT') Object.assign(plans[endpoint.split('/').at(-1)], body)
      if (endpoint.endsWith('/digest')) Object.assign(snapshot.notifications.digest, body, { revision: 5 })
      if (endpoint.endsWith('/items/item-2')) items[2].status = 'SKIPPED'
      if (endpoint.endsWith('/scan-gxrc-001/stop')) ids[5].snapshot.stopping = true
      if (endpoint.endsWith('/review-99/review')) {
        snapshot.issues = []
        issue.status = 'SKIPPED'
        snapshot.pendingCount.needsAction = 0
      }
      snapshot.version++
    }
    return route.fulfill({ json: { success: true, items: [], tasks: [] } })
  })
  await page.goto(origin + '/queues')
  await page.getByRole('button', { name: '停止本轮', exact: true }).click()
  const byButton = name => page.getByRole('button', { name, exact: true })
  const checkTrackPrivacy = async scope => {
    const track = scope.getByText('活动策划', { exact: true })
    await track.waitFor()
    await scope.getByText('1/2 方向', { exact: true }).waitFor()
    await page.keyboard.press('Alt+p')
    await page.waitForFunction(() => document.documentElement.classList.contains('privacy-mode'))
    assert.notEqual(await track.evaluate(el => getComputedStyle(el).filter), 'none')
    assert.notEqual(await scope.getByText('模拟岗位方向', { exact: true }).evaluate(el => getComputedStyle(el).filter), 'none')
    assert.notEqual(await scope.getByText('模拟岗位1', { exact: true }).evaluate(el => getComputedStyle(el).filter), 'none')
    await page.keyboard.press('Alt+p')
    await page.waitForFunction(() => !document.documentElement.classList.contains('privacy-mode'))
  }
  await byButton('核对结果').waitFor()
  assert.equal(await page.getByRole('complementary', { name: '后台任务' }).count(), 0)
  await checkTrackPrivacy(page)
  await byButton('移出').last().click()
  await page.waitForFunction(() => document.querySelectorAll('ol li button').length === 1)
  const firstConnectionCount = reconnects
  await page.waitForRequest(request => request.url().endsWith('/queue-center/stream'))
  await page.waitForTimeout(100)
  assert.ok(reconnects > firstConnectionCount)
  await page.goto(origin + '/notifications')
  const capsule = page.getByRole('complementary', { name: '后台任务' })
  await capsule.getByRole('button').first().click()
  await capsule.getByText('广西人才 · 采集', { exact: true }).waitFor()
  await checkTrackPrivacy(capsule)
  await byButton('停止后续').click()
  await page.goto(origin + '/queues')
  await byButton('核对结果').click()
  await byButton('确认未投').click()
  await byButton('核对结果').waitFor({ state: 'detached' })
  await byButton('定时计划').click()
  assert.equal(await byButton('调整').count(), 7)
  for (const [index, key] of platforms.entries()) {
    await byButton('调整').nth(index).click()
    if (index === 0) {
      assert.equal(await page.getByLabel('开始时间').inputValue(), '09:00')
      const end = page.getByLabel('结束时间')
      assert.equal(await end.inputValue(), '21:00')
      await end.fill('09:00')
      await page.getByText(/开始时间和结束时间不能相同/).waitFor()
      assert.equal(await byButton('保存调整').isDisabled(), true)
      await end.fill('21:00')
    }
    await page.getByLabel('巡检间隔（分钟）').fill(String(90 + index))
    await byButton('保存调整').click()
    await page.getByText('每 ' + (90 + index) + ' 分钟', { exact: true }).waitFor()
    assert.equal(plans[key].enabled, index !== 3)
    assert.deepEqual(writes.find(x => x.endpoint.endsWith('/plans/' + key)).body,
      { intervalMinutes: 90 + index, activeHours: '09:00-21:00' })
  }
  await byButton('预览简报').click()
  await page.getByText(/新岗位 8 个.*未发送/).waitFor()
  await byButton('调整时间').click()
  await page.getByLabel('第一次').fill('18:35')
  await byButton('保存简报时间').click()
  await page.getByText('18:35', { exact: false }).first().waitFor()
  assert.deepEqual(writes.find(x => x.endpoint.endsWith('/digest')).body, { revision: 4, times: ['18:35'] })
  await byButton('配置自动拉取策略').click()
  await page.getByText('自动只读拉取策略').waitFor()
  await byButton('配置自动拉取策略').click()
  await byButton('执行记录').click()
  assert.equal(await page.locator('a[href*="logId=7"]').count(), 1)
  await page.getByText('采集结束').first().waitFor()
  await page.getByText('AI 接口限流或余额不足，请稍后重试或检查账户额度').waitFor()
  const trackOptions = await page.getByLabel('按求职方向筛选研判').locator('option').allTextContents()
  assert.ok(trackOptions.some(text => text.includes('活动策划')), '方向筛选应显示真实方向名称而非数字编号')
  assert.ok(trackOptions.some(text => text.includes('产品运营')), '方向筛选应显示真实方向名称而非数字编号')
  await page.getByLabel('选择研判任务 701').check()
  await byButton('重试所选（1）').click()
  const confirmModal = page.locator('dialog[open]')
  await confirmModal.waitFor()
  await confirmModal.getByRole('button', { name: '确认重试', exact: true }).click()
  await confirmModal.waitFor({ state: 'detached' })
  await page.getByText('已重新加入 1 项').waitFor()
  assert.ok(writes.some(w => w.endpoint === '/api/queue-center/analysis/selected' && w.body.action === 'RETRY'))
  assert.deepEqual(nativeDialogs, [], '不应使用原生 window.confirm 阻塞弹窗')
  await byButton('运行概况').click()
  // 新增插件尚无前端工作台，仍可展示采集状态，不应串到默认平台或编造方向进度。
  ids.push({ platform: 'demo-eight', snapshot: {
    isRunning: true, currentTriggerSource: 'SCHEDULED', currentProgressMessage: '正在读取公开列表',
    currentActiveTrackName: '公共服务', currentActiveTrackIndex: 0, currentTotalActiveTracks: 2,
  } })
  snapshot.pendingCount.runningTasks++
  snapshot.version++
  await byButton('刷新').click()
  await page.getByText('公共服务', { exact: true }).waitFor()
  assert.equal(await page.getByText('demo-eight', { exact: true }).evaluate(el => el.closest('a') === null), true)
  assert.equal(await page.getByText('0/2 方向', { exact: true }).count(), 0)
  await page.setViewportSize({ width: 768, height: 900 })
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true)
  await page.waitForTimeout(300)
  assert.ok(writes.some(w => w.endpoint.endsWith('/batch-deliver/stop') && w.body.runId === 'run-101'))
  assert.ok(writes.some(w => w.endpoint.endsWith('/runs/run-101/items/item-2')))
  assert.ok(writes.some(w => w.endpoint.endsWith('/plans/gxrc/runs/scan-gxrc-001/stop')))
  assert.ok(!writes.some(w => w.endpoint.endsWith('/enqueue') || w.endpoint.endsWith('/deliver')))
  assert.ok(reconnects >= 2)
  const openExit = (id, tray) => page.evaluate(([exitId, trayAvailable]) => {
    document.documentElement.dataset.exitId = exitId
    document.documentElement.dataset.tray = trayAvailable ? 'yes' : 'no'
    document.dispatchEvent(new Event('zeqi-test-exit'))
  }, [id, tray])
  await openExit('exit-A', true)
  await byButton('继续后台运行').click()
  await page.getByRole('dialog').waitFor({ state: 'detached' })
  await openExit('exit-B', false)
  assert.equal(await byButton('继续后台运行').count(), 0)
  await byButton('取消退出').click()
  await page.getByRole('dialog').waitFor({ state: 'detached' })
  await openExit('exit-C', false)
  await byButton('停止后续并安全退出').click()
  await page.getByText('正在安全退出', { exact: true }).waitFor()
  assert.deepEqual(await page.evaluate(() => JSON.parse(document.documentElement.dataset.closeDecisions)), [
    { action: 'tray', remember: false, exitId: 'exit-A' },
    { action: 'cancel', remember: false, exitId: 'exit-B' },
    { action: 'stop_exit', remember: false, exitId: 'exit-C' },
  ])

  // 四套正式主题都走一遍刷新后的任务中心。用 localStorage 驱动 next-themes，
  // 不依赖主题菜单当前是否展开，避免把主题走查变成另一个交互脚本。
  for (const theme of ['celadon', 'whale', 'light', 'dark']) {
    await page.evaluate(themeName => localStorage.setItem('zeqi-theme-v1', themeName), theme)
    await page.reload()
    await page.waitForFunction(themeName => document.documentElement.classList.contains(themeName), theme)
    assert.equal(await page.locator('body').count(), 1)
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true,
      `${theme} 主题在窄屏产生横向溢出`)
    await page.keyboard.press('Alt+p')
    await page.waitForFunction(() => document.documentElement.classList.contains('privacy-mode'))
    assert.equal(await page.locator('.privacy-mask').count() > 0, true, `${theme} 主题没有隐私遮蔽节点`)
    await page.keyboard.press('Alt+p')
    await page.waitForFunction(() => !document.documentElement.classList.contains('privacy-mode'))
  }
  assert.deepEqual(errors, [])
})
