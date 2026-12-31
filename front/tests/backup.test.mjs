import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

const source = readFileSync(new URL('../lib/backup.ts', import.meta.url), 'utf8')
const { outputText } = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS } })

function loadBackupModule(mockFetch, apiBase = 'http://127.0.0.1:9527') {
  const exports = {}
  runInNewContext(outputText, {
    exports,
    fetch: mockFetch,
    Response,
    URL,
    require: (name) => (name === '@/lib/api' ? { API_BASE: apiBase } : {}),
  })
  return exports
}

test('formatBackupBytes formats B/KB/MB/GB cleanly', () => {
  const mod = loadBackupModule(async () => new Response('{}'))
  assert.equal(mod.formatBackupBytes(0), '0 B')
  assert.equal(mod.formatBackupBytes(512), '512 B')
  assert.equal(mod.formatBackupBytes(2048), '2.0 KB')
  assert.equal(mod.formatBackupBytes(5 * 1024 * 1024), '5.00 MB')
})

test('inspectBackupArchive streams raw application/zip and applyBackupRestore sends confirmed=true', async () => {
  const calls = []
  const mod = loadBackupModule(async (url, init) => {
    calls.push({ url, init })
    if (url.endsWith('/api/backup/inspect')) {
      return new Response(JSON.stringify({
        success: true,
        inspectToken: 'tok-123',
        appVersion: '1.2.9',
        currentAppVersion: '1.2.9',
        versionCompatible: true,
        fileCount: 4,
        warnings: [],
        tableRowSummary: { jobsCount: 10, resumesCount: 1, tracksCount: 1, intelLogsCount: 2, trackerCount: 3 },
      }), { status: 200 })
    }
    if (url.endsWith('/api/backup/restore')) {
      return new Response(JSON.stringify({
        success: true,
        message: 'ok',
        rollbackBackupPath: 'backups/pre-restore-20261228.zip',
        restartRecommended: true,
      }), { status: 200 })
    }
    return new Response('{}', { status: 404 })
  })

  const fakeFile = new Blob(['PK\x03\x04'], { type: 'application/zip' })
  const inspected = await mod.inspectBackupArchive(fakeFile)
  assert.equal(inspected.inspectToken, 'tok-123')
  assert.equal(calls[0].init.method, 'POST')
  assert.equal(calls[0].init.headers['Content-Type'], 'application/zip')
  assert.equal(calls[0].init.headers['X-ZeQi-Request'], '1')

  const restored = await mod.applyBackupRestore('tok-123')
  assert.equal(restored.success, true)
  assert.equal(restored.restartRecommended, true)
  assert.equal(calls[1].init.headers['X-ZeQi-Request'], '1')
  const sentBody = JSON.parse(calls[1].init.body)
  assert.equal(sentBody.inspectToken, 'tok-123')
  assert.equal(sentBody.confirmed, true)
})

test('downloadBackupArchive sends X-ZeQi-Request header and defers URL.revokeObjectURL by 30s', async () => {
  const scheduled = []
  const revoked = []
  const calls = []
  const exports = {}
  runInNewContext(outputText, {
    exports,
    fetch: async (url, init) => {
      calls.push({ url, init })
      return new Response(new Blob(['PK\x03\x04']), {
        status: 200,
        headers: {
          'content-disposition': "attachment; filename*=UTF-8''zeqi-backup-v1.2.10.zip",
        },
      })
    },
    Response,
    URL: {
      createObjectURL: () => 'blob:zeqi-test-url',
      revokeObjectURL: (u) => revoked.push(u),
    },
    document: {
      createElement: () => ({
        href: '',
        download: '',
        rel: '',
        style: {},
        click() {},
        remove() {},
      }),
      body: { appendChild() {} },
    },
    setTimeout: (fn, ms) => {
      scheduled.push({ fn, ms })
      return 1
    },
    require: (name) => (name === '@/lib/api' ? { API_BASE: 'http://127.0.0.1:9527' } : {}),
  })

  const res = await exports.downloadBackupArchive(false)
  assert.equal(res.fileName, 'zeqi-backup-v1.2.10.zip')
  assert.equal(calls[0].init.headers['X-ZeQi-Request'], '1')
  assert.equal(revoked.length, 0, 'URL.revokeObjectURL must NOT be called synchronously')
  assert.equal(scheduled.length, 1)
  assert.equal(scheduled[0].ms, 30_000)
  scheduled[0].fn()
  assert.deepEqual(revoked, ['blob:zeqi-test-url'])
})

