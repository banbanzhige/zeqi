/**
 * 待确认建议（纯本地手动触发）：只生成建议，用户确认才生效，可撤销。
 * 本模块只放可单测的纯逻辑：标签、来源、时间、表单校验、已处置本地合并。
 * 接口字段与后端 PendingSuggestionEntity 对齐，不在此新增任何平台请求。
 */

export type SuggestionKind = 'BLACKLIST_COMPANY' | 'SKIP_JOB'
export type SuggestionStatus = 'PENDING' | 'CONFIRMED' | 'DISMISSED'

export type PendingSuggestion = {
  id: number
  kind: SuggestionKind | string
  platform?: string | null
  companyName?: string | null
  jobKey?: string | null
  jobName?: string | null
  reason?: string | null
  status: SuggestionStatus | string
  blacklistCreated?: number | null
  createdAt?: string | null
  updatedAt?: string | null
}

export function kindLabel(kind: string): string {
  if (kind === 'BLACKLIST_COMPANY') return '建议加入黑名单'
  if (kind === 'SKIP_JOB') return '建议跳过岗位'
  return '待确认建议'
}

/** 确认按钮文案说清确认后到底发生什么，避免误读为「已经生效」。 */
export function confirmLabel(kind: string): string {
  if (kind === 'BLACKLIST_COMPANY') return '确认拉黑'
  if (kind === 'SKIP_JOB') return '确认已知悉'
  return '确认'
}

export function statusLabel(status: string): string {
  if (status === 'PENDING') return '待确认'
  if (status === 'CONFIRMED') return '已确认'
  if (status === 'DISMISSED') return '已忽略'
  return status
}

/**
 * 来源标签：后端没有独立 source 字段，理由文案是唯一依据。
 * 黑名单建议的理由统一为「本地记录显示 HR 已回复不合适类状态」，
 * 扫描本地快照与手动标记已拒绝共用同一文案，故只标「本地拒绝记录」不硬分。
 */
export function sourceLabel(s: PendingSuggestion): string {
  if (s.kind === 'SKIP_JOB') return '手动标记'
  if ((s.reason || '').includes('本地记录')) return '本地拒绝记录'
  return '本地生成'
}

export function platformLabel(platform?: string | null): string {
  const p = (platform || '').trim().toLowerCase()
  if (!p) return '未注明平台'
  if (p === 'boss') return 'Boss直聘'
  if (p === '51job' || p === 'job51') return '前程无忧'
  if (p === 'liepin') return '猎聘'
  if (p === 'zhilian') return '智联招聘'
  return platform as string
}

/** 后端 LocalDateTime 序列化形如 2026-12-24T18:20:30，展示到分钟即可。 */
export function formatSuggestionTime(raw?: string | null): string {
  const text = (raw || '').trim()
  if (!text) return '时间未知'
  const normalized = text.replace('T', ' ')
  return normalized.length >= 16 ? normalized.slice(0, 16) : normalized
}

export function validateManualBlacklist(companyName: string): string | null {
  if (!companyName.trim()) return '请先填写公司名称，再生成建议'
  return null
}

export function validateManualSkip(companyName: string, jobName: string): string | null {
  if (!companyName.trim() && !jobName.trim()) return '公司与岗位至少填写一项，再生成建议'
  return null
}

export function isActionable(s: PendingSuggestion): boolean {
  return s.status === 'PENDING'
}

export function canUndo(s: PendingSuggestion): boolean {
  return s.status === 'CONFIRMED' || s.status === 'DISMISSED'
}

/** 已处置项本地保留（后端 pending 接口只返回待确认项），撤销入口靠这份本地列表。 */
export function upsertDisposed(
  disposed: PendingSuggestion[],
  item: PendingSuggestion
): PendingSuggestion[] {
  const rest = disposed.filter((x) => x.id !== item.id)
  return [item, ...rest]
}

export function removeDisposed(
  disposed: PendingSuggestion[],
  id: number
): PendingSuggestion[] {
  return disposed.filter((x) => x.id !== id)
}

/** 刷新待确认列表后，已处置本地列表里若出现同 id（已撤销回待确认）则剔除，避免重复展示。 */
export function pruneDisposed(
  disposed: PendingSuggestion[],
  pending: PendingSuggestion[]
): PendingSuggestion[] {
  const pendingIds = new Set(pending.map((x) => x.id))
  return disposed.filter((x) => !pendingIds.has(x.id) && canUndo(x))
}

export function normalizeSuggestion(raw: unknown): PendingSuggestion | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  const id = Number(r.id)
  if (!Number.isFinite(id)) return null
  const text = (v: unknown): string | null =>
    typeof v === 'string' && v.trim() ? v : null
  return {
    id,
    kind: typeof r.kind === 'string' ? r.kind : '',
    platform: text(r.platform),
    companyName: text(r.companyName),
    jobKey: text(r.jobKey),
    jobName: text(r.jobName),
    reason: text(r.reason),
    status: typeof r.status === 'string' ? r.status : 'PENDING',
    blacklistCreated: typeof r.blacklistCreated === 'number' ? r.blacklistCreated : null,
    createdAt: text(r.createdAt),
    updatedAt: text(r.updatedAt),
  }
}

export function normalizeSuggestionList(raw: unknown): PendingSuggestion[] {
  if (!Array.isArray(raw)) return []
  const out: PendingSuggestion[] = []
  for (const item of raw) {
    const normalized = normalizeSuggestion(item)
    if (normalized) out.push(normalized)
  }
  return out
}
