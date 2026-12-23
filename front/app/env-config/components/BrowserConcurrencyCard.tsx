'use client'

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Layers, Loader2, RefreshCw } from 'lucide-react'
import { useQueueCenter } from '@/app/components/SingleDeliverProvider'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { InfoTip } from '@/components/ui/tooltip'
import { QUEUE_API, queueRequest } from '@/lib/queue-center'

type CapacityState = {
  capacityMode: 'ALL' | 'AUTO' | 'CUSTOM'
  configuredCapacity: number
  browserCapacity: number
  browserUsed: number
}

const CUSTOM_COUNTS = [2, 3, 4, 5, 6] as const

function parseCapacityState(
  coordinator?: Partial<CapacityState> | null
): CapacityState | null {
  if (!coordinator) return null
  const browserCapacity = Number(coordinator.browserCapacity)
  const browserUsed = Number(coordinator.browserUsed)
  if (!Number.isFinite(browserCapacity) || !Number.isFinite(browserUsed)) {
    return null
  }
  const mode = coordinator.capacityMode
  const configuredRaw = Number(coordinator.configuredCapacity)
  return {
    capacityMode: mode === 'AUTO' || mode === 'CUSTOM' || mode === 'ALL' ? mode : 'ALL',
    configuredCapacity: Number.isFinite(configuredRaw) ? configuredRaw : browserCapacity,
    browserCapacity,
    browserUsed,
  }
}

