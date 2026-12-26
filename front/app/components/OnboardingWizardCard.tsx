'use client'

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import Link from 'next/link'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Switch } from '@/components/ui/switch'
import { InfoTip } from '@/components/ui/tooltip'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import ResumeSanitizePreviewModal, {
  type ResumeSanitizePreviewData,
  type ResumeSanitizePreviewOutcome,
} from '@/app/components/ResumeSanitizePreviewModal'
import {
  COMM_AUTO_SYNC_ACTIVE_HOURS_OPTIONS,
  COMM_AUTO_SYNC_INTERVAL_OPTIONS,
} from '@/app/offers/components/CommAutoSyncPopover'
import {
  SearchableCitySelect,
  SearchableDistrictSelect,
  useCityDistrictOptions,
} from '@/app/components/CityDistrictPicker'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { API_BASE } from '@/lib/api'
import { gatewayOrigin, needsGatewayKeyConfirmation, resolveDraftKeySourceOrigin } from '@/lib/llm-gateway'
import type { CommAutoSyncConfig } from '@/lib/offers-badge'
import {
  type OnboardingResumeSyncTask,
  type OnboardingSmartFillTask,
  type OnboardingTasksSnapshot,
  type OnboardingTasksUpdate,
  type SmartFillResult,
  formatResumeSyncStageShort,
  getPendingSmartFillTrackIds,
  getRunningResumeSyncTasks,
  mergeOnboardingTasksSnapshot,
  mergeSmartFillResult,
} from '@/lib/onboarding-tasks'
import { isImeSafeEnter } from '@/lib/utils'
import {
  type BlacklistItem,
  type BlacklistType,
  BLACKLIST_TYPE_SHORT_LABELS,
  ONBOARDING_BLACKLIST_PRESETS,
  applyMultilineBlacklistPaste,
  blacklistEntryKey,
  normalizeBlacklistType,
  splitBlacklistInput,
} from '@/lib/blacklist-presets'
import {
  type JobTrack,
  formatPlatformShort,
  getTrackColorStyle,
  normalizePlatformCode,
  summarizeTrackSource,
} from '@/app/preferences/components/job-track-types'
import { type ResumeSummary, formatParseModeLabel } from '@/app/preferences/components/resume-types'
import {
  AlertTriangle,
  ArrowRight,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  Clock,
  Compass,
  ExternalLink,
  Eye,
  EyeOff,
  FileText,
  KeyRound,
  Loader2,
  Play,
  Plus,
  RefreshCw,
  Search,
  ShieldBan,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  Upload,
  X,
} from 'lucide-react'

export type WizardPlatformItem = {
  code: string
  name: string
  href: string
  isLoggedIn: boolean
  savedSession?: boolean
  isRunning: boolean
  supportsQuickScan: boolean
  supportsLoginTrigger: boolean
}

type ScoringPresetOption = {
  code: string
  name: string
  description: string
  subjectiveRatio: number
}

export type WizardStepRequest = {
  step: number
  resumeId?: number | null
  restoreTrackIds?: number[]
}

type Props = {
  /** focus: 0 岗新用户专注引导首屏；modal: 已有岗位用户居中弹框重开 */
  mode: 'focus' | 'modal'
  platforms: WizardPlatformItem[]
  tracks: JobTrack[]
  busyPlatform: string | null
  syncingPlatforms?: string[]
  syncCompletedSeq?: number
  initialStep?: number
  stepRequest?: WizardStepRequest | null
  onStepChange?: (step: number) => void
  onboardingTasks?: OnboardingTasksSnapshot | null
  onOnboardingTasksChange?: (update: OnboardingTasksUpdate) => void
  defaultHomeCity?: string | null
  defaultSalaryMinK?: number | null
  onLoginPlatform: (code: string) => Promise<void> | void
  onScanPlatform: (code: string, trackIds?: number[]) => Promise<boolean>
  onRefreshOverview: () => Promise<void> | void
  onClose: () => void
}

