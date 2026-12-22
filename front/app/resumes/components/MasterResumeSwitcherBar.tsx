'use client'

import { useEffect, useMemo, useRef, useState } from 'react'
import {
  ChevronDown,
  FileText,
  Globe,
  Image as ImageIcon,
  Plus,
  Search,
  Star,
  Upload,
} from 'lucide-react'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { formatPlatformShort } from '@/app/preferences/components/job-track-types'
import {
  ResumeSummary,
  formatParseModeLabel,
} from '@/app/preferences/components/resume-types'

type Props = {
  masters: ResumeSummary[]
  selectedId: number | null
  activeResumeId: number | null
  tailoredCountByMaster: Map<number, number>
  busy?: boolean
  onSelect: (id: number) => void
  onOpenCreateBlank: () => void
  onUploadFile: (file: File) => void
}

const MAX_INLINE_LOCAL = 5
const MAX_INLINE_ONLINE = 7

/**
 * 为平台同步简历生成紧凑易辨识的短标签：
 * - 若标题为默认「XX在线简历」（含「Boss直聘在线简历」「智联招聘在线简历」等），直接显示精炼平台名；
 * - 若有自定义或细分岗位名（如广西人才「电商主管」），展示「广西人才 · 电商主管」。
 */
function formatOnlineChipLabel(resume: ResumeSummary): string {
  const plat = (resume.platformSyncSource || '').toLowerCase()
  const shortPlat = formatPlatformShort(plat)
  const rawTitle = (resume.title || '').trim()
  if (!rawTitle) return shortPlat

  const normalizedTitle = rawTitle.replace(/\s+/g, '').toLowerCase()
  const normalizedPlat = shortPlat.replace(/\s+/g, '').toLowerCase()
  const strippedDefault = normalizedTitle.replace(/(?:在线)?简历$/, '')

  const defaultAliases: Record<string, string[]> = {
    boss: ['boss', 'boss直聘'],
    zhilian: ['智联', '智联招聘'],
    liepin: ['猎聘'],
    job51: ['51job', '前程无忧'],
    '51job': ['51job', '前程无忧'],
    gxrc: ['广西人才', '广西人才网'],
    wpin: ['外聘', '外聘网'],
    soe: ['央国企', '央国企招聘'],
  }
  const aliases = defaultAliases[plat] || [normalizedPlat]

  if (
    normalizedTitle === normalizedPlat ||
    aliases.includes(normalizedTitle) ||
    aliases.includes(strippedDefault)
  ) {
    return plat === 'boss' ? 'Boss直聘' : shortPlat
  }
  return `${shortPlat} · ${rawTitle}`
}

/**
 * 母版库顶部双分区切换条（彻底区分「本地母版」与「平台在线」）：
 * - 第 1 排：本地原版母版（完整展示文件名，附带「+ 新建空白」与拖放上传提示）；
 * - 第 2 排（仅存在同步简历时展示）：平台在线简历，以紧凑平台短标排布，7+ 平台也能单行清爽容纳；
 * - 任一分组数量较多时，右上角提供统一可搜索的「全部 (N)」快选浮层，不撑高页面。
 */
