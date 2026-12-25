"use client"

import { useEffect, useRef, useState } from "react"
import { Award, Building2, ChevronDown, ChevronUp, ExternalLink, Loader2, MessageSquareQuote, PencilLine, Save, ShieldCheck, Trash2 } from "lucide-react"
import { InfoTip, Tooltip } from "@/components/ui/tooltip"
import { ConfirmDialog } from "@/components/ui/confirm-dialog"
import { API_BASE } from "@/lib/api"
import {
  getResearchCheckBrowserMode,
  handleControlledResearchLinkClick,
  openInControlledBrowser,
  RESEARCH_CHECK_BROWSER_MODE_EVENT,
  setResearchCheckBrowserMode,
  type ResearchCheckBrowserMode,
} from "@/lib/controlled-browser"
import type { CompanySnapshot, EvidenceItem } from "./AiDeepReportPanel"

function isZhilianDomain(url?: string | null): boolean {
  if (!url) return false
  try {
    const host = new URL(url).hostname.toLowerCase()
    return host === "zhaopin.com" || host.endsWith(".zhaopin.com")
  } catch {
    return false
  }
}

function extractBrandCore(companyName: string): string {
  const trimmed = companyName.trim()
  const cleaned = trimmed.replace(/(?:有限责任公司|股份有限公司|集团有限公司|有限公司|集团)$/, "").trim()
  return cleaned.length >= 2 ? cleaned : trimmed
}

function topicMeta(topic?: string | null): { label: string; cls: string } {
  switch ((topic || "").toUpperCase()) {
    case "PLATFORM_CARD":
      return { label: "智联名片", cls: "bg-cyan-500/15 text-cyan-800 dark:text-cyan-300" }
    case "INTERVIEW_EXPERIENCE":
      return { label: "职Q面经", cls: "bg-teal-500/15 text-teal-800 dark:text-teal-300" }
    case "COMMUNITY":
    case "RISK_REPUTATION":
      return { label: "社区口碑", cls: "bg-amber-500/15 text-amber-800 dark:text-amber-300" }
    case "COMPANY_PROFILE":
      return { label: "工商与融资", cls: "bg-indigo-500/15 text-indigo-700 dark:text-indigo-300" }
    case "INDUSTRY_OUTLOOK":
      return { label: "行业趋势", cls: "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300" }
    default:
      return { label: "公开来源", cls: "bg-sky-500/15 text-sky-700 dark:text-sky-300" }
  }
}

function buildQuickCheckLinks(companyName: string) {
  const q = encodeURIComponent(extractBrandCore(companyName))
  const qRisk = encodeURIComponent(`${extractBrandCore(companyName)} 避雷 评价`)
  return [
    { label: "知乎", href: `https://www.zhihu.com/search?type=content&q=${qRisk}` },
    { label: "小红书", href: `https://www.xiaohongshu.com/search_result?keyword=${qRisk}` },
    { label: "脉脉", href: `https://maimai.cn/web/search_center?type=feed&query=${q}` },
    { label: "企查查", href: `https://www.qcc.com/web/search?key=${q}` },
  ]
}

function formatShortTime(ts?: string | null) {
  if (!ts) return ""
  return ts.replace("T", " ").slice(0, 16)
}

export type SavedCompanyNotes = {
  userNotes: string
  updatedAt: string | null
  staleReportsMarked: number
  message: string
}

