export type SmartFillMatchSource =
  | 'AI_EXTRACTED'
  | 'LOCAL_FALLBACK'
  | 'LOCAL_RULE'
  | 'KEPT_EXISTING'
  | string

export type SmartFillItemResult = {
  trackId: number
  trackName: string
  status: 'FILLED' | 'KEPT_EXISTING' | 'SKIPPED_CROSS_DOMAIN' | 'NEEDS_CONFIRMATION' | string
  relevance: string
  matchSource?: SmartFillMatchSource | null
  fallbackReason?: string | null
  appliedCoreSkills: string[]
  appliedBonusSkills: string[]
  boundResume: boolean
  reason: string
}

export type SmartFillResult = {
  resumeId: number
  resumeTitle: string
  mode: string
  modelUsed?: string | null
  filledCount: number
  keptExistingCount: number
  skippedCrossDomainCount: number
  fallbackCount?: number
  aiTimedOutOrFailed?: boolean
  aiFallbackReason?: string | null
  items: SmartFillItemResult[]
  message: string
}

export function mergeSmartFillResult(previous: SmartFillResult | null, incoming: SmartFillResult): SmartFillResult {
  if (previous?.resumeId !== incoming.resumeId) return incoming

  const byTrack = new Map(previous.items.map((item) => [item.trackId, item]))
  for (const item of incoming.items) byTrack.set(item.trackId, item)
  const items = [...byTrack.values()]
  const fallbackCount = items.filter((item) => item.matchSource === 'LOCAL_FALLBACK').length
  return {
    ...incoming,
    mode: items.some((item) => item.matchSource === 'AI_EXTRACTED') ? 'AI_MATCHED' : 'LOCAL_MATCHED',
    modelUsed: incoming.modelUsed?.trim() ? incoming.modelUsed : previous.modelUsed,
    filledCount: items.filter((item) => item.status === 'FILLED').length,
    keptExistingCount: items.filter((item) => item.status === 'KEPT_EXISTING').length,
    skippedCrossDomainCount: items.filter((item) => item.status === 'SKIPPED_CROSS_DOMAIN').length,
    fallbackCount,
    aiTimedOutOrFailed: fallbackCount > 0 && Boolean(incoming.aiTimedOutOrFailed || previous.aiTimedOutOrFailed),
    aiFallbackReason: fallbackCount > 0 ? incoming.aiFallbackReason ?? previous.aiFallbackReason : null,
    items,
  }
}

export type ResumeSyncStage =
  | 'FETCHING'
  | 'SAVED_LOCAL'
  | 'AI_PARSING'
  | 'AUTO_FILLING'
  | 'REVIEW_REQUIRED'
  | 'DONE'
  | 'FAILED'
  | string

export type OnboardingResumeSyncTask = {
  taskId: string
  platform: string
  running: boolean
  stage: ResumeSyncStage
  useAi: boolean
  message: string
  resumeId?: number | null
  resumeTitle?: string | null
  parseMode?: string | null
  modelUsed?: string | null
  reusedExisting?: boolean
  aiFallback?: boolean
  detectedAttachments?: string[]
  autoFillRequested?: boolean
  autoFillTrackIds?: number[]
  autoFillUseAi?: boolean
  updatedAt: number
  version?: number
}

export type OnboardingSmartFillTask = {
  taskId: string
  running: boolean
  stage: 'RUNNING' | 'DONE' | 'FAILED' | string
  useAi: boolean
  resumeId?: number | null
  resumeTitle?: string | null
  trackIds?: number[]
  message: string
  result?: SmartFillResult | null
  recalculatedCount?: number
  updatedAt: number
  version?: number
}

export type OnboardingTasksSnapshot = {
  resumeSyncs: Record<string, OnboardingResumeSyncTask>
  latestResumeSync: OnboardingResumeSyncTask | null
  smartFill: OnboardingSmartFillTask | null
  version?: number
}

export type OnboardingTasksUpdate = OnboardingTasksSnapshot | {
  resumeSync?: OnboardingResumeSyncTask | null
  smartFill?: OnboardingSmartFillTask | null
}

type OnboardingTask = OnboardingResumeSyncTask | OnboardingSmartFillTask

function isNewerTask(incoming: OnboardingTask, previous: OnboardingTask | null | undefined): boolean {
  if (!previous) return true
  const sameTask = incoming.taskId === previous.taskId
  if (sameTask && !previous.running && incoming.running) return false
  if (incoming.version !== undefined && previous.version !== undefined && incoming.version !== previous.version) {
    return incoming.version > previous.version
  }
  if (incoming.updatedAt !== previous.updatedAt) return incoming.updatedAt > previous.updatedAt
  return sameTask && previous.running && !incoming.running
}

export function mergeOnboardingTasksSnapshot(
  previous: OnboardingTasksSnapshot,
  incoming: OnboardingTasksUpdate,
): OnboardingTasksSnapshot {
  const full = 'resumeSyncs' in incoming
  if (full && incoming.version !== undefined) {
    return previous.version !== undefined && incoming.version < previous.version ? previous : incoming
  }

  // 没有可比较版本的局部响应不能恢复整包已清除的任务。
  const followsSnapshot = (task: OnboardingTask) =>
    previous.version === undefined || (task.version !== undefined && task.version > previous.version)

  const resumeUpdates = full
    ? Object.values(incoming.resumeSyncs)
    : incoming.resumeSync ? [incoming.resumeSync] : []
  let next = previous
  for (const task of resumeUpdates) {
    if (!followsSnapshot(task) || !isNewerTask(task, next.resumeSyncs[task.platform])) continue
    next = {
      ...next,
      resumeSyncs: { ...next.resumeSyncs, [task.platform]: task },
      latestResumeSync: isNewerTask(task, next.latestResumeSync) ? task : next.latestResumeSync,
      version: task.version === undefined ? next.version : Math.max(task.version, next.version ?? 0),
    }
  }
  const smartFill = incoming.smartFill
  if (smartFill && followsSnapshot(smartFill) && isNewerTask(smartFill, next.smartFill)) {
    next = {
      ...next,
      smartFill,
      version: smartFill.version === undefined ? next.version : Math.max(smartFill.version, next.version ?? 0),
    }
  }
  return next
}

export function getRunningResumeSyncTasks(
  snapshot: OnboardingTasksSnapshot | null | undefined
): OnboardingResumeSyncTask[] {
  if (!snapshot?.resumeSyncs) return []
  return Object.values(snapshot.resumeSyncs).filter((t) => Boolean(t?.running))
}

export function formatResumeSyncStageShort(stage: ResumeSyncStage): string {
  switch (stage) {
    case 'FETCHING':
      return '正在读取…'
    case 'SAVED_LOCAL':
      return '已保存…'
    case 'AI_PARSING':
      return 'AI 整理中…'
    case 'AUTO_FILLING':
      return '自动填充中…'
    case 'DONE':
      return '已完成'
    case 'REVIEW_REQUIRED':
      return '待核对'
    case 'FAILED':
      return '未完成'
    default:
      return '处理中…'
  }
}

export function countNeedsConfirmation(result: SmartFillResult | null | undefined): number {
  return getPendingSmartFillTrackIds(result).length
}

export function getPendingSmartFillTrackIds(result: SmartFillResult | null | undefined): number[] {
  return result?.items?.filter((item) => item.status === 'NEEDS_CONFIRMATION').map((item) => item.trackId) ?? []
}
