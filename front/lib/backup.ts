import { API_BASE } from '@/lib/api'

export interface RollbackBackupSummary {
  fileName: string
  sizeBytes: number
  createdAt: string
}

export interface BackupOverviewDto {
  success: boolean
  appVersion: string
  runMode: string
  dataRootDisplay: string
  backupDirDisplay: string
  dbSizeBytes: number
  resumeFileCount: number
  bossResumeFileCount: number
  intelImageFileCount: number
  totalEstimatedBytes: number
  busyReason: string | null
  restartRequiredPending?: boolean
  recentRollbackBackups: RollbackBackupSummary[]
}

export interface TableRowSummary {
  jobsCount: number
  resumesCount: number
  tracksCount: number
  intelLogsCount: number
  trackerCount: number
}

export interface RestoreInspectDto {
  success: boolean
  message: string
  inspectToken: string
  expiresAt: string
  schemaVersion: number
  appVersion: string
  currentAppVersion: string
  versionCompatible: boolean
  versionWarning: string | null
  exportedAt: string
  sourceOs: string
  sourceRunMode: string
  includeSecrets: boolean
  fileCount: number
  dbSizeBytes: number
  resumeFileCount: number
  bossResumeFileCount: number
  intelImageFileCount: number
  totalSizeBytes: number
  tableRowSummary: TableRowSummary
  busyReason: string | null
  warnings: string[]
}

export interface RestoreApplyDto {
  success: boolean
  message: string
  rollbackBackupFileName?: string | null
  rollbackBackupPath?: string | null
  restoredFilesCount?: number
  restoredVersion?: string | null
  includeSecrets?: boolean
  restartRecommended?: boolean
  rolledBack?: boolean
  busy?: boolean
}

export function formatBackupBytes(bytes?: number | null): string {
  const n = Number(bytes ?? 0)
  if (!Number.isFinite(n) || n <= 0) return '0 B'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  if (n < 1024 * 1024 * 1024) return `${(n / (1024 * 1024)).toFixed(2)} MB`
  return `${(n / (1024 * 1024 * 1024)).toFixed(2)} GB`
}

export async function fetchBackupOverview(signal?: AbortSignal): Promise<BackupOverviewDto> {
  const res = await fetch(`${API_BASE}/api/backup/overview`, {
    cache: 'no-store',
    signal,
  })
  const data = await res.json().catch(() => null)
  if (!res.ok || !data?.success) {
    throw new Error(data?.message || `读取备份概览失败（HTTP ${res.status}）`)
  }
  return data as BackupOverviewDto
}

export async function downloadBackupArchive(includeSecrets: boolean): Promise<{ fileName: string; sizeBytes: number }> {
  const res = await fetch(`${API_BASE}/api/backup/export?includeSecrets=${includeSecrets ? 'true' : 'false'}`, {
    method: 'POST',
    headers: {
      'X-ZeQi-Request': '1',
    },
    cache: 'no-store',
  })
  if (!res.ok) {
    const err = await res.json().catch(() => null)
    throw new Error(err?.message || `导出备份包失败（HTTP ${res.status}）`)
  }
  const blob = await res.blob()
  const disposition = res.headers.get('content-disposition') || ''
  let fileName = `zeqi-backup${includeSecrets ? '-with-secrets' : ''}.zip`
  const utf8Match = disposition.match(/filename\*=UTF-8''([^;\s]+)/i)
  const plainMatch = disposition.match(/filename="?([^";\n]+)"?/i)
  if (utf8Match?.[1]) {
    try {
      fileName = decodeURIComponent(utf8Match[1])
    } catch {
      fileName = utf8Match[1]
    }
  } else if (plainMatch?.[1]) {
    fileName = plainMatch[1]
  }

  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = fileName
  a.rel = 'noopener'
  a.style.display = 'none'
  document.body.appendChild(a)
  a.click()
  a.remove()
  // 延迟 30 秒再释放 Blob URL，避免桌面 WebView / 部分浏览器在下载流接管前被同步销毁导致下载截断
  setTimeout(() => URL.revokeObjectURL(url), 30_000)
  return { fileName, sizeBytes: blob.size }
}

export async function inspectBackupArchive(file: File): Promise<RestoreInspectDto> {
  const res = await fetch(`${API_BASE}/api/backup/inspect`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/zip',
      'X-ZeQi-Request': '1',
    },
    body: file,
    cache: 'no-store',
  })
  const data = await res.json().catch(() => null)
  if (!res.ok || !data?.success) {
    throw new Error(data?.message || `备份包校验未通过（HTTP ${res.status}）`)
  }
  return data as RestoreInspectDto
}

export async function applyBackupRestore(inspectToken: string): Promise<RestoreApplyDto> {
  const res = await fetch(`${API_BASE}/api/backup/restore`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-ZeQi-Request': '1',
    },
    body: JSON.stringify({
      inspectToken,
      confirmed: true,
    }),
    cache: 'no-store',
  })
  const data = await res.json().catch(() => null)
  if (!res.ok || !data?.success) {
    throw new Error(data?.message || `恢复失败（HTTP ${res.status}）`)
  }
  return data as RestoreApplyDto
}
