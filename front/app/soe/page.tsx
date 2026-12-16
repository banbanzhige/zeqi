'use client'

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { BiRadar, BiSave } from 'react-icons/bi'
import { HelpCircle, MapPin, RotateCcw, SlidersHorizontal } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { CollapsibleSection } from '@/components/ui/collapsible-section'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Switch } from '@/components/ui/switch'
import { API_BASE } from '@/lib/api'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import UnrestrictedPlatformLimitsCard, { usePlatformLimitsMode } from '@/app/components/UnrestrictedPlatformLimitsCard'
import { useDisclaimer } from '@/app/components/DisclaimerGate'
import { PlatformWorkbenchShell } from '@/app/components/workbench'
import {
  DEFAULT_SOE_CONFIG,
  type CalendarMilestoneDef,
  type OfficialPortalDef,
  type SoeConfig,
  type SoeSourceItem,
} from './components/soe-types'
import SoeSourcesPanel from './components/SoeSourcesPanel'
import SoePortalsAndCalendarCard from './components/SoePortalsAndCalendarCard'
import SoeWelcomeDialog, { SOE_WELCOME_STORAGE_KEY } from './components/SoeWelcomeDialog'

const QUICK_CITIES = [
  '南宁', '北京', '上海', '广州', '深圳', '成都', '武汉', '杭州',
  '南京', '西安', '重庆', '长沙', '合肥', '济南', '福州', '郑州',
]

const RECRUITMENT_TYPE_OPTIONS = [
  { key: 'CAMPUS', label: '校园招聘' },
  { key: 'SOCIAL', label: '社会招聘' },
  { key: 'INTERN', label: '实习生' },
  { key: 'GENERAL', label: '综合/公告' },
] as const

const INTERVAL_PRESETS = [
  { minutes: 240, label: '4 小时' },
  { minutes: 360, label: '6 小时（推荐）' },
  { minutes: 720, label: '12 小时' },
  { minutes: 1440, label: '24 小时' },
] as const

function parseCityTokens(raw: string): string[] {
  const seen = new Set<string>()
  const out: string[] = []
  for (const part of raw.split(/[,，、\s]+/)) {
    const t = part.trim()
    if (t && !seen.has(t)) {
      seen.add(t)
      out.push(t)
    }
  }
  return out
}

function serializeDraft(cfg: SoeConfig, cities: string[]): string {
  return JSON.stringify({
    monitorEnabled: cfg.monitorEnabled,
    monitorIntervalMinutes: cfg.monitorIntervalMinutes,
    monitorActiveHours: cfg.monitorActiveHours.trim(),
    targetCities: cities,
    recruitmentTypes: [...(cfg.recruitmentTypes || [])].sort(),
    iguopinCityWideFetch: cfg.iguopinCityWideFetch,
    iguopinKeywordFetch: cfg.iguopinKeywordFetch,
    ncssIncludeUnclassified: cfg.ncssIncludeUnclassified,
    ncssIncludePrivate: cfg.ncssIncludePrivate,
    iguopinMaxScanPerCity: cfg.iguopinMaxScanPerCity,
    iguopinMaxScanPerKeyword: cfg.iguopinMaxScanPerKeyword,
    ncssMaxScanPerCity: cfg.ncssMaxScanPerCity,
    atsMaxJobsPerSource: cfg.atsMaxJobsPerSource,
    deadlineRemindDays: cfg.deadlineRemindDays,
    autoArchiveExpired: cfg.autoArchiveExpired,
  })
}

