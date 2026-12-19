'use client'

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useRouter } from 'next/navigation'
import { FloatingTopBar } from '@/app/components/FloatingTopBar'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import TrackFilterBar from '@/app/components/TrackFilterBar'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { emitJobFeedbackPrompt } from '@/app/components/FeedbackReasonToast'
import MarketInsightsPanel, {
  type MarketInsightsMetaSnapshot,
  type PlatformBreakdownItem,
} from '@/app/boss/analysis/MarketInsightsPanel'
import { DEFAULT_BOSS_FILTER, readJobFilterParams, writeJobFilterParams, type BossFilterState } from '@/app/boss/analysis/AnalysisContent'
import BossJobDetailDrawer, {
  type BossJob,
  type DrawerTab,
  type UserPreferenceHint,
} from '@/app/boss/analysis/BossJobDetailDrawer'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import { isImeSafeEnter } from '@/lib/utils'
import { enqueueAnalysisGroups } from '@/lib/analysis-tasks'
import { getPlatformDescriptor, normalizePlatformId, type PlatformId } from '@/lib/platforms'
import type { JobTrack } from '@/app/preferences/components/job-track-types'
import {
  BiChevronDown,
  BiFilterAlt,
  BiMap,
  BiRefresh,
  BiSearch,
  BiX,
} from 'react-icons/bi'
import { Check, Layers, Loader2, TrendingUp, Wand2 } from 'lucide-react'

const ALL_PLATFORMS: PlatformId[] = ['boss', 'liepin', 'job51', 'zhilian', 'gxrc']

const PLATFORM_PILL_ACTIVE_STYLE: Record<PlatformId, { pill: string; check: string }> = {
  boss: {
    pill: 'border-emerald-600/80 dark:border-emerald-400/75 bg-emerald-600/16 dark:bg-emerald-500/24 text-emerald-950 dark:text-emerald-100 ring-1 ring-emerald-500/25 shadow-2xs',
    check: 'bg-emerald-600 text-white dark:bg-emerald-400 dark:text-emerald-950',
  },
  zhilian: {
    pill: 'border-blue-600/80 dark:border-blue-400/75 bg-blue-600/16 dark:bg-blue-500/24 text-blue-950 dark:text-blue-100 ring-1 ring-blue-500/25 shadow-2xs',
    check: 'bg-blue-600 text-white dark:bg-blue-400 dark:text-blue-950',
  },
  liepin: {
    pill: 'border-rose-600/80 dark:border-rose-400/75 bg-rose-600/16 dark:bg-rose-500/24 text-rose-950 dark:text-rose-100 ring-1 ring-rose-500/25 shadow-2xs',
    check: 'bg-rose-600 text-white dark:bg-rose-400 dark:text-rose-950',
  },
  job51: {
    pill: 'border-orange-600/80 dark:border-orange-400/75 bg-orange-600/16 dark:bg-orange-500/24 text-orange-950 dark:text-orange-100 ring-1 ring-orange-500/25 shadow-2xs',
    check: 'bg-orange-600 text-white dark:bg-orange-400 dark:text-orange-950',
  },
  soe: {
    pill: 'border-amber-600/80 dark:border-amber-400/75 bg-amber-600/16 dark:bg-amber-500/24 text-amber-950 dark:text-amber-100 ring-1 ring-amber-500/25 shadow-2xs',
    check: 'bg-amber-600 text-white dark:bg-amber-400 dark:text-amber-950',
  },
  wpin: {
    pill: 'border-[#FF5B34]/85 dark:border-[#FF7D5C]/80 bg-[#FF5B34]/16 dark:bg-[#FF5B34]/24 text-[#9A270C] dark:text-[#FFD6CC] ring-1 ring-[#FF5B34]/25 shadow-2xs',
    check: 'bg-[#FF5B34] text-white',
  },
  gxrc: {
    pill: 'border-[#059669]/85 dark:border-[#10B981]/80 bg-[#059669]/16 dark:bg-[#059669]/24 text-[#064E3B] dark:text-[#D1FAE5] ring-1 ring-[#059669]/25 shadow-2xs',
    check: 'bg-[#059669] text-white dark:bg-[#10B981] dark:text-emerald-950',
  },
}

const DEFAULT_PREF_HINT: UserPreferenceHint = {
  homeCity: null,
  coreSkills: [],
  bonusSkills: [],
  preferredDistricts: [],
  expectedSalaryMinK: null,
  expectedSalaryMaxK: null,
  dimensionWeights: {},
}

