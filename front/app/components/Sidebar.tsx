'use client'

import Link from 'next/link'
import { usePathname } from 'next/navigation'
import { useCallback, useEffect, useRef, useState } from 'react'
import { useTheme } from 'next-themes'
import {
  ArrowUpCircle,
  ArrowUpRight,
  Bell,
  Check,
  ChevronDown,
  ChevronRight,
  Compass,
  Eye,
  EyeOff,
  FileText,
  Globe,
  LayoutDashboard,
  ListChecks,
  Lock,
  MonitorPlay,
  Moon,
  PanelLeftClose,
  PanelLeftOpen,
  Scale,
  Settings2,
  SlidersHorizontal,
  Sun,
  TrendingUp,
} from 'lucide-react'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import BrandLogo from '@/app/components/BrandLogo'
import ChangelogModal from '@/app/components/ChangelogModal'
import { RemoteBrowserModalHost } from '@/app/components/RemoteBrowserModal'
import PresenceStatusBadge from '@/app/components/PresenceStatusBadge'
import {
  type RemoteBrowserStatusDto,
  fetchRemoteBrowserStatus,
  isRemoteBrowserDegraded,
  requestOpenRemoteBrowser,
  shouldShowRemoteBrowserEntry,
} from '@/lib/remote-browser'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { useAuthLock } from '@/app/components/AuthLockProvider'
import { ApronWhaleIcon } from '@/app/components/WhaleThemeArt'
import { Tooltip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import {
  BRAND,
  CHANGELOG,
  SEEN_CHANGELOG_VERSION_KEY,
  formatVersionTag,
} from '@/lib/brand'
import { createSSEWithBackoff } from '@/lib/sse'
import { useQueueCenter } from './SingleDeliverProvider'
import { OFFERS_BADGE_REFRESH_EVENT, type OffersBadgeSummary } from '@/lib/offers-badge'
import { STARS_CHANGED_EVENT } from '@/lib/explore-search'
import {
  PLATFORM_VISIBILITY_CHANGED_EVENT,
  normalizePlatformId,
  notifyPlatformVisibilityChanged,
} from '@/lib/platforms'
import {
  OPEN_UPDATE_MODAL_EVENT,
  UPDATE_STATUS_CHANGED_EVENT,
  fetchUpdateStatus,
  latestUpdateStatus,
  notifyUpdateStatusChanged,
  type UpdateStatusDto,
} from '@/lib/updater'

type LoginInfo = { isLoggedIn: boolean; checked: boolean; savedSession?: boolean }

const THEME_OPTIONS = [
  {
    id: 'celadon',
    name: '宋瓷天青',
    short: '天青',
    desc: '汝窑青白 · 朱砂点睛',
    dotClass: 'bg-[#196b67]',
    badge: '默认',
  },
  {
    id: 'whale',
    name: '大肥鱼',
    short: '肥鱼',
    desc: '蓝鲸女仆 · 摸鱼干饭',
    dotClass: 'bg-[#3262ae]',
    badge: '',
  },
  {
    id: 'light',
    name: '经典冷灰',
    short: '冷灰',
    desc: '清爽现代浅色风',
    dotClass: 'bg-blue-600',
    badge: '',
  },
  {
    id: 'dark',
    name: '深邃冷炭',
    short: '深炭',
    desc: '低眩光暗夜模式',
    dotClass: 'bg-indigo-400',
    badge: '',
  },
] as const

export default function Sidebar({
  collapsed = false,
  onToggleCollapse,
}: {
  collapsed?: boolean
  onToggleCollapse?: () => void
}) {
  const pathname = usePathname()
  const { theme, setTheme } = useTheme()
  const { privacyMode, togglePrivacyMode } = usePrivacy()
  const { status: authStatus, phase: authPhase, lockNow } = useAuthLock()
  const [mounted, setMounted] = useState(false)

  // 服务健康状态：up / degraded / down / unknown
  const [health, setHealth] = useState<'up' | 'degraded' | 'down' | 'unknown'>('unknown')
  const [backendVersion, setBackendVersion] = useState<string | null>(null)
  const [backendBuildTime, setBackendBuildTime] = useState<string | null>(null)
  const [backendRunMode, setBackendRunMode] = useState<string | null>(null)
  const backendRunModeRef = useRef<string | null>(null)
  const [remoteBrowserStatus, setRemoteBrowserStatus] = useState<RemoteBrowserStatusDto | null>(null)
  const [changelogOpen, setChangelogOpen] = useState(false)
  const [hasUnreadRelease, setHasUnreadRelease] = useState(false)
  const [updateStatus, setUpdateStatus] = useState<UpdateStatusDto | null>(null)
  const updateStatusRef = useRef<UpdateStatusDto | null>(null)
  const syncUpdateStatus = useCallback((next: UpdateStatusDto | null, broadcast = true) => {
    const merged = latestUpdateStatus(updateStatusRef.current, next)
    if (merged !== updateStatusRef.current) {
      updateStatusRef.current = merged
      setUpdateStatus(merged)
      if (broadcast && merged) {
        notifyUpdateStatusChanged(merged)
      }
    }
  }, [])
  const [themeMenuOpen, setThemeMenuOpen] = useState(false)
  const themeMenuRef = useRef<HTMLDivElement | null>(null)
  const checkingRef = useRef(false)

  // 实时各平台登录状态（复用登录态 SSE，0 额外轮询）
  const [loginMap, setLoginMap] = useState<Record<string, LoginInfo>>({})

  const { snapshot: queue } = useQueueCenter()
  const needsAction = queue?.pendingCount.needsAction ?? 0
  const activePlatforms = new Set([
    ...(queue?.activities.filter(a => a.snapshot.isRunning).map(a => a.platform) ?? []),
    ...(queue?.deliveries.filter(d => d.snapshot.state === 'RUNNING').map(d => d.platform) ?? []),
  ])

  // 面试与 Offer 双色分级气泡（纯本地 SQLite 毫秒聚合，随 30 秒心跳与前端事件即时刷新）
  const [offersBadge, setOffersBadge] = useState<OffersBadgeSummary | null>(null)
  // 全站跨平台星标关注数量（通过事件实时同步，0 额外轮询）
  const [starredCount, setStarredCount] = useState<number>(0)
  // 招聘平台侧栏显隐状态（默认 7 平台全显，用户可将不常用平台收纳至「已隐藏平台」折叠分组）
  const [hiddenPlatforms, setHiddenPlatforms] = useState<string[]>([])
  const [hiddenGroupExpanded, setHiddenGroupExpanded] = useState(false)
  const [togglingPlatformCode, setTogglingPlatformCode] = useState<string | null>(null)
  const fetchHiddenPlatforms = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/platforms/visibility`, { cache: 'no-store' })
      if (!res.ok) return
      const data = await res.json().catch(() => ({}))
      if (Array.isArray(data.hiddenPlatforms)) {
        setHiddenPlatforms(data.hiddenPlatforms.map((p: string) => normalizePlatformId(p)))
      }
    } catch {
      // 忽略启动期瞬时连接失败
    }
  }, [])
  useEffect(() => {
    void fetchHiddenPlatforms()
    const onChanged = (ev: Event) => {
      const custom = ev as CustomEvent<string[] | null>
      if (Array.isArray(custom.detail)) {
        setHiddenPlatforms(custom.detail.map((p) => normalizePlatformId(p)))
      } else {
        void fetchHiddenPlatforms()
      }
    }
    window.addEventListener(PLATFORM_VISIBILITY_CHANGED_EVENT, onChanged)
    return () => window.removeEventListener(PLATFORM_VISIBILITY_CHANGED_EVENT, onChanged)
  }, [fetchHiddenPlatforms])
  const toggleSidebarPlatformHidden = useCallback(async (platformCode: string, nextHidden: boolean) => {
    const norm = normalizePlatformId(platformCode)
    setTogglingPlatformCode(norm)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/platforms/visibility`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ platform: norm, hidden: nextHidden }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && Array.isArray(data.hiddenPlatforms)) {
        const updated = data.hiddenPlatforms.map((p: string) => normalizePlatformId(p))
        setHiddenPlatforms(updated)
        notifyPlatformVisibilityChanged(updated)
      }
    } catch {
      // 忽略瞬时连接失败
    } finally {
      setTogglingPlatformCode(null)
    }
  }, [])
  const fetchOffersBadge = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/badge-summary`, {
        cache: 'no-store',
        signal: AbortSignal.timeout(3000),
      })
      if (!res.ok) return
      const data = await res.json().catch(() => ({}))
      if (data.success && data.badge) {
        setOffersBadge(data.badge as OffersBadgeSummary)
      }
    } catch {
      // 静默忽略网络抖动
    }
  }, [])

  const initialOffersBadgeRef = useRef(true)
  useEffect(() => {
    const isInitial = initialOffersBadgeRef.current
    initialOffersBadgeRef.current = false
    const timer = isInitial ? window.setTimeout(() => void fetchOffersBadge(), 250) : null
    if (!isInitial) {
      void fetchOffersBadge()
    }
    const onRefresh = () => {
      void fetchOffersBadge()
    }
    window.addEventListener(OFFERS_BADGE_REFRESH_EVENT, onRefresh)
    return () => {
      if (timer != null) window.clearTimeout(timer)
      window.removeEventListener(OFFERS_BADGE_REFRESH_EVENT, onRefresh)
    }
  }, [fetchOffersBadge, pathname])

  useEffect(() => {
    const fetchStarCount = async () => {
      try {
        const res = await fetch(`${API_BASE}/api/scoring/explore/platforms`, { cache: 'no-store' })
        if (!res.ok) return
        const data = await res.json().catch(() => ({}))
        if (typeof data.starredCount === 'number') {
          setStarredCount(data.starredCount)
        }
      } catch {}
    }
    void fetchStarCount()
    const onStarsChanged = (ev: Event) => {
      const custom = ev as CustomEvent<number | null>
      if (typeof custom.detail === 'number') {
        setStarredCount(custom.detail)
      } else {
        void fetchStarCount()
      }
    }
    window.addEventListener(STARS_CHANGED_EVENT, onStarsChanged)
    return () => window.removeEventListener(STARS_CHANGED_EVENT, onStarsChanged)
  }, [])

  useEffect(() => {
    setMounted(true)
    try {
      const seen = window.localStorage.getItem(SEEN_CHANGELOG_VERSION_KEY)
      if (seen !== BRAND.version) {
        setHasUnreadRelease(true)
      }
    } catch {}
  }, [])

  const openChangelog = useCallback(() => {
    setChangelogOpen(true)
    setHasUnreadRelease(false)
    try {
      window.localStorage.setItem(SEEN_CHANGELOG_VERSION_KEY, BRAND.version)
    } catch {}
  }, [])

  useEffect(() => {
    const onOpenModal = () => openChangelog()
    const onStatusChanged = (ev: Event) => {
      const custom = ev as CustomEvent<UpdateStatusDto | null>
      if (custom.detail) {
        syncUpdateStatus(custom.detail, false)
      }
    }
    window.addEventListener(OPEN_UPDATE_MODAL_EVENT, onOpenModal)
    window.addEventListener(UPDATE_STATUS_CHANGED_EVENT, onStatusChanged)
    return () => {
      window.removeEventListener(OPEN_UPDATE_MODAL_EVENT, onOpenModal)
      window.removeEventListener(UPDATE_STATUS_CHANGED_EVENT, onStatusChanged)
    }
  }, [openChangelog, syncUpdateStatus])

  useEffect(() => {
    if (!themeMenuOpen) return
    const onPointerDown = (e: PointerEvent) => {
      if (e.target instanceof Node && !themeMenuRef.current?.contains(e.target)) {
        setThemeMenuOpen(false)
      }
    }
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setThemeMenuOpen(false)
    }
    document.addEventListener('pointerdown', onPointerDown)
    document.addEventListener('keydown', onKeyDown)
    return () => {
      document.removeEventListener('pointerdown', onPointerDown)
      document.removeEventListener('keydown', onKeyDown)
    }
  }, [themeMenuOpen])

  // 1. 轻量健康检查（首屏错峰 600ms，之后每 30 秒一次，避免启动瞬间抢占 HTTP/1.1 连接槽）
  useEffect(() => {
    let firstCheck = true
    const check = async () => {
      if (checkingRef.current) return
      checkingRef.current = true
      const isInitialRun = firstCheck
      firstCheck = false
      const baseUrl = API_BASE
      const signal = AbortSignal.timeout(3000)
      try {
        let res = await fetch(`${baseUrl}/api/health`, { signal })
        if (res.status === 404) {
          res = await fetch(`${baseUrl}/actuator/health`, { signal })
        }
        if (!res.ok) throw new Error(`status ${res.status}`)
        const data = await res.json()
        const statusRaw = String(data.status || data.state || '').toUpperCase()
        if (statusRaw === 'UP' || statusRaw === 'HEALTHY') {
          setHealth('up')
        } else if (statusRaw === 'DEGRADED' || statusRaw === 'WARN') {
          setHealth('degraded')
        } else {
          setHealth('down')
        }
        if (typeof data.version === 'string' && data.version.trim()) {
          setBackendVersion(data.version.trim())
        }
        if (typeof data.buildTime === 'string' && data.buildTime.trim()) {
          setBackendBuildTime(data.buildTime.trim())
        }
        const detectedRunMode =
          typeof data.runMode === 'string' && data.runMode.trim() ? data.runMode.trim().toUpperCase() : null
        if (detectedRunMode) {
          backendRunModeRef.current = detectedRunMode
          setBackendRunMode(detectedRunMode)
        }
        if (detectedRunMode !== 'SERVER' && authStatus?.runMode !== 'SERVER') {
          const upd = await fetchUpdateStatus(signal)
          if (upd) {
            syncUpdateStatus(upd)
          }
        } else if (authPhase === 'unlocked') {
          void fetchRemoteBrowserStatus(signal).then((st) => {
            if (st) {
              setRemoteBrowserStatus(st)
            }
          })
        }
        if (!isInitialRun) {
          void fetchOffersBadge()
        }
      } catch {
        setHealth('unknown')
      } finally {
        checkingRef.current = false
      }
    }

    const startupTimer = window.setTimeout(() => {
      void check()
    }, 600)
    // 后端启动 5 秒后执行静默更新检查，前端在第 8 秒补拉一次更新状态，避免干等 30 秒轮询（SERVER 模式跳过）
    const fastUpdateTimer = window.setTimeout(async () => {
      if (backendRunModeRef.current === 'SERVER' || authStatus?.runMode === 'SERVER') return
      try {
        const upd = await fetchUpdateStatus(AbortSignal.timeout(3000))
        if (upd) {
          syncUpdateStatus(upd)
        }
      } catch {
        // 静默忽略
      }
    }, 8000)
    const interval = setInterval(check, 30000)
    return () => {
      window.clearTimeout(startupTimer)
      window.clearTimeout(fastUpdateTimer)
      clearInterval(interval)
    }
  }, [syncUpdateStatus, fetchOffersBadge, authStatus?.runMode, authPhase])

  // 1.5 检测容器内单端口认证远程浏览器画布是否可用（仅 SERVER 模式解锁后查询，桌面/开发态零请求开销）
  useEffect(() => {
    if (authPhase !== 'unlocked') return
    const isServer = authStatus?.runMode === 'SERVER' || backendRunMode === 'SERVER'
    if (!isServer) return
    let active = true
    void fetchRemoteBrowserStatus().then((st) => {
      if (active && st) {
        setRemoteBrowserStatus(st)
      }
    })
    return () => {
      active = false
    }
  }, [authPhase, authStatus?.runMode, backendRunMode])

  // 2. 订阅全局工作台 SSE（复用单条连接同步平台登录态 + AI 深度分析队列摘要，释放 1 条常驻 HTTP/1.1 槽位）
  useEffect(() => {
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') return
    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            try {
              const p = JSON.parse(event.data)
              setLoginMap({
                boss: {
                  isLoggedIn: Boolean(p.bossLoggedIn),
                  checked: Boolean(p.bossChecked ?? p.bossLoggedIn),
                  savedSession: Boolean(p.bossSavedSession),
                },
                liepin: {
                  isLoggedIn: Boolean(p.liepinLoggedIn),
                  checked: Boolean(p.liepinChecked ?? p.liepinLoggedIn),
                  savedSession: Boolean(p.liepinSavedSession),
                },
                '51job': {
                  isLoggedIn: Boolean(p.job51LoggedIn),
                  checked: Boolean(p.job51Checked ?? p.job51LoggedIn),
                  savedSession: Boolean(p.job51SavedSession),
                },
                zhilian: {
                  isLoggedIn: Boolean(p.zhilianLoggedIn),
                  checked: Boolean(p.zhilianChecked ?? p.zhilianLoggedIn),
                  savedSession: Boolean(p.zhilianSavedSession),
                },
                wpin: {
                  isLoggedIn: Boolean(p.wpinLoggedIn),
                  checked: Boolean(p.wpinChecked ?? p.wpinLoggedIn),
                  savedSession: Boolean(p.wpinSavedSession),
                },
                gxrc: {
                  isLoggedIn: Boolean(p.gxrcLoggedIn),
                  checked: Boolean(p.gxrcChecked ?? p.gxrcLoggedIn),
                  savedSession: Boolean(p.gxrcSavedSession),
                },
              })
            } catch {}
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const p = JSON.parse(event.data)
              if (p?.platform) {
                const logged = Boolean(p.isLoggedIn)
                setLoginMap((prev) => ({
                  ...prev,
                  [String(p.platform)]: {
                    isLoggedIn: logged,
                    checked: true,
                    savedSession: logged ? false : Boolean(p.savedSession),
                  },
                }))
              }
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })
    return () => client.close()
  }, [])

  const platformItems = [
    {
      code: 'boss',
      href: '/boss',
      label: 'Boss直聘',
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      indicatorColor: 'bg-primary',
    },
    {
      code: 'zhilian',
      href: '/zhilian',
      label: '智联招聘',
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      indicatorColor: 'bg-primary',
    },
    {
      code: 'liepin',
      href: '/liepin',
      label: '猎聘',
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      indicatorColor: 'bg-primary',
    },
    {
      code: '51job',
      href: '/51job',
      label: '51job',
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      indicatorColor: 'bg-primary',
      requiresLogin: true,
    },
    {
      code: 'soe',
      href: '/soe',
      label: '央国企招聘',
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      indicatorColor: 'bg-primary',
      requiresLogin: false,
    },
    {
      code: 'wpin',
      href: '/wpin',
      label: '外聘网',
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      indicatorColor: 'bg-primary',
      requiresLogin: true,
      overseas: true,
    },
    {
      code: 'gxrc',
      href: '/gxrc',
      label: '广西人才网',
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      indicatorColor: 'bg-primary',
      requiresLogin: true,
    },
  ]
  const visiblePlatformItems = platformItems.filter(
    (item) => !hiddenPlatforms.includes(normalizePlatformId(item.code))
  )
  const hiddenPlatformItems = platformItems.filter((item) =>
    hiddenPlatforms.includes(normalizePlatformId(item.code))
  )
  const effectiveVisiblePlatformItems =
    visiblePlatformItems.length > 0 ? visiblePlatformItems : platformItems
  const isCurrentPathInHidden = hiddenPlatformItems.some(
    (item) => pathname === item.href || pathname.startsWith(item.href + '/')
  )
  const showHiddenList = hiddenGroupExpanded || isCurrentPathInHidden

  const settingsItems = [
    {
      href: '/queues',
      label: '任务中心',
      icon: ListChecks,
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      iconColor: 'text-slate-500 dark:text-slate-400 group-hover:text-foreground',
      indicatorColor: 'bg-primary',
    },
    {
      href: '/preferences',
      label: '求职意向',
      icon: SlidersHorizontal,
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      iconColor: 'text-slate-500 dark:text-slate-400 group-hover:text-foreground',
      indicatorColor: 'bg-primary',
    },
    {
      href: '/resumes',
      label: '简历中心',
      icon: FileText,
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      iconColor: 'text-slate-500 dark:text-slate-400 group-hover:text-foreground',
      indicatorColor: 'bg-primary',
    },
    {
      href: '/notifications',
      label: '消息推送',
      icon: Bell,
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      iconColor: 'text-slate-500 dark:text-slate-400 group-hover:text-foreground',
      indicatorColor: 'bg-primary',
    },
    {
      href: '/env-config',
      label: '设置',
      icon: Settings2,
      activeStyle: 'bg-primary/10 text-primary shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]',
      iconColor: 'text-slate-500 dark:text-slate-400 group-hover:text-foreground',
      indicatorColor: 'bg-primary',
    },
  ]

  const healthMeta =
    health === 'up'
      ? { dot: 'bg-emerald-500', label: '正常' }
      : health === 'degraded'
      ? { dot: 'bg-amber-500', label: '降级' }
      : health === 'down'
      ? { dot: 'bg-rose-500', label: '异常' }
      : { dot: 'bg-slate-400', label: '连线' }

  const isHomeActive = pathname === '/'
  const isMarketActive = pathname === '/market' || pathname.startsWith('/market/')
  const isExploreActive = pathname === '/explore' || pathname.startsWith('/explore/')
  const isOffersActive = pathname === '/offers' || pathname.startsWith('/offers/')

  return (
    <aside
      className={`zeqi-sidebar fixed left-0 top-0 z-50 flex h-screen flex-col border-r border-[#d7e0ec] dark:border-white/[0.11] bg-[#fafbfd]/95 dark:bg-[#0e131d] backdrop-blur-xl shadow-[1px_0_12px_rgba(15,23,42,0.04)] dark:shadow-none transition-[width] duration-200 ease-out ${
        collapsed ? 'w-[72px]' : 'w-60'
      }`}
    >
      {/* 1. 极简品牌头 + 开源徽章 + 在线状态胶囊 + 一键折叠 */}
      <div
        className={`shrink-0 border-b border-slate-200/75 dark:border-white/10 ${
          collapsed ? 'flex flex-col items-center gap-2 px-2 py-3.5' : 'px-3.5 py-3.5'
        }`}
      >
        {collapsed ? (
          <>
            <Tooltip content={`${BRAND.name} ${BRAND.englishName} · ${BRAND.slogan}`} side="right">
              <Link
                href="/"
                prefetch={false}
                aria-label={`${BRAND.name}主页`}
                className="group flex items-center justify-center"
              >
                <BrandLogo
                  size={36}
                  className="rounded-xl shadow-sm transition-transform duration-150 group-hover:scale-105"
                />
              </Link>
            </Tooltip>
            <PresenceStatusBadge collapsed />
            <div className="flex flex-col items-center gap-1 shrink-0">
              <Tooltip content="访问择栖 GitHub 开源仓库（免费开源 · 欢迎 Star）" side="right">
                <a
                  href={BRAND.repoUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  aria-label="访问择栖 GitHub 开源仓库"
                  className="inline-flex h-7 w-7 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-primary transition-colors"
                >
                  <svg
                    viewBox="0 0 24 24"
                    fill="currentColor"
                    aria-hidden="true"
                    className="h-3.5 w-3.5"
                  >
                    <path d="M12 2C6.477 2 2 6.484 2 12.017c0 4.425 2.865 8.18 6.839 9.504.5.092.682-.217.682-.483 0-.237-.008-.868-.013-1.703-2.782.605-3.369-1.343-3.369-1.343-.454-1.158-1.11-1.466-1.11-1.466-.908-.62.069-.608.069-.608 1.003.07 1.53 1.032 1.53 1.032.892 1.53 2.341 1.088 2.91.832.092-.647.35-1.088.636-1.338-2.22-.253-4.555-1.113-4.555-4.951 0-1.093.39-1.988 1.029-2.688-.103-.253-.446-1.272.098-2.65 0 0 .84-.27 2.75 1.026A9.564 9.564 0 0 1 12 6.844a9.59 9.59 0 0 1 2.504.337c1.909-1.296 2.747-1.027 2.747-1.027.546 1.379.202 2.398.1 2.651.64.7 1.028 1.595 1.028 2.688 0 3.848-2.339 4.695-4.566 4.943.359.309.678.92.678 1.855 0 1.338-.012 2.419-.012 2.747 0 .268.18.58.688.482A10.02 10.02 0 0 0 22 12.017C22 6.484 17.522 2 12 2Z" />
                  </svg>
                </a>
              </Tooltip>
              {onToggleCollapse && (
                <Tooltip content="展开导航栏" side="right">
                  <button
                    type="button"
                    onClick={onToggleCollapse}
                    aria-label="展开导航栏"
                    className="inline-flex h-7 w-7 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-700 dark:hover:text-slate-200 transition-colors"
                  >
                    <PanelLeftOpen className="h-4 w-4" />
                  </button>
                </Tooltip>
              )}
            </div>
          </>
        ) : (
          <div className="space-y-1.5">
            {/* 第一行：品牌字标 + 在线状态胶囊 + 锁屏 / 折叠 */}
            <div className="flex items-center justify-between gap-1.5">
              <div className="flex items-center gap-1.5 min-w-0">
                <Link
                  href="/"
                  prefetch={false}
                  className="group flex items-center gap-1.5 min-w-0"
                >
                  <span className="celadon-serif truncate text-[19px] font-bold tracking-[0.2em] text-slate-900 dark:text-white leading-none">
                    {BRAND.name}
                  </span>
                  <span
                    aria-hidden="true"
                    className="celadon-only-flex h-[17px] w-[17px] shrink-0 items-center justify-center rounded-[3px] bg-[#c84b37] text-[10px] font-bold text-[#fff8f6] shadow-[inset_0_0_0_1px_rgba(255,255,255,0.28)] leading-none"
                    style={{ fontFamily: '"Songti SC", "Noto Serif SC", "STSong", Georgia, serif' }}
                  >
                    栖
                  </span>
                  <span className="celadon-hide inline-flex items-center rounded-md bg-teal-500/12 px-1.5 py-0.5 text-[10px] font-semibold tracking-wider text-teal-700 dark:text-teal-300 leading-none">
                    {BRAND.englishName}
                  </span>
                </Link>
                <PresenceStatusBadge collapsed={false} />
              </div>

              <div className="flex items-center gap-0.5 shrink-0">
                {authStatus?.lockEnabled && authStatus?.authenticated && (
                  <Tooltip content="立即锁屏：离开工位时一键锁定工作台" side="right">
                    <button
                      type="button"
                      onClick={() => void lockNow()}
                      aria-label="立即锁定工作台"
                      className="inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-700 dark:hover:text-slate-200 transition-colors cursor-pointer"
                    >
                      <Lock className="h-3.5 w-3.5" />
                    </button>
                  </Tooltip>
                )}

                {onToggleCollapse && (
                  <Tooltip content="折叠导航栏（扩大表格/地图视野）" side="right">
                    <button
                      type="button"
                      onClick={onToggleCollapse}
                      aria-label="折叠导航栏"
                      className="inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-700 dark:hover:text-slate-200 transition-colors"
                    >
                      <PanelLeftClose className="h-4 w-4" />
                    </button>
                  </Tooltip>
                )}
              </div>
            </div>

            {/* 第二行：品牌标语 + 无边框极简 GitHub 开源微链 */}
            <div className="flex items-center justify-between gap-2">
              <span className="truncate text-[11px] tracking-wide text-slate-500 dark:text-slate-400">
                {BRAND.slogan}
              </span>
              <Tooltip content="访问择栖 GitHub 开源仓库（免费开源 · 欢迎 Star）" side="right">
                <a
                  href={BRAND.repoUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  aria-label="访问择栖 GitHub 开源仓库"
                  className="group/gh inline-flex shrink-0 items-center gap-1 text-[11px] font-medium text-slate-400 dark:text-slate-500 hover:text-primary transition-colors leading-none"
                >
                  <svg
                    viewBox="0 0 24 24"
                    fill="currentColor"
                    aria-hidden="true"
                    className="h-3 w-3 shrink-0 opacity-85 group-hover/gh:opacity-100"
                  >
                    <path d="M12 2C6.477 2 2 6.484 2 12.017c0 4.425 2.865 8.18 6.839 9.504.5.092.682-.217.682-.483 0-.237-.008-.868-.013-1.703-2.782.605-3.369-1.343-3.369-1.343-.454-1.158-1.11-1.466-1.11-1.466-.908-.62.069-.608.069-.608 1.003.07 1.53 1.032 1.53 1.032.892 1.53 2.341 1.088 2.91.832.092-.647.35-1.088.636-1.338-2.22-.253-4.555-1.113-4.555-4.951 0-1.093.39-1.988 1.029-2.688-.103-.253-.446-1.272.098-2.65 0 0 .84-.27 2.75 1.026A9.564 9.564 0 0 1 12 6.844a9.59 9.59 0 0 1 2.504.337c1.909-1.296 2.747-1.027 2.747-1.027.546 1.379.202 2.398.1 2.651.64.7 1.028 1.595 1.028 2.688 0 3.848-2.339 4.695-4.566 4.943.359.309.678.92.678 1.855 0 1.338-.012 2.419-.012 2.747 0 .268.18.58.688.482A10.02 10.02 0 0 0 22 12.017C22 6.484 17.522 2 12 2Z" />
                  </svg>
                  <span>GitHub</span>
                  <ArrowUpRight className="h-2.5 w-2.5 shrink-0 opacity-60 transition-transform group-hover/gh:translate-x-[1px] group-hover/gh:-translate-y-[1px] group-hover/gh:opacity-100" />
                </a>
              </Tooltip>
            </div>
          </div>
        )}
      </div>

      {/* 2. 中部主导航区：底层按当前皮肤按需挂载水墨/立绘底图（避免未激活主题在首屏下载多余大图） */}
      <div className="relative flex-1 min-h-0 overflow-hidden">
        {!collapsed && mounted && (theme || 'celadon') === 'celadon' && (
          <div
            aria-hidden="true"
            className="celadon-only-flex sidebar-crane-bg pointer-events-none select-none absolute inset-x-0 bottom-0 z-0 items-end justify-center overflow-hidden"
          >
            <img
              src="/celadon-crane.png"
              alt=""
              loading="lazy"
              draggable={false}
              className="w-[228px] max-w-none object-contain object-bottom pb-1 opacity-[0.9]"
            />
          </div>
        )}

        {!collapsed && mounted && theme === 'whale' && (
          <div
            aria-hidden="true"
            className="whale-only-flex pointer-events-none select-none absolute inset-x-0 bottom-0 z-0 items-end justify-center overflow-hidden"
          >
            <img
              src="/whale-maid.webp"
              alt=""
              loading="lazy"
              draggable={false}
              className="w-[198px] max-w-none object-contain object-bottom pb-1 opacity-[0.9]"
            />
          </div>
        )}

        <nav className="relative z-10 h-full overflow-y-auto">
          <div className={`relative ${collapsed ? 'px-2 py-2.5' : 'px-3 pt-2.5 pb-6'}`}>
            {!collapsed && (
              <>
                <div aria-hidden="true" className="celadon-only sidebar-nav-backdrop" />
                <div aria-hidden="true" className="whale-only sidebar-whale-backdrop" />
              </>
            )}
            <div className="relative z-10 space-y-2.5">
        {/* 总览主页、市场行情（查）与面试 Offer 决策（研） */}
        <div className="space-y-0.5">
          <Tooltip content={collapsed ? '总览主页' : undefined} side="right" asBlock>
            <Link
              href="/"
              prefetch={false}
              aria-label={collapsed ? '总览主页' : undefined}
              className={`group relative flex items-center rounded-xl transition-all duration-150 ${
                collapsed ? 'justify-center h-10 w-full' : 'gap-2.5 px-3 py-2'
              } ${
                isHomeActive
                  ? 'bg-primary/10 text-primary font-semibold shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]'
                  : 'text-slate-700 dark:text-slate-300 hover:bg-slate-100/90 dark:hover:bg-white/[0.06] font-medium'
              }`}
            >
              {isHomeActive && !collapsed && (
                <span className="celadon-nav-bar absolute left-0 top-1/2 -translate-y-1/2 h-5 w-[3px] rounded-r-full bg-primary" />
              )}
              <LayoutDashboard
                className={`h-[18px] w-[18px] shrink-0 transition-transform group-hover:scale-105 ${
                  isHomeActive ? 'text-primary' : 'text-slate-500 dark:text-slate-400'
                }`}
              />
              {!collapsed && <span className="truncate text-[13.5px]">总览主页</span>}
            </Link>
          </Tooltip>

          <Tooltip content={collapsed ? '市场行情（跨平台聚合大盘）' : undefined} side="right" asBlock>
            <Link
              href="/market"
              prefetch={false}
              aria-label={collapsed ? '市场行情' : undefined}
              className={`group relative flex items-center rounded-xl transition-all duration-150 ${
                collapsed ? 'justify-center h-10 w-full' : 'gap-2.5 px-3 py-2'
              } ${
                isMarketActive
                  ? 'bg-primary/10 text-primary font-semibold shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]'
                  : 'text-slate-700 dark:text-slate-300 hover:bg-slate-100/90 dark:hover:bg-white/[0.06] font-medium'
              }`}
            >
              {isMarketActive && !collapsed && (
                <span className="celadon-nav-bar absolute left-0 top-1/2 -translate-y-1/2 h-5 w-[3px] rounded-r-full bg-primary" />
              )}
              <TrendingUp
                className={`h-[18px] w-[18px] shrink-0 transition-transform group-hover:scale-105 ${
                  isMarketActive ? 'text-primary' : 'text-slate-500 dark:text-slate-400'
                }`}
              />
              {!collapsed && <span className="truncate text-[13.5px]">市场行情</span>}
            </Link>
          </Tooltip>

          <Tooltip
            content={
              collapsed
                ? `探索寻岗（跨平台定向搜索、AI 方向探索与我关注的岗位${starredCount > 0 ? ` · 已关注 ${starredCount}` : ''}）`
                : undefined
            }
            side="right"
            asBlock
          >
            <Link
              href="/explore"
              prefetch={false}
              aria-label={collapsed ? '探索寻岗' : undefined}
              className={`group relative flex items-center rounded-xl transition-all duration-150 ${
                collapsed ? 'justify-center h-10 w-full' : 'gap-2.5 px-3 py-2'
              } ${
                isExploreActive
                  ? 'bg-primary/10 text-primary font-semibold shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]'
                  : 'text-slate-700 dark:text-slate-300 hover:bg-slate-100/90 dark:hover:bg-white/[0.06] font-medium'
              }`}
            >
              {isExploreActive && !collapsed && (
                <span className="celadon-nav-bar absolute left-0 top-1/2 -translate-y-1/2 h-5 w-[3px] rounded-r-full bg-primary" />
              )}
              <Compass
                className={`h-[18px] w-[18px] shrink-0 transition-transform group-hover:scale-105 ${
                  isExploreActive ? 'text-primary' : 'text-slate-500 dark:text-slate-400'
                }`}
              />
              {!collapsed && (
                <>
                  <span className="flex-1 truncate text-[13.5px]">探索寻岗</span>
                  {starredCount > 0 && (
                    <span className="shrink-0 rounded-full border border-amber-500/25 bg-amber-500/12 px-1.5 py-0.2 text-[10.5px] font-semibold leading-4 text-amber-800 dark:text-amber-300 tabular-nums">
                      {starredCount > 99 ? '99+' : starredCount}
                    </span>
                  )}
                </>
              )}
            </Link>
          </Tooltip>

          {(() => {
            const badgeNum = offersBadge?.badgeNumber ?? 0
            const badgeTone = offersBadge?.badgeTone ?? 'none'
            const isUrgent = badgeTone === 'urgent' && badgeNum > 0
            const isNormal = badgeTone === 'normal' && badgeNum > 0
            const badgeTip =
              offersBadge?.tooltipSummary || '面试与 Offer（一手情报、谈薪与多 Offer 决策）'
            const badgeText = badgeNum > 99 ? '99+' : String(badgeNum)
            return (
              <Tooltip content={collapsed || badgeNum > 0 ? badgeTip : undefined} side="right" asBlock>
                <Link
                  href="/offers"
                  prefetch={false}
                  aria-label={collapsed ? badgeTip : undefined}
                  className={`group relative flex items-center rounded-xl transition-all duration-150 ${
                    collapsed ? 'justify-center h-10 w-full' : 'gap-2.5 px-3 py-2'
                  } ${
                    isOffersActive
                      ? 'bg-primary/10 text-primary font-semibold shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.16)]'
                      : 'text-slate-700 dark:text-slate-300 hover:bg-slate-100/90 dark:hover:bg-white/[0.06] font-medium'
                  }`}
                >
                  {isOffersActive && !collapsed && (
                    <span className="celadon-nav-bar absolute left-0 top-1/2 -translate-y-1/2 h-5 w-[3px] rounded-r-full bg-primary" />
                  )}
                  <span className="relative inline-flex shrink-0">
                    <Scale
                      className={`h-[18px] w-[18px] transition-transform group-hover:scale-105 ${
                        isOffersActive ? 'text-primary' : 'text-slate-500 dark:text-slate-400'
                      }`}
                    />
                    {collapsed && (isUrgent || isNormal) && (
                      <span
                        className={`absolute -top-0.5 -right-0.5 h-2 w-2 rounded-full ring-2 ring-white dark:ring-[#121722] ${
                          isUrgent ? 'bg-rose-500' : 'bg-amber-500'
                        }`}
                      />
                    )}
                  </span>
                  {!collapsed && (
                    <>
                      <span className="flex-1 truncate text-[13.5px]">面试与 Offer</span>
                      {isUrgent && (
                        <span className="shrink-0 rounded-full bg-rose-500 px-1.5 py-0.2 text-[10.5px] font-bold leading-4 text-white tabular-nums shadow-xs">
                          {badgeText}
                        </span>
                      )}
                      {!isUrgent && isNormal && (
                        <span className="shrink-0 rounded-full border border-amber-500/25 bg-amber-500/15 px-1.5 py-0.2 text-[10.5px] font-semibold leading-4 text-amber-800 dark:text-amber-300 tabular-nums">
                          {badgeText}
                        </span>
                      )}
                    </>
                  )}
                </Link>
              </Tooltip>
            )
          })()}
        </div>

        {/* 招聘平台分组 */}
        <div className="space-y-0.5">
          {!collapsed ? (
            <div className="px-3 pb-1 text-[11px] font-semibold tracking-wider text-slate-400 dark:text-slate-500">
              招聘平台
            </div>
          ) : (
            <div className="mx-auto my-1 h-px w-6 bg-slate-200/80 dark:bg-white/10" />
          )}

          {effectiveVisiblePlatformItems.map((item) => {
            const isActive = pathname === item.href || pathname.startsWith(item.href + '/')
            const loginRequired = item.requiresLogin !== false
            const login = loginMap[item.code]
            const normCode = normalizePlatformId(item.code)
            const canHide = !collapsed && effectiveVisiblePlatformItems.length > 1
            const isToggling = togglingPlatformCode === normCode

            const dotClass = !loginRequired
              ? 'bg-teal-500'
              : login?.isLoggedIn
              ? 'bg-emerald-500'
              : login && !login.checked
              ? 'bg-sky-400 animate-pulse'
              : login?.savedSession
              ? 'bg-teal-500'
              : 'bg-slate-300 dark:bg-slate-600'

            const overseasNote = item.overseas ? '（海外/驻外招聘，支持按大洲与国家多选）' : ''
            const statusTip = !loginRequired
              ? `${item.label}：公开官方源，免登录开箱即用`
              : login?.isLoggedIn
              ? `${item.label}${overseasNote}：已登录`
              : login && !login.checked
              ? `${item.label}${overseasNote}：正在检测登录状态`
              : login?.savedSession
              ? `${item.label}${overseasNote}：已缓存登录凭证（抓岗浏览器待命，按需唤醒）`
              : `${item.label}${overseasNote}：未登录`

            const showPill = !loginRequired || Boolean(login?.isLoggedIn || login?.savedSession || (login && !login.checked))
            const showOverseasBadge = Boolean(item.overseas && !showPill)

            return (
              <div key={item.href} className="group/row relative">
                <Tooltip
                  side="right"
                  asBlock
                  content={collapsed ? statusTip : undefined}
                >
                  <Link
                    href={item.href}
                    prefetch={false}
                    aria-label={collapsed ? statusTip : undefined}
                    className={`group relative flex items-center rounded-xl transition-all duration-150 ${
                      collapsed ? 'justify-center h-10 w-full' : 'gap-2.5 px-3 py-[7px]'
                    } ${
                      isActive
                        ? `${item.activeStyle} font-semibold`
                        : 'text-slate-800 dark:text-slate-100 hover:bg-slate-100/90 dark:hover:bg-white/[0.06] font-medium'
                    }`}
                  >
                    {isActive && !collapsed && (
                      <span
                        className={`celadon-nav-bar absolute left-0 top-1/2 -translate-y-1/2 h-5 w-[3px] rounded-r-full ${item.indicatorColor}`}
                      />
                    )}

                    <PlatformBrandLogo
                      platform={item.code}
                      className="h-[22px] w-[22px] rounded-[6px] shrink-0 transition-transform group-hover:scale-105"
                    />

                    {activePlatforms.has(normCode) && <span className="absolute right-1 top-1 h-2 w-2 rounded-full bg-primary ring-2 ring-card" role="status" aria-label={item.label + '正在运行'} />}
                    {!collapsed && (
                      <>
                        <span className="truncate text-[13.5px] flex-1">{item.label}</span>
                        {showPill ? (
                          <Tooltip content={statusTip} side="right">
                            <span
                              className={`inline-flex items-center gap-1 rounded-full px-1.5 py-0.5 text-[10px] font-medium shrink-0 transition-opacity ${
                                canHide ? 'group-hover/row:opacity-0' : ''
                              } ${
                                !loginRequired
                                  ? 'bg-teal-500/12 text-teal-700 dark:text-teal-300'
                                  : login?.isLoggedIn
                                  ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                                  : login?.savedSession
                                  ? 'bg-teal-500/12 text-teal-700 dark:text-teal-300'
                                  : 'bg-slate-100/90 dark:bg-white/[0.08] text-slate-600 dark:text-slate-300'
                              }`}
                            >
                              <span className={`h-1.5 w-1.5 rounded-full ${dotClass}`} />
                              {!loginRequired ? '免登录' : login?.isLoggedIn ? '在线' : login && !login.checked ? '检测' : '待命'}
                            </span>
                          </Tooltip>
                        ) : showOverseasBadge ? (
                          <Tooltip content={statusTip} side="right">
                            <span
                              className={`inline-flex items-center rounded-full bg-sky-500/10 text-sky-700 dark:text-sky-300 px-1.5 py-0.5 text-[10px] font-medium shrink-0 transition-opacity ${
                                canHide ? 'group-hover/row:opacity-0' : ''
                              }`}
                            >
                              海外
                            </span>
                          </Tooltip>
                        ) : null}
                      </>
                    )}

                    {collapsed && showPill && (
                      <span
                        className={`absolute right-2 top-2 h-2 w-2 rounded-full ring-2 ring-white dark:ring-neutral-950 ${dotClass}`}
                      />
                    )}
                  </Link>
                </Tooltip>

                {canHide && (
                  <div className="absolute right-2 top-1/2 -translate-y-1/2 z-10 opacity-0 group-hover/row:opacity-100 focus-within:opacity-100 transition-opacity">
                    <Tooltip content={`将「${item.label}」收进已隐藏平台`} side="right">
                      <button
                        type="button"
                        disabled={isToggling}
                        aria-label={`收起 ${item.label}`}
                        onClick={(e) => {
                          e.preventDefault()
                          e.stopPropagation()
                          void toggleSidebarPlatformHidden(item.code, true)
                        }}
                        className="inline-flex h-6 w-6 items-center justify-center rounded-md text-slate-400 hover:bg-slate-200/80 hover:text-slate-700 dark:hover:bg-white/10 dark:hover:text-slate-200 cursor-pointer"
                      >
                        <EyeOff className="h-3.5 w-3.5" />
                      </button>
                    </Tooltip>
                  </div>
                )}
              </div>
            )
          })}

          {!collapsed && hiddenPlatformItems.length > 0 && (
            <div className="pt-1">
              <button
                type="button"
                aria-expanded={showHiddenList}
                onClick={() => setHiddenGroupExpanded((v) => !v)}
                className="flex w-full items-center justify-between rounded-xl px-3 py-1.5 text-[11.5px] font-medium text-slate-400 hover:bg-slate-100/80 hover:text-slate-600 dark:text-slate-500 dark:hover:bg-white/[0.05] dark:hover:text-slate-300 transition-colors cursor-pointer"
              >
                <span className="inline-flex items-center gap-1.5">
                  <EyeOff className="h-3.5 w-3.5" />
                  已隐藏平台（{hiddenPlatformItems.length}）
                </span>
                {showHiddenList ? (
                  <ChevronDown className="h-3.5 w-3.5" />
                ) : (
                  <ChevronRight className="h-3.5 w-3.5" />
                )}
              </button>
              {showHiddenList && (
                <div className="mt-1 space-y-0.5 pl-2">
                  {hiddenPlatformItems.map((item) => {
                    const isActive = pathname === item.href || pathname.startsWith(item.href + '/')
                    const normCode = normalizePlatformId(item.code)
                    const isToggling = togglingPlatformCode === normCode
                    return (
                      <div key={item.href} className="group/hidden relative">
                        <Link
                          href={item.href}
                          prefetch={false}
                          className={`flex items-center gap-2 rounded-xl px-2.5 py-1.5 pr-8 text-xs transition-colors ${
                            isActive
                              ? 'bg-primary/10 text-primary font-semibold'
                              : 'text-slate-500 dark:text-slate-400 hover:bg-slate-100/90 dark:hover:bg-white/[0.06] hover:text-slate-800 dark:hover:text-slate-200'
                          }`}
                        >
                          <PlatformBrandLogo
                            platform={item.code}
                            className="h-[18px] w-[18px] rounded-[5px] shrink-0 opacity-85"
                          />
                          <span className="flex-1 truncate">{item.label}</span>
                        </Link>
                        <div className="absolute right-1.5 top-1/2 -translate-y-1/2 z-10 opacity-0 group-hover/hidden:opacity-100 focus-within:opacity-100 transition-opacity">
                          <Tooltip content={`将「${item.label}」移回招聘平台列表`} side="right">
                            <button
                              type="button"
                              disabled={isToggling}
                              aria-label={`恢复显示 ${item.label}`}
                              onClick={(e) => {
                                e.preventDefault()
                                e.stopPropagation()
                                void toggleSidebarPlatformHidden(item.code, false)
                              }}
                              className="inline-flex h-6 w-6 items-center justify-center rounded-md text-slate-400 hover:bg-slate-200/80 hover:text-primary dark:hover:bg-white/10 cursor-pointer"
                            >
                              <Eye className="h-3.5 w-3.5" />
                            </button>
                          </Tooltip>
                        </div>
                      </div>
                    )
                  })}
                </div>
              )}
            </div>
          )}
        </div>

        {/* 个人与设置分组 */}
        <div className="space-y-0.5">
          {!collapsed ? (
            <div className="px-3 pb-1 text-[11px] font-semibold tracking-wider text-slate-400 dark:text-slate-500">
              个人与设置
            </div>
          ) : (
            <div className="mx-auto my-1 h-px w-6 bg-slate-200/80 dark:bg-white/10" />
          )}

          {settingsItems.map((item) => {
            const Icon = item.icon
            const isActive =
              pathname === item.href ||
              pathname.startsWith(item.href + '/') ||
              (item.href === '/env-config' && pathname === '/ai-config')
            return (
              <Tooltip key={item.href} content={collapsed ? item.label : undefined} side="right" asBlock>
                <Link
                  href={item.href}
                  prefetch={false}
                  aria-label={collapsed ? item.label : undefined}
                  className={`group relative flex items-center rounded-xl transition-all duration-150 ${
                    collapsed ? 'justify-center h-10 w-full' : 'gap-2.5 px-3 py-2'
                  } ${
                    isActive
                      ? `${item.activeStyle} font-semibold`
                      : 'text-slate-600 dark:text-slate-300 hover:bg-slate-100/90 dark:hover:bg-white/[0.06] hover:text-slate-900 dark:hover:text-white font-medium'
                  }`}
                >
                  {isActive && !collapsed && (
                    <span
                      className={`celadon-nav-bar absolute left-0 top-1/2 -translate-y-1/2 h-5 w-[3px] rounded-r-full ${item.indicatorColor}`}
                    />
                  )}
                  <Icon
                    className={`h-[17px] w-[17px] shrink-0 transition-transform group-hover:scale-105 ${
                      isActive ? '' : item.iconColor
                    }`}
                  />
                  {!collapsed && <span className="truncate text-[13.5px]">{item.label}</span>}
                  {item.href === '/queues' && needsAction > 0 && <span aria-label={needsAction + ' 项待处理'}
                    className={'rounded-full bg-amber-500/15 px-1.5 text-[11px] font-semibold text-amber-800 dark:text-amber-300 ' +
                      (collapsed ? 'absolute right-0 top-0' : 'ml-auto')}>{needsAction}</span>}
                </Link>
              </Tooltip>
            )
          })}
        </div>

            </div>
          </div>
        </nav>
      </div>

      {/* 3.5 新版本醒目提示条（发现新版本时常驻底栏上方，替代难以察觉的 6px 小圆点） */}
      {updateStatus?.updateAvailable && updateStatus.latestVersion && (
        <div className={collapsed ? 'shrink-0 px-2 pb-2' : 'shrink-0 px-3 pb-2.5'}>
          <Tooltip
            side="right"
            asBlock
            content={`发现新版本 ${formatVersionTag(updateStatus.latestVersion)} · 点击查看更新内容并升级`}
          >
            <button
              type="button"
              onClick={openChangelog}
              aria-label={`发现新版本 ${formatVersionTag(updateStatus.latestVersion)}，点击查看更新`}
              className={`group flex w-full items-center rounded-xl border border-primary/35 bg-primary/10 text-primary hover:bg-primary/15 transition-colors cursor-pointer ${
                collapsed ? 'justify-center h-9' : 'justify-between gap-2 px-2.5 py-2'
              }`}
            >
              <span className="inline-flex items-center gap-1.5 min-w-0">
                <ArrowUpCircle className="h-3.5 w-3.5 shrink-0" />
                {!collapsed && (
                  <span className="truncate text-[11.5px] font-semibold leading-tight">
                    发现新版本 {formatVersionTag(updateStatus.latestVersion)}
                  </span>
                )}
              </span>
              {!collapsed && (
                <span className="shrink-0 rounded-md bg-primary/15 px-1.5 py-0.5 text-[10px] font-semibold leading-none group-hover:bg-primary group-hover:text-primary-foreground transition-colors">
                  去更新
                </span>
              )}
            </button>
          </Tooltip>
        </div>
      )}

      {/* 3.5 SERVER 模式远程浏览器画布快捷入口（展开态独立一行；已启用但 Xvfb/noVNC 故障时保留异常入口以便点击排查） */}
      {mounted && !collapsed && shouldShowRemoteBrowserEntry(remoteBrowserStatus) && (() => {
        const degraded = isRemoteBrowserDegraded(remoteBrowserStatus)
        return (
          <div className="shrink-0 px-2.5 pb-2">
            <button
              type="button"
              onClick={() => requestOpenRemoteBrowser({ title: '远程浏览器扫码画布', allowUnavailable: degraded })}
              aria-label={degraded ? '远程浏览器画布当前异常，点击查看原因与排查建议' : '打开远程浏览器扫码画布'}
              className={`flex w-full items-center justify-between gap-2 rounded-xl border px-3 py-2 text-xs font-medium transition-colors cursor-pointer ${
                degraded
                  ? 'border-amber-500/35 bg-amber-500/[0.08] text-amber-700 dark:text-amber-300 hover:bg-amber-500/[0.15]'
                  : 'border-primary/30 bg-primary/[0.08] text-primary hover:bg-primary/[0.15]'
              }`}
            >
              <span className="flex items-center gap-2 min-w-0">
                <MonitorPlay className="h-4 w-4 shrink-0" />
                <span className="truncate">远程浏览器画布</span>
              </span>
              <span
                className={`shrink-0 rounded-full px-1.5 py-0.5 text-[10px] font-medium leading-none ${
                  degraded
                    ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                    : remoteBrowserStatus?.streamingActive
                    ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                    : 'bg-primary/12 text-primary/80'
                }`}
              >
                {degraded ? '异常' : remoteBrowserStatus?.streamingActive ? '投屏中' : '按需'}
              </span>
            </button>
          </div>
        )
      })()}

      {/* 4. 底部紧凑状态、版本日志入口与主题工具栏 */}
      <div
        className={`shrink-0 border-t border-slate-200/75 dark:border-white/10 ${
          collapsed
            ? 'flex flex-col items-center gap-2 py-3 px-2'
            : 'flex items-center justify-between gap-1 px-2.5 py-2.5'
        }`}
      >
        {(() => {
          const displayVersion = formatVersionTag(backendVersion || BRAND.version)
          const versionMismatch = Boolean(backendVersion && backendVersion !== BRAND.version)
          const hasRemoteUpdate = Boolean(updateStatus?.updateAvailable && updateStatus.latestVersion)
          const hasRollbackNotice = Boolean(updateStatus?.lastOutcome && updateStatus.lastOutcome.status !== 'SUCCESS')
          const showBadgeDot = hasUnreadRelease || versionMismatch || hasRemoteUpdate || hasRollbackNotice
          const latestTitle = CHANGELOG[0]?.title || ''
          const tooltipText = versionMismatch
            ? `后端 ${formatVersionTag(backendVersion)} 与前端 ${formatVersionTag(BRAND.version)} 不一致 · 点击查看版本日志`
            : hasRemoteUpdate && updateStatus?.latestVersion
            ? `发现新版本 ${formatVersionTag(updateStatus.latestVersion)} · 点击查看更新详情`
            : hasRollbackNotice
            ? `上次更新状态提醒 · 点击查看详情`
            : `后端服务：${healthMeta.label} · ${displayVersion}${latestTitle ? `（${latestTitle}）` : ''} · 点击查看更新日志`

          return (
            <Tooltip content={tooltipText} side="right">
              <button
                type="button"
                onClick={openChangelog}
                aria-label={`查看 ${BRAND.name} 版本更新日志（当前 ${displayVersion}）`}
                className={`group flex items-center min-w-0 rounded-lg transition-colors ${
                  collapsed
                    ? 'flex-col gap-1 px-1.5 py-1 hover:bg-slate-100 dark:hover:bg-white/10'
                    : 'gap-2 -ml-1.5 px-1.5 py-1 hover:bg-slate-100/90 dark:hover:bg-white/[0.07]'
                }`}
              >
                <span className="relative flex h-2 w-2 shrink-0">
                  <span className={`h-2 w-2 rounded-full ${healthMeta.dot}`} />
                  {collapsed && showBadgeDot && (
                    <span
                      className={`absolute -right-1 -top-1 h-1.5 w-1.5 rounded-full ${
                        versionMismatch || hasRollbackNotice ? 'bg-amber-500' : 'bg-teal-500'
                      }`}
                    />
                  )}
                </span>
                {collapsed ? (
                  <span className="max-w-full truncate whitespace-nowrap font-mono text-[9.5px] leading-none text-slate-400 dark:text-slate-500 tabular-nums">
                    {displayVersion}
                  </span>
                ) : (
                  <div className="flex items-center gap-1 min-w-0">
                    <span className="whitespace-nowrap shrink-0 text-[11.5px] font-medium text-slate-600 dark:text-slate-300">
                      {healthMeta.label}
                    </span>
                    <span
                      className={`relative inline-flex items-center gap-1 shrink-0 whitespace-nowrap rounded-md border px-1.5 py-0.5 font-mono text-[10px] leading-none tabular-nums transition-colors ${
                        versionMismatch || hasRollbackNotice
                          ? 'border-amber-500/35 bg-amber-500/10 text-amber-700 dark:text-amber-300'
                          : hasRemoteUpdate
                          ? 'border-teal-500/40 bg-teal-500/12 text-teal-700 dark:text-teal-300'
                          : 'border-slate-200/80 dark:border-white/10 bg-slate-100/80 dark:bg-white/[0.06] text-slate-500 dark:text-slate-400 group-hover:border-teal-500/30 group-hover:text-teal-700 dark:group-hover:text-teal-300'
                      }`}
                    >
                      {displayVersion}
                      {showBadgeDot && (
                        <span
                          className={`h-1.5 w-1.5 rounded-full ${
                            versionMismatch || hasRollbackNotice ? 'bg-amber-500' : 'bg-teal-500'
                          }`}
                        />
                      )}
                    </span>
                  </div>
                )}
              </button>
            </Tooltip>
          )
        })()}

        {mounted && (() => {
          const currentThemeId = theme || 'celadon'
          const currentTheme = THEME_OPTIONS.find((t) => t.id === currentThemeId) || THEME_OPTIONS[0]
          return (
            <div className={collapsed ? 'flex flex-col items-center gap-1.5 shrink-0' : 'flex items-center gap-1.5 shrink-0'}>
              {collapsed && shouldShowRemoteBrowserEntry(remoteBrowserStatus) && (() => {
                const degraded = isRemoteBrowserDegraded(remoteBrowserStatus)
                return (
                  <Tooltip
                    content={
                      degraded
                        ? '远程浏览器画布当前异常（虚拟显示或画布组件未就绪），点击查看原因与排查建议'
                        : '打开容器内远程浏览器画布（用于扫码登录商业平台或处理滑块验证）'
                    }
                    side="right"
                  >
                    <button
                      type="button"
                      onClick={() => requestOpenRemoteBrowser({ title: '远程浏览器扫码画布', allowUnavailable: degraded })}
                      aria-label={degraded ? '远程浏览器画布当前异常，点击查看排查建议' : '打开远程浏览器扫码画布'}
                      className={`inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg border transition-colors cursor-pointer ${
                        degraded
                          ? 'border-amber-500/40 bg-amber-500/10 text-amber-700 dark:text-amber-300 hover:bg-amber-500/20'
                          : 'border-primary/35 bg-primary/10 text-primary hover:bg-primary/20'
                      }`}
                    >
                      <MonitorPlay className="h-3.5 w-3.5" />
                    </button>
                  </Tooltip>
                )
              })()}

              <Tooltip
                content={
                  privacyMode
                    ? '隐私模式已开启：个人简历、期望薪资、谈薪复盘与密钥已遮蔽（点击或按 Alt+P 关闭）'
                    : '隐私演示模式：一键遮蔽简历、期望薪资、谈薪复盘与密钥（快捷键 Alt+P）'
                }
                side="right"
              >
                <button
                  type="button"
                  onClick={togglePrivacyMode}
                  aria-label={privacyMode ? '关闭隐私演示模式' : '开启隐私演示模式'}
                  aria-pressed={privacyMode}
                  className={`inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg border transition-colors ${
                    privacyMode
                      ? 'border-amber-500/45 bg-amber-500/12 text-amber-700 dark:text-amber-300 hover:bg-amber-500/20'
                      : 'border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/5 text-slate-500 dark:text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-900 dark:hover:text-white'
                  }`}
                >
                  {privacyMode ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
                </button>
              </Tooltip>

              {collapsed && authStatus?.lockEnabled && authStatus?.authenticated && (
                <Tooltip
                  content="立即锁屏：离开工位时一键锁定工作台，再次进入需输入访问密码"
                  side="right"
                >
                  <button
                    type="button"
                    onClick={() => void lockNow()}
                    aria-label="立即锁定工作台"
                    className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg border border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/5 text-slate-500 dark:text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-900 dark:hover:text-white transition-colors cursor-pointer"
                  >
                    <Lock className="h-3.5 w-3.5" />
                  </button>
                </Tooltip>
              )}

              <div ref={themeMenuRef} className="relative shrink-0">
                <Tooltip
                  content={themeMenuOpen ? undefined : `当前皮肤：${currentTheme.name}（点击切换）`}
                  side="right"
                >
                  <button
                    type="button"
                    onClick={() => setThemeMenuOpen((prev) => !prev)}
                    aria-label={`切换主题皮肤，当前为${currentTheme.name}`}
                    aria-expanded={themeMenuOpen}
                    aria-haspopup="menu"
                    className={`inline-flex h-8 shrink-0 items-center justify-center rounded-lg border border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/5 text-slate-600 dark:text-slate-300 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-900 dark:hover:text-white transition-colors ${
                      collapsed ? 'w-8' : 'gap-1.5 px-2'
                    }`}
                  >
                    {currentTheme.id === 'dark' ? (
                      <Sun className="h-3.5 w-3.5 text-amber-400" />
                    ) : currentTheme.id === 'light' ? (
                      <Moon className="h-3.5 w-3.5 text-indigo-500" />
                    ) : currentTheme.id === 'whale' ? (
                      <ApronWhaleIcon className="h-3.5 w-3.5 text-[#3262ae]" />
                    ) : (
                      <span className={`h-2.5 w-2.5 rounded-full ${currentTheme.dotClass} ring-2 ring-[#196b67]/20`} />
                    )}
                    {!collapsed && (
                      <span className="text-[11px] font-medium leading-none">{currentTheme.short}</span>
                    )}
                  </button>
                </Tooltip>

                {themeMenuOpen && (
                  <div
                    role="menu"
                    aria-label="界面皮肤切换"
                    className={`absolute z-[70] w-48 rounded-xl border border-[#d7e0ec] dark:border-white/15 bg-white dark:bg-[#171d29] p-1.5 shadow-xl ${
                      collapsed ? 'bottom-0 left-full ml-2.5' : 'bottom-10 right-0'
                    }`}
                  >
                    <div className="px-2 py-1 text-[10.5px] font-semibold tracking-wider text-slate-400 dark:text-slate-500">
                      界面皮肤
                    </div>
                    <div className="mt-0.5 space-y-0.5">
                      {THEME_OPTIONS.map((opt) => {
                        const active = currentTheme.id === opt.id
                        return (
                          <button
                            key={opt.id}
                            type="button"
                            role="menuitemradio"
                            aria-checked={active}
                            onClick={() => {
                              setTheme(opt.id)
                              setThemeMenuOpen(false)
                            }}
                            className={`flex w-full items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left transition-colors ${
                              active
                                ? 'bg-primary/10 text-primary'
                                : 'text-slate-700 dark:text-slate-200 hover:bg-slate-100/90 dark:hover:bg-white/[0.06]'
                            }`}
                          >
                            <div className="flex items-center gap-2 min-w-0">
                              <span className={`h-2.5 w-2.5 shrink-0 rounded-full ${opt.dotClass}`} />
                              <div className="min-w-0">
                                <div className="flex items-center gap-1.5 text-xs font-semibold leading-tight">
                                  <span>{opt.name}</span>
                                  {opt.badge && (
                                    <span className="rounded bg-slate-100 dark:bg-white/10 px-1 py-0.5 text-[9.5px] font-medium text-slate-500 dark:text-slate-400 leading-none">
                                      {opt.badge}
                                    </span>
                                  )}
                                </div>
                                <div className="mt-0.5 truncate text-[10px] text-slate-400 dark:text-slate-500">
                                  {opt.desc}
                                </div>
                              </div>
                            </div>
                            {active && <Check className="h-3.5 w-3.5 shrink-0" />}
                          </button>
                        )
                      })}
                    </div>
                  </div>
                )}
              </div>
            </div>
          )
        })()}
      </div>

      <ChangelogModal
        open={changelogOpen}
        onClose={() => setChangelogOpen(false)}
        initialUpdateStatus={updateStatus}
        onUpdateStatusChange={syncUpdateStatus}
        backendMeta={{
          statusLabel: healthMeta.label,
          statusKey: health,
          version: backendVersion,
          buildTime: backendBuildTime,
        }}
      />

      <RemoteBrowserModalHost
        status={remoteBrowserStatus}
        onStatusChange={setRemoteBrowserStatus}
      />
    </aside>
  )
}
