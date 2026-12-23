'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import Link from 'next/link'
import { Loader2, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import {
  type DesktopCloseAction,
  getDesktopCloseBehavior,
  isDesktopClosePreferenceSaveError,
  isTauriDesktop,
  performDesktopWindowClose,
} from '@/lib/desktop-bridge'

declare global {
  interface Window {
    __zeqiRequestClosePrompt?: (exitId?: string, trayAvailable?: boolean) => void
    __zeqiExitCheckFailed?: (id?: string) => void
    __zeqiExitExpired?: (id: string) => void
    __zeqiPendingDeliveryExit?: [string, boolean]
    __zeqiPendingClosePrompt?: boolean
    __zeqiPendingExitCheckFailed?: string
  }
}

/**
 * Tauri 桌面端主窗口关闭询问弹窗：
 * 当关闭行为设为「每次询问」且用户点击窗口右上角关闭按钮时，由 Rust 宿主拦截并唤起本弹窗，
 * 让用户选择「最小化到托盘（后台运行）」或「直接退出」，支持勾选「记住我的选择」。
 */
export default function DesktopCloseGuard() {
  const [open, setOpen] = useState(false)
  const generation = useRef(0)
  const currentExit = useRef<string | undefined>(undefined)
  const [confirmForce, setConfirmForce] = useState(false)
  const [exitId, setExitId] = useState<string>()
  const [trayAvailable, setTrayAvailable] = useState(true)
  const [draining, setDraining] = useState(false)
  const [remember, setRemember] = useState(false)
  const [submitting, setSubmitting] = useState<DesktopCloseAction | null>(null)
  const [closeError, setCloseError] = useState<'save' | 'request' | 'check' | null>(null)

  useEffect(() => {
    if (!isTauriDesktop()) return

    const openPrompt = (id?: string, tray = true) => {
      generation.current++
      currentExit.current = id
      setConfirmForce(false)
      setExitId(id)
      setTrayAvailable(tray)
      setDraining(false)
      setRemember(false)
      setSubmitting(null)
      setCloseError(null)
      setOpen(true)
    }

    window.__zeqiRequestClosePrompt = openPrompt
    window.__zeqiExitCheckFailed = id => {
      openPrompt(id, false)
      setCloseError('check')
    }
    window.__zeqiExitExpired = id => {
      if (currentExit.current === id) {
        generation.current++
        currentExit.current = undefined
        setOpen(false)
      }
      if (window.__zeqiPendingDeliveryExit?.[0] === id) delete window.__zeqiPendingDeliveryExit
    }
    if (window.__zeqiPendingDeliveryExit) {
      openPrompt(...window.__zeqiPendingDeliveryExit)
      delete window.__zeqiPendingDeliveryExit
      window.__zeqiPendingClosePrompt = false
    } else if (typeof window.__zeqiPendingExitCheckFailed === 'string') {
      const pendingId = window.__zeqiPendingExitCheckFailed || undefined
      delete window.__zeqiPendingExitCheckFailed
      openPrompt(pendingId, false)
      setCloseError('check')
    } else if (window.__zeqiPendingClosePrompt) {
      window.__zeqiPendingClosePrompt = false
      openPrompt()
    }
    void getDesktopCloseBehavior(true).catch(() => {})

    return () => {
      if (window.__zeqiRequestClosePrompt === openPrompt) {
        delete window.__zeqiRequestClosePrompt
        delete window.__zeqiExitCheckFailed
        delete window.__zeqiExitExpired
      }
    }
  }, [])

  const submitAction = useCallback(
    async (action: DesktopCloseAction) => {
      if (submitting || draining) return
      if (action === 'cancel' && (closeError === 'request' || (closeError === 'check' && !exitId))) {
        setOpen(false)
        return
      }
      const decision = generation.current
      setSubmitting(action)
      setCloseError(null)
      try {
        await performDesktopWindowClose(action, !exitId && action !== 'cancel' && remember, exitId)
        if (generation.current !== decision) return
        if (action === 'stop_exit' || action === 'force_exit') setDraining(true)
        else setOpen(false)
      } catch (error) {
        if (generation.current !== decision) return
        if (isDesktopClosePreferenceSaveError(error)) {
          setRemember(false)
          setCloseError('save')
        } else {
          setCloseError('request')
        }
      } finally {
        if (generation.current === decision) setSubmitting(null)
      }
    },
    [closeError, remember, submitting, draining, exitId]
  )

  useEffect(() => {
    if (!open) return
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !submitting) {
        e.preventDefault()
        void submitAction('cancel')
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => {
      document.body.style.overflow = prevOverflow
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [open, submitting, submitAction])

  if (!open || typeof document === 'undefined') return null

  return createPortal(
    <div
      className="fixed inset-0 z-[10200] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-labelledby="zeqi-close-dialog-title"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !submitting) {
          void submitAction('cancel')
        }
      }}
    >
      <div
        className="w-full max-w-[340px] rounded-xl border border-slate-200/90 dark:border-white/15 bg-white dark:bg-[#171d29] p-5 shadow-xl space-y-4 animate-in zoom-in-95 duration-150"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between gap-2">
          <h2 id="zeqi-close-dialog-title" className="text-[15px] font-semibold text-foreground">
            {draining ? '正在安全退出' : closeError === 'check' ? '无法确认后台状态' : exitId ? '还有投递任务' : '关闭提示'}
          </h2>
          <button
            type="button"
            disabled={Boolean(submitting) || draining}
            onClick={() => void submitAction('cancel')}
            aria-label="取消关闭"
            className="inline-flex h-6 w-6 items-center justify-center rounded-md text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground transition-colors cursor-pointer shrink-0 disabled:opacity-50"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>

        <p className="text-xs text-muted-foreground leading-5">
          {draining ? '已停止后续投递，正在等待平台返回结果。请保留窗口。'
            : closeError === 'check' ? '暂时无法确认后台任务是否结束，已保留工作台。'
            : exitId ? '等待中的投递已暂停。已开始的操作可能无法撤回。取消退出或超过 85 秒未选择，将恢复原计划。'
            : '收起到系统托盘可在后台继续运行。'}
        </p>

        {closeError && (
          <p id="zeqi-close-error" role="alert" className="text-xs leading-5 text-rose-700 dark:text-rose-300">
            {closeError === 'check' ? confirmForce ? '强制退出会中断任务，已发出的申请无法撤回。重启后请先核对投递记录，避免重复发送。' : '请先到任务中心核对投递记录。' : closeError === 'save'
              ? '保存设置失败，已取消勾选，可重新点击。'
              : '操作已失效，请重新点击窗口关闭按钮。'}
          </p>
        )}

        {!exitId && closeError !== 'check' && closeError !== 'request' && <div className="flex items-center justify-between gap-2 text-xs">
          <label className="inline-flex items-center gap-1.5 text-muted-foreground hover:text-foreground cursor-pointer select-none">
            <input
              type="checkbox"
              checked={remember}
              disabled={Boolean(submitting)}
              aria-describedby={closeError === 'save' ? 'zeqi-close-error' : undefined}
              onChange={(e) => setRemember(e.target.checked)}
              className="h-3.5 w-3.5 rounded border-slate-300 accent-primary cursor-pointer"
            />
            <span>不再提醒</span>
          </label>
          <Link
            href="/env-config?tab=appearance"
            title="在「设置 → 外观与隐私」修改关闭行为"
            onClick={() => void submitAction('cancel')}
            className="text-[11px] text-muted-foreground/75 hover:text-primary transition-colors"
          >
            设置
          </Link>
        </div>}

        {!draining && <div className="flex flex-wrap items-center justify-end gap-2 pt-0.5">
          {(exitId || closeError === 'check' || closeError === 'request') && <Button type="button" size="sm" variant="outline"
            disabled={!!submitting} onClick={() => void submitAction('cancel')}>{exitId ? '取消退出' : '知道了'}</Button>}
          {closeError === 'check' && exitId?.startsWith('failed-') && <Button type="button" size="sm" variant="destructive"
            disabled={!!submitting} onClick={() => confirmForce ? void submitAction('force_exit') : setConfirmForce(true)}>
            {confirmForce ? '确认强制退出' : '强制退出'}
          </Button>}
          {closeError !== 'check' && closeError !== 'request' && <>
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={Boolean(submitting)}
            onClick={() => void submitAction(exitId ? 'stop_exit' : 'exit')}
            className="h-8 rounded-lg px-3 text-xs"
          >
            {submitting === 'exit' && <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />}
            {exitId ? '停止后续并安全退出' : submitting === 'exit' ? '退出中…' : '直接退出'}
          </Button>
          {trayAvailable && <Button
            type="button"
            size="sm"
            autoFocus
            disabled={Boolean(submitting)}
            onClick={() => void submitAction('tray')}
            className="h-8 rounded-lg px-3.5 text-xs"
          >
            {submitting === 'tray' && <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />}
            {submitting === 'tray' ? '收起中…' : exitId ? '继续后台运行' : '最小化到托盘'}
          </Button>}
          </>}
        </div>}
      </div>
    </div>,
    document.body
  )
}
