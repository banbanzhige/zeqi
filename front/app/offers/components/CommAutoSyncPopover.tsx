'use client'

import { useEffect, useRef, useState } from 'react'
import { Clock, Loader2, ShieldCheck } from 'lucide-react'
import { Switch } from '@/components/ui/switch'
import { FLOATING_SECONDARY_BTN_CLASS } from '@/app/components/FloatingTopBar'
import type { CommAutoSyncConfig } from '@/lib/offers-badge'

export const COMM_AUTO_SYNC_INTERVAL_OPTIONS = [15, 30, 60, 120] as const
export const COMM_AUTO_SYNC_ACTIVE_HOURS_OPTIONS = [
  { value: '08:00-23:00', label: '08:00-23:00（推荐）' },
  { value: '09:00-21:00', label: '09:00-21:00（白天）' },
  { value: '00:00-23:59', label: '全天' },
] as const

const INTERVAL_OPTIONS = COMM_AUTO_SYNC_INTERVAL_OPTIONS
const ACTIVE_HOURS_OPTIONS = COMM_AUTO_SYNC_ACTIVE_HOURS_OPTIONS

type Props = {
  config: CommAutoSyncConfig
  saving: boolean
  ready: boolean
  deferredHint?: string | null
  hasDeferredSync?: boolean
  onReload: () => void
  onSave: (patch: Partial<CommAutoSyncConfig>) => Promise<void> | void
}

