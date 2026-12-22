"use client"

import { useCallback, useEffect, useId, useMemo, useRef, useState } from "react"
import Link from "next/link"
import { Button } from "@/components/ui/button"
import { API_BASE } from "@/lib/api"
import { getPlatformDescriptor, type PlatformId } from "@/lib/platforms"
import type { BossJob } from "@/app/boss/analysis/BossJobDetailDrawer"
import {
  AlertTriangle,
  Archive,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Loader2,
  Minimize2,
  PauseCircle,
  Radar,
  RefreshCw,
  ShieldAlert,
  ShieldCheck,
  SlidersHorizontal,
  X,
  XCircle,
} from "lucide-react"

export type CleanupSampleJob = {
  id: number
  jobName?: string | null
  companyName?: string | null
  salary?: string | null
  location?: string | null
  lastSeenAt?: string | null
  daysUnseen: number
  staleReason: "RESCANNED_MISSED" | "STOPPED_SOURCE" | "NO_RECENT_SCAN" | string
  staleReasonLabel?: string | null
}

export type CleanupPreviewResponse = {
  success: boolean
  platform: string
  olderThanDays: number
  unseenWarnDays: number
  unseenDemoteDays: number
  trackId?: number | null
  excludeDelivered: boolean
  excludeTracked: boolean
  excludeStarred: boolean
  includeStoppedSources: boolean
  totalActiveCount: number
  matchedCount: number
  rescannedMissedCount: number
  stoppedSourceCount: number
  seenOnLatestScanCount: number
  verifiableCount: number
  verifyBatchLimit: number
  verifyDailyLimit: number
  verifyDailyUsed: number
  verifyDailyRemaining: number
  unrestrictedLimits: boolean
  protectedTotalCount: number
  protectedDeliveredCount: number
  protectedTrackedCount: number
  protectedStarredCount: number
  alreadyClosedCount: number
  alreadyStaleArchivedCount: number
  alreadyIgnoredCount: number
  latestPlatformSeenAt?: string | null
  daysSinceLastScan?: number | null
  scanStaleBlocked: boolean
  scanStaleWarningMessage?: string | null
  sampleJobs: CleanupSampleJob[]
  verifySampleJobs?: CleanupSampleJob[]
}

export type VerifyItemStatusDto = {
  jobId: number
  jobName?: string | null
  companyName?: string | null
  salary?: string | null
  status: "PENDING" | "CHECKING" | "CLOSED" | "ACTIVE" | "UNCONFIRMED" | "SKIPPED"
  message?: string | null
  changeSummaries?: string[]
}

export type VerifyAvailabilitySnapshot = {
  runId: string | null
  platform: string
  state: "IDLE" | "RUNNING" | "COMPLETED" | "STOPPED" | "CIRCUIT_BROKEN"
  total: number
  processed: number
  closedCount: number
  activeCount: number
  unconfirmedCount: number
  skippedCount: number
  currentJobId?: number | null
  currentJobName?: string | null
  waitingNext: boolean
  circuitBreakReason?: string | null
  stopRequested: boolean
  startedAt?: string | null
  finishedAt?: string | null
  items: VerifyItemStatusDto[]
}

