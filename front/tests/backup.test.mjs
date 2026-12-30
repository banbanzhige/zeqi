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
