'use client'

import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useId,
  useMemo,
  useRef,
  useState,
} from 'react'
import { useTheme } from 'next-themes'
import {
  AlertCircle,
  ChevronDown,
  Database,
  Eye,
  EyeOff,
  KeyRound,
  Loader2,
  Lock,
  Moon,
  RefreshCw,
  ShieldAlert,
  ShieldCheck,
  Sun,
} from 'lucide-react'
import BrandLogo from '@/app/components/BrandLogo'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { ApronWhaleIcon } from '@/app/components/WhaleThemeArt'
import { Button } from '@/components/ui/button'
import { BRAND } from '@/lib/brand'
import {
  type AuthApiResponse,
  type AuthStatusDto,
  DEFAULT_MAX_PASSWORD_LENGTH,
  DEFAULT_MIN_PASSWORD_LENGTH,
  evaluatePasswordStrength,
  fetchAuthStatus,
  installAuthFetchInterceptor,
  loginAuthPassword,
  logoutAllAuthSessions,
  logoutAuthSession,
  setupAuthPassword,
} from '@/lib/auth'
import { closeAllSSEChannels } from '@/lib/sse'

type AuthGatePhase =
  | 'checking'
  | 'setup'
  | 'locked'
  | 'corrupted'
  | 'locking'
  | 'lock-failed'
  | 'unlocked'
  | 'offline'

type LockActionKind = 'single' | 'all'

type AuthSyncMessage = {
  type: 'LOCKING' | 'LOCK_FAILED' | 'LOCKED' | 'SETUP_REQUIRED' | 'CORRUPTED' | 'UNLOCKED'
  sender: string
  ts: number
  action?: LockActionKind
  message?: string
  setupTokenRequired?: boolean
}

const AUTH_SYNC_CHANNEL = 'zeqi-auth-lock-sync-v1'
const AUTH_SYNC_STORAGE_KEY = 'zeqi-auth-lock-sync-event-v1'

type AuthLockContextValue = {
  status: AuthStatusDto | null
  phase: AuthGatePhase
  refreshStatus: () => Promise<AuthStatusDto | null>
  applyStatus: (next: AuthStatusDto, options?: { broadcast?: boolean }) => void
  lockNow: () => Promise<boolean>
  logoutAllDevices: () => Promise<boolean>
}

const DEFAULT_CONTEXT: AuthLockContextValue = {
  status: null,
  phase: 'unlocked',
  refreshStatus: async () => null,
  applyStatus: () => {},
  lockNow: async () => false,
  logoutAllDevices: async () => false,
}

const LOCK_THEME_OPTIONS = [
  { id: 'celadon', label: '天青' },
  { id: 'whale', label: '大肥鱼' },
  { id: 'light', label: '冷灰' },
  { id: 'dark', label: '冷炭' },
] as const

const AuthLockContext = createContext<AuthLockContextValue>(DEFAULT_CONTEXT)

export function useAuthLock() {
  return useContext(AuthLockContext)
}

function derivePhase(dto: AuthStatusDto): AuthGatePhase {
  if (dto.authDisabledByEnv) {
    return 'unlocked'
  }
  if (dto.configCorrupted) {
    return 'corrupted'
  }
  if (!dto.lockEnabled) {
    return 'unlocked'
  }
  if (dto.setupRequired || !dto.passwordConfigured) {
    return 'setup'
  }
  return dto.authenticated ? 'unlocked' : 'locked'
}

