"use client"

import { useEffect, useRef, useState, useSyncExternalStore } from "react"
import { CalendarClock, ChevronDown, ChevronUp, Loader2, Lock, Mic, Save, Trash2 } from "lucide-react"
import { ConfirmDialog } from "@/components/ui/confirm-dialog"
import { usePrivacy } from "@/app/components/PrivacyProvider"
import { API_BASE } from "@/lib/api"
import { type PlatformId } from "@/lib/platforms"

export type ApplicationStage =
  | "APPLIED"
  | "REPLIED"
  | "INTERVIEW_SCHEDULED"
  | "INTERVIEWING"
  | "OFFER"
  | "REJECTED"
  | "WITHDRAWN"

export type ResumeSentStatus = "NOT_SENT" | "UNCONFIRMED" | "IMAGE_SENT" | "RESUME_SENT"

export type ApplicationTracker = {
  id?: number
  platform?: string
  jobKey?: string
  sourceRowId?: number
  companyName?: string
  jobName?: string
  salary?: string
  stage: ApplicationStage | string
  stageLabel?: string
  resumeSentStatus?: ResumeSentStatus | string | null
  resumeSentLabel?: string | null
  interviewRound?: string | null
  nextActionAt?: string | null
  salaryNotes?: string | null
  userNotes?: string | null
  hasInterviewPrep?: boolean
  manualStageLocked?: boolean
  stageUpdatedSource?: string | null
  appliedAt?: string | null
  stageUpdatedAt?: string | null
  updatedAt?: string | null
}

export const RESUME_SENT_OPTIONS: Array<{
  key: ResumeSentStatus
  label: string
  chipCls: string
  activeCls: string
}> = [
  {
    key: "NOT_SENT",
    label: "未发简历",
    chipCls: "border-amber-500/35 bg-amber-500/12 text-amber-800 dark:text-amber-300",
    activeCls: "border-amber-600 bg-amber-600 text-white",
  },
  {
    key: "IMAGE_SENT",
    label: "含图简",
    chipCls: "border-teal-500/35 bg-teal-500/12 text-teal-700 dark:text-teal-300",
    activeCls: "border-teal-600 bg-teal-600 text-white",
  },
  {
    key: "RESUME_SENT",
    label: "已发简历",
    chipCls: "border-emerald-500/35 bg-emerald-500/12 text-emerald-700 dark:text-emerald-300",
    activeCls: "border-emerald-600 bg-emerald-600 text-white",
  },
]

export function isChatFirstPlatform(platform?: string | null): boolean {
  const p = (platform || "").trim().toLowerCase()
  return p === "boss" || p === "liepin"
}

const UNCONFIRMED_RESUME_META = {
  key: "UNCONFIRMED" as ResumeSentStatus,
  label: "图简待核对",
  chipCls: "border-orange-500/40 bg-orange-500/12 text-orange-800 dark:text-orange-300",
  activeCls: "border-orange-600 bg-orange-600 text-white",
}

export function resumeSentBadgeMeta(status?: string | null) {
  const key = (status || "").trim().toUpperCase()
  if (key === "UNCONFIRMED") return UNCONFIRMED_RESUME_META
  return RESUME_SENT_OPTIONS.find((item) => item.key === key) || null
}

export function trackerStageLabel(stage?: string | null, platform?: string | null): string {
  const upper = (stage || "").trim().toUpperCase()
  if (upper === "APPLIED" && isChatFirstPlatform(platform)) {
    return "已打招呼"
  }
  return trackerStageMeta(stage).label
}

