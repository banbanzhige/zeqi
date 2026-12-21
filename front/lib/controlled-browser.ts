import { API_BASE } from '@/lib/api'
import { requestOpenRemoteBrowser } from '@/lib/remote-browser'

const FALLBACK_NOTICE_ID = 'controlled-browser-fallback'

function showControlledNotice(text: string, fallbackUrl?: string, linkLabel = '用浏览器打开') {
  if (typeof document === 'undefined') return
  document.getElementById(FALLBACK_NOTICE_ID)?.remove()
  const notice = document.createElement('aside')
  notice.id = FALLBACK_NOTICE_ID
  notice.setAttribute('aria-label', '打开原页提示')
  notice.className = 'fixed inset-x-4 bottom-4 z-[100000] flex flex-wrap items-center gap-x-3 gap-y-1 rounded-xl border border-border bg-popover px-4 py-2 text-sm text-popover-foreground shadow-lg sm:left-auto'

  const message = document.createElement('p')
  message.setAttribute('role', 'alert')
  message.textContent = text
  notice.append(message)

  if (fallbackUrl) {
    const link = document.createElement('a')
    link.href = fallbackUrl
    link.target = '_blank'
    link.rel = 'noopener noreferrer'
    link.className = 'inline-flex min-h-11 items-center rounded px-1 font-semibold underline underline-offset-4 focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2'
    link.textContent = linkLabel
    link.addEventListener('click', () => notice.remove())
    notice.append(link)
  }

  const close = document.createElement('button')
  close.type = 'button'
  close.className = 'min-h-11 rounded px-2 hover:bg-accent focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2'
  close.textContent = '关闭'
  close.addEventListener('click', () => notice.remove())

  notice.append(close)
  document.body.appendChild(notice)
}

const CONTROLLED_COMMERCIAL_DOMAINS = [
  'zhipin.com',
  'zhaopin.com',
  'liepin.com',
  '51job.com',
  'wpinjobs.com',
  'gxrc.com',
]

export const RESEARCH_CHECK_PLATFORM = 'research_check'
export type ResearchCheckBrowserMode = 'controlled' | 'system'
export const RESEARCH_CHECK_BROWSER_MODE_KEY = 'zeqi_research_check_browser_mode'
export const RESEARCH_CHECK_BROWSER_MODE_EVENT = 'zeqi:research-check-browser-mode-change'

export function getResearchCheckBrowserMode(): ResearchCheckBrowserMode {
  if (typeof window === 'undefined') return 'controlled'
  try {
    return window.localStorage.getItem(RESEARCH_CHECK_BROWSER_MODE_KEY) === 'system'
      ? 'system'
      : 'controlled'
  } catch {
    return 'controlled'
  }
}

export function setResearchCheckBrowserMode(mode: ResearchCheckBrowserMode): void {
  if (typeof window === 'undefined') return
  const normalized: ResearchCheckBrowserMode = mode === 'system' ? 'system' : 'controlled'
  try {
    window.localStorage.setItem(RESEARCH_CHECK_BROWSER_MODE_KEY, normalized)
  } catch {
    // 忽略受限环境存储异常
  }
  try {
    window.dispatchEvent(new CustomEvent(RESEARCH_CHECK_BROWSER_MODE_EVENT, { detail: normalized }))
  } catch {
    // 忽略事件派发异常
  }
}

const RESEARCH_CHECK_RULES: ReadonlyArray<{
  origin: string
  path: string
  param: string
  optionalType?: string
}> = [
  { origin: 'https://www.zhihu.com', path: '/search', param: 'q', optionalType: 'content' },
  { origin: 'https://www.xiaohongshu.com', path: '/search_result', param: 'keyword' },
  { origin: 'https://maimai.cn', path: '/web/search_center', param: 'query', optionalType: 'feed' },
  { origin: 'https://www.qcc.com', path: '/web/search', param: 'key' },
]

function isSameTrustedOrigin(candidate: URL, trustedOrigin: string): boolean {
  try {
    const globalOrigin = (
      globalThis as typeof globalThis & {
        Origin?: { from(input: URL | string): { isSameOrigin(other: unknown): boolean } }
      }
    ).Origin
    if (globalOrigin && typeof globalOrigin.from === 'function') {
      return globalOrigin.from(candidate).isSameOrigin(globalOrigin.from(trustedOrigin))
    }
    const trusted = new URL(trustedOrigin)
    return candidate.origin !== 'null' && candidate.origin === trusted.origin
  } catch {
    return false
  }
}

/**
 * 严格校验「一键核查」只读外链：仅允许 https + 精确同源 + 精确搜索路径 + 授权查询参数，
 * 拒绝子域重定向（如 link.zhihu.com）、未授权参数、自定义端口、认证信息与 fragment 拼接。
 */
