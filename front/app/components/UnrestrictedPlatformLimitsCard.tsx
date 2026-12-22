'use client'

import { useEffect, useState } from 'react'
import { AlertTriangle, Loader2, Lock, ShieldAlert, ShieldCheck, Unlock } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card } from '@/components/ui/card'
import ConfirmDialog from '@/components/ui/confirm-dialog'
import { InfoTip } from '@/components/ui/tooltip'
import {
  fetchPlatformLimitsMode,
  PLATFORM_LIMITS_MODE_EVENT,
  type PlatformLimitsMode,
  savePlatformLimitsMode,
} from '@/lib/collection-limits'

export function usePlatformLimitsMode() {
  const [mode, setMode] = useState<PlatformLimitsMode | null>(null)
  const [loading, setLoading] = useState(true)
  const [attempt, setAttempt] = useState(0)

  useEffect(() => {
    const controller = new AbortController()
    const onChanged = (e: Event) => {
      const detail = (e as CustomEvent<PlatformLimitsMode>).detail
      if (detail && typeof detail.unrestricted === 'boolean') {
        controller.abort()
        setMode(detail)
        setLoading(false)
      }
    }
    window.addEventListener(PLATFORM_LIMITS_MODE_EVENT, onChanged)
    void fetchPlatformLimitsMode(controller.signal).then((next) => {
      if (!controller.signal.aborted) {
        setMode(next)
        setLoading(false)
      }
    })
    return () => {
      controller.abort()
      window.removeEventListener(PLATFORM_LIMITS_MODE_EVENT, onChanged)
    }
  }, [attempt])

  const retry = () => {
    setLoading(true)
    setAttempt((n) => n + 1)
  }

  return { mode, loading, retry, unrestricted: mode?.unrestricted === true }
}

interface UnrestrictedPlatformLimitsCardProps {
  variant?: 'card' | 'banner'
  onModeChanged?: () => void
}

