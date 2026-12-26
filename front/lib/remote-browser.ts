import { API_BASE } from '@/lib/api'

export interface RemoteBrowserStatusDto {
  success: boolean
  available: boolean
  enabled: boolean
  viewerReady?: boolean
  displayReady?: boolean
  runMode: string
  streamingActive: boolean
  activeConnections: number
  browserRunning?: boolean
  idleTimeoutMinutes: number
  screenResolution?: string
  sandboxDisabled?: boolean
  viewerUrl: string | null
  wsPath: string | null
}

export interface OpenRemoteBrowserDetail {
  token?: string
  title?: string
  reason?: string
  /** 手动点击侧栏等显式入口时设为 true：若远程画布已启用但当前故障（如 Xvfb 异常），仍打开诊断说明弹窗而非静默无响应 */
  allowUnavailable?: boolean
  handled?: boolean
}

/**
 * 侧栏是否展示远程浏览器入口：除正常可用外，在 SERVER 模式已启用但运行态异常（如 Xvfb 退出）时也保留入口以便用户一键排查。
 */
export function shouldShowRemoteBrowserEntry(status: RemoteBrowserStatusDto | null | undefined): boolean {
  if (!status) return false
  return Boolean(status.available || (status.enabled && status.runMode === 'SERVER'))
}

/**
 * 远程浏览器已配置启用，但当前因虚拟显示（Xvfb）或 noVNC 组件缺失处于不可连接故障态。
 */
export function isRemoteBrowserDegraded(status: RemoteBrowserStatusDto | null | undefined): boolean {
  return Boolean(shouldShowRemoteBrowserEntry(status) && !status?.available)
}

export interface CloseRemoteBrowserDetail {
  token?: string
}

export const OPEN_REMOTE_BROWSER_EVENT = 'zeqi:open-remote-browser'
export const CLOSE_REMOTE_BROWSER_EVENT = 'zeqi:close-remote-browser'

export function createRemoteBrowserRequestToken(prefix = 'rb'): string {
  return `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`
}

/**
 * 请求打开全局远程浏览器扫码画布；若当前环境由 RemoteBrowserModalHost 同步接管打开，则返回 true。
 */
export function requestOpenRemoteBrowser(detail?: OpenRemoteBrowserDetail): boolean {
  if (typeof window === 'undefined') return false
  const payload: OpenRemoteBrowserDetail = { ...(detail || {}), handled: false }
  window.dispatchEvent(new CustomEvent<OpenRemoteBrowserDetail>(OPEN_REMOTE_BROWSER_EVENT, { detail: payload }))
  return Boolean(payload.handled)
}

export function requestCloseRemoteBrowser(token?: string) {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent<CloseRemoteBrowserDetail>(CLOSE_REMOTE_BROWSER_EVENT, { detail: { token } }))
}

export async function fetchRemoteBrowserStatus(signal?: AbortSignal): Promise<RemoteBrowserStatusDto | null> {
  try {
    const res = await fetch(`${API_BASE}/api/remote-browser/status`, {
      cache: 'no-store',
      signal,
    })
    if (!res.ok) return null
    const data = await res.json().catch(() => null)
    if (!data || typeof data.available !== 'boolean') return null
    return data as RemoteBrowserStatusDto
  } catch {
    return null
  }
}

export async function stopRemoteBrowserStream(): Promise<boolean> {
  try {
    const res = await fetch(`${API_BASE}/api/remote-browser/stop-stream`, {
      method: 'POST',
      cache: 'no-store',
      headers: { 'X-ZeQi-Request': '1' },
    })
    return res.ok
  } catch {
    return false
  }
}

export async function launchRemoteBrowserWindow(): Promise<{ ok: boolean; message?: string }> {
  try {
    const res = await fetch(`${API_BASE}/api/remote-browser/launch-browser`, {
      method: 'POST',
      cache: 'no-store',
      headers: { 'X-ZeQi-Request': '1' },
    })
    const data = await res.json().catch(() => null)
    return {
      ok: Boolean(res.ok && data?.success !== false),
      message: typeof data?.message === 'string' ? data.message : undefined,
    }
  } catch {
    return { ok: false, message: '无法连接后端服务，请检查容器运行状态后重试' }
  }
}
