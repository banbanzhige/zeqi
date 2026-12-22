'use client'

import { useEffect, useMemo, useRef, useState } from 'react'
import {
  BookOpen,
  Check,
  CheckCircle2,
  ChevronDown,
  Copy,
  Download,
  Edit3,
  FileJson,
  Loader2,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  Sparkles,
  Trash2,
  Upload,
  Wand2,
  X,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { useAiActionConfirm } from '@/app/components/useAiActionConfirm'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Switch } from '@/components/ui/switch'
import { Textarea } from '@/components/ui/textarea'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import { exportTextFile } from '@/lib/file-export'
import { isImeSafeEnter } from '@/lib/utils'

export interface SkillCategoryMeta {
  code: string
  label: string
  totalCount: number
  enabledCount: number
  customCount: number
  disabledCount: number
}

export interface SkillCatalogSummary {
  totalCount: number
  enabledCount: number
  disabledCount: number
  builtinCount: number
  modifiedBuiltinCount: number
  customCount: number
  categories: SkillCategoryMeta[]
}

export interface SkillCatalogEntry {
  skillKey: string
  canonical: string
  category: string
  categoryLabel: string
  aliases: string[]
  source: 'BUILTIN' | 'BUILTIN_OVERRIDE' | 'USER_ADDED' | 'JD_DISCOVERED' | string
  enabled: boolean
  builtin: boolean
  modified: boolean
  builtinCanonical?: string | null
  builtinCategory?: string | null
  builtinAliases?: string[]
  updatedAt?: string | null
}

interface TrackOption {
  id: number
  name: string
  enabled?: boolean
}

interface DiscoveryCandidate {
  term: string
  suggestedCategory: string
  suggestedCategoryLabel: string
  jobCount: number
  coveragePct: number
  source: 'JOB_LABELS' | 'JD_TEXT' | 'AI_EXTRACTED' | string
  sampleJobTitles: string[]
  suggestedAction: 'NEW_SKILL' | 'MERGE_ALIAS' | string
  suggestedTargetKey?: string | null
  suggestedTargetCanonical?: string | null
  suggestedAliases: string[]
  reason: string
}

interface EditableCandidate extends DiscoveryCandidate {
  id: string
  selected: boolean
  action: 'NEW_SKILL' | 'MERGE_ALIAS'
  editCanonical: string
  editCategory: string
  editTargetKey: string
}

interface DiscoveryMeta {
  mode: string
  aiConfigured: boolean
  aiUsed: boolean
  aiFallbackReason?: string | null
  scannedJobCount: number
  jdValidCount: number
  message: string
}

interface ImportPreviewItem {
  canonical: string
  category?: string
  categoryLabel?: string
  action: 'ADD' | 'MERGE_ALIAS' | 'UPDATE' | 'SKIP' | 'INVALID' | string
  targetCanonical?: string | null
  addedAliases?: string[]
  note?: string
}

interface ImportPreviewResult {
  dryRun: boolean
  mode: string
  totalEntries: number
  addedCount: number
  mergedAliasCount: number
  updatedCount: number
  skippedCount: number
  invalidCount: number
  message: string
  items: ImportPreviewItem[]
}

type ImportMode = 'MERGE' | 'OVERWRITE_CONFLICT'

type StatusFilter = 'ALL' | 'ENABLED' | 'CUSTOM' | 'MODIFIED' | 'DISABLED'

interface Props {
  onCountChange?: (enabledCount: number) => void
  initialDiscoverOpen?: boolean
  initialPlatform?: string
  initialTrackId?: number | null
}

const SOURCE_LABELS: Record<string, { label: string; cls: string }> = {
  BUILTIN: {
    label: '内置',
    cls: 'bg-slate-500/10 text-slate-600 dark:text-slate-300 border-slate-300/60 dark:border-white/10',
  },
  BUILTIN_OVERRIDE: {
    label: '已微调',
    cls: 'bg-amber-500/12 text-amber-700 dark:text-amber-300 border-amber-500/25',
  },
  USER_ADDED: {
    label: '自建',
    cls: 'bg-teal-500/12 text-teal-700 dark:text-teal-300 border-teal-500/25',
  },
  JD_DISCOVERED: {
    label: 'JD 发现',
    cls: 'bg-violet-500/12 text-violet-700 dark:text-violet-300 border-violet-500/25',
  },
}

const DISCOVERY_SOURCE_LABEL: Record<string, string> = {
  JOB_LABELS: '平台标签',
  JD_TEXT: 'JD 要求',
  AI_EXTRACTED: 'AI 提炼',
}

function splitAliasesInput(raw: string): string[] {
  const seen = new Set<string>()
  const out: string[] = []
  for (const part of raw.split(/[,，、;；\r\n]+/)) {
    const clean = part.trim().toLowerCase()
    if (clean && !seen.has(clean)) {
      seen.add(clean)
      out.push(clean)
    }
  }
  return out
}

