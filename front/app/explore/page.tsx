'use client'

import { Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'next/navigation'
import {
  AlertTriangle,
  BarChart3,
  BookOpen,
  Building2,
  ChevronDown,
  ChevronUp,
  Clock,
  Compass,
  ExternalLink,
  Globe,
  History,
  Lightbulb,
  Loader2,
  MapPin,
  Search,
  Sparkles,
  Star,
  X,
} from 'lucide-react'
import {
  FLOATING_SECONDARY_BTN_CLASS,
  FloatingTabBar,
  FloatingTopBar,
  floatingTabButtonClass,
} from '@/app/components/FloatingTopBar'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Select } from '@/components/ui/select'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import { useDrawerDelivery } from '@/app/components/workbench/useDrawerDelivery'
import BossJobDetailDrawer, {
  type BossJob,
  type DrawerTab,
  type UserPreferenceHint,
} from '@/app/boss/analysis/BossJobDetailDrawer'
import { useAiActionConfirm } from '@/app/components/useAiActionConfirm'
import { API_BASE } from '@/lib/api'
import { handleControlledJobLinkClick } from '@/lib/controlled-browser'
import { extractCleanJobMeta, filterRedundantJobLabels } from '@/lib/job-meta-display'
import {
  normalizeDegBucket,
  notifyStarsChanged,
  rebuildDegreeBuckets,
  STARS_CHANGED_EVENT,
  type ExploreJobItemDto,
  type PlatformReadinessDto,
  type SampleJdFetchResponse,
  type SearchHistoryItemDto,
  type TargetedSearchResponse,
} from '@/lib/explore-search'
import { getPlatformDescriptor, type PlatformId } from '@/lib/platforms'
import { isImeSafeEnter } from '@/lib/utils'
import type { JobTrack } from '@/app/preferences/components/job-track-types'
import ExploreAnalyticsPanel from './components/ExploreAnalyticsPanel'
import { DirectionExplorerDrawer, ExploreAiInsightContent } from './components/ExploreAiPanel'
import StarredJobsTab from './components/StarredJobsTab'

const DEFAULT_PREF_HINT: UserPreferenceHint = {
  homeCity: null,
  coreSkills: [],
  bonusSkills: [],
  preferredDistricts: [],
  expectedSalaryMinK: null,
  expectedSalaryMaxK: null,
  dimensionWeights: {},
}

type ExploreSortBy = 'relevance' | 'score' | 'salary' | 'latest'

function normalizeExpBucket(raw?: string | null): string {
  const s = (raw || '').trim()
  if (!s) return '未标注'
  if (s.includes('应届') || s.includes('在校') || s.includes('实习')) return '在校/应届'
  if (s.includes('不限') || s.includes('无经验')) return '经验不限'
  if (s.includes('1年以内') || s.includes('1年以下')) return '1年以内'
  if (s.includes('1-3') || s.includes('1年') || s.includes('2年')) return '1-3年'
  if (s.includes('3-5') || s.includes('3年') || s.includes('4年')) return '3-5年'
  if (s.includes('5-10') || s.includes('5年') || s.includes('6年') || s.includes('8年')) return '5-10年'
  if (s.includes('10年以上') || s.includes('10年')) return '10年以上'
  return '未标注'
}

function matchesExpFilter(raw: string | null | undefined, filter: string): boolean {
  if (!filter) return true
  const b = normalizeExpBucket(raw)
  switch (filter) {
    case 'fresh':
      return b === '在校/应届' || b === '经验不限'
    case 'lt1':
      return b === '在校/应届' || b === '经验不限' || b === '1年以内'
    case '1-3':
      return b === '1-3年'
    case '3-5':
      return b === '3-5年'
    case 'gt5':
      return b === '5-10年' || b === '10年以上'
    default:
      return true
  }
}

function matchesDegFilter(raw: string | null | undefined, filter: string): boolean {
  if (!filter) return true
  const b = normalizeDegBucket(raw)
  switch (filter) {
    case 'unlimited':
      return b === '学历不限'
    case 'highschool':
      return b === '高中/中专' || b === '学历不限'
    case 'college':
      return b === '大专' || b === '高中/中专' || b === '学历不限'
    case 'bachelor':
      return b === '本科'
    case 'master':
      return b === '硕士' || b === '博士'
    default:
      return true
  }
}

function gradeBadgeClass(grade?: string | null) {
  switch ((grade || '').toUpperCase()) {
    case 'S':
      return 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 border-emerald-500/30'
    case 'A':
      return 'bg-teal-500/15 text-teal-700 dark:text-teal-300 border-teal-500/30'
    case 'B':
      return 'bg-blue-500/15 text-blue-700 dark:text-blue-300 border-blue-500/30'
    case 'C':
      return 'bg-amber-500/15 text-amber-800 dark:text-amber-300 border-amber-500/30'
    case 'D':
      return 'bg-rose-500/15 text-rose-700 dark:text-rose-300 border-rose-500/30'
    default:
      return 'bg-slate-200/70 text-slate-600 dark:bg-white/10 dark:text-slate-300 border-slate-300/60'
  }
}

