'use client'

import React, { useEffect, useMemo, useRef, useState } from 'react'
import Link from 'next/link'
import {
  AlertTriangle,
  ArrowRight,
  BookmarkPlus,
  Check,
  CheckCircle2,
  ChevronDown,
  Compass,
  Copy,
  Download,
  ExternalLink,
  Eye,
  FileEdit,
  FileText,
  Image as ImageIcon,
  ListChecks,
  ListOrdered,
  Loader2,
  MessageSquareText,
  MoreHorizontal,
  Pencil,
  Printer,
  RefreshCw,
  Save,
  Scissors,
  Send,
  Sparkles,
  Target,
  Trash2,
  Upload,
  UserRound,
  Wand2,
} from 'lucide-react'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { API_BASE } from '@/lib/api'
import { openInControlledBrowser } from '@/lib/controlled-browser'
import {
  getPlatformDescriptor,
  getPlatformOnlineResumeUrl,
  normalizePlatformId,
} from '@/lib/platforms'
import { isImeSafeEnter } from '@/lib/utils'
import { useLocalStorageValue } from '@/lib/useLocalStorageValue'
import {
  LOCAL_PRINT_CONTACT_STORAGE_KEY,
  buildLocalExportMarkdown,
  hasLocalPrintContact,
  parseLocalPrintContact,
  printTailoredResumeMarkdown,
} from '@/app/boss/analysis/tailored-resume-print'
import { exportTextFile } from '@/lib/file-export'
import AdoptRewriteToMasterModal from './AdoptRewriteToMasterModal'
import PrintContactModal from './PrintContactModal'
import ResumeMarkdownPreview from './ResumeMarkdownPreview'
import {
  ResumeSummary,
  ResumeTailorWorkbenchResult,
  TailorRewriteItem,
} from '@/app/preferences/components/resume-types'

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

const EMPTY_KEYWORDS: ResumeTailorWorkbenchResult['keywordAlignments'] = []
const EMPTY_REWRITES: ResumeTailorWorkbenchResult['rewriteSuggestions'] = []

type TailorBoardTab = 'diagnosis' | 'deliverables'

function highlightPlaceholders(text: string): React.ReactNode {
  if (!text) return null
  const parts = text.split(/(\[待补充真实数据[^\]]*\])/g)
  return parts.map((p, idx) =>
    p.startsWith('[待补充真实数据') && p.endsWith(']') ? (
      <span
        key={idx}
        className="inline-block rounded bg-amber-100 dark:bg-amber-950/70 border border-amber-300/80 dark:border-amber-700/60 px-1.5 py-0.2 text-[11px] font-semibold text-amber-900 dark:text-amber-300 mx-0.5"
      >
        {p}
      </span>
    ) : (
      <React.Fragment key={idx}>{p}</React.Fragment>
    )
  )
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
      return 'bg-slate-200/80 dark:bg-white/10 text-slate-600 dark:text-slate-400 border-slate-300/60'
    default:
      return 'bg-violet-500/15 text-violet-700 dark:text-violet-300 border-violet-500/30'
  }
}

function parseDoneIndexes(raw: string | null): number[] {
  if (!raw) return []
  try {
    const parsed: unknown = JSON.parse(raw)
    return Array.isArray(parsed) ? parsed.filter((value): value is number => typeof value === 'number') : []
  } catch {
    return []
  }
}