export const TRACKER_STAGES: Array<{
  key: ApplicationStage
  label: string
  chipCls: string
  activeCls: string
}> = [
  {
    key: "APPLIED",
    label: "已投递",
    chipCls: "border-teal-500/30 bg-teal-500/12 text-teal-700 dark:text-teal-300",
    activeCls: "border-teal-600 bg-teal-600 text-white",
  },
  {
    key: "REPLIED",
    label: "已沟通",
    chipCls: "border-sky-500/30 bg-sky-500/12 text-sky-700 dark:text-sky-300",
    activeCls: "border-sky-600 bg-sky-600 text-white",
  },
  {
    key: "INTERVIEW_SCHEDULED",
    label: "已约面",
    chipCls: "border-violet-500/35 bg-violet-500/15 text-violet-700 dark:text-violet-300",
    activeCls: "border-violet-600 bg-violet-600 text-white",
  },
  {
    key: "INTERVIEWING",
    label: "面试中",
    chipCls: "border-indigo-500/35 bg-indigo-500/15 text-indigo-700 dark:text-indigo-300",
    activeCls: "border-indigo-600 bg-indigo-600 text-white",
  },
  {
    key: "OFFER",
    label: "已拿 Offer",
    chipCls: "border-emerald-500/35 bg-emerald-500/15 text-emerald-700 dark:text-emerald-300",
    activeCls: "border-emerald-600 bg-emerald-600 text-white",
  },
  {
    key: "REJECTED",
    label: "未通过",
    chipCls: "border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300",
    activeCls: "border-rose-600 bg-rose-600 text-white",
  },
  {
    key: "WITHDRAWN",
    label: "已放弃",
    chipCls: "border-slate-300 dark:border-white/15 bg-slate-100 dark:bg-white/10 text-slate-600 dark:text-slate-300",
    activeCls: "border-slate-600 bg-slate-600 text-white",
  },
]

export function trackerStageMeta(stage?: string | null) {
  const found = TRACKER_STAGES.find((s) => s.key === (stage || "").toUpperCase())
  return (
    found || {
      key: "APPLIED" as ApplicationStage,
      label: stage || "未跟进",
      chipCls: "border-slate-200 dark:border-white/10 bg-slate-50 dark:bg-white/5 text-muted-foreground",
      activeCls: "border-slate-700 bg-slate-700 text-white",
    }
  )
}

// The same job can be open in the advisor and drawer or remounted while a write is pending.
// 按 platform:jobId 联合隔离，避免不同平台自增数字 ID 相同导致写入态互串
const pendingTrackerJobs = new Set<string>()
const trackerWriteListeners = new Set<() => void>()

function trackerPendingKey(platform: string, jobId: number) {
  return `${platform}:${jobId}`
}

function subscribeToTrackerWrites(listener: () => void) {
  trackerWriteListeners.add(listener)
  return () => { trackerWriteListeners.delete(listener) }
}

function setTrackerWritePending(platform: string, jobId: number, pending: boolean) {
  const key = trackerPendingKey(platform, jobId)
  if (pending) pendingTrackerJobs.add(key)
  else pendingTrackerJobs.delete(key)
  trackerWriteListeners.forEach((listener) => listener())
}

