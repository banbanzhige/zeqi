'use client'

import { useCallback, useEffect, useMemo, useState } from 'react'
import { BiRadar, BiSave } from 'react-icons/bi'
import { ExternalLink, Globe, Play, ShieldAlert } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Switch } from '@/components/ui/switch'
import { API_BASE } from '@/lib/api'
import { openRiskVerifyInControlledBrowser } from '@/lib/controlled-browser'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import PendingQueueWaterlineControl from '@/app/components/PendingQueueWaterlineControl'
import ManualBatchDeliverLimitCard from '@/app/components/ManualBatchDeliverLimitCard'
import UnrestrictedPlatformLimitsCard, { usePlatformLimitsMode } from '@/app/components/UnrestrictedPlatformLimitsCard'
import { PlatformWorkbenchShell } from '@/app/components/workbench'
import WpinRegionPicker, { WPIN_TARGET_REGION_LIMIT } from './components/WpinRegionPicker'

interface WpinConfig {
  monitorEnabled: boolean
  monitorIntervalMinutes: number
  monitorActiveHours: string
  keywords: string[]
  targetRegions: string[]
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
  manualBatchDeliverLimit: number
}

const DEFAULT_WPIN_CONFIG: WpinConfig = {
  monitorEnabled: false,
  monitorIntervalMinutes: 120,
  monitorActiveHours: '08:00-23:00',
  keywords: [],
  targetRegions: [],
  maxJobsPerKeyword: 60,
  detailBudgetPerRun: 30,
  dailyDetailBudget: 150,
  dailyDetailUsed: 0,
  dailyDetailDate: null,
  pendingQueueLimit: 0,
  pendingQueueResumeLimit: 0,
  enableExpectFeed: false,
  enableKeywordSearch: true,
  monitorMaxScan: 40,
  fullMaxScan: 100,
  manualBatchDeliverLimit: 10,
}

