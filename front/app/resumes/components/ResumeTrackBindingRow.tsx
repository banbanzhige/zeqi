'use client'

import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { Check, ChevronDown, Loader2, Plus, Tag, X } from 'lucide-react'
import { InfoTip } from '@/components/ui/tooltip'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { isImeSafeEnter } from '@/lib/utils'
import {
  JobTrack,
  TRACK_PLATFORM_OPTIONS,
  getTrackColorStyle,
} from '@/app/preferences/components/job-track-types'

const PLATFORM_SHORT_MAP: Record<string, string> = Object.fromEntries(
  TRACK_PLATFORM_OPTIONS.map((p) => [p.code, p.short])
)

type Props = {
  resumeId: number
  tracks: JobTrack[]
  roleTags: string[]
  busyTrackId?: number | null
  borderless?: boolean
  onToggleTrackBinding: (track: JobTrack, bind: boolean) => Promise<void> | void
  onAddCustomTag: (tag: string) => Promise<void> | void
  onRemoveCustomTag: (tag: string) => Promise<void> | void
}

/**
 * 简历母版「适用求职方向」真实双向绑定条：
 * - 直接展示与操作真实 JobTrack（含 Boss 等平台自动同步的自选意向），勾选即实时写入 JobTrack.resumeId；
 * - 历史自定义手写标签降级为轻灰辅标，并在下拉面板底部保留添加入口，不丢失旧数据。
 */
