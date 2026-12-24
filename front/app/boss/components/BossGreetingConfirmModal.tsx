"use client"

import { useEffect, useRef, useState } from "react"
import { createPortal } from "react-dom"
import Link from "next/link"
import { Button } from "@/components/ui/button"
import { Tooltip } from "@/components/ui/tooltip"
import { API_BASE } from "@/lib/api"
import { usePrivacy } from "@/app/components/PrivacyProvider"
import { useSingleDeliver } from "@/app/components/SingleDeliverProvider"
import { fetchBossResumePreview, type BossResumePreview, type BossResumeSelection } from "../resume-preview"
import {
  AlertTriangle,
  BookmarkCheck,
  ChevronDown,
  FileText,
  Image as ImageIcon,
  Info,
  Loader2,
  RotateCcw,
  Send,
  Sparkles,
  X,
} from "lucide-react"

interface ModalResumeOption {
  id: number
  title: string
  fileName: string
  imagePredatesSuggestion?: boolean
  resumeKind?: string
  targetPlatform?: string | null
  targetJobId?: number | null
  targetTrackId?: number | null
}

export interface GreetingTargetJob {
  id: number
  jobName?: string
  companyName?: string
  salary?: string
  location?: string
  hrName?: string
  jobUrl?: string
  deliveryStatus?: string
  bestTrackId?: number | null
}

export interface GreetingDeliveryOptions {
  customGreeting: string
  sendImgResume: boolean
  allowRepeatChat: boolean
  resumeId?: number | null
  trackId?: number | null
  expectedResume: BossResumeSelection
}

interface BossGreetingConfirmModalProps {
  job: GreetingTargetJob | null
  trackId?: number | null
  initialGreeting?: string
  sending?: boolean
  onClose: () => void
  onConfirm: (job: GreetingTargetJob, options: GreetingDeliveryOptions) => Promise<string | null>
}

