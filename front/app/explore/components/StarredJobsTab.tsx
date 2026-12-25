'use client'

import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  Activity,
  Check,
  ExternalLink,
  FileText,
  Loader2,
  Pencil,
  Search,
  Star,
  X,
} from 'lucide-react'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import type { DrawerTab } from '@/app/boss/analysis/BossJobDetailDrawer'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Select } from '@/components/ui/select'
import { Tooltip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import { handleControlledJobLinkClick } from '@/lib/controlled-browser'
import {
  notifyStarsChanged,
  type StarredJobChangeItem,
  type StarredJobItemDto,
} from '@/lib/explore-search'
import { getPlatformDescriptor, type PlatformId } from '@/lib/platforms'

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

function changeChipClass(changeType?: string | null) {
  switch (changeType) {
    case 'SALARY_UP':
      return 'border-emerald-500/30 bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
    case 'SALARY_DOWN':
    case 'CLOSED':
      return 'border-rose-500/30 bg-rose-500/12 text-rose-700 dark:text-rose-300'
    case 'REQ_RELAXED':
    case 'REOPENED':
      return 'border-teal-500/30 bg-teal-500/12 text-teal-700 dark:text-teal-300'
    case 'JD_UPDATED':
      return 'border-violet-500/30 bg-violet-500/12 text-violet-700 dark:text-violet-300'
    case 'HR_WARMED':
      return 'border-amber-500/30 bg-amber-500/12 text-amber-800 dark:text-amber-300'
    default:
      return 'border-slate-300/70 bg-slate-100 text-slate-700 dark:border-white/15 dark:bg-white/10 dark:text-slate-300'
  }
}

function dedupeRecentChanges(list?: StarredJobChangeItem[]): StarredJobChangeItem[] {
  if (!list || list.length === 0) return []
  const seen = new Map<string, StarredJobChangeItem>()
  for (const ch of list) {
    if (!seen.has(ch.changeType)) {
      seen.set(ch.changeType, ch)
    }
  }
  return Array.from(seen.values()).slice(0, 3)
}

export default function StarredJobsTab({
  refreshTick,
  onOpenJobDetail,
  onCountChange,
  onJobUnstarred,
  onNotice,
}: {
  refreshTick: number
  onOpenJobDetail: (platform: PlatformId, rowId: number, trackId?: number | null, initialTab?: DrawerTab) => void
  onCountChange?: (count: number) => void
  onJobUnstarred?: (platform: PlatformId, jobKey: string, sourceRowId?: number | null) => void
  onNotice?: (n: { success: boolean; text: string }) => void
}) {
  const { privacyMode } = usePrivacy()
  const [items, setItems] = useState<StarredJobItemDto[]>([])
  const [loading, setLoading] = useState(true)
  const [platformFilter, setPlatformFilter] = useState<string>('all')
  const [sortBy, setSortBy] = useState<string>('latest')
  const [keyword, setKeyword] = useState<string>('')
  const [hideClosed, setHideClosed] = useState<boolean>(false)
  const [onlyChanged, setOnlyChanged] = useState<boolean>(false)

  const [editingKey, setEditingKey] = useState<string | null>(null)
  const [noteDraft, setNoteDraft] = useState<string>('')
  const [savingNote, setSavingNote] = useState(false)
  const [removingKey, setRemovingKey] = useState<string | null>(null)

  const loadStars = useCallback(async () => {
    setLoading(true)
    try {
      const sp = new URLSearchParams()
      if (platformFilter !== 'all') sp.set('platform', platformFilter)
      if (keyword.trim()) sp.set('keyword', keyword.trim())
      sp.set('sortBy', sortBy)
      const res = await fetch(`${API_BASE}/api/scoring/stars?${sp.toString()}`, {
        cache: 'no-store',
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && Array.isArray(data.items)) {
        setItems(data.items)
        if (platformFilter === 'all' && !keyword.trim()) {
          onCountChange?.(data.items.length)
        }
      }
    } catch {
      onNotice?.({ success: false, text: '加载已关注岗位失败，请检查后端服务状态' })
    } finally {
      setLoading(false)
    }
  }, [platformFilter, keyword, sortBy, onCountChange, onNotice])

  useEffect(() => {
    void loadStars()
  }, [loadStars, refreshTick])

  const handleUnstar = async (item: StarredJobItemDto) => {
    const ck = `${item.platform}:${item.jobKey}`
    setRemovingKey(ck)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/stars/toggle`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          platform: item.platform,
          sourceRowId: item.sourceRowId,
          jobKey: item.jobKey,
          starred: false,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setItems((prev) => prev.filter((x) => !(x.platform === item.platform && x.jobKey === item.jobKey)))
        const nextCount = typeof data.starredCount === 'number' ? data.starredCount : Math.max(0, items.length - 1)
        onCountChange?.(nextCount)
        onJobUnstarred?.(item.platform, item.jobKey, item.sourceRowId)
        notifyStarsChanged(nextCount)
        onNotice?.({ success: true, text: `已取消关注「${item.jobName || '该岗位'}」` })
      } else {
        onNotice?.({ success: false, text: data.message || '取消关注失败' })
      }
    } catch {
      onNotice?.({ success: false, text: '取消关注失败，请稍后重试' })
    } finally {
      setRemovingKey(null)
    }
  }

  const handleSaveNote = async (item: StarredJobItemDto) => {
    setSavingNote(true)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/stars/note`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          platform: item.platform,
          jobKey: item.jobKey,
          note: noteDraft,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setItems((prev) =>
          prev.map((x) =>
            x.platform === item.platform && x.jobKey === item.jobKey
              ? { ...x, note: noteDraft.trim() || null }
              : x
          )
        )
        setEditingKey(null)
      } else {
        onNotice?.({ success: false, text: data.message || '保存备注失败' })
      }
    } catch {
      onNotice?.({ success: false, text: '保存备注失败，请稍后重试' })
    } finally {
      setSavingNote(false)
    }
  }

  const closedCount = useMemo(
    () => items.filter((it) => it.platformClosed).length,
    [items]
  )
  const changedCount = useMemo(
    () => items.filter((it) => Boolean(it.hasRecentChanges && (it.recentChanges?.length ?? 0) > 0)).length,
    [items]
  )

  const visibleItems = useMemo(() => {
    let list = items
    if (hideClosed) list = list.filter((it) => !it.platformClosed)
    if (onlyChanged) list = list.filter((it) => Boolean(it.hasRecentChanges && (it.recentChanges?.length ?? 0) > 0))
    return list
  }, [items, hideClosed, onlyChanged])

  return (
    <div className="space-y-3.5">
      {/* 筛选栏 */}
      <Card className="border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] shadow-xs">
        <CardContent className="p-3.5 space-y-2">
          <div className="flex flex-wrap items-center gap-2.5">
            <div className="relative flex-1 min-w-[200px]">
              <Search className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-muted-foreground" />
              <Input
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
                placeholder="筛选公司、岗位、城市或个人备注..."
                className="h-9 pl-8 text-xs privacy-mask"
              />
            </div>
            <Select
              value={platformFilter}
              onChange={(e) => setPlatformFilter(e.target.value)}
              className="h-9 w-36 text-xs"
            >
              <option value="all">全部 7 平台</option>
              <option value="boss">Boss直聘</option>
              <option value="zhilian">智联招聘</option>
              <option value="liepin">猎聘</option>
              <option value="job51">51job</option>
              <option value="soe">央国企招聘</option>
              <option value="wpin">外聘网</option>
              <option value="gxrc">广西人才网</option>
            </Select>
            <Select
              value={sortBy}
              onChange={(e) => setSortBy(e.target.value)}
              className="h-9 w-36 text-xs"
            >
              <option value="latest">按关注时间</option>
              <option value="changes">近期异动优先</option>
              <option value="score">按匹配评分</option>
              <option value="salary">按薪资中位</option>
            </Select>
            {changedCount > 0 && (
              <label className="inline-flex items-center gap-1.5 text-xs text-violet-700 dark:text-violet-300 font-medium cursor-pointer select-none whitespace-nowrap">
                <input
                  type="checkbox"
                  checked={onlyChanged}
                  onChange={(e) => setOnlyChanged(e.target.checked)}
                  className="h-3.5 w-3.5 rounded border-slate-300 accent-violet-600"
                />
                <span>仅看有异动 ({changedCount})</span>
              </label>
            )}
            {closedCount > 0 && (
              <label className="inline-flex items-center gap-1.5 text-xs text-muted-foreground cursor-pointer select-none whitespace-nowrap">
                <input
                  type="checkbox"
                  checked={hideClosed}
                  onChange={(e) => setHideClosed(e.target.checked)}
                  className="h-3.5 w-3.5 rounded border-slate-300 text-primary focus:ring-primary"
                />
                <span>隐藏已停招 ({closedCount})</span>
              </label>
            )}
            <span className="text-xs text-muted-foreground tabular-nums ml-auto">
              {(hideClosed || onlyChanged) && visibleItems.length !== items.length
                ? `显示 ${visibleItems.length} / ${items.length} 个`
                : `共 ${items.length} 个关注岗位`}
            </span>
          </div>
          <div className="flex items-center gap-1.5 text-[11px] text-muted-foreground">
            <Activity className="h-3 w-3 text-violet-500 shrink-0" />
            <span>
              已关注岗位在定时扫描冷却期满后会自动优先盯防（仍在每日详情配额内），捕获涨薪、门槛变化、JD 改写或停招/重开后将在此高亮提示。
            </span>
          </div>
        </CardContent>
      </Card>

      {/* 关注列表 */}
      {loading ? (
        <div className="flex items-center justify-center py-16 text-sm text-muted-foreground gap-2">
          <Loader2 className="h-4 w-4 animate-spin text-primary" />
          正在加载跨平台关注岗位...
        </div>
      ) : visibleItems.length === 0 ? (
        <Card className="border-dashed border-slate-300/80 dark:border-white/15 bg-white/85 dark:bg-[#171d29]/85">
          <CardContent className="py-14 text-center space-y-2">
            <Star className="h-8 w-8 mx-auto text-amber-400/70" />
            <div className="text-sm font-medium text-foreground">
              {items.length > 0 && (hideClosed || onlyChanged)
                ? onlyChanged
                  ? '当前筛选下暂无近期异动岗位'
                  : '当前已隐藏全部已停招岗位'
                : '还没有星标关注的岗位'}
            </div>
            <p className="text-xs text-muted-foreground max-w-md mx-auto">
              {items.length > 0 && (hideClosed || onlyChanged) ? (
                <button
                  type="button"
                  onClick={() => {
                    setHideClosed(false)
                    setOnlyChanged(false)
                  }}
                  className="text-primary underline underline-offset-2 cursor-pointer"
                >
                  显示全部 {items.length} 个关注岗位
                </button>
              ) : (
                '在「定向寻岗」搜到心仪机会点一下「关注」，或在 Boss、智联、猎聘、51job、央国企、外聘网、广西人才网任意列表点星标，都会集中汇总到这里，方便你统一拉 JD、精修简历与投递。'
              )}
            </p>
          </CardContent>
        </Card>
      ) : (
        <Card className="border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] shadow-xs overflow-hidden">
          <div className="divide-y divide-slate-100 dark:divide-white/8">
            {visibleItems.map((item) => {
              const desc = getPlatformDescriptor(item.platform)
              const ck = `${item.platform}:${item.jobKey}`
              const isEditing = editingKey === ck
              const isDelivered = Boolean(
                item.deliveryStatus &&
                  (item.deliveryStatus.includes('已投') ||
                    item.deliveryStatus.includes('已打招呼') ||
                    item.deliveryStatus.includes('已沟通') ||
                    item.deliveryStatus.includes('已网申'))
              )

              return (
                <div
                  key={ck}
                  className={`px-4 py-3 space-y-2 hover:bg-slate-50/75 dark:hover:bg-white/[0.03] transition-colors ${
                    item.platformClosed ? 'opacity-75' : ''
                  }`}
                >
                  <div className="flex flex-wrap items-center justify-between gap-3">
                    <div className="min-w-0 flex-1 space-y-1">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <PlatformBrandLogo platform={item.platform} className="h-5 w-5" />
                        {item.grade && (
                          <span
                            className={`inline-flex items-center rounded border px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums ${gradeBadgeClass(
                              item.grade
                            )}`}
                          >
                            {item.grade} {item.score != null ? item.score.toFixed(0) : ''}
                          </span>
                        )}
                        {item.aiGrade && (
                          <span className="inline-flex items-center rounded border border-primary/30 bg-primary/10 px-1.5 py-0.2 text-[10.5px] font-semibold text-primary tabular-nums">
                            AI {item.aiGrade} {item.aiScore != null ? item.aiScore.toFixed(0) : ''}
                          </span>
                        )}
                        <button
                          type="button"
                          disabled={!item.localRowExists || !item.sourceRowId}
                          onClick={() => {
                            if (item.sourceRowId) {
                              onOpenJobDetail(item.platform, item.sourceRowId, item.trackId)
                            }
                          }}
                          className="text-left text-sm font-semibold text-foreground hover:text-primary transition-colors disabled:hover:text-foreground"
                        >
                          {item.jobName || '未命名岗位'}
                        </button>
                        {item.originType === 'TARGETED_SEARCH' && (
                          <span className="rounded bg-teal-500/12 text-teal-700 dark:text-teal-300 px-1.5 py-0.2 text-[10px] font-medium">
                            寻岗收录
                          </span>
                        )}
                        {item.originType === 'PLATFORM_FAVORITE' && (
                          <span className="rounded bg-amber-500/12 text-amber-800 dark:text-amber-300 px-1.5 py-0.2 text-[10px] font-medium">
                            平台收藏
                          </span>
                        )}
                        {isDelivered && (
                          <span className="rounded bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 px-1.5 py-0.2 text-[10px] font-medium">
                            {item.deliveryStatus}
                          </span>
                        )}
                        {item.platformClosed && (
                          <span
                            className={`rounded px-1.5 py-0.2 text-[10px] ${
                              item.staleArchived
                                ? 'bg-amber-100/90 text-amber-800 dark:bg-amber-900/35 dark:text-amber-300'
                                : item.userArchived
                                ? 'bg-slate-200 dark:bg-white/10 text-slate-600 dark:text-slate-300'
                                : 'bg-rose-100 text-rose-700 dark:bg-rose-900/40 dark:text-rose-300'
                            }`}
                          >
                            {item.staleArchived
                              ? '久未见已收起'
                              : item.userArchived
                              ? '已归档停招'
                              : '平台已停招'}
                          </span>
                        )}
                        {dedupeRecentChanges(item.recentChanges).map((ch, idx) => (
                          <Tooltip
                            key={ch.id ?? `${ch.changeType}-${idx}`}
                            content={
                              privacyMode
                                ? ch.changeLabel || '岗位条件变动（隐私模式已隐藏明细）'
                                : ch.summary || ch.changeLabel || ch.changeType
                            }
                          >
                            <button
                              type="button"
                              disabled={!item.localRowExists || !item.sourceRowId}
                              onClick={() => {
                                if (item.sourceRowId) {
                                  onOpenJobDetail(item.platform, item.sourceRowId, item.trackId, 'company')
                                }
                              }}
                              className={`inline-flex items-center gap-0.5 rounded-full border px-1.5 py-0.2 text-[10px] font-semibold transition-opacity hover:opacity-85 cursor-pointer disabled:cursor-default ${changeChipClass(
                                ch.changeType
                              )}`}
                            >
                              <Activity className="h-2.5 w-2.5" />
                              <span>{ch.changeLabel || ch.changeType}</span>
                            </button>
                          </Tooltip>
                        ))}
                        {!item.hasFullJd && item.platform !== 'soe' && !item.platformClosed && (
                          <span className="rounded bg-amber-500/12 text-amber-800 dark:text-amber-300 px-1.5 py-0.2 text-[10px]">
                            待补拉 JD
                          </span>
                        )}
                      </div>

                      <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-muted-foreground">
                        <span className="font-medium text-foreground/90 privacy-mask">
                          {item.companyName || '未知公司'}
                        </span>
                        {item.location && <span>· {item.location}</span>}
                        {item.experience && <span>· {item.experience}</span>}
                        {item.degree && <span>· {item.degree}</span>}
                        {item.starredAt && (
                          <span className="text-[11px] opacity-75">
                            · 关注于 {item.starredAt.slice(0, 10)}
                          </span>
                        )}
                      </div>

                      {item.hasRecentChanges && item.recentChanges && item.recentChanges.length > 0 && (() => {
                        const totalChanges = item.recentChangeCount ?? item.recentChanges.length
                        return (
                          <button
                            type="button"
                            disabled={!item.localRowExists || !item.sourceRowId}
                            onClick={() => {
                              if (item.sourceRowId) {
                                onOpenJobDetail(item.platform, item.sourceRowId, item.trackId, 'company')
                              }
                            }}
                            className="inline-flex max-w-full items-center gap-1.5 rounded-lg border border-violet-500/20 bg-violet-500/[0.06] px-2 py-0.5 text-[11px] text-violet-900 dark:text-violet-200 hover:bg-violet-500/12 transition-colors cursor-pointer text-left"
                          >
                            <Activity className="h-3 w-3 shrink-0 text-violet-600 dark:text-violet-400" />
                            <span className="truncate privacy-mask">
                              最新变动：{item.recentChanges[0].summary || item.recentChanges[0].changeLabel}
                              {totalChanges > 1 ? `（近30天共 ${totalChanges} 条）` : ''}
                            </span>
                          </button>
                        )
                      })()}
                    </div>

                    <div className="flex items-center gap-1.5 shrink-0">
                      <span className="text-sm font-bold text-orange-600 dark:text-orange-400 tabular-nums privacy-mask mr-1">
                        {item.salary || '面议'}
                      </span>
                      {!isEditing && !item.note && (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          onClick={() => {
                            setEditingKey(ck)
                            setNoteDraft('')
                          }}
                          className="h-7 px-2 text-xs border-slate-200 dark:border-white/15 text-muted-foreground hover:text-primary hover:border-primary/35"
                          title="添加关注备注"
                        >
                          <Pencil className="h-3 w-3 mr-1" />
                          备注
                        </Button>
                      )}
                      {item.localRowExists && item.sourceRowId && (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          onClick={() => onOpenJobDetail(item.platform, item.sourceRowId!, item.trackId)}
                          className="h-7 px-2.5 text-xs border-primary/35 text-primary hover:bg-primary/10"
                        >
                          <FileText className="h-3 w-3 mr-1" />
                          详情
                        </Button>
                      )}
                      {(() => {
                        const useFallback = Boolean(item.linkFallback && item.fallbackExternalUrl)
                        const linkHref = useFallback ? item.fallbackExternalUrl! : item.jobUrl
                        if (!linkHref) return null
                        return (
                          <a
                            href={linkHref}
                            target="_blank"
                            rel="noopener noreferrer"
                            onClick={(e) => handleControlledJobLinkClick(e, linkHref, item.platform)}
                            className={`inline-flex h-7 w-7 items-center justify-center rounded-md border transition-colors ${
                              useFallback
                                ? 'border-amber-400/60 bg-amber-500/10 text-amber-700 dark:text-amber-300 hover:bg-amber-500/20'
                                : 'border-slate-200 dark:border-white/15 text-muted-foreground hover:text-primary hover:border-primary/40'
                            }`}
                            title={
                              useFallback
                                ? `原岗链接已失效或已停招，前往${desc.shortLabel}核对岗位状态`
                                : `在择栖专用窗口中打开${desc.shortLabel}原页`
                            }
                          >
                            <ExternalLink className="h-3 w-3" />
                          </a>
                        )
                      })()}
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={removingKey === ck}
                        onClick={() => void handleUnstar(item)}
                        className="h-7 w-7 p-0 text-xs border-amber-400/50 bg-amber-500/10 text-amber-700 dark:text-amber-300 hover:bg-amber-500/20"
                        title="取消星标关注"
                      >
                        <Star className="h-3.5 w-3.5 fill-amber-500 text-amber-500" />
                      </Button>
                    </div>
                  </div>

                  {/* 仅在有备注或编辑备注时展开备注条，空备注时不占额外行高 */}
                  {(isEditing || Boolean(item.note)) && (
                    <div className="pt-2 border-t border-slate-100 dark:border-white/8">
                      {isEditing ? (
                        <div className="flex items-center gap-2">
                          <Input
                            value={noteDraft}
                            onChange={(e) => setNoteDraft(e.target.value)}
                            placeholder="记下为什么关注、下次要问 HR 的问题、内推线索..."
                            className="h-8 text-xs flex-1 privacy-mask"
                          />
                          <Button
                            type="button"
                            size="sm"
                            disabled={savingNote}
                            onClick={() => void handleSaveNote(item)}
                            className="h-8 px-2.5 text-xs"
                          >
                            {savingNote ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Check className="h-3.5 w-3.5 mr-1" />}
                            保存
                          </Button>
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            onClick={() => setEditingKey(null)}
                            className="h-8 px-2 text-xs"
                          >
                            <X className="h-3.5 w-3.5" />
                          </Button>
                        </div>
                      ) : (
                        <div className="flex items-center justify-between gap-2 text-xs">
                          <span className="text-muted-foreground privacy-mask truncate">
                            备注：{item.note}
                          </span>
                          <button
                            type="button"
                            onClick={() => {
                              setEditingKey(ck)
                              setNoteDraft(item.note || '')
                            }}
                            className="inline-flex items-center gap-1 text-[11px] text-muted-foreground hover:text-primary shrink-0"
                          >
                            <Pencil className="h-3 w-3" />
                            修改备注
                          </button>
                        </div>
                      )}
                    </div>
                  )}
                </div>
              )
            })}
          </div>
        </Card>
      )}
    </div>
  )
}
