'use client'

import { useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { AlertTriangle, Copy, FileText, Info, Loader2, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { SearchableCitySelect } from '@/app/components/CityDistrictPicker'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { isImeSafeEnter } from '@/lib/utils'
import { ResumeSummary, formatParseModeLabel } from './resume-types'
import {
  JobTrack,
  TRACK_PLATFORM_OPTIONS,
  formatPlatformShort,
  normalizePlatformCode,
} from './job-track-types'

export type DuplicateJobTrackPayload = {
  name: string
  homeCity?: string
  searchKeywords?: string[]
  overrideSalary?: boolean
  expectedSalaryMinK?: number | null
  expectedSalaryMaxK?: number | null
  hardFloorSalaryK?: number | null
  resumeId?: number | null
  clearResume?: boolean
  inheritPlatforms: boolean
}

export type DuplicateSourceProfileSnapshot = {
  homeCity: string
  preferredDistricts: string[]
  targetRoles: string[]
  expectedSalaryMinK: number | null
  expectedSalaryMaxK: number | null
  hardFloorSalaryK: number | null
}

type Props = {
  open: boolean
  submitting: boolean
  /** 服务端已保存的原方向配置（未勾选「保存前先保存」时以此为唯一基线） */
  sourceTrack: JobTrack | null
  sourceProfile: DuplicateSourceProfileSnapshot | null
  /** 当前页面尚未保存的草稿配置（勾选「复制前先保存」时以此为基线） */
  draftTrack?: JobTrack | null
  draftProfile?: DuplicateSourceProfileSnapshot | null
  cities: string[]
  resumes: ResumeSummary[]
  initialFocus?: 'name' | 'city'
  hasUnsavedChanges?: boolean
  onSaveBeforeDuplicate?: () => Promise<boolean>
  onClose: () => void
  onSubmit: (trackId: number, payload: DuplicateJobTrackPayload) => Promise<string | null>
}

function stripCitySuffix(city: string): string {
  const t = (city || '').trim()
  if (t === '全国' || t === '不限') return '全国'
  if (t.endsWith('市') && t.length > 1) return t.slice(0, -1)
  return t
}

function isSameCity(a: string, b: string): boolean {
  return stripCitySuffix(a).toLowerCase() === stripCitySuffix(b).toLowerCase()
}

function escapeRegExp(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

function suggestDuplicatedName(sourceName: string, sourceCity: string, targetCity: string): string {
  const rawBase = (sourceName || '').trim() || '求职方向'
  const cleanTarget = stripCitySuffix(targetCity)
  if (!cleanTarget || isSameCity(sourceCity, targetCity)) {
    const suffix = '（副本）'
    return rawBase.length + suffix.length > 32
      ? `${rawBase.slice(0, Math.max(4, 32 - suffix.length))}${suffix}`
      : `${rawBase}${suffix}`
  }

  let base = rawBase
  const oldCityShort = stripCitySuffix(sourceCity)
  if (oldCityShort) {
    const re = new RegExp(`(?:[\\s·•・\\-_/]+|[（(])${escapeRegExp(oldCityShort)}市?[）)]?$`)
    const stripped = base.replace(re, '').trim()
    if (stripped) base = stripped
  }
  const maxBaseLen = Math.max(4, 32 - 1 - cleanTarget.length)
  const clipped = base.length > maxBaseLen ? base.slice(0, maxBaseLen) : base
  return `${clipped}·${cleanTarget}`
}

export default function DuplicateJobTrackModal({ open, sourceTrack, sourceProfile, ...rest }: Props) {
  if (!open || !sourceTrack || !sourceProfile) return null
  return (
    <DuplicateJobTrackForm
      key={`${sourceTrack.id}:${rest.initialFocus || 'name'}`}
      sourceTrack={sourceTrack}
      sourceProfile={sourceProfile}
      {...rest}
    />
  )
}

function DuplicateJobTrackForm({
  submitting,
  sourceTrack,
  sourceProfile,
  draftTrack,
  draftProfile,
  cities,
  resumes,
  initialFocus = 'name',
  hasUnsavedChanges = false,
  onSaveBeforeDuplicate,
  onClose,
  onSubmit,
}: Omit<Props, 'open'> & { sourceTrack: JobTrack; sourceProfile: DuplicateSourceProfileSnapshot }) {
  const masterResumes = useMemo(
    () => resumes.filter((r) => (r.resumeKind || 'MASTER').toUpperCase() !== 'TAILORED'),
    [resumes]
  )

  const [saveBeforeDuplicate, setSaveBeforeDuplicate] = useState(true)
  const useDraftBaseline = Boolean(hasUnsavedChanges && saveBeforeDuplicate)
  const activeTrack = useDraftBaseline && draftTrack ? draftTrack : sourceTrack
  const activeProfile = useDraftBaseline && draftProfile ? draftProfile : sourceProfile

  const baselineCity = (activeProfile.homeCity || activeTrack.homeCity || '').trim()
  const baselineKeywords = useMemo(() => {
    const fromProfile = Array.isArray(activeProfile.targetRoles)
      ? activeProfile.targetRoles.filter(Boolean)
      : []
    const fromTrack = Array.isArray(activeTrack.searchKeywords)
      ? activeTrack.searchKeywords.filter(Boolean)
      : []
    if (useDraftBaseline) {
      return fromProfile.length > 0 ? fromProfile : fromTrack
    }
    return fromTrack.length > 0 ? fromTrack : fromProfile
  }, [activeProfile.targetRoles, activeTrack.searchKeywords, useDraftBaseline])

  const baselineResumeId = useMemo(() => {
    const raw = activeTrack.resumeId ?? null
    return raw != null && masterResumes.some((r) => r.id === raw) ? raw : null
  }, [activeTrack.resumeId, masterResumes])

  const inheritedPlatformCodes = useMemo(
    () =>
      TRACK_PLATFORM_OPTIONS.map((p) => p.code).filter((code) =>
        (activeTrack.platforms || []).some((raw) => normalizePlatformCode(raw) === code)
      ),
    [activeTrack.platforms]
  )

  // 仅记录用户在弹窗内主动微调过的字段；未动过的字段严格跟随 activeBaseline（并在提交时省略，直接由后端继承最新保存值）
  const [cityOverride, setCityOverride] = useState<string | undefined>(undefined)
  const [nameOverride, setNameOverride] = useState<string | undefined>(undefined)
  const [keywordsOverride, setKeywordsOverride] = useState<string | undefined>(undefined)
  const [salaryMinOverride, setSalaryMinOverride] = useState<string | undefined>(undefined)
  const [salaryMaxOverride, setSalaryMaxOverride] = useState<string | undefined>(undefined)
  const [hardFloorOverride, setHardFloorOverride] = useState<string | undefined>(undefined)
  const [resumeIdOverride, setResumeIdOverride] = useState<number | null | undefined>(undefined)

  const [inheritPlatforms, setInheritPlatforms] = useState(true)
  const [savingSource, setSavingSource] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const nameInputRef = useRef<HTMLInputElement | null>(null)
  const busy = submitting || savingSource

  const homeCity = cityOverride !== undefined ? cityOverride : baselineCity
  const normalizedNextCity = homeCity.trim() === '不限' ? '全国' : homeCity.trim()
  const name =
    nameOverride !== undefined
      ? nameOverride
      : suggestDuplicatedName(activeTrack.name, baselineCity, normalizedNextCity)
  const keywordsInput =
    keywordsOverride !== undefined ? keywordsOverride : baselineKeywords.join('、')
  const salaryMinInput =
    salaryMinOverride !== undefined
      ? salaryMinOverride
      : activeProfile.expectedSalaryMinK != null
      ? String(activeProfile.expectedSalaryMinK)
      : ''
  const salaryMaxInput =
    salaryMaxOverride !== undefined
      ? salaryMaxOverride
      : activeProfile.expectedSalaryMaxK != null
      ? String(activeProfile.expectedSalaryMaxK)
      : ''
  const hardFloorInput =
    hardFloorOverride !== undefined
      ? hardFloorOverride
      : activeProfile.hardFloorSalaryK != null
      ? String(activeProfile.hardFloorSalaryK)
      : ''
  const resumeId = resumeIdOverride !== undefined ? resumeIdOverride : baselineResumeId

  const cityChanged = Boolean(normalizedNextCity) && !isSameCity(baselineCity, normalizedNextCity)
  const willClearDistricts =
    activeProfile.preferredDistricts.length > 0 &&
    (cityChanged || normalizedNextCity === '全国')

  const parsedDraftKeywords = useMemo(
    () =>
      keywordsInput
        .replace(/[，、;；\n]+/g, ',')
        .split(',')
        .map((s) => s.trim())
        .filter(Boolean),
    [keywordsInput]
  )
  const keywordsChanged =
    keywordsOverride !== undefined &&
    parsedDraftKeywords.length > 0 &&
    parsedDraftKeywords.join('\u0000') !== baselineKeywords.join('\u0000')
  const resumeSourceChanged = resumeIdOverride !== undefined && resumeId !== baselineResumeId
  const willResetSayHi =
    Boolean(activeTrack.sayHiOverride?.trim()) && (resumeSourceChanged || keywordsChanged)

  useEffect(() => {
    if (initialFocus === 'name') {
      const t = window.setTimeout(() => {
        nameInputRef.current?.focus()
        nameInputRef.current?.select()
      }, 20)
      return () => window.clearTimeout(t)
    }
  }, [initialFocus])

  useEffect(() => {
    const handleEsc = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !busy) {
        event.preventDefault()
        onClose()
      }
    }
    window.addEventListener('keydown', handleEsc)
    return () => window.removeEventListener('keydown', handleEsc)
  }, [busy, onClose])

  const handleCityChange = (nextCity: string) => {
    const normalized = nextCity.trim() === '不限' ? '全国' : nextCity
    setCityOverride(normalized)
  }

  const parseOptionalPositiveInt = (raw: string): number | null => {
    const t = raw.trim()
    if (!t) return null
    const n = Number(t)
    if (!Number.isFinite(n) || n <= 0) return null
    return Math.round(n)
  }

  const handleSubmit = async () => {
    if (busy) return
    const trimmedName = name.trim()
    if (!trimmedName) {
      setError('请填写新方向名称（例如：产品经理·杭州、内容运营）')
      return
    }
    const salaryTouched =
      salaryMinOverride !== undefined ||
      salaryMaxOverride !== undefined ||
      hardFloorOverride !== undefined
    const minK = parseOptionalPositiveInt(salaryMinInput)
    const maxK = parseOptionalPositiveInt(salaryMaxInput)
    const floorK = parseOptionalPositiveInt(hardFloorInput)
    if (salaryTouched && minK != null && maxK != null && minK > maxK) {
      setError('期望薪资下限不能高于上限')
      return
    }
    setError(null)

    if (useDraftBaseline && onSaveBeforeDuplicate) {
      setSavingSource(true)
      let savedOk = false
      try {
        savedOk = await onSaveBeforeDuplicate()
      } finally {
        setSavingSource(false)
      }
      if (!savedOk) {
        setError('保存当前方向的未保存修改失败（请先检查原方向必填项或网络状态），已取消复制以免丢失编辑')
        return
      }
    }

    const payload: DuplicateJobTrackPayload = {
      name: trimmedName,
      inheritPlatforms: inheritedPlatformCodes.length > 0 ? inheritPlatforms : false,
    }
    if (cityOverride !== undefined) {
      payload.homeCity = normalizedNextCity
    }
    if (keywordsOverride !== undefined && parsedDraftKeywords.length > 0) {
      payload.searchKeywords = parsedDraftKeywords
    }
    if (salaryTouched) {
      payload.overrideSalary = true
      payload.expectedSalaryMinK = minK
      payload.expectedSalaryMaxK = maxK
      payload.hardFloorSalaryK = floorK
    }
    if (resumeIdOverride !== undefined) {
      if (resumeIdOverride === null) {
        payload.resumeId = null
        payload.clearResume = baselineResumeId !== null
      } else {
        payload.resumeId = resumeIdOverride
        payload.clearResume = false
      }
    }

    const errMsg = await onSubmit(sourceTrack.id, payload)
    if (errMsg) {
      setError(errMsg)
    }
  }

  if (typeof document === 'undefined') return null

  return createPortal(
    <div
      className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-label="快速复制求职方向"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !busy) onClose()
      }}
    >
      <div className="w-full max-w-lg rounded-2xl border border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] shadow-2xl overflow-hidden animate-in zoom-in-95 duration-150">
        {/* 顶栏 */}
        <div className="flex items-start justify-between gap-3 border-b border-slate-100 dark:border-white/10 px-5 py-3.5 bg-slate-50/70 dark:bg-white/[0.02]">
          <div className="flex items-start gap-2.5 min-w-0">
            <span className="mt-0.5 inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-teal-500/12 text-teal-700 dark:text-teal-300">
              <Copy className="h-4 w-4" />
            </span>
            <div className="min-w-0">
              <h2 className="text-sm font-bold text-foreground truncate">
                快速复制「{activeTrack.name}」
              </h2>
              <p className="mt-0.5 text-[11.5px] text-muted-foreground">
                自动继承核心技能、10 维权重、筛选条件与避坑红线，仅调整需要区分的项即可
              </p>
            </div>
          </div>
          <button
            type="button"
            disabled={busy}
            onClick={onClose}
            aria-label="关闭弹窗"
            className="inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-lg text-muted-foreground hover:bg-slate-200/70 dark:hover:bg-white/10 hover:text-foreground transition-colors"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* 表单主体 */}
        <div className="px-5 py-4 space-y-3.5 max-h-[75vh] overflow-y-auto">
          {hasUnsavedChanges && (
            <label className="flex items-start gap-2.5 rounded-xl border border-amber-500/35 bg-amber-500/[0.08] px-3 py-2.5 text-[11.5px] text-amber-950 dark:text-amber-200 cursor-pointer select-none">
              <input
                type="checkbox"
                checked={saveBeforeDuplicate}
                onChange={(e) => setSaveBeforeDuplicate(e.target.checked)}
                className="mt-0.5 h-4 w-4 shrink-0 accent-amber-600"
              />
              <div className="space-y-0.5 min-w-0">
                <div className="flex items-center gap-1 font-semibold">
                  <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-amber-600 dark:text-amber-300" />
                  <span>复制前先保存当前方向的未保存修改</span>
                </div>
                <p className="text-[11px] leading-relaxed opacity-90">
                  {saveBeforeDuplicate
                    ? '确认后将先保存原方向已修改的关键词、简历、技能与权重，再按最新配置复制，避免丢失编辑。'
                    : '已切换为上次已保存配置预览与复制；确认并切换至新方向后，原页面未保存编辑会丢失。'}
                </p>
              </div>
            </label>
          )}

          {/* 1. 名称与目标城市 */}
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <div className="space-y-1.5">
              <Label htmlFor="dup-track-name" className="text-xs font-semibold text-foreground/90">
                新方向名称 <span className="text-red-500">*</span>
              </Label>
              <Input
                ref={nameInputRef}
                id="dup-track-name"
                value={name}
                maxLength={32}
                placeholder="例如：产品经理·杭州"
                onChange={(e) => {
                  setNameOverride(e.target.value)
                  if (error) setError(null)
                }}
                onKeyDown={(e) => {
                  if (isImeSafeEnter(e)) {
                    e.preventDefault()
                    void handleSubmit()
                  }
                }}
                className="h-9 text-xs"
              />
            </div>

            <SearchableCitySelect
              value={homeCity}
              cities={cities}
              size="sm"
              label="目标城市"
              placeholder="沿用原城，或搜新城市 / 全国"
              autoFocus={initialFocus === 'city'}
              onChange={handleCityChange}
            />
          </div>

          {willClearDistricts && (
            <div className="flex items-start gap-2 rounded-xl border border-amber-500/30 bg-amber-500/[0.07] px-3 py-2 text-[11.5px] text-amber-900 dark:text-amber-200">
              <Info className="h-3.5 w-3.5 shrink-0 mt-0.5 text-amber-600 dark:text-amber-300" />
              <span>
                切换城市后将自动清空原城市商圈（{activeProfile.preferredDistricts.slice(0, 3).join('、')}
                {activeProfile.preferredDistricts.length > 3 ? ' 等' : ''}），避免跨城误加分。
              </span>
            </div>
          )}

          {/* 2. 搜索关键词 */}
          <div className="space-y-1.5">
            <div className="flex items-center justify-between gap-2">
              <Label htmlFor="dup-track-keywords" className="text-xs font-semibold text-foreground/90">
                搜索关键词 / 目标岗位
              </Label>
              <span className="text-[11px] text-muted-foreground">顿号或逗号分隔</span>
            </div>
            <Input
              id="dup-track-keywords"
              value={keywordsInput}
              onChange={(e) => setKeywordsOverride(e.target.value)}
              placeholder="例如：产品经理、AI产品经理"
              className="h-9 text-xs"
            />
            <p className="text-[11px] text-muted-foreground">
              仅换城市可保持不变；派生相近岗位（如「电商运营」→「内容运营」）可在此顺手修改。
            </p>
          </div>

          {/* 3. 期望薪资与底薪（可选微调） */}
          <div className="grid grid-cols-3 gap-2.5">
            <div className="space-y-1">
              <Label htmlFor="dup-salary-min" className="text-[11.5px] font-medium text-foreground/85">
                期望月薪下限(K)
              </Label>
              <Input
                id="dup-salary-min"
                type="number"
                min={1}
                placeholder="不限"
                value={salaryMinInput}
                onChange={(e) => {
                  setSalaryMinOverride(e.target.value)
                  if (error) setError(null)
                }}
                className="h-9 text-xs privacy-mask"
              />
            </div>
            <div className="space-y-1">
              <Label htmlFor="dup-salary-max" className="text-[11.5px] font-medium text-foreground/85">
                期望月薪上限(K)
              </Label>
              <Input
                id="dup-salary-max"
                type="number"
                min={1}
                placeholder="不限"
                value={salaryMaxInput}
                onChange={(e) => {
                  setSalaryMaxOverride(e.target.value)
                  if (error) setError(null)
                }}
                className="h-9 text-xs privacy-mask"
              />
            </div>
            <div className="space-y-1">
              <Label htmlFor="dup-salary-floor" className="text-[11.5px] font-medium text-foreground/85">
                底薪红线(K)
              </Label>
              <Input
                id="dup-salary-floor"
                type="number"
                min={1}
                placeholder="留空不触发"
                value={hardFloorInput}
                onChange={(e) => setHardFloorOverride(e.target.value)}
                className="h-9 text-xs privacy-mask"
              />
            </div>
          </div>

          {/* 4. 母版简历绑定 */}
          {masterResumes.length > 0 && (
            <div className="space-y-1.5">
              <Label htmlFor="dup-track-resume" className="text-xs font-semibold text-foreground/90 flex items-center gap-1.5">
                <FileText className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                <span>绑定简历母版</span>
              </Label>
              <Select
                id="dup-track-resume"
                value={resumeId != null ? String(resumeId) : ''}
                onChange={(e) => setResumeIdOverride(e.target.value ? Number(e.target.value) : null)}
                className="h-9 text-xs privacy-mask-strong"
                menuClassName="privacy-mask-strong"
              >
                <option value="">跟随全局默认简历</option>
                {masterResumes.map((r) => (
                  <option key={r.id} value={String(r.id)}>
                    {r.title || r.fileName}（{r.fileExt.toUpperCase()} · {formatParseModeLabel(r.parseMode, r.extractionStatus)}）
                  </option>
                ))}
              </Select>
              {resumeSourceChanged && (
                <p className="text-[11px] text-muted-foreground">
                  切换简历来源后，新方向将自动改用所选母版（或全局默认母版）的正文与简介，不再沿用原方向旧简历文本。
                </p>
              )}
            </div>
          )}

          {willResetSayHi && (
            <div className="flex items-start gap-2 rounded-xl border border-slate-200/90 dark:border-white/12 bg-slate-50/70 dark:bg-white/[0.03] px-3 py-2 text-[11px] text-muted-foreground">
              <Info className="h-3.5 w-3.5 shrink-0 mt-0.5 text-teal-600 dark:text-teal-400" />
              <span>由于修改了搜索关键词或简历来源，新方向将清空原方向的专属打招呼语覆盖，避免发错岗位话术。</span>
            </div>
          )}

          {/* 5. 采集平台承接（默认沿用原方向已开启平台，可取消） */}
          {inheritedPlatformCodes.length > 0 ? (
            <label className="flex items-start gap-2.5 rounded-xl border border-slate-200/90 dark:border-white/12 bg-slate-50/70 dark:bg-white/[0.03] px-3 py-2.5 cursor-pointer select-none">
              <input
                type="checkbox"
                checked={inheritPlatforms}
                onChange={(e) => setInheritPlatforms(e.target.checked)}
                className="mt-0.5 h-4 w-4 shrink-0 accent-teal-600"
              />
              <div className="space-y-1 min-w-0">
                <div className="flex flex-wrap items-center gap-1.5 text-xs font-medium text-foreground">
                  <span>沿用原方向已开启的采集平台</span>
                  <span className="inline-flex flex-wrap items-center gap-1">
                    {inheritedPlatformCodes.map((code) => (
                      <span
                        key={code}
                        className="inline-flex items-center gap-1 rounded-full border border-slate-200 dark:border-white/15 bg-white dark:bg-white/[0.06] pl-1 pr-1.5 py-0.5 text-[10.5px] font-medium text-foreground/85"
                      >
                        <PlatformBrandLogo platform={code} className="h-3 w-3 rounded-[2px] shrink-0" />
                        <span>{formatPlatformShort(code)}</span>
                      </span>
                    ))}
                  </span>
                </div>
                <p className="text-[11px] leading-relaxed text-muted-foreground">
                  新方向将按关键词补搜采集，不会占用原方向的平台自选期望；如希望同步平台推荐流，也可在对应招聘网站补充该城市期望。
                </p>
              </div>
            </label>
          ) : (
            <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/12 px-3 py-2 text-[11px] text-muted-foreground">
              原方向暂未开启平台采集；复制完成后可前往左侧对应招聘平台的「平台配置」按需开启。
            </div>
          )}

          {error && (
            <div className="rounded-xl border border-rose-500/35 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300">
              {error}
            </div>
          )}
        </div>

        {/* 底栏 */}
        <div className="flex items-center justify-end gap-2 border-t border-slate-100 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.015] px-5 py-3">
          <Button type="button" variant="outline" size="sm" disabled={busy} onClick={onClose}>
            取消
          </Button>
          <Button type="button" size="sm" disabled={busy || !name.trim()} onClick={() => void handleSubmit()}>
            {savingSource ? (
              <>
                <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                正在保存原方向...
              </>
            ) : submitting ? (
              <>
                <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                复制并重算评分...
              </>
            ) : (
              <>
                <Copy className="mr-1.5 h-3.5 w-3.5" />
                {useDraftBaseline ? '保存并复制' : '确认复制'}
              </>
            )}
          </Button>
        </div>
      </div>
    </div>,
    document.body
  )
}