export default function TailorAdviceBoard({
  resume,
  tailorReport,
  summaryText,
  fallbackMarkdown,
  parentMaster,
  saving,
  regenerating,
  composingAi = false,
  aiConfigured = false,
  imageBusy,
  imageVersion,
  editingTitle,
  titleDraft,
  onStartEditTitle,
  onChangeTitleDraft,
  onSaveTitle,
  onCancelEditTitle,
  onSaveGreeting,
  onSaveTailoredMarkdown,
  onComposeWithAi,
  onRenderTailoredImage,
  onNotice,
  onRegenerate,
  onDeleteResume,
  onJumpMaster,
  onTriggerImageUpload,
  onDeleteImage,
  onOpenZoomImage,
  onOpenBossGreeting,
  onMasterAdopted,
}: {
  resume: ResumeSummary
  tailorReport: ResumeTailorWorkbenchResult | null
  summaryText: string | null
  fallbackMarkdown: string
  parentMaster: ResumeSummary | null
  saving: boolean
  regenerating: boolean
  composingAi?: boolean
  aiConfigured?: boolean
  imageBusy: boolean
  imageVersion: number
  editingTitle: boolean
  titleDraft: string
  onStartEditTitle: () => void
  onChangeTitleDraft: (v: string) => void
  onSaveTitle: () => Promise<void>
  onCancelEditTitle: () => void
  onSaveGreeting: (greeting: string) => Promise<void>
  onSaveTailoredMarkdown?: (markdown: string) => Promise<void>
  onComposeWithAi?: (adoptedIndexes: number[]) => Promise<void>
  onRenderTailoredImage?: (markdown: string) => Promise<void>
  onNotice?: (n: { type: 'success' | 'error' | 'warning' | 'info'; text: string }) => void
  onRegenerate: () => Promise<void>
  onDeleteResume?: () => Promise<void>
  onJumpMaster: (masterId: number) => void
  onTriggerImageUpload: () => void
  onDeleteImage: () => Promise<void>
  onOpenZoomImage: () => void
  onOpenBossGreeting?: (resume: ResumeSummary, greetingText: string) => void
  onMasterAdopted?: () => void
}) {
  const savedGreeting = summaryText ?? tailorReport?.tailoredGreeting ?? ''
  const [greetingDraft, setGreetingDraft] = useState(savedGreeting)
  const [greetingSource, setGreetingSource] = useState({ resumeId: resume.id, savedGreeting })
  const savedTailoredMarkdown = (tailorReport?.tailoredMarkdown || fallbackMarkdown || '').trim()
  const [tailoredDraft, setTailoredDraft] = useState(savedTailoredMarkdown)
  const [tailoredSource, setTailoredSource] = useState({
    resumeId: resume.id,
    savedTailoredMarkdown,
    reportVersion: tailorReport?.generatedAt ?? JSON.stringify(tailorReport?.rewriteSuggestions ?? []),
  })
  const [tailoredViewMode, setTailoredViewMode] = useState<'preview' | 'edit'>('preview')
  const [activeBoardTab, setActiveBoardTab] = useState<TailorBoardTab>('diagnosis')
  const [copiedKey, setCopiedKey] = useState<string | null>(null)
  const [confirmDeleteImageOpen, setConfirmDeleteImageOpen] = useState(false)
  const [confirmDeleteResumeOpen, setConfirmDeleteResumeOpen] = useState(false)
  const [deletingResume, setDeletingResume] = useState(false)
  const [printContactOpen, setPrintContactOpen] = useState(false)
  const [savedPrintContactRaw] = useLocalStorageValue(LOCAL_PRINT_CONTACT_STORAGE_KEY)
  const hasContactHeader = useMemo(
    () => hasLocalPrintContact(parseLocalPrintContact(savedPrintContactRaw)),
    [savedPrintContactRaw]
  )
  const [adoptTarget, setAdoptTarget] = useState<{ idx: number; item: TailorRewriteItem } | null>(null)
  const [adoptedIndexes, setAdoptedIndexes] = useState<number[]>([])

  // 头部收口菜单状态（导出/复制下拉 + 更多菜单）
  const [exportMenuOpen, setExportMenuOpen] = useState(false)
  const [moreMenuOpen, setMoreMenuOpen] = useState(false)
  const exportMenuRef = useRef<HTMLDivElement>(null)
  const moreMenuRef = useRef<HTMLDivElement>(null)

  const legacyKey = `zeqi_advice_checked_${resume.id}`
  const reportVersion = tailorReport?.generatedAt ?? JSON.stringify(tailorReport?.rewriteSuggestions ?? [])
  const storageKey = `${legacyKey}_${reportVersion}`
  const canMigrateChecks = !!tailorReport && !tailorReport.sourceResumeUpdatedAt && !tailorReport.sourceJobInputHash
  const [savedChecks, setSavedChecks] = useLocalStorageValue(storageKey, canMigrateChecks ? legacyKey : undefined)
  const doneIndexes = useMemo(() => parseDoneIndexes(savedChecks), [savedChecks])

  if (greetingSource.resumeId !== resume.id || greetingSource.savedGreeting !== savedGreeting) {
    setGreetingSource({ resumeId: resume.id, savedGreeting })
    setGreetingDraft(savedGreeting)
  }

  if (
    tailoredSource.resumeId !== resume.id ||
    tailoredSource.savedTailoredMarkdown !== savedTailoredMarkdown ||
    tailoredSource.reportVersion !== reportVersion
  ) {
    const resumeChanged = tailoredSource.resumeId !== resume.id
    const reportChanged = tailoredSource.reportVersion !== reportVersion
    setTailoredSource({ resumeId: resume.id, savedTailoredMarkdown, reportVersion })
    setTailoredDraft(savedTailoredMarkdown)
    setTailoredViewMode('preview')
    if (resumeChanged) {
      setActiveBoardTab('diagnosis')
    }
    if (resumeChanged || reportChanged) {
      setAdoptedIndexes([])
      setAdoptTarget(null)
    }
  }

  useEffect(() => {
    if (!exportMenuOpen && !moreMenuOpen) return
    const handleOutside = (e: MouseEvent) => {
      const target = e.target as Node
      if (exportMenuOpen && !exportMenuRef.current?.contains(target)) {
        setExportMenuOpen(false)
      }
      if (moreMenuOpen && !moreMenuRef.current?.contains(target)) {
        setMoreMenuOpen(false)
      }
    }
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setExportMenuOpen(false)
        setMoreMenuOpen(false)
      }
    }
    document.addEventListener('mousedown', handleOutside)
    document.addEventListener('keydown', handleKey)
    return () => {
      document.removeEventListener('mousedown', handleOutside)
      document.removeEventListener('keydown', handleKey)
    }
  }, [exportMenuOpen, moreMenuOpen])

  useEffect(() => {
    if (!canMigrateChecks) return
    try {
      if (!localStorage.getItem(storageKey)) {
        const raw = localStorage.getItem(legacyKey)
        if (raw) {
          localStorage.setItem(storageKey, raw)
          localStorage.removeItem(legacyKey)
        }
      }
    } catch {
      // ignore
    }
  }, [canMigrateChecks, legacyKey, storageKey])

  const toggleRewriteDone = (idx: number) => {
    setSavedChecks((raw) => {
      const prev = parseDoneIndexes(raw)
      const next = prev.includes(idx) ? prev.filter((x) => x !== idx) : [...prev, idx]
      return JSON.stringify(next)
    })
  }

  const handleCopy = async (key: string, text: string) => {
    if (!text.trim()) return
    try {
      await navigator.clipboard.writeText(text)
      setCopiedKey(key)
      setTimeout(() => setCopiedKey(null), 1600)
    } catch {
      // ignore
    }
  }

  const keywords = tailorReport?.keywordAlignments ?? EMPTY_KEYWORDS
  const matchedKeywords = useMemo(() => keywords.filter((k) => k.status === 'MATCHED'), [keywords])
  const emphasizeKeywords = useMemo(() => keywords.filter((k) => k.status !== 'MATCHED' && k.status !== 'GAP'), [keywords])
  const gapKeywords = useMemo(() => keywords.filter((k) => k.status === 'GAP'), [keywords])

  const rewrites = tailorReport?.rewriteSuggestions ?? EMPTY_REWRITES
  const priorityOrder = tailorReport?.priorityOrder || []
  const trims = tailorReport?.trimSuggestions || []

  const doneCount = doneIndexes.filter((i) => i >= 0 && i < rewrites.length).length
  const greetingDirty = greetingDraft.trim() !== savedGreeting.trim()
  const tailoredDirty = tailoredDraft.trim() !== savedTailoredMarkdown.trim()
  const customImgUrl =
    resume.hasImageResume && resume.imageUrl ? `${API_BASE}${resume.imageUrl}?v=${imageVersion}` : null
  const normalizedPlat = (resume.targetPlatform || '').toLowerCase()
  const isBossTarget = !resume.targetPlatform || normalizedPlat === 'boss'
  const isKnownPlatform = KNOWN_BRAND_PLATFORMS.has(normalizedPlat)
  const platformDescriptor = isKnownPlatform ? getPlatformDescriptor(normalizePlatformId(normalizedPlat)) : null
  const platformDisplayName =
    PLATFORM_LABELS[normalizedPlat] || platformDescriptor?.displayName || resume.targetPlatform || '目标平台'
  const platformResumeUrl = isKnownPlatform ? getPlatformOnlineResumeUrl(normalizedPlat) : null

  const exportBaseName = useMemo(() => {
    const parts = [resume.targetCompanyName, resume.targetJobTitle].filter((v): v is string => Boolean(v && v.trim()))
    const raw = parts.length > 0 ? `定制简历_${parts.join('_')}` : resume.title || `定制简历_${resume.id}`
    return raw.replace(/[\\/:*?"<>|]/g, '_').slice(0, 64)
  }, [resume.targetCompanyName, resume.targetJobTitle, resume.title, resume.id])

  const handlePrintPdf = () => {
    const content = tailoredDraft.trim()
    if (!content) return
    const err = printTailoredResumeMarkdown(exportBaseName, content)
    if (err) {
      onNotice?.({ type: 'error', text: err })
    }
  }

  const handleDownloadMarkdown = async () => {
    const content = tailoredDraft.trim()
    if (!content) return
    const exportContent = buildLocalExportMarkdown(content)
    const res = await exportTextFile(`${exportBaseName}.md`, exportContent, {
      mimeType: 'text/markdown;charset=utf-8',
      fallbackExt: 'md',
    })
    if (!res.ok) {
      onNotice?.({ type: 'error', text: res.error })
      return
    }
    if (res.cancelled) return
    setCopiedKey('exported_md')
    window.setTimeout(() => setCopiedKey((prev) => (prev === 'exported_md' ? null : prev)), 2000)
    onNotice?.({
      type: 'success',
      text:
        res.method === 'desktop-dialog' && res.path
          ? `已保存定制简历 Markdown：${res.path}`
          : `已导出定制简历「${res.fileName}」，请前往系统「下载」目录查看${hasContactHeader ? '（已自动代入本机抬头资料）' : ''}。`,
    })
  }

  const copyableAllText = useMemo(() => {
    if (!tailorReport) return fallbackMarkdown.trim()
    const lines: string[] = []
    lines.push(`# ${resume.title}`)
    if (tailorReport.targetPositioning) lines.push(`\n> 投递定位：${tailorReport.targetPositioning}`)
    if (tailorReport.tailoredSummary) lines.push(`\n## 个人优势参考\n${tailorReport.tailoredSummary}`)
    if (rewrites.length) {
      lines.push('\n## 逐条改写建议')
      rewrites.forEach((rw, i) => {
        lines.push(`${i + 1}. [${rw.section || '项目经历'}${rw.projectName ? ` · ${rw.projectName}` : ''}]`)
        if (rw.originalFocus) lines.push(`   - 原表述：${rw.originalFocus}`)
        lines.push(`   - 建议改写：${rw.suggestedRewrite}`)
        if (rw.rationale) lines.push(`   - 理由：${rw.rationale}`)
      })
    }
    if (greetingDraft.trim()) lines.push(`\n## 打招呼开场白\n${greetingDraft.trim()}`)
    return lines.join('\n')
  }, [fallbackMarkdown, tailorReport, resume.title, rewrites, greetingDraft])

  return (
    <div className="space-y-4">
      {/* 顶部通栏头卡（上下两行全宽 + 贴底双 Tab，彻底消灭右侧空洞） */}
      <Card className="overflow-visible">
        <CardContent className="px-4 sm:px-5 pt-4 pb-3 space-y-3">
          {/* 第 1 行：全宽标题 + 状态胶囊 | 右侧精简操作（导出/复制下拉 + 重新生成 + 更多） */}
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="min-w-0 flex-1">
              {editingTitle ? (
                <div className="flex flex-wrap items-center gap-1.5">
                  <Input
                    value={titleDraft}
                    onChange={(e) => onChangeTitleDraft(e.target.value)}
                    onKeyDown={(e) => {
                      if (isImeSafeEnter(e)) void onSaveTitle()
                      if (e.key === 'Escape') onCancelEditTitle()
                    }}
                    maxLength={60}
                    autoFocus
                    className="h-8 max-w-md text-sm font-semibold privacy-mask-strong"
                  />
                  <Button
                    type="button"
                    size="sm"
                    disabled={saving}
                    onClick={() => void onSaveTitle()}
                    className="h-8 rounded-full bg-primary hover:bg-primary/90 text-primary-foreground px-3 text-xs"
                  >
                    <Check className="mr-1 h-3.5 w-3.5" />
                    保存名称
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={onCancelEditTitle}
                    className="h-8 rounded-full px-3 text-xs"
                  >
                    取消
                  </Button>
                </div>
              ) : (
                <div className="flex items-center gap-2 min-w-0">
                  <h2
                    onDoubleClick={onStartEditTitle}
                    title="双击可直接重命名"
                    className="text-[18px] font-bold text-foreground cursor-text truncate privacy-mask-strong"
                  >
                    {resume.title}
                  </h2>
                  <Tooltip content="重命名此优化稿">
                    <button
                      type="button"
                      aria-label="重命名此优化稿"
                      onClick={onStartEditTitle}
                      className="inline-flex h-6 w-6 items-center justify-center rounded-full text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-violet-700 dark:hover:text-violet-300 transition-colors cursor-pointer shrink-0"
                    >
                      <Pencil className="h-3.5 w-3.5" />
                    </button>
                  </Tooltip>
                  {resume.targetJobStatusLabel && (
                    <span
                      className={`rounded-full border px-2.5 py-0.5 text-[11px] font-semibold shrink-0 whitespace-nowrap ${statusPillClass(
                        resume.targetJobStatusBucket
                      )}`}
                    >
                      {resume.targetJobStatusLabel}
                    </span>
                  )}
                </div>
              )}
            </div>

            <div className="flex items-center gap-2 shrink-0">
              {/* 收口后的「导出 / 复制」主按钮下拉（跟随全局主题主色） */}
              <div ref={exportMenuRef} className="relative">
                <Button
                  type="button"
                  size="sm"
                  aria-expanded={exportMenuOpen}
                  aria-haspopup="menu"
                  onClick={() => {
                    setMoreMenuOpen(false)
                    setExportMenuOpen((v) => !v)
                  }}
                  className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3 text-xs font-medium gap-1.5"
                >
                  {copiedKey === 'all' ? (
                    <Check className="h-3.5 w-3.5" />
                  ) : (
                    <Download className="h-3.5 w-3.5" />
                  )}
                  <span>{copiedKey === 'all' ? '已复制清单' : '导出 / 复制'}</span>
                  <ChevronDown className={`h-3.5 w-3.5 opacity-85 transition-transform ${exportMenuOpen ? 'rotate-180' : ''}`} />
                </Button>

                {exportMenuOpen && (
                  <div
                    role="menu"
                    aria-label="导出或复制选项"
                    className="absolute right-0 top-10 z-40 w-48 rounded-xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#1a2232] p-1.5 shadow-xl space-y-0.5 animate-in fade-in zoom-in-95 duration-100"
                  >
                    {tailoredDraft.trim() && (
                      <>
                        <button
                          type="button"
                          role="menuitem"
                          onClick={() => {
                            setExportMenuOpen(false)
                            handlePrintPdf()
                          }}
                          className="w-full flex items-center gap-2 rounded-lg px-2.5 py-2 text-xs font-medium text-foreground hover:bg-primary/10 hover:text-primary cursor-pointer"
                        >
                          <Printer className="h-3.5 w-3.5 text-primary" />
                          打印 / 存 A4 PDF
                        </button>
                        <button
                          type="button"
                          role="menuitem"
                          onClick={() => {
                            setExportMenuOpen(false)
                            setPrintContactOpen(true)
                          }}
                          className="w-full flex items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-xs font-medium text-foreground hover:bg-primary/10 hover:text-primary cursor-pointer"
                        >
                          <span className="inline-flex items-center gap-2">
                            <UserRound className="h-3.5 w-3.5 text-primary/80" />
                            <span>本机导出抬头资料</span>
                          </span>
                          {hasContactHeader && (
                            <span className="rounded-full bg-emerald-500/15 px-1.5 py-0.5 text-[10px] text-emerald-700 dark:text-emerald-300">
                              已设
                            </span>
                          )}
                        </button>
                        <button
                          type="button"
                          role="menuitem"
                          onClick={() => {
                            setExportMenuOpen(false)
                            void handleDownloadMarkdown()
                          }}
                          className="w-full flex items-center gap-2 rounded-lg px-2.5 py-2 text-xs font-medium text-foreground hover:bg-primary/10 hover:text-primary cursor-pointer"
                        >
                          <Download className="h-3.5 w-3.5 text-emerald-600 dark:text-emerald-400" />
                          导出定制简历 .md
                        </button>
                      </>
                    )}
                    <button
                      type="button"
                      role="menuitem"
                      disabled={!copyableAllText}
                      onClick={() => {
                        setExportMenuOpen(false)
                        void handleCopy('all', copyableAllText)
                      }}
                      className="w-full flex items-center gap-2 rounded-lg px-2.5 py-2 text-xs font-medium text-foreground hover:bg-slate-100 dark:hover:bg-white/[0.06] cursor-pointer disabled:opacity-40"
                    >
                      <Copy className="h-3.5 w-3.5 text-muted-foreground" />
                      复制全部改写清单
                    </button>
                  </div>
                )}
              </div>

              {resume.targetJobId && parentMaster && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={regenerating}
                  onClick={() => void onRegenerate()}
                  className="h-8 rounded-xl text-xs px-3 border-border/90 shadow-none"
                >
                  {regenerating ? (
                    <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                  ) : (
                    <RefreshCw className="mr-1.5 h-3.5 w-3.5" />
                  )}
                  重新生成
                </Button>
              )}

              {/* 更多溢出菜单（重命名 / 删除） */}
              <div ref={moreMenuRef} className="relative">
                <Tooltip content="更多操作" disabled={moreMenuOpen}>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    aria-label="更多操作"
                    aria-expanded={moreMenuOpen}
                    aria-haspopup="menu"
                    onClick={() => {
                      setExportMenuOpen(false)
                      setMoreMenuOpen((v) => !v)
                    }}
                    className="h-8 w-8 rounded-xl p-0 text-muted-foreground hover:text-foreground border-border/90 shadow-none"
                  >
                    <MoreHorizontal className="h-4 w-4" />
                  </Button>
                </Tooltip>

                {moreMenuOpen && (
                  <div
                    role="menu"
                    aria-label="更多优化稿操作"
                    className="absolute right-0 top-10 z-40 w-40 rounded-xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#1a2232] p-1.5 shadow-xl space-y-0.5 animate-in fade-in zoom-in-95 duration-100"
                  >
                    <button
                      type="button"
                      role="menuitem"
                      onClick={() => {
                        setMoreMenuOpen(false)
                        onStartEditTitle()
                      }}
                      className="w-full flex items-center gap-2 rounded-lg px-2.5 py-2 text-xs text-foreground hover:bg-slate-100 dark:hover:bg-white/[0.06] cursor-pointer"
                    >
                      <Pencil className="h-3.5 w-3.5 text-muted-foreground" />
                      重命名优化稿
                    </button>
                    {onDeleteResume && (
                      <button
                        type="button"
                        role="menuitem"
                        onClick={() => {
                          setMoreMenuOpen(false)
                          setConfirmDeleteResumeOpen(true)
                        }}
                        className="w-full flex items-center gap-2 rounded-lg px-2.5 py-2 text-xs text-rose-600 dark:text-rose-400 hover:bg-rose-500/10 cursor-pointer"
                      >
                        <Trash2 className="h-3.5 w-3.5" />
                        删除此优化稿
                      </button>
                    )}
                  </div>
                )}
              </div>
            </div>
          </div>

          {/* 第 2 行：通栏上下文信息条（铺满整张头卡宽度，左右舒展对齐） */}
          <div className="w-full flex flex-wrap items-center justify-between gap-x-4 gap-y-1.5 rounded-xl border border-violet-500/20 bg-violet-500/[0.045] px-3.5 py-2 text-xs">
            <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-violet-900 dark:text-violet-200 min-w-0">
              <Target className="h-3.5 w-3.5 text-violet-600 dark:text-violet-400 shrink-0" />
              <span className="font-semibold">
                {resume.targetCompanyName ? `${resume.targetCompanyName} · ` : ''}
                {resume.targetJobTitle || '外部 JD 岗位'}
              </span>
              {resume.targetJobSalary && (
                <span className="font-semibold text-teal-700 dark:text-teal-300 privacy-mask-strong">
                  {resume.targetJobSalary}
                </span>
              )}
              {resume.targetPlatform && (
                <span className="inline-flex items-center gap-1 rounded-md bg-violet-500/12 px-1.5 py-0.5 text-[10.5px] font-medium">
                  {KNOWN_BRAND_PLATFORMS.has(normalizedPlat) && (
                    <PlatformBrandLogo platform={normalizedPlat} className="h-3 w-3 rounded-[2px] shrink-0" />
                  )}
                  <span>{PLATFORM_LABELS[normalizedPlat] || resume.targetPlatform}</span>
                </span>
              )}
              {tailorReport?.modelUsed && (
                <span className="text-[11px] text-violet-800/75 dark:text-violet-300/75">
                  · 模型 {tailorReport.modelUsed}
                </span>
              )}
              {resume.tailorStale && (
                <span className="rounded-full bg-amber-500/15 px-2 py-0.5 text-[10.5px] font-medium text-amber-900 dark:text-amber-200">
                  母版或 JD 已更新，建议重新生成
                </span>
              )}
            </div>

            {parentMaster && (
              <button
                type="button"
                onClick={() => onJumpMaster(parentMaster.id)}
                className="text-[11.5px] font-medium text-violet-700 dark:text-violet-300 hover:underline shrink-0 cursor-pointer privacy-mask-strong"
              >
                来源原版：《{parentMaster.title}》→
              </button>
            )}
          </div>

          {tailorReport?.warnings && tailorReport.warnings.length > 0 && (
            <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200 space-y-0.5">
              {tailorReport.warnings.map((w, i) => (
                <div key={i} className="flex items-start gap-1.5">
                  <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5" />
                  <span>{w}</span>
                </div>
              ))}
            </div>
          )}
        </CardContent>

        {/* 贴底双子 Tab：将长看板拆分为「改写诊断与清单」与「定制正文与投递素材」 */}
        <div
          role="tablist"
          aria-label="简历优化内容分区切换"
          className="flex flex-wrap items-center gap-1 sm:gap-2 px-4 sm:px-5 border-t border-slate-200/75 dark:border-white/[0.08] bg-slate-50/45 dark:bg-white/[0.015] rounded-b-2xl"
        >
          <button
            type="button"
            role="tab"
            aria-selected={activeBoardTab === 'diagnosis'}
            onClick={() => setActiveBoardTab('diagnosis')}
            className={`relative inline-flex items-center gap-1.5 px-3 py-2.5 text-[12.5px] transition-colors cursor-pointer whitespace-nowrap border-b-[2.5px] ${
              activeBoardTab === 'diagnosis'
                ? 'border-primary text-primary font-semibold'
                : 'border-transparent text-muted-foreground hover:text-foreground font-medium'
            }`}
          >
            <ListChecks className={`h-3.5 w-3.5 shrink-0 ${activeBoardTab === 'diagnosis' ? 'text-primary' : 'opacity-75'}`} />
            <span>改写诊断与清单</span>
            {rewrites.length > 0 && (
              <span
                className={`rounded-full px-1.5 py-0 text-[10.5px] tabular-nums ${
                  activeBoardTab === 'diagnosis'
                    ? 'bg-primary/15 text-primary'
                    : 'bg-muted text-muted-foreground'
                }`}
              >
                {doneCount}/{rewrites.length}
              </span>
            )}
          </button>

          <button
            type="button"
            role="tab"
            aria-selected={activeBoardTab === 'deliverables'}
            onClick={() => setActiveBoardTab('deliverables')}
            className={`relative inline-flex items-center gap-1.5 px-3 py-2.5 text-[12.5px] transition-colors cursor-pointer whitespace-nowrap border-b-[2.5px] ${
              activeBoardTab === 'deliverables'
                ? 'border-primary text-primary font-semibold'
                : 'border-transparent text-muted-foreground hover:text-foreground font-medium'
            }`}
          >
            <FileText className={`h-3.5 w-3.5 shrink-0 ${activeBoardTab === 'deliverables' ? 'text-primary' : 'opacity-75'}`} />
            <span>定制简历与打招呼</span>
            {resume.hasImageResume && (
              <span className="rounded-full bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 px-1.5 py-0 text-[10px] font-medium">
                含图
              </span>
            )}
          </button>
        </div>
      </Card>

      {/* ==================== Tab 1：改写诊断与清单 ==================== */}
      {activeBoardTab === 'diagnosis' && (
        <div className="space-y-4">
          {tailorReport ? (
            <>
              {/* 1. 投递定位与个人优势建议 */}
              {(tailorReport.targetPositioning || tailorReport.tailoredSummary) && (
                <Card className="border-primary/20 bg-gradient-to-br from-primary/[0.03] to-transparent">
                  <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
                    <CardTitle className="text-sm flex items-center gap-1.5">
                      <Compass className="h-4 w-4 text-primary" />
                      <span>1. 投递定位与「个人优势」改写参考</span>
                    </CardTitle>
                    {tailorReport.tailoredSummary && (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        onClick={() =>
                          void handleCopy(
                            'summary',
                            [tailorReport.targetPositioning, tailorReport.tailoredSummary]
                              .filter(Boolean)
                              .join('\n')
                          )
                        }
                        className="h-7 rounded-lg px-2.5 text-xs"
                      >
                        {copiedKey === 'summary' ? (
                          <Check className="mr-1 h-3 w-3 text-emerald-600" />
                        ) : (
                          <Copy className="mr-1 h-3 w-3" />
                        )}
                        {copiedKey === 'summary' ? '已复制' : '复制段落'}
                      </Button>
                    )}
                  </CardHeader>
                  <CardContent className="space-y-2.5 text-xs">
                    {tailorReport.targetPositioning && (
                      <div className="rounded-xl border border-primary/20 bg-card/90 px-3.5 py-2 font-semibold text-primary">
                        建议主标题 / 定位：{tailorReport.targetPositioning}
                      </div>
                    )}
                    {tailorReport.tailoredSummary && (
                      <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/90 dark:bg-white/[0.03] px-3.5 py-2.5 leading-6 text-foreground/90 privacy-mask-strong">
                        {highlightPlaceholders(tailorReport.tailoredSummary)}
                      </div>
                    )}
                  </CardContent>
                </Card>
              )}

              {/* 2. JD 关键词对齐可视化矩阵（全宽 3 列舒展展示） */}
              {keywords.length > 0 && (
                <Card>
                  <CardHeader className="pb-2.5">
                    <CardTitle className="text-sm flex flex-wrap items-center justify-between gap-2">
                      <span className="flex items-center gap-1.5">
                        <Sparkles className="h-4 w-4 text-teal-600 dark:text-teal-400" />
                        <span>2. JD 核心关键词对齐诊断（共 {keywords.length} 项）</span>
                      </span>
                      <div className="flex flex-wrap items-center gap-1.5 text-[11px] font-medium">
                        <span className="rounded-full bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 px-2.5 py-0.5">
                          已命中 {matchedKeywords.length}
                        </span>
                        <span className="rounded-full bg-teal-500/15 text-teal-700 dark:text-teal-300 px-2.5 py-0.5">
                          建议强化 {emphasizeKeywords.length}
                        </span>
                        <span className="rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2.5 py-0.5">
                          真实缺口 {gapKeywords.length}
                        </span>
                      </div>
                    </CardTitle>
                  </CardHeader>
                  <CardContent className="grid gap-3.5 md:grid-cols-3 text-xs">
                    {/* 已命中 */}
                    <div className="rounded-xl border border-emerald-500/25 bg-emerald-500/[0.04] p-3.5 space-y-2">
                      <div className="font-semibold text-emerald-800 dark:text-emerald-300 flex items-center gap-1.5">
                        <CheckCircle2 className="h-3.5 w-3.5" />
                        已命中优势（保留突出）
                      </div>
                      {matchedKeywords.length === 0 ? (
                        <div className="text-[11px] text-muted-foreground">暂无直接命中项</div>
                      ) : (
                        <div className="space-y-1.5">
                          {matchedKeywords.map((k, i) => (
                            <div key={i} className="rounded-lg bg-white/90 dark:bg-black/20 px-2.5 py-2">
                              <div className="font-semibold text-emerald-900 dark:text-emerald-200">
                                {k.keyword}
                              </div>
                              {k.actionHint && (
                                <div className="text-[11.5px] text-muted-foreground mt-0.5 leading-5 privacy-mask">
                                  {k.actionHint}
                                </div>
                              )}
                            </div>
                          ))}
                        </div>
                      )}
                    </div>

                    {/* 建议强化 */}
                    <div className="rounded-xl border border-teal-500/25 bg-teal-500/[0.04] p-3.5 space-y-2">
                      <div className="font-semibold text-teal-800 dark:text-teal-300 flex items-center gap-1.5">
                        <Target className="h-3.5 w-3.5" />
                        建议前置强化
                      </div>
                      {emphasizeKeywords.length === 0 ? (
                        <div className="text-[11px] text-muted-foreground">无额外待强化项</div>
                      ) : (
                        <div className="space-y-1.5">
                          {emphasizeKeywords.map((k, i) => (
                            <div key={i} className="rounded-lg bg-white/90 dark:bg-black/20 px-2.5 py-2">
                              <div className="font-semibold text-teal-900 dark:text-teal-200">
                                {k.keyword}
                              </div>
                              {k.actionHint && (
                                <div className="text-[11.5px] text-muted-foreground mt-0.5 leading-5 privacy-mask">
                                  {k.actionHint}
                                </div>
                              )}
                            </div>
                          ))}
                        </div>
                      )}
                    </div>

                    {/* 真实缺口 */}
                    <div className="rounded-xl border border-amber-500/30 bg-amber-500/[0.05] p-3.5 space-y-2">
                      <div className="font-semibold text-amber-900 dark:text-amber-300 flex items-center gap-1.5">
                        <AlertTriangle className="h-3.5 w-3.5" />
                        真实缺口（严禁编造）
                      </div>
                      {gapKeywords.length === 0 ? (
                        <div className="text-[11px] text-muted-foreground">无明显硬性缺口</div>
                      ) : (
                        <div className="space-y-1.5">
                          {gapKeywords.map((k, i) => (
                            <div key={i} className="rounded-lg bg-white/90 dark:bg-black/20 px-2.5 py-2">
                              <div className="font-semibold text-amber-900 dark:text-amber-200">
                                {k.keyword}
                              </div>
                              {k.actionHint && (
                                <div className="text-[11.5px] text-muted-foreground mt-0.5 leading-5 privacy-mask">
                                  {k.actionHint}
                                </div>
                              )}
                            </div>
                          ))}
                        </div>
                      )}
                    </div>
                  </CardContent>
                </Card>
              )}

              {/* 3. 逐条「原表述 → 建议改写」可视化左右对比卡 */}
              {rewrites.length > 0 && (
                <Card>
                  <CardHeader className="pb-2.5 space-y-2">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <CardTitle className="text-sm flex items-center gap-1.5">
                        <span>3. 逐条改写对照清单（改完一条打勾一条）</span>
                        <InfoTip
                          maxWidth={340}
                          content="在你常用的 Word / WPS / 超级简历中对照以下建议逐条修改，改完勾选复选框追踪进度；缺数字处用橙色占位符提醒，避免编造。"
                        />
                      </CardTitle>
                      <span className="text-xs font-semibold text-teal-700 dark:text-teal-300 tabular-nums">
                        已对照修改 {doneCount} / {rewrites.length} 条
                      </span>
                    </div>
                    <div className="h-1.5 w-full overflow-hidden rounded-full bg-slate-100 dark:bg-white/10">
                      <div
                        className="h-full rounded-full bg-gradient-to-r from-teal-500 to-emerald-500 transition-all duration-300"
                        style={{ width: `${rewrites.length ? Math.round((doneCount / rewrites.length) * 100) : 0}%` }}
                      />
                    </div>
                  </CardHeader>
                  <CardContent className="space-y-3 text-xs">
                    {rewrites.map((rw, idx) => {
                      const isDone = doneIndexes.includes(idx)
                      return (
                        <div
                          key={idx}
                          className={`rounded-xl border p-3.5 space-y-2.5 transition-all privacy-mask-strong ${
                            isDone
                              ? 'border-emerald-500/35 bg-emerald-500/[0.03] opacity-75'
                              : 'border-slate-200/85 dark:border-white/12 bg-white dark:bg-white/[0.02]'
                          }`}
                        >
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <label className="inline-flex items-center gap-2 cursor-pointer">
                              <input
                                type="checkbox"
                                checked={isDone}
                                onChange={() => toggleRewriteDone(idx)}
                                className="h-4 w-4 rounded accent-teal-600"
                              />
                              <span className="rounded bg-teal-600/15 text-teal-800 dark:text-teal-300 px-2 py-0.5 text-[10.5px] font-semibold">
                                {rw.section || '项目经历'}
                              </span>
                              {rw.projectName && (
                                <span className="font-bold text-foreground">
                                  {rw.projectName}
                                </span>
                              )}
                              {isDone && (
                                <span className="text-[10.5px] font-medium text-emerald-600">已对照修改</span>
                              )}
                            </label>
                            <div className="flex items-center gap-1.5 shrink-0">
                              {parentMaster && (
                                <Tooltip content={`将此条改写亮点沉淀回母版《${parentMaster.title}》，后续投其他岗位可直接复用`}>
                                  <button
                                    type="button"
                                    onClick={() => setAdoptTarget({ idx, item: rw })}
                                    className={`inline-flex items-center gap-1 rounded-md border px-2 py-0.5 text-[11px] font-medium transition-colors cursor-pointer ${
                                      adoptedIndexes.includes(idx)
                                        ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                                        : 'border-primary/30 bg-primary/[0.06] text-primary hover:bg-primary/12'
                                    }`}
                                  >
                                    {adoptedIndexes.includes(idx) ? (
                                      <Check className="h-3 w-3" />
                                    ) : (
                                      <BookmarkPlus className="h-3 w-3" />
                                    )}
                                    {adoptedIndexes.includes(idx) ? '已沉淀母版' : '沉淀到母版'}
                                  </button>
                                </Tooltip>
                              )}
                              <button
                                type="button"
                                onClick={() => void handleCopy(`rw_${idx}`, rw.suggestedRewrite)}
                                className="inline-flex items-center gap-1 rounded-md border border-border px-2 py-0.5 text-[11px] font-medium text-foreground/85 hover:border-primary/40 hover:text-primary hover:bg-primary/[0.06] cursor-pointer"
                              >
                                {copiedKey === `rw_${idx}` ? (
                                  <Check className="h-3 w-3 text-emerald-600" />
                                ) : (
                                  <Copy className="h-3 w-3" />
                                )}
                                {copiedKey === `rw_${idx}` ? '已复制' : '复制建议改写'}
                              </button>
                            </div>
                          </div>

                          <div className="grid gap-3 md:grid-cols-[minmax(0,1fr)_auto_minmax(0,1.25fr)] items-stretch">
                            <div className="rounded-lg border border-slate-200/80 dark:border-white/10 bg-slate-50/90 dark:bg-white/[0.03] p-3 space-y-1">
                              <div className="text-[10.5px] font-semibold text-muted-foreground">
                                原简历表述 / 待优化点
                              </div>
                              <div className="leading-5 text-foreground/80">
                                {rw.originalFocus || '原简历此处偏泛，建议按右侧方向聚焦重写'}
                              </div>
                            </div>
                            <div className="hidden md:flex items-center justify-center text-teal-500">
                              <ArrowRight className="h-4 w-4" />
                            </div>
                            <div className="rounded-lg border border-teal-500/30 bg-teal-500/[0.05] p-3 space-y-1">
                              <div className="text-[10.5px] font-semibold text-teal-700 dark:text-teal-300">
                                建议改写参考
                              </div>
                              <div className="leading-5 text-foreground font-medium">
                                {highlightPlaceholders(rw.suggestedRewrite)}
                              </div>
                            </div>
                          </div>

                          {rw.rationale && (
                            <div className="text-[11.5px] text-muted-foreground">
                              <span className="font-semibold text-foreground/80">对齐 JD 意图：</span>
                              {rw.rationale}
                            </div>
                          )}
                        </div>
                      )
                    })}
                  </CardContent>
                </Card>
              )}

              {/* 4. 结构排序与精简建议 */}
              {(priorityOrder.length > 0 || trims.length > 0) && (
                <div className="grid gap-4 md:grid-cols-2">
                  <Card>
                    <CardHeader className="pb-2">
                      <CardTitle className="text-sm flex items-center gap-1.5">
                        <ListOrdered className="h-4 w-4 text-teal-600 dark:text-teal-400" />
                        <span>4. 建议前置展示顺序</span>
                      </CardTitle>
                    </CardHeader>
                    <CardContent className="space-y-2 text-xs">
                      {priorityOrder.length === 0 ? (
                        <div className="text-muted-foreground">保持原版展示顺序即可</div>
                      ) : (
                        priorityOrder.map((step, i) => (
                          <div
                            key={i}
                            className="flex items-start gap-2 rounded-lg bg-slate-50/80 dark:bg-white/[0.03] px-3 py-2 leading-5"
                          >
                            <span className="flex h-5 w-5 shrink-0 items-center justify-center rounded-full bg-teal-600 text-[10.5px] font-bold text-white">
                              {i + 1}
                            </span>
                            <span className="text-foreground/90">{step}</span>
                          </div>
                        ))
                      )}
                    </CardContent>
                  </Card>

                  <Card>
                    <CardHeader className="pb-2">
                      <CardTitle className="text-sm flex items-center gap-1.5">
                        <Scissors className="h-4 w-4 text-amber-600 dark:text-amber-400" />
                        <span>5. 建议弱化 / 精简内容</span>
                      </CardTitle>
                    </CardHeader>
                    <CardContent className="space-y-2 text-xs">
                      {trims.length === 0 ? (
                        <div className="text-muted-foreground">当前经历与目标岗位相关性较好，无需大幅删减</div>
                      ) : (
                        trims.map((item, i) => (
                          <div
                            key={i}
                            className="rounded-lg border border-amber-500/20 bg-amber-500/[0.04] px-3 py-2 leading-5 text-foreground/85"
                          >
                            • {item}
                          </div>
                        ))
                      )}
                    </CardContent>
                  </Card>
                </div>
              )}
            </>
          ) : (
            /* 兼容历史无结构化 JSON 的定制版记录 */
            <Card>
              <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
                <CardTitle className="text-sm">已保存的优化清单文本</CardTitle>
                {resume.targetJobId && parentMaster && (
                  <Button
                    type="button"
                    size="sm"
                    disabled={regenerating}
                    onClick={() => void onRegenerate()}
                    className="h-8 rounded-lg bg-primary hover:bg-primary/90 text-primary-foreground text-xs"
                  >
                    {regenerating ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Sparkles className="mr-1 h-3 w-3" />}
                    升级为可视化诊断看板
                  </Button>
                )}
              </CardHeader>
              <CardContent>
                <pre className="max-h-[420px] overflow-auto whitespace-pre-wrap rounded-xl border border-slate-200 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-4 text-xs leading-6 text-foreground privacy-mask-strong">
                  {fallbackMarkdown || '暂无优化建议内容'}
                </pre>
              </CardContent>
            </Card>
          )}
        </div>
      )}

      {/* ==================== Tab 2：定制简历与打招呼（左文档 60% · 右配套 40% 双栏工作台） ==================== */}
      {activeBoardTab === 'deliverables' && (
        <div className="grid gap-4 lg:grid-cols-[minmax(0,1.4fr)_minmax(320px,1fr)] items-start">
          {/* 左栏主文档：一键合成岗位定制版完整简历预览与微调 */}
          {tailoredDraft.trim() ? (
            <Card>
              <CardHeader className="pb-2.5 flex flex-row flex-wrap items-center justify-between gap-2">
                <CardTitle className="text-sm flex items-center gap-1.5 whitespace-nowrap">
                  <FileText className="h-4 w-4 text-primary shrink-0" />
                  <span>定制版完整简历</span>
                  <InfoTip
                    maxWidth={340}
                    content="基于你的原版简历与改写建议在本地零编造合成，支持直接微调、导出干净 A4 PDF / .md 文件，也可在右侧一键渲染为本岗专属 Boss 图片简历。"
                  />
                </CardTitle>
                <div className="flex flex-wrap items-center gap-1.5">
                  <div className="inline-flex rounded-xl border border-border/85 bg-muted/50 p-0.5 text-[11px]">
                    <button
                      type="button"
                      onClick={() => setTailoredViewMode('preview')}
                      className={`inline-flex items-center gap-1 rounded-lg px-2 py-1 font-medium transition-colors cursor-pointer ${
                        tailoredViewMode === 'preview'
                          ? 'bg-card text-foreground shadow-xs'
                          : 'text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      <Eye className="h-3 w-3" />
                      预览
                    </button>
                    <button
                      type="button"
                      onClick={() => setTailoredViewMode('edit')}
                      className={`inline-flex items-center gap-1 rounded-lg px-2 py-1 font-medium transition-colors cursor-pointer ${
                        tailoredViewMode === 'edit'
                          ? 'bg-card text-foreground shadow-xs'
                          : 'text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      <FileEdit className="h-3 w-3" />
                      微调
                    </button>
                  </div>
                  <Tooltip content="设置仅存本机的姓名/手机/邮箱，存 PDF、导出 .md 与一键生成图片简历时自动补齐抬头并还原脱敏占位符（绝不外发 AI）">
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={() => setPrintContactOpen(true)}
                      className="h-8 rounded-xl px-2.5 text-xs shadow-none gap-1"
                    >
                      <UserRound className="h-3.5 w-3.5 text-primary/80" />
                      <span>抬头资料</span>
                      {hasContactHeader && (
                        <span className="h-1.5 w-1.5 rounded-full bg-emerald-500 shrink-0" />
                      )}
                    </Button>
                  </Tooltip>
                  {onComposeWithAi && tailorReport && (
                    <Tooltip
                      maxWidth={320}
                      content={
                        aiConfigured
                          ? '默认 0-Token 已产出干净可投的定制正文；点击可按需让 AI 零编造把全部改写建议（或你已勾选的条目）自然融进工作与项目经历中。'
                          : '请先在「设置 → AI 模型」中配置模型后，再使用 AI 融合润色成稿。'
                      }
                    >
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={!aiConfigured || composingAi || saving || regenerating}
                        onClick={() => void onComposeWithAi(doneIndexes)}
                        className="h-8 rounded-xl px-2.5 text-xs shadow-none border-primary/35 text-primary hover:bg-primary/10"
                      >
                        {composingAi ? (
                          <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
                        ) : (
                          <Wand2 className="mr-1 h-3.5 w-3.5" />
                        )}
                        {composingAi ? 'AI 融合中…' : 'AI 融合润色'}
                      </Button>
                    </Tooltip>
                  )}
                  <Button
                    type="button"
                    size="sm"
                    onClick={handlePrintPdf}
                    className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-2.5 text-xs"
                  >
                    <Printer className="mr-1 h-3.5 w-3.5" />
                    存 PDF
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => void handleDownloadMarkdown()}
                    className="h-8 rounded-xl px-2 text-xs shadow-none"
                  >
                    {copiedKey === 'exported_md' ? (
                      <Check className="mr-1 h-3 w-3 text-emerald-600" />
                    ) : (
                      <Download className="mr-1 h-3 w-3" />
                    )}
                    {copiedKey === 'exported_md' ? '已导出' : '.md'}
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => void handleCopy('tailored_resume_md', tailoredDraft)}
                    className="h-8 rounded-xl px-2 text-xs shadow-none"
                  >
                    {copiedKey === 'tailored_resume_md' ? (
                      <Check className="mr-1 h-3 w-3 text-emerald-600" />
                    ) : (
                      <Copy className="mr-1 h-3 w-3" />
                    )}
                    {copiedKey === 'tailored_resume_md' ? '已复制' : '复制'}
                  </Button>
                  {onSaveTailoredMarkdown && tailoredDirty && (
                    <Button
                      type="button"
                      size="sm"
                      disabled={saving}
                      onClick={() => void onSaveTailoredMarkdown(tailoredDraft.trim())}
                      className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3 text-xs"
                    >
                      {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                      保存微调
                    </Button>
                  )}
                </div>
              </CardHeader>
              <CardContent className="space-y-2.5">
                <p className="text-[11.5px] text-muted-foreground leading-5">
                  择栖仅单向同步平台简历、不会自动回写。导出 PDF / .md 或生成右侧图片简历时均会自动代入上方「抬头资料」（绝不外发 AI），请先核对替换
                  <span className="mx-1 rounded bg-amber-100 dark:bg-amber-950/70 px-1 py-0.2 text-amber-900 dark:text-amber-300 font-medium">
                    [待补充真实数据]
                  </span>
                  {isBossTarget
                    ? '；Boss 打招呼会自动带出右侧开场白与专属图简，HR 追要附件时再发导出的 PDF。'
                    : '；完成后按右侧「下一步 · 投递闭环」指引前往目标平台投递。'}
                </p>
                {tailoredViewMode === 'preview' ? (
                  <div className="max-h-[580px] overflow-y-auto rounded-xl border border-border/80 bg-card p-5 sm:p-6 privacy-mask-strong">
                    <ResumeMarkdownPreview markdown={tailoredDraft} />
                  </div>
                ) : (
                  <div className="space-y-2">
                    <Textarea
                      value={tailoredDraft}
                      onChange={(e) => setTailoredDraft(e.target.value)}
                      rows={20}
                      className="font-mono text-xs leading-6 privacy-mask-strong"
                    />
                    <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-muted-foreground">
                      <span>修改后点「保存微调」持久化到本机；导出 PDF / .md 会立即使用当前内容</span>
                      {onSaveTailoredMarkdown && (
                        <Button
                          type="button"
                          size="sm"
                          disabled={saving || !tailoredDirty}
                          onClick={() => void onSaveTailoredMarkdown(tailoredDraft.trim())}
                          className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3 text-xs"
                        >
                          {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                          保存微调
                        </Button>
                      )}
                    </div>
                  </div>
                )}
              </CardContent>
            </Card>
          ) : (
            <Card>
              <CardContent className="p-10 text-center text-xs text-muted-foreground">
                当前优化方案暂无合成后的完整简历正文，可点击右上角「重新生成」升级为完整定制版。
              </CardContent>
            </Card>
          )}

          {/* 右栏配套：下一步投递闭环（首屏可见） + 打招呼开场白 + 本岗专属定稿图片简历 */}
          <div className="space-y-4">
            {/* 1. 闭环 ①：下一步 · 投递与平台更新指引（首屏置顶，按目标平台智能适配） */}
            <Card className="border-primary/25 bg-gradient-to-br from-primary/[0.045] via-card to-card">
              <CardHeader className="pb-2 flex flex-row items-center justify-between gap-2">
                <CardTitle className="text-sm flex items-center gap-1.5">
                  <Send className="h-4 w-4 text-primary" />
                  <span>下一步 · 投递闭环</span>
                </CardTitle>
                <span className="rounded-full bg-primary/10 px-2 py-0.5 text-[10.5px] font-medium text-primary">
                  {isBossTarget && resume.targetJobId
                    ? 'Boss 免换附件直投'
                    : isKnownPlatform
                    ? `${platformDisplayName} 引导`
                    : '外部网申指引'}
                </span>
              </CardHeader>
              <CardContent className="space-y-2.5 text-xs">
                {isBossTarget && resume.targetJobId ? (
                  <>
                    <p className="text-[11.5px] text-muted-foreground leading-5">
                      Boss 岗位无需替换全局附件简历——直接发打招呼即可自动带出下方专属开场白
                      {resume.hasImageResume ? '与专属定稿图简' : '（配图后可一并发送图简）'}
                      ；等 HR 索要附件时再发送左侧导出的定制 A4 PDF。
                    </p>
                    <div className="flex flex-wrap items-center gap-2">
                      {onOpenBossGreeting && (
                        <Button
                          type="button"
                          size="sm"
                          onClick={() => onOpenBossGreeting(resume, greetingDraft)}
                          className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3.5 text-xs font-medium"
                        >
                          <Send className="mr-1.5 h-3.5 w-3.5" />
                          立即去 Boss 打招呼
                        </Button>
                      )}
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        asChild
                        className="h-8 rounded-xl px-3 text-xs shadow-none"
                      >
                        <Link href={`/boss?jobId=${resume.targetJobId}`}>
                          查看 Boss 岗位
                        </Link>
                      </Button>
                      {resume.targetJobUrl && (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          onClick={() => void openInControlledBrowser(resume.targetJobUrl, 'boss')}
                          className="h-8 rounded-xl px-2.5 text-xs shadow-none"
                        >
                          <span>原页</span>
                          <ExternalLink className="ml-1 h-3 w-3" />
                        </Button>
                      )}
                    </div>
                  </>
                ) : !isBossTarget && (resume.targetJobUrl || resume.targetJobId || platformResumeUrl) ? (
                  <>
                    <p className="text-[11.5px] text-muted-foreground leading-5">
                      1. 点左侧「存 PDF」导出本岗定制简历（已自动还原抬头资料）；2. 在择栖专用窗口前往 {platformDisplayName} 原岗投递或替换附件简历，并用下方开场白沟通。
                    </p>
                    <div className="flex flex-wrap items-center gap-2">
                      {resume.targetJobUrl ? (
                        <Button
                          type="button"
                          size="sm"
                          onClick={() => void openInControlledBrowser(resume.targetJobUrl, normalizedPlat)}
                          className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3.5 text-xs font-medium"
                        >
                          <span>前往 {platformDisplayName} 原岗投递</span>
                          <ExternalLink className="ml-1.5 h-3.5 w-3.5" />
                        </Button>
                      ) : resume.targetJobId && platformDescriptor ? (
                        <Button
                          type="button"
                          size="sm"
                          asChild
                          className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3.5 text-xs font-medium"
                        >
                          <Link href={`${platformDescriptor.routePath}?jobId=${resume.targetJobId}`}>
                            前往 {platformDisplayName} 查看该岗位
                          </Link>
                        </Button>
                      ) : null}
                      {platformResumeUrl && (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          onClick={() => void openInControlledBrowser(platformResumeUrl, normalizedPlat)}
                          className="h-8 rounded-xl px-3 text-xs shadow-none"
                        >
                          <span>打开 {platformDisplayName} 简历中心</span>
                          <ExternalLink className="ml-1 h-3 w-3" />
                        </Button>
                      )}
                    </div>
                  </>
                ) : (
                  <>
                    <p className="text-[11.5px] text-muted-foreground leading-5">
                      1. 点「抬头资料」配置仅存本机的联系方式并导出 A4 PDF；2. 将定制 PDF 与下方沟通开场白直接用于企业官网网申或邮件投递。
                    </p>
                    <div className="flex flex-wrap items-center gap-2">
                      <Button
                        type="button"
                        size="sm"
                        onClick={handlePrintPdf}
                        disabled={!tailoredDraft.trim()}
                        className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3.5 text-xs font-medium"
                      >
                        <Printer className="mr-1.5 h-3.5 w-3.5" />
                        导出定制 A4 PDF
                      </Button>
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        onClick={() => setPrintContactOpen(true)}
                        className="h-8 rounded-xl px-3 text-xs shadow-none"
                      >
                        <UserRound className="mr-1.5 h-3.5 w-3.5" />
                        {hasContactHeader ? '修改导出抬头' : '设置导出抬头'}
                      </Button>
                    </div>
                  </>
                )}
              </CardContent>
            </Card>

            {/* 2. 本岗专属沟通 / 打招呼开场白 */}
            <Card>
              <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
                <CardTitle className="text-sm flex items-center gap-1.5">
                  <MessageSquareText className="h-4 w-4 text-primary" />
                  <span>{isBossTarget ? '本岗专属「打招呼开场白」' : '本岗专属「沟通与开场白」'}</span>
                  <InfoTip
                    maxWidth={320}
                    content={
                      isBossTarget
                        ? '回到 Boss 对应岗位点击「打招呼」时，确认弹窗会自动优先匹配并带出这段专属开场白。'
                        : '可一键复制用于联系招聘方、邮件求职信或面试开场；仅存本机并支持 Alt+P 隐私保护。'
                    }
                  />
                </CardTitle>
                <div className="flex items-center gap-1.5 shrink-0">
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={!greetingDraft.trim()}
                    onClick={() => void handleCopy('greeting', greetingDraft)}
                    className="h-8 rounded-xl px-2.5 text-xs shadow-none"
                  >
                    {copiedKey === 'greeting' ? (
                      <Check className="mr-1 h-3 w-3 text-emerald-600" />
                    ) : (
                      <Copy className="mr-1 h-3 w-3" />
                    )}
                    {copiedKey === 'greeting' ? '已复制' : '复制'}
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant={greetingDirty ? 'default' : 'outline'}
                    disabled={saving || !greetingDirty}
                    onClick={() => void onSaveGreeting(greetingDraft.trim())}
                    className={`h-8 rounded-xl px-2.5 text-xs shadow-none ${
                      greetingDirty
                        ? 'bg-primary hover:bg-primary/90 text-primary-foreground'
                        : 'text-muted-foreground'
                    }`}
                  >
                    {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                    {greetingDirty ? '保存' : '已保存'}
                  </Button>
                </div>
              </CardHeader>
              <CardContent className="space-y-1.5">
                <Textarea
                  value={greetingDraft}
                  onChange={(e) => setGreetingDraft(e.target.value)}
                  rows={5}
                  maxLength={500}
                  placeholder={isBossTarget ? '针对该岗位的定制打招呼话术...' : '针对该岗位的沟通或自我介绍话术...'}
                  className="min-h-[120px] [field-sizing:content] max-h-[260px] text-xs leading-6 bg-muted/25 focus:bg-card privacy-mask-strong"
                />
                <div className="flex justify-between text-[11px] text-muted-foreground">
                  <span>
                    {isBossTarget
                      ? 'Boss 对该岗位打招呼时自动优先推荐'
                      : '仅存本机，可一键复制用于沟通'}
                  </span>
                  <span className="tabular-nums">{greetingDraft.length} / 500 字</span>
                </div>
              </CardContent>
            </Card>

            {/* 3. 本岗专属定稿图片简历管理 */}
            <Card>
              <CardHeader className="pb-2.5 flex flex-row flex-wrap items-center justify-between gap-2">
                <CardTitle className="text-sm flex items-center gap-1.5">
                  <ImageIcon className="h-4 w-4 text-primary" />
                  <span>本岗专属定稿图片简历</span>
                </CardTitle>
                <span
                  className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium ${
                    resume.hasImageResume
                      ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                      : 'bg-muted text-muted-foreground'
                  }`}
                >
                  {resume.hasImageResume ? '已配置专属图' : '沿用来源原版'}
                </span>
              </CardHeader>
              <CardContent className="space-y-3">
                <div className="flex flex-wrap items-center gap-2">
                  {onRenderTailoredImage && tailoredDraft.trim() && (
                    <Button
                      type="button"
                      size="sm"
                      disabled={imageBusy || saving}
                      onClick={() => void onRenderTailoredImage(tailoredDraft.trim())}
                      className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground text-xs px-3"
                    >
                      {imageBusy ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Sparkles className="mr-1 h-3 w-3" />}
                      按定制正文一键生成
                    </Button>
                  )}
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={imageBusy}
                    onClick={onTriggerImageUpload}
                    className="h-8 rounded-xl text-xs px-3 shadow-none"
                  >
                    {imageBusy ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Upload className="mr-1 h-3 w-3" />}
                    {resume.hasImageResume ? '替换图片' : '手动上传'}
                  </Button>
                  {resume.hasImageResume && (
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={imageBusy}
                      onClick={() => setConfirmDeleteImageOpen(true)}
                      className="h-8 rounded-xl text-xs px-2.5 text-rose-600 hover:text-rose-700 shadow-none"
                    >
                      <Trash2 className="mr-1 h-3 w-3" />
                      移除
                    </Button>
                  )}
                </div>

                <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-border/70 bg-muted/25 px-2.5 py-1.5 text-[11px]">
                  <span className="text-muted-foreground">
                    {hasContactHeader
                      ? '一键生成时将自动代入你配置的本机抬头资料（仅渲染入图，不改脱敏正文）'
                      : '暂未配置本机抬头资料，生成的图片简历将保持脱敏占位'}
                  </span>
                  <button
                    type="button"
                    onClick={() => setPrintContactOpen(true)}
                    className="font-medium text-primary hover:underline shrink-0 cursor-pointer"
                  >
                    {hasContactHeader ? '修改抬头资料' : '去设置抬头资料'}
                  </button>
                </div>

                {resume.imagePredatesSuggestion && (
                  <p className="text-xs text-amber-800 dark:text-amber-300">
                    优化建议已更新，若已修改简历请重新生成或上传定稿图。
                  </p>
                )}

                {customImgUrl ? (
                  <button
                    type="button"
                    onClick={onOpenZoomImage}
                    className="w-full flex justify-center rounded-xl border border-border/75 bg-muted/30 p-2.5 hover:border-primary/50 transition-colors cursor-zoom-in"
                  >
                    {/* eslint-disable-next-line @next/next/no-img-element */}
                    <img
                      src={customImgUrl}
                      alt="专属定稿图片简历"
                      className="max-h-72 w-auto object-contain privacy-mask-strong"
                    />
                  </button>
                ) : (
                  <div className="rounded-xl border border-dashed border-border bg-muted/20 px-4 py-6 text-center text-[11.5px] leading-5 text-muted-foreground">
                    可按左侧定制正文一键渲染，或上传你排版好的专属图片；不配置时 Boss 打招呼将自动沿用来源原版的图片简历。
                  </div>
                )}
              </CardContent>
            </Card>
          </div>
        </div>
      )}

      <PrintContactModal
        open={printContactOpen}
        onClose={() => setPrintContactOpen(false)}
        onSaved={(saved) => {
          const ok = hasLocalPrintContact(saved)
          onNotice?.({
            type: 'success',
            text: ok
              ? '已保存本机导出抬头资料（仅存本机，绝不外发 AI），导出 PDF / .md 与一键生成图片简历将自动补齐联系方式。'
              : '已清空本机导出抬头资料。',
          })
        }}
      />

      <AdoptRewriteToMasterModal
        open={Boolean(adoptTarget)}
        rewrite={adoptTarget?.item ?? null}
        parentMaster={parentMaster}
        onClose={() => setAdoptTarget(null)}
        onAdopted={(msg) => {
          if (adoptTarget) {
            setAdoptedIndexes((prev) =>
              prev.includes(adoptTarget.idx) ? prev : [...prev, adoptTarget.idx]
            )
          }
          onNotice?.({ type: 'success', text: msg })
          onMasterAdopted?.()
        }}
      />

      <ConfirmDialog
        open={confirmDeleteImageOpen}
        onClose={() => setConfirmDeleteImageOpen(false)}
        onConfirm={async () => {
          await onDeleteImage()
          setConfirmDeleteImageOpen(false)
        }}
        tone="danger"
        title="移除专属定稿图片？"
        subtitle={resume.title || resume.targetJobTitle || undefined}
        privacyMaskSubtitle
        description="将恢复沿用原版图片简历，不影响已生成的改写建议。"
        confirmLabel="确认移除"
        loading={imageBusy}
        loadingLabel="移除中..."
      />

      {onDeleteResume && (
        <ConfirmDialog
          open={confirmDeleteResumeOpen}
          onClose={() => setConfirmDeleteResumeOpen(false)}
          onConfirm={async () => {
            if (deletingResume) return
            setDeletingResume(true)
            try {
              await onDeleteResume()
              setConfirmDeleteResumeOpen(false)
            } finally {
              setDeletingResume(false)
            }
          }}
          tone="danger"
          title={`删除优化稿「${resume.title || resume.fileName}」？`}
          privacyMaskTitle
          description="永久移除该岗位的改写建议、专属开场白与定稿图，不影响来源原版母版。"
          confirmLabel="确认删除"
          loading={deletingResume}
          loadingLabel="删除中..."
        />
      )}
    </div>
  )
}
