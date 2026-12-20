'use client'

import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type FocusEvent,
  type ReactNode,
} from 'react'
import { createPortal } from 'react-dom'
import {
  AlertTriangle,
  CheckCircle2,
  ExternalLink,
  Loader2,
  Maximize2,
  Minimize2,
  Send,
  X,
  XCircle,
} from 'lucide-react'
import { API_BASE } from '@/lib/api'
import { handleControlledJobLinkClick } from '@/lib/controlled-browser'
import { notifyOffersBadgeRefresh } from '@/lib/offers-badge'
import { getPlatformDescriptor, normalizePlatformId, type PlatformId } from '@/lib/platforms'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import type {
  GreetingDeliveryOptions,
  GreetingTargetJob,
} from '@/app/boss/components/BossGreetingConfirmModal'
import type { SingleDeliverTargetJob } from '@/app/components/workbench/PlatformSingleDeliverModal'

export const SINGLE_DELIVER_FINISHED_EVENT = 'zeqi:single-deliver-finished'

export interface SingleDeliverFinishedDetail {
  taskId: number
  platform: PlatformId
  jobId: number
  success: boolean
  jobClosed: boolean
  skipped: boolean
  imageResumeWarning: boolean
  imageResumeStatus?: string | null
  unconfirmed: boolean
  loginExpired: boolean
  riskPaused: boolean
  tone: 'success' | 'warn' | 'error'
  message: string
}

export interface SingleDeliverTask {
  taskId: number
  platform: PlatformId
  platformLabel: string
  actionLabel: string
  jobId: number
  jobName: string
  companyName?: string
  jobUrl?: string
  withImageResume?: boolean
  status: 'sending' | 'success' | 'warn' | 'error'
  message: string
  startedAt: number
  finishedAt?: number
  imageResumeWarning?: boolean
  imageResumeStatus?: string | null
  jobClosed?: boolean
  skipped?: boolean
  unconfirmed?: boolean
  loginExpired?: boolean
  riskPaused?: boolean
}

export interface StartDeliverResult {
  accepted: boolean
  error?: string
}

export interface SingleDeliverContextValue {
  activeTask: SingleDeliverTask | null
  isSending: boolean
  elapsedSeconds: number
  isJobSending: (platform: PlatformId | string, jobId: number) => boolean
  startBossDeliver: (
    job: GreetingTargetJob,
    options: GreetingDeliveryOptions
  ) => StartDeliverResult
  startPlatformDeliver: (
    platform: PlatformId,
    job: SingleDeliverTargetJob
  ) => StartDeliverResult
  dismissTask: () => void
}

const DEFAULT_CONTEXT: SingleDeliverContextValue = {
  activeTask: null,
  isSending: false,
  elapsedSeconds: 0,
  isJobSending: () => false,
  startBossDeliver: () => ({ accepted: false, error: '后台发送服务尚未就绪' }),
  startPlatformDeliver: () => ({ accepted: false, error: '后台发送服务尚未就绪' }),
  dismissTask: () => {},
}

const SingleDeliverContext = createContext<SingleDeliverContextValue>(DEFAULT_CONTEXT)

export function useSingleDeliver(): SingleDeliverContextValue {
  return useContext(SingleDeliverContext)
}

function announceToAssistiveTech(message: string) {
  if (typeof document === 'undefined' || !message) return
  const docWithNotify = document as Document & {
    ariaNotify?: (text: string, options?: { priority?: 'normal' | 'high' }) => void
  }
  if (typeof docWithNotify.ariaNotify === 'function') {
    try {
      docWithNotify.ariaNotify(message, { priority: 'normal' })
    } catch {
      // Fallback handled by persistent aria-live region
    }
  }
}

