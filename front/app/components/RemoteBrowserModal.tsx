'use client'

import Link from 'next/link'
import { useCallback, useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { AlertCircle, AlertTriangle, Eye, EyeOff, Loader2, Maximize2, Minimize2, Minus, MonitorPlay, Play, PowerOff, RefreshCw, Settings2, ShieldCheck, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { useAuthLock } from '@/app/components/AuthLockProvider'
import { isPrivacyShortcutEvent, usePrivacy } from '@/app/components/PrivacyProvider'
import {
  CLOSE_REMOTE_BROWSER_EVENT,
  OPEN_REMOTE_BROWSER_EVENT,
  type CloseRemoteBrowserDetail,
  type OpenRemoteBrowserDetail,
  type RemoteBrowserStatusDto,
  fetchRemoteBrowserStatus,
  isRemoteBrowserDegraded,
  launchRemoteBrowserWindow,
  stopRemoteBrowserStream,
} from '@/lib/remote-browser'

const MIN_MODAL_WIDTH = 640
const MIN_MODAL_HEIGHT = 420

type ResizeDirection = 'right' | 'bottom' | 'corner'

function clampModalSize(width: number, height: number): { width: number; height: number } {
  const maxW = Math.max(MIN_MODAL_WIDTH, window.innerWidth - 24)
  const maxH = Math.max(MIN_MODAL_HEIGHT, window.innerHeight - 24)
  return {
    width: Math.round(Math.min(maxW, Math.max(MIN_MODAL_WIDTH, width))),
    height: Math.round(Math.min(maxH, Math.max(MIN_MODAL_HEIGHT, height))),
  }
}

interface RemoteBrowserModalProps {
  status: RemoteBrowserStatusDto | null
  open: boolean
  minimized?: boolean
  title?: string
  reason?: string
  allowUnavailable?: boolean
  onMinimizedChange?: (next: boolean) => void
  onClose: () => void
  onStatusChange?: (next: RemoteBrowserStatusDto | null) => void
}

/**
 * 容器单端口 9527 认证远程浏览器画布弹窗（noVNC）：
 * - 复用同源 ZEQI_SESSION 会话鉴权与 WebSocket 隧道，不暴露 VNC 端口；
 * - 完整接入全局 Alt + P（含 macOS Option + P 与长按防抖）：开启时立即将 iframe 失焦并彻底隐藏，杜绝盲打透传与画面残影；
 * - 锁屏或会话失效时自动关闭并卸载 iframe（卸载时不反向触发 401 状态探测）；
 * - 兼容桌面鼠标与手机触屏操作；关闭弹窗不中断后台抓岗任务。
 */
export default function RemoteBrowserModal({
  status,
  open,
  minimized = false,
  title,
  reason,
  allowUnavailable = false,
  onMinimizedChange,
  onClose,
  onStatusChange,
}: RemoteBrowserModalProps) {
  const { phase: authPhase } = useAuthLock()
  const { privacyMode, togglePrivacyMode } = usePrivacy()
  const [reloadKey, setReloadKey] = useState(0)
  const [fullscreen, setFullscreen] = useState(false)
  const [customSize, setCustomSize] = useState<{ width: number; height: number } | null>(null)
  const [resizing, setResizing] = useState(false)
  const [stoppingStream, setStoppingStream] = useState(false)
  const [recheckingStatus, setRecheckingStatus] = useState(false)
  const [launchingBrowser, setLaunchingBrowser] = useState(false)
  const [launchError, setLaunchError] = useState<string | null>(null)
  const [standbyDismissed, setStandbyDismissed] = useState(false)
  const [prevOpen, setPrevOpen] = useState(open)
  const [stopError, setStopError] = useState<string | null>(null)

  if (prevOpen !== open) {
    setPrevOpen(open)
    if (!open) {
      setStandbyDismissed(false)
      setLaunchError(null)
    }
  }
  const panelRef = useRef<HTMLDivElement | null>(null)
  const iframeRef = useRef<HTMLIFrameElement | null>(null)
  const restoreButtonRef = useRef<HTMLButtonElement | null>(null)
  const iframeKeyCleanupRef = useRef<(() => void) | null>(null)
  const resizeCleanupRef = useRef<(() => void) | null>(null)
  const mountedRef = useRef(true)
  const authPhaseRef = useRef(authPhase)
  const skipNextCloseSyncRef = useRef(false)
  const togglePrivacyRef = useRef(togglePrivacyMode)
  const onStatusChangeRef = useRef(onStatusChange)

  useEffect(() => {
    authPhaseRef.current = authPhase
    togglePrivacyRef.current = togglePrivacyMode
    onStatusChangeRef.current = onStatusChange
  }, [authPhase, togglePrivacyMode, onStatusChange])

  const canStream = Boolean(open && status?.available && status.viewerUrl)
  const showUnavailableNotice = Boolean(open && allowUnavailable && !canStream && isRemoteBrowserDegraded(status))
  const modalVisible = canStream || showUnavailableNotice
  const interactiveModalOpen = (canStream && !minimized) || showUnavailableNotice

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      resizeCleanupRef.current?.()
      resizeCleanupRef.current = null
    }
  }, [])

  const syncRemoteStatus = useCallback(async () => {
    if (!onStatusChangeRef.current) return
    if (!mountedRef.current || authPhaseRef.current !== 'unlocked') return
    const next = await fetchRemoteBrowserStatus()
    if (next && mountedRef.current && authPhaseRef.current === 'unlocked') {
      onStatusChangeRef.current(next)
    }
  }, [])

  // 卸载或重连时清理挂载在同源 noVNC iframe 上的键盘监听器
  const detachIframeKeyListener = useCallback(() => {
    if (iframeKeyCleanupRef.current) {
      iframeKeyCleanupRef.current()
      iframeKeyCleanupRef.current = null
    }
  }, [])

  // 同源 noVNC iframe 加载后：1）修复 noVNC 1.0.0 在 Windows DPI 缩放下的 1px 假滚动条；2）绑定 Alt + P 隐私快捷键
  const bindIframeKeyListener = useCallback(() => {
    detachIframeKeyListener()
    try {
      const doc = iframeRef.current?.contentDocument
      if (doc?.head && !doc.getElementById('zeqi-novnc-fit')) {
        const style = doc.createElement('style')
        style.id = 'zeqi-novnc-fit'
        // 1) 隐藏外层 _screen 在 Windows DPI 缩放下的 1px 子像素假滚动条（不改 <canvas> 宽高以保持键鼠坐标精准）；
        // 2) 重置 noVNC 1.0.0 base.css 自带的 #noVNC_container { border-bottom-right-radius: 800px 600px }，避免 overflow:hidden 裁出右下角大弧形黑边；
        // 3) 隐藏正常连接态的繁体「未加密連線到 容器ID」提示条，保留 warn/error 真实异常报错条。
        style.textContent =
          'html, body, #noVNC_container, #noVNC_container > div { overflow: hidden !important; border-radius: 0 !important; background-color: #020617 !important; } ' +
          '#noVNC_status.noVNC_status_normal { display: none !important; }'
        doc.head.appendChild(style)
      }
      const win = iframeRef.current?.contentWindow
      if (!win) return
      const onIframeKeyDown = (event: KeyboardEvent) => {
        if (isPrivacyShortcutEvent(event)) {
          event.preventDefault()
          event.stopImmediatePropagation()
          if (!event.repeat) {
            togglePrivacyRef.current()
          }
        }
      }
      const onIframeKeyUp = (event: KeyboardEvent) => {
        if (isPrivacyShortcutEvent(event)) {
          event.preventDefault()
          event.stopImmediatePropagation()
        }
      }
      win.addEventListener('keydown', onIframeKeyDown, true)
      win.addEventListener('keyup', onIframeKeyUp, true)
      iframeKeyCleanupRef.current = () => {
        try {
          win.removeEventListener('keydown', onIframeKeyDown, true)
          win.removeEventListener('keyup', onIframeKeyUp, true)
        } catch {
          // 忽略 iframe 已销毁时的异常
        }
      }
    } catch {
      // 忽略跨域或 iframe 未就绪时的访问异常
    }
  }, [detachIframeKeyListener])

  // 拖拽右边缘 / 底边缘 / 右下角手柄自由缩放画布窗口（因窗口居中，按 2x 位移让边缘紧贴光标）
  const startWindowResize = useCallback((direction: ResizeDirection, event: React.PointerEvent<HTMLDivElement>) => {
    if (event.button !== 0 || !panelRef.current) return
    event.preventDefault()
    event.stopPropagation()

    const rect = panelRef.current.getBoundingClientRect()
    const startX = event.clientX
    const startY = event.clientY
    const startW = rect.width
    const startH = rect.height

    setFullscreen(false)
    setResizing(true)

    const onPointerMove = (moveEvent: PointerEvent) => {
      const dx = moveEvent.clientX - startX
      const dy = moveEvent.clientY - startY
      const nextW = direction === 'bottom' ? startW : startW + dx * 2
      const nextH = direction === 'right' ? startH : startH + dy * 2
      setCustomSize(clampModalSize(nextW, nextH))
    }

    const stopResize = () => {
      window.removeEventListener('pointermove', onPointerMove)
      window.removeEventListener('pointerup', stopResize)
      window.removeEventListener('pointercancel', stopResize)
      resizeCleanupRef.current = null
      if (mountedRef.current) {
        setResizing(false)
      }
    }

    resizeCleanupRef.current?.()
    resizeCleanupRef.current = stopResize
    window.addEventListener('pointermove', onPointerMove)
    window.addEventListener('pointerup', stopResize)
    window.addEventListener('pointercancel', stopResize)
  }, [])

  useEffect(() => {
    if (!canStream) {
      detachIframeKeyListener()
      setStopError(null)
    }
    return detachIframeKeyListener
  }, [canStream, reloadKey, detachIframeKeyListener])

  // 若画布处于打开态期间服务端状态翻转为不可用（且非显式故障诊断模式），主动收敛 open 状态避免残留副作用
  useEffect(() => {
    if (open && status && !canStream && !showUnavailableNotice) {
      onClose()
    }
  }, [open, status, canStream, showUnavailableNotice, onClose])

  // 开启隐私模式或临时收起时强制将焦点移出 noVNC iframe，杜绝盲打透传至远程 Chromium
  useEffect(() => {
    if (!canStream || (!privacyMode && !minimized)) return
    try {
      iframeRef.current?.blur()
    } catch {
      // 忽略焦点异常
    }
    if (privacyMode && !minimized) {
      restoreButtonRef.current?.focus()
    }
  }, [canStream, privacyMode, minimized])

  // 仅在弹窗展开可见期间锁定页面背景滚动；临时收起时释放主页面滚动与点击
  useEffect(() => {
    if (!interactiveModalOpen || typeof document === 'undefined') return
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => {
      document.body.style.overflow = prevOverflow
    }
  }, [interactiveModalOpen])

  // 弹窗打开建连后及关闭时刷新侧栏投屏状态徽标（「按需」<->「投屏中」）；锁屏/卸载或已手动停流时跳过避免 401 重入与重复请求
  useEffect(() => {
    if (!canStream) return
    const timer = window.setTimeout(() => {
      void syncRemoteStatus()
    }, 1800)
    return () => {
      window.clearTimeout(timer)
      if (skipNextCloseSyncRef.current) {
        skipNextCloseSyncRef.current = false
        return
      }
      if (mountedRef.current && authPhaseRef.current === 'unlocked') {
        void syncRemoteStatus()
      }
    }
  }, [canStream, reloadKey, syncRemoteStatus])

  // 会话锁定或登出时立即关闭远程画布，确保前端同步卸载 iframe
  useEffect(() => {
    if (open && authPhase !== 'unlocked') {
      onClose()
    }
  }, [open, authPhase, onClose])

  // Escape 关闭展开态弹窗（收起态不拦截主页面 Escape）
  useEffect(() => {
    if (!interactiveModalOpen) return
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault()
        event.stopImmediatePropagation()
        onClose()
      }
    }
    window.addEventListener('keydown', onKeyDown, true)
    return () => window.removeEventListener('keydown', onKeyDown, true)
  }, [interactiveModalOpen, onClose])

  // 浏览器处于按需待命（browserRunning === false）且画布展开时，每 2 秒温和复查状态：
  // 若用户通过某平台「去登录」正在启动浏览器，拉起完成后浮卡自动消散、停止轮询。
  const showStandbyOverlay = Boolean(
    canStream && !minimized && !privacyMode && status?.browserRunning === false && !standbyDismissed
  )

  useEffect(() => {
    if (!showStandbyOverlay) return
    const interval = window.setInterval(() => {
      void syncRemoteStatus()
    }, 2000)
    return () => window.clearInterval(interval)
  }, [showStandbyOverlay, syncRemoteStatus])

  const handleLaunchBrowser = useCallback(async () => {
    if (launchingBrowser) return
    setLaunchingBrowser(true)
    setLaunchError(null)
    try {
      const result = await launchRemoteBrowserWindow()
      await syncRemoteStatus()
      if (!result.ok && mountedRef.current) {
        setLaunchError(result.message || '打开内置浏览器未成功，请稍后重试')
      }
    } finally {
      if (mountedRef.current) {
        setLaunchingBrowser(false)
      }
    }
  }, [launchingBrowser, syncRemoteStatus])

  const handleRecheckStatus = useCallback(async () => {
    if (recheckingStatus) return
    setRecheckingStatus(true)
    try {
      await syncRemoteStatus()
    } finally {
      if (mountedRef.current) {
        setRecheckingStatus(false)
      }
    }
  }, [recheckingStatus, syncRemoteStatus])

  const handleStopStreamAndClose = useCallback(async () => {
    if (stoppingStream) return
    setStoppingStream(true)
    setStopError(null)
    try {
      const stopped = await stopRemoteBrowserStream()
      await syncRemoteStatus()
      if (!stopped) {
        setStopError('停止投屏请求未成功，请检查服务连接后重试，或点击右上角关闭按钮仅收起弹窗。')
        return
      }
      skipNextCloseSyncRef.current = true
      onClose()
    } finally {
      setStoppingStream(false)
    }
  }, [stoppingStream, syncRemoteStatus, onClose])

  if (!modalVisible || typeof document === 'undefined') {
    return null
  }

  if (showUnavailableNotice && status) {
    const displayDown = status.displayReady === false
    const viewerDown = status.viewerReady === false
    const diagnosticHeadline = displayDown
      ? '容器虚拟显示服务（Xvfb）当前未就绪或已异常退出'
      : viewerDown
      ? '容器内未检测到可用的 noVNC 静态画布资源（vnc.html）'
      : '远程浏览器画布服务当前未就绪'
    const diagnosticDetail = displayDown
      ? '这会导致远程扫码画布与容器内置浏览器暂时无法投屏。建议重启 Docker 容器以重新拉起 Xvfb，或前往「设置 → 浏览器与安全」执行一键系统体检查看详细原因。'
      : viewerDown
      ? '请确认正在运行择栖官方全功能 Docker 镜像，并重新构建或拉起容器后重试。'
      : '请点击下方「重新检测」刷新服务状态，或前往设置页查看浏览器内核与系统体检结果。'

    return createPortal(
      <div
        role="dialog"
        aria-modal="true"
        aria-label="远程浏览器画布状态异常"
        className="fixed inset-0 z-[10055] flex items-center justify-center bg-slate-950/65 backdrop-blur-[2px] p-4 overscroll-contain"
      >
        <div className="w-full max-w-lg overflow-hidden rounded-2xl border border-amber-500/35 bg-white dark:bg-[#111622] shadow-2xl">
          <div className="flex items-center justify-between gap-3 border-b border-slate-200/80 dark:border-white/10 bg-amber-500/[0.08] px-5 py-3.5">
            <div className="flex items-center gap-2.5 min-w-0">
              <span className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-amber-500/15 text-amber-600 dark:text-amber-300">
                <AlertTriangle className="h-4 w-4" />
              </span>
              <div className="min-w-0">
                <h2 className="text-sm font-semibold text-foreground truncate">
                  {title || '远程浏览器画布'} · 当前不可连接
                </h2>
                <p className="text-[11px] text-amber-700 dark:text-amber-300 truncate">
                  {diagnosticHeadline}
                </p>
              </div>
            </div>
            <button
              type="button"
              onClick={onClose}
              aria-label="关闭弹窗"
              className="inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-lg border border-slate-200/80 dark:border-white/10 text-muted-foreground hover:text-foreground hover:bg-muted/60 transition-colors cursor-pointer"
            >
              <X className="h-4 w-4" />
            </button>
          </div>

          <div className="space-y-4 px-5 py-4 text-xs">
            <p className="leading-6 text-muted-foreground">{diagnosticDetail}</p>

            <div className="grid grid-cols-2 gap-2.5">
              <div className="rounded-xl border border-border/75 bg-muted/35 px-3 py-2.5">
                <div className="text-[11px] text-muted-foreground">虚拟显示（Xvfb）</div>
                <div
                  className={`mt-0.5 font-medium ${
                    displayDown ? 'text-amber-700 dark:text-amber-300' : 'text-emerald-700 dark:text-emerald-300'
                  }`}
                >
                  {displayDown ? '未就绪 / 已退出' : '运行正常'}
                </div>
              </div>
              <div className="rounded-xl border border-border/75 bg-muted/35 px-3 py-2.5">
                <div className="text-[11px] text-muted-foreground">画布静态页（noVNC）</div>
                <div
                  className={`mt-0.5 font-medium ${
                    viewerDown ? 'text-amber-700 dark:text-amber-300' : 'text-emerald-700 dark:text-emerald-300'
                  }`}
                >
                  {viewerDown ? '缺失或不可读' : '已就绪'}
                </div>
              </div>
            </div>

            <div className="flex flex-wrap items-center justify-end gap-2 pt-1">
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={recheckingStatus}
                onClick={() => void handleRecheckStatus()}
                className="h-8 text-xs"
              >
                <RefreshCw className={`h-3.5 w-3.5 mr-1.5 ${recheckingStatus ? 'animate-spin' : ''}`} />
                {recheckingStatus ? '检测中...' : '重新检测'}
              </Button>
              <Button size="sm" variant="outline" asChild className="h-8 text-xs">
                <Link href="/env-config" onClick={onClose}>
                  <Settings2 className="h-3.5 w-3.5 mr-1.5" />
                  前往设置排查
                </Link>
              </Button>
              <Button type="button" size="sm" onClick={onClose} className="h-8 text-xs">
                知道了
              </Button>
            </div>
          </div>
        </div>
      </div>,
      document.body
    )
  }

  if (!status?.viewerUrl) {
    return null
  }

  const idleMinutes = status.idleTimeoutMinutes || 15
  const sep = status.viewerUrl.includes('?') ? '&' : '?'
  const iframeSrc = `${status.viewerUrl}${sep}_r=${reloadKey}`
  const panelStyle = !fullscreen && customSize
    ? {
        width: `${customSize.width}px`,
        height: `${customSize.height}px`,
        maxWidth: 'calc(100vw - 1.5rem)',
        maxHeight: 'calc(100vh - 1.5rem)',
      }
    : undefined

  return createPortal(
    <>
      <div
        role={minimized ? undefined : 'dialog'}
        aria-modal={minimized ? undefined : true}
        aria-hidden={minimized ? true : undefined}
        aria-label={title || '远程浏览器扫码画布'}
        className={
          minimized
            ? 'fixed inset-0 -z-10 flex items-center justify-center p-2 sm:p-4 opacity-0 invisible pointer-events-none select-none'
            : 'fixed inset-0 z-[10055] flex items-center justify-center bg-slate-950/65 backdrop-blur-[2px] p-2 sm:p-4 overscroll-contain'
        }
      >
        <div
          ref={panelRef}
          style={panelStyle}
          className={`relative flex flex-col overflow-hidden rounded-2xl border border-slate-200/80 dark:border-white/15 bg-white dark:bg-[#111622] shadow-2xl overscroll-contain ${
            resizing ? 'select-none' : 'transition-all'
          } ${
            fullscreen
              ? 'h-[calc(100vh-1rem)] w-[calc(100vw-1rem)]'
              : customSize
              ? ''
              : 'h-[min(86vh,856px)] w-[min(96vw,1272px)]'
          }`}
        >
          {/* 顶部工具栏 */}
          <div className="flex flex-wrap items-center justify-between gap-2 border-b border-slate-200/80 dark:border-white/10 bg-slate-50/90 dark:bg-[#161c2a] px-4 py-2.5">
            <div className="flex items-center gap-2.5 min-w-0">
              <span className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-primary/12 text-primary">
                <MonitorPlay className="h-4 w-4" />
              </span>
              <div className="min-w-0">
                <div className="flex flex-wrap items-center gap-2">
                  <h2 className="text-sm font-semibold text-foreground truncate">
                    {title || '远程浏览器扫码画布'}
                  </h2>
                  <span className="inline-flex items-center gap-1 rounded-full border border-emerald-500/25 bg-emerald-500/10 px-2 py-0.5 text-[10.5px] font-medium text-emerald-700 dark:text-emerald-300">
                    <ShieldCheck className="h-3 w-3" />
                    单端口认证隧道
                  </span>
                </div>
                <p className="text-[11px] text-muted-foreground truncate">
                  {reason || `拖拽右下角可自由调大小；点右上角「—」临时收起随时秒开，关窗不中断抓岗，闲置 ${idleMinutes} 分钟自动停流`}
                </p>
              </div>
            </div>

            <div className="flex items-center gap-1.5 shrink-0">
              {/* 左侧功能组：全部带清晰中文，低误触 */}
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={togglePrivacyMode}
                className={`h-7 px-2.5 text-xs ${
                  privacyMode ? 'border-amber-500/45 bg-amber-500/12 text-amber-700 dark:text-amber-300' : ''
                }`}
                title="一键隐私遮蔽（快捷键 Alt + P / Option + P）"
              >
                {privacyMode ? <EyeOff className="h-3.5 w-3.5 mr-1" /> : <Eye className="h-3.5 w-3.5 mr-1" />}
                {privacyMode ? '恢复画面' : '隐私遮蔽'}
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => setReloadKey((k) => k + 1)}
                className="h-7 px-2.5 text-xs"
                title="重新连接远程画布隧道"
              >
                <RefreshCw className="h-3.5 w-3.5 mr-1" />
                重连
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={stoppingStream}
                onClick={() => void handleStopStreamAndClose()}
                className="h-7 px-2.5 text-xs text-muted-foreground hover:text-rose-600 hover:border-rose-500/35 hover:bg-rose-500/10"
                title="立即停止容器投屏进程释放资源（不影响后台抓岗任务；平时点右侧「—」收起或「×」关闭即可）"
              >
                <PowerOff className="h-3.5 w-3.5 mr-1" />
                停止投屏
              </Button>

              <span aria-hidden="true" className="mx-1 h-4 w-px bg-slate-200 dark:bg-white/10" />

              {/* 右侧标准窗口控制三联：最小化收起 / 全屏 / 关闭 */}
              {onMinimizedChange && (
                <button
                  type="button"
                  onClick={() => onMinimizedChange(true)}
                  aria-label="收起远程画布到右下角"
                  title="临时收起到右下角悬浮条（保持画布热连接，随时 0 秒展开）"
                  className="inline-flex h-7 w-7 items-center justify-center rounded-lg border border-slate-200/80 dark:border-white/10 text-muted-foreground hover:text-foreground hover:bg-muted/60 transition-colors cursor-pointer"
                >
                  <Minus className="h-3.5 w-3.5" />
                </button>
              )}
              <button
                type="button"
                onClick={() => setFullscreen((f) => !f)}
                aria-label={fullscreen ? '退出全屏' : '全屏画布'}
                title={fullscreen ? '退出全屏' : '全屏画布'}
                className="inline-flex h-7 w-7 items-center justify-center rounded-lg border border-slate-200/80 dark:border-white/10 text-muted-foreground hover:text-foreground hover:bg-muted/60 transition-colors cursor-pointer"
              >
                {fullscreen ? <Minimize2 className="h-3.5 w-3.5" /> : <Maximize2 className="h-3.5 w-3.5" />}
              </button>
              <button
                type="button"
                onClick={onClose}
                aria-label="关闭远程画布"
                title="关闭画布窗口（释放前端带宽，后台抓岗不受影响，容器投屏待命 15 分钟）"
                className="inline-flex h-7 w-7 items-center justify-center rounded-lg border border-slate-200/80 dark:border-white/10 text-muted-foreground hover:text-rose-600 hover:border-rose-500/35 hover:bg-rose-500/10 transition-colors cursor-pointer"
              >
                <X className="h-4 w-4" />
              </button>
            </div>
          </div>

          {stopError && (
            <div
              role="alert"
              className="flex items-center justify-between gap-2 border-b border-rose-500/25 bg-rose-500/10 px-4 py-2 text-xs text-rose-700 dark:text-rose-300"
            >
              <span className="inline-flex items-center gap-1.5 min-w-0">
                <AlertCircle className="h-3.5 w-3.5 shrink-0" />
                <span className="truncate">{stopError}</span>
              </span>
              <button
                type="button"
                onClick={() => setStopError(null)}
                className="shrink-0 text-[11px] font-medium underline underline-offset-2 hover:opacity-80 cursor-pointer"
              >
                忽略
              </button>
            </div>
          )}

          {/* 画布主体（接入全局 Alt + P 隐私遮蔽，开启时彻底隐藏并失焦） */}
          <div className="relative flex-1 bg-slate-950 overflow-hidden">
            <iframe
              ref={iframeRef}
              key={reloadKey}
              src={iframeSrc}
              onLoad={bindIframeKeyListener}
              title="择栖远程浏览器画布"
              tabIndex={privacyMode || minimized ? -1 : 0}
              aria-hidden={privacyMode || minimized}
              className={`h-full w-full border-0 transition-opacity duration-150 ${
                privacyMode ? 'privacy-mask-strong opacity-0 invisible pointer-events-none select-none' : ''
              }`}
              allow="clipboard-read; clipboard-write"
            />

            {/* 拖拽缩放期间覆盖透明捕获层，防止 iframe 吞掉 pointermove 事件 */}
            {resizing && <div className="absolute inset-0 z-30 cursor-nwse-resize" />}

            {/* 内置浏览器按需待命引导浮卡：避免初次打开空画布看到纯黑屏误以为断连 */}
            {showStandbyOverlay && (
              <div
                role="status"
                aria-live="polite"
                className="absolute inset-0 z-10 flex items-center justify-center bg-slate-950/70 backdrop-blur-[2px] px-6"
              >
                <div className="w-full max-w-md rounded-2xl border border-white/15 bg-slate-900/95 px-6 py-5 text-center text-white shadow-2xl">
                  <span className="mx-auto inline-flex h-11 w-11 items-center justify-center rounded-2xl border border-emerald-400/30 bg-emerald-500/15 text-emerald-300">
                    {launchingBrowser ? (
                      <Loader2 className="h-5 w-5 animate-spin" />
                    ) : (
                      <MonitorPlay className="h-5 w-5" />
                    )}
                  </span>
                  <div className="mt-3 text-sm font-semibold">
                    {launchingBrowser
                      ? '正在启动容器内置浏览器...'
                      : reason
                      ? '画布隧道已连接 · 正在等待浏览器窗口就绪'
                      : '画布隧道已连接 · 内置浏览器按需待命中'}
                  </div>
                  <p className="mt-1.5 text-xs leading-5 text-slate-300">
                    {reason
                      ? '容器正在拉起开源 Chromium 窗口（通常需 3–8 秒），就绪后本提示会自动消失；如久未弹出可点下方按钮手动打开。'
                      : '为节省容器内存，内置开源 Chromium 平时处于按需待命状态，点击各平台「去登录 / 开始采集」时会自动打开；您也可以先手动打开专用窗口。'}
                  </p>
                  {launchError && (
                    <div className="mt-3 rounded-lg border border-rose-400/35 bg-rose-500/15 px-3 py-1.5 text-[11.5px] text-rose-200">
                      {launchError}
                    </div>
                  )}
                  <div className="mt-4 flex flex-wrap items-center justify-center gap-2">
                    <Button
                      type="button"
                      size="sm"
                      disabled={launchingBrowser}
                      onClick={() => void handleLaunchBrowser()}
                      className="h-8 px-3.5 text-xs"
                    >
                      {launchingBrowser ? (
                        <Loader2 className="h-3.5 w-3.5 mr-1.5 animate-spin" />
                      ) : (
                        <Play className="h-3.5 w-3.5 mr-1.5" />
                      )}
                      {launchingBrowser ? '启动中...' : '立即打开浏览器窗口'}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={() => setStandbyDismissed(true)}
                      className="h-8 border-white/20 bg-white/5 px-3 text-xs text-slate-200 hover:bg-white/15 hover:text-white"
                    >
                      查看原始画面
                    </Button>
                  </div>
                </div>
              </div>
            )}

            {privacyMode && (
              <div
                role="status"
                aria-live="polite"
                className="absolute inset-0 z-20 flex flex-col items-center justify-center gap-3 bg-slate-950 px-6 text-center text-white"
              >
                <span className="inline-flex h-12 w-12 items-center justify-center rounded-2xl bg-amber-500/20 text-amber-300 border border-amber-400/30">
                  <EyeOff className="h-6 w-6" />
                </span>
                <div className="space-y-1 max-w-md">
                  <div className="text-sm font-semibold">隐私演示模式已开启 · 远程浏览器画面已遮蔽</div>
                  <p className="text-xs text-slate-300 leading-5">
                    为防止屏幕共享或录屏泄露招聘账号、简历与沟通记录，画布已彻底隐藏并锁定键盘输入。按{' '}
                    <kbd className="rounded bg-white/15 px-1.5 py-0.5 font-mono text-[11px]">Alt + P</kbd> 或点击下方按钮可立即恢复画面。
                  </p>
                </div>
                <Button
                  ref={restoreButtonRef}
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={togglePrivacyMode}
                  className="border-white/25 bg-white/10 text-white hover:bg-white/20 text-xs"
                >
                  暂时关闭隐私遮蔽并恢复画布
                </Button>
              </div>
            )}
          </div>

          {/* 自由缩放拖拽手柄（非全屏、展开态生效；双击右下角一键恢复默认尺寸） */}
          {!fullscreen && !minimized && (
            <>
              <div
                role="presentation"
                onPointerDown={(e) => startWindowResize('right', e)}
                className="absolute top-12 bottom-4 right-0 z-30 w-1.5 cursor-ew-resize hover:bg-primary/25 transition-colors"
                title="左右拖拽调整画布宽度"
              />
              <div
                role="presentation"
                onPointerDown={(e) => startWindowResize('bottom', e)}
                className="absolute left-4 right-4 bottom-0 z-30 h-1.5 cursor-ns-resize hover:bg-primary/25 transition-colors"
                title="上下拖拽调整画布高度"
              />
              <div
                role="presentation"
                onPointerDown={(e) => startWindowResize('corner', e)}
                onDoubleClick={() => setCustomSize(null)}
                className="absolute right-0 bottom-0 z-40 h-5 w-5 cursor-nwse-resize flex items-end justify-end p-1 group"
                title="拖拽自由调整画布大小（双击恢复默认比例）"
              >
                <span className="block h-2.5 w-2.5 rounded-br border-r-2 border-b-2 border-slate-400/75 group-hover:border-primary transition-colors" />
              </div>
            </>
          )}
        </div>
      </div>

      {/* 临时收起态右下角悬浮胶囊（保持热连接，点击 0 秒展开） */}
      {minimized && (
        <div
          role="region"
          aria-label="已收起的远程浏览器画布"
          className="fixed bottom-5 right-5 z-[10045] flex items-center gap-2 rounded-2xl border border-primary/35 bg-white/95 dark:bg-[#161c2a]/95 px-3.5 py-2 shadow-xl backdrop-blur-md"
        >
          <span className="relative flex h-2 w-2 shrink-0">
            <span className={`absolute inline-flex h-full w-full animate-ping rounded-full opacity-60 ${privacyMode ? 'bg-amber-400' : 'bg-emerald-400'}`} />
            <span className={`relative inline-flex h-2 w-2 rounded-full ${privacyMode ? 'bg-amber-500' : 'bg-emerald-500'}`} />
          </span>
          <MonitorPlay className="h-4 w-4 text-primary shrink-0" />
          <span className="text-xs font-medium text-foreground max-w-[160px] truncate">
            {privacyMode ? '远程画布 · 已隐私遮蔽' : title || '远程画布 · 保持中'}
          </span>
          <Button
            type="button"
            size="sm"
            onClick={() => onMinimizedChange?.(false)}
            className="h-7 px-2.5 text-xs ml-1"
          >
            展开画布
          </Button>
          <button
            type="button"
            onClick={onClose}
            aria-label="关闭远程画布"
            title="关闭画布窗口（不影响后台抓岗，容器投屏待命 15 分钟）"
            className="inline-flex h-7 w-7 items-center justify-center rounded-lg text-muted-foreground hover:text-foreground hover:bg-muted/60 transition-colors cursor-pointer"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}
    </>,
    document.body
  )
}