export default function BossGreetingConfirmModal({
  job,
  trackId = null,
  initialGreeting,
  sending: externalSending = false,
  onClose,
  onConfirm,
}: BossGreetingConfirmModalProps) {
  const { privacyMode } = usePrivacy()
  const { isJobSending, isSubmitting } = useSingleDeliver()
  const bgDeliverBusy = !!job && isJobSending('boss', job.id)
  const confirming = !!job && isSubmitting('boss', job.id)
  const sending = externalSending || confirming
  const [loadingDraft, setLoadingDraft] = useState(false)
  const [generatingAi, setGeneratingAi] = useState(false)
  const [message, setMessage] = useState("")
  const [defaultSayHi, setDefaultSayHi] = useState("")
  const [tailoredSayHi, setTailoredSayHi] = useState("")
  const [sourceTag, setSourceTag] = useState<"ai_deep" | "job_tailored" | "ai_live" | "default" | "manual">("default")
  const [aiNote, setAiNote] = useState<{ type: "info" | "warn" | "error"; text: string } | null>(null)
  const [resumePreview, setResumePreview] = useState<BossResumePreview | null>(null)
  const [previewLoading, setPreviewLoading] = useState(false)
  const [resumes, setResumes] = useState<ModalResumeOption[]>([])
  const [selectedResumeId, setSelectedResumeId] = useState<number | null>(null)
  const [sendImgResume, setSendImgResume] = useState(false)
  const [allowRepeatChat, setAllowRepeatChat] = useState(false)
  const [sendError, setSendError] = useState<string | null>(null)
  const [savingDefault, setSavingDefault] = useState(false)
  const [saveMenuOpen, setSaveMenuOpen] = useState(false)
  const [activeTrackName, setActiveTrackName] = useState<string | null>(null)
  const [globalSayHi, setGlobalSayHi] = useState("")
  const [trackSayHiOverride, setTrackSayHiOverride] = useState("")
  const saveMenuRef = useRef<HTMLDivElement | null>(null)
  const sessionRef = useRef(0)
  const editRevision = useRef(0)
  const resumeRevision = useRef(0)

  // 打开时拉取：Boss 默认招呼语/配置、图片简历状态、是否已有 P3 AI 定制开场白
  useEffect(() => {
    if (!job) return
    let cancelled = false
    sessionRef.current++
    resumeRevision.current++
    setGeneratingAi(false)
    setSendError(null)
    setSelectedResumeId(null)
    setResumePreview(null)
    setSendImgResume(false)
    setPreviewLoading(false)
    setSaveMenuOpen(false)
    setActiveTrackName(null)
    setGlobalSayHi("")
    setTrackSayHiOverride("")
    const revision = editRevision.current

    const init = async () => {
      setLoadingDraft(true)
      setAiNote(null)
      setTailoredSayHi("")
      try {
        const effectiveTrackId = trackId != null && trackId > 0
          ? trackId
          : (job.bestTrackId != null && job.bestTrackId > 0 ? job.bestTrackId : null)
        const trackQs = effectiveTrackId != null ? `?trackId=${effectiveTrackId}` : ""
        const [cfgRes, reportRes, previewRes, trackRes] = await Promise.allSettled([
          fetch(`${API_BASE}/api/boss/config`).then((r) => (r.ok ? r.json() : null)),
          fetch(`${API_BASE}/api/scoring/boss/jobs/${job.id}/ai-report${trackQs}`).then((r) => (r.ok ? r.json() : null)),
          fetchBossResumePreview({ jobId: job.id, resumeId: null, trackId: effectiveTrackId }),
          effectiveTrackId != null
            ? fetch(`${API_BASE}/api/tracks/${effectiveTrackId}`).then((r) => (r.ok ? r.json() : null))
            : Promise.resolve(null),
        ])
        if (cancelled) return

        const rawCfg = cfgRes.status === "fulfilled" && cfgRes.value ? cfgRes.value : {}
        const cfg = rawCfg?.config ?? rawCfg ?? {}
        const serverResumes: ModalResumeOption[] = Array.isArray(rawCfg?.resumes) ? rawCfg.resumes : []
        const resolved = previewRes.status === "fulfilled" ? previewRes.value : null
        const reportPayload = reportRes.status === "fulfilled" && reportRes.value ? reportRes.value : null
        const trackPayload = trackRes.status === "fulfilled" && trackRes.value?.track ? trackRes.value.track : null

        const cfgSayHi = typeof cfg.sayHi === "string" ? cfg.sayHi.trim() : ""
        const trackOverride = typeof trackPayload?.sayHiOverride === "string" ? trackPayload.sayHiOverride.trim() : ""
        const directGreeting = resolved?.directGreetingText?.trim() || ""
        const isJobTailored = resolved?.source === "JOB_TAILORED"
        const sayHi = directGreeting || trackOverride || cfgSayHi
        const tailored =
          (reportPayload?.report?.evaluated || reportPayload?.hasReport) &&
          typeof reportPayload?.report?.tailoredGreeting === "string"
            ? reportPayload.report.tailoredGreeting.trim()
            : ""

        setGlobalSayHi(cfgSayHi)
        setTrackSayHiOverride(trackOverride)
        setActiveTrackName(typeof trackPayload?.name === "string" && trackPayload.name.trim() ? trackPayload.name.trim() : null)
        setDefaultSayHi(sayHi)
        setTailoredSayHi(tailored)
        setResumes(serverResumes)

        setResumePreview(resolved)
        setSendImgResume(Boolean(resolved?.hasImage) && Number(cfg.sendImgResume ?? 0) === 1)
        if (!resolved) setSendError("暂时无法预览自动匹配的简历，请重试。")
        setAllowRepeatChat(Number(cfg.allowRepeatChat ?? 0) === 1)

        if (editRevision.current !== revision) return
        const explicitDraft = typeof initialGreeting === "string" ? initialGreeting.trim() : ""
        if (explicitDraft) {
          setMessage(explicitDraft)
          setSourceTag(explicitDraft === tailored ? "ai_deep" : "manual")
        } else if (!isJobTailored && tailored) {
          setMessage(tailored)
          setSourceTag("ai_deep")
        } else {
          setMessage(sayHi)
          setSourceTag(isJobTailored && directGreeting ? "job_tailored" : "default")
        }
      } catch {
        if (!cancelled) {
          setAiNote({ type: "warn", text: "未能读取默认招呼语配置，你可以直接输入想发送的内容。" })
        }
      } finally {
        if (!cancelled) setLoadingDraft(false)
      }
    }

    void init()
    return () => {
      cancelled = true
      sessionRef.current++
    }
  }, [job, initialGreeting, trackId])

  // Esc 关闭 & 锁滚（capture 优先拦截，避免穿透关闭底层岗位详情抽屉）
  useEffect(() => {
    if (!job) return
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = "hidden"
    const handleEsc = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return
      e.preventDefault()
      e.stopImmediatePropagation()
      if (!sending) onClose()
    }
    document.addEventListener("keydown", handleEsc, true)
    return () => {
      document.body.style.overflow = prevOverflow
      document.removeEventListener("keydown", handleEsc, true)
    }
  }, [job, sending, onClose])

  // 点击外部收起「设为默认话术」菜单
  useEffect(() => {
    if (!saveMenuOpen) return
    const onDown = (e: MouseEvent) => {
      if (saveMenuRef.current && !saveMenuRef.current.contains(e.target as Node)) {
        setSaveMenuOpen(false)
      }
    }
    document.addEventListener("mousedown", onDown)
    return () => document.removeEventListener("mousedown", onDown)
  }, [saveMenuOpen])

  if (!job || typeof document === "undefined") return null

  const resolvedTrackId =
    resumePreview?.selection?.trackId ??
    (trackId != null && trackId > 0 ? trackId : job.bestTrackId != null && job.bestTrackId > 0 ? job.bestTrackId : null)

  const handleSaveAsDefault = async (scope: "global" | "track") => {
    const text = message.trim()
    if (!text || savingDefault || sending) return
    if (scope === "track" && !resolvedTrackId) return
    setSaveMenuOpen(false)
    setSavingDefault(true)
    setAiNote(null)
    try {
      const res = await fetch(`${API_BASE}/api/boss/config/say-hi`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          sayHi: text,
          scope,
          ...(scope === "track" && resolvedTrackId ? { trackId: resolvedTrackId } : {}),
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setAiNote({ type: "error", text: data.message || "保存默认打招呼语失败，请稍后重试。" })
        return
      }
      if (scope === "track") {
        setTrackSayHiOverride(text)
      } else {
        setGlobalSayHi(text)
        if (typeof window !== "undefined") {
          window.dispatchEvent(new CustomEvent("zeqi:boss-sayhi-updated", { detail: { sayHi: text } }))
        }
      }
      setDefaultSayHi(text)
      setSourceTag("default")
      setAiNote({
        type: "info",
        text: data.message || (scope === "track" ? "已设为当前求职方向专属默认话术" : "已设为 Boss 全局默认打招呼语"),
      })
    } catch {
      setAiNote({ type: "error", text: "保存默认打招呼语失败，请检查后端连接。" })
    } finally {
      setSavingDefault(false)
    }
  }

  const selectResume = async (resumeId: number | null) => {
    const session = sessionRef.current
    const revision = ++resumeRevision.current
    const isCurrent = () => session === sessionRef.current && revision === resumeRevision.current
    setSelectedResumeId(resumeId)
    setResumePreview(null)
    setPreviewLoading(true)
    setSendError(null)
    setAiNote(null)
    try {
      const preview = await fetchBossResumePreview({ jobId: job.id, resumeId, trackId })
      if (!isCurrent()) return
      setResumePreview(preview)
      if (!preview.hasImage) setSendImgResume(false)
    } catch (e) {
      if (isCurrent()) setSendError(e instanceof Error ? e.message : "简历预览失败")
    } finally {
      if (isCurrent()) setPreviewLoading(false)
    }
  }

  const handleGenerateLiveAi = async () => {
    if (generatingAi || sending || !resumePreview) return
    const session = sessionRef.current
    const revision = editRevision.current
    const resumeAtStart = resumeRevision.current
    setGeneratingAi(true)
    setAiNote(null)
    try {
      const res = await fetch(`${API_BASE}/api/ai/greeting/preview`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          jobId: job.id,
          invokeLlm: true,
          ...(selectedResumeId ? { resumeId: selectedResumeId } : {}),
          trackId: resumePreview.selection.trackId,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (session !== sessionRef.current) return
      if (resumeAtStart !== resumeRevision.current) return
      if (!res.ok || !data.success) {
        setAiNote({
          type: "error",
          text: data.message || "AI 生成失败，请检查「设置 → 大模型 API」配置",
        })
        return
      }
      if (data.wouldSkipJob) {
        setAiNote({
          type: "warn",
          text: "AI 判定该岗位与你的简历/期望差异较大（返回了 false），未覆盖现有文本；如确定要投可手动编辑后发送。",
        })
        return
      }
      const generated = typeof data.generatedGreeting === "string" ? data.generatedGreeting.trim() : ""
      if (!generated) {
        setAiNote({ type: "warn", text: "模型未返回有效文本，请重试或手动修改。" })
        return
      }
      if (revision !== editRevision.current) {
        setAiNote({ type: "info", text: "已保留你在生成期间编辑的文本。" })
        return
      }
      setMessage(generated)
      setSourceTag("ai_live")
      setAiNote({
        type: "info",
        text: `已按「设置」中的脱敏 AI 模板生成（${data.modelUsed || "当前模型"}${data.elapsedMs ? ` · ${data.elapsedMs}ms` : ""}），可继续微调后再发。`,
      })
    } catch {
      if (session === sessionRef.current && resumeAtStart === resumeRevision.current) {
        setAiNote({ type: "error", text: "请求 AI 生成接口失败，请确认后端运行正常。" })
      }
    } finally {
      if (session === sessionRef.current) setGeneratingAi(false)
    }
  }

  const handleConfirm = async () => {
    if (!canSubmit || !resumePreview?.selection) return
    const session = sessionRef.current
    setSendError(null)
    try {
      const error = await onConfirm(job, {
        customGreeting: message.trim(),
        sendImgResume: sendImgResume && Boolean(resumePreview?.hasImage),
        allowRepeatChat,
        resumeId: selectedResumeId,
        trackId: resumePreview.selection.trackId,
        expectedResume: resumePreview.selection,
      })
      if (session === sessionRef.current) setSendError(error)
    } catch {
      if (session === sessionRef.current) setSendError("发送请求失败，请重试。")
    }
  }

  const alreadyContactedInDb =
    job.deliveryStatus === "已投递" || job.deliveryStatus === "沟通中" || job.deliveryStatus === "已沟通"

  const sourceBadge =
    sourceTag === "ai_deep"
      ? { label: "已载入 P3 AI 深度定制开场白", cls: "bg-violet-500/12 text-violet-700 dark:text-violet-300" }
      : sourceTag === "job_tailored"
      ? { label: "已载入本岗保存的开场白", cls: "bg-violet-500/12 text-violet-700 dark:text-violet-300" }
      : sourceTag === "ai_live"
      ? { label: "AI 现场定制生成", cls: "bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf]" }
      : sourceTag === "manual"
      ? { label: "已手动微调", cls: "bg-blue-500/12 text-blue-700 dark:text-blue-300" }
      : { label: "默认打招呼语（兜底底稿）", cls: "bg-slate-100 dark:bg-white/10 text-slate-600 dark:text-slate-300" }

  const canSubmit = !loadingDraft && !generatingAi && !sending && !bgDeliverBusy && !!resumePreview && message.trim().length > 0
  const resumeImgExists = Boolean(resumePreview?.hasImage)
  const imageVersion = resumes.find((r) => r.id === resumePreview?.resumeId)

  // 仅展示本岗专属定制版 + 通用母版，彻底隐藏其他公司/其他岗位的单岗定制版，防止误发
  const currentJobTailoredResumes = resumes
    .filter(
      (r) =>
        (r.resumeKind || "MASTER").toUpperCase() === "TAILORED" &&
        (r.targetPlatform || "").trim().toLowerCase() === "boss" &&
        r.targetJobId != null &&
        Number(r.targetJobId) === Number(job.id)
    )
    .sort((a, b) => {
      const aTrackMatch = resolvedTrackId != null && a.targetTrackId != null && Number(a.targetTrackId) === Number(resolvedTrackId) ? 0 : 1
      const bTrackMatch = resolvedTrackId != null && b.targetTrackId != null && Number(b.targetTrackId) === Number(resolvedTrackId) ? 0 : 1
      return aTrackMatch - bTrackMatch
    })
  const generalResumes = resumes.filter((r) => (r.resumeKind || "MASTER").toUpperCase() !== "TAILORED")
  const selectableResumes = [...currentJobTailoredResumes, ...generalResumes]

  return createPortal(
    <div
      className="fixed inset-0 z-[9999] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-label="发送打招呼前确认"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !sending) onClose()
      }}
    >
      <div className="celadon-corners w-full max-w-xl rounded-2xl border border-[#d7e0ec] dark:border-white/[0.12] bg-white dark:bg-[#171d29] shadow-2xl overflow-hidden animate-in zoom-in-95 duration-150">
        {/* 顶栏 */}
        <div className="flex items-start justify-between gap-3 border-b border-[#d7e0ec]/80 dark:border-white/10 px-5 py-4">
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <span className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf]">
                <Send className="h-3.5 w-3.5" />
              </span>
              <h3 className="text-base font-bold text-foreground truncate">发送打招呼前确认</h3>
            </div>
            <p className="mt-1 text-xs text-muted-foreground truncate">
              <strong className="text-foreground font-medium">{job.jobName || "未命名岗位"}</strong>
              {job.companyName ? ` · ${job.companyName}` : ""}
              {job.salary && <span className="inline-block privacy-mask-strong"> · {job.salary}</span>}
              {job.hrName ? ` · ${job.hrName}` : ""}
            </p>
          </div>
          <button
            type="button"
            disabled={sending}
            onClick={onClose}
            aria-label="关闭确认框"
            className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground transition-colors disabled:opacity-40"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* 正文编辑区 */}
        <div className="p-5 space-y-3.5">
          {alreadyContactedInDb && (
            <div className="flex items-start gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-300">
              <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
              <span>
                本地记录显示该岗位状态为「{job.deliveryStatus}」。如确认要向该 HR 二次发消息，请勾选下方「遇继续沟通仍发送」。
              </span>
            </div>
          )}

          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className={`inline-flex items-center rounded-full px-2.5 py-0.5 text-[11px] font-medium ${sourceBadge.cls}`}>
              {sourceBadge.label}
            </span>
            <div className="flex items-center gap-1.5">
              {tailoredSayHi && message.trim() !== tailoredSayHi && (
                <button
                  type="button"
                  disabled={generatingAi || sending}
                  onClick={() => {
                    setMessage(tailoredSayHi)
                    setSourceTag("ai_deep")
                    setAiNote(null)
                  }}
                  className="inline-flex items-center gap-1 rounded-lg border border-violet-500/30 bg-violet-500/10 px-2 py-1 text-[11px] font-medium text-violet-700 dark:text-violet-300 hover:bg-violet-500/15 transition-colors"
                >
                  用 P3 开场白
                </button>
              )}
              {defaultSayHi && message.trim() !== defaultSayHi && (
                <button
                  type="button"
                  disabled={generatingAi || sending}
                  onClick={() => {
                    setMessage(defaultSayHi)
                    setSourceTag("default")
                    setAiNote(null)
                  }}
                  className="inline-flex items-center gap-1 rounded-lg border border-[#d7e0ec] dark:border-white/15 px-2 py-1 text-[11px] text-muted-foreground hover:text-foreground hover:bg-slate-50 dark:hover:bg-white/[0.06] transition-colors"
                >
                  <RotateCcw className="h-3 w-3" />
                  用默认底稿
                </button>
              )}
              {message.trim().length > 0 && (
                <div className="relative" ref={saveMenuRef}>
                  {resolvedTrackId ? (
                    <button
                      type="button"
                      disabled={loadingDraft || generatingAi || sending || savingDefault}
                      onClick={() => setSaveMenuOpen((v) => !v)}
                      className="inline-flex items-center gap-1 rounded-lg border border-teal-500/35 bg-teal-500/10 px-2 py-1 text-[11px] font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-500/15 transition-colors disabled:opacity-50"
                    >
                      {savingDefault ? <Loader2 className="h-3 w-3 animate-spin" /> : <BookmarkCheck className="h-3 w-3" />}
                      <span>设为默认话术</span>
                      <ChevronDown className="h-3 w-3" />
                    </button>
                  ) : (
                    <button
                      type="button"
                      disabled={loadingDraft || generatingAi || sending || savingDefault || message.trim() === globalSayHi}
                      onClick={() => void handleSaveAsDefault("global")}
                      className="inline-flex items-center gap-1 rounded-lg border border-teal-500/35 bg-teal-500/10 px-2 py-1 text-[11px] font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-500/15 transition-colors disabled:opacity-50"
                    >
                      {savingDefault ? <Loader2 className="h-3 w-3 animate-spin" /> : <BookmarkCheck className="h-3 w-3" />}
                      <span>{message.trim() === globalSayHi ? "已是默认话术" : "设为默认话术"}</span>
                    </button>
                  )}
                  {saveMenuOpen && resolvedTrackId && (
                    <div className="absolute right-0 top-8 z-50 w-64 rounded-xl border border-[#d7e0ec] dark:border-white/15 bg-white dark:bg-[#171d29] shadow-xl p-1.5 space-y-1 text-left">
                      <button
                        type="button"
                        disabled={savingDefault}
                        onClick={() => void handleSaveAsDefault("global")}
                        className="w-full rounded-lg px-2.5 py-2 text-left hover:bg-slate-100 dark:hover:bg-white/10 transition-colors"
                      >
                        <div className="text-[11.5px] font-semibold text-foreground">
                          存为 Boss 全局默认话术
                          {message.trim() === globalSayHi && (
                            <span className="ml-1.5 text-[10px] font-normal text-teal-600 dark:text-teal-400">当前一致</span>
                          )}
                        </div>
                        <div className="text-[10.5px] text-muted-foreground mt-0.5">
                          所有 Boss 岗位未配专属语时自动载入
                        </div>
                      </button>
                      <button
                        type="button"
                        disabled={savingDefault}
                        onClick={() => void handleSaveAsDefault("track")}
                        className="w-full rounded-lg px-2.5 py-2 text-left hover:bg-slate-100 dark:hover:bg-white/10 transition-colors"
                      >
                        <div className="text-[11.5px] font-semibold text-foreground truncate">
                          存为「{activeTrackName || "当前方向"}」专属话术
                          {message.trim() === trackSayHiOverride && (
                            <span className="ml-1.5 text-[10px] font-normal text-teal-600 dark:text-teal-400">当前一致</span>
                          )}
                        </div>
                        <div className="text-[10.5px] text-muted-foreground mt-0.5">
                          仅本方向生效，优先于全局默认底稿
                        </div>
                      </button>
                    </div>
                  )}
                </div>
              )}
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={loadingDraft || generatingAi || sending || !resumePreview}
                onClick={handleGenerateLiveAi}
                className="h-7 rounded-lg px-2.5 text-[11.5px] border-violet-500/35 text-violet-700 dark:text-violet-300 hover:bg-violet-500/10"
              >
                {generatingAi ? (
                  <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
                ) : (
                  <Sparkles className="mr-1 h-3.5 w-3.5" />
                )}
                {generatingAi ? "AI 生成中…" : "AI 现场生成一句"}
              </Button>
            </div>
          </div>

          <div className="space-y-1.5">
            <textarea
              rows={5}
              value={message}
              disabled={loadingDraft || sending}
              onChange={(e) => {
                editRevision.current++
                setMessage(e.target.value)
                setSourceTag("manual")
              }}
              placeholder={loadingDraft ? "正在读取开场白草稿..." : "请输入准备发送给 HR 的打招呼消息（所见即所发）"}
              className="flex w-full rounded-xl border border-[#cbd5e1] dark:border-white/[0.16] bg-[#f8fafc] focus:bg-white dark:bg-[#0d111a] px-3.5 py-2.5 text-sm leading-6 text-foreground placeholder:text-slate-400 dark:placeholder:text-slate-500 focus:outline-none focus:ring-2 focus:ring-[#00BEBD]/30 focus:border-[#00BEBD] transition-colors"
            />
            <div className="flex items-center justify-between text-[11px] text-muted-foreground">
              <Tooltip
                openOnClick
                maxWidth={340}
                content={
                  <div className="space-y-1 text-[11.5px] leading-5">
                    <div>· 所见即所发：确认后直接发送上方原文，不会在后台改写。</div>
                    <div>· 防连发建议：若只想发这一句，建议在 Boss 直聘 App / 网页端关闭自带的「自动打招呼语」。</div>
                  </div>
                }
              >
                <button
                  type="button"
                  className="inline-flex items-center gap-1 text-[11px] text-muted-foreground hover:text-foreground transition-colors cursor-pointer"
                >
                  <Info className="h-3.5 w-3.5 text-slate-400" />
                  <span>发送说明</span>
                </button>
              </Tooltip>
              <span className="tabular-nums">{message.trim().length} 字</span>
            </div>
          </div>

          {aiNote && (
            <div
              className={`rounded-xl border px-3 py-2 text-xs leading-relaxed ${
                aiNote.type === "error"
                  ? "border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-300"
                  : aiNote.type === "warn"
                  ? "border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-300"
                  : "border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300"
              }`}
            >
              {aiNote.text}
            </div>
          )}

          {/* 本次发送行为微调 */}
          <div className="rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-[#0d111a]/70 p-3 space-y-2.5 text-xs">
            {selectableResumes.length > 0 && (
              <div className="space-y-1.5 pb-2 border-b border-slate-200/70 dark:border-white/10">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="flex items-center gap-2 text-foreground font-medium">
                    <FileText className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                    <span>本次使用简历模板</span>
                    {resumePreview?.source === "JOB_TAILORED" && (
                      <span className="rounded-full bg-violet-500/15 px-2 py-0.2 text-[10px] font-semibold text-violet-700 dark:text-violet-300">
                        已匹配本岗定制版
                      </span>
                    )}
                    {resumePreview?.source === "TRACK_BOUND" && (
                      <span className="rounded-full bg-teal-500/15 px-2 py-0.2 text-[10px] font-semibold text-teal-700 dark:text-teal-300">
                        已按岗位绑定母版匹配
                      </span>
                    )}
                  </span>
                  <select
                    value={selectedResumeId ?? ""}
                    aria-label="本次使用简历模板"
                    disabled={sending || loadingDraft}
                    onChange={(e) => void selectResume(e.target.value ? Number(e.target.value) : null)}
                    className="h-7 max-w-[260px] rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#141a26] px-2 text-xs text-foreground outline-none focus:border-teal-500 privacy-mask-strong"
                  >
                    <option value="">自动匹配本岗或默认简历</option>
                    {selectableResumes.map((r) => (
                      <option key={r.id} value={r.id}>
                        {(r.resumeKind || "MASTER").toUpperCase() === "TAILORED" ? "[本岗定制] " : ""}
                        {r.title || r.fileName}
                      </option>
                    ))}
                  </select>
                </div>
                {resumePreview?.title && (
                  <p className="text-[11px] text-muted-foreground privacy-mask-strong">当前选用 {resumePreview.title}</p>
                )}
              </div>
            )}

            <label
              className={`flex items-center justify-between gap-2 ${
                resumeImgExists ? "cursor-pointer" : "opacity-60 cursor-not-allowed"
              }`}
            >
              <span className="flex items-center gap-2 text-foreground">
                <input
                  type="checkbox"
                checked={sendImgResume && resumeImgExists}
                  disabled={!resumeImgExists || sending}
                  onChange={(e) => setSendImgResume(e.target.checked)}
                  className="h-3.5 w-3.5 rounded accent-[#00BEBD]"
                />
                <ImageIcon className="h-3.5 w-3.5 text-slate-500" />
                <span>发完文字后自动附带图片简历</span>
              </span>
              <span className="text-[11px] text-muted-foreground truncate max-w-[190px]">
                {loadingDraft || previewLoading ? "正在匹配简历…" : resumeImgExists ? "已配置图片" : resumePreview ? "未配置图片" : "预览不可用"}
              </span>
            </label>
            {resumeImgExists && imageVersion?.imagePredatesSuggestion && (
              <p className="text-[11px] text-amber-800 dark:text-amber-300">建议已更新，若已修改简历请重新上传定稿图。</p>
            )}
            {!loadingDraft && !previewLoading && !resumePreview && (
              <Button type="button" variant="outline" size="sm" onClick={() => void selectResume(selectedResumeId)}>
                重试预览
              </Button>
            )}

            <label className="flex items-center justify-between gap-2 cursor-pointer">
              <span className="flex items-center gap-2 text-foreground">
                <input
                  type="checkbox"
                  checked={allowRepeatChat}
                  disabled={sending}
                  onChange={(e) => setAllowRepeatChat(e.target.checked)}
                  className="h-3.5 w-3.5 rounded accent-[#00BEBD]"
                />
                <span>若该岗显示「继续沟通」（曾聊过）仍发送此消息</span>
              </span>
              <span className="text-[11px] text-muted-foreground shrink-0">
                {allowRepeatChat ? "允许二次跟进" : "默认跳过防打扰"}
              </span>
            </label>
          </div>

          {bgDeliverBusy && (
            <div className="flex items-center gap-2 rounded-xl border border-teal-500/35 bg-teal-500/10 px-3 py-2 text-xs text-teal-800 dark:text-teal-200">
              <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin motion-reduce:animate-none text-teal-600 dark:text-teal-400" />
              <span className="min-w-0 leading-relaxed">
                {confirming ? '正在确认是否加入队列，请稍候' : '这个岗位正在队列中，可在任务中心查看进度'}
              </span>
            </div>
          )}
        </div>

        {/* 底栏 */}
        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc]/80 dark:bg-[#101520] px-5 py-3">
          <Link
            href="/boss?tab=config&focus=sayHi"
            onClick={() => {
              onClose()
              if (typeof window !== "undefined") {
                window.dispatchEvent(new CustomEvent("zeqi:focus-boss-sayhi"))
              }
            }}
            className="text-[11.5px] font-medium text-teal-700 dark:text-teal-300 hover:underline underline-offset-2 transition-colors"
          >
            修改默认固定话术 →
          </Link>
          <div className="flex items-center gap-2">
            {sendError && <span role="alert" className="max-w-xs text-xs text-rose-700 dark:text-rose-300">{sendError}</span>}
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={sending}
              onClick={onClose}
              className="h-9 rounded-xl px-4 text-xs"
            >
              取消
            </Button>
            <Button
              type="button"
              size="sm"
              disabled={!canSubmit}
              onClick={() => void handleConfirm()}
              className="h-9 rounded-xl bg-[#00BEBD] hover:bg-[#00a6a5] text-white px-4 text-xs font-semibold shadow-sm"
            >
              {sending ? (
                <>
                  <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                  正在确认是否加入…
                </>
              ) : bgDeliverBusy ? (
                <>
                  <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin motion-reduce:animate-none" />
                  {confirming ? '正在确认是否加入' : '已在队列中'}
                </>
              ) : (
                <>
                  <Send className="mr-1.5 h-3.5 w-3.5" />
                  确认并发送打招呼
                </>
              )}
            </Button>
          </div>
        </div>
      </div>
    </div>,
    document.body
  )
}