export default function CompanyResearchSection({
  platform,
  companyName,
  industry,
  location,
  snapshot,
  evidences = [],
  userNotes,
  userNotesUpdatedAt,
  compact = false,
  onNotesSaved,
}: {
  platform?: string | null
  companyName?: string | null
  industry?: string | null
  location?: string | null
  snapshot?: CompanySnapshot | null
  evidences?: EvidenceItem[]
  userNotes?: string | null
  userNotesUpdatedAt?: string | null
  compact?: boolean
  onNotesSaved?: (payload: SavedCompanyNotes) => void
}) {
  const effectiveCompany = (companyName || snapshot?.companyName || "").trim()
  const effectiveNotes = ((userNotes !== undefined ? userNotes : snapshot?.userNotes) ?? "").trim()
  const effectiveNotesAt = userNotesUpdatedAt !== undefined ? userNotesUpdatedAt : snapshot?.userNotesUpdatedAt
  const scopeKey = JSON.stringify([effectiveCompany, industry ?? "", location ?? ""])

  const [editing, setEditing] = useState(false)
  const [draft, setDraft] = useState(effectiveNotes)
  const [saving, setSaving] = useState(false)
  const [confirmClearOpen, setConfirmClearOpen] = useState(false)
  const [errorText, setErrorText] = useState<string | null>(null)
  const [samplesExpanded, setSamplesExpanded] = useState(false)
  const [checkBrowserMode, setCheckBrowserMode] = useState<ResearchCheckBrowserMode>("controlled")
  const [quickCheckHint, setQuickCheckHint] = useState<string | null>(null)
  const quickCheckHintTimerRef = useRef<number | null>(null)
  const activeScopeRef = useRef(scopeKey)
  activeScopeRef.current = scopeKey
  const editingRef = useRef(editing)
  editingRef.current = editing
  const previousNotesRef = useRef(effectiveNotes)

  useEffect(() => {
    setCheckBrowserMode(getResearchCheckBrowserMode())
    const handleModeSync = (ev: Event) => {
      const detail = (ev as CustomEvent<ResearchCheckBrowserMode>).detail
      setCheckBrowserMode(detail === "system" ? "system" : getResearchCheckBrowserMode())
    }
    window.addEventListener(RESEARCH_CHECK_BROWSER_MODE_EVENT, handleModeSync)
    return () => {
      window.removeEventListener(RESEARCH_CHECK_BROWSER_MODE_EVENT, handleModeSync)
      if (quickCheckHintTimerRef.current != null) {
        window.clearTimeout(quickCheckHintTimerRef.current)
      }
    }
  }, [])

  const showQuickCheckHint = (text: string) => {
    setQuickCheckHint(text)
    if (quickCheckHintTimerRef.current != null) {
      window.clearTimeout(quickCheckHintTimerRef.current)
    }
    quickCheckHintTimerRef.current = window.setTimeout(() => {
      quickCheckHintTimerRef.current = null
      setQuickCheckHint(null)
    }, 20000)
  }

  const handleToggleCheckBrowserMode = (mode: ResearchCheckBrowserMode) => {
    setCheckBrowserMode(mode)
    setResearchCheckBrowserMode(mode)
  }

  const handleQuickCheckClick = (
    event: React.MouseEvent<HTMLAnchorElement>,
    lnk: { label: string; href: string }
  ) => {
    const brandCore = extractBrandCore(effectiveCompany)
    const willUseControlled =
      checkBrowserMode === "controlled" &&
      !event.ctrlKey &&
      !event.metaKey &&
      !event.shiftKey &&
      !event.altKey &&
      event.button === 0
    if (willUseControlled && lnk.label === "小红书" && brandCore) {
      if (typeof navigator !== "undefined" && navigator.clipboard?.writeText) {
        void navigator.clipboard
          .writeText(brandCore)
          .then(() => {
            showQuickCheckHint(
              `已复制「${brandCore}」：若小红书未登录跳转首页，扫码后直接粘贴搜索即可（也可右侧切「系统浏览器」复用日常登录态）`
            )
          })
          .catch(() => {
            showQuickCheckHint(
              `若小红书未登录跳转首页，登录后搜索「${brandCore}」即可（也可右侧切「系统浏览器」复用日常登录态）`
            )
          })
      } else {
        showQuickCheckHint(
          `若小红书未登录跳转首页，登录后搜索「${brandCore}」即可（也可右侧切「系统浏览器」复用日常登录态）`
        )
      }
    }
    handleControlledResearchLinkClick(event, lnk.href, lnk.label, false, checkBrowserMode)
  }

  useEffect(() => {
    setDraft(effectiveNotes)
    setEditing(false)
    setSaving(false)
    setErrorText(null)
    setSamplesExpanded(false)
    setQuickCheckHint(null)
    if (quickCheckHintTimerRef.current != null) {
      window.clearTimeout(quickCheckHintTimerRef.current)
      quickCheckHintTimerRef.current = null
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [scopeKey])

  useEffect(() => {
    const previous = previousNotesRef.current
    previousNotesRef.current = effectiveNotes
    setDraft((current) => !editingRef.current || current.trim() === previous ? effectiveNotes : current)
  }, [effectiveNotes])

  if (!effectiveCompany && !snapshot) return null

  const verifiedEvidences = evidences.filter((ev) => ev.url && ev.verified)
  const quickLinks = effectiveCompany ? buildQuickCheckLinks(effectiveCompany) : []

  const handleSaveNotes = async (nextNotes: string) => {
    if (!effectiveCompany || saving) return
    const targetScope = scopeKey
    try {
      setSaving(true)
      setErrorText(null)
      const res = await fetch(`${API_BASE}/api/scoring/company-research/notes`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          companyName: effectiveCompany,
          industry: industry ?? "",
          cityHint: location ?? "",
          userNotes: nextNotes,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (activeScopeRef.current !== targetScope) return
      if (!res.ok || !data.success) {
        setErrorText(data.message || "保存人工背调备注失败")
        return
      }
      const savedText = typeof data.userNotes === "string" ? data.userNotes : nextNotes.trim()
      setDraft(savedText)
      setEditing(false)
      onNotesSaved?.({
        userNotes: savedText,
        updatedAt: data.updatedAt ?? null,
        staleReportsMarked: Number(data.staleReportsMarked ?? 0),
        message: data.message || "已保存人工背调备注",
      })
    } catch {
      if (activeScopeRef.current === targetScope) {
        setErrorText("保存人工背调备注失败，请检查后端连接")
      }
    } finally {
      if (activeScopeRef.current === targetScope) {
        setSaving(false)
      }
    }
  }

  return (
    <div
      className={
        compact
          ? "rounded-xl border border-slate-200/85 dark:border-white/10 p-3.5 space-y-2.5 text-xs"
          : "rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.03] p-3 space-y-2 text-xs"
      }
    >
      {/* 标题与缓存版本 */}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="font-semibold text-foreground flex items-center gap-1.5">
          {compact && <Building2 className="h-3.5 w-3.5 text-indigo-500 shrink-0" />}
          <span>{compact ? "公司背调快照" : "公司背调摘要"}</span>
          {snapshot?.legalEntityName && (
            <span className="font-normal text-muted-foreground">（{snapshot.legalEntityName}）</span>
          )}
        </span>
        {snapshot?.cacheVersion != null && snapshot.cacheVersion > 0 && (
          <span className="text-[10.5px] text-muted-foreground tabular-nums">
            缓存 v{snapshot.cacheVersion}
            {compact && snapshot.expiresAt ? ` · 有效期至 ${snapshot.expiresAt.slice(0, 10)}` : ""}
          </span>
        )}
      </div>

      {/* 背调正文摘要 */}
      {snapshot && (
        <div className="space-y-1 text-[11.5px] leading-5 text-foreground/85">
          {snapshot.businessSummary && (
            <p>
              {compact && <strong className="text-foreground">主营与定位：</strong>}
              {snapshot.businessSummary}
            </p>
          )}
          {compact && snapshot.fundingAndScale && (
            <p>
              <strong className="text-foreground">资金与规模：</strong>
              {snapshot.fundingAndScale}
            </p>
          )}
          {snapshot.reputationSummary && (
            <p className={compact ? "" : "text-muted-foreground"}>
              {compact && <strong className="text-foreground">舆情与风评：</strong>}
              {snapshot.reputationSummary}
            </p>
          )}
        </div>
      )}

      {/* 平台公开企业名片与面试口碑（智联公司主页 + 职Q职场社区） */}
      {snapshot?.platformCard && (() => {
        const card = snapshot.platformCard
        const dimEntries = Object.entries(card.dimensionRatings || {})
        const interviewSamples = card.interviewSamples || []
        const reviewSamples = card.reviewSamples || []
        const salarySamples = card.salarySamples || []
        const hasExcerpts = interviewSamples.length > 0 || reviewSamples.length > 0 || salarySamples.length > 0
        return (
          <div className="rounded-lg border border-cyan-500/25 bg-cyan-500/[0.045] px-2.5 py-2 space-y-2">
            <div className="flex flex-wrap items-center justify-between gap-1.5">
              <span className="inline-flex items-center gap-1.5 text-[11px] font-semibold text-cyan-900 dark:text-cyan-200">
                <ShieldCheck className="h-3.5 w-3.5 text-cyan-600 dark:text-cyan-400 shrink-0" />
                <span>{card.sourceLabel || "智联公司主页与职Q职场名片"}</span>
                <InfoTip content="免登录直采智联公司主页与职Q公开企业名片（靠谱分、作息、工商状态、员工点评与真实面经），不触碰账号会话，结果同步参与 AI 深度评估与面试攻略生成。" />
              </span>
              <div className="flex flex-wrap items-center gap-1.5 text-[10.5px]">
                {card.companyProfileUrl && (
                  <button
                    type="button"
                    onClick={() => void openInControlledBrowser(card.companyProfileUrl!, "zhilian")}
                    className="inline-flex items-center gap-0.5 text-cyan-700 dark:text-cyan-300 hover:underline font-medium"
                  >
                    智联公司页 <ExternalLink className="h-2.5 w-2.5" />
                  </button>
                )}
                {card.communityUrl && (
                  <button
                    type="button"
                    onClick={() => void openInControlledBrowser(card.communityUrl!, "zhilian")}
                    className="inline-flex items-center gap-0.5 text-teal-700 dark:text-teal-300 hover:underline font-medium"
                  >
                    职Q点评与面经 <ExternalLink className="h-2.5 w-2.5" />
                  </button>
                )}
              </div>
            </div>

            <div className="flex flex-wrap gap-1.5 text-[10.5px]">
              {card.reliableScore && (
                <span className="inline-flex items-center gap-1 rounded-md bg-white/90 dark:bg-white/[0.07] border border-cyan-500/25 px-2 py-0.5 font-semibold text-cyan-800 dark:text-cyan-200">
                  <Award className="h-3 w-3 text-amber-500 shrink-0" />
                  靠谱分 {card.reliableScore}
                </span>
              )}
              {card.overallRating != null && (
                <span className="inline-flex items-center gap-1 rounded-md bg-white/90 dark:bg-white/[0.07] border border-slate-200/80 dark:border-white/10 px-2 py-0.5 font-medium text-foreground">
                  职Q评分 {card.overallRating.toFixed(1)}
                  {card.reviewCount ? `（${card.reviewCount}评）` : ""}
                </span>
              )}
              {card.interviewCount != null && card.interviewCount > 0 && (
                <span className="inline-flex items-center gap-1 rounded-md bg-white/90 dark:bg-white/[0.07] border border-slate-200/80 dark:border-white/10 px-2 py-0.5 font-medium text-foreground">
                  面经 {card.interviewCount} 条
                  {card.interviewDifficulty != null ? ` · 难度 ${card.interviewDifficulty.toFixed(1)}` : ""}
                </span>
              )}
              {card.workScheduleSummary && (
                <span className="inline-flex items-center rounded-md bg-emerald-500/10 text-emerald-800 dark:text-emerald-300 px-2 py-0.5 font-medium">
                  {card.workScheduleSummary}
                </span>
              )}
              {card.businessStatus && (
                <span className="inline-flex items-center rounded-md bg-slate-200/70 dark:bg-white/10 text-foreground/85 px-2 py-0.5">
                  {card.businessStatus}
                  {card.establishedDate ? ` · ${card.establishedDate.slice(0, 4)}成立` : ""}
                  {card.registeredCapital ? ` · ${card.registeredCapital}` : ""}
                </span>
              )}
              {card.locateTime && (
                <span className="inline-flex items-center rounded-md bg-slate-100 dark:bg-white/5 text-muted-foreground px-2 py-0.5">
                  {card.locateTime}
                </span>
              )}
            </div>

            {(card.creditSummary || (card.creditTags && card.creditTags.length > 0)) && (
              <div className="flex flex-wrap items-center gap-1 text-[10px]">
                {card.creditSummary && (
                  <span className="rounded bg-indigo-500/12 text-indigo-700 dark:text-indigo-300 px-1.5 py-0.5 font-medium">
                    {card.creditSummary}
                  </span>
                )}
                {(card.creditTags || []).slice(0, 5).map((tag, i) => (
                  <span key={i} className="rounded bg-white/80 dark:bg-white/5 border border-slate-200/75 dark:border-white/10 px-1.5 py-0.5 text-muted-foreground">
                    {tag}
                  </span>
                ))}
              </div>
            )}

            {dimEntries.length > 0 && (
              <div className="flex flex-wrap gap-1.5 text-[10.5px]">
                {dimEntries.map(([label, pct]) => (
                  <span
                    key={label}
                    className="inline-flex items-center gap-1 rounded bg-white/85 dark:bg-white/[0.06] px-1.5 py-0.5 text-muted-foreground"
                  >
                    <span>{label}</span>
                    <strong className={`tabular-nums ${pct >= 80 ? "text-emerald-700 dark:text-emerald-300" : pct < 65 ? "text-amber-700 dark:text-amber-300" : "text-foreground"}`}>
                      {pct}%
                    </strong>
                  </span>
                ))}
              </div>
            )}

            {hasExcerpts && (
              <div className="space-y-1.5 pt-1 border-t border-cyan-500/15">
                <button
                  type="button"
                  onClick={() => setSamplesExpanded((v) => !v)}
                  className="inline-flex items-center gap-1 text-[11px] font-medium text-cyan-800 dark:text-cyan-300 hover:underline"
                >
                  <MessageSquareQuote className="h-3 w-3" />
                  <span>
                    {samplesExpanded ? "收起公开面经与点评样本" : `查看公开面经与点评样本（面经 ${interviewSamples.length} / 点评 ${reviewSamples.length}）`}
                  </span>
                  {samplesExpanded ? <ChevronUp className="h-3 w-3" /> : <ChevronDown className="h-3 w-3" />}
                </button>
                {samplesExpanded && (
                  <div className="space-y-2 text-[11px] leading-5">
                    {interviewSamples.length > 0 && (
                      <div className="space-y-1">
                        <div className="font-semibold text-foreground/85">近期真实面试经验</div>
                        <ul className="space-y-1">
                          {interviewSamples.map((item, idx) => (
                            <li key={idx} className="rounded-md bg-white/85 dark:bg-white/[0.05] px-2 py-1 text-foreground/85">
                              {item}
                            </li>
                          ))}
                        </ul>
                      </div>
                    )}
                    {reviewSamples.length > 0 && (
                      <div className="space-y-1">
                        <div className="font-semibold text-foreground/85">员工匿名点评摘录</div>
                        <ul className="space-y-1">
                          {reviewSamples.map((item, idx) => (
                            <li key={idx} className="rounded-md bg-white/85 dark:bg-white/[0.05] px-2 py-1 text-foreground/85">
                              {item}
                            </li>
                          ))}
                        </ul>
                      </div>
                    )}
                    {salarySamples.length > 0 && (
                      <div className="text-[10.5px] text-muted-foreground">
                        员工分享薪资参考：{salarySamples.join(" · ")}
                      </div>
                    )}
                    <div className="text-[10px] text-muted-foreground">
                      注：以上为智联/职Q公开匿名样本（仅作参考，请结合岗位部门与面试沟通核实）。
                    </div>
                  </div>
                )}
              </div>
            )}
          </div>
        )
      })()}

      {/* 已验证公开来源链接（按社区口碑 / 工商融资 / 行业趋势打标） */}
      {verifiedEvidences.length > 0 && (
        <div className="pt-1.5 border-t border-slate-200/60 dark:border-white/10 space-y-1.5">
          {compact && (
            <div className="text-[11px] font-semibold text-muted-foreground flex items-center gap-1.5">
              <span>公开查证来源</span>
              <InfoTip content="仅保留经服务端白名单校验的真实网页来源，防止模型编造链接。" />
            </div>
          )}
          {compact ? (
            <div className="space-y-1.5">
              {verifiedEvidences.map((ev, idx) => {
                const tag = topicMeta(ev.queryTopic)
                const zhilianLink = isZhilianDomain(ev.url)
                return (
                  <div
                    key={idx}
                    className="rounded-lg bg-slate-50/90 dark:bg-white/5 px-2.5 py-2 text-[11.5px] space-y-0.5"
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div className="flex flex-wrap items-center gap-1.5 min-w-0">
                        <span className={`rounded px-1.5 py-0.2 text-[10px] font-medium shrink-0 ${tag.cls}`}>
                          {tag.label}
                        </span>
                        {zhilianLink ? (
                          <button
                            type="button"
                            onClick={() => void openInControlledBrowser(ev.url!, "zhilian")}
                            className="font-medium text-blue-600 dark:text-blue-400 hover:underline inline-flex items-center gap-1 break-all text-left"
                          >
                            {ev.title || ev.url}
                            <ExternalLink className="h-3 w-3 shrink-0" />
                          </button>
                        ) : (
                          <a
                            href={ev.url!}
                            target="_blank"
                            rel="noopener noreferrer"
                            className="font-medium text-blue-600 dark:text-blue-400 hover:underline inline-flex items-center gap-1 break-all"
                          >
                            {ev.title || ev.url}
                            <ExternalLink className="h-3 w-3 shrink-0" />
                          </a>
                        )}
                      </div>
                      {ev.publishedDate && (
                        <span className="text-[10.5px] text-muted-foreground tabular-nums shrink-0">
                          {ev.publishedDate}
                        </span>
                      )}
                    </div>
                    {ev.snippet && <div className="text-muted-foreground leading-5 line-clamp-2">{ev.snippet}</div>}
                  </div>
                )
              })}
            </div>
          ) : (
            <div className="flex flex-wrap gap-1.5">
              {verifiedEvidences.slice(0, 6).map((ev, i) => {
                const tag = topicMeta(ev.queryTopic)
                const zhilianLink = isZhilianDomain(ev.url)
                return (
                  <Tooltip
                    key={i}
                    maxWidth={340}
                    content={
                      <div className="space-y-1">
                        <div className="font-semibold text-white">
                          [{tag.label}] {ev.title || ev.sourceName || ev.url}
                        </div>
                        {ev.publishedDate && <div className="text-[10.5px] text-slate-400">{ev.publishedDate}</div>}
                        {ev.snippet && <div className="text-[11px] text-slate-200 line-clamp-3">{ev.snippet}</div>}
                      </div>
                    }
                  >
                    {zhilianLink ? (
                      <button
                        type="button"
                        onClick={() => void openInControlledBrowser(ev.url!, "zhilian")}
                        className="inline-flex items-center gap-1 rounded-md border border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] px-2 py-0.5 text-[10.5px] font-medium text-blue-700 dark:text-blue-300 hover:underline max-w-full"
                      >
                        <span className={`rounded px-1 py-0 text-[9.5px] font-medium shrink-0 ${tag.cls}`}>
                          {tag.label}
                        </span>
                        <span className="truncate max-w-[220px]">{ev.title || ev.sourceName || ev.url}</span>
                        <ExternalLink className="h-2.5 w-2.5 shrink-0" />
                      </button>
                    ) : (
                      <a
                        href={ev.url!}
                        target="_blank"
                        rel="noopener noreferrer"
                        className="inline-flex items-center gap-1 rounded-md border border-slate-200/80 dark:border-white/10 bg-white dark:bg-[#171d29] px-2 py-0.5 text-[10.5px] font-medium text-blue-700 dark:text-blue-300 hover:underline max-w-full"
                      >
                        <span className={`rounded px-1 py-0 text-[9.5px] font-medium shrink-0 ${tag.cls}`}>
                          {tag.label}
                        </span>
                        <span className="truncate max-w-[220px]">{ev.title || ev.sourceName || ev.url}</span>
                        <ExternalLink className="h-2.5 w-2.5 shrink-0" />
                      </a>
                    )}
                  </Tooltip>
                )
              })}
            </div>
          )}
        </div>
      )}

      {/* 快捷外链核查条（直达封闭社区 / 工商公开搜索，默认收口至择栖内置窗口并支持一键切系统浏览器） */}
      {quickLinks.length > 0 && (
        <div className="pt-1.5 border-t border-slate-200/60 dark:border-white/10 space-y-1.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-1.5 text-[10.5px] text-muted-foreground">
              <span className="inline-flex items-center gap-1">
                <span>一键核查：</span>
                <InfoTip content="默认在择栖内置专用窗口以只读方式打开（登录一次可自动记住，避免在日常浏览器留下求职搜索记录）；若想直接复用日常浏览器的知乎/小红书/脉脉/企查查登录态，可点右侧切到「系统浏览器」。" />
              </span>
              {quickLinks.map((lnk) => (
                <a
                  key={lnk.label}
                  href={lnk.href}
                  target="_blank"
                  rel="noopener noreferrer"
                  onClick={(e) => handleQuickCheckClick(e, lnk)}
                  className="inline-flex items-center gap-0.5 rounded-md border border-slate-200/80 dark:border-white/10 bg-white/90 dark:bg-white/[0.04] px-1.5 py-0.5 text-[10.5px] font-medium text-foreground/85 hover:border-violet-400/60 hover:text-violet-700 dark:hover:text-violet-300 transition-colors"
                >
                  {lnk.label}
                  <ExternalLink className="h-2.5 w-2.5 opacity-70" />
                </a>
              ))}
              <div
                role="group"
                aria-label="一键核查打开方式"
                className="inline-flex items-center rounded-md border border-slate-200/85 dark:border-white/12 bg-slate-100/80 dark:bg-white/[0.04] p-0.5 text-[10px]"
              >
                <button
                  type="button"
                  aria-pressed={checkBrowserMode === "controlled"}
                  onClick={() => handleToggleCheckBrowserMode("controlled")}
                  title="在择栖内置专用窗口打开（独立档案，扫码登录一次可长期记住）"
                  className={`rounded px-1.5 py-0.5 transition-colors cursor-pointer ${
                    checkBrowserMode === "controlled"
                      ? "bg-white dark:bg-[#171d29] text-foreground font-medium shadow-xs"
                      : "text-muted-foreground hover:text-foreground"
                  }`}
                >
                  内置窗口
                </button>
                <button
                  type="button"
                  aria-pressed={checkBrowserMode === "system"}
                  onClick={() => handleToggleCheckBrowserMode("system")}
                  title="改用系统默认浏览器打开，直接复用日常已登录的小红书 / 脉脉 / 知乎 / 企查查账号"
                  className={`rounded px-1.5 py-0.5 transition-colors cursor-pointer ${
                    checkBrowserMode === "system"
                      ? "bg-white dark:bg-[#171d29] text-foreground font-medium shadow-xs"
                      : "text-muted-foreground hover:text-foreground"
                  }`}
                >
                  系统浏览器
                </button>
              </div>
            </div>
            {!editing && (
              <button
                type="button"
                onClick={() => setEditing(true)}
                className="inline-flex items-center gap-1 text-[11px] font-medium text-violet-700 dark:text-violet-300 hover:underline shrink-0"
              >
                <PencilLine className="h-3 w-3" />
                {effectiveNotes ? "编辑人工备注" : "补充人工背调"}
              </button>
            )}
          </div>
          {quickCheckHint && (
            <div
              role="status"
              className="flex items-start justify-between gap-2 rounded-md border border-violet-400/35 bg-violet-500/[0.08] px-2.5 py-1.5 text-[10.5px] leading-4 text-violet-900 dark:text-violet-200"
            >
              <span>{quickCheckHint}</span>
              <button
                type="button"
                onClick={() => {
                  if (quickCheckHintTimerRef.current != null) {
                    window.clearTimeout(quickCheckHintTimerRef.current)
                    quickCheckHintTimerRef.current = null
                  }
                  setQuickCheckHint(null)
                }}
                aria-label="关闭复制提示"
                className="shrink-0 rounded px-1 text-violet-700/80 hover:bg-violet-500/15 hover:text-violet-900 dark:text-violet-300 cursor-pointer"
              >
                ×
              </button>
            </div>
          )}
        </div>
      )}

      {/* 人工背调备注展示 / 编辑区（高可信度一手信息，刷新缓存绝不覆盖） */}
      {!editing && effectiveNotes && (
        <div className="rounded-lg border border-violet-500/25 bg-violet-500/[0.06] px-2.5 py-2 space-y-1">
          <div className="flex items-center justify-between gap-2 text-[10.5px]">
            <span className="inline-flex items-center gap-1 font-semibold text-violet-800 dark:text-violet-300">
              <span>人工核实备注</span>
              <InfoTip content="一手人工核实信息优先级最高，刷新联网缓存不会覆盖；下次重评与生成面试攻略时自动参考。" />
            </span>
            {effectiveNotesAt && (
              <span className="text-muted-foreground tabular-nums">{formatShortTime(effectiveNotesAt)}</span>
            )}
          </div>
          <p className="text-[11.5px] leading-5 text-foreground/90 whitespace-pre-wrap privacy-mask-strong">{effectiveNotes}</p>
        </div>
      )}

      {editing && (
        <div className="rounded-lg border border-violet-500/30 bg-white dark:bg-[#171d29] p-2.5 space-y-2">
          <div className="flex items-center justify-between gap-2 text-[11px]">
            <span className="inline-flex items-center gap-1 font-semibold text-foreground">
              <span>人工背调备注</span>
              <InfoTip content="刷新联网缓存不会覆盖人工备注；保存后自动关联该公司所有同城同行业岗位。" />
            </span>
            <span className="text-[10.5px] text-muted-foreground tabular-nums">{draft.trim().length}/1500</span>
          </div>
          <textarea
            value={draft}
            disabled={saving}
            onChange={(e) => setDraft(e.target.value)}
            maxLength={1500}
            rows={3}
            placeholder="记录你在小红书 / 脉脉 / 内推打听到的真实信息，例如：大小周情况、试用期薪资、团队预算或面试体验..."
            className="w-full rounded-lg border border-slate-200 dark:border-white/15 bg-slate-50/60 dark:bg-black/20 px-2.5 py-1.5 text-[11.5px] leading-5 text-foreground focus:outline-none focus:ring-2 focus:ring-violet-500/40 resize-y privacy-mask-strong"
          />
          {errorText && <div className="text-[11px] text-rose-600 dark:text-rose-400">{errorText}</div>}
          <div className="flex flex-wrap items-center justify-between gap-2">
            {effectiveNotes ? (
              <button
                type="button"
                disabled={saving}
                onClick={() => setConfirmClearOpen(true)}
                className="inline-flex items-center gap-1 text-[11px] text-rose-600 dark:text-rose-400 hover:underline disabled:opacity-50"
              >
                <Trash2 className="h-3 w-3" /> 清空备注
              </button>
            ) : (
              <span />
            )}
            <div className="flex items-center gap-1.5">
              <button
                type="button"
                disabled={saving}
                onClick={() => {
                  setDraft(effectiveNotes)
                  setEditing(false)
                  setErrorText(null)
                }}
                className="rounded-md border border-slate-200 dark:border-white/15 px-2.5 py-1 text-[11px] text-muted-foreground hover:text-foreground"
              >
                取消
              </button>
              <button
                type="button"
                disabled={saving || draft.trim() === effectiveNotes}
                onClick={() => void handleSaveNotes(draft)}
                className="inline-flex items-center gap-1 rounded-md bg-violet-600 hover:bg-violet-700 text-white px-2.5 py-1 text-[11px] font-medium disabled:opacity-50"
              >
                {saving ? <Loader2 className="h-3 w-3 animate-spin" /> : <Save className="h-3 w-3" />}
                保存备注
              </button>
            </div>
          </div>
        </div>
      )}

      <ConfirmDialog
        open={confirmClearOpen}
        onClose={() => setConfirmClearOpen(false)}
        onConfirm={async () => {
          await handleSaveNotes("")
          setConfirmClearOpen(false)
        }}
        tone="danger"
        title="清空人工背调备注？"
        subtitle={effectiveCompany || undefined}
        description="永久清空该公司的人工笔记，不影响公开联网背调缓存。"
        confirmLabel="确认清空"
        loading={saving}
        loadingLabel="清空中..."
      />
    </div>
  )
}
