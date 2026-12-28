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

  const restored = await mod.applyBackupRestore('tok-123')
  assert.equal(restored.success, true)
  assert.equal(restored.restartRecommended, true)
  const sentBody = JSON.parse(calls[1].init.body)
  assert.equal(sentBody.inspectToken, 'tok-123')
  assert.equal(sentBody.confirmed, true)
})
