import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

function loadTsModule(relativePath, mocks = {}, globals = {}) {
  const source = readFileSync(new URL(relativePath, import.meta.url), 'utf8')
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX },
  })
  const exports = {}
  runInNewContext(outputText, {
    exports,
    require: (name) => mocks[name] ?? {},
    ...globals,
  })
  return exports
}

test('isPrivacyShortcutEvent matches Alt+P and macOS Option+P (KeyP) while rejecting modifier combos', () => {
  const mod = loadTsModule('../app/components/PrivacyProvider.tsx', {
    react: {
      createContext: () => ({ Provider: () => null }),
      useCallback: (fn) => fn,
      useContext: () => ({}),
      useEffect: () => {},
      useLayoutEffect: () => {},
    },
    'react/jsx-runtime': { jsx: () => null, jsxs: () => null },
    '@/lib/useLocalStorageValue': { useLocalStorageValue: () => ['0', () => {}] },
  })

  const base = { altKey: true, ctrlKey: false, metaKey: false, shiftKey: false, key: 'p', code: 'KeyP' }
  assert.equal(mod.isPrivacyShortcutEvent(base), true)
  assert.equal(mod.isPrivacyShortcutEvent({ ...base, key: 'P' }), true)
  // macOS Option + P 产出特殊字符 π，必须依赖 code === 'KeyP' 命中
  assert.equal(mod.isPrivacyShortcutEvent({ ...base, key: 'π', code: 'KeyP' }), true)

  // 非法修饰键组合或非 P 键不得误触发
  assert.equal(mod.isPrivacyShortcutEvent({ ...base, altKey: false }), false)
  assert.equal(mod.isPrivacyShortcutEvent({ ...base, ctrlKey: true }), false)
  assert.equal(mod.isPrivacyShortcutEvent({ ...base, metaKey: true }), false)
  assert.equal(mod.isPrivacyShortcutEvent({ ...base, shiftKey: true }), false)
  assert.equal(mod.isPrivacyShortcutEvent({ ...base, key: 'a', code: 'KeyA' }), false)
})

test('stopRemoteBrowserStream propagates HTTP status and requestOpenRemoteBrowser reports handled flag', async () => {
  let nextStatus = 200
  let shouldThrow = false
  const listeners = new Map()
  const mockWin = {
    addEventListener(name, fn) {
      listeners.set(name, fn)
    },
    dispatchEvent(event) {
      const fn = listeners.get(event.type)
      if (fn) fn(event)
      return true
    },
  }
  class FakeCustomEvent {
    constructor(type, init) {
      this.type = type
      this.detail = init?.detail
    }
  }

  const mod = loadTsModule(
    '../lib/remote-browser.ts',
    { '@/lib/api': { API_BASE: 'http://127.0.0.1:9527' } },
    {
      window: mockWin,
      CustomEvent: FakeCustomEvent,
      fetch: async () => {
        if (shouldThrow) throw new Error('network down')
        return { ok: nextStatus >= 200 && nextStatus < 300, status: nextStatus }
      },
    }
  )

  assert.equal(await mod.stopRemoteBrowserStream(), true)
  nextStatus = 500
  assert.equal(await mod.stopRemoteBrowserStream(), false)
  shouldThrow = true
  assert.equal(await mod.stopRemoteBrowserStream(), false)

  // launchRemoteBrowserWindow 透传成功/失败消息
  shouldThrow = false
  nextStatus = 200
  const mod2 = loadTsModule(
    '../lib/remote-browser.ts',
    { '@/lib/api': { API_BASE: 'http://127.0.0.1:9527' } },
    {
      window: mockWin,
      CustomEvent: FakeCustomEvent,
      fetch: async () => ({
        ok: nextStatus >= 200 && nextStatus < 300,
        status: nextStatus,
        json: async () => (nextStatus === 200
          ? { success: true, browserRunning: true, message: '已打开择栖专用浏览器窗口' }
          : { success: false, message: '虚拟显示未就绪' }),
      }),
    }
  )
  const launchOk = await mod2.launchRemoteBrowserWindow()
  assert.equal(launchOk.ok, true)
  assert.equal(launchOk.message, '已打开择栖专用浏览器窗口')
  nextStatus = 503
  const launchFail = await mod2.launchRemoteBrowserWindow()
  assert.equal(launchFail.ok, false)
  assert.equal(launchFail.message, '虚拟显示未就绪')

  // 未接管时返回 false，接管后同步返回 true
  assert.equal(mod.requestOpenRemoteBrowser({ token: 't1' }), false)
  mockWin.addEventListener(mod.OPEN_REMOTE_BROWSER_EVENT, (ev) => {
    ev.detail.handled = true
  })
  assert.equal(mod.requestOpenRemoteBrowser({ token: 't2' }), true)

  // 侧栏入口与故障降级判定：仅 SERVER 已启用但不可用时进入降级提示，DESKTOP 与未启用模式不展示
  assert.equal(mod.shouldShowRemoteBrowserEntry(null), false)
  assert.equal(mod.shouldShowRemoteBrowserEntry({ enabled: false, available: false, runMode: 'SERVER' }), false)
  assert.equal(mod.shouldShowRemoteBrowserEntry({ enabled: true, available: false, runMode: 'DESKTOP' }), false)
  assert.equal(mod.shouldShowRemoteBrowserEntry({ enabled: true, available: false, runMode: 'SERVER', displayReady: false }), true)
  assert.equal(mod.isRemoteBrowserDegraded({ enabled: true, available: false, runMode: 'SERVER', displayReady: false }), true)
  assert.equal(mod.shouldShowRemoteBrowserEntry({ enabled: true, available: true, runMode: 'SERVER', displayReady: true }), true)
  assert.equal(mod.isRemoteBrowserDegraded({ enabled: true, available: true, runMode: 'SERVER', displayReady: true }), false)
})

