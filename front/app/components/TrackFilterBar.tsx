'use client'

import { useMemo, useState } from 'react'
import Link from 'next/link'
import { Briefcase, ChevronDown, ChevronUp, Radar, Star } from 'lucide-react'
import {
  JobTrack,
  getTrackColorStyle,
} from '@/app/preferences/components/job-track-types'
import { resolveTrackCity } from '@/lib/track-location'

export type SyncedDirectionMeta = {
  platformLabel: string
  expectLabel?: string | null
  cityName?: string | null
  salaryDesc?: string | null
}

type Props = {
  platform?: string
  tracks: JobTrack[]
  selectedTrackId: number | null
  onSelect: (trackId: number | null) => void
  activeScanningTrackId?: number | null
  /** 当前平台已启用参与采集的方向 ID 集合（用于胶囊内区分“参与本平台采集”与“仅查看历史”） */
  boundTrackIds?: number[]
  /** 由平台自选求职期望同步导入的方向元信息（trackId -> 来源平台/城市/薪资） */
  platformSyncedMetaByTrackId?: Record<number, SyncedDirectionMeta>
  /** 当前可见视角下的「平台收藏」在招数量 */
  favoriteCount?: number
  /** 当前是否处于「我的收藏」快捷筛选态 */
  favoriteActive?: boolean
  /** 点击顶部「我的收藏」快捷胶囊的回调 */
  onToggleFavorite?: () => void
  /** 平台工作台内点击右侧「采集方向设置」时直达本平台「平台配置」 */
  onOpenCollectionConfig?: () => void
  /** 仅 1 个方向时也保持展示（例如平台工作台需要透出「我的收藏」或平台同步状态） */
  alwaysShow?: boolean
  /** 无方向时的提示文案（如央国企免登录全城浏览模式） */
  emptyLabel?: string
  /** 嵌入到一体化双层控台卡的顶层（无独立外框和阴影，避免多层卡片叠罗汉） */
  embedded?: boolean
  compact?: boolean
  showManageLink?: boolean
  className?: string
}

/**
 * 全站多方向「求职方向」主控切换胶囊条：
 * - 平台自选求职期望自动导入后立即在此可见可选，支持一键按方向切换洞察大盘与岗位列表；
 * - 可选集成「★ 我的收藏」快捷入口，统一取代以往喧宾夺主的关键词分流栏。
 */
