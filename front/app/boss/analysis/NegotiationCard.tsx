"use client"

import { useCallback, useEffect, useRef, useState } from "react"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Select } from "@/components/ui/select"
import { usePrivacy } from "@/app/components/PrivacyProvider"
import { useAiActionConfirm } from "@/app/components/useAiActionConfirm"
import { API_BASE } from "@/lib/api"
import { type PlatformId } from "@/lib/platforms"
import type { MarketSalaryBenchmark } from "./AiDeepReportPanel"
import {
  Check,
  Clock,
  Copy,
  Loader2,
  Save,
  ShieldAlert,
  SlidersHorizontal,
  Sparkles,
  TrendingUp,
  Wallet,
} from "lucide-react"

const WORK_SCHEDULES = [
  { value: "", label: "未确认（测算参考 965）" },
  { value: "965", label: "双休 965（约 40h/周）" },
  { value: "FLEXIBLE", label: "弹性双休（约 42h/周）" },
  { value: "995", label: "双休加班 995（约 52.5h/周）" },
  { value: "BIG_SMALL", label: "大小周（约 52h/周）" },
  { value: "996", label: "单休 / 996（约 63h/周）" },
] as const

const EDITABLE_FACTS = ["monthlySalaryK", "salaryMonths", "annualBonusK", "workSchedule", "commuteMinutesOneWay", "probationDiscountPct"] as const
type EditableFact = (typeof EDITABLE_FACTS)[number]
type FactsDraft = Record<EditableFact, string>
type ConfirmedFacts = Partial<Record<EditableFact, number | string | null>>

function draftFromConfirmed(facts?: ConfirmedFacts | null): FactsDraft {
  return {
    monthlySalaryK: String(facts?.monthlySalaryK ?? ""),
    salaryMonths: String(facts?.salaryMonths ?? ""),
    annualBonusK: String(facts?.annualBonusK ?? ""),
    workSchedule: String(facts?.workSchedule ?? ""),
    commuteMinutesOneWay: String(facts?.commuteMinutesOneWay ?? ""),
    probationDiscountPct: String(facts?.probationDiscountPct ?? ""),
  }
}

export type AiNegotiationAdvice = {
  suggestedQuoteRange?: string
  bottomLine?: string
  alternativeTerms: string[]
  riskChecklist: string[]
  scriptSummary?: string
  generatedAt?: string
  modelUsed?: string
}

export type NegotiationCardData = {
  platform: string
  jobId: number
  jobKey: string
  companyName?: string
  jobName?: string
  listedSalary?: string
  compensationSource: "FIRST_HAND" | "LISTED_ESTIMATE" | string
  confirmedFacts?: ConfirmedFacts | null
  marketBenchmark?: MarketSalaryBenchmark | null
  marketPositionLabel?: string
  monthlySalaryK?: number | null
  salaryMonths?: number | null
  annualBonusK?: number | null
  probationDiscountPct?: number | null
  probationMonths?: number | null
  annualCashLowWan?: number | null
  annualCashMidWan?: number | null
  annualCashHighWan?: number | null
  workSchedule?: string | null
  workScheduleLabel?: string
  weeklyWorkHours?: number | null
  commuteMinutesOneWay?: number | null
  effectiveWeeklyHours?: number | null
  effectiveHourlyWageYuan?: number | null
  workOnlyHourlyWageYuan?: number | null
  negotiationTips: string[]
  aiNegotiationAnchor?: string | null
  aiAdvice?: AiNegotiationAdvice | null
  aiConfigured: boolean
}