export default function SoePage() {
  const { gateActive } = useDisclaimer()
  const { mode } = usePlatformLimitsMode()
  const allowHigherLimits = mode?.unrestricted !== false
  const [config, setConfig] = useState<SoeConfig>(DEFAULT_SOE_CONFIG)
  const [citiesInput, setCitiesInput] = useState('')
  const [inheritedCities, setInheritedCities] = useState<string[]>([])
  const [savedSnapshot, setSavedSnapshot] = useState<SoeConfig | null>(null)
  const [saving, setSaving] = useState(false)
  const [saveNotice, setSaveNotice] = useState<{ ok: boolean; text: string } | null>(null)
  const [configSavedSeq, setConfigSavedSeq] = useState(0)
  const [advancedOpen, setAdvancedOpen] = useState(false)
  const [welcomeOpen, setWelcomeOpen] = useState(false)

  const [catalogVersion, setCatalogVersion] = useState('')
  const [sources, setSources] = useState<SoeSourceItem[]>([])
  const [officialPortals, setOfficialPortals] = useState<OfficialPortalDef[]>([])
  const [calendarMilestones, setCalendarMilestones] = useState<CalendarMilestoneDef[]>([])
  const sourcesRequest = useRef(0)
  const lastConfigSave = useRef(0)

  const loadConfig = useCallback(async (limitsOnly = false) => {
    try {
      const res = await fetch(`${API_BASE}/api/soe/config`, { cache: 'no-store' })
      const data = await res.json().catch(() => null)
      if (res.ok && data?.success && data.data) {
        const loaded: SoeConfig = { ...DEFAULT_SOE_CONFIG, ...data.data }
        if (limitsOnly) {
          const limits = {
            iguopinMaxScanPerCity: loaded.iguopinMaxScanPerCity,
            iguopinMaxScanPerKeyword: loaded.iguopinMaxScanPerKeyword,
            ncssMaxScanPerCity: loaded.ncssMaxScanPerCity,
            atsMaxJobsPerSource: loaded.atsMaxJobsPerSource,
          }
          setConfig((prev) => ({ ...prev, ...limits }))
          setSavedSnapshot((prev) => ({ ...(prev ?? loaded), ...limits }))
          return
        }
        const loadedCities = Array.isArray(loaded.targetCities) ? loaded.targetCities : []
        setConfig(loaded)
        setCitiesInput(loadedCities.join('、'))
        setSavedSnapshot({ ...loaded, targetCities: loadedCities })
        if (Array.isArray(data.inheritedCities)) {
          setInheritedCities(data.inheritedCities.filter((c: unknown) => typeof c === 'string' && c.trim()))
        }
      }
    } catch {
      // 保留默认草稿
    }
  }, [])

  const loadSources = useCallback(async (change?: { id: string; enabled: boolean }) => {
    const request = ++sourcesRequest.current
    if (change) {
      setSources((prev) => prev.map((source) => source.id === change.id ? { ...source, enabled: change.enabled } : source))
    }
    try {
      const res = await fetch(`${API_BASE}/api/soe/sources`, { cache: 'no-store' })
      const data = await res.json().catch(() => null)
      if (request === sourcesRequest.current && res.ok && data?.success) {
        setCatalogVersion(data.catalogVersion || '')
        setSources(Array.isArray(data.sources) ? data.sources : [])
        setOfficialPortals(Array.isArray(data.officialPortals) ? data.officialPortals : [])
        setCalendarMilestones(Array.isArray(data.calendarMilestones) ? data.calendarMilestones : [])
      }
    } catch {
      // 忽略首次离线报错
    }
  }, [])

  useEffect(() => {
    void loadConfig()
    void loadSources()
  }, [loadConfig, loadSources])

  // 首次访问「央国企招聘」弹出轻量遮罩引导（本地记录一次已读，后续不打扰；等待首次免责声明确认后再触发）
  useEffect(() => {
    if (gateActive || typeof window === 'undefined') return
    try {
      if (window.localStorage.getItem(SOE_WELCOME_STORAGE_KEY) !== '1') {
        setWelcomeOpen(true)
      }
    } catch {
      // 忽略无痕模式 storage 异常
    }
  }, [gateActive])

  const dismissWelcome = useCallback(() => {
    setWelcomeOpen(false)
    try {
      window.localStorage.setItem(SOE_WELCOME_STORAGE_KEY, '1')
    } catch {}
  }, [])

  const isNationwideToken = (c: string) => {
    const t = c.trim()
    return t === '全国' || t === '不限'
  }
  const parsedCitiesList = useMemo(() => parseCityTokens(citiesInput), [citiesInput])
  const isInheritingCities = parsedCitiesList.length === 0 && inheritedCities.length > 0
  const quickCityOptions = useMemo(() => {
    const out = [...QUICK_CITIES]
    for (const c of [...inheritedCities, ...parsedCitiesList]) {
      if (c && !isNationwideToken(c) && !out.includes(c)) out.unshift(c)
    }
    return out
  }, [inheritedCities, parsedCitiesList])

  const hasUnsavedChanges = useMemo(() => {
    if (!savedSnapshot) return false
    return serializeDraft(config, parsedCitiesList) !== serializeDraft(savedSnapshot, savedSnapshot.targetCities)
  }, [config, parsedCitiesList, savedSnapshot])

  const toggleQuickCity = (city: string) => {
    if (isInheritingCities) {
      // 当前沿用意向城市：若沿用项含「全国/不限」，点击具体城市时自动剥离「全国」转为聚焦具体城
      const concreteInherited = inheritedCities.filter((c) => !isNationwideToken(c))
      if (concreteInherited.includes(city)) {
        const next = concreteInherited.length > 1
          ? concreteInherited.filter((c) => c !== city)
          : [city]
        setCitiesInput(next.join('、'))
      } else {
        setCitiesInput([...concreteInherited, city].join('、'))
      }
      return
    }
    const base = parsedCitiesList.filter((c) => !isNationwideToken(c))
    const exists = base.includes(city)
    const next = exists ? base.filter((c) => c !== city) : [...base, city]
    setCitiesInput(next.join('、'))
  }

  const toggleRecruitmentType = (key: string) => {
    setConfig((prev) => {
      const curr = prev.recruitmentTypes || []
      const exists = curr.includes(key)
      const next = exists ? curr.filter((x) => x !== key) : [...curr, key]
      return { ...prev, recruitmentTypes: next.length > 0 ? next : [key] }
    })
  }

  const handleSaveConfig = async (onAfterSave?: () => void) => {
    try {
      setSaving(true)
      setSaveNotice(null)
      const payload: SoeConfig = {
        ...config,
        targetCities: parsedCitiesList,
      }
      const res = await fetch(`${API_BASE}/api/soe/config`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data?.success) {
        lastConfigSave.current += 1
        const savedCfg: SoeConfig = data.data ? { ...DEFAULT_SOE_CONFIG, ...data.data } : payload
        const savedCities = Array.isArray(savedCfg.targetCities) ? savedCfg.targetCities : parsedCitiesList
        setConfig(savedCfg)
        setCitiesInput(savedCities.join('、'))
        setSavedSnapshot({ ...savedCfg, targetCities: savedCities })
        setConfigSavedSeq((n) => n + 1)
        setSaveNotice({ ok: true, text: data.message || '央国企招聘配置已保存' })
        // 城市变更后同步刷新数据源目录（更新同省国资委「随定位推荐」状态）
        void loadSources()
        onAfterSave?.()
      } else {
        setSaveNotice({ ok: false, text: data?.message || '保存配置失败' })
      }
    } catch {
      setSaveNotice({ ok: false, text: '保存配置失败，请检查后端连接' })
    } finally {
      setSaving(false)
    }
  }

  const advancedSummary = useMemo(() => {
    const parts: string[] = []
    if (config.iguopinCityWideFetch) parts.push('国聘全城宽拉')
    if (config.iguopinKeywordFetch) parts.push('方向词补搜')
    if (config.ncssIncludeUnclassified && !config.ncssIncludePrivate) parts.push('24365 滤民企')
    if (config.autoArchiveExpired) parts.push('过期自动沉降')
    if (!config.monitorEnabled && config.deadlineRemindDays > 0) {
      parts.push(`截止提前 ${config.deadlineRemindDays} 天提醒`)
    }
    return parts.length > 0 ? parts.join(' · ') : '已自定义采集策略'
  }, [config])

  const recommendedSourceNames = useMemo(
    () => sources.filter((s) => s.recommendedByCity && s.enabled).map((s) => s.name),
    [sources]
  )
  const savedCities = savedSnapshot?.targetCities
  const observedConfigSave = lastConfigSave.current

  return (
    <PlatformWorkbenchShell
      platform="soe"
      brandIcon={<PlatformBrandLogo platform="soe" className="h-9 w-9 rounded-xl shadow-xs" />}
      autoDeliverEnabled={false}
      dailyDeliverLimit={0}
      monitorEnabled={config.monitorEnabled}
      monitorIntervalMinutes={config.monitorIntervalMinutes}
      monitorMaxScan={config.iguopinMaxScanPerCity}
      fullMaxScan={config.atsMaxJobsPerSource}
      targetCities={savedCities?.length ? savedCities : inheritedCities}
      configSavedSeq={configSavedSeq}
      onScanStarted={(data) => {
        if (data?.autoEnabledMonitor && observedConfigSave === lastConfigSave.current) {
          setConfig((prev) => ({ ...prev, monitorEnabled: true }))
          setSavedSnapshot((prev) => prev && { ...prev, monitorEnabled: true })
        }
      }}
      renderOverlay={({ locationLabel, triggerScanNow, openConfig }) => (
        <SoeWelcomeDialog
          open={welcomeOpen}
          locationLabel={locationLabel}
          recommendedSourceNames={recommendedSourceNames}
          onClose={dismissWelcome}
          onStartFetch={() => {
            dismissWelcome()
            triggerScanNow()
          }}
          onOpenConfig={() => {
            dismissWelcome()
            openConfig()
          }}
        />
      )}
      renderConfigSaveAction={({ triggerMonitorRefresh }) => (
        <Button
          size="sm"
          disabled={saving}
          onClick={() => void handleSaveConfig(triggerMonitorRefresh)}
          className="h-8 rounded-full px-3.5 text-xs relative"
        >
          <BiSave className="mr-1 text-sm" />
          <span>{saving ? '保存中…' : '保存配置'}</span>
          {hasUnsavedChanges && !saving && (
            <span
              className="ml-1.5 h-1.5 w-1.5 rounded-full bg-amber-300"
              title="有未保存的配置改动"
            />
          )}
        </Button>
      )}
      renderConfigPanel={({ triggerMonitorRefresh }) => (
        <div className="space-y-4">
          {saveNotice && (
            <div
              role="status"
              className={`rounded-xl border px-3.5 py-2 text-xs ${
                saveNotice.ok
                  ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
                  : 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-200'
              }`}
            >
              {saveNotice.text}
            </div>
          )}

          {/* 卡片 1：基础配置（聚焦定时、关注城市与招聘类型，高级策略折叠收口） */}
          <Card>
            <CardHeader className="pb-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <CardTitle className="text-sm font-semibold flex items-center gap-2">
                  <BiRadar className="text-base text-primary" />
                  基础配置与巡检计划
                </CardTitle>
                <button
                  type="button"
                  onClick={() => setWelcomeOpen(true)}
                  className="inline-flex items-center gap-1 rounded-full px-2.5 py-1 text-[11px] font-medium text-muted-foreground hover:bg-muted/70 hover:text-foreground transition-colors cursor-pointer"
                >
                  <HelpCircle className="h-3.5 w-3.5" />
                  使用说明
                </button>
              </div>
            </CardHeader>
            <CardContent className="space-y-4">
              {/* 1. 定时低频巡检（关闭态精简单行；开启后展开间隔/时段/截止提醒） */}
              <div className="rounded-xl border border-border/70 bg-muted/20 px-3.5 py-2.5 space-y-3">
                <div className="flex items-center justify-between gap-4">
                  <div>
                    <div className="text-xs font-semibold text-foreground">
                      开启央国企定时低频巡检（免登录 · 纯 HTTP）
                    </div>
                    <div className="text-[11px] text-muted-foreground mt-0.5">
                      未主动拉取前默认关闭避免打扰；首次点击「立即拉取」后会自动为你开启每 6 小时低频巡检，可随时手动开关。
                    </div>
                  </div>
                  <Switch
                    checked={config.monitorEnabled}
                    onCheckedChange={(checked) => setConfig((prev) => ({ ...prev, monitorEnabled: checked }))}
                  />
                </div>

                {config.monitorEnabled && (
                  <div className="grid grid-cols-1 md:grid-cols-3 gap-3 border-t border-border/60 pt-3">
                    <div className="space-y-1.5">
                      <Label className="text-xs">巡检间隔</Label>
                      <div className="flex flex-wrap gap-1.5">
                        {INTERVAL_PRESETS.map((p) => (
                          <button
                            key={p.minutes}
                            type="button"
                            onClick={() => setConfig((prev) => ({ ...prev, monitorIntervalMinutes: p.minutes }))}
                            className={`rounded-lg border px-2 py-1 text-[11px] font-medium transition-colors cursor-pointer ${
                              config.monitorIntervalMinutes === p.minutes
                                ? 'border-primary bg-primary/12 text-primary'
                                : 'border-border/80 bg-background text-muted-foreground hover:text-foreground'
                            }`}
                          >
                            {p.label}
                          </button>
                        ))}
                      </div>
                    </div>
                    <div className="space-y-1.5">
                      <Label className="text-xs">活跃巡检时段</Label>
                      <Input
                        value={config.monitorActiveHours}
                        onChange={(e) => setConfig((prev) => ({ ...prev, monitorActiveHours: e.target.value }))}
                        placeholder="08:00-22:00"
                        className="h-8 text-xs"
                      />
                    </div>
                    <div className="space-y-1.5">
                      <Label className="text-xs">网申截止倒计时提醒（天，0 关闭）</Label>
                      <Input
                        type="number"
                        min={0}
                        max={14}
                        value={config.deadlineRemindDays}
                        onChange={(e) =>
                          setConfig((prev) => ({
                            ...prev,
                            deadlineRemindDays: Math.max(0, Number(e.target.value) || 0),
                          }))
                        }
                        className="h-8 text-xs"
                      />
                    </div>
                  </div>
                )}
              </div>

              {/* 2. 关注城市（显式呈现当前默认继承的城市 + 快捷点选） */}
              <div className="space-y-2">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Label className="text-xs">关注城市</Label>
                    {isInheritingCities ? (
                      <>
                        <span className="text-[11px] text-muted-foreground">当前沿用求职意向：</span>
                        {inheritedCities.map((c) => (
                          <span
                            key={c}
                            className="inline-flex items-center gap-0.5 rounded-full border border-teal-500/35 bg-teal-500/10 px-2 py-0.5 text-[11px] font-medium text-teal-800 dark:text-teal-200"
                          >
                            <MapPin className="h-2.5 w-2.5" />
                            {c}
                          </span>
                        ))}
                      </>
                    ) : parsedCitiesList.length > 0 ? (
                      <span className="text-[11px] text-muted-foreground">
                        已设为央国企专属城市（共 {parsedCitiesList.length} 城）
                      </span>
                    ) : (
                      <span className="text-[11px] text-muted-foreground">
                        当前范围：全国公开岗位（点击下方城市可聚焦本地）
                      </span>
                    )}
                  </div>

                  {parsedCitiesList.length > 0 && (
                    <button
                      type="button"
                      onClick={() => setCitiesInput('')}
                      className="inline-flex items-center gap-1 text-[11px] font-medium text-primary hover:underline cursor-pointer"
                    >
                      <RotateCcw className="h-3 w-3" />
                      {inheritedCities.length > 0
                        ? `恢复沿用「${inheritedCities.join('、')}」`
                        : '清空为全国'}
                    </button>
                  )}
                </div>

                <Input
                  value={citiesInput}
                  onChange={(e) => setCitiesInput(e.target.value)}
                  placeholder={
                    inheritedCities.length > 0
                      ? `默认沿用：${inheritedCities.join('、')}（留空即沿用，或输入专属城市，如：南宁、广州）`
                      : '例如：南宁、广州、深圳（留空默认全国）'
                  }
                  className="h-9 text-xs"
                />

                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-[11px] text-muted-foreground">快捷点选：</span>
                  {quickCityOptions.map((city) => {
                    const explicitActive = parsedCitiesList.includes(city)
                    const inheritedActive = isInheritingCities && inheritedCities.includes(city)
                    return (
                      <button
                        key={city}
                        type="button"
                        onClick={() => toggleQuickCity(city)}
                        title={
                          inheritedActive
                            ? `当前自动沿用「${city}」；点击其他城市可在其基础上追加`
                            : undefined
                        }
                        className={`rounded-full border px-2.5 py-0.5 text-[11px] transition-colors cursor-pointer ${
                          explicitActive
                            ? 'border-primary bg-primary text-primary-foreground font-medium'
                            : inheritedActive
                            ? 'border-teal-500/45 bg-teal-500/12 text-teal-800 dark:text-teal-200 font-medium'
                            : 'border-border/80 bg-background text-muted-foreground hover:border-primary/45 hover:text-foreground'
                        }`}
                      >
                        {explicitActive
                          ? `✓ ${city}`
                          : inheritedActive
                          ? `✓ ${city} · 沿用`
                          : city}
                      </button>
                    )
                  })}
                </div>
              </div>

              {/* 3. 保留的招聘类型 */}
              <div className="flex flex-wrap items-center gap-2">
                <Label className="text-xs shrink-0 mr-1">保留的招聘类型</Label>
                {RECRUITMENT_TYPE_OPTIONS.map((opt) => {
                  const active = (config.recruitmentTypes || []).includes(opt.key)
                  return (
                    <button
                      key={opt.key}
                      type="button"
                      onClick={() => toggleRecruitmentType(opt.key)}
                      className={`rounded-full border px-3 py-1 text-xs font-medium transition-colors cursor-pointer ${
                        active
                          ? 'border-primary bg-primary/12 text-primary'
                          : 'border-border/80 bg-background text-muted-foreground hover:text-foreground'
                      }`}
                    >
                      {active ? '✓ ' : ''}{opt.label}
                    </button>
                  )
                })}
              </div>

              {/* 4. 默认收起的高级采集与过滤策略 */}
              <CollapsibleSection
                open={advancedOpen}
                onOpenChange={setAdvancedOpen}
                icon={<SlidersHorizontal className="h-3.5 w-3.5" />}
                title="高级采集与过滤策略"
                summary={advancedSummary}
                expandLabel="展开微调"
                collapseLabel="收起"
              >
                <UnrestrictedPlatformLimitsCard variant="banner" onModeChanged={() => void loadConfig(true)} />
                <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5">
                  <label className="flex items-center justify-between gap-3 rounded-xl border border-border/70 bg-background/80 px-3 py-2 cursor-pointer">
                    <div>
                      <div className="text-xs font-medium text-foreground">国聘网按城市宽拉全城央国企（推荐开启）</div>
                      <div className="text-[11px] text-muted-foreground">不限关键词拉回同城全部在招央国企岗，放宽条件不错过</div>
                    </div>
                    <Switch
                      checked={config.iguopinCityWideFetch}
                      onCheckedChange={(v) => setConfig((prev) => ({ ...prev, iguopinCityWideFetch: v }))}
                    />
                  </label>

                  <label className="flex items-center justify-between gap-3 rounded-xl border border-border/70 bg-background/80 px-3 py-2 cursor-pointer">
                    <div>
                      <div className="text-xs font-medium text-foreground">按求职方向关键词补充拉取</div>
                      <div className="text-[11px] text-muted-foreground">单城时往更深翻页补细分岗，多城或全国时跨城补搜本方向专项岗（中小城市宽拉已较全，默认关闭防重复）</div>
                    </div>
                    <Switch
                      checked={config.iguopinKeywordFetch}
                      onCheckedChange={(v) => setConfig((prev) => ({ ...prev, iguopinKeywordFetch: v }))}
                    />
                  </label>

                  <label className="flex items-center justify-between gap-3 rounded-xl border border-border/70 bg-background/80 px-3 py-2 cursor-pointer">
                    <div>
                      <div className="text-xs font-medium text-foreground">24365 自动过滤民营企业、保留未分类本地国企</div>
                      <div className="text-[11px] text-muted-foreground">自动筛掉纯民企杂音，保留标为「其他」的水务/城投/交投等市属国企</div>
                    </div>
                    <Switch
                      checked={config.ncssIncludeUnclassified && !config.ncssIncludePrivate}
                      onCheckedChange={(v) =>
                        setConfig((prev) => ({ ...prev, ncssIncludeUnclassified: v, ncssIncludePrivate: !v }))
                      }
                    />
                  </label>

                  <label className="flex items-center justify-between gap-3 rounded-xl border border-border/70 bg-background/80 px-3 py-2 cursor-pointer">
                    <div>
                      <div className="text-xs font-medium text-foreground">自动沉降已过报名截止日期的岗位</div>
                      <div className="text-[11px] text-muted-foreground">已截止网申自动移出默认在招清单（仍保留历史档案与跟进记录）</div>
                    </div>
                    <Switch
                      checked={config.autoArchiveExpired}
                      onCheckedChange={(v) => setConfig((prev) => ({ ...prev, autoArchiveExpired: v }))}
                    />
                  </label>
                </div>

                {!config.monitorEnabled && (
                  <div className="flex flex-wrap items-center gap-3 pt-1">
                    <Label className="text-xs text-muted-foreground">网申截止倒计时提醒（天，0 关闭）</Label>
                    <Input
                      type="number"
                      min={0}
                      max={14}
                      value={config.deadlineRemindDays}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          deadlineRemindDays: Math.max(0, Number(e.target.value) || 0),
                        }))
                      }
                      className="h-8 w-24 text-xs"
                    />
                  </div>
                )}

                <div className="grid grid-cols-2 sm:grid-cols-4 gap-2.5 pt-1">
                  <div className="space-y-1">
                    <Label className="text-[11px] text-muted-foreground">国聘每城上限</Label>
                    <Input
                      type="number"
                      min={20}
                      max={allowHigherLimits ? undefined : 400}
                      value={config.iguopinMaxScanPerCity}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          iguopinMaxScanPerCity: Math.max(20, Number(e.target.value) || 120),
                        }))
                      }
                      className="h-8 text-xs tabular-nums"
                    />
                  </div>
                  <div className="space-y-1">
                    <Label className="text-[11px] text-muted-foreground">国聘每词上限</Label>
                    <Input
                      type="number"
                      min={20}
                      max={allowHigherLimits ? undefined : 200}
                      value={config.iguopinMaxScanPerKeyword}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          iguopinMaxScanPerKeyword: Math.max(20, Number(e.target.value) || 60),
                        }))
                      }
                      className="h-8 text-xs tabular-nums"
                    />
                  </div>
                  <div className="space-y-1">
                    <Label className="text-[11px] text-muted-foreground">24365 每城上限</Label>
                    <Input
                      type="number"
                      min={20}
                      max={allowHigherLimits ? undefined : 200}
                      value={config.ncssMaxScanPerCity}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          ncssMaxScanPerCity: Math.max(20, Number(e.target.value) || 80),
                        }))
                      }
                      className="h-8 text-xs tabular-nums"
                    />
                  </div>
                  <div className="space-y-1">
                    <Label className="text-[11px] text-muted-foreground">单官网 ATS 上限</Label>
                    <Input
                      type="number"
                      min={20}
                      max={allowHigherLimits ? undefined : 500}
                      value={config.atsMaxJobsPerSource}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          atsMaxJobsPerSource: Math.max(20, Number(e.target.value) || 200),
                        }))
                      }
                      className="h-8 text-xs tabular-nums"
                    />
                  </div>
                </div>
              </CollapsibleSection>
            </CardContent>
          </Card>

          {/* 卡片 2：官方数据源订阅目录（勾选即时生效，已开启排在前面） */}
          <SoeSourcesPanel
            catalogVersion={catalogVersion}
            sources={sources}
            onSourcesMutated={async (change) => {
              await loadSources(change)
              triggerMonitorRefresh()
            }}
            onDataImported={() => {
              setConfigSavedSeq((n) => n + 1)
              triggerMonitorRefresh()
            }}
          />

          {/* 卡片 3：防钓鱼头部官网直达卡 & 全年招考时间轴（默认折叠，按需展开） */}
          <SoePortalsAndCalendarCard
            officialPortals={officialPortals}
            calendarMilestones={calendarMilestones}
          />
        </div>
      )}
    />
  )
}
