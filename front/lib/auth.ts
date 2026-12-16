import { API_BASE } from '@/lib/api'

export const AUTH_CSRF_HEADER = 'X-ZeQi-Request'
export const AUTH_CSRF_VALUE = '1'
export const DEFAULT_MIN_PASSWORD_LENGTH = 8
export const DEFAULT_MAX_PASSWORD_LENGTH = 64

export type AuthStatusDto = {
  runMode: string
  lockEnabled: boolean
  lockRequired: boolean
  authDisabledByEnv: boolean
  passwordConfigured: boolean
  setupRequired: boolean
  authenticated: boolean
  canDisableInUi: boolean
  minPasswordLength: number
  maxPasswordLength: number
  sessionTtlDays: number
  activeSessionCount: number
  lockFileName: string
  resetFileName: string
  configCorrupted?: boolean
  setupTokenRequired?: boolean
  setupTokenFileName?: string
}

export type AuthApiResponse = {
  success: boolean
  code?: string
  locked?: boolean
  setupRequired?: boolean
  setupTokenRequired?: boolean
  configCorrupted?: boolean
  retryAfterSeconds?: number
  remainingAttempts?: number
  message?: string
  data?: AuthStatusDto
}

export type PasswordStrength = {
  valid: boolean
  score: 0 | 1 | 2 | 3
  level: 'empty' | 'invalid' | 'weak' | 'medium' | 'strong'
  label: string
  hint: string
}

const WRITE_METHODS = new Set(['POST', 'PUT', 'DELETE', 'PATCH'])

/**
 * 评估密码是否符合 8-64 位门槛并给出轻量强度提示（不强制复杂字符组合，对普通用户友好）。
 */
export function evaluatePasswordStrength(
  password: string,
  minLen = DEFAULT_MIN_PASSWORD_LENGTH,
  maxLen = DEFAULT_MAX_PASSWORD_LENGTH
): PasswordStrength {
  if (!password) {
    return {
      valid: false,
      score: 0,
      level: 'empty',
      label: '',
      hint: `请输入 ${minLen}–${maxLen} 位密码`,
    }
  }
  if (password.trim().length === 0) {
    return {
      valid: false,
      score: 0,
      level: 'invalid',
      label: '不可用',
      hint: '密码不能全部为空格',
    }
  }
  if (/[\r\n\0]/.test(password)) {
    return {
      valid: false,
      score: 0,
      level: 'invalid',
      label: '不可用',
      hint: '密码不能包含换行或控制字符',
    }
  }
  if (password.length < minLen) {
    return {
      valid: false,
      score: 0,
      level: 'invalid',
      label: `还差 ${minLen - password.length} 位`,
      hint: `至少需要 ${minLen} 位字符`,
    }
  }
  if (password.length > maxLen) {
    return {
      valid: false,
      score: 0,
      level: 'invalid',
      label: '超出长度',
      hint: `密码长度不能超过 ${maxLen} 位`,
    }
  }

  let kinds = 0
  if (/[a-z]/.test(password)) kinds++
  if (/[A-Z]/.test(password)) kinds++
  if (/[0-9]/.test(password)) kinds++
  if (/[^a-zA-Z0-9]/.test(password)) kinds++

  if ((password.length >= 12 && kinds >= 3) || (password.length >= 14 && kinds >= 2)) {
    return {
      valid: true,
      score: 3,
      level: 'strong',
      label: '强度：高',
      hint: '长度与字符组合都很可靠',
    }
  }
  if (password.length >= 10 || kinds >= 2) {
    return {
      valid: true,
      score: 2,
      level: 'medium',
      label: '强度：中',
      hint: '日常局域网或本机保护够用；若需公网反代建议 12 位以上混合字符',
    }
  }
  return {
    valid: true,
    score: 1,
    level: 'weak',
    label: '强度：偏弱',
    hint: '已满足 8 位门槛，建议混入字母与数字提升安全性',
  }
}

type UnauthorizedListener = (payload?: AuthApiResponse) => void

let fetchPatched = false
let rawFetchRef: typeof window.fetch | null = null
let activeUnauthorizedListener: UnauthorizedListener | null = null

export function isBackendApiUrl(rawUrl: string): boolean {
  if (!rawUrl) return false
  if (rawUrl.startsWith('/api/')) return true
  if (API_BASE && (rawUrl === `${API_BASE}/api` || rawUrl.startsWith(`${API_BASE}/api/`))) {
    return true
  }
  if (typeof window !== 'undefined') {
    try {
      const parsed = new URL(rawUrl, window.location.origin)
      const apiOrigin = API_BASE ? new URL(API_BASE, window.location.origin).origin : window.location.origin
      return parsed.origin === apiOrigin && parsed.pathname.startsWith('/api/')
    } catch {
      return false
    }
  }
  return false
}

function extractRequestUrl(input: RequestInfo | URL): string {
  if (typeof input === 'string') return input
  if (input instanceof URL) return input.toString()
  if (typeof Request !== 'undefined' && input instanceof Request) return input.url
  return ''
}

function extractRequestMethod(input: RequestInfo | URL, init?: RequestInit): string {
  if (init?.method) return init.method.toUpperCase()
  if (typeof Request !== 'undefined' && input instanceof Request && input.method) {
    return input.method.toUpperCase()
  }
  return 'GET'
}

/**
 * 安装全局同源 / 后端 API fetch 拦截器（幂等）：
 * 1. 自动附带 credentials: 'include'（兼容同源与 6866 本地开发服）；
 * 2. 对写请求自动附带 X-ZeQi-Request: 1 防跨站 CSRF（不破坏 FormData Content-Type）；
 * 3. 捕获非登录接口的 401 响应，立即通知锁屏闸门切回解锁界面。
 */
