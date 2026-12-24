import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

// 待确认建议纯逻辑：合成数据，不访问后端与任何招聘平台。
const source = readFileSync(new URL('../lib/pending-suggestions.ts', import.meta.url), 'utf8')
const { outputText } = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
const exports = {}
runInNewContext(outputText, { exports, require: () => ({}) })

const {
  canUndo,
  confirmLabel,
  formatSuggestionTime,
  isActionable,
  kindLabel,
  normalizeSuggestionList,
  platformLabel,
  pruneDisposed,
  removeDisposed,
  sourceLabel,
  statusLabel,
  upsertDisposed,
  validateManualBlacklist,
  validateManualSkip,
} = exports

const blacklistItem = {
  id: 1,
  kind: 'BLACKLIST_COMPANY',
  platform: 'boss',
  companyName: '合成公司甲',
  jobName: '合成岗位',
  reason: '本地记录显示 HR 已回复不合适类状态（岗位：合成岗位），建议加入黑名单，后续筛岗自动跳过该公司。确认前不会生效。',
  status: 'PENDING',
  createdAt: '2026-12-24T18:20:30',
}
const skipItem = {
  id: 2,
  kind: 'SKIP_JOB',
  platform: null,
  companyName: '合成公司乙',
  jobName: '合成岗位乙',
  reason: '你手动标记建议跳过该岗位。岗位未删除，仍可手动投递；确认只是标记已知悉。',
  status: 'PENDING',
  createdAt: '2026-12-24T18:21:00',
}

test('标签与确认文案说清确认后发生什么', () => {
  assert.equal(kindLabel('BLACKLIST_COMPANY'), '建议加入黑名单')
  assert.equal(kindLabel('SKIP_JOB'), '建议跳过岗位')
  assert.equal(confirmLabel('BLACKLIST_COMPANY'), '确认拉黑')
  assert.equal(confirmLabel('SKIP_JOB'), '确认已知悉')
  assert.equal(statusLabel('PENDING'), '待确认')
  assert.equal(statusLabel('CONFIRMED'), '已确认')
  assert.equal(statusLabel('DISMISSED'), '已忽略')
})

test('来源与平台标签不硬编', () => {
  assert.equal(sourceLabel(blacklistItem), '本地拒绝记录')
  assert.equal(sourceLabel(skipItem), '手动标记')
  assert.equal(platformLabel('boss'), 'Boss直聘')
  assert.equal(platformLabel(null), '未注明平台')
  assert.equal(platformLabel('custom'), 'custom')
})

test('时间展示到分钟，空值不崩', () => {
  assert.equal(formatSuggestionTime('2026-12-24T18:20:30'), '2026-12-24 18:20')
  assert.equal(formatSuggestionTime(null), '时间未知')
  assert.equal(formatSuggestionTime(''), '时间未知')
})

test('手动标记表单校验', () => {
  assert.ok(validateManualBlacklist('  '))
  assert.equal(validateManualBlacklist('合成公司'), null)
  assert.ok(validateManualSkip('', ' '))
  assert.equal(validateManualSkip('合成公司', ''), null)
  assert.equal(validateManualSkip('', '合成岗位'), null)
})

test('按钮状态：待确认可确认/忽略，已处置可撤销', () => {
  assert.equal(isActionable(blacklistItem), true)
  assert.equal(canUndo(blacklistItem), false)
  assert.equal(isActionable({ ...blacklistItem, status: 'CONFIRMED' }), false)
  assert.equal(canUndo({ ...blacklistItem, status: 'CONFIRMED' }), true)
  assert.equal(canUndo({ ...blacklistItem, status: 'DISMISSED' }), true)
})

test('已处置本地合并与刷新剔除', () => {
  const confirmed = { ...blacklistItem, status: 'CONFIRMED' }
  let disposed = upsertDisposed([], confirmed)
  disposed = upsertDisposed(disposed, { ...skipItem, status: 'DISMISSED' })
  assert.equal(disposed.length, 2)
  disposed = upsertDisposed(disposed, confirmed)
  assert.equal(disposed.length, 2, '同 id 不重复')
  assert.equal(removeDisposed(disposed, 1).length, 1)
  // 撤销后回到待确认列表，刷新时从已处置剔除
  assert.deepEqual(pruneDisposed(disposed, [blacklistItem]).map((x) => x.id), [2])
})

test('接口数据归一化容错', () => {
  const list = normalizeSuggestionList([blacklistItem, null, { id: 'x' }, { id: 3, kind: 'SKIP_JOB' }])
  assert.equal(list.length, 2)
  assert.equal(list[1].status, 'PENDING')
  assert.equal(normalizeSuggestionList('nope').length, 0)
})