function ExplorePageContent() {
  const searchParams = useSearchParams()

  const [activeTab, setActiveTab] = useState<'search' | 'stars'>(() =>
    searchParams.get('tab') === 'stars' ? 'stars' : 'search'
  )

  // 搜索表单与环境就绪态
  const [company, setCompany] = useState('')
  const [role, setRole] = useState('')
  const [city, setCity] = useState('')
  const [selectedTrackId, setSelectedTrackId] = useState<number | null>(null)
  const [tracks, setTracks] = useState<JobTrack[]>([])
  const [prefHint, setPrefHint] = useState<UserPreferenceHint>(DEFAULT_PREF_HINT)

  const [readiness, setReadiness] = useState<PlatformReadinessDto[]>([])
  const [selectedLivePlatforms, setSelectedLivePlatforms] = useState<PlatformId[]>([])
  const [aiConfigured, setAiConfigured] = useState(false)
  const [starredCount, setStarredCount] = useState(0)
  const [starsRefreshTick, setStarsRefreshTick] = useState(0)

  // 折叠抽屉状态：默认全部收起，保证首屏零噪音直出岗位列表
  const [directionOpen, setDirectionOpen] = useState(false)
  const [insightPanelMode, setInsightPanelMode] = useState<'none' | 'charts' | 'ai'>('none')
  const [selfDescription, setSelfDescription] = useState('')
  const [includeResume, setIncludeResume] = useState(false)

  // 搜索结果与历史
  const [history, setHistory] = useState<SearchHistoryItemDto[]>([])
  const [searchingLocal, setSearchingLocal] = useState(false)
  const [searchingLive, setSearchingLive] = useState(false)
  const [searchResult, setSearchResult] = useState<TargetedSearchResponse | null>(null)
  const [hideOutsource, setHideOutsource] = useState(false)
  const [platformResultFilter, setPlatformResultFilter] = useState<string>('all')
  const [sortBy, setSortBy] = useState<ExploreSortBy>('relevance')
  const [minSalaryFilter, setMinSalaryFilter] = useState<string>('')
  const [expFilter, setExpFilter] = useState<string>('')
  const [degreeFilter, setDegreeFilter] = useState<string>('')
  const [ingestingKey, setIngestingKey] = useState<string | null>(null)
  const [notice, setNotice] = useState<{ success: boolean; text: string } | null>(null)

  // 原地复用完整 BossJobDetailDrawer
  const [drawerPlatform, setDrawerPlatform] = useState<PlatformId>('boss')
  const [drawerJob, setDrawerJob] = useState<BossJob | null>(null)
  const [drawerTrackId, setDrawerTrackId] = useState<number | null>(null)
  const [drawerTab, setDrawerTab] = useState<DrawerTab>('jd')
  const [fetchingOriginalJd, setFetchingOriginalJd] = useState(false)
  const [originalJdError, setOriginalJdError] = useState<string | null>(null)
  const [autoFetchSkipHint, setAutoFetchSkipHint] = useState<string | null>(null)
  const [updatingObsId, setUpdatingObsId] = useState<number | null>(null)
  const [deliveringId, setDeliveringId] = useState<number | null>(null)
  const drawerDelivery = useDrawerDelivery(drawerPlatform, drawerJob, drawerTrackId, () => {
    if (drawerJob) void openJobDetailById(drawerPlatform, drawerJob.id, drawerTrackId)
  })
  const [blacklistingCompany, setBlacklistingCompany] = useState<string | null>(null)
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()

  const lastUrlQuerySigRef = useRef<string | null>(null)
  const searchSeqRef = useRef(0)
  const drawerSeqRef = useRef(0)
  const selectedTrackIdRef = useRef<number | null>(selectedTrackId)
  selectedTrackIdRef.current = selectedTrackId
  const activeDrawerRef = useRef<{ platform: PlatformId; id: number; trackId: number | null } | null>(null)
  const autoFetchedJdRef = useRef<Set<string>>(new Set())
  const autoFetchPausedRef = useRef<
    Record<string, { reason: 'RISK_COOLDOWN' | 'QUOTA_EXHAUSTED'; day: string; untilMs: number } | undefined>
  >({})
  const inFlightJdFetchRef = useRef(false)
  const inFlightJdTargetRef = useRef<{ platform: PlatformId; id: number } | null>(null)
  const recentFetchedJdRef = useRef<Map<string, { item: BossJob; trackId: number | null; fetchedAt: number }>>(new Map())
  const pendingAutoFetchRef = useRef<{ platform: PlatformId; jobId: number; trackId: number | null; fromStar: boolean } | null>(null)

  const loadBootstrap = useCallback(async () => {
    try {
      const [platRes, histRes, trackRes, profRes] = await Promise.all([
        fetch(`${API_BASE}/api/scoring/explore/platforms`, { cache: 'no-store' }),
        fetch(`${API_BASE}/api/scoring/explore/history`, { cache: 'no-store' }),
        fetch(`${API_BASE}/api/tracks`, { cache: 'no-store' }),
        fetch(`${API_BASE}/api/scoring/profile`, { cache: 'no-store' }),
      ])
      const platData = await platRes.json().catch(() => ({}))
      if (platRes.ok && platData.success) {
        const list = (platData.platforms || []) as PlatformReadinessDto[]
        setReadiness(list)
        setAiConfigured(Boolean(platData.aiConfigured))
        if (typeof platData.starredCount === 'number') setStarredCount(platData.starredCount)
        setSelectedLivePlatforms((prev) =>
          prev.length > 0
            ? prev
            : list
                .filter((p) => p.supportsLiveSearch && p.readyForLiveSearch && p.platform !== 'wpin')
                .map((p) => p.platform)
        )
      }
      const histData = await histRes.json().catch(() => ({}))
      if (histRes.ok && histData.success && Array.isArray(histData.history)) {
        setHistory(histData.history)
      }
      const trackData = await trackRes.json().catch(() => ({}))
      if (trackRes.ok && trackData.success && Array.isArray(trackData.tracks)) {
        setTracks(trackData.tracks)
      }
      const profData = await profRes.json().catch(() => ({}))
      if (profRes.ok && profData.success && profData.profile) {
        const p = profData.profile
        setPrefHint({
          homeCity: p.homeCity ?? null,
          coreSkills: Array.isArray(p.coreSkills) ? p.coreSkills : [],
          bonusSkills: Array.isArray(p.bonusSkills) ? p.bonusSkills : [],
          preferredDistricts: Array.isArray(p.preferredDistricts) ? p.preferredDistricts : [],
          expectedSalaryMinK: p.expectedSalaryMinK ?? null,
          expectedSalaryMaxK: p.expectedSalaryMaxK ?? null,
          dimensionWeights: p.dimensionStars && typeof p.dimensionStars === 'object' ? p.dimensionStars : {},
        })
      }
    } catch {
      // ignore transient boot error
    }
  }, [])

  useEffect(() => {
    void loadBootstrap()
  }, [loadBootstrap])

  useEffect(() => {
    const onStarsChanged = (ev: Event) => {
      const custom = ev as CustomEvent<number | null>
      if (typeof custom.detail === 'number') {
        setStarredCount(custom.detail)
      }
      setStarsRefreshTick((t) => t + 1)
    }
    window.addEventListener(STARS_CHANGED_EVENT, onStarsChanged)
    return () => window.removeEventListener(STARS_CHANGED_EVENT, onStarsChanged)
  }, [])

  const executeSearch = useCallback(
    async (opts: {
      company: string
      role: string
      city: string
      trackId: number | null
      liveSearch: boolean
      platforms?: PlatformId[]
    }) => {
      const c = opts.company.trim()
      const r = opts.role.trim()
      if (!c && !r) {
        setNotice({ success: false, text: '请至少输入「公司名」或「岗位关键词」之一' })
        return
      }
      const livePlatforms = opts.liveSearch ? opts.platforms ?? selectedLivePlatforms : []
      if (opts.liveSearch && livePlatforms.length === 0) {
        setNotice({ success: false, text: '请先勾选至少 1 个就绪平台' })
        return
      }
      const seq = ++searchSeqRef.current
      setNotice(null)
      setSearchingLive(opts.liveSearch)
      setSearchingLocal(!opts.liveSearch)

      try {
        const res = await fetch(`${API_BASE}/api/scoring/explore/search`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            company: c,
            role: r,
            city: opts.city.trim(),
            trackId: opts.trackId,
            liveSearch: opts.liveSearch,
            platforms: livePlatforms,
            maxPerPlatform: 20,
          }),
        })
        const data = await res.json().catch(() => ({}))
        if (seq !== searchSeqRef.current) return
        if (res.ok && data.success && data.result) {
          const result = data.result as TargetedSearchResponse
          setSearchResult(result)
          const focusSingleLivePlatform =
            opts.liveSearch &&
            livePlatforms.length === 1 &&
            result.items.some((x) => x.platform === livePlatforms[0])
          setPlatformResultFilter(focusSingleLivePlatform ? livePlatforms[0] : 'all')
          setInsightPanelMode('none')
          if (Array.isArray(result.history)) setHistory(result.history)
        } else {
          setNotice({ success: false, text: data.message || '探索寻岗失败，请稍后重试' })
        }
      } catch {
        if (seq !== searchSeqRef.current) return
        setNotice({ success: false, text: '请求后端寻岗接口失败，请检查服务是否在线' })
      } finally {
        if (seq === searchSeqRef.current) {
          setSearchingLocal(false)
          setSearchingLive(false)
        }
      }
    },
    [selectedLivePlatforms]
  )

  useEffect(() => {
    const querySig = searchParams.toString()
    if (lastUrlQuerySigRef.current === querySig) return
    lastUrlQuerySigRef.current = querySig
    const qTab = searchParams.get('tab')
    const qComp = searchParams.get('company') || ''
    const qRole = searchParams.get('role') || ''
    const qCity = searchParams.get('city') || ''
    const autoLocal = searchParams.get('autoLocal') === '1'
    if (qTab === 'stars') setActiveTab('stars')
    else if (qTab === 'search' || autoLocal) setActiveTab('search')
    if (qComp || qRole || qCity) {
      setCompany(qComp)
      setRole(qRole)
      setCity(qCity)
      if (autoLocal && (qComp.trim() || qRole.trim())) {
        // 再次点击「找同岗」切到新参数时，主动关闭旧详情抽屉并立即按新参数检索
        drawerSeqRef.current += 1
        activeDrawerRef.current = null
        setDrawerJob(null)
        setDrawerTrackId(null)
        setFetchingOriginalJd(false)
        setOriginalJdError(null)
        void executeSearch({
          company: qComp,
          role: qRole,
          city: qCity,
          trackId: selectedTrackId,
          liveSearch: false,
        })
      }
    }
  }, [searchParams, executeSearch, selectedTrackId])

  const RECENT_FETCHED_JD_TTL_MS = 60 * 1000

  const resolveEffectiveTrackId = (explicitTrackId: number | null | undefined, job: BossJob | null | undefined) =>
    explicitTrackId ?? job?.bestTrackId ?? job?.trackScores?.[0]?.trackId ?? null

  const recordRecentFetchedJd = (
    targetPlatform: PlatformId,
    targetJobId: number,
    fetched: BossJob,
    reqTrackId: number | null
  ) => {
    if (!fetched.jobDescription || !fetched.jobDescription.trim()) return
    const now = Date.now()
    const cache = recentFetchedJdRef.current
    for (const [k, v] of cache.entries()) {
      if (now - v.fetchedAt > RECENT_FETCHED_JD_TTL_MS) {
        cache.delete(k)
      }
    }
    cache.set(`${targetPlatform}:${targetJobId}`, {
      item: fetched,
      trackId: resolveEffectiveTrackId(reqTrackId, fetched),
      fetchedAt: now,
    })
    if (cache.size > 24) {
      const oldestKey = cache.keys().next().value
      if (oldestKey) cache.delete(oldestKey)
    }
  }

  const mergeRecentFetchedJdIfNeeded = (
    targetPlatform: PlatformId,
    loaded: BossJob,
    resolvedTrackId: number | null
  ): { item: BossJob; needsLocalScoreRefresh: boolean } => {
    if (loaded.jobDescription && loaded.jobDescription.trim().length > 0) {
      return { item: loaded, needsLocalScoreRefresh: false }
    }
    const reqKey = `${targetPlatform}:${loaded.id}`
    const cached = recentFetchedJdRef.current.get(reqKey)
    if (!cached || Date.now() - cached.fetchedAt > RECENT_FETCHED_JD_TTL_MS) {
      if (cached) recentFetchedJdRef.current.delete(reqKey)
      return { item: loaded, needsLocalScoreRefresh: false }
    }
    if (!cached.item.jobDescription || !cached.item.jobDescription.trim()) {
      return { item: loaded, needsLocalScoreRefresh: false }
    }
    if (cached.trackId === resolvedTrackId) {
      return {
        item: {
          ...cached.item,
          starred: loaded.starred ?? cached.item.starred,
          starredAt: loaded.starredAt ?? cached.item.starredAt,
        },
        needsLocalScoreRefresh: false,
      }
    }
    // 跨方向共享 JD 正文但严禁覆盖当前方向评分，随后静默重读一次本地推荐分（0 次外网请求）
    return {
      item: {
        ...loaded,
        jobDescription: cached.item.jobDescription,
        platformClosed: cached.item.platformClosed ?? loaded.platformClosed,
        observationStatus: cached.item.observationStatus ?? loaded.observationStatus,
      },
      needsLocalScoreRefresh: true,
    }
  }

  const refreshLocalDrawerScoreForTrack = useCallback(
    async (targetPlatform: PlatformId, rowId: number, expectedTrackId: number | null) => {
      try {
        const sp = new URLSearchParams()
        if (expectedTrackId != null && expectedTrackId > 0) sp.set('trackId', String(expectedTrackId))
        const res = await fetch(
          `${API_BASE}/api/scoring/${targetPlatform}/recommendations/${rowId}${sp.toString() ? `?${sp}` : ''}`,
          { cache: 'no-store' }
        )
        const data = await res.json().catch(() => ({}))
        if (!res.ok || !data.success || !data.item) return
        const cur = activeDrawerRef.current
        if (!cur || cur.platform !== targetPlatform || cur.id !== rowId || cur.trackId !== expectedTrackId) {
          return
        }
        setDrawerJob(data.item as BossJob)
      } catch {
        // 静默刷新失败不打断用户查看已加载的 JD 正文
      }
    },
    []
  )

  const openJobDetailById = useCallback(
    async (platform: PlatformId, rowId: number, trackId?: number | null, initialTab: DrawerTab = 'jd') => {
      const seq = ++drawerSeqRef.current
      try {
        const sp = new URLSearchParams()
        if (trackId) sp.set('trackId', String(trackId))
        const res = await fetch(
          `${API_BASE}/api/scoring/${platform}/recommendations/${rowId}${sp.toString() ? `?${sp}` : ''}`,
          { cache: 'no-store' }
        )
        const data = await res.json().catch(() => ({}))
        if (seq !== drawerSeqRef.current) return
        if (res.ok && data.success && data.item) {
          const loaded = data.item as BossJob
          const resolvedTrackId = resolveEffectiveTrackId(trackId, loaded)
          const merged = mergeRecentFetchedJdIfNeeded(platform, loaded, resolvedTrackId)
          activeDrawerRef.current = { platform, id: loaded.id, trackId: resolvedTrackId }
          setDrawerPlatform(platform)
          setDrawerJob(merged.item)
          setDrawerTrackId(resolvedTrackId)
          setDrawerTab(initialTab)
          const matchingInFlight =
            inFlightJdTargetRef.current?.platform === platform &&
            inFlightJdTargetRef.current?.id === loaded.id
          setFetchingOriginalJd(Boolean(matchingInFlight))
          setOriginalJdError(null)
          setAutoFetchSkipHint(null)
          if (merged.needsLocalScoreRefresh) {
            void refreshLocalDrawerScoreForTrack(platform, loaded.id, resolvedTrackId)
          }
        } else {
          setNotice({ success: false, text: data.message || '加载岗位详情失败' })
        }
      } catch {
        if (seq !== drawerSeqRef.current) return
        setNotice({ success: false, text: '加载岗位详情失败，请检查后端连接' })
      }
    },
    [refreshLocalDrawerScoreForTrack]
  )

  const handleIngestOrToggleStar = async (item: ExploreJobItemDto, openDrawerAfter = false) => {
    const ck = `${item.platform}|${item.jobKey}`
    if (ingestingKey === ck) return
    setIngestingKey(ck)
    try {
      if (item.localExists && item.localRowId) {
        if (openDrawerAfter) {
          await openJobDetailById(item.platform, item.localRowId, selectedTrackId)
          return
        }
        const nextStar = !item.starred
        const res = await fetch(`${API_BASE}/api/scoring/stars/toggle`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            platform: item.platform,
            sourceRowId: item.localRowId,
            jobKey: item.jobKey,
            starred: nextStar,
            trackId: selectedTrackId,
          }),
        })
        const data = await res.json().catch(() => ({}))
        if (res.ok && data.success) {
          setSearchResult((prev) =>
            prev
              ? {
                  ...prev,
                  items: prev.items.map((x) =>
                    x.platform === item.platform && x.jobKey === item.jobKey
                      ? { ...x, starred: nextStar }
                      : x
                  ),
                }
              : prev
          )
          if (typeof data.starredCount === 'number') {
            setStarredCount(data.starredCount)
            notifyStarsChanged(data.starredCount)
          } else {
            notifyStarsChanged()
          }
          setNotice({ success: true, text: data.message || (nextStar ? '已加入「我关注的岗位」' : '已取消关注') })
          if (nextStar && item.platform !== 'soe' && !item.hasFullJd) {
            void triggerExploreAutoFetchJd(item.platform, item.localRowId, selectedTrackId, { fromStar: true })
          }
        } else {
          setNotice({ success: false, text: data.message || '更新星标状态失败' })
        }
        return
      }

      const openSeq = openDrawerAfter ? ++drawerSeqRef.current : 0
      const res = await fetch(`${API_BASE}/api/scoring/stars/ingest`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          candidate: item,
          trackId: selectedTrackId,
          searchKeyword: searchResult?.searchQueryText || [company, role].filter(Boolean).join(' '),
          star: !openDrawerAfter ? true : item.starred,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.sourceRowId) {
        const newRowId = Number(data.sourceRowId)
        const rec = data.recommendation as BossJob | null
        const nowStarred = Boolean(data.starred)
        setSearchResult((prev) =>
          prev
            ? {
                ...prev,
                items: prev.items.map((x) =>
                  x.platform === item.platform && x.jobKey === item.jobKey
                    ? {
                        ...x,
                        localExists: true,
                        localRowId: newRowId,
                        starred: nowStarred || x.starred,
                        localScore: rec?.preScreen?.totalScore ?? x.previewScore,
                        localGrade: rec?.preScreen?.grade ?? x.previewGrade,
                      }
                    : x
                ),
              }
            : prev
        )
        if (typeof data.starredCount === 'number') {
          setStarredCount(data.starredCount)
          notifyStarsChanged(data.starredCount)
        }
        if (openDrawerAfter) {
          if (openSeq !== drawerSeqRef.current) return
          if (rec) {
            const resolvedTrackId = resolveEffectiveTrackId(selectedTrackId, rec)
            const merged = mergeRecentFetchedJdIfNeeded(item.platform, rec, resolvedTrackId)
            activeDrawerRef.current = { platform: item.platform, id: rec.id, trackId: resolvedTrackId }
            setDrawerPlatform(item.platform)
            setDrawerJob(merged.item)
            setDrawerTrackId(resolvedTrackId)
            setDrawerTab('jd')
            const matchingInFlight =
              inFlightJdTargetRef.current?.platform === item.platform &&
              inFlightJdTargetRef.current?.id === rec.id
            setFetchingOriginalJd(Boolean(matchingInFlight))
            setOriginalJdError(null)
            setAutoFetchSkipHint(null)
            if (merged.needsLocalScoreRefresh) {
              void refreshLocalDrawerScoreForTrack(item.platform, rec.id, resolvedTrackId)
            }
          } else {
            await openJobDetailById(item.platform, newRowId, selectedTrackId)
          }
        } else {
          setNotice({ success: true, text: data.message || '已收录并加入「我关注的岗位」' })
          const recHasJd = Boolean(rec?.jobDescription && rec.jobDescription.trim().length > 0)
          if (nowStarred && item.platform !== 'soe' && !recHasJd && !item.hasFullJd) {
            void triggerExploreAutoFetchJd(item.platform, newRowId, selectedTrackId, { fromStar: true })
          }
        }
      } else {
        setNotice({ success: false, text: data.message || '收录岗位失败' })
      }
    } catch {
      setNotice({ success: false, text: '操作失败，请检查后端连接' })
    } finally {
      setIngestingKey(null)
    }
  }

  const formatExploreAutoSkipHint = (reason: string, fallback?: string) => {
    switch (reason) {
      case 'NOT_ONLINE':
        return '当前平台尚未在线，暂未自动补拉；确认登录后重开详情或点下方按钮即可拉取'
      case 'BROWSER_BUSY':
      case 'SYNC_RUNNING':
        return '后台正在执行巡检或同步，本次自动补拉已避让；稍后重开详情或点下方按钮可立即拉取'
      case 'QUOTA_EXHAUSTED':
        return '今日详情与收藏保底配额已用完，可点下方按钮按需拉取或明日再试'
      case 'RISK_COOLDOWN':
        return '平台正处于风控保护冷却期，已自动跳过补拉'
      default:
        return fallback || '暂未自动补拉，可点击下方按钮手动拉取原岗 JD'
    }
  }

  const RISK_COOLDOWN_AUTO_PAUSE_MS = 15 * 60 * 1000

  const getLocalCalendarDay = (nowMs = Date.now()) => {
    const d = new Date(nowMs)
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
  }

  const isExploreAutoFetchPaused = (targetPlatform: string, nowMs = Date.now()) => {
    const state = autoFetchPausedRef.current[targetPlatform]
    if (!state) return false
    if (state.reason === 'QUOTA_EXHAUSTED') {
      if (getLocalCalendarDay(nowMs) !== state.day) {
        delete autoFetchPausedRef.current[targetPlatform]
        return false
      }
      return true
    }
    if (nowMs >= state.untilMs) {
      delete autoFetchPausedRef.current[targetPlatform]
      return false
    }
    return true
  }

  const pauseExploreAutoFetch = (targetPlatform: string, reason: 'RISK_COOLDOWN' | 'QUOTA_EXHAUSTED') => {
    const nowMs = Date.now()
    autoFetchPausedRef.current[targetPlatform] = {
      reason,
      day: getLocalCalendarDay(nowMs),
      untilMs: reason === 'RISK_COOLDOWN' ? nowMs + RISK_COOLDOWN_AUTO_PAUSE_MS : Number.MAX_SAFE_INTEGER,
    }
  }

  const triggerExploreAutoFetchJd = (
    targetPlatform: PlatformId,
    targetJobId: number,
    targetTrackId: number | null,
    opts?: { fromStar?: boolean }
  ) => {
    if (targetPlatform === 'soe' || isExploreAutoFetchPaused(targetPlatform)) return
    const key = `${targetPlatform}:${targetJobId}`
    if (autoFetchedJdRef.current.has(key)) return
    if (inFlightJdFetchRef.current) {
      pendingAutoFetchRef.current = {
        platform: targetPlatform,
        jobId: targetJobId,
        trackId: targetTrackId,
        fromStar: Boolean(opts?.fromStar),
      }
      return
    }
    autoFetchedJdRef.current.add(key)
    void runExploreFetchJd(targetPlatform, targetJobId, targetTrackId, { auto: true })
  }

  const runExploreFetchJd = async (
    targetPlatform: PlatformId,
    targetJobId: number,
    targetTrackId: number | null,
    options?: { auto?: boolean }
  ) => {
    if (targetPlatform === 'soe') return
    const isAuto = Boolean(options?.auto)
    const reqKey = `${targetPlatform}:${targetJobId}`
    if (inFlightJdFetchRef.current) {
      if (isAuto) {
        pendingAutoFetchRef.current = {
          platform: targetPlatform,
          jobId: targetJobId,
          trackId: targetTrackId,
          fromStar: false,
        }
      }
      return
    }
    // 以当前实际打开的 (platform, id) 判断归属：点星标后立刻点开同一岗位抽屉也能无缝承接正在进行的补抓结果，同时杜绝跨岗位串写
    const isMatchingOpenDrawer = () =>
      activeDrawerRef.current?.platform === targetPlatform &&
      activeDrawerRef.current?.id === targetJobId

    inFlightJdFetchRef.current = true
    inFlightJdTargetRef.current = { platform: targetPlatform, id: targetJobId }
    if (isMatchingOpenDrawer()) {
      setFetchingOriginalJd(true)
      setOriginalJdError(null)
      setAutoFetchSkipHint(null)
    }
    try {
      const qs = new URLSearchParams()
      if (targetTrackId != null && targetTrackId > 0) qs.set('trackId', String(targetTrackId))
      if (isAuto) qs.set('auto', 'true')
      const sp = qs.toString() ? `?${qs.toString()}` : ''
      const res = await fetch(
        `${API_BASE}/api/scoring/${targetPlatform}/jobs/${targetJobId}/fetch-jd${sp}`,
        { method: 'POST' }
      )
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.autoSkipped) {
        const reason = String(data.skipReason || '')
        if (reason === 'RISK_COOLDOWN' || reason === 'QUOTA_EXHAUSTED') {
          pauseExploreAutoFetch(targetPlatform, reason)
          autoFetchedJdRef.current.delete(reqKey)
        } else if (reason === 'NOT_ONLINE' || reason === 'BROWSER_BUSY' || reason === 'SYNC_RUNNING') {
          autoFetchedJdRef.current.delete(reqKey)
        }
        if (isMatchingOpenDrawer()) {
          setAutoFetchSkipHint(formatExploreAutoSkipHint(reason, typeof data.message === 'string' ? data.message : undefined))
        }
        return
      }
      if (res.ok && data.success) {
        if (isAuto) {
          delete autoFetchPausedRef.current[targetPlatform]
        }
        if (data.item) {
          const fetched = data.item as BossJob
          const fetchedTrackId = resolveEffectiveTrackId(targetTrackId, fetched)
          recordRecentFetchedJd(targetPlatform, fetched.id, fetched, targetTrackId)
          if (isMatchingOpenDrawer()) {
            const curTrackId = activeDrawerRef.current?.trackId ?? null
            if (curTrackId === fetchedTrackId) {
              setDrawerJob(fetched)
            } else {
              // 跨方向禁止覆盖当前方向的评分与分析，仅共享 JD 正文并静默刷新当前方向的本地重算分
              setDrawerJob((prev) =>
                prev &&
                prev.id === fetched.id &&
                activeDrawerRef.current?.platform === targetPlatform &&
                activeDrawerRef.current?.trackId === curTrackId
                  ? {
                      ...prev,
                      jobDescription: fetched.jobDescription ?? prev.jobDescription,
                      location: fetched.location ?? prev.location,
                      district: fetched.district ?? prev.district,
                      experience: fetched.experience ?? prev.experience,
                      degree: fetched.degree ?? prev.degree,
                      hrName: fetched.hrName ?? prev.hrName,
                      hrPosition: fetched.hrPosition ?? prev.hrPosition,
                      hrActiveStatus: fetched.hrActiveStatus ?? prev.hrActiveStatus,
                      platformClosed: fetched.platformClosed ?? prev.platformClosed,
                      observationStatus: fetched.observationStatus ?? prev.observationStatus,
                      linkInvalid: fetched.linkInvalid !== undefined ? fetched.linkInvalid : prev.linkInvalid,
                      linkInvalidNote: fetched.linkInvalidNote !== undefined ? fetched.linkInvalidNote : prev.linkInvalidNote,
                      linkFallback: fetched.linkFallback !== undefined ? fetched.linkFallback : prev.linkFallback,
                      fallbackExternalUrl: fetched.fallbackExternalUrl !== undefined ? fetched.fallbackExternalUrl : prev.fallbackExternalUrl,
                    }
                  : prev
              )
              void refreshLocalDrawerScoreForTrack(targetPlatform, fetched.id, curTrackId)
            }
          }
          setSearchResult((prev) => {
            if (!prev) return prev
            const sameListTrack =
              (selectedTrackIdRef.current ?? null) === (targetTrackId ?? null) &&
              (prev.trackId ?? null) === (targetTrackId ?? null)
            const nextItems = prev.items.map((x) =>
              x.platform === targetPlatform &&
              (x.localRowId === fetched.id || (Boolean(fetched.jobKey) && x.jobKey === fetched.jobKey))
                ? {
                    ...x,
                    jobDescription: fetched.jobDescription ?? x.jobDescription,
                    degree: fetched.degree !== undefined ? fetched.degree : x.degree,
                    experience: fetched.experience !== undefined ? fetched.experience : x.experience,
                    location: fetched.location !== undefined ? fetched.location : x.location,
                    linkInvalid: fetched.linkInvalid !== undefined ? fetched.linkInvalid : x.linkInvalid,
                    linkInvalidNote: fetched.linkInvalidNote !== undefined ? fetched.linkInvalidNote : x.linkInvalidNote,
                    linkFallback: fetched.linkFallback !== undefined ? fetched.linkFallback : x.linkFallback,
                    fallbackExternalUrl: fetched.fallbackExternalUrl !== undefined ? fetched.fallbackExternalUrl : x.fallbackExternalUrl,
                    hasFullJd: Boolean(fetched.jobDescription && fetched.jobDescription.trim().length > 0) || x.hasFullJd,
                    localScore: sameListTrack ? (fetched.preScreen?.totalScore ?? x.localScore) : x.localScore,
                    localGrade: sameListTrack ? (fetched.preScreen?.grade ?? x.localGrade) : x.localGrade,
                  }
                : x
            )
            const jdCoverage = nextItems.filter((it) => it.hasFullJd).length
            return {
              ...prev,
              items: nextItems,
              analytics: prev.analytics
                ? {
                    ...prev.analytics,
                    jdCoverageCount: jdCoverage,
                    degreeBuckets: rebuildDegreeBuckets(nextItems),
                  }
                : prev.analytics,
            }
          })
        }
        if (isMatchingOpenDrawer()) {
          if (data.linkInvalid) {
            setOriginalJdError(data.message || '原平台链接返回 404（页面不存在），未能确认停招，请前往原平台核对')
            setNotice({ success: false, text: data.message || '原平台链接返回 404（页面不存在），已切换为平台核对入口' })
          } else {
            setNotice({ success: true, text: data.message || '已拉取完整 JD 并重算评分' })
          }
        }
        setStarsRefreshTick((t) => t + 1)
      } else {
        const errText = String(data.message || '拉取原岗 JD 失败')
        if (/安全验证|滑块|风控/.test(errText)) {
          pauseExploreAutoFetch(targetPlatform, 'RISK_COOLDOWN')
          if (isAuto) {
            autoFetchedJdRef.current.delete(reqKey)
          }
        } else if (isAuto && /未登录|登录.*失效|重新登录/.test(errText)) {
          autoFetchedJdRef.current.delete(reqKey)
        }
        if (!isAuto && isMatchingOpenDrawer()) {
          setOriginalJdError(errText)
        } else if (isAuto && isMatchingOpenDrawer() && /未登录|登录.*失效|重新登录/.test(errText)) {
          setAutoFetchSkipHint(formatExploreAutoSkipHint('NOT_ONLINE'))
        }
      }
    } catch {
      if (!isAuto && isMatchingOpenDrawer()) {
        setOriginalJdError('拉取原岗 JD 失败，请检查后端服务状态')
      }
    } finally {
      inFlightJdFetchRef.current = false
      inFlightJdTargetRef.current = null
      if (isMatchingOpenDrawer()) {
        setFetchingOriginalJd(false)
      }
      const pending = pendingAutoFetchRef.current
      pendingAutoFetchRef.current = null
      if (pending && (pending.platform !== targetPlatform || pending.jobId !== targetJobId)) {
        const cur = activeDrawerRef.current
        const stillOpenTarget = cur != null && cur.platform === pending.platform && cur.id === pending.jobId
        if (stillOpenTarget || pending.fromStar) {
          void triggerExploreAutoFetchJd(pending.platform, pending.jobId, pending.trackId, { fromStar: pending.fromStar })
        }
      }
    }
  }

  const handleDrawerFetchJd = async () => {
    if (!drawerJob || inFlightJdFetchRef.current) return
    await runExploreFetchJd(drawerPlatform, drawerJob.id, drawerTrackId, { auto: false })
  }

  // 在探索寻岗 / 「我关注的岗位」点开缺 JD 的关注或平台收藏岗时自动静默后台补拉一次
  useEffect(() => {
    if (!drawerJob || drawerPlatform === 'soe') return
    const hasJd = Boolean(drawerJob.jobDescription && drawerJob.jobDescription.trim().length > 0)
    if (hasJd) return
    const isFavOrStarred = Boolean(drawerJob.starred || (drawerJob.platformFavorite ?? (drawerJob.sourceType === 'PLATFORM_FAVORITE')))
    if (!isFavOrStarred) return
    const isClosed =
      Boolean(drawerJob.platformClosed) ||
      drawerJob.observationStatus === 'CLOSED_CONFIRMED' ||
      Boolean(drawerJob.userArchived) ||
      Boolean(drawerJob.linkInvalid)
    if (isClosed) return
    void triggerExploreAutoFetchJd(drawerPlatform, drawerJob.id, drawerTrackId)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [drawerPlatform, drawerJob?.id, drawerJob?.jobDescription, drawerJob?.starred, drawerJob?.platformFavorite, drawerJob?.sourceType, drawerJob?.linkInvalid])

  const handleDrawerMarkDelivered = async (job: BossJob) => {
    if (deliveringId != null) return
    const targetPlatform = drawerPlatform
    setDeliveringId(job.id)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/${targetPlatform}/jobs/${job.id}/mark-delivered`, {
        method: 'POST',
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setDrawerJob((prev) =>
          prev && prev.id === job.id && activeDrawerRef.current?.platform === targetPlatform
            ? { ...prev, deliveryStatus: '已投递', tracker: data.tracker ?? prev.tracker }
            : prev
        )
        setSearchResult((prev) =>
          prev
            ? {
                ...prev,
                items: prev.items.map((x) =>
                  x.platform === targetPlatform &&
                  (x.localRowId === job.id || (Boolean(job.jobKey) && x.jobKey === job.jobKey))
                    ? { ...x, localDeliveryStatus: '已投递' }
                    : x
                ),
              }
            : prev
        )
        setNotice({ success: true, text: data.message || '已标记为已投递并加入「面试与 Offer」' })
        setStarsRefreshTick((t) => t + 1)
      } else {
        setNotice({ success: false, text: data.message || '标记已投递失败' })
      }
    } finally {
      setDeliveringId(null)
    }
  }

  const handleDrawerUnmarkDelivered = async (job: BossJob) => {
    if (deliveringId != null) return
    const targetPlatform = drawerPlatform
    setDeliveringId(job.id)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/${targetPlatform}/jobs/${job.id}/unmark-delivered`, {
        method: 'POST',
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setDrawerJob((prev) =>
          prev && prev.id === job.id && activeDrawerRef.current?.platform === targetPlatform
            ? { ...prev, deliveryStatus: '未投递', tracker: data.trackerRemoved ? null : prev.tracker }
            : prev
        )
        setSearchResult((prev) =>
          prev
            ? {
                ...prev,
                items: prev.items.map((x) =>
                  x.platform === targetPlatform &&
                  (x.localRowId === job.id || (Boolean(job.jobKey) && x.jobKey === job.jobKey))
                    ? { ...x, localDeliveryStatus: '未投递' }
                    : x
                ),
              }
            : prev
        )
        setNotice({ success: true, text: data.message || '已撤销标记并恢复为未投递' })
        setStarsRefreshTick((t) => t + 1)
      } else {
        setNotice({ success: false, text: data.message || '撤销标记失败' })
      }
    } finally {
      setDeliveringId(null)
    }
  }

  const handleDrawerToggleStar = async (
    target: BossJob,
    nextStarred: boolean,
    explicitTrackId?: number | null
  ) => {
    const targetPlatform = drawerPlatform
    const effectiveTrackId = explicitTrackId ?? drawerTrackId
    const res = await fetch(`${API_BASE}/api/scoring/stars/toggle`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        platform: targetPlatform,
        sourceRowId: target.id,
        jobKey: target.jobKey,
        starred: nextStarred,
        trackId: effectiveTrackId,
      }),
    })
    const data = await res.json().catch(() => ({}))
    if (!res.ok || !data.success) {
      throw new Error(data.message || '更新星标状态失败')
    }
    const nextStarredAt = nextStarred ? new Date().toISOString() : null
    setDrawerJob((prev) =>
      prev && prev.id === target.id && activeDrawerRef.current?.platform === targetPlatform
        ? { ...prev, starred: nextStarred, starredAt: nextStarredAt }
        : prev
    )
    setSearchResult((prev) =>
      prev
        ? {
            ...prev,
            items: prev.items.map((x) =>
              x.platform === targetPlatform &&
              (x.localRowId === target.id || (Boolean(target.jobKey) && x.jobKey === target.jobKey))
                ? { ...x, starred: nextStarred, starredAt: nextStarredAt }
                : x
            ),
          }
        : prev
    )
    if (typeof data.starredCount === 'number') {
      setStarredCount(data.starredCount)
      notifyStarsChanged(data.starredCount)
    } else {
      notifyStarsChanged()
    }
    setStarsRefreshTick((t) => t + 1)
    setNotice({
      success: true,
      text: data.message || (nextStarred ? '已加入「我关注的岗位」' : '已取消关注'),
    })
  }

  const handleDrawerToggleIgnore = async (job: BossJob) => {
    if (updatingObsId != null) return
    const targetPlatform = drawerPlatform
    const isIgnored = Boolean(job.userIgnored) || job.observationStatus === 'IGNORED'
    const nextStatus = isIgnored ? 'ACTIVE' : 'IGNORED'
    setUpdatingObsId(job.id)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/${targetPlatform}/jobs/${job.id}/observation-status`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ status: nextStatus }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setDrawerJob((prev) =>
          prev && prev.id === job.id && activeDrawerRef.current?.platform === targetPlatform
            ? { ...prev, userIgnored: nextStatus === 'IGNORED', observationStatus: nextStatus }
            : prev
        )
        setSearchResult((prev) =>
          prev
            ? {
                ...prev,
                items: prev.items.map((x) =>
                  x.platform === targetPlatform &&
                  (x.localRowId === job.id || (Boolean(job.jobKey) && x.jobKey === job.jobKey))
                    ? { ...x, localIgnored: nextStatus === 'IGNORED', localObservationStatus: nextStatus }
                    : x
                ),
              }
            : prev
        )
        setStarsRefreshTick((t) => t + 1)
      }
    } finally {
      setUpdatingObsId(null)
    }
  }

  const handleDrawerBlacklistCompany = async (companyName?: string) => {
    if (!companyName || blacklistingCompany) return
    setBlacklistingCompany(companyName)
    try {
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ type: 'company', value: companyName }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success !== false) {
        setNotice({ success: true, text: `已将「${companyName}」加入全局黑名单` })
      } else {
        setNotice({ success: false, text: data.message || `加入黑名单失败（HTTP ${res.status}）` })
      }
    } finally {
      setBlacklistingCompany(null)
    }
  }

  const handleDrawerQueueAiDeep = (jobs: BossJob[], forceRefreshCompany = false, explicitTrackId?: number | null) => {
    const target = jobs[0]
    if (!target) return
    const targetPlatform = drawerPlatform
    confirmAiAction({
      title: '确认送入 AI 深度研判',
      description: `将对「${target.companyName || ''} · ${target.jobName || ''}」执行联网背调与 AI 深度评估，完成后可在抽屉「AI 深度报告」查看。`,
      confirmLabel: '加入 AI 研判',
      onConfirm: async () => {
        try {
          const res = await fetch(`${API_BASE}/api/scoring/analysis/tasks`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              platform: targetPlatform,
              jobIds: [target.id],
              forceRefreshCompany,
              trackId: explicitTrackId ?? drawerTrackId ?? null,
            }),
          })
          const data = await res.json().catch(() => ({}))
          if (res.ok && data.success) {
            setNotice({ success: true, text: '已加入 AI 深度研判队列，请稍候在抽屉中查看报告' })
          } else {
            setNotice({ success: false, text: data.message || '加入 AI 深度研判队列失败' })
          }
        } catch {
          setNotice({ success: false, text: '加入 AI 深度研判队列失败' })
        }
      },
    })
  }

  const handleDeleteHistory = async (id: number) => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/explore/history/${id}`, { method: 'DELETE' })
      const data = await res.json().catch(() => ({}))
      if (res.ok && Array.isArray(data.history)) setHistory(data.history)
    } catch {}
  }

  const handleClearHistory = async () => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/explore/history`, { method: 'DELETE' })
      if (res.ok) setHistory([])
    } catch {}
  }

  const handleSampleJdsFetched = (
    resp: SampleJdFetchResponse,
    reqTrackId?: number | null,
    reqGeneratedAt?: string | null
  ) => {
    const jdMap = new Map<
      string,
      {
        jd: string
        rowId?: number | null
        degree?: string | null
        localScore?: number | null
        localGrade?: string | null
      }
    >()
    for (const r of resp.results || []) {
      if (r.fetched && r.jobDescription) {
        jdMap.set(`${r.platform}|${r.jobKey}`, {
          jd: r.jobDescription,
          rowId: r.localRowId,
          degree: r.degree,
          localScore: r.localScore,
          localGrade: r.localGrade,
        })
      }
    }
    if (jdMap.size === 0) return
    setSearchResult((prev) => {
      if (!prev) return prev
      // 正文与有效学历为岗位固有信息可共享，但求职方向评分严格按当前方向、列表归属方向与搜索批次隔离，防止跨方向串分
      const sameListTrack =
        (selectedTrackIdRef.current ?? null) === (reqTrackId ?? null) &&
        (prev.trackId ?? null) === (reqTrackId ?? null)
      const sameSearchBatch = !reqGeneratedAt || (prev.generatedAt ?? null) === reqGeneratedAt
      const canApplyTrackScore = sameListTrack && sameSearchBatch
      const nextItems = prev.items.map((it) => {
        const hit = jdMap.get(`${it.platform}|${it.jobKey}`)
        return hit
          ? {
              ...it,
              jobDescription: hit.jd,
              degree: hit.degree !== undefined ? hit.degree : it.degree,
              hasFullJd: true,
              localExists: true,
              localRowId: hit.rowId ?? it.localRowId,
              localScore: canApplyTrackScore ? (hit.localScore ?? it.localScore) : it.localScore,
              localGrade: canApplyTrackScore ? (hit.localGrade ?? it.localGrade) : it.localGrade,
            }
          : it
      })
      const jdCoverage = nextItems.filter((x) => x.hasFullJd).length
      return {
        ...prev,
        items: nextItems,
        analytics: prev.analytics
          ? {
              ...prev.analytics,
              jdCoverageCount: jdCoverage,
              degreeBuckets: rebuildDegreeBuckets(nextItems),
            }
          : prev.analytics,
      }
    })
  }

  // 支持实时查找的 7 个平台复选框（商业与区域平台走受控只读页签，央国企走免登录公开 HTTP 第 1 页）
  const liveCapablePlatforms = useMemo(
    () => readiness.filter((p) => p.supportsLiveSearch),
    [readiness]
  )

  // 仅统计实际命中的平台，用于结果卡片顶部轻筛选
  const hitPlatforms = useMemo(() => {
    const counts = new Map<PlatformId, number>()
    for (const it of searchResult?.items || []) {
      counts.set(it.platform, (counts.get(it.platform) || 0) + 1)
    }
    return Array.from(counts.entries()).map(([platform, count]) => ({
      platform,
      count,
      desc: getPlatformDescriptor(platform),
    }))
  }, [searchResult])

  // 提取实时查询中跳过或异常（未登录/风控冷却/验证/失败/跳过）的平台提醒
  const liveErrorStatuses = useMemo(
    () =>
      (searchResult?.platformStatuses || []).filter(
        (st) =>
          st.status === 'SKIPPED' ||
          st.status === 'ERROR' ||
          st.status === 'VERIFY_REQUIRED' ||
          st.status === 'NOT_LOGGED_IN' ||
          st.status === 'RISK_COOLDOWN'
      ),
    [searchResult]
  )

  // 实时搜已正常返回（成功）的平台，用于展示清晰的实时拉取完成反馈
  const liveDoneStatuses = useMemo(
    () => (searchResult?.platformStatuses || []).filter((st) => st.status === 'SUCCESS'),
    [searchResult]
  )

  const hasActiveResultFilters =
    platformResultFilter !== 'all' ||
    Boolean(minSalaryFilter) ||
    Boolean(expFilter) ||
    Boolean(degreeFilter) ||
    hideOutsource ||
    sortBy !== 'relevance'

  const resetResultFilters = () => {
    setPlatformResultFilter('all')
    setMinSalaryFilter('')
    setExpFilter('')
    setDegreeFilter('')
    setHideOutsource(false)
    setSortBy('relevance')
  }

  const filteredItems = useMemo(() => {
    const list = searchResult?.items || []
    const minK = minSalaryFilter ? Number(minSalaryFilter) : 0
    const filtered = list.filter((it) => {
      if (hideOutsource && it.outsourceSuspect) return false
      if (platformResultFilter !== 'all' && it.platform !== platformResultFilter) return false
      if (minK > 0 && (it.parsedSalaryMedianK == null || it.parsedSalaryMedianK < minK)) return false
      if (!matchesExpFilter(it.experience, expFilter)) return false
      if (!matchesDegFilter(it.degree, degreeFilter)) return false
      return true
    })
    if (sortBy === 'relevance') return filtered
    return [...filtered].sort((a, b) => {
      if (sortBy === 'score') {
        const sa = a.localScore ?? a.previewScore ?? -1
        const sb = b.localScore ?? b.previewScore ?? -1
        if (sb !== sa) return sb - sa
      } else if (sortBy === 'salary') {
        const ma = a.parsedSalaryMedianK ?? -1
        const mb = b.parsedSalaryMedianK ?? -1
        if (mb !== ma) return mb - ma
      } else if (sortBy === 'latest') {
        const ta = a.sourceOrigin === 'LIVE' ? '9999-12-31' : (a.localLastSeenAt || a.localFirstSeenAt || '')
        const tb = b.sourceOrigin === 'LIVE' ? '9999-12-31' : (b.localLastSeenAt || b.localFirstSeenAt || '')
        if (tb !== ta) return tb.localeCompare(ta)
      }
      return (b.relevanceRank ?? 0) - (a.relevanceRank ?? 0)
    })
  }, [searchResult, hideOutsource, platformResultFilter, minSalaryFilter, expFilter, degreeFilter, sortBy])

  const toggleLivePlatform = (pid: PlatformId) => {
    setSelectedLivePlatforms((prev) =>
      prev.includes(pid) ? prev.filter((x) => x !== pid) : [...prev, pid]
    )
  }

  const selectedTrackName = useMemo(() => {
    if (!selectedTrackId) return '默认方向'
    return tracks.find((t) => t.id === selectedTrackId)?.name || '默认方向'
  }, [tracks, selectedTrackId])

  const handleJobUnstarredFromTab = useCallback(
    (platform: PlatformId, jobKey: string, sourceRowId?: number | null) => {
      setSearchResult((prev) =>
        prev
          ? {
              ...prev,
              items: prev.items.map((x) =>
                x.platform === platform &&
                (x.jobKey === jobKey || (sourceRowId != null && x.localRowId === sourceRowId))
                  ? { ...x, starred: false, starredAt: null }
                  : x
              ),
            }
          : prev
      )
      setDrawerJob((prev) =>
        prev &&
        activeDrawerRef.current?.platform === platform &&
        ((Boolean(prev.jobKey) && prev.jobKey === jobKey) || (sourceRowId != null && prev.id === sourceRowId))
          ? { ...prev, starred: false, starredAt: null }
          : prev
      )
    },
    []
  )

  const queryLabel = searchResult
    ? [searchResult.company, searchResult.role, searchResult.city].filter(Boolean).join(' · ')
    : ''

  return (
    <div className="space-y-4">
      <FloatingTopBar
        left={
          <>
            <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/12 dark:bg-primary/20 text-primary shadow-xs shrink-0">
              <Compass className="h-[18px] w-[18px]" />
            </div>
            <div className="flex items-center gap-1.5 min-w-0">
              <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight whitespace-nowrap">
                探索寻岗
              </h1>
              <InfoTip
                maxWidth={320}
                label="探索寻岗说明"
                content="跨平台快速检索公司与岗位（支持毫秒查本机与实时按需搜），并在「我关注的岗位」统一管理全站星标与平台收藏。"
              />
            </div>
          </>
        }
        center={
          <FloatingTabBar ariaLabel="探索寻岗分区">
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'search'}
              onClick={() => setActiveTab('search')}
              className={floatingTabButtonClass(activeTab === 'search', 'teal')}
            >
              <Search className="h-4 w-4 shrink-0" />
              <span>定向寻岗</span>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'stars'}
              onClick={() => setActiveTab('stars')}
              className={floatingTabButtonClass(activeTab === 'stars', 'teal')}
            >
              <Star className="h-4 w-4 shrink-0 text-amber-500" />
              <span>我关注的岗位</span>
              {starredCount > 0 && (
                <span className="rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums">
                  {starredCount}
                </span>
              )}
            </button>
          </FloatingTabBar>
        }
        right={
          <Tooltip content="不确定自己能干什么或该搜什么词？点此让 AI 结合你的描述或脱敏简历拆解可搜方向">
            <Button
              type="button"
              size="sm"
              variant="outline"
              aria-expanded={activeTab === 'search' && directionOpen}
              onClick={() => {
                if (activeTab !== 'search') {
                  setActiveTab('search')
                  setDirectionOpen(true)
                } else {
                  setDirectionOpen((v) => !v)
                }
              }}
              className={`h-9 px-3.5 text-xs font-medium shrink-0 transition-colors ${
                activeTab === 'search' && directionOpen
                  ? 'rounded-full border-primary bg-primary/12 text-primary shadow-xs'
                  : `${FLOATING_SECONDARY_BTN_CLASS} text-primary hover:bg-primary/10`
              }`}
            >
              <Lightbulb className="h-3.5 w-3.5 mr-1.5" />
              <span>AI 找方向</span>
            </Button>
          </Tooltip>
        }
      />

      {notice && (
        <div
          className={`flex items-center justify-between gap-2 rounded-xl border px-3.5 py-2 text-xs bg-white/95 dark:bg-[#171d29]/95 ${
            notice.success
              ? 'border-emerald-500/35 text-emerald-800 dark:text-emerald-300'
              : 'border-rose-500/35 text-rose-700 dark:text-rose-300'
          }`}
        >
          <span>{notice.text}</span>
          <button type="button" onClick={() => setNotice(null)} className="opacity-70 hover:opacity-100">
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {activeTab === 'stars' ? (
        <StarredJobsTab
          refreshTick={starsRefreshTick}
          onOpenJobDetail={(p, rowId, trackId, tab) => void openJobDetailById(p, rowId, trackId, tab)}
          onCountChange={setStarredCount}
          onJobUnstarred={handleJobUnstarredFromTab}
          onNotice={setNotice}
        />
      ) : (
        <div className="space-y-3.5">
          {/* 1. 单张精简搜索卡：输入 + 实时平台勾选 + 最近历史 + 按需展开 AI 找方向 */}
          <Card className="border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] shadow-xs">
            <CardContent className="p-4 space-y-2.5">
              <div className="flex flex-wrap items-center gap-2">
                <div className="relative flex-[1.1] min-w-[155px]">
                  <Building2 className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-muted-foreground" />
                  <Input
                    value={company}
                    onChange={(e) => setCompany(e.target.value)}
                    onKeyDown={(e) => {
                      if (isImeSafeEnter(e)) {
                        void executeSearch({ company, role, city, trackId: selectedTrackId, liveSearch: false })
                      }
                    }}
                    placeholder="公司名（可选）"
                    className="h-9 pl-8 text-xs sm:text-sm privacy-mask"
                  />
                </div>

                <div className="relative flex-[1.6] min-w-[190px]">
                  <Search className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-muted-foreground" />
                  <Input
                    value={role}
                    onChange={(e) => setRole(e.target.value)}
                    onKeyDown={(e) => {
                      if (isImeSafeEnter(e)) {
                        void executeSearch({ company, role, city, trackId: selectedTrackId, liveSearch: false })
                      }
                    }}
                    placeholder="岗位关键词（如：内容运营、活动策划）"
                    className="h-9 pl-8 text-xs sm:text-sm"
                  />
                </div>

                <div className="relative w-36 sm:w-44 shrink-0">
                  <MapPin className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-muted-foreground" />
                  <Input
                    value={city}
                    onChange={(e) => setCity(e.target.value)}
                    onKeyDown={(e) => {
                      if (isImeSafeEnter(e)) {
                        void executeSearch({ company, role, city, trackId: selectedTrackId, liveSearch: false })
                      }
                    }}
                    placeholder={prefHint.homeCity ? `留空不限(如${prefHint.homeCity})` : '城市(留空不限)'}
                    className="h-9 pl-8 text-xs sm:text-sm"
                  />
                </div>

                {/* 方案 A：连体双操作组（左半查本机默认回车，右半实时拉取勾选平台第 1 页） */}
                <div className="inline-flex h-9 shrink-0 overflow-hidden rounded-lg border border-primary/40 shadow-xs">
                  <button
                    type="button"
                    disabled={searchingLocal || searchingLive}
                    onClick={() =>
                      void executeSearch({ company, role, city, trackId: selectedTrackId, liveSearch: false })
                    }
                    title="毫秒查本机 7 平台已采与历史岗位（回车默认触发）"
                    className="inline-flex items-center justify-center gap-1.5 bg-primary px-3.5 text-xs font-medium text-white hover:bg-primary/90 disabled:opacity-60 transition-colors cursor-pointer"
                  >
                    {searchingLocal ? (
                      <Loader2 className="h-3.5 w-3.5 animate-spin" />
                    ) : (
                      <Search className="h-3.5 w-3.5" />
                    )}
                    <span>查本机</span>
                  </button>
                  <button
                    type="button"
                    disabled={searchingLocal || searchingLive || selectedLivePlatforms.length === 0}
                    onClick={() =>
                      void executeSearch({
                        company,
                        role,
                        city,
                        trackId: selectedTrackId,
                        liveSearch: true,
                        platforms: selectedLivePlatforms,
                      })
                    }
                    title="同时只读拉取下方勾选平台第 1 页最新岗位（默认不写入主表）"
                    className="inline-flex items-center justify-center gap-1.5 border-l border-primary/25 bg-primary/[0.08] dark:bg-primary/15 px-3 text-xs font-medium text-primary hover:bg-primary/15 dark:hover:bg-primary/25 disabled:opacity-50 disabled:cursor-not-allowed transition-colors cursor-pointer"
                  >
                    {searchingLive ? (
                      <>
                        <Loader2 className="h-3.5 w-3.5 animate-spin" />
                        <span>查找中...</span>
                      </>
                    ) : (
                      <>
                        <Globe className="h-3.5 w-3.5" />
                        <span>实时搜 ({selectedLivePlatforms.length})</span>
                      </>
                    )}
                  </button>
                </div>
              </div>

              {/* 实时跨平台范围行（无悬空按钮，整行清爽对齐） */}
              <div className="flex flex-wrap items-center gap-1.5 pt-2 border-t border-slate-100 dark:border-white/10 text-xs">
                <Tooltip content="勾选需要实时搜第 1 页的平台后点上方「实时搜」；央国企走国聘/24365 免登录公开接口，商业平台仅只读查第 1 页">
                  <span className="text-[11.5px] text-muted-foreground mr-0.5 cursor-help">实时范围：</span>
                </Tooltip>
                {liveCapablePlatforms.map((p) => {
                  const checked = selectedLivePlatforms.includes(p.platform)
                  const disabled = !p.readyForLiveSearch
                  return (
                    <Tooltip key={p.platform} content={p.statusText}>
                      <label
                        className={`inline-flex items-center gap-1.5 rounded-md border px-2 py-0.5 text-[11px] transition-colors select-none ${
                          disabled
                            ? 'border-slate-200/70 dark:border-white/10 text-muted-foreground/50 cursor-not-allowed'
                            : checked
                            ? 'border-primary/40 bg-primary/8 text-primary font-medium cursor-pointer'
                            : 'border-slate-200 dark:border-white/15 text-foreground/75 hover:border-primary/35 cursor-pointer'
                        }`}
                      >
                        <input
                          type="checkbox"
                          disabled={disabled}
                          checked={!disabled && checked}
                          onChange={() => toggleLivePlatform(p.platform)}
                          className="h-3 w-3 rounded border-slate-300 text-primary focus:ring-primary"
                        />
                        <PlatformBrandLogo platform={p.platform} className="h-3.5 w-3.5" />
                        <span>{p.shortLabel}</span>
                        {!p.requiresLogin && p.platform === 'soe' && (
                          <span className="text-[10px] text-emerald-600 dark:text-emerald-400">免登录</span>
                        )}
                        {p.riskCooldown && <span className="text-[10px] text-amber-600">冷却</span>}
                      </label>
                    </Tooltip>
                  )
                })}
              </div>

              {history.length > 0 && (
                <div className="flex flex-wrap items-center gap-x-2.5 gap-y-1 text-[11px] text-muted-foreground">
                  <span className="inline-flex items-center gap-1 shrink-0">
                    <History className="h-3 w-3" />
                    最近：
                  </span>
                  {history.map((h) => {
                    const label = [h.companyQuery, h.roleQuery, h.cityQuery].filter(Boolean).join(' · ')
                    return (
                      <span key={h.id} className="inline-flex items-center gap-0.5 group">
                        <button
                          type="button"
                          onClick={() => {
                            const nextComp = h.companyQuery || ''
                            const nextRole = h.roleQuery || ''
                            const nextCity = h.cityQuery || ''
                            const nextTrackId =
                              h.trackId != null && tracks.some((t) => t.id === h.trackId)
                                ? h.trackId
                                : selectedTrackId
                            setCompany(nextComp)
                            setRole(nextRole)
                            setCity(nextCity)
                            setSelectedTrackId(nextTrackId)
                            void executeSearch({
                              company: nextComp,
                              role: nextRole,
                              city: nextCity,
                              trackId: nextTrackId,
                              liveSearch: false,
                            })
                          }}
                          className="hover:text-primary transition-colors privacy-mask"
                        >
                          {label}
                        </button>
                        <button
                          type="button"
                          aria-label="删除搜索历史"
                          onClick={() => void handleDeleteHistory(h.id)}
                          className="opacity-45 group-hover:opacity-100 hover:text-rose-500 p-0.5"
                        >
                          <X className="h-2.5 w-2.5" />
                        </button>
                      </span>
                    )
                  })}
                  <button
                    type="button"
                    onClick={() => void handleClearHistory()}
                    className="ml-auto text-[11px] opacity-65 hover:opacity-100 hover:text-rose-500"
                  >
                    清空
                  </button>
                </div>
              )}

              {/* 按需展开的 AI 找方向区 */}
              <DirectionExplorerDrawer
                open={directionOpen}
                onClose={() => setDirectionOpen(false)}
                aiConfigured={aiConfigured}
                defaultCity={city || prefHint.homeCity || ''}
                trackId={selectedTrackId}
                trackName={selectedTrackName}
                selfDescription={selfDescription}
                onSelfDescriptionChange={setSelfDescription}
                includeResume={includeResume}
                onIncludeResumeChange={setIncludeResume}
                onPickKeyword={(kw, suggestedCity) => {
                  const targetCity = suggestedCity || city || prefHint.homeCity || ''
                  setRole(kw)
                  if (suggestedCity) setCity(suggestedCity)
                  setDirectionOpen(false)
                  void executeSearch({
                    company,
                    role: kw,
                    city: targetCity,
                    trackId: selectedTrackId,
                    liveSearch: false,
                  })
                }}
                onTrackCreated={() => void loadBootstrap()}
                onNotice={setNotice}
              />
            </CardContent>
          </Card>

          {/* 实时搜完成反馈：逐平台展示本次实时拉取结果（实底防立绘透字） */}
          {searchResult?.liveSearch && liveDoneStatuses.length > 0 && (
            <div
              role="status"
              className="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-xl border border-emerald-500/35 bg-white dark:bg-[#171d29] px-3.5 py-2 text-xs text-emerald-800 dark:text-emerald-300 shadow-2xs"
            >
              <Globe className="h-3.5 w-3.5 shrink-0 text-emerald-600 dark:text-emerald-400" />
              {liveDoneStatuses.map((st) => (
                <span key={st.platform} className="tabular-nums">
                  <strong className="font-semibold">{st.shortLabel}</strong>：
                  {st.message || (st.liveHitCount > 0 ? `实时新增 ${st.liveHitCount} 岗` : '已完成第 1 页查询')}
                </span>
              ))}
            </div>
          )}

          {/* 实时查询中跳过、未登录、风控或异常的平台提醒（含 SKIPPED） */}
          {liveErrorStatuses.length > 0 && (
            <div
              role="status"
              className="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-xl border border-amber-500/35 bg-white dark:bg-[#171d29] px-3.5 py-2 text-xs text-amber-800 dark:text-amber-300 shadow-2xs"
            >
              <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
              {liveErrorStatuses.map((st) => (
                <span key={st.platform}>
                  <strong className="font-semibold">{st.shortLabel}</strong>：{st.message}
                </span>
              ))}
            </div>
          )}

          {/* 2. 合并后的紧凑「洞察总览条」（默认收起图表与 AI，不占首屏高度） */}
          {searchResult && searchResult.analytics && searchResult.analytics.totalCount > 0 && (
            <Card className="border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] shadow-xs">
              <CardContent className="px-4 py-2.5 space-y-2.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs">
                    <span className="font-semibold text-foreground">{queryLabel || '本次搜索'}</span>
                    <span className="text-muted-foreground tabular-nums">
                      <strong className="text-foreground">{searchResult.analytics.totalCount}</strong> 岗 ·{' '}
                      {searchResult.analytics.platformCount} 平台
                    </span>
                    {searchResult.analytics.salaryMedianK != null && (
                      <span className="text-muted-foreground tabular-nums">
                        中位{' '}
                        <strong className="text-orange-600 dark:text-orange-400">
                          {searchResult.analytics.salaryMedianK}K
                        </strong>
                        {searchResult.analytics.salaryP25K != null && searchResult.analytics.salaryP75K != null && (
                          <span className="ml-1 text-[11px] opacity-80">
                            ({searchResult.analytics.salaryP25K}-{searchResult.analytics.salaryP75K}K)
                          </span>
                        )}
                      </span>
                    )}
                    {searchResult.analytics.lowSampleWarning && (
                      <Tooltip content={searchResult.analytics.lowSampleMessage || '当前样本较少，分位仅供参考'}>
                        <span className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 text-[10.5px] text-muted-foreground cursor-help">
                          {searchResult.analytics.salaryValidCount} 样本仅供参考
                        </span>
                      </Tooltip>
                    )}
                  </div>

                  <div className="flex flex-wrap items-center gap-1.5">
                    {tracks.length > 0 && (
                      <Select
                        aria-label="预览评分参考方向"
                        value={selectedTrackId ? String(selectedTrackId) : ''}
                        onChange={(e) => {
                          const nextTrackId = e.target.value ? Number(e.target.value) : null
                          setSelectedTrackId(nextTrackId)
                          if (searchResult) {
                            if (!searchResult.liveSearch) {
                              void executeSearch({
                                company: searchResult.company,
                                role: searchResult.role,
                                city: searchResult.city,
                                trackId: nextTrackId,
                                liveSearch: false,
                              })
                            } else {
                              setNotice({
                                success: true,
                                text: '已切换参考方向，AI 岗位报告已重置；重新点击「查本机 / 实时搜」可按新方向刷新列表评分',
                              })
                            }
                          }
                        }}
                        className="h-7 w-32 text-[11.5px]"
                        title="切换新发现岗位的 0-Key 预览分与抽屉参考方向"
                      >
                        <option value="">默认方向打分</option>
                        {tracks.map((t) => (
                          <option key={t.id} value={String(t.id)}>
                            {t.name}
                          </option>
                        ))}
                      </Select>
                    )}

                    <button
                      type="button"
                      aria-expanded={insightPanelMode === 'charts'}
                      onClick={() => setInsightPanelMode((m) => (m === 'charts' ? 'none' : 'charts'))}
                      className={`inline-flex h-7 items-center gap-1 rounded-lg border px-2.5 text-xs font-medium transition-colors ${
                        insightPanelMode === 'charts'
                          ? 'border-primary/45 bg-primary/10 text-primary'
                          : 'border-slate-200 dark:border-white/15 bg-slate-50/70 dark:bg-white/5 text-foreground/80 hover:border-primary/35 hover:text-primary'
                      }`}
                    >
                      <BarChart3 className="h-3.5 w-3.5" />
                      <span>数据图表</span>
                      {insightPanelMode === 'charts' ? (
                        <ChevronUp className="h-3 w-3" />
                      ) : (
                        <ChevronDown className="h-3 w-3" />
                      )}
                    </button>

                    <button
                      type="button"
                      aria-expanded={insightPanelMode === 'ai'}
                      onClick={() => setInsightPanelMode((m) => (m === 'ai' ? 'none' : 'ai'))}
                      className={`inline-flex h-7 items-center gap-1 rounded-lg border px-2.5 text-xs font-medium transition-colors ${
                        insightPanelMode === 'ai'
                          ? 'border-primary bg-primary text-white'
                          : 'border-primary/35 bg-primary/8 text-primary hover:bg-primary/15'
                      }`}
                    >
                      <BookOpen className="h-3.5 w-3.5" />
                      <span>AI 一页看懂</span>
                    </button>
                  </div>
                </div>

                {insightPanelMode === 'charts' && (
                  <ExploreAnalyticsPanel analytics={searchResult.analytics} />
                )}

                {insightPanelMode === 'ai' && (
                  <ExploreAiInsightContent
                    key={`${searchResult.searchQueryText}|${searchResult.city}|${selectedTrackId ?? 'default'}|${searchResult.generatedAt ?? ''}`}
                    aiConfigured={aiConfigured}
                    company={searchResult.company}
                    role={searchResult.role}
                    city={searchResult.city}
                    trackId={selectedTrackId}
                    trackName={selectedTrackName}
                    selfDescription={selfDescription}
                    includeResume={includeResume}
                    onIncludeResumeChange={setIncludeResume}
                    items={searchResult.items}
                    analytics={searchResult.analytics}
                    searchGeneratedAt={searchResult.generatedAt}
                    onJdsFetched={handleSampleJdsFetched}
                    onNotice={setNotice}
                  />
                )}
              </CardContent>
            </Card>
          )}

          {/* 3. 实底结果卡片：彻底隔离主题插画，首屏直接呈现紧凑岗位列表 */}
          {searchResult ? (
            <Card className="border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] shadow-xs overflow-hidden">
              {/* 结果工具头：左侧平台 Logo 计数切换 + 右侧高频轻筛选（纯前端 0 等待） */}
              <div className="flex flex-wrap items-center justify-between gap-2 px-4 py-2.5 border-b border-slate-100 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02]">
                <div className="flex flex-wrap items-center gap-1 text-xs">
                  <button
                    type="button"
                    onClick={() => setPlatformResultFilter('all')}
                    className={`rounded-md px-2 py-0.5 text-xs font-medium tabular-nums transition-colors ${
                      platformResultFilter === 'all'
                        ? 'bg-primary text-white'
                        : 'text-muted-foreground hover:bg-slate-200/60 dark:hover:bg-white/10 hover:text-foreground'
                    }`}
                  >
                    {filteredItems.length !== searchResult.items.length
                      ? `筛选 ${filteredItems.length}/${searchResult.items.length}`
                      : `全部 ${searchResult.items.length}`}
                  </button>
                  {hitPlatforms.map(({ platform, count, desc }) => (
                    <Tooltip key={platform} content={`只看 ${desc.displayName}（${count} 岗）`}>
                      <button
                        type="button"
                        onClick={() =>
                          setPlatformResultFilter((cur) => (cur === platform ? 'all' : platform))
                        }
                        className={`inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-xs font-medium tabular-nums transition-colors ${
                          platformResultFilter === platform
                            ? 'bg-primary text-white'
                            : 'text-foreground/80 hover:bg-slate-200/60 dark:hover:bg-white/10'
                        }`}
                      >
                        <PlatformBrandLogo platform={platform} className="h-3.5 w-3.5" />
                        <span>{count}</span>
                      </button>
                    </Tooltip>
                  ))}
                </div>

                <div className="flex flex-wrap items-center gap-1.5 text-xs">
                  <Select
                    aria-label="结果排序"
                    value={sortBy}
                    onChange={(e) => setSortBy(e.target.value as ExploreSortBy)}
                    className={`h-7 w-[88px] px-2 pr-6 text-[11.5px] ${
                      sortBy !== 'relevance' ? 'border-primary/45 bg-primary/5 text-primary font-medium' : ''
                    }`}
                  >
                    <option value="relevance">综合排序</option>
                    <option value="score">评分优先</option>
                    <option value="salary">薪资优先</option>
                    <option value="latest">最新发现</option>
                  </Select>

                  <Select
                    aria-label="薪资筛选"
                    value={minSalaryFilter}
                    onChange={(e) => setMinSalaryFilter(e.target.value)}
                    className={`h-7 w-[86px] px-2 pr-6 text-[11.5px] ${
                      minSalaryFilter ? 'border-primary/45 bg-primary/5 text-primary font-medium' : ''
                    }`}
                  >
                    <option value="">薪资不限</option>
                    <option value="5">5K+</option>
                    <option value="8">8K+</option>
                    <option value="12">12K+</option>
                    <option value="18">18K+</option>
                    <option value="25">25K+</option>
                  </Select>

                  <Select
                    aria-label="经验筛选"
                    value={expFilter}
                    onChange={(e) => setExpFilter(e.target.value)}
                    className={`h-7 w-[104px] px-2 pr-6 text-[11.5px] ${
                      expFilter ? 'border-primary/45 bg-primary/5 text-primary font-medium' : ''
                    }`}
                  >
                    <option value="">经验不限</option>
                    <option value="fresh">应届/无需经验</option>
                    <option value="lt1">1年以内</option>
                    <option value="1-3">1-3年</option>
                    <option value="3-5">3-5年</option>
                    <option value="gt5">5年以上</option>
                  </Select>

                  <Select
                    aria-label="学历筛选"
                    value={degreeFilter}
                    onChange={(e) => setDegreeFilter(e.target.value)}
                    className={`h-7 w-[88px] px-2 pr-6 text-[11.5px] ${
                      degreeFilter ? 'border-primary/45 bg-primary/5 text-primary font-medium' : ''
                    }`}
                  >
                    <option value="">学历不限</option>
                    <option value="unlimited">不限学历</option>
                    <option value="highschool">高中/中专可投</option>
                    <option value="college">大专可投</option>
                    <option value="bachelor">本科</option>
                    <option value="master">硕士及以上</option>
                  </Select>

                  <Tooltip content="隐藏疑似外包、人力派遣与代理岗位">
                    <label className="inline-flex items-center gap-1 text-[11.5px] text-muted-foreground cursor-pointer select-none pl-1">
                      <input
                        type="checkbox"
                        checked={hideOutsource}
                        onChange={(e) => setHideOutsource(e.target.checked)}
                        className="h-3.5 w-3.5 rounded border-slate-300 text-primary focus:ring-primary"
                      />
                      <span>隐藏外包</span>
                    </label>
                  </Tooltip>

                  {hasActiveResultFilters && (
                    <button
                      type="button"
                      onClick={resetResultFilters}
                      className="rounded-md px-1.5 py-0.5 text-[11px] text-primary hover:bg-primary/10 transition-colors"
                    >
                      重置
                    </button>
                  )}
                </div>
              </div>

              {filteredItems.length === 0 ? (
                <div className="py-12 text-center space-y-2">
                  <div className="text-sm font-medium text-foreground">
                    {searchResult.items.length > 0 ? '当前筛选条件下暂无匹配岗位' : '暂无命中岗位'}
                  </div>
                  {searchResult.items.length > 0 ? (
                    <div className="space-y-2">
                      <p className="text-xs text-muted-foreground">
                        本次共检索到 {searchResult.items.length} 个岗位，可放宽薪资、经验或学历条件查看。
                      </p>
                      <Button type="button" size="sm" variant="outline" onClick={resetResultFilters} className="h-7 px-3 text-xs">
                        清除筛选条件
                      </Button>
                    </div>
                  ) : (
                    <p className="text-xs text-muted-foreground">
                      可勾选上方就绪平台（含免登录央国企）点击「实时搜」获取各平台第 1 页最新岗位。
                    </p>
                  )}
                </div>
              ) : (
                <div className="divide-y divide-slate-100 dark:divide-white/8">
                  {filteredItems.map((item) => {
                    const desc = getPlatformDescriptor(item.platform)
                    const ck = `${item.platform}|${item.jobKey}`
                    const isBusy = ingestingKey === ck
                    const displayScore = item.localScore ?? item.previewScore
                    const displayGrade = item.localGrade ?? item.previewGrade
                    const isPreviewOnly = !item.localExists && item.previewScore != null

                    return (
                      <div
                        key={ck}
                        className={`px-4 py-3 flex flex-wrap items-center justify-between gap-3 hover:bg-slate-50/80 dark:hover:bg-white/[0.03] transition-colors ${
                          item.outsourceSuspect ? 'opacity-75' : ''
                        }`}
                      >
                        <div className="min-w-0 flex-1 space-y-1">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <PlatformBrandLogo platform={item.platform} className="h-5 w-5" />

                            {displayGrade && (
                              <Tooltip content={isPreviewOnly ? '0-Key 内存预览分' : '本机规则评分'}>
                                <span
                                  className={`inline-flex items-center rounded border px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums ${gradeBadgeClass(
                                    displayGrade
                                  )}`}
                                >
                                  {isPreviewOnly ? '预 ' : ''}
                                  {displayGrade} {displayScore != null ? displayScore.toFixed(0) : ''}
                                </span>
                              </Tooltip>
                            )}

                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => void handleIngestOrToggleStar(item, true)}
                              className="text-left text-sm font-semibold text-foreground hover:text-primary transition-colors"
                            >
                              {item.jobName || '未命名岗位'}
                            </button>

                            {item.sourceOrigin === 'LIVE' && (
                              <span className="rounded bg-blue-500/12 text-blue-700 dark:text-blue-300 px-1.5 py-0.2 text-[10px] font-medium">
                                实时新发现
                              </span>
                            )}
                            {item.localDeliveryStatus && item.localDeliveryStatus !== '未投递' && (
                              <span className="rounded bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 px-1.5 py-0.2 text-[10px] font-medium">
                                {item.localDeliveryStatus}
                              </span>
                            )}
                            {item.localIgnored && (
                              <span className="rounded bg-slate-200/80 dark:bg-white/10 text-slate-600 dark:text-slate-300 px-1.5 py-0.2 text-[10px]">
                                曾忽略
                              </span>
                            )}
                            {item.outsourceSuspect && (
                              <span className="rounded bg-amber-500/12 text-amber-800 dark:text-amber-300 px-1.5 py-0.2 text-[10px]">
                                疑似外包
                              </span>
                            )}
                          </div>

                          <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-muted-foreground">
                            <span className="font-medium text-foreground/90 privacy-mask">
                              {item.companyName || '未知公司'}
                            </span>
                            {(() => {
                              const cleanMeta = extractCleanJobMeta(item.location, null, item.experience, item.degree, '')
                              return (
                                <>
                                  {cleanMeta.location && <span>· {cleanMeta.location}</span>}
                                  {cleanMeta.experience && <span>· {cleanMeta.experience}</span>}
                                  {cleanMeta.degree && <span>· {cleanMeta.degree}</span>}
                                </>
                              )
                            })()}
                            {item.hrActiveStatus && (
                              <span className="text-teal-700 dark:text-teal-300">· HR {item.hrActiveStatus}</span>
                            )}
                            {item.localFirstSeenAt && (
                              <span className="inline-flex items-center gap-0.5 text-[11px] opacity-75">
                                <Clock className="h-3 w-3" />
                                {item.localFirstSeenAt.slice(0, 10)}
                              </span>
                            )}
                            {(() => {
                              const dedupLabels = filterRedundantJobLabels(item.jobLabels, {
                                experience: item.experience,
                                degree: item.degree,
                                location: item.location,
                              }).slice(0, 3)
                              if (dedupLabels.length === 0) return null
                              return (
                                <span className="inline-flex items-center gap-1 ml-1">
                                  {dedupLabels.map((lbl) => (
                                    <span
                                      key={lbl}
                                      className="rounded bg-slate-100 dark:bg-white/8 px-1.5 py-0.2 text-[10.5px] text-foreground/70"
                                    >
                                      {lbl}
                                    </span>
                                  ))}
                                </span>
                              )
                            })()}
                          </div>
                        </div>

                        <div className="flex items-center gap-2 shrink-0">
                          <span className="text-sm font-bold text-orange-600 dark:text-orange-400 tabular-nums privacy-mask mr-1">
                            {item.salary || '面议'}
                          </span>

                          <Tooltip content={item.starred ? '取消星标关注' : item.localExists ? '加入「我关注的岗位」' : '正式收录并加入「我关注的岗位」'}>
                            <Button
                              type="button"
                              size="sm"
                              variant="outline"
                              disabled={isBusy}
                              onClick={() => void handleIngestOrToggleStar(item, false)}
                              className={`h-7 px-2.5 text-xs ${
                                item.starred
                                  ? 'border-amber-400/60 bg-amber-500/15 text-amber-700 dark:text-amber-300'
                                  : 'border-slate-200 dark:border-white/15 hover:border-amber-400/60 hover:text-amber-700'
                              }`}
                            >
                              {isBusy ? (
                                <Loader2 className="h-3 w-3 animate-spin" />
                              ) : (
                                <Star
                                  className={`h-3 w-3 mr-1 ${
                                    item.starred ? 'fill-amber-500 text-amber-500' : ''
                                  }`}
                                />
                              )}
                              <span>{item.starred ? '已关注' : '关注'}</span>
                            </Button>
                          </Tooltip>

                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            disabled={isBusy}
                            onClick={() => void handleIngestOrToggleStar(item, true)}
                            className="h-7 px-2.5 text-xs border-primary/35 text-primary hover:bg-primary/10"
                          >
                            详情
                          </Button>

                          {(() => {
                            const useFallback = Boolean(item.linkFallback && item.fallbackExternalUrl)
                            const href = useFallback ? item.fallbackExternalUrl! : item.jobUrl
                            if (!href) return null
                            return (
                              <a
                                href={href}
                                target="_blank"
                                rel="noopener noreferrer"
                                onClick={(e) => handleControlledJobLinkClick(e, href, item.platform)}
                                className={`inline-flex h-7 w-7 items-center justify-center rounded-md border transition-colors ${
                                  useFallback
                                    ? 'border-amber-400/60 bg-amber-500/10 text-amber-700 dark:text-amber-300 hover:bg-amber-500/20'
                                    : 'border-slate-200 dark:border-white/15 text-muted-foreground hover:text-primary hover:border-primary/40'
                                }`}
                                title={
                                  useFallback
                                    ? `原岗链接已失效或已停招，去${desc.shortLabel}求职进展/聊天页核对`
                                    : `打开${desc.shortLabel}原页`
                                }
                              >
                                <ExternalLink className="h-3 w-3" />
                              </a>
                            )
                          })()}
                        </div>
                      </div>
                    )
                  })}
                </div>
              )}
            </Card>
          ) : (
            <Card className="border-slate-200/80 dark:border-white/10 bg-white/90 dark:bg-[#171d29]/90">
              <CardContent className="py-12 px-6 text-center space-y-2">
                <div className="inline-flex h-10 w-10 items-center justify-center rounded-xl bg-primary/10 text-primary">
                  <Sparkles className="h-5 w-5" />
                </div>
                <div className="text-sm font-semibold text-foreground">输入公司或岗位词开始跨平台寻岗</div>
                <p className="text-xs text-muted-foreground max-w-md mx-auto">
                  回车秒查本机 7 平台；勾选就绪平台（含免登录央国企）可实时拉取第 1 页对照薪资。不知道搜什么可点上方「AI 找方向」。
                </p>
              </CardContent>
            </Card>
          )}
        </div>
      )}

      {/* 原地复用完整 BossJobDetailDrawer */}
      {drawerDelivery.modal}
      <BossJobDetailDrawer
        platform={drawerPlatform}
        job={drawerJob}
        selectedTrackId={drawerTrackId}
        activeTab={drawerTab}
        onTabChange={setDrawerTab}
        currentIndex={-1}
        totalOnPage={0}
        onPrev={() => {}}
        onNext={() => {}}
        onClose={() => {
          drawerSeqRef.current += 1
          activeDrawerRef.current = null
          setDrawerJob(null)
          setDrawerTrackId(null)
          setFetchingOriginalJd(false)
          setOriginalJdError(null)
          setAutoFetchSkipHint(null)
        }}
        prefHint={prefHint}
        deliveringId={deliveringId ?? drawerDelivery.deliveringId ?? null}
        updatingObsId={updatingObsId}
        blacklistingCompany={blacklistingCompany}
        onDeliver={drawerDelivery.onDeliver}
        onMarkDelivered={(target) => void handleDrawerMarkDelivered(target)}
        onUnmarkDelivered={(target) => void handleDrawerUnmarkDelivered(target)}
        originalJobUrl={
          drawerJob?.linkFallback && drawerJob?.fallbackExternalUrl
            ? drawerJob.fallbackExternalUrl
            : drawerJob?.jobUrl
        }
        originalJobUrlFallback={Boolean(drawerJob?.linkFallback)}
        fetchingOriginalJd={fetchingOriginalJd}
        originalJdError={originalJdError}
        autoFetchSkipHint={autoFetchSkipHint}
        onFetchOriginalJd={drawerJob && drawerPlatform !== 'soe' ? () => void handleDrawerFetchJd() : undefined}
        onToggleStar={(target, next, trackId) => handleDrawerToggleStar(target, next, trackId)}
        onToggleIgnore={(target) => void handleDrawerToggleIgnore(target)}
        onBlacklistCompany={(comp) => void handleDrawerBlacklistCompany(comp)}
        onQueueAiDeep={handleDrawerQueueAiDeep}
        onReportNotice={setNotice}
        onTrackerChanged={() => setStarsRefreshTick((t) => t + 1)}
      />

      {aiConfirmDialog}
    </div>
  )
}

export default function ExplorePage() {
  return (
    <Suspense
      fallback={
        <div className="flex items-center justify-center py-20 text-sm text-muted-foreground gap-2">
          <Loader2 className="h-4 w-4 animate-spin text-primary" />
          正在打开探索寻岗...
        </div>
      }
    >
      <ExplorePageContent />
    </Suspense>
  )
}
