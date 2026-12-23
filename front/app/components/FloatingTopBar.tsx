'use client'

import type { ReactNode } from 'react'

export type FloatingTabTone = 'teal' | 'violet' | 'emerald' | 'blue' | 'primary'

/**
 * 浮在无框天青画布上的次级胶囊按钮统一样式（如「记录」「新建空白」「通用设置」「求职意向」）
 */
export const FLOATING_SECONDARY_BTN_CLASS =
  'rounded-full bg-white/90 dark:bg-[#1a2232]/90 border-[#d7e0ec]/90 dark:border-white/[0.12] shadow-xs'

/**
 * 全站统一无框通透顶栏：
 * - 有 center（悬浮胶囊 Tab）时在 xl+ 采用 1fr / auto / 1fr 三列网格，确保中间胶囊条始终视觉正居中；
 * - 无 center 时采用左右两端对齐，保持清爽留白。
 */
export function FloatingTopBar({
  left,
  center,
  right,
  className = '',
}: {
  left: ReactNode
  center?: ReactNode
  right?: ReactNode
  className?: string
}) {
  if (center) {
    return (
      <div
        className={`flex flex-wrap lg:flex-nowrap items-center justify-between gap-x-2 xl:gap-x-3 gap-y-2 xl:grid xl:grid-cols-[minmax(0,1fr)_auto_minmax(0,1fr)] xl:items-center px-0.5 py-0.5 ${className}`}
      >
        <div className="flex items-center gap-2 min-w-0 shrink-0">{left}</div>
        <div className="max-w-full xl:justify-self-center">{center}</div>
        <div className="flex items-center gap-1.5 xl:gap-2 shrink-0 flex-nowrap xl:justify-self-end">{right}</div>
      </div>
    )
  }

  return (
    <div className={`flex flex-wrap items-center justify-between gap-3 px-0.5 py-0.5 ${className}`}>
      <div className="flex items-center gap-2.5 min-w-0">{left}</div>
      {right ? <div className="flex items-center gap-2 shrink-0 flex-nowrap">{right}</div> : null}
    </div>
  )
}

/**
 * 全站统一居中悬浮白底胶囊 Tab 容器（与 Boss直聘工作台同源）
 */
export function FloatingTabBar({
  ariaLabel,
  children,
  className = '',
}: {
  ariaLabel: string
  children: ReactNode
  className?: string
}) {
  return (
    <div
      role="tablist"
      aria-label={ariaLabel}
      className={`inline-flex max-w-full flex-wrap lg:flex-nowrap items-center gap-0.5 rounded-full bg-white/95 dark:bg-[#1a2232]/95 p-1 border border-[#d7e0ec]/90 dark:border-white/[0.12] shadow-[0_2px_10px_rgba(15,23,42,0.06),0_1px_2px_rgba(15,23,42,0.04)] dark:shadow-[0_4px_14px_rgba(0,0,0,0.4)] ${className}`}
    >
      {children}
    </div>
  )
}

/**
 * 全站统一悬浮胶囊 Tab 按钮样式生成器
 */
export function floatingTabButtonClass(
  active: boolean,
  tone: FloatingTabTone = 'teal',
  compact = false
): string {
  const sizeCls = compact
    ? 'px-2 xl:px-3 py-1.5 text-[12px] xl:text-[12.5px]'
    : 'px-2 xl:px-3.5 py-1.5 text-[12px] xl:text-[13px]'

  const activeCls =
    tone === 'primary'
      ? 'bg-primary/12 text-primary font-semibold shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.22)]'
      : tone === 'violet'
      ? 'bg-violet-500/14 dark:bg-violet-500/20 text-violet-700 dark:text-violet-300 font-semibold shadow-[inset_0_0_0_1px_rgba(139,92,246,0.22)]'
      : tone === 'emerald'
      ? 'bg-emerald-500/14 dark:bg-emerald-500/20 text-emerald-700 dark:text-emerald-300 font-semibold shadow-[inset_0_0_0_1px_rgba(16,185,129,0.22)]'
      : tone === 'blue'
      ? 'bg-blue-500/12 dark:bg-blue-500/20 text-blue-700 dark:text-blue-300 font-semibold shadow-[inset_0_0_0_1px_rgba(59,130,246,0.22)]'
      : 'bg-[#00BEBD]/14 dark:bg-[#00BEBD]/20 text-[#007a79] dark:text-[#2dd4bf] font-semibold shadow-[inset_0_0_0_1px_rgba(0,190,189,0.22)]'

  const inactiveCls =
    'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-slate-100 hover:bg-slate-100/70 dark:hover:bg-white/[0.06]'

  return `inline-flex items-center gap-1.5 whitespace-nowrap rounded-full font-medium transition-all cursor-pointer ${sizeCls} ${
    active ? activeCls : inactiveCls
  }`
}