test('RemoteBrowserModalHost ignores stale cancelled status callback so it cannot overwrite newer canvas state', async () => {
  const listeners = new Map()
  const mockWin = {
    addEventListener(name, fn) {
      listeners.set(name, fn)
    },
    removeEventListener(name, fn) {
      if (listeners.get(name) === fn) listeners.delete(name)
    },
    dispatchEvent(event) {
      const fn = listeners.get(event.type)
      if (fn) fn(event)
      return true
    },
  }
  const deferredResolvers = []
  const stateValues = []
  const refs = []
  const effects = []
  let stateIdx = 0
  let refIdx = 0

  const reactMock = {
    useState(initial) {
      const idx = stateIdx++
      if (stateValues.length <= idx) stateValues.push(initial)
      return [stateValues[idx], (next) => {
        stateValues[idx] = typeof next === 'function' ? next(stateValues[idx]) : next
      }]
    },
    useRef(initial) {
      const idx = refIdx++
      if (refs.length <= idx) refs.push({ current: initial })
      return refs[idx]
    },
    useCallback(fn) { return fn },
    useEffect(fn) { effects.push(fn) },
  }

  const mod = loadTsModule(
    '../app/components/RemoteBrowserModal.tsx',
    {
      react: reactMock,
      'react-dom': { createPortal: (node) => node },
      'react/jsx-runtime': { Fragment: 'Fragment', jsx: (_t, p) => p, jsxs: (_t, p) => p },
      'next/link': { default: () => null },
      'lucide-react': {},
      '@/components/ui/button': { Button: () => null },
      '@/app/components/AuthLockProvider': {
        useAuthLock: () => ({ status: { runMode: 'SERVER' }, phase: 'unlocked' }),
      },
      '@/app/components/PrivacyProvider': {
        isPrivacyShortcutEvent: () => false,
        usePrivacy: () => ({ privacyMode: false, togglePrivacyMode: () => {} }),
      },
      '@/lib/remote-browser': {
        OPEN_REMOTE_BROWSER_EVENT: 'zeqi:open-remote-browser',
        CLOSE_REMOTE_BROWSER_EVENT: 'zeqi:close-remote-browser',
        fetchRemoteBrowserStatus: () => new Promise((resolve) => deferredResolvers.push(resolve)),
        isRemoteBrowserDegraded: (s) => Boolean(s && s.enabled && s.runMode === 'SERVER' && !s.available),
        launchRemoteBrowserWindow: async () => ({ ok: true }),
        stopRemoteBrowserStream: async () => true,
      },
    },
    { window: mockWin }
  )

  const statusUpdates = []
  mod.RemoteBrowserModalHost({
    status: null,
    onStatusChange: (next) => statusUpdates.push(next),
  })
  for (const eff of effects) eff()

  // 1. 请求 A 发出 -> 挂起状态查询 A
  mockWin.dispatchEvent({ type: 'zeqi:open-remote-browser', detail: { token: 'req-A' } })
  assert.equal(deferredResolvers.length, 1)

  // 2. 请求 A 被取消
  mockWin.dispatchEvent({ type: 'zeqi:close-remote-browser', detail: { token: 'req-A' } })

  // 3. 请求 B 发出 -> 查询 B 返回可用并打开画布
  mockWin.dispatchEvent({ type: 'zeqi:open-remote-browser', detail: { token: 'req-B' } })
  assert.equal(deferredResolvers.length, 2)
  deferredResolvers[1]({ available: true, enabled: true, runMode: 'SERVER', viewerUrl: '/remote-browser/vnc.html' })
  await Promise.resolve()
  assert.equal(statusUpdates.length, 1)
  assert.equal(statusUpdates[0].available, true)
  assert.equal(stateValues[0], true)

  // 4. 迟到的旧查询 A 返回不可用 -> 绝不可覆盖 B 已写入的可用状态或关闭新画布
  deferredResolvers[0]({ available: false, enabled: true, runMode: 'SERVER', viewerUrl: null })
  await Promise.resolve()
  assert.equal(statusUpdates.length, 1, '已取消的旧请求不得回调 onStatusChange 覆盖新状态')
  assert.equal(stateValues[0], true, '已取消的旧请求不得关闭新打开的画布')
  assert.equal(stateValues[3], false, '新打开的画布必须处于展开态（minimized=false）')
})
