'use client'

import React, { useEffect, useMemo, useState } from 'react'
import {
  AlertTriangle,
  ArrowRight,
  Check,
  CheckCircle2,
  Compass,
  Copy,
  Download,
  Eye,
  FileEdit,
  FileText,
  Image as ImageIcon,
  ListOrdered,
  Loader2,
  MessageSquareText,
  Pencil,
  Printer,
  RefreshCw,
  Save,
  Scissors,
  Sparkles,
  Target,
  Trash2,
  Upload,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { InfoTip } from '@/components/ui/tooltip'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { API_BASE } from '@/lib/api'
import { isImeSafeEnter } from '@/lib/utils'
import { useLocalStorageValue } from '@/lib/useLocalStorageValue'
import { printTailoredResumeMarkdown } from '@/app/boss/analysis/tailored-resume-print'
import ResumeMarkdownPreview from './ResumeMarkdownPreview'
import {
  ResumeSummary,
  ResumeTailorWorkbenchResult,
} from '@/app/preferences/components/resume-types'

const PLATFORM_LABELS: Record<string, string> = {
  boss: 'Boss直聘',
  liepin: '猎聘',
  zhilian: '智联',
  '51job': '51job',
  job51: '51job',
  soe: '央国企招聘',
  wpin: '外聘网',
  gxrc: '广西人才网',
  custom: '外部 JD',
}

const EMPTY_KEYWORDS: ResumeTailorWorkbenchResult['keywordAlignments'] = []
const EMPTY_REWRITES: ResumeTailorWorkbenchResult['rewriteSuggestions'] = []

function highlightPlaceholders(text: string): React.ReactNode {
  if (!text) return null
  const parts = text.split(/(\[待补充真实数据[^\]]*\])/g)
  return parts.map((p, idx) =>
    p.startsWith('[待补充真实数据') && p.endsWith(']') ? (
      <span
        key={idx}
        className="inline-block rounded bg-amber-100 dark:bg-amber-950/70 border border-amber-300/80 dark:border-amber-700/60 px-1.5 py-0.2 text-[11px] font-semibold text-amber-900 dark:text-amber-300 mx-0.5"
      >
        {p}
      </span>
    ) : (
      <React.Fragment key={idx}>{p}</React.Fragment>
    )
  )
}

function statusPillClass(bucket?: string): string {
  switch (bucket) {
    case 'INTERVIEW':
      return 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 border-emerald-500/30'
    case 'PENDING':
      return 'bg-teal-500/15 text-teal-700 dark:text-teal-300 border-teal-500/30'
    case 'DELIVERED':
      return 'bg-sky-500/15 text-sky-700 dark:text-sky-300 border-sky-500/30'
    case 'CLOSED':
      return 'bg-slate-200/80 dark:bg-white/10 text-slate-600 dark:text-slate-400 border-slate-300/60'
    default:
      return 'bg-violet-500/15 text-violet-700 dark:text-violet-300 border-violet-500/30'
  }
}

function parseDoneIndexes(raw: string | null): number[] {
  if (!raw) return []
  try {
    const parsed: unknown = JSON.parse(raw)
    return Array.isArray(parsed) ? parsed.filter((value): value is number => typeof value === 'number') : []
  } catch {
    return []
  }
}

