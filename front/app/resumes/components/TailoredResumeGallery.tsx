'use client'

import { useEffect, useMemo, useRef, useState } from 'react'
import {
  Archive,
  Award,
  Building2,
  CheckSquare,
  ChevronDown,
  ChevronRight,
  FileText,
  FolderOpen,
  Image as ImageIcon,
  MessageSquareText,
  MoreHorizontal,
  Pencil,
  Search,
  Sparkles,
  Target,
  Trash2,
} from 'lucide-react'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Input } from '@/components/ui/input'
import { Select } from '@/components/ui/select'
import { ResumeSummary } from '@/app/preferences/components/resume-types'

export type TailoredGroupBy = 'status' | 'master' | 'company'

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

const KNOWN_BRAND_PLATFORMS = new Set(['boss', 'liepin', 'zhilian', '51job', 'job51', 'soe', 'wpin', 'gxrc'])

function normalizeGalleryPlatform(raw?: string | null): string {
  const lower = (raw || 'custom').trim().toLowerCase()
  return lower === 'job51' ? '51job' : lower
}

const STATUS_GROUP_META: Record<
  string,
  { order: number; label: string; tone: string; icon: 'award' | 'target' | 'message' | 'file' | 'archive' }
> = {
  INTERVIEW: { order: 0, label: '面试中 / Offer', tone: 'text-emerald-700 dark:text-emerald-300', icon: 'award' },
  PENDING: { order: 1, label: '待投递', tone: 'text-teal-700 dark:text-teal-300', icon: 'target' },
  DELIVERED: { order: 2, label: '已投递 / 沟通中', tone: 'text-sky-700 dark:text-sky-300', icon: 'message' },
  CUSTOM: { order: 3, label: '外部 JD 定制', tone: 'text-violet-700 dark:text-violet-300', icon: 'file' },
  CLOSED: { order: 4, label: '已结束 / 岗已停招', tone: 'text-slate-500 dark:text-slate-400', icon: 'archive' },
}

function renderStatusIcon(icon: 'award' | 'target' | 'message' | 'file' | 'archive') {
  switch (icon) {
    case 'award':
      return <Award className="h-3.5 w-3.5 shrink-0 text-emerald-600 dark:text-emerald-400" />
    case 'target':
      return <Target className="h-3.5 w-3.5 shrink-0 text-teal-600 dark:text-teal-400" />
    case 'message':
      return <MessageSquareText className="h-3.5 w-3.5 shrink-0 text-sky-600 dark:text-sky-400" />
    case 'file':
      return <FileText className="h-3.5 w-3.5 shrink-0 text-violet-600 dark:text-violet-400" />
    default:
      return <Archive className="h-3.5 w-3.5 shrink-0 text-slate-500 dark:text-slate-400" />
  }
}

function statusPillClass(bucket?: string): string {
  switch (bucket) {
    case 'INTERVIEW':
      return 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 border-emerald-500/30'
    case 'PENDING':
      return 'bg-teal-500/15 text-teal-700 dark:text-teal-300 border-teal-500/30'
    case 'DELIVERED':
      return 'bg-sky-500/15 text-sky-700 dark:text-sky-300 border-sky-500/30'
    case 'CLOSED':
      return 'bg-slate-200/80 dark:bg-white/10 text-slate-600 dark:text-slate-400 border-slate-300/60 dark:border-white/10'
    default:
      return 'bg-violet-500/15 text-violet-700 dark:text-violet-300 border-violet-500/30'
  }
}

/**
 * AI 简历优化全宽卡片墙总览（方案 B）：
 * - 顶部单行通栏筛选条（搜索 + 三维分组 + 平台/配图筛选 + 批量管理）；
 * - 响应式 3 列分组卡片网格，一目了然掌握全盘岗位状态；
 * - 点击任意卡片进入全宽优化详情看板。
 */
