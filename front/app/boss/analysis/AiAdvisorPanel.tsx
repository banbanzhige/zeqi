"use client"

import { useCallback, useEffect, useMemo, useRef, useState } from "react"
import Link from "next/link"
import { Button } from "@/components/ui/button"
import { Select } from "@/components/ui/select"
import { Input } from "@/components/ui/input"
import { Switch } from "@/components/ui/switch"
import { InfoTip, Tooltip } from "@/components/ui/tooltip"
import { ConfirmDialog } from "@/components/ui/confirm-dialog"
import { InlineConfirm } from "@/components/ui/inline-confirm"
import { API_BASE } from "@/lib/api"
import { handleControlledJobLinkClick, openInControlledBrowser } from "@/lib/controlled-browser"
import { usePrivacy } from "@/app/components/PrivacyProvider"
import { useAiActionConfirm } from "@/app/components/useAiActionConfirm"
import { emitJobFeedbackPrompt } from "@/app/components/FeedbackReasonToast"
import { getPlatformDescriptor, type PlatformId } from "@/lib/platforms"
import { formatVetoReasonsForDisplay } from "@/lib/veto-display"
import { createSSEWithBackoff } from "@/lib/sse"
import Radar10DimChart from "./Radar10DimChart"
import CompanyResearchSection, { type SavedCompanyNotes } from "./CompanyResearchSection"
import ApplicationTrackerBar, {
  type ApplicationTracker,
  trackerStageMeta,
} from "./ApplicationTrackerBar"
import BossJobDetailDrawer, {
  type BossJob,
  type DimensionScore,
  type DrawerTab,
  type UserPreferenceHint,
} from "./BossJobDetailDrawer"
import { AiAdvisorPromptSettingsModal } from "./AiAdvisorPromptSettings"
import {
  withSavedCompanyNotes,
  type AiDeepReport,
  type AnalysisTask,
  type InterviewPrepPack,
  type QueueSummary,
  type ResumeTailorPack,
} from "./AiDeepReportPanel"
import { buildLocalExportMarkdown, printTailoredResumeMarkdown } from "./tailored-resume-print"
import { exportTextFile } from "@/lib/file-export"
import BossGreetingConfirmModal, {
  type GreetingDeliveryOptions,
  type GreetingTargetJob,
} from "@/app/boss/components/BossGreetingConfirmModal"
import PlatformSingleDeliverModal, {
  type SingleDeliverFailure,
  type SingleDeliverTargetJob,
} from "@/app/components/workbench/PlatformSingleDeliverModal"
import {
  SINGLE_DELIVER_FINISHED_EVENT,
  useSingleDeliver,
  type SingleDeliverFinishedDetail,
} from "@/app/components/SingleDeliverProvider"
import {
  AlertTriangle,
  ArrowRight,
  Brain,
  Building2,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  Compass,
  Copy,
  Download,
  ExternalLink,
  EyeOff,
  FileCheck2,
  FileText,
  Flame,
  Globe,
  HelpCircle,
  ListOrdered,
  Loader2,
  MessageSquareText,
  Mic,
  PenLine,
  Printer,
  RefreshCw,
  RotateCcw,
  Scissors,
  Send,
  ShieldAlert,
  SlidersHorizontal,
  Sparkles,
  Swords,
  Tag,
  Target,
  ThumbsDown,
  ThumbsUp,
  Wallet,
} from "lucide-react"

export type AiAdvisorPolicy = {
  autoEnabled: boolean
  autoGrades: string[]
  autoRule?: "GRADE" | "SCORE"
  autoMinScore?: number
  dailyLimit: number
  concurrency?: number
  onlyUndelivered: boolean
  todayAnalyzedCount: number
  todayQuotaUsed?: number
  eligibleUnanalyzedCount: number
  eligibleJobIds?: number[]
}

export type AiAdvisorPoolItem = {
  jobId: number
  trackId?: number | null
  jobKey?: string
  jobName?: string
  companyName?: string
  salary?: string
  location?: string
  industry?: string
  financingStage?: string
  companyScale?: string
  experience?: string
  degree?: string
  deliveryStatus?: string
  observationStatus?: string
  platformClosed?: boolean
  userIgnored?: boolean
  userArchived?: boolean
  staleArchived?: boolean
  restorable?: boolean
  favoredInOtherTrack?: boolean
  evaluated: boolean
  aiScore?: number | null
  aiGrade?: string | null
  preScore?: number | null
  preGrade?: string | null
  scoreDelta?: number | null
  actionVerdict?: "GO" | "VERIFY" | "BACKUP" | "SKIP" | string | null
  actionVerdictLabel?: string | null
  jobArchetype?: string | null
  executiveVerdict?: string | null
  redFlagCount?: number
  highRedFlagCount?: number
  hasInterviewPrep?: boolean
  hasResumeTailor?: boolean
  stale?: boolean
  analyzedAt?: string | null
  activeTask?: AnalysisTask | null
  lastFailedTask?: AnalysisTask | null
  tracker?: ApplicationTracker | null
}

type PoolCounts = {
  total: number
  evaluated: number
  GO: number
  VERIFY: number
  BACKUP: number
  SKIP: number
  active: number
  interviewPrep: number
  resumeTailor?: number
  tracked?: number
  interviewing?: number
  inactive?: number
}

type VerdictFilter =
  | "ALL"
  | "GO"
  | "VERIFY"
  | "BACKUP"
  | "SKIP"
  | "ACTIVE"
  | "PREP"
  | "TRACKED"
  | "INTERVIEW"
  | "INACTIVE"

function isItemActiveTracked(it?: AiAdvisorPoolItem | null): boolean {
  return Boolean(it?.tracker) && it?.tracker?.stage !== "REJECTED" && it?.tracker?.stage !== "WITHDRAWN"
}

function filterAdvisorItems(
  items: AiAdvisorPoolItem[],
  inactiveItems: AiAdvisorPoolItem[],
  filter: VerdictFilter,
) {
  if (filter === "INACTIVE") return inactiveItems
  if (filter === "ALL") return items
  return items.filter((item) => {
    switch (filter) {
      case "ACTIVE": return Boolean(item.activeTask || (item.lastFailedTask && !item.evaluated))
      case "PREP": return Boolean(item.hasInterviewPrep)
      case "TRACKED": return isItemActiveTracked(item)
      case "INTERVIEW": return item.tracker?.stage === "INTERVIEW_SCHEDULED" || item.tracker?.stage === "INTERVIEWING"
      default: return item.actionVerdict === filter
    }
  })
}

function advisorFocusFilter(
  jobId: number,
  items: AiAdvisorPoolItem[],
  inactiveItems: AiAdvisorPoolItem[],
  currentFilter: VerdictFilter,
): VerdictFilter | null {
  if (inactiveItems.some((item) => item.jobId === jobId)) return "INACTIVE"
  if (!items.some((item) => item.jobId === jobId)) return null
  return filterAdvisorItems(items, inactiveItems, currentFilter).some((item) => item.jobId === jobId)
    ? currentFilter
    : "ALL"
}

const IGNORE_POOL_LABEL = "忽略并移出决策池"
const IGNORE_RUNNING_HINT = "任务运行中，请先停止或等待完成"

function isAwaitingFirstReport(item?: AiAdvisorPoolItem | null) {
  return !item?.evaluated && Boolean(item?.activeTask)
}

function isFailedOnlyPoolItem(item?: AiAdvisorPoolItem) {
  return !item?.evaluated && !item?.tracker && Boolean(item?.lastFailedTask)
}

function gradePillClass(grade?: string | null) {
  switch (grade) {
    case "S":
      return "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 border-emerald-500/30"
    case "A":
      return "bg-blue-500/15 text-blue-700 dark:text-blue-300 border-blue-500/30"
    case "B":
      return "bg-cyan-500/15 text-cyan-700 dark:text-cyan-300 border-cyan-500/30"
    case "C":
      return "bg-amber-500/15 text-amber-800 dark:text-amber-300 border-amber-500/30"
    case "D":
      return "bg-rose-500/15 text-rose-700 dark:text-rose-300 border-rose-500/30"
    default:
      return "bg-slate-200/80 dark:bg-white/10 text-slate-600 dark:text-slate-300 border-slate-300/60"
  }
}

function verdictMeta(verdict?: string | null) {
  switch (verdict) {
    case "GO":
      return {
        label: "优先立刻投",
        chipCls: "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 border-emerald-500/30",
        boxCls: "border-emerald-500/35 bg-emerald-500/[0.06]",
        titleCls: "text-emerald-800 dark:text-emerald-300",
      }
    case "VERIFY":
      return {
        label: "可投·先核实",
        chipCls: "bg-blue-500/15 text-blue-700 dark:text-blue-300 border-blue-500/30",
        boxCls: "border-blue-500/35 bg-blue-500/[0.06]",
        titleCls: "text-blue-800 dark:text-blue-300",
      }
    case "BACKUP":
      return {
        label: "保底备选",
        chipCls: "bg-amber-500/15 text-amber-800 dark:text-amber-300 border-amber-500/30",
        boxCls: "border-amber-500/35 bg-amber-500/[0.06]",
        titleCls: "text-amber-800 dark:text-amber-300",
      }
    case "SKIP":
      return {
        label: "建议跳过",
        chipCls: "bg-rose-500/15 text-rose-700 dark:text-rose-300 border-rose-500/30",
        boxCls: "border-rose-500/35 bg-rose-500/[0.06]",
        titleCls: "text-rose-800 dark:text-rose-300",
      }
    default:
      return {
        label: "待研判",
        chipCls: "bg-slate-100 dark:bg-white/10 text-slate-600 dark:text-slate-300 border-slate-200 dark:border-white/10",
        boxCls: "border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/5",
        titleCls: "text-foreground",
      }
  }
}

function searchProviderLabel(provider?: string | null) {
  switch ((provider || "").toUpperCase()) {
    case "BOCHA":
      return "博查 Bocha"
    case "TAVILY":
      return "Tavily"
    case "LLM_NATIVE":
      return "模型原生联网"
    default:
      return "0-Key 纯本地"
  }
}

function taskStatusText(status?: string | null) {
  switch (status) {
    case "QUEUED":
      return "排队等待中..."
    case "COLLECTING":
      return "正在收集背调与市场上下文..."
    case "ANALYZING":
      return "AI 正在执行 Stage 1 深度研判..."
    case "FAILED":
      return "研判失败"
    default:
      return status || "处理中"
  }
}

function formatDateTime(s?: string | null) {
  if (!s) return "-"
  return s.replace("T", " ").slice(0, 16)
}

