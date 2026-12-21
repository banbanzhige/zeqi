'use client'

import { useEffect, useState } from 'react'
import { createPortal } from 'react-dom'
import { AlertTriangle, Check, Loader2, ShieldCheck, Sparkles, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { API_BASE } from '@/lib/api'

export type ResumeSanitizePreviewData = {
  resumeId: number
  expectedUpdatedAt?: string | null
  title: string
  fileName?: string | null
  sanitizedText: string
  maskedCount?: number
  warnings?: string[]
  /** 是否以「确认后交给 AI 整理」为主操作（0-Key 时为 false，仅保存本机版） */
  allowAiParse: boolean
  /** 原地替换母版原件后衔接 AI 整理时，保留原有自定义打招呼精炼简介与旧图清理告警 */
  preserveSummary?: boolean
  modelLabel?: string | null
}

export type ResumeSanitizePreviewOutcome = {
  resumeId: number
  updatedAt?: string | null
  usedAi: boolean
  parseMode?: string | null
  edited: boolean
  sanitizedText: string
  message: string
  warnings?: string[]
}

const MAX_AI_INPUT_CHARS = 12000

/**
 * 本地 PDF / Word / 文本简历上传后的脱敏正文核对弹窗。
 * 用于在内容外发给外部大模型前，让用户快速确认是否存在双栏串行、错序或漏脱敏，并可直接删改。
 */
export default function ResumeSanitizePreviewModal({
  data,
  onCancelKeepLocal,
  onCompleted,
}: {
  data: ResumeSanitizePreviewData | null
  onCancelKeepLocal: () => void
  onCompleted: (outcome: ResumeSanitizePreviewOutcome) => void
}) {
  const [draftText, setDraftText] = useState('')
  const [submittingMode, setSubmittingMode] = useState<'local' | 'ai' | null>(null)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    if (!data) return
    setDraftText(data.sanitizedText || '')
    setSubmittingMode(null)
    setError(null)
  }, [data])

  useEffect(() => {
    if (!data) return
    const prevOverflow = document.body.style.overflow
    const ownsScrollLock = prevOverflow !== 'hidden'
    if (ownsScrollLock) document.body.style.overflow = 'hidden'
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !submittingMode) {
        e.preventDefault()
        onCancelKeepLocal()
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => {
      if (ownsScrollLock) document.body.style.overflow = prevOverflow
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [data, submittingMode, onCancelKeepLocal])

  if (!data || typeof document === 'undefined') return null

  const normalizedInitial = (data.sanitizedText || '').trim()
  const normalizedCurrent = draftText.trim()
  const isEdited = normalizedCurrent !== normalizedInitial
  const charCount = normalizedCurrent.length
  const maskedCount = Math.max(0, Number(data.maskedCount ?? 0))
  const warnings = (data.warnings ?? []).filter((w) => typeof w === 'string' && w.trim().length > 0)

  const handleSubmit = async (useAi: boolean) => {
    if (submittingMode) return
    if (!useAi && !isEdited) {
      onCompleted({
        resumeId: data.resumeId,
        updatedAt: data.expectedUpdatedAt,
        usedAi: false,
        parseMode: 'LOCAL_RULE',
        edited: false,
        sanitizedText: normalizedInitial,
        message: '已保留本机脱敏版（未外发至大模型），可随时在简历中心再次 AI 识别',
        warnings,
      })
      return
    }
    if (normalizedCurrent.length < 10) {
      setError('简历正文过短，请保留至少 10 个有效字符后再继续。')
      return
    }

    setSubmittingMode(useAi ? 'ai' : 'local')
    setError(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${data.resumeId}/reparse`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          useAi,
          sanitizedText: normalizedCurrent,
          expectedUpdatedAt: data.expectedUpdatedAt,
          ...(data.preserveSummary ? { preserveSummary: true } : {}),
        }),
      })
      const body = await res.json().catch(() => ({}))
      if (!res.ok || !body.success) {
        setError(body.message || (useAi ? 'AI 整理失败，本机版已保留，请重试或先使用本机版' : '保存修改失败，请重试'))
        return
      }
      const nextText = typeof body.sanitizedText === 'string' ? body.sanitizedText : normalizedCurrent
      const parseMode = typeof body.parseMode === 'string' ? body.parseMode : null
      const aiSucceeded = useAi && parseMode === 'AI_STRUCTURED'
      onCompleted({
        resumeId: data.resumeId,
        updatedAt: typeof body.resume?.updatedAt === 'string' ? body.resume.updatedAt : null,
        usedAi: aiSucceeded,
        parseMode,
        edited: isEdited,
        sanitizedText: nextText,
        message: useAi
          ? aiSucceeded
            ? '已完成脱敏核对与 AI 结构化整理，可直接用于方向填充'
            : '已保存核对后的脱敏正文（AI 暂不可用，已自动保留本机规则版）'
          : '已保存修改并更新本机规则识别结果（未外发至大模型）',
        warnings: Array.isArray(body.warnings) ? body.warnings : warnings,
      })
    } catch {
      setError(useAi ? '请求失败，本机脱敏版已安全保存，请检查服务后重试' : '保存修改失败，请检查后端连接')
    } finally {
      setSubmittingMode(null)
    }
  }

  return createPortal(
    <div
      className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-labelledby="zeqi-sanitize-preview-title"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !submittingMode) {
          onCancelKeepLocal()
        }
      }}
    >
      <div
        className="w-full max-w-2xl rounded-2xl border border-slate-200/90 dark:border-white/15 bg-white dark:bg-[#171d29] shadow-2xl overflow-hidden flex flex-col max-h-[88vh] animate-in zoom-in-95 duration-150"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-start justify-between gap-3 px-5 pt-4 pb-3 border-b border-slate-100 dark:border-white/[0.08]">
          <div className="min-w-0 space-y-0.5">
            <h2
              id="zeqi-sanitize-preview-title"
              className="text-[15px] font-semibold text-foreground flex items-center gap-1.5"
            >
              <ShieldCheck className="h-4 w-4 text-teal-600 dark:text-teal-400 shrink-0" />
              <span>{data.allowAiParse ? '发送给 AI 前，快速核对脱敏正文' : '核对或微调本地提取正文'}</span>
            </h2>
            <p className="text-[11.5px] text-muted-foreground truncate privacy-mask">
              已安全保存本机版：{data.title}
              {data.fileName && data.fileName !== data.title ? `（${data.fileName}）` : ''}
            </p>
          </div>
          <button
            type="button"
            disabled={Boolean(submittingMode)}
            onClick={onCancelKeepLocal}
            aria-label="关闭并保留本机版"
            className="inline-flex h-7 w-7 items-center justify-center rounded-md text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground transition-colors cursor-pointer shrink-0 disabled:opacity-50"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="flex-1 overflow-y-auto px-5 py-3.5 space-y-3">
          <div className="rounded-xl border border-teal-500/25 bg-teal-500/[0.06] px-3.5 py-2.5 text-[11.5px] text-teal-950 dark:text-teal-100 space-y-1">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="font-medium">
                {maskedCount > 0
                  ? `已自动脱敏 ${maskedCount} 处隐私信息（手机、邮箱、证件、住址等）`
                  : '已完成本机隐私扫描（未检出常见手机号/邮箱/证件）'}
              </span>
              <span className="text-[10.5px] text-muted-foreground">支持 Alt + P 一键遮蔽</span>
            </div>
            <p className="text-[11px] text-muted-foreground leading-relaxed">
              双栏排版或自由文本框 PDF 偶尔会出现左右串行或漏打码，请花几秒扫一眼姓名、联系方式与段落顺序，可直接删改（提交前系统会再次自动脱敏）。日常建议优先同步平台在线简历或上传单栏文字版简历。
            </p>
          </div>

          {warnings.length > 0 && (
            <div className="rounded-xl border border-amber-400/40 bg-amber-500/10 px-3.5 py-2 text-[11.5px] text-amber-900 dark:text-amber-200 space-y-1">
              {warnings.map((w, i) => (
                <div key={i} className="flex items-start gap-1.5">
                  <AlertTriangle className="h-3.5 w-3.5 mt-0.5 shrink-0" />
                  <span>{w}</span>
                </div>
              ))}
            </div>
          )}

          <div className="space-y-1.5">
            <div className="flex items-center justify-between gap-2 text-[11px] text-muted-foreground">
              <label htmlFor="zeqi-sanitize-preview-textarea" className="font-medium text-foreground/85">
                脱敏后正文（可直接编辑或手动删去敏感词）
              </label>
              <span className="tabular-nums">
                {charCount.toLocaleString()} 字
                {data.allowAiParse && charCount > MAX_AI_INPUT_CHARS
                  ? ` · AI 将读取前 ${MAX_AI_INPUT_CHARS.toLocaleString()} 字`
                  : ''}
                {isEdited ? ' · 已修改' : ''}
              </span>
            </div>
            <textarea
              id="zeqi-sanitize-preview-textarea"
              value={draftText}
              disabled={Boolean(submittingMode)}
              onChange={(e) => {
                setDraftText(e.target.value)
                if (error) setError(null)
              }}
              rows={13}
              spellCheck={false}
              className="w-full rounded-xl border border-slate-200 dark:border-white/15 bg-slate-50/70 dark:bg-white/[0.03] px-3.5 py-2.5 text-xs leading-relaxed text-foreground font-mono focus:outline-none focus:ring-2 focus:ring-primary/35 focus:border-primary resize-y privacy-mask-strong disabled:opacity-65"
            />
          </div>

          {error && (
            <p role="alert" className="rounded-lg border border-rose-400/35 bg-rose-500/10 px-3 py-2 text-xs text-rose-800 dark:text-rose-200">
              {error}
            </p>
          )}
        </div>

        <div className="flex flex-wrap items-center justify-between gap-2 px-5 py-3 border-t border-slate-100 dark:border-white/[0.08] bg-slate-50/70 dark:bg-white/[0.02]">
          <span className="text-[11px] text-muted-foreground">
            {data.allowAiParse
              ? `将发送给已配置的 ${data.modelLabel || '大模型'} 整理（约 20–60 秒）`
              : '仅在本机重新提取技能与摘要，不外发至任何外部服务'}
          </span>
          <div className="flex items-center gap-2 shrink-0">
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={Boolean(submittingMode)}
              onClick={() => (data.allowAiParse ? void handleSubmit(false) : onCancelKeepLocal())}
              className="h-8 rounded-lg px-3 text-xs"
            >
              {submittingMode === 'local' && <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />}
              {data.allowAiParse
                ? isEdited
                  ? '保存修改，暂不发 AI'
                  : '仅保留本机版'
                : '取消'}
            </Button>
            {data.allowAiParse ? (
              <Button
                type="button"
                size="sm"
                disabled={Boolean(submittingMode)}
                onClick={() => void handleSubmit(true)}
                className="h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-3.5 text-xs"
              >
                {submittingMode === 'ai' ? (
                  <>
                    <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
                    AI 整理中…
                  </>
                ) : (
                  <>
                    <Sparkles className="mr-1 h-3.5 w-3.5" />
                    确认无误，交给 AI 整理
                  </>
                )}
              </Button>
            ) : (
              <Button
                type="button"
                size="sm"
                disabled={Boolean(submittingMode) || !isEdited}
                onClick={() => void handleSubmit(false)}
                className="h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-3.5 text-xs"
              >
                {submittingMode === 'local' ? (
                  <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
                ) : (
                  <Check className="mr-1 h-3.5 w-3.5" />
                )}
                保存并更新识别
              </Button>
            )}
          </div>
        </div>
      </div>
    </div>,
    document.body
  )
}