export default function CommAutoSyncPopover({
  config,
  saving,
  ready,
  deferredHint,
  hasDeferredSync = false,
  onReload,
  onSave,
}: Props) {
  const [open, setOpen] = useState(false)
  const containerRef = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    if (!open) return
    const onPointerDown = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false)
      }
    }
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false)
    }
    document.addEventListener('mousedown', onPointerDown)
    document.addEventListener('keydown', onKeyDown)
    return () => {
      document.removeEventListener('mousedown', onPointerDown)
      document.removeEventListener('keydown', onKeyDown)
    }
  }, [open])

  const anyEnabled = ready && (config.syncAfterScan || config.syncOnPageOpen || config.periodicEnabled)

  const patch = (partial: Partial<CommAutoSyncConfig>) => {
    if (ready && !saving) void onSave(partial)
  }

  return (
    <div className="relative" ref={containerRef}>
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        aria-expanded={open}
        aria-label="配置自动拉取策略"
        className={`inline-flex h-9 items-center gap-1.5 px-3 text-xs font-medium cursor-pointer whitespace-nowrap transition-colors ${FLOATING_SECONDARY_BTN_CLASS}`}
      >
        <span
          className={`h-2 w-2 rounded-full shrink-0 ${
            hasDeferredSync
              ? 'bg-amber-500'
              : anyEnabled
              ? 'bg-emerald-500'
              : 'bg-slate-300 dark:bg-slate-600'
          }`}
        />
        <Clock className="h-3.5 w-3.5 text-muted-foreground shrink-0" />
        <span>{hasDeferredSync ? '自动拉取 · 已顺延' : '自动拉取'}</span>
        {saving && <Loader2 className="h-3 w-3 animate-spin text-primary" />}
      </button>

      {open && (
        <div className="absolute right-0 top-11 z-50 w-80 max-w-[calc(100vw-2rem)] rounded-2xl border border-slate-200/90 dark:border-white/15 bg-white dark:bg-[#171d29] shadow-2xl p-4 space-y-3.5 text-xs">
          <div className="flex items-center justify-between gap-2 pb-2 border-b border-slate-100 dark:border-white/[0.08]">
            <div>
              <div className="font-semibold text-foreground">自动只读拉取策略</div>
              <div className="text-[11px] text-muted-foreground mt-0.5">
                仅同步已在线平台，绝不唤醒待命休眠会话
              </div>
            </div>
            <ShieldCheck className="h-4 w-4 text-teal-600 dark:text-teal-400 shrink-0" />
          </div>

          {!ready && (
            <button type="button" onClick={onReload} className="text-xs text-primary hover:underline">
              重新读取自动拉取策略
            </button>
          )}
          <div className="space-y-3">
            <label className="flex items-start justify-between gap-3 cursor-pointer">
              <div className="space-y-0.5">
                <div className="font-medium text-foreground">扫岗完成后顺手拉取</div>
                <div className="text-[11px] text-muted-foreground leading-4">
                  平台扫岗结束热态顺带检查一次，几乎零额外风控
                </div>
              </div>
              <Switch
                size="sm"
                checked={config.syncAfterScan}
                disabled={saving || !ready}
                onCheckedChange={(v) => patch({ syncAfterScan: v })}
              />
            </label>

            <label className="flex items-start justify-between gap-3 cursor-pointer">
              <div className="space-y-0.5">
                <div className="font-medium text-foreground">进页静默补拉</div>
                <div className="text-[11px] text-muted-foreground leading-4">
                  打开「面试与 Offer」页时，超间隔的在线平台自动刷新
                </div>
              </div>
              <Switch
                size="sm"
                checked={config.syncOnPageOpen}
                disabled={saving || !ready}
                onCheckedChange={(v) => patch({ syncOnPageOpen: v })}
              />
            </label>

            <label className="flex items-start justify-between gap-3 cursor-pointer">
              <div className="space-y-0.5">
                <div className="font-medium text-foreground">后台低频定时拉取</div>
                <div className="text-[11px] text-muted-foreground leading-4">
                  常驻定时巡检已在线平台，发现新回复实时更新侧边栏气泡
                </div>
              </div>
              <Switch
                size="sm"
                checked={config.periodicEnabled}
                disabled={saving || !ready}
                onCheckedChange={(v) => patch({ periodicEnabled: v })}
              />
            </label>

            <label className="flex items-start justify-between gap-3 cursor-pointer pt-2 border-t border-slate-100 dark:border-white/[0.08]">
              <div className="space-y-0.5">
                <div className="font-medium text-foreground">不打扰模式（防抢焦点）</div>
                <div className="text-[11px] text-muted-foreground leading-4">
                  检测到正在招聘浏览器看岗或聊天时自动顺延，空闲后再后台静默拉取
                </div>
              </div>
              <Switch
                size="sm"
                checked={config.avoidInterruptingUser !== false}
                disabled={saving || !ready}
                onCheckedChange={(v) => patch({ avoidInterruptingUser: v })}
              />
            </label>
          </div>

          <div className="space-y-2 pt-2 border-t border-slate-100 dark:border-white/[0.08]">
            <div className="text-[11px] font-medium text-muted-foreground">最小自动拉取间隔</div>
            <div className="grid grid-cols-4 gap-1.5">
              {INTERVAL_OPTIONS.map((min) => {
                const active = config.intervalMinutes === min
                return (
                  <button
                    key={min}
                    type="button"
                    disabled={saving || !ready}
                    onClick={() => patch({ intervalMinutes: min })}
                    className={`rounded-lg border py-1 text-[11px] font-medium transition-colors cursor-pointer ${
                      active
                        ? 'border-primary bg-primary/12 text-primary font-semibold'
                        : 'border-slate-200 dark:border-white/12 text-muted-foreground hover:text-foreground'
                    }`}
                  >
                    {min} 分钟
                  </button>
                )
              })}
            </div>
          </div>

          {config.periodicEnabled && (
            <div className="space-y-1.5">
              <div className="text-[11px] font-medium text-muted-foreground">定时活跃时段（避开深夜）</div>
              <div className="flex flex-wrap gap-1.5">
                {ACTIVE_HOURS_OPTIONS.map((opt) => {
                  const active = (config.activeHours || '08:00-23:00') === opt.value
                  return (
                    <button
                      key={opt.value}
                      type="button"
                      disabled={saving || !ready}
                      onClick={() => patch({ activeHours: opt.value })}
                      className={`rounded-lg border px-2 py-1 text-[11px] transition-colors cursor-pointer ${
                        active
                          ? 'border-primary bg-primary/12 text-primary font-medium'
                          : 'border-slate-200 dark:border-white/12 text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      {opt.label}
                    </button>
                  )
                })}
              </div>
            </div>
          )}

          {deferredHint && (
            <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-2.5 py-2 text-[11px] leading-4 text-amber-900 dark:text-amber-200">
              {deferredHint}
            </div>
          )}

          <div className="pt-2 border-t border-slate-100 dark:border-white/[0.08] text-[10.5px] text-muted-foreground flex items-center justify-between gap-2">
            <span>最近自动同步</span>
            <span className="tabular-nums truncate">
              {config.lastAutoSyncAt ? config.lastAutoSyncAt : '尚未触发'}
            </span>
          </div>
        </div>
      )}
    </div>
  )
}
