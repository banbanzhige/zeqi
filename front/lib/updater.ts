import { API_BASE } from '@/lib/api'

export type UpdateStateKey =
  | 'IDLE'
  | 'CHECKING'
  | 'UP_TO_DATE'
  | 'AVAILABLE'
  | 'DOWNLOADING'
  | 'READY_TO_APPLY'
  | 'APPLYING'
  | 'SCHEDULED_NEXT_BOOT'
  | 'ERROR'

export interface ComponentDiffItem {
  id: string
  label: string
  kind: string
  target: string
  fromVersion?: string | null
  toVersion?: string | null
  size: number
}

export interface LastUpdateOutcome {
  status: 'SUCCESS' | 'ROLLED_BACK' | 'ERROR' | string
  fromVersion: string | null
  targetVersion: string | null
  message: string
  timestamp: string
}

export interface UpdateStatusDto {
  state: UpdateStateKey
  autoApplySupported: boolean
  updateMode?: 'portable' | 'overlay' | 'manual' | string
  runMode: string
  platformOs?: 'win' | 'mac' | 'linux' | 'other' | string
  platformArch?: 'x64' | 'arm64' | 'other' | string
  currentVersion: string
  shellVersion: string
  latestVersion: string | null
  updateAvailable: boolean
  shellUpgradeRequired: boolean
  shellUpgradeOptional: boolean
  minShellVersion: string | null
  publishedAt: string | null
  releasePageUrl: string | null
  fullPackageUrl: string | null
  recommendedDownloadUrl?: string | null
  recommendedDownloadLabel?: string | null
  highlights: string[]
  changedComponents: ComponentDiffItem[]
  totalDownloadBytes: number
  downloadedBytes: number
  progressPercent: number
  currentFile: string | null
  checkedAt: string | null
  errorMessage: string | null
  busyReason: string | null
  autoCheckEnabled: boolean
  autoCheckConfigurable?: boolean
  revision?: number
  serverStartedAt?: number
  lastOutcome: LastUpdateOutcome | null
}

export const UPDATE_STATUS_CHANGED_EVENT = 'zeqi-update-status-changed'
export const OPEN_UPDATE_MODAL_EVENT = 'zeqi-open-update-modal'
export const SKIPPED_UPDATE_VERSION_KEY = 'zeqi_skipped_update_version_v1'

export function notifyUpdateStatusChanged(status: UpdateStatusDto) {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent<UpdateStatusDto>(UPDATE_STATUS_CHANGED_EVENT, { detail: status }))
}

export function requestOpenUpdateModal() {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent(OPEN_UPDATE_MODAL_EVENT))
}

export function readSkippedUpdateVersion(): string | null {
  if (typeof window === 'undefined') return null
  try {
    return window.localStorage.getItem(SKIPPED_UPDATE_VERSION_KEY)
  } catch {
    return null
  }
}

export function writeSkippedUpdateVersion(version: string | null) {
  if (typeof window === 'undefined') return
  try {
    if (version) {
      window.localStorage.setItem(SKIPPED_UPDATE_VERSION_KEY, version)
    } else {
      window.localStorage.removeItem(SKIPPED_UPDATE_VERSION_KEY)
    }
  } catch {
    // 忽略无痕模式存储异常
  }
}

export function latestUpdateStatus(current: UpdateStatusDto | null, incoming: UpdateStatusDto | null) {
  if (!incoming) return current
  if (current) {
    if (current.serverStartedAt != null && incoming.serverStartedAt != null
        && current.serverStartedAt !== incoming.serverStartedAt) {
      return current.serverStartedAt > incoming.serverStartedAt ? current : incoming
    }
    if (current.revision != null && incoming.revision != null && current.revision > incoming.revision) return current
  }
  return incoming
}

function postUpdate(action: string, body?: object) {
  return fetch(`${API_BASE}/api/system/update/${action}`, {
    method: 'POST',
    cache: 'no-store',
    headers: body
      ? { 'X-ZeQi-Request': '1', 'Content-Type': 'application/json' }
      : { 'X-ZeQi-Request': '1' },
    body: body ? JSON.stringify(body) : undefined,
  })
}

export function formatByteSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

async function parseUpdateResponse(res: Response): Promise<UpdateStatusDto | null> {
  if (!res.ok) return null
  const data = (await res.json().catch(() => null)) as { success?: boolean; update?: UpdateStatusDto } | null
  return data?.success && data.update ? data.update : null
}

export async function fetchUpdateStatus(signal?: AbortSignal): Promise<UpdateStatusDto | null> {
  try {
    const res = await fetch(`${API_BASE}/api/system/update/status`, { cache: 'no-store', signal })
    return await parseUpdateResponse(res)
  } catch {
    return null
  }
}

export async function triggerUpdateCheck(): Promise<UpdateStatusDto | null> {
  const res = await postUpdate('check')
  return parseUpdateResponse(res)
}

export async function triggerUpdateDownload(): Promise<{ ok: boolean; update: UpdateStatusDto | null; message?: string }> {
  const res = await postUpdate('download')
  const data = (await res.json().catch(() => null)) as {
    success?: boolean
    update?: UpdateStatusDto
    message?: string
  } | null
  return {
    ok: Boolean(res.ok && data?.success),
    update: data?.update ?? null,
    message: data?.message,
  }
}

export async function cancelUpdateDownload(): Promise<UpdateStatusDto | null> {
  const res = await postUpdate('cancel')
  return parseUpdateResponse(res)
}

export async function applyDownloadedUpdate(
  mode: 'NOW' | 'NEXT_BOOT'
): Promise<{ ok: boolean; busy?: boolean; message: string }> {
  const res = await postUpdate('apply', { mode })
  const data = (await res.json().catch(() => null)) as {
    success?: boolean
    busy?: boolean
    message?: string
  } | null
  return {
    ok: Boolean(res.ok && data?.success),
    busy: Boolean(data?.busy || res.status === 409),
    message: data?.message || (res.ok ? '已提交更新请求' : `操作失败（HTTP ${res.status}）`),
  }
}

export async function dismissUpdateOutcome(): Promise<UpdateStatusDto | null> {
  const res = await postUpdate('dismiss-outcome')
  return parseUpdateResponse(res)
}

export async function saveUpdateSettings(autoCheckEnabled: boolean): Promise<UpdateStatusDto | null> {
  return parseUpdateResponse(await postUpdate('settings', { autoCheckEnabled }))
}
