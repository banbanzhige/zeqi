'use client'

import { useEffect, useState } from 'react'
import { Button } from '@/components/ui/button'
import { Card } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { API_BASE } from '@/lib/api'
import { exportTextFile } from '@/lib/file-export'
import { isImeSafeEnter } from '@/lib/utils'
import {
  BookOpen,
  Check,
  ChevronDown,
  ChevronUp,
  Download,
  Loader2,
  Plus,
  Save,
  Sparkles,
  Tag,
  X,
} from 'lucide-react'

export type RejectionReview = {
  stoppedRound?: string | null
  stoppedRoundLabel?: string | null
  reasonTags: string[]
  stumbledQuestions?: string | null
  reflectionSummary?: string | null
  updatedAt?: string | null
}

export type RejectionQuestionDigest = {
  platform: string
  jobId?: number | null
  jobKey: string
  companyName: string
  jobName: string
  stoppedRoundLabel?: string | null
  questions?: string | null
  reflection?: string | null
  updatedAt?: string | null
}

export type RejectionReviewSummary = {
  totalRejected: number
  reviewedCount: number
  stoppedRoundCounts: Record<string, number>
  reasonTagCounts: Record<string, number>
  recentDigests: RejectionQuestionDigest[]
}

export type AiRejectionInsight = {
  sampleCount: number
  executiveSummary?: string | null
  commonPatterns: string[]
  priorityActions: string[]
  questionDrills: string[]
  modelUsed?: string | null
  generatedAt?: string | null
}

const STOPPED_ROUND_OPTIONS = [
  { key: 'SCREENING', label: '简历初筛' },
  { key: 'WRITTEN_TEST', label: '笔试 / 测评' },
  { key: 'ROUND_1', label: '一面' },
  { key: 'ROUND_2', label: '二面 / 复试' },
  { key: 'FINAL', label: '终面 / 总监面' },
  { key: 'HR_SALARY', label: 'HR 面 / 谈薪' },
  { key: 'GHOSTED', label: '面后无回音' },
  { key: 'OTHER', label: '其他' },
] as const

const PRESET_REASON_TAGS = [
  '专业能力深度不够',
  '项目 / 业务成果没讲透',
  '笔试 / 专业题卡壳',
  '行业或岗位需求理解偏差',
  '薪资预期不匹配',
  '岗位 HC 缩招 / 暂停',
  '临场紧张 / 表达不聚焦',
  '学历或年限未达硬门槛',
] as const

function stoppedRoundLabelOf(key?: string | null): string {
  const hit = STOPPED_ROUND_OPTIONS.find((opt) => opt.key === (key || '').toUpperCase())
  return hit ? hit.label : key || '未标注'
}

function buildSingleReviewMarkdown(
  companyName: string,
  jobName: string,
  stoppedRound: string,
  reasonTags: string[],
  stumbledQuestions: string,
  reflectionSummary: string
): string {
  const lines: string[] = [
    `# 面试复盘：${companyName || '未命名公司'} · ${jobName || '未命名岗位'}`,
    '',
  ]
  if (stoppedRound) {
    lines.push(`- **止步阶段**：${stoppedRoundLabelOf(stoppedRound)}`)
  }
  if (reasonTags.length > 0) {
    lines.push(`- **失利归因**：${reasonTags.join('、')}`)
  }
  if (stumbledQuestions.trim()) {
    lines.push('', '## 被问倒 / 卡壳的问题', '', stumbledQuestions.trim())
  }
  if (reflectionSummary.trim()) {
    lines.push('', '## 复盘总结与下次改进动作', '', reflectionSummary.trim())
  }
  return lines.join('\n').trim() + '\n'
}

