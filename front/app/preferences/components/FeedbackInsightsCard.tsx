'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { ChevronDown, ChevronRight, Lightbulb, RefreshCw, SlidersHorizontal, Sparkles } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card } from '@/components/ui/card'
import { API_BASE } from '@/lib/api'
import { usePrivacy } from '@/app/components/PrivacyProvider'

export interface FeedbackReasonStat {
  code: string
  label: string
  count: number
  share: number
}

export interface FeedbackNameCount {
  name: string
  count: number
}

export interface FeedbackTuningSuggestion {
  id: string
  title: string
  detail: string
  actionType: 'RAISE_HARD_FLOOR' | 'ADD_EXCLUDE_KEYWORD' | 'ENABLE_OUTSOURCE_VETO' | 'INFO' | string
  suggestedValue: string
  actionLabel: string
}

export interface FeedbackInsightsPayload {
  days: number
  trackId: number | null
  totalCount: number
  ignoreCount: number
  blacklistCount: number
  reasonDistribution: FeedbackReasonStat[]
  topIndustries: FeedbackNameCount[]
  topScales: FeedbackNameCount[]
  salaryBands: FeedbackNameCount[]
  suggestions: FeedbackTuningSuggestion[]
}

interface FeedbackInsightsCardProps {
  trackId: number | null
  adoptingId: string | null
  onAdoptSuggestion: (suggestion: FeedbackTuningSuggestion) => Promise<boolean>
  refreshSignal?: number
}