export function installAuthFetchInterceptor(onUnauthorized: UnauthorizedListener): () => void {
  activeUnauthorizedListener = onUnauthorized
  if (typeof window === 'undefined' || typeof window.fetch !== 'function') {
    return () => {
      if (activeUnauthorizedListener === onUnauthorized) {
        activeUnauthorizedListener = null
      }
    }
  }

  if (!fetchPatched) {
    rawFetchRef = window.fetch.bind(window)
    fetchPatched = true
    window.fetch = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
      const rawFetch = rawFetchRef!
      const url = extractRequestUrl(input)
      if (!isBackendApiUrl(url)) {
        return rawFetch(input, init)
      }

      const method = extractRequestMethod(input, init)
      const nextInit: RequestInit = { ...(init || {}) }
      if (!nextInit.credentials) {
        nextInit.credentials = 'include'
      }

      if (WRITE_METHODS.has(method)) {
        const mergedHeaders = new Headers(
          init?.headers ?? (typeof Request !== 'undefined' && input instanceof Request ? input.headers : undefined)
        )
        if (!mergedHeaders.has(AUTH_CSRF_HEADER)) {
          mergedHeaders.set(AUTH_CSRF_HEADER, AUTH_CSRF_VALUE)
        }
        nextInit.headers = mergedHeaders
      }

      const response = await rawFetch(input, nextInit)
      if (response.status === 401 && activeUnauthorizedListener) {
        const isAuthCredentialSubmit =
          url.includes('/api/auth/login') || url.includes('/api/auth/setup')
        if (!isAuthCredentialSubmit) {
          let payload: AuthApiResponse | undefined
          try {
            payload = (await response.clone().json()) as AuthApiResponse
          } catch {
            payload = undefined
          }
          activeUnauthorizedListener(payload)
        }
      }
      return response
    }
  }

  return () => {
    if (activeUnauthorizedListener === onUnauthorized) {
      activeUnauthorizedListener = null
    }
  }
}

async function parseAuthJson(res: Response): Promise<AuthApiResponse> {
  try {
    const json = (await res.json()) as AuthApiResponse
    if (json && typeof json === 'object') {
      const ok = res.ok && json.success === true
      return {
        ...json,
        success: ok,
        message: json.message || (ok ? undefined : `请求失败（HTTP ${res.status}）`),
      }
    }
  } catch {
    // 忽略非 JSON 响应体
  }
  return {
    success: false,
    message: res.ok ? '服务端返回了无法识别的响应格式' : `请求失败（HTTP ${res.status}）`,
  }
}

export async function fetchAuthStatus(signal?: AbortSignal): Promise<AuthApiResponse> {
  const res = await fetch(`${API_BASE}/api/auth/status`, {
    cache: 'no-store',
    credentials: 'include',
    signal,
  })
  return parseAuthJson(res)
}

export async function setupAuthPassword(
  password: string,
  rememberMe = true,
  setupToken?: string
): Promise<AuthApiResponse> {
  const payload: { password: string; rememberMe: boolean; setupToken?: string } = {
    password,
    rememberMe,
  }
  if (setupToken && setupToken.trim()) {
    payload.setupToken = setupToken.trim()
  }
  const res = await fetch(`${API_BASE}/api/auth/setup`, {
    method: 'POST',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE,
    },
    body: JSON.stringify(payload),
  })
  return parseAuthJson(res)
}

export async function loginAuthPassword(password: string, rememberMe = true): Promise<AuthApiResponse> {
  const res = await fetch(`${API_BASE}/api/auth/login`, {
    method: 'POST',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE,
    },
    body: JSON.stringify({ password, rememberMe }),
  })
  return parseAuthJson(res)
}

export async function logoutAuthSession(): Promise<AuthApiResponse> {
  const res = await fetch(`${API_BASE}/api/auth/logout`, {
    method: 'POST',
    credentials: 'include',
    headers: {
      [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE,
    },
  })
  return parseAuthJson(res)
}

export async function logoutAllAuthSessions(): Promise<AuthApiResponse> {
  const res = await fetch(`${API_BASE}/api/auth/logout-all`, {
    method: 'POST',
    credentials: 'include',
    headers: {
      [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE,
    },
  })
  return parseAuthJson(res)
}

export async function enableAuthLock(password: string, rememberMe = true): Promise<AuthApiResponse> {
  const res = await fetch(`${API_BASE}/api/auth/enable`, {
    method: 'POST',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE,
    },
    body: JSON.stringify({ password, rememberMe }),
  })
  return parseAuthJson(res)
}

export async function disableAuthLock(currentPassword: string): Promise<AuthApiResponse> {
  const res = await fetch(`${API_BASE}/api/auth/disable`, {
    method: 'POST',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE,
    },
    body: JSON.stringify({ currentPassword }),
  })
  return parseAuthJson(res)
}

export async function changeAuthPassword(
  currentPassword: string,
  newPassword: string,
  rememberMe?: boolean
): Promise<AuthApiResponse> {
  const payload: { currentPassword: string; newPassword: string; rememberMe?: boolean } = {
    currentPassword,
    newPassword,
  }
  if (typeof rememberMe === 'boolean') {
    payload.rememberMe = rememberMe
  }
  const res = await fetch(`${API_BASE}/api/auth/change-password`, {
    method: 'POST',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      [AUTH_CSRF_HEADER]: AUTH_CSRF_VALUE,
    },
    body: JSON.stringify(payload),
  })
  return parseAuthJson(res)
}