export default function MasterResumeSwitcherBar({
  masters,
  selectedId,
  activeResumeId,
  tailoredCountByMaster,
  busy = false,
  onSelect,
  onOpenCreateBlank,
  onUploadFile,
}: Props) {
  const [dragging, setDragging] = useState(false)
  const [allMenuOpen, setAllMenuOpen] = useState(false)
  const [search, setSearch] = useState('')
  const menuRef = useRef<HTMLDivElement>(null)
  const searchInputRef = useRef<HTMLInputElement>(null)

  useEffect(() => {
    if (!allMenuOpen) return
    const timer = window.setTimeout(() => searchInputRef.current?.focus(), 20)
    const handleOutside = (e: MouseEvent) => {
      if (!menuRef.current?.contains(e.target as Node)) {
        setAllMenuOpen(false)
      }
    }
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setAllMenuOpen(false)
    }
    document.addEventListener('mousedown', handleOutside)
    document.addEventListener('keydown', handleKey)
    return () => {
      window.clearTimeout(timer)
      document.removeEventListener('mousedown', handleOutside)
      document.removeEventListener('keydown', handleKey)
    }
  }, [allMenuOpen])

  const localMasters = useMemo(
    () => masters.filter((r) => !r.platformSyncSource),
    [masters]
  )
  const onlineMasters = useMemo(
    () => masters.filter((r) => Boolean(r.platformSyncSource)),
    [masters]
  )

  const visibleLocalMasters = useMemo(() => {
    if (localMasters.length <= MAX_INLINE_LOCAL) return localMasters
    const head = localMasters.slice(0, MAX_INLINE_LOCAL)
    if (selectedId && !head.some((m) => m.id === selectedId)) {
      const hit = localMasters.find((m) => m.id === selectedId)
      if (hit) return [...head.slice(0, MAX_INLINE_LOCAL - 1), hit]
    }
    return head
  }, [localMasters, selectedId])

  const visibleOnlineMasters = useMemo(() => {
    if (onlineMasters.length <= MAX_INLINE_ONLINE) return onlineMasters
    const head = onlineMasters.slice(0, MAX_INLINE_ONLINE)
    if (selectedId && !head.some((m) => m.id === selectedId)) {
      const hit = onlineMasters.find((m) => m.id === selectedId)
      if (hit) return [...head.slice(0, MAX_INLINE_ONLINE - 1), hit]
    }
    return head
  }, [onlineMasters, selectedId])

  const showAllSearchButton =
    localMasters.length > MAX_INLINE_LOCAL ||
    onlineMasters.length > MAX_INLINE_ONLINE ||
    masters.length >= 6

  const filteredLocal = useMemo(() => {
    const q = search.trim().toLowerCase()
    if (!q) return localMasters
    return localMasters.filter((r) =>
      `${r.title || ''} ${r.fileName || ''} ${r.fileExt || ''}`.toLowerCase().includes(q)
    )
  }, [localMasters, search])

  const filteredOnline = useMemo(() => {
    const q = search.trim().toLowerCase()
    if (!q) return onlineMasters
    return onlineMasters.filter((r) => {
      const plat = r.platformSyncSource ? formatPlatformShort(r.platformSyncSource) : ''
      return `${r.title || ''} ${plat}`.toLowerCase().includes(q)
    })
  }, [onlineMasters, search])

  const buildTooltip = (r: ResumeSummary) => {
    const parts: string[] = []
    if (r.platformSyncSource) {
      parts.push(`${formatPlatformShort(r.platformSyncSource)}在线简历`)
      if (r.title) parts.push(r.title)
    } else if (r.fileExt) {
      parts.push(r.fileExt.toUpperCase())
    }
    if (r.projectCount) parts.push(`${r.projectCount}项经历`)
    const derived = tailoredCountByMaster.get(r.id) || 0
    if (derived > 0) parts.push(`${derived}份优化`)
    parts.push(formatParseModeLabel(r.parseMode, r.extractionStatus))
    return parts.join(' · ')
  }

  return (
    <div
      onDragOver={(e) => {
        e.preventDefault()
        setDragging(true)
      }}
      onDragLeave={(e) => {
        if (!e.currentTarget.contains(e.relatedTarget as Node)) {
          setDragging(false)
        }
      }}
      onDrop={(e) => {
        e.preventDefault()
        setDragging(false)
        const f = e.dataTransfer.files?.[0]
        if (f) onUploadFile(f)
      }}
      className={`relative rounded-2xl border px-3.5 py-2.5 transition-all ${
        dragging
          ? 'border-primary border-dashed bg-primary/10 shadow-sm'
          : 'border-border/90 bg-card/95 shadow-[0_1px_2px_rgba(15,23,42,0.04)]'
      }`}
    >
      {dragging && (
        <div className="pointer-events-none absolute inset-0 z-20 flex items-center justify-center gap-2 rounded-2xl bg-primary/10 text-xs font-semibold text-primary backdrop-blur-[2px]">
          <Upload className="h-4 w-4" />
          <span>松手导入新简历原版（支持 PDF / Word / MD / 图片）</span>
        </div>
      )}

      <div className="space-y-2">
        {/* 第 1 排：本地原版母版 + 新建空白 + 全部快选/拖放提示 */}
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex flex-wrap items-center gap-1.5 min-w-0 flex-1">
            <span className="inline-flex items-center gap-1 text-[11px] font-medium text-muted-foreground mr-1 shrink-0 select-none">
              <FileText className="h-3 w-3 opacity-75" />
              <span>本地母版</span>
              <span className="tabular-nums opacity-75">({localMasters.length})</span>
            </span>

            <div
              role="tablist"
              aria-label="本地简历母版"
              className="flex flex-wrap items-center gap-1.5 min-w-0"
            >
              {visibleLocalMasters.map((r) => {
                const isSelected = r.id === selectedId
                const isActive = r.active || r.id === activeResumeId
                const isPureImage = r.extractionStatus === 'IMAGE_ONLY'
                return (
                  <button
                    key={r.id}
                    type="button"
                    role="tab"
                    aria-selected={isSelected}
                    title={buildTooltip(r)}
                    onClick={() => onSelect(r.id)}
                    className={`inline-flex h-8 max-w-[280px] items-center gap-1.5 rounded-xl border px-2.5 text-xs transition-all cursor-pointer ${
                      isSelected
                        ? 'border-primary/45 bg-primary/10 text-primary font-semibold shadow-xs'
                        : 'border-border/80 bg-muted/45 text-muted-foreground hover:text-foreground hover:border-primary/35 hover:bg-card'
                    }`}
                  >
                    {isPureImage ? (
                      <ImageIcon className={`h-3.5 w-3.5 shrink-0 ${isSelected ? 'text-primary' : 'opacity-70'}`} />
                    ) : (
                      <FileText className={`h-3.5 w-3.5 shrink-0 ${isSelected ? 'text-primary' : 'opacity-70'}`} />
                    )}
                    <span className="truncate privacy-mask-strong">
                      {r.title || r.fileName}
                    </span>
                    {isActive && (
                      <span
                        title="全局默认母版"
                        className="inline-flex items-center gap-0.5 rounded-md bg-primary/15 px-1.5 py-0.5 text-[10px] font-semibold text-primary shrink-0 leading-none"
                      >
                        <Star className="h-2.5 w-2.5 fill-current" />
                        默认
                      </span>
                    )}
                  </button>
                )
              })}

              <button
                type="button"
                disabled={busy}
                onClick={onOpenCreateBlank}
                title="新建空白 Markdown 简历模板"
                className="inline-flex h-8 items-center gap-1 rounded-xl border border-dashed border-primary/40 bg-transparent hover:bg-primary/[0.08] px-2.5 text-xs font-medium text-primary transition-colors cursor-pointer disabled:opacity-45"
              >
                <Plus className="h-3.5 w-3.5" />
                <span>新建空白</span>
              </button>
            </div>
          </div>

          <div className="flex items-center gap-2 shrink-0">
            <span className="hidden 2xl:inline-flex items-center gap-1 text-[11px] text-muted-foreground/75 select-none">
              <Upload className="h-3 w-3 opacity-70" />
              <span>支持拖入文件导入</span>
            </span>

            {showAllSearchButton && (
              <div ref={menuRef} className="relative">
                <button
                  type="button"
                  aria-expanded={allMenuOpen}
                  aria-haspopup="menu"
                  onClick={() => {
                    setAllMenuOpen((v) => !v)
                    setSearch('')
                  }}
                  className={`inline-flex h-8 items-center gap-1.5 rounded-xl border px-2.5 text-xs font-medium transition-colors cursor-pointer ${
                    allMenuOpen
                      ? 'border-primary/50 bg-primary/10 text-primary'
                      : 'border-border/85 bg-card text-muted-foreground hover:text-foreground hover:border-primary/35'
                  }`}
                >
                  <Search className="h-3 w-3 opacity-80" />
                  <span>全部 ({masters.length})</span>
                  <ChevronDown className={`h-3.5 w-3.5 transition-transform ${allMenuOpen ? 'rotate-180' : ''}`} />
                </button>

                {allMenuOpen && (
                  <div
                    role="menu"
                    aria-label="搜索并切换全部简历母版"
                    className="absolute right-0 top-10 z-40 w-80 rounded-2xl border border-border bg-popover p-2.5 shadow-xl space-y-2.5 animate-in fade-in zoom-in-95 duration-100"
                  >
                    <div className="relative">
                      <Search className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-muted-foreground" />
                      <input
                        ref={searchInputRef}
                        value={search}
                        onChange={(e) => setSearch(e.target.value)}
                        placeholder="搜索母版名称、平台或格式..."
                        className="h-8 w-full rounded-lg border border-border bg-muted/40 pl-8 pr-2.5 text-xs text-foreground outline-none focus:border-primary focus:bg-card"
                      />
                    </div>
                    <div className="max-h-72 overflow-y-auto space-y-2 pr-0.5">
                      {filteredLocal.length === 0 && filteredOnline.length === 0 ? (
                        <div className="py-5 text-center text-xs text-muted-foreground">未找到匹配的简历</div>
                      ) : (
                        <>
                          {filteredLocal.length > 0 && (
                            <div className="space-y-0.5">
                              <div className="px-2 py-0.5 text-[10.5px] font-semibold text-muted-foreground">
                                本地母版 ({filteredLocal.length})
                              </div>
                              {filteredLocal.map((r) => {
                                const isSelected = r.id === selectedId
                                const isActive = r.active || r.id === activeResumeId
                                return (
                                  <button
                                    key={r.id}
                                    type="button"
                                    role="menuitem"
                                    onClick={() => {
                                      onSelect(r.id)
                                      setAllMenuOpen(false)
                                    }}
                                    className={`w-full flex items-center justify-between gap-2 rounded-xl px-2.5 py-2 text-left transition-colors cursor-pointer ${
                                      isSelected
                                        ? 'bg-primary/10 text-primary'
                                        : 'hover:bg-muted/60 text-foreground'
                                    }`}
                                  >
                                    <div className="flex items-center gap-2 min-w-0">
                                      <FileText className="h-3.5 w-3.5 shrink-0 opacity-75" />
                                      <div className="min-w-0">
                                        <div className="truncate text-xs font-medium privacy-mask-strong">
                                          {r.title || r.fileName}
                                        </div>
                                        <div className="truncate text-[10.5px] text-muted-foreground">
                                          {buildTooltip(r)}
                                        </div>
                                      </div>
                                    </div>
                                    {isActive && (
                                      <span className="shrink-0 rounded-md bg-primary/15 px-1.5 py-0.5 text-[10px] font-semibold text-primary">
                                        默认
                                      </span>
                                    )}
                                  </button>
                                )
                              })}
                            </div>
                          )}

                          {filteredOnline.length > 0 && (
                            <div className="space-y-0.5">
                              <div className="px-2 py-0.5 text-[10.5px] font-semibold text-muted-foreground">
                                平台在线简历 ({filteredOnline.length})
                              </div>
                              {filteredOnline.map((r) => {
                                const isSelected = r.id === selectedId
                                const isActive = r.active || r.id === activeResumeId
                                return (
                                  <button
                                    key={r.id}
                                    type="button"
                                    role="menuitem"
                                    onClick={() => {
                                      onSelect(r.id)
                                      setAllMenuOpen(false)
                                    }}
                                    className={`w-full flex items-center justify-between gap-2 rounded-xl px-2.5 py-2 text-left transition-colors cursor-pointer ${
                                      isSelected
                                        ? 'bg-primary/10 text-primary'
                                        : 'hover:bg-muted/60 text-foreground'
                                    }`}
                                  >
                                    <div className="flex items-center gap-2 min-w-0">
                                      <PlatformBrandLogo
                                        platform={r.platformSyncSource || 'boss'}
                                        className="h-4 w-4 rounded-[3px] shrink-0"
                                      />
                                      <div className="min-w-0">
                                        <div className="truncate text-xs font-medium privacy-mask-strong">
                                          {formatOnlineChipLabel(r)}
                                        </div>
                                        <div className="truncate text-[10.5px] text-muted-foreground">
                                          {buildTooltip(r)}
                                        </div>
                                      </div>
                                    </div>
                                    {isActive && (
                                      <span className="shrink-0 rounded-md bg-primary/15 px-1.5 py-0.5 text-[10px] font-semibold text-primary">
                                        默认
                                      </span>
                                    )}
                                  </button>
                                )
                              })}
                            </div>
                          )}
                        </>
                      )}
                    </div>
                  </div>
                )}
              </div>
            )}
          </div>
        </div>

        {/* 第 2 排（仅当存在平台在线同步简历时显示）：紧凑平台短标，7+ 平台单行整洁容纳 */}
        {onlineMasters.length > 0 && (
          <div className="flex flex-wrap items-center gap-1.5 pt-2 border-t border-border/60">
            <span className="inline-flex items-center gap-1 text-[11px] font-medium text-muted-foreground mr-1 shrink-0 select-none">
              <Globe className="h-3 w-3 opacity-75" />
              <span>平台在线</span>
              <span className="tabular-nums opacity-75">({onlineMasters.length})</span>
            </span>

            <div
              role="tablist"
              aria-label="平台在线简历"
              className="flex flex-wrap items-center gap-1.5 min-w-0 flex-1"
            >
              {visibleOnlineMasters.map((r) => {
                const isSelected = r.id === selectedId
                const isActive = r.active || r.id === activeResumeId
                return (
                  <button
                    key={r.id}
                    type="button"
                    role="tab"
                    aria-selected={isSelected}
                    title={buildTooltip(r)}
                    onClick={() => onSelect(r.id)}
                    className={`inline-flex h-7 max-w-[200px] items-center gap-1.5 rounded-lg border px-2.5 text-xs transition-all cursor-pointer ${
                      isSelected
                        ? 'border-primary/45 bg-primary/10 text-primary font-semibold shadow-xs'
                        : 'border-border/75 bg-muted/35 text-muted-foreground hover:text-foreground hover:border-primary/35 hover:bg-card'
                    }`}
                  >
                    <PlatformBrandLogo
                      platform={r.platformSyncSource || 'boss'}
                      className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                    />
                    <span className="truncate privacy-mask-strong">
                      {formatOnlineChipLabel(r)}
                    </span>
                    {isActive && (
                      <Star className="h-2.5 w-2.5 fill-current text-primary shrink-0" />
                    )}
                  </button>
                )
              })}

              {onlineMasters.length > MAX_INLINE_ONLINE && (
                <button
                  type="button"
                  onClick={() => setAllMenuOpen(true)}
                  className="inline-flex h-7 items-center rounded-lg border border-border/75 bg-card px-2 text-[11px] text-muted-foreground hover:text-primary hover:border-primary/40 transition-colors cursor-pointer"
                >
                  +{onlineMasters.length - MAX_INLINE_ONLINE} 更多
                </button>
              )}
            </div>

            <span className="hidden lg:inline-flex items-center text-[11px] text-muted-foreground/80 shrink-0 select-none">
              单向同步副本 · 修改请前往对应平台
            </span>
          </div>
        )}
      </div>
    </div>
  )
}
