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
    // 兼容旧版桌面壳（热更新后前端先于壳版本升级）未注册该命令或 ACL 未放行时平滑降级到浏览器下载
    if (isUnsupportedDesktopCommandError(error, 'save_exported_file')) {
      return { handled: false }
    }
    const msg = error instanceof Error ? error.message : String(error ?? '')
    throw error instanceof Error ? error : new Error(msg || '原生保存文件失败')
  }
}

export type WindowsShortcutTarget = 'desktop' | 'start_menu'

export interface WindowsShortcutStatus {
  supported: boolean
  desktopExists: boolean
  desktopPointsHere: boolean
  startMenuExists: boolean
  startMenuPointsHere: boolean
}

export interface CreateWindowsShortcutResult {
  target: WindowsShortcutTarget
  fileName: string
  created: boolean
  status: WindowsShortcutStatus
}

function normalizeShortcutStatus(raw: unknown): WindowsShortcutStatus | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  if (typeof r.supported !== 'boolean') return null
  return {
    supported: r.supported,
    desktopExists: Boolean(r.desktopExists),
    desktopPointsHere: Boolean(r.desktopPointsHere),
    startMenuExists: Boolean(r.startMenuExists),
    startMenuPointsHere: Boolean(r.startMenuPointsHere),
  }
}

function isUnsupportedDesktopCommandError(error: unknown, commandName: string): boolean {
  const msg = error instanceof Error ? error.message : String(error ?? '')
  const lower = msg.toLowerCase()
  const cmd = commandName.toLowerCase()
  // 仅精确识别 Tauri 命令未注册或 ACL 未放行错误，避免把系统目录读写权限拒绝等真实 I/O 错误误判为旧版桌面壳
  return (
    lower.includes(`command ${cmd} not found`) ||
    lower.includes('unknown command') ||
    lower.includes(`${cmd} not allowed`) ||
    lower.includes('not allowed by permissions') ||
    lower.includes('not allowed on window') ||
    lower.includes('not allowed on url') ||
    lower.includes('permissions associated with this command')
  )
}

/**
 * 读取 Windows 桌面与开始菜单「择栖 ZeQi」快捷方式状态。
 * 非桌面端、非 Windows 或旧版桌面壳未注册该命令时返回 `null`。
 */
export async function getWindowsShortcutStatus(): Promise<WindowsShortcutStatus | null> {
  const invoke = getTauriInvoke()
  if (!invoke) return null
  try {
    const raw = await invoke('get_windows_shortcut_status')
    return normalizeShortcutStatus(raw)
  } catch (error) {
    if (isUnsupportedDesktopCommandError(error, 'get_windows_shortcut_status')) {
      return null
    }
    return null
  }
}

/**
 * 一键在 Windows 桌面或开始菜单创建（或刷新路径）指向当前 `ZeQi.exe` 的快捷方式。
 */
export async function createWindowsShortcut(
  target: WindowsShortcutTarget
): Promise<CreateWindowsShortcutResult> {
  const invoke = getTauriInvoke()
  if (!invoke) {
    throw new Error('仅 Windows 桌面客户端支持一键创建快捷方式')
  }
  try {
    const raw = (await invoke('create_windows_shortcut', { target })) as Record<string, unknown> | null
    const status = normalizeShortcutStatus(raw?.status)
    if (!raw || !status) {
      throw new Error('桌面客户端返回了无效的快捷方式结果')
    }
    return {
      target,
      fileName: typeof raw.fileName === 'string' && raw.fileName.trim() ? raw.fileName.trim() : '择栖 ZeQi.lnk',
      created: Boolean(raw.created),
      status,
    }
  } catch (error) {
    if (isUnsupportedDesktopCommandError(error, 'create_windows_shortcut')) {
      throw new Error('当前桌面壳版本较旧，请升级至新版完整安装包后使用快捷方式功能')
    }
    const msg = error instanceof Error ? error.message : String(error ?? '')
    throw new Error(msg || '创建快捷方式失败')
  }
}
