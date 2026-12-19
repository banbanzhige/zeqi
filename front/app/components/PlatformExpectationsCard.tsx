'use client'

import { type ReactNode, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import Link from 'next/link'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Button } from '@/components/ui/button'
import { Switch } from '@/components/ui/switch'
import { Label } from '@/components/ui/label'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import { COLLECTION_LIMIT_BOUNDS } from '@/lib/collection-limits'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import {
  type JobTrack,
  formatPlatformLabel,
  formatPlatformShort,
  getTrackColorStyle,
  normalizePlatformCode,
  summarizeTrackSource,
} from '@/app/preferences/components/job-track-types'
import {
  AlertTriangle,
  Briefcase,
  ChevronDown,
  Compass,
  Loader2,
  Plus,
  RefreshCw,
  RotateCcw,
  SlidersHorizontal,
} from 'lucide-react'

export interface ExpectationBindingItem {
  id: number
  platform: string
  expectId: string
  expectLabel: string
  positionName?: string | null
  positionCode?: string | null
  cityName?: string | null
  cityCode?: string | null
  salaryDesc?: string | null
  salaryMinK?: number | null
  salaryMaxK?: number | null
  trackId?: number | null
  trackName?: string | null
  suggestedTrackId?: number | null
  suggestedTrackName?: string | null
  enabled: boolean
  removedOnPlatform: boolean
  dismissed?: boolean
  lastDetectedAt?: string | null
}

interface ExpectationSyncState {
  platform: string
  lastSyncedAt?: string | null
  lastStatus?: string | null
  lastMessage?: string | null
  detectedCount: number
  autoEnabledOnce: boolean
}

export interface ExpectationOverviewResponse {
  platform: string
  supported: boolean
  enableExpectFeed: boolean
  enableKeywordSearch: boolean
  autoEnabledNow: boolean
  skipped?: boolean
  syncState?: ExpectationSyncState | null
  expectations: ExpectationBindingItem[]
  message?: string | null
}

/** 后端这五个平台的采集链路会按采集比重切分每轮预算（央国企与 wpin 暂不读该字段）。 */
const QUOTA_WEIGHT_PLATFORMS = new Set(['boss', 'liepin', 'job51', 'zhilian', 'gxrc'])
const QUOTA_WEIGHT_LEVELS = [1, 2, 3, 4, 5]
const QUOTA_SCAN_BUDGET = COLLECTION_LIMIT_BOUNDS.monitorMaxScan.default

/** 复算后端 JobTrackService.allocateFairBudgets：轮转序每方向保底 1，余量按比重取整，缺口再顺序补 1。 */
function allocateQuotaShares(weights: number[], budget: number): number[] {
  if (weights.length === 0) return []
  const normalized = weights.map((w) => Math.max(1, w))
  const guaranteed = Math.min(budget, normalized.length)
  const remaining = Math.max(0, budget - guaranteed)
  const weightSum = normalized.reduce((sum, w) => sum + w, 0)
  const shares = normalized.map(
    (w, i) => (i < guaranteed ? 1 : 0) + Math.floor((remaining * w) / weightSum)
  )
  let assigned = shares.reduce((sum, s) => sum + s, 0)
  for (let i = 0; i < shares.length && assigned < budget; i++) {
    shares[i] += 1
    assigned += 1
  }
  return shares
}

/** 行尾比重角标：与「分配比重」面板同源渲染，仅在被调高时出现。 */
function QuotaWeightBadge({ weight }: { weight: number }) {
  if (weight <= 1) return null
  return (
    <Tooltip content={`该方向按 ${weight}x 比重参与每轮采集分配`}>
      <span className="inline-flex h-5 items-center rounded bg-[#00BEBD]/14 px-1.5 text-[10.5px] font-semibold tabular-nums text-[#008483] dark:text-[#2dd4bf] shrink-0">
        {weight}x
      </span>
    </Tooltip>
  )
}

interface PlatformExpectationsCardProps {
  platform: string
  platformLabel: string
  tracks: JobTrack[]
  boundTracks?: JobTrack[]
  isRunning?: boolean
  enableExpectFeed: boolean
  enableKeywordSearch: boolean
  onChangeEnableExpectFeed: (enabled: boolean) => void
  onChangeEnableKeywordSearch: (enabled: boolean) => void
  onAutoEnabled?: () => void
  onTracksMutated?: () => void
  beginTrackRequest: () => number
  onBindingsUpdated: (tracks: JobTrack[], boundTracks: JobTrack[], requestSeq: number) => void
  onTrackQuotaWeightUpdated: (trackId: number, quotaWeight: number, requestSeq: number) => void
  onScanSingleTrack?: (trackId: number) => void
  /** 右侧附带的保存配置按钮（合并原顶栏「参与采集 + 保存配置」为一体） */
  saveButtonSlot?: ReactNode
  refreshTrigger?: number
  /** 登录后后台自动同步平台自选方向进行中 */
  autoSyncing?: boolean
}

/**
 * 方向中心化的一体化「{platformLabel} · 采集方向」主卡：
 * - 自动将平台已选好的求职期望导入为可见可选的「求职方向」，与择栖自定义方向统一在一张卡片里管理；
 * - 点击方向标题直达偏好/简历设置，行尾保留精简开关；专家可一键切换「分配比重」在已有方向行内原地微调；
 * - 未启用的跨平台关键词补搜方向默认折叠收起，避免占满首屏并保持开关切换原地不跳动。
 */