function parseTokens(raw: string): string[] {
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

function parseRegionTokens(raw: string): string[] {
  return [...new Set(parseTokens(raw).map((token) => token === '中东' ? '西亚' : token))]
}

export default function WpinPage() {
  const { mode } = usePlatformLimitsMode()
  const allowHigherLimits = mode?.unrestricted !== false
  const [config, setConfig] = useState<WpinConfig>(DEFAULT_WPIN_CONFIG)
  const [keywordsInput, setKeywordsInput] = useState('')
  const [regionsInput, setRegionsInput] = useState('')
  const [saving, setSaving] = useState(false)
  const [saveNotice, setSaveNotice] = useState<{ ok: boolean; text: string } | null>(null)
  const [configSavedSeq, setConfigSavedSeq] = useState(0)

  // 阿里云 WAF 滑块暂停状态
  const [resumeError, setResumeError] = useState<string | null>(null)
  const [resuming, setResuming] = useState(false)

  const loadConfig = useCallback(async (limitsOnly = false) => {
    try {
      const res = await fetch(`${API_BASE}/api/wpin/config`, { cache: 'no-store' })
      const data = await res.json().catch(() => null)
      if (res.ok && data?.success && data.data) {
        const loaded: WpinConfig = { ...DEFAULT_WPIN_CONFIG, ...data.data }
        setConfig((prev) => limitsOnly ? {
          ...prev,
          keywords: loaded.keywords,
          targetRegions: loaded.targetRegions,
          monitorMaxScan: loaded.monitorMaxScan,
          fullMaxScan: loaded.fullMaxScan,
          maxJobsPerKeyword: loaded.maxJobsPerKeyword,
          detailBudgetPerRun: loaded.detailBudgetPerRun,
          dailyDetailBudget: loaded.dailyDetailBudget,
          manualBatchDeliverLimit: loaded.manualBatchDeliverLimit,
        } : loaded)
        setKeywordsInput((loaded.keywords || []).join('、'))
        setRegionsInput((loaded.targetRegions || []).join('、'))
      }
    } catch {
      // 保留默认草稿
    }
  }, [])

  useEffect(() => {
    void loadConfig()
  }, [loadConfig])

  const maxRegions = allowHigherLimits ? 500 : WPIN_TARGET_REGION_LIMIT
  const parsedRegions = useMemo(() => parseRegionTokens(regionsInput), [regionsInput])
  const parsedKeywords = useMemo(() => parseTokens(keywordsInput), [keywordsInput])

  const toggleRegion = (region: string) => {
    setRegionsInput((raw) => {
      const regions = parseRegionTokens(raw)
      if (regions.includes(region)) return regions.filter((r) => r !== region).join('、')
      if (regions.length >= maxRegions) return raw
      return [...regions, region].join('、')
    })
  }

  const handleResumeAfterWaf = async (triggerMonitorRefresh: () => void) => {
    if (resuming) return
    setResuming(true)
    setResumeError(null)
    try {
      const res = await fetch(`${API_BASE}/api/wpin/monitor/resume`, { method: 'POST' })
      const data = await res.json().catch(() => null)
      if (res.ok && data?.success) {
        setSaveNotice({ ok: true, text: data.message || '已恢复外聘网采集' })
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
    setSaving(true)
    setSaveNotice(null)
    try {
      const payload: WpinConfig = {
        ...config,
        keywords: parsedKeywords,
        targetRegions: parsedRegions,
      }
      const res = await fetch(`${API_BASE}/api/wpin/config`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data?.success) {
        const saved: WpinConfig = data.data ? { ...DEFAULT_WPIN_CONFIG, ...data.data } : payload
        setConfig(saved)
        setKeywordsInput((saved.keywords || []).join('、'))
        setRegionsInput((saved.targetRegions || []).join('、'))
        setConfigSavedSeq((n) => n + 1)
        setSaveNotice({ ok: true, text: data.message || '外聘网采集配置已保存' })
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

  return (
    <PlatformWorkbenchShell
      platform="wpin"
      brandIcon={<PlatformBrandLogo platform="wpin" className="h-9 w-9 rounded-xl shadow-xs" />}
      autoDeliverEnabled={false}
      dailyDeliverLimit={0}
      monitorEnabled={config.monitorEnabled}
      monitorIntervalMinutes={config.monitorIntervalMinutes}
      monitorMaxScan={config.monitorMaxScan}
      fullMaxScan={config.fullMaxScan}
      monitorDetailClickLimit={config.detailBudgetPerRun}
      fullDetailClickLimit={config.detailBudgetPerRun}
      monitorDailyDetailLimit={config.dailyDetailBudget}
      targetCities={parsedRegions}
      configSavedSeq={configSavedSeq}
      enableExpectFeed={config.enableExpectFeed}
      enableKeywordSearch={config.enableKeywordSearch}
      hasPlatformKeywords={config.keywords?.some((keyword) => keyword.trim().length > 0)}
      onChangeEnableExpectFeed={(enabled) => setConfig((prev) => ({ ...prev, enableExpectFeed: enabled }))}
      onChangeEnableKeywordSearch={(enabled) => setConfig((prev) => ({ ...prev, enableKeywordSearch: enabled }))}
      onExpectationsAutoEnabled={() => {
        setConfig((prev) => ({ ...prev, enableExpectFeed: true }))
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
        </Button>
      )}

      renderMonitorNotice={({ monitorStatus, triggerMonitorRefresh }) => monitorStatus?.pausedByRisk ? (
      <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-rose-500/35 bg-rose-500/[0.07] px-4 py-3 text-xs">
        <div className="space-y-0.5 text-rose-900 dark:text-rose-200">
          <div className="font-semibold">外聘网详情页触发了阿里云滑块验证，采集已安全暂停</div>
          <div className="text-[11.5px] opacity-85">
            已采集的列表岗位均已保存。请先在受控浏览器中手动划过滑块验证，完成后点击右侧「继续采集」即可沿用通行凭证。
          </div>
          {resumeError && <p role="alert" className="mt-1">{resumeError}</p>}
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <Button
            type="button"
            size="sm"
            variant="outline"
            onClick={() => {
              setResumeError(null)
              void openRiskVerifyInControlledBrowser(
                monitorStatus.riskVerifyUrl || 'https://www.wpinjobs.com/home/jobs/jobs_list.htm',
                'wpin'
              ).then((result) => {
                if (!result.opened) {
                  setResumeError(
                    result.message || '未能自动打开择栖专用采集窗口，请直接切到该窗口完成滑块验证后再继续采集'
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
            onClick={() => void handleResumeAfterWaf(triggerMonitorRefresh)}
            className="h-8 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
          >
            <Play className="mr-1 h-3.5 w-3.5" />
            {resuming ? '恢复中...' : '我已通过验证，继续采集'}
          </Button>
        </div>
      </div>      ) : null}
      renderConfigPanel={() => (
        <div className="space-y-4">
          {/* 0-Key 驻外/出国求职防坑红线提示（零系统 Emoji） */}
          <div className="rounded-xl border border-amber-500/30 bg-amber-500/[0.06] px-4 py-3 text-xs leading-relaxed text-amber-950/90 dark:text-amber-200/90">
            <div className="flex items-center gap-1.5 font-semibold text-amber-800 dark:text-amber-300 mb-1">
              <ShieldAlert className="h-4 w-4 shrink-0" />
              驻外与出国求职核实提示（0-Key 自动扫描防坑红线）
            </div>
            请先在顶栏登录外聘网账号（支持账号密码、手机验证码或微信扫码），已与 Boss / 智联 / 猎聘 / 51job 统一支持自选期望同步、在线简历同步、一键单岗/勾选批量投递及「面试与 Offer」进展同步；外币薪资与海外地点已自动与国内行情大盘、国内商圈地图隔离。
            出境务工前请务必核实国内/境外签约主体工商资质与正规工作签证（切勿持旅游签务工），凡要求预交办签费/押金或扣押护照的岗位，系统将在卡片自动标红，建议直接规避。
          </div>

          {saveNotice && (
            <div
              className={`rounded-xl px-4 py-2.5 text-xs ${
                saveNotice.ok
                  ? 'border border-emerald-500/25 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                  : 'border border-rose-500/25 bg-rose-500/10 text-rose-700 dark:text-rose-300'
              }`}
            >
              {saveNotice.text}
            </div>
          )}

          <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
            {/* 目标国家/地区与关键词 */}
            <Card className="border-border/80 bg-card/85 shadow-sm">
              <CardHeader className="pb-3">
                <CardTitle className="text-sm flex items-center gap-2">
                  <Globe className="h-4 w-4 text-primary" />
                  目标国家 / 地区与搜索关键词
                </CardTitle>
              </CardHeader>
              <CardContent className="space-y-4">
                <div className="space-y-1.5">
                  <Label className="text-xs font-medium">目标大洲 / 子区 / 国家（支持多选，留空表示不限海外地区）</Label>
                  <WpinRegionPicker
                    selectedRegions={parsedRegions}
                    maxRegions={maxRegions}
                    onToggleRegion={toggleRegion}
                    onClearAll={() => setRegionsInput('')}
                  />
                </div>

                <div className="space-y-1.5">
                  <Label htmlFor="wpin-regions" className="text-xs font-medium">
                    自定义补充地区 / 城市（与上方选择器双向同步，顿号或逗号分隔）
                  </Label>
                  <Input
                    id="wpin-regions"
                    value={regionsInput}
                    aria-describedby={parsedRegions.length >= maxRegions ? 'wpin-region-limit' : undefined}
                    onChange={(e) => setRegionsInput(e.target.value)}
                    placeholder="例如：迪拜、胡志明、雅加达（留空则采集全部国家）"
                    className="h-9 text-xs"
                  />
                </div>

                <div className="space-y-1.5">
                  <Label htmlFor="wpin-keywords" className="text-xs font-medium">
                    搜索关键词（可选，也可在上方绑定参与采集的求职岗位）
                  </Label>
                  <Input
                    id="wpin-keywords"
                    value={keywordsInput}
                    onChange={(e) => setKeywordsInput(e.target.value)}
                    placeholder="例如：海外运营、驻外财务、生产经理（留空浏览最新出海岗）"
                    className="h-9 text-xs"
                  />
                </div>
              </CardContent>
            </Card>

            {/* 采集预算、定时巡检与可选水位闸 */}
            <Card className="border-border/80 bg-card/85 shadow-sm">
              <CardHeader className="pb-3">
                <CardTitle className="text-sm flex items-center gap-2">
                  <BiRadar className="h-4 w-4 text-primary" />
                  保守详情预算与定时巡检
                </CardTitle>
              </CardHeader>
              <CardContent className="space-y-4">
                <UnrestrictedPlatformLimitsCard variant="banner" onModeChanged={() => void loadConfig(true)} />
                <div className="flex items-center justify-between rounded-xl border border-border/70 bg-background/70 px-3.5 py-2.5">
                  <div>
                    <div className="text-xs font-semibold text-foreground">开启低频定时巡检</div>
                    <div className="text-[11px] text-muted-foreground mt-0.5">
                      默认关闭；开启后将按设定间隔自动采集，与商业 4 平台错峰共享浏览器槽位
                    </div>
                  </div>
                  <Switch
                    checked={config.monitorEnabled}
                    onCheckedChange={(checked) => setConfig((prev) => ({ ...prev, monitorEnabled: checked }))}
                  />
                </div>

                <div className="grid grid-cols-2 gap-3">
                  <div className="space-y-1">
                    <Label htmlFor="wpin-interval" className="text-xs">巡检间隔（分钟）</Label>
                    <Input
                      id="wpin-interval"
                      type="number"
                      min={30}
                      max={1440}
                      value={config.monitorIntervalMinutes}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          monitorIntervalMinutes: Math.max(30, Number(e.target.value) || 120),
                        }))
                      }
                      className="h-9 text-xs"
                    />
                  </div>
                  <div className="space-y-1">
                    <Label htmlFor="wpin-hours" className="text-xs">允许巡检时段</Label>
                    <Input
                      id="wpin-hours"
                      value={config.monitorActiveHours}
                      onChange={(e) => setConfig((prev) => ({ ...prev, monitorActiveHours: e.target.value }))}
                      placeholder="08:00-23:00"
                      className="h-9 text-xs"
                    />
                  </div>
                </div>

                <div className="grid grid-cols-2 gap-3">
                  <div className="space-y-1">
                    <Label htmlFor="wpin-monitor-max" className="text-xs">快扫每词上限</Label>
                    <Input
                      id="wpin-monitor-max"
                      type="number"
                      min={10}
                      max={allowHigherLimits ? undefined : 200}
                      value={config.monitorMaxScan}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          monitorMaxScan: Math.max(10, Number(e.target.value) || 40),
                        }))
                      }
                      className="h-9 text-xs"
                    />
                  </div>
                  <div className="space-y-1">
                    <Label htmlFor="wpin-full-max" className="text-xs">深度全量每词上限</Label>
                    <Input
                      id="wpin-full-max"
                      type="number"
                      min={10}
                      max={allowHigherLimits ? undefined : 300}
                      value={config.fullMaxScan}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          fullMaxScan: Math.max(10, Number(e.target.value) || 100),
                        }))
                      }
                      className="h-9 text-xs"
                    />
                  </div>
                </div>

                <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-3 sm:items-end">
                  <div className="space-y-1.5">
                    <div className="flex min-h-5 items-center">
                      <Label htmlFor="wpin-max-kw" className="text-xs whitespace-nowrap">每词扫描上限</Label>
                    </div>
                    <Input
                      id="wpin-max-kw"
                      type="number"
                      min={10}
                      max={allowHigherLimits ? undefined : 200}
                      value={config.maxJobsPerKeyword}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          maxJobsPerKeyword: Math.max(10, Number(e.target.value) || 40),
                        }))
                      }
                      className="h-9 text-xs"
                    />
                  </div>
                  <div className="space-y-1.5">
                    <div className="flex min-h-5 items-center">
                      <Label htmlFor="wpin-per-run" className="text-xs whitespace-nowrap">单轮详情上限</Label>
                    </div>
                    <Input
                      id="wpin-per-run"
                      type="number"
                      min={0}
                      max={allowHigherLimits ? undefined : 100}
                      value={config.detailBudgetPerRun}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          detailBudgetPerRun: Math.max(0, e.target.valueAsNumber || 0),
                        }))
                      }
                      className="h-9 text-xs"
                    />
                  </div>
                  <div className="space-y-1.5">
                    <div className="flex min-h-5 items-center justify-between gap-1.5">
                      <Label htmlFor="wpin-daily" className="text-xs whitespace-nowrap">每日详情上限</Label>
                      <span className="text-[11px] text-muted-foreground tabular-nums whitespace-nowrap shrink-0">
                        已用 <strong className="font-semibold text-foreground">{config.dailyDetailUsed}</strong>
                      </span>
                    </div>
                    <Input
                      id="wpin-daily"
                      type="number"
                      min={0}
                      max={allowHigherLimits ? undefined : 300}
                      value={config.dailyDetailBudget}
                      onChange={(e) =>
                        setConfig((prev) => ({
                          ...prev,
                          dailyDetailBudget: Math.max(0, e.target.valueAsNumber || 0),
                        }))
                      }
                      className="h-9 text-xs"
                    />
                  </div>
                </div>
                <p className="text-[11px] text-muted-foreground">
                  列表与详情已采用同源轻量化批量读取（不加载图片/脚本，速度提升 5~8 倍）；老岗位已有完整 JD 时仅做列表层观测刷新（0 详情请求）。
                </p>

                <PendingQueueWaterlineControl
                  idPrefix="wpin"
                  pendingQueueLimit={config.pendingQueueLimit}
                  pendingQueueResumeLimit={config.pendingQueueResumeLimit}
                  onChange={({ pendingQueueLimit, pendingQueueResumeLimit }) =>
                    setConfig((prev) => ({
                      ...prev,
                      pendingQueueLimit,
                      pendingQueueResumeLimit,
                    }))
                  }
                />
              </CardContent>
            </Card>
          </div>

          <ManualBatchDeliverLimitCard
            actionLabel="投递"
            value={config.manualBatchDeliverLimit}
            inputId="wpin-manual-batch-deliver-limit"
            onChange={(next) => setConfig((prev) => ({ ...prev, manualBatchDeliverLimit: next }))}
          />
        </div>
      )}
    />
  )
}
