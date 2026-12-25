'use client'

import { useState } from 'react'
import {
  ArrowDown,
  ArrowUp,
  Briefcase,
  Check,
  Loader2,
  Pencil,
  Plus,
  Save,
  Trash2,
  X,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { InfoTip } from '@/components/ui/tooltip'
import { mergeTagsCaseInsensitive, parseTagStringCaseInsensitive, splitTagInput } from '@/lib/tag-input'
import { isImeSafeEnter } from '@/lib/utils'
import {
  ParsedResumeDraft,
  ParsedResumeProject,
  RESUME_LEVEL_LABELS,
  ResumeSummary,
} from '@/app/preferences/components/resume-types'

const DEGREE_OPTIONS = ['', '大专', '本科', '硕士', '博士']
const LEVEL_KEYS = Object.keys(RESUME_LEVEL_LABELS)

export type ProfileSavePayload = {
  summaryText?: string
  draft?: ParsedResumeDraft
  rebuildMarkdownFromDraft?: boolean
}

function cleanProjectRoleDisplay(role?: string | null): string {
  if (!role) return ''
  return role
    .replace(/\[已脱敏姓名\]/g, '')
    .replace(/^[·•/|,，\-\s]+|[·•/|,，\-\s]+$/g, '')
    .trim()
}

export default function ResumeProfileEditor({
  resume,
  draft,
  summaryText,
  saving,
  onSaveContent,
}: {
  resume: ResumeSummary
  draft: ParsedResumeDraft
  summaryText: string
  saving: boolean
  onSaveContent: (payload: ProfileSavePayload, successMsg?: string) => Promise<boolean>
}) {
  // 1. 打招呼精炼简介
  const [greetingDraft, setGreetingDraft] = useState(summaryText || '')
  const [formSource, setFormSource] = useState({ resumeId: resume.id, summaryText, draft })

  // 2. 结构化画像编辑态
  const [editingProfile, setEditingProfile] = useState(false)
  const [userDegree, setUserDegree] = useState(draft.userDegree || '')
  const [yearsText, setYearsText] = useState(
    draft.yearsOfExperience != null ? String(draft.yearsOfExperience) : ''
  )
  const [targetLevels, setTargetLevels] = useState<string[]>(draft.suggestedTargetLevels || [])
  const [homeCity, setHomeCity] = useState(draft.homeCity || '')
  const [salaryMinText, setSalaryMinText] = useState(
    draft.expectedSalaryMinK != null ? String(draft.expectedSalaryMinK) : ''
  )
  const [salaryMaxText, setSalaryMaxText] = useState(
    draft.expectedSalaryMaxK != null ? String(draft.expectedSalaryMaxK) : ''
  )
  const [coreSkills, setCoreSkills] = useState<string[]>(draft.coreSkills || [])
  const [bonusSkills, setBonusSkills] = useState<string[]>(draft.bonusSkills || [])
  const [coreSkillInput, setCoreSkillInput] = useState('')
  const [bonusSkillInput, setBonusSkillInput] = useState('')

  // 3. 结构化项目块编辑态
  const projects = draft.projects || []
  const [editingProjIndex, setEditingProjIndex] = useState<number | null>(null)
  const [addingProject, setAddingProject] = useState(false)
  const [projName, setProjName] = useState('')
  const [projRole, setProjRole] = useState('')
  const [projPeriod, setProjPeriod] = useState('')
  const [projTechText, setProjTechText] = useState('')
  const [projHighlightsText, setProjHighlightsText] = useState('')

  const syncProfileForm = (d: ParsedResumeDraft) => {
    setUserDegree(d.userDegree || '')
    setYearsText(d.yearsOfExperience != null ? String(d.yearsOfExperience) : '')
    setTargetLevels(d.suggestedTargetLevels || [])
    setHomeCity(d.homeCity || '')
    setSalaryMinText(d.expectedSalaryMinK != null ? String(d.expectedSalaryMinK) : '')
    setSalaryMaxText(d.expectedSalaryMaxK != null ? String(d.expectedSalaryMaxK) : '')
    setCoreSkills(d.coreSkills || [])
    setBonusSkills(d.bonusSkills || [])
    setCoreSkillInput('')
    setBonusSkillInput('')
  }

  if (formSource.resumeId !== resume.id || formSource.summaryText !== summaryText || formSource.draft !== draft) {
    setFormSource({ resumeId: resume.id, summaryText, draft })
    setGreetingDraft(summaryText || '')
    setEditingProfile(false)
    setEditingProjIndex(null)
    setAddingProject(false)
    syncProfileForm(draft)
  }

  const handleSaveGreeting = async () => {
    await onSaveContent({ summaryText: greetingDraft.trim() }, '已保存本版本专属打招呼简介')
  }

  const toggleLevel = (lv: string) => {
    setTargetLevels((prev) =>
      prev.includes(lv) ? prev.filter((item) => item !== lv) : [...prev, lv]
    )
  }

  const addSkillTag = (kind: 'core' | 'bonus') => {
    const raw = (kind === 'core' ? coreSkillInput : bonusSkillInput).trim()
    if (!raw) return
    const items = splitTagInput(raw)
    if (items.length === 0) return
    if (kind === 'core') {
      setCoreSkills((prev) => mergeTagsCaseInsensitive(prev, items, 24))
      setCoreSkillInput('')
    } else {
      setBonusSkills((prev) => mergeTagsCaseInsensitive(prev, items, 24))
      setBonusSkillInput('')
    }
  }

  const handleSaveProfile = async (rebuildMarkdown: boolean) => {
    const yearsVal = yearsText.trim() !== '' && !Number.isNaN(Number(yearsText)) ? Number(yearsText) : null
    const minVal = salaryMinText.trim() !== '' && !Number.isNaN(Number(salaryMinText)) ? Number(salaryMinText) : null
    const maxVal = salaryMaxText.trim() !== '' && !Number.isNaN(Number(salaryMaxText)) ? Number(salaryMaxText) : null
    const nextCoreSkills = coreSkillInput.trim()
      ? mergeTagsCaseInsensitive(coreSkills, splitTagInput(coreSkillInput), 24)
      : coreSkills
    const nextBonusSkills = bonusSkillInput.trim()
      ? mergeTagsCaseInsensitive(bonusSkills, splitTagInput(bonusSkillInput), 24)
      : bonusSkills
    if (coreSkillInput.trim()) {
      setCoreSkills(nextCoreSkills)
      setCoreSkillInput('')
    }
    if (bonusSkillInput.trim()) {
      setBonusSkills(nextBonusSkills)
      setBonusSkillInput('')
    }

    const nextDraft: ParsedResumeDraft = {
      ...draft,
      userDegree,
      yearsOfExperience: yearsVal,
      suggestedTargetLevels: targetLevels,
      homeCity: homeCity.trim(),
      expectedSalaryMinK: minVal,
      expectedSalaryMaxK: maxVal,
      coreSkills: nextCoreSkills,
      bonusSkills: nextBonusSkills,
      summaryText: greetingDraft.trim(),
    }
    const ok = await onSaveContent(
      {
        draft: nextDraft,
        summaryText: greetingDraft.trim(),
        rebuildMarkdownFromDraft: rebuildMarkdown,
      },
      rebuildMarkdown ? '已保存结构化画像并同步重排正文' : '已保存结构化画像修改'
    )
    if (ok) {
      setEditingProfile(false)
    }
  }

  const startEditProject = (index: number) => {
    const p = projects[index]
    if (!p) return
    setAddingProject(false)
    setEditingProjIndex(index)
    setProjName(p.name || '')
    setProjRole(cleanProjectRoleDisplay(p.role))
    setProjPeriod(p.period || '')
    setProjTechText((p.techStack || []).join('、'))
    setProjHighlightsText((p.highlights || []).join('\n'))
  }

  const startAddProject = () => {
    setEditingProjIndex(null)
    setAddingProject(true)
    setProjName('')
    setProjRole('')
    setProjPeriod('')
    setProjTechText('')
    setProjHighlightsText('')
  }

  const handleSaveProject = async () => {
    const name = projName.trim()
    if (!name) return
    const item: ParsedResumeProject = {
      name,
      role: projRole.trim(),
      period: projPeriod.trim(),
      techStack: parseTagStringCaseInsensitive(projTechText, 12),
      highlights: projHighlightsText
        .split(/\r?\n/)
        .map((s) => s.replace(/^[-*•]\s*/, '').trim())
        .filter(Boolean)
        .slice(0, 12),
    }

    const nextProjects = [...projects]
    if (addingProject) {
      nextProjects.unshift(item)
    } else if (editingProjIndex != null && editingProjIndex >= 0 && editingProjIndex < nextProjects.length) {
      nextProjects[editingProjIndex] = item
    }
    const ok = await onSaveContent(
      { draft: { ...draft, projects: nextProjects } },
      addingProject ? '已新增项目块' : '已更新项目块内容'
    )
    if (ok) {
      setAddingProject(false)
      setEditingProjIndex(null)
    }
  }

  const handleMoveProject = async (index: number, delta: -1 | 1) => {
    const target = index + delta
    if (target < 0 || target >= projects.length) return
    const nextProjects = [...projects]
    const [moved] = nextProjects.splice(index, 1)
    nextProjects.splice(target, 0, moved)
    await onSaveContent({ draft: { ...draft, projects: nextProjects } }, '已调整项目展示顺序')
  }

  const handleDeleteProject = async (index: number) => {
    const nextProjects = projects.filter((_, i) => i !== index)
    const ok = await onSaveContent({ draft: { ...draft, projects: nextProjects } }, '已删除该项目块')
    if (ok && editingProjIndex === index) {
      setEditingProjIndex(null)
    }
  }

  const renderProjectForm = () => (
    <div className="rounded-xl border border-teal-500/40 bg-teal-500/[0.04] p-3.5 space-y-3">
      <div className="grid gap-2.5 sm:grid-cols-3">
        <div className="space-y-1">
          <label className="text-[11px] font-medium text-muted-foreground">公司 / 项目名称 *</label>
          <Input
            value={projName}
            onChange={(e) => setProjName(e.target.value)}
            placeholder="如：某旗舰店运营 / 某核心系统"
            className="h-8 text-xs privacy-mask-strong"
          />
        </div>
        <div className="space-y-1">
          <label className="text-[11px] font-medium text-muted-foreground">担任角色 / 职位</label>
          <Input
            value={projRole}
            onChange={(e) => setProjRole(e.target.value)}
            placeholder="如：运营主管 / 核心负责人"
            className="h-8 text-xs privacy-mask-strong"
          />
        </div>
        <div className="space-y-1">
          <label className="text-[11px] font-medium text-muted-foreground">起止时间</label>
          <Input
            value={projPeriod}
            onChange={(e) => setProjPeriod(e.target.value)}
            placeholder="如：2023.03 - 至今"
            className="h-8 text-xs"
          />
        </div>
      </div>
      <div className="space-y-1">
        <label className="text-[11px] font-medium text-muted-foreground">
          关键词 / 技能标签（用顿号或逗号分隔）
        </label>
        <Input
          value={projTechText}
          onChange={(e) => setProjTechText(e.target.value)}
          placeholder="如：选品定价、供应链管理、直通车投放"
          className="h-8 text-xs"
        />
      </div>
      <div className="space-y-1">
        <label className="text-[11px] font-medium text-muted-foreground">
          项目亮点与量化成果（每行一条）
        </label>
        <Textarea
          value={projHighlightsText}
          onChange={(e) => setProjHighlightsText(e.target.value)}
          rows={4}
          placeholder="每行写一条核心工作或业绩指标..."
          className="text-xs leading-5 privacy-mask-strong"
        />
      </div>
      <div className="flex items-center justify-end gap-2">
        <Button
          type="button"
          size="sm"
          variant="outline"
          disabled={saving}
          onClick={() => {
            setAddingProject(false)
            setEditingProjIndex(null)
          }}
          className="h-7 rounded-lg px-2.5 text-xs"
        >
          <X className="mr-1 h-3 w-3" />
          取消
        </Button>
        <Button
          type="button"
          size="sm"
          disabled={saving || !projName.trim()}
          onClick={() => void handleSaveProject()}
          className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3 text-xs"
        >
          {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Check className="mr-1 h-3 w-3" />}
          保存项目
        </Button>
      </div>
    </div>
  )

  const greetingDirty = greetingDraft.trim() !== (summaryText || '').trim()

  return (
    <div className="space-y-4">
      {/* 1. 统一概览卡：结构化求职画像置顶 + 柔分隔 + 打招呼精炼简介（减少框套框，一眼看清核心档案） */}
      <Card>
        <CardContent className="p-5 sm:p-6 space-y-6">
          {/* 1A. 结构化求职画像 */}
          <section className="space-y-3.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="text-sm font-semibold text-foreground flex items-center gap-1.5">
                <span>结构化求职画像</span>
                <InfoTip
                  maxWidth={320}
                  content="由 AI 或本地规则识别生成，支持随时手动修正；修改后点击顶部「回填求职意向」或用于「AI 简历优化」均以你的修正结果为准。"
                />
              </div>
              {!editingProfile ? (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={() => {
                    syncProfileForm(draft)
                    setEditingProfile(true)
                  }}
                  className="h-8 rounded-xl px-3 text-xs"
                >
                  <Pencil className="mr-1 h-3 w-3" />
                  编辑画像
                </Button>
              ) : (
                <div className="flex items-center gap-1.5">
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={saving}
                    onClick={() => {
                      syncProfileForm(draft)
                      setEditingProfile(false)
                    }}
                    className="h-8 rounded-xl px-3 text-xs"
                  >
                    取消
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    disabled={saving}
                    onClick={() => void handleSaveProfile(false)}
                    className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3 text-xs"
                  >
                    {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                    保存画像
                  </Button>
                </div>
              )}
            </div>

            <div className="space-y-3.5 text-xs">
              {!editingProfile ? (
                <>
                  <div className="grid grid-cols-2 sm:grid-cols-4 gap-3">
                    <div className="rounded-xl bg-slate-50/85 dark:bg-white/[0.03] border border-slate-200/70 dark:border-white/[0.07] px-3.5 py-2.5">
                      <div className="text-[11px] text-muted-foreground">最高学历</div>
                      <div className="mt-1 text-[13px] font-semibold text-foreground">{draft.userDegree || '未填写'}</div>
                    </div>
                    <div className="rounded-xl bg-slate-50/85 dark:bg-white/[0.03] border border-slate-200/70 dark:border-white/[0.07] px-3.5 py-2.5">
                      <div className="text-[11px] text-muted-foreground">工作年限</div>
                      <div className="mt-1 text-[13px] font-semibold text-foreground">
                        {draft.yearsOfExperience != null ? `${draft.yearsOfExperience} 年` : '未填写'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-slate-50/85 dark:bg-white/[0.03] border border-slate-200/70 dark:border-white/[0.07] px-3.5 py-2.5">
                      <div className="text-[11px] text-muted-foreground">期望职级</div>
                      <div className="mt-1 text-[13px] font-semibold text-foreground truncate">
                        {draft.suggestedTargetLevels?.length
                          ? draft.suggestedTargetLevels.map((lv) => RESUME_LEVEL_LABELS[lv] || lv).join(' / ')
                          : '未填写'}
                      </div>
                    </div>
                    <div className="rounded-xl bg-slate-50/85 dark:bg-white/[0.03] border border-slate-200/70 dark:border-white/[0.07] px-3.5 py-2.5">
                      <div className="text-[11px] text-muted-foreground">意向城市 / 薪资</div>
                      <div className="mt-1 text-[13px] font-semibold text-foreground truncate">
                        {draft.homeCity || '未填写'}
                        {(draft.expectedSalaryMinK || draft.expectedSalaryMaxK) && (
                          <span className="inline-block privacy-mask-strong">
                            {' · '}{draft.expectedSalaryMinK || '?'}~{draft.expectedSalaryMaxK || '?'}K
                          </span>
                        )}
                      </div>
                    </div>
                  </div>

                  {(draft.coreSkills?.length > 0 || draft.bonusSkills?.length > 0) ? (
                    <div className="space-y-2.5">
                      {draft.coreSkills?.length > 0 && (
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="text-[11px] font-medium text-muted-foreground mr-1">核心技能</span>
                          {draft.coreSkills.map((s) => (
                            <span
                              key={`core-${s}`}
                              className="rounded-full border border-emerald-500/25 bg-emerald-500/[0.08] px-2.5 py-0.5 text-[11px] font-medium text-emerald-800 dark:text-emerald-300"
                            >
                              {s}
                            </span>
                          ))}
                        </div>
                      )}
                      {draft.bonusSkills?.length > 0 && (
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="text-[11px] font-medium text-muted-foreground mr-1">加分技能</span>
                          {draft.bonusSkills.map((s) => (
                            <span
                              key={`bonus-${s}`}
                              className="rounded-full border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/5 px-2.5 py-0.5 text-[11px] text-slate-700 dark:text-slate-300"
                            >
                              {s}
                            </span>
                          ))}
                        </div>
                      )}
                    </div>
                  ) : (
                    <div className="text-[11.5px] text-muted-foreground">
                      暂未录入技能标签，点击右上角「编辑画像」即可自由补充。
                    </div>
                  )}
                </>
              ) : (
                <div className="space-y-3.5 rounded-xl border border-teal-500/35 bg-teal-500/[0.03] p-4">
                  <div className="grid grid-cols-2 sm:grid-cols-4 gap-3">
                    <div className="space-y-1">
                      <label className="text-[11px] text-muted-foreground">最高学历</label>
                      <select
                        value={userDegree}
                        onChange={(e) => setUserDegree(e.target.value)}
                        className="h-8 w-full rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-[#111622] px-2 text-xs text-foreground"
                      >
                        {DEGREE_OPTIONS.map((d) => (
                          <option key={d || 'empty'} value={d}>
                            {d || '未填写'}
                          </option>
                        ))}
                      </select>
                    </div>
                    <div className="space-y-1">
                      <label className="text-[11px] text-muted-foreground">工作年限（年）</label>
                      <Input
                        type="number"
                        min={0}
                        max={50}
                        value={yearsText}
                        onChange={(e) => setYearsText(e.target.value)}
                        placeholder="如：5"
                        className="h-8 text-xs"
                      />
                    </div>
                    <div className="space-y-1">
                      <label className="text-[11px] text-muted-foreground">意向/常驻城市</label>
                      <Input
                        value={homeCity}
                        onChange={(e) => setHomeCity(e.target.value)}
                        placeholder="如：杭州 / 上海"
                        className="h-8 text-xs"
                      />
                    </div>
                    <div className="space-y-1">
                      <label className="text-[11px] text-muted-foreground">期望薪资（K）</label>
                      <div className="flex items-center gap-1">
                        <Input
                          type="number"
                          min={1}
                          max={500}
                          value={salaryMinText}
                          onChange={(e) => setSalaryMinText(e.target.value)}
                          placeholder="最低"
                          className="h-8 text-xs privacy-mask-strong"
                        />
                        <span className="text-muted-foreground">-</span>
                        <Input
                          type="number"
                          min={1}
                          max={500}
                          value={salaryMaxText}
                          onChange={(e) => setSalaryMaxText(e.target.value)}
                          placeholder="最高"
                          className="h-8 text-xs privacy-mask-strong"
                        />
                      </div>
                    </div>
                  </div>

                  <div className="space-y-1.5">
                    <label className="text-[11px] text-muted-foreground">期望职级（多选）</label>
                    <div className="flex flex-wrap gap-1.5">
                      {LEVEL_KEYS.map((lv) => {
                        const active = targetLevels.includes(lv)
                        return (
                          <button
                            key={lv}
                            type="button"
                            onClick={() => toggleLevel(lv)}
                            className={`rounded-full px-2.5 py-1 text-[11px] font-medium border transition-colors cursor-pointer ${
                              active
                                ? 'border-primary bg-primary text-primary-foreground'
                                : 'border-border bg-card text-muted-foreground hover:text-foreground'
                            }`}
                          >
                            {RESUME_LEVEL_LABELS[lv]}
                          </button>
                        )
                      })}
                    </div>
                  </div>

                  {/* 核心技能 Tag 编辑器 */}
                  <div className="space-y-1.5">
                    <label className="text-[11px] text-muted-foreground">核心技能（点击 × 删除，回车添加）</label>
                    <div className="flex flex-wrap items-center gap-1.5">
                      {coreSkills.map((s) => (
                        <span
                          key={s}
                          className="inline-flex items-center gap-1 rounded-full border border-emerald-500/35 bg-emerald-500/10 px-2 py-0.5 text-[11px] font-medium text-emerald-800 dark:text-emerald-300"
                        >
                          {s}
                          <button
                            type="button"
                            onClick={() => setCoreSkills((prev) => prev.filter((x) => x !== s))}
                            className="hover:text-rose-600"
                            aria-label={`删除 ${s}`}
                          >
                            <X className="h-3 w-3" />
                          </button>
                        </span>
                      ))}
                      <div className="inline-flex items-center gap-1">
                        <Input
                          value={coreSkillInput}
                          onChange={(e) => setCoreSkillInput(e.target.value)}
                          onKeyDown={(e) => {
                            if (isImeSafeEnter(e)) {
                              e.preventDefault()
                              addSkillTag('core')
                            }
                          }}
                          placeholder="添加核心技能，回车确认"
                          className="h-7 w-40 text-[11px]"
                        />
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          onClick={() => addSkillTag('core')}
                          className="h-7 px-2 text-[11px]"
                        >
                          <Plus className="h-3 w-3" />
                        </Button>
                      </div>
                    </div>
                  </div>

                  {/* 加分技能 Tag 编辑器 */}
                  <div className="space-y-1.5">
                    <label className="text-[11px] text-muted-foreground">加分技能（可选）</label>
                    <div className="flex flex-wrap items-center gap-1.5">
                      {bonusSkills.map((s) => (
                        <span
                          key={s}
                          className="inline-flex items-center gap-1 rounded-full border border-slate-300 dark:border-white/20 bg-white dark:bg-white/5 px-2 py-0.5 text-[11px] text-slate-700 dark:text-slate-300"
                        >
                          {s}
                          <button
                            type="button"
                            onClick={() => setBonusSkills((prev) => prev.filter((x) => x !== s))}
                            className="hover:text-rose-600"
                            aria-label={`删除 ${s}`}
                          >
                            <X className="h-3 w-3" />
                          </button>
                        </span>
                      ))}
                      <div className="inline-flex items-center gap-1">
                        <Input
                          value={bonusSkillInput}
                          onChange={(e) => setBonusSkillInput(e.target.value)}
                          onKeyDown={(e) => {
                            if (isImeSafeEnter(e)) {
                              e.preventDefault()
                              addSkillTag('bonus')
                            }
                          }}
                          placeholder="添加加分技能，回车确认"
                          className="h-7 w-40 text-[11px]"
                        />
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          onClick={() => addSkillTag('bonus')}
                          className="h-7 px-2 text-[11px]"
                        >
                          <Plus className="h-3 w-3" />
                        </Button>
                      </div>
                    </div>
                  </div>

                  <div className="flex flex-wrap items-center justify-end gap-2 pt-2 border-t border-border/50">
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={saving}
                      onClick={() => void handleSaveProfile(true)}
                      className="h-8 rounded-xl text-xs"
                    >
                      保存并重排 Markdown 正文
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      disabled={saving}
                      onClick={() => void handleSaveProfile(false)}
                      className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground text-xs px-3"
                    >
                      {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                      仅保存画像
                    </Button>
                  </div>
                </div>
              )}
            </div>
          </section>

          {/* 柔分隔 + 1B. 本版本专属打招呼精炼简介（自适应展开，告别 3 行截断滚动条） */}
          <section className="pt-5 border-t border-slate-200/75 dark:border-white/[0.08] space-y-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="text-sm font-semibold text-foreground flex items-center gap-1.5">
                <span>本版本专属「打招呼精炼简介」</span>
                <InfoTip
                  maxWidth={320}
                  content="Boss 自动打招呼或 AI 现场生成开场白时，会优先使用当前选中简历版本的这段精炼简介，避免不同方向互相覆盖。"
                />
              </div>
              <div className="flex items-center gap-2.5">
                <span className="text-[11px] text-muted-foreground tabular-nums">
                  {greetingDraft.length} / 500 字
                </span>
                <Button
                  type="button"
                  size="sm"
                  variant={greetingDirty ? 'default' : 'outline'}
                  disabled={saving || !greetingDirty}
                  onClick={() => void handleSaveGreeting()}
                  className={`h-8 rounded-xl text-xs px-3 ${
                    greetingDirty
                      ? 'bg-primary hover:bg-primary/90 text-primary-foreground'
                      : 'text-muted-foreground'
                  }`}
                >
                  {saving ? <Loader2 className="mr-1 h-3 w-3 animate-spin" /> : <Save className="mr-1 h-3 w-3" />}
                  {greetingDirty ? '保存简介' : '已同步保存'}
                </Button>
              </div>
            </div>

            <Textarea
              value={greetingDraft}
              onChange={(e) => setGreetingDraft(e.target.value)}
              maxLength={500}
              rows={5}
              placeholder="建议 150~300 字高密度第一人称自我介绍（核心技能 + 量化成果 + 求职方向），用于 Boss AI 打招呼…"
              className="min-h-[112px] [field-sizing:content] max-h-[280px] text-xs leading-6 bg-slate-50/50 dark:bg-white/[0.02] focus:bg-white dark:focus:bg-white/[0.04] privacy-mask-strong"
            />
            <div className="text-[11px] text-muted-foreground">
              保存时自动本地脱敏，不含手机号、邮箱或姓名
            </div>
          </section>
        </CardContent>
      </Card>

      {/* 3. 结构化项目块（支持新增 / 编辑 / 上下排序 / 删除） */}
      <Card>
        <CardHeader className="pb-2.5 flex flex-row items-center justify-between gap-2">
          <CardTitle className="text-sm flex items-center gap-1.5">
            <Briefcase className="h-4 w-4 text-teal-600 dark:text-teal-400" />
            <span>结构化项目块（{projects.length}）</span>
            <InfoTip
              maxWidth={340}
              content="这些项目块是「AI 岗位定制」与「Stage 3 简历精修」的真实事实锚点；支持随时新增、修正识别错误、补充量化数据或调整展示顺序。"
            />
          </CardTitle>
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={saving || addingProject}
            onClick={startAddProject}
            className="h-7 rounded-lg px-2.5 text-xs"
          >
            <Plus className="mr-1 h-3 w-3" />
            新增项目
          </Button>
        </CardHeader>
        <CardContent className="space-y-2.5">
          {addingProject && renderProjectForm()}

          {projects.length > 0 ? (
            projects.map((p, idx) =>
              editingProjIndex === idx ? (
                <div key={`edit-${idx}`}>{renderProjectForm()}</div>
              ) : (
                <div
                  key={`${p.name}-${idx}`}
                  className="group rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-3 space-y-1.5 privacy-mask-strong"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="font-semibold text-xs text-foreground">
                      {p.name}
                      {cleanProjectRoleDisplay(p.role) ? (
                        <span className="font-normal text-muted-foreground"> · {cleanProjectRoleDisplay(p.role)}</span>
                      ) : null}
                    </div>
                    <div className="flex items-center gap-1">
                      {p.period && (
                        <span className="text-[11px] text-muted-foreground tabular-nums mr-1.5">
                          {p.period}
                        </span>
                      )}
                      <button
                        type="button"
                        disabled={saving || idx === 0}
                        onClick={() => void handleMoveProject(idx, -1)}
                        className="rounded p-1 text-muted-foreground hover:text-foreground hover:bg-slate-200/60 dark:hover:bg-white/10 disabled:opacity-30"
                        title="上移"
                      >
                        <ArrowUp className="h-3 w-3" />
                      </button>
                      <button
                        type="button"
                        disabled={saving || idx === projects.length - 1}
                        onClick={() => void handleMoveProject(idx, 1)}
                        className="rounded p-1 text-muted-foreground hover:text-foreground hover:bg-slate-200/60 dark:hover:bg-white/10 disabled:opacity-30"
                        title="下移"
                      >
                        <ArrowDown className="h-3 w-3" />
                      </button>
                      <button
                        type="button"
                        disabled={saving}
                        onClick={() => startEditProject(idx)}
                        className="inline-flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[11px] text-teal-700 dark:text-teal-300 hover:bg-teal-500/10"
                        title="编辑项目块"
                      >
                        <Pencil className="h-3 w-3" />
                        编辑
                      </button>
                      <button
                        type="button"
                        disabled={saving}
                        onClick={() => void handleDeleteProject(idx)}
                        className="rounded p-1 text-muted-foreground hover:text-rose-600 hover:bg-rose-500/10"
                        title="删除项目块"
                      >
                        <Trash2 className="h-3 w-3" />
                      </button>
                    </div>
                  </div>
                  {p.techStack?.length > 0 && (
                    <div className="flex flex-wrap gap-1">
                      {p.techStack.map((t) => (
                        <span
                          key={t}
                          className="rounded bg-teal-500/10 px-1.5 py-0.2 text-[10.5px] text-teal-800 dark:text-teal-300"
                        >
                          {t}
                        </span>
                      ))}
                    </div>
                  )}
                  {p.highlights?.length > 0 && (
                    <ul className="space-y-0.5 text-[11.5px] leading-5 text-slate-700 dark:text-slate-300 list-disc pl-4">
                      {p.highlights.map((h, i) => (
                        <li key={i}>{h}</li>
                      ))}
                    </ul>
                  )}
                </div>
              )
            )
          ) : !addingProject ? (
            <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/15 p-5 text-center text-xs text-muted-foreground">
              暂无结构化项目块。点击右上角「新增项目」手动录入，或使用「AI 智能识别」自动抽取。
            </div>
          ) : null}
        </CardContent>
      </Card>
    </div>
  )
}
