import type { PlatformId } from '@/lib/platforms'

export const STARS_CHANGED_EVENT = 'zeqi:stars-changed'

export function notifyStarsChanged(starredCount?: number): void {
  if (typeof window === 'undefined') return
  window.dispatchEvent(
    new CustomEvent(STARS_CHANGED_EVENT, {
      detail: typeof starredCount === 'number' ? starredCount : null,
    })
  )
}

export function buildExploreUrl(params: {
  company?: string | null
  role?: string | null
  city?: string | null
  tab?: 'search' | 'stars'
  autoLocal?: boolean
}): string {
  const sp = new URLSearchParams()
  if (params.tab && params.tab !== 'search') sp.set('tab', params.tab)
  if (params.company?.trim()) sp.set('company', params.company.trim())
  if (params.role?.trim()) sp.set('role', params.role.trim())
  if (params.city?.trim()) sp.set('city', params.city.trim())
  if (params.autoLocal) sp.set('autoLocal', '1')
  const qs = sp.toString()
  return qs ? `/explore?${qs}` : '/explore'
}

export interface PlatformReadinessDto {
  platform: PlatformId
  displayName: string
  shortLabel: string
  supportsLiveSearch: boolean
  requiresLogin: boolean
  loggedIn: boolean
  savedSession: boolean
  riskCooldown: boolean
  cooldownRemainSeconds: number
  readyForLiveSearch: boolean
  statusText: string
}

export interface PlatformSearchStatusDto {
  platform: PlatformId
  displayName: string
  shortLabel: string
  status:
    | 'SUCCESS'
    | 'LOCAL_ONLY'
    | 'SKIPPED'
    | 'NOT_LOGGED_IN'
    | 'RISK_COOLDOWN'
    | 'VERIFY_REQUIRED'
    | 'ERROR'
  localHitCount: number
  liveHitCount: number
  elapsedMs: number
  message: string
}

export interface ExploreJobItemDto {
  platform: PlatformId
  platformLabel: string
  jobKey: string
  localRowId?: number | null
  externalJobId?: string | null
  encryptId?: string | null
  encryptUserId?: string | null

  companyName?: string | null
  jobName?: string | null
  salary?: string | null
  parsedSalaryMedianK?: number | null
  location?: string | null
  district?: string | null
  experience?: string | null
  degree?: string | null
  rawDegree?: string | null
  industry?: string | null
  companyScale?: string | null
  financingStage?: string | null
  companyAddress?: string | null
  hrName?: string | null
  hrPosition?: string | null
  hrActiveStatus?: string | null
  jobDescription?: string | null
  hasFullJd: boolean
  jobLabels: string[]
  jobUrl?: string | null
  longitude?: number | null
  latitude?: number | null

  sourceOrigin: 'LOCAL' | 'LIVE' | 'BOTH'
  localExists: boolean
  localDeliveryStatus?: string | null
  localObservationStatus?: string | null
  localIgnored: boolean
  localClosed: boolean
  linkInvalid?: boolean
  linkInvalidNote?: string | null
  linkFallback?: boolean
  fallbackExternalUrl?: string | null
  localFirstSeenAt?: string | null
  localLastSeenAt?: string | null
  localScore?: number | null
  localGrade?: string | null

  starred: boolean
  starredAt?: string | null

  previewScore?: number | null
  previewGrade?: string | null
  previewVetoed: boolean
  previewVetoReasons: string[]
  previewReasons: string[]

  relevanceRank: number
  exactCompanyMatch: boolean
  outsourceSuspect: boolean
  outsourceHint?: string | null
}

export interface BucketCountDto {
  label: string
  count: number
  ratio: number
}

export interface PlatformComparisonDto {
  platform: PlatformId
  platformLabel: string
  jobCount: number
  salaryValidCount: number
  salaryMedianK?: number | null
  salaryMinK?: number | null
  salaryMaxK?: number | null
}

export interface ExploreSearchAnalyticsDto {
  totalCount: number
  platformCount: number
  localObservedCount: number
  liveNewCount: number
  jdCoverageCount: number
  salaryValidCount: number
  salaryP25K?: number | null
  salaryMedianK?: number | null
  salaryP75K?: number | null
  lowSampleWarning: boolean
  lowSampleMessage?: string | null
  salaryBuckets: BucketCountDto[]
  platformComparisons: PlatformComparisonDto[]
  experienceBuckets: BucketCountDto[]
  degreeBuckets: BucketCountDto[]
  topSkills: BucketCountDto[]
  topCities: BucketCountDto[]
}

export interface SearchHistoryItemDto {
  id: number
  companyQuery?: string | null
  roleQuery?: string | null
  cityQuery?: string | null
  trackId?: number | null
  selectedPlatforms: string[]
  localHitCount: number
  liveHitCount: number
  lastSearchedAt?: string | null
}

