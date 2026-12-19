'use client'

import { useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import Link from 'next/link'
import {
  AlertTriangle,
  Check,
  ClipboardPaste,
  Loader2,
  Search,
  Sparkles,
  Target,
  Wand2,
  X,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { API_BASE } from '@/lib/api'
import { useAiActionConfirm } from '@/app/components/useAiActionConfirm'
import { isImeSafeEnter } from '@/lib/utils'
import {
  ResumeSummary,
  ResumeTailorWorkbenchResult,
  TailorJobCandidate,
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

export default function TailorAdviceModal({
  inlineMode = false,
  open = true,
  masterResumes,
  selectedMasterId,
  onSelectMasterId,
  aiConfigured,
  initialPlatform,
  initialJobId,
  initialTrackId,
  pendingSuggestion,
  onPendingSuggestionChange,
  onClose,
  onGenerated,
  onNotice,
}: {
  inlineMode?: boolean
  open?: boolean
  masterResumes: ResumeSummary[]
  selectedMasterId: number | null
  onSelectMasterId: (id: number) => void
  aiConfigured: boolean
  initialPlatform?: string | null
  initialJobId?: number | null
  initialTrackId?: number | null
  pendingSuggestion: ResumeTailorWorkbenchResult | null
  onPendingSuggestionChange: (result: ResumeTailorWorkbenchResult | null) => void
  onClose?: () => void
  onGenerated: (savedResumeId: number) => Promise<void>
  onNotice: (n: { type: 'success' | 'error' | 'warning' | 'info'; text: string }) => void
}) {
  const [sourceMode, setSourceMode] = useState<'collected' | 'custom'>('collected')
  const [platformFilter, setPlatformFilter] = useState<string>(initialPlatform || 'all')
  const [searchQuery, setSearchQuery] = useState('')
  const [jobs, setJobs] = useState<TailorJobCandidate[]>([])
  const [loadingJobs, setLoadingJobs] = useState(false)
  const [selectedJobKey, setSelectedJobKey] = useState<string>(
    initialJobId ? `${initialPlatform || 'boss'}:${initialJobId}` : ''
  )

  const [customJobTitle, setCustomJobTitle] = useState('')
  const [customCompanyName, setCustomCompanyName] = useState('')
  const [customJdText, setCustomJdText] = useState('')
  const [userFocusNote, setUserFocusNote] = useState('')
  const [generating, setGenerating] = useState(false)
  const candidatesRequest = useRef(0)
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()

  const activeMaster = useMemo(() => {
    if (selectedMasterId) {
      const found = masterResumes.find((m) => m.id === selectedMasterId)
      if (found) return found
    }
    return masterResumes.find((m) => m.active) ?? masterResumes[0] ?? null
  }, [masterResumes, selectedMasterId])

  const loadCandidates = async (plat: string, q: string) => {
    const request = ++candidatesRequest.current
    setLoadingJobs(true)
    try {
      const params = new URLSearchParams()
      if (plat && plat !== 'all') params.set('platform', plat)
      if (q.trim()) params.set('q', q.trim())
      params.set('limit', '80')
      const pinnedPlatform = initialPlatform || 'boss'
      if (initialJobId && !q.trim() && (plat === 'all' || plat === pinnedPlatform)) {
        params.set('pinPlatform', pinnedPlatform)
        params.set('pinJobId', String(initialJobId))
      }
      const res = await fetch(`${API_BASE}/api/resumes/tailor-jobs?${params.toString()}`)
      const data = await res.json().catch(() => ({}))
      if (request === candidatesRequest.current && res.ok && data.success && Array.isArray(data.jobs)) {
        setJobs(data.jobs)
      }
    } catch {
      // ignore
    } finally {
      if (request === candidatesRequest.current) setLoadingJobs(false)
    }
  }

  useEffect(() => {
    if ((!open && !inlineMode) || !initialJobId) return
    setSelectedJobKey(`${initialPlatform || 'boss'}:${initialJobId}`)
    setPlatformFilter(initialPlatform || 'boss')
  }, [initialJobId, initialPlatform, open, inlineMode])

  useEffect(() => {
    if (!open && !inlineMode) return
    void loadCandidates(platformFilter, '')
    return () => { candidatesRequest.current++ }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, inlineMode, platformFilter, initialJobId, initialPlatform])

  const selectedJob = useMemo(() => {
    if (!selectedJobKey) return null
    return jobs.find((j) => `${j.platform}:${j.jobId}` === selectedJobKey) ?? null
  }, [jobs, selectedJobKey])

  useEffect(() => {
    if (inlineMode || !open) return
    const handleEsc = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !generating) {
        event.preventDefault()
        onClose?.()
      }
    }
    window.addEventListener('keydown', handleEsc)
    return () => window.removeEventListener('keydown', handleEsc)
  }, [inlineMode, open, generating, onClose])

  if (!inlineMode && !open) return null

  const handleGenerate = async () => {
    const sourceId = pendingSuggestion?.sourceResumeId ?? activeMaster?.id
    if (generating || !sourceId) return
    if (!pendingSuggestion && sourceMode === 'collected' && !selectedJob) {
      onNotice({ type: 'warning', text: '请先选择一个目标岗位，或切到「粘贴外部 JD」模式。' })
      return
    }
    if (!pendingSuggestion && sourceMode === 'custom' && customJdText.trim().length < 15) {
      onNotice({ type: 'warning', text: '请粘贴至少 15 字的目标岗位 JD 内容。' })
      return
    }

    setGenerating(true)
    try {
      const canonicalPlat = (p?: string | null) => {
        const lower = (p || '').trim().toLowerCase()
        return lower === '51job' ? 'job51' : lower
      }
      const matchesInitialJob =
        Boolean(initialJobId) &&
        selectedJob != null &&
        selectedJob.jobId === initialJobId &&
        canonicalPlat(selectedJob.platform) === canonicalPlat(initialPlatform || 'boss')
      const payload =
        sourceMode === 'collected' && selectedJob
          ? {
              platform: selectedJob.platform,
              jobId: selectedJob.jobId,
              trackId: (matchesInitialJob && initialTrackId ? initialTrackId : null) ?? selectedJob.trackId,
              userFocusNote: userFocusNote.trim(),
            }
          : {
              platform: 'custom',
              customJobTitle: customJobTitle.trim() || '目标岗位',
              customCompanyName: customCompanyName.trim(),
              customJdText: customJdText.trim(),
              userFocusNote: userFocusNote.trim(),
            }

      const res = await fetch(`${API_BASE}/api/resumes/${sourceId}/tailor${pendingSuggestion ? '/save' : ''}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(pendingSuggestion ?? payload),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        if (data.code === 'SUGGESTION_SAVE_FAILED' && data.tailor) onPendingSuggestionChange(data.tailor)
        onNotice({ type: 'error', text: data.message || 'AI 简历优化生成失败，请检查模型配置' })
        return
      }
      const savedId: number | null = data.savedResumeId ?? data.tailor?.savedResumeId ?? data.resume?.id ?? null
      if (!savedId) {
        if (data.tailor) onPendingSuggestionChange(data.tailor)
        onNotice({ type: 'error', text: '暂未确认优化方案已保存，请重试保存。' })
        return
      }
      onPendingSuggestionChange(null)
      onNotice({
        type: 'success',
        text: '已保存 AI 简历优化方案',
      })
      await onGenerated(savedId)
      onClose?.()
    } catch {
      onNotice({ type: 'error', text: pendingSuggestion ? '保存请求失败，已保留本次建议' : '网络异常，无法连接 AI 优化服务' })
    } finally {
      setGenerating(false)
    }
  }

  const content = (
    <Card className={inlineMode ? '' : 'border-0 shadow-none'}>
      <CardHeader className="pb-3 flex flex-row flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2 min-w-0">
          <CardTitle className="text-sm flex items-center gap-1.5 shrink-0">
            <Wand2 className="h-4 w-4 text-violet-600 dark:text-violet-400" />
            <span>生成 AI 简历优化方案</span>
          </CardTitle>
          {activeMaster && (
            <div className="inline-flex items-center gap-1.5 text-xs">
              <span className="text-muted-foreground">基于原版：</span>
              <select
                value={activeMaster.id}
                onChange={(e) => {
                  const id = Number(e.target.value)
                  if (id > 0) onSelectMasterId(id)
                }}
                className="h-7 max-w-[230px] rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#111622] px-2 text-xs font-medium text-foreground privacy-mask-strong"
              >
                {masterResumes.map((m) => (
                  <option key={m.id} value={m.id}>
                    {m.title || m.fileName}
                    {m.active ? '（默认）' : ''}
                  </option>
                ))}
              </select>
            </div>
          )}
        </div>

        <div className="flex items-center gap-2">
          <div className="inline-flex rounded-lg border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/5 p-0.5 text-xs">
            <button
              type="button"
              onClick={() => setSourceMode('collected')}
              className={`inline-flex items-center gap-1 rounded-md px-2.5 py-1 font-medium transition-colors ${
                sourceMode === 'collected'
                  ? 'bg-teal-600 text-white shadow-xs'
                  : 'text-muted-foreground hover:text-foreground'
              }`}
            >
              <Target className="h-3.5 w-3.5" />
              从已采集岗位选择
            </button>
            <button
              type="button"
              onClick={() => setSourceMode('custom')}
              className={`inline-flex items-center gap-1 rounded-md px-2.5 py-1 font-medium transition-colors ${
                sourceMode === 'custom'
                  ? 'bg-teal-600 text-white shadow-xs'
                  : 'text-muted-foreground hover:text-foreground'
              }`}
            >
              <ClipboardPaste className="h-3.5 w-3.5" />
              粘贴外部 JD
            </button>
          </div>
          {!inlineMode && onClose && (
            <button
              type="button"
              disabled={generating}
              onClick={onClose}
              className="rounded-lg p-1 text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground"
              aria-label="关闭弹窗"
            >
              <X className="h-4 w-4" />
            </button>
          )}
        </div>
      </CardHeader>

      <CardContent className="space-y-3">
        {!aiConfigured && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-900 dark:text-amber-200">
            <div className="flex items-center gap-1.5">
              <AlertTriangle className="h-4 w-4 shrink-0" />
              <span>尚未配置全局 AI 模型，请先配置后再生成简历优化方案。</span>
            </div>
            <Link href="/env-config?tab=ai" className="font-semibold underline underline-offset-2">
              前往设置 →
            </Link>
          </div>
        )}

        {sourceMode === 'collected' ? (
          <div className="space-y-2.5">
            <div className="flex flex-wrap items-center gap-2">
              <select
                value={platformFilter}
                onChange={(e) => setPlatformFilter(e.target.value)}
                className="h-8 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#111622] px-2.5 text-xs text-foreground"
              >
                <option value="all">全部平台</option>
                <option value="boss">Boss直聘</option>
                <option value="liepin">猎聘</option>
                <option value="zhilian">智联招聘</option>
                <option value="51job">51job</option>
                <option value="soe">央国企招聘</option>
                <option value="wpin">外聘网</option>
                <option value="gxrc">广西人才网</option>
              </select>
              <div className="relative flex-1 min-w-[180px]">
                <Search className="pointer-events-none absolute left-2.5 top-2 h-3.5 w-3.5 text-muted-foreground" />
                <Input
                  value={searchQuery}
                  onChange={(e) => setSearchQuery(e.target.value)}
                  onKeyDown={(e) => {
                    if (isImeSafeEnter(e)) void loadCandidates(platformFilter, searchQuery)
                  }}
                  placeholder="搜索岗位名称、公司名或城市，回车筛选..."
                  className="h-8 pl-8 text-xs"
                />
              </div>
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={loadingJobs}
                onClick={() => void loadCandidates(platformFilter, searchQuery)}
                className="h-8 text-xs px-3"
              >
                {loadingJobs ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : '检索'}
              </Button>
            </div>

            <div className="max-h-56 overflow-y-auto rounded-xl border border-slate-200/85 dark:border-white/10 divide-y divide-slate-100 dark:divide-white/5 bg-white dark:bg-[#0f1420]">
              {loadingJobs ? (
                <div className="p-6 text-center text-xs text-muted-foreground">
                  <Loader2 className="h-4 w-4 animate-spin inline mr-1.5" />
                  加载岗位候选中...
                </div>
              ) : jobs.length === 0 ? (
                <div className="p-6 text-center text-xs text-muted-foreground">
                  暂无匹配的本地采集岗位。可先去平台采集，或切到「粘贴外部 JD」直接分析。
                </div>
              ) : (
                jobs.map((job) => {
                  const key = `${job.platform}:${job.jobId}`
                  const picked = selectedJobKey === key
                  return (
                    <button
                      key={key}
                      type="button"
                      onClick={() => setSelectedJobKey(key)}
                      className={`w-full text-left px-3 py-2 text-xs transition-colors flex flex-wrap items-center justify-between gap-2 ${
                        picked
                          ? 'bg-teal-500/12 text-foreground'
                          : 'hover:bg-slate-50 dark:hover:bg-white/[0.03]'
                      }`}
                    >
                      <div className="min-w-0 flex items-center gap-2">
                        <span
                          className={`h-3.5 w-3.5 rounded-full border flex items-center justify-center shrink-0 ${
                            picked
                              ? 'border-teal-600 bg-teal-600 text-white'
                              : 'border-slate-300 dark:border-white/25'
                          }`}
                        >
                          {picked && <Check className="h-2.5 w-2.5" />}
                        </span>
                        {job.grade && (
                          <span
                            className={`rounded px-1.5 py-0.2 text-[10px] font-bold shrink-0 ${
                              job.grade === 'S'
                                ? 'bg-emerald-500 text-white'
                                : job.grade === 'A'
                                ? 'bg-blue-500 text-white'
                                : 'bg-slate-200 dark:bg-white/15 text-slate-700 dark:text-slate-200'
                            }`}
                          >
                            {job.grade}
                          </span>
                        )}
                        <span className="font-semibold truncate">{job.jobName || '未命名岗位'}</span>
                        <span className="text-muted-foreground truncate">· {job.companyName}</span>
                      </div>
                      <div className="flex items-center gap-1.5 shrink-0 text-[11px] text-muted-foreground">
                        <span className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.2">
                          {PLATFORM_LABELS[job.platform] || job.platform}
                        </span>
                        {job.salary && (
                          <span className="font-medium text-teal-700 dark:text-teal-300 privacy-mask-strong">{job.salary}</span>
                        )}
                        {job.existingTailoredResumeId && (
                          <span className="rounded bg-violet-500/15 text-violet-700 dark:text-violet-300 px-1.5 py-0.2 font-medium">
                            已有建议（重跑覆盖）
                          </span>
                        )}
                      </div>
                    </button>
                  )
                })
              )}
            </div>
          </div>
        ) : (
          <div className="space-y-2.5">
            <div className="grid gap-2.5 sm:grid-cols-2">
              <Input
                value={customJobTitle}
                onChange={(e) => setCustomJobTitle(e.target.value)}
                placeholder="目标岗位名称（如：AI 产品经理 / 电商运营主管）"
                className="h-8 text-xs"
              />
              <Input
                value={customCompanyName}
                onChange={(e) => setCustomCompanyName(e.target.value)}
                placeholder="目标公司名称（可选，便于按公司分组）"
                className="h-8 text-xs"
              />
            </div>
            <Textarea
              value={customJdText}
              onChange={(e) => setCustomJdText(e.target.value)}
              rows={5}
              placeholder="在这里粘贴目标岗位的职位描述（岗位职责、任职要求、加分项等）..."
              className="text-xs leading-5"
            />
          </div>
        )}

        <div className="flex flex-wrap items-center gap-2 pt-1">
          <Input
            value={userFocusNote}
            onChange={(e) => setUserFocusNote(e.target.value)}
            placeholder="可选补充侧重（如：重点突出 AI 产品落地或电商 ROI，弱化早期经历）"
            className="h-9 flex-1 min-w-[220px] text-xs privacy-mask"
          />
          <Button
            type="button"
            disabled={generating || (!pendingSuggestion && (!aiConfigured || !activeMaster))}
            onClick={() => {
              if (pendingSuggestion) {
                void handleGenerate()
                return
              }
              confirmAiAction({
                title: '确认生成 AI 岗位简历优化建议？',
                description: '将对照所选简历母版（本机脱敏后）与目标岗位 JD，调用大模型生成关键词对齐矩阵、改写对照与专属开场白。',
                confirmLabel: '确认生成',
                onConfirm: () => void handleGenerate(),
              })
            }}
            className="h-9 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-4 text-xs font-medium shadow shrink-0"
          >
            {generating ? (
              <>
                <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                {pendingSuggestion ? '正在保存…' : '正在生成并保存…'}
              </>
            ) : (
              <>
                <Sparkles className="mr-1.5 h-3.5 w-3.5" />
                {pendingSuggestion ? '重试保存' : '生成简历优化'}
              </>
            )}
          </Button>
        </div>

        {pendingSuggestion && (
          <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 p-3 text-xs space-y-2">
            <p role="alert">本次建议已生成，保存失败。可以查看当前结果或重试保存。</p>
            <details>
              <summary className="cursor-pointer">查看未保存的建议</summary>
              <pre className="mt-2 max-h-52 overflow-auto whitespace-pre-wrap privacy-mask-strong">{pendingSuggestion.tailoredMarkdown}</pre>
            </details>
            <Button type="button" variant="ghost" size="sm" disabled={generating} onClick={() => onPendingSuggestionChange(null)}>
              放弃本次结果
            </Button>
          </div>
        )}
      </CardContent>
      {aiConfirmDialog}
    </Card>
  )

  if (inlineMode) return content
  if (typeof document === 'undefined') return null

  return createPortal(
    <div
      className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !generating) onClose?.()
      }}
    >
      <div
        className="celadon-corners w-full max-w-3xl max-h-[90vh] overflow-y-auto rounded-2xl border border-[#d7e0ec] dark:border-white/[0.12] bg-white dark:bg-[#171d29] shadow-2xl animate-in zoom-in-95 duration-150"
        role="dialog"
        aria-modal="true"
        aria-label="生成 AI 简历优化方案"
        onClick={(e) => e.stopPropagation()}
      >
        {content}
      </div>
    </div>,
    document.body
  )
}
