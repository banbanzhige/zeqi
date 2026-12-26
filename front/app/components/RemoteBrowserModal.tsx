'use client'

import Link from 'next/link'
import { useCallback, useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { AlertCircle, AlertTriangle, Eye, EyeOff, Maximize2, Minimize2, MonitorPlay, PowerOff, RefreshCw, Settings2, ShieldCheck, X } from 'lucide-react'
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
  stopRemoteBrowserStream,
} from '@/lib/remote-browser'

interface RemoteBrowserModalProps {
  status: RemoteBrowserStatusDto | null
  open: boolean
  title?: string
  reason?: string
  allowUnavailable?: boolean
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
  title,
  reason,
  allowUnavailable = false,
  onClose,
  onStatusChange,
}: RemoteBrowserModalProps) {
  const { phase: authPhase } = useAuthLock()
  const { privacyMode, togglePrivacyMode } = usePrivacy()
  const [reloadKey, setReloadKey] = useState(0)
  const [fullscreen, setFullscreen] = useState(false)
  const [stoppingStream, setStoppingStream] = useState(false)
  const [recheckingStatus, setRecheckingStatus] = useState(false)
  const [stopError, setStopError] = useState<string | null>(null)
  const iframeRef = useRef<HTMLIFrameElement | null>(null)
  const restoreButtonRef = useRef<HTMLButtonElement | null>(null)
  const iframeKeyCleanupRef = useRef<(() => void) | null>(null)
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

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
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

  // 同源 noVNC iframe 获得焦点时，复用全局快捷键判定确保 Alt + P / macOS Option + P 立即触发隐私遮蔽并过滤长按重复事件
  const bindIframeKeyListener = useCallback(() => {
    detachIframeKeyListener()
    try {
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

  // 开启隐私模式时强制将焦点移出 noVNC iframe，杜绝盲打透传至远程 Chromium 且恢复 Escape 关窗
  useEffect(() => {
    if (!canStream || !privacyMode) return
    try {
      iframeRef.current?.blur()
    } catch {
      // 忽略焦点异常
    }
    restoreButtonRef.current?.focus()
  }, [canStream, privacyMode])

  // 弹窗可见期间锁定页面背景滚动（防止手机触屏或长页面穿透滚动）
  useEffect(() => {
    if (!modalVisible || typeof document === 'undefined') return
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => {
      document.body.style.overflow = prevOverflow
    }
  }, [modalVisible])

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

  // Escape 关闭弹窗（捕获阶段阻断冒泡，避免同时关闭下方的岗位抽屉或新手引导弹窗）
  useEffect(() => {
    if (!modalVisible) return
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault()
        event.stopImmediatePropagation()
        onClose()
      }
    }
    window.addEventListener('keydown', onKeyDown, true)
    return () => window.removeEventListener('keydown', onKeyDown, true)
  }, [modalVisible, onClose])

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

  return createPortal(
    <div
      role="dialog"
      aria-modal="true"
      aria-label={title || '远程浏览器扫码画布'}
      className="fixed inset-0 z-[10055] flex items-center justify-center bg-slate-950/65 backdrop-blur-[2px] p-2 sm:p-4 overscroll-contain"
    >
      <div
        className={`flex flex-col overflow-hidden rounded-2xl border border-slate-200/80 dark:border-white/15 bg-white dark:bg-[#111622] shadow-2xl transition-all overscroll-contain ${
          fullscreen ? 'h-[calc(100vh-1rem)] w-[calc(100vw-1rem)]' : 'h-[min(86vh,860px)] w-[min(96vw,1280px)]'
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
                {reason || `支持电脑鼠标与手机触屏完成扫码登录或滑块验证；关闭画布不中断后台抓岗，闲置 ${idleMinutes} 分钟自动停止投屏`}
              </p>
            </div>
          </div>

          <div className="flex items-center gap-1.5 shrink-0">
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
            >
              <RefreshCw className="h-3.5 w-3.5 mr-1" />
              重连画布
            </Button>
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={stoppingStream}
              onClick={() => void handleStopStreamAndClose()}
              className="h-7 px-2.5 text-xs"
              title="立即停止投屏进程（不影响后台正在运行的抓岗任务）"
            >
              <PowerOff className="h-3.5 w-3.5 mr-1" />
              停止投屏
            </Button>
            <button
              type="button"
              onClick={() => setFullscreen((f) => !f)}
              aria-label={fullscreen ? '退出全屏' : '全屏画布'}
              className="inline-flex h-7 w-7 items-center justify-center rounded-lg border border-slate-200/80 dark:border-white/10 text-muted-foreground hover:text-foreground hover:bg-muted/60 transition-colors cursor-pointer"
            >
              {fullscreen ? <Minimize2 className="h-3.5 w-3.5" /> : <Maximize2 className="h-3.5 w-3.5" />}
            </button>
            <button
              type="button"
              onClick={onClose}
              aria-label="关闭远程画布"
              className="inline-flex h-7 w-7 items-center justify-center rounded-lg border border-slate-200/80 dark:border-white/10 text-muted-foreground hover:text-foreground hover:bg-muted/60 transition-colors cursor-pointer"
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
            tabIndex={privacyMode ? -1 : 0}
            aria-hidden={privacyMode}
            className={`h-full w-full border-0 transition-opacity duration-150 ${
              privacyMode ? 'privacy-mask-strong opacity-0 invisible pointer-events-none select-none' : ''
            }`}
            allow="clipboard-read; clipboard-write"
          />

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
      </div>
    </div>,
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
  const activeTokenRef = useRef<string | undefined>(undefined)
  const pendingOpenSeqRef = useRef(0)
  const mountedRef = useRef(true)
  const authPhaseRef = useRef(authPhase)
  const statusRef = useRef(status)
  const onStatusChangeRef = useRef(onStatusChange)

  if (prevAuthPhase !== authPhase) {
    setPrevAuthPhase(authPhase)
    if (authPhase !== 'unlocked' && open) {
      setOpen(false)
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
      title={meta.title}
      reason={meta.reason}
      allowUnavailable={Boolean(meta.allowUnavailable)}
      onClose={handleClose}
      onStatusChange={onStatusChange}
    />
  )
}
