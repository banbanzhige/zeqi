export type DesktopCloseBehavior = 'ask' | 'tray' | 'exit'
export type DesktopCloseAction = 'tray' | 'exit' | 'cancel' | 'stop_exit' | 'force_exit'

export const CLOSE_BEHAVIOR_CHANGED_EVENT = 'zeqi:close-behavior-changed'

type TauriInvoke = (cmd: string, args?: Record<string, unknown>) => Promise<unknown>

function getTauriInvoke(): TauriInvoke | null {
  if (typeof window === 'undefined') return null
  const tauri = (window as unknown as { __TAURI__?: { core?: { invoke?: TauriInvoke } } }).__TAURI__
  return typeof tauri?.core?.invoke === 'function' ? tauri.core.invoke : null
}

export function isTauriDesktop(): boolean {
  return getTauriInvoke() !== null
}

function normalizeCloseBehavior(raw: unknown): DesktopCloseBehavior {
  const s = typeof raw === 'string' ? raw.trim().toLowerCase() : ''
  if (s === 'tray' || s === 'exit') return s
  return 'ask'
}

export function notifyDesktopCloseBehaviorChanged(behavior: DesktopCloseBehavior): void {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent<DesktopCloseBehavior>(CLOSE_BEHAVIOR_CHANGED_EVENT, { detail: behavior }))
}

export async function getDesktopCloseBehavior(markPromptReady = false): Promise<DesktopCloseBehavior | null> {
  const invoke = getTauriInvoke()
  if (!invoke) return null
  const raw = await invoke('get_close_behavior', markPromptReady ? { ready: true } : undefined)
  return normalizeCloseBehavior(raw)
}

export async function setDesktopCloseBehavior(behavior: DesktopCloseBehavior): Promise<DesktopCloseBehavior> {
  const invoke = getTauriInvoke()
  if (!invoke) {
    throw new Error('当前未在桌面客户端中运行')
  }
  const saved = normalizeCloseBehavior(await invoke('set_close_behavior', { behavior }))
  notifyDesktopCloseBehaviorChanged(saved)
  return saved
}

export async function performDesktopWindowClose(
  action: DesktopCloseAction,
  remember = false,
  exitId?: string
): Promise<void> {
  const invoke = getTauriInvoke()
  if (!invoke) {
    throw new Error('当前未在桌面客户端中运行')
  }
  await invoke('perform_window_close', { action, remember, exitId })
  if (remember && (action === 'tray' || action === 'exit')) {
    notifyDesktopCloseBehaviorChanged(action)
  }
}

export function isDesktopClosePreferenceSaveError(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'kind' in error && error.kind === 'save_preference'
}
