'use client'

import Link from 'next/link'
import { useEffect, useMemo, useState, type ReactNode } from 'react'
import {
  AlertCircle, ArrowRight, CalendarClock, Check, CheckCircle2, ChevronRight,
  CirclePause, History as HistoryIcon, Loader2, Play, Radio, RefreshCw, Settings2, X,
} from 'lucide-react'
import { useAuthLock } from '@/app/components/AuthLockProvider'
import {
  FLOATING_SECONDARY_BTN_CLASS,
  FloatingTabBar,
  FloatingTopBar,
  floatingTabButtonClass,
} from '@/app/components/FloatingTopBar'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import { InfoTip } from '@/components/ui/tooltip'
import { ActiveScanTrack, DeliveryList, useQueueCenter } from '@/app/components/SingleDeliverProvider'
import type { PlatformId } from '@/lib/platforms'
import { API_BASE } from '@/lib/api'
import { isActiveAnalysisTask } from '@/lib/analysis-tasks'
import {
  batchApi, imageWarning, isPending, outcomeLabel, postQueueAction, QUEUE_API, queuePlatform, queueRequest,
  type Activity, type DeliveryRecord, type Plan, type DigestPlan,
} from '@/lib/queue-center'

import type { AnalysisTask } from '@/app/boss/analysis/AiDeepReportPanel'
import CommAutoSyncPopover from '@/app/offers/components/CommAutoSyncPopover'
import type { CommAutoSyncConfig } from '@/lib/offers-badge'
import { fetchUpdateStatus, notifyUpdateStatusChanged, saveUpdateSettings, triggerUpdateCheck,
  UPDATE_STATUS_CHANGED_EVENT, type UpdateStatusDto } from '@/lib/updater'

const tabs = [
  { id: 'overview', label: '运行概况', icon: Radio },
  { id: 'plans', label: '定时计划', icon: CalendarClock },
  { id: 'records', label: '执行记录', icon: HistoryIcon },
] as const
type Tab = (typeof tabs)[number]['id']
type Act = (key: string, request: () => Promise<unknown>, success?: string) => Promise<boolean>
const panel = 'rounded-2xl border border-border/80 bg-card shadow-sm'
const button = 'inline-flex min-h-8 shrink-0 items-center justify-center gap-1.5 rounded-lg border border-border bg-background px-3 py-1.5 text-xs font-medium transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-primary disabled:cursor-not-allowed disabled:opacity-50'
const primary = button + ' border-transparent bg-primary text-primary-foreground hover:bg-primary/90'
const field = 'mt-1.5 block min-h-9 w-full rounded-lg border bg-background px-2 text-sm text-foreground'
const scanResult: Record<string, string> = {
  COMPLETED: '已完成', SUCCESS: '已完成', STOPPED: '已停止', FAILED: '未完成',
  LOGIN_EXPIRED: '需登录', RISK_PAUSED: '需验证', SKIPPED: '已跳过',
}

function platformTitle(platform?: string) {
  return platform ? queuePlatform(platform)?.displayName ?? platform : '未标明平台'
}

function timeLabel(value?: string, zone?: string) {
  if (!value) return '未安排'
  if (!value.endsWith('Z')) return value.replace('T', ' ').slice(5, 16)
  return new Date(value).toLocaleString('zh-CN', {
    timeZone: zone, month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
  })
}

function jobHref(platform: PlatformId, jobId: number, trackId?: number | null) {
  const route = queuePlatform(platform)?.routePath
  return route && route + '?tab=jobs&jobId=' + jobId + (trackId ? '&trackId=' + trackId : '')
}

function PlatformName({ platform }: { platform: PlatformId }) {
  const descriptor = queuePlatform(platform)
  if (!descriptor) return <span className="break-all text-sm font-medium">{platform}</span>
  return <Link href={descriptor.routePath} className="inline-flex items-center gap-2.5 text-sm font-medium hover:text-primary">
    <PlatformBrandLogo platform={platform} className="h-7 w-7 shrink-0 rounded-lg" />
    {descriptor.displayName}
  </Link>
}

function Section({ title, children, extra }: { title: string; children: ReactNode; extra?: ReactNode }) {
  return <section className={panel}>
    <div className="flex flex-wrap items-center justify-between gap-2 border-b px-5 py-4">
      <h2 className="text-[15px] font-semibold">{title}</h2>{extra}
    </div>
    <div className="divide-y divide-border/70 px-5">{children}</div>
  </section>
}