test('downloadBackupArchive rejects HTTP 200 HTML login page from reverse proxy without triggering download (R7)', async () => {
  let clicked = false
  const exports = {}
  runInNewContext(outputText, {
    exports,
    fetch: async () =>
      new Response('<html><body>Please sign in</body></html>', {
        status: 200,
        headers: { 'content-type': 'text/html; charset=utf-8' },
      }),
    Response,
    URL: {
      createObjectURL: () => 'blob:should-not-happen',
      revokeObjectURL: () => {},
    },
    document: {
      createElement: () => ({
        click() {
          clicked = true
        },
        remove() {},
      }),
      body: { appendChild() {} },
    },
    require: (name) => (name === '@/lib/api' ? { API_BASE: 'http://127.0.0.1:9527' } : {}),
  })

  await assert.rejects(
    () => exports.downloadBackupArchive(false),
    /登录|反向代理/
  )
  assert.equal(clicked, false, 'HTML 响应绝不可触发伪造 ZIP 下载')
})

test('downloadBackupArchive rejects non-ZIP binary payload even without text/html header (R7)', async () => {
  let clicked = false
  const exports = {}
  runInNewContext(outputText, {
    exports,
    fetch: async () =>
      new Response(new Blob(['NOT_A_ZIP_FILE_CONTENT']), {
        status: 200,
        headers: { 'content-type': 'application/octet-stream' },
      }),
    Response,
    URL: { createObjectURL: () => 'blob:no', revokeObjectURL: () => {} },
    document: {
      createElement: () => ({ click() { clicked = true }, remove() {} }),
      body: { appendChild() {} },
    },
    require: (name) => (name === '@/lib/api' ? { API_BASE: 'http://127.0.0.1:9527' } : {}),
  })

  await assert.rejects(() => exports.downloadBackupArchive(false), /有效的 ZIP/)
  assert.equal(clicked, false)
})

test('cancelBackupInspection distinguishes cleared, busy and error outcomes (R3)', async () => {
  const calls = []
  let mode = 'cleared'
  const mod = loadBackupModule(async (url, init) => {
    calls.push({ url, init })
    if (mode === 'error') {
      return new Response('Internal Error', { status: 500 })
    }
    return new Response(JSON.stringify({ success: true, cleared: mode === 'cleared' }), { status: 200 })
  })
  assert.equal(await mod.cancelBackupInspection('tok-cancel-1'), 'cleared')
  assert.equal(calls.length, 1)
  assert.ok(calls[0].url.endsWith('/api/backup/inspect/cancel'))
  assert.equal(calls[0].init.method, 'POST')
  assert.equal(calls[0].init.headers['X-ZeQi-Request'], '1')
  assert.deepEqual(JSON.parse(calls[0].init.body), { inspectToken: 'tok-cancel-1' })

  mode = 'busy'
  assert.equal(await mod.cancelBackupInspection('tok-cancel-2'), 'busy')

  mode = 'error'
  assert.equal(await mod.cancelBackupInspection('tok-cancel-3'), 'error')
})

test('BackupMigrationCard wraps every rendered rollbackIncompleteBackupPath in privacy-mask-strong', () => {
  const cardSource = readFileSync(
    new URL('../app/env-config/components/BackupMigrationCard.tsx', import.meta.url),
    'utf8'
  )
  assert.equal(
    cardSource.includes('${overview?.rollbackIncompleteBackupPath'),
    false,
    'rollbackIncompleteBackupPath must not be interpolated into an unmasked template string'
  )
  const maskMatches = cardSource.match(/privacy-mask-strong[^>]*>\s*\{overview(?:\?)?\.rollbackIncompleteBackupPath/g) || []
  assert.equal(maskMatches.length, 2, 'both alert banner and self-recovery confirm dialog must mask rollback path')
})