export default function FeedbackInsightsCard({
  trackId,
  adoptingId,
  onAdoptSuggestion,
  refreshSignal = 0,
}: FeedbackInsightsCardProps) {
  const { privacyMode } = usePrivacy()
  const [expanded, setExpanded] = useState(false)
  const [loading, setLoading] = useState(false)
  const [insights, setInsights] = useState<FeedbackInsightsPayload | null>(null)
  const [adoptedIds, setAdoptedIds] = useState<Record<string, boolean>>({})
  const requestSeq = useRef(0)

  const fetchInsights = useCallback(async () => {
    const request = ++requestSeq.current
    setLoading(true)
    try {
      const qs = new URLSearchParams({ days: '30' })
      if (trackId != null && trackId > 0) qs.set('trackId', String(trackId))
      const res = await fetch(`${API_BASE}/api/scoring/feedback/insights?${qs.toString()}`, { cache: 'no-store' })
      const data = await res.json().catch(() => ({}))
      if (request === requestSeq.current && res.ok && data.success && data.insights) {
        setInsights(data.insights as FeedbackInsightsPayload)
        if ((data.insights.suggestions?.length ?? 0) > 0) {
          setExpanded(true)
        }
      }
    } catch {
      // 保持静默降级，不打断求职意向主编辑流
    } finally {
      if (request === requestSeq.current) setLoading(false)
    }
  }, [trackId])

  useEffect(() => {
    setAdoptedIds({})
    void fetchInsights()
    return () => { requestSeq.current++ }
  }, [fetchInsights, refreshSignal])

  const totalCount = insights?.totalCount ?? 0
  const topReason = insights?.reasonDistribution?.[0]
  const suggestions = insights?.suggestions ?? []

  const handleAdopt = async (sug: FeedbackTuningSuggestion) => {
    const ok = await onAdoptSuggestion(sug)
    if (ok && sug.actionType !== 'INFO') {
      setAdoptedIds((prev) => ({ ...prev, [sug.id]: true }))
    }
  }

  return (
    <Card className="border-border/75 bg-card/85 shadow-sm overflow-hidden">
      <button
        type="button"
        onClick={() => setExpanded((v) => !v)}
        className="flex w-full items-center justify-between gap-3 px-5 py-3.5 text-left hover:bg-muted/35 transition-colors"
      >
        <div className="flex items-center gap-2.5 min-w-0">
          {expanded ? (
            <ChevronDown className="h-4 w-4 text-muted-foreground shrink-0" />
          ) : (
            <ChevronRight className="h-4 w-4 text-muted-foreground shrink-0" />
          )}
          <SlidersHorizontal className="h-4 w-4 text-primary shrink-0" />
          <div className="min-w-0">
            <div className="flex flex-wrap items-center gap-2">
              <span className="text-sm font-semibold text-foreground">近期常拒特征洞察</span>
              <span className="rounded-full bg-muted px-2 py-0.5 text-[11px] font-medium text-muted-foreground">
                近 30 天 · 纯本地统计
              </span>
              {suggestions.length > 0 && (
                <span className="rounded-full bg-primary/12 px-2 py-0.5 text-[11px] font-semibold text-primary">
                  {suggestions.length} 条可采纳调优建议
                </span>
              )}
            </div>
            <p className="text-xs text-muted-foreground mt-0.5 truncate">
              {totalCount === 0
                ? '在岗位列表或 AI 参谋中忽略/拉黑岗位时顺手点选原因，这里会为你归纳常拒特征并生成透明可解释的筛选调优建议。'
                : `累计记录 ${totalCount} 次筛选反馈（忽略 ${insights?.ignoreCount ?? 0} / 拉黑 ${insights?.blacklistCount ?? 0}）${topReason ? `，首要原因：${topReason.label}（${topReason.count} 次）` : ''}`}
            </p>
          </div>
        </div>

        <span className="text-xs text-muted-foreground shrink-0">
          {expanded ? '收起' : '展开'}
        </span>
      </button>

      {expanded && (
        <div className="border-t border-border/60 px-5 py-4 space-y-4">
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs text-muted-foreground">
              系统绝不会在后台偷偷改你的权重——所有建议均可先核对再手动采纳；当前无未保存修改时即时保存并重算，有未保存草稿时先合入草稿等你统一保存。
            </span>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              disabled={loading}
              onClick={() => void fetchInsights()}
              className="h-7 px-2 text-xs text-muted-foreground"
            >
              <RefreshCw className={`mr-1 h-3.5 w-3.5 ${loading ? 'animate-spin' : ''}`} />
              刷新
            </Button>
          </div>

          {totalCount === 0 ? (
            <div className="rounded-xl border border-dashed border-border/80 bg-muted/20 px-4 py-5 text-center text-xs text-muted-foreground">
              近 30 天暂无原因反馈记录。在浏览岗位点击「忽略」或「拉黑公司」后，右下角会出现 1 秒原因快选胶囊，随手点一下即可沉淀洞察。
            </div>
          ) : (
            <>
              <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
                {/* 原因分布 */}
                <div className="rounded-xl border border-border/65 bg-background/60 p-3.5 space-y-2.5">
                  <div className="text-xs font-semibold text-foreground">常拒原因分布</div>
                  <div className="space-y-2">
                    {(insights?.reasonDistribution ?? []).map((item) => {
                      const pct = Math.max(4, Math.round(item.share * 100))
                      return (
                        <div key={item.code} className="space-y-1">
                          <div className="flex items-center justify-between text-xs">
                            <span className="text-foreground/85">{item.label}</span>
                            <span className="tabular-nums text-muted-foreground">
                              {item.count} 次（{Math.round(item.share * 100)}%）
                            </span>
                          </div>
                          <div className="h-1.5 w-full rounded-full bg-muted overflow-hidden">
                            <div
                              className="h-full rounded-full bg-primary/75 transition-all"
                              style={{ width: `${pct}%` }}
                            />
                          </div>
                        </div>
                      )
                    })}
                  </div>
                </div>

                {/* 常拒特征画像 */}
                <div className="rounded-xl border border-border/65 bg-background/60 p-3.5 space-y-3">
                  <div className="text-xs font-semibold text-foreground">常拒岗位画像（高频分布）</div>
                  <div className="space-y-2 text-xs">
                    <div>
                      <span className="text-muted-foreground">高频行业：</span>
                      {(insights?.topIndustries ?? []).length > 0 ? (
                        <span className="inline-flex flex-wrap gap-1.5 ml-1">
                          {insights!.topIndustries.map((x) => (
                            <span
                              key={x.name}
                              className="rounded-md bg-muted/80 px-2 py-0.5 text-[11px] text-foreground/85 privacy-mask"
                            >
                              {privacyMode ? '已遮蔽行业' : x.name} · {x.count}
                            </span>
                          ))}
                        </span>
                      ) : (
                        <span className="text-muted-foreground/70">样本不足</span>
                      )}
                    </div>

                    <div>
                      <span className="text-muted-foreground">公司规模：</span>
                      {(insights?.topScales ?? []).length > 0 ? (
                        <span className="inline-flex flex-wrap gap-1.5 ml-1">
                          {insights!.topScales.map((x) => (
                            <span
                              key={x.name}
                              className="rounded-md bg-muted/80 px-2 py-0.5 text-[11px] text-foreground/85"
                            >
                              {x.name} · {x.count}
                            </span>
                          ))}
                        </span>
                      ) : (
                        <span className="text-muted-foreground/70">样本不足</span>
                      )}
                    </div>

                    <div>
                      <span className="text-muted-foreground">薪资区间：</span>
                      {(insights?.salaryBands ?? []).length > 0 ? (
                        <span className="inline-flex flex-wrap gap-1.5 ml-1">
                          {insights!.salaryBands.map((x) => (
                            <span
                              key={x.name}
                              className="rounded-md bg-muted/80 px-2 py-0.5 text-[11px] text-foreground/85 privacy-mask"
                            >
                              {x.name} · {x.count}
                            </span>
                          ))}
                        </span>
                      ) : (
                        <span className="text-muted-foreground/70">样本不足</span>
                      )}
                    </div>
                  </div>
                </div>
              </div>

              {/* 确定性一键调优建议 */}
              {suggestions.length > 0 && (
                <div className="space-y-2">
                  <div className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
                    <Lightbulb className="h-3.5 w-3.5 text-amber-500" />
                    可解释一键调优建议（最多 3 条）
                  </div>
                  <div className="space-y-2">
                    {suggestions.map((sug) => {
                      const isBusy = adoptingId === sug.id
                      const isDone = Boolean(adoptedIds[sug.id])
                      return (
                        <div
                          key={sug.id}
                          className="flex flex-col gap-2.5 rounded-xl border border-primary/20 bg-primary/[0.04] px-3.5 py-3 sm:flex-row sm:items-center sm:justify-between"
                        >
                          <div className="space-y-0.5 min-w-0">
                            <div className="text-xs font-semibold text-foreground privacy-mask">
                              {sug.title}
                            </div>
                            <div className="text-[11px] text-muted-foreground leading-relaxed privacy-mask">
                              {sug.detail}
                            </div>
                          </div>
                          <Button
                            type="button"
                            size="sm"
                            variant={sug.actionType === 'INFO' ? 'outline' : 'default'}
                            disabled={loading || adoptingId !== null || isDone}
                            onClick={() => void handleAdopt(sug)}
                            className="h-8 shrink-0 rounded-full px-3.5 text-xs"
                          >
                            <Sparkles className="mr-1 h-3 w-3" />
                            {isDone ? '已采纳' : isBusy ? '应用中...' : privacyMode && sug.actionType === 'RAISE_HARD_FLOOR' ? '一键采纳建议' : sug.actionLabel}
                          </Button>
                        </div>
                      )
                    })}
                  </div>
                </div>
              )}
            </>
          )}
        </div>
      )}
    </Card>
  )
}
