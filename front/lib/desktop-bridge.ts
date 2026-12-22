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

export type DesktopSaveExportedFileResult =
  | { handled: false }
  | { handled: true; saved: false }
  | { handled: true; saved: true; path: string | null; fileName: string | null }

/**
 * 优先通过 Tauri 桌面壳原生「另存为」对话框保存导出文本文件（.md / .txt / .csv / .json）。
 * 非桌面端或旧版桌面壳未提供该命令时返回 `{ handled: false }`，交由调用方平滑回退浏览器下载。
 */
export async function saveExportedFileViaDesktop(
  defaultName: string,
  content: string
): Promise<DesktopSaveExportedFileResult> {
  const invoke = getTauriInvoke()
  if (!invoke) return { handled: false }
  try {
    const raw = (await invoke('save_exported_file', {
      defaultName,
      content,
    })) as { saved?: boolean; path?: string | null; fileName?: string | null } | null
    if (!raw || typeof raw.saved !== 'boolean') {
      return { handled: false }
    }
    if (!raw.saved) {
      return { handled: true, saved: false }
    }
    return {
      handled: true,
      saved: true,
      path: typeof raw.path === 'string' && raw.path.trim() ? raw.path.trim() : null,
      fileName: typeof raw.fileName === 'string' && raw.fileName.trim() ? raw.fileName.trim() : null,
    }
  } catch (error) {
    const msg = error instanceof Error ? error.message : String(error ?? '')
    const lower = msg.toLowerCase()
    // 兼容旧版桌面壳（热更新后前端先于壳版本升级）未注册该命令或权限时平滑降级到浏览器下载
    if (
      lower.includes('not found') ||
      lower.includes('not allowed') ||
      lower.includes('unknown command') ||
      lower.includes('permission') ||
      lower.includes('command save_exported_file')
    ) {
      return { handled: false }
    }
    throw error instanceof Error ? error : new Error(msg || '原生保存文件失败')
  }
}
