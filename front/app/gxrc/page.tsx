'use client'

import { useCallback, useEffect, useMemo, useState } from 'react'
import Link from 'next/link'
import { BiRadar, BiSave } from 'react-icons/bi'
import {
  AlertTriangle,
  ArrowRight,
  ExternalLink,
  Filter,
  GraduationCap,
  MapPin,
  Play,
  RefreshCw,
  RotateCcw,
  ShieldCheck,
  SlidersHorizontal,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { CollapsibleSection } from '@/components/ui/collapsible-section'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Switch } from '@/components/ui/switch'
import { InfoTip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import { openRiskVerifyInControlledBrowser } from '@/lib/controlled-browser'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import PendingQueueWaterlineControl from '@/app/components/PendingQueueWaterlineControl'
import UnrestrictedPlatformLimitsCard, { usePlatformLimitsMode } from '@/app/components/UnrestrictedPlatformLimitsCard'
import { PlatformWorkbenchShell } from '@/app/components/workbench'
import GxrcRegionPicker, {
  ALL_GUANGXI_OPTION,
  DEFAULT_GXRC_CITY_OPTIONS,
  mergeGxrcCityOptions,
  resolveGxrcLocationLabels,
  type GxrcCityOption,
  type GxrcDistrictOption,
} from './components/GxrcRegionPicker'

interface GxrcOptionItem {
  code: number | string
  label: string
}

interface GxrcFilterOptions {
  orderTypes: GxrcOptionItem[]
  workProperties: GxrcOptionItem[]
  paypackages: GxrcOptionItem[]
  degrees: GxrcOptionItem[]
  workAges: GxrcOptionItem[]
  firstDateOptions: GxrcOptionItem[]
  enterpriseProperties: GxrcOptionItem[]
  employeeNumbers: GxrcOptionItem[]
  welfares: GxrcOptionItem[]
}

interface GxrcConfig {
  monitorEnabled: boolean
  monitorIntervalMinutes: number
  monitorActiveHours: string
  keywords: string[]
  targetCities: string[]
  targetDistricts: string[]
  orderType: number
  workProperty: number
  salaryCodes: string[]
  degreeCode: number
  workAge: string
  firstDay: string
  enterpriseProperties: number[]
  welfares: number[]
  employeeNumbers: number[]
  emergencyOnly: number
  onlyOnlineHr: number
  maxJobsPerKeyword: number
  detailBudgetPerRun: number
  dailyDetailBudget: number
  dailyDetailUsed: number
  dailyDetailDate?: string | null
  pendingQueueLimit: number
  pendingQueueResumeLimit: number
  enableExpectFeed: boolean
  enableKeywordSearch: boolean
  monitorMaxScan: number
  fullMaxScan: number
}

const DEFAULT_GXRC_CONFIG: GxrcConfig = {
  monitorEnabled: false,
  monitorIntervalMinutes: 60,
  monitorActiveHours: '08:00-22:00',
  keywords: [],
  targetCities: [],
  targetDistricts: [],
  orderType: 2,
  workProperty: 0,
  salaryCodes: [],
  degreeCode: 0,
  workAge: '',
  firstDay: '',
  enterpriseProperties: [],
  welfares: [],
  employeeNumbers: [],
  emergencyOnly: 0,
  onlyOnlineHr: 0,
  maxJobsPerKeyword: 60,
  detailBudgetPerRun: 30,
  dailyDetailBudget: 150,
  dailyDetailUsed: 0,
  dailyDetailDate: null,
  pendingQueueLimit: 150,
  pendingQueueResumeLimit: 100,
  enableExpectFeed: false,
  enableKeywordSearch: true,
  monitorMaxScan: 60,
  fullMaxScan: 120,
}

const INTERVAL_PRESETS = [
  { minutes: 30, label: '30 分钟' },
  { minutes: 60, label: '60 分钟' },
  { minutes: 120, label: '2 小时' },
] as const

const DEFAULT_FILTER_OPTIONS: GxrcFilterOptions = {
  orderTypes: [
    { code: 2, label: '按更新日（推荐）' },
    { code: 0, label: '智能匹配' },
    { code: 1, label: '按薪资' },
    { code: 3, label: '按回复率' },
    { code: 4, label: '按竞争度' },
  ],
  workProperties: [
    { code: 0, label: '不限' },
    { code: -1, label: '毕业生' },
    { code: 915, label: '全职' },
    { code: 916, label: '兼职' },
    { code: 1009, label: '实习' },
  ],
  paypackages: [
    { code: '', label: '薪资不限' },
    { code: '802,803,804', label: '2K 以内' },
    { code: '805,806', label: '2-4K' },
    { code: '807,808', label: '4-6K' },
    { code: '809', label: '6-8K' },
    { code: '810', label: '8-10K' },
    { code: '811', label: '10-15K' },
    { code: '812', label: '15-20K' },
    { code: '813', label: '20-30K' },
    { code: '1039', label: '30-50K' },
    { code: '1040', label: '50K 以上' },
  ],
  degrees: [
    { code: 0, label: '学历不限' },
    { code: 351, label: '初中以下' },
    { code: 352, label: '初中' },
    { code: 353, label: '高中' },
    { code: 354, label: '中专' },
    { code: 355, label: '大专' },
    { code: 356, label: '本科' },
    { code: 357, label: '研究生' },
    { code: 358, label: '硕士' },
    { code: 359, label: '博士' },
    { code: 360, label: '博士后' },
  ],
  workAges: [
    { code: '', label: '经验不限' },
    { code: '1 TO *', label: '1 年以上' },
    { code: '3 TO *', label: '3 年以上' },
    { code: '5 TO *', label: '5 年以上' },
    { code: '8 TO *', label: '8 年以上' },
    { code: '12 TO *', label: '12 年以上' },
  ],
  firstDateOptions: [
    { code: '', label: '不限发布时间（推荐）' },
    { code: '1Day', label: '近 1 天首发' },
    { code: '3Day', label: '近 3 天首发' },
    { code: '7Day', label: '近 7 天首发' },
    { code: '14Day', label: '近 14 天首发' },
    { code: '30Day', label: '近 30 天首发' },
  ],
  enterpriseProperties: [
    { code: 871, label: '国有单位' },
    { code: 882, label: '事业单位' },
    { code: 1564, label: '党政机关' },
    { code: 1565, label: '行政机关' },
    { code: 873, label: '民营企业' },
    { code: 874, label: '股份制' },
    { code: 875, label: '三资' },
    { code: 879, label: '有限责任公司' },
    { code: 881, label: '民办非企业' },
  ],
  employeeNumbers: [
    { code: 503, label: '1-50 人' },
    { code: 504, label: '51-100 人' },
    { code: 505, label: '101-300 人' },
    { code: 506, label: '301-500 人' },
    { code: 507, label: '501-1000 人' },
    { code: 508, label: '1001 人以上' },
  ],
  welfares: [
    { code: 1063, label: '周末双休' },
    { code: 1064, label: '五险' },
    { code: 1065, label: '住房公积金' },
    { code: 1066, label: '带薪年假' },
    { code: 1067, label: '年终奖金' },
    { code: 1068, label: '交通补贴' },
    { code: 1069, label: '餐补' },
    { code: 1070, label: '话费补贴' },
    { code: 1071, label: '专业培训' },
    { code: 1072, label: '定期体检' },
    { code: 1073, label: '弹性工作' },
    { code: 1074, label: '员工旅游' },
    { code: 1075, label: '节日福利' },
    { code: 1076, label: '免费班车' },
    { code: 1077, label: '股票期权' },
    { code: 1078, label: '绩效奖金' },
    { code: 1079, label: '高温补贴' },
    { code: 1080, label: '餐饮补贴' },
    { code: 1081, label: '住房补贴' },
    { code: 1082, label: '补充医疗保险' },
    { code: 1083, label: '包吃' },
    { code: 1084, label: '包住' },
  ],
}

function parseKeywords(raw: string): string[] {
  const seen = new Set<string>()
  const out: string[] = []
  for (const part of raw.split(/[,，、\n]+/)) {
    const t = part.trim()
    if (t && !seen.has(t)) {
      seen.add(t)
      out.push(t)
    }
  }
  return out
}

function toNumberArray(raw: unknown): number[] {
  if (!Array.isArray(raw)) return []
  const out: number[] = []
  for (const item of raw) {
    const n = Number(item)
    if (Number.isFinite(n) && !out.includes(n)) out.push(n)
  }
  return out
}

function toStringArray(raw: unknown): string[] {
  if (!Array.isArray(raw)) return []
  const out: string[] = []
  for (const item of raw) {
    const s = String(item ?? '').trim()
    if (s && !out.includes(s)) out.push(s)
  }
  return out
}

function normalizeGxrcConfig(raw: Record<string, unknown>): GxrcConfig {
  return {
    ...DEFAULT_GXRC_CONFIG,
    ...(raw as Partial<GxrcConfig>),
    monitorEnabled: Boolean(raw.monitorEnabled),
    enableExpectFeed: Boolean(raw.enableExpectFeed),
    enableKeywordSearch: raw.enableKeywordSearch === undefined ? true : Boolean(raw.enableKeywordSearch),
    emergencyOnly: raw.emergencyOnly === true || Number(raw.emergencyOnly) === 1 ? 1 : 0,
    onlyOnlineHr: raw.onlyOnlineHr === true || Number(raw.onlyOnlineHr) === 1 ? 1 : 0,
    keywords: toStringArray(raw.keywords),
    targetCities: toStringArray(raw.targetCities),
    targetDistricts: toStringArray(raw.targetDistricts),
    salaryCodes: toStringArray(raw.salaryCodes),
    enterpriseProperties: toNumberArray(raw.enterpriseProperties),
    welfares: toNumberArray(raw.welfares),
    employeeNumbers: toNumberArray(raw.employeeNumbers),
    orderType: Number.isFinite(Number(raw.orderType)) ? Number(raw.orderType) : 2,
    workProperty: Number.isFinite(Number(raw.workProperty)) ? Number(raw.workProperty) : 0,
    degreeCode: Number.isFinite(Number(raw.degreeCode)) ? Number(raw.degreeCode) : 0,
    workAge: typeof raw.workAge === 'string' ? raw.workAge : '',
    firstDay: typeof raw.firstDay === 'string' ? raw.firstDay : '',
    monitorActiveHours:
      typeof raw.monitorActiveHours === 'string' && raw.monitorActiveHours.trim()
        ? raw.monitorActiveHours
        : '08:00-22:00',
    monitorIntervalMinutes: Math.max(15, Number(raw.monitorIntervalMinutes) || 60),
    maxJobsPerKeyword: Math.max(10, Number(raw.maxJobsPerKeyword) || 60),
    detailBudgetPerRun: Math.max(0, Number(raw.detailBudgetPerRun ?? 30)),
    dailyDetailBudget: Math.max(0, Number(raw.dailyDetailBudget ?? 150)),
    dailyDetailUsed: Math.max(0, Number(raw.dailyDetailUsed ?? 0)),
    pendingQueueLimit: Math.max(0, Number(raw.pendingQueueLimit ?? 150)),
    pendingQueueResumeLimit: Math.max(0, Number(raw.pendingQueueResumeLimit ?? 100)),
    monitorMaxScan: Math.max(10, Number(raw.monitorMaxScan) || 60),
    fullMaxScan: Math.max(10, Number(raw.fullMaxScan) || 120),
  }
}

function mergeFilterOptions(remote?: Partial<GxrcFilterOptions> | null): GxrcFilterOptions {
  if (!remote || typeof remote !== 'object') return DEFAULT_FILTER_OPTIONS
  const pick = <K extends keyof GxrcFilterOptions>(key: K): GxrcOptionItem[] => {
    const arr = remote[key]
    return Array.isArray(arr) && arr.length > 0 ? arr : DEFAULT_FILTER_OPTIONS[key]
  }
  return {
    orderTypes: pick('orderTypes'),
    workProperties: pick('workProperties'),
    paypackages: pick('paypackages'),
    degrees: pick('degrees'),
    workAges: pick('workAges'),
    firstDateOptions: pick('firstDateOptions'),
    enterpriseProperties: pick('enterpriseProperties'),
    employeeNumbers: pick('employeeNumbers'),
    welfares: pick('welfares'),
  }
}

function serializeGxrcDraft(cfg: GxrcConfig, keywords: string[]): string {
  return JSON.stringify({
    monitorEnabled: cfg.monitorEnabled,
    monitorIntervalMinutes: cfg.monitorIntervalMinutes,
    monitorActiveHours: cfg.monitorActiveHours.trim(),
    keywords,
    targetCities: cfg.targetCities,
    targetDistricts: cfg.targetDistricts,
    orderType: cfg.orderType,
    workProperty: cfg.workProperty,
    salaryCodes: cfg.salaryCodes,
    degreeCode: cfg.degreeCode,
    workAge: cfg.workAge,
    firstDay: cfg.firstDay,
    enterpriseProperties: cfg.enterpriseProperties,
    welfares: cfg.welfares,
    employeeNumbers: cfg.employeeNumbers,
    emergencyOnly: cfg.emergencyOnly,
    onlyOnlineHr: cfg.onlyOnlineHr,
    maxJobsPerKeyword: cfg.maxJobsPerKeyword,
    detailBudgetPerRun: cfg.detailBudgetPerRun,
    dailyDetailBudget: cfg.dailyDetailBudget,
    pendingQueueLimit: cfg.pendingQueueLimit,
    pendingQueueResumeLimit: cfg.pendingQueueResumeLimit,
    enableExpectFeed: cfg.enableExpectFeed,
    enableKeywordSearch: cfg.enableKeywordSearch,
    monitorMaxScan: cfg.monitorMaxScan,
    fullMaxScan: cfg.fullMaxScan,
  })
}

export default function GxrcPage() {
  const { mode } = usePlatformLimitsMode()
  const allowHigherLimits = mode?.unrestricted !== false

  const [config, setConfig] = useState<GxrcConfig>(DEFAULT_GXRC_CONFIG)
  const [savedSnapshot, setSavedSnapshot] = useState<GxrcConfig | null>(null)
  const [cityOptions, setCityOptions] = useState<GxrcCityOption[]>(DEFAULT_GXRC_CITY_OPTIONS)
  const [allGuangxiOption, setAllGuangxiOption] = useState<GxrcDistrictOption>(ALL_GUANGXI_OPTION)
  const [filterOptions, setFilterOptions] = useState<GxrcFilterOptions>(DEFAULT_FILTER_OPTIONS)
  const [keywordsInput, setKeywordsInput] = useState('')
  const [configLoaded, setConfigLoaded] = useState(false)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [saving, setSaving] = useState(false)
  const [saveNotice, setSaveNotice] = useState<{ ok: boolean; text: string } | null>(null)
  const [configSavedSeq, setConfigSavedSeq] = useState(0)
  const [showAdvancedTags, setShowAdvancedTags] = useState(false)
  const [showAdvancedLimits, setShowAdvancedLimits] = useState(false)

  const [resumeError, setResumeError] = useState<string | null>(null)
  const [resuming, setResuming] = useState(false)
  const [switchToken, setSwitchToken] = useState<string | null>(null)
  const [switchBusy, setSwitchBusy] = useState(false)
  const [switchMessage, setSwitchMessage] = useState('')

  const switchAccount = async (confirmation?: string) => {
    if (switchBusy) return
    setSwitchBusy(true)
    setSwitchMessage('')
    try {
      const res = await fetch(API_BASE + '/api/gxrc/account/switch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ confirmation }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) throw new Error(data.message || '暂时无法核对账号，请稍后重试')
      if (data.confirmation) {
        setSwitchToken(data.confirmation)
      } else {
        setSwitchToken(null)
        if (data.switched) {
          // 清理旧账号仍在前端内存中的卡片、意向和任务快照。
          window.location.reload()
          return
        }
        setSwitchMessage(data.message)
      }
    } catch (error) {
      setSwitchToken(null)
      setSwitchMessage(error instanceof Error ? error.message : '核对账号失败，请重试')
    } finally {
      setSwitchBusy(false)
    }
  }

  const loadConfig = useCallback(async (limitsOnly = false) => {
    try {
      setLoadError(null)
      const res = await fetch(`${API_BASE}/api/gxrc/config`, { cache: 'no-store' })
      const data = await res.json().catch(() => null)
      if (!res.ok || !data?.success) {
        setLoadError(data?.message || `读取广西人才网配置失败（HTTP ${res.status}）`)
        return
      }
      const rawCfg = (data.data ?? data.config) as Record<string, unknown> | undefined
      if (rawCfg && typeof rawCfg === 'object') {
        const loaded = normalizeGxrcConfig(rawCfg)
        if (limitsOnly) {
          const limitsPatch = {
            monitorMaxScan: loaded.monitorMaxScan,
            fullMaxScan: loaded.fullMaxScan,
            maxJobsPerKeyword: loaded.maxJobsPerKeyword,
            detailBudgetPerRun: loaded.detailBudgetPerRun,
            dailyDetailBudget: loaded.dailyDetailBudget,
            dailyDetailUsed: loaded.dailyDetailUsed,
          }
          setConfig((prev) => ({ ...prev, ...limitsPatch }))
          setSavedSnapshot((prev) => (prev ? { ...prev, ...limitsPatch } : prev))
        } else {
          setConfig(loaded)
          setSavedSnapshot(loaded)
          setKeywordsInput(loaded.keywords.join('、'))
        }
      }
      if (Array.isArray(data.cityOptions) && data.cityOptions.length > 0) {
        setCityOptions(mergeGxrcCityOptions(data.cityOptions))
      }
      if (data.allGuangxiOption && typeof data.allGuangxiOption === 'object') {
        const code = String(data.allGuangxiOption.code ?? '1').trim()
        const name = String(data.allGuangxiOption.name ?? '全广西').trim()
        if (code && name) setAllGuangxiOption({ code, name })
      }
      if (data.filterOptions && typeof data.filterOptions === 'object') {
        setFilterOptions(mergeFilterOptions(data.filterOptions))
      }
      setConfigLoaded(true)
    } catch {
      setLoadError('无法连接后端读取广西人才网配置，请确认服务在线后重试')
    }
  }, [])

  useEffect(() => {
    void loadConfig()
  }, [loadConfig])

  const parsedKeywords = useMemo(() => parseKeywords(keywordsInput), [keywordsInput])

  const hasUnsavedChanges = useMemo(() => {
    if (!savedSnapshot) return false
    return serializeGxrcDraft(config, parsedKeywords) !== serializeGxrcDraft(savedSnapshot, savedSnapshot.keywords)
  }, [config, parsedKeywords, savedSnapshot])

  const headerLocationLabels = useMemo(
    () => resolveGxrcLocationLabels(config.targetCities, config.targetDistricts, cityOptions, allGuangxiOption),
    [config.targetCities, config.targetDistricts, cityOptions, allGuangxiOption]
  )

  const hasSelectedRegion = config.targetCities.length > 0 || config.targetDistricts.length > 0

  const toggleNumberChip = (field: 'enterpriseProperties' | 'welfares' | 'employeeNumbers', code: number) => {
    setConfig((prev) => {
      const current = prev[field]
      const next = current.includes(code) ? current.filter((x) => x !== code) : [...current, code]
      return { ...prev, [field]: next }
    })
  }

  const handleResumeAfterRisk = async (triggerMonitorRefresh: () => void) => {
    if (resuming) return
    setResuming(true)
    setResumeError(null)
    try {
      const res = await fetch(`${API_BASE}/api/gxrc/monitor/resume`, { method: 'POST' })
      const data = await res.json().catch(() => null)
      if (res.ok && data?.success) {
        setSaveNotice({ ok: true, text: data.message || '已解除暂停并恢复广西人才网采集' })
        triggerMonitorRefresh()
      } else {
        setResumeError(data?.message || '恢复采集失败，请稍后重试')
      }
    } catch {
      setResumeError('恢复采集失败，请检查后端连接')
    } finally {
      setResuming(false)
    }
  }

  const handleSaveConfig = async (onAfterSave?: () => void) => {
    if (saving) return
    if (!configLoaded && loadError) {
      setSaveNotice({ ok: false, text: '尚未成功读取后端配置，请先点击「重新加载」再保存' })
      return
    }
    setSaving(true)
    setSaveNotice(null)
    try {
      const payload: GxrcConfig = {
        ...config,
        keywords: parsedKeywords,
        monitorIntervalMinutes: Math.max(15, Math.min(1440, Number(config.monitorIntervalMinutes) || 60)),
        monitorMaxScan: Math.max(10, Number(config.monitorMaxScan) || 60),
        fullMaxScan: Math.max(10, Number(config.fullMaxScan) || 120),
        maxJobsPerKeyword: Math.max(10, Number(config.maxJobsPerKeyword) || 60),
        detailBudgetPerRun: Math.max(0, Number(config.detailBudgetPerRun) || 0),
        dailyDetailBudget: Math.max(0, Number(config.dailyDetailBudget) || 0),
      }
      const res = await fetch(`${API_BASE}/api/gxrc/config`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data?.success) {
        const savedRaw = (data.data ?? data.config) as Record<string, unknown> | undefined
        const saved = savedRaw && typeof savedRaw === 'object' ? normalizeGxrcConfig(savedRaw) : payload
        setConfig(saved)
        setSavedSnapshot(saved)
        setKeywordsInput(saved.keywords.join('、'))
        setConfigSavedSeq((n) => n + 1)
        setSaveNotice({ ok: true, text: data.message || '广西人才网采集配置已保存' })
        onAfterSave?.()
      } else {
        setSaveNotice({ ok: false, text: data?.message || '保存配置失败，请检查输入项' })
      }
    } catch {
      setSaveNotice({ ok: false, text: '保存配置失败，请检查后端连接' })
    } finally {
      setSaving(false)
    }
  }

  const activeSalaryCode = config.salaryCodes[0] ?? ''
  const advancedTagCount =
    config.enterpriseProperties.length + config.employeeNumbers.length + config.welfares.length
  const activeFilterCount =
    (config.orderType !== 2 ? 1 : 0) +
    (activeSalaryCode ? 1 : 0) +
    (config.degreeCode !== 0 ? 1 : 0) +
    (config.workAge ? 1 : 0) +
    (config.firstDay ? 1 : 0) +
    (config.emergencyOnly === 1 ? 1 : 0) +
    (config.onlyOnlineHr === 1 ? 1 : 0) +
    advancedTagCount

  const resetJobFilters = () => {
    setConfig((prev) => ({
      ...prev,
      orderType: 2,
      salaryCodes: [],
      degreeCode: 0,
      workAge: '',
      firstDay: '',
      emergencyOnly: 0,
      onlyOnlineHr: 0,
      enterpriseProperties: [],
      employeeNumbers: [],
      welfares: [],
    }))
  }

  return (
    <PlatformWorkbenchShell
      platform="gxrc"
      brandIcon={<PlatformBrandLogo platform="gxrc" className="h-9 w-9 rounded-xl shadow-xs" />}
      autoDeliverEnabled={false}
      dailyDeliverLimit={0}
      monitorEnabled={config.monitorEnabled}
      monitorIntervalMinutes={config.monitorIntervalMinutes}
      monitorMaxScan={config.monitorMaxScan}
      fullMaxScan={config.fullMaxScan}
      monitorDetailClickLimit={config.detailBudgetPerRun}
      fullDetailClickLimit={config.detailBudgetPerRun}
      monitorDailyDetailLimit={config.dailyDetailBudget}
      targetCities={headerLocationLabels}
      configSavedSeq={configSavedSeq}
      enableExpectFeed={config.enableExpectFeed}
      enableKeywordSearch={config.enableKeywordSearch}
      hasPlatformKeywords={parsedKeywords.length > 0 && hasSelectedRegion}
      onChangeEnableExpectFeed={(enabled) => setConfig((prev) => ({ ...prev, enableExpectFeed: enabled }))}
      onChangeEnableKeywordSearch={(enabled) => setConfig((prev) => ({ ...prev, enableKeywordSearch: enabled }))}
      onExpectationsAutoEnabled={() => {
        setConfig((prev) => ({ ...prev, enableExpectFeed: true }))
        void loadConfig()
      }}
      onExpectationsSynced={() => {
        void loadConfig()
      }}
      renderConfigSaveAction={({ triggerMonitorRefresh }) => (
        <Button
          type="button"
          size="sm"
          disabled={saving}
          onClick={() => void handleSaveConfig(triggerMonitorRefresh)}
          className="h-8 rounded-full px-3.5 text-xs"
        >
          <BiSave className="mr-1 text-sm" />
          <span>{saving ? '保存中…' : '保存配置'}</span>
          {hasUnsavedChanges && !saving && (
            <span
              aria-label="有未保存改动"
              className="ml-1.5 h-1.5 w-1.5 rounded-full bg-amber-300 ring-2 ring-amber-300/40"
            />
          )}
        </Button>
      )}
      renderMonitorNotice={({ monitorStatus, triggerMonitorRefresh }) => {
        const hasAccountMismatch = Boolean(
          monitorStatus?.accountMismatchWarning || monitorStatus?.lastRun?.status === 'ACCOUNT_MISMATCH'
        )
        return (
          <>
            {monitorStatus?.pausedByRisk && (
              <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-rose-500/40 bg-card px-4 py-3 text-xs shadow-xs">
                <div className="space-y-0.5 text-rose-900 dark:text-rose-200">
                  <div className="font-semibold">广西人才网触发安全验证或登录过期，采集已安全暂停</div>
                  <div className="text-[11.5px] opacity-85">
                    已采集的岗位数据均已保留。请先在受控浏览器中完成验证或重新登录，随后点击右侧按钮恢复采集。
                  </div>
                  {resumeError && (
                    <p role="alert" className="mt-1">
                      {resumeError}
                    </p>
                  )}
                </div>
                <div className="flex flex-wrap items-center gap-2">
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => {
                      setResumeError(null)
                      void openRiskVerifyInControlledBrowser(monitorStatus.riskVerifyUrl || 'https://s.gxrc.com/', 'gxrc')
                        .then((result) => {
                          if (!result.opened) {
                            setResumeError(
                              result.message || '未能自动打开择栖专用采集窗口，请直接切到该窗口完成验证后再继续采集'
                            )
                          }
                        })
                    }}
                    className="h-8 text-xs border-rose-500/40 text-rose-700 dark:text-rose-200"
                  >
                    <ExternalLink className="mr-1 h-3.5 w-3.5" />
                    打开验证页
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    disabled={resuming}
                    onClick={() => void handleResumeAfterRisk(triggerMonitorRefresh)}
                    className="h-8 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                  >
                    <Play className="mr-1 h-3.5 w-3.5" />
                    {resuming ? '恢复中…' : '已完成验证，继续采集'}
                  </Button>
                </div>
              </div>
            )}

            {hasAccountMismatch && (
              <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-amber-500/45 bg-card px-4 py-3 text-xs shadow-xs">
                <div className="flex items-start gap-2.5 min-w-0 flex-1">
                  <span className="mt-0.5 inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-amber-500/15 text-amber-700 dark:text-amber-300">
                    <AlertTriangle className="h-4 w-4" aria-hidden="true" />
                  </span>
                  <div className="space-y-0.5 text-amber-950 dark:text-amber-100">
                    <div className="font-semibold">检测到广西人才网登录账号发生变化，个人同步已暂停</div>
                    <div className="text-[11.5px] opacity-85">
                      为避免混淆不同账号的收藏、意向与投递记录，请核对当前登录账号并完成切换，或切回原账号继续使用。
                    </div>
                    {switchMessage && (
                      <p role="status" className="mt-1 font-medium text-foreground">
                        {switchMessage}
                      </p>
                    )}
                  </div>
                </div>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={switchBusy || saving || hasUnsavedChanges}
                  onClick={() => void switchAccount()}
                  className="h-8 shrink-0 border-amber-500/45 text-xs text-amber-800 hover:bg-amber-500/10 dark:text-amber-200"
                >
                  {switchBusy ? '核对中…' : hasUnsavedChanges ? '请先保存配置' : '核对并切换账号'}
                </Button>
              </div>
            )}

            <ConfirmDialog
              open={Boolean(switchToken)}
              title="切换广西人才网同步账号？"
              description="原账号的收藏、意向和投后记录会在本机保留，切回后恢复。原简历保留为本地母版。已有求职方向、岗位和本地星标仍可使用。切换后定时监控和推荐流将关闭，请先核对方向及绑定的简历。"
              tone="warning"
              confirmLabel="确认切换"
              loading={switchBusy}
              onClose={() => setSwitchToken(null)}
              onConfirm={() => {
                if (switchToken) void switchAccount(switchToken)
              }}
            />
          </>
        )
      }}
      renderConfigPanel={({ monitorStatus }) => {
        const hasAccountMismatch = Boolean(
          monitorStatus?.accountMismatchWarning || monitorStatus?.lastRun?.status === 'ACCOUNT_MISMATCH'
        )
        return (
        <div className="space-y-4">
          {/* 顶部紧凑不透明说明条（纯白/玉瓷实底，绝不透出背景立绘） */}
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-card px-4 py-3 text-xs shadow-[0_1px_2px_rgba(15,23,42,0.05)]">
            <div className="flex items-start sm:items-center gap-2.5 min-w-0 flex-1">
              <span className="mt-0.5 sm:mt-0 inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-emerald-600/12 text-emerald-700 dark:text-emerald-300">
                <ShieldCheck className="h-4 w-4" aria-hidden="true" />
              </span>
              <p className="leading-relaxed text-foreground/85">
                <span className="font-semibold text-foreground">纯采集与原页直达</span>
                <span className="mx-1.5 text-muted-foreground/60">·</span>
                先在顶栏登录广西人才网账号即可按条件自动采集与筛选岗位；暂不支持自动群投，看中后可点「前往原页」在浏览器确认投递。
              </p>
            </div>
            <Link
              href="/soe?tab=config"
              className="inline-flex shrink-0 items-center gap-1 rounded-full border border-primary/25 bg-primary/[0.06] px-3 py-1.5 text-xs font-medium text-primary hover:bg-primary/12 transition-colors whitespace-nowrap"
            >
              <span>广西事业单位公告</span>
              <ArrowRight className="h-3.5 w-3.5" aria-hidden="true" />
            </Link>
          </div>

          {loadError && (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-2xl border border-amber-500/40 bg-card px-4 py-2.5 text-xs text-amber-800 dark:text-amber-200 shadow-xs">
              <span>{loadError}</span>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => void loadConfig()}
                className="h-7 px-2.5 text-xs"
              >
                <RefreshCw className="mr-1 h-3 w-3" />
                重新加载
              </Button>
            </div>
          )}

          {saveNotice && (
            <div
              role="status"
              className={`rounded-2xl border bg-card px-4 py-2.5 text-xs shadow-xs ${
                saveNotice.ok
                  ? 'border-emerald-500/40 text-emerald-700 dark:text-emerald-300'
                  : 'border-rose-500/40 text-rose-700 dark:text-rose-300'
              }`}
            >
              {saveNotice.text}
            </div>
          )}

          {/* 卡 1：采集地区与搜索目标（整宽舒展，15 城芯片与区县细选一目了然） */}
          <Card>
            <CardHeader className="pb-3">
              <CardTitle className="text-sm font-semibold flex items-center gap-2">
                <MapPin className="h-4 w-4 text-primary" />
                采集地区与搜索目标
              </CardTitle>
            </CardHeader>
            <CardContent className="space-y-5">
              <GxrcRegionPicker
                cityOptions={cityOptions}
                allGuangxiOption={allGuangxiOption}
                selectedCities={config.targetCities}
                selectedDistricts={config.targetDistricts}
                onChange={({ targetCities, targetDistricts }) =>
                  setConfig((prev) => ({ ...prev, targetCities, targetDistricts }))
                }
              />

              <div className="grid grid-cols-1 gap-4 border-t border-border/60 pt-4 lg:grid-cols-2 lg:items-start">
                <div className="space-y-1.5">
                  <div className="flex items-center justify-between gap-2">
                    <Label htmlFor="gxrc-keywords" className="text-xs font-medium">
                      搜索关键词
                    </Label>
                    <span className="text-[11px] text-muted-foreground">多个词用顿号或逗号隔开</span>
                  </div>
                  <Input
                    id="gxrc-keywords"
                    value={keywordsInput}
                    onChange={(e) => setKeywordsInput(e.target.value)}
                    placeholder="例如：会计、行政专员、Java开发、新媒体运营"
                    className="h-9 text-xs privacy-mask"
                  />
                  <p className="text-[11px] text-muted-foreground">
                    留空时若已绑定上方求职方向，将按方向关键词自动搜索。
                  </p>
                </div>

                <div className="space-y-1.5">
                  <div className="flex items-center justify-between gap-2">
                    <Label className="text-xs font-medium flex items-center gap-1.5">
                      <GraduationCap className="h-3.5 w-3.5 text-primary" />
                      <span>工作性质</span>
                    </Label>
                    {config.workProperty === -1 && (
                      <span className="rounded-full bg-primary/12 px-2 py-0.5 text-[10.5px] font-medium text-primary">
                        已启用毕业生专区
                      </span>
                    )}
                  </div>
                  <div className="flex flex-wrap gap-1.5" role="radiogroup" aria-label="工作性质筛选">
                    {filterOptions.workProperties.map((opt) => {
                      const code = Number(opt.code)
                      const active = config.workProperty === code
                      return (
                        <button
                          key={String(opt.code)}
                          type="button"
                          role="radio"
                          aria-checked={active}
                          onClick={() => setConfig((prev) => ({ ...prev, workProperty: code }))}
                          className={`rounded-lg border px-3 py-1.5 text-xs transition-colors cursor-pointer ${
                            active
                              ? 'border-primary bg-primary text-primary-foreground font-medium shadow-2xs'
                              : 'border-border/80 bg-card hover:border-primary/45 text-foreground/85'
                          }`}
                        >
                          {opt.label}
                        </button>
                      )
                    })}
                  </div>
                  <p className="text-[11px] text-muted-foreground">
                    选择「毕业生」可优先筛选广西高校毕业生专区岗位，具体招聘要求请以岗位详情为准。
                  </p>
                </div>
              </div>
            </CardContent>
          </Card>

          {/* 卡 2：搜索排序与职位筛选 */}
          <Card>
            <CardHeader className="pb-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <CardTitle className="text-sm font-semibold flex flex-wrap items-center gap-2">
                  <Filter className="h-4 w-4 text-primary" />
                  <span>搜索排序与职位筛选</span>
                  {activeFilterCount > 0 && (
                    <span className="inline-flex items-center rounded-full bg-primary/10 px-2.5 py-0.5 text-[11px] font-medium text-primary tabular-nums">
                      已设 {activeFilterCount} 项筛选
                    </span>
                  )}
                </CardTitle>
                {activeFilterCount > 0 && (
                  <button
                    type="button"
                    onClick={resetJobFilters}
                    className="inline-flex items-center gap-1 rounded-full px-2.5 py-1 text-[11px] font-medium text-muted-foreground hover:bg-muted/70 hover:text-foreground transition-colors cursor-pointer"
                  >
                    <RotateCcw className="h-3 w-3" aria-hidden="true" />
                    恢复默认筛选
                  </button>
                )}
              </div>
            </CardHeader>
            <CardContent className="space-y-4">
              <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-5">
                <div className="space-y-1.5">
                  <Label htmlFor="gxrc-order-type" className="text-xs">
                    排序方式
                  </Label>
                  <Select
                    id="gxrc-order-type"
                    value={String(config.orderType)}
                    onChange={(e) => setConfig((prev) => ({ ...prev, orderType: Number(e.target.value) }))}
                    className="h-9 text-xs"
                  >
                    {filterOptions.orderTypes.map((opt) => (
                      <option key={String(opt.code)} value={String(opt.code)}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                </div>

                <div className="space-y-1.5">
                  <Label htmlFor="gxrc-salary" className="text-xs">
                    月薪范围
                  </Label>
                  <Select
                    id="gxrc-salary"
                    value={activeSalaryCode}
                    onChange={(e) => {
                      const val = e.target.value.trim()
                      setConfig((prev) => ({ ...prev, salaryCodes: val ? [val] : [] }))
                    }}
                    className="h-9 text-xs privacy-mask"
                  >
                    {filterOptions.paypackages.map((opt) => (
                      <option key={String(opt.code)} value={String(opt.code)}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                </div>

                <div className="space-y-1.5">
                  <Label htmlFor="gxrc-degree" className="text-xs">
                    学历要求
                  </Label>
                  <Select
                    id="gxrc-degree"
                    value={String(config.degreeCode)}
                    onChange={(e) => setConfig((prev) => ({ ...prev, degreeCode: Number(e.target.value) || 0 }))}
                    className="h-9 text-xs"
                  >
                    {filterOptions.degrees.map((opt) => (
                      <option key={String(opt.code)} value={String(opt.code)}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                </div>

                <div className="space-y-1.5">
                  <Label htmlFor="gxrc-work-age" className="text-xs">
                    工作经验
                  </Label>
                  <Select
                    id="gxrc-work-age"
                    value={config.workAge}
                    onChange={(e) => setConfig((prev) => ({ ...prev, workAge: e.target.value }))}
                    className="h-9 text-xs"
                  >
                    {filterOptions.workAges.map((opt) => (
                      <option key={String(opt.code)} value={String(opt.code)}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                </div>

                <div className="space-y-1.5">
                  <Label htmlFor="gxrc-first-day" className="text-xs">
                    发布时间
                  </Label>
                  <Select
                    id="gxrc-first-day"
                    value={config.firstDay}
                    onChange={(e) => setConfig((prev) => ({ ...prev, firstDay: e.target.value }))}
                    className="h-9 text-xs"
                  >
                    {filterOptions.firstDateOptions.map((opt) => (
                      <option key={String(opt.code)} value={String(opt.code)}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                </div>
              </div>

              <div className="flex flex-wrap items-center gap-x-5 gap-y-2.5 rounded-xl border border-border/75 bg-muted/30 px-3.5 py-2.5 text-xs">
                <label className="inline-flex items-center gap-2 cursor-pointer">
                  <Switch
                    checked={config.emergencyOnly === 1}
                    onCheckedChange={(checked) => setConfig((prev) => ({ ...prev, emergencyOnly: checked ? 1 : 0 }))}
                  />
                  <span className="font-medium text-foreground">仅看急聘岗位</span>
                </label>
                <span className="h-4 w-px bg-border/80 hidden sm:inline-block" aria-hidden="true" />
                <label className="inline-flex items-center gap-2 cursor-pointer">
                  <Switch
                    checked={config.onlyOnlineHr === 1}
                    onCheckedChange={(checked) => setConfig((prev) => ({ ...prev, onlyOnlineHr: checked ? 1 : 0 }))}
                  />
                  <span className="font-medium text-foreground">仅看在线 HR</span>
                </label>
                <span className="text-[11px] text-muted-foreground sm:ml-auto">
                  建议保持「按更新日」排序且发布时间不限，避免漏掉近期刷新岗位
                </span>
              </div>

              <CollapsibleSection
                variant="nested"
                title="企业性质、规模与福利筛选"
                summary={advancedTagCount > 0 ? `已选 ${advancedTagCount} 项` : '默认不限，按需展开勾选'}
                expandLabel="展开筛选"
                collapseLabel="收起"
                open={showAdvancedTags}
                onOpenChange={setShowAdvancedTags}
              >
                <div className="space-y-4">
                  {/* 企业性质 */}
                  <div className="space-y-2">
                    <div className="flex items-center justify-between gap-2">
                      <Label className="text-xs font-medium">企业性质（可多选）</Label>
                      {config.enterpriseProperties.length > 0 && (
                        <button
                          type="button"
                          onClick={() => setConfig((prev) => ({ ...prev, enterpriseProperties: [] }))}
                          className="text-[11px] text-muted-foreground hover:text-rose-600 cursor-pointer"
                        >
                          清空 ({config.enterpriseProperties.length})
                        </button>
                      )}
                    </div>
                    <div className="flex flex-wrap gap-1.5">
                      {filterOptions.enterpriseProperties.map((opt) => {
                        const code = Number(opt.code)
                        const active = config.enterpriseProperties.includes(code)
                        return (
                          <button
                            key={String(opt.code)}
                            type="button"
                            aria-pressed={active}
                            onClick={() => toggleNumberChip('enterpriseProperties', code)}
                            className={`rounded-full border px-2.5 py-1 text-xs transition-colors cursor-pointer ${
                              active
                                ? 'border-primary bg-primary/12 text-primary font-medium'
                                : 'border-border/80 bg-card hover:border-primary/45 text-foreground/85'
                            }`}
                          >
                            {opt.label}
                          </button>
                        )
                      })}
                    </div>
                  </div>

                  {/* 企业规模 */}
                  <div className="space-y-2">
                    <div className="flex items-center justify-between gap-2">
                      <Label className="text-xs font-medium">企业规模（可多选）</Label>
                      {config.employeeNumbers.length > 0 && (
                        <button
                          type="button"
                          onClick={() => setConfig((prev) => ({ ...prev, employeeNumbers: [] }))}
                          className="text-[11px] text-muted-foreground hover:text-rose-600 cursor-pointer"
                        >
                          清空 ({config.employeeNumbers.length})
                        </button>
                      )}
                    </div>
                    <div className="flex flex-wrap gap-1.5">
                      {filterOptions.employeeNumbers.map((opt) => {
                        const code = Number(opt.code)
                        const active = config.employeeNumbers.includes(code)
                        return (
                          <button
                            key={String(opt.code)}
                            type="button"
                            aria-pressed={active}
                            onClick={() => toggleNumberChip('employeeNumbers', code)}
                            className={`rounded-full border px-2.5 py-1 text-xs transition-colors cursor-pointer ${
                              active
                                ? 'border-primary bg-primary/12 text-primary font-medium'
                                : 'border-border/80 bg-card hover:border-primary/45 text-foreground/85'
                            }`}
                          >
                            {opt.label}
                          </button>
                        )
                      })}
                    </div>
                  </div>

                  {/* 福利标签 */}
                  <div className="space-y-2">
                    <div className="flex items-center justify-between gap-2">
                      <Label className="text-xs font-medium">福利亮点（可多选）</Label>
                      {config.welfares.length > 0 && (
                        <button
                          type="button"
                          onClick={() => setConfig((prev) => ({ ...prev, welfares: [] }))}
                          className="text-[11px] text-muted-foreground hover:text-rose-600 cursor-pointer"
                        >
                          清空 ({config.welfares.length})
                        </button>
                      )}
                    </div>
                    <div className="flex flex-wrap gap-1.5">
                      {filterOptions.welfares.map((opt) => {
                        const code = Number(opt.code)
                        const active = config.welfares.includes(code)
                        return (
                          <button
                            key={String(opt.code)}
                            type="button"
                            aria-pressed={active}
                            onClick={() => toggleNumberChip('welfares', code)}
                            className={`rounded-full border px-2.5 py-1 text-xs transition-colors cursor-pointer ${
                              active
                                ? 'border-primary bg-primary/12 text-primary font-medium'
                                : 'border-border/80 bg-card hover:border-primary/45 text-foreground/85'
                            }`}
                          >
                            {opt.label}
                          </button>
                        )
                      })}
                    </div>
                  </div>
                </div>
              </CollapsibleSection>
            </CardContent>
          </Card>

          {/* 卡 3：定时巡检与采集限额（日常控制简洁直观，细节预算收口至高级抽屉） */}
          <Card className={config.monitorEnabled ? 'border-primary/40' : undefined}>
            <CardHeader className="pb-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <CardTitle className="text-sm font-semibold flex flex-wrap items-center gap-2">
                  <BiRadar className={`h-4 w-4 ${config.monitorEnabled ? 'text-primary' : 'text-muted-foreground'}`} />
                  <span>定时巡检与采集限额</span>
                  {config.monitorEnabled ? (
                    <span className="inline-flex items-center gap-1.5 rounded-full bg-primary/12 px-2.5 py-0.5 text-[11px] font-medium text-primary">
                      <span className="h-1.5 w-1.5 rounded-full bg-primary animate-pulse" />
                      已开启 · 每 {config.monitorIntervalMinutes} 分钟
                    </span>
                  ) : (
                    <span className="inline-flex items-center rounded-full bg-muted px-2.5 py-0.5 text-[11px] font-medium text-muted-foreground">
                      已关闭 · 仅手动采集
                    </span>
                  )}
                </CardTitle>
              </div>
            </CardHeader>
            <CardContent className="space-y-4">
              {/* 定时巡检主控与排期 */}
              <div className="rounded-xl border border-border/75 bg-muted/25 px-4 py-3 space-y-3">
                <div className="flex items-center justify-between gap-4">
                  <div className="min-w-0">
                    <div className="text-xs font-semibold text-foreground">开启低频定时巡检</div>
                    <div className="text-[11px] text-muted-foreground mt-0.5">
                      默认关闭；开启后将按设定间隔自动增量扫新岗，多方向按账号串行轮转防风控。
                    </div>
                  </div>
                  <Switch
                    checked={config.monitorEnabled}
                    onCheckedChange={(checked) => setConfig((prev) => ({ ...prev, monitorEnabled: checked }))}
                    aria-label="开启广西人才网低频定时巡检"
                  />
                </div>

                <div className="grid grid-cols-1 gap-3 border-t border-border/60 pt-3 sm:grid-cols-2">
                  <div className="space-y-1.5">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <Label htmlFor="gxrc-interval" className="text-xs">
                        巡检间隔（分钟）
                      </Label>
                      <div className="flex items-center gap-1">
                        {INTERVAL_PRESETS.map((preset) => (
                          <button
                            key={preset.minutes}
                            type="button"
                            onClick={() =>
                              setConfig((prev) => ({ ...prev, monitorIntervalMinutes: preset.minutes }))
                            }
                            className={`rounded-md border px-2 py-0.5 text-[10.5px] transition-colors cursor-pointer ${
                              config.monitorIntervalMinutes === preset.minutes
                                ? 'border-primary bg-primary/12 text-primary font-medium'
                                : 'border-border/80 bg-card text-muted-foreground hover:text-foreground'
                            }`}
                          >
                            {preset.label}
                          </button>
                        ))}
                      </div>
                    </div>
                    <Input
                      id="gxrc-interval"
                      type="number"
                      min={15}
                      max={1440}
                      value={config.monitorIntervalMinutes}
                      onChange={(e) => {
                        const v = Number(e.target.value)
                        if (Number.isFinite(v)) {
                          setConfig((prev) => ({ ...prev, monitorIntervalMinutes: Math.max(0, Math.trunc(v)) }))
                        }
                      }}
                      onBlur={() =>
                        setConfig((prev) => ({
                          ...prev,
                          monitorIntervalMinutes: Math.max(15, Math.min(1440, prev.monitorIntervalMinutes || 60)),
                        }))
                      }
                      className="h-9 text-xs tabular-nums"
                    />
                  </div>

                  <div className="space-y-1.5">
                    <Label htmlFor="gxrc-hours" className="text-xs">
                      允许巡检时段
                    </Label>
                    <Input
                      id="gxrc-hours"
                      value={config.monitorActiveHours}
                      onChange={(e) => setConfig((prev) => ({ ...prev, monitorActiveHours: e.target.value }))}
                      placeholder="08:00-22:00"
                      className="h-9 text-xs tabular-nums"
                    />
                  </div>
                </div>
              </div>

              {/* 岗位池水位闸 */}
              <PendingQueueWaterlineControl
                idPrefix="gxrc"
                pendingQueueLimit={config.pendingQueueLimit}
                pendingQueueResumeLimit={config.pendingQueueResumeLimit}
                pendingQueueCount={monitorStatus?.pendingQueueCount}
                pausedByWaterline={monitorStatus?.pausedByWaterline}
                onChange={({ pendingQueueLimit, pendingQueueResumeLimit }) =>
                  setConfig((prev) => ({
                    ...prev,
                    pendingQueueLimit,
                    pendingQueueResumeLimit,
                  }))
                }
              />

              {/* 折叠收口：高级采集限额（全部 5 项额度 + 全局安全上限条完整保留） */}
              <CollapsibleSection
                variant="nested"
                icon={<SlidersHorizontal className="h-3.5 w-3.5" />}
                title="高级采集限额"
                summary={`快扫 ${config.monitorMaxScan}/轨 · 深度 ${config.fullMaxScan}/轨 · 详情 ${config.detailBudgetPerRun}/轮 · 今日已用 ${config.dailyDetailUsed}/${config.dailyDetailBudget}`}
                expandLabel="展开限额"
                collapseLabel="收起"
                open={showAdvancedLimits}
                onOpenChange={setShowAdvancedLimits}
              >
                <UnrestrictedPlatformLimitsCard variant="banner" onModeChanged={() => void loadConfig(true)} />

                <div className="space-y-3">
                  <div className="space-y-2">
                    <div className="text-[11px] font-medium text-muted-foreground">列表扫描限额（按每个启用方向，每页 30 岗）</div>
                    <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
                      <div className="space-y-1.5">
                        <div className="flex min-h-5 items-center gap-1.5">
                          <Label htmlFor="gxrc-monitor-max" className="text-xs whitespace-nowrap">
                            快扫每轨上限
                          </Label>
                          <InfoTip content="增量快扫或定时巡检时，每个启用方向在站内搜索的扫描上限（按权重公平分配；推荐流使用独立有界额度，不挤占搜索页数）。" />
                        </div>
                        <Input
                          id="gxrc-monitor-max"
                          type="number"
                          min={10}
                          max={allowHigherLimits ? undefined : 200}
                          value={config.monitorMaxScan}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) {
                              setConfig((prev) => ({ ...prev, monitorMaxScan: Math.max(0, Math.trunc(v)) }))
                            }
                          }}
                          onBlur={() =>
                            setConfig((prev) => ({
                              ...prev,
                              monitorMaxScan: Math.max(10, prev.monitorMaxScan || 60),
                            }))
                          }
                          className="h-9 text-xs tabular-nums"
                        />
                      </div>

                      <div className="space-y-1.5">
                        <div className="flex min-h-5 items-center gap-1.5">
                          <Label htmlFor="gxrc-full-max" className="text-xs whitespace-nowrap">
                            深度建库每轨上限
                          </Label>
                          <InfoTip content="执行深度建库时，每个启用方向向后翻页深挖的新岗/归轨上限（自动越过首页已收老岗，单查询仍受页数与全局详情总阀保护）。" />
                        </div>
                        <Input
                          id="gxrc-full-max"
                          type="number"
                          min={10}
                          max={allowHigherLimits ? undefined : 300}
                          value={config.fullMaxScan}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) {
                              setConfig((prev) => ({ ...prev, fullMaxScan: Math.max(0, Math.trunc(v)) }))
                            }
                          }}
                          onBlur={() =>
                            setConfig((prev) => ({
                              ...prev,
                              fullMaxScan: Math.max(10, prev.fullMaxScan || 120),
                            }))
                          }
                          className="h-9 text-xs tabular-nums"
                        />
                      </div>

                      <div className="space-y-1.5">
                        <div className="flex min-h-5 items-center gap-1.5">
                          <Label htmlFor="gxrc-max-kw" className="text-xs whitespace-nowrap">
                            快扫单查询上限
                          </Label>
                          <InfoTip content="增量快扫时单个职位分类或关键词查询的扫描上限；深度建库直接按上方「深度建库每轨上限」执行。" />
                        </div>
                        <Input
                          id="gxrc-max-kw"
                          type="number"
                          min={10}
                          max={allowHigherLimits ? undefined : 200}
                          value={config.maxJobsPerKeyword}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) {
                              setConfig((prev) => ({ ...prev, maxJobsPerKeyword: Math.max(0, Math.trunc(v)) }))
                            }
                          }}
                          onBlur={() =>
                            setConfig((prev) => ({
                              ...prev,
                              maxJobsPerKeyword: Math.max(10, prev.maxJobsPerKeyword || 60),
                            }))
                          }
                          className="h-9 text-xs tabular-nums"
                        />
                      </div>
                    </div>
                  </div>

                  <div className="space-y-2 border-t border-border/60 pt-3">
                    <div className="text-[11px] font-medium text-muted-foreground">岗位详情读取额度（全方向共享总阀，防高频风控）</div>
                    <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                      <div className="space-y-1.5">
                        <div className="flex min-h-5 items-center gap-1.5">
                          <Label htmlFor="gxrc-per-run" className="text-xs whitespace-nowrap">
                            单轮详情上限
                          </Label>
                          <InfoTip content="每轮采集最多打开详情页补全岗位描述的次数。" />
                        </div>
                        <Input
                          id="gxrc-per-run"
                          type="number"
                          min={0}
                          max={allowHigherLimits ? undefined : 100}
                          value={config.detailBudgetPerRun}
                          onChange={(e) => {
                            const v = e.target.valueAsNumber
                            setConfig((prev) => ({
                              ...prev,
                              detailBudgetPerRun: Number.isFinite(v) ? Math.max(0, Math.trunc(v)) : 0,
                            }))
                          }}
                          className="h-9 text-xs tabular-nums"
                        />
                      </div>

                      <div className="space-y-1.5">
                        <div className="flex min-h-5 items-center justify-between gap-2">
                          <div className="flex items-center gap-1.5">
                            <Label htmlFor="gxrc-daily" className="text-xs whitespace-nowrap">
                              每日详情上限
                            </Label>
                            <InfoTip content="当天累计打开详情页的总次数上限，控制访问节奏保护账号。" />
                          </div>
                          <span className="text-[11px] text-muted-foreground tabular-nums whitespace-nowrap shrink-0">
                            今日已用 <strong className="font-semibold text-foreground">{config.dailyDetailUsed}</strong>
                          </span>
                        </div>
                        <Input
                          id="gxrc-daily"
                          type="number"
                          min={0}
                          max={allowHigherLimits ? undefined : 300}
                          value={config.dailyDetailBudget}
                          onChange={(e) => {
                            const v = e.target.valueAsNumber
                            setConfig((prev) => ({
                              ...prev,
                              dailyDetailBudget: Number.isFinite(v) ? Math.max(0, Math.trunc(v)) : 0,
                            }))
                          }}
                          className="h-9 text-xs tabular-nums"
                        />
                      </div>
                    </div>
                  </div>
                </div>

                <p className="text-[11px] text-muted-foreground leading-relaxed">
                  新岗位、描述不完整或薪资等条件有变化时，会按额度核对详情。普通复扫不重复读取详情，也不会自动查看联系方式。
                </p>
              </CollapsibleSection>
            </CardContent>
          </Card>

          {!hasAccountMismatch && (
            <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-card px-4 py-3 text-xs shadow-[0_1px_2px_rgba(15,23,42,0.04)]">
              <div className="space-y-0.5 min-w-0 flex-1">
                <div className="font-medium text-foreground/90">切换广西人才网同步账号</div>
                <div className="text-[11.5px] text-muted-foreground">
                  仅在更换广西人才网登录账号时使用：先在顶栏登录新账号，再核对并按账号隔离本机收藏、意向与投递记录。
                </div>
                {switchMessage && (
                  <p role="status" className="pt-0.5 text-foreground">
                    {switchMessage}
                  </p>
                )}
              </div>
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={switchBusy || saving || hasUnsavedChanges}
                onClick={() => void switchAccount()}
                className="h-8 shrink-0 text-xs"
              >
                {switchBusy ? '核对中…' : hasUnsavedChanges ? '请先保存配置' : '核对并切换账号'}
              </Button>
            </div>
          )}
        </div>
        )
      }}
    />
  )
}
