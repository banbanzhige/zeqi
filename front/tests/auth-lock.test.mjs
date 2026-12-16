import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

const source = readFileSync(new URL('../lib/auth.ts', import.meta.url), 'utf8')
const { outputText } = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS } })

function loadAuthModule(mockFetch, apiBase = 'http://192.168.1.100:9527') {
  const exports = {}
  const win = {
    location: { origin: 'http://192.168.1.100:9527' },
    fetch: mockFetch,
  }
  runInNewContext(outputText, {
    exports,
    window: win,
    fetch: (...args) => win.fetch(...args),
    Headers,
    Request,
    Response,
    URL,
    require: (name) => (name === '@/lib/api' ? { API_BASE: apiBase } : {}),
  })
  return { mod: exports, win }
}

test('evaluatePasswordStrength enforces 8-64 chars and grades weak/medium/strong accurately', () => {
  const { mod } = loadAuthModule(async () => new Response('{}'))

  assert.equal(mod.evaluatePasswordStrength('').valid, false)
  assert.equal(mod.evaluatePasswordStrength('        ').valid, false)
  assert.equal(mod.evaluatePasswordStrength('1234567').valid, false)
  assert.equal(mod.evaluatePasswordStrength('abc12345\n').valid, false)
  assert.equal(mod.evaluatePasswordStrength('a'.repeat(65)).valid, false)

  const weak = mod.evaluatePasswordStrength('12345678')
  assert.equal(weak.valid, true)
  assert.equal(weak.level, 'weak')

  const medium = mod.evaluatePasswordStrength('zeqi2026')
  assert.equal(medium.valid, true)
  assert.equal(medium.level, 'medium')

  const strong = mod.evaluatePasswordStrength('ZeQi#2026Offer')
  assert.equal(strong.valid, true)
  assert.equal(strong.level, 'strong')
})

test('installAuthFetchInterceptor injects credentials and CSRF header only for backend APIs and catches 401', async () => {
  const calls = []
  const { mod, win } = loadAuthModule(async (input, init) => {
    calls.push({ input, init })
    const url = typeof input === 'string' ? input : input.url
    if (url.includes('/api/scoring/offers/workspace')) {
      return new Response(JSON.stringify({ success: false, code: 'AUTH_LOCKED', locked: true }), { status: 401 })
    }
    if (url.includes('/api/auth/login')) {
      return new Response(JSON.stringify({ success: false, code: 'INVALID_PASSWORD' }), { status: 401 })
    }
    return new Response(JSON.stringify({ success: true }), { status: 200 })
  })

  const unauthorizedPayloads = []
  const cleanup = mod.installAuthFetchInterceptor((payload) => unauthorizedPayloads.push(payload))

  // 1. 后端写请求自动注入 credentials 与 X-ZeQi-Request: 1
  await win.fetch('http://192.168.1.100:9527/api/scoring/offers/compare', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: '{}',
  })
  assert.equal(calls.length, 1)
  assert.equal(calls[0].init.credentials, 'include')
  assert.equal(calls[0].init.headers.get('X-ZeQi-Request'), '1')
  assert.equal(calls[0].init.headers.get('Content-Type'), 'application/json')

  // 2. 外部 URL 原样透传，绝不泄漏自定义头或 credentials
  await win.fetch('https://example.com/public', { method: 'POST' })
  assert.equal(calls.length, 2)
  assert.equal(calls[1].init.credentials, undefined)

  // 3. 登录接口 401（输错密码）不触发全局强制切锁屏回调
  await win.fetch('http://192.168.1.100:9527/api/auth/login', { method: 'POST', body: '{}' })
  assert.equal(unauthorizedPayloads.length, 0)

  // 4. 业务接口 401 立刻通知锁屏闸门
  await win.fetch('http://192.168.1.100:9527/api/scoring/offers/workspace')
  assert.equal(unauthorizedPayloads.length, 1)
  assert.equal(unauthorizedPayloads[0].code, 'AUTH_LOCKED')

  cleanup()
})

test('setupAuthPassword sends trimmed setupToken, changeAuthPassword omits rememberMe by default, and HTTP 500 yields success=false', async () => {
  const requests = []
  const { mod } = loadAuthModule(async (input, init) => {
    const url = typeof input === 'string' ? input : input.url
    requests.push({ url, body: init?.body ? JSON.parse(init.body) : null })
    if (url.endsWith('/api/auth/logout') || url.endsWith('/api/auth/logout-all')) {
      return new Response(JSON.stringify({ timestamp: '2026-12-15', status: 500, error: 'Internal Server Error' }), {
        status: 500,
      })
    }
    return new Response(JSON.stringify({ success: true }), { status: 200 })
  })

  await mod.setupAuthPassword('ZeQi2026!', true, '  ZEQI-ABCD-EFGH-2345  ')
  assert.deepEqual(requests[0].body, {
    password: 'ZeQi2026!',
    rememberMe: true,
    setupToken: 'ZEQI-ABCD-EFGH-2345',
  })

  await mod.changeAuthPassword('OldPass88', 'NewPass99!')
  assert.deepEqual(requests[1].body, {
    currentPassword: 'OldPass88',
    newPassword: 'NewPass99!',
  })
  assert.equal('rememberMe' in requests[1].body, false)

  const logoutRes = await mod.logoutAuthSession()
  assert.equal(logoutRes.success, false)
  assert.match(logoutRes.message, /HTTP 500/)

  const logoutAllRes = await mod.logoutAllAuthSessions()
  assert.equal(logoutAllRes.success, false)
  assert.match(logoutAllRes.message, /HTTP 500/)
})