/**
 * 全局事件监听器包装器：供 Sidebar 挂载一次，全站任意位置调用 requestOpenRemoteBrowser() 即可唤起远程画布。
 */
export function RemoteBrowserModalHost({
  status,
  onStatusChange,
}: {
  status: RemoteBrowserStatusDto | null
  onStatusChange?: (next: RemoteBrowserStatusDto | null) => void
}) {
  const { status: authStatus, phase: authPhase } = useAuthLock()
  const [open, setOpen] = useState(false)
  const [meta, setMeta] = useState<OpenRemoteBrowserDetail>({})
  const [prevAuthPhase, setPrevAuthPhase] = useState(authPhase)
  const [minimized, setMinimized] = useState(false)
  const activeTokenRef = useRef<string | undefined>(undefined)
  const pendingOpenSeqRef = useRef(0)
  const mountedRef = useRef(true)
  const authPhaseRef = useRef(authPhase)
  const statusRef = useRef(status)
  const onStatusChangeRef = useRef(onStatusChange)

  if (prevAuthPhase !== authPhase) {
    setPrevAuthPhase(authPhase)
    if (authPhase !== 'unlocked') {
      if (open) setOpen(false)
      if (minimized) setMinimized(false)
    }
  }

  useEffect(() => {
    authPhaseRef.current = authPhase
    statusRef.current = status
    onStatusChangeRef.current = onStatusChange
  }, [authPhase, status, onStatusChange])

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      pendingOpenSeqRef.current += 1
    }
  }, [])

  useEffect(() => {
    if (authPhase !== 'unlocked') {
      pendingOpenSeqRef.current += 1
      activeTokenRef.current = undefined
    }
  }, [authPhase])

  const handleClose = useCallback(() => {
    pendingOpenSeqRef.current += 1
    activeTokenRef.current = undefined
    setMinimized(false)
    setOpen(false)
  }, [])

  useEffect(() => {
    const onOpenEvent = (event: Event) => {
      const detail = (event as CustomEvent<OpenRemoteBrowserDetail>).detail || {}
      const currentStatus = statusRef.current
      if (currentStatus) {
        const canOpenNow = currentStatus.available || Boolean(detail.allowUnavailable && isRemoteBrowserDegraded(currentStatus))
        if (canOpenNow) {
          pendingOpenSeqRef.current += 1
          detail.handled = true
          activeTokenRef.current = detail.token
          setMeta(detail)
          setMinimized(false)
          setOpen(true)
        }
        return
      }
      // 仅在 SERVER 模式解锁且初始状态尚未返回时按需补拉一次，先登记请求序号与 token，严格先校验序号再写入状态，避免旧回调覆盖新画布
      if (authPhaseRef.current === 'unlocked' && authStatus?.runMode === 'SERVER') {
        const seq = ++pendingOpenSeqRef.current
        activeTokenRef.current = detail.token
        void fetchRemoteBrowserStatus().then((fresh) => {
          if (!mountedRef.current || authPhaseRef.current !== 'unlocked') return
          if (seq !== pendingOpenSeqRef.current) return
          if (!fresh) {
            activeTokenRef.current = undefined
            return
          }
          onStatusChangeRef.current?.(fresh)
          const canOpenFresh = fresh.available || Boolean(detail.allowUnavailable && isRemoteBrowserDegraded(fresh))
          if (canOpenFresh) {
            setMeta(detail)
            setMinimized(false)
            setOpen(true)
          } else {
            activeTokenRef.current = undefined
          }
        })
      }
    }
    const onCloseEvent = (event: Event) => {
      const detail = (event as CustomEvent<CloseRemoteBrowserDetail>).detail || {}
      // 若带 token 关闭，必须精确匹配当前画布/待定请求的 token（防止早先登录请求误关用户手动打开的无 token 画布）
      if (detail.token && detail.token !== activeTokenRef.current) {
        return
      }
      pendingOpenSeqRef.current += 1
      activeTokenRef.current = undefined
      setMinimized(false)
      setOpen(false)
    }
    window.addEventListener(OPEN_REMOTE_BROWSER_EVENT, onOpenEvent)
    window.addEventListener(CLOSE_REMOTE_BROWSER_EVENT, onCloseEvent)
    return () => {
      window.removeEventListener(OPEN_REMOTE_BROWSER_EVENT, onOpenEvent)
      window.removeEventListener(CLOSE_REMOTE_BROWSER_EVENT, onCloseEvent)
    }
  }, [authStatus?.runMode])

  return (
    <RemoteBrowserModal
      status={status}
      open={open}
      minimized={minimized}
      title={meta.title}
      reason={meta.reason}
      allowUnavailable={Boolean(meta.allowUnavailable)}
      onMinimizedChange={setMinimized}
      onClose={handleClose}
      onStatusChange={onStatusChange}
    />
  )
}
