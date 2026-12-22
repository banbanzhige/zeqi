"use client"

import { useCallback, useEffect, useId, useRef, useState } from "react"
import { createPortal } from "react-dom"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Select } from "@/components/ui/select"
import { InlineConfirm } from "@/components/ui/inline-confirm"
import { usePrivacy } from "@/app/components/PrivacyProvider"
import { API_BASE } from "@/lib/api"
import { type PlatformId } from "@/lib/platforms"
import {
  ArrowUpRight,
  Check,
  CheckCircle2,
  ChevronDown,
  Copy,
  History,
  ImagePlus,
  Loader2,
  MessageSquarePlus,
  Plus,
  RefreshCw,
  ScanText,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  X,
} from "lucide-react"

export type IntelImage = {
  fileName: string
  originalName?: string
  mimeType?: string
  sizeBytes?: number
  url: string
}

export type IntelQaAnswer = {
  category?: string
  question: string
  purpose?: string
  answer?: string
  resolved?: boolean
}

export type StructuredIntelFacts = {
  monthlySalaryK?: number | null
  salaryMonths?: number | null
  annualBonusK?: number | null
  probationDiscountPct?: number | null
  probationMonths?: number | null
  workSchedule?: string | null
  weeklyWorkHours?: number | null
  commuteMinutesOneWay?: number | null
  teamSize?: string | null
  reportTo?: string | null
  conversionRate?: string | null
  benefitsSummary?: string | null
  offerDeadline?: string | null
  otherTerms?: string | null
}

export type JobIntelLog = {
  id: number
  platform: string
  jobKey: string
  sourceRowId?: number
  sourceType: string
  sourceTypeLabel: string
  title?: string
  content?: string
  qaAnswers: IntelQaAnswer[]
  structuredFacts?: StructuredIntelFacts | null
  images?: IntelImage[]
  createdAt?: string
  updatedAt?: string
}

export type GuidedQuestion = {
  category: string
  question: string
  purpose?: string
  fromAi: boolean
  answered: boolean
  latestAnswer?: string | null
}

export type DimensionDelta = {
  key: string
  label: string
  previousStatus?: string
  currentStatus?: string
  previousScore?: number | null
  currentScore?: number | null
  delta?: number | null
  newlyIlluminated: boolean
  currentReason?: string | null
}

export type ScoreDiff = {
  previousRevision?: number | null
  currentRevision?: number | null
  previousScore?: number | null
  currentScore?: number | null
  scoreDelta?: number | null
  previousGrade?: string | null
  currentGrade?: string | null
  previousCoverageRatio?: number | null
  currentCoverageRatio?: number | null
  coverageDelta?: number | null
  newlyIlluminatedCount: number
  dimensionDeltas: DimensionDelta[]
  newRedFlagTitles: string[]
  resolvedQuestionCount: number
  summary?: string
}

export type EvaluationHistoryItem = {
  id: number
  revisionNo: number
  triggerReason: string
  intelCount: number
  totalScore?: number | null
  grade?: string | null
  coverageRatio?: number | null
  modelUsed?: string | null
  analyzedAt?: string | null
  deltaSummary?: ScoreDiff | null
}

export type JobIntelBundle = {
  platform: string
  jobId: number
  jobKey: string
  companyName?: string
  jobName?: string
  trackId?: number
  logs: JobIntelLog[]
  mergedFacts?: StructuredIntelFacts | null
  guidedQuestions: GuidedQuestion[]
  history: EvaluationHistoryItem[]
  latestDiff?: ScoreDiff | null
  hasUnappliedIntel: boolean
  lastIntelAt?: string | null
  lastAnalyzedAt?: string | null
  aiConfigured: boolean
}

const SOURCE_TYPES = [
  { key: "HR_CHAT", label: "HR 沟通" },
  { key: "INTERVIEW_ROUND_1", label: "一面反馈" },
  { key: "INTERVIEW_ROUND_2", label: "二面 / 总监面" },
  { key: "INTERVIEW_HR", label: "HR 终面" },
  { key: "OFFER_TERMS", label: "Offer 条款" },
  { key: "USER_INVESTIGATION", label: "其他核实" },
] as const

const WORK_SCHEDULES = [
  { value: "", label: "不填 / 沿用默认" },
  { value: "965", label: "双休 965（约 40h/周）" },
  { value: "FLEXIBLE", label: "弹性双休（约 42h/周）" },
  { value: "995", label: "双休加班 995（约 52.5h/周）" },
  { value: "BIG_SMALL", label: "大小周（约 52h/周）" },
  { value: "996", label: "单休 / 996（约 63h/周）" },
] as const

const MAX_INTEL_IMAGES = 6
const MAX_RECOGNIZED_IMAGES = 4

type DraftImageSession = { active: boolean; images: IntelImage[]; busy: boolean }

async function discardDraftImage(fileName: string) {
  try {
    await fetch(`${API_BASE}/api/scoring/intel/images/${encodeURIComponent(fileName)}`, { method: "DELETE", keepalive: true })
  } catch {
    // 连接中断时，清理请求无法确认。
  }
}