function PlanRow({ plan, activity, act, busy }: {
  plan?: Plan; activity: Activity; act: Act; busy: string
}) {
  const { platform, snapshot: status } = activity
  const route = queuePlatform(platform)?.routePath
  const [editing, setEditing] = useState(false)
  const [interval, setIntervalText] = useState('')
  const [from, setFrom] = useState('')
  const [to, setTo] = useState('')
  const sameTime = !!from && from === to
  const url = QUEUE_API + '/plans/' + platform
  const save = (patch: Partial<Plan>) => act(platform, () => queueRequest(url, {
    method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(patch),
  }), '已保存，下一次巡检按新设置执行')
  if (!plan) return <div className="flex flex-wrap items-center justify-between gap-2 py-4"><PlatformName platform={platform} />
    <span className="text-xs text-muted-foreground">暂时无法读取计划，请刷新后再试</span></div>
  const risk = status.pausedByRisk || status.accountMismatchWarning
  const toggle = async () => {
    if (!plan.enabled && plan.autoContact) return
    await save({ enabled: !plan.enabled })
  }
  return <div className="py-4">
    <div className="flex flex-wrap items-center gap-x-5 gap-y-3">
      <div className="min-w-32"><PlatformName platform={platform} /></div>
      <div className="min-w-40 flex-1 text-sm">
        <div className="flex flex-wrap items-center gap-2">
          <span className={plan.enabled ? 'text-primary' : 'text-muted-foreground'}>{plan.enabled ? '已开启' : '已暂停'}</span>
          <span>每 {plan.intervalMinutes} 分钟</span>
          <span className="text-muted-foreground">{plan.activeHours}</span>
          {status.exclusiveReadReason && (
            <span
              title={`当前${status.exclusiveReadReason}，采集时将自动独占浏览器，等待其他平台完成后再开始`}
              className="rounded-full border border-amber-500/35 bg-amber-500/10 px-2 py-0.5 text-[11px] font-medium text-amber-800 dark:text-amber-300"
            >
              独占采集
            </span>
          )}
        </div>
        <p className="mt-1 text-xs text-muted-foreground">
          {risk ? '请先到平台完成验证' : plan.enabled ? '下次 ' + timeLabel(status.nextScanAt) : '暂停期间不会自动采集'}
          {status.lastScanAt ? ' · 上次 ' + timeLabel(status.lastScanAt) : ''}
          {status.exclusiveReadReason ? ' · ' + status.exclusiveReadReason + '（需独占浏览器）' : ''}
        </p>
      </div>
      <div className="flex flex-wrap gap-2">
        <button className={button} disabled={!!busy || risk || status.isRunning || status.unavailable}
          onClick={() => void act(platform, () => postQueueAction(url + '/run'), '已请求本轮纯采集')}>
          <Play size={13} />立即采集
        </button>
        {!plan.enabled && plan.autoContact
          ? route ? <Link className={button} href={route + '?tab=config'}>核对自动联系设置</Link>
            : <span className="text-xs text-muted-foreground">请先在对应平台核对自动联系设置</span>
          : <button className={button} disabled={!!busy} onClick={() => void toggle()}>
            {plan.enabled ? <CirclePause size={14} /> : <CalendarClock size={14} />}{plan.enabled ? '暂停计划' : '开启计划'}
          </button>}
        <button className={button} disabled={!!busy} aria-expanded={editing} onClick={() => {
          const [a, b] = (plan.activeHours ?? '').replaceAll('：', ':').split(/[-–—－～~至]/)
          setFrom(a?.trim().padStart(5, '0') || '')
          setTo(b?.trim().padStart(5, '0') || '')
          setIntervalText(String(plan.intervalMinutes))
          setEditing(!editing)
        }}><Settings2 size={14} />调整</button>
      </div>
    </div>
    {editing && <form className="mt-4 rounded-xl bg-muted/50 p-4" onSubmit={async e => {
      e.preventDefault()
      if (sameTime) return
      if (await save({ intervalMinutes: Number(interval), activeHours: from + '-' + to })) setEditing(false)
    }}>
      <div className="grid gap-3 sm:grid-cols-3">
        <label className="text-xs">巡检间隔（分钟）
          <input required type="number" min={plan.minMinutes} max={plan.maxMinutes} value={interval} className={field}
            onChange={e => setIntervalText(e.target.value)} />
        </label>
        <label className="text-xs">开始时间<input required type="time" className={field} value={from} onChange={e => setFrom(e.target.value)} /></label>
        <label className="text-xs">结束时间<input required type="time" className={field} value={to} onChange={e => setTo(e.target.value)} /></label>
      </div>
      <div className="mt-3 flex flex-wrap items-center gap-2">
        {sameTime
          ? <p role="alert" className="flex-1 text-xs text-destructive">开始时间和结束时间不能相同，全天运行请选择 00:00 至 23:59。</p>
          : <p className="flex-1 text-xs text-muted-foreground">可设置 {plan.minMinutes}～{plan.maxMinutes} 分钟，支持跨午夜。保存不会改变开关或中断本轮。</p>}
        <button type="button" className={button} onClick={() => setEditing(false)}>取消</button>
        <button disabled={!!busy || sameTime} type="submit" className={primary}><Check size={14} />保存调整</button>
      </div>
    </form>}
  </div>
}

