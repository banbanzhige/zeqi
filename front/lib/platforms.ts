/**
 * Phase 5：多平台统一工作台元数据与能力清单（Capabilities）。
 *
 * 所有平台（Boss / 智联 / 猎聘 / 51job）共用同一套决策工作台组件，
 * 通过本清单声明品牌色、投递交互模式与字段能力，缺失能力自动优雅降级，
 * 严禁在 UI 组件中硬编码 if (platform === ...)。
 */

export type PlatformId = 'boss' | 'zhilian' | 'liepin' | 'job51' | 'soe' | 'wpin' | 'gxrc'

export type PlatformDeliveryMode =
  | 'CHAT_GREETING'
  | 'QUICK_CHAT'
  | 'ONE_CLICK_APPLY'
  | 'EXTERNAL_LINK_ONLY'

export interface PlatformCapabilities {
  platform: PlatformId
  displayName: string
  shortLabel: string
  deliveryMode: PlatformDeliveryMode
  hasHrActiveStatus: boolean
  hasNativeGeoCoords: boolean
  supportsDetailFetch: boolean
  supportsImageResume: boolean
  supportsAutoDeliver: boolean
  supportsSingleDeliver: boolean
  supportsMonitor: boolean
  scoringEnabled: boolean
  requiresLogin: boolean
  supportsExpectationsSync: boolean
  overseas?: boolean
  optInByDefault?: boolean
}

export interface PlatformDescriptor extends PlatformCapabilities {
  routePath: string
  /** 平台原生任务/配置 API 前缀（如 /api/{apiPrefix}/...，51job 兼容保留为 "51job"） */
  apiPrefix: string
  /** 登录态 SSE connected 事件键前缀（如 zhilianLoggedIn / job51LoggedIn） */
  sseKey: string
  accentHex: string
  badgeClassName: string
  deliverActionLabel: string
  deliverDoneLabel: string
  externalLinkFallbackLabel: string
}

