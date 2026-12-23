import { API_BASE } from '@/lib/api'
import { PLATFORM_DESCRIPTORS, type PlatformId } from '@/lib/platforms'
import type { BatchDeliverSnapshot, BatchDeliverItemStatusDto } from '@/app/components/workbench/BatchDeliverModal'

export const QUEUE_API = API_BASE + '/api/queue-center'
export const QUEUE_STREAM = QUEUE_API + '/stream'
export const QUEUE_CHANGED = 'zeqi:queue-changed'
export const DELIVER_ITEM_FINISHED = 'zeqi:deliver-item-finished'
export const batchApi = (platform: PlatformId) => API_BASE + '/api/scoring/' + platform + '/batch-deliver'

// 服务端可以先注册新平台。没有对应工作台时不要把平台入口或投递能力回退到 Boss。
export function queuePlatform(platform: string) {
  const key = platform === '51job' ? 'job51' : platform
  return Object.hasOwn(PLATFORM_DESCRIPTORS, key) ? PLATFORM_DESCRIPTORS[key as PlatformId] : undefined
}

export type Plan = {
  platform: PlatformId
  enabled: boolean
  intervalMinutes: number
  activeHours: string
  minMinutes: number
  maxMinutes: number
  autoContact: boolean
}
export type History = {
  startedAt: string
  finishedAt: string
  status: string
  triggerSource: string
  scannedCount: number
  newJobCount: number
  deliveredCount: number
  summaryMessage: string
}
export type Activity = {
  platform: PlatformId
  snapshot: {
    isRunning: boolean
    stopping?: boolean
    runId?: string
    unavailable?: boolean
    lastMessage?: string
    lastScanAt?: string
    nextScanAt?: string
    currentTriggerSource?: string
    currentActiveTrackId?: number | null
    currentActiveTrackName?: string | null
    currentActiveTrackIndex?: number | null
    currentTotalActiveTracks?: number | null
    currentProgressMessage?: string
    currentProgressCurrent?: number
    currentProgressTotal?: number
    pausedByRisk?: boolean
    pausedByWaterline?: boolean
    accountMismatchWarning?: boolean
    exclusiveReadReason?: string
    recentRuns?: History[]
  }
}
export type DeliveryRecord = Pick<BatchDeliverItemStatusDto, 'jobId' | 'status' | 'imageResumeStatus' | 'jobClosed' | 'trackId' | 'resultCode'> & {
  sequence: number
  platform: PlatformId
  jobKey: string
  requestId: string
  runId: string
  itemId: string
  updatedAt: string
  acknowledged: boolean
}
export type DigestPlan = {
  revision: number
  globalEnabled: boolean
  enabled: boolean
  times: string[]
  subscribed: boolean
  nextAt?: string
  sending: boolean
  recent: Array<{ id: number; eventType: string; channelType: string; status: string; createdAt: string }>
}
export type QueueSnapshot = {
  instanceId: string
  version: number
  generatedAt: string
  zoneId: string
  activities: Activity[]
  plans: Partial<Record<PlatformId, Plan>>
  coordinator: {
    browserCapacity: number
    browserUsed: number
    activePlatform?: PlatformId
    activePlatformLabel?: string
    activePlatformLabels?: string[]
    hasExclusiveRun?: boolean
    exclusivePlatformLabel?: string
    activities?: Array<{ platform: string; runId: number; operation: string; usingBrowser: boolean }>
    waiting?: number
    capacityMode?: 'AUTO' | 'ALL' | 'CUSTOM'
    configuredCapacity?: number
  }
  deliveries: Array<{ platform: PlatformId; snapshot: BatchDeliverSnapshot }>
  latestDeliveries: DeliveryRecord[]
  issues: DeliveryRecord[]
  ai?: { activeTotal: number; runningLabel?: string }
  syncRunning: boolean
  syncDeferred: boolean
  pendingCount: { runningTasks: number; needsAction: number }
  notifications?: { digest?: DigestPlan }
}

export const isPending = (item: { status: string }) => item.status === 'PENDING' || item.status === 'SENDING'
export const imageWarning = (item: { imageResumeStatus?: string | null }) =>
  item.imageResumeStatus === 'UNCONFIRMED' || item.imageResumeStatus === 'FAILED'

export function outcomeLabel(item: Pick<DeliveryRecord, 'status' | 'imageResumeStatus' | 'resultCode'>) {
  if (item.status === 'SUCCESS' && imageWarning(item)) return item.imageResumeStatus === 'FAILED' ? '文字已发送，图简失败' : '文字已发送，图简待核对'
  if (item.status === 'UNCONFIRMED') return '结果待核对'
  if (item.resultCode === 'CANCELLED') return '已移出'
  if (item.resultCode === 'RESTART') return '服务重启，未发送'
  if (item.resultCode === 'LOGIN') return '需要登录'
  if (item.resultCode === 'RISK') return '需要验证'
  return { PENDING: '排队中', SENDING: '处理中', SUCCESS: '已发送', FAILED: '未成功', SKIPPED: '未发送' }[item.status]
}

