import { API_BASE } from '@/lib/api'

const FALLBACK_NOTICE_ID = 'controlled-browser-fallback'

function showBrowserLink(url: string) {
  document.getElementById(FALLBACK_NOTICE_ID)?.remove()
  const notice = document.createElement('aside')
  notice.id = FALLBACK_NOTICE_ID
  notice.setAttribute('aria-label', '打开原页')
  notice.className = 'fixed inset-x-4 bottom-4 z-[100000] flex flex-wrap items-center gap-x-3 gap-y-1 rounded-xl border border-border bg-popover px-4 py-2 text-sm text-popover-foreground shadow-lg sm:left-auto'

  const message = document.createElement('p')
  message.setAttribute('role', 'alert')
  message.textContent = '原页未能自动打开'

  const link = document.createElement('a')
  link.href = url
  link.target = '_blank'
  link.rel = 'noopener noreferrer'
  link.className = 'inline-flex min-h-11 items-center rounded px-1 font-semibold underline underline-offset-4 focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2'
  link.textContent = '用浏览器打开'
  link.addEventListener('click', () => notice.remove())

  const close = document.createElement('button')
  close.type = 'button'
  close.className = 'min-h-11 rounded px-2 hover:bg-accent focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2'
  close.textContent = '关闭'
  close.addEventListener('click', () => notice.remove())

  notice.append(message, link, close)
  document.body.append(notice)
}

function openInSystemBrowser(url: URL) {
  if (typeof window === 'undefined') return
  // 桌面壳会接管外部 HTTP(S) 导航并交给系统浏览器。
  if ((window as Window & { isTauri?: boolean }).isTauri &&
      !['localhost', '127.0.0.1', 'tauri.localhost'].includes(url.hostname)) {
    window.location.assign(url.href)
    return
  }

  // 先取得空白页句柄。直接带 noopener 打开时，成功也会返回 null。
  const tab = window.open('about:blank', '_blank')
  if (!tab) {
    showBrowserLink(url.href)
    return
  }
  tab.opener = null
  const link = tab.document.createElement('a')
  link.href = url.href
  link.referrerPolicy = 'no-referrer'
  link.click()
}

/**
 * [T-52] 在用户自己的系统默认浏览器中打开招聘平台岗位原页或聊天页（零凭据共享）：
 * 1. 择栖受控浏览器仅专用于自动登录保活、采集岗位、后台投递与必要滑块验证，绝不往受控窗口塞人工浏览/聊天页签；
 * 2. 严禁向用户本地浏览器同步、导出或注入受控端登录凭据，由用户在自己浏览器独立登录一次（或用手机 APP），
 *    隔离本地凭证以减少同凭证会话争抢（跨浏览器独立登录是否仍存在账号级聊天连接互踢待 R-06 真机实测确认）。
 */
export function openInUserBrowser(url?: string | null): void {
  let target: URL
  try {
    target = new URL((url || '').trim())
  } catch {
    return
  }
  if (target.protocol !== 'https:' && target.protocol !== 'http:') return
  openInSystemBrowser(target)
}

export interface RiskVerifyOpenResult {
  opened: boolean
  message?: string
}

/**
 * [T-52] 仅限「安全验证 / 滑块验证恢复采集」场景使用：
 * 必须在择栖受控浏览器上下文内完成滑块验证才能放行同一采集会话；
 * 当受控窗口忙碌、超时或失败时严禁自动回退到用户系统浏览器，由调用方明确提示用户在专用采集窗口中完成验证。
 */
export async function openRiskVerifyInControlledBrowser(
  url?: string | null,
  platform?: string
): Promise<RiskVerifyOpenResult> {
  let target: URL
  try {
    target = new URL((url || '').trim())
  } catch {
    return { opened: false, message: '验证页链接无效，请直接切到择栖专用采集窗口完成验证' }
  }
  if (target.protocol !== 'https:' && target.protocol !== 'http:') {
    return { opened: false, message: '验证页链接协议不支持，请直接切到择栖专用采集窗口完成验证' }
  }

  const controller = new AbortController()
  const timeout = setTimeout(() => controller.abort(), 8_000)
  try {
    const res = await fetch(`${API_BASE}/api/playwright/open-url`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url: target.href, platform }),
      signal: controller.signal,
    })
    const data = await res.json().catch(() => null)
    if (res.ok && data?.success) {
      return { opened: true, message: typeof data.message === 'string' ? data.message : undefined }
    }
    return {
      opened: false,
      message:
        (typeof data?.message === 'string' && data.message.trim()) ||
        '未能自动在择栖专用采集窗口打开验证页，请等待当前任务空闲后重试，或直接切到择栖专用采集窗口完成验证（请勿在日常浏览器中验证）',
    }
  } catch (err) {
    const isAbort = err instanceof Error && err.name === 'AbortError'
    return {
      opened: false,
      message: isAbort
        ? '拉起择栖专用采集窗口超时，请直接切到择栖专用采集窗口完成验证后再点击继续采集（请勿在日常浏览器中验证）'
        : '未能连接择栖专用采集窗口，请确认后台运行正常后重试，或直接切到择栖专用采集窗口完成验证（请勿在日常浏览器中验证）',
    }
  } finally {
    clearTimeout(timeout)
  }
}

/**
 * @deprecated [T-52] 普通职位原页与聊天页已统一收口至用户默认浏览器（零 Cookie 共享），
 * 请新代码直接调用 {@link openInUserBrowser}；仅滑块/安全验证页调用 {@link openRiskVerifyInControlledBrowser}。
 */
export async function openInControlledBrowser(url?: string | null, _platform?: string): Promise<void> {
  openInUserBrowser(url)
}

/**
 * 绑定到 `<a href={url} target="_blank">` 的点击事件：
 * [T-52] 统一在用户自己的系统默认浏览器中打开原页（不向受控采集浏览器塞人工页签，不共享 Cookie）；
 * 按住 Ctrl / Cmd / Shift 或中键时保留原生打开方式。
 */
export function handleControlledJobLinkClick(
  event: {
    button?: number
    ctrlKey?: boolean
    metaKey?: boolean
    shiftKey?: boolean
    altKey?: boolean
    preventDefault: () => void
    stopPropagation: () => void
  },
  url?: string | null,
  _platform?: string,
  stopPropagation = false
): void {
  if (!url) return
  if (stopPropagation) {
    event.stopPropagation()
  }
  if (
    event.ctrlKey ||
    event.metaKey ||
    event.shiftKey ||
    event.altKey ||
    (event.button != null && event.button !== 0)
  ) {
    return
  }
  event.preventDefault()
  openInUserBrowser(url)
}