export const PLATFORM_DESCRIPTORS: Record<PlatformId, PlatformDescriptor> = {
  boss: {
    platform: 'boss',
    displayName: 'Boss直聘',
    shortLabel: 'Boss',
    routePath: '/boss',
    apiPrefix: 'boss',
    sseKey: 'boss',
    accentHex: '#00BEBD',
    badgeClassName: 'bg-[#00BEBD]/12 text-[#008e8d] dark:text-[#2dd4bf] border-[#00BEBD]/25',
    deliveryMode: 'CHAT_GREETING',
    deliverActionLabel: '打招呼',
    deliverDoneLabel: '已投递',
    externalLinkFallbackLabel: '前往 Boss 原页',
    hasHrActiveStatus: true,
    hasNativeGeoCoords: true,
    supportsDetailFetch: true,
    supportsImageResume: true,
    supportsAutoDeliver: true,
    supportsSingleDeliver: true,
    supportsMonitor: true,
    scoringEnabled: true,
    requiresLogin: true,
    supportsExpectationsSync: true,
  },
  zhilian: {
    platform: 'zhilian',
    displayName: '智联招聘',
    shortLabel: '智联',
    routePath: '/zhilian',
    apiPrefix: 'zhilian',
    sseKey: 'zhilian',
    accentHex: '#2563EB',
    badgeClassName: 'bg-blue-500/12 text-blue-700 dark:text-blue-300 border-blue-500/25',
    deliveryMode: 'ONE_CLICK_APPLY',
    deliverActionLabel: '投递简历',
    deliverDoneLabel: '已投递',
    externalLinkFallbackLabel: '前往智联投递',
    hasHrActiveStatus: true,
    hasNativeGeoCoords: true,
    supportsDetailFetch: true,
    supportsImageResume: false,
    supportsAutoDeliver: true,
    supportsSingleDeliver: true,
    supportsMonitor: true,
    scoringEnabled: true,
    requiresLogin: true,
    supportsExpectationsSync: true,
  },
  liepin: {
    platform: 'liepin',
    displayName: '猎聘',
    shortLabel: '猎聘',
    routePath: '/liepin',
    apiPrefix: 'liepin',
    sseKey: 'liepin',
    accentHex: '#F97316',
    badgeClassName: 'bg-orange-500/12 text-orange-700 dark:text-orange-300 border-orange-500/25',
    deliveryMode: 'QUICK_CHAT',
    deliverActionLabel: '聊一聊',
    deliverDoneLabel: '已沟通',
    externalLinkFallbackLabel: '前往猎聘沟通',
    hasHrActiveStatus: true,
    hasNativeGeoCoords: false,
    supportsDetailFetch: true,
    supportsImageResume: false,
    supportsAutoDeliver: true,
    supportsSingleDeliver: true,
    supportsMonitor: true,
    scoringEnabled: true,
    requiresLogin: true,
    supportsExpectationsSync: true,
  },
  job51: {
    platform: 'job51',
    displayName: '51job',
    shortLabel: '51job',
    routePath: '/51job',
    apiPrefix: '51job',
    sseKey: 'job51',
    accentHex: '#EA580C',
    badgeClassName: 'bg-amber-500/12 text-amber-800 dark:text-amber-300 border-amber-500/25',
    deliveryMode: 'ONE_CLICK_APPLY',
    deliverActionLabel: '申请职位',
    deliverDoneLabel: '已投递',
    externalLinkFallbackLabel: '前往 51job 投递',
    hasHrActiveStatus: true,
    hasNativeGeoCoords: true,
    supportsDetailFetch: true,
    supportsImageResume: false,
    supportsAutoDeliver: true,
    supportsSingleDeliver: true,
    supportsMonitor: true,
    scoringEnabled: true,
    requiresLogin: true,
    supportsExpectationsSync: true,
  },
  soe: {
    platform: 'soe',
    displayName: '央国企招聘',
    shortLabel: '央国企',
    routePath: '/soe',
    apiPrefix: 'soe',
    sseKey: 'soe',
    accentHex: '#B45309',
    badgeClassName: 'bg-amber-700/12 text-amber-800 dark:text-amber-300 border-amber-700/25',
    deliveryMode: 'EXTERNAL_LINK_ONLY',
    deliverActionLabel: '前往官网网申',
    deliverDoneLabel: '已网申',
    externalLinkFallbackLabel: '前往官网网申',
    hasHrActiveStatus: false,
    hasNativeGeoCoords: false,
    supportsDetailFetch: false,
    supportsImageResume: false,
    supportsAutoDeliver: false,
    supportsSingleDeliver: false,
    supportsMonitor: true,
    scoringEnabled: true,
    requiresLogin: false,
    supportsExpectationsSync: false,
    overseas: false,
    optInByDefault: false,
  },
  wpin: {
    platform: 'wpin',
    displayName: '外聘网',
    shortLabel: '外聘',
    routePath: '/wpin',
    apiPrefix: 'wpin',
    sseKey: 'wpin',
    accentHex: '#FF5B34',
    badgeClassName: 'bg-[#FF5B34]/12 text-[#D9431F] dark:text-[#FF8566] border-[#FF5B34]/25',
    deliveryMode: 'ONE_CLICK_APPLY',
    deliverActionLabel: '投递简历',
    deliverDoneLabel: '已投递',
    externalLinkFallbackLabel: '前往外聘网原页',
    hasHrActiveStatus: true,
    hasNativeGeoCoords: false,
    supportsDetailFetch: true,
    supportsImageResume: false,
    supportsAutoDeliver: false,
    supportsSingleDeliver: true,
    supportsMonitor: true,
    scoringEnabled: true,
    requiresLogin: true,
    supportsExpectationsSync: true,
    overseas: true,
    optInByDefault: false,
  },
  gxrc: {
    platform: 'gxrc',
    displayName: '广西人才网',
    shortLabel: '广西人才',
    routePath: '/gxrc',
    apiPrefix: 'gxrc',
    sseKey: 'gxrc',
    accentHex: '#059669',
    badgeClassName: 'bg-emerald-600/12 text-emerald-800 dark:text-emerald-300 border-emerald-600/25',
    deliveryMode: 'EXTERNAL_LINK_ONLY',
    deliverActionLabel: '前往广西人才网原页',
    deliverDoneLabel: '已投递',
    externalLinkFallbackLabel: '前往广西人才网原页',
    hasHrActiveStatus: true,
    hasNativeGeoCoords: true,
    supportsDetailFetch: true,
    supportsImageResume: false,
    supportsAutoDeliver: false,
    supportsSingleDeliver: false,
    supportsMonitor: true,
    scoringEnabled: true,
    requiresLogin: true,
    supportsExpectationsSync: true,
    overseas: false,
    optInByDefault: false,
  },
}