export default function TailorAdviceBoard({
  resume,
  tailorReport,
  summaryText,
  fallbackMarkdown,
  parentMaster,
  saving,
  regenerating,
  imageBusy,
  imageVersion,
  editingTitle,
  titleDraft,
  onStartEditTitle,
  onChangeTitleDraft,
  onSaveTitle,
  onCancelEditTitle,
  onSaveGreeting,
  onSaveTailoredMarkdown,
  onRenderTailoredImage,
  onNotice,
  onRegenerate,
  onJumpMaster,
  onTriggerImageUpload,
  onDeleteImage,
  onOpenZoomImage,
}: {
  resume: ResumeSummary
  tailorReport: ResumeTailorWorkbenchResult | null
  summaryText: string | null
  fallbackMarkdown: string
  parentMaster: ResumeSummary | null
  saving: boolean
  regenerating: boolean
  imageBusy: boolean
  imageVersion: number
  editingTitle: boolean
  titleDraft: string
  onStartEditTitle: () => void
  onChangeTitleDraft: (v: string) => void
  onSaveTitle: () => Promise<void>
  onCancelEditTitle: () => void
  onSaveGreeting: (greeting: string) => Promise<void>
  onSaveTailoredMarkdown?: (markdown: string) => Promise<void>
  onRenderTailoredImage?: (markdown: string) => Promise<void>
  onNotice?: (n: { type: 'success' | 'error' | 'warning' | 'info'; text: string }) => void
  onRegenerate: () => Promise<void>
  onJumpMaster: (masterId: number) => void
  onTriggerImageUpload: () => void
  onDeleteImage: () => Promise<void>
  onOpenZoomImage: () => void
}) {
  const savedGreeting = summaryText ?? tailorReport?.tailoredGreeting ?? ''
  const [greetingDraft, setGreetingDraft] = useState(savedGreeting)
  const [greetingSource, setGreetingSource] = useState({ resumeId: resume.id, savedGreeting })
  const savedTailoredMarkdown = (tailorReport?.tailoredMarkdown || fallbackMarkdown || '').trim()
  const [tailoredDraft, setTailoredDraft] = useState(savedTailoredMarkdown)
  const [tailoredSource, setTailoredSource] = useState({ resumeId: resume.id, savedTailoredMarkdown })
  const [tailoredViewMode, setTailoredViewMode] = useState<'preview' | 'edit'>('preview')
  const [copiedKey, setCopiedKey] = useState<string | null>(null)
  const [confirmDeleteImageOpen, setConfirmDeleteImageOpen] = useState(false)

  const legacyKey = `zeqi_advice_checked_${resume.id}`
  const reportVersion = tailorReport?.generatedAt ?? JSON.stringify(tailorReport?.rewriteSuggestions ?? [])
  const storageKey = `${legacyKey}_${reportVersion}`
  const canMigrateChecks = !!tailorReport && !tailorReport.sourceResumeUpdatedAt && !tailorReport.sourceJobInputHash
  const [savedChecks, setSavedChecks] = useLocalStorageValue(storageKey, canMigrateChecks ? legacyKey : undefined)
  const doneIndexes = useMemo(() => parseDoneIndexes(savedChecks), [savedChecks])

  if (greetingSource.resumeId !== resume.id || greetingSource.savedGreeting !== savedGreeting) {
    setGreetingSource({ resumeId: resume.id, savedGreeting })
    setGreetingDraft(savedGreeting)
  }

  if (tailoredSource.resumeId !== resume.id || tailoredSource.savedTailoredMarkdown !== savedTailoredMarkdown) {
    setTailoredSource({ resumeId: resume.id, savedTailoredMarkdown })
    setTailoredDraft(savedTailoredMarkdown)
    setTailoredViewMode('preview')
  }

  useEffect(() => {
    if (!canMigrateChecks) return
    try {
      if (!localStorage.getItem(storageKey)) {
        const raw = localStorage.getItem(legacyKey)
        if (raw) {
          localStorage.setItem(storageKey, raw)
          localStorage.removeItem(legacyKey)
        }
      }
    } catch {
      // ignore
    }
  }, [canMigrateChecks, legacyKey, storageKey])

  const toggleRewriteDone = (idx: number) => {
    setSavedChecks((raw) => {
      const prev = parseDoneIndexes(raw)
      const next = prev.includes(idx) ? prev.filter((x) => x !== idx) : [...prev, idx]
      return JSON.stringify(next)
    })
  }

  const handleCopy = async (key: string, text: string) => {
    if (!text.trim()) return
    try {
      await navigator.clipboard.writeText(text)
      setCopiedKey(key)
      setTimeout(() => setCopiedKey(null), 1600)
    } catch {
      // ignore
    }
  }

  const keywords = tailorReport?.keywordAlignments ?? EMPTY_KEYWORDS
  const matchedKeywords = useMemo(() => keywords.filter((k) => k.status === 'MATCHED'), [keywords])
  const emphasizeKeywords = useMemo(() => keywords.filter((k) => k.status !== 'MATCHED' && k.status !== 'GAP'), [keywords])
  const gapKeywords = useMemo(() => keywords.filter((k) => k.status === 'GAP'), [keywords])

  const rewrites = tailorReport?.rewriteSuggestions ?? EMPTY_REWRITES
  const priorityOrder = tailorReport?.priorityOrder || []
  const trims = tailorReport?.trimSuggestions || []

  const doneCount = doneIndexes.filter((i) => i >= 0 && i < rewrites.length).length
  const greetingDirty = greetingDraft.trim() !== savedGreeting.trim()
  const tailoredDirty = tailoredDraft.trim() !== savedTailoredMarkdown.trim()
  const customImgUrl =
    resume.hasImageResume && resume.imageUrl ? `${API_BASE}${resume.imageUrl}?v=${imageVersion}` : null

  const exportBaseName = useMemo(() => {
    const parts = [resume.targetCompanyName, resume.targetJobTitle].filter((v): v is string => Boolean(v && v.trim()))
    const raw = parts.length > 0 ? `定制简历_${parts.join('_')}` : resume.title || `定制简历_${resume.id}`
    return raw.replace(/[\\/:*?"<>|]/g, '_').slice(0, 64)
  }, [resume.targetCompanyName, resume.targetJobTitle, resume.title, resume.id])

  const handlePrintPdf = () => {
    const content = tailoredDraft.trim()
    if (!content) return
    const err = printTailoredResumeMarkdown(exportBaseName, content)
    if (err) {
      onNotice?.({ type: 'error', text: err })
    }
  }

  const handleDownloadMarkdown = () => {
    const content = tailoredDraft.trim()
    if (!content) return
    try {
      const blob = new Blob([content], { type: 'text/markdown;charset=utf-8' })
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = url
      a.download = `${exportBaseName}.md`
      document.body.appendChild(a)
      a.click()
      document.body.removeChild(a)
      URL.revokeObjectURL(url)
    } catch {
      onNotice?.({ type: 'error', text: '导出 Markdown 文件失败，请稍后重试' })
    }
  }

  const copyableAllText = useMemo(() => {
    if (!tailorReport) return fallbackMarkdown.trim()
    const lines: string[] = []
    lines.push(`# ${resume.title}`)
    if (tailorReport.targetPositioning) lines.push(`\n> 投递定位：${tailorReport.targetPositioning}`)
    if (tailorReport.tailoredSummary) lines.push(`\n## 个人优势参考\n${tailorReport.tailoredSummary}`)
    if (rewrites.length) {
      lines.push('\n## 逐条改写建议')
      rewrites.forEach((rw, i) => {
        lines.push(`${i + 1}. [${rw.section || '项目经历'}${rw.projectName ? ` · ${rw.projectName}` : ''}]`)
        if (rw.originalFocus) lines.push(`   - 原表述：${rw.originalFocus}`)
        lines.push(`   - 建议改写：${rw.suggestedRewrite}`)
        if (rw.rationale) lines.push(`   - 理由：${rw.rationale}`)
      })
    }
    if (greetingDraft.trim()) lines.push(`\n## 打招呼开场白\n${greetingDraft.trim()}`)
    return lines.join('\n')
  }, [fallbackMarkdown, tailorReport, resume.title, rewrites, greetingDraft])

  return (
    <div className="space-y-4">
      {/* 顶部总览与操作栏 */}
      <Card>
        <CardContent className="p-4 sm:p-5 space-y-3">
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div className="min-w-0 flex-1 space-y-2">
              {editingTitle ? (
                <div className="flex flex-wrap items-center gap-1.5">
                  <Input
                    value={titleDraft}
                    onChange={(e) => onChangeTitleDraft(e.target.value)}
                    onKeyDown={(e) => {
                      if (isImeSafeEnter(e)) void onSaveTitle()
                      if (e.key === 'Escape') onCancelEditTitle()
                    }}
                    maxLength={60}
                    autoFocus
                    className="h-8 max-w-sm text-sm font-semibold privacy-mask-strong"
                  />
                  <Button
                    type="button"
                    size="sm"
                    disabled={saving}
                    onClick={() => void onSaveTitle()}
                    className="h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-2.5 text-xs"
                  >
                    <Check className="mr-1 h-3.5 w-3.5" />
                    保存名称
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={onCancelEditTitle}
                    className="h-8 rounded-lg px-2.5 text-xs"
                  >
                    取消
                  </Button>
                </div>
              ) : (
                <div className="flex flex-wrap items-center gap-2">
                  <h2
                    onDoubleClick={onStartEditTitle}
                    title="双击可直接重命名"
                    className="text-lg font-bold text-foreground cursor-text privacy-mask-strong"
                  >
                    {resume.title}
                  </h2>
                  <button
                    type="button"
                    onClick={onStartEditTitle}
                    className="inline-flex items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/5 px-2 py-0.5 text-[11px] font-medium text-slate-600 dark:text-slate-300 hover:border-teal-500 hover:text-teal-700"
                  >
                    <Pencil className="h-3 w-3" />
                    重命名
                  </button>
                  {resume.targetJobStatusLabel && (
                    <span
                      className={`rounded-full border px-2 py-0.5 text-[11px] font-semibold ${statusPillClass(
                        resume.targetJobStatusBucket
                      )}`}
                    >
                      {resume.targetJobStatusLabel}
                    </span>
                  )}
                </div>
              )}

              {/* 目标岗位与来源原版信息条 */}
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-violet-500/25 bg-violet-500/[0.05] px-3 py-2 text-xs">
                <div className="flex flex-wrap items-center gap-1.5 text-violet-900 dark:text-violet-200">
                  <Target className="h-3.5 w-3.5 text-violet-600 shrink-0" />
                  <span className="font-semibold">
                    {resume.targetCompanyName ? `${resume.targetCompanyName} · ` : ''}
                    {resume.targetJobTitle || '外部 JD 岗位'}
                  </span>
                  {resume.targetJobSalary && (
                    <span className="font-semibold text-teal-700 dark:text-teal-300 privacy-mask-strong">
                      {resume.targetJobSalary}
                    </span>
                  )}
                  {resume.targetPlatform && (
                    <span className="rounded bg-violet-500/15 px-1.5 py-0.2 text-[10.5px]">
                      {PLATFORM_LABELS[resume.targetPlatform] || resume.targetPlatform}
                    </span>
                  )}
                  {tailorReport?.modelUsed && (
                    <span className="text-[11px] opacity-75">· 模型 {tailorReport.modelUsed}</span>
                  )}
                  {resume.tailorStale && (
                    <span className="rounded-full bg-amber-500/15 px-2 py-0.5 text-[11px] text-amber-900 dark:text-amber-200">
                      母版/JD 已更新
                    </span>
                  )}
                </div>
                {parentMaster && (
                  <button
                    type="button"
                    onClick={() => onJumpMaster(parentMaster.id)}
                    className="text-[11px] font-medium text-violet-700 dark:text-violet-300 hover:underline shrink-0 privacy-mask-strong"
                  >
                    来源原版：《{parentMaster.title}》→
                  </button>
                )}
              </div>
            </div>

            <div className="flex flex-wrap items-center gap-1.5">
              {tailoredDraft.trim() && (
                <>
                  <Button
                    type="button"
                    size="sm"
                    onClick={handlePrintPdf}
                    className="h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white text-xs"
                  >
                    <Printer className="mr-1 h-3.5 w-3.5" />
                    打印 / 存 PDF
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={handleDownloadMarkdown}
                    className="h-8 rounded-lg text-xs border-emerald-500/40 text-emerald-700 dark:text-emerald-300"
                  >
                    <Download className="mr-1 h-3.5 w-3.5" />
                    导出 .md
                  </Button>
                </>
              )}
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={!copyableAllText}
                onClick={() => void handleCopy('all', copyableAllText)}
                className="h-8 rounded-lg text-xs"
              >
                {copiedKey === 'all' ? (
                  <Check className="mr-1 h-3.5 w-3.5 text-emerald-600" />
                ) : (
                  <Copy className="mr-1 h-3.5 w-3.5" />
                )}
                {copiedKey === 'all' ? '已复制清单' : '复制建议清单'}
              </Button>
              {resume.targetJobId && parentMaster && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={regenerating}
                  onClick={() => void onRegenerate()}
                  className="h-8 rounded-lg text-xs"
                >
                  {regenerating ? (
                    <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
                  ) : (
                    <RefreshCw className="mr-1 h-3.5 w-3.5" />
                  )}
                  重新生成建议
                </Button>
              )}
            </div>
          </div>

          {tailorReport?.warnings && tailorReport.warnings.length > 0 && (
            <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200 space-y-0.5">
              {tailorReport.warnings.map((w, i) => (
                <div key={i} className="flex items-start gap-1.5">
                  <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5" />
                  <span>{w}</span>
                </div>
              ))}
            </div>
          )}
        </CardContent>
      </Card>

      {/* 有结构化优化报告：完整可视化诊断看板 */}
      {tailorReport ? (
        <>
          {/* 1. 投递定位与个人优势建议 */}
          {(tailorReport.targetPositioning || tailorReport.tailoredSummary) && (
            <Card className="border-teal-500/30 bg-gradient-to-br from-teal-500/[0.04] to-transparent">
              <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
                <CardTitle className="text-sm flex items-center gap-1.5">
                  <Compass className="h-4 w-4 text-teal-600" />
                  <span>1. 投递定位与「个人优势」改写参考</span>
                </CardTitle>
                {tailorReport.tailoredSummary && (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() =>
                      void handleCopy(
                        'summary',
                        [tailorReport.targetPositioning, tailorReport.tailoredSummary]
                          .filter(Boolean)
                          .join('\n')
                      )
                    }
                    className="h-7 rounded-lg px-2.5 text-xs"
                  >
                    {copiedKey === 'summary' ? (
                      <Check className="mr-1 h-3 w-3 text-emerald-600" />
                    ) : (
                      <Copy className="mr-1 h-3 w-3" />
                    )}
                    {copiedKey === 'summary' ? '已复制' : '复制段落'}
                  </Button>
                )}
              </CardHeader>
              <CardContent className="space-y-2.5 text-xs">
                {tailorReport.targetPositioning && (
                  <div className="rounded-xl border border-teal-500/25 bg-white/90 dark:bg-white/[0.04] px-3.5 py-2 font-semibold text-teal-900 dark:text-teal-200">
                    建议主标题 / 定位：{tailorReport.targetPositioning}
                  </div>
                )}
                {tailorReport.tailoredSummary && (
                  <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/90 dark:bg-white/[0.03] px-3.5 py-2.5 leading-6 text-foreground/90 privacy-mask-strong">
                    {highlightPlaceholders(tailorReport.tailoredSummary)}
                  </div>
                )}
              </CardContent>
            </Card>
          )}

          {/* 2. JD 关键词对齐可视化矩阵 */}
          {keywords.length > 0 && (
            <Card>
              <CardHeader className="pb-2.5">
                <CardTitle className="text-sm flex flex-wrap items-center justify-between gap-2">
                  <span className="flex items-center gap-1.5">
                    <Sparkles className="h-4 w-4 text-teal-600" />
                    <span>2. JD 核心关键词对齐诊断（共 {keywords.length} 项）</span>
                  </span>
                  <div className="flex flex-wrap items-center gap-1.5 text-[11px] font-medium">
                    <span className="rounded-full bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 px-2.5 py-0.5">
                      已命中 {matchedKeywords.length}
                    </span>
                    <span className="rounded-full bg-teal-500/15 text-teal-700 dark:text-teal-300 px-2.5 py-0.5">
                      建议强化 {emphasizeKeywords.length}
                    </span>
                    <span className="rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2.5 py-0.5">
                      真实缺口 {gapKeywords.length}
                    </span>
                  </div>
                </CardTitle>
              </CardHeader>
              <CardContent className="grid gap-3 md:grid-cols-3 text-xs">
                {/* 已命中 */}
                <div className="rounded-xl border border-emerald-500/25 bg-emerald-500/[0.04] p-3 space-y-2">
                  <div className="font-semibold text-emerald-800 dark:text-emerald-300 flex items-center gap-1">
                    <CheckCircle2 className="h-3.5 w-3.5" />
                    已命中优势（保留突出）
                  </div>
                  {matchedKeywords.length === 0 ? (
                    <div className="text-[11px] text-muted-foreground">暂无直接命中项</div>
                  ) : (
                    <div className="space-y-1.5">
                      {matchedKeywords.map((k, i) => (
                        <div key={i} className="rounded-lg bg-white/90 dark:bg-black/20 px-2.5 py-1.5">
                          <div className="font-semibold text-emerald-900 dark:text-emerald-200">
                            {k.keyword}
                          </div>
                          {k.actionHint && (
                            <div className="text-[11px] text-muted-foreground mt-0.5 leading-4 privacy-mask">
                              {k.actionHint}
                            </div>
                          )}
                        </div>
                      ))}
                    </div>
                  )}
                </div>

                {/* 建议强化 */}
                <div className="rounded-xl border border-teal-500/25 bg-teal-500/[0.04] p-3 space-y-2">
                  <div className="font-semibold text-teal-800 dark:text-teal-300 flex items-center gap-1">
                    <Target className="h-3.5 w-3.5" />
                    建议前置强化
                  </div>
                  {emphasizeKeywords.length === 0 ? (
                    <div className="text-[11px] text-muted-foreground">无额外待强化项</div>
                  ) : (
                    <div className="space-y-1.5">
                      {emphasizeKeywords.map((k, i) => (
                        <div key={i} className="rounded-lg bg-white/90 dark:bg-black/20 px-2.5 py-1.5">
                          <div className="font-semibold text-teal-900 dark:text-teal-200">
                            {k.keyword}
                          </div>
                          {k.actionHint && (
                            <div className="text-[11px] text-muted-foreground mt-0.5 leading-4 privacy-mask">
                              {k.actionHint}
                            </div>
                          )}
                        </div>
                      ))}
                    </div>
                  )}
                </div>

                {/* 真实缺口 */}
                <div className="rounded-xl border border-amber-500/30 bg-amber-500/[0.05] p-3 space-y-2">
                  <div className="font-semibold text-amber-900 dark:text-amber-300 flex items-center gap-1">
                    <AlertTriangle className="h-3.5 w-3.5" />
                    真实缺口（严禁编造）
                  </div>
                  {gapKeywords.length === 0 ? (
                    <div className="text-[11px] text-muted-foreground">无明显硬性缺口</div>
                  ) : (
                    <div className="space-y-1.5">
                      {gapKeywords.map((k, i) => (
                        <div key={i} className="rounded-lg bg-white/90 dark:bg-black/20 px-2.5 py-1.5">
                          <div className="font-semibold text-amber-900 dark:text-amber-200">
                            {k.keyword}
                          </div>
                          {k.actionHint && (
                            <div className="text-[11px] text-muted-foreground mt-0.5 leading-4 privacy-mask">
                              {k.actionHint}
                            </div>
                          )}
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              </CardContent>
            </Card>
          )}

          {/* 3. 逐条「原表述 → 建议改写」可视化左右对比卡（带修改勾选进度） */}
          {rewrites.length > 0 && (
            <Card>
              <CardHeader className="pb-2.5 space-y-2">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <CardTitle className="text-sm flex items-center gap-1.5">
                    <span>3. 逐条改写对照清单（改完一条打勾一条）</span>
                    <InfoTip
                      maxWidth={340}
                      content="在你常用的 Word / WPS / 超级简历中对照以下建议逐条修改，改完勾选复选框追踪进度；缺数字处用橙色占位符提醒，避免编造。"
                    />
                  </CardTitle>
                  <span className="text-xs font-semibold text-teal-700 dark:text-teal-300 tabular-nums">
                    已对照修改 {doneCount} / {rewrites.length} 条
                  </span>
                </div>
                <div className="h-1.5 w-full overflow-hidden rounded-full bg-slate-100 dark:bg-white/10">
                  <div
                    className="h-full rounded-full bg-gradient-to-r from-teal-500 to-emerald-500 transition-all duration-300"
                    style={{ width: `${rewrites.length ? Math.round((doneCount / rewrites.length) * 100) : 0}%` }}
                  />
                </div>
              </CardHeader>
              <CardContent className="space-y-3 text-xs">
                {rewrites.map((rw, idx) => {
                  const isDone = doneIndexes.includes(idx)
                  return (
                    <div
                      key={idx}
                      className={`rounded-xl border p-3.5 space-y-2.5 transition-all privacy-mask-strong ${
                        isDone
                          ? 'border-emerald-500/35 bg-emerald-500/[0.03] opacity-75'
                          : 'border-slate-200/85 dark:border-white/12 bg-white dark:bg-white/[0.02]'
                      }`}
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <label className="inline-flex items-center gap-2 cursor-pointer">
                          <input
                            type="checkbox"
                            checked={isDone}
                            onChange={() => toggleRewriteDone(idx)}
                            className="h-4 w-4 rounded accent-teal-600"
                          />
                          <span className="rounded bg-teal-600/15 text-teal-800 dark:text-teal-300 px-2 py-0.5 text-[10.5px] font-semibold">
                            {rw.section || '项目经历'}
                          </span>
                          {rw.projectName && (
                            <span className="font-bold text-foreground">
                              {rw.projectName}
                            </span>
                          )}
                          {isDone && (
                            <span className="text-[10.5px] font-medium text-emerald-600">已对照修改</span>
                          )}
                        </label>
                        <button
                          type="button"
                          onClick={() => void handleCopy(`rw_${idx}`, rw.suggestedRewrite)}
                          className="inline-flex items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 px-2 py-0.5 text-[11px] font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-500/10"
                        >
                          {copiedKey === `rw_${idx}` ? (
                            <Check className="h-3 w-3 text-emerald-600" />
                          ) : (
                            <Copy className="h-3 w-3" />
                          )}
                          {copiedKey === `rw_${idx}` ? '已复制' : '复制建议改写'}
                        </button>
                      </div>

                      <div className="grid gap-2.5 md:grid-cols-[minmax(0,1fr)_auto_minmax(0,1.25fr)] items-stretch">
                        <div className="rounded-lg border border-slate-200/80 dark:border-white/10 bg-slate-50/90 dark:bg-white/[0.03] p-2.5 space-y-1">
                          <div className="text-[10.5px] font-semibold text-muted-foreground">
                            原简历表述 / 待优化点
                          </div>
                          <div className="leading-5 text-foreground/80">
                            {rw.originalFocus || '原简历此处偏泛，建议按右侧方向聚焦重写'}
                          </div>
                        </div>
                        <div className="hidden md:flex items-center justify-center text-teal-500">
                          <ArrowRight className="h-4 w-4" />
                        </div>
                        <div className="rounded-lg border border-teal-500/30 bg-teal-500/[0.05] p-2.5 space-y-1">
                          <div className="text-[10.5px] font-semibold text-teal-700 dark:text-teal-300">
                            建议改写参考
                          </div>
                          <div className="leading-5 text-foreground font-medium">
                            {highlightPlaceholders(rw.suggestedRewrite)}
                          </div>
                        </div>
                      </div>

                      {rw.rationale && (
                        <div className="text-[11px] text-muted-foreground">
                          <span className="font-semibold text-foreground/80">对齐 JD 意图：</span>
                          {rw.rationale}
                        </div>
                      )}
                    </div>
                  )
                })}
              </CardContent>
            </Card>
          )}

          {/* 4. 结构排序与精简建议 */}
          {(priorityOrder.length > 0 || trims.length > 0) && (
            <div className="grid gap-4 md:grid-cols-2">
              <Card>
                <CardHeader className="pb-2">
                  <CardTitle className="text-sm flex items-center gap-1.5">
                    <ListOrdered className="h-4 w-4 text-teal-600" />
                    <span>4. 建议前置展示顺序</span>
                  </CardTitle>
                </CardHeader>
                <CardContent className="space-y-2 text-xs">
                  {priorityOrder.length === 0 ? (
                    <div className="text-muted-foreground">保持原版展示顺序即可</div>
                  ) : (
                    priorityOrder.map((step, i) => (
                      <div
                        key={i}
                        className="flex items-start gap-2 rounded-lg bg-slate-50/80 dark:bg-white/[0.03] px-3 py-2 leading-5"
                      >
                        <span className="flex h-5 w-5 shrink-0 items-center justify-center rounded-full bg-teal-600 text-[10.5px] font-bold text-white">
                          {i + 1}
                        </span>
                        <span className="text-foreground/90">{step}</span>
                      </div>
                    ))
                  )}
                </CardContent>
              </Card>

              <Card>
                <CardHeader className="pb-2">
                  <CardTitle className="text-sm flex items-center gap-1.5">
                    <Scissors className="h-4 w-4 text-amber-600" />
                    <span>5. 建议弱化 / 精简内容</span>
                  </CardTitle>
                </CardHeader>
                <CardContent className="space-y-2 text-xs">
                  {trims.length === 0 ? (
                    <div className="text-muted-foreground">当前经历与目标岗位相关性较好，无需大幅删减</div>
                  ) : (
                    trims.map((item, i) => (
                      <div
                        key={i}
                        className="rounded-lg border border-amber-500/20 bg-amber-500/[0.04] px-3 py-2 leading-5 text-foreground/85"
                      >
                        • {item}
                      </div>
                    ))
                  )}
                </CardContent>
              </Card>
            </div>
          )}
        </>
      ) : (
        /* 兼容历史无结构化 JSON 的定制版记录 */
        <Card>
          <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
            <CardTitle className="text-sm">已保存的优化清单文本</CardTitle>
            {resume.targetJobId && parentMaster && (
              <Button
                type="button"
                size="sm"
                disabled={regenerating}
                onClick={() => void onRegenerate()}
                className="h-7.5 rounded-lg bg-teal-600 text-white text-xs"
              >
                {regenerating ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Sparkles className="mr-1 h-3 w-3" />}
                升级为可视化诊断看板
              </Button>
            )}
          </CardHeader>
          <CardContent>
            <pre className="max-h-[420px] overflow-auto whitespace-pre-wrap rounded-xl border border-slate-200 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-4 text-xs leading-6 text-foreground privacy-mask-strong">
              {fallbackMarkdown || '暂无优化建议内容'}
            </pre>
          </CardContent>
        </Card>
      )}

      {/* 6. 一键合成岗位定制版完整简历预览与导出（零编造合并，支持微调、存 PDF、导出 .md 与生成 Boss 图片简历） */}
      {tailorReport && tailoredDraft.trim() && (
        <Card className="border-emerald-500/30 bg-gradient-to-br from-emerald-500/[0.03] to-transparent">
          <CardHeader className="pb-2.5 flex flex-row flex-wrap items-center justify-between gap-2">
            <CardTitle className="text-sm flex items-center gap-1.5">
              <FileText className="h-4 w-4 text-emerald-600" />
              <span>6. 岗位定制版完整简历预览与导出（零编造合并）</span>
              <InfoTip
                maxWidth={340}
                content="基于你的原版简历与上方改写建议在本地零编造合成，支持直接微调、导出干净 A4 PDF / .md 文件，或一键渲染为该岗位专属 Boss 图片简历。"
              />
            </CardTitle>
            <div className="flex flex-wrap items-center gap-1.5">
              <div className="inline-flex rounded-lg border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/5 p-0.5 text-[11px]">
                <button
                  type="button"
                  onClick={() => setTailoredViewMode('preview')}
                  className={`inline-flex items-center gap-1 rounded-md px-2 py-0.5 font-medium transition-colors ${
                    tailoredViewMode === 'preview'
                      ? 'bg-white dark:bg-[#171d29] text-foreground shadow-xs'
                      : 'text-muted-foreground hover:text-foreground'
                  }`}
                >
                  <Eye className="h-3 w-3" />
                  预览
                </button>
                <button
                  type="button"
                  onClick={() => setTailoredViewMode('edit')}
                  className={`inline-flex items-center gap-1 rounded-md px-2 py-0.5 font-medium transition-colors ${
                    tailoredViewMode === 'edit'
                      ? 'bg-white dark:bg-[#171d29] text-foreground shadow-xs'
                      : 'text-muted-foreground hover:text-foreground'
                  }`}
                >
                  <FileEdit className="h-3 w-3" />
                  微调正文
                </button>
              </div>
              <Button
                type="button"
                size="sm"
                onClick={handlePrintPdf}
                className="h-7 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-2.5 text-xs"
              >
                <Printer className="mr-1 h-3 w-3" />
                打印 / 存 PDF
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={handleDownloadMarkdown}
                className="h-7 rounded-lg px-2.5 text-xs"
              >
                <Download className="mr-1 h-3 w-3" />
                导出 .md
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => void handleCopy('tailored_resume_md', tailoredDraft)}
                className="h-7 rounded-lg px-2.5 text-xs"
              >
                {copiedKey === 'tailored_resume_md' ? (
                  <Check className="mr-1 h-3 w-3 text-emerald-600" />
                ) : (
                  <Copy className="mr-1 h-3 w-3" />
                )}
                {copiedKey === 'tailored_resume_md' ? '已复制' : '复制全文'}
              </Button>
              {onRenderTailoredImage && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={imageBusy || saving}
                  onClick={() => void onRenderTailoredImage(tailoredDraft.trim())}
                  className="h-7 rounded-lg px-2.5 text-xs border-teal-500/40 text-teal-700 dark:text-teal-300 hover:bg-teal-500/10"
                >
                  {imageBusy ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <ImageIcon className="mr-1 h-3 w-3" />}
                  生成 Boss 图片简历
                </Button>
              )}
              {onSaveTailoredMarkdown && tailoredDirty && (
                <Button
                  type="button"
                  size="sm"
                  disabled={saving}
                  onClick={() => void onSaveTailoredMarkdown(tailoredDraft.trim())}
                  className="h-7 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white px-2.5 text-xs"
                >
                  {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                  保存微调
                </Button>
              )}
            </div>
          </CardHeader>
          <CardContent className="space-y-2.5">
            <p className="text-[11.5px] text-muted-foreground leading-5">
              已基于原版简历与本岗改写建议零编造合并；投递前请核对真实信息、补回联系方式，并替换橙色标注的
              <span className="mx-1 rounded bg-amber-100 dark:bg-amber-950/70 px-1 py-0.2 text-amber-900 dark:text-amber-300 font-medium">
                [待补充真实数据]
              </span>
              占位项。
            </p>
            {tailoredViewMode === 'preview' ? (
              <div className="max-h-[460px] overflow-y-auto rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-[#111622] p-4 sm:p-5 privacy-mask-strong">
                <ResumeMarkdownPreview markdown={tailoredDraft} />
              </div>
            ) : (
              <div className="space-y-2">
                <Textarea
                  value={tailoredDraft}
                  onChange={(e) => setTailoredDraft(e.target.value)}
                  rows={16}
                  className="font-mono text-xs leading-6 privacy-mask-strong"
                />
                <div className="flex items-center justify-between text-[11px] text-muted-foreground">
                  <span>修改后点「保存微调」持久化到本机；点「打印 / 存 PDF」或「导出 .md」会立即使用当前编辑内容</span>
                  {onSaveTailoredMarkdown && (
                    <Button
                      type="button"
                      size="sm"
                      disabled={saving || !tailoredDirty}
                      onClick={() => void onSaveTailoredMarkdown(tailoredDraft.trim())}
                      className="h-7 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-2.5 text-xs"
                    >
                      {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                      保存微调
                    </Button>
                  )}
                </div>
              </div>
            )}
          </CardContent>
        </Card>
      )}

      {/* 5. 本岗专属沟通 / 打招呼开场白（Boss 自动对接打招呼弹窗，其他平台支持一键复制） */}
      {(() => {
        const isBossTarget = !resume.targetPlatform || resume.targetPlatform === 'boss'
        return (
          <Card>
            <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
              <CardTitle className="text-sm flex items-center gap-1.5">
                <MessageSquareText className="h-4 w-4 text-teal-600" />
                <span>{isBossTarget ? '本岗专属「打招呼开场白」' : '本岗专属「沟通与开场白」'}</span>
                <InfoTip
                  maxWidth={320}
                  content={
                    isBossTarget
                      ? '回到 Boss 对应岗位点击「打招呼」时，确认弹窗会自动优先匹配并带出这段专属开场白。'
                      : '可一键复制用于联系招聘方、邮件求职信或面试开场；仅存本机并支持 Alt+P 隐私保护。'
                  }
                />
              </CardTitle>
              <div className="flex items-center gap-1.5">
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={!greetingDraft.trim()}
                  onClick={() => void handleCopy('greeting', greetingDraft)}
                  className="h-7 rounded-lg px-2.5 text-xs"
                >
                  {copiedKey === 'greeting' ? (
                    <Check className="mr-1 h-3 w-3 text-emerald-600" />
                  ) : (
                    <Copy className="mr-1 h-3 w-3" />
                  )}
                  {copiedKey === 'greeting' ? '已复制' : '复制'}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  disabled={saving || !greetingDirty}
                  onClick={() => void onSaveGreeting(greetingDraft.trim())}
                  className="h-7 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-2.5 text-xs"
                >
                  {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                  保存开场白
                </Button>
              </div>
            </CardHeader>
            <CardContent className="space-y-1.5">
              <Textarea
                value={greetingDraft}
                onChange={(e) => setGreetingDraft(e.target.value)}
                rows={3}
                maxLength={500}
                placeholder={isBossTarget ? '针对该岗位的定制打招呼话术...' : '针对该岗位的沟通或自我介绍话术...'}
                className="text-xs leading-6 privacy-mask-strong"
              />
              <div className="flex justify-between text-[11px] text-muted-foreground">
                <span>
                  {isBossTarget
                    ? '保存时自动本地脱敏，Boss 对该岗位打招呼时自动优先推荐'
                    : '保存时自动本地脱敏，可随时一键复制用于原页沟通'}
                </span>
                <span className="tabular-nums">{greetingDraft.length} / 500 字</span>
              </div>
            </CardContent>
          </Card>
        )
      })()}

      {/* 6. 可选：挂载用户自行改好后的专属定稿图片简历 */}
      <details className="rounded-2xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-[#171d29] px-4 py-3 text-xs">
        <summary className="cursor-pointer list-none flex flex-wrap items-center justify-between gap-2 font-medium text-foreground">
          <span className="inline-flex items-center gap-1.5">
            <ImageIcon className="h-4 w-4 text-teal-600" />
            <span>
              挂载该岗位专属定稿图片简历（可选 ·{' '}
              {resume.hasImageResume ? '已上传专属定稿图' : '默认沿用来源原版图片'}）
            </span>
          </span>
          <span className="text-[11px] text-muted-foreground">点击展开管理</span>
        </summary>
        <div className="mt-3 pt-3 border-t border-border/60 space-y-3">
          <p className="text-[11.5px] text-muted-foreground leading-5">
            既可以直接点击下方按定制正文一键渲染图片，也可以上传你在 Word / WPS / 超级简历里排版导出的专属图片简历；如果不设置，Boss 打招呼时将自动沿用来源原版的配套图片简历。
          </p>
          <div className="flex flex-wrap items-center gap-2">
            {onRenderTailoredImage && tailoredDraft.trim() && (
              <Button
                type="button"
                size="sm"
                disabled={imageBusy || saving}
                onClick={() => void onRenderTailoredImage(tailoredDraft.trim())}
                className="h-7.5 rounded-lg bg-teal-600 hover:bg-teal-700 text-white text-xs"
              >
                {imageBusy ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Sparkles className="mr-1 h-3 w-3" />}
                按定制正文一键生成图片
              </Button>
            )}
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={imageBusy}
              onClick={onTriggerImageUpload}
              className="h-7.5 rounded-lg text-xs"
            >
              {imageBusy ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Upload className="mr-1 h-3 w-3" />}
              {resume.hasImageResume ? '替换专属图片简历' : '上传改好后的专属图片简历'}
            </Button>
            {resume.hasImageResume && (
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={imageBusy}
                onClick={() => setConfirmDeleteImageOpen(true)}
                className="h-7.5 rounded-lg text-xs text-rose-600 hover:text-rose-700"
              >
                <Trash2 className="mr-1 h-3 w-3" />
                移除（恢复沿用原版图片）
              </Button>
            )}
          </div>
          {resume.imagePredatesSuggestion && (
            <p className="text-xs text-amber-800 dark:text-amber-300">建议已更新，若已修改简历请重新上传定稿图。</p>
          )}
          {customImgUrl && (
            <button
              type="button"
              onClick={onOpenZoomImage}
              className="w-full flex justify-center rounded-xl border border-border/60 bg-slate-50/70 dark:bg-[#0d111a] p-2 cursor-zoom-in"
            >
              {/* eslint-disable-next-line @next/next/no-img-element */}
              <img
                src={customImgUrl}
                alt="专属定稿图片简历"
                className="max-h-80 w-auto object-contain privacy-mask-strong"
              />
            </button>
          )}
        </div>
      </details>

      <ConfirmDialog
        open={confirmDeleteImageOpen}
        onClose={() => setConfirmDeleteImageOpen(false)}
        onConfirm={async () => {
          await onDeleteImage()
          setConfirmDeleteImageOpen(false)
        }}
        tone="danger"
        title="移除专属定稿图片？"
        subtitle={resume.title || resume.targetJobTitle || undefined}
        privacyMaskSubtitle
        description="将恢复沿用原版图片简历，不影响已生成的改写建议。"
        confirmLabel="确认移除"
        loading={imageBusy}
        loadingLabel="移除中..."
      />
    </div>
  )
}
