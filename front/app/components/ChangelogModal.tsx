'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import {
  AlertTriangle,
  ArrowUpCircle,
  Check,
  CheckCircle2,
  ChevronDown,
  Clock,
  Copy,
  Download,
  ExternalLink,
  Loader2,
  RefreshCw,
  RotateCcw,
  ShieldCheck,
  X,
} from 'lucide-react'
import BrandLogo from './BrandLogo'
import { useAuthLock } from './AuthLockProvider'
import { useDisclaimer } from './DisclaimerGate'
import { Switch } from '@/components/ui/switch'
import { Tooltip } from '@/components/ui/tooltip'
import { createTimeoutSignal } from '@/lib/utils'
import {
  BRAND,
  CHANGELOG,
  CHANGELOG_CATEGORY_META,
  formatVersionTag,
} from '@/lib/brand'
import {
  applyDownloadedUpdate,
  cancelUpdateDownload,
  dismissUpdateOutcome,
  fetchUpdateStatus,
  formatByteSize,
  latestUpdateStatus,
  saveUpdateSettings,
  triggerUpdateCheck,
  triggerUpdateDownload,
  type UpdateStatusDto,
} from '@/lib/updater'

export interface BackendRuntimeMeta {
  statusLabel: string
  statusKey: 'up' | 'degraded' | 'down' | 'unknown'
  version: string | null
  buildTime: string | null
}

function GitHubIcon({ className = 'h-4 w-4' }: { className?: string }) {
  return (
    <svg
      viewBox="0 0 24 24"
      fill="currentColor"
      aria-hidden="true"
      className={className}
    >
      <path d="M12 2C6.477 2 2 6.484 2 12.017c0 4.425 2.865 8.18 6.839 9.504.5.092.682-.217.682-.483 0-.237-.008-.868-.013-1.703-2.782.605-3.369-1.343-3.369-1.343-.454-1.158-1.11-1.466-1.11-1.466-.908-.62.069-.608.069-.608 1.003.07 1.53 1.032 1.53 1.032.892 1.53 2.341 1.088 2.91.832.092-.647.35-1.088.636-1.338-2.22-.253-4.555-1.113-4.555-4.951 0-1.093.39-1.988 1.029-2.688-.103-.253-.446-1.272.098-2.65 0 0 .84-.27 2.75 1.026A9.564 9.564 0 0 1 12 6.844a9.59 9.59 0 0 1 2.504.337c1.909-1.296 2.747-1.027 2.747-1.027.546 1.379.202 2.398.1 2.651.64.7 1.028 1.595 1.028 2.688 0 3.848-2.339 4.695-4.566 4.943.359.309.678.92.678 1.855 0 1.338-.012 2.419-.012 2.747 0 .268.18.58.688.482A10.02 10.02 0 0 0 22 12.017C22 6.484 17.522 2 12 2Z" />
    </svg>
  )
}