export const PLATFORM_VISIBILITY_CHANGED_EVENT = 'zeqi:platform-visibility-changed'
export const OPTIONAL_PLATFORMS_CHANGED_EVENT = PLATFORM_VISIBILITY_CHANGED_EVENT

export function notifyPlatformVisibilityChanged(hiddenPlatforms?: string[]): void {
  if (typeof window === 'undefined') return
  window.dispatchEvent(
    new CustomEvent(PLATFORM_VISIBILITY_CHANGED_EVENT, { detail: hiddenPlatforms ?? null })
  )
}

export function notifyOptionalPlatformsChanged(hiddenPlatforms?: string[]): void {
  notifyPlatformVisibilityChanged(hiddenPlatforms)
}

export function normalizePlatformId(platform?: string | null): PlatformId {
  const raw = (platform || 'boss').trim().toLowerCase()
  if (raw === '51job' || raw === 'job51') return 'job51'
  if (raw === 'zhilian') return 'zhilian'
  if (raw === 'liepin') return 'liepin'
  if (raw === 'soe' || raw === '央国企' || raw === '央国企招聘') return 'soe'
  if (raw === 'wpin' || raw === 'wpinjobs' || raw === '外聘' || raw === '外聘网') return 'wpin'
  if (raw === 'gxrc' || raw === 'gxrc.com' || raw === '广西人才' || raw === '广西人才网') return 'gxrc'
  return 'boss'
}

/**
 * 各招聘平台官方在线简历管理页地址（仅用于通过择栖受控浏览器直达，便于用户手动更新在线简历或更换附件 PDF）。
 */
export const PLATFORM_ONLINE_RESUME_URLS: Partial<Record<PlatformId, string>> = {
  boss: 'https://www.zhipin.com/web/geek/resume',
  zhilian: 'https://i.zhaopin.com/resume',
  liepin: 'https://c.liepin.com/resume/edit',
  job51: 'https://www.51job.com/resume/center',
  gxrc: 'https://my.gxrc.com/',
  wpin: 'https://www.wpinjobs.com/personal/resume_list.htm',
}

export function getPlatformOnlineResumeUrl(platform?: string | null): string | null {
  if (!platform) return null
  const raw = platform.trim().toLowerCase()
  if (raw === 'custom' || raw === 'soe') return null
  return PLATFORM_ONLINE_RESUME_URLS[normalizePlatformId(raw)] ?? null
}

export function getPlatformDescriptor(platform?: string | null): PlatformDescriptor {
  return PLATFORM_DESCRIPTORS[normalizePlatformId(platform)]
}

/** 首次同步开启推荐流时，仅更新与原保存值相同的草稿。 */
export function mergeAutoEnabledExpectFeed<T extends { enableExpectFeed?: number }>(draft: T, previousSaved?: number): T {
  return (draft.enableExpectFeed ?? 0) === (previousSaved ?? 0) && draft.enableExpectFeed !== 1
    ? { ...draft, enableExpectFeed: 1 }
    : draft
}

export function scoringPlatformPath(platform: PlatformId, subPath: string): string {
  const cleanSub = subPath.startsWith('/') ? subPath : `/${subPath}`
  return `/api/scoring/${platform}${cleanSub}`
}