const LLM_PROVIDER_PRESETS = [
  { id: 'deepseek', label: 'DeepSeek', baseUrl: 'https://api.deepseek.com', model: 'deepseek-chat' },
  { id: 'qwen', label: '通义千问', baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1', model: 'qwen-plus' },
  { id: 'zhipu', label: '智谱 GLM', baseUrl: 'https://open.bigmodel.cn/api/paas/v4', model: 'glm-4-plus' },
  { id: 'moonshot', label: 'Kimi', baseUrl: 'https://api.moonshot.cn/v1', model: 'moonshot-v1-8k' },
] as const

const FALLBACK_PRESETS: ScoringPresetOption[] = [
  { code: 'BALANCED', name: '长期蹲好岗（均衡）', description: '主客观均衡兼顾，适合持续追踪高质量匹配岗位', subjectiveRatio: 0.55 },
  { code: 'FRESH_GRAD', name: '应届生 / 校招实习', description: '放宽年限门槛，优先看团队成长与避坑稳定性', subjectiveRatio: 0.52 },
  { code: 'HIGH_PAY', name: '冲刺高薪型', description: '突出薪资涨幅、核心盈利业务与技能变现能力', subjectiveRatio: 0.54 },
  { code: 'STABLE', name: '稳健避雷型', description: '重点关注公司稳定性、办公地点与双休福利体验', subjectiveRatio: 0.56 },
  { code: 'GROWTH', name: '成长镀金型', description: '重点押注个人履历复利、核心团队与赛道前景', subjectiveRatio: 0.52 },
]

const STEP_ITEMS = [
  { id: 1, title: '大模型 API', desc: '可选，支持 0-Key 跳过' },
  { id: 2, title: '登录与同步', desc: '拉取自选岗位与在线简历' },
  { id: 3, title: '选岗与简历', desc: '勾选方向并一键智能填充' },
  { id: 4, title: '偏好问卷', desc: '15 秒定调 10 维评分' },
  { id: 5, title: '立即开扫', desc: '纯采集首轮好岗位' },
] as const

function isPlatformReady(p: WizardPlatformItem): boolean {
  return Boolean(p.isLoggedIn || p.savedSession)
}

export default function OnboardingWizardCard({
  mode,
  platforms,
  tracks,
  busyPlatform,
  syncingPlatforms = [],
  syncCompletedSeq = 0,
  initialStep = 1,
  stepRequest,
  onStepChange,
  onboardingTasks,
  onOnboardingTasksChange,
  defaultHomeCity,
  defaultSalaryMinK,
  onLoginPlatform,
  onScanPlatform,
  onRefreshOverview,
  onClose,
}: Props) {
  const { privacyMode } = usePrivacy()
  const [step, setStepState] = useState<number>(() => Math.min(5, Math.max(1, initialStep || 1)))
  const setStep = useCallback(
    (next: number) => {
      const clamped = Math.min(5, Math.max(1, next))
      setStepState(clamped)
      onStepChange?.(clamped)
    },
    [onStepChange]
  )

  const [localTasksSnapshot, setLocalTasksSnapshot] = useState<OnboardingTasksSnapshot>({
    resumeSyncs: {},
    latestResumeSync: null,
    smartFill: null,
  })
  const activeTasks = onboardingTasks ?? localTasksSnapshot
  const usesLocalTasks = onboardingTasks === undefined
  const publishTasksSnapshot = useCallback(
    (incoming: OnboardingTasksUpdate) => {
      if (usesLocalTasks) {
        setLocalTasksSnapshot((previous) => mergeOnboardingTasksSnapshot(previous, incoming))
      }
      onOnboardingTasksChange?.(incoming)
    },
    [usesLocalTasks, onOnboardingTasksChange]
  )

const DEFAULT_AUTO_SELECT_TRACK_LIMIT = 3
const RECOMMENDED_MAX_TRACK_SELECTION = 4

function pickDefaultSelectedTrackIds(tracks: JobTrack[]): number[] {
  const enabledBound = tracks.filter((t) => t.enabled && (t.platforms?.length ?? 0) > 0)
  const pool = enabledBound.length > 0 ? enabledBound : tracks.filter((t) => t.enabled)
  return pool
    .map((track, idx) => ({ track, idx }))
    .sort((a, b) => {
      const platDiff = (b.track.platforms?.length ?? 0) - (a.track.platforms?.length ?? 0)
      if (platDiff !== 0) return platDiff
      const defDiff = (b.track.isDefault ? 1 : 0) - (a.track.isDefault ? 1 : 0)
      if (defDiff !== 0) return defDiff
      return a.idx - b.idx
    })
    .slice(0, DEFAULT_AUTO_SELECT_TRACK_LIMIT)
    .map((entry) => entry.track.id)
}

function formatMatchSourceBadge(source?: string | null): { label: string; cls: string } | null {
  switch (source) {
    case 'AI_EXTRACTED':
      return {
        label: 'AI 提取',
        cls: 'border-teal-500/30 bg-teal-500/10 text-teal-800 dark:text-teal-300',
      }
    case 'LOCAL_FALLBACK':
      return {
        label: '规则兜底',
        cls: 'border-amber-500/40 bg-amber-500/12 text-amber-800 dark:text-amber-300',
      }
    case 'LOCAL_RULE':
      return {
        label: '本机规则',
        cls: 'border-slate-300/80 dark:border-white/15 bg-slate-100/90 dark:bg-white/[0.06] text-muted-foreground',
      }
    case 'KEPT_EXISTING':
      return null
    default:
      return null
  }
}

  // Step 1: 大模型 API 配置（支持 0-Key 跳过）
  const [baseUrl, setBaseUrl] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [model, setModel] = useState('')
  const [savedAiSnapshot, setSavedAiSnapshot] = useState<{ baseUrl: string; apiKey: string; model: string }>({
    baseUrl: '',
    apiKey: '',
    model: '',
  })
  const [showApiKey, setShowApiKey] = useState(false)
  const [aiConfigured, setAiConfigured] = useState(false)
  const [aiSkipped, setAiSkipped] = useState(false)
  const effectiveUseAi = aiConfigured && !aiSkipped
  const [keySourceOrigin, setKeySourceOrigin] = useState<string | null>(null)
  const [confirmedKeyOrigin, setConfirmedKeyOrigin] = useState<string | null>(null)
  const aiDraftTouched = useRef(false)
  const connectionEditVersion = useRef(0)
  const modelRequest = useRef(0)
  const [savingAi, setSavingAi] = useState(false)
  const [testingAi, setTestingAi] = useState(false)
  const [fetchingModels, setFetchingModels] = useState(false)
  const [availableModels, setAvailableModels] = useState<string[]>([])
  const [step1Notice, setStep1Notice] = useState<{ ok: boolean; text: string } | null>(null)

  // Step 2: 平台登录 + 自动拉取自选岗位 & 平台在线简历
  const [syncingPlatform, setSyncingPlatform] = useState<string | null>(null)
  const [submittingResumePlatform, setSubmittingResumePlatform] = useState<string | null>(null)
  const [supportedResumeSyncPlatforms, setSupportedResumeSyncPlatforms] = useState<string[]>([
    'boss',
    'zhilian',
    'liepin',
    'job51',
    'wpin',
    'gxrc',
  ])
  const [step2Notice, setStep2Notice] = useState<{ ok: boolean; text: string } | null>(null)

  // Step 3: 选方向 + 简历分析智能填充
  const [resumeUseAiPref, setResumeUseAiPref] = useState(true)
  const actualResumeUseAi = effectiveUseAi && resumeUseAiPref
  const [autoFillAfterSync, setAutoFillAfterSync] = useState(false)
  const [attachingAutoFill, setAttachingAutoFill] = useState(false)
  const [localTracks, setLocalTracks] = useState<JobTrack[]>(() => tracks.filter((track) => !track.baselineOnly))
  const [selectedTrackIds, setSelectedTrackIds] = useState<number[]>([])
  const [targetPlatformForBinding, setTargetPlatformForBinding] = useState('')
  const trackSelectionEdited = useRef(false)
  const [quickTrackName, setQuickTrackName] = useState('')
  const [creatingQuickTrack, setCreatingQuickTrack] = useState(false)
  const [resumes, setResumes] = useState<ResumeSummary[]>([])
  const [selectedResumeId, setSelectedResumeId] = useState<number | null>(null)
  const selectedResumePinned = useRef(false)
  const restoreResumeSelection = useCallback((resumeId?: number | null, trackIds: number[] = []) => {
    if (resumeId != null) {
      selectedResumePinned.current = true
      setSelectedResumeId(resumeId)
    }
    if (trackIds.length > 0) {
      setSelectedTrackIds((previous) => [...new Set([...previous, ...trackIds])])
    }
  }, [])
  const [uploadingResume, setUploadingResume] = useState(false)
  const [sanitizePreview, setSanitizePreview] = useState<ResumeSanitizePreviewData | null>(null)
  const [lastLocalUploadPreview, setLastLocalUploadPreview] = useState<ResumeSanitizePreviewData | null>(null)
  const [smartFillingPending, setSmartFillingPending] = useState(false)
  const [localSmartFillResult, setLocalSmartFillResult] = useState<SmartFillResult | null>(null)
  const [fallbackRetryResult, setFallbackRetryResult] = useState<SmartFillResult | null>(null)
  const [supersededSmartFillTask, setSupersededSmartFillTask] = useState<string | null>(null)
  const smartFillTask: OnboardingSmartFillTask | null = activeTasks.smartFill ?? null
  const smartFillResult = smartFillTask && smartFillTask.taskId !== supersededSmartFillTask
    ? smartFillTask.result ?? null
    : localSmartFillResult
  const pendingSmartFillTrackIds = getPendingSmartFillTrackIds(smartFillResult)
  const selectedSmartFillResult = smartFillResult?.resumeId === selectedResumeId ? smartFillResult : null
  const smartFilling = smartFillingPending || Boolean(smartFillTask?.running)
  const runningResumeTasks = useMemo(() => getRunningResumeSyncTasks(activeTasks), [activeTasks])
  const latestResumeSync: OnboardingResumeSyncTask | null = activeTasks.latestResumeSync ?? null
  const activeResumeSync: OnboardingResumeSyncTask | null = runningResumeTasks[0] ?? null
  const hasServerTrackedTask = runningResumeTasks.length > 0 || smartFilling
  const hasPendingTask = hasServerTrackedTask || uploadingResume
  const [confirmedWeakTrackIds, setConfirmedWeakTrackIds] = useState<number[]>([])
  const weakTrackIdsToApply = smartFillResult?.resumeId === selectedResumeId
    ? confirmedWeakTrackIds.filter((id) => selectedTrackIds.includes(id))
    : []
  const [step3Notice, setStep3Notice] = useState<{ ok: boolean; text: string } | null>(null)
  const [confirmingCloseWithTask, setConfirmingCloseWithTask] = useState(false)
  const fileInputRef = useRef<HTMLInputElement>(null)
  const lastSeenResumeEventRef = useRef<string>('')
  const lastSeenSmartFillEventRef = useRef<string>('')

  // Step 5: 沟通进展自动只读拉取策略（只读回显，拨动即实时保存）
  const [autoSyncConfig, setAutoSyncConfig] = useState<CommAutoSyncConfig>({
    syncAfterScan: true,
    syncOnPageOpen: true,
    periodicEnabled: true,
    intervalMinutes: 60,
    activeHours: '08:00-23:00',
  })
  const [autoSyncReady, setAutoSyncReady] = useState(false)
  const [autoSyncLoadError, setAutoSyncLoadError] = useState(false)
  const [savingAutoSync, setSavingAutoSync] = useState(false)
  const [autoSyncError, setAutoSyncError] = useState<string | null>(null)
  const [autoSyncFreqOpen, setAutoSyncFreqOpen] = useState(false)
  const autoSyncSavingRef = useRef(false)
  const autoSyncSeqRef = useRef(0)

  // Step 4: 15 秒偏好问卷
  const [presets, setPresets] = useState<ScoringPresetOption[]>(FALLBACK_PRESETS)
  const [presetMode, setPresetMode] = useState<string>('BALANCED')
  const [vetoOutsource, setVetoOutsource] = useState(false)
  const [vetoSingleRest, setVetoSingleRest] = useState(false)
  const [vetoHeadhunter, setVetoHeadhunter] = useState(false)
  const [vetoBelowFloorSalary, setVetoBelowFloorSalary] = useState(true)
  const [filterDeadHr, setFilterDeadHr] = useState(true)
  const [homeCity, setHomeCity] = useState(defaultHomeCity || '')
  const [homeCityDirty, setHomeCityDirty] = useState(false)
  const [preferredDistricts, setPreferredDistricts] = useState<string[]>([])
  const [districtsDirty, setDistrictsDirty] = useState(false)
  const [userDegree, setUserDegree] = useState('')
  const [expectedSalaryMinK, setExpectedSalaryMinK] = useState('')
  const [expectedSalaryMaxK, setExpectedSalaryMaxK] = useState('')
  const [hardFloorSalaryK, setHardFloorSalaryK] = useState('')
  const [savedBlacklist, setSavedBlacklist] = useState<BlacklistItem[]>([])
  const [blacklistLoaded, setBlacklistLoaded] = useState(false)
  const [pendingBlacklistItems, setPendingBlacklistItems] = useState<Array<{ type: BlacklistType; value: string }>>([])
  const [customBlacklistType, setCustomBlacklistType] = useState<BlacklistType>('company')
  const [customBlacklistInput, setCustomBlacklistInput] = useState('')
  const editedPrefs = useRef(new Set<string>())
  const [scanFailed, setScanFailed] = useState(false)
  const [applyingPrefs, setApplyingPrefs] = useState(false)
  const [prefsApplied, setPrefsApplied] = useState(false)
  const [step4Notice, setStep4Notice] = useState<{ ok: boolean; text: string } | null>(null)
  const { cities: cityOptions, districts: districtOptions } = useCityDistrictOptions(homeCity)

  // 弹框模式下锁定底层滚动，由当前最上层的弹窗处理 Esc。
  useEffect(() => {
    if (mode !== 'modal') return
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => {
      document.body.style.overflow = prevOverflow
    }
  }, [mode])

  useEffect(() => {
    if (mode !== 'modal' || sanitizePreview) return
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [mode, onClose, sanitizePreview])

  useEffect(() => {
    if (tracks.length > 0) setLocalTracks(tracks.filter((track) => !track.baselineOnly))
  }, [tracks])

  // 实时在线 OR 本地已存凭证（按需唤醒）均视为可同步/可开扫态
  const readyPlatforms = useMemo(() => platforms.filter(isPlatformReady), [platforms])
  const readyResumePlatforms = readyPlatforms
    .map((platform) => normalizePlatformCode(platform.code))
    .filter((code) => supportedResumeSyncPlatforms.includes(code))

  useEffect(() => {
    setTargetPlatformForBinding((prev) =>
      readyPlatforms.some((p) => normalizePlatformCode(p.code) === prev) ? prev : ''
    )
  }, [readyPlatforms])

  const masterResumes = useMemo(
    () => resumes.filter((r) => (r.resumeKind || 'MASTER').toUpperCase() !== 'TAILORED'),
    [resumes]
  )

  const loadAutoSyncConfigOnly = useCallback(async () => {
    if (autoSyncSavingRef.current) return
    const seq = ++autoSyncSeqRef.current
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/auto-sync/config`, { cache: 'no-store' })
      const data = await res.json().catch(() => ({}))
      if (seq === autoSyncSeqRef.current && res.ok && data.success && data.config) {
        setAutoSyncConfig(data.config as CommAutoSyncConfig)
        setAutoSyncReady(true)
        setAutoSyncLoadError(false)
      } else if (seq === autoSyncSeqRef.current) {
        setAutoSyncLoadError(true)
      }
    } catch {
      if (seq === autoSyncSeqRef.current) setAutoSyncLoadError(true)
    }
  }, [])

  const handleSaveAutoSyncConfig = async (patch: Partial<CommAutoSyncConfig>) => {
    if (!autoSyncReady || autoSyncSavingRef.current) return
    autoSyncSavingRef.current = true
    autoSyncSeqRef.current++
    setSavingAutoSync(true)
    setAutoSyncError(null)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/offers/comm/auto-sync/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(patch),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.config) {
        const next = data.config as CommAutoSyncConfig
        setAutoSyncConfig(next)
        if (patch.periodicEnabled === true) {
          setAutoSyncFreqOpen(true)
        }
      } else {
        setAutoSyncError(data.message || '保存自动拉取策略失败，请稍后重试')
      }
    } catch {
      setAutoSyncError('保存自动拉取策略失败，请检查后端连接')
    } finally {
      autoSyncSavingRef.current = false
      setSavingAutoSync(false)
    }
  }

  const refreshWizardData = useCallback(async () => {
    try {
      const autoSeq = autoSyncSavingRef.current ? -1 : ++autoSyncSeqRef.current
      const [cfgRes, resumeRes, trackRes, profRes, autoSyncRes, blacklistRes] = await Promise.allSettled([
        fetch(`${API_BASE}/api/config`, { cache: 'no-store' }).then((r) => r.json()),
        fetch(`${API_BASE}/api/resumes`, { cache: 'no-store' }).then((r) => r.json()),
        fetch(`${API_BASE}/api/tracks`, { cache: 'no-store' }).then((r) => r.json()),
        fetch(`${API_BASE}/api/scoring/profile`, { cache: 'no-store' }).then((r) => r.json()),
        fetch(`${API_BASE}/api/scoring/offers/comm/auto-sync/config`, { cache: 'no-store' }).then((r) => r.json()),
        fetch(`${API_BASE}/api/boss/config/blacklist`, { cache: 'no-store' }).then((r) => r.json()),
      ])

      if (cfgRes.status === 'fulfilled' && cfgRes.value?.success && cfgRes.value.data) {
        const d = cfgRes.value.data as Record<string, string>
        const b = (d.BASE_URL || '').trim()
        const k = (d.API_KEY || '').trim()
        const m = (d.MODEL || '').trim()
        setSavedAiSnapshot({ baseUrl: b, apiKey: k, model: m })
        if (!aiDraftTouched.current) {
          setBaseUrl(b)
          setApiKey(k)
          setModel(m)
          setKeySourceOrigin(k ? gatewayOrigin(b) : null)
          setConfirmedKeyOrigin(null)
        }
        setAiConfigured(Boolean(b && k && m))
      }

      if (resumeRes.status === 'fulfilled' && resumeRes.value?.success) {
        const list: ResumeSummary[] = Array.isArray(resumeRes.value.resumes) ? resumeRes.value.resumes : []
        setResumes(list)
        if (Array.isArray(resumeRes.value.resumeSyncSupportedPlatforms)) {
          setSupportedResumeSyncPlatforms(resumeRes.value.resumeSyncSupportedPlatforms)
        }
        const masters = list.filter((r) => (r.resumeKind || 'MASTER').toUpperCase() !== 'TAILORED')
        const activeId: number | null = resumeRes.value.activeResumeId ?? null
        setSelectedResumeId((prev) => {
          if (prev && masters.some((r) => r.id === prev)) return prev
          const hit = masters.find((r) => r.active || r.id === activeId) ?? masters[0]
          return hit?.id ?? null
        })
      }

      if (trackRes.status === 'fulfilled' && trackRes.value?.success) {
        const list = (Array.isArray(trackRes.value.tracks) ? trackRes.value.tracks as JobTrack[] : [])
          .filter((track) => !track.baselineOnly)
        setLocalTracks(list)
        setSelectedTrackIds((prev) => {
          if (trackSelectionEdited.current || prev.length > 0) {
            return prev.filter((id) => list.some((t) => t.id === id))
          }
          return pickDefaultSelectedTrackIds(list)
        })
        if (Array.isArray(trackRes.value.scoringPresets) && trackRes.value.scoringPresets.length > 0) {
          setPresets(trackRes.value.scoringPresets)
        }
      }

      if (profRes.status === 'fulfilled' && profRes.value?.success && profRes.value.profile) {
        const p = profRes.value.profile
        if (!editedPrefs.current.has('presetMode') && p.presetMode && p.presetMode !== 'CUSTOM') {
          setPresetMode(p.presetMode)
        }
        if (!editedPrefs.current.has('homeCity')) {
          if (p.homeCity) setHomeCity((prev) => prev || p.homeCity)
          if (!editedPrefs.current.has('districts') && Array.isArray(p.preferredDistricts)) {
            setPreferredDistricts(p.preferredDistricts)
          }
        }
        if (!editedPrefs.current.has('userDegree') && p.userDegree) setUserDegree(p.userDegree)
        if (!editedPrefs.current.has('floor')) {
          setHardFloorSalaryK(p.hardFloorSalaryK > 0 ? String(p.hardFloorSalaryK) : '')
        }
        if (p.hardVetoRules) {
          if (!editedPrefs.current.has('vetoOutsource')) setVetoOutsource(Boolean(p.hardVetoRules.vetoOutsource))
          if (!editedPrefs.current.has('vetoSingleRest')) setVetoSingleRest(Boolean(p.hardVetoRules.vetoSingleRest))
          if (!editedPrefs.current.has('vetoHeadhunter')) setVetoHeadhunter(Boolean(p.hardVetoRules.vetoHeadhunter))
          if (!editedPrefs.current.has('vetoBelowFloorSalary')) setVetoBelowFloorSalary(Boolean(p.hardVetoRules.vetoBelowFloorSalary))
        }
        if (!editedPrefs.current.has('filterDeadHr') && typeof p.filterDeadHr === 'boolean') setFilterDeadHr(p.filterDeadHr)
      }

      if (autoSeq > 0 && autoSeq === autoSyncSeqRef.current && !autoSyncSavingRef.current) {
        if (autoSyncRes.status === 'fulfilled' && autoSyncRes.value?.success && autoSyncRes.value.config) {
          setAutoSyncConfig(autoSyncRes.value.config as CommAutoSyncConfig)
          setAutoSyncReady(true)
          setAutoSyncLoadError(false)
        } else {
          setAutoSyncLoadError(true)
        }
      }

      if (blacklistRes.status === 'fulfilled' && Array.isArray(blacklistRes.value)) {
        const normalized: BlacklistItem[] = blacklistRes.value
          .filter((item: { value?: string } | null) => Boolean(item && item.value))
          .map((item: { id: number; value: string; type?: string }) => ({
            id: item.id,
            value: String(item.value).trim(),
            type: normalizeBlacklistType(item.type),
          }))
        setSavedBlacklist(normalized)
        setBlacklistLoaded(true)
        const existingSet = new Set(normalized.map((item) => blacklistEntryKey(item.type, item.value)))
        setPendingBlacklistItems((prev) => prev.filter((item) => !existingSet.has(blacklistEntryKey(item.type, item.value))))
      }
    } catch {
      // 忽略首次加载抖动
    }
  }, [])

  useEffect(() => {
    void refreshWizardData()
  }, [refreshWizardData])

  useEffect(() => {
    if (!usesLocalTasks) return
    let active = true
    fetch(`${API_BASE}/api/resumes/onboarding-tasks`, { cache: 'no-store' })
      .then((r) => r.json())
      .then((d) => {
        if (active && d?.success && d.snapshot) {
          publishTasksSnapshot(d.snapshot as OnboardingTasksSnapshot)
        }
      })
      .catch(() => {})
    return () => {
      active = false
    }
  }, [usesLocalTasks, publishTasksSnapshot])

  useEffect(() => {
    if (!stepRequest) return
    setStepState(Math.min(5, Math.max(1, stepRequest.step)))
    restoreResumeSelection(stepRequest.resumeId, stepRequest.restoreTrackIds)
  }, [stepRequest, restoreResumeSelection])

  // 本机版一落库就刷新列表，同时保留用户选中的简历。
  useEffect(() => {
    if (!latestResumeSync) return
    const sig = `${latestResumeSync.taskId}:${latestResumeSync.stage}:${latestResumeSync.resumeId ?? ''}:${latestResumeSync.updatedAt}`
    if (sig === lastSeenResumeEventRef.current) return
    lastSeenResumeEventRef.current = sig
    if (latestResumeSync.stage === 'SAVED_LOCAL' || latestResumeSync.stage === 'AI_PARSING' || latestResumeSync.stage === 'DONE') {
      if (latestResumeSync.resumeId && !selectedResumePinned.current) {
        setSelectedResumeId(latestResumeSync.resumeId)
      }
      void refreshWizardData()
    }
  }, [latestResumeSync, refreshWizardData])

  // 当后台智能填充完成后清空待确认勾选并刷新方向列表
  useEffect(() => {
    if (!smartFillTask) return
    const sig = `${smartFillTask.taskId}:${smartFillTask.stage}:${smartFillTask.updatedAt}`
    if (sig === lastSeenSmartFillEventRef.current) return
    lastSeenSmartFillEventRef.current = sig
    if (smartFillTask.stage === 'DONE' && smartFillTask.result) {
      setConfirmedWeakTrackIds([])
      setStep3Notice({ ok: true, text: smartFillTask.message || '已完成简历分析与填充' })
      void refreshWizardData()
    } else if (smartFillTask.stage === 'FAILED') {
      setLocalSmartFillResult(null)
      setStep3Notice({ ok: false, text: smartFillTask.message || '一键智能填充失败' })
    }
  }, [smartFillTask, refreshWizardData])

  useEffect(() => {
    if (!hasPendingTask || step !== 5) {
      setConfirmingCloseWithTask(false)
    }
  }, [hasPendingTask, step])

  useEffect(() => {
    if (syncCompletedSeq > 0) {
      void refreshWizardData()
    }
  }, [syncCompletedSeq, refreshWizardData])

  // Step 1 handlers
  const draftGatewayOrigin = gatewayOrigin(baseUrl)
  const needsKeyConfirmation = needsGatewayKeyConfirmation({
    draftBaseUrl: baseUrl,
    draftApiKey: apiKey,
    savedBaseUrl: savedAiSnapshot.baseUrl,
    savedApiKey: savedAiSnapshot.apiKey,
    keySourceOrigin,
    confirmedKeyOrigin,
  })

  const updateAiConnection = (patch: { baseUrl?: string; apiKey?: string; model?: string }) => {
    aiDraftTouched.current = true
    if (patch.baseUrl !== undefined || patch.apiKey !== undefined) {
      connectionEditVersion.current += 1
      setKeySourceOrigin((source) =>
        resolveDraftKeySourceOrigin(patch.baseUrl ?? baseUrl, apiKey, patch.apiKey ?? apiKey, source)
      )
      modelRequest.current += 1
      setFetchingModels(false)
      setAvailableModels([])
    }
    if (patch.baseUrl !== undefined) setBaseUrl(patch.baseUrl)
    if (patch.apiKey !== undefined) {
      setConfirmedKeyOrigin(null)
      setApiKey(patch.apiKey)
    }
    if (patch.model !== undefined) setModel(patch.model)
    setStep1Notice(null)
  }

  const handleFetchModels = async () => {
    if (!baseUrl.trim() || !apiKey.trim()) {
      setStep1Notice({ ok: false, text: '请先填写接口地址（Base URL）和 API Key' })
      return
    }
    if (!draftGatewayOrigin) {
      setStep1Notice({ ok: false, text: '接口地址格式无效，请填写以 http:// 或 https:// 开头的完整地址' })
      return
    }
    if (needsKeyConfirmation) {
      setStep1Notice({ ok: false, text: `网关已改为 ${draftGatewayOrigin}，请填写新的 API Key，或先确认在此地址使用当前 Key` })
      return
    }
    setKeySourceOrigin((prev) => prev ?? draftGatewayOrigin)
    const request = ++modelRequest.current
    setFetchingModels(true)
    setStep1Notice(null)
    try {
      const res = await fetch(`${API_BASE}/api/config/ai/models`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ baseUrl: baseUrl.trim(), apiKey: apiKey.trim() }),
      })
      const data = await res.json().catch(() => ({}))
      if (request !== modelRequest.current) return
      if (res.ok && data.success && Array.isArray(data.models)) {
        const ids = data.models
          .map((m: { id?: string } | string) => (typeof m === 'string' ? m : m?.id || ''))
          .filter(Boolean)
          .slice(0, 12)
        setAvailableModels(ids)
        if (!model.trim() && ids.length > 0) setModel(ids[0])
        setStep1Notice({ ok: true, text: `已获取 ${ids.length} 个可用模型，点击下方标签即可选用` })
      } else {
        setStep1Notice({ ok: false, text: data.message || '拉取模型列表失败，也可手动输入模型名' })
      }
    } catch {
      if (request !== modelRequest.current) return
      setStep1Notice({ ok: false, text: '无法连接模型网关，请检查地址或网络' })
    } finally {
      if (request === modelRequest.current) setFetchingModels(false)
    }
  }

  const handleTestAi = async () => {
    if (!baseUrl.trim() || !apiKey.trim() || !model.trim()) {
      setStep1Notice({ ok: false, text: '请完整填写接口地址、API Key 和模型名后再测试' })
      return
    }
    if (!draftGatewayOrigin) {
      setStep1Notice({ ok: false, text: '接口地址格式无效，请填写以 http:// 或 https:// 开头的完整地址' })
      return
    }
    if (needsKeyConfirmation) {
      setStep1Notice({ ok: false, text: `网关已改为 ${draftGatewayOrigin}，请填写新的 API Key，或先确认在此地址使用当前 Key` })
      return
    }
    setKeySourceOrigin((prev) => prev ?? draftGatewayOrigin)
    setTestingAi(true)
    setStep1Notice(null)
    try {
      const res = await fetch(`${API_BASE}/api/config/ai/test`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ baseUrl: baseUrl.trim(), apiKey: apiKey.trim(), model: model.trim() }),
      })
      const data = await res.json().catch(() => ({}))
      setStep1Notice({
        ok: Boolean(res.ok && data.success),
        text: data.message || (res.ok && data.success ? '连通性测试通过！' : '连通性测试失败，请核对配置'),
      })
    } catch {
      setStep1Notice({ ok: false, text: '测试连接失败，请检查后端服务状态' })
    } finally {
      setTestingAi(false)
    }
  }

  const handleSaveAiAndNext = async () => {
    if (!baseUrl.trim() || !apiKey.trim() || !model.trim()) {
      setStep1Notice({ ok: false, text: '请填写完整的接口地址、API Key 与模型名，或点击「暂不配置，0-Key 跳过」' })
      return
    }
    if (!draftGatewayOrigin) {
      setStep1Notice({ ok: false, text: '接口地址格式无效，请填写以 http:// 或 https:// 开头的完整地址' })
      return
    }
    if (needsKeyConfirmation) {
      setStep1Notice({ ok: false, text: `网关已改为 ${draftGatewayOrigin}，请填写新的 API Key，或先确认在此地址使用当前 Key` })
      return
    }
    const submittedVersion = connectionEditVersion.current
    setSavingAi(true)
    setStep1Notice(null)
    try {
      const res = await fetch(`${API_BASE}/api/config`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ BASE_URL: baseUrl.trim(), API_KEY: apiKey.trim(), MODEL: model.trim() }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        const b = baseUrl.trim()
        const k = apiKey.trim()
        const m = model.trim()
        setSavedAiSnapshot({ baseUrl: b, apiKey: k, model: m })
        if (connectionEditVersion.current === submittedVersion) {
          setKeySourceOrigin(gatewayOrigin(b))
          setConfirmedKeyOrigin(null)
        }
        setAiConfigured(true)
        setAiSkipped(false)
        setStep1Notice(null)
        void onRefreshOverview()
        setStep(2)
      } else {
        setStep1Notice({ ok: false, text: data.message || '保存 API 配置失败' })
      }
    } catch {
      setStep1Notice({ ok: false, text: '保存配置失败，请检查后端连接' })
    } finally {
      setSavingAi(false)
    }
  }

  // Step 2: 顺序同步自选岗位 + 后台异步启动平台在线简历同步（按需自动唤醒已存凭证）
  const handleSyncPlatformAssets = async (platformCode: string) => {
    const norm = normalizePlatformCode(platformCode)
    setSyncingPlatform(norm)
    setStep2Notice(null)
    const parts: string[] = []
    let anySuccess = false
    try {
      const expRes = await fetch(`${API_BASE}/api/platforms/${norm}/expectations/detect`, { method: 'POST' })
      const expData = await expRes.json().catch(() => ({}))
      if (expData.skipped) {
        const msg = String(expData.message || '当前无法同步平台自选方向，请稍后重试')
        if (msg.includes('采集任务')) {
          setStep2Notice({ ok: false, text: msg })
          return
        }
        parts.push('自选方向已在后台同步中')
      } else if (expRes.ok && expData.supported) {
        const { lastStatus, detectedCount } = expData.syncState ?? {}
        if (lastStatus === 'SUCCESS' || lastStatus === 'EMPTY') {
          anySuccess = true
          parts.push(detectedCount > 0 ? `已同步 ${detectedCount} 个平台自选方向` : '平台当前没有自选方向')
        } else {
          parts.push(expData.message || '本次未能同步平台自选方向')
        }
      }

      if (supportedResumeSyncPlatforms.includes(norm)) {
        selectedResumePinned.current = false
        const resRes = await fetch(`${API_BASE}/api/resumes/sync-platform/${norm}`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ useAi: actualResumeUseAi, async: true }),
        })
        const resData = await resRes.json().catch(() => ({}))
        if ((resRes.ok || resRes.status === 202) && resData.success) {
          anySuccess = true
          if (resData.snapshot || resData.task) {
            publishTasksSnapshot(resData.snapshot ?? { resumeSync: resData.task })
          }
          parts.push(
            actualResumeUseAi
              ? `已启动在线简历同步（先脱敏保存，再用 ${model || 'AI'} 整理，约 20–60 秒，可继续下一步）`
              : '已启动在线简历同步（仅在本机脱敏整理）'
          )
        } else if (resData.message) {
          parts.push(resData.message)
        }
      }

      await refreshWizardData()
      await onRefreshOverview()
      setStep2Notice({
        ok: anySuccess,
        text: parts.length > 0 ? parts.join('；') : `已完成 ${formatPlatformShort(norm)} 状态刷新`,
      })
    } catch {
      setStep2Notice({ ok: false, text: '同步平台资产失败，请确认登录态与后端服务正常' })
    } finally {
      setSyncingPlatform(null)
    }
  }

  // Step 3: 仅同步指定平台在线简历（不再重扫自选方向，后台持续运行不随向导卸载中断）
  const handleSyncResumeOnly = async (platformCode: string) => {
    const norm = normalizePlatformCode(platformCode)
    setSubmittingResumePlatform(norm)
    setStep3Notice(null)
    selectedResumePinned.current = false
    const autoIds = autoFillAfterSync && selectedTrackIds.length > 0 ? selectedTrackIds : []
    try {
      const res = await fetch(`${API_BASE}/api/resumes/sync-platform/${norm}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          useAi: actualResumeUseAi,
          async: true,
          autoFillTrackIds: autoIds,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if ((res.ok || res.status === 202) && data.success) {
        if (data.snapshot || data.task) {
          publishTasksSnapshot(data.snapshot ?? { resumeSync: data.task })
        } else if (data.resume?.id) {
          setSelectedResumeId(data.resume.id)
          await refreshWizardData()
          setStep3Notice({ ok: true, text: data.message || '已同步平台在线简历' })
        }
      } else {
        setStep3Notice({ ok: false, text: data.message || '启动在线简历同步失败，请确认登录态后重试' })
      }
    } catch {
      setStep3Notice({ ok: false, text: '启动在线简历同步失败，请检查后端服务状态' })
    } finally {
      setSubmittingResumePlatform(null)
    }
  }

  const handleAttachAutoFill = async (platformCode: string) => {
    if (selectedTrackIds.length === 0 || attachingAutoFill) return
    const norm = normalizePlatformCode(platformCode)
    setAttachingAutoFill(true)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/sync-platform/${norm}/auto-fill`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          trackIds: selectedTrackIds,
          useAi: actualResumeUseAi,
          triggerIfCompleted: true,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        const accepted = Boolean(data.attached || data.triggeredNow)
        if (accepted) setAutoFillAfterSync(true)
        publishTasksSnapshot(data.snapshot ?? { resumeSync: data.resumeTask, smartFill: data.smartFillTask })
        setStep3Notice({ ok: accepted, text: data.message || '请查看简历同步进度后再试' })
      } else {
        setStep3Notice({ ok: false, text: data.message || '设置自动填充失败' })
      }
    } catch {
      setStep3Notice({ ok: false, text: '设置自动填充失败，请检查后端连接' })
    } finally {
      setAttachingAutoFill(false)
    }
  }

  const handleDismissResumeTask = async (platform?: string) => {
    try {
      const res = await fetch(`${API_BASE}/api/resumes/onboarding-tasks/dismiss`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ kind: 'resume', platform }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.snapshot) {
        publishTasksSnapshot(data.snapshot as OnboardingTasksSnapshot)
      }
    } catch {
      // ignore
    }
  }

  // Step 3 handlers
  const toggleTrackSelection = (id: number) => {
    trackSelectionEdited.current = true
    setSelectedTrackIds((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]))
  }

  const handleQuickCreateTrack = async () => {
    const trimmed = quickTrackName.trim()
    if (!trimmed || creatingQuickTrack) return
    setCreatingQuickTrack(true)
    setStep3Notice(null)
    try {
      const bindPlatforms = targetPlatformForBinding ? [targetPlatformForBinding] : []
      const res = await fetch(`${API_BASE}/api/tracks`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name: trimmed,
          searchKeywords: [trimmed],
          platforms: bindPlatforms,
          inheritBaseline: true,
          applyResumeDraft: false,
          quotaWeight: 1,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.track) {
        setQuickTrackName('')
        if (Array.isArray(data.tracks)) setLocalTracks(data.tracks.filter((track: JobTrack) => !track.baselineOnly))
        setSelectedTrackIds((prev) => (prev.includes(data.track.id) ? prev : [...prev, data.track.id]))
        setStep3Notice({ ok: true, text: `已新建自定义关键词方向「${data.track.name}」并勾选` })
        await onRefreshOverview()
      } else {
        setStep3Notice({ ok: false, text: data.message || '新建方向失败' })
      }
    } catch {
      setStep3Notice({ ok: false, text: '新建方向失败，请检查后端连接' })
    } finally {
      setCreatingQuickTrack(false)
    }
  }

  const handleUploadLocalResume = async (file: File) => {
    setUploadingResume(true)
    setStep3Notice(null)
    try {
      // 先在本机完成提取与隐私脱敏落盘，绝不未经核对直接外发本地 PDF / Word 正文给外部大模型
      const fd = new FormData()
      fd.append('file', file)
      fd.append('useAi', 'false')
      const res = await fetch(`${API_BASE}/api/resumes/upload`, { method: 'POST', body: fd })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.resume) {
        restoreResumeSelection(data.resume.id)
        await refreshWizardData()
        const sanitizedText = typeof data.sanitizedText === 'string' ? data.sanitizedText : ''
        const extractionStatus = typeof data.extractionStatus === 'string' ? data.extractionStatus : ''
        const maskedCount = Number(data.sanitizeSummary?.totalMasked ?? data.resume.maskedCount ?? 0)
        const warnings = Array.isArray(data.warnings) ? (data.warnings as string[]) : []
        const hasUsableText = sanitizedText.trim().length >= 10 && extractionStatus !== 'SCANNED_IMAGE_ONLY'
        const alreadyAiStructured = Boolean(data.reusedExisting) && data.parseMode === 'AI_STRUCTURED'

        const previewPayload: ResumeSanitizePreviewData | null = hasUsableText
          ? {
              resumeId: data.resume.id,
              expectedUpdatedAt: data.resume.updatedAt,
              title: data.resume.title || file.name,
              fileName: data.resume.fileName || file.name,
              sanitizedText,
              maskedCount,
              warnings,
              allowAiParse: actualResumeUseAi,
              modelLabel: savedAiSnapshot.model || '已配置 AI',
            }
          : null
        setLastLocalUploadPreview(previewPayload)

        if (previewPayload && actualResumeUseAi && !alreadyAiStructured) {
          setSanitizePreview(previewPayload)
          setStep3Notice({
            ok: true,
            text: '已在本机提取并脱敏保存，请在弹窗中核对正文后再确认是否交给 AI 整理',
          })
        } else if (alreadyAiStructured) {
          setStep3Notice({
            ok: true,
            text: '检测到相同简历，已复用现有 AI 整理版，可直接填充所选方向',
          })
        } else if (extractionStatus === 'SCANNED_IMAGE_ONLY') {
          setStep3Notice({
            ok: false,
            text: warnings[0] || '检测到扫描件或图片型 PDF，暂无法提取足够文字；请导出单栏文字版 PDF / DOCX 后重试',
          })
        } else {
          setStep3Notice({
            ok: true,
            text: '已上传并在本机完成脱敏整理（未外发至大模型），可直接填充所选方向',
          })
        }
      } else {
        setStep3Notice({ ok: false, text: data.message || '上传简历失败，支持 PDF / Word(.docx) / Markdown / TXT' })
      }
    } catch {
      setStep3Notice({ ok: false, text: '上传简历失败，请检查后端服务状态' })
    } finally {
      setUploadingResume(false)
      if (fileInputRef.current) fileInputRef.current.value = ''
    }
  }

  const handleSanitizePreviewCompleted = async (outcome: ResumeSanitizePreviewOutcome) => {
    setSanitizePreview(null)
    setLastLocalUploadPreview((prev) =>
      prev && prev.resumeId === outcome.resumeId
        ? {
            ...prev,
            expectedUpdatedAt: outcome.updatedAt ?? prev.expectedUpdatedAt,
            sanitizedText: outcome.sanitizedText,
            warnings: outcome.warnings ?? prev.warnings,
            allowAiParse: actualResumeUseAi,
            modelLabel: savedAiSnapshot.model || '已配置 AI',
          }
        : prev
    )
    setStep3Notice({ ok: true, text: outcome.message })
    await refreshWizardData()
  }

  const handleSmartFillSelected = async (
    confirmedIds: number[] = [],
    retryTrackIds?: number[]
  ) => {
    const confirming = confirmedIds.length > 0
    const mergeIntoPrevious = !confirming && Boolean(retryTrackIds?.length)
    const trackIds = confirming ? confirmedIds : retryTrackIds ?? selectedTrackIds
    if (trackIds.length === 0) {
      setStep3Notice({ ok: false, text: '请先至少勾选 1 个求职方向' })
      return
    }
    if (!selectedResumeId) {
      setStep3Notice({ ok: false, text: '请先同步平台在线简历或上传一份本地 PDF / Word 简历' })
      return
    }
    setFallbackRetryResult(null)
    if (!confirming && !mergeIntoPrevious) {
      setLocalSmartFillResult(null)
      setSupersededSmartFillTask(smartFillTask?.taskId ?? null)
    }
    setSmartFillingPending(true)
    setStep3Notice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/smart-fill-from-resume`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          resumeId: selectedResumeId,
          trackIds,
          confirmedWeakTrackIds: confirmedIds,
          useAi: !confirming && actualResumeUseAi,
          overwriteExisting: mergeIntoPrevious,
          mergeIntoPrevious,
          async: true,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if ((res.ok || res.status === 202) && data.success) {
        if (data.snapshot || data.task) {
          publishTasksSnapshot(data.snapshot ?? { smartFill: data.task })
          if (data.alreadyRunning) {
            setStep3Notice({ ok: false, text: '已有方向分析正在运行，请稍后重试。' })
          }
        } else if (data.result) {
          const result: SmartFillResult = data.result
          setLocalSmartFillResult((previous) => {
            if (!confirming && !mergeIntoPrevious) return result
            const baseline = previous?.resumeId === result.resumeId ? previous : selectedSmartFillResult
            return mergeSmartFillResult(baseline, result)
          })
          setSupersededSmartFillTask(smartFillTask?.taskId ?? null)
          setConfirmedWeakTrackIds([])
          if (Array.isArray(data.tracks)) setLocalTracks(data.tracks.filter((track: JobTrack) => !track.baselineOnly))
          setStep3Notice({ ok: true, text: data.message || '已完成简历分析与填充' })
          await refreshWizardData()
          await onRefreshOverview()
        }
      } else {
        setStep3Notice({ ok: false, text: data.message || '一键智能填充失败' })
      }
    } catch {
      setStep3Notice({ ok: false, text: '一键智能填充失败，请检查后端连接' })
    } finally {
      setSmartFillingPending(false)
    }
  }

  const savedBlacklistKeys = useMemo(() => {
    const set = new Set<string>()
    for (const item of savedBlacklist) {
      set.add(blacklistEntryKey(item.type, item.value))
    }
    return set
  }, [savedBlacklist])

  const pendingBlacklistKeys = useMemo(() => {
    const set = new Set<string>()
    for (const item of pendingBlacklistItems) {
      set.add(blacklistEntryKey(item.type, item.value))
    }
    return set
  }, [pendingBlacklistItems])

  const presetBlacklistKeys = useMemo(
    () => new Set(ONBOARDING_BLACKLIST_PRESETS.map((item) => blacklistEntryKey(item.type, item.value))),
    []
  )

  const customPendingBlacklistItems = useMemo(
    () => pendingBlacklistItems.filter((item) => !presetBlacklistKeys.has(blacklistEntryKey(item.type, item.value))),
    [pendingBlacklistItems, presetBlacklistKeys]
  )

  const toggleOnboardingBlacklistPreset = (type: BlacklistType, value: string) => {
    const key = blacklistEntryKey(type, value)
    if (savedBlacklistKeys.has(key)) return
    setPendingBlacklistItems((prev) => {
      const exists = prev.some((item) => blacklistEntryKey(item.type, item.value) === key)
      if (exists) return prev.filter((item) => blacklistEntryKey(item.type, item.value) !== key)
      return [...prev, { type, value }]
    })
    setStep4Notice(null)
  }

  const commitCustomBlacklistInput = () => {
    const parts = splitBlacklistInput(customBlacklistType, customBlacklistInput)
    if (parts.length === 0) return
    setPendingBlacklistItems((prev) => {
      const seen = new Set<string>([
        ...savedBlacklistKeys,
        ...prev.map((item) => blacklistEntryKey(item.type, item.value)),
      ])
      const next = [...prev]
      for (const part of parts) {
        const key = blacklistEntryKey(customBlacklistType, part)
        if (seen.has(key)) continue
        seen.add(key)
        next.push({ type: customBlacklistType, value: part })
      }
      return next
    })
    setCustomBlacklistInput('')
    setStep4Notice(null)
  }

  const removePendingBlacklistItem = (type: BlacklistType, value: string) => {
    const key = blacklistEntryKey(type, value)
    setPendingBlacklistItems((prev) => prev.filter((item) => blacklistEntryKey(item.type, item.value) !== key))
  }

  // Step 4 handler
  const handleApplyPreferences = async () => {
    if (selectedTrackIds.length === 0) {
      setStep4Notice({ ok: false, text: '请先选择至少一个要应用偏好的求职方向' })
      return
    }
    const minTrim = expectedSalaryMinK.trim()
    const maxTrim = expectedSalaryMaxK.trim()
    const minNum = minTrim !== '' ? Number(minTrim) : NaN
    const maxNum = maxTrim !== '' ? Number(maxTrim) : NaN
    const validMin = Number.isFinite(minNum) && minNum > 0 ? Math.round(minNum) : undefined
    const validMax = Number.isFinite(maxNum) && maxNum > 0 ? Math.round(maxNum) : undefined
    if (validMin != null && validMax != null && validMax < validMin) {
      setStep4Notice({ ok: false, text: '期望月薪上限不能低于下限' })
      return
    }

    const blacklistToSubmit: Array<{ type: BlacklistType; value: string }> = []
    const submitSeen = new Set<string>(savedBlacklistKeys)
    const enqueueBlacklist = (type: BlacklistType, value: string) => {
      const clean = value.trim()
      if (!clean) return
      const key = blacklistEntryKey(type, clean)
      if (submitSeen.has(key)) return
      submitSeen.add(key)
      blacklistToSubmit.push({ type, value: clean })
    }
    for (const item of pendingBlacklistItems) {
      enqueueBlacklist(item.type, item.value)
    }
    for (const part of splitBlacklistInput(customBlacklistType, customBlacklistInput)) {
      enqueueBlacklist(customBlacklistType, part)
    }

    setApplyingPrefs(true)
    setStep4Notice(null)
    try {
      let addedBlacklistCount = 0
      if (blacklistToSubmit.length > 0) {
        const blRes = await fetch(`${API_BASE}/api/boss/config/blacklist/batch`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ items: blacklistToSubmit }),
        })
        const blData = await blRes.json().catch(() => ({}))
        if (!blRes.ok || !blData.success) {
          setStep4Notice({ ok: false, text: blData.message || '保存全局黑名单失败，请稍后重试' })
          return
        }
        addedBlacklistCount = Number(blData.addedCount || 0)
        if (Array.isArray(blData.blacklist)) {
          setSavedBlacklist(
            blData.blacklist
              .filter((item: { value?: string } | null) => Boolean(item && item.value))
              .map((item: { id: number; value: string; type?: string }) => ({
                id: item.id,
                value: String(item.value).trim(),
                type: normalizeBlacklistType(item.type),
              }))
          )
          setBlacklistLoaded(true)
        }
        setPendingBlacklistItems([])
        setCustomBlacklistInput('')
      }

      const floorNum = Number(hardFloorSalaryK)
      const res = await fetch(`${API_BASE}/api/tracks/onboarding/apply-preferences`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          presetMode,
          trackIds: selectedTrackIds,
          homeCity: homeCity.trim() || undefined,
          preferredDistricts: districtsDirty ? preferredDistricts : undefined,
          overwriteTrackCity: homeCityDirty,
          userDegree: userDegree || undefined,
          expectedSalaryMinK: validMin,
          expectedSalaryMaxK: validMax,
          overwriteTrackSalary: editedPrefs.current.has('expectedSalary'),
          hardFloorSalaryK: editedPrefs.current.has('floor') && Number.isFinite(floorNum) && floorNum > 0
            ? Math.round(floorNum) : undefined,
          vetoPatch: {
            vetoOutsource: editedPrefs.current.has('vetoOutsource') ? vetoOutsource : undefined,
            vetoSingleRest: editedPrefs.current.has('vetoSingleRest') ? vetoSingleRest : undefined,
            vetoHeadhunter: editedPrefs.current.has('vetoHeadhunter') ? vetoHeadhunter : undefined,
            vetoBelowFloorSalary: editedPrefs.current.has('vetoBelowFloorSalary') ? vetoBelowFloorSalary : undefined,
          },
          filterDeadHr: editedPrefs.current.has('filterDeadHr') ? filterDeadHr : undefined,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setPrefsApplied(true)
        if (Array.isArray(data.tracks)) setLocalTracks(data.tracks.filter((track: JobTrack) => !track.baselineOnly))
        const baseMsg = data.message || '已应用你的求职偏好与评分策略'
        setStep4Notice({
          ok: true,
          text: addedBlacklistCount > 0 ? `${baseMsg}，并新增 ${addedBlacklistCount} 条全局黑名单` : baseMsg,
        })
        await onRefreshOverview()
        setStep(5)
      } else {
        setStep4Notice({ ok: false, text: data.message || '保存偏好问卷失败' })
      }
    } catch {
      setStep4Notice({ ok: false, text: '保存偏好问卷失败，请检查后端连接' })
    } finally {
      setApplyingPrefs(false)
    }
  }

  const stepDoneMap: Record<number, boolean> = {
    1: aiConfigured || aiSkipped,
    2: readyPlatforms.length > 0,
    3: selectedTrackIds.length > 0 && (Boolean(smartFillResult) || masterResumes.length > 0),
    4: prefsApplied,
    5: false,
  }
  const doneCount = [1, 2, 3, 4].filter((id) => stepDoneMap[id]).length

  const aiDirty =
    !aiConfigured ||
    baseUrl.trim() !== savedAiSnapshot.baseUrl ||
    apiKey.trim() !== savedAiSnapshot.apiKey ||
    model.trim() !== savedAiSnapshot.model

  const activePresetMeta = presets.find((p) => p.code === presetMode) ?? presets[0]
  const selectedResumeObj = masterResumes.find((r) => r.id === selectedResumeId) ?? null
  const selectedTracksObj = useMemo(
    () => localTracks.filter((t) => selectedTrackIds.includes(t.id)),
    [localTracks, selectedTrackIds]
  )

  // 从所选方向（已同步平台自选期望 / 简历解析）自动汇总期望月薪预填值；用户未手工改动前保持同步
  const syncedSalarySummary = useMemo(() => {
    const scope = selectedTracksObj.length > 0 ? selectedTracksObj : localTracks
    const mins = scope
      .map((t) => t.expectedSalaryMinK)
      .filter((v): v is number => typeof v === 'number' && v > 0)
    const maxes = scope
      .map((t) => t.expectedSalaryMaxK)
      .filter((v): v is number => typeof v === 'number' && v > 0)
    const distinctRanges = new Set(
      scope
        .filter((t) => (t.expectedSalaryMinK ?? 0) > 0 || (t.expectedSalaryMaxK ?? 0) > 0)
        .map((t) => `${t.expectedSalaryMinK ?? ''}-${t.expectedSalaryMaxK ?? ''}`)
    )
    return {
      minK: mins.length > 0 ? Math.min(...mins) : null,
      maxK: maxes.length > 0 ? Math.max(...maxes) : null,
      distinctCount: distinctRanges.size,
      hasSynced: mins.length > 0 || maxes.length > 0,
    }
  }, [selectedTracksObj, localTracks])

  useEffect(() => {
    if (editedPrefs.current.has('expectedSalary')) return
    setExpectedSalaryMinK(syncedSalarySummary.minK != null ? String(syncedSalarySummary.minK) : '')
    setExpectedSalaryMaxK(syncedSalarySummary.maxK != null ? String(syncedSalarySummary.maxK) : '')
  }, [syncedSalarySummary.minK, syncedSalarySummary.maxK])

  const stepContent = (
    <>
      {/* ================= STEP 1: 大模型 API 配置 ================= */}
      {step === 1 && (
        <div className="space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="space-y-0.5">
              <h3 className="text-sm font-semibold text-foreground flex items-center gap-1.5">
                <KeyRound className="h-4 w-4 text-teal-600 dark:text-teal-400" />
                <span>配置大模型 API</span>
                <span className="text-[11px] font-normal text-muted-foreground">（可选）</span>
              </h3>
              <p className="text-xs text-muted-foreground">
                配好解锁 AI 深度解析与研判，不配可直接 0-Key 使用。
              </p>
            </div>
            {aiConfigured && !aiDirty && (
              <span className="inline-flex items-center gap-1 rounded-full border border-emerald-500/30 bg-emerald-500/10 px-2.5 py-0.5 text-[11px] font-medium text-emerald-800 dark:text-emerald-200">
                <CheckCircle2 className="h-3.5 w-3.5" />
                <span>已配置 · {model}</span>
              </span>
            )}
          </div>

          <div className="flex flex-wrap items-center gap-1.5">
            <span className="text-[11px] text-muted-foreground mr-1">常用服务商：</span>
            {LLM_PROVIDER_PRESETS.map((p) => (
              <button
                key={p.id}
                type="button"
                onClick={() => {
                  updateAiConnection({ baseUrl: p.baseUrl, model: p.model })
                }}
                className={`rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors cursor-pointer ${
                  baseUrl.trim() === p.baseUrl
                    ? 'border-teal-600 bg-teal-600/10 text-teal-800 dark:text-teal-200'
                    : 'border-slate-200 dark:border-white/15 bg-slate-50/80 dark:bg-white/5 text-muted-foreground hover:border-teal-400'
                }`}
              >
                {p.label}
              </button>
            ))}
          </div>

          <div className="grid grid-cols-1 md:grid-cols-3 gap-3 items-start">
            <div className="space-y-1.5">
              <div className="h-5 flex items-center">
                <label className="text-[11.5px] font-medium text-foreground/85 leading-none">接口地址（Base URL）</label>
              </div>
              <Input
                type="text"
                autoComplete="off"
                spellCheck={false}
                value={baseUrl}
                onChange={(e) => {
                  updateAiConnection({ baseUrl: e.target.value })
                }}
                placeholder="https://api.deepseek.com"
                className="h-9 text-xs"
              />
            </div>
            <div className="space-y-1.5">
              <div className="h-5 flex items-center">
                <label className="text-[11.5px] font-medium text-foreground/85 leading-none">API Key（仅存本机）</label>
              </div>
              <div className="relative">
                <Input
                  type={showApiKey && !privacyMode ? 'text' : 'password'}
                  autoComplete="off"
                  spellCheck={false}
                  data-lpignore="true"
                  data-1p-ignore="true"
                  data-form-type="other"
                  value={apiKey}
                  onChange={(e) => {
                    updateAiConnection({ apiKey: e.target.value })
                  }}
                  placeholder="sk-..."
                  className="h-9 pr-9 text-xs privacy-mask-strong"
                />
                <button
                  type="button"
                  disabled={privacyMode}
                  title={privacyMode ? '隐私模式下禁止明文显示密钥' : undefined}
                  onClick={() => setShowApiKey((v) => !v)}
                  aria-label={showApiKey && !privacyMode ? '隐藏 API Key' : '显示 API Key'}
                  className="absolute right-2.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground disabled:opacity-40 disabled:cursor-not-allowed cursor-pointer"
                >
                  {showApiKey && !privacyMode ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
                </button>
              </div>
            </div>
            <div className="space-y-1.5">
              <div className="h-5 flex items-center justify-between gap-2">
                <label className="text-[11.5px] font-medium text-foreground/85 leading-none">模型名称</label>
                <button
                  type="button"
                  disabled={fetchingModels || needsKeyConfirmation}
                  onClick={() => void handleFetchModels()}
                  className="text-[11px] leading-none font-medium text-teal-700 dark:text-teal-300 hover:underline disabled:opacity-50 cursor-pointer"
                >
                  {fetchingModels ? '拉取中…' : '自动拉取模型'}
                </button>
              </div>
              <Input
                value={model}
                onChange={(e) => {
                  aiDraftTouched.current = true
                  setModel(e.target.value)
                  setStep1Notice(null)
                }}
                placeholder="deepseek-chat / qwen-plus"
                className="h-9 text-xs"
              />
            </div>
          </div>

          {availableModels.length > 0 && (
            <div className="flex flex-wrap items-center gap-1.5">
              <span className="text-[11px] text-muted-foreground">可选模型：</span>
              {availableModels.map((m) => (
                <button
                  key={m}
                  type="button"
                  onClick={() => {
                    aiDraftTouched.current = true
                    setModel(m)
                  }}
                  className={`rounded-md border px-2 py-0.5 text-[11px] transition-colors cursor-pointer ${
                    model === m
                      ? 'border-teal-600 bg-teal-600 text-white'
                      : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-foreground/80 hover:border-teal-400'
                  }`}
                >
                  {m}
                </button>
              ))}
            </div>
          )}

          {needsKeyConfirmation && draftGatewayOrigin && (
            <div
              role="status"
              className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
            >
              <span>网关已改为 {draftGatewayOrigin}。可填写新的 API Key，或确认在此地址使用当前 Key。</span>
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => {
                  setConfirmedKeyOrigin(draftGatewayOrigin)
                  setStep1Notice(null)
                }}
                className="h-7 rounded-full px-3 text-[11px] shrink-0"
              >
                使用当前 Key
              </Button>
            </div>
          )}

          {step1Notice && (
            <div
              className={`rounded-xl border px-3 py-2 text-xs ${
                step1Notice.ok
                  ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
              }`}
            >
              {step1Notice.text}
            </div>
          )}

          <div className="flex flex-wrap items-center justify-between gap-2 pt-3 border-t border-slate-100 dark:border-white/[0.07]">
            <div className="flex flex-wrap items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={testingAi || savingAi || needsKeyConfirmation}
                onClick={() => void handleTestAi()}
                className="h-8 rounded-full px-3.5 text-xs"
              >
                {testingAi && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                测试连通性
              </Button>
              {!aiConfigured && (
                <button
                  type="button"
                  onClick={() => {
                    setAiSkipped(true)
                    setStep(2)
                  }}
                  className="text-xs font-medium text-muted-foreground hover:text-foreground px-2 py-1 cursor-pointer"
                >
                  暂不配置，0-Key 跳过 →
                </button>
              )}
            </div>
            {aiConfigured && !aiDirty ? (
              <Button
                type="button"
                size="sm"
                onClick={() => {
                  setAiSkipped(false)
                  setStep(2)
                }}
                className="h-8 rounded-full bg-teal-600 hover:bg-teal-700 text-white px-4 text-xs"
              >
                下一步
                <ArrowRight className="ml-1 h-3.5 w-3.5" />
              </Button>
            ) : (
              <Button
                type="button"
                size="sm"
                disabled={savingAi || needsKeyConfirmation}
                onClick={() => void handleSaveAiAndNext()}
                className="h-8 rounded-full bg-teal-600 hover:bg-teal-700 text-white px-4 text-xs"
              >
                {savingAi && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                保存并下一步
                <ArrowRight className="ml-1 h-3.5 w-3.5" />
              </Button>
            )}
          </div>
        </div>
      )}

      {/* ================= STEP 2: 扫码登录 & 同步自选岗位与在线简历 ================= */}
      {step === 2 && (
        <div className="space-y-4">
          <div className="space-y-0.5">
            <h3 className="text-sm font-semibold text-foreground flex items-center gap-1.5">
              <Compass className="h-4 w-4 text-teal-600 dark:text-teal-400" />
              <span>登录招聘平台与同步</span>
              <InfoTip
                maxWidth={340}
                content="严格单向只读（平台 → 择栖），绝不反向修改平台账号；已调权重与本地母版简历不会被覆盖。Boss直聘、智联招聘、猎聘、51job、外聘网、广西人才网等已登录平台均支持按能力只读同步自选方向与在线简历。"
              />
            </h3>
            <p className="text-xs text-muted-foreground">
              单向只读拉取，本地脱敏、零打扰 HR；已存凭证的平台将按需自动唤醒。
              {actualResumeUseAi
                ? ` 同步在线简历将先脱敏保存，再调用已配置 AI（${model || '大模型'}）整理，约 20–60 秒，可在后台继续。`
                : ' 同步在线简历当前仅在本机脱敏整理（0 Token · 秒级）。'}
            </p>
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-3">
            {platforms.map((p) => {
              const norm = normalizePlatformCode(p.code)
              const ready = isPlatformReady(p)
              const isAutoSyncing = syncingPlatforms.some((code) => normalizePlatformCode(code) === norm)
              const isResumeTaskRunning = Boolean(activeTasks.resumeSyncs?.[norm]?.running)
              const isSyncing = syncingPlatform === norm || isAutoSyncing || isResumeTaskRunning
              const isLogging = busyPlatform === p.code
              const supportsAutoSync = norm === 'boss' || supportedResumeSyncPlatforms.includes(norm)
              return (
                <div
                  key={p.code}
                  className={`rounded-xl border p-3.5 flex flex-col justify-between gap-3 transition-colors ${
                    ready
                      ? 'border-[#00BEBD]/40 bg-[#00BEBD]/[0.04]'
                      : 'border-slate-200/85 dark:border-white/12 bg-slate-50/50 dark:bg-white/[0.02]'
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2 min-w-0">
                      <PlatformBrandLogo platform={p.code} className="h-6 w-6 rounded-md shrink-0" />
                      <span className="text-xs font-semibold text-foreground truncate">{p.name}</span>
                    </div>
                    <span
                      className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10.5px] font-medium shrink-0 ${
                        isSyncing
                          ? 'bg-teal-500/15 text-teal-800 dark:text-teal-200'
                          : p.isLoggedIn
                          ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                          : p.savedSession
                          ? 'bg-[#00BEBD]/15 text-[#007a79] dark:text-[#2dd4bf]'
                          : 'bg-slate-200/75 dark:bg-white/10 text-muted-foreground'
                      }`}
                    >
                      {isSyncing && <Loader2 className="h-2.5 w-2.5 animate-spin shrink-0" />}
                      <span>{isSyncing ? '同步中' : p.isLoggedIn ? '已在线' : p.savedSession ? '已存凭证' : '未登录'}</span>
                    </span>
                  </div>

                  {!ready ? (
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={isLogging || !p.supportsLoginTrigger}
                      onClick={() => void onLoginPlatform(p.code)}
                      className="w-full h-8 rounded-lg text-xs"
                    >
                      {isLogging ? (
                        <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                      ) : (
                        <ExternalLink className="mr-1.5 h-3.5 w-3.5" />
                      )}
                      {isLogging ? '正在打开登录页…' : '扫码登录'}
                    </Button>
                  ) : supportsAutoSync ? (
                    <div className="space-y-1">
                      <Button
                        type="button"
                        size="sm"
                        disabled={Boolean(syncingPlatform) || isAutoSyncing || isResumeTaskRunning}
                        onClick={() => void handleSyncPlatformAssets(p.code)}
                        className="w-full h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white text-xs"
                      >
                        {isSyncing ? (
                          <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                        ) : (
                          <RefreshCw className="mr-1.5 h-3.5 w-3.5" />
                        )}
                        {isResumeTaskRunning
                          ? formatResumeSyncStageShort(activeTasks.resumeSyncs[norm].stage)
                          : isAutoSyncing && syncingPlatform !== norm
                          ? '自动同步方向中…'
                          : isSyncing
                          ? '同步中…'
                          : '同步自选与简历'}
                      </Button>
                      <div className="text-[10.5px] text-muted-foreground text-center">
                        {actualResumeUseAi
                          ? `只读 · 含 AI 整理（约 20–60 秒）`
                          : '只读 · 仅本机整理（0 Token）'}
                      </div>
                    </div>
                  ) : (
                    <div className="space-y-1">
                      <div className="inline-flex items-center gap-1 text-[11px] font-medium text-teal-800 dark:text-teal-300">
                        <Check className="h-3 w-3 shrink-0" />
                        <span>关键词采集就绪</span>
                      </div>
                      <div className="text-[10.5px] text-muted-foreground">
                        自选与简历同步后续接入
                      </div>
                    </div>
                  )}
                </div>
              )
            })}
          </div>

          {syncingPlatforms.length > 0 && !syncingPlatform && (
            <div
              role="status"
              aria-live="polite"
              className="flex items-center gap-2 rounded-xl border border-[#00BEBD]/35 bg-[#00BEBD]/[0.07] px-3 py-2 text-xs text-teal-900 dark:text-teal-200"
            >
              <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
              <span>
                已检测到平台登录，正在自动同步 {syncingPlatforms.map((code) => formatPlatformShort(code)).join('、')} 自选方向，完成后下方方向将自动更新…
              </span>
            </div>
          )}

          {step2Notice && (
            <div
              className={`rounded-xl border px-3 py-2 text-xs ${
                step2Notice.ok
                  ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
              }`}
            >
              <span className="privacy-mask-strong">{step2Notice.text}</span>
            </div>
          )}

          <div className="flex flex-wrap items-center justify-between gap-2 pt-3 border-t border-slate-100 dark:border-white/[0.07]">
            <Button type="button" size="sm" variant="ghost" onClick={() => setStep(1)} className="h-8 rounded-full text-xs">
              ← 上一步
            </Button>
            <Button
              type="button"
              size="sm"
              onClick={() => setStep(3)}
              className="h-8 rounded-full bg-teal-600 hover:bg-teal-700 text-white px-4 text-xs"
            >
              下一步
              <ArrowRight className="ml-1 h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      )}

      {/* ================= STEP 3: 选定求职方向 + 一键分析简历智能填充 ================= */}
      {step === 3 && (
        <div className="space-y-4">
          <input
            ref={fileInputRef}
            type="file"
            accept=".pdf,.docx,.md,.txt"
            className="hidden"
            onChange={(e) => {
              const file = e.target.files?.[0]
              if (file) void handleUploadLocalResume(file)
            }}
          />

          <div className="grid grid-cols-1 lg:grid-cols-12 gap-4">
            <div className="lg:col-span-7 space-y-2.5 rounded-xl border border-slate-200/80 dark:border-white/10 p-3.5 bg-slate-50/40 dark:bg-white/[0.015]">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="text-xs font-semibold text-foreground flex flex-wrap items-center gap-1.5">
                  <span>① 勾选本轮要找的岗位方向</span>
                  <span className="rounded-full bg-[#00BEBD]/14 text-[#007a79] dark:text-[#2dd4bf] px-2 py-0 text-[10.5px] tabular-nums">
                    已选 {selectedTrackIds.length} / {localTracks.length}
                  </span>
                  {localTracks.length > DEFAULT_AUTO_SELECT_TRACK_LIMIT && (
                    <span className="inline-flex items-center gap-1.5 pl-0.5 text-[10.5px] font-normal">
                      {selectedTrackIds.length > DEFAULT_AUTO_SELECT_TRACK_LIMIT && (
                        <button
                          type="button"
                          onClick={() => {
                            trackSelectionEdited.current = true
                            setSelectedTrackIds(pickDefaultSelectedTrackIds(localTracks))
                          }}
                          className="text-teal-700 dark:text-teal-300 hover:underline cursor-pointer"
                        >
                          仅选前 {DEFAULT_AUTO_SELECT_TRACK_LIMIT} 个
                        </button>
                      )}
                      {selectedTrackIds.length < localTracks.length && (
                        <button
                          type="button"
                          onClick={() => {
                            trackSelectionEdited.current = true
                            setSelectedTrackIds(localTracks.map((t) => t.id))
                          }}
                          className="text-muted-foreground hover:text-foreground hover:underline cursor-pointer"
                        >
                          全选
                        </button>
                      )}
                    </span>
                  )}
                </div>
                {readyPlatforms.length > 0 && (
                  <div className="flex flex-wrap items-center gap-1 text-[11px] text-muted-foreground">
                    <span>新建方向挂载平台（选填）：</span>
                    {readyPlatforms.map((p) => {
                      const code = normalizePlatformCode(p.code)
                      const active = targetPlatformForBinding === code
                      return (
                        <button
                          key={code}
                          type="button"
                          aria-pressed={active}
                          onClick={() => setTargetPlatformForBinding(active ? '' : code)}
                          className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[10.5px] cursor-pointer ${
                            active
                              ? 'border-teal-600 bg-teal-600 text-white'
                              : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-foreground/80'
                          }`}
                        >
                          <PlatformBrandLogo platform={code} className="h-3 w-3 rounded-[2px]" />
                          <span>{formatPlatformShort(code)}</span>
                        </button>
                      )
                    })}
                  </div>
                )}
              </div>

              <div className="flex flex-wrap gap-2">
                {localTracks.map((track) => {
                  const checked = selectedTrackIds.includes(track.id)
                  const color = getTrackColorStyle(track.colorTag)
                  const source = summarizeTrackSource(track)
                  return (
                    <button
                      key={track.id}
                      type="button"
                      onClick={() => toggleTrackSelection(track.id)}
                      className={`inline-flex items-center gap-1.5 rounded-xl border px-3 py-2 text-xs font-medium transition-all cursor-pointer ${
                        checked
                          ? 'border-teal-600 bg-teal-600/10 text-foreground shadow-xs'
                          : 'border-slate-200 dark:border-white/12 bg-white dark:bg-white/[0.04] text-muted-foreground hover:border-teal-400/60'
                      }`}
                    >
                      <span
                        className={`inline-flex h-4 w-4 items-center justify-center rounded border shrink-0 ${
                          checked
                            ? 'border-teal-600 bg-teal-600 text-white'
                            : 'border-slate-300 dark:border-white/25 bg-white dark:bg-transparent'
                        }`}
                      >
                        {checked && <Check className="h-2.5 w-2.5 stroke-[3]" />}
                      </span>
                      <span className={`h-2 w-2 rounded-full shrink-0 ${color.dot}`} />
                      <span>{track.name}</span>
                      {source.kind === 'platform_synced' ? (
                        <span title={source.badgeLabel} className="inline-flex items-center gap-0.5 shrink-0">
                          {source.sourcePlatforms.map((plat) => (
                            <PlatformBrandLogo key={plat} platform={plat} className="h-3.5 w-3.5 rounded-[3px]" />
                          ))}
                        </span>
                      ) : (
                        <Search className="h-3 w-3 opacity-60 shrink-0" />
                      )}
                      {track.homeCity && <span className="text-[10.5px] text-muted-foreground">· {track.homeCity}</span>}
                    </button>
                  )
                })}
              </div>

              {selectedTrackIds.length > RECOMMENDED_MAX_TRACK_SELECTION && (
                <p className="rounded-lg border border-amber-400/35 bg-amber-500/[0.08] px-2.5 py-1.5 text-[11px] text-amber-900 dark:text-amber-200 leading-snug">
                  当前已选 {selectedTrackIds.length} 个方向，建议先选本轮主投的 1–4 个更准更快；其余可随时在「求职意向」按需单方向填充。
                </p>
              )}

              <div className="flex items-center gap-2 pt-1">
                <Input
                  value={quickTrackName}
                  onChange={(e) => setQuickTrackName(e.target.value)}
                  onKeyDown={(e) => {
                    if (isImeSafeEnter(e)) {
                      e.preventDefault()
                      void handleQuickCreateTrack()
                    }
                  }}
                  placeholder="还想扩搜自定义方向？输入岗位名回车，如：AI产品经理、新媒体运营"
                  className="h-8 text-xs bg-white dark:bg-white/5"
                />
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={!quickTrackName.trim() || creatingQuickTrack}
                  onClick={() => void handleQuickCreateTrack()}
                  className="h-8 rounded-lg px-3 text-xs shrink-0"
                >
                  {creatingQuickTrack ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Plus className="h-3.5 w-3.5 mr-1" />}
                  添加
                </Button>
              </div>
            </div>

            <div className="lg:col-span-5 space-y-2.5 rounded-xl border border-slate-200/80 dark:border-white/10 p-3.5 bg-slate-50/40 dark:bg-white/[0.015]">
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-semibold text-foreground flex items-center gap-1.5">
                  <FileText className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                  <span>② 选择简历并一键分析填充</span>
                </span>
                <InfoTip
                  maxWidth={340}
                  content="在线简历会先在本地脱敏并保存本机版，启用 AI 后再调用模型零编造整理；离开或收起向导后任务继续在后台运行，可在总览顶部查看结果。"
                />
              </div>

              {/* 透明标注本次使用「已配置 AI」还是「仅在本机整理」 */}
              <div className="rounded-lg border border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-white/[0.03] px-2.5 py-2 space-y-1.5">
                <div className="flex flex-wrap items-center justify-between gap-1.5">
                  <span className="text-[11px] font-medium text-foreground/85">整理方式</span>
                  {effectiveUseAi ? (
                    <div className="inline-flex rounded-full border border-slate-200 dark:border-white/15 bg-slate-100/80 dark:bg-white/[0.04] p-0.5 text-[10.5px]">
                      <button
                        type="button"
                        aria-pressed={resumeUseAiPref}
                        onClick={() => setResumeUseAiPref(true)}
                        className={`rounded-full px-2 py-0.5 font-medium transition-colors cursor-pointer ${
                          resumeUseAiPref
                            ? 'bg-teal-600 text-white shadow-xs'
                            : 'text-muted-foreground hover:text-foreground'
                        }`}
                      >
                        已配置 AI
                      </button>
                      <button
                        type="button"
                        aria-pressed={!resumeUseAiPref}
                        onClick={() => setResumeUseAiPref(false)}
                        className={`rounded-full px-2 py-0.5 font-medium transition-colors cursor-pointer ${
                          !resumeUseAiPref
                            ? 'bg-white dark:bg-white/15 text-foreground shadow-xs'
                            : 'text-muted-foreground hover:text-foreground'
                        }`}
                      >
                        仅本机整理
                      </button>
                    </div>
                  ) : (
                    <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-[10.5px] font-medium text-muted-foreground">
                      仅本机整理 · 0-Key
                    </span>
                  )}
                </div>
                <p className="text-[10.5px] text-muted-foreground leading-relaxed">
                  {actualResumeUseAi
                    ? `本次将先脱敏保存，再调用 ${model || '已配置 AI'} 整理与提取（约 20–60 秒），离开向导也会在后台继续。`
                    : '本次仅在本机脱敏并用规则整理（0 Token · 秒级，不外发至大模型）。'}
                </p>
              </div>

              {masterResumes.length > 0 ? (
                <div className="space-y-1.5 max-h-32 overflow-y-auto pr-0.5">
                  {masterResumes.map((r) => {
                    const picked = r.id === selectedResumeId
                    return (
                      <button
                        key={r.id}
                        type="button"
                        onClick={() => restoreResumeSelection(r.id)}
                        className={`w-full flex items-center justify-between gap-2 rounded-lg border px-2.5 py-2 text-left text-xs transition-colors cursor-pointer ${
                          picked
                            ? 'border-teal-600 bg-teal-600/10 text-foreground'
                            : 'border-slate-200/80 dark:border-white/12 bg-white dark:bg-white/[0.04] text-foreground/80 hover:border-teal-400/60'
                        }`}
                      >
                        <span className="truncate font-medium privacy-mask-strong">{r.title || r.fileName}</span>
                        <span className="text-[10.5px] text-muted-foreground shrink-0">
                          {formatParseModeLabel(r.parseMode, r.extractionStatus)}
                        </span>
                      </button>
                    )
                  })}
                </div>
              ) : (
                <div className="rounded-lg border border-dashed border-slate-300 dark:border-white/15 px-3 py-3 text-xs text-muted-foreground text-center">
                  暂无本地简历，可只读同步已登录平台的在线简历或上传本地 PDF / Word
                </div>
              )}

              <div className="flex flex-wrap items-center gap-2">
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={uploadingResume}
                  onClick={() => fileInputRef.current?.click()}
                  className="h-8 rounded-lg px-2.5 text-xs flex-1"
                >
                  {uploadingResume ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <Upload className="mr-1 h-3.5 w-3.5" />}
                  {uploadingResume ? '提取脱敏中…' : '上传本地 PDF/Word'}
                </Button>
                {readyResumePlatforms.map((platform) => {
                  const pTask = activeTasks.resumeSyncs?.[platform]
                  const isThisRunning = Boolean(pTask?.running) || submittingResumePlatform === platform
                  return (
                    <Button
                      key={platform}
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={isThisRunning || Boolean(submittingResumePlatform)}
                      onClick={() => void handleSyncResumeOnly(platform)}
                      className="h-8 rounded-lg px-2.5 text-xs gap-1"
                    >
                      {isThisRunning ? (
                        <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
                      ) : (
                        <PlatformBrandLogo platform={platform} className="h-3.5 w-3.5 rounded-[3px]" />
                      )}
                      <span>
                        {isThisRunning
                          ? pTask?.running
                            ? `${formatPlatformShort(platform)} ${formatResumeSyncStageShort(pTask.stage)}`
                            : '启动中…'
                          : `同步 ${formatPlatformShort(platform)} 在线简历`}
                      </span>
                    </Button>
                  )
                })}
              </div>

              {lastLocalUploadPreview && lastLocalUploadPreview.resumeId === selectedResumeId && (
                <button
                  type="button"
                  onClick={() => setSanitizePreview({
                    ...lastLocalUploadPreview,
                    allowAiParse: actualResumeUseAi,
                    modelLabel: savedAiSnapshot.model || '已配置 AI',
                  })}
                  className="text-xs font-semibold text-teal-700 dark:text-teal-300 hover:underline cursor-pointer"
                >
                  核对 / 微调提取文本 →
                </button>
              )}

              {readyResumePlatforms.length > 0 && selectedTrackIds.length > 0 && (
                <label className="flex items-center gap-1.5 text-[11px] text-muted-foreground cursor-pointer select-none">
                  <input
                    type="checkbox"
                    checked={Boolean(activeResumeSync?.autoFillRequested) || autoFillAfterSync}
                    disabled={attachingAutoFill || Boolean(activeResumeSync?.autoFillRequested)}
                    onChange={(e) => {
                      const checked = e.target.checked
                      setAutoFillAfterSync(checked)
                      if (checked && activeResumeSync && !activeResumeSync.autoFillRequested) {
                        void handleAttachAutoFill(activeResumeSync.platform)
                      }
                    }}
                    className="h-3.5 w-3.5 rounded border-slate-300 text-teal-600 focus:ring-teal-500"
                  />
                  <span>
                    {activeResumeSync?.autoFillRequested
                      ? `已预约：简历同步完成后自动填充 ${activeResumeSync.autoFillTrackIds?.length || selectedTrackIds.length} 个方向`
                      : `同步完成后自动${actualResumeUseAi ? '用 AI ' : '用本机规则'}填充已选 ${selectedTrackIds.length} 个方向`}
                  </span>
                </label>
              )}

              {/* 实时分段进度卡：正在读取 -> 已保存 -> AI 整理中（离开向导不中断） */}
              {activeResumeSync && (
                <div
                  role="status"
                  aria-live="polite"
                  className="rounded-xl border border-[#00BEBD]/40 bg-[#00BEBD]/[0.07] p-2.5 space-y-2 text-[11px] text-teal-950 dark:text-teal-100"
                >
                  <div className="flex flex-wrap items-center gap-1.5">
                    {(activeResumeSync.useAi
                      ? [
                          { key: 'FETCHING', label: '1. 正在读取' },
                          { key: 'SAVED_LOCAL', label: '2. 已保存' },
                          { key: 'AI_PARSING', label: '3. AI 整理中' },
                          ...(activeResumeSync.autoFillRequested ? [{ key: 'AUTO_FILLING', label: '4. 自动填充' }] : []),
                        ]
                      : [
                          { key: 'FETCHING', label: '1. 正在读取' },
                          { key: 'SAVED_LOCAL', label: '2. 已保存' },
                          ...(activeResumeSync.autoFillRequested ? [{ key: 'AUTO_FILLING', label: '3. 自动填充' }] : []),
                        ]
                    ).map((st, idx, arr) => {
                      const order = arr.map((x) => x.key)
                      const curIdx = Math.max(0, order.indexOf(activeResumeSync.stage))
                      const done = idx < curIdx
                      const current = idx === curIdx
                      return (
                        <span
                          key={st.key}
                          className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10px] font-medium ${
                            done
                              ? 'bg-emerald-500/18 text-emerald-800 dark:text-emerald-200'
                              : current
                              ? 'bg-teal-600 text-white'
                              : 'bg-white/70 dark:bg-white/10 text-muted-foreground'
                          }`}
                        >
                          {done ? (
                            <Check className="h-2.5 w-2.5 stroke-[3]" />
                          ) : current ? (
                            <Loader2 className="h-2.5 w-2.5 animate-spin" />
                          ) : null}
                          <span>{st.label}</span>
                        </span>
                      )
                    })}
                  </div>
                  <div className="leading-snug text-teal-900 dark:text-teal-200 privacy-mask-strong">
                    {activeResumeSync.message}
                  </div>
                  <div className="text-[10px] text-muted-foreground">
                    可先点「下一步」或收起向导，任务会在后台继续运行，完成后在总览顶部「查看结果」。
                  </div>
                </div>
              )}

              {!activeResumeSync && latestResumeSync && !latestResumeSync.running && (
                <div
                  role="status"
                  className={`flex items-start justify-between gap-2 rounded-lg border px-2.5 py-1.5 text-[11px] ${
                    latestResumeSync.stage === 'DONE'
                      ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                      : 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
                  }`}
                >
                  <span className="privacy-mask-strong leading-snug">
                    {latestResumeSync.message}
                    {latestResumeSync.stage === 'REVIEW_REQUIRED' && latestResumeSync.platform === 'gxrc' && (
                      <Link href="/resumes?review=gxrc" className="ml-2 font-semibold text-primary underline">
                        去简历中心核对
                      </Link>
                    )}
                    {Array.isArray(latestResumeSync.detectedAttachments) && latestResumeSync.detectedAttachments.length > 0
                      ? `（检测到 ${latestResumeSync.detectedAttachments.length} 份平台附件）`
                      : ''}
                  </span>
                  <button
                    type="button"
                    aria-label="关闭同步提示"
                    onClick={() => void handleDismissResumeTask(latestResumeSync.platform)}
                    className="opacity-60 hover:opacity-100 shrink-0 cursor-pointer"
                  >
                    <X className="h-3 w-3" />
                  </button>
                </div>
              )}

              {syncingPlatforms.length > 0 && !syncingPlatform && !activeResumeSync && (
                <div
                  role="status"
                  aria-live="polite"
                  className="flex items-center gap-2 rounded-xl border border-[#00BEBD]/35 bg-[#00BEBD]/[0.07] px-3 py-2 text-xs text-teal-900 dark:text-teal-200"
                >
                  <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
                  <span>
                    正在后台同步 {syncingPlatforms.map((code) => formatPlatformShort(code)).join('、')} 自选方向，完成后左侧方向将自动更新…
                  </span>
                </div>
              )}

              {activeResumeSync?.stage === 'AI_PARSING' && activeResumeSync.resumeId === selectedResumeId && (
                <p className="text-[10.5px] text-muted-foreground leading-snug">
                  已保存脱敏本机版，AI 正在继续精整；建议勾选上方「同步完成后自动填充」，也可直接用当前本机版开始填充。
                </p>
              )}

              <Button
                type="button"
                size="sm"
                disabled={smartFilling || selectedTrackIds.length === 0 || !selectedResumeId}
                onClick={() => void handleSmartFillSelected()}
                className="w-full h-9 rounded-lg bg-teal-600 hover:bg-teal-700 text-white text-xs font-medium"
              >
                {smartFilling ? <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" /> : <Sparkles className="mr-1.5 h-3.5 w-3.5" />}
                {smartFilling
                  ? (smartFillTask?.useAi ?? actualResumeUseAi)
                    ? 'AI 正在零编造提取技能与经历（可继续下一步）…'
                    : '本机规则正在整理简历并填充…'
                  : actualResumeUseAi
                  ? `AI 分析简历并填充已选 ${selectedTrackIds.length} 个方向`
                  : `本机规则整理并填充已选 ${selectedTrackIds.length} 个方向`}
              </Button>
              {smartFilling && (
                <p className="text-[10.5px] text-teal-800/85 dark:text-teal-200/85 text-center">
                  分析任务已在后台运行，离开或收起向导不会中断，完成后可在总览顶部「查看结果」。
                </p>
              )}
            </div>
          </div>

          {smartFillResult && pendingSmartFillTrackIds.length > 0 &&
            (!selectedSmartFillResult || pendingSmartFillTrackIds.some((id) => !selectedTrackIds.includes(id))) && (
              <button
                type="button"
                onClick={() => restoreResumeSelection(smartFillResult.resumeId, pendingSmartFillTrackIds)}
                className="text-xs font-semibold text-teal-700 dark:text-teal-300 hover:underline cursor-pointer"
              >
                继续处理 {pendingSmartFillTrackIds.length} 个待确认方向 →
              </button>
            )}

          {selectedSmartFillResult && selectedSmartFillResult.items.length > 0 && (() => {
            const fallbackTrackIds = selectedSmartFillResult.items
              .filter((it) => it.matchSource === 'LOCAL_FALLBACK')
              .map((it) => it.trackId)
            const fallbackCount = selectedSmartFillResult.fallbackCount ?? fallbackTrackIds.length
            const confirmingRetry = fallbackRetryResult === selectedSmartFillResult
            return (
              <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-white dark:bg-white/[0.02] p-3 space-y-2">
                <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                  <span className="font-semibold text-foreground flex items-center gap-1.5">
                    <ShieldCheck className="h-3.5 w-3.5 text-teal-600 shrink-0" />
                    <span className="privacy-mask-strong">{selectedSmartFillResult.message}</span>
                  </span>
                  <span
                    className={`text-[11px] ${
                      selectedSmartFillResult.aiTimedOutOrFailed || fallbackCount > 0
                        ? 'text-amber-700 dark:text-amber-300 font-medium'
                        : 'text-muted-foreground'
                    }`}
                  >
                    {selectedSmartFillResult.aiTimedOutOrFailed
                      ? 'AI 异常 · 本机规则兜底'
                      : selectedSmartFillResult.mode === 'AI_MATCHED'
                      ? `AI 定向提取${selectedSmartFillResult.modelUsed ? ` · ${selectedSmartFillResult.modelUsed}` : ''}${
                          fallbackCount > 0 ? ` · 含 ${fallbackCount} 项规则兜底` : ''
                        }`
                      : '0-Key 本地规则匹配'}
                  </span>
                </div>
                <div className="grid grid-cols-1 md:grid-cols-2 gap-2">
                  {selectedSmartFillResult.items.map((item) => {
                    const sourceBadge = formatMatchSourceBadge(item.matchSource)
                    return (
                      <div
                        key={item.trackId}
                        className={`rounded-lg border px-2.5 py-2 text-[11.5px] space-y-1 ${
                          item.status === 'FILLED'
                            ? item.matchSource === 'LOCAL_FALLBACK'
                              ? 'border-amber-400/40 bg-amber-500/[0.05]'
                              : 'border-emerald-500/30 bg-emerald-500/[0.06]'
                            : item.status === 'SKIPPED_CROSS_DOMAIN' || item.status === 'NEEDS_CONFIRMATION'
                            ? 'border-amber-400/35 bg-amber-500/[0.06]'
                            : 'border-slate-200 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.03]'
                        }`}
                      >
                        <div className="flex items-center justify-between gap-1.5">
                          <span className="font-semibold text-foreground truncate">{item.trackName}</span>
                          <div className="flex items-center gap-1 shrink-0">
                            {sourceBadge && (
                              <span
                                title={item.fallbackReason || undefined}
                                className={`rounded-full border px-1.5 py-0 text-[9.5px] font-medium ${sourceBadge.cls}`}
                              >
                                {sourceBadge.label}
                              </span>
                            )}
                            <span
                              className={`rounded-full px-2 py-0 text-[10px] font-medium ${
                                item.status === 'FILLED'
                                  ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                                  : item.status === 'SKIPPED_CROSS_DOMAIN' || item.status === 'NEEDS_CONFIRMATION'
                                  ? 'bg-amber-500/15 text-amber-800 dark:text-amber-300'
                                  : 'bg-slate-200/80 dark:bg-white/10 text-muted-foreground'
                              }`}
                            >
                              {item.status === 'FILLED'
                                ? '已填充'
                                : item.status === 'SKIPPED_CROSS_DOMAIN'
                                ? '跨方向留白'
                                : item.status === 'NEEDS_CONFIRMATION'
                                ? '待确认'
                                : '保留原配置'}
                            </span>
                          </div>
                        </div>
                        <div className="text-muted-foreground">{item.reason}</div>
                        {item.matchSource === 'LOCAL_FALLBACK' && item.fallbackReason && (
                          <div className="text-[10.5px] text-amber-800 dark:text-amber-300">
                            说明：{item.fallbackReason}
                          </div>
                        )}
                        {item.status === 'NEEDS_CONFIRMATION' && (
                          <label className="flex items-center gap-1.5 pt-1 text-foreground">
                            <input
                              type="checkbox"
                              checked={weakTrackIdsToApply.includes(item.trackId)}
                              disabled={smartFilling || !selectedTrackIds.includes(item.trackId)}
                              onChange={(event) => {
                                const checked = event.target.checked
                                setConfirmedWeakTrackIds((ids) => checked ? [...ids, item.trackId] : ids.filter((id) => id !== item.trackId))
                              }}
                            />
                            确认填充{item.trackName}
                          </label>
                        )}
                        {item.appliedCoreSkills.length > 0 && (
                          <div className="flex flex-wrap gap-1 pt-0.5">
                            {item.appliedCoreSkills.slice(0, 6).map((s) => (
                              <span
                                key={s}
                                className="rounded bg-white/90 dark:bg-white/10 border border-slate-200/70 dark:border-white/10 px-1.5 py-0 text-[10px] text-foreground/85"
                              >
                                {s}
                              </span>
                            ))}
                          </div>
                        )}
                      </div>
                    )
                  })}
                </div>
                {(pendingSmartFillTrackIds.length > 0 || (fallbackTrackIds.length > 0 && actualResumeUseAi)) && (
                  <div className="flex flex-wrap items-center gap-2 pt-0.5">
                    {pendingSmartFillTrackIds.length > 0 && (
                      <Button
                        size="sm"
                        variant="outline"
                        disabled={smartFilling || weakTrackIdsToApply.length === 0}
                        onClick={() => void handleSmartFillSelected(weakTrackIdsToApply)}
                      >
                        填充已确认方向
                      </Button>
                    )}
                    {fallbackTrackIds.length > 0 && actualResumeUseAi && !confirmingRetry && (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={smartFilling}
                        onClick={() => setFallbackRetryResult(selectedSmartFillResult)}
                        className="text-amber-800 dark:text-amber-200 border-amber-400/50 hover:bg-amber-500/10"
                      >
                        重试 {fallbackTrackIds.length} 个兜底方向（AI）
                      </Button>
                    )}
                  </div>
                )}
                {confirmingRetry && fallbackTrackIds.length > 0 && actualResumeUseAi && (
                  <div
                    role="group"
                    aria-label="确认重试方向"
                    className="flex flex-wrap items-center gap-2 rounded-lg border border-amber-400/40 bg-amber-500/[0.06] px-2.5 py-2 text-xs text-amber-900 dark:text-amber-200"
                  >
                    <p className="min-w-0 flex-1">
                      重试会重新填写这 {fallbackTrackIds.length} 个方向的技能、简历背景和目标职级。
                      已绑定其他专属简历的方向会保留原配置。
                    </p>
                    <Button type="button" size="sm" variant="ghost" onClick={() => setFallbackRetryResult(null)}>
                      取消
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={smartFilling}
                      onClick={() => void handleSmartFillSelected([], fallbackTrackIds)}
                    >
                      确认重试
                    </Button>
                  </div>
                )}
              </div>
            )
          })()}

          {step3Notice && (!step3Notice.ok || !selectedSmartFillResult) && (
            <div
              role={step3Notice.ok ? 'status' : 'alert'}
              className={`flex flex-wrap items-center justify-between gap-2 rounded-xl border px-3 py-2 text-xs ${
                step3Notice.ok
                  ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
              }`}
            >
              <span className="privacy-mask-strong">{step3Notice.text}</span>
            </div>
          )}

          <ResumeSanitizePreviewModal
            data={sanitizePreview}
            onCancelKeepLocal={() => {
              setSanitizePreview(null)
              setStep3Notice({
                ok: true,
                text: '已保留本机脱敏版（未外发至大模型），可随时点击「核对 / 微调提取文本」再确认',
              })
            }}
            onCompleted={(outcome) => void handleSanitizePreviewCompleted(outcome)}
          />

          <div className="flex flex-wrap items-center justify-between gap-2 pt-3 border-t border-slate-100 dark:border-white/[0.07]">
            <Button type="button" size="sm" variant="ghost" onClick={() => setStep(2)} className="h-8 rounded-full text-xs">
              ← 上一步
            </Button>
            <Button
              type="button"
              size="sm"
              onClick={() => setStep(4)}
              className="h-8 rounded-full bg-teal-600 hover:bg-teal-700 text-white px-4 text-xs"
            >
              下一步
              <ArrowRight className="ml-1 h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      )}

      {/* ================= STEP 4: 15 秒偏好问卷 ================= */}
      {step === 4 && (
        <div className="space-y-4">
          <div className="space-y-0.5">
            <h3 className="text-sm font-semibold text-foreground flex items-center gap-1.5">
              <SlidersHorizontal className="h-4 w-4 text-teal-600 dark:text-teal-400" />
              <span>偏好问卷</span>
            </h3>
            <p className="text-xs text-muted-foreground">
              决定 10 维打分排位，套用至所选方向，后续可随时在「求职意向」细调。
            </p>
          </div>

          <div className="space-y-2">
            <div className="text-xs font-semibold text-foreground">Q1. 这次找工作，最看重什么？（单选）</div>
            <div className="grid grid-cols-1 sm:grid-cols-3 lg:grid-cols-5 gap-2">
              {presets.map((p) => {
                const active = presetMode === p.code
                return (
                  <button
                    key={p.code}
                    type="button"
                    onClick={() => {
                      editedPrefs.current.add('presetMode')
                      setPresetMode(p.code)
                    }}
                    className={`rounded-xl border p-2.5 text-left transition-all cursor-pointer ${
                      active
                        ? 'border-teal-600 bg-teal-600/10 shadow-xs'
                        : 'border-slate-200 dark:border-white/12 bg-white dark:bg-white/[0.03] hover:border-teal-400/60'
                    }`}
                  >
                    <div className="flex items-center justify-between gap-1">
                      <span className="text-xs font-semibold text-foreground">{p.name}</span>
                      {active && <Check className="h-3.5 w-3.5 text-teal-600 shrink-0" />}
                    </div>
                    <p className="text-[11px] text-muted-foreground mt-1 leading-snug">{p.description}</p>
                  </button>
                )
              })}
            </div>
          </div>

          <div className="space-y-2">
            <div className="text-xs font-semibold text-foreground">Q2. 哪些情况直接排除？（多选）</div>
            <div className="flex flex-wrap gap-2">
              {[
                { label: '不要外包 / 驻场 / 派遣', active: vetoOutsource, key: 'vetoOutsource', toggle: () => setVetoOutsource((v) => !v) },
                { label: '不要单休', active: vetoSingleRest, key: 'vetoSingleRest', toggle: () => setVetoSingleRest((v) => !v) },
                { label: '拒绝猎头 / 代招', active: vetoHeadhunter, key: 'vetoHeadhunter', toggle: () => setVetoHeadhunter((v) => !v) },
                { label: '低于心理底薪直接淘汰', active: vetoBelowFloorSalary, key: 'vetoBelowFloorSalary', toggle: () => setVetoBelowFloorSalary((v) => !v) },
                { label: '过滤长期不活跃 HR', active: filterDeadHr, key: 'filterDeadHr', toggle: () => setFilterDeadHr((v) => !v) },
              ].map((opt) => (
                <button
                  key={opt.label}
                  type="button"
                  onClick={() => {
                    editedPrefs.current.add(opt.key)
                    opt.toggle()
                  }}
                  className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1.5 text-xs font-medium transition-colors cursor-pointer ${
                    opt.active
                      ? 'border-rose-500/45 bg-rose-500/10 text-rose-800 dark:text-rose-200'
                      : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-muted-foreground hover:border-slate-300'
                  }`}
                >
                  {opt.active ? <Check className="h-3 w-3" /> : <Plus className="h-3 w-3 opacity-60" />}
                  <span>{opt.label}</span>
                </button>
              ))}
            </div>
          </div>

          <div className="rounded-xl border border-orange-500/20 bg-orange-500/[0.03] dark:bg-orange-500/[0.04] p-3 space-y-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-1.5">
                <ShieldBan className="h-3.5 w-3.5 text-orange-500 shrink-0" />
                <span className="text-xs font-semibold text-foreground">
                  Q3. 全局黑名单 · 常用屏蔽词（选填，点选才加入）
                </span>
                <InfoTip
                  maxWidth={340}
                  content="为避免误伤应聘 HR、兼职、销售或正规包培训岗的求职者，择栖出厂默认不预置任何黑名单。点选或输入不想看的公司/岗位词后，命中将直接判 D 级并在自动与批量投递中强制跳过；此处仅做增量添加，不会删除你已有的黑名单。"
                />
              </div>
              <div className="flex items-center gap-2 text-[11px] text-muted-foreground">
                {blacklistLoaded && (
                  <span className="tabular-nums">
                    已生效 {savedBlacklist.length} 条
                    {pendingBlacklistItems.length > 0 ? ` · 待新增 ${pendingBlacklistItems.length} 条` : ''}
                  </span>
                )}
                <Link
                  href="/preferences?tab=redlines"
                  className="text-teal-700 dark:text-teal-300 hover:underline shrink-0"
                >
                  完整管理 →
                </Link>
              </div>
            </div>
            <p className="text-[11px] text-muted-foreground leading-relaxed">
              出厂默认留空以免误伤其他行业岗位；按需点选下方高频雷词或顺手填现东家，点击底部「保存并去开扫」一并生效。
            </p>
            <div className="flex flex-wrap gap-1.5">
              {ONBOARDING_BLACKLIST_PRESETS.map((chip) => {
                const key = blacklistEntryKey(chip.type, chip.value)
                const alreadySaved = savedBlacklistKeys.has(key)
                const selected = pendingBlacklistKeys.has(key)
                return (
                  <button
                    key={key}
                    type="button"
                    disabled={alreadySaved}
                    title={alreadySaved ? `已在全局黑名单中（${chip.scopeLabel}）` : chip.tip}
                    onClick={() => toggleOnboardingBlacklistPreset(chip.type, chip.value)}
                    className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-1 text-[11.5px] font-medium transition-colors ${
                      alreadySaved
                        ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200 cursor-default'
                        : selected
                        ? 'border-orange-500/50 bg-orange-500/12 text-orange-800 dark:text-orange-200 cursor-pointer'
                        : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-muted-foreground hover:border-orange-400/60 hover:text-foreground cursor-pointer'
                    }`}
                  >
                    {alreadySaved || selected ? (
                      <Check className="h-3 w-3 shrink-0" />
                    ) : (
                      <Plus className="h-3 w-3 shrink-0 opacity-60" />
                    )}
                    <span>{chip.value}</span>
                    <span className="text-[10px] opacity-60">
                      {alreadySaved ? '已有' : chip.scopeLabel}
                    </span>
                  </button>
                )
              })}
            </div>
            <div className="flex flex-col sm:flex-row gap-1.5 pt-0.5">
              <select
                aria-label="自定义屏蔽词类型"
                value={customBlacklistType}
                onChange={(e) => setCustomBlacklistType(normalizeBlacklistType(e.target.value))}
                className="h-8 sm:w-32 shrink-0 rounded-lg border border-slate-300/80 dark:border-white/15 bg-white dark:bg-white/5 px-2 text-xs text-foreground outline-none focus:border-teal-500 focus:ring-2 focus:ring-teal-400/25"
              >
                <option value="company">屏蔽公司</option>
                <option value="job">只查标题</option>
                <option value="job_content">含正文严查</option>
                <option value="recruiter">屏蔽招聘者</option>
              </select>
              <Input
                value={customBlacklistInput}
                onChange={(e) => setCustomBlacklistInput(e.target.value)}
                onPaste={(e) => {
                  const next = applyMultilineBlacklistPaste(
                    customBlacklistInput,
                    e.clipboardData.getData('text'),
                    e.currentTarget.selectionStart,
                    e.currentTarget.selectionEnd
                  )
                  if (next !== null) {
                    e.preventDefault()
                    setCustomBlacklistInput(next)
                  }
                }}
                onKeyDown={(e) => {
                  if (isImeSafeEnter(e)) {
                    e.preventDefault()
                    commitCustomBlacklistInput()
                  }
                }}
                placeholder="选填：顺手加现东家或屏蔽词（顿号/逗号多条），如：某公司、语音厅"
                className="h-8 rounded-lg text-xs privacy-mask"
              />
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={!customBlacklistInput.trim()}
                onClick={commitCustomBlacklistInput}
                className="h-8 rounded-lg px-3 text-xs shrink-0"
              >
                <Plus className="mr-1 h-3 w-3" />
                加入
              </Button>
            </div>
            {customPendingBlacklistItems.length > 0 && (
              <div className="flex flex-wrap items-center gap-1.5 pt-0.5">
                <span className="text-[11px] text-muted-foreground">待保存自定义：</span>
                {customPendingBlacklistItems.map((item) => {
                  const key = blacklistEntryKey(item.type, item.value)
                  return (
                    <span
                      key={key}
                      className="inline-flex items-center gap-1 rounded-full border border-orange-500/40 bg-orange-500/10 px-2.5 py-0.5 text-[11px] font-medium text-orange-800 dark:text-orange-200"
                    >
                      <span className="opacity-65">{BLACKLIST_TYPE_SHORT_LABELS[item.type]}</span>
                      <span className="privacy-mask">{item.value}</span>
                      <button
                        type="button"
                        aria-label="移除待添加黑名单"
                        onClick={() => removePendingBlacklistItem(item.type, item.value)}
                        className="opacity-70 hover:opacity-100 cursor-pointer"
                      >
                        <X className="h-3 w-3" />
                      </button>
                    </span>
                  )
                })}
              </div>
            )}
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 items-start pt-1">
            <SearchableCitySelect
              size="sm"
              label="常驻 / 目标城市"
              value={homeCity}
              cities={cityOptions}
              onChange={(city) => {
                if (city === homeCity) return
                editedPrefs.current.add('homeCity')
                setHomeCity(city)
                setHomeCityDirty(true)
                setPreferredDistricts([])
                setDistrictsDirty(true)
              }}
            />
            <SearchableDistrictSelect
              size="sm"
              label="意向商圈 / 行政区（选填）"
              city={homeCity}
              values={preferredDistricts}
              districts={districtOptions}
              maxVisibleChips={2}
              onChange={(next) => {
                editedPrefs.current.add('districts')
                setPreferredDistricts(next)
                setDistrictsDirty(true)
              }}
            />
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-3 gap-3 items-start">
            <div className="space-y-1.5">
              <div className="h-5 flex items-center">
                <label className="text-[11.5px] font-medium text-foreground/85 leading-none">本人学历</label>
              </div>
              <select
                value={userDegree}
                onChange={(e) => {
                  editedPrefs.current.add('userDegree')
                  setUserDegree(e.target.value)
                }}
                className="h-9 w-full box-border rounded-lg border border-slate-300/80 dark:border-white/15 bg-white dark:bg-white/5 px-2.5 py-1 text-xs text-foreground shadow-xs outline-none focus:border-teal-500 focus:ring-2 focus:ring-teal-400/25"
              >
                <option value="">暂不填写</option>
                <option value="大专">大专</option>
                <option value="本科">本科</option>
                <option value="硕士">硕士</option>
                <option value="博士">博士</option>
              </select>
            </div>
            <div className="space-y-1.5">
              <div className="h-5 flex items-center justify-between gap-1">
                <label className="text-[11.5px] font-medium text-foreground/85 leading-none">期望月薪（K，选填）</label>
                {syncedSalarySummary.hasSynced && !editedPrefs.current.has('expectedSalary') && (
                  <span className="text-[10px] text-teal-700 dark:text-teal-300 leading-none">已自动带出</span>
                )}
              </div>
              <div className="flex items-center gap-1.5">
                <Input
                  type="number"
                  min={1}
                  max={200}
                  value={expectedSalaryMinK}
                  onChange={(e) => {
                    editedPrefs.current.add('expectedSalary')
                    setExpectedSalaryMinK(e.target.value)
                    setStep4Notice(null)
                  }}
                  placeholder="如：6"
                  aria-label="期望月薪下限（K）"
                  className="h-9 rounded-lg text-xs privacy-mask"
                />
                <span className="text-xs text-muted-foreground shrink-0">–</span>
                <Input
                  type="number"
                  min={1}
                  max={300}
                  value={expectedSalaryMaxK}
                  onChange={(e) => {
                    editedPrefs.current.add('expectedSalary')
                    setExpectedSalaryMaxK(e.target.value)
                    setStep4Notice(null)
                  }}
                  placeholder="如：10"
                  aria-label="期望月薪上限（K）"
                  className="h-9 rounded-lg text-xs privacy-mask"
                />
              </div>
              {syncedSalarySummary.distinctCount > 1 && !editedPrefs.current.has('expectedSalary') && (
                <p className="text-[10.5px] text-muted-foreground leading-snug">
                  未改时保留各方向各自薪资；改动后统一覆盖所选方向。
                </p>
              )}
            </div>
            <div className="space-y-1.5">
              <div className="h-5 flex items-center">
                <label className="text-[11.5px] font-medium text-foreground/85 leading-none">最低月薪底线（K，选填）</label>
              </div>
              <Input
                type="number"
                min={1}
                max={200}
                value={hardFloorSalaryK}
                onChange={(e) => {
                  editedPrefs.current.add('floor')
                  setHardFloorSalaryK(e.target.value)
                }}
                placeholder={
                  Number(expectedSalaryMinK) > 0
                    ? `如：${Math.max(1, Math.floor(Number(expectedSalaryMinK) * 0.85))}`
                    : defaultSalaryMinK
                      ? `如：${Math.max(1, Math.floor(defaultSalaryMinK * 0.85))}`
                      : '如：5'
                }
                className="h-9 rounded-lg text-xs privacy-mask"
              />
            </div>
          </div>

          {step4Notice && (
            <div
              className={`rounded-xl border px-3 py-2 text-xs ${
                step4Notice.ok
                  ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
              }`}
            >
              {step4Notice.text}
            </div>
          )}

          <div className="flex flex-wrap items-center justify-between gap-2 pt-3 border-t border-slate-100 dark:border-white/[0.07]">
            <Button type="button" size="sm" variant="ghost" onClick={() => setStep(3)} className="h-8 rounded-full text-xs">
              ← 上一步
            </Button>
            <Button
              type="button"
              size="sm"
              disabled={applyingPrefs}
              onClick={() => void handleApplyPreferences()}
              className="h-8 rounded-full bg-teal-600 hover:bg-teal-700 text-white px-4 text-xs"
            >
              {applyingPrefs && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
              保存并去开扫
              <ArrowRight className="ml-1 h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      )}

      {/* ================= STEP 5: 确认就绪，一键开扫 ================= */}
      {step === 5 && (
        <div className="space-y-4">
          <div className="space-y-0.5">
            <h3 className="text-sm font-semibold text-foreground flex items-center gap-1.5">
              <Play className="h-4 w-4 text-teal-600 dark:text-teal-400 fill-current" />
              <span>确认就绪，立即开扫</span>
            </h3>
            <p className="text-xs text-muted-foreground">
              本次仅采集岗位。任选下方平台即可开扫。
            </p>
            {scanFailed && <p role="alert" className="mt-2 text-xs text-amber-700 dark:text-amber-300">扫描未启动，请检查平台登录和运行状态后重试。</p>}
          </div>

          <div className="grid grid-cols-2 lg:grid-cols-4 gap-2.5 text-xs">
            <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] p-3 space-y-1">
              <div className="text-[11px] text-muted-foreground">大模型</div>
              <div className="font-semibold text-foreground truncate">
                {effectiveUseAi ? model || '已配置' : '0-Key 模式'}
              </div>
            </div>
            <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] p-3 space-y-1">
              <div className="text-[11px] text-muted-foreground">求职方向</div>
              <div className="font-semibold text-foreground truncate">
                {selectedTracksObj.length > 0
                  ? `${selectedTracksObj.length} 个 · ${selectedTracksObj[0].name}${selectedTracksObj.length > 1 ? ' 等' : ''}`
                  : `${localTracks.length} 个方向`}
              </div>
            </div>
            <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] p-3 space-y-1">
              <div className="text-[11px] text-muted-foreground">关联简历</div>
              <div className="font-semibold text-foreground truncate privacy-mask-strong flex items-center gap-1">
                {activeResumeSync ? (
                  <>
                    <Loader2 className="h-3 w-3 animate-spin text-teal-600 shrink-0" />
                    <span className="text-teal-700 dark:text-teal-300 truncate">
                      {activeResumeSync.stage === 'AI_PARSING'
                        ? '已保存 · AI 整理中'
                        : activeResumeSync.stage === 'AUTO_FILLING'
                        ? '已保存 · 自动填充中'
                        : formatResumeSyncStageShort(activeResumeSync.stage)}
                    </span>
                  </>
                ) : smartFilling ? (
                  <>
                    <Loader2 className="h-3 w-3 animate-spin text-teal-600 shrink-0" />
                    <span className="text-teal-700 dark:text-teal-300 truncate">
                      {(smartFillTask?.useAi ?? actualResumeUseAi) ? 'AI 填充方向中…' : '本机填充方向中…'}
                    </span>
                  </>
                ) : selectedResumeObj ? (
                  privacyMode
                    ? '已隐藏简历名称'
                    : selectedResumeObj.title || selectedResumeObj.fileName
                ) : (
                  '暂未上传'
                )}
              </div>
            </div>
            <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] p-3 space-y-1">
              <div className="text-[11px] text-muted-foreground">评分倾向</div>
              <div className="font-semibold text-teal-700 dark:text-teal-300 truncate">
                {activePresetMeta?.name || '长期蹲好岗（均衡）'}
              </div>
            </div>
          </div>

          {blacklistLoaded && (
            <div
              className={`flex flex-wrap items-center justify-between gap-2 rounded-xl border px-3.5 py-2 text-xs ${
                pendingBlacklistItems.length > 0 || customBlacklistInput.trim()
                  ? 'border-amber-400/40 bg-amber-500/10 text-amber-900 dark:text-amber-200'
                  : savedBlacklist.length > 0
                  ? 'border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] text-muted-foreground'
                  : 'border-orange-500/25 bg-orange-500/[0.05] text-orange-900 dark:text-orange-200'
              }`}
            >
              <span className="inline-flex items-center gap-1.5 min-w-0">
                <ShieldBan className="h-3.5 w-3.5 text-orange-500 shrink-0" />
                {pendingBlacklistItems.length > 0 || customBlacklistInput.trim() ? (
                  <span>
                    你在第 4 步勾选了待保存的屏蔽词（尚未提交），请回第 4 步点「保存并去开扫」使其生效。
                  </span>
                ) : savedBlacklist.length > 0 ? (
                  <span>
                    全局黑名单已生效 <b className="text-foreground tabular-nums">{savedBlacklist.length}</b> 条（命中直判 D 级并在投递中强制跳过）。
                  </span>
                ) : (
                  <span>
                    全局黑名单暂未设置（出厂默认留空）；如需提前屏蔽中介、兼职、培训贷或现东家，建议先回第 4 步快速点选。
                  </span>
                )}
              </span>
              <div className="flex items-center gap-2.5 shrink-0">
                <button
                  type="button"
                  onClick={() => setStep(4)}
                  className="font-semibold text-teal-700 dark:text-teal-300 hover:underline cursor-pointer"
                >
                  {savedBlacklist.length > 0 && pendingBlacklistItems.length === 0 && !customBlacklistInput.trim()
                    ? '回第 4 步补充'
                    : '去第 4 步点选 →'}
                </button>
                <Link
                  href="/preferences?tab=redlines"
                  className="text-muted-foreground hover:text-foreground hover:underline"
                >
                  完整黑名单
                </Link>
              </div>
            </div>
          )}

          {/* 后台简历同步 / AI 填充仍在运行时给出清晰说明与预期提示 */}
          {hasServerTrackedTask && (
            <div
              role="status"
              aria-live="polite"
              className="rounded-xl border border-[#00BEBD]/40 bg-[#00BEBD]/[0.07] px-3.5 py-2.5 text-xs text-teal-950 dark:text-teal-100 space-y-1.5"
            >
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="inline-flex items-center gap-1.5 font-medium text-teal-900 dark:text-teal-200">
                  <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
                  <span className="privacy-mask-strong">
                    {activeResumeSync
                      ? activeResumeSync.message
                      : smartFillTask?.message || '正在后台分析简历并填充所选方向…'}
                  </span>
                </span>
                <div className="flex items-center gap-2 shrink-0">
                  {activeResumeSync && !activeResumeSync.autoFillRequested && selectedTrackIds.length > 0 && (
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={attachingAutoFill}
                      onClick={() => void handleAttachAutoFill(activeResumeSync.platform)}
                      className="h-7 rounded-full px-2.5 text-[11px] bg-white/80 dark:bg-white/5"
                    >
                      {attachingAutoFill && <Loader2 className="mr-1 h-3 w-3 animate-spin" />}
                      同步完自动填充 {selectedTrackIds.length} 个方向
                    </Button>
                  )}
                  <button
                    type="button"
                    onClick={() => setStep(3)}
                    className="text-[11px] font-semibold text-teal-700 dark:text-teal-300 hover:underline cursor-pointer"
                  >
                    回第 3 步查看 →
                  </button>
                </div>
              </div>
              <p className="text-[11px] text-muted-foreground leading-snug">
                现在点「立即快扫」将按当前已保存的设置启动；分析完成后会自动保存，并重算已采集岗位的初筛分（扫岗结束后刷新即可全部对齐）。收起向导也不会中断任务。
              </p>
            </div>
          )}

          {uploadingResume && (
            <p role="status" className="text-xs text-teal-900 dark:text-teal-200">
              本地简历仍在上传整理中。
            </p>
          )}
          {step3Notice && !step3Notice.ok && (
            <p role="alert" className="text-xs text-amber-800 dark:text-amber-200 privacy-mask-strong">
              {step3Notice.text}
            </p>
          )}

          {!hasPendingTask && smartFillResult && pendingSmartFillTrackIds.length > 0 && (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-400/40 bg-amber-500/10 px-3.5 py-2 text-xs text-amber-900 dark:text-amber-200">
              <span>
                有 {pendingSmartFillTrackIds.length} 个方向待你确认是否关联简历。
              </span>
              <button
                type="button"
                onClick={() => {
                  restoreResumeSelection(smartFillResult.resumeId, pendingSmartFillTrackIds)
                  setStep(3)
                }}
                className="font-semibold hover:underline cursor-pointer shrink-0"
              >
                去第 3 步确认 →
              </button>
            </div>
          )}

          {/* 沟通进展自动拉取策略（只读回显实际状态，拨动即实时保存） */}
          {(() => {
            const anyAutoEnabled =
              autoSyncReady &&
              (autoSyncConfig.syncAfterScan || autoSyncConfig.syncOnPageOpen || autoSyncConfig.periodicEnabled)
            const isDefaultAuto =
              autoSyncConfig.syncAfterScan &&
              autoSyncConfig.syncOnPageOpen &&
              autoSyncConfig.periodicEnabled &&
              autoSyncConfig.intervalMinutes === 60 &&
              (autoSyncConfig.activeHours || '08:00-23:00') === '08:00-23:00'
            return (
              <div className="rounded-xl border border-slate-200/85 dark:border-white/12 bg-slate-50/55 dark:bg-white/[0.02] p-3.5 space-y-2.5 text-xs">
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div className="space-y-0.5 min-w-0">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-semibold text-foreground inline-flex items-center gap-1.5">
                        <Clock className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400 shrink-0" />
                        <span>沟通进展自动拉取</span>
                      </span>
                      <span
                        className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10.5px] font-medium ${
                          !autoSyncReady
                            ? 'bg-slate-200/75 dark:bg-white/10 text-muted-foreground'
                            : anyAutoEnabled
                            ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                            : 'bg-slate-200/75 dark:bg-white/10 text-muted-foreground'
                        }`}
                      >
                        <span
                          className={`h-1.5 w-1.5 rounded-full ${
                            anyAutoEnabled ? 'bg-emerald-500' : 'bg-slate-400 dark:bg-slate-500'
                          }`}
                        />
                        <span>
                          {!autoSyncReady
                            ? autoSyncLoadError
                              ? '读取失败'
                              : '读取中…'
                            : anyAutoEnabled
                            ? isDefaultAuto
                              ? '已默认开启'
                              : '已开启'
                            : '已关闭'}
                        </span>
                      </span>
                      {savingAutoSync && <Loader2 className="h-3 w-3 animate-spin text-teal-600" />}
                    </div>
                    <p className="text-[11px] text-muted-foreground leading-snug">
                      只读同步已在线平台的沟通和投递进展，绝不唤醒休眠会话；后续可随时在「面试与 Offer → 自动拉取」调整。
                    </p>
                  </div>

                  {autoSyncReady ? (
                    <button
                      type="button"
                      aria-expanded={autoSyncFreqOpen}
                      onClick={() => setAutoSyncFreqOpen((v) => !v)}
                      className="inline-flex items-center gap-1 rounded-full border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 px-2.5 py-1 text-[11px] font-medium text-muted-foreground hover:text-foreground transition-colors cursor-pointer shrink-0"
                    >
                      <span className="tabular-nums">间隔 {autoSyncConfig.intervalMinutes} 分钟</span>
                      <span>· 调整</span>
                      {autoSyncFreqOpen ? (
                        <ChevronUp className="h-3 w-3" />
                      ) : (
                        <ChevronDown className="h-3 w-3" />
                      )}
                    </button>
                  ) : autoSyncLoadError ? (
                    <button
                      type="button"
                      onClick={() => void loadAutoSyncConfigOnly()}
                      className="text-[11px] font-medium text-teal-700 dark:text-teal-300 hover:underline cursor-pointer shrink-0"
                    >
                      重新读取
                    </button>
                  ) : null}
                </div>

                <div className="grid grid-cols-1 sm:grid-cols-3 gap-2">
                  <label className="flex items-center justify-between gap-2 rounded-lg border border-slate-200/75 dark:border-white/10 bg-white dark:bg-white/[0.03] px-2.5 py-2 cursor-pointer">
                    <div className="min-w-0">
                      <div className="text-[11.5px] font-medium text-foreground truncate">扫岗后顺手拉取</div>
                      <div className="text-[10px] text-muted-foreground leading-snug">扫岗后检查沟通进展</div>
                    </div>
                    <Switch
                      size="sm"
                      checked={autoSyncConfig.syncAfterScan}
                      disabled={savingAutoSync || !autoSyncReady}
                      onCheckedChange={(v) => void handleSaveAutoSyncConfig({ syncAfterScan: v })}
                    />
                  </label>

                  <label className="flex items-center justify-between gap-2 rounded-lg border border-slate-200/75 dark:border-white/10 bg-white dark:bg-white/[0.03] px-2.5 py-2 cursor-pointer">
                    <div className="min-w-0">
                      <div className="text-[11.5px] font-medium text-foreground truncate">打开页面时更新</div>
                      <div className="text-[10px] text-muted-foreground leading-snug">打开「面试与 Offer」时更新</div>
                    </div>
                    <Switch
                      size="sm"
                      checked={autoSyncConfig.syncOnPageOpen}
                      disabled={savingAutoSync || !autoSyncReady}
                      onCheckedChange={(v) => void handleSaveAutoSyncConfig({ syncOnPageOpen: v })}
                    />
                  </label>

                  <label className="flex items-center justify-between gap-2 rounded-lg border border-slate-200/75 dark:border-white/10 bg-white dark:bg-white/[0.03] px-2.5 py-2 cursor-pointer">
                    <div className="min-w-0">
                      <div className="text-[11.5px] font-medium text-foreground truncate">定时更新</div>
                      <div className="text-[10px] text-muted-foreground leading-snug">定时检查并提示新回复</div>
                    </div>
                    <Switch
                      size="sm"
                      checked={autoSyncConfig.periodicEnabled}
                      disabled={savingAutoSync || !autoSyncReady}
                      onCheckedChange={(v) => void handleSaveAutoSyncConfig({ periodicEnabled: v })}
                    />
                  </label>
                </div>

                {autoSyncFreqOpen && autoSyncReady && (
                  <div className="pt-2 border-t border-slate-200/70 dark:border-white/[0.08] flex flex-wrap items-center justify-between gap-3">
                    <div className="flex flex-wrap items-center gap-1.5">
                      <span className="text-[11px] text-muted-foreground">最小间隔：</span>
                      {COMM_AUTO_SYNC_INTERVAL_OPTIONS.map((min) => {
                        const active = autoSyncConfig.intervalMinutes === min
                        return (
                          <button
                            key={min}
                            type="button"
                            disabled={savingAutoSync}
                            onClick={() => void handleSaveAutoSyncConfig({ intervalMinutes: min })}
                            className={`rounded-lg border px-2 py-0.5 text-[11px] font-medium transition-colors cursor-pointer ${
                              active
                                ? 'border-teal-600 bg-teal-600/12 text-teal-800 dark:text-teal-200 font-semibold'
                                : 'border-slate-200 dark:border-white/12 bg-white dark:bg-white/5 text-muted-foreground hover:text-foreground'
                            }`}
                          >
                            {min} 分钟
                          </button>
                        )
                      })}
                    </div>
                    {autoSyncConfig.periodicEnabled && (
                      <div className="flex flex-wrap items-center gap-1.5">
                        <span className="text-[11px] text-muted-foreground">活跃时段：</span>
                        {COMM_AUTO_SYNC_ACTIVE_HOURS_OPTIONS.map((opt) => {
                          const active = (autoSyncConfig.activeHours || '08:00-23:00') === opt.value
                          return (
                            <button
                              key={opt.value}
                              type="button"
                              disabled={savingAutoSync}
                              onClick={() => void handleSaveAutoSyncConfig({ activeHours: opt.value })}
                              className={`rounded-lg border px-2 py-0.5 text-[11px] transition-colors cursor-pointer ${
                                active
                                  ? 'border-teal-600 bg-teal-600/12 text-teal-800 dark:text-teal-200 font-medium'
                                  : 'border-slate-200 dark:border-white/12 bg-white dark:bg-white/5 text-muted-foreground hover:text-foreground'
                              }`}
                            >
                              {opt.label}
                            </button>
                          )
                        })}
                      </div>
                    )}
                  </div>
                )}

                {autoSyncError && (
                  <p role="alert" className="text-[11px] text-amber-700 dark:text-amber-300">
                    {autoSyncError}
                  </p>
                )}
              </div>
            )
          })()}

          {readyPlatforms.length === 0 ? (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-400/40 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-900 dark:text-amber-200">
              <span className="inline-flex items-center gap-1.5">
                <AlertTriangle className="h-4 w-4 shrink-0" />
                <span>尚未登录任何招聘平台，请先完成任一平台扫码登录。</span>
              </span>
              <Button type="button" size="sm" variant="outline" onClick={() => setStep(2)} className="h-7 rounded-lg text-xs">
                去登录
              </Button>
            </div>
          ) : (
            <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-3">
              {platforms.map((p) => {
                const ready = isPlatformReady(p)
                const isBusy = busyPlatform === p.code || p.isRunning
                const normCode = normalizePlatformCode(p.code)
                const selectedForPlatform = selectedTracksObj.filter(
                  (t) => t.enabled && (t.platforms ?? []).some((pl) => normalizePlatformCode(pl) === normCode)
                )
                const allForPlatform = localTracks.filter(
                  (t) => t.enabled && (t.platforms ?? []).some((pl) => normalizePlatformCode(pl) === normCode)
                )
                const scanTrackIds =
                  selectedForPlatform.length > 0 ? selectedForPlatform.map((t) => t.id) : undefined
                const scopeLabel =
                  selectedForPlatform.length === 1
                    ? `将扫：${selectedForPlatform[0].name}`
                    : selectedForPlatform.length > 1
                    ? `将扫 ${selectedForPlatform.length} 个已选方向`
                    : allForPlatform.length > 0
                    ? `未勾选该平台方向（共 ${allForPlatform.length} 个可用）`
                    : '尚未绑定该平台方向'
                return (
                  <div
                    key={p.code}
                    className={`rounded-xl border p-3.5 flex flex-col justify-between gap-3 transition-colors ${
                      ready
                        ? 'border-[#00BEBD]/35 bg-[#00BEBD]/[0.035]'
                        : 'border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.02] opacity-80'
                    }`}
                  >
                    <div className="space-y-1.5">
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-2 min-w-0">
                          <PlatformBrandLogo platform={p.code} className="h-5 w-5 rounded-[4px] shrink-0" />
                          <span className="text-xs font-semibold text-foreground truncate">{p.name}</span>
                        </div>
                        <span
                          className={`rounded-full px-1.5 py-0.5 text-[10px] font-medium shrink-0 ${
                            p.isLoggedIn
                              ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                              : p.savedSession
                              ? 'bg-[#00BEBD]/15 text-[#007a79] dark:text-[#2dd4bf]'
                              : 'bg-slate-200/75 dark:bg-white/10 text-muted-foreground'
                          }`}
                        >
                          {p.isLoggedIn ? '已在线' : p.savedSession ? '已存凭证' : '未登录'}
                        </span>
                      </div>
                      {ready && (
                        <div className="text-[11px] text-muted-foreground truncate" title={scopeLabel}>
                          {scopeLabel}
                        </div>
                      )}
                    </div>

                    <div className="space-y-1.5">
                      {ready ? (
                        <Button
                          type="button"
                          size="sm"
                          disabled={isBusy || !p.supportsQuickScan || allForPlatform.length === 0}
                          onClick={async () => {
                            setScanFailed(false)
                            const started = await onScanPlatform(p.code, scanTrackIds)
                            if (!started) setScanFailed(true)
                            else if (mode === 'modal') onClose()
                          }}
                          className="w-full h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white text-xs font-medium"
                        >
                          {isBusy ? (
                            <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                          ) : (
                            <Play className="mr-1.5 h-3 w-3 fill-current" />
                          )}
                          <span>
                            {p.isRunning
                              ? '采集中…'
                              : selectedForPlatform.length === 0 && allForPlatform.length > 0
                              ? `采全部 ${allForPlatform.length} 个方向`
                              : p.isLoggedIn
                              ? '立即快扫'
                              : '唤醒并快扫'}
                          </span>
                        </Button>
                      ) : (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          disabled={busyPlatform === p.code || !p.supportsLoginTrigger}
                          onClick={() => void onLoginPlatform(p.code)}
                          className="w-full h-8 rounded-lg text-xs"
                        >
                          去登录
                        </Button>
                      )}
                      <Link
                        href={p.href}
                        onClick={() => {
                          if (mode === 'modal') onClose()
                        }}
                        className="block text-center text-[11px] font-medium text-muted-foreground hover:text-teal-700 dark:hover:text-teal-300 transition-colors"
                      >
                        进入工作台 →
                      </Link>
                    </div>
                  </div>
                )
              })}
            </div>
          )}

          <div className="space-y-2 pt-3 border-t border-slate-100 dark:border-white/[0.07]">
            {confirmingCloseWithTask && hasPendingTask && (
              <div
                role="status"
                className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[#00BEBD]/35 bg-[#00BEBD]/[0.08] px-3 py-2 text-xs text-teal-950 dark:text-teal-100"
              >
                <div className="space-y-1">
                  {uploadingResume && (
                    <p>本地简历仍在上传整理中，建议稍等完成。若现在收起，稍后请到「简历中心」确认结果。</p>
                  )}
                  {hasServerTrackedTask && (
                    <p>在线简历同步或方向分析会继续运行，完成后可在总览顶部查看结果。</p>
                  )}
                </div>
                <div className="flex items-center gap-1.5 shrink-0">
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    onClick={() => setConfirmingCloseWithTask(false)}
                    className="h-7 rounded-full px-2.5 text-[11px]"
                  >
                    留在这里
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    onClick={() => {
                      setConfirmingCloseWithTask(false)
                      onClose()
                    }}
                    className="h-7 rounded-full bg-teal-600 hover:bg-teal-700 text-white px-3 text-[11px]"
                  >
                    收起向导
                  </Button>
                </div>
              </div>
            )}
            <div className="flex flex-wrap items-center justify-between gap-2">
              <Button type="button" size="sm" variant="ghost" onClick={() => setStep(4)} className="h-8 rounded-full text-xs">
                ← 上一步
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => {
                  if (hasPendingTask && !confirmingCloseWithTask) {
                    setConfirmingCloseWithTask(true)
                    return
                  }
                  setConfirmingCloseWithTask(false)
                  onClose()
                }}
                className="h-8 rounded-full px-3.5 text-xs"
              >
                {hasServerTrackedTask ? '完成并后台继续' : '完成并收起'}
              </Button>
            </div>
          </div>
        </div>
      )}
    </>
  )

  // ================= 形态 A：0 岗新用户专注首屏（大留白双栏，零空看板干扰） =================
  if (mode === 'focus') {
    return (
      <div className="mx-auto max-w-5xl rounded-2xl border border-[#00BEBD]/30 dark:border-teal-500/30 bg-white dark:bg-[#171d29] shadow-[0_4px_24px_rgba(0,132,131,0.08)] dark:shadow-[0_8px_28px_rgba(0,0,0,0.45)] overflow-hidden">
        <div className="grid grid-cols-1 md:grid-cols-12">
          {/* 左侧纵向步骤导览 */}
          <aside className="md:col-span-4 lg:col-span-3 border-b md:border-b-0 md:border-r border-slate-100 dark:border-white/[0.08] bg-gradient-to-b from-[#00BEBD]/[0.08] via-slate-50/50 to-white dark:from-teal-500/[0.08] dark:via-white/[0.015] dark:to-transparent p-5 flex flex-col justify-between gap-5">
            <div className="space-y-4">
              <div className="space-y-1.5">
                <div className="inline-flex items-center gap-2">
                  <div className="flex h-8 w-8 items-center justify-center rounded-xl bg-teal-600 text-white shadow-xs">
                    <Sparkles className="h-4 w-4" />
                  </div>
                  <div>
                    <h2 className="celadon-serif text-base font-bold text-foreground">欢迎来到择栖</h2>
                    <div className="text-[11px] text-muted-foreground">良禽择善木而栖 · 90 秒开跑</div>
                  </div>
                </div>
                <div className="space-y-1 pt-1">
                  <div className="flex items-center justify-between text-[11px] text-muted-foreground tabular-nums">
                    <span>冷启动进度</span>
                    <span className="font-semibold text-teal-700 dark:text-teal-300">{doneCount} / 4 就绪</span>
                  </div>
                  <div className="h-1.5 w-full rounded-full bg-slate-200/80 dark:bg-white/10 overflow-hidden">
                    <div
                      className="h-full rounded-full bg-teal-600 transition-all duration-300"
                      style={{ width: `${Math.max(12, Math.round((doneCount / 4) * 100))}%` }}
                    />
                  </div>
                </div>
              </div>

              <nav className="space-y-1.5" aria-label="冷启动步骤">
                {STEP_ITEMS.map((item) => {
                  const active = step === item.id
                  const done = stepDoneMap[item.id]
                  return (
                    <button
                      key={item.id}
                      type="button"
                      onClick={() => setStep(item.id)}
                      className={`w-full flex items-start gap-2.5 rounded-xl px-3 py-2.5 text-left transition-all cursor-pointer ${
                        active
                          ? 'bg-white dark:bg-white/[0.08] border border-[#00BEBD]/45 shadow-xs'
                          : 'border border-transparent hover:bg-white/70 dark:hover:bg-white/[0.04]'
                      }`}
                    >
                      <span
                        className={`mt-0.5 inline-flex h-5 w-5 items-center justify-center rounded-full text-[11px] font-bold shrink-0 ${
                          active
                            ? 'bg-teal-600 text-white'
                            : done
                            ? 'bg-emerald-500/18 text-emerald-700 dark:text-emerald-300'
                            : 'bg-slate-200/80 dark:bg-white/10 text-muted-foreground'
                        }`}
                      >
                        {done && !active ? <Check className="h-3 w-3 stroke-[2.8]" /> : item.id}
                      </span>
                      <div className="min-w-0">
                        <div className={`text-xs font-semibold ${active ? 'text-foreground' : 'text-foreground/80'}`}>
                          {item.title}
                        </div>
                        <div className="text-[11px] text-muted-foreground truncate mt-0.5">{item.desc}</div>
                      </div>
                    </button>
                  )
                })}
              </nav>
            </div>

            <button
              type="button"
              onClick={onClose}
              className="text-left text-[11.5px] font-medium text-muted-foreground hover:text-foreground transition-colors cursor-pointer"
            >
              跳过向导，先查看总览看板 →
            </button>
          </aside>

          {/* 右侧单步专注工作区 */}
          <div className="md:col-span-8 lg:col-span-9 p-6">{stepContent}</div>
        </div>
      </div>
    )
  }

  // ================= 形态 B：已有岗位老用户居中弹框（不挤占下方看板） =================
  if (typeof document === 'undefined') return null
  return createPortal(
    <div
      className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-label="择栖快速上手向导"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose()
      }}
    >
      <div
        className="w-full max-w-4xl max-h-[88vh] flex flex-col rounded-2xl border border-[#00BEBD]/35 dark:border-white/[0.14] bg-white dark:bg-[#171d29] shadow-2xl overflow-hidden animate-in zoom-in-95 duration-150"
        onClick={(e) => e.stopPropagation()}
      >
        {/* 弹框头部 */}
        <div className="flex items-center justify-between gap-3 border-b border-slate-100 dark:border-white/[0.08] bg-gradient-to-r from-[#00BEBD]/[0.06] via-transparent to-transparent px-5 py-3 shrink-0">
          <div className="flex items-center gap-2.5 min-w-0">
            <div className="flex h-7 w-7 items-center justify-center rounded-lg bg-teal-600 text-white shrink-0">
              <Sparkles className="h-3.5 w-3.5" />
            </div>
            <div className="flex items-center gap-2 min-w-0">
              <h2 className="text-sm font-bold text-foreground">择栖上手向导</h2>
              <span className="rounded-full bg-[#00BEBD]/14 text-[#007a79] dark:text-[#2dd4bf] px-2 py-0.5 text-[10.5px] font-medium tabular-nums">
                {doneCount}/4
              </span>
            </div>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="关闭向导"
            className="inline-flex h-7 w-7 items-center justify-center rounded-full border border-slate-200 dark:border-white/15 bg-white/80 dark:bg-white/5 text-muted-foreground hover:text-foreground transition-colors cursor-pointer shrink-0"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>

        {/* 5 步横向进度条 */}
        <div className="flex flex-wrap items-center gap-1.5 px-5 py-2.5 border-b border-slate-100 dark:border-white/[0.07] bg-slate-50/60 dark:bg-white/[0.02] shrink-0">
          {STEP_ITEMS.map((item, idx) => {
            const active = step === item.id
            const done = stepDoneMap[item.id]
            return (
              <div key={item.id} className="inline-flex items-center gap-1.5">
                <button
                  type="button"
                  onClick={() => setStep(item.id)}
                  className={`inline-flex items-center gap-1.5 rounded-full px-3 py-1 text-xs font-medium border transition-all cursor-pointer ${
                    active
                      ? 'border-teal-600 bg-teal-600 text-white shadow-xs'
                      : done
                      ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200 hover:border-emerald-500/60'
                      : 'border-slate-200 dark:border-white/12 bg-white dark:bg-white/[0.04] text-muted-foreground hover:text-foreground hover:border-teal-400/50'
                  }`}
                >
                  {done && !active ? (
                    <Check className="h-3 w-3 stroke-[2.8]" />
                  ) : (
                    <span
                      className={`inline-flex h-4 w-4 items-center justify-center rounded-full text-[10px] font-bold ${
                        active ? 'bg-white/20 text-white' : 'bg-slate-100 dark:bg-white/10 text-muted-foreground'
                      }`}
                    >
                      {item.id}
                    </span>
                  )}
                  <span>{item.title}</span>
                </button>
                {idx < STEP_ITEMS.length - 1 && (
                  <ArrowRight className="h-3 w-3 text-slate-300 dark:text-slate-600 hidden sm:inline shrink-0" />
                )}
              </div>
            )
          })}
        </div>

        {/* 可滚动主体 */}
        <div className="overflow-y-auto p-5">{stepContent}</div>
      </div>
    </div>,
    document.body
  )
}