export function buildAllRejectionsNotebookMarkdown(
  summary: RejectionReviewSummary,
  aiInsight?: AiRejectionInsight | null
): string {
  const lines: string[] = [
    '# 择栖 · 面试未通过经验复盘与错题本',
    '',
    `- 未通过岗位数：${summary.totalRejected}（已记录复盘：${summary.reviewedCount}）`,
  ]
  const rounds = Object.entries(summary.stoppedRoundCounts || {})
  if (rounds.length > 0) {
    lines.push(`- 止步轮次分布：${rounds.map(([k, v]) => `${k} ${v}次`).join(' · ')}`)
  }
  const reasons = Object.entries(summary.reasonTagCounts || {})
  if (reasons.length > 0) {
    lines.push(`- 高频失利归因：${reasons.map(([k, v]) => `${k}(${v})`).join('、')}`)
  }
  if (aiInsight && (aiInsight.executiveSummary || aiInsight.commonPatterns.length > 0)) {
    lines.push('', '## AI 提炼共性短板与改进建议', '')
    if (aiInsight.executiveSummary) {
      lines.push(`> ${aiInsight.executiveSummary}`, '')
    }
    if (aiInsight.commonPatterns.length > 0) {
      lines.push('### 共性失利规律')
      aiInsight.commonPatterns.forEach((p, i) => lines.push(`${i + 1}. ${p}`))
      lines.push('')
    }
    if (aiInsight.priorityActions.length > 0) {
      lines.push('### 优先改进动作')
      aiInsight.priorityActions.forEach((a, i) => lines.push(`${i + 1}. ${a}`))
      lines.push('')
    }
    if (aiInsight.questionDrills.length > 0) {
      lines.push('### 高频卡壳题演练建议')
      aiInsight.questionDrills.forEach((q, i) => lines.push(`${i + 1}. ${q}`))
      lines.push('')
    }
  }
  if (summary.recentDigests && summary.recentDigests.length > 0) {
    lines.push('', '## 逐岗复盘与问倒题记录', '')
    summary.recentDigests.forEach((d, idx) => {
      lines.push(
        `### ${idx + 1}. ${d.companyName || '公司'} · ${d.jobName || '岗位'}${d.stoppedRoundLabel ? `（止步：${d.stoppedRoundLabel}）` : ''}`
      )
      if (d.questions) {
        lines.push(`- **被问倒 / 卡壳点**：${d.questions}`)
      }
      if (d.reflection) {
        lines.push(`- **复盘与改进**：${d.reflection}`)
      }
      lines.push('')
    })
  }
  return lines.join('\n').trim() + '\n'
}

