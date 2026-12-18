'use client'

import { useEffect, useRef, useState } from 'react'
import Link from 'next/link'
import {
  ArrowUpRight,
  Copy,
  FileText,
  Loader2,
  MoreHorizontal,
  Pencil,
  Power,
  Search,
  Sparkles,
  Star,
} from 'lucide-react'
import DeleteTrackAction from './DeleteTrackAction'
import { Button } from '@/components/ui/button'
import { Select } from '@/components/ui/select'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { ResumeSummary, formatParseModeLabel } from './resume-types'
import {
  JobTrack,
  TRACK_PLATFORM_OPTIONS,
  formatPlatformLabel,
  formatPlatformShort,
  getPlatformConfigHref,
  normalizePlatformCode,
  summarizeTrackSource,
} from './job-track-types'

export type TrackMetaDraft = {
  name: string
  colorTag: string
  resumeId: number | null
  sayHiOverride: string
}

type Props = {
  track: JobTrack
  trackCount: number
  resumes: ResumeSummary[]
  resumeId: number | null
  busyAction?: string | null
  loadingResumeDraft: boolean
  onChangeResumeId: (resumeId: number | null) => void
  onOpenRename: () => void
  onOpenResumeReview: (resumeId: number) => void
  onDuplicateTrack: (track: JobTrack) => void
  onSetDefaultTrack: (track: JobTrack) => void
  onToggleEnabled: (track: JobTrack) => void
  onDeleteTrack: (track: JobTrack) => void
}

/**
 * 顶部一体头卡的第二行：
 * - 左侧只读展示当前方向的「来源身份」（平台自选职位 vs 纯关键词搜索）与「已开启采集平台」快捷跳转；
 * - 右侧聚焦简历母版绑定、从简历自动填充与更多方向操作（采集开关统一收口在各招聘平台「平台配置」中管理）。
 */
