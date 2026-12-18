export const OFFERS_BADGE_REFRESH_EVENT = 'zeqi:offers-badge-refresh'

export type OffersBadgeSummary = {
  unreadThreadCount: number
  unreadMessageCount: number
  interviewInviteCount: number
  upcomingInterviewCount: number
  highPriorityCount: number
  pendingCount: number
  actionablePendingCount: number
  suspectedNoiseCount: number
  awaitingReplyCount?: number
  badgeTone: 'urgent' | 'normal' | 'none' | string
  badgeNumber: number
  tooltipSummary: string
  syncRunning: boolean
  lastAutoSyncAt?: string | null
}

export type CommAutoSyncConfig = {
  syncAfterScan: boolean
  syncOnPageOpen: boolean
  periodicEnabled: boolean
  intervalMinutes: number
  activeHours: string
  avoidInterruptingUser?: boolean
  lastAutoSyncAt?: string | null
  lastAutoSyncMessage?: string | null
}

/**
 * 通知侧边栏立即刷新「面试与 Offer」气泡计数（在认领、忽略、批量清理、同步或改阶段后调用）。
 */
export function notifyOffersBadgeRefresh(): void {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent(OFFERS_BADGE_REFRESH_EVENT))
}
