export interface SoeConfig {
  monitorEnabled: boolean
  monitorIntervalMinutes: number
  monitorActiveHours: string
  targetCities: string[]
  iguopinCityWideFetch: boolean
  iguopinKeywordFetch: boolean
  ncssIncludeUnclassified: boolean
  ncssIncludePrivate: boolean
  recruitmentTypes: string[]
  iguopinMaxScanPerCity: number
  iguopinMaxScanPerKeyword: number
  ncssMaxScanPerCity: number
  atsMaxJobsPerSource: number
  deadlineRemindDays: number
  autoArchiveExpired: boolean
  catalogRemoteUrl?: string | null
  updatedAt?: string | null
}

export const DEFAULT_SOE_CONFIG: SoeConfig = {
  monitorEnabled: false,
  monitorIntervalMinutes: 360,
  monitorActiveHours: '08:00-22:00',
  targetCities: [],
  iguopinCityWideFetch: true,
  iguopinKeywordFetch: false,
  ncssIncludeUnclassified: true,
  ncssIncludePrivate: false,
  recruitmentTypes: ['CAMPUS', 'SOCIAL', 'INTERN', 'GENERAL'],
  iguopinMaxScanPerCity: 120,
  iguopinMaxScanPerKeyword: 60,
  ncssMaxScanPerCity: 80,
  atsMaxJobsPerSource: 200,
  deadlineRemindDays: 3,
  autoArchiveExpired: true,
  catalogRemoteUrl: null,
}

export interface SoeSourceItem {
  id: string
  name: string
  engine: string
  tier: string
  tenant?: string | null
  groupName?: string | null
  companyNature?: string | null
  companyTier?: string | null
  industry?: string | null
  province?: string | null
  officialDomain?: string | null
  homeUrl?: string | null
  listUrl?: string | null
  description?: string | null
  custom: boolean
  enabled: boolean
  recommendedByCity?: boolean
  autoPaused: boolean
  consecutiveFailures: number
  lastFetchedCount: number
  lastAttemptAt?: string | null
  lastSuccessAt?: string | null
  lastError?: string | null
}

export interface OfficialPortalDef {
  id: string
  name: string
  groupName?: string | null
  industry?: string | null
  officialDomain?: string | null
  url: string
  note?: string | null
}

export interface CalendarMilestoneDef {
  months: string
  title: string
  category?: string | null
  targetAudience?: string | null
  tip?: string | null
}

export interface ExtractedSoeRow {
  rowIndex: number
  positionCode?: string | null
  companyName?: string | null
  jobName?: string | null
  location?: string | null
  degree?: string | null
  effectiveDegree?: string | null
  majorRequirements?: string | null
  experience?: string | null
  salary?: string | null
  headCount?: string | null
  deadlineText?: string | null
  jobUrl?: string | null
  recruitmentType?: string | null
  notes?: string | null
  riskFlags?: string[]
  eligibility?: 'ELIGIBLE' | 'MAYBE' | 'INELIGIBLE' | string
  matchScore?: number
  matchReasons?: string[]
  mismatchReasons?: string[]
}

export interface NoticeScreenResult {
  sourceTitle?: string | null
  sourceUrl?: string | null
  officialDomain?: string | null
  extractionMode?: string | null
  aiUsed?: boolean
  aiAvailable?: boolean
  totalCount: number
  eligibleCount: number
  maybeCount: number
  ineligibleCount: number
  userProfileSummary?: string | null
  attachmentLinks?: string[]
  warnings?: string[]
  rows: ExtractedSoeRow[]
}

export interface TableImportResult {
  sourceName?: string | null
  totalRows: number
  importedNewCount: number
  updatedExistingCount: number
  skippedRowCount: number
  warnings?: string[]
  sampleTitles?: string[]
}

export function formatRecruitmentTypeLabel(type?: string | null): string {
  switch ((type || '').toUpperCase()) {
    case 'CAMPUS':
      return '校招'
    case 'SOCIAL':
      return '社招'
    case 'INTERN':
      return '实习'
    case 'GENERAL':
      return '综合'
    default:
      return ''
  }
}

export function formatCompanyTierLabel(tier?: string | null): string {
  switch ((tier || '').toUpperCase()) {
    case 'CENTRAL_SOE':
      return '央企'
    case 'PROVINCIAL_SOE':
      return '省属国企'
    case 'MUNICIPAL_SOE':
      return '市属国企'
    case 'STATE_BANK':
      return '国有银行/金融'
    case 'PUBLIC_INSTITUTION':
      return '机关/事业/院所'
    default:
      return ''
  }
}

export function formatDeadlineCountdown(deadlineAt?: string | null): {
  label: string
  urgent: boolean
  expired: boolean
  dateStr: string
} | null {
  if (!deadlineAt) return null
  const parsed = new Date(deadlineAt.replace(' ', 'T'))
  if (Number.isNaN(parsed.getTime())) return null
  const diffMs = parsed.getTime() - Date.now()
  const dateStr = deadlineAt.slice(0, 10)
  if (diffMs < 0) {
    return { label: '已截止', urgent: false, expired: true, dateStr }
  }
  const days = Math.ceil(diffMs / (24 * 60 * 60 * 1000))
  if (days <= 1) {
    return { label: '今天/明日截止', urgent: true, expired: false, dateStr }
  }
  if (days <= 3) {
    return { label: `剩 ${days} 天截止`, urgent: true, expired: false, dateStr }
  }
  if (days <= 15) {
    return { label: `剩 ${days} 天`, urgent: false, expired: false, dateStr }
  }
  return { label: `截止 ${dateStr.slice(5)}`, urgent: false, expired: false, dateStr }
}
