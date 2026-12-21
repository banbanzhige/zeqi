'use client'

import { useEffect, useLayoutEffect, useMemo, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react'
import { createPortal } from 'react-dom'
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  ChevronDown,
  Columns2,
  Copy,
  ExternalLink,
  Eye,
  FileEdit,
  FileImage,
  FilePlus2,
  FileText,
  FolderOpen,
  Image as ImageIcon,
  Loader2,
  Pencil,
  Plus,
  Printer,
  RefreshCw,
  Save,
  ShieldCheck,
  Sparkles,
  Star,
  Tag,
  Trash2,
  Upload,
  Wand2,
  X,
} from 'lucide-react'
import {
  FloatingTabBar,
  FloatingTopBar,
  FLOATING_SECONDARY_BTN_CLASS,
  floatingTabButtonClass,
} from '@/app/components/FloatingTopBar'
import { ResumeCenterBrandIcon } from '@/app/components/PageBrandIcons'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import ResumeSanitizePreviewModal, {
  type ResumeSanitizePreviewData,
  type ResumeSanitizePreviewOutcome,
} from '@/app/components/ResumeSanitizePreviewModal'
import { formatPlatformShort } from '@/app/preferences/components/job-track-types'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Switch } from '@/components/ui/switch'
import { Textarea } from '@/components/ui/textarea'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { API_BASE } from '@/lib/api'
import { isImeSafeEnter } from '@/lib/utils'
import { printTailoredResumeMarkdown } from '@/app/boss/analysis/tailored-resume-print'
import ResumeParseReviewModal, {
  AppliedResumeChanges,
  CurrentProfileSnapshot,
} from '@/app/preferences/components/ResumeParseReviewModal'
import {
  DuplicateResumeHint,
  ParsedResumeDraft,
  ResumeReviewPayload,
  ResumeSummary,
  ResumeTailorWorkbenchResult,
  SanitizeSummary,
  formatParseModeLabel,
  formatResumeFileSize,
} from '@/app/preferences/components/resume-types'
import OnlineResumeToolsCard from './components/OnlineResumeToolsCard'
import ResumeMarkdownPreview from './components/ResumeMarkdownPreview'
import ResumeProfileEditor, { ProfileSavePayload } from './components/ResumeProfileEditor'
import ResumeTrackBindingRow from './components/ResumeTrackBindingRow'
import TailorAdviceBoard from './components/TailorAdviceBoard'
import TailorAdviceModal from './components/TailorAdviceModal'
import TailoredResumeSidebar from './components/TailoredResumeSidebar'
import type { JobTrack } from '@/app/preferences/components/job-track-types'

const ACCEPTED_ALL = '.pdf,.docx,.md,.txt,.png,.jpg,.jpeg,.gif'

type TopTab = 'masters' | 'tailored'
type DetailSubTab = 'profile' | 'editor' | 'assets'
type EditorViewMode = 'split' | 'edit' | 'preview'

type ResumeDetailState = {
  resume: ResumeSummary
  draft: ParsedResumeDraft
  sanitizedText: string
  summaryText: string
  sanitizeSummary: SanitizeSummary
  warnings: string[]
  tailorReport: ResumeTailorWorkbenchResult | null
}

const PLATFORM_LABELS: Record<string, string> = {
  boss: 'Boss直聘',
  liepin: '猎聘',
  zhilian: '智联',
  '51job': '51job',
  job51: '51job',
  soe: '央国企招聘',
  wpin: '外聘网',
  gxrc: '广西人才网',
  custom: '外部 JD',
}

