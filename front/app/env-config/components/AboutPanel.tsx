'use client'

import { useEffect, useState } from 'react'
import {
  Activity,
  Check,
  Coffee,
  Copy,
  FileArchive,
  FileText,
  LayoutGrid,
  Loader2,
  MessageSquare,
  Monitor,
  RefreshCw,
} from 'lucide-react'
import BrandLogo from '@/app/components/BrandLogo'
import ChangelogModal from '@/app/components/ChangelogModal'
import { useAuthLock } from '@/app/components/AuthLockProvider'
import AnonymousPresenceRow from './AnonymousPresenceRow'
import DiagnosticsModal, { type DiagnosticsModalTab } from './DiagnosticsModal'
import FeedbackModal from './FeedbackModal'
import SponsorModal from './SponsorModal'
import { API_BASE } from '@/lib/api'
import { copyFreshText } from '@/lib/copy-fresh-text'
import { BRAND, formatVersionTag } from '@/lib/brand'
import {
  createWindowsShortcut,
  getWindowsShortcutStatus,
  isTauriDesktop,
  type WindowsShortcutStatus,
  type WindowsShortcutTarget,
} from '@/lib/desktop-bridge'
import {
  PRESENCE_STATUS_CHANGED_EVENT,
  type PresenceStatusDto,
  fetchPresenceStatus,
} from '@/lib/presence'
import { triggerUpdateCheck, type UpdateStatusDto } from '@/lib/updater'
import { createTimeoutSignal } from '@/lib/utils'

function GitHubIcon({ className = 'h-5 w-5' }: { className?: string }) {
  return (
    <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" className={className}>
      <path d="M12 2C6.477 2 2 6.484 2 12.017c0 4.425 2.865 8.18 6.839 9.504.5.092.682-.217.682-.483 0-.237-.008-.868-.013-1.703-2.782.605-3.369-1.343-3.369-1.343-.454-1.158-1.11-1.466-1.11-1.466-.908-.62.069-.608.069-.608 1.003.07 1.53 1.032 1.53 1.032.892 1.53 2.341 1.088 2.91.832.092-.647.35-1.088.636-1.338-2.22-.253-4.555-1.113-4.555-4.951 0-1.093.39-1.988 1.029-2.688-.103-.253-.446-1.272.098-2.65 0 0 .84-.27 2.75 1.026A9.564 9.564 0 0 1 12 6.844a9.59 9.59 0 0 1 2.504.337c1.909-1.296 2.747-1.027 2.747-1.027.546 1.379.202 2.398.1 2.651.64.7 1.028 1.595 1.028 2.688 0 3.848-2.339 4.695-4.566 4.943.359.309.678.92.678 1.855 0 1.338-.012 2.419-.012 2.747 0 .268.18.58.688.482A10.02 10.02 0 0 0 22 12.017C22 6.484 17.522 2 12 2Z" />
    </svg>
  )
}

function BilibiliIcon({ className = 'h-5 w-5' }: { className?: string }) {
  return (
    <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" className={className}>
      <path d="M17.813 4.653h.854c1.51.054 2.769.578 3.773 1.574 1.004.995 1.524 2.249 1.56 3.76v7.36c-.036 1.51-.556 2.769-1.56 3.773s-2.262 1.524-3.773 1.56H5.333c-1.51-.036-2.769-.556-3.773-1.56S.036 18.858 0 17.347v-7.36c.036-1.511.556-2.765 1.56-3.76 1.004-.996 2.262-1.52 3.773-1.574h.774l-1.174-1.12a1.234 1.234 0 0 1-.373-.906c0-.356.124-.658.373-.907l.027-.027c.267-.249.573-.373.92-.373.347 0 .653.124.92.373L9.653 4.44c.071.071.134.142.187.213h4.267a.836.836 0 0 1 .16-.213l2.853-2.747c.267-.249.573-.373.92-.373.347 0 .662.151.929.4.267.249.391.551.391.907 0 .355-.124.657-.373.906zM5.333 7.24c-.746.018-1.373.276-1.88.773-.506.498-.769 1.13-.786 1.894v7.52c.017.764.28 1.395.786 1.893.507.498 1.134.756 1.88.773h13.334c.746-.017 1.373-.275 1.88-.773.506-.498.769-1.129.786-1.893v-7.52c-.017-.765-.28-1.396-.786-1.894-.507-.497-1.134-.755-1.88-.773zM8 11.107c.373 0 .684.124.933.373.25.249.383.569.4.96v1.173c-.017.391-.15.711-.4.96-.249.25-.56.374-.933.374s-.684-.125-.933-.374c-.25-.249-.383-.569-.4-.96V12.44c0-.373.129-.689.386-.947.258-.257.574-.386.947-.386zm8 0c.373 0 .684.124.933.373.25.249.383.569.4.96v1.173c-.017.391-.15.711-.4.96-.249.25-.56.374-.933.374s-.684-.125-.933-.374c-.25-.249-.383-.569-.4-.96V12.44c.017-.391.15-.711.4-.96.249-.249.56-.373.933-.373Z" />
    </svg>
  )
}