function ReviewRow({ row, act, busy, zone }: { row: DeliveryRecord; act: Act; busy: string; zone: string }) {
  const [checking, setChecking] = useState(false)
  const href = jobHref(row.platform, row.jobId, row.trackId)
  const review = async (decision: 'SENT' | 'NOT_SENT' | 'READ') => {
    const ok = await act(row.itemId, () => postQueueAction(batchApi(row.platform) + '/items/' + row.itemId + '/review', { decision }),
      decision === 'READ' ? '已读' : '已记录核对结果，未重新发送')
    if (ok) setChecking(false)
  }
  return <div className="py-3.5">
    <div className="flex flex-wrap items-center gap-3">
      <PlatformName platform={row.platform} />
      <div className="min-w-32 flex-1 text-sm">
        <p>{outcomeLabel(row)}</p>
        <p className="mt-0.5 text-xs text-muted-foreground">{timeLabel(row.updatedAt, zone)}{imageWarning(row) && ' · 请勿重复发送文字'}</p>
      </div>
      {href && <Link className="text-xs font-medium text-primary hover:underline" href={href}>查看岗位</Link>}
      {row.status === 'UNCONFIRMED'
        ? <button className={button} disabled={!!busy} onClick={() => setChecking(!checking)}>核对结果</button>
        : !row.acknowledged && (row.status === 'FAILED' || imageWarning(row) || ['RISK', 'LOGIN'].includes(row.resultCode ?? ''))
          ? <button className={button} disabled={!!busy} onClick={() => void review('READ')}>知道了</button> : null}
    </div>
    {checking && <div className="mt-3 flex flex-wrap items-center gap-2 rounded-xl bg-muted/60 p-3">
      <p className="min-w-40 flex-1 text-xs leading-5">请先查看平台记录。选择后只更新本地状态，不会再次联系招聘方。</p>
      <button className={button} disabled={!!busy} onClick={() => void review('NOT_SENT')}>确认未投</button>
      <button className={primary} disabled={!!busy} onClick={() => void review('SENT')}>确认已投递</button>
    </div>}
  </div>
}

function DeliveryHistory({ act, busy, issuesOnly = false }: { act: Act; busy: string; issuesOnly?: boolean }) {
  const { snapshot } = useQueueCenter()
  const [more, setMore] = useState<DeliveryRecord[]>([])
  const [end, setEnd] = useState(false)
  const first = issuesOnly ? snapshot?.issues : snapshot?.latestDeliveries
  const rows = Array.from(new Map([...more, ...(first ?? [])].map(row => [row.itemId, row])).values())
    .sort((a, b) => b.sequence - a.sequence)
  const last = rows.at(-1)?.sequence
  const load = () => act('more', async () => {
    const result = await queueRequest<{ items: DeliveryRecord[]; next: number }>(
      QUEUE_API + '/records?before=' + last + '&issuesOnly=' + issuesOnly)
    setMore(previous => [...previous, ...result.items])
    setEnd(!result.next)
  })
  if (!snapshot) return null
  return <>
    {rows.map(row => <ReviewRow key={row.itemId} row={row} zone={snapshot.zoneId} busy={busy} act={async (...args) => {
      const ok = await act(...args)
      if (ok) setMore([])
      return ok
    }} />)}
    {!rows.length && <p className="py-6 text-sm text-muted-foreground">暂无投递记录</p>}
    {!end && (first?.length ?? 0) >= 50 && <div className="py-3 text-center">
      <button className={button} disabled={!!busy} onClick={() => void load()}>加载更早记录</button>
    </div>}
  </>
}

function digestStatus(plan: DigestPlan) {
  if (plan.sending) return '正在发送简报'
  if (!plan.enabled) return '已暂停'
  if (!plan.globalEnabled) return '消息推送已关闭'
  if (!plan.subscribed) return '请先选择接收简报的通道'
  return plan.nextAt ? '下次 ' + timeLabel(plan.nextAt) : '未安排'
}