export default function BrowserConcurrencyCard() {
  const { snapshot, offline, refresh } = useQueueCenter()
  const coordinator = snapshot?.coordinator
  const liveState = useMemo<CapacityState | null>(
    () => (offline ? null : parseCapacityState(coordinator)),
    [
      offline,
      coordinator?.capacityMode,
      coordinator?.configuredCapacity,
      coordinator?.browserCapacity,
      coordinator?.browserUsed,
    ]
  )

  const [fallbackState, setFallbackState] = useState<CapacityState | null>(null)
  const [fallbackLoading, setFallbackLoading] = useState(!liveState)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [saving, setSaving] = useState(false)
  const [feedback, setFeedback] = useState<{ ok: boolean; text: string } | null>(null)
  const fetchedOnceRef = useRef(false)

  const loadFromOverview = useCallback(async () => {
    try {
      setFallbackLoading(true)
      const data = await queueRequest<{ coordinator?: Partial<CapacityState> }>(`${QUEUE_API}/overview`)
      const parsed = parseCapacityState(data?.coordinator)
      if (parsed) {
        setFallbackState(parsed)
        setLoadError(null)
      } else {
        setFallbackState(null)
        setLoadError('未能获取多平台并发状态，请确认后端服务正常')
      }
    } catch {
      setFallbackState(null)
      setLoadError('读取多平台并发设置失败，请确认后端服务正常')
    } finally {
      setFallbackLoading(false)
    }
  }, [])

  useEffect(() => {
    if (liveState) {
      setFallbackLoading(false)
      setLoadError(null)
      return
    }
    if (offline) {
      setFallbackLoading(false)
      return
    }
    if (!fetchedOnceRef.current) {
      fetchedOnceRef.current = true
      void loadFromOverview()
    }
  }, [liveState, offline, loadFromOverview])

  // 实时 SSE 快照优先；若连接中断则不再伪造默认 0/6
  const state = offline ? null : (liveState ?? fallbackState)
  const loading = !state && !offline && fallbackLoading
  const controlsDisabled = loading || saving || !state

  const updateCapacity = async (mode: 'ALL' | 'CUSTOM', limit: number, label: string) => {
    setSaving(true)
    setFeedback(null)
    try {
      const res = await queueRequest<{ overview?: { coordinator?: Partial<CapacityState> } }>(
        `${QUEUE_API}/capacity`,
        {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ mode, limit }),
        }
      )
      const parsed = parseCapacityState(res?.overview?.coordinator)
      if (parsed) {
        setFallbackState(parsed)
        setLoadError(null)
      } else {
        setFallbackState((prev) =>
          prev
            ? {
                ...prev,
                capacityMode: mode,
                configuredCapacity: limit,
                browserCapacity: limit,
              }
            : null
        )
      }
      setFeedback({ ok: true, text: `已保存多平台同时采集策略（${label}）` })
      void refresh()
    } catch (e) {
      setFeedback({ ok: false, text: e instanceof Error ? e.message : '保存多平台并发设置失败' })
    } finally {
      setSaving(false)
    }
  }

  const isAll = state?.capacityMode === 'ALL'
  const isSingle =
    state?.capacityMode === 'AUTO' ||
    (state?.capacityMode === 'CUSTOM' && state.configuredCapacity === 1)
  const isCustomMulti = state?.capacityMode === 'CUSTOM' && state.configuredCapacity >= 2
  const bossExclusiveReason = snapshot?.activities?.find((a) => a.platform === 'boss')?.snapshot
    ?.exclusiveReadReason
  const activeExclusiveLabel =
    !offline && coordinator?.hasExclusiveRun ? coordinator.exclusivePlatformLabel : null

  return (
    <Card className="animate-in fade-in slide-in-from-bottom-4 duration-300">
      <CardHeader className="pb-3">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <CardTitle className="flex flex-wrap items-center gap-2 text-base">
            <Layers className="h-4 w-4 text-primary shrink-0" />
            <span>多平台同时采集（浏览器并发）</span>
            <span className="rounded-full bg-primary/10 px-2 py-0.5 text-[11px] font-medium text-primary">
              即改即存
            </span>
            <InfoTip
              maxWidth={360}
              content="控制后台同时使用浏览器采集几个招聘平台（例如 Boss + 智联并行采集）。仅支持并行的只读采集会共用浏览器，同账号仍严格串行防风控；央国企公开源不占浏览器名额。"
            />
          </CardTitle>
          <span className="inline-flex items-center gap-1.5 text-xs text-muted-foreground tabular-nums">
            {(saving || (loading && !state)) && (
              <Loader2 className="h-3.5 w-3.5 animate-spin text-primary" />
            )}
            {state ? (
              <>
                当前占用 <strong className="text-foreground">{state.browserUsed}</strong> /{' '}
                {state.browserCapacity} 平台
              </>
            ) : loading ? (
              <span>正在读取当前占用…</span>
            ) : (
              <>
                <span className="text-amber-700 dark:text-amber-300">
                  当前占用：未知{offline ? '（连接已断开）' : ''}
                </span>
                <button
                  type="button"
                  onClick={() => {
                    setLoadError(null)
                    setFeedback(null)
                    void refresh()
                    void loadFromOverview()
                  }}
                  className="inline-flex items-center gap-1 rounded-full border border-border/80 bg-background/70 px-2 py-0.5 text-[11px] font-medium text-muted-foreground hover:text-foreground transition-colors cursor-pointer"
                >
                  <RefreshCw className="h-3 w-3" />
                  <span>重试</span>
                </button>
              </>
            )}
          </span>
        </div>
        <p className="text-xs leading-relaxed text-muted-foreground">
          决定几个招聘平台可以同时在后台采岗（非 AI 分析并发；默认尽量并行，电脑内存偏紧时可改低）。
        </p>
      </CardHeader>

      <CardContent className="space-y-3">
        <div className="grid grid-cols-1 gap-2.5 md:grid-cols-3">
          <button
            type="button"
            disabled={controlsDisabled}
            onClick={() => void updateCapacity('ALL', 6, '尽量并行')}
            className={`rounded-xl border p-3.5 text-left transition-all space-y-1 ${
              isAll
                ? 'border-primary ring-2 ring-primary/15 bg-primary/[0.04]'
                : 'border-border/80 bg-background/60 hover:border-primary/40'
            } ${controlsDisabled ? 'opacity-60 cursor-not-allowed' : ''}`}
          >
            <div className="flex items-center gap-1.5">
              <span className="text-sm font-semibold text-foreground">尽量并行</span>
              <span className="rounded-full bg-primary/12 px-2 py-0 text-[10px] font-medium text-primary">
                默认
              </span>
            </div>
            <p className="text-xs leading-5 text-muted-foreground">
              已开启计划的平台自动并行采集（最多 6 平台），效率最高；央国企不占名额。
            </p>
          </button>

          <button
            type="button"
            disabled={controlsDisabled}
            onClick={() => void updateCapacity('CUSTOM', 1, '单平台串行')}
            className={`rounded-xl border p-3.5 text-left transition-all space-y-1 ${
              isSingle
                ? 'border-primary ring-2 ring-primary/15 bg-primary/[0.04]'
                : 'border-border/80 bg-background/60 hover:border-primary/40'
            } ${controlsDisabled ? 'opacity-60 cursor-not-allowed' : ''}`}
          >
            <div className="flex items-center gap-1.5">
              <span className="text-sm font-semibold text-foreground">单平台串行</span>
              <span className="rounded-full bg-muted px-2 py-0 text-[10px] font-medium text-muted-foreground">
                最省资源
              </span>
            </div>
            <p className="text-xs leading-5 text-muted-foreground">
              同一时间只运行 1 个招聘平台采集，其余平台排队等待，最省内存与 CPU。
            </p>
          </button>

          <div
            className={`rounded-xl border p-3.5 text-left transition-all space-y-2 ${
              isCustomMulti
                ? 'border-primary ring-2 ring-primary/15 bg-primary/[0.04]'
                : 'border-border/80 bg-background/60'
            } ${controlsDisabled ? 'opacity-60' : ''}`}
          >
            <div className="flex items-center justify-between gap-2">
              <span className="text-sm font-semibold text-foreground">自定义上限</span>
              {isCustomMulti && state && (
                <span className="rounded-full bg-primary/12 px-2 py-0 text-[10px] font-medium text-primary tabular-nums">
                  {state.configuredCapacity} 个平台
                </span>
              )}
            </div>
            <div className="flex flex-wrap items-center gap-1.5">
              {CUSTOM_COUNTS.map((n) => {
                const active = state?.capacityMode === 'CUSTOM' && state.configuredCapacity === n
                return (
                  <button
                    key={n}
                    type="button"
                    disabled={controlsDisabled}
                    onClick={() => void updateCapacity('CUSTOM', n, `最多 ${n} 个平台`)}
                    className={`h-7 rounded-lg border px-2.5 text-xs font-medium tabular-nums transition-colors ${
                      active
                        ? 'border-primary bg-primary text-primary-foreground'
                        : 'border-border/80 bg-background text-muted-foreground hover:border-primary/50 hover:text-foreground'
                    } ${controlsDisabled ? 'cursor-not-allowed' : ''}`}
                  >
                    {n} 平台
                  </button>
                )
              })}
            </div>
          </div>
        </div>

        <div className="rounded-xl border border-border/70 bg-muted/30 px-3 py-2.5 text-xs leading-relaxed text-muted-foreground space-y-1">
          <p>
            <strong className="font-medium text-foreground">并行说明：</strong>
            各平台只读采集（含 Boss直聘关键词搜索、求职期望推荐与优先最新排序）均支持多平台并行；仅开启自动打招呼/自动投递，或执行手动投递时会自动独占浏览器，等其他平台结束后再运行；央国企公开源不占浏览器名额。
          </p>
          {bossExclusiveReason && (
            <p className="text-amber-800 dark:text-amber-300">
              当前 Boss直聘{bossExclusiveReason}，定时监控时将独占浏览器（关闭自动打招呼后即可与其他平台并行采集）。
            </p>
          )}
          {activeExclusiveLabel && (
            <p className="text-amber-800 dark:text-amber-300">
              正在运行独占任务：{activeExclusiveLabel}，其余平台采集将等其结束后自动继续。
            </p>
          )}
        </div>

        {!state && !loading && (offline || loadError) && (
          <div
            role="alert"
            className="rounded-xl border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
          >
            {loadError || '当前未能连接到本地后端服务，浏览器并发设置与实时占用暂不可用，请确认服务正常后点击「重试」。'}
          </div>
        )}

        {feedback && (
          <div
            role={feedback.ok ? 'status' : 'alert'}
            className={`flex items-center justify-between gap-2 rounded-xl border px-3 py-2 text-xs ${
              feedback.ok
                ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
                : 'border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300'
            }`}
          >
            <span>{feedback.text}</span>
            <button
              type="button"
              onClick={() => setFeedback(null)}
              className="shrink-0 opacity-70 hover:opacity-100"
            >
              ×
            </button>
          </div>
        )}
      </CardContent>
    </Card>
  )
}