function formatBuildTime(iso?: string | null): string | null {
  if (!iso) return null
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

const modeLabels = { OFF: '关闭', BASIC: '基础', DETAILED: '详细' } as const
type DiagnosticMode = keyof typeof modeLabels
type DiagnosticStatus = { mode: DiagnosticMode; startupMode: DiagnosticMode }

function DiagnosticModeRow() {
  const [status, setStatus] = useState<DiagnosticStatus | null>(null)
  const [pending, setPending] = useState(true)
  const [error, setError] = useState(false)

  async function loadMode(mode?: DiagnosticMode, parentSignal = new AbortController().signal) {
    const { signal, cleanup } = createTimeoutSignal(parentSignal, 5000)
    setPending(true)
    setError(false)
    try {
      const response = await fetch(`${API_BASE}/api/diagnostics/mode`, {
        cache: 'no-store',
        signal,
        ...(mode && {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ mode }),
        }),
      })
      if (!response.ok) throw new Error()
      const data: DiagnosticStatus = await response.json()
      if (!modeLabels[data.mode] || !modeLabels[data.startupMode]) throw new Error()
      if (!parentSignal.aborted) setStatus(data)
    } catch {
      if (!parentSignal.aborted) {
        setStatus(null)
        setError(true)
      }
    } finally {
      cleanup()
      if (!parentSignal.aborted) setPending(false)
    }
  }

  useEffect(() => {
    const controller = new AbortController()
    void loadMode(undefined, controller.signal)
    return () => controller.abort()
  }, [])

  const hint = status?.mode === 'OFF'
    ? '暂停记录后台诊断事件，仍可手动体检。'
    : status?.mode === 'BASIC'
      ? '记录运行状态、异常和操作统计。'
      : status?.mode === 'DETAILED'
        ? '额外记录登录、同步和投递时的页面状态与错误类型。'
        : ''
  return (
    <div className="flex flex-wrap items-center justify-between gap-3 px-6 py-4">
      <div className="min-w-0 flex-1 basis-64 space-y-1">
        <div id="diagnostic-mode-label" className="text-sm font-medium text-slate-900 dark:text-slate-100">
          后台诊断
          {status?.startupMode === 'DETAILED' && <span className="ml-2 text-xs text-primary">测试版默认详细</span>}
        </div>
        <p id="diagnostic-mode-help" aria-live="polite" className="text-xs leading-5 text-slate-500 dark:text-slate-400">
          {error ? '暂时无法确认当前设置，请重新读取。' : pending ? '正在确认设置…' : status && (
            <>
              {hint}诊断记录仅保存在本机，不会自动上传。
              {status.mode !== status.startupMode && `重启后恢复「${modeLabels[status.startupMode]}」。`}
            </>
          )}
        </p>
      </div>
      {error ? (
        <button type="button" onClick={() => void loadMode()} className="cursor-pointer text-xs text-primary">重新读取</button>
      ) : (
        <div role="group" aria-labelledby="diagnostic-mode-label" aria-describedby="diagnostic-mode-help"
          className="inline-flex shrink-0 rounded-full border border-slate-200/90 bg-slate-50 p-0.5 dark:border-white/12 dark:bg-white/[0.05]">
          {(Object.keys(modeLabels) as DiagnosticMode[]).map(mode => (
            <button key={mode} type="button" aria-pressed={status?.mode === mode} disabled={pending}
              onClick={() => { if (mode !== status?.mode) void loadMode(mode) }}
              className="h-8 cursor-pointer rounded-full px-3.5 text-xs font-medium text-slate-600 transition-colors hover:text-primary aria-pressed:bg-primary/10 aria-pressed:text-primary disabled:opacity-60 dark:text-slate-300 dark:aria-pressed:text-primary">
              {modeLabels[mode]}
            </button>
          ))}
        </div>
      )}
    </div>
  )
}