function OtherPlans({ plan, act, busy, deferred }: { plan?: DigestPlan; act: Act; busy: string; deferred: boolean }) {
  const { status: authStatus } = useAuthLock()
  const isServerMode = authStatus?.runMode === 'SERVER'
  const [editor, setEditor] = useState<{ revision: number; times: string[] } | null>(null)
  const [preview, setPreview] = useState<string>('')
  const [sync, setSync] = useState<CommAutoSyncConfig>()
  const [update, setUpdate] = useState<UpdateStatusDto | null>(null)
  const syncUrl = API_BASE + '/api/scoring/offers/comm/auto-sync/config'
  useEffect(() => {
    const abort = new AbortController()
    const changed = (event: Event) => setUpdate((event as CustomEvent<UpdateStatusDto>).detail)
    if (!isServerMode) {
      window.addEventListener(UPDATE_STATUS_CHANGED_EVENT, changed)
      void fetchUpdateStatus(abort.signal).then(result => { if (!abort.signal.aborted) setUpdate(result) })
    }
    void queueRequest<{ config: CommAutoSyncConfig }>(syncUrl, { signal: abort.signal })
      .then(data => { if (!abort.signal.aborted) setSync(data.config) }).catch(() => {})
    return () => { abort.abort(); window.removeEventListener(UPDATE_STATUS_CHANGED_EVENT, changed) }
  }, [syncUrl, isServerMode])
  const put = (body: unknown) => ({ method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
  const save = (body: unknown) => act('digest', () => queueRequest(QUEUE_API + '/digest', put(body)), '简报计划已保存')
  const check = (manual: boolean) => act('update', async () => {
    const result = await (manual ? triggerUpdateCheck() : saveUpdateSettings(!update?.autoCheckEnabled))
    if (!result) throw new Error('暂时无法检查更新，请稍后重试')
    notifyUpdateStatusChanged(result)
  })
  return <Section title="其他计划">
    <div className="space-y-3 py-4">
      <div className="flex flex-wrap items-center gap-3">
        <Link className="min-w-32 text-sm font-medium hover:text-primary" href="/notifications?tab=digest">每日简报</Link>
        <div className="min-w-32 flex-1 text-sm">{plan ? plan.times.join('、') : '暂时无法读取计划'}
          {plan && <p className="mt-1 text-xs text-muted-foreground">{digestStatus(plan)}</p>}
        </div>
        {plan && <>
          <button disabled={!!busy} className={button} onClick={() => void act('preview', async () => {
            const data = await queueRequest<{ hasContent: boolean; newJobs: number; highScores: number; changes: number; alerts: number }>(QUEUE_API + '/digest/preview')
            setPreview(data.hasContent ? '新岗位 ' + data.newJobs + ' 个 · 高分 ' + data.highScores + ' 个 · 变化 ' + data.changes + ' 条 · 平台提醒 ' + data.alerts + ' 条' : '暂无新内容，本轮会跳过')
          })}>预览简报</button>
          <button disabled={!!busy} className={button} onClick={() => void save({ revision: plan.revision, enabled: !plan.enabled })}>{plan.enabled ? '暂停简报' : '开启简报'}</button>
          <button disabled={!!busy} className={button} onClick={() => setEditor({ revision: plan.revision, times: [...plan.times] })}>调整时间</button>
        </>}
      </div>
      {preview && <p className="privacy-mask rounded-lg bg-muted/50 p-3 text-xs" role="status">{preview} · 仅预览，未发送</p>}
      {editor && <form className="flex flex-wrap items-end gap-3 rounded-lg bg-muted/50 p-3" onSubmit={async event => {
        event.preventDefault()
        if (await save({ revision: editor.revision, times: editor.times.filter(Boolean) })) setEditor(null)
      }}>
        {[0, 1].map(i => <label className="text-xs" key={i}>{i ? '第二次（可选）' : '第一次'}
          <input type="time" className={field} required={!i} value={editor.times[i] ?? ''} onChange={e => {
            const times = [...editor.times]; times[i] = e.target.value; setEditor({ ...editor, times })
          }} /></label>)}
        <button className={button} type="button" onClick={() => setEditor(null)}>取消</button>
        <button className={primary} disabled={!!busy} type="submit">保存简报时间</button>
      </form>}
    </div>
    <div className="flex flex-wrap items-center gap-3 py-4">
      <Link className="min-w-32 text-sm font-medium hover:text-primary" href="/offers">沟通同步</Link>
      <div className="min-w-36 flex-1 text-sm">{sync ? sync.periodicEnabled ? '每 ' + sync.intervalMinutes + ' 分钟 · ' + sync.activeHours : '已暂停定时同步' : '暂时无法读取同步策略'}
        <p className="mt-1 text-xs text-muted-foreground">{sync?.lastAutoSyncAt ? '上次 ' + timeLabel(sync.lastAutoSyncAt) : '只读取已登录平台的沟通进展'}</p>
      </div>
      {sync && <CommAutoSyncPopover config={sync} saving={!!busy} ready hasDeferredSync={deferred}
        onReload={() => void act('sync', async () => setSync((await queueRequest<{ config: CommAutoSyncConfig }>(syncUrl)).config))}
        onSave={patch => void act('sync', async () => setSync((await queueRequest<{ config: CommAutoSyncConfig }>(syncUrl, put(patch))).config), '同步策略已保存')} />}
    </div>
    {!isServerMode && update?.autoCheckConfigurable && <div className="flex flex-wrap items-center gap-3 py-4">
      <span className="min-w-32 text-sm font-medium">检查更新</span>
      <span className="min-w-28 flex-1 text-sm">{update.state === 'CHECKING' ? '正在检查' : update.state === 'ERROR' ? '检查未完成' :
        update.updateAvailable ? '有可用更新' : update.autoCheckEnabled ? '已开启自动检查' : '已暂停自动检查'}</span>
      <button disabled={!!busy || update.state === 'CHECKING'} className={button} onClick={() => void check(true)}>立即检查</button>
      <button disabled={!!busy} className={button} onClick={() => void check(false)}>{update.autoCheckEnabled ? '暂停自动检查' : '开启自动检查'}</button>
    </div>}
  </Section>
}

const eventLabels: Record<string, string> = { HIGH_SCORE_JOB: '高分新岗', AI_UPGRADE_JOB: '研判高分', DAILY_DIGEST: '每日简报',
  LOGIN_EXPIRED: '登录失效', SECURITY_VERIFY: '安全验证', LEGACY_BOT: '运行通知', TEST: '连通测试' }

function AnalysisList({ tasks, busy, act, trackNames, failed = false }: {
  tasks: AnalysisTask[]; busy: string; act: Act; trackNames: Record<number, string>; failed?: boolean
}) {
  const { confirmAction } = useQueueCenter()
  const [checked, setChecked] = useState<number[]>([])
  const [report, setReport] = useState('')
  const [scope, setScope] = useState('all')
  const groups = new Map(tasks.map(t => [t.platform + '/' + t.trackId, t]))
  const visible = tasks.filter(t => scope === 'all' || t.platform + '/' + t.trackId === scope)
  const eligible = visible.filter(t => t.status === (failed ? 'FAILED' : 'QUEUED'))
  const ids = eligible.filter(t => checked.includes(t.id)).map(t => t.id)
  const trackLabel = (trackId?: number | null) => {
    if (trackId == null) return '默认方向'
    return trackNames[trackId] || ('方向 ' + trackId)
  }
  const run = async () => {
    if (!ids.length || busy) return
    await act('analysis', async () => {
      let message = '取消所选的 ' + ids.length + ' 项等待任务？已经开始的任务会继续。'
      if (failed) {
        const data = await queueRequest<{ configured: boolean; policy: { dailyLimit: number; todayQuotaUsed: number } }>(
          API_BASE + '/api/scoring/analysis/policy')
        if (!data.configured) throw new Error('尚未配置模型，请先在设置中启用 AI。')
        const { dailyLimit, todayQuotaUsed } = data.policy
        message = '重试所选的 ' + ids.length + ' 项研判？可能再次产生模型费用。今日' +
          (dailyLimit ? '已用或已预留 ' + todayQuotaUsed + ' / ' + dailyLimit + ' 个名额。' : '未设置额度上限。') +
          '不符合条件的岗位会跳过。'
      }
      const confirmed = await confirmAction({
        title: failed ? '确认重试 AI 研判' : '确认取消等待任务',
        message,
        confirmLabel: failed ? '确认重试' : '确认取消',
        cancelLabel: '先不操作',
      })
      if (!confirmed) return
      const res = await queueRequest<{ changed: number; skipped: Record<string, number> }>(QUEUE_API + '/analysis/selected', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ ids, action: failed ? 'RETRY' : 'CANCEL' }),
      })
      setChecked([])
      setReport((failed ? '已重新加入 ' : '已取消 ') + res.changed + ' 项' +
        Object.entries(res.skipped).map(([reason, count]) => ' · ' + reason + ' ' + count + ' 项').join(''))
    })
  }
  return <Section title={failed ? '研判未完成' : 'AI 研判'} extra={<button disabled={!!busy || !ids.length} className={button}
    onClick={() => void run()}>{failed ? '重试所选' : '取消等待'}（{ids.length}）</button>}>
    {groups.size > 1 && <div className="py-2"><select aria-label="按求职方向筛选研判" value={scope}
      className="privacy-mask rounded-lg border bg-background p-2 text-xs" onChange={e => { setScope(e.target.value); setChecked([]) }}>
      <option value="all">全部方向</option>
      {Array.from(groups, ([key, task]) => <option key={key} value={key}>{platformTitle(task.platform)} · {trackLabel(task.trackId)}</option>)}
    </select></div>}
    {report && <p role="status" className="py-3 text-xs text-primary">{report}</p>}
    {visible.map(task => <div key={task.id} className="flex flex-wrap items-center gap-3 py-3 text-sm">
      <input type="checkbox" aria-label={'选择研判任务 ' + task.id} checked={ids.includes(task.id)}
        disabled={!!busy || !eligible.includes(task) || (ids.length >= 100 && !ids.includes(task.id))}
        onChange={e => setChecked(e.target.checked ? [...ids, task.id] : ids.filter(id => id !== task.id))} />
      <span>{platformTitle(task.platform)}</span>
      <span className="text-xs text-muted-foreground">{task.taskSource === 'AUTO' ? '自动' : task.taskSource === 'MANUAL' ? '手动' : '历史任务'}</span>
      <div className="min-w-24 flex-1">
        <p className="privacy-mask">{task.jobName || '所选岗位'}{task.companyName ? ' · ' + task.companyName : ''}</p>
        {failed && task.errorMessage && <p className="privacy-mask mt-0.5 text-xs text-muted-foreground">{task.errorMessage}</p>}
      </div>
      <span className="text-xs text-muted-foreground">{failed ? '未完成' : task.status === 'QUEUED' ? '排队中' : task.status === 'COLLECTING' ? '收集资料' : '正在研判'}</span>
      {!failed && <button className={button} disabled={!!busy} onClick={() => void act('ai', () => postQueueAction(API_BASE + '/api/scoring/analysis/tasks/' + task.id + '/cancel'), '已请求取消研判')}>取消</button>}
    </div>)}
    {!visible.length && <p className="py-4 text-sm text-muted-foreground">当前没有符合条件的任务</p>}
  </Section>
}

