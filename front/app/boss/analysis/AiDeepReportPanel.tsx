"use client"

import { useEffect, useRef, useState } from "react"
import Link from "next/link"
import { Button } from "@/components/ui/button"
import { InfoTip, Tooltip } from "@/components/ui/tooltip"
import { API_BASE } from "@/lib/api"
import { openInControlledBrowser } from "@/lib/controlled-browser"
import { getPlatformDescriptor, type PlatformId } from "@/lib/platforms"
import { usePrivacy } from "@/app/components/PrivacyProvider"
import { useAiActionConfirm } from "@/app/components/useAiActionConfirm"
import Radar10DimChart from "./Radar10DimChart"
import CompanyResearchSection, { type SavedCompanyNotes } from "./CompanyResearchSection"
import ApplicationTrackerBar, { type ApplicationTracker } from "./ApplicationTrackerBar"
import { ScoreDiffBanner, type ScoreDiff } from "./JobIntelPanel"
import type { BossJob, DimensionScore, EvaluationSummary, UserPreferenceHint } from "./BossJobDetailDrawer"
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  Copy,
  ExternalLink,
  Eye,
  Globe,
  HelpCircle,
  Loader2,
  MessageSquareText,
  RefreshCw,
  RotateCcw,
  Send,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  ThumbsDown,
  ThumbsUp,
} from "lucide-react"

export type EvidenceItem = {
  dimension?: string
  title?: string
  url?: string | null
  snippet?: string
  publishedDate?: string
  sourceName?: string
  queryTopic?: string
  verified?: boolean
}

export type RedFlagItem = {
  severity?: "HIGH" | "MEDIUM" | "LOW" | string
  category?: string
  title?: string
  detail?: string
  sourceUrl?: string | null
  verified?: boolean
}

export type InterviewQuestionItem = {
  category?: string
  question: string
  purpose?: string
}

export type PlatformCompanyCard = {
  platform?: string | null
  sourceLabel?: string | null
  companyNumber?: string | null
  companyProfileUrl?: string | null
  communityUrl?: string | null
  reliableScore?: string | null
  creditSummary?: string | null
  creditTags?: string[]
  workScheduleSummary?: string | null
  locateTime?: string | null
  interviewInviteCount?: number | null
  businessStatus?: string | null
  businessType?: string | null
  establishedDate?: string | null
  registeredCapital?: string | null
  welfareTags?: string[]
  overallRating?: number | null
  reviewCount?: number | null
  dimensionRatings?: Record<string, number>
  interviewCount?: number | null
  interviewDifficulty?: number | null
  questionCount?: number | null
  salarySampleCount?: number | null
  reviewSamples?: string[]
  interviewSamples?: string[]
  salarySamples?: string[]
  fetchedAt?: string | null
}

export type CompanySnapshot = {
  companyName?: string
  legalEntityName?: string
  industry?: string
  cityHint?: string
  businessSummary?: string
  fundingAndScale?: string
  reputationSummary?: string
  webSearchEnabled?: boolean
  searchProvider?: string
  cacheVersion?: number | null
  fromCache?: boolean
  updatedAt?: string
  expiresAt?: string
  userNotes?: string | null
  userNotesUpdatedAt?: string | null
  platformCard?: PlatformCompanyCard | null
}

export type EntryAngle = {
  jdNeed?: string
  cvProof?: string
  pitchAngle?: string
}

export type MarketSalaryBenchmark = {
  scopeLabel?: string
  sampleCount?: number
  p25K?: number | null
  p50K?: number | null
  p75K?: number | null
  jobMedianK?: number | null
  percentileRank?: number | null
  summary?: string
}

export type PredictedQuestion = {
  category?: string
  question: string
  whyAsked?: string
  answerStrategy?: string
}

export type StarScript = {
  title: string
  targetCompetency?: string
  situation?: string
  task?: string
  action?: string
  resultGuide?: string
  avoidPitfall?: string
}

export type WeaknessDefense = {
  weakness: string
  likelyFollowUp?: string
  defenseScript?: string
}

export type InterviewPrepPack = {
  generatedAt?: string
  stale?: boolean
  modelUsed?: string
  promptVersion?: string
  openingPitch?: string
  predictedQuestions?: PredictedQuestion[]
  starScripts?: StarScript[]
  weaknessDefenses?: WeaknessDefense[]
  reverseQuestions?: InterviewQuestionItem[]
  salaryNegotiationScript?: string
  markdownBrief?: string
}

export type ResumeRewriteItem = {
  section?: string
  projectName?: string
  originalFocus?: string
  suggestedRewrite: string
  rationale?: string
}

export type ResumeKeywordAlignment = {
  keyword: string
  status?: "MATCHED" | "EMPHASIZE" | "GAP" | string
  actionHint?: string
}

export type ResumeTailorPack = {
  generatedAt?: string
  sourceAnalyzedAt?: string
  sourceScoringRevision?: number | null
  stale?: boolean
  modelUsed?: string
  promptVersion?: string
  sourceResumeId?: number | null
  sourceResumeTitle?: string
  sourceResumeUpdatedAt?: string | null
  sourceJobInputHash?: string | null
  explicitSourceResume?: boolean
  targetPositioning?: string
  tailoredSummary?: string
  priorityOrder?: string[]
  rewriteSuggestions?: ResumeRewriteItem[]
  keywordAlignments?: ResumeKeywordAlignment[]
  trimSuggestions?: string[]
  markdownExport?: string | null
  tailoredResumeMarkdown?: string | null
}

export type AiSignals = {
  actionVerdict?: "GO" | "VERIFY" | "BACKUP" | "SKIP" | string
  actionVerdictLabel?: string
  jobArchetype?: string
  executiveVerdict?: string
  preScreenScore?: number | null
  preScreenGrade?: string | null
  scoreDelta?: number | null
  scoreDeltaReason?: string
  marketBenchmark?: MarketSalaryBenchmark | null
  entryAngles?: EntryAngle[]
  gapMitigations?: string[]
  negotiationAnchor?: string
  vacancyDiagnosis?: string
  companyMatrixDiagnosis?: string
  skillGaps?: string[]
  highlights?: string[]
  evidences?: EvidenceItem[]
  webSearchEnabled?: boolean
  searchProvider?: string
  warnings?: string[]
}