function WindowsShortcutRow() {
  const [status, setStatus] = useState<WindowsShortcutStatus | null>(null)
  const [creatingTarget, setCreatingTarget] = useState<WindowsShortcutTarget | null>(null)
  const [feedback, setFeedback] = useState<{ tone: 'ok' | 'error'; text: string } | null>(null)

  useEffect(() => {
    if (!isTauriDesktop()) return
    let active = true
    void getWindowsShortcutStatus().then((next) => {
      if (active && next?.supported) {
        setStatus(next)
      }
    })
    return () => {
      active = false
    }
  }, [])

  if (!status?.supported) return null

  const handleCreate = async (target: WindowsShortcutTarget) => {
    if (creatingTarget) return
    const wasOutdated =
      target === 'desktop'
        ? status.desktopExists && !status.desktopPointsHere
        : status.startMenuExists && !status.startMenuPointsHere
    const targetLabel = target === 'desktop' ? '桌面快捷方式' : '开始菜单入口'
    setCreatingTarget(target)
    setFeedback(null)
    try {
      const result = await createWindowsShortcut(target)
      setStatus(result.status)
      setFeedback({
        tone: 'ok',
        text: wasOutdated
          ? `已更新${targetLabel}「择栖 ZeQi」指向当前目录`
          : `已创建${targetLabel}「择栖 ZeQi」`,
      })
    } catch (err) {
      setFeedback({
        tone: 'error',
        text: err instanceof Error && err.message ? err.message : `创建${targetLabel}失败`,
      })
    } finally {
      setCreatingTarget(null)
    }
  }

  const desktopLabel = status.desktopExists
    ? status.desktopPointsHere
      ? '已建桌面图标'
      : '更新桌面快捷方式'
    : '创建桌面快捷方式'
  const startMenuLabel = status.startMenuExists
    ? status.startMenuPointsHere
      ? '已在开始菜单'
      : '更新开始菜单入口'
    : '添加到开始菜单'

  return (
    <div className="flex flex-wrap items-center justify-between gap-3 px-6 py-4">
      <div className="min-w-0 flex-1 basis-64 space-y-1">
        <div className="text-sm font-medium text-slate-900 dark:text-slate-100">启动快捷方式</div>
        <p className="text-xs leading-5 text-slate-500 dark:text-slate-400">
          便携版不自动修改系统目录；可按需一键创建「择栖 ZeQi」入口，挪动程序目录后再次点击即可刷新路径。
        </p>
        {feedback && (
          <p
            role={feedback.tone === 'error' ? 'alert' : 'status'}
            aria-live="polite"
            className={`text-xs ${
              feedback.tone === 'error'
                ? 'text-rose-700 dark:text-rose-300'
                : 'text-emerald-700 dark:text-emerald-300'
            }`}
          >
            {feedback.text}
          </p>
        )}
      </div>

      <div className="flex flex-wrap items-center gap-2 shrink-0">
        <button
          type="button"
          disabled={creatingTarget !== null}
          onClick={() => void handleCreate('desktop')}
          title={
            status.desktopExists && status.desktopPointsHere
              ? '桌面快捷方式已指向当前目录，点击可重新生成'
              : '在 Windows 桌面创建指向当前 ZeQi.exe 的快捷方式'
          }
          className={`inline-flex h-8 items-center gap-1.5 rounded-full border px-3.5 text-xs font-medium transition-colors disabled:opacity-60 cursor-pointer ${
            status.desktopExists && !status.desktopPointsHere
              ? 'border-amber-500/40 bg-amber-500/10 text-amber-800 hover:bg-amber-500/15 dark:text-amber-300'
              : status.desktopExists && status.desktopPointsHere
              ? 'border-emerald-500/35 bg-emerald-500/[0.08] text-emerald-700 hover:bg-emerald-500/[0.14] dark:text-emerald-300'
              : 'border-primary/35 bg-primary/[0.08] text-primary hover:bg-primary/[0.14]'
          }`}
        >
          {creatingTarget === 'desktop' ? (
            <Loader2 className="h-3.5 w-3.5 animate-spin" />
          ) : status.desktopExists && status.desktopPointsHere ? (
            <Check className="h-3.5 w-3.5" />
          ) : (
            <Monitor className="h-3.5 w-3.5" />
          )}
          <span>{desktopLabel}</span>
        </button>

        <button
          type="button"
          disabled={creatingTarget !== null}
          onClick={() => void handleCreate('start_menu')}
          title={
            status.startMenuExists && status.startMenuPointsHere
              ? '开始菜单入口已指向当前目录，点击可重新生成'
              : '在 Windows 开始菜单创建指向当前 ZeQi.exe 的快捷方式'
          }
          className={`inline-flex h-8 items-center gap-1.5 rounded-full border px-3.5 text-xs font-medium transition-colors disabled:opacity-60 cursor-pointer ${
            status.startMenuExists && !status.startMenuPointsHere
              ? 'border-amber-500/40 bg-amber-500/10 text-amber-800 hover:bg-amber-500/15 dark:text-amber-300'
              : status.startMenuExists && status.startMenuPointsHere
              ? 'border-emerald-500/35 bg-emerald-500/[0.08] text-emerald-700 hover:bg-emerald-500/[0.14] dark:text-emerald-300'
              : 'border-slate-200/90 dark:border-white/12 bg-slate-50/80 dark:bg-white/[0.05] text-slate-700 dark:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/10'
          }`}
        >
          {creatingTarget === 'start_menu' ? (
            <Loader2 className="h-3.5 w-3.5 animate-spin" />
          ) : status.startMenuExists && status.startMenuPointsHere ? (
            <Check className="h-3.5 w-3.5" />
          ) : (
            <LayoutGrid className="h-3.5 w-3.5" />
          )}
          <span>{startMenuLabel}</span>
        </button>
      </div>
    </div>
  )
}

