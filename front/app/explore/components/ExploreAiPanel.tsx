'use client'

import { useEffect, useRef, useState } from 'react'
import Link from 'next/link'
import {
  AlertTriangle,
  ArrowRight,
  CheckCircle2,
  Compass,
  Download,
  Loader2,
  PlusCircle,
  Search,
  ShieldAlert,
  Sparkles,
  X,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Textarea } from '@/components/ui/textarea'
import { useAiActionConfirm } from '@/app/components/useAiActionConfirm'
import { API_BASE } from '@/lib/api'
import {
  rebuildDegreeBuckets,
  type DirectionCardDto,
  type DirectionExploreResponse,
  type ExploreAiInsightResponse,
  type ExploreJobItemDto,
  type ExploreSearchAnalyticsDto,
  type SampleJdFetchItemResult,
  type SampleJdFetchResponse,
} from '@/lib/explore-search'

/**
 * T-47 Part 1：搜索前「AI 帮我找方向」内嵌展开区（由搜索卡按钮控制显隐，平时 0 空间占用）。
 */
export function DirectionExplorerDrawer({
  open,
  onClose,
  aiConfigured,
  defaultCity,
  trackId,
  trackName,
  selfDescription,
  onSelfDescriptionChange,
  includeResume,
  onIncludeResumeChange,
  onPickKeyword,
  onTrackCreated,
  onNotice,
}: {
  open: boolean
  onClose: () => void
  aiConfigured: boolean
  defaultCity: string
  trackId?: number | null
  trackName?: string
  selfDescription: string
  onSelfDescriptionChange: (val: string) => void
  includeResume: boolean
  onIncludeResumeChange: (val: boolean) => void
  onPickKeyword: (keyword: string, suggestedCity?: string) => void
  onTrackCreated?: (trackName: string) => void
  onNotice?: (n: { success: boolean; text: string }) => void
}) {
  const [loading, setLoading] = useState(false)
  const [result, setResult] = useState<DirectionExploreResponse | null>(null)
  const [creatingDirection, setCreatingDirection] = useState<string | null>(null)
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()

  if (!open) return null

  const runDirectionExplore = async () => {
    setLoading(true)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/explore/ai/directions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          selfDescription,
          preferredCity: defaultCity,
          includeResume,
          trackId: trackId ?? null,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.result) {
        setResult(data.result as DirectionExploreResponse)
      } else {
        onNotice?.({ success: false, text: data.message || 'AI 方向探索失败，请稍后重试' })
      }
    } catch {
      onNotice?.({ success: false, text: 'AI 方向探索请求失败，请检查模型配置或网络' })
    } finally {
      setLoading(false)
    }
  }

  const requestDirectionExplore = () => {
    if (!selfDescription.trim() && !includeResume) {
      onNotice?.({ success: false, text: '请先写几句你的专业、技能或偏好，或者勾选附带本机脱敏简历' })
      return
    }
    const scopeLabel = trackName ? `「${trackName}」` : '当前方向'
    confirmAiAction({
      title: '确认调用 AI 帮我找求职方向',
      description: includeResume
        ? `将发送你的自我描述与${scopeLabel}绑定的本机已脱敏简历摘要（不含手机号、邮箱等隐私），拆解 3–5 个可直接在招聘网站搜索验证的真实岗位方向。`
        : '将发送你输入的自我描述（先在本地自动脱敏），拆解 3–5 个可直接在招聘网站搜索验证的真实岗位方向。',
      confirmLabel: '开始分析方向',
      onConfirm: runDirectionExplore,
    })
  }

  const handleCreateTrackFromDirection = async (card: DirectionCardDto) => {
    setCreatingDirection(card.directionName)
    try {
      const res = await fetch(`${API_BASE}/api/tracks`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name: card.directionName.slice(0, 24),
          searchKeywords: card.searchKeywords.slice(0, 5),
          inheritBaseline: true,
          applyResumeDraft: includeResume,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        onTrackCreated?.(card.directionName)
        onNotice?.({ success: true, text: `已将「${card.directionName}」创建为求职意向` })
      } else {
        onNotice?.({ success: false, text: data.message || '创建求职意向失败' })
      }
    } catch {
      onNotice?.({ success: false, text: '创建求职意向失败，请检查后端连接' })
    } finally {
      setCreatingDirection(null)
    }
  }

  return (
    <>
      <div className="pt-3 mt-1 border-t border-slate-100 dark:border-white/10 space-y-3">
        <div className="flex items-center justify-between gap-2">
          <div className="text-xs font-semibold text-foreground flex items-center gap-1.5">
            <Sparkles className="h-3.5 w-3.5 text-primary" />
            <span>AI 帮我理方向：说说你的专业、会什么、不想做什么</span>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="收起 AI 找方向"
            className="inline-flex h-6 w-6 items-center justify-center rounded-md text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>

        {!aiConfigured ? (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-amber-500/8 px-3 py-2 text-xs text-amber-800 dark:text-amber-300">
            <span>未配置大模型 API Key（0-Key 模式下定向寻岗、图表与星标均可正常使用）。</span>
            <Link href="/env-config" className="inline-flex items-center gap-1 font-semibold underline">
              去配置 AI <ArrowRight className="h-3 w-3" />
            </Link>
          </div>
        ) : (
          <>
            <Textarea
              value={selfDescription}
              onChange={(e) => onSelfDescriptionChange(e.target.value)}
              rows={2}
              placeholder="例如：汉语言应届生，写过公众号文案、组织过社团活动、熟悉 Excel 和剪映；不想做纯电销，希望双休..."
              className="text-xs sm:text-sm privacy-mask bg-slate-50/70 dark:bg-blacksection"
            />
            <div className="flex flex-wrap items-center justify-between gap-2">
              <label className="inline-flex items-center gap-1.5 text-xs text-muted-foreground cursor-pointer select-none">
                <input
                  type="checkbox"
                  checked={includeResume}
                  onChange={(e) => onIncludeResumeChange(e.target.checked)}
                  className="h-3.5 w-3.5 rounded border-slate-300 text-primary focus:ring-primary"
                />
                <span>附带本机脱敏简历摘要{trackName ? `（${trackName}）` : ''}</span>
              </label>
              <Button
                type="button"
                size="sm"
                disabled={loading}
                onClick={requestDirectionExplore}
                className="h-8 px-3 text-xs"
              >
                {loading ? (
                  <>
                    <Loader2 className="h-3.5 w-3.5 mr-1 animate-spin" />
                    分析中...
                  </>
                ) : (
                  <>
                    <Sparkles className="h-3.5 w-3.5 mr-1" />
                    推荐可搜方向
                  </>
                )}
              </Button>
            </div>
          </>
        )}

        {result && (
          <div className="space-y-2.5 pt-1">
            {result.overallSummary && (
              <div className="rounded-lg bg-primary/[0.06] px-3 py-2 text-xs text-foreground leading-relaxed privacy-mask">
                {result.overallSummary}
              </div>
            )}
            <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5">
              {result.directions.map((card) => (
                <div
                  key={card.directionName}
                  className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.02] p-3 space-y-2"
                >
                  <div className="flex items-start justify-between gap-2">
                    <div className="font-semibold text-xs sm:text-sm text-foreground flex items-center gap-1.5">
                      <Compass className="h-3.5 w-3.5 text-primary shrink-0" />
                      <span>{card.directionName}</span>
                    </div>
                    <button
                      type="button"
                      disabled={creatingDirection === card.directionName}
                      onClick={() => void handleCreateTrackFromDirection(card)}
                      className="inline-flex items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 px-2 py-0.5 text-[11px] text-muted-foreground hover:border-primary/40 hover:text-primary shrink-0"
                    >
                      {creatingDirection === card.directionName ? (
                        <Loader2 className="h-3 w-3 animate-spin" />
                      ) : (
                        <PlusCircle className="h-3 w-3" />
                      )}
                      设为意向
                    </button>
                  </div>
                  <p className="text-xs text-foreground/85 leading-relaxed privacy-mask">{card.fitSummary}</p>
                  <div className="flex flex-wrap gap-1.5">
                    {card.searchKeywords.map((kw) => (
                      <button
                        key={kw}
                        type="button"
                        onClick={() => onPickKeyword(kw, card.suggestedCity || undefined)}
                        className="inline-flex items-center gap-1 rounded-full border border-primary/35 bg-primary/10 px-2.5 py-0.5 text-[11px] font-medium text-primary hover:bg-primary hover:text-white transition-colors"
                      >
                        <Search className="h-2.5 w-2.5" />
                        <span>{kw}</span>
                      </button>
                    ))}
                  </div>
                  {(card.entryThreshold || card.pitfallWarning) && (
                    <div className="space-y-1 pt-1.5 border-t border-slate-200/60 dark:border-white/10 text-[11px]">
                      {card.entryThreshold && (
                        <div className="text-muted-foreground">门槛：{card.entryThreshold}</div>
                      )}
                      {card.pitfallWarning && (
                        <div className="text-amber-700 dark:text-amber-300 flex items-start gap-1">
                          <ShieldAlert className="h-3 w-3 shrink-0 mt-0.5" />
                          <span>{card.pitfallWarning}</span>
                        </div>
                      )}
                    </div>
                  )}
                </div>
              ))}
            </div>
          </div>
        )}
      </div>
      {aiConfirmDialog}
    </>
  )
}