export type AnalysisTask = {
  id: number
  platform?: string
  sourceRowId?: number
  trackId?: number | null
  jobKey?: string
  companyName?: string
  jobName?: string
  status: "QUEUED" | "COLLECTING" | "ANALYZING" | "DONE" | "FAILED" | "CANCELLED" | string
  priority?: number
  taskSource?: 'MANUAL' | 'AUTO' | 'LEGACY'
  forceRefreshCompany?: boolean
  errorMessage?: string | null
  retryCount?: number
  createdAt?: string
  startedAt?: string
  finishedAt?: string
}

export type QueueSummary = {
  queued: number
  running: number
  done: number
  failed: number
  cancelled: number
  activeTotal: number
}

export type AiDeepReport = {
  jobId?: number
  jobKey?: string
  companyName?: string
  jobName?: string
  evaluated: boolean
  summary?: EvaluationSummary | null
  preScreenSummary?: EvaluationSummary | null
  modelUsed?: string
  promptVersion?: string
  companyCacheVersion?: number | null
  latestCompanyCacheVersion?: number | null
  companyCacheStale?: boolean
  webSearchEnabled?: boolean
  searchProvider?: string
  signals?: AiSignals | null
  companySnapshot?: CompanySnapshot | null
  companyUserNotes?: string | null
  companyUserNotesUpdatedAt?: string | null
  pros?: string[]
  cons?: string[]
  redFlags?: RedFlagItem[]
  evidences?: EvidenceItem[]
  interviewQuestions?: InterviewQuestionItem[]
  interviewPrep?: InterviewPrepPack | null
  resumeTailor?: ResumeTailorPack | null
  tailoredGreeting?: string
  activeTask?: AnalysisTask | null
  tracker?: ApplicationTracker | null
  aiConfigured?: boolean
  searchConfigured?: boolean
  configuredSearchProvider?: string
  intelCount?: number
  hasUnappliedIntel?: boolean
  evaluationHistoryCount?: number
  latestScoreDiff?: ScoreDiff | null
}

function formatDateTime(s?: string) {
  if (!s) return "-"
  return s.replace("T", " ").slice(0, 16)
}

function gradeBadgeClass(grade?: string) {
  switch (grade) {
    case "S":
      return "bg-emerald-500 text-white"
    case "A":
      return "bg-blue-500 text-white"
    case "B":
      return "bg-cyan-500 text-white"
    case "C":
      return "bg-amber-500 text-white"
    case "D":
      return "bg-rose-500 text-white"
    default:
      return "bg-slate-400 text-white"
  }
}

function taskStatusLabel(status?: string) {
  switch (status) {
    case "QUEUED":
      return "排队等待中..."
    case "COLLECTING":
      return "正在收集公司背调与上下文..."
    case "ANALYZING":
      return "AI 正在深度评估 10 维与生成开场白..."
    case "DONE":
      return "已完成"
    case "FAILED":
      return "分析失败"
    case "CANCELLED":
      return "已取消"
    default:
      return status || "处理中"
  }
}

function providerLabel(provider?: string) {
  if (provider === "BOCHA") return "博查 Bocha"
  if (provider === "TAVILY") return "Tavily"
  if (provider === "LLM_NATIVE") return "模型原生联网"
  return "纯本地模式"
}

export function withSavedCompanyNotes(report: AiDeepReport, notes: SavedCompanyNotes): AiDeepReport {
  const stale = notes.staleReportsMarked > 0
  return {
    ...report,
    companyUserNotes: notes.userNotes,
    companyUserNotesUpdatedAt: notes.updatedAt,
    summary: stale && report.summary ? { ...report.summary, stale: true } : report.summary,
    interviewPrep: stale && report.interviewPrep ? { ...report.interviewPrep, stale: true } : report.interviewPrep,
    resumeTailor:
      stale && report.resumeTailor
        ? { ...report.resumeTailor, stale: true, markdownExport: null, tailoredResumeMarkdown: null }
        : report.resumeTailor,
  }
}

