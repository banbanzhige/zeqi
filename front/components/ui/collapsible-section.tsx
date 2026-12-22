"use client"

import * as React from "react"
import { ChevronDown } from "lucide-react"
import { cn } from "@/lib/utils"

export interface CollapsibleSectionProps {
  id?: string
  open: boolean
  onOpenChange: (open: boolean) => void
  icon?: React.ReactNode
  title: React.ReactNode
  badge?: React.ReactNode
  infoTip?: React.ReactNode
  summary?: React.ReactNode
  subtitle?: React.ReactNode
  headerActions?: React.ReactNode
  expandLabel?: string
  collapseLabel?: string
  /**
   * 外观层级：
   * - nested（默认）：嵌入在卡片内部的高级设置区
   * - card：独立卡片级折叠区（如「设置」页的 AI 参谋高级设置、MCP 服务卡片）
   */
  variant?: "nested" | "card"
  className?: string
  contentClassName?: string
  children: React.ReactNode
}

export function CollapsibleSection({
  id,
  open,
  onOpenChange,
  icon,
  title,
  badge,
  infoTip,
  summary,
  subtitle,
  headerActions,
  expandLabel = "展开设置",
  collapseLabel = "收起",
  variant = "nested",
  className,
  contentClassName,
  children,
}: CollapsibleSectionProps) {
  const isCard = variant === "card"

  return (
    <div
      id={id}
      className={cn(
        "overflow-hidden transition-colors",
        isCard
          ? "rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] shadow-[0_1px_2px_rgba(15,23,42,0.06),0_4px_12px_rgba(15,23,42,0.03)] dark:shadow-[0_2px_8px_rgba(0,0,0,0.35)]"
          : "rounded-xl border border-[#d7e0ec]/90 dark:border-white/10 bg-[#f8fafc]/80 dark:bg-white/[0.025]",
        className
      )}
    >
      <div
        role="button"
        tabIndex={0}
        aria-expanded={open}
        onClick={() => onOpenChange(!open)}
        onKeyDown={(e) => {
          if (e.key === "Enter" || e.key === " ") {
            e.preventDefault()
            onOpenChange(!open)
          }
        }}
        className={cn(
          "w-full flex flex-wrap items-center justify-between gap-3 text-left transition-colors cursor-pointer select-none",
          isCard
            ? "px-6 py-4 hover:bg-slate-50/80 dark:hover:bg-white/[0.03]"
            : "px-3.5 py-2.5 hover:bg-slate-100/70 dark:hover:bg-white/[0.04]"
        )}
      >
        <div className="min-w-0 flex-1 space-y-1">
          <div className="flex flex-wrap items-center gap-2 min-w-0">
            {icon && <span className="shrink-0 text-primary">{icon}</span>}
            <span
              className={cn(
                "font-semibold text-foreground",
                isCard ? "text-base" : "text-xs"
              )}
            >
              {title}
            </span>
            {badge}
            {infoTip && (
              <span
                onClick={(e) => e.stopPropagation()}
                onKeyDown={(e) => e.stopPropagation()}
                className="inline-flex items-center"
              >
                {infoTip}
              </span>
            )}
            {summary && (
              <span className="text-[11px] text-muted-foreground tabular-nums">
                {summary}
              </span>
            )}
          </div>
          {subtitle && (
            <p className="text-xs leading-relaxed text-muted-foreground">
              {subtitle}
            </p>
          )}
        </div>
        <div className="flex items-center gap-3 shrink-0">
          {headerActions && (
            <div
              onClick={(e) => e.stopPropagation()}
              onKeyDown={(e) => e.stopPropagation()}
              className="inline-flex items-center gap-2"
            >
              {headerActions}
            </div>
          )}
          <span className="inline-flex items-center gap-1 text-xs font-medium text-primary shrink-0">
            <span>{open ? collapseLabel : expandLabel}</span>
            <ChevronDown
              className={cn(
                "h-3.5 w-3.5 transition-transform duration-200",
                open && "rotate-180"
              )}
            />
          </span>
        </div>
      </div>

      {open && (
        <div
          className={cn(
            "border-t border-[#d7e0ec]/75 dark:border-white/10",
            isCard
              ? "px-6 py-5 space-y-4"
              : "px-3.5 py-3.5 space-y-3.5 bg-white/60 dark:bg-[#0d111a]/40",
            contentClassName
          )}
        >
          {children}
        </div>
      )}
    </div>
  )
}