export default function NegotiationCard({
  platform = "boss",
  jobId,
  trackId,
  refreshKey = 0,
  onFactsSaved,
}: {
  platform?: PlatformId
  jobId: number
  trackId?: number | null
  refreshKey?: number
  onFactsSaved?: () => void
}) {
  const { privacyMode } = usePrivacy()
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()
  const [loading, setLoading] = useState(true)
  const scope = `${platform}:${jobId}:${trackId ?? "default"}`
  const [cardResult, setCardResult] = useState<{ scope: string; card: NegotiationCardData } | null>(null)
  const card = cardResult?.scope === scope ? cardResult.card : null
  const [aiAdvice, setAiAdvice] = useState<AiNegotiationAdvice | null>(null)
  const [generatingAi, setGeneratingAi] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [copied, setCopied] = useState(false)
  const cardRequest = useRef(0)
  const adviceRequest = useRef(0)
  const activeScopeRef = useRef<string | null>(scope)

  // 就地编辑实聊薪资与作息（实时重算有效时薪）
  const [draft, setDraft] = useState<{ initial: FactsDraft; values: FactsDraft } | null>(null)
  const [savingFacts, setSavingFacts] = useState(false)
  const setFact = (key: EditableFact, value: string) => {
    setDraft((current) => current && { ...current, values: { ...current.values, [key]: value } })
  }

  const loadCard = useCallback(async () => {
    const seq = ++cardRequest.current
    adviceRequest.current++
    setAiAdvice(null)
    setGeneratingAi(false)
    try {
      setLoading(true)
      setError(null)
      const q = trackId ? `?trackId=${trackId}` : ""
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${jobId}/negotiation${q}`, { cache: "no-store" })
      const data = await res.json().catch(() => ({}))
      if (seq !== cardRequest.current) return
      if (!res.ok || !data.success || !data.card) {
        setError(data.message || "计算谈薪参考失败")
        return
      }
      setCardResult({ scope, card: data.card })
    } catch {
      if (seq === cardRequest.current) setError("加载谈薪参考失败，请检查后端连接")
    } finally {
      if (seq === cardRequest.current) setLoading(false)
    }
  }, [platform, jobId, trackId, scope])

  useEffect(() => {
    setCardResult(null)
    setDraft(null)
  }, [platform, jobId])

  useEffect(() => {
    activeScopeRef.current = scope
    void loadCard()
    return () => {
      activeScopeRef.current = null
      cardRequest.current++
      adviceRequest.current++
    }
  }, [loadCard, refreshKey, scope])

  const handleSaveInlineFacts = async () => {
    if (savingFacts || !draft) return
    const facts: Record<string, unknown> = {}
    for (const key of EDITABLE_FACTS) {
      const value = draft.values[key].trim()
      if (value && value !== draft.initial[key]) facts[key] = key === "workSchedule" ? value : Number(value)
    }
    if (Object.keys(facts).length === 0) {
      setError("请填写或修改至少一项已核实条件")
      return
    }
    try {
      setSavingFacts(true)
      setError(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${jobId}/intel`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          sourceType: "OFFER_TERMS",
          title: "实聊薪资与作息参数",
          content: "",
          structuredFacts: facts,
          triggerReeval: false,
          trackId: trackId ?? undefined,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setError(data.message || "保存实聊条件失败")
        return
      }
      setDraft(null)
      if (activeScopeRef.current === scope) await loadCard()
      if (activeScopeRef.current !== null) onFactsSaved?.()
    } catch {
      setError("保存实聊条件请求失败")
    } finally {
      setSavingFacts(false)
    }
  }

  const handleGenerateAi = async () => {
    if (generatingAi || loading || savingFacts) return
    const seq = ++adviceRequest.current
    try {
      setGeneratingAi(true)
      setError(null)
      const q = trackId ? `?trackId=${trackId}` : ""
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${jobId}/negotiation/ai-advice${q}`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (seq !== adviceRequest.current) return
      if (!res.ok || !data.success || !data.advice) {
        setError(data.message || "生成 AI 谈薪策略失败")
        return
      }
      setAiAdvice(data.advice)
    } catch {
      if (seq === adviceRequest.current) setError("请求 AI 谈薪策略失败")
    } finally {
      if (seq === adviceRequest.current) setGeneratingAi(false)
    }
  }

  const copyScript = async (text: string) => {
    try {
      await navigator.clipboard.writeText(text)
      setCopied(true)
      setTimeout(() => setCopied(false), 1800)
    } catch {}
  }

  if (loading && !card) {
    return (
      <div className="py-10 text-center text-xs text-muted-foreground flex items-center justify-center gap-2">
        <Loader2 className="h-3.5 w-3.5 animate-spin" />
        正在测算市场分位与有效时薪...
      </div>
    )
  }

  if (!card) {
    return (
      <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-4 text-xs text-rose-700 dark:text-rose-300">
        {error || "暂无法计算该岗位的谈薪参考"}
      </div>
    )
  }

  const isFirstHand = card.compensationSource === "FIRST_HAND"
  const hasSalaryEstimate = card.monthlySalaryK != null && card.monthlySalaryK > 0
  const bm = card.marketBenchmark

  return (
    <div className="space-y-4 text-xs">
      {/* 口径标识 + 就地修改实聊条件入口 */}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2">
          <span
            className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-0.5 text-[11px] font-medium ${
              isFirstHand
                ? "bg-emerald-500/12 text-emerald-700 dark:text-emerald-300"
                : hasSalaryEstimate
                ? "bg-slate-100 dark:bg-white/10 text-muted-foreground"
                : "bg-amber-500/12 text-amber-800 dark:text-amber-300"
            }`}
          >
            <span
              className={`h-1.5 w-1.5 rounded-full ${
                isFirstHand ? "bg-emerald-500" : hasSalaryEstimate ? "bg-slate-400" : "bg-amber-500"
              }`}
            />
            {isFirstHand
              ? "基于实聊条件测算"
              : hasSalaryEstimate
              ? "基于挂牌薪资估算（0-Key）"
              : "薪资未知（待核实后测算）"}
          </span>
          <span className="text-[11px] text-muted-foreground">{card.workScheduleLabel}</span>
        </div>

        <button
          type="button"
          onClick={() => {
            const initial = draftFromConfirmed(card.confirmedFacts)
            setDraft(draft ? null : { initial, values: initial })
            setError(null)
          }}
          className={`inline-flex items-center gap-1 rounded-lg border px-2.5 py-1 text-[11px] font-medium transition-colors ${
            draft || !isFirstHand
              ? "border-primary/35 bg-primary/[0.06] text-primary hover:bg-primary/12"
              : "border-slate-200 dark:border-white/12 text-muted-foreground hover:text-foreground"
          }`}
        >
          <SlidersHorizontal className="h-3 w-3" />
          {draft ? "收起实聊参数" : isFirstHand ? "调整实聊条件" : "填写实聊薪资与作息"}
        </button>
      </div>

      {/* 就地快速填写实聊条件条 */}
      {draft && (
        <form onSubmit={(e) => { e.preventDefault(); void handleSaveInlineFacts() }} className="rounded-xl border border-primary/20 bg-slate-50/70 dark:bg-white/[0.025] p-3.5 space-y-3">
          <fieldset disabled={savingFacts} className="grid grid-cols-2 sm:grid-cols-3 gap-2.5">
            <div className="space-y-1">
              <label className="text-[11px] text-muted-foreground block">实聊月薪 (K)</label>
              <Input
                type="number"
                step="0.1"
                min={0.1}
                max={500}
                aria-label="实聊月薪 (K)"
                value={draft.values.monthlySalaryK}
                onChange={(e) => setFact("monthlySalaryK", e.target.value)}
                placeholder={card.monthlySalaryK != null ? `估算 ${card.monthlySalaryK}` : "如 15"}
                className={`h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] ${privacyMode ? "privacy-mask-strong" : ""}`}
              />
            </div>
            <div className="space-y-1">
              <label className="text-[11px] text-muted-foreground block">发放月数</label>
              <Input
                type="number"
                step="0.1"
                min={1}
                max={36}
                aria-label="发放月数"
                value={draft.values.salaryMonths}
                onChange={(e) => setFact("salaryMonths", e.target.value)}
                placeholder={card.salaryMonths != null ? `测算 ${card.salaryMonths}` : "如 13"}
                className="h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] privacy-mask-strong"
              />
            </div>
            <div className="space-y-1">
              <label className="text-[11px] text-muted-foreground block">额外年终/补贴 (K)</label>
              <Input
                type="number"
                step="0.1"
                min={0}
                max={2000}
                aria-label="额外年终或补贴 (K)"
                value={draft.values.annualBonusK}
                onChange={(e) => setFact("annualBonusK", e.target.value)}
                placeholder="如 10"
                className={`h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] ${privacyMode ? "privacy-mask-strong" : ""}`}
              />
            </div>
            <div className="space-y-1">
              <label className="text-[11px] text-muted-foreground block">实际作息</label>
              <Select
                aria-label="实际作息"
                value={draft.values.workSchedule}
                onChange={(e) => setFact("workSchedule", e.target.value)}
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
                aria-label="单程通勤 (分钟)"
                value={draft.values.commuteMinutesOneWay}
                onChange={(e) => setFact("commuteMinutesOneWay", e.target.value)}
                placeholder="如 35"
                className="h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] privacy-mask"
              />
            </div>
            <div className="space-y-1">
              <label className="text-[11px] text-muted-foreground block">试用期比例 (%)</label>
              <Input
                type="number"
                min={50}
                max={100}
                aria-label="试用期比例 (%)"
                value={draft.values.probationDiscountPct}
                onChange={(e) => setFact("probationDiscountPct", e.target.value)}
                placeholder="100 或 80"
                className="h-8 text-xs tabular-nums bg-white dark:bg-[#171d29] privacy-mask-strong"
              />
            </div>
          </fieldset>
          <div className="flex items-center justify-end gap-2">
            <Button type="button" size="sm" variant="outline" disabled={savingFacts} onClick={() => setDraft(null)} className="h-8 px-3 text-xs">
              取消
            </Button>
            <Button
              type="submit"
              size="sm"
              disabled={savingFacts}
              className="h-8 px-3 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
            >
              {savingFacts ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
              保存并重算时薪
            </Button>
          </div>
        </form>
      )}

      {/* 3 核心量化 KPI 卡 */}
      <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
        <div className="rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-[#171d29] p-3.5 space-y-1">
          <div className="flex items-center gap-1.5 text-[11px] text-muted-foreground">
            <Wallet className="h-3.5 w-3.5 text-primary" />
            预期现金年包
          </div>
          <div className={`text-lg font-bold tabular-nums text-foreground ${privacyMode ? "privacy-mask-strong" : ""}`}>
            {card.annualCashMidWan != null ? `${card.annualCashMidWan.toFixed(1)} 万` : "-"}
          </div>
          <div className={`text-[11px] text-muted-foreground tabular-nums ${privacyMode ? "privacy-mask-strong" : ""}`}>
            {card.monthlySalaryK != null
              ? `${card.monthlySalaryK}K × ${card.salaryMonths ?? 12}薪 · 保守 ${card.annualCashLowWan?.toFixed(1) ?? "-"}万`
              : "挂牌薪资暂未解析"}
          </div>
        </div>

        <div className="rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-[#171d29] p-3.5 space-y-1">
          <div className="flex items-center gap-1.5 text-[11px] text-muted-foreground">
            <Clock className="h-3.5 w-3.5 text-primary" />
            折算真实有效时薪
          </div>
          <div className={`text-lg font-bold tabular-nums text-primary ${privacyMode ? "privacy-mask-strong" : ""}`}>
            {card.effectiveHourlyWageYuan != null ? `¥${Math.round(card.effectiveHourlyWageYuan)} / 时` : "-"}
          </div>
          <div className={`text-[11px] text-muted-foreground tabular-nums ${privacyMode ? "privacy-mask-strong" : ""}`}>
            {card.effectiveWeeklyHours != null
              ? `周投入 ${card.effectiveWeeklyHours}h（纯在岗 ¥${Math.round(card.workOnlyHourlyWageYuan ?? 0)}/时）`
              : "-"}
          </div>
        </div>

        <div className="rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-[#171d29] p-3.5 space-y-1">
          <div className="flex items-center gap-1.5 text-[11px] text-muted-foreground">
            <TrendingUp className="h-3.5 w-3.5 text-primary" />
            市场薪资分位
          </div>
          <div className="text-[13px] font-semibold text-foreground leading-snug privacy-mask">
            {card.marketPositionLabel || "样本积累中"}
          </div>
          <div className={`text-[11px] text-muted-foreground tabular-nums ${privacyMode ? "privacy-mask" : ""}`}>
            {bm && bm.p50K != null
              ? `${bm.scopeLabel ?? "在招样本"} · P25 ${bm.p25K ?? "-"}K · P50 ${bm.p50K}K · P75 ${bm.p75K ?? "-"}K（${bm.sampleCount ?? 0} 条）`
              : "同类岗位样本不足"}
          </div>
        </div>
      </div>

      {/* 0-Key 议价提醒与风险锚点 */}
      {card.negotiationTips.length > 0 && (
        <div className="rounded-xl border border-slate-200/85 dark:border-white/10 bg-slate-50/55 dark:bg-white/[0.02] p-3.5 space-y-2">
          <div className="font-semibold text-foreground">本地议价与隐性成本提示</div>
          <ul className={`space-y-1.5 text-[11.5px] leading-5 text-foreground/90 ${privacyMode ? "privacy-mask" : ""}`}>
            {card.negotiationTips.map((tip, idx) => (
              <li key={idx} className="flex items-start gap-2">
                <span className="mt-1.5 h-1.5 w-1.5 rounded-full bg-primary shrink-0" />
                <span>{tip}</span>
              </li>
            ))}
          </ul>
        </div>
      )}

      {error && (
        <div className="rounded-lg border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300">
          {error}
        </div>
      )}

      {/* 可选 AI 谈薪策略与避坑话术 */}
      <div className="rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-[#171d29] p-4 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <div className="font-semibold text-foreground flex items-center gap-1.5">
              <Sparkles className="h-3.5 w-3.5 text-primary" />
              AI 谈薪策略与入职避坑清单
            </div>
            <div className="text-[11px] text-muted-foreground mt-0.5">
              基于已采集岗位的薪资分位、有效时薪和一手情报生成
            </div>
          </div>
          <Button
            type="button"
            size="sm"
            variant={aiAdvice ? "outline" : "default"}
            disabled={generatingAi || loading || savingFacts || !card.aiConfigured}
            onClick={() =>
              confirmAiAction({
                title: aiAdvice ? "确认重新生成 AI 谈薪策略？" : "确认生成 AI 谈薪策略？",
                description: "将基于本地市场薪资分位、有效时薪与已录入情报，调用大模型生成报价区间、替代条款与谈薪话术。",
                confirmLabel: aiAdvice ? "确认重新生成" : "确认生成",
                onConfirm: () => void handleGenerateAi(),
              })
            }
            className={`h-8 px-3 text-xs ${
              aiAdvice ? "" : "bg-primary hover:bg-primary/90 text-primary-foreground"
            }`}
          >
            {generatingAi ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <Sparkles className="mr-1 h-3.5 w-3.5" />}
            {!card.aiConfigured ? "需先配置 AI 模型" : aiAdvice ? "重新生成策略" : "生成谈薪策略"}
          </Button>
        </div>

        {!aiAdvice && card.aiNegotiationAnchor && (
          <div className={`rounded-lg bg-slate-50 dark:bg-white/[0.03] px-3 py-2 text-[11.5px] leading-5 text-foreground/90 ${privacyMode ? "privacy-mask" : ""}`}>
            <span className="font-medium text-foreground">AI 深度报告首轮锚点：</span>
            {card.aiNegotiationAnchor}
          </div>
        )}

        {aiAdvice && (
          <div className={`space-y-3 pt-1 ${privacyMode ? "privacy-mask" : ""}`}>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
              <div className="rounded-lg border border-emerald-500/25 bg-emerald-500/[0.05] p-3 space-y-1">
                <div className="text-[11px] font-semibold text-emerald-700 dark:text-emerald-300">建议报价区间</div>
                <div className="text-xs leading-5 text-foreground">{aiAdvice.suggestedQuoteRange || "-"}</div>
              </div>
              <div className="rounded-lg border border-amber-500/25 bg-amber-500/[0.05] p-3 space-y-1">
                <div className="text-[11px] font-semibold text-amber-800 dark:text-amber-300">底线与放弃触发点</div>
                <div className="text-xs leading-5 text-foreground">{aiAdvice.bottomLine || "-"}</div>
              </div>
            </div>

            {aiAdvice.alternativeTerms.length > 0 && (
              <div className="space-y-1.5">
                <div className="font-medium text-foreground">可争取的替代条款</div>
                <div className="flex flex-wrap gap-1.5">
                  {aiAdvice.alternativeTerms.map((term, i) => (
                    <span key={i} className="rounded-md bg-primary/10 text-primary px-2 py-1 text-[11px]">
                      {term}
                    </span>
                  ))}
                </div>
              </div>
            )}

            {aiAdvice.riskChecklist.length > 0 && (
              <div className="space-y-1.5">
                <div className="font-medium text-foreground flex items-center gap-1">
                  <ShieldAlert className="h-3.5 w-3.5 text-amber-600" />
                  签字前必核检查项
                </div>
                <ul className="space-y-1 text-[11.5px] text-foreground/90">
                  {aiAdvice.riskChecklist.map((item, i) => (
                    <li key={i} className="flex items-start gap-1.5">
                      <span className="text-amber-600 font-bold">·</span>
                      <span>{item}</span>
                    </li>
                  ))}
                </ul>
              </div>
            )}

            {aiAdvice.scriptSummary && (
              <div className="rounded-lg border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.03] p-3 space-y-1.5">
                <div className="flex items-center justify-between gap-2">
                  <span className="font-medium text-foreground">参考谈薪话术</span>
                  <button
                    type="button"
                    onClick={() => void copyScript(aiAdvice.scriptSummary || "")}
                    className="inline-flex items-center gap-1 text-[11px] text-primary hover:underline"
                  >
                    {copied ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                    {copied ? "已复制" : "复制话术"}
                  </button>
                </div>
                <p className="text-[11.5px] leading-5 text-foreground/90 whitespace-pre-wrap">{aiAdvice.scriptSummary}</p>
              </div>
            )}
          </div>
        )}
      </div>
      {aiConfirmDialog}
    </div>
  )
}
