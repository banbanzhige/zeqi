'use client'

import { useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { AlertTriangle, BookmarkPlus, Check, Loader2, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Select } from '@/components/ui/select'
import { Textarea } from '@/components/ui/textarea'
import { API_BASE } from '@/lib/api'
import type {
  ParsedResumeDraft,
  ParsedResumeProject,
  ResumeSummary,
  TailorRewriteItem,
} from '@/app/preferences/components/resume-types'

type Props = {
  open: boolean
  rewrite: TailorRewriteItem | null
  parentMaster: ResumeSummary | null
  onClose: () => void
  onAdopted: (message: string) => void
}

type TargetMode = 'existing_project' | 'new_project' | 'summary'

/**
 * 闭环 ⑤：将单岗 AI 改写出的优质表述一键沉淀回来源母版（严格零编造，先核对占位符再写入）。
 */
export default function AdoptRewriteToMasterModal({
  open,
  rewrite,
  parentMaster,
  onClose,
  onAdopted,
}: Props) {
  const [loadingMaster, setLoadingMaster] = useState(false)
  const [masterDraft, setMasterDraft] = useState<ParsedResumeDraft | null>(null)
  const [masterSummary, setMasterSummary] = useState('')
  const [loadError, setLoadError] = useState<string | null>(null)

  const [textDraft, setTextDraft] = useState('')
  const [targetMode, setTargetMode] = useState<TargetMode>('existing_project')
  const [projectIndex, setProjectIndex] = useState('0')
  const [newProjectName, setNewProjectName] = useState('')
  const [rebuildMarkdown, setRebuildMarkdown] = useState(true)
  const [saving, setSaving] = useState(false)
  const [saveError, setSaveError] = useState<string | null>(null)

  const parentMasterId = parentMaster?.id ?? null
  const rewriteRef = useRef(rewrite)
  rewriteRef.current = rewrite
  const rewriteKey = rewrite
    ? `${rewrite.section ?? ''}\u0000${rewrite.projectName ?? ''}\u0000${rewrite.suggestedRewrite ?? ''}`
    : ''

  useEffect(() => {
    const activeRewrite = rewriteRef.current
    if (!open || !activeRewrite || !parentMasterId) return
    let cancelled = false
    setTextDraft(activeRewrite.suggestedRewrite || '')
    setNewProjectName(activeRewrite.projectName || activeRewrite.section || '新增重点项目')
    setRebuildMarkdown(true)
    setSaveError(null)
    setLoadError(null)
    setLoadingMaster(true)

    void fetch(`${API_BASE}/api/resumes/${parentMasterId}`)
      .then((res) => res.json())
      .then((data) => {
        if (cancelled) return
        if (!data?.success || !data?.draft) {
          setLoadError(data?.message || '读取母版内容失败，请重试')
          return
        }
        const draft = data.draft as ParsedResumeDraft
        const summary = typeof data.summaryText === 'string' ? data.summaryText : (draft.summaryText || '')
        setMasterDraft(draft)
        setMasterSummary(summary)

        const sectionLower = (activeRewrite.section || '').toLowerCase()
        const isSummarySection = /优势|简介|概要|自我评价|定位/.test(sectionLower)
        const projects = draft.projects || []
        if (isSummarySection) {
          setTargetMode('summary')
        } else if (projects.length > 0) {
          const targetName = (activeRewrite.projectName || '').trim().toLowerCase()
          const matchedIdx = targetName
            ? projects.findIndex((p) => {
                const pn = (p.name || '').trim().toLowerCase()
                return pn && (pn.includes(targetName) || targetName.includes(pn))
              })
            : -1
          if (matchedIdx >= 0) {
            setTargetMode('existing_project')
            setProjectIndex(String(matchedIdx))
          } else {
            setTargetMode('existing_project')
            setProjectIndex('0')
          }
        } else {
          setTargetMode('new_project')
        }
      })
      .catch(() => {
        if (!cancelled) setLoadError('网络异常，无法读取来源母版')
      })
      .finally(() => {
        if (!cancelled) setLoadingMaster(false)
      })

    return () => {
      cancelled = true
    }
  }, [open, parentMasterId, rewriteKey])

  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !saving) onClose()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, saving, onClose])

  if (!open || !rewrite || !parentMaster || typeof document === 'undefined') return null

  const hasPlaceholder = /\[待补充真实数据[^\]]*\]/.test(textDraft)
  const projects = masterDraft?.projects || []
  const cleanedDraft = textDraft.trim()
  const existingSummaryTrimmed = masterSummary.trim()
  const summaryAlreadyIncluded = Boolean(cleanedDraft && existingSummaryTrimmed.includes(cleanedDraft))
  const mergedSummaryCandidate = !cleanedDraft
    ? existingSummaryTrimmed
    : !existingSummaryTrimmed
    ? cleanedDraft
    : summaryAlreadyIncluded
    ? existingSummaryTrimmed
    : `${existingSummaryTrimmed}\n${cleanedDraft}`
  const summaryOverflow = targetMode === 'summary' ? Math.max(0, mergedSummaryCandidate.length - 500) : 0
  const selectedExistingProject =
    targetMode === 'existing_project' && projects.length > 0
      ? projects[Math.max(0, Math.min(projects.length - 1, Number(projectIndex) || 0))]
      : null
  const existingProjectHighlights = selectedExistingProject?.highlights || []
  const projectWouldEvictLast =
    targetMode === 'existing_project' &&
    existingProjectHighlights.length >= 12 &&
    Boolean(cleanedDraft) &&
    !existingProjectHighlights.some((h) => h.trim() === cleanedDraft)

  const handleConfirmAdopt = async () => {
    const cleaned = textDraft.trim()
    if (!cleaned || !masterDraft || saving || summaryOverflow > 0) return
    setSaving(true)
    setSaveError(null)
    try {
      let payload: Record<string, unknown>
      let msg: string

      if (targetMode === 'summary') {
        const mergedSummary = mergedSummaryCandidate
        payload = {
          summaryText: mergedSummary,
          draft: { ...masterDraft, summaryText: mergedSummary },
          rebuildMarkdownFromDraft: rebuildMarkdown,
        }
        msg = summaryAlreadyIncluded
          ? `母版《${parentMaster.title}》的「打招呼精炼简介」已包含该表述，已保持最新同步`
          : `已将改写亮点沉淀至母版《${parentMaster.title}》的「打招呼精炼简介」`
      } else if (targetMode === 'existing_project' && projects.length > 0) {
        const idx = Math.max(0, Math.min(projects.length - 1, Number(projectIndex) || 0))
        const nextProjects: ParsedResumeProject[] = projects.map((p, i) => {
          if (i !== idx) return p
          const existingHighlights = p.highlights || []
          const alreadyExists = existingHighlights.some((h) => h.trim() === cleaned)
          return {
            ...p,
            highlights: alreadyExists ? existingHighlights : [cleaned, ...existingHighlights].slice(0, 12),
          }
        })
        payload = {
          draft: { ...masterDraft, projects: nextProjects },
          rebuildMarkdownFromDraft: rebuildMarkdown,
        }
        msg = `已将改写亮点沉淀至母版项目「${projects[idx]?.name || '项目经历'}」`
      } else {
        const projName = newProjectName.trim() || rewrite.projectName || '核心项目经历'
        const newProj: ParsedResumeProject = {
          name: projName,
          role: '',
          period: '',
          techStack: [],
          highlights: [cleaned],
        }
        payload = {
          draft: { ...masterDraft, projects: [newProj, ...projects] },
          rebuildMarkdownFromDraft: rebuildMarkdown,
        }
        msg = `已将改写亮点作为新项目「${projName}」沉淀至母版《${parentMaster.title}》`
      }

      const res = await fetch(`${API_BASE}/api/resumes/${parentMaster.id}/content`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data?.success) {
        setSaveError(data?.message || '写入母版失败，请稍后重试')
        return
      }
      onAdopted(msg)
      onClose()
    } catch {
      setSaveError('保存至母版时发生网络异常')
    } finally {
      setSaving(false)
    }
  }

  return createPortal(
    <div
      className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-label="将优质改写沉淀到母版"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !saving) onClose()
      }}
    >
      <div
        className="w-full max-w-lg rounded-2xl border border-border bg-card p-5 shadow-2xl space-y-4 animate-in zoom-in-95 duration-150"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-start justify-between gap-2">
          <div className="space-y-1">
            <div className="flex items-center gap-2 text-sm font-bold text-foreground">
              <BookmarkPlus className="h-4 w-4 text-primary" />
              <span>将改写亮点沉淀回来源母版</span>
            </div>
            <p className="text-[11.5px] text-muted-foreground leading-5 privacy-mask-strong">
              目标母版：《{parentMaster.title}》 · 让通用好表述长期留存在基础母版里，越投越强。
            </p>
          </div>
          <button
            type="button"
            disabled={saving}
            onClick={onClose}
            aria-label="关闭弹窗"
            className="rounded-lg p-1 text-muted-foreground hover:bg-muted hover:text-foreground cursor-pointer"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {loadingMaster ? (
          <div className="py-10 text-center text-xs text-muted-foreground">
            <Loader2 className="h-4 w-4 animate-spin inline mr-1.5 text-primary" />
            正在读取最新母版结构...
          </div>
        ) : loadError ? (
          <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-700 dark:text-rose-300">
            {loadError}
          </div>
        ) : (
          <div className="space-y-3.5 text-xs">
            {/* 写入位置选择 */}
            <div className="space-y-1.5">
              <label className="text-[11px] font-medium text-muted-foreground">沉淀到母版的哪个位置</label>
              <div className="grid grid-cols-3 gap-1.5">
                <button
                  type="button"
                  disabled={projects.length === 0}
                  onClick={() => setTargetMode('existing_project')}
                  className={`h-8 rounded-xl border px-2 text-xs font-medium transition-colors cursor-pointer disabled:opacity-40 ${
                    targetMode === 'existing_project'
                      ? 'border-primary bg-primary/10 text-primary'
                      : 'border-border bg-muted/35 text-muted-foreground hover:text-foreground'
                  }`}
                >
                  追加到已有项目
                </button>
                <button
                  type="button"
                  onClick={() => setTargetMode('new_project')}
                  className={`h-8 rounded-xl border px-2 text-xs font-medium transition-colors cursor-pointer ${
                    targetMode === 'new_project'
                      ? 'border-primary bg-primary/10 text-primary'
                      : 'border-border bg-muted/35 text-muted-foreground hover:text-foreground'
                  }`}
                >
                  新建为项目块
                </button>
                <button
                  type="button"
                  onClick={() => setTargetMode('summary')}
                  className={`h-8 rounded-xl border px-2 text-xs font-medium transition-colors cursor-pointer ${
                    targetMode === 'summary'
                      ? 'border-primary bg-primary/10 text-primary'
                      : 'border-border bg-muted/35 text-muted-foreground hover:text-foreground'
                  }`}
                >
                  打招呼精炼简介
                </button>
              </div>
            </div>

            {targetMode === 'existing_project' && projects.length > 0 && (
              <div className="space-y-1">
                <label className="text-[11px] font-medium text-muted-foreground">选择目标项目块（将插入为首条亮点）</label>
                <Select
                  aria-label="选择目标项目块"
                  value={projectIndex}
                  onChange={(e) => setProjectIndex(e.target.value)}
                  className="h-9 w-full rounded-xl text-xs bg-muted/35 hover:bg-card privacy-mask-strong"
                >
                  {projects.map((p, i) => (
                    <option key={`${p.name}-${i}`} value={String(i)}>
                      {p.name}{p.role ? ` · ${p.role}` : ''}
                    </option>
                  ))}
                </Select>
              </div>
            )}

            {targetMode === 'new_project' && (
              <div className="space-y-1">
                <label className="text-[11px] font-medium text-muted-foreground">新项目块名称</label>
                <Input
                  value={newProjectName}
                  onChange={(e) => setNewProjectName(e.target.value)}
                  placeholder="如：核心店铺增长项目"
                  className="h-9 text-xs privacy-mask-strong"
                />
              </div>
            )}

            {/* 可编辑改写文案 */}
            <div className="space-y-1.5">
              <label className="text-[11px] font-medium text-muted-foreground">
                核对并微调要写入母版的真实表述
              </label>
              <Textarea
                value={textDraft}
                onChange={(e) => setTextDraft(e.target.value)}
                rows={4}
                className="min-h-[100px] text-xs leading-6 privacy-mask-strong"
              />
              {hasPlaceholder && (
                <div className="flex items-start gap-1.5 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-900 dark:text-amber-200">
                  <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5" />
                  <span>检测到尚有 [待补充真实数据] 占位项，建议先替换为你自己的真实数据或删去后再沉淀到母版。</span>
                </div>
              )}
              {summaryOverflow > 0 && (
                <div className="flex items-start gap-1.5 rounded-xl border border-rose-500/35 bg-rose-500/10 px-3 py-2 text-[11.5px] text-rose-700 dark:text-rose-300">
                  <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5" />
                  <span>
                    母版当前简介已有 {existingSummaryTrimmed.length} 字，追加后共 {mergedSummaryCandidate.length} 字，超出 500 字上限 {summaryOverflow} 字。请先精简上方文案，或改选「追加到已有项目」。
                  </span>
                </div>
              )}
              {projectWouldEvictLast && (
                <div className="flex items-start gap-1.5 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-900 dark:text-amber-200">
                  <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5" />
                  <span>
                    该项目块已有 {existingProjectHighlights.length} 条亮点（上限 12 条），插入为首条后末尾旧条目将被自动精简。
                  </span>
                </div>
              )}
            </div>

            <label className="flex items-center gap-2 text-xs text-foreground/85 cursor-pointer select-none">
              <input
                type="checkbox"
                checked={rebuildMarkdown}
                onChange={(e) => setRebuildMarkdown(e.target.checked)}
                className="h-3.5 w-3.5 rounded accent-primary"
              />
              <span>保存后同步按最新项目块重排母版 Markdown 正文</span>
            </label>

            {saveError && (
              <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300">
                {saveError}
              </div>
            )}

            <div className="flex items-center justify-end gap-2 pt-1">
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={saving}
                onClick={onClose}
                className="h-8 rounded-xl text-xs shadow-none"
              >
                取消
              </Button>
              <Button
                type="button"
                size="sm"
                disabled={saving || !textDraft.trim() || summaryOverflow > 0}
                onClick={() => void handleConfirmAdopt()}
                className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3.5 text-xs"
              >
                {saving ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <Check className="mr-1 h-3.5 w-3.5" />}
                确认沉淀到母版
              </Button>
            </div>
          </div>
        )}
      </div>
    </div>,
    document.body
  )
}
