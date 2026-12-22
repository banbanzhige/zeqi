"use client"

import { useEffect, useId, useMemo, useRef, useState } from "react"
import Link from "next/link"
import { Button } from "@/components/ui/button"
import { API_BASE } from "@/lib/api"
import { COLLECTION_LIMIT_BOUNDS, UNRESTRICTED_LIMIT_MAX, clampInt, fetchPlatformLimitsMode } from "@/lib/collection-limits"
import { getPlatformDescriptor, type PlatformId } from "@/lib/platforms"
import { createTimeoutSignal } from "@/lib/utils"
import { fetchBossResumePreview, type BossResumePreview } from "@/app/boss/resume-preview"
import type { BossJob } from "@/app/boss/analysis/BossJobDetailDrawer"
import {
  AlertTriangle,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  Clock,
  FileText,
  Image as ImageIcon,
  Loader2,
  Minimize2,
  PauseCircle,
  Send,
  ShieldAlert,
  SkipForward,
  X,
  XCircle,
} from "lucide-react"

export const DEFAULT_MANUAL_BATCH_LIMIT = COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.default
export const MAX_MANUAL_BATCH_LIMIT = COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.max
const SOFT_WARN_MANUAL_BATCH_LIMIT = COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.softWarn

export type BatchDeliverItemStatusDto = {
  requestId: string
  itemId: string
  jobKey: string
  trackId?: number | null
  jobClosed?: boolean
  loginExpired?: boolean
  riskPaused?: boolean
  resultCode?: string
  updatedAt: string
  jobId: number
  jobName?: string | null
  companyName?: string | null
  salary?: string | null
  status: "PENDING" | "SENDING" | "SUCCESS" | "UNCONFIRMED" | "FAILED" | "SKIPPED"
  message?: string | null
  imageResumeStatus?: string | null
  imageResumeWarning?: boolean
}

export type BatchDeliverSnapshot = {
  runId: string | null
  platform: string
  state: "IDLE" | "RUNNING" | "COMPLETED" | "STOPPED" | "CIRCUIT_BROKEN"
  total: number
  processed: number
  successCount: number
  failedCount: number
  skippedCount: number
  imageSentCount?: number
  imageUnconfirmedCount?: number
  imageFailedCount?: number
  currentJobId?: number | null
  currentJobName?: string | null
  waitingNext: boolean
  circuitBreakReason?: string | null
  stopRequested: boolean
  startedAt?: string | null
  finishedAt?: string | null
  items: BatchDeliverItemStatusDto[]
}

export async function fetchBatchDeliverStatus(platform: PlatformId, signal: AbortSignal): Promise<BatchDeliverSnapshot> {
  const res = await fetch(`${API_BASE}/api/scoring/${platform}/batch-deliver/status`, { cache: "no-store", signal })
  const data = res.ok ? await res.json() : null
  if (!data?.success || !data.snapshot) throw new Error("批量投递状态暂时无法读取")
  return data.snapshot
}

type BossPreparedMeta = {
  loading: boolean
  error: string | null
  resumePreview: BossResumePreview | null
  greeting: string
  greetingSource: "job_tailored" | "ai_deep" | "default" | "manual"
  trackId: number | null
}

export interface BatchDeliverModalProps {
  open: boolean
  mode: "review" | "monitor"
  platform: PlatformId
  jobs: BossJob[]
  selectedTrackId?: number | null
  configuredMaxCount?: number
  activeSnapshot?: BatchDeliverSnapshot | null
  statusDelayed?: boolean
  onOpenConfig?: () => void
  onVerifySelectedJobs?: (jobs: BossJob[]) => void
  onStarted: (snapshot: BatchDeliverSnapshot) => void
  onStopRequested: (runId: string) => Promise<void> | void
  onClose: () => void
}

function isDeliveredStatus(value?: string | null): boolean {
  const status = (value || "").trim()
  return (
    /已投递|已打招呼|已沟通|已申请|已网申|投递成功/.test(status) ||
    status === "沟通中" ||
    /^(DELIVERED|APPLIED)$/i.test(status)
  )
}

function isJobAlreadyDelivered(job: BossJob): boolean {
  return isDeliveredStatus(job.deliveryStatus) || Boolean(job.tracker?.stage && job.tracker.stage !== "SAVED")
}

function hasDeliveredCrossPlatformMatch(job: BossJob): boolean {
  return job.crossPlatformMatches?.some((match) => isDeliveredStatus(match.deliveryStatus)) ?? false
}

export function getBatchDeliveryExclusionReason(job: BossJob): string | null {
  if (job.platformClosed) return "岗位已关闭/停招"
  if (job.userIgnored || job.observationStatus === "IGNORED") return "岗位已忽略"
  if (isJobAlreadyDelivered(job)) return `本地已记录「${job.deliveryStatus || "已投递"}」`
  return null
}

export function isEligibleForQuickSelect(job: BossJob): boolean {
  return !(
    getBatchDeliveryExclusionReason(job) ||
    job.aiDeep?.vetoTriggered ||
    job.preScreen?.vetoTriggered ||
    hasDeliveredCrossPlatformMatch(job)
  )
}

function greetingSourceLabel(source: BossPreparedMeta["greetingSource"]): string {
  if (source === "job_tailored") return "本岗专属开场白"
  if (source === "ai_deep") return "AI 定制开场白"
  if (source === "manual") return "已微调开场白"
  return "默认招呼语"
}

function resumeSourceLabel(source?: string): string {
  if (source === "JOB_TAILORED") return "本岗定制版"
  if (source === "TRACK_BOUND") return "方向绑定母版"
  if (source === "EXPLICIT") return "手动指定"
  return "默认简历"
}