export default function QueuesPage() {
  const { snapshot, offline, refresh, refreshing, aiTasks } = useQueueCenter()
  const [tab, setTab] = useState<Tab>('overview')
  const [busy, setBusy] = useState('')
  const [feedback, setFeedback] = useState<{ error: boolean; text: string } | null>(null)
  const [filter, setFilter] = useState('all')
  const [trackNames, setTrackNames] = useState<Record<number, string>>({})
  useEffect(() => {
    const controller = new AbortController()
    void fetch(API_BASE + '/api/tracks', { cache: 'no-store', signal: controller.signal })
      .then(res => res.ok ? res.json() : null)
      .then((body: { success?: boolean; tracks?: Array<{ id?: number; name?: string }> } | null) => {
        if (!body?.success || !Array.isArray(body.tracks)) return
        const names: Record<number, string> = {}
        for (const track of body.tracks) {
          if (typeof track.id === 'number' && typeof track.name === 'string' && track.name.trim()) {
            names[track.id] = track.name.trim()
          }
        }
        setTrackNames(names)
      })
      .catch(() => {})
    return () => controller.abort()
  }, [])
  const act: Act = async (key, request, success) => {
    if (busy) return false
    setBusy(key)
    setFeedback(null)
    try {
      await request()
      if (success) setFeedback({ error: false, text: success })
      return true
    } catch (error) {
      setFeedback({ error: true, text: error instanceof Error ? error.message : '操作未完成，请刷新后重试' })
      return false
    } finally { await refresh(); setBusy('') }
  }
  const history = useMemo(() => snapshot?.activities.flatMap(({ platform, snapshot: activity }) =>
    (activity.recentRuns ?? []).map(run => ({ platform, ...run })))
    .sort((a, b) => b.finishedAt.localeCompare(a.finishedAt)) ?? [], [snapshot])
  useEffect(() => {
    const id = window.location.hash.slice(1)
    if (id === 'plans' || id === 'records') setTab(id)
  }, [])
  const active = snapshot?.activities.filter(a => a.snapshot.isRunning) ?? []
  const running = snapshot?.deliveries.filter(d => d.snapshot.state === 'RUNNING') ?? []
  const alerts = snapshot?.activities.filter(a => a.snapshot.pausedByRisk || a.snapshot.accountMismatchWarning) ?? []
  const planned = snapshot?.activities.filter(a => a.snapshot.nextScanAt).sort((a,b) =>
    a.snapshot.nextScanAt!.localeCompare(b.snapshot.nextScanAt!))[0]
  const activeAi = aiTasks.filter(isActiveAnalysisTask)
  const aiCount = snapshot?.ai?.activeTotal ?? activeAi.length
  const count = (snapshot?.pendingCount.runningTasks ?? 0) + aiCount + Number(!!snapshot?.syncRunning)
  const pending = snapshot?.pendingCount.needsAction ?? 0
  const switchTab = (id: Tab) => { setTab(id); window.history.replaceState(null, '', '#' + id); setFeedback(null) }
  const resource = snapshot?.coordinator
  const stop = (platform: PlatformId, id: string) => act(platform,
    () => postQueueAction(QUEUE_API + '/plans/' + platform + '/runs/' + id + '/stop'), '正在停止本轮，定时计划保持不变')
  return <div className="space-y-4 pb-12">
    <FloatingTopBar
      left={
        <>
          <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/12 dark:bg-primary/20 text-primary shadow-xs shrink-0">
            <Radio className="h-[18px] w-[18px]" />
          </div>
          <div className="flex items-center gap-1.5 min-w-0">
            <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight whitespace-nowrap">
              任务中心
            </h1>
            <InfoTip
              maxWidth={300}
              label="任务中心说明"
              content={
                offline
                  ? '当前与本机服务连接中断，正在核对最新后台任务状态。'
                  : snapshot
                  ? `统一查看本机后台采集、投递、沟通同步与 AI 研判任务状态（时区：${snapshot.zoneId}）。`
                  : '统一查看本机后台调度与执行状态。'
              }
            />
            {offline && (
              <span className="rounded-full border border-amber-500/35 bg-amber-500/12 px-2 py-0.5 text-[10.5px] font-medium text-amber-800 dark:text-amber-300 whitespace-nowrap">
                连接中断
              </span>
            )}
          </div>
        </>
      }
      center={
        <FloatingTabBar ariaLabel="任务中心分区">
          {tabs.map(({ id, label, icon: Icon }) => (
            <button
              key={id}
              type="button"
              role="tab"
              aria-selected={tab === id}
              aria-current={tab === id ? 'page' : undefined}
              className={floatingTabButtonClass(tab === id, 'teal')}
              onClick={() => switchTab(id)}
            >
              <Icon className="h-4 w-4 shrink-0" />
              <span>{label}</span>
              {id === 'overview' && count > 0 && (
                <span className="rounded-full bg-primary/15 text-primary px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums">
                  {count}
                </span>
              )}
            </button>
          ))}
        </FloatingTabBar>
      }
      right={
        <button
          type="button"
          className={`inline-flex h-9 shrink-0 items-center justify-center gap-1.5 border px-3.5 text-xs font-medium text-slate-700 dark:text-slate-200 hover:text-primary transition-colors cursor-pointer disabled:cursor-not-allowed disabled:opacity-50 ${FLOATING_SECONDARY_BTN_CLASS}`}
          onClick={() => void refresh()}
          disabled={refreshing}
        >
          <RefreshCw size={14} className={refreshing ? 'animate-spin' : ''} />
          <span>刷新</span>
        </button>
      }
    />
    {feedback && <div role="status" className={'flex items-center justify-between rounded-xl border px-4 py-3 text-sm ' +
      (feedback.error ? 'border-amber-500/40 bg-amber-500/10' : 'border-primary/25 bg-primary/5')}>
      <span className={feedback.error ? 'privacy-mask' : ''}>{feedback.text}</span>
      <button aria-label="关闭提示" onClick={() => setFeedback(null)}><X size={15} /></button>
    </div>}
    {!snapshot && <div className={panel + ' flex items-center justify-center gap-3 p-12 text-sm text-muted-foreground'}>
      {offline ? <AlertCircle size={18} /> : <Loader2 size={18} className="animate-spin" />}
      {offline ? '暂时没有最新状态，请检查服务连接' : '正在同步任务'}
    </div>}
    {snapshot && tab === 'overview' && <>
      {pending > 0 && <Section title={'需要你处理 · ' + pending} extra={<AlertCircle size={18} className="text-amber-600" />}>
        {alerts.map(({ platform, snapshot: a }) => {
          const route = queuePlatform(platform)?.routePath
          return <div key={platform} className="flex flex-wrap items-center gap-3 py-3">
            <PlatformName platform={platform} /><span className="flex-1 text-xs">{a.accountMismatchWarning ? '账号已变化' : '需要完成验证'}</span>
            {route && <Link className={button} href={route}>前往处理<ChevronRight size={13} /></Link>}
          </div>
        })}
        {snapshot.issues.length > 0 && <DeliveryHistory act={act} busy={busy} issuesOnly />}
      </Section>}
      <section className={panel + ' overflow-hidden'}>
        <div className="flex flex-wrap items-center gap-4 bg-gradient-to-r from-primary/[0.08] to-transparent px-5 py-5">
          <span className="grid h-11 w-11 place-items-center rounded-2xl bg-primary/10 text-primary">
            {count ? <Radio size={22} /> : <CheckCircle2 size={22} />}
          </span>
          <div className="min-w-40 flex-1">
            <h2 className="text-lg font-semibold">{count ? count + ' 项任务进行中' : '当前没有运行中的任务'}</h2>
            <p className="mt-1 text-xs text-muted-foreground">{planned
              ? '下次巡检 · ' + platformTitle(planned.platform) + ' · ' + timeLabel(planned.snapshot.nextScanAt)
              : '暂未安排下一次巡检'}</p>
          </div>
          <button className={button} onClick={() => switchTab('plans')}>管理计划<ArrowRight size={14} /></button>
        </div>
        <div className="flex flex-wrap items-center gap-x-6 gap-y-2 border-t px-5 py-3 text-xs text-muted-foreground">
          <span>采集 {active.length}</span><span>投递 {running.length} 批</span><span>研判 {aiCount}</span>
          <span>浏览器占用 {resource?.browserUsed} / {resource?.browserCapacity}</span>
          {resource?.hasExclusiveRun && resource.exclusivePlatformLabel && (
            <span className="rounded-full border border-amber-500/35 bg-amber-500/10 px-2 py-0.5 text-[11px] font-medium text-amber-800 dark:text-amber-300">
              {resource.exclusivePlatformLabel}独占中
            </span>
          )}
          {!!resource?.waiting && <span>等待浏览器 {resource.waiting} 项</span>}
        </div>
      </section>
      {active.length > 0 && <Section title="正在采集">
        {active.map(({ platform, snapshot: a }) => {
          const coordAct = resource?.activities?.find(
            item => (item.platform === '51job' ? 'job51' : item.platform) === platform && item.usingBrowser
          )
          const isExclusive = coordAct ? coordAct.operation !== 'READ_ONLY_STEP' : false
          return <div key={platform} className="flex flex-wrap items-center gap-4 py-4">
          <div className="flex items-center gap-2">
            <PlatformName platform={platform} />
            {isExclusive && (
              <span
                title={a.exclusiveReadReason ? `独占原因：${a.exclusiveReadReason}` : '当前任务需要独占抓取浏览器'}
                className="rounded-full border border-amber-500/35 bg-amber-500/10 px-2 py-0.5 text-[11px] font-medium text-amber-800 dark:text-amber-300"
              >
                独占
              </span>
            )}
          </div>
          <div className="min-w-36 flex-1 space-y-1">
            <ActiveScanTrack status={a} />
            <p className="privacy-mask break-words text-sm text-muted-foreground">{a.currentProgressMessage || '正在准备采集'}</p>
          </div>
          {a.currentProgressCurrent != null && <span className="text-xs tabular-nums">{a.currentProgressCurrent}{a.currentProgressTotal ? ' / ' + a.currentProgressTotal : ''}</span>}
          {a.runId && <button className={button} disabled={!!busy || a.stopping} onClick={() => void stop(platform, a.runId!)}>
            {a.stopping ? '正在停止…' : '停止本轮'}</button>}
        </div>})}
      </Section>}
      {running.length > 0 && <Section title="已确认的投递">
        {running.map(d => <div className="py-3" key={d.snapshot.runId}><DeliveryList platform={d.platform} run={d.snapshot} /></div>)}
      </Section>}
      {(snapshot.syncRunning || snapshot.syncDeferred) && <Section title="沟通同步">
        <p className="py-4 text-sm">{snapshot.syncRunning ? '正在同步沟通进展' : '已顺延，等待合适的同步时间'}</p>
      </Section>}
      {snapshot.notifications?.digest && <Section title="每日简报" extra={<Link className="text-xs text-primary" href="/notifications">打开推送中心</Link>}>
        <div className="flex flex-wrap items-center gap-3 py-4 text-sm">
          <span>{digestStatus(snapshot.notifications.digest)}</span>
          <span className="text-xs text-muted-foreground">{snapshot.notifications.digest.times.join('、')}</span>
        </div>
      </Section>}
      {activeAi.length > 0 && <AnalysisList tasks={activeAi} busy={busy} act={act} trackNames={trackNames} />}
      <Section title="最近完成" extra={<button className="text-xs text-primary" onClick={() => switchTab('records')}>全部记录</button>}>
        {history.slice(0, 3).map((run, i) => <div key={i} className="flex flex-wrap items-center gap-3 py-3">
          <PlatformName platform={run.platform} /><p className="flex-1 text-sm">查看 {run.scannedCount} 个岗位，新增 {run.newJobCount} 个</p>
          <span className="text-xs text-muted-foreground">{timeLabel(run.finishedAt)}</span>
        </div>)}
        {!history.length && <p className="py-5 text-sm text-muted-foreground">暂无采集记录。开启计划后，完成的巡检会显示在这里。</p>}
      </Section>
    </>}
    {snapshot && tab === 'plans' && <>
      <Section title="岗位巡检" extra={<span className="text-xs text-muted-foreground">立即采集只执行一次，不会投递</span>}>
        {snapshot.activities.map(a => <PlanRow key={a.platform} plan={snapshot.plans[a.platform]} activity={a} act={act} busy={busy} />)}
      </Section>
      <OtherPlans plan={snapshot.notifications?.digest} busy={busy} act={act} deferred={snapshot.syncDeferred} />
      <Section title="相关全局策略" extra={<span className="text-xs text-muted-foreground">并发与安全阈值已统一收口到「设置」</span>}>
        <div className="flex flex-wrap items-center justify-between gap-3 py-3 text-sm">
          <div className="min-w-48 flex-1">
            <p className="font-medium">多平台同时采集与安全上限</p>
            <p className="mt-0.5 text-xs text-muted-foreground">
              当前策略：{resource?.capacityMode === 'ALL'
                ? '尽量并行（最多 6 个平台）'
                : resource?.capacityMode === 'CUSTOM'
                  ? (resource.configuredCapacity === 1 ? '单平台串行（1 个平台）' : `自定义 · 最多 ${resource.configuredCapacity} 个平台`)
                  : '单平台串行（1 个平台）'}
              {' · '}浏览器占用 {resource?.browserUsed ?? 0} / {resource?.browserCapacity ?? 6}
            </p>
          </div>
          <Link className={button} href="/env-config?tab=collection">前往采集与安全<ChevronRight size={13} /></Link>
        </div>
        <div className="flex flex-wrap items-center justify-between gap-3 py-3 text-sm">
          <div className="min-w-48 flex-1">
            <p className="font-medium">AI 自动分析与同时分析岗位数</p>
            <p className="mt-0.5 text-xs text-muted-foreground">管理采到新岗是否自动调用大模型深度分析，以及大模型同时分析的岗位路数。</p>
          </div>
          <Link className={button} href="/env-config?tab=ai-policy">前往 AI 策略<ChevronRight size={13} /></Link>
        </div>
      </Section>
    </>}
    {snapshot && tab === 'records' && <>
      <Section title="消息发送记录" extra={<Link className="text-xs text-primary" href="/notifications?tab=logs">全部发送记录</Link>}>
        {snapshot.notifications?.digest?.recent.map(log => <Link key={log.id} href={'/notifications?tab=logs&logId=' + log.id}
          className="flex flex-wrap items-center gap-3 py-3 text-sm hover:text-primary">
          <span>{eventLabels[log.eventType] ?? '消息推送'}</span>
          <span className="flex-1 text-xs text-muted-foreground">{log.channelType === 'EMAIL_SMTP' ? '邮件' : log.channelType}</span>
          <span className={log.status === 'FAILED' ? 'text-amber-600' : ''}>{log.status === 'SENT' ? '已发送' : log.status === 'FAILED' ? '发送失败' : '已跳过'}</span>
          <time className="text-xs text-muted-foreground">{timeLabel(log.createdAt)}</time><ChevronRight size={14} />
        </Link>)}
        {!snapshot.notifications?.digest?.recent.length && <p className="py-4 text-sm text-muted-foreground">暂无发送记录</p>}
      </Section>
      <AnalysisList failed tasks={aiTasks.filter(t => t.status === 'FAILED')} busy={busy} act={act} trackNames={trackNames} />
      <Section title="投递记录">
        <DeliveryHistory act={act} busy={busy} />
      </Section>
      <Section title="采集记录" extra={<select aria-label="按平台筛选" value={filter} onChange={e => setFilter(e.target.value)} className="rounded-lg border bg-background px-2 py-1 text-xs">
        <option value="all">全部平台</option>
        {snapshot.activities.map(a => <option key={a.platform} value={a.platform}>{platformTitle(a.platform)}</option>)}
      </select>}>
        {history.filter(r => filter === 'all' || r.platform === filter).map((run, i) => <div key={i} className="flex flex-wrap items-center gap-3 py-4">
          <PlatformName platform={run.platform} />
          <div className="min-w-40 flex-1 text-sm"><p>{scanResult[run.status] ?? '已结束'} · 新增 {run.newJobCount} 个岗位</p>
            <p className="privacy-mask mt-1 break-words text-xs text-muted-foreground">{run.summaryMessage}</p>
          </div><time className="text-xs text-muted-foreground">{timeLabel(run.finishedAt)}</time>
        </div>)}
        {!history.some(r => filter === 'all' || r.platform === filter) && <p className="py-5 text-sm text-muted-foreground">暂无采集记录</p>}
      </Section>
    </>}
  </div>
}
