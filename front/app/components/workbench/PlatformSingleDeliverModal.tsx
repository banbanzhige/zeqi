'use client'

import { useEffect } from 'react'
import { createPortal } from 'react-dom'
import { ExternalLink, Loader2, Send } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { handleControlledJobLinkClick } from '@/lib/controlled-browser'
import { getPlatformDescriptor, type PlatformId } from '@/lib/platforms'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { useSingleDeliver } from '@/app/components/SingleDeliverProvider'

export interface SingleDeliverTargetJob {
  id: number
  jobName?: string
  companyName?: string
  salary?: string
  location?: string
  jobUrl?: string
  deliveryStatus?: string
}

export interface SingleDeliverFailure {
  text: string
  unconfirmed: boolean
}

export default function PlatformSingleDeliverModal({
  platform,
  job,
  submitting,
  errorText,
  unconfirmed,
  onClose,
  onConfirm,
  onMarkDelivered,
}: {
  platform: PlatformId
  job: SingleDeliverTargetJob | null
  submitting: boolean
  errorText?: string | null
  unconfirmed?: boolean
  onClose: () => void
  onConfirm: (job: SingleDeliverTargetJob) => void
  onMarkDelivered?: (job: SingleDeliverTargetJob) => void
}) {
  const { privacyMode } = usePrivacy()
  const { activeTask: bgDeliverTask, isSending: bgDeliverBusy, elapsedSeconds: bgDeliverElapsed } = useSingleDeliver()

  useEffect(() => {
    if (!job) return
    const handleEsc = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return
      event.preventDefault()
      event.stopImmediatePropagation()
      if (!submitting) onClose()
    }
    document.addEventListener('keydown', handleEsc, true)
    return () => document.removeEventListener('keydown', handleEsc, true)
  }, [job, submitting, onClose])

  if (!job || typeof document === 'undefined') return null
  const desc = getPlatformDescriptor(platform)
  const isQuickChat = desc.deliveryMode === 'QUICK_CHAT'
  const isUnconfirmedHint = Boolean(unconfirmed)
  const bgDeliverLabel = bgDeliverTask
    ? privacyMode
      ? `${bgDeliverTask.platformLabel}岗位`
      : bgDeliverTask.companyName
      ? `${bgDeliverTask.companyName} · ${bgDeliverTask.jobName}`
      : bgDeliverTask.jobName
    : ''

  // 使用 Portal + z-[9999] 确保高于岗位详情抽屉（z-[9990]），从抽屉内发起投递不会被遮挡
  return createPortal(
    <div
      className="fixed inset-0 z-[9999] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-label={`确认${desc.deliverActionLabel}`}
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !submitting) onClose()
      }}
    >
      <div
        className="celadon-corners w-full max-w-md rounded-2xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#171d29] shadow-2xl overflow-hidden animate-in zoom-in-95 duration-150"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="px-5 py-4 border-b border-slate-100 dark:border-white/10 flex items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <span className="inline-flex h-7 w-7 items-center justify-center rounded-lg bg-primary text-primary-foreground text-xs font-bold">
              <Send className="h-3.5 w-3.5" />
            </span>
            <div>
              <h3 className="text-sm font-bold text-foreground">
                确认{desc.deliverActionLabel}（{desc.displayName}）
              </h3>
              <p className="text-[11px] text-muted-foreground">
                {isQuickChat
                  ? '确认后将通过受控浏览器点击「聊一聊」发起快速沟通，避免误触'
                  : '确认后将通过受控浏览器直接提交简历申请，避免误触'}
              </p>
            </div>
          </div>
        </div>

        <div className="px-5 py-4 space-y-3 text-xs">
          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/[0.03] p-3 space-y-1">
            <div className="flex items-center justify-between gap-2">
              <span className="font-semibold text-sm text-foreground truncate">
                {job.jobName || '未命名岗位'}
              </span>
              {job.salary && (
                <span className="font-bold text-emerald-600 dark:text-emerald-400 shrink-0 tabular-nums">
                  {job.salary}
                </span>
              )}
            </div>
            <div className="text-muted-foreground flex flex-wrap items-center gap-x-2 gap-y-0.5">
              <span className="font-medium text-foreground/85">{job.companyName || '未知公司'}</span>
              {job.location && <span>· {job.location}</span>}
            </div>
          </div>

          <p className="text-[11.5px] leading-5 text-muted-foreground">
            {isQuickChat
              ? `${desc.displayName}将点击「聊一聊」打开沟通窗口并发送平台默认招呼语（不支持自定义开场白正文）。如需手动编辑首句或挑选简历附件，可直接打开原页沟通。`
              : `${desc.displayName}采用直接申请职位流程（不发送聊天开场白）。如希望先查看完整页面并自行选择简历附件，也可直接打开原页手动投递。`}
          </p>

          {bgDeliverBusy && (
            <div className="flex items-center gap-2 rounded-lg border border-teal-500/35 bg-teal-500/10 px-3 py-2 text-[11.5px] leading-5 text-teal-800 dark:text-teal-200">
              <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin motion-reduce:animate-none text-teal-600 dark:text-teal-400" />
              <span className="min-w-0">
                上一岗「<span className="font-medium privacy-mask">{bgDeliverLabel}</span>」正在后台发送中（已耗时{' '}
                <span className="tabular-nums font-semibold">{bgDeliverElapsed}s</span>），完成后即可立即发出。
              </span>
            </div>
          )}

          {errorText && (
            <div
              className={`rounded-lg border px-3 py-2 text-[11.5px] leading-5 ${
                isUnconfirmedHint
                  ? 'border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-200'
                  : 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-300'
              }`}
            >
              {errorText}
            </div>
          )}
        </div>

        <div className="px-5 py-3 border-t border-slate-100 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] flex flex-wrap items-center justify-between gap-2">
          <div>
            {job.jobUrl && (
              <a
                href={job.jobUrl}
                target="_blank"
                rel="noopener noreferrer"
                onClick={(e) => handleControlledJobLinkClick(e, job.jobUrl, platform)}
                title={`在择栖已登录的受控浏览器中打开${desc.shortLabel}原页`}
                className="inline-flex items-center gap-1 text-xs font-medium text-primary hover:underline"
              >
                打开{desc.shortLabel}原页 <ExternalLink className="h-3 w-3" />
              </a>
            )}
          </div>
          <div className="flex items-center gap-2">
            {onMarkDelivered && (
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={submitting}
                onClick={() => onMarkDelivered(job)}
                title={`已在${desc.shortLabel}原页手动投递？点此同步状态并纳入投后追踪`}
                className="h-8 px-3 text-xs border-emerald-500/40 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-500/10"
              >
                我已手动投递
              </Button>
            )}
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={submitting}
              onClick={onClose}
              className="h-8 px-3.5 text-xs"
            >
              {isUnconfirmedHint ? '先去核对' : '取消'}
            </Button>
            {!isUnconfirmedHint && (
              <Button
                type="button"
                size="sm"
                disabled={submitting || bgDeliverBusy}
                onClick={() => onConfirm(job)}
                className="h-8 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
              >
                {submitting ? (
                  <>
                    <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                    提交中…
                  </>
                ) : bgDeliverBusy ? (
                  <>
                    <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin motion-reduce:animate-none" />
                    等待上一岗 ({bgDeliverElapsed}s)
                  </>
                ) : (
                  <>
                    <Send className="mr-1.5 h-3.5 w-3.5" />
                    确认{desc.deliverActionLabel}
                  </>
                )}
              </Button>
            )}
          </div>
        </div>
      </div>
    </div>,
    document.body
  )
}