export default function TrackFilterBar({
  platform,
  tracks,
  selectedTrackId,
  onSelect,
  activeScanningTrackId,
  boundTrackIds,
  platformSyncedMetaByTrackId,
  favoriteCount,
  favoriteActive = false,
  onToggleFavorite,
  onOpenCollectionConfig,
  alwaysShow = false,
  emptyLabel,
  embedded = false,
  compact = false,
  showManageLink = true,
  className = '',
}: Props) {
  const [expanded, setExpanded] = useState(false)
  const showFavoriteShortcut = Boolean(onToggleFavorite) && ((favoriteCount ?? 0) > 0 || favoriteActive)
  const hasPlatformSynced = Boolean(platformSyncedMetaByTrackId && Object.keys(platformSyncedMetaByTrackId).length > 0)
  const visibleTracks = useMemo(
    () => tracks.filter((track) => !track.baselineOnly),
    [tracks]
  )
  const boundIdSet = useMemo(() => (boundTrackIds ? new Set(boundTrackIds) : null), [boundTrackIds])

  const COLLAPSED_MAX_TRACKS = 6
  const { displayedTracks, hiddenCount } = useMemo(() => {
    if (expanded || visibleTracks.length <= COLLAPSED_MAX_TRACKS) {
      return { displayedTracks: visibleTracks, hiddenCount: 0 }
    }
    const chosenIds = new Set<number>()
    const tryAdd = (id: number) => {
      if (chosenIds.size < COLLAPSED_MAX_TRACKS) chosenIds.add(id)
    }
    if (selectedTrackId != null && visibleTracks.some((t) => t.id === selectedTrackId)) {
      tryAdd(selectedTrackId)
    }
    if (activeScanningTrackId != null && visibleTracks.some((t) => t.id === activeScanningTrackId)) {
      tryAdd(activeScanningTrackId)
    }
    // 优先保留有有效在招岗且已启用的方向，避免 0 岗方向挤占首屏
    for (const t of visibleTracks) {
      const boundOk = !boundIdSet || boundIdSet.has(t.id)
      if ((t.matchedJobCount || 0) > 0 && t.enabled && boundOk) tryAdd(t.id)
    }
    for (const t of visibleTracks) {
      if ((t.matchedJobCount || 0) > 0) tryAdd(t.id)
    }
    for (const t of visibleTracks) {
      const boundOk = !boundIdSet || boundIdSet.has(t.id)
      if (t.enabled && boundOk) tryAdd(t.id)
    }
    for (const t of visibleTracks) {
      tryAdd(t.id)
    }
    const picked = visibleTracks.filter((t) => chosenIds.has(t.id))
    return {
      displayedTracks: picked,
      hiddenCount: Math.max(0, visibleTracks.length - picked.length),
    }
  }, [expanded, visibleTracks, selectedTrackId, activeScanningTrackId, boundIdSet])

  if (visibleTracks.length <= 1 && !alwaysShow && !showFavoriteShortcut && !hasPlatformSynced) {
    return null
  }

  const totalCount = visibleTracks.reduce((sum, t) => sum + (t.matchedJobCount || 0), 0)
  const resolveCityForTrack = (t: JobTrack): string =>
    resolveTrackCity(t, platform, platformSyncedMetaByTrackId?.[t.id])
  const distinctCities = new Set(visibleTracks.map(resolveCityForTrack).filter(Boolean))
  const showCityPerPill = distinctCities.size > 1

  return (
    <div
      data-tour-anchor="platform-directions"
      className={`flex flex-wrap items-center gap-1 xl:gap-1.5 ${
        embedded
          ? 'px-3 xl:px-3.5 py-2 border-b border-slate-100 dark:border-white/[0.07] bg-slate-50/45 dark:bg-white/[0.015] rounded-t-2xl'
          : compact
          ? ''
          : 'rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-blacksection/80 px-3 py-2'
      } ${className}`}
    >
      {showManageLink ? (
        <Link
          href="/preferences"
          title={`前往「求职意向」管理全部求职方向（各方向累计有效在招 ${totalCount} 岗）`}
          className="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 -ml-1 text-[11px] font-semibold text-muted-foreground hover:text-teal-700 dark:hover:text-teal-300 hover:bg-teal-500/10 transition-colors mr-0.5 shrink-0"
        >
          <Briefcase className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
          <span>求职方向</span>
        </Link>
      ) : (
        <span className="inline-flex items-center gap-1 text-[11px] font-semibold text-muted-foreground mr-1 shrink-0">
          <Briefcase className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
          <span>求职方向</span>
        </span>
      )}

      {visibleTracks.length > 0 ? (
        <button
          type="button"
          aria-pressed={selectedTrackId === null && !favoriteActive}
          onClick={() => onSelect(null)}
          className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium border transition-all cursor-pointer ${
            selectedTrackId === null && !favoriteActive
              ? 'border-slate-800 dark:border-white bg-slate-800 dark:bg-white text-white dark:text-slate-900 shadow-xs'
              : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-foreground/80 hover:border-teal-400'
          }`}
        >
          <span>全部方向</span>
          <span
            className={`rounded-full px-1.5 py-0 text-[10px] tabular-nums ${
              selectedTrackId === null && !favoriteActive
                ? 'bg-white/20 text-white dark:bg-slate-900/15 dark:text-slate-900'
                : 'bg-slate-100 dark:bg-white/10 text-muted-foreground'
            }`}
          >
            {visibleTracks.length}
          </span>
        </button>
      ) : onOpenCollectionConfig && (
        <span className="text-xs text-muted-foreground">{emptyLabel || '暂无关联方向'}</span>
      )}

      {displayedTracks.map((track) => {
        const active = selectedTrackId === track.id
        const color = getTrackColorStyle(track.colorTag)
        const scanning = activeScanningTrackId != null && activeScanningTrackId === track.id
        const isBound = boundIdSet ? boundIdSet.has(track.id) && track.enabled : null
        const syncedMeta = platformSyncedMetaByTrackId?.[track.id]
        const trackCity = resolveCityForTrack(track)
        const cityHint = trackCity ? ` · 定位：${trackCity}` : ''
        const syncedSuffix = syncedMeta
          ? ` · 来自${syncedMeta.platformLabel}自选${syncedMeta.salaryDesc ? ` (${syncedMeta.salaryDesc})` : ''}`
          : ''
        const titleHint = scanning
          ? `${track.name}${cityHint}${syncedSuffix} · 正在扫描此方向（当前有效在招 ${track.matchedJobCount} 岗）`
          : isBound === true
          ? `${track.name}${cityHint}${syncedSuffix} · 已启用本平台采集（当前有效在招 ${track.matchedJobCount} 岗）`
          : isBound === false
          ? `${track.name}${cityHint}${syncedSuffix} · 未启用本平台采集，可在「平台配置」开启（当前有效在招 ${track.matchedJobCount} 岗）`
          : `${track.name}${cityHint}${syncedSuffix} · 当前有效在招 ${track.matchedJobCount} 岗`
        return (
          <button
            key={track.id}
            type="button"
            aria-pressed={active && !favoriteActive}
            onClick={() => onSelect(track.id)}
            title={titleHint}
            className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium border transition-all cursor-pointer ${
              active
                ? color.activePill
                : scanning
                ? 'border-teal-500/80 bg-teal-500/[0.08] text-teal-900 dark:text-teal-100 hover:border-teal-500'
                : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-foreground/85 hover:border-teal-400'
            } ${scanning ? 'ring-2 ring-teal-500/45 shadow-xs' : ''} ${
              !active && !scanning && (!track.enabled || isBound === false) ? 'opacity-65' : ''
            }`}
          >
            {scanning ? (
              <Radar
                className={`h-3 w-3 shrink-0 animate-spin ${
                  active ? 'text-white' : 'text-teal-600 dark:text-teal-400'
                }`}
              />
            ) : (
              <span
                className={`h-2 w-2 rounded-full shrink-0 ${
                  active ? 'bg-white' : color.dot
                }`}
              />
            )}
            <span className="max-w-[136px] truncate">{track.name}</span>
            {showCityPerPill && trackCity && (
              <span className={`text-[10.5px] shrink-0 ${active ? 'text-white/80' : 'text-muted-foreground'}`}>
                · {trackCity}
              </span>
            )}
            {scanning && (
              <span
                className={`rounded-full px-1.5 py-0 text-[10px] font-semibold shrink-0 ${
                  active
                    ? 'bg-white/25 text-white'
                    : 'bg-teal-500/15 text-teal-700 dark:text-teal-300'
                }`}
              >
                扫描中
              </span>
            )}
            <span
              className={`rounded-full px-1.5 py-0 text-[10px] tabular-nums ${
                active
                  ? 'bg-white/20 text-white'
                  : 'bg-slate-100 dark:bg-white/10 text-muted-foreground'
              }`}
            >
              {track.matchedJobCount}
            </span>
          </button>
        )
      })}

      {visibleTracks.length > COLLAPSED_MAX_TRACKS && (
        <button
          type="button"
          aria-expanded={expanded}
          onClick={() => setExpanded((v) => !v)}
          title={expanded ? '收起其余求职方向，保留首屏清爽' : `展开其余 ${hiddenCount} 个求职方向`}
          className="inline-flex items-center gap-1 rounded-full border border-dashed border-slate-300/90 dark:border-white/20 bg-slate-50/75 dark:bg-white/[0.04] px-2.5 py-1 text-xs font-medium text-muted-foreground hover:border-teal-400 hover:text-foreground transition-colors cursor-pointer shrink-0"
        >
          {expanded ? (
            <>
              <span>收起</span>
              <ChevronUp className="h-3 w-3 shrink-0" />
            </>
          ) : (
            <>
              <span>更多</span>
              <span className="tabular-nums text-[10.5px]">+{hiddenCount}</span>
              <ChevronDown className="h-3 w-3 shrink-0" />
            </>
          )}
        </button>
      )}

      {showFavoriteShortcut && (
        <>
          <span className="h-4 w-px bg-slate-200 dark:bg-white/15 mx-0.5 shrink-0" />
          <button
            type="button"
            onClick={onToggleFavorite}
            title="快速查看在招聘平台点击「感兴趣 / 收藏」的在招岗位"
            className={`inline-flex items-center gap-1 rounded-full px-2.5 py-1 text-xs font-medium border transition-all cursor-pointer ${
              favoriteActive
                ? 'border-amber-500 bg-amber-500 text-white shadow-xs'
                : 'border-amber-300/80 dark:border-amber-500/35 bg-amber-50/80 dark:bg-amber-500/10 text-amber-800 dark:text-amber-300 hover:border-amber-400'
            }`}
          >
            <Star className={`h-3 w-3 shrink-0 ${favoriteActive ? 'fill-white' : 'fill-amber-500/80 dark:fill-amber-400'}`} />
            <span>我的收藏</span>
            {favoriteCount != null && (
              <span
                className={`rounded-full px-1.5 py-0 text-[10px] tabular-nums ${
                  favoriteActive
                    ? 'bg-white/25 text-white'
                    : 'bg-amber-500/15 text-amber-900 dark:text-amber-200'
                }`}
              >
                {favoriteCount}
              </span>
            )}
          </button>
        </>
      )}
    </div>
  )
}
