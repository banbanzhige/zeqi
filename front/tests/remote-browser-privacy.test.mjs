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

  // 未接管时返回 false，接管后同步返回 true
  assert.equal(mod.requestOpenRemoteBrowser({ token: 't1' }), false)
  mockWin.addEventListener(mod.OPEN_REMOTE_BROWSER_EVENT, (ev) => {
    ev.detail.handled = true
  })
  assert.equal(mod.requestOpenRemoteBrowser({ token: 't2' }), true)
})
