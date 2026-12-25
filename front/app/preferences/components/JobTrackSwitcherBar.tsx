'use client'

import { useEffect, useMemo, useRef, useState } from 'react'
import { Check, ChevronDown, ChevronUp, Pencil, Plus, Search } from 'lucide-react'
import { Input } from '@/components/ui/input'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { isImeSafeEnter } from '@/lib/utils'
import DeleteTrackAction from './DeleteTrackAction'
import {
  JobTrack,
  TRACK_COLOR_LIST,
  getTrackColorStyle,
  summarizeTrackSource,
} from './job-track-types'

type Props = {
  tracks: JobTrack[]
  selectedTrackId: number | null
  activeNameDraft?: string
  activeColorDraft?: string
  renamePopoverOpen: boolean
  busyAction?: string | null
  onDeleteTrack: (track: JobTrack) => void
  onSelectTrack: (trackId: number) => void
  onOpenCreateModal: () => void
  onToggleRenamePopover: (open: boolean) => void
  onChangeName: (name: string) => void
  onChangeColor: (colorTag: string) => void
}

/**
 * 嵌入顶部头卡第一行的轻量岗位切换胶囊组：
 * - 当前选中胶囊内集成「重命名 / 换色标」小浮层，消灭下方重复名称框
 * - 紧随其后提供唯一的「+ 新建」入口
 */