export default function ApplicationTrackerBar({
  platform = "boss",
  jobId,
  tracker,
  delivered = false,
  compact = false,
  hasInterviewPrep = false,
  onOpenInterviewPrep,
  onChanged,
}: {
  platform?: PlatformId
  jobId: number
  tracker?: ApplicationTracker | null
  delivered?: boolean
  compact?: boolean
  hasInterviewPrep?: boolean
  onOpenInterviewPrep?: () => void
  onChanged?: (jobId: number, next: ApplicationTracker | null, message: string) => void
}) {
  const { privacyMode } = usePrivacy()
  const [expanded, setExpanded] = useState(false)
  const [pickingStage, setPickingStage] = useState(false)
  const [confirmRemoveOpen, setConfirmRemoveOpen] = useState(false)
  const [stage, setStage] = useState<ApplicationStage>((tracker?.stage as ApplicationStage) || "APPLIED")
  const [resumeSentStatus, setResumeSentStatus] = useState<string>(tracker?.resumeSentStatus || "")
  const [interviewRound, setInterviewRound] = useState(tracker?.interviewRound || "")
  const [nextActionAt, setNextActionAt] = useState(tracker?.nextActionAt || "")
  const [salaryNotes, setSalaryNotes] = useState(tracker?.salaryNotes || "")
  const [userNotes, setUserNotes] = useState(tracker?.userNotes || "")
  const pendingKey = trackerPendingKey(platform, jobId)
  const saving = useSyncExternalStore(subscribeToTrackerWrites, () => pendingTrackerJobs.has(pendingKey), () => false)
  const [errorText, setErrorText] = useState<string | null>(null)
  const syncSignature = JSON.stringify([platform, jobId, tracker?.stage, tracker?.manualStageLocked, tracker?.resumeSentStatus, tracker?.interviewRound,
    tracker?.nextActionAt, tracker?.salaryNotes, tracker?.userNotes])
  const nextServerSnapshot = {
    targetKey: pendingKey,
    stage: ((tracker?.stage as ApplicationStage) || "APPLIED") as ApplicationStage,
    resumeSentStatus: tracker?.resumeSentStatus || "",
    interviewRound: tracker?.interviewRound || "",
    nextActionAt: tracker?.nextActionAt || "",
    salaryNotes: tracker?.salaryNotes || "",
    userNotes: tracker?.userNotes || "",
  }
  const prevSyncedRef = useRef(nextServerSnapshot)

  useEffect(() => {
    const prev = prevSyncedRef.current
    const switchedJob = prev.targetKey !== nextServerSnapshot.targetKey
    if (switchedJob || prev.stage !== nextServerSnapshot.stage) {
      setStage(nextServerSnapshot.stage)
    }
    if (switchedJob || prev.resumeSentStatus !== nextServerSnapshot.resumeSentStatus) {
      setResumeSentStatus(nextServerSnapshot.resumeSentStatus)
    }
    if (switchedJob || prev.interviewRound !== nextServerSnapshot.interviewRound) {
      setInterviewRound(nextServerSnapshot.interviewRound)
    }
    if (switchedJob || prev.nextActionAt !== nextServerSnapshot.nextActionAt) {
      setNextActionAt(nextServerSnapshot.nextActionAt)
    }
    if (switchedJob || prev.salaryNotes !== nextServerSnapshot.salaryNotes) {
      setSalaryNotes(nextServerSnapshot.salaryNotes)
    }
    if (switchedJob || prev.userNotes !== nextServerSnapshot.userNotes) {
      setUserNotes(nextServerSnapshot.userNotes)
    }
    if (switchedJob) {
      setErrorText(null)
    }
    prevSyncedRef.current = nextServerSnapshot
    // 仅在切换岗位或对应服务端持久化字段真正变更时更新该字段，避免单字段快捷操作（如点击「含图简」）覆盖未保存的本地草稿
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [syncSignature])

  const submitTracker = async (
    overrideStage?: ApplicationStage,
    overrideResumeSent?: string,
    unlockStage?: boolean
  ) => {
    const targetPlatform = platform
    const targetJobId = jobId
    if (pendingTrackerJobs.has(trackerPendingKey(targetPlatform, targetJobId))) return
    const unlockOnly = Boolean(unlockStage) && overrideStage === undefined && overrideResumeSent === undefined
    const resumeOnly = overrideResumeSent !== undefined && overrideStage === undefined && !unlockStage
    const stageOnly = overrideStage !== undefined && overrideResumeSent === undefined && !unlockStage
    const notesOnly = overrideStage === undefined && overrideResumeSent === undefined && !unlockStage
    if (stageOnly && Boolean(tracker) && overrideStage === tracker?.stage) {
      setPickingStage(false)
      return
    }
    const nextResumeSent = overrideResumeSent !== undefined ? overrideResumeSent : resumeSentStatus
    const buildNotePatch = (): Record<string, string> => {
      const patch: Record<string, string> = {}
      const trimmedRound = interviewRound.trim()
      const trimmedNext = nextActionAt.trim()
      const trimmedSalary = salaryNotes.trim()
      const trimmedUser = userNotes.trim()
      if (tracker) {
        if (trimmedRound !== (tracker.interviewRound || "")) patch.interviewRound = trimmedRound
        if (trimmedNext !== (tracker.nextActionAt || "")) patch.nextActionAt = trimmedNext
        if (trimmedSalary !== (tracker.salaryNotes || "")) patch.salaryNotes = trimmedSalary
        if (trimmedUser !== (tracker.userNotes || "")) patch.userNotes = trimmedUser
      } else {
        if (trimmedRound) patch.interviewRound = trimmedRound
        if (trimmedNext) patch.nextActionAt = trimmedNext
        if (trimmedSalary) patch.salaryNotes = trimmedSalary
        if (trimmedUser) patch.userNotes = trimmedUser
      }
      return patch
    }
    let payload: Record<string, string | boolean>
    if (unlockOnly) {
      payload = { unlockStage: true }
    } else if (resumeOnly) {
      payload = { resumeSentStatus: nextResumeSent }
    } else if (notesOnly) {
      // 仅保存笔记时（无论本地是否已有 tracker）绝不传 stage，也只提交实际改动的笔记字段，
      // 避免并发场景下回退后台刚同步的面试阶段或清空其他入口已填写的排期
      const notePatch = buildNotePatch()
      if (Object.keys(notePatch).length === 0) return
      payload = notePatch
    } else if (stageOnly) {
      payload = tracker
        ? { stage: overrideStage! }
        : { stage: overrideStage!, ...buildNotePatch() }
    } else {
      payload = {
        ...(overrideStage !== undefined ? { stage: overrideStage } : {}),
        ...buildNotePatch(),
        ...(overrideResumeSent !== undefined ? { resumeSentStatus: nextResumeSent } : {}),
      }
    }
    try {
      setTrackerWritePending(targetPlatform, targetJobId, true)
      setErrorText(null)
      const query = unlockOnly || resumeOnly || (notesOnly && Boolean(tracker)) ? "?allowResurrect=false" : ""
      const res = await fetch(`${API_BASE}/api/scoring/${targetPlatform}/jobs/${targetJobId}/tracker${query}`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setErrorText(data.message || "更新投后跟进状态失败")
        return
      }
      if (data.tracker?.stage) {
        setStage(data.tracker.stage as ApplicationStage)
      } else if (overrideStage !== undefined) {
        setStage(overrideStage)
      }
      if (overrideResumeSent !== undefined) {
        setResumeSentStatus(nextResumeSent)
      }
      setPickingStage(false)
      const fallbackMsg = unlockOnly
        ? "已解除手动阶段锁定，后续同步将恢复自动推进"
        : overrideResumeSent !== undefined
        ? `已更新简历状态为「${resumeSentBadgeMeta(nextResumeSent)?.label || "未标注"}」`
        : "已更新投后跟进"
      onChanged?.(targetJobId, data.tracker || null, overrideResumeSent !== undefined ? fallbackMsg : (data.message || fallbackMsg))
    } catch {
      setErrorText("更新投后跟进失败，请检查后端连接")
    } finally {
      setTrackerWritePending(targetPlatform, targetJobId, false)
    }
  }

  const handleRemove = async () => {
    const targetPlatform = platform
    const targetJobId = jobId
    if (pendingTrackerJobs.has(trackerPendingKey(targetPlatform, targetJobId))) return
    try {
      setTrackerWritePending(targetPlatform, targetJobId, true)
      setErrorText(null)
      const res = await fetch(`${API_BASE}/api/scoring/${targetPlatform}/jobs/${targetJobId}/tracker`, {
        method: "DELETE",
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setConfirmRemoveOpen(false)
        setErrorText(data.message || "移出跟进失败")
        return
      }
      setConfirmRemoveOpen(false)
      setExpanded(false)
      onChanged?.(targetJobId, null, data.message || "已移出投后跟进")
    } catch {
      setConfirmRemoveOpen(false)
      setErrorText("移出跟进失败，请检查后端连接")
    } finally {
      setTrackerWritePending(targetPlatform, targetJobId, false)
    }
  }

  const hasNoteDraft = Boolean(
    interviewRound.trim() || nextActionAt.trim() || salaryNotes.trim() || userNotes.trim()
  )

  const hasDetailChanges =
    Boolean(tracker) &&
    (interviewRound.trim() !== (tracker?.interviewRound || "") ||
      nextActionAt.trim() !== (tracker?.nextActionAt || "") ||
      salaryNotes.trim() !== (tracker?.salaryNotes || "") ||
      userNotes.trim() !== (tracker?.userNotes || ""))

  const hasNotesSummary = Boolean(
    tracker && (tracker.interviewRound || tracker.nextActionAt || tracker.salaryNotes || tracker.userNotes)
  )

  return (
    <div
      className={
        compact
          ? "rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/75 dark:bg-white/[0.03] p-2.5 space-y-2 text-xs"
          : "rounded-xl border border-slate-200/75 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.025] px-3 py-2 space-y-2 text-xs"
      }
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-1.5 min-w-0">
          <span className="text-[11px] font-semibold text-muted-foreground shrink-0">投后跟进：</span>
          {tracker ? (
            <>
              <button
                type="button"
                disabled={saving}
                onClick={() => setPickingStage((v) => !v)}
                className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-0.5 text-[11px] font-semibold transition-opacity hover:opacity-90 cursor-pointer ${
                  trackerStageMeta(tracker.stage).activeCls
                }`}
              >
                <span>{tracker.stageLabel || trackerStageLabel(tracker.stage, platform)}</span>
                {pickingStage ? <ChevronUp className="h-3 w-3" /> : <ChevronDown className="h-3 w-3" />}
              </button>
              {isChatFirstPlatform(platform) && (() => {
                const badge = resumeSentBadgeMeta(tracker.resumeSentStatus)
                return (
                  <button
                    type="button"
                    disabled={saving}
                    onClick={() => setPickingStage((v) => !v)}
                    title="点击切换「未发简历 / 含图简 / 已发简历」标记"
                    className={`inline-flex items-center rounded-full border px-2 py-0.5 text-[10.5px] font-medium transition-opacity hover:opacity-85 cursor-pointer ${
                      badge
                        ? badge.chipCls
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] text-muted-foreground"
                    }`}
                  >
                    {badge ? badge.label : "简历待标"}
                  </button>
                )
              })()}
              <button
                type="button"
                disabled={saving}
                onClick={() => setPickingStage((v) => !v)}
                className="text-[11px] text-muted-foreground hover:text-foreground transition-colors"
              >
                {pickingStage ? "收起阶段" : "切换阶段"}
              </button>
              {tracker.manualStageLocked && (
                <button
                  type="button"
                  disabled={saving}
                  onClick={() => void submitTracker(undefined, undefined, true)}
                  title="已按你的手动选择锁定阶段，后续自动同步不会覆盖；点击解除锁定"
                  className="inline-flex items-center gap-0.5 rounded-full border border-slate-200/80 dark:border-white/12 bg-white/80 dark:bg-white/[0.04] px-1.5 py-0.5 text-[10px] text-muted-foreground hover:border-amber-400/60 hover:text-foreground transition-colors cursor-pointer disabled:opacity-60"
                >
                  <Lock className="h-2.5 w-2.5" />
                  <span>手动锁定 · 解锁</span>
                </button>
              )}
            </>
          ) : (
            <>
              <span className="text-[11px] text-muted-foreground">未开始</span>
              <button
                type="button"
                disabled={saving}
                onClick={() => void submitTracker("APPLIED")}
                className="rounded-full border border-teal-500/35 bg-teal-500/10 px-2 py-0.5 text-[10.5px] font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-500/20 transition-colors cursor-pointer disabled:opacity-60"
              >
                {isChatFirstPlatform(platform) ? "+ 标记已打招呼" : "+ 标记已投"}
              </button>
              <button
                type="button"
                disabled={saving}
                onClick={() => setPickingStage((v) => !v)}
                className="inline-flex items-center gap-0.5 rounded-full border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-2 py-0.5 text-[10.5px] font-medium text-muted-foreground hover:text-foreground transition-colors cursor-pointer"
              >
                <span>选择阶段</span>
                {pickingStage ? <ChevronUp className="h-3 w-3" /> : <ChevronDown className="h-3 w-3" />}
              </button>
            </>
          )}
        </div>

        <div className="flex items-center gap-2 shrink-0">
          {onOpenInterviewPrep &&
            tracker &&
            (tracker.stage === "INTERVIEW_SCHEDULED" || tracker.stage === "INTERVIEWING") && (
              <button
                type="button"
                onClick={onOpenInterviewPrep}
                className="inline-flex items-center gap-1 rounded-md bg-violet-500/12 px-2 py-0.5 text-[11px] font-semibold text-violet-700 dark:text-violet-300 hover:bg-violet-500/20"
              >
                <Mic className="h-3 w-3" />
                {hasInterviewPrep ? "看面试攻略" : "备面试腹稿"}
              </button>
            )}
          <button
            type="button"
            onClick={() => setExpanded((v) => !v)}
            className="inline-flex items-center gap-0.5 text-[11px] font-medium text-muted-foreground hover:text-foreground"
          >
            <CalendarClock className="h-3.5 w-3.5" />
            <span>{hasNotesSummary ? "面试/复盘笔记" : delivered || tracker ? "记面试/谈薪" : "展开笔记"}</span>
            {expanded ? <ChevronUp className="h-3 w-3" /> : <ChevronDown className="h-3 w-3" />}
          </button>
        </div>
      </div>

      {/* 按需展开全部 7 个漏斗阶段，平时单行零压迫感 */}
      {(pickingStage || expanded) && (
        <div className="space-y-1.5 pt-1 border-t border-slate-200/60 dark:border-white/10">
          <div className="flex flex-wrap items-center gap-1.5">
            {TRACKER_STAGES.map((s) => {
              const isActive = Boolean(tracker) && tracker?.stage === s.key
              return (
                <button
                  key={s.key}
                  type="button"
                  disabled={saving}
                  onClick={() => void submitTracker(s.key)}
                  className={`rounded-full border px-2 py-0.5 text-[10.5px] font-medium transition-colors cursor-pointer disabled:opacity-60 ${
                    isActive
                      ? s.activeCls
                      : "border-slate-200 dark:border-white/10 bg-white dark:bg-[#171d29] text-slate-600 dark:text-slate-300 hover:border-violet-400/60 hover:text-foreground"
                  }`}
                >
                  {trackerStageLabel(s.key, platform)}
                </button>
              )
            })}
          </div>
          {isChatFirstPlatform(platform) && Boolean(tracker) && (
            <div className="flex flex-wrap items-center gap-1.5 text-[10.5px]">
              <span className="text-muted-foreground">简历送达：</span>
              {RESUME_SENT_OPTIONS.map((opt) => {
                const isActive = (tracker?.resumeSentStatus || "").toUpperCase() === opt.key
                return (
                  <button
                    key={opt.key}
                    type="button"
                    disabled={saving}
                    onClick={() => void submitTracker(undefined, opt.key)}
                    className={`rounded-full border px-2 py-0.5 text-[10.5px] font-medium transition-colors cursor-pointer disabled:opacity-60 ${
                      isActive
                        ? opt.activeCls
                        : "border-slate-200 dark:border-white/10 bg-white dark:bg-[#171d29] text-slate-600 dark:text-slate-300 hover:border-teal-400/60 hover:text-foreground"
                    }`}
                  >
                    {opt.label}
                  </button>
                )
              })}
            </div>
          )}
        </div>
      )}

      {/* 折叠态下若已有轮次/时间/谈薪/备注，展示紧凑摘要行 */}
      {!expanded && hasNotesSummary && (
        <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-foreground/85 pt-0.5">
          {tracker?.interviewRound && (
            <span className="rounded bg-violet-500/10 px-1.5 py-0.2 text-violet-800 dark:text-violet-300 font-medium privacy-mask">
              轮次：{tracker.interviewRound}
            </span>
          )}
          {tracker?.nextActionAt && (
            <span className="text-sky-700 dark:text-sky-300 font-medium tabular-nums privacy-mask">
              节点：{tracker.nextActionAt}
            </span>
          )}
          {tracker?.salaryNotes && (
            <span className="text-emerald-700 dark:text-emerald-300">
              谈薪：{privacyMode ? "******" : tracker.salaryNotes}
            </span>
          )}
          {tracker?.userNotes && (
            <span className="text-muted-foreground line-clamp-1">
              复盘：{privacyMode ? "已隐私遮蔽" : tracker.userNotes}
            </span>
          )}
        </div>
      )}

      {errorText && <div className="text-[11px] text-rose-600 dark:text-rose-400">{errorText}</div>}

      {/* 展开态：面试轮次、时间节点、谈薪沟通与面后复盘 */}
      {expanded && (
        <div className="pt-2 border-t border-slate-200/70 dark:border-white/10 space-y-2.5">
          <div className={`grid grid-cols-1 ${compact ? "gap-2" : "md:grid-cols-3 gap-2.5"}`}>
            <div className="space-y-1">
              <label className="text-[10.5px] font-medium text-muted-foreground block">当前轮次</label>
              <input
                type="text"
                value={interviewRound}
                disabled={saving}
                onChange={(e) => setInterviewRound(e.target.value)}
                maxLength={60}
                placeholder="如：一面技术面 / 二面总监 / HR面"
                className="w-full h-8 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-2.5 text-[11.5px] text-foreground focus:outline-none focus:ring-2 focus:ring-violet-500/35 privacy-mask"
              />
            </div>
            <div className="space-y-1">
              <label className="text-[10.5px] font-medium text-muted-foreground block">下次面试 / 跟进时间</label>
              <input
                type="text"
                value={nextActionAt}
                disabled={saving}
                onChange={(e) => setNextActionAt(e.target.value)}
                maxLength={40}
                placeholder="如：11-29 14:30 腾讯会议"
                className="w-full h-8 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-2.5 text-[11.5px] text-foreground focus:outline-none focus:ring-2 focus:ring-violet-500/35 privacy-mask"
              />
            </div>
            <div className="space-y-1">
              <label className="text-[10.5px] font-medium text-muted-foreground block">谈薪与福利记录</label>
              <input
                type="text"
                value={salaryNotes}
                disabled={saving}
                onChange={(e) => setSalaryNotes(e.target.value)}
                maxLength={300}
                placeholder="如：预算 22-26K·14薪，双休全额公积金"
                className="w-full h-8 rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-2.5 text-[11.5px] text-foreground focus:outline-none focus:ring-2 focus:ring-violet-500/35 privacy-mask-strong"
              />
            </div>
          </div>

          <div className="space-y-1">
            <div className="flex items-center justify-between text-[10.5px] text-muted-foreground">
              <span>面试问题与复盘笔记</span>
              <span className="tabular-nums">{userNotes.trim().length}/2000</span>
            </div>
            <textarea
              value={userNotes}
              disabled={saving}
              onChange={(e) => setUserNotes(e.target.value)}
              maxLength={2000}
              rows={2}
              placeholder="记录沟通要点、一面被问到的高频题、面试官反馈及下轮准备重点..."
              className="w-full rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] px-2.5 py-1.5 text-[11.5px] leading-5 text-foreground focus:outline-none focus:ring-2 focus:ring-violet-500/35 resize-y privacy-mask-strong"
            />
          </div>

          <div className="flex flex-wrap items-center justify-between gap-2">
            {tracker ? (
              <button
                type="button"
                disabled={saving}
                onClick={() => setConfirmRemoveOpen(true)}
                className="inline-flex items-center gap-1 text-[11px] text-rose-600 dark:text-rose-400 hover:underline disabled:opacity-50"
              >
                <Trash2 className="h-3 w-3" /> 移出投后跟进
              </button>
            ) : (
              <span className="text-[10.5px] text-muted-foreground">保存后自动纳入投后求职漏斗与首页汇总</span>
            )}
            <div className="flex items-center gap-1.5">
              <button
                type="button"
                disabled={saving}
                onClick={() => setExpanded(false)}
                className="rounded-md border border-slate-200 dark:border-white/15 px-2.5 py-1 text-[11px] text-muted-foreground hover:text-foreground"
              >
                收起
              </button>
              <button
                type="button"
                disabled={saving || (Boolean(tracker) ? !hasDetailChanges : !hasNoteDraft)}
                onClick={() => void submitTracker()}
                className="inline-flex items-center gap-1 rounded-md bg-violet-600 hover:bg-violet-700 text-white px-2.5 py-1 text-[11px] font-medium disabled:opacity-50"
              >
                {saving ? <Loader2 className="h-3 w-3 animate-spin" /> : <Save className="h-3 w-3" />}
                保存跟进笔记
              </button>
            </div>
          </div>
        </div>
      )}

      <ConfirmDialog
        open={confirmRemoveOpen}
        onClose={() => setConfirmRemoveOpen(false)}
        onConfirm={handleRemove}
        tone="warning"
        title="移出投后跟进？"
        subtitle={tracker?.jobName ? [tracker.jobName, tracker.companyName].filter(Boolean).join(" · ") : undefined}
        description="原岗位与笔记均会保留，可在「面试与 Offer → 曾移出」随时恢复。"
        confirmLabel="确认移出"
        loading={saving}
        loadingLabel="移出中..."
      />
    </div>
  )
}
