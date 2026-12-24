'use client'

import { useMemo, useRef, useState } from 'react'
import {
  AlertTriangle,
  CheckCircle2,
  Download,
  ExternalLink,
  FileSpreadsheet,
  Loader2,
  Sparkles,
  Upload,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { API_BASE } from '@/lib/api'
import SpotlightTour, { type SpotlightStep, useSpotlightTourOnce } from '@/app/components/SpotlightTour'
import type { ExtractedSoeRow, NoticeScreenResult } from './soe-types'

const SOE_NOTICE_TOUR_KEY = 'zeqi:tour:soe-notice-screen:v1'

interface Props {
  jobId: number
  trackId?: number | null
  isNotice: boolean
  noticeTitle?: string
  noticeUrl?: string
  officialDomain?: string
  onImported?: () => void
}

export default function SoeNoticeScreeningPanel({
  jobId,
  trackId,
  isNotice,
  noticeTitle,
  noticeUrl,
  officialDomain,
  onImported,
}: Props) {
  const [expanded, setExpanded] = useState(isNotice)
  const [userDegree, setUserDegree] = useState('')
  const [userMajor, setUserMajor] = useState('')
  const [targetCity, setTargetCity] = useState('')
  const [useAi, setUseAi] = useState(false)

  const [loading, setLoading] = useState(false)
  const [importing, setImporting] = useState(false)
  const [result, setResult] = useState<NoticeScreenResult | null>(null)
  const [filterMode, setFilterMode] = useState<'ELIGIBLE_AND_MAYBE' | 'ALL'>('ELIGIBLE_AND_MAYBE')
  const [selectedRowIndices, setSelectedRowIndices] = useState<number[]>([])
  const [feedback, setFeedback] = useState<{ ok: boolean; text: string } | null>(null)
  const fileRef = useRef<HTMLInputElement | null>(null)

  const beginScreening = () => {
    if (loading || importing) return false
    setLoading(true)
    setFeedback(null)
    setResult(null)
    setSelectedRowIndices([])
    return true
  }

  const applyResult = (data: NoticeScreenResult, msg?: string) => {
    setResult(data)
    // 默认自动勾选全部 ELIGIBLE（符合条件）岗位，方便用户一键入库
    const autoChecked = (data.rows || [])
      .filter((r) => r.eligibility === 'ELIGIBLE')
      .map((r) => r.rowIndex)
    setSelectedRowIndices(autoChecked)
    setFeedback({
      ok: true,
      text:
        msg ||
        `共解析 ${data.totalCount} 岗：符合 ${data.eligibleCount} 岗，疑似可报 ${data.maybeCount} 岗，不符合 ${data.ineligibleCount} 岗`,
    })
  }

  const handleExtractNotice = async () => {
    if (!beginScreening()) return
    try {
      const res = await fetch(`${API_BASE}/api/soe/notices/${jobId}/extract`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          useAi,
          trackId,
          userDegree: userDegree.trim() || undefined,
          userMajor: userMajor.trim() || undefined,
          targetCity: targetCity.trim() || undefined,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data?.success && data.data) {
        applyResult(data.data as NoticeScreenResult, data.message)
      } else {
        setFeedback({ ok: false, text: data?.message || '提取公告正文失败' })
      }
    } catch {
      setFeedback({ ok: false, text: '请求提取公告失败，请检查后端连接' })
    } finally {
      setLoading(false)
    }
  }

  const handleUploadAttachment = async (file: File | null) => {
    if (!file || !beginScreening()) return
    try {
      const fd = new FormData()
      fd.append('file', file)
      fd.append('noticeJobId', String(jobId))
      if (trackId != null) fd.append('trackId', String(trackId))
      fd.append('useAi', String(useAi))
      if (userDegree.trim()) fd.append('userDegree', userDegree.trim())
      if (userMajor.trim()) fd.append('userMajor', userMajor.trim())
      if (targetCity.trim()) fd.append('targetCity', targetCity.trim())

      const res = await fetch(`${API_BASE}/api/soe/notices/screen-attachment`, {
        method: 'POST',
        body: fd,
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data?.success && data.data) {
        applyResult(data.data as NoticeScreenResult, data.message)
      } else {
        setFeedback({ ok: false, text: data?.message || '附件解析筛岗失败' })
      }
    } catch {
      setFeedback({ ok: false, text: '上传附件失败，请检查后端连接' })
    } finally {
      setLoading(false)
      if (fileRef.current) fileRef.current.value = ''
    }
  }

  const handleImportSelected = async () => {
    if (loading || importing || !result || selectedRowIndices.length === 0) return
    const chosen: ExtractedSoeRow[] = result.rows.filter((r) => selectedRowIndices.includes(r.rowIndex))
    if (chosen.length === 0) return
    try {
      setImporting(true)
      setFeedback(null)
      const res = await fetch(`${API_BASE}/api/soe/notices/import-selected`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          sourceTitle: result.sourceTitle || noticeTitle || '公告附件拆岗',
          sourceUrl: result.sourceUrl || noticeUrl || '',
          officialDomain: result.officialDomain || officialDomain || '',
          rows: chosen,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data?.success) {
        setFeedback({ ok: true, text: data.message || `已将 ${chosen.length} 个岗位导入央国企列表并完成评分` })
        onImported?.()
      } else {
        setFeedback({ ok: false, text: data?.message || '导入选中岗位失败' })
      }
    } catch {
      setFeedback({ ok: false, text: '导入岗位失败，请检查后端连接' })
    } finally {
      setImporting(false)
    }
  }

  const visibleRows = useMemo(() => {
    if (!result?.rows) return []
    if (filterMode === 'ALL') return result.rows
    return result.rows.filter((r) => r.eligibility !== 'INELIGIBLE')
  }, [result, filterMode])

  const toggleRow = (idx: number) => {
    setSelectedRowIndices((prev) => (prev.includes(idx) ? prev.filter((i) => i !== idx) : [...prev, idx]))
  }

  const noticeTour = useSpotlightTourOnce(SOE_NOTICE_TOUR_KEY, isNotice && expanded, 320)
  const noticeTourSteps = useMemo<SpotlightStep[]>(
    () => [
      {
        key: 'notice-screen',
        anchor: 'soe-notice-screening',
        badge: '公告筛岗利器',
        icon: <FileSpreadsheet className="h-3.5 w-3.5" />,
        title: '一则公告上百岗？按简历一键直筛',
        description:
          '点击「抓取并筛选」或拖入公告里的 Excel / Word 岗位表，系统自动按你的专业、学历与城市筛出「可报」岗位并支持直接入库。',
        primaryLabel: '知道了',
        paddingX: 8,
        paddingY: 8,
        onPrimaryClick: noticeTour.dismiss,
        onCutoutClick: noticeTour.dismiss,
      },
    ],
    [noticeTour.dismiss]
  )

  return (
    <div
      data-tour-anchor="soe-notice-screening"
      className="rounded-xl border border-primary/30 bg-primary/[0.04] p-3.5 space-y-3"
      onDragOver={(event) => {
        if (!expanded || !event.dataTransfer.types.includes('Files')) return
        event.preventDefault()
        event.dataTransfer.dropEffect = loading || importing ? 'none' : 'copy'
      }}
      onDrop={(event) => {
        if (!expanded || event.dataTransfer.files.length === 0) return
        event.preventDefault()
        void handleUploadAttachment(event.dataTransfer.files.item(0))
      }}
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
          <FileSpreadsheet className="h-4 w-4 text-primary shrink-0" />
          <span>公告拆岗 / 附件岗位表按简历一键筛岗（0-Key 可用）</span>
        </div>
        {!isNotice && (
          <button
            type="button"
            onClick={() => setExpanded((v) => !v)}
            className="text-[11px] font-medium text-primary hover:underline"
          >
            {expanded ? '收起筛岗工具' : '展开附件筛岗'}
          </button>
        )}
      </div>

      {expanded && (
        <div className="space-y-3">
          <p className="text-[11.5px] text-muted-foreground leading-5">
            把官方招聘附件（Excel <code>.xlsx</code> / <code>.csv</code> / Word <code>.docx</code> / <code>.pdf</code>）拖入下方，或点击提取公告正文表格。系统自动读取你的简历与求职偏好（也可下方临时填写学历/专业），瞬间筛出你能报的岗位并标出劳务派遣风险。
          </p>

          {/* 临时覆盖个人条件（可选） */}
          <div className="grid grid-cols-1 sm:grid-cols-3 gap-2">
            <select
              value={userDegree}
              onChange={(e) => setUserDegree(e.target.value)}
              aria-label="临时覆盖学历"
              className="h-8 rounded-md border border-input bg-background px-2 text-xs text-foreground"
            >
              <option value="">学历：自动读取简历偏好</option>
              <option value="大专">大专</option>
              <option value="本科">本科</option>
              <option value="硕士">硕士</option>
              <option value="博士">博士</option>
            </select>
            <Input
              value={userMajor}
              onChange={(e) => setUserMajor(e.target.value)}
              placeholder="专业覆盖（如：软件工程 / 会计学）"
              className="h-8 text-xs privacy-mask"
            />
            <Input
              value={targetCity}
              onChange={(e) => setTargetCity(e.target.value)}
              placeholder="意向城市覆盖（如：南宁）"
              className="h-8 text-xs"
            />
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <input
              ref={fileRef}
              type="file"
              accept=".xlsx,.csv,.tsv,.docx,.pdf,.txt"
              className="hidden"
              onChange={(e) => void handleUploadAttachment(e.target.files?.[0] ?? null)}
            />
            <Button
              type="button"
              size="sm"
              disabled={loading || importing}
              onClick={() => fileRef.current?.click()}
              className="h-8 text-xs"
            >
              {loading ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <Upload className="mr-1 h-3.5 w-3.5" />}
              上传官方岗位表附件
            </Button>
            {noticeUrl && (
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={loading || importing}
                onClick={() => void handleExtractNotice()}
                className="h-8 text-xs"
              >
                {loading ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <Download className="mr-1 h-3.5 w-3.5" />}
                读取公告正文表格
              </Button>
            )}
            <label className="inline-flex items-center gap-1.5 text-[11px] text-muted-foreground cursor-pointer select-none ml-auto">
              <input
                type="checkbox"
                checked={useAi}
                onChange={(e) => setUseAi(e.target.checked)}
                className="h-3.5 w-3.5 accent-primary"
              />
              <Sparkles className="h-3 w-3 text-violet-500" />
              无表格正文时启用 AI 拆岗
            </label>
          </div>

          {feedback && (
            <div
              role="status"
              className={`rounded-lg border px-3 py-2 text-xs ${
                feedback.ok
                  ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-200'
              }`}
            >
              {feedback.text}
            </div>
          )}

          {result && (
            <div className="space-y-2.5">
              {result.userProfileSummary && (
                <div className="text-[11px] text-muted-foreground privacy-mask">
                  当前筛岗依据：{result.userProfileSummary}
                </div>
              )}

              {result.attachmentLinks && result.attachmentLinks.length > 0 && (
                <div className="rounded-lg border border-border/80 bg-background/80 p-2.5 space-y-1">
                  <div className="text-[11px] font-semibold text-foreground">
                    检测到公告页面附件下载链接（下载后可拖入上方 0-Key 秒筛）：
                  </div>
                  <div className="flex flex-wrap gap-1.5">
                    {result.attachmentLinks.map((lnk, idx) => (
                      <a
                        key={lnk}
                        href={lnk}
                        target="_blank"
                        rel="noopener noreferrer"
                        className="inline-flex items-center gap-1 rounded-md border border-primary/30 bg-primary/5 px-2 py-0.5 text-[11px] text-primary hover:underline"
                      >
                        附件 {idx + 1}
                        <ExternalLink className="h-2.5 w-2.5" />
                      </a>
                    ))}
                  </div>
                </div>
              )}

              {result.warnings && result.warnings.length > 0 && (
                <div className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-900 dark:text-amber-200">
                  {result.warnings.join('；')}
                </div>
              )}

              {result.rows.length > 0 && (
                <>
                  <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                    <div className="flex items-center gap-1.5">
                      <button
                        type="button"
                        onClick={() => setFilterMode('ELIGIBLE_AND_MAYBE')}
                        className={`rounded-full border px-2.5 py-0.5 text-[11px] font-medium ${
                          filterMode === 'ELIGIBLE_AND_MAYBE'
                            ? 'border-emerald-500 bg-emerald-500/15 text-emerald-800 dark:text-emerald-200'
                            : 'border-border bg-background text-muted-foreground'
                        }`}
                      >
                        可报 / 疑似 ({result.eligibleCount + result.maybeCount})
                      </button>
                      <button
                        type="button"
                        onClick={() => setFilterMode('ALL')}
                        className={`rounded-full border px-2.5 py-0.5 text-[11px] font-medium ${
                          filterMode === 'ALL'
                            ? 'border-primary bg-primary/15 text-primary'
                            : 'border-border bg-background text-muted-foreground'
                        }`}
                      >
                        全部 ({result.totalCount})
                      </button>
                    </div>

                    <Button
                      type="button"
                      size="sm"
                      disabled={loading || importing || selectedRowIndices.length === 0}
                      onClick={() => void handleImportSelected()}
                      className="h-7 px-3 text-[11.5px]"
                    >
                      {importing ? (
                        <Loader2 className="mr-1 h-3 w-3 animate-spin" />
                      ) : (
                        <CheckCircle2 className="mr-1 h-3 w-3" />
                      )}
                      导入已勾选 ({selectedRowIndices.length} 岗)
                    </Button>
                  </div>

                  <div className="max-h-72 overflow-y-auto rounded-lg border border-border/80 bg-background divide-y divide-border/60">
                    {visibleRows.map((row) => {
                      const checked = selectedRowIndices.includes(row.rowIndex)
                      const isOk = row.eligibility === 'ELIGIBLE'
                      const isMaybe = row.eligibility === 'MAYBE'
                      return (
                        <label
                          key={row.rowIndex}
                          className="flex items-start gap-2.5 px-3 py-2 text-xs hover:bg-muted/35 cursor-pointer"
                        >
                          <input
                            type="checkbox"
                            checked={checked}
                            onChange={() => toggleRow(row.rowIndex)}
                            className="mt-1 h-3.5 w-3.5 accent-primary shrink-0"
                          />
                          <div className="min-w-0 flex-1 space-y-1">
                            <div className="flex flex-wrap items-center gap-1.5">
                              <span
                                className={`rounded px-1.5 py-0.2 text-[10px] font-semibold ${
                                  isOk
                                    ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                                    : isMaybe
                                    ? 'bg-amber-500/15 text-amber-800 dark:text-amber-300'
                                    : 'bg-slate-200 dark:bg-white/10 text-muted-foreground'
                                }`}
                              >
                                {isOk ? '符合条件' : isMaybe ? '疑似可报' : '不符合'}
                              </span>
                              <span className="font-semibold text-foreground">{row.jobName || '-'}</span>
                              {row.companyName && (
                                <span className="text-[11px] text-muted-foreground">· {row.companyName}</span>
                              )}
                              {row.riskFlags && row.riskFlags.length > 0 && (
                                <span className="inline-flex items-center gap-0.5 rounded bg-rose-500/15 px-1.5 py-0.2 text-[10px] font-semibold text-rose-700 dark:text-rose-300">
                                  <AlertTriangle className="h-2.5 w-2.5" />
                                  {row.riskFlags.join('/')}
                                </span>
                              )}
                            </div>
                            <div className="flex flex-wrap gap-x-2.5 gap-y-0.5 text-[11px] text-muted-foreground">
                              {row.positionCode && <span>岗位代码：{row.positionCode}</span>}
                              {row.location && <span>地点：{row.location}</span>}
                              {(row.effectiveDegree || row.degree) && (
                                <span>
                                  学历：{row.effectiveDegree || row.degree}
                                  {row.effectiveDegree && row.degree && row.effectiveDegree !== row.degree
                                    ? `（原标：${row.degree}）`
                                    : ''}
                                </span>
                              )}
                              {row.majorRequirements && <span>专业：{row.majorRequirements}</span>}
                              {row.headCount && <span>人数：{row.headCount}</span>}
                              {row.deadlineText && <span>截止：{row.deadlineText}</span>}
                            </div>
                            {(row.matchReasons?.length || row.mismatchReasons?.length) ? (
                              <div className="flex flex-wrap gap-1 text-[10.5px]">
                                {(row.matchReasons || []).slice(0, 3).map((r, i) => (
                                  <span key={`m-${i}`} className="rounded bg-emerald-500/10 px-1.5 py-0.2 text-emerald-700 dark:text-emerald-300">
                                    {r}
                                  </span>
                                ))}
                                {(row.mismatchReasons || []).slice(0, 2).map((r, i) => (
                                  <span key={`x-${i}`} className="rounded bg-rose-500/10 px-1.5 py-0.2 text-rose-700 dark:text-rose-300">
                                    {r}
                                  </span>
                                ))}
                              </div>
                            ) : null}
                          </div>
                        </label>
                      )
                    })}
                  </div>
                </>
              )}
            </div>
          )}
        </div>
      )}

      <SpotlightTour
        open={noticeTour.open}
        steps={noticeTourSteps}
        onClose={noticeTour.dismiss}
      />
    </div>
  )
}
