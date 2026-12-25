import { API_BASE } from '@/lib/api'

export interface RemoteBrowserStatusDto {
  success: boolean
  available: boolean
  enabled: boolean
  runMode: string
  streamingActive: boolean
  activeConnections: number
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
}

export interface CloseRemoteBrowserDetail {
  token?: string
}

export const OPEN_REMOTE_BROWSER_EVENT = 'zeqi:open-remote-browser'
export const CLOSE_REMOTE_BROWSER_EVENT = 'zeqi:close-remote-browser'

export function createRemoteBrowserRequestToken(prefix = 'rb'): string {
  return `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`
}

export function requestOpenRemoteBrowser(detail?: OpenRemoteBrowserDetail) {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent<OpenRemoteBrowserDetail>(OPEN_REMOTE_BROWSER_EVENT, { detail }))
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