export default function ResumeTrackBindingRow({
  resumeId,
  tracks,
  roleTags,
  busyTrackId = null,
  borderless = false,
  onToggleTrackBinding,
  onAddCustomTag,
  onRemoveCustomTag,
}: Props) {
  const [open, setOpen] = useState(false)
  const [customInput, setCustomInput] = useState('')
  const triggerRef = useRef<HTMLButtonElement | null>(null)
  const popoverRef = useRef<HTMLDivElement | null>(null)
  const [menuPos, setMenuPos] = useState<{ top: number; left: number; placeAbove: boolean } | null>(null)

  const boundTracks = useMemo(
    () => tracks.filter((t) => t.resumeId === resumeId),
    [tracks, resumeId]
  )
  const boundNameSet = useMemo(
    () => new Set(boundTracks.map((t) => t.name.trim().toLowerCase())),
    [boundTracks]
  )
  const visibleCustomTags = useMemo(
    () => (roleTags || []).filter((tag) => !boundNameSet.has(tag.trim().toLowerCase())),
    [roleTags, boundNameSet]
  )

  const updatePos = () => {
    const rect = triggerRef.current?.getBoundingClientRect()
    if (!rect) return
    const width = 320
    const approxHeight = 320
    const pad = 12
    const spaceBelow = window.innerHeight - rect.bottom - pad
    const placeAbove = spaceBelow < 220 && rect.top > approxHeight
    const left = Math.max(pad, Math.min(window.innerWidth - width - pad, rect.left))
    setMenuPos({
      top: placeAbove ? rect.top - 6 : rect.bottom + 6,
      left,
      placeAbove,
    })
  }

  useLayoutEffect(() => {
    if (!open) {
      setMenuPos(null)
      return
    }
    updatePos()
    const onOutside = (e: MouseEvent) => {
      const target = e.target as Node
      if (triggerRef.current?.contains(target) || popoverRef.current?.contains(target)) return
      setOpen(false)
    }
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false)
    }
    const onReposition = () => updatePos()
    document.addEventListener('mousedown', onOutside)
    window.addEventListener('keydown', onKey)
    window.addEventListener('scroll', onReposition, true)
    window.addEventListener('resize', onReposition)
    return () => {
      document.removeEventListener('mousedown', onOutside)
      window.removeEventListener('keydown', onKey)
      window.removeEventListener('scroll', onReposition, true)
      window.removeEventListener('resize', onReposition)
    }
  }, [open])

  useEffect(() => {
    setOpen(false)
    setCustomInput('')
  }, [resumeId])

  const submitCustomTag = async () => {
    const cleaned = customInput.trim()
    if (!cleaned) return
    await onAddCustomTag(cleaned)
    setCustomInput('')
  }

  return (
    <div
      className={`flex flex-wrap items-center gap-1.5 ${
        borderless ? '' : 'pt-2.5 border-t border-border/60'
      }`}
    >
      <span className="inline-flex items-center gap-1 text-[11px] text-muted-foreground mr-0.5 shrink-0">
        <Tag className="h-3 w-3" />
        <span>适用方向</span>
        <InfoTip
          maxWidth={320}
          content="勾选关联你的真实求职方向（含平台同步自选意向）后，对应方向在评分与投递时将自动使用本母版，并与「求职意向」页双向实时同步。"
        />
        <span>：</span>
      </span>

      {/* 已真实绑定的求职方向彩色胶囊 */}
      {boundTracks.map((track) => {
        const color = getTrackColorStyle(track.colorTag)
        const platformsText = (track.platforms || [])
          .map((code) => PLATFORM_SHORT_MAP[code] || code)
          .join('/')
        const busy = busyTrackId === track.id
        return (
          <span
            key={track.id}
            title={
              platformsText
                ? `已关联「${track.name}」（生效平台：${platformsText}）· 点击 × 可取消关联`
                : `已关联「${track.name}」· 点击 × 可取消关联`
            }
            className="inline-flex items-center gap-1.5 rounded-lg border border-primary/25 bg-primary/10 px-2.5 py-0.5 text-[11px] font-medium text-primary"
          >
            <span className={`h-1.5 w-1.5 rounded-full shrink-0 ${color.dot}`} />
            <span className="max-w-[140px] truncate">{track.name}</span>
            {(track.platforms?.length ?? 0) > 0 && (
              <span className="inline-flex items-center gap-0.5 border-l border-primary/25 pl-1.5 shrink-0">
                {(track.platforms || []).slice(0, 4).map((code) => (
                  <PlatformBrandLogo
                    key={code}
                    platform={code}
                    className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                  />
                ))}
                {(track.platforms?.length ?? 0) > 4 && (
                  <span className="text-[10px] opacity-75">+{track.platforms!.length - 4}</span>
                )}
              </span>
            )}
            <button
              type="button"
              disabled={busy}
              onClick={() => void onToggleTrackBinding(track, false)}
              className="opacity-65 hover:opacity-100 transition-opacity cursor-pointer disabled:opacity-40"
              aria-label={`取消关联求职方向 ${track.name}`}
            >
              {busy ? <Loader2 className="h-2.5 w-2.5 animate-spin" /> : <X className="h-2.5 w-2.5" />}
            </button>
          </span>
        )
      })}

      {/* 历史/自定义补充备注标签（轻灰辅标，避免与真实方向混淆） */}
      {visibleCustomTags.map((tag) => (
        <span
          key={tag}
          title="自定义备注标签（仅作归档标记，如需投递路由请关联上方求职方向）"
          className="inline-flex items-center gap-1 rounded-full border border-slate-200/90 dark:border-white/15 bg-slate-50/80 dark:bg-white/[0.04] px-2 py-0.5 text-[11px] text-muted-foreground"
        >
          <span className="opacity-60">#</span>
          <span className="privacy-mask">{tag}</span>
          <button
            type="button"
            onClick={() => void onRemoveCustomTag(tag)}
            className="opacity-65 hover:opacity-100 hover:text-foreground transition-opacity cursor-pointer"
            aria-label="移除备注标签"
          >
            <X className="h-2.5 w-2.5" />
          </button>
        </span>
      ))}

      {/* 下拉多选关联求职方向按钮 */}
      <button
        ref={triggerRef}
        type="button"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
        className={`inline-flex h-6 items-center gap-1 rounded-lg border border-dashed px-2.5 text-[11px] font-medium transition-colors cursor-pointer shrink-0 ${
          open
            ? 'border-primary bg-primary/10 text-primary'
            : 'border-primary/40 bg-primary/[0.04] text-primary hover:bg-primary/10 hover:border-primary/65'
        }`}
      >
        <Plus className="h-3 w-3 shrink-0" />
        <span>关联求职方向</span>
        <ChevronDown className={`h-3 w-3 opacity-80 transition-transform ${open ? 'rotate-180' : ''}`} />
      </button>

      {open && menuPos && typeof document !== 'undefined' && createPortal(
        <div
          ref={popoverRef}
          style={{
            top: `${menuPos.top}px`,
            left: `${menuPos.left}px`,
            transform: menuPos.placeAbove ? 'translateY(-100%)' : undefined,
          }}
          className="fixed z-[9999] w-80 rounded-2xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#1a2232] shadow-xl p-2 space-y-2 animate-in fade-in zoom-in-95 duration-150"
        >
          <div className="px-2 pt-1 pb-1.5 border-b border-slate-100 dark:border-white/10">
            <div className="text-xs font-semibold text-foreground">关联适用求职方向</div>
            <div className="text-[11px] text-muted-foreground mt-0.5">
              勾选后立即与「求职意向」及各平台投递路由双向同步
            </div>
          </div>

          {tracks.length === 0 ? (
            <div className="px-2.5 py-3 text-xs text-muted-foreground text-center">
              暂无求职方向，可在「求职意向」新建或从 Boss 同步自选期望
            </div>
          ) : (
            <div className="max-h-56 overflow-y-auto space-y-1 pr-0.5">
              {tracks.map((track) => {
                const isBoundHere = track.resumeId === resumeId
                const boundElsewhere = track.resumeId != null && track.resumeId !== resumeId
                const color = getTrackColorStyle(track.colorTag)
                const busy = busyTrackId === track.id
                const platforms = (track.platforms || []).map((code) => PLATFORM_SHORT_MAP[code] || code)
                return (
                  <button
                    key={track.id}
                    type="button"
                    disabled={busy}
                    onClick={() => void onToggleTrackBinding(track, !isBoundHere)}
                    className={`w-full flex items-center justify-between gap-2 rounded-xl px-2.5 py-2 text-left transition-colors cursor-pointer disabled:opacity-60 ${
                      isBoundHere
                        ? 'bg-[#00BEBD]/10 text-foreground'
                        : 'hover:bg-slate-50 dark:hover:bg-white/[0.05] text-foreground/90'
                    }`}
                  >
                    <div className="flex items-center gap-2 min-w-0">
                      <span
                        className={`inline-flex h-4 w-4 shrink-0 items-center justify-center rounded border transition-colors ${
                          isBoundHere
                            ? 'border-primary bg-primary text-primary-foreground'
                            : 'border-slate-300 dark:border-white/25 bg-white dark:bg-transparent'
                        }`}
                      >
                        {busy ? (
                          <Loader2 className="h-2.5 w-2.5 animate-spin" />
                        ) : isBoundHere ? (
                          <Check className="h-2.5 w-2.5 stroke-[3]" />
                        ) : null}
                      </span>
                      <span className={`h-2 w-2 rounded-full shrink-0 ${color.dot}`} />
                      <div className="min-w-0">
                        <div className="text-xs font-medium truncate">{track.name}</div>
                        {platforms.length > 0 && (
                          <div className="text-[10.5px] text-muted-foreground truncate">
                            {platforms.join(' · ')}
                          </div>
                        )}
                      </div>
                    </div>

                    {isBoundHere ? (
                      <span className="rounded-full bg-[#00BEBD]/15 text-[#007a79] dark:text-[#2dd4bf] px-2 py-0.5 text-[10px] font-medium shrink-0">
                        已关联
                      </span>
                    ) : boundElsewhere ? (
                      <span
                        title="点击后将该方向切换绑定至当前母版"
                        className="rounded-full bg-amber-500/12 text-amber-700 dark:text-amber-300 px-2 py-0.5 text-[10px] shrink-0"
                      >
                        已绑他版
                      </span>
                    ) : (
                      <span className="text-[10px] text-muted-foreground/70 shrink-0">未绑专属</span>
                    )}
                  </button>
                )
              })}
            </div>
          )}

          {/* 底部保留轻量自定义备注标签入口 */}
          <div className="pt-2 border-t border-slate-100 dark:border-white/10 px-1 space-y-1">
            <div className="text-[10.5px] text-muted-foreground px-1">补充自定义备注标签（可选）</div>
            <div className="flex items-center gap-1.5">
              <input
                value={customInput}
                onChange={(e) => setCustomInput(e.target.value)}
                onKeyDown={(e) => {
                  if (isImeSafeEnter(e)) {
                    e.preventDefault()
                    void submitCustomTag()
                  }
                }}
                placeholder="如：大促操盘 / 备选方向"
                aria-label="自定义备注标签"
                className="h-7 flex-1 min-w-0 rounded-lg border border-slate-200 dark:border-white/15 bg-slate-50/70 dark:bg-white/5 px-2.5 text-[11.5px] outline-none focus:border-teal-500 focus:bg-white dark:focus:bg-white/10 privacy-mask"
              />
              <button
                type="button"
                disabled={!customInput.trim()}
                onClick={() => void submitCustomTag()}
                className="inline-flex h-7 items-center gap-0.5 rounded-lg bg-primary hover:bg-primary/90 text-primary-foreground px-2.5 text-[11px] font-medium disabled:opacity-40 transition-colors cursor-pointer shrink-0"
              >
                <Plus className="h-3 w-3" />
                添加
              </button>
            </div>
          </div>
        </div>,
        document.body
      )}
    </div>
  )
}