export default function UnrestrictedPlatformLimitsCard({
  variant = 'banner',
  onModeChanged,
}: UnrestrictedPlatformLimitsCardProps) {
  const { mode, loading, retry, unrestricted } = usePlatformLimitsMode()
  const [modalOpen, setModalOpen] = useState(false)
  const [checkedRisk, setCheckedRisk] = useState(false)
  const [saving, setSaving] = useState(false)
  const [feedback, setFeedback] = useState<{ ok: boolean; text: string } | null>(null)

  const closeDialog = () => {
    setModalOpen(false)
    setCheckedRisk(false)
    setFeedback(null)
  }

  const updateMode = async (unlock: boolean) => {
    if (saving || (unlock && !checkedRisk)) return
    setSaving(true)
    setFeedback(null)
    const res = await savePlatformLimitsMode(unlock, unlock && checkedRisk)
    setSaving(false)
    if (!res.ok) {
      setFeedback({ ok: false, text: res.message || '更新安全上限失败，请重试' })
      return
    }
    closeDialog()
    setFeedback({
      ok: true,
      text: unlock ? '已解除安全上限' : '已恢复安全上限。正在采集的任务可从页顶停止。',
    })
    onModeChanged?.()
  }

  const feedbackMessage = feedback && (
    <p role={feedback.ok ? 'status' : 'alert'} className={`text-xs leading-5 ${
      feedback.ok ? 'text-emerald-700 dark:text-emerald-300' : 'text-rose-700 dark:text-rose-300'
    }`}>
      {feedback.text}
    </p>
  )

  const action = mode ? (
    <Button
      type="button"
      size="sm"
      variant="outline"
      disabled={saving}
      onClick={() => {
        if (unrestricted) {
          void updateMode(false)
        } else {
          setFeedback(null)
          setModalOpen(true)
        }
      }}
      className={unrestricted
        ? 'h-8 shrink-0 border-emerald-500/40 text-xs text-emerald-700 dark:text-emerald-300'
        : 'h-8 shrink-0 border-rose-400/50 text-xs text-rose-700 dark:text-rose-300'}
    >
      {saving && !modalOpen ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> :
        unrestricted ? <Lock className="mr-1 h-3.5 w-3.5" /> : <Unlock className="mr-1 h-3.5 w-3.5" />}
      {unrestricted ? '恢复默认安全上限' : '解除安全上限…'}
    </Button>
  ) : !loading ? (
    <Button type="button" variant="outline" size="sm" onClick={retry} className="h-8 shrink-0 text-xs">
      重试读取
    </Button>
  ) : null

  const statusText = !mode
    ? (loading ? '正在读取安全上限状态…' : '安全上限状态读取失败')
    : unrestricted ? '已解除外站安全上限' : '默认安全上限保护中'

  const statusIcon = unrestricted
    ? <AlertTriangle aria-hidden="true" className="h-4 w-4 shrink-0 text-rose-600 dark:text-rose-400" />
    : <ShieldCheck aria-hidden="true" className="h-4 w-4 shrink-0 text-emerald-600 dark:text-emerald-400" />

  return (
    <>
      {variant === 'card' ? (
        <Card className={unrestricted ? 'border-rose-500/45 bg-rose-500/[0.03]' : undefined}>
          <div className="px-6 py-3.5">
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex min-w-0 flex-1 flex-wrap items-center gap-x-2.5 gap-y-1">
                <div className="flex items-center gap-2 text-sm font-semibold text-foreground">
                  {statusIcon}
                  <span>外站采集与投递安全上限</span>
                </div>
                <span
                  role="status"
                  className={`inline-flex items-center rounded-full px-2 py-0.5 text-[11px] font-medium ${
                    !mode
                      ? 'bg-muted text-muted-foreground'
                      : unrestricted
                        ? 'bg-rose-500/12 text-rose-700 dark:text-rose-300'
                        : 'bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                  }`}
                >
                  {statusText}
                </span>
                <InfoTip
                  maxWidth={320}
                  content={
                    unrestricted
                      ? `各平台可设置更高的采集、详情和投递额度。高频操作可能触发验证、限流或封号。${mode?.acknowledgedAt ? `（确认时间：${mode.acknowledgedAt}）` : ''}`
                      : '采集、详情和投递默认启用安全额度。此设置适用于全部招聘平台。'
                  }
                />
                {mode && !unrestricted && (
                  <span className="hidden text-xs text-muted-foreground xl:inline">
                    全平台默认启用安全采集与投递额度
                  </span>
                )}
                {unrestricted && (
                  <span className="text-xs text-rose-700/90 dark:text-rose-300/90">
                    高频操作可能触发验证、限流或封号
                    {mode?.acknowledgedAt ? ` · 确认于 ${mode.acknowledgedAt}` : ''}
                  </span>
                )}
              </div>
              {action}
            </div>
            {!modalOpen && feedbackMessage && (
              <div className="mt-2 border-t border-border/60 pt-2">
                {feedbackMessage}
              </div>
            )}
          </div>
        </Card>
      ) : (
        <div className={`space-y-2 rounded-xl border px-3.5 py-2.5 text-xs ${
          unrestricted
            ? 'border-rose-500/45 bg-rose-500/10 text-rose-900 dark:text-rose-200'
            : 'border-border bg-muted/40 text-muted-foreground'
        }`}>
          <div className="flex flex-wrap items-center justify-between gap-2.5">
            <div role="status" className="flex min-w-0 items-center gap-2">
              {statusIcon}
              <span className="font-medium">{statusText}</span>
            </div>
            {action}
          </div>
          {!modalOpen && feedbackMessage}
        </div>
      )}

      <ConfirmDialog
        open={modalOpen}
        onClose={closeDialog}
        onConfirm={() => updateMode(true)}
        tone="danger"
        icon={<ShieldAlert className="h-4 w-4" />}
        title="解除外站采集与投递安全上限"
        description="此设置适用于全部招聘平台。更高额度可能导致安全验证、限流或账号封禁。遇到验证或登录失效时，系统仍会暂停。"
        confirmLabel="确认解除"
        cancelLabel="保留安全上限"
        loading={saving}
        loadingLabel="正在解除…"
        confirmDisabled={!checkedRisk}
        maxWidthClassName="max-w-lg"
      >
        <label className="flex cursor-pointer items-start gap-2.5 rounded-xl border border-border bg-muted/40 px-3 py-2.5 text-xs leading-5">
          <input
            type="checkbox"
            checked={checkedRisk}
            disabled={saving}
            onChange={(e) => setCheckedRisk(e.target.checked)}
            className="mt-0.5 h-4 w-4 shrink-0 accent-rose-600"
          />
          <span>我了解高频采集或投递的账号风险，自愿解除安全上限并自行承担风险。</span>
        </label>
        {feedbackMessage && <div className="mt-2">{feedbackMessage}</div>}
      </ConfirmDialog>
    </>
  )
}