export function isAllowedResearchCheckUrl(url?: string | URL | null): boolean {
  let target: URL
  try {
    target = url instanceof URL ? url : new URL(String(url || '').trim())
  } catch {
    return false
  }
  if (target.protocol !== 'https:' || target.username || target.password || target.hash) {
    return false
  }
  if (target.port !== '' && target.port !== '443') {
    return false
  }
  return RESEARCH_CHECK_RULES.some((rule) => {
    if (!isSameTrustedOrigin(target, rule.origin)) return false
    if (target.pathname !== rule.path) return false
    let foundRequired = false
    let foundType = false
    for (const [k, v] of target.searchParams.entries()) {
      if (k === rule.param) {
        if (foundRequired || !v.trim()) return false
        foundRequired = true
      } else if (k === 'type' && rule.optionalType) {
        if (foundType || v !== rule.optionalType) return false
        foundType = true
      } else {
        return false
      }
    }
    return foundRequired
  })
}

function isControlledCommercialHost(hostname: string): boolean {
  const lower = hostname.toLowerCase().replace(/\.+$/, '')
  return CONTROLLED_COMMERCIAL_DOMAINS.some(
    (domain) => lower === domain || lower.endsWith(`.${domain}`)
  )
}

function showBrowserLink(url: string, text = '原页未能自动打开', linkLabel = '用浏览器打开') {
  showControlledNotice(text, url, linkLabel)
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
 * 仅用于免登录公开站点或外部非托管链接，在用户自己的系统默认浏览器中打开。
 * // [PIT-08] Boss 直聘与智联招聘服务端实施 PC 网页端账号级单会话互踢，严禁将商业招聘平台原页/聊天页导流到此函数（2026-12-21 真机实证）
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
 * 当受控窗口忙碌、超时或失败时严禁自动回退到用户系统浏览器，由调用方明确提示用户在专用窗口中完成验证。
 */
export async function openRiskVerifyInControlledBrowser(
  url?: string | null,
  platform?: string
): Promise<RiskVerifyOpenResult> {
  let target: URL
  try {
    target = new URL((url || '').trim())
  } catch {
    return { opened: false, message: '验证页链接无效，请直接切到择栖专用窗口完成验证' }
  }
  if (target.protocol !== 'https:' && target.protocol !== 'http:') {
    return { opened: false, message: '验证页链接协议不支持，请直接切到择栖专用窗口完成验证' }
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
      requestOpenRemoteBrowser({
        title: '远程受控浏览器 · 安全验证',
        reason: '验证页已在容器内置浏览器中打开，请在此完成滑块或安全验证后继续采集。',
      })
      return { opened: true, message: typeof data.message === 'string' ? data.message : undefined }
    }
    return {
      opened: false,
      message:
        (typeof data?.message === 'string' && data.message.trim()) ||
        '未能自动在择栖专用窗口打开验证页，请等待当前任务空闲后重试，或直接切到择栖专用窗口完成验证（请勿在日常浏览器中验证）',
    }
  } catch (err) {
    const isAbort = err instanceof Error && err.name === 'AbortError'
    return {
      opened: false,
      message: isAbort
        ? '拉起择栖专用窗口超时，请直接切到择栖专用窗口完成验证后再点击继续采集（请勿在日常浏览器中验证）'
        : '未能连接择栖专用窗口，请确认后台运行正常后重试，或直接切到择栖专用窗口完成验证（请勿在日常浏览器中验证）',
    }
  } finally {
    clearTimeout(timeout)
  }
}

/**
 * [T-52] 优先在择栖已登录的专用受控窗口中打开商业招聘平台原岗页或聊天页：
 * // [PIT-08] Boss 直聘与智联招聘服务端实施 PC 网页端单会话互踢，电脑端必须共用择栖受控窗口登录态，避免在另一电脑浏览器重复扫码导致掉线（2026-12-21 真机实证）
 * - 免登录公开源（央国企招聘 `soe`）或非六大商业招聘平台域名（后端 400 拒收）直接走系统浏览器；
 * - 受控窗口忙碌（`BUSY`）、超时或受控打开失败时仅弹出轻提示，严禁静默跳系统浏览器诱导重复登录。
 */