export function ScoreDiffBanner({
  diff,
  compact = false,
}: {
  diff: ScoreDiff
  compact?: boolean
}) {
  const { privacyMode } = usePrivacy()
  const positive = (diff.scoreDelta ?? 0) > 0
  const negative = (diff.scoreDelta ?? 0) < 0
  const deltaTone = positive
    ? "text-emerald-700 dark:text-emerald-300"
    : negative
    ? "text-rose-600 dark:text-rose-400"
    : "text-foreground"

  return (
    <div
      className={`rounded-xl border border-primary/25 bg-primary/[0.045] dark:bg-primary/[0.09] ${
        compact ? "p-3 space-y-2" : "p-3.5 space-y-2.5"
      } text-xs`}
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2">
          <span className="inline-flex items-center gap-1 rounded-full bg-primary/15 px-2 py-0.5 text-[10.5px] font-semibold text-primary">
            <ArrowUpRight className="h-3 w-3" />
            增量重评变化 · v{diff.previousRevision ?? 1} → v{diff.currentRevision ?? 2}
          </span>
          {diff.previousScore != null && diff.currentScore != null && (
            <span className={`font-bold tabular-nums ${deltaTone}`}>
              {diff.previousScore.toFixed(1)} → {diff.currentScore.toFixed(1)}
              {diff.scoreDelta != null && (
                <span className="ml-1">
                  ({diff.scoreDelta > 0 ? `+${diff.scoreDelta.toFixed(1)}` : diff.scoreDelta.toFixed(1)})
                </span>
              )}
            </span>
          )}
          {diff.previousGrade && diff.currentGrade && diff.previousGrade !== diff.currentGrade && (
            <span className="rounded bg-amber-500/15 px-1.5 py-0.2 text-[10.5px] font-semibold text-amber-800 dark:text-amber-300">
              {diff.previousGrade} → {diff.currentGrade}
            </span>
          )}
        </div>
        {diff.previousCoverageRatio != null && diff.currentCoverageRatio != null && (
          <span className="text-[11px] text-muted-foreground tabular-nums">
            证据覆盖 {Math.round(diff.previousCoverageRatio * 100)}% → {Math.round(diff.currentCoverageRatio * 100)}%
          </span>
        )}
      </div>

      {diff.summary && <p className="text-[11.5px] leading-5 text-foreground/90 privacy-mask">{diff.summary}</p>}

      {diff.dimensionDeltas && diff.dimensionDeltas.length > 0 && (
        <div className="flex flex-wrap gap-1.5">
          {diff.dimensionDeltas.slice(0, 6).map((d) => (
            <span
              key={d.key}
              className={`inline-flex items-center gap-1 rounded-md border px-2 py-0.5 text-[11px] tabular-nums ${
                d.newlyIlluminated
                  ? "border-emerald-500/35 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300 font-medium"
                  : (d.delta ?? 0) > 0
                  ? "border-teal-500/30 bg-teal-500/8 text-teal-800 dark:text-teal-300"
                  : "border-rose-500/30 bg-rose-500/8 text-rose-700 dark:text-rose-300"
              }`}
              title={privacyMode ? undefined : d.currentReason || undefined}
            >
              <span>{d.label}</span>
              {d.newlyIlluminated ? (
                <span>未知→{d.currentScore != null ? Math.round(d.currentScore) : "-"}</span>
              ) : (
                <span>
                  {d.previousScore != null ? Math.round(d.previousScore) : "?"}→
                  {d.currentScore != null ? Math.round(d.currentScore) : "?"}
                </span>
              )}
            </span>
          ))}
        </div>
      )}
    </div>
  )
}