export default function JobTrackSwitcherBar({
  tracks,
  selectedTrackId,
  activeNameDraft,
  activeColorDraft,
  renamePopoverOpen,
  busyAction,
  onDeleteTrack,
  onSelectTrack,
  onOpenCreateModal,
  onToggleRenamePopover,
  onChangeName,
  onChangeColor,
}: Props) {
  const selectedTrack = tracks.find((t) => t.id === selectedTrackId)
  const popoverRef = useRef<HTMLDivElement>(null)
  const nameInputRef = useRef<HTMLInputElement>(null)
  const [expanded, setExpanded] = useState(false)

  const COLLAPSED_MAX_TRACKS = 7
  const { displayedTracks, hiddenCount } = useMemo(() => {
    if (expanded || tracks.length <= COLLAPSED_MAX_TRACKS) {
      return { displayedTracks: tracks, hiddenCount: 0 }
    }
    const chosenIds = new Set<number>()
    const tryAdd = (id: number) => {
      if (chosenIds.size < COLLAPSED_MAX_TRACKS) chosenIds.add(id)
    }
    if (selectedTrack) tryAdd(selectedTrack.id)
    for (const t of tracks) {
      if (t.isDefault) tryAdd(t.id)
    }
    for (const t of tracks) {
      if ((t.matchedJobCount || 0) > 0 && t.enabled) tryAdd(t.id)
    }
    for (const t of tracks) {
      if ((t.matchedJobCount || 0) > 0) tryAdd(t.id)
    }
    for (const t of tracks) {
      tryAdd(t.id)
    }
    const picked = tracks.filter((t) => chosenIds.has(t.id))
    return {
      displayedTracks: picked,
      hiddenCount: Math.max(0, tracks.length - picked.length),
    }
  }, [expanded, tracks, selectedTrack])

  useEffect(() => {
    if (!renamePopoverOpen) return
    const timer = window.setTimeout(() => {
      nameInputRef.current?.focus()
      nameInputRef.current?.select()
    }, 10)
    const handleOutside = (e: MouseEvent) => {
      if (!popoverRef.current?.contains(e.target as Node)) {
        onToggleRenamePopover(false)
      }
    }
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onToggleRenamePopover(false)
    }
    document.addEventListener('mousedown', handleOutside)
    document.addEventListener('keydown', handleKey)
    return () => {
      window.clearTimeout(timer)
      document.removeEventListener('mousedown', handleOutside)
      document.removeEventListener('keydown', handleKey)
    }
  }, [renamePopoverOpen, onToggleRenamePopover])

  return (
    <div className="flex flex-wrap items-center gap-1.5 min-w-0">
      {displayedTracks.map((track) => {
        const active = track.id === selectedTrack?.id
        const effectiveColor = active && activeColorDraft ? activeColorDraft : track.colorTag
        const effectiveName = active && activeNameDraft !== undefined ? activeNameDraft : track.name
        const color = getTrackColorStyle(effectiveColor)
        const source = summarizeTrackSource(track)
        const isPlatformSynced = source.kind === 'platform_synced'

        if (active) {
          return (
            <div key={track.id} ref={popoverRef} className="relative inline-flex items-center">
              <div
                className={`inline-flex h-8 items-center gap-1.5 rounded-full border pl-3 pr-1.5 text-xs font-semibold transition-all ${color.border} bg-teal-500/10 dark:bg-teal-500/15 text-foreground shadow-xs`}
              >
                <button
                  type="button"
                  onClick={() => onToggleRenamePopover(!renamePopoverOpen)}
                  title="点击重命名或更换标识色"
                  className="inline-flex items-center gap-1.5 min-w-0"
                >
                  <span className={`h-2 w-2 rounded-full shrink-0 ${color.dot}`} />
                  <span className="max-w-[140px] truncate">{effectiveName || track.name}</span>
                </button>
                {track.matchedJobCount > 0 && (
                  <span className="rounded-full bg-white/80 dark:bg-white/10 px-1.5 py-0 text-[10px] font-medium tabular-nums text-muted-foreground">
                    {track.matchedJobCount}
                  </span>
                )}
                {isPlatformSynced ? (
                  <span
                    title={source.badgeLabel}
                    className="inline-flex items-center gap-0.5 shrink-0"
                  >
                    {source.sourcePlatforms.map((plat) => (
                      <PlatformBrandLogo
                        key={plat}
                        platform={plat}
                        className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                      />
                    ))}
                  </span>
                ) : (
                  <span
                    title={source.badgeLabel}
                    className="inline-flex h-4 w-4 items-center justify-center rounded-full bg-white/75 dark:bg-white/10 text-muted-foreground shrink-0"
                  >
                    <Search className="h-2.5 w-2.5" />
                  </span>
                )}
                {tracks.length > 1 && track.isDefault && (
                  <span className="rounded bg-emerald-500/15 px-1 py-0 text-[10px] font-medium text-emerald-700 dark:text-emerald-300">
                    默认
                  </span>
                )}
                {!track.enabled && (
                  <span className="rounded bg-slate-200 dark:bg-slate-800 px-1 py-0 text-[10px] text-muted-foreground">
                    暂停
                  </span>
                )}
                <button
                  type="button"
                  onClick={() => onToggleRenamePopover(!renamePopoverOpen)}
                  title="重命名 / 换色标"
                  aria-label="重命名或更换岗位标识色"
                  className="ml-0.5 inline-flex h-5 w-5 items-center justify-center rounded-full text-muted-foreground hover:bg-black/5 dark:hover:bg-white/10 hover:text-foreground transition-colors"
                >
                  <Pencil className="h-3 w-3" />
                </button>
              </div>

              {renamePopoverOpen && (
                <div className="absolute left-0 top-10 z-40 w-64 rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-[#1a2130] p-3 shadow-xl space-y-3">
                  <div className="space-y-1">
                    <label className="text-[11px] font-semibold text-muted-foreground">岗位名称</label>
                    <Input
                      ref={nameInputRef}
                      autoComplete="off"
                      value={effectiveName}
                      onChange={(e) => onChangeName(e.target.value)}
                      onKeyDown={(e) => {
                        if (isImeSafeEnter(e)) onToggleRenamePopover(false)
                      }}
                      maxLength={36}
                      placeholder="输入求职岗位名称"
                      className="h-8 text-xs font-medium bg-slate-50/70 dark:bg-white/5"
                    />
                  </div>
                  <div className="space-y-1.5">
                    <div className="text-[11px] font-semibold text-muted-foreground">标识色</div>
                    <div className="flex items-center justify-between gap-1.5">
                      <div className="flex items-center gap-1.5">
                        {TRACK_COLOR_LIST.map((c) => {
                          const picked = effectiveColor === c.key
                          return (
                            <button
                              key={c.key}
                              type="button"
                              onClick={() => onChangeColor(c.key)}
                              title={c.label}
                              className={`h-5 w-5 rounded-full flex items-center justify-center transition-transform ${c.dot} ${
                                picked ? 'ring-2 ring-offset-1 ring-foreground scale-110' : 'opacity-70 hover:opacity-100'
                              }`}
                            >
                              {picked && <Check className="h-3 w-3 text-white" />}
                            </button>
                          )
                        })}
                      </div>
                      <button
                        type="button"
                        onClick={() => onToggleRenamePopover(false)}
                        className="rounded-lg bg-teal-600 hover:bg-teal-700 px-2.5 py-1 text-[11px] font-medium text-white transition-colors"
                      >
                        确定
                      </button>
                    </div>
                  </div>
                  {tracks.length > 1 && (
                    <div className="border-t border-slate-200 pt-2 dark:border-white/10">
                      <DeleteTrackAction
                        disabled={Boolean(busyAction)}
                        onClick={() => {
                          onToggleRenamePopover(false)
                          onDeleteTrack(track)
                        }}
                      />
                    </div>
                  )}
                </div>
              )}
            </div>
          )
        }

        return (
          <button
            key={track.id}
            type="button"
            onClick={() => onSelectTrack(track.id)}
            className={`inline-flex h-8 items-center gap-1.5 rounded-full border border-slate-200/85 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.03] px-3 text-xs text-muted-foreground hover:text-foreground hover:border-teal-400/50 transition-all ${
              !track.enabled ? 'opacity-60' : ''
            }`}
          >
            <span className={`h-2 w-2 rounded-full shrink-0 ${color.dot}`} />
            <span className="max-w-[130px] truncate">{track.name}</span>
            {track.matchedJobCount > 0 && (
              <span className="rounded-full bg-slate-200/70 dark:bg-white/10 px-1.5 py-0 text-[10px] font-medium tabular-nums text-muted-foreground">
                {track.matchedJobCount}
              </span>
            )}
            {isPlatformSynced ? (
              <span
                title={source.badgeLabel}
                className="inline-flex items-center gap-0.5 shrink-0"
              >
                {source.sourcePlatforms.map((plat) => (
                  <PlatformBrandLogo
                    key={plat}
                    platform={plat}
                    className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                  />
                ))}
              </span>
            ) : (
              <span
                title={source.badgeLabel}
                className="inline-flex h-4 w-4 items-center justify-center rounded-full bg-slate-200/70 dark:bg-white/10 text-muted-foreground shrink-0"
              >
                <Search className="h-2.5 w-2.5" />
              </span>
            )}
            {tracks.length > 1 && track.isDefault && (
              <span className="rounded bg-emerald-500/15 px-1 py-0 text-[10px] font-medium text-emerald-700 dark:text-emerald-300">
                默认
              </span>
            )}
            {!track.enabled && (
              <span className="rounded bg-slate-200 dark:bg-slate-800 px-1 py-0 text-[10px] text-muted-foreground">
                暂停
              </span>
            )}
          </button>
        )
      })}

      {tracks.length > COLLAPSED_MAX_TRACKS && (
        <button
          type="button"
          aria-expanded={expanded}
          onClick={() => setExpanded((v) => !v)}
          title={expanded ? '收起其余求职方向' : `展开其余 ${hiddenCount} 个求职方向`}
          className="inline-flex h-8 items-center gap-1 rounded-full border border-dashed border-slate-300/90 dark:border-white/20 bg-slate-50/75 dark:bg-white/[0.04] px-2.5 text-xs font-medium text-muted-foreground hover:border-teal-400 hover:text-foreground transition-colors cursor-pointer shrink-0"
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

      <button
        type="button"
        onClick={onOpenCreateModal}
        disabled={Boolean(busyAction)}
        title="新建自定义求职方向（纯关键词搜索），独立配置画像与绑定简历"
        className="inline-flex h-8 items-center gap-1 rounded-full border border-dashed border-teal-500/45 bg-transparent hover:bg-teal-500/10 px-2.5 text-xs font-medium text-teal-700 dark:text-teal-300 transition-colors disabled:opacity-50"
      >
        <Plus className="h-3.5 w-3.5" />
        <span>新建</span>
      </button>
    </div>
  )
}