export async function openInControlledBrowser(url?: string | null, platform?: string): Promise<void> {
  let target: URL
  try {
    target = new URL((url || '').trim())
  } catch {
    return
  }
  if (target.protocol !== 'https:' && target.protocol !== 'http:') return

  // 免登录公开招聘源（央国企招聘）直接交由常规系统浏览器打开官网原页，绝不启动 Playwright 受控浏览器
  if (platform === 'soe') {
    openInSystemBrowser(target)
    return
  }

  const controller = new AbortController()
  const timeout = setTimeout(() => controller.abort(), 8_000)
  let res: Response
  let data: Record<string, unknown> | null = null
  try {
    res = await fetch(`${API_BASE}/api/playwright/open-url`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url: target.href, platform }),
      signal: controller.signal,
    })
    data = await res.json().catch(() => null)
  } catch (err) {
    const isAbort = err instanceof Error && err.name === 'AbortError'
    if (isAbort) {
      showControlledNotice('打开择栖专用窗口超时，请稍候重试或直接切到该窗口查看')
    } else {
      // 仅在择栖后台不可达时提供需手动点击的兜底链接，绝不自动弹窗跳转
      showBrowserLink(target.href, '暂未连上择栖后台，未能自动在专用窗口打开')
    }
    return
  } finally {
    clearTimeout(timeout)
  }

  if (res.ok && data?.success) {
    requestOpenRemoteBrowser({
      title: '远程受控浏览器',
      reason: '页面已在容器内置浏览器中打开，可在此直接浏览、扫码或完成安全验证。',
    })
    return
  }

  // 非六大商业招聘平台域名（例如外部企业官网链接）后端返回 400，交由系统浏览器安全打开
  if (res.status === 400 && !isControlledCommercialHost(target.hostname)) {
    openInSystemBrowser(target)
    return
  }

  const msg =
    (typeof data?.message === 'string' && data.message.trim()) ||
    '择栖专用窗口正忙，请稍候重试或直接切到该窗口查看（请勿在另一电脑浏览器重复登录）'
  showControlledNotice(msg)
}

/**
 * 绑定到 `<a href={url} target="_blank">` 的点击事件：
 * 普通左键点击优先走择栖专用受控窗口打开（免登录央国企走系统浏览器）；按住 Ctrl / Cmd / Shift 或中键时保留原生打开方式。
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
  platform?: string,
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
  void openInControlledBrowser(url, platform)
}

/**
 * 通过择栖受控浏览器的独立只读通道打开「一键核查」外部搜索页（知乎 / 小红书 / 脉脉 / 企查查）：
 * - 前后端双重校验精确同源与搜索路径，绝不触碰招聘平台凭证；
 * - 若受控窗口正忙或拉起失败，绝不静默跳走系统浏览器，仅展示轻提示并提供手动「改用系统浏览器打开」按钮。
 */
export async function openResearchCheckInControlledBrowser(
  url?: string | null,
  siteLabel?: string
): Promise<void> {
  let target: URL
  try {
    target = new URL((url || '').trim())
  } catch {
    return
  }
  if (!isAllowedResearchCheckUrl(target)) {
    showControlledNotice('该核查链接不在受控核查白名单内，已拦截打开')
    return
  }

  const label = siteLabel ? `「${siteLabel}」` : '外部'
  const controller = new AbortController()
  const timeout = setTimeout(() => controller.abort(), 12_000)
  let res: Response
  let data: Record<string, unknown> | null = null
  try {
    res = await fetch(`${API_BASE}/api/playwright/open-url`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url: target.href, platform: RESEARCH_CHECK_PLATFORM }),
      signal: controller.signal,
    })
    data = await res.json().catch(() => null)
  } catch (err) {
    const isAbort = err instanceof Error && err.name === 'AbortError'
    showBrowserLink(
      target.href,
      isAbort
        ? `在择栖专用窗口打开${label}核查页超时，可稍候重试`
        : `暂未连上择栖后台，未能自动在专用窗口打开${label}核查页`,
      '改用系统浏览器打开'
    )
    return
  } finally {
    clearTimeout(timeout)
  }

  if (res.ok && data?.success) {
    requestOpenRemoteBrowser({
      title: '远程受控浏览器 · 背调核查',
      reason: '外部核查页已在容器内置浏览器只读窗口中打开，可直接查看。',
    })
    return
  }

  const msg =
    (typeof data?.message === 'string' && data.message.trim()) ||
    `择栖专用窗口暂未能打开${label}核查页，请稍候重试`
  if (data?.fallbackToSystemBrowser === true || res.status === 400) {
    showBrowserLink(target.href, msg, '改用系统浏览器打开')
    return
  }
  showControlledNotice(msg)
}

/**
 * 绑定到「一键核查」`<a href={url} target="_blank">` 的点击事件：
 * 默认收口到择栖受控浏览器只读通道（内置窗口登录一次可持久记住）；若用户切换为「系统浏览器」偏好，
 * 或按住 Ctrl / Cmd / Shift / 中键点击，则在严格通过核查白名单校验后走系统默认浏览器打开。
 */
export function handleControlledResearchLinkClick(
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
  siteLabel?: string,
  stopPropagation = false,
  browserMode?: ResearchCheckBrowserMode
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
  const effectiveMode = browserMode ?? getResearchCheckBrowserMode()
  if (effectiveMode === 'system') {
    if (!isAllowedResearchCheckUrl(url)) {
      showControlledNotice('该核查链接不在核查白名单内，已拦截打开')
      return
    }
    openInUserBrowser(url)
    return
  }
  void openResearchCheckInControlledBrowser(url, siteLabel)
}