export default function SkillCatalogPanel({
  onCountChange,
  initialDiscoverOpen = false,
  initialPlatform = 'all',
  initialTrackId = null,
}: Props) {
  const [entries, setEntries] = useState<SkillCatalogEntry[]>([])
  const [summary, setSummary] = useState<SkillCatalogSummary | null>(null)
  const [aiConfigured, setAiConfigured] = useState(false)
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()
  const [loading, setLoading] = useState(true)
  const [feedback, setFeedback] = useState<{ success: boolean; text: string } | null>(null)

  // 浏览筛选与折叠分组状态
  const CUSTOM_GROUP_KEY = '__CUSTOM__'
  const [searchQuery, setSearchQuery] = useState('')
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('ALL')
  const [expandedGroups, setExpandedGroups] = useState<Record<string, boolean>>({
    [CUSTOM_GROUP_KEY]: true,
  })
  const [filterCollapsedOverrides, setFilterCollapsedOverrides] = useState<Record<string, boolean>>({})
  const [expandedAliasKeys, setExpandedAliasKeys] = useState<Record<string, boolean>>({})
  const lastExpandedCategoryRef = useRef<string | null>(null)

  const [recalculating, setRecalculating] = useState(false)

  // 单条操作中状态
  const [togglingKey, setTogglingKey] = useState<string | null>(null)
  const [deleteTarget, setDeleteTarget] = useState<SkillCatalogEntry | null>(null)
  const [deleting, setDeleting] = useState(false)

  // 新增/编辑词条弹框
  const [editorOpen, setEditorOpen] = useState(false)
  const [editingEntry, setEditingEntry] = useState<SkillCatalogEntry | null>(null)
  const [formCanonical, setFormCanonical] = useState('')
  const [formCategory, setFormCategory] = useState('GENERAL')
  const [formAliases, setFormAliases] = useState<string[]>([])
  const [formAliasInput, setFormAliasInput] = useState('')
  const [formEnabled, setFormEnabled] = useState(true)
  const [savingEntry, setSavingEntry] = useState(false)
  const [formError, setFormError] = useState<string | null>(null)

  // 恢复默认弹框
  const [resetDialogOpen, setResetDialogOpen] = useState(false)
  const [resetKeepCustom, setResetKeepCustom] = useState(true)
  const [resetting, setResetting] = useState(false)

  // JD 发现新词面板
  const [discoverOpen, setDiscoverOpen] = useState(initialDiscoverOpen)
  const [tracks, setTracks] = useState<TrackOption[]>([])
  const [discoverPlatform, setDiscoverPlatform] = useState(initialPlatform || 'all')
  const [discoverTrackId, setDiscoverTrackId] = useState<string>(
    initialTrackId && initialTrackId > 0 ? String(initialTrackId) : ''
  )
  const [discovering, setDiscovering] = useState<'local' | 'ai' | null>(null)
  const [discoveryMeta, setDiscoveryMeta] = useState<DiscoveryMeta | null>(null)
  const [candidates, setCandidates] = useState<EditableCandidate[]>([])
  const [applyingDiscoveries, setApplyingDiscoveries] = useState(false)

  // 词包导入 / 导出弹框
  const [packModalOpen, setPackModalOpen] = useState(false)
  const [packTab, setPackTab] = useState<'export' | 'import'>('export')
  const [exportScope, setExportScope] = useState<'custom' | 'category' | 'all'>('custom')
  const [exportCategory, setExportCategory] = useState('PRODUCT_OPS')
  const [exportPackName, setExportPackName] = useState('')
  const [exporting, setExporting] = useState(false)
  const [copiedJson, setCopiedJson] = useState(false)
  const [importJsonText, setImportJsonText] = useState('')
  const [importMode, setImportMode] = useState<ImportMode>('MERGE')
  const [importPreview, setImportPreview] = useState<{
    textSnapshot: string
    modeSnapshot: ImportMode
    result: ImportPreviewResult
  } | null>(null)
  const [importError, setImportError] = useState<string | null>(null)
  const [importing, setImporting] = useState<'preview' | 'apply' | null>(null)
  const importRequestId = useRef(0)
  const fileInputRef = useRef<HTMLInputElement | null>(null)
  const importFileReader = useRef<FileReader | null>(null)
  const reviewedImport = importPreview?.textSnapshot === importJsonText && importPreview.modeSnapshot === importMode
    ? importPreview.result
    : null
  const canConfirmImport = Boolean(reviewedImport &&
    (reviewedImport.addedCount > 0 || reviewedImport.mergedAliasCount > 0 || reviewedImport.updatedCount > 0))

  const fetchCatalog = async (silent = false) => {
    try {
      if (!silent) setLoading(true)
      const res = await fetch(`${API_BASE}/api/skill-catalog`, { cache: 'no-store' })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      if (!data?.success) throw new Error(data?.message || '读取词库失败')
      setEntries(Array.isArray(data.items) ? data.items : [])
      setSummary(data.summary ?? null)
      setAiConfigured(Boolean(data.aiConfigured))
      if (data.summary?.enabledCount != null) {
        onCountChange?.(data.summary.enabledCount)
      }
    } catch (err) {
      setFeedback({
        success: false,
        text: err instanceof Error ? `读取行业词库失败：${err.message}` : '读取行业词库失败，请确认后端运行正常',
      })
    } finally {
      if (!silent) setLoading(false)
    }
  }

  const fetchTracks = async () => {
    try {
      const res = await fetch(`${API_BASE}/api/tracks`, { cache: 'no-store' })
      if (!res.ok) return
      const data = await res.json()
      const list = Array.isArray(data?.tracks) ? data.tracks : Array.isArray(data) ? data : []
      setTracks(
        list
          .filter((t: TrackOption) => t && t.id != null)
          .map((t: TrackOption) => ({ id: Number(t.id), name: String(t.name || `方向 #${t.id}`), enabled: t.enabled }))
      )
    } catch {
      // 静默忽略，仅影响方向下拉筛选
    }
  }

  useEffect(() => {
    void fetchCatalog()
    void fetchTracks()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  useEffect(() => {
    if (initialDiscoverOpen) {
      setDiscoverOpen(true)
    }
    if (initialPlatform) {
      setDiscoverPlatform(initialPlatform)
    }
    if (initialTrackId && initialTrackId > 0) {
      setDiscoverTrackId(String(initialTrackId))
    }
  }, [initialDiscoverOpen, initialPlatform, initialTrackId])

  const categories = useMemo(() => summary?.categories ?? [], [summary])

  const enabledEntriesForMerge = useMemo(
    () => entries.filter((e) => e.enabled).sort((a, b) => a.canonical.localeCompare(b.canonical, 'zh-CN')),
    [entries]
  )

  const isFilteringActive = Boolean(searchQuery.trim() || statusFilter !== 'ALL')

  const filteredEntries = useMemo(() => {
    const q = searchQuery.trim().toLowerCase()
    return entries.filter((e) => {
      if (statusFilter === 'ENABLED' && !e.enabled) return false
      if (statusFilter === 'DISABLED' && e.enabled) return false
      if (statusFilter === 'CUSTOM' && e.builtin) return false
      if (statusFilter === 'MODIFIED' && !e.modified && e.builtin) return false
      if (!q) return true
      if (e.canonical.toLowerCase().includes(q)) return true
      if (e.categoryLabel?.toLowerCase().includes(q)) return true
      return e.aliases.some((a) => a.toLowerCase().includes(q))
    })
  }, [entries, searchQuery, statusFilter])

  const groupedSections = useMemo(() => {
    const customItems: SkillCatalogEntry[] = []
    const byCategory = new Map<string, SkillCatalogEntry[]>()

    for (const entry of filteredEntries) {
      if (!entry.builtin) {
        customItems.push(entry)
      } else {
        const list = byCategory.get(entry.category)
        if (list) list.push(entry)
        else byCategory.set(entry.category, [entry])
      }
    }

    const sections: Array<{
      key: string
      label: string
      isCustomGroup: boolean
      items: SkillCatalogEntry[]
      enabledCount: number
      disabledCount: number
      modifiedCount: number
      previewText: string
    }> = []

    const buildPreview = (items: SkillCatalogEntry[]) => {
      const head = items.slice(0, 5).map((it) => it.canonical)
      return items.length > 5 ? `${head.join(' · ')} …` : head.join(' · ')
    }

    if (customItems.length > 0) {
      const enabledCount = customItems.filter((x) => x.enabled).length
      sections.push({
        key: CUSTOM_GROUP_KEY,
        label: '我的自定义与 JD 发现',
        isCustomGroup: true,
        items: customItems,
        enabledCount,
        disabledCount: customItems.length - enabledCount,
        modifiedCount: 0,
        previewText: buildPreview(customItems),
      })
    }

    const orderedCatCodes = categories.map((c) => c.code)
    for (const code of byCategory.keys()) {
      if (!orderedCatCodes.includes(code)) orderedCatCodes.push(code)
    }

    for (const code of orderedCatCodes) {
      const items = byCategory.get(code)
      if (!items || items.length === 0) continue
      const catMeta = categories.find((c) => c.code === code)
      const enabledCount = items.filter((x) => x.enabled).length
      const modifiedCount = items.filter((x) => x.modified).length
      sections.push({
        key: code,
        label: catMeta?.label || items[0].categoryLabel || code,
        isCustomGroup: false,
        items,
        enabledCount,
        disabledCount: items.length - enabledCount,
        modifiedCount,
        previewText: buildPreview(items),
      })
    }

    return sections
  }, [filteredEntries, categories])

  const isSectionExpanded = (key: string) =>
    isFilteringActive ? !filterCollapsedOverrides[key] : Boolean(expandedGroups[key])

  const ensureCustomGroupExpanded = () => {
    setExpandedGroups((prev) => ({ ...prev, [CUSTOM_GROUP_KEY]: true }))
    setFilterCollapsedOverrides((prev) => {
      if (!prev[CUSTOM_GROUP_KEY]) return prev
      const next = { ...prev }
      delete next[CUSTOM_GROUP_KEY]
      return next
    })
  }

  const toggleSection = (key: string) => {
    if (isFilteringActive) {
      const willExpand = Boolean(filterCollapsedOverrides[key])
      if (key !== CUSTOM_GROUP_KEY) {
        if (willExpand) {
          lastExpandedCategoryRef.current = key
        } else if (lastExpandedCategoryRef.current === key) {
          lastExpandedCategoryRef.current = null
        }
      }
      setFilterCollapsedOverrides((prev) => ({ ...prev, [key]: !prev[key] }))
    } else {
      const willExpand = !expandedGroups[key]
      if (key !== CUSTOM_GROUP_KEY) {
        if (willExpand) {
          lastExpandedCategoryRef.current = key
        } else if (lastExpandedCategoryRef.current === key) {
          lastExpandedCategoryRef.current = null
        }
      }
      setExpandedGroups((prev) => ({ ...prev, [key]: !prev[key] }))
    }
  }

  const allSectionsExpanded =
    groupedSections.length > 0 && groupedSections.every((sec) => isSectionExpanded(sec.key))

  const toggleExpandAllSections = () => {
    if (isFilteringActive) {
      if (allSectionsExpanded) {
        lastExpandedCategoryRef.current = null
        const next: Record<string, boolean> = {}
        for (const sec of groupedSections) next[sec.key] = true
        setFilterCollapsedOverrides(next)
      } else {
        setFilterCollapsedOverrides({})
      }
      return
    }
    if (allSectionsExpanded) {
      lastExpandedCategoryRef.current = null
      setExpandedGroups({})
    } else {
      const next: Record<string, boolean> = {}
      for (const sec of groupedSections) next[sec.key] = true
      setExpandedGroups(next)
    }
  }

  const openCreateModal = (prefillCanonical?: string) => {
    const lastCat = lastExpandedCategoryRef.current
    const lastValidExpanded =
      lastCat &&
      categories.some((c) => c.code === lastCat) &&
      (isFilteringActive ? !filterCollapsedOverrides[lastCat] : Boolean(expandedGroups[lastCat]))
        ? lastCat
        : undefined
    const expandedFromState = categories.find((c) => expandedGroups[c.code])?.code
    const expandedFromSections = groupedSections.find((s) => !s.isCustomGroup && isSectionExpanded(s.key))?.key
    const preferredCat = lastValidExpanded || expandedFromState || expandedFromSections || 'PRODUCT_OPS'
    setEditingEntry(null)
    setFormCanonical((prefillCanonical?.trim() || '').slice(0, 48))
    setFormCategory(preferredCat)
    setFormAliases([])
    setFormAliasInput('')
    setFormEnabled(true)
    setFormError(null)
    setEditorOpen(true)
  }

  const openEditModal = (entry: SkillCatalogEntry) => {
    setEditingEntry(entry)
    setFormCanonical(entry.canonical)
    setFormCategory(entry.category)
    setFormAliases([...entry.aliases])
    setFormAliasInput('')
    setFormEnabled(entry.enabled)
    setFormError(null)
    setEditorOpen(true)
  }

  const commitAliasDraft = (raw: string) => {
    const added = splitAliasesInput(raw)
    if (added.length === 0) return
    setFormAliases((prev) => {
      const merged = new Set(prev)
      for (const a of added) merged.add(a)
      return Array.from(merged).slice(0, 60)
    })
    setFormAliasInput('')
  }

  const handleSaveEntry = async () => {
    const cleanCanonical = formCanonical.trim().slice(0, 48)
    if (!cleanCanonical) {
      setFormError('请填写技能标准名称')
      return
    }
    const pendingFromInput = splitAliasesInput(formAliasInput)
    const finalAliases = Array.from(new Set([...formAliases, ...pendingFromInput]))

    setSavingEntry(true)
    setFormError(null)
    try {
      const isEdit = Boolean(editingEntry)
      const url = isEdit
        ? `${API_BASE}/api/skill-catalog/entries/${encodeURIComponent(editingEntry!.skillKey)}`
        : `${API_BASE}/api/skill-catalog/entries`
      const res = await fetch(url, {
        method: isEdit ? 'PUT' : 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          skillKey: editingEntry?.skillKey,
          canonical: cleanCanonical,
          category: formCategory,
          aliases: finalAliases.length > 0 ? finalAliases : [cleanCanonical.toLowerCase()],
          enabled: formEnabled,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data?.success) {
        setFormError(data?.message || '保存失败，请检查输入')
        return
      }
      const savedCanonical = String(data?.entry?.canonical || cleanCanonical).trim()
      const savedAliases: string[] = Array.isArray(data?.entry?.aliases)
        ? data.entry.aliases.map((a: unknown) => String(a))
        : finalAliases
      const savedCatLabel =
        String(data?.entry?.categoryLabel || categories.find((c) => c.code === formCategory)?.label || '')
      setEditorOpen(false)
      if (!isEdit) {
        ensureCustomGroupExpanded()
      }
      const activeQuery = searchQuery.trim().toLowerCase()
      if (activeQuery) {
        const matchesSaved =
          savedCanonical.toLowerCase().includes(activeQuery) ||
          savedCatLabel.toLowerCase().includes(activeQuery) ||
          savedAliases.some((a) => a.toLowerCase().includes(activeQuery))
        if (!matchesSaved) {
          setSearchQuery(savedCanonical)
          setFilterCollapsedOverrides({})
        }
      }
      setFeedback({ success: true, text: data.message || `已保存「${savedCanonical}」` })
      await fetchCatalog(true)
    } catch {
      setFormError('网络异常，保存技能词条失败')
    } finally {
      setSavingEntry(false)
    }
  }

  const handleToggleEntry = async (entry: SkillCatalogEntry, nextEnabled: boolean) => {
    if (togglingKey) return
    setTogglingKey(entry.skillKey)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/skill-catalog/entries/${encodeURIComponent(entry.skillKey)}/toggle`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled: nextEnabled }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data?.success) {
        setFeedback({ success: false, text: data?.message || '切换启停状态失败' })
        return
      }
      setFeedback({ success: true, text: data.message || `${nextEnabled ? '已启用' : '已停用'}「${entry.canonical}」` })
      await fetchCatalog(true)
    } catch {
      setFeedback({ success: false, text: '切换状态失败，请检查后端连接' })
    } finally {
      setTogglingKey(null)
    }
  }

  const handleConfirmDeleteOrReset = async () => {
    if (!deleteTarget || deleting) return
    setDeleting(true)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/skill-catalog/entries/${encodeURIComponent(deleteTarget.skillKey)}`, {
        method: 'DELETE',
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data?.success) {
        setFeedback({ success: false, text: data?.message || '操作失败' })
        return
      }
      setDeleteTarget(null)
      setFeedback({ success: true, text: data.message || '已完成操作' })
      await fetchCatalog(true)
    } catch {
      setFeedback({ success: false, text: '请求失败，请检查后端连接' })
    } finally {
      setDeleting(false)
    }
  }

  const handleConfirmResetAll = async () => {
    if (resetting) return
    setResetting(true)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/skill-catalog/reset`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ keepCustom: resetKeepCustom }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data?.success) {
        setFeedback({ success: false, text: data?.message || '恢复默认失败' })
        return
      }
      setResetDialogOpen(false)
      setFeedback({ success: true, text: data.message || '已恢复默认词库' })
      await fetchCatalog(true)
    } catch {
      setFeedback({ success: false, text: '恢复默认失败，请检查后端连接' })
    } finally {
      setResetting(false)
    }
  }

  const handleRecalculate = async () => {
    if (recalculating) return
    setRecalculating(true)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/skill-catalog/recalculate`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data?.success) {
        setFeedback({ success: false, text: data?.message || '重算初筛分失败' })
        return
      }
      setFeedback({ success: true, text: data.message || '已完成全平台规则初筛重算' })
    } catch {
      setFeedback({ success: false, text: '重算初筛分失败，请检查后端连接' })
    } finally {
      setRecalculating(false)
    }
  }

  // ==================== 从本地 JD 发现新词 ====================

  const runDiscovery = async (useAi: boolean) => {
    if (discovering) return
    setDiscovering(useAi ? 'ai' : 'local')
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/skill-catalog/discover`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          platform: discoverPlatform || 'all',
          trackId: discoverTrackId ? Number(discoverTrackId) : null,
          useAi,
          limit: 30,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data?.success) {
        setFeedback({ success: false, text: data?.message || '发现候选新词失败' })
        return
      }
      setDiscoveryMeta({
        mode: data.mode || 'LOCAL_RULE',
        aiConfigured: Boolean(data.aiConfigured),
        aiUsed: Boolean(data.aiUsed),
        aiFallbackReason: data.aiFallbackReason,
        scannedJobCount: Number(data.scannedJobCount || 0),
        jdValidCount: Number(data.jdValidCount || 0),
        message: String(data.message || ''),
      })
      const rawList: DiscoveryCandidate[] = Array.isArray(data.candidates) ? data.candidates : []
      setCandidates(
        rawList.map((c, idx) => ({
          ...c,
          id: `${c.term}-${idx}`,
          selected: idx < 10,
          action: c.suggestedAction === 'MERGE_ALIAS' && c.suggestedTargetKey ? 'MERGE_ALIAS' : 'NEW_SKILL',
          editCanonical: c.term,
          editCategory: c.suggestedCategory || 'GENERAL',
          editTargetKey: c.suggestedTargetKey || enabledEntriesForMerge[0]?.skillKey || '',
        }))
      )
    } catch {
      setFeedback({ success: false, text: '扫描本地 JD 失败，请检查后端连接' })
    } finally {
      setDiscovering(null)
    }
  }

  const selectedCandidates = useMemo(() => candidates.filter((c) => c.selected), [candidates])

  const handleApplyDiscoveries = async () => {
    if (selectedCandidates.length === 0 || applyingDiscoveries) return
    setApplyingDiscoveries(true)
    setFeedback(null)
    try {
      const payload = {
        items: selectedCandidates.map((c) => ({
          action: c.action,
          canonical: c.editCanonical.trim() || c.term,
          category: c.editCategory || 'GENERAL',
          aliases: c.suggestedAliases || [],
          targetSkillKey: c.action === 'MERGE_ALIAS' ? c.editTargetKey : null,
        })),
      }
      const res = await fetch(`${API_BASE}/api/skill-catalog/discover/apply`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data?.success) {
        setFeedback({ success: false, text: data?.message || '批量收录失败' })
        return
      }
      const appliedIds = new Set(selectedCandidates.map((c) => c.id))
      setCandidates((prev) => prev.filter((c) => !appliedIds.has(c.id)))
      ensureCustomGroupExpanded()
      setFeedback({ success: true, text: data.result?.message || '已收录所选技能词条' })
      await fetchCatalog(true)
    } catch {
      setFeedback({ success: false, text: '批量收录失败，请检查后端连接' })
    } finally {
      setApplyingDiscoveries(false)
    }
  }

  // ==================== 词包导出 / 导入 ====================

  const fetchExportJson = async () => {
    const sp = new URLSearchParams({ scope: exportScope })
    if (exportScope === 'category') sp.set('category', exportCategory)
    if (exportPackName.trim()) sp.set('packName', exportPackName.trim())
    const res = await fetch(`${API_BASE}/api/skill-catalog/export?${sp.toString()}`, { cache: 'no-store' })
    if (!res.ok) throw new Error(`HTTP ${res.status}`)
    return res.json()
  }

  const handleDownloadPack = async () => {
    if (exporting) return
    setExporting(true)
    try {
      const pack = await fetchExportJson()
      const jsonStr = JSON.stringify(pack, null, 2)
      const dateStr = new Date().toISOString().slice(0, 10)
      const res = await exportTextFile(`zeqi-skill-pack-${exportScope}-${dateStr}.json`, jsonStr, {
        mimeType: 'application/json;charset=utf-8',
        fallbackExt: 'json',
      })
      if (!res.ok) {
        setFeedback({ success: false, text: res.error })
      } else if (!res.cancelled) {
        setFeedback({
          success: true,
          text:
            res.method === 'desktop-dialog' && res.path
              ? `已导出词包至 ${res.path}（共 ${Array.isArray(pack.entries) ? pack.entries.length : 0} 条词条）`
              : `已导出词包「${res.fileName}」（共 ${Array.isArray(pack.entries) ? pack.entries.length : 0} 条词条）`,
        })
      }
    } catch {
      setFeedback({ success: false, text: '导出词包失败，请重试' })
    } finally {
      setExporting(false)
    }
  }

  const handleCopyPackJson = async () => {
    if (exporting) return
    setExporting(true)
    try {
      const pack = await fetchExportJson()
      await navigator.clipboard.writeText(JSON.stringify(pack, null, 2))
      setCopiedJson(true)
      setTimeout(() => setCopiedJson(false), 1800)
    } catch {
      setFeedback({ success: false, text: '复制词包 JSON 失败' })
    } finally {
      setExporting(false)
    }
  }

  const invalidateImportPreview = () => {
    importRequestId.current++
    setImportPreview(null)
    setImportError(null)
  }

  const handleImportFileChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0]
    if (!file) return
    e.target.value = ''
    importFileReader.current?.abort()
    importFileReader.current = null
    invalidateImportPreview()
    if (file.size > 1024 * 1024) {
      setImportError('词包文件过大（上限 1 MB），请检查文件')
      return
    }
    setImportJsonText('')
    const reader = new FileReader()
    importFileReader.current = reader
    reader.onload = () => {
      if (importFileReader.current !== reader) return
      importFileReader.current = null
      setImportJsonText(String(reader.result || ''))
    }
    reader.onerror = () => {
      if (importFileReader.current !== reader) return
      importFileReader.current = null
      setImportError('读取文件失败')
    }
    reader.readAsText(file, 'utf-8')
  }

  const executePackImport = async (dryRun: boolean) => {
    if (!importJsonText.trim() || importing || (!dryRun && !canConfirmImport)) return
    const snapshot = { textSnapshot: importJsonText, modeSnapshot: importMode }
    setImportError(null)
    let parsed: unknown
    try {
      parsed = JSON.parse(snapshot.textSnapshot.trim())
    } catch {
      setImportError('JSON 格式有误，请确认粘贴或上传的是完整的择栖技能词包 JSON')
      return
    }
    const packObj = Array.isArray(parsed) ? { schemaVersion: 1, entries: parsed } : parsed
    const requestId = ++importRequestId.current
    if (dryRun) setImportPreview(null)
    setImporting(dryRun ? 'preview' : 'apply')
    try {
      const res = await fetch(`${API_BASE}/api/skill-catalog/import`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          pack: packObj,
          mode: snapshot.modeSnapshot,
          dryRun,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (requestId !== importRequestId.current) return
      if (!res.ok || !data?.success) {
        setImportError(data?.message || '词包解析失败')
        return
      }
      const result: ImportPreviewResult = data.result
      if (dryRun) {
        setImportPreview({ ...snapshot, result })
      } else {
        setPackModalOpen(false)
        setImportPreview(null)
        setImportJsonText('')
        ensureCustomGroupExpanded()
        setFeedback({ success: true, text: result.message || '导入词包成功' })
        await fetchCatalog(true)
      }
    } catch {
      if (requestId === importRequestId.current) setImportError('请求失败，请检查后端连接')
    } finally {
      setImporting(null)
    }
  }

  const hasCustomizedAny = Boolean(
    summary && (summary.customCount > 0 || summary.modifiedBuiltinCount > 0 || summary.disabledCount > 0)
  )

  return (
    <div className="space-y-4 animate-in fade-in slide-in-from-bottom-4 duration-300">
      {/* 1. 顶部概览与核心动作卡片 */}
      <Card>
        <CardHeader className="pb-3">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <CardTitle className="flex flex-wrap items-center gap-2 text-base">
              <BookOpen className="h-4 w-4 text-teal-600 dark:text-teal-400 shrink-0" />
              <span>行业技能词库</span>
              {summary && (
                <span className="rounded-full bg-teal-500/12 text-teal-700 dark:text-teal-300 px-2 py-0.5 text-[11px] font-medium tabular-nums">
                  {summary.enabledCount} / {summary.totalCount} 条生效
                </span>
              )}
              <InfoTip
                maxWidth={380}
                content="决定「市场行情」统计哪些高频技能、10 维规则初筛与本地简历提取时哪些同义简称算作同一个技能。官方内置词库随择栖版本升级自动扩充；你的自定义词条、同义别名微调与停用记录保存在本机，互不冲突且随时可恢复默认。"
              />
            </CardTitle>

            <div className="flex flex-wrap items-center gap-2">
              <Button
                type="button"
                size="sm"
                onClick={() => setDiscoverOpen((prev) => !prev)}
                className="h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white text-xs px-3 gap-1.5"
              >
                <Sparkles className="h-3.5 w-3.5" />
                {discoverOpen ? '收起新词发现' : '从本地 JD 发现新词'}
              </Button>

              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => openCreateModal()}
                className="h-8 rounded-lg text-xs px-3 gap-1.5"
              >
                <Plus className="h-3.5 w-3.5" />
                新增技能
              </Button>

              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => {
                  invalidateImportPreview()
                  setPackModalOpen(true)
                }}
                className="h-8 rounded-lg text-xs px-3 gap-1.5"
              >
                <FileJson className="h-3.5 w-3.5" />
                词包导入/导出
              </Button>

              <Tooltip content="按当前词库重算所有平台的历史岗位初筛分，不消耗大模型额度。">
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={recalculating}
                  onClick={() => void handleRecalculate()}
                  className="h-8 rounded-lg text-xs px-3 gap-1.5"
                >
                  {recalculating ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <RefreshCw className="h-3.5 w-3.5" />}
                  {recalculating ? '重算中...' : '重算初筛分'}
                </Button>
              </Tooltip>

              {hasCustomizedAny && (
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  onClick={() => {
                    setResetKeepCustom(true)
                    setResetDialogOpen(true)
                  }}
                  className="h-8 rounded-lg text-xs px-2.5 text-muted-foreground hover:text-foreground gap-1"
                >
                  <RotateCcw className="h-3.5 w-3.5" />
                  恢复默认
                </Button>
              )}
            </div>
          </div>
        </CardHeader>

        <CardContent className="space-y-3">
          {summary && (
            <div className="grid grid-cols-2 sm:grid-cols-4 gap-2.5">
              <div className="rounded-xl border border-border/60 bg-slate-50/70 dark:bg-white/[0.03] px-3 py-2">
                <div className="text-[11px] text-muted-foreground">官方内置基准</div>
                <div className="text-lg font-bold tabular-nums text-foreground">{summary.builtinCount}</div>
              </div>
              <div className="rounded-xl border border-border/60 bg-slate-50/70 dark:bg-white/[0.03] px-3 py-2">
                <div className="text-[11px] text-muted-foreground">当前已启用</div>
                <div className="text-lg font-bold tabular-nums text-teal-600 dark:text-teal-400">{summary.enabledCount}</div>
              </div>
              <div className="rounded-xl border border-border/60 bg-slate-50/70 dark:bg-white/[0.03] px-3 py-2">
                <div className="text-[11px] text-muted-foreground">个人新增 / JD 发现</div>
                <div className="text-lg font-bold tabular-nums text-violet-600 dark:text-violet-400">{summary.customCount}</div>
              </div>
              <div className="rounded-xl border border-border/60 bg-slate-50/70 dark:bg-white/[0.03] px-3 py-2">
                <div className="text-[11px] text-muted-foreground">已微调 / 已停用</div>
                <div className="text-lg font-bold tabular-nums text-amber-600 dark:text-amber-400">
                  {summary.modifiedBuiltinCount} / {summary.disabledCount}
                </div>
              </div>
            </div>
          )}

          {feedback && (
            <div
              role="status"
              className={`flex items-center justify-between gap-2 rounded-xl border px-3 py-2 text-xs ${
                feedback.success
                  ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-rose-500/30 bg-rose-500/10 text-rose-800 dark:text-rose-200'
              }`}
            >
              <span>{feedback.text}</span>
              <button
                type="button"
                aria-label="关闭提示"
                onClick={() => setFeedback(null)}
                className="p-0.5 rounded hover:bg-black/5 dark:hover:bg-white/10"
              >
                <X className="h-3.5 w-3.5" />
              </button>
            </div>
          )}
        </CardContent>
      </Card>

      {/* 2. 从本地已采集 JD 发现候选新词面板（可展开） */}
      {discoverOpen && (
        <Card className="border-teal-500/30 bg-gradient-to-b from-teal-500/[0.03] to-transparent">
          <CardHeader className="pb-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <CardTitle className="flex items-center gap-2 text-sm font-semibold">
                <Wand2 className="h-4 w-4 text-teal-600 dark:text-teal-400" />
                <span>从本地已采集岗位发现行业新词</span>
                <InfoTip
                  maxWidth={360}
                  content="0-Key 本机规则会聚合各平台原生岗位标签与 JD 要求高频词；若已配置大模型，也可按需使用 AI 提炼行业专属工具/证书与归并建议（发往模型前自动脱敏，且每条候选均须回源命中真实岗位，严禁编造）。"
                />
              </CardTitle>
              <button
                type="button"
                aria-label="收起新词发现"
                onClick={() => setDiscoverOpen(false)}
                className="text-xs text-muted-foreground hover:text-foreground inline-flex items-center gap-1"
              >
                <X className="h-3.5 w-3.5" />
                收起
              </button>
            </div>
          </CardHeader>

          <CardContent className="space-y-3">
            <div className="flex flex-wrap items-end gap-2.5">
              <div className="space-y-1 min-w-[130px]">
                <Label className="text-[11px] text-muted-foreground">扫描平台范围</Label>
                <Select
                  value={discoverPlatform}
                  onChange={(e) => setDiscoverPlatform(e.target.value)}
                  className="h-8 text-xs"
                >
                  <option value="all">全部已采平台</option>
                  <option value="boss">Boss 直聘</option>
                  <option value="zhilian">智联招聘</option>
                  <option value="liepin">猎聘</option>
                  <option value="job51">前程无忧 51job</option>
                  <option value="gxrc">广西人才网</option>
                </Select>
              </div>

              <div className="space-y-1 min-w-[170px] flex-1 max-w-xs">
                <Label className="text-[11px] text-muted-foreground">限定求职方向（可选）</Label>
                <Select
                  value={discoverTrackId}
                  onChange={(e) => setDiscoverTrackId(e.target.value)}
                  className="h-8 text-xs"
                >
                  <option value="">全部求职方向</option>
                  {tracks.map((t) => (
                    <option key={t.id} value={String(t.id)}>
                      {t.name}
                    </option>
                  ))}
                </Select>
              </div>

              <div className="flex flex-wrap items-center gap-2">
                <Button
                  type="button"
                  size="sm"
                  disabled={discovering !== null}
                  onClick={() => void runDiscovery(false)}
                  className="h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white text-xs px-3 gap-1.5"
                >
                  {discovering === 'local' ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Search className="h-3.5 w-3.5" />}
                  {discovering === 'local' ? '扫描中...' : '0-Key 本机发现'}
                </Button>

                <Tooltip
                  content={
                    aiConfigured
                      ? '抽取最多 28 条脱敏岗位样本，用大模型提炼细分行业专属技能与别名归并建议，所有结果均会本地回源核验。'
                      : '当前未配置大模型 API Key，请先在「模型与服务」中配置后使用；0-Key 本机发现始终可用。'
                  }
                >
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={discovering !== null || !aiConfigured}
                    onClick={() =>
                      confirmAiAction({
                        title: '确认发起 AI 行业新词深度提炼？',
                        description: '将抽取最多 28 条本地脱敏岗位样本，调用大模型提炼细分行业专属技能与别名归并建议（结果会在本地回源核验）。',
                        confirmLabel: '确认提炼',
                        onConfirm: () => void runDiscovery(true),
                      })
                    }
                    className="h-8 rounded-lg text-xs px-3 gap-1.5 border-violet-500/35 text-violet-700 dark:text-violet-300 hover:bg-violet-500/10"
                  >
                    {discovering === 'ai' ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Sparkles className="h-3.5 w-3.5" />}
                    {discovering === 'ai' ? 'AI 提炼中...' : 'AI 深度提炼'}
                  </Button>
                </Tooltip>
              </div>
            </div>

            {discoveryMeta && (
              <div className="space-y-2 pt-1">
                <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-slate-100/80 dark:bg-white/[0.04] px-3 py-2 text-xs">
                  <div className="flex flex-wrap items-center gap-2">
                    <span
                      className={`rounded-full px-2 py-0.5 text-[10.5px] font-semibold ${
                        discoveryMeta.aiUsed
                          ? 'bg-violet-500/15 text-violet-700 dark:text-violet-300'
                          : 'bg-teal-500/15 text-teal-700 dark:text-teal-300'
                      }`}
                    >
                      {discoveryMeta.aiUsed ? 'AI 提炼 · 已回源核验' : '0-Key 本机规则'}
                    </span>
                    <span className="text-muted-foreground">{discoveryMeta.message}</span>
                  </div>
                  {candidates.length > 0 && (
                    <div className="flex items-center gap-2 shrink-0">
                      <button
                        type="button"
                        onClick={() => {
                          const allSelected = candidates.every((c) => c.selected)
                          setCandidates((prev) => prev.map((c) => ({ ...c, selected: !allSelected })))
                        }}
                        className="text-[11px] text-teal-700 dark:text-teal-300 hover:underline"
                      >
                        {candidates.every((c) => c.selected) ? '取消全选' : '全选'}
                      </button>
                      <Button
                        type="button"
                        size="sm"
                        disabled={selectedCandidates.length === 0 || applyingDiscoveries}
                        onClick={() => void handleApplyDiscoveries()}
                        className="h-7 rounded-lg bg-primary text-primary-foreground text-xs px-2.5 gap-1"
                      >
                        {applyingDiscoveries ? (
                          <Loader2 className="h-3 w-3 animate-spin" />
                        ) : (
                          <CheckCircle2 className="h-3 w-3" />
                        )}
                        {applyingDiscoveries ? '收录中...' : `确认收录所选 (${selectedCandidates.length})`}
                      </Button>
                    </div>
                  )}
                </div>

                {discoveryMeta.aiFallbackReason && (
                  <div className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-3 py-1.5 text-[11.5px] text-amber-800 dark:text-amber-200">
                    {discoveryMeta.aiFallbackReason}
                  </div>
                )}

                {candidates.length === 0 ? (
                  <div className="rounded-xl border border-dashed border-border px-4 py-6 text-center text-xs text-muted-foreground">
                    暂无待收录候选新词。可切换扫描平台/方向，或待采集更多新岗位后再来扫描。
                  </div>
                ) : (
                  <div className="max-h-[420px] overflow-y-auto space-y-2 pr-1">
                    {candidates.map((c) => (
                      <div
                        key={c.id}
                        className={`rounded-xl border p-2.5 transition-colors ${
                          c.selected
                            ? 'border-teal-500/40 bg-teal-500/[0.04]'
                            : 'border-border/70 bg-white/60 dark:bg-white/[0.02]'
                        }`}
                      >
                        <div className="flex flex-wrap items-center gap-2">
                          <label className="inline-flex items-center gap-2 cursor-pointer min-w-0">
                            <input
                              type="checkbox"
                              checked={c.selected}
                              onChange={(e) =>
                                setCandidates((prev) =>
                                  prev.map((x) => (x.id === c.id ? { ...x, selected: e.target.checked } : x))
                                )
                              }
                              className="h-4 w-4 rounded border-slate-300 accent-teal-600"
                            />
                            <Input
                              value={c.editCanonical}
                              onChange={(e) =>
                                setCandidates((prev) =>
                                  prev.map((x) => (x.id === c.id ? { ...x, editCanonical: e.target.value } : x))
                                )
                              }
                              aria-label={`候选词 ${c.term} 展示名称`}
                              className="h-7 w-40 text-xs font-medium"
                            />
                          </label>

                          <span className="rounded-full bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 px-2 py-0.5 text-[10.5px] font-medium tabular-nums">
                            命中 {c.jobCount} 岗 · {c.coveragePct}%
                          </span>
                          <span className="rounded-full bg-slate-500/10 text-muted-foreground px-2 py-0.5 text-[10.5px]">
                            {DISCOVERY_SOURCE_LABEL[c.source] || c.source}
                          </span>

                          <div className="flex flex-wrap items-center gap-1.5 ml-auto">
                            <Select
                              value={c.action}
                              onChange={(e) =>
                                setCandidates((prev) =>
                                  prev.map((x) =>
                                    x.id === c.id
                                      ? { ...x, action: e.target.value === 'MERGE_ALIAS' ? 'MERGE_ALIAS' : 'NEW_SKILL' }
                                      : x
                                  )
                                )
                              }
                              className="h-7 text-[11.5px] w-32"
                            >
                              <option value="NEW_SKILL">收录为新技能</option>
                              <option value="MERGE_ALIAS">合并为已有别名</option>
                            </Select>

                            {c.action === 'NEW_SKILL' ? (
                              <Select
                                value={c.editCategory}
                                onChange={(e) =>
                                  setCandidates((prev) =>
                                    prev.map((x) => (x.id === c.id ? { ...x, editCategory: e.target.value } : x))
                                  )
                                }
                                className="h-7 text-[11.5px] w-40"
                              >
                                {categories.map((cat) => (
                                  <option key={cat.code} value={cat.code}>
                                    {cat.label}
                                  </option>
                                ))}
                              </Select>
                            ) : (
                              <Select
                                value={c.editTargetKey}
                                onChange={(e) =>
                                  setCandidates((prev) =>
                                    prev.map((x) => (x.id === c.id ? { ...x, editTargetKey: e.target.value } : x))
                                  )
                                }
                                className="h-7 text-[11.5px] w-44"
                              >
                                {enabledEntriesForMerge.map((target) => (
                                  <option key={target.skillKey} value={target.skillKey}>
                                    归入：{target.canonical}
                                  </option>
                                ))}
                              </Select>
                            )}
                          </div>
                        </div>

                        <div className="mt-1.5 pl-6 flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-muted-foreground">
                          <span>{c.reason}</span>
                          {c.sampleJobTitles.length > 0 && (
                            <span className="text-slate-500 dark:text-slate-400">
                              示例岗位：{c.sampleJobTitles.join(' / ')}
                            </span>
                          )}
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}
          </CardContent>
        </Card>
      )}

      {/* 3. 按行业大类折叠的词库目录（默认收起，搜索/筛选自动展开，组内双列紧凑卡片） */}
      <Card>
        <CardHeader className="pb-3">
          <div className="flex flex-wrap items-center justify-between gap-2.5">
            <div className="relative flex-1 min-w-[220px] max-w-md">
              <Search className="h-3.5 w-3.5 text-muted-foreground absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
              <Input
                value={searchQuery}
                onChange={(e) => {
                  setSearchQuery(e.target.value)
                  setFilterCollapsedOverrides({})
                }}
                placeholder="搜索技能名、同义简称或行业大类（如：千川、Revit、CPA）..."
                className="h-8 pl-8 pr-8 text-xs"
              />
              {searchQuery && (
                <button
                  type="button"
                  aria-label="清空搜索"
                  onClick={() => {
                    setSearchQuery('')
                    setFilterCollapsedOverrides({})
                  }}
                  className="absolute right-2 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              )}
            </div>

            <div className="flex flex-wrap items-center gap-2">
              <div className="flex flex-wrap items-center gap-1 rounded-lg bg-slate-100/80 dark:bg-white/[0.05] p-0.5 text-[11.5px]">
                {(
                  [
                    { id: 'ALL', label: '全部' },
                    { id: 'ENABLED', label: '已启用' },
                    { id: 'CUSTOM', label: '自定义' },
                    { id: 'MODIFIED', label: '已微调' },
                    { id: 'DISABLED', label: '已停用' },
                  ] as Array<{ id: StatusFilter; label: string }>
                ).map((tab) => (
                  <button
                    key={tab.id}
                    type="button"
                    onClick={() => {
                      setStatusFilter(tab.id)
                      setFilterCollapsedOverrides({})
                    }}
                    className={`rounded-md px-2.5 py-1 font-medium transition-colors cursor-pointer ${
                      statusFilter === tab.id
                        ? 'bg-white dark:bg-slate-800 text-foreground shadow-xs'
                        : 'text-muted-foreground hover:text-foreground'
                    }`}
                  >
                    {tab.label}
                  </button>
                ))}
              </div>

              {groupedSections.length > 0 && (
                <button
                  type="button"
                  onClick={toggleExpandAllSections}
                  className="h-7 rounded-lg px-2 text-[11.5px] font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-500/10 transition-colors whitespace-nowrap cursor-pointer"
                >
                  {allSectionsExpanded ? '全部收起' : '全部展开'}
                </button>
              )}
            </div>
          </div>
        </CardHeader>

        <CardContent>
          {loading ? (
            <div className="py-10 text-center text-xs text-muted-foreground flex items-center justify-center gap-2">
              <Loader2 className="h-4 w-4 animate-spin" />
              正在加载行业技能词库...
            </div>
          ) : groupedSections.length === 0 ? (
            <div className="rounded-xl border border-dashed border-border px-4 py-10 text-center space-y-2">
              <p className="text-xs text-muted-foreground">当前筛选条件下没有匹配的技能词条。</p>
              <div className="flex items-center justify-center gap-2">
                {isFilteringActive && (
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    onClick={() => {
                      setSearchQuery('')
                      setStatusFilter('ALL')
                      setFilterCollapsedOverrides({})
                    }}
                    className="h-7 text-xs"
                  >
                    重置筛选条件
                  </Button>
                )}
                <Button type="button" size="sm" onClick={() => openCreateModal(searchQuery)} className="h-7 text-xs gap-1">
                  <Plus className="h-3.5 w-3.5" />
                  新增「{searchQuery.trim() || '自定义技能'}」
                </Button>
              </div>
            </div>
          ) : (
            <div className="space-y-2">
              {groupedSections.map((section) => {
                const expanded = isSectionExpanded(section.key)
                return (
                  <section
                    key={section.key}
                    className={`rounded-xl border overflow-hidden transition-colors ${
                      section.isCustomGroup
                        ? 'border-teal-500/30 bg-teal-500/[0.02]'
                        : 'border-border/70 bg-white/75 dark:bg-white/[0.015]'
                    }`}
                  >
                    <button
                      type="button"
                      onClick={() => toggleSection(section.key)}
                      aria-expanded={expanded}
                      className="flex w-full items-center justify-between gap-3 px-3.5 py-2.5 text-left hover:bg-slate-50/90 dark:hover:bg-white/[0.03] transition-colors cursor-pointer"
                    >
                      <div className="flex items-center gap-2 shrink-0 min-w-0">
                        <span className="text-sm font-semibold text-foreground whitespace-nowrap">
                          {section.label}
                        </span>
                        <span
                          className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium tabular-nums whitespace-nowrap ${
                            section.isCustomGroup
                              ? 'bg-teal-500/15 text-teal-700 dark:text-teal-300'
                              : 'bg-slate-100 dark:bg-white/[0.08] text-slate-600 dark:text-slate-300'
                          }`}
                        >
                          {isFilteringActive
                            ? `命中 ${section.items.length} 条`
                            : `${section.enabledCount} / ${section.items.length} 生效`}
                        </span>
                        {section.modifiedCount > 0 && (
                          <span className="rounded-full bg-amber-500/12 px-1.5 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300 tabular-nums whitespace-nowrap">
                            {section.modifiedCount} 微调
                          </span>
                        )}
                        {section.disabledCount > 0 && (
                          <span className="rounded-full bg-slate-500/12 px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground tabular-nums whitespace-nowrap">
                            {section.disabledCount} 停用
                          </span>
                        )}
                      </div>

                      {!expanded && (
                        <span className="hidden md:block flex-1 truncate text-right text-[11.5px] text-muted-foreground/85 pr-1">
                          {section.previewText}
                        </span>
                      )}

                      <ChevronDown
                        className={`h-4 w-4 shrink-0 text-muted-foreground transition-transform duration-200 ${
                          expanded ? 'rotate-180 text-foreground' : ''
                        }`}
                      />
                    </button>

                    {expanded && (
                      <div className="border-t border-border/60 bg-slate-50/45 dark:bg-black/10 p-2.5 grid grid-cols-1 xl:grid-cols-2 gap-2">
                        {section.items.map((entry) => {
                          const srcMeta = SOURCE_LABELS[entry.source] || SOURCE_LABELS.BUILTIN
                          const isAliasExpanded = Boolean(expandedAliasKeys[entry.skillKey])
                          const visibleAliases = isAliasExpanded ? entry.aliases : entry.aliases.slice(0, 8)
                          const hiddenCount = entry.aliases.length - visibleAliases.length

                          return (
                            <div
                              key={entry.skillKey}
                              className={`flex flex-col justify-between gap-2 rounded-xl border px-3 py-2.5 transition-colors ${
                                entry.enabled
                                  ? 'border-border/70 bg-white dark:bg-[#141a26]/85 hover:border-teal-500/35'
                                  : 'border-border/50 bg-slate-100/75 dark:bg-white/[0.02] opacity-65'
                              }`}
                            >
                              <div className="flex items-start justify-between gap-2">
                                <div className="flex flex-1 flex-wrap items-center gap-1.5 min-w-0">
                                  <span
                                    title={entry.canonical}
                                    className={`min-w-0 max-w-full text-[13px] font-semibold leading-snug [overflow-wrap:anywhere] ${
                                      entry.enabled ? 'text-foreground' : 'line-through text-muted-foreground'
                                    }`}
                                  >
                                    {entry.canonical}
                                  </span>
                                  {section.isCustomGroup && (
                                    <span className="rounded-md bg-slate-100 dark:bg-white/[0.08] px-1.5 py-0.5 text-[10px] text-slate-600 dark:text-slate-300">
                                      {entry.categoryLabel}
                                    </span>
                                  )}
                                  {(!entry.builtin || entry.modified) && (
                                    <span className={`rounded-full border px-1.5 py-0.5 text-[10px] font-medium leading-none ${srcMeta.cls}`}>
                                      {srcMeta.label}
                                    </span>
                                  )}
                                  {!entry.enabled && (
                                    <span className="rounded-full bg-slate-500/15 text-slate-600 dark:text-slate-300 px-1.5 py-0.5 text-[10px] font-medium leading-none">
                                      已停用
                                    </span>
                                  )}
                                </div>

                                <div className="flex items-center gap-1.5 shrink-0">
                                  <Tooltip content={entry.enabled ? '点击停用（不再参与行情统计与匹配）' : '点击重新启用'}>
                                    <div className="inline-flex items-center">
                                      <Switch
                                        size="sm"
                                        checked={entry.enabled}
                                        disabled={togglingKey === entry.skillKey}
                                        onCheckedChange={(checked) => void handleToggleEntry(entry, checked)}
                                        aria-label={`${entry.enabled ? '停用' : '启用'} ${entry.canonical}`}
                                      />
                                    </div>
                                  </Tooltip>

                                  <Button
                                    type="button"
                                    variant="ghost"
                                    size="sm"
                                    onClick={() => openEditModal(entry)}
                                    className="h-7 rounded-md px-2 text-xs text-muted-foreground hover:text-foreground gap-1"
                                  >
                                    <Edit3 className="h-3 w-3" />
                                    编辑
                                  </Button>

                                  {entry.builtin ? (
                                    entry.modified && (
                                      <Tooltip content="还原为官方内置默认名称、别名与启用状态">
                                        <Button
                                          type="button"
                                          variant="ghost"
                                          size="sm"
                                          onClick={() => setDeleteTarget(entry)}
                                          className="h-7 rounded-md px-1.5 text-xs text-amber-700 dark:text-amber-300 hover:bg-amber-500/10"
                                          aria-label={`还原 ${entry.canonical}`}
                                        >
                                          <RotateCcw className="h-3 w-3" />
                                        </Button>
                                      </Tooltip>
                                    )
                                  ) : (
                                    <Tooltip content="删除自定义词条">
                                      <Button
                                        type="button"
                                        variant="ghost"
                                        size="sm"
                                        onClick={() => setDeleteTarget(entry)}
                                        className="h-7 rounded-md px-1.5 text-xs text-rose-600 dark:text-rose-400 hover:bg-rose-500/10"
                                        aria-label={`删除 ${entry.canonical}`}
                                      >
                                        <Trash2 className="h-3 w-3" />
                                      </Button>
                                    </Tooltip>
                                  )}
                                </div>
                              </div>

                              <div className="flex flex-wrap items-center gap-1">
                                {visibleAliases.map((alias) => (
                                  <span
                                    key={alias}
                                    className="rounded-md border border-border/65 bg-slate-50/90 dark:bg-white/[0.04] px-1.5 py-0.5 text-[11px] text-slate-600 dark:text-slate-300 leading-none"
                                  >
                                    {alias}
                                  </span>
                                ))}
                                {hiddenCount > 0 && (
                                  <button
                                    type="button"
                                    onClick={() =>
                                      setExpandedAliasKeys((prev) => ({ ...prev, [entry.skillKey]: true }))
                                    }
                                    className="text-[11px] text-teal-700 dark:text-teal-300 hover:underline px-1 cursor-pointer"
                                  >
                                    +{hiddenCount}
                                  </button>
                                )}
                                {isAliasExpanded && entry.aliases.length > 8 && (
                                  <button
                                    type="button"
                                    onClick={() =>
                                      setExpandedAliasKeys((prev) => ({ ...prev, [entry.skillKey]: false }))
                                    }
                                    className="text-[11px] text-muted-foreground hover:underline px-1 cursor-pointer"
                                  >
                                    收起
                                  </button>
                                )}
                              </div>
                            </div>
                          )
                        })}
                      </div>
                    )}
                  </section>
                )
              })}
            </div>
          )}
        </CardContent>
      </Card>

      {/* 弹窗 1：新增 / 编辑技能词条 */}
      <ConfirmDialog
        open={editorOpen}
        onClose={() => !savingEntry && setEditorOpen(false)}
        onConfirm={() => void handleSaveEntry()}
        tone="info"
        icon={<BookOpen className="h-[18px] w-[18px]" />}
        title={editingEntry ? `编辑技能词条 · ${editingEntry.canonical}` : '新增自定义技能词条'}
        subtitle={
          editingEntry?.builtin
            ? '修改会保存在本机覆盖层，官方升级不丢失，随时可一键还原默认。'
            : '新增后会即时用于市场行情统计、10 维规则评分与本地简历技能提取。'
        }
        confirmLabel="保存词条"
        loading={savingEntry}
        loadingLabel="保存中..."
        maxWidthClassName="max-w-xl"
      >
        <div className="space-y-3.5 text-left">
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <div className="space-y-1.5">
              <Label htmlFor="skill-canonical" className="text-xs font-medium">
                技能标准展示名 *
              </Label>
              <Input
                id="skill-canonical"
                value={formCanonical}
                onChange={(e) => setFormCanonical(e.target.value)}
                placeholder="如：BIM/Revit、生意参谋、临床监查CRA"
                maxLength={48}
                className="h-8 text-xs"
              />
            </div>

            <div className="space-y-1.5">
              <Label htmlFor="skill-category" className="text-xs font-medium">
                所属行业大类
              </Label>
              <Select
                id="skill-category"
                value={formCategory}
                onChange={(e) => setFormCategory(e.target.value)}
                className="h-8 text-xs"
              >
                {categories.map((cat) => (
                  <option key={cat.code} value={cat.code}>
                    {cat.label}
                  </option>
                ))}
              </Select>
            </div>
          </div>

          <div className="space-y-1.5">
            <Label htmlFor="skill-alias-input" className="text-xs font-medium">
              同义简称 / 匹配别名（JD 或简历命中任意一个即视为同一技能）
            </Label>
            <div className="flex gap-2">
              <Input
                id="skill-alias-input"
                value={formAliasInput}
                onChange={(e) => setFormAliasInput(e.target.value)}
                onKeyDown={(e) => {
                  if (isImeSafeEnter(e)) {
                    e.preventDefault()
                    commitAliasDraft(formAliasInput)
                  }
                }}
                placeholder="输入别名按回车添加，支持用逗号/顿号一次粘贴多个..."
                className="h-8 text-xs flex-1"
              />
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => commitAliasDraft(formAliasInput)}
                className="h-8 text-xs shrink-0"
              >
                添加别名
              </Button>
            </div>

            <div className="flex flex-wrap gap-1.5 min-h-[34px] rounded-lg border border-border/70 bg-slate-50/70 dark:bg-white/[0.03] p-2">
              {formAliases.length === 0 ? (
                <span className="text-[11px] text-muted-foreground">
                  暂未单独填写别名（保存时默认自动用标准名称本身进行匹配）
                </span>
              ) : (
                formAliases.map((alias) => (
                  <span
                    key={alias}
                    className="inline-flex items-center gap-1 rounded-md border border-teal-500/30 bg-teal-500/10 px-2 py-0.5 text-[11px] text-teal-800 dark:text-teal-200"
                  >
                    <span>{alias}</span>
                    <button
                      type="button"
                      aria-label={`移除别名 ${alias}`}
                      onClick={() => setFormAliases((prev) => prev.filter((a) => a !== alias))}
                      className="hover:text-rose-600"
                    >
                      <X className="h-3 w-3" />
                    </button>
                  </span>
                ))
              )}
            </div>
          </div>

          <div className="flex items-center justify-between rounded-lg border border-border/60 px-3 py-2">
            <div>
              <div className="text-xs font-medium">启用本词条</div>
              <div className="text-[11px] text-muted-foreground">停用后不再出现在市场行情和本地简历自动提取中</div>
            </div>
            <Switch checked={formEnabled} onCheckedChange={setFormEnabled} />
          </div>

          {editingEntry?.builtin && editingEntry.builtinAliases && editingEntry.builtinAliases.length > 0 && (
            <div className="rounded-lg bg-slate-100/80 dark:bg-white/[0.04] px-3 py-2 text-[11px] text-muted-foreground space-y-1">
              <div className="font-medium text-foreground/80">官方内置参考（{editingEntry.builtinCanonical}）</div>
              <div className="break-words">{editingEntry.builtinAliases.join('、')}</div>
            </div>
          )}

          {formError && (
            <div role="alert" className="rounded-lg border border-rose-500/30 bg-rose-500/10 px-3 py-1.5 text-xs text-rose-700 dark:text-rose-300">
              {formError}
            </div>
          )}
        </div>
      </ConfirmDialog>

      {/* 弹窗 2：单条删除 / 还原确认 */}
      <ConfirmDialog
        open={Boolean(deleteTarget)}
        onClose={() => !deleting && setDeleteTarget(null)}
        onConfirm={() => void handleConfirmDeleteOrReset()}
        tone={deleteTarget?.builtin ? 'warning' : 'danger'}
        title={deleteTarget?.builtin ? `恢复内置默认 · ${deleteTarget.canonical}` : `删除自定义词条 · ${deleteTarget?.canonical ?? ''}`}
        description={
          deleteTarget?.builtin
            ? '确认后将移除你对该内置词条的名称/别名修改与停用标记，恢复为官方默认状态。'
            : '删除后该自定义词条将不再参与市场行情统计与匹配（不影响已入库的岗位与简历原文）。'
        }
        confirmLabel={deleteTarget?.builtin ? '确认还原' : '确认删除'}
        loading={deleting}
      />

      {/* 弹窗 3：一键恢复默认确认 */}
      <ConfirmDialog
        open={resetDialogOpen}
        onClose={() => !resetting && setResetDialogOpen(false)}
        onConfirm={() => void handleConfirmResetAll()}
        tone="warning"
        title="恢复行业技能词库默认设置"
        description="将所有已微调或已停用的官方内置词条恢复到出厂默认状态。"
        confirmLabel="确认恢复"
        loading={resetting}
      >
        <label className="flex items-start gap-2 rounded-lg border border-border/70 bg-slate-50/70 dark:bg-white/[0.03] p-2.5 text-xs cursor-pointer">
          <input
            type="checkbox"
            checked={resetKeepCustom}
            onChange={(e) => setResetKeepCustom(e.target.checked)}
            className="mt-0.5 h-4 w-4 accent-teal-600"
          />
          <span>
            <strong className="font-medium text-foreground">保留我自己新增和从 JD 发现的自定义词条</strong>
            <span className="block text-[11px] text-muted-foreground mt-0.5">
              取消勾选则会清空全部自定义词条，彻底回到纯净官方词库。
            </span>
          </span>
        </label>
      </ConfirmDialog>

      {/* 弹窗 4：JSON 词包导入 / 导出 */}
      <ConfirmDialog
        open={packModalOpen}
        onClose={() => {
          if (importing || exporting) return
          importFileReader.current?.abort()
          importFileReader.current = null
          invalidateImportPreview()
          setPackModalOpen(false)
        }}
        tone="info"
        icon={<FileJson className="h-[18px] w-[18px]" />}
        title="行业词包导入与导出"
        subtitle="通过轻巧的 JSON 词包备份个人定制，或与其他求职者分享细分行业词库。"
        hideCancel
        confirmLabel="关闭"
        onConfirm={() => setPackModalOpen(false)}
        maxWidthClassName="max-w-2xl"
      >
        <div className="space-y-3.5 text-left">
          <div className="inline-flex rounded-lg bg-slate-100/80 dark:bg-white/[0.06] p-0.5 text-xs">
            <button
              type="button"
              onClick={() => setPackTab('export')}
              className={`inline-flex items-center gap-1.5 rounded-md px-3 py-1.5 font-medium transition-colors ${
                packTab === 'export'
                  ? 'bg-white dark:bg-slate-800 text-foreground shadow-xs'
                  : 'text-muted-foreground hover:text-foreground'
              }`}
            >
              <Download className="h-3.5 w-3.5" />
              导出词包
            </button>
            <button
              type="button"
              onClick={() => setPackTab('import')}
              className={`inline-flex items-center gap-1.5 rounded-md px-3 py-1.5 font-medium transition-colors ${
                packTab === 'import'
                  ? 'bg-white dark:bg-slate-800 text-foreground shadow-xs'
                  : 'text-muted-foreground hover:text-foreground'
              }`}
            >
              <Upload className="h-3.5 w-3.5" />
              导入词包
            </button>
          </div>

          {packTab === 'export' ? (
            <div className="space-y-3">
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <div className="space-y-1.5">
                  <Label className="text-xs font-medium">导出范围</Label>
                  <Select
                    value={exportScope}
                    onChange={(e) =>
                      setExportScope(
                        e.target.value === 'all' ? 'all' : e.target.value === 'category' ? 'category' : 'custom'
                      )
                    }
                    className="h-8 text-xs"
                  >
                    <option value="custom">仅个人新增与微调词条（推荐分享/备份）</option>
                    <option value="category">按单个行业大类导出</option>
                    <option value="all">全量已启用词条</option>
                  </Select>
                </div>

                {exportScope === 'category' ? (
                  <div className="space-y-1.5">
                    <Label className="text-xs font-medium">选择行业大类</Label>
                    <Select
                      value={exportCategory}
                      onChange={(e) => setExportCategory(e.target.value)}
                      className="h-8 text-xs"
                    >
                      {categories.map((cat) => (
                        <option key={cat.code} value={cat.code}>
                          {cat.label}（{cat.enabledCount} 条）
                        </option>
                      ))}
                    </Select>
                  </div>
                ) : (
                  <div className="space-y-1.5">
                    <Label className="text-xs font-medium">词包名称（选填）</Label>
                    <Input
                      value={exportPackName}
                      onChange={(e) => setExportPackName(e.target.value)}
                      placeholder="如：跨境电商运营精选词包"
                      className="h-8 text-xs"
                    />
                  </div>
                )}
              </div>

              <div className="flex flex-wrap items-center gap-2 pt-1">
                <Button
                  type="button"
                  size="sm"
                  disabled={exporting}
                  onClick={() => void handleDownloadPack()}
                  className="h-8 text-xs gap-1.5 bg-teal-600 hover:bg-teal-700 text-white"
                >
                  {exporting ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Download className="h-3.5 w-3.5" />}
                  下载 JSON 词包文件
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={exporting}
                  onClick={() => void handleCopyPackJson()}
                  className="h-8 text-xs gap-1.5"
                >
                  {copiedJson ? <Check className="h-3.5 w-3.5 text-emerald-600" /> : <Copy className="h-3.5 w-3.5" />}
                  {copiedJson ? '已复制 JSON' : '复制 JSON 文本'}
                </Button>
              </div>
            </div>
          ) : (
            <div className="space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <input
                    ref={fileInputRef}
                    type="file"
                    accept=".json,application/json"
                    disabled={importing === 'apply'}
                    onChange={handleImportFileChange}
                    className="hidden"
                  />
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={importing === 'apply'}
                    onClick={() => fileInputRef.current?.click()}
                    className="h-8 text-xs gap-1.5"
                  >
                    <Upload className="h-3.5 w-3.5" />
                    选择本地 JSON 文件
                  </Button>
                </div>

                <div className="flex items-center gap-1.5">
                  <Label htmlFor="skill-pack-import-mode" className="text-[11px] text-muted-foreground whitespace-nowrap">冲突处理：</Label>
                  <select
                    id="skill-pack-import-mode"
                    value={importMode}
                    disabled={importing === 'apply'}
                    onChange={(e) => {
                      setImportMode(e.target.value === 'OVERWRITE_CONFLICT' ? 'OVERWRITE_CONFLICT' : 'MERGE')
                      invalidateImportPreview()
                    }}
                    className="h-8 w-52 rounded-lg border border-border bg-background px-2 text-xs text-foreground focus-visible:ring-2 focus-visible:ring-primary/60 disabled:opacity-50"
                  >
                    <option value="MERGE">温和合并（推荐，同名仅补新别名）</option>
                    <option value="OVERWRITE_CONFLICT">按词包覆盖同名词条</option>
                  </select>
                </div>
              </div>

              <Textarea
                value={importJsonText}
                disabled={importing === 'apply'}
                onChange={(e) => {
                  importFileReader.current?.abort()
                  importFileReader.current = null
                  setImportJsonText(e.target.value)
                  invalidateImportPreview()
                }}
                rows={5}
                placeholder='在此粘贴词包 JSON 内容，或点击上方按钮上传 .json 文件...'
                className="font-mono text-[11.5px]"
              />

              {importError && (
                <div role="alert" className="rounded-lg border border-rose-500/30 bg-rose-500/10 px-3 py-1.5 text-xs text-rose-700 dark:text-rose-300">
                  {importError}
                </div>
              )}

              <div className="flex flex-wrap items-center gap-2">
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={!importJsonText.trim() || importing !== null}
                  onClick={() => void executePackImport(true)}
                  className="h-8 text-xs gap-1.5"
                >
                  {importing === 'preview' ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Search className="h-3.5 w-3.5" />}
                  预览导入变更
                </Button>

                <Button
                  type="button"
                  size="sm"
                  disabled={importing !== null || !canConfirmImport}
                  onClick={() => void executePackImport(false)}
                  className="h-8 text-xs gap-1.5 bg-teal-600 hover:bg-teal-700 text-white"
                >
                  {importing === 'apply' ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <CheckCircle2 className="h-3.5 w-3.5" />}
                  确认导入词包
                </Button>
              </div>

              {reviewedImport && (
                <div className="rounded-xl border border-border/70 bg-slate-50/70 dark:bg-white/[0.03] p-3 space-y-2">
                  <div className="text-xs font-medium text-foreground">{reviewedImport.message}</div>
                  {reviewedImport.items.length > 0 && (
                    <div className="max-h-44 overflow-y-auto divide-y divide-border/50 text-[11.5px]">
                      {reviewedImport.items.slice(0, 60).map((it, i) => (
                        <div key={`${it.canonical}-${i}`} className="py-1.5 flex items-center justify-between gap-2">
                          <div className="min-w-0 truncate">
                            <span className="font-medium text-foreground">{it.canonical}</span>
                            {it.note && <span className="text-muted-foreground ml-2">{it.note}</span>}
                          </div>
                          <span
                            className={`rounded-full px-2 py-0.2 text-[10px] font-medium shrink-0 ${
                              it.action === 'ADD'
                                ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                                : it.action === 'MERGE_ALIAS'
                                ? 'bg-teal-500/15 text-teal-700 dark:text-teal-300'
                                : it.action === 'UPDATE'
                                ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                                : 'bg-slate-500/12 text-muted-foreground'
                            }`}
                          >
                            {it.action === 'ADD'
                              ? '新增'
                              : it.action === 'MERGE_ALIAS'
                              ? '合并别名'
                              : it.action === 'UPDATE'
                              ? '覆盖更新'
                              : it.action === 'INVALID'
                              ? '无效'
                              : '跳过'}
                          </span>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      </ConfirmDialog>
      {aiConfirmDialog}
    </div>
  )
}