export default function PlatformExpectationsCard({
  platform,
  platformLabel,
  tracks,
  boundTracks = [],
  isRunning = false,
  enableExpectFeed,
  enableKeywordSearch,
  onChangeEnableExpectFeed,
  onChangeEnableKeywordSearch,
  onAutoEnabled,
  onTracksMutated,
  beginTrackRequest,
  onBindingsUpdated,
  onTrackQuotaWeightUpdated,
  saveButtonSlot,
  refreshTrigger = 0,
  autoSyncing = false,
}: PlatformExpectationsCardProps) {
  const platformCode = normalizePlatformCode(platform)
  const nativeRecommendations = platform === 'boss' || platform === 'gxrc'
  const directionChannelLabel = nativeRecommendations ? '平台自选期望推荐流' : '按平台自选方向自动定向检索'
  const [overview, setOverview] = useState<ExpectationOverviewResponse | null>(null)
  const [loading, setLoading] = useState(true)
  const [detecting, setDetecting] = useState(false)
  const [busyKey, setBusyKey] = useState<string | null>(null)
  const [notice, setNotice] = useState<{ success: boolean; text: string } | null>(null)
  const [quotaOpen, setQuotaOpen] = useState(false)
  const [quotaWeightEdits, setQuotaWeightEdits] = useState<Record<number, number>>({})
  const [inactiveCustomOpen, setInactiveCustomOpen] = useState(false)
  const [pinnedActiveIds, setPinnedActiveIds] = useState<Set<number>>(() => new Set())
  const [pinnedInactiveIds, setPinnedInactiveIds] = useState<Set<number>>(() => new Set())
  const latestOverviewRequest = useRef(0)

  const loadOverview = useCallback(async () => {
    const requestId = ++latestOverviewRequest.current
    try {
      const res = await fetch(`${API_BASE}/api/platforms/${platform}/expectations`, { cache: 'no-store' })
      if (res.ok) {
        const data: ExpectationOverviewResponse = await res.json()
        if (requestId === latestOverviewRequest.current) setOverview(data)
      }
    } catch {
      // 忽略首次加载抖动
    } finally {
      if (requestId === latestOverviewRequest.current) setLoading(false)
    }
  }, [platform])

  useEffect(() => {
    void loadOverview()
  }, [loadOverview, refreshTrigger])

  const boundIdSet = useMemo(() => new Set(boundTracks.map((t) => t.id)), [boundTracks])
  const trackById = useMemo(() => {
    const map = new Map<number, JobTrack>()
    for (const t of tracks) map.set(t.id, t)
    return map
  }, [tracks])

  const expectations = overview?.expectations ?? []

  // 将平台期望分为：已关联正常方向 / 平台已删 / 用户已忽略(dismissed) / 待导入
  const { syncedExpectations, removedExpectations, dismissedExpectations, customTracks } = useMemo(() => {
    const synced: ExpectationBindingItem[] = []
    const removed: ExpectationBindingItem[] = []
    const dismissed: ExpectationBindingItem[] = []
    const syncedTrackIds = new Set<number>()

    for (const item of expectations) {
      if (item.removedOnPlatform) {
        removed.push(item)
      } else if (item.dismissed) {
        dismissed.push(item)
      } else {
        synced.push(item)
        if (item.trackId != null) syncedTrackIds.add(item.trackId)
      }
    }

    const custom = tracks.filter((t) => !syncedTrackIds.has(t.id))
    return {
      syncedExpectations: synced,
      removedExpectations: removed,
      dismissedExpectations: dismissed,
      customTracks: custom,
    }
  }, [expectations, tracks])

  const enabledDirectionCount = useMemo(() => {
    return tracks.filter((t) => boundIdSet.has(t.id) && t.enabled).length
  }, [tracks, boundIdSet])

  // 面板与角标共用同一闸门：后端只在四个平台的采集链路里读 quota_weight，其余页面显示即为假信号
  const quotaEnabledPlatform = QUOTA_WEIGHT_PLATFORMS.has(platformCode)

  const quotaWeightOf = useCallback(
    (track: JobTrack) => quotaWeightEdits[track.id] ?? Math.min(5, Math.max(1, track.quotaWeight || 1)),
    [quotaWeightEdits]
  )

  // 与后端 listEnabledTracksForPlatform 同序：last_run_at 升序（未跑过的在前）→ priority → id
  const quotaTracks = useMemo(() => {
    if (!quotaEnabledPlatform) return []
    return tracks
      .filter((t) => boundIdSet.has(t.id) && t.enabled)
      .sort((a, b) => {
        const runA = a.lastRunAt ?? ''
        const runB = b.lastRunAt ?? ''
        if (runA !== runB) return runA < runB ? -1 : 1
        const priA = a.priority ?? 100
        const priB = b.priority ?? 100
        if (priA !== priB) return priA - priB
        return a.id - b.id
      })
  }, [tracks, boundIdSet, quotaEnabledPlatform])

  const quotaShares = useMemo(
    () => allocateQuotaShares(quotaTracks.map(quotaWeightOf), QUOTA_SCAN_BUDGET),
    [quotaTracks, quotaWeightOf]
  )

  const quotaShareByTrackId = useMemo(() => {
    const map = new Map<number, number>()
    quotaTracks.forEach((track, idx) => {
      map.set(track.id, quotaShares[idx] ?? 0)
    })
    return map
  }, [quotaTracks, quotaShares])

  const showQuotaEditor = quotaOpen && quotaTracks.length >= 2
  const hasCustomQuotaWeight = useMemo(
    () => quotaTracks.some((track) => quotaWeightOf(track) > 1),
    [quotaTracks, quotaWeightOf]
  )

  const { activeCustomTracks, inactiveCustomTracks, inactiveSourceHint } = useMemo(() => {
    const active: JobTrack[] = []
    const inactive: JobTrack[] = []
    const inactivePlatforms: string[] = []
    const seenPlatforms = new Set<string>()

    for (const track of customTracks) {
      const isEnabled = boundIdSet.has(track.id) && track.enabled
      if (pinnedInactiveIds.has(track.id)) {
        inactive.push(track)
      } else if (isEnabled || pinnedActiveIds.has(track.id)) {
        active.push(track)
      } else {
        inactive.push(track)
      }
    }

    for (const track of inactive) {
      const src = summarizeTrackSource(track)
      for (const code of src.sourcePlatforms) {
        if (code === platformCode || seenPlatforms.has(code)) continue
        seenPlatforms.add(code)
        inactivePlatforms.push(formatPlatformShort(code))
      }
    }

    return {
      activeCustomTracks: active,
      inactiveCustomTracks: inactive,
      inactiveSourceHint: inactivePlatforms.join(' · '),
    }
  }, [customTracks, boundIdSet, pinnedActiveIds, pinnedInactiveIds, platformCode])
  const inactiveCustomCount = inactiveCustomTracks.filter((track) => !boundIdSet.has(track.id) || !track.enabled).length

  const persistPlatformTrackBindings = async (nextIds: number[], key: string) => {
    const requestSeq = beginTrackRequest()
    setBusyKey(key)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/platform/${platform}/bindings`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ trackIds: nextIds }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        onBindingsUpdated(
          Array.isArray(data.tracks) ? data.tracks : tracks,
          Array.isArray(data.boundTracks) ? data.boundTracks : [],
          requestSeq,
        )
        await loadOverview()
      } else {
        setNotice({ success: false, text: data.message || '更新采集方向失败，请稍后重试' })
      }
    } catch {
      setNotice({ success: false, text: '更新采集方向失败，请检查后端连接' })
    } finally {
      setBusyKey(null)
    }
  }

  const handleToggleTrackDirection = async (
    trackId: number,
    enabled: boolean,
    customBucket?: 'active' | 'inactive'
  ) => {
    if (isRunning || busyKey) return
    if (customBucket === 'active' && !enabled) {
      setPinnedActiveIds((prev) => {
        const nextSet = new Set(prev)
        nextSet.add(trackId)
        return nextSet
      })
    } else if (customBucket === 'inactive' && enabled) {
      setPinnedInactiveIds((prev) => {
        const nextSet = new Set(prev)
        nextSet.add(trackId)
        return nextSet
      })
    }
    const next = new Set(boundIdSet)
    if (enabled) next.add(trackId)
    else next.delete(trackId)
    await persistPlatformTrackBindings(Array.from(next), `track-${trackId}`)
  }

  const handleToggleQuotaMode = () => {
    const next = !quotaOpen
    setQuotaOpen(next)
    if (next && pinnedInactiveIds.size > 0) {
      // 进入比重调整态时，将在折叠区刚启用的方向释放回主列表，确保所有已启方向都就地可见可调
      setPinnedInactiveIds(new Set())
    }
  }

  const handleToggleInactiveCustom = () => {
    const next = !inactiveCustomOpen
    setInactiveCustomOpen(next)
    if (!next && pinnedInactiveIds.size > 0) {
      setPinnedInactiveIds(new Set())
    }
  }

  const renderQuotaControls = (track: JobTrack, isEnabled: boolean) => {
    if (!isEnabled || quotaTracks.length < 2) return null
    const weight = quotaWeightOf(track)
    if (!showQuotaEditor) {
      return <QuotaWeightBadge weight={weight} />
    }
    const rowBusy = busyKey === `weight-${track.id}`
    const locked = isRunning || Boolean(busyKey)
    const share = quotaShareByTrackId.get(track.id) ?? 0
    return (
      <div className="flex flex-wrap items-center gap-1.5">
        <Tooltip
          maxWidth={280}
          content={`按默认每词 ${QUOTA_SCAN_BUDGET} 岗、当前轮转顺序估算的每词扫描名额；改过采集上限或本轮已跑过时会有出入，实际以每轮结果为准。`}
        >
          <span className="shrink-0 text-[11px] tabular-nums text-muted-foreground">
            约 {share} 岗
          </span>
        </Tooltip>
        {rowBusy && <Loader2 className="h-3 w-3 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />}
        <Tooltip content={isRunning ? '采集运行中，暂不可调整比重' : undefined}>
          <span className="flex items-center gap-1">
            {QUOTA_WEIGHT_LEVELS.map((level) => {
              const active = level === weight
              return (
                <button
                  key={level}
                  type="button"
                  aria-pressed={active}
                  aria-disabled={locked || undefined}
                  aria-label={`设置 ${track.name} 的采集比重为 ${level} 倍`}
                  onClick={() => {
                    if (locked || active) return
                    handleQuotaWeightChange(track.id, level)
                  }}
                  className={`inline-flex h-6 w-7 items-center justify-center rounded-md border text-[11px] font-semibold tabular-nums transition-colors ${
                    active
                      ? 'border-[#00BEBD]/45 bg-[#00BEBD]/12 text-[#008483] dark:text-[#2dd4bf]'
                      : locked
                        ? 'border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/5 text-muted-foreground'
                        : 'border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/5 text-muted-foreground hover:border-teal-400/70 hover:text-foreground'
                  } ${locked ? 'opacity-55 cursor-not-allowed' : 'cursor-pointer'}`}
                >
                  {level}x
                </button>
              )
            })}
          </span>
        </Tooltip>
      </div>
    )
  }

  const renderCustomTrackRow = (track: JobTrack, bucket: 'active' | 'inactive') => {
    const color = getTrackColorStyle(track.colorTag)
    const source = summarizeTrackSource(track)
    const sourcePlatforms = source.sourcePlatforms.filter((code) => code !== platformCode)
    const isEnabled = boundIdSet.has(track.id) && track.enabled
    const rowBusy = busyKey === `track-${track.id}`
    const kwPreview = (track.searchKeywords || []).slice(0, 4).join('、')
    return (
      <div
        key={track.id}
        className={`flex flex-wrap items-center justify-between gap-3 rounded-xl border px-3.5 py-2.5 transition-colors ${
          isEnabled
            ? 'border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#171d29]'
            : 'border-slate-200/70 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] opacity-80'
        }`}
      >
        <div className="min-w-0 flex-1 space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <span className={`h-2.5 w-2.5 rounded-full shrink-0 ${color.dot}`} />
            <Tooltip content="点击前往「求职意向」微调该方向的简历、期望薪资与关键词">
              <Link
                href={`/preferences?trackId=${track.id}`}
                className="text-sm font-semibold text-foreground hover:text-[#008483] dark:hover:text-[#2dd4bf] hover:underline underline-offset-2 truncate transition-colors"
              >
                {track.name}
              </Link>
            </Tooltip>
            {sourcePlatforms.map((code) => {
              const sourceLabel = formatPlatformLabel(code)
              const sourcePrefix = source.kind === 'platform_removed' ? '原自' : '来自'
              const fullTip = `${source.kind === 'platform_removed' ? '原同步自' : '同步自'} ${sourceLabel} 自选意向`
              return (
                <span
                  key={code}
                  title={fullTip}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-slate-200/90 dark:border-white/15 bg-slate-50/90 dark:bg-white/[0.06] pl-1 pr-2 py-0.5 text-[11px] font-medium text-foreground/80 shadow-[0_1px_2px_rgba(15,23,42,0.04)] shrink-0"
                >
                  <span className="inline-flex h-5 w-5 items-center justify-center rounded-[5px] bg-white ring-1 ring-slate-200/75 dark:ring-white/15 shrink-0 overflow-hidden">
                    <PlatformBrandLogo
                      platform={code}
                      className="h-4 w-4 shrink-0"
                      description={fullTip}
                    />
                  </span>
                  <span className="leading-none whitespace-nowrap">
                    {sourcePrefix} {sourceLabel}
                  </span>
                </span>
              )
            })}
            {track.homeCity && (
              <span className="rounded-md bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 text-[11px] text-muted-foreground">
                {track.homeCity}
              </span>
            )}
            {track.expectedSalaryMinK != null && track.expectedSalaryMaxK != null && (
              <span className="rounded-md bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 text-[11px] text-muted-foreground tabular-nums privacy-mask">
                {track.expectedSalaryMinK}-{track.expectedSalaryMaxK}K
              </span>
            )}
            <span className="text-[11px] text-muted-foreground tabular-nums">
              · 在招 {track.matchedJobCount} 岗
            </span>
          </div>
          {kwPreview && (
            <div className="text-[11px] text-muted-foreground pl-4 truncate privacy-mask">
              补搜词：{kwPreview}
              {(track.searchKeywords?.length ?? 0) > 4 ? ` 等 ${track.searchKeywords.length} 个` : ''}
            </div>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-2 shrink-0">
          {renderQuotaControls(track, isEnabled)}
          <Switch
            checked={isEnabled}
            disabled={isRunning || rowBusy}
            onCheckedChange={(checked) => void handleToggleTrackDirection(track.id, checked, bucket)}
            aria-label={`启用或停用 ${track.name} 采集`}
          />
        </div>
      </div>
    )
  }

  const handleDetectNow = async () => {
    setDetecting(true)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/platforms/${platform}/expectations/detect`, {
        method: 'POST',
      })
      const data: ExpectationOverviewResponse = await res.json()
      if (!res.ok || data.skipped) {
        setNotice({ success: false, text: data.message || '同步未完成，请稍后重试' })
        return
      }
      latestOverviewRequest.current++
      setOverview(data)
      setLoading(false)
      const ok = !data.syncState?.lastStatus
        || data.syncState.lastStatus === 'SUCCESS'
        || data.syncState.lastStatus === 'EMPTY'
      setNotice({
        success: ok,
        text: data.message || (ok ? '已完成平台自选方向同步' : '同步未完成，请检查登录状态'),
      })
      if (data.autoEnabledNow) {
        onAutoEnabled?.()
      }
      onTracksMutated?.()
    } catch {
      setNotice({ success: false, text: '同步失败，请确认后端服务运行正常' })
    } finally {
      setDetecting(false)
    }
  }

  const handleImportOrRestoreTrack = async (item: ExpectationBindingItem) => {
    setBusyKey(`expect-${item.id}`)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/platforms/${platform}/expectations/${item.id}/create-track`, {
        method: 'POST',
      })
      const data = await res.json()
      if (res.ok && data.success) {
        setNotice({
          success: true,
          text: data.message || `已导入方向「${item.positionName || item.expectLabel}」`,
        })
        onTracksMutated?.()
        await loadOverview()
      } else {
        setNotice({ success: false, text: data.message || '导入方向失败' })
      }
    } catch {
      setNotice({ success: false, text: '导入方向失败，请稍后重试' })
    } finally {
      setBusyKey(null)
    }
  }

  const handleToggleUnboundExpectation = async (item: ExpectationBindingItem, enabled: boolean) => {
    setBusyKey(`expect-${item.id}`)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/platforms/${platform}/expectations/${item.id}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled }),
      })
      const data = await res.json()
      if (res.ok && data.success && data.binding) {
        setOverview((prev) =>
          prev
            ? {
                ...prev,
                expectations: prev.expectations.map((x) =>
                  x.id === item.id ? (data.binding as ExpectationBindingItem) : x
                ),
              }
            : prev
        )
      } else {
        setNotice({ success: false, text: data.message || '更新状态失败' })
      }
    } catch {
      setNotice({ success: false, text: '更新状态失败，请稍后重试' })
    } finally {
      setBusyKey(null)
    }
  }

  const hasNoneActive = tracks.length > 0 && enabledDirectionCount === 0

  const restoreQuotaWeightOverride = (trackId: number, prevOverride: number | undefined) => {
    setQuotaWeightEdits((prev) => {
      if (prevOverride === undefined) {
        if (!(trackId in prev)) return prev
        const rest = { ...prev }
        delete rest[trackId]
        return rest
      }
      return { ...prev, [trackId]: prevOverride }
    })
  }

  const saveQuotaWeight = async (
    trackId: number,
    next: number,
    prevOverride: number | undefined,
    requestSeq: number
  ) => {
    setBusyKey(`weight-${trackId}`)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/${trackId}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ quotaWeight: next }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        restoreQuotaWeightOverride(trackId, prevOverride)
        setNotice({ success: false, text: data.message || '比重没保存上，稍后再试' })
        return
      }
      // 以响应值为准：后端会把越界输入夹回 1..5
      const saved = typeof data.track?.quotaWeight === 'number' ? data.track.quotaWeight : next
      // 父组件按方向合并比重，保留已更新的绑定列表。
      onTrackQuotaWeightUpdated(trackId, saved, requestSeq)
      restoreQuotaWeightOverride(trackId, undefined)
    } catch {
      restoreQuotaWeightOverride(trackId, prevOverride)
      setNotice({ success: false, text: '比重没保存上，请检查后端连接' })
    } finally {
      setBusyKey(null)
    }
  }

  const handleQuotaWeightChange = (trackId: number, next: number) => {
    if (isRunning || busyKey) return
    const requestSeq = beginTrackRequest()
    const prevOverride = quotaWeightEdits[trackId]
    // 先做面板乐观更新，成功后经 onTrackQuotaWeightUpdated 合并回父级状态（不调 onTracksMutated 触发在途重取）
    setQuotaWeightEdits((prev) => ({ ...prev, [trackId]: next }))
    void saveQuotaWeight(trackId, next, prevOverride, requestSeq)
  }

  return (
    <Card className={enableExpectFeed ? 'border-[#00BEBD]/40' : undefined}>
      {/* 吸顶主卡头部：合二为一的采集方向总控 + 同步 + 保存配置 */}
      <CardHeader className="pb-3 sticky top-3 z-20 rounded-t-2xl bg-white/95 dark:bg-[#171d29]/95 backdrop-blur-md border-b border-slate-100 dark:border-white/[0.07]">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="space-y-0.5 min-w-0">
            <CardTitle className="flex flex-wrap items-center gap-2 text-base">
              <Compass className={enableExpectFeed ? 'h-4 w-4 text-[#008483] dark:text-[#2dd4bf]' : 'h-4 w-4 text-slate-400'} />
              <span>{platformLabel} · 采集方向</span>
              <InfoTip
                maxWidth={340}
                content={`你在${platformLabel}上提前选好的求职期望会在登录后自动同步并导入为这里的「求职方向」（每 6 小时静默更新）。拨开即参与本平台采集，关闭则暂不扫描；删除或修改不会反向改动你在平台上的设置。`}
              />
              {tracks.length > 0 && (
                <span
                  className={`inline-flex items-center rounded-full px-2 py-0.5 text-[11px] font-medium ${
                    hasNoneActive
                      ? 'bg-amber-500/15 text-amber-800 dark:text-amber-300'
                      : 'bg-[#00BEBD]/12 text-[#008483] dark:text-[#2dd4bf]'
                  }`}
                >
                  已启 {enabledDirectionCount} / {tracks.length} 个方向
                </span>
              )}
            </CardTitle>
            <CardDescription className="text-xs">
              {nativeRecommendations
                ? `优先采集你在${platformLabel}所选方向的推荐岗位，可另外开启关键词补搜。`
                : `优先按你在${platformLabel}所选方向的职位和城市搜索，可另外开启手动关键词补搜。`}
            </CardDescription>
          </div>

          <div className="flex flex-wrap items-center gap-2 shrink-0">
            {quotaTracks.length >= 2 && (
              <Tooltip content={showQuotaEditor ? '收起行内采集比重微调' : '按方向分配每轮采集名额比重（默认各方向均衡 1x）'}>
                <Button
                  type="button"
                  size="sm"
                  variant={showQuotaEditor ? 'secondary' : 'outline'}
                  aria-pressed={showQuotaEditor}
                  onClick={handleToggleQuotaMode}
                  className={`h-8 rounded-lg px-2.5 text-xs gap-1.5 ${
                    showQuotaEditor
                      ? 'border-[#00BEBD]/50 bg-[#00BEBD]/14 text-[#008483] dark:text-[#2dd4bf] hover:bg-[#00BEBD]/20'
                      : ''
                  }`}
                >
                  <SlidersHorizontal className="h-3.5 w-3.5" />
                  <span>{showQuotaEditor ? '完成比重' : '分配比重'}</span>
                  {!showQuotaEditor && hasCustomQuotaWeight && (
                    <span className="h-1.5 w-1.5 rounded-full bg-[#008483] dark:bg-[#2dd4bf]" aria-hidden="true" />
                  )}
                </Button>
              </Tooltip>
            )}
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={isRunning || detecting || autoSyncing || overview?.supported === false}
              title={isRunning ? '当前正在采集扫描，请待本轮结束或先停止后再同步' : undefined}
              onClick={() => void handleDetectNow()}
              className="h-8 rounded-lg px-3 text-xs gap-1.5"
            >
              {detecting || autoSyncing ? (
                <Loader2 className="h-3.5 w-3.5 animate-spin" />
              ) : (
                <RefreshCw className="h-3.5 w-3.5" />
              )}
              <span>{detecting || autoSyncing ? '同步中…' : '同步平台期望'}</span>
            </Button>
            {saveButtonSlot}
          </div>
        </div>
      </CardHeader>

      <CardContent className="space-y-4 pt-4">
        {notice && (
          <div
            className={`flex items-center justify-between gap-2 rounded-xl border px-3 py-2 text-xs ${
              notice.success
                ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                : 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
            }`}
          >
            <span>{notice.text}</span>
            <button
              type="button"
              onClick={() => setNotice(null)}
              className="opacity-65 hover:opacity-100 shrink-0 cursor-pointer"
            >
              关闭
            </button>
          </div>
        )}

        {hasNoneActive && !autoSyncing && !detecting && (
          <div className="flex items-center gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
            <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
            <span>当前未开启任何参与采集的求职方向，请至少打开下方 1 个方向的开关。</span>
          </div>
        )}

        {showQuotaEditor && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[#00BEBD]/30 bg-[#00BEBD]/[0.06] px-3.5 py-2 text-[11.5px] text-foreground/85">
            <span className="leading-5">
              主投方向调高比重可多分每轮扫描与详情名额；额度紧张时会优先让各方向至少分到 1 个，名额不足时按轮转顺序分配。每行「约 N 岗」按默认每词 {QUOTA_SCAN_BUDGET} 岗与当前轮转顺序估算，仅供参考。
            </span>
            <button
              type="button"
              onClick={() => setQuotaOpen(false)}
              className="shrink-0 rounded-md px-2 py-0.5 text-[11px] font-medium text-[#008483] dark:text-[#2dd4bf] hover:bg-[#00BEBD]/12 transition-colors cursor-pointer"
            >
              完成
            </button>
          </div>
        )}

        {/* 分区 1：平台已同步的自选方向（用户提前做好的选择与定性） */}
        <div className="space-y-2">
          <div className="flex flex-wrap items-center justify-between gap-2 text-[11.5px] text-muted-foreground">
            <span className="font-semibold text-foreground/85 flex items-center gap-1.5">
              <span>平台自选方向</span>
              <span className="rounded bg-[#00BEBD]/14 text-[#008483] dark:text-[#2dd4bf] px-1.5 py-0.2 text-[10px] font-medium">
                {platformLabel}同步
              </span>
            </span>
            {overview?.syncState?.lastSyncedAt && (
              <span className="tabular-nums text-[11px]">
                最近同步：{overview.syncState.lastSyncedAt}（登录后每 6 小时自动更新）
              </span>
            )}
          </div>

          {loading || ((autoSyncing || detecting) && syncedExpectations.length === 0 && removedExpectations.length === 0) ? (
            <div
              role="status"
              aria-live="polite"
              className={`rounded-xl border border-dashed px-3.5 py-4 text-xs flex items-center gap-2 ${
                autoSyncing || detecting
                  ? 'border-[#00BEBD]/40 bg-[#00BEBD]/[0.05] text-teal-900 dark:text-teal-200'
                  : 'border-slate-200 dark:border-white/10 text-muted-foreground'
              }`}
            >
              <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
              <span>
                {autoSyncing || detecting
                  ? `正在同步${platformLabel}自选方向，完成后将自动更新列表…`
                  : `正在加载${platformLabel}自选方向…`}
              </span>
            </div>
          ) : syncedExpectations.length === 0 && removedExpectations.length === 0 ? (
            <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/15 px-4 py-3.5 text-xs text-muted-foreground flex flex-wrap items-center justify-between gap-2">
              <span>
                尚未同步到{platformLabel}自选求职期望。登录后会自动读取并导入为可选方向，也可点击右上角「同步平台期望」。
              </span>
            </div>
          ) : (
            <div className="space-y-2">
              {syncedExpectations.map((item) => {
                const track = item.trackId != null ? trackById.get(item.trackId) : undefined
                const color = getTrackColorStyle(track?.colorTag)
                const isEnabled = track ? boundIdSet.has(track.id) && track.enabled && item.enabled : item.enabled
                const rowBusy = busyKey === `track-${track?.id}` || busyKey === `expect-${item.id}`
                const displayName = track?.name || item.positionName || item.expectLabel
                return (
                  <div
                    key={item.id}
                    className={`flex flex-wrap items-center justify-between gap-3 rounded-xl border px-3.5 py-2.5 transition-colors ${
                      isEnabled
                        ? 'border-[#00BEBD]/30 bg-white dark:bg-[#171d29]'
                        : 'border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] opacity-80'
                    }`}
                  >
                    <div className="min-w-0 flex-1 space-y-1">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <span className={`h-2.5 w-2.5 rounded-full shrink-0 ${color.dot}`} />
                        {track ? (
                          <Tooltip content="点击前往「求职意向」微调该方向的简历、期望薪资与评分权重">
                            <Link
                              href={`/preferences?trackId=${track.id}`}
                              className="text-sm font-semibold text-foreground hover:text-[#008483] dark:hover:text-[#2dd4bf] hover:underline underline-offset-2 truncate transition-colors"
                            >
                              {displayName}
                            </Link>
                          </Tooltip>
                        ) : (
                          <span className="text-sm font-semibold text-foreground truncate">
                            {displayName}
                          </span>
                        )}
                        {item.cityName && (
                          <span className="rounded-md bg-slate-100 dark:bg-white/10 px-1.5 py-0.2 text-[11px] text-muted-foreground">
                            {item.cityName}
                          </span>
                        )}
                        {item.salaryDesc && (
                          <span className="rounded-md bg-emerald-500/10 text-emerald-700 dark:text-emerald-300 px-1.5 py-0.2 text-[11px] font-medium tabular-nums privacy-mask">
                            {item.salaryDesc}
                          </span>
                        )}
                        {track && (
                          <span className="text-[11px] text-muted-foreground tabular-nums">
                            · 在招 {track.matchedJobCount} 岗
                          </span>
                        )}
                      </div>
                      {track && track.name !== item.positionName && item.positionName && (
                        <div className="text-[11px] text-muted-foreground pl-4">
                          对应{platformLabel}期望：{item.expectLabel}
                        </div>
                      )}
                    </div>

                    <div className="flex flex-wrap items-center gap-2 shrink-0">
                      {track ? (
                        <>
                          {renderQuotaControls(track, isEnabled)}
                          <Switch
                            checked={isEnabled}
                            disabled={isRunning || rowBusy}
                            onCheckedChange={(checked) => void handleToggleTrackDirection(track.id, checked)}
                            aria-label={`启用或停用 ${displayName} 采集`}
                          />
                        </>
                      ) : (
                        <>
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            disabled={rowBusy}
                            onClick={() => void handleImportOrRestoreTrack(item)}
                            className="h-7 rounded-lg px-2.5 text-[11px] gap-1"
                          >
                            {rowBusy ? <Loader2 className="h-3 w-3 animate-spin" /> : <Plus className="h-3 w-3" />}
                            <span>导入为方向</span>
                          </Button>
                          <Switch
                            checked={item.enabled}
                            disabled={rowBusy}
                            onCheckedChange={(checked) => void handleToggleUnboundExpectation(item, checked)}
                            aria-label={`启用或停用 ${displayName}`}
                          />
                        </>
                      )}
                    </div>
                  </div>
                )
              })}

              {removedExpectations.map((item) => (
                <div
                  key={item.id}
                  className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-400/35 bg-amber-500/[0.05] px-3.5 py-2 text-xs text-muted-foreground"
                >
                  <div className="flex flex-wrap items-center gap-1.5 min-w-0">
                    <span className="font-medium text-foreground/80">{item.positionName || item.expectLabel}</span>
                    {item.cityName && <span>· {item.cityName}</span>}
                    <span className="rounded bg-amber-500/15 text-amber-800 dark:text-amber-300 px-1.5 py-0.2 text-[10.5px] font-medium">
                      已在{platformLabel}删除（平台自选已停采，历史岗位保留）
                    </span>
                  </div>
                </div>
              ))}
            </div>
          )}

          {dismissedExpectations.length > 0 && (
            <div className="flex flex-wrap items-center gap-2 rounded-xl border border-dashed border-slate-200 dark:border-white/12 px-3 py-2 text-[11.5px] text-muted-foreground">
              <span>已手动移除的平台期望：</span>
              {dismissedExpectations.map((item) => {
                const rowBusy = busyKey === `expect-${item.id}`
                return (
                  <button
                    key={item.id}
                    type="button"
                    disabled={rowBusy}
                    onClick={() => void handleImportOrRestoreTrack(item)}
                    className="inline-flex items-center gap-1 rounded-full border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 px-2.5 py-0.5 text-[11px] font-medium text-foreground/85 hover:border-teal-400 hover:text-teal-700 dark:hover:text-teal-300 transition-colors cursor-pointer"
                    title="重新导入为择栖可见可选的求职方向"
                  >
                    {rowBusy ? <Loader2 className="h-3 w-3 animate-spin" /> : <RotateCcw className="h-3 w-3" />}
                    <span>恢复「{item.positionName || item.expectLabel}」</span>
                  </button>
                )
              })}
            </div>
          )}
        </div>

        {/* 关键词补搜包括手动方向和由其他平台同步的方向：已启用平铺首屏，未启用折叠收起不占位 */}
        {customTracks.length > 0 && (
          <div className="space-y-2 pt-1 border-t border-slate-100 dark:border-white/[0.07]">
            <div className="flex items-center justify-between gap-2 text-[11.5px] text-muted-foreground">
              <span className="font-semibold text-foreground/85 flex items-center gap-1.5">
                <Briefcase className="h-3.5 w-3.5 text-slate-500" />
                <span>关键词补搜方向</span>
              </span>
            </div>

            {activeCustomTracks.length > 0 && (
              <div className="space-y-2">
                {activeCustomTracks.map((track) => renderCustomTrackRow(track, 'active'))}
              </div>
            )}

            {inactiveCustomTracks.length > 0 && (
              <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] overflow-hidden">
                <button
                  type="button"
                  aria-expanded={inactiveCustomOpen}
                  onClick={handleToggleInactiveCustom}
                  className="w-full flex items-center justify-between gap-2 px-3.5 py-2 text-left text-xs text-muted-foreground hover:text-foreground hover:bg-slate-100/70 dark:hover:bg-white/[0.04] transition-colors cursor-pointer"
                >
                  <span className="truncate">
                    {inactiveCustomCount === 0
                      ? '本次刚启用的方向（收起后自动归位）'
                      : `${activeCustomTracks.length > 0 ? '其余 ' : ''}${inactiveCustomCount} 个未启用方向${inactiveSourceHint ? `（来自 ${inactiveSourceHint}）` : ''}`}
                  </span>
                  <span className="inline-flex items-center gap-1 text-[11px] font-medium text-[#008483] dark:text-[#2dd4bf] shrink-0">
                    <span>{inactiveCustomOpen ? '收起' : '展开'}</span>
                    <ChevronDown
                      className={`h-3.5 w-3.5 transition-transform duration-200 ${
                        inactiveCustomOpen ? 'rotate-180' : ''
                      }`}
                    />
                  </span>
                </button>
                {inactiveCustomOpen && (
                  <div className="space-y-2 border-t border-slate-200/75 dark:border-white/10 p-2.5 bg-white/55 dark:bg-[#0d111a]/35">
                    {inactiveCustomTracks.map((track) => renderCustomTrackRow(track, 'inactive'))}
                  </div>
                )}
              </div>
            )}
          </div>
        )}

        {/* 分区 3：紧凑双通道开关区（优先平台自选流 + 辅助关键词补搜） */}
        <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5 pt-2 border-t border-slate-100 dark:border-white/[0.07]">
          <div className="flex items-center justify-between gap-3 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.03] px-3.5 py-2">
            <div className="space-y-0.5 min-w-0">
              <Label htmlFor={`expect-feed-${platform}`} className="text-xs font-semibold cursor-pointer flex items-center gap-1.5">
                <span>{directionChannelLabel}</span>
                <span className="rounded bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf] px-1.5 py-0.2 text-[10px] font-medium">
                  优先
                </span>
              </Label>
              <p className="text-[11px] text-muted-foreground">
                {nativeRecommendations ? '采集已启用方向的站内推荐岗位' : '按已启用方向的职位名称和城市搜索岗位'}
              </p>
            </div>
            <Switch
              id={`expect-feed-${platform}`}
              checked={enableExpectFeed}
              onCheckedChange={onChangeEnableExpectFeed}
            />
          </div>

          <div className="flex items-center justify-between gap-3 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.03] px-3.5 py-2">
            <div className="space-y-0.5 min-w-0">
              <Label htmlFor={`keyword-search-${platform}`} className="text-xs font-semibold cursor-pointer flex items-center gap-1.5">
                <span>扩展关键词补搜</span>
                <span className="rounded bg-slate-200/80 dark:bg-white/10 text-muted-foreground px-1.5 py-0.2 text-[10px] font-medium">
                  辅助
                </span>
              </Label>
              <p className="text-[11px] text-muted-foreground">
                {nativeRecommendations ? '关闭后只采集所选方向的站内推荐岗位' : '关闭后仍会按平台自选方向搜索'}
              </p>
            </div>
            <Switch
              id={`keyword-search-${platform}`}
              checked={enableKeywordSearch}
              onCheckedChange={onChangeEnableKeywordSearch}
            />
          </div>
        </div>

        {!enableExpectFeed && !enableKeywordSearch && (
          <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
            两个采集通道当前均已关闭，请至少开启「{directionChannelLabel}」或「扩展关键词补搜」之一，并点击「保存配置」。
          </div>
        )}
      </CardContent>
    </Card>
  )
}