export default function JobIntelPanel({
  platform = "boss",
  jobId,
  trackId,
  refreshKey = 0,
  prefillDraft,
  onPrefillApplied,
  onIntelChanged,
  onReevalQueued,
}: {
  platform?: PlatformId
  jobId: number
  trackId?: number | null
  refreshKey?: number
  prefillDraft?: { seq: number; sourceType?: string; content: string } | null
  onPrefillApplied?: (seq: number) => void
  onIntelChanged?: () => void
  onReevalQueued?: (message: string) => void
}) {
  const { privacyMode } = usePrivacy()
  const [loading, setLoading] = useState(true)
  const [loadedBundle, setBundle] = useState<JobIntelBundle | null>(null)
  const bundle = loadedBundle?.platform === platform && loadedBundle.jobId === jobId
    && (!trackId || loadedBundle.trackId === trackId) ? loadedBundle : null
  const [error, setError] = useState<string | null>(null)
  const [feedback, setFeedback] = useState<{ ok: boolean; text: string } | null>(null)

  // 录入区状态
  const [composerOpen, setComposerOpen] = useState(true)
  const [sourceType, setSourceType] = useState<string>("HR_CHAT")
  const [content, setContent] = useState("")
  const [qaDrafts, setQaDrafts] = useState<Record<string, IntelQaAnswer>>({})
  const [showFacts, setShowFacts] = useState(false)
  const [showGuided, setShowGuided] = useState(false)
  const [showHistory, setShowHistory] = useState(false)

  // 结构化事实草稿
  const [monthlySalaryK, setMonthlySalaryK] = useState("")
  const [salaryMonths, setSalaryMonths] = useState("")
  const [annualBonusK, setAnnualBonusK] = useState("")
  const [workSchedule, setWorkSchedule] = useState("")
  const [probationDiscountPct, setProbationDiscountPct] = useState("")
  const [commuteMinutes, setCommuteMinutes] = useState("")
  const [offerDeadline, setOfferDeadline] = useState("")

  const [submitting, setSubmitting] = useState(false)
  const [reevalBusy, setReevalBusy] = useState(false)
  const [deletingId, setDeletingId] = useState<number | null>(null)
  const [copiedQuestions, setCopiedQuestions] = useState(false)
  const [draftImages, setDraftImages] = useState<IntelImage[]>([])
  const [uploadingImage, setUploadingImage] = useState(false)
  const [extractingImages, setExtractingImages] = useState(false)
  const [dragOver, setDragOver] = useState(false)
  const [previewUrl, setPreviewUrl] = useState<string | null>(null)
  const fileInputRef = useRef<HTMLInputElement | null>(null)
  const recognitionNoteId = useId()
  const reqSeqRef = useRef(0)
  const activeTrackRef = useRef(trackId)
  const initialBundleLoaded = useRef(false)
  const appliedPrefillSeqRef = useRef<number>(0)

  useEffect(() => {
    if (!prefillDraft || prefillDraft.seq === appliedPrefillSeqRef.current) return
    appliedPrefillSeqRef.current = prefillDraft.seq
    setComposerOpen(true)
    if (prefillDraft.sourceType) {
      setSourceType(prefillDraft.sourceType)
    }
    setContent((prev) => {
      const next = prefillDraft.content.trim()
      if (!next) return prev
      if (!prev.trim()) return next
      return prev.includes(next) ? prev : `${prev.trim()}\n${next}`
    })
    onPrefillApplied?.(prefillDraft.seq)
  }, [prefillDraft, onPrefillApplied])
  const imageSessionRef = useRef<DraftImageSession>({ active: false, images: [], busy: false })
  const savingSessionRef = useRef<DraftImageSession | null>(null)
  const imagesToRecognize = draftImages.slice(0, MAX_RECOGNIZED_IMAGES)
  const hasMoreImages = draftImages.length > imagesToRecognize.length
  const guidedQuestions = [...(bundle?.guidedQuestions ?? [])]
  for (const answer of Object.values(qaDrafts)) {
    if (!guidedQuestions.some((q) => q.question === answer.question)) {
      guidedQuestions.push({ ...answer, category: answer.category || "待保存答复", fromAi: false, answered: false })
    }
  }

  const copyGuidedQuestions = async () => {
    if (guidedQuestions.length === 0) return
    const text = guidedQuestions.map((q, i) => `${i + 1}. ${q.question}`).join("\n")
    try {
      await navigator.clipboard.writeText(text)
      setCopiedQuestions(true)
      setTimeout(() => setCopiedQuestions(false), 1800)
    } catch {}
  }

  // 大图本地轻压缩（>1.5MB 时缩放到长边 <=1800px，保持文字清晰且上传秒回）
  const prepareImageForUpload = async (file: File): Promise<File> => {
    if (file.size <= 1.5 * 1024 * 1024 || file.type === "image/gif") return file
    try {
      const bitmap = await createImageBitmap(file)
      const maxEdge = 1800
      const scale = Math.min(1, maxEdge / Math.max(bitmap.width, bitmap.height))
      const canvas = document.createElement("canvas")
      canvas.width = Math.max(1, Math.round(bitmap.width * scale))
      canvas.height = Math.max(1, Math.round(bitmap.height * scale))
      const ctx = canvas.getContext("2d")
      if (!ctx) {
        bitmap.close()
        return file
      }
      ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height)
      bitmap.close()
      const blob = await new Promise<Blob | null>((resolve) =>
        canvas.toBlob((b) => resolve(b), "image/jpeg", 0.86)
      )
      if (!blob || blob.size >= file.size) return file
      return new File([blob], file.name.replace(/\.\w+$/, ".jpg") || "screenshot.jpg", { type: "image/jpeg" })
    } catch {
      return file
    }
  }

  const uploadImageFiles = async (files: File[]) => {
    const session = imageSessionRef.current
    if (!session.active || session.busy) return
    const valid = files.filter((f) => f.type.startsWith("image/"))
    if (valid.length === 0) return
    const remain = MAX_INTEL_IMAGES - session.images.length
    if (remain <= 0) {
      setFeedback({ ok: false, text: "单条情报最多附加 6 张截图" })
      return
    }
    const batch = valid.slice(0, remain)
    session.busy = true
    setUploadingImage(true)
    setFeedback(null)
    try {
      for (const rawFile of batch) {
        const file = await prepareImageForUpload(rawFile)
        if (!session.active) return
        const fd = new FormData()
        fd.append("file", file, file.name || "screenshot.png")
        const res = await fetch(`${API_BASE}/api/scoring/intel/images`, { method: "POST", body: fd })
        const data = await res.json().catch(() => ({}))
        if (!res.ok || !data.success || !data.image) {
          if (!session.active) return
          setFeedback({ ok: false, text: data.message || "上传截图失败" })
          continue
        }
        if (!session.active) {
          void discardDraftImage(data.image.fileName)
          return
        }
        session.images = [...session.images, data.image]
        setDraftImages(session.images)
      }
    } catch {
      if (session.active) setFeedback({ ok: false, text: "上传截图失败，请检查后端连接" })
    } finally {
      session.busy = false
      if (session.active) setUploadingImage(false)
    }
  }

  const handlePaste = (e: React.ClipboardEvent<HTMLTextAreaElement>) => {
    const items = Array.from(e.clipboardData?.items || [])
    const imgFiles = items
      .filter((it) => it.kind === "file" && it.type.startsWith("image/"))
      .map((it) => it.getAsFile())
      .filter((f): f is File => Boolean(f))
    if (imgFiles.length === 0) return
    const hasText = Boolean(e.clipboardData?.getData("text/plain"))
    if (!hasText) e.preventDefault()
    void uploadImageFiles(imgFiles)
  }

  const handleRemoveDraftImage = async (fileName: string) => {
    const session = imageSessionRef.current
    if (!session.active || session.busy) return
    session.images = session.images.filter((img) => img.fileName !== fileName)
    setDraftImages(session.images)
    await discardDraftImage(fileName)
  }

  const handleExtractFromImages = async () => {
    const session = imageSessionRef.current
    if (!session.active || session.busy || imagesToRecognize.length === 0) return
    session.busy = true
    try {
      setExtractingImages(true)
      setFeedback(null)
      const res = await fetch(`${API_BASE}/api/scoring/intel/extract-images`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ fileNames: imagesToRecognize.map((i) => i.fileName) }),
      })
      const data = await res.json().catch(() => ({}))
      if (!session.active) return
      if (!res.ok || !data.success || !data.text) {
        setFeedback({ ok: false, text: data.message || "AI 识别截图失败" })
        return
      }
      setContent((prev) => (prev.trim() ? `${prev.trim()}\n\n${data.text}` : data.text))
      setFeedback({ ok: true, text: hasMoreImages ? "已识别前 4 张截图，原有附件均保留" : data.message || "已提取截图文字，请核对后保存" })
    } catch {
      if (session.active) setFeedback({ ok: false, text: "AI 识图请求失败，请检查模型配置" })
    } finally {
      session.busy = false
      if (session.active) setExtractingImages(false)
    }
  }

  const loadBundle = useCallback(async () => {
    const seq = ++reqSeqRef.current
    try {
      setLoading(true)
      setError(null)
      const q = trackId ? `?trackId=${trackId}` : ""
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${jobId}/intel${q}`, { cache: "no-store" })
      const data = await res.json().catch(() => ({}))
      if (seq !== reqSeqRef.current) return
      if (!res.ok || !data.success || !data.bundle) {
        setError(data.message || "加载一手情报失败")
        return
      }
      const next: JobIntelBundle = data.bundle
      setBundle(next)
      if (!initialBundleLoaded.current) {
        initialBundleLoaded.current = true
        if (appliedPrefillSeqRef.current === 0) setComposerOpen(next.logs.length === 0)
      }
    } catch {
      if (seq === reqSeqRef.current) setError("加载一手情报失败，请检查后端连接")
    } finally {
      if (seq === reqSeqRef.current) setLoading(false)
    }
  }, [platform, jobId, trackId])

  useEffect(() => {
    if (!previewUrl) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.preventDefault()
        e.stopImmediatePropagation()
        setPreviewUrl(null)
      }
    }
    document.addEventListener("keydown", onKey, true)
    return () => document.removeEventListener("keydown", onKey, true)
  }, [previewUrl])

  const resetForm = useCallback(() => {
    setContent("")
    setQaDrafts({})
    setDraftImages([])
    setMonthlySalaryK("")
    setSalaryMonths("")
    setAnnualBonusK("")
    setWorkSchedule("")
    setProbationDiscountPct("")
    setCommuteMinutes("")
    setOfferDeadline("")
  }, [])

  useEffect(() => {
    const session: DraftImageSession = { active: true, images: [], busy: false }
    imageSessionRef.current = session
    initialBundleLoaded.current = false
    resetForm()
    setBundle(null)
    setComposerOpen(true)
    setFeedback(null)
    setSubmitting(false)
    setUploadingImage(false)
    setExtractingImages(false)
    const dispose = () => {
      session.active = false
      if (savingSessionRef.current !== session) {
        for (const image of session.images) void discardDraftImage(image.fileName)
        session.images = []
      }
    }
    const onPageHide = (event: PageTransitionEvent) => {
      if (!event.persisted) dispose()
    }
    window.addEventListener("pagehide", onPageHide)
    return () => {
      window.removeEventListener("pagehide", onPageHide)
      dispose()
    }
  }, [platform, jobId, resetForm])

  useEffect(() => {
    activeTrackRef.current = trackId
    void loadBundle()
    return () => { reqSeqRef.current++ }
  }, [loadBundle, refreshKey, trackId])

  const handleSubmit = async (triggerReeval: boolean) => {
    const session = imageSessionRef.current
    if (!session.active || session.busy) return
    const qaAnswers = Object.values(qaDrafts)
      .filter((q) => q.answer?.trim())
      .map(({ category, question, purpose, answer }) => ({ category, question, purpose, answer: answer?.trim(), resolved: true }))

    const facts: StructuredIntelFacts = {}
    if (monthlySalaryK.trim()) facts.monthlySalaryK = Number(monthlySalaryK)
    if (salaryMonths.trim()) facts.salaryMonths = Number(salaryMonths)
    if (annualBonusK.trim()) facts.annualBonusK = Number(annualBonusK)
    if (workSchedule) facts.workSchedule = workSchedule
    if (probationDiscountPct.trim()) facts.probationDiscountPct = Number(probationDiscountPct)
    if (commuteMinutes.trim()) facts.commuteMinutesOneWay = Number(commuteMinutes)
    if (offerDeadline.trim()) facts.offerDeadline = offerDeadline.trim()
    const hasFacts = Object.keys(facts).length > 0

    if (!content.trim() && qaAnswers.length === 0 && !hasFacts && session.images.length === 0) {
      setFeedback({ ok: false, text: "请至少粘贴一段聊天/截图、填写一条反问答复，或补充一项事实数据" })
      return
    }

    session.busy = true
    savingSessionRef.current = session
    try {
      setSubmitting(true)
      setFeedback(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${jobId}/intel`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          sourceType,
          content: content.trim(),
          qaAnswers,
          structuredFacts: hasFacts ? facts : null,
          images: session.images,
          triggerReeval,
          trackId: trackId ?? undefined,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        if (session.active) setFeedback({ ok: false, text: data.message || "保存一手情报失败" })
        return
      }
      session.images = []
      if (!session.active) return
      resetForm()
      setComposerOpen(false)
      setFeedback({ ok: true, text: data.message || "已保存一手情报" })
      if (trackId === activeTrackRef.current) {
        if (data.bundle) {
          reqSeqRef.current++
          setBundle(data.bundle)
          setLoading(false)
        } else {
          await loadBundle()
        }
      }
      if (!session.active) return
      onIntelChanged?.()
      if (triggerReeval && data.reevalQueued && trackId === activeTrackRef.current) {
        onReevalQueued?.(data.message || "已入队执行 AI 增量重评")
      }
    } catch {
      if (session.active) setFeedback({ ok: false, text: "保存一手情报请求失败" })
    } finally {
      if (savingSessionRef.current === session) savingSessionRef.current = null
      session.busy = false
      if (session.active) {
        setSubmitting(false)
      } else {
        for (const image of session.images) void discardDraftImage(image.fileName)
      }
    }
  }

  const handleTriggerReeval = async () => {
    if (reevalBusy || !bundle) return
    const session = imageSessionRef.current
    try {
      setReevalBusy(true)
      setFeedback(null)
      const q = trackId ? `?trackId=${trackId}` : ""
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${jobId}/intel/reeval${q}`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setFeedback({ ok: false, text: data.message || "触发增量重评失败" })
        return
      }
      setFeedback({ ok: true, text: data.message || "已加入 AI 增量重评队列" })
      if (session.active && data.reevalQueued && trackId === activeTrackRef.current) {
        onReevalQueued?.(data.message || "已加入 AI 增量重评队列")
      }
    } catch {
      setFeedback({ ok: false, text: "触发增量重评失败" })
    } finally {
      setReevalBusy(false)
    }
  }

  const handleDeleteLog = async (intelId: number) => {
    if (deletingId != null) return
    try {
      setDeletingId(intelId)
      const res = await fetch(`${API_BASE}/api/scoring/intel/${intelId}`, { method: "DELETE" })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setFeedback({ ok: false, text: data.message || "删除情报失败" })
        return
      }
      if (trackId === activeTrackRef.current) await loadBundle()
      onIntelChanged?.()
    } catch {
      setFeedback({ ok: false, text: "删除情报请求失败" })
    } finally {
      setDeletingId(null)
    }
  }

  if (loading && !bundle) {
    return (
      <div className="py-10 text-center text-xs text-muted-foreground flex items-center justify-center gap-2">
        <Loader2 className="h-3.5 w-3.5 animate-spin" />
        正在加载一手情报档案...
      </div>
    )
  }

  if (error) {
    return (
      <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-4 text-xs text-rose-700 dark:text-rose-300 flex items-center justify-between gap-2">
        <span>{error}</span>
        <Button type="button" size="sm" variant="outline" onClick={() => void loadBundle()} className="h-7 text-xs">
          重试
        </Button>
      </div>
    )
  }

  return (
    <div className="space-y-4 text-xs">
      {/* 1. 最近一次增量重评 Score Diff 展示 */}
      {bundle?.latestDiff && <ScoreDiffBanner diff={bundle.latestDiff} />}

      {/* 2. 未重评轻提示条 */}
      {bundle?.hasUnappliedIntel && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-900 dark:text-amber-200">
          <span>一手情报有变更，可按当前记录重新研判。</span>
          {bundle.aiConfigured ? (
            <Button
              type="button"
              size="sm"
              disabled={reevalBusy}
              onClick={() => void handleTriggerReeval()}
              className="h-7 px-3 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
            >
              {reevalBusy ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Sparkles className="mr-1 h-3 w-3" />}
              结合情报增量重评
            </Button>
          ) : (
            <span className="text-[11px] opacity-80">0-Key 模式下已自动同步至有效时薪与 Offer 对比</span>
          )}
        </div>
      )}

      {/* 3. 操作反馈 */}
      {feedback && (
        <div
          className={`rounded-lg border px-3 py-2 text-xs ${
            feedback.ok
              ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300"
              : "border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300"
          }`}
        >
          {feedback.text}
        </div>
      )}

      {/* 4. 补充一手情报（降噪轻量录入：自由粘贴 + 极简反问网格 + 可选实聊参数） */}
      <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] overflow-hidden">
        <button
          type="button"
          onClick={() => setComposerOpen((v) => !v)}
          className="flex w-full items-center justify-between gap-2 px-4 py-2.5 text-left hover:bg-slate-50/70 dark:hover:bg-white/[0.02] transition-colors"
        >
          <div className="flex items-center gap-2 font-semibold text-foreground">
            <MessageSquarePlus className="h-3.5 w-3.5 text-primary" />
            <span>补充一手情报</span>
            {bundle && bundle.logs.length > 0 && !composerOpen && (
              <span className="text-[11px] font-normal text-muted-foreground">点此继续记录新进展</span>
            )}
          </div>
          <ChevronDown className={`h-3.5 w-3.5 text-muted-foreground transition-transform ${composerOpen ? "rotate-180" : ""}`} />
        </button>

        {composerOpen && (
          <div className="border-t border-slate-100 dark:border-white/[0.07] px-4 py-3.5 space-y-3.5">
            {/* 来源阶段轻量胶囊 */}
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-1">
                {SOURCE_TYPES.map((s) => (
                  <button
                    key={s.key}
                    type="button"
                    onClick={() => setSourceType(s.key)}
                    className={`rounded-md px-2.5 py-1 text-[11px] font-medium transition-colors ${
                      sourceType === s.key
                        ? "bg-primary/12 text-primary font-semibold"
                        : "text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground"
                    }`}
                  >
                    {s.label}
                  </button>
                ))}
              </div>
              <span className="inline-flex items-center gap-1 text-[10.5px] text-muted-foreground/80">
                <ShieldCheck className="h-3 w-3 text-emerald-600" />
                文本外发自动脱敏
              </span>
            </div>

            {/* A. 自由粘贴 / 速记主文本框（支持 Ctrl+V 贴图、拖拽或选择图片） */}
            <div
              onDragOver={(e) => {
                e.preventDefault()
                setDragOver(true)
              }}
              onDragLeave={() => setDragOver(false)}
              onDrop={(e) => {
                e.preventDefault()
                setDragOver(false)
                void uploadImageFiles(Array.from(e.dataTransfer.files || []))
              }}
              className={`rounded-lg border transition-colors ${
                dragOver
                  ? "border-primary bg-primary/[0.05] ring-2 ring-primary/25"
                  : "border-slate-200/90 dark:border-white/12 bg-slate-50/50 dark:bg-white/[0.02] focus-within:bg-white dark:focus-within:bg-[#171d29] focus-within:border-primary/40 focus-within:ring-2 focus-within:ring-primary/20"
              }`}
            >
              <textarea
                value={content}
                onChange={(e) => setContent(e.target.value)}
                onPaste={handlePaste}
                rows={3}
                placeholder="粘贴平台 / 微信聊天记录、面试纪要或 Offer 要点，也支持直接 Ctrl+V 粘贴截图或拖入图片..."
                className={`w-full bg-transparent px-3 pt-2 pb-1 text-xs leading-5 text-foreground placeholder:text-muted-foreground/70 focus:outline-none resize-y ${
                  privacyMode ? "privacy-mask-strong" : ""
                }`}
              />

              {/* 已粘贴 / 上传截图缩略图条 + 工具行 */}
              {draftImages.length > 0 && (
                <div className="px-3 pb-2 flex flex-wrap items-center gap-2">
                  {draftImages.map((img) => {
                    const src = `${API_BASE}${img.url}`
                    return (
                      <div
                        key={img.fileName}
                        className="group relative h-14 w-14 rounded-lg overflow-hidden border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29]"
                      >
                        <img
                          src={src}
                          alt={privacyMode ? "情报截图" : img.originalName || "情报截图"}
                          onClick={() => setPreviewUrl(src)}
                          className={`h-full w-full object-cover cursor-zoom-in ${privacyMode ? "privacy-mask-strong" : ""}`}
                        />
                        <button
                          type="button"
                          disabled={uploadingImage || extractingImages || submitting}
                          onClick={() => void handleRemoveDraftImage(img.fileName)}
                          aria-label="移除截图"
                          className="absolute right-0.5 top-0.5 rounded-full bg-black/60 p-0.5 text-white opacity-85 hover:opacity-100"
                        >
                          <X className="h-2.5 w-2.5" />
                        </button>
                      </div>
                    )
                  })}
                </div>
              )}

              <div className="flex flex-wrap items-center justify-between gap-2 border-t border-slate-200/60 dark:border-white/[0.06] px-2.5 py-1.5 text-[11px]">
                <div className="flex items-center gap-2">
                  <input
                    ref={fileInputRef}
                    type="file"
                    accept="image/png,image/jpeg,image/webp,image/gif"
                    multiple
                    className="hidden"
                    onChange={(e) => {
                      void uploadImageFiles(Array.from(e.target.files || []))
                      e.target.value = ""
                    }}
                  />
                  <button
                    type="button"
                    disabled={uploadingImage || extractingImages || submitting || draftImages.length >= MAX_INTEL_IMAGES}
                    onClick={() => fileInputRef.current?.click()}
                    className="inline-flex items-center gap-1 rounded-md px-2 py-0.5 text-muted-foreground hover:bg-slate-200/60 dark:hover:bg-white/10 hover:text-foreground disabled:opacity-50 transition-colors"
                  >
                    {uploadingImage ? <Loader2 className="h-3 w-3 animate-spin" /> : <ImagePlus className="h-3.5 w-3.5" />}
                    <span>{uploadingImage ? "上传中..." : `贴图${draftImages.length > 0 ? ` (${draftImages.length}/${MAX_INTEL_IMAGES})` : ""}`}</span>
                  </button>
                  <span className="text-[10.5px] text-muted-foreground/70 hidden sm:inline">
                    支持 Ctrl+V 粘贴聊天 / Offer 截图
                  </span>
                </div>

                {draftImages.length > 0 && bundle?.aiConfigured && (
                  <div className="flex flex-wrap items-center gap-1.5">
                    <span id={recognitionNoteId} className="text-[10.5px] text-muted-foreground">原图会发送给当前视觉模型{hasMoreImages ? "（仅发送前 4 张）" : ""}，请先裁剪或遮挡敏感区域。</span>
                    <button
                      type="button"
                      disabled={extractingImages || uploadingImage || submitting}
                      onClick={() => void handleExtractFromImages()}
                      className="inline-flex items-center gap-1 rounded-md bg-primary/10 px-2 py-0.5 font-medium text-primary hover:bg-primary/18 disabled:opacity-50 transition-colors"
                      title="原图将发送给当前多模态模型识别，返回文本自动脱敏"
                      aria-describedby={recognitionNoteId}
                    >
                      {extractingImages ? <Loader2 className="h-3 w-3 animate-spin" /> : <ScanText className="h-3 w-3" />}
                      <span>{extractingImages ? "识图中..." : "AI 识图填文案"}</span>
                    </button>
                  </div>
                )}
              </div>
            </div>

            {/* B. 降噪引导式反问核查（紧凑两列，可全留空，支持一键复制发给 HR） */}
            {guidedQuestions.length > 0 && (
              <div className="space-y-2 pt-0.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <button
                    type="button"
                    onClick={() => setShowGuided((v) => !v)}
                    className="inline-flex flex-wrap items-center gap-1.5 text-[11.5px] font-medium text-foreground/90 hover:text-foreground text-left"
                  >
                    <ChevronDown className={`h-3 w-3 shrink-0 text-muted-foreground transition-transform ${showGuided ? "" : "-rotate-90"}`} />
                    <span>
                      {guidedQuestions[0].fromAi ? "AI 反问核查参考" : "新手必问参考"}（{guidedQuestions.length}）
                    </span>
                    <span className="text-[10.5px] font-normal text-muted-foreground">
                      {showGuided
                        ? "选填 · 问到哪条记哪条"
                        : Array.from(new Set(guidedQuestions.map((q) => q.category).filter(Boolean))).slice(0, 4).join(" / ")}
                    </span>
                  </button>
                  <button
                    type="button"
                    onClick={() => void copyGuidedQuestions()}
                    className="inline-flex items-center gap-1 text-[11px] text-muted-foreground hover:text-primary transition-colors"
                    title="复制全部问题发给 HR 或面试官"
                  >
                    {copiedQuestions ? <Check className="h-3 w-3 text-emerald-600" /> : <Copy className="h-3 w-3" />}
                    <span>{copiedQuestions ? "已复制" : "复制提问"}</span>
                  </button>
                </div>

                {showGuided && (
                  <div className="grid grid-cols-1 md:grid-cols-2 gap-x-3.5 gap-y-2.5">
                    {guidedQuestions.map((q) => (
                      <div key={q.question} className="space-y-1 min-w-0">
                        <div
                          className="flex items-start gap-1.5 text-[11.5px] leading-snug"
                          title={!privacyMode && q.purpose ? `核查意图：${q.purpose}` : undefined}
                        >
                          <span className="mt-0.5 shrink-0 rounded bg-primary/10 px-1.5 py-0.2 text-[10px] font-medium text-primary">
                            {q.category}
                          </span>
                          <span className="text-foreground/85 line-clamp-2 flex-1">{q.question}</span>
                          {q.answered && (
                            <CheckCircle2 className="mt-0.5 h-3 w-3 shrink-0 text-emerald-600 dark:text-emerald-400" aria-label="已有记录" />
                          )}
                        </div>
                        <Input
                          value={qaDrafts[q.question]?.answer || ""}
                          onChange={(e) => setQaDrafts((prev) => ({ ...prev, [q.question]: { ...q, answer: e.target.value } }))}
                          placeholder={q.latestAnswer ? `上次：${privacyMode ? "已遮蔽" : q.latestAnswer}` : "记一句对方答复（选填）"}
                          className={`h-8 text-xs border-slate-200/80 dark:border-white/12 bg-slate-50/45 dark:bg-white/[0.02] focus:bg-white dark:focus:bg-[#171d29] placeholder:text-muted-foreground/65 ${
                            privacyMode ? "privacy-mask-strong" : ""
                          }`}
                        />
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}

            {/* C. 可选实聊参数 + 提交操作同行排布 */}
            <div className="pt-1 border-t border-slate-100 dark:border-white/[0.07] space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <button
                  type="button"
                  onClick={() => setShowFacts((v) => !v)}
                  className="inline-flex items-center gap-1.5 text-[11.5px] font-medium text-muted-foreground hover:text-foreground transition-colors"
                >
                  <SlidersHorizontal className="h-3.5 w-3.5" />
                  <span>实聊薪资、作息与通勤（选填）</span>
                  <ChevronDown className={`h-3 w-3 transition-transform ${showFacts ? "rotate-180" : ""}`} />
                </button>

                <div className="flex flex-wrap items-center gap-2">
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={!bundle || submitting || uploadingImage || extractingImages}
                    onClick={() => void handleSubmit(false)}
                    className="h-8 px-3 text-xs"
                  >
                    {submitting ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Plus className="mr-1 h-3 w-3" />}
                    仅保存
                  </Button>
                  {bundle?.aiConfigured && (
                    <Button
                      type="button"
                      size="sm"
                      disabled={!bundle || submitting || uploadingImage || extractingImages}
                      onClick={() => void handleSubmit(true)}
                      className="h-8 px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                    >
                      {submitting ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Sparkles className="mr-1 h-3 w-3" />}
                      保存并增量重评
                    </Button>
                  )}
                </div>
              </div>

              {showFacts && (
                <div className="grid grid-cols-2 sm:grid-cols-4 gap-2.5 rounded-lg bg-slate-50/60 dark:bg-white/[0.02] p-3 border border-slate-200/70 dark:border-white/10">
                  <div className="space-y-1">
                    <label className="text-[11px] text-muted-foreground block">实聊月薪 (K)</label>
                    <Input
                      type="number"
                      step="0.5"
                      min={1}
                      value={monthlySalaryK}
                      onChange={(e) => setMonthlySalaryK(e.target.value)}
                      placeholder="如 24"
                      className={`h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] ${privacyMode ? "privacy-mask-strong" : ""}`}
                    />
                  </div>
                  <div className="space-y-1">
                    <label className="text-[11px] text-muted-foreground block">发放月数</label>
                    <Input
                      type="number"
                      step="0.5"
                      min={1}
                      max={36}
                      value={salaryMonths}
                      onChange={(e) => setSalaryMonths(e.target.value)}
                      placeholder="如 14"
                      className="h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] privacy-mask-strong"
                    />
                  </div>
                  <div className="space-y-1">
                    <label className="text-[11px] text-muted-foreground block">额外年终/补贴 (K)</label>
                    <Input
                      type="number"
                      step="1"
                      min={0}
                      value={annualBonusK}
                      onChange={(e) => setAnnualBonusK(e.target.value)}
                      placeholder="如 20"
                      className={`h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] ${privacyMode ? "privacy-mask-strong" : ""}`}
                    />
                  </div>
                  <div className="space-y-1">
                    <label className="text-[11px] text-muted-foreground block">试用期比例 (%)</label>
                    <Input
                      type="number"
                      min={50}
                      max={100}
                      value={probationDiscountPct}
                      onChange={(e) => setProbationDiscountPct(e.target.value)}
                      placeholder="100 或 80"
                      className="h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] privacy-mask-strong"
                    />
                  </div>
                  <div className="space-y-1 col-span-2">
                    <label className="text-[11px] text-muted-foreground block">实际作息</label>
                    <Select
                      value={workSchedule}
                      onChange={(e) => setWorkSchedule(e.target.value)}
                      className="h-8 text-xs bg-white dark:bg-[#171d29] privacy-mask"
                    >
                      {WORK_SCHEDULES.map((w) => (
                        <option key={w.value} value={w.value}>
                          {w.label}
                        </option>
                      ))}
                    </Select>
                  </div>
                  <div className="space-y-1">
                    <label className="text-[11px] text-muted-foreground block">单程通勤 (分钟)</label>
                    <Input
                      type="number"
                      min={0}
                      max={240}
                      value={commuteMinutes}
                      onChange={(e) => setCommuteMinutes(e.target.value)}
                      placeholder="如 40"
                      className="h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] privacy-mask"
                    />
                  </div>
                  <div className="space-y-1">
                    <label className="text-[11px] text-muted-foreground block">Offer 截止</label>
                    <Input
                      value={offerDeadline}
                      onChange={(e) => setOfferDeadline(e.target.value)}
                      placeholder="如 12-05"
                      className="h-8 text-xs bg-white dark:bg-[#171d29] privacy-mask-strong"
                    />
                  </div>
                </div>
              )}
            </div>
          </div>
        )}
      </div>

      {/* 5. 已记录的一手情报时间线 */}
      <div className="space-y-2">
        <div className="flex items-center justify-between gap-2 px-0.5">
          <span className="font-semibold text-foreground">
            一手情报记录（{bundle?.logs.length ?? 0} 条）
          </span>
          <div className="flex items-center gap-2">
            {bundle && bundle.history.length > 0 && (
              <button
                type="button"
                onClick={() => setShowHistory((v) => !v)}
                className="inline-flex items-center gap-1 text-[11px] text-muted-foreground hover:text-primary"
              >
                <History className="h-3 w-3" />
                重评历史 ({bundle.history.length})
              </button>
            )}
            <button
              type="button"
              onClick={() => void loadBundle()}
              aria-label="刷新情报"
              className="text-muted-foreground hover:text-foreground"
            >
              <RefreshCw className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>

        {showHistory && bundle && bundle.history.length > 0 && (
          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 divide-y divide-slate-100 dark:divide-white/[0.07] bg-slate-50/40 dark:bg-white/[0.015]">
            {bundle.history.map((h) => (
              <div key={h.id} className="px-3.5 py-2 flex flex-wrap items-center justify-between gap-2 text-[11.5px]">
                <div className="flex items-center gap-2">
                  <span className="rounded bg-primary/10 px-1.5 py-0.2 font-semibold text-primary tabular-nums">
                    v{h.revisionNo}
                  </span>
                  <span className="font-semibold tabular-nums">
                    {h.totalScore != null ? `${h.totalScore.toFixed(1)} 分` : "-"} {h.grade || ""}
                  </span>
                  <span className="text-muted-foreground">
                    覆盖 {h.coverageRatio != null ? `${Math.round(h.coverageRatio * 100)}%` : "-"} · {h.intelCount} 条情报
                  </span>
                </div>
                <span className="text-[11px] text-muted-foreground tabular-nums">{h.analyzedAt || "-"}</span>
              </div>
            ))}
          </div>
        )}

        {!bundle || bundle.logs.length === 0 ? (
          <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/12 py-6 text-center text-xs text-muted-foreground">
            暂未记录一手情报。聊完 HR 或面完试后在上方记录，可随时触发 AI 增量重评。
          </div>
        ) : (
          <div className="space-y-2.5">
            {bundle.logs.toReversed().map((item) => {
              const rawTitle = item.title?.trim() || ""
              const isMcp = rawTitle.startsWith("[MCP]")
              const displayTitle = isMcp ? rawTitle.replace(/^\[MCP\]\s*/, "").trim() : rawTitle
              const showTitle = Boolean(displayTitle && displayTitle !== item.sourceTypeLabel)
              return (
              <div
                key={item.id}
                className="rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-[#171d29] p-3.5 space-y-2"
              >
                <div className="flex items-center justify-between gap-2">
                  <div className="flex items-center gap-1.5 flex-wrap">
                    <span className="rounded-full bg-primary/10 px-2 py-0.5 text-[10.5px] font-semibold text-primary">
                      {item.sourceTypeLabel}
                    </span>
                    <span
                      className={
                        isMcp
                          ? "rounded-full border border-primary/25 bg-primary/5 px-1.5 py-0.2 text-[10px] font-medium text-primary"
                          : "rounded-full border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/[0.04] px-1.5 py-0.2 text-[10px] text-muted-foreground"
                      }
                    >
                      {isMcp ? "外部 AI · MCP" : "人工补充"}
                    </span>
                    <span className="text-[11px] text-muted-foreground tabular-nums">{item.createdAt}</span>
                  </div>
                  <InlineConfirm
                    disabled={deletingId != null && deletingId !== item.id}
                    loading={deletingId === item.id}
                    triggerAriaLabel="删除情报"
                    triggerTitle="删除该条情报"
                    confirmLabel="确认删除"
                    onConfirm={() => handleDeleteLog(item.id)}
                  />
                </div>

                {showTitle && (
                  <div className={`text-xs font-medium text-foreground ${privacyMode ? "privacy-mask" : ""}`}>
                    {displayTitle}
                  </div>
                )}

                {item.structuredFacts && (
                  <div className={`flex flex-wrap gap-1.5 text-[11px] ${privacyMode ? "privacy-mask-strong" : ""}`}>
                    {item.structuredFacts.monthlySalaryK != null && (
                      <span className="rounded-md bg-emerald-500/10 text-emerald-800 dark:text-emerald-300 px-2 py-0.5 font-medium tabular-nums">
                        {item.structuredFacts.monthlySalaryK}K
                        {item.structuredFacts.salaryMonths ? ` × ${item.structuredFacts.salaryMonths}薪` : ""}
                        {item.structuredFacts.annualBonusK ? ` + ${item.structuredFacts.annualBonusK}K年终` : ""}
                      </span>
                    )}
                    {item.structuredFacts.workSchedule && (
                      <span className="rounded-md bg-sky-500/10 text-sky-800 dark:text-sky-300 px-2 py-0.5">
                        作息：{item.structuredFacts.workSchedule}
                      </span>
                    )}
                    {item.structuredFacts.probationDiscountPct != null && (
                      <span className="rounded-md bg-amber-500/10 text-amber-800 dark:text-amber-300 px-2 py-0.5 tabular-nums">
                        试用期 {item.structuredFacts.probationDiscountPct}%
                      </span>
                    )}
                    {item.structuredFacts.commuteMinutesOneWay != null && (
                      <span className="rounded-md bg-slate-100 dark:bg-white/10 text-muted-foreground px-2 py-0.5 tabular-nums">
                        单程通勤 {item.structuredFacts.commuteMinutesOneWay} 分钟
                      </span>
                    )}
                  </div>
                )}

                {item.qaAnswers && item.qaAnswers.length > 0 && (
                  <div className={`space-y-1.5 rounded-lg bg-slate-50/80 dark:bg-white/[0.03] p-2.5 ${privacyMode ? "privacy-mask" : ""}`}>
                    {item.qaAnswers.map((qa, i) => (
                      <div key={i} className="space-y-0.5">
                        <div className="text-[11px] text-muted-foreground">问：{qa.question}</div>
                        <div className="text-xs font-medium text-foreground">答：{qa.answer || "已核实"}</div>
                      </div>
                    ))}
                  </div>
                )}

                {item.content && (
                  <div className={`whitespace-pre-wrap leading-5 text-foreground/90 ${privacyMode ? "privacy-mask" : ""}`}>
                    {item.content}
                  </div>
                )}

                {item.images && item.images.length > 0 && (
                  <div className="flex flex-wrap gap-2 pt-0.5">
                    {item.images.map((img) => {
                      const src = `${API_BASE}${img.url}`
                      return (
                        <button
                          key={img.fileName}
                          type="button"
                          onClick={() => setPreviewUrl(src)}
                          className="h-16 w-20 rounded-lg overflow-hidden border border-slate-200/85 dark:border-white/12 bg-slate-50 dark:bg-white/5 hover:border-primary/50 transition-colors cursor-zoom-in"
                          title={privacyMode ? undefined : img.originalName || "点击查看大图"}
                          aria-label="查看情报截图"
                        >
                          <img
                            src={src}
                            alt={privacyMode ? "情报截图" : img.originalName || "情报截图"}
                            className={`h-full w-full object-cover ${privacyMode ? "privacy-mask-strong" : ""}`}
                          />
                        </button>
                      )
                    })}
                  </div>
                )}
              </div>
              )
            })}
          </div>
        )}
      </div>

      {/* 截图放大预览 Lightbox */}
      {previewUrl &&
        typeof document !== "undefined" &&
        createPortal(
          <div
            className="fixed inset-0 z-[9998] flex items-center justify-center bg-black/75 p-4"
            role="dialog"
            aria-modal="true"
            onClick={() => setPreviewUrl(null)}
          >
            <button
              type="button"
              onClick={() => setPreviewUrl(null)}
              aria-label="关闭大图预览"
              className="fixed right-5 top-5 rounded-full bg-black/60 p-2 text-white hover:bg-black/80"
            >
              <X className="h-5 w-5" />
            </button>
            <img
              src={previewUrl}
              alt="情报截图大图"
              onClick={(e) => e.stopPropagation()}
              className={`max-h-[88vh] max-w-[92vw] rounded-xl object-contain shadow-2xl ${
                privacyMode ? "privacy-mask-strong" : ""
              }`}
            />
          </div>,
          document.body
        )}
    </div>
  )
}
