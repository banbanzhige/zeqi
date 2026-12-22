export type SanitizeSummary = {
  totalMasked: number
  phoneCount: number
  emailCount: number
  idCardCount: number
  messagingCount: number
  addressCount: number
  personalInfoCount: number
}

export type ParsedResumeProject = {
  name: string
  period?: string
  role?: string
  techStack: string[]
  highlights: string[]
}

export type ParsedResumeDraft = {
  userDegree: string
  yearsOfExperience?: number | null
  suggestedTargetLevels: string[]
  suggestedTargetRoles: string[]
  coreSkills: string[]
  bonusSkills: string[]
  homeCity: string
  expectedSalaryMinK?: number | null
  expectedSalaryMaxK?: number | null
  summaryText: string
  structuredMarkdown: string
  projects?: ParsedResumeProject[]
}

export type ResumeSummary = {
  id: number
  title: string
  fileName: string
  fileExt: string
  fileSize: number
  pageCount?: number | null
  fileSha256?: string
  extractionStatus: 'OK' | 'SCANNED_IMAGE_ONLY' | 'IMAGE_ONLY' | 'MANUAL' | 'FAILED' | string
  parseMode: 'AI_STRUCTURED' | 'LOCAL_RULE' | 'RAW_ONLY' | string
  modelUsed?: string | null
  maskedCount: number
  active: boolean
  rawTextLength?: number
  sanitizedTextLength?: number
  structuredMarkdownLength?: number
  fileUrl?: string
  hasSourceFile?: boolean
  hasImageResume?: boolean
  imageUrl?: string | null
  imageSize?: number | null
  imagePredatesSuggestion?: boolean
  summaryText?: string | null
  roleTags?: string[]
  projectCount?: number
  resumeKind?: 'MASTER' | 'TAILORED' | string
  parentResumeId?: number | null
  targetPlatform?: string | null
  platformSyncSource?: string | null
  targetJobId?: number | null
  targetTrackId?: number | null
  targetJobTitle?: string | null
  targetCompanyName?: string | null
  targetJobSalary?: string | null
  targetJobUrl?: string | null
  targetJobStatusBucket?: 'PENDING' | 'DELIVERED' | 'INTERVIEW' | 'CLOSED' | 'CUSTOM' | string
  targetJobStatusLabel?: string | null
  targetJobClosed?: boolean
  hasTailorReport?: boolean
  tailorStale?: boolean
  rewriteCount?: number
  createdAt?: string
  updatedAt?: string
}

export type TailorJobCandidate = {
  platform: string
  jobId: number
  trackId?: number | null
  jobName: string
  companyName: string
  salary?: string
  location?: string
  grade?: string | null
  totalScore?: number | null
  hasAiReport?: boolean
  hasJobDescription?: boolean
  existingTailoredResumeId?: number | null
  existingTailoredResumeTitle?: string | null
}

export type TailorRewriteItem = {
  section?: string
  projectName?: string
  originalFocus?: string
  suggestedRewrite: string
  rationale?: string
}

export type TailorKeywordAlignment = {
  keyword: string
  status?: 'MATCHED' | 'EMPHASIZE' | 'GAP' | string
  actionHint?: string
}

export type ResumeTailorWorkbenchResult = {
  savedResumeId?: number | null
  sourceResumeId: number
  sourceResumeTitle: string
  sourceResumeUpdatedAt?: string | null
  sourceJobInputHash?: string | null
  targetPlatform: string
  targetJobId?: number | null
  targetTrackId?: number | null
  targetJobTitle: string
  targetCompanyName?: string
  targetSalary?: string
  targetLocation?: string
  modelUsed?: string
  generatedAt?: string
  targetPositioning?: string
  tailoredSummary?: string
  tailoredGreeting?: string
  tailoredMarkdown: string
  priorityOrder: string[]
  rewriteSuggestions: TailorRewriteItem[]
  keywordAlignments: TailorKeywordAlignment[]
  trimSuggestions: string[]
  warnings: string[]
}

export type DuplicateResumeHint = {
  id: number
  title: string
  fileName: string
  createdAt?: string
}

export type ResumeReviewPayload = {
  resume: ResumeSummary
  draft: ParsedResumeDraft
  sanitizeSummary: SanitizeSummary
  warnings: string[]
  duplicateOf?: DuplicateResumeHint | null
  reusedExisting?: boolean
  sanitizedText?: string
}

export type SyncBossImageResult = {
  renderedPages: number
  totalPages: number
  width: number
  height: number
  format: string
  sizeBytes: number
  warnings?: string[]
  message?: string
}

export const RESUME_LEVEL_LABELS: Record<string, string> = {
  JUNIOR: '基层 / 初级',
  MID: '中层 / 骨干',
  SENIOR: '高级 / 资深',
  STAFF_EXPERT: '架构 / 专家',
  MANAGER: '管理岗',
}

export function formatResumeFileSize(bytes?: number | null): string {
  if (!bytes || bytes <= 0) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

export function mergeUniqueCaseInsensitive(existing: string[], incoming: string[]): string[] {
  const seen = new Set<string>()
  const result: string[] = []
  for (const item of [...existing, ...incoming]) {
    const trimmed = (item || '').trim()
    if (!trimmed) continue
    const key = trimmed.toLowerCase()
    if (!seen.has(key)) {
      seen.add(key)
      result.push(trimmed)
    }
  }
  return result
}

export function diffNewItemsCaseInsensitive(existing: string[], incoming: string[]): string[] {
  const existingSet = new Set(existing.map((s) => s.trim().toLowerCase()))
  const seen = new Set<string>()
  const added: string[] = []
  for (const item of incoming) {
    const trimmed = (item || '').trim()
    if (!trimmed) continue
    const key = trimmed.toLowerCase()
    if (!existingSet.has(key) && !seen.has(key)) {
      seen.add(key)
      added.push(trimmed)
    }
  }
  return added
}

export function formatParseModeLabel(parseMode?: string, extractionStatus?: string): string {
  if (extractionStatus === 'IMAGE_ONLY') return '纯图简历'
  if (extractionStatus === 'MANUAL') return '在线创建'
  if (extractionStatus === 'SCANNED_IMAGE_ONLY') return '扫描件待处理'
  if (parseMode === 'AI_STRUCTURED') return 'AI 已识别'
  if (parseMode === 'LOCAL_RULE') return '本地提取'
  return '仅存原件'
}

export type OnlineSyncCheckItem = {
  section: string
  severity: 'HIGH' | 'MEDIUM' | 'INFO' | string
  gap: string
  suggestedCopy: string
}

export type OnlineResumeCompareReport = {
  onlineResumeId: number
  onlineResumeTitle: string
  onlinePlatform: string
  localMasterResumeId: number
  localMasterResumeTitle: string
  mode: 'AI_ENHANCED' | 'LOCAL_DIFF' | string
  modelUsed?: string | null
  consistencyScore: number
  executiveSummary: string
  missingCoreSkills: string[]
  missingBonusSkills: string[]
  missingQuantifiedHighlights: string[]
  profileMismatches: string[]
  checklist: OnlineSyncCheckItem[]
}

export type AdvantageVersion = {
  label: string
  styleTag: string
  text: string
  charCount: number
  highlights: string[]
}

export type OptimizeAdvantageResult = {
  resumeId: number
  resumeTitle: string
  targetTrackName?: string | null
  mode: 'AI_POLISHED' | 'LOCAL_RULE' | string
  modelUsed?: string | null
  currentAdvantage: string
  currentCharCount: number
  diagnosticChecks: string[]
  versions: AdvantageVersion[]
}
