'use client'

import { Suspense, useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import Link from 'next/link'
import { useSearchParams } from 'next/navigation'
import { Button } from '@/components/ui/button'
import { Card } from '@/components/ui/card'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Input } from '@/components/ui/input'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { useAiActionConfirm } from '@/app/components/useAiActionConfirm'
import { emitJobFeedbackPrompt } from '@/app/components/FeedbackReasonToast'
import { FloatingTabBar, FloatingTopBar, floatingTabButtonClass } from '@/app/components/FloatingTopBar'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import SpotlightTour, { type SpotlightStep, useSpotlightTourOnce } from '@/app/components/SpotlightTour'
import { getTrackColorStyle } from '@/app/preferences/components/job-track-types'
import { API_BASE } from '@/lib/api'
import { handleControlledJobLinkClick } from '@/lib/controlled-browser'
import { isImeSafeEnter } from '@/lib/utils'
import { enqueueAnalysisGroups } from '@/lib/analysis-tasks'
import { getPlatformDescriptor, type PlatformId } from '@/lib/platforms'
import { OFFERS_BADGE_REFRESH_EVENT, notifyOffersBadgeRefresh, type CommAutoSyncConfig } from '@/lib/offers-badge'
import CommAutoSyncPopover from './components/CommAutoSyncPopover'
import CommReplyAdvisorModal, { type CommReplySnapshotRef } from './components/CommReplyAdvisorModal'
import {
  RejectionReviewCard,
  RejectionSummaryPanel,
  type AiRejectionInsight,
  type RejectionReview,
  type RejectionReviewSummary,
} from './components/RejectionReviewCard'
import SponsorModal from '@/app/env-config/components/SponsorModal'
import {
  isChatFirstPlatform,
  RESUME_SENT_OPTIONS,
  resumeSentBadgeMeta,
  trackerStageLabel,
  trackerStageMeta,
  TRACKER_STAGES,
  type ApplicationStage,
  type ApplicationTracker,
  type ResumeSentStatus,
} from '@/app/boss/analysis/ApplicationTrackerBar'
import JobIntelPanel, { type ScoreDiff } from '@/app/boss/analysis/JobIntelPanel'
import NegotiationCard from '@/app/boss/analysis/NegotiationCard'
import Radar10DimChart, { type RadarCompareSeries } from '@/app/boss/analysis/Radar10DimChart'
import BossJobDetailDrawer, {
  type BossJob,
  type DimensionScore,
  type DrawerTab,
  type UserPreferenceHint,
} from '@/app/boss/analysis/BossJobDetailDrawer'
import type { RedFlagItem } from '@/app/boss/analysis/AiDeepReportPanel'
import {
  AlertTriangle,
  ArrowRight,
  Ban,
  BookOpen,
  CalendarClock,
  Check,
  ChevronDown,
  ChevronUp,
  Coffee,
  ExternalLink,
  FileText,
  Inbox,
  Layers,
  Loader2,
  Lock,
  MessageSquare,
  MessageSquarePlus,
  Plus,
  RefreshCw,
  RotateCcw,
  Save,
  Scale,
  Search,
  ShieldCheck,
  Sparkles,
  Trash2,
  Trophy,
  Wallet,
  X,
} from 'lucide-react'

type PlatformCommSnapshot = {
  id: number
  platform: PlatformId
  platformLabel: string
  externalThreadKey: string
  externalJobKey?: string | null
  matchedJobKey?: string | null
  matchedSourceRowId?: number | null
  matchedLocalJob: boolean
  hasLocalJd?: boolean
  jobAvailabilityStatus?: 'ACTIVE' | 'CLOSED_CONFIRMED' | 'MANUAL_CLOSED' | 'LINK_INVALID' | 'UNKNOWN' | string | null
  jobAvailabilityLabel?: string | null
  jobAvailabilityNote?: string | null
  hasDirectDetailUrl?: boolean
  companyName?: string | null
  jobName?: string | null
  salaryText?: string | null
  hrName?: string | null
  hrTitle?: string | null
  commStatus: string
  commStatusLabel: string
  unreadCount: number
  lastMessagePreview?: string | null
  lastMessageFromHr: boolean
  lastActivityAt?: string | null
  lastActivityLabel?: string | null
  externalUrl?: string | null
  chatUrl?: string | null
  claimStatus: string
  rawSource?: string | null
  cardType?: string | null
  cardTypeLabel?: string | null
  followupState?: string | null
  followupStateLabel?: string | null
  manualFollowupLocked?: boolean
  lastSyncedAt?: string | null
  suspectedNoise?: boolean
  noiseReason?: string | null
  matchesTrackKeyword?: boolean
  matchedTrackName?: string | null
  matchedTrackColor?: string | null
}

type PlatformCommSyncState = {
  platform: PlatformId
  platformLabel: string
  loggedIn: boolean
  savedSession: boolean
  lastSyncedAt?: string | null
  lastStatus?: string | null
  lastMessage?: string | null
  fetchedCount: number
  unreadTotal: number
  unreadThreadCount?: number
  autoAdvancedCount: number
  pendingInboxCount: number
  cooldownRemainingSeconds: number
}

function commSyncBlockReason(state?: PlatformCommSyncState): string | null {
  if (!state) return '正在确认平台状态'
  if (!state.loggedIn && !state.savedSession) return '请先前往对应平台页完成登录'
  if (state.cooldownRemainingSeconds > 0) {
    return `防风控冷却中，约 ${state.cooldownRemainingSeconds} 秒后可再次同步`
  }
  return null
}

type WorkspaceItem = {
  platform: PlatformId
  platformLabel: string
  jobId: number | null
  jobKey: string
  trackId?: number | null
  companyName: string
  jobName: string
  location?: string
  listedSalary?: string
  stage?: string | null
  stageLabel?: string
  resumeSentStatus?: string | null
  resumeSentLabel?: string | null
  interviewRound?: string | null
  nextActionAt?: string | null
  salaryNotes?: string | null
  userNotes?: string | null
  tracked: boolean
  totalScore?: number | null
  grade?: string | null
  evalStage?: string | null
  coverageRatio?: number | null
  intelCount: number
  hasUnappliedIntel: boolean
  redFlagCount: number
  latestDiff?: ScoreDiff | null
  annualCashMidWan?: number | null
  effectiveHourlyWageYuan?: number | null
  compensationSource?: string
  workScheduleLabel?: string
  updatedAt?: string | null
  externalUrl?: string | null
  rejectionReview?: RejectionReview | null
  tracker?: ApplicationTracker | null
  latestComm?: PlatformCommSnapshot | null
}

type WorkspaceData = {
  totalCount: number
  interviewingCount: number
  offerCount: number
  repliedCount: number
  rejectedCount?: number
  intelEnrichedCount: number
  rejectionSummary?: RejectionReviewSummary | null
  stageCounts: Record<string, number>
  items: WorkspaceItem[]
  aiConfigured: boolean
  totalUnreadCommCount?: number
  commSyncStates?: PlatformCommSyncState[]
  pendingCommItems?: PlatformCommSnapshot[]
}

type CandidateItem = {
  platform: PlatformId
  platformLabel: string
  jobId: number
  jobKey: string
  companyName: string
  jobName: string
  salary?: string
  location?: string
  deliveryStatus?: string
  totalScore?: number | null
  grade?: string | null
  trackId?: number | null
  trackingStatus?: 'ACTIVE' | 'REMOVED' | null
  removedAt?: string | null
}

type OfferRef = {
  platform: PlatformId
  jobId: number
  jobKey: string
  trackId?: number | null
}
type TrackerChanges = {
  stage?: ApplicationStage
  resumeSentStatus?: ResumeSentStatus
  interviewRound?: string
  nextActionAt?: string
  salaryNotes?: string
  userNotes?: string
  unlockStage?: boolean
}

type CompareItem = {
  compositeId: string
  platform: PlatformId
  platformLabel: string
  jobId: number
  jobKey: string
  trackId?: number | null
  companyName: string
  jobName: string
  location?: string
  stage?: string | null
  stageLabel?: string
  listedSalary?: string
  totalScore?: number | null
  grade?: string | null
  evalStage?: string | null
  coverageRatio?: number | null
  scoredCount: number
  totalDimensionCount: number
  riskPenalty?: number | null
  dimensions: Record<string, DimensionScore>
  annualCashLowWan?: number | null
  annualCashMidWan?: number | null
  effectiveHourlyWageYuan?: number | null
  workOnlyHourlyWageYuan?: number | null
  compensationSource?: string
  marketPositionLabel?: string
  workScheduleLabel?: string
  commuteMinutesOneWay?: number | null
  probationSummary?: string
  offerDeadline?: string | null
  intelCount: number
  verifiedIntelHighlights: string[]
  pros: string[]
  cons: string[]
  redFlags: RedFlagItem[]
  latestDiff?: ScoreDiff | null
}

type DecisionSummary = {
  focusMode: string
  focusModeLabel: string
  recommendedCompositeId?: string | null
  recommendedLabel?: string | null
  cashWinnerLabel?: string
  hourlyWinnerLabel?: string
  scoreWinnerLabel?: string
  lowRiskWinnerLabel?: string
  tradeOffBullets: string[]
  blindSpotWarnings: string[]
  aiExecutiveReport?: string | null
  modelUsed?: string | null
  generatedAt?: string | null
}

type CompareResponse = {
  items: CompareItem[]
  decisionSummary: DecisionSummary
  aiConfigured: boolean
}

type FocusMode = 'BALANCED' | 'CASH_WLB' | 'GROWTH_PLATFORM'
type MainTab = 'follow' | 'comm' | 'compare'
type CommClaimFilter = 'PENDING' | 'LINKED' | 'DISMISSED' | 'ALL'

type CommFeedData = {
  receivedAt: number
  items: PlatformCommSnapshot[]
  statusCounts: Record<string, number>
  platformCounts: Record<string, number>
  platformStates: PlatformCommSyncState[]
  totalUnreadCount: number
  urgentCommCount: number
  syncRunning: boolean
}

const STAGE_FILTERS = [
  { key: 'ALL', label: '全部' },
  { key: 'ACTIVE', label: '进行中' },
  { key: 'INTERVIEW', label: '面试中' },
  { key: 'OFFER', label: '已拿 Offer' },
  { key: 'INTEL', label: '已有情报' },
  { key: 'REJECTED', label: '未通过复盘' },
  { key: 'CLOSED', label: '已结束' },
] as const

const OFFER_CELEBRATION_SEEN_KEY = 'zeqi_offer_celebration_seen_v1'

const COMM_CLAIM_FILTERS: { key: CommClaimFilter; label: string }[] = [
  { key: 'PENDING', label: '待认领' },
  { key: 'LINKED', label: '已入跟进' },
  { key: 'DISMISSED', label: '已忽略' },
  { key: 'ALL', label: '全部' },
]

const COMPARE_COLORS = ['#196b67', '#2563eb', '#d97706', '#7c3aed', '#e11d48']

function compositeKey(platform: string, jobId: number) {
  return `${platform}:${jobId}`
}

function offerKey(item: { platform: string; jobKey: string }) {
  return `${item.platform}:${item.jobKey}`
}

function splitSearchTerms(raw: string): string[] {
  return raw
    .trim()
    .toLowerCase()
    .split(/\s+/)
    .filter(Boolean)
}

function matchesSearchTerms(terms: string[], fields: Array<string | null | undefined>): boolean {
  if (terms.length === 0) return true
  const haystack = fields
    .filter((v): v is string => typeof v === 'string' && v.length > 0)
    .join(' ')
    .toLowerCase()
  if (!haystack) return false
  return terms.every((term) => haystack.includes(term))
}

function safeHttpUrl(url?: string | null): string | null {
  if (!url) return null
  const trimmed = url.trim()
  return /^https?:\/\//i.test(trimmed) ? trimmed : null
}

function commStatusChipCls(status: string) {
  switch (status) {
    case 'INTERVIEW_INVITED':
      return 'border-violet-500/45 bg-violet-500/16 text-violet-800 dark:text-violet-200 font-semibold'
    case 'INTERESTED':
      return 'border-emerald-500/40 bg-emerald-500/14 text-emerald-800 dark:text-emerald-200 font-medium'
    case 'REPLIED':
      return 'border-sky-500/40 bg-sky-500/12 text-sky-800 dark:text-sky-200 font-medium'
    case 'VIEWED':
      return 'border-slate-300/80 dark:border-white/15 bg-slate-100/85 dark:bg-white/[0.06] text-foreground/75 font-normal'
    case 'REJECTED':
      return 'border-slate-200/90 dark:border-white/12 bg-slate-100/70 dark:bg-white/[0.04] text-muted-foreground/80 font-normal'
    default:
      return 'border-slate-200/90 dark:border-white/12 bg-slate-100/75 dark:bg-white/[0.05] text-muted-foreground font-normal'
  }
}

function resolveActivityFreshness(
  lastActivityAt?: string | null,
  lastActivityLabel?: string | null
): { text: string; cls: string } | null {
  const rawLabel = (lastActivityLabel || '').trim()
  const rawAt = (lastActivityAt || '').trim()
  if (!rawLabel && !rawAt) return null

  const now = new Date()
  const todayStart = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime()
  let parsedDate: Date | null = null

  if (rawAt) {
    const normalized = rawAt.includes('T') ? rawAt : rawAt.replace(' ', 'T')
    const d = new Date(normalized)
    if (!Number.isNaN(d.getTime())) {
      parsedDate = d
    }
  }
  if (parsedDate) {
    const targetStart = new Date(parsedDate.getFullYear(), parsedDate.getMonth(), parsedDate.getDate()).getTime()
    const daysAgo = Math.round((todayStart - targetStart) / 86_400_000)
    const dateLabel = `${parsedDate.getMonth() + 1}月${parsedDate.getDate()}日`
    if (daysAgo === 0) {
      const hour = String(parsedDate.getHours()).padStart(2, '0')
      const minute = String(parsedDate.getMinutes()).padStart(2, '0')
      const text = /[T ]\d{1,2}:\d{2}/.test(rawAt) ? `今天 ${hour}:${minute}` : '今天'
      return { text, cls: 'font-medium text-emerald-700 dark:text-emerald-300' }
    }
    if (daysAgo === 1) {
      return { text: '昨天', cls: 'font-medium text-teal-700 dark:text-teal-300' }
    }
    if (daysAgo >= 2 && daysAgo <= 7) {
      return { text: `${daysAgo}天前 · ${dateLabel}`, cls: 'text-foreground/75' }
    }
    if (daysAgo <= 14) {
      return { text: dateLabel, cls: 'text-muted-foreground' }
    }
    return {
      text: `${dateLabel}（${daysAgo}天前）`,
      cls: 'text-muted-foreground/55',
    }
  }

  if (/^(刚刚|今天(?:\s*\d{1,2}:\d{2})?|\d+分钟前|\d+小时前)$/.test(rawLabel)) {
    return { text: rawLabel, cls: 'font-medium text-emerald-700 dark:text-emerald-300' }
  }
  if (rawLabel.includes('昨天')) {
    return { text: rawLabel, cls: 'font-medium text-teal-700 dark:text-teal-300' }
  }
  return { text: rawLabel, cls: 'text-muted-foreground/80' }
}

function comparisonKey(refs: OfferRef[], mode: FocusMode) {
  return JSON.stringify([mode, refs.map(({ platform, jobId, jobKey, trackId }) => [platform, jobId, jobKey, trackId])])
}