function formatBuildTime(iso?: string | null, compact = false): string | null {
  if (!iso) return null
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const pad = (n: number) => String(n).padStart(2, '0')
  const mdHm = `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
  return compact ? mdHm : `${d.getFullYear()}-${mdHm}`
}

function formatCheckedAt(iso?: string | null): string | null {
  if (!iso) return null
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return null
  const diffSec = Math.floor((Date.now() - d.getTime()) / 1000)
  if (diffSec >= 0 && diffSec < 60) return '刚刚'
  const pad = (n: number) => String(n).padStart(2, '0')
  const now = new Date()
  const sameDay =
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate()
  if (sameDay) return `今天 ${pad(d.getHours())}:${pad(d.getMinutes())}`
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

export default function ChangelogModal({
  open,
  onClose,
  backendMeta,
  initialUpdateStatus = null,
  onUpdateStatusChange,
}: {
  open: boolean
  onClose: () => void
  backendMeta: BackendRuntimeMeta
  initialUpdateStatus?: UpdateStatusDto | null
  onUpdateStatusChange?: (next: UpdateStatusDto | null) => void
}) {
  const { openReview: openDisclaimerReview } = useDisclaimer()
  const { status: authStatus } = useAuthLock()
  const isServerMode = authStatus?.runMode === 'SERVER'
  const [copied, setCopied] = useState(false)
  const [update, setUpdate] = useState<UpdateStatusDto | null>(null)
  const [action, setAction] = useState<'check' | 'download' | 'cancel' | 'NOW' | 'NEXT_BOOT' | 'settings' | 'dismiss' | null>(null)
  const [actionFeedback, setActionFeedback] = useState<{ ok: boolean; text: string } | null>(null)
  const [expandedVersions, setExpandedVersions] = useState<Record<string, boolean>>(() =>
    CHANGELOG[0] ? { [CHANGELOG[0].version]: true } : {}
  )
  const requestSeqRef = useRef(0)
  const statusRequest = useRef<AbortController | null>(null)
  const operationRef = useRef(false)

  const effectiveUpdate = latestUpdateStatus(initialUpdateStatus, update)
  const checkingUpdate = action === 'check' || effectiveUpdate?.state === 'CHECKING'
  const applyingMode = action === 'NOW' || action === 'NEXT_BOOT' ? action : null
  const applyPending = effectiveUpdate?.state === 'APPLYING'

  const syncUpdate = useCallback((next: UpdateStatusDto) => {
    setUpdate((current) => latestUpdateStatus(current, next))
    onUpdateStatusChange?.(next)
  }, [onUpdateStatusChange])

  useEffect(() => {
    if (!open) return
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    window.addEventListener('keydown', onKeyDown)
    return () => {
      document.body.style.overflow = prevOverflow
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [open, onClose])

  const pollMs = effectiveUpdate?.state === 'DOWNLOADING' ? 600 : effectiveUpdate?.busyReason ? 1200 : 2500
  useEffect(() => {
    if (!open || isServerMode) return
    let stopped = false
    let timer: number
    let controller: AbortController | null = null
    const poll = async () => {
      if (!operationRef.current) {
        controller = new AbortController()
        statusRequest.current = controller
        const seq = requestSeqRef.current
        const { signal, cleanup } = createTimeoutSignal(controller.signal, 3000)
        try {
          const next = await fetchUpdateStatus(signal)
          if (next && !stopped && !controller.signal.aborted && requestSeqRef.current === seq) syncUpdate(next)
        } finally {
          cleanup()
        }
        if (statusRequest.current === controller) statusRequest.current = null
      }
      if (!stopped) timer = window.setTimeout(poll, pollMs)
    }
    void poll()
    return () => {
      stopped = true
      controller?.abort()
      window.clearTimeout(timer)
    }
  }, [open, isServerMode, pollMs, syncUpdate])

  if (!open || typeof document === 'undefined') return null

  const frontendTag = formatVersionTag(BRAND.version)
  const backendTag = backendMeta.version ? formatVersionTag(backendMeta.version) : null
  const versionMismatch = Boolean(backendMeta.version && backendMeta.version !== BRAND.version)
  const formattedBuildTime = formatBuildTime(backendMeta.buildTime, false)
  const compactBuildTime = formatBuildTime(backendMeta.buildTime, true)
  const checkedAtLabel = formatCheckedAt(effectiveUpdate?.checkedAt)

  const allExpanded = CHANGELOG.length > 0 && CHANGELOG.every((r) => Boolean(expandedVersions[r.version]))
  const toggleVersionExpanded = (ver: string) => {
    setExpandedVersions((prev) => ({ ...prev, [ver]: !prev[ver] }))
  }
  const toggleExpandAll = () => {
    if (allExpanded) {
      setExpandedVersions(CHANGELOG[0] ? { [CHANGELOG[0].version]: true } : {})
    } else {
      const next: Record<string, boolean> = {}
      for (const r of CHANGELOG) next[r.version] = true
      setExpandedVersions(next)
    }
  }

  async function runAction(kind: NonNullable<typeof action>, callback: () => Promise<void>) {
    if (operationRef.current) return
    operationRef.current = true
    requestSeqRef.current += 1
    statusRequest.current?.abort()
    setAction(kind)
    setActionFeedback(null)
    try {
      await callback()
    } catch {
      setActionFeedback({ ok: false, text: '无法完成更新操作，请检查网络或稍后重试。' })
    } finally {
      operationRef.current = false
      setAction(null)
    }
  }

  const handleCheckUpdate = () => runAction('check', async () => {
    const next = await triggerUpdateCheck()
    if (!next) throw new Error('No update status')
    syncUpdate(next)
    // 「当前已是最新版本」直接由顶部主状态栏与上次检查时间承载，不再重复弹第二行绿字
  })

  const handleStartDownload = () => runAction('download', async () => {
    const res = await triggerUpdateDownload()
    if (res.update) syncUpdate(res.update)
    if (!res.ok) setActionFeedback({ ok: false, text: res.message || '无法开始下载，请重试。' })
  })

  const handleCancelDownload = () => runAction('cancel', async () => {
    const next = await cancelUpdateDownload()
    if (!next) throw new Error('No update status')
    syncUpdate(next)
  })

  const handleApplyUpdate = (mode: 'NOW' | 'NEXT_BOOT') => runAction(mode, async () => {
    const res = await applyDownloadedUpdate(mode)
    setActionFeedback({ ok: res.ok, text: res.message })
    if (res.ok || res.busy) {
      const next = await fetchUpdateStatus(AbortSignal.timeout(3000))
      if (next) syncUpdate(next)
    }
  })

  const handleDismissOutcome = () => runAction('dismiss', async () => {
    const next = await dismissUpdateOutcome()
    if (!next) throw new Error('No update status')
    syncUpdate(next)
  })

  const handleAutoCheckSetting = (enabled: boolean) => runAction('settings', async () => {
    const next = await saveUpdateSettings(enabled)
    if (!next) throw new Error('No update status')
    syncUpdate(next)
  })

  const handleCopyDiagnostics = async () => {
    const lines = [
      `品牌：${BRAND.name} (${BRAND.englishName}) · ${BRAND.slogan}`,
      `仓库：${BRAND.repoUrl}`,
      `前端版本：${frontendTag}`,
      `后端版本：${backendTag ?? '未连接'}`,
      ...(effectiveUpdate?.shellVersion ? [`桌面外壳：${formatVersionTag(effectiveUpdate.shellVersion)}`] : []),
      ...(effectiveUpdate?.updateMode ? [`更新模式：${effectiveUpdate.updateMode}`] : []),
      ...(isServerMode ? ['运行模式：SERVER'] : effectiveUpdate?.runMode ? [`运行模式：${effectiveUpdate.runMode}`] : []),
      `服务状态：${backendMeta.statusLabel}`,
      ...(formattedBuildTime ? [`构建时间：${formattedBuildTime}`] : []),
      `采样时间：${new Date().toLocaleString('zh-CN')}`,
    ]
    try {
      await navigator.clipboard.writeText(lines.join('\n'))
      setCopied(true)
      setTimeout(() => setCopied(false), 1800)
    } catch {
      // 忽略剪贴板权限异常
    }
  }

  const releaseUrl =
    effectiveUpdate?.releasePageUrl || `${BRAND.repoUrl}/releases`
  const isMacPlatform = effectiveUpdate?.platformOs === 'mac'
  const manualDownloadUrl =
    effectiveUpdate?.recommendedDownloadUrl || effectiveUpdate?.fullPackageUrl || releaseUrl
  const manualDownloadLabel =
    effectiveUpdate?.recommendedDownloadLabel || '前往浏览器下载最新版'
  const outcome = effectiveUpdate?.lastOutcome ?? null
  const hasUpdate = Boolean(effectiveUpdate?.updateAvailable && effectiveUpdate.latestVersion)
  const isErrorState = effectiveUpdate?.state === 'ERROR' || Boolean(actionFeedback && !actionFeedback.ok)
  const isUpToDate = !isErrorState && !hasUpdate && effectiveUpdate?.state === 'UP_TO_DATE'
  const errorText = (!actionFeedback?.ok && actionFeedback?.text) || effectiveUpdate?.errorMessage || null
  const showInlineFeedback = Boolean(actionFeedback?.ok && !isErrorState)

  return createPortal(
    <div
      className="fixed inset-0 z-[100] flex items-center justify-center p-4 sm:p-6"
      role="dialog"
      aria-modal="true"
      aria-labelledby="zeqi-changelog-title"
    >
      {/* 柔和暗色遮罩 */}
      <div
        className="absolute inset-0 bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px]"
        onClick={onClose}
      />

      {/* 弹窗主体 */}
      <div className="celadon-corners relative z-10 flex max-h-[86vh] w-full max-w-2xl flex-col overflow-hidden rounded-2xl border border-[#d7e0ec] dark:border-white/[0.12] bg-white dark:bg-[#141a26] shadow-2xl">
        {/* 1. 顶部品牌头（固定） */}
        <div className="flex shrink-0 items-center justify-between gap-3 border-b border-slate-200/80 dark:border-white/10 px-5 py-3.5 bg-[#fafbfd] dark:bg-[#0e131d]">
          <div className="flex items-center gap-3 min-w-0">
            <BrandLogo size={40} className="shadow-sm shrink-0" />
            <div className="min-w-0">
              <div className="flex flex-wrap items-center gap-2">
                <h2
                  id="zeqi-changelog-title"
                  className="celadon-serif text-base font-bold tracking-widest text-slate-900 dark:text-white"
                >
                  {BRAND.name}
                </h2>
                <span className="rounded-md border border-slate-200/90 dark:border-white/12 bg-slate-100/80 dark:bg-white/[0.06] px-1.5 py-0.5 font-mono text-[11px] font-medium text-slate-600 dark:text-slate-300">
                  {BRAND.englishName}
                </span>
                <span className="rounded-full border border-teal-500/25 bg-teal-500/10 px-2 py-0.5 font-mono text-[11px] font-semibold text-teal-700 dark:text-teal-300 tabular-nums">
                  {frontendTag}
                </span>
              </div>
              <p className="mt-0.5 text-xs text-slate-500 dark:text-slate-400">
                {BRAND.slogan} · 版本更新与迭代记录
              </p>
            </div>
          </div>

          <div className="flex items-center gap-1.5 shrink-0">
            <Tooltip content="访问择栖 GitHub 开源仓库（查看源码、反馈问题与版本发布）">
              <a
                href={BRAND.repoUrl}
                target="_blank"
                rel="noopener noreferrer"
                aria-label="访问择栖 GitHub 仓库"
                className="inline-flex h-8 w-8 items-center justify-center rounded-lg border border-slate-200/80 dark:border-white/12 bg-white dark:bg-white/[0.05] text-slate-700 dark:text-slate-200 hover:border-slate-300 dark:hover:border-white/25 hover:text-slate-950 dark:hover:text-white transition-colors"
              >
                <GitHubIcon className="h-[17px] w-[17px]" />
              </a>
            </Tooltip>

            <button
              type="button"
              onClick={onClose}
              aria-label="关闭版本更新窗口"
              className="inline-flex h-8 w-8 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-200/70 dark:hover:bg-white/10 hover:text-slate-700 dark:hover:text-slate-200 transition-colors"
            >
              <X className="h-4 w-4" />
            </button>
          </div>
        </div>

        {/* 2. 顶部固定告警与更新控制区（不随下方历史日志滚动） */}
        <div className="max-h-[48vh] shrink-0 overflow-y-auto">
          {versionMismatch && (
            <div className="flex items-center gap-2 border-b border-amber-500/25 bg-amber-500/10 px-5 py-2 text-xs text-amber-800 dark:text-amber-200">
              <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
              <span>
                检测到前端版本（{frontendTag}）与后端版本（{backendTag}）不一致，建议重新构建静态资源并重启应用。
              </span>
            </div>
          )}

          {outcome && (
            <div
              className={`flex items-start justify-between gap-2 border-b px-5 py-2.5 text-xs ${
                outcome.status === 'SUCCESS'
                  ? 'border-emerald-500/25 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-amber-500/25 bg-amber-500/10 text-amber-900 dark:text-amber-200'
              }`}
            >
              <div className="flex items-start gap-2">
                {outcome.status === 'SUCCESS' ? (
                  <CheckCircle2 className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                ) : (
                  <RotateCcw className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                )}
                <span className="privacy-mask">{outcome.message}</span>
              </div>
              <button
                type="button"
                onClick={handleDismissOutcome}
                disabled={action !== null}
                aria-label="关闭更新结果提示"
                className="shrink-0 rounded p-0.5 opacity-75 hover:opacity-100"
              >
                <X className="h-3.5 w-3.5" />
              </button>
            </div>
          )}

          {/* 在线检查与一键升级主卡片 */}
          {isServerMode ? (
            <div className="border-b border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.02] px-5 py-3 space-y-2">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="flex items-center gap-2.5 min-w-0">
                  <span className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-teal-500/15 text-teal-700 dark:text-teal-300">
                    <ShieldCheck className="h-4 w-4" />
                  </span>
                  <div className="min-w-0">
                    <div className="text-xs font-semibold text-slate-800 dark:text-slate-100 leading-snug">
                      容器服务模式（Docker / NAS）
                    </div>
                    <p className="mt-0.5 text-[11px] text-slate-500 dark:text-slate-400 leading-snug">
                      服务端部署请通过更新源码重新构建镜像升级（后续切换预构建镜像时可执行 <code className="font-mono">docker compose pull &amp;&amp; docker compose up -d</code>），业务数据持久化于 <code className="font-mono">/data</code> 数据卷。
                    </p>
                  </div>
                </div>
                <a
                  href={releaseUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="inline-flex h-7 items-center gap-1 rounded-lg border border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/[0.06] px-2.5 text-[11.5px] font-medium text-slate-700 dark:text-slate-200 hover:border-teal-400/70 hover:text-teal-700 dark:hover:text-teal-300 transition-colors"
                >
                  <span>查看发布页</span>
                  <ExternalLink className="h-3 w-3" />
                </a>
              </div>
              <pre className="overflow-x-auto rounded-lg border border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#0e131d] px-3 py-2 font-mono text-[11px] text-slate-700 dark:text-slate-200">
{`git pull && docker compose build && docker compose up -d`}
              </pre>
            </div>
          ) : (
          <div className="border-b border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.02] px-5 py-3 space-y-2.5">
            {/* 单行左右对称：左（状态圆标 + 主副标题紧贴） | 右（自动检查开关 + 检查更新 + 发布页） */}
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex items-center gap-2.5 min-w-0">
                <span
                  className={`inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-full ${
                    checkingUpdate
                      ? 'bg-teal-500/12 text-teal-600 dark:text-teal-400'
                      : hasUpdate
                      ? 'bg-teal-500/15 text-teal-700 dark:text-teal-300'
                      : isUpToDate
                      ? 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400'
                      : isErrorState
                      ? 'bg-rose-500/12 text-rose-600 dark:text-rose-400'
                      : 'bg-slate-200/70 dark:bg-white/10 text-slate-600 dark:text-slate-300'
                  }`}
                >
                  {checkingUpdate ? (
                    <Loader2 className="h-4 w-4 animate-spin" />
                  ) : hasUpdate ? (
                    <ArrowUpCircle className="h-4 w-4" />
                  ) : isUpToDate ? (
                    <CheckCircle2 className="h-4 w-4" />
                  ) : isErrorState ? (
                    <AlertTriangle className="h-4 w-4" />
                  ) : (
                    <RefreshCw className="h-3.5 w-3.5" />
                  )}
                </span>

                <div className="min-w-0">
                  <div className="flex flex-wrap items-center gap-1.5 text-xs font-semibold text-slate-800 dark:text-slate-100 leading-snug">
                    {checkingUpdate ? (
                      <span>正在检查在线更新…</span>
                    ) : hasUpdate && effectiveUpdate?.latestVersion ? (
                      <>
                        <span>发现新版本 {formatVersionTag(effectiveUpdate.latestVersion)}</span>
                        {effectiveUpdate.state === 'READY_TO_APPLY' && (
                          <span className="rounded-full bg-emerald-500/15 px-2 py-0.5 text-[10.5px] font-medium text-emerald-700 dark:text-emerald-300">
                            已下载并验签通过
                          </span>
                        )}
                        {effectiveUpdate.state === 'SCHEDULED_NEXT_BOOT' && (
                          <span className="rounded-full bg-teal-500/15 px-2 py-0.5 text-[10.5px] font-medium text-teal-700 dark:text-teal-300">
                            已预约下次启动自动更新
                          </span>
                        )}
                      </>
                    ) : isUpToDate ? (
                      <span>当前已是最新版本</span>
                    ) : isErrorState ? (
                      <span>暂时无法连接更新服务</span>
                    ) : (
                      <span>在线版本检查与安全升级</span>
                    )}
                  </div>
                  <p className="mt-0.5 text-[11px] text-slate-500 dark:text-slate-400 tabular-nums leading-snug">
                    {checkedAtLabel ? `上次检查：${checkedAtLabel}` : '支持应用内一键验签升级，数据本地保留'}
                  </p>
                </div>
              </div>

              <div className="flex flex-wrap items-center gap-2 shrink-0">
                {effectiveUpdate?.autoCheckConfigurable && (
                  <>
                    <Tooltip content="开启后将在每次启动择栖时静默检查是否有新版本">
                      <label className="inline-flex items-center gap-1.5 cursor-pointer select-none text-[11.5px] text-slate-600 dark:text-slate-300">
                        <span>自动检查</span>
                        <Switch
                          size="sm"
                          checked={effectiveUpdate.autoCheckEnabled}
                          disabled={action !== null || applyPending}
                          onCheckedChange={(checked) => void handleAutoCheckSetting(checked)}
                          aria-label="启动时自动检查更新"
                        />
                      </label>
                    </Tooltip>
                    <span className="h-3.5 w-px bg-slate-200 dark:bg-white/12" aria-hidden="true" />
                  </>
                )}

                <button
                  type="button"
                  disabled={action !== null || checkingUpdate || effectiveUpdate?.state === 'DOWNLOADING' || applyPending}
                  onClick={handleCheckUpdate}
                  className="inline-flex h-7 items-center gap-1.5 rounded-lg border border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/[0.06] px-2.5 text-[11.5px] font-medium text-slate-700 dark:text-slate-200 hover:border-teal-400/70 hover:text-teal-700 dark:hover:text-teal-300 disabled:opacity-50 transition-colors"
                >
                  <RefreshCw className={`h-3 w-3 ${checkingUpdate ? 'animate-spin' : ''}`} />
                  {checkingUpdate ? '检查中…' : '检查更新'}
                </button>
                <a
                  href={releaseUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="inline-flex h-7 items-center gap-1 rounded-lg px-2 text-[11.5px] font-medium text-slate-500 dark:text-slate-400 hover:bg-slate-200/50 dark:hover:bg-white/[0.06] hover:text-teal-700 dark:hover:text-teal-300 transition-colors"
                >
                  <span>发布页</span>
                  <ExternalLink className="h-3 w-3" />
                </a>
              </div>
            </div>

            {/* 发现新版本时的操作与进度卡 */}
            {hasUpdate && effectiveUpdate?.latestVersion && (
              <div className="space-y-2.5 rounded-xl border border-teal-500/25 bg-white dark:bg-[#141a26] p-3 text-xs shadow-xs">
                {effectiveUpdate.highlights.length > 0 && (
                  <ul className="max-h-28 space-y-1 overflow-y-auto pr-1 text-slate-600 dark:text-slate-300">
                    {effectiveUpdate.highlights.map((item, idx) => (
                      <li key={idx} className="flex items-start gap-1.5 leading-relaxed">
                        <span className="mt-1.5 h-1.5 w-1.5 shrink-0 rounded-full bg-teal-500" />
                        <span className="min-w-0 break-words">{item}</span>
                      </li>
                    ))}
                  </ul>
                )}

                {effectiveUpdate.autoApplySupported &&
                  effectiveUpdate.totalDownloadBytes > 0 &&
                  !effectiveUpdate.shellUpgradeRequired && (
                  <p className="text-[11px] text-slate-500 dark:text-slate-400">
                    更新包约{' '}
                    <span className="font-mono font-semibold text-slate-700 dark:text-slate-200 tabular-nums">
                      {formatByteSize(effectiveUpdate.totalDownloadBytes)}
                    </span>
                    {' '}· 自动校验数字签名，并在升级前备份本地数据库（保留全部岗位与简历）
                  </p>
                )}

                {isMacPlatform && !effectiveUpdate.autoApplySupported && (
                  <div className="rounded-lg border border-teal-500/20 bg-teal-500/[0.06] dark:bg-teal-500/[0.1] px-3 py-2 text-[11.5px] leading-relaxed text-slate-700 dark:text-slate-200">
                    macOS 升级方式：下载新版安装包后双击打开，将「择栖」拖入「应用程序」并选择替换即可（升级至新版后后续日常更新即可直接在应用内一键完成）。你的个人简历、岗位与面试记录均保存在用户目录，升级后 100% 保留。
                  </div>
                )}

                {effectiveUpdate.shellUpgradeRequired && isMacPlatform && effectiveUpdate.autoApplySupported && (
                  <div className="rounded-lg border border-amber-500/25 bg-amber-500/10 px-3 py-2 text-[11.5px] leading-relaxed text-amber-800 dark:text-amber-200">
                    本次更新包含 macOS 桌面外壳或内置运行环境升级
                    {effectiveUpdate.minShellVersion ? `（最低 ${formatVersionTag(effectiveUpdate.minShellVersion)}）` : ''}
                    ，请下载新版安装包拖入「应用程序」替换即可。你的个人简历、岗位与面试记录均保存在用户目录，升级后 100% 保留。
                  </div>
                )}

                {effectiveUpdate.shellUpgradeRequired && !isMacPlatform && (
                  <div className="rounded-lg border border-amber-500/25 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-800 dark:text-amber-200">
                    当前桌面程序外壳需更新才能继续使用应用内热更新
                    {effectiveUpdate.minShellVersion ? `（最低 ${formatVersionTag(effectiveUpdate.minShellVersion)}）` : ''}
                    。请下载最新便携包并保留原有的 <code className="font-mono">data/</code> 目录。
                  </div>
                )}

                {effectiveUpdate.shellUpgradeOptional && !effectiveUpdate.shellUpgradeRequired && (
                  <p className="text-[11px] text-slate-500 dark:text-slate-400">
                    提示：桌面外壳另有可选更新，不影响当前直接热更新核心应用。
                  </p>
                )}

                {/* 下载进度条 */}
                {effectiveUpdate.state === 'DOWNLOADING' && (
                  <div className="space-y-1.5">
                    <div className="flex items-center justify-between gap-2 text-[11px] text-slate-600 dark:text-slate-300">
                      <span className="truncate">
                        正在下载：{effectiveUpdate.currentFile || '更新包'}…
                      </span>
                      <span className="font-mono tabular-nums shrink-0">
                        {effectiveUpdate.progressPercent}%（{formatByteSize(effectiveUpdate.downloadedBytes)} /{' '}
                        {formatByteSize(effectiveUpdate.totalDownloadBytes)}）
                      </span>
                    </div>
                    <div className="h-1.5 w-full overflow-hidden rounded-full bg-slate-200/90 dark:bg-white/10">
                      <div
                        className="h-full rounded-full bg-teal-600 dark:bg-teal-400 transition-all duration-300"
                        style={{ width: `${Math.max(4, effectiveUpdate.progressPercent)}%` }}
                      />
                    </div>
                  </div>
                )}

                {effectiveUpdate.busyReason &&
                  (effectiveUpdate.state === 'READY_TO_APPLY' || effectiveUpdate.state === 'SCHEDULED_NEXT_BOOT') && (
                    <p className="text-[11px] text-amber-700 dark:text-amber-300">
                      {effectiveUpdate.busyReason}
                    </p>
                  )}

                <div className="flex flex-wrap items-center gap-2 pt-0.5">
                  {!effectiveUpdate.shellUpgradeRequired && effectiveUpdate.autoApplySupported ? (
                    <>
                      {(effectiveUpdate.state === 'AVAILABLE' || effectiveUpdate.state === 'ERROR') && (
                        <button
                          type="button"
                          onClick={handleStartDownload}
                          disabled={action !== null || checkingUpdate}
                          className="inline-flex items-center gap-1.5 rounded-lg bg-teal-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-teal-700 transition-colors"
                        >
                          <Download className="h-3.5 w-3.5" />
                          下载更新
                        </button>
                      )}

                      {effectiveUpdate.state === 'DOWNLOADING' && (
                        <button
                          type="button"
                          onClick={handleCancelDownload}
                          disabled={action !== null}
                          className="inline-flex items-center gap-1.5 rounded-lg border border-slate-300 dark:border-white/15 px-3 py-1.5 text-xs font-medium text-slate-700 dark:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-60 transition-colors"
                        >
                          {action === 'cancel' ? '正在取消…' : '取消下载'}
                        </button>
                      )}

                      {(effectiveUpdate.state === 'READY_TO_APPLY' || effectiveUpdate.state === 'SCHEDULED_NEXT_BOOT') && (
                        <>
                          <button
                            type="button"
                            disabled={Boolean(action || effectiveUpdate.busyReason)}
                            onClick={() => handleApplyUpdate('NOW')}
                            className="inline-flex items-center gap-1.5 rounded-lg bg-teal-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-teal-700 disabled:opacity-50 transition-colors"
                          >
                            {applyingMode === 'NOW' ? (
                              <Loader2 className="h-3.5 w-3.5 animate-spin" />
                            ) : (
                              <RefreshCw className="h-3.5 w-3.5" />
                            )}
                            立即重启并更新
                          </button>
                          {effectiveUpdate.state === 'READY_TO_APPLY' && (
                            <button
                              type="button"
                              disabled={Boolean(action || effectiveUpdate.busyReason)}
                              onClick={() => handleApplyUpdate('NEXT_BOOT')}
                              className="inline-flex items-center gap-1.5 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-white/[0.04] px-3 py-1.5 text-xs font-medium text-slate-700 dark:text-slate-200 hover:border-teal-400/70 disabled:opacity-50 transition-colors"
                            >
                              <Clock className="h-3.5 w-3.5" />
                              下次启动时更新
                            </button>
                          )}
                        </>
                      )}

                      {effectiveUpdate.state === 'APPLYING' && (
                        <span className="inline-flex items-center gap-1.5 text-xs font-medium text-teal-700 dark:text-teal-300">
                          <Loader2 className="h-3.5 w-3.5 animate-spin" />
                          正在校验并准备重启应用…
                        </span>
                      )}
                    </>
                  ) : (
                    <a
                      href={manualDownloadUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="inline-flex items-center gap-1.5 rounded-lg bg-teal-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-teal-700 transition-colors"
                    >
                      <ExternalLink className="h-3.5 w-3.5" />
                      {manualDownloadLabel}
                    </a>
                  )}

                  {effectiveUpdate.autoApplySupported && !effectiveUpdate.shellUpgradeRequired && (
                    <a
                      href={manualDownloadUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="inline-flex items-center gap-1 text-[11px] text-slate-500 dark:text-slate-400 hover:text-teal-700 dark:hover:text-teal-300 underline-offset-2 hover:underline"
                    >
                      手动下载安装包
                    </a>
                  )}
                </div>
                {isErrorState && errorText && (
                  <p role="alert" className="privacy-mask break-words font-medium text-rose-700 dark:text-rose-300">
                    {errorText}
                  </p>
                )}
              </div>
            )}

            {/* 检查失败或网络超时时的友好兜底引导 */}
            {!hasUpdate && isErrorState && errorText && (
              <div className="rounded-xl border border-rose-500/25 bg-rose-500/[0.06] px-3 py-2.5 text-[11.5px] space-y-2">
                <p role="alert" className="privacy-mask break-words font-medium text-rose-700 dark:text-rose-300">
                  {errorText}
                </p>
                <p className="text-slate-600 dark:text-slate-300 leading-relaxed">
                  {isMacPlatform ? (
                    <>若当前网络访问 GitHub 较慢，可开启网络代理后重试，或点击下方前往发布页下载最新 macOS 安装包拖入「应用程序」替换（个人数据 100% 保留）。</>
                  ) : (
                    <>若当前网络访问 GitHub 较慢，可开启网络代理后重试，或点击右侧手动下载最新便携包（保留原 <code className="font-mono">data/</code> 文件夹即可无缝保留全部数据）。</>
                  )}
                </p>
                <div className="flex flex-wrap items-center gap-2 pt-0.5">
                  <button
                    type="button"
                    disabled={action !== null || checkingUpdate}
                    onClick={handleCheckUpdate}
                    className="inline-flex items-center gap-1.5 rounded-lg border border-rose-500/30 bg-white dark:bg-white/[0.06] px-2.5 py-1 text-[11px] font-medium text-rose-700 dark:text-rose-300 hover:bg-rose-500/10 transition-colors"
                  >
                    <RefreshCw className="h-3 w-3" />
                    重试检查
                  </button>
                  <a
                    href={releaseUrl}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="inline-flex items-center gap-1 rounded-lg border border-slate-200/90 dark:border-white/15 bg-white dark:bg-white/[0.06] px-2.5 py-1 text-[11px] font-medium text-slate-700 dark:text-slate-200 hover:border-teal-400/70 transition-colors"
                  >
                    <span>前往发布页手动下载</span>
                    <ExternalLink className="h-3 w-3" />
                  </a>
                </div>
              </div>
            )}

            {/* 操作回执（例如：已预约下次启动） */}
            {showInlineFeedback && actionFeedback && (
              <p className="privacy-mask pl-9 break-words text-[11.5px] leading-relaxed text-emerald-700 dark:text-emerald-300">
                {actionFeedback.text}
              </p>
            )}
          </div>
          )}
        </div>

        {/* 3. 独立滚动区：版本迭代记录（默认展开当前版，历史版本可折叠） */}
        <div className="min-h-0 flex-1 overflow-y-auto px-5 py-4">
          <div className="mb-3 flex items-center justify-between gap-2">
            <span className="text-xs font-semibold text-slate-600 dark:text-slate-300">
              迭代记录（共 {CHANGELOG.length} 个版本）
            </span>
            {CHANGELOG.length > 1 && (
              <button
                type="button"
                onClick={toggleExpandAll}
                className="text-[11.5px] font-medium text-teal-700 dark:text-teal-300 hover:underline"
              >
                {allExpanded ? '仅展开当前版本' : '展开全部历史'}
              </button>
            )}
          </div>

          <div className="relative space-y-3 before:absolute before:left-[7px] before:top-2 before:bottom-2 before:w-px before:bg-slate-200 dark:before:bg-white/10">
            {CHANGELOG.map((release, idx) => {
              const isCurrent = idx === 0
              const isExpanded = Boolean(expandedVersions[release.version])
              return (
                <section key={release.version} className="relative pl-6">
                  {/* 时间轴圆点 */}
                  <span
                    className={`absolute left-0 top-3.5 flex h-[15px] w-[15px] items-center justify-center rounded-full border-2 ${
                      isCurrent
                        ? 'border-teal-500 bg-teal-500/20 dark:bg-teal-400/25'
                        : 'border-slate-300 dark:border-slate-600 bg-white dark:bg-[#141a26]'
                    }`}
                  >
                    {isCurrent && <span className="h-1.5 w-1.5 rounded-full bg-teal-600 dark:bg-teal-300" />}
                  </span>

                  <div
                    className={`rounded-xl border transition-colors ${
                      isCurrent
                        ? 'border-teal-500/25 bg-gradient-to-br from-teal-500/[0.04] via-transparent to-blue-500/[0.04] dark:border-teal-400/20'
                        : 'border-slate-200/80 dark:border-white/[0.08] bg-slate-50/50 dark:bg-white/[0.02]'
                    }`}
                  >
                    <button
                      type="button"
                      onClick={() => toggleVersionExpanded(release.version)}
                      aria-expanded={isExpanded}
                      className="flex w-full items-center justify-between gap-2 px-4 py-3 text-left"
                    >
                      <div className="flex flex-wrap items-center gap-2 min-w-0">
                        <span className="font-mono text-sm font-bold text-slate-900 dark:text-white tabular-nums">
                          {formatVersionTag(release.version)}
                        </span>
                        {isCurrent && (
                          <span className="rounded-full bg-teal-500/12 px-2 py-0.5 text-[10.5px] font-semibold text-teal-700 dark:bg-teal-500/20 dark:text-teal-300">
                            当前版本
                          </span>
                        )}
                        <span className="text-xs font-semibold text-slate-700 dark:text-slate-200 truncate">
                          {release.title}
                        </span>
                      </div>

                      <div className="flex items-center gap-2 shrink-0">
                        <span className="font-mono text-[11px] text-slate-400 dark:text-slate-500 tabular-nums">
                          {release.date}
                        </span>
                        <ChevronDown
                          className={`h-3.5 w-3.5 text-slate-400 transition-transform duration-200 ${
                            isExpanded ? 'rotate-180' : ''
                          }`}
                        />
                      </div>
                    </button>

                    {isExpanded && (
                      <div className="border-t border-slate-200/60 dark:border-white/[0.06] px-4 pb-3.5 pt-2.5">
                        <p className="text-xs leading-relaxed text-slate-500 dark:text-slate-400">
                          {release.summary}
                        </p>

                        <ul className="mt-2.5 space-y-2">
                          {release.items.map((item, itemIdx) => {
                            const meta = CHANGELOG_CATEGORY_META[item.category]
                            return (
                              <li key={itemIdx} className="flex items-start gap-2 text-xs leading-relaxed">
                                <span
                                  className={`mt-0.5 inline-flex shrink-0 items-center rounded border px-1.5 py-0 text-[10px] font-semibold leading-4 ${meta.className}`}
                                >
                                  {meta.label}
                                </span>
                                <span className="text-slate-700 dark:text-slate-300">{item.text}</span>
                              </li>
                            )
                          })}
                        </ul>
                      </div>
                    )}
                  </div>
                </section>
              )
            })}
          </div>
        </div>

        {/* 4. 极简底部运行状态栏 + 一键复制诊断 */}
        <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-slate-200/80 dark:border-white/10 bg-[#fafbfd] dark:bg-[#0e131d] px-5 py-2.5 text-[11.5px] text-slate-500 dark:text-slate-400">
          <div className="flex flex-wrap items-center gap-2 min-w-0">
            <span
              className={`h-2 w-2 rounded-full shrink-0 ${
                backendMeta.statusKey === 'up' && !versionMismatch
                  ? 'bg-emerald-500'
                  : backendMeta.statusKey === 'down'
                  ? 'bg-rose-500'
                  : 'bg-amber-500'
              }`}
            />
            {versionMismatch || backendMeta.statusKey !== 'up' ? (
              <span className="font-mono tabular-nums">
                前端 {frontendTag} · 后端 {backendTag ?? '未连接'}（{backendMeta.statusLabel}）
              </span>
            ) : (
              <span>
                {isServerMode ? '容器服务运行正常' : '本机服务运行正常'}
                {compactBuildTime ? (
                  <span className="ml-2 font-mono text-[11px] text-slate-400 dark:text-slate-500 tabular-nums">
                    构建 {compactBuildTime}
                  </span>
                ) : null}
              </span>
            )}
          </div>

          <div className="flex items-center gap-1.5 shrink-0">
            <button
              type="button"
              onClick={openDisclaimerReview}
              className="inline-flex items-center gap-1.5 rounded-lg border border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/[0.05] px-2.5 py-1 text-[11px] font-medium text-slate-600 dark:text-slate-300 hover:border-teal-400/70 hover:text-teal-700 dark:hover:text-teal-300 transition-colors cursor-pointer"
            >
              <ShieldCheck className="h-3.5 w-3.5" />
              使用须知与免责声明
            </button>

            <button
              type="button"
              onClick={handleCopyDiagnostics}
              className="inline-flex items-center gap-1.5 rounded-lg border border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/[0.05] px-2.5 py-1 text-[11px] font-medium text-slate-600 dark:text-slate-300 hover:bg-slate-100 dark:hover:bg-white/10 transition-colors cursor-pointer"
            >
              {copied ? (
                <>
                  <Check className="h-3.5 w-3.5 text-emerald-500" />
                  已复制诊断信息
                </>
              ) : (
                <>
                  <Copy className="h-3.5 w-3.5" />
                  复制诊断信息
                </>
              )}
            </button>
          </div>
        </div>
      </div>
    </div>,
    document.body
  )
}
