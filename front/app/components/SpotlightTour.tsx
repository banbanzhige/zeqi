'use client'

import {
  type ReactNode,
  useCallback,
  useEffect,
  useId,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from 'react'
import { createPortal } from 'react-dom'
import { ArrowRight, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { useDisclaimer } from '@/app/components/DisclaimerGate'

export interface SpotlightStep {
  /** 唯一标识 */
  key: string
  /** 目标元素的 data-tour-anchor 属性值 */
  anchor: string
  /** 顶部小标识文案，例如「纯采集保护」「首次建库」 */
  badge: string
  /** 可选：顶部小图标 */
  icon?: ReactNode
  /** 气泡标题（建议 14 字内） */
  title: ReactNode
  /** 气泡正文（建议 1~2 行，精炼克制） */
  description: ReactNode
  /** 期望气泡相对高亮框的位置，默认 auto（空间不足时自动翻转到上方） */
  placement?: 'auto' | 'bottom' | 'top'
  /** 镂空框四周留白（默认水平 10px、垂直 7px） */
  paddingX?: number
  paddingY?: number
  /** 主按钮文案（中间步默认「下一步」，末步默认「知道了」） */
  primaryLabel?: string
  /** 末步左侧次要链接按钮（例如「先调城市与源」「去平台配置」） */
  secondaryLink?: {
    label: string
    onClick: () => void
  }
  /** 末步「知道了」轻量辅助按钮（当主按钮承担直接执行动作如「立即拉取」时提供） */
  dismissLabel?: string
  /** 点击主按钮时的额外动作（常用于末步直接触发某操作） */
  onPrimaryClick?: () => void
  /** 点击高亮目标区域本身时的回调（默认：中间步进下一步，末步关闭/执行主动作） */
  onCutoutClick?: () => void
  /** 高亮区域悬浮提示 */
  cutoutTitle?: string
}

export interface SpotlightTourProps {
  open: boolean
  steps: SpotlightStep[]
  onClose: () => void
  /** 气泡最大宽度，默认 348 */
  bubbleWidth?: number
  /** 打开后延迟多少毫秒再测量与展示（用于等待抽屉滑入或首屏布局稳定） */
  delayMs?: number
}

interface CutoutRect {
  left: number
  top: number
  width: number
  height: number
}

const ESTIMATED_BUBBLE_HEIGHT = 205

/**
 * 一次性聚光灯引导状态 Hook：
 * - 当 enabled 为 true 且本地未记录 storageKey 时，自动延迟触发一次；
 * - 调用 dismiss() 后写入本地已读标记，后续不再自动弹出；调用 replay() 可随时手动重放。
 */
export function useSpotlightTourOnce(
  storageKey: string,
  enabled = true,
  delayMs = 180
) {
  const { gateActive } = useDisclaimer()
  const [open, setOpen] = useState(false)

  useEffect(() => {
    if (!enabled || gateActive || typeof window === 'undefined') return
    try {
      if (window.localStorage.getItem(storageKey) === '1') return
    } catch {
      return
    }
    const timer = window.setTimeout(() => {
      // 避让已打开的模态弹窗（例如远程浏览器扫码画布 / 登录确认框），避免抢层盖住当前操作
      if (document.querySelector('[role="dialog"][aria-modal="true"]')) {
        return
      }
      setOpen(true)
    }, delayMs)
    return () => window.clearTimeout(timer)
  }, [storageKey, enabled, gateActive, delayMs])

  const dismiss = useCallback(() => {
    setOpen(false)
    try {
      window.localStorage.setItem(storageKey, '1')
    } catch {}
  }, [storageKey])

  const replay = useCallback(() => {
    setOpen(true)
  }, [])

  return { open, dismiss, replay }
}

/**
 * 全站通用局部聚光灯气泡组件（Spotlight Coachmark）：
 * - SVG 镂空暗场遮罩清晰露出真实界面元素，自动跟随视口缩放与滚动；
 * - 智能计算气泡上下方向与三角箭头指向，确保始终精准指向目标中心；
 * - z-index 设为 10050，可稳定浮于常规页面与详情抽屉（z-[9990]）之上；
 * - 支持 Esc 关闭、点暗场关闭、焦点管理与减弱动态效果（prefers-reduced-motion）。
 */
export default function SpotlightTour({
  open,
  steps,
  onClose,
  bubbleWidth = 348,
  delayMs = 0,
}: SpotlightTourProps) {
  const maskId = useId()
  const titleId = useId()
  const [ready, setReady] = useState(delayMs <= 0)
  const [stepIdx, setStepIdx] = useState(0)
  const [availableKeys, setAvailableKeys] = useState<string[] | null>(null)
  const [rect, setRect] = useState<CutoutRect | null>(null)
  const [viewport, setViewport] = useState<{ w: number; h: number }>({ w: 1280, h: 800 })
  const primaryBtnRef = useRef<HTMLButtonElement | null>(null)
  const stepsRef = useRef(steps)
  stepsRef.current = steps
  const anchorsKey = JSON.stringify(steps.map(({ key, anchor }) => [key, anchor]))

  const activeSteps = useMemo(() => {
    if (!availableKeys) return steps
    const filtered = steps.filter((s) => availableKeys.includes(s.key))
    return filtered.length > 0 ? filtered : steps
  }, [steps, availableKeys])

  const safeIdx = Math.min(stepIdx, Math.max(0, activeSteps.length - 1))
  const currentStep = activeSteps[safeIdx]
  const isLast = safeIdx >= activeSteps.length - 1
  const isVisible = open && ready && Boolean(currentStep && rect)

  // 仅在打开时重置步骤。渲染刷新只影响锚点和文案。
  useEffect(() => {
    if (!open) return
    setStepIdx(0)
    const previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
    return () => previousFocus?.focus()
  }, [open])

  useEffect(() => {
    if (!open) {
      setReady(delayMs <= 0)
      setRect(null)
      return
    }
    const prepare = () => {
      const present = stepsRef.current
        .filter((s) => {
          const el = document.querySelector<HTMLElement>(`[data-tour-anchor="${s.anchor}"]`)
          if (!el) return false
          const r = el.getBoundingClientRect()
          return r.width > 0 && r.height > 0
        })
        .map((s) => s.key)
      setAvailableKeys(present)
      if (present.length === 0) {
        // 找不到任何可见锚点时不生硬浮空，静默等待下次机会
        setReady(false)
        return
      }
      setReady(true)
    }

    const timer = window.setTimeout(prepare, Math.max(0, delayMs))
    return () => window.clearTimeout(timer)
  }, [open, delayMs, anchorsKey])

  const measureCurrent = useCallback(() => {
    if (typeof window === 'undefined' || !currentStep) return
    const vw = window.innerWidth
    const vh = window.innerHeight
    setViewport({ w: vw, h: vh })

    const el = document.querySelector<HTMLElement>(`[data-tour-anchor="${currentStep.anchor}"]`)
    if (!el) {
      setRect(null)
      return
    }
    const r = el.getBoundingClientRect()
    if (r.width <= 0 || r.height <= 0) {
      setRect(null)
      return
    }
    const padX = currentStep.paddingX ?? 10
    const padY = currentStep.paddingY ?? 7
    const left = Math.max(8, r.left - padX)
    const top = Math.max(8, r.top - padY)
    const right = Math.min(vw - 8, r.right + padX)
    const bottom = Math.min(vh - 8, r.bottom + padY)
    setRect({
      left,
      top,
      width: Math.max(24, right - left),
      height: Math.max(24, bottom - top),
    })
  }, [currentStep])

  // 切换步骤时：若目标在滚屏之外则先温和滚入视口，再实时测量并监听 resize/scroll/ResizeObserver
  useLayoutEffect(() => {
    if (!open || !ready || !currentStep) return

    const el = document.querySelector<HTMLElement>(`[data-tour-anchor="${currentStep.anchor}"]`)
    if (el) {
      const r = el.getBoundingClientRect()
      if (r.top < 16 || r.bottom > window.innerHeight - 16) {
        el.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
      }
    }

    measureCurrent()
    const raf = window.requestAnimationFrame(measureCurrent)
    const settleTimer = window.setTimeout(measureCurrent, 240)

    const onReflow = () => measureCurrent()
    window.addEventListener('resize', onReflow)
    window.addEventListener('scroll', onReflow, true)

    let ro: ResizeObserver | null = null
    if (el && typeof ResizeObserver !== 'undefined') {
      ro = new ResizeObserver(onReflow)
      ro.observe(el)
    }

    return () => {
      window.cancelAnimationFrame(raf)
      window.clearTimeout(settleTimer)
      window.removeEventListener('resize', onReflow)
      window.removeEventListener('scroll', onReflow, true)
      ro?.disconnect()
    }
  }, [open, ready, currentStep, measureCurrent])

  // 键盘 Esc 关闭 & 主按钮聚焦
  useEffect(() => {
    if (!isVisible) return
    const timer = window.setTimeout(() => primaryBtnRef.current?.focus(), 50)
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
        e.preventDefault()
        e.stopImmediatePropagation()
        return
      }
      if (e.key === 'Escape') {
        e.preventDefault()
        e.stopImmediatePropagation()
        onClose()
      }
    }
    window.addEventListener('keydown', onKeyDown, true)
    return () => {
      window.clearTimeout(timer)
      window.removeEventListener('keydown', onKeyDown, true)
    }
  }, [isVisible, safeIdx, onClose])

  if (!open || !ready || !currentStep || !rect || typeof document === 'undefined') {
    return null
  }

  const handlePrimary = () => {
    if (!isLast) {
      setStepIdx((i) => Math.min(i + 1, activeSteps.length - 1))
      return
    }
    if (currentStep.onPrimaryClick) {
      currentStep.onPrimaryClick()
    } else {
      onClose()
    }
  }

  const handleCutoutClick = () => {
    if (currentStep.onCutoutClick) {
      currentStep.onCutoutClick()
      return
    }
    handlePrimary()
  }

  // 智能计算气泡位置与箭头方向（下方空间不够时自动翻到上方）
  const bubbleW = Math.min(bubbleWidth, viewport.w - 24)
  const anchorCenterX = rect.left + rect.width / 2
  const anchorBottom = rect.top + rect.height
  const spaceBelow = viewport.h - anchorBottom
  const spaceAbove = rect.top

  const desiredPlacement = currentStep.placement ?? 'auto'
  const placeAbove =
    desiredPlacement === 'top' ||
    (desiredPlacement === 'auto' && spaceBelow < ESTIMATED_BUBBLE_HEIGHT + 24 && spaceAbove > spaceBelow)

  // 水平对齐：偏左锚点优先左对齐、偏右锚点优先右对齐，居中锚点居中，再夹紧在视口内
  let rawLeft: number
  if (anchorCenterX < viewport.w * 0.35) {
    rawLeft = rect.left
  } else if (anchorCenterX > viewport.w * 0.65) {
    rawLeft = rect.left + rect.width - bubbleW
  } else {
    rawLeft = anchorCenterX - bubbleW / 2
  }
  const bubbleLeft = Math.min(Math.max(12, rawLeft), viewport.w - bubbleW - 12)
  const arrowLeft = Math.min(Math.max(20, anchorCenterX - bubbleLeft - 6), bubbleW - 32)

  const bubblePosStyle: React.CSSProperties = placeAbove
    ? {
        left: `${bubbleLeft}px`,
        bottom: `${Math.max(12, viewport.h - rect.top + 14)}px`,
        width: `${bubbleW}px`,
      }
    : {
        left: `${bubbleLeft}px`,
        top: `${Math.min(anchorBottom + 14, Math.max(12, viewport.h - ESTIMATED_BUBBLE_HEIGHT))}px`,
        width: `${bubbleW}px`,
      }

  const primaryLabel = currentStep.primaryLabel ?? (isLast ? '知道了' : '下一步')
  const showStepCounter = activeSteps.length > 1

  return createPortal(
    <div className="fixed inset-0 z-[10050]" aria-live="polite">
      {/* SVG 局部镂空暗场遮罩：点击暗场柔和关闭 */}
      <svg
        className="fixed inset-0 h-full w-full cursor-pointer"
        onClick={onClose}
        aria-hidden="true"
      >
        <defs>
          <mask id={maskId}>
            <rect x="0" y="0" width="100%" height="100%" fill="white" />
            <rect
              x={rect.left}
              y={rect.top}
              width={rect.width}
              height={rect.height}
              rx={16}
              ry={16}
              fill="black"
            />
          </mask>
        </defs>
        <rect
          x="0"
          y="0"
          width="100%"
          height="100%"
          fill="rgba(15, 23, 42, 0.50)"
          mask={`url(#${maskId})`}
        />
      </svg>

      {/* 聚光灯柔和外光晕框 */}
      <div
        style={{
          left: `${rect.left}px`,
          top: `${rect.top}px`,
          width: `${rect.width}px`,
          height: `${rect.height}px`,
        }}
        onClick={(e) => {
          e.stopPropagation()
          handleCutoutClick()
        }}
        title={currentStep.cutoutTitle ?? (isLast ? '点击完成引导' : '点击进入下一步')}
        className="fixed rounded-2xl ring-2 ring-white/95 dark:ring-sky-300/85 shadow-[0_0_0_4px_rgba(255,255,255,0.22),0_10px_28px_rgba(15,23,42,0.28)] transition-all duration-300 ease-out motion-reduce:transition-none cursor-pointer"
      />

      {/* 轻量指向气泡卡 */}
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        onClick={(e) => e.stopPropagation()}
        style={bubblePosStyle}
        className="fixed rounded-2xl border border-[#d7e0ec] dark:border-white/[0.15] bg-white dark:bg-[#171d29] p-4 text-foreground shadow-[0_18px_44px_rgba(15,23,42,0.22)] dark:shadow-[0_22px_54px_rgba(0,0,0,0.6)] transition-all duration-300 ease-out motion-reduce:transition-none"
      >
        {/* 指向聚光灯的小三角（自动适配上方或下方） */}
        <span
          aria-hidden="true"
          style={{ left: `${arrowLeft}px` }}
          className={
            placeAbove
              ? 'pointer-events-none absolute -bottom-[6.5px] h-3 w-3 rotate-45 border-r border-b border-[#d7e0ec] dark:border-white/[0.15] bg-white dark:bg-[#171d29]'
              : 'pointer-events-none absolute -top-[6.5px] h-3 w-3 rotate-45 border-l border-t border-[#d7e0ec] dark:border-white/[0.15] bg-white dark:bg-[#171d29]'
          }
        />

        {/* 顶部标识、进度点与关闭按钮 */}
        <div className="flex items-center justify-between gap-2">
          <div className="inline-flex items-center gap-1.5 text-[11px] font-medium text-primary">
            {currentStep.icon}
            <span>
              {showStepCounter ? `${safeIdx + 1} / ${activeSteps.length} · ` : ''}
              {currentStep.badge}
            </span>
          </div>
          <div className="flex items-center gap-2">
            {showStepCounter && (
              <div className="flex items-center gap-1" aria-hidden="true">
                {activeSteps.map((s, idx) => (
                  <span
                    key={s.key}
                    className={`h-1.5 rounded-full transition-all ${
                      idx === safeIdx ? 'w-4 bg-primary' : 'w-1.5 bg-slate-300 dark:bg-white/20'
                    }`}
                  />
                ))}
              </div>
            )}
            <button
              type="button"
              onClick={onClose}
              aria-label="关闭引导"
              className="inline-flex h-6 w-6 items-center justify-center rounded-md text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground transition-colors cursor-pointer"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>

        {/* 标题与精炼正文 */}
        <div className="mt-2.5 space-y-1.5">
          <h2 id={titleId} className="text-sm font-semibold text-foreground leading-snug">
            {currentStep.title}
          </h2>
          <p className="text-xs leading-5 text-muted-foreground">{currentStep.description}</p>
        </div>

        {/* 底部操作栏（统一采用标准 Tailwind v3 高度 h-8） */}
        <div className="mt-3.5 flex items-center justify-between gap-2 border-t border-slate-100 dark:border-white/10 pt-3">
          {!isLast ? (
            <>
              <button
                type="button"
                onClick={onClose}
                className="text-xs text-muted-foreground hover:text-foreground px-1.5 py-1 transition-colors cursor-pointer"
              >
                跳过
              </button>
              <Button
                ref={primaryBtnRef}
                type="button"
                size="sm"
                onClick={handlePrimary}
                className="h-8 rounded-full px-4 text-xs font-medium"
              >
                <span>{primaryLabel}</span>
                <ArrowRight className="h-3.5 w-3.5" />
              </Button>
            </>
          ) : (
            <>
              {currentStep.secondaryLink ? (
                <button
                  type="button"
                  onClick={currentStep.secondaryLink.onClick}
                  className="text-xs font-medium text-muted-foreground hover:text-primary px-1 py-1 transition-colors cursor-pointer"
                >
                  {currentStep.secondaryLink.label}
                </button>
              ) : (
                <span />
              )}
              <div className="flex items-center gap-1.5">
                {currentStep.dismissLabel && (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={onClose}
                    className="h-8 rounded-full px-3 text-xs"
                  >
                    {currentStep.dismissLabel}
                  </Button>
                )}
                <Button
                  ref={primaryBtnRef}
                  type="button"
                  size="sm"
                  onClick={handlePrimary}
                  className="h-8 rounded-full px-4 text-xs font-medium"
                >
                  {primaryLabel}
                </Button>
              </div>
            </>
          )}
        </div>
      </div>
    </div>,
    document.body
  )
}