export default function AboutPanel() {
  const { status: authStatus } = useAuthLock()
  const [changelogOpen, setChangelogOpen] = useState(false)
  const [checkingUpdate, setCheckingUpdate] = useState(false)
  const [updateStatus, setUpdateStatus] = useState<UpdateStatusDto | null>(null)
  const [health, setHealth] = useState<'up' | 'degraded' | 'down' | 'unknown'>('unknown')
  const [backendVersion, setBackendVersion] = useState<string | null>(null)
  const [backendBuildTime, setBackendBuildTime] = useState<string | null>(null)
  const [backendRunMode, setBackendRunMode] = useState<string | null>(null)
  const [copiedDiag, setCopiedDiag] = useState(false)
  const [copyError, setCopyError] = useState<string | null>(null)
  const [diagnosticsOpen, setDiagnosticsOpen] = useState(false)
  const [diagnosticsTab, setDiagnosticsTab] = useState<DiagnosticsModalTab>('self-check')
  const [feedbackOpen, setFeedbackOpen] = useState(false)
  const [sponsorOpen, setSponsorOpen] = useState(false)
  const [presenceStatus, setPresenceStatus] = useState<PresenceStatusDto | null>(null)

  useEffect(() => {
    let active = true
    void fetchPresenceStatus().then((snap) => {
      if (active && snap) setPresenceStatus(snap)
    })
    const onChanged = (ev: Event) => {
      const custom = ev as CustomEvent<PresenceStatusDto | null>
      if (custom.detail) setPresenceStatus(custom.detail)
    }
    window.addEventListener(PRESENCE_STATUS_CHANGED_EVENT, onChanged)
    return () => {
      active = false
      window.removeEventListener(PRESENCE_STATUS_CHANGED_EVENT, onChanged)
    }
  }, [])

  useEffect(() => {
    const controller = new AbortController()
    const { signal, cleanup } = createTimeoutSignal(controller.signal, 3000)
    fetch(`${API_BASE}/api/health`, { signal, cache: 'no-store' })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (!data) return
        const s = String(data.status || data.state || '').toUpperCase()
        setHealth(s === 'UP' || s === 'HEALTHY' ? 'up' : s === 'DEGRADED' || s === 'WARN' ? 'degraded' : 'down')
        if (typeof data.version === 'string' && data.version.trim()) setBackendVersion(data.version.trim())
        if (typeof data.buildTime === 'string' && data.buildTime.trim()) setBackendBuildTime(data.buildTime.trim())
        if (typeof data.runMode === 'string' && data.runMode.trim()) setBackendRunMode(data.runMode.trim().toUpperCase())
      })
      .catch(() => {
        if (!controller.signal.aborted) setHealth('unknown')
      })
      .finally(cleanup)
    return () => {
      cleanup()
      controller.abort()
    }
  }, [])

  const displayVersion = formatVersionTag(backendVersion || BRAND.version)
  const frontendTag = formatVersionTag(BRAND.version)
  const backendTag = backendVersion ? formatVersionTag(backendVersion) : null
  const formattedBuildTime = formatBuildTime(backendBuildTime)

  const isServerMode = authStatus?.runMode === 'SERVER' || backendRunMode === 'SERVER'

  const healthLabel =
    health === 'up'
      ? isServerMode
        ? '容器服务运行正常'
        : '本机服务运行正常'
      : health === 'degraded'
      ? '服务部分降级'
      : health === 'down'
      ? '服务异常'
      : '状态检测中'

  const handleQuickCheckUpdate = async () => {
    if (checkingUpdate) return
    setCheckingUpdate(true)
    try {
      const next = await triggerUpdateCheck()
      if (next) setUpdateStatus(next)
    } catch {
      // 交由弹窗展示详情或重试
    } finally {
      setCheckingUpdate(false)
      setChangelogOpen(true)
    }
  }

  const loadDiagnosticsText = async () => {
    let textToCopy = ''
    try {
      const res = await fetch(`${API_BASE}/api/diagnostics/summary`, { cache: 'no-store' })
      const json = await res.json().catch(() => ({}))
      if (res.ok && json.success && typeof json.markdown === 'string' && json.markdown.trim()) {
        textToCopy = json.markdown
      }
    } catch {
      // 后端不可达时自动回退为本地静态版本信息
    }
    if (!textToCopy) {
      const lines = [
        `品牌：${BRAND.name} (${BRAND.englishName}) · ${BRAND.slogan}`,
        `仓库：${BRAND.repoUrl}`,
        `前端版本：${frontendTag}`,
        `后端版本：${backendTag ?? '未连接'}`,
        `服务状态：${healthLabel}`,
        ...(formattedBuildTime ? [`构建时间：${formattedBuildTime}`] : []),
        `采样时间：${new Date().toLocaleString('zh-CN')}`,
      ]
      textToCopy = lines.join('\n')
    }
    return textToCopy
  }

  const handleCopyDiagnostics = async () => {
    setCopyError(null)
    setCopiedDiag(false)
    try {
      await copyFreshText(loadDiagnosticsText)
      setCopiedDiag(true)
      setTimeout(() => setCopiedDiag(false), 1800)
    } catch {
      setCopyError('复制失败，请检查浏览器的剪贴板权限后重试。')
    }
  }

  const openDiagnostics = (tab: DiagnosticsModalTab) => {
    setDiagnosticsTab(tab)
    setDiagnosticsOpen(true)
  }

  const cardSurface =
    'rounded-2xl border border-slate-200/80 dark:border-white/[0.1] bg-white/90 dark:bg-[#141a26]/90 shadow-[0_2px_10px_rgba(15,23,42,0.03)] dark:shadow-none'

  return (
    <div className="mx-auto max-w-3xl space-y-5 pb-6 animate-in fade-in slide-in-from-bottom-4 duration-300">
      {/* 1. 无框居中品牌 Hero */}
      <section className="flex flex-col items-center text-center pt-5 pb-3">
        <BrandLogo size={64} className="rounded-2xl shadow-md" />

        <h2 className="celadon-serif mt-4 text-xl font-bold tracking-[0.14em] text-slate-900 dark:text-white">
          {BRAND.name} {BRAND.englishName}
        </h2>

        <div className="mt-3 flex flex-wrap items-center justify-center gap-2">
          <span className="inline-flex h-7 items-center rounded-full border border-slate-200/90 dark:border-white/12 bg-white/85 dark:bg-white/[0.06] px-3 font-mono text-xs font-medium text-slate-700 dark:text-slate-200 tabular-nums shadow-2xs">
            {displayVersion}
          </span>

          {!isServerMode && (
            <button
              type="button"
              disabled={checkingUpdate}
              onClick={() => void handleQuickCheckUpdate()}
              className="inline-flex h-7 items-center gap-1.5 rounded-full border border-slate-200/90 dark:border-white/12 bg-white/85 dark:bg-white/[0.06] px-3 text-xs font-medium text-slate-700 dark:text-slate-200 hover:border-primary/45 hover:text-primary disabled:opacity-60 transition-colors shadow-2xs cursor-pointer"
            >
              <RefreshCw className={`h-3 w-3 ${checkingUpdate ? 'animate-spin' : ''}`} />
              <span>{checkingUpdate ? '检查中…' : '检查更新'}</span>
            </button>
          )}

          <button
            type="button"
            onClick={() => setChangelogOpen(true)}
            className="inline-flex h-7 items-center gap-1.5 rounded-full border border-slate-200/90 dark:border-white/12 bg-white/85 dark:bg-white/[0.06] px-3 text-xs font-medium text-slate-700 dark:text-slate-200 hover:border-primary/45 hover:text-primary transition-colors shadow-2xs cursor-pointer"
          >
            <FileText className="h-3 w-3" />
            <span>更新记录</span>
          </button>
        </div>

        <p className="mt-3 text-xs text-slate-500 dark:text-slate-400 tracking-wide">
          {BRAND.slogan} · 个人求职情报与决策参谋
        </p>

        {presenceStatus?.mode === 'ONLINE' &&
          presenceStatus.syncState === 'OK' &&
          (presenceStatus.onlineCount ?? 0) >= 2 && (
            <p className="mt-2 inline-flex items-center gap-1.5 text-[11.5px] text-slate-500/90 dark:text-slate-400">
              <span className="h-1.5 w-1.5 rounded-full bg-emerald-500" />
              <span>此刻有 {presenceStatus.onlineCount} 位小伙伴正在线</span>
            </p>
          )}
      </section>

      {/* 2. 中部极简列表白卡（零多余嵌套，仅保留实用信息行） */}
      <section className={`${cardSurface} divide-y divide-slate-200/70 dark:divide-white/[0.08] overflow-hidden`}>
        <div className="flex flex-wrap items-center justify-between gap-3 px-6 py-4">
          <div className="min-w-0 space-y-0.5">
            <div className="text-sm font-medium text-slate-900 dark:text-slate-100">
              {isServerMode ? '容器运行状态' : '本机运行状态'}
            </div>
            <div className="flex flex-wrap items-center gap-x-2.5 gap-y-0.5 text-xs text-slate-500 dark:text-slate-400">
              <span className="inline-flex items-center gap-1.5">
                <span
                  className={`h-1.5 w-1.5 rounded-full ${
                    health === 'up'
                      ? 'bg-emerald-500'
                      : health === 'degraded'
                      ? 'bg-amber-500'
                      : health === 'down'
                      ? 'bg-rose-500'
                      : 'bg-slate-400'
                  }`}
                />
                {healthLabel}
              </span>
              {formattedBuildTime && (
                <span className="font-mono text-[11.5px] tabular-nums">构建 {formattedBuildTime}</span>
              )}
              <span>
                {isServerMode
                  ? authStatus?.authDisabledByEnv || authStatus?.lockEnabled === false
                    ? '/data 单卷存储 · 已关闭内置密码锁'
                    : '/data 单卷存储 · 访问密码锁保护'
                  : '127.0.0.1 本地存储'}
              </span>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2 shrink-0">
            <button
              type="button"
              onClick={() => openDiagnostics('self-check')}
              className="inline-flex h-8 items-center gap-1.5 rounded-full border border-primary/35 bg-primary/[0.08] px-3.5 text-xs font-medium text-primary hover:bg-primary/[0.14] transition-colors cursor-pointer"
            >
              <Activity className="h-3.5 w-3.5" />
              <span>一键运行体检</span>
            </button>

            <button
              type="button"
              onClick={() => openDiagnostics('bundle')}
              className="inline-flex h-8 items-center gap-1.5 rounded-full border border-slate-200/90 dark:border-white/12 bg-slate-50/80 dark:bg-white/[0.05] px-3.5 text-xs font-medium text-slate-700 dark:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/10 transition-colors cursor-pointer"
            >
              <FileArchive className="h-3.5 w-3.5" />
              <span>导出脱敏诊断包</span>
            </button>

            <button
              type="button"
              onClick={() => void handleCopyDiagnostics()}
              className="inline-flex h-8 items-center gap-1.5 rounded-full border border-slate-200/90 dark:border-white/12 bg-slate-50/80 dark:bg-white/[0.05] px-3.5 text-xs font-medium text-slate-700 dark:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/10 transition-colors cursor-pointer"
            >
              {copiedDiag ? <Check className="h-3.5 w-3.5 text-emerald-500" /> : <Copy className="h-3.5 w-3.5" />}
              <span>{copiedDiag ? '已复制' : '复制诊断信息'}</span>
            </button>
            {copyError && <p role="alert" className="basis-full text-xs text-rose-700 dark:text-rose-300">{copyError}</p>}
          </div>
        </div>

        {isServerMode && (
          <div className="flex flex-wrap items-center justify-between gap-3 px-6 py-4">
            <div className="min-w-0 space-y-1">
              <div className="text-sm font-medium text-slate-900 dark:text-slate-100">Docker 镜像版本升级</div>
              <p className="text-xs leading-5 text-slate-500 dark:text-slate-400">
                容器形态不走桌面端应用内热更新，升级请执行{' '}
                <code className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 font-mono text-[11px] text-slate-700 dark:text-slate-200">
                  git pull &amp;&amp; docker compose build &amp;&amp; docker compose up -d
                </code>
                （后续使用预构建镜像时可执行 <code className="font-mono text-[11px]">docker compose pull &amp;&amp; docker compose up -d</code>），挂载卷 <code className="font-mono text-[11px]">/data</code> 内数据自动保留。
              </p>
            </div>
          </div>
        )}

        <DiagnosticModeRow />

        <WindowsShortcutRow />

        <AnonymousPresenceRow variant="about" />

        <div className="flex flex-wrap items-center justify-between gap-3 px-6 py-4">
          <div className="min-w-0 space-y-0.5">
            <div className="text-sm font-medium text-slate-900 dark:text-slate-100">许可协议与开源致谢</div>
            <div className="text-xs text-slate-500 dark:text-slate-400">
              {BRAND.licenseName} · 个人求职与非商业用途免费开源
            </div>
          </div>

          <div className="flex items-center gap-2 shrink-0">
            <a
              href={`${BRAND.repoUrl}/blob/main/LICENSE`}
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex h-8 items-center rounded-full border border-slate-200/90 dark:border-white/12 bg-slate-50/80 dark:bg-white/[0.05] px-3.5 text-xs font-medium text-slate-700 dark:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/10 transition-colors"
            >
              查看协议
            </a>
            <a
              href={`${BRAND.repoUrl}/blob/main/THIRD_PARTY_NOTICES.md`}
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex h-8 items-center rounded-full border border-slate-200/90 dark:border-white/12 bg-slate-50/80 dark:bg-white/[0.05] px-3.5 text-xs font-medium text-slate-700 dark:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/10 transition-colors"
            >
              第三方致谢
            </a>
          </div>
        </div>
      </section>

      {/* 3. 底部 2x2 居中大留白入口卡片 */}
      <section className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
        <button
          type="button"
          onClick={() => setSponsorOpen(true)}
          className={`${cardSurface} group flex flex-col items-center justify-center gap-1.5 px-6 py-7 text-center hover:border-primary/35 hover:shadow-sm transition-all cursor-pointer`}
        >
          <Coffee className="h-5 w-5 text-primary transition-transform group-hover:scale-105" />
          <span className="mt-1 text-sm font-semibold text-slate-900 dark:text-slate-100">请作者喝杯茶</span>
          <span className="text-xs text-slate-500 dark:text-slate-400">随缘支持择栖维护 · {BRAND.author}</span>
        </button>

        <a
          href={BRAND.repoUrl}
          target="_blank"
          rel="noopener noreferrer"
          className={`${cardSurface} group flex flex-col items-center justify-center gap-1.5 px-6 py-7 text-center hover:border-primary/35 hover:shadow-sm transition-all`}
        >
          <GitHubIcon className="h-5 w-5 text-slate-700 dark:text-slate-200 group-hover:text-primary transition-colors" />
          <span className="mt-1 text-sm font-semibold text-slate-900 dark:text-slate-100">开源仓库</span>
          <span className="text-xs text-slate-500 dark:text-slate-400">{BRAND.author}/zeqi</span>
        </a>

        <a
          href={BRAND.bilibiliVideoUrl}
          target="_blank"
          rel="noopener noreferrer"
          className={`${cardSurface} group flex flex-col items-center justify-center gap-1.5 px-6 py-7 text-center hover:border-pink-400/45 hover:shadow-sm transition-all`}
        >
          <BilibiliIcon className="h-5 w-5 text-pink-500 dark:text-pink-400 transition-transform group-hover:scale-105" />
          <span className="mt-1 text-sm font-semibold text-slate-900 dark:text-slate-100">视频演示</span>
          <span className="text-xs text-slate-500 dark:text-slate-400">B 站项目介绍视频</span>
        </a>

        <button
          type="button"
          onClick={() => setFeedbackOpen(true)}
          className={`${cardSurface} group flex flex-col items-center justify-center gap-1.5 px-6 py-7 text-center hover:border-primary/35 hover:shadow-sm transition-all cursor-pointer`}
        >
          <MessageSquare className="h-5 w-5 text-sky-600 dark:text-sky-400 transition-transform group-hover:scale-105" />
          <span className="mt-1 text-sm font-semibold text-slate-900 dark:text-slate-100">意见反馈</span>
          <span className="text-xs text-slate-500 dark:text-slate-400">QQ 交流群 · GitHub Issues</span>
        </button>
      </section>

      <ChangelogModal
        open={changelogOpen}
        onClose={() => setChangelogOpen(false)}
        initialUpdateStatus={updateStatus}
        onUpdateStatusChange={setUpdateStatus}
        backendMeta={{
          statusLabel: healthLabel,
          statusKey: health,
          version: backendVersion,
          buildTime: backendBuildTime,
        }}
      />

      <DiagnosticsModal
        open={diagnosticsOpen}
        initialTab={diagnosticsTab}
        onClose={() => setDiagnosticsOpen(false)}
      />

      <FeedbackModal
        open={feedbackOpen}
        onClose={() => setFeedbackOpen(false)}
      />

      <SponsorModal
        open={sponsorOpen}
        onClose={() => setSponsorOpen(false)}
      />
    </div>
  )
}
