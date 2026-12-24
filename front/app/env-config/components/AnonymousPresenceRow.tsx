'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { ChevronDown, RefreshCw } from 'lucide-react'
import {
  PRESENCE_STATUS_CHANGED_EVENT,
  type PresenceStatusDto,
  type PresenceUserMode,
  buildPresenceSchemaExampleJson,
  describePresencePayload,
  fetchPresenceStatus,
  getPresenceBadgeDisplay,
  hasPresenceStatusChanged,
  notifyPresenceStatusChanged,
  refreshPresenceStatus,
  updatePresenceMode,
} from '@/lib/presence'

const PENDING_POLL_INTERVAL_MS = 1500
const MAX_PENDING_POLLS = 18 // 27s：覆盖后端重启 15s 首次延迟 + 3s 默认超时 + 余量

const MODE_OPTIONS: ReadonlyArray<{ mode: PresenceUserMode; label: string }> = [
  { mode: 'ONLINE', label: '在线' },
  { mode: 'OFFLINE', label: '离线' },
]

export default function AnonymousPresenceRow({
  variant = 'about',
}: {
  variant?: 'about' | 'privacy'
}) {
  const [status, setStatus] = useState<PresenceStatusDto | null>(null)
  const [loading, setLoading] = useState(true)
  const [loadFailed, setLoadFailed] = useState(false)
  const [reloading, setReloading] = useState(false)
  const [saving, setSaving] = useState(false)
  const [refreshing, setRefreshing] = useState(false)
  const [cooldownLeft, setCooldownLeft] = useState(0)
  const [pendingPollKey, setPendingPollKey] = useState(0)
  const [pendingExhausted, setPendingExhausted] = useState(false)
  const [showPayload, setShowPayload] = useState(false)
  const [errorMsg, setErrorMsg] = useState<string | null>(null)

  const hadCooldownRef = useRef(false)
  const reqSeqRef = useRef(0)
  const statusRef = useRef<PresenceStatusDto | null>(null)
  const lastBroadcastRef = useRef<PresenceStatusDto | null>(null)

  useEffect(() => {
    statusRef.current = status
  }, [status])

  const loadStatus = useCallback(async () => {
    const seq = ++reqSeqRef.current
    setErrorMsg(null)
    const data = await fetchPresenceStatus()
    if (seq !== reqSeqRef.current) return
    if (data) {
      const changed = hasPresenceStatusChanged(statusRef.current, data)
      statusRef.current = data
      setStatus(data)
      setLoadFailed(false)
      if (changed) {
        lastBroadcastRef.current = data
        notifyPresenceStatusChanged(data)
      }
    } else {
      statusRef.current = null
      setStatus(null)
      setLoadFailed(true)
    }
    setLoading(false)
  }, [])

  useEffect(() => {
    void loadStatus()
    const onChanged = (ev: Event) => {
      const custom = ev as CustomEvent<PresenceStatusDto | null>
      if (custom.detail) {
        if (custom.detail === lastBroadcastRef.current) return
        reqSeqRef.current += 1
        statusRef.current = custom.detail
        setStatus(custom.detail)
        setLoadFailed(false)
        setLoading(false)
      } else {
        void loadStatus()
      }
    }
    window.addEventListener(PRESENCE_STATUS_CHANGED_EVENT, onChanged)
    return () => window.removeEventListener(PRESENCE_STATUS_CHANGED_EVENT, onChanged)
  }, [loadStatus])

  const isPendingSync = status?.mode === 'ONLINE' && status?.syncState === 'PENDING'
  useEffect(() => {
    if (!isPendingSync) {
      setPendingExhausted(false)
      return
    }
    setPendingExhausted(false)
    let attempts = 0
    const timer = window.setInterval(() => {
      attempts += 1
      void loadStatus()
      if (attempts >= MAX_PENDING_POLLS) {
        window.clearInterval(timer)
        setPendingExhausted(true)
      }
    }, PENDING_POLL_INTERVAL_MS)
    return () => window.clearInterval(timer)
  }, [isPendingSync, pendingPollKey, loadStatus])

  useEffect(() => {
    const nextCooldown = Math.max(0, status?.refreshCooldownSeconds ?? 0)
    hadCooldownRef.current = nextCooldown > 0
    setCooldownLeft(nextCooldown)
  }, [status])

  const isCoolingDown = cooldownLeft > 0
  useEffect(() => {
    if (!isCoolingDown) return
    const timer = window.setInterval(() => {
      setCooldownLeft((prev) => (prev <= 1 ? 0 : prev - 1))
    }, 1000)
    return () => window.clearInterval(timer)
  }, [isCoolingDown])

  useEffect(() => {
    if (cooldownLeft === 0 && hadCooldownRef.current) {
      hadCooldownRef.current = false
      void loadStatus()
    }
  }, [cooldownLeft, loadStatus])

  const handleReload = async () => {
    if (reloading) return
    setReloading(true)
    setPendingExhausted(false)
    setPendingPollKey((k) => k + 1)
    try {
      await loadStatus()
    } finally {
      setReloading(false)
    }
  }

  const handleSelect = async (nextMode: PresenceUserMode) => {
    if (saving || !status) return
    const currentEffective: PresenceUserMode = status.mode === 'ONLINE' ? 'ONLINE' : 'OFFLINE'
    if (status.mode !== 'UNSET' && currentEffective === nextMode) return
    reqSeqRef.current += 1
    setSaving(true)
    setErrorMsg(null)
    try {
      const next = await updatePresenceMode(nextMode)
      reqSeqRef.current += 1
      if (next) {
        setStatus(next)
        setLoadFailed(false)
      }
      if (nextMode === 'ONLINE') {
        setPendingPollKey((k) => k + 1)
      }
    } catch (e) {
      setErrorMsg(e instanceof Error ? e.message : '保存失败，请稍后重试')
    } finally {
      setSaving(false)
    }
  }

  const canClickRefresh = Boolean(
    status &&
      status.mode === 'ONLINE' &&
      cooldownLeft === 0 &&
      (status.canRefresh || status.refreshCooldownSeconds > 0)
  )

  const handleRefresh = async () => {
    if (refreshing || !canClickRefresh) return
    reqSeqRef.current += 1
    setRefreshing(true)
    setErrorMsg(null)
    try {
      const next = await refreshPresenceStatus()
      reqSeqRef.current += 1
      if (next) {
        setStatus(next)
        setLoadFailed(false)
      }
      setPendingPollKey((k) => k + 1)
    } finally {
      setRefreshing(false)
    }
  }

  const isUnknown = !loading && (loadFailed || !status)
  const display = getPresenceBadgeDisplay(status)
  const payloadInfo = describePresencePayload(status?.previewPayloadJson)
  const effectiveMode: PresenceUserMode = status?.mode === 'ONLINE' ? 'ONLINE' : 'OFFLINE'
  const isPrivacy = variant === 'privacy'

  return (
    <div
      className={
        isPrivacy
          ? 'rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-3.5 space-y-2.5'
          : 'px-6 py-4 space-y-2.5'
      }
    >
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="min-w-0 flex-1 basis-64 space-y-1">
          <div className="flex items-center gap-2 text-sm font-medium text-slate-900 dark:text-slate-100">
            <span>在线状态</span>
            {!loading && isUnknown && (
              <span className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10.5px] font-medium bg-amber-500/12 text-amber-700 dark:text-amber-300">
                <span className="h-1.5 w-1.5 rounded-full bg-amber-500" />
                状态未知
              </span>
            )}
            {!loading && !isUnknown && status && (
              <span
                className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10.5px] font-medium ${
                  display.isGreen
                    ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                    : 'bg-slate-200/75 dark:bg-white/10 text-slate-600 dark:text-slate-300'
                }`}
              >
                <span
                  className={`h-1.5 w-1.5 rounded-full ${
                    display.isGreen ? 'bg-emerald-500' : 'bg-slate-400 dark:bg-slate-500'
                  }`}
                />
                {display.label}
              </span>
            )}
          </div>
          <p className="text-xs leading-5 text-slate-500 dark:text-slate-400">
            {loading
              ? '正在读取在线状态设置…'
              : isUnknown
              ? '暂时无法读取当前在线状态，请确认本机服务正常运行后重新读取。'
              : effectiveMode === 'ONLINE'
              ? `${display.summary}。仅向公益统计服务器发送临时随机编号、版本号与系统类型，绝不上传简历或任何个人求职信息，随时可关闭。`
              : '已关闭，不连接公益统计服务器；随时可开启，同步看到一起努力找工作的小伙伴人数。'}
          </p>
        </div>

        <div className="flex items-center gap-2 shrink-0">
          {isUnknown && (
            <button
              type="button"
              disabled={reloading}
              onClick={() => void handleReload()}
              className="inline-flex h-8 items-center gap-1 rounded-full border border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/[0.05] px-3 text-xs font-medium text-slate-600 dark:text-slate-300 hover:border-primary/45 hover:text-primary disabled:opacity-55 transition-colors cursor-pointer"
            >
              <RefreshCw className={`h-3 w-3 ${reloading ? 'animate-spin' : ''}`} />
              <span>重新读取</span>
            </button>
          )}
          {!isUnknown && isPendingSync && pendingExhausted && (
            <button
              type="button"
              disabled={reloading}
              onClick={() => void handleReload()}
              className="inline-flex h-8 items-center gap-1 rounded-full border border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/[0.05] px-3 text-xs font-medium text-slate-600 dark:text-slate-300 hover:border-primary/45 hover:text-primary disabled:opacity-55 transition-colors cursor-pointer"
            >
              <RefreshCw className={`h-3 w-3 ${reloading ? 'animate-spin' : ''}`} />
              <span>刷新状态</span>
            </button>
          )}
          {!isUnknown && effectiveMode === 'ONLINE' && status?.syncState === 'UNREACHABLE' && (
            <button
              type="button"
              disabled={refreshing || !canClickRefresh}
              onClick={() => void handleRefresh()}
              className="inline-flex h-8 items-center gap-1 rounded-full border border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/[0.05] px-3 text-xs font-medium text-slate-600 dark:text-slate-300 hover:border-primary/45 hover:text-primary disabled:opacity-55 transition-colors cursor-pointer"
            >
              <RefreshCw className={`h-3 w-3 ${refreshing ? 'animate-spin' : ''}`} />
              <span className="tabular-nums">{cooldownLeft > 0 ? `${cooldownLeft}s` : '重试'}</span>
            </button>
          )}
          <div
            role="group"
            aria-label="切换在线或离线状态"
            className="inline-flex shrink-0 rounded-full border border-slate-200/90 bg-slate-50 p-0.5 dark:border-white/12 dark:bg-white/[0.05]"
          >
            {MODE_OPTIONS.map((opt) => {
              const pressed = !loading && !isUnknown && effectiveMode === opt.mode
              return (
                <button
                  key={opt.mode}
                  type="button"
                  aria-pressed={pressed}
                  disabled={loading || saving || isUnknown}
                  onClick={() => void handleSelect(opt.mode)}
                  className="h-8 cursor-pointer rounded-full px-3.5 text-xs font-medium text-slate-600 transition-colors hover:text-primary aria-pressed:bg-primary/10 aria-pressed:text-primary disabled:opacity-60 dark:text-slate-300 dark:aria-pressed:text-primary"
                >
                  {opt.label}
                </button>
              )
            })}
          </div>
        </div>
      </div>

      {errorMsg && (
        <p role="alert" className="text-xs text-rose-600 dark:text-rose-400">
          {errorMsg}
        </p>
      )}

      <div>
        <button
          type="button"
          onClick={() => setShowPayload((v) => !v)}
          aria-expanded={showPayload}
          className="inline-flex items-center gap-1 text-[11.5px] font-medium text-muted-foreground hover:text-primary transition-colors cursor-pointer"
        >
          <span>{showPayload ? '收起发送内容说明' : '会发送哪些信息？'}</span>
          <ChevronDown className={`h-3.5 w-3.5 transition-transform ${showPayload ? 'rotate-180' : ''}`} />
        </button>
        {showPayload && (
          <div className="mt-2 rounded-xl bg-muted/50 dark:bg-white/[0.04] px-3 py-2.5 space-y-2">
            <ul className="space-y-1 text-[11.5px] leading-4 text-muted-foreground">
              <li>
                <span className="font-medium text-foreground/90">临时随机编号（sid）：</span>
                每次打开随机生成，关闭即失效，不绑定账号或设备
              </li>
              <li>
                <span className="font-medium text-foreground/90">择栖版本（v）：</span>
                {payloadInfo.versionLabel}
              </li>
              <li>
                <span className="font-medium text-foreground/90">系统与架构（os / arch）：</span>
                {payloadInfo.osLabel} · {payloadInfo.archLabel}
              </li>
              <li>
                <span className="font-medium text-foreground/90">运行形态（dist）：</span>
                {payloadInfo.distLabel}
              </li>
              {status?.endpointHost && (
                <li>
                  <span className="font-medium text-foreground/90">接收服务：</span>
                  <span className="font-mono text-[10.5px]">{status.endpointHost}</span>
                </li>
              )}
              <li className="pt-0.5 text-[11px] text-primary/90">
                仅向公益统计服务器统计在线人数，绝不包含简历、岗位、薪资或个人笔记。
              </li>
            </ul>
            <details className="pt-1 border-t border-border/50">
              <summary className="text-[10.5px] text-muted-foreground hover:text-foreground cursor-pointer select-none">
                {payloadInfo.isLive ? '技术明细（发送报文预览）' : '技术明细（报文格式示例）'}
              </summary>
              <pre className="mt-1.5 whitespace-pre-wrap break-all font-mono text-[10.5px] leading-4 text-foreground/80">
                {status?.previewPayloadJson || buildPresenceSchemaExampleJson()}
              </pre>
              {!payloadInfo.isLive ? (
                <p className="mt-1 text-[10px] text-muted-foreground">
                  暂未读取到本机实时环境，以上为 5 字段格式示例（实际值按当前系统动态生成）。
                </p>
              ) : payloadInfo.isPlaceholderSid ? (
                <p className="mt-1 text-[10px] text-muted-foreground">
                  {effectiveMode === 'ONLINE'
                    ? '暂未建立本次在线会话，sid 为占位预览，连通后将在本机内存动态生成随机编号。'
                    : '当前未开启在线状态，sid 为占位预览，开启后将在本机内存动态生成随机编号。'}
                </p>
              ) : null}
            </details>
          </div>
        )}
      </div>
    </div>
  )
}