function OffersWorkbenchInner() {
  const { privacyMode } = usePrivacy()
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()
  const searchParams = useSearchParams()

  const initialUrlTab = searchParams.get('tab')
  const urlPlatform = searchParams.get('platform')
  const urlJobId = Number(searchParams.get('jobId'))
  const urlTrackerId = Number(searchParams.get('trackerId'))
  const deepLinkKey = Number.isSafeInteger(urlTrackerId) && urlTrackerId > 0
    ? `tracker:${urlTrackerId}`
    : urlPlatform && Number.isSafeInteger(urlJobId) && urlJobId > 0 ? compositeKey(urlPlatform, urlJobId) : null
  const [mainTab, setMainTab] = useState<MainTab>(
    initialUrlTab === 'compare'
      ? 'compare'
      : initialUrlTab === 'follow' || deepLinkKey != null
      ? 'follow'
      : 'comm'
  )
  const [stageFilter, setStageFilter] = useState<string>('ALL')
  const [resumeFilter, setResumeFilter] = useState<'ALL' | 'NOT_SENT' | 'UNCONFIRMED' | 'IMAGE_SENT' | 'RESUME_SENT'>('ALL')
  const [followKeyword, setFollowKeyword] = useState('')
  const deferredFollowKeyword = useDeferredValue(followKeyword)
  const followSearchTerms = useMemo(() => splitSearchTerms(deferredFollowKeyword), [deferredFollowKeyword])
  const hasFollowSearch = followSearchTerms.length > 0
  const [loading, setLoading] = useState(true)
  const [workspace, setWorkspace] = useState<WorkspaceData | null>(null)
  const [selectedKey, setSelectedKey] = useState<string | null>(null)
  const [detailSubTab, setDetailSubTab] = useState<'intel' | 'negotiation' | 'review'>('intel')
  const [aiRejectionInsight, setAiRejectionInsight] = useState<AiRejectionInsight | null>(null)
  const [generatingRejectionAi, setGeneratingRejectionAi] = useState(false)
  const [detailRefreshTick, setDetailRefreshTick] = useState(0)
  const [notice, setNotice] = useState<{ ok: boolean; text: string } | null>(null)
  const [offerCelebration, setOfferCelebration] = useState<{ companyName: string; jobName: string } | null>(null)
  const [sponsorModalOpen, setSponsorModalOpen] = useState(false)
  const stageFilterRef = useRef('ALL')
  const workspaceReqSeq = useRef(0)
  const deepLinkConsumed = useRef<string | null>(null)
  const focusAfterJoin = useRef<string | null>(null)

  // 多 Offer 横向对比篮子（支持 2~5 项）
  const [compareRefs, setCompareRefs] = useState<OfferRef[]>([])
  const [focusMode, setFocusMode] = useState<FocusMode>('BALANCED')
  const [comparing, setComparing] = useState(false)
  const [generatingAiReport, setGeneratingAiReport] = useState(false)
  const [comparisonResult, setComparisonResult] = useState<{ key: string; result: CompareResponse } | null>(null)
  const comparison = comparisonResult?.key === comparisonKey(compareRefs, focusMode) ? comparisonResult.result : null
  const compareReqSeq = useRef(0)

  // 从岗位库添加跟进 / 对比弹窗
  const [pickerOpen, setPickerOpen] = useState(false)
  const [pickerPurpose, setPickerPurpose] = useState<'follow' | 'compare'>('follow')
  const [pickerFilter, setPickerFilter] = useState<'all' | 'removed'>('all')
  const [removedCandidateCount, setRemovedCandidateCount] = useState(0)
  const [pickerQuery, setPickerQuery] = useState('')
  const [pickerLoading, setPickerLoading] = useState(false)
  const [candidates, setCandidates] = useState<CandidateItem[]>([])
  const [pickerError, setPickerError] = useState('')
  const candidateReqSeq = useRef(0)
  const [addingCandidateKey, setAddingCandidateKey] = useState<string | null>(null)

  // 专属进度栏：快捷阶段切换 + 面试节点微编辑
  const [stageUpdating, setStageUpdating] = useState(false)
  const [editingSchedule, setEditingSchedule] = useState(false)
  const [draftRound, setDraftRound] = useState('')
  const [draftNextAction, setDraftNextAction] = useState('')
  const [draftOffDbSalaryNotes, setDraftOffDbSalaryNotes] = useState('')
  const [draftOffDbUserNotes, setDraftOffDbUserNotes] = useState('')

  // T-16：独立「平台动态」Tab（全量收件箱筛选、单平台/全部只读同步、找回误忽略与一键转情报）
  const [syncingComm, setSyncingComm] = useState(false)
  const [syncingTarget, setSyncingTarget] = useState<'ALL' | PlatformId | null>(null)
  const [commClaimFilter, setCommClaimFilter] = useState<CommClaimFilter>('PENDING')
  const [commFollowupFilter, setCommFollowupFilter] = useState<'ALL' | 'AWAITING_YOU' | 'FOLLOWUP_DUE'>('ALL')
  const [commKeyword, setCommKeyword] = useState('')
  const deferredCommKeyword = useDeferredValue(commKeyword)
  const commSearchTerms = useMemo(() => splitSearchTerms(deferredCommKeyword), [deferredCommKeyword])
  const hasCommSearch = commSearchTerms.length > 0
  const [replyAdvisorSnapshot, setReplyAdvisorSnapshot] = useState<CommReplySnapshotRef | null>(null)
  const [commPlatformFilter, setCommPlatformFilter] = useState<'ALL' | PlatformId>('ALL')
  const commFiltersRef = useRef({ platform: commPlatformFilter, claimStatus: commClaimFilter })
  const [commFeed, setCommFeed] = useState<CommFeedData | null>(null)
  const [upcomingInterviewCount, setUpcomingInterviewCount] = useState(0)
  const [commClock, setCommClock] = useState(0)
  const [commLoading, setCommLoading] = useState(false)
  const commReqSeq = useRef(0)
  const [commActionBusyId, setCommActionBusyId] = useState<number | null>(null)
  const [selectedPendingIds, setSelectedPendingIds] = useState<number[]>([])
  const [batchDismissBusy, setBatchDismissBusy] = useState(false)
  const [showSuspectedNoise, setShowSuspectedNoise] = useState(false)
  const [autoSyncConfig, setAutoSyncConfig] = useState<CommAutoSyncConfig>({
    syncAfterScan: true,
    syncOnPageOpen: true,
    periodicEnabled: true,
    intervalMinutes: 60,
    activeHours: '08:00-23:00',
    avoidInterruptingUser: true,
    lastAutoSyncAt: null,
    lastAutoSyncMessage: null,
  })
  const [savingAutoSync, setSavingAutoSync] = useState(false)
  const [autoSyncConfigReady, setAutoSyncConfigReady] = useState(false)
  const [autoSyncDeferredHint, setAutoSyncDeferredHint] = useState<string | null>(null)
  const [hasDeferredAutoSync, setHasDeferredAutoSync] = useState(false)
  const autoSyncConfigSeq = useRef(0)
  const autoSyncSavingRef = useRef(false)
  const pageOpenAutoSyncRequest = useRef<Promise<boolean> | null>(null)
  const lastPageOpenAutoSyncAtRef = useRef(0)
  const [intelPrefill, setIntelPrefill] = useState<{ key: string; seq: number; sourceType?: string; content: string } | null>(null)

  // T-16 右侧滑出 JD 详情抽屉（库内岗直开 BossJobDetailDrawer；库外打招呼岗先展示全文与一键只读拉取 JD 并原地升级）
  const [commDrawerSnapId, setCommDrawerSnapId] = useState<number | null>(null)
  const [commDrawerJob, setCommDrawerJob] = useState<BossJob | null>(null)
  const [commDrawerTab, setCommDrawerTab] = useState<DrawerTab>('jd')
  const [commDrawerLoading, setCommDrawerLoading] = useState(false)
  const [commDrawerFallbackReady, setCommDrawerFallbackReady] = useState(false)
  const [commDrawerSkipEnterAnim, setCommDrawerSkipEnterAnim] = useState(false)
  const [commDrawerFetchingJd, setCommDrawerFetchingJd] = useState(false)
  const [commDrawerError, setCommDrawerError] = useState<string | null>(null)
  const [drawerUpdatingObsId, setDrawerUpdatingObsId] = useState<number | null>(null)
  const [drawerBlacklistingComp, setDrawerBlacklistingComp] = useState<string | null>(null)
  const [drawerAiRefreshKey, setDrawerAiRefreshKey] = useState(0)
  const commDrawerDelayTimerRef = useRef<number | null>(null)
  const commDrawerWasVisibleRef = useRef(false)
  const [prefHint, setPrefHint] = useState<UserPreferenceHint>({
    coreSkills: [],
    bonusSkills: [],
    preferredDistricts: [],
    dimensionWeights: {},
  })
  const drawerReqSeq = useRef(0)
  const prefLoadedRef = useRef(false)

  // 移出跟进确认弹窗（支持可选清空笔记与情报）
  const [removeTarget, setRemoveTarget] = useState<WorkspaceItem | null>(null)
  const [purgeOnRemove, setPurgeOnRemove] = useState(false)
  const [removing, setRemoving] = useState(false)
  const purgeFields = removeTarget?.jobId != null
    ? [
        (removeTarget?.interviewRound?.trim() || removeTarget?.nextActionAt?.trim()) && '面试排期',
        (removeTarget?.userNotes?.trim() || removeTarget?.salaryNotes?.trim()) && '笔记',
        removeTarget && removeTarget.intelCount > 0 && `${removeTarget.intelCount} 条情报`,
      ].filter(Boolean)
    : []
  const purgeSummary = purgeFields.length > 1
    ? `${purgeFields.slice(0, -1).join('、')}与${purgeFields.at(-1)}`
    : purgeFields[0] || ''

  // 首次在「跟进与情报」查看已入库跟进岗时，用 2 步聚光灯介绍「情报回填重评」与「多 Offer 横向对比」
  const offersLoopTourEnabled =
    mainTab === 'follow' &&
    Boolean(selectedKey && workspace?.items?.some((it) => offerKey(it) === selectedKey && it.jobId != null)) &&
    !pickerOpen &&
    !removeTarget
  const offersLoopTour = useSpotlightTourOnce('zeqi:tour:offers-loop:v1', offersLoopTourEnabled, 280)
  const offersLoopTourSteps = useMemo<SpotlightStep[]>(
    () => [
      {
        key: 'intel-backfill',
        anchor: 'offers-intel-tabs',
        badge: '情报回填闭环',
        icon: <MessageSquarePlus className="h-3.5 w-3.5" />,
        title: '聊出新信息？填回来触发增量重评',
        description:
          '把跟 HR 或面试官问到的真实薪资、加班与团队情况填到这里，系统会自动重算匹配分、点亮原本「未知」的维度，还能算清有效时薪。',
        paddingX: 8,
        paddingY: 6,
        cutoutTitle: '点击进入下一步',
      },
      {
        key: 'compare-tab',
        anchor: 'offers-compare-tab',
        badge: '多 Offer 决策',
        icon: <Scale className="h-3.5 w-3.5" />,
        title: '同时推进多岗时，来这里横向对比',
        description:
          '一键把多个意向岗位放进对比表，拉通年包、有效时薪与各维度短板，帮你谈薪并做最终入职决策。',
        primaryLabel: '知道了',
        onPrimaryClick: offersLoopTour.dismiss,
        onCutoutClick: () => {
          offersLoopTour.dismiss()
          setMainTab('compare')
        },
        cutoutTitle: '点击切到多 Offer 对比',
      },
    ],
    [offersLoopTour.dismiss]
  )

  // 成功提示条 3.5 秒自动收起
  useEffect(() => {
    if (!notice || !notice.ok) return
    const timer = window.setTimeout(() => setNotice(null), 3500)
    return () => window.clearTimeout(timer)
  }, [notice])

  const loadWorkspace = useCallback(async (stage = stageFilterRef.current) => {
    const seq = ++workspaceReqSeq.current
    const isCurrent = () => seq === workspaceReqSeq.current && stage === stageFilterRef.current
    try {
      setLoading(true)
      const res = await fetch(`${API_BASE}/api/scoring/offers/workspace?stage=${encodeURIComponent(stage)}`, {
        cache: 'no-store',
      })
      const data = await res.json().catch(() => ({}))
      if (!isCurrent()) return
      if (!res.ok || !data.success || !data.workspace) {
        setNotice({ ok: false, text: data.message || '加载面试与 Offer 工作台失败' })
        return
      }
      const next: WorkspaceData = data.workspace
      setWorkspace(next)

      const urlFocus = deepLinkKey !== deepLinkConsumed.current ? deepLinkKey : null
      deepLinkConsumed.current = deepLinkKey
      const joined = focusAfterJoin.current
      focusAfterJoin.current = null
      const target = joined
        ? next.items.find((item) => offerKey(item) === joined)
        : next.items.find((item) =>
            (item.tracker?.id != null && `tracker:${item.tracker.id}` === urlFocus)
            || (item.jobId != null && compositeKey(item.platform, item.jobId) === urlFocus))
      const keys = next.items.map((item) => offerKey(item))
      setSelectedKey((prev) => target ? offerKey(target) : prev && keys.includes(prev) ? prev : keys[0] ?? null)
    } catch {
      if (isCurrent()) setNotice({ ok: false, text: '无法连接后端加载面试与 Offer 数据' })
    } finally {
      if (isCurrent()) setLoading(false)
    }
  }, [deepLinkKey])

  const selectStageFilter = (stage: string) => {
    stageFilterRef.current = stage
    setStageFilter(stage)
  }

  useEffect(() => {
    void loadWorkspace(stageFilter)
    return () => { workspaceReqSeq.current++ }
  }, [loadWorkspace, stageFilter])

  useEffect(() => {
    let latestRequest = 0
    const refreshInterviewCount = async () => {
      const request = ++latestRequest
      try {
        const res = await fetch(`${API_BASE}/api/scoring/offers/badge-summary`, {
          cache: 'no-store',
          signal: AbortSignal.timeout(3000),
        })
        if (!res.ok) return
        const data = await res.json()
        const count = data.badge?.upcomingInterviewCount
        if (request === latestRequest && data.success && typeof count === 'number') {
          setUpcomingInterviewCount(count)
        }
      } catch {
        // 网络波动时保留最近一次可用的排期计数。
      }
    }
    void refreshInterviewCount()
    window.addEventListener(OFFERS_BADGE_REFRESH_EVENT, refreshInterviewCount)
    return () => {
      latestRequest++
      window.removeEventListener(OFFERS_BADGE_REFRESH_EVENT, refreshInterviewCount)
    }
  }, [])

  const effectiveFollowResumeStatus = (item: WorkspaceItem): string => {
    const stage = (item.stage || item.tracker?.stage || '').trim().toUpperCase()
    if (
      stage !== 'APPLIED' &&
      stage !== 'REPLIED' &&
      stage !== 'INTERVIEW_SCHEDULED' &&
      stage !== 'INTERVIEWING' &&
      stage !== 'OFFER'
    ) {
      return ''
    }
    const raw = (item.resumeSentStatus || item.tracker?.resumeSentStatus || '').trim().toUpperCase()
    if (raw) return raw
    return isChatFirstPlatform(item.platform) ? 'NOT_SENT' : ''
  }

  const hasChatFirstFollowItems = useMemo(() => {
    if (!workspace) return false
    return workspace.items.some((item) => isChatFirstPlatform(item.platform) && Boolean(effectiveFollowResumeStatus(item)))
  }, [workspace])

  const resumeFilterCounts = useMemo(() => {
    const counts = { NOT_SENT: 0, UNCONFIRMED: 0, IMAGE_SENT: 0, RESUME_SENT: 0 }
    if (!workspace) return counts
    for (const item of workspace.items) {
      const status = effectiveFollowResumeStatus(item)
      if (status === 'NOT_SENT') counts.NOT_SENT++
      else if (status === 'UNCONFIRMED') counts.UNCONFIRMED++
      else if (status === 'IMAGE_SENT') counts.IMAGE_SENT++
      else if (status === 'RESUME_SENT') counts.RESUME_SENT++
    }
    return counts
  }, [workspace])

  const followResumeItems = useMemo(() => {
    if (!workspace) return []
    if (resumeFilter === 'ALL') return workspace.items
    return workspace.items.filter((item) => effectiveFollowResumeStatus(item) === resumeFilter)
  }, [workspace, resumeFilter])

  const filteredFollowItems = useMemo(() => {
    if (followSearchTerms.length === 0) return followResumeItems
    return followResumeItems.filter((item) =>
      matchesSearchTerms(followSearchTerms, [
        item.companyName,
        item.jobName,
        item.location,
        item.platformLabel,
        item.stageLabel,
        item.listedSalary,
        item.interviewRound,
        item.nextActionAt,
        item.userNotes,
        item.salaryNotes,
        item.tracker?.interviewRound,
        item.tracker?.userNotes,
        item.tracker?.salaryNotes,
        item.latestComm?.hrName,
        item.latestComm?.hrTitle,
        item.latestComm?.lastMessagePreview,
        item.rejectionReview?.stoppedRoundLabel,
        item.rejectionReview?.reasonTags?.join(' '),
        item.rejectionReview?.stumbledQuestions,
        item.rejectionReview?.reflectionSummary,
      ])
    )
  }, [followResumeItems, followSearchTerms])

  const hasFollowScopeFilters = stageFilter !== 'ALL' || resumeFilter !== 'ALL'

  const resetFollowFiltersKeepSearch = () => {
    setResumeFilter('ALL')
    if (stageFilterRef.current !== 'ALL') {
      selectStageFilter('ALL')
    }
  }

  const selectedItem = useMemo(() => {
    if (!filteredFollowItems.length) return null
    if (selectedKey) {
      const found = filteredFollowItems.find((i) => offerKey(i) === selectedKey)
      if (found) return found
    }
    return filteredFollowItems[0] || null
  }, [filteredFollowItems, selectedKey])

  const effectiveSelectedKey = selectedItem ? offerKey(selectedItem) : null

  // 当筛选导致原选中岗位不可见时，同步将 selectedKey 对齐到当前展示的岗位，避免列表高亮与详情错位
  useEffect(() => {
    if (effectiveSelectedKey !== selectedKey) {
      setSelectedKey(effectiveSelectedKey)
    }
  }, [effectiveSelectedKey, selectedKey])

  // 切换实际选中岗位时同步面试节点与库外笔记草稿并关闭编辑态（严禁按旧 selectedKey 漏重置导致跨岗位误写）
  useEffect(() => {
    setEditingSchedule(false)
    setDraftRound(selectedItem?.interviewRound || '')
    setDraftNextAction(selectedItem?.nextActionAt || '')
    setDraftOffDbSalaryNotes(selectedItem?.salaryNotes || '')
    setDraftOffDbUserNotes(selectedItem?.userNotes || '')
  }, [effectiveSelectedKey, selectedItem?.interviewRound, selectedItem?.nextActionAt, selectedItem?.salaryNotes, selectedItem?.userNotes])

  // 选中「未通过」岗位时自动聚焦至「未通过复盘」子 Tab，非未通过且无历史复盘时回退至一手情报
  useEffect(() => {
    if (!selectedItem) return
    if (selectedItem.stage === 'REJECTED') {
      setDetailSubTab('review')
    } else {
      setDetailSubTab((prev) => (prev === 'review' ? 'intel' : prev))
    }
  }, [effectiveSelectedKey, selectedItem?.stage])

  // 阶段筛选芯片实时计数
  const filterCounts = useMemo<Partial<Record<string, number>>>(() => {
    if (!workspace) return {}
    const sc = workspace.stageCounts || {}
    const rejected = workspace.rejectedCount ?? sc.REJECTED ?? 0
    const closed = rejected + (sc.WITHDRAWN ?? 0)
    return {
      ALL: workspace.totalCount,
      ACTIVE: Math.max(0, workspace.totalCount - closed),
      INTERVIEW: workspace.interviewingCount,
      OFFER: workspace.offerCount,
      INTEL: workspace.intelEnrichedCount,
      REJECTED: rejected,
      CLOSED: closed,
    }
  }, [workspace])

  const handleGenerateAiRejectionInsight = () => {
    if (generatingRejectionAi) return
    confirmAiAction({
      title: '使用 AI 提炼面试未通过共性短板？',
      description: '将汇总当前所有已填写复盘经验或面试笔记的「未通过」岗位（脱敏处理后发送），提炼共性失利模式、优先改进动作与卡壳题补强建议。',
      confirmLabel: '确认 AI 提炼',
      onConfirm: async () => {
        setGeneratingRejectionAi(true)
        try {
          const res = await fetch(`${API_BASE}/api/scoring/offers/rejection-summary/ai`, {
            method: 'POST',
          })
          const data = await res.json().catch(() => ({}))
          if (!res.ok || !data.success || !data.insight) {
            setNotice({ ok: false, text: data.message || 'AI 提炼未通过经验总结失败' })
            return
          }
          setAiRejectionInsight(data.insight as AiRejectionInsight)
          setNotice({ ok: true, text: data.message || '已提炼近期面试未通过的共性短板与改进建议' })
        } catch {
          setNotice({ ok: false, text: 'AI 提炼复盘总结失败，请检查模型配置与后端连接' })
        } finally {
          setGeneratingRejectionAi(false)
        }
      },
    })
  }

  const updateJobStageOrSchedule = async (
    item: WorkspaceItem,
    changes: TrackerChanges,
    customSuccessMsg?: string
  ) => {
    if (stageUpdating) return false
    try {
      setStageUpdating(true)
      const endpoint = item.jobId != null
        ? `${API_BASE}/api/scoring/${item.platform}/jobs/${item.jobId}/tracker?allowResurrect=false`
        : item.tracker?.id
        ? `${API_BASE}/api/scoring/offers/trackers/${item.tracker.id}`
        : null
      if (!endpoint) {
        setNotice({ ok: false, text: '该记录缺少有效的跟进标识' })
        return false
      }
      const res = await fetch(endpoint, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(changes),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ ok: false, text: data.message || '更新跟进状态失败' })
        return false
      }
      setEditingSchedule(false)
      setNotice({ ok: true, text: customSuccessMsg || data.message || '已更新跟进' })
      const wasOffer = (item.tracker?.stage || '').toUpperCase() === 'OFFER'
      const becameOffer = typeof changes.stage === 'string' && changes.stage.toUpperCase() === 'OFFER' && !wasOffer
      if (becameOffer) {
        try {
          if (window.localStorage.getItem(OFFER_CELEBRATION_SEEN_KEY) !== '1') {
            window.localStorage.setItem(OFFER_CELEBRATION_SEEN_KEY, '1')
            setOfferCelebration({ companyName: item.companyName, jobName: item.jobName })
          }
        } catch {
          // 忽略受限环境下的 localStorage 读取异常
        }
      }
      await loadWorkspace()
      notifyOffersBadgeRefresh()
      return true
    } catch {
      setNotice({ ok: false, text: '更新跟进状态失败，请检查后端连接' })
      return false
    } finally {
      setStageUpdating(false)
    }
  }

  const selectCommClaimFilter = (claimStatus: CommClaimFilter) => {
    if (commFiltersRef.current.claimStatus === claimStatus) return
    commFiltersRef.current = { ...commFiltersRef.current, claimStatus }
    setSelectedPendingIds([])
    setCommFeed(null)
    setCommClaimFilter(claimStatus)
  }

  const selectCommPlatformFilter = (platform: 'ALL' | PlatformId) => {
    if (commFiltersRef.current.platform === platform) return
    commFiltersRef.current = { ...commFiltersRef.current, platform }
    setSelectedPendingIds([])
    setCommFeed(null)
    setCommPlatformFilter(platform)
  }

  const resetCommFiltersKeepSearch = () => {
    const needReload =
      commFiltersRef.current.platform !== 'ALL' || commFiltersRef.current.claimStatus !== 'ALL'
    setSelectedPendingIds([])
    setCommFollowupFilter('ALL')
    if (needReload) {
      commFiltersRef.current = { platform: 'ALL', claimStatus: 'ALL' }
      setCommFeed(null)
      setCommPlatformFilter('ALL')
      setCommClaimFilter('ALL')
    }
  }

  const loadAutoSyncConfig = useCallback(async () => {
    if (autoSyncSavingRef.current) return
    const seq = ++autoSyncConfigSeq.current
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/auto-sync/config`, { cache: 'no-store' })
      const data = await res.json().catch(() => ({}))
      if (seq === autoSyncConfigSeq.current && res.ok && data.success && data.config) {
        setAutoSyncConfig(data.config as CommAutoSyncConfig)
        setAutoSyncConfigReady(true)
      }
    } catch {
      // ignore
    }
  }, [])

  const handleSaveAutoSyncConfig = async (patch: Partial<CommAutoSyncConfig>) => {
    if (!autoSyncConfigReady || autoSyncSavingRef.current) return
    autoSyncSavingRef.current = true
    autoSyncConfigSeq.current++
    setSavingAutoSync(true)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/auto-sync/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(patch),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.config) {
        setAutoSyncConfig(data.config as CommAutoSyncConfig)
      } else {
        setNotice({ ok: false, text: data.message || '保存自动拉取策略失败' })
      }
    } catch {
      setNotice({ ok: false, text: '保存自动拉取策略失败，请检查后端连接' })
    } finally {
      autoSyncSavingRef.current = false
      setSavingAutoSync(false)
    }
  }

  const loadCommFeed = useCallback(async () => {
    const filters = commFiltersRef.current
    const { platform, claimStatus } = filters
    const seq = ++commReqSeq.current
    const isCurrent = () => seq === commReqSeq.current && filters === commFiltersRef.current
    try {
      setCommLoading(true)
      const res = await fetch(
        `${API_BASE}/api/scoring/offers/comm/snapshots?platform=${encodeURIComponent(platform)}&claimStatus=${encodeURIComponent(claimStatus)}`,
        { cache: 'no-store' }
      )
      const data = await res.json().catch(() => ({}))
      if (!isCurrent()) return
      if (!res.ok || !data.success) {
        setNotice({ ok: false, text: data.message || '加载平台动态失败' })
        return
      }
      const receivedAt = Date.now()
      const items: PlatformCommSnapshot[] = data.items ?? []
      setCommClock(receivedAt)
      setCommFeed({
        receivedAt,
        items,
        statusCounts: data.statusCounts ?? {},
        platformCounts: data.platformCounts ?? {},
        platformStates: data.platformStates ?? [],
        totalUnreadCount: data.totalUnreadCount ?? 0,
        urgentCommCount: data.urgentCommCount ?? data.totalUnreadCount ?? 0,
        syncRunning: Boolean(data.syncRunning),
      })
      setHasDeferredAutoSync(Boolean(data.hasDeferredSync))
      setAutoSyncDeferredHint(typeof data.deferredHint === 'string' && data.deferredHint ? data.deferredHint : null)
      setSelectedPendingIds((prev) => {
        const validIds = new Set(items.map((i) => i.id))
        return prev.filter((id) => validIds.has(id))
      })
    } catch {
      if (isCurrent()) {
        setNotice({ ok: false, text: '无法连接后端加载平台动态' })
      }
    } finally {
      if (isCurrent()) {
        setCommLoading(false)
      }
    }
  }, [])

  useEffect(() => {
    if (mainTab !== 'comm') return
    void loadCommFeed()
  }, [mainTab, commPlatformFilter, commClaimFilter, loadCommFeed])

  // 进页加载自动同步策略，并在开启「进页静默补拉」时后台异步刷新已在线平台（绝不唤醒休眠平台）
  useEffect(() => {
    void loadAutoSyncConfig()
    let cancelled = false
    const runQuietAutoTrigger = async () => {
      try {
        const nowMs = Date.now()
        if (!pageOpenAutoSyncRequest.current && nowMs - lastPageOpenAutoSyncAtRef.current < 30_000) {
          return
        }
        let req = pageOpenAutoSyncRequest.current
        if (!req) {
          req = fetch(`${API_BASE}/api/scoring/offers/comm/auto-sync/trigger`, { method: 'POST' })
            .then(async (res) => {
              if (!res.ok) return false
              lastPageOpenAutoSyncAtRef.current = Date.now()
              const data = await res.json().catch(() => ({}))
              if (!cancelled) {
                setHasDeferredAutoSync(Boolean(data.hasDeferredSync || data.deferred))
                setAutoSyncDeferredHint(typeof data.deferredHint === 'string' && data.deferredHint ? data.deferredHint : null)
              }
              return Boolean(data.triggered || data.deferred)
            })
            .catch(() => false)
            .finally(() => {
              if (pageOpenAutoSyncRequest.current === req) {
                pageOpenAutoSyncRequest.current = null
              }
            })
          pageOpenAutoSyncRequest.current = req
        }
        if (!(await req) || cancelled) return
        for (let i = 0; !cancelled; i++) {
          await new Promise((resolve) => window.setTimeout(resolve, i < 30 ? 2500 : 10000))
          if (cancelled) return
          const res = await fetch(`${API_BASE}/api/scoring/offers/comm/status?runningOnly=true`, { cache: 'no-store' })
          const data = await res.json().catch(() => ({}))
          if (res.ok && !cancelled) {
            setHasDeferredAutoSync(Boolean(data.hasDeferredSync || data.deferredPageOpen))
            setAutoSyncDeferredHint(typeof data.deferredHint === 'string' && data.deferredHint ? data.deferredHint : null)
          }
          if (res.ok && data.autoSyncRunning === false && data.deferredPageOpen !== true) break
        }
        if (cancelled) return
        await Promise.all([loadWorkspace(), loadCommFeed(), loadAutoSyncConfig()])
        notifyOffersBadgeRefresh()
      } catch {
        // 静默忽略
      }
    }
    void runQuietAutoTrigger()
    return () => {
      cancelled = true
    }
  }, [mainTab, loadAutoSyncConfig, loadCommFeed, loadWorkspace])

  // 当存在任意后台顺延提示（如扫岗后顺延或定时顺延）时，低频复查状态并在补拉完成后自动消退提示与刷新页面
  useEffect(() => {
    if (!hasDeferredAutoSync && !autoSyncDeferredHint) return
    let cancelled = false
    const timer = window.setInterval(async () => {
      if (cancelled) return
      try {
        const res = await fetch(`${API_BASE}/api/scoring/offers/comm/status?runningOnly=true`, { cache: 'no-store' })
        if (!res.ok || cancelled) return
        const data = await res.json().catch(() => ({}))
        const stillDeferred = Boolean(data.hasDeferredSync || data.deferredPageOpen)
        const nextHint = typeof data.deferredHint === 'string' && data.deferredHint ? data.deferredHint : null
        setHasDeferredAutoSync(stillDeferred)
        setAutoSyncDeferredHint(nextHint)
        if (!stillDeferred && !nextHint && data.autoSyncRunning === false) {
          await Promise.all([loadWorkspace(), loadCommFeed(), loadAutoSyncConfig()])
          notifyOffersBadgeRefresh()
        }
      } catch {
        // 静默忽略
      }
    }, 8000)
    return () => {
      cancelled = true
      window.clearInterval(timer)
    }
  }, [hasDeferredAutoSync, autoSyncDeferredHint, loadAutoSyncConfig, loadCommFeed, loadWorkspace])

  const handleSyncPlatformComm = async (platforms?: PlatformId[]) => {
    if (syncingComm) return
    setSyncingComm(true)
    setSyncingTarget(platforms && platforms.length === 1 ? platforms[0] : 'ALL')
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/sync`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ platforms: platforms && platforms.length > 0 ? platforms : undefined }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ ok: false, text: data.message || '同步平台进展失败' })
        return
      }
      const incomplete = Array.isArray(data.result?.platformStates) && data.result.platformStates.some(
        (state: { platform: PlatformId; lastStatus?: string }) =>
          state.platform === 'gxrc' && (!platforms?.length || platforms.includes(state.platform)) &&
          ['PARTIAL', 'ERROR', 'SKIPPED_NOT_LOGGED_IN', 'RISK_PAUSED'].includes(state.lastStatus ?? '')
      )
      setNotice({ ok: !incomplete, text: data.message || (incomplete ? '广西人才网部分进展未能同步' : '平台进展同步完成') })
      await Promise.all([
        loadWorkspace(),
        loadCommFeed(),
      ])
      notifyOffersBadgeRefresh()
    } catch {
      setNotice({ ok: false, text: '无法连接后端同步平台进展' })
    } finally {
      setSyncingComm(false)
      setSyncingTarget(null)
    }
  }

  const handleClaimCommSnapshot = async (snap: PlatformCommSnapshot) => {
    if (commActionBusyId != null) return
    setCommActionBusyId(snap.id)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/snapshots/${snap.id}/claim`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ ok: false, text: data.message || '纳入跟进失败' })
        return
      }
      const claimedJobKey = data.tracker?.jobKey || snap.matchedJobKey || `comm:${snap.externalThreadKey}`
      focusAfterJoin.current = `${snap.platform}:${claimedJobKey}`
      setResumeFilter('ALL')
      setFollowKeyword('')
      const titleLabel = snap.jobName || snap.companyName || snap.platformLabel
      setNotice({ ok: true, text: `已将「${titleLabel}」纳入跟进，可随时切到「跟进与情报」查看` })
      await Promise.all([
        stageFilterRef.current === 'ALL' ? loadWorkspace('ALL') : Promise.resolve(selectStageFilter('ALL')),
        loadCommFeed(),
      ])
      notifyOffersBadgeRefresh()
    } catch {
      setNotice({ ok: false, text: '纳入跟进请求失败' })
    } finally {
      setCommActionBusyId(null)
    }
  }

  const handleDismissCommSnapshot = async (snap: PlatformCommSnapshot) => {
    if (commActionBusyId != null) return
    setCommActionBusyId(snap.id)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/snapshots/${snap.id}/dismiss`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success || data.dismissed !== true) {
        setNotice({ ok: false, text: data.message || '忽略动态失败' })
        return
      }
      setNotice({ ok: true, text: '已忽略该条动态（可在「已忽略」分类中随时找回）' })
      await Promise.all([
        loadWorkspace(),
        loadCommFeed(),
      ])
      notifyOffersBadgeRefresh()
    } catch {
      setNotice({ ok: false, text: '忽略动态请求失败' })
    } finally {
      setCommActionBusyId(null)
    }
  }

  const handleBatchDismiss = async (
    mode: 'IDS' | 'SUSPECTED_NOISE' | 'STALE_PENDING' | 'ALL_PENDING',
    ids?: number[]
  ) => {
    if (batchDismissBusy) return
    if (mode === 'IDS' && (!ids || ids.length === 0)) return
    setBatchDismissBusy(true)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/snapshots/batch-dismiss`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          mode,
          ids: mode === 'IDS' ? ids : undefined,
          platform: commPlatformFilter,
          olderThanDays: 14,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ ok: false, text: data.message || '批量忽略失败' })
        return
      }
      setSelectedPendingIds([])
      setNotice({ ok: true, text: data.message || '已完成批量忽略' })
      await Promise.all([loadWorkspace(), loadCommFeed()])
      notifyOffersBadgeRefresh()
    } catch {
      setNotice({ ok: false, text: '批量忽略请求失败，请检查后端连接' })
    } finally {
      setBatchDismissBusy(false)
    }
  }

  const handleRestoreCommSnapshot = async (snap: PlatformCommSnapshot) => {
    if (commActionBusyId != null) return
    setCommActionBusyId(snap.id)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/snapshots/${snap.id}/restore`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success || data.restored !== true) {
        setNotice({ ok: false, text: data.message || '移回待认领失败' })
        return
      }
      setNotice({ ok: true, text: '已移回「待认领」列表' })
      await Promise.all([
        loadWorkspace(),
        loadCommFeed(),
      ])
      notifyOffersBadgeRefresh()
    } catch {
      setNotice({ ok: false, text: '移回待认领请求失败' })
    } finally {
      setCommActionBusyId(null)
    }
  }

  const handleOpenLinkedSnapshot = (snap: PlatformCommSnapshot) => {
    if (snap.matchedJobKey) focusAfterJoin.current = `${snap.platform}:${snap.matchedJobKey}`
    setResumeFilter('ALL')
    setFollowKeyword('')
    setMainTab('follow')
    if (stageFilterRef.current === 'ALL') {
      void loadWorkspace('ALL')
    } else {
      selectStageFilter('ALL')
    }
  }

  const ensurePrefHintLoaded = useCallback(async () => {
    if (prefLoadedRef.current) return
    prefLoadedRef.current = true
    try {
      const res = await fetch(`${API_BASE}/api/scoring/profile`, { cache: 'no-store' })
      const data = await res.json().catch(() => ({}))
      const p = data?.profile
      if (p) {
        setPrefHint({
          homeCity: p.homeCity ?? null,
          coreSkills: Array.isArray(p.coreSkills) ? p.coreSkills : [],
          bonusSkills: Array.isArray(p.bonusSkills) ? p.bonusSkills : [],
          preferredDistricts: Array.isArray(p.preferredDistricts) ? p.preferredDistricts : [],
          expectedSalaryMinK: p.expectedSalaryMinK ?? null,
          expectedSalaryMaxK: p.expectedSalaryMaxK ?? null,
          dimensionWeights: p.dimensionWeights ?? {},
        })
      }
    } catch {
      prefLoadedRef.current = false
    }
  }, [])

  const clearCommDrawerDelayTimer = useCallback(() => {
    if (commDrawerDelayTimerRef.current != null) {
      window.clearTimeout(commDrawerDelayTimerRef.current)
      commDrawerDelayTimerRef.current = null
    }
  }, [])

  useEffect(() => () => clearCommDrawerDelayTimer(), [clearCommDrawerDelayTimer])

  const openCommSnapshotDrawer = useCallback(async (snap: PlatformCommSnapshot) => {
    const seq = ++drawerReqSeq.current
    clearCommDrawerDelayTimer()
    const alreadyOpen = commDrawerWasVisibleRef.current
    const needsLocalFetch = Boolean(snap.matchedLocalJob && snap.matchedSourceRowId != null)
    setCommDrawerSnapId(snap.id)
    setCommDrawerTab('jd')
    setCommDrawerError(null)
    setCommDrawerFetchingJd(false)
    setCommDrawerLoading(needsLocalFetch)
    setCommDrawerSkipEnterAnim(alreadyOpen)
    if (needsLocalFetch) {
      // 无论抽屉是否已打开，切换目标会话时立即清空旧岗位详情，杜绝慢网加载期误操作上一条岗位
      setCommDrawerJob(null)
      if (!alreadyOpen) {
        setCommDrawerFallbackReady(false)
        // 本地详情通常 5~20ms 返回，延迟 120ms 再展示占位抽屉，避免占位与完整抽屉各滑出一次
        commDrawerDelayTimerRef.current = window.setTimeout(() => {
          commDrawerDelayTimerRef.current = null
          if (seq === drawerReqSeq.current) {
            commDrawerWasVisibleRef.current = true
            setCommDrawerFallbackReady(true)
          }
        }, 120)
      } else {
        // 抽屉已打开时切下一条：立即切换至加载态且保持 disableEnterAnimation 不重播滑入动画
        setCommDrawerFallbackReady(true)
      }
    } else {
      setCommDrawerJob(null)
      commDrawerWasVisibleRef.current = true
      setCommDrawerFallbackReady(true)
    }
    void ensurePrefHintLoaded()

    if (needsLocalFetch) {
      try {
        const res = await fetch(`${API_BASE}/api/scoring/${snap.platform}/recommendations/${snap.matchedSourceRowId}`, {
          cache: 'no-store',
        })
        const data = await res.json().catch(() => ({}))
        if (seq !== drawerReqSeq.current) return
        clearCommDrawerDelayTimer()
        if (res.ok && data.success && data.item) {
          setCommDrawerSkipEnterAnim(commDrawerWasVisibleRef.current)
          commDrawerWasVisibleRef.current = true
          setCommDrawerJob(data.item as BossJob)
          setCommDrawerFallbackReady(true)
        } else {
          setCommDrawerJob(null)
          setCommDrawerSkipEnterAnim(commDrawerWasVisibleRef.current)
          commDrawerWasVisibleRef.current = true
          setCommDrawerFallbackReady(true)
          setCommDrawerError(data.message || '本地岗位详情暂不可用，可尝试重新拉取原岗 JD')
        }
      } catch {
        if (seq === drawerReqSeq.current) {
          clearCommDrawerDelayTimer()
          setCommDrawerJob(null)
          setCommDrawerSkipEnterAnim(commDrawerWasVisibleRef.current)
          commDrawerWasVisibleRef.current = true
          setCommDrawerFallbackReady(true)
          setCommDrawerError('无法连接后端加载岗位详情')
        }
      } finally {
        if (seq === drawerReqSeq.current) {
          setCommDrawerLoading(false)
        }
      }
    }
  }, [clearCommDrawerDelayTimer, ensurePrefHintLoaded])

  const closeCommDrawer = useCallback(() => {
    drawerReqSeq.current++
    clearCommDrawerDelayTimer()
    commDrawerWasVisibleRef.current = false
    setCommDrawerSnapId(null)
    setCommDrawerJob(null)
    setCommDrawerError(null)
    setCommDrawerLoading(false)
    setCommDrawerFallbackReady(false)
    setCommDrawerSkipEnterAnim(false)
    setCommDrawerFetchingJd(false)
  }, [clearCommDrawerDelayTimer])

  const handleFetchSnapshotJd = async (snap: PlatformCommSnapshot, force = false) => {
    if (commDrawerFetchingJd) return
    const seq = ++drawerReqSeq.current
    setCommDrawerFetchingJd(true)
    setCommDrawerError(null)
    try {
      const res = await fetch(
        `${API_BASE}/api/scoring/offers/comm/snapshots/${snap.id}/fetch-jd${force ? '?force=true' : ''}`,
        { method: 'POST' }
      )
      const data = await res.json().catch(() => ({}))
      if (data.snapshot) {
        const updatedSnap = data.snapshot as PlatformCommSnapshot
        setCommFeed((prev) =>
          prev
            ? { ...prev, items: prev.items.map((it) => (it.id === updatedSnap.id ? { ...it, ...updatedSnap } : it)) }
            : prev
        )
      }
      if (!res.ok || !data.success) {
        if (data.jobClosed || data.linkInvalid) {
          void loadCommFeed()
          void loadWorkspace()
          if (seq === drawerReqSeq.current) {
            if (data.jobClosed) {
              setCommDrawerJob((prev) =>
                prev ? { ...prev, observationStatus: 'CLOSED_CONFIRMED', platformClosed: true } : prev
              )
              setCommDrawerError(null)
              setNotice({ ok: true, text: data.message || '原平台已确认该岗位停招或下线' })
            } else {
              const invalidMsg = data.message || '原平台链接已失效或返回 404，已自动回退原平台进展/聊天页'
              setCommDrawerError(invalidMsg)
              setNotice({ ok: true, text: invalidMsg })
            }
          }
          return
        }
        if (seq === drawerReqSeq.current) setCommDrawerError(data.message || '拉取原岗 JD 失败')
        return
      }
      void loadCommFeed()
      void loadWorkspace()
      if (seq !== drawerReqSeq.current) return
      if (data.item) {
        setCommDrawerSkipEnterAnim(commDrawerWasVisibleRef.current)
        commDrawerWasVisibleRef.current = true
        setCommDrawerJob(data.item as BossJob)
        setCommDrawerTab('jd')
      }
      setNotice({ ok: true, text: data.message || '已补齐原岗 JD' })
    } catch {
      if (seq === drawerReqSeq.current) {
        setCommDrawerError('无法连接后端拉取原岗 JD')
      }
    } finally {
      if (seq === drawerReqSeq.current) {
        setCommDrawerFetchingJd(false)
      }
    }
  }

  const handleDrawerToggleIgnore = async (job: BossJob) => {
    if (drawerUpdatingObsId != null) return
    const p = (job.platform || commDrawerSnap?.platform || 'boss') as PlatformId
    const drawerSeq = drawerReqSeq.current
    const isIgnored = Boolean(job.userIgnored) || job.observationStatus === 'IGNORED'
    const nextStatus = isIgnored ? 'ACTIVE' : 'IGNORED'
    try {
      setDrawerUpdatingObsId(job.id)
      const res = await fetch(`${API_BASE}/api/scoring/${p}/jobs/${job.id}/observation-status`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ status: nextStatus }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setCommDrawerJob((prev) =>
          prev && drawerSeq === drawerReqSeq.current && prev.id === job.id && (prev.platform || p) === p
            ? { ...prev, userIgnored: nextStatus === 'IGNORED', observationStatus: nextStatus }
            : prev
        )
        setNotice({ ok: true, text: nextStatus === 'IGNORED' ? '已忽略该岗位' : '已恢复该岗位到推荐清单' })
        if (nextStatus === 'IGNORED') {
          emitJobFeedbackPrompt({
            platform: p,
            jobId: job.id,
            actionType: 'IGNORE',
            jobName: job.jobName,
            companyName: job.companyName,
          })
        }
      } else {
        setNotice({ ok: false, text: data.message || '更新岗位状态失败' })
      }
    } catch {
      setNotice({ ok: false, text: '更新岗位状态请求失败' })
    } finally {
      setDrawerUpdatingObsId(null)
    }
  }

  const handleDrawerMarkClosed = async (job: BossJob) => {
    if (drawerUpdatingObsId != null) return
    const p = (job.platform || commDrawerSnap?.platform || 'boss') as PlatformId
    const drawerSeq = drawerReqSeq.current
    const isArchived = Boolean(job.userArchived) || Boolean(job.staleArchived)
    const nextStatus = isArchived ? 'ACTIVE' : 'CLOSED_CONFIRMED'
    try {
      setDrawerUpdatingObsId(job.id)
      const res = await fetch(`${API_BASE}/api/scoring/${p}/jobs/${job.id}/observation-status`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ status: nextStatus }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setCommDrawerJob((prev) =>
          prev && drawerSeq === drawerReqSeq.current && prev.id === job.id && (prev.platform || p) === p
            ? {
                ...prev,
                userArchived: nextStatus === 'CLOSED_CONFIRMED',
                staleArchived: false,
                observationStatus: nextStatus === 'ACTIVE' && !prev.platformClosed ? 'ACTIVE' : prev.observationStatus,
              }
            : prev
        )
        void loadCommFeed()
        void loadWorkspace()
        setNotice({
          ok: true,
          text: nextStatus === 'CLOSED_CONFIRMED'
            ? '已标记该岗位停招归档（失效原页链接将自动回退平台进展页）'
            : '已取消手动停招归档',
        })
      } else {
        setNotice({ ok: false, text: data.message || '更新岗位停招状态失败' })
      }
    } catch {
      setNotice({ ok: false, text: '更新岗位停招状态请求失败' })
    } finally {
      setDrawerUpdatingObsId(null)
    }
  }

  const handleDrawerBlacklistCompany = async (companyName?: string) => {
    const name = (companyName || '').trim()
    if (!name || drawerBlacklistingComp) return
    try {
      setDrawerBlacklistingComp(name)
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ type: 'company', value: name }),
      })
      if (res.ok) {
        setNotice({ ok: true, text: `已将「${name}」加入公司黑名单` })
        emitJobFeedbackPrompt({
          platform: commDrawerSnap?.platform || 'boss',
          actionType: 'BLACKLIST_COMPANY',
          companyName: name,
        })
      } else {
        setNotice({ ok: false, text: '加入公司黑名单失败' })
      }
    } catch {
      setNotice({ ok: false, text: '加入公司黑名单请求失败' })
    } finally {
      setDrawerBlacklistingComp(null)
    }
  }

  const handleDrawerQueueAiDeep = async (jobs: BossJob[], forceRefreshCompany = false, explicitTrackId?: number | null) => {
    const first = jobs[0]
    if (!first) return
    const p = (first.platform || commDrawerSnap?.platform || 'boss') as PlatformId
    try {
      const result = await enqueueAnalysisGroups(p, jobs, explicitTrackId ?? null, forceRefreshCompany)
      setNotice({
        ok: result.success,
        text: result.message || (result.success ? '已加入 AI 深度研判队列' : '提交 AI 深度研判失败'),
      })
      if (result.success) {
        setDrawerAiRefreshKey((k) => k + 1)
      }
    } catch {
      setNotice({ ok: false, text: '提交 AI 深度研判请求失败' })
    }
  }

  const commFollowupCounts = useMemo(() => {
    const feedItems = commFeed?.items ?? []
    let awaiting = 0
    let silent = 0
    for (const s of feedItems) {
      if (s.followupState === 'AWAITING_YOU' || s.followupState === 'NEEDS_HUMAN') awaiting++
      else if (s.followupState === 'FOLLOWUP_DUE') silent++
    }
    return { awaiting, silent }
  }, [commFeed?.items])

  const commFollowupItems = useMemo(() => {
    const baseItems = commFeed?.items ?? []
    if (commFollowupFilter === 'AWAITING_YOU') {
      return baseItems.filter((s) => s.followupState === 'AWAITING_YOU' || s.followupState === 'NEEDS_HUMAN')
    }
    if (commFollowupFilter === 'FOLLOWUP_DUE') {
      return baseItems.filter((s) => s.followupState === 'FOLLOWUP_DUE')
    }
    return baseItems
  }, [commFeed?.items, commFollowupFilter])

  const filteredCommItems = useMemo(() => {
    if (commSearchTerms.length === 0) return commFollowupItems
    return commFollowupItems.filter((snap) =>
      matchesSearchTerms(commSearchTerms, [
        snap.companyName,
        snap.jobName,
        snap.hrName,
        snap.hrTitle,
        snap.lastMessagePreview,
        snap.salaryText,
        snap.matchedTrackName,
        snap.platformLabel,
        snap.commStatusLabel,
        snap.cardTypeLabel,
      ])
    )
  }, [commFollowupItems, commSearchTerms])

  const isPendingCommTab = commClaimFilter === 'PENDING'
  const commActionableItems = useMemo(
    () => (isPendingCommTab ? filteredCommItems.filter((s) => !s.suspectedNoise) : filteredCommItems),
    [isPendingCommTab, filteredCommItems]
  )
  const commNoiseItems = useMemo(
    () => (isPendingCommTab ? filteredCommItems.filter((s) => Boolean(s.suspectedNoise)) : []),
    [isPendingCommTab, filteredCommItems]
  )
  // 搜索时自动展开疑似群发，防止目标会话藏在折叠区里
  const collapseNoiseByDefault =
    isPendingCommTab && !hasCommSearch && commNoiseItems.length > 0 && commActionableItems.length > 0
  const commVisibleItems = useMemo(
    () => (!collapseNoiseByDefault || showSuspectedNoise ? filteredCommItems : commActionableItems),
    [collapseNoiseByDefault, showSuspectedNoise, filteredCommItems, commActionableItems]
  )

  useEffect(() => {
    const visibleIdSet = new Set(commVisibleItems.map((i) => i.id))
    setSelectedPendingIds((prev) => {
      const next = prev.filter((id) => visibleIdSet.has(id))
      return next.length === prev.length ? prev : next
    })
  }, [commVisibleItems])

  const hasCommScopeFilters =
    commPlatformFilter !== 'ALL' || commClaimFilter !== 'ALL' || commFollowupFilter !== 'ALL'

  const commDrawerItems = commVisibleItems
  const commDrawerIndex = commDrawerSnapId != null
    ? commDrawerItems.findIndex((s) => s.id === commDrawerSnapId)
    : -1
  const commDrawerSnap = commDrawerIndex >= 0 ? commDrawerItems[commDrawerIndex] : null

  const stepCommDrawer = useCallback((delta: number) => {
    if (commDrawerIndex < 0) return
    const nextIdx = commDrawerIndex + delta
    if (nextIdx >= 0 && nextIdx < commDrawerItems.length) {
      void openCommSnapshotDrawer(commDrawerItems[nextIdx])
    }
  }, [commDrawerIndex, commDrawerItems, openCommSnapshotDrawer])

  useEffect(() => {
    if (!commDrawerSnap || commDrawerJob) return
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') closeCommDrawer()
    }
    window.addEventListener('keydown', handleKey)
    return () => window.removeEventListener('keydown', handleKey)
  }, [commDrawerSnap, commDrawerJob, closeCommDrawer])

  const handleSendCommToIntel = (item: WorkspaceItem) => {
    if (!item.latestComm || item.jobId == null) return
    const c = item.latestComm
    const lines = [
      `【${c.platformLabel} · ${c.commStatusLabel}${c.lastActivityLabel ? ` · ${c.lastActivityLabel}` : ''}】`,
      c.hrName ? `联系人：${c.hrName}${c.hrTitle ? `（${c.hrTitle}）` : ''}` : null,
      c.lastMessagePreview ? `最新消息摘要：${c.lastMessagePreview}` : null,
    ].filter(Boolean).join('\n')
    setDetailSubTab('intel')
    setIntelPrefill({
      key: offerKey(item),
      seq: Date.now(),
      sourceType: 'HR_CHAT',
      content: lines,
    })
  }

  const openRemoveDialog = (item: WorkspaceItem) => {
    setPurgeOnRemove(false)
    setRemoveTarget(item)
  }

  const handleConfirmRemoveFromWorkspace = async () => {
    if (!removeTarget || removing || stageUpdating) return
    const target = removeTarget
    const purgeIntel = purgeOnRemove
    const key = offerKey(target)
    setRemoving(true)
    try {
      const endpoint = target.jobId != null
        ? `${API_BASE}/api/scoring/offers/workspace/${target.platform}/${target.jobId}?purgeIntel=${purgeIntel ? 'true' : 'false'}`
        : target.tracker?.id
        ? `${API_BASE}/api/scoring/offers/trackers/${target.tracker.id}`
        : null
      if (!endpoint) {
        setNotice({ ok: false, text: '缺少有效的移出标识' })
        return
      }
      const res = await fetch(endpoint, { method: 'DELETE' })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ ok: false, text: data.message || '移出跟进失败' })
        return
      }
      setCompareRefs((prev) => prev.filter((r) => offerKey(r) !== offerKey(target)))
      setSelectedKey((prev) => prev === key ? null : prev)
      setRemoveTarget(null)
      setPurgeOnRemove(false)
      setNotice({ ok: true, text: data.message || (purgeIntel ? '已清空笔记与情报并移出跟进' : '已移出跟进列表') })
      await loadWorkspace()
      notifyOffersBadgeRefresh()
    } catch {
      setNotice({ ok: false, text: '移出跟进请求失败，请检查后端连接' })
    } finally {
      setRemoving(false)
    }
  }

  const toggleCompareItem = ({ platform, jobId, jobKey, trackId }: OfferRef) => {
    const key = offerKey({ platform, jobKey })
    setCompareRefs((prev) => {
      if (prev.some((r) => offerKey(r) === key)) {
        return prev.filter((r) => offerKey(r) !== key)
      }
      return [...prev, { platform, jobId, jobKey, trackId }]
    })
  }

  const runCompare = useCallback(async (
    refs: OfferRef[],
    mode: FocusMode,
    useAi: boolean
  ) => {
    const seq = ++compareReqSeq.current
    if (!useAi || refs.length === 0) setComparisonResult(null)
    setComparing(!useAi && refs.length > 0)
    setGeneratingAiReport(useAi && refs.length > 0)
    if (refs.length === 0) {
      return
    }
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/compare`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ items: refs.map(({ platform, jobId, trackId }) => ({ platform, jobId, trackId })), focusMode: mode, useAi }),
      })
      const data = await res.json().catch(() => ({}))
      if (seq !== compareReqSeq.current) return
      if (!res.ok || !data.success || !data.comparison) {
        setNotice({ ok: false, text: data.message || '生成多 Offer 对比失败' })
        return
      }
      setComparisonResult({ key: comparisonKey(refs, mode), result: data.comparison })
    } catch {
      if (seq === compareReqSeq.current) setNotice({ ok: false, text: '请求横向对比失败' })
    } finally {
      if (seq === compareReqSeq.current) {
        setComparing(false)
        setGeneratingAiReport(false)
      }
    }
  }, [])

  // 切换到对比页或调整勾选/模式时，自动刷新 0-Key 横向对比矩阵
  useEffect(() => {
    if (mainTab !== 'compare') return
    void runCompare(compareRefs, focusMode, false)
    return () => { compareReqSeq.current++ }
  }, [mainTab, compareRefs, focusMode, runCompare])

  const loadCandidates = useCallback(async (keyword: string, onlyRemoved = false) => {
    const seq = ++candidateReqSeq.current
    setCandidates([])
    setPickerError('')
    try {
      setPickerLoading(true)
      const params = new URLSearchParams({
        keyword: keyword.trim(),
        limit: '24',
        onlyRemoved: onlyRemoved ? 'true' : 'false',
      })
      const res = await fetch(
        `${API_BASE}/api/scoring/offers/candidates?${params.toString()}`,
        { cache: 'no-store' }
      )
      const data = await res.json().catch(() => ({}))
      if (seq !== candidateReqSeq.current) return
      if (res.ok && data.success && Array.isArray(data.items)) {
        setCandidates(data.items)
        if (typeof data.removedCount === 'number') {
          setRemovedCandidateCount(data.removedCount)
        }
      } else {
        setPickerError(data.message || '搜索失败，请重试')
      }
    } catch {
      if (seq === candidateReqSeq.current) setPickerError('搜索失败，请检查后端连接')
    } finally {
      if (seq === candidateReqSeq.current) setPickerLoading(false)
    }
  }, [])

  const openPicker = (purpose: 'follow' | 'compare') => {
    setPickerPurpose(purpose)
    setPickerFilter('all')
    setPickerQuery('')
    setPickerOpen(true)
    void loadCandidates('', false)
  }

  const closePicker = useCallback(() => {
    candidateReqSeq.current++
    setPickerOpen(false)
  }, [])

  useEffect(() => {
    if (!pickerOpen) return
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !addingCandidateKey) {
        event.preventDefault()
        closePicker()
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [pickerOpen, addingCandidateKey, closePicker])

  const handlePickCandidate = async (c: CandidateItem) => {
    const key = compositeKey(c.platform, c.jobId)
    if (pickerPurpose === 'compare') {
      toggleCompareItem(c)
      return
    }
    if (addingCandidateKey) return
    try {
      setAddingCandidateKey(key)
      const res = await fetch(`${API_BASE}/api/scoring/offers/workspace/${c.platform}/${c.jobId}/join`, {
        method: 'POST',
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ ok: false, text: data.message || '加入跟进失败' })
        return
      }
      closePicker()
      setNotice({ ok: true, text: `已在跟进中打开「${c.companyName} · ${c.jobName}」` })
      focusAfterJoin.current = offerKey(c)
      setResumeFilter('ALL')
      setFollowKeyword('')
      if (stageFilterRef.current === 'ALL') {
        await loadWorkspace()
      } else {
        selectStageFilter('ALL')
      }
    } catch {
      setNotice({ ok: false, text: '加入跟进请求失败' })
    } finally {
      setAddingCandidateKey(null)
    }
  }

  const compareRadarSeries: RadarCompareSeries[] = useMemo(() => {
    if (!comparison) return []
    return comparison.items.map((it, idx) => ({
      id: it.compositeId,
      label: `${it.companyName} · ${it.jobName}`,
      color: COMPARE_COLORS[idx % COMPARE_COLORS.length],
      dimensions: it.dimensions,
    }))
  }, [comparison])

  const maxCashInCompare = useMemo(() => {
    if (!comparison) return 1
    return Math.max(1, ...comparison.items.map((i) => i.annualCashMidWan ?? 0))
  }, [comparison])

  const maxHourlyInCompare = useMemo(() => {
    if (!comparison) return 1
    return Math.max(1, ...comparison.items.map((i) => i.effectiveHourlyWageYuan ?? 0))
  }, [comparison])

  const pendingCommCount = commFeed?.statusCounts?.PENDING ?? workspace?.pendingCommItems?.length ?? 0
  const totalUnreadCommCount = commFeed?.urgentCommCount ?? commFeed?.totalUnreadCount ?? workspace?.totalUnreadCommCount ?? 0
  const elapsedSeconds = commFeed ? Math.max(0, Math.floor((commClock - commFeed.receivedAt) / 1000)) : 0
  const effectiveCommStates = (commFeed?.platformStates ?? workspace?.commSyncStates ?? []).map((state) => ({
    ...state,
    cooldownRemainingSeconds: Math.max(0, state.cooldownRemainingSeconds - elapsedSeconds),
  }))
  const coolingComm = Boolean(commFeed) && effectiveCommStates.some((state) => state.cooldownRemainingSeconds > 0)

  useEffect(() => {
    if (mainTab !== 'comm' || !coolingComm) return
    const timer = window.setInterval(() => setCommClock(Date.now()), 1000)
    return () => window.clearInterval(timer)
  }, [mainTab, coolingComm])

  return (
    <div className="space-y-3.5 min-w-0">
      {/* 无框通透顶栏：左标题 · 中置悬浮白底胶囊 3-Tab · 右侧胶囊主操作 */}
      <FloatingTopBar
        left={
          <>
            <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/12 dark:bg-primary/20 text-primary shadow-xs shrink-0">
              <Scale className="h-5 w-5" />
            </div>
            <div className="min-w-0">
              <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight whitespace-nowrap">
                面试与 Offer
              </h1>
              <p className="text-[11px] text-muted-foreground mt-0.5 truncate">
                平台只读进展 · 投后跟进 · 谈薪对比
              </p>
            </div>
          </>
        }
        center={
          <FloatingTabBar ariaLabel="面试与 Offer 主视图切换">
            <button
              type="button"
              role="tab"
              aria-selected={mainTab === 'comm'}
              onClick={() => setMainTab('comm')}
              className={floatingTabButtonClass(mainTab === 'comm', 'teal')}
            >
              <Inbox className="h-4 w-4 shrink-0" />
              <span>平台动态</span>
              {totalUnreadCommCount > 0 ? (
                <span
                  title={`当前有 ${totalUnreadCommCount} 个未读会话或待处理面试邀请`}
                  className="rounded-full bg-rose-500 px-1.5 py-0.2 text-[10.5px] font-bold text-white tabular-nums"
                >
                  {totalUnreadCommCount}
                </span>
              ) : pendingCommCount > 0 ? (
                <span
                  title={`当前有 ${pendingCommCount} 条待认领平台动态`}
                  className="rounded-full bg-amber-500/18 text-amber-800 dark:text-amber-300 px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums"
                >
                  {pendingCommCount}
                </span>
              ) : null}
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={mainTab === 'follow'}
              onClick={() => setMainTab('follow')}
              className={floatingTabButtonClass(mainTab === 'follow', 'teal')}
            >
              <MessageSquarePlus className="h-4 w-4 shrink-0" />
              <span>跟进与情报</span>
              {upcomingInterviewCount > 0 && (
                <span
                  title={`未来 72 小时内有 ${upcomingInterviewCount} 场已排期面试`}
                  className="rounded-full bg-rose-500 px-1.5 py-0.2 text-[10.5px] font-bold text-white tabular-nums"
                >
                  {upcomingInterviewCount}
                </span>
              )}
            </button>
            <button
              type="button"
              role="tab"
              data-tour-anchor="offers-compare-tab"
              aria-selected={mainTab === 'compare'}
              onClick={() => setMainTab('compare')}
              className={floatingTabButtonClass(mainTab === 'compare', 'teal')}
            >
              <Scale className="h-4 w-4 shrink-0" />
              <span>多 Offer 对比</span>
              {compareRefs.length > 0 && (
                <span className="rounded-full bg-primary/15 text-primary px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums">
                  {compareRefs.length}
                </span>
              )}
            </button>
          </FloatingTabBar>
        }
        right={
          mainTab === 'comm' ? (
            <div className="flex items-center gap-2">
              <CommAutoSyncPopover
                config={autoSyncConfig}
                saving={savingAutoSync}
                ready={autoSyncConfigReady}
                deferredHint={autoSyncDeferredHint}
                hasDeferredSync={hasDeferredAutoSync}
                onReload={() => void loadAutoSyncConfig()}
                onSave={handleSaveAutoSyncConfig}
              />
              <Button
                type="button"
                size="sm"
                disabled={syncingComm}
                onClick={() => void handleSyncPlatformComm()}
                title="只读拉取已登录平台的沟通与投递进展（绝不发消息、不消手机未读红点，单平台 3 分钟冷却）"
                className="h-9 rounded-full px-4 text-xs whitespace-nowrap bg-primary hover:bg-primary/90 text-primary-foreground shadow-sm"
              >
                {syncingComm && syncingTarget === 'ALL' ? (
                  <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" aria-hidden="true" />
                ) : (
                  <RefreshCw className="mr-1.5 h-3.5 w-3.5" aria-hidden="true" />
                )}
                <span>
                  {syncingComm
                    ? syncingTarget && syncingTarget !== 'ALL'
                      ? `正在同步${getPlatformDescriptor(syncingTarget).displayName}...`
                      : '同步全部进展中...'
                    : '同步全部进展'}
                </span>
              </Button>
            </div>
          ) : (
            <Button
              type="button"
              size="sm"
              onClick={() => openPicker(mainTab === 'compare' ? 'compare' : 'follow')}
              className="h-9 rounded-full px-4 text-xs whitespace-nowrap bg-primary hover:bg-primary/90 text-primary-foreground shadow-sm"
            >
              <Plus className="mr-1 h-3.5 w-3.5" />
              {mainTab === 'compare' ? '选择对比岗位' : '添加跟进'}
            </Button>
          )
        }
      />

      {autoSyncDeferredHint && (
        <div
          role="status"
          className="flex items-center justify-between gap-2 rounded-xl border border-amber-500/30 bg-amber-500/[0.08] px-3.5 py-2 text-xs text-amber-900 dark:text-amber-200"
        >
          <span>{autoSyncDeferredHint}</span>
          <button
            type="button"
            onClick={() => setAutoSyncDeferredHint(null)}
            className="opacity-70 hover:opacity-100 shrink-0"
            aria-label="收起顺延提示"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {notice && (
        <div
          className={`flex items-center justify-between gap-2 rounded-xl border px-3.5 py-2 text-xs ${
            notice.ok
              ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
              : 'border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300'
          }`}
        >
          <span>{notice.text}</span>
          <button type="button" onClick={() => setNotice(null)} className="opacity-70 hover:opacity-100" aria-label="关闭提示">
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {offerCelebration && (
        <div
          role="status"
          className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-primary/25 bg-primary/[0.06] dark:bg-primary/[0.12] px-4 py-2.5 text-xs text-slate-700 dark:text-slate-200 animate-in fade-in slide-in-from-top-2 duration-200"
        >
          <div className="min-w-0 flex-1 leading-5">
            <span className="font-semibold text-primary">恭喜拿到心仪 Offer</span>
            <span className={privacyMode ? 'privacy-mask ml-1.5 text-slate-600 dark:text-slate-300' : 'ml-1.5 text-slate-600 dark:text-slate-300'}>
              （{offerCelebration.companyName} · {offerCelebration.jobName}）
            </span>
            <span>！愿新旅程顺遂。如果择栖曾帮你省下一点精力，有余力时欢迎随缘请作者喝杯茶（全部功能永久免费）。</span>
          </div>
          <div className="flex items-center gap-2 shrink-0">
            <button
              type="button"
              onClick={() => setSponsorModalOpen(true)}
              className="inline-flex h-7 items-center gap-1.5 rounded-full border border-primary/35 bg-white/90 dark:bg-white/[0.08] px-3 text-[11.5px] font-medium text-primary hover:bg-primary/[0.12] transition-colors cursor-pointer"
            >
              <Coffee className="h-3.5 w-3.5" />
              <span>请喝杯茶</span>
            </button>
            <button
              type="button"
              onClick={() => setOfferCelebration(null)}
              className="opacity-70 hover:opacity-100 p-1 cursor-pointer"
              aria-label="关闭上岸祝贺提示"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>
      )}

      {/* ==================== 视图 1：跟进与情报 ==================== */}
      {mainTab === 'follow' && (
        <div className="space-y-3">
          {/* 阶段筛选芯片条（带实时计数，采用轻天青选中态避免抢占主按钮焦点） */}
          <div className="flex flex-wrap items-center justify-between gap-2 px-0.5">
            <div className="flex flex-wrap items-center gap-1.5">
              {STAGE_FILTERS.map((f) => {
                const count = filterCounts[f.key]
                const active = stageFilter === f.key
                return (
                  <button
                    key={f.key}
                    type="button"
                    onClick={() => selectStageFilter(f.key)}
                    className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs font-medium transition-colors ${
                      active
                        ? 'border-primary/45 bg-primary/12 text-primary font-semibold'
                        : 'border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#171d29] text-muted-foreground hover:text-foreground'
                    }`}
                  >
                    <span>{f.label}</span>
                    {count !== undefined && (
                      <span
                        className={`text-[10.5px] tabular-nums ${
                          active ? 'text-primary/85' : 'text-muted-foreground/75'
                        }`}
                      >
                        {count}
                      </span>
                    )}
                  </button>
                )
              })}
            </div>
            <div className="flex items-center gap-2 text-xs">
              {compareRefs.length >= 2 && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={() => setMainTab('compare')}
                  className="h-7 px-2.5 text-xs border-primary/40 text-primary"
                >
                  <Scale className="mr-1 h-3 w-3" />
                  对比已选 {compareRefs.length} 个岗位 →
                </Button>
              )}
              <button
                type="button"
                onClick={() => void loadWorkspace(stageFilter)}
                aria-label="刷新列表"
                className="rounded-lg p-1.5 text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground"
              >
                <RefreshCw className="h-3.5 w-3.5" />
              </button>
            </div>
          </div>

          {(hasChatFirstFollowItems || resumeFilter !== 'ALL') && (
            <div className="flex flex-wrap items-center gap-1.5 px-0.5 text-[11.5px]">
              <span className="text-muted-foreground mr-0.5">简历送达：</span>
              {(
                [
                  { key: 'ALL', label: '全部', count: workspace?.items.length ?? 0, activeCls: 'border-primary/45 bg-primary/12 text-primary font-semibold', title: '显示当前阶段下的全部跟进岗位' },
                  { key: 'NOT_SENT', label: '未发简历/待标', count: resumeFilterCounts.NOT_SENT, activeCls: 'border-amber-500 bg-amber-500/15 text-amber-900 dark:text-amber-200 font-semibold', title: '仅按简历送达状态筛选（尚未发简历或未标注的在途跟进岗）；岗位阶段仍可能是已打招呼或已沟通' },
                  { key: 'UNCONFIRMED', label: '图简待核对', count: resumeFilterCounts.UNCONFIRMED, activeCls: 'border-orange-500 bg-orange-500/15 text-orange-900 dark:text-orange-200 font-semibold', title: '图片简历已尝试上传但未观察到回执的在途岗位' },
                  { key: 'IMAGE_SENT', label: '含图简', count: resumeFilterCounts.IMAGE_SENT, activeCls: 'border-teal-500 bg-teal-500/15 text-teal-800 dark:text-teal-200 font-semibold', title: '已确认附带图片简历的在途岗位' },
                  { key: 'RESUME_SENT', label: '已发简历', count: resumeFilterCounts.RESUME_SENT, activeCls: 'border-emerald-500 bg-emerald-500/15 text-emerald-800 dark:text-emerald-200 font-semibold', title: '已发送完整简历的在途岗位' },
                ] as const
              )
                .filter((opt) => opt.key === 'ALL' || opt.count > 0 || resumeFilter === opt.key)
                .map((opt) => {
                  const active = resumeFilter === opt.key
                  return (
                    <button
                      key={opt.key}
                      type="button"
                      title={opt.title}
                      onClick={() => setResumeFilter(opt.key)}
                      className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-0.5 transition-colors cursor-pointer ${
                        active
                          ? opt.activeCls
                          : 'border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#171d29] text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      <span>{opt.label}</span>
                      <span className="text-[10.5px] tabular-nums opacity-80">{opt.count}</span>
                    </button>
                  )
                })}
            </div>
          )}

          {stageFilter === 'REJECTED' && workspace?.rejectionSummary && (
            <RejectionSummaryPanel
              summary={workspace.rejectionSummary}
              aiConfigured={Boolean(workspace.aiConfigured)}
              aiInsight={aiRejectionInsight}
              generatingAi={generatingRejectionAi}
              onGenerateAi={handleGenerateAiRejectionInsight}
              onNotice={(n) => setNotice(n)}
            />
          )}

          {loading && !workspace ? (
            <Card className="py-14 text-center text-xs text-muted-foreground">正在加载跨平台跟进与情报档案...</Card>
          ) : !workspace || followResumeItems.length === 0 ? (
            <Card className="p-6">
              <div className="flex flex-wrap items-center justify-between gap-4">
                <div className="space-y-1">
                  <div className="text-sm font-semibold text-foreground">
                    {hasFollowSearch && hasFollowScopeFilters
                      ? `当前筛选下未找到包含「${deferredFollowKeyword.trim()}」的跟进岗位`
                      : resumeFilter !== 'ALL'
                      ? '当前简历状态筛选下暂无跟进岗位'
                      : '当前筛选下暂无跟进岗位'}
                  </div>
                  <div className="text-xs text-muted-foreground">
                    {hasFollowSearch && hasFollowScopeFilters
                      ? '可清空关键词，或切到全部跟进继续查找。'
                      : resumeFilter !== 'ALL'
                      ? '可切回「全部」查看该阶段下的所有跟进岗位。'
                      : '你可以切到「平台动态」只读同步已登录平台的 HR 回复与邀面试并一键纳入，或直接从本地岗位库挑选机会。'}
                  </div>
                </div>
                <div className="flex flex-wrap items-center gap-2 max-w-full">
                  {hasFollowSearch && hasFollowScopeFilters ? (
                    <>
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        onClick={() => setFollowKeyword('')}
                        className="h-8 px-3 text-xs"
                      >
                        清空关键词
                      </Button>
                      <Button
                        type="button"
                        size="sm"
                        onClick={resetFollowFiltersKeepSearch}
                        className="h-8 px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                      >
                        在全部跟进中搜索
                      </Button>
                    </>
                  ) : resumeFilter !== 'ALL' ? (
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={() => setResumeFilter('ALL')}
                      className="h-8 px-3 text-xs border-primary/40 text-primary"
                    >
                      查看全部简历状态
                    </Button>
                  ) : (
                    <>
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        onClick={() => setMainTab('comm')}
                        className="h-8 px-3 text-xs border-primary/40 text-primary"
                      >
                        <Inbox className="mr-1 h-3.5 w-3.5" />
                        查看平台动态{pendingCommCount > 0 ? `（${pendingCommCount}）` : ''}
                      </Button>
                      <Button
                        type="button"
                        size="sm"
                        onClick={() => openPicker('follow')}
                        className="h-8 px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                      >
                        <Plus className="mr-1 h-3.5 w-3.5" />
                        从本地岗位库添加跟进
                      </Button>
                    </>
                  )}
                </div>
              </div>
            </Card>
          ) : (
            <div className="grid grid-cols-1 lg:grid-cols-12 gap-4 items-start">
              {/* 左侧紧凑跟进列表 + 本地关键词筛选 + 轻量动线引导（4 列） */}
              <div className="lg:col-span-4 space-y-3 min-w-0">
              <Card className="overflow-hidden">
                <div className="border-b border-slate-100 dark:border-white/[0.07] bg-slate-50/55 dark:bg-white/[0.015] p-2.5 space-y-1.5">
                  <div className="relative">
                    <Search className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-muted-foreground" />
                    <Input
                      type="text"
                      value={followKeyword}
                      onChange={(e) => setFollowKeyword(e.target.value)}
                      onKeyDown={(e) => {
                        if (e.key === 'Escape' && followKeyword) {
                          e.stopPropagation()
                          setFollowKeyword('')
                        }
                      }}
                      aria-label="在当前跟进列表中搜索"
                      placeholder="搜公司 / 岗位 / HR / 消息预览 / 备注…"
                      className={`h-8 pl-8 text-xs rounded-lg bg-white dark:bg-[#171d29] border-slate-200/90 dark:border-white/12 ${
                        followKeyword ? 'pr-7' : 'pr-3'
                      }`}
                    />
                    {followKeyword && (
                      <button
                        type="button"
                        onClick={() => setFollowKeyword('')}
                        aria-label="清空搜索词"
                        className="absolute right-2 top-1/2 -translate-y-1/2 rounded-full p-0.5 text-muted-foreground hover:text-foreground hover:bg-slate-100 dark:hover:bg-white/10 transition-colors cursor-pointer"
                      >
                        <X className="h-3.5 w-3.5" />
                      </button>
                    )}
                  </div>
                  {hasFollowSearch && (
                    <div className="flex items-center justify-between gap-2 px-0.5 text-[11px] text-muted-foreground">
                      <span className="tabular-nums">
                        命中 {filteredFollowItems.length} / {followResumeItems.length} 条
                      </span>
                      {hasFollowScopeFilters && (
                        <button
                          type="button"
                          onClick={resetFollowFiltersKeepSearch}
                          className="text-primary hover:underline cursor-pointer"
                        >
                          在全部跟进中搜
                        </button>
                      )}
                    </div>
                  )}
                </div>

                {filteredFollowItems.length === 0 ? (
                  <div className="px-4 py-10 text-center space-y-2.5">
                    <div className="text-xs font-medium text-foreground">
                      未找到包含「{deferredFollowKeyword.trim()}」的跟进岗位
                    </div>
                    <div className="text-[11px] text-muted-foreground">
                      {hasFollowScopeFilters
                        ? '当前仅在已选阶段/简历状态中筛选，可清空关键词或搜全部跟进。'
                        : '可尝试公司简称、HR 姓氏、消息片段或备注关键词。'}
                    </div>
                    <div className="flex flex-wrap items-center justify-center gap-2 pt-0.5">
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        onClick={() => setFollowKeyword('')}
                        className="h-7 px-2.5 text-xs"
                      >
                        清空关键词
                      </Button>
                      {hasFollowScopeFilters && (
                        <Button
                          type="button"
                          size="sm"
                          onClick={resetFollowFiltersKeepSearch}
                          className="h-7 px-2.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                        >
                          在全部跟进中搜索
                        </Button>
                      )}
                    </div>
                  </div>
                ) : (
                <div className="divide-y divide-slate-100 dark:divide-white/[0.07] max-h-[70vh] overflow-y-auto">
                  {filteredFollowItems.map((item) => {
                    const key = offerKey(item)
                    const active = key === effectiveSelectedKey
                    const inCompare = item.jobId != null && compareRefs.some((r) => offerKey(r) === offerKey(item))
                    const stMeta = trackerStageMeta(item.stage)
                    return (
                      <div
                        key={key}
                        className={`group px-3.5 py-3 transition-colors cursor-pointer ${
                          active
                            ? 'bg-primary/[0.07] dark:bg-primary/[0.14]'
                            : 'hover:bg-slate-50/80 dark:hover:bg-white/[0.025]'
                        }`}
                        onClick={() => setSelectedKey(key)}
                      >
                        <div className="flex items-start justify-between gap-2">
                          <div className="min-w-0 flex-1">
                            <div className="flex flex-wrap items-center gap-1.5">
                              <span className="text-[13px] font-semibold text-foreground truncate">{item.jobName}</span>
                              {item.grade && (
                                <span className="rounded bg-primary/12 px-1.5 py-0.2 text-[10px] font-bold text-primary tabular-nums">
                                  {item.grade} · {item.totalScore != null ? item.totalScore.toFixed(1) : '-'}
                                </span>
                              )}
                              {item.jobId == null ? (
                                <span className="rounded border border-sky-500/30 bg-sky-500/10 px-1.5 py-0.2 text-[10px] font-medium text-sky-700 dark:text-sky-300">
                                  平台自动同步
                                </span>
                              ) : item.latestComm ? (
                                <span className="rounded border border-sky-500/25 bg-sky-500/[0.08] px-1.5 py-0.2 text-[10px] text-sky-700 dark:text-sky-300">
                                  含平台同步
                                </span>
                              ) : (
                                <span className="rounded border border-slate-200 dark:border-white/15 px-1.5 py-0.2 text-[10px] text-muted-foreground">
                                  人工跟进
                                </span>
                              )}
                            </div>
                            <div className="flex items-center gap-1 text-[11.5px] text-muted-foreground truncate mt-0.5">
                              <PlatformBrandLogo
                                platform={item.platform}
                                description={item.platformLabel}
                                className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                              />
                              <span className="truncate">{item.companyName}</span>
                              <span className="opacity-40 shrink-0">·</span>
                              <span className="shrink-0">{item.platformLabel}</span>
                              {item.location ? <span className="truncate">· {item.location}</span> : null}
                            </div>
                          </div>

                          <div className="flex items-center gap-1 shrink-0" onClick={(e) => e.stopPropagation()}>
                            {item.jobId != null && (
                              <button
                                type="button"
                                onClick={() => toggleCompareItem({ platform: item.platform, jobId: item.jobId!, jobKey: item.jobKey, trackId: item.trackId })}
                                title={inCompare ? '移出对比' : '加入多 Offer 对比'}
                                className={`inline-flex items-center gap-1 rounded-md border px-1.5 py-0.5 text-[10.5px] font-medium transition-colors ${
                                  inCompare
                                    ? 'border-primary bg-primary text-primary-foreground'
                                    : 'border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] text-muted-foreground hover:text-foreground'
                                }`}
                              >
                                {inCompare ? <Check className="h-3 w-3" /> : <Scale className="h-3 w-3" />}
                                对比
                              </button>
                            )}
                            <button
                              type="button"
                              onClick={() => openRemoveDialog(item)}
                              title="移出跟进列表"
                              aria-label="移出跟进列表"
                              className="rounded-md p-1 text-muted-foreground/70 hover:text-rose-600 hover:bg-rose-500/10 transition-colors"
                            >
                              <Trash2 className="h-3.5 w-3.5" />
                            </button>
                          </div>
                        </div>

                        {item.latestComm && (
                          <div className="mt-1.5 flex items-center gap-1.5 text-[11px] text-muted-foreground min-w-0">
                            <span className={`shrink-0 rounded-full border px-1.5 py-0.2 text-[10px] font-medium ${commStatusChipCls(item.latestComm.commStatus)}`}>
                              {item.latestComm.commStatusLabel}
                            </span>
                            {item.latestComm.unreadCount > 0 && (
                              <span className="shrink-0 rounded-full bg-rose-500/15 px-1.5 py-0.2 text-[10px] font-semibold text-rose-600 dark:text-rose-400 tabular-nums">
                                未读 {item.latestComm.unreadCount}
                              </span>
                            )}
                            {item.latestComm.lastMessagePreview && (
                              <span className="truncate privacy-mask-strong">{item.latestComm.lastMessagePreview}</span>
                            )}
                          </div>
                        )}

                        {(item.interviewRound || item.nextActionAt) && (
                          <div className="mt-1.5 inline-flex items-center gap-1.5 rounded-md bg-violet-500/[0.08] px-2 py-0.5 text-[11px] text-violet-800 dark:text-violet-300 max-w-full">
                            <CalendarClock className="h-3 w-3 shrink-0" />
                            <span className="truncate tabular-nums privacy-mask">
                              {[item.interviewRound, item.nextActionAt].filter(Boolean).join(' · ')}
                            </span>
                          </div>
                        )}

                        <div className="mt-2 flex flex-wrap items-center justify-between gap-2 text-[11px]">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <span className={`rounded-full border px-2 py-0.2 text-[10.5px] font-medium ${stMeta.chipCls}`}>
                              {item.stageLabel || trackerStageLabel(item.stage, item.platform)}
                            </span>
                            {item.stage === 'REJECTED' && (
                              item.rejectionReview ? (
                                <span className="inline-flex items-center gap-1 rounded-full border border-amber-500/35 bg-amber-500/12 px-1.5 py-0.2 text-[10px] font-medium text-amber-900 dark:text-amber-200">
                                  <BookOpen className="h-2.5 w-2.5" />
                                  {item.rejectionReview.stoppedRoundLabel
                                    ? `已复盘·${item.rejectionReview.stoppedRoundLabel.split('（')[0]}`
                                    : '已复盘'}
                                </span>
                              ) : (
                                <span className="rounded-full border border-dashed border-amber-500/40 px-1.5 py-0.2 text-[10px] text-amber-700 dark:text-amber-300">
                                  待复盘
                                </span>
                              )
                            )}
                            {isChatFirstPlatform(item.platform) && (() => {
                              const rBadge = resumeSentBadgeMeta(item.resumeSentStatus || item.tracker?.resumeSentStatus)
                              return rBadge ? (
                                <span className={`rounded-full border px-1.5 py-0.2 text-[10px] font-medium ${rBadge.chipCls}`}>
                                  {rBadge.label}
                                </span>
                              ) : null
                            })()}
                            {item.intelCount > 0 && (
                              <span className="inline-flex items-center gap-1 rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.2 text-muted-foreground tabular-nums">
                                <MessageSquarePlus className="h-3 w-3 text-primary" />
                                {item.intelCount} 条
                                {item.hasUnappliedIntel && (
                                  <span className="h-1.5 w-1.5 rounded-full bg-amber-500" title="有新情报待增量重评" />
                                )}
                              </span>
                            )}
                            {item.redFlagCount > 0 && (
                              <span className="inline-flex items-center gap-0.5 text-rose-600 dark:text-rose-400 tabular-nums">
                                <AlertTriangle className="h-3 w-3" />
                                {item.redFlagCount}
                              </span>
                            )}
                          </div>

                          <div className={`text-muted-foreground tabular-nums ${privacyMode ? 'privacy-mask-strong' : ''}`}>
                            {item.annualCashMidWan != null ? `${item.annualCashMidWan.toFixed(1)}万` : item.listedSalary || '-'}
                            {item.effectiveHourlyWageYuan != null && (
                              <span className="ml-1.5 font-medium text-foreground">
                                ¥{Math.round(item.effectiveHourlyWageYuan)}/时
                              </span>
                            )}
                          </div>
                        </div>
                      </div>
                    )
                  })}
                </div>
                )}
              </Card>

              {/* 左栏少岗时的轻量动线引导（消除大片冷清空白，串联「平台动态 → 跟进与情报」） */}
              {pendingCommCount > 0 && workspace.items.length <= 3 && (
                <button
                  type="button"
                  onClick={() => setMainTab('comm')}
                  className="w-full text-left rounded-2xl border border-dashed border-primary/35 bg-primary/[0.035] hover:bg-primary/[0.07] dark:bg-primary/[0.06] dark:hover:bg-primary/[0.11] px-4 py-3 transition-colors group"
                >
                  <div className="flex items-center justify-between gap-2 text-xs font-semibold text-primary">
                    <span className="inline-flex items-center gap-1.5">
                      <Inbox className="h-3.5 w-3.5" />
                      <span>{pendingCommCount} 条平台沟通动态待筛选</span>
                    </span>
                    <ArrowRight className="h-3.5 w-3.5 transition-transform group-hover:translate-x-0.5" />
                  </div>
                  <p className="mt-1 text-[11px] text-muted-foreground leading-relaxed">
                    前往「平台动态」快速浏览已同步的 HR 回复，将意向岗位一键纳入跟进列表。
                  </p>
                </button>
              )}
              </div>

              {/* 右侧详情与情报/谈薪工作区（8 列） */}
              <Card className="lg:col-span-8 overflow-hidden">
                {!selectedItem ? (
                  <div className="py-16 text-center text-xs text-muted-foreground">
                    {hasFollowSearch ? '左侧列表暂无匹配岗位，可调整搜索词或清空筛选' : '请在左侧选择一个跟进岗位'}
                  </div>
                ) : (
                  <div className="divide-y divide-slate-100 dark:divide-white/[0.07]">
                    {/* 岗位头 + 专属轻量进度栏 */}
                    <div className="p-4 sm:p-5 space-y-3">
                      <div className="flex flex-wrap items-start justify-between gap-2.5">
                        <div className="min-w-0">
                          <div className="flex flex-wrap items-center gap-2">
                            <h2 className="text-base font-bold text-foreground">{selectedItem.jobName}</h2>
                            {selectedItem.grade && (
                              <span className="rounded-md bg-primary/12 px-2 py-0.5 text-xs font-bold text-primary tabular-nums">
                                {selectedItem.grade} · {selectedItem.totalScore != null ? selectedItem.totalScore.toFixed(1) : '-'}
                              </span>
                            )}
                            {selectedItem.jobId == null ? (
                              <span className="rounded-full border border-sky-500/30 bg-sky-500/10 px-2 py-0.2 text-[10.5px] font-medium text-sky-700 dark:text-sky-300">
                                平台自动同步
                              </span>
                            ) : selectedItem.latestComm ? (
                              <span className="rounded-full border border-sky-500/25 bg-sky-500/[0.08] px-2 py-0.2 text-[10.5px] text-sky-700 dark:text-sky-300">
                                含平台自动同步
                              </span>
                            ) : (
                              <span className="rounded-full border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/[0.04] px-2 py-0.2 text-[10.5px] text-muted-foreground">
                                人工跟进
                              </span>
                            )}
                          </div>
                          <div className="text-xs text-muted-foreground mt-0.5 flex flex-wrap items-center gap-2">
                            <span>{selectedItem.companyName}</span>
                            <span>·</span>
                            <span className="inline-flex items-center gap-1">
                              <PlatformBrandLogo
                                platform={selectedItem.platform}
                                description={selectedItem.platformLabel}
                                className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                              />
                              <span>{selectedItem.platformLabel}</span>
                            </span>
                            {selectedItem.listedSalary && (
                              <>
                                <span>·</span>
                                <span className={privacyMode ? 'privacy-mask-strong' : ''}>{selectedItem.listedSalary}</span>
                              </>
                            )}
                          </div>
                        </div>

                        <div className="flex flex-wrap items-center gap-1.5 max-w-full">
                          {selectedItem.jobId != null ? (
                            <Link
                              href={`${getPlatformDescriptor(selectedItem.platform).routePath}?tab=jobs&jobId=${selectedItem.jobId}${selectedItem.trackId != null && selectedItem.trackId > 0 ? `&trackId=${selectedItem.trackId}` : ''}`}
                              className="inline-flex items-center gap-1 rounded-lg border border-slate-200 dark:border-white/15 px-2.5 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
                            >
                              原岗详情
                              <ExternalLink className="h-3 w-3" />
                            </Link>
                          ) : safeHttpUrl(selectedItem.externalUrl) ? (
                            <a
                              href={safeHttpUrl(selectedItem.externalUrl)!}
                              target="_blank"
                              rel="noopener noreferrer"
                              onClick={(e) => handleControlledJobLinkClick(e, safeHttpUrl(selectedItem.externalUrl), selectedItem.platform)}
                              title="在择栖专用窗口中打开原平台（保持登录态不顶号）"
                              className="inline-flex items-center gap-1 rounded-lg border border-slate-200 dark:border-white/15 px-2.5 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
                            >
                              原平台查看
                              <ExternalLink className="h-3 w-3" />
                            </a>
                          ) : null}
                          <button
                            type="button"
                            onClick={() => openRemoveDialog(selectedItem)}
                            className="inline-flex items-center gap-1 rounded-lg border border-slate-200 dark:border-white/15 px-2.5 py-1 text-xs text-muted-foreground hover:border-rose-300 hover:text-rose-600 dark:hover:text-rose-400 transition-colors"
                            title="移出跟进列表"
                          >
                            <Trash2 className="h-3 w-3" />
                            移出
                          </button>
                        </div>
                      </div>

                      {/* T-16：平台只读沟通/投递最新动态条 */}
                      {selectedItem.latestComm && (
                        <div className="rounded-xl border border-sky-500/25 bg-sky-500/[0.045] dark:bg-sky-500/[0.08] px-3.5 py-2.5 text-xs space-y-1.5">
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <div className="flex flex-wrap items-center gap-1.5">
                              <span className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.2 text-[10.5px] ${commStatusChipCls(selectedItem.latestComm.commStatus)}`}>
                                <PlatformBrandLogo
                                  platform={selectedItem.latestComm.platform}
                                  description={selectedItem.latestComm.platformLabel}
                                  className="h-3 w-3 rounded-[2px] shrink-0"
                                />
                                <span>{selectedItem.latestComm.platformLabel} · {selectedItem.latestComm.commStatusLabel}</span>
                              </span>
                              {selectedItem.latestComm.unreadCount > 0 && (
                                <span className="rounded-full bg-rose-500/15 px-1.5 py-0.2 text-[10.5px] font-semibold text-rose-600 dark:text-rose-400 tabular-nums">
                                  未读 {selectedItem.latestComm.unreadCount}
                                </span>
                              )}
                              {selectedItem.latestComm.hrName && (
                                <span className="text-[11px] text-muted-foreground privacy-mask">
                                  {selectedItem.latestComm.hrName}
                                  {selectedItem.latestComm.hrTitle ? ` · ${selectedItem.latestComm.hrTitle}` : ''}
                                </span>
                              )}
                              {selectedItem.latestComm.lastActivityLabel && (
                                <span className="text-[11px] text-muted-foreground/80 tabular-nums">
                                  · {selectedItem.latestComm.lastActivityLabel}
                                </span>
                              )}
                            </div>

                            <div className="flex flex-wrap items-center gap-1.5 max-w-full">
                              {selectedItem.jobId != null && (
                                <button
                                  type="button"
                                  onClick={() => handleSendCommToIntel(selectedItem)}
                                  className="inline-flex items-center gap-1 rounded-md border border-primary/35 bg-white dark:bg-[#171d29] px-2 py-0.5 text-[11px] font-medium text-primary hover:bg-primary/10 transition-colors"
                                >
                                  <MessageSquarePlus className="h-3 w-3" />
                                  记入一手情报
                                </button>
                              )}
                              <button
                                type="button"
                                onClick={() => setReplyAdvisorSnapshot(selectedItem.latestComm ?? null)}
                                className="inline-flex items-center gap-1 rounded-md border border-primary/40 bg-primary/8 px-2 py-0.5 text-[11px] font-medium text-primary hover:bg-primary/15 transition-colors"
                              >
                                <MessageSquare className="h-3 w-3" />
                                回复参谋
                              </button>
                              {(() => {
                                const replyUrl = safeHttpUrl(selectedItem.latestComm.chatUrl || selectedItem.latestComm.externalUrl)
                                if (!replyUrl) return null
                                const isBossListFallback =
                                  (selectedItem.latestComm.platform || selectedItem.platform) === 'boss' &&
                                  /^https?:\/\/(?:www\.)?zhipin\.com\/web\/geek\/chat\/?$/i.test(replyUrl)
                                return (
                                  <a
                                    href={replyUrl}
                                    target="_blank"
                                    rel="noopener noreferrer"
                                    onClick={(e) => handleControlledJobLinkClick(e, replyUrl, selectedItem.latestComm?.platform || selectedItem.platform)}
                                    title={
                                      isBossListFallback
                                        ? '该历史记录暂缺招聘者直达编号，将在择栖专用窗口打开 Boss 聊天列表'
                                        : '在择栖专用窗口中打开沟通页回复（日常聊天也推荐手机 APP）'
                                    }
                                    className="inline-flex items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-2 py-0.5 text-[11px] text-muted-foreground hover:text-foreground transition-colors"
                                  >
                                    {isBossListFallback ? '打开聊天列表' : '去原平台回复'}
                                    <ExternalLink className="h-3 w-3" />
                                  </a>
                                )
                              })()}
                            </div>
                          </div>
                          {selectedItem.latestComm.lastMessagePreview && (
                            <div className="text-[12px] text-foreground/90 leading-relaxed break-words privacy-mask-strong">
                              「{selectedItem.latestComm.lastMessagePreview}」
                            </div>
                          )}
                        </div>
                      )}

                      {/* 专属极简阶段进度 + 面试节点条（消除与下方情报/谈薪重叠） */}
                      <div className="rounded-xl bg-slate-50/70 dark:bg-white/[0.025] border border-slate-200/75 dark:border-white/10 px-3 py-2.5 space-y-2 text-xs">
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <div className="flex flex-wrap items-center gap-1">
                            {TRACKER_STAGES.map((s) => {
                              const isCurrent = selectedItem.stage === s.key
                              const isClosed = s.key === 'REJECTED' || s.key === 'WITHDRAWN'
                              return (
                                <button
                                  key={s.key}
                                  type="button"
                                  disabled={stageUpdating}
                                  onClick={() => {
                                    if (!isCurrent) void updateJobStageOrSchedule(selectedItem, { stage: s.key })
                                  }}
                                  className={`rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors cursor-pointer disabled:opacity-60 ${
                                    isCurrent
                                      ? `${s.chipCls} ring-1 ring-inset ring-current/25 font-semibold`
                                      : isClosed
                                      ? 'border-transparent text-muted-foreground/75 hover:border-slate-200 dark:hover:border-white/15 hover:text-foreground'
                                      : 'border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] text-slate-600 dark:text-slate-300 hover:border-primary/40 hover:text-foreground'
                                  }`}
                                >
                                  {trackerStageLabel(s.key, selectedItem.platform)}
                                </button>
                              )
                            })}
                          </div>

                          <div className="flex flex-wrap items-center gap-2 shrink-0">
                            {selectedItem.tracker?.manualStageLocked && (
                              <button
                                type="button"
                                disabled={stageUpdating}
                                onClick={() =>
                                  void updateJobStageOrSchedule(
                                    selectedItem,
                                    { unlockStage: true },
                                    '已解除手动阶段锁定，后续同步将恢复自动推进'
                                  )
                                }
                                title="已按你的手动选择锁定阶段，后续自动同步不会覆盖；点击解除锁定"
                                className="inline-flex items-center gap-1 rounded-full border border-slate-200/80 dark:border-white/12 bg-white/80 dark:bg-white/[0.04] px-2 py-0.5 text-[10.5px] text-muted-foreground hover:border-amber-400/60 hover:text-foreground transition-colors cursor-pointer disabled:opacity-60"
                              >
                                <Lock className="h-2.5 w-2.5" />
                                <span>已手动锁定 · 解锁</span>
                              </button>
                            )}
                            <button
                              type="button"
                              onClick={() => setEditingSchedule((v) => !v)}
                              className="inline-flex items-center gap-1 text-[11px] font-medium text-muted-foreground hover:text-primary shrink-0 transition-colors"
                            >
                              <CalendarClock className="h-3.5 w-3.5" />
                              <span>
                                {selectedItem.interviewRound || selectedItem.nextActionAt ? (
                                  <span className="privacy-mask">{[selectedItem.interviewRound, selectedItem.nextActionAt].filter(Boolean).join(' · ')}</span>
                                ) : '记面试时间 / 轮次'}
                              </span>
                            </button>
                          </div>
                        </div>

                        {isChatFirstPlatform(selectedItem.platform) && selectedItem.tracked && (
                          <div className="flex flex-wrap items-center gap-1.5 pt-1.5 border-t border-slate-200/60 dark:border-white/10 text-[11px]">
                            <span className="text-muted-foreground">简历送达：</span>
                            {RESUME_SENT_OPTIONS.map((opt) => {
                              const currentResume = (selectedItem.resumeSentStatus || selectedItem.tracker?.resumeSentStatus || '').toUpperCase()
                              const isCurrent = currentResume === opt.key
                              return (
                                <button
                                  key={opt.key}
                                  type="button"
                                  disabled={stageUpdating}
                                  onClick={() => {
                                    if (!isCurrent) {
                                      void updateJobStageOrSchedule(
                                        selectedItem,
                                        { resumeSentStatus: opt.key },
                                        `已更新简历状态为「${opt.label}」`
                                      )
                                    }
                                  }}
                                  className={`rounded-full border px-2 py-0.5 text-[10.5px] font-medium transition-colors cursor-pointer disabled:opacity-60 ${
                                    isCurrent
                                      ? `${opt.chipCls} ring-1 ring-inset ring-current/25 font-semibold`
                                      : 'border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] text-slate-600 dark:text-slate-300 hover:border-teal-400/60 hover:text-foreground'
                                  }`}
                                >
                                  {opt.label}
                                </button>
                              )
                            })}
                          </div>
                        )}

                        {editingSchedule && (
                          <div className="flex flex-wrap items-center gap-2 pt-2 border-t border-slate-200/60 dark:border-white/10">
                            <Input
                              value={draftRound}
                              onChange={(e) => setDraftRound(e.target.value)}
                              maxLength={60}
                              placeholder="当前轮次，如：一面业务面"
                              className="h-8 text-xs flex-1 min-w-[140px] bg-white dark:bg-[#171d29] privacy-mask"
                            />
                            <Input
                              value={draftNextAction}
                              onChange={(e) => setDraftNextAction(e.target.value)}
                              maxLength={40}
                              placeholder="下次时间，如：周四 14:30 腾讯会议"
                              className="h-8 text-xs flex-1 min-w-[160px] bg-white dark:bg-[#171d29] privacy-mask"
                            />
                            <Button
                              type="button"
                              size="sm"
                              disabled={stageUpdating}
                              onClick={() => {
                                const schedulePatch: TrackerChanges = {}
                                const nextRound = draftRound.trim()
                                const nextAt = draftNextAction.trim()
                                if (selectedItem.tracked) {
                                  if (nextRound !== (selectedItem.interviewRound || '')) schedulePatch.interviewRound = nextRound
                                  if (nextAt !== (selectedItem.nextActionAt || '')) schedulePatch.nextActionAt = nextAt
                                } else {
                                  if (nextRound) schedulePatch.interviewRound = nextRound
                                  if (nextAt) schedulePatch.nextActionAt = nextAt
                                }
                                if (Object.keys(schedulePatch).length === 0) {
                                  setEditingSchedule(false)
                                  return
                                }
                                void updateJobStageOrSchedule(
                                  selectedItem,
                                  schedulePatch,
                                  '已更新面试轮次与时间节点'
                                )
                              }}
                              className="h-8 px-2.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                            >
                              {stageUpdating ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                              保存节点
                            </Button>
                            <button
                              type="button"
                              onClick={() => setEditingSchedule(false)}
                              className="text-[11px] text-muted-foreground hover:text-foreground px-1"
                            >
                              取消
                            </button>
                          </div>
                        )}
                      </div>

                      {/* 详情子切换：清雅底部下划线 Tab（未通过岗位自动优先突出「未通过复盘」） */}
                      {(selectedItem.jobId != null || selectedItem.stage === 'REJECTED' || Boolean(selectedItem.rejectionReview)) && (
                        <div className="flex items-center gap-5 border-b border-slate-200/80 dark:border-white/10 -mx-4 sm:-mx-5 px-4 sm:px-5 -mb-4 sm:-mb-5 pt-1">
                          <div data-tour-anchor="offers-intel-tabs" className="inline-flex items-center gap-5">
                          {(selectedItem.stage === 'REJECTED' || Boolean(selectedItem.rejectionReview)) && (
                            <button
                              type="button"
                              onClick={() => setDetailSubTab('review')}
                              className={`inline-flex items-center gap-1.5 border-b-2 pb-2.5 text-xs transition-colors -mb-px cursor-pointer ${
                                detailSubTab === 'review'
                                  ? 'border-amber-600 dark:border-amber-400 text-amber-800 dark:text-amber-300 font-semibold'
                                  : 'border-transparent text-muted-foreground hover:text-foreground font-medium'
                              }`}
                            >
                              <BookOpen className="h-3.5 w-3.5" />
                              <span>未通过复盘</span>
                              {selectedItem.rejectionReview && (
                                <span className="rounded-full bg-amber-500/15 px-1.5 py-0.2 text-[10px] font-medium text-amber-800 dark:text-amber-200">
                                  已记
                                </span>
                              )}
                            </button>
                          )}
                          <button
                            type="button"
                            onClick={() => setDetailSubTab('intel')}
                            className={`inline-flex items-center gap-1.5 border-b-2 pb-2.5 text-xs transition-colors -mb-px cursor-pointer ${
                              detailSubTab === 'intel'
                                ? 'border-primary text-primary font-semibold'
                                : 'border-transparent text-muted-foreground hover:text-foreground font-medium'
                            }`}
                          >
                            <MessageSquarePlus className="h-3.5 w-3.5" />
                            <span>{selectedItem.jobId != null ? '一手情报与重评' : '沟通与备忘'}</span>
                            {selectedItem.jobId != null && (
                              <span className={`rounded-full px-1.5 py-0.2 text-[10px] tabular-nums ${
                                detailSubTab === 'intel'
                                  ? 'bg-primary/12 text-primary'
                                  : 'bg-slate-100 dark:bg-white/10 text-muted-foreground'
                              }`}>
                                {selectedItem.intelCount}
                              </span>
                            )}
                          </button>
                          {selectedItem.jobId != null && (
                            <button
                              type="button"
                              onClick={() => setDetailSubTab('negotiation')}
                              className={`inline-flex items-center gap-1.5 border-b-2 pb-2.5 text-xs transition-colors -mb-px cursor-pointer ${
                                detailSubTab === 'negotiation'
                                  ? 'border-primary text-primary font-semibold'
                                  : 'border-transparent text-muted-foreground hover:text-foreground font-medium'
                              }`}
                            >
                              <Wallet className="h-3.5 w-3.5" />
                              <span>谈薪与有效时薪</span>
                            </button>
                          )}
                          </div>
                        </div>
                      )}
                    </div>

                    <div className="p-4 sm:p-5">
                      {detailSubTab === 'review' && (selectedItem.stage === 'REJECTED' || Boolean(selectedItem.rejectionReview)) ? (
                        <RejectionReviewCard
                          key={`offers-review:${offerKey(selectedItem)}`}
                          platform={selectedItem.platform}
                          jobId={selectedItem.jobId}
                          trackerId={selectedItem.tracker?.id}
                          companyName={selectedItem.companyName}
                          jobName={selectedItem.jobName}
                          review={selectedItem.rejectionReview}
                          onSaved={async () => {
                            setDetailRefreshTick((v) => v + 1)
                            await loadWorkspace()
                          }}
                          onNotice={(n) => setNotice(n)}
                        />
                      ) : selectedItem.jobId == null ? (
                        <div className="space-y-3 text-xs">
                          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.025] px-3.5 py-2.5 text-muted-foreground">
                            该岗位来自平台沟通/投递只读同步，暂未收录在本地岗位库中；你可以在这里直接维护阶段、面试排期、薪资备忘与沟通笔记。
                          </div>
                          <div className="space-y-1.5">
                            <label className="text-[11.5px] font-medium text-foreground">谈薪 / 待遇备忘</label>
                            <Input
                              value={draftOffDbSalaryNotes}
                              onChange={(e) => setDraftOffDbSalaryNotes(e.target.value)}
                              maxLength={300}
                              placeholder="例如：HR 报价 12-15K·13薪，双休，五险一金按全额"
                              className="h-8 text-xs privacy-mask-strong"
                            />
                          </div>
                          <div className="space-y-1.5">
                            <label className="text-[11.5px] font-medium text-foreground">沟通与面试笔记</label>
                            <textarea
                              value={draftOffDbUserNotes}
                              onChange={(e) => setDraftOffDbUserNotes(e.target.value)}
                              maxLength={2000}
                              rows={5}
                              placeholder="记录 HR 回复要点、面试官提问与个人感受..."
                              className="w-full rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-3 py-2 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-primary/30 privacy-mask-strong"
                            />
                          </div>
                          <div className="flex justify-end">
                            <Button
                              type="button"
                              size="sm"
                              disabled={stageUpdating}
                              onClick={() => {
                                const offDbPatch: TrackerChanges = {}
                                const nextSalary = draftOffDbSalaryNotes.trim()
                                const nextNotes = draftOffDbUserNotes.trim()
                                if (nextSalary !== (selectedItem.salaryNotes || '')) offDbPatch.salaryNotes = nextSalary
                                if (nextNotes !== (selectedItem.userNotes || '')) offDbPatch.userNotes = nextNotes
                                if (Object.keys(offDbPatch).length === 0) return
                                void updateJobStageOrSchedule(
                                  selectedItem,
                                  offDbPatch,
                                  '已保存跟进备忘'
                                )
                              }}
                              className="h-8 px-3 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                            >
                              {stageUpdating ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <Save className="mr-1 h-3.5 w-3.5" />}
                              保存备忘
                            </Button>
                          </div>
                        </div>
                      ) : detailSubTab === 'intel' ? (
                        <JobIntelPanel
                          key={`offers-intel:${selectedItem.platform}:${selectedItem.jobId}:${selectedItem.trackId ?? 'default'}`}
                          platform={selectedItem.platform}
                          jobId={selectedItem.jobId}
                          trackId={selectedItem.trackId}
                          refreshKey={detailRefreshTick}
                          prefillDraft={intelPrefill && intelPrefill.key === offerKey(selectedItem) ? intelPrefill : null}
                          onPrefillApplied={(seq) => setIntelPrefill((draft) => draft?.seq === seq ? null : draft)}
                          onIntelChanged={() => {
                            setDetailRefreshTick((v) => v + 1)
                            void loadWorkspace()
                          }}
                          onReevalQueued={(msg) => setNotice({ ok: true, text: msg })}
                        />
                      ) : (
                        <NegotiationCard
                          key={`offers-neg:${selectedItem.platform}:${selectedItem.jobId}:${selectedItem.trackId ?? 'default'}`}
                          platform={selectedItem.platform}
                          jobId={selectedItem.jobId}
                          trackId={selectedItem.trackId}
                          refreshKey={detailRefreshTick}
                          onFactsSaved={() => {
                            setDetailRefreshTick((v) => v + 1)
                            setNotice({ ok: true, text: '已保存实聊条件并重算有效时薪' })
                            void loadWorkspace()
                          }}
                        />
                      )}
                    </div>
                  </div>
                )}
              </Card>
            </div>
          )}
        </div>
      )}

      {/* ==================== 视图 2：平台动态（四平台只读沟通与投递收件箱） ==================== */}
      {mainTab === 'comm' && (
        <div className="space-y-4">
          {/* 1. 平台同步状态与筛选卡片网格（视觉通道正交：外框/顶部指示线/虚线退隐专属于筛选态，卡内角标与文案专属于业务状态） */}
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 2xl:grid-cols-6 gap-3">
            {effectiveCommStates.map((st) => {
              const ready = st.loggedIn || st.savedSession
              const cooling = st.cooldownRemainingSeconds > 0
              const syncBlockReason = commSyncBlockReason(st)
              const isThisSyncing = syncingComm && (syncingTarget === st.platform || syncingTarget === 'ALL')
              const hasWarn = st.lastStatus === 'PARTIAL' || st.lastStatus === 'ERROR' || st.lastStatus === 'RISK_PAUSED' || st.lastStatus === 'SKIPPED_NOT_LOGGED_IN'
              const isAllMode = commPlatformFilter === 'ALL'
              const isPlatformFiltered = commPlatformFilter === st.platform
              const isDimmed = !isAllMode && !isPlatformFiltered
              const unreadThreads = st.unreadThreadCount ?? 0
              const statusText = st.loggedIn ? '在线' : st.savedSession ? '待命（已存会话）' : '未登录'
              const rawMsg = (st.lastMessage || '').trim()
              const isRedundantCountMsg = /^(?:读取|已读|已同步|同步)\s*\d+\s*条$/.test(rawMsg)
              const subtitleText = hasWarn
                ? rawMsg || '同步异常，请稍后重试'
                : !ready
                ? '未登录 · 请先前往对应平台页登录'
                : rawMsg && !isRedundantCountMsg
                ? rawMsg
                : unreadThreads > 0
                ? isPlatformFiltered
                  ? `有 ${unreadThreads} 个会话含未读消息`
                  : `有 ${unreadThreads} 个会话含未读消息，点击可筛选`
                : st.fetchedCount > 0
                ? isPlatformFiltered
                  ? '同步正常 · 再点卡片可恢复全部'
                  : '同步正常 · 点击卡片可筛选该平台动态'
                : '会话已就绪，可手动同步'
              return (
                <Card
                  key={st.platform}
                  className={`group relative p-3.5 space-y-2 transition-all duration-200 select-none ${
                    isPlatformFiltered
                      ? 'border-primary/60 dark:border-primary/70 ring-2 ring-primary/15 dark:ring-primary/25 bg-primary/[0.035] dark:bg-primary/[0.10] shadow-md'
                      : isDimmed
                      ? 'border-dashed border-slate-300/85 dark:border-white/15 bg-slate-50/75 dark:bg-white/[0.02] shadow-none hover:border-solid hover:border-slate-300 dark:hover:border-white/25 hover:bg-white dark:hover:bg-[#171d29]'
                      : 'hover:border-primary/40 dark:hover:border-primary/50 hover:shadow-md'
                  }`}
                >
                  {/* 顶部内嵌圆角指示线：全选时全体轻亮表示均在列，单选时仅选中卡加粗高亮、其余熄灭（内缩避开圆角无毛刺） */}
                  <span
                    aria-hidden="true"
                    className={`pointer-events-none absolute top-0 inset-x-4 rounded-b-full transition-all duration-200 ${
                      isPlatformFiltered
                        ? 'h-[3px] bg-primary opacity-100'
                        : isAllMode
                        ? 'h-[2px] bg-primary/45 dark:bg-primary/55 group-hover:bg-primary/85'
                        : 'h-[2px] bg-primary opacity-0 group-hover:opacity-50'
                    }`}
                  />
                  <div className="flex items-center justify-between gap-2">
                    <button
                      type="button"
                      aria-pressed={isPlatformFiltered}
                      aria-label={isPlatformFiltered ? `取消筛选 ${st.platformLabel} 动态` : `仅查看 ${st.platformLabel} 动态`}
                      onClick={() => selectCommPlatformFilter(isPlatformFiltered ? 'ALL' : st.platform)}
                      className="flex items-center gap-1.5 min-w-0 text-left cursor-pointer before:absolute before:inset-0 before:rounded-2xl focus-visible:outline-none focus-visible:before:ring-2 focus-visible:before:ring-primary"
                    >
                      <span
                        className={`relative inline-flex shrink-0 transition-all duration-200 ${
                          isDimmed ? 'grayscale-[45%] opacity-60 group-hover:grayscale-0 group-hover:opacity-100' : ''
                        }`}
                        title={`${st.platformLabel} · ${statusText}`}
                      >
                        <PlatformBrandLogo
                          platform={st.platform}
                          description={st.platformLabel}
                          className="h-6 w-6 rounded-[6px]"
                        />
                        <span
                          className={`absolute -bottom-0.5 -right-0.5 h-2 w-2 rounded-full ring-[1.5px] ring-white dark:ring-[#171d29] ${
                            st.loggedIn
                              ? 'bg-emerald-500'
                              : st.savedSession
                              ? 'bg-sky-500'
                              : 'bg-slate-300 dark:bg-slate-600'
                          }`}
                        />
                      </span>
                      <span
                        className={`text-xs font-semibold whitespace-nowrap truncate transition-colors ${
                          isDimmed ? 'text-foreground/60 group-hover:text-foreground' : 'text-foreground'
                        }`}
                      >
                        {st.platformLabel}
                      </span>
                      {unreadThreads > 0 && (
                        <span
                          title={`该平台当前有 ${unreadThreads} 个未读会话`}
                          className="rounded-full bg-rose-500/15 px-1.5 py-0.5 text-[10px] leading-none font-semibold text-rose-600 dark:text-rose-400 tabular-nums whitespace-nowrap shrink-0"
                        >
                          未读 {unreadThreads}
                        </span>
                      )}
                    </button>
                    <button
                      type="button"
                      disabled={syncingComm || Boolean(syncBlockReason)}
                      onClick={() => void handleSyncPlatformComm([st.platform])}
                      title={syncBlockReason ?? `仅同步 ${st.platformLabel} 只读进展`}
                      className="relative z-10 inline-flex items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-2 py-0.5 text-[11px] font-medium text-foreground/85 hover:border-primary/40 hover:text-primary disabled:opacity-50 disabled:cursor-not-allowed transition-colors whitespace-nowrap shrink-0"
                    >
                      {isThisSyncing ? (
                        <Loader2 className="h-3 w-3 animate-spin" />
                      ) : (
                        <RefreshCw className="h-3 w-3" />
                      )}
                      <span>{cooling ? `${st.cooldownRemainingSeconds}s` : '同步'}</span>
                    </button>
                  </div>

                  <div
                    className={`flex items-center gap-1 text-[11px] min-w-0 transition-opacity duration-200 ${
                      isDimmed ? 'opacity-65 group-hover:opacity-100' : ''
                    }`}
                  >
                    {hasWarn && (
                      <AlertTriangle
                        className="h-3 w-3 shrink-0 text-amber-600 dark:text-amber-400"
                        aria-hidden="true"
                      />
                    )}
                    <span
                      className={`truncate ${hasWarn ? 'text-amber-700 dark:text-amber-300' : 'text-muted-foreground'}`}
                      title={subtitleText}
                    >
                      {subtitleText}
                    </span>
                  </div>

                  <div
                    className={`flex items-center justify-between gap-2 pt-1.5 border-t text-[10.5px] text-muted-foreground/85 tabular-nums transition-opacity duration-200 ${
                      isDimmed
                        ? 'border-slate-200/70 dark:border-white/[0.05] opacity-60 group-hover:opacity-100'
                        : 'border-slate-100 dark:border-white/[0.06]'
                    }`}
                  >
                    <span
                      className="whitespace-nowrap"
                      title={`最近一轮同步拉取 ${st.fetchedCount} 条动态；本地库当前累计待认领 ${st.pendingInboxCount} 条`}
                    >
                      本轮读 {st.fetchedCount} 条 ·{' '}
                      <span className={st.pendingInboxCount > 0 ? 'font-semibold text-foreground' : ''}>
                        待认领 {st.pendingInboxCount}
                      </span>
                    </span>
                    <span className="whitespace-nowrap">{st.lastSyncedAt ? st.lastSyncedAt.slice(5) : '尚未同步'}</span>
                  </div>
                </Card>
              )
            })}
          </div>

          {/* 2. 状态分类控制条（最左侧固定平台范围锚点，切换全选/单选时按钮位置不跳动） */}
          <div className="flex flex-wrap items-center justify-between gap-2.5 px-0.5">
            <div className="flex flex-wrap items-center gap-1.5">
              {commPlatformFilter === 'ALL' ? (
                <span
                  title="当前展示全部平台动态；点击上方任意平台卡可单独筛选"
                  className="inline-flex items-center gap-1.5 rounded-full border border-primary/30 bg-primary/[0.07] px-2.5 py-1 text-xs font-medium text-primary select-none"
                >
                  <Layers className="h-3.5 w-3.5 shrink-0 opacity-85" aria-hidden="true" />
                  <span>全部平台</span>
                </span>
              ) : (() => {
                const activeDesc = getPlatformDescriptor(commPlatformFilter)
                return (
                  <button
                    type="button"
                    onClick={() => selectCommPlatformFilter('ALL')}
                    title="点击恢复显示全部平台动态"
                    className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs font-medium transition-colors cursor-pointer hover:opacity-85 ${activeDesc.badgeClassName}`}
                  >
                    <PlatformBrandLogo
                      platform={commPlatformFilter}
                      description={activeDesc.displayName}
                      className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                    />
                    <span>{activeDesc.displayName}</span>
                    <X className="h-3 w-3 opacity-75" />
                  </button>
                )
              })()}
              <span className="mx-0.5 h-3.5 w-px bg-border/80 hidden sm:inline-block" />
              {COMM_CLAIM_FILTERS.map((f) => {
                const active = commClaimFilter === f.key
                const count = commFeed?.statusCounts?.[f.key]
                return (
                  <button
                    key={f.key}
                    type="button"
                    onClick={() => selectCommClaimFilter(f.key)}
                    className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs font-medium transition-colors cursor-pointer ${
                      active
                        ? 'border-primary/45 bg-primary/12 text-primary font-semibold'
                        : 'border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#171d29] text-muted-foreground hover:text-foreground'
                    }`}
                  >
                    <span>{f.label}</span>
                    {count !== undefined && (
                      <span className={`text-[10.5px] tabular-nums ${active ? 'text-primary/85' : 'text-muted-foreground/75'}`}>
                        {count}
                      </span>
                    )}
                  </button>
                )
              })}
              <span className="mx-0.5 h-3.5 w-px bg-border/80 hidden sm:inline-block" />
              <button
                type="button"
                onClick={() => {
                  setSelectedPendingIds([])
                  setCommFollowupFilter((cur) => (cur === 'AWAITING_YOU' ? 'ALL' : 'AWAITING_YOU'))
                }}
                className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs font-medium transition-colors cursor-pointer ${
                  commFollowupFilter === 'AWAITING_YOU'
                    ? 'border-rose-500/45 bg-rose-500/12 text-rose-700 dark:text-rose-300 font-semibold'
                    : 'border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#171d29] text-muted-foreground hover:text-foreground'
                }`}
              >
                <span>待我回复</span>
                <span className="text-[10.5px] tabular-nums opacity-80">{commFollowupCounts.awaiting}</span>
              </button>
              <button
                type="button"
                onClick={() => {
                  setSelectedPendingIds([])
                  setCommFollowupFilter((cur) => (cur === 'FOLLOWUP_DUE' ? 'ALL' : 'FOLLOWUP_DUE'))
                }}
                className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs font-medium transition-colors cursor-pointer ${
                  commFollowupFilter === 'FOLLOWUP_DUE'
                    ? 'border-amber-500/45 bg-amber-500/12 text-amber-700 dark:text-amber-300 font-semibold'
                    : 'border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#171d29] text-muted-foreground hover:text-foreground'
                }`}
              >
                <span>对方沉默</span>
                <span className="text-[10.5px] tabular-nums opacity-80">{commFollowupCounts.silent}</span>
              </button>
            </div>

            <div className="flex items-center gap-1.5 flex-1 sm:flex-initial justify-end min-w-[220px]">
              <div className="relative flex-1 sm:w-64 sm:flex-initial">
                <Search className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-muted-foreground" />
                <Input
                  type="text"
                  value={commKeyword}
                  onChange={(e) => setCommKeyword(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Escape' && commKeyword) {
                      e.stopPropagation()
                      setCommKeyword('')
                    }
                  }}
                  aria-label="在当前平台动态中搜索"
                  placeholder="搜公司 / 岗位 / HR / 消息预览…"
                  className={`h-8 pl-8 text-xs rounded-full bg-white dark:bg-[#171d29] border-slate-200/90 dark:border-white/12 ${
                    commKeyword ? 'pr-7' : 'pr-3'
                  }`}
                />
                {commKeyword && (
                  <button
                    type="button"
                    onClick={() => setCommKeyword('')}
                    aria-label="清空搜索词"
                    className="absolute right-2 top-1/2 -translate-y-1/2 rounded-full p-0.5 text-muted-foreground hover:text-foreground hover:bg-slate-100 dark:hover:bg-white/10 transition-colors cursor-pointer"
                  >
                    <X className="h-3.5 w-3.5" />
                  </button>
                )}
              </div>
              {hasCommSearch && commFeed && (
                <span className="text-[11px] text-muted-foreground tabular-nums whitespace-nowrap shrink-0">
                  命中 {filteredCommItems.length} / {commFollowupItems.length}
                </span>
              )}
              <span
                title="纯只读同步：仅读取列表与投递反馈，绝不代发消息、不点进会话（不消手机未读红点）；单平台 3 分钟冷却，聊天摘要仅存本机。"
                className="inline-flex items-center justify-center rounded-lg p-1.5 text-muted-foreground/70 hover:text-primary cursor-help transition-colors shrink-0"
                aria-label="只读同步安全说明"
              >
                <ShieldCheck className="h-3.5 w-3.5" />
              </span>
              <button
                type="button"
                onClick={() => void loadCommFeed()}
                aria-label="刷新平台动态"
                className="rounded-lg p-1.5 text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground shrink-0"
              >
                <RefreshCw className={`h-3.5 w-3.5 ${commLoading ? 'animate-spin' : ''}`} />
              </button>
            </div>
          </div>

          {/* 4. 动态卡片列表 */}
          {commLoading && !commFeed ? (
            <Card className="py-14 text-center text-xs text-muted-foreground flex items-center justify-center gap-2">
              <Loader2 className="h-4 w-4 animate-spin" />
              正在加载平台动态...
            </Card>
          ) : !commFeed || (commFeed.items.length === 0 && !hasCommSearch) ? (() => {
            const singlePlatform = commPlatformFilter !== 'ALL' ? commPlatformFilter : null
            const singleDesc = singlePlatform ? getPlatformDescriptor(singlePlatform) : null
            const syncBlockReason = singlePlatform
              ? commSyncBlockReason(effectiveCommStates.find((state) => state.platform === singlePlatform))
              : null
            const isSyncingCurrent = syncingComm && (singlePlatform ? syncingTarget === singlePlatform : syncingTarget === 'ALL')
            return (
              <Card className="py-14 px-6 text-center space-y-2.5">
                <div className="text-sm font-semibold text-foreground">
                  {commClaimFilter === 'PENDING'
                    ? (singleDesc ? `暂无${singleDesc.displayName}待认领动态` : '暂无待认领动态')
                    : commClaimFilter === 'LINKED'
                    ? (singleDesc ? `暂无${singleDesc.displayName}已关联跟进的动态` : '暂无已关联跟进的平台动态')
                    : commClaimFilter === 'DISMISSED'
                    ? (singleDesc ? `暂无${singleDesc.displayName}已忽略记录` : '暂无已忽略记录')
                    : (singleDesc ? `暂无${singleDesc.displayName}已同步动态` : '暂无已同步的平台动态')}
                </div>
                <div id="comm-empty-state-hint" className="text-xs text-muted-foreground max-w-md mx-auto">
                  {commClaimFilter === 'PENDING'
                    ? singleDesc
                      ? syncBlockReason ?? `点击下方按钮，读取「${singleDesc.displayName}」的最新沟通回复、投递反馈与面试邀请。有回复的本地岗位会自动推进到「跟进与情报」。`
                      : '点击右上角「同步全部进展」即可只读拉取已登录平台的最新 HR 回复、投递反馈与面试邀请；有回复的本地岗位会自动推进到「跟进与情报」。'
                    : singleDesc
                    ? `你可以切换其他分类或取消「${singleDesc.displayName}」筛选，或单独同步该平台刷新最新状态。`
                    : '你可以切换其他分类或平台筛选，或点击右上角「同步全部进展」刷新最新状态。'}
                </div>
                {commClaimFilter === 'PENDING' && (
                  <div className="pt-1">
                    <Button
                      type="button"
                      size="sm"
                      disabled={syncingComm || Boolean(syncBlockReason)}
                      aria-describedby="comm-empty-state-hint"
                      onClick={() => void handleSyncPlatformComm(singlePlatform ? [singlePlatform] : undefined)}
                      className="h-8 px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                    >
                      {isSyncingCurrent ? (
                        <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" aria-hidden="true" />
                      ) : (
                        <MessageSquare className="mr-1.5 h-3.5 w-3.5" aria-hidden="true" />
                      )}
                      {isSyncingCurrent
                        ? (singleDesc ? `正在同步${singleDesc.displayName}...` : '同步全部进展中...')
                        : (singleDesc ? `立即同步${singleDesc.displayName}进展` : '立即只读同步全部')}
                    </Button>
                  </div>
                )}
              </Card>
            )
          })() : filteredCommItems.length === 0 ? (() => {
            const activeClaimLabel =
              COMM_CLAIM_FILTERS.find((f) => f.key === commClaimFilter)?.label ?? '当前分类'
            const scopeParts = [
              commPlatformFilter !== 'ALL' ? getPlatformDescriptor(commPlatformFilter).displayName : null,
              commClaimFilter !== 'ALL' ? activeClaimLabel : null,
              commFollowupFilter === 'AWAITING_YOU'
                ? '待我回复'
                : commFollowupFilter === 'FOLLOWUP_DUE'
                ? '对方沉默'
                : null,
            ].filter(Boolean)
            return (
              <Card className="py-12 px-6 text-center space-y-2.5">
                <div className="text-sm font-semibold text-foreground">
                  {hasCommSearch
                    ? `未找到包含「${deferredCommKeyword.trim()}」的动态`
                    : '当前筛选条件下暂无平台动态'}
                </div>
                <div className="text-xs text-muted-foreground max-w-md mx-auto">
                  {hasCommSearch
                    ? hasCommScopeFilters
                      ? `当前仅在「${scopeParts.join(' · ')}」中筛选，可清空关键词或切到全部动态继续查找。`
                      : '已在全部已同步动态中检索公司、岗位、HR 与消息预览，可换个关键词试试。'
                    : '可取消「待我回复 / 对方沉默」筛选，或切换其他平台/分类查看。'}
                </div>
                <div className="flex flex-wrap items-center justify-center gap-2 pt-1">
                  {hasCommSearch && (
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={() => setCommKeyword('')}
                      className="h-8 px-3 text-xs"
                    >
                      清空关键词
                    </Button>
                  )}
                  {hasCommScopeFilters && (
                    <Button
                      type="button"
                      size="sm"
                      onClick={resetCommFiltersKeepSearch}
                      className="h-8 px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                    >
                      {hasCommSearch ? '在全部动态中搜索' : '查看全部动态'}
                    </Button>
                  )}
                </div>
              </Card>
            )
          })() : (() => {
            const isPendingTab = isPendingCommTab
            const allItems = filteredCommItems
            const actionableItems = commActionableItems
            const noiseItems = commNoiseItems
            const visibleItems = commVisibleItems
            const visibleIds = visibleItems.map((i) => i.id)
            const allVisibleSelected =
              visibleIds.length > 0 && visibleIds.every((id) => selectedPendingIds.includes(id))

            const toggleSelectOne = (id: number) => {
              setSelectedPendingIds((prev) =>
                prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]
              )
            }
            const toggleSelectAllVisible = () => {
              if (allVisibleSelected) {
                setSelectedPendingIds((prev) => prev.filter((id) => !visibleIds.includes(id)))
              } else {
                setSelectedPendingIds((prev) => Array.from(new Set([...prev, ...visibleIds])))
              }
            }

            const renderCommRow = (snap: PlatformCommSnapshot) => {
              const busy = commActionBusyId === snap.id || batchDismissBusy
              const isLinked = snap.claimStatus === 'AUTO_LINKED' || snap.claimStatus === 'CLAIMED'
              const isDismissed = snap.claimStatus === 'DISMISSED'
              const isPendingRow = snap.claimStatus === 'PENDING' && !isLinked
              const isChecked = selectedPendingIds.includes(snap.id)
              const descriptor = getPlatformDescriptor(snap.platform)
              const isHighPriority = !snap.suspectedNoise && !isDismissed && (snap.unreadCount > 0 || snap.commStatus === 'INTERVIEW_INVITED')
              const trackColor = snap.matchesTrackKeyword && snap.matchedTrackName ? getTrackColorStyle(snap.matchedTrackColor) : null
              const freshness = resolveActivityFreshness(snap.lastActivityAt, snap.lastActivityLabel)
              const timeTooltip = [
                snap.lastActivityAt ? `最后活跃：${snap.lastActivityAt}` : snap.lastActivityLabel ? `最后活跃：${snap.lastActivityLabel}` : null,
                snap.lastSyncedAt ? `同步于：${snap.lastSyncedAt}` : null,
              ]
                .filter(Boolean)
                .join(' · ')
              return (
                <div
                  key={snap.id}
                  role="button"
                  tabIndex={0}
                  onClick={() => void openCommSnapshotDrawer(snap)}
                  onKeyDown={(e) => {
                    if (e.target === e.currentTarget && (e.key === 'Enter' || e.key === ' ')) {
                      e.preventDefault()
                      void openCommSnapshotDrawer(snap)
                    }
                  }}
                  style={{
                    borderLeftColor: snap.suspectedNoise || isDismissed ? 'transparent' : descriptor.accentHex,
                  }}
                  className={`group flex flex-col sm:flex-row sm:items-center justify-between gap-3 sm:gap-5 border-l-[3px] pl-3.5 pr-4 sm:pl-4 sm:pr-5 py-3.5 text-xs cursor-pointer transition-colors ${
                    commDrawerSnapId === snap.id
                      ? 'bg-primary/[0.06] dark:bg-primary/[0.12]'
                      : isHighPriority
                      ? 'bg-violet-500/[0.03] dark:bg-violet-500/[0.07] hover:bg-violet-500/[0.06] dark:hover:bg-violet-500/[0.11]'
                      : snap.suspectedNoise
                      ? 'bg-slate-50/45 dark:bg-white/[0.01] hover:bg-slate-50/90 dark:hover:bg-white/[0.025]'
                      : 'hover:bg-slate-50/80 dark:hover:bg-white/[0.025]'
                  }`}
                >
                  <div className="flex items-start gap-2.5 min-w-0 flex-1 max-w-full">
                    {isPendingTab && isPendingRow && (
                      <button
                        type="button"
                        role="checkbox"
                        aria-checked={isChecked}
                        aria-label={`选择 ${snap.companyName || snap.jobName || '该动态'}`}
                        onClick={(e) => {
                          e.stopPropagation()
                          toggleSelectOne(snap.id)
                        }}
                        className={`mt-1.5 inline-flex h-4 w-4 shrink-0 items-center justify-center rounded border transition-colors cursor-pointer ${
                          isChecked
                            ? 'border-primary bg-primary text-primary-foreground'
                            : 'border-slate-300 dark:border-white/25 bg-white dark:bg-transparent hover:border-primary/60'
                        }`}
                      >
                        {isChecked && <Check className="h-3 w-3 stroke-[3]" />}
                      </button>
                    )}

                    {/* 独立圆角平台标识锚点（直接占满 28px，不套白边挤压字号） */}
                    <PlatformBrandLogo
                      platform={snap.platform}
                      description={snap.platformLabel}
                      className={`mt-0.5 h-7 w-7 rounded-lg shadow-2xs shrink-0 ${
                        snap.suspectedNoise || isDismissed ? 'opacity-65' : ''
                      }`}
                    />

                    <div className={`min-w-0 flex-1 max-w-full space-y-1.5 ${snap.suspectedNoise ? 'opacity-80' : ''}`}>
                      <div className="flex flex-wrap items-center gap-x-2 gap-y-1 min-w-0">
                        <span className="text-[13.5px] font-semibold text-foreground group-hover:text-primary transition-colors truncate max-w-full">
                          {snap.jobName || snap.companyName || '平台沟通岗位'}
                        </span>
                        {snap.jobName && snap.companyName && (
                          <span className="text-[12px] text-foreground/75 truncate max-w-full">· {snap.companyName}</span>
                        )}
                        {snap.salaryText && (
                          <span className="text-[12px] font-medium text-amber-700 dark:text-amber-300 tabular-nums privacy-mask-strong">
                            · {snap.salaryText}
                          </span>
                        )}
                        <span className={`rounded-full border px-2 py-0.5 text-[10.5px] ${commStatusChipCls(snap.commStatus)}`}>
                          {snap.commStatusLabel}
                        </span>
                        {snap.unreadCount > 0 && (
                          <span className="rounded-full bg-rose-500/15 px-2 py-0.5 text-[10.5px] font-semibold text-rose-600 dark:text-rose-400 tabular-nums">
                            未读 {snap.unreadCount}
                          </span>
                        )}
                        {snap.cardType && snap.cardType !== 'NONE' && snap.cardTypeLabel && (
                          <span className="rounded-full border border-amber-500/35 bg-amber-500/12 px-2 py-0.5 text-[10px] font-semibold text-amber-700 dark:text-amber-300">
                            {snap.cardTypeLabel}
                          </span>
                        )}
                        {snap.followupState === 'NEEDS_HUMAN' && (
                          <span className="rounded-full border border-rose-500/35 bg-rose-500/12 px-2 py-0.5 text-[10px] font-semibold text-rose-700 dark:text-rose-300">
                            需本人处理
                          </span>
                        )}
                        {snap.followupState === 'AWAITING_YOU' && (
                          <span className="rounded-full border border-sky-500/35 bg-sky-500/12 px-2 py-0.5 text-[10px] font-semibold text-sky-700 dark:text-sky-300">
                            待我回复
                          </span>
                        )}
                        {snap.followupState === 'FOLLOWUP_DUE' && (
                          <span className="rounded-full border border-amber-500/30 bg-amber-500/10 px-2 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300">
                            对方沉默待跟进
                          </span>
                        )}
                        {snap.followupState === 'DONE' && (
                          <span className="rounded-full border border-slate-300/80 dark:border-white/15 bg-muted px-2 py-0.5 text-[10px] text-muted-foreground">
                            已收尾
                          </span>
                        )}
                        {snap.matchesTrackKeyword && snap.matchedTrackName && trackColor ? (
                          <span className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.2 text-[10px] font-medium ${trackColor.badge}`}>
                            <span className={`h-1.5 w-1.5 rounded-full shrink-0 ${trackColor.dot}`} />
                            <span>匹配 · {snap.matchedTrackName}</span>
                          </span>
                        ) : (
                          !snap.suspectedNoise && !isDismissed && !isLinked && isPendingTab && (
                            <span className="rounded-full border border-dashed border-slate-300/80 dark:border-white/15 px-2 py-0.2 text-[10px] text-muted-foreground/70">
                              未匹配方向
                            </span>
                          )
                        )}
                        {snap.suspectedNoise && (
                          <span className="rounded-full border border-slate-300/80 dark:border-white/15 bg-slate-100/90 dark:bg-white/[0.06] px-2 py-0.2 text-[10px] text-muted-foreground">
                            {snap.noiseReason || '疑似群发'}
                          </span>
                        )}
                        {snap.jobAvailabilityStatus === 'CLOSED_CONFIRMED' && (
                          <span
                            title={snap.jobAvailabilityNote || '原平台已确认该岗位停招或下线'}
                            className="rounded-full border border-slate-300/80 dark:border-white/15 bg-slate-200/75 dark:bg-white/[0.08] px-2 py-0.2 text-[10px] font-medium text-slate-600 dark:text-slate-300"
                          >
                            {snap.jobAvailabilityLabel || '原岗已停招'}
                          </span>
                        )}
                        {snap.jobAvailabilityStatus === 'MANUAL_CLOSED' && (
                          <span
                            title={snap.jobAvailabilityNote || '已手动标记为停招'}
                            className="rounded-full border border-slate-300/70 dark:border-white/15 bg-muted px-2 py-0.2 text-[10px] text-muted-foreground"
                          >
                            {snap.jobAvailabilityLabel || '已标停招'}
                          </span>
                        )}
                        {snap.jobAvailabilityStatus === 'LINK_INVALID' && (
                          <span
                            title={snap.jobAvailabilityNote || '原平台链接失效或缺少完整职位编号'}
                            className="rounded-full border border-amber-400/50 bg-amber-500/10 px-2 py-0.2 text-[10px] font-medium text-amber-700 dark:text-amber-300"
                          >
                            原链接待核对
                          </span>
                        )}
                        {isLinked && (
                          <span className="rounded-full bg-emerald-500/12 px-2 py-0.2 text-[10px] font-medium text-emerald-700 dark:text-emerald-300">
                            已在跟进
                          </span>
                        )}
                      </div>

                      {snap.lastMessagePreview && (
                        <p className="text-[12px] text-foreground/85 leading-relaxed line-clamp-2 break-words privacy-mask-strong">
                          「{snap.lastMessagePreview}」
                        </p>
                      )}

                      <div className="flex flex-wrap items-center gap-x-2.5 gap-y-0.5 text-[11px] text-muted-foreground">
                        {snap.hrName && (
                          <span className="privacy-mask">
                            {snap.hrName}{snap.hrTitle ? ` · ${snap.hrTitle}` : ''}
                          </span>
                        )}
                        {freshness && (
                          <span className={`tabular-nums ${freshness.cls}`} title={timeTooltip || undefined}>
                            {freshness.text}
                          </span>
                        )}
                        {snap.hasLocalJd ? (
                          <span className="text-[10.5px] font-medium text-primary/85">含本地 JD</span>
                        ) : snap.matchedLocalJob ? (
                          <span
                            title="已关联本地岗位记录，但该岗位暂未抓取到完整 JD 正文"
                            className="text-[10.5px] text-slate-600/85 dark:text-slate-300/80"
                          >
                            已关联本地 · 待补 JD
                          </span>
                        ) : (
                          <span
                            title="暂未与本地岗位库中的某条 JD 自动关联（可能来自手机端沟通、历史投递，或存在多个同名候选）"
                            className="text-[10.5px] text-muted-foreground/65"
                          >
                            未匹配本地 JD
                          </span>
                        )}
                        {snap.lastSyncedAt && (
                          <span className="hidden lg:inline text-[10.5px] tabular-nums text-muted-foreground/45 opacity-0 group-hover:opacity-100 transition-opacity">
                            同步于 {snap.lastSyncedAt}
                          </span>
                        )}
                        <span className="text-primary/80 opacity-0 group-hover:opacity-100 transition-opacity inline-flex items-center gap-0.5">
                          <FileText className="h-3 w-3" />
                          点击查看详情与 JD
                        </span>
                      </div>
                    </div>
                  </div>

                  <div
                    className="flex flex-wrap sm:flex-nowrap items-center sm:justify-end gap-2 shrink-0 max-w-full"
                    onClick={(e) => e.stopPropagation()}
                  >
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={() => setReplyAdvisorSnapshot(snap)}
                      className="h-8 rounded-lg px-2.5 text-xs whitespace-nowrap border-border/85 text-foreground/85 hover:border-primary/45 hover:text-primary"
                    >
                      <MessageSquare className="mr-1 h-3.5 w-3.5" />
                      回复参谋
                    </Button>
                    {isLinked ? (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        onClick={() => handleOpenLinkedSnapshot(snap)}
                        className="h-8 rounded-lg px-3 text-xs whitespace-nowrap border-primary/40 text-primary hover:bg-primary/10"
                      >
                        <span>查看跟进</span>
                        <ArrowRight className="ml-1 h-3.5 w-3.5" />
                      </Button>
                    ) : (
                      <Button
                        type="button"
                        size="sm"
                        disabled={busy}
                        onClick={() => void handleClaimCommSnapshot(snap)}
                        className="h-8 rounded-lg px-3 text-xs whitespace-nowrap bg-primary hover:bg-primary/90 text-primary-foreground"
                      >
                        {busy ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <Plus className="mr-1 h-3.5 w-3.5" />}
                        纳入跟进
                      </Button>
                    )}

                    {isDismissed ? (
                      <button
                        type="button"
                        disabled={busy}
                        onClick={() => void handleRestoreCommSnapshot(snap)}
                        className="inline-flex items-center justify-center gap-1 h-8 rounded-lg border border-transparent px-2.5 text-xs whitespace-nowrap text-muted-foreground hover:border-primary/25 hover:text-primary hover:bg-primary/[0.07] transition-colors"
                      >
                        <RotateCcw className="h-3.5 w-3.5 shrink-0" />
                        <span>移回待认领</span>
                      </button>
                    ) : !isLinked ? (
                      <button
                        type="button"
                        disabled={busy}
                        onClick={() => void handleDismissCommSnapshot(snap)}
                        className="inline-flex items-center justify-center h-8 rounded-lg border border-transparent px-2.5 text-xs whitespace-nowrap text-muted-foreground hover:border-rose-500/20 hover:text-rose-600 hover:bg-rose-500/[0.07] transition-colors"
                      >
                        忽略
                      </button>
                    ) : null}
                  </div>
                </div>
              )
            }

            return (
              <Card className="overflow-hidden">
                {/* 待认领批量清理与 0-Key 降噪条 */}
                {isPendingTab && allItems.length > 0 && (
                  <div className="flex flex-wrap items-center justify-between gap-2 px-4 sm:px-5 py-2.5 border-b border-slate-100 dark:border-white/[0.07] bg-slate-50/70 dark:bg-white/[0.02] text-xs">
                    <div className="flex flex-wrap items-center gap-2.5">
                      <button
                        type="button"
                        onClick={toggleSelectAllVisible}
                        className="inline-flex items-center gap-1.5 text-muted-foreground hover:text-foreground cursor-pointer"
                      >
                        <span
                          className={`inline-flex h-4 w-4 items-center justify-center rounded border ${
                            allVisibleSelected
                              ? 'border-primary bg-primary text-primary-foreground'
                              : 'border-slate-300 dark:border-white/25 bg-white dark:bg-transparent'
                          }`}
                        >
                          {allVisibleSelected && <Check className="h-3 w-3 stroke-[3]" />}
                        </span>
                        <span>全选当前 ({visibleItems.length})</span>
                      </button>

                      {selectedPendingIds.length > 0 && (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          disabled={batchDismissBusy}
                          onClick={() => void handleBatchDismiss('IDS', selectedPendingIds)}
                          className="h-7 rounded-lg px-2.5 text-[11.5px] border-rose-500/35 text-rose-700 dark:text-rose-300 hover:bg-rose-500/10"
                        >
                          {batchDismissBusy && <Loader2 className="mr-1 h-3 w-3 animate-spin" />}
                          批量忽略已选 ({selectedPendingIds.length})
                        </Button>
                      )}
                    </div>

                    <div className="flex flex-wrap items-center gap-2">
                      {noiseItems.length > 0 && (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          disabled={batchDismissBusy}
                          onClick={() => void (commFollowupFilter === 'ALL' && !hasCommSearch
                            ? handleBatchDismiss('SUSPECTED_NOISE')
                            : handleBatchDismiss('IDS', noiseItems.map((item) => item.id)))}
                          className="h-7 rounded-lg px-2.5 text-[11.5px] border-slate-300/80 dark:border-white/15 text-muted-foreground hover:border-rose-500/35 hover:text-rose-600 dark:hover:text-rose-300"
                        >
                          {batchDismissBusy ? (
                            <Loader2 className="mr-1 h-3 w-3 animate-spin" />
                          ) : (
                            <Ban className="mr-1 h-3 w-3" />
                          )}
                          一键忽略疑似群发 ({noiseItems.length})
                        </Button>
                      )}
                    </div>
                  </div>
                )}

                <div className="divide-y divide-slate-100 dark:divide-white/[0.07]">
                  {(collapseNoiseByDefault ? actionableItems : allItems).map(renderCommRow)}
                </div>

                {/* 折叠的疑似群发 / 久远模板问候分组（仅当上方存在正常待认领动态时默认收起） */}
                {collapseNoiseByDefault && (
                  <div className="border-t border-slate-100 dark:border-white/[0.07]">
                    <div className="flex flex-wrap items-center justify-between gap-2 px-4 sm:px-5 py-2.5 bg-slate-50/55 dark:bg-white/[0.015] text-xs">
                      <button
                        type="button"
                        onClick={() => setShowSuspectedNoise((v) => !v)}
                        className="inline-flex items-center gap-1.5 font-medium text-muted-foreground hover:text-foreground cursor-pointer"
                      >
                        {showSuspectedNoise ? (
                          <ChevronUp className="h-3.5 w-3.5" />
                        ) : (
                          <ChevronDown className="h-3.5 w-3.5" />
                        )}
                        <span>
                          {showSuspectedNoise
                            ? `收起疑似群发 / 久远模板动态 (${noiseItems.length})`
                            : `已自动折叠 ${noiseItems.length} 条疑似群发 / 久远模板动态（点击展开核对）`}
                        </span>
                      </button>
                      <button
                        type="button"
                        disabled={batchDismissBusy}
                        onClick={() => void (commFollowupFilter === 'ALL' && !hasCommSearch
                            ? handleBatchDismiss('SUSPECTED_NOISE')
                            : handleBatchDismiss('IDS', noiseItems.map((item) => item.id)))}
                        className="text-[11.5px] font-medium text-rose-600 dark:text-rose-400 hover:underline disabled:opacity-50 cursor-pointer"
                      >
                        一键全部忽略
                      </button>
                    </div>
                    {showSuspectedNoise && (
                      <div className="divide-y divide-slate-100 dark:divide-white/[0.07] border-t border-slate-100 dark:border-white/[0.07]">
                        {noiseItems.map(renderCommRow)}
                      </div>
                    )}
                  </div>
                )}
              </Card>
            )
          })()}
        </div>
      )}

      {/* ==================== 视图 3：多 Offer / 意向横向对比台 ==================== */}
      {mainTab === 'compare' && (
        <div className="space-y-4">
          {/* 顶部候选条 + 决策偏好切换 */}
          <Card className="p-4 space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-2.5">
              <div className="flex flex-wrap items-center gap-2">
                <span className="text-xs font-semibold text-foreground">对比篮子（已选 {compareRefs.length} 岗）：</span>
                {compareRefs.map((ref, idx) => {
                  const key = `${offerKey(ref)}:${ref.trackId ?? 'default'}`
                  const info =
                    workspace?.items.find((i) => offerKey(i) === offerKey(ref)) ||
                    comparison?.items.find((i) => offerKey(i) === offerKey(ref))
                  return (
                    <span
                      key={key}
                      className="inline-flex items-center gap-1.5 rounded-full border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/[0.04] px-2.5 py-0.5 text-xs"
                    >
                      <span
                        className="h-2 w-2 rounded-full shrink-0"
                        style={{ backgroundColor: COMPARE_COLORS[idx % COMPARE_COLORS.length] }}
                      />
                      <PlatformBrandLogo
                        platform={ref.platform}
                        description={info?.platformLabel}
                        className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                      />
                      <span className="max-w-[160px] truncate font-medium">
                        {info ? `${info.companyName} · ${info.jobName}` : key}
                      </span>
                      <button
                        type="button"
                        onClick={() => toggleCompareItem(ref)}
                        aria-label="移出对比"
                        className="text-muted-foreground hover:text-rose-600"
                      >
                        <X className="h-3 w-3" />
                      </button>
                    </span>
                  )
                })}
                <button
                  type="button"
                  onClick={() => openPicker('compare')}
                  className="inline-flex items-center gap-1 rounded-full border border-dashed border-primary/50 px-2.5 py-0.5 text-xs font-medium text-primary hover:bg-primary/10"
                >
                  <Plus className="h-3 w-3" /> 添加岗位
                </button>
              </div>

              <div className="flex flex-wrap items-center gap-2">
                <div className="inline-flex rounded-lg border border-slate-200 dark:border-white/12 bg-slate-50 dark:bg-white/[0.03] p-0.5 text-[11.5px]">
                  {([
                    { key: 'BALANCED', label: '综合均衡' },
                    { key: 'CASH_WLB', label: '高薪与 WLB' },
                    { key: 'GROWTH_PLATFORM', label: '成长与平台' },
                  ] as const).map((m) => (
                    <button
                      key={m.key}
                      type="button"
                      onClick={() => setFocusMode(m.key)}
                      className={`rounded-md px-2.5 py-1 font-medium transition-colors ${
                        focusMode === m.key
                          ? 'bg-primary text-primary-foreground'
                          : 'text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      {m.label}
                    </button>
                  ))}
                </div>

                {compareRefs.length >= 2 && (
                  <Button
                    type="button"
                    size="sm"
                    disabled={generatingAiReport || !comparison?.aiConfigured}
                    onClick={() => {
                      if (!comparison?.aiConfigured) return
                      confirmAiAction({
                        title: '确认生成 AI 多 Offer 深度权衡报告？',
                        description: `将对比已勾选的 ${compareRefs.length} 个意向岗位的薪资结构、折算时薪、风险与一手情报，调用大模型生成综合入职权衡分析。`,
                        confirmLabel: '确认生成报告',
                        onConfirm: () => void runCompare(compareRefs, focusMode, true),
                      })
                    }}
                    className="h-8 px-3 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                  >
                    {generatingAiReport ? (
                      <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
                    ) : (
                      <Sparkles className="mr-1 h-3.5 w-3.5" />
                    )}
                    {comparison?.aiConfigured ? 'AI 深度权衡报告' : '0-Key 本地权衡'}
                  </Button>
                )}
              </div>
            </div>

            {/* 未选满 2 个时，展示当前跟进列表的一键速选芯片 */}
            {compareRefs.length < 2 && workspace && workspace.items.some((it) => it.jobId != null) && (
              <div className="flex flex-wrap items-center gap-1.5 pt-2 border-t border-slate-100 dark:border-white/[0.07] text-xs">
                <span className="text-muted-foreground">快速从跟进中勾选（至少 2 个）：</span>
                {workspace.items.filter((it): it is WorkspaceItem & { jobId: number } => it.jobId != null).slice(0, 8).map((it) => {
                  const key = offerKey(it)
                  const selected = compareRefs.some((r) => offerKey(r) === key)
                  return (
                    <button
                      key={key}
                      type="button"
                      onClick={() => toggleCompareItem({ platform: it.platform, jobId: it.jobId, jobKey: it.jobKey, trackId: it.trackId })}
                      className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-0.5 text-[11.5px] transition-colors ${
                        selected
                          ? 'border-primary bg-primary/12 text-primary font-medium'
                          : 'border-slate-200 dark:border-white/12 text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      <PlatformBrandLogo
                        platform={it.platform}
                        description={it.platformLabel}
                        className="h-3 w-3 rounded-[2px] shrink-0"
                      />
                      <span>
                        {selected ? '✓ ' : '+ '}
                        {it.companyName} · {it.jobName}
                      </span>
                    </button>
                  )
                })}
              </div>
            )}
          </Card>

          {comparing ? (
            <Card className="py-14 text-center text-xs text-muted-foreground flex items-center justify-center gap-2">
              <Loader2 className="h-4 w-4 animate-spin" />
              正在生成多 Offer 量化对比矩阵...
            </Card>
          ) : !comparison || comparison.items.length === 0 ? (
            <Card className="py-14 text-center space-y-3">
              <div className="text-sm font-semibold text-foreground">请勾选 2 个及以上意向或 Offer 岗位开始横向对比</div>
              <div className="text-xs text-muted-foreground">
                支持跨平台同屏对比现金总包、折算有效时薪、10 维雷达图与风险盲区
              </div>
              <Button
                type="button"
                size="sm"
                onClick={() => openPicker('compare')}
                className="h-8 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
              >
                <Plus className="mr-1 h-3.5 w-3.5" />
                挑选对比岗位
              </Button>
            </Card>
          ) : (
            <>
              {/* 1. 决策权衡总览卡（0-Key + 可选 AI） */}
              <Card className="p-4 sm:p-5 space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2 text-sm font-bold text-foreground">
                    <Trophy className="h-4 w-4 text-primary" />
                    <span>量化权衡结论 · {comparison.decisionSummary.focusModeLabel}</span>
                  </div>
                  {comparison.decisionSummary.recommendedLabel && (
                    <span className="rounded-full bg-primary/12 px-3 py-0.5 text-xs font-semibold text-primary">
                      当前倾向优先：{comparison.decisionSummary.recommendedLabel}
                    </span>
                  )}
                </div>

                <div className="grid grid-cols-2 lg:grid-cols-4 gap-2.5 text-xs">
                  <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] p-3">
                    <div className="text-[11px] text-muted-foreground">现金总包最高</div>
                    <div className={`font-semibold text-foreground mt-0.5 truncate ${privacyMode ? 'privacy-mask-strong' : ''}`}>
                      {comparison.decisionSummary.cashWinnerLabel || '-'}
                    </div>
                  </div>
                  <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] p-3">
                    <div className="text-[11px] text-muted-foreground">折算有效时薪最高</div>
                    <div className={`font-semibold text-primary mt-0.5 truncate ${privacyMode ? 'privacy-mask-strong' : ''}`}>
                      {comparison.decisionSummary.hourlyWinnerLabel || '-'}
                    </div>
                  </div>
                  <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] p-3">
                    <div className="text-[11px] text-muted-foreground">10 维匹配总分最高</div>
                    <div className="font-semibold text-foreground mt-0.5 truncate">
                      {comparison.decisionSummary.scoreWinnerLabel || '-'}
                    </div>
                  </div>
                  <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] p-3">
                    <div className="text-[11px] text-muted-foreground">风险最稳健</div>
                    <div className="font-semibold text-emerald-700 dark:text-emerald-300 mt-0.5 truncate">
                      {comparison.decisionSummary.lowRiskWinnerLabel || '待评估'}
                    </div>
                  </div>
                </div>

                {comparison.decisionSummary.tradeOffBullets.length > 0 && (
                  <ul className={`space-y-1 text-xs text-foreground/90 leading-5 ${privacyMode ? 'privacy-mask' : ''}`}>
                    {comparison.decisionSummary.tradeOffBullets.map((b, i) => (
                      <li key={i} className="flex items-start gap-2">
                        <span className="mt-1.5 h-1.5 w-1.5 rounded-full bg-primary shrink-0" />
                        <span>{b}</span>
                      </li>
                    ))}
                  </ul>
                )}

                {comparison.decisionSummary.blindSpotWarnings.length > 0 && (
                  <div className="rounded-xl border border-amber-500/30 bg-amber-500/[0.07] px-3.5 py-2.5 space-y-1 text-xs text-amber-900 dark:text-amber-200">
                    <div className="font-semibold flex items-center gap-1.5">
                      <AlertTriangle className="h-3.5 w-3.5" /> 决策前注意盲区
                    </div>
                    {comparison.decisionSummary.blindSpotWarnings.map((w, i) => (
                      <div key={i} className="text-[11.5px]">· {w}</div>
                    ))}
                  </div>
                )}

                {comparison.decisionSummary.aiExecutiveReport && (
                  <div className={`rounded-xl border border-primary/25 bg-primary/[0.04] p-4 space-y-1.5 text-xs ${privacyMode ? 'privacy-mask' : ''}`}>
                    <div className="flex items-center justify-between gap-2 font-semibold text-primary">
                      <span className="inline-flex items-center gap-1.5">
                        <Sparkles className="h-3.5 w-3.5" /> AI 综合入职决策分析
                      </span>
                      {comparison.decisionSummary.modelUsed && (
                        <span className="text-[10.5px] text-muted-foreground font-normal">
                          {comparison.decisionSummary.modelUsed}
                        </span>
                      )}
                    </div>
                    <pre className="whitespace-pre-wrap break-words font-sans text-xs leading-6 text-foreground/90">
                      {comparison.decisionSummary.aiExecutiveReport}
                    </pre>
                  </div>
                )}
              </Card>

              {/* 2. 左 10 维雷达叠加图 + 右年包/有效时薪可视化对比 */}
              <div className="grid grid-cols-1 xl:grid-cols-2 gap-4">
                <Card className="p-4 flex flex-col">
                  <Radar10DimChart
                    title="10 维主客观叠加对比"
                    badge="悬停标签高亮单岗"
                    compareSeries={compareRadarSeries}
                    size={268}
                  />
                </Card>

                <Card className="p-4 sm:p-5 space-y-4">
                  <div className="text-xs font-bold text-foreground">现金总包 vs 折算真实有效时薪</div>

                  <div className="space-y-3">
                    {comparison.items.map((it, idx) => {
                      const color = COMPARE_COLORS[idx % COMPARE_COLORS.length]
                      const cashPct = it.annualCashMidWan != null ? Math.min(100, (it.annualCashMidWan / maxCashInCompare) * 100) : 0
                      const hourlyPct = it.effectiveHourlyWageYuan != null ? Math.min(100, (it.effectiveHourlyWageYuan / maxHourlyInCompare) * 100) : 0
                      return (
                        <div key={it.compositeId} className="space-y-1.5 text-xs">
                          <div className="flex items-center justify-between gap-2">
                            <span className="inline-flex items-center gap-1.5 font-semibold text-foreground truncate">
                              <span className="h-2.5 w-2.5 rounded-full shrink-0" style={{ backgroundColor: color }} />
                              {it.companyName} · {it.jobName}
                            </span>
                            <span className="text-[11px] text-muted-foreground shrink-0">
                              {it.compensationSource === 'FIRST_HAND'
                                ? '一手核实'
                                : it.annualCashMidWan != null
                                ? '挂牌估算'
                                : '薪资未知'}
                            </span>
                          </div>
                          <div className={`grid grid-cols-2 gap-3 ${privacyMode ? 'privacy-mask-strong' : ''}`}>
                            <div className="space-y-1">
                              <div className="flex justify-between text-[11px] text-muted-foreground tabular-nums">
                                <span>预期年包</span>
                                <span className="font-semibold text-foreground">
                                  {it.annualCashMidWan != null ? `${it.annualCashMidWan.toFixed(1)} 万` : '-'}
                                </span>
                              </div>
                              <div className="h-2 rounded-full bg-slate-100 dark:bg-white/10 overflow-hidden">
                                <div className="h-full rounded-full" style={{ width: `${Math.max(4, cashPct)}%`, backgroundColor: color }} />
                              </div>
                            </div>
                            <div className="space-y-1">
                              <div className="flex justify-between text-[11px] text-muted-foreground tabular-nums">
                                <span>有效时薪</span>
                                <span className="font-semibold text-primary">
                                  {it.effectiveHourlyWageYuan != null ? `¥${Math.round(it.effectiveHourlyWageYuan)}/时` : '-'}
                                </span>
                              </div>
                              <div className="h-2 rounded-full bg-slate-100 dark:bg-white/10 overflow-hidden">
                                <div
                                  className="h-full rounded-full opacity-80"
                                  style={{ width: `${Math.max(4, hourlyPct)}%`, backgroundColor: color }}
                                />
                              </div>
                            </div>
                          </div>
                        </div>
                      )
                    })}
                  </div>
                </Card>
              </div>

              {/* 3. 全维度横向对比表 */}
              <Card className="overflow-hidden">
                <div className="overflow-x-auto">
                  <table className="w-full text-xs border-collapse">
                    <thead>
                      <tr className="border-b border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02]">
                        <th className="py-3 px-4 text-left font-semibold text-muted-foreground w-32 shrink-0">对比维度</th>
                        {comparison.items.map((it, idx) => (
                          <th key={it.compositeId} className="py-3 px-4 text-left font-semibold text-foreground min-w-[180px]">
                            <div className="flex items-center gap-1.5">
                              <span
                                className="h-2.5 w-2.5 rounded-full shrink-0"
                                style={{ backgroundColor: COMPARE_COLORS[idx % COMPARE_COLORS.length] }}
                              />
                              <PlatformBrandLogo
                                platform={it.platform}
                                description={it.platformLabel}
                                className="h-4 w-4 rounded-[3px] shrink-0"
                              />
                              <span className="truncate">{it.companyName}</span>
                            </div>
                            <div className="text-[11px] font-normal text-muted-foreground truncate mt-0.5">
                              {it.jobName} · {it.stageLabel}
                            </div>
                          </th>
                        ))}
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-slate-100 dark:divide-white/[0.07]">
                      <tr>
                        <td className="py-2.5 px-4 text-muted-foreground font-medium">综合评分</td>
                        {comparison.items.map((it) => (
                          <td key={it.compositeId} className="py-2.5 px-4 font-bold tabular-nums">
                            {it.totalScore != null ? `${it.totalScore.toFixed(1)} 分 (${it.grade || '-'})` : '未评'}
                            <span className="ml-1.5 text-[11px] font-normal text-muted-foreground">
                              覆盖 {it.coverageRatio != null ? `${Math.round(it.coverageRatio * 100)}%` : '-'}
                            </span>
                          </td>
                        ))}
                      </tr>
                      <tr>
                        <td className="py-2.5 px-4 text-muted-foreground font-medium">现金年包</td>
                        {comparison.items.map((it) => (
                          <td key={it.compositeId} className={`py-2.5 px-4 tabular-nums ${privacyMode ? 'privacy-mask-strong' : ''}`}>
                            <div className="font-semibold text-foreground">
                              {it.annualCashMidWan != null ? `${it.annualCashMidWan.toFixed(1)} 万/年` : '-'}
                            </div>
                            <div className="text-[11px] text-muted-foreground">
                              保守 {it.annualCashLowWan != null ? `${it.annualCashLowWan.toFixed(1)}万` : '-'} · {it.listedSalary || '-'}
                            </div>
                          </td>
                        ))}
                      </tr>
                      <tr>
                        <td className="py-2.5 px-4 text-muted-foreground font-medium">折算有效时薪</td>
                        {comparison.items.map((it) => (
                          <td key={it.compositeId} className={`py-2.5 px-4 tabular-nums ${privacyMode ? 'privacy-mask-strong' : ''}`}>
                            <div className="font-semibold text-primary">
                              {it.effectiveHourlyWageYuan != null ? `¥${Math.round(it.effectiveHourlyWageYuan)} / 时` : '-'}
                            </div>
                            <div className="text-[11px] text-muted-foreground">
                              纯在岗 ¥{it.workOnlyHourlyWageYuan != null ? Math.round(it.workOnlyHourlyWageYuan) : '-'}/时
                            </div>
                          </td>
                        ))}
                      </tr>
                      <tr>
                        <td className="py-2.5 px-4 text-muted-foreground font-medium">市场薪资分位</td>
                        {comparison.items.map((it) => (
                          <td key={it.compositeId} className="py-2.5 px-4 text-foreground/90">
                            <span className="privacy-mask">{it.marketPositionLabel || '-'}</span>
                          </td>
                        ))}
                      </tr>
                      <tr>
                        <td className="py-2.5 px-4 text-muted-foreground font-medium">作息与通勤</td>
                        {comparison.items.map((it) => (
                          <td key={it.compositeId} className="py-2.5 px-4 text-foreground/90 privacy-mask">
                            <div>{it.workScheduleLabel || '-'}</div>
                            <div className="text-[11px] text-muted-foreground">
                              单程通勤：{it.commuteMinutesOneWay ? `${it.commuteMinutesOneWay} 分钟` : '未填'}
                            </div>
                          </td>
                        ))}
                      </tr>
                      <tr>
                        <td className="py-2.5 px-4 text-muted-foreground font-medium">试用期 / 截止</td>
                        {comparison.items.map((it) => (
                          <td key={it.compositeId} className="py-2.5 px-4 text-foreground/90 privacy-mask-strong">
                            <div>{it.probationSummary || '待核实'}</div>
                            {it.offerDeadline && (
                              <div className="text-[11px] text-amber-700 dark:text-amber-300">截止：{it.offerDeadline}</div>
                            )}
                          </td>
                        ))}
                      </tr>
                      <tr>
                        <td className="py-2.5 px-4 text-muted-foreground font-medium">一手核实要点</td>
                        {comparison.items.map((it) => (
                          <td key={it.compositeId} className={`py-2.5 px-4 align-top ${privacyMode ? 'privacy-mask' : ''}`}>
                            {it.verifiedIntelHighlights.length === 0 ? (
                              <span className="text-muted-foreground">暂无一手核实</span>
                            ) : (
                              <ul className="space-y-1 text-[11.5px] leading-4">
                                {it.verifiedIntelHighlights.map((h, i) => (
                                  <li key={i}>· {h}</li>
                                ))}
                              </ul>
                            )}
                          </td>
                        ))}
                      </tr>
                      <tr>
                        <td className="py-2.5 px-4 text-muted-foreground font-medium">风险红旗</td>
                        {comparison.items.map((it) => (
                          <td key={it.compositeId} className="py-2.5 px-4 align-top">
                            {it.redFlags.length === 0 ? (
                              <span className="text-muted-foreground">{it.evalStage ? '暂无已知高危红旗' : '待评估'}</span>
                            ) : (
                              <ul className="space-y-1 text-[11.5px] text-rose-600 dark:text-rose-400 privacy-mask">
                                {it.redFlags.slice(0, 3).map((rf, i) => (
                                  <li key={i}>· {rf.title}</li>
                                ))}
                              </ul>
                            )}
                          </td>
                        ))}
                      </tr>
                    </tbody>
                  </table>
                </div>
              </Card>
            </>
          )}
        </div>
      )}

      {/* ==================== 候选岗位选择弹窗 ==================== */}
      {pickerOpen &&
        typeof document !== 'undefined' &&
        createPortal(
          <div
            className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
            role="dialog"
            aria-modal="true"
            onMouseDown={(e) => {
              if (e.target === e.currentTarget && !addingCandidateKey) closePicker()
            }}
          >
            <div
              className="celadon-corners w-full max-w-xl max-h-[82vh] flex flex-col rounded-2xl border border-[#d7e0ec] dark:border-white/[0.12] bg-white dark:bg-[#171d29] shadow-2xl overflow-hidden animate-in zoom-in-95 duration-150"
              onClick={(e) => e.stopPropagation()}
            >
              <div className="flex items-center justify-between gap-2 border-b border-slate-200/80 dark:border-white/10 px-5 py-3.5 shrink-0">
                <div className="celadon-serif text-sm font-semibold text-foreground">
                  {pickerPurpose === 'compare' ? '选择岗位加入多 Offer 横向对比' : '从本地岗位库添加跟进'}
                </div>
                <button
                  type="button"
                  onClick={closePicker}
                  aria-label="关闭弹窗"
                  className="rounded-md p-1 text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10"
                >
                  <X className="h-4 w-4" />
                </button>
              </div>

              <div className="p-4 border-b border-slate-100 dark:border-white/[0.07] space-y-2.5">
                {pickerPurpose === 'follow' && (
                  <div className="flex items-center justify-between gap-2">
                    <div className="inline-flex items-center rounded-lg border border-slate-200/85 dark:border-white/10 bg-slate-100/75 dark:bg-white/[0.04] p-0.5 text-xs">
                      <button
                        type="button"
                        onClick={() => {
                          if (pickerFilter === 'all') return
                          setPickerFilter('all')
                          void loadCandidates(pickerQuery, false)
                        }}
                        className={`rounded-md px-2.5 py-1 text-xs font-medium transition-colors ${
                          pickerFilter === 'all'
                            ? 'bg-white dark:bg-[#171d29] text-foreground shadow-xs'
                            : 'text-muted-foreground hover:text-foreground'
                        }`}
                      >
                        全部岗位
                      </button>
                      <button
                        type="button"
                        onClick={() => {
                          if (pickerFilter === 'removed') return
                          setPickerFilter('removed')
                          void loadCandidates(pickerQuery, true)
                        }}
                        className={`inline-flex items-center gap-1 rounded-md px-2.5 py-1 text-xs font-medium transition-colors ${
                          pickerFilter === 'removed'
                            ? 'bg-white dark:bg-[#171d29] text-foreground shadow-xs'
                            : 'text-muted-foreground hover:text-foreground'
                        }`}
                      >
                        <span>曾移出</span>
                        {removedCandidateCount > 0 && (
                          <span className="rounded-full bg-amber-500/15 px-1.5 py-0 text-[10px] font-semibold text-amber-700 dark:text-amber-300 tabular-nums">
                            {removedCandidateCount}
                          </span>
                        )}
                      </button>
                    </div>
                    {pickerFilter === 'removed' && (
                      <span className="text-[11px] text-muted-foreground">按最近移出排序，点右侧一键恢复</span>
                    )}
                  </div>
                )}
                <div className="flex items-center gap-2">
                  <div className="relative flex-1">
                    <Search className="absolute left-3 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-muted-foreground" />
                    <Input
                      value={pickerQuery}
                      onChange={(e) => setPickerQuery(e.target.value)}
                      onKeyDown={(e) => {
                        if (isImeSafeEnter(e)) void loadCandidates(pickerQuery, pickerFilter === 'removed')
                      }}
                      placeholder={
                        pickerFilter === 'removed'
                          ? '在曾移出岗位中搜公司 / 岗位 / 城市…'
                          : '在本地岗位库搜公司 / 岗位 / 城市…'
                      }
                      className={`h-8 pl-8 text-xs ${pickerQuery ? 'pr-7' : 'pr-3'}`}
                    />
                    {pickerQuery && (
                      <button
                        type="button"
                        onClick={() => {
                          setPickerQuery('')
                          void loadCandidates('', pickerFilter === 'removed')
                        }}
                        aria-label="清空搜索词"
                        className="absolute right-2 top-1/2 -translate-y-1/2 rounded-full p-0.5 text-muted-foreground hover:text-foreground hover:bg-slate-100 dark:hover:bg-white/10 transition-colors cursor-pointer"
                      >
                        <X className="h-3.5 w-3.5" />
                      </button>
                    )}
                  </div>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => void loadCandidates(pickerQuery, pickerFilter === 'removed')}
                    className="h-8 text-xs"
                  >
                    搜索
                  </Button>
                </div>
              </div>

              <div className="flex-1 overflow-y-auto divide-y divide-slate-100 dark:divide-white/[0.07]">
                {pickerLoading ? (
                  <div className="py-10 text-center text-xs text-muted-foreground">正在检索本地岗位库...</div>
                ) : pickerError ? (
                  <div role="alert" className="py-10 text-center text-xs text-rose-600 dark:text-rose-400">{pickerError}</div>
                ) : candidates.length === 0 ? (
                  <div className="py-10 px-6 text-center space-y-1.5">
                    <div className="text-xs text-muted-foreground">
                      {pickerFilter === 'removed' ? '暂无曾移出的跟进岗位' : '本地岗位库中未找到匹配岗位'}
                    </div>
                    {pickerFilter !== 'removed' && (
                      <div className="text-[11px] text-muted-foreground/75">
                        若该岗位来自手机端沟通且尚未采集入库，可切到「平台动态」搜索并纳入跟进。
                      </div>
                    )}
                  </div>
                ) : (
                  candidates.map((c) => {
                    const key = compositeKey(c.platform, c.jobId)
                    const inCompare = compareRefs.some((r) => offerKey(r) === offerKey(c))
                    return (
                      <div key={key} className="px-5 py-3 flex items-center justify-between gap-3 text-xs">
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5">
                            <span className="font-semibold text-foreground truncate">{c.jobName}</span>
                            {c.grade && (
                              <span className="rounded bg-primary/10 px-1.5 py-0.2 text-[10px] font-semibold text-primary tabular-nums">
                                {c.grade} · {c.totalScore != null ? c.totalScore.toFixed(1) : '-'}
                              </span>
                            )}
                            {c.trackingStatus && (
                              <span className="text-[10.5px] text-muted-foreground shrink-0">
                                {c.trackingStatus === 'ACTIVE' ? '已在跟进' : '曾移出'}
                              </span>
                            )}
                          </div>
                          <div className="flex items-center gap-1 text-[11px] text-muted-foreground truncate mt-0.5">
                            <PlatformBrandLogo
                              platform={c.platform}
                              description={c.platformLabel}
                              className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                            />
                            <span className="truncate">
                              {c.companyName} · {c.platformLabel}
                              {c.salary ? ` · ${privacyMode ? '***' : c.salary}` : ''}
                              {c.location ? ` · ${c.location}` : ''}
                              {pickerFilter === 'removed' && c.removedAt ? ` · ${c.removedAt} 移出` : ''}
                            </span>
                          </div>
                        </div>
                        <Button
                          type="button"
                          size="sm"
                          variant={pickerPurpose === 'compare' && inCompare ? 'default' : 'outline'}
                          disabled={addingCandidateKey !== null}
                          onClick={() => void handlePickCandidate(c)}
                          className={`h-7 px-2.5 text-xs shrink-0 ${
                            pickerPurpose === 'compare' && inCompare ? 'bg-primary text-primary-foreground' : ''
                          }`}
                        >
                          {pickerPurpose === 'compare'
                            ? inCompare
                              ? '已选对比'
                              : '+ 加入对比'
                            : addingCandidateKey === key
                            ? '加入中...'
                            : c.trackingStatus === 'ACTIVE' ? '查看跟进' : c.trackingStatus === 'REMOVED' ? '恢复跟进' : '+ 加入跟进'}
                        </Button>
                      </div>
                    )
                  })
                )}
              </div>
            </div>
          </div>,
          document.body
        )}

      {/* ==================== 平台动态右侧滑出抽屉（库内直开完整 JD 抽屉；库外支持一键只读拉取 JD 并原地升级） ==================== */}
      {commDrawerSnap && commDrawerJob && (() => {
        const isZhilianDrawer = (commDrawerJob.platform || commDrawerSnap.platform) === 'zhilian'
        const snapFallbackUrl =
          commDrawerSnap.hasDirectDetailUrl === false ||
          (isZhilianDrawer &&
            (commDrawerSnap.jobAvailabilityStatus === 'LINK_INVALID' ||
              commDrawerSnap.jobAvailabilityStatus === 'CLOSED_CONFIRMED' ||
              commDrawerSnap.jobAvailabilityStatus === 'MANUAL_CLOSED' ||
              Boolean(commDrawerJob.platformClosed) ||
              Boolean(commDrawerJob.userArchived && !commDrawerJob.staleArchived)))
        const resolvedDrawerUrl = snapFallbackUrl
          ? safeHttpUrl(commDrawerSnap.externalUrl) || undefined
          : safeHttpUrl(commDrawerJob.jobUrl) || safeHttpUrl(commDrawerSnap.externalUrl) || undefined
        return (
        <BossJobDetailDrawer
          platform={(commDrawerJob.platform || commDrawerSnap.platform) as PlatformId}
          job={commDrawerJob}
          activeTab={commDrawerTab}
          onTabChange={setCommDrawerTab}
          currentIndex={commDrawerIndex}
          totalOnPage={commDrawerItems.length}
          onPrev={() => stepCommDrawer(-1)}
          onNext={() => stepCommDrawer(1)}
          onClose={closeCommDrawer}
          disableEnterAnimation={commDrawerSkipEnterAnim}
          prefHint={prefHint}
          deliveringId={null}
          updatingObsId={drawerUpdatingObsId}
          blacklistingCompany={drawerBlacklistingComp}
          originalJobUrl={resolvedDrawerUrl}
          originalJobUrlFallback={snapFallbackUrl}
          fetchingOriginalJd={commDrawerFetchingJd}
          originalJdError={commDrawerError}
          onFetchOriginalJd={() =>
            void handleFetchSnapshotJd(
              commDrawerSnap,
              Boolean(commDrawerJob.jobDescription?.trim()) ||
                commDrawerJob.observationStatus === 'CLOSED_CONFIRMED' ||
                commDrawerSnap.jobAvailabilityStatus === 'CLOSED_CONFIRMED' ||
                commDrawerSnap.jobAvailabilityStatus === 'LINK_INVALID'
            )
          }
          onOpenOfferFollow={() => {
            closeCommDrawer()
            handleOpenLinkedSnapshot(commDrawerSnap)
          }}
          onToggleIgnore={(job) => void handleDrawerToggleIgnore(job)}
          onMarkClosed={(job) => void handleDrawerMarkClosed(job)}
          onBlacklistCompany={(companyName) => void handleDrawerBlacklistCompany(companyName)}
          onQueueAiDeep={(jobs, force, trackId) => void handleDrawerQueueAiDeep(jobs, force, trackId)}
          aiReportRefreshKey={drawerAiRefreshKey}
          onReportNotice={(n) => setNotice({ ok: n.success, text: n.text })}
          onTrackerChanged={() => {
            void loadWorkspace()
            void loadCommFeed()
          }}
        />
        )
      })()}

      {commDrawerSnap && !commDrawerJob && commDrawerFallbackReady && typeof document !== 'undefined' && createPortal(
        <div
          className={`fixed inset-0 z-[9980] flex justify-end bg-slate-950/35 dark:bg-black/55 backdrop-blur-[1px]${
            commDrawerSkipEnterAnim ? '' : ' animate-in fade-in duration-150'
          }`}
          role="dialog"
          aria-modal="true"
          onMouseDown={(e) => {
            if (e.target === e.currentTarget && !commDrawerFetchingJd) closeCommDrawer()
          }}
        >
          <div
            className={`w-full max-w-2xl h-full bg-white dark:bg-[#171d29] border-l border-[#d7e0ec] dark:border-white/[0.12] shadow-2xl flex flex-col${
              commDrawerSkipEnterAnim ? '' : ' animate-in slide-in-from-right duration-200'
            }`}
            onClick={(e) => e.stopPropagation()}
          >
            {/* 顶部导航条（对齐 BossJobDetailDrawer） */}
            <div className="flex items-center justify-between gap-2 border-b border-slate-200/80 dark:border-white/10 px-5 py-3 shrink-0">
              <div className="flex items-center gap-2 text-xs text-muted-foreground">
                <div className="inline-flex items-center rounded-lg border border-slate-200 dark:border-white/12 overflow-hidden">
                  <button
                    type="button"
                    disabled={commDrawerIndex <= 0 || commDrawerFetchingJd}
                    onClick={() => stepCommDrawer(-1)}
                    className="inline-flex items-center gap-0.5 px-2 py-1 hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-40"
                  >
                    <ChevronUp className="h-3.5 w-3.5" />
                    上一条
                  </button>
                  <button
                    type="button"
                    disabled={commDrawerIndex >= commDrawerItems.length - 1 || commDrawerFetchingJd}
                    onClick={() => stepCommDrawer(1)}
                    className="inline-flex items-center gap-0.5 border-l border-slate-200 dark:border-white/12 px-2 py-1 hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-40"
                  >
                    下一条
                    <ChevronDown className="h-3.5 w-3.5" />
                  </button>
                </div>
                <span className="tabular-nums">
                  {commDrawerIndex + 1} / {commDrawerItems.length}
                </span>
              </div>
              <button
                type="button"
                onClick={closeCommDrawer}
                aria-label="关闭详情抽屉"
                className="rounded-lg p-1.5 text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground"
              >
                <X className="h-4 w-4" />
              </button>
            </div>

            {/* 内容主区 */}
            <div className="flex-1 overflow-y-auto p-5 space-y-4">
              <div className="space-y-1.5">
                <div className="flex flex-wrap items-center gap-2">
                  <span
                    className={`inline-flex items-center gap-1.5 rounded-md border px-2 py-0.5 text-[11px] font-medium ${getPlatformDescriptor(commDrawerSnap.platform).badgeClassName}`}
                  >
                    <PlatformBrandLogo
                      platform={commDrawerSnap.platform}
                      description={commDrawerSnap.platformLabel}
                      className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                    />
                    <span>{commDrawerSnap.platformLabel}</span>
                  </span>
                  <span className={`rounded-full border px-2 py-0.5 text-[11px] font-medium ${commStatusChipCls(commDrawerSnap.commStatus)}`}>
                    {commDrawerSnap.commStatusLabel}
                  </span>
                  {commDrawerSnap.unreadCount > 0 && (
                    <span className="rounded-full bg-rose-500/15 px-2 py-0.5 text-[11px] font-semibold text-rose-600 dark:text-rose-400 tabular-nums">
                      未读 {commDrawerSnap.unreadCount}
                    </span>
                  )}
                  {commDrawerSnap.jobAvailabilityStatus === 'CLOSED_CONFIRMED' && (
                    <span className="rounded-full border border-slate-300/80 dark:border-white/15 bg-slate-200/75 dark:bg-white/[0.08] px-2 py-0.5 text-[11px] font-medium text-slate-600 dark:text-slate-300">
                      {commDrawerSnap.jobAvailabilityLabel || '原岗已停招'}
                    </span>
                  )}
                  {commDrawerSnap.jobAvailabilityStatus === 'MANUAL_CLOSED' && (
                    <span className="rounded-full border border-slate-300/70 dark:border-white/15 bg-muted px-2 py-0.5 text-[11px] text-muted-foreground">
                      {commDrawerSnap.jobAvailabilityLabel || '已标停招'}
                    </span>
                  )}
                  {commDrawerSnap.jobAvailabilityStatus === 'LINK_INVALID' && (
                    <span className="rounded-full border border-amber-400/50 bg-amber-500/10 px-2 py-0.5 text-[11px] font-medium text-amber-700 dark:text-amber-300">
                      原链接待核对
                    </span>
                  )}
                </div>
                <h2 className="text-lg font-bold text-foreground">
                  {commDrawerSnap.jobName || commDrawerSnap.companyName || '平台沟通岗位'}
                </h2>
                <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                  {commDrawerSnap.jobName && commDrawerSnap.companyName && (
                    <span>{commDrawerSnap.companyName}</span>
                  )}
                  {commDrawerSnap.salaryText && (
                    <span className="font-semibold text-amber-600 dark:text-amber-400 privacy-mask-strong">
                      {commDrawerSnap.salaryText}
                    </span>
                  )}
                  {commDrawerSnap.hrName && (
                    <span className="privacy-mask">
                      {commDrawerSnap.hrName}{commDrawerSnap.hrTitle ? ` · ${commDrawerSnap.hrTitle}` : ''}
                    </span>
                  )}
                  {commDrawerSnap.lastActivityLabel && (
                    <span className="tabular-nums opacity-80">· {commDrawerSnap.lastActivityLabel}</span>
                  )}
                </div>
              </div>

              {commDrawerSnap.lastMessagePreview && (
                <div className="rounded-xl border border-sky-500/25 bg-sky-500/[0.045] dark:bg-sky-500/[0.08] p-4 space-y-1.5">
                  <div className="text-[11px] font-semibold text-sky-800 dark:text-sky-300">最新沟通内容</div>
                  <p className="text-sm leading-relaxed text-foreground/90 whitespace-pre-wrap break-words privacy-mask-strong">
                    {commDrawerSnap.lastMessagePreview}
                  </p>
                </div>
              )}

              {commDrawerLoading ? (
                <div className="rounded-xl border border-slate-200/80 dark:border-white/10 p-8 text-center text-xs text-muted-foreground flex items-center justify-center gap-2">
                  <Loader2 className="h-4 w-4 animate-spin" />
                  正在从本地岗位库加载完整 JD 与评分...
                </div>
              ) : commDrawerSnap.jobAvailabilityStatus === 'CLOSED_CONFIRMED' ? (
                <div className="rounded-2xl border border-slate-300/80 dark:border-white/15 bg-slate-100/75 dark:bg-white/[0.04] p-5 space-y-3">
                  <div className="flex items-start gap-2.5">
                    <div className="p-2 rounded-lg bg-slate-200/90 dark:bg-white/10 text-slate-600 dark:text-slate-300 shrink-0">
                      <FileText className="h-4 w-4" />
                    </div>
                    <div className="space-y-1 min-w-0">
                      <div className="text-sm font-semibold text-foreground">原平台已确认该岗位停招或下线</div>
                      <p className="text-xs text-muted-foreground leading-relaxed">
                        {commDrawerSnap.jobAvailabilityNote ||
                          '原平台显示该岗位已失效或停止招聘，无法拉取原始 JD。无需重复手动拉取；若需回看沟通记录，可直接前往原平台。'}
                      </p>
                    </div>
                  </div>

                  {commDrawerError && (
                    <div className="rounded-lg border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300">
                      {commDrawerError}
                    </div>
                  )}

                  <div className="flex flex-wrap items-center gap-2 pt-1">
                    {safeHttpUrl(commDrawerSnap.externalUrl) && (
                      <a
                        href={safeHttpUrl(commDrawerSnap.externalUrl)!}
                        target="_blank"
                        rel="noopener noreferrer"
                        onClick={(e) => handleControlledJobLinkClick(e, safeHttpUrl(commDrawerSnap.externalUrl), commDrawerSnap.platform)}
                        className="inline-flex items-center gap-1 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-3 py-2 text-xs text-muted-foreground hover:text-foreground transition-colors"
                      >
                        {commDrawerSnap.hasDirectDetailUrl === false ? '去原平台进展核对' : '查看原平台页面'}
                        <ExternalLink className="h-3.5 w-3.5" />
                      </a>
                    )}
                    {commDrawerSnap.hasDirectDetailUrl !== false && (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={commDrawerFetchingJd}
                        onClick={() => void handleFetchSnapshotJd(commDrawerSnap, true)}
                        className="h-8 px-3 text-xs"
                      >
                        {commDrawerFetchingJd && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                        {commDrawerFetchingJd ? '正在重新核验...' : '重新核验原页'}
                      </Button>
                    )}
                  </div>
                </div>
              ) : commDrawerSnap.jobAvailabilityStatus === 'LINK_INVALID' ? (
                <div className="rounded-2xl border border-amber-400/45 bg-amber-500/[0.06] dark:bg-amber-500/[0.09] p-5 space-y-3">
                  <div className="flex items-start gap-2.5">
                    <div className="p-2 rounded-lg bg-amber-500/15 text-amber-700 dark:text-amber-300 shrink-0">
                      <FileText className="h-4 w-4" />
                    </div>
                    <div className="space-y-1 min-w-0">
                      <div className="text-sm font-semibold text-foreground">原平台链接暂不可直接访问（待核对）</div>
                      <p className="text-xs text-muted-foreground leading-relaxed">
                        {commDrawerSnap.jobAvailabilityNote ||
                          '该条动态缺少完整的原平台职位编号，或原详情链接返回 404，因此暂无法自动抓取 JD（不代表岗位一定已停招）。建议先点击顶部「同步进展」尝试补齐编号，或直接前往原平台投递记录核对。'}
                      </p>
                    </div>
                  </div>

                  {commDrawerError && (
                    <div className="rounded-lg border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
                      {commDrawerError}
                    </div>
                  )}

                  <div className="flex flex-wrap items-center gap-2 pt-1">
                    {safeHttpUrl(commDrawerSnap.externalUrl) && (
                      <a
                        href={safeHttpUrl(commDrawerSnap.externalUrl)!}
                        target="_blank"
                        rel="noopener noreferrer"
                        onClick={(e) => handleControlledJobLinkClick(e, safeHttpUrl(commDrawerSnap.externalUrl), commDrawerSnap.platform)}
                        className="inline-flex items-center gap-1 rounded-lg border border-amber-400/50 bg-white dark:bg-[#171d29] px-3 py-2 text-xs font-medium text-amber-900 dark:text-amber-200 hover:bg-amber-50 dark:hover:bg-amber-500/15 transition-colors"
                      >
                        {commDrawerSnap.hasDirectDetailUrl === false ? '去原平台进展核对' : '打开原平台链接核对'}
                        <ExternalLink className="h-3.5 w-3.5" />
                      </a>
                    )}
                    {commDrawerSnap.hasDirectDetailUrl !== false && (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={commDrawerFetchingJd}
                        onClick={() => void handleFetchSnapshotJd(commDrawerSnap, true)}
                        className="h-8 px-3 text-xs"
                      >
                        {commDrawerFetchingJd && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                        {commDrawerFetchingJd ? '正在重试拉取...' : '重试拉取 JD'}
                      </Button>
                    )}
                  </div>
                </div>
              ) : (
                <div className="rounded-2xl border border-dashed border-primary/35 bg-primary/[0.03] dark:bg-primary/[0.06] p-5 space-y-3">
                  <div className="flex items-start gap-2.5">
                    <div className="p-2 rounded-lg bg-primary/10 text-primary shrink-0">
                      <FileText className="h-4 w-4" />
                    </div>
                    <div className="space-y-1 min-w-0">
                      <div className="text-sm font-semibold text-foreground">按需拉取原岗完整 JD 并跑 10 维初筛</div>
                      <p className="text-xs text-muted-foreground leading-relaxed">
                        {commDrawerSnap.jobAvailabilityStatus === 'MANUAL_CLOSED'
                          ? '您此前已手动将该岗位标为停招；如需补看岗位详情，仍可按需只读访问原页 1 次（不碰聊天框、不消手机未读红点）。'
                          : '该动态来自平台主动沟通/手机直投，暂未收录完整 JD。点击下方按钮将按需访问原岗位详情页 1 次（纯只读，不碰聊天框、不消手机未读红点），拉取完整岗位描述、薪资、地点与公司信息，并立即生成本地 10 维初筛与排雷视图。'}
                      </p>
                    </div>
                  </div>

                  {commDrawerError && (
                    <div className="rounded-lg border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300">
                      {commDrawerError}
                    </div>
                  )}

                  <div className="flex flex-wrap items-center gap-2 pt-1">
                    <Button
                      type="button"
                      size="sm"
                      disabled={commDrawerFetchingJd}
                      onClick={() => void handleFetchSnapshotJd(commDrawerSnap)}
                      className="h-9 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                    >
                      {commDrawerFetchingJd ? (
                        <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                      ) : (
                        <Sparkles className="mr-1.5 h-3.5 w-3.5" />
                      )}
                      {commDrawerFetchingJd ? '正在拉取原岗 JD...' : '拉取原岗 JD'}
                    </Button>
                    {safeHttpUrl(commDrawerSnap.externalUrl) && (
                      <a
                        href={safeHttpUrl(commDrawerSnap.externalUrl)!}
                        target="_blank"
                        rel="noopener noreferrer"
                        onClick={(e) => handleControlledJobLinkClick(e, safeHttpUrl(commDrawerSnap.externalUrl), commDrawerSnap.platform)}
                        title={
                          commDrawerSnap.hasDirectDetailUrl === false
                            ? '该条记录暂缺单岗直达链接，将在择栖专用窗口打开原平台求职进展列表'
                            : '在择栖专用窗口中查看原平台 JD'
                        }
                        className="inline-flex items-center gap-1 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-3 py-2 text-xs text-muted-foreground hover:text-foreground transition-colors"
                      >
                        {commDrawerSnap.hasDirectDetailUrl === false ? '去原平台进展核对' : '直接看原平台 JD'}
                        <ExternalLink className="h-3.5 w-3.5" />
                      </a>
                    )}
                  </div>
                </div>
              )}
            </div>

            {/* 底部统一操作栏 */}
            <div className="flex flex-wrap items-center justify-between gap-2 border-t border-slate-200/80 dark:border-white/10 px-5 py-3 bg-slate-50/70 dark:bg-white/[0.02] shrink-0">
              <div className="flex flex-wrap items-center gap-2">
                {commDrawerSnap.claimStatus === 'AUTO_LINKED' || commDrawerSnap.claimStatus === 'CLAIMED' ? (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => {
                      closeCommDrawer()
                      handleOpenLinkedSnapshot(commDrawerSnap)
                    }}
                    className="h-8 px-3 text-xs border-primary/40 text-primary"
                  >
                    查看跟进
                    <ArrowRight className="ml-1 h-3.5 w-3.5" />
                  </Button>
                ) : (
                  <Button
                    type="button"
                    size="sm"
                    disabled={commActionBusyId === commDrawerSnap.id}
                    onClick={() => void handleClaimCommSnapshot(commDrawerSnap)}
                    className="h-8 px-3 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                  >
                    <Plus className="mr-1 h-3.5 w-3.5" />
                    纳入跟进
                  </Button>
                )}

                {commDrawerSnap.claimStatus === 'DISMISSED' ? (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={commActionBusyId === commDrawerSnap.id}
                    onClick={() => void handleRestoreCommSnapshot(commDrawerSnap)}
                    className="h-8 px-3 text-xs"
                  >
                    <RotateCcw className="mr-1 h-3.5 w-3.5" />
                    移回待认领
                  </Button>
                ) : commDrawerSnap.claimStatus === 'PENDING' ? (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={commActionBusyId === commDrawerSnap.id}
                    onClick={() => {
                      void handleDismissCommSnapshot(commDrawerSnap)
                      closeCommDrawer()
                    }}
                    className="h-8 px-3 text-xs text-muted-foreground hover:text-rose-600"
                  >
                    忽略
                  </Button>
                ) : null}
              </div>

              {commDrawerSnap.companyName && (
                <button
                  type="button"
                  disabled={drawerBlacklistingComp === commDrawerSnap.companyName}
                  onClick={() => void handleDrawerBlacklistCompany(commDrawerSnap.companyName || undefined)}
                  className="inline-flex items-center gap-1 rounded-lg border border-rose-500/25 px-2.5 py-1.5 text-xs text-rose-600 dark:text-rose-400 hover:bg-rose-500/10 disabled:opacity-50 transition-colors"
                >
                  <Ban className="h-3.5 w-3.5" />
                  {drawerBlacklistingComp === commDrawerSnap.companyName ? '拉黑中...' : '拉黑公司'}
                </button>
              )}
            </div>
          </div>
        </div>,
        document.body
      )}

      <ConfirmDialog
        open={Boolean(removeTarget)}
        onClose={() => {
          setRemoveTarget(null)
          setPurgeOnRemove(false)
        }}
        onConfirm={handleConfirmRemoveFromWorkspace}
        tone={purgeOnRemove ? 'danger' : 'warning'}
        title={removeTarget ? `移出「${removeTarget.jobName}」？` : ''}
        subtitle={removeTarget?.companyName}
        description={
          removeTarget?.jobId == null
            ? '移出后不会再被自动带回跟进列表；若该岗位后续有新的回复或邀面试，仍可在待认领动态中重新纳入。'
            : purgeOnRemove
            ? `移出并永久清空${purgeSummary}。`
            : '原岗位与记录均会保留，可在「+ 添加跟进 → 曾移出」随时恢复。'
        }
        confirmLabel={purgeOnRemove ? '清空并移出' : '确认移出'}
        loading={removing}
        loadingLabel={purgeOnRemove ? '清空中...' : '移出中...'}
      >
        {purgeSummary && (
          <label className="flex items-center gap-2 rounded-lg border border-destructive/20 dark:border-rose-500/25 bg-destructive/[0.04] dark:bg-rose-500/[0.08] px-2.5 py-1.5 text-[11.5px] cursor-pointer select-none">
            <input
              type="checkbox"
              checked={purgeOnRemove}
              disabled={removing}
              onChange={(e) => setPurgeOnRemove(e.target.checked)}
              className="h-3.5 w-3.5 shrink-0 rounded accent-rose-600 cursor-pointer"
            />
            <span className="text-foreground">
              同时清空{purgeSummary}
              <span className="text-destructive dark:text-rose-400">（不可恢复）</span>
            </span>
          </label>
        )}
      </ConfirmDialog>

      <CommReplyAdvisorModal
        snapshot={replyAdvisorSnapshot}
        onClose={() => setReplyAdvisorSnapshot(null)}
        onFollowupUpdated={(snapId, nextState, nextLabel, locked) => {
          setCommFeed((prev) =>
            prev
              ? {
                  ...prev,
                  items: prev.items.map((item) =>
                    item.id === snapId
                      ? {
                          ...item,
                          followupState: nextState,
                          followupStateLabel: nextLabel,
                          manualFollowupLocked: locked,
                        }
                      : item
                  ),
                }
              : prev
          )
          setWorkspace((prev) => prev ? {
            ...prev,
            items: prev.items.map((item) => item.latestComm?.id === snapId ? {
              ...item,
              latestComm: {
                ...item.latestComm,
                followupState: nextState,
                followupStateLabel: nextLabel,
                manualFollowupLocked: locked,
              },
            } : item),
          } : prev)
          notifyOffersBadgeRefresh()
        }}
      />

      <SpotlightTour
        open={offersLoopTour.open}
        steps={offersLoopTourSteps}
        onClose={offersLoopTour.dismiss}
      />
      <SponsorModal
        open={sponsorModalOpen}
        onClose={() => setSponsorModalOpen(false)}
      />
      {aiConfirmDialog}
    </div>
  )
}

export default function OffersPage() {
  return (
    <Suspense fallback={<div className="py-12 text-center text-xs text-muted-foreground">正在加载面试与 Offer 工作台...</div>}>
      <OffersWorkbenchInner />
    </Suspense>
  )
}