export default function AiDeepReportPanel({
  platform = "boss",
  job,
  trackId = null,
  prefHint,
  activeTask,
  refreshKey,
  deliveringId,
  onStartAnalysis,
  onDeliverWithGreeting,
  onReportNotice,
  onTrackerChanged,
  onCompanyNotesChanged,
}: {
  platform?: PlatformId
  job: BossJob
  trackId?: number | null
  prefHint: UserPreferenceHint
  activeTask?: AnalysisTask | null
  refreshKey: number
  deliveringId: number | null
  onStartAnalysis: (job: BossJob, forceRefreshCompany?: boolean) => void
  onDeliverWithGreeting?: (job: BossJob, customGreeting: string) => void
  onReportNotice?: (notice: { success: boolean; text: string }) => void
  onTrackerChanged?: (jobId: number, next: ApplicationTracker | null) => void
  onCompanyNotesChanged?: (jobId: number, notes: SavedCompanyNotes) => void
}) {
  const { privacyMode } = usePrivacy()
  const { confirmAiAction, aiConfirmDialog } = useAiActionConfirm()
  const [report, setReport] = useState<AiDeepReport | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)
  const [draftGreeting, setDraftGreeting] = useState("")
  const [copiedKey, setCopiedKey] = useState<string | null>(null)
  const [refreshingCompany, setRefreshingCompany] = useState(false)
  const [showSanitizedPreview, setShowSanitizedPreview] = useState(false)
  const [sanitizedPreview, setSanitizedPreview] = useState<{
    loading: boolean
    hasResume: boolean
    maskedCount: number
    sanitizedText: string
  } | null>(null)

  const reqSeqRef = useRef(0)

  const requestStartAnalysis = (title: string, description: string) => {
    confirmAiAction({
      title,
      description,
      note: "将调用已配置的外部大模型（若开启联网背调还会触发对应联网检索；简历与情报记录已先在本地脱敏）。",
      confirmLabel: "确认分析",
      onConfirm: () => onStartAnalysis(job, false),
    })
  }

  const isZhilianUrl = (url?: string | null) => {
    if (!url) return false
    try {
      const host = new URL(url).hostname.toLowerCase()
      return host === "zhaopin.com" || host.endsWith(".zhaopin.com")
    } catch {
      return false
    }
  }

  const requestRefreshCompanyCache = () => {
    if (!report?.searchConfigured && platform === "zhilian") {
      // 0-Key 智联公司主页与职Q公开名片抓取不调用外部大模型或付费搜索，直接执行
      void handleRefreshCompanyCache()
      return
    }
    confirmAiAction({
      title: "确认刷新公司联网背调？",
      description: `将重新联网检索「${job.companyName || "该公司"}」公开信息${platform === "zhilian" ? "与智联公司/职Q名片" : ""}并更新 14 天缓存，不会级联重跑该公司其他岗位。`,
      note: "按当前设置使用外部搜索服务或大模型联网查询企业公开信息。",
      confirmLabel: "确认刷新",
      onConfirm: () => void handleRefreshCompanyCache(),
    })
  }

  const loadReport = async (background = false) => {
    const seq = ++reqSeqRef.current
    try {
      if (!background) setLoading(true)
      setError(null)
      const trackQs = trackId != null && trackId > 0 ? `?trackId=${trackId}` : ""
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${job.id}/ai-report${trackQs}`, { cache: "no-store" })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const payload = await res.json()
      if (seq !== reqSeqRef.current) return
      const rep: AiDeepReport = payload?.report ?? { evaluated: false }
      setReport(rep)
      setDraftGreeting((draft) => draft === (report?.tailoredGreeting ?? "") ? rep.tailoredGreeting ?? "" : draft)
    } catch (e) {
      if (seq === reqSeqRef.current && (!background || !report)) {
        setError(e instanceof Error ? e.message : "加载 AI 深度报告失败")
      }
    } finally {
      if (seq === reqSeqRef.current) {
        setLoading(false)
      }
    }
  }

  useEffect(() => {
    void loadReport()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [platform, job.id, trackId, refreshKey])

  const loadSanitizedPreview = async () => {
    const nextOpen = !showSanitizedPreview
    setShowSanitizedPreview(nextOpen)
    if (!nextOpen || sanitizedPreview) return
    setSanitizedPreview({ loading: true, hasResume: false, maskedCount: 0, sanitizedText: "" })
    try {
      const res = await fetch(`${API_BASE}/api/scoring/resume/sanitized-preview${trackId != null ? "?trackId=" + trackId : ""}`)
      const data = await res.json()
      setSanitizedPreview({
        loading: false,
        hasResume: Boolean(data.hasResume),
        maskedCount: Number(data.maskedCount || 0),
        sanitizedText: String(data.sanitizedText || ""),
      })
    } catch {
      setSanitizedPreview({ loading: false, hasResume: false, maskedCount: 0, sanitizedText: "加载脱敏预览失败" })
    }
  }

  const copyText = async (key: string, text: string) => {
    if (!text) return
    try {
      await navigator.clipboard.writeText(text)
    } catch {
      const ta = document.createElement("textarea")
      ta.value = text
      document.body.appendChild(ta)
      ta.select()
      document.execCommand("copy")
      document.body.removeChild(ta)
    }
    setCopiedKey(key)
    setTimeout(() => setCopiedKey(null), 1600)
  }

  const handleRefreshCompanyCache = async () => {
    if (!job.companyName || refreshingCompany) return
    try {
      setRefreshingCompany(true)
      const res = await fetch(`${API_BASE}/api/scoring/company-research/refresh`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          companyName: job.companyName,
          industry: job.industry || "",
          cityHint: job.location || "",
          platform,
          jobId: String(job.id),
          jobKey: report?.jobKey || "",
          jobUrl: job.jobUrl || "",
        }),
      })
      const data = await res.json().catch(() => ({}))
      onReportNotice?.({
        success: Boolean(data.success),
        text: data.message || (data.success ? "公司背调缓存已刷新" : "刷新公司背调失败"),
      })
      if (data.success) {
        await loadReport()
      }
    } catch {
      onReportNotice?.({ success: false, text: "刷新公司背调失败，请检查后端连接" })
    } finally {
      setRefreshingCompany(false)
    }
  }

  const effectiveTask = activeTask || report?.activeTask || null
  const isRunning =
    effectiveTask &&
    (effectiveTask.status === "QUEUED" || effectiveTask.status === "COLLECTING" || effectiveTask.status === "ANALYZING")
  const isDelivered = job.deliveryStatus === "已投递"
  const isClosed = Boolean(job.platformClosed) || job.observationStatus === "CLOSED_CONFIRMED"

  if (loading && !report) {
    return (
      <div className="py-12 flex flex-col items-center justify-center gap-2 text-xs text-muted-foreground">
        <Loader2 className="h-5 w-5 animate-spin text-violet-500" />
        <span>加载 AI 深度报告中...</span>
      </div>
    )
  }

  if (error) {
    return (
      <div className="rounded-xl border border-rose-500/30 bg-rose-500/8 p-4 text-xs text-rose-700 dark:text-rose-300 flex items-center justify-between gap-2">
        <span>加载报告失败：{error}</span>
        <Button size="sm" variant="outline" onClick={() => loadReport()} className="h-7 text-xs">
          重试
        </Button>
      </div>
    )
  }

  return (
    <div className="space-y-4">
      {/* 活动分析任务实时进度横幅 */}
      {isRunning && (
        <div className="rounded-xl border border-violet-500/40 bg-violet-500/10 px-3.5 py-2.5 text-xs text-violet-900 dark:text-violet-200 flex items-center justify-between gap-2">
          <div className="flex items-center gap-2 min-w-0">
            <Loader2 className="h-4 w-4 animate-spin text-violet-600 dark:text-violet-400 shrink-0" />
            <div className="min-w-0">
              <div className="font-semibold">{taskStatusLabel(effectiveTask.status)}</div>
              <div className="text-[11px] opacity-80">完成后抽屉将自动刷新报告，无需手动轮询</div>
            </div>
          </div>
          <span className="rounded-full bg-violet-600/15 px-2 py-0.5 text-[10.5px] font-medium shrink-0">
            任务 #{effectiveTask.id}
          </span>
        </div>
      )}

      {/* 投后求职漏斗追踪条（无论是否已跑 AI 研判均可直接记录阶段、面试轮次与复盘笔记） */}
      {report && (
        <ApplicationTrackerBar
          key={`${platform}:${job.id}`}
          platform={platform}
          compact
          jobId={job.id}
          tracker={report.tracker !== undefined ? report.tracker : job.tracker}
          delivered={isDelivered}
          hasInterviewPrep={Boolean(report.interviewPrep)}
          onChanged={(jobId, next, message) => {
            setReport((prev) => (prev && (prev.jobId == null || prev.jobId === jobId) ? { ...prev, tracker: next } : prev))
            void loadReport(true)
            onTrackerChanged?.(jobId, next)
            onReportNotice?.({ success: true, text: message })
          }}
        />
      )}

      {/* 未生成 AI 深度报告时的引导态 */}
      {!report?.evaluated ? (
        <div className="rounded-2xl border border-dashed border-violet-400/50 bg-gradient-to-br from-violet-500/[0.06] to-indigo-500/[0.04] p-5 space-y-4">
          <div className="flex items-start gap-3">
            <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl bg-violet-600 text-white shadow-sm">
              <Sparkles className="h-4 w-4" />
            </div>
            <div className="space-y-1">
              <h3 className="text-sm font-bold text-foreground">AI 深度岗位评估与定制开场白</h3>
              <p className="text-xs text-muted-foreground leading-5">
                融合「脱敏简历 + 完整 JD + P2B 空置与复扫异动史 + 同社在招矩阵 + 联网背调」，产出 10 维深度打分、风险红旗、面试反问清单和可直接发送的定制开场白。
              </p>
            </div>
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-2 gap-2 text-[11.5px]">
            <div className="rounded-lg bg-white/80 dark:bg-white/5 border border-slate-200/75 dark:border-white/10 p-2.5 flex items-center gap-2">
              <ShieldCheck className="h-4 w-4 text-emerald-500 shrink-0" />
              <div>
                <div className="font-medium text-foreground">大模型状态</div>
                <div className="text-muted-foreground">
                  {report?.aiConfigured ? (
                    "已配置，可直接运行"
                  ) : (
                    <Link href="/env-config" className="text-blue-600 dark:text-blue-400 underline">
                      未配置 API Key，去环境配置 →
                    </Link>
                  )}
                </div>
              </div>
            </div>
            <div className="rounded-lg bg-white/80 dark:bg-white/5 border border-slate-200/75 dark:border-white/10 p-2.5 flex items-center gap-2">
              <Globe className="h-4 w-4 text-sky-500 shrink-0" />
              <div>
                <div className="font-medium text-foreground">联网背调引擎</div>
                <div className="text-muted-foreground">
                  {report?.searchConfigured ? (
                    `已开启 ${providerLabel(report.configuredSearchProvider)}（14天缓存）`
                  ) : (
                    <span>
                      0-Key 本地模式（
                      <Link href="/env-config" className="text-blue-600 dark:text-blue-400 underline">
                        可开启模型原生联网
                      </Link>
                      ）
                    </span>
                  )}
                </div>
              </div>
            </div>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
            <button
              type="button"
              onClick={loadSanitizedPreview}
              className="inline-flex items-center gap-1 text-xs text-muted-foreground hover:text-foreground underline-offset-2 hover:underline"
            >
              <Eye className="h-3.5 w-3.5" />
              {showSanitizedPreview ? "收起脱敏简历预览" : "核对外发脱敏简历预览"}
            </button>

            <div className="flex flex-wrap items-center gap-2">
              {platform === "zhilian" && job.companyName && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={refreshingCompany || Boolean(isRunning)}
                  onClick={requestRefreshCompanyCache}
                  className="h-8 px-3 text-xs bg-white/85 dark:bg-blacksection"
                >
                  <RefreshCw className={`mr-1.5 h-3.5 w-3.5 ${refreshingCompany ? "animate-spin" : ""}`} />
                  {report?.searchConfigured
                    ? (report?.companySnapshot?.platformCard ? "刷新背调与名片" : "拉取背调与智联名片")
                    : (report?.companySnapshot?.platformCard ? "刷新智联名片" : "拉取智联名片与面经")}
                </Button>
              )}
              <Button
                type="button"
                size="sm"
                disabled={Boolean(isRunning) || !report?.aiConfigured}
                onClick={() =>
                  requestStartAnalysis(
                    "确认发起 AI 深度分析？",
                    `即将对「${job.jobName || "当前岗位"}」执行 AI 深度评估，产出 10 维打分、风险红旗与定制开场白。`
                  )
                }
                className="h-8 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
              >
                <Sparkles className="mr-1.5 h-3.5 w-3.5" />
                {isRunning ? "分析队列运行中..." : "立即开始 AI 深度分析"}
              </Button>
            </div>
          </div>

          {showSanitizedPreview && sanitizedPreview && (
            <div className="rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection p-3 text-xs space-y-1.5">
              <div className="flex items-center justify-between text-[11px] text-muted-foreground">
                <span>发往大模型的真实简历文本（已自动剥离手机号/座机/邮箱/身份证）</span>
                <span className="font-medium text-emerald-600 dark:text-emerald-400">
                  已脱敏 {sanitizedPreview.maskedCount} 处
                </span>
              </div>
              {sanitizedPreview.loading ? (
                <div className="text-muted-foreground py-2">加载中...</div>
              ) : (
                <div className="max-h-36 overflow-y-auto whitespace-pre-wrap text-[11.5px] leading-5 text-foreground/85 bg-slate-50 dark:bg-white/5 rounded-lg p-2.5">
                  {privacyMode
                    ? "隐私演示模式已开启，已隐藏外发简历正文预览（关闭侧边栏左下角「隐私保护」后可核对原文）。"
                    : sanitizedPreview.hasResume
                    ? sanitizedPreview.sanitizedText
                    : "你暂未在「求职意向」填写个人简历正文，AI 将结合你的目标岗位与核心技能评估。"}
                </div>
              )}
            </div>
          )}

          {(report?.companySnapshot || report?.companyUserNotes) && (
            <CompanyResearchSection
              compact
              platform={platform}
              companyName={job.companyName || report?.companyName}
              industry={job.industry}
              location={job.location}
              snapshot={report?.companySnapshot}
              evidences={report?.evidences || []}
              userNotes={report?.companyUserNotes}
              userNotesUpdatedAt={report?.companyUserNotesUpdatedAt}
              onNotesSaved={(notes) => {
                setReport((prev) => prev ? withSavedCompanyNotes(prev, notes) : prev)
                void loadReport(true)
                onCompanyNotesChanged?.(job.id, notes)
                onReportNotice?.({ success: true, text: notes.message })
              }}
            />
          )}
        </div>
      ) : (
        <>
          {/* 1. 顶部双轨分对比卡 + 刷新/重评动作 */}
          <div className="rounded-xl border border-primary/25 bg-primary/[0.04] p-3.5 space-y-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex items-center gap-2.5">
                <span
                  className={`inline-flex h-8 min-w-8 items-center justify-center rounded-lg px-2 text-sm font-bold shadow-sm ${gradeBadgeClass(
                    report.summary?.grade
                  )}`}
                >
                  {report.summary?.grade || "-"}
                </span>
                <div>
                  <div className="flex items-baseline gap-2">
                    <span className="text-xl font-bold tabular-nums text-violet-700 dark:text-violet-300">
                      AI {report.summary?.totalScore != null ? report.summary.totalScore.toFixed(1) : "-"}
                    </span>
                    <span className="text-xs text-muted-foreground tabular-nums">
                      vs 规则初筛 {job.preScreen?.totalScore != null ? job.preScreen.totalScore.toFixed(1) : "-"}
                    </span>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground mt-0.5">
                    {report.summary?.quadrantLabel && (
                      <span className="font-medium text-foreground/85">{report.summary.quadrantLabel}</span>
                    )}
                    <span>·</span>
                    <span
                      className={`inline-flex items-center gap-0.5 rounded px-1.5 py-0.2 font-medium ${
                        report.webSearchEnabled
                          ? "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300"
                          : "bg-slate-200/80 dark:bg-white/10 text-slate-700 dark:text-slate-300"
                      }`}
                    >
                      <Globe className="h-3 w-3" />
                      {report.webSearchEnabled
                        ? `已联网(${providerLabel(report.searchProvider)})${report.companySnapshot?.platformCard ? " + 智联名片" : ""}`
                        : report.companySnapshot?.platformCard
                        ? "本地评估 + 智联名片"
                        : "0-Key 本地评估"}
                    </span>
                    {report.modelUsed && <span className="truncate max-w-[160px]">· {report.modelUsed}</span>}
                    {report.summary?.analyzedAt && <span>· {formatDateTime(report.summary.analyzedAt)}</span>}
                  </div>
                </div>
              </div>

              <div className="flex flex-wrap items-center gap-1.5">
                {(report.searchConfigured || platform === "zhilian") && job.companyName && (
                  <Tooltip
                    content={
                      !report.searchConfigured && platform === "zhilian"
                        ? "免登录抓取智联公司主页（靠谱分/作息/工商）与职Q口碑面经，更新 14 天背调缓存"
                        : "仅刷新该公司联网背调缓存并标记旧报告待重评，绝不级联重跑全公司岗位"
                    }
                  >
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={refreshingCompany || Boolean(isRunning)}
                      onClick={requestRefreshCompanyCache}
                      className="h-7 px-2.5 text-[11px] bg-white/80 dark:bg-blacksection"
                    >
                      <RefreshCw className={`mr-1 h-3 w-3 ${refreshingCompany ? "animate-spin" : ""}`} />
                      {!report.searchConfigured && platform === "zhilian" ? "刷新智联名片" : "刷新公司背调"}
                    </Button>
                  </Tooltip>
                )}
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={Boolean(isRunning)}
                  onClick={() =>
                    requestStartAnalysis(
                      "确认重新执行 AI 深度分析？",
                      `即将基于最新简历、偏好与背调重新评估「${job.jobName || "当前岗位"}」。`
                    )
                  }
                  className="h-7 px-2.5 text-[11px] border-violet-500/40 text-violet-700 dark:text-violet-300 hover:bg-violet-500/10"
                >
                  <Sparkles className="mr-1 h-3 w-3" />
                  重新分析
                </Button>
              </div>
            </div>

            <div className="grid grid-cols-4 gap-2 text-center text-xs">
              <div className="rounded-lg bg-white/75 dark:bg-blacksection/60 py-1.5 px-2">
                <div className="text-[10.5px] text-muted-foreground">主观匹配</div>
                <div className="font-bold tabular-nums">
                  {report.summary?.subjectiveScore != null ? report.summary.subjectiveScore.toFixed(1) : "-"}
                </div>
              </div>
              <div className="rounded-lg bg-white/75 dark:bg-blacksection/60 py-1.5 px-2">
                <div className="text-[10.5px] text-muted-foreground">客观基本面</div>
                <div className="font-bold tabular-nums">
                  {report.summary?.objectiveScore != null ? report.summary.objectiveScore.toFixed(1) : "-"}
                </div>
              </div>
              <div className="rounded-lg bg-white/75 dark:bg-blacksection/60 py-1.5 px-2">
                <div className="text-[10.5px] text-muted-foreground">风险扣分</div>
                <div className="font-bold text-rose-500 tabular-nums">
                  {report.summary?.riskPenalty ? `-${report.summary.riskPenalty.toFixed(1)}` : "0"}
                </div>
              </div>
              <div className="rounded-lg bg-white/75 dark:bg-blacksection/60 py-1.5 px-2">
                <div className="text-[10.5px] text-muted-foreground">维度覆盖</div>
                <div className="font-bold tabular-nums">
                  {report.summary?.scoredCount ?? 0}/{report.summary?.totalDimensionCount ?? 10}
                </div>
              </div>
            </div>

            {(report.summary?.stale || report.companyCacheStale) && (
              <div className="rounded-lg border border-amber-500/35 bg-amber-500/12 px-3 py-1.5 text-[11.5px] text-amber-800 dark:text-amber-200 flex items-center justify-between gap-2">
                <span>
                  {report.companyCacheStale
                    ? report.latestCompanyCacheVersion != null
                      ? `该公司联网背调已更新至 v${report.latestCompanyCacheVersion}（当前报告基于 v${report.companyCacheVersion ?? 0}），可按需重评`
                      : "当前报告使用旧版公司背调口径，可点击「重新分析」"
                    : "求职意向、简历或公司人工备注已更新，当前报告可点击「重新分析」同步最新画像"}
                </span>
                <button
                  type="button"
                  disabled={Boolean(isRunning)}
                  onClick={() =>
                    requestStartAnalysis(
                      "确认立即重评该岗位？",
                      `将按最新偏好与公司背调口径重新生成「${job.jobName || "当前岗位"}」的 AI 深度报告。`
                    )
                  }
                  className="font-semibold underline shrink-0"
                >
                  立即重评
                </button>
              </div>
            )}

            {report.latestScoreDiff && <ScoreDiffBanner diff={report.latestScoreDiff} compact />}

            {report.hasUnappliedIntel && (
              <div className="rounded-lg border border-primary/30 bg-primary/[0.08] px-3 py-1.5 text-[11.5px] text-foreground flex items-center justify-between gap-2">
                <span>一手情报有变更（当前 {report.intelCount ?? 0} 条），可按当前记录重新研判</span>
                <button
                  type="button"
                  disabled={Boolean(isRunning)}
                  onClick={() =>
                    requestStartAnalysis(
                      "确认结合新情报增量重评？",
                      `将结合你录入的 ${report.intelCount ?? 0} 条一手情报重新研判「${job.jobName || "当前岗位"}」并生成分数变化对比。`
                    )
                  }
                  className="font-semibold text-primary underline shrink-0"
                >
                  增量重评
                </button>
              </div>
            )}

            {(report.interviewPrep || report.resumeTailor) && (
              <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
                {report.interviewPrep && (
                  <span className="rounded-md bg-violet-500/15 text-violet-700 dark:text-violet-300 px-2 py-0.5 font-semibold">
                    ✓ 已生成面试攻略与 STAR 腹稿
                  </span>
                )}
                {report.resumeTailor && (
                  <Tooltip content="点击前往「简历中心」查看与精修该岗位的 AI 简历优化方案">
                    <Link
                      href={`/resumes?tab=tailor&platform=${encodeURIComponent(platform)}&jobId=${job.id}${trackId != null && trackId > 0 ? `&trackId=${trackId}` : ""}`}
                      className="rounded-md bg-teal-500/15 hover:bg-teal-500/25 text-teal-700 dark:text-teal-300 px-2 py-0.5 font-semibold transition-colors"
                    >
                      ✓ 已生成一岗一策 AI 简历优化方案
                    </Link>
                  </Tooltip>
                )}
              </div>
            )}

            {/* 参谋行动结论 + 一句话原型 + 顾问总评 */}
            {(report.signals?.executiveVerdict || report.signals?.actionVerdictLabel) && (
              <div className="rounded-lg border border-violet-500/20 bg-white/85 dark:bg-blacksection/70 px-3 py-2 text-xs space-y-1">
                <div className="flex flex-wrap items-center justify-between gap-1.5">
                  <span className="font-bold text-violet-800 dark:text-violet-300">
                    参谋结论：{report.signals?.actionVerdictLabel || "已研判"}
                  </span>
                  {report.signals?.jobArchetype && (
                    <span className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.2 text-[10.5px] text-muted-foreground">
                      {report.signals.jobArchetype}
                    </span>
                  )}
                </div>
                {report.signals?.executiveVerdict && (
                  <p className="text-[11.5px] leading-5 text-foreground/90">{report.signals.executiveVerdict}</p>
                )}
              </div>
            )}

            {/* 10 维主客观深度雷达图（叠加规则初筛轮廓） */}
            {report.summary?.dimensions && (
              <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/90 dark:bg-blacksection/75 p-2.5">
                <Radar10DimChart
                  title="10 维主客观深度雷达"
                  aiDimensions={report.summary.dimensions}
                  preScreenDimensions={report.preScreenSummary?.dimensions ?? job.preScreen?.dimensions}
                  size={238}
                />
              </div>
            )}
          </div>

          {/* 2. 定制开场白（Boss 直发；智联等直接申请平台作为投递/沟通话术参考） */}
          {(() => {
            const pDesc = getPlatformDescriptor(platform)
            const isChatPlatform = pDesc.deliveryMode === "CHAT_GREETING"
            return (
              <div className="rounded-xl border border-teal-500/35 bg-teal-500/[0.05] p-3.5 space-y-2.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="text-xs font-semibold text-foreground flex items-center gap-1.5">
                    <MessageSquareText className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                    <span>{isChatPlatform ? "AI 定制打招呼开场白" : "AI 沟通与投递话术参考"}</span>
                    <InfoTip
                      maxWidth={320}
                      content={
                        isChatPlatform
                          ? "可直接编辑后发送；发送时将直接使用上方文本，跳过运行时二次 AI 生成（列表默认「一键打招呼」逻辑保持不变）。"
                          : pDesc.deliveryMode === "EXTERNAL_LINK_ONLY" || !pDesc.supportsSingleDeliver
                          ? `${pDesc.displayName}当前仅支持前往原页查看或投递，上方话术供复制用于联系招聘方或自我介绍。`
                          : `${pDesc.displayName}为直接投递简历模式，上方话术供复制用于投后沟通或自我介绍，点击下方按钮将弹出投递确认框且不会自动发送该文本。`
                      }
                    />
                  </div>
                  <div className="flex items-center gap-2 text-[11px]">
                    <span className="text-muted-foreground tabular-nums">{draftGreeting.trim().length} 字</span>
                    {report.tailoredGreeting && draftGreeting !== report.tailoredGreeting && (
                      <button
                        type="button"
                        onClick={() => setDraftGreeting(report.tailoredGreeting || "")}
                        className="inline-flex items-center gap-0.5 text-muted-foreground hover:text-foreground"
                      >
                        <RotateCcw className="h-3 w-3" /> 恢复原稿
                      </button>
                    )}
                    <button
                      type="button"
                      onClick={() => copyText("greeting", draftGreeting)}
                      disabled={!draftGreeting.trim()}
                      className="inline-flex items-center gap-0.5 font-medium text-teal-700 dark:text-teal-300 hover:underline"
                    >
                      {copiedKey === "greeting" ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                      {copiedKey === "greeting" ? "已复制" : "复制"}
                    </button>
                  </div>
                </div>
                <textarea
                  value={draftGreeting}
                  onChange={(e) => setDraftGreeting(e.target.value)}
                  rows={4}
                  placeholder={isChatPlatform ? "编辑要发给 HR 的个性化开场白..." : "AI 生成的沟通/自我介绍话术，可按需编辑后复制使用..."}
                  className="w-full rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-3 py-2 text-xs leading-6 text-foreground focus:outline-none focus:ring-2 focus:ring-teal-500/40 resize-y privacy-mask-strong"
                />
                {onDeliverWithGreeting && (
                  <div className="flex justify-end">
                    <Button
                      type="button"
                      size="sm"
                      disabled={deliveringId != null || isDelivered || isClosed || (isChatPlatform && !draftGreeting.trim())}
                      onClick={() => onDeliverWithGreeting(job, isChatPlatform ? draftGreeting.trim() : "")}
                      className="h-8 px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground shrink-0"
                    >
                      <Send className="mr-1.5 h-3.5 w-3.5" />
                      {deliveringId === job.id
                        ? `${pDesc.deliverActionLabel}中...`
                        : isDelivered
                        ? `✓ ${isChatPlatform ? "已打招呼" : pDesc.deliverDoneLabel}`
                        : isChatPlatform
                        ? "用此开场白打招呼"
                        : pDesc.supportsSingleDeliver
                        ? `一键${pDesc.deliverActionLabel}`
                        : pDesc.externalLinkFallbackLabel}
                    </Button>
                  </div>
                )}
              </div>
            )
          })()}

          {/* 3. 风险红旗（含 URL 溯源状态） */}
          {report.redFlags && report.redFlags.length > 0 && (
            <div className="rounded-xl border border-rose-500/30 bg-rose-500/[0.05] p-3.5 space-y-2">
              <div className="text-xs font-semibold text-rose-700 dark:text-rose-300 flex items-center gap-1.5">
                <ShieldAlert className="h-3.5 w-3.5" /> 风险预警与排雷 ({report.redFlags.length})
              </div>
              <div className="space-y-2">
                {report.redFlags.map((rf, idx) => (
                  <div
                    key={idx}
                    className="rounded-lg border border-rose-500/20 bg-white/85 dark:bg-blacksection/80 px-3 py-2 text-xs space-y-1"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-1.5">
                      <div className="flex items-center gap-1.5">
                        <span
                          className={`rounded px-1.5 py-0.2 text-[10px] font-bold ${
                            rf.severity === "HIGH"
                              ? "bg-rose-600 text-white"
                              : rf.severity === "MEDIUM"
                              ? "bg-amber-500 text-white"
                              : "bg-slate-400 text-white"
                          }`}
                        >
                          {rf.severity || "MEDIUM"}
                        </span>
                        {rf.category && (
                          <span className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.2 text-[10px] text-muted-foreground">
                            {rf.category}
                          </span>
                        )}
                        <span className="font-semibold text-foreground">{rf.title}</span>
                      </div>
                      {rf.sourceUrl ? (
                        isZhilianUrl(rf.sourceUrl) ? (
                          <button
                            type="button"
                            onClick={() => void openInControlledBrowser(rf.sourceUrl!, "zhilian")}
                            className="inline-flex items-center gap-0.5 text-[11px] font-medium text-blue-600 dark:text-blue-400 hover:underline shrink-0"
                          >
                            核对来源 <ExternalLink className="h-3 w-3" />
                          </button>
                        ) : (
                          <a
                            href={rf.sourceUrl}
                            target="_blank"
                            rel="noopener noreferrer"
                            className="inline-flex items-center gap-0.5 text-[11px] font-medium text-blue-600 dark:text-blue-400 hover:underline shrink-0"
                          >
                            核对来源 <ExternalLink className="h-3 w-3" />
                          </a>
                        )
                      ) : (
                        <span className="text-[10.5px] text-muted-foreground">待核实</span>
                      )}
                    </div>
                    {rf.detail && <div className="text-[11.5px] text-muted-foreground leading-5">{rf.detail}</div>}
                  </div>
                ))}
              </div>
            </div>
          )}

          {/* 4. 优缺点对比 */}
          {((report.pros && report.pros.length > 0) || (report.cons && report.cons.length > 0)) && (
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 text-xs">
              <div className="rounded-xl border border-emerald-500/25 bg-emerald-500/[0.04] p-3 space-y-1.5">
                <div className="font-semibold text-emerald-700 dark:text-emerald-300 flex items-center gap-1.5">
                  <ThumbsUp className="h-3.5 w-3.5" /> 核心优势
                </div>
                <ul className="space-y-1 text-[11.5px] text-foreground/90 leading-5">
                  {(report.pros || []).map((p, i) => (
                    <li key={i} className="flex items-start gap-1.5">
                      <CheckCircle2 className="h-3.5 w-3.5 text-emerald-500 shrink-0 mt-0.5" />
                      <span>{p}</span>
                    </li>
                  ))}
                </ul>
              </div>
              <div className="rounded-xl border border-amber-500/25 bg-amber-500/[0.04] p-3 space-y-1.5">
                <div className="font-semibold text-amber-800 dark:text-amber-300 flex items-center gap-1.5">
                  <ThumbsDown className="h-3.5 w-3.5" /> 顾虑与短板
                </div>
                <ul className="space-y-1 text-[11.5px] text-foreground/90 leading-5">
                  {(report.cons || []).map((c, i) => (
                    <li key={i} className="flex items-start gap-1.5">
                      <AlertTriangle className="h-3.5 w-3.5 text-amber-500 shrink-0 mt-0.5" />
                      <span>{c}</span>
                    </li>
                  ))}
                </ul>
              </div>
            </div>
          )}

          {/* 5. 空置真实性、同社矩阵与技能差距诊断 */}
          {report.signals && (
            <div className="rounded-xl border border-slate-200/85 dark:border-white/10 p-3.5 space-y-2.5 text-xs">
              <div className="font-semibold text-foreground">空置真实性与同社矩阵诊断</div>
              {report.signals.vacancyDiagnosis && (
                <div className="rounded-lg bg-slate-50 dark:bg-white/5 p-2.5 text-[11.5px] leading-5 text-foreground/90">
                  <span className="font-semibold text-foreground">空置/活跃研判：</span>
                  {report.signals.vacancyDiagnosis}
                </div>
              )}
              {report.signals.companyMatrixDiagnosis && (
                <div className="rounded-lg bg-slate-50 dark:bg-white/5 p-2.5 text-[11.5px] leading-5 text-foreground/90">
                  <span className="font-semibold text-foreground">同社矩阵研判：</span>
                  {report.signals.companyMatrixDiagnosis}
                </div>
              )}
              {report.signals.skillGaps && report.signals.skillGaps.length > 0 && (
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-[11px] text-muted-foreground">需重点准备/补齐：</span>
                  {report.signals.skillGaps.map((g, i) => (
                    <span
                      key={i}
                      className="rounded-md bg-amber-500/12 text-amber-800 dark:text-amber-300 px-2 py-0.5 text-[11px]"
                    >
                      {g}
                    </span>
                  ))}
                </div>
              )}
            </div>
          )}

          {/* 6. 公司背调快照、公开查证来源、一键核查外链与人工背调备注 */}
          {(report.companySnapshot || job.companyName) && (
            <CompanyResearchSection
              compact
              platform={platform}
              companyName={job.companyName || report.companyName}
              industry={job.industry}
              location={job.location}
              snapshot={report.companySnapshot}
              evidences={report.evidences || []}
              userNotes={report.companyUserNotes}
              userNotesUpdatedAt={report.companyUserNotesUpdatedAt}
              onNotesSaved={(notes) => {
                setReport((prev) => prev ? withSavedCompanyNotes(prev, notes) : prev)
                void loadReport(true)
                onCompanyNotesChanged?.(job.id, notes)
                onReportNotice?.({ success: true, text: notes.message })
              }}
            />
          )}

          {/* 7. 面试反问清单（一键复制） */}
          {report.interviewQuestions && report.interviewQuestions.length > 0 && (
            <div className="rounded-xl border border-slate-200/85 dark:border-white/10 p-3.5 space-y-2.5 text-xs">
              <div className="flex items-center justify-between gap-2">
                <span className="font-semibold text-foreground flex items-center gap-1.5">
                  <HelpCircle className="h-3.5 w-3.5 text-blue-500" /> 面试反问核实清单
                </span>
                <button
                  type="button"
                  onClick={() =>
                    copyText(
                      "questions",
                      (report.interviewQuestions || [])
                        .map((q, i) => `${i + 1}. [${q.category || "核实"}] ${q.question}${q.purpose ? `（目的：${q.purpose}）` : ""}`)
                        .join("\n")
                    )
                  }
                  className="inline-flex items-center gap-1 text-[11px] font-medium text-blue-600 dark:text-blue-400 hover:underline"
                >
                  {copiedKey === "questions" ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                  {copiedKey === "questions" ? "已复制全部" : "复制全部反问"}
                </button>
              </div>
              <div className="space-y-2">
                {report.interviewQuestions.map((q, idx) => (
                  <div key={idx} className="rounded-lg bg-slate-50 dark:bg-white/5 px-3 py-2 space-y-0.5">
                    <div className="flex items-center gap-1.5">
                      <span className="rounded bg-blue-500/12 text-blue-700 dark:text-blue-300 px-1.5 py-0.2 text-[10px] font-medium">
                        {q.category || "核实"}
                      </span>
                      <span className="font-medium text-foreground">{q.question}</span>
                    </div>
                    {q.purpose && <div className="text-[11px] text-muted-foreground">核实意图：{q.purpose}</div>}
                  </div>
                ))}
              </div>
            </div>
          )}

          {/* 8. AI 10 维深度评分明细 */}
          {report.summary?.dimensions && (
            <div className="space-y-2">
              <div className="text-xs font-semibold text-foreground">AI 10 维深度评分拆解</div>
              {Object.values(report.summary.dimensions).map((d: DimensionScore) => {
                const weight = prefHint.dimensionWeights[d.key]
                const isScored = d.status === "SCORED" && d.score != null
                const scoreVal = isScored ? d.score! : 0
                const barColor = !isScored
                  ? "bg-slate-300"
                  : scoreVal >= 80
                  ? "bg-emerald-500"
                  : scoreVal >= 60
                  ? "bg-violet-500"
                  : "bg-amber-500"
                return (
                  <div
                    key={d.key}
                    className="rounded-xl border border-slate-200/85 dark:border-white/10 p-2.5 space-y-1"
                  >
                    <div className="flex items-center justify-between gap-2 text-xs">
                      <div className="flex items-center gap-1.5 min-w-0">
                        <span className="font-semibold text-foreground">{d.label}</span>
                        <span className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.2 text-[10px] text-muted-foreground">
                          {d.axis === "SUBJECTIVE" ? "主观" : "客观"}
                        </span>
                        {weight != null && (
                          <span className="rounded bg-amber-500/12 text-amber-700 dark:text-amber-300 px-1.5 py-0.2 text-[10px] tabular-nums">
                            {weight}★
                          </span>
                        )}
                        {isScored && d.confidence && (
                          <span className="text-[10px] text-muted-foreground">置信:{d.confidence}</span>
                        )}
                      </div>
                      <span
                        className={`font-bold tabular-nums shrink-0 ${
                          !isScored
                            ? "text-muted-foreground font-normal"
                            : scoreVal >= 80
                            ? "text-emerald-600 dark:text-emerald-400"
                            : scoreVal < 55
                            ? "text-amber-600 dark:text-amber-400"
                            : "text-foreground"
                        }`}
                      >
                        {isScored ? `${scoreVal.toFixed(0)} 分` : "待查证"}
                      </span>
                    </div>
                    {isScored && (
                      <div className="h-1.5 w-full rounded-full bg-slate-100 dark:bg-white/10 overflow-hidden">
                        <div className={`h-full rounded-full ${barColor}`} style={{ width: `${Math.min(100, Math.max(4, scoreVal))}%` }} />
                      </div>
                    )}
                    <div className="text-[11.5px] text-muted-foreground leading-5">{d.reason || "-"}</div>
                  </div>
                )
              })}
            </div>
          )}
        </>
      )}
      {aiConfirmDialog}
    </div>
  )
}