export async function fetchVerifyAvailabilityStatus(
  platform: PlatformId,
  signal: AbortSignal
): Promise<VerifyAvailabilitySnapshot> {
  const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/verify-status`, {
    cache: "no-store",
    signal,
  })
  const data = res.ok ? await res.json().catch(() => null) : null
  if (!data?.success || !data.snapshot) {
    throw new Error("核验进度暂时无法读取")
  }
  return data.snapshot
}

export type PriorObservationState = {
  id: number
  observationStatus?: string | null
  userIgnored: number
  userArchived: number
}

export interface StaleJobCleanupModalProps {
  open: boolean
  platform: PlatformId
  initialTab: "verify" | "fold" | "monitor"
  selectedTrackId?: number | null
  selectedTrackName?: string | null
  currentObservationFilter: string
  selectedJobsForVerify?: BossJob[]
  activeVerifySnapshot?: VerifyAvailabilitySnapshot | null
  verifyStatusDelayed?: boolean
  onSwitchToDefaultPool?: () => void
  onOpenConfig?: () => void
  onVerifyStarted: (snapshot: VerifyAvailabilitySnapshot) => void
  onVerifyStopRequested: (runId: string) => Promise<void> | void
  onFoldCompleted: (payload: {
    affectedCount: number
    affectedIds: number[]
    previousStates?: PriorObservationState[]
    message: string
  }) => void
  onClose: () => void
}

function isPointerOutsideDialog(event: React.PointerEvent<HTMLDialogElement>, dialog: HTMLDialogElement): boolean {
  const rect = dialog.getBoundingClientRect()
  return (
    event.clientX < rect.left ||
    event.clientX > rect.right ||
    event.clientY < rect.top ||
    event.clientY > rect.bottom
  )
}

function formatDateShort(raw?: string | null): string {
  if (!raw) return "-"
  const clean = raw.replace("T", " ")
  return clean.length >= 16 ? clean.slice(0, 16) : clean
}

export function StaleJobCleanupModal({
  open,
  platform,
  initialTab,
  selectedTrackId,
  selectedTrackName,
  currentObservationFilter,
  selectedJobsForVerify = [],
  activeVerifySnapshot = null,
  verifyStatusDelayed = false,
  onSwitchToDefaultPool,
  onOpenConfig,
  onVerifyStarted,
  onVerifyStopRequested,
  onFoldCompleted,
  onClose,
}: StaleJobCleanupModalProps) {
  const titleId = useId()
  const dialogRef = useRef<HTMLDialogElement | null>(null)
  const pressedOutsideRef = useRef(false)
  const previewReqSeqRef = useRef(0)
  const sessionRunIdsRef = useRef<Set<string>>(new Set())
  const wasOpenRef = useRef(false)
  const wasRunningRef = useRef(false)
  const desc = getPlatformDescriptor(platform)
  const isSoe = platform === "soe"

  const [activeTab, setActiveTab] = useState<"verify" | "fold" | "monitor">(initialTab)
  const [olderThanDays, setOlderThanDays] = useState<number>(7)
  const [daysInitialized, setDaysInitialized] = useState(false)
  const [scopeOnlyTrack, setScopeOnlyTrack] = useState<boolean>(Boolean(selectedTrackId && selectedTrackId > 0))
  const [excludeDelivered, setExcludeDelivered] = useState(true)
  const [excludeTracked, setExcludeTracked] = useState(true)
  const [excludeStarred, setExcludeStarred] = useState(true)
  const [includeStoppedSources, setIncludeStoppedSources] = useState(false)
  const [useSelectedIdsMode, setUseSelectedIdsMode] = useState<boolean>(selectedJobsForVerify.length > 0)
  const [verifiedSelectedIds, setVerifiedSelectedIds] = useState<Set<number>>(() => new Set())

  // 渐进式披露：低频保护项与示例名单默认折叠，保持首屏清爽
  const [showAdvancedOptions, setShowAdvancedOptions] = useState(false)
  const [showSampleList, setShowSampleList] = useState(false)

  const [preview, setPreview] = useState<CleanupPreviewResponse | null>(null)
  const [previewKey, setPreviewKey] = useState<string | null>(null)
  const [loadingPreview, setLoadingPreview] = useState(false)
  const [previewError, setPreviewError] = useState<string | null>(null)
  const [submitting, setSubmitting] = useState(false)
  const [submitError, setSubmitError] = useState<string | null>(null)
  const [stopping, setStopping] = useState(false)

  const isVerifyRunning = activeVerifySnapshot?.state === "RUNNING"

  const selectedJobsSignature = useMemo(
    () => selectedJobsForVerify.map((j) => j.id).join(","),
    [selectedJobsForVerify]
  )

  useEffect(() => {
    sessionRunIdsRef.current.clear()
    setVerifiedSelectedIds(new Set())
  }, [open, platform, selectedJobsSignature])

  // 仅记录本次弹窗会话新发起的核验 runId 中已确认（在招/停招）的勾选岗位 ID，
  // 既支持「返回继续核验下一批」自动跳过，也允许关闭重开后对同一岗位主动重新核验。
  useEffect(() => {
    if (!open || !activeVerifySnapshot || activeVerifySnapshot.state === "IDLE") return
    if (!activeVerifySnapshot.runId || !sessionRunIdsRef.current.has(activeVerifySnapshot.runId)) return
    const finishedIds = activeVerifySnapshot.items
      .filter((it) => it.status === "CLOSED" || it.status === "ACTIVE")
      .map((it) => it.jobId)
    if (finishedIds.length === 0) return
    setVerifiedSelectedIds((prev) => {
      let changed = false
      const next = new Set(prev)
      for (const id of finishedIds) {
        if (!next.has(id)) {
          next.add(id)
          changed = true
        }
      }
      return changed ? next : prev
    })
  }, [open, activeVerifySnapshot])

  // 仅在弹窗打开瞬间重置默认视图与安全保护项（绝不在核验结束时强制切离结果页）
  useEffect(() => {
    if (!open) {
      wasOpenRef.current = false
      return
    }
    if (wasOpenRef.current) return
    wasOpenRef.current = true
    setSubmitError(null)
    setStopping(false)
    setShowAdvancedOptions(false)
    setShowSampleList(false)
    setExcludeDelivered(true)
    setExcludeTracked(true)
    setExcludeStarred(true)
    setIncludeStoppedSources(false)
    setScopeOnlyTrack(Boolean(selectedTrackId && selectedTrackId > 0))
    setUseSelectedIdsMode(selectedJobsForVerify.length > 0)
    if (isVerifyRunning && initialTab !== "fold") {
      if (activeVerifySnapshot?.runId) {
        sessionRunIdsRef.current.add(activeVerifySnapshot.runId)
      }
      setActiveTab("monitor")
    } else {
      setActiveTab(initialTab)
    }
  }, [open, initialTab, selectedTrackId, selectedJobsForVerify.length, isVerifyRunning])

  // 打开/关闭原生 modal dialog
  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog) return
    if (open) {
      if (!dialog.open) {
        try {
          dialog.showModal()
        } catch {
          dialog.setAttribute("open", "")
        }
      }
    } else if (dialog.open) {
      dialog.close()
    }
  }, [open])

  const effectiveTrackId = scopeOnlyTrack && selectedTrackId && selectedTrackId > 0 ? selectedTrackId : null

  const buildPreviewKey = useCallback(
    (daysVal: number) =>
      JSON.stringify({
        platform,
        days: daysVal,
        trackId: effectiveTrackId,
        excludeDelivered,
        excludeTracked,
        excludeStarred,
        includeStoppedSources,
      }),
    [platform, effectiveTrackId, excludeDelivered, excludeTracked, excludeStarred, includeStoppedSources]
  )

  const currentPreviewKey = useMemo(
    () => buildPreviewKey(daysInitialized ? olderThanDays : 0),
    [buildPreviewKey, daysInitialized, olderThanDays]
  )

  // 加载实时预览（绑定参数键防止旧预览误提交，超时后可立即重试）
  const loadPreview = useCallback(
    async (parentSignal?: AbortSignal, daysOverride?: number) => {
      const reqSeq = ++previewReqSeqRef.current
      const d = daysOverride ?? (daysInitialized ? olderThanDays : 0)
      const requestedKey = buildPreviewKey(d)
      setLoadingPreview(true)
      setPreviewError(null)

      const reqController = new AbortController()
      let timedOut = false
      const onParentAbort = () => reqController.abort()
      if (parentSignal) {
        if (parentSignal.aborted) {
          reqController.abort()
        } else {
          parentSignal.addEventListener("abort", onParentAbort, { once: true })
        }
      }
      const timer = window.setTimeout(() => {
        timedOut = true
        reqController.abort()
      }, 10000)

      try {
        const params = new URLSearchParams()
        if (d > 0) params.set("olderThanDays", String(d))
        if (effectiveTrackId != null) params.set("trackId", String(effectiveTrackId))
        params.set("excludeDelivered", String(excludeDelivered))
        params.set("excludeTracked", String(excludeTracked))
        params.set("excludeStarred", String(excludeStarred))
        params.set("includeStoppedSources", String(includeStoppedSources))

        const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/cleanup-preview?${params.toString()}`, {
          cache: "no-store",
          signal: reqController.signal,
        })
        const data = (await res.json().catch(() => null)) as CleanupPreviewResponse | null
        if (parentSignal?.aborted || reqSeq !== previewReqSeqRef.current) return
        if (!res.ok || !data?.success) {
          setPreviewKey(null)
          setPreviewError("预览数据加载失败，请点击刷新重试")
          return
        }
        const resolvedDays = data.olderThanDays || data.unseenWarnDays || 7
        const resolvedKey = daysInitialized ? requestedKey : buildPreviewKey(resolvedDays)
        setPreview(data)
        setPreviewKey(resolvedKey)
        if (!daysInitialized) {
          setOlderThanDays(resolvedDays)
          setDaysInitialized(true)
        }
      } catch (err) {
        if (parentSignal?.aborted || reqSeq !== previewReqSeqRef.current) return
        setPreviewKey(null)
        if (timedOut || (err as { name?: string })?.name === "AbortError") {
          setPreviewError("预览请求超时，请点击刷新重试")
        } else {
          setPreviewError("无法连接本地服务，请检查后端是否正在运行")
        }
      } finally {
        window.clearTimeout(timer)
        if (parentSignal) {
          parentSignal.removeEventListener("abort", onParentAbort)
        }
        if (!parentSignal?.aborted && reqSeq === previewReqSeqRef.current) {
          setLoadingPreview(false)
        }
      }
    },
    [
      platform,
      olderThanDays,
      daysInitialized,
      effectiveTrackId,
      excludeDelivered,
      excludeTracked,
      excludeStarred,
      includeStoppedSources,
      buildPreviewKey,
    ]
  )

  useEffect(() => {
    if (!open) return
    const controller = new AbortController()
    void loadPreview(controller.signal)
    return () => {
      controller.abort()
    }
  }, [open, loadPreview])

  // 核验任务从运行态结束（完成 / 停止 / 熔断）时停留在结果页，并立即刷新今日余量与预览
  useEffect(() => {
    if (open && wasRunningRef.current && !isVerifyRunning) {
      void loadPreview()
    }
    wasRunningRef.current = isVerifyRunning
  }, [open, isVerifyRunning, loadPreview])

  const isPreviewFresh = Boolean(preview && !loadingPreview && !previewError && previewKey === currentPreviewKey)

  // 勾选待核验的有效岗位（排除已确认客观停招的，并剔除本轮已完成核验的岗位）
  const allEligibleSelectedJobs = useMemo(
    () =>
      selectedJobsForVerify.filter(
        (j) => !(j.platformClosed && !j.userArchived) && j.observationStatus !== "CLOSED_CONFIRMED"
      ),
    [selectedJobsForVerify]
  )
  const eligibleSelectedJobs = useMemo(
    () => allEligibleSelectedJobs.filter((j) => !verifiedSelectedIds.has(j.id)),
    [allEligibleSelectedJobs, verifiedSelectedIds]
  )
  const verifiedSelectedCount = allEligibleSelectedJobs.length - eligibleSelectedJobs.length

  const handleJumpToPlatformConfig = () => {
    onClose()
    if (onOpenConfig) {
      onOpenConfig()
    }
  }

  const handleStartLiveVerify = async () => {
    if (submitting || isVerifyRunning) return
    const isAutoStaleVerify = !(useSelectedIdsMode && eligibleSelectedJobs.length > 0)
    if (!isSoe && isAutoStaleVerify && !isPreviewFresh) return
    setSubmitting(true)
    setSubmitError(null)
    try {
      const payload =
        useSelectedIdsMode && eligibleSelectedJobs.length > 0
          ? {
              mode: "IDS",
              ids: eligibleSelectedJobs.map((j) => j.id),
            }
          : {
              mode: "STALE_UNSEEN",
              olderThanDays: preview?.olderThanDays ?? olderThanDays,
              trackId: preview ? (preview.trackId ?? null) : effectiveTrackId,
              excludeDelivered: preview ? preview.excludeDelivered : excludeDelivered,
              excludeTracked: preview ? preview.excludeTracked : excludeTracked,
              excludeStarred: preview ? preview.excludeStarred : excludeStarred,
              includeStoppedSources: preview ? preview.includeStoppedSources : includeStoppedSources,
            }
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/verify-status/start`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => null)
      if (!res.ok || !data?.success || !data.snapshot) {
        setSubmitError(data?.message || "启动原页核验失败，请检查平台登录状态")
        return
      }
      const startedSnapshot = data.snapshot as VerifyAvailabilitySnapshot
      if (startedSnapshot.runId) {
        sessionRunIdsRef.current.add(startedSnapshot.runId)
      }
      onVerifyStarted(startedSnapshot)
      setActiveTab("monitor")
    } catch {
      setSubmitError("启动核验请求失败，请检查本地服务连接")
    } finally {
      setSubmitting(false)
    }
  }

  const handleExecuteLocalFold = async () => {
    if (submitting || !isPreviewFresh || !preview || preview.matchedCount <= 0 || preview.scanStaleBlocked) return
    setSubmitting(true)
    setSubmitError(null)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/observation-status/batch`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          mode: "STALE_UNSEEN",
          status: "STALE_ARCHIVED",
          olderThanDays: preview.olderThanDays,
          trackId: preview.trackId ?? null,
          excludeDelivered: preview.excludeDelivered,
          excludeTracked: preview.excludeTracked,
          excludeStarred: preview.excludeStarred,
          includeStoppedSources: preview.includeStoppedSources,
        }),
      })
      const data = await res.json().catch(() => null)
      if (!res.ok || !data?.success) {
        setSubmitError(data?.message || "软收起操作失败，请稍后重试")
        return
      }
      onFoldCompleted({
        affectedCount: Number(data.affectedCount ?? 0),
        affectedIds: Array.isArray(data.affectedIds) ? data.affectedIds : [],
        previousStates: Array.isArray(data.previousStates) ? data.previousStates : undefined,
        message: data.message || "已完成久未见岗位软收起",
      })
      onClose()
    } catch {
      setSubmitError("软收起请求失败，请检查本地服务连接")
    } finally {
      setSubmitting(false)
    }
  }

  const handleStopVerify = async () => {
    if (!activeVerifySnapshot?.runId || stopping) return
    setStopping(true)
    try {
      await onVerifyStopRequested(activeVerifySnapshot.runId)
    } finally {
      setStopping(false)
    }
  }

  if (!open) return null

  const hasQuotaSnapshot = Boolean(preview && !previewError)
  const verifyQuotaRemaining = preview?.verifyDailyRemaining ?? 0
  const verifyDailyLimit = preview?.verifyDailyLimit ?? 150
  const verifyBatchLimit = preview?.verifyBatchLimit ?? 15
  const isQuotaExhausted = !isSoe && hasQuotaSnapshot && verifyQuotaRemaining <= 0
  const inSelectedVerifyMode = activeTab === "verify" && useSelectedIdsMode && allEligibleSelectedJobs.length > 0

  const verifyTargetCount = isSoe
    ? inSelectedVerifyMode
      ? eligibleSelectedJobs.length
      : preview?.totalActiveCount ?? 0
    : inSelectedVerifyMode
    ? hasQuotaSnapshot
      ? Math.min(eligibleSelectedJobs.length, verifyBatchLimit, verifyQuotaRemaining)
      : Math.min(eligibleSelectedJobs.length, verifyBatchLimit)
    : Math.min(preview?.verifiableCount ?? 0, verifyBatchLimit, verifyQuotaRemaining)

  const presetDays = Array.from(new Set([3, preview?.unseenWarnDays || 7, preview?.unseenDemoteDays || 14])).sort(
    (a, b) => a - b
  )

  // 折叠行里的简明状态摘要（不展开也一目了然）
  const protectedLabels: string[] = []
  if (excludeDelivered) protectedLabels.push("已投递")
  if (excludeTracked) protectedLabels.push("跟进/面试")
  if (excludeStarred) protectedLabels.push("星标收藏")
  const scopeLabel =
    selectedTrackId && selectedTrackId > 0
      ? scopeOnlyTrack
        ? selectedTrackName || "当前方向"
        : "全部方向"
      : "全平台"
  const baseAdvancedSummary =
    protectedLabels.length > 0
      ? `${scopeLabel} · 自动保留${protectedLabels.join("/")}`
      : `${scopeLabel} · 未开启自动保护`
  const advancedSummary = includeStoppedSources
    ? `${baseAdvancedSummary} · 含停扫来源`
    : baseAdvancedSummary

  const activePreviewSamples =
    activeTab === "verify"
      ? preview?.verifySampleJobs ?? preview?.sampleJobs ?? []
      : preview?.sampleJobs ?? []
  const sampleCount = inSelectedVerifyMode ? eligibleSelectedJobs.length : activePreviewSamples.length

  return (
    <dialog
      ref={dialogRef}
      aria-labelledby={titleId}
      {...({ closedby: "any" } as Record<string, string>)}
      onCancel={(e) => {
        e.preventDefault()
        onClose()
      }}
      onClose={() => onClose()}
      onPointerDown={(e) => {
        const dialog = dialogRef.current
        if (!dialog) return
        pressedOutsideRef.current = isPointerOutsideDialog(e, dialog)
      }}
      onPointerUp={(e) => {
        const dialog = dialogRef.current
        if (!dialog) return
        if (pressedOutsideRef.current && isPointerOutsideDialog(e, dialog)) {
          onClose()
        }
        pressedOutsideRef.current = false
      }}
      className="fixed inset-0 m-auto w-[min(580px,calc(100vw-2rem))] max-h-[86vh] rounded-2xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#171d29] p-0 text-foreground shadow-2xl overflow-hidden backdrop:bg-slate-950/45 dark:backdrop:bg-black/65"
    >
      <div className="celadon-corners relative flex max-h-[86vh] flex-col">
        {/* 极简顶栏 */}
        <div className="flex items-center justify-between gap-3 border-b border-[#d7e0ec]/75 dark:border-white/10 px-5 py-3.5 shrink-0">
          <div className="flex items-center gap-2 min-w-0">
            <span className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-primary/12 text-primary">
              {activeTab === "fold" ? <Archive className="h-3.5 w-3.5" /> : <Radar className="h-3.5 w-3.5" />}
            </span>
            <h1 id={titleId} className="text-[15px] font-bold text-foreground truncate">
              {activeTab === "monitor" ? "在招状态核验进度" : "清理久未出现岗位"}
            </h1>
            <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-[11px] font-medium text-muted-foreground shrink-0">
              {desc.shortLabel}
            </span>
          </div>
          <div className="flex items-center gap-2 shrink-0">
            {activeVerifySnapshot && activeVerifySnapshot.state !== "IDLE" && activeTab !== "monitor" && (
              <button
                type="button"
                onClick={() => setActiveTab("monitor")}
                className="text-xs font-medium text-primary hover:underline cursor-pointer"
              >
                {isVerifyRunning
                  ? `核验中 ${activeVerifySnapshot.processed}/${activeVerifySnapshot.total}`
                  : `上次结果 (${activeVerifySnapshot.processed}/${activeVerifySnapshot.total})`}
              </button>
            )}
            <button
              type="button"
              onClick={onClose}
              aria-label={isVerifyRunning ? "最小化至后台继续核验" : "关闭清理弹窗"}
              className="inline-flex h-7 w-7 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground transition-colors"
            >
              <X className="h-4 w-4" />
            </button>
          </div>
        </div>

        {/* 主体内容 */}
        <div className="flex-1 overflow-y-auto px-5 py-4 space-y-3.5 text-xs">
          {/* 误切「全部」视角贴心提示 */}
          {currentObservationFilter === "ALL" && onSwitchToDefaultPool && (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-blue-500/25 bg-blue-500/[0.06] px-3.5 py-2 text-xs text-blue-900 dark:text-blue-200">
              <span>当前处于「全部」视角，已停招/收起的岗位仍会展示。</span>
              <button
                type="button"
                onClick={() => {
                  onSwitchToDefaultPool()
                  onClose()
                }}
                className="font-semibold text-primary hover:underline cursor-pointer shrink-0"
              >
                切回推荐池隐藏
              </button>
            </div>
          )}

          {/* ==================== 核验进度与结果视图 ==================== */}
          {activeTab === "monitor" && activeVerifySnapshot && (
            <div className="space-y-3">
              <div className="rounded-xl border border-primary/25 bg-primary/[0.05] p-3.5 space-y-2.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2 font-semibold text-foreground">
                    {activeVerifySnapshot.state === "RUNNING" ? (
                      <Loader2 className="h-4 w-4 animate-spin text-primary" />
                    ) : activeVerifySnapshot.state === "CIRCUIT_BROKEN" ? (
                      <ShieldAlert className="h-4 w-4 text-amber-600 dark:text-amber-400" />
                    ) : (
                      <CheckCircle2 className="h-4 w-4 text-emerald-600 dark:text-emerald-400" />
                    )}
                    <span>
                      {activeVerifySnapshot.state === "RUNNING"
                        ? activeVerifySnapshot.stopRequested
                          ? `正在等待本条结束并停止（${activeVerifySnapshot.processed}/${activeVerifySnapshot.total}）`
                          : activeVerifySnapshot.waitingNext
                          ? `核验中（${activeVerifySnapshot.processed}/${activeVerifySnapshot.total}）· 拟人停顿中…`
                          : `核验中（${activeVerifySnapshot.processed}/${activeVerifySnapshot.total}）${
                              activeVerifySnapshot.currentJobName ? ` · ${activeVerifySnapshot.currentJobName}` : ""
                            }`
                        : activeVerifySnapshot.state === "STOPPED"
                        ? "已手动停止核验"
                        : activeVerifySnapshot.state === "CIRCUIT_BROKEN"
                        ? "核验已自动暂停保护账号"
                        : activeVerifySnapshot.total === 0
                        ? "校验完成：暂无新增已过截止日的岗位"
                        : "本批核验已完成"}
                    </span>
                  </div>
                  <div className="flex items-center gap-2.5 text-[11.5px] tabular-nums">
                    <span className="text-rose-700 dark:text-rose-300 font-medium">
                      停招 {activeVerifySnapshot.closedCount}
                    </span>
                    <span className="text-emerald-700 dark:text-emerald-300 font-medium">
                      在招 {activeVerifySnapshot.activeCount}
                    </span>
                    {activeVerifySnapshot.unconfirmedCount > 0 && (
                      <span className="text-amber-700 dark:text-amber-300 font-medium">
                        未确认 {activeVerifySnapshot.unconfirmedCount}
                      </span>
                    )}
                    {activeVerifySnapshot.skippedCount > 0 && (
                      <span className="text-muted-foreground">跳过 {activeVerifySnapshot.skippedCount}</span>
                    )}
                  </div>
                </div>
                {activeVerifySnapshot.total > 0 && (
                  <div className="h-1.5 w-full overflow-hidden rounded-full bg-slate-200/80 dark:bg-white/10">
                    <div
                      className="h-full rounded-full bg-primary transition-all duration-300"
                      style={{
                        width: `${Math.round((activeVerifySnapshot.processed / activeVerifySnapshot.total) * 100)}%`,
                      }}
                    />
                  </div>
                )}
                {verifyStatusDelayed && (
                  <p role="status" className="text-muted-foreground">
                    进度暂时无法刷新，正在自动重试…
                  </p>
                )}
              </div>

              {activeVerifySnapshot.circuitBreakReason && (
                <div className="flex items-start gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-900 dark:text-amber-200 leading-5">
                  <ShieldAlert className="h-4 w-4 shrink-0 mt-0.5 text-amber-600 dark:text-amber-400" />
                  <div className="space-y-1.5">
                    <div>{activeVerifySnapshot.circuitBreakReason}</div>
                    {(activeVerifySnapshot.circuitBreakReason.includes("上限") ||
                      activeVerifySnapshot.circuitBreakReason.includes("配额")) && (
                      <div className="flex flex-wrap items-center gap-3 text-[11px]">
                        {onOpenConfig && (
                          <button
                            type="button"
                            onClick={handleJumpToPlatformConfig}
                            className="font-semibold text-primary underline underline-offset-2 hover:opacity-80 cursor-pointer"
                          >
                            调整本平台上限
                          </button>
                        )}
                        <Link
                          href="/env-config?tab=collection"
                          onClick={onClose}
                          className="font-semibold text-amber-800 dark:text-amber-200 underline underline-offset-2 hover:opacity-80"
                        >
                          系统设置解除限制
                        </Link>
                      </div>
                    )}
                  </div>
                </div>
              )}

              {activeVerifySnapshot.items.length > 0 && (
                <div className="space-y-1.5">
                  {activeVerifySnapshot.items.map((item) => (
                    <div
                      key={item.jobId}
                      className={`rounded-xl border px-3 py-2 transition-colors ${
                        item.status === "CLOSED"
                          ? "border-rose-500/25 bg-rose-500/[0.04]"
                          : item.status === "ACTIVE"
                          ? "border-emerald-500/25 bg-emerald-500/[0.04]"
                          : item.status === "CHECKING"
                          ? "border-primary/35 bg-primary/[0.05]"
                          : "border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.02]"
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <div className="min-w-0 truncate font-medium text-foreground">
                          <span>{item.jobName || "未命名岗位"}</span>
                          {item.companyName && (
                            <span className="ml-1.5 text-muted-foreground font-normal privacy-mask">
                              · {item.companyName}
                            </span>
                          )}
                        </div>
                        <span
                          className={`shrink-0 inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10.5px] font-semibold ${
                            item.status === "CLOSED"
                              ? "bg-rose-100 text-rose-700 dark:bg-rose-900/40 dark:text-rose-300"
                              : item.status === "ACTIVE"
                              ? "bg-emerald-100 text-emerald-700 dark:bg-emerald-900/40 dark:text-emerald-300"
                              : item.status === "CHECKING"
                              ? "bg-primary/15 text-primary"
                              : item.status === "UNCONFIRMED"
                              ? "bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300"
                              : "bg-slate-200/80 text-slate-600 dark:bg-white/10 dark:text-slate-300"
                          }`}
                        >
                          {item.status === "CHECKING" && <Loader2 className="h-3 w-3 animate-spin" />}
                          {item.status === "CLOSED" && <XCircle className="h-3 w-3" />}
                          {item.status === "ACTIVE" && <CheckCircle2 className="h-3 w-3" />}
                          {item.status === "CLOSED"
                            ? "确认停招"
                            : item.status === "ACTIVE"
                            ? "仍在招"
                            : item.status === "CHECKING"
                            ? "核验中"
                            : item.status === "UNCONFIRMED"
                            ? "未确认"
                            : item.status === "SKIPPED"
                            ? "已跳过"
                            : "排队中"}
                        </span>
                      </div>
                      {item.message && (
                        <div className="mt-1 text-[11px] text-muted-foreground leading-4 privacy-mask">
                          {item.message}
                        </div>
                      )}
                    </div>
                  ))}
                </div>
              )}

              {activeVerifySnapshot.state !== "RUNNING" && (
                <div className="flex justify-end">
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => {
                      setActiveTab("verify")
                      void loadPreview()
                    }}
                    className="h-7 px-3 text-xs"
                  >
                    返回继续核验下一批
                  </Button>
                </div>
              )}
            </div>
          )}

          {/* ==================== 3 层极简配置与结论视图 ==================== */}
          {activeTab !== "monitor" && (
            <>
              {/* 第 1 层：并排双卡选择处理方式（取代 Tab + 大段说明盒） */}
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                <button
                  type="button"
                  onClick={() => setActiveTab(isVerifyRunning ? "monitor" : "verify")}
                  className={`group text-left rounded-xl border p-3 transition-all cursor-pointer ${
                    activeTab === "verify"
                      ? "border-primary bg-primary/[0.06] ring-1 ring-primary/25 shadow-sm"
                      : "border-slate-200/90 dark:border-white/12 bg-white dark:bg-blacksection/60 hover:border-primary/40"
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2">
                      <span
                        className={`h-3.5 w-3.5 rounded-full border-2 flex items-center justify-center transition-colors ${
                          activeTab === "verify"
                            ? "border-primary"
                            : "border-slate-300 dark:border-white/25 group-hover:border-primary/50"
                        }`}
                      >
                        {activeTab === "verify" && <span className="h-1.5 w-1.5 rounded-full bg-primary" />}
                      </span>
                      <span className="font-semibold text-[13px] text-foreground">
                        {isSoe ? "按截止日核验" : "联网查原页"}
                      </span>
                    </div>
                    <span className="rounded-full bg-teal-500/12 px-1.5 py-0.5 text-[10px] font-medium text-teal-700 dark:text-teal-300">
                      {isSoe ? "免浏览器" : "推荐"}
                    </span>
                  </div>
                  <p className="mt-1.5 pl-[22px] text-[11px] text-muted-foreground leading-4">
                    {isSoe ? "按官方报名截止日自动归档过期岗" : "逐个查原页，确认下架才标停招，在招顺手刷新变动"}
                  </p>
                  <div className="mt-2 pl-[22px] text-[11.5px] font-semibold text-primary tabular-nums">
                    {loadingPreview && !preview && !inSelectedVerifyMode
                      ? "计算中…"
                      : isSoe
                      ? inSelectedVerifyMode
                        ? `核验所选 ${eligibleSelectedJobs.length} 岗`
                        : "扫描全部已过截止日岗位"
                      : `本次先验 ${verifyTargetCount} 岗`}
                  </div>
                </button>

                <button
                  type="button"
                  onClick={() => setActiveTab("fold")}
                  className={`group text-left rounded-xl border p-3 transition-all cursor-pointer ${
                    activeTab === "fold"
                      ? "border-primary bg-primary/[0.06] ring-1 ring-primary/25 shadow-sm"
                      : "border-slate-200/90 dark:border-white/12 bg-white dark:bg-blacksection/60 hover:border-primary/40"
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2">
                      <span
                        className={`h-3.5 w-3.5 rounded-full border-2 flex items-center justify-center transition-colors ${
                          activeTab === "fold"
                            ? "border-primary"
                            : "border-slate-300 dark:border-white/25 group-hover:border-primary/50"
                        }`}
                      >
                        {activeTab === "fold" && <span className="h-1.5 w-1.5 rounded-full bg-primary" />}
                      </span>
                      <span className="font-semibold text-[13px] text-foreground">直接先收起</span>
                    </div>
                    <span className="rounded-full bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground">
                      0 风控 · 秒完成
                    </span>
                  </div>
                  <p className="mt-1.5 pl-[22px] text-[11px] text-muted-foreground leading-4">
                    不联网、不冒充停招；先藏起久未见岗位，再扫到自动回来
                  </p>
                  <div className="mt-2 pl-[22px] text-[11.5px] font-semibold tabular-nums">
                    {loadingPreview && !preview ? (
                      <span className="text-muted-foreground">计算中…</span>
                    ) : preview?.scanStaleBlocked ? (
                      <span className="text-amber-700 dark:text-amber-300">久未扫描已拦截</span>
                    ) : (
                      <span className="text-primary">本次收起 {preview?.matchedCount ?? 0} 岗</span>
                    )}
                  </div>
                </button>
              </div>

              {/* 第 2 层：时间范围 + 单一主角结论卡 */}
              <div className="rounded-xl border border-slate-200/85 dark:border-white/10 bg-slate-50/55 dark:bg-white/[0.025] p-3.5 space-y-3">
                {inSelectedVerifyMode ? (
                  /* 勾选模式简洁结论 */
                  <div className="space-y-2.5">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="font-semibold text-foreground">
                        {eligibleSelectedJobs.length > 0
                          ? verifiedSelectedCount > 0
                            ? `所选 ${allEligibleSelectedJobs.length} 岗已完成 ${verifiedSelectedCount} 岗，剩余 ${eligibleSelectedJobs.length} 岗`
                            : `按列表中勾选的 ${eligibleSelectedJobs.length} 个在招岗位核验`
                          : `所勾选的 ${allEligibleSelectedJobs.length} 个岗位本轮均已核验完成`}
                      </span>
                      <button
                        type="button"
                        onClick={() => setUseSelectedIdsMode(false)}
                        className="text-[11px] font-medium text-primary hover:underline cursor-pointer shrink-0"
                      >
                        改按久未出现自动挑
                      </button>
                    </div>
                    {!isSoe && previewError && (
                      <div className="flex items-center justify-between gap-2 rounded-lg border border-rose-500/35 bg-rose-500/10 px-3 py-2 text-rose-700 dark:text-rose-300">
                        <span className="inline-flex items-center gap-1.5">
                          <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
                          <span>{previewError}（未能获取今日防风控余量）</span>
                        </span>
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          disabled={loadingPreview}
                          onClick={() => void loadPreview()}
                          className="h-6 px-2 text-[11px] shrink-0"
                        >
                          <RefreshCw className={`mr-1 h-3 w-3 ${loadingPreview ? "animate-spin" : ""}`} />
                          重试
                        </Button>
                      </div>
                    )}
                    {eligibleSelectedJobs.length > 0 && !(!isSoe && previewError) && (
                      <div className="text-muted-foreground leading-5">
                        {isSoe ? (
                          <span>
                            仅核验你勾选的 <strong className="text-foreground tabular-nums">{verifyTargetCount}</strong>{" "}
                            个岗位，未标注截止日的公告将诚实标为「未确认」。
                          </span>
                        ) : !hasQuotaSnapshot && loadingPreview ? (
                          <span>正在读取今日防风控核验余量…</span>
                        ) : (
                          <span>
                            本次将依次只读核验前{" "}
                            <strong className="text-foreground text-[13px] tabular-nums">{verifyTargetCount}</strong>{" "}
                            岗（每条间隔 1.5–2.5 秒，可切页后台运行，遇滑块自动熔断）。
                            {eligibleSelectedJobs.length > verifyBatchLimit && "完成后可点「继续核验下一批」自动跳过已验岗位。"}
                          </span>
                        )}
                      </div>
                    )}
                  </div>
                ) : activeTab === "verify" && isSoe ? (
                  /* 央国企全局截止日校验简洁结论 */
                  <div className="flex items-start gap-2.5 text-muted-foreground leading-5">
                    <ShieldCheck className="h-4 w-4 shrink-0 mt-0.5 text-teal-600 dark:text-teal-400" />
                    <div>
                      <span>
                        立即扫描全部在招央国企岗位：已过官方报名截止日的自动归档停招，无截止日或未到期的保持原状，无需打开浏览器。
                      </span>
                      {allEligibleSelectedJobs.length > 0 && (
                        <button
                          type="button"
                          onClick={() => setUseSelectedIdsMode(true)}
                          className="ml-2 font-medium text-primary hover:underline cursor-pointer"
                        >
                          切回已勾选 ({eligibleSelectedJobs.length})
                        </button>
                      )}
                    </div>
                  </div>
                ) : (
                  /* 按天数自动筛选（联网查原页 / 直接先收起 共用） */
                  <>
                    {/* 紧凑天数选择行 */}
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <span className="text-muted-foreground mr-0.5">超过</span>
                        {presetDays.map((d) => (
                          <button
                            key={d}
                            type="button"
                            onClick={() => {
                              setOlderThanDays(d)
                              setDaysInitialized(true)
                            }}
                            className={`rounded-full border px-2.5 py-0.5 text-xs font-medium transition-colors cursor-pointer tabular-nums ${
                              olderThanDays === d
                                ? "border-primary bg-primary/12 text-primary"
                                : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                            }`}
                          >
                            {d} 天
                          </button>
                        ))}
                        <div className="inline-flex items-center gap-1 ml-0.5">
                          <input
                            type="number"
                            min={1}
                            max={180}
                            value={olderThanDays}
                            onChange={(e) => {
                              const v = Math.max(1, Math.min(180, Number(e.target.value) || 1))
                              setOlderThanDays(v)
                              setDaysInitialized(true)
                            }}
                            aria-label="自定义未出现天数"
                            className="h-6 w-12 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-1.5 text-xs tabular-nums text-center"
                          />
                          <span className="text-muted-foreground">天未见</span>
                        </div>
                      </div>
                      <div className="flex items-center gap-2 shrink-0">
                        {activeTab === "verify" && allEligibleSelectedJobs.length > 0 && (
                          <button
                            type="button"
                            onClick={() => setUseSelectedIdsMode(true)}
                            className="text-[11px] font-medium text-primary hover:underline cursor-pointer"
                          >
                            切回勾选 ({eligibleSelectedJobs.length})
                          </button>
                        )}
                        <button
                          type="button"
                          disabled={loadingPreview}
                          onClick={() => void loadPreview()}
                          title="重新统计命中数量"
                          className="inline-flex items-center gap-1 text-[11px] text-muted-foreground hover:text-foreground cursor-pointer disabled:opacity-50"
                        >
                          <RefreshCw className={`h-3 w-3 ${loadingPreview ? "animate-spin" : ""}`} />
                          <span>{loadingPreview ? "更新中" : "刷新"}</span>
                        </button>
                      </div>
                    </div>

                    {/* 主角数字 + 一句人话总结 */}
                    <div className="pt-2.5 border-t border-slate-200/70 dark:border-white/10">
                      {previewError ? (
                        <div className="flex items-center justify-between gap-2 text-rose-600 dark:text-rose-400">
                          <span>{previewError}</span>
                          <button
                            type="button"
                            onClick={() => void loadPreview()}
                            className="font-semibold underline cursor-pointer shrink-0"
                          >
                            重试
                          </button>
                        </div>
                      ) : loadingPreview && !preview ? (
                        <div className="flex items-center gap-2 py-1 text-muted-foreground">
                          <Loader2 className="h-3.5 w-3.5 animate-spin" />
                          <span>正在统计久未出现的岗位…</span>
                        </div>
                      ) : preview ? (
                        <div className="space-y-2">
                          <div className="flex items-baseline flex-wrap gap-x-2 gap-y-0.5">
                            <span className="text-muted-foreground">
                              {activeTab === "verify" ? "本次将核验" : "本次将收起"}
                            </span>
                            <span className="text-xl font-bold text-primary tabular-nums leading-none">
                              {activeTab === "verify" ? verifyTargetCount : preview.matchedCount}
                            </span>
                            <span className="text-muted-foreground">岗</span>
                            {activeTab === "verify" && preview.verifiableCount > verifyTargetCount && (
                              <span className="text-[11px] text-muted-foreground tabular-nums">
                                （共 {preview.verifiableCount} 岗超 {preview.olderThanDays} 天未见，按最久未见优先）
                              </span>
                            )}
                          </div>

                          <p className="text-[11.5px] text-muted-foreground leading-5">
                            {activeTab === "verify" ? (
                              <>
                                只读打开原页核对（每条间隔 1.5–2.5 秒，可切页后台运行，遇滑块自动熔断）。
                                {preview.protectedTotalCount > 0 && (
                                  <span className="text-emerald-700 dark:text-emerald-300 font-medium">
                                    {" "}已自动跳过 {preview.protectedTotalCount} 个已投/跟进/星标岗。
                                  </span>
                                )}
                              </>
                            ) : (
                              <>
                                仅把同条件复扫未再命中的老岗收进「已忽略/关闭」，后续扫到会自动恢复在招。
                                {preview.protectedTotalCount > 0 && (
                                  <span className="text-emerald-700 dark:text-emerald-300 font-medium">
                                    {" "}已保护 {preview.protectedTotalCount} 个重要岗
                                  </span>
                                )}
                                {preview.seenOnLatestScanCount > 0 && (
                                  <span className="text-teal-700 dark:text-teal-300 font-medium">
                                    {preview.protectedTotalCount > 0 ? "，" : " "}
                                    已跳过最近扫描日仍健在的 {preview.seenOnLatestScanCount} 岗
                                  </span>
                                )}
                                {(preview.protectedTotalCount > 0 || preview.seenOnLatestScanCount > 0) && "。"}
                              </>
                            )}
                          </p>

                          {/* 情况 4 久未扫描警告：仅真正触发时出现 */}
                          {preview.scanStaleWarningMessage && (
                            <div className="flex items-start gap-2 rounded-lg border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-900 dark:text-amber-200 leading-5">
                              <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5 text-amber-600 dark:text-amber-400" />
                              <span>{preview.scanStaleWarningMessage}</span>
                            </div>
                          )}
                        </div>
                      ) : null}
                    </div>
                  </>
                )}

                {/* 单行免费护号防风控限额说明 + 可点击跳转（仅商业平台联网核验模式显示） */}
                {activeTab === "verify" && !isSoe && preview && (
                  <div
                    title="择栖完全免费，无任何付费额度；限额仅用于避免高频打开详情页触发平台风控或封号"
                    className="flex flex-wrap items-center justify-between gap-x-2 gap-y-1 pt-2.5 border-t border-slate-200/70 dark:border-white/10 text-[11px] text-muted-foreground"
                  >
                    <span className="inline-flex items-center gap-1.5">
                      <SlidersHorizontal className="h-3 w-3 text-teal-600 dark:text-teal-400 shrink-0" />
                      <span>
                        免费护号防风控：单次{" "}
                        <strong className="font-medium text-foreground tabular-nums">{verifyBatchLimit}</strong> 岗，今日余量{" "}
                        <strong
                          className={`font-medium tabular-nums ${
                            verifyQuotaRemaining <= 0 ? "text-rose-600 dark:text-rose-400" : "text-foreground"
                          }`}
                        >
                          {verifyQuotaRemaining}/{verifyDailyLimit}
                        </strong>
                      </span>
                    </span>
                    <span className="inline-flex items-center gap-2.5 shrink-0">
                      {onOpenConfig && (
                        <button
                          type="button"
                          onClick={handleJumpToPlatformConfig}
                          className="font-medium text-primary hover:underline underline-offset-2 cursor-pointer"
                        >
                          调整上限
                        </button>
                      )}
                      <Link
                        href="/env-config?tab=collection"
                        onClick={onClose}
                        className="font-medium text-muted-foreground hover:text-primary hover:underline underline-offset-2"
                      >
                        解除限制
                      </Link>
                    </span>
                  </div>
                )}
              </div>

              {/* 第 3 层：两行默认收起的轻折叠抽屉 */}
              <div className="space-y-2">
                {/* 抽屉 1：筛选与保护设置（勾选模式或央国企全局模式无需显示） */}
                {!inSelectedVerifyMode && !(activeTab === "verify" && isSoe) && (
                  <div className="rounded-xl border border-slate-200/80 dark:border-white/10 overflow-hidden">
                    <button
                      type="button"
                      onClick={() => setShowAdvancedOptions((v) => !v)}
                      className="flex w-full items-center justify-between gap-2 px-3.5 py-2.5 text-left hover:bg-slate-50/80 dark:hover:bg-white/[0.03] transition-colors cursor-pointer"
                    >
                      <span className="inline-flex items-center gap-1.5 font-medium text-foreground">
                        {showAdvancedOptions ? (
                          <ChevronDown className="h-3.5 w-3.5 text-muted-foreground" />
                        ) : (
                          <ChevronRight className="h-3.5 w-3.5 text-muted-foreground" />
                        )}
                        <span>筛选与保护设置</span>
                      </span>
                      <span className="flex items-center gap-1.5 text-[11px] text-muted-foreground truncate">
                        <span className="truncate">{advancedSummary}</span>
                        {preview && preview.stoppedSourceCount > 0 && (
                          <span className="shrink-0 rounded-full bg-amber-500/12 px-1.5 py-0.5 text-[10px] font-medium text-amber-800 dark:text-amber-300 tabular-nums">
                            {includeStoppedSources ? "含" : "+"}
                            {preview.stoppedSourceCount} 停扫旧词
                          </span>
                        )}
                      </span>
                    </button>

                    {showAdvancedOptions && (
                      <div className="border-t border-slate-100 dark:border-white/10 bg-slate-50/40 dark:bg-white/[0.015] px-3.5 py-3 space-y-2.5">
                        {selectedTrackId && selectedTrackId > 0 && (
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <span className="text-muted-foreground">作用范围</span>
                            <div className="inline-flex items-center gap-1 rounded-lg border border-slate-200 dark:border-white/15 p-0.5 bg-white dark:bg-blacksection">
                              <button
                                type="button"
                                onClick={() => setScopeOnlyTrack(true)}
                                className={`rounded px-2 py-0.5 text-[11px] font-medium cursor-pointer ${
                                  scopeOnlyTrack
                                    ? "bg-primary/12 text-primary"
                                    : "text-muted-foreground hover:text-foreground"
                                }`}
                              >
                                仅当前方向{selectedTrackName ? `（${selectedTrackName}）` : ""}
                              </button>
                              <button
                                type="button"
                                onClick={() => setScopeOnlyTrack(false)}
                                className={`rounded px-2 py-0.5 text-[11px] font-medium cursor-pointer ${
                                  !scopeOnlyTrack
                                    ? "bg-primary/12 text-primary"
                                    : "text-muted-foreground hover:text-foreground"
                                }`}
                              >
                                本平台全部方向
                              </button>
                            </div>
                          </div>
                        )}

                        <div className="space-y-1.5">
                          <div className="text-muted-foreground">
                            自动跳过保护（勾选的岗位不会被收起或占用核验名额）
                          </div>
                          <div className="flex flex-wrap items-center gap-x-4 gap-y-1.5 text-foreground/90">
                            <label className="inline-flex items-center gap-1.5 cursor-pointer select-none">
                              <input
                                type="checkbox"
                                checked={excludeDelivered}
                                onChange={(e) => setExcludeDelivered(e.target.checked)}
                                className="h-3.5 w-3.5 accent-teal-600"
                              />
                              <span>
                                保留已投递
                                {preview && preview.protectedDeliveredCount > 0
                                  ? ` (${preview.protectedDeliveredCount})`
                                  : ""}
                              </span>
                            </label>
                            <label className="inline-flex items-center gap-1.5 cursor-pointer select-none">
                              <input
                                type="checkbox"
                                checked={excludeTracked}
                                onChange={(e) => setExcludeTracked(e.target.checked)}
                                className="h-3.5 w-3.5 accent-teal-600"
                              />
                              <span>
                                保留跟进/面试/Offer
                                {preview && preview.protectedTrackedCount > 0
                                  ? ` (${preview.protectedTrackedCount})`
                                  : ""}
                              </span>
                            </label>
                            <label className="inline-flex items-center gap-1.5 cursor-pointer select-none">
                              <input
                                type="checkbox"
                                checked={excludeStarred}
                                onChange={(e) => setExcludeStarred(e.target.checked)}
                                className="h-3.5 w-3.5 accent-teal-600"
                              />
                              <span>
                                保留星标/平台收藏
                                {preview && preview.protectedStarredCount > 0
                                  ? ` (${preview.protectedStarredCount})`
                                  : ""}
                              </span>
                            </label>
                          </div>
                        </div>

                        {preview && preview.stoppedSourceCount > 0 && (
                          <div className="pt-2 border-t border-slate-200/60 dark:border-white/10">
                            <label className="flex items-start gap-2 cursor-pointer select-none text-foreground/90 leading-5">
                              <input
                                type="checkbox"
                                checked={includeStoppedSources}
                                onChange={(e) => setIncludeStoppedSources(e.target.checked)}
                                className="h-3.5 w-3.5 mt-0.5 accent-amber-600"
                              />
                              <span>
                                一并包含原搜索词已停扫或寻岗/收藏来源的久未见岗位（
                                <span className="font-semibold tabular-nums">{preview.stoppedSourceCount}</span>{" "}
                                岗，未见可能是因为换了关键词，默认不纳入）
                              </span>
                            </label>
                          </div>
                        )}

                        {preview?.latestPlatformSeenAt && (
                          <div className="pt-1.5 border-t border-slate-200/60 dark:border-white/10 text-[11px] text-muted-foreground tabular-nums">
                            本平台最近一次列表扫描：{formatDateShort(preview.latestPlatformSeenAt)}
                            {preview.daysSinceLastScan != null && preview.daysSinceLastScan > 0
                              ? `（${preview.daysSinceLastScan} 天前）`
                              : "（今天）"}
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                )}

                {/* 抽屉 2：即将处理的岗位名单（默认收起） */}
                {sampleCount > 0 && !(activeTab === "verify" && isSoe && !inSelectedVerifyMode) && (
                  <div className="rounded-xl border border-slate-200/80 dark:border-white/10 overflow-hidden">
                    <button
                      type="button"
                      onClick={() => setShowSampleList((v) => !v)}
                      className="flex w-full items-center justify-between gap-2 px-3.5 py-2.5 text-left hover:bg-slate-50/80 dark:hover:bg-white/[0.03] transition-colors cursor-pointer"
                    >
                      <span className="inline-flex items-center gap-1.5 font-medium text-foreground">
                        {showSampleList ? (
                          <ChevronDown className="h-3.5 w-3.5 text-muted-foreground" />
                        ) : (
                          <ChevronRight className="h-3.5 w-3.5 text-muted-foreground" />
                        )}
                        <span>{inSelectedVerifyMode ? "查看已勾选的待核验岗位" : "查看即将处理的岗位示例"}</span>
                      </span>
                      <span className="text-[11px] text-muted-foreground tabular-nums">
                        {inSelectedVerifyMode
                          ? `剩余 ${eligibleSelectedJobs.length} 岗`
                          : `优先处理前 ${activePreviewSamples.length} 条`}
                      </span>
                    </button>

                    {showSampleList && (
                      <div className="border-t border-slate-100 dark:border-white/10 bg-white dark:bg-blacksection/60 max-h-48 overflow-y-auto divide-y divide-slate-100 dark:divide-white/[0.06] px-3.5">
                        {inSelectedVerifyMode ? (
                          <>
                            {eligibleSelectedJobs.slice(0, 20).map((job) => (
                              <div key={job.id} className="flex items-center justify-between gap-2 py-1.5 text-[11.5px]">
                                <div className="min-w-0 truncate">
                                  <span className="font-medium text-foreground">{job.jobName}</span>
                                  {job.companyName && (
                                    <span className="ml-1.5 text-muted-foreground privacy-mask">{job.companyName}</span>
                                  )}
                                </div>
                                <span className="shrink-0 text-[11px] text-muted-foreground tabular-nums">
                                  {job.lastSeenAt ? `上次见到 ${formatDateShort(job.lastSeenAt).slice(5, 10)}` : "在招"}
                                </span>
                              </div>
                            ))}
                            {eligibleSelectedJobs.length > 20 && (
                              <div className="py-1.5 text-[11px] text-muted-foreground text-center">
                                其余 {eligibleSelectedJobs.length - 20} 岗未展开
                              </div>
                            )}
                          </>
                        ) : (
                          activePreviewSamples.map((s) => (
                            <div key={s.id} className="flex items-center justify-between gap-2 py-1.5 text-[11.5px]">
                              <div className="min-w-0 truncate">
                                <span className="font-medium text-foreground">{s.jobName || "未命名岗位"}</span>
                                {s.companyName && (
                                  <span className="ml-1.5 text-muted-foreground privacy-mask">{s.companyName}</span>
                                )}
                                {s.salary && (
                                  <span className="ml-1.5 text-orange-600 dark:text-orange-400 font-medium privacy-mask tabular-nums">
                                    {s.salary}
                                  </span>
                                )}
                              </div>
                              <span className="shrink-0 text-[11px] font-medium text-amber-700 dark:text-amber-300 tabular-nums">
                                {s.daysUnseen} 天未见
                              </span>
                            </div>
                          ))
                        )}
                      </div>
                    )}
                  </div>
                )}
              </div>

              {submitError && (
                <div className="flex items-start gap-2 rounded-xl border border-rose-500/35 bg-rose-500/10 px-3.5 py-2.5 text-xs text-rose-700 dark:text-rose-300">
                  <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
                  <span>{submitError}</span>
                </div>
              )}
            </>
          )}
        </div>

        {/* 极简底部操作栏 */}
        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-[#d7e0ec]/75 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] px-5 py-3 shrink-0">
          <div className="text-[11px] text-muted-foreground">
            {activeTab === "monitor" && isVerifyRunning
              ? "可转入后台继续看列表，核验结果自动同步。"
              : activeTab === "verify" && !isSoe && previewError
              ? "防风控余量加载失败，请点击上方「重试」或切「直接先收起」。"
              : activeTab === "verify" && !isSoe && !hasQuotaSnapshot && loadingPreview
              ? "正在查询今日防风控余量…"
              : activeTab === "verify" && isQuotaExhausted
              ? "今日防风控余量已满，可切「直接先收起」或点上方调整上限。"
              : "仅软归档不删记录，随时可撤销。"}
          </div>
          <div className="flex items-center gap-2">
            {activeTab === "monitor" && isVerifyRunning ? (
              <>
                <Button type="button" size="sm" variant="outline" onClick={onClose} className="h-8 text-xs">
                  <Minimize2 className="mr-1 h-3.5 w-3.5" />
                  转入后台
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="destructive"
                  disabled={stopping || Boolean(activeVerifySnapshot?.stopRequested)}
                  onClick={() => void handleStopVerify()}
                  className="h-8 text-xs"
                >
                  <PauseCircle className="mr-1 h-3.5 w-3.5" />
                  {stopping || activeVerifySnapshot?.stopRequested ? "停止中…" : "停止核验"}
                </Button>
              </>
            ) : activeTab === "monitor" ? (
              <Button type="button" size="sm" onClick={onClose} className="h-8 text-xs">
                关闭
              </Button>
            ) : activeTab === "verify" ? (
              <>
                <Button type="button" size="sm" variant="ghost" disabled={submitting} onClick={onClose} className="h-8 text-xs">
                  取消
                </Button>
                <Button
                  type="button"
                  size="sm"
                  disabled={
                    submitting ||
                    isVerifyRunning ||
                    (inSelectedVerifyMode && eligibleSelectedJobs.length <= 0) ||
                    (!isSoe && !inSelectedVerifyMode && !isPreviewFresh) ||
                    (!isSoe && (!hasQuotaSnapshot || verifyQuotaRemaining <= 0 || verifyTargetCount <= 0))
                  }
                  onClick={() => void handleStartLiveVerify()}
                  className="h-8 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                >
                  {submitting ? (
                    <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                  ) : (
                    <Radar className="mr-1.5 h-3.5 w-3.5" />
                  )}
                  {isSoe
                    ? inSelectedVerifyMode
                      ? `核验所选 (${verifyTargetCount} 岗)`
                      : "立即核验截止日"
                    : `开始核验 (${verifyTargetCount} 岗)`}
                </Button>
              </>
            ) : (
              <>
                <Button type="button" size="sm" variant="ghost" disabled={submitting} onClick={onClose} className="h-8 text-xs">
                  取消
                </Button>
                <Button
                  type="button"
                  size="sm"
                  disabled={submitting || !isPreviewFresh || !preview || preview.matchedCount <= 0 || preview.scanStaleBlocked}
                  onClick={() => void handleExecuteLocalFold()}
                  className="h-8 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                >
                  {submitting ? (
                    <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                  ) : (
                    <Archive className="mr-1.5 h-3.5 w-3.5" />
                  )}
                  {loadingPreview ? "更新中…" : `确认收起 (${preview?.matchedCount ?? 0} 岗)`}
                </Button>
              </>
            )}
          </div>
        </div>
      </div>
    </dialog>
  )
}
