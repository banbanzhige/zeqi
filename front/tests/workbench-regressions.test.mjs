import assert from 'node:assert/strict'
import { stat } from 'node:fs/promises'
import { createRequire } from 'node:module'
import path from 'node:path'
import { after, before, describe, test } from 'node:test'
import { fileURLToPath } from 'node:url'

const chromiumPath = process.env.ZEQI_TEST_CHROMIUM
const staticRoot = fileURLToPath(new URL('../../src/main/resources/dist', import.meta.url))
const origin = 'http://zeqi.test'

// Requires a copied frontend build and the existing Gradle Patchright driver.
describe('Workbench regressions in the embedded frontend', {
  skip: !chromiumPath && 'Set ZEQI_TEST_CHROMIUM to a local Chromium executable',
}, () => {
  let browser

  before(async () => {
    await stat(path.join(staticRoot, 'index.html'))
    const require = createRequire(import.meta.url)
    const { chromium } = require('../../build/patchright-driver/package')
    browser = await chromium.launch({ executablePath: chromiumPath, headless: true })
  })

  after(async () => {
    await browser?.close()
  })

  const defaultAuthStatus = {
    runMode: 'DESKTOP',
    lockEnabled: false,
    lockRequired: false,
    authDisabledByEnv: false,
    passwordConfigured: false,
    setupRequired: false,
    authenticated: true,
    canDisableInUi: false,
    minPasswordLength: 8,
    maxPasswordLength: 64,
    sessionTtlDays: 7,
    activeSessionCount: 0,
    lockFileName: 'auth-lock.json',
    resetFileName: 'reset-password.txt',
    configCorrupted: false,
    setupTokenRequired: false,
    setupTokenFileName: 'setup-token.txt',
  }

  async function openContext(t, api, authStatus = defaultAuthStatus) {
    const context = await browser.newContext()
    t.after(() => context.close())
    await context.route('**/*', async (route) => {
      const request = route.request()
      const url = new URL(request.url())
      if (url.origin !== origin) return route.abort()
      if (url.pathname.startsWith('/api/')) {
        if (url.pathname.endsWith('/stream')) return route.fulfill({ status: 204 })
        if (url.pathname === '/api/config/disclaimer') {
          return route.fulfill({ json: { success: true, data: { accepted: true } } })
        }
        if (url.pathname === '/api/auth/status') {
          return route.fulfill({ json: { success: true, data: authStatus } })
        }
        const custom = await api?.(url.pathname, request)
        if (custom?.__raw) return route.fulfill(custom.response)
        return route.fulfill({ json: custom ?? { success: true, items: [], tasks: [] } })
      }

      const name = url.pathname === '/' ? '/index.html'
        : path.extname(url.pathname) ? url.pathname : `${url.pathname}.html`
      const filename = path.resolve(staticRoot, `.${name}`)
      if (!filename.startsWith(staticRoot + path.sep)) return route.abort()
      const file = await stat(filename).catch(() => null)
      return file?.isFile() ? route.fulfill({ path: filename }) : route.fulfill({ status: 404 })
    })
    return context
  }

  async function openPage(t, routePath, api, authStatus = defaultAuthStatus) {
    const context = await openContext(t, api, authStatus)
    const page = await context.newPage()
    page.setDefaultTimeout(10_000)
    await page.goto(origin + routePath)
    return page
  }

  function resumeApi(aiConfigured) {
    const local = {
      id: 1, title: '本地测试母版', active: true, resumeKind: 'MASTER',
      fileExt: 'md', fileSize: 1024, maskedCount: 0, structuredMarkdownLength: 12,
    }
    const online = { id: 2, title: '平台测试简历', resumeKind: 'MASTER', fileExt: 'md', platformSyncSource: 'boss' }
    return (endpoint) => {
      if (endpoint === '/api/resumes') {
        return { success: true, resumes: [local, online], activeResumeId: 1, aiConfigured }
      }
      if (endpoint === '/api/resumes/1') {
        return { success: true, resume: local, sanitizedText: '用于回归测试的简历正文' }
      }
      return { success: false }
    }
  }

  test('both 0-Key resume actions explicitly disable AI', async (t) => {
    const page = await openPage(t, '/resumes', resumeApi(false))
    await page.getByRole('tab', { name: '在线体检与首屏优化' }).click()
    const [compare] = await Promise.all([
      page.waitForRequest((request) => request.url().endsWith('/api/resumes/compare-online')),
      page.getByRole('button', { name: '开始一致性体检（0-Key）', exact: true }).click(),
    ])
    assert.equal(compare.postDataJSON().useAi, false)

    await page.getByRole('tab', { name: 'HR 首屏「个人优势」' }).click()
    const [advantage] = await Promise.all([
      page.waitForRequest((request) => request.url().endsWith('/api/resumes/1/optimize-advantage')),
      page.getByRole('button', { name: '诊断并生成个人优势（0-Key）', exact: true }).click(),
    ])
    assert.equal(advantage.postDataJSON().useAi, false)
  })

  test('简历中心保留被拒绝的开场白，收到对应岗位的受理凭据后才关闭', async (t) => {
    const draft = '您好，想了解活动策划岗位。'
    const resume = {
      id: 78, title: '模拟优化稿', resumeKind: 'TAILORED', targetPlatform: 'boss',
      targetJobId: 42, targetJobTitle: '活动策划', targetTrackId: 3, summaryText: draft,
    }
    const selection = { resumeId: 78, trackId: 3, source: 'JOB_TAILORED', imageSha256: null }
    const requests = []
    let release
    const waiting = new Promise(resolve => { release = resolve })
    const page = await openPage(t, '/resumes?resumeId=78', async (endpoint, request) => {
      if (endpoint === '/api/resumes') return { success: true, resumes: [resume] }
      if (endpoint === '/api/resumes/78') return { success: true, resume, sanitizedText: '活动策划经历' }
      if (endpoint === '/api/boss/config/resume-preview') return { ...selection, selection, hasImage: false }
      if (endpoint !== '/api/scoring/boss/batch-deliver/enqueue') return { success: false }
      const payload = request.postDataJSON()
      requests.push(payload)
      if (requests.length === 1) {
        await waiting
        return { __raw: true, response: { status: 409, json: { success: false, message: '岗位已变化，请核对' } } }
      }
      return { success: true, receipt: {
        requestId: payload.requestId, jobId: 42, platform: 'boss', itemId: 'item-42', runId: 'run-42',
      } }
    })
    await page.getByRole('tab', { name: /定制简历与打招呼/ }).click()
    await page.getByRole('button', { name: '立即去 Boss 打招呼' }).click()
    const modal = page.getByRole('dialog', { name: '发送打招呼前确认' })
    const confirm = modal.getByRole('button', { name: '确认并发送打招呼' })
    await confirm.click()
    try {
      await modal.getByText('正在确认是否加入队列，请稍候').waitFor()
      assert.equal(await modal.getByRole('button', { name: /正在确认是否加入/ }).isDisabled(), true)
    } finally { release() }
    await modal.getByText('岗位已变化，请核对').waitFor()
    assert.equal(await modal.locator('textarea').inputValue(), draft)
    await confirm.click()
    await modal.waitFor({ state: 'detached' })
    await page.getByText(/已加入 Boss 打招呼队列/).waitFor()
    assert.equal(requests.length, 2)
    assert.deepEqual(requests[1].items[0].expectedResume, selection)
    assert.equal(requests[1].items[0].customGreeting, draft)
    assert.equal(requests[1].items[0].trackId, 3)
    assert.equal(requests[1].items[0].jobId, 42)
  })

  test('holding Enter only opens the AI confirmation', async (t) => {
    const page = await openPage(t, '/resumes', resumeApi(true))
    await page.getByRole('tab', { name: '在线体检与首屏优化' }).click()
    await page.getByRole('button', { name: '开始一致性体检（AI 增强）', exact: true }).focus()
    await page.keyboard.down('Enter')
    const dialog = page.getByRole('dialog', { name: '确认发起 AI 简历一致性体检？' })
    await dialog.waitFor()
    assert.equal(await dialog.getByRole('button', { name: '取消', exact: true })
      .evaluate((button) => document.activeElement === button), true)
    await page.keyboard.down('Enter')
    await page.keyboard.up('Enter')
    assert.equal(await dialog.isVisible(), true)

    const [request] = await Promise.all([
      page.waitForRequest((incoming) => incoming.url().endsWith('/api/resumes/compare-online')),
      dialog.getByRole('button', { name: '确认体检', exact: true }).click(),
    ])
    assert.equal(request.postDataJSON().useAi, true)
  })

  function collectionApi({ platform = 'boss', removed = false, beforeWeightSave, beforeBindingsResponse } = {}) {
    const tracks = ['数据方向', '运营方向', '研究方向'].map((name, index) => ({
      id: index + 1, name, enabled: true, isDefault: index === 0, colorTag: 'celadon',
      priority: 100, quotaWeight: 1, platforms: index < 2 ? [platform] : [], searchKeywords: [name],
      matchedJobCount: 0, sGradeCount: 0, aGradeCount: 0,
    }))
    let bound = tracks.slice(0, 2)
    const expectations = removed ? [{
      id: 1, platform, expectId: 'removed-test', expectLabel: '数据方向',
      enabled: false, removedOnPlatform: true, trackId: 1,
    }] : []
    return async (endpoint, request) => {
      if (endpoint === `/api/${platform}/config`) return { success: true, config: { enableKeywordSearch: 1 }, options: {} }
      if (endpoint === `/api/tracks/platform/${platform}`) return { success: true, tracks, boundTracks: bound }
      if (endpoint === `/api/platforms/${platform}/expectations`) {
        return { success: true, supported: true, expectations }
      }
      if (endpoint === `/api/tracks/platform/${platform}/bindings`) {
        const { trackIds } = request.postDataJSON()
        bound = tracks.filter((track) => trackIds.includes(track.id))
        const snapshot = structuredClone({ success: true, tracks, boundTracks: bound })
        await beforeBindingsResponse?.()
        return snapshot
      }
      if (endpoint === '/api/tracks/1' && request.method() === 'PUT') {
        await beforeWeightSave?.()
        tracks[0].quotaWeight = request.postDataJSON().quotaWeight
        return { success: true, track: tracks[0] }
      }
    }
  }

  const openQuota = (page) => page.getByRole('button', { name: '分配比重', exact: true }).click()
  const weight = (page, pressed) => page.getByRole('button', { name: '设置 数据方向 的采集比重为 3 倍', pressed })

  async function saveWeight(page) {
    const [response] = await Promise.all([
      page.waitForResponse((result) => result.url().endsWith('/api/tracks/1') && result.request().method() === 'PUT'),
      weight(page, false).click(),
    ])
    assert.equal((await response.json()).track.quotaWeight, 3)
  }

  test('the BOSS quota selection survives leaving and reopening configuration', async (t) => {
    const page = await openPage(t, '/boss?tab=config', collectionApi())
    await openQuota(page)
    await saveWeight(page)
    await page.getByRole('tab', { name: '岗位列表', exact: true }).click()
    await page.getByRole('tab', { name: '平台配置', exact: true }).click()
    await openQuota(page)
    await weight(page, true).waitFor()
  })

  test('a removed platform expectation keeps editable keyword collection controls', async (t) => {
    const page = await openPage(t, '/boss?tab=config', collectionApi({ removed: true }))
    await page.getByText(/已在Boss直聘删除/).waitFor()
    await page.getByRole('switch', { name: '启用或停用 数据方向 采集', checked: true }).waitFor()
    await openQuota(page)
    await saveWeight(page)
    await weight(page, true).waitFor()
  })

  test('a late bindings response cannot roll back a confirmed quota weight', async (t) => {
    let finishWeight
    let finishBindings
    let reportBindingsRead
    const weightCanFinish = new Promise((resolve) => { finishWeight = resolve })
    const bindingsCanFinish = new Promise((resolve) => { finishBindings = resolve })
    const bindingsRead = new Promise((resolve) => { reportBindingsRead = resolve })
    t.after(() => { finishWeight(); finishBindings() })

    const page = await openPage(t, '/liepin?tab=config', collectionApi({
      platform: 'liepin',
      beforeWeightSave: () => weightCanFinish,
      beforeBindingsResponse: () => {
        reportBindingsRead()
        return bindingsCanFinish
      },
    }))
    await openQuota(page)
    await Promise.all([
      page.waitForRequest((request) => request.url().endsWith('/api/tracks/1')),
      weight(page, false).click(),
    ])
    await page.getByRole('tab', { name: '岗位列表', exact: true }).click()
    await page.getByRole('tab', { name: '平台配置', exact: true }).click()
    await page.getByRole('button', { name: /1 个未启用方向/ }).click()
    await page.getByRole('switch', { name: '启用或停用 研究方向 采集', checked: false }).click()
    await bindingsRead

    const weightSaved = page.waitForResponse((response) => response.url().endsWith('/api/tracks/1'))
    finishWeight()
    await weightSaved
    await openQuota(page)
    await weight(page, true).waitFor()
    finishBindings()
    await page.getByRole('switch', { name: '启用或停用 研究方向 采集', checked: true }).waitFor()
    await weight(page, true).waitFor()
  })

  test('auth lock hides all tabs immediately during pending logout/500 and discards stale status responses', async (t) => {
    let releaseLogout
    let logoutFail = true
    let delayNextStatus = false
    let releaseDelayedStatus
    let delayedStatusStarted
    const delayedStatusInFlight = new Promise((resolve) => { delayedStatusStarted = resolve })
    const lockedDesktopAuth = {
      ...defaultAuthStatus,
      lockEnabled: true,
      passwordConfigured: true,
      authenticated: true,
      canDisableInUi: true,
      activeSessionCount: 1,
    }
    const context = await browser.newContext()
    t.after(() => context.close())
    await context.route('**/*', async (route) => {
      const request = route.request()
      const url = new URL(request.url())
      if (url.origin !== origin) return route.abort()
      if (url.pathname.startsWith('/api/')) {
        if (url.pathname.endsWith('/stream')) return route.fulfill({ status: 204 })
        if (url.pathname === '/api/config/disclaimer') {
          return route.fulfill({ json: { success: true, data: { accepted: true } } })
        }
        if (url.pathname === '/api/auth/status') {
          if (delayNextStatus) {
            delayNextStatus = false
            delayedStatusStarted()
            await new Promise((resolve) => { releaseDelayedStatus = resolve })
          }
          return route.fulfill({ json: { success: true, data: lockedDesktopAuth } })
        }
        if (url.pathname === '/api/auth/logout') {
          await new Promise((resolve) => { releaseLogout = resolve })
          if (logoutFail) {
            return route.fulfill({ status: 500, json: { success: false, message: '模拟服务端 500' } })
          }
          return route.fulfill({ json: { success: true, message: '已锁定工作台' } })
        }
        if (url.pathname === '/api/resumes') {
          return route.fulfill({ json: { success: true, resumes: [], activeResumeId: null, aiConfigured: false } })
        }
        return route.fulfill({ json: { success: true, data: {} } })
      }
      const name = url.pathname === '/' ? '/index.html'
        : path.extname(url.pathname) ? url.pathname : `${url.pathname}.html`
      const filename = path.resolve(staticRoot, `.${name}`)
      if (!filename.startsWith(staticRoot + path.sep)) return route.abort()
      const file = await stat(filename).catch(() => null)
      return file?.isFile() ? route.fulfill({ path: filename }) : route.fulfill({ status: 404 })
    })

    const page1 = await context.newPage()
    const page2 = await context.newPage()
    page1.setDefaultTimeout(10_000)
    page2.setDefaultTimeout(10_000)
    await page1.goto(origin + '/env-config?tab=appearance')
    await page2.goto(origin + '/resumes')

    // 桌面单设备下不应显示「下线全部设备」，且侧栏顶部提示文案已校准
    await page1.getByRole('button', { name: '立即锁屏', exact: true }).waitFor()
    assert.equal(await page1.getByRole('button', { name: '下线全部设备', exact: true }).count(), 0)
    await page1.getByText('点侧栏顶部锁图标一键锁屏').waitFor()

    // 1. 点击「立即锁屏」后，服务端尚未返回前，page1 与 page2 都必须立刻遮挡工作台
    await page1.getByRole('button', { name: '立即锁屏', exact: true }).click()
    await page1.getByText('正在安全注销当前会话并锁定工作台…').waitFor()
    await page2.getByText('正在安全注销当前会话并锁定工作台…').waitFor()
    assert.equal(await page1.getByRole('button', { name: '立即锁屏', exact: true }).count(), 0)

    // 2. 服务端返回 HTTP 500：page1 与 page2 均停留在失败遮挡提示，不得误切到“解锁择栖工作台”或暴露工作台
    releaseLogout()
    await page1.getByText('服务端注销尚未完成 · 工作台已临时遮挡').waitFor()
    await page2.getByText('服务端注销尚未完成 · 工作台已临时遮挡').waitFor()
    assert.equal(await page1.getByRole('heading', { name: '解锁择栖工作台' }).count(), 0)

    // 3. 启动第三个标签页模拟慢速 /api/auth/status（返回旧的 authenticated: true），在它返回前 page1 完成锁屏
    delayNextStatus = true
    const page3 = await context.newPage()
    page3.setDefaultTimeout(10_000)
    const page3Nav = page3.goto(origin + '/resumes')
    await delayedStatusInFlight

    logoutFail = false
    await page1.getByRole('button', { name: '重试注销并锁屏', exact: true }).click()
    await page1.getByText('正在安全注销当前会话并锁定工作台…').waitFor()
    releaseLogout()
    await page1.getByRole('heading', { name: '解锁择栖工作台' }).waitFor()
    await page2.getByRole('heading', { name: '解锁择栖工作台' }).waitFor()
    await page3.getByRole('heading', { name: '解锁择栖工作台' }).waitFor()

    // 放行 page3 之前发出的陈旧状态响应：必须被丢弃，绝不能把 page3 重新解锁进工作台
    releaseDelayedStatus()
    await page3Nav
    await page3.waitForTimeout(300)
    await page3.getByRole('heading', { name: '解锁择栖工作台' }).waitFor()
  })

  test('server reset 401 AUTH_SETUP_REQUIRED shows setup token input immediately and settings refreshes multi-device count on focus', async (t) => {
    // 1. NAS 服务端已解锁页面遇到重启重置后返回 401 AUTH_SETUP_REQUIRED，必须立刻出现初始化口令输入框
    let serverAuthStatus = {
      ...defaultAuthStatus,
      runMode: 'SERVER',
      lockEnabled: true,
      lockRequired: true,
      passwordConfigured: true,
      authenticated: true,
      canDisableInUi: false,
      activeSessionCount: 1,
    }
    const serverContext = await browser.newContext()
    t.after(() => serverContext.close())
    await serverContext.route('**/*', async (route) => {
      const request = route.request()
      const url = new URL(request.url())
      if (url.origin !== origin) return route.abort()
      if (url.pathname.startsWith('/api/')) {
        if (url.pathname.endsWith('/stream')) return route.fulfill({ status: 204 })
        if (url.pathname === '/api/config/disclaimer') {
          return route.fulfill({ json: { success: true, data: { accepted: true } } })
        }
        if (url.pathname === '/api/auth/status') {
          return route.fulfill({ json: { success: true, data: serverAuthStatus } })
        }
        if (url.pathname === '/api/resumes/compare-online') {
          serverAuthStatus = {
            ...serverAuthStatus,
            passwordConfigured: false,
            setupRequired: true,
            setupTokenRequired: true,
            authenticated: false,
            activeSessionCount: 0,
          }
          return route.fulfill({
            status: 401,
            json: {
              success: false,
              code: 'AUTH_SETUP_REQUIRED',
              locked: true,
              setupRequired: true,
              setupTokenRequired: true,
            },
          })
        }
        if (url.pathname === '/api/resumes') {
          return route.fulfill({
            json: {
              success: true,
              resumes: [
                { id: 1, title: '测试母版', active: true, resumeKind: 'MASTER', fileExt: 'md', fileSize: 100, maskedCount: 0, structuredMarkdownLength: 10 },
                { id: 2, title: '平台测试简历', resumeKind: 'MASTER', fileExt: 'md', platformSyncSource: 'boss' },
              ],
              activeResumeId: 1,
              aiConfigured: false,
            },
          })
        }
        if (url.pathname === '/api/resumes/1') {
          return route.fulfill({
            json: {
              success: true,
              resume: { id: 1, title: '测试母版', active: true, resumeKind: 'MASTER', fileExt: 'md', fileSize: 100, maskedCount: 0, structuredMarkdownLength: 10 },
              sanitizedText: '用于回归测试的简历正文',
            },
          })
        }
        return route.fulfill({ json: { success: true, items: [], tasks: [] } })
      }
      const name = url.pathname === '/' ? '/index.html'
        : path.extname(url.pathname) ? url.pathname : `${url.pathname}.html`
      const filename = path.resolve(staticRoot, `.${name}`)
      if (!filename.startsWith(staticRoot + path.sep)) return route.abort()
      const file = await stat(filename).catch(() => null)
      return file?.isFile() ? route.fulfill({ path: filename }) : route.fulfill({ status: 404 })
    })
    const serverPage = await serverContext.newPage()
    serverPage.setDefaultTimeout(10_000)
    await serverPage.goto(origin + '/resumes')
    await serverPage.getByRole('tab', { name: '在线体检与首屏优化' }).click()
    await serverPage.getByRole('button', { name: '开始一致性体检（0-Key）', exact: true }).click()
    await serverPage.getByRole('heading', { name: '设置访问密码' }).waitFor()
    await serverPage.getByLabel('服务端初始化口令（一次性）').waitFor()

    // 2. 桌面端设置页窗口重新聚焦后自动刷新活跃会话数，其他浏览器登录后能立即看到「下线全部设备」
    let desktopSessions = 1
    const deskContext = await browser.newContext()
    t.after(() => deskContext.close())
    await deskContext.route('**/*', async (route) => {
      const request = route.request()
      const url = new URL(request.url())
      if (url.origin !== origin) return route.abort()
      if (url.pathname.startsWith('/api/')) {
        if (url.pathname.endsWith('/stream')) return route.fulfill({ status: 204 })
        if (url.pathname === '/api/config/disclaimer') {
          return route.fulfill({ json: { success: true, data: { accepted: true } } })
        }
        if (url.pathname === '/api/auth/status') {
          return route.fulfill({
            json: {
              success: true,
              data: {
                ...defaultAuthStatus,
                lockEnabled: true,
                passwordConfigured: true,
                authenticated: true,
                canDisableInUi: true,
                activeSessionCount: desktopSessions,
              },
            },
          })
        }
        return route.fulfill({ json: { success: true, data: {} } })
      }
      const name = url.pathname === '/' ? '/index.html'
        : path.extname(url.pathname) ? url.pathname : `${url.pathname}.html`
      const filename = path.resolve(staticRoot, `.${name}`)
      if (!filename.startsWith(staticRoot + path.sep)) return route.abort()
      const file = await stat(filename).catch(() => null)
      return file?.isFile() ? route.fulfill({ path: filename }) : route.fulfill({ status: 404 })
    })
    const deskPage = await deskContext.newPage()
    deskPage.setDefaultTimeout(10_000)
    await deskPage.goto(origin + '/env-config?tab=appearance')
    await deskPage.getByRole('button', { name: '立即锁屏', exact: true }).waitFor()
    assert.equal(await deskPage.getByRole('button', { name: '下线全部设备', exact: true }).count(), 0)

    desktopSessions = 2
    await deskPage.evaluate(() => window.dispatchEvent(new Event('focus')))
    await deskPage.getByRole('button', { name: '下线全部设备', exact: true }).waitFor()
  })

  test('auth lock screen disables password reveal under Alt+P privacy mode and shows recovery guide on corrupted config', async (t) => {
    const lockedStatus = {
      ...defaultAuthStatus,
      lockEnabled: true,
      passwordConfigured: true,
      authenticated: false,
      canDisableInUi: true,
    }
    const page = await openPage(t, '/', undefined, lockedStatus)
    await page.getByRole('heading', { name: '解锁择栖工作台' }).waitFor()

    // 点击明文展开后，按 Alt+P 开启隐私模式应立刻强制切回 password 并禁用展开按钮
    await page.getByLabel('访问密码', { exact: true }).fill('MySecret88')
    const revealBtn = page.getByRole('button', { name: '显示密码', exact: true })
    await revealBtn.click()
    assert.equal(await page.getByLabel('访问密码', { exact: true }).getAttribute('type'), 'text')
    await page.locator('h1').click()
    await page.keyboard.press('Alt+p')
    assert.equal(await page.getByLabel('访问密码', { exact: true }).getAttribute('type'), 'password')
    assert.equal(await page.getByRole('button', { name: '隐私模式已开启，禁止显示密码' }).isDisabled(), true)

    // 配置损坏状态必须 Fail-Closed 展示恢复指引且不加载工作台
    const corruptedPage = await openPage(t, '/resumes', undefined, {
      ...defaultAuthStatus,
      lockEnabled: true,
      configCorrupted: true,
      authenticated: false,
    })
    await corruptedPage.getByRole('heading', { name: '访问密码配置文件损坏 · 已保持锁定保护' }).waitFor()
    await corruptedPage.getByText('删除损坏文件').waitFor()
  })
})