export default function TailoredResumeGallery({
  tailoredResumes,
  masterById,
  busy,
  onSelect,
  onRequestRename,
  onDeleteOne,
  onBatchDelete,
}: {
  tailoredResumes: ResumeSummary[]
  masterById: Map<number, ResumeSummary>
  busy: boolean
  onSelect: (id: number) => void
  onRequestRename: (resume: ResumeSummary) => void
  onDeleteOne: (resume: ResumeSummary) => Promise<void>
  onBatchDelete: (ids: number[]) => Promise<void>
}) {
  const [groupBy, setGroupBy] = useState<TailoredGroupBy>('status')
  const [search, setSearch] = useState('')
  const [platformFilter, setPlatformFilter] = useState<string>('all')
  const [imageFilter, setImageFilter] = useState<'all' | 'with' | 'without'>('all')
  const [collapsedGroups, setCollapsedGroups] = useState<Record<string, boolean>>({})

  // 批量清理多选态
  const [batchMode, setBatchMode] = useState(false)
  const [checkedIds, setCheckedIds] = useState<number[]>([])
  const [confirmBatchOpen, setConfirmBatchOpen] = useState(false)
  const [confirmCleanClosedOpen, setConfirmCleanClosedOpen] = useState(false)
  const [batchDeleting, setBatchDeleting] = useState(false)

  // 单卡更多菜单与删除确认
  const [openMenuId, setOpenMenuId] = useState<number | null>(null)
  const [deleteTarget, setDeleteTarget] = useState<ResumeSummary | null>(null)
  const [deletingOne, setDeletingOne] = useState(false)
  const menuContainerRef = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    if (openMenuId == null) return
    const handleOutside = (e: MouseEvent) => {
      if (!menuContainerRef.current?.contains(e.target as Node)) {
        setOpenMenuId(null)
      }
    }
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpenMenuId(null)
    }
    document.addEventListener('mousedown', handleOutside)
    document.addEventListener('keydown', handleKey)
    return () => {
      document.removeEventListener('mousedown', handleOutside)
      document.removeEventListener('keydown', handleKey)
    }
  }, [openMenuId])

  const closedResumes = useMemo(
    () => tailoredResumes.filter((r) => r.targetJobClosed || r.targetJobStatusBucket === 'CLOSED'),
    [tailoredResumes]
  )

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase()
    return tailoredResumes.filter((r) => {
      if (platformFilter !== 'all') {
        const p = normalizeGalleryPlatform(r.targetPlatform)
        if (p !== platformFilter) return false
      }
      if (imageFilter === 'with' && !r.hasImageResume) return false
      if (imageFilter === 'without' && r.hasImageResume) return false
      if (q) {
        const hit =
          (r.title || '').toLowerCase().includes(q) ||
          (r.targetJobTitle || '').toLowerCase().includes(q) ||
          (r.targetCompanyName || '').toLowerCase().includes(q) ||
          (r.parentResumeId && (masterById.get(r.parentResumeId)?.title || '').toLowerCase().includes(q))
        if (!hit) return false
      }
      return true
    })
  }, [tailoredResumes, platformFilter, imageFilter, search, masterById])

  const groups = useMemo(() => {
    type GroupBucket = {
      key: string
      label: string
      order: number
      tone?: string
      statusIcon?: 'award' | 'target' | 'message' | 'file' | 'archive'
      items: ResumeSummary[]
    }
    const map = new Map<string, GroupBucket>()

    for (const r of filtered) {
      let key: string
      let label: string
      let order = 50
      let tone: string | undefined
      let statusIcon: GroupBucket['statusIcon']

      if (groupBy === 'master') {
        const parent = r.parentResumeId ? masterById.get(r.parentResumeId) : null
        if (parent) {
          key = `m:${parent.id}`
          label = parent.title || parent.fileName
          order = parent.active ? 0 : 10
        } else {
          key = 'm:standalone'
          label = '独立 / 参谋微调归档'
          order = 90
        }
      } else if (groupBy === 'company') {
        const comp = (r.targetCompanyName || '').trim()
        key = comp ? `c:${comp.toLowerCase()}` : 'c:unknown'
        label = comp || '未填公司 / 外部 JD'
        order = comp ? 10 : 90
      } else {
        const bucket = r.targetJobStatusBucket || (r.targetJobId ? 'PENDING' : 'CUSTOM')
        const meta = STATUS_GROUP_META[bucket] || STATUS_GROUP_META.PENDING
        key = `s:${bucket}`
        label = meta.label
        order = meta.order
        tone = meta.tone
        statusIcon = meta.icon
      }

      const existing = map.get(key)
      if (existing) {
        existing.items.push(r)
      } else {
        map.set(key, { key, label, order, tone, statusIcon, items: [r] })
      }
    }

    const list = Array.from(map.values())
    list.sort((a, b) => {
      if (a.order !== b.order) return a.order - b.order
      if (groupBy === 'company') return b.items.length - a.items.length
      return a.label.localeCompare(b.label, 'zh-CN')
    })
    return list
  }, [filtered, groupBy, masterById])

  const filteredIdSet = useMemo(() => new Set(filtered.map((r) => r.id)), [filtered])
  const visibleCheckedIds = useMemo(
    () => checkedIds.filter((id) => filteredIdSet.has(id)),
    [checkedIds, filteredIdSet]
  )

  const toggleGroup = (key: string) => {
    setCollapsedGroups((prev) => ({ ...prev, [key]: !prev[key] }))
  }

  const toggleCheck = (id: number) => {
    setCheckedIds((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]))
  }

  const handleConfirmBatchDelete = async () => {
    if (visibleCheckedIds.length === 0 || batchDeleting) return
    setBatchDeleting(true)
    try {
      await onBatchDelete(visibleCheckedIds)
      setCheckedIds([])
      setBatchMode(false)
      setConfirmBatchOpen(false)
    } finally {
      setBatchDeleting(false)
    }
  }

  const handleConfirmCleanClosed = async () => {
    if (closedResumes.length === 0 || batchDeleting) return
    setBatchDeleting(true)
    try {
      await onBatchDelete(closedResumes.map((r) => r.id))
      setConfirmCleanClosedOpen(false)
    } finally {
      setBatchDeleting(false)
    }
  }

  const handleConfirmDeleteOne = async () => {
    if (!deleteTarget || deletingOne) return
    setDeletingOne(true)
    try {
      await onDeleteOne(deleteTarget)
      setDeleteTarget(null)
    } finally {
      setDeletingOne(false)
    }
  }

  return (
    <div className="space-y-4">
      {/* 顶部通栏筛选与管理条 */}
      <Card>
        <CardContent className="px-4 py-3 space-y-2.5">
          <div className="flex flex-wrap items-center gap-2.5">
            {/* 搜索框（统一 h-9，左内边距 pl-9 彻底避开放大镜图标） */}
            <div className="relative flex-1 min-w-[220px] max-w-md">
              <Search className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-muted-foreground" />
              <Input
                value={search}
                onChange={(e) => setSearch(e.target.value)}
                placeholder="搜公司、岗位、标题或来源原版..."
                className="h-9 pl-9 text-xs rounded-xl bg-muted/40 focus-visible:bg-card"
              />
            </div>

            {/* 三维分组切换（严格对齐 h-9 高度） */}
            <div
              role="group"
              aria-label="分组方式"
              className="inline-flex h-9 items-center rounded-xl border border-border/75 bg-muted/50 p-0.5 text-xs"
            >
              {(
                [
                  { key: 'status', label: '按状态' },
                  { key: 'master', label: '按原版' },
                  { key: 'company', label: '按公司' },
                ] as const
              ).map((item) => (
                <button
                  key={item.key}
                  type="button"
                  onClick={() => setGroupBy(item.key)}
                  className={`h-8 rounded-lg px-2.5 text-xs font-medium transition-colors cursor-pointer ${
                    groupBy === item.key
                      ? 'bg-card text-foreground shadow-xs'
                      : 'text-muted-foreground hover:text-foreground'
                  }`}
                >
                  {item.label}
                </button>
              ))}
            </div>

            {/* 平台与配图筛选（统一使用全站自绘 Select，告别生硬原生下拉） */}
            <div className="flex flex-wrap items-center gap-2 ml-auto">
              <Select
                aria-label="按平台筛选"
                value={platformFilter}
                onChange={(e) => setPlatformFilter(e.target.value)}
                className="h-9 w-[136px] rounded-xl text-xs bg-muted/40 hover:bg-card px-3 pr-8"
              >
                <option value="all">全部平台</option>
                <option value="boss">Boss直聘</option>
                <option value="liepin">猎聘</option>
                <option value="zhilian">智联招聘</option>
                <option value="51job">51job</option>
                <option value="soe">央国企招聘</option>
                <option value="wpin">外聘网</option>
                <option value="gxrc">广西人才网</option>
                <option value="custom">外部 JD</option>
              </Select>

              <Select
                aria-label="按配图状态筛选"
                value={imageFilter}
                onChange={(e) => setImageFilter(e.target.value as 'all' | 'with' | 'without')}
                className="h-9 w-[132px] rounded-xl text-xs bg-muted/40 hover:bg-card px-3 pr-8"
              >
                <option value="all">全部配图</option>
                <option value="with">仅含专属图</option>
                <option value="without">未配专属图</option>
              </Select>

              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => {
                  setBatchMode((prev) => !prev)
                  setCheckedIds([])
                }}
                className={`h-9 rounded-xl px-3 text-xs gap-1.5 shadow-none ${
                  batchMode
                    ? 'border-primary/50 bg-primary/10 text-primary'
                    : 'border-border/90 text-muted-foreground hover:text-foreground'
                }`}
              >
                <CheckSquare className="h-3.5 w-3.5" />
                {batchMode ? '退出批量' : '批量管理'}
              </Button>
            </div>
          </div>

          {/* 批量动作条 或 一键清理已停招提示 */}
          {batchMode ? (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-violet-500/30 bg-violet-500/[0.06] px-3.5 py-2 text-xs">
              <div className="flex items-center gap-3">
                <button
                  type="button"
                  onClick={() =>
                    setCheckedIds(
                      visibleCheckedIds.length === filtered.length ? [] : filtered.map((r) => r.id)
                    )
                  }
                  className="font-medium text-violet-700 dark:text-violet-300 hover:underline cursor-pointer"
                >
                  {visibleCheckedIds.length === filtered.length && filtered.length > 0
                    ? '取消全选'
                    : `全选当前 (${filtered.length})`}
                </button>
                <span className="text-muted-foreground tabular-nums">已勾选 {visibleCheckedIds.length} 份</span>
              </div>
              <Button
                type="button"
                size="sm"
                disabled={busy || visibleCheckedIds.length === 0}
                onClick={() => setConfirmBatchOpen(true)}
                className="h-7 rounded-lg bg-destructive hover:bg-destructive/90 dark:bg-rose-600 dark:hover:bg-rose-500 px-3 text-xs text-white"
              >
                <Trash2 className="mr-1 h-3 w-3" />
                删除选中 ({visibleCheckedIds.length})
              </Button>
            </div>
          ) : (
            closedResumes.length > 0 && (
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-slate-200/85 dark:border-white/10 bg-slate-50/80 dark:bg-white/[0.025] px-3.5 py-2 text-xs">
                <span className="inline-flex items-center gap-1.5 text-muted-foreground">
                  <Archive className="h-3.5 w-3.5 shrink-0" />
                  <span>检测到 {closedResumes.length} 份优化稿对应的岗位已停招或已淘汰</span>
                </span>
                <button
                  type="button"
                  disabled={busy}
                  onClick={() => setConfirmCleanClosedOpen(true)}
                  className="font-medium text-rose-600 dark:text-rose-400 hover:underline shrink-0 cursor-pointer disabled:opacity-40"
                >
                  一键清理已停招
                </button>
              </div>
            )
          )}
        </CardContent>
      </Card>

      {/* 分组卡片网格 */}
      {groups.length === 0 ? (
        <Card>
          <CardContent className="p-12 text-center space-y-2">
            <div className="text-sm font-medium text-foreground">没有符合筛选条件的简历优化方案</div>
            <p className="text-xs text-muted-foreground">可尝试清空搜索词或切换平台筛选条件。</p>
          </CardContent>
        </Card>
      ) : (
        <div className="space-y-4">
          {groups.map((grp) => {
            const defaultCollapsed =
              groupBy === 'status' && grp.key === 's:CLOSED' && groups.length > 1
            const isCollapsed =
              collapsedGroups[grp.key] !== undefined ? collapsedGroups[grp.key] : defaultCollapsed

            return (
              <section key={grp.key} className="space-y-2.5">
                <button
                  type="button"
                  onClick={() => toggleGroup(grp.key)}
                  className="inline-flex items-center gap-2 rounded-xl px-2 py-1 text-xs font-semibold hover:bg-white/70 dark:hover:bg-white/[0.05] transition-colors cursor-pointer"
                >
                  {isCollapsed ? (
                    <ChevronRight className="h-3.5 w-3.5 shrink-0 text-muted-foreground" />
                  ) : (
                    <ChevronDown className="h-3.5 w-3.5 shrink-0 text-muted-foreground" />
                  )}
                  {groupBy === 'master' && <FolderOpen className="h-3.5 w-3.5 shrink-0 text-teal-600 dark:text-teal-400" />}
                  {groupBy === 'company' && <Building2 className="h-3.5 w-3.5 shrink-0 text-violet-600 dark:text-violet-400" />}
                  {groupBy === 'status' && grp.statusIcon && renderStatusIcon(grp.statusIcon)}
                  <span className={`privacy-mask-strong ${grp.tone || 'text-foreground'}`}>
                    {grp.label}
                  </span>
                  <span className="rounded-full bg-white/90 dark:bg-white/10 border border-slate-200/80 dark:border-white/10 px-2 py-0 text-[10.5px] font-medium text-muted-foreground tabular-nums">
                    {grp.items.length}
                  </span>
                </button>

                {!isCollapsed && (
                  <div className="grid gap-3.5 sm:grid-cols-2 xl:grid-cols-3">
                    {grp.items.map((r) => {
                      const isChecked = visibleCheckedIds.includes(r.id)
                      const parentMaster = r.parentResumeId ? masterById.get(r.parentResumeId) : null
                      const isMenuOpen = openMenuId === r.id
                      const normalizedPlat = (r.targetPlatform || '').toLowerCase()

                      return (
                        <div
                          key={r.id}
                          onClick={() => {
                            if (batchMode) {
                              toggleCheck(r.id)
                            } else {
                              onSelect(r.id)
                            }
                          }}
                          className={`group relative flex flex-col justify-between gap-3 rounded-2xl border p-4 transition-all cursor-pointer ${
                            isChecked
                              ? 'border-rose-400/75 bg-rose-500/[0.04] shadow-xs'
                              : 'border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] shadow-[0_1px_2px_rgba(15,23,42,0.04)] hover:border-violet-400/70 hover:shadow-[0_6px_18px_rgba(15,23,42,0.07)] dark:hover:shadow-[0_6px_20px_rgba(0,0,0,0.4)]'
                          }`}
                        >
                          {/* 顶部：复选框 + 标题 + 状态胶囊 + 悬停更多 */}
                          <div className="space-y-2">
                            <div className="flex items-start justify-between gap-2">
                              <div className="flex items-start gap-2 min-w-0 flex-1">
                                {batchMode && (
                                  <input
                                    type="checkbox"
                                    checked={isChecked}
                                    onChange={() => toggleCheck(r.id)}
                                    onClick={(e) => e.stopPropagation()}
                                    className="mt-1 h-4 w-4 rounded accent-violet-600 shrink-0 cursor-pointer"
                                  />
                                )}
                                <h3 className="text-sm font-semibold text-foreground leading-snug line-clamp-2 privacy-mask-strong group-hover:text-violet-700 dark:group-hover:text-violet-300 transition-colors">
                                  {r.title || r.fileName}
                                </h3>
                              </div>

                              <div
                                className="flex items-center gap-1 shrink-0"
                                onClick={(e) => e.stopPropagation()}
                                ref={isMenuOpen ? menuContainerRef : undefined}
                              >
                                {r.targetJobStatusLabel && (
                                  <span
                                    className={`rounded-full border px-2 py-0.5 text-[10.5px] font-semibold whitespace-nowrap ${statusPillClass(
                                      r.targetJobStatusBucket
                                    )}`}
                                  >
                                    {r.targetJobStatusLabel}
                                  </span>
                                )}
                                {!batchMode && (
                                  <div className="relative">
                                    <button
                                      type="button"
                                      aria-label="更多操作"
                                      aria-expanded={isMenuOpen}
                                      aria-haspopup="menu"
                                      onClick={() => setOpenMenuId((prev) => (prev === r.id ? null : r.id))}
                                      className={`inline-flex h-7 w-7 items-center justify-center rounded-lg text-muted-foreground hover:bg-muted hover:text-foreground transition-opacity cursor-pointer ${
                                        isMenuOpen ? 'opacity-100 bg-muted' : 'opacity-65 group-hover:opacity-100'
                                      }`}
                                    >
                                      <MoreHorizontal className="h-3.5 w-3.5" />
                                    </button>
                                    {isMenuOpen && (
                                      <div
                                        role="menu"
                                        className="absolute right-0 top-8 z-30 w-36 rounded-xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#1a2232] p-1 shadow-xl space-y-0.5 animate-in fade-in zoom-in-95 duration-100"
                                      >
                                        <button
                                          type="button"
                                          role="menuitem"
                                          onClick={() => {
                                            setOpenMenuId(null)
                                            onRequestRename(r)
                                          }}
                                          className="w-full flex items-center gap-2 rounded-lg px-2.5 py-1.5 text-xs text-foreground hover:bg-slate-100 dark:hover:bg-white/[0.06] cursor-pointer"
                                        >
                                          <Pencil className="h-3.5 w-3.5 text-muted-foreground" />
                                          重命名
                                        </button>
                                        <button
                                          type="button"
                                          role="menuitem"
                                          disabled={busy}
                                          onClick={() => {
                                            setOpenMenuId(null)
                                            setDeleteTarget(r)
                                          }}
                                          className="w-full flex items-center gap-2 rounded-lg px-2.5 py-1.5 text-xs text-rose-600 dark:text-rose-400 hover:bg-rose-500/10 cursor-pointer disabled:opacity-40"
                                        >
                                          <Trash2 className="h-3.5 w-3.5" />
                                          删除优化稿
                                        </button>
                                      </div>
                                    )}
                                  </div>
                                )}
                              </div>
                            </div>

                            {/* 中段：目标公司 · 岗位 · 薪资 */}
                            {(r.targetCompanyName || r.targetJobTitle) && (
                              <div className="flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs text-violet-800 dark:text-violet-300">
                                <span className="font-medium truncate max-w-full">
                                  {r.targetCompanyName ? `${r.targetCompanyName} · ` : ''}
                                  {r.targetJobTitle}
                                </span>
                                {r.targetJobSalary && (
                                  <span className="font-semibold text-teal-700 dark:text-teal-300 privacy-mask-strong">
                                    {r.targetJobSalary}
                                  </span>
                                )}
                              </div>
                            )}
                          </div>

                          {/* 底部：平台 + 改写数 + 来源原版 */}
                          <div className="pt-2.5 border-t border-slate-100 dark:border-white/[0.07] flex flex-wrap items-center justify-between gap-2 text-[11px] text-muted-foreground">
                            <div className="flex flex-wrap items-center gap-1.5 min-w-0">
                              {r.targetPlatform && (
                                <span className="inline-flex items-center gap-1 rounded-md bg-slate-100/90 dark:bg-white/[0.06] px-1.5 py-0.5 text-[10.5px] font-medium text-foreground/80">
                                  {KNOWN_BRAND_PLATFORMS.has(normalizedPlat) && (
                                    <PlatformBrandLogo
                                      platform={normalizedPlat}
                                      className="h-3 w-3 rounded-[2px] shrink-0"
                                    />
                                  )}
                                  <span>{PLATFORM_LABELS[normalizedPlat] || r.targetPlatform}</span>
                                </span>
                              )}
                              {r.rewriteCount ? (
                                <span className="text-teal-700 dark:text-teal-300 font-medium">
                                  {r.rewriteCount} 条改写建议
                                </span>
                              ) : null}
                              {r.hasImageResume && (
                                <span className="inline-flex items-center gap-0.5 text-emerald-700 dark:text-emerald-300 font-medium">
                                  <ImageIcon className="h-3 w-3" />
                                  专属图
                                </span>
                              )}
                              {r.tailorStale && (
                                <span className="rounded bg-amber-500/15 px-1.5 py-0.2 text-[10px] font-medium text-amber-800 dark:text-amber-300">
                                  待刷新
                                </span>
                              )}
                            </div>

                            {groupBy !== 'master' && parentMaster && (
                              <span
                                title={`来源原版：${parentMaster.title}`}
                                className="truncate max-w-[140px] text-[10.5px] text-muted-foreground/85 privacy-mask-strong"
                              >
                                源：{parentMaster.title}
                              </span>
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

      <div className="pt-1 flex items-center justify-center gap-1.5 text-[11px] text-muted-foreground/85">
        <Sparkles className="h-3.5 w-3.5 text-violet-500" />
        <span>在「AI 参谋」生成的岗位简历优化也会自动归档到这里</span>
      </div>

      {/* 单条删除确认 */}
      <ConfirmDialog
        open={Boolean(deleteTarget)}
        onClose={() => setDeleteTarget(null)}
        onConfirm={handleConfirmDeleteOne}
        tone="danger"
        title={deleteTarget ? `删除优化稿「${deleteTarget.title || deleteTarget.fileName}」？` : ''}
        privacyMaskTitle
        description="永久移除该岗位的改写建议、专属开场白与定稿图，不影响来源原版母版。"
        confirmLabel="确认删除"
        loading={deletingOne || busy}
        loadingLabel="删除中..."
      />

      {/* 批量删除确认 */}
      <ConfirmDialog
        open={confirmBatchOpen}
        onClose={() => setConfirmBatchOpen(false)}
        onConfirm={handleConfirmBatchDelete}
        tone="danger"
        title={`删除选中的 ${visibleCheckedIds.length} 份优化稿？`}
        description="永久移除改写建议、开场白与定稿图，不影响原版简历。"
        confirmLabel="确认删除"
        loading={batchDeleting || busy}
        loadingLabel="删除中..."
      />

      {/* 一键清理已停招确认 */}
      <ConfirmDialog
        open={confirmCleanClosedOpen}
        onClose={() => setConfirmCleanClosedOpen(false)}
        onConfirm={handleConfirmCleanClosed}
        tone="danger"
        title={`清理 ${closedResumes.length} 份已停招优化稿？`}
        description="永久清理这些已结束岗位的优化方案，不影响原版简历。"
        confirmLabel="确认清理"
        loading={batchDeleting || busy}
        loadingLabel="清理中..."
      />
    </div>
  )
}