export async function queueRequest<T>(url: string, options: RequestInit = {}): Promise<T> {
  const response = await fetch(url, { ...options, cache: 'no-store' })
  const body = await response.json().catch(() => null)
  if (!response.ok || !body?.success) throw new Error(body?.message || '暂时无法获取结果，请稍后刷新核对')
  return body as T
}

export function postQueueAction(url: string, body: Record<string, unknown> = {}) {
  return queueRequest<{ message?: string }>(url, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  })
}

export function confirmationId() {
  return Array.from(crypto.getRandomValues(new Uint32Array(4)), n => n.toString(16).padStart(8, '0')).join('')
}

export type QueueConfirmDialog = {
  title: string
  message: string
  confirmLabel: string
  cancelLabel?: string
  destructive?: boolean
}

type Receipt = { requestId: string; itemId: string; runId: string; platform: string; jobId: number }
type Acceptance = { success?: boolean; receipt?: Receipt; found?: boolean; message?: string; canWait?: boolean }
const pendingChecks = new Map<string, string>()

// 请求失联后只按原号查单。刷新时只保留编号，不写入招呼语、简历选项或岗位详情。
export async function enqueue(
  platform: PlatformId,
  item: { jobId: number } & Record<string, unknown>,
  confirm?: (dialog: QueueConfirmDialog) => Promise<boolean>,
) {
  const key = 'zeqi:confirm:' + platform + ':' + item.jobId
  const url = batchApi(platform)
  let original = pendingChecks.get(key)
  try { original ||= sessionStorage.getItem(key) || undefined } catch {}
  const requestId = original || confirmationId()
  const remember = (pending: boolean) => {
    if (pending) pendingChecks.set(key, requestId)
    else pendingChecks.delete(key)
    try {
      if (pending) sessionStorage.setItem(key, requestId)
      else sessionStorage.removeItem(key)
    } catch {}
  }
  const matches = (body: Acceptance | null) => {
    const r = body?.receipt
    return body?.success && r && r.platform === platform && r.jobId === item.jobId && r.requestId === requestId && r.itemId && r.runId
  }
  const check = async () => {
    const body = await queueRequest<Acceptance>(url + '/requests/' + encodeURIComponent(requestId), {
      signal: AbortSignal.timeout(5000),
    }).catch(() => null)
    if (body?.found === false) return null
    if (!matches(body)) throw new Error('暂时无法核对。请检查服务连接后再点确认，系统会先核对原请求。')
    remember(false)
    return body!.receipt!
  }
  if (original) {
    const receipt = await check()
    if (receipt) return receipt
    const retryMessage = '后台暂未查到上次请求。是否用原编号再次确认当前内容？同一个编号只会受理一次。'
    const ok = confirm
      ? await confirm({
          title: '核对上次投递请求',
          message: retryMessage,
          confirmLabel: '再次确认',
          cancelLabel: '暂不提交',
        })
      : window.confirm(retryMessage)
    if (!ok) {
      throw new Error('已保留原请求编号，未再次提交')
    }
  }
  const reconcile = async () => {
    const receipt = await check()
    if (receipt) return receipt
    throw new Error('尚未查到受理记录。再次确认会先核对原请求，不会自动重发。')
  }
  remember(true)
  for (const waitForBrowser of [false, true]) {
    const result = await fetch(url + '/enqueue', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ requestId, items: [item], waitForBrowser }),
      signal: AbortSignal.timeout(8000),
    }).catch(() => null)
    if (!result || result.status >= 500) return reconcile()
    const body: Acceptance | null = await result.json().catch(() => null)
    if (result.ok && matches(body)) {
      remember(false)
      return body!.receipt!
    }
    if (result.ok || !body) return reconcile()
    if (!waitForBrowser && result.status === 409 && body.canWait) {
      const waitMessage = '浏览器正在处理其他任务。是否排队等待最多 20 秒？超时后不会发送。'
      const shouldWait = confirm
        ? await confirm({
            title: '浏览器正忙',
            message: waitMessage,
            confirmLabel: '排队等待',
            cancelLabel: '取消',
          })
        : window.confirm(waitMessage)
      if (shouldWait) continue
    }
    remember(false)
    throw new Error(body.canWait ? '未加入队列，未发送' : body.message || '没有加入队列，请核对岗位')
  }
  return reconcile()
}
