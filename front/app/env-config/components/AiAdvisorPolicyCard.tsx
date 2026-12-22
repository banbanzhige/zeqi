'use client'

import { useEffect, useState } from 'react'
import Link from 'next/link'
import { AlertTriangle, Loader2, Sparkles } from 'lucide-react'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Switch } from '@/components/ui/switch'
import { InfoTip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'

type AdvisorPolicy = {
  autoEnabled: boolean
  autoGrades: string[]
  autoRule: 'GRADE' | 'SCORE'
  autoMinScore: number
  onlyUndelivered: boolean
  /** 0 表示不限，正整数表示自定义每日研判上限 */
  dailyLimit: number
  /** AI 深度研判并发数（1–32，默认 1） */
  concurrency: number
  todayAnalyzedCount: number
  todayQuotaUsed?: number
}

const DEFAULT_POLICY: AdvisorPolicy = {
  autoEnabled: false,
  autoGrades: ['S', 'A'],
  autoRule: 'GRADE',
  autoMinScore: 85,
  onlyUndelivered: true,
  dailyLimit: 10,
  concurrency: 2,
  todayAnalyzedCount: 0,
  todayQuotaUsed: 0,
}

const SOFT_WARN_DAILY_LIMIT = 50
const MAX_CONCURRENCY = 32
const SOFT_WARN_CONCURRENCY = 5
const CONCURRENCY_PRESETS = [1, 2, 4, 8] as const

function parseDailyLimit(raw: unknown, fallback: number): number {
  if (raw === 0 || raw === '0') return 0
  const n = Number(raw)
  if (!Number.isFinite(n)) return fallback
  const t = Math.trunc(n)
  if (t < 0) return fallback
  return t === 0 ? 0 : Math.min(1_000_000, t)
}

function parseConcurrency(raw: unknown, fallback: number): number {
  const n = Number(raw)
  if (!Number.isFinite(n)) return fallback
  return Math.max(1, Math.min(MAX_CONCURRENCY, Math.trunc(n)))
}

interface AiAdvisorPolicyCardProps {
  onOpenCollectionTab?: () => void
}

export default function AiAdvisorPolicyCard({ onOpenCollectionTab }: AiAdvisorPolicyCardProps = {}) {
  const [configured, setConfigured] = useState<boolean | null>(null)
  const [policy, setPolicy] = useState<AdvisorPolicy>(DEFAULT_POLICY)
  const [dailyDraft, setDailyDraft] = useState<string | null>(null)
  const [lastPositiveLimit, setLastPositiveLimit] = useState<number>(10)
  const [concurrencyDraft, setConcurrencyDraft] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)
  const [saving, setSaving] = useState(false)
  const [feedback, setFeedback] = useState<{ success: boolean; text: string } | null>(null)

  useEffect(() => {
    let cancelled = false
    const load = async () => {
      try {
        setLoading(true)
        const res = await fetch(`${API_BASE}/api/scoring/analysis/policy`, { cache: 'no-store' })
        if (!res.ok) throw new Error(`HTTP ${res.status}`)
        const data = await res.json()
        if (!cancelled && data?.policy) {
          setConfigured(Boolean(data.configured))
          const dailyLimit = parseDailyLimit(data.policy.dailyLimit, 10)
          const concurrency = parseConcurrency(data.policy.concurrency, 2)
          if (dailyLimit > 0) setLastPositiveLimit(dailyLimit)
          setPolicy({
            autoEnabled: Boolean(data.policy.autoEnabled),
            autoRule: data.policy.autoRule === 'SCORE' ? 'SCORE' : 'GRADE',
            autoMinScore: data.policy.autoMinScore ?? 85,
            autoGrades: Array.isArray(data.policy.autoGrades) && data.policy.autoGrades.length > 0
              ? data.policy.autoGrades
              : ['S', 'A'],
            onlyUndelivered: data.policy.onlyUndelivered !== false,
            dailyLimit,
            concurrency,
            todayAnalyzedCount: Number(data.policy.todayAnalyzedCount ?? 0),
            todayQuotaUsed: Number(data.policy.todayQuotaUsed ?? data.policy.todayAnalyzedCount ?? 0),
          })
        }
      } catch {
        if (!cancelled) {
          setFeedback({ success: false, text: '读取 AI 深度分析策略失败，请确认后端服务正常' })
        }
      } finally {
        if (!cancelled) setLoading(false)
      }
    }
    void load()
    return () => {
      cancelled = true
    }
  }, [])

  const savePolicy = async (patch: Partial<AdvisorPolicy>) => {
    const next: AdvisorPolicy = { ...policy, ...patch }
    if (next.dailyLimit > 0) setLastPositiveLimit(next.dailyLimit)
    setPolicy(next)
    setSaving(true)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/boss/advisor/policy`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          autoEnabled: next.autoEnabled,
          autoGrades: next.autoGrades,
          autoRule: next.autoRule,
          autoMinScore: next.autoMinScore,
          onlyUndelivered: next.onlyUndelivered,
          dailyLimit: next.dailyLimit,
          concurrency: next.concurrency,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data?.success) {
        if (data.policy) {
          const savedLimit = parseDailyLimit(data.policy.dailyLimit, next.dailyLimit)
          const savedConcurrency = parseConcurrency(data.policy.concurrency, next.concurrency)
          if (savedLimit > 0) setLastPositiveLimit(savedLimit)
          setPolicy((prev) => ({
            ...prev,
            autoEnabled: Boolean(data.policy.autoEnabled),
            autoRule: data.policy.autoRule === 'SCORE' ? 'SCORE' : 'GRADE',
            autoMinScore: data.policy.autoMinScore ?? 85,
            autoGrades: Array.isArray(data.policy.autoGrades) ? data.policy.autoGrades : next.autoGrades,
            onlyUndelivered: data.policy.onlyUndelivered !== false,
            dailyLimit: savedLimit,
            concurrency: savedConcurrency,
            todayAnalyzedCount: Number(data.policy.todayAnalyzedCount ?? prev.todayAnalyzedCount),
            todayQuotaUsed: Number(data.policy.todayQuotaUsed ?? prev.todayQuotaUsed ?? 0),
          }))
        }
        setFeedback({ success: true, text: data.message || '已保存全局 AI 深度分析策略' })
      } else {
        setPolicy(policy)
        setFeedback({ success: false, text: data.message || '保存 AI 深度分析策略失败' })
      }
    } catch {
      setPolicy(policy)
      setFeedback({ success: false, text: '保存 AI 深度分析策略失败，请检查后端连接' })
    } finally {
      setSaving(false)
    }
  }

  const gradesValue = policy.autoGrades.join(',')
  const isUnlimitedDaily = policy.dailyLimit === 0
  const isHighDaily = isUnlimitedDaily || policy.dailyLimit > SOFT_WARN_DAILY_LIMIT
  const isHighConcurrency = policy.concurrency > SOFT_WARN_CONCURRENCY

  return (
    <Card className="animate-in fade-in slide-in-from-bottom-4 duration-300">
      <CardHeader className="pb-3">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="min-w-0 flex-1 space-y-1">
            <CardTitle className="flex flex-wrap items-center gap-2 text-base">
              <Sparkles className="h-4 w-4 text-violet-600 dark:text-violet-400 shrink-0" />
              <span>AI 深度分析策略</span>
              <span className="rounded-full bg-violet-500/12 text-violet-700 dark:text-violet-300 px-2 py-0.5 text-[11px] font-medium">
                全平台共享 · 即改即存
              </span>
              <InfoTip
                maxWidth={360}
                content="采到符合条件的新岗位后，可自动调用大模型做深度评估（10 维雷达、暗坑与专属开场白）；下方「同时分析岗位数」决定大模型并发速度，手动批量分析与自动分析都会按此速度运行。"
              />
            </CardTitle>
            <p className="text-xs leading-relaxed text-muted-foreground">
              开启后，采到符合条件的新岗位会自动调用大模型做深度分析；下方「同时分析岗位数」对自动与手动分析都生效。
            </p>
          </div>

          <div className="flex items-center gap-2.5 shrink-0">
            {saving && <Loader2 className="h-3.5 w-3.5 animate-spin text-violet-600" />}
            <span className={`text-xs font-medium ${policy.autoEnabled ? 'text-violet-700 dark:text-violet-300' : 'text-muted-foreground'}`}>
              {policy.autoEnabled ? '新岗自动分析已开启' : '新岗自动分析已关闭'}
            </span>
            <Switch
              checked={policy.autoEnabled}
              disabled={loading || saving || configured === null || (!configured && !policy.autoEnabled)}
              onCheckedChange={(checked) => void savePolicy({ autoEnabled: checked })}
              aria-label="采到新岗自动 AI 分析开关"
            />
          </div>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {configured === false && <p className="text-xs text-muted-foreground">尚未配置模型，自动分析不会运行。规则筛选和新岗提醒仍可正常使用。</p>}

        {/* 分区 1：新岗自动分析规则（开启右上角开关后对新采集岗位生效） */}
        <div
          className={`space-y-3 rounded-xl border border-border/75 bg-muted/20 p-3.5 transition-opacity ${
            policy.autoEnabled ? '' : 'opacity-70'
          }`}
        >
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="text-xs font-semibold text-foreground">新岗自动分析规则</span>
            <span className="text-[11px] text-muted-foreground">
              {policy.autoEnabled ? '已生效 · 仅对新采集到的岗位自动触发' : '开启右上角「新岗自动分析」后生效'}
            </span>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            <div className="space-y-1.5">
              <div className="flex items-center gap-1.5">
                <Label htmlFor="advisorAutoGrades" className="text-xs font-medium">
                  哪些新岗自动分析
                </Label>
                <InfoTip content="只处理新发现且符合所选条件的岗位，开启时不会补扫历史岗位。" />
              </div>
              <Select
                id="advisorAutoGrades"
                value={policy.autoRule === 'SCORE' ? 'SCORE' : gradesValue}
                disabled={loading || saving}
                onChange={(e) =>
                  void savePolicy(e.target.value === 'SCORE' ? { autoRule: 'SCORE' } : {
                    autoRule: 'GRADE',
                    autoGrades: e.target.value
                      .split(',')
                      .map((s) => s.trim())
                      .filter(Boolean),
                  })
                }
                className="h-9 text-xs"
              >
                <option value="S,A">命中规则 S / A 级（推荐）</option>
                <option value="S">仅命中规则 S 级（极省额度）</option>
                <option value="S,A,B">命中规则 S / A / B 级</option>
                <option value="SCORE">按规则分数筛选</option>
              </Select>
              {policy.autoRule === 'SCORE' && <label className="flex items-center gap-2 text-xs">规则分至少
                <Input key={policy.autoMinScore} className="h-8 w-20" type="number" min={0} max={100} step={1} required
                  defaultValue={policy.autoMinScore} disabled={loading || saving}
                  onKeyDown={e => { if (e.key === 'Enter') e.currentTarget.blur() }}
                  onBlur={e => {
                    if (!e.target.validity.valid) { e.target.value = String(policy.autoMinScore); return }
                    if (e.target.valueAsNumber !== policy.autoMinScore) void savePolicy({ autoMinScore: e.target.valueAsNumber })
                  }} />分
              </label>}
            </div>

            <div className="space-y-1.5">
              <div className="flex items-center gap-1.5">
                <Label className="text-xs font-medium">跳过已投递岗位</Label>
                <InfoTip content="开启后跳过已投递或已沟通的岗位，把 AI 额度集中在待决策机会上。" />
              </div>
              <div className="flex h-9 items-center justify-between rounded-xl border border-slate-200/80 dark:border-white/10 bg-background/80 px-3">
                <span className="text-xs text-muted-foreground">
                  {policy.onlyUndelivered ? '仅自动分析未投递岗位' : '包含已投递岗位'}
                </span>
                <Switch
                  size="sm"
                  checked={policy.onlyUndelivered}
                  disabled={loading || saving}
                  onCheckedChange={(checked) => void savePolicy({ onlyUndelivered: checked })}
                  aria-label="跳过已投递岗位"
                />
              </div>
            </div>

            <div className="space-y-1.5 md:col-span-2">
              <div className="flex items-center gap-1.5">
                <Label htmlFor="advisorDailyLimit" className="text-xs font-medium">
                  每天最多 AI 分析多少岗（默认 10 岗 · 自动与手动共享计数）
                </Label>
                <InfoTip content="留作日常 Token 成本防线，支持输入任意正整数（如 50 / 200）或设为「不限」；今日已用额度实时展示在右侧。" />
              </div>
              <div className="flex flex-wrap items-center gap-2">
                <button
                  type="button"
                  disabled={loading || saving}
                  onClick={() => {
                    setDailyDraft(null)
                    const nextLimit = isUnlimitedDaily ? Math.max(1, lastPositiveLimit || 10) : 0
                    void savePolicy({ dailyLimit: nextLimit })
                  }}
                  className={`h-9 rounded-xl border px-3 text-xs font-medium transition-colors shrink-0 ${
                    isUnlimitedDaily
                      ? 'border-amber-500/60 bg-amber-500/15 text-amber-800 dark:text-amber-200'
                      : 'border-slate-200/80 dark:border-white/10 bg-background text-muted-foreground hover:text-foreground'
                  }`}
                >
                  {isUnlimitedDaily ? '当前：不限（点此恢复限额）' : '设为不限'}
                </button>
                {!isUnlimitedDaily && (
                  <Input
                    id="advisorDailyLimit"
                    type="number"
                    min={1}
                    value={dailyDraft ?? policy.dailyLimit}
                    disabled={loading || saving}
                    onChange={(e) => {
                      setDailyDraft(e.target.value)
                      const raw = Number(e.target.value)
                      if (Number.isFinite(raw) && raw >= 1) {
                        setPolicy((prev) => ({ ...prev, dailyLimit: Math.min(1_000_000, Math.trunc(raw)) }))
                      }
                    }}
                    onBlur={() => {
                      const parsed = dailyDraft !== null ? Number(dailyDraft) : policy.dailyLimit
                      setDailyDraft(null)
                      const nextLimit = Number.isFinite(parsed) && parsed >= 1
                        ? Math.min(1_000_000, Math.trunc(parsed))
                        : 10
                      void savePolicy({ dailyLimit: nextLimit })
                    }}
                    className="h-9 w-24 text-center text-xs tabular-nums"
                  />
                )}
                <span className="text-xs text-muted-foreground tabular-nums">
                  今日已用 <strong className="text-foreground">{policy.todayQuotaUsed ?? policy.todayAnalyzedCount}</strong> / {isUnlimitedDaily ? '不限' : `${policy.dailyLimit} 岗`}
                </span>
              </div>
            </div>
          </div>
        </div>

        {/* 分区 2：大模型同时分析岗位数（手动与自动均始终生效，明确区别于多平台采集并发） */}
        <div className="space-y-2 rounded-xl border border-violet-500/20 bg-violet-500/[0.03] p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-1.5">
              <Label htmlFor="advisorConcurrency" className="text-xs font-semibold text-foreground">
                同时让 AI 分析几个岗位（默认 2，可调 1–{MAX_CONCURRENCY}）
              </Label>
              <InfoTip content="控制同时发往大模型 API 的并行请求数（手动批量分析与自动分析均生效）。同公司联网背调会自动去重合并；过高可能触发 API 429 限流。" />
            </div>
            <span className="rounded-full bg-violet-500/10 px-2 py-0.5 text-[10.5px] font-medium text-violet-700 dark:text-violet-300">
              自动与手动分析通用
            </span>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex flex-wrap items-center gap-2">
              <Input
                id="advisorConcurrency"
                type="number"
                min={1}
                max={MAX_CONCURRENCY}
                value={concurrencyDraft ?? policy.concurrency}
                disabled={loading || saving}
                onChange={(e) => {
                  setConcurrencyDraft(e.target.value)
                  const raw = Number(e.target.value)
                  if (Number.isFinite(raw) && raw >= 1) {
                    setPolicy((prev) => ({ ...prev, concurrency: parseConcurrency(raw, 2) }))
                  }
                }}
                onBlur={() => {
                  const parsed = concurrencyDraft !== null ? Number(concurrencyDraft) : policy.concurrency
                  setConcurrencyDraft(null)
                  void savePolicy({ concurrency: parseConcurrency(parsed, 2) })
                }}
                className="h-9 w-20 text-center text-xs tabular-nums"
              />
              <div className="flex items-center gap-1">
                {CONCURRENCY_PRESETS.map((n) => (
                  <button
                    key={n}
                    type="button"
                    disabled={loading || saving}
                    onClick={() => {
                      setConcurrencyDraft(null)
                      void savePolicy({ concurrency: n })
                    }}
                    className={`h-8 rounded-lg border px-2.5 text-[11px] font-medium tabular-nums transition-colors ${
                      policy.concurrency === n
                        ? 'border-violet-500/60 bg-violet-500/12 text-violet-700 dark:text-violet-300'
                        : 'border-slate-200/80 dark:border-white/10 bg-background text-muted-foreground hover:text-foreground'
                    }`}
                  >
                    {n} 岗并行
                  </button>
                ))}
              </div>
            </div>

            <div className="text-[11px] text-muted-foreground">
              仅控制大模型调用并发；多平台同时采岗请去{' '}
              {onOpenCollectionTab ? (
                <button
                  type="button"
                  onClick={onOpenCollectionTab}
                  className="font-medium text-primary hover:underline"
                >
                  采集与安全 →
                </button>
              ) : (
                <Link href="/env-config?tab=collection" className="font-medium text-primary hover:underline">
                  采集与安全 →
                </Link>
              )}
            </div>
          </div>
        </div>

        {(isHighDaily || isHighConcurrency) && (
          <div className="flex items-start gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-[11.5px] leading-5 text-amber-900 dark:text-amber-200">
            <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5 text-amber-600 dark:text-amber-400" />
            <div className="space-y-0.5">
              {isHighDaily && (
                <p>
                  {isUnlimitedDaily
                    ? '当前每日 AI 研判额度已设为「不限」：单日大量扫描新岗时会持续调用所配大模型并消耗对应 Token / 联网费用，请留意个人账单。'
                    : `当前每日 AI 研判上限（${policy.dailyLimit} 岗）高于日常推荐阈值（${SOFT_WARN_DAILY_LIMIT} 岗），批量研判将消耗较多 Token，请留意 API 余额。`}
                </p>
              )}
              {isHighConcurrency && (
                <p>
                  当前并发数较高（{policy.concurrency} 并发，建议 ≤ {SOFT_WARN_CONCURRENCY}）：若上游 API 速率受限可能出现 429 报错并增加本机资源占用；同公司联网背调已自动合并去重。
                </p>
              )}
            </div>
          </div>
        )}

        {feedback && (
          <div
            className={`rounded-xl border px-3 py-2 text-xs flex items-center justify-between gap-2 ${
              feedback.success
                ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
                : 'border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300'
            }`}
          >
            <span>{feedback.text}</span>
            <button
              type="button"
              onClick={() => setFeedback(null)}
              className="opacity-70 hover:opacity-100 shrink-0"
            >
              ×
            </button>
          </div>
        )}
      </CardContent>
    </Card>
  )
}