export interface TargetedSearchResponse {
  company: string
  role: string
  city: string
  trackId?: number | null
  liveSearch: boolean
  searchQueryText: string
  platformStatuses: PlatformSearchStatusDto[]
  items: ExploreJobItemDto[]
  analytics: ExploreSearchAnalyticsDto
  history: SearchHistoryItemDto[]
  generatedAt?: string | null
}

export interface StarredJobChangeItem {
  id?: number
  changeType: string
  changeLabel?: string
  fieldName?: string
  oldValue?: string
  newValue?: string
  summary?: string
  detectedAt?: string
}

export interface StarredJobItemDto {
  starId: number
  platform: PlatformId
  platformLabel: string
  jobKey: string
  sourceRowId?: number | null
  companyName?: string | null
  jobName?: string | null
  salary?: string | null
  parsedSalaryMedianK?: number | null
  location?: string | null
  experience?: string | null
  degree?: string | null
  jobUrl?: string | null
  deliveryStatus?: string | null
  observationStatus?: string | null
  platformClosed: boolean
  userIgnored: boolean
  userArchived?: boolean
  staleArchived?: boolean
  linkInvalid?: boolean
  linkInvalidNote?: string | null
  linkFallback?: boolean
  fallbackExternalUrl?: string | null
  hasFullJd: boolean
  hasRecentChanges?: boolean
  recentChangeCount?: number
  recentChanges?: StarredJobChangeItem[]
  score?: number | null
  grade?: string | null
  aiScore?: number | null
  aiGrade?: string | null
  trackId?: number | null
  originType?: string | null
  note?: string | null
  localRowExists: boolean
  starredAt?: string | null
  firstSeenAt?: string | null
}

export interface DirectionCardDto {
  directionName: string
  fitSummary: string
  searchKeywords: string[]
  entryThreshold: string
  pitfallWarning: string
  suggestedCoreSkills: string[]
  suggestedCity?: string | null
}

export interface DirectionExploreResponse {
  overallSummary: string
  directions: DirectionCardDto[]
  resumeIncluded: boolean
  modelUsed?: string | null
  generatedAt?: string | null
}

export interface ExploreAiInsightResponse {
  mode: 'OVERVIEW' | 'DEEP_JD'
  headline: string
  marketVerdict: string
  dailyWorkPlainText: string
  coreRequirements: string[]
  bonusSkills: string[]
  hiddenRisks: string[]
  personalGapSummary: string
  prepActionPlan: string[]
  interviewTopics: string[]
  sampleDisclaimer: string
  totalSampleCount: number
  jdSampleCount: number
  resumeIncluded: boolean
  modelUsed?: string | null
  generatedAt?: string | null
}

export interface SampleJdFetchItemResult {
  platform: PlatformId
  jobKey: string
  localRowId?: number | null
  companyName?: string | null
  jobName?: string | null
  fetched: boolean
  closed: boolean
  jdLength: number
  message: string
  jobDescription?: string | null
  degree?: string | null
  localScore?: number | null
  localGrade?: string | null
}

export interface SampleJdFetchResponse {
  attemptedCount: number
  successCount: number
  closedCount: number
  results: SampleJdFetchItemResult[]
}

export function normalizeDegBucket(raw?: string | null): string {
  const s = (raw || '').trim()
  if (!s) return '未标注'
  if (s.includes('不限')) return '学历不限'
  if (s.includes('博士')) return '博士'
  if (s.includes('硕士') || s.includes('研究生')) return '硕士'
  if (s.includes('本科') || s.includes('统招')) return '本科'
  if (s.includes('大专') || s.includes('专科')) return '大专'
  if (s.includes('高中') || s.includes('中专') || s.includes('中技') || s.includes('初中')) return '高中/中专'
  return '未标注'
}

export const DEGREE_BUCKET_ORDER = ['学历不限', '高中/中专', '大专', '本科', '硕士', '博士', '未标注'] as const

export function rebuildDegreeBuckets(items: Pick<ExploreJobItemDto, 'degree'>[]): BucketCountDto[] {
  const total = items.length
  const counts = new Map<string, number>()
  for (const label of DEGREE_BUCKET_ORDER) counts.set(label, 0)
  for (const item of items) {
    const label = normalizeDegBucket(item.degree)
    counts.set(label, (counts.get(label) ?? 0) + 1)
  }
  return DEGREE_BUCKET_ORDER
    .map((label) => {
      const count = counts.get(label) ?? 0
      return {
        label,
        count,
        ratio: total > 0 ? Math.round((count * 1000) / total) / 10 : 0,
      }
    })
    .filter((b) => b.count > 0)
}