export default function AiAdvisorPanel({
  platform = "boss",
  selectedTrackId = null,
  focusJobId,
  onFocusConsumed,
  externalRefreshSignal = 0,
  onNavigateToJobs,
  onDataMutated,
  onPoolCountSync,
}: {
  platform?: PlatformId
  selectedTrackId?: number | null
  focusJobId?: number | null
  onFocusConsumed?: () => void
  externalRefreshSignal?: number
  onNavigateToJobs?: () => void
  onDataMutated?: () => void
  onPoolCountSync?: (meta: { total: number; active: number }) => void
}) {
  const platformDesc = getPlatformDescriptor(platform)
  const { privacyMode } = usePrivacy()
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()
  const [loadingPool, setLoadingPool] = useState(true)
  const [loadedItems, setItems] = useState<AiAdvisorPoolItem[]>([])
  const [loadedInactiveItems, setInactiveItems] = useState<AiAdvisorPoolItem[]>([])
  const poolViewKey = `${platform}:${selectedTrackId ?? "all"}`
  const poolViewRef = useRef(poolViewKey)
  poolViewRef.current = poolViewKey
  const [loadedPoolKey, setLoadedPoolKey] = useState<string | null>(null)
  const items = loadedPoolKey === poolViewKey ? loadedItems : []
  const inactiveItems = loadedPoolKey === poolViewKey ? loadedInactiveItems : []
  const [counts, setCounts] = useState<PoolCounts>({
    total: 0,
    evaluated: 0,
    GO: 0,
    VERIFY: 0,
    BACKUP: 0,
    SKIP: 0,
    active: 0,
    interviewPrep: 0,
    tracked: 0,
    interviewing: 0,
    inactive: 0,
  })
  const [policy, setPolicy] = useState<AiAdvisorPolicy>({
    autoEnabled: false,
    autoGrades: ["S", "A"],
    dailyLimit: 10,
    concurrency: 1,
    onlyUndelivered: true,
    todayAnalyzedCount: 0,
    eligibleUnanalyzedCount: 0,
  })
  const [queueSummary, setQueueSummary] = useState<QueueSummary>({
    queued: 0,
    running: 0,
    done: 0,
    failed: 0,
    cancelled: 0,
    activeTotal: 0,
  })
  const [aiConfigured, setAiConfigured] = useState(true)
  const [webSearchProvider, setWebSearchProvider] = useState<string>("NONE")

  const [verdictFilter, setVerdictFilter] = useState<VerdictFilter>("ALL")
  const verdictFilterRef = useRef<VerdictFilter>("ALL")
  verdictFilterRef.current = verdictFilter
  const pendingFocusJobRef = useRef<{ poolViewKey: string; jobId: number } | null>(null)
  const [selectedJobId, setSelectedJobId] = useState<number | null>(focusJobId ?? null)
  const [activeStageTab, setActiveStageTab] = useState<"stage1" | "stage2" | "stage3">("stage1")
  const [ignoreTrackedTarget, setIgnoreTrackedTarget] = useState<AiAdvisorPoolItem | null>(null)
  const [confirmIgnoreAllSkipOpen, setConfirmIgnoreAllSkipOpen] = useState(false)
  const [batchIgnoringSkip, setBatchIgnoringSkip] = useState(false)

  const selectedPoolItem =
    items.find((it) => it.jobId === selectedJobId) ??
    inactiveItems.find((it) => it.jobId === selectedJobId) ??
    null
  const selectedIgnoreBlocked = isAwaitingFirstReport(selectedPoolItem)
  const effectiveTrackId = selectedTrackId ?? selectedPoolItem?.trackId ?? null
  const reportScope = useMemo(
    () => ({ jobId: selectedJobId, trackId: effectiveTrackId, key: `${platform}:${selectedJobId}:${effectiveTrackId}` }),
    [platform, selectedJobId, effectiveTrackId]
  )
  const reportScopeRef = useRef(reportScope)
  reportScopeRef.current = reportScope
  const [loadedReport, setReport] = useState<AiDeepReport | null>(null)
  const [loadedReportKey, setLoadedReportKey] = useState<string | null>(null)
  const [loadingReport, setLoadingReport] = useState(false)
  const [reportError, setReportError] = useState<{ key: string; message: string } | null>(null)
  const [loadedJobDetail, setJobDetail] = useState<BossJob | null>(null)
  const report = loadedReportKey === reportScope.key ? loadedReport : null
  const jobDetail = loadedReportKey === reportScope.key ? loadedJobDetail : null
  const [drawerOpen, setDrawerOpen] = useState(false)
  const [drawerTab, setDrawerTab] = useState<DrawerTab>("jd")
  const [prefHint, setPrefHint] = useState<UserPreferenceHint>({
    homeCity: null,
    coreSkills: [],
    bonusSkills: [],
    preferredDistricts: [],
    expectedSalaryMinK: null,
    expectedSalaryMaxK: null,
    dimensionWeights: {},
  })
  const [showPromptSettings, setShowPromptSettings] = useState(false)
  const [showDimBreakdown, setShowDimBreakdown] = useState(false)
  const [updatingObsId, setUpdatingObsId] = useState<number | null>(null)
  const [blacklistingCompany, setBlacklistingCompany] = useState<string | null>(null)
  const [reportRefreshSeq, setReportRefreshSeq] = useState(0)

  const [greetingEdit, setGreetingEdit] = useState<{ key: string; text: string } | null>(null)
  const draftGreeting = greetingEdit?.key === reportScope.key ? greetingEdit.text : report?.tailoredGreeting || ""
  const [copiedKey, setCopiedKey] = useState<string | null>(null)
  const [notice, setNotice] = useState<{ success: boolean; tone?: "success" | "warn" | "error"; text: string; privacyText?: string } | null>(null)

  const [savingPolicy, setSavingPolicy] = useState(false)
  const [enqueuingEligible, setEnqueuingEligible] = useState(false)
  const [preparingScope, setPreparingScope] = useState<typeof reportScope | null>(null)
  const [tailoringScope, setTailoringScope] = useState<typeof reportScope | null>(null)
  const generatingPrep = preparingScope === reportScope
  const generatingTailor = tailoringScope === reportScope
  const [savingTailoredToCenter, setSavingTailoredToCenter] = useState(false)
  const [saveTailoredWithImage, setSaveTailoredWithImage] = useState(false)
  const [centerResumes, setCenterResumes] = useState<
    Array<{
      id: number
      title: string
      fileName: string
      fileExt: string
      resumeKind?: string
      targetPlatform?: string | null
      targetJobId?: number | null
      targetTrackId?: number | null
      hasImageResume?: boolean
      imagePredatesSuggestion?: boolean
      active?: boolean
    }>
  >([])
  const [tailorResumeChoice, setTailorResumeChoice] = useState<{ scope: typeof reportScope; id: number | null } | null>(null)
  const chosenResumeId = tailorResumeChoice?.scope === reportScope ? tailorResumeChoice.id : null
  const selectedTailorResumeId = centerResumes.some((r) => r.id === chosenResumeId) ? chosenResumeId : null
  const setSelectedTailorResumeId = (id: number | null) => setTailorResumeChoice({ scope: reportScope, id })
  const [refreshingCompany, setRefreshingCompany] = useState(false)
  const [submittingReeval, setSubmittingReeval] = useState(false)

  const loadCenterResumes = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/resumes`, { cache: "no-store" })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && Array.isArray(data.resumes)) {
        const list = data.resumes as Array<{
          id: number
          title: string
          fileName: string
          fileExt: string
          resumeKind?: string
          targetPlatform?: string | null
          targetJobId?: number | null
          targetTrackId?: number | null
          hasImageResume?: boolean
          imagePredatesSuggestion?: boolean
          active?: boolean
        }>
        setCenterResumes(list)
      }
    } catch {
      // ignore
    }
  }, [])

  useEffect(() => {
    void loadCenterResumes()
  }, [loadCenterResumes])

  const [greetingModalJob, setGreetingModalJob] = useState<GreetingTargetJob | null>(null)
  const [greetingModalTrackId, setGreetingModalTrackId] = useState<number | null>(null)
  const [greetingModalDraft, setGreetingModalDraft] = useState<string>("")
  const [singleDeliverModalJob, setSingleDeliverModalJob] = useState<SingleDeliverTargetJob | null>(null)
  const [singleDeliverError, setSingleDeliverError] = useState<SingleDeliverFailure | null>(null)
  const [deliveringId, setDeliveringId] = useState<number | null>(null)
  const {
    isJobSending: isBgJobSending,
    startBossDeliver,
    startPlatformDeliver,
  } = useSingleDeliver()
  const deliveringJob = (id: number) => deliveringId === id || isBgJobSending(platform, id)

  const reportSeqRef = useRef(0)
  const poolSeqRef = useRef(0)
  const selectedJobIdRef = useRef(selectedJobId)
  selectedJobIdRef.current = selectedJobId
  const savedPolicyRef = useRef(policy)
  const policyVersionRef = useRef(0)
  const policyPendingRef = useRef(false)

  const applySavedPolicy = useCallback((next: AiAdvisorPolicy) => {
    savedPolicyRef.current = next
    setPolicy(next)
  }, [])

  const loadPool = useCallback(async (silent = false) => {
    if (poolViewKey !== poolViewRef.current) return
    const request = ++poolSeqRef.current
    const isCurrent = () => request === poolSeqRef.current && poolViewKey === poolViewRef.current
    const policyVersion = policyVersionRef.current
    try {
      if (!silent) setLoadingPool(true)
      const trackQs = selectedTrackId != null && selectedTrackId > 0 ? `?trackId=${selectedTrackId}` : ""
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/advisor/pool${trackQs}`, { cache: "no-store" })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      if (!isCurrent()) return
      const nextItems: AiAdvisorPoolItem[] = Array.isArray(data.items) ? data.items : []
      const nextInactiveItems: AiAdvisorPoolItem[] = Array.isArray(data.inactiveItems) ? data.inactiveItems : []
      setItems(nextItems)
      setInactiveItems(nextInactiveItems)
      setLoadedPoolKey(poolViewKey)
      if (data.counts) setCounts(data.counts)
      if (data.policy && policyVersion === policyVersionRef.current && !policyPendingRef.current) {
        applySavedPolicy(data.policy)
      }
      if (data.queueSummary) setQueueSummary(data.queueSummary)
      setAiConfigured(Boolean(data.aiConfigured))
      setWebSearchProvider(String(data.webSearchProvider || "NONE"))
      onPoolCountSync?.({
        total: Number(data.counts?.total ?? nextItems.length),
        active: Number(data.queueSummary?.activeTotal ?? data.counts?.active ?? 0),
      })
      const currentFilter = verdictFilterRef.current
      const pendingFocus = pendingFocusJobRef.current
      if (pendingFocus?.poolViewKey === poolViewKey) {
        pendingFocusJobRef.current = null
        const focusFilter = advisorFocusFilter(pendingFocus.jobId, nextItems, nextInactiveItems, currentFilter)
        if (focusFilter) {
          setVerdictFilter(focusFilter)
          setSelectedJobId(pendingFocus.jobId)
          setActiveStageTab("stage1")
          return
        }
      }

      let nextList = filterAdvisorItems(nextItems, nextInactiveItems, currentFilter)
      if (nextList.length === 0 && currentFilter !== "ALL") {
        setVerdictFilter("ALL")
        nextList = nextItems
      }
      setSelectedJobId((prev) => nextList.some((item) => item.jobId === prev)
        ? prev
        : nextList[0]?.jobId ?? null)
    } catch (e) {
      if (!silent && isCurrent()) {
        setNotice({ success: false, text: e instanceof Error ? `加载 AI 参谋池失败：${e.message}` : "加载 AI 参谋池失败" })
      }
    } finally {
      if (isCurrent()) setLoadingPool(false)
    }
  }, [applySavedPolicy, onPoolCountSync, platform, poolViewKey, selectedTrackId])

  useEffect(() => {
    void loadPool(false)
  }, [loadPool, externalRefreshSignal])

  // 加载当前求职岗位（或全局默认）偏好提示（复用岗位列表同款右侧抽屉 JD 技能荧光高亮与星级权重显示）
  useEffect(() => {
    const url =
      selectedTrackId != null && selectedTrackId > 0
        ? `${API_BASE}/api/tracks/${selectedTrackId}`
        : `${API_BASE}/api/scoring/profile`
    fetch(url, { cache: "no-store" })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        const p = data?.profile
        if (!p) return
        setPrefHint({
          homeCity: p.homeCity ?? null,
          coreSkills: Array.isArray(p.coreSkills) ? p.coreSkills : [],
          bonusSkills: Array.isArray(p.bonusSkills) ? p.bonusSkills : [],
          preferredDistricts: Array.isArray(p.preferredDistricts) ? p.preferredDistricts : [],
          expectedSalaryMinK: p.expectedSalaryMinK ?? null,
          expectedSalaryMaxK: p.expectedSalaryMaxK ?? null,
          dimensionWeights: p.dimensionStars ?? p.weights ?? {},
        })
      })
      .catch(() => {})
  }, [selectedTrackId])

  useEffect(() => {
    if (!focusJobId) return
    const focusFilter = advisorFocusFilter(focusJobId, items, inactiveItems, verdictFilterRef.current)
    pendingFocusJobRef.current = focusFilter ? null : { poolViewKey, jobId: focusJobId }
    if (focusFilter) setVerdictFilter(focusFilter)
    else if (loadedPoolKey === poolViewKey) void loadPool(true)
    setSelectedJobId(focusJobId)
    setActiveStageTab("stage1")
    onFocusConsumed?.()
  }, [focusJobId, inactiveItems, items, loadedPoolKey, loadPool, onFocusConsumed, poolViewKey])

  const loadSelectedReport = useCallback(async (jobId: number, background = false) => {
    const scope = reportScopeRef.current
    if (scope.jobId !== jobId || scope.trackId == null) return
    const seq = ++reportSeqRef.current
    const isCurrent = () => seq === reportSeqRef.current && reportScopeRef.current === scope
    try {
      if (!background) setLoadingReport(true)
      setReportError(null)
      const trackQs = `?trackId=${scope.trackId}`
      const [repRes, detailRes] = await Promise.allSettled([
        fetch(`${API_BASE}/api/scoring/${platform}/jobs/${jobId}/ai-report${trackQs}`, { cache: "no-store" }).then((r) => {
          if (!r.ok) throw new Error(`HTTP ${r.status}`)
          return r.json()
        }),
        fetch(`${API_BASE}/api/scoring/${platform}/recommendations/${jobId}${trackQs}`, { cache: "no-store" }).then((r) => (r.ok ? r.json() : null)),
      ])
      if (!isCurrent()) return
      if (detailRes.status === "fulfilled" && detailRes.value?.item) {
        setJobDetail(detailRes.value.item as BossJob)
      } else if (!background) {
        setJobDetail(null)
      }
      if (repRes.status === "rejected") throw repRes.reason
      const nextReport: AiDeepReport | undefined = repRes.value?.report
      if (!nextReport || (nextReport.jobId != null && nextReport.jobId !== jobId)) {
        throw new Error("报告响应与当前岗位不匹配")
      }
      setReport({ ...nextReport, jobId })
      setLoadedReportKey(scope.key)
    } catch (e) {
      if (isCurrent()) {
        if (!background) setReport(null)
        setReportError({ key: scope.key, message: e instanceof Error ? e.message : "请求失败" })
      }
    } finally {
      if (isCurrent()) setLoadingReport(false)
    }
  }, [platform])

  const handleTrackerChanged = (jobId: number, tracker: ApplicationTracker | null) => {
    setItems((prev) => prev.map((item) => item.jobId === jobId ? { ...item, tracker } : item))
    setReport((prev) => prev?.jobId === jobId ? { ...prev, tracker } : prev)
    setJobDetail((prev) => prev?.id === jobId ? { ...prev, tracker } : prev)
    void loadSelectedReport(jobId, true)
    void loadPool(true)
    onDataMutated?.()
  }

  const handleCompanyNotesChanged = (jobId: number, notes: SavedCompanyNotes) => {
    setReport((prev) => prev?.jobId === jobId ? withSavedCompanyNotes(prev, notes) : prev)
    const selected = selectedJobIdRef.current
    if (selected != null) void loadSelectedReport(selected, true)
    void loadPool(true)
  }

  // 订阅队列 SSE 实时进度（复用 visibility-aware 多路复用器，不占浏览器连接）
  useEffect(() => {
    let timer: number | undefined
    let opened = false
    let refreshReport = false
    const scheduleRefresh = () => {
      window.clearTimeout(timer)
      timer = window.setTimeout(() => {
        void loadPool(true)
        const jobId = selectedJobIdRef.current
        if (refreshReport && jobId != null) void loadSelectedReport(jobId)
        refreshReport = false
      }, 400)
    }
    const client = createSSEWithBackoff(`${API_BASE}/api/queue-center/stream`, {
      onOpen: () => {
        if (opened) {
          refreshReport = true
          scheduleRefresh()
        }
        opened = true
      },
      listeners: [
        {
          name: "ai-snapshot",
          handler: (ev: MessageEvent) => {
            try {
              const payload = JSON.parse(ev.data)
              if (payload.summary) setQueueSummary(payload.summary)
              if (payload.batchEnqueued) scheduleRefresh()
            } catch {}
          },
        },
        {
          name: "task-update",
          handler: (ev: MessageEvent) => {
            try {
              const payload = JSON.parse(ev.data)
              if (payload.summary) setQueueSummary(payload.summary)
              const task: AnalysisTask | undefined = payload.task
              const scope = reportScopeRef.current
              if (task?.sourceRowId === scope.jobId && task?.trackId === scope.trackId
                && task.status === "DONE" && getPlatformDescriptor(task.platform).platform === platform) {
                refreshReport = true
              }
              scheduleRefresh()
            } catch {}
          },
        },
      ],
    })
    return () => {
      window.clearTimeout(timer)
      client.close()
    }
  }, [loadPool, loadSelectedReport, platform])

  useEffect(() => {
    if (!selectedJobId) {
      setReport(null)
      setJobDetail(null)
      setDrawerOpen(false)
      return
    }
    void loadSelectedReport(selectedJobId)
  }, [reportScope, selectedJobId, loadSelectedReport])

  const filteredItems = useMemo(
    () => filterAdvisorItems(items, inactiveItems, verdictFilter),
    [items, inactiveItems, verdictFilter],
  )

  const { skippableSkipItems, trackedSkipCount, otherTrackSkipCount } = useMemo(() => {
    const skipItems = items.filter((item) => item.actionVerdict === "SKIP")
    const untracked = skipItems.filter((item) => !isItemActiveTracked(item))
    const skippable = untracked.filter((item) => !item.favoredInOtherTrack)
    return {
      skippableSkipItems: skippable,
      trackedSkipCount: skipItems.length - untracked.length,
      otherTrackSkipCount: untracked.length - skippable.length,
    }
  }, [items])

  const handleSelectVerdictFilter = (next: VerdictFilter) => {
    setVerdictFilter(next)
    const nextList = filterAdvisorItems(items, inactiveItems, next)
    if (!nextList.some((item) => item.jobId === selectedJobId)) {
      setSelectedJobId(nextList[0]?.jobId ?? null)
      setActiveStageTab("stage1")
    }
  }

  const copyText = async (key: string, text: string) => {
    if (!text) return
    try {
      await navigator.clipboard.writeText(text)
    } catch {
      const ta = document.createElement("textarea")
      ta.value = text
      document.body.appendChild(ta)
      ta.select()
      document.execCommand("copy")
      document.body.removeChild(ta)
    }
    setCopiedKey(key)
    setTimeout(() => setCopiedKey(null), 1600)
  }

  const updatePolicy = async (patch: Partial<AiAdvisorPolicy>) => {
    if (policyPendingRef.current) return
    policyPendingRef.current = true
    policyVersionRef.current++
    const next: AiAdvisorPolicy = { ...policy, ...patch }
    setPolicy(next)
    try {
      setSavingPolicy(true)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/advisor/policy`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(next),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.policy) {
        applySavedPolicy(data.policy)
        setNotice({ success: true, text: data.message || "已更新 AI 参谋策略" })
      } else {
        setPolicy(savedPolicyRef.current)
        setNotice({ success: false, text: data.message || "保存 AI 参谋策略失败" })
      }
    } catch {
      setPolicy(savedPolicyRef.current)
      setNotice({ success: false, text: "保存策略失败，请检查后端连接" })
    } finally {
      policyVersionRef.current++
      policyPendingRef.current = false
      setSavingPolicy(false)
    }
  }

  const requestEnqueueEligible = () => {
    if (enqueuingEligible || !aiConfigured || policy.eligibleUnanalyzedCount === 0) return
    confirmAiAction({
      title: `确认将达标岗位送入 AI 深度研判队列？`,
      description: `当前有 ${policy.eligibleUnanalyzedCount} 个符合门槛的待研判岗位，将按今日剩余额度依次调用大模型进行深度评估。`,
      note: "将调用已配置的外部大模型（若开启联网背调还会触发对应联网检索；个人敏感信息已先在本地脱敏）。",
      confirmLabel: "确认入队",
      onConfirm: () => void handleEnqueueEligible(),
    })
  }

  const requestReanalyzeJob = (jobId: number, title: string, description: string) => {
    confirmAiAction({
      title,
      description,
      note: "将调用已配置的外部大模型（若开启联网背调还会触发对应联网检索；个人敏感信息已先在本地脱敏）。",
      confirmLabel: "确认研判",
      onConfirm: () => void handleReanalyzeJob(jobId, false),
    })
  }

  const isZhilianUrl = (url?: string | null) => {
    if (!url) return false
    try {
      const host = new URL(url).hostname.toLowerCase()
      return host === "zhaopin.com" || host.endsWith(".zhaopin.com")
    } catch {
      return false
    }
  }

  const requestRefreshCompany = () => {
    const companyName = selectedPoolItem?.companyName || report?.companyName
    if (!companyName || refreshingCompany) return
    if (!report?.searchConfigured && platform === "zhilian") {
      void handleRefreshCompany()
      return
    }
    confirmAiAction({
      title: "确认刷新公司联网背调？",
      description: `将重新联网检索「${companyName}」公开信息${platform === "zhilian" ? "与智联公司/职Q名片" : ""}并刷新 14 天缓存。`,
      note: "按当前设置使用外部搜索服务或大模型联网查询企业公开信息。",
      confirmLabel: "确认刷新",
      onConfirm: () => void handleRefreshCompany(),
    })
  }

  const requestGenerateInterviewPrep = (jobId: number, force = false) => {
    confirmAiAction({
      title: force ? "确认重新生成 AI 面试攻略？" : "确认生成 AI 面试攻略与 STAR 腹稿？",
      description: `将结合「${selectedPoolItem?.jobName || "当前岗位"}」JD、研判风险点与脱敏简历，调用大模型生成高频考点、STAR 回答思路与反问策略。`,
      confirmLabel: force ? "确认重新生成" : "确认生成",
      onConfirm: () => void handleGenerateInterviewPrep(jobId, force),
    })
  }

  const requestGenerateResumeTailor = (jobId: number, force = false) => {
    confirmAiAction({
      title: force ? "确认重新生成一岗一策简历优化方案？" : "确认生成一岗一策简历优化方案？",
      description: `将结合所选简历母版（本机脱敏后）与「${selectedPoolItem?.jobName || "当前岗位"}」JD，调用大模型生成关键词对齐矩阵与改写建议（约 10–25 秒）。`,
      confirmLabel: force ? "确认重新生成" : "确认生成",
      onConfirm: () => void handleGenerateResumeTailor(jobId, force),
    })
  }

  const handleEnqueueEligible = async () => {
    if (enqueuingEligible) return
    try {
      setEnqueuingEligible(true)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/advisor/enqueue-eligible`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(selectedTrackId != null && selectedTrackId > 0 ? { trackId: selectedTrackId } : {}),
      })
      const data = await res.json().catch(() => ({}))
      setNotice({ success: Boolean(data.success), text: data.message || "操作完成" })
      if (data.summary) setQueueSummary(data.summary)
      await loadPool(true)
    } catch {
      setNotice({ success: false, text: "入队失败，请检查后端服务" })
    } finally {
      setEnqueuingEligible(false)
    }
  }

  const handleReanalyzeJob = async (jobId: number, forceRefreshCompany = false, explicitTrackId = effectiveTrackId) => {
    if (submittingReeval) return
    try {
      setSubmittingReeval(true)
      const res = await fetch(`${API_BASE}/api/scoring/analysis/tasks`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          platform,
          jobIds: [jobId],
          forceRefreshCompany,
          trackId: explicitTrackId,
        }),
      })
      const data = await res.json().catch(() => ({}))
      setNotice({ success: Boolean(data.success), text: data.message || "已提交重评" })
      await loadPool(true)
    } catch {
      setNotice({ success: false, text: "提交重评失败" })
    } finally {
      setSubmittingReeval(false)
    }
  }

  const handleRetryTask = async (taskId: number) => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/analysis/tasks/${taskId}/retry`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      setNotice({ success: Boolean(data.success), text: data.message || "已重新排队" })
      await loadPool(true)
    } catch {
      setNotice({ success: false, text: "重试任务失败" })
    }
  }

  const handleRefreshCompany = async () => {
    const companyName = selectedPoolItem?.companyName || report?.companyName
    if (!companyName || refreshingCompany) return
    try {
      setRefreshingCompany(true)
      const res = await fetch(`${API_BASE}/api/scoring/company-research/refresh`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          companyName,
          industry: selectedPoolItem?.industry || "",
          cityHint: selectedPoolItem?.location || "",
          platform,
          jobId: selectedJobId != null ? String(selectedJobId) : "",
          jobKey: report?.jobKey || "",
        }),
      })
      const data = await res.json().catch(() => ({}))
      setNotice({ success: Boolean(data.success), text: data.message || "公司背调刷新完成" })
      if (data.success && selectedJobId) {
        await loadSelectedReport(selectedJobId)
      }
    } catch {
      setNotice({ success: false, text: "刷新公司背调失败" })
    } finally {
      setRefreshingCompany(false)
    }
  }

  const handleGenerateInterviewPrep = async (jobId: number, force = false) => {
    if (generatingPrep) return
    const scope = reportScope
    if (scope.jobId !== jobId || scope.trackId == null) return
    const isCurrent = () => scope === reportScopeRef.current
    try {
      setPreparingScope(scope)
      setNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${jobId}/interview-prep`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          force,
          trackId: scope.trackId,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!isCurrent()) return
      if (!res.ok || !data.success) {
        setNotice({ success: false, text: data.message || "生成面试攻略失败" })
        return
      }
      const pack: InterviewPrepPack = data.interviewPrep
      setReport((prev) => (prev?.jobId === jobId ? { ...prev, interviewPrep: pack } : prev))
      void loadSelectedReport(jobId, true)
      setReportRefreshSeq((n) => n + 1)
      setNotice({ success: true, text: data.message || "已生成专属面试攻略与 STAR 腹稿" })
      await loadPool(true)
    } catch {
      if (isCurrent()) setNotice({ success: false, text: "生成面试攻略请求超时或失败，请检查模型配置后重试" })
    } finally {
      setPreparingScope((prev) => prev === scope ? null : prev)
    }
  }

  const downloadMarkdown = async (filename: string, content: string, includeLocalContact = false) => {
    if (!content) return
    const payload = includeLocalContact ? buildLocalExportMarkdown(content) : content
    const res = await exportTextFile(filename, payload, {
      mimeType: "text/markdown;charset=utf-8",
      fallbackExt: "md",
    })
    if (!res.ok) {
      setNotice({ success: false, text: res.error })
      return
    }
    if (res.cancelled) return
    setNotice({
      success: true,
      text:
        res.method === "desktop-dialog" && res.path
          ? `已保存文件：${res.path}`
          : `已导出「${res.fileName}」，请前往系统「下载」目录查看。`,
    })
  }

  const handleGenerateResumeTailor = async (jobId: number, force = false) => {
    if (generatingTailor) return
    const scope = reportScope
    if (scope.jobId !== jobId || scope.trackId == null) return
    const isCurrent = () => scope === reportScopeRef.current
    try {
      setTailoringScope(scope)
      setNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${jobId}/resume-tailor`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          force,
          ...(selectedTailorResumeId ? { resumeId: selectedTailorResumeId } : {}),
          trackId: scope.trackId,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!isCurrent()) return
      if (!res.ok || !data.success) {
        setNotice({ success: false, text: data.message || "生成简历优化方案失败" })
        return
      }
      const pack: ResumeTailorPack = data.resumeTailor
      setReport((prev) => (prev?.jobId === jobId ? { ...prev, resumeTailor: pack } : prev))
      void loadSelectedReport(jobId, true)
      void loadCenterResumes()
      setReportRefreshSeq((n) => n + 1)
      setNotice({
        success: true,
        text: data.message || "已生成一岗一策简历优化方案，并已自动同步存入「简历中心 → AI 简历优化」",
      })
      await loadPool(true)
    } catch {
      if (isCurrent()) setNotice({ success: false, text: "生成简历优化方案请求超时或失败，请检查模型配置后重试" })
    } finally {
      setTailoringScope((prev) => prev === scope ? null : prev)
    }
  }

  const handlePrintCenterTailored = async (resumeId: number, fallbackTitle: string) => {
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${resumeId}`)
      const data = await res.json().catch(() => ({}))
      const md = (data?.draft?.structuredMarkdown || data?.sanitizedText || "").trim()
      if (!md) {
        setNotice({ success: false, text: "未读取到该定制版本的正文内容" })
        return
      }
      const error = printTailoredResumeMarkdown(data?.resume?.title || fallbackTitle, md)
      if (error) setNotice({ success: false, text: error })
    } catch {
      setNotice({ success: false, text: "读取简历中心定制版失败" })
    }
  }

  const handleSaveStage3ToResumeCenter = async () => {
    if (!selectedPoolItem || !report?.resumeTailor || savingTailoredToCenter) return
    const md = (report.resumeTailor.tailoredResumeMarkdown || report.resumeTailor.markdownExport || "").trim()
    if (!md) {
      setNotice({ success: false, text: "当前微调方案缺少可保存的定制正文" })
      return
    }
    const existingSaved = centerResumes.find(
      (r) =>
        r.resumeKind === "TAILORED" &&
        r.targetJobId === selectedPoolItem.jobId &&
        (r.targetTrackId ?? null) === effectiveTrackId &&
        (!r.targetPlatform || r.targetPlatform.toLowerCase() === platform.toLowerCase())
    )
    const parentId = report.resumeTailor.sourceResumeId ?? null
    const sourceGreeting = greetingEdit?.key === reportScope.key
      ? greetingEdit.text
      : report.resumeTailor.explicitSourceResume ? "" : draftGreeting
    const url = parentId
      ? `${API_BASE}/api/resumes/${parentId}/save-tailored`
      : `${API_BASE}/api/resumes/save-tailored`
    const suggestedTitle = selectedPoolItem.companyName
      ? `${selectedPoolItem.companyName}·${selectedPoolItem.jobName || "岗位"}（简历优化）`
      : `${selectedPoolItem.jobName || "岗位"}（简历优化）`

    setSavingTailoredToCenter(true)
    setNotice(null)
    try {
      const res = await fetch(url, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          title: suggestedTitle.slice(0, 60),
          targetPlatform: platform,
          targetJobId: selectedPoolItem.jobId,
          targetTrackId: effectiveTrackId,
          targetJobTitle: selectedPoolItem.jobName || "",
          targetCompanyName: selectedPoolItem.companyName || "",
          tailoredMarkdown: md,
          summaryText: sourceGreeting.trim(),
          autoRenderImage: saveTailoredWithImage,
          overwriteResumeId: existingSaved?.id ?? null,
          tailorReport: {
            sourceResumeId: parentId,
            sourceResumeTitle: report.resumeTailor.sourceResumeTitle,
            sourceResumeUpdatedAt: report.resumeTailor.sourceResumeUpdatedAt,
            sourceJobInputHash: report.resumeTailor.sourceJobInputHash,
            generatedAt: report.resumeTailor.generatedAt,
            modelUsed: report.resumeTailor.modelUsed,
            targetPlatform: platform,
            targetJobId: selectedPoolItem.jobId,
            targetTrackId: effectiveTrackId,
            targetJobTitle: selectedPoolItem.jobName,
            targetCompanyName: selectedPoolItem.companyName,
            targetPositioning: report.resumeTailor.targetPositioning,
            tailoredSummary: report.resumeTailor.tailoredSummary,
            tailoredGreeting: sourceGreeting.trim(),
            tailoredMarkdown: md,
            priorityOrder: report.resumeTailor.priorityOrder ?? [],
            rewriteSuggestions: report.resumeTailor.rewriteSuggestions ?? [],
            keywordAlignments: report.resumeTailor.keywordAlignments ?? [],
            trimSuggestions: report.resumeTailor.trimSuggestions ?? [],
          },
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ success: false, text: data.message || "存入简历中心失败" })
        return
      }
      await loadCenterResumes()
      setNotice({
        success: true,
        text:
          data.message ||
          (platformDesc.deliveryMode === "CHAT_GREETING"
            ? "已存入「简历中心 → AI 简历优化」！后续点「打招呼」将自动优先匹配该方案与配套图片。"
            : "已存入「简历中心 → AI 简历优化」，可随时前往查看对照或导出！"),
      })
    } catch {
      setNotice({ success: false, text: "存入简历中心请求失败，请确认后端服务正常" })
    } finally {
      setSavingTailoredToCenter(false)
    }
  }

  const handleOpenGreetingConfirm = async (overrideJob?: BossJob | null, overrideGreeting?: string, explicitTrackId?: number | null) => {
    const base = overrideJob || selectedPoolItem
    if (!base) return
    const targetId = "jobId" in base ? base.jobId : base.id
    if (deliveringId != null || isBgJobSending(platform, targetId)) return
    if (platform === "boss" && platformDesc.supportsSingleDeliver) {
      const targetTrackId = explicitTrackId ?? (overrideJob ? overrideJob.bestTrackId : null) ?? effectiveTrackId
      setGreetingModalTrackId(targetTrackId)
      const editedGreeting = targetId === selectedJobId && targetTrackId === effectiveTrackId && report && draftGreeting.trim() !== (report.tailoredGreeting || "").trim()
        ? draftGreeting : ""
      setGreetingModalDraft((overrideGreeting ?? editedGreeting).trim())
      setGreetingModalJob({
        id: targetId,
        jobName: base.jobName,
        companyName: base.companyName,
        salary: base.salary,
        location: base.location,
        hrName: ("hrName" in base ? base.hrName : undefined) ?? jobDetail?.hrName,
        jobUrl: ("jobUrl" in base ? base.jobUrl : undefined) ?? jobDetail?.jobUrl,
        deliveryStatus: base.deliveryStatus,
      })
      return
    }
    if (platformDesc.supportsSingleDeliver) {
      setSingleDeliverError(null)
      setSingleDeliverModalJob({
        id: targetId,
        trackId: explicitTrackId ?? overrideJob?.bestTrackId ?? effectiveTrackId,
        jobName: base.jobName,
        companyName: base.companyName,
        salary: base.salary,
        location: base.location,
        jobUrl: ("jobUrl" in base ? base.jobUrl : undefined) ?? jobDetail?.jobUrl,
        deliveryStatus: base.deliveryStatus,
      })
      return
    }
    const targetUrl = ("jobUrl" in base ? base.jobUrl : undefined) ?? jobDetail?.jobUrl
    if (targetUrl) {
      void openInControlledBrowser(targetUrl, platform)
    } else {
      setNotice({ success: false, text: `该${platformDesc.shortLabel}岗位暂无原页链接，请核对详情` })
    }
  }

  const handleMarkDeliveredManual = async (target?: { id: number }) => {
    const targetId = target?.id ?? selectedPoolItem?.jobId
    if (!targetId || deliveringId != null) return
    try {
      setDeliveringId(targetId)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${targetId}/mark-delivered`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && data.success)
      setNotice({
        success: ok,
        text: data.message || (ok ? `已标记为「${platformDesc.deliverDoneLabel}」并加入投后追踪` : "标记已投递失败"),
      })
      if (ok) {
        await loadSelectedReport(targetId, true)
        await loadPool(true)
        onDataMutated?.()
      }
    } catch {
      setNotice({ success: false, text: "标记已投递失败，请检查后端连接" })
    } finally {
      setDeliveringId(null)
    }
  }

  const handleUnmarkDeliveredManual = async (target?: { id: number }) => {
    const targetId = target?.id ?? selectedPoolItem?.jobId
    if (!targetId || deliveringId != null) return
    try {
      setDeliveringId(targetId)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${targetId}/unmark-delivered`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && data.success)
      setNotice({
        success: ok,
        text: data.message || (ok ? `已撤销「${platformDesc.deliverDoneLabel}」标记并恢复为未投递` : "撤销标记失败"),
      })
      if (ok) {
        await loadSelectedReport(targetId, true)
        await loadPool(true)
        onDataMutated?.()
      }
    } catch {
      setNotice({ success: false, text: "撤销标记失败，请检查后端连接" })
    } finally {
      setDeliveringId(null)
    }
  }

  const handleConfirmSingleDeliver = async (target: SingleDeliverTargetJob) => {
    if (deliveringId != null) return
    setSingleDeliverError(null)
    const started = await startPlatformDeliver(platform, target)
    if (started.accepted) {
      setSingleDeliverModalJob(null)
      setSingleDeliverError(null)
    } else {
      setSingleDeliverError({
        text: started.error || "已有发送请求正在处理",
        unconfirmed: false,
      })
    }
  }

  const handleSetPoolItemStatus = async (target: AiAdvisorPoolItem, nextStatus: "IGNORED" | "ACTIVE") => {
    if (updatingObsId != null || batchIgnoringSkip) return
    const current = items.find((item) => item.jobId === target.jobId) ?? target
    if (nextStatus === "IGNORED" && isAwaitingFirstReport(current)) return
    try {
      setUpdatingObsId(target.jobId)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${target.jobId}/observation-status`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ status: nextStatus }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setIgnoreTrackedTarget(null)
        const recovery = isFailedOnlyPoolItem(current) ? "岗位列表 → 已忽略/关闭" : "已忽略/停招"
        setNotice({
          success: true,
          text:
            nextStatus === "IGNORED"
              ? `已忽略「${target.jobName || "该岗位"}」，可在「${recovery}」随时恢复`
              : `已将「${target.jobName || "该岗位"}」恢复到决策池`,
          privacyText:
            nextStatus === "IGNORED"
              ? `已忽略该岗位，可在「${recovery}」随时恢复`
              : "已将该岗位恢复到决策池",
        })
        if (nextStatus === "IGNORED") {
          emitJobFeedbackPrompt({
            platform,
            jobId: target.jobId,
            trackId: selectedTrackId ?? null,
            actionType: "IGNORE",
            jobName: target.jobName,
            companyName: target.companyName,
          })
        }
        await loadPool(true)
        onDataMutated?.()
      } else {
        setIgnoreTrackedTarget(null)
        setNotice({ success: false, text: data.message || "更新岗位状态失败" })
      }
    } catch {
      setIgnoreTrackedTarget(null)
      setNotice({ success: false, text: "更新岗位状态失败，请检查后端连接" })
    } finally {
      setUpdatingObsId(null)
    }
  }

  const handleBatchIgnoreSkip = async () => {
    if (batchIgnoringSkip || skippableSkipItems.length === 0) return
    setBatchIgnoringSkip(true)
    let succeeded = 0
    let failed = 0
    try {
      for (const item of skippableSkipItems) {
        try {
          const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${item.jobId}/observation-status`, {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ status: "IGNORED" }),
          })
          const data = await res.json().catch(() => ({}))
          if (res.ok && data.success) succeeded++
          else failed++
        } catch {
          failed++
        }
      }
      setConfirmIgnoreAllSkipOpen(false)
      setNotice({
        success: failed === 0,
        text:
          failed === 0
            ? `已忽略 ${succeeded} 个建议跳过岗，可在「已忽略/停招」随时恢复`
            : `已忽略 ${succeeded} 个跳过岗，${failed} 个更新失败`,
      })
      if (succeeded > 0) {
        await loadPool(true)
        onDataMutated?.()
      }
    } finally {
      setBatchIgnoringSkip(false)
    }
  }

  const handleToggleIgnoreJob = async (target: BossJob) => {
    const nextStatus = target.userIgnored || target.observationStatus === "IGNORED" ? "ACTIVE" : "IGNORED"
    const poolItem = items.find((item) => item.jobId === target.id)
    if (updatingObsId != null || batchIgnoringSkip) return
    if (nextStatus === "IGNORED" && isAwaitingFirstReport(poolItem)) return
    try {
      setUpdatingObsId(target.id)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${target.id}/observation-status`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ status: nextStatus }),
      })
      const data = await res.json().catch(() => ({}))
      setNotice({
        success: Boolean(data.success),
        text: res.ok && data.success && nextStatus === "IGNORED" && isFailedOnlyPoolItem(poolItem)
          ? "已忽略，可在「岗位列表 → 已忽略/关闭」随时恢复"
          : data.message || "岗位状态已更新",
      })
      if (data.success) {
        if (nextStatus === "IGNORED") {
          emitJobFeedbackPrompt({
            platform,
            jobId: target.id,
            trackId: selectedTrackId ?? null,
            actionType: "IGNORE",
            jobName: target.jobName,
            companyName: target.companyName,
          })
        }
        await loadSelectedReport(target.id)
        await loadPool(true)
        onDataMutated?.()
      }
    } catch {
      setNotice({ success: false, text: "更新岗位忽略状态失败" })
    } finally {
      setUpdatingObsId(null)
    }
  }

  const handleMarkJobClosed = async (target: BossJob) => {
    try {
      setUpdatingObsId(target.id)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${target.id}/observation-status`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ status: "CLOSED_CONFIRMED" }),
      })
      const data = await res.json().catch(() => ({}))
      setNotice({ success: Boolean(data.success), text: data.message || "已标记停招归档" })
      if (data.success) {
        await loadSelectedReport(target.id)
        await loadPool(true)
        onDataMutated?.()
      }
    } catch {
      setNotice({ success: false, text: "标记停招归档失败" })
    } finally {
      setUpdatingObsId(null)
    }
  }

  const handleQuickBlacklistCompany = async (companyName?: string) => {
    const name = (companyName || "").trim()
    if (!name) return
    try {
      setBlacklistingCompany(name)
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ value: name, type: "company" }),
      })
      const data = await res.json().catch(() => ({}))
      const ok = res.ok && data.success !== false
      setNotice({
        success: ok,
        text: ok
          ? data.message || `已将「${name}」加入公司黑名单`
          : data.message || `加入公司黑名单失败（HTTP ${res.status}）`,
        privacyText: ok ? "已加入公司黑名单" : "加入公司黑名单失败",
      })
      if (ok) {
        emitJobFeedbackPrompt({
          platform,
          trackId: selectedTrackId ?? null,
          jobId: jobDetail?.companyName?.trim() === name ? jobDetail.id : null,
          actionType: "BLACKLIST_COMPANY",
          companyName: name,
        })
        await loadPool(true)
        onDataMutated?.()
      }
    } catch {
      setNotice({ success: false, text: "加入公司黑名单失败" })
    } finally {
      setBlacklistingCompany(null)
    }
  }

  const handleConfirmDeliver = async (target: GreetingTargetJob, options: GreetingDeliveryOptions) => {
    const started = await startBossDeliver(target, options)
    if (started.accepted) {
      setGreetingModalJob(null)
      return null
    }
    return started.error || "已有发送请求正在处理"
  }

  const deliverRefreshRef = useRef({ loadPool, loadSelectedReport, onDataMutated })
  deliverRefreshRef.current = { loadPool, loadSelectedReport, onDataMutated }

  useEffect(() => {
    const onDeliverFinished = (event: Event) => {
      const detail = (event as CustomEvent<SingleDeliverFinishedDetail>).detail
      if (!detail || detail.platform !== platform) return
      void deliverRefreshRef.current.loadPool(true)
      if (selectedJobIdRef.current === detail.jobId) {
        void deliverRefreshRef.current.loadSelectedReport(detail.jobId, true)
      }
      deliverRefreshRef.current.onDataMutated?.()
    }
    window.addEventListener(SINGLE_DELIVER_FINISHED_EVENT, onDeliverFinished)
    return () => window.removeEventListener(SINGLE_DELIVER_FINISHED_EVENT, onDeliverFinished)
  }, [platform])

  const thresholdLabel = policy.autoRule === "SCORE" ? "规则分至少 " + (policy.autoMinScore ?? 85) : policy.autoGrades.join("/") + " 级"
  const signals = report?.signals
  const benchmark = signals?.marketBenchmark
  const vMeta = verdictMeta(signals?.actionVerdict || selectedPoolItem?.actionVerdict)
  const isDelivered = selectedPoolItem?.deliveryStatus === "已投递"
  const isClosed = Boolean(selectedPoolItem?.platformClosed) || selectedPoolItem?.observationStatus === "CLOSED_CONFIRMED"

  // 计算本地薪资标尺图钉位置（0~100%）
  const marketPinPct = useMemo(() => {
    if (!benchmark) return 50
    if (benchmark.percentileRank != null) {
      return Math.max(6, Math.min(96, Math.round(benchmark.percentileRank * 100)))
    }
    return 50
  }, [benchmark])

  return (
    <div className="space-y-4">
      {/* 1. 紧凑单行入池与行动栏（高级策略与提示词已收口至「设置 → AI 策略与提示词」） */}
      <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] px-4 py-2.5 shadow-[0_1px_2px_rgba(15,23,42,0.06)] space-y-2.5">
        <div className="flex flex-wrap items-center justify-between gap-2.5">
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <div className="inline-flex items-center gap-2 font-semibold text-foreground select-none mr-1">
              <Switch
                id="aiAdvisorAutoEnabled"
                size="sm"
                checked={policy.autoEnabled}
                disabled={savingPolicy}
                onCheckedChange={(checked) => updatePolicy({ autoEnabled: checked })}
                aria-label="自动研判入池"
              />
              <label htmlFor="aiAdvisorAutoEnabled" className="cursor-pointer">
                自动研判入池
              </label>
            </div>

            <Tooltip content="点击前往「设置 → AI 策略与提示词」调整入池等级、每日上限与并发数">
              <Link
                href="/env-config?tab=ai-policy"
                className="inline-flex items-center gap-1.5 rounded-full border border-slate-200 dark:border-white/10 bg-slate-50 dark:bg-white/5 px-2.5 py-0.5 text-[11px] font-medium text-muted-foreground hover:border-violet-400/60 hover:text-violet-700 dark:hover:text-violet-300 transition-colors tabular-nums"
              >
                <span>{thresholdLabel}</span>
                <span className="opacity-40">·</span>
                <span>
                  今日 <strong className="text-foreground">{policy.todayQuotaUsed ?? policy.todayAnalyzedCount}</strong>/{policy.dailyLimit === 0 ? "不限" : `${policy.dailyLimit} 岗`}
                </span>
                {(policy.concurrency ?? 1) > 1 && (
                  <>
                    <span className="opacity-40">·</span>
                    <span>{policy.concurrency} 并发</span>
                  </>
                )}
              </Link>
            </Tooltip>

            <Tooltip content="点击前往「设置 → 大模型与联网」开关模型原生联网背调（14 天本地缓存）">
              <Link
                href="/env-config?tab=ai"
                className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors ${
                  webSearchProvider !== "NONE"
                    ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300"
                    : "border-slate-200 dark:border-white/10 bg-slate-50 dark:bg-white/5 text-muted-foreground hover:text-foreground"
                }`}
              >
                <Globe className="h-3 w-3" />
                背调：{searchProviderLabel(webSearchProvider)}
              </Link>
            </Tooltip>

            <span
              className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[11px] font-medium tabular-nums ${
                queueSummary.activeTotal > 0
                  ? "border-violet-500/35 bg-violet-500/12 text-violet-700 dark:text-violet-300"
                  : "border-slate-200 dark:border-white/10 bg-slate-50 dark:bg-white/5 text-muted-foreground"
              }`}
            >
              {queueSummary.activeTotal > 0 ? (
                <>
                  <Loader2 className="h-3 w-3 animate-spin" />
                  运行中 {queueSummary.running} · 排队 {queueSummary.queued}
                </>
              ) : (
                <>队列空闲 · 已研判 {counts.evaluated} 岗</>
              )}
            </span>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <Tooltip content="前往「设置 → AI 策略与提示词」配置入池等级、每日额度及研判提示词">
              <Link
                href="/env-config?tab=ai-policy"
                className="inline-flex h-8 items-center gap-1.5 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 px-2.5 text-xs font-medium text-muted-foreground hover:border-violet-400/60 hover:text-violet-700 dark:hover:text-violet-300 transition-colors"
              >
                <SlidersHorizontal className="h-3.5 w-3.5 text-violet-600 dark:text-violet-400" />
                <span>策略与提示词</span>
              </Link>
            </Tooltip>
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={enqueuingEligible || !aiConfigured || policy.eligibleUnanalyzedCount === 0}
              onClick={requestEnqueueEligible}
              className="h-8 text-xs border-violet-500/35 text-violet-700 dark:text-violet-300 hover:bg-violet-500/10"
            >
              {enqueuingEligible ? (
                <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
              ) : (
                <Sparkles className="mr-1.5 h-3.5 w-3.5" />
              )}
              扫描未分析 {thresholdLabel} 岗入队 ({policy.eligibleUnanalyzedCount})
            </Button>
            {onNavigateToJobs && (
              <Button type="button" size="sm" variant="outline" onClick={onNavigateToJobs} className="h-8 text-xs">
                + 去岗位列表手动选岗
              </Button>
            )}
          </div>
        </div>

        {!aiConfigured && (
          <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200 flex items-center justify-between gap-2">
            <span>尚未配置大模型 API（BASE_URL / API_KEY / MODEL），配置完成后即可一键运行 AI 参谋研判。</span>
            <Link href="/env-config" className="font-semibold underline shrink-0">
              去环境配置 →
            </Link>
          </div>
        )}

        {notice && (
          <div
            className={`rounded-xl border px-3 py-2 text-xs flex items-center justify-between gap-2 ${
              notice.tone === "warn"
                ? "border-amber-500/35 bg-amber-500/10 text-amber-900 dark:text-amber-200"
                : notice.success
                ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300"
                : "border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300"
            }`}
          >
            <span>{privacyMode ? notice.privacyText ?? notice.text : notice.text}</span>
            <button type="button" onClick={() => setNotice(null)} className="opacity-70 hover:opacity-100">
              ×
            </button>
          </div>
        )}
      </div>

      {/* 2. 主副双栏工作台（左决策清单 + 右全宽攻防作战档案） */}
      {loadingPool && items.length === 0 && inactiveItems.length === 0 ? (
        <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] py-20 flex flex-col items-center justify-center gap-2 text-xs text-muted-foreground">
          <img
            src="/whale-running.webp"
            alt=""
            draggable={false}
            aria-hidden="true"
            className="whale-only h-16 w-auto object-contain mb-1"
          />
          <Loader2 className="whale-hide h-5 w-5 animate-spin text-violet-500" />
          <span>加载 AI 参谋决策池...</span>
        </div>
      ) : items.length === 0 && verdictFilter !== "INACTIVE" ? (
        <div className="rounded-2xl border border-dashed border-violet-400/50 bg-white dark:bg-[#171d29] p-10 text-center space-y-4">
          <div className="celadon-hide whale-hide mx-auto flex h-12 w-12 items-center justify-center rounded-2xl bg-violet-600/12 text-violet-600 dark:text-violet-400">
            <Brain className="h-6 w-6" />
          </div>
          <div className="celadon-only pointer-events-none select-none" aria-hidden="true">
            <img
              src="/celadon-empty-scroll.png"
              alt=""
              className="mx-auto h-36 w-auto object-contain opacity-95"
            />
          </div>
          <div className="whale-only pointer-events-none select-none" aria-hidden="true">
            <img
              src="/whale-empty-note.webp"
              alt=""
              draggable={false}
              className="mx-auto h-32 w-auto object-contain opacity-95"
            />
          </div>
          <div className="space-y-1.5 max-w-xl mx-auto">
            <h3 className="celadon-serif text-base font-bold text-foreground">
              {inactiveItems.length > 0 ? "当前活跃决策池已清空" : "AI 参谋决策池还是空的"}
            </h3>
            <p className="text-xs text-muted-foreground leading-6">
              开启上方「自动研判入池」后，增量快扫发现的 S/A 级优质岗位会自动进入这里深度研判；你也可以现在一键把库里未分析的{" "}
              <strong className="text-foreground">{policy.eligibleUnanalyzedCount}</strong> 个{" "}
              {thresholdLabel}岗位送入队列，或在「岗位列表」中手动挑岗分析。
            </p>
          </div>
          <div className="flex flex-wrap items-center justify-center gap-2.5">
            <Button
              type="button"
              size="sm"
              disabled={enqueuingEligible || !aiConfigured || policy.eligibleUnanalyzedCount === 0}
              onClick={requestEnqueueEligible}
              className="h-9 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
            >
              <Sparkles className="mr-1.5 h-3.5 w-3.5" />
              立即研判未分析 {thresholdLabel}岗位 ({policy.eligibleUnanalyzedCount})
            </Button>
            {inactiveItems.length > 0 && (
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => handleSelectVerdictFilter("INACTIVE")}
                className="h-9 px-4 text-xs"
              >
                <EyeOff className="mr-1.5 h-3.5 w-3.5" />
                查看已忽略/停招 ({inactiveItems.length})
              </Button>
            )}
            {onNavigateToJobs && (
              <Button type="button" size="sm" variant="outline" onClick={onNavigateToJobs} className="h-9 px-4 text-xs">
                去岗位列表挑岗 →
              </Button>
            )}
          </div>
        </div>
      ) : (
        <div className="grid grid-cols-1 lg:grid-cols-[330px_1fr] gap-4 items-start">
          {/* 左侧：推荐决策清单 */}
          <aside className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] overflow-hidden shadow-[0_1px_2px_rgba(15,23,42,0.06)] lg:sticky lg:top-4">
            <div className="px-3.5 pt-3 pb-2.5 border-b border-slate-100 dark:border-white/10 space-y-2.5">
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-bold text-foreground">AI 参谋决策池 ({counts.total})</span>
                <span className="text-[11px] text-muted-foreground">按行动优先级排序</span>
              </div>
              <div className="flex flex-wrap gap-1.5">
                {([
                  { key: "ALL", label: `全部 ${counts.total}` },
                  { key: "GO", label: `优先投 ${counts.GO}` },
                  { key: "VERIFY", label: `先核实 ${counts.VERIFY}` },
                  { key: "BACKUP", label: `保底 ${counts.BACKUP}` },
                  { key: "SKIP", label: `跳过 ${counts.SKIP}` },
                  ...(counts.active > 0 ? [{ key: "ACTIVE", label: `队列 ${counts.active}` }] : []),
                  ...((counts.tracked ?? 0) > 0 ? [{ key: "TRACKED", label: `跟进中 ${counts.tracked}` }] : []),
                  ...((counts.interviewing ?? 0) > 0 ? [{ key: "INTERVIEW", label: `面试中 ${counts.interviewing}` }] : []),
                  ...(counts.interviewPrep > 0 ? [{ key: "PREP", label: `已备腹稿 ${counts.interviewPrep}` }] : []),
                  ...((counts.inactive ?? inactiveItems.length) > 0 || verdictFilter === "INACTIVE"
                    ? [{ key: "INACTIVE", label: `已忽略/停招 ${counts.inactive ?? inactiveItems.length}` }]
                    : []),
                ] as Array<{ key: VerdictFilter; label: string }>).map((chip) => (
                  <button
                    key={chip.key}
                    type="button"
                    onClick={() => handleSelectVerdictFilter(chip.key)}
                    className={`rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors cursor-pointer ${
                      verdictFilter === chip.key
                        ? "border-slate-900 bg-slate-900 text-white dark:border-violet-500 dark:bg-violet-600"
                        : "border-slate-200 dark:border-white/10 bg-slate-50 dark:bg-white/5 text-slate-600 dark:text-slate-300 hover:bg-slate-100"
                    }`}
                  >
                    {chip.label}
                  </button>
                ))}
              </div>

              {verdictFilter === "SKIP" && skippableSkipItems.length > 0 && (
                <div className="flex items-center justify-between gap-2 rounded-lg border border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/[0.03] px-2.5 py-1.5 text-[11px]">
                  <span className="text-muted-foreground truncate">
                    可清理 {skippableSkipItems.length} 个建议跳过岗
                  </span>
                  <button
                    type="button"
                    disabled={batchIgnoringSkip || updatingObsId != null}
                    onClick={() => setConfirmIgnoreAllSkipOpen(true)}
                    className="shrink-0 font-medium text-rose-600 dark:text-rose-400 hover:underline disabled:opacity-40"
                  >
                    一键忽略全部
                  </button>
                </div>
              )}
            </div>

            <div className="divide-y divide-slate-100 dark:divide-white/[0.06] max-h-[calc(100vh-230px)] overflow-y-auto">
              {filteredItems.length === 0 ? (
                <div className="py-10 text-center text-xs text-muted-foreground">当前分组下暂无岗位</div>
              ) : (
                filteredItems.map((it) => {
                  const active = it.jobId === selectedJobId
                  const vm = verdictMeta(it.actionVerdict)
                  const isViewingInactive = verdictFilter === "INACTIVE"
                  const itemTracked = isItemActiveTracked(it)
                  const ignoreBlocked = isAwaitingFirstReport(it)
                  return (
                    <div
                      key={it.jobId}
                      role="button"
                      tabIndex={0}
                      onClick={() => {
                        setSelectedJobId(it.jobId)
                        setActiveStageTab("stage1")
                      }}
                      onKeyDown={(e) => {
                        if (e.target === e.currentTarget && (e.key === "Enter" || e.key === " ")) {
                          e.preventDefault()
                          setSelectedJobId(it.jobId)
                          setActiveStageTab("stage1")
                        }
                      }}
                      className={`group px-3.5 py-3 cursor-pointer transition-colors border-l-[3px] space-y-1.5 ${
                        active
                          ? "bg-violet-500/[0.07] dark:bg-violet-500/15 border-l-violet-600"
                          : "border-l-transparent hover:bg-slate-50/90 dark:hover:bg-white/[0.03]"
                      }`}
                    >
                      <div className="flex items-start justify-between gap-2">
                        <div className="min-w-0">
                          <div className="text-[13px] font-bold text-foreground leading-snug line-clamp-1">
                            {it.jobName || "未命名岗位"}
                          </div>
                          <div className="text-[11px] text-muted-foreground truncate mt-0.5">
                            {it.companyName || "未知公司"} · <span className="font-semibold text-emerald-700 dark:text-emerald-400 privacy-mask">{it.salary || "-"}</span>
                          </div>
                        </div>
                        {it.evaluated && it.aiScore != null ? (
                          <span className={`shrink-0 rounded-lg border px-1.5 py-0.5 text-[11px] font-bold tabular-nums ${gradePillClass(it.aiGrade)}`}>
                            {it.aiGrade} · {it.aiScore.toFixed(1)}
                          </span>
                        ) : it.activeTask ? (
                          <span className="shrink-0 inline-flex items-center gap-1 rounded-lg bg-violet-500/12 px-1.5 py-0.5 text-[10.5px] font-medium text-violet-700 dark:text-violet-300">
                            <Loader2 className="h-3 w-3 animate-spin" /> 研判中
                          </span>
                        ) : it.lastFailedTask ? (
                          <span className="shrink-0 rounded-lg bg-rose-500/12 px-1.5 py-0.5 text-[10.5px] font-medium text-rose-700 dark:text-rose-300">
                            失败
                          </span>
                        ) : (
                          <span className="shrink-0 rounded-lg bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 text-[10.5px] font-medium text-muted-foreground">
                            待研判
                          </span>
                        )}
                      </div>

                      <div className="flex items-center justify-between gap-1.5">
                        <div className="flex flex-wrap items-center gap-1.5 text-[10.5px] min-w-0">
                          {isViewingInactive && (
                            <span className="rounded border border-slate-300/80 dark:border-white/15 bg-slate-100 dark:bg-white/10 px-1.5 py-0.2 font-medium text-slate-600 dark:text-slate-300">
                              {it.platformClosed && !it.userArchived
                                ? "平台已停招"
                                : it.staleArchived
                                ? "久未见已收起"
                                : it.userArchived
                                ? "手动停招"
                                : "已忽略"}
                            </span>
                          )}
                          {it.evaluated && (
                            <span className={`rounded border px-1.5 py-0.2 font-semibold ${vm.chipCls}`}>
                              {it.actionVerdictLabel || vm.label}
                            </span>
                          )}
                          {it.tracker && (
                            <span className={`rounded border px-1.5 py-0.2 font-semibold ${trackerStageMeta(it.tracker.stage).chipCls}`}>
                              {it.tracker.stageLabel || trackerStageMeta(it.tracker.stage).label}
                              {it.tracker.interviewRound ? ` · ${it.tracker.interviewRound}` : ""}
                            </span>
                          )}
                          {it.scoreDelta != null && Math.abs(it.scoreDelta) >= 0.5 && (
                            <span
                              className={`font-bold tabular-nums ${
                                it.scoreDelta >= 0 ? "text-emerald-600 dark:text-emerald-400" : "text-rose-600 dark:text-rose-400"
                              }`}
                            >
                              较初筛 {it.scoreDelta > 0 ? `↑+${it.scoreDelta.toFixed(1)}` : `↓${it.scoreDelta.toFixed(1)}`}
                            </span>
                          )}
                          {it.hasInterviewPrep && (
                            <span className="rounded bg-violet-500/15 text-violet-700 dark:text-violet-300 px-1.5 py-0.2 font-semibold">
                              已备腹稿
                            </span>
                          )}
                          {it.hasResumeTailor && (
                            <span className="rounded bg-teal-500/15 text-teal-700 dark:text-teal-300 px-1.5 py-0.2 font-semibold">
                              已调简历
                            </span>
                          )}
                          {!it.tracker && it.deliveryStatus === "已投递" && (
                            <span className="rounded bg-teal-500/12 text-teal-700 dark:text-teal-300 px-1.5 py-0.2 font-medium">
                              {platformDesc.deliveryMode === "CHAT_GREETING" ? "已打招呼" : platformDesc.deliverDoneLabel}
                            </span>
                          )}
                          {(it.highRedFlagCount ?? 0) > 0 && (
                            <span className="rounded bg-rose-500/12 text-rose-700 dark:text-rose-300 px-1.5 py-0.2 font-medium">
                              有来源高危线索 {it.highRedFlagCount}
                            </span>
                          )}
                        </div>

                        <div className="shrink-0" onClick={(e) => e.stopPropagation()}>
                          {isViewingInactive ? (
                            it.restorable && (
                              <button
                                type="button"
                                disabled={updatingObsId === it.jobId}
                                onClick={() => void handleSetPoolItemStatus(it, "ACTIVE")}
                                className="inline-flex items-center gap-0.5 rounded-md border border-teal-500/35 bg-teal-500/10 px-1.5 py-0.5 text-[10.5px] font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-500/20 disabled:opacity-40 transition-colors"
                                title="恢复到 AI 参谋决策池"
                              >
                                {updatingObsId === it.jobId ? (
                                  <Loader2 className="h-2.5 w-2.5 animate-spin" />
                                ) : (
                                  <RotateCcw className="h-2.5 w-2.5" />
                                )}
                                <span>恢复</span>
                              </button>
                            )
                          ) : itemTracked ? (
                            <button
                              type="button"
                              disabled={ignoreBlocked || updatingObsId != null || batchIgnoringSkip}
                              onClick={() => setIgnoreTrackedTarget(it)}
                              aria-label={IGNORE_POOL_LABEL}
                              title={ignoreBlocked ? IGNORE_RUNNING_HINT : IGNORE_POOL_LABEL}
                              className="rounded-md p-1 text-muted-foreground opacity-55 group-hover:opacity-100 hover:bg-destructive/10 hover:text-destructive dark:hover:bg-rose-500/10 dark:hover:text-rose-400 transition-all disabled:opacity-40"
                            >
                              <EyeOff className="h-3 w-3" />
                            </button>
                          ) : (
                            <InlineConfirm
                              compact
                              disabled={ignoreBlocked || updatingObsId != null || batchIgnoringSkip}
                              loading={updatingObsId === it.jobId}
                              triggerIcon={<EyeOff className="h-3 w-3" />}
                              triggerAriaLabel={IGNORE_POOL_LABEL}
                              triggerTitle={ignoreBlocked ? IGNORE_RUNNING_HINT : IGNORE_POOL_LABEL}
                              confirmLabel="忽略"
                              onConfirm={() => handleSetPoolItemStatus(it, "IGNORED")}
                              triggerClassName={active ? "opacity-80 hover:opacity-100" : "opacity-50 group-hover:opacity-100"}
                            />
                          )}
                        </div>
                      </div>

                      {it.jobArchetype && (
                        <div className="text-[11px] text-muted-foreground line-clamp-1">{it.jobArchetype}</div>
                      )}

                      {!it.evaluated && it.lastFailedTask && (
                        <div className="flex items-center justify-between gap-2 pt-0.5">
                          <span className="text-[10.5px] text-rose-600 dark:text-rose-400 truncate">
                            {it.lastFailedTask.errorMessage || "分析失败"}
                          </span>
                          <button
                            type="button"
                            onClick={(e) => {
                              e.stopPropagation()
                              void handleRetryTask(it.lastFailedTask!.id)
                            }}
                            className="text-[11px] font-semibold text-violet-600 dark:text-violet-400 hover:underline shrink-0"
                          >
                            重试
                          </button>
                        </div>
                      )}
                    </div>
                  )
                })
              )}
            </div>
          </aside>

          {/* 右侧：全宽单岗攻防作战档案 */}
          <section className="space-y-4 min-w-0">
            {!selectedPoolItem ? (
              <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] py-14 px-6 text-center space-y-2.5 text-xs text-muted-foreground">
                <div className="celadon-only pointer-events-none select-none" aria-hidden="true">
                  <img
                    src="/celadon-empty-scroll.png"
                    alt=""
                    className="mx-auto h-32 w-auto object-contain opacity-95"
                  />
                </div>
                <div className="whale-only pointer-events-none select-none" aria-hidden="true">
                  <img
                    src="/whale-empty-note.webp"
                    alt=""
                    draggable={false}
                    className="mx-auto h-28 w-auto object-contain opacity-95"
                  />
                </div>
                <p className="celadon-serif text-sm font-medium text-foreground/85">请从左侧选择一个岗位查看 AI 参谋作战档案</p>
                <p className="whale-only text-xs text-muted-foreground">小本本已摊开，点选任意岗位让大肥鱼为你深挖底细~</p>
              </div>
            ) : (
              <>
                {/* 顶部岗位头卡 + 两段式内切 Tab */}
                <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 shadow-[0_1px_2px_rgba(15,23,42,0.06)] space-y-3">
                  <div className="flex flex-wrap items-start justify-between gap-3">
                    <div className="min-w-0 space-y-1">
                      <div className="flex flex-wrap items-center gap-2.5">
                        <h2 className="text-lg font-bold text-foreground leading-snug">
                          {selectedPoolItem.jobName || "未命名岗位"}
                        </h2>
                        <span className="text-base font-bold text-emerald-600 dark:text-emerald-400 tabular-nums privacy-mask">
                          {selectedPoolItem.salary || "-"}
                        </span>
                        {isDelivered && (
                          <span className="rounded-full bg-teal-500/15 text-teal-700 dark:text-teal-300 px-2 py-0.5 text-[11px] font-semibold">
                            ✓ {platformDesc.deliveryMode === "CHAT_GREETING" ? "已打招呼" : platformDesc.deliverDoneLabel}
                          </span>
                        )}
                      </div>
                      <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-muted-foreground">
                        <span className="inline-flex items-center gap-1 font-medium text-foreground/85">
                          <Building2 className="h-3.5 w-3.5 text-slate-400" />
                          {selectedPoolItem.companyName || "未知公司"}
                        </span>
                        {selectedPoolItem.financingStage && <span>· {selectedPoolItem.financingStage}</span>}
                        {selectedPoolItem.companyScale && <span>· {selectedPoolItem.companyScale}</span>}
                        {selectedPoolItem.location && <span>· {selectedPoolItem.location}</span>}
                        {selectedPoolItem.experience && <span>· {selectedPoolItem.experience}</span>}
                        {selectedPoolItem.degree && <span>· {selectedPoolItem.degree}</span>}
                      </div>
                    </div>

                    <div className="flex flex-wrap items-center gap-1.5 shrink-0">
                      {(report?.searchConfigured || platform === "zhilian") && selectedPoolItem.companyName && (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          disabled={refreshingCompany || Boolean(selectedPoolItem.activeTask)}
                          onClick={requestRefreshCompany}
                          className="h-7 px-2.5 text-[11.5px]"
                        >
                          <RefreshCw className={`mr-1 h-3 w-3 ${refreshingCompany ? "animate-spin" : ""}`} />
                          {!report?.searchConfigured && platform === "zhilian" ? "拉取智联名片" : "刷新背调"}
                        </Button>
                      )}
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={submittingReeval || Boolean(selectedPoolItem.activeTask)}
                        onClick={() =>
                          requestReanalyzeJob(
                            selectedPoolItem.jobId,
                            selectedPoolItem.evaluated ? "确认重评此岗？" : "确认发起 AI 深度研判？",
                            `即将对「${selectedPoolItem.jobName || "当前岗位"}」执行 AI 深度评估。`
                          )
                        }
                        className="h-7 px-2.5 text-[11.5px] border-violet-500/35 text-violet-700 dark:text-violet-300"
                      >
                        <Sparkles className="mr-1 h-3 w-3" />
                        {selectedPoolItem.evaluated ? "重评此岗" : "立即研判"}
                      </Button>
                      <Tooltip content="在右侧侧边抽屉中查看带技能高亮的原始 JD、初筛分与公司观测档案">
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          disabled={!jobDetail}
                          onClick={() => {
                            setDrawerTab("jd")
                            setDrawerOpen(true)
                          }}
                          className="h-7 px-2.5 text-[11.5px]"
                        >
                          <FileText className="mr-1 h-3 w-3" />
                          查看原 JD
                        </Button>
                      </Tooltip>
                      {jobDetail?.jobUrl && (
                        <a
                          href={jobDetail.jobUrl}
                          target="_blank"
                          rel="noopener noreferrer"
                          onClick={(e) => handleControlledJobLinkClick(e, jobDetail.jobUrl, platform)}
                          title={`在择栖专用窗口中打开${platformDesc.shortLabel}原页（保持登录态不顶号）`}
                          className="inline-flex h-7 items-center gap-1 rounded-lg border border-slate-200 dark:border-white/15 px-2.5 text-[11.5px] font-medium text-blue-600 dark:text-blue-400 hover:bg-slate-50 dark:hover:bg-white/5"
                        >
                          {platformDesc.shortLabel} 原页 <ExternalLink className="h-3 w-3" />
                        </a>
                      )}
                      {selectedPoolItem.userIgnored || selectedPoolItem.platformClosed ? (
                        selectedPoolItem.restorable ? (
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            disabled={updatingObsId === selectedPoolItem.jobId}
                            onClick={() => void handleSetPoolItemStatus(selectedPoolItem, "ACTIVE")}
                            className="h-7 px-2.5 text-[11.5px] border-teal-500/40 text-teal-700 dark:text-teal-300 hover:bg-teal-500/10"
                          >
                            {updatingObsId === selectedPoolItem.jobId ? (
                              <Loader2 className="mr-1 h-3 w-3 animate-spin" />
                            ) : (
                              <RotateCcw className="mr-1 h-3 w-3" />
                            )}
                            恢复到决策池
                          </Button>
                        ) : null
                      ) : isItemActiveTracked(selectedPoolItem) ? (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          disabled={selectedIgnoreBlocked || updatingObsId != null || batchIgnoringSkip}
                          onClick={() => setIgnoreTrackedTarget(selectedPoolItem)}
                          title={selectedIgnoreBlocked ? IGNORE_RUNNING_HINT : IGNORE_POOL_LABEL}
                          className="h-7 px-2.5 text-[11.5px] text-muted-foreground hover:border-rose-300 hover:text-rose-600 dark:hover:text-rose-400 disabled:pointer-events-auto"
                        >
                          <EyeOff className="mr-1 h-3 w-3" />
                          忽略
                        </Button>
                      ) : (
                        <InlineConfirm
                          key={`${platform}:${selectedPoolItem.jobId}`}
                          disabled={selectedIgnoreBlocked || updatingObsId != null || batchIgnoringSkip}
                          loading={updatingObsId === selectedPoolItem.jobId}
                          triggerIcon={<EyeOff className="h-3 w-3" />}
                          triggerLabel="忽略"
                          triggerAriaLabel={IGNORE_POOL_LABEL}
                          triggerTitle={selectedIgnoreBlocked ? IGNORE_RUNNING_HINT : IGNORE_POOL_LABEL}
                          confirmLabel="确认忽略"
                          onConfirm={() => handleSetPoolItemStatus(selectedPoolItem, "IGNORED")}
                          triggerClassName="h-7 rounded-md border border-slate-200 dark:border-white/15 px-2.5 text-[11.5px] font-medium hover:border-rose-300 dark:hover:border-rose-500/40"
                        />
                      )}
                    </div>
                  </div>

                  {/* 投后求职漏斗阶段 + 面试与复盘笔记 */}
                  <ApplicationTrackerBar
                    key={`${platform}:${selectedPoolItem.jobId}`}
                    platform={platform}
                    jobId={selectedPoolItem.jobId}
                    tracker={report?.tracker !== undefined ? report.tracker : selectedPoolItem.tracker}
                    delivered={isDelivered}
                    hasInterviewPrep={Boolean(report?.interviewPrep || selectedPoolItem.hasInterviewPrep)}
                    onOpenInterviewPrep={() => setActiveStageTab("stage2")}
                    onChanged={(jobId, next, message) => {
                      setNotice({ success: true, text: message })
                      handleTrackerChanged(jobId, next)
                      if (selectedJobIdRef.current === jobId) setReportRefreshSeq((n) => n + 1)
                    }}
                  />

                  {/* Stage 1 / Stage 2 / Stage 3 三段式切换 */}
                  <div className="flex flex-wrap items-center justify-between gap-2 border-t border-slate-100 dark:border-white/10 pt-3">
                    <div className="inline-flex flex-wrap items-center gap-1 rounded-xl bg-[#eef2f7] dark:bg-[#0d111a] p-1 border border-[#dfe6f0] dark:border-white/[0.08]">
                      <button
                        type="button"
                        onClick={() => setActiveStageTab("stage1")}
                        className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-semibold transition-all cursor-pointer ${
                          activeStageTab === "stage1"
                            ? "bg-white dark:bg-[#21293a] text-violet-700 dark:text-violet-300 shadow-sm"
                            : "text-slate-600 dark:text-slate-400 hover:text-foreground"
                        }`}
                      >
                        <Target className="h-3.5 w-3.5" />
                        ① 深度研判与投递策略
                      </button>
                      <button
                        type="button"
                        onClick={() => setActiveStageTab("stage2")}
                        className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-semibold transition-all cursor-pointer ${
                          activeStageTab === "stage2"
                            ? "bg-white dark:bg-[#21293a] text-violet-700 dark:text-violet-300 shadow-sm"
                            : "text-slate-600 dark:text-slate-400 hover:text-foreground"
                        }`}
                      >
                        <Mic className="h-3.5 w-3.5" />
                        ② 面试攻略与 STAR 腹稿
                        {report?.interviewPrep ? (
                          <span className="rounded-full bg-violet-500/15 px-1.5 py-0.2 text-[10px] font-bold text-violet-700 dark:text-violet-300">
                            已生成
                          </span>
                        ) : (
                          <span className="text-[10px] font-normal text-muted-foreground">按需</span>
                        )}
                      </button>
                      <button
                        type="button"
                        onClick={() => setActiveStageTab("stage3")}
                        className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-semibold transition-all cursor-pointer ${
                          activeStageTab === "stage3"
                            ? "bg-white dark:bg-[#21293a] text-teal-700 dark:text-teal-300 shadow-sm"
                            : "text-slate-600 dark:text-slate-400 hover:text-foreground"
                        }`}
                      >
                        <PenLine className="h-3.5 w-3.5" />
                        ③ AI 简历优化与导出
                        {report?.resumeTailor ? (
                          <span className="rounded-full bg-teal-500/15 px-1.5 py-0.2 text-[10px] font-bold text-teal-700 dark:text-teal-300">
                            已生成
                          </span>
                        ) : (
                          <span className="text-[10px] font-normal text-muted-foreground">按需</span>
                        )}
                      </button>
                    </div>
                    {report?.evaluated && (
                      <div className="text-[11px] text-muted-foreground tabular-nums">
                        {report.modelUsed ? `模型：${report.modelUsed} · ` : ""}
                        研判于 {formatDateTime(report.summary?.analyzedAt)}
                      </div>
                    )}
                  </div>
                </div>

                {/* 活动队列运行横幅 */}
                {selectedPoolItem.activeTask && (
                  <div className="rounded-2xl border border-violet-500/40 bg-violet-500/10 px-4 py-3 text-xs text-violet-900 dark:text-violet-200 flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2.5">
                      <Loader2 className="h-4 w-4 animate-spin text-violet-600 dark:text-violet-400 shrink-0" />
                      <div>
                        <div className="font-semibold">{taskStatusText(selectedPoolItem.activeTask.status)}</div>
                        <div className="text-[11px] opacity-80">完成后右侧作战档案将自动刷新，无需手动等待</div>
                      </div>
                    </div>
                    <span className="rounded-full bg-violet-600/15 px-2.5 py-0.5 text-[11px] font-semibold">
                      任务 #{selectedPoolItem.activeTask.id}
                    </span>
                  </div>
                )}

                {reportError?.key === reportScope.key && !report ? (
                  <div role="alert" className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-4 flex items-center justify-between gap-3 text-xs text-rose-700 dark:text-rose-300">
                    <span>加载 AI 报告失败（{reportError.message}）</span>
                    <Button type="button" size="sm" variant="outline" onClick={() => loadSelectedReport(selectedPoolItem.jobId)}>重试</Button>
                  </div>
                ) : loadingReport || !report ? (
                  <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] py-16 flex flex-col items-center justify-center gap-2 text-xs text-muted-foreground">
                    <Loader2 className="h-5 w-5 animate-spin text-violet-500" />
                    <span>加载岗位作战档案中...</span>
                  </div>
                ) : !report?.evaluated ? (
                  <div className="rounded-2xl border border-dashed border-violet-400/50 bg-white dark:bg-[#171d29] p-8 text-center space-y-3">
                    <p className="text-sm font-semibold text-foreground">
                      {selectedPoolItem.activeTask ? "AI 正在为该岗位生成深度研判报告..." : "该岗位尚未完成 Stage 1 深度研判"}
                    </p>
                    {selectedPoolItem.lastFailedTask && (
                      <p className="text-xs text-rose-600 dark:text-rose-400">
                        上次失败原因：{selectedPoolItem.lastFailedTask.errorMessage}
                      </p>
                    )}
                    {!selectedPoolItem.activeTask && (
                      <Button
                        type="button"
                        size="sm"
                        onClick={() =>
                          requestReanalyzeJob(
                            selectedPoolItem.jobId,
                            "确认开始 Stage 1 深度研判？",
                            `即将对「${selectedPoolItem.jobName || "当前岗位"}」执行 AI 深度评估与投递策略生成。`
                          )
                        }
                        className="h-8 px-4 text-xs bg-violet-600 hover:bg-violet-700 text-white"
                      >
                        <Sparkles className="mr-1.5 h-3.5 w-3.5" /> 立即开始 Stage 1 研判
                      </Button>
                    )}
                  </div>
                ) : activeStageTab === "stage1" ? (
                  /* ==================== Stage 1：深度研判与投递策略 ==================== */
                  <div className="space-y-4">
                    {(report.summary?.stale || report.companyCacheStale) && (
                      <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2 text-xs text-amber-800 dark:text-amber-200 flex flex-wrap items-center justify-between gap-2">
                        <span>
                          {report.companyCacheStale
                            ? report.latestCompanyCacheVersion != null
                              ? `该公司联网背调已更新至 v${report.latestCompanyCacheVersion}（当前报告基于 v${report.companyCacheVersion ?? 0}），建议按需重评`
                              : "当前报告使用旧版公司背调口径，可点击右侧「立即重评」同步最新研判与面试攻略能力"
                            : "求职意向、简历或公司人工备注已更新，当前报告可点击右侧「立即重评」同步最新研判"}
                        </span>
                        <button
                          type="button"
                          onClick={() =>
                            requestReanalyzeJob(
                              selectedPoolItem.jobId,
                              "确认立即重评该岗位？",
                              `将按最新偏好与背调重新研判「${selectedPoolItem.jobName || "当前岗位"}」。`
                            )
                          }
                          disabled={Boolean(selectedPoolItem.activeTask)}
                          className="font-semibold underline shrink-0 disabled:opacity-50"
                        >
                          立即重评
                        </button>
                      </div>
                    )}
                    {/* Block 1：顾问总评 + 市场薪资标尺 + 10 维双层雷达图 */}
                    <div className="grid grid-cols-1 xl:grid-cols-[1.2fr_0.95fr] gap-4">
                      <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 shadow-[0_1px_2px_rgba(15,23,42,0.06)] space-y-3">
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <span className="text-xs font-bold text-foreground flex items-center gap-1.5">
                            <Flame className="h-4 w-4 text-violet-600 dark:text-violet-400" />
                            参谋综合研判与决策
                          </span>
                          <div className="flex items-center gap-1.5">
                            <span className={`rounded-lg border px-2 py-0.5 text-xs font-bold tabular-nums ${gradePillClass(report.summary?.grade)}`}>
                              AI {report.summary?.grade} 级 · {report.summary?.totalScore?.toFixed(1) ?? "-"} 分
                            </span>
                            {report.summary?.quadrantLabel && (
                              <span className="rounded-lg bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-[11px] font-medium text-foreground/85">
                                {report.summary.quadrantLabel}
                              </span>
                            )}
                          </div>
                        </div>

                        {/* 行动结论 + 岗位原型 + 顾问一锤定音总评 */}
                        <div className={`rounded-xl border p-3.5 space-y-2 ${vMeta.boxCls}`}>
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <span className={`text-sm font-bold ${vMeta.titleCls}`}>
                              行动建议：{signals?.actionVerdictLabel || vMeta.label}
                            </span>
                            {signals?.jobArchetype && (
                              <span className="rounded-full bg-white/85 dark:bg-black/30 border border-slate-200/80 dark:border-white/10 px-2.5 py-0.5 text-[11px] font-semibold text-foreground/85">
                                原型：{signals.jobArchetype}
                              </span>
                            )}
                          </div>
                          <p className="text-xs leading-6 text-foreground/90">
                            {signals?.executiveVerdict ||
                              (report.summary?.recommendReasons?.length
                                ? formatVetoReasonsForDisplay(report.summary.recommendReasons, privacyMode).join("；")
                                : "请结合下方切入点与风险提示综合决策。")}
                          </p>
                        </div>

                        {/* AI vs 规则初筛纠偏对照 */}
                        {(signals?.preScreenScore != null || signals?.scoreDeltaReason) && (
                          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/[0.03] px-3 py-2.5 text-xs space-y-1">
                            <div className="flex items-center justify-between gap-2 font-semibold">
                              <span className="text-foreground/90">
                                AI 深度分 vs P2 规则初筛（{signals?.preScreenScore != null ? `${signals.preScreenScore.toFixed(1)} 分` : "-"}）
                              </span>
                              {signals?.scoreDelta != null && (
                                <span
                                  className={`tabular-nums ${
                                    signals.scoreDelta >= 0
                                      ? "text-emerald-600 dark:text-emerald-400"
                                      : "text-rose-600 dark:text-rose-400"
                                  }`}
                                >
                                  {signals.scoreDelta > 0 ? `AI 上调 +${signals.scoreDelta.toFixed(1)}` : `AI 下调 ${signals.scoreDelta.toFixed(1)}`}
                                </span>
                              )}
                            </div>
                            {signals?.scoreDeltaReason && (
                              <div className="text-[11.5px] leading-5 text-muted-foreground">{signals.scoreDeltaReason}</div>
                            )}
                          </div>
                        )}

                        {/* 本地市场 P25/P50/P75 薪资水位标尺 */}
                        {benchmark && (
                          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/[0.03] px-3 py-2.5 space-y-1.5">
                            <div className="flex items-center justify-between text-[11.5px]">
                              <span className="font-semibold text-foreground">本地市场挂牌薪资水位对比</span>
                              {benchmark.jobMedianK != null && (
                                <span className="font-bold text-violet-700 dark:text-violet-300 tabular-nums">
                                  该岗中位 {benchmark.jobMedianK}K
                                </span>
                              )}
                            </div>
                            <div className="relative h-2.5 rounded-full bg-gradient-to-r from-slate-200 via-sky-300 to-emerald-400 dark:from-slate-700 dark:via-sky-700 dark:to-emerald-500 my-2.5">
                              <div
                                className="absolute -top-1 -translate-x-1/2"
                                style={{ left: `${marketPinPct}%` }}
                              >
                                <Tooltip content={`该岗位所处本地水位约 ${marketPinPct}% 分位`}>
                                  <div className="h-4 w-4 rounded-full bg-violet-600 border-2 border-white shadow" />
                                </Tooltip>
                              </div>
                            </div>
                            <div className="flex items-center justify-between text-[10.5px] text-muted-foreground tabular-nums">
                              <span>P25 · {benchmark.p25K}K</span>
                              <span>P50 中位 · {benchmark.p50K}K</span>
                              <span>P75 · {benchmark.p75K}K</span>
                            </div>
                            {benchmark.summary && (
                              <div className="text-[11px] text-muted-foreground pt-0.5">{benchmark.summary}</div>
                            )}
                          </div>
                        )}
                      </div>

                      {/* 右上：10 维主客观雷达图 + 4 项聚合指标（与左卡高度自然拉平，图数一体） */}
                      <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 shadow-[0_1px_2px_rgba(15,23,42,0.06)] flex flex-col gap-3">
                        <Radar10DimChart
                          title="10 维主客观深度雷达"
                          badge={report.webSearchEnabled ? `已联网(${searchProviderLabel(report.searchProvider)})` : "0-Key 本地"}
                          aiDimensions={report.summary?.dimensions}
                          preScreenDimensions={report.preScreenSummary?.dimensions}
                          size={274}
                        />

                        {/* 4 项雷达核心聚合指标 */}
                        <div className="grid grid-cols-4 gap-2 text-center text-xs">
                          <div className="rounded-lg bg-violet-500/[0.06] dark:bg-violet-500/10 py-1.5 px-2">
                            <div className="text-[10.5px] text-muted-foreground">主观匹配</div>
                            <div className="font-bold text-violet-700 dark:text-violet-300 tabular-nums">
                              {report.summary?.subjectiveScore?.toFixed(1) ?? "-"}
                            </div>
                          </div>
                          <div className="rounded-lg bg-sky-500/[0.06] dark:bg-sky-500/10 py-1.5 px-2">
                            <div className="text-[10.5px] text-muted-foreground">客观基本面</div>
                            <div className="font-bold text-sky-700 dark:text-sky-300 tabular-nums">
                              {report.summary?.objectiveScore?.toFixed(1) ?? "-"}
                            </div>
                          </div>
                          <div className="rounded-lg bg-slate-50 dark:bg-white/5 py-1.5 px-2">
                            <div className="text-[10.5px] text-muted-foreground">风险扣分</div>
                            <div className="font-bold text-rose-500 tabular-nums">
                              {report.summary?.riskPenalty ? `-${report.summary.riskPenalty.toFixed(1)}` : "0"}
                            </div>
                          </div>
                          <div className="rounded-lg bg-slate-50 dark:bg-white/5 py-1.5 px-2">
                            <div className="text-[10.5px] text-muted-foreground">维度覆盖</div>
                            <div className="font-bold tabular-nums">
                              {report.summary?.scoredCount ?? 0}/{report.summary?.totalDimensionCount ?? 10}
                            </div>
                          </div>
                        </div>

                        <div className="pt-2 border-t border-slate-100 dark:border-white/10 flex items-center justify-between text-[11px]">
                          <span className="text-muted-foreground">点击展开逐项打分理由与置信度</span>
                          <button
                            type="button"
                            onClick={() => setShowDimBreakdown((v) => !v)}
                            className="inline-flex items-center gap-0.5 font-semibold text-violet-700 dark:text-violet-300 hover:underline"
                          >
                            {showDimBreakdown ? "收起 10 维明细" : "展开 10 维明细"}
                            {showDimBreakdown ? <ChevronUp className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
                          </button>
                        </div>
                      </div>
                    </div>

                    {/* 可折叠 10 维深度评分明细 */}
                    {showDimBreakdown && report.summary?.dimensions && (
                      <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 shadow-[0_1px_2px_rgba(15,23,42,0.06)] space-y-2.5">
                        <div className="text-xs font-bold text-foreground">AI 10 维严苛评分明细（含 P2 初筛对比）</div>
                        <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5">
                          {Object.values(report.summary.dimensions).map((d: DimensionScore) => {
                            const preD = report.preScreenSummary?.dimensions?.[d.key]
                            const isScored = d.status === "SCORED" && d.score != null
                            const val = isScored ? d.score! : 0
                            const barCls = !isScored
                              ? "bg-slate-300"
                              : val >= 80
                              ? "bg-emerald-500"
                              : val >= 60
                              ? "bg-violet-500"
                              : "bg-amber-500"
                            return (
                              <div
                                key={d.key}
                                className="rounded-xl border border-slate-200/80 dark:border-white/10 p-2.5 space-y-1"
                              >
                                <div className="flex items-center justify-between gap-2 text-xs">
                                  <div className="flex items-center gap-1.5">
                                    <span className="font-semibold text-foreground">{d.label}</span>
                                    <span className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.2 text-[10px] text-muted-foreground">
                                      {d.axis === "SUBJECTIVE" ? "主观" : "客观"}
                                    </span>
                                    {isScored && d.confidence && (
                                      <span className="text-[10px] text-muted-foreground">置信:{d.confidence}</span>
                                    )}
                                  </div>
                                  <div className="flex items-center gap-1.5 tabular-nums">
                                    {preD?.status === "SCORED" && preD.score != null && (
                                      <span className="text-[10.5px] text-muted-foreground">初筛 {preD.score.toFixed(0)}</span>
                                    )}
                                    <span className="font-bold text-foreground">
                                      {isScored ? `${val.toFixed(0)} 分` : "待查证"}
                                    </span>
                                  </div>
                                </div>
                                {isScored && (
                                  <div className="h-1.5 w-full rounded-full bg-slate-100 dark:bg-white/10 overflow-hidden">
                                    <div className={`h-full rounded-full ${barCls}`} style={{ width: `${Math.min(100, Math.max(4, val))}%` }} />
                                  </div>
                                )}
                                <div className="text-[11.5px] text-muted-foreground leading-5">{d.reason || "-"}</div>
                              </div>
                            )
                          })}
                        </div>
                      </div>
                    )}

                    {/* Block 2：自身优势与最佳切入点（CV↔JD 映射）+ 短板化解 + 谈薪锚点 */}
                    {((signals?.entryAngles && signals.entryAngles.length > 0) ||
                      (signals?.gapMitigations && signals.gapMitigations.length > 0) ||
                      signals?.negotiationAnchor) && (
                      <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 shadow-[0_1px_2px_rgba(15,23,42,0.06)] space-y-3">
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <span className="text-xs font-bold text-foreground flex items-center gap-1.5">
                            <Swords className="h-4 w-4 text-violet-600 dark:text-violet-400" />
                            自身优势与最佳切入点（严格锚定真实简历 · 零编造）
                          </span>
                          <span className="text-[11px] font-medium text-emerald-700 dark:text-emerald-400">CV ↔ JD 证明点映射</span>
                        </div>

                        {signals?.entryAngles && signals.entryAngles.length > 0 && (
                          <div
                            className={`grid grid-cols-1 gap-3 ${
                              signals.entryAngles.length === 1
                                ? ""
                                : signals.entryAngles.length === 2
                                ? "md:grid-cols-2"
                                : "md:grid-cols-3"
                            }`}
                          >
                            {signals.entryAngles.map((ang, idx) => (
                              <div
                                key={idx}
                                className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.03] p-3 space-y-2 text-xs"
                              >
                                <div className="text-[10.5px] font-bold text-violet-700 dark:text-violet-300">
                                  切入点 #{idx + 1}
                                </div>
                                <div className="font-semibold text-foreground leading-5">JD 诉求：{ang.jdNeed}</div>
                                <div className="rounded-lg bg-emerald-500/10 px-2.5 py-1.5 text-[11.5px] leading-5 text-emerald-800 dark:text-emerald-300 privacy-mask">
                                  ✓ {ang.cvProof}
                                </div>
                                {ang.pitchAngle && (
                                  <div className="text-[11.5px] leading-5 text-muted-foreground privacy-mask">
                                    <strong className="text-foreground/85">破局角度：</strong>
                                    {ang.pitchAngle}
                                  </div>
                                )}
                              </div>
                            ))}
                          </div>
                        )}

                        <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                          {signals?.gapMitigations && signals.gapMitigations.length > 0 && (
                            <div className="rounded-xl border border-amber-500/25 bg-amber-500/[0.05] p-3 space-y-1.5 text-xs">
                              <div className="font-bold text-amber-800 dark:text-amber-300">短板化解 & 简历投前微调</div>
                              <ul className="space-y-1.5 text-[11.5px] leading-5 text-foreground/90 list-disc pl-4">
                                {signals.gapMitigations.map((m, i) => (
                                  <li key={i}>{m}</li>
                                ))}
                              </ul>
                            </div>
                          )}
                          {signals?.negotiationAnchor && (
                            <div className="rounded-xl border border-sky-500/25 bg-sky-500/[0.05] p-3 space-y-1.5 text-xs">
                              <div className="font-bold text-sky-800 dark:text-sky-300 flex items-center gap-1.5">
                                <Wallet className="h-3.5 w-3.5" /> 谈薪锚点 & 首轮必核底线
                              </div>
                              <p className="text-[11.5px] leading-6 text-foreground/90 privacy-mask-strong">{signals.negotiationAnchor}</p>
                            </div>
                          )}
                        </div>
                      </div>
                    )}

                    {/* Block 3：风险排雷、优劣对比、真实度诊断与公司背调 */}
                    <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 shadow-[0_1px_2px_rgba(15,23,42,0.06)] space-y-3.5">
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-xs font-bold text-foreground flex items-center gap-1.5">
                          <ShieldAlert className="h-4 w-4 text-rose-500" />
                          岗位优劣、暗坑排雷 & 公司背调核验
                        </span>
                        <span className="text-[11px] text-muted-foreground">
                          {searchProviderLabel(report.searchProvider)}
                        </span>
                      </div>

                      {report.redFlags && report.redFlags.length > 0 && (
                        <div className="space-y-2">
                          {report.redFlags.map((rf, idx) => (
                            <div
                              key={idx}
                              className="rounded-xl border border-rose-500/25 bg-rose-500/[0.05] px-3 py-2.5 text-xs space-y-1"
                            >
                              <div className="flex flex-wrap items-center justify-between gap-1.5">
                                <div className="flex items-center gap-1.5">
                                  <span
                                    className={`rounded px-1.5 py-0.2 text-[10px] font-bold text-white ${
                                      rf.severity === "HIGH"
                                        ? "bg-rose-600"
                                        : rf.severity === "MEDIUM"
                                        ? "bg-amber-500"
                                        : "bg-slate-400"
                                    }`}
                                  >
                                    {rf.severity || "MEDIUM"}
                                  </span>
                                  {rf.category && (
                                    <span className="rounded bg-white/80 dark:bg-white/10 px-1.5 py-0.2 text-[10px] text-muted-foreground">
                                      {rf.category}
                                    </span>
                                  )}
                                  <span className="font-semibold text-foreground">{rf.title}</span>
                                </div>
                                {rf.sourceUrl ? (
                                  isZhilianUrl(rf.sourceUrl) ? (
                                    <button
                                      type="button"
                                      onClick={() => void openInControlledBrowser(rf.sourceUrl!, "zhilian")}
                                      className="inline-flex items-center gap-0.5 text-[11px] font-medium text-blue-600 dark:text-blue-400 hover:underline"
                                    >
                                      核对来源 <ExternalLink className="h-3 w-3" />
                                    </button>
                                  ) : (
                                    <a
                                      href={rf.sourceUrl}
                                      target="_blank"
                                      rel="noopener noreferrer"
                                      className="inline-flex items-center gap-0.5 text-[11px] font-medium text-blue-600 dark:text-blue-400 hover:underline"
                                    >
                                      核对来源 <ExternalLink className="h-3 w-3" />
                                    </a>
                                  )
                                ) : (
                                  <span className="text-[10.5px] text-muted-foreground">待核实</span>
                                )}
                              </div>
                              {rf.detail && <div className="text-[11.5px] text-muted-foreground leading-5">{rf.detail}</div>}
                            </div>
                          ))}
                        </div>
                      )}

                      {((report.pros && report.pros.length > 0) || (report.cons && report.cons.length > 0)) && (
                        <div className="grid grid-cols-1 md:grid-cols-2 gap-3 text-xs">
                          <div className="rounded-xl border border-emerald-500/20 bg-emerald-500/[0.04] p-3 space-y-1.5">
                            <div className="font-semibold text-emerald-700 dark:text-emerald-300 flex items-center gap-1.5">
                              <ThumbsUp className="h-3.5 w-3.5" /> 核心优势
                            </div>
                            <ul className="space-y-1 text-[11.5px] leading-5 text-foreground/90">
                              {(report.pros || []).map((p, i) => (
                                <li key={i} className="flex items-start gap-1.5">
                                  <CheckCircle2 className="h-3.5 w-3.5 text-emerald-500 shrink-0 mt-0.5" />
                                  <span>{p}</span>
                                </li>
                              ))}
                            </ul>
                          </div>
                          <div className="rounded-xl border border-amber-500/20 bg-amber-500/[0.04] p-3 space-y-1.5">
                            <div className="font-semibold text-amber-800 dark:text-amber-300 flex items-center gap-1.5">
                              <ThumbsDown className="h-3.5 w-3.5" /> 顾虑与短板
                            </div>
                            <ul className="space-y-1 text-[11.5px] leading-5 text-foreground/90">
                              {(report.cons || []).map((c, i) => (
                                <li key={i} className="flex items-start gap-1.5">
                                  <AlertTriangle className="h-3.5 w-3.5 text-amber-500 shrink-0 mt-0.5" />
                                  <span>{c}</span>
                                </li>
                              ))}
                            </ul>
                          </div>
                        </div>
                      )}

                      <div className="grid grid-cols-1 md:grid-cols-2 gap-3 text-xs">
                        <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.03] p-3 space-y-2">
                          <div className="font-semibold text-foreground">P2B 空置真实度 & 同社矩阵</div>
                          {signals?.vacancyDiagnosis && (
                            <p className="text-[11.5px] leading-5 text-foreground/85">
                              <strong>空置/活跃：</strong>
                              {signals.vacancyDiagnosis}
                            </p>
                          )}
                          {signals?.companyMatrixDiagnosis && (
                            <p className="text-[11.5px] leading-5 text-foreground/85">
                              <strong>同社矩阵：</strong>
                              {signals.companyMatrixDiagnosis}
                            </p>
                          )}
                        </div>

                        <CompanyResearchSection
                          key={`${platform}:${selectedPoolItem.jobId}`}
                          platform={platform}
                          companyName={selectedPoolItem.companyName || report.companyName}
                          industry={selectedPoolItem.industry}
                          location={selectedPoolItem.location}
                          snapshot={report.companySnapshot}
                          evidences={report.evidences || []}
                          userNotes={report.companyUserNotes}
                          userNotesUpdatedAt={report.companyUserNotesUpdatedAt}
                          onNotesSaved={(notes) => {
                            setNotice({ success: true, text: notes.message })
                            handleCompanyNotesChanged(selectedPoolItem.jobId, notes)
                            setReportRefreshSeq((n) => n + 1)
                          }}
                        />
                      </div>
                    </div>

                    {/* Block 4：定制破冰开场白（Boss 直发；智联等直接申请平台作为话术参考） */}
                    <div className="rounded-2xl border border-teal-500/35 bg-white dark:bg-[#171d29] p-4 shadow-[0_1px_2px_rgba(15,23,42,0.06)] space-y-2.5">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <span className="text-xs font-bold text-foreground flex items-center gap-1.5">
                          <MessageSquareText className="h-4 w-4 text-teal-600 dark:text-teal-400" />
                          <span>
                            {platformDesc.deliveryMode === "CHAT_GREETING"
                              ? "定制破冰开场白"
                              : "沟通与投递话术参考（可复制）"}
                          </span>
                          <InfoTip
                            content={
                              platformDesc.deliveryMode === "CHAT_GREETING"
                                ? "已融入本岗核心切入点，可直接编辑；点击发送后会先弹出发前确认框（支持勾选附带图片简历），所见即所发。"
                                : !platformDesc.supportsSingleDeliver || platformDesc.deliveryMode === "EXTERNAL_LINK_ONLY"
                                ? `${platformDesc.displayName}当前仅支持前往原页查看或投递，上方话术供复制用于联系招聘方或面试开场；在原页投递后可点击下方「标记已投递」纳入跟进。`
                                : `${platformDesc.displayName}采用直接提交简历流程，上方话术供复制用于投后沟通或面试开场，不会随简历自动发送；点击下方按钮会先弹出投递二次确认框。`
                            }
                          />
                        </span>
                        <div className="flex items-center gap-2.5 text-[11px]">
                          <span className="text-muted-foreground tabular-nums">{draftGreeting.trim().length} 字</span>
                          {report.tailoredGreeting && draftGreeting !== report.tailoredGreeting && (
                            <button
                              type="button"
                              onClick={() => setGreetingEdit(null)}
                              className="inline-flex items-center gap-0.5 text-muted-foreground hover:text-foreground"
                            >
                              <RotateCcw className="h-3 w-3" /> 恢复原稿
                            </button>
                          )}
                          <button
                            type="button"
                            onClick={() => copyText("advisor_greeting", draftGreeting)}
                            className="inline-flex items-center gap-0.5 font-medium text-teal-700 dark:text-teal-300 hover:underline"
                          >
                            {copiedKey === "advisor_greeting" ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                            {copiedKey === "advisor_greeting" ? "已复制" : "复制"}
                          </button>
                        </div>
                      </div>
                      <textarea
                        value={draftGreeting}
                        onChange={(e) => setGreetingEdit({ key: reportScope.key, text: e.target.value })}
                        rows={4}
                        className="w-full rounded-xl border border-slate-200 dark:border-white/15 bg-slate-50/50 dark:bg-black/20 px-3 py-2 text-xs leading-6 text-foreground focus:outline-none focus:ring-2 focus:ring-teal-500/40 resize-y privacy-mask-strong"
                      />
                      <div className="flex flex-wrap items-center justify-end gap-2">
                        <div className="flex flex-wrap items-center gap-2">
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            onClick={() => setActiveStageTab("stage3")}
                            className="h-8 text-xs border-teal-500/35 text-teal-700 dark:text-teal-300"
                          >
                            <PenLine className="mr-1 h-3.5 w-3.5" />
                            微调简历
                          </Button>
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            onClick={() => setActiveStageTab("stage2")}
                            className="h-8 text-xs border-violet-500/35 text-violet-700 dark:text-violet-300"
                          >
                            <Mic className="mr-1 h-3.5 w-3.5" />
                            去准备面试与 STAR 腹稿
                            <ArrowRight className="ml-1 h-3.5 w-3.5" />
                          </Button>
                          {!platformDesc.supportsSingleDeliver || platformDesc.deliveryMode === "EXTERNAL_LINK_ONLY" ? (
                            <>
                              {isDelivered ? (
                                <Button
                                  type="button"
                                  size="sm"
                                  variant="outline"
                                  disabled={deliveringId != null}
                                  onClick={() => void handleUnmarkDeliveredManual({ id: selectedPoolItem.jobId })}
                                  title={`点击撤销「${platform === "soe" ? "已网申" : platformDesc.deliverDoneLabel}」标记并恢复为未投递`}
                                  className="h-8 px-3 text-xs text-emerald-700 dark:text-emerald-300 border-emerald-500/40 hover:bg-amber-500/10 hover:text-amber-700 hover:border-amber-500/40"
                                >
                                  <RotateCcw className="mr-1 h-3.5 w-3.5" />
                                  {deliveringId === selectedPoolItem.jobId
                                    ? "撤销中..."
                                    : platform === "soe"
                                    ? "✓ 已网申 · 撤销"
                                    : `✓ ${platformDesc.deliverDoneLabel} · 撤销`}
                                </Button>
                              ) : !isClosed ? (
                                <Button
                                  type="button"
                                  size="sm"
                                  variant="outline"
                                  disabled={deliveringId != null}
                                  onClick={() => void handleMarkDeliveredManual({ id: selectedPoolItem.jobId })}
                                  title={`已在${platformDesc.shortLabel}原页投递？手动标记并加入「面试与 Offer」追踪`}
                                  className="h-8 px-3 text-xs border-emerald-500/40 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-500/10"
                                >
                                  <Check className="mr-1 h-3.5 w-3.5" />
                                  {deliveringId === selectedPoolItem.jobId
                                    ? "标记中..."
                                    : platform === "soe"
                                    ? "标记已网申"
                                    : "标记已投递"}
                                </Button>
                              ) : null}
                              {jobDetail?.jobUrl && (
                                <Button
                                  asChild
                                  size="sm"
                                  className="h-8 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                                >
                                  <a
                                    href={jobDetail.jobUrl}
                                    target="_blank"
                                    rel="noopener noreferrer"
                                    onClick={(e) =>
                                      handleControlledJobLinkClick(
                                        e,
                                        jobDetail.jobUrl,
                                        platform
                                      )
                                    }
                                  >
                                    {platformDesc.externalLinkFallbackLabel}
                                    <ExternalLink className="ml-1.5 h-3.5 w-3.5" />
                                  </a>
                                </Button>
                              )}
                            </>
                          ) : (
                            <Button
                              type="button"
                              size="sm"
                              disabled={
                                deliveringId != null ||
                                deliveringJob(selectedPoolItem.jobId) ||
                                isDelivered ||
                                isClosed ||
                                (platformDesc.deliveryMode === "CHAT_GREETING" && !draftGreeting.trim())
                              }
                              onClick={() => handleOpenGreetingConfirm()}
                              className="h-8 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                            >
                              <Send className="mr-1.5 h-3.5 w-3.5" />
                              {deliveringJob(selectedPoolItem.jobId)
                                ? `${platformDesc.deliverActionLabel}中...`
                                : isDelivered
                                ? `✓ ${platformDesc.deliveryMode === "CHAT_GREETING" ? "已打招呼" : platformDesc.deliverDoneLabel}`
                                : platformDesc.deliveryMode === "CHAT_GREETING"
                                ? "用此开场白打招呼"
                                : `一键${platformDesc.deliverActionLabel}`}
                            </Button>
                          )}
                        </div>
                      </div>
                    </div>
                  </div>
                ) : activeStageTab === "stage2" ? (
                  /* ==================== Stage 2：按需面试攻略与 STAR 腹稿 ==================== */
                  <div className="space-y-4">
                    {!report.interviewPrep ? (
                      <div className="rounded-2xl border-2 border-dashed border-primary/30 bg-primary/[0.04] p-8 text-center space-y-4">
                        <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-2xl bg-primary/12 text-primary">
                          <Mic className="h-6 w-6" />
                        </div>
                        <div className="space-y-1.5 max-w-xl mx-auto">
                          <h3 className="text-base font-bold text-foreground inline-flex items-center justify-center gap-1.5">
                            <span>按需生成「{selectedPoolItem.jobName}」专属面试攻略与 STAR 腹稿</span>
                            <InfoTip
                              maxWidth={360}
                              content="采用两段式省 Token 策略：只在你真正看中或准备约面时，结合你的真实脱敏简历 + 完整 JD + Stage 1 研判结论，一次性产出可直接演练的深度备考作战包并持久化保存。"
                            />
                          </h3>
                          <p className="text-xs text-muted-foreground">
                            基于脱敏简历、完整 JD 与 Stage 1 结论按需生成，结果自动持久化保存。
                          </p>
                        </div>
                        <div className="flex flex-wrap justify-center gap-2 text-[11.5px]">
                          {[
                            "30~60 秒定制开场自我介绍",
                            "5~6 道高频必考题与高分破题",
                            "2~3 套真实经历 STAR 腹稿",
                            "短板追问攻防 & 谈薪话术",
                          ].map((tag) => (
                            <span
                              key={tag}
                              className="rounded-full border border-slate-200/90 dark:border-white/15 bg-white/85 dark:bg-white/5 px-3 py-1 font-medium text-foreground/85"
                            >
                              {tag}
                            </span>
                          ))}
                        </div>
                        <Button
                          type="button"
                          size="sm"
                          disabled={generatingPrep || !aiConfigured}
                          onClick={() => requestGenerateInterviewPrep(selectedPoolItem.jobId, false)}
                          className="h-9 px-5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                        >
                          {generatingPrep ? (
                            <>
                              <Loader2 className="mr-1.5 h-4 w-4 animate-spin" />
                              正在生成深度面试攻略与 STAR 腹稿（约 10–25 秒）...
                            </>
                          ) : (
                            <>
                              <Sparkles className="mr-1.5 h-4 w-4" />
                              立即生成面试攻略与 STAR 腹稿
                            </>
                          )}
                        </Button>
                      </div>
                    ) : (
                      <>
                        {/* Stage 2 顶部工具条 */}
                        <div className="rounded-2xl border border-violet-500/30 bg-violet-500/[0.06] px-4 py-3 flex flex-wrap items-center justify-between gap-2 text-xs">
                          <div className="space-y-0.5">
                            <div className="font-bold text-violet-900 dark:text-violet-200">
                              专属面试攻略与 STAR 腹稿已就绪（已持久化入库）
                            </div>
                            <div className="text-[11px] text-muted-foreground tabular-nums">
                              {report.interviewPrep.modelUsed ? `模型：${report.interviewPrep.modelUsed} · ` : ""}
                              生成于 {formatDateTime(report.interviewPrep.generatedAt)}
                            </div>
                            {report.interviewPrep.stale && (
                              <p className="text-[11px] text-amber-700 dark:text-amber-300">这份攻略基于旧研判，可按最新报告重新生成。</p>
                            )}
                          </div>
                          <div className="flex flex-wrap items-center gap-2">
                            {report.interviewPrep.markdownBrief && (
                              <Button
                                type="button"
                                size="sm"
                                variant="outline"
                                onClick={() => copyText("prep_md", report.interviewPrep!.markdownBrief!)}
                                className="h-8 text-xs bg-white dark:bg-black/20"
                              >
                                {copiedKey === "prep_md" ? <Check className="mr-1 h-3.5 w-3.5 text-emerald-500" /> : <Copy className="mr-1 h-3.5 w-3.5" />}
                                {copiedKey === "prep_md" ? "已复制 Markdown" : "复制 Markdown 备考包"}
                              </Button>
                            )}
                            <Button
                              type="button"
                              size="sm"
                              variant="outline"
                              disabled={generatingPrep}
                              onClick={() => requestGenerateInterviewPrep(selectedPoolItem.jobId, true)}
                              className="h-8 text-xs bg-white dark:bg-black/20"
                            >
                              {generatingPrep ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <RefreshCw className="mr-1 h-3.5 w-3.5" />}
                              重新生成
                            </Button>
                          </div>
                        </div>

                        {/* 1. 开场自我介绍 */}
                        {report.interviewPrep.openingPitch && (
                          <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-2">
                            <div className="flex items-center justify-between">
                              <span className="text-xs font-bold text-foreground">1. 针对该岗定制的 30~60 秒开场自我介绍</span>
                              <button
                                type="button"
                                onClick={() => copyText("opening_pitch", report.interviewPrep!.openingPitch!)}
                                className="text-[11px] font-medium text-violet-700 dark:text-violet-300 hover:underline inline-flex items-center gap-1"
                              >
                                {copiedKey === "opening_pitch" ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                                {copiedKey === "opening_pitch" ? "已复制" : "复制"}
                              </button>
                            </div>
                            <p className="rounded-xl bg-slate-50 dark:bg-white/[0.04] p-3 text-xs leading-6 text-foreground/90 whitespace-pre-wrap privacy-mask-strong">
                              {report.interviewPrep.openingPitch}
                            </p>
                          </div>
                        )}

                        {/* 2. 高频必考题预测 */}
                        {report.interviewPrep.predictedQuestions && report.interviewPrep.predictedQuestions.length > 0 && (
                          <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-2.5">
                            <div className="text-xs font-bold text-foreground">2. 高频必考题预测与高分破题思路</div>
                            <div className="space-y-2.5">
                              {report.interviewPrep.predictedQuestions.map((pq, i) => (
                                <div
                                  key={i}
                                  className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.03] p-3 text-xs space-y-1.5"
                                >
                                  <div className="flex flex-wrap items-center gap-1.5">
                                    <span className="rounded bg-blue-500/12 text-blue-700 dark:text-blue-300 px-1.5 py-0.2 text-[10.5px] font-semibold">
                                      {pq.category || "高频题"}
                                    </span>
                                    <span className="font-bold text-foreground">
                                      Q{i + 1}. {pq.question}
                                    </span>
                                  </div>
                                  {pq.whyAsked && (
                                    <div className="text-[11.5px] text-muted-foreground">
                                      <strong>考察意图：</strong>
                                      {pq.whyAsked}
                                    </div>
                                  )}
                                  {pq.answerStrategy && (
                                    <div className="text-[11.5px] leading-5 text-foreground/90">
                                      <strong>高分答法：</strong>
                                      {pq.answerStrategy}
                                    </div>
                                  )}
                                </div>
                              ))}
                            </div>
                          </div>
                        )}

                        {/* 3. 个人专属 STAR 腹稿 */}
                        {report.interviewPrep.starScripts && report.interviewPrep.starScripts.length > 0 && (
                          <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-3">
                            <div className="flex items-center justify-between">
                              <span className="text-xs font-bold text-foreground">
                                3. 个人专属 STAR 项目回答腹稿（严格基于真实经历，无虚构数据）
                              </span>
                            </div>
                            <div className="space-y-3">
                              {report.interviewPrep.starScripts.map((st, i) => (
                                <div
                                  key={i}
                                  className="rounded-xl border border-violet-500/25 bg-violet-500/[0.04] p-3.5 space-y-2.5 text-xs privacy-mask-strong"
                                >
                                  <div className="flex flex-wrap items-center justify-between gap-2">
                                    <span className="font-bold text-violet-900 dark:text-violet-200">{st.title}</span>
                                    {st.targetCompetency && (
                                      <span className="rounded-full bg-white dark:bg-black/25 border border-violet-500/25 px-2 py-0.5 text-[10.5px] font-medium text-violet-700 dark:text-violet-300">
                                        证明能力：{st.targetCompetency}
                                      </span>
                                    )}
                                  </div>
                                  <div className="grid grid-cols-1 md:grid-cols-2 gap-2">
                                    <div className="rounded-lg bg-white dark:bg-[#171d29] border border-violet-500/15 p-2.5 leading-5">
                                      <strong className="text-violet-700 dark:text-violet-300">S 背景：</strong>
                                      <span className="text-foreground/90">{st.situation}</span>
                                    </div>
                                    <div className="rounded-lg bg-white dark:bg-[#171d29] border border-violet-500/15 p-2.5 leading-5">
                                      <strong className="text-violet-700 dark:text-violet-300">T 任务：</strong>
                                      <span className="text-foreground/90">{st.task}</span>
                                    </div>
                                    <div className="rounded-lg bg-white dark:bg-[#171d29] border border-violet-500/15 p-2.5 leading-5">
                                      <strong className="text-violet-700 dark:text-violet-300">A 行动：</strong>
                                      <span className="text-foreground/90">{st.action}</span>
                                    </div>
                                    <div className="rounded-lg bg-white dark:bg-[#171d29] border border-emerald-500/25 p-2.5 leading-5">
                                      <strong className="text-emerald-700 dark:text-emerald-300">R 结果呈现：</strong>
                                      <span className="text-foreground/90">{st.resultGuide}</span>
                                    </div>
                                  </div>
                                  {st.avoidPitfall && (
                                    <div className="text-[11px] text-amber-800 dark:text-amber-300">
                                      ⚠ 讲述避坑：{st.avoidPitfall}
                                    </div>
                                  )}
                                </div>
                              ))}
                            </div>
                          </div>
                        )}

                        {/* 4. 短板追问攻防 + 5. 反问面试官 + 6. 谈薪脚本 */}
                        <div className="grid grid-cols-1 xl:grid-cols-2 gap-4">
                          {report.interviewPrep.weaknessDefenses && report.interviewPrep.weaknessDefenses.length > 0 && (
                            <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-2.5 text-xs">
                              <div className="font-bold text-foreground">4. 短板与薄弱点追问攻防</div>
                              <div className="space-y-2">
                                {report.interviewPrep.weaknessDefenses.map((wd, i) => (
                                  <div key={i} className="rounded-xl bg-amber-500/[0.06] border border-amber-500/20 p-3 space-y-1 privacy-mask">
                                    <div className="font-semibold text-amber-900 dark:text-amber-200">短板：{wd.weakness}</div>
                                    {wd.likelyFollowUp && (
                                      <div className="text-[11px] text-muted-foreground">可能追问：{wd.likelyFollowUp}</div>
                                    )}
                                    <div className="text-[11.5px] leading-5 text-foreground/90">
                                      <strong>化解话术：</strong>
                                      {wd.defenseScript}
                                    </div>
                                  </div>
                                ))}
                              </div>
                            </div>
                          )}

                          <div className="space-y-4">
                            {report.interviewPrep.reverseQuestions && report.interviewPrep.reverseQuestions.length > 0 && (
                              <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-2.5 text-xs">
                                <div className="font-bold text-foreground flex items-center gap-1.5">
                                  <Compass className="h-3.5 w-3.5 text-blue-500" />
                                  5. 反向考察面试官清单
                                </div>
                                <div className="space-y-2">
                                  {report.interviewPrep.reverseQuestions.map((rq, i) => (
                                    <div key={i} className="rounded-lg bg-slate-50 dark:bg-white/[0.04] p-2.5 space-y-0.5">
                                      <div className="font-medium text-foreground">
                                        <span className="rounded bg-blue-500/12 text-blue-700 dark:text-blue-300 px-1.5 py-0.2 text-[10px] mr-1.5">
                                          {rq.category || "核实"}
                                        </span>
                                        {rq.question}
                                      </div>
                                      {rq.purpose && (
                                        <div className="text-[11px] text-muted-foreground">核实意图：{rq.purpose}</div>
                                      )}
                                    </div>
                                  ))}
                                </div>
                              </div>
                            )}

                            {report.interviewPrep.salaryNegotiationScript && (
                              <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-2 text-xs">
                                <div className="font-bold text-foreground flex items-center gap-1.5">
                                  <HelpCircle className="h-3.5 w-3.5 text-emerald-600" />
                                  6. 谈薪与底线话术脚本
                                </div>
                                <p className="rounded-xl bg-emerald-500/[0.06] border border-emerald-500/20 p-3 text-[11.5px] leading-6 text-foreground/90 whitespace-pre-wrap privacy-mask-strong">
                                  {report.interviewPrep.salaryNegotiationScript}
                                </p>
                              </div>
                            )}
                          </div>
                        </div>
                      </>
                    )}
                  </div>
                ) : (
                  /* ==================== Stage 3：一岗一策「简历微调与导出」（已打通简历中心母版与落盘闭环） ==================== */
                  (() => {
                    const masterResumes = centerResumes.filter((r) => (r.resumeKind || "MASTER") !== "TAILORED")
                    const savedJobTailored = centerResumes.find(
                      (r) =>
                        r.resumeKind === "TAILORED" &&
                        r.targetJobId === selectedPoolItem.jobId &&
                        (r.targetTrackId ?? null) === effectiveTrackId &&
                        (!r.targetPlatform || r.targetPlatform.toLowerCase() === platform.toLowerCase())
                    )
                    return (
                  <div className="space-y-4">
                    {/* 简历中心已落盘联动状态条 */}
                    {savedJobTailored && (
                      <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-violet-500/35 bg-violet-500/[0.07] px-3.5 py-2.5 text-xs">
                        <div className="flex flex-wrap items-center gap-2 text-violet-900 dark:text-violet-200">
                          <FileCheck2 className="h-4 w-4 text-violet-600 shrink-0" />
                          <span className="font-semibold">
                            已同步至简历中心{' '}
                            <Tooltip content="点击前往「简历中心」查看完整优化看板">
                              <Link
                                href={`/resumes?resumeId=${savedJobTailored.id}`}
                                className="inline-block underline decoration-violet-400/60 underline-offset-2 hover:text-violet-700 dark:hover:text-violet-100 privacy-mask-strong"
                              >
                                《{savedJobTailored.title}》
                              </Link>
                            </Tooltip>
                          </span>
                          <span className="rounded-full bg-white/80 dark:bg-black/25 px-2 py-0.2 text-[10.5px] font-medium">
                            {savedJobTailored.hasImageResume
                              ? platformDesc.supportsImageResume
                                ? "含 Boss 图片简历"
                                : "含配套图片简历"
                              : "暂未配图"}
                          </span>
                          {savedJobTailored.imagePredatesSuggestion && (
                            <span className="text-amber-800 dark:text-amber-300">建议已更新，若已修改简历请重新上传定稿图。</span>
                          )}
                          {platformDesc.deliveryMode === "CHAT_GREETING" && (
                            <span className="text-[11px] opacity-80">（打招呼弹窗自动优先匹配）</span>
                          )}
                        </div>
                        <div className="flex items-center gap-1.5 shrink-0">
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            onClick={() =>
                              void handlePrintCenterTailored(
                                savedJobTailored.id,
                                savedJobTailored.title || selectedPoolItem.jobName || "岗位定制简历"
                              )
                            }
                            className="h-7 px-2 text-[11px] bg-white dark:bg-black/25 border-violet-500/40 text-violet-700 dark:text-violet-200"
                          >
                            <Printer className="mr-1 h-3 w-3" />
                            打印 / 存 PDF
                          </Button>
                        </div>
                      </div>
                    )}

                    {!report.resumeTailor ? (
                      <div className="rounded-2xl border-2 border-dashed border-teal-400/55 bg-gradient-to-br from-teal-500/[0.06] to-emerald-500/[0.04] p-8 text-center space-y-4">
                        <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-2xl bg-teal-600/15 text-teal-600 dark:text-teal-300">
                          <PenLine className="h-6 w-6" />
                        </div>
                        <div className="space-y-1.5 max-w-xl mx-auto">
                          <h3 className="text-base font-bold text-foreground inline-flex items-center justify-center gap-1.5">
                            <span>一岗一策：为「{selectedPoolItem.jobName}」生成专属简历优化方案</span>
                            <InfoTip
                              maxWidth={360}
                              content="零编造约束，投递前请对照原简历复核。支持自由选择「简历中心」的任意母版，结合目标岗位 JD 和 Stage 1 研判要点生成定制简历，并可一键存入简历中心与生成 Boss 图片简历。"
                            />
                          </h3>
                          <p className="text-xs text-muted-foreground">
                            零编造原则 · 缺数据处以 <code className="rounded bg-slate-100 dark:bg-white/10 px-1 py-0.5 text-[11px]">[待补充真实数据]</code> 占位，生成后可一键存入简历中心。
                          </p>
                        </div>
                        <div className="flex flex-wrap justify-center gap-2 text-[11.5px]">
                          {[
                            "自由选用简历中心母版",
                            "JD 关键词命中 / 突出 / 缺口矩阵",
                            "原表述 → 建议改写逐条对照",
                            "一键存入简历中心 & 渲染图片简历",
                          ].map((tag) => (
                            <span
                              key={tag}
                              className="rounded-full border border-teal-500/25 bg-white/85 dark:bg-white/5 px-3 py-1 font-medium text-teal-800 dark:text-teal-300"
                            >
                              {tag}
                            </span>
                          ))}
                        </div>

                        {masterResumes.length > 0 && (
                          <div className="mx-auto flex max-w-md flex-wrap items-center justify-center gap-2 rounded-xl border border-teal-500/25 bg-white/90 dark:bg-[#141a26] px-3 py-2 text-xs">
                            <span className="font-medium text-foreground shrink-0">选用简历母版：</span>
                            <select
                              value={selectedTailorResumeId ?? ""}
                              onChange={(e) =>
                                setSelectedTailorResumeId(e.target.value ? Number(e.target.value) : null)
                              }
                              className="h-7 flex-1 min-w-[180px] rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#0d111a] px-2 text-xs text-foreground privacy-mask-strong"
                            >
                              <option value="">跟随当前方向绑定母版</option>
                              {masterResumes.map((r) => (
                                <option key={r.id} value={r.id}>
                                  {r.title || r.fileName}（{r.fileExt.toUpperCase()}
                                  {r.active ? " · 默认" : ""}）
                                </option>
                              ))}
                            </select>
                          </div>
                        )}

                        <div className="flex flex-wrap items-center justify-center gap-2.5">
                          <Button
                            type="button"
                            size="sm"
                            disabled={generatingTailor || !aiConfigured}
                            onClick={() => requestGenerateResumeTailor(selectedPoolItem.jobId, false)}
                            className="h-9 px-5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                          >
                            {generatingTailor ? (
                              <>
                                <Loader2 className="mr-1.5 h-4 w-4 animate-spin" />
                                正在生成一岗一策简历优化方案（约 10–25 秒）...
                              </>
                            ) : (
                              <>
                                <Sparkles className="mr-1.5 h-4 w-4" />
                                立即生成专属简历优化方案
                              </>
                            )}
                          </Button>
                        </div>
                      </div>
                    ) : (
                      <>
                        {/* Stage 3 顶部工具条 */}
                        <div className="rounded-2xl border border-teal-500/30 bg-teal-500/[0.06] px-4 py-3 space-y-2.5 text-xs">
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <div className="space-y-0.5">
                              <div className="flex flex-wrap items-center gap-2">
                                <span className="font-bold text-teal-900 dark:text-teal-200">
                                  一岗一策简历优化草稿已保存
                                </span>
                                {report.resumeTailor.sourceResumeTitle && (
                                  <span className="rounded-full border border-teal-500/30 bg-white/80 dark:bg-black/20 px-2 py-0.5 text-[10.5px] font-medium text-teal-800 dark:text-teal-200 privacy-mask-strong">
                                    母版：{report.resumeTailor.sourceResumeTitle}
                                  </span>
                                )}
                              </div>
                              <div className="text-[11px] text-muted-foreground tabular-nums">
                                {report.resumeTailor.modelUsed ? `模型：${report.resumeTailor.modelUsed} · ` : ""}
                                生成于 {formatDateTime(report.resumeTailor.generatedAt)}
                              </div>
                              {report.resumeTailor.stale && (
                                <p className="text-[11px] text-amber-700 dark:text-amber-300">
                                  简历母版、岗位信息或研判依据已更新。重新生成后可导出。
                                </p>
                              )}
                            </div>

                            <div className="flex flex-wrap items-center gap-2">
                              {masterResumes.length > 0 && (
                                <select
                                  value={selectedTailorResumeId ?? ""}
                                  onChange={(e) =>
                                    setSelectedTailorResumeId(e.target.value ? Number(e.target.value) : null)
                                  }
                                  title="切换简历母版后点「重新生成」"
                                  className="h-8 max-w-[190px] rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#141a26] px-2 text-xs text-foreground privacy-mask-strong"
                                >
                                  <option value="">跟随当前方向绑定母版</option>
                                  {masterResumes.map((r) => (
                                    <option key={r.id} value={r.id}>
                                      母版：{r.title || r.fileName}
                                    </option>
                                  ))}
                                </select>
                              )}
                              <Button
                                type="button"
                                size="sm"
                                variant="outline"
                                disabled={generatingTailor}
                                onClick={() => requestGenerateResumeTailor(selectedPoolItem.jobId, true)}
                                className="h-8 text-xs bg-white dark:bg-black/20"
                              >
                                {generatingTailor ? (
                                  <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
                                ) : (
                                  <RefreshCw className="mr-1 h-3.5 w-3.5" />
                                )}
                                重新生成
                              </Button>
                            </div>
                          </div>

                          {/* 存入简历中心闭环栏 + 导出按钮 */}
                          <div className="flex flex-wrap items-center justify-between gap-2 border-t border-teal-500/20 pt-2.5">
                            <div className="flex flex-wrap items-center gap-2">
                              <Button
                                type="button"
                                size="sm"
                                disabled={savingTailoredToCenter}
                                onClick={() => void handleSaveStage3ToResumeCenter()}
                                className="h-8 text-xs bg-primary hover:bg-primary/90 text-primary-foreground font-medium"
                              >
                                {savingTailoredToCenter ? (
                                  <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                                ) : (
                                  <FileCheck2 className="mr-1.5 h-3.5 w-3.5" />
                                )}
                                {savedJobTailored ? "更新简历中心优化方案" : "一键存入简历中心（AI 简历优化）"}
                              </Button>
                              <label className="inline-flex items-center gap-1.5 text-[11px] text-foreground cursor-pointer select-none">
                                <input
                                  type="checkbox"
                                  checked={saveTailoredWithImage}
                                  onChange={(e) => setSaveTailoredWithImage(e.target.checked)}
                                  className="h-3.5 w-3.5 rounded accent-teal-600"
                                />
                                <span>同步生成 Boss 图片简历</span>
                              </label>
                            </div>

                            <div className="flex flex-wrap items-center gap-1.5">
                              {report.resumeTailor.tailoredResumeMarkdown && (
                                <>
                                  <Button
                                    type="button"
                                    size="sm"
                                    onClick={() => {
                                      const error = printTailoredResumeMarkdown(
                                        `定制简历_${selectedPoolItem.companyName || "公司"}_${selectedPoolItem.jobName || selectedPoolItem.jobId}`,
                                        report.resumeTailor!.tailoredResumeMarkdown!
                                      )
                                      if (error) setNotice({ success: false, text: error })
                                    }}
                                    className="h-8 text-xs bg-teal-600 hover:bg-teal-700 text-white"
                                  >
                                    <Printer className="mr-1 h-3.5 w-3.5" />
                                    打印 / 存 PDF
                                  </Button>
                                  <Button
                                    type="button"
                                    size="sm"
                                    variant="outline"
                                    onClick={() =>
                                      void downloadMarkdown(
                                        `定制简历_${selectedPoolItem.companyName || "公司"}_${selectedPoolItem.jobName || selectedPoolItem.jobId}.md`,
                                        report.resumeTailor!.tailoredResumeMarkdown!,
                                        true
                                      )
                                    }
                                    className="h-8 text-xs bg-white dark:bg-black/20 border-emerald-500/40 text-emerald-700 dark:text-emerald-300"
                                  >
                                    <FileText className="mr-1 h-3.5 w-3.5" />
                                    导出 .md
                                  </Button>
                                </>
                              )}
                              {report.resumeTailor.markdownExport && (
                                <Button
                                  type="button"
                                  size="sm"
                                  variant="outline"
                                  onClick={() => copyText("tailor_md", report.resumeTailor!.markdownExport!)}
                                  className="h-8 text-xs bg-white dark:bg-black/20"
                                >
                                  {copiedKey === "tailor_md" ? (
                                    <Check className="mr-1 h-3.5 w-3.5 text-emerald-500" />
                                  ) : (
                                    <Copy className="mr-1 h-3.5 w-3.5" />
                                  )}
                                  {copiedKey === "tailor_md" ? "已复制方案" : "复制微调方案"}
                                </Button>
                              )}
                            </div>
                          </div>
                        </div>

                        {/* 1. 定制投递定位 + 个人优势总结 + 前置排序 */}
                        <div className="grid grid-cols-1 xl:grid-cols-12 gap-4">
                          <div className="xl:col-span-7 rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-3">
                            <div className="flex items-center justify-between gap-2">
                              <span className="text-xs font-bold text-foreground">
                                1. 定制投递定位与「个人优势 / 总结」草稿
                              </span>
                              {report.resumeTailor.tailoredSummary && (
                                <button
                                  type="button"
                                  onClick={() =>
                                    copyText(
                                      "tailor_summary",
                                      [report.resumeTailor?.targetPositioning, report.resumeTailor?.tailoredSummary]
                                        .filter(Boolean)
                                        .join("\n\n")
                                    )
                                  }
                                  className="text-[11px] font-medium text-teal-700 dark:text-teal-300 hover:underline inline-flex items-center gap-1 cursor-pointer"
                                >
                                  {copiedKey === "tailor_summary" ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                                  {copiedKey === "tailor_summary" ? "已复制" : "复制定位与总结"}
                                </button>
                              )}
                            </div>
                            {report.resumeTailor.targetPositioning && (
                              <div className="rounded-xl border border-teal-500/25 bg-teal-500/[0.06] px-3 py-2 text-xs font-semibold text-teal-900 dark:text-teal-200">
                                简历主标题定位：{report.resumeTailor.targetPositioning}
                              </div>
                            )}
                            {report.resumeTailor.tailoredSummary && (
                              <p className="rounded-xl bg-slate-50 dark:bg-white/[0.04] p-3 text-xs leading-6 text-foreground/90 whitespace-pre-wrap privacy-mask-strong">
                                {report.resumeTailor.tailoredSummary}
                              </p>
                            )}
                          </div>

                          <div className="xl:col-span-5 rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-2.5">
                            <div className="flex items-center gap-1.5 text-xs font-bold text-foreground">
                              <ListOrdered className="h-3.5 w-3.5 text-teal-600" />
                              2. 建议简历前置展示顺序
                            </div>
                            {report.resumeTailor.priorityOrder && report.resumeTailor.priorityOrder.length > 0 ? (
                              <ol className="space-y-2 text-xs">
                                {report.resumeTailor.priorityOrder.map((step, i) => (
                                  <li
                                    key={i}
                                    className="flex items-start gap-2 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.03] px-3 py-2 leading-5 text-foreground/90"
                                  >
                                    <span className="mt-0.5 flex h-4 w-4 shrink-0 items-center justify-center rounded-full bg-teal-600 text-[10px] font-bold text-white">
                                      {i + 1}
                                    </span>
                                    <span>{step}</span>
                                  </li>
                                ))}
                              </ol>
                            ) : (
                              <p className="text-xs text-muted-foreground">按当前简历主线顺序即可，重点突出下方改写条目。</p>
                            )}
                          </div>
                        </div>

                        {/* 3. JD 核心关键词对齐矩阵 */}
                        {report.resumeTailor.keywordAlignments && report.resumeTailor.keywordAlignments.length > 0 && (
                          <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-3">
                            <div className="flex flex-wrap items-center justify-between gap-2">
                              <div className="flex items-center gap-1.5 text-xs font-bold text-foreground">
                                <Tag className="h-3.5 w-3.5 text-teal-600" />
                                3. JD 核心关键词对齐矩阵
                              </div>
                              <div className="flex flex-wrap items-center gap-1.5 text-[10.5px] font-semibold">
                                <span className="rounded-full bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 px-2 py-0.5">
                                  已命中 {report.resumeTailor.keywordAlignments.filter((k) => k.status === "MATCHED").length}
                                </span>
                                <span className="rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2 py-0.5">
                                  建议突出{" "}
                                  {
                                    report.resumeTailor.keywordAlignments.filter(
                                      (k) => k.status !== "MATCHED" && k.status !== "GAP"
                                    ).length
                                  }
                                </span>
                                <span className="rounded-full bg-rose-500/12 text-rose-700 dark:text-rose-300 px-2 py-0.5">
                                  真实缺口·勿虚构{" "}
                                  {report.resumeTailor.keywordAlignments.filter((k) => k.status === "GAP").length}
                                </span>
                              </div>
                            </div>
                            <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5">
                              {report.resumeTailor.keywordAlignments.map((kw, i) => {
                                const isMatched = kw.status === "MATCHED"
                                const isGap = kw.status === "GAP"
                                const badgeCls = isMatched
                                  ? "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 border-emerald-500/30"
                                  : isGap
                                  ? "bg-rose-500/12 text-rose-700 dark:text-rose-300 border-rose-500/30"
                                  : "bg-amber-500/15 text-amber-800 dark:text-amber-300 border-amber-500/30"
                                const statusText = isMatched ? "已命中" : isGap ? "真实缺口·勿虚构" : "建议突出"
                                return (
                                  <div
                                    key={i}
                                    className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.03] px-3 py-2.5 text-xs space-y-1"
                                  >
                                    <div className="flex flex-wrap items-center justify-between gap-1.5">
                                      <span className="font-bold text-foreground">{kw.keyword}</span>
                                      <span className={`rounded border px-1.5 py-0.2 text-[10px] font-semibold ${badgeCls}`}>
                                        {statusText}
                                      </span>
                                    </div>
                                    {kw.actionHint && (
                                      <div className="text-[11.5px] leading-5 text-muted-foreground">{kw.actionHint}</div>
                                    )}
                                  </div>
                                )
                              })}
                            </div>
                          </div>
                        )}

                        {/* 4. 经历与项目表述逐条微调对照 */}
                        {report.resumeTailor.rewriteSuggestions && report.resumeTailor.rewriteSuggestions.length > 0 && (
                          <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-3">
                            <div className="text-xs font-bold text-foreground">
                              4. 经历与项目表述逐条微调对照（严格锚定真实经历，缺失数据以占位符标出）
                            </div>
                            <div className="space-y-3">
                              {report.resumeTailor.rewriteSuggestions.map((rw, i) => (
                                <div
                                  key={i}
                                  className="rounded-xl border border-teal-500/25 bg-teal-500/[0.03] p-3.5 space-y-2.5 text-xs"
                                >
                                  <div className="flex flex-wrap items-center justify-between gap-2">
                                    <span className="inline-flex flex-wrap items-center gap-1.5 font-bold text-teal-900 dark:text-teal-200">
                                      <span className="rounded bg-teal-600/15 px-1.5 py-0.5 text-[10.5px] text-teal-700 dark:text-teal-300">
                                        {rw.section || "项目经历"}
                                      </span>
                                      {rw.projectName && (
                                        <span className="rounded bg-emerald-600/15 px-1.5 py-0.5 text-[10.5px] text-emerald-800 dark:text-emerald-200 privacy-mask-strong">
                                          锚定项目：{rw.projectName}
                                        </span>
                                      )}
                                      改写建议 #{i + 1}
                                    </span>
                                    <button
                                      type="button"
                                      onClick={() => copyText(`rw_${i}`, rw.suggestedRewrite)}
                                      className="text-[11px] font-medium text-teal-700 dark:text-teal-300 hover:underline inline-flex items-center gap-1 cursor-pointer"
                                    >
                                      {copiedKey === `rw_${i}` ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                                      {copiedKey === `rw_${i}` ? "已复制改写" : "复制改写"}
                                    </button>
                                  </div>
                                  <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5">
                                    <div className="rounded-lg bg-white dark:bg-[#171d29] border border-slate-200/80 dark:border-white/10 p-2.5 space-y-1">
                                      <div className="text-[10.5px] font-semibold text-muted-foreground">当前侧重 / 原表述</div>
                                      <div className="text-[11.5px] leading-5 text-foreground/80 whitespace-pre-wrap privacy-mask-strong">
                                        {rw.originalFocus || "原简历相关描述偏泛，建议按右侧聚焦改写"}
                                      </div>
                                    </div>
                                    <div className="rounded-lg bg-white dark:bg-[#171d29] border border-teal-500/30 p-2.5 space-y-1">
                                      <div className="text-[10.5px] font-semibold text-teal-700 dark:text-teal-300">
                                        建议改写草稿
                                      </div>
                                      <div className="text-[11.5px] leading-5 text-foreground whitespace-pre-wrap privacy-mask-strong">
                                        {rw.suggestedRewrite}
                                      </div>
                                    </div>
                                  </div>
                                  {rw.rationale && (
                                    <div className="text-[11px] text-muted-foreground">
                                      <strong className="text-foreground/80">改写意图：</strong>
                                      {rw.rationale}
                                    </div>
                                  )}
                                </div>
                              ))}
                            </div>
                          </div>
                        )}

                        {/* 5. 建议弱化 / 精简的非核心内容 */}
                        {report.resumeTailor.trimSuggestions && report.resumeTailor.trimSuggestions.length > 0 && (
                          <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] p-4 space-y-2.5 text-xs">
                            <div className="flex items-center gap-1.5 font-bold text-foreground">
                              <Scissors className="h-3.5 w-3.5 text-slate-500" />
                              5. 建议弱化或精简的非核心内容（提升 HR 15 秒扫读信噪比）
                            </div>
                            <ul className="space-y-1.5">
                              {report.resumeTailor.trimSuggestions.map((trim, i) => (
                                <li
                                  key={i}
                                  className="rounded-lg bg-slate-50 dark:bg-white/[0.04] px-3 py-2 text-[11.5px] leading-5 text-foreground/85"
                                >
                                  • {trim}
                                </li>
                              ))}
                            </ul>
                          </div>
                        )}

                        {/* 6. R3 岗位定制版完整简历预览与纯净打印导出 */}
                        {report.resumeTailor.tailoredResumeMarkdown && (
                          <details className="rounded-2xl border border-emerald-500/30 bg-white dark:bg-[#171d29] p-4 text-xs group">
                            <summary className="flex flex-wrap items-center justify-between gap-2 cursor-pointer select-none list-none">
                              <div className="flex items-center gap-2 font-bold text-foreground">
                                <FileText className="h-3.5 w-3.5 text-emerald-600" />
                                <span>6. 合并微调后的岗位定制版简历预览（零编造合成）</span>
                                <span className="rounded-full bg-emerald-500/12 px-2 py-0.5 text-[10px] font-medium text-emerald-700 dark:text-emerald-300">
                                  点击展开预览
                                </span>
                              </div>
                              <div className="flex items-center gap-2" onClick={(e) => e.stopPropagation()}>
                                <button
                                  type="button"
                                  onClick={() =>
                                    copyText("tailored_resume_md", report.resumeTailor!.tailoredResumeMarkdown!)
                                  }
                                  className="text-[11px] font-medium text-teal-700 dark:text-teal-300 hover:underline inline-flex items-center gap-1"
                                >
                                  {copiedKey === "tailored_resume_md" ? (
                                    <Check className="h-3 w-3" />
                                  ) : (
                                    <Copy className="h-3 w-3" />
                                  )}
                                  {copiedKey === "tailored_resume_md" ? "已复制定制简历" : "复制定制简历"}
                                </button>
                              </div>
                            </summary>
                            <div className="mt-3 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-black/25 p-3.5 max-h-96 overflow-y-auto whitespace-pre-wrap font-mono text-[11.5px] leading-relaxed text-foreground/90 privacy-mask-strong">
                              {report.resumeTailor.tailoredResumeMarkdown}
                            </div>
                          </details>
                        )}
                      </>
                    )}
                  </div>
                    )
                  })()
                )}
              </>
            )}
          </section>
        </div>
      )}

      {/* 复用岗位列表同款右侧滑出抽屉（带技能荧光高亮的原始 JD + 初筛分 + 公司与观测 + ↑↓ 切换） */}
      <BossJobDetailDrawer
        platform={platform}
        job={drawerOpen ? jobDetail : null}
        selectedTrackId={effectiveTrackId}
        activeTab={drawerTab}
        onTabChange={setDrawerTab}
        currentIndex={filteredItems.findIndex((it) => it.jobId === selectedJobId)}
        totalOnPage={filteredItems.length}
        onPrev={() => {
          const idx = filteredItems.findIndex((it) => it.jobId === selectedJobId)
          if (idx > 0) setSelectedJobId(filteredItems[idx - 1].jobId)
        }}
        onNext={() => {
          const idx = filteredItems.findIndex((it) => it.jobId === selectedJobId)
          if (idx >= 0 && idx < filteredItems.length - 1) setSelectedJobId(filteredItems[idx + 1].jobId)
        }}
        onClose={() => setDrawerOpen(false)}
        prefHint={prefHint}
        deliveringId={jobDetail && deliveringJob(jobDetail.id) ? jobDetail.id : deliveringId}
        updatingObsId={updatingObsId}
        blacklistingCompany={blacklistingCompany}
        ignoreDisabledReason={selectedIgnoreBlocked ? IGNORE_RUNNING_HINT : undefined}
        onDeliver={
          platformDesc.supportsSingleDeliver
            ? (targetJob, customGreeting, trackId) => handleOpenGreetingConfirm(targetJob, customGreeting, trackId)
            : undefined
        }
        onMarkDelivered={(targetJob) => void handleMarkDeliveredManual(targetJob)}
        onUnmarkDelivered={(targetJob) => void handleUnmarkDeliveredManual(targetJob)}
        originalJobUrl={jobDetail?.jobUrl}
        onToggleIgnore={handleToggleIgnoreJob}
        onMarkClosed={handleMarkJobClosed}
        onBlacklistCompany={handleQuickBlacklistCompany}
        onQueueAiDeep={(jobs, forceRefreshCompany, trackId) => {
          if (jobs.length > 0) {
            void handleReanalyzeJob(jobs[0].id, Boolean(forceRefreshCompany), trackId)
            setReportRefreshSeq((n) => n + 1)
          }
        }}
        aiTaskForTrack={(trackId) => selectedPoolItem?.activeTask?.trackId === trackId ? selectedPoolItem.activeTask : null}
        aiReportRefreshKey={reportRefreshSeq}
        onReportNotice={setNotice}
        onTrackerChanged={handleTrackerChanged}
        onCompanyNotesChanged={handleCompanyNotesChanged}
      />

      {/* AI 参谋高级提示词设置弹窗（不离开当前报告即可查看/微调 Stage 1 & Stage 2 提示词） */}
      <AiAdvisorPromptSettingsModal
        platform={platform}
        open={showPromptSettings}
        onClose={() => setShowPromptSettings(false)}
        onSaved={(msg) => setNotice({ success: true, text: msg })}
      />

      {/* 所见即所发打招呼确认弹窗（Boss） */}
      <BossGreetingConfirmModal
        job={greetingModalJob}
        trackId={greetingModalTrackId}
        initialGreeting={greetingModalDraft}
        sending={greetingModalJob != null && deliveringId === greetingModalJob.id}
        onClose={() => setGreetingModalJob(null)}
        onConfirm={(target, options) => handleConfirmDeliver(target, options)}
      />

      {/* 非 Boss 平台单岗投递二次确认弹窗 */}
      <PlatformSingleDeliverModal
        platform={platform}
        job={singleDeliverModalJob}
        submitting={singleDeliverModalJob != null && deliveringId === singleDeliverModalJob.id}
        errorText={singleDeliverError?.text}
        unconfirmed={singleDeliverError?.unconfirmed}
        onClose={() => {
          setSingleDeliverModalJob(null)
          setSingleDeliverError(null)
        }}
        onConfirm={(target) => void handleConfirmSingleDeliver(target)}
      />

      {/* 跟进中岗位忽略保护确认框 */}
      <ConfirmDialog
        open={Boolean(ignoreTrackedTarget)}
        onClose={() => setIgnoreTrackedTarget(null)}
        onConfirm={() => {
          if (ignoreTrackedTarget) return handleSetPoolItemStatus(ignoreTrackedTarget, "IGNORED")
        }}
        tone="warning"
        icon={<EyeOff className="h-[18px] w-[18px]" />}
        title={ignoreTrackedTarget ? `忽略「${ignoreTrackedTarget.jobName || "该岗位"}」？` : ""}
        subtitle={
          ignoreTrackedTarget
            ? [
                ignoreTrackedTarget.companyName,
                ignoreTrackedTarget.tracker?.stageLabel ||
                  (ignoreTrackedTarget.tracker ? trackerStageMeta(ignoreTrackedTarget.tracker.stage).label : null),
              ]
                .filter(Boolean)
                .join(" · ")
            : undefined
        }
        description="该岗位仍在跟进中，忽略后将从决策池与岗位列表隐藏，可随时恢复。"
        confirmLabel="确认忽略"
        confirmDisabled={isAwaitingFirstReport(items.find((item) => item.jobId === ignoreTrackedTarget?.jobId))}
        loading={Boolean(ignoreTrackedTarget && updatingObsId === ignoreTrackedTarget.jobId)}
        loadingLabel="处理中..."
      />

      {/* 一键忽略全部建议跳过岗确认框 */}
      <ConfirmDialog
        open={confirmIgnoreAllSkipOpen}
        onClose={() => setConfirmIgnoreAllSkipOpen(false)}
        onConfirm={handleBatchIgnoreSkip}
        tone="warning"
        icon={<EyeOff className="h-[18px] w-[18px]" />}
        title={`忽略全部 ${skippableSkipItems.length} 个跳过岗？`}
        description={[
          "将从决策池与岗位列表隐藏，保留历史报告，可随时恢复。",
          trackedSkipCount > 0 ? `已保留 ${trackedSkipCount} 个跟进中岗位。` : "",
          otherTrackSkipCount > 0 ? `已自动保留 ${otherTrackSkipCount} 个其他方向较匹配岗位。` : "",
        ].filter(Boolean).join("")}
        confirmLabel="确认忽略"
        confirmDisabled={skippableSkipItems.length === 0 || updatingObsId != null}
        loading={batchIgnoringSkip}
        loadingLabel="处理中..."
      />
      {aiConfirmDialog}
    </div>
  )
}