export function RejectionReviewCard({
  platform,
  jobId,
  trackerId,
  companyName,
  jobName,
  review,
  onSaved,
  onNotice,
}: {
  platform: string
  jobId: number | null
  trackerId?: number | null
  companyName: string
  jobName: string
  review?: RejectionReview | null
  onSaved: () => Promise<void> | void
  onNotice?: (n: { ok: boolean; text: string }) => void
}) {
  const [stoppedRound, setStoppedRound] = useState<string>(review?.stoppedRound || '')
  const [reasonTags, setReasonTags] = useState<string[]>(review?.reasonTags || [])
  const [customTag, setCustomTag] = useState('')
  const [stumbledQuestions, setStumbledQuestions] = useState<string>(review?.stumbledQuestions || '')
  const [reflectionSummary, setReflectionSummary] = useState<string>(review?.reflectionSummary || '')
  const [saving, setSaving] = useState(false)
  const [exported, setExported] = useState(false)

  useEffect(() => {
    setStoppedRound(review?.stoppedRound || '')
    setReasonTags(review?.reasonTags || [])
    setStumbledQuestions(review?.stumbledQuestions || '')
    setReflectionSummary(review?.reflectionSummary || '')
    setCustomTag('')
  }, [
    platform,
    jobId,
    trackerId,
    review?.stoppedRound,
    review?.stumbledQuestions,
    review?.reflectionSummary,
    review?.updatedAt,
    // eslint-disable-next-line react-hooks/exhaustive-deps
    JSON.stringify(review?.reasonTags || []),
  ])

  const toggleTag = (tag: string) => {
    setReasonTags((prev) => {
      if (prev.includes(tag)) return prev.filter((t) => t !== tag)
      if (prev.length >= 8) return prev
      return [...prev, tag]
    })
  }

  const addCustomTag = () => {
    const clean = customTag.trim().slice(0, 32)
    if (!clean) return
    if (!reasonTags.some((t) => t.toLowerCase() === clean.toLowerCase()) && reasonTags.length < 8) {
      setReasonTags((prev) => [...prev, clean])
    }
    setCustomTag('')
  }

  const isDirty =
    stoppedRound !== (review?.stoppedRound || '') ||
    stumbledQuestions.trim() !== (review?.stumbledQuestions || '').trim() ||
    reflectionSummary.trim() !== (review?.reflectionSummary || '').trim() ||
    JSON.stringify(reasonTags) !== JSON.stringify(review?.reasonTags || [])

  const hasDraftContent = Boolean(
    stoppedRound || reasonTags.length > 0 || stumbledQuestions.trim() || reflectionSummary.trim()
  )

  const handleSave = async () => {
    if (saving) return
    const endpoint =
      trackerId != null && trackerId > 0
        ? `${API_BASE}/api/scoring/offers/trackers/${trackerId}/rejection-review`
        : jobId != null && jobId > 0
        ? `${API_BASE}/api/scoring/${platform}/jobs/${jobId}/rejection-review`
        : null
    if (!endpoint) {
      onNotice?.({ ok: false, text: '该记录缺少有效的跟进标识，无法保存复盘' })
      return
    }
    setSaving(true)
    try {
      const res = await fetch(endpoint, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          stoppedRound: stoppedRound || null,
          reasonTags,
          stumbledQuestions: stumbledQuestions.trim() || null,
          reflectionSummary: reflectionSummary.trim() || null,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        onNotice?.({ ok: false, text: data.message || '保存复盘经验失败' })
        return
      }
      onNotice?.({ ok: true, text: data.message || '已保存该岗位的未通过复盘经验' })
      await onSaved()
    } catch {
      onNotice?.({ ok: false, text: '保存复盘失败，请检查后端连接' })
    } finally {
      setSaving(false)
    }
  }

  const handleExportSingle = async () => {
    if (!hasDraftContent) return
    const md = buildSingleReviewMarkdown(
      companyName,
      jobName,
      stoppedRound,
      reasonTags,
      stumbledQuestions,
      reflectionSummary
    )
    const fileName = `面试复盘_${companyName || '公司'}_${jobName || '岗位'}.md`
    const res = await exportTextFile(fileName, md, {
      mimeType: 'text/markdown;charset=utf-8',
      fallbackExt: 'md',
    })
    if (!res.ok) {
      onNotice?.({ ok: false, text: res.error })
      return
    }
    if (res.cancelled) return
    setExported(true)
    window.setTimeout(() => setExported(false), 2000)
    onNotice?.({
      ok: true,
      text:
        res.method === 'desktop-dialog' && res.path
          ? `已保存面试复盘：${res.path}`
          : `已导出「${res.fileName}」，请前往系统「下载」目录查看。`,
    })
  }

  return (
    <div className="space-y-4 text-xs">
      <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/25 bg-amber-500/[0.045] px-3.5 py-2.5">
        <div className="space-y-0.5">
          <div className="font-semibold text-foreground flex items-center gap-1.5">
            <BookOpen className="h-3.5 w-3.5 text-amber-700 dark:text-amber-300" />
            <span>未通过经验复盘卡（0-Key 独立可用 · 仅存本机）</span>
          </div>
          <p className="text-[11px] text-muted-foreground">
            记下止步轮次、卡壳问题和下次改进动作，系统会自动汇总到「未通过」顶部复盘看板，方便下一场面试前速览。
          </p>
        </div>
        {review?.updatedAt && (
          <span className="text-[10.5px] text-muted-foreground tabular-nums shrink-0">
            上次复盘：{review.updatedAt}
          </span>
        )}
      </div>

      {/* 1. 止步阶段 */}
      <div className="space-y-1.5">
        <label className="text-[11.5px] font-semibold text-foreground block">1. 止步阶段</label>
        <div className="flex flex-wrap gap-1.5">
          {STOPPED_ROUND_OPTIONS.map((opt) => {
            const active = stoppedRound === opt.key
            return (
              <button
                key={opt.key}
                type="button"
                onClick={() => setStoppedRound(active ? '' : opt.key)}
                className={`rounded-full border px-2.5 py-1 text-[11px] font-medium transition-colors cursor-pointer ${
                  active
                    ? 'border-primary bg-primary/12 text-primary font-semibold'
                    : 'border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#171d29] text-muted-foreground hover:text-foreground'
                }`}
              >
                {opt.label}
              </button>
            )
          })}
        </div>
      </div>

      {/* 2. 失利归因快选标签 */}
      <div className="space-y-2">
        <div className="flex items-center justify-between gap-2">
          <label className="text-[11.5px] font-semibold text-foreground flex items-center gap-1">
            <Tag className="h-3 w-3 text-primary" />
            <span>2. 核心失利归因（多选，最多 8 项）</span>
          </label>
          <span className="text-[10.5px] text-muted-foreground tabular-nums">{reasonTags.length} / 8</span>
        </div>
        <div className="flex flex-wrap gap-1.5">
          {PRESET_REASON_TAGS.map((tag) => {
            const active = reasonTags.includes(tag)
            return (
              <button
                key={tag}
                type="button"
                onClick={() => toggleTag(tag)}
                className={`rounded-lg border px-2.5 py-1 text-[11px] transition-colors cursor-pointer ${
                  active
                    ? 'border-amber-500/60 bg-amber-500/15 text-amber-900 dark:text-amber-200 font-semibold'
                    : 'border-slate-200/85 dark:border-white/12 bg-slate-50/70 dark:bg-white/[0.03] text-foreground/80 hover:border-primary/40'
                }`}
              >
                {active ? `✓ ${tag}` : tag}
              </button>
            )
          })}
          {reasonTags
            .filter((t) => !(PRESET_REASON_TAGS as readonly string[]).includes(t))
            .map((custom) => (
              <span
                key={custom}
                className="inline-flex items-center gap-1 rounded-lg border border-primary/45 bg-primary/10 px-2.5 py-1 text-[11px] font-medium text-primary privacy-mask"
              >
                <span>{custom}</span>
                <button
                  type="button"
                  onClick={() => toggleTag(custom)}
                  aria-label={`移除原因 ${custom}`}
                  className="hover:text-rose-600 cursor-pointer"
                >
                  <X className="h-3 w-3" />
                </button>
              </span>
            ))}
        </div>
        {reasonTags.length < 8 && (
          <div className="flex items-center gap-1.5 max-w-sm">
            <Input
              value={customTag}
              onChange={(e) => setCustomTag(e.target.value)}
              onKeyDown={(e) => {
                if (isImeSafeEnter(e)) {
                  e.preventDefault()
                  addCustomTag()
                }
              }}
              maxLength={32}
              placeholder="补充自定义归因，回车添加..."
              className="h-8 text-xs bg-white dark:bg-[#171d29] privacy-mask"
            />
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={!customTag.trim()}
              onClick={addCustomTag}
              className="h-8 px-2.5 text-xs shrink-0"
            >
              <Plus className="h-3.5 w-3.5" />
            </Button>
          </div>
        )}
      </div>

      {/* 3. 被问倒的高频题 / 卡壳点 */}
      <div className="space-y-1.5">
        <div className="flex items-center justify-between text-[11px]">
          <label className="font-semibold text-foreground">3. 被问倒的高频题 / 面试追问卡点</label>
          <span className="text-muted-foreground tabular-nums">{stumbledQuestions.trim().length} / 1500</span>
        </div>
        <textarea
          value={stumbledQuestions}
          disabled={saving}
          onChange={(e) => setStumbledQuestions(e.target.value)}
          maxLength={1500}
          rows={3}
          placeholder="例如：1）面试官追问某核心项目 ROI 怎么算，现场没答清；2）业务场景拆解不够结构化..."
          className="w-full rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-3 py-2 text-xs leading-5 text-foreground focus:outline-none focus:ring-2 focus:ring-primary/30 resize-y privacy-mask-strong"
        />
      </div>

      {/* 4. 经验总结与下次改进动作 */}
      <div className="space-y-1.5">
        <div className="flex items-center justify-between text-[11px]">
          <label className="font-semibold text-foreground">4. 经验总结与下轮改进动作</label>
          <span className="text-muted-foreground tabular-nums">{reflectionSummary.trim().length} / 1500</span>
        </div>
        <textarea
          value={reflectionSummary}
          disabled={saving}
          onChange={(e) => setReflectionSummary(e.target.value)}
          maxLength={1500}
          rows={3}
          placeholder="例如：把简历里最核心的 2 段经历重写成 STAR 数据卡片；下次提前反问团队业务阶段与考核口径..."
          className="w-full rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-3 py-2 text-xs leading-5 text-foreground focus:outline-none focus:ring-2 focus:ring-primary/30 resize-y privacy-mask-strong"
        />
      </div>

      <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
        <Button
          type="button"
          size="sm"
          variant="outline"
          disabled={!hasDraftContent}
          onClick={() => void handleExportSingle()}
          className="h-8 px-3 text-xs"
        >
          {exported ? <Check className="mr-1.5 h-3.5 w-3.5 text-emerald-600" /> : <Download className="mr-1.5 h-3.5 w-3.5" />}
          {exported ? '已导出复盘' : '导出本岗复盘 .md'}
        </Button>

        <Button
          type="button"
          size="sm"
          disabled={saving || !isDirty}
          onClick={() => void handleSave()}
          className="h-8 px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
        >
          {saving ? <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" /> : <Save className="mr-1.5 h-3.5 w-3.5" />}
          {isDirty ? '保存复盘经验' : '已保存'}
        </Button>
      </div>
    </div>
  )
}

export function RejectionSummaryPanel({
  summary,
  aiConfigured,
  aiInsight,
  generatingAi,
  onGenerateAi,
  onNotice,
}: {
  summary: RejectionReviewSummary
  aiConfigured: boolean
  aiInsight: AiRejectionInsight | null
  generatingAi: boolean
  onGenerateAi: () => void
  onNotice?: (n: { ok: boolean; text: string }) => void
}) {
  const [expanded, setExpanded] = useState(true)
  const [exportedAll, setExportedAll] = useState(false)

  const roundEntries = Object.entries(summary.stoppedRoundCounts || {})
  const reasonEntries = Object.entries(summary.reasonTagCounts || {})

  const handleExportNotebook = async () => {
    const md = buildAllRejectionsNotebookMarkdown(summary, aiInsight)
    const dateStr = new Date().toISOString().slice(0, 10)
    const res = await exportTextFile(`面试复盘错题本_${dateStr}.md`, md, {
      mimeType: 'text/markdown;charset=utf-8',
      fallbackExt: 'md',
    })
    if (!res.ok) {
      onNotice?.({ ok: false, text: res.error })
      return
    }
    if (res.cancelled) return
    setExportedAll(true)
    window.setTimeout(() => setExportedAll(false), 2000)
    onNotice?.({
      ok: true,
      text:
        res.method === 'desktop-dialog' && res.path
          ? `已保存面试复盘错题本：${res.path}`
          : `已导出「${res.fileName}」，请前往系统「下载」目录查看。`,
    })
  }

  return (
    <Card className="border-amber-500/25 bg-gradient-to-br from-amber-500/[0.04] via-card to-card overflow-hidden">
      <div className="px-4 py-3 flex flex-wrap items-center justify-between gap-2 border-b border-border/60">
        <button
          type="button"
          onClick={() => setExpanded((v) => !v)}
          className="inline-flex items-center gap-2 text-xs font-bold text-foreground cursor-pointer"
        >
          <BookOpen className="h-4 w-4 text-amber-700 dark:text-amber-300" />
          <span>面试未通过经验总结看板</span>
          <span className="rounded-full bg-amber-500/15 px-2 py-0.5 text-[10.5px] font-semibold text-amber-900 dark:text-amber-200 tabular-nums">
            已复盘 {summary.reviewedCount} / {summary.totalRejected}
          </span>
          {expanded ? <ChevronUp className="h-3.5 w-3.5 text-muted-foreground" /> : <ChevronDown className="h-3.5 w-3.5 text-muted-foreground" />}
        </button>

        <div className="flex flex-wrap items-center gap-2">
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={summary.totalRejected === 0}
            onClick={() => void handleExportNotebook()}
            className="h-7 px-2.5 text-xs"
          >
            {exportedAll ? <Check className="mr-1 h-3 w-3 text-emerald-600" /> : <Download className="mr-1 h-3 w-3" />}
            {exportedAll ? '已导出错题本' : '导出复盘错题本 .md'}
          </Button>
          <Button
            type="button"
            size="sm"
            disabled={!aiConfigured || generatingAi || summary.reviewedCount === 0}
            title={
              !aiConfigured
                ? '配置 AI 模型后可跨岗提炼共性短板（0-Key 统计与导出已独立可用）'
                : summary.reviewedCount === 0
                ? '请先在下方至少 1 个未通过岗位中填写复盘经验'
                : '基于全部未通过复盘提炼共性瓶颈与下轮补强建议'
            }
            onClick={onGenerateAi}
            className="h-7 px-2.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
          >
            {generatingAi ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Sparkles className="mr-1 h-3 w-3" />}
            {generatingAi ? 'AI 提炼中…' : aiInsight ? '重新 AI 提炼' : 'AI 提炼共性短板'}
          </Button>
        </div>
      </div>

      {expanded && (
        <div className="p-4 space-y-3 text-xs">
          {roundEntries.length === 0 && reasonEntries.length === 0 ? (
            <p className="text-[11.5px] text-muted-foreground">
              选中下方任意「未通过」岗位，在右侧「未通过复盘」卡片中勾选止步阶段与失利原因，这里会自动汇总你的高频卡点与改进清单。
            </p>
          ) : (
            <div className="grid gap-3 md:grid-cols-2">
              <div className="rounded-xl border border-border/70 bg-white/75 dark:bg-white/[0.02] p-3 space-y-2">
                <div className="text-[11px] font-semibold text-muted-foreground">止步阶段分布</div>
                {roundEntries.length === 0 ? (
                  <div className="text-[11px] text-muted-foreground">暂未标注止步阶段</div>
                ) : (
                  <div className="flex flex-wrap gap-1.5">
                    {roundEntries.map(([label, cnt]) => (
                      <span
                        key={label}
                        className="inline-flex items-center gap-1 rounded-full border border-slate-200 dark:border-white/12 bg-slate-50 dark:bg-white/[0.04] px-2.5 py-0.5 text-[11px] font-medium text-foreground"
                      >
                        <span>{label}</span>
                        <span className="text-primary font-bold tabular-nums">{cnt}</span>
                      </span>
                    ))}
                  </div>
                )}
              </div>

              <div className="rounded-xl border border-border/70 bg-white/75 dark:bg-white/[0.02] p-3 space-y-2">
                <div className="text-[11px] font-semibold text-muted-foreground">高频失利归因 Top</div>
                {reasonEntries.length === 0 ? (
                  <div className="text-[11px] text-muted-foreground">暂未标注归因标签</div>
                ) : (
                  <div className="flex flex-wrap gap-1.5">
                    {reasonEntries.slice(0, 8).map(([tag, cnt]) => (
                      <span
                        key={tag}
                        className="inline-flex items-center gap-1 rounded-lg border border-amber-500/35 bg-amber-500/10 px-2 py-0.5 text-[11px] font-medium text-amber-900 dark:text-amber-200 privacy-mask"
                      >
                        <span>{tag}</span>
                        <span className="font-bold tabular-nums">×{cnt}</span>
                      </span>
                    ))}
                  </div>
                )}
              </div>
            </div>
          )}

          {aiInsight && (
            <div className="rounded-xl border border-primary/30 bg-primary/[0.045] p-3.5 space-y-2.5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="font-semibold text-primary inline-flex items-center gap-1.5">
                  <Sparkles className="h-3.5 w-3.5" />
                  AI 跨岗复盘诊断（基于 {aiInsight.sampleCount} 份真实复盘）
                </span>
                {aiInsight.generatedAt && (
                  <span className="text-[10.5px] text-muted-foreground tabular-nums">
                    {aiInsight.modelUsed ? `${aiInsight.modelUsed} · ` : ''}
                    {aiInsight.generatedAt}
                  </span>
                )}
              </div>
              {aiInsight.executiveSummary && (
                <p className="text-xs leading-5 text-foreground/95 font-medium privacy-mask-strong">
                  {aiInsight.executiveSummary}
                </p>
              )}
              <div className="grid gap-2.5 md:grid-cols-3">
                {aiInsight.commonPatterns.length > 0 && (
                  <div className="rounded-lg bg-white/85 dark:bg-black/20 p-2.5 space-y-1">
                    <div className="text-[11px] font-semibold text-amber-800 dark:text-amber-300">共性瓶颈</div>
                    <ul className="space-y-1 text-[11.5px] leading-5 text-foreground/85 privacy-mask-strong">
                      {aiInsight.commonPatterns.map((item, idx) => (
                        <li key={idx}>• {item}</li>
                      ))}
                    </ul>
                  </div>
                )}
                {aiInsight.priorityActions.length > 0 && (
                  <div className="rounded-lg bg-white/85 dark:bg-black/20 p-2.5 space-y-1">
                    <div className="text-[11px] font-semibold text-emerald-700 dark:text-emerald-300">优先改进动作</div>
                    <ul className="space-y-1 text-[11.5px] leading-5 text-foreground/85 privacy-mask-strong">
                      {aiInsight.priorityActions.map((item, idx) => (
                        <li key={idx}>• {item}</li>
                      ))}
                    </ul>
                  </div>
                )}
                {aiInsight.questionDrills.length > 0 && (
                  <div className="rounded-lg bg-white/85 dark:bg-black/20 p-2.5 space-y-1">
                    <div className="text-[11px] font-semibold text-primary">高频卡壳题补强</div>
                    <ul className="space-y-1 text-[11.5px] leading-5 text-foreground/85 privacy-mask-strong">
                      {aiInsight.questionDrills.map((item, idx) => (
                        <li key={idx}>• {item}</li>
                      ))}
                    </ul>
                  </div>
                )}
              </div>
            </div>
          )}
        </div>
      )}
    </Card>
  )
}
