'use client'

import { useEffect, useState } from 'react'
import { createPortal } from 'react-dom'
import { Briefcase, Check, Compass, FileText, Loader2, RefreshCw, Sparkles, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { API_BASE } from '@/lib/api'
import { parseTagStringCaseInsensitive } from '@/lib/tag-input'
import { ResumeSummary, formatParseModeLabel } from './resume-types'
import {
  IndustryTrackPreset,
  TRACK_COLOR_LIST,
  TrackColorKey,
  formatPlatformShort,
} from './job-track-types'

export type CreateJobTrackPayload = {
  name: string
  colorTag: TrackColorKey
  resumeId: number | null
  platforms: string[]
  searchKeywords: string[]
  industryPreset: string | null
  inheritBaseline: boolean
  applyResumeDraft: boolean
  quotaWeight: number
}

type Props = {
  open: boolean
  submitting: boolean
  resumes: ResumeSummary[]
  industryPresets: IndustryTrackPreset[]
  existingCount: number
  onClose: () => void
  onSubmit: (payload: CreateJobTrackPayload) => Promise<void>
  onTracksImported?: () => Promise<void> | void
}

type ReadyPlatformItem = {
  code: string
  name: string
  isLoggedIn: boolean
  savedSession: boolean
}

export default function CreateJobTrackModal({ open, ...props }: Props) {
  return open ? <CreateJobTrackForm {...props} /> : null
}

function CreateJobTrackForm({
  submitting,
  resumes,
  industryPresets,
  existingCount,
  onClose,
  onSubmit,
  onTracksImported,
}: Omit<Props, 'open'>) {
  const masterResumes = resumes.filter((r) => (r.resumeKind || 'MASTER').toUpperCase() !== 'TAILORED')

  const [name, setName] = useState('')
  const [colorTag, setColorTag] = useState<TrackColorKey>(
    () => TRACK_COLOR_LIST[existingCount % TRACK_COLOR_LIST.length]?.key ?? 'indigo'
  )
  const [industryPreset, setIndustryPreset] = useState<string>('GENERAL')
  const [chosenResumeId, setChosenResumeId] = useState<number | null>()
  const resumeId = chosenResumeId === undefined
    ? masterResumes[0]?.id ?? null
    : masterResumes.find((resume) => resume.id === chosenResumeId)?.id ?? null
  const [keywordsInput, setKeywordsInput] = useState('')
  const [inheritBaseline, setInheritBaseline] = useState(true)
  const [applyResumeDraft, setApplyResumeDraft] = useState(true)
  const [error, setError] = useState<string | null>(null)
  const [readyPlatforms, setReadyPlatforms] = useState<ReadyPlatformItem[]>([])
  const [importingPlatform, setImportingPlatform] = useState<string | null>(null)
  const [importNotice, setImportNotice] = useState<{ ok: boolean; text: string } | null>(null)

  useEffect(() => {
    let active = true
    const loadReadyPlatforms = async () => {
      try {
        const res = await fetch(`${API_BASE}/api/overview/summary`, { cache: 'no-store' })
        const data = await res.json().catch(() => null)
        if (!active || !res.ok || !Array.isArray(data?.platforms)) return
        const ready: ReadyPlatformItem[] = data.platforms
          .filter(
            (p: { code?: string; requiresLogin?: boolean; isLoggedIn?: boolean; savedSession?: boolean }) =>
              p?.requiresLogin !== false &&
              String(p?.code || '').toLowerCase() !== 'soe' &&
              Boolean(p?.isLoggedIn || p?.savedSession)
          )
          .map((p: { code?: string; name?: string; isLoggedIn?: boolean; savedSession?: boolean }) => ({
            code: p.code === '51job' ? 'job51' : String(p.code || '').toLowerCase(),
            name: p.name || formatPlatformShort(String(p.code || '')),
            isLoggedIn: Boolean(p.isLoggedIn),
            savedSession: Boolean(p.savedSession),
          }))
          .filter((p: ReadyPlatformItem) => Boolean(p.code))
        setReadyPlatforms(ready)
      } catch {
        // 忽略探测异常
      }
    }
    void loadReadyPlatforms()
    return () => {
      active = false
    }
  }, [])

  const handleImportFromPlatform = async (platformCode: string) => {
    if (importingPlatform || submitting) return
    setImportingPlatform(platformCode)
    setImportNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/platforms/${platformCode}/expectations/detect`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      const status = data?.syncState?.lastStatus
      const detectedCount = Number(data?.syncState?.detectedCount ?? 0)
      if (res.ok && !data?.skipped && (status === 'SUCCESS' || status === 'EMPTY')) {
        if (detectedCount > 0) await onTracksImported?.()
        setImportNotice({
          ok: true,
          text:
            detectedCount > 0
              ? data.message || `已从 ${formatPlatformShort(platformCode)} 导入 ${detectedCount} 个自选方向，可直接关闭本弹窗查看`
              : `${formatPlatformShort(platformCode)} 暂未读取到自选方向，可在下方手动新建`,
        })
      } else {
        setImportNotice({
          ok: false,
          text: data.message || `从 ${formatPlatformShort(platformCode)} 同步自选方向失败，请确认登录态后重试`,
        })
      }
    } catch {
      setImportNotice({ ok: false, text: '同步平台自选方向失败，请检查后端连接' })
    } finally {
      setImportingPlatform(null)
    }
  }

  const handleSelectPreset = (preset: IndustryTrackPreset) => {
    setIndustryPreset(preset.code)
    if (!keywordsInput.trim() && preset.suggestedRoles.length > 0) {
      setKeywordsInput(preset.suggestedRoles.slice(0, 3).join('、'))
    }
    if (!name.trim() && preset.code === 'FRESH_GRAD') {
      setName('应届校招方向')
    }
  }

  const handleCreate = async () => {
    if (submitting || importingPlatform) return
    const trimmedName = name.trim()
    if (!trimmedName) {
      setError('请填写求职岗位名称（例如：AI产品经理、电商运营、校招管培生）')
      return
    }
    setError(null)
    const parsedKeywords = parseTagStringCaseInsensitive(keywordsInput)
    await onSubmit({
      name: trimmedName,
      colorTag,
      resumeId,
      platforms: [],
      searchKeywords: parsedKeywords.length > 0 ? parsedKeywords : [trimmedName],
      industryPreset: industryPreset || null,
      inheritBaseline,
      applyResumeDraft: Boolean(resumeId && applyResumeDraft),
      quotaWeight: 1,
    })
  }

  useEffect(() => {
    const handleEsc = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !submitting && !importingPlatform) {
        event.preventDefault()
        onClose()
      }
    }
    window.addEventListener('keydown', handleEsc)
    return () => window.removeEventListener('keydown', handleEsc)
  }, [submitting, importingPlatform, onClose])

  if (typeof document === 'undefined') return null

  return createPortal(
    <div
      className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-label="新建求职岗位"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !submitting && !importingPlatform) onClose()
      }}
    >
      <div
        className="celadon-corners w-full max-w-2xl max-h-[90vh] overflow-y-auto rounded-2xl border border-[#d7e0ec] dark:border-white/[0.12] bg-white dark:bg-[#171d29] shadow-2xl animate-in zoom-in-95 duration-150"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="sticky top-0 z-10 flex items-center justify-between gap-3 border-b border-slate-200/80 dark:border-neutral-800 bg-white/95 dark:bg-neutral-950/95 backdrop-blur px-5 py-3.5">
          <div className="flex items-center gap-2">
            <div className="flex h-8 w-8 items-center justify-center rounded-xl bg-teal-600 text-white">
              <Briefcase className="h-4 w-4" />
            </div>
            <div>
              <h2 className="text-sm font-semibold text-foreground">新建求职岗位</h2>
              <p className="text-[11px] text-muted-foreground">
                30 秒配置新求职方向，自动继承通用个人设置并独立绑定简历
              </p>
            </div>
          </div>
          <button
            type="button"
            onClick={onClose}
            disabled={submitting || Boolean(importingPlatform)}
            className="rounded-full p-1.5 text-muted-foreground hover:bg-slate-100 dark:hover:bg-neutral-800 disabled:opacity-40"
            aria-label="关闭弹窗"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="p-5 space-y-5">
          {readyPlatforms.length > 0 && (
            <div className="rounded-xl border border-[#00BEBD]/30 bg-[#00BEBD]/[0.05] px-3.5 py-3 space-y-2">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
                  <Compass className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                  <span>从已登录平台一键导入自选方向（10 秒冷启动）</span>
                </div>
                <span className="text-[10.5px] text-muted-foreground">单向只读 · 同名自动合并</span>
              </div>
              <div className="flex flex-wrap items-center gap-1.5">
                {readyPlatforms.map((p) => {
                  const busy = importingPlatform === p.code
                  return (
                    <Button
                      key={p.code}
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={Boolean(importingPlatform) || submitting}
                      onClick={() => void handleImportFromPlatform(p.code)}
                      className="h-7 rounded-lg px-2.5 text-xs gap-1.5 bg-white/90 dark:bg-[#111827]/90"
                    >
                      {busy ? (
                        <Loader2 className="h-3 w-3 animate-spin text-teal-600" />
                      ) : (
                        <PlatformBrandLogo platform={p.code} className="h-3.5 w-3.5 rounded-[3px] shrink-0" />
                      )}
                      <span>{busy ? `同步 ${p.name} 中…` : `导入 ${p.name}`}</span>
                      {!busy && <RefreshCw className="h-3 w-3 text-muted-foreground" />}
                    </Button>
                  )
                })}
              </div>
              {importNotice && (
                <div
                  className={`rounded-lg border px-2.5 py-1.5 text-[11.5px] ${
                    importNotice.ok
                      ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                      : 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
                  }`}
                >
                  {importNotice.text}
                </div>
              )}
            </div>
          )}

          {error && (
            <div className="rounded-xl border border-rose-500/35 bg-rose-500/10 px-3.5 py-2 text-xs text-rose-700 dark:text-rose-300">
              {error}
            </div>
          )}

          {/* 1. 岗位名 + 色标 */}
          <div className="grid grid-cols-1 sm:grid-cols-3 gap-4 items-end">
            <div className="sm:col-span-2 space-y-1.5">
              <Label className="text-xs font-semibold">
                求职岗位名称 <span className="text-rose-500">*</span>
              </Label>
              <Input
                value={name}
                onChange={(e) => setName(e.target.value)}
                placeholder="例如：AI产品经理 / 电商运营 / 校招管培生"
                maxLength={36}
              />
            </div>
            <div className="space-y-1.5">
              <Label className="text-xs font-semibold">胶囊标识色</Label>
              <div className="flex items-center gap-2 h-10">
                {TRACK_COLOR_LIST.map((c) => {
                  const active = colorTag === c.key
                  return (
                    <button
                      key={c.key}
                      type="button"
                      onClick={() => setColorTag(c.key)}
                      title={c.label}
                      className={`flex h-7 w-7 items-center justify-center rounded-full border-2 transition-transform ${
                        active ? 'scale-110 border-foreground' : 'border-transparent hover:scale-105'
                      }`}
                    >
                      <span className={`h-5 w-5 rounded-full ${c.dot} flex items-center justify-center text-white`}>
                        {active && <Check className="h-3 w-3" />}
                      </span>
                    </button>
                  )
                })}
              </div>
            </div>
          </div>

          {/* 2. 行业 / 人群快捷冷启动模板 */}
          {industryPresets.length > 0 && (
            <div className="space-y-2">
              <div className="flex items-center justify-between">
                <Label className="text-xs font-semibold">行业 / 人群快捷模板（自动预填常见技能与避坑排雷词）</Label>
                <span className="text-[11px] text-muted-foreground">后续可随时自由修改</span>
              </div>
              <div className="grid grid-cols-2 sm:grid-cols-3 gap-2">
                {industryPresets.map((preset) => {
                  const active = industryPreset === preset.code
                  return (
                    <button
                      key={preset.code}
                      type="button"
                      onClick={() => handleSelectPreset(preset)}
                      className={`rounded-xl border px-3 py-2 text-left transition-all ${
                        active
                          ? 'border-teal-500 bg-teal-500/10 shadow-xs'
                          : 'border-slate-200 dark:border-neutral-800 hover:border-teal-400/60'
                      }`}
                    >
                      <div className="flex items-center justify-between gap-1">
                        <span className="text-xs font-semibold text-foreground truncate">{preset.name}</span>
                        <span className="rounded bg-slate-100 dark:bg-neutral-800 px-1.5 py-0.5 text-[10px] text-muted-foreground shrink-0">
                          {preset.crowdTag}
                        </span>
                      </div>
                      <p className="mt-0.5 text-[11px] text-muted-foreground line-clamp-2">
                        {preset.description}
                      </p>
                    </button>
                  )
                })}
              </div>
            </div>
          )}

          {/* 3. 搜索关键词 */}
          <div className="space-y-1.5">
            <Label className="text-xs font-semibold">抓取搜索关键词（逗号或顿号分隔，留空默认使用岗位名称）</Label>
            <Input
              value={keywordsInput}
              onChange={(e) => setKeywordsInput(e.target.value)}
              placeholder="如：AI产品经理、大模型产品、AIGC产品"
            />
          </div>

          {/* 4. 绑定简历母版 */}
          <div className="space-y-2 rounded-xl border border-teal-500/20 bg-teal-500/[0.03] p-3.5">
            <div className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
              <FileText className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
              <span>绑定专属简历母版（投递与 AI 研判自动路由此简历，绝不串发）</span>
            </div>
            <select
              value={resumeId ?? ''}
              onChange={(e) => setChosenResumeId(e.target.value ? Number(e.target.value) : null)}
              className="h-9 w-full rounded-xl border border-slate-200 dark:border-neutral-700 bg-white dark:bg-neutral-900 px-3 text-xs font-medium text-foreground outline-none focus:border-teal-500 privacy-mask-strong"
            >
              <option value="">暂不指定（沿用全局默认简历）</option>
              {masterResumes.map((r) => (
                <option key={r.id} value={r.id}>
                  {r.title || r.fileName}（{r.fileExt.toUpperCase()} · {formatParseModeLabel(r.parseMode, r.extractionStatus)}）
                </option>
              ))}
            </select>
            {resumeId && (
              <label className="flex items-center gap-2 text-xs text-muted-foreground cursor-pointer select-none">
                <input
                  type="checkbox"
                  checked={applyResumeDraft}
                  onChange={(e) => setApplyResumeDraft(e.target.checked)}
                  className="h-3.5 w-3.5 accent-teal-600"
                />
                <span>自动导入该简历的脱敏履历、识别技能与常驻城市作为初始画像</span>
              </label>
            )}
          </div>

          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.03] px-3.5 py-2.5 text-[11.5px] text-muted-foreground">
            新建方向将作为「纯关键词搜索」方向保存；创建完成后，请前往左侧对应招聘平台的「平台配置」中按需开启采集。
          </div>

          <label className="flex items-center gap-2 rounded-xl border border-slate-200/80 dark:border-neutral-800 px-3.5 py-2.5 text-xs text-foreground/85 cursor-pointer select-none">
            <input
              type="checkbox"
              checked={inheritBaseline}
              onChange={(e) => setInheritBaseline(e.target.checked)}
              className="h-3.5 w-3.5 accent-teal-600"
            />
            <span>自动继承通用个人设置（本人学历、常驻城市、办公偏好与通用避坑红线）</span>
          </label>
        </div>

        <div className="sticky bottom-0 flex items-center justify-end gap-2 border-t border-slate-200/80 dark:border-neutral-800 bg-white/95 dark:bg-neutral-950/95 px-5 py-3.5">
          <Button type="button" variant="outline" size="sm" onClick={onClose} disabled={submitting || Boolean(importingPlatform)} className="rounded-full px-4">
            取消
          </Button>
          <Button
            type="button"
            size="sm"
            onClick={() => void handleCreate()}
            disabled={submitting || Boolean(importingPlatform)}
            className="rounded-full bg-teal-600 hover:bg-teal-700 text-white px-5"
          >
            {submitting ? (
              <>
                <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                创建并初始化评分中...
              </>
            ) : (
              <>
                <Sparkles className="mr-1.5 h-3.5 w-3.5" />
                创建求职岗位
              </>
            )}
          </Button>
        </div>
      </div>
    </div>,
    document.body
  )
}
