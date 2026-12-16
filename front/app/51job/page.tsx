'use client'

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { mergeAutoEnabledExpectFeed } from '@/lib/platforms'
import { BiRadar, BiSave, BiSlider } from 'react-icons/bi'
import { Send } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { CollapsibleSection } from '@/components/ui/collapsible-section'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Switch } from '@/components/ui/switch'
import { InfoTip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import {
  COLLECTION_LIMIT_BOUNDS,
  clampInt,
  getCollectionLimitWarnings,
  normalizeCollectionLimits,
  normalizeWaterlineLimits,
  readPlatformBudgets,
} from '@/lib/collection-limits'
import CollectionBudgetPresetsBar from '@/app/components/CollectionBudgetPresetsBar'
import PendingQueueWaterlineControl from '@/app/components/PendingQueueWaterlineControl'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { PlatformWorkbenchShell } from '@/app/components/workbench'
import ManualBatchDeliverLimitCard from '@/app/components/ManualBatchDeliverLimitCard'
import UnrestrictedPlatformLimitsCard, { usePlatformLimitsMode } from '@/app/components/UnrestrictedPlatformLimitsCard'

interface Job51Config {
  id?: number
  keywords?: string
  jobArea?: string
  salary?: string // 内部草稿统一存已选 code JSON 数组，如 ["03","04"]
  autoDeliver?: number
  monitorEnabled?: number
  monitorIntervalMinutes?: number
  monitorActiveHours?: string
  monitorMaxScan?: number
  fullMaxScan?: number
  monitorDetailClickLimit?: number
  fullDetailClickLimit?: number
  fullRefreshExisting?: number
  monitorDailyDetailLimit?: number
  monitorDetailCooldownHours?: number
  monitorRescanGrades?: string
  dailyDeliverLimit?: number
  manualBatchDeliverLimit?: number
  enableExpectFeed?: number
  enableKeywordSearch?: number
  pendingQueueLimit?: number
  pendingQueueResumeLimit?: number
}

interface Job51Option {
  name: string
  code: string
}

const MAX_SALARY_SELECTIONS = 5

const DEFAULT_JOB51_CONFIG: Job51Config = {
  keywords: '',
  jobArea: '',
  salary: '[]',
  autoDeliver: 0,
  monitorEnabled: 0,
  monitorIntervalMinutes: 30,
  monitorActiveHours: '09:00-21:00',
  monitorMaxScan: 40,
  fullMaxScan: 120,
  monitorDetailClickLimit: 25,
  fullDetailClickLimit: 60,
  fullRefreshExisting: 0,
  monitorDailyDetailLimit: 150,
  monitorDetailCooldownHours: 24,
  monitorRescanGrades: 'S,A',
  dailyDeliverLimit: 30,
  manualBatchDeliverLimit: 10,
  enableExpectFeed: 0,
  enableKeywordSearch: 1,
  pendingQueueLimit: 120,
  pendingQueueResumeLimit: 90,
}

function parseKeywordsFromDb(raw?: string): string {
  if (!raw) return ''
  const t = raw.trim()
  if (t.startsWith('[') && t.endsWith(']')) {
    try {
      const arr = JSON.parse(t)
      if (Array.isArray(arr)) return arr.map((v) => String(v ?? '').trim()).filter(Boolean).join(', ')
    } catch {
      // 兼容旧版无引号方括号格式（如 [Java, 后端]）
      return t
        .slice(1, -1)
        .replace(/，/g, ',')
        .split(',')
        .map((s) => s.trim().replace(/^["']+|["']+$/g, ''))
        .filter(Boolean)
        .join(', ')
    }
  }
  return t.replace(/，/g, ',')
}

function serializeKeywordsForDb(display?: string): string {
  const raw = (display || '').trim()
  if (!raw) return '[]'
  const tokens = raw
    .replace(/，/g, ',')
    .split(',')
    .map((s) => s.trim())
    .filter((s) => s.length > 0)
  return JSON.stringify(tokens)
}

function parseMultiTokensFromDb(raw?: string): string[] {
  if (!raw) return []
  const t = raw.trim()
  if (t.startsWith('[') && t.endsWith(']')) {
    try {
      const arr = JSON.parse(t)
      if (Array.isArray(arr)) {
        return arr.map((v) => String(v ?? '').trim()).filter(Boolean)
      }
    } catch {
      // 兼容旧版无引号方括号格式（如 [上海]）
      return t
        .slice(1, -1)
        .replace(/，/g, ',')
        .split(',')
        .map((s) => s.trim().replace(/^["']+|["']+$/g, ''))
        .filter(Boolean)
    }
  }
  return t
    .replace(/，/g, ',')
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean)
}

function normalizeLoadedConfig(
  raw: Partial<Job51Config>,
  areaOptions: Job51Option[],
  salaryOptions: Job51Option[]
): { normalized: Job51Config; selectedSalaryCodes: string[] } {
  const rawAreas = parseMultiTokensFromDb(raw.jobArea)
  const firstArea = rawAreas[0] || ''
  const matchedArea = areaOptions.find((o) => o.code === firstArea || o.name === firstArea)
  const resolvedArea = matchedArea ? matchedArea.code : firstArea

  const rawSalaries = parseMultiTokensFromDb(raw.salary)
  const salaryCodes = rawSalaries
    .map((token) => {
      const match = salaryOptions.find((o) => o.code === token || o.name === token)
      return match?.code || token
    })
    .filter(Boolean)
    .slice(0, MAX_SALARY_SELECTIONS)

  const normalized: Job51Config = {
    ...DEFAULT_JOB51_CONFIG,
    ...raw,
    keywords: parseKeywordsFromDb(raw.keywords),
    jobArea: resolvedArea,
    salary: JSON.stringify(salaryCodes),
    autoDeliver: raw.autoDeliver ?? 0,
    monitorEnabled: raw.monitorEnabled ?? 0,
    monitorIntervalMinutes: clampInt(
      raw.monitorIntervalMinutes,
      COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.default,
      COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.min,
      COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.max
    ),
    monitorActiveHours: raw.monitorActiveHours || '09:00-21:00',
    ...readPlatformBudgets(raw, true),
    monitorDetailCooldownHours: clampInt(
      raw.monitorDetailCooldownHours,
      COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.default,
      COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.min,
      COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.max
    ),
    monitorRescanGrades: raw.monitorRescanGrades || 'S,A',
    enableExpectFeed: raw.enableExpectFeed ?? 0,
    enableKeywordSearch: raw.enableKeywordSearch ?? 1,
    ...normalizeWaterlineLimits(raw.pendingQueueLimit, raw.pendingQueueResumeLimit),
  }
  return { normalized, selectedSalaryCodes: salaryCodes }
}

export default function Job51Page() {
  const { mode, unrestricted: unrestrictedLimits } = usePlatformLimitsMode()
  const allowHigherLimits = mode?.unrestricted !== false
  const [config, setConfig] = useState<Job51Config>(DEFAULT_JOB51_CONFIG)
  // 独立记录后端已持久化的生效配置，杜绝未保存草稿导致顶栏模式错位
  const [savedConfig, setSavedConfig] = useState<Job51Config>(DEFAULT_JOB51_CONFIG)
  const savedExpectFeedRef = useRef(savedConfig.enableExpectFeed)
  const [areaOptions, setAreaOptions] = useState<Job51Option[]>([])
  const [salaryOptions, setSalaryOptions] = useState<Job51Option[]>([])
  const [selectedSalaries, setSelectedSalaries] = useState<string[]>([])
  const [loadingConfig, setLoadingConfig] = useState(true)
  const [configLoaded, setConfigLoaded] = useState(false)
  const [configLoadError, setConfigLoadError] = useState<string | null>(null)
  const [configSavedSeq, setConfigSavedSeq] = useState(0)
  const [savingConfig, setSavingConfig] = useState(false)
  const [showMonitorAdvanced, setShowMonitorAdvanced] = useState(false)
  const [configFeedback, setConfigFeedback] = useState<{ success: boolean; text: string } | null>(null)

  const hasUnsavedChanges = useMemo(
    () => configLoaded && JSON.stringify(config) !== JSON.stringify(savedConfig),
    [config, savedConfig, configLoaded]
  )

  const fetchConfig = useCallback(async (signal?: AbortSignal, limitsOnly = false) => {
    try {
      setConfigLoadError(null)
      const res = await fetch(`${API_BASE}/api/51job/config`, { cache: 'no-store', signal })
      if (signal?.aborted) return false
      if (!res.ok) {
        setConfigLoadError(`读取 51job 配置失败（HTTP ${res.status}），为防止误覆盖旧配置已禁用保存，请点击重试`)
        return false
      }
      const data = await res.json()
      if (signal?.aborted) return false
      const areas: Job51Option[] = Array.isArray(data.options?.jobArea) ? data.options.jobArea : []
      const salaries: Job51Option[] = Array.isArray(data.options?.salary) ? data.options.salary : []
      setAreaOptions(areas)
      setSalaryOptions(salaries)
      if (data.config) {
        if (limitsOnly) {
          const budgets = readPlatformBudgets(data.config, true)
          setConfig((prev) => ({ ...prev, ...budgets }))
          setSavedConfig((prev) => ({ ...prev, ...budgets }))
          return true
        }
        const { normalized, selectedSalaryCodes } = normalizeLoadedConfig(data.config, areas, salaries)
        setConfig(normalized)
        savedExpectFeedRef.current = normalized.enableExpectFeed
        setSavedConfig(normalized)
        setSelectedSalaries(selectedSalaryCodes)
      }
      setConfigLoaded(true)
      return true
    } catch (e) {
      if (signal?.aborted || (e instanceof DOMException && e.name === 'AbortError')) return false
      console.error('[51job] 加载配置失败:', e)
      setConfigLoadError('无法连接后端读取 51job 配置，为防止误覆盖旧配置已禁用保存，请稍后重试')
      return false
    } finally {
      if (!signal?.aborted) {
        setLoadingConfig(false)
      }
    }
  }, [])

  useEffect(() => {
    const controller = new AbortController()
    void fetchConfig(controller.signal)
    return () => controller.abort()
  }, [fetchConfig])

  const handleSaveConfig = async (afterSave?: () => void) => {
    if (!configLoaded) {
      setConfigFeedback({ success: false, text: '当前尚未成功读取 51job 配置，已拦截保存以防覆盖已有设置，请先重试加载。' })
      return
    }
    try {
      setSavingConfig(true)
      setConfigFeedback(null)

      const trimmedArea = (config.jobArea || '').trim()
      const matchedArea = areaOptions.find((o) => o.code === trimmedArea || o.name === trimmedArea)
      const areaNames = trimmedArea ? [matchedArea?.name || trimmedArea] : []
      const salaryNames = selectedSalaries
        .map((code) => salaryOptions.find((o) => o.code === code)?.name || code)
        .filter(Boolean)

      const safeLimits = readPlatformBudgets(config, true)
      const safeWaterline = normalizeWaterlineLimits(config.pendingQueueLimit, config.pendingQueueResumeLimit)
      const payload = {
        ...config,
        ...safeLimits,
        ...safeWaterline,
        monitorIntervalMinutes: clampInt(
          config.monitorIntervalMinutes,
          COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.default,
          COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.min,
          COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.max
        ),
        monitorDetailCooldownHours: clampInt(
          config.monitorDetailCooldownHours,
          COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.default,
          COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.min,
          COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.max
        ),
        keywords: serializeKeywordsForDb(config.keywords),
        jobArea: JSON.stringify(areaNames),
        salary: JSON.stringify(salaryNames),
      }
      const res = await fetch(`${API_BASE}/api/51job/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      if (res.ok) {
        const savedEntity = await res.json().catch(() => null)
        if (savedEntity && typeof savedEntity === 'object') {
          const { normalized, selectedSalaryCodes } = normalizeLoadedConfig(
            savedEntity,
            areaOptions,
            salaryOptions
          )
          setConfig(normalized)
          savedExpectFeedRef.current = normalized.enableExpectFeed
          setSavedConfig(normalized)
          setSelectedSalaries(selectedSalaryCodes)
        }
        void fetch(`${API_BASE}/api/cookie/save?platform=51job`, {
          method: 'POST',
          signal: typeof AbortSignal !== 'undefined' && typeof AbortSignal.timeout === 'function'
            ? AbortSignal.timeout(2500)
            : undefined,
        }).catch(() => {})
        await fetchConfig()
        setConfigSavedSeq((n) => n + 1)
        setConfigFeedback({ success: true, text: '51job 配置已保存，定时监控与采集模式已同步生效。' })
        afterSave?.()
      } else {
        setConfigFeedback({ success: false, text: `保存失败（HTTP ${res.status}）` })
      }
    } catch {
      setConfigFeedback({ success: false, text: '保存配置失败：网络或后端服务异常。' })
    } finally {
      setSavingConfig(false)
    }
  }

  const resolvedJob51FallbackCity = (() => {
    const raw = (savedConfig.jobArea || '').trim()
    if (!raw) return ''
    if (raw === '0' || raw === '不限' || raw === '全国') return '全国'
    const matched = areaOptions.find((o) => o.code === raw || o.name === raw)
    if (matched?.name === '不限') return '全国'
    return matched?.name || raw
  })()

  return (
    <PlatformWorkbenchShell
      platform="job51"
      brandIcon={<PlatformBrandLogo platform="job51" className="h-9 w-9 rounded-xl shadow-sm shrink-0" />}
      autoDeliverEnabled={savedConfig.autoDeliver === 1}
      dailyDeliverLimit={savedConfig.dailyDeliverLimit ?? 30}
      monitorEnabled={savedConfig.monitorEnabled === 1}
      monitorIntervalMinutes={savedConfig.monitorIntervalMinutes ?? 30}
      monitorMaxScan={savedConfig.monitorMaxScan ?? 40}
      fullMaxScan={savedConfig.fullMaxScan ?? 120}
      monitorDetailClickLimit={savedConfig.monitorDetailClickLimit ?? 25}
      fullDetailClickLimit={savedConfig.fullDetailClickLimit ?? 60}
      monitorDailyDetailLimit={savedConfig.monitorDailyDetailLimit ?? 150}
      targetCities={resolvedJob51FallbackCity ? [resolvedJob51FallbackCity] : undefined}
      configSavedSeq={configSavedSeq}
      enableExpectFeed={config.enableExpectFeed === 1}
      enableKeywordSearch={config.enableKeywordSearch !== 0}
      onChangeEnableExpectFeed={(enabled) => setConfig((prev) => ({ ...prev, enableExpectFeed: enabled ? 1 : 0 }))}
      onChangeEnableKeywordSearch={(enabled) => setConfig((prev) => ({ ...prev, enableKeywordSearch: enabled ? 1 : 0 }))}
      onExpectationsAutoEnabled={() => {
        const previousSaved = savedExpectFeedRef.current
        savedExpectFeedRef.current = 1
        setConfig((prev) => mergeAutoEnabledExpectFeed(prev, previousSaved))
        setSavedConfig((prev) => ({ ...prev, enableExpectFeed: 1 }))
      }}
      renderConfigSaveAction={({ triggerMonitorRefresh }) => (
        <Button
          type="button"
          size="sm"
          disabled={savingConfig || !configLoaded}
          onClick={() => handleSaveConfig(triggerMonitorRefresh)}
          className="h-7 shrink-0 rounded-lg px-3 text-xs font-semibold shadow-sm"
        >
          <BiSave className="mr-1.5 text-sm" />
          <span>{savingConfig ? '保存中…' : !configLoaded ? '配置未就绪' : '保存配置'}</span>
          {hasUnsavedChanges && !savingConfig && configLoaded && (
            <span
              aria-label="有未保存改动"
              className="ml-1.5 h-1.5 w-1.5 rounded-full bg-amber-300 ring-2 ring-amber-300/40"
            />
          )}
        </Button>
      )}
      renderConfigPanel={({ monitorStatus, triggerMonitorRefresh }) => (
        <div className="space-y-4">

          {hasUnsavedChanges && (
            <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2 text-xs text-amber-800 dark:text-amber-200 flex flex-wrap items-center justify-between gap-2">
              <span>
                当前配置有未保存的修改（保存前，顶栏任务仍按上次已保存的「{savedConfig.autoDeliver === 1 ? '自动投递' : '纯采集'}」模式执行）。
              </span>
              <Button
                type="button"
                size="sm"
                disabled={savingConfig}
                onClick={() => handleSaveConfig(triggerMonitorRefresh)}
                className="h-7 rounded-lg bg-amber-600 hover:bg-amber-700 text-white px-3 text-[11px]"
              >
                {savingConfig ? '保存中…' : '立即保存生效'}
              </Button>
            </div>
          )}

          {configFeedback && (
            <div
              className={`rounded-xl border px-3.5 py-2.5 text-xs flex items-center justify-between gap-2 ${
                configFeedback.success
                  ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-rose-500/35 bg-rose-500/10 text-rose-800 dark:text-rose-200'
              }`}
            >
              <span>{configFeedback.text}</span>
              <button
                type="button"
                onClick={() => setConfigFeedback(null)}
                className="opacity-70 hover:opacity-100"
              >
                关闭
              </button>
            </div>
          )}

          {loadingConfig ? (
            <Card>
              <CardContent className="py-8 text-center text-sm text-muted-foreground">配置加载中…</CardContent>
            </Card>
          ) : !configLoaded ? (
            <Card className="border-rose-500/35">
              <CardContent className="py-8 text-center space-y-3">
                <p className="text-sm text-rose-700 dark:text-rose-300">
                  {configLoadError || '尚未成功读取 51job 配置，已禁用保存以保护已有设置。'}
                </p>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={() => {
                    setLoadingConfig(true)
                    void fetchConfig()
                  }}
                >
                  重新加载配置
                </Button>
              </CardContent>
            </Card>
          ) : (
            <div className="space-y-5">
              {/* 卡片 1：定时增量监控（开关驱动折叠：关闭即静默收起排期参数） */}
              <Card className={config.monitorEnabled === 1 ? 'border-primary/45' : undefined}>
                <CardHeader className={config.monitorEnabled === 1 ? 'pb-3' : 'py-4'}>
                  <div className="flex items-center justify-between gap-4">
                    <CardTitle className="flex flex-wrap items-center gap-2 text-base">
                      <BiRadar className={config.monitorEnabled === 1 ? 'text-primary' : 'text-slate-400'} />
                      <span>定时增量监控（低风控雷达）</span>
                      <InfoTip
                        maxWidth={340}
                        content="按设定间隔自动执行 51job 增量快扫，拦截搜索接口富元数据、捕获新岗与薪资异动，并自动计算 10 维规则评分；与其他平台共享浏览器互斥队列，绝不并发冲突。"
                      />
                      {config.monitorEnabled === 1 ? (
                        savedConfig.monitorEnabled === 1 ? (
                          <span className="inline-flex items-center gap-1.5 rounded-full bg-primary/12 text-primary px-2.5 py-0.5 text-[11px] font-semibold">
                            <span className="h-1.5 w-1.5 rounded-full bg-primary animate-pulse" />
                            已开启 · 每 {config.monitorIntervalMinutes ?? 30} 分
                          </span>
                        ) : (
                          <span className="inline-flex items-center rounded-full bg-primary/10 text-primary px-2.5 py-0.5 text-[11px] font-medium">
                            待保存生效
                          </span>
                        )
                      ) : savedConfig.monitorEnabled === 1 ? (
                        <span className="inline-flex items-center rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2.5 py-0.5 text-[11px] font-semibold">
                          待保存关闭（当前仍运行）
                        </span>
                      ) : (
                        <span className="inline-flex items-center rounded-full bg-slate-100 dark:bg-white/10 text-muted-foreground px-2.5 py-0.5 text-[11px] font-medium">
                          已关闭 · 仅手动快扫
                        </span>
                      )}
                    </CardTitle>
                    <Switch
                      checked={config.monitorEnabled === 1}
                      onCheckedChange={(checked) =>
                        setConfig((c) => ({ ...c, monitorEnabled: checked ? 1 : 0 }))
                      }
                      aria-label="51job 定时增量监控开关"
                    />
                  </div>
                </CardHeader>
                {config.monitorEnabled === 1 && (
                  <CardContent className="grid grid-cols-1 sm:grid-cols-2 gap-4">
                    <div className="space-y-1.5">
                      <Label className="text-xs">扫描间隔（分钟，≥10）</Label>
                      <Input
                        type="number"
                        min={10}
                        max={360}
                        value={config.monitorIntervalMinutes ?? 30}
                        onChange={(e) =>
                          setConfig((c) => ({
                            ...c,
                            monitorIntervalMinutes: Math.max(10, Number(e.target.value) || 30),
                          }))
                        }
                      />
                    </div>
                    <div className="space-y-1.5">
                      <Label className="text-xs">允许运行时段（HH:mm-HH:mm）</Label>
                      <Input
                        placeholder="09:00-21:00"
                        value={config.monitorActiveHours || '09:00-21:00'}
                        onChange={(e) => setConfig((c) => ({ ...c, monitorActiveHours: e.target.value }))}
                      />
                    </div>
                  </CardContent>
                )}
              </Card>

              {/* 卡片 2：采集策略与风控预算（常驻独立区，快扫、深度建库与定时共用） */}
              <Card>
                <CardHeader className="pb-3">
                  <CardTitle className="flex flex-wrap items-center gap-2 text-base">
                    <BiSlider className="text-primary" />
                    <span>采集策略与风控预算</span>
                    <InfoTip
                      maxWidth={340}
                      content="增量快扫、定时监控与深度建库采集共用下列上限与每日详情总预算；超出安全硬顶时将自动裁剪保护账号。"
                    />
                    <span className="inline-flex items-center rounded-full bg-slate-100 dark:bg-white/10 text-muted-foreground px-2.5 py-0.5 text-[11px] font-medium">
                      快扫 · 深度 · 定时共用
                    </span>
                  </CardTitle>
                </CardHeader>
                <CardContent className="space-y-3.5">
                  <UnrestrictedPlatformLimitsCard
                    variant="banner"
                    onModeChanged={() => void fetchConfig(undefined, true)}
                  />

                  <CollectionBudgetPresetsBar
                    values={config}
                    inRiskCooldown={Boolean(monitorStatus?.inRiskCooldown)}
                    onApplyPreset={(preset) =>
                      setConfig((c) => ({
                        ...c,
                        ...normalizeCollectionLimits({ ...c, ...preset }, true, unrestrictedLimits),
                      }))
                    }
                  />

                  <PendingQueueWaterlineControl
                    idPrefix="job51"
                    pendingQueueLimit={config.pendingQueueLimit}
                    pendingQueueResumeLimit={config.pendingQueueResumeLimit}
                    pendingQueueCount={monitorStatus?.pendingQueueCount}
                    pausedByWaterline={monitorStatus?.pausedByWaterline}
                    onChange={(next) => setConfig((c) => ({ ...c, ...next }))}
                  />

                  <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                    <div className="rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] px-3.5 py-2.5 flex items-center justify-between gap-3">
                      <div className="inline-flex items-center gap-1.5 min-w-0">
                        <Label htmlFor="job51MonitorMaxScan" className="text-xs font-medium whitespace-nowrap">
                          增量快扫每词上限（岗）
                        </Label>
                        <InfoTip content="每次增量快扫或定时监控按关键词逐词最多扫描的岗位数（默认保护上限 150，解除安全上限后可自定义更高值）。" />
                      </div>
                      <Input
                        id="job51MonitorMaxScan"
                        type="number"
                        min={COLLECTION_LIMIT_BOUNDS.monitorMaxScan.min}
                        max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.monitorMaxScan.max}
                        value={config.monitorMaxScan ?? 40}
                        onChange={(e) => {
                          const v = Number(e.target.value)
                          if (Number.isFinite(v)) setConfig((c) => ({ ...c, monitorMaxScan: Math.max(0, Math.trunc(v)) }))
                        }}
                        onBlur={() =>
                          setConfig((c) => ({
                            ...c,
                            ...normalizeCollectionLimits(c, true, allowHigherLimits),
                          }))
                        }
                        className="h-8 w-24 text-right tabular-nums"
                      />
                    </div>

                    <div className="rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] px-3.5 py-2.5 flex items-center justify-between gap-3">
                      <div className="inline-flex items-center gap-1.5 min-w-0">
                        <Label htmlFor="job51FullMaxScan" className="text-xs font-medium whitespace-nowrap">
                          深度建库每词上限（岗）
                        </Label>
                        <InfoTip content="深度建库采集按关键词逐词最多翻页采集的岗位数（默认保护 20~300，解除安全上限后可自定义更高值）。" />
                      </div>
                      <Input
                        id="job51FullMaxScan"
                        type="number"
                        min={COLLECTION_LIMIT_BOUNDS.fullMaxScan.min}
                        max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.fullMaxScan.max}
                        value={config.fullMaxScan ?? 120}
                        onChange={(e) => {
                          const v = Number(e.target.value)
                          if (Number.isFinite(v)) setConfig((c) => ({ ...c, fullMaxScan: Math.max(0, Math.trunc(v)) }))
                        }}
                        onBlur={() =>
                          setConfig((c) => ({
                            ...c,
                            ...normalizeCollectionLimits(c, true, allowHigherLimits),
                          }))
                        }
                        className="h-8 w-24 text-right tabular-nums"
                      />
                    </div>
                  </div>

                  <CollapsibleSection
                    open={showMonitorAdvanced}
                    onOpenChange={setShowMonitorAdvanced}
                    variant="nested"
                    icon={<BiSlider className="text-sm" />}
                    title="低风控详情 JD 补抓预算"
                    summary={`快扫 ${config.monitorDetailClickLimit ?? 25}/轮 · 深度 ${config.fullDetailClickLimit ?? 60}/轮 · 每日 ${monitorStatus?.todayDetailFetchCount ?? 0}/${config.monitorDailyDetailLimit ?? 150} · 冷却 ${config.monitorDetailCooldownHours ?? 24}h`}
                    expandLabel="展开预算"
                    collapseLabel="收起"
                  >
                    <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
                      <div className="space-y-1.5">
                        <div className="flex h-5 items-center gap-1.5">
                          <Label className="text-xs">快扫单轮详情上限</Label>
                          <InfoTip content="增量快扫/定时监控单轮最多补抓详情页次数（0~50，且不高于每日上限）。" />
                        </div>
                        <Input
                          type="number"
                          min={COLLECTION_LIMIT_BOUNDS.monitorDetailClickLimit.minOther}
                          max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.monitorDetailClickLimit.max}
                          value={config.monitorDetailClickLimit ?? 25}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) setConfig((c) => ({ ...c, monitorDetailClickLimit: Math.max(0, Math.trunc(v)) }))
                          }}
                          onBlur={() =>
                            setConfig((c) => ({
                              ...c,
                              ...normalizeCollectionLimits(c, true, allowHigherLimits),
                            }))
                          }
                        />
                      </div>
                      <div className="space-y-1.5">
                        <div className="flex h-5 items-center gap-1.5">
                          <Label className="text-xs">深度单轮详情上限</Label>
                          <InfoTip content="深度建库采集单轮最多补抓详情页次数（默认保护 0~150，解除安全上限后可自定义更高值，且不高于每日上限）。" />
                        </div>
                        <Input
                          type="number"
                          min={COLLECTION_LIMIT_BOUNDS.fullDetailClickLimit.minOther}
                          max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.fullDetailClickLimit.max}
                          value={config.fullDetailClickLimit ?? 60}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) setConfig((c) => ({ ...c, fullDetailClickLimit: Math.max(0, Math.trunc(v)) }))
                          }}
                          onBlur={() =>
                            setConfig((c) => ({
                              ...c,
                              ...normalizeCollectionLimits(c, true, allowHigherLimits),
                            }))
                          }
                        />
                      </div>
                      <div className="space-y-1.5">
                        <div className="flex h-5 items-center justify-between gap-2">
                          <Label className="text-xs">每日详情总上限</Label>
                          <span className="text-[11px] text-muted-foreground tabular-nums">
                            已用 <strong className="text-foreground">{monitorStatus?.todayDetailFetchCount ?? 0}</strong>
                          </span>
                        </div>
                        <Input
                          type="number"
                          min={COLLECTION_LIMIT_BOUNDS.monitorDailyDetailLimit.minOther}
                          max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.monitorDailyDetailLimit.max}
                          value={config.monitorDailyDetailLimit ?? 150}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) setConfig((c) => ({ ...c, monitorDailyDetailLimit: Math.max(0, Math.trunc(v)) }))
                          }}
                          onBlur={() =>
                            setConfig((c) => ({
                              ...c,
                              ...normalizeCollectionLimits(c, true, allowHigherLimits),
                            }))
                          }
                        />
                      </div>
                      <div className="space-y-1.5">
                        <div className="flex h-5 items-center gap-1.5">
                          <Label className="text-xs">详情复查冷却（小时）</Label>
                        </div>
                        <Input
                          type="number"
                          min={COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.min}
                          max={COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.max}
                          value={config.monitorDetailCooldownHours ?? 24}
                          onChange={(e) =>
                            setConfig((c) => ({
                              ...c,
                              monitorDetailCooldownHours: clampInt(
                                Number(e.target.value),
                                24,
                                COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.min,
                                COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.max
                              ),
                            }))
                          }
                        />
                      </div>
                    </div>

                    {getCollectionLimitWarnings(config, unrestrictedLimits).length > 0 && (
                      <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-800 dark:text-amber-300 leading-relaxed space-y-0.5">
                        {getCollectionLimitWarnings(config, unrestrictedLimits).map((w) => (
                          <div key={w}>· {w}</div>
                        ))}
                      </div>
                    )}
                  </CollapsibleSection>
                </CardContent>
              </Card>

              {/* 卡片 3：自动批量申请（高敏外发开关独立隔离区） */}
              <Card className={config.autoDeliver === 1 ? 'border-amber-400/70 dark:border-amber-500/40' : undefined}>
                <CardHeader className={config.autoDeliver === 1 ? 'pb-3' : 'py-4'}>
                  <div className="flex items-center justify-between gap-4">
                    <CardTitle className="flex flex-wrap items-center gap-2 text-base">
                      <Send className={`h-4 w-4 shrink-0 ${config.autoDeliver === 1 ? 'text-amber-600 dark:text-amber-400' : 'text-slate-400'}`} />
                      <span>自动批量申请</span>
                      <InfoTip
                        maxWidth={340}
                        content="推荐保持关闭（纯采集模式）：先在「岗位列表」与「AI 参谋」完成 10 维初筛与公司背调，再针对高分岗位手动点「申请职位」二次确认精准投递。"
                      />
                      {config.autoDeliver === 1 ? (
                        <span className="inline-flex items-center rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2.5 py-0.5 text-[11px] font-semibold">
                          已开启（谨慎）· 每日上限 {config.dailyDeliverLimit ?? 30}
                        </span>
                      ) : (
                        <span className="inline-flex items-center rounded-full bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 px-2.5 py-0.5 text-[11px] font-medium">
                          纯采集安全模式（推荐）
                        </span>
                      )}
                    </CardTitle>
                    <Switch
                      tone="caution"
                      checked={config.autoDeliver === 1}
                      onCheckedChange={(checked) =>
                        setConfig((c) => ({ ...c, autoDeliver: checked ? 1 : 0 }))
                      }
                      aria-label="51job 自动批量申请开关"
                    />
                  </div>
                </CardHeader>
                {config.autoDeliver === 1 && (
                  <CardContent>
                    <div className="space-y-1.5 w-full sm:w-64">
                      <Label className="text-xs">每日自动申请安全上限</Label>
                      <Input
                        type="number"
                        min={1}
                        max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.max}
                        value={config.dailyDeliverLimit ?? 30}
                        onChange={(e) =>
                          setConfig((c) => ({
                            ...c,
                            dailyDeliverLimit: Math.max(1, Number(e.target.value) || 30),
                          }))
                        }
                      />
                      {(config.dailyDeliverLimit ?? 30) > COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.max && (
                        <p className="text-[11px] text-rose-700 dark:text-rose-300 leading-4">
                          高风险提醒：已超过默认安全上限（{COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.max}），风险需自行承担。
                        </p>
                      )}
                    </div>
                  </CardContent>
                )}
              </Card>

              <ManualBatchDeliverLimitCard
                actionLabel="申请职位"
                value={config.manualBatchDeliverLimit}
                dailyReferenceLimit={config.dailyDeliverLimit ?? 30}
                onChange={(next) => setConfig((c) => ({ ...c, manualBatchDeliverLimit: next }))}
              />
            </div>
          )}
        </div>
      )}
    />
  )
}