export default function TrackBindingBar({
  track,
  trackCount,
  resumes,
  resumeId,
  busyAction,
  loadingResumeDraft,
  onChangeResumeId,
  onOpenRename,
  onOpenResumeReview,
  onDuplicateTrack,
  onSetDefaultTrack,
  onToggleEnabled,
  onDeleteTrack,
}: Props) {
  const { privacyMode } = usePrivacy()
  const masterResumes = resumes.filter((r) => (r.resumeKind || 'MASTER').toUpperCase() !== 'TAILORED')
  const [showActionsMenu, setShowActionsMenu] = useState(false)
  const menuRef = useRef<HTMLDivElement>(null)

  useEffect(() => {
    setShowActionsMenu(false)
  }, [track.id])

  useEffect(() => {
    if (!showActionsMenu) return
    const handleOutside = (e: MouseEvent) => {
      if (!menuRef.current?.contains(e.target as Node)) {
        setShowActionsMenu(false)
      }
    }
    document.addEventListener('mousedown', handleOutside)
    return () => document.removeEventListener('mousedown', handleOutside)
  }, [showActionsMenu])

  const selectedResume = masterResumes.find((r) => r.id === resumeId) ?? null
  const defaultMasterResume =
    masterResumes.find((r) => r.active && r.extractionStatus === 'OK') ??
    masterResumes.find((r) => r.extractionStatus === 'OK') ??
    null
  const fillableResume =
    selectedResume && selectedResume.extractionStatus === 'OK'
      ? selectedResume
      : selectedResume == null
      ? defaultMasterResume
      : null
  const fillingFromGlobalDefault = selectedResume == null && fillableResume != null
  const source = summarizeTrackSource(track)

  const activePlatformCodes = TRACK_PLATFORM_OPTIONS
    .map((p) => p.code)
    .filter((code) => (track.platforms || []).some((raw) => normalizePlatformCode(raw) === code))

  const expectationDetailText = source.activeExpectations
    .map((item) => {
      const parts = [
        formatPlatformLabel(item.platform),
        item.positionName || item.expectLabel || '',
        item.cityName || '',
        !privacyMode && item.salaryDesc ? item.salaryDesc : '',
      ].filter(Boolean)
      return parts.join(' · ')
    })
    .filter(Boolean)
    .join('；')

  const sourceTipContent =
    source.kind === 'platform_synced'
      ? `同步自平台自选求职期望（${expectationDetailText || source.badgeLabel}）。在对应平台优先抓取平台自选推荐流，下方关键词用于扩展补搜与其他平台搜索；各平台采集开关请前往左侧对应招聘平台的「平台配置」统一管理。`
      : source.kind === 'platform_removed'
      ? `原同步自 ${source.sourcePlatforms.map(formatPlatformLabel).join(' / ')} 自选求职期望，但原平台已删除该期望（本地画像与历史岗位已保留），当前将按下方搜索关键词采集。`
      : '择栖自定义求职方向，未绑定平台自选职位；各招聘平台将按下方填写的搜索关键词、城市与薪资筛选条件采集。采集开关请前往左侧对应招聘平台的「平台配置」统一管理。'

  return (
    <div className="flex flex-wrap xl:flex-nowrap items-center justify-between gap-x-3 gap-y-2 border-t border-slate-100 dark:border-white/[0.08] bg-slate-50/55 dark:bg-white/[0.015] px-4 py-2 rounded-b-2xl min-h-[44px]">
      {/* 左侧：只读方向来源标识 + 当前已开采集平台直达（采集总控归属各招聘平台页） */}
      <div className="flex flex-wrap items-center gap-2 min-w-0">
        <div className="inline-flex items-center gap-1.5 shrink-0">
          <span
            title={source.badgeLabel}
            className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[11px] font-medium whitespace-nowrap ${
              source.kind === 'platform_synced'
                ? 'border-[#00BEBD]/35 bg-[#00BEBD]/10 text-[#007a79] dark:text-[#2dd4bf]'
                : source.kind === 'platform_removed'
                ? 'border-amber-400/40 bg-amber-500/10 text-amber-800 dark:text-amber-300'
                : 'border-slate-200/90 dark:border-white/15 bg-white dark:bg-white/[0.05] text-foreground/80'
            }`}
          >
            {source.kind === 'platform_synced' ? (
              <span className="inline-flex items-center gap-0.5 shrink-0">
                {source.sourcePlatforms.map((plat) => (
                  <PlatformBrandLogo
                    key={plat}
                    platform={plat}
                    className="h-3.5 w-3.5 rounded-[3px] shrink-0"
                  />
                ))}
              </span>
            ) : (
              <Search className="h-3 w-3 shrink-0 text-muted-foreground" />
            )}
            <span>{source.kind === 'platform_synced' ? '自选职位' : source.badgeLabel}</span>
          </span>
          <InfoTip maxWidth={360} content={sourceTipContent} />
        </div>

        <div className="hidden sm:block h-3.5 w-px bg-slate-200 dark:bg-white/15 shrink-0" />

        {!track.enabled ? (
          <Tooltip content="该方向已被全局暂停，暂不参与各平台采集；可在右侧「更多」菜单恢复">
            <span className="inline-flex items-center rounded-full bg-amber-500/12 text-amber-800 dark:text-amber-300 px-2 py-0.5 text-[11px] font-medium whitespace-nowrap">
              已暂停采集
            </span>
          </Tooltip>
        ) : activePlatformCodes.length > 0 ? (
          <div className="flex flex-wrap items-center gap-1 min-w-0">
            <span className="text-[11px] text-muted-foreground whitespace-nowrap shrink-0">已开采集</span>
            {activePlatformCodes.map((code) => (
              <Tooltip
                key={code}
                content={`已在 ${formatPlatformLabel(code)} 开启此方向采集 · 点击前往该平台「平台配置」统一开关或单扫`}
              >
                <Link
                  href={getPlatformConfigHref(code)}
                  className="inline-flex items-center gap-1 rounded-full border border-slate-200/85 dark:border-white/12 bg-white/85 dark:bg-white/[0.04] pl-1.5 pr-2 py-0.5 text-[11px] font-medium text-foreground/80 hover:border-teal-500/50 hover:text-teal-700 dark:hover:text-teal-300 transition-colors whitespace-nowrap"
                >
                  <PlatformBrandLogo platform={code} className="h-3.5 w-3.5 rounded-[3px] shrink-0" />
                  <span>{formatPlatformShort(code)}</span>
                  <ArrowUpRight className="h-2.5 w-2.5 opacity-65" />
                </Link>
              </Tooltip>
            ))}
          </div>
        ) : (
          <div className="inline-flex items-center gap-1 text-[11px] text-muted-foreground whitespace-nowrap">
            <span>暂未开启平台采集</span>
            <InfoTip
              maxWidth={320}
              content="各招聘平台的采集开关统一在左侧对应平台的「平台配置」中管理；前往对应平台开启本方向后即可参与采集。"
            />
          </div>
        )}
      </div>

      {/* 右侧：简历母版 + 从简历填充 + 更多操作（窄屏时自然折到第二行右对齐，绝不与左侧重叠） */}
      <div className="flex items-center justify-end gap-1.5 min-w-0 w-full xl:w-auto xl:flex-1 flex-nowrap">
        <div className="flex items-center justify-end gap-1.5 min-w-0 flex-1">
          <FileText className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400 shrink-0" />
          {masterResumes.length > 0 ? (
            <div className="w-full min-w-[140px] max-w-[240px] xl:max-w-[260px]">
              <Select
                aria-label="绑定简历母版"
                value={resumeId != null ? String(resumeId) : ''}
                onChange={(e) => onChangeResumeId(e.target.value ? Number(e.target.value) : null)}
                className="h-7 rounded-lg border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 px-2.5 pr-7 text-xs font-medium text-foreground bg-[length:14px_14px] bg-[position:right_7px_center] privacy-mask-strong"
                menuClassName="privacy-mask-strong"
              >
                <option value="">跟随全局默认简历</option>
                {masterResumes.map((r) => (
                  <option key={r.id} value={String(r.id)}>
                    {r.title || r.fileName}（{r.fileExt.toUpperCase()} · {formatParseModeLabel(r.parseMode, r.extractionStatus)}）
                  </option>
                ))}
              </Select>
            </div>
          ) : (
            <Link
              href="/resumes"
              className="text-xs font-medium text-teal-700 dark:text-teal-300 hover:underline whitespace-nowrap shrink-0"
            >
              去上传简历
            </Link>
          )}
          <InfoTip content="打招呼与发图片简历时优先使用本岗位绑定的简历母版，保证不同求职方向不会发错版本。" />
        </div>

        {fillableResume && (
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={loadingResumeDraft}
            onClick={() => onOpenResumeReview(fillableResume.id)}
            title={
              fillingFromGlobalDefault
                ? '从全局默认母版简历自动提取并填充本方向技能与经历'
                : '从已绑定简历自动提取并填充岗位技能与背景'
            }
            className="h-7 rounded-lg px-2 xl:px-2.5 text-[11px] border-emerald-500/40 text-emerald-700 dark:text-emerald-300 bg-white dark:bg-white/5 hover:bg-emerald-500/10 whitespace-nowrap shrink-0"
          >
            {loadingResumeDraft ? (
              <Loader2 className="mr-1 h-3 w-3 animate-spin" />
            ) : (
              <Sparkles className="mr-1 h-3 w-3" />
            )}
            <span className="hidden xl:inline">
              {fillingFromGlobalDefault ? '从默认简历填充' : '从简历自动填充'}
            </span>
            <span className="xl:hidden">简历填充</span>
          </Button>
        )}

        <div ref={menuRef} className="relative shrink-0">
          <button
            type="button"
            disabled={Boolean(busyAction)}
            onClick={() => setShowActionsMenu((v) => !v)}
            aria-label="更多岗位操作"
            className="inline-flex h-7 w-7 items-center justify-center rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-muted-foreground hover:text-foreground hover:border-slate-300 transition-colors"
          >
            <MoreHorizontal className="h-4 w-4" />
          </button>
          {showActionsMenu && (
            <div className="absolute right-0 top-8 z-40 w-44 rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-[#1a2130] shadow-xl p-1 space-y-0.5 text-xs">
              <button
                type="button"
                onClick={() => {
                  setShowActionsMenu(false)
                  onOpenRename()
                }}
                className="w-full flex items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-foreground hover:bg-slate-100 dark:hover:bg-white/10"
              >
                <Pencil className="h-3.5 w-3.5 text-muted-foreground" />
                <span>重命名 / 换色标</span>
              </button>
              <Link
                href="/resumes"
                onClick={() => setShowActionsMenu(false)}
                className="w-full flex items-center justify-between gap-2 rounded-lg px-2.5 py-1.5 text-left text-foreground hover:bg-slate-100 dark:hover:bg-white/10"
              >
                <span className="inline-flex items-center gap-2">
                  <FileText className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                  <span>前往简历中心</span>
                </span>
                <ArrowUpRight className="h-3 w-3 text-muted-foreground" />
              </Link>
              <div className="my-0.5 border-t border-slate-100 dark:border-white/10" />
              <button
                type="button"
                onClick={() => {
                  setShowActionsMenu(false)
                  onDuplicateTrack(track)
                }}
                className="w-full flex items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-foreground hover:bg-slate-100 dark:hover:bg-white/10"
              >
                <Copy className="h-3.5 w-3.5 text-muted-foreground" />
                <span>快速复制方向</span>
              </button>
              {!track.isDefault && (
                <button
                  type="button"
                  onClick={() => {
                    setShowActionsMenu(false)
                    onSetDefaultTrack(track)
                  }}
                  className="w-full flex items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-foreground hover:bg-slate-100 dark:hover:bg-white/10"
                >
                  <Star className="h-3.5 w-3.5 text-amber-500" />
                  <span>设为默认主岗</span>
                </button>
              )}
              <button
                type="button"
                onClick={() => {
                  setShowActionsMenu(false)
                  onToggleEnabled(track)
                }}
                className="w-full flex items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-foreground hover:bg-slate-100 dark:hover:bg-white/10"
              >
                <Power className={`h-3.5 w-3.5 ${track.enabled ? 'text-amber-600' : 'text-emerald-600'}`} />
                <span>{track.enabled ? '暂停自动轮转' : '恢复自动轮转'}</span>
              </button>
              {trackCount > 1 && (
                <div className="pt-0.5 mt-0.5 border-t border-slate-100 dark:border-white/10">
                  <DeleteTrackAction
                    onClick={() => {
                      setShowActionsMenu(false)
                      onDeleteTrack(track)
                    }}
                  />
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  )
}