export default function ResumesCenterPage() {
  const fileInputRef = useRef<HTMLInputElement>(null)
  const imageInputRef = useRef<HTMLInputElement>(null)

  const [loading, setLoading] = useState(true)
  const [resumes, setResumes] = useState<ResumeSummary[]>([])
  const [activeResumeId, setActiveResumeId] = useState<number | null>(null)

  // 顶层双 Tab：简历原版（母版库） vs AI 岗位优化建议
  const [topTab, setTopTab] = useState<TopTab>('masters')
  const [selectedMasterId, setSelectedMasterId] = useState<number | null>(null)
  const [selectedTailoredId, setSelectedTailoredId] = useState<number | null>(null)
  const [adviceModalOpen, setAdviceModalOpen] = useState(false)
  const [regeneratingAdvice, setRegeneratingAdvice] = useState(false)
  const [pendingSuggestion, setPendingSuggestion] = useState<ResumeTailorWorkbenchResult | null>(null)
  const [tailorSourceMasterId, setTailorSourceMasterId] = useState<number | null>(null)

  const [aiConfigured, setAiConfigured] = useState(false)
  const [useAi, setUseAi] = useState(true)
  const [resumeSyncSupportedPlatforms, setResumeSyncSupportedPlatforms] = useState<string[]>([
    'boss',
    'zhilian',
    'liepin',
    'job51',
    'wpin',
    'gxrc',
  ])
  const [syncMenuOpen, setSyncMenuOpen] = useState(false)
  const [syncReview, setSyncReview] = useState<{
    platform: string
    token: string
    previous: string
    incoming: string
  } | null>(null)
  const syncInFlight = useRef(false)
  const syncMenuRef = useRef<HTMLDivElement | null>(null)
  const syncMenuTriggerRef = useRef<HTMLButtonElement | null>(null)

  useEffect(() => {
    if (!syncMenuOpen) return
    const source = topTab === 'masters' ? resumes.find((r) => r.id === selectedMasterId)?.platformSyncSource : null
    const options = Array.from(syncMenuRef.current?.querySelectorAll<HTMLButtonElement>('[role="menuitem"]:not(:disabled)') ?? [])
    const preferred = source ? options.find((option) => option.dataset.platform === source) : undefined
    // 没有同源选项时保留在按钮上，让用户主动选择。
    if (preferred) preferred.focus()
    else syncMenuTriggerRef.current?.focus()
    const handleOutside = (event: MouseEvent) => {
      if (syncMenuRef.current && !syncMenuRef.current.contains(event.target as Node)) {
        setSyncMenuOpen(false)
      }
    }
    document.addEventListener('mousedown', handleOutside)
    return () => {
      document.removeEventListener('mousedown', handleOutside)
    }
  }, [syncMenuOpen, selectedMasterId, resumes, topTab])

  const handleSyncMenuKeyDown = (event: ReactKeyboardEvent<HTMLDivElement>) => {
    if (!syncMenuOpen) {
      if (event.key === 'ArrowDown') {
        event.preventDefault()
        setSyncMenuOpen(true)
      }
      return
    }
    if (event.key === 'Escape') {
      event.preventDefault()
      event.stopPropagation()
      setSyncMenuOpen(false)
      syncMenuTriggerRef.current?.focus()
      return
    }
    if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) return
    const items = Array.from(event.currentTarget.querySelectorAll<HTMLButtonElement>('[role="menuitem"]:not(:disabled)'))
    if (items.length === 0) return
    event.preventDefault()
    const current = items.indexOf(document.activeElement as HTMLButtonElement)
    const next = (() => {
      switch (event.key) {
        case 'Home': return 0
        case 'End': return items.length - 1
        case 'ArrowDown': return (current + 1) % items.length
        default: return current <= 0 ? items.length - 1 : current - 1
      }
    })()
    items[next]?.focus()
  }

  const [loadedDetail, setDetail] = useState<ResumeDetailState | null>(null)
  const detailRequest = useRef(0)
  const inspectIdRef = useRef<number | null>(null)
  const [loadingDetail, setLoadingDetail] = useState(false)
  const [detailSubTab, setDetailSubTab] = useState<DetailSubTab>('profile')

  // 从岗位详情页 / AI 参谋带入的 URL 跳转意图
  const [urlJobIntent, setUrlJobIntent] = useState<{
    platform?: string | null
    jobId?: number | null
    trackId?: number | null
  }>({})

  const [dragging, setDragging] = useState(false)
  const [busyStage, setBusyStage] = useState<string | null>(null)
  const [imageBusy, setImageBusy] = useState(false)
  const [imageVersion, setImageVersion] = useState(() => Date.now())
  const [zoomImageOpen, setZoomImageOpen] = useState(false)

  // 标题 / 标签 / 正文 / 定制版开场白编辑状态
  const [editingTitle, setEditingTitle] = useState(false)
  const [titleDraft, setTitleDraft] = useState('')
  const [tagInput, setTagInput] = useState('')
  const [savingContent, setSavingContent] = useState(false)
  const [markdownDraft, setMarkdownDraft] = useState('')
  const [tailoredGreetingDraft, setTailoredGreetingDraft] = useState('')
  const [editorMode, setEditorMode] = useState<EditorViewMode>('split')

  // 新建空白简历弹窗
  const [createModalOpen, setCreateModalOpen] = useState(false)
  const [newBlankTitle, setNewBlankTitle] = useState('')
  const [creatingBlank, setCreatingBlank] = useState(false)

  const [deleteResumeTarget, setDeleteResumeTarget] = useState<ResumeSummary | null>(null)
  const [deletingResume, setDeletingResume] = useState(false)
  const [reparseDialogOpen, setReparseDialogOpen] = useState(false)
  const [deleteImageDialogOpen, setDeleteImageDialogOpen] = useState(false)
  const [copiedKey, setCopiedKey] = useState<string | null>(null)

  // 多方向求职岗位列表（用于真实双向绑定母版与多方向回填）
  const [tracks, setTracks] = useState<JobTrack[]>([])
  const [busyTrackBindId, setBusyTrackBindId] = useState<number | null>(null)

  // 回填到求职意向 Diff 弹窗（支持切换目标求职方向）
  const [profileSnapshot, setProfileSnapshot] = useState<CurrentProfileSnapshot | null>(null)
  const [fullProfileRaw, setFullProfileRaw] = useState<Record<string, unknown> | null>(null)
  const [reviewTargetTrackId, setReviewTargetTrackId] = useState<number | null>(null)
  const [reviewTargetLoadedTrackId, setReviewTargetLoadedTrackId] = useState<number | null>(null)
  const reviewTargetLoadedTrackIdRef = useRef<number | null>(null)
  const [reviewTargetProfileRaw, setReviewTargetProfileRaw] = useState<Record<string, unknown> | null>(null)
  const [reviewTargetSnapshot, setReviewTargetSnapshot] = useState<CurrentProfileSnapshot | null>(null)
  const [reviewTargetLoadError, setReviewTargetLoadError] = useState<string | null>(null)
  const [loadingReviewTrack, setLoadingReviewTrack] = useState(false)
  const reviewTrackReqRef = useRef(0)
  const [reviewPayload, setReviewPayload] = useState<ResumeReviewPayload | null>(null)
  const [savingProfile, setSavingProfile] = useState(false)

  const [notice, setNotice] = useState<{
    type: 'success' | 'error' | 'warning' | 'info'
    text: string
    retryForceFile?: File | null
    duplicateHint?: DuplicateResumeHint | null
  } | null>(null)

  const masterResumes = useMemo(
    () => resumes.filter((r) => (r.resumeKind || 'MASTER') !== 'TAILORED'),
    [resumes]
  )
  const tailoredResumes = useMemo(
    () => resumes.filter((r) => r.resumeKind === 'TAILORED'),
    [resumes]
  )

  const [sanitizePreview, setSanitizePreview] = useState<ResumeSanitizePreviewData | null>(null)

  const masterById = useMemo(() => {
    const map = new Map<number, ResumeSummary>()
    for (const m of masterResumes) map.set(m.id, m)
    return map
  }, [masterResumes])

  // 当前需要加载详情的简历 ID
  const activeInspectId = useMemo(() => {
    return topTab === 'masters' ? selectedMasterId : selectedTailoredId
  }, [topTab, selectedMasterId, selectedTailoredId])
  const detail = loadedDetail?.resume.id === activeInspectId ? loadedDetail : null
  useLayoutEffect(() => {
    inspectIdRef.current = activeInspectId
    detailRequest.current++
    return () => {
      inspectIdRef.current = null
      detailRequest.current++
    }
  }, [activeInspectId])

  const tailorSourceMaster = useMemo(() => {
    if (tailorSourceMasterId && masterById.has(tailorSourceMasterId)) {
      return masterById.get(tailorSourceMasterId)!
    }
    if (selectedMasterId && masterById.has(selectedMasterId)) {
      return masterById.get(selectedMasterId)!
    }
    return masterResumes.find((r) => r.active || r.id === activeResumeId) ?? masterResumes[0] ?? null
  }, [tailorSourceMasterId, selectedMasterId, masterById, masterResumes, activeResumeId])

  const buildProfileSnapshot = (p: Record<string, unknown>): CurrentProfileSnapshot => ({
    userDegree: String(p.userDegree || ''),
    targetLevels: Array.isArray(p.targetLevels) ? (p.targetLevels as string[]) : [],
    targetRoles: Array.isArray(p.targetRoles) ? (p.targetRoles as string[]) : [],
    coreSkills: Array.isArray(p.coreSkills) ? (p.coreSkills as string[]) : [],
    bonusSkills: Array.isArray(p.bonusSkills) ? (p.bonusSkills as string[]) : [],
    homeCity: String(p.homeCity || ''),
    resumeText: String(p.resumeText || ''),
    greetingIntroduce: String(p.greetingIntroduce || ''),
  })

  const loadList = async (opts?: {
    selectMasterId?: number | null
    selectTailoredId?: number | null
    urlResumeId?: number | null
    urlTab?: string | null
    urlTrackId?: number | null
    hasUrlJobIntent?: boolean
  }) => {
    try {
      setLoading(true)
      const [resList, resProfile, resTracks] = await Promise.allSettled([
        fetch(`${API_BASE}/api/resumes`).then((r) => r.json()),
        fetch(`${API_BASE}/api/scoring/profile`).then((r) => r.json()),
        fetch(`${API_BASE}/api/tracks`).then((r) => r.json()),
      ])

      const loadedTracks: JobTrack[] =
        resTracks.status === 'fulfilled' && resTracks.value?.success && Array.isArray(resTracks.value.tracks)
          ? (resTracks.value.tracks as JobTrack[])
          : []
      if (resTracks.status === 'fulfilled' && resTracks.value?.success && Array.isArray(resTracks.value.tracks)) {
        setTracks(loadedTracks)
      }

      if (resProfile.status === 'fulfilled' && resProfile.value?.success && resProfile.value.profile) {
        const p = resProfile.value.profile as Record<string, unknown>
        setFullProfileRaw(p)
        setProfileSnapshot(buildProfileSnapshot(p))
      }

      if (resList.status === 'fulfilled' && resList.value?.success) {
        const list: ResumeSummary[] = Array.isArray(resList.value.resumes) ? resList.value.resumes : []
        const actId: number | null = resList.value.activeResumeId ?? null
        setResumes(list)
        setActiveResumeId(actId)
        setAiConfigured(Boolean(resList.value.aiConfigured))
        if (Array.isArray(resList.value.resumeSyncSupportedPlatforms)) {
          setResumeSyncSupportedPlatforms(resList.value.resumeSyncSupportedPlatforms)
        }

        const masters = list.filter((r) => (r.resumeKind || 'MASTER') !== 'TAILORED')
        const tailoreds = list.filter((r) => r.resumeKind === 'TAILORED')

        // 优先处理 URL 显式指定的 resumeId / tab 路由
        if (opts?.urlResumeId) {
          const hit = list.find((r) => r.id === opts.urlResumeId)
          if (hit) {
            if (hit.resumeKind === 'TAILORED') {
              setTopTab('tailored')
              setSelectedTailoredId(hit.id)
              setAdviceModalOpen(false)
            } else {
              setTopTab('masters')
              setSelectedMasterId(hit.id)
              setTailorSourceMasterId(hit.id)
              if (opts.urlTab === 'editor' || opts.urlTab === 'assets' || opts.urlTab === 'profile') {
                setDetailSubTab(opts.urlTab)
              }
            }
          }
        } else if (opts?.hasUrlJobIntent || opts?.urlTab === 'tailor' || opts?.urlTab === 'tailored') {
          setTopTab('tailored')
          setAdviceModalOpen(true)
          if (opts?.urlTrackId) {
            const boundTrack = loadedTracks.find((t) => t.id === opts.urlTrackId)
            if (boundTrack?.resumeId && masters.some((m) => m.id === boundTrack.resumeId)) {
              setTailorSourceMasterId(boundTrack.resumeId)
            }
          }
        }

        // 稳妥计算选中的母版与定制版 ID
        setSelectedMasterId((prev) => {
          if (opts?.selectMasterId && masters.some((r) => r.id === opts.selectMasterId)) {
            return opts.selectMasterId
          }
          if (opts?.urlResumeId && masters.some((r) => r.id === opts.urlResumeId)) {
            return opts.urlResumeId
          }
          if (prev && masters.some((r) => r.id === prev)) return prev
          const activeMaster = masters.find((r) => r.active || r.id === actId)
          return activeMaster?.id ?? masters[0]?.id ?? null
        })

        setSelectedTailoredId((prev) => {
          if (opts?.selectTailoredId && tailoreds.some((r) => r.id === opts.selectTailoredId)) {
            return opts.selectTailoredId
          }
          if (opts?.urlResumeId && tailoreds.some((r) => r.id === opts.urlResumeId)) {
            return opts.urlResumeId
          }
          if (prev && tailoreds.some((r) => r.id === prev)) return prev
          return tailoreds[0]?.id ?? null
        })

        if (typeof resList.value.syncedFromAdvisor === 'number' && resList.value.syncedFromAdvisor > 0) {
          setNotice({
            type: 'info',
            text: `已自动同步 ${resList.value.syncedFromAdvisor} 份来自「AI 参谋 → AI 简历优化」的历史优化方案至本库。`,
          })
        }
      }
    } catch {
      setNotice({ type: 'error', text: '无法加载简历档案列表，请确认后端服务运行正常。' })
    } finally {
      setLoading(false)
    }
  }

  const loadDetail = async (id: number) => {
    if (inspectIdRef.current !== id) return
    const request = ++detailRequest.current
    const isCurrent = () => request === detailRequest.current && inspectIdRef.current === id
    setLoadingDetail(true)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${id}`)
      const data = await res.json().catch(() => ({}))
      if (!isCurrent()) return
      if (!res.ok || !data.success || data.resume?.id !== id) {
        setNotice({ type: 'error', text: data.message || '读取简历详情失败' })
        return
      }
      const d: ResumeDetailState = {
        resume: data.resume,
        draft: data.draft || {
          userDegree: '',
          suggestedTargetLevels: [],
          suggestedTargetRoles: [],
          coreSkills: [],
          bonusSkills: [],
          homeCity: '',
          summaryText: '',
          structuredMarkdown: data.sanitizedText || '',
          projects: [],
        },
        sanitizedText: data.sanitizedText || '',
        summaryText: data.summaryText ?? data.resume.summaryText ?? data.tailorReport?.tailoredGreeting ?? '',
        sanitizeSummary: data.sanitizeSummary || {
          totalMasked: data.resume.maskedCount || 0,
          phoneCount: 0,
          emailCount: 0,
          idCardCount: 0,
          messagingCount: 0,
          addressCount: 0,
          personalInfoCount: 0,
        },
        warnings: Array.isArray(data.warnings) ? data.warnings : [],
        tailorReport: data.tailorReport ?? null,
      }
      setDetail(d)
      setTitleDraft(d.resume.title || '')
      setMarkdownDraft(d.draft.structuredMarkdown ?? d.sanitizedText ?? '')
      setTailoredGreetingDraft(d.summaryText || '')
      setEditingTitle(false)
    } catch {
      if (isCurrent()) setNotice({ type: 'error', text: '读取简历详情失败，请重试。' })
    } finally {
      if (isCurrent()) setLoadingDetail(false)
    }
  }

  useEffect(() => {
    let urlResumeId: number | null = null
    let urlTab: string | null = null
    let urlTrackId: number | null = null
    let hasUrlJobIntent = false
    if (typeof window !== 'undefined') {
      const params = new URLSearchParams(window.location.search)
      urlTab = params.get('tab')
      const jobIdRaw = params.get('jobId')
      const platformRaw = params.get('platform')
      const trackIdRaw = params.get('trackId')
      if (trackIdRaw && !Number.isNaN(Number(trackIdRaw)) && Number(trackIdRaw) > 0) {
        urlTrackId = Number(trackIdRaw)
      }
      if (jobIdRaw && !Number.isNaN(Number(jobIdRaw)) && Number(jobIdRaw) > 0) {
        setUrlJobIntent({ platform: platformRaw || 'boss', jobId: Number(jobIdRaw), trackId: urlTrackId })
        hasUrlJobIntent = true
      }
      const ridRaw = params.get('resumeId')
      if (ridRaw && !Number.isNaN(Number(ridRaw)) && Number(ridRaw) > 0) {
        urlResumeId = Number(ridRaw)
      }
    }
    void loadList({ urlResumeId, urlTab, urlTrackId, hasUrlJobIntent })
    const reviewPlatformRaw = new URLSearchParams(window.location.search).get('review')?.trim().toLowerCase() ?? ''
    const validReviewPlatforms = new Set(['boss', 'zhilian', 'liepin', 'job51', 'wpin', 'gxrc'])
    if (validReviewPlatforms.has(reviewPlatformRaw)) {
      const controller = new AbortController()
      void fetch(`${API_BASE}/api/resumes/sync-platform/${reviewPlatformRaw}/review`, { cache: 'no-store', signal: controller.signal })
        .then((res) => res.json())
        .then((data) => {
          if (controller.signal.aborted) return
          if (data.status !== 'REVIEW_REQUIRED' || data.platform !== reviewPlatformRaw || !data.reviewToken || !data.sanitizedText) {
            setNotice({ type: 'warning', text: data.message || `核对内容已过期，请重新同步${formatPlatformShort(reviewPlatformRaw)}简历` })
            return
          }
          setUseAi(data.useAi === true)
          setSyncReview({ platform: reviewPlatformRaw, token: data.reviewToken, previous: data.previousText ?? '', incoming: data.sanitizedText })
        })
        .catch(() => {
          if (!controller.signal.aborted) setNotice({ type: 'warning', text: '暂时无法读取待核对的简历，请重新同步' })
        })
      return () => controller.abort()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  useEffect(() => {
    setReparseDialogOpen(false)
    setDeleteImageDialogOpen(false)
    if (activeInspectId != null) {
      void loadDetail(activeInspectId)
    } else {
      setDetail(null)
      setLoadingDetail(false)
    }
  }, [activeInspectId])

  useEffect(() => {
    if (!createModalOpen && !zoomImageOpen) return
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return
      if (zoomImageOpen) {
        event.preventDefault()
        setZoomImageOpen(false)
      } else if (createModalOpen && !creatingBlank) {
        event.preventDefault()
        setCreateModalOpen(false)
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [createModalOpen, creatingBlank, zoomImageOpen])

  const selectedResume = useMemo(
    () =>
      activeInspectId != null
        ? detail?.resume?.id === activeInspectId
          ? detail.resume
          : resumes.find((r) => r.id === activeInspectId) ?? null
        : null,
    [activeInspectId, detail, resumes]
  )

  const handleUploadFile = async (file: File, forceDuplicate = false) => {
    if (!file) return
    if (file.size === 0) {
      setNotice({ type: 'error', text: '所选文件为空，请重新选择有效简历。' })
      return
    }
    if (file.size > 10 * 1024 * 1024) {
      setNotice({ type: 'error', text: '文件大小不能超过 10MB。' })
      return
    }
    const lower = file.name.toLowerCase()
    const isImage = /\.(png|jpe?g|gif)$/.test(lower)
    if (!isImage && !/\.(pdf|docx|md|txt)$/.test(lower)) {
      setNotice({
        type: 'error',
        text: '暂支持 .pdf / .docx / .md / .txt 文档简历，或 .png / .jpg / .gif 纯图片简历。',
      })
      return
    }

    const wantsAiPreview = !isImage && useAi && aiConfigured
    setNotice(null)
    setBusyStage(
      isImage
        ? '校验图片并归档为纯图简历原版...'
        : wantsAiPreview
        ? '提取正文 → 本地隐私脱敏（完成后供你核对再发给 AI）...'
        : '提取正文 → 本地隐私脱敏 → 本机规则识别中...'
    )
    try {
      const formData = new FormData()
      formData.append('file', file)
      formData.append('useAi', 'false')
      formData.append('forceDuplicate', String(forceDuplicate))

      const res = await fetch(`${API_BASE}/api/resumes/upload`, {
        method: 'POST',
        body: formData,
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || `上传失败（HTTP ${res.status}）` })
        return
      }
      const uploaded: ResumeSummary = data.resume
      setImageVersion(Date.now())
      setTopTab('masters')
      await loadList({ selectMasterId: uploaded.id })
      await loadDetail(uploaded.id)
      setDetailSubTab(isImage ? 'assets' : 'profile')

      const serverAiConfigured = typeof data.aiConfigured === 'boolean' ? data.aiConfigured : aiConfigured
      setAiConfigured(serverAiConfigured)
      const sanitizedText = typeof data.sanitizedText === 'string' ? data.sanitizedText : ''
      const extractionStatus = typeof data.extractionStatus === 'string' ? data.extractionStatus : ''
      const canOpenAiPreview =
        !isImage && useAi && serverAiConfigured &&
        !data.reusedExisting &&
        extractionStatus !== 'SCANNED_IMAGE_ONLY' &&
        sanitizedText.trim().length >= 10

      if (data.reusedExisting) {
        setNotice({
          type: 'warning',
          text: data.message || '检测到相同简历，已切换到该档案。',
          retryForceFile: file,
          duplicateHint: data.duplicateOf || null,
        })
      } else if (canOpenAiPreview) {
        setSanitizePreview({
          resumeId: uploaded.id,
          expectedUpdatedAt: uploaded.updatedAt,
          title: uploaded.title || file.name,
          fileName: uploaded.fileName || file.name,
          sanitizedText,
          maskedCount: Number(data.sanitizeSummary?.totalMasked ?? uploaded.maskedCount ?? 0),
          warnings: Array.isArray(data.warnings) ? (data.warnings as string[]) : [],
          allowAiParse: true,
        })
        setNotice({
          type: 'success',
          text: '已在本机提取并脱敏保存，请在弹窗中核对正文后再确认是否交给 AI 整理。',
        })
      } else {
        setNotice({
          type: 'success',
          text: data.message || '已保存简历原版，可随时编辑。',
        })
      }
    } catch {
      setNotice({ type: 'error', text: '网络异常，无法连接后端简历服务。' })
    } finally {
      setBusyStage(null)
      if (fileInputRef.current) fileInputRef.current.value = ''
    }
  }

  const handleSyncPlatformResume = async (platform: string, reviewToken?: string) => {
    if (busyStage || syncInFlight.current || !resumeSyncSupportedPlatforms.includes(platform)) return
    syncInFlight.current = true
    setSyncReview(null)
    setBusyStage(`正在从 ${formatPlatformShort(platform)} 只读同步在线简历并脱敏解析...`)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/sync-platform/${platform}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ useAi, reviewToken }),
      })
      const data = await res.json().catch(() => ({}))
      const mismatch = (data.platform && data.platform !== platform) ||
        (data.task?.platform && data.task.platform !== platform) ||
        (data.success && (data.platform !== platform || data.resume?.platformSyncSource !== platform))
      if (mismatch) {
        setNotice({ type: 'warning', text: '返回的简历来源与所选平台不符，已保留当前页面，请刷新后重试。' })
        return
      }
      if (res.ok && data.status === 'REVIEW_REQUIRED' && data.reviewToken && data.sanitizedText) {
        setSyncReview({ platform, token: data.reviewToken, previous: data.previousText ?? '', incoming: data.sanitizedText })
        return
      }
      if (!res.ok || !data.success || !data.resume) {
        setNotice({
          type: 'warning',
          text: data.message ? formatPlatformShort(platform) + '同步失败，' + data.message : `未能同步 ${formatPlatformShort(platform)} 在线简历，请确认已登录或直接导入本地 PDF/Word`,
        })
        return
      }
      const synced: ResumeSummary = data.resume
      setTopTab('masters')
      await loadList({ selectMasterId: synced.id })
      await loadDetail(synced.id)
      setDetailSubTab('profile')
      const attachNote =
        Array.isArray(data.detectedAttachments) && data.detectedAttachments.length > 0
          ? `（检测到 ${data.detectedAttachments.length} 份平台附件。如需原版排版，可导入本地 PDF。）`
          : ''
      setNotice({
        type: 'success',
        text: `${data.message || '已同步平台在线简历'}${attachNote}`,
      })
    } catch {
      setNotice({ type: 'error', text: '同步平台在线简历失败，请检查后端连接' })
    } finally {
      syncInFlight.current = false
      setBusyStage(null)
    }
  }

  const handleCreateBlankResume = async () => {
    if (creatingBlank) return
    setCreatingBlank(true)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/blank`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          title: newBlankTitle.trim() || '我的简历模板',
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success || !data.resume) {
        setNotice({ type: 'error', text: data.message || '新建简历模板失败' })
        return
      }
      setCreateModalOpen(false)
      setNewBlankTitle('')
      setTopTab('masters')
      await loadList({ selectMasterId: data.resume.id })
      await loadDetail(data.resume.id)
      setDetailSubTab('editor')
      setNotice({ type: 'success', text: data.message || '已新建空白简历模板，可在右侧自由编辑正文或画像。' })
    } catch {
      setNotice({ type: 'error', text: '新建空白简历失败，请检查后端连接。' })
    } finally {
      setCreatingBlank(false)
    }
  }

  const handleDuplicateResume = async (target: ResumeSummary) => {
    setBusyStage('正在复制简历模板...')
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${target.id}/duplicate`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({}),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success || !data.resume) {
        setNotice({ type: 'error', text: data.message || '复制版本失败' })
        return
      }
      setImageVersion(Date.now())
      setTopTab('masters')
      await loadList({ selectMasterId: data.resume.id })
      await loadDetail(data.resume.id)
      setNotice({ type: 'success', text: '已复制为新版本' })
    } catch {
      setNotice({ type: 'error', text: '复制简历版本时发生网络异常' })
    } finally {
      setBusyStage(null)
    }
  }

  const handleActivate = async (id: number) => {
    setBusyStage('正在切换全局默认简历...')
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${id}/activate`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || '设为默认失败' })
        return
      }
      await loadList({ selectMasterId: id })
      if (activeInspectId === id) {
        await loadDetail(id)
      }
      setNotice({
        type: 'success',
        text: '已设置全局默认母版',
      })
    } catch {
      setNotice({ type: 'error', text: '网络异常，切换默认简历失败。' })
    } finally {
      setBusyStage(null)
    }
  }

  const handleSaveContent = async (
    payload: ProfileSavePayload & { title?: string; roleTags?: string[]; structuredMarkdown?: string },
    successMsg?: string
  ): Promise<boolean> => {
    if (!selectedResume || detail?.resume.id !== selectedResume.id || inspectIdRef.current !== selectedResume.id) return false
    const id = selectedResume.id
    setSavingContent(true)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${id}/content`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success || data.resume?.id !== id) {
        setNotice({ type: 'error', text: data.message || '保存失败' })
        return false
      }
      const updatedDetail: ResumeDetailState = {
        resume: data.resume,
        draft: data.draft || detail?.draft,
        sanitizedText: data.sanitizedText ?? detail?.sanitizedText ?? '',
        summaryText: data.summaryText ?? data.resume.summaryText ?? '',
        sanitizeSummary: data.sanitizeSummary ?? detail?.sanitizeSummary,
        warnings: Array.isArray(data.warnings) ? data.warnings : detail?.warnings ?? [],
        tailorReport: data.tailorReport ?? detail?.tailorReport ?? null,
      }
      setResumes((prev) => prev.map((r) => (r.id === data.resume.id ? data.resume : r)))
      if (inspectIdRef.current === id) {
        detailRequest.current++
        setLoadingDetail(false)
        setDetail(updatedDetail)
        if (payload.title !== undefined) {
          setTitleDraft(data.resume.title || '')
          setEditingTitle(false)
        }
        if (payload.structuredMarkdown !== undefined || payload.rebuildMarkdownFromDraft) {
          setMarkdownDraft(updatedDetail.draft?.structuredMarkdown ?? '')
        }
        if (payload.summaryText !== undefined || payload.draft?.summaryText !== undefined) {
          setTailoredGreetingDraft(updatedDetail.summaryText)
        }
      }
      setNotice({ type: 'success', text: successMsg || '已保存修改' })
      return true
    } catch {
      setNotice({ type: 'error', text: '保存修改时发生网络异常。' })
      return false
    } finally {
      setSavingContent(false)
    }
  }

  const handleSaveTitle = async () => {
    const trimmed = titleDraft.trim()
    if (!trimmed) {
      setEditingTitle(false)
      setTitleDraft(selectedResume?.title || '')
      return
    }
    await handleSaveContent({ title: trimmed }, '已重命名简历')
  }

  const handleAddRoleTag = async (raw?: string) => {
    if (!selectedResume) return
    const val = (raw ?? tagInput).trim()
    if (!val) return
    const existing = selectedResume.roleTags || []
    if (existing.some((t) => t.toLowerCase() === val.toLowerCase())) {
      setTagInput('')
      return
    }
    setTagInput('')
    await handleSaveContent({ roleTags: [...existing, val].slice(0, 8) }, '已添加备注标签')
  }

  const handleRemoveRoleTag = async (tag: string) => {
    if (!selectedResume) return
    const next = (selectedResume.roleTags || []).filter((t) => t !== tag)
    await handleSaveContent({ roleTags: next }, '已更新备注标签')
  }

  const handleReparse = async () => {
    if (!selectedResume) return
    setReparseDialogOpen(false)
    setBusyStage(
      useAi && aiConfigured
        ? '正在重新用 AI 结构化识别该简历...'
        : '正在用本机规则重新提取该简历...'
    )
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${selectedResume.id}/reparse`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ useAi }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || '重新识别失败' })
        return
      }
      await loadList()
      await loadDetail(selectedResume.id)
      setNotice({ type: 'success', text: data.message || '已完成重新识别。' })
    } catch {
      setNotice({ type: 'error', text: '重新识别请求失败。' })
    } finally {
      setBusyStage(null)
    }
  }

  const handleDelete = async (target: ResumeSummary) => {
    setDeletingResume(true)
    setBusyStage('正在删除简历版本...')
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${target.id}`, { method: 'DELETE' })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setDeleteResumeTarget(null)
        setNotice({ type: 'error', text: data.message || '删除失败' })
        return
      }
      setDeleteResumeTarget(null)
      if (target.resumeKind === 'TAILORED') {
        const remainingTailored = tailoredResumes.filter((r) => r.id !== target.id)
        const nextTailoredId = selectedTailoredId === target.id ? remainingTailored[0]?.id ?? null : selectedTailoredId
        await loadList({ selectTailoredId: nextTailoredId })
      } else {
        const remainingMasters = masterResumes.filter((r) => r.id !== target.id)
        const nextMasterId = selectedMasterId === target.id ? remainingMasters[0]?.id ?? null : selectedMasterId
        await loadList({ selectMasterId: nextMasterId })
      }
      setNotice({ type: 'info', text: data.message || '已删除简历版本及磁盘原件。' })
    } catch {
      setDeleteResumeTarget(null)
      setNotice({ type: 'error', text: '删除失败，请检查后端服务。' })
    } finally {
      setDeletingResume(false)
      setBusyStage(null)
    }
  }

  const handleBatchDelete = async (ids: number[]) => {
    if (!ids.length) return
    setBusyStage(`正在批量清理 ${ids.length} 份定制简历...`)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/batch-delete`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ ids }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || '批量清理失败' })
        return
      }
      const deletedSet = new Set<number>(Array.isArray(data.deletedIds) ? data.deletedIds : ids)
      const remainingTailored = tailoredResumes.filter((r) => !deletedSet.has(r.id))
      const nextTailoredId =
        selectedTailoredId && !deletedSet.has(selectedTailoredId)
          ? selectedTailoredId
          : remainingTailored[0]?.id ?? null
      await loadList({ selectTailoredId: nextTailoredId })
      setNotice({ type: 'info', text: data.message || `已批量清理 ${deletedSet.size} 份 AI 简历优化记录。` })
    } catch {
      setNotice({ type: 'error', text: '批量清理请求失败，请检查后端服务。' })
    } finally {
      setBusyStage(null)
    }
  }

  const handleRenderPdfImage = async () => {
    if (!selectedResume) return
    setImageBusy(true)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${selectedResume.id}/sync-boss-image`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ maxPages: 4 }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || 'PDF 渲染图片简历失败' })
        return
      }
      setImageVersion(Date.now())
      await loadList()
      await loadDetail(selectedResume.id)
      setNotice({ type: 'success', text: data.message || '已将 PDF 渲染为本版本专属图片简历。' })
    } catch {
      setNotice({ type: 'error', text: '网络异常，PDF 渲染图片简历失败。' })
    } finally {
      setImageBusy(false)
    }
  }

  const handleRenderMarkdownImage = async (overrideMarkdown?: string) => {
    if (!selectedResume || detail?.resume.id !== selectedResume.id) return
    setImageBusy(true)
    setNotice(null)
    try {
      const targetMd = (overrideMarkdown !== undefined ? overrideMarkdown : markdownDraft).trim()
      const currentSavedMd = (detail.draft.structuredMarkdown ?? detail.sanitizedText ?? '').trim()
      if (targetMd && targetMd !== currentSavedMd) {
        const saved = await fetch(`${API_BASE}/api/resumes/${selectedResume.id}/content`, {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ structuredMarkdown: targetMd }),
        })
        const savedData = await saved.json().catch(() => ({}))
        if (!saved.ok || !savedData.success) {
          setNotice({ type: 'error', text: savedData.message || '正文保存失败，已保留草稿' })
          return
        }
        if (inspectIdRef.current !== selectedResume.id) return
      }
      const res = await fetch(`${API_BASE}/api/resumes/${selectedResume.id}/render-markdown-image`, {
        method: 'POST',
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || '正文渲染图片简历失败' })
        return
      }
      setImageVersion(Date.now())
      await loadList()
      await loadDetail(selectedResume.id)
      setNotice({
        type: 'success',
        text: data.message || '已按当前简历正文生成最新 Boss 图片简历！',
      })
    } catch {
      setNotice({ type: 'error', text: '网络异常，正文渲染图片失败。' })
    } finally {
      setImageBusy(false)
    }
  }

  const handleUploadVersionImage = async (file: File) => {
    if (!selectedResume || !file) return
    if (file.size > 10 * 1024 * 1024) {
      setNotice({ type: 'error', text: '图片简历不能超过 10MB。' })
      return
    }
    setImageBusy(true)
    setNotice(null)
    try {
      const formData = new FormData()
      formData.append('file', file)
      const res = await fetch(`${API_BASE}/api/resumes/${selectedResume.id}/image`, {
        method: 'POST',
        body: formData,
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || '上传图片简历失败' })
        return
      }
      setImageVersion(Date.now())
      await loadList()
      await loadDetail(selectedResume.id)
      setNotice({ type: 'success', text: data.message || '已保存本版本专属图片简历。' })
    } catch {
      setNotice({ type: 'error', text: '上传图片简历失败，请重试。' })
    } finally {
      setImageBusy(false)
      if (imageInputRef.current) imageInputRef.current.value = ''
    }
  }

  const handleDeleteVersionImage = async () => {
    if (!selectedResume) return
    setImageBusy(true)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${selectedResume.id}/image`, { method: 'DELETE' })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || '移除图片简历失败' })
        return
      }
      setImageVersion(Date.now())
      await loadList()
      await loadDetail(selectedResume.id)
      setNotice({ type: 'info', text: '已移除该版本的配套图片简历。' })
    } catch {
      setNotice({ type: 'error', text: '移除图片简历失败。' })
    } finally {
      setImageBusy(false)
    }
  }

  const handleToggleTrackBinding = async (track: JobTrack, bind: boolean) => {
    if (!selectedResume || busyTrackBindId != null) return
    setBusyTrackBindId(track.id)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/${track.id}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(
          bind ? { resumeId: selectedResume.id } : { clearResume: true }
        ),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || '更新求职方向关联失败' })
        return
      }
      if (Array.isArray(data.tracks)) {
        setTracks(data.tracks as JobTrack[])
      } else if (data.track) {
        const updated = data.track as JobTrack
        setTracks((prev) => prev.map((t) => (t.id === updated.id ? updated : t)))
      }
      setNotice({
        type: 'success',
        text: bind
          ? `已将本母版关联至「${track.name}」，求职意向与各平台投递已实时同步。`
          : `已取消「${track.name}」与本母版的专属关联。`,
      })
    } catch {
      setNotice({ type: 'error', text: '更新求职方向关联失败，请检查后端连接。' })
    } finally {
      setBusyTrackBindId(null)
    }
  }

  const loadReviewTrackProfile = async (trackId: number) => {
    const reqId = ++reviewTrackReqRef.current
    setReviewTargetTrackId(trackId)
    setReviewTargetProfileRaw(null)
    setReviewTargetSnapshot(null)
    setReviewTargetLoadedTrackId(null)
    reviewTargetLoadedTrackIdRef.current = null
    setReviewTargetLoadError(null)
    setLoadingReviewTrack(true)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/${trackId}`)
      const data = await res.json().catch(() => ({}))
      if (reqId !== reviewTrackReqRef.current) return
      if (res.ok && data.success && data.profile) {
        const p = data.profile as Record<string, unknown>
        setReviewTargetProfileRaw(p)
        setReviewTargetSnapshot(buildProfileSnapshot(p))
        setReviewTargetLoadedTrackId(trackId)
        reviewTargetLoadedTrackIdRef.current = trackId
        setReviewTargetLoadError(null)
      } else {
        setReviewTargetLoadError(
          data.message || `加载该求职方向配置失败（HTTP ${res.status}），为防覆盖已暂停回填，请重试`
        )
      }
    } catch {
      if (reqId !== reviewTrackReqRef.current) return
      setReviewTargetLoadError('无法连接后端加载该求职方向配置，为防覆盖已暂停回填，请重试')
    } finally {
      if (reqId === reviewTrackReqRef.current) {
        setLoadingReviewTrack(false)
      }
    }
  }

  const handleOpenSyncProfileModal = () => {
    if (!detail) return
    const boundTrack = tracks.find((t) => t.resumeId === detail.resume.id)
    const fallbackTrack = tracks.find((t) => t.isDefault) ?? tracks[0] ?? null
    const initialTrack = boundTrack ?? fallbackTrack
    setReviewTargetLoadError(null)
    setReviewPayload({
      resume: detail.resume,
      draft: detail.draft,
      sanitizeSummary: detail.sanitizeSummary,
      warnings: detail.warnings,
      sanitizedText: detail.sanitizedText,
    })
    if (initialTrack) {
      setReviewTargetProfileRaw(null)
      setReviewTargetSnapshot(null)
      setReviewTargetLoadedTrackId(null)
      reviewTargetLoadedTrackIdRef.current = null
      void loadReviewTrackProfile(initialTrack.id)
    } else {
      setReviewTargetTrackId(null)
      setReviewTargetLoadedTrackId(null)
      reviewTargetLoadedTrackIdRef.current = null
      setReviewTargetProfileRaw(fullProfileRaw)
      setReviewTargetSnapshot(profileSnapshot)
    }
  }

  const handleApplyToProfile = async (changes: AppliedResumeChanges) => {
    const hasTracks = tracks.length > 0
    if (hasTracks) {
      if (
        reviewTargetTrackId == null ||
        loadingReviewTrack ||
        reviewTargetLoadError ||
        !reviewTargetProfileRaw ||
        reviewTargetLoadedTrackId !== reviewTargetTrackId ||
        reviewTargetLoadedTrackIdRef.current !== reviewTargetTrackId
      ) {
        setNotice({
          type: 'error',
          text: reviewTargetLoadError || '目标求职方向配置尚未加载完成，请先重试加载后再回填。',
        })
        return
      }
    }
    const targetRaw = hasTracks ? reviewTargetProfileRaw : fullProfileRaw
    if (!targetRaw) {
      setNotice({ type: 'error', text: '尚未加载求职意向配置，请稍后重试。' })
      return
    }
    setSavingProfile(true)
    try {
      const nextPayload = { ...targetRaw, ...changes }
      const targetTrack =
        reviewTargetTrackId != null
          ? tracks.find((t) => t.id === reviewTargetTrackId) ?? null
          : null

      let res: Response
      if (targetTrack) {
        res = await fetch(`${API_BASE}/api/tracks/${targetTrack.id}/profile`, {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ profile: nextPayload }),
        })
      } else {
        res = await fetch(`${API_BASE}/api/scoring/profile`, {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(nextPayload),
        })
      }

      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setNotice({ type: 'error', text: data.message || '同步回填到求职意向失败' })
        return
      }

      // 若所选方向尚未绑定本母版，顺手同步绑定该方向的 resumeId
      if (targetTrack && targetTrack.resumeId !== changes.activeResumeId) {
        await fetch(`${API_BASE}/api/tracks/${targetTrack.id}`, {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ resumeId: changes.activeResumeId }),
        }).catch(() => {})
      }

      setReviewPayload(null)
      await loadList({ selectMasterId: changes.activeResumeId })
      setNotice({
        type: 'success',
        text: targetTrack
          ? `已将勾选的简历字段回填至「${targetTrack.name}」并同步关联本母版，该方向岗位评分已即时刷新。`
          : data.message || '已将勾选的简历字段同步回填至「求职意向」，岗位评分已即时刷新。',
      })
    } catch {
      setNotice({ type: 'error', text: '保存求职意向失败，请检查后端连接。' })
    } finally {
      setSavingProfile(false)
    }
  }

  const handleCopy = async (key: string, text: string) => {
    try {
      await navigator.clipboard.writeText(text)
      setCopiedKey(key)
      setTimeout(() => setCopiedKey(null), 1600)
    } catch {
      // ignore
    }
  }

  const startTailorFromMaster = (masterId: number) => {
    setTailorSourceMasterId(masterId)
    setTopTab('tailored')
    setAdviceModalOpen(true)
  }

  const handleRegenerateAdvice = async () => {
    if (!selectedResume || regeneratingAdvice) return
    const sourceMasterId =
      (selectedResume.parentResumeId && masterById.has(selectedResume.parentResumeId)
        ? selectedResume.parentResumeId
        : tailorSourceMaster?.id) ?? null
    if (!sourceMasterId || !selectedResume.targetJobId) {
      setAdviceModalOpen(true)
      return
    }
    setRegeneratingAdvice(true)
    setNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${sourceMasterId}/tailor`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          platform: selectedResume.targetPlatform || 'boss',
          jobId: selectedResume.targetJobId,
          trackId: selectedResume.targetTrackId,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        if (data.code === 'SUGGESTION_SAVE_FAILED' && data.tailor) {
          setPendingSuggestion(data.tailor)
          setAdviceModalOpen(true)
        }
        setNotice({ type: 'error', text: data.message || '重新生成简历优化方案失败' })
        return
      }
      const nextId: number = data.savedResumeId ?? selectedResume.id
      await loadList({ selectTailoredId: nextId })
      await loadDetail(nextId)
      setNotice({ type: 'success', text: data.message || '已重新生成并覆盖保存该岗位的 AI 简历优化方案' })
    } catch {
      setNotice({ type: 'error', text: '重新生成简历优化方案时发生网络异常' })
    } finally {
      setRegeneratingAdvice(false)
    }
  }

  const currentImageUrl =
    selectedResume?.hasImageResume && selectedResume.imageUrl
      ? `${API_BASE}${selectedResume.imageUrl}?v=${imageVersion}`
      : null
  const currentFileUrl = selectedResume?.fileUrl ? `${API_BASE}${selectedResume.fileUrl}` : null
  const isPureImage = selectedResume?.extractionStatus === 'IMAGE_ONLY'
  const markdownDirty =
    Boolean(detail) &&
    markdownDraft.trim() !== (detail?.draft?.structuredMarkdown ?? detail?.sanitizedText ?? '').trim()
  const greetingDirty =
    Boolean(detail) && tailoredGreetingDraft.trim() !== (detail?.summaryText || '').trim()

  /* 公共正文编辑器卡片（母版 Tab 2 与定制版主视图共用） */
  const renderMarkdownEditorCard = (showGreetingBox: boolean) => {
    if (!selectedResume || !detail) return null
    return (
      <div className="space-y-4">
        {showGreetingBox && (
          <Card>
            <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
              <CardTitle className="text-sm flex items-center gap-1.5">
                <span>本岗定制打招呼开场白</span>
                <InfoTip
                  maxWidth={320}
                  content="在 Boss 对应岗位点「打招呼」时，系统会自动优先匹配这份 AI 简历优化方案并带出这段开场白。"
                />
              </CardTitle>
              <Button
                type="button"
                size="sm"
                disabled={savingContent || !greetingDirty}
                onClick={() =>
                  void handleSaveContent(
                    { summaryText: tailoredGreetingDraft.trim() },
                    '已保存本岗定制开场白'
                  )
                }
                className="h-7 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-2.5 text-xs"
              >
                {savingContent ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                保存开场白
              </Button>
            </CardHeader>
            <CardContent className="space-y-1.5">
              <Textarea
                value={tailoredGreetingDraft}
                onChange={(e) => setTailoredGreetingDraft(e.target.value)}
                rows={3}
                maxLength={500}
                placeholder="编辑面向该岗位的专属打招呼开场白..."
                className="text-xs leading-6 privacy-mask-strong"
              />
              <div className="flex justify-between text-[11px] text-muted-foreground">
                <span>保存时自动本地脱敏</span>
                <span className="tabular-nums">{tailoredGreetingDraft.length} / 500 字</span>
              </div>
            </CardContent>
          </Card>
        )}

        <Card>
          <CardHeader className="pb-2.5 flex flex-row flex-wrap items-center justify-between gap-2">
            <CardTitle className="text-sm flex items-center gap-1.5">
              <FileEdit className="h-4 w-4 text-teal-600" />
              <span>{showGreetingBox ? 'AI 简历优化正文' : '简历正文 Markdown 编辑器'}</span>
              {markdownDirty && (
                <span className="rounded bg-amber-500/15 text-amber-700 dark:text-amber-300 px-1.5 py-0.5 text-[10.5px] font-medium">
                  未保存修改
                </span>
              )}
            </CardTitle>
            <div className="flex flex-wrap items-center gap-1.5">
              <div className="inline-flex rounded-lg border border-slate-200 dark:border-white/15 p-0.5 text-[11px]">
                {(
                  [
                    { key: 'edit', label: '编辑', icon: FileEdit },
                    { key: 'split', label: '分屏', icon: Columns2 },
                    { key: 'preview', label: '预览', icon: Eye },
                  ] as const
                ).map((m) => {
                  const Icon = m.icon
                  return (
                    <button
                      key={m.key}
                      type="button"
                      onClick={() => setEditorMode(m.key)}
                      className={`inline-flex items-center gap-1 rounded px-2 py-0.5 font-medium ${
                        editorMode === m.key
                          ? 'bg-teal-600 text-white'
                          : 'text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      <Icon className="h-3 w-3" />
                      {m.label}
                    </button>
                  )
                })}
              </div>

              {!showGreetingBox && (
                <Tooltip content="按「画像与打招呼」里编辑好的最新画像和项目块，重新拼装标准 Markdown 正文">
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={savingContent}
                    onClick={() =>
                      void handleSaveContent(
                        { draft: detail.draft, rebuildMarkdownFromDraft: true },
                        '已按当前画像与项目块重新生成规整 Markdown 正文'
                      )
                    }
                    className="h-7 rounded-lg px-2.5 text-xs"
                  >
                    <RefreshCw className="mr-1 h-3 w-3" />
                    从画像重排
                  </Button>
                </Tooltip>
              )}

              <Button
                type="button"
                size="sm"
                disabled={savingContent || !markdownDirty}
                onClick={() =>
                  void handleSaveContent(
                    { structuredMarkdown: markdownDraft.trim() },
                    '已保存简历正文修改'
                  )
                }
                className="h-7 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-2.5 text-xs"
              >
                {savingContent ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                保存正文
              </Button>
            </div>
          </CardHeader>

          <CardContent className="space-y-3">
            <div
              className={
                editorMode === 'split' ? 'grid gap-3 xl:grid-cols-2 items-start' : 'space-y-3'
              }
            >
              {(editorMode === 'edit' || editorMode === 'split') && (
                <div className="space-y-1.5">
                  <Textarea
                    value={markdownDraft}
                    disabled={savingContent || imageBusy}
                    onChange={(e) => setMarkdownDraft(e.target.value)}
                    rows={20}
                    placeholder="# 简历标题&#10;&#10;## 个人优势&#10;..."
                    className="font-mono text-xs leading-6 privacy-mask-strong"
                  />
                  <div className="flex items-center justify-between text-[11px] text-muted-foreground">
                    <span>支持 # / ## / ### 标题、- 列表、**加粗** 与 &gt; 摘要块</span>
                    <span className="tabular-nums">{markdownDraft.length} / 5500 字</span>
                  </div>
                </div>
              )}
              {(editorMode === 'preview' || editorMode === 'split') && (
                <div className="max-h-[540px] overflow-y-auto">
                  <ResumeMarkdownPreview markdown={markdownDraft} />
                </div>
              )}
            </div>

            <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.02] px-3.5 py-2.5">
              <span className="text-xs text-muted-foreground">
                改完即可直接导出干净 A4 PDF，或一键渲染为 Boss 配套图片简历：
              </span>
              <div className="flex flex-wrap items-center gap-2">
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={!markdownDraft.trim()}
                  onClick={() => void handleCopy('md', markdownDraft)}
                  className="h-7.5 rounded-lg px-2.5 text-xs"
                >
                  {copiedKey === 'md' ? <Check className="mr-1 h-3 w-3 text-emerald-600" /> : <Copy className="mr-1 h-3 w-3" />}
                  {copiedKey === 'md' ? '已复制' : '复制正文'}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={!markdownDraft.trim()}
                  onClick={() => {
                    const error = printTailoredResumeMarkdown(selectedResume.title, markdownDraft)
                    if (error) setNotice({ type: 'error', text: error })
                  }}
                  className="h-7.5 rounded-lg px-2.5 text-xs"
                >
                  <Printer className="mr-1 h-3 w-3" />
                  导出 / 打印 A4 PDF
                </Button>
                <Button
                  type="button"
                  size="sm"
                  disabled={imageBusy || !markdownDraft.trim()}
                  onClick={() => void handleRenderMarkdownImage()}
                  className="h-7.5 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-3 text-xs"
                >
                  {imageBusy ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <FileImage className="mr-1 h-3 w-3" />}
                  渲染为 Boss 图片简历
                </Button>
              </div>
            </div>
          </CardContent>
        </Card>
      </div>
    )
  }

  /* 公共图片与原件核查区（母版与定制版共用） */
  const renderAssetsCard = (showOriginalSource: boolean) => {
    if (!selectedResume || !detail) return null
    return (
      <div className="space-y-4">
        <Card>
          <CardHeader className="pb-2.5">
            <CardTitle className="text-sm flex items-center gap-1.5">
              <ImageIcon className="h-4 w-4 text-teal-600 dark:text-teal-400" />
              <span>本版本专属「Boss 图片简历」</span>
              <InfoTip
                maxWidth={340}
                content="每份简历独立保存自己的图片简历（{id}/image.*）。支持 PDF 一键转图、按编辑后的正文直接排版渲染、或手动上传图片，投递时绝不串图。"
              />
            </CardTitle>
          </CardHeader>
          <CardContent className="space-y-4">
            <div className="flex flex-wrap items-center gap-2">
              {selectedResume.fileExt?.toLowerCase() === 'pdf' && (
                <Button
                  type="button"
                  size="sm"
                  disabled={imageBusy}
                  onClick={() => void handleRenderPdfImage()}
                  className="rounded-lg bg-teal-600 hover:bg-teal-700 text-white text-xs h-8"
                >
                  {imageBusy ? <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" /> : <FileImage className="mr-1.5 h-3.5 w-3.5" />}
                  从 PDF 原件一键渲染
                </Button>
              )}
              {!isPureImage && markdownDraft.trim().length > 0 && (
                <Button
                  type="button"
                  size="sm"
                  variant={selectedResume.fileExt?.toLowerCase() === 'pdf' ? 'outline' : 'default'}
                  disabled={imageBusy}
                  onClick={() => void handleRenderMarkdownImage()}
                  className={
                    selectedResume.fileExt?.toLowerCase() === 'pdf'
                      ? 'rounded-lg text-xs h-8'
                      : 'rounded-lg bg-teal-600 hover:bg-teal-700 text-white text-xs h-8'
                  }
                >
                  {imageBusy ? <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" /> : <FileEdit className="mr-1.5 h-3.5 w-3.5" />}
                  按当前编辑正文生成图片
                </Button>
              )}
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={imageBusy}
                onClick={() => imageInputRef.current?.click()}
                className="rounded-lg text-xs h-8"
              >
                <Upload className="mr-1.5 h-3.5 w-3.5" />
                {selectedResume.hasImageResume ? '上传替换图片' : '手动上传图片'}
              </Button>
              {selectedResume.hasImageResume && !isPureImage && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={imageBusy}
                  onClick={() => setDeleteImageDialogOpen(true)}
                  className="rounded-lg text-xs h-8 text-rose-600 hover:text-rose-700"
                >
                  <Trash2 className="mr-1 h-3.5 w-3.5" />
                  移除图片
                </Button>
              )}
              {selectedResume.imageSize ? (
                <span className="text-xs text-muted-foreground ml-auto tabular-nums">
                  当前大小：{formatResumeFileSize(selectedResume.imageSize)}
                </span>
              ) : null}
            </div>

            {currentImageUrl ? (
              <div className="rounded-xl border border-slate-200 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-3">
                <div className="flex items-center justify-between mb-2 text-xs text-muted-foreground">
                  <span>点击图片放大预览（隐私模式下自动模糊保护）</span>
                </div>
                <button
                  type="button"
                  onClick={() => setZoomImageOpen(true)}
                  className="w-full flex justify-center overflow-hidden rounded-lg bg-white dark:bg-[#0d111a] border border-border/60 p-2 hover:border-teal-500/50 transition-colors cursor-zoom-in"
                >
                  {/* eslint-disable-next-line @next/next/no-img-element */}
                  <img
                    src={currentImageUrl}
                    alt={`${selectedResume.title} 图片简历预览`}
                    className="max-h-[420px] w-auto object-contain privacy-mask-strong"
                  />
                </button>
              </div>
            ) : (
              <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/15 p-8 text-center text-xs text-muted-foreground">
                该版本尚未配置配套图片简历；可直接点击上方「按当前编辑正文生成图片」「从 PDF 一键渲染」或手动上传。
              </div>
            )}
          </CardContent>
        </Card>

        {showOriginalSource && (
          <Card>
            <CardHeader className="pb-2.5 flex flex-row items-center justify-between">
              <CardTitle className="text-sm flex items-center gap-1.5">
                <Eye className="h-4 w-4 text-teal-600" />
                <span>本地原件预览</span>
              </CardTitle>
              {currentFileUrl && selectedResume.hasSourceFile && (
                <a
                  href={currentFileUrl}
                  target="_blank"
                  rel="noreferrer"
                  className="inline-flex items-center gap-1 text-xs font-medium text-teal-700 dark:text-teal-300 hover:underline"
                >
                  新标签页打开 <ExternalLink className="h-3 w-3" />
                </a>
              )}
            </CardHeader>
            <CardContent>
              {selectedResume.fileExt?.toLowerCase() === 'pdf' && currentFileUrl ? (
                <div className="overflow-hidden rounded-xl border border-slate-200 dark:border-white/10 bg-slate-100 dark:bg-black/40">
                  <iframe
                    src={currentFileUrl}
                    title={selectedResume.title}
                    className="h-[540px] w-full privacy-mask-strong"
                  />
                </div>
              ) : isPureImage && currentImageUrl ? (
                <div className="flex justify-center rounded-xl border border-slate-200 dark:border-white/10 bg-white dark:bg-[#0d111a] p-4">
                  {/* eslint-disable-next-line @next/next/no-img-element */}
                  <img
                    src={currentImageUrl}
                    alt={selectedResume.title}
                    className="max-h-[540px] w-auto object-contain privacy-mask-strong"
                  />
                </div>
              ) : (
                <pre className="max-h-[360px] overflow-auto whitespace-pre-wrap rounded-xl border border-slate-200 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-4 text-xs leading-6 text-foreground privacy-mask-strong">
                  {detail.draft.structuredMarkdown || detail.sanitizedText || '暂无可预览文本内容'}
                </pre>
              )}
            </CardContent>
          </Card>
        )}

        <Card>
          <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
            <CardTitle className="text-sm flex items-center gap-1.5">
              <ShieldCheck className="h-4 w-4 text-emerald-600" />
              <span>AI 外发脱敏核查（已替换 {detail.sanitizeSummary.totalMasked} 处隐私）</span>
            </CardTitle>
            {detail.sanitizedText && (
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => void handleCopy('sanitized', detail.sanitizedText)}
                className="h-7 rounded-lg text-xs px-2.5"
              >
                {copiedKey === 'sanitized' ? <Check className="mr-1 h-3 w-3 text-emerald-600" /> : <Copy className="mr-1 h-3 w-3" />}
                {copiedKey === 'sanitized' ? '已复制' : '复制脱敏文本'}
              </Button>
            )}
          </CardHeader>
          <CardContent className="space-y-2.5">
            <div className="flex flex-wrap gap-1.5 text-[11px]">
              <span className="rounded-full bg-emerald-500/12 text-emerald-800 dark:text-emerald-300 px-2.5 py-0.5 font-medium">
                总脱敏：{detail.sanitizeSummary.totalMasked} 处
              </span>
              <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-muted-foreground">
                手机：{detail.sanitizeSummary.phoneCount}
              </span>
              <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-muted-foreground">
                邮箱：{detail.sanitizeSummary.emailCount}
              </span>
              <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-muted-foreground">
                微信/QQ：{detail.sanitizeSummary.messagingCount}
              </span>
              <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-muted-foreground">
                姓名/人口学：{detail.sanitizeSummary.personalInfoCount}
              </span>
              <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-muted-foreground">
                住址：{detail.sanitizeSummary.addressCount}
              </span>
            </div>
            <pre className="max-h-[300px] overflow-auto whitespace-pre-wrap rounded-xl border border-slate-200 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-3.5 text-xs leading-6 text-foreground privacy-mask-strong">
              {detail.sanitizedText || '该版本为纯图片简历，不包含可外发给 AI 的正文文本。'}
            </pre>
          </CardContent>
        </Card>
      </div>
    )
  }

  return (
    <div className="space-y-4 pb-10">
      {/* 隐藏文件选择器 */}
      <input
        ref={fileInputRef}
        type="file"
        accept={ACCEPTED_ALL}
        className="hidden"
        onChange={(e) => {
          const f = e.target.files?.[0]
          if (f) void handleUploadFile(f)
        }}
      />
      <input
        ref={imageInputRef}
        type="file"
        accept="image/png,image/jpeg,image/gif,.png,.jpg,.jpeg,.gif"
        className="hidden"
        onChange={(e) => {
          const f = e.target.files?.[0]
          if (f) void handleUploadVersionImage(f)
        }}
      />

      {/* 二合一无框通透顶栏：左 简历中心 | 中 居中悬浮双 Tab | 右 解析模式与导入操作 */}
      <FloatingTopBar
        left={
          <>
            <ResumeCenterBrandIcon className="h-9 w-9" />
            <div className="flex items-center gap-1.5 min-w-0">
              <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight whitespace-nowrap">
                简历中心
              </h1>
              <InfoTip
                maxWidth={340}
                content={
                  topTab === 'masters'
                    ? '维护不同求职方向的基础母版，供求职意向、平台投递与 AI 优化诊断共用；支持全文编辑与 PDF / 图片简历渲染。'
                    : '针对具体岗位的关键词诊断、逐条改写对照与专属打招呼话术（生成即自动保存，零编造严格基于你的母版经历）。'
                }
              />
            </div>
          </>
        }
        center={
          <FloatingTabBar ariaLabel="简历中心视图切换">
            <button
              type="button"
              role="tab"
              aria-selected={topTab === 'masters'}
              onClick={() => {
                setTopTab('masters')
                setDetailSubTab('profile')
              }}
              className={floatingTabButtonClass(topTab === 'masters', 'teal')}
            >
              <FolderOpen className="h-3.5 w-3.5 shrink-0" />
              <span>母版库</span>
              <span
                className={`rounded-full px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums ${
                  topTab === 'masters'
                    ? 'bg-[#00BEBD]/18 text-[#007a79] dark:text-[#2dd4bf]'
                    : 'bg-slate-200/70 dark:bg-white/10 text-muted-foreground'
                }`}
              >
                {masterResumes.length}
              </span>
            </button>

            <button
              type="button"
              role="tab"
              aria-selected={topTab === 'tailored'}
              onClick={() => {
                setTopTab('tailored')
              }}
              className={floatingTabButtonClass(topTab === 'tailored', 'violet')}
            >
              <Wand2 className="h-3.5 w-3.5 shrink-0" />
              <span>AI 简历优化</span>
              <span
                className={`rounded-full px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums ${
                  topTab === 'tailored'
                    ? 'bg-violet-500/20 text-violet-700 dark:text-violet-300'
                    : 'bg-violet-500/12 text-violet-700 dark:text-violet-300'
                }`}
              >
                {tailoredResumes.length}
              </span>
            </button>
          </FloatingTabBar>
        }
        right={
          topTab === 'masters' ? (
            <>
              <Tooltip
                content={
                  useAi
                    ? aiConfigured
                      ? '上传或重识别时先在本地脱敏，再由 AI 提取画像与项目块（关闭则切换为仅本地规则提取）'
                      : '当前未配置外部 AI 模型，上传时将自动无感降级为本机规则提取'
                    : '当前仅使用本机规则提取基础信息（0 Token 消耗；开启后启用 AI 深度提取）'
                }
              >
                <label className="inline-flex h-9 items-center gap-1.5 2xl:gap-2 rounded-full border border-[#d7e0ec]/90 dark:border-white/[0.12] bg-white/90 dark:bg-[#1a2232]/90 shadow-xs px-2.5 2xl:px-3 text-xs font-medium text-foreground/85 cursor-pointer select-none whitespace-nowrap">
                  <Sparkles className={`h-3.5 w-3.5 shrink-0 transition-colors ${useAi ? 'text-primary' : 'text-muted-foreground/55'}`} />
                  <span>AI 识别</span>
                  <Switch
                    size="sm"
                    checked={useAi}
                    onCheckedChange={setUseAi}
                    aria-label="上传或重识别时启用 AI 识别"
                  />
                </label>
              </Tooltip>

              {resumeSyncSupportedPlatforms.length === 1 &&
              (!selectedResume?.platformSyncSource || selectedResume.platformSyncSource === resumeSyncSupportedPlatforms[0]) ? (
                <Tooltip
                  content={`登录后只读同步你在 ${formatPlatformShort(resumeSyncSupportedPlatforms[0])} 维护的在线简历（经本地脱敏后存入简历中心）`}
                >
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={Boolean(busyStage)}
                    onClick={() => void handleSyncPlatformResume(resumeSyncSupportedPlatforms[0])}
                    className={`h-9 px-2.5 2xl:px-3 text-xs gap-1 2xl:gap-1.5 ${FLOATING_SECONDARY_BTN_CLASS}`}
                  >
                    <PlatformBrandLogo
                      platform={resumeSyncSupportedPlatforms[0]}
                      className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                    />
                    <span>
                      同步在线<span className="hidden 2xl:inline">简历</span>
                    </span>
                  </Button>
                </Tooltip>
              ) : resumeSyncSupportedPlatforms.length > 0 ? (
                <div
                  className="relative"
                  ref={syncMenuRef}
                  onKeyDown={handleSyncMenuKeyDown}
                  onBlur={(event) => {
                    if (!event.currentTarget.contains(event.relatedTarget)) setSyncMenuOpen(false)
                  }}
                >
                  <Tooltip
                    content="只读同步你在各招聘平台维护的在线简历（本地脱敏入库，不覆盖本地母版）"
                    disabled={syncMenuOpen}
                  >
                    <Button
                      ref={syncMenuTriggerRef}
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={Boolean(busyStage)}
                      aria-expanded={syncMenuOpen}
                      aria-haspopup="menu"
                      onClick={() => setSyncMenuOpen((v) => !v)}
                      className={`h-9 px-2.5 2xl:px-3 text-xs gap-1 2xl:gap-1.5 ${FLOATING_SECONDARY_BTN_CLASS}`}
                    >
                      <RefreshCw className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400 shrink-0" />
                      <span>
                        同步在线<span className="hidden 2xl:inline">简历</span>
                      </span>
                      <ChevronDown className={`h-3.5 w-3.5 transition-transform ${syncMenuOpen ? 'rotate-180' : ''}`} />
                    </Button>
                  </Tooltip>
                  {syncMenuOpen && (
                    <div
                      role="menu"
                      aria-label="选择要同步简历的平台"
                      className="absolute right-0 mt-1.5 z-40 w-48 rounded-xl border border-[#d7e0ec] dark:border-white/[0.12] bg-white/98 dark:bg-[#171d29]/98 shadow-xl backdrop-blur p-1.5 space-y-0.5"
                    >
                      <div className="px-2.5 py-1 text-[10.5px] text-muted-foreground">
                        单向只读同步（平台 → 择栖）
                      </div>
                      {resumeSyncSupportedPlatforms.map((plat) => (
                        <button
                          key={plat}
                          type="button"
                          role="menuitem"
                          data-platform={plat}
                          tabIndex={-1}
                          disabled={Boolean(busyStage)}
                          onClick={() => {
                            setSyncMenuOpen(false)
                            syncMenuTriggerRef.current?.focus()
                            void handleSyncPlatformResume(plat)
                          }}
                          className="w-full flex items-center gap-2 rounded-lg px-2.5 py-2 text-xs font-medium text-foreground hover:bg-teal-500/10 hover:text-teal-700 dark:hover:text-teal-300 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-teal-500/50 transition-colors cursor-pointer disabled:opacity-50"
                        >
                          <PlatformBrandLogo platform={plat} className="h-4 w-4 rounded-[3px] shrink-0" />
                          <span>{formatPlatformShort(plat)} 在线简历</span>
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              ) : null}

              <Button
                type="button"
                size="sm"
                disabled={Boolean(busyStage)}
                onClick={() => fileInputRef.current?.click()}
                className="h-9 rounded-full bg-primary hover:bg-primary/90 text-primary-foreground px-3 2xl:px-3.5 text-xs font-medium shadow-sm whitespace-nowrap"
              >
                <Upload className="mr-1 2xl:mr-1.5 h-3.5 w-3.5 shrink-0" />
                <span>
                  导入<span className="hidden min-[1360px]:inline">简历</span>
                </span>
              </Button>
            </>
          ) : tailoredResumes.length > 0 && masterResumes.length > 0 ? (
            <Button
              type="button"
              size="sm"
              onClick={() => setAdviceModalOpen(true)}
              className="h-9 rounded-full bg-primary hover:bg-primary/90 text-primary-foreground px-4 text-xs font-medium shadow-sm"
            >
              <Wand2 className="mr-1.5 h-3.5 w-3.5" />
              新建简历优化
            </Button>
          ) : null
        }
      />

      {/* 处理中进度条 */}
      {busyStage && (
        <div className="flex items-center gap-3 rounded-xl border border-emerald-500/35 bg-emerald-500/10 px-4 py-3 text-sm text-emerald-900 dark:text-emerald-200">
          <Loader2 className="h-4 w-4 animate-spin shrink-0 text-emerald-600" />
          <div className="min-w-0">
            <div className="font-semibold">{busyStage}</div>
            <div className="text-[11.5px] opacity-80">简历原件保存在本机，提取的原文存入本机数据库。发往外部模型前会先在本地脱敏。</div>
          </div>
        </div>
      )}

      {/* 全局提示条 */}
      {notice && (
        <div
          className={`flex flex-wrap items-center justify-between gap-2 rounded-xl border px-4 py-2.5 text-xs ${
            notice.type === 'error'
              ? 'border-red-500/35 bg-red-500/10 text-red-700 dark:text-red-300'
              : notice.type === 'warning'
              ? 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
              : notice.type === 'success'
              ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
              : 'border-teal-500/30 bg-teal-500/10 text-teal-800 dark:text-teal-200'
          }`}
        >
          <div className="flex items-start gap-2 min-w-0 flex-1">
            {notice.type === 'success' ? (
              <CheckCircle2 className="h-4 w-4 shrink-0 mt-0.5" />
            ) : notice.type === 'error' || notice.type === 'warning' ? (
              <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
            ) : (
              <ShieldCheck className="h-4 w-4 shrink-0 mt-0.5" />
            )}
            <span className="leading-5">{notice.text}</span>
          </div>
          <div className="flex items-center gap-2 shrink-0">
            {notice.retryForceFile && (
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => {
                  const f = notice.retryForceFile
                  setNotice(null)
                  if (f) void handleUploadFile(f, true)
                }}
                className="h-7 rounded-lg text-xs"
              >
                仍要新建独立副本
              </Button>
            )}
            <button
              type="button"
              onClick={() => setNotice(null)}
              className="rounded-md p-1 opacity-70 hover:opacity-100"
              aria-label="关闭提示"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>
      )}

      {/* ==================== 主内容区 ==================== */}
      {loading ? (
        <Card>
          <CardContent className="p-16 text-center text-sm text-muted-foreground">
            <Loader2 className="h-5 w-5 animate-spin inline mr-2 text-teal-600" />
            正在加载简历档案库...
          </CardContent>
        </Card>
      ) : topTab === 'masters' ? (
        /* ==================== Tab 1：简历原版（母版库） ==================== */
        masterResumes.length === 0 ? (
          <Card className="overflow-hidden">
            <CardContent className="p-8 sm:p-12">
              <div className="mx-auto max-w-2xl space-y-6">
                <div
                  onDragOver={(e) => {
                    e.preventDefault()
                    setDragging(true)
                  }}
                  onDragLeave={() => setDragging(false)}
                  onDrop={(e) => {
                    e.preventDefault()
                    setDragging(false)
                    const f = e.dataTransfer.files?.[0]
                    if (f) void handleUploadFile(f)
                  }}
                  onClick={() => fileInputRef.current?.click()}
                  className={`cursor-pointer rounded-2xl border-2 border-dashed p-10 text-center transition-all ${
                    dragging
                      ? 'border-teal-500 bg-teal-500/10 scale-[1.01]'
                      : 'border-teal-500/35 bg-gradient-to-b from-teal-500/[0.06] to-transparent hover:border-teal-500/65 hover:bg-teal-500/[0.09]'
                  }`}
                >
                  <div className="mx-auto mb-3 flex h-12 w-12 items-center justify-center rounded-2xl bg-teal-500/15 text-teal-700 dark:text-teal-300">
                    <Upload className="h-6 w-6" />
                  </div>
                  <div className="text-base font-bold text-foreground">拖入简历文件，或点击从本地选择</div>
                  <div className="mt-1.5 text-xs text-muted-foreground">
                    支持 .pdf / .docx / .md / .txt 文档简历，或直接导入 .png / .jpg 纯图片简历（≤ 10MB）
                  </div>
                  <div className="mt-5 flex flex-wrap items-center justify-center gap-2.5">
                    <Button
                      type="button"
                      size="sm"
                      onClick={(e) => {
                        e.stopPropagation()
                        fileInputRef.current?.click()
                      }}
                      className="rounded-xl bg-teal-600 hover:bg-teal-700 text-white px-4 h-9 text-xs font-medium"
                    >
                      <Upload className="mr-1.5 h-3.5 w-3.5" />
                      选择本地文件上传
                    </Button>
                    {resumeSyncSupportedPlatforms.map((plat) => (
                      <Button
                        key={plat}
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={Boolean(busyStage)}
                        onClick={(e) => {
                          e.stopPropagation()
                          void handleSyncPlatformResume(plat)
                        }}
                        className="rounded-xl px-4 h-9 text-xs gap-1.5 border-[#00BEBD]/45 text-[#007a79] dark:text-[#2dd4bf] hover:bg-[#00BEBD]/10"
                      >
                        <PlatformBrandLogo platform={plat} className="h-3.5 w-3.5 rounded-[3px] shrink-0" />
                        <span>同步 {formatPlatformShort(plat)} 在线简历</span>
                      </Button>
                    ))}
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={(e) => {
                        e.stopPropagation()
                        setNewBlankTitle('')
                        setCreateModalOpen(true)
                      }}
                      className="rounded-xl px-4 h-9 text-xs"
                    >
                      <FilePlus2 className="mr-1.5 h-3.5 w-3.5" />
                      没有现成文件？新建空白模板
                    </Button>
                  </div>
                </div>

                <div className="grid gap-3 sm:grid-cols-3 text-xs">
                  <div className="rounded-xl border border-border/70 bg-slate-50/70 dark:bg-white/[0.02] p-3.5 space-y-1">
                    <div className="font-semibold text-foreground">① 统一托管 · 自由编辑</div>
                    <p className="text-[11.5px] text-muted-foreground leading-5">
                      本地不限份数托管原版简历，画像、项目块、打招呼简介与正文全部支持在线二次修改与克隆。
                    </p>
                  </div>
                  <div className="rounded-xl border border-border/70 bg-slate-50/70 dark:bg-white/[0.02] p-3.5 space-y-1">
                    <div className="font-semibold text-foreground">② 切到「AI 简历优化」</div>
                    <p className="text-[11.5px] text-muted-foreground leading-5">
                      基于原版针对任意高分岗位或外部 JD 定向优化，单独归档不污染原版母版库。
                    </p>
                  </div>
                  <div className="rounded-xl border border-border/70 bg-slate-50/70 dark:bg-white/[0.02] p-3.5 space-y-1">
                    <div className="font-semibold text-foreground">③ 全站零散入口收口</div>
                    <p className="text-[11.5px] text-muted-foreground leading-5">
                      求职意向、平台配置与单岗打招呼统一选模板，有 AI 简历优化方案时打招呼自动优先推荐。
                    </p>
                  </div>
                </div>
              </div>
            </CardContent>
          </Card>
        ) : (
          <div className="grid gap-5 lg:grid-cols-[296px_minmax(0,1fr)] items-start">
            {/* 左栏：纯简历原版列表（全区拖放，无常驻上传框） */}
            <Card
              className="relative overflow-hidden"
              onDragOver={(e) => {
                e.preventDefault()
                setDragging(true)
              }}
              onDragLeave={(e) => {
                if (e.currentTarget === e.target) setDragging(false)
              }}
              onDrop={(e) => {
                e.preventDefault()
                setDragging(false)
                const f = e.dataTransfer.files?.[0]
                if (f) void handleUploadFile(f)
              }}
            >
              {dragging && (
                <div
                  onDragLeave={() => setDragging(false)}
                  className="absolute inset-0 z-20 flex flex-col items-center justify-center gap-2 rounded-2xl border-2 border-dashed border-teal-500 bg-teal-50/95 dark:bg-teal-950/90 backdrop-blur-[2px] p-4 text-center"
                >
                  <Upload className="h-7 w-7 text-teal-600 dark:text-teal-300" />
                  <div className="text-sm font-bold text-teal-800 dark:text-teal-200">松手导入新简历原版</div>
                  <div className="text-[11px] text-teal-700/80 dark:text-teal-300/80">
                    支持 PDF / DOCX / MD / TXT / 图片
                  </div>
                </div>
              )}

              <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
                <CardTitle className="text-sm flex items-center gap-1.5">
                  <FolderOpen className="h-4 w-4 text-teal-600 dark:text-teal-400" />
                  <span>原版母版</span>
                  <span className="text-[11px] font-normal text-muted-foreground tabular-nums">
                    ({masterResumes.length})
                  </span>
                </CardTitle>
                <div className="flex items-center gap-1">
                  <Tooltip content="上传本地文件（也可直接拖入本栏）">
                    <button
                      type="button"
                      disabled={Boolean(busyStage)}
                      onClick={() => fileInputRef.current?.click()}
                      className="inline-flex h-7 items-center gap-1 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 px-2 text-[11px] font-medium text-foreground hover:border-teal-500 hover:text-teal-700 disabled:opacity-40"
                    >
                      <Upload className="h-3 w-3" />
                      导入
                    </button>
                  </Tooltip>
                  <Tooltip content="新建空白 Markdown 简历模板">
                    <button
                      type="button"
                      disabled={Boolean(busyStage)}
                      onClick={() => {
                        setNewBlankTitle('')
                        setCreateModalOpen(true)
                      }}
                      className="inline-flex h-7 items-center gap-0.5 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 px-2 text-[11px] font-medium text-foreground hover:border-teal-500 hover:text-teal-700 disabled:opacity-40"
                    >
                      <Plus className="h-3 w-3" />
                      新建
                    </button>
                  </Tooltip>
                </div>
              </CardHeader>

              <CardContent className="space-y-2 pt-0">
                {masterResumes.map((r) => {
                  const isSelected = r.id === selectedMasterId
                  const isActive = r.active || r.id === activeResumeId
                  const derivedCount = tailoredResumes.filter((t) => t.parentResumeId === r.id).length
                  return (
                    <div
                      key={r.id}
                      onClick={() => setSelectedMasterId(r.id)}
                      className={`group cursor-pointer rounded-xl border p-2.5 transition-all ${
                        isSelected
                          ? 'border-teal-500/75 bg-teal-500/[0.08] shadow-xs'
                          : 'border-slate-200/80 dark:border-white/10 bg-white dark:bg-white/[0.02] hover:border-teal-500/40'
                      }`}
                    >
                      <div className="flex items-start justify-between gap-1.5">
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5 min-w-0">
                            {r.platformSyncSource && (
                              <PlatformBrandLogo
                                platform={r.platformSyncSource}
                                className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                              />
                            )}
                            <div className="truncate text-xs font-semibold text-foreground privacy-mask-strong">
                              {r.title || r.fileName}
                            </div>
                          </div>
                          <div className="mt-1 flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-[10.5px] text-muted-foreground">
                            {r.platformSyncSource ? (
                              <span className="inline-flex items-center gap-1 rounded bg-[#00BEBD]/14 px-1.5 py-0.2 text-[10px] font-medium text-[#007a79] dark:text-[#2dd4bf]">
                                {formatPlatformShort(r.platformSyncSource)}在线简历
                              </span>
                            ) : (
                              <span className="uppercase font-medium">{r.fileExt}</span>
                            )}
                            {r.hasImageResume && (
                              <span className="text-emerald-700 dark:text-emerald-300">· 含图</span>
                            )}
                            {r.projectCount ? <span>· {r.projectCount}项</span> : null}
                            {derivedCount > 0 && (
                              <span className="text-violet-700 dark:text-violet-300">· {derivedCount}份定制</span>
                            )}
                            <span>· {formatParseModeLabel(r.parseMode, r.extractionStatus)}</span>
                          </div>
                        </div>
                        {isActive && (
                          <span className="shrink-0 inline-flex items-center gap-0.5 rounded-full bg-teal-600 px-1.5 py-0.5 text-[9.5px] font-semibold text-white">
                            <Star className="h-2.5 w-2.5 fill-current" />
                            默认
                          </span>
                        )}
                      </div>

                      <div
                        className="mt-2 pt-1.5 border-t border-border/50 flex items-center justify-between gap-1 text-[10.5px]"
                        onClick={(e) => e.stopPropagation()}
                      >
                        <div className="flex items-center gap-2">
                          {!isActive && (
                            <button
                              type="button"
                              onClick={() => void handleActivate(r.id)}
                              className="font-medium text-teal-700 dark:text-teal-300 hover:underline"
                            >
                              设为默认
                            </button>
                          )}
                          <button
                            type="button"
                            onClick={() => {
                              setSelectedMasterId(r.id)
                              setTitleDraft(r.title || '')
                              setEditingTitle(true)
                            }}
                            className="text-muted-foreground hover:text-foreground inline-flex items-center gap-0.5"
                          >
                            <Pencil className="h-2.5 w-2.5" />
                            改名
                          </button>
                          <button
                            type="button"
                            onClick={() => void handleDuplicateResume(r)}
                            className="text-muted-foreground hover:text-foreground inline-flex items-center gap-0.5"
                          >
                            <Copy className="h-2.5 w-2.5" />
                            复制
                          </button>
                        </div>

                        <button
                          type="button"
                          onClick={() => setDeleteResumeTarget(r)}
                          className="text-muted-foreground hover:text-rose-600 inline-flex items-center gap-0.5"
                        >
                          <Trash2 className="h-2.5 w-2.5" />
                          删除
                        </button>
                      </div>
                    </div>
                  )
                })}

                <div className="pt-1 text-center text-[10.5px] text-muted-foreground">
                  将 PDF / Word / MD / 图片拖入本栏即可快速新增
                </div>
              </CardContent>
            </Card>

            {/* 右栏：选中原版的精简 3-Tab 工作台 */}
            <div className="min-w-0 space-y-4">
              {loadingDetail || !selectedResume || !detail ? (
                <Card>
                  <CardContent className="p-12 text-center text-sm text-muted-foreground">
                    <Loader2 className="h-5 w-5 animate-spin inline mr-2 text-teal-600" />
                    正在加载简历详情...
                  </CardContent>
                </Card>
              ) : (
                <>
                  <Card className="overflow-hidden">
                    <CardContent className="px-4 sm:px-5 pt-4 pb-3 space-y-2.5">
                      {/* 第 1 行：全宽标题 + 轻量改名/默认标识 | 右侧轻量工具图标（重新识别 / 复制） */}
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="min-w-0 flex-1">
                          {editingTitle ? (
                            <div className="flex flex-wrap items-center gap-1.5">
                              <Input
                                value={titleDraft}
                                onChange={(e) => setTitleDraft(e.target.value)}
                                onKeyDown={(e) => {
                                  if (isImeSafeEnter(e)) void handleSaveTitle()
                                  if (e.key === 'Escape') {
                                    setEditingTitle(false)
                                    setTitleDraft(selectedResume.title || '')
                                  }
                                }}
                                maxLength={60}
                                autoFocus
                                className="h-8 max-w-sm text-sm font-semibold privacy-mask-strong"
                              />
                              <Button
                                type="button"
                                size="sm"
                                disabled={savingContent}
                                onClick={() => void handleSaveTitle()}
                                className="h-8 rounded-full bg-primary hover:bg-primary/90 text-primary-foreground px-3 text-xs"
                              >
                                <Check className="mr-1 h-3.5 w-3.5" />
                                保存名称
                              </Button>
                              <Button
                                type="button"
                                size="sm"
                                variant="outline"
                                onClick={() => {
                                  setEditingTitle(false)
                                  setTitleDraft(selectedResume.title || '')
                                }}
                                className="h-8 rounded-full px-3 text-xs"
                              >
                                取消
                              </Button>
                            </div>
                          ) : (
                            <div className="flex items-center gap-1.5 min-w-0">
                              <h2
                                onDoubleClick={() => {
                                  setTitleDraft(selectedResume.title || '')
                                  setEditingTitle(true)
                                }}
                                title="双击可直接重命名"
                                className="text-[17px] font-bold text-foreground cursor-text truncate privacy-mask-strong"
                              >
                                {selectedResume.title}
                              </h2>
                              <Tooltip content="重命名该母版">
                                <button
                                  type="button"
                                  aria-label="重命名该母版"
                                  onClick={() => {
                                    setTitleDraft(selectedResume.title || '')
                                    setEditingTitle(true)
                                  }}
                                  className="inline-flex h-6 w-6 items-center justify-center rounded-full text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-teal-700 dark:hover:text-teal-300 transition-colors cursor-pointer shrink-0"
                                >
                                  <Pencil className="h-3.5 w-3.5" />
                                </button>
                              </Tooltip>
                              {selectedResume.platformSyncSource && (
                                <Tooltip content="只读同步自招聘平台在线简历并已本地脱敏；后续平台侧修改后再次同步会自动更新，并提醒刷新旧 AI 研判报告">
                                  <span className="inline-flex items-center gap-1 rounded-full bg-teal-500/12 dark:bg-teal-500/20 border border-teal-500/25 px-2 py-0.5 text-[11px] font-medium text-teal-800 dark:text-teal-200 shrink-0 whitespace-nowrap">
                                    <PlatformBrandLogo
                                      platform={selectedResume.platformSyncSource}
                                      className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                                    />
                                    <span>{formatPlatformShort(selectedResume.platformSyncSource)} 在线简历</span>
                                  </span>
                                </Tooltip>
                              )}
                              {(selectedResume.active || selectedResume.id === activeResumeId) && (
                                <span className="inline-flex items-center gap-1 rounded-full bg-[#00BEBD]/14 dark:bg-[#00BEBD]/20 border border-[#00BEBD]/25 px-2 py-0.5 text-[11px] font-semibold text-[#007a79] dark:text-[#2dd4bf] shrink-0 whitespace-nowrap">
                                  <Star className="h-3 w-3 fill-current" />
                                  默认母版
                                </span>
                              )}
                            </div>
                          )}
                        </div>

                        <div className="flex items-center gap-1.5 shrink-0">
                          {selectedResume.platformSyncSource && resumeSyncSupportedPlatforms.includes(selectedResume.platformSyncSource) && (
                            <Button
                              type="button"
                              size="sm"
                              variant="outline"
                              className="h-8 gap-1.5 text-xs"
                              disabled={Boolean(busyStage)}
                              onClick={() => void handleSyncPlatformResume(selectedResume.platformSyncSource!)}
                            >
                              <RefreshCw className="h-3.5 w-3.5" />
                              从{formatPlatformShort(selectedResume.platformSyncSource)}重新同步
                            </Button>
                          )}
                          {!isPureImage && selectedResume.extractionStatus !== 'MANUAL' && (
                            <Tooltip content="重新识别简历内容">
                              <Button
                                type="button"
                                size="sm"
                                variant="outline"
                                aria-label="重新识别简历内容"
                                disabled={Boolean(busyStage)}
                                onClick={() => setReparseDialogOpen(true)}
                                className="h-8 w-8 rounded-full p-0 text-muted-foreground hover:text-foreground shrink-0"
                              >
                                <RefreshCw className="h-3.5 w-3.5" />
                              </Button>
                            </Tooltip>
                          )}
                          <Tooltip content="复制为新母版">
                            <Button
                              type="button"
                              size="sm"
                              variant="outline"
                              aria-label="复制为新母版"
                              disabled={Boolean(busyStage)}
                              onClick={() => void handleDuplicateResume(selectedResume)}
                              className="h-8 w-8 rounded-full p-0 text-muted-foreground hover:text-foreground shrink-0"
                            >
                              <Copy className="h-3.5 w-3.5" />
                            </Button>
                          </Tooltip>
                        </div>
                      </div>

                      {/* 第 2 行：单行精简元信息 | 右侧两个高频动作（AI 简历优化 + 回填求职意向） */}
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        {(() => {
                          const rawFileName = (selectedResume.fileName || '').trim()
                          const baseFileName = rawFileName.replace(/\.[^.]+$/, '').trim()
                          const showDistinctFileName = Boolean(
                            rawFileName && baseFileName !== (selectedResume.title || '').trim()
                          )
                          return (
                            <div
                              title={rawFileName ? `原文件：${rawFileName}（已脱敏 ${selectedResume.maskedCount} 处隐私）` : undefined}
                              className="flex items-center gap-x-1.5 text-xs text-muted-foreground min-w-0 flex-wrap"
                            >
                              {showDistinctFileName && (
                                <>
                                  <span className="truncate max-w-[160px] privacy-mask-strong">{rawFileName}</span>
                                  <span className="opacity-45">·</span>
                                </>
                              )}
                              <span className="whitespace-nowrap">{selectedResume.fileExt.toUpperCase()}</span>
                              {selectedResume.pageCount ? (
                                <>
                                  <span className="opacity-45">·</span>
                                  <span className="whitespace-nowrap">{selectedResume.pageCount} 页</span>
                                </>
                              ) : null}
                              <span className="opacity-45">·</span>
                              <span className="whitespace-nowrap tabular-nums">{formatResumeFileSize(selectedResume.fileSize)}</span>
                              <span className="opacity-45">·</span>
                              <span className="inline-flex items-center gap-1 text-emerald-700 dark:text-emerald-300 whitespace-nowrap">
                                <ShieldCheck className="h-3.5 w-3.5 shrink-0" />
                                已脱敏 {selectedResume.maskedCount} 处
                              </span>
                            </div>
                          )
                        })()}

                        {!isPureImage && (
                          <div className="flex items-center gap-1.5 shrink-0 flex-nowrap">
                            <Button
                              type="button"
                              size="sm"
                              variant="outline"
                              onClick={() => startTailorFromMaster(selectedResume.id)}
                              className="h-8 rounded-full border-[#00BEBD]/45 bg-[#00BEBD]/10 hover:bg-[#00BEBD]/18 text-[#007a79] dark:text-[#2dd4bf] text-xs font-semibold px-2.5 xl:px-3 whitespace-nowrap"
                            >
                              <Wand2 className="mr-1 h-3.5 w-3.5 shrink-0" />
                              AI 简历优化 →
                            </Button>
                            <Button
                              type="button"
                              size="sm"
                              variant="outline"
                              onClick={handleOpenSyncProfileModal}
                              className="h-8 rounded-full text-xs px-2.5 xl:px-3 border-slate-200 dark:border-white/15 text-foreground/85 hover:border-teal-500/50 hover:text-teal-700 dark:hover:text-teal-300 whitespace-nowrap"
                            >
                              <Sparkles className="mr-1 h-3.5 w-3.5 text-teal-600 dark:text-teal-400 shrink-0" />
                              回填求职意向
                            </Button>
                          </div>
                        )}
                      </div>

                      {/* 第 3 行：真实「适用求职方向」双向绑定条（支持下拉勾选平台意向 + 兼容自定义备注标签） */}
                      <ResumeTrackBindingRow
                        resumeId={selectedResume.id}
                        tracks={tracks}
                        roleTags={selectedResume.roleTags || []}
                        busyTrackId={busyTrackBindId}
                        onToggleTrackBinding={handleToggleTrackBinding}
                        onAddCustomTag={(tag) => handleAddRoleTag(tag)}
                        onRemoveCustomTag={handleRemoveRoleTag}
                      />
                    </CardContent>

                    {/* 贴底青绿下划线 3-Tab（与顶部悬浮胶囊区分层级，选中态 2.5px 主色高亮条清晰承接下方内容区） */}
                    <div
                      role="tablist"
                      aria-label="母版内容分区切换"
                      className="flex flex-wrap items-center gap-1 sm:gap-2 px-4 sm:px-5 border-t border-slate-200/75 dark:border-white/[0.08] bg-slate-50/45 dark:bg-white/[0.015]"
                    >
                      {(
                        [
                          { key: 'profile', label: '画像与打招呼', icon: FileText },
                          { key: 'editor', label: '正文编辑与导出', icon: FileEdit },
                          {
                            key: 'assets',
                            label: selectedResume.hasImageResume ? '图片与原件 · 含图' : '图片与原件',
                            icon: ImageIcon,
                          },
                        ] as const
                      ).map((tab) => {
                        const Icon = tab.icon
                        const active = detailSubTab === tab.key
                        return (
                          <button
                            key={tab.key}
                            type="button"
                            role="tab"
                            aria-selected={active}
                            onClick={() => setDetailSubTab(tab.key)}
                            className={`relative inline-flex items-center gap-1.5 px-3 py-2.5 text-[12.5px] transition-colors cursor-pointer whitespace-nowrap border-b-[2.5px] ${
                              active
                                ? 'border-primary text-primary font-semibold'
                                : 'border-transparent text-muted-foreground hover:text-foreground font-medium'
                            }`}
                          >
                            <Icon className={`h-3.5 w-3.5 shrink-0 ${active ? 'text-primary' : 'opacity-75'}`} />
                            <span>{tab.label}</span>
                          </button>
                        )
                      })}
                    </div>
                  </Card>

                  {detailSubTab === 'profile' && (
                    <>
                      {!isPureImage && (
                        <OnlineResumeToolsCard
                          selectedResume={selectedResume}
                          masterResumes={masterResumes}
                          tracks={tracks}
                          useAi={useAi}
                          aiConfigured={aiConfigured}
                          supportedSyncPlatforms={resumeSyncSupportedPlatforms}
                          syncBusy={Boolean(busyStage)}
                          onSyncPlatformResume={(plat) => void handleSyncPlatformResume(plat)}
                          onJumpToEditor={() => setDetailSubTab('editor')}
                          onJumpToAssets={() => setDetailSubTab('assets')}
                          onImportLocalFile={() => fileInputRef.current?.click()}
                        />
                      )}
                      <ResumeProfileEditor
                        resume={selectedResume}
                        draft={detail.draft}
                        summaryText={detail.summaryText}
                        saving={savingContent}
                        onSaveContent={handleSaveContent}
                      />
                    </>
                  )}
                  {detailSubTab === 'editor' && renderMarkdownEditorCard(false)}
                  {detailSubTab === 'assets' && renderAssetsCard(true)}
                </>
              )}
            </div>
          </div>
        )
      ) : (
        /* ==================== Tab 2：AI 岗位优化建议（生成即自动落盘 + 可视化看板） ==================== */
        masterResumes.length === 0 && tailoredResumes.length === 0 ? (
          <Card>
            <CardContent className="p-12 text-center space-y-4">
              <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-2xl bg-violet-500/15 text-violet-600 dark:text-violet-300">
                <Wand2 className="h-6 w-6" />
              </div>
              <div className="space-y-1">
                <div className="text-base font-bold text-foreground">先准备一份基础简历原版</div>
                <p className="text-xs text-muted-foreground">
                  AI 简历优化严格基于你的真实经历零编造诊断，请先在「简历原版（母版库）」导入或新建至少一份简历。
                </p>
              </div>
              <Button
                type="button"
                size="sm"
                onClick={() => setTopTab('masters')}
                className="rounded-xl bg-teal-600 hover:bg-teal-700 text-white px-4 h-9 text-xs"
              >
                前往「简历原版」导入或新建 →
              </Button>
            </CardContent>
          </Card>
        ) : tailoredResumes.length === 0 ? (
          /* 0 份优化建议时：全宽内联展示新建优化建议表单（生成完即自动落盘并进入可视化看板） */
          <TailorAdviceModal
            pendingSuggestion={pendingSuggestion}
            onPendingSuggestionChange={setPendingSuggestion}
            inlineMode
            masterResumes={masterResumes}
            selectedMasterId={tailorSourceMaster?.id ?? null}
            onSelectMasterId={(id) => setTailorSourceMasterId(id)}
            aiConfigured={aiConfigured}
            initialPlatform={urlJobIntent.platform}
            initialJobId={urlJobIntent.jobId}
            initialTrackId={urlJobIntent.trackId}
            onGenerated={async (savedId) => {
              setImageVersion(Date.now())
              await loadList({ selectTailoredId: savedId })
              await loadDetail(savedId)
            }}
            onNotice={(n) => setNotice(n)}
          />
        ) : (
          /* 有优化建议时：左栏多维分类库 + 右栏可视化优化建议看板 */
          <div className="grid gap-5 lg:grid-cols-[316px_minmax(0,1fr)] items-start">
            <TailoredResumeSidebar
              tailoredResumes={tailoredResumes}
              masterById={masterById}
              masterCount={masterResumes.length}
              viewMode="view"
              selectedId={selectedTailoredId}
              busy={Boolean(busyStage)}
              onStartCreate={() => setAdviceModalOpen(true)}
              onSelect={(id) => setSelectedTailoredId(id)}
              onRequestRename={(r) => {
                setSelectedTailoredId(r.id)
                setTitleDraft(r.title || '')
                setEditingTitle(true)
              }}
              onDeleteOne={handleDelete}
              onBatchDelete={handleBatchDelete}
            />

            <div className="min-w-0 space-y-4">
              {loadingDetail || !selectedResume || !detail ? (
                <Card>
                  <CardContent className="p-12 text-center text-sm text-muted-foreground">
                    <Loader2 className="h-5 w-5 animate-spin inline mr-2 text-violet-600" />
                    正在加载 AI 简历优化看板...
                  </CardContent>
                </Card>
              ) : (
                <TailorAdviceBoard
                  resume={selectedResume}
                  tailorReport={detail.tailorReport}
                  summaryText={detail.summaryText}
                  fallbackMarkdown={detail.draft.structuredMarkdown || detail.sanitizedText || ''}
                  parentMaster={
                    selectedResume.parentResumeId
                      ? masterById.get(selectedResume.parentResumeId) ?? null
                      : null
                  }
                  saving={savingContent}
                  regenerating={regeneratingAdvice}
                  imageBusy={imageBusy}
                  imageVersion={imageVersion}
                  editingTitle={editingTitle}
                  titleDraft={titleDraft}
                  onStartEditTitle={() => {
                    setTitleDraft(selectedResume.title || '')
                    setEditingTitle(true)
                  }}
                  onChangeTitleDraft={(v) => setTitleDraft(v)}
                  onSaveTitle={handleSaveTitle}
                  onCancelEditTitle={() => {
                    setEditingTitle(false)
                    setTitleDraft(selectedResume.title || '')
                  }}
                  onSaveGreeting={async (greeting) => {
                    await handleSaveContent({ summaryText: greeting }, '已保存本岗专属打招呼开场白')
                  }}
                  onSaveTailoredMarkdown={async (markdown) => {
                    await handleSaveContent({ structuredMarkdown: markdown }, '已保存岗位定制版简历正文')
                  }}
                  onRenderTailoredImage={async (markdown) => {
                    await handleRenderMarkdownImage(markdown)
                  }}
                  onNotice={(n) => setNotice(n)}
                  onRegenerate={handleRegenerateAdvice}
                  onJumpMaster={(mid) => {
                    setSelectedMasterId(mid)
                    setTopTab('masters')
                    setDetailSubTab('profile')
                  }}
                  onTriggerImageUpload={() => imageInputRef.current?.click()}
                  onDeleteImage={handleDeleteVersionImage}
                  onOpenZoomImage={() => setZoomImageOpen(true)}
                />
              )}
            </div>
          </div>
        )
      )}

      {/* 新建岗位优化建议弹窗（仅在已有至少 1 份建议时弹出，0 份时直接内联展示） */}
      <TailorAdviceModal
        open={adviceModalOpen && tailoredResumes.length > 0}
        pendingSuggestion={pendingSuggestion}
        onPendingSuggestionChange={setPendingSuggestion}
        masterResumes={masterResumes}
        selectedMasterId={tailorSourceMaster?.id ?? null}
        onSelectMasterId={(id) => setTailorSourceMasterId(id)}
        aiConfigured={aiConfigured}
        initialPlatform={urlJobIntent.platform}
        initialJobId={urlJobIntent.jobId}
        initialTrackId={urlJobIntent.trackId}
        onClose={() => setAdviceModalOpen(false)}
        onGenerated={async (savedId) => {
          setImageVersion(Date.now())
          setAdviceModalOpen(false)
          await loadList({ selectTailoredId: savedId })
          await loadDetail(savedId)
        }}
        onNotice={(n) => setNotice(n)}
      />

      {/* 新建空白简历模板弹窗 */}
      {createModalOpen &&
        typeof document !== 'undefined' &&
        createPortal(
          <div
            className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
            role="dialog"
            aria-modal="true"
            onMouseDown={(e) => {
              if (e.target === e.currentTarget && !creatingBlank) setCreateModalOpen(false)
            }}
          >
            <div
              className="celadon-corners w-full max-w-md rounded-2xl border border-[#d7e0ec] dark:border-white/[0.12] bg-white dark:bg-[#171d29] p-5 shadow-2xl space-y-4 animate-in zoom-in-95 duration-150"
              onClick={(e) => e.stopPropagation()}
            >
              <div className="flex items-center justify-between">
                <div className="flex items-center gap-2 font-bold text-sm text-foreground">
                  <FilePlus2 className="h-4 w-4 text-teal-600" />
                  <span className="celadon-serif">新建空白 Markdown 简历原版</span>
                </div>
                <button
                  type="button"
                  disabled={creatingBlank}
                  onClick={() => setCreateModalOpen(false)}
                  aria-label="关闭弹窗"
                  className="rounded-md p-1 text-muted-foreground hover:text-foreground disabled:opacity-40"
                >
                  <X className="h-4 w-4" />
                </button>
              </div>
              <div className="space-y-1.5">
                <label className="text-xs font-medium text-foreground">模板名称</label>
                <Input
                  value={newBlankTitle}
                  onChange={(e) => setNewBlankTitle(e.target.value)}
                  onKeyDown={(e) => {
                    if (isImeSafeEnter(e)) void handleCreateBlankResume()
                  }}
                  maxLength={60}
                  autoFocus
                  placeholder="如：2026 电商运营主模板 / Java 后端架构版"
                  className="h-9 text-xs"
                />
                <p className="text-[11px] text-muted-foreground">
                  创建后自带标准简历结构骨架，支持自由编辑正文、画像与项目块，并可直接导出 PDF 或渲染为 Boss 图片简历。
                </p>
              </div>
              <div className="flex justify-end gap-2">
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={creatingBlank}
                  onClick={() => setCreateModalOpen(false)}
                  className="h-8 rounded-lg text-xs"
                >
                  取消
                </Button>
                <Button
                  type="button"
                  size="sm"
                  disabled={creatingBlank}
                  onClick={() => void handleCreateBlankResume()}
                  className="h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-4 text-xs"
                >
                  {creatingBlank ? <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" /> : null}
                  立即创建
                </Button>
              </div>
            </div>
          </div>,
          document.body
        )}

      {/* 图片大图预览弹层 */}
      {zoomImageOpen &&
        currentImageUrl &&
        typeof document !== 'undefined' &&
        createPortal(
          <div
            className="fixed inset-0 z-[9995] flex items-center justify-center bg-black/75 p-4 backdrop-blur-[2px] animate-in fade-in duration-150"
            role="dialog"
            aria-modal="true"
            aria-label="图片简历大图预览"
            onClick={() => setZoomImageOpen(false)}
          >
            <div
              className="relative max-h-[92vh] max-w-[92vw] overflow-auto rounded-2xl bg-white dark:bg-[#111622] p-3 shadow-2xl"
              onClick={(e) => e.stopPropagation()}
            >
              <button
                type="button"
                onClick={() => setZoomImageOpen(false)}
                className="sticky top-2 float-right z-10 rounded-full bg-black/60 text-white p-1.5 hover:bg-black/80"
                aria-label="关闭大图预览"
              >
                <X className="h-4 w-4" />
              </button>
              {/* eslint-disable-next-line @next/next/no-img-element */}
              <img
                src={currentImageUrl}
                alt="图片简历大图"
                className="max-w-full h-auto rounded-lg privacy-mask-strong"
              />
            </div>
          </div>,
          document.body
        )}

      {/* 删除简历原版确认框 */}
      <ConfirmDialog
        open={Boolean(deleteResumeTarget)}
        onClose={() => setDeleteResumeTarget(null)}
        onConfirm={() => {
          if (deleteResumeTarget) return handleDelete(deleteResumeTarget)
        }}
        tone="danger"
        title={deleteResumeTarget ? `删除简历「${deleteResumeTarget.title || deleteResumeTarget.fileName}」？` : ''}
        subtitle={
          deleteResumeTarget && deleteResumeTarget.title && deleteResumeTarget.fileName !== deleteResumeTarget.title
            ? deleteResumeTarget.fileName
            : undefined
        }
        privacyMaskTitle
        privacyMaskSubtitle
        description="永久删除档案、配套图片及本地磁盘原件，不可恢复。"
        confirmLabel="确认删除"
        loading={deletingResume}
        loadingLabel="删除中..."
      />

      <ConfirmDialog
        open={Boolean(syncReview)}
        onClose={() => setSyncReview(null)}
        onConfirm={() => { if (syncReview) void handleSyncPlatformResume(syncReview.platform, syncReview.token) }}
        title="更新广西人才网在线简历？"
        description={useAi && aiConfigured
          ? '确认后会用本次预览的脱敏正文更新母版，并交给已配置的模型整理画像。取消则保留原内容。'
          : '确认后会用本次预览的脱敏正文更新母版和本地画像。取消则保留原内容。'}
        confirmLabel="确认更新"
        tone="warning"
      >
        {syncReview && (
          <div className="space-y-3">
            {[['本机原文', syncReview.previous], ['官网最新', syncReview.incoming]].map(([label, body]) => (
              <div key={label}>
                <div className="mb-1 text-xs font-medium">{label} · {body.length} 字</div>
                <pre className="privacy-mask-strong max-h-[23vh] overflow-auto whitespace-pre-wrap break-words rounded-lg bg-muted p-2 text-xs">{body}</pre>
              </div>
            ))}
          </div>
        )}
      </ConfirmDialog>

      {/* 重新识别简历确认框 */}
      <ConfirmDialog
        open={reparseDialogOpen}
        onClose={() => setReparseDialogOpen(false)}
        onConfirm={handleReparse}
        tone="warning"
        icon={<RefreshCw className="h-[18px] w-[18px]" />}
        title="重新识别这份简历？"
        subtitle={selectedResume ? selectedResume.title || selectedResume.fileName : undefined}
        privacyMaskSubtitle
        description="将按原件重新提取正文与画像，会覆盖已手动修改的内容。"
        confirmLabel="重新识别"
        loading={Boolean(busyStage)}
        loadingLabel="识别中..."
      />

      {/* 移除配套图片简历确认框 */}
      <ConfirmDialog
        open={deleteImageDialogOpen}
        onClose={() => setDeleteImageDialogOpen(false)}
        onConfirm={async () => {
          await handleDeleteVersionImage()
          setDeleteImageDialogOpen(false)
        }}
        tone="danger"
        title="移除配套图片简历？"
        subtitle={selectedResume ? selectedResume.title || selectedResume.fileName : undefined}
        privacyMaskSubtitle
        description="仅移除图片版本，不影响原版简历内容，可随时重新生成。"
        confirmLabel="确认移除"
        loading={imageBusy}
        loadingLabel="移除中..."
      />

      {/* 核对并同步回填至求职意向弹窗（支持切换目标求职方向） */}
      {reviewPayload && (tracks.length > 0 || profileSnapshot) && (
        <ResumeParseReviewModal
          open={Boolean(reviewPayload)}
          payload={reviewPayload}
          currentProfile={
            reviewTargetSnapshot ??
            (tracks.length === 0 && profileSnapshot
              ? profileSnapshot
              : {
                  userDegree: '',
                  targetLevels: [],
                  targetRoles: [],
                  coreSkills: [],
                  bonusSkills: [],
                  homeCity: '',
                  resumeText: '',
                  greetingIntroduce: '',
                })
          }
          tracks={tracks}
          selectedTrackId={reviewTargetTrackId}
          loadingTargetTrack={loadingReviewTrack}
          targetLoadError={reviewTargetLoadError}
          onSelectTrack={(tid) => void loadReviewTrackProfile(tid)}
          onRetryLoadTarget={
            reviewTargetTrackId != null
              ? () => void loadReviewTrackProfile(reviewTargetTrackId)
              : undefined
          }
          hideFillOnly
          saving={savingProfile}
          onClose={() => {
            reviewTrackReqRef.current++
            setReviewPayload(null)
            setReviewTargetLoadError(null)
            setLoadingReviewTrack(false)
          }}
          onApply={handleApplyToProfile}
        />
      )}
      <ResumeSanitizePreviewModal
        data={sanitizePreview}
        onCancelKeepLocal={() => {
          setSanitizePreview(null)
          setNotice({ type: 'success', text: '已保留本机脱敏版（未外发至大模型），可随时点击「重新识别」启动 AI 整理。' })
        }}
        onCompleted={(outcome: ResumeSanitizePreviewOutcome) => {
          setSanitizePreview(null)
          setNotice({ type: 'success', text: outcome.message })
          void loadList({ selectMasterId: outcome.resumeId }).then(() => loadDetail(outcome.resumeId))
        }}
      />
    </div>
  )
}