function buildQuickSelection(candidateJobs: BossJob[], limit: number): Set<number> {
  return new Set(candidateJobs.filter(isEligibleForQuickSelect).slice(0, limit).map((job) => job.id))
}

function buildInitialBossMeta(
  candidateJobs: BossJob[],
  isBoss: boolean,
  selectedTrackId: number | null
): Record<number, BossPreparedMeta> {
  if (!isBoss) return {}
  const stubs: Record<number, BossPreparedMeta> = {}
  for (const job of candidateJobs) {
    stubs[job.id] = {
      loading: true,
      error: null,
      resumePreview: null,
      greeting: "",
      greetingSource: "default",
      trackId: selectedTrackId ?? job.bestTrackId ?? null,
    }
  }
  return stubs
}

export default function BatchDeliverModal(props: BatchDeliverModalProps) {
  if (!props.open) return null
  return <BatchDeliverDialogContent {...props} />
}

function BatchDeliverDialogContent({
  mode,
  platform,
  jobs,
  selectedTrackId = null,
  configuredMaxCount,
  activeSnapshot = null,
  statusDelayed = false,
  onOpenConfig,
  onVerifySelectedJobs,
  onStarted,
  onStopRequested,
  onClose,
}: BatchDeliverModalProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null)
  const titleId = useId()
  const pressedOutsideRef = useRef(false)
  const uncertainRun = useRef<string | null>(null)

  const desc = getPlatformDescriptor(platform)
  const isBoss = desc.deliveryMode === "CHAT_GREETING"
  const isQuickChat = desc.deliveryMode === "QUICK_CHAT"

  const initialLimit = clampInt(
    configuredMaxCount,
    COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.default,
    COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.min,
    UNRESTRICTED_LIMIT_MAX
  )

  const { candidateJobs, hardExcluded } = useMemo(() => {
    const candidates: BossJob[] = []
    const excluded: Array<{ job: BossJob; reason: string }> = []
    for (const job of jobs) {
      const reason = getBatchDeliveryExclusionReason(job)
      if (reason) {
        excluded.push({ job, reason })
      } else {
        candidates.push(job)
      }
    }
    return { candidateJobs: candidates, hardExcluded: excluded }
  }, [jobs])

  const [viewMode, setViewMode] = useState<"review" | "monitor">(mode)
  const [batchLimit, setBatchLimit] = useState<number>(initialLimit)
  const [unrestrictedLimits, setUnrestrictedLimits] = useState(initialLimit > MAX_MANUAL_BATCH_LIMIT)
  const [dailyLimit, setDailyLimit] = useState<number | null>(null)
  const [todayDeliveredCount, setTodayDeliveredCount] = useState<number | null>(null)

  const [checkedIds, setCheckedIds] = useState<Set<number>>(() => buildQuickSelection(candidateJobs, initialLimit))
  const [expandedIds, setExpandedIds] = useState<Set<number>>(() => new Set())
  const [bossMetaMap, setBossMetaMap] = useState<Record<number, BossPreparedMeta>>(() =>
    buildInitialBossMeta(candidateJobs, isBoss && mode === "review", selectedTrackId)
  )
  const [bossDefaultSayHi, setBossDefaultSayHi] = useState("")
  const [sendImgResume, setSendImgResume] = useState(false)
  const [platformConfigLoaded, setPlatformConfigLoaded] = useState(() => mode === "monitor")
  const [starting, setStarting] = useState(false)
  const [stopping, setStopping] = useState(false)
  const [startError, setStartError] = useState<string | null>(null)

  // 打开原生 <dialog>（遵循 Modern Web Guidance）
  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog) return
    if (!dialog.open) {
      dialog.showModal()
    }
    return () => {
      if (dialog.open) {
        dialog.close()
      }
    }
  }, [])

  // 审核模式下加载平台最新配置与 Boss 简历/开场白快照
  useEffect(() => {
    if (viewMode !== "review") return
    const controller = new AbortController()
    const init = async () => {
      let fallbackSayHi = ""
      let defaultSendImg = false
      let resolvedBatchLimit = initialLimit
      let isUnrestricted = false

      try {
        const [cfgRes, statusRes, modeRes] = await Promise.allSettled([
          fetch(`${API_BASE}/api/${desc.apiPrefix}/config`, { signal: controller.signal, cache: "no-store" }),
          fetch(`${API_BASE}/api/${desc.apiPrefix}/monitor/status`, { signal: controller.signal, cache: "no-store" }),
          fetchPlatformLimitsMode(controller.signal),
        ])
        if (controller.signal.aborted) return

        isUnrestricted = modeRes.status === "fulfilled" && modeRes.value?.unrestricted === true

        if (cfgRes.status === "fulfilled" && cfgRes.value.ok) {
          const rawCfg = await cfgRes.value.json().catch(() => ({}))
          const cfg = rawCfg?.config ?? rawCfg?.data ?? rawCfg ?? {}
          resolvedBatchLimit = clampInt(
            cfg.manualBatchDeliverLimit,
            initialLimit,
            COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.min,
            UNRESTRICTED_LIMIT_MAX
          )
          const rawDaily = isBoss ? cfg.dailyGreetLimit : cfg.dailyDeliverLimit
          if (typeof rawDaily === "number" && Number.isFinite(rawDaily) && rawDaily > 0) {
            setDailyLimit(rawDaily)
          }
          if (isBoss) {
            fallbackSayHi = typeof cfg.sayHi === "string" ? cfg.sayHi.trim() : ""
            defaultSendImg = Number(cfg.sendImgResume ?? 0) === 1
          }
        }

        if (statusRes.status === "fulfilled" && statusRes.value.ok) {
          const st = await statusRes.value.json().catch(() => ({}))
          const count = st?.todayDeliveredCount ?? st?.status?.todayDeliveredCount
          if (typeof count === "number" && Number.isFinite(count)) {
            setTodayDeliveredCount(count)
          }
        }
      } catch {
        if (controller.signal.aborted) return
      }

      if (controller.signal.aborted) return
      setUnrestrictedLimits(isUnrestricted || resolvedBatchLimit > MAX_MANUAL_BATCH_LIMIT)
      setBatchLimit(resolvedBatchLimit)
      setCheckedIds((prev) => {
        if (prev.size <= resolvedBatchLimit) return prev
        const trimmed = new Set<number>()
        for (const id of prev) {
          if (trimmed.size >= resolvedBatchLimit) break
          trimmed.add(id)
        }
        return trimmed
      })
      if (isBoss) {
        setBossDefaultSayHi(fallbackSayHi)
        setSendImgResume(defaultSendImg)
      }
      setPlatformConfigLoaded(true)

      if (!isBoss || candidateJobs.length === 0) return

      for (let start = 0; start < candidateJobs.length; start += 4) {
        if (controller.signal.aborted) return
        const chunk = candidateJobs.slice(start, start + 4)
        await Promise.all(
          chunk.map(async (job) => {
            const trackId = selectedTrackId ?? job.bestTrackId ?? null
            const trackQs = trackId != null && trackId > 0 ? `?trackId=${trackId}` : ""
            try {
              const [previewRes, reportRes] = await Promise.allSettled([
                fetchBossResumePreview({ jobId: job.id, resumeId: null, trackId }, controller.signal),
                fetch(`${API_BASE}/api/scoring/boss/jobs/${job.id}/ai-report${trackQs}`, {
                  signal: controller.signal,
                  cache: "no-store",
                }).then((r) => (r.ok ? r.json().catch(() => null) : null)),
              ])
              if (controller.signal.aborted) return

              const preview = previewRes.status === "fulfilled" ? previewRes.value : null
              const previewErr =
                previewRes.status === "rejected"
                  ? previewRes.reason instanceof Error
                    ? previewRes.reason.message
                    : "简历预览失败"
                  : null
              const reportPayload = reportRes.status === "fulfilled" ? reportRes.value : null
              const directGreeting = preview?.directGreetingText?.trim() || ""
              const isJobTailored = preview?.source === "JOB_TAILORED"
              const aiTailored =
                (reportPayload?.report?.evaluated || reportPayload?.hasReport) &&
                typeof reportPayload?.report?.tailoredGreeting === "string"
                  ? reportPayload.report.tailoredGreeting.trim()
                  : ""

              let greeting = fallbackSayHi
              let greetingSource: BossPreparedMeta["greetingSource"] = "default"
              if (isJobTailored && directGreeting) {
                greeting = directGreeting
                greetingSource = "job_tailored"
              } else if (aiTailored) {
                greeting = aiTailored
                greetingSource = "ai_deep"
              } else if (directGreeting) {
                greeting = directGreeting
                greetingSource = "default"
              }

              setBossMetaMap((prev) => ({
                ...prev,
                [job.id]: {
                  loading: false,
                  error: preview ? null : previewErr || "暂时无法匹配简历快照",
                  resumePreview: preview,
                  greeting,
                  greetingSource,
                  trackId: preview?.selection?.trackId ?? trackId,
                },
              }))
            } catch {
              if (controller.signal.aborted) return
              setBossMetaMap((prev) => ({
                ...prev,
                [job.id]: {
                  loading: false,
                  error: "预览简历或招呼语失败",
                  resumePreview: null,
                  greeting: fallbackSayHi,
                  greetingSource: "default",
                  trackId,
                },
              }))
            }
          })
        )
      }
    }

    void init()
    return () => controller.abort()
  }, [viewMode, candidateJobs, desc.apiPrefix, initialLimit, isBoss, selectedTrackId])

  const selectedQueue = useMemo(
    () => candidateJobs.filter((j) => checkedIds.has(j.id)),
    [candidateJobs, checkedIds]
  )

  const bossLoadingAny = useMemo(
    () => !platformConfigLoaded || (isBoss && selectedQueue.some((j) => bossMetaMap[j.id]?.loading)),
    [platformConfigLoaded, isBoss, selectedQueue, bossMetaMap]
  )

  const bossBlockingErrors = useMemo(() => {
    if (!isBoss) return []
    const issues: string[] = []
    for (const j of selectedQueue) {
      const meta = bossMetaMap[j.id]
      if (!meta || meta.loading) continue
      if (!meta.resumePreview?.selection) {
        issues.push(`「${j.jobName || "未命名岗位"}」缺少简历快照`)
      } else if (!meta.greeting.trim()) {
        issues.push(`「${j.jobName || "未命名岗位"}」缺少打招呼正文`)
      }
    }
    return issues
  }, [isBoss, selectedQueue, bossMetaMap])

  const bossHasAnyImage = useMemo(
    () => isBoss && selectedQueue.some((j) => Boolean(bossMetaMap[j.id]?.resumePreview?.hasImage)),
    [isBoss, selectedQueue, bossMetaMap]
  )

  const remainingDailyRef = useMemo(() => {
    if (dailyLimit == null || todayDeliveredCount == null) return null
    return Math.max(0, dailyLimit - todayDeliveredCount)
  }, [dailyLimit, todayDeliveredCount])

  const exceedsDailyRef = remainingDailyRef != null && selectedQueue.length > remainingDailyRef

  const canStart =
    viewMode === "review" &&
    !starting &&
    activeSnapshot?.state !== "RUNNING" &&
    selectedQueue.length > 0 &&
    selectedQueue.length <= batchLimit &&
    !bossLoadingAny &&
    bossBlockingErrors.length === 0

  const handleStartBatch = async () => {
    if (!canStart) return
    setStarting(true)
    setStartError(null)
    const runId = uncertainRun.current ?? Array.from(crypto.getRandomValues(new Uint32Array(4)), (value) => value.toString(16).padStart(8, "0")).join("")
    try {
      const items = selectedQueue.map((job) => {
        if (!isBoss) {
          return {
            jobId: job.id,
            trackId: selectedTrackId ?? job.bestTrackId ?? null,
            jobName: job.jobName || null,
            companyName: job.companyName || null,
            salary: job.salary || null,
          }
        }
        const meta = bossMetaMap[job.id]
        return {
          jobId: job.id,
          jobName: job.jobName || null,
          companyName: job.companyName || null,
          salary: job.salary || null,
          customGreeting: meta.greeting.trim(),
          sendImgResume: Boolean(sendImgResume && meta.resumePreview?.hasImage),
          allowRepeatChat: false,
          trackId: meta.resumePreview?.selection.trackId ?? meta.trackId ?? null,
          expectedResume: meta.resumePreview?.selection,
        }
      })
      const submit = (waitForBrowser: boolean) => fetch(`${API_BASE}/api/scoring/${platform}/batch-deliver/start`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ items, runId, waitForBrowser }),
        signal: AbortSignal.timeout(8000),
      })
      uncertainRun.current = runId
      let res = await submit(false)
      let data = await res.json().catch(() => null)
      if (res.status === 409 && data?.canWait && window.confirm("浏览器正在忙。是否允许本批每个岗位轮到时最多等待 20 秒？超时的岗位会跳过。")) {
        res = await submit(true)
        data = await res.json().catch(() => null)
      }
      if (res.status >= 400 && res.status < 500) {
        uncertainRun.current = null
        setStartError(data?.message || "启动后台批量投递失败，请检查所选岗位")
        return
      }
      if (!res.ok || !data?.success || data.snapshot?.runId !== runId) {
        throw new Error("未收到本批次的启动结果")
      }
      uncertainRun.current = null
      onStarted(data.snapshot)
      onClose()
    } catch {
      const statusTimeout = createTimeoutSignal(new AbortController().signal, 4000)
      try {
        const status = await fetchBatchDeliverStatus(platform, statusTimeout.signal)
        if (status.runId === runId) {
          uncertainRun.current = null
          onStarted(status)
          onClose()
        } else {
          setStartError("未查到本批次的启动记录，请确认后再重新发起")
        }
      } catch {
        setStartError("暂时无法核对是否已启动，请先返回岗位列表查看后台进度")
      } finally {
        statusTimeout.cleanup()
      }
    } finally {
      setStarting(false)
    }
  }

  const handleStopClick = async () => {
    if (stopping || !activeSnapshot?.runId) return
    setStopping(true)
    try {
      await onStopRequested(activeSnapshot.runId)
    } finally {
      setStopping(false)
    }
  }

  const toggleItemChecked = (id: number) => {
    setCheckedIds((prev) => {
      const next = new Set(prev)
      if (next.has(id)) {
        next.delete(id)
      } else if (next.size < batchLimit) {
        next.add(id)
      }
      return next
    })
  }

  const keepFirstWithinLimit = () => {
    setCheckedIds(buildQuickSelection(candidateJobs, batchLimit))
  }

  const snapshot = activeSnapshot
  const isRunning = viewMode === "monitor" && snapshot?.state === "RUNNING"
  const overLimit = candidateJobs.length > batchLimit
  const highVolumeBatch = selectedQueue.length > SOFT_WARN_MANUAL_BATCH_LIMIT

  const isPointerOutsideDialog = (e: React.PointerEvent<HTMLDialogElement>, dialog: HTMLDialogElement) => {
    const r = dialog.getBoundingClientRect()
    return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom
  }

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
      className="fixed inset-0 m-auto w-[min(700px,calc(100vw-2rem))] max-h-[88vh] rounded-2xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#171d29] p-0 text-foreground shadow-2xl overflow-hidden backdrop:bg-slate-950/45 dark:backdrop:bg-black/65"
    >
      <div className="celadon-corners relative flex max-h-[88vh] flex-col">
        {/* 顶栏 */}
        <div className="flex items-start justify-between gap-3 border-b border-[#d7e0ec]/80 dark:border-white/10 px-5 py-4 shrink-0">
          <div className="min-w-0">
            <div className="flex flex-wrap items-center gap-2">
              <span className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-primary/15 text-primary">
                <Send className="h-3.5 w-3.5" />
              </span>
              <h1 id={titleId} className="text-base font-bold text-foreground truncate">
                {viewMode === "review"
                  ? `批量确认${desc.deliverActionLabel}（${desc.displayName}）`
                  : `后台批量${desc.deliverActionLabel}进度（${desc.displayName}）`}
              </h1>
              {viewMode === "review" && (
                <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-[11px] font-medium text-muted-foreground tabular-nums">
                  单次上限 {batchLimit} 岗
                </span>
              )}
              {viewMode === "review" && todayDeliveredCount != null && dailyLimit != null && (
                <span className="rounded-full bg-teal-500/12 px-2 py-0.5 text-[11px] font-medium text-teal-800 dark:text-teal-300 tabular-nums">
                  今日已发 {todayDeliveredCount} / {dailyLimit}
                </span>
              )}
            </div>
            <p className="mt-1 text-xs text-muted-foreground">
              {viewMode === "review"
                ? "后端单线程异步串行执行 · 每条间随机停顿 1–2 秒 · 可随时转入后台切页不中断 · 遇滑块/额度上限自动熔断"
                : isRunning
                ? "正在后端异步串行执行，你可以随时关闭窗口或切去其他页面，进度条会在岗位列表上方持续同步"
                : "本批后台队列已结束，可查看逐条发送结果"}
            </p>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label={isRunning ? "最小化至后台继续运行" : "关闭批量投递窗口"}
            title={isRunning ? "关闭窗口并在后台继续运行" : "关闭"}
            className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground transition-colors"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* 滚动主体 */}
        <div className="flex-1 overflow-y-auto px-5 py-4 space-y-3.5 text-xs">
          {viewMode === "monitor" && snapshot && (
            <>
              <div className="rounded-xl border border-primary/30 bg-primary/[0.06] p-3.5 space-y-2">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2 font-semibold text-foreground">
                    {snapshot.state === "RUNNING" ? (
                      <Loader2 className="h-4 w-4 animate-spin text-primary" />
                    ) : snapshot.state === "CIRCUIT_BROKEN" ? (
                      <ShieldAlert className="h-4 w-4 text-amber-600 dark:text-amber-400" />
                    ) : (
                      <CheckCircle2 className="h-4 w-4 text-emerald-600 dark:text-emerald-400" />
                    )}
                    <span>
                      {snapshot.state === "RUNNING"
                        ? snapshot.stopRequested
                          ? `正在等待当前条收尾并停止（${snapshot.processed} / ${snapshot.total}）`
                          : snapshot.waitingNext
                          ? `后台串行中（${snapshot.processed} / ${snapshot.total}）· 1–2 秒间隔后继续下一条…`
                          : `后台串行中（${snapshot.processed} / ${snapshot.total}）${snapshot.currentJobName ? ` · 正在处理：${snapshot.currentJobName}` : ""}`
                        : snapshot.state === "STOPPED"
                        ? "已按要求手动停止后台队列"
                        : snapshot.state === "CIRCUIT_BROKEN"
                        ? "队列已触发安全熔断并暂停"
                        : "本批后台串行投递已结束"}
                    </span>
                  </div>
                  <div className="flex flex-wrap items-center gap-2.5 text-[11.5px] tabular-nums">
                    <span className="text-emerald-700 dark:text-emerald-300 font-medium">
                      {platform === "boss" ? `打招呼成功 ${snapshot.successCount}` : `成功 ${snapshot.successCount}`}
                    </span>
                    {(snapshot.imageSentCount ?? 0) > 0 && (
                      <span className="text-teal-700 dark:text-teal-300 font-medium">图简已发 {snapshot.imageSentCount}</span>
                    )}
                    {(snapshot.imageUnconfirmedCount ?? 0) > 0 && (
                      <span className="text-amber-700 dark:text-amber-300 font-medium">图简待核对 {snapshot.imageUnconfirmedCount}</span>
                    )}
                    {(snapshot.imageFailedCount ?? 0) > 0 && (
                      <span className="text-orange-700 dark:text-orange-300 font-medium">图简失败 {snapshot.imageFailedCount}</span>
                    )}
                    {snapshot.failedCount > 0 && (
                      <span className="text-rose-700 dark:text-rose-300 font-medium">失败/待核对 {snapshot.failedCount}</span>
                    )}
                    {snapshot.skippedCount > 0 && (
                      <span className="text-muted-foreground">未发 {snapshot.skippedCount}</span>
                    )}
                  </div>
                </div>
                <div className="h-1.5 w-full overflow-hidden rounded-full bg-slate-200/80 dark:bg-white/10">
                  <div
                    className="h-full rounded-full bg-primary transition-all duration-300"
                    style={{
                      width: `${snapshot.total > 0 ? Math.round((snapshot.processed / snapshot.total) * 100) : 0}%`,
                    }}
                  />
                </div>
                {statusDelayed && (
                  <p role="status" className="text-muted-foreground">进度暂时无法刷新，正在重试连接。</p>
                )}
              </div>

              {snapshot.circuitBreakReason && (
                <div className="flex items-start gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-900 dark:text-amber-200 leading-5">
                  <ShieldAlert className="h-4 w-4 shrink-0 mt-0.5 text-amber-600 dark:text-amber-400" />
                  <span>{snapshot.circuitBreakReason}</span>
                </div>
              )}

              <div className="space-y-2">
                {snapshot.items.map((item) => (
                  <div
                    key={item.jobId}
                    className={`rounded-xl border px-3.5 py-2.5 transition-colors ${
                      item.status === "SUCCESS" && item.imageResumeWarning
                        ? "border-amber-500/40 bg-amber-500/[0.08]"
                        : item.status === "SUCCESS"
                        ? "border-emerald-500/35 bg-emerald-500/[0.06]"
                        : item.status === "FAILED" || item.status === "UNCONFIRMED"
                        ? "border-rose-500/35 bg-rose-500/[0.06]"
                        : item.status === "SENDING"
                        ? "border-primary/50 bg-primary/[0.06]"
                        : "border-slate-200/80 dark:border-white/10 bg-white dark:bg-white/[0.02]"
                    }`}
                  >
                    <div className="flex items-start gap-2.5">
                      <span className="mt-0.5 shrink-0">
                        {item.status === "SENDING" ? (
                          <Loader2 className="h-4 w-4 animate-spin text-primary" />
                        ) : item.status === "SUCCESS" && item.imageResumeWarning ? (
                          <AlertTriangle className="h-4 w-4 text-amber-600 dark:text-amber-400" />
                        ) : item.status === "SUCCESS" ? (
                          <CheckCircle2 className="h-4 w-4 text-emerald-600 dark:text-emerald-400" />
                        ) : item.status === "FAILED" || item.status === "UNCONFIRMED" ? (
                          <XCircle className="h-4 w-4 text-rose-600 dark:text-rose-400" />
                        ) : item.status === "SKIPPED" ? (
                          <SkipForward className="h-4 w-4 text-slate-400" />
                        ) : (
                          <Clock className="h-4 w-4 text-slate-400" />
                        )}
                      </span>
                      <div className="min-w-0 space-y-1">
                        <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5">
                          <span className="font-semibold text-foreground truncate max-w-[260px]">
                            {item.jobName || `岗位 #${item.jobId}`}
                          </span>
                          {item.companyName && (
                            <span className="text-muted-foreground truncate max-w-[180px]">{item.companyName}</span>
                          )}
                          {item.salary && (
                            <span className="font-semibold text-emerald-700 dark:text-emerald-400 tabular-nums privacy-mask-strong">
                              {item.salary}
                            </span>
                          )}
                        </div>
                        {item.message && (
                          <p
                            className={`text-[11px] leading-4 ${
                              item.status === "SUCCESS" && item.imageResumeWarning
                                ? "text-amber-800 dark:text-amber-200"
                                : item.status === "SUCCESS"
                                ? "text-emerald-700 dark:text-emerald-300"
                                : item.status === "FAILED" || item.status === "UNCONFIRMED"
                                ? "text-rose-700 dark:text-rose-300"
                                : "text-muted-foreground"
                            }`}
                          >
                            {item.message}
                          </p>
                        )}
                      </div>
                    </div>
                  </div>
                ))}
              </div>
            </>
          )}

          {viewMode === "review" && (
            <>
              {hardExcluded.length > 0 && (
                <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/[0.03] px-3 py-2 text-[11.5px] text-muted-foreground">
                  已自动剔除 <strong>{hardExcluded.length}</strong> 个不符合投递条件的岗位（
                  {hardExcluded
                    .slice(0, 3)
                    .map((x) => `${x.job.jobName || "未命名"}：${x.reason}`)
                    .join("；")}
                  {hardExcluded.length > 3 ? " 等" : ""}）。
                </div>
              )}

              {(() => {
                const unseenCandidates = candidateJobs.filter(
                  (job) => checkedIds.has(job.id) && job.observationStatus === "UNSEEN_RECENTLY"
                )
                if (unseenCandidates.length === 0) return null
                return (
                  <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/35 bg-amber-500/[0.08] px-3 py-2 text-[11.5px] text-amber-900 dark:text-amber-200">
                    <span className="flex items-start gap-1.5 min-w-0">
                      <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5 text-amber-600 dark:text-amber-400" />
                      <span>
                        已勾选岗位中包含 <strong>{unseenCandidates.length}</strong> 个「近期未见」岗位（可能已下架）。投递打开原页时如确认停招会自动标记停招并顺滑跳过；也可按需先核验是否下架。
                      </span>
                    </span>
                    {onVerifySelectedJobs && (
                      <button
                        type="button"
                        onClick={() => onVerifySelectedJobs(unseenCandidates)}
                        className="text-xs font-medium underline underline-offset-2 hover:opacity-80 shrink-0 cursor-pointer"
                      >
                        先核验这 {unseenCandidates.length} 岗
                      </button>
                    )}
                  </div>
                )
              })()}

              {overLimit && (
                <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-900 dark:text-amber-200">
                  <span className="flex flex-wrap items-center gap-1.5">
                    <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
                    <span>
                      当前候选共 {candidateJobs.length} 岗，超过当前防风控单次上限（{batchLimit} 岗，免费本地软件、仅用于防封保护；
                      {onOpenConfig ? (
                        <button
                          type="button"
                          onClick={() => {
                            onClose()
                            onOpenConfig()
                          }}
                          className="mx-0.5 font-semibold underline underline-offset-2 hover:opacity-80 cursor-pointer"
                        >
                          点此去「平台配置」调整
                        </button>
                      ) : (
                        "可在「平台配置」中调整"
                      )}
                      {unrestrictedLimits ? "，已解除默认上限" : `，默认最高 ${MAX_MANUAL_BATCH_LIMIT} 岗，`}
                      {!unrestrictedLimits && (
                        <Link
                          href="/env-config?tab=collection"
                          onClick={onClose}
                          className="font-semibold underline underline-offset-2 hover:opacity-80"
                        >
                          系统设置可解除上限
                        </Link>
                      )}
                      ）。
                    </span>
                  </span>
                  <button
                    type="button"
                    onClick={keepFirstWithinLimit}
                    className="text-xs font-medium underline hover:opacity-80 shrink-0"
                  >
                    选中前 {batchLimit} 个
                  </button>
                </div>
              )}

              {(highVolumeBatch || exceedsDailyRef) && (
                <div className="flex items-start gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-900 dark:text-amber-200 leading-5">
                  <ShieldAlert className="h-4 w-4 shrink-0 mt-0.5 text-amber-600 dark:text-amber-400" />
                  <div className="space-y-0.5">
                    {highVolumeBatch && (
                      <p>
                        本次勾选超过 {SOFT_WARN_MANUAL_BATCH_LIMIT} 岗，如遇安全验证或额度上限队列会自动熔断暂停，请留意受控浏览器状态。
                      </p>
                    )}
                    {exceedsDailyRef && remainingDailyRef != null && (
                      <p>
                        提醒：当前勾选（{selectedQueue.length} 岗）超过今日参考剩余额度（剩 {remainingDailyRef} 岗），高频外发会增加验证概率。
                      </p>
                    )}
                  </div>
                </div>
              )}

              {startError && (
                <div role="alert" className="rounded-xl border border-rose-500/35 bg-rose-500/10 px-3 py-2 text-[11.5px] text-rose-700 dark:text-rose-300">
                  {startError}
                </div>
              )}

              {!isBoss && candidateJobs.length > 0 && (
                <p className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.03] px-3 py-2 text-[11.5px] leading-5 text-muted-foreground">
                  {isQuickChat
                    ? `${desc.displayName}将在后台依次通过受控浏览器点击「聊一聊」发送平台默认招呼语，如某条需手动编辑首句可先取消勾选。`
                    : `${desc.displayName}将在后台依次通过受控浏览器提交在线简历申请，如某条需手动切换附件可先取消勾选。`}
                </p>
              )}

              {isBoss && candidateJobs.length > 0 && (
                <div className="rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-[#0d111a]/70 px-3.5 py-2.5 flex flex-wrap items-center justify-between gap-2">
                  <label
                    className={`flex items-center gap-2 ${
                      bossHasAnyImage ? "cursor-pointer text-foreground" : "opacity-60 cursor-not-allowed text-muted-foreground"
                    }`}
                  >
                    <input
                      type="checkbox"
                      checked={sendImgResume && bossHasAnyImage}
                      disabled={!bossHasAnyImage || bossLoadingAny}
                      onChange={(e) => setSendImgResume(e.target.checked)}
                      className="h-3.5 w-3.5 rounded accent-[#00BEBD]"
                    />
                    <ImageIcon className="h-3.5 w-3.5 text-slate-500" />
                    <span>发完文字后自动附带对应简历图片（仅对已配置图片简历的岗位生效）</span>
                  </label>
                  <span className="text-[11px] text-muted-foreground">批量模式默认跳过曾聊过岗位</span>
                </div>
              )}

              {bossBlockingErrors.length > 0 && (
                <div className="rounded-xl border border-rose-500/35 bg-rose-500/10 px-3 py-2 text-[11.5px] text-rose-700 dark:text-rose-300 space-y-1">
                  <p className="font-medium">以下已勾选岗位尚不可直接发送（可展开填写招呼语或先取消勾选）：</p>
                  <p>
                    {bossBlockingErrors.slice(0, 3).join("；")}
                    {bossBlockingErrors.length > 3 ? " 等" : ""}
                  </p>
                  {!bossDefaultSayHi && (
                    <p>
                      尚未配置 Boss 默认打招呼语，可先去{" "}
                      <Link href="/boss" onClick={onClose} className="underline font-medium">
                        Boss 平台配置
                      </Link>{" "}
                      填写默认底稿。
                    </p>
                  )}
                </div>
              )}

              {candidateJobs.length === 0 ? (
                <div className="rounded-xl border border-dashed border-slate-300 dark:border-white/15 py-8 text-center text-muted-foreground">
                  当前勾选的岗位暂无符合批量{desc.deliverActionLabel}条件的记录。
                </div>
              ) : (
                <div className="space-y-2">
                  {candidateJobs.map((job) => {
                    const isChecked = checkedIds.has(job.id)
                    const veto = Boolean(job.aiDeep?.vetoTriggered || job.preScreen?.vetoTriggered)
                    const crossDup = hasDeliveredCrossPlatformMatch(job)
                    const meta = bossMetaMap[job.id]
                    const expanded = expandedIds.has(job.id)
                    const disableCheck = !isChecked && checkedIds.size >= batchLimit

                    return (
                      <div
                        key={job.id}
                        className={`rounded-xl border px-3.5 py-2.5 transition-colors ${
                          isChecked
                            ? "border-slate-200/90 dark:border-white/15 bg-white dark:bg-white/[0.03]"
                            : "border-slate-200/60 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.01] opacity-65"
                        }`}
                      >
                        <div className="flex items-start justify-between gap-2.5">
                          <div className="flex items-start gap-2.5 min-w-0">
                            <input
                              type="checkbox"
                              checked={isChecked}
                              disabled={disableCheck}
                              onChange={() => toggleItemChecked(job.id)}
                              aria-label={`选择 ${job.jobName || "岗位"}`}
                              className="mt-1 h-3.5 w-3.5 rounded accent-primary shrink-0 cursor-pointer disabled:cursor-not-allowed"
                            />
                            <div className="min-w-0 space-y-1">
                              <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5">
                                <span className="font-semibold text-foreground truncate max-w-[260px]">
                                  {job.jobName || "未命名岗位"}
                                </span>
                                <span className="text-muted-foreground truncate max-w-[180px]">
                                  {job.companyName || "未知公司"}
                                </span>
                                {job.salary && (
                                  <span className="font-semibold text-emerald-700 dark:text-emerald-400 tabular-nums privacy-mask-strong">
                                    {job.salary}
                                  </span>
                                )}
                              </div>

                              <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
                                {veto && (
                                  <span className="rounded-full bg-rose-500/12 px-2 py-0.5 text-rose-700 dark:text-rose-300 font-medium">
                                    命中红线（默认跳过）
                                  </span>
                                )}
                                {crossDup && (
                                  <span className="rounded-full bg-amber-500/15 px-2 py-0.5 text-amber-800 dark:text-amber-300 font-medium">
                                    已在其他平台投过该公司（默认跳过）
                                  </span>
                                )}
                                {isBoss && meta && (
                                  meta.loading ? (
                                    <span className="inline-flex items-center gap-1 text-muted-foreground">
                                      <Loader2 className="h-3 w-3 animate-spin" />
                                      正在匹配简历与开场白…
                                    </span>
                                  ) : meta.error ? (
                                    <span className="text-rose-700 dark:text-rose-300">{meta.error}</span>
                                  ) : (
                                    <>
                                      <span className="inline-flex items-center gap-1 rounded-full bg-teal-500/12 px-2 py-0.5 text-teal-800 dark:text-teal-300 privacy-mask-strong">
                                        <FileText className="h-3 w-3" />
                                        {resumeSourceLabel(meta.resumePreview?.source)}
                                        {meta.resumePreview?.title ? ` · ${meta.resumePreview.title}` : ""}
                                      </span>
                                      <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-slate-600 dark:text-slate-300">
                                        {greetingSourceLabel(meta.greetingSource)}
                                      </span>
                                      {meta.resumePreview?.hasImage && sendImgResume && (
                                        <span className="rounded-full bg-blue-500/12 px-2 py-0.5 text-blue-700 dark:text-blue-300">
                                          附图片简历
                                        </span>
                                      )}
                                    </>
                                  )
                                )}
                              </div>
                            </div>
                          </div>

                          {isBoss && meta && !meta.loading && (
                            <button
                              type="button"
                              onClick={() =>
                                setExpandedIds((prev) => {
                                  const next = new Set(prev)
                                  if (next.has(job.id)) next.delete(job.id)
                                  else next.add(job.id)
                                  return next
                                })
                              }
                              className="inline-flex items-center gap-0.5 rounded-lg border border-slate-200 dark:border-white/15 px-2 py-1 text-[11px] text-muted-foreground hover:text-foreground shrink-0"
                            >
                              {expanded ? "收起" : "看开场白"}
                              {expanded ? <ChevronUp className="h-3 w-3" /> : <ChevronDown className="h-3 w-3" />}
                            </button>
                          )}
                        </div>

                        {isBoss && expanded && meta && (
                          <div className="mt-2.5 pl-6 space-y-1">
                            <textarea
                              rows={3}
                              value={meta.greeting}
                              onChange={(e) => {
                                const val = e.target.value
                                setBossMetaMap((prev) => ({
                                  ...prev,
                                  [job.id]: {
                                    ...prev[job.id],
                                    greeting: val,
                                    greetingSource: "manual",
                                  },
                                }))
                              }}
                              placeholder="请输入准备发给该 HR 的打招呼正文（所见即所发）"
                              className="w-full rounded-lg border border-slate-300 dark:border-white/15 bg-slate-50 focus:bg-white dark:bg-[#0d111a] px-2.5 py-1.5 text-xs leading-5 text-foreground focus:outline-none focus:ring-2 focus:ring-primary/30 privacy-mask"
                            />
                            <div className="flex justify-between text-[10.5px] text-muted-foreground">
                              <span>所见即所发，微调后仅作用于本条岗位</span>
                              <span className="tabular-nums">{meta.greeting.trim().length} 字</span>
                            </div>
                          </div>
                        )}
                      </div>
                    )
                  })}
                </div>
              )}
            </>
          )}
        </div>

        {/* 底栏 */}
        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc]/80 dark:bg-[#101520] px-5 py-3 shrink-0">
          <span className="text-[11px] text-muted-foreground">
            {isRunning
              ? "关闭窗口不会中断后台发送"
              : viewMode === "review"
              ? (unrestrictedLimits ? "单次上限可在当前「平台配置」中自定义（已解除默认上限，风险自负）" : "单次上限可在当前「平台配置」中调整（默认 1–30）")
              : "已发送岗位会自动同步到投后追踪"}
          </span>
          <div className="flex items-center gap-2">
            {viewMode === "review" && (
              <>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  autoFocus
                  disabled={starting}
                  onClick={onClose}
                  className="h-9 rounded-xl px-4 text-xs"
                >
                  取消
                </Button>
                <Button
                  type="button"
                  size="sm"
                  disabled={!canStart}
                  onClick={() => void handleStartBatch()}
                  className="h-9 rounded-xl px-4 text-xs font-semibold bg-primary hover:bg-primary/90 text-primary-foreground shadow-sm"
                >
                  {starting || bossLoadingAny ? (
                    <>
                      <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                      {starting ? "启动后台队列…" : "准备预览中…"}
                    </>
                  ) : (
                    <>
                      <Send className="mr-1.5 h-3.5 w-3.5" />
                      确认并后台串行{desc.deliverActionLabel}（{selectedQueue.length}）
                    </>
                  )}
                </Button>
              </>
            )}

            {viewMode === "monitor" && isRunning && (
              <>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  autoFocus
                  onClick={onClose}
                  className="h-9 rounded-xl px-4 text-xs"
                >
                  <Minimize2 className="mr-1.5 h-3.5 w-3.5" />
                  转入后台运行
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="destructive"
                  disabled={stopping || Boolean(snapshot?.stopRequested)}
                  onClick={() => void handleStopClick()}
                  className="h-9 rounded-xl px-4 text-xs font-semibold"
                >
                  <PauseCircle className="mr-1.5 h-3.5 w-3.5" />
                  {snapshot?.stopRequested ? "正在停止…" : "立即停止"}
                </Button>
              </>
            )}

            {viewMode === "monitor" && !isRunning && (
              <Button
                type="button"
                size="sm"
                autoFocus
                onClick={onClose}
                className="h-9 rounded-xl px-5 text-xs font-semibold bg-primary hover:bg-primary/90 text-primary-foreground"
              >
                关闭（成功 {snapshot?.successCount ?? 0} 岗）
              </Button>
            )}
          </div>
        </div>
      </div>
    </dialog>
  )
}