export default function CrossPlatformMarketPage() {
  const router = useRouter()
  const { privacyMode } = usePrivacy()

  const [tracks, setTracks] = useState<JobTrack[]>([])
  const [requestedTrackId, setRequestedTrackId] = useState<number | null>(null)
  const visibleTracks = useMemo(() => tracks.filter((t) => !t.baselineOnly), [tracks])
  const selectedTrackId = visibleTracks.find((t) => t.id === requestedTrackId)?.id ?? null
  const [selectedPlatforms, setSelectedPlatforms] = useState<PlatformId[]>(ALL_PLATFORMS)

  const [draftFilters, setDraftFilters] = useState<BossFilterState>(DEFAULT_BOSS_FILTER)
  const [appliedFilters, setAppliedFilters] = useState<BossFilterState>(DEFAULT_BOSS_FILTER)
  const [windowDays, setWindowDays] = useState<number>(0)
  const [includeInactive, setIncludeInactive] = useState<boolean>(false)
  const [includeFiltered, setIncludeFiltered] = useState<boolean>(false)
  const [showAdvancedFilters, setShowAdvancedFilters] = useState<boolean>(false)
  const [sourceKeywordCounts, setSourceKeywordCounts] = useState<Array<{ name: string; count: number }>>([])
  const [refreshSignal, setRefreshSignal] = useState<number>(0)
  const [aiSummaryTriggerSeq, setAiSummaryTriggerSeq] = useState<number>(0)
  const [insightsMeta, setInsightsMeta] = useState<MarketInsightsMetaSnapshot>({
    uniqueJobCount: 0,
    crossPlatformMergedCount: 0,
    platformBreakdown: [],
    aiSummaryAvailable: false,
    aiSummaryLoading: false,
    aiSummaryOpen: false,
    loading: true,
  })

  const [prefHint, setPrefHint] = useState<UserPreferenceHint>(DEFAULT_PREF_HINT)
  const [actionNotice, setActionNotice] = useState<{ success: boolean; text: string; privacyText?: string } | null>(null)

  // 原地岗位详情抽屉（点击跨平台地图点位或复扫异动时直接拉取对应平台详情）
  const [drawerPlatform, setDrawerPlatform] = useState<PlatformId>('boss')
  const [drawerJob, setDrawerJob] = useState<BossJob | null>(null)
  const [drawerTab, setDrawerTab] = useState<DrawerTab>('jd')
  const [deliveringId, setDeliveringId] = useState<number | null>(null)
  const [updatingObsId, setUpdatingObsId] = useState<number | null>(null)
  const [blacklistingCompany, setBlacklistingCompany] = useState<string | null>(null)
  const detailReqRef = useRef(0)
  const closeJobDetail = useCallback(() => {
    detailReqRef.current++
    setDrawerJob(null)
  }, [])
  const selectTrack = useCallback((trackId: number | null, persist = true) => {
    closeJobDetail()
    setRequestedTrackId(trackId)
    if (persist) {
      try {
        window.localStorage.setItem('zeqi:selected-track:market', trackId != null ? String(trackId) : 'all')
      } catch {}
    }
  }, [closeJobDetail])

  // 读取 URL 查询参数（?trackId=&location=&keyword=），静态导出安全
  useEffect(() => {
    if (typeof window === 'undefined') return
    const sp = new URLSearchParams(window.location.search)
    const tidRaw = sp.get('trackId')
    if (tidRaw && /^\d+$/.test(tidRaw)) {
      selectTrack(Number(tidRaw), false)
    } else {
      try {
        const saved = window.localStorage.getItem('zeqi:selected-track:market')
        if (saved && /^\d+$/.test(saved)) {
          const parsedTid = Number(saved)
          if (Number.isFinite(parsedTid) && parsedTid > 0) {
            selectTrack(parsedTid, false)
          }
        }
      } catch {}
    }
    const filters = readJobFilterParams(sp)
    if (Object.keys(filters).length) {
      const next = { ...DEFAULT_BOSS_FILTER, ...filters }
      setDraftFilters(next)
      setAppliedFilters(next)
    }
  }, [selectTrack])

  // 加载全部求职岗位轨道
  useEffect(() => {
    let cancelled = false
    fetch(`${API_BASE}/api/tracks`)
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (cancelled) return
        if (Array.isArray(data?.tracks)) {
          setTracks(data.tracks)
        }
      })
      .catch(() => {})
    return () => {
      cancelled = true
    }
  }, [refreshSignal])

  // 加载当前求职岗位（或默认偏好）提示用于详情抽屉高亮
  useEffect(() => {
    let cancelled = false
    const url =
      selectedTrackId != null && selectedTrackId > 0
        ? `${API_BASE}/api/tracks/${selectedTrackId}`
        : `${API_BASE}/api/scoring/profile`
    fetch(url)
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (cancelled || !data?.profile) return
        const p = data.profile
        setPrefHint({
          homeCity: typeof p.homeCity === 'string' && p.homeCity.trim() ? p.homeCity.trim() : null,
          coreSkills: Array.isArray(p.coreSkills) ? p.coreSkills : [],
          bonusSkills: Array.isArray(p.bonusSkills) ? p.bonusSkills : [],
          preferredDistricts: Array.isArray(p.preferredDistricts) ? p.preferredDistricts : [],
          expectedSalaryMinK: p.expectedSalaryMinK ?? null,
          expectedSalaryMaxK: p.expectedSalaryMaxK ?? null,
          dimensionWeights: p.dimensionStars && typeof p.dimensionStars === 'object' ? p.dimensionStars : {},
        })
      })
      .catch(() => {})
    return () => {
      cancelled = true
    }
  }, [selectedTrackId])

  const platformBreakdownMap = useMemo(() => {
    const map = new Map<string, PlatformBreakdownItem>()
    for (const item of insightsMeta.platformBreakdown) {
      map.set(normalizePlatformId(item.platform), item)
    }
    return map
  }, [insightsMeta.platformBreakdown])

  const allPlatformsSelected = selectedPlatforms.length === ALL_PLATFORMS.length

  const togglePlatform = (pf: PlatformId) => {
    setSelectedPlatforms((prev) => {
      if (prev.includes(pf)) {
        if (prev.length === 1) return prev // 至少保留 1 个平台
        return prev.filter((x) => x !== pf)
      }
      return [...prev, pf]
    })
  }

  const updateDraft = (patch: Partial<BossFilterState> | ((prev: BossFilterState) => BossFilterState)) => {
    setDraftFilters((prev) => (typeof patch === 'function' ? patch(prev) : { ...prev, ...patch }))
  }

  const applyFilters = (next?: BossFilterState) => {
    const target = next ?? draftFilters
    setAppliedFilters({ ...target })
    setRefreshSignal((n) => n + 1)
  }

  const resetAllFilters = () => {
    setDraftFilters(DEFAULT_BOSS_FILTER)
    setAppliedFilters(DEFAULT_BOSS_FILTER)
    setSelectedPlatforms(ALL_PLATFORMS)
    setWindowDays(0)
    setIncludeInactive(false)
    setIncludeFiltered(false)
    setRefreshSignal((n) => n + 1)
  }

  const statusOptions = ['未投递', '已投递', '已过滤', '投递失败']

  const advancedFilterCount =
    draftFilters.statuses.length +
    (draftFilters.location.trim() ? 1 : 0) +
    (draftFilters.industry.trim() ? 1 : 0) +
    (draftFilters.sourceKeyword.trim() ? 1 : 0) +
    (draftFilters.filterHeadhunter ? 1 : 0) +
    (includeInactive ? 1 : 0) +
    (includeFiltered ? 1 : 0) +
    (draftFilters.experience.trim() ? 1 : 0) +
    (draftFilters.degree.trim() ? 1 : 0) +
    (draftFilters.minK.trim() ? 1 : 0) +
    (draftFilters.maxK.trim() ? 1 : 0)

  const hasAnyFilter =
    !allPlatformsSelected ||
    Boolean(
      draftFilters.keyword.trim() ||
      draftFilters.location.trim() ||
      draftFilters.industry.trim() ||
      draftFilters.sourceKeyword.trim() ||
      (draftFilters.sourceFilter && draftFilters.sourceFilter !== 'ALL')
    ) ||
    advancedFilterCount > 0 ||
    windowDays !== 0

  const handleOpenJobDetail = useCallback(
    async (jobId: number, targetPlatform?: PlatformId) => {
      const pf = normalizePlatformId(targetPlatform || 'boss')
      const reqId = ++detailReqRef.current
      try {
        const qs = selectedTrackId != null && selectedTrackId > 0 ? `?trackId=${selectedTrackId}` : ''
        const res = await fetch(`${API_BASE}/api/scoring/${pf}/recommendations/${jobId}${qs}`)
        if (!res.ok) throw new Error(`HTTP ${res.status}`)
        const payload = await res.json()
        if (reqId !== detailReqRef.current) return
        if (payload?.success && payload?.item) {
          setDrawerPlatform(pf)
          setDrawerJob(payload.item as BossJob)
          setDrawerTab('jd')
        } else {
          setActionNotice({ success: false, text: '未找到该岗位记录，可能已被清理' })
        }
      } catch {
        if (reqId === detailReqRef.current) {
          setActionNotice({ success: false, text: '加载岗位详情失败，请确认后端运行正常' })
        }
      }
    },
    [selectedTrackId]
  )

  const primaryPlatformForListJump = useMemo<PlatformId>(() => {
    return [...selectedPlatforms].sort((a, b) =>
      (platformBreakdownMap.get(b)?.uniqueJobCount ?? 0) - (platformBreakdownMap.get(a)?.uniqueJobCount ?? 0)
        || ALL_PLATFORMS.indexOf(a) - ALL_PLATFORMS.indexOf(b)
    )[0] ?? 'boss'
  }, [selectedPlatforms, platformBreakdownMap])

  const handleNavigateToJobs = useCallback(
    (intent: { location?: string; keyword?: string; industry?: string; grades?: string[] }) => {
      const pfDesc = getPlatformDescriptor(primaryPlatformForListJump)
      const params = new URLSearchParams({ tab: 'jobs' })
      if (selectedTrackId != null && selectedTrackId > 0) params.set('trackId', String(selectedTrackId))
      writeJobFilterParams(params, {
        ...appliedFilters,
        keyword: intent.keyword ?? appliedFilters.keyword,
        location: intent.location ?? appliedFilters.location,
        industry: intent.industry ?? appliedFilters.industry,
      })
      if (intent.grades?.length) params.set('grades', intent.grades.join(','))
      if (includeInactive) params.set('observationFilter', 'ALL')
      router.push(`${pfDesc.routePath}?${params.toString()}`)
    },
    [appliedFilters, includeInactive, primaryPlatformForListJump, router, selectedTrackId]
  )

  const handleDrawerMarkDelivered = async (job: BossJob) => {
    if (deliveringId != null) return
    const desc = getPlatformDescriptor(drawerPlatform)
    try {
      setDeliveringId(job.id)
      const res = await fetch(`${API_BASE}/api/scoring/${drawerPlatform}/jobs/${job.id}/mark-delivered`, {
        method: 'POST',
      })
      const data = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && data.success)
      setActionNotice({
        success: ok,
        text: data.message || (ok ? `已标记为「${desc.deliverDoneLabel}」并加入投后追踪` : '标记已投递失败'),
      })
      if (ok) {
        setRefreshSignal((n) => n + 1)
        void handleOpenJobDetail(job.id, drawerPlatform)
      }
    } catch {
      setActionNotice({ success: false, text: '标记已投递失败，请检查后端连接' })
    } finally {
      setDeliveringId(null)
    }
  }

  const handleDrawerUnmarkDelivered = async (job: BossJob) => {
    if (deliveringId != null) return
    const desc = getPlatformDescriptor(drawerPlatform)
    try {
      setDeliveringId(job.id)
      const res = await fetch(`${API_BASE}/api/scoring/${drawerPlatform}/jobs/${job.id}/unmark-delivered`, {
        method: 'POST',
      })
      const data = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && data.success)
      setActionNotice({
        success: ok,
        text: data.message || (ok ? `已撤销「${desc.deliverDoneLabel}」标记并恢复为未投递` : '撤销标记失败'),
      })
      if (ok) {
        setRefreshSignal((n) => n + 1)
        void handleOpenJobDetail(job.id, drawerPlatform)
      }
    } catch {
      setActionNotice({ success: false, text: '撤销标记失败，请检查后端连接' })
    } finally {
      setDeliveringId(null)
    }
  }

  const handleDrawerToggleIgnore = async (job: BossJob) => {
    if (updatingObsId != null) return
    const nextStatus = job.userIgnored || job.observationStatus === 'IGNORED' ? 'ACTIVE' : 'IGNORED'
    try {
      setUpdatingObsId(job.id)
      const res = await fetch(`${API_BASE}/api/scoring/${drawerPlatform}/jobs/${job.id}/observation-status`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ status: nextStatus }),
      })
      const data = await res.json().catch(() => ({}))
      setActionNotice({
        success: Boolean(res.ok && data.success),
        text: data.message || (nextStatus === 'IGNORED' ? '已忽略该岗位' : '已恢复该岗位'),
      })
      if (res.ok && data.success) {
        if (nextStatus === 'IGNORED') {
          emitJobFeedbackPrompt({
            platform: drawerPlatform,
            jobId: job.id,
            trackId: selectedTrackId ?? null,
            actionType: 'IGNORE',
            jobName: job.jobName,
            companyName: job.companyName,
          })
        }
        setRefreshSignal((n) => n + 1)
        void handleOpenJobDetail(job.id, drawerPlatform)
      }
    } catch {
      setActionNotice({ success: false, text: '更新岗位状态失败' })
    } finally {
      setUpdatingObsId(null)
    }
  }

  const handleDrawerMarkClosed = async (job: BossJob) => {
    if (updatingObsId != null) return
    const nextStatus = job.userArchived ? 'ACTIVE' : 'CLOSED_CONFIRMED'
    try {
      setUpdatingObsId(job.id)
      const res = await fetch(`${API_BASE}/api/scoring/${drawerPlatform}/jobs/${job.id}/observation-status`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ status: nextStatus }),
      })
      const data = await res.json().catch(() => ({}))
      setActionNotice({
        success: Boolean(res.ok && data.success),
        text: data.message || (job.userArchived ? '已取消手动归档' : '已手动归档该岗位'),
      })
      if (res.ok && data.success) {
        setRefreshSignal((n) => n + 1)
        void handleOpenJobDetail(job.id, drawerPlatform)
      }
    } catch {
      setActionNotice({ success: false, text: '归档操作失败' })
    } finally {
      setUpdatingObsId(null)
    }
  }

  const handleDrawerBlacklist = async (companyName?: string) => {
    const name = (companyName || '').trim()
    if (!name || blacklistingCompany) return
    try {
      setBlacklistingCompany(name)
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ type: 'company', value: name }),
      })
      setActionNotice({
        success: res.ok,
        text: res.ok ? `已将「${name}」加入全局黑名单` : '加入黑名单失败',
        privacyText: res.ok ? '已加入全局公司黑名单' : '加入黑名单失败',
      })
      if (res.ok) {
        emitJobFeedbackPrompt({
          platform: drawerPlatform,
          trackId: selectedTrackId ?? null,
          jobId: drawerJob?.companyName?.trim() === name ? drawerJob.id : null,
          actionType: 'BLACKLIST_COMPANY',
          companyName: name,
        })
        setRefreshSignal((n) => n + 1)
      }
    } catch {
      setActionNotice({ success: false, text: '加入黑名单失败' })
    } finally {
      setBlacklistingCompany(null)
    }
  }

  const handleDrawerQueueAi = async (jobs: BossJob[], forceRefresh = false, explicitTrackId?: number | null) => {
    try {
      const data = await enqueueAnalysisGroups(
        drawerPlatform,
        jobs,
        explicitTrackId ?? selectedTrackId,
        forceRefresh
      )
      setActionNotice({
        success: Boolean(data.success),
        text: data.message || (data.success ? '已提交 AI 深度分析队列' : '提交 AI 深度分析失败'),
      })
    } catch {
      setActionNotice({ success: false, text: '提交 AI 深度分析队列失败' })
    }
  }

  return (
    <div className="space-y-3.5">
      {/* 无框通透顶栏：左 市场行情 + 跨 4 平台轻徽章 | 右 AI 解读 + 求职意向胶囊 */}
      <FloatingTopBar
        left={
          <>
            <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/12 dark:bg-primary/20 text-primary shadow-xs shrink-0">
              <TrendingUp className="h-5 w-5" />
            </div>
            <div className="flex flex-wrap items-center gap-2 min-w-0">
              <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight whitespace-nowrap">
                市场行情
              </h1>
              <span className="inline-flex items-center rounded-full border border-teal-500/30 bg-white/85 dark:bg-teal-500/15 px-2.5 py-0.5 text-[11px] font-medium text-teal-700 dark:text-teal-300 shadow-[0_1px_2px_rgba(20,184,166,0.08)]">
                查 · 跨 {ALL_PLATFORMS.length} 平台聚合
              </span>
              <InfoTip
                maxWidth={340}
                content="跨 Boss直聘 / 猎聘 / 51job / 智联 / 广西人才网自动去重聚合真实挂牌薪资分位、全行业技能需求与商圈聚集，辅助定方向与谈薪议价。"
              />
            </div>
          </>
        }
        right={
          <>
            <Tooltip
              content={
                insightsMeta.aiSummaryAvailable
                  ? '基于当前筛选样本（本地脱敏）按需提炼词典外的 JD 隐性要求与谈薪锚点，默认 0 Token'
                  : '配置外部 AI 模型后可按需提炼 JD 隐性要求与议价要点（当前图表 100% 离线可用）'
              }
            >
              <Button
                type="button"
                size="sm"
                variant={insightsMeta.aiSummaryOpen ? 'secondary' : 'default'}
                disabled={insightsMeta.aiSummaryLoading || (insightsMeta.loading && insightsMeta.uniqueJobCount === 0) || insightsMeta.uniqueJobCount === 0}
                onClick={() => setAiSummaryTriggerSeq((n) => n + 1)}
                className={
                  insightsMeta.aiSummaryOpen
                    ? 'h-9 rounded-full px-3.5 text-xs border border-teal-500/40 bg-teal-500/12 text-teal-800 dark:text-teal-200 hover:bg-teal-500/20'
                    : 'h-9 rounded-full px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground shadow-sm'
                }
              >
                {insightsMeta.aiSummaryLoading ? (
                  <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                ) : (
                  <Wand2 className="mr-1.5 h-3.5 w-3.5" />
                )}
                {insightsMeta.aiSummaryLoading
                  ? 'AI 解读中...'
                  : insightsMeta.aiSummaryOpen
                  ? '收起 AI 解读'
                  : 'AI 解读行情'}
              </Button>
            </Tooltip>
          </>
        }
      />

      {/* 一体化跨平台控台卡：方向切换（多方向时嵌入顶层） + 平台范围条 + 极简搜索/时间/口径/筛选工具栏 */}
      <div className="min-w-0 rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] shadow-[0_1px_2px_rgba(15,23,42,0.06),0_4px_12px_rgba(15,23,42,0.03)] dark:shadow-[0_2px_8px_rgba(0,0,0,0.35)] overflow-hidden">
        <TrackFilterBar
          embedded
          tracks={tracks}
          selectedTrackId={selectedTrackId}
          onSelect={selectTrack}
        />

        {/* 平台范围与样本构成一体化芯片条 */}
        <div className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2 border-b border-slate-100 dark:border-white/[0.07]">
          <div className="flex flex-wrap items-center gap-1.5 text-xs min-w-0">
            <span className="inline-flex items-center gap-1 text-[11px] font-semibold text-muted-foreground mr-0.5 shrink-0">
              <Layers className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" aria-hidden="true" />
              数据平台
            </span>
            <button
              type="button"
              aria-pressed={allPlatformsSelected}
              onClick={() => setSelectedPlatforms(ALL_PLATFORMS)}
              className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-0.5 text-xs font-medium border transition-colors cursor-pointer shrink-0 ${
                allPlatformsSelected
                  ? 'border-teal-600 bg-teal-600 text-white shadow-xs'
                  : 'border-slate-200 dark:border-white/15 bg-slate-50/90 dark:bg-white/[0.04] text-muted-foreground hover:text-foreground hover:border-slate-300'
              }`}
            >
              <span>全部 {ALL_PLATFORMS.length} 平台</span>
              {insightsMeta.uniqueJobCount > 0 && (
                <span className={`tabular-nums text-[10.5px] ${allPlatformsSelected ? 'opacity-90' : 'opacity-70'}`}>
                  {insightsMeta.uniqueJobCount}岗
                </span>
              )}
            </button>
            {ALL_PLATFORMS.map((pf) => {
              const desc = getPlatformDescriptor(pf)
              const active = selectedPlatforms.includes(pf)
              const activeStyle = PLATFORM_PILL_ACTIVE_STYLE[pf]
              const stats = platformBreakdownMap.get(pf)
              const count = stats?.uniqueJobCount ?? 0
              const hasJobs = count > 0
              const tipText = stats
                ? `${desc.displayName}：去重 ${stats.uniqueJobCount} 岗 · 在招 ${stats.activeJobCount} 岗${
                    stats.salaryMedianK != null
                      ? ` · 中位 ${stats.salaryMedianK}K${
                          stats.salaryP25K != null && stats.salaryP75K != null
                            ? ` (P25 ${stats.salaryP25K}–P75 ${stats.salaryP75K}K)`
                            : ''
                        }`
                      : ' · 暂无可解析薪资'
                  } · 占比 ${stats.sharePct}%（点击切换纳入/排除）`
                : `${desc.displayName}（${active ? '已纳入统计，点击排除' : '已排除，点击纳入统计'}）`

              return (
                <Tooltip key={pf} content={tipText} maxWidth={320}>
                  <button
                    type="button"
                    aria-pressed={active}
                    onClick={() => togglePlatform(pf)}
                    className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-0.5 text-xs border transition-all duration-150 tabular-nums cursor-pointer shrink-0 ${
                      active
                        ? `${activeStyle.pill} font-semibold`
                        : 'border-dashed border-slate-300/90 dark:border-white/15 bg-slate-100/65 dark:bg-white/[0.02] text-slate-400 dark:text-slate-500 hover:text-foreground hover:border-slate-400/70 hover:bg-slate-100 dark:hover:bg-white/[0.06]'
                    }`}
                  >
                    <PlatformBrandLogo
                      platform={pf}
                      className={`h-3.5 w-3.5 shrink-0 transition-opacity ${active ? 'opacity-100' : 'grayscale opacity-45'}`}
                    />
                    <span>{desc.shortLabel}</span>
                    {stats ? (
                      hasJobs ? (
                        <span className={`text-[10.5px] font-normal ${active ? 'opacity-90' : 'opacity-70'}`}>
                          {count}岗{stats.salaryMedianK != null ? `·${stats.salaryMedianK}K` : ''}
                        </span>
                      ) : (
                        <span className="text-[10.5px] opacity-65 font-normal">0岗</span>
                      )
                    ) : null}
                    {active && !allPlatformsSelected && (
                      <span
                        className={`inline-flex h-3.5 w-3.5 items-center justify-center rounded-full shrink-0 ${activeStyle.check}`}
                        aria-hidden="true"
                      >
                        <Check className="h-2.5 w-2.5 stroke-[3]" />
                      </span>
                    )}
                  </button>
                </Tooltip>
              )
            })}
            {insightsMeta.crossPlatformMergedCount > 0 && (
              <Tooltip content="同一公司、同一城市且同一岗位标题在不同平台重复发布时，已自动去重合并并互补缺失的 JD/坐标字段">
                <span className="inline-flex items-center rounded-full bg-teal-500/12 px-2 py-0.5 text-[10.5px] font-medium text-teal-700 dark:text-teal-300 tabular-nums shrink-0 whitespace-nowrap">
                  跨平台去重 -{insightsMeta.crossPlatformMergedCount}
                </span>
              </Tooltip>
            )}
          </div>
        </div>

        {/* 底层极简搜索 / 时间窗 / 来源口径 / 筛选抽屉 */}
        <div className="px-3.5 py-2 space-y-2">
          <div
            className="flex flex-wrap items-center gap-1.5"
            onKeyDown={(e) => {
              if (e.target instanceof HTMLInputElement && isImeSafeEnter(e)) applyFilters()
            }}
          >
            <div className="relative flex-1 min-w-[160px]">
              <button
                type="button"
                onClick={() => applyFilters()}
                aria-label="执行搜索"
                title="点击搜索（或按回车）"
                className="absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground transition-colors cursor-pointer"
              >
                <BiSearch className="text-[15px]" />
              </button>
              <Input
                value={draftFilters.keyword}
                onChange={(e) => updateDraft({ keyword: e.target.value })}
                placeholder="搜岗位 / 技能 / 公司 / 行业（回车）"
                className={`h-8 pl-8 text-xs bg-white/90 dark:bg-blacksection/60 ${draftFilters.keyword.trim() ? 'pr-16' : 'pr-7'}`}
              />
              {draftFilters.keyword.trim() && (
                <button
                  type="button"
                  onClick={() => applyFilters()}
                  className="absolute right-7 top-1/2 -translate-y-1/2 rounded-md bg-[#008483] hover:bg-[#00706f] text-white px-1.5 py-0.5 text-[10.5px] font-medium transition-colors cursor-pointer"
                >
                  搜索
                </button>
              )}
              {draftFilters.keyword && (
                <button
                  type="button"
                  aria-label="清空关键词"
                  onClick={() => {
                    const next = { ...draftFilters, keyword: '' }
                    setDraftFilters(next)
                    applyFilters(next)
                  }}
                  className="absolute right-2 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground cursor-pointer"
                >
                  <BiX className="text-base" />
                </button>
              )}
            </div>

            <div className="inline-flex h-8 items-center rounded-lg border border-slate-200 dark:border-white/15 bg-slate-50/90 dark:bg-blacksection/60 p-0.5 shrink-0">
              {([
                { value: 0, label: '全部' },
                { value: 7, label: '7天' },
                { value: 30, label: '30天' },
                { value: 90, label: '90天' },
              ] as const).map((opt) => (
                <button
                  key={opt.value}
                  type="button"
                  onClick={() => setWindowDays(opt.value)}
                  className={`h-[26px] rounded-md px-2 text-xs font-medium transition-colors cursor-pointer ${
                    windowDays === opt.value
                      ? 'bg-blue-600 text-white shadow-sm'
                      : 'text-muted-foreground hover:text-foreground'
                  }`}
                >
                  {opt.label}
                </button>
              ))}
            </div>

            {(() => {
              const kwCount = insightsMeta.keywordSearchSampleCount ?? 0
              const expectCount = insightsMeta.expectFeedSampleCount ?? 0
              const favCount = insightsMeta.favoriteSampleCount ?? 0
              const currentSource = !draftFilters.sourceFilter || draftFilters.sourceFilter === 'ALL' ? '' : draftFilters.sourceFilter
              const shouldShowSourceSelect = expectCount > 0 || favCount > 0 || Boolean(currentSource)
              if (!shouldShowSourceSelect) return null
              const ratioHint = !currentSource && (insightsMeta.personalizedRatioPct ?? 0) > 0
                ? `切换样本来源口径（当前含 ${insightsMeta.personalizedRatioPct}% 平台推荐/收藏；切「仅市场搜索」可获纯客观全市场薪资分位）`
                : '按采集来源切换口径（全部 / 市场搜索 / 平台推荐 / 我的收藏）'
              return (
                <div className="shrink-0">
                  <Select
                    aria-label="样本来源口径"
                    title={ratioHint}
                    value={currentSource}
                    onChange={(e) => {
                      const next = { ...draftFilters, sourceFilter: e.target.value }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className={`h-8 rounded-lg px-2.5 pr-7 text-xs bg-[length:14px_14px] bg-[position:right_7px_center] whitespace-nowrap ${
                      currentSource
                        ? 'border-[#00BEBD]/60 bg-[#00BEBD]/10 text-[#007a79] dark:text-[#2dd4bf] font-medium'
                        : 'border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection/60 text-foreground/85 hover:border-slate-300'
                    }`}
                  >
                    <option value="">来源：全部</option>
                    <option value="KEYWORD_SEARCH">
                      仅市场搜索（客观）{kwCount > 0 ? ` (${kwCount})` : ''}
                    </option>
                    <option value="PLATFORM_EXPECT_FEED">
                      仅平台推荐{expectCount > 0 ? ` (${expectCount})` : ''}
                    </option>
                    {(favCount > 0 || currentSource === 'PLATFORM_FAVORITE') && (
                      <option value="PLATFORM_FAVORITE">
                        仅我的收藏{favCount > 0 ? ` (${favCount})` : ''}
                      </option>
                    )}
                  </Select>
                </div>
              )
            })()}

            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={() => setShowAdvancedFilters((v) => !v)}
              className={`h-8 px-2.5 text-xs shrink-0 ${
                showAdvancedFilters || advancedFilterCount > 0
                  ? 'border-blue-500/60 bg-blue-500/10 text-blue-700 dark:text-blue-300'
                  : ''
              }`}
            >
              <BiFilterAlt className="mr-1 text-sm" />
              筛选
              {advancedFilterCount > 0 && (
                <span className="ml-1 inline-flex h-4 min-w-4 items-center justify-center rounded-full bg-blue-600 px-1 text-[10px] font-semibold text-white">
                  {advancedFilterCount}
                </span>
              )}
              <BiChevronDown className={`ml-0.5 text-sm transition-transform ${showAdvancedFilters ? 'rotate-180' : ''}`} />
            </Button>

            {hasAnyFilter && (
              <Button
                type="button"
                size="sm"
                variant="ghost"
                onClick={resetAllFilters}
                className="h-8 px-2 text-xs text-muted-foreground hover:text-foreground shrink-0"
              >
                重置
              </Button>
            )}

            <Tooltip content="重新加载最新聚合行情数据">
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => setRefreshSignal((n) => n + 1)}
                aria-label="刷新数据"
                className="h-8 w-8 p-0 shrink-0"
              >
                <BiRefresh className="text-base" />
              </Button>
            </Tooltip>
          </div>

          {/* 折叠态已启用的筛选摘要标签 */}
          {!showAdvancedFilters && advancedFilterCount > 0 && (
            <div className="flex flex-wrap items-center gap-1.5 pt-0.5 text-xs">
              <span className="text-[11px] text-muted-foreground">已启筛选：</span>
              {draftFilters.location.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-300 px-2.5 py-0.5 border border-blue-500/30">
                  城市/商圈: {draftFilters.location}
                  <button
                    type="button"
                    onClick={() => {
                      const next = { ...draftFilters, location: '' }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {draftFilters.industry.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-indigo-500/10 text-indigo-800 dark:text-indigo-300 px-2.5 py-0.5 border border-indigo-500/30">
                  行业: {draftFilters.industry}
                  <button
                    type="button"
                    onClick={() => {
                      const next = { ...draftFilters, industry: '' }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {draftFilters.sourceKeyword.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-[#00BEBD]/12 text-[#008483] dark:text-[#2dd4bf] px-2.5 py-0.5 border border-[#00BEBD]/35">
                  搜索词: {draftFilters.sourceKeyword}
                  <button
                    type="button"
                    onClick={() => {
                      const next = { ...draftFilters, sourceKeyword: '' }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {draftFilters.statuses.map((s) => (
                <span
                  key={s}
                  className="inline-flex items-center gap-1 rounded-full bg-cyan-500/10 text-cyan-800 dark:text-cyan-300 px-2.5 py-0.5 border border-cyan-500/30"
                >
                  {s}
                  <button
                    type="button"
                    onClick={() => {
                      const next = { ...draftFilters, statuses: draftFilters.statuses.filter((x) => x !== s) }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              ))}
              {draftFilters.filterHeadhunter && (
                <span className="inline-flex items-center gap-1 rounded-full bg-teal-500/10 text-teal-800 dark:text-teal-300 px-2.5 py-0.5 border border-teal-500/30">
                  过滤猎头
                  <button
                    type="button"
                    onClick={() => {
                      const next = { ...draftFilters, filterHeadhunter: false }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {includeInactive && (
                <span className="inline-flex items-center gap-1 rounded-full bg-slate-500/10 text-slate-700 dark:text-slate-300 px-2.5 py-0.5 border border-slate-400/40">
                  含已关闭/忽略
                  <button type="button" onClick={() => setIncludeInactive(false)} className="hover:text-foreground cursor-pointer">
                    ×
                  </button>
                </span>
              )}
              {includeFiltered && (
                <span className="inline-flex items-center gap-1 rounded-full bg-pink-500/10 text-pink-700 dark:text-pink-300 px-2.5 py-0.5 border border-pink-400/40">
                  含已过滤
                  <button type="button" onClick={() => setIncludeFiltered(false)} className="hover:text-foreground cursor-pointer">
                    ×
                  </button>
                </span>
              )}
              {draftFilters.experience.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-300 px-2.5 py-0.5 border border-blue-500/30">
                  经验: {draftFilters.experience}
                  <button
                    type="button"
                    onClick={() => {
                      const next = { ...draftFilters, experience: '' }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {draftFilters.degree.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-300 px-2.5 py-0.5 border border-blue-500/30">
                  学历: {draftFilters.degree}
                  <button
                    type="button"
                    onClick={() => {
                      const next = { ...draftFilters, degree: '' }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {(draftFilters.minK.trim() || draftFilters.maxK.trim()) && (
                <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/10 text-emerald-800 dark:text-emerald-300 px-2.5 py-0.5 border border-emerald-500/30">
                  薪资: {draftFilters.minK || '0'}~{draftFilters.maxK || '不限'}K
                  <button
                    type="button"
                    onClick={() => {
                      const next = { ...draftFilters, minK: '', maxK: '' }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
            </div>
          )}

          {/* 展开态筛选面板（城市/商圈、行业、经验/学历/薪资、投递状态与辅助搜索词集中收纳） */}
          {showAdvancedFilters && (
            <div className="pt-2 border-t border-slate-200/80 dark:border-white/10 space-y-2">
              <div className="flex flex-wrap items-center gap-1.5">
                <span className="text-[11px] font-medium text-muted-foreground mr-0.5">投递状态：</span>
                {statusOptions.map((s) => {
                  const checked = draftFilters.statuses.includes(s)
                  return (
                    <label
                      key={s}
                      className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                        checked
                          ? 'border-cyan-500 bg-cyan-500/15 text-cyan-800 dark:border-cyan-400 dark:text-cyan-200 font-medium'
                          : 'border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80'
                      }`}
                    >
                      <input
                        type="checkbox"
                        checked={checked}
                        onChange={(e) => {
                          const nextStatuses = e.target.checked
                            ? Array.from(new Set([...draftFilters.statuses, s]))
                            : draftFilters.statuses.filter((x) => x !== s)
                          const next = { ...draftFilters, statuses: nextStatuses }
                          setDraftFilters(next)
                          applyFilters(next)
                        }}
                        className="sr-only"
                      />
                      {checked ? '✓ ' : ''}
                      {s}
                    </label>
                  )
                })}
                <span className="text-slate-300 dark:text-white/15 mx-0.5">|</span>
                <label
                  className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                    draftFilters.filterHeadhunter
                      ? 'border-teal-500 bg-teal-500/15 text-teal-800 dark:text-teal-200 font-medium'
                      : 'border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80'
                  }`}
                >
                  <input
                    type="checkbox"
                    checked={draftFilters.filterHeadhunter}
                    onChange={(e) => {
                      const next = { ...draftFilters, filterHeadhunter: e.target.checked }
                      setDraftFilters(next)
                      applyFilters(next)
                    }}
                    className="sr-only"
                  />
                  {draftFilters.filterHeadhunter ? '✓ ' : ''}过滤猎头
                </label>
                <label
                  className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                    includeInactive
                      ? 'border-amber-500 bg-amber-500/15 text-amber-800 dark:text-amber-200 font-medium'
                      : 'border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80'
                  }`}
                >
                  <input
                    type="checkbox"
                    checked={includeInactive}
                    onChange={(e) => setIncludeInactive(e.target.checked)}
                    className="sr-only"
                  />
                  {includeInactive ? '✓ ' : ''}含已关闭/忽略
                </label>
                <label
                  className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                    includeFiltered
                      ? 'border-pink-500 bg-pink-500/15 text-pink-700 dark:text-pink-300 font-medium'
                      : 'border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80'
                  }`}
                >
                  <input
                    type="checkbox"
                    checked={includeFiltered}
                    onChange={(e) => setIncludeFiltered(e.target.checked)}
                    className="sr-only"
                  />
                  {includeFiltered ? '✓ ' : ''}含已过滤
                </label>
                <Button
                  type="button"
                  size="sm"
                  onClick={() => applyFilters()}
                  className="ml-auto h-7 px-3 text-xs shrink-0"
                >
                  应用筛选
                </Button>
              </div>

              <div
                className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-6 gap-2"
                onKeyDown={(e) => {
                  if (e.target instanceof HTMLInputElement && isImeSafeEnter(e)) applyFilters()
                }}
              >
                <div className="relative flex items-center">
                  <BiMap className="pointer-events-none absolute left-2 top-1/2 -translate-y-1/2 text-muted-foreground text-xs" />
                  <Input
                    value={draftFilters.location}
                    aria-label="城市或商圈"
                    onChange={(e) => updateDraft({ location: e.target.value })}
                    placeholder="城市/商圈"
                    className="h-8 pl-6 text-xs"
                  />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">行业</Label>
                  <Input
                    value={draftFilters.industry}
                    aria-label="行业"
                    onChange={(e) => updateDraft({ industry: e.target.value })}
                    placeholder="精确匹配"
                    className="h-8 text-xs"
                  />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">经验</Label>
                  <Input
                    value={draftFilters.experience}
                    onChange={(e) => updateDraft({ experience: e.target.value })}
                    placeholder="如 3-5年"
                    className="h-8 text-xs"
                  />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">学历</Label>
                  <Input
                    value={draftFilters.degree}
                    onChange={(e) => updateDraft({ degree: e.target.value })}
                    placeholder="如 本科"
                    className="h-8 text-xs"
                  />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">最低K</Label>
                  <Input
                    type="number"
                    value={draftFilters.minK}
                    onChange={(e) => updateDraft({ minK: e.target.value })}
                    placeholder="8"
                    className="h-8 text-xs"
                  />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">最高K</Label>
                  <Input
                    type="number"
                    value={draftFilters.maxK}
                    onChange={(e) => updateDraft({ maxK: e.target.value })}
                    placeholder="30"
                    className="h-8 text-xs"
                  />
                </div>
              </div>

              {(() => {
                const visibleKeywords = sourceKeywordCounts.filter(
                  (item) => item.name !== '未标记来源词' || draftFilters.sourceKeyword === item.name
                )
                if (visibleKeywords.length === 0 && !draftFilters.sourceKeyword) return null
                return (
                  <div className="flex flex-wrap items-center gap-1.5 pt-1.5 border-t border-slate-200/70 dark:border-white/10 text-xs">
                    <span className="text-[11px] font-medium text-muted-foreground mr-0.5">按辅助搜索词：</span>
                    <button
                      type="button"
                      onClick={() => {
                        const next = { ...draftFilters, sourceKeyword: '' }
                        setDraftFilters(next)
                        applyFilters(next)
                      }}
                      className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11.5px] font-medium transition-colors border cursor-pointer ${
                        !draftFilters.sourceKeyword
                          ? 'border-teal-600 bg-teal-500/15 text-teal-800 dark:text-teal-200'
                          : 'border-[#d7e0ec] dark:border-white/15 bg-[#f8fafc] dark:bg-white/[0.04] text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      全部词
                    </button>
                    {visibleKeywords.slice(0, 16).map((item) => {
                      const active = draftFilters.sourceKeyword === item.name
                      return (
                        <button
                          key={item.name}
                          type="button"
                          onClick={() => {
                            const next = { ...draftFilters, sourceKeyword: active ? '' : item.name }
                            setDraftFilters(next)
                            applyFilters(next)
                          }}
                          className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11.5px] font-medium transition-colors border cursor-pointer ${
                            active
                              ? 'border-teal-600 bg-teal-500/15 text-teal-800 dark:text-teal-200'
                              : 'border-[#d7e0ec] dark:border-white/15 bg-[#f8fafc] dark:bg-white/[0.04] text-slate-700 dark:text-slate-300 hover:border-teal-500/50'
                          }`}
                        >
                          <span>{item.name}</span>
                          <span className="text-[10.5px] opacity-70 tabular-nums">{item.count}</span>
                        </button>
                      )
                    })}
                  </div>
                )
              })()}
            </div>
          )}
        </div>
      </div>

      {actionNotice && (
        <div
          className={`flex items-center justify-between gap-2 rounded-xl border px-3.5 py-2 text-xs ${
            actionNotice.success
              ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
              : 'border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300'
          }`}
        >
          <span>{privacyMode && actionNotice.privacyText ? actionNotice.privacyText : actionNotice.text}</span>
          <button type="button" onClick={() => setActionNotice(null)} className="opacity-70 hover:opacity-100">
            ×
          </button>
        </div>
      )}

      {/* 跨平台聚合大盘主体 */}
      <MarketInsightsPanel
        platform="all"
        selectedPlatforms={selectedPlatforms}
        selectedTrackId={selectedTrackId}
        availableTracks={visibleTracks}
        onSelectTrack={(tid) => selectTrack(tid)}
        filters={appliedFilters}
        windowDays={windowDays}
        includeInactive={includeInactive}
        includeFiltered={includeFiltered}
        onToggleIncludeFiltered={() => setIncludeFiltered((v) => !v)}
        refreshSignal={refreshSignal}
        onOpenJobDetail={handleOpenJobDetail}
        onNavigateToJobs={handleNavigateToJobs}
        onSourceKeywordsLoaded={setSourceKeywordCounts}
        onChangeSourceFilter={(nextSourceFilter) => {
          const next = { ...draftFilters, sourceFilter: nextSourceFilter }
          setDraftFilters(next)
          applyFilters(next)
        }}
        showCrossPlatformLink={false}
        aiSummaryTriggerSeq={aiSummaryTriggerSeq}
        hideInlineAiTrigger={true}
        compactSourceBar
        onMetaSnapshot={setInsightsMeta}
      />

      {/* 原地复用右侧详情抽屉（点击跨平台地图点位或复扫异动直接查看 JD 与评分） */}
      <BossJobDetailDrawer
        platform={drawerPlatform}
        job={drawerJob}
        selectedTrackId={selectedTrackId}
        activeTab={drawerTab}
        onTabChange={setDrawerTab}
        currentIndex={drawerJob ? 0 : -1}
        totalOnPage={drawerJob ? 1 : 0}
        onPrev={() => {}}
        onNext={() => {}}
        onClose={closeJobDetail}
        prefHint={prefHint}
        deliveringId={deliveringId}
        updatingObsId={updatingObsId}
        blacklistingCompany={blacklistingCompany}
        onDeliver={
          getPlatformDescriptor(drawerPlatform).supportsSingleDeliver
            ? (targetJob, _customGreeting, explicitTrackId) => {
                const desc = getPlatformDescriptor(drawerPlatform)
                const qs = new URLSearchParams({ tab: 'jobs', jobId: String(targetJob.id) })
                const trackId = explicitTrackId ?? selectedTrackId
                if (trackId != null) qs.set('trackId', String(trackId))
                router.push(`${desc.routePath}?${qs.toString()}`)
              }
            : undefined
        }
        onMarkDelivered={handleDrawerMarkDelivered}
        onUnmarkDelivered={handleDrawerUnmarkDelivered}
        originalJobUrl={drawerJob?.jobUrl}
        onToggleIgnore={handleDrawerToggleIgnore}
        onMarkClosed={handleDrawerMarkClosed}
        onBlacklistCompany={handleDrawerBlacklist}
        onQueueAiDeep={handleDrawerQueueAi}
        onReportNotice={setActionNotice}
      />
    </div>
  )
}
