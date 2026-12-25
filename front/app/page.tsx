'use client'

import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react'
import Link from 'next/link'
import { useTheme } from 'next-themes'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Button } from '@/components/ui/button'
import { Tooltip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import { handleControlledJobLinkClick, openInControlledBrowser } from '@/lib/controlled-browser'
import {
  createRemoteBrowserRequestToken,
  requestCloseRemoteBrowser,
  requestOpenRemoteBrowser,
} from '@/lib/remote-browser'
import { getPlatformDescriptor, normalizePlatformId, type PlatformId } from '@/lib/platforms'
import { maskVetoReasonForPrivacy } from '@/lib/veto-display'
import { createSSEWithBackoff, readAiQueueSummary } from '@/lib/sse'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { emitJobFeedbackPrompt } from '@/app/components/FeedbackReasonToast'
import OnboardingWizardCard, { type WizardStepRequest } from '@/app/components/OnboardingWizardCard'
import TrackFilterBar from '@/app/components/TrackFilterBar'
import { WhaleBannerArt } from '@/app/components/WhaleThemeArt'
import { getTrackColorStyle, type JobTrack } from '@/app/preferences/components/job-track-types'
import BossGreetingConfirmModal, {
  type GreetingDeliveryOptions,
  type GreetingTargetJob,
} from '@/app/boss/components/BossGreetingConfirmModal'
import PlatformSingleDeliverModal, {
  type SingleDeliverFailure,
  type SingleDeliverTargetJob,
} from '@/app/components/workbench/PlatformSingleDeliverModal'
import {
  SINGLE_DELIVER_FINISHED_EVENT,
  useSingleDeliver,
} from '@/app/components/SingleDeliverProvider'
import BossJobDetailDrawer, {
  type BossJob,
  type DrawerTab,
  type UserPreferenceHint,
} from '@/app/boss/analysis/BossJobDetailDrawer'
import type { AnalysisTask } from '@/app/boss/analysis/AiDeepReportPanel'
import { enqueueAnalysisGroups, isActiveAnalysisTask, jobTrackKey, mergeAnalysisTasks } from '@/lib/analysis-tasks'
import {
  type OnboardingTasksSnapshot,
  type OnboardingTasksUpdate,
  formatResumeSyncStageShort,
  getPendingSmartFillTrackIds,
  getRunningResumeSyncTasks,
  mergeOnboardingTasksSnapshot,
} from '@/lib/onboarding-tasks'
import {
  AlertTriangle,
  ArrowRight,
  Briefcase,
  Clock,
  Compass,
  ExternalLink,
  Flame,
  Layers,
  Loader2,
  MapPin,
  Play,
  RefreshCw,
  Send,
  Sparkles,
  Square,
  Star,
  TrendingUp,
} from 'lucide-react'

type PlatformSummary = {
  code: string
  name: string
  href: string
  scoringEnabled: boolean
  isLoggedIn: boolean
  requiresLogin?: boolean
  loginChecked?: boolean
  savedSession?: boolean
  isRunning: boolean
  monitorEnabled: boolean
  autoGreet: boolean
  pausedByRisk: boolean
  pauseReason?: string | null
  pausedByWaterline?: boolean
  pendingQueueCount?: number
  waterlineLimit?: number
  waterlineResumeAt?: number
  totalJobs: number
  activeJobs: number
  pendingHighGrade: number
  todayDelivered: number
  dailyGreetLimit: number
  supportsQuickScan: boolean
  supportsLoginTrigger: boolean
  currentTaskMode?: string | null
  currentProgressMessage?: string | null
  currentProgressCurrent?: number | null
  currentProgressTotal?: number | null
  runningSeconds?: number
}

type PriorityItem = {
  platform: string
  platformLabel: string
  job: BossJob
}

type OverviewAlert = {
  level: 'error' | 'warn' | 'info'
  platform?: string
  text: string
  actionLabel: string
  actionHref: string
}

type RunHistoryItem = {
  platform: string
  platformLabel: string
  mode: string
  modeLabel: string
  startedAt: string
  finishedAt: string
  durationSeconds: number
  status: string
  summaryMessage: string
}

type DistrictStatItem = {
  district: string
  jobCount: number
  avgSalaryMedianK?: number | null
  preferred: boolean
}

type PlatformMonitorStatus = {
  isRunning?: boolean | null
  lastScanAt?: string | null
  pausedByRisk?: boolean | null
  lastMessage?: string | null
  currentProgressMessage?: string | null
  currentProgressCurrent?: number | null
  currentProgressTotal?: number | null
}

function allMonitorStatusSignature(statuses?: Record<string, PlatformMonitorStatus> | null) {
  if (!statuses) return ''
  const ordered = ['boss', 'liepin', '51job', 'zhilian', 'soe', 'wpin', 'gxrc'].map((code) => {
    const s = statuses[code]
    return [
      code,
      Boolean(s?.isRunning),
      s?.lastScanAt ?? null,
      Boolean(s?.pausedByRisk),
      s?.lastMessage ?? null,
      s?.currentProgressMessage ?? null,
      s?.currentProgressCurrent ?? null,
      s?.currentProgressTotal ?? null,
    ]
  })
  return JSON.stringify(ordered)
}

type OverviewSummary = {
  success: boolean
  generatedAt: string
  activeTrackId?: number | null
  tracks?: JobTrack[]
  bossMonitorStatus?: PlatformMonitorStatus
  platformMonitorStatuses?: Record<string, PlatformMonitorStatus>
  profileSummary: {
    configured: boolean
    homeCity?: string | null
    targetRoles: string[]
    expectedSalaryMinK?: number | null
    expectedSalaryMaxK?: number | null
    coreSkills: string[]
    bonusSkills: string[]
    preferredDistricts: string[]
    dimensionStars: Record<string, number>
    dimensionWeights?: Record<string, number>
  }
  alerts: OverviewAlert[]
  funnelKpi: {
    activeTotalCount: number
    globalActiveTotalCount?: number
    totalUniqueJobs: number
    recent7dNewCount: number
    pendingHighGradeCount: number
    pendingHighGradeActiveHrCount: number
    pendingTotalCount: number
    todayDeliveredCount: number
    dailyGreetLimit: number
    totalDeliveredCount: number
    scoringEnabledPlatformCount: number
    totalPlatformCount: number
    loggedInPlatformCount: number
    geoExactCount: number
    geoTotalCount: number
    amapConfigured: boolean
  }
  priorityItems: PriorityItem[]
  platforms: PlatformSummary[]
  marketPulse: {
    salaryMedianK?: number | null
    salaryP25K?: number | null
    salaryP75K?: number | null
    salaryValidCount: number
    uniqueJobCount?: number
    crossPlatformMergedCount?: number
    platformCount?: number
    sampleConfidence?: {
      level: string
      label: string
      lowSampleWarning: boolean
      recommendedMinSamples: number
      effectiveSampleCount: number
      message: string
    } | null
    expectedSalaryMinK?: number | null
    expectedSalaryMaxK?: number | null
    topGapSkills: string[]
    topDistricts: DistrictStatItem[]
  }
  applicationPipeline?: {
    totalTracked: number
    activeTotal: number
    interviewTotal: number
    repliedCount: number
    offerCount: number
    closedCount?: number
    items: Array<{
      id?: number
      platform?: string
      sourceRowId?: number
      companyName?: string
      jobName?: string
      salary?: string
      stage: string
      stageLabel?: string
      interviewRound?: string | null
      nextActionAt?: string | null
      hasInterviewPrep?: boolean
    }>
  }
  recentRuns: RunHistoryItem[]
}

const PLATFORM_ORDER: Record<PlatformId, number> = {
  boss: 0,
  zhilian: 1,
  liepin: 2,
  job51: 3,
  soe: 4,
  wpin: 5,
  gxrc: 6,
}

const PLATFORM_BADGE_STYLES: Record<string, string> = {
  boss: 'border border-slate-200/90 dark:border-white/12 bg-slate-50/90 dark:bg-white/[0.05] text-slate-600 dark:text-slate-300',
  liepin: 'border border-slate-200/90 dark:border-white/12 bg-slate-50/90 dark:bg-white/[0.05] text-slate-600 dark:text-slate-300',
  '51job': 'border border-slate-200/90 dark:border-white/12 bg-slate-50/90 dark:bg-white/[0.05] text-slate-600 dark:text-slate-300',
  job51: 'border border-slate-200/90 dark:border-white/12 bg-slate-50/90 dark:bg-white/[0.05] text-slate-600 dark:text-slate-300',
  zhilian: 'border border-slate-200/90 dark:border-white/12 bg-slate-50/90 dark:bg-white/[0.05] text-slate-600 dark:text-slate-300',
  soe: 'border border-amber-700/25 bg-amber-700/10 text-amber-800 dark:text-amber-300',
  wpin: 'border border-indigo-600/25 bg-indigo-600/10 text-indigo-800 dark:text-indigo-300',
  gxrc: 'border border-emerald-600/25 bg-emerald-600/10 text-emerald-800 dark:text-emerald-300',
}

function getGreetingByHour(): string {
  const h = new Date().getHours()
  if (h < 6) return '夜深了'
  if (h < 11) return '早上好'
  if (h < 14) return '中午好'
  if (h < 18) return '下午好'
  return '晚上好'
}

function formatDuration(sec?: number): string {
  if (!sec || sec <= 0) return '0s'
  if (sec < 60) return `${sec}s`
  const m = Math.floor(sec / 60)
  const s = sec % 60
  return s > 0 ? `${m}分${s}秒` : `${m}分钟`
}

function gradeBadgeClass(grade?: string): string {
  switch ((grade || '').toUpperCase()) {
    case 'S':
      return 'bg-emerald-500 text-white celadon-seal-s'
    case 'A':
      return 'bg-blue-500 text-white celadon-seal-a'
    case 'B':
      return 'bg-cyan-500 text-white celadon-seal-b'
    case 'C':
      return 'bg-amber-500 text-white celadon-seal-c'
    case 'D':
      return 'bg-rose-500 text-white celadon-seal-d'
    default:
      return 'bg-slate-400 text-white'
  }
}

const emptySubscribe = () => () => {}

function computeOnboardingRefreshSig(snapshot?: OnboardingTasksSnapshot | null): string {
  const latest = snapshot?.latestResumeSync
  const smartFill = snapshot?.smartFill
  return `${latest?.taskId ?? ''}:${latest?.stage ?? ''}|${smartFill?.taskId ?? ''}:${smartFill?.stage ?? ''}`
}

export default function HomeOverviewPage() {
  const { privacyMode } = usePrivacy()
  const { theme } = useTheme()
  const mounted = useSyncExternalStore(emptySubscribe, () => true, () => false)
  const [greeting, setGreeting] = useState('你好')
  const [data, setData] = useState<OverviewSummary | null>(null)

  useEffect(() => {
    setGreeting(getGreetingByHour())
  }, [])
  const [loading, setLoading] = useState(true)
  const [refreshing, setRefreshing] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [actionNotice, setActionNotice] = useState<{ success: boolean; tone?: 'success' | 'info' | 'error'; text: string; privacyText?: string } | null>(null)

  const [platformFilter, setPlatformFilter] = useState<string>('ALL')
  const [selectedTrackId, setSelectedTrackId] = useState<number | null>(null)
  const [busyPlatform, setBusyPlatform] = useState<string | null>(null)
  const [deliveringKey, setDeliveringKey] = useState<string | null>(null)
  const {
    snapshot: taskCenter,
    isJobSending: isBgJobSending,
    startBossDeliver,
    startPlatformDeliver,
  } = useSingleDeliver()
  const [updatingObsKey, setUpdatingObsKey] = useState<string | null>(null)
  const [blacklistingCompany, setBlacklistingCompany] = useState<string | null>(null)
  // 实时 SSE 同步各平台登录状态（解决启动时 Playwright 滞后检测、以及扫码登录后首页状态不同步问题）
  const [liveLoginState, setLiveLoginState] = useState<
    Record<string, { isLoggedIn: boolean; checked: boolean; savedSession?: boolean }>
  >({})
  const [syncingPlatforms, setSyncingPlatforms] = useState<PlatformId[]>([])
  const [expectationSyncSeq, setExpectationSyncSeq] = useState(0)
  const [onboardingTasks, setOnboardingTasks] = useState<OnboardingTasksSnapshot>({
    resumeSyncs: {},
    latestResumeSync: null,
    smartFill: null,
  })
  const [wizardStep, setWizardStep] = useState<number>(1)
  const [wizardStepRequest, setWizardStepRequest] = useState<WizardStepRequest | null>(null)
  const [hiddenSmartFillBanner, setHiddenSmartFillBanner] = useState<string | null>(null)
  const lastOnboardingRefreshSig = useRef<string | null>(null)
  const initialOnboardingCompared = useRef(false)
  const onboardingHydratedRef = useRef(false)
  const applyOnboardingTasks = useCallback((incoming: OnboardingTasksUpdate) => {
    setOnboardingTasks((previous) => mergeOnboardingTasksSnapshot(previous, incoming))
  }, [])

  // 原地复用右侧滑出 JD 核对抽屉（按 platform + jobId 联合定位，杜绝跨平台自增 ID 碰撞）
  const [drawerTarget, setDrawerTarget] = useState<{ platform: PlatformId; jobId: number } | null>(null)
  const [drawerTab, setDrawerTab] = useState<DrawerTab>('jd')
  const [aiTasks, setAiTasks] = useState<AnalysisTask[]>([])
  const [aiQueueActiveTotal, setAiQueueActiveTotal] = useState(0)
  const [aiStreamArmed, setAiStreamArmed] = useState(false)
  const [aiReportRefreshKey, setAiReportRefreshKey] = useState(0)
  // 总览主页内嵌 5 步上手向导：0 岗新用户默认展开，有岗后自动收起，老用户也可随时点右上角重开
  const [wizardOpenOverride, setWizardOpenOverride] = useState<boolean | null>(null)
  const [wizardDismissedInSession, setWizardDismissedInSession] = useState(false)

  useEffect(() => {
    try {
      if (typeof window !== 'undefined' && window.sessionStorage.getItem('zeqi_onboarding_wizard_dismissed') === '1') {
        setWizardDismissedInSession(true)
      }
    } catch {}
  }, [])


  useEffect(() => {
    if (typeof window === 'undefined') return
    const params = new URLSearchParams(window.location.search)
    const tid = Number(params.get('trackId'))
    if (Number.isFinite(tid) && tid > 0) {
      setSelectedTrackId(tid)
    }
  }, [])

  const overviewRequest = useRef(0)
  const overviewAbortRef = useRef<AbortController | null>(null)
  const lastMonitorStatus = useRef<string | undefined>(undefined)
  const fetchOverview = useCallback(async (silent = false, observedStatus?: string, forceRefresh = false) => {
    const request = ++overviewRequest.current
    overviewAbortRef.current?.abort()
    const controller = new AbortController()
    overviewAbortRef.current = controller
    try {
      if (!silent) setRefreshing(true)
      const params = new URLSearchParams()
      if (selectedTrackId != null) params.set('trackId', String(selectedTrackId))
      if (forceRefresh) params.set('refresh', 'true')
      const qs = params.toString() ? `?${params.toString()}` : ''
      const res = await fetch(`${API_BASE}/api/overview/summary${qs}`, {
        cache: 'no-store',
        signal: controller.signal,
      })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const payload: OverviewSummary = await res.json()
      if (controller.signal.aborted || request !== overviewRequest.current) return false
      lastMonitorStatus.current = payload.platformMonitorStatuses
        ? allMonitorStatusSignature(payload.platformMonitorStatuses)
        : observedStatus ?? lastMonitorStatus.current
      setData(payload)
      setError(null)
      return true
    } catch (e) {
      if (controller.signal.aborted || (e instanceof DOMException && e.name === 'AbortError')) {
        return false
      }
      if (!silent && request === overviewRequest.current) {
        setError(e instanceof Error ? "无法获取总览数据（" + e.message + "），请确认后端服务已启动" : "无法连接后端服务")
      }
      return false
    } finally {
      if (overviewAbortRef.current === controller) {
        overviewAbortRef.current = null
      }
      if (!controller.signal.aborted && request === overviewRequest.current) {
        setLoading(false)
        setRefreshing(false)
      }
    }
  }, [selectedTrackId])

  const fetchOverviewRef = useRef(fetchOverview)
  fetchOverviewRef.current = fetchOverview

  useEffect(() => {
    void fetchOverview(false)
    return () => {
      overviewAbortRef.current?.abort()
    }
  }, [fetchOverview])

  // 仅当登录态 SSE 未在 1.5s 内回传上手任务快照时兜底拉取一次，避免首屏额外占槽
  useEffect(() => {
    const controller = new AbortController()
    const fallbackTimer = window.setTimeout(() => {
      if (onboardingHydratedRef.current) return
      fetch(`${API_BASE}/api/resumes/onboarding-tasks`, { cache: 'no-store', signal: controller.signal })
        .then((response) => (response.ok ? response.json() : null))
        .then((body) => {
          if (!controller.signal.aborted && !onboardingHydratedRef.current && body?.success && body.snapshot) {
            const snap = body.snapshot as OnboardingTasksSnapshot
            onboardingHydratedRef.current = true
            if (lastOnboardingRefreshSig.current === null) {
              lastOnboardingRefreshSig.current = computeOnboardingRefreshSig(snap)
            }
            applyOnboardingTasks(snap)
          }
        })
        .catch(() => {})
    }, 1500)
    return () => {
      window.clearTimeout(fallbackTimer)
      controller.abort()
    }
  }, [applyOnboardingTasks])

  // 订阅后端登录状态 SSE 流：应用启动后浏览器完成 Cookie 校验、或用户扫码登录后实时刷新首页状态与同步方向
  useEffect(() => {
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') return
    let hasConnectedOnce = false
    let queueVersion = -1
    let previousActiveTotal = 0
    const applyQueueSummary = (value: unknown) => {
      const summary = readAiQueueSummary(value)
      if (!summary || summary.version < queueVersion) return
      if (summary.activeTotal < previousActiveTotal) {
        setAiReportRefreshKey((key) => key + 1)
        void fetchOverviewRef.current(true)
      }
      queueVersion = summary.version
      previousActiveTotal = summary.activeTotal
      setAiQueueActiveTotal(summary.activeTotal)
    }
    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      onOpen: () => { queueVersion = -1 },
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            if (hasConnectedOnce) {
              void fetchOverviewRef.current(true)
              setExpectationSyncSeq((n) => n + 1)
            }
            hasConnectedOnce = true
            try {
              const payload = JSON.parse(event.data)
              if (Array.isArray(payload.syncingPlatforms)) {
                setSyncingPlatforms(
                  Array.from(new Set(payload.syncingPlatforms.map((p: unknown) => normalizePlatformId(String(p)))))
                )
              }
              if (payload.onboardingTasks && typeof payload.onboardingTasks === 'object') {
                const snap = payload.onboardingTasks as OnboardingTasksSnapshot
                onboardingHydratedRef.current = true
                if (lastOnboardingRefreshSig.current === null) {
                  lastOnboardingRefreshSig.current = computeOnboardingRefreshSig(snap)
                }
                applyOnboardingTasks(snap)
              }
              applyQueueSummary(payload.aiQueue)
              setLiveLoginState({
                boss: {
                  isLoggedIn: Boolean(payload.bossLoggedIn),
                  checked: Boolean(payload.bossChecked ?? payload.bossLoggedIn),
                  savedSession: Boolean(payload.bossSavedSession),
                },
                liepin: {
                  isLoggedIn: Boolean(payload.liepinLoggedIn),
                  checked: Boolean(payload.liepinChecked ?? payload.liepinLoggedIn),
                  savedSession: Boolean(payload.liepinSavedSession),
                },
                '51job': {
                  isLoggedIn: Boolean(payload.job51LoggedIn),
                  checked: Boolean(payload.job51Checked ?? payload.job51LoggedIn),
                  savedSession: Boolean(payload.job51SavedSession),
                },
                zhilian: {
                  isLoggedIn: Boolean(payload.zhilianLoggedIn),
                  checked: Boolean(payload.zhilianChecked ?? payload.zhilianLoggedIn),
                  savedSession: Boolean(payload.zhilianSavedSession),
                },
                wpin: {
                  isLoggedIn: Boolean(payload.wpinLoggedIn),
                  checked: Boolean(payload.wpinChecked ?? payload.wpinLoggedIn),
                  savedSession: Boolean(payload.wpinSavedSession),
                },
                gxrc: {
                  isLoggedIn: Boolean(payload.gxrcLoggedIn),
                  checked: Boolean(payload.gxrcChecked ?? payload.gxrcLoggedIn),
                  savedSession: Boolean(payload.gxrcSavedSession),
                },
              })
            } catch {}
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const payload = JSON.parse(event.data)
              if (payload?.platform) {
                const logged = Boolean(payload.isLoggedIn)
                setLiveLoginState((prev) => ({
                  ...prev,
                  [String(payload.platform)]: {
                    isLoggedIn: logged,
                    checked: true,
                    savedSession: logged ? false : Boolean(payload.savedSession),
                  },
                }))
              }
            } catch {}
          },
        },
        {
          name: 'expectations-syncing',
          handler: (event) => {
            try {
              const payload = JSON.parse(event.data)
              if (!payload?.platform) return
              const pid = normalizePlatformId(String(payload.platform))
              setSyncingPlatforms((prev) =>
                payload.syncing
                  ? prev.includes(pid) ? prev : [...prev, pid]
                  : prev.filter((item) => item !== pid)
              )
            } catch {}
          },
        },
        {
          name: 'expectations-synced',
          handler: (event) => {
            try {
              const sync = JSON.parse(event.data)
              if (sync?.platform) {
                const pid = normalizePlatformId(String(sync.platform))
                setSyncingPlatforms((prev) => prev.filter((item) => item !== pid))
              }
              if (sync.status === 'SUCCESS' || sync.status === 'EMPTY') {
                void fetchOverviewRef.current(true)
                setExpectationSyncSeq((n) => n + 1)
              }
            } catch {}
          },
        },
        {
          name: 'onboarding-task-update',
          handler: (event) => {
            try {
              const snap = JSON.parse(event.data) as OnboardingTasksSnapshot
              if (!snap || typeof snap !== 'object') return
              onboardingHydratedRef.current = true
              applyOnboardingTasks(snap)
            } catch {}
          },
        },
        {
          name: 'ai-queue-summary',
          handler: (event) => {
            try {
              applyQueueSummary(JSON.parse(event.data))
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })
    return () => {
      client.close()
    }
  }, [applyOnboardingTasks])

  const overviewGeneratedAt = data?.generatedAt
  useEffect(() => {
    if (!onboardingHydratedRef.current) return
    const latest = onboardingTasks.latestResumeSync
    const smartFill = onboardingTasks.smartFill
    const sig = computeOnboardingRefreshSig(onboardingTasks)
    const resumeSaved = latest?.stage === 'SAVED_LOCAL' || latest?.stage === 'DONE'
    const smartFillDone = smartFill?.stage === 'DONE'
    const previousSig = lastOnboardingRefreshSig.current
    let needsRefresh = previousSig !== null && previousSig !== sig && (resumeSaved || smartFillDone)
    if (!initialOnboardingCompared.current && overviewGeneratedAt) {
      initialOnboardingCompared.current = true
      const generatedAt = Date.parse(overviewGeneratedAt)
      needsRefresh ||= (resumeSaved && latest.updatedAt > generatedAt) || (smartFillDone && smartFill.updatedAt > generatedAt)
    }
    lastOnboardingRefreshSig.current = sig
    if (needsRefresh) {
      initialOnboardingCompared.current = true
      void fetchOverviewRef.current(true)
      setExpectationSyncSeq((n) => n + 1)
    }
  }, [onboardingTasks, overviewGeneratedAt])

  const runningPlatforms = useMemo(
    () => (data?.platforms || []).filter((p) => p.isRunning),
    [data?.platforms]
  )
  const anyRunning = runningPlatforms.length > 0

  // 首个总览响应返回后再按节奏轮询轻量监控态，避免首屏 T=0ms 与 /api/overview/summary 抢占连接槽
  useEffect(() => {
    if (loading) return
    let disposed = false
    let pending = false
    const readStatus = async () => {
      if (document.hidden || pending) return
      pending = true
      try {
        const res = await fetch(`${API_BASE}/api/overview/monitor-status`, { cache: 'no-store' })
        if (!res.ok || disposed) return
        const body: { platforms?: Record<string, PlatformMonitorStatus> } = await res.json()
        if (disposed || !body.platforms) return
        const signature = allMonitorStatusSignature(body.platforms)
        if (lastMonitorStatus.current === undefined) {
          lastMonitorStatus.current = signature
        } else if (signature !== lastMonitorStatus.current) {
          await fetchOverviewRef.current(true, signature)
        }
      } catch {
        // A later poll reconciles the current task state.
      } finally {
        pending = false
      }
    }
    const timer = setInterval(readStatus, anyRunning ? 2500 : 6000)
    document.addEventListener("visibilitychange", readStatus)
    return () => {
      disposed = true
      clearInterval(timer)
      document.removeEventListener("visibilitychange", readStatus)
    }
  }, [anyRunning, loading])

  const allPriorityItems = useMemo(() => data?.priorityItems ?? [], [data?.priorityItems])

  // 跨平台来源列表（按固定平台顺序展示，有 >= 2 个平台产出优先岗时才显示筛选胶囊，不冗余）
  const availablePriorityPlatforms = useMemo(() => {
    const map = new Map<string, string>()
    for (const item of allPriorityItems) {
      if (!map.has(item.platform)) map.set(item.platform, item.platformLabel)
    }
    return Array.from(map.entries()).sort(
      ([a], [b]) => PLATFORM_ORDER[normalizePlatformId(a)] - PLATFORM_ORDER[normalizePlatformId(b)]
    )
  }, [allPriorityItems])

  const visiblePriorityItems = useMemo(() => {
    if (platformFilter === 'ALL') return allPriorityItems
    return allPriorityItems.filter((it) => it.platform === platformFilter)
  }, [allPriorityItems, platformFilter])

  const drawerIndex = useMemo(
    () =>
      drawerTarget == null
        ? -1
        : visiblePriorityItems.findIndex(
            (it) => normalizePlatformId(it.platform) === drawerTarget.platform && it.job.id === drawerTarget.jobId
          ),
    [drawerTarget, visiblePriorityItems]
  )
  const drawerItem = drawerIndex >= 0 ? visiblePriorityItems[drawerIndex] : null
  const drawerJob = drawerItem?.job ?? null
  const drawerPlatform: PlatformId = drawerItem ? normalizePlatformId(drawerItem.platform) : 'boss'

  const prefHint: UserPreferenceHint = useMemo(() => {
    const p = data?.profileSummary
    return {
      homeCity: p?.homeCity ?? null,
      expectedSalaryMinK: p?.expectedSalaryMinK ?? null,
      expectedSalaryMaxK: p?.expectedSalaryMaxK ?? null,
      coreSkills: p?.coreSkills ?? [],
      bonusSkills: p?.bonusSkills ?? [],
      preferredDistricts: p?.preferredDistricts ?? [],
      dimensionWeights: p?.dimensionStars ?? p?.dimensionWeights ?? {},
    }
  }, [data?.profileSummary])

  const handlePlatformAction = async (
    platform: PlatformSummary,
    action: 'login' | 'scan' | 'stop',
    forcePureCollect = false,
    scanTrackIds?: number[]
  ) => {
    const desc = getPlatformDescriptor(platform.code)
    const loginModalToken = action === 'login' ? createRemoteBrowserRequestToken(`${desc.apiPrefix}-home-login`) : undefined
    try {
      setBusyPlatform(platform.code)
      setActionNotice(null)
      // SERVER 模式下点击首页卡片或新手引导的「去登录」时，立即唤起容器远程浏览器画布（桌面端/开发态为安全空操作）
      if (action === 'login') {
        requestOpenRemoteBrowser({
          token: loginModalToken,
          title: `${desc.displayName} 远程扫码登录`,
          reason: `正在容器内置浏览器中打开 ${desc.displayName} 登录页，请在下方画布完成扫码或滑块验证，登录完成后直接关闭弹窗即可。`,
        })
      }
      const endpoint =
        action === 'login'
          ? `${API_BASE}/api/${desc.apiPrefix}/login`
          : action === 'scan'
          ? `${API_BASE}/api/${desc.apiPrefix}/monitor/scan-now`
          : `${API_BASE}/api/${desc.apiPrefix}/stop`
      const normalizedTrackIds = Array.isArray(scanTrackIds)
        ? Array.from(new Set(scanTrackIds.filter((id) => Number.isFinite(id) && id > 0)))
        : []
      const trackScopePayload =
        normalizedTrackIds.length > 1
          ? { trackIds: normalizedTrackIds }
          : normalizedTrackIds.length === 1
          ? { trackId: normalizedTrackIds[0] }
          : {}
      const scanOptions =
        action !== 'scan'
          ? null
          : desc.platform === 'boss'
          ? {
              ...(forcePureCollect ? { forcePureCollect: true } : {}),
              ...trackScopePayload,
            }
          : {
              autoDeliver: !forcePureCollect && Boolean(platform.autoGreet),
              ...trackScopePayload,
            }
      const hasScanBody = scanOptions != null && Object.keys(scanOptions).length > 0
      const res = await fetch(endpoint, {
        method: 'POST',
        headers: hasScanBody ? { 'Content-Type': 'application/json' } : undefined,
        body: hasScanBody ? JSON.stringify(scanOptions) : undefined,
      })
      const body = await res.json().catch(() => ({}))
      const isCancelled = Boolean(body.cancelled)
      const isOk = res.ok && Boolean(body.success ?? !forcePureCollect)
      if (action === 'login' && (!isOk || isCancelled || Boolean(body.alreadyLoggedIn))) {
        requestCloseRemoteBrowser(loginModalToken)
      }
      setActionNotice({
        success: isOk,
        tone: isCancelled ? 'info' : isOk ? 'success' : 'error',
        text:
          body.message ||
          (action === 'login'
            ? `已打开 ${desc.displayName} 登录窗口，请扫码登录后刷新`
            : action === 'scan'
            ? `已启动 ${desc.displayName} 增量快扫，完成后将自动更新清单`
            : `已向 ${desc.displayName} 发送停止信号`),
      })
      await fetchOverview(true)
      return isOk && !isCancelled
    } catch {
      if (action === 'login') {
        requestCloseRemoteBrowser(loginModalToken)
      }
      setActionNotice({ success: false, text: `${desc.displayName} 操作失败，请检查后端服务状态` })
      return false
    } finally {
      setBusyPlatform(null)
    }
  }

  // 按需订阅 Phase 3 AI 分析队列明细流：仅在存在运行中任务、打开岗位抽屉或本页发起分析时连接，避免闲置首屏常占 HTTP/1.1 槽位
  const shouldSubscribeAiStream = aiQueueActiveTotal > 0 || drawerTarget != null || aiStreamArmed
  useEffect(() => {
    if (!shouldSubscribeAiStream) return
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') return
    const client = createSSEWithBackoff(`${API_BASE}/api/queue-center/stream`, {
      listeners: [
        {
          name: 'ai-snapshot',
          handler: (event) => {
            try {
              const payload = JSON.parse(event.data)
              if (Array.isArray(payload.tasks)) setAiTasks(mergeAnalysisTasks([], payload.tasks, 0))
            } catch {}
          },
        },
        {
          name: 'task-update',
          handler: (event) => {
            try {
              const payload = JSON.parse(event.data)
              const updated: AnalysisTask | undefined = payload.task
              if (updated) {
                setAiTasks((prev) => mergeAnalysisTasks(prev, [updated], 0))
                if (updated.status === 'DONE') {
                  setAiReportRefreshKey((k) => k + 1)
                  void fetchOverviewRef.current(true)
                }
              }
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })
    return () => client.close()
  }, [shouldSubscribeAiStream])

  const activeAiTaskByKey = useMemo(() => {
    const map = new Map<string, AnalysisTask>()
    for (const t of aiTasks) {
      if (
        t.sourceRowId != null &&
        isActiveAnalysisTask(t)
      ) {
        const key = `${normalizePlatformId(t.platform)}:${jobTrackKey(t.sourceRowId, t.trackId)}`
        if (!map.has(key)) {
          map.set(key, t)
        }
      }
    }
    return map
  }, [aiTasks])

  const [greetingModalJob, setGreetingModalJob] = useState<GreetingTargetJob | null>(null)
  const [greetingModalTrackId, setGreetingModalTrackId] = useState<number | null>(null)
  const [greetingModalDraft, setGreetingModalDraft] = useState('')
  const [singleDeliverTarget, setSingleDeliverTarget] = useState<{
    platform: PlatformId
    job: SingleDeliverTargetJob
  } | null>(null)
  const [singleDeliverError, setSingleDeliverError] = useState<SingleDeliverFailure | null>(null)

  const executeDeliverSingle = async (
    job: GreetingTargetJob,
    options?: Partial<GreetingDeliveryOptions>
  ) => {
    if (deliveringKey != null) return '已有发送请求正在处理'
    if (!options?.expectedResume) return '简历预览尚未就绪，请稍候重试'
    const started = await startBossDeliver(job, {
      customGreeting: options.customGreeting ?? '',
      sendImgResume: Boolean(options.sendImgResume),
      allowRepeatChat: Boolean(options.allowRepeatChat),
      resumeId: options.resumeId ?? null,
      trackId: options.trackId ?? null,
      expectedResume: options.expectedResume,
    })
    if (started.accepted) {
      setGreetingModalJob(null)
      return null
    }
    return started.error || '已有发送请求正在处理'
  }

  const executeNonBossDeliverSingle = async (platform: PlatformId, job: SingleDeliverTargetJob) => {
    if (deliveringKey != null) return
    setSingleDeliverError(null)
    const started = await startPlatformDeliver(platform, job)
    if (started.accepted) {
      setSingleDeliverTarget(null)
      setSingleDeliverError(null)
    } else {
      setSingleDeliverError({
        text: started.error || '已有发送请求正在处理',
        unconfirmed: false,
      })
    }
  }

  useEffect(() => {
    const onDeliverFinished = () => {
      void fetchOverviewRef.current(true)
    }
    window.addEventListener(SINGLE_DELIVER_FINISHED_EVENT, onDeliverFinished)
    return () => window.removeEventListener(SINGLE_DELIVER_FINISHED_EVENT, onDeliverFinished)
  }, [])

  const handleDeliverSingle = async (job: BossJob, platform: PlatformId, customGreeting?: string, explicitTrackId?: number | null) => {
    const norm = normalizePlatformId(platform)
    if (deliveringKey != null || isBgJobSending(norm, job.id)) return
    const desc = getPlatformDescriptor(norm)
    if (!desc.supportsSingleDeliver) {
      if (job.jobUrl) {
        void openInControlledBrowser(job.jobUrl, norm)
      } else {
        setActionNotice({ success: false, text: `该${desc.shortLabel}岗位暂无原页链接，请打开详情核对` })
      }
      return
    }
    if (norm === 'boss') {
      setGreetingModalTrackId(explicitTrackId ?? selectedTrackId ?? job.bestTrackId ?? null)
      setGreetingModalDraft(customGreeting?.trim() || '')
      setGreetingModalJob(job)
    } else {
      setSingleDeliverError(null)
      setSingleDeliverTarget({ platform: norm, job: { ...job, trackId: explicitTrackId ?? selectedTrackId ?? job.bestTrackId ?? null } })
    }
  }

  const handleMarkDeliveredManual = async (job: BossJob, platform: PlatformId) => {
    if (deliveringKey != null) return
    const norm = normalizePlatformId(platform)
    const desc = getPlatformDescriptor(norm)
    try {
      setDeliveringKey(`${norm}:${job.id}`)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${norm}/jobs/${job.id}/mark-delivered`, { method: 'POST' })
      const body = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && body.success)
      setActionNotice({
        success: ok,
        text: body.message || (ok ? `已标记为「${desc.deliverDoneLabel}」并加入投后追踪` : '标记已投递失败'),
      })
      if (ok) await fetchOverview(true)
    } catch {
      setActionNotice({ success: false, text: '标记已投递失败，请检查后端连接' })
    } finally {
      setDeliveringKey(null)
    }
  }

  const handleUnmarkDeliveredManual = async (job: BossJob, platform: PlatformId) => {
    if (deliveringKey != null) return
    const norm = normalizePlatformId(platform)
    const desc = getPlatformDescriptor(norm)
    try {
      setDeliveringKey(`${norm}:${job.id}`)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${norm}/jobs/${job.id}/unmark-delivered`, { method: 'POST' })
      const body = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && body.success)
      setActionNotice({
        success: ok,
        text: body.message || (ok ? `已撤销「${desc.deliverDoneLabel}」标记并恢复为未投递` : '撤销标记失败'),
      })
      if (ok) await fetchOverview(true)
    } catch {
      setActionNotice({ success: false, text: '撤销标记失败，请检查后端连接' })
    } finally {
      setDeliveringKey(null)
    }
  }

  const handleToggleIgnoreJob = async (job: BossJob, platform: PlatformId) => {
    if (updatingObsKey != null) return
    const norm = normalizePlatformId(platform)
    const nextStatus = job.userIgnored || job.observationStatus === 'IGNORED' ? 'ACTIVE' : 'IGNORED'
    try {
      setUpdatingObsKey(`${norm}:${job.id}`)
      const res = await fetch(`${API_BASE}/api/scoring/${norm}/jobs/${job.id}/observation-status`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ status: nextStatus }),
      })
      const body = await res.json().catch(() => ({}))
      if (body.success) {
        setActionNotice({
          success: true,
          text: nextStatus === 'IGNORED' ? `已忽略「${job.jobName}」` : `已恢复「${job.jobName}」`,
        })
        if (nextStatus === 'IGNORED') {
          emitJobFeedbackPrompt({
            platform: norm,
            jobId: job.id,
            trackId: selectedTrackId ?? null,
            actionType: 'IGNORE',
            jobName: job.jobName,
            companyName: job.companyName,
          })
        }
        if (nextStatus === 'IGNORED' && drawerTarget?.platform === norm && drawerTarget?.jobId === job.id) {
          setDrawerTarget(null)
        }
        await fetchOverview(true)
      }
    } catch {
      setActionNotice({ success: false, text: '更新岗位状态失败' })
    } finally {
      setUpdatingObsKey(null)
    }
  }

  const handleMarkJobClosed = async (job: BossJob, platform: PlatformId) => {
    if (updatingObsKey != null) return
    const norm = normalizePlatformId(platform)
    if (job.platformClosed || job.observationStatus === 'CLOSED_CONFIRMED') return
    try {
      setUpdatingObsKey(`${norm}:${job.id}`)
      const res = await fetch(`${API_BASE}/api/scoring/${norm}/jobs/${job.id}/observation-status`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ status: 'CLOSED_CONFIRMED' }),
      })
      const body = await res.json().catch(() => ({}))
      if (body.success) {
        setActionNotice({
          success: true,
          text: `已将「${job.jobName}」标记为已停招并归档`,
        })
        if (drawerTarget?.platform === norm && drawerTarget?.jobId === job.id) {
          setDrawerTarget(null)
        }
        await fetchOverview(true)
      }
    } catch {
      setActionNotice({ success: false, text: '更新停招状态失败' })
    } finally {
      setUpdatingObsKey(null)
    }
  }

  const handleQuickBlacklistCompany = async (companyName?: string) => {
    const name = (companyName || '').trim()
    if (!name || blacklistingCompany) return
    try {
      setBlacklistingCompany(name)
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ type: 'company', value: name }),
      })
      if (res.ok) {
        setActionNotice({ success: true, text: `已将「${name}」加入公司黑名单`, privacyText: '已加入公司黑名单' })
        emitJobFeedbackPrompt({
          platform: drawerTarget?.platform || 'boss',
          jobId: drawerTarget?.jobId ?? null,
          trackId: selectedTrackId ?? null,
          actionType: 'BLACKLIST_COMPANY',
          companyName: name,
        })
        setDrawerTarget(null)
        await fetchOverview(true)
      }
    } catch {
      setActionNotice({ success: false, text: '拉黑公司失败' })
    } finally {
      setBlacklistingCompany(null)
    }
  }

  const handleQueueAiDeep = async (jobs: BossJob[], forceRefreshCompany = false, platform: PlatformId = 'boss', explicitTrackId?: number | null) => {
    if (jobs.length === 0) return
    const norm = normalizePlatformId(platform)
    setAiStreamArmed(true)
    try {
      const body = await enqueueAnalysisGroups(norm, jobs, explicitTrackId ?? selectedTrackId, forceRefreshCompany)
      setActionNotice({
        success: Boolean(body.success),
        text: body.message || (body.success ? `已将「${jobs[0]?.jobName || '该岗位'}」加入 AI 深度分析队列` : '提交 AI 分析失败'),
      })
    } catch {
      setActionNotice({ success: false, text: '提交 AI 深度分析失败，请确认后端服务已启动' })
    }
  }

  const profile = data?.profileSummary
  const kpi = data?.funnelKpi
  const pulse = data?.marketPulse
  const platforms = useMemo(() => {
    const raw = data?.platforms ?? []
    return raw
      .map((pf) => {
        const live = liveLoginState[pf.code]
        if (!live || (!live.checked && pf.loginChecked)) return pf
        return {
          ...pf,
          isLoggedIn: live.isLoggedIn,
          loginChecked: live.checked || Boolean(pf.loginChecked),
          savedSession: live.isLoggedIn ? false : Boolean(live.savedSession ?? pf.savedSession),
        }
      })
      .sort((a, b) => PLATFORM_ORDER[normalizePlatformId(a.code)] - PLATFORM_ORDER[normalizePlatformId(b.code)])
  }, [data?.platforms, liveLoginState])
  const liveLoggedInCount = useMemo(
    () => platforms.filter((p) => p.requiresLogin !== false && p.isLoggedIn).length,
    [platforms]
  )
  const savedSessionCount = useMemo(
    () => platforms.filter((p) => !p.isLoggedIn && p.savedSession).length,
    [platforms]
  )
  const anyPrimaryLoginChecking = useMemo(
    () => platforms.some((p) => p.scoringEnabled && !p.isLoggedIn && p.loginChecked === false),
    [platforms]
  )
  const alerts = data?.alerts ?? []
  const recentRuns = data?.recentRuns ?? []

  const greetLimit = Math.max(1, kpi?.dailyGreetLimit ?? 30)
  const todayGreet = kpi?.todayDeliveredCount ?? 0
  const greetPct = Math.min(100, Math.round((todayGreet / greetLimit) * 100))

  const salaryStatus = useMemo(() => {
    const med = pulse?.salaryMedianK
    const minK = pulse?.expectedSalaryMinK
    const maxK = pulse?.expectedSalaryMaxK
    if (med == null || minK == null || maxK == null) return null
    if (med > maxK) return { label: '高于期望', cls: 'bg-primary/12 text-primary' }
    if (med >= minK) {
      return {
        label: privacyMode ? '落入期望 (**–**K)' : `落入期望 (${minK}-${maxK}K)`,
        cls: 'bg-slate-100 dark:bg-white/10 text-foreground/80',
      }
    }
    return {
      label: privacyMode ? '低于期望 (**K)' : `低于期望 (${minK}K)`,
      cls: 'bg-amber-500/15 text-amber-800 dark:text-amber-300',
    }
  }, [pulse, privacyMode])

  const primaryHref = useMemo(() => {
    if (platforms.length === 0) return '/boss'
    const sorted = [...platforms].sort(
      (a, b) => (b.activeJobs - a.activeJobs) || (b.totalJobs - a.totalJobs)
    )
    if ((sorted[0]?.activeJobs ?? 0) > 0 || (sorted[0]?.totalJobs ?? 0) > 0) {
      return sorted[0].href
    }
    return platforms.find((p) => p.scoringEnabled)?.href || '/boss'
  }, [platforms])

  const globalActiveTotal = kpi?.globalActiveTotalCount ?? (selectedTrackId == null ? kpi?.activeTotalCount : undefined)
  const isColdStartEmpty = !loading && data != null && globalActiveTotal === 0
  const showFocusWizard =
    isColdStartEmpty && (wizardOpenOverride !== null ? wizardOpenOverride : !wizardDismissedInSession)
  const showModalWizard = !isColdStartEmpty && wizardOpenOverride === true
  const showOnboardingWizard = showFocusWizard || showModalWizard
  const showSkippedColdStartStrip = isColdStartEmpty && !showFocusWizard

  const handleToggleWizard = () => {
    const next = !showOnboardingWizard
    setWizardOpenOverride(next)
    if (!next) {
      setWizardStepRequest(null)
      setWizardDismissedInSession(true)
      try {
        window.sessionStorage.setItem('zeqi_onboarding_wizard_dismissed', '1')
      } catch {}
    }
  }

  const handleOpenWizardAtStep = (request: WizardStepRequest) => {
    setWizardStep(request.step)
    setWizardStepRequest(request)
    setWizardOpenOverride(true)
  }

  const runningResumeSyncs = useMemo(
    () => getRunningResumeSyncTasks(onboardingTasks),
    [onboardingTasks]
  )
  const smartFillTask = onboardingTasks.smartFill
  const latestResumeSync = onboardingTasks.latestResumeSync
  const pendingSmartFillTrackIds = getPendingSmartFillTrackIds(smartFillTask?.result)
  const pendingSmartFillConfirmCount = pendingSmartFillTrackIds.length
  const smartFillBannerKey = smartFillTask
    ? `${smartFillTask.taskId}:${smartFillTask.version ?? smartFillTask.updatedAt}`
    : null

  const handleDismissOnboardingBanner = async (kind: 'resume' | 'smartFill', platform?: string) => {
    if (kind === 'smartFill' && pendingSmartFillConfirmCount > 0) {
      setHiddenSmartFillBanner(smartFillBannerKey)
      return
    }
    try {
      const res = await fetch(`${API_BASE}/api/resumes/onboarding-tasks/dismiss`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ kind, platform }),
      })
      const body = await res.json().catch(() => ({}))
      if (res.ok && body.success && body.snapshot) {
        applyOnboardingTasks(body.snapshot as OnboardingTasksSnapshot)
      }
    } catch {
      // ignore
    }
  }

  return (
    <div className="space-y-4">
      {/* 1. 极简顶部欢迎条（宋瓷天青下点缀淡墨青绿远山飞燕水墨画，大肥鱼下点缀海浪小鲸鱼与大白饭彩蛋） */}
      <div className="relative rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] px-5 py-3.5 shadow-[0_1px_2px_rgba(15,23,42,0.06),0_4px_12px_rgba(15,23,42,0.03)] dark:shadow-[0_2px_8px_rgba(0,0,0,0.35)]">
        {mounted && (theme || 'celadon') === 'celadon' && (
          <div className="celadon-only pointer-events-none select-none absolute inset-0 overflow-hidden rounded-2xl" aria-hidden="true">
            <img
              src="/celadon-banner.png"
              alt=""
              loading="lazy"
              className="hidden md:block absolute right-40 bottom-0 h-full w-auto max-w-[280px] object-contain object-bottom opacity-90 [mask-image:linear-gradient(to_right,transparent_0%,black_14%,black_90%,transparent_100%)]"
            />
          </div>
        )}
        {mounted && theme === 'whale' && (
          <div className="whale-only pointer-events-none select-none absolute inset-0 overflow-hidden rounded-2xl" aria-hidden="true">
            <WhaleBannerArt className="hidden md:block absolute right-36 bottom-0 h-full w-auto max-w-[300px] opacity-95 [mask-image:linear-gradient(to_right,transparent_0%,black_14%,black_92%,transparent_100%)]" />
          </div>
        )}
        <div className="relative z-10 flex flex-wrap items-center justify-between gap-3">
          <div className="min-w-0 flex flex-wrap items-center gap-x-3 gap-y-1.5">
            <h1 className="celadon-serif text-lg font-bold tracking-wide text-foreground">
              {greeting}，择栖总览
            </h1>
            {profile?.configured && (
              <div className="flex flex-wrap items-center gap-1.5 text-xs text-muted-foreground">
                {profile.homeCity && (
                  <span className="inline-flex items-center gap-1 rounded-md bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-foreground font-medium">
                    <MapPin className="h-3 w-3 text-primary" />
                    {profile.homeCity}
                  </span>
                )}
                {profile.targetRoles.length > 0 && (
                  <span className="rounded-md bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-foreground font-medium">
                    {profile.targetRoles.slice(0, 3).join(' / ')}
                  </span>
                )}
                {(profile.expectedSalaryMinK != null || profile.expectedSalaryMaxK != null) && (
                  <span className="rounded-md bg-primary/10 px-2 py-0.5 text-primary font-medium tabular-nums">
                    {privacyMode ? '期望 **–**K' : `期望 ${profile.expectedSalaryMinK ?? '?'}–${profile.expectedSalaryMaxK ?? '?'}K`}
                  </span>
                )}
              </div>
            )}
          </div>

          <div className="flex items-center gap-2 shrink-0">
            <Button
              type="button"
              size="sm"
              variant={showOnboardingWizard ? 'default' : 'outline'}
              onClick={handleToggleWizard}
              className={`h-8 rounded-full px-3.5 text-xs ${
                showOnboardingWizard
                  ? 'bg-teal-600 hover:bg-teal-700 text-white'
                  : 'border-teal-500/40 text-teal-800 dark:text-teal-200 hover:bg-teal-500/10'
              }`}
            >
              <Sparkles className="mr-1.5 h-3.5 w-3.5" />
              {showOnboardingWizard ? '收起向导' : '上手向导'}
            </Button>
            <Tooltip content="刷新总览">
              <Button
                type="button"
                size="sm"
                variant="ghost"
                disabled={refreshing}
                onClick={() => fetchOverview(false, undefined, true)}
                aria-label="刷新总览"
                className="h-8 w-8 rounded-full p-0"
              >
                <RefreshCw className={`h-4 w-4 ${refreshing ? 'animate-spin' : ''}`} />
              </Button>
            </Tooltip>
          </div>
        </div>

        {/* 仅当有运行中任务时浮现实时进度 */}
        {runningPlatforms.map((rp) => (
          <div
            key={rp.code}
            className="mt-2.5 flex flex-wrap items-center justify-between gap-2 rounded-xl border border-teal-500/30 bg-teal-500/10 px-3 py-1.5 text-xs text-teal-900 dark:text-teal-200"
          >
            <div className="flex items-center gap-2 min-w-0">
              <span className="h-2 w-2 rounded-full bg-teal-500 animate-ping shrink-0" />
              <span className="font-semibold shrink-0">{rp.name} 运行中</span>
              <span className="truncate opacity-85">
                {rp.currentProgressMessage || '正在同步最新在招岗位...'}
              </span>
            </div>
            <div className="flex items-center gap-2 shrink-0 tabular-nums">
              {rp.currentProgressCurrent != null && rp.currentProgressTotal != null && (
                <span>{rp.currentProgressCurrent}/{rp.currentProgressTotal}</span>
              )}
              <span>{formatDuration(rp.runningSeconds)}</span>
            </div>
          </div>
        ))}

        {/* 登录后后台自动同步自选方向时显示过渡态 */}
        {taskCenter && (taskCenter.pendingCount.needsAction > 0 || taskCenter.pendingCount.runningTasks > 0) && (
        <Link href="/queues" className="flex flex-wrap items-center justify-between gap-2 rounded-xl border bg-card px-4 py-3 text-sm hover:border-primary/40">
          <span className="font-medium">后台任务 · {taskCenter.pendingCount.runningTasks} 项运行中</span>
          <span className="text-primary">{taskCenter.pendingCount.needsAction ? taskCenter.pendingCount.needsAction + ' 项需要处理' : '查看进度'} →</span>
        </Link>
      )}
      {syncingPlatforms.length > 0 && (
          <div
            role="status"
            aria-live="polite"
            className="mt-2.5 flex items-center gap-2 rounded-xl border border-[#00BEBD]/35 bg-[#00BEBD]/[0.07] px-3 py-1.5 text-xs text-teal-900 dark:text-teal-200"
          >
            <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
            <span>
              正在同步 {syncingPlatforms.map((p) => getPlatformDescriptor(p).displayName).join('、')} 的平台自选方向，完成后总览与方向列表将自动刷新…
            </span>
          </div>
        )}

        {/* 收起向导后仍在后台运行的简历同步 / AI 方向分析进度条 */}
        {!showOnboardingWizard && (runningResumeSyncs.length > 0 || smartFillTask?.running) && (
          <div
            role="status"
            aria-live="polite"
            className="mt-2.5 flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[#00BEBD]/40 bg-[#00BEBD]/[0.08] px-3 py-1.5 text-xs text-teal-900 dark:text-teal-200"
          >
            <div className="flex items-center gap-2 min-w-0">
              <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
              <span className="truncate privacy-mask-strong">
                {runningResumeSyncs.length > 0
                  ? `${getPlatformDescriptor(normalizePlatformId(runningResumeSyncs[0].platform)).displayName}在线简历 · ${formatResumeSyncStageShort(runningResumeSyncs[0].stage)} ${runningResumeSyncs[0].message}`
                  : smartFillTask?.message || '正在后台分析简历并填充求职方向…'}
              </span>
            </div>
            <button
              type="button"
              onClick={() => handleOpenWizardAtStep({ step: 3 })}
              className="font-semibold text-teal-700 dark:text-teal-300 hover:underline shrink-0 cursor-pointer"
            >
              查看进度 →
            </button>
          </div>
        )}

        {/* 收起向导后保留的简历分析完成 / 待确认结果入口 */}
        {!showOnboardingWizard && smartFillTask && !smartFillTask.running && smartFillBannerKey !== hiddenSmartFillBanner && (
          <div
            role="status"
            className={`mt-2.5 flex flex-wrap items-center justify-between gap-2 rounded-xl border px-3 py-1.5 text-xs ${
              smartFillTask.stage === 'FAILED'
                ? 'border-amber-500/35 bg-amber-500/10 text-amber-900 dark:text-amber-200'
                : pendingSmartFillConfirmCount > 0
                ? 'border-amber-400/40 bg-amber-500/10 text-amber-900 dark:text-amber-200'
                : 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
            }`}
          >
            <span className="inline-flex items-center gap-1.5 min-w-0">
              <Sparkles className="h-3.5 w-3.5 shrink-0" />
              <span className="truncate privacy-mask-strong">
                {smartFillTask.message}
                {smartFillTask.recalculatedCount && smartFillTask.recalculatedCount > 0
                  ? `（已重算 ${smartFillTask.recalculatedCount} 条岗位初筛分）`
                  : ''}
              </span>
            </span>
            <div className="flex items-center gap-2.5 shrink-0">
              <button
                type="button"
                onClick={() => handleOpenWizardAtStep({
                  step: 3,
                  resumeId: smartFillTask.result?.resumeId ?? smartFillTask.resumeId,
                  restoreTrackIds: pendingSmartFillTrackIds,
                })}
                className="font-semibold hover:underline cursor-pointer"
              >
                {pendingSmartFillConfirmCount > 0
                  ? `处理 ${pendingSmartFillConfirmCount} 个待确认 →`
                  : '查看结果 →'}
              </button>
              <button
                type="button"
                aria-label={pendingSmartFillConfirmCount > 0 ? '稍后处理，先收起提示' : '关闭简历分析结果提示'}
                onClick={() => void handleDismissOnboardingBanner('smartFill')}
                className="opacity-65 hover:opacity-100 cursor-pointer"
              >
                ×
              </button>
            </div>
          </div>
        )}

        {!showOnboardingWizard &&
          runningResumeSyncs.length === 0 &&
          !smartFillTask?.running &&
          latestResumeSync &&
          !latestResumeSync.running &&
          !(smartFillTask?.stage === 'DONE' && smartFillTask.resumeId && smartFillTask.resumeId === latestResumeSync.resumeId) && (
            <div
              role="status"
              className={`mt-2.5 flex flex-wrap items-center justify-between gap-2 rounded-xl border px-3 py-1.5 text-xs ${
                latestResumeSync.stage === 'DONE'
                  ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-amber-500/35 bg-amber-500/10 text-amber-900 dark:text-amber-200'
              }`}
            >
              <span className="inline-flex items-center gap-1.5 min-w-0">
                <Sparkles className="h-3.5 w-3.5 shrink-0" />
                <span className="truncate privacy-mask-strong">
                  {getPlatformDescriptor(normalizePlatformId(latestResumeSync.platform)).displayName}：{latestResumeSync.message}
                </span>
              </span>
              <div className="flex items-center gap-2.5 shrink-0">
                {latestResumeSync.stage === 'REVIEW_REQUIRED' ? (
                  <Link href={`/resumes?review=${encodeURIComponent(normalizePlatformId(latestResumeSync.platform))}`} className="font-semibold hover:underline">核对简历变化 →</Link>
                ) : (
                  <button
                    type="button"
                    onClick={() => handleOpenWizardAtStep({ step: 3, resumeId: latestResumeSync.resumeId })}
                    className="font-semibold hover:underline cursor-pointer"
                  >
                    {latestResumeSync.stage === 'DONE' ? '查看结果 / 填充方向 →' : '回向导重试 →'}
                  </button>
                )}
                <button
                  type="button"
                  aria-label="关闭简历同步结果提示"
                  onClick={() => void handleDismissOnboardingBanner('resume', latestResumeSync.platform)}
                  className="opacity-65 hover:opacity-100 cursor-pointer"
                >
                  ×
                </button>
              </div>
            </div>
          )}

        {/* 仅当真正缺失核心配置或触发风控时显示精简 1 行提示，平时零占位 */}
        {alerts.length > 0 && (
          <div className="mt-2.5 space-y-1.5">
            {alerts.map((al, idx) => (
              <div
                key={idx}
                className={`flex flex-wrap items-center justify-between gap-2 rounded-lg border px-3 py-1.5 text-xs ${
                  al.level === 'error'
                    ? 'border-rose-500/35 bg-rose-500/10 text-rose-800 dark:text-rose-200'
                    : al.level === 'warn'
                    ? 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
                    : 'border-blue-500/25 bg-blue-500/8 text-blue-800 dark:text-blue-200'
                }`}
              >
                <span className="inline-flex items-center gap-1.5 min-w-0">
                  <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
                  <span className="truncate">{al.text}</span>
                </span>
                <Link href={al.actionHref} prefetch={false} className="font-semibold hover:underline shrink-0">
                  {al.actionLabel} →
                </Link>
              </div>
            ))}
          </div>
        )}

        {actionNotice && (
          <div
            className={`mt-2.5 flex items-center justify-between gap-2 rounded-lg border px-3 py-1.5 text-xs ${
              actionNotice.tone === 'info'
                ? 'border-amber-500/35 bg-amber-500/10 text-amber-900 dark:text-amber-200'
                : actionNotice.success
                ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
                : 'border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300'
            }`}
          >
            <span>{privacyMode ? actionNotice.privacyText ?? actionNotice.text : actionNotice.text}</span>
            <button type="button" onClick={() => setActionNotice(null)} className="opacity-70 hover:opacity-100">
              ×
            </button>
          </div>
        )}
      </div>

      {/* 1.2 形态 A/B 快速上手向导（0 岗新用户专注首屏 / 已有岗位老用户居中弹框） */}
      {showOnboardingWizard && (
        <OnboardingWizardCard
          mode={showFocusWizard ? 'focus' : 'modal'}
          platforms={platforms.map((p) => ({
            code: p.code,
            name: p.name,
            href: p.href,
            isLoggedIn: p.isLoggedIn,
            savedSession: p.savedSession,
            isRunning: p.isRunning,
            supportsQuickScan: p.supportsQuickScan,
            supportsLoginTrigger: p.supportsLoginTrigger,
          }))}
          tracks={data?.tracks ?? []}
          busyPlatform={busyPlatform}
          syncingPlatforms={syncingPlatforms}
          syncCompletedSeq={expectationSyncSeq}
          initialStep={wizardStep}
          stepRequest={wizardStepRequest}
          onStepChange={setWizardStep}
          onboardingTasks={onboardingTasks}
          onOnboardingTasksChange={applyOnboardingTasks}
          defaultHomeCity={profile?.homeCity}
          defaultSalaryMinK={profile?.expectedSalaryMinK}
          onLoginPlatform={async (code) => {
            const target = platforms.find((p) => p.code === code)
            if (target) await handlePlatformAction(target, 'login')
          }}
          onScanPlatform={async (code, trackIds) => {
            const target = platforms.find((p) => p.code === code)
            return target ? handlePlatformAction(target, 'scan', true, trackIds) : false
          }}
          onRefreshOverview={async () => {
            await fetchOverview(true)
          }}
          onClose={handleToggleWizard}
        />
      )}

      {/* 形态 C：0 岗用户点跳过向导后顶部保留极简 1 行进度引导条 */}
      {showSkippedColdStartStrip && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[#00BEBD]/30 bg-[#00BEBD]/[0.06] px-4 py-2 text-xs text-teal-900 dark:text-teal-200">
          <span className="inline-flex items-center gap-1.5">
            <Sparkles className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400 shrink-0" />
            <span>尚未采到首批在招岗位，随时可继续 5 步快速上手向导（配模型 / 同步在线简历 / 偏好问卷 / 一键开扫）。</span>
          </span>
          <button
            type="button"
            onClick={() => setWizardOpenOverride(true)}
            className="font-semibold text-teal-700 dark:text-teal-300 hover:underline shrink-0 cursor-pointer"
          >
            继续上手向导 →
          </button>
        </div>
      )}

      <TrackFilterBar
        tracks={data?.tracks ?? []}
        selectedTrackId={selectedTrackId}
        onSelect={setSelectedTrackId}
      />

      {!showFocusWizard && (
        <>
      {error && (
        <Card className="border-rose-500/30 bg-rose-500/5">
          <CardContent className="py-3.5 flex items-center justify-between gap-3 text-xs text-rose-700 dark:text-rose-300">
            <span>{error}</span>
            <Button size="sm" variant="outline" onClick={() => fetchOverview(false)}>
              重试
            </Button>
          </CardContent>
        </Card>
      )}

      {/* 2. 4 张极简跨平台汇总 KPI 卡（统一墨色大数，仅核心行动数用主题主色强调） */}
      <div className="grid grid-cols-2 lg:grid-cols-4 gap-3.5">
        <Link href={`${primaryHref}?tab=charts`} prefetch={false} className="group block">
          <Card className="h-full transition-all group-hover:border-primary/40 group-hover:shadow-sm">
            <CardContent className="p-4 space-y-1.5">
              <div className="text-xs font-medium text-muted-foreground">全平台有效在招</div>
              <div className="text-3xl font-bold tabular-nums text-foreground">
                {loading && !data ? '—' : kpi?.activeTotalCount ?? 0}
              </div>
              <div className="text-[11.5px] text-muted-foreground">
                近 7 天新发现 {kpi?.recent7dNewCount ?? 0} 岗
              </div>
            </CardContent>
          </Card>
        </Link>

        <Link href={`${primaryHref}?tab=jobs&grades=S,A&status=未投递`} prefetch={false} className="group block">
          <Card className="h-full transition-all group-hover:border-primary/40 group-hover:shadow-sm">
            <CardContent className="p-4 space-y-1.5">
              <div className="text-xs font-medium text-muted-foreground">待处理 S/A 优质岗</div>
              <div className="text-3xl font-bold tabular-nums text-primary">
                {loading && !data ? '—' : kpi?.pendingHighGradeCount ?? 0}
              </div>
              <div className="text-[11.5px] text-muted-foreground">
                其中活跃 HR {kpi?.pendingHighGradeActiveHrCount ?? 0} 岗
              </div>
            </CardContent>
          </Card>
        </Link>

        <Link href={`${primaryHref}?tab=jobs&status=已投递`} prefetch={false} className="group block">
          <Card className="h-full transition-all group-hover:border-primary/40 group-hover:shadow-sm">
            <CardContent className="p-4 space-y-1.5">
              <div className="text-xs font-medium text-muted-foreground">今日投递 / 沟通</div>
              <div className="flex items-baseline gap-1.5">
                <span className="text-3xl font-bold tabular-nums text-foreground">
                  {loading && !data ? '—' : todayGreet}
                </span>
                <span className="text-xs text-muted-foreground tabular-nums">/ {greetLimit}</span>
              </div>
              <div className="space-y-1">
                <div className="h-1 w-full rounded-full bg-slate-100 dark:bg-white/10 overflow-hidden">
                  <div
                    className="h-full rounded-full bg-primary transition-all"
                    style={{ width: `${greetPct}%` }}
                  />
                </div>
                <div className="text-[11px] text-muted-foreground">
                  累计已投 {kpi?.totalDeliveredCount ?? 0} 岗
                </div>
              </div>
            </CardContent>
          </Card>
        </Link>

        <Card className="h-full">
          <CardContent className="p-4 space-y-1.5">
            <div className="text-xs font-medium text-muted-foreground">平台接入概览</div>
            <div className="flex items-baseline gap-1.5">
              <span className="text-3xl font-bold tabular-nums text-foreground">
                {loading && !data ? '—' : kpi?.scoringEnabledPlatformCount ?? 1}
              </span>
              <span className="text-xs text-muted-foreground">/ {kpi?.totalPlatformCount ?? 4} 已接智能评分</span>
            </div>
            <div className="text-[11.5px] text-muted-foreground">
              {liveLoggedInCount === 0 && anyPrimaryLoginChecking
                ? '正在同步平台登录状态...'
                : liveLoggedInCount > 0 && savedSessionCount > 0
                ? `已在线 ${liveLoggedInCount} 个 · 已存凭证 ${savedSessionCount} 个`
                : liveLoggedInCount > 0
                ? `当前已登录 ${liveLoggedInCount} 个平台`
                : savedSessionCount > 0
                ? `已存凭证 ${savedSessionCount} 个平台（按需唤醒）`
                : '当前尚未登录招聘平台'}
            </div>
          </CardContent>
        </Card>
      </div>

      {/* 2.5 投递后求职漏斗速览（仅存在跟进记录时出现，平时零占位） */}
      {data?.applicationPipeline && data.applicationPipeline.totalTracked > 0 && (
        <Card className="celadon-corners">
          <CardContent className="p-3.5 space-y-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
              <div className="flex flex-wrap items-center gap-2">
                <Tooltip content="点击前往「面试与 Offer」管理全部投后跟进与情报">
                  <Link
                    href="/offers?tab=follow"
                    prefetch={false}
                    className="celadon-serif font-bold text-foreground hover:text-primary hover:underline underline-offset-2 transition-colors"
                  >
                    投后求职漏斗
                  </Link>
                </Tooltip>
                <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-[11px] font-medium tabular-nums text-foreground">
                  跟进中 {data.applicationPipeline.activeTotal}
                </span>
                <span className="rounded-full bg-slate-100/90 dark:bg-white/10 px-2 py-0.5 text-[11px] font-medium tabular-nums text-muted-foreground">
                  已沟通 {data.applicationPipeline.repliedCount}
                </span>
                <span className="rounded-full bg-primary/10 px-2 py-0.5 text-[11px] font-semibold tabular-nums text-primary">
                  约面/面试中 {data.applicationPipeline.interviewTotal}
                </span>
                {data.applicationPipeline.offerCount > 0 && (
                  <span className="celadon-seal-s rounded-full bg-emerald-500/15 px-2 py-0.5 text-[11px] font-semibold tabular-nums text-emerald-700 dark:text-emerald-300">
                    Offer {data.applicationPipeline.offerCount}
                  </span>
                )}
              </div>
            </div>

            {data.applicationPipeline.items.length > 0 && (
              <div
                className={`grid gap-2 ${
                  data.applicationPipeline.items.length === 1
                    ? 'grid-cols-1 sm:max-w-md'
                    : data.applicationPipeline.items.length === 2
                    ? 'grid-cols-1 sm:grid-cols-2'
                    : 'grid-cols-1 sm:grid-cols-2 lg:grid-cols-3'
                }`}
              >
                {data.applicationPipeline.items.slice(0, 6).map((item, idx) => {
                  const itemPlatform = normalizePlatformId(item.platform)
                  const itemPlatformDesc = getPlatformDescriptor(itemPlatform)
                  const itemBaseHref = item.platform ? itemPlatformDesc.routePath : primaryHref
                  return (
                  <Link
                    key={`${itemPlatform}-${item.sourceRowId ?? idx}`}
                    prefetch={false}
                    href={item.sourceRowId ? `${itemBaseHref}?tab=advisor&jobId=${item.sourceRowId}`
                      : item.id == null ? '/offers?tab=follow' : `/offers?tab=follow&trackerId=${item.id}`}
                    className="group rounded-xl border border-slate-200/85 dark:border-white/10 bg-slate-50/55 dark:bg-white/[0.03] px-3 py-2.5 flex items-center justify-between gap-2.5 hover:border-primary/40 hover:bg-white/90 dark:hover:bg-white/[0.06] transition-colors"
                  >
                    <div className="min-w-0 flex items-center gap-2.5 flex-1">
                      <PlatformBrandLogo
                        platform={itemPlatform}
                        description={itemPlatformDesc.displayName}
                        className="h-7 w-7 rounded-lg shrink-0"
                      />
                      <div className="min-w-0 space-y-0.5">
                        <div className="text-xs font-semibold text-foreground truncate group-hover:text-primary transition-colors">
                          {item.jobName || '未命名岗位'}
                        </div>
                        <div className="text-[11px] text-muted-foreground truncate">
                          {item.companyName || '未知公司'}
                          {item.salary ? ` · ${item.salary}` : ''}
                          {item.nextActionAt ? ` · ${item.nextActionAt}` : ''}
                        </div>
                      </div>
                    </div>
                    <div className="flex flex-col items-end gap-1 shrink-0">
                      <span
                        className={`rounded-full px-2 py-0.5 text-[10.5px] font-semibold ${
                          item.stage === 'OFFER'
                            ? 'celadon-seal-s bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                            : item.stage === 'INTERVIEW_SCHEDULED' || item.stage === 'INTERVIEWING'
                            ? 'bg-primary/12 text-primary'
                            : 'bg-slate-100 dark:bg-white/10 text-muted-foreground'
                        }`}
                      >
                        {item.stageLabel || item.stage}
                        {item.interviewRound ? `·${item.interviewRound}` : ''}
                      </span>
                      {item.hasInterviewPrep && (
                        <span className="text-[10px] text-primary">已备腹稿</span>
                      )}
                    </div>
                  </Link>
                  )
                })}
              </div>
            )}
          </CardContent>
        </Card>
      )}

      {/* 3. 主体区：左 7/12 跨平台优先岗位 + 右 5/12 多平台通道 & 市场风向速览 */}
      <div className="grid grid-cols-1 xl:grid-cols-12 gap-4">
        {/* 左侧：今日优先处理（跨平台 TOP 6，点行弹抽屉，行尾等宽对齐主动作） */}
        <Card className="xl:col-span-7 flex flex-col">
          <CardHeader className="pb-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-2">
                <CardTitle className="text-base flex items-center gap-2">
                  <Sparkles className="h-4 w-4 text-primary" />
                  <Tooltip content="点击前往岗位列表查看全部未投递高优岗位">
                    <Link
                      href={`${primaryHref}?tab=jobs&status=未投递`}
                      prefetch={false}
                      className="hover:text-primary hover:underline underline-offset-2 transition-colors"
                    >
                      今日优先处理
                    </Link>
                  </Tooltip>
                </CardTitle>
                {availablePriorityPlatforms.length > 1 && (
                  <div className="inline-flex items-center rounded-lg bg-slate-100 dark:bg-white/10 p-0.5 text-[11px]">
                    <button
                      type="button"
                      onClick={() => setPlatformFilter('ALL')}
                      className={`rounded-md px-2 py-0.5 font-medium transition-colors ${
                        platformFilter === 'ALL' ? 'bg-white dark:bg-slate-800 text-foreground shadow-sm' : 'text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      全部
                    </button>
                    {availablePriorityPlatforms.map(([code, label]) => (
                      <button
                        key={code}
                        type="button"
                        onClick={() => setPlatformFilter(code)}
                        className={`rounded-md px-2 py-0.5 font-medium transition-colors ${
                          platformFilter === code ? 'bg-white dark:bg-slate-800 text-foreground shadow-sm' : 'text-muted-foreground hover:text-foreground'
                        }`}
                      >
                        {label}
                      </button>
                    ))}
                  </div>
                )}
              </div>
            </div>
          </CardHeader>

          <CardContent className="pt-0 flex-1">
            {loading && !data ? (
              <div className="py-14 text-center text-xs text-muted-foreground">正在汇总高优岗位...</div>
            ) : visiblePriorityItems.length === 0 ? (
              <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/15 py-10 px-6 text-center space-y-2">
                <Briefcase className="celadon-hide whale-hide mx-auto h-7 w-7 text-slate-300 dark:text-slate-600" />
                <div className="celadon-only pointer-events-none select-none" aria-hidden="true">
                  <img
                    src="/celadon-empty-boat.png"
                    alt=""
                    className="mx-auto h-32 w-auto object-contain opacity-95"
                  />
                </div>
                <div className="whale-only pointer-events-none select-none" aria-hidden="true">
                  <img
                    src="/whale-empty-sleep.webp"
                    alt=""
                    draggable={false}
                    className="mx-auto h-32 w-auto object-contain opacity-95"
                  />
                </div>
                <p className="celadon-serif whale-hide text-sm font-semibold text-foreground">风平水阔，静候良木</p>
                <p className="whale-only text-sm font-semibold text-foreground">暂无待处理高优岗，大肥鱼抱着鲸鱼先眯一会儿</p>
                <p className="text-xs text-muted-foreground">从右侧任一平台执行快扫或增量巡航后，高分未投递岗位会自动汇集到这里。</p>
              </div>
            ) : (
              <div className="divide-y divide-slate-100 dark:divide-white/10 rounded-xl border border-slate-200/80 dark:border-white/10 overflow-hidden">
                {visiblePriorityItems.map((item) => {
                  const { job, platform, platformLabel } = item
                  const itemPlatform = normalizePlatformId(platform)
                  const itemDesc = getPlatformDescriptor(itemPlatform)
                  const itemKey = `${itemPlatform}:${job.id}`
                  const pre = job.preScreen
                  const grade = pre?.grade || '-'
                  const hotHr = job.responseHeat === 'HOT' || job.responseHeat === 'WARM'
                  const reasons = (pre?.recommendReasons || [])
                    .filter((r) => !r.startsWith('同城') && !r.startsWith('商圈'))
                    .map((r) => maskVetoReasonForPrivacy(r, privacyMode))
                    .slice(0, 2)
                  const isActiveRow =
                    drawerTarget?.platform === itemPlatform && drawerTarget?.jobId === job.id
                  const isDelivered = job.deliveryStatus === '已投递'
                  const isDelivering = deliveringKey === itemKey || isBgJobSending(itemPlatform, job.id)
                  const sameRolePeer = (job.crossPlatformMatches || []).find((m) => m.sameRole)
                  const peerDeliveredSameRole = Boolean(
                    (job.crossPlatformMatches || []).some((m) => m.sameRole && m.deliveryStatus === '已投递')
                  )

                  const showTrackPill = Boolean(
                    selectedTrackId == null && (data?.tracks?.length ?? 0) > 1 && job.bestTrackName
                  )
                  const hasFooterTags = showTrackPill || Boolean(sameRolePeer) || reasons.length > 0

                  return (
                    <div
                      key={`${platform}-${job.id}`}
                      onClick={() => {
                        setDrawerTarget({ platform: itemPlatform, jobId: job.id })
                        setDrawerTab('jd')
                      }}
                      className={`group cursor-pointer px-3.5 py-2.5 transition-colors flex items-center gap-3 ${
                        isActiveRow
                          ? 'bg-primary/[0.07]'
                          : 'bg-white dark:bg-blacksection hover:bg-slate-50/90 dark:hover:bg-white/[0.04]'
                      }`}
                    >
                      {/* 左列：固定宽度评分锚点（含可选 AI 深度分，保证右侧岗位标题严格垂直对齐） */}
                      <div className="w-[68px] shrink-0 flex flex-col items-center gap-1">
                        <Tooltip
                          asBlock
                          className="w-full"
                          content={
                            <div className="space-y-0.5">
                              <div className="font-semibold text-white">
                                {grade} 级 · {pre?.totalScore != null ? `${pre.totalScore.toFixed(1)} 分` : '-'}
                                {pre?.quadrantLabel ? ` · ${pre.quadrantLabel}` : ''}
                              </div>
                              <div className="text-[11px] text-slate-300">点击整行核对完整 JD 与 10 维评分详情</div>
                            </div>
                          }
                        >
                          <div className="w-full rounded-lg border border-slate-200/80 dark:border-white/10 bg-slate-50/85 dark:bg-white/[0.04] px-1.5 py-1 flex items-center justify-center gap-1">
                            <span
                              className={`inline-flex h-[18px] w-[18px] shrink-0 items-center justify-center rounded-[4px] text-[10.5px] font-bold leading-none ${gradeBadgeClass(grade)}`}
                            >
                              {grade}
                            </span>
                            <span className="text-[12.5px] font-bold tabular-nums leading-none text-foreground">
                              {pre?.totalScore != null ? pre.totalScore.toFixed(1) : '-'}
                            </span>
                          </div>
                        </Tooltip>
                        {job.aiDeep?.totalScore != null && (
                          <Tooltip asBlock className="w-full" content="点击直接查看 AI 深度评估报告与定制开场白">
                            <button
                              type="button"
                              onClick={(e) => {
                                e.stopPropagation()
                                setDrawerTarget({ platform: itemPlatform, jobId: job.id })
                                setDrawerTab('ai')
                              }}
                              className="w-full rounded-md border border-primary/25 bg-primary/[0.08] hover:bg-primary/15 px-1 py-0.5 text-[10px] font-semibold tabular-nums leading-tight text-primary text-center transition-colors cursor-pointer"
                            >
                              AI {job.aiDeep.totalScore.toFixed(0)}
                            </button>
                          </Tooltip>
                        )}
                      </div>

                      {/* 中列：主信息区（第一行固定单行标题+薪资，第二行公司与活跃度，第三行轻标签） */}
                      <div className="min-w-0 flex-1 space-y-1">
                        <div className="flex items-center justify-between gap-2.5 min-w-0">
                          <div className="flex items-center gap-1.5 min-w-0 flex-1">
                            <PlatformBrandLogo
                              platform={itemPlatform}
                              description={platformLabel || itemDesc.displayName}
                              className="h-[18px] w-[18px] rounded-[4px] shrink-0"
                            />
                            <span
                              title={job.jobName || '未命名岗位'}
                              className="text-[13.5px] font-semibold text-foreground truncate group-hover:text-primary transition-colors"
                            >
                              {job.jobName || '未命名岗位'}
                            </span>
                          </div>
                          <span className="text-[13.5px] font-bold tabular-nums text-primary shrink-0 whitespace-nowrap">
                            {job.salary || '面议'}
                          </span>
                        </div>

                        <div className="flex items-center gap-1.5 text-[11.5px] text-muted-foreground min-w-0">
                          <span className="text-foreground/80 truncate">{job.companyName || '-'}</span>
                          {job.district && job.district !== '未标注区域' && (
                            <>
                              <span aria-hidden="true" className="opacity-45 shrink-0">·</span>
                              <span className="shrink-0">{job.district}</span>
                            </>
                          )}
                          {job.hrActiveStatus && (
                            <>
                              <span aria-hidden="true" className="opacity-45 shrink-0">·</span>
                              <span
                                className={`inline-flex items-center gap-0.5 shrink-0 ${
                                  hotHr ? 'text-foreground/85 font-medium' : ''
                                }`}
                              >
                                {hotHr && <Flame className="h-3 w-3 text-amber-600 dark:text-amber-400" />}
                                {job.hrActiveStatus}
                              </span>
                            </>
                          )}
                        </div>

                        {hasFooterTags && (
                          <div className="flex flex-wrap items-center gap-1.5 pt-0.5">
                            {showTrackPill && (() => {
                              const tc = getTrackColorStyle(job.bestTrackColor)
                              return (
                                <span className="inline-flex items-center gap-1 rounded-md border border-slate-200/80 dark:border-white/12 bg-slate-50/90 dark:bg-white/[0.05] px-1.5 py-0.5 text-[10.5px] font-medium text-foreground/80 whitespace-nowrap">
                                  <span className={`h-1.5 w-1.5 rounded-full shrink-0 ${tc.dot}`} />
                                  <span className="max-w-[110px] truncate">{job.bestTrackName}</span>
                                </span>
                              )
                            })()}
                            {sameRolePeer && (
                              <span
                                className={`rounded-md px-1.5 py-0.5 text-[10.5px] font-medium whitespace-nowrap ${
                                  peerDeliveredSameRole
                                    ? 'bg-amber-500/15 text-amber-800 dark:text-amber-200'
                                    : 'bg-slate-100 dark:bg-white/10 text-muted-foreground'
                                }`}
                              >
                                {peerDeliveredSameRole
                                  ? `${sameRolePeer.platformLabel}已投同岗`
                                  : `同岗·${sameRolePeer.platformLabel}`}
                              </span>
                            )}
                            {reasons.map((r, i) => (
                              <span
                                key={i}
                                className="rounded-md bg-slate-100/85 dark:bg-white/[0.06] text-muted-foreground px-1.5 py-0.5 text-[10.5px] whitespace-nowrap"
                              >
                                {r}
                              </span>
                            ))}
                          </div>
                        )}
                      </div>

                      <div className="shrink-0" onClick={(e) => e.stopPropagation()}>
                        {!itemDesc.supportsSingleDeliver ? (
                          job.jobUrl ? (
                            <Tooltip content={itemDesc.externalLinkFallbackLabel}>
                              <Button
                                asChild
                                size="sm"
                                variant="outline"
                                className={`h-7 w-[92px] px-0 justify-center text-xs font-medium rounded-lg shadow-none transition-colors ${
                                  isDelivered
                                    ? 'border-slate-200/80 dark:border-white/10 bg-slate-100 dark:bg-white/10 text-muted-foreground'
                                    : 'border-primary/25 bg-primary/[0.08] text-primary hover:bg-primary hover:text-primary-foreground hover:border-primary'
                                }`}
                              >
                                <a
                                  href={job.jobUrl}
                                  target="_blank"
                                  rel="noopener noreferrer"
                                  onClick={(e) => handleControlledJobLinkClick(e, job.jobUrl, itemPlatform, true)}
                                >
                                  <ExternalLink className="mr-1 h-3 w-3 shrink-0" />
                                  <span>{isDelivered ? itemDesc.deliverDoneLabel : itemPlatform === 'soe' ? '去网申' : '去原页'}</span>
                                </a>
                              </Button>
                            </Tooltip>
                          ) : (
                            <Button
                              type="button"
                              size="sm"
                              variant="outline"
                              onClick={() => {
                                setDrawerTarget({ platform: itemPlatform, jobId: job.id })
                                setDrawerTab('jd')
                              }}
                              className="h-7 w-[92px] px-0 justify-center text-xs font-medium rounded-lg shadow-none"
                            >
                              看详情
                            </Button>
                          )
                        ) : (
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            disabled={deliveringKey != null || isDelivering || isDelivered}
                            onClick={() => handleDeliverSingle(job, itemPlatform)}
                            className={`h-7 w-[92px] px-0 justify-center text-xs font-medium rounded-lg shadow-none transition-colors ${
                              isDelivered
                                ? 'border-slate-200/80 dark:border-white/10 bg-slate-100 dark:bg-white/10 text-muted-foreground'
                                : 'border-primary/25 bg-primary/[0.08] text-primary hover:bg-primary hover:text-primary-foreground hover:border-primary'
                            }`}
                          >
                            <Send className="mr-1 h-3 w-3 shrink-0" />
                            <span>
                              {isDelivering
                                ? '发送中'
                                : isDelivered
                                ? itemDesc.deliverDoneLabel
                                : itemDesc.deliverActionLabel}
                            </span>
                          </Button>
                        )}
                      </div>
                    </div>
                  )
                })}
              </div>
            )}
          </CardContent>
        </Card>

        {/* 右侧 5/12：多平台统一通道 + 极简市场风向速览 */}
        <div className="xl:col-span-5 space-y-4">
          {/* 招聘平台通道（全部 4 个平台标准席位，统一主题按钮与等宽对齐） */}
          <Card>
            <CardHeader className="pb-2.5">
              <CardTitle className="text-base flex items-center gap-2">
                <Layers className="h-4 w-4 text-primary" />
                招聘平台通道
              </CardTitle>
            </CardHeader>
            <CardContent className="pt-0 space-y-2">
              {platforms.map((pf) => {
                const isBusy = busyPlatform === pf.code
                if (pf.scoringEnabled) {
                  return (
                    <div
                      key={pf.code}
                      className="group rounded-xl border border-slate-200/90 dark:border-white/15 bg-slate-50/75 dark:bg-white/[0.04] hover:border-primary/35 px-3 py-2.5 flex items-center justify-between gap-2.5 transition-colors"
                    >
                      <Link
                        href={pf.href}
                        prefetch={false}
                        className="flex flex-1 items-center gap-2.5 min-w-0 rounded-lg focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40"
                      >
                        <PlatformBrandLogo platform={pf.code} className="h-8 w-8 shrink-0" />
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5 text-sm font-semibold text-foreground group-hover:text-primary transition-colors">
                            <span className="truncate">{pf.name}</span>
                            <span
                              className={`inline-flex items-center gap-1 rounded-full px-1.5 py-0.2 text-[10px] font-medium shrink-0 ${
                                pf.pausedByRisk
                                  ? 'bg-rose-500/12 text-rose-700 dark:text-rose-300'
                                  : pf.isLoggedIn
                                  ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                                  : pf.loginChecked === false
                                  ? 'bg-slate-100 dark:bg-white/10 text-muted-foreground'
                                  : pf.savedSession
                                  ? 'bg-primary/10 text-primary'
                                  : 'bg-amber-500/12 text-amber-800 dark:text-amber-300'
                              }`}
                            >
                              <span
                                className={`h-1.5 w-1.5 rounded-full ${
                                  pf.pausedByRisk
                                    ? 'bg-rose-500'
                                    : pf.isLoggedIn
                                    ? 'bg-emerald-500'
                                    : pf.loginChecked === false
                                    ? 'bg-slate-400 animate-pulse'
                                    : pf.savedSession
                                    ? 'bg-primary'
                                    : 'bg-amber-500'
                                }`}
                              />
                              {pf.pausedByRisk
                                ? '待验证'
                                : pf.requiresLogin === false
                                ? '免登录'
                                : pf.isLoggedIn
                                ? '已登录'
                                : pf.loginChecked === false
                                ? '检测中...'
                                : pf.savedSession
                                ? '已存凭证'
                                : '未登录'}
                            </span>
                          </div>
                          <div className="text-[11px] text-muted-foreground tabular-nums mt-0.5 truncate">
                            {pf.activeJobs === 0 && pf.totalJobs > 0
                              ? `已存 ${pf.totalJobs} 岗`
                              : `在招 ${pf.activeJobs} 岗`}
                            {` · 优质待投 ${pf.pendingHighGrade} 岗`}
                            {pf.todayDelivered > 0
                              ? pf.requiresLogin === false
                                ? ` · 今日网申 ${pf.todayDelivered}`
                                : pf.dailyGreetLimit > 0
                                ? ` · 今日 ${pf.todayDelivered}/${pf.dailyGreetLimit}`
                                : ` · 今日已投 ${pf.todayDelivered}`
                              : ''}
                            {pf.monitorEnabled
                              ? pf.pausedByWaterline
                                ? ` · 水位暂缓(${pf.pendingQueueCount ?? 0}/${pf.waterlineLimit ?? 120})`
                                : ' · 监控已开'
                              : ''}
                          </div>
                        </div>
                      </Link>

                      <div className="flex items-center gap-1.5 shrink-0">
                        {pf.isRunning ? (
                          <Button
                            type="button"
                            size="sm"
                            variant="destructive"
                            disabled={isBusy}
                            onClick={() => handlePlatformAction(pf, 'stop')}
                            className="h-7 w-[68px] px-0 justify-center rounded-lg text-xs font-medium"
                          >
                            <Square className="mr-1 h-3 w-3 fill-current shrink-0" /> 停止
                          </Button>
                        ) : (pf.isLoggedIn || pf.savedSession) && pf.supportsQuickScan ? (
                          <Button
                            type="button"
                            size="sm"
                            disabled={isBusy}
                            onClick={() => handlePlatformAction(pf, 'scan')}
                            className="h-7 w-[68px] px-0 justify-center rounded-lg text-xs font-medium bg-primary text-primary-foreground hover:bg-primary/90"
                          >
                            <Play className="mr-1 h-3 w-3 fill-current shrink-0" /> 快扫
                          </Button>
                        ) : pf.supportsLoginTrigger ? (
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            disabled={isBusy}
                            onClick={() => handlePlatformAction(pf, 'login')}
                            className="h-7 w-[68px] px-0 justify-center rounded-lg text-xs font-medium border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-300 hover:bg-amber-500/20"
                          >
                            <ExternalLink className="mr-1 h-3 w-3 shrink-0" /> 登录
                          </Button>
                        ) : null}
                      </div>
                    </div>
                  )
                }

                // 其余平台：极简紧凑占位行（待接通评分后自动升级为上方完整行动卡）
                return (
                  <Link
                    key={pf.code}
                    href={pf.href}
                    prefetch={false}
                    className="group flex items-center justify-between gap-2 rounded-lg border border-slate-200/70 dark:border-white/10 bg-white dark:bg-blacksection px-3 py-2 text-xs hover:border-slate-300 dark:hover:border-white/20 transition-colors"
                  >
                    <div className="flex items-center gap-2 min-w-0">
                      <PlatformBrandLogo platform={pf.code} className="h-5 w-5 shrink-0" />
                      <span className="font-medium text-foreground">{pf.name}</span>
                      <span className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.2 text-[10px] text-muted-foreground">
                        待接评分
                      </span>
                      {pf.isLoggedIn && (
                        <span className="rounded-full bg-emerald-500/12 px-1.5 py-0.2 text-[10px] font-medium text-emerald-700 dark:text-emerald-300">
                          已登录
                        </span>
                      )}
                    </div>
                    <div className="flex items-center gap-2 shrink-0 text-muted-foreground tabular-nums">
                      <span>{pf.totalJobs} 岗</span>
                      <ArrowRight className="h-3.5 w-3.5 opacity-50 group-hover:opacity-100 group-hover:translate-x-0.5 transition-all" />
                    </div>
                  </Link>
                )
              })}
            </CardContent>
          </Card>

          {/* 极简市场风向速览 */}
          <Card>
            <CardHeader className="pb-2.5">
              <div className="flex items-center justify-between gap-2">
                <CardTitle className="text-base flex items-center gap-2 min-w-0">
                  <TrendingUp className="h-4 w-4 text-primary shrink-0" />
                  <Tooltip content="点击前往跨平台市场行情大盘查看完整薪资分位与商圈分布">
                    <Link
                      href={selectedTrackId != null ? `/market?trackId=${selectedTrackId}` : '/market'}
                      prefetch={false}
                      className="truncate hover:text-primary hover:underline underline-offset-2 transition-colors"
                    >
                      市场风向速览
                    </Link>
                  </Tooltip>
                  {pulse?.platformCount && pulse.platformCount > 1 ? (
                    <span className="rounded-full bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground shrink-0">
                      跨{pulse.platformCount}平台去重
                    </span>
                  ) : null}
                </CardTitle>
              </div>
            </CardHeader>
            <CardContent className="pt-0 space-y-3 text-xs">
              {/* 薪资中位（整块可点击直达跨平台行情大盘） */}
              <div className="space-y-1.5">
                <Link
                  href={selectedTrackId != null ? `/market?trackId=${selectedTrackId}` : '/market'}
                  prefetch={false}
                  title="前往跨平台市场行情大盘"
                  className="flex items-center justify-between gap-2 rounded-lg bg-slate-50/80 dark:bg-white/[0.03] hover:bg-slate-100/80 dark:hover:bg-white/[0.06] px-3 py-2 transition-colors"
                >
                  <div className="flex items-baseline gap-2">
                    <span className="text-muted-foreground">挂牌中位</span>
                    <span className="text-base font-bold tabular-nums text-foreground">
                      {pulse?.salaryMedianK != null ? `${pulse.salaryMedianK}K` : '—'}
                    </span>
                    {pulse?.salaryP25K != null && pulse?.salaryP75K != null && (
                      <span className="text-[11px] text-muted-foreground tabular-nums hidden sm:inline">
                        ({pulse.salaryP25K}–{pulse.salaryP75K}K)
                      </span>
                    )}
                  </div>
                  <div className="flex items-center gap-1.5 shrink-0">
                    {pulse?.sampleConfidence?.lowSampleWarning && (
                      <Tooltip content={pulse.sampleConfidence.message} maxWidth={300}>
                        <span className="rounded-full bg-amber-500/12 px-2 py-0.5 text-[10px] font-medium text-amber-800 dark:text-amber-300 tabular-nums">
                          {pulse.sampleConfidence.label} (n={pulse.salaryValidCount})
                        </span>
                      </Tooltip>
                    )}
                    {salaryStatus && (
                      <span className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium shrink-0 ${salaryStatus.cls}`}>
                        {salaryStatus.label}
                      </span>
                    )}
                  </div>
                </Link>
              </div>

              {/* 待补技能 Top 3 */}
              {pulse?.topGapSkills && pulse.topGapSkills.length > 0 && (
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-muted-foreground mr-0.5">待补技能</span>
                  {pulse.topGapSkills.map((sk) => (
                    <Link
                      key={sk}
                      prefetch={false}
                      href={`${primaryHref}?tab=jobs&keyword=${encodeURIComponent(sk)}`}
                      className="rounded-md border border-slate-200/90 dark:border-white/12 bg-slate-50/90 dark:bg-white/[0.04] px-2 py-0.5 text-[11px] font-medium text-foreground/85 hover:border-primary/40 hover:text-primary hover:bg-primary/[0.06] transition-colors"
                    >
                      {sk}
                    </Link>
                  ))}
                </div>
              )}

              {/* 热门区域 Top 3 */}
              {pulse?.topDistricts && pulse.topDistricts.length > 0 && (
                <div className="grid grid-cols-3 gap-1.5">
                  {pulse.topDistricts.map((d) => (
                    <Link
                      key={d.district}
                      prefetch={false}
                      href={`${primaryHref}?tab=charts&location=${encodeURIComponent(d.district)}`}
                      className="rounded-lg border border-slate-200/80 dark:border-white/10 bg-white dark:bg-blacksection px-2.5 py-1.5 hover:border-primary/40 transition-colors"
                    >
                      <div className="flex items-center gap-1 text-[11.5px] font-semibold text-foreground truncate">
                        {d.preferred ? (
                          <Star className="h-2.5 w-2.5 fill-primary text-primary shrink-0" />
                        ) : (
                          <Compass className="h-2.5 w-2.5 text-slate-400 shrink-0" />
                        )}
                        <span className="truncate">{d.district}</span>
                      </div>
                      <div className="text-[10.5px] text-muted-foreground tabular-nums mt-0.5">
                        {d.jobCount}岗 · {d.avgSalaryMedianK != null ? `均${d.avgSalaryMedianK}K` : '面议'}
                      </div>
                    </Link>
                  ))}
                </div>
              )}
            </CardContent>
          </Card>
        </div>
      </div>

      {/* 4. 最近执行动态：仅存在真实执行记录时按需出现，平时彻底隐藏不留空卡片 */}
      {recentRuns.length > 0 && (
        <Card>
          <CardHeader className="py-2.5">
            <CardTitle className="text-xs font-semibold text-muted-foreground flex items-center gap-1.5">
              <Clock className="h-3.5 w-3.5" /> 最近执行动态
            </CardTitle>
          </CardHeader>
          <CardContent className="pt-0 pb-3">
            <div className="divide-y divide-slate-100 dark:divide-white/10 rounded-lg border border-slate-200/80 dark:border-white/10 overflow-hidden">
              {recentRuns.slice(0, 5).map((run, idx) => (
                <div
                  key={`${run.platform}-${run.startedAt}-${idx}`}
                  className="flex flex-wrap items-center justify-between gap-2 px-3 py-1.5 text-xs bg-white/80 dark:bg-blacksection/60"
                >
                  <div className="flex flex-wrap items-center gap-2 min-w-0">
                    <span
                      className={`rounded px-1.5 py-0.2 text-[10px] font-semibold shrink-0 ${
                        PLATFORM_BADGE_STYLES[run.platform] || 'bg-slate-100 text-slate-600'
                      }`}
                    >
                      {run.platformLabel}
                    </span>
                    <span className="text-muted-foreground tabular-nums shrink-0">{run.finishedAt || run.startedAt}</span>
                    <span className="text-foreground truncate">{run.summaryMessage}</span>
                  </div>
                  <span className="text-[11px] text-muted-foreground tabular-nums shrink-0">
                    耗时 {formatDuration(run.durationSeconds)}
                  </span>
                </div>
              ))}
            </div>
          </CardContent>
        </Card>
      )}
        </>
      )}

      {/* 原地复用右侧滑出 JD 核对抽屉（支持全 4 平台上下文隔离） */}
      <BossJobDetailDrawer
        platform={drawerPlatform}
        job={drawerJob}
        selectedTrackId={selectedTrackId}
        activeTab={drawerTab}
        onTabChange={setDrawerTab}
        currentIndex={drawerIndex}
        totalOnPage={visiblePriorityItems.length}
        onPrev={() => {
          if (drawerIndex > 0) {
            const prev = visiblePriorityItems[drawerIndex - 1]
            setDrawerTarget({ platform: normalizePlatformId(prev.platform), jobId: prev.job.id })
          }
        }}
        onNext={() => {
          if (drawerIndex >= 0 && drawerIndex < visiblePriorityItems.length - 1) {
            const next = visiblePriorityItems[drawerIndex + 1]
            setDrawerTarget({ platform: normalizePlatformId(next.platform), jobId: next.job.id })
          }
        }}
        onClose={() => setDrawerTarget(null)}
        prefHint={prefHint}
        deliveringId={
          drawerJob && (deliveringKey === `${drawerPlatform}:${drawerJob.id}` || isBgJobSending(drawerPlatform, drawerJob.id)) ? drawerJob.id : null
        }
        updatingObsId={
          drawerJob && updatingObsKey === `${drawerPlatform}:${drawerJob.id}` ? drawerJob.id : null
        }
        blacklistingCompany={blacklistingCompany}
        onDeliver={
          getPlatformDescriptor(drawerPlatform).supportsSingleDeliver
            ? (targetJob, greeting, trackId) => handleDeliverSingle(targetJob, drawerPlatform, greeting, trackId)
            : undefined
        }
        onMarkDelivered={(targetJob) => handleMarkDeliveredManual(targetJob, drawerPlatform)}
        onUnmarkDelivered={(targetJob) => handleUnmarkDeliveredManual(targetJob, drawerPlatform)}
        originalJobUrl={drawerJob?.jobUrl}
        onToggleIgnore={(targetJob) => handleToggleIgnoreJob(targetJob, drawerPlatform)}
        onMarkClosed={(targetJob) => handleMarkJobClosed(targetJob, drawerPlatform)}
        onBlacklistCompany={handleQuickBlacklistCompany}
        onQueueAiDeep={(jobs, forceRefresh, trackId) => handleQueueAiDeep(jobs, forceRefresh, drawerPlatform, trackId)}
        aiTaskForTrack={(trackId) => drawerJob ? activeAiTaskByKey.get(`${drawerPlatform}:${jobTrackKey(drawerJob.id, trackId)}`) ?? null : null}
        aiReportRefreshKey={aiReportRefreshKey}
        onReportNotice={setActionNotice}
      />

      {/* Boss 平台打招呼确认框 */}
      <BossGreetingConfirmModal
        job={greetingModalJob}
        trackId={greetingModalTrackId}
        initialGreeting={greetingModalDraft}
        sending={greetingModalJob != null && deliveringKey === `boss:${greetingModalJob.id}`}
        onClose={() => setGreetingModalJob(null)}
        onConfirm={(target, options) => executeDeliverSingle(target, options)}
      />

      {/* 智联 / 猎聘 / 51job 统一单岗投递 / 聊一聊确认框 */}
      <PlatformSingleDeliverModal
        platform={singleDeliverTarget?.platform ?? 'zhilian'}
        job={singleDeliverTarget?.job ?? null}
        submitting={
          singleDeliverTarget != null &&
          deliveringKey === `${singleDeliverTarget.platform}:${singleDeliverTarget.job.id}`
        }
        errorText={singleDeliverError?.text}
        unconfirmed={singleDeliverError?.unconfirmed}
        onClose={() => {
          setSingleDeliverTarget(null)
          setSingleDeliverError(null)
        }}
        onConfirm={(targetJob) => {
          if (singleDeliverTarget) {
            void executeNonBossDeliverSingle(singleDeliverTarget.platform, targetJob)
          }
        }}
      />
    </div>
  )
}
