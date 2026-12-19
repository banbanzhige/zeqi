'use client'

import { useMemo, useState } from 'react'
import {
  Archive,
  Building2,
  CheckSquare,
  ChevronDown,
  ChevronRight,
  FolderOpen,
  Pencil,
  Plus,
  Search,
  Sparkles,
  Target,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { InlineConfirm } from '@/components/ui/inline-confirm'
import { Input } from '@/components/ui/input'
import { ResumeSummary } from '@/app/preferences/components/resume-types'

export type TailoredGroupBy = 'master' | 'company' | 'status'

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

const STATUS_GROUP_META: Record<string, { order: number; label: string; tone: string }> = {
  INTERVIEW: { order: 0, label: '🔥 面试中 / Offer', tone: 'text-emerald-700 dark:text-emerald-300' },
  PENDING: { order: 1, label: '🎯 待投递', tone: 'text-teal-700 dark:text-teal-300' },
  DELIVERED: { order: 2, label: '💬 已投递 / 沟通中', tone: 'text-sky-700 dark:text-sky-300' },
  CUSTOM: { order: 3, label: '📄 外部 JD 定制', tone: 'text-violet-700 dark:text-violet-300' },
  CLOSED: { order: 4, label: '📦 已结束 / 岗已停招', tone: 'text-slate-500 dark:text-slate-400' },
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

export default function TailoredResumeSidebar({
  tailoredResumes,
  masterById,
  masterCount,
  viewMode,
  selectedId,
  busy,
  onStartCreate,
  onSelect,
  onRequestRename,
  onDeleteOne,
  onBatchDelete,
}: {
  tailoredResumes: ResumeSummary[]
  masterById: Map<number, ResumeSummary>
  masterCount: number
  viewMode: 'create' | 'view'
  selectedId: number | null
  busy: boolean
  onStartCreate: () => void
  onSelect: (id: number) => void
  onRequestRename: (resume: ResumeSummary) => void
  onDeleteOne: (resume: ResumeSummary) => Promise<void>
  onBatchDelete: (ids: number[]) => Promise<void>
}) {
  const [groupBy, setGroupBy] = useState<TailoredGroupBy>('master')
  const [search, setSearch] = useState('')
  const [platformFilter, setPlatformFilter] = useState<string>('all')
  const [imageFilter, setImageFilter] = useState<'all' | 'with' | 'without'>('all')
  const [collapsedGroups, setCollapsedGroups] = useState<Record<string, boolean>>({})
  const [confirmBatchOpen, setConfirmBatchOpen] = useState(false)
  const [confirmCleanClosedOpen, setConfirmCleanClosedOpen] = useState(false)
  const [batchDeleting, setBatchDeleting] = useState(false)

  // 批量清理多选态
  const [batchMode, setBatchMode] = useState(false)
  const [checkedIds, setCheckedIds] = useState<number[]>([])

  const closedResumes = useMemo(
    () => tailoredResumes.filter((r) => r.targetJobClosed || r.targetJobStatusBucket === 'CLOSED'),
    [tailoredResumes]
  )

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase()
    return tailoredResumes.filter((r) => {
      if (platformFilter !== 'all') {
        const p = (r.targetPlatform || 'custom').toLowerCase()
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
      items: ResumeSummary[]
    }
    const map = new Map<string, GroupBucket>()

    for (const r of filtered) {
      let key: string
      let label: string
      let order = 50
      let tone: string | undefined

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
      }

      const existing = map.get(key)
      if (existing) {
        existing.items.push(r)
      } else {
        map.set(key, { key, label, order, tone, items: [r] })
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

  const toggleGroup = (key: string) => {
    setCollapsedGroups((prev) => ({ ...prev, [key]: !prev[key] }))
  }

  const toggleCheck = (id: number) => {
    setCheckedIds((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]))
  }

  const handleConfirmBatchDelete = async () => {
    if (checkedIds.length === 0 || batchDeleting) return
    setBatchDeleting(true)
    try {
      await onBatchDelete(checkedIds)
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

  return (
    <Card>
      <CardHeader className="pb-2.5 space-y-2.5">
        <div className="flex items-center justify-between gap-1.5">
          <CardTitle className="text-sm flex items-center gap-1.5 min-w-0">
            <Target className="h-4 w-4 text-violet-600 dark:text-violet-400 shrink-0" />
            <span className="truncate">AI 简历优化</span>
            <span className="text-[11px] font-normal text-muted-foreground tabular-nums">
              ({tailoredResumes.length})
            </span>
          </CardTitle>
          <div className="flex items-center gap-1 shrink-0">
            <button
              type="button"
              onClick={() => {
                setBatchMode((prev) => !prev)
                setCheckedIds([])
              }}
              className={`inline-flex h-7 items-center gap-1 rounded-lg border px-2 text-[11px] font-medium transition-colors ${
                batchMode
                  ? 'border-violet-500 bg-violet-500/15 text-violet-700 dark:text-violet-300'
                  : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-muted-foreground hover:text-foreground'
              }`}
              title="批量勾选清理"
            >
              <CheckSquare className="h-3 w-3" />
              批量
            </button>
            <Button
              type="button"
              size="sm"
              disabled={masterCount === 0}
              onClick={onStartCreate}
              className="h-7 rounded-lg px-2 text-[11px] bg-primary hover:bg-primary/90 text-primary-foreground"
            >
              <Plus className="mr-0.5 h-3 w-3" />
              新优化
            </Button>
          </div>
        </div>

        {/* 搜索框 */}
        <div className="relative">
          <Search className="pointer-events-none absolute left-2.5 top-2 h-3.5 w-3.5 text-muted-foreground" />
          <Input
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            placeholder="搜公司、岗位、标题或原版..."
            className="h-7.5 pl-8 text-xs"
          />
        </div>

        {/* 三维分组切换（按原版 / 按公司 / 按状态） */}
        <div className="grid grid-cols-3 gap-1 rounded-lg bg-slate-100/90 dark:bg-white/5 p-0.5 text-[11px]">
          {(
            [
              { key: 'master', label: '按原版' },
              { key: 'company', label: '按公司' },
              { key: 'status', label: '按状态' },
            ] as const
          ).map((item) => (
            <button
              key={item.key}
              type="button"
              onClick={() => setGroupBy(item.key)}
              className={`rounded-md py-1 font-medium transition-colors ${
                groupBy === item.key
                  ? 'bg-white dark:bg-[#171d29] text-foreground shadow-xs'
                  : 'text-muted-foreground hover:text-foreground'
              }`}
            >
              {item.label}
            </button>
          ))}
        </div>

        {/* 平台与配图快捷筛选 */}
        <div className="flex items-center gap-1.5 text-[11px]">
          <select
            value={platformFilter}
            onChange={(e) => setPlatformFilter(e.target.value)}
            className="h-7 flex-1 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#111622] px-2 text-[11px] text-foreground"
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
          </select>
          <select
            value={imageFilter}
            onChange={(e) => setImageFilter(e.target.value as 'all' | 'with' | 'without')}
            className="h-7 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#111622] px-2 text-[11px] text-foreground"
          >
            <option value="all">全部配图</option>
            <option value="with">仅含图</option>
            <option value="without">未配图</option>
          </select>
        </div>

        {/* 批量管理动作条 或 一键清理已停招提示 */}
        {batchMode ? (
          <div className="flex items-center justify-between gap-1.5 rounded-lg border border-violet-500/30 bg-violet-500/[0.06] px-2.5 py-1.5 text-[11px]">
            <button
              type="button"
              onClick={() =>
                setCheckedIds(
                  checkedIds.length === filtered.length ? [] : filtered.map((r) => r.id)
                )
              }
              className="font-medium text-violet-700 dark:text-violet-300 hover:underline"
            >
              {checkedIds.length === filtered.length && filtered.length > 0 ? '取消全选' : `全选 (${filtered.length})`}
            </button>
            <div className="flex items-center gap-1.5">
              <button
                type="button"
                disabled={busy || checkedIds.length === 0}
                onClick={() => setConfirmBatchOpen(true)}
                className="rounded bg-destructive hover:bg-destructive/90 dark:bg-rose-600 dark:hover:bg-rose-500 px-2 py-0.5 font-medium text-white disabled:opacity-40 transition-colors"
              >
                删除选中 ({checkedIds.length})
              </button>
            </div>
          </div>
        ) : (
          closedResumes.length > 0 && (
            <div className="flex items-center justify-between gap-1.5 rounded-lg border border-slate-200/85 dark:border-white/10 bg-slate-50/80 dark:bg-white/[0.02] px-2.5 py-1.5 text-[11px]">
              <span className="inline-flex items-center gap-1 text-muted-foreground">
                <Archive className="h-3 w-3 shrink-0" />
                <span>{closedResumes.length} 份对应岗位已停招/淘汰</span>
              </span>
              <button
                type="button"
                disabled={busy}
                onClick={() => setConfirmCleanClosedOpen(true)}
                className="font-medium text-rose-600 dark:text-rose-400 hover:underline shrink-0 disabled:opacity-40"
              >
                一键清理
              </button>
            </div>
          )
        )}
      </CardHeader>

      <CardContent className="space-y-2.5 pt-0 max-h-[680px] overflow-y-auto">
        {groups.length === 0 ? (
          <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/15 p-6 text-center text-xs text-muted-foreground">
            没有符合筛选条件的定制简历
          </div>
        ) : (
          groups.map((grp) => {
            const defaultCollapsed =
              groupBy === 'status' && grp.key === 's:CLOSED' && groups.length > 1
            const isCollapsed =
              collapsedGroups[grp.key] !== undefined ? collapsedGroups[grp.key] : defaultCollapsed
            return (
              <div key={grp.key} className="space-y-1.5">
                <button
                  type="button"
                  onClick={() => toggleGroup(grp.key)}
                  className="w-full flex items-center justify-between gap-1.5 rounded-lg bg-slate-50/90 dark:bg-white/[0.03] px-2 py-1.5 text-[11px] font-semibold hover:bg-slate-100/90 dark:hover:bg-white/[0.06] transition-colors"
                >
                  <span className={`inline-flex items-center gap-1 min-w-0 truncate ${grp.tone || 'text-foreground'}`}>
                    {isCollapsed ? (
                      <ChevronRight className="h-3.5 w-3.5 shrink-0 text-muted-foreground" />
                    ) : (
                      <ChevronDown className="h-3.5 w-3.5 shrink-0 text-muted-foreground" />
                    )}
                    {groupBy === 'master' && <FolderOpen className="h-3 w-3 shrink-0 text-teal-600" />}
                    {groupBy === 'company' && <Building2 className="h-3 w-3 shrink-0 text-violet-600" />}
                    <span className="truncate privacy-mask-strong">{grp.label}</span>
                  </span>
                  <span className="shrink-0 rounded-full bg-white dark:bg-white/10 px-1.5 py-0.2 text-[10px] font-medium text-muted-foreground tabular-nums">
                    {grp.items.length}
                  </span>
                </button>

                {!isCollapsed && (
                  <div className="space-y-1.5 pl-1">
                    {grp.items.map((r) => {
                      const isSelected = viewMode === 'view' && r.id === selectedId
                      const isChecked = checkedIds.includes(r.id)
                      const parentMaster = r.parentResumeId ? masterById.get(r.parentResumeId) : null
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
                          className={`cursor-pointer rounded-xl border p-2.5 transition-all ${
                            isSelected
                              ? 'border-violet-500/75 bg-violet-500/[0.07] shadow-xs'
                              : isChecked
                              ? 'border-rose-400/70 bg-rose-500/[0.05]'
                              : 'border-slate-200/80 dark:border-white/10 bg-white dark:bg-white/[0.02] hover:border-violet-500/40'
                          }`}
                        >
                          <div className="flex items-start gap-2">
                            {batchMode && (
                              <input
                                type="checkbox"
                                checked={isChecked}
                                onChange={() => toggleCheck(r.id)}
                                onClick={(e) => e.stopPropagation()}
                                className="mt-0.5 h-3.5 w-3.5 rounded accent-violet-600 shrink-0"
                              />
                            )}
                            <div className="min-w-0 flex-1 space-y-1">
                              <div className="flex items-center justify-between gap-1.5">
                                <span className="truncate text-xs font-semibold text-foreground privacy-mask-strong">
                                  {r.title || r.fileName}
                                </span>
                                {r.targetJobStatusLabel && (
                                  <span
                                    className={`shrink-0 rounded-full border px-1.5 py-0.2 text-[9.5px] font-semibold ${statusPillClass(
                                      r.targetJobStatusBucket
                                    )}`}
                                  >
                                    {r.targetJobStatusLabel}
                                  </span>
                                )}
                              </div>

                              {(r.targetCompanyName || r.targetJobTitle) && (
                                <div className="truncate text-[11px] text-violet-800 dark:text-violet-300">
                                  {r.targetCompanyName ? `${r.targetCompanyName} · ` : ''}
                                  {r.targetJobTitle}
                                  {r.targetJobSalary && (
                                    <span className="privacy-mask-strong"> ({r.targetJobSalary})</span>
                                  )}
                                </div>
                              )}

                              <div className="flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-[10.5px] text-muted-foreground">
                                {r.targetPlatform && (
                                  <span>{PLATFORM_LABELS[r.targetPlatform] || r.targetPlatform}</span>
                                )}
                                {r.rewriteCount ? (
                                  <span className="text-teal-700 dark:text-teal-300 font-medium">
                                    · {r.rewriteCount}条建议
                                  </span>
                                ) : null}
                                {r.hasImageResume && (
                                  <span className="text-emerald-700 dark:text-emerald-300 font-medium">· 专属图</span>
                                )}
                                {groupBy !== 'master' && parentMaster && (
                                  <span className="truncate max-w-[120px] privacy-mask-strong">
                                    · {parentMaster.title}
                                  </span>
                                )}
                              </div>
                            </div>
                          </div>

                          {!batchMode && (
                            <div
                              className="mt-2 pt-1.5 border-t border-border/50 flex items-center justify-between gap-1 text-[10.5px]"
                              onClick={(e) => e.stopPropagation()}
                            >
                              <button
                                type="button"
                                onClick={() => onRequestRename(r)}
                                className="text-muted-foreground hover:text-foreground inline-flex items-center gap-0.5"
                              >
                                <Pencil className="h-2.5 w-2.5" />
                                改名
                              </button>

                              <InlineConfirm
                                compact
                                disabled={busy}
                                triggerLabel="删除"
                                triggerAriaLabel="删除此优化稿"
                                triggerTitle="删除此优化稿"
                                confirmLabel="确认"
                                onConfirm={() => onDeleteOne(r)}
                              />
                            </div>
                          )}
                        </div>
                      )
                    })}
                  </div>
                )}
              </div>
            )
          })
        )}

        <div className="pt-1 flex items-center justify-center gap-1 text-[10.5px] text-muted-foreground">
          <Sparkles className="h-3 w-3 text-violet-500" />
          <span>AI 参谋生成的简历优化也会自动归档到这里</span>
        </div>
      </CardContent>

      <ConfirmDialog
        open={confirmBatchOpen}
        onClose={() => setConfirmBatchOpen(false)}
        onConfirm={handleConfirmBatchDelete}
        tone="danger"
        title={`删除选中的 ${checkedIds.length} 份优化稿？`}
        description="永久移除改写建议、开场白与定稿图，不影响原版简历。"
        confirmLabel="确认删除"
        loading={batchDeleting || busy}
        loadingLabel="删除中..."
      />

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
    </Card>
  )
}