/**
 * T-47 Part 2：搜索后「AI 一页看懂」内嵌展开内容（挂在洞察总览条内，按需打开，不另起卡片噪音）。
 */
export function ExploreAiInsightContent({
  aiConfigured,
  company,
  role,
  city,
  trackId,
  trackName,
  selfDescription,
  includeResume,
  onIncludeResumeChange,
  items,
  analytics,
  searchGeneratedAt,
  onJdsFetched,
  onNotice,
}: {
  aiConfigured: boolean
  company: string
  role: string
  city: string
  trackId: number | null
  trackName?: string
  selfDescription: string
  includeResume: boolean
  onIncludeResumeChange?: (val: boolean) => void
  items: ExploreJobItemDto[]
  analytics: ExploreSearchAnalyticsDto | null
  searchGeneratedAt?: string | null
  onJdsFetched: (resp: SampleJdFetchResponse, reqTrackId: number | null, reqGeneratedAt?: string | null) => void
  onNotice?: (n: { success: boolean; text: string }) => void
}) {
  const [insight, setInsight] = useState<ExploreAiInsightResponse | null>(null)
  const [analyzing, setAnalyzing] = useState(false)
  const [fetchingSamples, setFetchingSamples] = useState(false)
  const [sampleNotice, setSampleNotice] = useState<string | null>(null)
  const mountedRef = useRef(true)
  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
    }
  }, [])
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()

  const jdCount = items.filter((it) => it.hasFullJd && it.jobDescription).length
  const needsMoreJd = jdCount < 3

  const runAnalyze = async (
    mode: 'OVERVIEW' | 'DEEP_JD',
    overrideItems?: ExploreJobItemDto[],
    overrideAnalytics?: ExploreSearchAnalyticsDto | null
  ) => {
    setAnalyzing(true)
    try {
      const targetItems = overrideItems ?? items
      const targetAnalytics = overrideAnalytics !== undefined ? overrideAnalytics : analytics
      const res = await fetch(`${API_BASE}/api/scoring/explore/ai/insight`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          company,
          role,
          city,
          trackId,
          selfDescription,
          includeResume,
          mode,
          analytics: targetAnalytics,
          items: targetItems.slice(0, 40),
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.result) {
        setInsight(data.result as ExploreAiInsightResponse)
      } else {
        onNotice?.({ success: false, text: data.message || '生成 AI 岗位分析失败' })
      }
    } catch {
      onNotice?.({ success: false, text: '生成 AI 岗位分析失败，请检查模型配置' })
    } finally {
      setAnalyzing(false)
    }
  }

  const runSampleFetchAndDeepAnalyze = async () => {
    const reqTrackId = trackId
    const reqGeneratedAt = searchGeneratedAt ?? null
    setFetchingSamples(true)
    setSampleNotice(null)
    try {
      const candidates = items.filter((it) => it.platform !== 'soe').slice(0, 20)
      if (candidates.length === 0) {
        onNotice?.({ success: false, text: '当前没有可补拉详情页的商业平台样本' })
        return
      }
      const res = await fetch(`${API_BASE}/api/scoring/explore/sample-fetch-jd`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          trackId: reqTrackId,
          searchKeyword: [company, role].filter(Boolean).join(' '),
          candidates,
          maxSamples: 4,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success || !data.result) {
        if (mountedRef.current) {
          onNotice?.({ success: false, text: data.message || '抽样拉取完整 JD 失败' })
        }
        return
      }
      const fetchResp = data.result as SampleJdFetchResponse
      onJdsFetched(fetchResp, reqTrackId, reqGeneratedAt)
      if (!mountedRef.current) return
      setSampleNotice(`抽样补拉完成：成功获取 ${fetchResp.successCount} / ${fetchResp.attemptedCount} 条完整 JD。`)

      const jdMap = new Map<string, SampleJdFetchItemResult>()
      for (const r of fetchResp.results || []) {
        if (r.fetched && r.jobDescription) {
          jdMap.set(`${r.platform}|${r.jobKey}`, r)
        }
      }
      const mergedItems = items.map((it) => {
        const hit = jdMap.get(`${it.platform}|${it.jobKey}`)
        return hit
          ? {
              ...it,
              jobDescription: hit.jobDescription ?? it.jobDescription,
              degree: hit.degree !== undefined ? hit.degree : it.degree,
              hasFullJd: true,
            }
          : it
      })
      const mergedAnalytics = analytics
        ? {
            ...analytics,
            jdCoverageCount: mergedItems.filter((x) => x.hasFullJd).length,
            degreeBuckets: rebuildDegreeBuckets(mergedItems),
          }
        : null

      if (aiConfigured) {
        await runAnalyze('DEEP_JD', mergedItems, mergedAnalytics)
      }
    } catch {
      onNotice?.({ success: false, text: '抽样补拉完整 JD 请求异常' })
    } finally {
      setFetchingSamples(false)
    }
  }

  const buildPersonalPayloadDisclosure = () => {
    const parts: string[] = []
    if (includeResume) {
      parts.push(`${trackName ? `「${trackName}」` : '当前方向'}已脱敏简历摘要`)
    }
    if (selfDescription.trim()) {
      parts.push('你此前填写的个人自述（已本地脱敏）')
    }
    return parts.join('与')
  }

  const requestOverviewAi = () => {
    const personal = buildPersonalPayloadDisclosure()
    confirmAiAction({
      title: '生成《一页看懂这个岗位》',
      description: `将基于本次 ${items.length} 条去重岗位样本（含 ${jdCount} 条完整 JD）的统计摘要${
        personal ? `，并附带${personal}` : ''
      }，由大模型解读市场水位、日常职责与你的切入差距。`,
      confirmLabel: '开始生成',
      onConfirm: () => runAnalyze(jdCount >= 3 ? 'DEEP_JD' : 'OVERVIEW'),
    })
  }

  const requestDeepJdFlow = () => {
    const personal = buildPersonalPayloadDisclosure()
    confirmAiAction({
      title: '抽样补拉代表岗完整 JD 并深拆',
      description: `将从当前结果中挑选最多 4 个代表岗位，通过只读标签页补拉原页完整 JD 正文，随后连同统计摘要${
        personal ? `、${personal}` : ''
      }一并发送给大模型生成深度拆解报告（敏感联系方式已在本地脱敏）。`,
      confirmLabel: '抽样拉取并分析',
      onConfirm: runSampleFetchAndDeepAnalyze,
    })
  }

  return (
    <>
      <div className="pt-3 border-t border-slate-100 dark:border-white/10 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="text-xs text-muted-foreground">
            {!aiConfigured
              ? '尚未配置大模型 API Key，配置后可生成结合样本与个人背景的岗位拆解报告。'
              : needsMoreJd
              ? `当前仅 ${jdCount} 条含完整 JD 正文，可直接先看概览，或抽样拉取 3–4 条正文做深度职责拆解。`
              : `已有 ${jdCount} 条完整 JD 正文样本，可直接生成结合职责、门槛与个人差距的全景报告。`}
          </div>

          <div className="flex flex-wrap items-center gap-2 shrink-0">
            {aiConfigured && onIncludeResumeChange && (
              <label className="inline-flex items-center gap-1.5 text-[11.5px] text-muted-foreground cursor-pointer select-none mr-1">
                <input
                  type="checkbox"
                  checked={includeResume}
                  onChange={(e) => onIncludeResumeChange(e.target.checked)}
                  className="h-3.5 w-3.5 rounded border-slate-300 text-primary focus:ring-primary"
                />
                <span>附带脱敏简历{trackName ? `（${trackName}）` : ''}</span>
              </label>
            )}
            {!aiConfigured ? (
              <Link
                href="/env-config"
                className="inline-flex h-8 items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 px-3 text-xs text-primary"
              >
                去配置 AI <ArrowRight className="h-3 w-3" />
              </Link>
            ) : (
              <>
                <Button
                  type="button"
                  size="sm"
                  variant={needsMoreJd ? 'outline' : 'default'}
                  disabled={analyzing || fetchingSamples}
                  onClick={requestOverviewAi}
                  className="h-8 px-3 text-xs"
                >
                  {analyzing && !fetchingSamples ? (
                    <>
                      <Loader2 className="h-3.5 w-3.5 mr-1 animate-spin" />
                      生成中...
                    </>
                  ) : (
                    <>
                      <Sparkles className="h-3.5 w-3.5 mr-1" />
                      {insight ? '重新生成' : jdCount >= 3 ? '生成岗位全景分析' : '先看即时概览'}
                    </>
                  )}
                </Button>
                {needsMoreJd && (
                  <Button
                    type="button"
                    size="sm"
                    disabled={analyzing || fetchingSamples}
                    onClick={requestDeepJdFlow}
                    className="h-8 px-3 text-xs"
                  >
                    {fetchingSamples ? (
                      <>
                        <Loader2 className="h-3.5 w-3.5 mr-1 animate-spin" />
                        抽样补拉并深拆中...
                      </>
                    ) : (
                      <>
                        <Download className="h-3.5 w-3.5 mr-1" />
                        抽样拉 4 条 JD 深拆
                      </>
                    )}
                  </Button>
                )}
              </>
            )}
          </div>
        </div>

        {sampleNotice && (
          <div className="rounded-lg bg-teal-500/8 px-3 py-1.5 text-xs text-teal-800 dark:text-teal-300">
            {sampleNotice}
          </div>
        )}

        {insight && (
          <div className="space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="text-sm font-bold text-foreground">{insight.headline}</div>
              <span className="rounded-full bg-primary/10 px-2.5 py-0.5 text-[11px] font-medium text-primary">
                {insight.mode === 'DEEP_JD'
                  ? `深度拆解 · ${insight.jdSampleCount} 份正文`
                  : `概览分析 · ${insight.totalSampleCount} 条样本`}
              </span>
            </div>

            <div className="grid grid-cols-1 md:grid-cols-2 gap-3 text-xs">
              <div className="rounded-xl bg-slate-50/70 dark:bg-white/[0.03] p-3 space-y-1">
                <div className="font-semibold text-foreground">市场真实水位</div>
                <p className="text-foreground/85 leading-relaxed">{insight.marketVerdict}</p>
              </div>
              <div className="rounded-xl bg-slate-50/70 dark:bg-white/[0.03] p-3 space-y-1">
                <div className="font-semibold text-foreground">大白话：日常在干什么</div>
                <p className="text-foreground/85 leading-relaxed">{insight.dailyWorkPlainText}</p>
              </div>
            </div>

            <div className="grid grid-cols-1 md:grid-cols-3 gap-3 text-xs">
              <div className="rounded-xl border border-slate-200/70 dark:border-white/10 p-3 space-y-1">
                <div className="font-semibold text-foreground flex items-center gap-1">
                  <CheckCircle2 className="h-3.5 w-3.5 text-emerald-600" />
                  核心硬门槛
                </div>
                <ul className="space-y-1 text-foreground/85 list-disc pl-4">
                  {insight.coreRequirements.map((r, i) => (
                    <li key={i}>{r}</li>
                  ))}
                </ul>
              </div>
              <div className="rounded-xl border border-slate-200/70 dark:border-white/10 p-3 space-y-1">
                <div className="font-semibold text-foreground flex items-center gap-1">
                  <Sparkles className="h-3.5 w-3.5 text-primary" />
                  常见加分项
                </div>
                <ul className="space-y-1 text-foreground/85 list-disc pl-4">
                  {insight.bonusSkills.length > 0 ? (
                    insight.bonusSkills.map((r, i) => <li key={i}>{r}</li>)
                  ) : (
                    <li className="text-muted-foreground list-none -ml-4">暂未体现额外加分项</li>
                  )}
                </ul>
              </div>
              <div className="rounded-xl border border-amber-500/20 bg-amber-500/[0.04] p-3 space-y-1">
                <div className="font-semibold text-amber-800 dark:text-amber-300 flex items-center gap-1">
                  <AlertTriangle className="h-3.5 w-3.5" />
                  隐性雷点
                </div>
                <ul className="space-y-1 text-amber-900/85 dark:text-amber-200/90 list-disc pl-4">
                  {insight.hiddenRisks.map((r, i) => (
                    <li key={i}>{r}</li>
                  ))}
                </ul>
              </div>
            </div>

            <div className="grid grid-cols-1 md:grid-cols-2 gap-3 text-xs">
              <div className="rounded-xl bg-primary/[0.05] p-3 space-y-1.5">
                <div className="font-semibold text-primary">你的优势、差距与 1–2 周准备</div>
                {insight.personalGapSummary && (
                  <p className="text-foreground/90 leading-relaxed privacy-mask">{insight.personalGapSummary}</p>
                )}
                {insight.prepActionPlan.length > 0 && (
                  <ul className="space-y-1 text-foreground/85 list-disc pl-4 privacy-mask">
                    {insight.prepActionPlan.map((step, i) => (
                      <li key={i}>{step}</li>
                    ))}
                  </ul>
                )}
              </div>
              <div className="rounded-xl border border-slate-200/70 dark:border-white/10 p-3 space-y-1">
                <div className="font-semibold text-foreground">面试高频提问方向</div>
                <ul className="space-y-1 text-foreground/85 list-disc pl-4">
                  {insight.interviewTopics.map((topic, i) => (
                    <li key={i}>{topic}</li>
                  ))}
                </ul>
              </div>
            </div>

            {insight.sampleDisclaimer && (
              <div className="text-[11px] text-muted-foreground">
                {insight.sampleDisclaimer}
                {insight.modelUsed ? ` · 模型：${insight.modelUsed}` : ''}
              </div>
            )}
          </div>
        )}
      </div>
      {aiConfirmDialog}
    </>
  )
}
