'use client'

import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { useAiActionConfirm } from '@/app/components/useAiActionConfirm'
import {
  AlertCircle,
  Check,
  CheckCircle2,
  Copy,
  FileEdit,
  GitCompareArrows,
  Image as ImageIcon,
  Loader2,
  RefreshCw,
  Sparkles,
  Upload,
} from 'lucide-react'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { formatPlatformShort, type JobTrack } from '@/app/preferences/components/job-track-types'
import {
  type OnlineResumeCompareReport,
  type OptimizeAdvantageResult,
  type ResumeSummary,
} from '@/app/preferences/components/resume-types'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { InfoTip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'

type ToolTab = 'compare' | 'advantage'

type OnlineResumeToolsCardProps = {
  selectedResume: ResumeSummary
  masterResumes: ResumeSummary[]
  tracks: JobTrack[]
  useAi: boolean
  aiConfigured: boolean
  supportedSyncPlatforms: string[]
  syncBusy?: boolean
  onSyncPlatformResume?: (platform: string) => void
  onJumpToEditor?: () => void
  onJumpToAssets?: () => void
  onImportLocalFile?: () => void
}

function severityBadgeClass(severity: string): string {
  const s = (severity || '').toUpperCase()
  if (s === 'HIGH') {
    return 'bg-rose-500/12 text-rose-700 dark:text-rose-300 border-rose-500/25'
  }
  if (s === 'MEDIUM') {
    return 'bg-amber-500/12 text-amber-800 dark:text-amber-300 border-amber-500/25'
  }
  return 'bg-teal-500/10 text-teal-800 dark:text-teal-300 border-teal-500/25'
}

function severityLabel(severity: string): string {
  const s = (severity || '').toUpperCase()
  if (s === 'HIGH') return '高优先'
  if (s === 'MEDIUM') return '建议同步'
  return '参考'
}

function scorePillClass(score: number): string {
  if (score >= 85) {
    return 'bg-emerald-500/15 text-emerald-800 dark:text-emerald-300 border-emerald-500/30'
  }
  if (score >= 65) {
    return 'bg-amber-500/15 text-amber-800 dark:text-amber-300 border-amber-500/30'
  }
  return 'bg-rose-500/15 text-rose-700 dark:text-rose-300 border-rose-500/30'
}

function isPositiveDiagnostic(text: string): boolean {
  return /已包含|已命中|落在|较完整/.test(text)
}

export default function OnlineResumeToolsCard({
  selectedResume,
  masterResumes,
  tracks,
  useAi,
  aiConfigured,
  supportedSyncPlatforms,
  syncBusy = false,
  onSyncPlatformResume,
  onJumpToEditor,
  onJumpToAssets,
  onImportLocalFile,
}: OnlineResumeToolsCardProps) {
  const { privacyMode } = usePrivacy()
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()
  const localSelectId = useId()
  const trackSelectId = useId()

  const onlineResumes = useMemo(
    () => masterResumes.filter((r) => Boolean(r.platformSyncSource)),
    [masterResumes]
  )
  const localMasters = useMemo(
    () => masterResumes.filter((r) => !r.platformSyncSource && ((r.structuredMarkdownLength ?? 0) > 0 || (r.sanitizedTextLength ?? 0) > 0)),
    [masterResumes]
  )
  const isZeroFileMode = onlineResumes.length > 0 && masterResumes.every((r) => Boolean(r.platformSyncSource))

  const hasBothSides = onlineResumes.length > 0 && localMasters.length > 0
  const [activeTab, setActiveTab] = useState<ToolTab>(() => (hasBothSides ? 'compare' : 'advantage'))

  const [selectedOnlineId, setSelectedOnlineId] = useState<number | null>(null)
  const [selectedLocalId, setSelectedLocalId] = useState<number | null>(null)
  const [selectedTrackId, setSelectedTrackId] = useState<string>('')

  const [comparing, setComparing] = useState(false)
  const [compareReport, setCompareReport] = useState<OnlineResumeCompareReport | null>(null)
  const [compareError, setCompareError] = useState<string | null>(null)

  const [optimizing, setOptimizing] = useState(false)
  const [advantageResult, setAdvantageResult] = useState<OptimizeAdvantageResult | null>(null)
  const [advantageError, setAdvantageError] = useState<string | null>(null)

  const compareRequestSeq = useRef(0)
  const advantageRequestSeq = useRef(0)

  const clearCompare = () => {
    compareRequestSeq.current++
    setComparing(false)
    setCompareReport(null)
    setCompareError(null)
  }

  const clearAdvantage = () => {
    advantageRequestSeq.current++
    setOptimizing(false)
    setAdvantageResult(null)
    setAdvantageError(null)
  }

  const [copiedKey, setCopiedKey] = useState<string | null>(null)

  // 切换选中母版时自动同步对比双方默认项并清空旧报告，防止串版本展示
  useEffect(() => {
    clearCompare()
    clearAdvantage()

    if (selectedResume.platformSyncSource) {
      setSelectedOnlineId(selectedResume.id)
      const preferredLocal = localMasters.find((r) => r.active) ?? localMasters[0] ?? null
      setSelectedLocalId(preferredLocal?.id ?? null)
    } else {
      setSelectedLocalId(selectedResume.id)
      setSelectedOnlineId(onlineResumes[0]?.id ?? null)
    }

    const boundTrack = tracks.find((t) => t.resumeId === selectedResume.id)
    setSelectedTrackId(boundTrack ? String(boundTrack.id) : '')
  }, [selectedResume.id, selectedResume.platformSyncSource, selectedResume.updatedAt, localMasters, onlineResumes, tracks])

  const effectiveOnline = useMemo(
    () => onlineResumes.find((r) => r.id === selectedOnlineId) ?? onlineResumes[0] ?? null,
    [onlineResumes, selectedOnlineId]
  )
  const effectiveLocal = useMemo(
    () => localMasters.find((r) => r.id === selectedLocalId) ?? localMasters[0] ?? null,
    [localMasters, selectedLocalId]
  )

  const aiActive = useAi && aiConfigured

  const handleCopy = async (key: string, text: string) => {
    if (!text) return
    try {
      await navigator.clipboard.writeText(text)
      setCopiedKey(key)
      setTimeout(() => setCopiedKey((prev) => (prev === key ? null : prev)), 1800)
    } catch {
      // ignore clipboard errors
    }
  }

  const handleRunCompare = async (effectiveUseAi: boolean) => {
    if (comparing || !effectiveOnline || !effectiveLocal) return
    const seq = ++compareRequestSeq.current
    setComparing(true)
    setCompareError(null)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/compare-online`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          onlineResumeId: effectiveOnline.id,
          localMasterResumeId: effectiveLocal.id,
          useAi: effectiveUseAi,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (seq !== compareRequestSeq.current) return
      if (!res.ok || !data.success || !data.report) {
        setCompareError(data.message || `一致性体检失败（HTTP ${res.status}）`)
        return
      }
      setCompareReport(data.report as OnlineResumeCompareReport)
    } catch {
      if (seq === compareRequestSeq.current) setCompareError('无法连接后端服务，请稍后重试。')
    } finally {
      if (seq === compareRequestSeq.current) setComparing(false)
    }
  }

  const handleRunOptimizeAdvantage = async (effectiveUseAi: boolean) => {
    if (optimizing) return
    const seq = ++advantageRequestSeq.current
    setOptimizing(true)
    setAdvantageError(null)
    try {
      const parsedTrackId = selectedTrackId ? Number(selectedTrackId) : null
      const res = await fetch(`${API_BASE}/api/resumes/${selectedResume.id}/optimize-advantage`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          trackId: parsedTrackId && parsedTrackId > 0 ? parsedTrackId : null,
          useAi: effectiveUseAi,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (seq !== advantageRequestSeq.current) return
      if (!res.ok || !data.success || !data.result) {
        setAdvantageError(data.message || `个人优势优化失败（HTTP ${res.status}）`)
        return
      }
      setAdvantageResult(data.result as OptimizeAdvantageResult)
    } catch {
      if (seq === advantageRequestSeq.current) setAdvantageError('无法连接后端服务，请稍后重试。')
    } finally {
      if (seq === advantageRequestSeq.current) setOptimizing(false)
    }
  }

  const primarySyncPlatform = supportedSyncPlatforms[0] || 'boss'

  return (
    <Card className="overflow-hidden border-teal-500/20 bg-gradient-to-b from-teal-500/[0.035] via-transparent to-transparent">
      <CardContent className="p-4 sm:px-5 space-y-3.5">
        {/* 能力 ②：零文件上手闭环提示条（仅当全库均为平台同步在线简历、尚未上传本地文档时展现） */}
        {isZeroFileMode && effectiveOnline && (
          <div className="flex flex-wrap items-center justify-between gap-2.5 rounded-xl border border-[#00BEBD]/30 bg-[#00BEBD]/[0.07] dark:bg-[#00BEBD]/[0.1] px-3.5 py-2.5 text-xs">
            <div className="flex items-start gap-2 min-w-0 flex-1">
              <PlatformBrandLogo
                platform={effectiveOnline.platformSyncSource || 'boss'}
                className="h-4 w-4 rounded-[3px] mt-0.5 shrink-0"
              />
              <div className="space-y-0.5 min-w-0">
                <div className="font-semibold text-foreground">
                  零文件上手已就绪 · 跨平台通用母版
                </div>
                <p className="text-[11.5px] text-muted-foreground leading-5">
                  这份同步自 {formatPlatformShort(effectiveOnline.platformSyncSource || 'boss')} 的在线简历已本地脱敏归档，可直接用于 Boss直聘 / 智联 / 猎聘 / 51job / 广西人才网等平台评分与 AI 研判；也可直接润色导出 PDF 或图片简历。
                </p>
              </div>
            </div>
            <div className="flex flex-wrap items-center gap-1.5 shrink-0">
              {onJumpToEditor && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={onJumpToEditor}
                  className="h-7 rounded-lg px-2.5 text-[11px] bg-white/80 dark:bg-white/5"
                >
                  <FileEdit className="mr-1 h-3 w-3" />
                  润色 / 导 A4 PDF
                </Button>
              )}
              {onJumpToAssets && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={onJumpToAssets}
                  className="h-7 rounded-lg px-2.5 text-[11px] bg-white/80 dark:bg-white/5"
                >
                  <ImageIcon className="mr-1 h-3 w-3" />
                  生成图片简历
                </Button>
              )}
              {onImportLocalFile && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={onImportLocalFile}
                  className="h-7 rounded-lg px-2.5 text-[11px] bg-white/80 dark:bg-white/5"
                >
                  <Upload className="mr-1 h-3 w-3" />
                  补传本地 PDF
                </Button>
              )}
            </div>
          </div>
        )}

        {/* 顶部标题 + 轻量双功能切换 */}
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-1.5 min-w-0">
            <Sparkles className="h-4 w-4 text-teal-600 dark:text-teal-400 shrink-0" />
            <h3 className="text-sm font-semibold text-foreground">在线简历实战工具</h3>
            <InfoTip
              maxWidth={340}
              content="1) 对比平台在线简历与本地 PDF/Word 母版，1 分钟找出漏同步的核心技能与量化成果；2) 基于真实经历零编造打磨 HR 刷列表第一眼看到的 150 字「个人优势」。未配置大模型也可 0-Key 本地使用。"
            />
          </div>

          <div
            role="tablist"
            aria-label="在线简历实战工具切换"
            className="inline-flex rounded-xl border border-slate-200/85 dark:border-white/12 bg-slate-100/70 dark:bg-white/[0.04] p-0.5 text-xs"
          >
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'compare'}
              onClick={() => setActiveTab('compare')}
              className={`inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1 font-medium transition-colors cursor-pointer ${
                activeTab === 'compare'
                  ? 'bg-white dark:bg-[#1a2232] text-teal-700 dark:text-teal-300 shadow-xs'
                  : 'text-muted-foreground hover:text-foreground'
              }`}
            >
              <GitCompareArrows className="h-3.5 w-3.5 shrink-0" />
              <span>在线 vs 本地体检</span>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'advantage'}
              onClick={() => setActiveTab('advantage')}
              className={`inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1 font-medium transition-colors cursor-pointer ${
                activeTab === 'advantage'
                  ? 'bg-white dark:bg-[#1a2232] text-teal-700 dark:text-teal-300 shadow-xs'
                  : 'text-muted-foreground hover:text-foreground'
              }`}
            >
              <Sparkles className="h-3.5 w-3.5 shrink-0" />
              <span>HR 首屏「个人优势」</span>
            </button>
          </div>
        </div>

        {/* ==================== Panel 1: 在线简历 vs 本地母版一致性体检 ==================== */}
        {activeTab === 'compare' && (
          <div className="space-y-3">
            {onlineResumes.length === 0 ? (
              <div className="flex flex-wrap items-center justify-between gap-2.5 rounded-xl border border-dashed border-slate-200 dark:border-white/15 bg-white/60 dark:bg-white/[0.015] px-3.5 py-3 text-xs">
                <p className="text-muted-foreground leading-5">
                  尚未同步平台在线简历。同步后可与当前本地母版自动比对，快速揪出漏同步的技能、量化成果与期望薪资差异。
                </p>
                {onSyncPlatformResume && (
                  <div className="flex flex-wrap items-center gap-1.5">
                    {(supportedSyncPlatforms.length > 0 ? supportedSyncPlatforms : [primarySyncPlatform]).map((plat) => (
                      <Button
                        key={plat}
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={syncBusy}
                        onClick={() => onSyncPlatformResume(plat)}
                        className="h-8 rounded-lg px-2.5 text-xs gap-1.5 shrink-0"
                      >
                        <PlatformBrandLogo platform={plat} className="h-3.5 w-3.5 rounded-[2px]" />
                        <span>同步 {formatPlatformShort(plat)}</span>
                      </Button>
                    ))}
                  </div>
                )}
              </div>
            ) : localMasters.length === 0 ? (
              <div className="flex flex-wrap items-center justify-between gap-2.5 rounded-xl border border-dashed border-slate-200 dark:border-white/15 bg-white/60 dark:bg-white/[0.015] px-3.5 py-3 text-xs">
                <p className="text-muted-foreground leading-5">
                  导入一份本地 PDF / Word 母版后，即可一键对比平台在线简历与本地原版差异，生成 1 分钟同步清单。
                </p>
                {onImportLocalFile && (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={onImportLocalFile}
                    className="h-8 rounded-lg px-3 text-xs shrink-0"
                  >
                    <Upload className="mr-1.5 h-3.5 w-3.5" />
                    导入本地母版对比
                  </Button>
                )}
              </div>
            ) : (
              <>
                <div className="flex flex-wrap items-center gap-2 rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-white/[0.02] px-3 py-2.5 text-xs">
                  {onlineResumes.length > 1 ? (
                    <div className="inline-flex items-center gap-1.5 min-w-[160px] max-w-[230px]">
                      <PlatformBrandLogo
                        platform={effectiveOnline?.platformSyncSource || 'boss'}
                        className="h-4 w-4 rounded-[3px] shrink-0"
                      />
                      <select
                        aria-label="选择平台在线简历"
                        value={effectiveOnline?.id ?? ''}
                        onChange={(e) => {
                          clearCompare()
                          setSelectedOnlineId(Number(e.target.value) || null)
                        }}
                        className="h-8 min-w-0 flex-1 rounded-lg border border-teal-500/25 bg-teal-500/10 px-2 text-xs font-medium text-teal-800 dark:text-teal-200 focus:outline-none focus:ring-2 focus:ring-teal-500/40 privacy-mask-strong"
                      >
                        {onlineResumes.map((r, index) => (
                          <option key={r.id} value={r.id}>
                            {formatPlatformShort(r.platformSyncSource || 'boss')} · {privacyMode ? `在线简历 ${index + 1}` : r.title}
                          </option>
                        ))}
                      </select>
                    </div>
                  ) : (
                    <div className="inline-flex items-center gap-1.5 rounded-lg bg-teal-500/10 border border-teal-500/20 px-2.5 py-1 text-teal-800 dark:text-teal-200 font-medium max-w-full">
                      <PlatformBrandLogo
                        platform={effectiveOnline?.platformSyncSource || 'boss'}
                        className="h-3.5 w-3.5 rounded-[2px] shrink-0"
                      />
                      <span className="truncate max-w-[160px] privacy-mask-strong">
                        {effectiveOnline?.title}
                      </span>
                    </div>
                  )}

                  <span className="text-muted-foreground font-medium">对照</span>

                  <label htmlFor={localSelectId} className="sr-only">
                    选择本地母版简历
                  </label>
                  <select
                    id={localSelectId}
                    value={effectiveLocal?.id ?? ''}
                    onChange={(e) => {
                      clearCompare()
                      setSelectedLocalId(Number(e.target.value) || null)
                    }}
                    className="h-8 min-w-[160px] max-w-[260px] flex-1 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#111827] px-2.5 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-teal-500/40 privacy-mask-strong"
                  >
                    {localMasters.map((m, index) => (
                      <option key={m.id} value={m.id}>
                        {privacyMode ? `本地母版 ${index + 1}` : m.title}
                        {m.active ? '（默认）' : ''}
                      </option>
                    ))}
                  </select>

                  <Button
                    type="button"
                    size="sm"
                    disabled={comparing || !effectiveOnline || !effectiveLocal}
                    onClick={() => {
                      if (aiActive) {
                        confirmAiAction({
                          title: compareReport ? '确认重新发起 AI 简历一致性体检？' : '确认发起 AI 简历一致性体检？',
                          description: '将对比在线简历与本地母版（已先在本机脱敏），调用大模型生成差异清单与 1 分钟同步文案。',
                          confirmLabel: compareReport ? '确认重新体检' : '确认体检',
                          onConfirm: () => void handleRunCompare(true),
                        })
                      } else {
                        void handleRunCompare(false)
                      }
                    }}
                    className="h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-3 text-xs shrink-0 ml-auto"
                  >
                    {comparing ? (
                      <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                    ) : (
                      <GitCompareArrows className="mr-1.5 h-3.5 w-3.5" />
                    )}
                    {comparing
                      ? '正在体检比对...'
                      : compareReport
                      ? '重新体检'
                      : aiActive
                      ? '开始一致性体检（AI 增强）'
                      : '开始一致性体检（0-Key）'}
                  </Button>
                </div>

                {compareError && (
                  <div className="flex items-start gap-2 rounded-xl border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300">
                    <AlertCircle className="h-4 w-4 shrink-0 mt-0.5" />
                    <span>{compareError}</span>
                  </div>
                )}

                {compareReport && (
                  <div className="space-y-3 rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/85 dark:bg-white/[0.02] p-3.5">
                    {/* 总结栏 */}
                    <div className="flex flex-wrap items-start justify-between gap-2">
                      <div className="flex items-center gap-2 flex-wrap">
                        <span
                          className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-0.5 text-xs font-bold tabular-nums ${scorePillClass(
                            compareReport.consistencyScore
                          )}`}
                        >
                          一致性 {compareReport.consistencyScore} / 100
                        </span>
                        <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-[10.5px] font-medium text-muted-foreground">
                          {compareReport.mode === 'AI_ENHANCED'
                            ? `AI 深度清单${compareReport.modelUsed ? ` · ${compareReport.modelUsed}` : ''}`
                            : '0-Key 本地规则比对'}
                        </span>
                      </div>
                    </div>

                    <p className="text-xs leading-5 text-foreground/90 privacy-mask-strong">{compareReport.executiveSummary}</p>

                    {/* 基础资料差异（可能包含薪资区间，强制 privacy-mask） */}
                    {compareReport.profileMismatches.length > 0 && (
                      <div className="rounded-lg border border-amber-500/30 bg-amber-500/[0.08] px-3 py-2 space-y-1">
                        <div className="text-[11px] font-semibold text-amber-800 dark:text-amber-300">
                          基础资料与期望不一致
                        </div>
                        <ul className="space-y-0.5 text-[11.5px] text-amber-900/90 dark:text-amber-200/90 list-disc pl-4">
                          {compareReport.profileMismatches.map((msg, idx) => (
                            <li key={idx} className="privacy-mask">
                              {msg}
                            </li>
                          ))}
                        </ul>
                      </div>
                    )}

                    {/* 缺失核心技能标签 */}
                    {compareReport.missingCoreSkills.length > 0 && (
                      <div className="space-y-1.5">
                        <div className="text-[11px] font-semibold text-muted-foreground">
                          本地母版有、平台在线简历尚未体现的核心技能（{compareReport.missingCoreSkills.length} 项）
                        </div>
                        <div className="flex flex-wrap gap-1.5">
                          {compareReport.missingCoreSkills.map((skill) => (
                            <span
                              key={skill}
                              className="rounded-full border border-rose-500/25 bg-rose-500/[0.07] px-2.5 py-0.5 text-[11px] font-medium text-rose-700 dark:text-rose-300"
                            >
                              + {skill}
                            </span>
                          ))}
                        </div>
                      </div>
                    )}

                    {/* 1 分钟同步清单 */}
                    {compareReport.checklist.length > 0 && (
                      <div className="space-y-2">
                        <div className="text-[11px] font-semibold text-muted-foreground">
                          1 分钟同步更新清单（严格零编造，可一键复制粘贴回平台）
                        </div>
                        <div className="space-y-2">
                          {compareReport.checklist.map((item, idx) => {
                            const copyId = `cmp-${idx}`
                            return (
                              <div
                                key={idx}
                                className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.02] p-3 space-y-1.5"
                              >
                                <div className="flex flex-wrap items-center justify-between gap-1.5">
                                  <div className="flex items-center gap-1.5 min-w-0">
                                    <span
                                      className={`rounded-full border px-2 py-0.5 text-[10px] font-semibold shrink-0 ${severityBadgeClass(
                                        item.severity
                                      )}`}
                                    >
                                      {severityLabel(item.severity)}
                                    </span>
                                    <span className="text-xs font-semibold text-foreground truncate">
                                      {item.section}
                                    </span>
                                  </div>
                                  {item.suggestedCopy && (
                                    <Button
                                      type="button"
                                      size="sm"
                                      variant="outline"
                                      onClick={() => void handleCopy(copyId, item.suggestedCopy)}
                                      className="h-6.5 rounded-lg px-2 text-[11px]"
                                    >
                                      {copiedKey === copyId ? (
                                        <>
                                          <Check className="mr-1 h-3 w-3 text-emerald-600" />
                                          已复制
                                        </>
                                      ) : (
                                        <>
                                          <Copy className="mr-1 h-3 w-3" />
                                          复制文案
                                        </>
                                      )}
                                    </Button>
                                  )}
                                </div>
                                <p className="text-[11.5px] text-muted-foreground leading-5 privacy-mask-strong">{item.gap}</p>
                                {item.suggestedCopy && (
                                  <div className="rounded-lg border border-teal-500/20 bg-white dark:bg-[#0f1623] px-2.5 py-2 text-xs leading-5 text-foreground privacy-mask-strong">
                                    {item.suggestedCopy}
                                  </div>
                                )}
                              </div>
                            )
                          })}
                        </div>
                      </div>
                    )}
                  </div>
                )}
              </>
            )}
          </div>
        )}

        {/* ==================== Panel 2: HR 第一眼黄金区（150 字「个人优势」） ==================== */}
        {activeTab === 'advantage' && (
          <div className="space-y-3">
            <div className="flex flex-wrap items-center gap-2 rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-white/[0.02] px-3 py-2.5 text-xs">
              <label htmlFor={trackSelectId} className="text-muted-foreground font-medium whitespace-nowrap">
                面向方向
              </label>
              <select
                id={trackSelectId}
                value={selectedTrackId}
                onChange={(e) => {
                  clearAdvantage()
                  setSelectedTrackId(e.target.value)
                }}
                className="h-8 min-w-[160px] max-w-[260px] flex-1 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#111827] px-2.5 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-teal-500/40"
              >
                <option value="">自动按当前简历主方向</option>
                {tracks.map((t) => (
                  <option key={t.id} value={String(t.id)}>
                    {t.name}
                    {t.isDefault ? '（默认）' : ''}
                  </option>
                ))}
              </select>

              <Button
                type="button"
                size="sm"
                disabled={optimizing}
                onClick={() => {
                  if (aiActive) {
                    confirmAiAction({
                      title: advantageResult ? '确认重新生成 AI 个人优势？' : '确认生成 AI 个人优势？',
                      description: '将基于脱敏简历原文调用大模型，零编造生成两版 HR 首屏 150 字「个人优势」参考。',
                      confirmLabel: advantageResult ? '确认重新生成' : '确认生成',
                      onConfirm: () => void handleRunOptimizeAdvantage(true),
                    })
                  } else {
                    void handleRunOptimizeAdvantage(false)
                  }
                }}
                className="h-8 rounded-lg bg-teal-600 hover:bg-teal-700 text-white px-3 text-xs shrink-0 ml-auto"
              >
                {optimizing ? (
                  <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                ) : advantageResult ? (
                  <RefreshCw className="mr-1.5 h-3.5 w-3.5" />
                ) : (
                  <Sparkles className="mr-1.5 h-3.5 w-3.5" />
                )}
                {optimizing
                  ? '正在打磨 150 字黄金区...'
                  : advantageResult
                  ? '重新生成'
                  : aiActive
                  ? '诊断并生成个人优势（AI 双版本）'
                  : '诊断并生成个人优势（0-Key）'}
              </Button>
            </div>

            {!advantageResult && !advantageError && (
              <p className="text-[11.5px] text-muted-foreground leading-5 px-0.5">
                HR 刷简历列表时前 3 秒只看「个人优势」前 150 字。点击按钮将基于当前简历真实经历零编造做 4 项体检，并生成可直接粘贴回各招聘平台「个人优势 / 自我评价」的精炼版本。
              </p>
            )}

            {advantageError && (
              <div className="flex items-start gap-2 rounded-xl border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300">
                <AlertCircle className="h-4 w-4 shrink-0 mt-0.5" />
                <span>{advantageError}</span>
              </div>
            )}

            {advantageResult && (
              <div className="space-y-3 rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/85 dark:bg-white/[0.02] p-3.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2 flex-wrap text-xs">
                    <span className="font-semibold text-foreground">
                      4 项首屏速读体检
                      {advantageResult.targetTrackName ? ` · 面向「${advantageResult.targetTrackName}」` : ''}
                    </span>
                    <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-[10.5px] font-medium text-muted-foreground">
                      {advantageResult.mode === 'AI_POLISHED'
                        ? `AI 零编造双版本${advantageResult.modelUsed ? ` · ${advantageResult.modelUsed}` : ''}`
                        : '0-Key 本地精炼版'}
                    </span>
                  </div>
                  <span className="text-[11px] text-muted-foreground tabular-nums">
                    当前原文：{advantageResult.currentCharCount} 字
                  </span>
                </div>

                {/* 4 项体检结论 */}
                {advantageResult.diagnosticChecks.length > 0 && (
                  <div className="grid gap-1.5 sm:grid-cols-2">
                    {advantageResult.diagnosticChecks.map((chk, idx) => {
                      const ok = isPositiveDiagnostic(chk)
                      return (
                        <div
                          key={idx}
                          className={`flex items-start gap-1.5 rounded-lg border px-2.5 py-1.5 text-[11.5px] leading-5 ${
                            ok
                              ? 'border-emerald-500/25 bg-emerald-500/[0.06] text-emerald-900 dark:text-emerald-200'
                              : 'border-amber-500/25 bg-amber-500/[0.06] text-amber-900 dark:text-amber-200'
                          }`}
                        >
                          {ok ? (
                            <CheckCircle2 className="h-3.5 w-3.5 shrink-0 mt-0.5 text-emerald-600 dark:text-emerald-400" />
                          ) : (
                            <AlertCircle className="h-3.5 w-3.5 shrink-0 mt-0.5 text-amber-600 dark:text-amber-400" />
                          )}
                          <span className="privacy-mask-strong">{chk}</span>
                        </div>
                      )
                    })}
                  </div>
                )}

                {advantageResult.versions.length === 0 && (
                  <p className="text-xs text-muted-foreground">简历缺少可用于生成个人优势的资历、技能或成果信息。</p>
                )}

                {/* 改写版本卡片 */}
                <div
                  className={
                    advantageResult.versions.length > 1
                      ? 'grid gap-3 xl:grid-cols-2'
                      : 'space-y-3'
                  }
                >
                  {advantageResult.versions.map((ver, idx) => {
                    const copyId = `adv-${idx}`
                    const inSweetSpot = ver.charCount >= 110 && ver.charCount <= 190
                    return (
                      <div
                        key={idx}
                        className="flex flex-col justify-between gap-2.5 rounded-xl border border-teal-500/25 bg-slate-50/70 dark:bg-[#0f1623]/80 p-3"
                      >
                        <div className="space-y-2">
                          <div className="flex flex-wrap items-center justify-between gap-1.5">
                            <div className="flex items-center gap-1.5">
                              <span className="text-xs font-bold text-foreground">{ver.label}</span>
                              {ver.styleTag && (
                                <span className="rounded-full bg-teal-500/12 text-teal-800 dark:text-teal-300 px-2 py-0.5 text-[10.5px] font-medium">
                                  {ver.styleTag}
                                </span>
                              )}
                            </div>
                            <span
                              className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium tabular-nums ${
                                inSweetSpot
                                  ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                                  : 'bg-slate-200/70 dark:bg-white/10 text-muted-foreground'
                              }`}
                            >
                              {ver.charCount} 字
                            </span>
                          </div>

                          <p className="rounded-lg border border-slate-200/70 dark:border-white/10 bg-white dark:bg-[#141c2b] p-2.5 text-xs leading-6 text-foreground whitespace-pre-wrap privacy-mask-strong">
                            {ver.text}
                          </p>

                          {ver.highlights.length > 0 && (
                            <div className="flex flex-wrap gap-1.5">
                              {ver.highlights.map((hl, hIdx) => (
                                <span
                                  key={hIdx}
                                  className="rounded-md bg-slate-200/60 dark:bg-white/[0.06] px-2 py-0.5 text-[10.5px] text-muted-foreground"
                                >
                                  {hl}
                                </span>
                              ))}
                            </div>
                          )}
                        </div>

                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          onClick={() => void handleCopy(copyId, ver.text)}
                          className="h-8 w-full rounded-lg border-teal-500/35 text-teal-800 dark:text-teal-200 hover:bg-teal-500/10 text-xs font-medium"
                        >
                          {copiedKey === copyId ? (
                            <>
                              <Check className="mr-1.5 h-3.5 w-3.5 text-emerald-600" />
                              已复制，快去平台「个人优势」粘贴吧
                            </>
                          ) : (
                            <>
                              <Copy className="mr-1.5 h-3.5 w-3.5" />
                              一键复制，粘贴到平台「个人优势」
                            </>
                          )}
                        </Button>
                      </div>
                    )
                  })}
                </div>
              </div>
            )}
          </div>
        )}
      </CardContent>
      {aiConfirmDialog}
    </Card>
  )
}
