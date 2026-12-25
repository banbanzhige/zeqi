"use client"

import { memo, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from "react"
import { createPortal } from "react-dom"
import Link from "next/link"
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Select } from "@/components/ui/select"
import { Label } from "@/components/ui/label"
import { InfoTip, Tooltip } from "@/components/ui/tooltip"
import PageHeader from "@/app/components/PageHeader"
import { useAiActionConfirm } from "@/app/components/useAiActionConfirm"
import { emitJobFeedbackPrompt } from "@/app/components/FeedbackReasonToast"
import { createTimeoutSignal, isImeSafeEnter } from "@/lib/utils"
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
  useQueueCenter,
  type SingleDeliverFinishedDetail,
} from "@/app/components/SingleDeliverProvider"
import BatchDeliverModal, {
  DEFAULT_MANUAL_BATCH_LIMIT,
  getBatchDeliveryExclusionReason,
  isEligibleForQuickSelect,
  type BatchDeliverSnapshot,
} from "@/app/components/workbench/BatchDeliverModal"
import { COLLECTION_LIMIT_BOUNDS, UNRESTRICTED_LIMIT_MAX, clampInt } from "@/lib/collection-limits"
import {
  BiRefresh,
  BiDownload,
  BiBarChart,
  BiBriefcase,
  BiSlider,
  BiSearch,
  BiMap,
  BiFilterAlt,
  BiChevronDown,
  BiX,
} from "react-icons/bi"
import {
  AlertTriangle,
  Archive,
  Check,
  ChevronDown,
  ChevronUp,
  Columns3,
  ExternalLink,
  EyeOff,
  Loader2,
  MoreHorizontal,
  Radar,
  RotateCcw,
  Send,
  ShieldAlert,
  Sparkles,
  Star,
  Wand2,
  XCircle,
} from "lucide-react"
import {
  StaleJobCleanupModal,
  fetchVerifyAvailabilityStatus,
  type PriorObservationState,
  type VerifyAvailabilitySnapshot,
} from "./StaleJobCleanupModal"
import MarketInsightsPanel, { type InsightTrackOption, type MarketInsightsMetaSnapshot } from "./MarketInsightsPanel"
import BossJobDetailDrawer, {
  type BossJob,
  type DrawerTab,
  type UserPreferenceHint,
} from "./BossJobDetailDrawer"
import type { AnalysisTask, QueueSummary } from "./AiDeepReportPanel"
import { enqueueAnalysisGroups, isActiveAnalysisTask, jobTrackKey, mergeAnalysisTasks } from "@/lib/analysis-tasks"
import {
  type ApplicationTracker,
  isChatFirstPlatform,
  resumeSentBadgeMeta,
  trackerStageLabel,
  trackerStageMeta,
} from "./ApplicationTrackerBar"
import { API_BASE } from "@/lib/api"
import { useCommuteOriginStore, type CommuteOriginSummary } from "@/lib/commute-origin"
import { CommuteOriginQuickDialog } from "@/app/components/CommuteOriginField"
import { handleControlledJobLinkClick, openInControlledBrowser } from "@/lib/controlled-browser"
import { getPlatformDescriptor, type PlatformId } from "@/lib/platforms"
import { notifyStarsChanged } from "@/lib/explore-search"
import { createSSEWithBackoff } from "@/lib/sse"
import { formatVetoReasonsForDisplay, maskVetoReasonForPrivacy } from "@/lib/veto-display"
import { usePrivacy } from "@/app/components/PrivacyProvider"
import { getTrackColorStyle } from "@/app/preferences/components/job-track-types"
import {
  formatCompanyTierLabel,
  formatDeadlineCountdown,
  formatRecruitmentTypeLabel,
} from "@/app/soe/components/soe-types"

type PagedResult = {
  discoveryCursor?: string
  newMatchingCount?: number | null
  items: BossJob[]
  total: number
  page: number
  size: number
  sortBy?: string
  hasDistanceResults?: boolean | null
  distanceOrigin?: CommuteOriginSummary | null
  gradeCounts?: Record<string, number>
  unseenCount?: number
  ignoredCount?: number
  aiDeepCount?: number
  trackedCount?: number
  interviewingCount?: number
  offerCount?: number
  resumeNotSentCount?: number
  resumeUnconfirmedCount?: number
  resumeImageSentCount?: number
  resumeSentCount?: number
  rescoringInProgress?: boolean
  pendingScoreCount?: number
  sourceKeywordCounts?: Array<{ name: string; count: number }>
  sourceCounts?: Record<string, number>
}

export type JobListSort = "score" | "ai_score" | "freshness" | "latest" | "salary" | "deadline" | "distance"

export type BossFilterState = {
  statuses: string[]
  location: string
  industry: string
  experience: string
  degree: string
  minK: string
  maxK: string
  keyword: string
  sourceKeyword: string
  sourceFilter?: string
  filterHeadhunter: boolean
}

export const DEFAULT_BOSS_FILTER: BossFilterState = {
  statuses: [],
  location: "",
  industry: "",
  experience: "",
  degree: "",
  minK: "",
  maxK: "",
  keyword: "",
  sourceKeyword: "",
  sourceFilter: "",
  filterHeadhunter: false,
}

const JOB_FILTER_QUERY_FIELDS = [
  "location", "industry", "experience", "degree", "minK", "maxK", "keyword", "sourceKeyword", "sourceFilter",
] as const

export function readJobFilterParams(params: URLSearchParams): Partial<BossFilterState> {
  const filters: Partial<BossFilterState> = {}
  for (const key of JOB_FILTER_QUERY_FIELDS) {
    const value = params.get(key)?.trim()
    if (value) filters[key] = value
  }
  const status = params.get("status")
  if (status) filters.statuses = status.split(",").map((value) => value.trim()).filter(Boolean)
  if (params.get("filterHeadhunter") === "true") filters.filterHeadhunter = true
  return filters
}

export function writeJobFilterParams(params: URLSearchParams, filters: BossFilterState) {
  for (const key of JOB_FILTER_QUERY_FIELDS) {
    const value = (filters[key] ?? "").trim()
    if (value) params.set(key, value)
  }
  if (filters.statuses.length) params.set("status", filters.statuses.join(","))
  if (filters.filterHeadhunter) params.set("filterHeadhunter", "true")
}

const DEFAULT_PREF_HINT: UserPreferenceHint = {
  homeCity: null,
  coreSkills: [],
  bonusSkills: [],
  preferredDistricts: [],
  expectedSalaryMinK: null,
  expectedSalaryMaxK: null,
  dimensionWeights: {},
}

type ExtraColsState = {
  expDegree: boolean
  industry: boolean
  hrDetail: boolean
  recruitmentStatus: boolean
  firstSeen: boolean
  address: boolean
}

const DEFAULT_EXTRA_COLS: ExtraColsState = {
  expDegree: false,
  industry: false,
  hrDetail: false,
  recruitmentStatus: false,
  firstSeen: false,
  address: false,
}

const EXTRA_COLS_STORAGE_KEY = "boss_table_extra_cols_v1"

const DECISION_MAKER_HR_REGEX = /创始人|联合创始人|CEO|CTO|COO|VP|副总裁|总裁|总经理|总监|合伙人|技术负责人|研发负责人|部门负责人|技术经理|研发经理|主管/i

function getDimMeta(
  job: BossJob,
  dimKey: string,
  prefHint: UserPreferenceHint
): { tooltip: string; score: number | null; isHigh: boolean; isTop: boolean; isLow: boolean; highWeight: boolean } {
  const dim = job.preScreen?.dimensions?.[dimKey]
  const star = prefHint.dimensionWeights[dimKey]
  const highWeight = star != null && star >= 7
  if (!dim || dim.status !== "SCORED" || dim.score == null) {
    return { tooltip: "", score: null, isHigh: false, isTop: false, isLow: false, highWeight }
  }
  const score = dim.score
  const weightText = star != null ? ` · 权重 ${star}★` : ""
  const tooltip = `${dim.label} ${score.toFixed(0)}分${weightText}${dim.reason ? ` · ${dim.reason}` : ""}`
  return {
    tooltip,
    score,
    isHigh: score >= 80,
    isTop: score >= 90,
    isLow: score < 50,
    highWeight,
  }
}

function resolveRecruitmentBadge(status?: string): { label: string; cls: string } | null {
  const s = (status || "").trim()
  if (!s) return null
  if (/急/.test(s)) {
    return { label: s, cls: "bg-rose-500/12 text-rose-700 dark:text-rose-300 font-semibold" }
  }
  if (/暂停|关闭|下线|结束|停招/.test(s)) {
    return { label: s, cls: "bg-slate-200 text-slate-700 dark:bg-slate-700 dark:text-slate-200" }
  }
  return null
}

function resolveFreshness(job: BossJob): { label: string; cls: string; tip: string } {
  if (job.staleArchived && !(job.platformClosed && !job.userArchived)) {
    return {
      label: "久未见已收起",
      cls: "bg-amber-100/90 text-amber-800 dark:bg-amber-900/35 dark:text-amber-300",
      tip: "已本地软收起出推荐池（未实测停招）；后续扫描若再次翻出将自动恢复在招并标记变动，也可随时撤销恢复",
    }
  }
  if (job.userArchived) {
    return {
      label: "已归档停招",
      cls: "bg-slate-200 text-slate-700 dark:bg-slate-700 dark:text-slate-200",
      tip: "你已手动标记停招归档（可随时取消归档恢复，后续扫描识别为老岗不重复打扰）",
    }
  }
  if (job.platformClosed || job.observationStatus === "CLOSED_CONFIRMED") {
    return {
      label: "平台已停招",
      cls: "bg-rose-100 text-rose-700 dark:bg-rose-900/40 dark:text-rose-300",
      tip: "原招聘平台已确认该岗位停止招聘",
    }
  }
  if (job.userIgnored || job.observationStatus === "IGNORED") {
    return {
      label: "已忽略",
      cls: "bg-slate-200 text-slate-700 dark:bg-slate-700 dark:text-slate-200",
      tip: "你已手动移出默认推荐池",
    }
  }
  if (job.observationStatus === "UNSEEN_RECENTLY") {
    return {
      label: "近期未见",
      cls: "bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300",
      tip: "超过观测预警天数未再次扫到，岗位可能已下线或停止活跃",
    }
  }
  if (job.observedDays != null) {
    if (job.observedDays <= 1) {
      return {
        label: "新发现 1天",
        cls: "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 font-semibold",
        tip: `累计观测 ${job.seenCount ?? 1} 次，刚放出的新鲜岗位`,
      }
    }
    if (job.observedDays >= 30) {
      return {
        label: `长期 ${job.observedDays}天`,
        cls: "bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300",
        tip: `已持续挂牌 ${job.observedDays} 天（累计 ${job.seenCount ?? 1} 次），注意甄别是否“僵尸岗”`,
      }
    }
    return {
      label: `在招 ${job.observedDays}天`,
      cls: "bg-emerald-100/80 text-emerald-800 dark:bg-emerald-900/30 dark:text-emerald-300",
      tip: `持续观测 ${job.observedDays} 天（累计命中 ${job.seenCount ?? 1} 次）`,
    }
  }
  const todayStr = new Date().toISOString().slice(0, 10)
  const createdDate = (job.firstSeenAt || job.createdAt || "").slice(0, 10)
  if (createdDate && createdDate === todayStr) {
    return {
      label: "今日入库",
      cls: "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 font-medium",
      tip: `首次入库日期 ${createdDate}，待后续增量快扫持续跟踪在招时长`,
    }
  }
  return {
    label: createdDate ? `入库 ${createdDate.slice(5)}` : "首次采集",
    cls: "bg-slate-100 text-slate-700 dark:bg-white/10 dark:text-slate-300",
    tip: "历史单次采集记录，运行「增量快扫」后将开始累积真实在招天数",
  }
}