export function SingleDeliverProvider({ children }: { children: ReactNode }) {
  const [activeTask, setActiveTask] = useState<SingleDeliverTask | null>(null)
  const [elapsedSeconds, setElapsedSeconds] = useState(0)
  const [minimized, setMinimized] = useState(false)
  const [liveAnnouncement, setLiveAnnouncement] = useState('')

  const inFlightRef = useRef(false)
  const taskSeqRef = useRef(0)

  // 发送中按秒更新已耗时，给用户明确的推进感
  useEffect(() => {
    if (!activeTask || activeTask.status !== 'sending') return
    const update = () => {
      const secs = Math.max(0, Math.floor((Date.now() - activeTask.startedAt) / 1000))
      setElapsedSeconds(secs)
    }
    update()
    const timer = window.setInterval(update, 1000)
    return () => window.clearInterval(timer)
  }, [activeTask])

  const finishTask = useCallback(
    (
      taskId: number,
      platform: PlatformId,
      jobId: number,
      outcome: {
        success: boolean
        jobClosed: boolean
        skipped: boolean
        imageResumeWarning: boolean
        imageResumeStatus?: string | null
        unconfirmed: boolean
        loginExpired: boolean
        riskPaused: boolean
        message: string
      }
    ) => {
      inFlightRef.current = false
      const tone: 'success' | 'warn' | 'error' =
        outcome.imageResumeWarning || outcome.jobClosed || outcome.skipped || outcome.unconfirmed
          ? 'warn'
          : outcome.success
          ? 'success'
          : 'error'

      setMinimized(false)
      setActiveTask((prev) => {
        if (!prev || prev.taskId !== taskId) return prev
        return {
          ...prev,
          status: tone,
          message: outcome.message,
          finishedAt: Date.now(),
          imageResumeWarning: outcome.imageResumeWarning,
          imageResumeStatus: outcome.imageResumeStatus ?? null,
          jobClosed: outcome.jobClosed,
          skipped: outcome.skipped,
          unconfirmed: outcome.unconfirmed,
          loginExpired: outcome.loginExpired,
          riskPaused: outcome.riskPaused,
        }
      })

      setLiveAnnouncement(outcome.message)
      announceToAssistiveTech(outcome.message)

      if (typeof window !== 'undefined') {
        const detail: SingleDeliverFinishedDetail = {
          taskId,
          platform,
          jobId,
          success: outcome.success,
          jobClosed: outcome.jobClosed,
          skipped: outcome.skipped,
          imageResumeWarning: outcome.imageResumeWarning,
          imageResumeStatus: outcome.imageResumeStatus ?? null,
          unconfirmed: outcome.unconfirmed,
          loginExpired: outcome.loginExpired,
          riskPaused: outcome.riskPaused,
          tone,
          message: outcome.message,
        }
        window.dispatchEvent(new CustomEvent<SingleDeliverFinishedDetail>(SINGLE_DELIVER_FINISHED_EVENT, { detail }))
        if (outcome.success) {
          notifyOffersBadgeRefresh()
        }
      }
    },
    []
  )

  const startBossDeliver = useCallback(
    (job: GreetingTargetJob, options: GreetingDeliveryOptions): StartDeliverResult => {
      if (inFlightRef.current) {
        return { accepted: false, error: '上一条发送仍在后台处理中，请稍候完成后再发' }
      }
      inFlightRef.current = true
      const taskId = ++taskSeqRef.current
      const desc = getPlatformDescriptor('boss')
      const jobName = job.jobName?.trim() || '未命名岗位'
      const companyName = job.companyName?.trim() || undefined
      const withImg = Boolean(options.sendImgResume)

      setMinimized(false)
      setElapsedSeconds(0)
      setActiveTask({
        taskId,
        platform: 'boss',
        platformLabel: desc.shortLabel,
        actionLabel: desc.deliverActionLabel,
        jobId: job.id,
        jobName,
        companyName,
        jobUrl: job.jobUrl,
        withImageResume: withImg,
        status: 'sending',
        message: withImg
          ? '后台正在发送打招呼语并上传图片简历，你可以先浏览其他岗位'
          : '后台正在通过受控浏览器发送打招呼语，你可以先浏览其他岗位',
        startedAt: Date.now(),
      })

      const startMsg = `已转入后台发送打招呼：${companyName ? `${companyName} · ` : ''}${jobName}`
      setLiveAnnouncement(startMsg)
      announceToAssistiveTech(startMsg)

      const payload: Record<string, unknown> = {}
      const trimmedGreeting = options.customGreeting?.trim()
      if (trimmedGreeting) payload.customGreeting = trimmedGreeting
      if (typeof options.sendImgResume === 'boolean') payload.sendImgResume = options.sendImgResume
      if (typeof options.allowRepeatChat === 'boolean') payload.allowRepeatChat = options.allowRepeatChat
      if (typeof options.resumeId === 'number' && options.resumeId > 0) payload.resumeId = options.resumeId
      if (options.trackId != null) payload.trackId = options.trackId
      if (options.expectedResume) payload.expectedResume = options.expectedResume
      const hasBody = Object.keys(payload).length > 0

      void (async () => {
        try {
          const res = await fetch(`${API_BASE}/api/boss/jobs/${job.id}/deliver`, {
            method: 'POST',
            headers: hasBody ? { 'Content-Type': 'application/json' } : undefined,
            body: hasBody ? JSON.stringify(payload) : undefined,
          })
          const data = await res.json().catch(() => ({}))
          const success = res.ok && Boolean(data.success)
          const imageResumeWarning = Boolean(data.imageResumeWarning)
          const jobClosed = Boolean(data.jobClosed)
          const skipped = Boolean(data.skipped)
          const unconfirmed = Boolean(data.unconfirmed)
          const loginExpired = Boolean(data.loginExpired)
          const riskPaused = Boolean(data.riskPaused)
          const text =
            (typeof data.message === 'string' && data.message.trim()) ||
            (success ? `已向「${jobName}」发出打招呼` : '打招呼未成功，请查看 Boss 原页或登录态')

          finishTask(taskId, 'boss', job.id, {
            success,
            jobClosed,
            skipped,
            imageResumeWarning,
            imageResumeStatus: typeof data.imageResumeStatus === 'string' ? data.imageResumeStatus : null,
            unconfirmed,
            loginExpired,
            riskPaused,
            message: text,
          })
        } catch {
          finishTask(taskId, 'boss', job.id, {
            success: false,
            jobClosed: false,
            skipped: false,
            imageResumeWarning: false,
            unconfirmed: false,
            loginExpired: false,
            riskPaused: false,
            message: '发送打招呼请求失败，请检查后端连接与 Boss 登录态',
          })
        }
      })()

      return { accepted: true }
    },
    [finishTask]
  )

  const startPlatformDeliver = useCallback(
    (rawPlatform: PlatformId, job: SingleDeliverTargetJob): StartDeliverResult => {
      if (inFlightRef.current) {
        return { accepted: false, error: '上一条投递仍在后台处理中，请稍候完成后再发' }
      }
      inFlightRef.current = true
      const taskId = ++taskSeqRef.current
      const platform = normalizePlatformId(rawPlatform)
      const desc = getPlatformDescriptor(platform)
      const jobName = job.jobName?.trim() || '未命名岗位'
      const companyName = job.companyName?.trim() || undefined

      setMinimized(false)
      setElapsedSeconds(0)
      setActiveTask({
        taskId,
        platform,
        platformLabel: desc.shortLabel,
        actionLabel: desc.deliverActionLabel,
        jobId: job.id,
        jobName,
        companyName,
        jobUrl: job.jobUrl,
        withImageResume: false,
        status: 'sending',
        message: `后台正在通过受控浏览器执行「${desc.deliverActionLabel}」，你可以先浏览其他岗位`,
        startedAt: Date.now(),
      })

      const startMsg = `已转入后台${desc.deliverActionLabel}：${companyName ? `${companyName} · ` : ''}${jobName}`
      setLiveAnnouncement(startMsg)
      announceToAssistiveTech(startMsg)

      void (async () => {
        try {
          const res = await fetch(`${API_BASE}/api/${desc.apiPrefix}/jobs/${job.id}/deliver`, {
            method: 'POST',
          })
          const data = await res.json().catch(() => ({}))
          const success = res.ok && Boolean(data.success)
          const jobClosed = Boolean(data.jobClosed)
          const skipped = Boolean(data.skipped)
          const unconfirmed = Boolean(data.unconfirmed)
          const loginExpired = Boolean(data.loginExpired)
          const riskPaused = Boolean(data.riskPaused)
          const text =
            (typeof data.message === 'string' && data.message.trim()) ||
            (success
              ? `已完成「${jobName}」${desc.deliverActionLabel}并同步到投后追踪`
              : jobClosed
              ? '该岗位在原平台已停招或下线，已自动标记为停招并跳过'
              : `${desc.deliverActionLabel}失败，请核对平台登录态或打开原页确认`)

          finishTask(taskId, platform, job.id, {
            success,
            jobClosed,
            skipped,
            imageResumeWarning: false,
            unconfirmed,
            loginExpired,
            riskPaused,
            message: text,
          })
        } catch {
          finishTask(taskId, platform, job.id, {
            success: false,
            jobClosed: false,
            skipped: false,
            imageResumeWarning: false,
            unconfirmed: false,
            loginExpired: false,
            riskPaused: false,
            message: `请求 ${desc.displayName} ${desc.deliverActionLabel}接口失败，请检查后端连接`,
          })
        }
      })()

      return { accepted: true }
    },
    [finishTask]
  )

  const dismissTask = useCallback(() => {
    setActiveTask((prev) => {
      if (!prev || prev.status === 'sending') return prev
      return null
    })
  }, [])

  const isJobSending = useCallback(
    (platform: PlatformId | string, jobId: number) => {
      if (!activeTask || activeTask.status !== 'sending') return false
      return activeTask.platform === normalizePlatformId(platform) && activeTask.jobId === jobId
    },
    [activeTask]
  )

  const value = useMemo<SingleDeliverContextValue>(
    () => ({
      activeTask,
      isSending: activeTask?.status === 'sending',
      elapsedSeconds,
      isJobSending,
      startBossDeliver,
      startPlatformDeliver,
      dismissTask,
    }),
    [activeTask, elapsedSeconds, isJobSending, startBossDeliver, startPlatformDeliver, dismissTask]
  )

  return (
    <SingleDeliverContext.Provider value={value}>
      {children}
      <div className="sr-only" aria-live="polite" aria-atomic="true">
        {liveAnnouncement}
      </div>
      <SingleDeliverFloatToast
        task={activeTask}
        elapsedSeconds={elapsedSeconds}
        minimized={minimized}
        onToggleMinimize={() => setMinimized((v) => !v)}
        onDismiss={dismissTask}
      />
    </SingleDeliverContext.Provider>
  )
}