export function AuthLockProvider({ children }: { children: React.ReactNode }) {
  const [status, setStatus] = useState<AuthStatusDto | null>(null)
  const [phase, setPhase] = useState<AuthGatePhase>('checking')
  const [offlineMessage, setOfflineMessage] = useState<string | null>(null)
  const [pendingLockAction, setPendingLockAction] = useState<LockActionKind | null>(null)
  const [lockFailureMessage, setLockFailureMessage] = useState<string | null>(null)
  const interceptorInstalledRef = useRef(false)
  const statusSeqRef = useRef(0)
  const statusAbortRef = useRef<AbortController | null>(null)
  const tabIdRef = useRef<string>(
    typeof window !== 'undefined'
      ? `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
      : 'ssr'
  )
  const channelRef = useRef<BroadcastChannel | null>(null)

  const invalidatePendingStatusChecks = useCallback(() => {
    statusSeqRef.current += 1
    statusAbortRef.current?.abort()
    statusAbortRef.current = null
  }, [])

  const broadcastAuthSync = useCallback(
    (
      type: AuthSyncMessage['type'],
      extra?: Partial<Pick<AuthSyncMessage, 'action' | 'message' | 'setupTokenRequired'>>
    ) => {
      if (typeof window === 'undefined') return
      const payload: AuthSyncMessage = {
        type,
        sender: tabIdRef.current,
        ts: Date.now(),
        ...(extra || {}),
      }
      try {
        channelRef.current?.postMessage(payload)
      } catch {
        // 忽略 BroadcastChannel 异常
      }
      try {
        window.localStorage.setItem(AUTH_SYNC_STORAGE_KEY, JSON.stringify(payload))
      } catch {
        // 无痕模式或受限环境跳过
      }
    },
    []
  )

  const applyStatus = useCallback(
    (next: AuthStatusDto, options?: { broadcast?: boolean }) => {
      invalidatePendingStatusChecks()
      setStatus(next)
      setOfflineMessage(null)
      setPendingLockAction(null)
      setLockFailureMessage(null)
      const nextPhase = derivePhase(next)
      if (nextPhase !== 'unlocked') {
        closeAllSSEChannels()
      }
      setPhase(nextPhase)
      if (options?.broadcast) {
        if (nextPhase === 'unlocked') {
          broadcastAuthSync('UNLOCKED')
        } else if (nextPhase === 'corrupted') {
          broadcastAuthSync('CORRUPTED')
        } else if (nextPhase === 'setup') {
          broadcastAuthSync('SETUP_REQUIRED', {
            setupTokenRequired: Boolean(next.setupTokenRequired),
          })
        } else if (nextPhase === 'locked') {
          broadcastAuthSync('LOCKED')
        }
      }
    },
    [broadcastAuthSync, invalidatePendingStatusChecks]
  )

  const refreshStatus = useCallback(async (): Promise<AuthStatusDto | null> => {
    statusAbortRef.current?.abort()
    const controller = new AbortController()
    statusAbortRef.current = controller
    const seq = ++statusSeqRef.current
    try {
      const resp = await fetchAuthStatus(controller.signal)
      if (seq !== statusSeqRef.current) {
        return null
      }
      if (resp.success && resp.data) {
        applyStatus(resp.data)
        return resp.data
      }
      setOfflineMessage(resp.message || '读取安全锁状态失败，请稍后重试')
      setPhase((prev) => (prev === 'checking' || prev === 'lock-failed' ? 'offline' : prev))
      return null
    } catch (err) {
      if (seq !== statusSeqRef.current || (err instanceof DOMException && err.name === 'AbortError')) {
        return null
      }
      setOfflineMessage('暂时无法连接到择栖服务，请确认后端已启动后重试')
      setPhase((prev) => (prev === 'checking' || prev === 'lock-failed' ? 'offline' : prev))
      return null
    } finally {
      if (statusAbortRef.current === controller) {
        statusAbortRef.current = null
      }
    }
  }, [applyStatus])

  const handleUnauthorized = useCallback(
    (payload?: AuthApiResponse) => {
      invalidatePendingStatusChecks()
      closeAllSSEChannels()
      setPendingLockAction(null)
      setLockFailureMessage(null)
      const isCorrupted = Boolean(payload?.configCorrupted || payload?.code === 'AUTH_CONFIG_CORRUPTED')
      if (isCorrupted) {
        setStatus((prev) =>
          prev
            ? {
                ...prev,
                lockEnabled: true,
                configCorrupted: true,
                setupRequired: false,
                authenticated: false,
                activeSessionCount: 0,
              }
            : prev
        )
        setPhase('corrupted')
        broadcastAuthSync('CORRUPTED')
        return
      }
      if (payload?.setupRequired) {
        setStatus((prev) =>
          prev
            ? {
                ...prev,
                lockEnabled: true,
                passwordConfigured: false,
                setupRequired: true,
                setupTokenRequired: Boolean(
                  payload.setupTokenRequired ?? prev.runMode === 'SERVER'
                ),
                authenticated: false,
                activeSessionCount: 0,
              }
            : prev
        )
        setPhase('setup')
        broadcastAuthSync('SETUP_REQUIRED', {
          setupTokenRequired: payload.setupTokenRequired,
        })
        void refreshStatus()
        return
      }
      setStatus((prev) =>
        prev
          ? {
              ...prev,
              lockEnabled: true,
              authenticated: false,
              setupRequired: Boolean(prev.setupRequired),
              activeSessionCount: 0,
            }
          : prev
      )
      setPhase('locked')
      broadcastAuthSync('LOCKED')
    },
    [broadcastAuthSync, invalidatePendingStatusChecks, refreshStatus]
  )

  // 在首轮渲染即同步装好全局 fetch 拦截器，避免子组件提前发出未带凭证/校验头的请求
  if (typeof window !== 'undefined' && !interceptorInstalledRef.current) {
    installAuthFetchInterceptor(handleUnauthorized)
    interceptorInstalledRef.current = true
  }

  useEffect(() => {
    return installAuthFetchInterceptor(handleUnauthorized)
  }, [handleUnauthorized])

  useEffect(() => {
    void refreshStatus()
    return () => {
      statusAbortRef.current?.abort()
    }
  }, [refreshStatus])

  // 多标签页锁屏状态实时同步（BroadcastChannel + localStorage storage 事件双兜底）
  useEffect(() => {
    if (typeof window === 'undefined') return

    const handleSyncMessage = (raw: unknown) => {
      if (!raw || typeof raw !== 'object') return
      const msg = raw as Partial<AuthSyncMessage>
      if (!msg.type || msg.sender === tabIdRef.current) return

      if (msg.type === 'LOCKING') {
        invalidatePendingStatusChecks()
        closeAllSSEChannels()
        setPendingLockAction(msg.action || 'single')
        setLockFailureMessage(null)
        setPhase('locking')
      } else if (msg.type === 'LOCK_FAILED') {
        invalidatePendingStatusChecks()
        closeAllSSEChannels()
        setPendingLockAction(msg.action || 'single')
        setLockFailureMessage(
          msg.message || '其他标签页注销尚未完成，原登录态可能仍然有效。工作台已保持遮挡，请重试或重新检测状态。'
        )
        setPhase('lock-failed')
      } else if (msg.type === 'LOCKED') {
        invalidatePendingStatusChecks()
        closeAllSSEChannels()
        setPendingLockAction(null)
        setLockFailureMessage(null)
        setStatus((prev) =>
          prev
            ? {
                ...prev,
                authenticated: false,
                activeSessionCount: 0,
              }
            : prev
        )
        setPhase('locked')
      } else if (msg.type === 'SETUP_REQUIRED') {
        invalidatePendingStatusChecks()
        closeAllSSEChannels()
        setPendingLockAction(null)
        setLockFailureMessage(null)
        setStatus((prev) =>
          prev
            ? {
                ...prev,
                lockEnabled: true,
                passwordConfigured: false,
                setupRequired: true,
                setupTokenRequired: Boolean(
                  msg.setupTokenRequired ?? prev.runMode === 'SERVER'
                ),
                authenticated: false,
                activeSessionCount: 0,
              }
            : prev
        )
        setPhase('setup')
        void refreshStatus()
      } else if (msg.type === 'CORRUPTED') {
        invalidatePendingStatusChecks()
        closeAllSSEChannels()
        setPendingLockAction(null)
        setLockFailureMessage(null)
        setStatus((prev) =>
          prev
            ? {
                ...prev,
                lockEnabled: true,
                configCorrupted: true,
                authenticated: false,
                activeSessionCount: 0,
              }
            : prev
        )
        setPhase('corrupted')
      } else if (msg.type === 'UNLOCKED') {
        void refreshStatus()
      }
    }

    let channel: BroadcastChannel | null = null
    if (typeof BroadcastChannel !== 'undefined') {
      try {
        channel = new BroadcastChannel(AUTH_SYNC_CHANNEL)
        channelRef.current = channel
        channel.onmessage = (event) => handleSyncMessage(event.data)
      } catch {
        channel = null
        channelRef.current = null
      }
    }

    const onStorage = (event: StorageEvent) => {
      if (event.key !== AUTH_SYNC_STORAGE_KEY || !event.newValue) return
      try {
        handleSyncMessage(JSON.parse(event.newValue))
      } catch {
        // 忽略格式异常
      }
    }
    window.addEventListener('storage', onStorage)

    return () => {
      window.removeEventListener('storage', onStorage)
      if (channel) {
        channel.close()
      }
      if (channelRef.current === channel) {
        channelRef.current = null
      }
    }
  }, [invalidatePendingStatusChecks, refreshStatus])

  const performLockAction = useCallback(
    async (action: LockActionKind): Promise<boolean> => {
      // 点击瞬间先作废未决状态查询、断开 SSE、遮挡当前页并广播给其他标签页立刻遮挡
      invalidatePendingStatusChecks()
      closeAllSSEChannels()
      setPendingLockAction(action)
      setLockFailureMessage(null)
      setPhase('locking')
      broadcastAuthSync('LOCKING', { action })

      try {
        const resp = action === 'all' ? await logoutAllAuthSessions() : await logoutAuthSession()
        if (resp.success === true) {
          invalidatePendingStatusChecks()
          setStatus((prev) =>
            prev
              ? {
                  ...prev,
                  authenticated: false,
                  activeSessionCount:
                    action === 'all' ? 0 : Math.max(0, prev.activeSessionCount - 1),
                }
              : prev
          )
          setPendingLockAction(null)
          setLockFailureMessage(null)
          setPhase('locked')
          broadcastAuthSync('LOCKED')
          return true
        }
        invalidatePendingStatusChecks()
        const failureMsg =
          resp.message ||
          (action === 'all'
            ? '服务端尚未完成下线全部设备，部分会话可能仍然有效。工作台已保持本地遮挡，请重试。'
            : '服务端尚未确认注销当前会话，原登录态可能仍然有效。工作台已保持本地遮挡，请重试。')
        setLockFailureMessage(failureMsg)
        setPhase('lock-failed')
        broadcastAuthSync('LOCK_FAILED', { action, message: failureMsg })
        return false
      } catch {
        invalidatePendingStatusChecks()
        const failureMsg =
          action === 'all'
            ? '网络连接异常，服务端尚未确认下线全部设备。工作台已保持本地遮挡，请重试或重新检测状态。'
            : '网络连接异常，服务端尚未确认注销当前会话。工作台已保持本地遮挡，请重试或重新检测状态。'
        setLockFailureMessage(failureMsg)
        setPhase('lock-failed')
        broadcastAuthSync('LOCK_FAILED', { action, message: failureMsg })
        return false
      }
    },
    [broadcastAuthSync, invalidatePendingStatusChecks]
  )

  const lockNow = useCallback(() => performLockAction('single'), [performLockAction])
  const logoutAllDevices = useCallback(() => performLockAction('all'), [performLockAction])

  const contextValue = useMemo<AuthLockContextValue>(
    () => ({
      status,
      phase,
      refreshStatus,
      applyStatus,
      lockNow,
      logoutAllDevices,
    }),
    [status, phase, refreshStatus, applyStatus, lockNow, logoutAllDevices]
  )

  if (phase === 'checking' || phase === 'locking') {
    return (
      <AuthLockContext.Provider value={contextValue}>
        <main className="auth-lock-backdrop min-h-screen flex items-center justify-center px-4">
          <div className="flex flex-col items-center gap-3 text-center">
            <div className="rounded-2xl border border-border/70 bg-card/90 p-3 shadow-sm">
              <BrandLogo size={38} />
            </div>
            <div className="flex items-center gap-2 text-xs text-muted-foreground">
              <Loader2 className="h-3.5 w-3.5 animate-spin text-primary" />
              <span>
                {phase === 'locking'
                  ? pendingLockAction === 'all'
                    ? '正在安全下线全部设备会话…'
                    : '正在安全注销当前会话并锁定工作台…'
                  : '正在检查工作台访问保护状态…'}
              </span>
            </div>
          </div>
        </main>
      </AuthLockContext.Provider>
    )
  }

  if (phase === 'lock-failed') {
    return (
      <AuthLockContext.Provider value={contextValue}>
        <main className="auth-lock-backdrop min-h-screen flex items-center justify-center px-4">
          <div className="celadon-corners w-full max-w-[460px] rounded-2xl border border-rose-500/30 bg-card/95 backdrop-blur-md p-7 shadow-[0_24px_60px_rgba(15,23,42,0.14)] space-y-4 text-center">
            <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-2xl border border-rose-500/25 bg-rose-500/10 text-rose-600 dark:text-rose-400">
              <ShieldAlert className="h-6 w-6" />
            </div>
            <div className="space-y-1.5">
              <h1 className="celadon-serif text-base font-bold text-foreground">
                服务端注销尚未完成 · 工作台已临时遮挡
              </h1>
              <p className="text-xs leading-6 text-muted-foreground">
                {lockFailureMessage || '未能确认服务端已注销会话，为防信息泄露已保持当前遮挡。'}
              </p>
            </div>
            <div className="flex flex-col sm:flex-row gap-2.5 pt-1">
              <Button
                type="button"
                size="sm"
                onClick={() => void performLockAction(pendingLockAction || 'single')}
                className="flex-1 h-10 rounded-xl"
              >
                <Lock className="mr-1.5 h-3.5 w-3.5" />
                {pendingLockAction === 'all' ? '重试下线全部设备' : '重试注销并锁屏'}
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => {
                  setPhase('checking')
                  void refreshStatus()
                }}
                className="flex-1 h-10 rounded-xl"
              >
                <RefreshCw className="mr-1.5 h-3.5 w-3.5" />
                重新检测状态
              </Button>
            </div>
          </div>
        </main>
      </AuthLockContext.Provider>
    )
  }

  if (phase === 'corrupted') {
    return (
      <AuthLockContext.Provider value={contextValue}>
        <AuthCorruptedScreen
          status={status}
          onRefresh={() => {
            setPhase('checking')
            void refreshStatus()
          }}
        />
      </AuthLockContext.Provider>
    )
  }

  if (phase === 'offline') {
    return (
      <AuthLockContext.Provider value={contextValue}>
        <main className="auth-lock-backdrop min-h-screen flex items-center justify-center px-4">
          <div className="celadon-corners w-full max-w-[420px] rounded-2xl border border-border/80 bg-card/95 backdrop-blur-md p-7 shadow-[0_24px_60px_rgba(15,23,42,0.12)] space-y-4 text-center">
            <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-2xl border border-primary/20 bg-primary/8">
              <BrandLogo size={32} />
            </div>
            <div className="space-y-1.5">
              <h1 className="celadon-serif text-base font-bold text-foreground">暂未连接到择栖服务</h1>
              <p className="text-xs leading-6 text-muted-foreground">
                {offlineMessage || '后端可能仍在启动中，请稍候片刻再试。'}
              </p>
            </div>
            <Button
              type="button"
              size="sm"
              onClick={() => {
                setPhase('checking')
                void refreshStatus()
              }}
              className="w-full h-10 rounded-xl"
            >
              <RefreshCw className="mr-1.5 h-3.5 w-3.5" />
              重新连接
            </Button>
          </div>
        </main>
      </AuthLockContext.Provider>
    )
  }

  if (phase === 'setup' || phase === 'locked') {
    return (
      <AuthLockContext.Provider value={contextValue}>
        <AuthLockScreen
          mode={phase}
          status={status}
          onUnlocked={(next) => applyStatus(next, { broadcast: true })}
          onRefresh={() => void refreshStatus()}
        />
      </AuthLockContext.Provider>
    )
  }

  return <AuthLockContext.Provider value={contextValue}>{children}</AuthLockContext.Provider>
}

function AuthCorruptedScreen({
  status,
  onRefresh,
}: {
  status: AuthStatusDto | null
  onRefresh: () => void
}) {
  const lockFileName = status?.lockFileName || 'auth-lock.json'
  const resetFileName = status?.resetFileName || 'reset-password.txt'
  const minLen = status?.minPasswordLength ?? DEFAULT_MIN_PASSWORD_LENGTH

  return (
    <main className="auth-lock-backdrop min-h-screen flex flex-col items-center justify-center px-4 py-8">
      <div className="celadon-corners w-full max-w-[540px] rounded-2xl border border-amber-500/35 bg-card/95 backdrop-blur-md p-7 shadow-[0_24px_60px_rgba(15,23,42,0.14)] space-y-5">
        <div className="flex items-start gap-3.5">
          <div className="flex h-11 w-11 shrink-0 items-center justify-center rounded-2xl border border-amber-500/30 bg-amber-500/12 text-amber-600 dark:text-amber-400">
            <ShieldAlert className="h-5 w-5" />
          </div>
          <div className="space-y-1">
            <h1 className="celadon-serif text-lg font-bold text-foreground">
              访问密码配置文件损坏 · 已保持锁定保护
            </h1>
            <p className="text-xs leading-6 text-muted-foreground">
              系统检测到数据目录下的{' '}
              <code className="font-mono text-[11.5px] text-foreground">{lockFileName}</code>{' '}
              无法解析或缺少有效凭证。为避免异常断电/误改导致静默解除保护，择栖已自动锁定工作台（简历与岗位数据完好无损）。
            </p>
          </div>
        </div>

        <div className="rounded-xl border border-border/75 bg-muted/35 p-4 space-y-2 text-xs leading-6 text-muted-foreground">
          <p className="font-semibold text-foreground">请任选以下一种本地方式恢复并重启择栖：</p>
          <ol className="list-decimal pl-4 space-y-1.5">
            <li>
              <span className="font-medium text-foreground">删除损坏文件</span>：手动删除数据目录下的{' '}
              <code className="font-mono text-[11px] text-foreground">{lockFileName}</code>{' '}
              后重启（桌面端恢复免密，NAS 端生成新初始化口令并回到首次设密）。
            </li>
            <li>
              <span className="font-medium text-foreground">放重置文件</span>：在数据目录新建{' '}
              <code className="font-mono text-[11px] text-foreground">{resetFileName}</code>
              ，首行写入新密码（至少 {minLen} 位）或留空关闭，重启生效后自动销毁。
            </li>
            <li>
              <span className="font-medium text-foreground">NAS 环境变量</span>：临时设置{' '}
              <code className="font-mono text-[11px] text-foreground">ZEQI_RESET_PASSWORD=true</code>{' '}
              重启容器，恢复后再移除该变量。
            </li>
          </ol>
        </div>

        <Button type="button" size="sm" onClick={onRefresh} className="w-full h-10 rounded-xl">
          <RefreshCw className="mr-1.5 h-3.5 w-3.5" />
          重启恢复后重新检测
        </Button>
      </div>
    </main>
  )
}

function AuthLockScreen({
  mode,
  status,
  onUnlocked,
  onRefresh,
}: {
  mode: 'setup' | 'locked'
  status: AuthStatusDto | null
  onUnlocked: (next: AuthStatusDto) => void
  onRefresh: () => void
}) {
  const { theme, setTheme } = useTheme()
  const { privacyMode } = usePrivacy()
  const [mounted, setMounted] = useState(false)
  const setupTokenInputId = useId()
  const passwordInputId = useId()
  const confirmInputId = useId()
  const rememberId = useId()
  const passwordHintId = useId()
  const setupTokenInputRef = useRef<HTMLInputElement | null>(null)
  const passwordInputRef = useRef<HTMLInputElement | null>(null)

  const minLen = status?.minPasswordLength ?? DEFAULT_MIN_PASSWORD_LENGTH
  const maxLen = status?.maxPasswordLength ?? DEFAULT_MAX_PASSWORD_LENGTH
  const ttlDays = status?.sessionTtlDays ?? 7
  const lockFileName = status?.lockFileName || 'auth-lock.json'
  const resetFileName = status?.resetFileName || 'reset-password.txt'
  const setupTokenFileName = status?.setupTokenFileName || 'setup-token.txt'
  const isServer = status?.runMode === 'SERVER'
  const setupTokenRequired = mode === 'setup' && Boolean(status?.setupTokenRequired)
  const currentTheme = mounted ? theme || 'celadon' : 'celadon'

  const [setupToken, setSetupToken] = useState('')
  const [password, setPassword] = useState('')
  const [confirmPassword, setConfirmPassword] = useState('')
  const [rememberMe, setRememberMe] = useState(true)
  const [showPassword, setShowPassword] = useState(false)
  const [showResetHelp, setShowResetHelp] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [errorMsg, setErrorMsg] = useState<string | null>(null)
  const [retryCountdown, setRetryCountdown] = useState(0)

  const effectiveShowPassword = showPassword && !privacyMode

  const strength = useMemo(
    () => evaluatePasswordStrength(password, minLen, maxLen),
    [password, minLen, maxLen]
  )

  useEffect(() => {
    setMounted(true)
  }, [])

  // Alt+P 隐私演示模式开启时立即强制隐藏明文密码
  useEffect(() => {
    if (privacyMode) {
      setShowPassword(false)
    }
  }, [privacyMode])

  useEffect(() => {
    setSetupToken('')
    setPassword('')
    setConfirmPassword('')
    setErrorMsg(null)
    setRetryCountdown(0)
    const timer = window.setTimeout(() => {
      if (setupTokenRequired) {
        setupTokenInputRef.current?.focus()
      } else {
        passwordInputRef.current?.focus()
      }
    }, 30)
    return () => window.clearTimeout(timer)
  }, [mode, setupTokenRequired])

  useEffect(() => {
    if (retryCountdown <= 0) return
    const timer = window.setInterval(() => {
      setRetryCountdown((prev) => (prev <= 1 ? 0 : prev - 1))
    }, 1000)
    return () => window.clearInterval(timer)
  }, [retryCountdown])

  const handleSubmit = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault()
    if (submitting || retryCountdown > 0) return
    setErrorMsg(null)

    if (mode === 'setup') {
      if (setupTokenRequired && !setupToken.trim()) {
        setErrorMsg(`请输入服务端一次性初始化口令（可在容器日志或 ${setupTokenFileName} 中查看）`)
        return
      }
      if (!strength.valid) {
        setErrorMsg(strength.hint)
        return
      }
      if (password !== confirmPassword) {
        setErrorMsg('两次输入的密码不一致，请核对后重试')
        return
      }
      setSubmitting(true)
      try {
        const resp = await setupAuthPassword(
          password,
          rememberMe,
          setupTokenRequired ? setupToken.trim() : undefined
        )
        if (resp.success && resp.data) {
          onUnlocked(resp.data)
          return
        }
        if (resp.retryAfterSeconds && resp.retryAfterSeconds > 0) {
          setRetryCountdown(resp.retryAfterSeconds)
        }
        setErrorMsg(resp.message || '设置访问密码失败，请稍后重试')
      } catch {
        setErrorMsg('网络连接异常，请稍后重试')
      } finally {
        setSubmitting(false)
      }
      return
    }

    if (!password) {
      setErrorMsg('请输入访问密码')
      return
    }
    setSubmitting(true)
    try {
      const resp = await loginAuthPassword(password, rememberMe)
      if (resp.success && resp.data) {
        onUnlocked(resp.data)
        return
      }
      if (resp.setupRequired || resp.configCorrupted || resp.code === 'AUTH_CONFIG_CORRUPTED') {
        onRefresh()
        return
      }
      if (resp.retryAfterSeconds && resp.retryAfterSeconds > 0) {
        setRetryCountdown(resp.retryAfterSeconds)
      }
      setErrorMsg(resp.message || '访问密码不正确')
    } catch {
      setErrorMsg('网络连接异常，请确认服务正常运行后重试')
    } finally {
      setSubmitting(false)
    }
  }

  const strengthBarColors =
    strength.score === 3
      ? 'bg-emerald-500'
      : strength.score === 2
        ? 'bg-primary'
        : strength.score === 1
          ? 'bg-amber-500'
          : 'bg-border'

  return (
    <main className="auth-lock-backdrop relative min-h-screen flex flex-col items-center justify-center px-4 py-8 sm:px-6">
      {/* 右上角轻量皮肤切换胶囊 + 隐私模式提示 */}
      {mounted && (
        <div className="fixed top-4 right-4 z-20 flex items-center gap-2">
          {privacyMode && (
            <span className="inline-flex items-center gap-1 rounded-full border border-amber-500/35 bg-amber-500/12 px-2.5 py-1 text-[11px] font-medium text-amber-800 dark:text-amber-200 backdrop-blur-md shadow-xs">
              <EyeOff className="h-3 w-3" />
              <span>隐私模式 · 禁显明文</span>
            </span>
          )}
          <div
            role="group"
            aria-label="切换界面皮肤"
            className="inline-flex items-center gap-0.5 rounded-full border border-border/80 bg-card/85 backdrop-blur-md p-1 shadow-sm"
          >
            {LOCK_THEME_OPTIONS.map((opt) => {
              const active = currentTheme === opt.id
              return (
                <button
                  key={opt.id}
                  type="button"
                  onClick={() => setTheme(opt.id)}
                  aria-pressed={active}
                  className={`inline-flex items-center gap-1 rounded-full px-2.5 py-1 text-[11px] font-medium transition-all cursor-pointer ${
                    active
                      ? 'bg-primary text-primary-foreground shadow-xs'
                      : 'text-muted-foreground hover:text-foreground hover:bg-muted/70'
                  }`}
                >
                  {opt.id === 'whale' ? (
                    <ApronWhaleIcon className="h-3 w-3" />
                  ) : opt.id === 'dark' ? (
                    <Moon className="h-3 w-3" />
                  ) : opt.id === 'light' ? (
                    <Sun className="h-3 w-3" />
                  ) : (
                    <span
                      className={`h-2 w-2 rounded-full ${
                        active ? 'bg-primary-foreground/90' : 'bg-[#196b67]'
                      }`}
                    />
                  )}
                  <span>{opt.label}</span>
                </button>
              )
            })}
          </div>
        </div>
      )}

      {/* 居中主画框：宽屏采用「左画境 · 右解锁」黄金双栏，窄屏自动优雅折叠 */}
      <div className="celadon-corners relative w-full max-w-[790px] rounded-[24px] border border-border/85 bg-card/95 backdrop-blur-md text-card-foreground shadow-[0_28px_72px_-16px_rgba(15,23,42,0.16)] dark:shadow-[0_32px_80px_-12px_rgba(0,0,0,0.72)] overflow-hidden grid grid-cols-1 md:grid-cols-[316px_1fr]">
        {/* 左栏：品牌画境区（桌面端完整展现四套皮肤的专属气质） */}
        <aside className="auth-lock-aside relative hidden md:flex flex-col justify-between p-7 border-r border-border/65 overflow-hidden select-none">
          {/* 顶部品牌标识 */}
          <div className="relative z-10 flex items-center gap-3">
            <div className="rounded-xl border border-border/70 bg-card/90 p-1.5 shadow-xs">
              <BrandLogo size={30} />
            </div>
            <div className="min-w-0">
              <div className="flex items-center gap-1.5">
                <span className="celadon-serif text-[18px] font-bold tracking-[0.16em] text-foreground leading-none">
                  {BRAND.name}
                </span>
                <span
                  aria-hidden="true"
                  className="celadon-only-flex h-[16px] w-[16px] shrink-0 items-center justify-center rounded-[3px] bg-[#c84b37] text-[9.5px] font-bold text-[#fff8f6] leading-none"
                >
                  栖
                </span>
                <span className="text-[11px] font-medium tracking-wider text-muted-foreground/90">
                  {BRAND.englishName}
                </span>
              </div>
              <p className="mt-1 text-[11px] tracking-[0.14em] text-muted-foreground">
                {BRAND.slogan}
              </p>
            </div>
          </div>

          {/* 中部主题专属主视觉 */}
          <div className="relative z-10 my-4 flex-1 flex flex-col items-center justify-center">
            {mounted && currentTheme === 'whale' && (
              <div className="flex flex-col items-center">
                <div className="relative flex items-end justify-center">
                  <img
                    src="/whale-maid.webp"
                    alt="择栖大肥鱼立绘"
                    className="h-[238px] w-auto object-contain drop-shadow-[0_14px_22px_rgba(30,54,104,0.16)]"
                  />
                </div>
                <div className="mt-2.5 inline-flex items-center gap-1.5 rounded-full border border-[#c5a059]/40 bg-white/85 px-3 py-1 text-[11px] font-medium text-[#27467e] shadow-xs">
                  <ApronWhaleIcon className="h-3.5 w-3.5 text-[#3262ae] shrink-0" />
                  <span>
                    {mode === 'setup' ? '设一把安心锁，我来替你守门' : '大肥鱼已替你守好求职档案'}
                  </span>
                </div>
              </div>
            )}

            {mounted && currentTheme === 'celadon' && (
              <div className="w-full flex flex-col items-center">
                <img
                  src="/celadon-perch.png"
                  alt="青雀栖梅水墨画"
                  className="w-[244px] h-auto object-contain opacity-95 drop-shadow-[0_10px_18px_rgba(25,107,103,0.10)]"
                />
                <p className="mt-3 celadon-serif text-[12px] tracking-[0.2em] text-[#3f5851]">
                  静守良木 · 隐私尽留本机
                </p>
              </div>
            )}

            {(!mounted || (currentTheme !== 'whale' && currentTheme !== 'celadon')) && (
              <div className="w-full space-y-3 py-2">
                <div className="mx-auto flex h-16 w-16 items-center justify-center rounded-2xl border border-primary/25 bg-primary/10 text-primary shadow-inner">
                  <ShieldCheck className="h-8 w-8" />
                </div>
                <div className="text-center space-y-1">
                  <p className="text-sm font-semibold text-foreground">AI 求职决策工作台</p>
                  <p className="text-[11.5px] leading-5 text-muted-foreground">
                    查清市场行情 · 稳妥筛选好岗 · 深度研判复盘
                  </p>
                </div>
              </div>
            )}
          </div>

          {/* 底部本地安全基石条 */}
          <div className="relative z-10 grid grid-cols-1 gap-1.5 pt-3 border-t border-border/55 text-[11px] text-muted-foreground">
            <div className="flex items-center gap-2">
              <Database className="h-3.5 w-3.5 text-primary shrink-0" />
              <span>简历、薪资底线与密钥 100% 本地存储</span>
            </div>
            <div className="flex items-center gap-2">
              <ShieldCheck className="h-3.5 w-3.5 text-primary shrink-0" />
              <span>密码哈希独立存盘，忘密可无损重置</span>
            </div>
          </div>
        </aside>

        {/* 右栏：干净聚焦的解锁 / 首启设密操作区 */}
        <div className="flex flex-col justify-center p-6 sm:p-9">
          {/* 窄屏品牌头（移动端/极窄窗口才显示） */}
          <div className="flex md:hidden items-center justify-between gap-3 pb-4 mb-4 border-b border-border/60">
            <div className="flex items-center gap-2.5 min-w-0">
              <BrandLogo size={32} className="shrink-0" />
              <div className="min-w-0">
                <div className="celadon-serif text-base font-bold tracking-wider text-foreground leading-none">
                  {BRAND.name} {BRAND.englishName}
                </div>
                <p className="mt-1 text-[11px] text-muted-foreground truncate">{BRAND.slogan}</p>
              </div>
            </div>
            {mounted && currentTheme === 'whale' && (
              <img
                src="/whale-api-peek.webp"
                alt=""
                aria-hidden="true"
                className="h-10 w-auto object-contain shrink-0"
              />
            )}
          </div>

          {/* 顶部状态徽章 + 标题 */}
          <div className="space-y-2 mb-6">
            <div className="inline-flex items-center gap-1.5 rounded-full border border-primary/25 bg-primary/[0.07] px-2.5 py-0.5 text-[11px] font-medium text-primary">
              <span className="h-1.5 w-1.5 rounded-full bg-primary" />
              <span>{isServer ? 'NAS / 服务端保护' : '本机访问密码锁'}</span>
            </div>
            <h1 className="celadon-serif text-[22px] font-bold tracking-tight text-foreground leading-snug">
              {mode === 'setup' ? '设置访问密码' : '解锁择栖工作台'}
            </h1>
            <p className="text-[12.5px] leading-5 text-muted-foreground">
              {mode === 'setup'
                ? `请设置 ${minLen} 位以上密码，守护个人简历、薪资底线与面试档案。`
                : '验证密码后，继续你的求职研判与投递进度。'}
            </p>
          </div>

          {/* 表单区 */}
          <form onSubmit={(e) => void handleSubmit(e)} className="space-y-4" noValidate>
            {setupTokenRequired && (
              <div className="space-y-1.5">
                <label htmlFor={setupTokenInputId} className="block text-xs font-medium text-foreground">
                  服务端初始化口令（一次性）
                </label>
                <div className="relative">
                  <KeyRound
                    aria-hidden="true"
                    className="pointer-events-none absolute left-3.5 top-1/2 -translate-y-1/2 h-4 w-4 text-muted-foreground/75"
                  />
                  <input
                    ref={setupTokenInputRef}
                    id={setupTokenInputId}
                    name="setupToken"
                    type={privacyMode ? 'password' : 'text'}
                    value={setupToken}
                    onChange={(e) => {
                      setSetupToken(e.target.value)
                      if (errorMsg) setErrorMsg(null)
                    }}
                    autoComplete="off"
                    spellCheck={false}
                    disabled={submitting || retryCountdown > 0}
                    placeholder="例如 ZEQI-XXXX-XXXX-XXXX"
                    className="w-full h-11 rounded-xl border border-input/90 bg-background/70 pl-10 pr-4 font-mono text-sm tracking-wider text-foreground placeholder:font-sans placeholder:tracking-normal placeholder:text-muted-foreground/65 transition-all focus:bg-background focus:outline-none focus:ring-4 focus:ring-primary/15 focus:border-primary disabled:opacity-60"
                  />
                </div>
                <p className="text-[11px] leading-4 text-muted-foreground">
                  请在 NAS 容器日志或数据目录的{' '}
                  <code className="font-mono text-foreground">{setupTokenFileName}</code>{' '}
                  中查看一次性口令，确认你是部署者（也可通过环境变量{' '}
                  <code className="font-mono text-foreground">ZEQI_ACCESS_PASSWORD</code> 预置）。
                </p>
              </div>
            )}

            <div className="space-y-1.5">
              <label htmlFor={passwordInputId} className="block text-xs font-medium text-foreground">
                {mode === 'setup' ? `访问密码（${minLen}–${maxLen} 位）` : '访问密码'}
              </label>
              <div className="relative">
                <Lock
                  aria-hidden="true"
                  className="pointer-events-none absolute left-3.5 top-1/2 -translate-y-1/2 h-4 w-4 text-muted-foreground/75"
                />
                <input
                  ref={passwordInputRef}
                  id={passwordInputId}
                  name="password"
                  type={effectiveShowPassword ? 'text' : 'password'}
                  value={password}
                  onChange={(e) => {
                    setPassword(e.target.value)
                    if (errorMsg) setErrorMsg(null)
                  }}
                  autoComplete={mode === 'setup' ? 'new-password' : 'current-password'}
                  minLength={minLen}
                  maxLength={maxLen}
                  disabled={submitting || retryCountdown > 0}
                  aria-describedby={passwordHintId}
                  placeholder={mode === 'setup' ? `输入至少 ${minLen} 位字符` : '请输入访问密码'}
                  className="w-full h-11 rounded-xl border border-input/90 bg-background/70 pl-10 pr-11 text-sm text-foreground placeholder:text-muted-foreground/65 transition-all focus:bg-background focus:outline-none focus:ring-4 focus:ring-primary/15 focus:border-primary disabled:opacity-60"
                />
                <button
                  type="button"
                  disabled={privacyMode}
                  onClick={() => {
                    if (!privacyMode) setShowPassword((v) => !v)
                  }}
                  title={
                    privacyMode
                      ? '隐私模式（Alt+P）已开启，禁止显示明文密码'
                      : effectiveShowPassword
                        ? '隐藏密码'
                        : '显示密码'
                  }
                  aria-label={
                    privacyMode
                      ? '隐私模式已开启，禁止显示密码'
                      : effectiveShowPassword
                        ? '隐藏密码'
                        : '显示密码'
                  }
                  aria-pressed={effectiveShowPassword}
                  className="absolute right-2 top-1/2 -translate-y-1/2 inline-flex h-8 w-8 items-center justify-center rounded-lg text-muted-foreground hover:text-foreground hover:bg-muted/70 transition-colors cursor-pointer disabled:opacity-35 disabled:cursor-not-allowed disabled:hover:bg-transparent"
                >
                  {effectiveShowPassword ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
                </button>
              </div>

              {mode === 'setup' ? (
                <div id={passwordHintId} className="pt-1 space-y-1.5">
                  <div className="flex items-center gap-1.5">
                    {[1, 2, 3].map((step) => (
                      <span
                        key={step}
                        className={`h-1.5 flex-1 rounded-full transition-colors ${
                          strength.score >= step ? strengthBarColors : 'bg-muted'
                        }`}
                      />
                    ))}
                    {strength.label && (
                      <span className="ml-1 text-[11px] font-medium text-muted-foreground shrink-0">
                        {strength.label}
                      </span>
                    )}
                  </div>
                  <p className="text-[11px] text-muted-foreground">{strength.hint}</p>
                </div>
              ) : (
                <p id={passwordHintId} className="sr-only">
                  输入访问密码解锁择栖工作台
                </p>
              )}
            </div>

            {mode === 'setup' && (
              <div className="space-y-1.5">
                <label htmlFor={confirmInputId} className="block text-xs font-medium text-foreground">
                  确认访问密码
                </label>
                <div className="relative">
                  <KeyRound
                    aria-hidden="true"
                    className="pointer-events-none absolute left-3.5 top-1/2 -translate-y-1/2 h-4 w-4 text-muted-foreground/75"
                  />
                  <input
                    id={confirmInputId}
                    name="confirmPassword"
                    type={effectiveShowPassword ? 'text' : 'password'}
                    value={confirmPassword}
                    onChange={(e) => {
                      setConfirmPassword(e.target.value)
                      if (errorMsg) setErrorMsg(null)
                    }}
                    autoComplete="new-password"
                    minLength={minLen}
                    maxLength={maxLen}
                    disabled={submitting || retryCountdown > 0}
                    placeholder="请再次输入相同密码"
                    className="w-full h-11 rounded-xl border border-input/90 bg-background/70 pl-10 pr-4 text-sm text-foreground placeholder:text-muted-foreground/65 transition-all focus:bg-background focus:outline-none focus:ring-4 focus:ring-primary/15 focus:border-primary disabled:opacity-60"
                  />
                </div>
              </div>
            )}

            <label
              htmlFor={rememberId}
              className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-border/60 bg-muted/25 px-3 py-2 text-xs text-foreground/90 cursor-pointer select-none hover:bg-muted/45 transition-colors"
            >
              <span className="flex items-center gap-2">
                <input
                  id={rememberId}
                  type="checkbox"
                  checked={rememberMe}
                  onChange={(e) => setRememberMe(e.target.checked)}
                  disabled={submitting}
                  className="h-4 w-4 rounded border-slate-300 accent-primary cursor-pointer"
                />
                <span className="font-medium">{ttlDays} 天免重复输入</span>
              </span>
              <span className="text-[11px] text-muted-foreground">
                取消则退出软件/关闭浏览器后重锁
              </span>
            </label>

            {errorMsg && (
              <div
                role="alert"
                aria-live="polite"
                className="flex items-start gap-2 rounded-xl border border-rose-500/30 bg-rose-500/10 px-3.5 py-2.5 text-xs leading-5 text-rose-700 dark:text-rose-200"
              >
                <AlertCircle className="h-4 w-4 shrink-0 mt-0.5" />
                <span>
                  {retryCountdown > 0
                    ? `连续验证失败次数过多，请在 ${retryCountdown} 秒后重试`
                    : errorMsg}
                </span>
              </div>
            )}

            <Button
              type="submit"
              disabled={submitting || retryCountdown > 0}
              className="w-full h-11 rounded-xl text-sm font-semibold shadow-[0_8px_22px_-6px_hsl(var(--primary)/0.55)] hover:shadow-[0_10px_24px_-6px_hsl(var(--primary)/0.65)] transition-all"
            >
              {submitting ? (
                <>
                  <Loader2 className="mr-1.5 h-4 w-4 animate-spin" />
                  <span>{mode === 'setup' ? '正在加密保存…' : '正在验证…'}</span>
                </>
              ) : retryCountdown > 0 ? (
                <span>请 {retryCountdown} 秒后再试</span>
              ) : mode === 'setup' ? (
                <>
                  <ShieldCheck className="mr-1.5 h-4 w-4" />
                  <span>设置密码并进入工作台</span>
                </>
              ) : (
                <>
                  <Lock className="mr-1.5 h-4 w-4" />
                  <span>解锁工作台</span>
                </>
              )}
            </Button>

            {/* 忘记密码：本地无损重置说明 */}
            <div className="pt-3 border-t border-border/60">
              <button
                type="button"
                onClick={() => setShowResetHelp((v) => !v)}
                aria-expanded={showResetHelp}
                className="inline-flex items-center gap-1.5 text-[11.5px] font-medium text-muted-foreground hover:text-primary transition-colors cursor-pointer"
              >
                <KeyRound className="h-3.5 w-3.5" />
                <span>忘记密码？查看本地无损重置方法</span>
                <ChevronDown
                  className={`h-3.5 w-3.5 transition-transform duration-200 ${showResetHelp ? 'rotate-180' : ''}`}
                />
              </button>

              {showResetHelp && (
                <div className="mt-2.5 rounded-xl border border-border/70 bg-muted/35 dark:bg-white/[0.03] p-3.5 space-y-2 text-[11.5px] leading-5 text-muted-foreground">
                  <p className="text-foreground font-medium">
                    本地操作即可无损重置，简历与岗位数据零丢失：
                  </p>
                  <ol className="list-decimal pl-4 space-y-1.5">
                    <li>
                      <span className="font-medium text-foreground">删文件重置</span>：删除数据目录下的{' '}
                      <code className="font-mono text-[11px] text-foreground">{lockFileName}</code>{' '}
                      并重启（桌面端恢复免密，NAS 端生成新初始化口令并回到首次设密）。
                    </li>
                    <li>
                      <span className="font-medium text-foreground">放文件改密</span>：新建{' '}
                      <code className="font-mono text-[11px] text-foreground">{resetFileName}</code>{' '}
                      首行写新密码（至少 {minLen} 位）或留空关闭，重启生效后自动删除。
                    </li>
                    <li>
                      <span className="font-medium text-foreground">NAS 环境变量</span>：设置{' '}
                      <code className="font-mono text-[11px] text-foreground">ZEQI_ACCESS_PASSWORD</code>{' '}
                      或 <code className="font-mono text-[11px] text-foreground">ZEQI_RESET_PASSWORD=true</code> 重启。
                    </li>
                  </ol>
                </div>
              )}
            </div>
          </form>
        </div>
      </div>

      {/* 底部极轻品牌脚注 */}
      <p className="mt-5 text-[11px] text-muted-foreground/75 tracking-wide">
        {BRAND.name} {BRAND.englishName} · 数据纯本地留存 · {BRAND.licenseName}
      </p>
    </main>
  )
}