const AnalysisContent = memo(function AnalysisContent({
  platform = "boss",
  selectedTrackId = null,
  availableTracks,
  onSelectTrack,
  showHeader = false,
  viewMode = "all",
  directionBarSlot,
  filters,
  onFiltersChange,
  onDataMutated,
  onNavigateToJobs,
  jobSort,
  onJobSortChange,
  onOpenCommuteMap,
  externalGradesIntent,
  externalRefreshSignal = 0,
  focusJobId = null,
  onFocusJobConsumed,
  onTriggerScanNow,
  onOpenConfig,
  emptyLocationSummary,
}: {
  platform?: PlatformId
  selectedTrackId?: number | null
  availableTracks?: InsightTrackOption[]
  onSelectTrack?: (trackId: number) => void
  showHeader?: boolean
  viewMode?: "all" | "jobs" | "charts"
  directionBarSlot?: ReactNode
  filters?: BossFilterState
  onFiltersChange?: (next: BossFilterState) => void
  onDataMutated?: () => void
  onNavigateToJobs?: (intent: { location?: string; keyword?: string; grades?: string[]; filters?: BossFilterState; observationFilter?: "DEFAULT" | "ALL" }) => void
  jobSort?: JobListSort
  onJobSortChange?: (sort: JobListSort) => void
  onOpenCommuteMap?: () => void
  externalGradesIntent?: { grades: string[]; seq: number; observationFilter?: "DEFAULT" | "ALL" } | null
  externalRefreshSignal?: number
  focusJobId?: number | null
  onFocusJobConsumed?: () => void
  onTriggerScanNow?: () => void
  onOpenConfig?: () => void
  emptyLocationSummary?: string
}) {
  const platformDesc = getPlatformDescriptor(platform)
  const showJobs = viewMode === "all" || viewMode === "jobs"
  const showCharts = viewMode === "all" || viewMode === "charts"
  const [aiSummaryTriggerSeq, setAiSummaryTriggerSeq] = useState(0)
  const [insightsMeta, setInsightsMeta] = useState<MarketInsightsMetaSnapshot | null>(null)
  const [hrCapability, setHrCapability] = useState<{ platform: PlatformId; enabled: boolean } | null>(null)
  const hasHrActiveStatus = hrCapability?.platform === platform
    ? hrCapability.enabled
    : platformDesc.hasHrActiveStatus

  useEffect(() => {
    if (!showJobs) return
    const controller = new AbortController()
    fetch(API_BASE + "/api/scoring/platforms", { signal: controller.signal })
      .then((res) => res.ok ? res.json() : null)
      .then((data) => {
        const enabled = data?.byPlatform?.[platform]?.hasHrActiveStatus
        if (!controller.signal.aborted && typeof enabled === "boolean") {
          setHrCapability({ platform, enabled })
        }
      })
      .catch(() => {})
    return () => controller.abort()
  }, [platform, showJobs])

  const [items, setItems] = useState<BossJob[]>([])
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(1)
  const [size, setSize] = useState(20)
  const [inputPage, setInputPage] = useState<number | string>(1)
  const [inputSize, setInputSize] = useState<number | string>(20)

  const [internalFilters, setInternalFilters] = useState<BossFilterState>(filters ?? DEFAULT_BOSS_FILTER)
  const activeFilters = filters ?? internalFilters
  const updateFilters = (patch: Partial<BossFilterState> | ((prev: BossFilterState) => BossFilterState)) => {
    const next = typeof patch === "function" ? patch(activeFilters) : { ...activeFilters, ...patch }
    if (onFiltersChange) {
      onFiltersChange(next)
    } else {
      setInternalFilters(next)
    }
    return next
  }

  const { privacyMode } = usePrivacy()
  const { statuses, location, industry, experience, degree, minK, maxK, keyword, sourceKeyword, sourceFilter = "", filterHeadhunter } = activeFilters
  const [sourceKeywordCounts, setSourceKeywordCounts] = useState<Array<{ name: string; count: number }>>([])
  const [sourceCounts, setSourceCounts] = useState<Record<string, number>>({})
  const [syncingFavorites, setSyncingFavorites] = useState(false)
  const [syncingAll, setSyncingAll] = useState(false)
  const [starringJobId, setStarringJobId] = useState<number | null>(null)
  const [showAdvancedFilters, setShowAdvancedFilters] = useState(false)
  const [windowDays, setWindowDays] = useState<number>(0)
  const [includeInactive, setIncludeInactive] = useState<boolean>(false)
  const [includeFiltered, setIncludeFiltered] = useState<boolean>(false)

  const [loadingList, setLoadingList] = useState(false)
  const [reloading, setReloading] = useState(false)
  const [rescoring, setRescoring] = useState(false)
  const [exporting, setExporting] = useState(false)
  const [syncingDeliveryStatus, setSyncingDeliveryStatus] = useState(false)
  const [fetchingOriginalJdId, setFetchingOriginalJdId] = useState<number | null>(null)
  const [originalJdError, setOriginalJdError] = useState<{ jobId: number; platform: string; text: string } | null>(null)
  const [autoFetchSkipHint, setAutoFetchSkipHint] = useState<{ jobId: number; platform: string; text: string } | null>(null)
  const [deliveringId, setDeliveringId] = useState<number | null>(null)
  const {
    snapshot: taskCenter,
    offline: batchStatusDelayed,
    refresh: refreshQueue,
    isJobSending: isBgJobSending,
    startBossDeliver,
    startPlatformDeliver,
  } = useSingleDeliver()
  const deliveringJob = (id: number) => deliveringId === id || isBgJobSending(platform, id)
  const [blacklistingCompany, setBlacklistingCompany] = useState<string | null>(null)
  const [updatingObsId, setUpdatingObsId] = useState<number | null>(null)
  const [batchProcessing, setBatchProcessing] = useState(false)
  const [actionNotice, setActionNotice] = useState<{
    success: boolean
    tone?: "success" | "warn" | "error"
    text: string
    privacyText?: string
    undoIds?: number[]
    undoStates?: PriorObservationState[]
    undoLabel?: string
  } | null>(null)
  const [undoingBatch, setUndoingBatch] = useState(false)

  // 推荐清单专属视图筛选
  const [localJobSort, setLocalJobSort] = useState<JobListSort>("score")
  const sortBy = jobSort ?? localJobSort
  const setSortBy = onJobSortChange ?? setLocalJobSort
  const commuteStore = useCommuteOriginStore()
  const [resolvedDistanceOrigin, setResolvedDistanceOrigin] = useState<CommuteOriginSummary | null>(null)
  const [hasDistanceResults, setHasDistanceResults] = useState<boolean | null>(null)
  const [showCommuteDialog, setShowCommuteDialog] = useState(false)
  const [soeRecruitmentType, setSoeRecruitmentType] = useState<"" | "CAMPUS" | "SOCIAL" | "INTERN">("")
  const [soeEntryType, setSoeEntryType] = useState<"" | "JOB" | "NOTICE">("")
  const [soeMajorDraft, setSoeMajorDraft] = useState("")
  const [soeMajorFilter, setSoeMajorFilter] = useState("")
  const [soeUnexpiredOnly, setSoeUnexpiredOnly] = useState(false)
  const [selectedGrades, setSelectedGrades] = useState<string[]>(externalGradesIntent?.grades ?? [])
  const appliedIntentSeqRef = useRef<number>(externalGradesIntent?.seq ?? 0)
  const [observationFilter, setObservationFilter] = useState<"DEFAULT" | "ACTIVE_ONLY" | "UNSEEN_ONLY" | "IGNORED_ONLY" | "ALL">(externalGradesIntent?.observationFilter ?? "DEFAULT")
  const [hideVetoed, setHideVetoed] = useState(false)
  const [activeHrFilterRequested, setActiveHrOnly] = useState(false)
  const activeHrOnly = hasHrActiveStatus && activeHrFilterRequested
  const [freshOnly, setFreshOnly] = useState(false)
  const [changedOnly, setChangedOnly] = useState(false)
  const [aiAnalyzedOnly, setAiAnalyzedOnly] = useState(false)
  const [trackerFilter, setTrackerFilter] = useState<
    "" | "TRACKED" | "INTERVIEW" | "OFFER" | "RESUME_NOT_SENT" | "RESUME_UNCONFIRMED" | "RESUME_IMAGE_SENT" | "RESUME_SENT"
  >("")
  const [gradeCounts, setGradeCounts] = useState<Record<string, number>>({})
  const [unseenCount, setUnseenCount] = useState(0)
  const [ignoredCount, setIgnoredCount] = useState(0)
  const [aiDeepCount, setAiDeepCount] = useState(0)
  const [trackedCount, setTrackedCount] = useState(0)
  const [interviewingCount, setInterviewingCount] = useState(0)
  const [offerCount, setOfferCount] = useState(0)
  const [resumeNotSentCount, setResumeNotSentCount] = useState(0)
  const [resumeUnconfirmedCount, setResumeUnconfirmedCount] = useState(0)
  const [resumeImageSentCount, setResumeImageSentCount] = useState(0)
  const [resumeSentCount, setResumeSentCount] = useState(0)
  const [rescoringInProgress, setRescoringInProgress] = useState(false)
  const [pendingScoreCount, setPendingScoreCount] = useState(0)
  const [appliedChartFilters, setAppliedChartFilters] = useState<BossFilterState>(filters ?? DEFAULT_BOSS_FILTER)
  const [chartRefreshSignal, setChartRefreshSignal] = useState(0)

  // Phase 3：AI 深度分析队列实时状态与报告刷新触发器
  const [aiTasks, setAiTasks] = useState<AnalysisTask[]>([])
  const [aiSummary, setAiSummary] = useState<QueueSummary>({
    queued: 0,
    running: 0,
    done: 0,
    failed: 0,
    cancelled: 0,
    activeTotal: 0,
  })
  const [aiQueueExpanded, setAiQueueExpanded] = useState(false)
  const [aiReportRefreshKey, setAiReportRefreshKey] = useState(0)
  const [queueSubmitting, setQueueSubmitting] = useState(false)

  // 偏好权重与技能栈提示（用于单元格偏好高亮与抽屉 JD 荧光核对）
  const [prefHint, setPrefHint] = useState<UserPreferenceHint>(DEFAULT_PREF_HINT)

  // 多选批量操作（送入 AI 深度分析 / 批量忽略）
  const [selectedIds, setSelectedIds] = useState<number[]>([])

  // 右侧滑出详情抽屉（JD核对 / 10维评分 / 公司观测与异动档案；同时支持从地图直达）
  const [drawerJobId, setDrawerJobId] = useState<number | null>(null)
  const [drawerTab, setDrawerTab] = useState<DrawerTab>("jd")
  const [externalDrawerJob, setExternalDrawerJob] = useState<BossJob | null>(null)

  const detailRequestRef = useRef(0)
  const latestTargetRef = useRef({ platform, selectedTrackId })
  latestTargetRef.current = { platform, selectedTrackId }
  const itemsRef = useRef(items)
  itemsRef.current = items
  const onFocusJobConsumedRef = useRef(onFocusJobConsumed)
  onFocusJobConsumedRef.current = onFocusJobConsumed
  useLayoutEffect(() => {
    detailRequestRef.current += 1
  }, [platform, selectedTrackId])

  const fetchJobDetailById = useCallback(
    async (
      jobId: number,
      options?: { forceFetch?: boolean; platformOverride?: PlatformId; trackIdOverride?: number | null }
    ): Promise<"opened" | "stale" | "failed"> => {
      const request = ++detailRequestRef.current
      setOriginalJdError(null)
      const targetPlatform = options?.platformOverride ?? latestTargetRef.current.platform
      const targetTrackId =
        options && "trackIdOverride" in options ? (options.trackIdOverride ?? null) : (latestTargetRef.current.selectedTrackId ?? null)
      if (!options?.forceFetch) {
        const existing = itemsRef.current.find((j) => j.id === jobId)
        if (existing) {
          setExternalDrawerJob(null)
          setDrawerJobId(existing.id)
          setDrawerTab("jd")
          return "opened"
        }
      }
      try {
        const trackQs = targetTrackId != null && targetTrackId > 0 ? `?trackId=${targetTrackId}` : ""
        const res = await fetch(`${API_BASE}/api/scoring/${targetPlatform}/recommendations/${jobId}${trackQs}`)
        if (!res.ok) throw new Error("详情请求失败")
        const payload = await res.json()
        if (request !== detailRequestRef.current) return "stale"
        if (
          latestTargetRef.current.platform !== targetPlatform ||
          (latestTargetRef.current.selectedTrackId ?? null) !== targetTrackId
        ) {
          return "stale"
        }
        if (payload?.success && payload?.item) {
          const fetchedItem = payload.item as BossJob
          setItems((prev) =>
            prev.map((it) => (it.id === jobId ? { ...fetchedItem, distanceKm: fetchedItem.distanceKm ?? it.distanceKm } : it))
          )
          setExternalDrawerJob((prev) =>
            prev && prev.id === jobId
              ? { ...fetchedItem, distanceKm: fetchedItem.distanceKm ?? prev.distanceKm }
              : fetchedItem
          )
          setDrawerJobId(jobId)
          setDrawerTab("jd")
          return "opened"
        } else {
          throw new Error("未找到岗位")
        }
      } catch {
        if (request === detailRequestRef.current) {
          setActionNotice({ success: false, text: "加载岗位详情失败，请重试" })
          return "failed"
        }
        return "stale"
      }
    },
    []
  )

  const handleOpenJobDetailById = useCallback(
    (jobId: number) => {
      void fetchJobDetailById(jobId)
    },
    [fetchJobDetailById]
  )

  // 支持从跨平台关联链接（?tab=jobs&jobId=...）直达打开对应岗位的详情抽屉：
  // 必须在详情真正打开（或明确失败）后再消费 focusJobId；若首帧因异步 boundTracks 就绪触发 selectedTrackId 切换
  // 而使首帧请求返回 "stale"，依赖 selectedTrackId 的本 effect 会自动以最新轨道重拉一次，避免抽屉被静默吞掉。
  useEffect(() => {
    if (!showJobs || focusJobId == null || !Number.isFinite(focusJobId) || focusJobId <= 0) return
    let cancelled = false
    void fetchJobDetailById(focusJobId).then((status) => {
      if (cancelled) return
      if (status === "opened" || status === "failed") {
        onFocusJobConsumedRef.current?.()
      }
    })
    return () => {
      cancelled = true
    }
  }, [showJobs, focusJobId, platform, selectedTrackId, fetchJobDetailById])

  // 行内「⋯」Portal 菜单 & 可选补充列控制
  const [rowMenu, setRowMenu] = useState<{ job: BossJob; top: number; above: number; right: number } | null>(null)
  const rowMenuRef = useRef<HTMLDivElement | null>(null)
  useLayoutEffect(() => {
    const menu = rowMenuRef.current
    if (!rowMenu || !menu) return
    const reposition = () => {
      const height = menu.offsetHeight
      const top = rowMenu.top + height <= window.innerHeight - 8 ? rowMenu.top : rowMenu.above - height
      menu.style.top = Math.max(8, Math.min(top, window.innerHeight - height - 8)) + "px"
    }
    reposition()
    window.addEventListener("resize", reposition)
    return () => window.removeEventListener("resize", reposition)
  }, [rowMenu])
  const [showColMenu, setShowColMenu] = useState(false)
  const [colMenuPos, setColMenuPos] = useState<{ top: number; right: number } | null>(null)
  const colBtnRef = useRef<HTMLButtonElement | null>(null)
  const colPopoverRef = useRef<HTMLDivElement | null>(null)
  const [showSyncMenu, setShowSyncMenu] = useState(false)
  const [syncMenuPos, setSyncMenuPos] = useState<{ top: number; right: number } | null>(null)
  const syncGroupRef = useRef<HTMLDivElement | null>(null)
  const syncPopoverRef = useRef<HTMLDivElement | null>(null)
  const [showHeaderToolsMenu, setShowHeaderToolsMenu] = useState(false)
  const [headerToolsMenuPos, setHeaderToolsMenuPos] = useState<{ top: number; right: number } | null>(null)
  const headerToolsBtnRef = useRef<HTMLButtonElement | null>(null)
  const headerToolsPopoverRef = useRef<HTMLDivElement | null>(null)
  useLayoutEffect(() => {
    const menu = headerToolsPopoverRef.current
    if (!showHeaderToolsMenu || !headerToolsMenuPos || !menu) return
    const reposition = () => {
      const height = menu.offsetHeight
      const top = Math.max(8, Math.min(headerToolsMenuPos.top, window.innerHeight - height - 8))
      menu.style.top = `${top}px`
    }
    reposition()
    window.addEventListener("resize", reposition)
    return () => window.removeEventListener("resize", reposition)
  }, [showHeaderToolsMenu, headerToolsMenuPos])
  const [showMoreQuickMenu, setShowMoreQuickMenu] = useState(false)
  const [moreQuickMenuPos, setMoreQuickMenuPos] = useState<{ top: number; right: number } | null>(null)
  const moreQuickBtnRef = useRef<HTMLButtonElement | null>(null)
  const moreQuickPopoverRef = useRef<HTMLDivElement | null>(null)
  const [extraCols, setExtraCols] = useState<ExtraColsState>(DEFAULT_EXTRA_COLS)

  // 从 localStorage 读取上次记住的补充列配置
  useEffect(() => {
    if (typeof window === "undefined") return
    try {
      const saved = window.localStorage.getItem(EXTRA_COLS_STORAGE_KEY)
      if (saved) {
        const parsed = JSON.parse(saved)
        if (parsed && typeof parsed === "object") {
          setExtraCols({ ...DEFAULT_EXTRA_COLS, ...parsed })
        }
      }
    } catch {}
  }, [])

  const updateExtraCol = (key: keyof ExtraColsState, checked: boolean) => {
    setExtraCols((prev) => {
      const next = { ...prev, [key]: checked }
      try {
        window.localStorage.setItem(EXTRA_COLS_STORAGE_KEY, JSON.stringify(next))
      } catch {}
      return next
    })
  }

  // 加载当前求职岗位（或全局默认）偏好快照（驱动表格单元格高亮与 JD 关键词核对）
  useEffect(() => {
    if (!showJobs) return
    let cancelled = false
    const url =
      selectedTrackId != null && selectedTrackId > 0
        ? `${API_BASE}/api/tracks/${selectedTrackId}`
        : `${API_BASE}/api/scoring/profile`
    fetch(url)
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (cancelled || !data?.profile) return
        const p = data.profile
        setPrefHint({
          homeCity: typeof p.homeCity === "string" && p.homeCity.trim() ? p.homeCity.trim() : null,
          coreSkills: Array.isArray(p.coreSkills) ? p.coreSkills : [],
          bonusSkills: Array.isArray(p.bonusSkills) ? p.bonusSkills : [],
          preferredDistricts: Array.isArray(p.preferredDistricts) ? p.preferredDistricts : [],
          expectedSalaryMinK: p.expectedSalaryMinK ?? null,
          expectedSalaryMaxK: p.expectedSalaryMaxK ?? null,
          dimensionWeights: p.dimensionStars && typeof p.dimensionStars === "object" ? p.dimensionStars : {},
        })
      })
      .catch(() => {})
    return () => {
      cancelled = true
    }
  }, [showJobs, selectedTrackId])

  // 关闭行内 Portal 菜单、列设置、同步菜单、更多工具与更多状态弹窗
  useEffect(() => {
    if (!rowMenu && !showColMenu && !showSyncMenu && !showHeaderToolsMenu && !showMoreQuickMenu) return
    const handleDown = (e: MouseEvent) => {
      const target = e.target as Node
      if (rowMenu && !rowMenuRef.current?.contains(target)) {
        setRowMenu(null)
      }
      if (showColMenu && !colBtnRef.current?.contains(target) && !colPopoverRef.current?.contains(target)) {
        setShowColMenu(false)
      }
      if (showSyncMenu && !syncGroupRef.current?.contains(target) && !syncPopoverRef.current?.contains(target)) {
        setShowSyncMenu(false)
      }
      if (
        showHeaderToolsMenu &&
        !headerToolsBtnRef.current?.contains(target) &&
        !headerToolsPopoverRef.current?.contains(target)
      ) {
        setShowHeaderToolsMenu(false)
      }
      if (
        showMoreQuickMenu &&
        !moreQuickBtnRef.current?.contains(target) &&
        !moreQuickPopoverRef.current?.contains(target)
      ) {
        setShowMoreQuickMenu(false)
      }
    }
    const handleEsc = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setRowMenu(null)
        setShowColMenu(false)
        setShowSyncMenu(false)
        setShowHeaderToolsMenu(false)
        setShowMoreQuickMenu(false)
      }
    }
    const handleScroll = (event: Event) => {
      if (
        event.target instanceof Node &&
        (rowMenuRef.current?.contains(event.target) ||
          colPopoverRef.current?.contains(event.target) ||
          syncPopoverRef.current?.contains(event.target) ||
          headerToolsPopoverRef.current?.contains(event.target) ||
          moreQuickPopoverRef.current?.contains(event.target))
      ) {
        return
      }
      setRowMenu(null)
      setShowColMenu(false)
      setShowSyncMenu(false)
      setShowHeaderToolsMenu(false)
      setShowMoreQuickMenu(false)
    }
    document.addEventListener("mousedown", handleDown)
    document.addEventListener("keydown", handleEsc)
    window.addEventListener("scroll", handleScroll, true)
    return () => {
      document.removeEventListener("mousedown", handleDown)
      document.removeEventListener("keydown", handleEsc)
      window.removeEventListener("scroll", handleScroll, true)
    }
  }, [rowMenu, showColMenu, showSyncMenu, showHeaderToolsMenu, showMoreQuickMenu])

  useEffect(() => {
    if (!externalGradesIntent || externalGradesIntent.seq === appliedIntentSeqRef.current) return
    appliedIntentSeqRef.current = externalGradesIntent.seq
    setSelectedGrades(externalGradesIntent.grades)
    if (externalGradesIntent.observationFilter) setObservationFilter(externalGradesIntent.observationFilter)
  }, [externalGradesIntent])

  const { snapshot: taskSnapshot, offline: queueOffline } = useQueueCenter()
  const activity = taskSnapshot?.activities.find(a => a.platform === platform)?.snapshot
  const [discovery, setDiscovery] = useState<{ cursor: string; query: string; seq: number }>()
  const [newMatches, setNewMatches] = useState<number | null>(0)
  const [checkSignal, setCheckSignal] = useState(0)
  const appliedExternalRefreshRef = useRef<number>(externalRefreshSignal)
  useEffect(() => {
    if (externalRefreshSignal === appliedExternalRefreshRef.current) return
    appliedExternalRefreshRef.current = externalRefreshSignal
    if (showJobs) setCheckSignal(v => v + 1)
    if (showCharts) {
      setAppliedChartFilters({ ...latestViewRef.current.filters })
      setChartRefreshSignal((n) => n + 1)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [externalRefreshSignal])

  const listReqSeqRef = useRef(0)
  const latestViewRef = useRef({
    platform,
    drawerJobId,
    externalDrawerJobId: externalDrawerJob?.id ?? null,
    selectedTrackId,
    filters: activeFilters,
    page,
    size,
    sortBy,
    observationFilter,
    selectedGrades,
    hideVetoed,
    activeHrOnly,
    freshOnly,
    changedOnly,
    aiAnalyzedOnly,
    trackerFilter,
    soeRecruitmentType,
    soeEntryType,
    soeMajorFilter,
    soeUnexpiredOnly,
  })
  latestViewRef.current = {
    platform,
    drawerJobId,
    externalDrawerJobId: externalDrawerJob?.id ?? null,
    selectedTrackId,
    filters: activeFilters,
    page,
    size,
    sortBy,
    observationFilter,
    selectedGrades,
    hideVetoed,
    activeHrOnly,
    freshOnly,
    changedOnly,
    aiAnalyzedOnly,
    trackerFilter,
    soeRecruitmentType,
    soeEntryType,
    soeMajorFilter,
    soeUnexpiredOnly,
  }

  const statusOptions = ["未投递", "已投递", "已过滤", "投递失败"]

  useEffect(() => {
    setInputPage(page)
  }, [page])
  useEffect(() => {
    setInputSize(size)
  }, [size])

  const statusesKey = statuses.join(",")
  const gradesKey = selectedGrades.join(",")
  useEffect(() => {
    if (showJobs) loadList(1, size, activeFilters)
    if (showCharts) {
      setAppliedChartFilters({ ...latestViewRef.current.filters })
      setChartRefreshSignal((n) => n + 1)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [filterHeadhunter, statusesKey, sourceKeyword, sourceFilter, viewMode,
    gradesKey, observationFilter, hideVetoed, activeHrOnly, freshOnly, changedOnly, aiAnalyzedOnly, trackerFilter, selectedTrackId,
    soeRecruitmentType, soeEntryType, soeMajorFilter, soeUnexpiredOnly])

  // 切换列表排序或更新常驻点时仅重拉岗位列表，不触发行情大盘图表冗余刷新
  const prevListSortSigRef = useRef<string | null>(null)
  useEffect(() => {
    const originRev = sortBy === "distance" && platform !== "wpin" ? commuteStore.revision : 0
    const sig = `${sortBy}|${originRev}`
    if (prevListSortSigRef.current === null) {
      prevListSortSigRef.current = sig
      return
    }
    if (prevListSortSigRef.current === sig) return
    prevListSortSigRef.current = sig
    if (showJobs) loadList(1, latestViewRef.current.size, latestViewRef.current.filters)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sortBy, commuteStore.revision, platform, showJobs])

  const formatDateOnly = (s?: string) => {
    if (!s) return "-"
    return s.slice(0, 10)
  }

  const buildFilterParams = (f: BossFilterState) => {
    const params = new URLSearchParams()
    if (f.statuses.length) params.set("statuses", f.statuses.join(","))
    if (f.location) params.set("location", f.location)
    if (f.industry.trim()) params.set("industry", f.industry.trim())
    if (f.experience) params.set("experience", f.experience)
    if (f.degree) params.set("degree", f.degree)
    if (f.minK) params.set("minK", String(Number(f.minK)))
    if (f.maxK) params.set("maxK", String(Number(f.maxK)))
    if (f.keyword) params.set("keyword", f.keyword)
    if (f.sourceKeyword) params.set("sourceKeyword", f.sourceKeyword)
    if (f.sourceFilter && f.sourceFilter !== "ALL") params.set("sourceFilter", f.sourceFilter)
    if (f.filterHeadhunter) params.set("filterHeadhunter", "true")
    return params
  }

  const runFavoritesSyncRequest = async (reqPlatform: PlatformId) => {
    setSyncingFavorites(true)
    try {
      const res = await fetch(`${API_BASE}/api/platforms/${reqPlatform}/favorites/sync`, {
        method: "POST",
      })
      const data = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && data?.success)
      return {
        ok,
        status: String(data?.status || ""),
        message: String(data?.message || (ok ? "已完成平台收藏同步" : "同步平台收藏失败")),
      }
    } catch {
      return {
        ok: false,
        status: "NETWORK_ERROR",
        message: "同步平台收藏失败，请确认后端服务与登录状态正常",
      }
    } finally {
      setSyncingFavorites(false)
    }
  }

  const handleSyncFavorites = async () => {
    if (syncingAll || syncingFavorites || syncingDeliveryStatus) return
    const reqPlatform = platform
    setActionNotice(null)
    const favRes = await runFavoritesSyncRequest(reqPlatform)
    if (latestViewRef.current.platform !== reqPlatform) {
      if (favRes.ok) onDataMutated?.()
      return
    }
    setActionNotice({ success: favRes.ok, text: favRes.message })
    if (favRes.ok) {
      const curView = latestViewRef.current
      if (showJobs) await loadList(1, curView.size, curView.filters)
      if (showCharts) triggerChartsRefresh(curView.filters)
      onDataMutated?.()
    }
  }

  const loadList = async (
    toPage = latestViewRef.current.page,
    toSize = latestViewRef.current.size,
    f: BossFilterState = latestViewRef.current.filters
  ) => {
    const reqId = ++listReqSeqRef.current
    setNewMatches(0)
    setDiscovery(undefined)
    const view = latestViewRef.current
    const params = buildFilterParams(f)
    params.set("page", String(toPage))
    params.set("size", String(toSize))
    params.set("sortBy", view.sortBy === "distance" && platform === "wpin" ? "score" : view.sortBy)
    params.set("observationFilter", view.observationFilter)
    if (view.selectedGrades.length) params.set("grades", view.selectedGrades.join(","))
    if (view.hideVetoed) params.set("hideVetoed", "true")
    if (view.activeHrOnly) params.set("activeHrOnly", "true")
    if (view.freshOnly) params.set("freshOnly", "true")
    if (view.changedOnly) params.set("changedOnly", "true")
    if (view.aiAnalyzedOnly) params.set("aiAnalyzedOnly", "true")
    if (view.trackerFilter) params.set("trackerFilter", view.trackerFilter)
    if (view.selectedTrackId != null) params.set("trackId", String(view.selectedTrackId))
    if (platform === "soe") {
      if (view.soeRecruitmentType) params.set("recruitmentType", view.soeRecruitmentType)
      if (view.soeEntryType) params.set("entryType", view.soeEntryType)
      if (view.soeMajorFilter.trim()) params.set("major", view.soeMajorFilter.trim())
      if (view.soeUnexpiredOnly) params.set("unexpiredOnly", "true")
    }

    try {
      setLoadingList(true)
      params.set("discoveryCursor", "start")
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/recommendations?${params.toString()}`)
      const data: PagedResult = await res.json()
      if (reqId !== listReqSeqRef.current || view.selectedTrackId !== latestViewRef.current.selectedTrackId) return
      if (data.discoveryCursor) {
        params.set("discoveryCursor", data.discoveryCursor)
        setDiscovery({ cursor: data.discoveryCursor, query: params.toString(), seq: reqId })
      }
      const filteredItems = (data.items || []).filter((it) => {
        if (!f.filterHeadhunter) return true
        const hp = (it.hrPosition || "").toLowerCase()
        return !(hp.includes("猎头") || hp.includes("獵頭"))
      })
      const resolvedPage = data.page || toPage
      setItems(filteredItems)
      setHasDistanceResults(data.hasDistanceResults ?? null)
      setResolvedDistanceOrigin(data.distanceOrigin ?? null)
      setTotal(data.total || 0)
      setPage(resolvedPage)
      setInputPage(resolvedPage)
      setSize(data.size || toSize)
      if (data.gradeCounts) setGradeCounts(data.gradeCounts)
      setUnseenCount(data.unseenCount || 0)
      setIgnoredCount(data.ignoredCount || 0)
      setAiDeepCount(data.aiDeepCount || 0)
      setTrackedCount(data.trackedCount || 0)
      setInterviewingCount(data.interviewingCount || 0)
      setOfferCount(data.offerCount || 0)
      setResumeNotSentCount(data.resumeNotSentCount || 0)
      setResumeUnconfirmedCount(data.resumeUnconfirmedCount || 0)
      setResumeImageSentCount(data.resumeImageSentCount || 0)
      setResumeSentCount(data.resumeSentCount || 0)
      setRescoringInProgress(Boolean(data.rescoringInProgress))
      setPendingScoreCount(data.pendingScoreCount || 0)
      if (Array.isArray(data.sourceKeywordCounts)) {
        setSourceKeywordCounts(data.sourceKeywordCounts)
      }
      if (data.sourceCounts && typeof data.sourceCounts === "object") {
        setSourceCounts(data.sourceCounts)
      }
      // 仅保留仍在当前页中的勾选 ID，避免翻页/筛选后残留看不见的选中项
      const pageIdSet = new Set(filteredItems.map((j) => j.id))
      setSelectedIds((prev) => prev.filter((id) => pageIdSet.has(id)))
    } catch (e) {
      if (reqId === listReqSeqRef.current) {
        setHasDistanceResults(null)
        setResolvedDistanceOrigin(null)
        console.error("fetch recommendations failed", e)
      }
    } finally {
      if (reqId === listReqSeqRef.current) {
        setLoadingList(false)
      }
    }
  }

  const latestListLoader = useRef(loadList)
  latestListLoader.current = loadList

  // 与当前页使用完全相同的查询。后台信号只更新提示，用户点击后再换列表。
  const newScan = activity?.recentRuns?.[0]?.finishedAt
  const loadedCursor = useRef("")
  useEffect(() => {
    if (!showJobs || !discovery || queueOffline) return
    const first = loadedCursor.current !== discovery.cursor
    loadedCursor.current = discovery.cursor
    const abort = new AbortController()
    let timer: number | undefined
    let retry = 0
    const check = async () => {
      if (document.hidden || abort.signal.aborted || discovery.seq !== listReqSeqRef.current) return
      try {
        const res = await fetch(API_BASE + "/api/scoring/" + platform + "/recommendations?" + discovery.query,
          { cache: "no-store", signal: abort.signal })
        if (!res.ok) return
        const result: PagedResult = await res.json()
        if (abort.signal.aborted || discovery.seq !== listReqSeqRef.current) return
        if (result.discoveryCursor !== discovery.cursor) { setNewMatches(null); return }
        setNewMatches(result.newMatchingCount ?? 0)
        if ((result.rescoringInProgress || result.pendingScoreCount) && ++retry <= 4) {
          timer = window.setTimeout(check, 2500 * retry)
        } else if (activity?.isRunning) {
          timer = window.setTimeout(check, 15000)
        }
      } catch { /* 断开时保留上次可靠计数，重连后重新核对。 */ }
    }
    if (!first || activity?.isRunning) timer = window.setTimeout(check, first ? 5000 : 350)
    const visible = () => { if (!document.hidden) setCheckSignal(v => v + 1) }
    document.addEventListener("visibilitychange", visible)
    return () => {
      abort.abort()
      window.clearTimeout(timer)
      document.removeEventListener("visibilitychange", visible)
    }
  }, [showJobs, platform, discovery, queueOffline, activity?.isRunning, newScan, checkSignal, taskSnapshot?.instanceId])

  const handleRecalculatePreScreen = async () => {
    try {
      setRescoring(true)
      setActionNotice(null)
      const params = new URLSearchParams({ platform })
      if (selectedTrackId != null) params.set("trackId", String(selectedTrackId))
      const res = await fetch(`${API_BASE}/api/scoring/recalculate?${params}`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      setActionNotice({
        success: Boolean(data.success),
        text: data.message || "本地规则预筛重算完成",
      })
      if (showJobs) await loadList(1, latestViewRef.current.size, latestViewRef.current.filters)
    } catch {
      setActionNotice({ success: false, text: "触发重算失败，请检查后端连接" })
    } finally {
      setRescoring(false)
    }
  }

  const handleToggleStarJob = async (job: BossJob, nextStarred?: boolean) => {
    if (starringJobId === job.id) return
    const targetStarred = typeof nextStarred === "boolean" ? nextStarred : !Boolean(job.starred)
    setStarringJobId(job.id)
    setItems((prev) =>
      prev.map((row) =>
        row.id === job.id
          ? { ...row, starred: targetStarred, starredAt: targetStarred ? new Date().toISOString() : null }
          : row
      )
    )
    setExternalDrawerJob((prev) =>
      prev && prev.id === job.id
        ? { ...prev, starred: targetStarred, starredAt: targetStarred ? new Date().toISOString() : null }
        : prev
    )
    try {
      const res = await fetch(`${API_BASE}/api/scoring/stars/toggle`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          platform,
          sourceRowId: job.id,
          jobKey: job.jobKey,
          starred: targetStarred,
          trackId: selectedTrackId ?? null,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setItems((prev) => prev.map((row) => (row.id === job.id ? { ...row, starred: !targetStarred } : row)))
        setExternalDrawerJob((prev) => (prev && prev.id === job.id ? { ...prev, starred: !targetStarred } : prev))
        setActionNotice({ success: false, text: data.message || "更新星标关注状态失败" })
      } else {
        notifyStarsChanged(typeof data.starredCount === "number" ? data.starredCount : undefined)
        setSourceCounts((prev) => ({
          ...prev,
          PLATFORM_FAVORITE: Math.max(0, (prev.PLATFORM_FAVORITE ?? 0) + (targetStarred ? 1 : -1)),
        }))
        onDataMutated?.()
        setActionNotice({
          success: true,
          text: targetStarred ? `已将「${job.jobName || "该岗位"}」加入「我关注的岗位」` : `已取消关注「${job.jobName || "该岗位"}」`,
        })
        if (targetStarred && platform !== "soe") {
          void triggerAutoFetchFavoriteJdIfEligible({ ...job, starred: true }, { fromStar: true })
        }
      }
    } catch {
      setItems((prev) => prev.map((row) => (row.id === job.id ? { ...row, starred: !targetStarred } : row)))
      setExternalDrawerJob((prev) => (prev && prev.id === job.id ? { ...prev, starred: !targetStarred } : prev))
      setActionNotice({ success: false, text: "更新星标关注状态失败，请检查后端连接" })
    } finally {
      setStarringJobId((cur) => (cur === job.id ? null : cur))
    }
  }

  const handleToggleIgnoreJob = async (job: BossJob) => {
    if (updatingObsId != null) return
    if (job.platformClosed || job.observationStatus === "CLOSED_CONFIRMED") {
      setActionNotice({ success: false, text: "该岗位已被平台确认关闭，无法恢复到推荐清单" })
      return
    }
    const isIgnored = Boolean(job.userIgnored) || job.observationStatus === "IGNORED"
    const nextStatus = isIgnored ? "ACTIVE" : "IGNORED"
    try {
      setUpdatingObsId(job.id)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${job.id}/observation-status`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ status: nextStatus }),
      })
      const data = await res.json().catch(() => ({}))
      if (data.success) {
        setActionNotice({
          success: true,
          text:
            nextStatus === "IGNORED"
              ? `已将「${job.jobName || "该岗位"}」移出默认推荐池`
              : `已将「${job.jobName || "该岗位"}」恢复到推荐池`,
        })
        if (nextStatus === "IGNORED") {
          emitJobFeedbackPrompt({
            platform,
            jobId: job.id,
            trackId: selectedTrackId ?? null,
            actionType: "IGNORE",
            jobName: job.jobName,
            companyName: job.companyName,
          })
        }
        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
        if (externalDrawerJob && externalDrawerJob.id === job.id) {
          handleOpenJobDetailById(job.id)
        }
      } else {
        setActionNotice({ success: false, text: data.message || "状态更新失败" })
      }
    } catch {
      setActionNotice({ success: false, text: "更新岗位状态失败，请检查后端连接" })
    } finally {
      setUpdatingObsId(null)
    }
  }

  const handleMarkJobClosed = async (job: BossJob) => {
    if (updatingObsId != null) return
    if (!job.userArchived && (job.platformClosed || job.observationStatus === "CLOSED_CONFIRMED")) return
    try {
      setUpdatingObsId(job.id)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${job.id}/observation-status`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ status: job.userArchived ? "ACTIVE" : "CLOSED_CONFIRMED" }),
      })
      const data = await res.json().catch(() => ({}))
      if (data.success) {
        setActionNotice({
          success: true,
          text: job.userArchived ? "已取消手动归档，显示状态由平台观测决定。" : "已手动归档，后续监控将跳过详情点击。",
        })
        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
        if (externalDrawerJob && externalDrawerJob.id === job.id) {
          handleOpenJobDetailById(job.id)
        }
        onDataMutated?.()
      } else {
        setActionNotice({ success: false, text: data.message || "归档停招状态失败" })
      }
    } catch {
      setActionNotice({ success: false, text: "更新停招状态失败，请检查后端连接" })
    } finally {
      setUpdatingObsId(null)
    }
  }

  const executeBatchObservationStatus = async (
    targetIds: number[],
    targetStatus: "IGNORED" | "CLOSED_CONFIRMED" | "ACTIVE",
    options?: { allowUndo?: boolean; undoLabel?: string }
  ) => {
    if (batchProcessing || targetIds.length === 0) return
    setBatchProcessing(true)
    setActionNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/observation-status/batch`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          mode: "IDS",
          status: targetStatus,
          ids: targetIds,
        }),
      })
      const data = await res.json().catch(() => null)
      if (!res.ok || !data?.success) {
        setActionNotice({ success: false, text: data?.message || "批量更新岗位状态失败，请稍后重试" })
        return
      }
      const affectedIds: number[] = Array.isArray(data.affectedIds) ? data.affectedIds : []
      const previousStates: PriorObservationState[] = Array.isArray(data.previousStates) ? data.previousStates : []
      const affectedSet = new Set(affectedIds)
      if (affectedIds.length > 0) {
        setSelectedIds((ids) => ids.filter((id) => !affectedSet.has(id)))
        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
        if (externalDrawerJob && affectedSet.has(externalDrawerJob.id)) {
          handleOpenJobDetailById(externalDrawerJob.id)
        }
        onDataMutated?.()
      }
      setActionNotice({
        success: affectedIds.length > 0,
        text: data.message || `已更新 ${affectedIds.length} 个岗位状态`,
        undoIds: options?.allowUndo && affectedIds.length > 0 ? affectedIds : undefined,
        undoStates: options?.allowUndo && previousStates.length > 0 ? previousStates : undefined,
        undoLabel: options?.undoLabel,
      })
    } catch {
      setActionNotice({ success: false, text: "批量更新岗位状态失败，请检查后端连接" })
    } finally {
      setBatchProcessing(false)
    }
  }

  const handleBatchIgnore = async () => {
    if (batchProcessing || selectedIds.length === 0) return
    const targetIds = selectedIds.filter((id) =>
      !items.some((job) => job.id === id && (job.platformClosed || job.observationStatus === "CLOSED_CONFIRMED"))
    )
    if (targetIds.length === 0) {
      setActionNotice({ success: false, text: "所选岗位均已被平台关闭或归档，无需忽略" })
      return
    }
    await executeBatchObservationStatus(targetIds, "IGNORED", { allowUndo: true, undoLabel: "撤销本次忽略" })
  }

  const handleBatchMarkClosed = async () => {
    if (batchProcessing || selectedIds.length === 0) return
    const targetIds = selectedIds.filter((id) =>
      !items.some(
        (job) =>
          job.id === id &&
          ((job.platformClosed && !job.staleArchived) || (job.observationStatus === "CLOSED_CONFIRMED" && !job.staleArchived))
      )
    )
    if (targetIds.length === 0) {
      setActionNotice({ success: false, text: "所选岗位均已处于停招或手动归档状态" })
      return
    }
    await executeBatchObservationStatus(targetIds, "CLOSED_CONFIRMED", { allowUndo: true, undoLabel: "撤销本次归档" })
  }

  const handleBatchRestore = async () => {
    if (batchProcessing || selectedIds.length === 0) return
    const targetIds = selectedIds.filter((id) =>
      items.some(
        (job) =>
          job.id === id &&
          (Boolean(job.userArchived) || Boolean(job.staleArchived) || Boolean(job.userIgnored) || job.observationStatus === "IGNORED")
      )
    )
    if (targetIds.length === 0) {
      setActionNotice({ success: false, text: "所选岗位中没有可恢复的手动归档、收起或忽略岗位" })
      return
    }
    await executeBatchObservationStatus(targetIds, "ACTIVE")
  }

  const handleUndoBatchStatus = async (ids: number[], undoStates?: PriorObservationState[]) => {
    if (undoingBatch || (!ids.length && (!undoStates || !undoStates.length))) return
    setUndoingBatch(true)
    try {
      const payload =
        undoStates && undoStates.length > 0
          ? { mode: "RESTORE_STATES", restoreStates: undoStates }
          : { mode: "IDS", status: "ACTIVE", ids }
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/observation-status/batch`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => null)
      if (!res.ok || !data?.success) {
        setActionNotice({ success: false, text: data?.message || "撤销失败，请到「已忽略/关闭」手动恢复" })
        return
      }
      setActionNotice({
        success: true,
        text: data.message || `已撤销并恢复 ${data.affectedCount ?? ids.length} 个岗位`,
      })
      if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
      if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
      onDataMutated?.()
    } catch {
      setActionNotice({ success: false, text: "撤销请求失败，请检查后端连接" })
    } finally {
      setUndoingBatch(false)
    }
  }

  const visibleJobsRef = useRef(items)
  visibleJobsRef.current = items

  // 后台标签页会断流。重连时只补读离开活跃集合的可见岗位，不重排列表或切换抽屉标签。
  useEffect(() => {
    if (!showJobs || typeof window === "undefined" || typeof EventSource === "undefined") return
    let disposed = false
    const activeById = new Map<number, AnalysisTask>()
    const refreshEnded = (ended: AnalysisTask[]) => {
      const { drawerJobId, externalDrawerJobId, selectedTrackId } = latestViewRef.current
      const drawer = drawerJobId ?? externalDrawerJobId
      const ids = new Set<number>()
      for (const task of ended) {
        if (!task.sourceRowId || getPlatformDescriptor(task.platform).platform !== platform) continue
        if (selectedTrackId && task.trackId && selectedTrackId !== task.trackId) continue
        if (task.sourceRowId === drawer || visibleJobsRef.current.some(row => row.id === task.sourceRowId)) ids.add(task.sourceRowId)
      }
      if (drawer && ids.has(drawer)) setAiReportRefreshKey(k => k + 1)
      const sequence = listReqSeqRef.current
      for (const id of ids) {
        const query = selectedTrackId ? "?trackId=" + selectedTrackId : ""
        void fetch(API_BASE + "/api/scoring/" + platform + "/recommendations/" + id + query, { cache: "no-store" })
          .then(res => res.ok ? res.json() : null)
          .then(data => {
            if (disposed || sequence !== listReqSeqRef.current || latestViewRef.current.selectedTrackId !== selectedTrackId
              || !data?.success || data.item?.id !== id) return
            const patch = (row: BossJob) => row.id !== id || (row.jobKey && data.item.jobKey && row.jobKey !== data.item.jobKey)
              ? row : { ...row, ...data.item, distanceKm: data.item.distanceKm ?? row.distanceKm }
            setItems(prev => prev.map(patch))
            setExternalDrawerJob(prev => prev ? patch(prev) : prev)
          }).catch(() => {})
      }
      if (ids.size) onDataMutated?.()
    }
    const client = createSSEWithBackoff(`${API_BASE}/api/queue-center/stream`, {
      listeners: [
        {
          name: "ai-snapshot",
          handler: (event) => {
            if (disposed) return
            try {
              const payload = JSON.parse(event.data)
              if (Array.isArray(payload.tasks)) {
                const tasks = payload.tasks as AnalysisTask[]
                const previous = [...activeById.values()]
                activeById.clear()
                for (const task of tasks) if (isActiveAnalysisTask(task)) activeById.set(task.id, task)
                refreshEnded(previous.filter(task => !activeById.has(task.id)))
                setAiTasks(mergeAnalysisTasks([], tasks, 30))
              }
              if (payload.summary) setAiSummary(payload.summary)
            } catch {}
          },
        },
        {
          name: "task-update",
          handler: (event) => {
            if (disposed) return
            try {
              const payload = JSON.parse(event.data)
              const updated: AnalysisTask | undefined = payload.task
              if (updated) {
                setAiTasks((prev) => mergeAnalysisTasks(prev, [updated], 30))
                if (isActiveAnalysisTask(updated)) activeById.set(updated.id, updated)
                else {
                  const wasActive = activeById.delete(updated.id)
                  if (wasActive || updated.status === "DONE") refreshEnded([updated])
                  if (updated.status === "DONE" && getPlatformDescriptor(updated.platform).platform === platform) {
                    setCheckSignal(v => v + 1)
                  }
                }
              }
              if (payload.summary) setAiSummary(payload.summary)
            } catch {}
          },
        },
        { name: "ping", handler: () => {} },
      ],
    })
    return () => {
      disposed = true
      client.close()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [showJobs, platform])

  const platformAiTasks = useMemo(
    () => aiTasks.filter((t) => getPlatformDescriptor(t.platform).platform === platform),
    [aiTasks, platform]
  )

  const activeAiTasksByTrack = useMemo(() => {
    const map = new Map<string, AnalysisTask>()
    for (const task of platformAiTasks) {
      if (task.sourceRowId == null || !isActiveAnalysisTask(task)) continue
      const key = jobTrackKey(task.sourceRowId, task.trackId)
      if (!map.has(key)) map.set(key, task)
    }
    return map
  }, [platformAiTasks])

  const getActiveAiTask = (job: BossJob, trackId = selectedTrackId ?? job.bestTrackId ?? null) =>
    activeAiTasksByTrack.get(jobTrackKey(job.id, trackId)) ?? null

  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()

  const requestQueueAiDeep = (jobs: BossJob[], forceRefreshCompany = false, explicitTrackId?: number | null) => {
    if (jobs.length === 0 || queueSubmitting) return
    const isBatch = jobs.length > 1
    const firstJob = jobs[0]
    confirmAiAction({
      title: isBatch ? `确认送入 ${jobs.length} 个岗位进行 AI 深度分析？` : "确认发起 AI 深度分析？",
      description: isBatch
        ? `即将把已勾选的 ${jobs.length} 个岗位加入 AI 深度研判队列，逐岗生成 10 维评估、风险红旗与定制开场白。`
        : `即将对「${firstJob.jobName || "当前岗位"}」发起 AI 深度研判，生成 10 维评估、风险红旗与定制开场白。`,
      note: "将调用已配置的外部大模型（若开启联网背调还会触发对应联网检索；简历等个人敏感信息已先在本地脱敏）。",
      confirmLabel: isBatch ? `确认送入 (${jobs.length})` : "确认分析",
      onConfirm: () => void handleQueueAiDeep(jobs, forceRefreshCompany, explicitTrackId),
    })
  }

  const handleQueueAiDeep = async (jobs: BossJob[], forceRefreshCompany = false, explicitTrackId?: number | null) => {
    if (jobs.length === 0 || queueSubmitting) return
    try {
      setQueueSubmitting(true)
      setActionNotice(null)
      const data = await enqueueAnalysisGroups(platform, jobs, explicitTrackId ?? selectedTrackId, forceRefreshCompany)
      setActionNotice({
        success: Boolean(data.success),
        text: data.message || (data.success ? `已将 ${jobs.length} 个岗位加入 AI 深度分析队列` : "提交 AI 深度分析失败"),
      })
      if (data.summary) setAiSummary(data.summary)
      if (Array.isArray(data.tasks) && data.tasks.length > 0) {
        const queuedTasks: AnalysisTask[] = data.tasks
        setAiTasks((prev) => {
          const liveIds = new Set(prev.map((task) => task.id))
          return mergeAnalysisTasks(prev, queuedTasks.filter((task) => !liveIds.has(task.id)), 30)
        })
        if (jobs.length > 1) {
          setSelectedIds([])
        }
      }
    } catch {
      setActionNotice({ success: false, text: "提交 AI 深度分析队列失败，请检查后端连接" })
    } finally {
      setQueueSubmitting(false)
    }
  }

  const handleRetryAiTask = async (taskId: number) => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/analysis/tasks/${taskId}/retry`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (data.summary) setAiSummary(data.summary)
      setActionNotice({
        success: Boolean(data.success),
        text: data.message || (data.success ? "已重新加入队列" : "重试失败"),
      })
    } catch {
      setActionNotice({ success: false, text: "重试分析任务失败" })
    }
  }

  const handleCancelAiTask = async (taskId: number) => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/analysis/tasks/${taskId}/cancel`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (data.summary) setAiSummary(data.summary)
      setActionNotice({
        success: Boolean(data.success),
        text: data.message || (data.success ? "已取消任务" : "取消失败"),
      })
    } catch {
      setActionNotice({ success: false, text: "取消分析任务失败" })
    }
  }

  const triggerChartsRefresh = (f: BossFilterState = latestViewRef.current.filters) => {
    setAppliedChartFilters({ ...f })
    setChartRefreshSignal((n) => n + 1)
  }

  const applyCurrentFilters = async (f: BossFilterState = latestViewRef.current.filters) => {
    if (showJobs) await loadList(1, latestViewRef.current.size, f)
    if (showCharts) triggerChartsRefresh(f)
  }

  const resetAllFilters = async () => {
    const cleared = updateFilters(DEFAULT_BOSS_FILTER)
    setWindowDays(0)
    setIncludeInactive(false)
    setIncludeFiltered(false)
    setActiveHrOnly(false)
    setFreshOnly(false)
    setChangedOnly(false)
    setAiAnalyzedOnly(false)
    setTrackerFilter("")
    setSelectedGrades([])
    setHideVetoed(false)
    setObservationFilter("DEFAULT")
    setSoeRecruitmentType("")
    setSoeEntryType("")
    setSoeMajorDraft("")
    setSoeMajorFilter("")
    setSoeUnexpiredOnly(false)
    await applyCurrentFilters(cleared)
  }

  const advancedFilterCount =
    statuses.length +
    (location.trim() ? 1 : 0) +
    (industry.trim() ? 1 : 0) +
    (sourceKeyword.trim() ? 1 : 0) +
    (filterHeadhunter ? 1 : 0) +
    (showCharts && includeInactive ? 1 : 0) +
    (showCharts && includeFiltered ? 1 : 0) +
    (experience.trim() ? 1 : 0) +
    (degree.trim() ? 1 : 0) +
    (minK.trim() ? 1 : 0) +
    (maxK.trim() ? 1 : 0)

  const hasAnyFilter = Boolean(industry.trim()) ||
    Boolean(keyword.trim() || location.trim() || sourceKeyword.trim() || (sourceFilter && sourceFilter !== "ALL")) ||
    advancedFilterCount > 0 ||
    (showCharts && windowDays !== 0) ||
    (showJobs && (activeHrOnly || freshOnly || changedOnly || aiAnalyzedOnly || Boolean(trackerFilter) || selectedGrades.length > 0 || hideVetoed || observationFilter !== "DEFAULT" ||
      Boolean(soeRecruitmentType || soeEntryType || soeMajorFilter || soeUnexpiredOnly)))

  const onReload = async () => {
    try {
      setReloading(true)
      if (platform === "boss") {
        const res = await fetch(`${API_BASE}/api/boss/reload`)
        await res.json()
      }
      await applyCurrentFilters(latestViewRef.current.filters)
    } catch (e) {
      console.error("reload failed", e)
    } finally {
      setReloading(false)
    }
  }

  const [greetingModalJob, setGreetingModalJob] = useState<GreetingTargetJob | null>(null)
  const [greetingModalTrackId, setGreetingModalTrackId] = useState<number | null>(null)
  const [greetingModalDraft, setGreetingModalDraft] = useState("")
  const [singleDeliverModalJob, setSingleDeliverModalJob] = useState<SingleDeliverTargetJob | null>(null)
  const [singleDeliverError, setSingleDeliverError] = useState<SingleDeliverFailure | null>(null)
  const [batchDeliverModal, setBatchDeliverModal] = useState<{ mode: "review" | "monitor"; jobs: BossJob[] } | null>(null)
  const dismissedBannerStorageKey = (taskType: "batch-deliver" | "verify-status", p: PlatformId) =>
    `zeqi:dismissed-banner:${taskType}:${p}`
  const readDismissedBannerRunId = (taskType: "batch-deliver" | "verify-status", p: PlatformId): string | null => {
    if (typeof window === "undefined") return null
    try {
      const val = window.localStorage.getItem(dismissedBannerStorageKey(taskType, p))
      return val && val.trim() ? val.trim() : null
    } catch {
      return null
    }
  }
  const writeDismissedBannerRunId = (taskType: "batch-deliver" | "verify-status", p: PlatformId, runId: string | null) => {
    if (typeof window === "undefined") return
    try {
      const key = dismissedBannerStorageKey(taskType, p)
      if (runId && runId.trim()) {
        window.localStorage.setItem(key, runId.trim())
      } else {
        window.localStorage.removeItem(key)
      }
    } catch {}
  }

  const [manualBatchDeliverLimit, setManualBatchDeliverLimit] = useState<number>(DEFAULT_MANUAL_BATCH_LIMIT)
  const batchRunSnapshot = taskCenter?.deliveries.find(entry => entry.platform === platform)?.snapshot ?? null

  useEffect(() => {
    if (!platformDesc.supportsSingleDeliver) return
    const controller = new AbortController()
    fetch(`${API_BASE}/api/${platformDesc.apiPrefix}/config`, { signal: controller.signal, cache: "no-store" })
      .then((res) => (res.ok ? res.json().catch(() => null) : null))
      .then((raw) => {
        if (controller.signal.aborted || !raw) return
        const cfg = raw?.config ?? raw
        setManualBatchDeliverLimit(
          clampInt(
            cfg?.manualBatchDeliverLimit,
            COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.default,
            COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.min,
            UNRESTRICTED_LIMIT_MAX
          )
        )
      })
      .catch(() => {})
    return () => controller.abort()
  }, [platformDesc.apiPrefix, platformDesc.supportsSingleDeliver, externalRefreshSignal])

  // 模式 A（实测原页核验下架）与模式 B（本地快速收起）弹窗及后台串行进度轮询
  const [cleanupModal, setCleanupModal] = useState<{
    tab: "verify" | "fold" | "monitor"
    selectedJobs?: BossJob[]
  } | null>(null)
  const [verifyRunSnapshot, setVerifyRunSnapshot] = useState<VerifyAvailabilitySnapshot | null>(null)
  const [verifyStatusDelayed, setVerifyStatusDelayed] = useState(false)
  const [dismissedVerifyRunId, setDismissedVerifyRunId] = useState<string | null>(() =>
    readDismissedBannerRunId("verify-status", platform)
  )

  // 切换平台时同步读取各自持久化的已关闭横幅记录并清空前平台快照，杜绝跨平台串显或切回后复活
  useEffect(() => {
    setVerifyRunSnapshot(null)
    setDismissedVerifyRunId(readDismissedBannerRunId("verify-status", platform))
  }, [platform])
  const prevVerifyProgressRef = useRef<{ runId: string | null; processed: number; state: string | null }>({
    runId: null,
    processed: 0,
    state: null,
  })

  useEffect(() => {
    if (!showJobs) return
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout> | null = null
    let consecutiveErrors = 0

    const poll = async () => {
      const timeout = createTimeoutSignal(controller.signal, 4000)
      try {
        const snap = await fetchVerifyAvailabilityStatus(platform, timeout.signal)
        if (controller.signal.aborted) return
        consecutiveErrors = 0
        setVerifyStatusDelayed(false)
        if (snap.state !== "IDLE") {
          setVerifyRunSnapshot(snap)
          const prev = prevVerifyProgressRef.current
          const sameRun = prev.runId === snap.runId
          const advanced = sameRun && snap.processed > prev.processed
          const justFinished = sameRun && prev.state === "RUNNING" && snap.state !== "RUNNING"
          prevVerifyProgressRef.current = { runId: snap.runId, processed: snap.processed, state: snap.state }

          if (advanced || justFinished) {
            if (showJobs) void loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
            if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
            onDataMutated?.()
          }
          if (snap.state === "RUNNING") {
            timer = setTimeout(poll, 1200)
          }
        } else {
          setVerifyRunSnapshot(null)
        }
      } catch {
        if (controller.signal.aborted) return
        consecutiveErrors = Math.min(consecutiveErrors + 1, 3)
        setVerifyStatusDelayed(true)
        if (verifyRunSnapshot?.state === "RUNNING") {
          timer = setTimeout(poll, 1200 * 2 ** consecutiveErrors)
        }
      } finally {
        timeout.cleanup()
      }
    }

    void poll()
    return () => {
      controller.abort()
      if (timer) clearTimeout(timer)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [platform, showJobs, verifyRunSnapshot?.runId, verifyRunSnapshot?.state])

  const handleDismissVerifyBanner = (runId: string | null) => {
    setDismissedVerifyRunId(runId)
    writeDismissedBannerRunId("verify-status", platform, runId)
    setVerifyRunSnapshot((cur) => (cur && cur.state !== "RUNNING" && cur.runId === runId ? null : cur))
    void fetch(`${API_BASE}/api/scoring/${platform}/jobs/verify-status/dismiss`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ runId }),
    }).catch(() => {})
  }

  const handleStopVerifyStatus = async (runId: string) => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/verify-status/stop`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ runId }),
      })
      const data = res.ok ? await res.json().catch(() => null) : null
      if (data?.snapshot) {
        const snap = data.snapshot as VerifyAvailabilitySnapshot
        setVerifyRunSnapshot(snap.state === "IDLE" ? null : snap)
      }
    } catch {
      setActionNotice({ success: false, text: "发送停止核验指令失败，请检查后端连接" })
    }
  }

  const handleStopBackgroundBatch = async (runId: string) => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/batch-deliver/stop`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ runId }),
      })
      const data = res.ok ? await res.json().catch(() => null) : null
      if (!data?.snapshot) throw new Error("未收到停止结果")
      const snapshot = data.snapshot as BatchDeliverSnapshot
      void refreshQueue()
      if (snapshot.runId !== runId && snapshot.state !== "IDLE") {
        setActionNotice({ success: false, text: data.message || "当前批次已变更，请查看最新进度" })
      }
    } catch {
      setActionNotice({ success: false, text: "发送停止指令失败，请检查后端连接" })
    }
  }

  const executeDeliverSingle = async (
    job: GreetingTargetJob,
    options?: Partial<GreetingDeliveryOptions>
  ) => {
    if (deliveringId != null) return "已有发送请求正在处理"
    if (!options?.expectedResume) return "简历预览尚未就绪，请稍候重试"
    const started = await startBossDeliver(job, {
      customGreeting: options.customGreeting ?? "",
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
    return started.error || "已有发送请求正在处理"
  }

  const executePlatformSingleDeliver = async (target: SingleDeliverTargetJob) => {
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

  const singleDeliverRefreshRef = useRef({
    loadList,
    triggerChartsRefresh,
    handleOpenJobDetailById,
    externalDrawerJob,
    onDataMutated,
    showJobs,
    showCharts,
  })
  singleDeliverRefreshRef.current = {
    loadList,
    triggerChartsRefresh,
    handleOpenJobDetailById,
    externalDrawerJob,
    onDataMutated,
    showJobs,
    showCharts,
  }

  useEffect(() => {
    const onDeliverFinished = (event: Event) => {
      const detail = (event as CustomEvent<SingleDeliverFinishedDetail>).detail
      if (!detail || detail.platform !== platform) return
      if (detail.success) setSelectedIds(ids => ids.filter(id => id !== detail.jobId))
      const cur = singleDeliverRefreshRef.current
      if (cur.showJobs) {
        void cur.loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
      }
      if (cur.showCharts) {
        cur.triggerChartsRefresh(latestViewRef.current.filters)
      }
      if (cur.externalDrawerJob && cur.externalDrawerJob.id === detail.jobId) {
        void cur.handleOpenJobDetailById(detail.jobId)
      }
      cur.onDataMutated?.()
    }
    window.addEventListener(SINGLE_DELIVER_FINISHED_EVENT, onDeliverFinished)
    return () => window.removeEventListener(SINGLE_DELIVER_FINISHED_EVENT, onDeliverFinished)
  }, [platform])

  // 预填已编辑的开场白，发送前统一确认正文和本次投递选项；
  // 其他已开通单岗直投的平台（如智联）弹出轻量二次确认框，杜绝误触盲投；未开通时跳转原页并标记已投递入轨漏斗。
  const handleDeliverSingle = async (job: BossJob, customGreeting?: string, explicitTrackId?: number | null) => {
    if (deliveringId != null || isBgJobSending(platform, job.id)) return
    if (platform === "boss" && platformDesc.supportsSingleDeliver) {
      setGreetingModalTrackId(explicitTrackId ?? selectedTrackId ?? job.bestTrackId ?? null)
      setGreetingModalDraft(customGreeting?.trim() || "")
      setGreetingModalJob(job)
      return
    }
    if (platformDesc.supportsSingleDeliver) {
      setSingleDeliverError(null)
      setSingleDeliverModalJob({
        id: job.id,
        trackId: explicitTrackId ?? selectedTrackId ?? job.bestTrackId ?? null,
        jobName: job.jobName,
        companyName: job.companyName,
        salary: job.salary,
        location: job.location,
        jobUrl: job.jobUrl,
        deliveryStatus: job.deliveryStatus,
      })
      return
    }
    if (job.jobUrl) {
      void openInControlledBrowser(job.jobUrl, platform)
    } else {
      setActionNotice({ success: false, text: `该${platformDesc.shortLabel}岗位暂无原页链接，请核对详情` })
    }
  }

  // 用户在受控浏览器原页手动投递后，可在抽屉、确认弹窗或行菜单一键补标已投递并纳入投后追踪
  const handleMarkDeliveredManual = async (job: { id: number }) => {
    if (deliveringId != null) return
    try {
      setDeliveringId(job.id)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${job.id}/mark-delivered`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && data.success)
      setActionNotice({
        success: ok,
        text: data.message || (ok ? `已标记为「${platformDesc.deliverDoneLabel}」并加入投后追踪` : "标记已投递失败"),
      })
      if (ok) {
        if (singleDeliverModalJob?.id === job.id) {
          setSingleDeliverModalJob(null)
          setSingleDeliverError(null)
        }
        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
        if (externalDrawerJob && externalDrawerJob.id === job.id) {
          void handleOpenJobDetailById(job.id)
        }
        onDataMutated?.()
      }
    } catch {
      setActionNotice({ success: false, text: "标记已投递失败，请检查后端连接" })
    } finally {
      setDeliveringId(null)
    }
  }

  // 撤销手动标记的「已打招呼 / 已投递」，恢复为未投递并移出投后追踪
  const handleUnmarkDeliveredManual = async (job: { id: number }) => {
    if (deliveringId != null) return
    const doneLabel = platform === "soe"
      ? "已网申"
      : isChatFirstPlatform(platform)
      ? "已打招呼"
      : platformDesc.deliverDoneLabel
    try {
      setDeliveringId(job.id)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${job.id}/unmark-delivered`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && data.success)
      setActionNotice({
        success: ok,
        text: data.message || (ok ? `已撤销「${doneLabel}」标记并恢复为未投递` : `撤销${doneLabel}失败`),
      })
      if (ok) {
        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
        if (externalDrawerJob && externalDrawerJob.id === job.id) {
          void handleOpenJobDetailById(job.id)
        }
        onDataMutated?.()
      }
    } catch {
      setActionNotice({ success: false, text: `撤销${doneLabel}失败，请检查后端连接` })
    } finally {
      setDeliveringId(null)
    }
  }

  // 按需只读拉取原岗完整 JD 并重算规则评分（auto=true 时由后端统一执行风控冷却/在线态/配额保护）
  const formatAutoFetchSkipHint = (reason: string, fallbackMessage?: string) => {
    switch (reason) {
      case "NOT_ONLINE":
        return "当前平台尚未在线，暂未自动补拉；确认登录后重开详情或点下方按钮即可拉取"
      case "BROWSER_BUSY":
      case "SYNC_RUNNING":
        return "后台正在执行巡检或同步，本次自动补拉已避让；稍后重开详情或点下方按钮可立即拉取"
      case "QUOTA_EXHAUSTED":
        return "今日详情与收藏保底配额已用完，可点下方按钮按需拉取或明日再试"
      case "RISK_COOLDOWN":
        return "平台正处于风控保护冷却期，已自动跳过补拉"
      default:
        return fallbackMessage || "暂未自动补拉，可点击下方按钮手动拉取原岗 JD"
    }
  }

  const RISK_COOLDOWN_AUTO_PAUSE_MS = 15 * 60 * 1000

  const getLocalCalendarDay = (nowMs = Date.now()) => {
    const d = new Date(nowMs)
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`
  }

  const isAutoFavoriteJdPaused = (reqPlatform: string, nowMs = Date.now()) => {
    const state = autoFetchFavoriteJdPausedRef.current[reqPlatform]
    if (!state) return false
    if (state.reason === "QUOTA_EXHAUSTED") {
      if (getLocalCalendarDay(nowMs) !== state.day) {
        delete autoFetchFavoriteJdPausedRef.current[reqPlatform]
        return false
      }
      return true
    }
    if (nowMs >= state.untilMs) {
      delete autoFetchFavoriteJdPausedRef.current[reqPlatform]
      return false
    }
    return true
  }

  const pauseAutoFavoriteJd = (reqPlatform: string, reason: "RISK_COOLDOWN" | "QUOTA_EXHAUSTED") => {
    const nowMs = Date.now()
    autoFetchFavoriteJdPausedRef.current[reqPlatform] = {
      reason,
      day: getLocalCalendarDay(nowMs),
      untilMs: reason === "RISK_COOLDOWN" ? nowMs + RISK_COOLDOWN_AUTO_PAUSE_MS : Number.MAX_SAFE_INTEGER,
    }
  }

  const isEligibleForAutoFavoriteJd = (job: BossJob | null | undefined, reqPlatform: PlatformId) => {
    if (!job || reqPlatform === "soe") return false
    if (isAutoFavoriteJdPaused(reqPlatform)) return false
    const hasJd = Boolean(job.jobDescription && job.jobDescription.trim().length > 0)
    if (hasJd) return false
    const isFavOrStarred = Boolean(job.starred || (job.platformFavorite ?? (job.sourceType === "PLATFORM_FAVORITE")))
    if (!isFavOrStarred) return false
    const isClosed =
      Boolean(job.platformClosed) ||
      job.observationStatus === "CLOSED_CONFIRMED" ||
      Boolean(job.userArchived) ||
      Boolean(job.linkInvalid)
    return !isClosed
  }

  const triggerAutoFetchFavoriteJdIfEligible = (
    job: BossJob | null | undefined,
    opts?: { fromStar?: boolean }
  ) => {
    const reqPlatform = latestViewRef.current.platform
    if (!isEligibleForAutoFavoriteJd(job, reqPlatform) || !job) return
    const key = `${reqPlatform}:${job.id}`
    if (autoFetchedFavoriteJdRef.current.has(key)) return
    if (inFlightJdFetchRef.current) {
      // 当前已有另一岗在拉取：仅暂存用户最后停留/刚星标的岗位，待结束后再评估一次，杜绝快切漏抓与自循环
      pendingAutoFetchJobRef.current = { platform: reqPlatform, job, fromStar: Boolean(opts?.fromStar) }
      return
    }
    autoFetchedFavoriteJdRef.current.add(key)
    void handleFetchOriginalJd(job, { auto: true })
  }

  const handleFetchOriginalJd = async (job: BossJob, options?: { auto?: boolean }) => {
    if (platform === "soe") return
    const isAuto = Boolean(options?.auto)
    const reqPlatform = platform
    const reqJobId = job.id
    const reqKey = `${reqPlatform}:${reqJobId}`
    if (inFlightJdFetchRef.current) {
      if (isAuto) {
        pendingAutoFetchJobRef.current = { platform: reqPlatform, job, fromStar: false }
      }
      return
    }
    const reqTrackId = latestViewRef.current.selectedTrackId ?? null
    const isSameDrawerOpen = () => {
      const cur = latestViewRef.current
      return cur.platform === reqPlatform && (cur.drawerJobId === reqJobId || cur.externalDrawerJobId === reqJobId)
    }
    inFlightJdFetchRef.current = true
    try {
      setFetchingOriginalJdId(reqJobId)
      setOriginalJdError(null)
      setAutoFetchSkipHint((cur) => (cur && cur.jobId === reqJobId && cur.platform === reqPlatform ? null : cur))
      if (!isAuto) setActionNotice(null)
      const qs = new URLSearchParams()
      if (reqTrackId != null && reqTrackId > 0) qs.set("trackId", String(reqTrackId))
      if (isAuto) qs.set("auto", "true")
      const querySuffix = qs.toString() ? `?${qs.toString()}` : ""
      const res = await fetch(`${API_BASE}/api/scoring/${reqPlatform}/jobs/${reqJobId}/fetch-jd${querySuffix}`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.autoSkipped) {
        const reason = String(data.skipReason || "")
        if (reason === "RISK_COOLDOWN" || reason === "QUOTA_EXHAUSTED") {
          pauseAutoFavoriteJd(reqPlatform, reason)
          // 移除单岗已试标记：暂停期间由 isAutoFavoriteJdPaused 拦截，冷却到期或跨天恢复后重开该岗可重新尝试
          autoFetchedFavoriteJdRef.current.delete(reqKey)
        } else if (reason === "NOT_ONLINE" || reason === "BROWSER_BUSY" || reason === "SYNC_RUNNING") {
          // 暂态避让绝不永久锁死，也不自循环重试；移除已试标记，供用户稍后重开或切换回来时再自动尝试
          autoFetchedFavoriteJdRef.current.delete(reqKey)
        }
        if (isSameDrawerOpen()) {
          setAutoFetchSkipHint({
            jobId: reqJobId,
            platform: reqPlatform,
            text: formatAutoFetchSkipHint(reason, typeof data.message === "string" ? data.message : undefined),
          })
        }
        return
      }
      if (!res.ok || !data.success) {
        const errText = String(data.message || "拉取原岗 JD 失败，请确认平台登录状态后重试")
        if (/安全验证|滑块|风控/.test(errText)) {
          pauseAutoFavoriteJd(reqPlatform, "RISK_COOLDOWN")
          if (isAuto) {
            autoFetchedFavoriteJdRef.current.delete(reqKey)
          }
        } else if (isAuto && /未登录|登录.*失效|重新登录/.test(errText)) {
          autoFetchedFavoriteJdRef.current.delete(reqKey)
        }
        if (!isAuto && isSameDrawerOpen()) {
          setOriginalJdError({
            jobId: reqJobId,
            platform: reqPlatform,
            text: errText,
          })
        } else if (isAuto && isSameDrawerOpen() && /未登录|登录.*失效|重新登录/.test(errText)) {
          setAutoFetchSkipHint({
            jobId: reqJobId,
            platform: reqPlatform,
            text: formatAutoFetchSkipHint("NOT_ONLINE"),
          })
        }
        return
      }
      if (isAuto) {
        delete autoFetchFavoriteJdPausedRef.current[reqPlatform]
      }
      const curView = latestViewRef.current
      const samePlatform = curView.platform === reqPlatform
      const sameTrack = (curView.selectedTrackId ?? null) === reqTrackId
      const updatedItem = data.item as BossJob | undefined
      if (updatedItem && samePlatform && sameTrack) {
        setItems((prev) =>
          prev.map((it) => (it.id === reqJobId ? { ...updatedItem, distanceKm: updatedItem.distanceKm ?? it.distanceKm } : it))
        )
        setExternalDrawerJob((prev) =>
          prev && prev.id === reqJobId
            ? { ...updatedItem, distanceKm: updatedItem.distanceKm ?? prev.distanceKm }
            : prev
        )
      }
      if (samePlatform) {
        const isLinkInvalid = Boolean(data.linkInvalid)
        if (isLinkInvalid && isSameDrawerOpen()) {
          setOriginalJdError({
            jobId: reqJobId,
            platform: reqPlatform,
            text: data.message || "原平台链接返回 404（页面不存在），未能确认停招，请前往原平台核对",
          })
        }
        if (!isAuto || isSameDrawerOpen()) {
          setActionNotice({
            success: !isLinkInvalid,
            text:
              data.message ||
              (isLinkInvalid
                ? "原平台链接返回 404（页面不存在），已切换为平台核对入口"
                : data.closed
                ? "原平台显示该岗位已停招，已同步标为已下线"
                : "已补拉原岗完整 JD 并更新评分"),
          })
        }
        if (showJobs) {
          await loadList(curView.page, curView.size, curView.filters)
        }
        if (!sameTrack && isSameDrawerOpen()) {
          const latestCur = latestViewRef.current
          void fetchJobDetailById(reqJobId, {
            forceFetch: true,
            platformOverride: latestCur.platform,
            trackIdOverride: latestCur.selectedTrackId ?? null,
          })
        }
        if (showCharts) triggerChartsRefresh(curView.filters)
      }
      onDataMutated?.()
    } catch {
      if (!isAuto && isSameDrawerOpen()) {
        setOriginalJdError({
          jobId: reqJobId,
          platform: reqPlatform,
          text: "拉取原岗 JD 失败，请检查后端连接",
        })
      }
    } finally {
      inFlightJdFetchRef.current = false
      setFetchingOriginalJdId((cur) => (cur === reqJobId ? null : cur))
      const pending = pendingAutoFetchJobRef.current
      pendingAutoFetchJobRef.current = null
      if (pending && pending.platform === latestViewRef.current.platform && pending.job.id !== reqJobId) {
        const cur = latestViewRef.current
        const stillOpenTarget = cur.drawerJobId === pending.job.id || cur.externalDrawerJobId === pending.job.id
        if (stillOpenTarget || pending.fromStar) {
          void triggerAutoFetchFavoriteJdIfEligible(pending.job, { fromStar: pending.fromStar })
        }
      }
    }
  }

  const runDeliveryStatusSyncRequest = async (reqPlatform: PlatformId) => {
    const reqDesc = getPlatformDescriptor(reqPlatform)
    setSyncingDeliveryStatus(true)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/sync`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ platforms: [reqPlatform] }),
      })
      const data = await res.json().catch(() => ({}))
      const states: Array<{ platform?: string; lastStatus?: string; lastMessage?: string }> =
        Array.isArray(data?.result?.platformStates) ? data.result.platformStates : []
      const targetState = states.find(
        (s) => (s?.platform || "").toLowerCase() === reqPlatform.toLowerCase()
      )
      const syncedCount = Number(data?.result?.syncedPlatformsCount ?? 0)
      const lastStatus = String(targetState?.lastStatus || "")
      const skippedCooldown =
        res.ok &&
        Boolean(data?.success) &&
        syncedCount === 0 &&
        (lastStatus === "SKIPPED_COOLDOWN" ||
          String(data?.message || data?.result?.summaryMessage || "").includes("冷却"))
      const targetSynced = targetState
        ? lastStatus === "SUCCESS" && syncedCount > 0
        : syncedCount > 0
      const ok = Boolean(res.ok && data?.success && targetSynced)
      const message = ok
        ? String(data?.message || data?.result?.summaryMessage || `已完成 ${reqDesc.shortLabel} 投递与沟通状态同步`)
        : String(data?.message || data?.result?.summaryMessage || targetState?.lastMessage || "未完成平台已投状态同步")
      const shouldAbortChained =
        res.status === 409 ||
        lastStatus === "NOT_LOGGED_IN" ||
        lastStatus === "RISK_PAUSED" ||
        message.includes("未登录") ||
        message.includes("正在执行采集")
      return { ok, status: lastStatus, skippedCooldown, shouldAbortChained, message }
    } catch {
      return {
        ok: false,
        status: "NETWORK_ERROR",
        skippedCooldown: false,
        shouldAbortChained: true,
        message: "同步平台已投状态失败，请检查后端连接",
      }
    } finally {
      setSyncingDeliveryStatus(false)
    }
  }

  const refreshAfterSync = async () => {
    const curView = latestViewRef.current
    if (showJobs) await loadList(curView.page, curView.size, curView.filters)
    if (showCharts) triggerChartsRefresh(curView.filters)
    if (curView.drawerJobId != null) {
      void handleOpenJobDetailById(curView.drawerJobId)
    }
    onDataMutated?.()
  }

  // 在岗位筛选页直接触发当前平台只读进展同步，快速回写手动在原页投递的岗位状态
  const handleSyncPlatformDeliveryStatus = async () => {
    if (syncingAll || syncingDeliveryStatus || syncingFavorites || platform === "soe") return
    const reqPlatform = platform
    setActionNotice(null)
    const commRes = await runDeliveryStatusSyncRequest(reqPlatform)
    if (latestViewRef.current.platform !== reqPlatform) {
      if (commRes.ok) onDataMutated?.()
      return
    }
    setActionNotice({
      success: commRes.ok,
      text: commRes.message,
    })
    if (commRes.ok) {
      await refreshAfterSync()
    }
  }

  // 一键串行同步：先同步已投/沟通进展，再同步平台收藏（严格串行避免抢占浏览器会话）
  const handleSyncAll = async () => {
    if (syncingAll || syncingDeliveryStatus || syncingFavorites || platform === "soe") return
    const reqPlatform = platform
    const reqDesc = getPlatformDescriptor(reqPlatform)
    setSyncingAll(true)
    setActionNotice(null)
    try {
      const commRes = await runDeliveryStatusSyncRequest(reqPlatform)
      if (latestViewRef.current.platform !== reqPlatform) {
        if (commRes.ok) onDataMutated?.()
        return
      }
      if (commRes.shouldAbortChained || !reqDesc.requiresLogin) {
        setActionNotice({ success: commRes.ok, text: commRes.message })
        if (commRes.ok) await refreshAfterSync()
        return
      }

      const favRes = await runFavoritesSyncRequest(reqPlatform)
      if (latestViewRef.current.platform !== reqPlatform) {
        if (commRes.ok || favRes.ok) onDataMutated?.()
        return
      }

      const commPart = commRes.skippedCooldown
        ? "已投/沟通刚同步过（冷却跳过）"
        : `已投/沟通：${commRes.message}`
      const favPart = `平台收藏：${favRes.message}`
      const overallOk = favRes.ok && (commRes.ok || commRes.skippedCooldown)
      setActionNotice({
        success: overallOk,
        text: `${commPart}；${favPart}`,
      })
      if (commRes.ok || favRes.ok) {
        await refreshAfterSync()
      }
    } finally {
      setSyncingAll(false)
    }
  }

  const handleQuickBlacklistCompany = async (companyName?: string) => {
    const name = (companyName || "").trim()
    if (!name || blacklistingCompany) return
    try {
      setBlacklistingCompany(name)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ type: "company", value: name }),
      })
      if (res.ok) {
        setActionNotice({
          success: true,
          text: `已将「${name}」加入公司黑名单并同步刷新红线状态`,
          privacyText: "已加入公司黑名单并刷新红线状态",
        })
        emitJobFeedbackPrompt({
          platform,
          jobId: externalDrawerJob && externalDrawerJob.companyName === name ? externalDrawerJob.id : null,
          trackId: selectedTrackId ?? null,
          actionType: "BLACKLIST_COMPANY",
          companyName: name,
        })
        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
        if (externalDrawerJob && externalDrawerJob.companyName === name) {
          handleOpenJobDetailById(externalDrawerJob.id)
        }
        onDataMutated?.()
      } else {
        setActionNotice({ success: false, text: `加入黑名单失败（HTTP ${res.status}）` })
      }
    } catch {
      setActionNotice({ success: false, text: "加入黑名单失败，请检查后端连接" })
    } finally {
      setBlacklistingCompany(null)
    }
  }

  const exportCSV = async () => {
    try {
      setExporting(true)
      const view = latestViewRef.current
      const baseParams = buildFilterParams(view.filters)
      baseParams.set("sortBy", view.sortBy === "distance" ? "score" : view.sortBy)
      baseParams.set("observationFilter", view.observationFilter)
      if (view.selectedGrades.length) baseParams.set("grades", view.selectedGrades.join(","))
      if (view.hideVetoed) baseParams.set("hideVetoed", "true")
      if (view.activeHrOnly) baseParams.set("activeHrOnly", "true")
      if (view.freshOnly) baseParams.set("freshOnly", "true")
      if (view.changedOnly) baseParams.set("changedOnly", "true")
      if (view.aiAnalyzedOnly) baseParams.set("aiAnalyzedOnly", "true")
      if (view.trackerFilter) baseParams.set("trackerFilter", view.trackerFilter)
      baseParams.set("exportAll", "true")
      if (selectedTrackId != null) baseParams.set("trackId", String(selectedTrackId))
      if (platform === "soe") {
        if (view.soeRecruitmentType) baseParams.set("recruitmentType", view.soeRecruitmentType)
        if (view.soeEntryType) baseParams.set("entryType", view.soeEntryType)
        if (view.soeMajorFilter.trim()) baseParams.set("major", view.soeMajorFilter.trim())
        if (view.soeUnexpiredOnly) baseParams.set("unexpiredOnly", "true")
      }

      const res = await fetch(API_BASE + `/api/scoring/${platform}/recommendations?` + baseParams.toString())
      if (!res.ok) throw new Error("Export failed with HTTP " + res.status)
      const data: PagedResult = await res.json()
      if (!Array.isArray(data.items) || data.items.length !== data.total) {
        throw new Error("Incomplete recommendation export")
      }
      const all = data.items
      const header = [
        "推荐等级",
        "规则分",
        "新鲜度阶段",
        "新鲜度分",
        "观测状态",
        "公司名称",
        "岗位名称",
        "薪资",
        "区域",
        "工作地点",
        "经验",
        "学历",
        "HR活跃",
        "投递状态",
        "跟进阶段",
        "面试轮次/节点",
        "链接",
        "创建时间",
      ]
      const rows = all.map((it) => {
        const freshDim = it.preScreen?.dimensions?.job_freshness
        const stageLabel = it.tracker ? it.tracker.stageLabel || trackerStageMeta(it.tracker.stage).label : ""
        const roundNote = [it.tracker?.interviewRound, it.tracker?.nextActionAt].filter(Boolean).join(" · ")
        return [
          it.preScreen?.grade || "",
          it.preScreen?.totalScore != null ? it.preScreen.totalScore.toFixed(1) : "",
          it.vacancyStageLabel || "",
          freshDim?.status === "SCORED" && freshDim.score != null ? freshDim.score.toFixed(0) : "",
          it.observationStatus || "",
          it.companyName || "",
          it.jobName || "",
          it.salary || "",
          it.district || "",
          it.location || "",
          it.experience || "",
          it.degree || "",
          it.hrActiveStatus || "",
          it.deliveryStatus || "",
          stageLabel,
          roundNote,
          it.jobUrl || "",
          it.createdAt || "",
        ]
      })
      const csv =
        "\uFEFF" +
        [header, ...rows]
          .map((r) =>
            r
              .map((v) => {
                const s = String(v)
                return s.includes(",") || s.includes('"') || s.includes("\n") ? `"${s.replace(/"/g, '""')}"` : s
              })
              .join(",")
          )
          .join("\n")
      const exportRes = await exportTextFile(
        `${platform}_recommendations_${new Date().toISOString().slice(0, 10)}.csv`,
        csv,
        { mimeType: "text/csv;charset=utf-8;", fallbackExt: "csv" }
      )
      if (!exportRes.ok) {
        setActionNotice({ success: false, text: exportRes.error })
      } else if (!exportRes.cancelled) {
        setActionNotice({
          success: true,
          text:
            exportRes.method === "desktop-dialog" && exportRes.path
              ? `已导出 CSV：${exportRes.path}`
              : `已导出「${exportRes.fileName}」，请前往系统「下载」目录查看。`,
        })
      }
    } catch (e) {
      console.error("export CSV failed", e)
      setActionNotice({ success: false, text: "导出 CSV 失败，请稍后重试" })
    } finally {
      setExporting(false)
    }
  }

  const badgeClass = (kind: "delivery" | "hr", value?: string) => {
    const base = "inline-flex items-center px-2 py-0.5 rounded-full text-[11px] font-medium whitespace-nowrap"
    const v = (value || "").trim()
    if (kind === "delivery") {
      if (v.includes("已投递")) return `${base} bg-emerald-100 text-emerald-700 dark:bg-emerald-900/35 dark:text-emerald-300`
      if (v.includes("已过滤")) return `${base} bg-pink-100 text-pink-700 dark:bg-pink-900/35 dark:text-pink-300`
      if (v.includes("失败")) return `${base} bg-red-100 text-red-700 dark:bg-red-900/35 dark:text-red-300`
      return `${base} bg-slate-100 text-slate-700 dark:bg-slate-800/70 dark:text-slate-300`
    }
    if (/刚|在线|今日/.test(v)) return `${base} bg-emerald-100 text-emerald-700 dark:bg-emerald-900/35 dark:text-emerald-300`
    if (/小时|本周|3日|近/.test(v)) return `${base} bg-sky-100 text-sky-700 dark:bg-sky-900/35 dark:text-sky-300`
    return `${base} bg-slate-100 text-slate-600 dark:bg-slate-800/70 dark:text-slate-400`
  }

  // 右侧抽屉当前定位（同时支持岗位列表行点击与数据图表地图面板直达）
  const drawerIndex = useMemo(
    () => (drawerJobId == null ? -1 : items.findIndex((j) => j.id === drawerJobId)),
    [drawerJobId, items]
  )
  const drawerJob = drawerIndex >= 0 ? items[drawerIndex] : externalDrawerJob
  const autoFetchedFavoriteJdRef = useRef<Set<string>>(new Set())
  const autoFetchFavoriteJdPausedRef = useRef<
    Record<string, { reason: "RISK_COOLDOWN" | "QUOTA_EXHAUSTED"; day: string; untilMs: number } | undefined>
  >({})
  const inFlightJdFetchRef = useRef(false)
  const pendingAutoFetchJobRef = useRef<{ platform: PlatformId; job: BossJob; fromStar: boolean } | null>(null)

  // 点开缺 JD 的在招平台收藏/站内星标岗时自动静默后台补拉一次（不依赖 fetchingOriginalJdId 避免自循环，快切由 pendingAutoFetchJobRef 接力）
  useEffect(() => {
    if (!drawerJob || platform === "soe") return
    void triggerAutoFetchFavoriteJdIfEligible(drawerJob)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [drawerJob?.id, drawerJob?.jobDescription, drawerJob?.platformFavorite, drawerJob?.starred, drawerJob?.sourceType, platform])

  const openDrawer = (job: BossJob, tab: DrawerTab = "jd") => {
    setExternalDrawerJob(null)
    detailRequestRef.current++
    setDrawerJobId(job.id)
    setDrawerTab(tab)
  }

  const selectAllCheckboxRef = useRef<HTMLInputElement | null>(null)
  const selectedJobObjects = useMemo(
    () => items.filter((j) => selectedIds.includes(j.id)),
    [items, selectedIds]
  )
  const eligibleSelectedCount = useMemo(
    () => selectedJobObjects.filter(isEligibleForQuickSelect).length,
    [selectedJobObjects]
  )
  const selectedRestorableCount = useMemo(
    () =>
      selectedJobObjects.filter(
        (job) =>
          Boolean(job.userArchived) ||
          Boolean(job.staleArchived) ||
          Boolean(job.userIgnored) ||
          job.observationStatus === "IGNORED"
      ).length,
    [selectedJobObjects]
  )
  const selectedClosableCount = useMemo(
    () =>
      selectedJobObjects.filter(
        (job) =>
          !((job.platformClosed && !job.staleArchived) || (job.observationStatus === "CLOSED_CONFIRMED" && !job.staleArchived))
      ).length,
    [selectedJobObjects]
  )
  const selectedVerifiableJobs = useMemo(
    () =>
      selectedJobObjects.filter(
        (job) => !(job.platformClosed && !job.userArchived) && job.observationStatus !== "CLOSED_CONFIRMED"
      ),
    [selectedJobObjects]
  )
  const activeTrackName = useMemo(
    () => availableTracks?.find((t) => t.id === selectedTrackId)?.name ?? null,
    [availableTracks, selectedTrackId]
  )

  const allOnPageSelected = items.length > 0 && selectedJobObjects.length === items.length
  const someOnPageSelected = selectedJobObjects.length > 0 && selectedJobObjects.length < items.length
  useEffect(() => {
    if (selectAllCheckboxRef.current) {
      selectAllCheckboxRef.current.indeterminate = someOnPageSelected
    }
  }, [someOnPageSelected])
  const toggleSelectAllOnPage = () => {
    if (allOnPageSelected) {
      setSelectedIds([])
    } else {
      setSelectedIds(items.map((j) => j.id))
    }
  }
  const toggleSelectOne = (id: number) => {
    setSelectedIds((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]))
  }

  const onlyUndeliveredActive = statuses.length === 1 && statuses[0] === "未投递"
  const toggleOnlyUndelivered = () => {
    const turningOn = !(statuses.length === 1 && statuses[0] === "未投递")
    if (turningOn) setTrackerFilter("")
    updateFilters((prev) => ({
      ...prev,
      statuses: prev.statuses.length === 1 && prev.statuses[0] === "未投递" ? [] : ["未投递"],
    }))
  }

  const toggleTrackerFilter = (
    target: "TRACKED" | "INTERVIEW" | "OFFER" | "RESUME_NOT_SENT" | "RESUME_UNCONFIRMED" | "RESUME_IMAGE_SENT" | "RESUME_SENT"
  ) => {
    const next = trackerFilter === target ? "" : target
    setTrackerFilter(next)
    if (next && statuses.length === 1 && statuses[0] === "未投递") {
      updateFilters({ statuses: [] })
    }
  }

  const handleTrackerChanged = (jobId: number, next: ApplicationTracker | null) => {
    setItems((prev) => prev.map((it) => (it.id === jobId ? { ...it, tracker: next } : it)))
    setExternalDrawerJob((prev) => (prev && prev.id === jobId ? { ...prev, tracker: next } : prev))
    if (showJobs) {
      void loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
    }
    onDataMutated?.()
  }

  // 当页是否包含多个不同城市：单城求职时自动隐藏重复城市名（如每行重复的「南宁」），跨城/异地时自动展示
  const hasMultipleCitiesOnPage = useMemo(() => {
    const cities = new Set<string>()
    for (const j of items) {
      const city = (j.location || "")
        .split(/[·•・/|\s,，-]+/)[0]
        ?.trim()
        .replace(/市$/, "")
      if (city) cities.add(city)
    }
    return cities.size > 1
  }, [items])

  return (
    <div className="space-y-4">
      {showHeader && (
        <PageHeader
          title={`${platformDesc.displayName} 投递分析`}
          subtitle={`基于 ${platformDesc.displayName} 岗位数据的市场洞察大盘与推荐清单`}
          icon={<BiBarChart size={28} />}
        />
      )}

      {/* 一体化双层控台卡：顶层方向胶囊条（可选注入） + 底层极简检索/口径/筛选/AI 工具栏 */}
      <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] shadow-[0_1px_2px_rgba(15,23,42,0.06),0_4px_12px_rgba(15,23,42,0.03)] dark:shadow-[0_2px_8px_rgba(0,0,0,0.35)] overflow-hidden">
        {directionBarSlot}
        <div className="px-3.5 py-2 space-y-2">
          <div
            className="flex flex-wrap items-center gap-1.5"
            onKeyDown={(e) => {
              if (e.target instanceof HTMLInputElement && isImeSafeEnter(e)) applyCurrentFilters()
            }}
          >
            <div className="relative flex-1 min-w-[160px]">
              <button
                type="button"
                onClick={() => applyCurrentFilters()}
                aria-label="执行搜索"
                title="点击搜索（或按回车）"
                className="absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground transition-colors cursor-pointer"
              >
                <BiSearch className="text-[15px]" />
              </button>
              <Input
                value={keyword}
                onChange={(e) => updateFilters({ keyword: e.target.value })}
                placeholder="搜岗位 / 公司 / 技能 / HR（回车）"
                className={`h-8 pl-8 text-xs bg-white/90 dark:bg-blacksection/60 ${keyword.trim() ? "pr-16" : "pr-7"}`}
              />
              {keyword.trim() && (
                <button
                  type="button"
                  onClick={() => applyCurrentFilters()}
                  disabled={loadingList}
                  className="absolute right-7 top-1/2 -translate-y-1/2 rounded-md bg-[#008483] hover:bg-[#00706f] text-white px-1.5 py-0.5 text-[10.5px] font-medium transition-colors cursor-pointer"
                >
                  搜索
                </button>
              )}
              {keyword && (
                <button
                  type="button"
                  aria-label="清空关键词"
                  onClick={() => {
                    const next = updateFilters({ keyword: "" })
                    applyCurrentFilters(next)
                  }}
                  className="absolute right-2 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground cursor-pointer"
                >
                  <BiX className="text-base" />
                </button>
              )}
            </div>

            {showCharts && (
              <div className="inline-flex h-8 items-center rounded-lg border border-slate-200 dark:border-white/15 bg-slate-50/90 dark:bg-blacksection/60 p-0.5 shrink-0">
                {([
                  { value: 0, label: "全部" },
                  { value: 7, label: "7天" },
                  { value: 30, label: "30天" },
                  { value: 90, label: "90天" },
                ] as const).map((opt) => (
                  <button
                    key={opt.value}
                    type="button"
                    onClick={() => setWindowDays(opt.value)}
                    className={`h-[26px] rounded-md px-2 text-xs font-medium transition-colors cursor-pointer ${
                      windowDays === opt.value
                        ? "bg-blue-600 text-white shadow-sm"
                        : "text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    {opt.label}
                  </button>
                ))}
              </div>
            )}

            {(() => {
              const kwCount = showJobs ? (sourceCounts.KEYWORD_SEARCH ?? 0) : (insightsMeta?.keywordSearchSampleCount ?? 0)
              const expectCount = showJobs ? (sourceCounts.PLATFORM_EXPECT_FEED ?? 0) : (insightsMeta?.expectFeedSampleCount ?? 0)
              const favCount = showJobs ? (sourceCounts.PLATFORM_FAVORITE ?? 0) : (insightsMeta?.favoriteSampleCount ?? 0)
              const currentSource = !sourceFilter || sourceFilter === "ALL" ? "" : sourceFilter
              const shouldShowSourceSelect = expectCount > 0 || favCount > 0 || Boolean(currentSource)
              if (!shouldShowSourceSelect) return null
              const ratioHint = showCharts && !currentSource && (insightsMeta?.personalizedRatioPct ?? 0) > 0
                ? `切换样本来源口径（当前含 ${insightsMeta?.personalizedRatioPct}% 平台推荐/收藏；切「仅市场搜索」可获纯客观全市场薪资分位）`
                : "按采集来源切换口径（全部 / 市场搜索 / 平台推荐 / 我的收藏）"
              return (
                <div className="shrink-0">
                  <Select
                    aria-label="样本来源口径"
                    title={ratioHint}
                    value={currentSource}
                    onChange={(e) => updateFilters({ sourceFilter: e.target.value })}
                    className={`h-8 rounded-lg px-2.5 pr-7 text-xs bg-[length:14px_14px] bg-[position:right_7px_center] whitespace-nowrap ${
                      currentSource
                        ? "border-[#00BEBD]/60 bg-[#00BEBD]/10 text-[#007a79] dark:text-[#2dd4bf] font-medium"
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection/60 text-foreground/85 hover:border-slate-300"
                    }`}
                  >
                    <option value="">来源：全部</option>
                    <option value="KEYWORD_SEARCH">
                      {showCharts ? "仅市场搜索（客观）" : "关键词补搜"}{kwCount > 0 ? ` (${kwCount})` : ""}
                    </option>
                    <option value="PLATFORM_EXPECT_FEED">
                      仅平台推荐{expectCount > 0 ? ` (${expectCount})` : ""}
                    </option>
                    {(favCount > 0 || currentSource === "PLATFORM_FAVORITE") && (
                      <option value="PLATFORM_FAVORITE">
                        仅我的收藏{favCount > 0 ? ` (${favCount})` : ""}
                      </option>
                    )}
                  </Select>
                </div>
              )
            })()}

            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={() => setShowAdvancedFilters((v) => !v)}
              className={`h-8 px-2.5 text-xs shrink-0 ${
                showAdvancedFilters || advancedFilterCount > 0
                  ? "border-blue-500/60 bg-blue-500/10 text-blue-700 dark:text-blue-300"
                  : ""
              }`}
            >
              <BiFilterAlt className="mr-1 text-sm" />
              筛选
              {advancedFilterCount > 0 && (
                <span className="ml-1 inline-flex h-4 min-w-4 items-center justify-center rounded-full bg-blue-600 px-1 text-[10px] font-semibold text-white">
                  {advancedFilterCount}
                </span>
              )}
              <BiChevronDown className={`ml-0.5 text-sm transition-transform ${showAdvancedFilters ? "rotate-180" : ""}`} />
            </Button>

            {showCharts && (
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => setAiSummaryTriggerSeq((n) => n + 1)}
                disabled={insightsMeta?.aiSummaryLoading || insightsMeta?.loading || (insightsMeta != null && insightsMeta.uniqueJobCount === 0)}
                className={`h-8 px-2.5 text-xs gap-1 shrink-0 ${
                  insightsMeta?.aiSummaryOpen
                    ? "border-teal-600/45 bg-teal-500/12 text-teal-800 dark:text-teal-200"
                    : "hover:border-teal-500/50 hover:text-teal-700 dark:hover:text-teal-300"
                }`}
              >
                {insightsMeta?.aiSummaryLoading ? (
                  <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400" />
                ) : (
                  <Wand2 className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                )}
                <span>
                  {insightsMeta?.aiSummaryLoading
                    ? "提炼中…"
                    : insightsMeta?.aiSummaryOpen
                    ? "收起 AI 解读"
                    : "AI 解读"}
                </span>
              </Button>
            )}

            {hasAnyFilter && (
              <Button
                type="button"
                size="sm"
                variant="ghost"
                onClick={resetAllFilters}
                disabled={loadingList}
                className="h-8 px-2 text-xs text-muted-foreground hover:text-foreground shrink-0"
              >
                重置
              </Button>
            )}

            <Tooltip content="从数据库重新加载最新数据">
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={onReload}
                disabled={reloading}
                aria-label="刷新数据"
                className="h-8 w-8 p-0 shrink-0"
              >
                <BiRefresh className={`text-base ${reloading ? "animate-spin" : ""}`} />
              </Button>
            </Tooltip>
          </div>

          {/* 折叠态已启用的筛选摘要标签 */}
          {!showAdvancedFilters && advancedFilterCount > 0 && (
            <div className="flex flex-wrap items-center gap-1.5 pt-0.5 text-xs">
              <span className="text-[11px] text-muted-foreground">已启筛选：</span>
              {location.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-300 px-2.5 py-0.5 border border-blue-500/30">
                  城市/商圈: {location}
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ location: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {industry.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-indigo-500/10 text-indigo-800 dark:text-indigo-300 px-2.5 py-0.5 border border-indigo-500/30">
                  行业: {industry}
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ industry: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {sourceKeyword.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-[#00BEBD]/12 text-[#008483] dark:text-[#2dd4bf] px-2.5 py-0.5 border border-[#00BEBD]/35">
                  搜索词: {sourceKeyword}
                  <button
                    type="button"
                    onClick={() => updateFilters({ sourceKeyword: "" })}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {statuses.map((s) => (
                <span
                  key={s}
                  className="inline-flex items-center gap-1 rounded-full bg-cyan-500/10 text-cyan-800 dark:text-cyan-300 px-2.5 py-0.5 border border-cyan-500/30"
                >
                  {s}
                  <button
                    type="button"
                    onClick={() => updateFilters((prev) => ({ ...prev, statuses: prev.statuses.filter((x) => x !== s) }))}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              ))}
              {filterHeadhunter && (
                <span className="inline-flex items-center gap-1 rounded-full bg-teal-500/10 text-teal-800 dark:text-teal-300 px-2.5 py-0.5 border border-teal-500/30">
                  过滤猎头
                  <button type="button" onClick={() => updateFilters({ filterHeadhunter: false })} className="hover:text-foreground cursor-pointer">
                    ×
                  </button>
                </span>
              )}
              {showCharts && includeInactive && (
                <span className="inline-flex items-center gap-1 rounded-full bg-slate-500/10 text-slate-700 dark:text-slate-300 px-2.5 py-0.5 border border-slate-400/40">
                  含已关闭/忽略
                  <button type="button" onClick={() => setIncludeInactive(false)} className="hover:text-foreground cursor-pointer">
                    ×
                  </button>
                </span>
              )}
              {showCharts && includeFiltered && (
                <span className="inline-flex items-center gap-1 rounded-full bg-pink-500/10 text-pink-700 dark:text-pink-300 px-2.5 py-0.5 border border-pink-400/40">
                  含已过滤
                  <button type="button" onClick={() => setIncludeFiltered(false)} className="hover:text-foreground cursor-pointer">
                    ×
                  </button>
                </span>
              )}
              {experience.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-300 px-2.5 py-0.5 border border-blue-500/30">
                  经验: {experience}
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ experience: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {degree.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-300 px-2.5 py-0.5 border border-blue-500/30">
                  学历: {degree}
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ degree: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {(minK.trim() || maxK.trim()) && (
                <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/10 text-emerald-800 dark:text-emerald-300 px-2.5 py-0.5 border border-emerald-500/30">
                  薪资: {minK || "0"}~{maxK || "不限"}K
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ minK: "", maxK: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
            </div>
          )}

          {/* 展开态筛选面板（城市/商圈、行业、经验/学历/薪资、投递状态与辅助搜索词集中收纳） */}
          {showAdvancedFilters && (
            <div className="pt-2 border-t border-slate-200/80 dark:border-white/10 space-y-2">
              <div className="flex flex-wrap items-center gap-1.5">
                <span className="text-[11px] font-medium text-muted-foreground mr-0.5">投递状态：</span>
                {statusOptions.map((s) => {
                  const checked = statuses.includes(s)
                  return (
                    <label
                      key={s}
                      className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                        checked
                          ? "border-cyan-500 bg-cyan-500/15 text-cyan-800 dark:border-cyan-400 dark:text-cyan-200 font-medium"
                          : "border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80"
                      }`}
                    >
                      <input
                        type="checkbox"
                        checked={checked}
                        onChange={(e) => {
                          updateFilters((prev) => ({
                            ...prev,
                            statuses: e.target.checked
                              ? Array.from(new Set([...prev.statuses, s]))
                              : prev.statuses.filter((x) => x !== s),
                          }))
                        }}
                        className="sr-only"
                      />
                      {checked ? "✓ " : ""}
                      {s}
                    </label>
                  )
                })}
                <span className="text-slate-300 dark:text-white/15 mx-0.5">|</span>
                <label
                  className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                    filterHeadhunter
                      ? "border-teal-500 bg-teal-500/15 text-teal-800 dark:border-teal-400 dark:text-teal-200 font-medium"
                      : "border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80"
                  }`}
                >
                  <input
                    type="checkbox"
                    checked={filterHeadhunter}
                    onChange={(e) => updateFilters({ filterHeadhunter: e.target.checked })}
                    className="sr-only"
                  />
                  {filterHeadhunter ? "✓ " : ""}过滤猎头
                </label>
                {showCharts && (
                  <>
                    <label
                      className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                        includeInactive
                          ? "border-amber-500 bg-amber-500/15 text-amber-800 dark:border-amber-400 dark:text-amber-200 font-medium"
                          : "border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80"
                      }`}
                    >
                      <input
                        type="checkbox"
                        checked={includeInactive}
                        onChange={(e) => setIncludeInactive(e.target.checked)}
                        className="sr-only"
                      />
                      {includeInactive ? "✓ " : ""}含已关闭/忽略
                    </label>
                    <Tooltip content="默认排除黑名单与死HR等已过滤噪音岗，勾选后纳入市场洞察统计">
                      <label
                        className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                          includeFiltered
                            ? "border-pink-500 bg-pink-500/15 text-pink-800 dark:border-pink-400 dark:text-pink-200 font-medium"
                            : "border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80"
                        }`}
                      >
                        <input
                          type="checkbox"
                          checked={includeFiltered}
                          onChange={(e) => setIncludeFiltered(e.target.checked)}
                          className="sr-only"
                        />
                        {includeFiltered ? "✓ " : ""}含已过滤
                      </label>
                    </Tooltip>
                  </>
                )}
                <Button
                  type="button"
                  size="sm"
                  onClick={() => applyCurrentFilters()}
                  disabled={loadingList}
                  className="ml-auto h-7 px-3 text-xs shrink-0"
                >
                  应用筛选
                </Button>
              </div>

              <div
                className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-6 gap-2"
                onKeyDown={(e) => {
                  if (e.target instanceof HTMLInputElement && isImeSafeEnter(e)) applyCurrentFilters()
                }}
              >
                <div className="relative flex items-center">
                  <BiMap className="pointer-events-none absolute left-2 top-1/2 -translate-y-1/2 text-muted-foreground text-xs" />
                  <Input
                    value={location}
                    aria-label="城市或商圈"
                    onChange={(e) => updateFilters({ location: e.target.value })}
                    placeholder="城市/商圈"
                    className="h-8 pl-6 text-xs"
                  />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">行业</Label>
                  <Input
                    value={industry}
                    aria-label="行业"
                    onChange={(e) => updateFilters({ industry: e.target.value })}
                    placeholder="精确匹配"
                    className="h-8 text-xs"
                  />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">经验</Label>
                  <Input value={experience} onChange={(e) => updateFilters({ experience: e.target.value })} placeholder="如 3-5年" className="h-8 text-xs" />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">学历</Label>
                  <Input value={degree} onChange={(e) => updateFilters({ degree: e.target.value })} placeholder="如 本科" className="h-8 text-xs" />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">最低K</Label>
                  <Input type="number" value={minK} onChange={(e) => updateFilters({ minK: e.target.value })} placeholder="10" className="h-8 text-xs" />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">最高K</Label>
                  <Input type="number" value={maxK} onChange={(e) => updateFilters({ maxK: e.target.value })} placeholder="30" className="h-8 text-xs" />
                </div>
              </div>

              {(() => {
                const visibleKeywords = sourceKeywordCounts.filter(
                  (item) => item.name !== "未标记来源词" || sourceKeyword === item.name
                )
                if (visibleKeywords.length === 0 && !sourceKeyword) return null
                return (
                  <div className="flex flex-wrap items-center gap-1.5 pt-1.5 border-t border-slate-200/70 dark:border-white/10 text-xs">
                    <span className="text-[11px] font-medium text-muted-foreground mr-0.5">按辅助搜索词：</span>
                    <button
                      type="button"
                      onClick={() => updateFilters({ sourceKeyword: "" })}
                      className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11.5px] font-medium transition-colors border cursor-pointer ${
                        !sourceKeyword
                          ? "border-[#00BEBD] bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf]"
                          : "border-[#d7e0ec] dark:border-white/15 bg-[#f8fafc] dark:bg-white/[0.04] text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      全部词
                    </button>
                    {visibleKeywords.map((item) => {
                      const active = sourceKeyword === item.name
                      return (
                        <button
                          key={item.name}
                          type="button"
                          onClick={() => updateFilters({ sourceKeyword: active ? "" : item.name })}
                          className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11.5px] font-medium transition-colors border cursor-pointer ${
                            active
                              ? "border-[#00BEBD] bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf]"
                              : "border-[#d7e0ec] dark:border-white/15 bg-[#f8fafc] dark:bg-white/[0.04] text-slate-700 dark:text-slate-300 hover:border-[#00BEBD]/50"
                          }`}
                        >
                          <span>{item.name}</span>
                          <span className="text-[10.5px] opacity-70 tabular-nums">{item.count}</span>
                        </button>
                      )
                    })}
                  </div>
                )
              })()}
            </div>
          )}
        </div>
      </div>

      {actionNotice && (
        <div
          className={`flex flex-wrap items-center justify-between gap-2 rounded-lg border px-3 py-2 text-xs ${
            actionNotice.tone === "warn"
              ? "border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-300"
              : actionNotice.success
              ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300"
              : "border-red-500/30 bg-red-500/10 text-red-700 dark:text-red-300"
          }`}
        >
          <span>{privacyMode ? actionNotice.privacyText ?? actionNotice.text : actionNotice.text}</span>
          <div className="flex items-center gap-2 shrink-0">
            {actionNotice.undoIds && actionNotice.undoIds.length > 0 && (
              <button
                type="button"
                disabled={undoingBatch}
                onClick={() => void handleUndoBatchStatus(actionNotice.undoIds!, actionNotice.undoStates)}
                className="inline-flex items-center gap-1 rounded-md border border-current/30 bg-white/70 dark:bg-black/25 px-2 py-0.5 text-[11px] font-semibold hover:bg-white dark:hover:bg-black/40 cursor-pointer disabled:opacity-50"
              >
                <RotateCcw className="h-3 w-3" />
                {undoingBatch ? "撤销中…" : actionNotice.undoLabel || "撤销本次操作"}
              </button>
            )}
            <button
              type="button"
              onClick={() => setActionNotice(null)}
              className="text-current opacity-60 hover:opacity-100 shrink-0"
            >
              ×
            </button>
          </div>
        </div>
      )}
      {/* Phase 2：市场与行业决策分析大盘 */}
      {showCharts && (
        <MarketInsightsPanel
          platform={platform}
          selectedTrackId={selectedTrackId}
          availableTracks={availableTracks}
          onSelectTrack={onSelectTrack}
          filters={appliedChartFilters}
          windowDays={windowDays}
          includeInactive={includeInactive}
          includeFiltered={includeFiltered}
          onToggleIncludeFiltered={() => setIncludeFiltered((v) => !v)}
          refreshSignal={chartRefreshSignal}
          showCrossPlatformLink={false}
          hideInlineAiTrigger
          compactSourceBar
          aiSummaryTriggerSeq={aiSummaryTriggerSeq}
          onMetaSnapshot={setInsightsMeta}
          onNavigateToJobs={onNavigateToJobs ? ({ industry, ...intent }) => onNavigateToJobs({
            ...intent,
            filters: industry === undefined ? appliedChartFilters : { ...appliedChartFilters, industry },
            observationFilter: includeInactive ? "ALL" : "DEFAULT",
          }) : undefined}
          onOpenJobDetail={handleOpenJobDetailById}
          onSourceKeywordsLoaded={setSourceKeywordCounts}
          onChangeSourceFilter={(nextSourceFilter) => updateFilters({ sourceFilter: nextSourceFilter })}
        />
      )}

      {/* 岗位推荐清单（偏好维度高亮表格 + 右侧滑出 JD 核对抽屉 + AI 深度分析入口） */}
      {showJobs && (
        <Card className="overflow-hidden">
          <CardHeader className="px-4 sm:px-5 pb-3 space-y-3">
            {newMatches !== 0 && <button type="button" disabled={loadingList}
              className="flex w-full items-center justify-center gap-2 rounded-xl border border-primary/20 bg-primary/5 px-4 py-2.5 text-sm font-medium text-primary hover:bg-primary/10"
              onClick={() => void latestListLoader.current()}>
              <BiRefresh className="h-4 w-4" />
              <span aria-live="polite">{newMatches === null ? "后台数据已更新，点击刷新" : "已发现 " + newMatches + " 个新岗位，点击查看"}</span>
            </button>}
            {/* 标题行 + 轻量工具按钮 */}
            <div className="flex flex-wrap items-center justify-between gap-2.5">
              <div className="flex flex-wrap items-center gap-2.5">
                <CardTitle className="text-base flex items-center gap-2">
                  <BiBriefcase className="text-[#00BEBD]" />
                  定制化推荐清单
                  <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-xs font-semibold tabular-nums text-foreground">
                    {total} 岗
                  </span>
                  <InfoTip
                    label="列表阅读与快捷键说明"
                    maxWidth={320}
                    content={
                      <div className="space-y-1">
                        <div>• 点击任意行打开右侧 JD 核对抽屉（支持键盘 ↑ / ↓ 切换岗位、Esc 关闭）。</div>
                        <div>
                          • <span className="text-emerald-300 font-semibold">绿字薪资 / ★ 商圈</span> 代表命中你在「求职意向」中设置的期望区间或通勤区。
                        </div>
                        <div>• 悬停匹配分可查看综合象限、主客观分项与推荐理由，点击可展开 10 维拆解。</div>
                      </div>
                    }
                  />
                </CardTitle>
              </div>

              {(() => {
                const anySyncing = syncingAll || syncingDeliveryStatus || syncingFavorites
                const headerToolsBusyLabel = rescoring
                  ? "重算中…"
                  : exporting
                  ? "导出中…"
                  : null
                const enabledExtraColsCount = Object.values(extraCols).filter(Boolean).length
                return (
                  <div className="flex flex-wrap items-center gap-1.5">
                    {verifyRunSnapshot?.state === "RUNNING" && (
                      <Tooltip content="查看后台在招状态核验进度">
                        <button
                          type="button"
                          onClick={() => setCleanupModal({ tab: "monitor" })}
                          className="inline-flex h-8 items-center gap-1 rounded-md border border-teal-500/50 bg-teal-500/12 px-2.5 text-xs font-medium text-teal-800 dark:text-teal-200 transition-colors tabular-nums cursor-pointer"
                        >
                          <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-300" />
                          <span>
                            核验中 ({verifyRunSnapshot.processed}/{verifyRunSnapshot.total})
                          </span>
                        </button>
                      </Tooltip>
                    )}
                    <Tooltip content="显示或隐藏补充列（自动记忆）">
                      <button
                        ref={colBtnRef}
                        type="button"
                        aria-expanded={showColMenu}
                        onClick={() => {
                          const rect = colBtnRef.current?.getBoundingClientRect()
                          if (rect) {
                            setColMenuPos({
                              top: rect.bottom + 6,
                              right: Math.max(12, window.innerWidth - rect.right),
                            })
                          }
                          setShowSyncMenu(false)
                          setShowHeaderToolsMenu(false)
                          setShowMoreQuickMenu(false)
                          setRowMenu(null)
                          setShowColMenu((v) => !v)
                        }}
                        className={`inline-flex h-8 items-center gap-1 rounded-md border px-2.5 text-xs font-medium transition-colors cursor-pointer ${
                          showColMenu || enabledExtraColsCount > 0
                            ? "border-primary/45 bg-primary/10 text-primary"
                            : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground hover:border-slate-300"
                        }`}
                      >
                        <Columns3 className="h-3.5 w-3.5" />
                        <span>列设置</span>
                        {enabledExtraColsCount > 0 && (
                          <span className="inline-flex h-4 min-w-4 items-center justify-center rounded-full bg-primary/15 px-1 text-[10px] font-semibold text-primary tabular-nums">
                            {enabledExtraColsCount}
                          </span>
                        )}
                      </button>
                    </Tooltip>
                    {platform !== "soe" && (
                      <div
                        ref={syncGroupRef}
                        className={`inline-flex h-8 items-center rounded-md border bg-white dark:bg-blacksection transition-colors ${
                          showSyncMenu || anySyncing
                            ? "border-primary/50 bg-primary/10 text-primary"
                            : "border-slate-200 dark:border-white/15 text-foreground/85 hover:border-slate-300"
                        }`}
                      >
                        <Tooltip
                          content={
                            platformDesc.requiresLogin
                              ? `一键串行同步 ${platformDesc.shortLabel} 近期投递/沟通进展与平台收藏（冷却中自动跳过；点击右侧箭头可单项同步）`
                              : `只读同步 ${platformDesc.shortLabel} 近期投递记录与面试进展`
                          }
                        >
                          <button
                            type="button"
                            onClick={() => {
                              setShowSyncMenu(false)
                              void (platformDesc.requiresLogin ? handleSyncAll() : handleSyncPlatformDeliveryStatus())
                            }}
                            disabled={anySyncing || loadingList}
                            className={`inline-flex h-full items-center gap-1 px-2.5 text-xs font-medium transition-colors hover:bg-slate-100/80 dark:hover:bg-white/10 disabled:opacity-50 cursor-pointer ${
                              platformDesc.requiresLogin ? "rounded-l-md" : "rounded-md"
                            }`}
                          >
                            <BiRefresh className={`h-3.5 w-3.5 ${anySyncing ? "animate-spin text-primary" : ""}`} />
                            <span>
                              {syncingDeliveryStatus
                                ? syncingAll
                                  ? "同步已投中…"
                                  : "同步中…"
                                : syncingFavorites
                                ? "同步收藏中…"
                                : "同步"}
                            </span>
                          </button>
                        </Tooltip>
                        {platformDesc.requiresLogin && (
                          <>
                            <span className="h-4 w-px bg-slate-200 dark:bg-white/15" aria-hidden="true" />
                            <button
                              type="button"
                              aria-label="展开同步单项菜单"
                              aria-expanded={showSyncMenu}
                              aria-haspopup="menu"
                              disabled={anySyncing || loadingList}
                              onClick={() => {
                                const rect = syncGroupRef.current?.getBoundingClientRect()
                                if (rect) {
                                  setSyncMenuPos({
                                    top: rect.bottom + 6,
                                    right: Math.max(12, window.innerWidth - rect.right),
                                  })
                                }
                                setShowColMenu(false)
                                setShowHeaderToolsMenu(false)
                                setShowMoreQuickMenu(false)
                                setRowMenu(null)
                                setShowSyncMenu((v) => !v)
                              }}
                              className="inline-flex h-full items-center justify-center rounded-r-md px-1.5 text-muted-foreground hover:bg-slate-100/80 dark:hover:bg-white/10 hover:text-foreground disabled:opacity-50 cursor-pointer"
                            >
                              <ChevronDown className={`h-3 w-3 transition-transform ${showSyncMenu ? "rotate-180" : ""}`} />
                            </button>
                          </>
                        )}
                      </div>
                    )}
                    <button
                      ref={headerToolsBtnRef}
                      type="button"
                      aria-expanded={showHeaderToolsMenu}
                      aria-haspopup="menu"
                      onClick={() => {
                        const rect = headerToolsBtnRef.current?.getBoundingClientRect()
                        if (rect) {
                          setHeaderToolsMenuPos({
                            top: rect.bottom + 6,
                            right: Math.max(12, window.innerWidth - rect.right),
                          })
                        }
                        setShowColMenu(false)
                        setShowSyncMenu(false)
                        setShowMoreQuickMenu(false)
                        setRowMenu(null)
                        setShowHeaderToolsMenu((v) => !v)
                      }}
                      className={`inline-flex h-8 items-center gap-1 rounded-md border px-2.5 text-xs font-medium transition-colors cursor-pointer ${
                        showHeaderToolsMenu || headerToolsBusyLabel
                          ? "border-primary/50 bg-primary/10 text-primary"
                          : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground hover:border-slate-300"
                      }`}
                    >
                      {headerToolsBusyLabel ? (
                        <>
                          <Loader2 className="h-3.5 w-3.5 animate-spin" />
                          <span>{headerToolsBusyLabel}</span>
                        </>
                      ) : (
                        <>
                          <MoreHorizontal className="h-3.5 w-3.5" />
                          <span>更多工具</span>
                          <ChevronDown className={`h-3 w-3 transition-transform ${showHeaderToolsMenu ? "rotate-180" : ""}`} />
                        </>
                      )}
                    </button>
                  </div>
                )
              })()}
            </div>

            {(rescoringInProgress || pendingScoreCount > 0) && (
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
                <span>
                  {rescoringInProgress
                    ? `后台正在整库一致重算评分快照（待更新 ${pendingScoreCount} 条），完成后点击刷新查看最新版本`
                    : `有 ${pendingScoreCount} 条岗位尚未同步到最新求职意向版本，可点击右侧「立即重算」同步评分`}
                </span>
                <div className="flex items-center gap-1.5">
                  {!rescoringInProgress && (
                    <Button
                      size="sm"
                      variant="outline"
                      onClick={handleRecalculatePreScreen}
                      disabled={rescoring || loadingList}
                      className="h-6 px-2.5 text-[11px]"
                    >
                      <BiRefresh className={`mr-1 ${rescoring ? "animate-spin" : ""}`} />
                      {rescoring ? "重算中..." : "立即重算"}
                    </Button>
                  )}
                  <Button
                    size="sm"
                    variant="outline"
                    onClick={() => loadList(page, size, activeFilters)}
                    disabled={loadingList}
                    className="h-6 px-2.5 text-[11px]"
                  >
                    刷新状态
                  </Button>
                </div>
              </div>
            )}

            {/* 第二层：列表专属 2 行清爽快捷筛选栏（排序收敛为下拉，低频开关收进「更多状态」） */}
            {(() => {
              const moreQuickActiveCount =
                (hideVetoed ? 1 : 0) +
                (aiAnalyzedOnly ? 1 : 0) +
                (activeHrOnly ? 1 : 0) +
                (freshOnly ? 1 : 0) +
                (changedOnly ? 1 : 0) +
                (platform === "soe" && soeUnexpiredOnly ? 1 : 0)
              return (
            <div className="rounded-xl border border-slate-200/90 dark:border-white/10 bg-slate-50/75 dark:bg-white/5 px-3 py-2 space-y-1.5">
              {/* 子行 1：时效视角 + 排序下拉 + 高频状态开关 + 更多状态浮层 */}
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="inline-flex flex-wrap items-center gap-0.5 rounded-lg border border-slate-200/90 dark:border-white/15 bg-white dark:bg-blacksection p-0.5">
                  {([
                    { value: "DEFAULT", label: "推荐池" },
                    { value: "ACTIVE_ONLY", label: "仅在招" },
                    { value: "UNSEEN_ONLY", label: unseenCount > 0 ? `近期未见 (${unseenCount})` : "近期未见" },
                    { value: "IGNORED_ONLY", label: ignoredCount > 0 ? `已忽略/关闭 (${ignoredCount})` : "已忽略/关闭" },
                    { value: "ALL", label: "全部" },
                  ] as const).map((tab) => (
                    <button
                      key={tab.value}
                      type="button"
                      onClick={() => setObservationFilter(tab.value)}
                      className={`rounded-md px-2 py-1 text-xs font-medium transition-colors cursor-pointer ${
                        observationFilter === tab.value
                          ? "bg-blue-600 text-white shadow-sm"
                          : "text-muted-foreground hover:text-foreground hover:bg-slate-100/80 dark:hover:bg-white/10"
                      }`}
                    >
                      {tab.label}
                    </button>
                  ))}
                </div>

                <div className="flex flex-wrap items-center gap-1.5">
                  {/* 排序收敛为紧凑下拉，腾出第二行空间 */}
                  <div className="inline-flex items-center gap-1">
                    <span className="text-[11px] text-muted-foreground hidden sm:inline">排序</span>
                    <Select
                      aria-label="列表排序方式"
                      value={sortBy}
                      onChange={(e) => setSortBy(e.target.value as JobListSort)}
                      className="h-7 w-[124px] rounded-full border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-2.5 text-xs"
                    >
                      <option value="score">推荐分 ↓</option>
                      <option value="ai_score">{`AI 深度分${aiDeepCount > 0 ? ` (${aiDeepCount})` : ""} ↓`}</option>
                      {platform === "soe" && <option value="deadline">即将截止 ↑</option>}
                      <option value="freshness">新鲜度 ↓</option>
                      <option value="latest">最新发现 ↓</option>
                      <option value="salary">薪资 ↓</option>
                      {platform !== "wpin" && <option value="distance">离常驻地最近</option>}
                    </Select>
                  </div>
                  {sortBy === "distance" && platform !== "wpin" && !loadingList && (
                    resolvedDistanceOrigin ? (
                      <div className="inline-flex flex-wrap items-center gap-1.5 rounded-full border border-teal-500/25 bg-teal-500/[0.06] px-2.5 py-0.5 text-xs">
                        <span className="text-foreground/90">
                          {resolvedDistanceOrigin.source === "USER_MANUAL" || resolvedDistanceOrigin.source === "MAP_PICK" ? (
                            <>
                              起点：<span className="font-medium privacy-mask">{resolvedDistanceOrigin.label}</span>
                              {resolvedDistanceOrigin.estimated && <span className="text-muted-foreground"> · 区域估算</span>}
                            </>
                          ) : resolvedDistanceOrigin.source === "PREFERRED_DISTRICT" ? (
                            <span className="text-muted-foreground">按意向区「{resolvedDistanceOrigin.label}」估算</span>
                          ) : (
                            <span className="text-muted-foreground">
                              按「{resolvedDistanceOrigin.city || resolvedDistanceOrigin.label}」市中心粗排
                            </span>
                          )}
                        </span>
                        <button
                          type="button"
                          onClick={() => setShowCommuteDialog(true)}
                          className="font-medium text-teal-700 dark:text-teal-300 hover:underline cursor-pointer"
                        >
                          {resolvedDistanceOrigin.source === "USER_MANUAL" || resolvedDistanceOrigin.source === "MAP_PICK"
                            ? "修改"
                            : "设精确点"}
                        </button>
                      </div>
                    ) : (
                      <Button
                        type="button"
                        variant="link"
                        className="h-7 px-1 text-xs text-teal-700 dark:text-teal-300"
                        onClick={() => setShowCommuteDialog(true)}
                      >
                        设置常驻点
                      </Button>
                    )
                  )}
                  {sortBy === "distance" && platform !== "wpin" && resolvedDistanceOrigin && !loadingList && total > 0 && hasDistanceResults === false && (
                    <span role="status" className="text-xs text-muted-foreground">当前岗位地址精度不足，暂无法比较距离</span>
                  )}

                  <button
                    type="button"
                    onClick={toggleOnlyUndelivered}
                    className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                      onlyUndeliveredActive
                        ? "border-cyan-500 bg-cyan-500/15 text-cyan-800 dark:text-cyan-200"
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    {onlyUndeliveredActive ? "✓ " : ""}仅未投递
                  </button>

                  {(trackedCount > 0 || trackerFilter === "TRACKED") && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("TRACKED")}
                      className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                        trackerFilter === "TRACKED"
                          ? "border-sky-500 bg-sky-500/15 text-sky-800 dark:text-sky-200"
                          : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      {trackerFilter === "TRACKED" ? "✓ " : ""}跟进中{trackedCount > 0 ? ` (${trackedCount})` : ""}
                    </button>
                  )}

                  {(interviewingCount > 0 || trackerFilter === "INTERVIEW") && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("INTERVIEW")}
                      className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                        trackerFilter === "INTERVIEW"
                          ? "border-indigo-500 bg-indigo-500/15 text-indigo-800 dark:text-indigo-200"
                          : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      {trackerFilter === "INTERVIEW" ? "✓ " : ""}待面试{interviewingCount > 0 ? ` (${interviewingCount})` : ""}
                    </button>
                  )}

                  {(offerCount > 0 || trackerFilter === "OFFER") && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("OFFER")}
                      className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                        trackerFilter === "OFFER"
                          ? "border-emerald-500 bg-emerald-500/15 text-emerald-800 dark:text-emerald-200"
                          : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      {trackerFilter === "OFFER" ? "✓ " : ""}Offer ({offerCount})
                    </button>
                  )}

                  {isChatFirstPlatform(platform) && (resumeNotSentCount > 0 || trackerFilter === "RESUME_NOT_SENT") && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("RESUME_NOT_SENT")}
                      title="仅按简历送达状态筛选（尚未发简历或未标注的在途跟进岗）；岗位阶段仍可能是已打招呼或已沟通"
                      className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                        trackerFilter === "RESUME_NOT_SENT"
                          ? "border-amber-500 bg-amber-500/15 text-amber-900 dark:text-amber-200"
                          : "border-amber-500/30 bg-amber-500/[0.06] text-amber-800 dark:text-amber-300 hover:bg-amber-500/12"
                      }`}
                    >
                      {trackerFilter === "RESUME_NOT_SENT" ? "✓ " : ""}未发简历/待标 ({resumeNotSentCount})
                    </button>
                  )}

                  {isChatFirstPlatform(platform) && (resumeUnconfirmedCount > 0 || trackerFilter === "RESUME_UNCONFIRMED") && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("RESUME_UNCONFIRMED")}
                      title="图片简历已尝试上传但未观察到回执，请到聊天页核对后再确认状态"
                      className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                        trackerFilter === "RESUME_UNCONFIRMED"
                          ? "border-orange-500 bg-orange-500/15 text-orange-900 dark:text-orange-200"
                          : "border-orange-500/35 bg-orange-500/[0.06] text-orange-800 dark:text-orange-300 hover:bg-orange-500/12"
                      }`}
                    >
                      {trackerFilter === "RESUME_UNCONFIRMED" ? "✓ " : ""}图简待核对 ({resumeUnconfirmedCount})
                    </button>
                  )}

                  {isChatFirstPlatform(platform) && trackerFilter === "RESUME_IMAGE_SENT" && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("RESUME_IMAGE_SENT")}
                      className="rounded-full px-2.5 py-1 text-xs font-medium border border-teal-500 bg-teal-500/15 text-teal-800 dark:text-teal-200 transition-colors cursor-pointer"
                    >
                      ✓ 含图简 ({resumeImageSentCount})
                    </button>
                  )}

                  {isChatFirstPlatform(platform) && trackerFilter === "RESUME_SENT" && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("RESUME_SENT")}
                      className="rounded-full px-2.5 py-1 text-xs font-medium border border-emerald-500 bg-emerald-500/15 text-emerald-800 dark:text-emerald-200 transition-colors cursor-pointer"
                    >
                      ✓ 已发简历 ({resumeSentCount})
                    </button>
                  )}

                  {/* 低频状态开关折叠进轻量浮层（含隐藏红线(D)） */}
                  <button
                    ref={moreQuickBtnRef}
                    type="button"
                    aria-expanded={showMoreQuickMenu}
                    onClick={() => {
                      const rect = moreQuickBtnRef.current?.getBoundingClientRect()
                      if (rect) {
                        setMoreQuickMenuPos({
                          top: rect.bottom + 6,
                          right: Math.max(12, window.innerWidth - rect.right),
                        })
                      }
                      setShowColMenu(false)
                      setShowSyncMenu(false)
                      setShowHeaderToolsMenu(false)
                      setRowMenu(null)
                      setShowMoreQuickMenu((v) => !v)
                    }}
                    className={`inline-flex items-center gap-1 rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                      moreQuickActiveCount > 0 || showMoreQuickMenu
                        ? "border-primary/50 bg-primary/10 text-primary"
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    <span>更多状态</span>
                    {moreQuickActiveCount > 0 && (
                      <span className="inline-flex h-4 min-w-4 items-center justify-center rounded-full bg-primary px-1 text-[10px] font-semibold text-primary-foreground tabular-nums">
                        {moreQuickActiveCount}
                      </span>
                    )}
                    <ChevronDown className={`h-3 w-3 transition-transform ${showMoreQuickMenu ? "rotate-180" : ""}`} />
                  </button>
                </div>
              </div>

              {/* 子行 2：等级多选胶囊 +（央国企页）招考/形态/专业筛合并同行 */}
              <div className="flex flex-wrap items-center justify-between gap-2 pt-1.5 border-t border-slate-200/70 dark:border-white/10">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-xs text-muted-foreground mr-0.5">等级：</span>
                  <button
                    type="button"
                    onClick={() => setSelectedGrades([])}
                    className={`rounded-full px-2.5 py-0.5 text-xs font-medium border transition-colors cursor-pointer ${
                      selectedGrades.length === 0
                        ? "border-slate-700 bg-slate-800 text-white dark:border-slate-200 dark:bg-slate-200 dark:text-slate-900"
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    全部
                  </button>
                  {(["S", "A", "B", "C", "D"] as const).map((g) => {
                    const active = selectedGrades.includes(g)
                    const cnt = gradeCounts[g] ?? 0
                    const activeCls =
                      g === "S"
                        ? "border-emerald-500 bg-emerald-500 text-white"
                        : g === "A"
                        ? "border-blue-500 bg-blue-500 text-white"
                        : g === "B"
                        ? "border-cyan-500 bg-cyan-500 text-white"
                        : g === "C"
                        ? "border-amber-500 bg-amber-500 text-white"
                        : "border-rose-500 bg-rose-500 text-white"
                    return (
                      <button
                        key={g}
                        type="button"
                        onClick={() =>
                          setSelectedGrades((prev) =>
                            prev.includes(g) ? prev.filter((x) => x !== g) : [...prev, g]
                          )
                        }
                        className={`rounded-full px-2 py-0.5 text-xs font-semibold border transition-colors tabular-nums cursor-pointer ${
                          active
                            ? activeCls
                            : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-slate-700 dark:text-slate-200 hover:border-slate-400"
                        }`}
                      >
                        {g} ({cnt})
                      </button>
                    )
                  })}
                </div>

                {/* 央国企专属 0-Key 快捷筛并入第 2 行右侧，彻底消灭笨重第 3 行 */}
                {platform === "soe" && (
                  <div className="flex flex-wrap items-center gap-1.5">
                    <div className="inline-flex items-center gap-0.5 rounded-full border border-slate-200/90 dark:border-white/15 bg-white dark:bg-blacksection p-0.5">
                      {([
                        { key: "", label: "全招考" },
                        { key: "CAMPUS", label: "校招" },
                        { key: "SOCIAL", label: "社招" },
                        { key: "INTERN", label: "实习" },
                      ] as const).map((opt) => (
                        <button
                          key={opt.key || "ALL"}
                          type="button"
                          onClick={() => setSoeRecruitmentType(opt.key)}
                          className={`rounded-full px-2 py-0.5 text-[11.5px] font-medium transition-colors cursor-pointer ${
                            soeRecruitmentType === opt.key
                              ? "bg-teal-600 text-white"
                              : "text-muted-foreground hover:text-foreground"
                          }`}
                        >
                          {opt.label}
                        </button>
                      ))}
                    </div>

                    <Select
                      aria-label="央国企岗位形态"
                      value={soeEntryType}
                      onChange={(e) => setSoeEntryType(e.target.value as "" | "JOB" | "NOTICE")}
                      className="h-7 w-[92px] rounded-full border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-2.5 text-xs"
                    >
                      <option value="">岗位+公告</option>
                      <option value="JOB">仅具体岗位</option>
                      <option value="NOTICE">仅招聘公告</option>
                    </Select>

                    <div className="relative">
                      <Input
                        value={soeMajorDraft}
                        onChange={(e) => setSoeMajorDraft(e.target.value)}
                        onKeyDown={(e) => {
                          if (isImeSafeEnter(e)) {
                            setSoeMajorFilter(soeMajorDraft.trim())
                          }
                        }}
                        placeholder="按专业筛选（回车）"
                        title="输入专业关键词后按回车筛选，自动包含「专业不限」岗位"
                        className="h-7 w-40 rounded-full pr-6 text-xs bg-white dark:bg-blacksection"
                      />
                      {(soeMajorDraft || soeMajorFilter) && (
                        <button
                          type="button"
                          aria-label="清空专业筛选"
                          onClick={() => {
                            setSoeMajorDraft("")
                            setSoeMajorFilter("")
                          }}
                          className="absolute right-1.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground cursor-pointer"
                        >
                          <BiX className="text-sm" />
                        </button>
                      )}
                    </div>
                  </div>
                )}
              </div>
            </div>
              )
            })()}

            {/* Phase 3：AI 深度分析队列（仅在有进行中/排队或失败任务时临时展示，空闲时自动隐藏；已研判岗位请通过下方筛选或顶栏「AI 参谋」查看） */}
            {(() => {
              const pRunning = platformAiTasks.filter((t) => t.status === "COLLECTING" || t.status === "ANALYZING").length
              const pQueued = platformAiTasks.filter((t) => t.status === "QUEUED").length
              const pActive = pRunning + pQueued
              const pDone = platformAiTasks.filter((t) => t.status === "DONE").length
              const pFailed = platformAiTasks.filter((t) => t.status === "FAILED").length
              if (!(pActive > 0 || pFailed > 0)) return null
              const runningTask =
                platformAiTasks.find((t) => t.status === "COLLECTING" || t.status === "ANALYZING") ||
                platformAiTasks.find((t) => t.status === "QUEUED")
              return (
                <div className="rounded-xl border border-violet-500/30 bg-violet-500/[0.06] px-3 py-2 text-xs space-y-2">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-2 min-w-0">
                      {pActive > 0 ? (
                        <Loader2 className="h-3.5 w-3.5 animate-spin text-violet-600 dark:text-violet-400 shrink-0" />
                      ) : (
                        <Sparkles className="h-3.5 w-3.5 text-violet-600 dark:text-violet-400 shrink-0" />
                      )}
                      <span className="font-semibold text-violet-900 dark:text-violet-200">
                        {platformDesc.shortLabel} AI 深度分析队列
                      </span>
                      <span className="text-muted-foreground tabular-nums">
                        {pActive > 0 ? `进行中 ${pRunning} · 排队 ${pQueued}` : "队列空闲"}
                        {pDone > 0 ? ` · 已完成 ${pDone}` : ""}
                        {pFailed > 0 ? ` · 失败 ${pFailed}` : ""}
                      </span>
                      {runningTask && (
                        <span className="truncate max-w-[280px] rounded bg-white/80 dark:bg-blacksection/70 px-2 py-0.5 text-[11px] text-foreground">
                          {runningTask.status === "COLLECTING"
                            ? "背调中"
                            : runningTask.status === "ANALYZING"
                            ? "AI分析中"
                            : "排队中"}
                          ：{runningTask.companyName} · {runningTask.jobName}
                        </span>
                      )}
                    </div>
                    <button
                      type="button"
                      onClick={() => setAiQueueExpanded((v) => !v)}
                      className="inline-flex items-center gap-1 text-[11px] font-medium text-violet-700 dark:text-violet-300 hover:underline shrink-0"
                    >
                      {aiQueueExpanded ? "收起明细" : `查看任务 (${platformAiTasks.length})`}
                      {aiQueueExpanded ? <ChevronUp className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
                    </button>
                  </div>

                  {aiQueueExpanded && (
                    <div className="divide-y divide-violet-500/15 rounded-lg border border-violet-500/20 bg-white/90 dark:bg-blacksection/80 overflow-hidden max-h-56 overflow-y-auto">
                      {platformAiTasks.slice(0, 12).map((t) => {
                        const isActive = t.status === "QUEUED" || t.status === "COLLECTING" || t.status === "ANALYZING"
                        const isFailed = t.status === "FAILED" || t.status === "CANCELLED"
                        const isDone = t.status === "DONE"
                        return (
                          <div
                            key={t.id}
                            className="flex flex-wrap items-center justify-between gap-2 px-3 py-1.5 text-[11.5px]"
                          >
                            <div className="flex items-center gap-2 min-w-0">
                              <span
                                className={`rounded px-1.5 py-0.2 text-[10px] font-semibold shrink-0 ${
                                  isDone
                                    ? "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300"
                                    : isFailed
                                    ? "bg-rose-500/15 text-rose-700 dark:text-rose-300"
                                    : "bg-violet-500/15 text-violet-700 dark:text-violet-300"
                                }`}
                              >
                                {t.status === "QUEUED"
                                  ? "排队"
                                  : t.status === "COLLECTING"
                                  ? "背调中"
                                  : t.status === "ANALYZING"
                                  ? "分析中"
                                  : t.status === "DONE"
                                  ? "完成"
                                  : t.status === "CANCELLED"
                                  ? "已取消"
                                  : "失败"}
                              </span>
                              <button
                                type="button"
                                onClick={() => {
                                  if (t.sourceRowId != null) {
                                    void handleOpenJobDetailById(t.sourceRowId)
                                    setDrawerTab("ai")
                                  }
                                }}
                                className="truncate font-medium text-foreground hover:text-violet-600 dark:hover:text-violet-300 text-left"
                              >
                                {t.companyName || "-"} · {t.jobName || `岗位 #${t.sourceRowId}`}
                              </button>
                              {t.errorMessage && (
                                <Tooltip content={t.errorMessage} maxWidth={360}>
                                  <span className="truncate max-w-[240px] text-[10.5px] text-rose-600 dark:text-rose-400">
                                    {t.errorMessage}
                                  </span>
                                </Tooltip>
                              )}
                            </div>
                            <div className="flex items-center gap-1.5 shrink-0">
                              {isDone && t.sourceRowId != null && (
                                <button
                                  type="button"
                                  onClick={() => {
                                    void handleOpenJobDetailById(t.sourceRowId!)
                                    setDrawerTab("ai")
                                  }}
                                  className="text-[11px] font-medium text-violet-600 dark:text-violet-400 hover:underline"
                                >
                                  查看报告
                                </button>
                              )}
                              {isFailed && (
                                <button
                                  type="button"
                                  onClick={() => handleRetryAiTask(t.id)}
                                  className="inline-flex items-center gap-0.5 text-[11px] font-medium text-blue-600 dark:text-blue-400 hover:underline"
                                >
                                  <RotateCcw className="h-3 w-3" /> 重试
                                </button>
                              )}
                              {isActive && (
                                <button
                                  type="button"
                                  onClick={() => handleCancelAiTask(t.id)}
                                  className="inline-flex items-center gap-0.5 text-[11px] text-muted-foreground hover:text-rose-600"
                                >
                                  <XCircle className="h-3 w-3" /> 取消
                                </button>
                              )}
                            </div>
                          </div>
                        )
                      })}
                    </div>
                  )}
                </div>
              )
            })()}

            {/* 「近期未见」视角顶部快捷处理横条 */}
            {observationFilter === "UNSEEN_ONLY" && unseenCount > 0 && (
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/35 bg-amber-500/[0.08] px-3.5 py-2 text-xs text-amber-950 dark:text-amber-100">
                <span>
                  当前有 <strong className="tabular-nums">{unseenCount}</strong> 个岗位近期未在扫描中再次出现（可能已下架、掉出前几页或已换词）。可选择实测原页确认是否停招，或本地软收起出推荐池。
                </span>
                <div className="flex flex-wrap items-center gap-1.5 shrink-0">
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => setCleanupModal({ tab: verifyRunSnapshot?.state === "RUNNING" ? "monitor" : "verify" })}
                    className="h-7 px-2.5 text-xs border-teal-500/40 bg-white/85 dark:bg-blacksection text-teal-700 dark:text-teal-300"
                  >
                    <Radar className="mr-1 h-3.5 w-3.5" />
                    实测核验是否下架
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => setCleanupModal({ tab: "fold" })}
                    className="h-7 px-2.5 text-xs bg-white/85 dark:bg-blacksection"
                  >
                    <Archive className="mr-1 h-3.5 w-3.5" />
                    本地快速收起
                  </Button>
                </div>
              </div>
            )}

            {/* 后台「模式 A：实测核验原页是否下架」实时进度条 */}
            {verifyRunSnapshot &&
              verifyRunSnapshot.state !== "IDLE" &&
              (verifyRunSnapshot.state === "RUNNING" || verifyRunSnapshot.runId !== dismissedVerifyRunId) && (
                <div
                  className={`flex flex-wrap items-center justify-between gap-2 rounded-xl border px-3.5 py-2 text-xs ${
                    verifyRunSnapshot.state === "RUNNING"
                      ? "border-teal-500/45 bg-teal-500/10 text-teal-950 dark:text-teal-100"
                      : verifyRunSnapshot.state === "CIRCUIT_BROKEN"
                      ? "border-amber-500/45 bg-amber-500/10 text-amber-950 dark:text-amber-100"
                      : "border-emerald-500/35 bg-emerald-500/10 text-emerald-950 dark:text-emerald-100"
                  }`}
                >
                  <div className="flex flex-wrap items-center gap-2 min-w-0">
                    {verifyRunSnapshot.state === "RUNNING" ? (
                      <Loader2 className="h-3.5 w-3.5 animate-spin shrink-0 text-teal-600 dark:text-teal-300" />
                    ) : verifyRunSnapshot.state === "CIRCUIT_BROKEN" ? (
                      <ShieldAlert className="h-3.5 w-3.5 shrink-0 text-amber-600 dark:text-amber-400" />
                    ) : (
                      <Check className="h-3.5 w-3.5 shrink-0 text-emerald-600 dark:text-emerald-400" />
                    )}
                    <span className="font-semibold">
                      {verifyRunSnapshot.state === "RUNNING"
                        ? `原页在招核验运行中（${verifyRunSnapshot.processed}/${verifyRunSnapshot.total}）`
                        : verifyRunSnapshot.state === "CIRCUIT_BROKEN"
                        ? "在招核验已触发熔断暂停"
                        : verifyRunSnapshot.state === "STOPPED"
                        ? "在招核验已停止"
                        : "在招状态核验已完成"}
                    </span>
                    <span className="tabular-nums opacity-85">
                      确认停招 {verifyRunSnapshot.closedCount} · 仍在招 {verifyRunSnapshot.activeCount}
                      {verifyRunSnapshot.unconfirmedCount > 0 ? ` · 未确认 ${verifyRunSnapshot.unconfirmedCount}` : ""}
                    </span>
                    {verifyRunSnapshot.state === "RUNNING" && verifyRunSnapshot.currentJobName && (
                      <span className="truncate max-w-[220px] opacity-80">
                        · 正在核验：{verifyRunSnapshot.currentJobName}
                      </span>
                    )}
                  </div>
                  <div className="flex items-center gap-1.5 shrink-0">
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={() => setCleanupModal({ tab: "monitor" })}
                      className="h-7 px-2.5 text-xs bg-white/85 dark:bg-blacksection/70"
                    >
                      查看明细
                    </Button>
                    {verifyRunSnapshot.state === "RUNNING" ? (
                      <Button
                        type="button"
                        size="sm"
                        variant="destructive"
                        disabled={verifyRunSnapshot.stopRequested || !verifyRunSnapshot.runId}
                        onClick={() => {
                          if (verifyRunSnapshot.runId) void handleStopVerifyStatus(verifyRunSnapshot.runId)
                        }}
                        className="h-7 px-2.5 text-xs"
                      >
                        {verifyRunSnapshot.stopRequested ? "停止中…" : "立即停止"}
                      </Button>
                    ) : (
                      <button
                        type="button"
                        onClick={() => handleDismissVerifyBanner(verifyRunSnapshot.runId)}
                        className="rounded-lg px-2 py-1 text-[11px] opacity-75 hover:opacity-100 underline cursor-pointer"
                      >
                        知道了
                      </button>
                    )}
                  </div>
                </div>
              )}

            {/* 批量操作浮条（仅勾选 ≥1 岗时浮现，手动送入 AI 深度分析的核心入口） */}
            {selectedIds.length > 0 && (
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-blue-500/40 bg-blue-500/10 px-3.5 py-2 text-xs animate-in fade-in duration-150">
                <div className="flex items-center gap-2 font-medium text-blue-900 dark:text-blue-200">
                  <span>
                    已选 <strong>{selectedIds.length}</strong> 个岗位
                  </span>
                  <span className="text-blue-400">|</span>
                  <button
                    type="button"
                    onClick={() => setSelectedIds([])}
                    className="text-blue-700 dark:text-blue-300 hover:underline font-normal"
                  >
                    取消选择
                  </button>
                </div>
                <div className="flex flex-wrap items-center gap-2">
                  <Button
                    type="button"
                    size="sm"
                    onClick={() => requestQueueAiDeep(selectedJobObjects)}
                    className="h-7 px-3 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                  >
                    <Sparkles className="mr-1 h-3.5 w-3.5" />
                    送入 AI 深度分析 ({selectedIds.length})
                  </Button>
                  {platformDesc.supportsSingleDeliver && (() => {
                    const isBatchRunning = batchRunSnapshot?.state === "RUNNING"
                    const canReviewSelection = eligibleSelectedCount > 0
                      || selectedJobObjects.some((job) => getBatchDeliveryExclusionReason(job) === null)
                    const excludedCount = Math.max(0, selectedJobObjects.length - eligibleSelectedCount)
                    const batchLabel = isBatchRunning
                      ? `查看批量进度 (${batchRunSnapshot.processed}/${batchRunSnapshot.total})`
                      : !canReviewSelection
                      ? `批量确认${platformDesc.deliverActionLabel} (0可投)`
                      : eligibleSelectedCount === 0
                      ? `批量确认${platformDesc.deliverActionLabel} (0推荐 · 需手选)`
                      : eligibleSelectedCount > manualBatchDeliverLimit
                      ? `批量确认${platformDesc.deliverActionLabel} (本次${manualBatchDeliverLimit} · ${eligibleSelectedCount}可投)`
                      : excludedCount > 0
                      ? `批量确认${platformDesc.deliverActionLabel} (${eligibleSelectedCount}可投)`
                      : `批量确认${platformDesc.deliverActionLabel} (${eligibleSelectedCount})`
                    const batchTitle = isBatchRunning
                      ? "当前已有后台批量任务运行中，点击查看进度"
                      : !canReviewSelection
                      ? `当前勾选的 ${selectedJobObjects.length} 个岗位均已投递、已关闭或已忽略`
                      : eligibleSelectedCount === 0
                      ? "打开二次确认弹窗，核对默认跳过的岗位后可手动勾选"
                      : `打开二次确认弹窗：当前已选 ${selectedJobObjects.length} 岗中 ${eligibleSelectedCount} 岗可投${
                          excludedCount > 0 ? `（${excludedCount} 岗不参与默认勾选）` : ""
                        }，单次最多后台串行${platformDesc.deliverActionLabel} ${manualBatchDeliverLimit} 岗（可在「平台配置」中调整）`
                    return (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={
                          batchProcessing ||
                          deliveringId != null ||
                          (!isBatchRunning && !canReviewSelection)
                        }
                        onClick={() => {
                          if (isBatchRunning) {
                            setBatchDeliverModal({ mode: "monitor", jobs: [] })
                          } else {
                            setBatchDeliverModal({ mode: "review", jobs: selectedJobObjects })
                          }
                        }}
                        title={batchTitle}
                        className="h-7 px-2.5 text-xs border-teal-500/40 bg-white/85 dark:bg-blacksection/70 text-teal-700 dark:text-teal-300 hover:bg-teal-500/10 tabular-nums"
                      >
                        <Send className="mr-1 h-3.5 w-3.5" aria-hidden="true" />
                        {batchLabel}
                      </Button>
                    )
                  })()}
                  {selectedVerifiableJobs.length > 0 && (
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={batchProcessing || verifyRunSnapshot?.state === "RUNNING"}
                      onClick={() =>
                        setCleanupModal({
                          tab: "verify",
                          selectedJobs: selectedVerifiableJobs,
                        })
                      }
                      className="h-7 px-2.5 text-xs border-primary/40 bg-white/85 dark:bg-blacksection/70 text-primary hover:bg-primary/10"
                    >
                      <Radar className="mr-1 h-3.5 w-3.5" />
                      {platform === "soe"
                        ? `核验截止日 (${selectedVerifiableJobs.length})`
                        : `核验是否下架 (${selectedVerifiableJobs.length})`}
                    </Button>
                  )}
                  {selectedClosableCount > 0 && (
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={batchProcessing}
                      onClick={() => void handleBatchMarkClosed()}
                      className="h-7 px-2.5 text-xs bg-white/80 dark:bg-blacksection/70 text-slate-700 dark:text-slate-200"
                    >
                      <Archive className="mr-1 h-3.5 w-3.5" />
                      {batchProcessing ? "处理中..." : `批量标停招 (${selectedClosableCount})`}
                    </Button>
                  )}
                  {selectedRestorableCount > 0 && (
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={batchProcessing}
                      onClick={() => void handleBatchRestore()}
                      className="h-7 px-2.5 text-xs border-emerald-500/40 bg-white/85 dark:bg-blacksection/70 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-500/10"
                    >
                      <RotateCcw className="mr-1 h-3.5 w-3.5" />
                      {batchProcessing ? "处理中..." : `批量恢复 (${selectedRestorableCount})`}
                    </Button>
                  )}
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={batchProcessing}
                    onClick={handleBatchIgnore}
                    className="h-7 px-2.5 text-xs bg-white/80 dark:bg-blacksection/70"
                  >
                    <EyeOff className="mr-1 h-3.5 w-3.5" />
                    {batchProcessing ? "处理中..." : "批量忽略"}
                  </Button>
                </div>
              </div>
            )}

          </CardHeader>

          <CardContent className="px-4 sm:px-5 pt-0">
            {(() => {
              const hasExtraCols = Object.values(extraCols).some(Boolean)
              const actionColCls =
                platform === "soe" || platformDesc.deliveryMode === "EXTERNAL_LINK_ONLY"
                  ? "w-[172px] min-w-[172px]"
                  : "w-[148px] min-w-[148px]"
              return (
            <div className="overflow-x-auto rounded-xl border border-slate-200/90 dark:border-white/15 bg-white dark:bg-blacksection">
              <table className={`w-full border-collapse text-left ${hasExtraCols ? "table-auto" : "min-w-[900px] table-fixed"}`}>
                <thead>
                  <tr className="bg-slate-50/95 dark:bg-white/5 border-b border-slate-200 dark:border-white/15 divide-x divide-slate-200/60 dark:divide-white/10 text-xs font-semibold text-slate-600 dark:text-slate-300">
                    <th className="sticky left-0 z-20 w-9 min-w-[36px] bg-slate-50 dark:bg-neutral-900 px-2 py-3 text-center align-middle">
                      <input
                        ref={selectAllCheckboxRef}
                        type="checkbox"
                        checked={allOnPageSelected}
                        onChange={toggleSelectAllOnPage}
                        aria-label="全选本页岗位"
                        className="h-3.5 w-3.5 align-middle accent-blue-600 cursor-pointer"
                      />
                    </th>
                    <th className="sticky left-9 z-20 w-[104px] min-w-[104px] overflow-hidden bg-slate-50 dark:bg-neutral-900 px-1.5 py-3 text-center align-middle whitespace-nowrap shadow-[6px_0_12px_-6px_rgba(15,23,42,0.10)]">
                      推荐评分
                    </th>
                    <th className={`${hasExtraCols ? "min-w-[164px] max-w-[280px]" : ""} px-2.5 py-3 text-center align-middle whitespace-nowrap`}>岗位 & 关键标签</th>
                    <th className="w-[98px] min-w-[94px] px-2 py-3 text-center align-middle whitespace-nowrap">薪资</th>
                    <th className={`${hasExtraCols ? "min-w-[128px] max-w-[220px]" : "w-[138px] 2xl:w-[188px]"} px-2.5 py-3 text-center align-middle whitespace-nowrap`}>公司 & 背景</th>
                    <th className="w-[76px] min-w-[76px] px-1.5 py-3 text-center align-middle whitespace-nowrap">地点 / 商圈</th>
                    <th className="w-[110px] min-w-[110px] px-2 py-3 text-center align-middle whitespace-nowrap">新鲜度 / HR</th>
                    <th className="w-[78px] min-w-[78px] px-1.5 py-3 text-center align-middle whitespace-nowrap">状态 / 跟进</th>
                    {extraCols.expDegree && <th className="w-[108px] min-w-[108px] px-3 py-3 text-center align-middle whitespace-nowrap">经验 / 学历</th>}
                    {extraCols.industry && <th className="w-[120px] min-w-[120px] max-w-[140px] px-3.5 py-3 text-center align-middle whitespace-nowrap">行业</th>}
                    {extraCols.hrDetail && <th className="w-[128px] min-w-[128px] max-w-[144px] px-3.5 py-3 text-center align-middle whitespace-nowrap">HR / 职位</th>}
                    {extraCols.recruitmentStatus && <th className="w-[92px] min-w-[92px] px-3 py-3 text-center align-middle whitespace-nowrap">招聘状态</th>}
                    {extraCols.firstSeen && <th className="w-[104px] min-w-[104px] px-3 py-3 text-center align-middle whitespace-nowrap">首次发现</th>}
                    {extraCols.address && <th className="w-[220px] min-w-[220px] max-w-[240px] px-3.5 py-3 text-center align-middle whitespace-nowrap">办公地址</th>}
                    <th className={`sticky right-0 z-20 ${actionColCls} overflow-hidden bg-slate-50 dark:bg-neutral-900 px-2 py-3 text-center align-middle whitespace-nowrap shadow-[-6px_0_12px_-6px_rgba(15,23,42,0.12)]`}>
                      操作
                    </th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-200/80 dark:divide-white/10">
                  {items.length === 0 ? (
                    <tr>
                      <td
                        colSpan={
                          9 +
                          (extraCols.expDegree ? 1 : 0) +
                          (extraCols.industry ? 1 : 0) +
                          (extraCols.hrDetail ? 1 : 0) +
                          (extraCols.recruitmentStatus ? 1 : 0) +
                          (extraCols.firstSeen ? 1 : 0) +
                          (extraCols.address ? 1 : 0)
                        }
                        className="px-4 py-14 text-center text-muted-foreground"
                      >
                        <div className="flex flex-col items-center gap-2.5">
                          <BiBriefcase className="celadon-hide whale-hide text-4xl text-slate-300 dark:text-slate-600" />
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
                          {platform === "soe" && !hasAnyFilter && !soeRecruitmentType && !soeEntryType && !soeMajorFilter.trim() && !soeUnexpiredOnly ? (
                            <>
                              <p className="celadon-serif text-sm font-medium text-foreground/85">尚未拉取央国企岗位</p>
                              <p className="text-xs text-muted-foreground">
                                当前定位「{emptyLocationSummary && emptyLocationSummary !== "未设地点" ? emptyLocationSummary : "默认意向城市"}」· 免登录公开源，点一次即完成首次建库
                              </p>
                              <div className="mt-1.5 flex flex-wrap items-center justify-center gap-2">
                                {onTriggerScanNow && (
                                  <Button
                                    type="button"
                                    size="sm"
                                    onClick={onTriggerScanNow}
                                    className="h-8 rounded-full px-4 text-xs"
                                  >
                                    立即拉取
                                  </Button>
                                )}
                                {onOpenConfig && (
                                  <Button
                                    type="button"
                                    size="sm"
                                    variant="outline"
                                    onClick={onOpenConfig}
                                    className="h-8 rounded-full px-3.5 text-xs"
                                  >
                                    调整城市与官方源
                                  </Button>
                                )}
                              </div>
                            </>
                          ) : (observationFilter === "DEFAULT" || observationFilter === "ACTIVE_ONLY") &&
                            unseenCount > 0 &&
                            !keyword.trim() &&
                            !location.trim() &&
                            !sourceKeyword.trim() &&
                            !(sourceFilter && sourceFilter !== "ALL") &&
                            !industry.trim() &&
                            advancedFilterCount === 0 &&
                            !activeHrOnly &&
                            !freshOnly &&
                            !changedOnly &&
                            !aiAnalyzedOnly &&
                            !trackerFilter &&
                            selectedGrades.length === 0 &&
                            !hideVetoed ? (
                            <>
                              <p className="celadon-serif text-sm font-medium text-foreground/85">
                                {observationFilter === "DEFAULT" ? "推荐池暂无近期在招岗" : "暂无近期活跃在招岗"}
                              </p>
                              <p className="text-xs text-muted-foreground max-w-md">
                                本地已保留 {unseenCount} 条历史采集岗位（超过活跃窗口后自动归入「近期未见」），数据并未丢失。
                              </p>
                              <div className="mt-1.5 flex flex-wrap items-center justify-center gap-2">
                                <Button
                                  type="button"
                                  size="sm"
                                  onClick={() => setObservationFilter("UNSEEN_ONLY")}
                                  className="h-8 rounded-full px-4 text-xs"
                                >
                                  查看近期未见（{unseenCount} 岗）
                                </Button>
                                {onTriggerScanNow && (
                                  <Button
                                    type="button"
                                    size="sm"
                                    variant="outline"
                                    onClick={onTriggerScanNow}
                                    className="h-8 rounded-full px-3.5 text-xs"
                                  >
                                    {platform === "soe" ? "立即拉取" : "增量快扫刷新"}
                                  </Button>
                                )}
                              </div>
                            </>
                          ) : (
                            <>
                              <p className="celadon-serif text-sm font-medium text-foreground/85">当前筛选条件下暂无匹配岗位</p>
                              <p className="celadon-only text-xs text-muted-foreground">风平水阔，可放宽筛选或点右上角「{platform === "soe" ? "立即拉取" : "增量快扫"}」寻觅新岗</p>
                              <p className="whale-only text-xs text-muted-foreground">大肥鱼抱着鲸鱼抱枕小憩中，放宽筛选或点右上角「{platform === "soe" ? "立即拉取" : "增量快扫"}」随时叫醒我~</p>
                            </>
                          )}
                        </div>
                      </td>
                    </tr>
                  ) : (
                    items.map((it) => {
                      const pre = it.preScreen
                      const grade = pre?.grade || "-"
                      const resolveGradeBadgeClass = (g: string) =>
                        g === "S"
                          ? "bg-emerald-500 text-white"
                          : g === "A"
                          ? "bg-blue-500 text-white"
                          : g === "B"
                          ? "bg-cyan-500 text-white"
                          : g === "C"
                          ? "bg-amber-500 text-white"
                          : "bg-rose-500 text-white"
                      const gradeStyle = resolveGradeBadgeClass(grade)

                      const roleMeta = getDimMeta(it, "role_skill_fit", prefHint)
                      const salaryMeta = getDimMeta(it, "salary_fit", prefHint)
                      const companyMeta = getDimMeta(it, "company_stability", prefHint)
                      const locationMeta = getDimMeta(it, "location_fit", prefHint)
                      const freshnessMeta = getDimMeta(it, "job_freshness", prefHint)
                      const freshness = resolveFreshness(it)
                      const recruitBadge = resolveRecruitmentBadge(it.recruitmentStatus)
                      const isDecisionMakerHr = Boolean(it.hrPosition && DECISION_MAKER_HR_REGEX.test(it.hrPosition))
                      const isSelected = selectedIds.includes(it.id)
                      const isActiveDrawerRow = drawerJobId === it.id
                      const isClosed = Boolean(it.platformClosed) || it.observationStatus === "CLOSED_CONFIRMED"
                      const isDelivered = it.deliveryStatus === "已投递"

                      // 提取紧凑的岗位/风险微标签（剔除已在薪资/商圈/公司/新鲜度列展示的重复理由，避免标签竖向堆叠）
                      const compactTags = (pre?.recommendReasons || [])
                        .filter(
                          (r) =>
                            !r.startsWith("薪资") &&
                            !r.startsWith("商圈匹配") &&
                            !r.startsWith("同城") &&
                            r !== "新出热岗" &&
                            !/^(已上市|未融资|不需要融资|[A-D]轮|天使轮|\d+-\d+人|\d+人以上)/.test(r)
                        )
                        .map((r) =>
                          maskVetoReasonForPrivacy(r, privacyMode)
                            .replace(/^成长线索[：:]\s*/, "成长: ")
                            .replace(/^学历门槛风险\((.+)\)$/, "学历风险: $1")
                        )
                        .slice(0, 2)
                      const districtDisplay =
                        it.district && it.district !== "未标注区域" ? it.district : it.location || "-"
                      const companySubParts = [
                        !extraCols.industry ? it.industry : null,
                        it.financingStage,
                        it.companyScale,
                      ].filter(Boolean)

                      return (
                        <tr
                          key={it.id}
                          onClick={() => openDrawer(it, "jd")}
                          className={`group cursor-pointer transition-colors ${
                            isActiveDrawerRow
                              ? "bg-blue-50/75 dark:bg-blue-950/30"
                              : isSelected
                              ? "bg-blue-50/40 dark:bg-blue-950/20"
                              : "bg-white dark:bg-blacksection hover:bg-slate-50/90 dark:hover:bg-white/5"
                          } ${it.demotedByUnseen ? "opacity-75" : ""}`}
                        >
                          {/* 1. 多选（左侧固定） */}
                          <td
                            className={`sticky left-0 z-10 w-9 min-w-[36px] px-2 py-3 text-center align-middle transition-colors ${
                              isActiveDrawerRow
                                ? "bg-blue-50 dark:bg-blue-950"
                                : isSelected
                                ? "bg-blue-50/95 dark:bg-blue-950/90"
                                : "bg-white dark:bg-neutral-900 group-hover:bg-slate-50 dark:group-hover:bg-neutral-800"
                            }`}
                            onClick={(e) => {
                              e.stopPropagation()
                              if (e.target === e.currentTarget) toggleSelectOne(it.id)
                            }}
                            style={{ cursor: "pointer" }}
                          >
                            <input
                              type="checkbox"
                              checked={isSelected}
                              onChange={() => toggleSelectOne(it.id)}
                              aria-label={`选择岗位 ${it.jobName || it.id}`}
                              className="h-3.5 w-3.5 accent-blue-600 cursor-pointer"
                            />
                          </td>

                          {/* 2. 推荐评分（单主分：已有 AI 深度复评时直接以 AI 复评等级与分数为主，未评时展示规则初筛并支持悬停一键 AI 复评） */}
                          {(() => {
                            const runningAi = getActiveAiTask(it)
                            const ai = it.aiDeep
                            const hasAiScore = ai?.totalScore != null
                            const isAiStale = Boolean(hasAiScore && ai?.stale)
                            const fallbackGradeFromScore = (score?: number | null) => {
                              if (score == null) return "-"
                              if (score >= 85) return "S"
                              if (score >= 72) return "A"
                              if (score >= 58) return "B"
                              if (score >= 45) return "C"
                              return "D"
                            }
                            const primaryGrade = hasAiScore
                              ? ai?.grade || fallbackGradeFromScore(ai?.totalScore)
                              : grade
                            const primaryScore = hasAiScore ? ai!.totalScore! : pre?.totalScore
                            const primaryGradeStyle = hasAiScore ? resolveGradeBadgeClass(primaryGrade) : gradeStyle
                            const primaryEval = hasAiScore ? ai : pre
                            const scoreDelta =
                              hasAiScore && pre?.totalScore != null
                                ? ai!.totalScore! - pre.totalScore
                                : null
                            return (
                              <td
                                className={`sticky left-9 z-10 w-[104px] min-w-[104px] overflow-hidden px-1.5 py-3 align-middle shadow-[6px_0_12px_-6px_rgba(15,23,42,0.10)] transition-colors ${
                                  isActiveDrawerRow
                                    ? "bg-blue-50 dark:bg-blue-950"
                                    : isSelected
                                    ? "bg-blue-50/95 dark:bg-blue-950/90"
                                    : "bg-white dark:bg-neutral-900 group-hover:bg-slate-50 dark:group-hover:bg-neutral-800"
                                }`}
                                onClick={(e) => {
                                  e.stopPropagation()
                                  openDrawer(it, hasAiScore || runningAi ? "ai" : "score")
                                }}
                              >
                                <Tooltip
                                  asBlock
                                  side="right"
                                  maxWidth={310}
                                  content={
                                    <div className="space-y-1">
                                      <div className="flex items-center justify-between gap-3 font-semibold text-white">
                                        <span>
                                          {hasAiScore ? "AI 深度复评" : "规则初筛"} · {primaryGrade} 级 ·{" "}
                                          {primaryScore != null ? `${primaryScore.toFixed(1)} 分` : "待评分"}
                                        </span>
                                        {primaryEval?.quadrantLabel && (
                                          <span className="rounded bg-white/15 px-1.5 py-0.5 text-[10.5px] font-medium">
                                            {primaryEval.quadrantLabel}
                                          </span>
                                        )}
                                      </div>
                                      <div className="text-[11px] text-slate-300 tabular-nums">
                                        主观 {primaryEval?.subjectiveScore != null ? primaryEval.subjectiveScore.toFixed(1) : "-"} · 客观{" "}
                                        {primaryEval?.objectiveScore != null ? primaryEval.objectiveScore.toFixed(1) : "-"} · 依据完整度{" "}
                                        {primaryEval?.scoredCount ?? 0}/{primaryEval?.totalDimensionCount ?? 10} 项
                                      </div>
                                      {hasAiScore && pre?.totalScore != null && (
                                        <div className="text-[11px] text-slate-200 tabular-nums">
                                          对照规则初筛：{grade} 级 · {pre.totalScore.toFixed(1)} 分
                                          {scoreDelta != null && Math.abs(scoreDelta) >= 0.1
                                            ? `（较初筛 ${scoreDelta > 0 ? "+" : ""}${scoreDelta.toFixed(1)} 分）`
                                            : ""}
                                        </div>
                                      )}
                                      {isAiStale && (
                                        <div className="text-[11px] text-amber-300">
                                          偏好、简历或公司背调已更新，点击查看并按需重评
                                        </div>
                                      )}
                                      {primaryEval?.recommendReasons && primaryEval.recommendReasons.length > 0 && (
                                        <div className="border-t border-white/10 pt-1 text-[11px] text-slate-200">
                                          {formatVetoReasonsForDisplay(primaryEval.recommendReasons.slice(0, 3), privacyMode).join(" · ")}
                                        </div>
                                      )}
                                      <div className="text-[10.5px] text-slate-400">
                                        {hasAiScore
                                          ? "点击查看完整 AI 深度报告与 10 维对照"
                                          : "点击查看 10 维初筛拆解；悬停下方可一键 AI 复评"}
                                      </div>
                                    </div>
                                  }
                                >
                                  <div className="rounded-lg p-1 -m-1 hover:bg-blue-500/10 transition-colors cursor-pointer">
                                    <div className="flex items-center gap-1.5">
                                      <span className={`inline-flex h-5 w-5 shrink-0 items-center justify-center rounded text-[11px] font-bold ${primaryGradeStyle}`}>
                                        {primaryGrade}
                                      </span>
                                      <span className="font-bold tabular-nums text-[14px] leading-none text-foreground">
                                        {primaryScore != null ? primaryScore.toFixed(1) : "-"}
                                      </span>
                                    </div>
                                  </div>
                                </Tooltip>

                                <div className="mt-1.5 flex items-center gap-1 min-h-[20px]">
                                  {runningAi ? (
                                    <button
                                      type="button"
                                      onClick={(e) => {
                                        e.stopPropagation()
                                        openDrawer(it, "ai")
                                      }}
                                      className="inline-flex max-w-full items-center gap-1 rounded-md border border-primary/45 bg-primary/12 hover:bg-primary/20 px-1.5 py-0.5 text-[10px] font-semibold text-primary transition-colors cursor-pointer"
                                    >
                                      <Loader2 className="h-2.5 w-2.5 shrink-0 animate-spin" />
                                      <span className="truncate">AI 复评中</span>
                                    </button>
                                  ) : hasAiScore ? (
                                    <>
                                      <button
                                        type="button"
                                        onClick={(e) => {
                                          e.stopPropagation()
                                          openDrawer(it, "ai")
                                        }}
                                        className={`inline-flex shrink-0 items-center gap-0.5 rounded px-1.5 py-0.5 text-[9.5px] leading-none font-bold transition-opacity cursor-pointer ${
                                          isAiStale
                                            ? "border border-amber-500/60 bg-amber-500/18 text-amber-800 dark:text-amber-200 hover:bg-amber-500/28"
                                            : "bg-gradient-to-r from-violet-600 to-indigo-600 text-white shadow-sm hover:opacity-90"
                                        }`}
                                      >
                                        <Sparkles className="h-2.5 w-2.5 shrink-0" />
                                        <span>{isAiStale ? "重评" : "AI"}</span>
                                      </button>
                                      {pre?.totalScore != null && (
                                        <span className="truncate text-[10px] text-muted-foreground tabular-nums">
                                          初{pre.totalScore.toFixed(0)}
                                        </span>
                                      )}
                                    </>
                                  ) : (
                                    <>
                                      <span className="text-[10px] text-muted-foreground/75 group-hover:hidden">
                                        规则初筛
                                      </span>
                                      <button
                                        type="button"
                                        disabled={queueSubmitting}
                                        onClick={(e) => {
                                          e.stopPropagation()
                                          requestQueueAiDeep([it], false)
                                        }}
                                        className="hidden group-hover:inline-flex max-w-full items-center gap-0.5 rounded-md border border-primary/45 bg-primary/10 px-1.5 py-0.5 text-[10px] leading-none font-medium text-primary hover:bg-primary/20 disabled:opacity-50 transition-colors cursor-pointer"
                                      >
                                        <Sparkles className="h-2.5 w-2.5 shrink-0" />
                                        <span className="truncate">AI 复评</span>
                                      </button>
                                    </>
                                  )}
                                </div>
                              </td>
                            )
                          })()}

                          {/* 3. 岗位 & 关键标签 */}
                          <td className="px-2.5 py-3 align-middle overflow-hidden">
                            <div className="flex items-center gap-1 min-w-0">
                              <Tooltip
                                content={
                                  <div className="space-y-0.5">
                                    <div className="font-semibold text-white">{it.jobName || "-"}</div>
                                    {pre?.vetoTriggered ? (
                                      <div className="text-rose-300 text-[11px]">
                                        触发红线：{formatVetoReasonsForDisplay(pre.vetoReasons, privacyMode).join("；")}
                                      </div>
                                    ) : roleMeta.tooltip ? (
                                      <div className="text-slate-300 text-[11px]">{roleMeta.tooltip}</div>
                                    ) : null}
                                  </div>
                                }
                              >
                                <span className="font-semibold text-sm text-foreground leading-5 truncate group-hover:text-blue-600 dark:group-hover:text-blue-400 transition-colors">
                                  {it.jobName || "-"}
                                </span>
                              </Tooltip>
                              {(() => {
                                const useFallback = Boolean(it.linkFallback && it.fallbackExternalUrl)
                                const rowHref = useFallback ? it.fallbackExternalUrl! : it.jobUrl
                                if (!rowHref) return null
                                return (
                                  <Tooltip
                                    content={
                                      useFallback
                                        ? `原岗链接已失效或已停招，在择栖专用窗口打开${platformDesc.displayName}求职进展/聊天页核对`
                                        : `在择栖专用窗口打开${platformDesc.displayName}原岗位页`
                                    }
                                    className="shrink-0"
                                  >
                                    <a
                                      href={rowHref}
                                      target="_blank"
                                      rel="noopener noreferrer"
                                      onClick={(e) => handleControlledJobLinkClick(e, rowHref, platform, true)}
                                      aria-label={useFallback ? `去${platformDesc.displayName}核对岗位状态` : `打开${platformDesc.displayName}原岗位页`}
                                      className={`inline-flex h-5 w-5 shrink-0 items-center justify-center rounded transition-all ${
                                        useFallback
                                          ? "text-amber-600 dark:text-amber-400 opacity-85 group-hover:opacity-100 hover:bg-amber-500/15"
                                          : "text-slate-400 opacity-45 group-hover:opacity-100 hover:bg-blue-500/10 hover:text-blue-600 dark:hover:text-blue-400"
                                      }`}
                                    >
                                      <ExternalLink className="h-3.5 w-3.5" />
                                    </a>
                                  </Tooltip>
                                )
                              })()}
                            </div>
                            <div className="mt-1.5 flex items-center gap-1.5 flex-wrap">
                              {selectedTrackId == null && it.bestTrackName && (() => {
                                const tc = getTrackColorStyle(it.bestTrackColor)
                                const extraTracks = (it.trackScores?.length ?? 0) > 1 ? (it.trackScores!.length - 1) : 0
                                return (
                                  <span
                                    title={
                                      it.trackScores && it.trackScores.length > 1
                                        ? it.trackScores.map((ts) => `${ts.trackName}: ${ts.preGrade ?? '-'} (${ts.preScore != null ? ts.preScore.toFixed(0) : '-'})`).join(" · ")
                                        : `最佳匹配岗位：${it.bestTrackName}`
                                    }
                                    className="inline-flex items-center gap-1 rounded-md border border-slate-200/80 dark:border-white/15 bg-slate-50 dark:bg-white/5 px-1.5 py-0.5 text-[10.5px] font-medium text-foreground/85 whitespace-nowrap"
                                  >
                                    <span className={`h-1.5 w-1.5 rounded-full shrink-0 ${tc.dot}`} />
                                    <span className="max-w-[90px] truncate">{it.bestTrackName}</span>
                                    {extraTracks > 0 && (
                                      <span className="text-[10px] text-muted-foreground">+{extraTracks}</span>
                                    )}
                                  </span>
                                )
                              })()}
                              {it.sourceType === "PLATFORM_EXPECT_FEED" && (
                                <Tooltip content={it.sourceExpectLabel ? `平台自选期望推荐流：${it.sourceExpectLabel}` : "来自平台自选期望推荐流"}>
                                  <span className="inline-flex items-center rounded-md bg-[#00BEBD]/14 px-1.5 py-0.5 text-[10.5px] font-medium text-[#008483] dark:text-[#2dd4bf] whitespace-nowrap">
                                    平台推荐
                                  </span>
                                </Tooltip>
                              )}
                              {(it.platformFavorite ?? (it.sourceType === "PLATFORM_FAVORITE")) && (
                                <Tooltip content="位于平台「收藏 / 感兴趣」列表中">
                                  <span className="inline-flex items-center gap-0.5 rounded-md bg-amber-500/15 px-1.5 py-0.5 text-[10.5px] font-medium text-amber-800 dark:text-amber-300 whitespace-nowrap">
                                    <Star className="h-2.5 w-2.5 fill-current shrink-0" />
                                    已收藏
                                  </span>
                                </Tooltip>
                              )}
                              {pre?.vetoTriggered && (
                                <span className="inline-flex items-center gap-0.5 rounded-md bg-rose-500/12 px-1.5 py-0.5 text-[10.5px] font-medium text-rose-700 dark:text-rose-300 whitespace-nowrap">
                                  <ShieldAlert className="h-3 w-3 shrink-0" />
                                  {maskVetoReasonForPrivacy((pre.vetoReasons || ["红线"])[0], privacyMode)}
                                </span>
                              )}
                              {(() => {
                                const sameRoleMatches = (it.crossPlatformMatches || []).filter((m) => m.sameRole)
                                if (sameRoleMatches.length === 0) return null
                                const deliveredMatch = sameRoleMatches.find((m) => m.deliveryStatus === "已投递")
                                const primary = deliveredMatch || sameRoleMatches[0]
                                const isPeerDelivered = Boolean(deliveredMatch)
                                return (
                                  <Tooltip
                                    content={
                                      <div className="space-y-0.5">
                                        <div className="font-semibold text-white">
                                          {isPeerDelivered ? "防重投提醒：其他平台已投递同岗" : "跨平台同岗提示"}
                                        </div>
                                        {sameRoleMatches.map((m, idx) => (
                                          <div key={idx} className="text-[11px] text-slate-200">
                                            {m.platformLabel}：{m.jobName || "-"}
                                            {m.salary ? `（${m.salary}）` : ""}
                                            {m.deliveryStatus === "已投递" ? " · 已投递" : ""}
                                          </div>
                                        ))}
                                      </div>
                                    }
                                  >
                                    <span
                                      className={`inline-flex items-center gap-0.5 rounded-md px-1.5 py-0.5 text-[10.5px] font-medium whitespace-nowrap ${
                                        isPeerDelivered
                                          ? "bg-amber-500/20 text-amber-800 dark:text-amber-200 border border-amber-500/35"
                                          : "bg-indigo-500/12 text-indigo-700 dark:text-indigo-300"
                                      }`}
                                    >
                                      {isPeerDelivered
                                        ? `${primary.platformLabel}已投同岗`
                                        : `同岗·${sameRoleMatches.map((m) => m.platformLabel).join("/")}`}
                                    </span>
                                  </Tooltip>
                                )
                              })()}
                              {platform === "soe" && (
                                <>
                                  {it.entryType === "NOTICE" && (
                                    <span className="inline-flex items-center rounded-md bg-indigo-500/14 px-1.5 py-0.5 text-[10.5px] font-medium text-indigo-700 dark:text-indigo-300 whitespace-nowrap">
                                      公告
                                    </span>
                                  )}
                                  {formatRecruitmentTypeLabel(it.recruitmentType) && (
                                    <span className="inline-flex items-center rounded-md bg-teal-500/14 px-1.5 py-0.5 text-[10.5px] font-medium text-teal-800 dark:text-teal-200 whitespace-nowrap">
                                      {formatRecruitmentTypeLabel(it.recruitmentType)}
                                    </span>
                                  )}
                                  {it.riskFlags && it.riskFlags.length > 0 && (
                                    <Tooltip content={`0-Key 用工排雷警示：检测到「${it.riskFlags.join(" / ")}」，请核对签约主体`}>
                                      <span className="inline-flex items-center gap-0.5 rounded-md bg-rose-500/15 px-1.5 py-0.5 text-[10.5px] font-semibold text-rose-700 dark:text-rose-300 whitespace-nowrap">
                                        <AlertTriangle className="h-3 w-3 shrink-0" />
                                        {it.riskFlags[0]}
                                      </span>
                                    </Tooltip>
                                  )}
                                  {it.majorRequirements && (
                                    <span className="text-[10.5px] text-muted-foreground truncate max-w-[140px]" title={`专业要求：${it.majorRequirements}`}>
                                      专业:{it.majorRequirements}
                                    </span>
                                  )}
                                </>
                              )}
                              {compactTags.map((tag, idx) => (
                                <span
                                  key={idx}
                                  className={`rounded-md px-1.5 py-0.5 text-[10.5px] leading-4 whitespace-nowrap ${
                                    tag.includes("风险") || tag.includes("偏低") || tag.includes("红线")
                                      ? "bg-amber-500/15 text-amber-800 dark:text-amber-300 font-medium"
                                      : "bg-blue-500/10 text-blue-700 dark:text-blue-300"
                                  }`}
                                >
                                  {tag}
                                </span>
                              ))}
                              {!extraCols.expDegree && (it.experience || it.degree) && (
                                <span className="text-[11px] text-muted-foreground whitespace-nowrap">
                                  {[it.experience, it.degree].filter(Boolean).join(" · ")}
                                </span>
                              )}
                            </div>
                          </td>

                          {/* 4. 薪资 */}
                          <td className="w-[98px] min-w-[94px] px-2 py-3 align-middle whitespace-nowrap overflow-hidden">
                            <Tooltip content={salaryMeta.tooltip || undefined}>
                              <div
                                className={`text-sm font-bold tabular-nums inline-flex items-center gap-0.5 ${
                                  salaryMeta.isHigh
                                    ? "text-emerald-600 dark:text-emerald-400"
                                    : salaryMeta.isLow
                                    ? "text-amber-600 dark:text-amber-400"
                                    : "text-foreground"
                                }`}
                              >
                                <span>{it.salary || "面议"}</span>
                                {salaryMeta.isTop && <span className="text-[11px] text-emerald-500">↑</span>}
                              </div>
                            </Tooltip>
                            {salaryMeta.isLow && (
                              <div className="mt-1">
                                <span className="rounded-md bg-amber-500/15 text-amber-700 dark:text-amber-300 px-1.5 py-0.5 text-[10px] font-medium">
                                  低于期望
                                </span>
                              </div>
                            )}
                          </td>

                          {/* 5. 公司 & 背景 */}
                          <td className="px-2.5 py-3 align-middle overflow-hidden">
                            <Tooltip
                              asBlock
                              content={
                                <div className="space-y-0.5">
                                  <div className="font-semibold text-white">{it.companyName || "-"}</div>
                                  {companySubParts.length > 0 && (
                                    <div className="text-slate-300 text-[11px]">{companySubParts.join(" · ")}</div>
                                  )}
                                  {companyMeta.tooltip && (
                                    <div className="text-slate-300 text-[11px]">{companyMeta.tooltip}</div>
                                  )}
                                </div>
                              }
                            >
                              <div className="min-w-0">
                                <span className="block text-sm font-medium text-foreground leading-5 truncate">
                                  {it.companyName || "-"}
                                </span>
                              </div>
                              <div className="mt-1 flex items-center gap-1.5 min-w-0 text-[11px] text-muted-foreground leading-4">
                                <span className="truncate">
                                  {platform === "soe"
                                    ? [
                                        formatCompanyTierLabel(it.companyTier) || it.companyNature,
                                        it.officialDomain,
                                        !it.officialDomain ? it.sourceSubPlatform : null,
                                      ]
                                        .filter(Boolean)
                                        .join(" · ") || "官方公开源"
                                    : companySubParts.length > 0
                                    ? companySubParts.join(" · ")
                                    : "背景待核实"}
                                </span>
                                {(it.companyActiveJobCount ?? 0) >= 2 && (
                                  <span className="rounded bg-indigo-500/10 px-1.5 py-0.2 text-[10px] font-medium text-indigo-700 dark:text-indigo-300 shrink-0 tabular-nums">
                                    {it.companyActiveJobCount}岗
                                  </span>
                                )}
                                {it.crossPlatformMatches &&
                                  it.crossPlatformMatches.length > 0 &&
                                  !it.crossPlatformMatches.some((m) => m.sameRole) && (
                                    <span className="rounded bg-teal-500/12 px-1.5 py-0.2 text-[10px] font-medium text-teal-700 dark:text-teal-300 shrink-0">
                                      同社·{it.crossPlatformMatches[0].platformLabel}
                                    </span>
                                  )}
                              </div>
                            </Tooltip>
                          </td>

                          {/* 6. 地点 / 商圈（同城默认仅展示行政区/商圈，跨城或异地时自动展示城市名） */}
                          <td className="w-[76px] min-w-[76px] px-1.5 py-3 align-middle text-center whitespace-nowrap overflow-hidden">
                            <Tooltip
                              content={
                                locationMeta.tooltip || it.companyAddress ? (
                                  <div className="space-y-0.5">
                                    {locationMeta.tooltip && <div>{locationMeta.tooltip}</div>}
                                    {it.companyAddress && (
                                      <div className="text-slate-300 text-[11px]">地址：{it.companyAddress}</div>
                                    )}
                                  </div>
                                ) : undefined
                              }
                            >
                              <div className="inline-flex flex-col items-center">
                                {(() => {
                                  const jobCity = (it.location || "").split(/[·•・/|\s,，-]+/)[0]?.trim() || ""
                                  const isNationwideHome = prefHint.homeCity === "全国" || prefHint.homeCity === "不限"
                                  const isCrossCity =
                                    Boolean(!isNationwideHome && jobCity && prefHint.homeCity && !jobCity.includes(prefHint.homeCity) && !prefHint.homeCity.includes(jobCity))
                                  const showCitySub =
                                    Boolean(it.location && it.location !== districtDisplay && (hasMultipleCitiesOnPage || isNationwideHome || isCrossCity))
                                  return (
                                    <>
                                      {locationMeta.isHigh ? (
                                        <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 px-1.5 py-0.5 text-xs font-medium max-w-[72px]">
                                          <Star className="h-3 w-3 fill-emerald-500 text-emerald-500 shrink-0" />
                                          <span className="truncate">{districtDisplay}</span>
                                        </span>
                                      ) : (
                                        <div
                                          className={`text-xs font-medium truncate max-w-[72px] mx-auto ${
                                            isCrossCity && !showCitySub
                                              ? "text-amber-600 dark:text-amber-400"
                                              : "text-foreground"
                                          }`}
                                        >
                                          {isCrossCity && !showCitySub ? `异地 · ${districtDisplay}` : districtDisplay}
                                        </div>
                                      )}
                                      {showCitySub && (
                                        <div
                                          className={`mt-0.5 text-[10.5px] truncate max-w-[72px] mx-auto ${
                                            isCrossCity ? "text-amber-600 dark:text-amber-400 font-medium" : "text-muted-foreground"
                                          }`}
                                        >
                                          {isCrossCity ? `异地 · ${jobCity}` : jobCity}
                                        </div>
                                      )}
                                    </>
                                  )
                                })()}
                                {sortBy === "distance" && platform !== "wpin" && resolvedDistanceOrigin && hasDistanceResults !== null && !loadingList && (
                                  <span className="mt-0.5 text-[10px] leading-tight text-muted-foreground">
                                    {typeof it.distanceKm === "number" ? (
                                      <>直线约 <span className="privacy-mask">{it.distanceKm.toFixed(1)} km</span></>
                                    ) : it.distanceNotApplicable ? "距离不适用" : "距离未知"}
                                  </span>
                                )}
                              </div>
                            </Tooltip>
                          </td>

                          {/* 7. 新鲜度 & HR 活跃（直接体现第 10 维 job_freshness 评分、阶段与复扫异动） */}
                          <td className="w-[110px] min-w-[110px] px-2 py-3 align-middle whitespace-nowrap overflow-hidden">
                            {(() => {
                              const fScore = freshnessMeta.score
                              const isSpecialObs =
                                isClosed ||
                                Boolean(it.userIgnored) ||
                                it.observationStatus === "IGNORED" ||
                                it.observationStatus === "UNSEEN_RECENTLY"

                              let stageLabel = it.vacancyStageLabel || freshness.label
                              let stageCls = "bg-slate-100 text-slate-700 dark:bg-white/10 dark:text-slate-300"

                              if (isSpecialObs) {
                                stageLabel = freshness.label
                                stageCls = freshness.cls
                              } else if (it.vacancyStage === "ZOMBIE_RISK" || (fScore != null && fScore < 40)) {
                                stageLabel = it.vacancyStage === "ZOMBIE_RISK" ? "疑似僵尸" : "活性偏冷"
                                stageCls = "bg-rose-500/15 text-rose-700 dark:text-rose-300 font-semibold"
                              } else if (it.vacancyStage === "LONG_ACTIVE" || (fScore != null && fScore < 65)) {
                                stageLabel = it.vacancyStage === "LONG_ACTIVE" ? "长挂待甄别" : "HR偏冷"
                                stageCls = "bg-amber-500/15 text-amber-800 dark:text-amber-300 font-semibold"
                              } else if (it.vacancyStage === "BASELINE") {
                                stageLabel = "基线追踪"
                                stageCls = "bg-indigo-500/10 text-indigo-700 dark:text-indigo-300 font-medium"
                              } else if (it.vacancyStage === "FRESH_HOT" || (fScore != null && fScore >= 85)) {
                                stageLabel = it.vacancyStageLabel || "新出热岗"
                                stageCls = "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 font-semibold"
                              } else if (it.vacancyStage === "FRESH" || (fScore != null && fScore >= 70)) {
                                stageLabel = it.vacancyStageLabel || "近期新岗"
                                stageCls = "bg-teal-500/12 text-teal-700 dark:text-teal-300 font-medium"
                              }

                              const obsShort =
                                it.observedDays != null
                                  ? `${it.observedDays}天`
                                  : (it.firstSeenAt || it.createdAt || "").slice(5, 10)

                              return (
                                <div className="flex flex-col items-start gap-1">
                                  {/* 第 1 行：新鲜度阶段 + 维度分（悬停看观测时长与详细原因） */}
                                  <div className="flex items-center gap-1 flex-wrap">
                                    <Tooltip
                                      content={
                                        <div className="space-y-0.5">
                                          <div className="font-semibold text-white">
                                            {stageLabel}
                                            {!isSpecialObs && fScore != null ? ` · ${fScore.toFixed(0)} 分` : ""}
                                            {!isSpecialObs && obsShort ? `（${obsShort}）` : ""}
                                          </div>
                                          {freshnessMeta.tooltip && <div>{freshnessMeta.tooltip}</div>}
                                          <div className="text-slate-300 text-[11px]">{freshness.tip}</div>
                                        </div>
                                      }
                                    >
                                      <button
                                        type="button"
                                        onClick={(e) => {
                                          e.stopPropagation()
                                          openDrawer(it, "score")
                                        }}
                                        className={`-ml-1 inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[10.5px] tabular-nums hover:opacity-85 transition-opacity ${stageCls}`}
                                      >
                                        <span>{stageLabel}</span>
                                        {!isSpecialObs && fScore != null && (
                                          <span className="opacity-85">· {fScore.toFixed(0)}</span>
                                        )}
                                      </button>
                                    </Tooltip>
                                    {recruitBadge && !extraCols.recruitmentStatus && (
                                      <span className={`inline-flex items-center rounded-md px-1.5 py-0.5 text-[10px] ${recruitBadge.cls}`}>
                                        {recruitBadge.label}
                                      </span>
                                    )}
                                  </div>

                                  {/* 第 2 行：央国企展示报名截止倒计时，商业平台展示 HR 活跃状态 */}
                                  {platform === "soe" ? (
                                    <div className="flex items-center gap-1 flex-wrap">
                                      {(() => {
                                        const ddl = formatDeadlineCountdown(it.deadlineAt)
                                        if (!ddl) {
                                          return (
                                            <span className="text-[10.5px] text-muted-foreground">
                                              {it.sourceSubPlatform ? it.sourceSubPlatform.slice(0, 10) : "长期有效/待核实"}
                                            </span>
                                          )
                                        }
                                        return (
                                          <Tooltip content={`官方报名截止：${ddl.dateStr}`}>
                                            <span
                                              className={`-ml-1 inline-flex items-center rounded-md px-1.5 py-0.5 text-[10.5px] font-semibold whitespace-nowrap ${
                                                ddl.expired
                                                  ? "bg-slate-200 text-slate-600 dark:bg-white/10 dark:text-slate-300"
                                                  : ddl.urgent
                                                  ? "bg-rose-500/15 text-rose-700 dark:text-rose-300"
                                                  : "bg-amber-500/12 text-amber-800 dark:text-amber-300"
                                              }`}
                                            >
                                              {ddl.label}
                                            </span>
                                          </Tooltip>
                                        )
                                      })()}
                                    </div>
                                  ) : (
                                    <div className="flex items-center gap-1 flex-wrap">
                                      <Tooltip
                                        content={
                                          <div className="space-y-0.5">
                                            <div className="font-semibold text-white">
                                              HR 状态：{it.hrActiveStatus || "未知"}
                                              {it.responseHeat === "HOT" ? " · 🔥 高活跃新放岗" : ""}
                                            </div>
                                            {(it.hrName || it.hrPosition) && (
                                              <div className="text-slate-200 text-[11px]">
                                                招聘人：{[it.hrName, it.hrPosition].filter(Boolean).join(" · ")}
                                              </div>
                                            )}
                                            {!isSpecialObs && obsShort && (
                                              <div className="text-slate-300 text-[11px]">观测记录：{obsShort}（{freshness.tip}）</div>
                                            )}
                                          </div>
                                        }
                                      >
                                        <span className="inline-flex items-center gap-1">
                                          <span className={`-ml-1 ${badgeClass("hr", it.hrActiveStatus)} !rounded-md !px-1.5`}>
                                            {it.hrActiveStatus || "未知"}
                                          </span>
                                          {it.responseHeat === "HOT" && <span className="text-[11px]">🔥</span>}
                                        </span>
                                      </Tooltip>
                                      {!extraCols.hrDetail && isDecisionMakerHr && it.hrPosition && (
                                        <Tooltip content={`业务决策人直招：${[it.hrName, it.hrPosition].filter(Boolean).join(" · ")}`}>
                                          <span className="rounded-md bg-violet-500/12 text-violet-700 dark:text-violet-300 px-1.5 py-0.5 text-[10px] font-medium truncate max-w-[100px]">
                                            直招·{it.hrPosition}
                                          </span>
                                        </Tooltip>
                                      )}
                                    </div>
                                  )}

                                  {/* 第 3 行（仅存在异动时按需显示）：近期复扫异动微标 */}
                                  {it.recentChanges && it.recentChanges.length > 0 && (() => {
                                    const uniqueChanges = Array.from(
                                      new Map(it.recentChanges.map((c) => [c.changeType, c])).values()
                                    ).slice(0, 2)
                                    return (
                                      <div className="-ml-1 flex flex-wrap items-center gap-1">
                                        {uniqueChanges.map((ch, idx) => {
                                          const pillCls =
                                            ch.changeType === "SALARY_UP" || ch.changeType === "REQ_RELAXED"
                                              ? "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300"
                                              : ch.changeType === "SALARY_DOWN" || ch.changeType === "CLOSED"
                                              ? "bg-rose-500/15 text-rose-700 dark:text-rose-300"
                                              : ch.changeType === "REOPENED" || ch.changeType === "HR_WARMED"
                                              ? "bg-sky-500/15 text-sky-700 dark:text-sky-300"
                                              : ch.changeType === "JD_UPDATED"
                                              ? "bg-violet-500/15 text-violet-700 dark:text-violet-300"
                                              : "bg-amber-500/15 text-amber-800 dark:text-amber-300"
                                          return (
                                            <Tooltip
                                              key={`${ch.changeType}-${idx}`}
                                              content={ch.summary || ch.changeLabel || ch.changeType}
                                            >
                                              <button
                                                type="button"
                                                onClick={(e) => {
                                                  e.stopPropagation()
                                                  openDrawer(it, "company")
                                                }}
                                                className={`inline-flex items-center rounded-md px-1.5 py-0.5 text-[10px] font-medium hover:opacity-85 transition-opacity ${pillCls}`}
                                              >
                                                {ch.changeLabel || ch.changeType}
                                              </button>
                                            </Tooltip>
                                          )
                                        })}
                                      </div>
                                    )
                                  })()}
                                </div>
                              )
                            })()}
                          </td>

                          {/* 8. 投递状态 & 投后跟进阶段 */}
                          <td className="w-[78px] min-w-[78px] px-1.5 py-3 align-middle text-center whitespace-nowrap overflow-hidden">
                            {it.tracker ? (() => {
                              const stageText = it.tracker.stageLabel || trackerStageLabel(it.tracker.stage, platform)
                              const resumeBadge = isChatFirstPlatform(platform)
                                ? resumeSentBadgeMeta(it.tracker.resumeSentStatus)
                                : null
                              return (
                              <Tooltip
                                content={
                                  <div className="space-y-0.5 text-left">
                                    <div className="font-semibold text-white">
                                      投后跟进：{stageText}
                                    </div>
                                    {resumeBadge && (
                                      <div>简历送达：{resumeBadge.label}</div>
                                    )}
                                    {it.tracker.interviewRound && <div>轮次：{it.tracker.interviewRound}</div>}
                                    {it.tracker.nextActionAt && <div>节点：{it.tracker.nextActionAt}</div>}
                                    {it.tracker.salaryNotes && (
                                      <div>谈薪：{privacyMode ? "已隐私隐藏" : it.tracker.salaryNotes}</div>
                                    )}
                                    <div className="text-[11px] text-slate-300 pt-0.5">
                                      {isChatFirstPlatform(platform) ? "点击编辑阶段、补标已发简历或复盘笔记" : "点击编辑投后跟进与复盘笔记"}
                                    </div>
                                  </div>
                                }
                              >
                                <button
                                  type="button"
                                  onClick={(e) => {
                                    e.stopPropagation()
                                    openDrawer(it, "ai")
                                  }}
                                  className="inline-flex flex-col items-center gap-0.5 hover:opacity-85 transition-opacity"
                                >
                                  <span
                                    className={`inline-flex items-center rounded-full border px-2 py-0.5 text-[10.5px] font-semibold whitespace-nowrap ${
                                      trackerStageMeta(it.tracker.stage).chipCls
                                    }`}
                                  >
                                    {stageText}
                                  </span>
                                  {resumeBadge && (
                                    <span
                                      className={`inline-flex items-center rounded-full border px-1.5 py-0 text-[9.5px] font-medium whitespace-nowrap ${resumeBadge.chipCls}`}
                                    >
                                      {resumeBadge.label}
                                    </span>
                                  )}
                                  {!resumeBadge && (it.tracker.interviewRound || it.tracker.nextActionAt) && (
                                    <span className="max-w-[68px] truncate text-[10px] text-muted-foreground tabular-nums">
                                      {it.tracker.interviewRound || it.tracker.nextActionAt}
                                    </span>
                                  )}
                                </button>
                              </Tooltip>
                              )
                            })() : (
                              <span className={badgeClass("delivery", it.deliveryStatus)}>
                                {it.deliveryStatus || "未投递"}
                              </span>
                            )}
                          </td>

                          {/* 可选补充列（宽度、内边距、对齐方式与表头严格 1:1 匹配） */}
                          {extraCols.expDegree && (
                            <td className="w-[108px] min-w-[108px] px-3 py-3 align-middle text-center whitespace-nowrap text-xs text-muted-foreground">
                              <div className="font-medium text-foreground/85">{it.experience || "-"}</div>
                              <div className="mt-0.5 text-[11px]">{it.degree || "-"}</div>
                            </td>
                          )}
                          {extraCols.industry && (
                            <td className="w-[120px] min-w-[120px] max-w-[140px] px-3.5 py-3 align-middle text-left text-xs text-muted-foreground">
                              <Tooltip content={it.industry || undefined} asBlock>
                                <div className="truncate">{it.industry || "-"}</div>
                              </Tooltip>
                            </td>
                          )}
                          {extraCols.hrDetail && (
                            <td className="w-[128px] min-w-[128px] max-w-[144px] px-3.5 py-3 align-middle text-left text-xs whitespace-nowrap">
                              <Tooltip
                                asBlock
                                content={
                                  it.hrName || it.hrPosition
                                    ? [it.hrName, it.hrPosition].filter(Boolean).join(" · ")
                                    : undefined
                                }
                              >
                                <div className="font-medium text-foreground truncate">{it.hrName || "-"}</div>
                                <div
                                  className={`text-[11px] mt-0.5 truncate ${isDecisionMakerHr ? "text-violet-600 dark:text-violet-400 font-medium" : "text-muted-foreground"}`}
                                >
                                  {it.hrPosition || "-"}
                                </div>
                              </Tooltip>
                            </td>
                          )}
                          {extraCols.recruitmentStatus && (
                            <td className="w-[92px] min-w-[92px] px-3 py-3 align-middle text-center whitespace-nowrap text-xs">
                              <span className={`inline-flex rounded-full px-2 py-0.5 text-[11px] ${recruitBadge ? recruitBadge.cls : "bg-slate-100 text-slate-600 dark:bg-white/10 dark:text-slate-300"}`}>
                                {it.recruitmentStatus || "招聘中"}
                              </span>
                            </td>
                          )}
                          {extraCols.firstSeen && (
                            <td className="w-[104px] min-w-[104px] px-3 py-3 align-middle text-center whitespace-nowrap text-xs tabular-nums text-muted-foreground">
                              {formatDateOnly(it.firstSeenAt || it.createdAt)}
                            </td>
                          )}
                          {extraCols.address && (
                            <td className="w-[220px] min-w-[220px] max-w-[240px] px-3.5 py-3 align-middle text-left text-xs text-muted-foreground">
                              <Tooltip content={it.companyAddress || undefined} asBlock>
                                <div className="leading-5 line-clamp-2 break-words">
                                  {it.companyAddress || "-"}
                                </div>
                              </Tooltip>
                            </td>
                          )}

                          {/* 9. 固定右侧操作列（3 按钮宽松排版，AI 深度分析统一收进「⋯」菜单与第 2 列徽章，杜绝遮挡状态列） */}
                          <td
                            className={`sticky right-0 z-10 ${actionColCls} overflow-hidden px-2 py-3 align-middle text-center whitespace-nowrap shadow-[-6px_0_12px_-6px_rgba(15,23,42,0.12)] transition-colors ${
                              isActiveDrawerRow
                                ? "bg-blue-50 dark:bg-blue-950"
                                : isSelected
                                ? "bg-blue-50/95 dark:bg-blue-950/90"
                                : "bg-white dark:bg-neutral-900 group-hover:bg-slate-50 dark:group-hover:bg-neutral-800"
                            }`}
                            onClick={(e) => e.stopPropagation()}
                          >
                            <div className="inline-flex items-center justify-center gap-1">
                              {platform === "soe" || platformDesc.deliveryMode === "EXTERNAL_LINK_ONLY" || !platformDesc.supportsSingleDeliver ? (
                                <>
                                  {it.jobUrl ? (
                                    <Tooltip content={platform === "soe" ? undefined : platformDesc.externalLinkFallbackLabel}>
                                      <Button
                                        asChild
                                        size="sm"
                                        variant={isDelivered ? "outline" : "default"}
                                        className={`h-7 px-2 justify-center text-xs ${
                                          isDelivered
                                            ? "text-muted-foreground border-slate-200/90 dark:border-white/15 bg-slate-50 dark:bg-white/5"
                                            : "bg-primary hover:bg-primary/90 text-primary-foreground border-0"
                                        }`}
                                      >
                                        <a
                                          href={it.jobUrl}
                                          target="_blank"
                                          rel="noopener noreferrer"
                                          onClick={(e) => handleControlledJobLinkClick(e, it.jobUrl, platform, true)}
                                        >
                                          {platform === "soe"
                                            ? it.entryType === "NOTICE"
                                              ? "看公告"
                                              : "去网申"
                                            : "去原页"}
                                        </a>
                                      </Button>
                                    </Tooltip>
                                  ) : (
                                    <Button
                                      type="button"
                                      size="sm"
                                      variant="outline"
                                      onClick={() => openDrawer(it, "jd")}
                                      className="h-7 px-2 text-xs"
                                    >
                                      看详情
                                    </Button>
                                  )}
                                  {!isDelivered && !isClosed && (
                                    <Tooltip
                                      content={
                                        platform === "soe"
                                          ? "标记为已网申，自动加入「面试与 Offer」追踪漏斗"
                                          : `已在${platformDesc.shortLabel}原页投递？手动标记已投递并加入「面试与 Offer」追踪漏斗`
                                      }
                                    >
                                      <button
                                        type="button"
                                        disabled={deliveringId !== null}
                                        onClick={() => void handleMarkDeliveredManual(it)}
                                        aria-label={platform === "soe" ? "标记已网申" : "标记已投递"}
                                        className="inline-flex h-7 w-7 items-center justify-center rounded-md border border-emerald-500/40 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-500/20 transition-colors"
                                      >
                                        {deliveringId === it.id ? (
                                          <Loader2 className="h-3.5 w-3.5 animate-spin" />
                                        ) : (
                                          <Check className="h-3.5 w-3.5" />
                                        )}
                                      </button>
                                    </Tooltip>
                                  )}
                                </>
                              ) : (
                                <Button
                                  type="button"
                                  size="sm"
                                  variant={isDelivered ? "outline" : "default"}
                                  disabled={isDelivered || isClosed || deliveringId !== null || isBgJobSending(platform, it.id)}
                                  onClick={() => handleDeliverSingle(it)}
                                  className={`h-7 w-[68px] px-0 justify-center text-xs ${
                                    isDelivered
                                      ? "text-muted-foreground border-slate-200/90 dark:border-white/15 bg-slate-50 dark:bg-white/5"
                                      : "bg-primary hover:bg-primary/90 text-primary-foreground border-0"
                                  }`}
                                >
                                  {deliveringJob(it.id) ? "..." : isDelivered ? "已投" : platformDesc.deliverActionLabel}
                                </Button>
                              )}

                              <Tooltip content={it.starred ? "已关注，点击取消星标" : "星标关注此岗位，统一汇入探索寻岗「我关注的岗位」"}>
                                <button
                                  type="button"
                                  disabled={starringJobId === it.id}
                                  aria-label={it.starred ? "取消关注岗位" : "星标关注岗位"}
                                  onClick={(e) => {
                                    e.stopPropagation()
                                    void handleToggleStarJob(it)
                                  }}
                                  className={`inline-flex h-7 w-7 items-center justify-center rounded-md border transition-colors ${
                                    it.starred
                                      ? "border-amber-400/60 bg-amber-500/15 text-amber-600 dark:text-amber-300 hover:bg-amber-500/25"
                                      : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:border-amber-400/60 hover:text-amber-600"
                                  }`}
                                >
                                  <Star className={`h-3.5 w-3.5 ${it.starred ? "fill-amber-500 text-amber-500" : ""}`} />
                                </button>
                              </Tooltip>

                              <button
                                type="button"
                                aria-label="更多岗位操作"
                                onClick={(e) => {
                                  const rect = (e.currentTarget as HTMLButtonElement).getBoundingClientRect()
                                  setRowMenu((prev) =>
                                    prev?.job.id === it.id
                                      ? null
                                      : {
                                          job: it,
                                          top: rect.bottom + 6,
                                          above: rect.top - 6,
                                          right: Math.max(12, window.innerWidth - rect.right),
                                        }
                                  )
                                }}
                                className="inline-flex h-7 w-7 items-center justify-center rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground hover:border-slate-300 transition-colors"
                              >
                                <MoreHorizontal className="h-3.5 w-3.5" />
                              </button>
                            </div>
                          </td>
                        </tr>
                      )
                    })
                  )}
                </tbody>
              </table>
            </div>
              )
            })()}

            {/* 分页条 */}
            <div className="mt-4 flex flex-wrap items-center gap-3">
              <Button variant="outline" size="sm" onClick={() => loadList(Math.max(1, page - 1), size)} disabled={loadingList || page <= 1}>
                上一页
              </Button>
              <div className="text-xs sm:text-sm tabular-nums">
                第 {page} / {Math.max(1, Math.ceil(total / size))} 页
              </div>
              <Button variant="outline" size="sm" onClick={() => loadList(page + 1, size)} disabled={loadingList || page >= Math.ceil(total / size)}>
                下一页
              </Button>
              <div className="flex items-center gap-2 ml-2">
                <Label className="text-xs text-muted-foreground">跳至</Label>
                <Input
                  type="number"
                  value={inputPage}
                  onChange={(e) => setInputPage(e.target.value)}
                  onKeyDown={(e) => {
                    if (isImeSafeEnter(e)) {
                      const toPage = Math.max(1, Number(inputPage) || 1)
                      loadList(toPage, size)
                    }
                  }}
                  className="h-8 w-16 text-xs"
                />
                <Label className="text-xs text-muted-foreground">每页</Label>
                <Select
                  value={String(inputSize)}
                  onChange={(e) => {
                    const v = Number(e.target.value)
                    setInputSize(v)
                    loadList(1, Math.max(1, v))
                  }}
                  className="h-8 w-24 text-xs"
                >
                  <option value="20">20 条</option>
                  <option value="50">50 条</option>
                  <option value="100">100 条</option>
                  <option value="200">200 条</option>
                </Select>
              </div>
              <div className="ml-auto text-xs text-muted-foreground tabular-nums">共 {total} 条</div>
            </div>
          </CardContent>
        </Card>
      )}

      {/* Portal：列设置弹层（自动记忆到 localStorage） */}
      {showColMenu && colMenuPos && typeof document !== "undefined" &&
        createPortal(
          <div
            ref={colPopoverRef}
            style={{ top: `${colMenuPos.top}px`, right: `${colMenuPos.right}px` }}
            className="fixed z-[9999] w-52 max-h-[calc(100dvh-20px)] overflow-y-auto overscroll-contain origin-top-right rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-neutral-900 shadow-2xl p-2.5 space-y-1 text-xs animate-in fade-in zoom-in-95 duration-150"
          >
            <div className="font-semibold text-muted-foreground px-1 pb-1.5 mb-0.5 border-b border-slate-100 dark:border-white/10">
              按需展开补充列（自动记忆）
            </div>
            {(
              [
                { key: "expDegree", label: "独立「经验 / 学历」列" },
                { key: "industry", label: "独立「行业」列" },
                { key: "hrDetail", label: "独立「HR 姓名 / 职位」列" },
                { key: "recruitmentStatus", label: "独立「招聘状态」列" },
                { key: "firstSeen", label: "「首次发现日期」列" },
                { key: "address", label: "「详细办公地址」列" },
              ] as const
            ).map((opt) => (
              <label
                key={opt.key}
                className="flex items-center gap-2 rounded-lg px-1.5 py-1 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer"
              >
                <input
                  type="checkbox"
                  checked={extraCols[opt.key]}
                  onChange={(e) => updateExtraCol(opt.key, e.target.checked)}
                  className="h-3.5 w-3.5 accent-blue-600"
                />
                <span>{opt.label}</span>
              </label>
            ))}
          </div>,
          document.body
        )}

      {/* Portal：分体「同步 ▾」下拉菜单（一键串行或单项同步） */}
      {showSyncMenu && syncMenuPos && typeof document !== "undefined" &&
        createPortal(
          <div
            ref={syncPopoverRef}
            role="menu"
            style={{ top: `${syncMenuPos.top}px`, right: `${syncMenuPos.right}px` }}
            className="fixed z-[9999] w-60 max-h-[calc(100dvh-20px)] overflow-y-auto overscroll-contain origin-top-right rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-neutral-900 shadow-2xl p-1.5 text-xs animate-in fade-in zoom-in-95 duration-150"
          >
            <button
              type="button"
              role="menuitem"
              disabled={syncingAll || syncingDeliveryStatus || syncingFavorites || loadingList}
              onClick={() => {
                setShowSyncMenu(false)
                void handleSyncAll()
              }}
              className="flex w-full items-start gap-2 rounded-lg px-2 py-1.5 text-left hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-50 cursor-pointer"
            >
              <BiRefresh className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" />
              <span className="min-w-0">
                <span className="block font-medium text-foreground">一键同步（已投 + 收藏）</span>
                <span className="block text-[11px] text-muted-foreground">
                  串行同步 {platformDesc.shortLabel} 投递进展与收藏夹
                </span>
              </span>
            </button>
            <div className="my-1 border-t border-slate-100 dark:border-white/10" />
            <div className="px-2 py-1 text-[11px] font-semibold text-muted-foreground">
              单项同步
            </div>
            <button
              type="button"
              role="menuitem"
              disabled={syncingAll || syncingDeliveryStatus || syncingFavorites || loadingList}
              onClick={() => {
                setShowSyncMenu(false)
                void handleSyncPlatformDeliveryStatus()
              }}
              className="flex w-full items-start gap-2 rounded-lg px-2 py-1.5 text-left hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-50 cursor-pointer"
            >
              <BiRefresh className="mt-0.5 h-3.5 w-3.5 shrink-0 text-muted-foreground" />
              <span className="min-w-0">
                <span className="block font-medium text-foreground">仅同步已投 / 沟通进展</span>
                <span className="block text-[11px] text-muted-foreground">
                  0 详情点击，回写原页手动投递与面试动态
                </span>
              </span>
            </button>
            {platformDesc.requiresLogin && (
              <button
                type="button"
                role="menuitem"
                disabled={syncingAll || syncingDeliveryStatus || syncingFavorites || loadingList}
                onClick={() => {
                  setShowSyncMenu(false)
                  void handleSyncFavorites()
                }}
                title={`只读同步你在 ${platformDesc.displayName} 手机 App / 网页收藏（感兴趣）的岗位并入库打分；老岗 0 点击打标，单次最多补抓 30 条缺 JD 收藏岗（含每日独立保底额度）`}
                className="flex w-full items-start gap-2 rounded-lg px-2 py-1.5 text-left hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-50 cursor-pointer"
              >
                <Star className="mt-0.5 h-3.5 w-3.5 shrink-0 text-amber-500" />
                <span className="min-w-0">
                  <span className="block font-medium text-foreground">仅同步平台收藏</span>
                  <span className="block text-[11px] text-muted-foreground">
                    拉取收藏夹岗位入库，缺 JD 最多补抓 30 条
                  </span>
                </span>
              </button>
            )}
          </div>,
          document.body
        )}

      {/* Portal：推荐清单「更多工具」低频维护弹层（按使用频次收纳） */}
      {showHeaderToolsMenu && headerToolsMenuPos && typeof document !== "undefined" &&
        createPortal(
          <div
            ref={headerToolsPopoverRef}
            role="menu"
            style={{ top: `${headerToolsMenuPos.top}px`, right: `${headerToolsMenuPos.right}px` }}
            className="fixed z-[9999] w-60 max-h-[calc(100dvh-20px)] overflow-y-auto overscroll-contain origin-top-right rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-neutral-900 shadow-2xl p-1.5 text-xs animate-in fade-in zoom-in-95 duration-150"
          >
            <div className="px-2 py-1 text-[11px] font-semibold text-muted-foreground">
              维护与评分
            </div>
            <button
              type="button"
              role="menuitem"
              onClick={() => {
                setShowHeaderToolsMenu(false)
                setCleanupModal({
                  tab: verifyRunSnapshot?.state === "RUNNING" ? "monitor" : "verify",
                })
              }}
              className="flex w-full items-start gap-2 rounded-lg px-2 py-1.5 text-left hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer"
            >
              {verifyRunSnapshot?.state === "RUNNING" ? (
                <Loader2 className="mt-0.5 h-3.5 w-3.5 shrink-0 animate-spin text-teal-600 dark:text-teal-300" />
              ) : (
                <Radar className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" />
              )}
              <span className="min-w-0">
                <span className="block font-medium text-foreground">
                  {verifyRunSnapshot?.state === "RUNNING"
                    ? `核验中 (${verifyRunSnapshot.processed}/${verifyRunSnapshot.total}) · 查看进度`
                    : "清理 / 核验下架岗"}
                </span>
                <span className="block text-[11px] text-muted-foreground">
                  查原页确认停招，或本地软收起久未见岗
                </span>
              </span>
            </button>
            <button
              type="button"
              role="menuitem"
              disabled={rescoring || loadingList}
              onClick={() => {
                setShowHeaderToolsMenu(false)
                void handleRecalculatePreScreen()
              }}
              className="flex w-full items-start gap-2 rounded-lg px-2 py-1.5 text-left hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-50 cursor-pointer"
            >
              <BiRefresh className={`mt-0.5 h-3.5 w-3.5 shrink-0 text-muted-foreground ${rescoring ? "animate-spin" : ""}`} />
              <span className="min-w-0">
                <span className="block font-medium text-foreground">
                  {rescoring ? "重算评分中…" : "重算全部评分"}
                </span>
                <span className="block text-[11px] text-muted-foreground">
                  按最新求职意向刷新列表规则分
                </span>
              </span>
            </button>

            <div className="my-1 border-t border-slate-100 dark:border-white/10" />
            <div className="px-2 py-1 text-[11px] font-semibold text-muted-foreground">
              配置与导出
            </div>
            <Link
              href="/preferences"
              role="menuitem"
              onClick={() => setShowHeaderToolsMenu(false)}
              className="flex w-full items-start gap-2 rounded-lg px-2 py-1.5 text-left hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer"
            >
              <BiSlider className="mt-0.5 h-3.5 w-3.5 shrink-0 text-muted-foreground" />
              <span className="min-w-0">
                <span className="block font-medium text-foreground">偏好与权重设置</span>
                <span className="block text-[11px] text-muted-foreground">
                  调整薪资、通勤、技能与红线权重
                </span>
              </span>
            </Link>
            <button
              type="button"
              role="menuitem"
              disabled={exporting || loadingList}
              onClick={() => {
                setShowHeaderToolsMenu(false)
                void exportCSV()
              }}
              className="flex w-full items-start gap-2 rounded-lg px-2 py-1.5 text-left hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-50 cursor-pointer"
            >
              <BiDownload className="mt-0.5 h-3.5 w-3.5 shrink-0 text-muted-foreground" />
              <span className="min-w-0">
                <span className="block font-medium text-foreground">
                  {exporting ? "导出 CSV 中…" : "导出 CSV 表格"}
                </span>
                <span className="block text-[11px] text-muted-foreground">
                  保存当前筛选结果为本地表格文件
                </span>
              </span>
            </button>
          </div>,
          document.body
        )}

      {/* Portal：「更多状态」低频筛选浮层 */}
      {showMoreQuickMenu && moreQuickMenuPos && typeof document !== "undefined" &&
        createPortal(
          <div
            ref={moreQuickPopoverRef}
            style={{ top: `${moreQuickMenuPos.top}px`, right: `${moreQuickMenuPos.right}px` }}
            className="fixed z-[9999] w-52 max-h-[calc(100dvh-20px)] overflow-y-auto overscroll-contain origin-top-right rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-neutral-900 shadow-2xl p-2 text-xs space-y-1 animate-in fade-in zoom-in-95 duration-150"
          >
            <div className="px-2 py-1 text-[11px] font-semibold text-muted-foreground border-b border-slate-100 dark:border-white/10">
              更多状态筛选
            </div>
            <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
              <input
                type="checkbox"
                checked={aiAnalyzedOnly}
                onChange={() => setAiAnalyzedOnly((v) => !v)}
                className="h-3.5 w-3.5 accent-violet-600"
              />
              <span>仅看已 AI 研判{aiDeepCount > 0 ? ` (${aiDeepCount})` : ""}</span>
            </label>
            <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
              <input
                type="checkbox"
                checked={hideVetoed}
                onChange={() => setHideVetoed((v) => !v)}
                className="h-3.5 w-3.5 accent-rose-600"
              />
              <span>隐藏红线岗位 (D)</span>
            </label>
            {hasHrActiveStatus && (
              <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
                <input
                  type="checkbox"
                  checked={activeHrOnly}
                  onChange={() => setActiveHrOnly((v) => !v)}
                  className="h-3.5 w-3.5 accent-emerald-600"
                />
                <span>仅活跃 HR</span>
              </label>
            )}
            <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
              <input
                type="checkbox"
                checked={freshOnly}
                onChange={() => setFreshOnly((v) => !v)}
                className="h-3.5 w-3.5 accent-teal-600"
              />
              <span>增量新岗（近 7 天新发现）</span>
            </label>
            <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
              <input
                type="checkbox"
                checked={changedOnly}
                onChange={() => setChangedOnly((v) => !v)}
                className="h-3.5 w-3.5 accent-violet-600"
              />
              <span>有条件异动</span>
            </label>
            {platform === "soe" && (
              <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
                <input
                  type="checkbox"
                  checked={soeUnexpiredOnly}
                  onChange={() => setSoeUnexpiredOnly((v) => !v)}
                  className="h-3.5 w-3.5 accent-amber-600"
                />
                <span>只看未截止</span>
              </label>
            )}
            {trackedCount === 0 && trackerFilter !== "TRACKED" && (
              <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
                <input
                  type="checkbox"
                  checked={false}
                  onChange={() => {
                    toggleTrackerFilter("TRACKED")
                    setShowMoreQuickMenu(false)
                  }}
                  className="h-3.5 w-3.5 accent-sky-600"
                />
                <span>跟进中 (0)</span>
              </label>
            )}
            {interviewingCount === 0 && trackerFilter !== "INTERVIEW" && (
              <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
                <input
                  type="checkbox"
                  checked={false}
                  onChange={() => {
                    toggleTrackerFilter("INTERVIEW")
                    setShowMoreQuickMenu(false)
                  }}
                  className="h-3.5 w-3.5 accent-indigo-600"
                />
                <span>待面试 (0)</span>
              </label>
            )}
            {isChatFirstPlatform(platform) && (
              <div className="mt-1 pt-1 border-t border-slate-100 dark:border-white/10 space-y-0.5">
                <div className="px-2 py-0.5 text-[10.5px] font-medium text-muted-foreground">简历送达状态</div>
                {(
                  [
                    {
                      key: "RESUME_NOT_SENT",
                      label: `未发简历/待标 (${resumeNotSentCount})`,
                      accent: "accent-amber-600",
                      title: "仅按简历送达状态筛选（尚未发简历或未标注的在途跟进岗）；岗位阶段仍可能是已打招呼或已沟通",
                    },
                    {
                      key: "RESUME_UNCONFIRMED",
                      label: `图简待核对 (${resumeUnconfirmedCount})`,
                      accent: "accent-orange-600",
                      title: "图片简历已尝试上传但未观察到回执的在途岗位",
                    },
                    {
                      key: "RESUME_IMAGE_SENT",
                      label: `含图简 (${resumeImageSentCount})`,
                      accent: "accent-teal-600",
                      title: "已确认附带图片简历的在途岗位",
                    },
                    {
                      key: "RESUME_SENT",
                      label: `已发简历 (${resumeSentCount})`,
                      accent: "accent-emerald-600",
                      title: "已发送完整简历的在途岗位",
                    },
                  ] as const
                ).map((opt) => (
                  <label
                    key={opt.key}
                    title={opt.title}
                    className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer"
                  >
                    <input
                      type="checkbox"
                      checked={trackerFilter === opt.key}
                      onChange={() => {
                        toggleTrackerFilter(opt.key)
                        setShowMoreQuickMenu(false)
                      }}
                      className={`h-3.5 w-3.5 ${opt.accent}`}
                    />
                    <span>{opt.label}</span>
                  </label>
                ))}
              </div>
            )}
          </div>,
          document.body
        )}

      {/* Portal：单行「⋯」操作菜单（绝不被表格容器裁切） */}
      {rowMenu && typeof document !== "undefined" &&
        createPortal(
          <div
            ref={rowMenuRef}
            style={{ top: rowMenu.top, right: rowMenu.right }}
            className="fixed z-[9999] max-h-[calc(100dvh-16px)] overflow-y-auto overscroll-contain w-44 origin-top-right rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-neutral-900 shadow-2xl p-1.5 text-xs space-y-0.5 animate-in fade-in zoom-in-95 duration-150"
          >
            <button
              type="button"
              onClick={() => {
                openDrawer(rowMenu.job, "jd")
                setRowMenu(null)
              }}
              className="w-full text-left rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10"
            >
              核对完整招聘 JD
            </button>
            <button
              type="button"
              onClick={() => {
                openDrawer(rowMenu.job, "score")
                setRowMenu(null)
              }}
              className="w-full text-left rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10"
            >
              查看 10 维评分拆解
            </button>
            <button
              type="button"
              onClick={() => {
                const target = rowMenu.job
                setRowMenu(null)
                if (target.aiDeep?.totalScore != null || getActiveAiTask(target)) {
                  openDrawer(target, "ai")
                } else {
                  requestQueueAiDeep([target], false)
                }
              }}
              className="w-full text-left rounded-lg px-2.5 py-1.5 text-violet-700 dark:text-violet-300 hover:bg-violet-500/10"
            >
              {getActiveAiTask(rowMenu.job)
                ? "查看 AI 分析进度"
                : rowMenu.job.aiDeep?.totalScore != null
                ? "查看 AI 深度报告"
                : "运行 AI 深度分析"}
            </button>
            {(() => {
              const useFallback = Boolean(rowMenu.job.linkFallback && rowMenu.job.fallbackExternalUrl)
              const menuHref = useFallback ? rowMenu.job.fallbackExternalUrl! : rowMenu.job.jobUrl
              if (!menuHref) return null
              return (
                <a
                  href={menuHref}
                  target="_blank"
                  rel="noopener noreferrer"
                  onClick={(e) => {
                    handleControlledJobLinkClick(e, menuHref, platform)
                    setRowMenu(null)
                  }}
                  className={`flex items-center justify-between w-full rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 ${
                    useFallback ? "text-amber-700 dark:text-amber-300" : "text-blue-600 dark:text-blue-400"
                  }`}
                >
                  <span>{useFallback ? `去 ${platformDesc.shortLabel} 核对岗位状态` : `打开 ${platformDesc.shortLabel} 原页`}</span>
                  <ExternalLink className="h-3 w-3" />
                </a>
              )
            })()}
            {!(rowMenu.job.deliveryStatus || "").includes("已投递") &&
              !(rowMenu.job.deliveryStatus || "").includes("已发送") &&
              !(rowMenu.job.deliveryStatus || "").includes("已沟通") &&
              !(rowMenu.job.deliveryStatus || "").includes("已网申") &&
              !(rowMenu.job.platformClosed || rowMenu.job.observationStatus === "CLOSED_CONFIRMED") && (
                <button
                  type="button"
                  disabled={deliveringId != null}
                  onClick={() => {
                    const target = rowMenu.job
                    setRowMenu(null)
                    void handleMarkDeliveredManual(target)
                  }}
                  className="w-full text-left rounded-lg px-2.5 py-1.5 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-500/10"
                >
                  {platform === "soe"
                    ? "标记已网申（手动投完同步）"
                    : isChatFirstPlatform(platform)
                    ? "标记已打招呼（手动聊完同步）"
                    : "标记已投递（手动投完同步）"}
                </button>
              )}
            {(rowMenu.job.deliveryStatus || "").includes("已投递") && (
              <button
                type="button"
                disabled={deliveringId != null}
                onClick={() => {
                  const target = rowMenu.job
                  setRowMenu(null)
                  void handleUnmarkDeliveredManual(target)
                }}
                className="w-full text-left rounded-lg px-2.5 py-1.5 text-amber-700 dark:text-amber-300 hover:bg-amber-500/10"
              >
                {platform === "soe"
                  ? "撤销已网申（恢复未投递）"
                  : isChatFirstPlatform(platform)
                  ? "撤销已打招呼（恢复未投递）"
                  : "撤销已投递（恢复未投递）"}
              </button>
            )}
            {isChatFirstPlatform(platform) &&
              rowMenu.job.tracker &&
              (rowMenu.job.tracker.resumeSentStatus || "").toUpperCase() !== "RESUME_SENT" && (
                <button
                  type="button"
                  disabled={deliveringId != null}
                  onClick={async () => {
                    const target = rowMenu.job
                    setRowMenu(null)
                    try {
                      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${target.id}/tracker?allowResurrect=false`, {
                        method: "PUT",
                        headers: { "Content-Type": "application/json" },
                        body: JSON.stringify({ resumeSentStatus: "RESUME_SENT" }),
                      })
                      const data = await res.json().catch(() => ({}))
                      if (res.ok && data.success) {
                        setActionNotice({ success: true, text: "已标记为「已发简历」" })
                        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
                        if (externalDrawerJob && externalDrawerJob.id === target.id) {
                          handleOpenJobDetailById(target.id)
                        }
                        onDataMutated?.()
                      } else {
                        setActionNotice({ success: false, text: data.message || "标记已发简历失败" })
                      }
                    } catch {
                      setActionNotice({ success: false, text: "标记已发简历失败，请检查后端连接" })
                    }
                  }}
                  className="w-full text-left rounded-lg px-2.5 py-1.5 text-teal-700 dark:text-teal-300 hover:bg-teal-500/10"
                >
                  标记已发简历（聊天补发后同步）
                </button>
              )}
            <div className="my-1 border-t border-slate-100 dark:border-white/10" />
            {rowMenu.job.userArchived ? (
              <button
                type="button"
                disabled={updatingObsId === rowMenu.job.id}
                onClick={() => {
                  const target = rowMenu.job
                  setRowMenu(null)
                  handleMarkJobClosed(target)
                }}
                className="w-full text-left rounded-lg px-2.5 py-1.5 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-500/10"
              >
                {rowMenu.job.staleArchived ? "恢复到推荐池（取消收起）" : "取消手动归档（恢复在招）"}
              </button>
            ) : !(rowMenu.job.platformClosed || rowMenu.job.observationStatus === "CLOSED_CONFIRMED") ? (
              <>
                <button
                  type="button"
                  disabled={updatingObsId === rowMenu.job.id}
                  onClick={() => {
                    const target = rowMenu.job
                    setRowMenu(null)
                    handleToggleIgnoreJob(target)
                  }}
                  className="w-full text-left rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10"
                >
                  {rowMenu.job.userIgnored || rowMenu.job.observationStatus === "IGNORED" ? "恢复到推荐池" : "忽略此岗位"}
                </button>
                <button
                  type="button"
                  disabled={updatingObsId === rowMenu.job.id}
                  onClick={() => {
                    const target = rowMenu.job
                    setRowMenu(null)
                    handleMarkJobClosed(target)
                  }}
                  className="w-full text-left rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 text-muted-foreground hover:text-foreground"
                >
                  标记已停招归档
                </button>
              </>
            ) : null}
            {rowMenu.job.companyName && (
              <button
                type="button"
                disabled={blacklistingCompany === rowMenu.job.companyName}
                onClick={() => {
                  const company = rowMenu.job.companyName
                  setRowMenu(null)
                  handleQuickBlacklistCompany(company)
                }}
                className="w-full text-left rounded-lg px-2.5 py-1.5 text-rose-600 dark:text-rose-400 hover:bg-rose-50 dark:hover:bg-rose-950/30"
              >
                拉黑该公司
              </button>
            )}
          </div>,
          document.body
        )}

      {/* 右侧滑出岗位详情核对抽屉（JD 高亮核对 + 10 维评分拆解 + 公司与异动档案 + ↑↓ 键切换） */}
      <BossJobDetailDrawer
        platform={platform}
        job={drawerJob}
        selectedTrackId={selectedTrackId}
        activeTab={drawerTab}
        onTabChange={setDrawerTab}
        currentIndex={drawerIndex}
        totalOnPage={items.length}
        onPrev={() => {
          if (drawerIndex > 0) handleOpenJobDetailById(items[drawerIndex - 1].id)
        }}
        onNext={() => {
          if (drawerIndex >= 0 && drawerIndex < items.length - 1) handleOpenJobDetailById(items[drawerIndex + 1].id)
        }}
        onClose={() => {
          detailRequestRef.current++
          setDrawerJobId(null)
          setExternalDrawerJob(null)
          setOriginalJdError(null)
          setAutoFetchSkipHint(null)
        }}
        prefHint={prefHint}
        deliveringId={drawerJob && deliveringJob(drawerJob.id) ? drawerJob.id : deliveringId}
        updatingObsId={updatingObsId}
        blacklistingCompany={blacklistingCompany}
        onDeliver={platformDesc.supportsSingleDeliver ? handleDeliverSingle : undefined}
        onMarkDelivered={(target) => void handleMarkDeliveredManual(target)}
        onUnmarkDelivered={(target) => void handleUnmarkDeliveredManual(target)}
        originalJobUrl={
          drawerJob
            ? drawerJob.linkFallback && drawerJob.fallbackExternalUrl
              ? drawerJob.fallbackExternalUrl
              : drawerJob.jobUrl
            : undefined
        }
        originalJobUrlFallback={Boolean(drawerJob?.linkFallback)}
        fetchingOriginalJd={drawerJob != null && fetchingOriginalJdId === drawerJob.id}
        originalJdError={
          originalJdError && drawerJob && originalJdError.jobId === drawerJob.id && originalJdError.platform === platform
            ? originalJdError.text
            : null
        }
        autoFetchSkipHint={
          autoFetchSkipHint && drawerJob && autoFetchSkipHint.jobId === drawerJob.id && autoFetchSkipHint.platform === platform
            ? autoFetchSkipHint.text
            : null
        }
        onFetchOriginalJd={drawerJob && platform !== "soe" ? () => void handleFetchOriginalJd(drawerJob) : undefined}
        onToggleStar={(target, next) => handleToggleStarJob(target, next)}
        onToggleIgnore={handleToggleIgnoreJob}
        onMarkClosed={handleMarkJobClosed}
        onBlacklistCompany={handleQuickBlacklistCompany}
        onQueueAiDeep={handleQueueAiDeep}
        aiTaskForTrack={(trackId) => drawerJob ? getActiveAiTask(drawerJob, trackId) : null}
        aiReportRefreshKey={aiReportRefreshKey}
        onReportNotice={setActionNotice}
        onTrackerChanged={handleTrackerChanged}
        onCompanyNotesChanged={onDataMutated}
        onSoeJobsImported={() => {
          void loadList(1, latestViewRef.current.size, latestViewRef.current.filters)
          onDataMutated?.()
        }}
      />

      {/* 手动打招呼发送前确认框（Boss 所见即所发，杜绝盲发） */}
      <BossGreetingConfirmModal
        job={greetingModalJob}
        trackId={greetingModalTrackId}
        initialGreeting={greetingModalDraft}
        sending={greetingModalJob != null && deliveringId === greetingModalJob.id}
        onClose={() => setGreetingModalJob(null)}
        onConfirm={(target, options) => executeDeliverSingle(target, options)}
      />

      {/* 非 Boss 平台单岗投递二次确认框 */}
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
        onConfirm={(target) => void executePlatformSingleDeliver(target)}
        onMarkDelivered={(target) => void handleMarkDeliveredManual(target)}
      />

      {/* 清理与核验下架岗位弹窗（模式 A 实测原页核验 + 模式 B 本地软收起，全 6 平台共享） */}
      <StaleJobCleanupModal
        open={cleanupModal != null}
        platform={platform}
        initialTab={cleanupModal?.tab ?? "verify"}
        selectedTrackId={selectedTrackId}
        selectedTrackName={activeTrackName}
        currentObservationFilter={observationFilter}
        selectedJobsForVerify={cleanupModal?.selectedJobs ?? []}
        activeVerifySnapshot={verifyRunSnapshot}
        verifyStatusDelayed={verifyStatusDelayed}
        onSwitchToDefaultPool={() => setObservationFilter("DEFAULT")}
        onOpenConfig={onOpenConfig}
        onVerifyStarted={(snap) => {
          prevVerifyProgressRef.current = {
            runId: snap.runId,
            processed: snap.processed,
            state: snap.state,
          }
          setDismissedVerifyRunId(null)
          writeDismissedBannerRunId("verify-status", platform, null)
          setVerifyRunSnapshot(snap)
          if (snap.state !== "RUNNING") {
            if (showJobs) void loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
            if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
            onDataMutated?.()
          }
        }}
        onVerifyStopRequested={handleStopVerifyStatus}
        onFoldCompleted={({ affectedCount, affectedIds, previousStates, message }) => {
          setActionNotice({
            success: affectedCount > 0,
            text: message,
            undoIds: affectedIds.length > 0 ? affectedIds : undefined,
            undoStates: previousStates && previousStates.length > 0 ? previousStates : undefined,
            undoLabel: "撤销本次收起",
          })
          if (affectedCount > 0) {
            if (showJobs) void loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
            if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
            onDataMutated?.()
          }
        }}
        onClose={() => setCleanupModal(null)}
      />
      {/* 商业 4 平台受控小批量确认投递弹窗（后端异步串行 · 每条 1-2s · 支持转入后台运行 · 自动熔断） */}
      {platformDesc.supportsSingleDeliver && (
        <BatchDeliverModal
          open={batchDeliverModal != null}
          mode={batchDeliverModal?.mode ?? "review"}
          platform={platform}
          jobs={batchDeliverModal?.jobs ?? []}
          selectedTrackId={selectedTrackId}
          configuredMaxCount={manualBatchDeliverLimit}
          activeSnapshot={batchRunSnapshot}
          statusDelayed={batchStatusDelayed}
          onOpenConfig={onOpenConfig}
          onVerifySelectedJobs={(jobsToVerify) => {
            setBatchDeliverModal(null)
            setCleanupModal({ tab: "verify", selectedJobs: jobsToVerify })
          }}
          onStarted={() => { void refreshQueue() }}
          onStopRequested={handleStopBackgroundBatch}
          onClose={() => setBatchDeliverModal(null)}
        />
      )}
      {platform !== "wpin" && (
        <CommuteOriginQuickDialog
          open={showCommuteDialog}
          onClose={() => setShowCommuteDialog(false)}
          city={location.trim() || resolvedDistanceOrigin?.city || prefHint.homeCity || ""}
          preferredDistricts={prefHint.preferredDistricts}
          onOpenMap={
            onOpenCommuteMap
              ? () => {
                  onOpenCommuteMap()
                  requestAnimationFrame(() => {
                    document.getElementById(`commute-origin-${platform}`)?.focus()
                  })
                }
              : undefined
          }
          onSaved={(saved) => {
            setActionNotice({
              success: true,
              text: `已更新常驻出发点「${saved.label}」，全国内平台距离排序已同步生效`,
              privacyText: "已更新常驻出发点，全国内平台距离排序已同步生效",
            })
          }}
          onCleared={() => {
            setActionNotice({
              success: true,
              text: "已清除手动常驻点，列表已切换为意向区 / 城市中心估算排序",
            })
          }}
        />
      )}
      {aiConfirmDialog}
    </div>
  )
})

export default AnalysisContent