function SingleDeliverFloatToast({
  task,
  elapsedSeconds,
  minimized,
  onToggleMinimize,
  onDismiss,
}: {
  task: SingleDeliverTask | null
  elapsedSeconds: number
  minimized: boolean
  onToggleMinimize: () => void
  onDismiss: () => void
}) {
  const { privacyMode } = usePrivacy()
  const [hovered, setHovered] = useState(false)
  const [focusedWithin, setFocusedWithin] = useState(false)
  const [drawerOpen, setDrawerOpen] = useState(false)

  // 检测右侧岗位详情抽屉是否打开：若打开则上抬至底栏上方，避免遮挡抽屉右下角操作按钮
  useEffect(() => {
    if (!task || typeof document === 'undefined') return
    const checkDrawer = () => {
      const drawer = document.querySelector('[aria-label="岗位详情核对抽屉"]')
      setDrawerOpen(Boolean(drawer))
    }
    checkDrawer()
    const observer = new MutationObserver(checkDrawer)
    observer.observe(document.body, { childList: true, subtree: true })
    return () => observer.disconnect()
  }, [task])

  // 纯成功结果 6.5 秒后自动收起（悬停或键盘聚焦期间暂停）；告警/失败保持常驻直至手动关闭
  useEffect(() => {
    if (!task || task.status !== 'success') return
    if (hovered || focusedWithin) return
    const timer = window.setTimeout(() => {
      onDismiss()
    }, 6500)
    return () => window.clearTimeout(timer)
  }, [task, hovered, focusedWithin, onDismiss])

  if (!task || typeof document === 'undefined') return null

  const isSending = task.status === 'sending'
  const isSuccess = task.status === 'success'
  const isWarn = task.status === 'warn'
  const isError = task.status === 'error'
  const targetTitle = privacyMode
    ? `${task.platformLabel}岗位`
    : task.companyName
    ? `${task.companyName} · ${task.jobName}`
    : task.jobName

  const toneStyle = isSending
    ? {
        border: 'border-teal-500/35 dark:border-teal-400/30',
        iconBg: 'bg-teal-500/12 text-teal-700 dark:text-teal-300',
        badge: 'bg-teal-500/12 text-teal-700 dark:text-teal-300',
        bar: 'bg-teal-500/80',
        title: `正在${task.actionLabel}${task.withImageResume ? '（含图简）' : ''}…`,
      }
    : isSuccess
    ? {
        border: 'border-emerald-500/35 dark:border-emerald-400/30',
        iconBg: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300',
        badge: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300',
        bar: 'bg-emerald-500',
        title: `${task.actionLabel}已完成`,
      }
    : isWarn
    ? {
        border: 'border-amber-500/45 dark:border-amber-400/35',
        iconBg: 'bg-amber-500/15 text-amber-700 dark:text-amber-300',
        badge: 'bg-amber-500/15 text-amber-800 dark:text-amber-300',
        bar: 'bg-amber-500',
        title: task.imageResumeWarning
          ? task.imageResumeStatus === 'FAILED'
            ? '招呼已发 · 图简发送失败'
            : '招呼已发 · 图简待核对'
          : task.jobClosed
          ? '岗位已停招 · 已跳过'
          : task.unconfirmed
          ? '结果待核对'
          : '已跳过本次发送',
      }
    : {
        border: 'border-rose-500/40 dark:border-rose-400/35',
        iconBg: 'bg-rose-500/12 text-rose-700 dark:text-rose-300',
        badge: 'bg-rose-500/12 text-rose-700 dark:text-rose-300',
        bar: 'bg-rose-500',
        title: `${task.actionLabel}未成功`,
      }

  const handleFocusCapture = () => setFocusedWithin(true)
  const handleBlurCapture = (e: FocusEvent<HTMLElement>) => {
    if (!e.currentTarget.contains(e.relatedTarget as Node | null)) {
      setFocusedWithin(false)
    }
  }

  const positionClass = drawerOpen ? 'bottom-[76px] right-5' : 'bottom-5 right-5'

  return createPortal(
    <aside
      role="region"
      aria-label="后台投递进度与结果通知"
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => setHovered(false)}
      onFocusCapture={handleFocusCapture}
      onBlurCapture={handleBlurCapture}
      className={`fixed ${positionClass} z-[9992] max-w-[calc(100vw-2rem)] transition-[bottom] duration-200 motion-reduce:transition-none`}
    >
      {isSending && minimized ? (
        <button
          type="button"
          onClick={onToggleMinimize}
          aria-label={`展开后台发送进度：${targetTitle}，已耗时 ${elapsedSeconds} 秒`}
          className="inline-flex items-center gap-2 rounded-full border border-teal-500/40 bg-white/95 dark:bg-[#141a26]/95 px-3.5 py-2 text-xs font-medium text-foreground shadow-[0_12px_32px_rgba(15,23,42,0.16)] dark:shadow-[0_16px_40px_rgba(0,0,0,0.6)] backdrop-blur-md hover:border-teal-500/70 transition-colors cursor-pointer"
        >
          <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin motion-reduce:animate-none text-teal-600 dark:text-teal-400" />
          <span>后台{task.actionLabel}中</span>
          <span className="rounded-full bg-teal-500/12 px-1.5 py-0.5 text-[10.5px] font-semibold text-teal-700 dark:text-teal-300 tabular-nums">
            {elapsedSeconds}s
          </span>
          <Maximize2 className="h-3 w-3 text-muted-foreground" />
        </button>
      ) : (
        <div
          className={`celadon-corners relative w-[368px] max-w-full overflow-hidden rounded-2xl border ${toneStyle.border} bg-white/98 dark:bg-[#141a26]/98 text-foreground shadow-[0_18px_46px_rgba(15,23,42,0.18)] dark:shadow-[0_22px_54px_rgba(0,0,0,0.68)] backdrop-blur-md animate-in fade-in slide-in-from-bottom-2 duration-150 motion-reduce:animate-none`}
        >
          {/* 顶部细进度条 */}
          <div className="h-1 w-full bg-slate-100 dark:bg-white/[0.06] overflow-hidden">
            {isSending ? (
              <div className="h-full w-2/5 rounded-full bg-teal-500/80 animate-pulse motion-reduce:animate-none" />
            ) : (
              <div className={`h-full w-full ${toneStyle.bar}`} />
            )}
          </div>

          <div className="p-3.5 space-y-2">
            <div className="flex items-start justify-between gap-2.5">
              <div className="flex items-start gap-2.5 min-w-0">
                <span
                  className={`mt-0.5 inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-xl ${toneStyle.iconBg}`}
                >
                  {isSending ? (
                    <Loader2 className="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" />
                  ) : isSuccess ? (
                    <CheckCircle2 className="h-4 w-4" />
                  ) : isWarn ? (
                    <AlertTriangle className="h-4 w-4" />
                  ) : (
                    <XCircle className="h-4 w-4" />
                  )}
                </span>

                <div className="min-w-0 flex-1">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <span className="text-[13px] font-bold leading-snug text-foreground">
                      {toneStyle.title}
                    </span>
                    <span className="rounded-md bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground leading-none">
                      {task.platformLabel}
                    </span>
                    {isSending && (
                      <span
                        className={`rounded-full px-1.5 py-0.5 text-[10.5px] font-semibold leading-none tabular-nums ${toneStyle.badge}`}
                      >
                        已耗时 {elapsedSeconds}s
                      </span>
                    )}
                  </div>

                  <p className="mt-0.5 truncate text-xs font-medium text-foreground/85 privacy-mask">
                    {targetTitle}
                  </p>
                </div>
              </div>

              <div className="flex items-center gap-0.5 shrink-0">
                {isSending ? (
                  <button
                    type="button"
                    onClick={onToggleMinimize}
                    aria-label="收起为迷你胶囊"
                    title="收起为右下角小胶囊"
                    className="inline-flex h-6 w-6 items-center justify-center rounded-lg text-muted-foreground hover:bg-muted/70 hover:text-foreground transition-colors cursor-pointer"
                  >
                    <Minimize2 className="h-3.5 w-3.5" />
                  </button>
                ) : (
                  <button
                    type="button"
                    onClick={onDismiss}
                    aria-label="关闭发送状态提示"
                    className="inline-flex h-6 w-6 items-center justify-center rounded-lg text-muted-foreground hover:bg-muted/70 hover:text-foreground transition-colors cursor-pointer"
                  >
                    <X className="h-3.5 w-3.5" />
                  </button>
                )}
              </div>
            </div>

            <p className="text-[11.5px] leading-[1.55] text-muted-foreground break-words privacy-mask">
              {task.message}
            </p>

            {!isSending && (isWarn || isError) && (
              <div className="flex flex-wrap items-center justify-between gap-2 pt-1 border-t border-border/60">
                {task.jobUrl ? (
                  <a
                    href={task.jobUrl}
                    target="_blank"
                    rel="noopener noreferrer"
                    onClick={(e) => handleControlledJobLinkClick(e, task.jobUrl, task.platform)}
                    title={`在自己的默认浏览器中打开${task.platformLabel}原页核对（日常核对与聊天也推荐手机 APP，不占用受控采集窗口）`}
                    className="inline-flex items-center gap-1 text-[11.5px] font-medium text-primary hover:underline underline-offset-2"
                  >
                    <Send className="h-3 w-3" />
                    <span>打开{task.platformLabel}原页核对</span>
                    <ExternalLink className="h-3 w-3" />
                  </a>
                ) : (
                  <span className="text-[11px] text-muted-foreground">
                    请到对应平台或「面试与 Offer」核对状态
                  </span>
                )}
                <button
                  type="button"
                  onClick={onDismiss}
                  className="text-[11.5px] font-medium text-muted-foreground hover:text-foreground transition-colors cursor-pointer"
                >
                  我知道了
                </button>
              </div>
            )}
          </div>
        </div>
      )}
    </aside>,
    document.body
  )
}
