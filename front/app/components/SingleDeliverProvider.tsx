'use client'

import { createContext, useCallback, useContext, useEffect, useId, useMemo, useRef, useState, type ReactNode } from 'react'
import { usePathname } from 'next/navigation'
import Link from 'next/link'
import { AlertTriangle, CheckCircle2, ChevronDown, ChevronUp, Loader2, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { createSSEWithBackoff } from '@/lib/sse'
import { notifyOffersBadgeRefresh } from '@/lib/offers-badge'
import type { PlatformId } from '@/lib/platforms'
import { isActiveAnalysisTask, mergeAnalysisTasks } from '@/lib/analysis-tasks'
import {
  DELIVER_ITEM_FINISHED, QUEUE_API, QUEUE_CHANGED, QUEUE_STREAM,
  batchApi, enqueue, imageWarning, isPending, outcomeLabel, postQueueAction, queuePlatform, queueRequest,
  type Activity, type DeliveryRecord, type QueueConfirmDialog, type QueueSnapshot,
} from '@/lib/queue-center'
import type { AnalysisTask } from '@/app/boss/analysis/AiDeepReportPanel'
import type { GreetingDeliveryOptions, GreetingTargetJob } from '@/app/boss/components/BossGreetingConfirmModal'
import type { SingleDeliverTargetJob } from '@/app/components/workbench/PlatformSingleDeliverModal'
import type { BatchDeliverSnapshot } from './workbench/BatchDeliverModal'
import { useAuthLock } from './AuthLockProvider'

export const SINGLE_DELIVER_FINISHED_EVENT = DELIVER_ITEM_FINISHED

export interface SingleDeliverFinishedDetail {
  itemId: string
  platform: PlatformId
  jobId: number
  jobKey: string
  trackId?: number | null
  success: boolean
  jobClosed: boolean
  skipped: boolean
  imageResumeWarning: boolean
  imageResumeStatus?: string | null
  unconfirmed: boolean
  loginExpired: boolean
  riskPaused: boolean
  status: DeliveryRecord['status']
  message: string
}

type StartDeliverResult = { accepted: boolean; error?: string }
type Sending = { platform: PlatformId; jobId: number; status: 'sending' }
type QueueContext = {
  snapshot: QueueSnapshot | null
  refreshing: boolean
  offline: boolean
  refresh: () => Promise<void>
  aiTasks: AnalysisTask[]
  activeTask: Sending | null
  isJobSending: (platform: string, id: number) => boolean
  isSubmitting: (platform: string, id: number) => boolean
  confirmAction: (dialog: QueueConfirmDialog) => Promise<boolean>
  startBossDeliver: (job: GreetingTargetJob, options: GreetingDeliveryOptions) => Promise<StartDeliverResult>
  startPlatformDeliver: (platform: PlatformId, job: SingleDeliverTargetJob) => Promise<StartDeliverResult>
}
const unavailable = async () => ({ accepted: false, error: '后台任务尚未就绪' })
const Context = createContext<QueueContext>({
  snapshot: null, refreshing: false, offline: false, refresh: async () => {}, aiTasks: [], activeTask: null,
  isJobSending: () => false, isSubmitting: () => false, confirmAction: async () => false,
  startBossDeliver: unavailable, startPlatformDeliver: unavailable,
})

export function useSingleDeliver() { return useContext(Context) }
export const useQueueCenter = useSingleDeliver

function emitResult(row: DeliveryRecord) {
  const detail: SingleDeliverFinishedDetail = {
    ...row, jobClosed: !!row.jobClosed, success: row.status === 'SUCCESS', skipped: row.status === 'SKIPPED',
    unconfirmed: row.status === 'UNCONFIRMED', loginExpired: row.resultCode === 'LOGIN', riskPaused: row.resultCode === 'RISK',
    imageResumeWarning: imageWarning(row), message: outcomeLabel(row) || '请核对投递结果',
  }
  window.dispatchEvent(new CustomEvent(SINGLE_DELIVER_FINISHED_EVENT, { detail }))
}

export function SingleDeliverProvider({ children }: { children: ReactNode }) {
  const { phase } = useAuthLock()
  const [snapshot, setSnapshot] = useState<QueueSnapshot | null>(null)
  const [aiTasks, setAiTasks] = useState<AnalysisTask[]>([])
  const [offline, setOffline] = useState(false)
  const [refreshing, setRefreshing] = useState(false)
  const [submitting, setSubmitting] = useState<Set<string>>(new Set())
  const [notice, setNotice] = useState<DeliveryRecord | null>(null)
  const [activeConfirm, setActiveConfirm] = useState<{ id: number; dialog: QueueConfirmDialog } | null>(null)
  const confirmSeq = useRef(0)
  const confirmQueue = useRef<Array<{ id: number; dialog: QueueConfirmDialog; resolve: (value: boolean) => void }>>([])
  const pending = useRef(new Set<string>())
  const accepted = useRef(new Set<string>())
  const current = useRef<QueueSnapshot | null>(null)
  const results = useRef(new Map<string, string>())
  const request = useRef<AbortController | null>(null)
  const unlocked = phase === 'unlocked'

  const clearConfirmQueue = useCallback(() => {
    const items = confirmQueue.current.splice(0)
    setActiveConfirm(null)
    for (const item of items) {
      item.resolve(false)
    }
  }, [])

  const confirmAction = useCallback((dialog: QueueConfirmDialog) => {
    if (!unlocked) return Promise.resolve(false)
    return new Promise<boolean>((resolve) => {
      const entry = { id: ++confirmSeq.current, dialog, resolve }
      confirmQueue.current.push(entry)
      if (confirmQueue.current.length === 1) {
        setActiveConfirm({ id: entry.id, dialog: entry.dialog })
      }
    })
  }, [unlocked])

  const resolveConfirm = useCallback((confirmed: boolean) => {
    const currentItem = confirmQueue.current.shift()
    const nextItem = confirmQueue.current[0]
    setActiveConfirm(nextItem ? { id: nextItem.id, dialog: nextItem.dialog } : null)
    currentItem?.resolve(confirmed)
  }, [])

  useEffect(() => clearConfirmQueue, [clearConfirmQueue])

  const apply = useCallback((next: QueueSnapshot, fromStream = false) => {
    if (!next?.instanceId || !Array.isArray(next.latestDeliveries)) return
    const prior = current.current
    if (prior?.instanceId === next.instanceId && prior.version >= next.version) return
    if (fromStream) request.current?.abort()
    current.current = next
    setSnapshot(next)
    const seen = results.current
    let changed = false
    const rows = new Map(next.latestDeliveries.map(row => [row.itemId, row]))
    for (const row of next.issues) rows.set(row.itemId, row)
    for (const { platform, snapshot: run } of next.deliveries) {
      for (const item of run.items) {
        if (!rows.has(item.itemId) && item.itemId && run.runId) rows.set(item.itemId, {
          ...item, platform, runId: run.runId, sequence: 0, acknowledged: false,
        })
      }
    }
    for (const row of Array.from(rows.values()).reverse()) {
      const previous = seen.get(row.itemId)
      const state = row.status + '/' + (row.imageResumeStatus || '') + '/' + row.resultCode
      seen.set(row.itemId, state)
      if (isPending(row) || previous === state) continue
      const local = accepted.current.delete(row.itemId)
      if (!prior && !local) continue
      if (!previous && !local && prior && row.sequence > 0 &&
          prior.latestDeliveries.some(r => r.sequence >= row.sequence) && prior.instanceId === next.instanceId) continue
      emitResult(row)
      if (row.status === 'SUCCESS') changed = true
      if (row.resultCode !== 'REVIEWED') setNotice(row)
    }
    for (const id of seen.keys()) if (!rows.has(id) && !accepted.current.has(id)) seen.delete(id)
    if (changed) notifyOffersBadgeRefresh()
  }, [])

  const refresh = useCallback(async () => {
    if (!unlocked || document.hidden) return
    request.current?.abort()
    const controller = new AbortController()
    request.current = controller
    setRefreshing(true)
    try {
      const next = await queueRequest<QueueSnapshot>(QUEUE_API + '/overview', { signal: controller.signal })
      if (!controller.signal.aborted) {
        apply(next)
        setOffline(false)
      }
    } catch {
      if (!controller.signal.aborted) setOffline(true)
    } finally {
      if (request.current === controller) setRefreshing(false)
    }
  }, [apply, unlocked])

  useEffect(() => {
    if (!unlocked) {
      clearConfirmQueue()
      current.current = null
      results.current.clear()
      accepted.current.clear()
      setSnapshot(null)
      setNotice(null)
      setAiTasks([])
      return
    }
    let fallback: number | undefined
    let alive = true
    const restore = () => { if (!document.hidden) void refresh() }
    const disconnected = () => {
      setOffline(true)
      if (fallback == null) fallback = window.setInterval(restore, 10000)
    }
    const client = createSSEWithBackoff(QUEUE_STREAM, {
      onError: disconnected,
      listeners: [
        { name: 'snapshot', handler: event => {
          if (!alive) return
          try {
            apply(JSON.parse(event.data), true)
            setOffline(false)
            window.clearInterval(fallback)
            fallback = undefined
          } catch { disconnected() }
        } },
        { name: 'ai-snapshot', handler: event => {
          const data = JSON.parse(event.data)
          if (alive && Array.isArray(data.tasks)) setAiTasks(data.tasks)
        } },
        { name: 'task-update', handler: event => {
          const data = JSON.parse(event.data)
          if (alive && data.task) setAiTasks(old => mergeAnalysisTasks(old, [data.task], 50))
        } },
        { name: 'ping', handler: () => {} },
      ],
    })
    if (typeof EventSource === 'undefined') { disconnected(); restore() }
    else if (!current.current) restore()
    document.addEventListener('visibilitychange', restore)
    window.addEventListener(QUEUE_CHANGED, restore)
    return () => {
      alive = false
      client.close()
      request.current?.abort()
      window.clearInterval(fallback)
      document.removeEventListener('visibilitychange', restore)
      window.removeEventListener(QUEUE_CHANGED, restore)
    }
  }, [apply, clearConfirmQueue, refresh, unlocked])

  const live = useMemo(() => (snapshot?.deliveries ?? []).flatMap(({ platform, snapshot: run }) =>
    run.items.filter(isPending).map(item => ({ platform, jobId: item.jobId, status: 'sending' as const }))), [snapshot])
  const isSubmitting = useCallback((platform: string, jobId: number) => submitting.has(platform + ':' + jobId), [submitting])
  const isJobSending = useCallback((platform: string, jobId: number) => isSubmitting(platform, jobId) ||
    live.some(x => x.platform === platform && x.jobId === jobId), [isSubmitting, live])

  const start = useCallback(async (platform: PlatformId, job: SingleDeliverTargetJob, options?: GreetingDeliveryOptions) => {
    if (!unlocked || !queuePlatform(platform)?.supportsSingleDeliver) {
      return { accepted: false, error: '该平台暂不能在站内投递' }
    }
    const key = platform + ':' + job.id
    if (pending.current.has(key) || isJobSending(platform, job.id)) return { accepted: false, error: '该岗位已在处理中' }
    pending.current.add(key)
    setSubmitting(new Set(pending.current))
    try {
      const receipt = await enqueue(platform, {
        jobId: job.id, jobName: job.jobName, companyName: job.companyName,
        salary: job.salary, trackId: job.trackId, ...options,
      }, confirmAction)
      if (!results.current.has(receipt.itemId)) accepted.current.add(receipt.itemId)
      void refresh()
      return { accepted: true }
    } catch (error) {
      void refresh()
      return { accepted: false, error: error instanceof Error ? error.message : '尚未确认是否加入，请先核对队列' }
    } finally {
      pending.current.delete(key)
      setSubmitting(new Set(pending.current))
    }
  }, [confirmAction, isJobSending, refresh, unlocked])

  return <Context.Provider value={{
    snapshot, offline, refreshing, refresh, aiTasks, activeTask: live[0] || null, isJobSending, isSubmitting,
    confirmAction,
    startBossDeliver: (job, options) => start('boss', job, options),
    startPlatformDeliver: (platform, job) => start(platform, job),
  }}>
    {children}
    {unlocked && <QueueCapsule notice={notice} dismiss={() => setNotice(null)} />}
    {unlocked && activeConfirm && <QueueConfirmModal key={activeConfirm.id} dialog={activeConfirm.dialog} onResolve={resolveConfirm} />}
  </Context.Provider>
}

function QueueConfirmModal({
  dialog,
  onResolve,
}: {
  dialog: QueueConfirmDialog
  onResolve: (confirmed: boolean) => void
}) {
  const ref = useRef<HTMLDialogElement | null>(null)
  const titleId = useId()
  const descId = useId()
  const resolvedRef = useRef(false)
  const onResolveRef = useRef(onResolve)
  onResolveRef.current = onResolve

  useEffect(() => {
    const el = ref.current
    if (!el) return
    resolvedRef.current = false
    el.returnValue = ''
    if (!el.open) {
      el.showModal()
    }
    const finish = (confirmed: boolean) => {
      if (resolvedRef.current) return
      resolvedRef.current = true
      el.returnValue = ''
      onResolveRef.current(confirmed)
    }
    const handleClose = () => {
      finish(el.returnValue === 'confirm')
    }
    el.addEventListener('close', handleClose)

    let cleanupOutside: (() => void) | undefined
    if (typeof HTMLDialogElement !== 'undefined' && !('closedBy' in HTMLDialogElement.prototype)) {
      const outside = (e: PointerEvent) => {
        const r = el.getBoundingClientRect()
        return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom
      }
      let pressedOutside = false
      const onDown = (e: PointerEvent) => { pressedOutside = outside(e) }
      const onUp = (e: PointerEvent) => {
        if (pressedOutside && outside(e) && el.open) el.close('cancel')
        pressedOutside = false
      }
      el.addEventListener('pointerdown', onDown)
      el.addEventListener('pointerup', onUp)
      cleanupOutside = () => {
        el.removeEventListener('pointerdown', onDown)
        el.removeEventListener('pointerup', onUp)
      }
    }

    return () => {
      el.removeEventListener('close', handleClose)
      cleanupOutside?.()
      if (el.open) {
        el.close('cancel')
      }
    }
  }, [])

  return (
    <dialog
      ref={ref}
      aria-labelledby={titleId}
      aria-describedby={descId}
      {...({ closedby: 'any' } as Record<string, string>)}
      className="m-auto w-[calc(100vw-2rem)] max-w-[360px] rounded-xl border border-border bg-card p-5 text-card-foreground shadow-xl backdrop:bg-slate-950/45 dark:backdrop:bg-black/65 backdrop:backdrop-blur-[2px]"
    >
      <div className="space-y-4">
        <div className="flex items-start justify-between gap-2">
          <h1 id={titleId} className="text-[15px] font-semibold text-foreground">
            {dialog.title}
          </h1>
          <form method="dialog">
            <button
              type="submit"
              value="cancel"
              aria-label="关闭确认弹窗"
              className="inline-flex h-6 w-6 shrink-0 cursor-pointer items-center justify-center rounded-md text-muted-foreground transition-colors hover:bg-muted hover:text-foreground"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </form>
        </div>
        <p id={descId} className="text-xs leading-5 text-muted-foreground">
          {dialog.message}
        </p>
        <form method="dialog" className="flex flex-wrap items-center justify-end gap-2 pt-0.5">
          <Button type="submit" value="cancel" size="sm" variant="outline" autoFocus className="h-8 rounded-lg px-3 text-xs">
            {dialog.cancelLabel || '取消'}
          </Button>
          <Button
            type="submit"
            value="confirm"
            size="sm"
            variant={dialog.destructive ? 'destructive' : 'default'}
            className="h-8 rounded-lg px-3.5 text-xs"
          >
            {dialog.confirmLabel}
          </Button>
        </form>
      </div>
    </dialog>
  )
}

export function DeliveryList({ platform, run }: { platform: PlatformId; run: BatchDeliverSnapshot }) {
  const { refresh } = useQueueCenter()
  const [busy, setBusy] = useState('')
  const [error, setError] = useState('')
  const action = async (itemId?: string, wait = false) => {
    if (!run.runId || busy) return
    setBusy(itemId || 'stop')
    setError('')
    try {
      if (itemId && wait) await postQueueAction(batchApi(platform) + '/runs/' + run.runId + '/items/' + itemId + '/wait')
      else if (itemId) await queueRequest(batchApi(platform) + '/runs/' + run.runId + '/items/' + itemId, { method: 'DELETE' })
      else await postQueueAction(batchApi(platform) + '/stop', { runId: run.runId })
    } catch (e) { setError(e instanceof Error ? e.message : '操作未完成') }
    finally { await refresh(); setBusy('') }
  }
  return <div className="space-y-2 py-1">
    <div className="flex flex-wrap items-center justify-between gap-2 text-sm">
      <strong>{queuePlatform(platform)?.shortLabel ?? platform} · 投递 {run.processed}/{run.total}</strong>
      {run.state === 'RUNNING' && <button className="rounded-lg border px-2.5 py-1 text-xs hover:bg-muted disabled:opacity-60"
        disabled={!!busy || run.stopRequested} onClick={() => void action()}>{run.stopRequested || busy === 'stop' ? '停止中…' : '停止后续'}</button>}
    </div>
    {run.circuitBreakReason && <p className="privacy-mask text-xs text-amber-700 dark:text-amber-300">{run.circuitBreakReason}</p>}
    {error && <p role="alert" className="privacy-mask text-xs text-destructive">{error}</p>}
    <ol className="max-h-64 divide-y overflow-y-auto">
      {run.items.map(item => <li key={item.itemId} className="flex items-center gap-3 py-2 text-xs">
        <div className="min-w-0 flex-1">
          <p className="privacy-mask truncate font-medium">{item.jobName || '所选岗位'}{item.companyName ? ' · ' + item.companyName : ''}</p>
          {item.message && <p className="privacy-mask mt-0.5 break-words text-muted-foreground">{item.message}</p>}
        </div>
        {item.status === 'PENDING' && item.resultCode === 'WAIT_CONFIRM' && !run.stopRequested
          ? <button className="shrink-0 rounded-lg border px-2 py-1 text-primary" disabled={!!busy}
              onClick={() => void action(item.itemId, true)}>同意等 20 秒</button>
          : <span className="shrink-0">{outcomeLabel(item)}</span>}
        {item.status === 'PENDING' && !run.stopRequested && <button className="shrink-0 text-primary hover:underline"
          disabled={!!busy} onClick={() => void action(item.itemId)}>移出</button>}
      </li>)}
    </ol>
  </div>
}

export function ActiveScanTrack({ status, compact = false }: { status: Activity['snapshot']; compact?: boolean }) {
  const name = status.currentActiveTrackName?.trim()
  const index = status.currentActiveTrackIndex
  const total = status.currentTotalActiveTracks
  const hasPosition = index != null && total != null && index > 0 && index <= total
  if (!status.isRunning || (!name && !hasPosition)) return null
  return <span className="flex min-w-0 items-center gap-2 text-sm font-medium">
    {name && <span className={'privacy-mask min-w-0 ' + (compact ? 'max-w-40 truncate' : 'break-all')}>{name}</span>}
    {hasPosition && <span className="shrink-0 text-xs tabular-nums text-muted-foreground">{index}/{total} 方向</span>}
  </span>
}

function QueueCapsule({ notice, dismiss }: { notice: DeliveryRecord | null; dismiss: () => void }) {
  const path = usePathname()
  const { snapshot, aiTasks, offline } = useQueueCenter()
  const [open, setOpen] = useState(false)
  const [hovered, setHovered] = useState(false)
  const [hidden, setHidden] = useState('')
  const running = snapshot?.deliveries.filter(d => d.snapshot.state === 'RUNNING') ?? []
  const scans = snapshot?.activities.filter(a => a.snapshot.isRunning && a.snapshot.currentTriggerSource === 'MANUAL') ?? []
  const issue = snapshot?.issues[0]
  const manualAi = aiTasks.filter(task => isActiveAnalysisTask(task) && task.taskSource === 'MANUAL')
  const warning = notice?.status === 'FAILED' || notice?.status === 'UNCONFIRMED' || (notice && imageWarning(notice))
  const issueKey = issue ? issue.itemId + issue.updatedAt : ''
  const showIssue = !!issue && hidden !== issueKey
  const primary = running[0]
  const active = primary || scans.length > 0 || manualAi.length > 0
  const dismissRef = useRef(dismiss)
  dismissRef.current = dismiss
  useEffect(() => {
    if (!notice || warning || hovered || open || active) return
    const timer = window.setTimeout(() => dismissRef.current(), 8000)
    return () => window.clearTimeout(timer)
  }, [active, hovered, open, warning, notice])
  if (!snapshot || path === '/queues' || (!active && !notice && !showIssue)) return null
  const label = showIssue ? '有 ' + snapshot.pendingCount.needsAction + ' 项需要核对'
    : primary ? (queuePlatform(primary.platform)?.shortLabel ?? primary.platform) + ' · 投递 ' + primary.snapshot.processed + '/' + primary.snapshot.total
    : scans.length ? <>{queuePlatform(scans[0].platform)?.shortLabel ?? scans[0].platform} · 正在采集
      {!open && <ActiveScanTrack status={scans[0].snapshot} compact />}</>
    : manualAi.length ? '正在研判 ' + manualAi.length + ' 个岗位'
    : notice ? outcomeLabel(notice) : ''
  const Icon = showIssue || warning ? AlertTriangle : active ? Loader2 : CheckCircle2
  return <aside aria-label="后台任务" className="fixed bottom-20 right-4 z-[9980] max-w-[calc(100vw-2rem)] rounded-2xl border bg-card text-card-foreground shadow-xl"
    onMouseEnter={() => setHovered(true)} onMouseLeave={() => setHovered(false)}
    onFocus={() => setHovered(true)} onBlur={e => { if (!e.currentTarget.contains(e.relatedTarget)) setHovered(false) }}>
    <div className="flex items-center gap-1 px-2 py-1.5">
      <button className="flex min-w-0 items-center gap-2 px-2 py-1.5 text-left text-sm font-medium" aria-expanded={open} onClick={() => setOpen(!open)}>
        <Icon className={'h-4 w-4 shrink-0 ' + (showIssue || warning ? 'text-amber-600' : active ? 'animate-spin text-primary' : 'text-primary')} />
        <span role="status" className="min-w-0">{offline ? '正在重新连接' : label}</span>{open ? <ChevronDown size={15} /> : <ChevronUp size={15} />}
      </button>
      {(!active || showIssue) && <button className="rounded-lg p-2 hover:bg-muted" aria-label="关闭提示" onClick={() => {
        setHidden(issueKey); dismiss(); setOpen(false)
      }}><X size={15} /></button>}
    </div>
    {open && <div className="max-h-[55vh] w-[370px] max-w-full space-y-3 overflow-auto border-t px-4 py-3">
      {running.map(({ platform, snapshot }) => <DeliveryList key={snapshot.runId} platform={platform} run={snapshot} />)}
      {scans.map(({ platform, snapshot: status }) => <div key={platform} className="space-y-1">
        <div className="flex flex-wrap items-center gap-x-2 text-sm font-medium">
          <span>{queuePlatform(platform)?.shortLabel ?? platform} · 采集</span>
          <ActiveScanTrack status={status} />
        </div>
        <p className="privacy-mask break-words text-xs text-muted-foreground">{status.currentProgressMessage || '正在采集'}</p>
      </div>)}
      {notice && <p className="text-xs">{queuePlatform(notice.platform)?.shortLabel ?? notice.platform} · {outcomeLabel(notice)}</p>}
      <Link className="block text-sm font-medium text-primary hover:underline" href="/queues" onClick={() => setOpen(false)}>
        {showIssue ? '前往核对结果' : '查看全部任务'}
      </Link>
    </div>}
  </aside>
}
