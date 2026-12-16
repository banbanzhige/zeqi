import { API_BASE } from '@/lib/api'

export type PresenceMode = 'UNSET' | 'ONLINE' | 'OFFLINE'
export type PresenceUserMode = 'ONLINE' | 'OFFLINE'

export type PresenceSyncState =
  | 'OFFLINE'
  | 'NOT_CONFIGURED'
  | 'DEV_SKIPPED'
  | 'DISABLED_BY_MANIFEST'
  | 'PENDING'
  | 'OK'
  | 'UNREACHABLE'

export interface PresenceStatusDto {
  mode: PresenceMode
  syncState: PresenceSyncState
  onlineCount: number | null
  windowMinutes: number | null
  endpointHost: string
  previewPayloadJson: string
  payloadBytes: number
  updatedAt: string | null
  lastSyncAt: string | null
  canRefresh: boolean
  refreshCooldownSeconds: number
}

export const PRESENCE_STATUS_CHANGED_EVENT = 'zeqi-presence-status-changed'

export function notifyPresenceStatusChanged(status: PresenceStatusDto) {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent<PresenceStatusDto>(PRESENCE_STATUS_CHANGED_EVENT, { detail: status }))
}

export function hasPresenceStatusChanged(
  prev: PresenceStatusDto | null,
  next: PresenceStatusDto
): boolean {
  if (!prev) return true
  return (
    prev.mode !== next.mode ||
    prev.syncState !== next.syncState ||
    prev.onlineCount !== next.onlineCount ||
    prev.canRefresh !== next.canRefresh ||
    prev.refreshCooldownSeconds !== next.refreshCooldownSeconds ||
    prev.lastSyncAt !== next.lastSyncAt
  )
}

export function formatCompactOnlineCount(count: number): string {
  if (!Number.isFinite(count) || count < 0) return '0'
  if (count < 1000) return String(Math.floor(count))
  const k = count / 1000
  const formatted = k >= 10 ? Math.floor(k).toString() : k.toFixed(1).replace(/\.0$/, '')
  return `${formatted}k`
}

export function isPresenceOnlineConnected(status: PresenceStatusDto | null): boolean {
  return Boolean(status && status.mode === 'ONLINE' && status.syncState === 'OK')
}

export function describePresencePayload(previewJson?: string | null): {
  versionLabel: string
  systemLabel: string
} {
  let v = '当前版本'
  let osLabel = '当前系统'
  let distLabel = ''
  if (previewJson) {
    try {
      const parsed = JSON.parse(previewJson) as Record<string, unknown>
      if (typeof parsed.v === 'string' && parsed.v.trim()) {
        v = parsed.v.startsWith('v') ? parsed.v : `v${parsed.v}`
      }
      if (parsed.os === 'win') osLabel = 'Windows'
      else if (parsed.os === 'mac') osLabel = 'macOS'
      else if (parsed.os === 'linux') osLabel = 'Linux'
      if (parsed.dist === 'desktop') distLabel = '桌面版'
      else if (parsed.dist === 'docker') distLabel = 'Docker 版'
      else if (parsed.dist === 'server') distLabel = '服务版'
    } catch {
      // 使用默认友好文案
    }
  }
  return {
    versionLabel: v,
    systemLabel: distLabel ? `${osLabel} · ${distLabel}` : osLabel,
  }
}

export function getPresenceBadgeDisplay(status: PresenceStatusDto | null): {
  label: string
  isGreen: boolean
  tooltip: string
  summary: string
} {
  if (!status || status.mode === 'OFFLINE' || status.mode === 'UNSET') {
    return {
      label: '离线',
      isGreen: false,
      tooltip: '在线状态已关闭 · 不连接公益统计服务器（点击随时开启）',
      summary: '已关闭 · 不连接公益统计服务器',
    }
  }

  if (status.syncState === 'OK') {
    const count = status.onlineCount ?? 0
    if (count >= 2) {
      return {
        label: formatCompactOnlineCount(count),
        isGreen: true,
        tooltip: `此刻有 ${count} 位小伙伴正在一起努力找工作（点击切换）`,
        summary: `此刻有 ${count} 位小伙伴一起在努力`,
      }
    }
    return {
      label: '在线',
      isGreen: true,
      tooltip: '在线状态已开启 · 正陪你安静找工作（点击切换）',
      summary: '已开启 · 正陪你安静找工作',
    }
  }

  if (status.syncState === 'PENDING') {
    return {
      label: '在线',
      isGreen: true,
      tooltip: '正在同步在线小伙伴人数…（点击查看或切换）',
      summary: '已开启，正在同步小伙伴人数…',
    }
  }

  if (status.syncState === 'DEV_SKIPPED') {
    return {
      label: '离线',
      isGreen: false,
      tooltip: '当前为本地开发预览，已暂停同步人数（点击查看）',
      summary: '当前为本地开发预览，已暂停同步人数',
    }
  }

  if (status.syncState === 'DISABLED_BY_MANIFEST' || status.syncState === 'NOT_CONFIGURED') {
    return {
      label: '离线',
      isGreen: false,
      tooltip: '公益统计服务当前暂未开启（点击查看）',
      summary: '公益统计服务暂未开启',
    }
  }

  return {
    label: '离线',
    isGreen: false,
    tooltip: '暂未连上公益统计服务，不影响本地正常使用（点击重试或关闭）',
    summary: '暂未连上公益统计服务，不影响正常使用',
  }
}

export async function fetchPresenceStatus(signal?: AbortSignal): Promise<PresenceStatusDto | null> {
  try {
    const res = await fetch(`${API_BASE}/api/presence/status`, {
      cache: 'no-store',
      signal,
    })
    if (!res.ok) return null
    const json = await res.json().catch(() => null)
    if (json?.success && json.data) {
      return json.data as PresenceStatusDto
    }
    return null
  } catch {
    return null
  }
}

export async function updatePresenceMode(mode: PresenceUserMode): Promise<PresenceStatusDto | null> {
  const res = await fetch(`${API_BASE}/api/presence/settings`, {
    method: 'PUT',
    headers: {
      'Content-Type': 'application/json',
      'X-ZeQi-Request': '1',
    },
    body: JSON.stringify({ mode }),
  })
  const json = await res.json().catch(() => null)
  if (res.ok && json?.success && json.data) {
    const next = json.data as PresenceStatusDto
    notifyPresenceStatusChanged(next)
    return next
  }
  throw new Error(json?.message || '更新在线状态失败，请稍后重试')
}

export async function refreshPresenceStatus(): Promise<PresenceStatusDto | null> {
  const res = await fetch(`${API_BASE}/api/presence/refresh`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-ZeQi-Request': '1',
    },
  })
  const json = await res.json().catch(() => null)
  if (res.ok && json?.success && json.data) {
    const next = json.data as PresenceStatusDto
    notifyPresenceStatusChanged(next)
    return next
  }
  return null
}
