'use client'

import { useEffect, useState } from 'react'
import { Check, Inbox, Loader2, RotateCcw, ScanSearch, SkipForward, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { InfoTip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import {
  canUndo,
  confirmLabel,
  formatSuggestionTime,
  isActionable,
  kindLabel,
  normalizeSuggestion,
  normalizeSuggestionList,
  platformLabel,
  pruneDisposed,
  removeDisposed,
  sourceLabel,
  statusLabel,
  upsertDisposed,
  validateManualBlacklist,
  validateManualSkip,
  type PendingSuggestion,
} from '@/lib/pending-suggestions'

type Feedback = { success: boolean; text: string; privacyText?: string } | null

async function readErrorMessage(res: Response, fallback: string): Promise<string> {
  const err = (await res.json().catch(() => ({}))) as { message?: string }
  return err.message || fallback
}

/**
 * 待确认建议：只生成建议，用户确认才生效，可撤销。
 * 生成入口全部纯本地、手动触发（扫描本地已同步快照 / 手动标记），
 * 只调 /api/suggestions 本地接口，不挂投递/同步/采集路径，零新增平台请求。
 */
export default function PendingSuggestionsPanel() {
  const { privacyMode } = usePrivacy()
  const [pending, setPending] = useState<PendingSuggestion[]>([])
  const [disposed, setDisposed] = useState<PendingSuggestion[]>([])
  const [loading, setLoading] = useState(true)
  const [busyId, setBusyId] = useState<number | null>(null)
  const [scanning, setScanning] = useState(false)
  const [submitting, setSubmitting] = useState<'blacklist' | 'skip' | null>(null)
  const [feedback, setFeedback] = useState<Feedback>(null)
  const [blacklistCompany, setBlacklistCompany] = useState('')
  const [blacklistJob, setBlacklistJob] = useState('')
  const [skipCompany, setSkipCompany] = useState('')
  const [skipJob, setSkipJob] = useState('')
  const [skipNote, setSkipNote] = useState('')

  const fetchPending = async (keepFeedback = false) => {
    try {
      setLoading(true)
      const res = await fetch(`${API_BASE}/api/suggestions/pending`, { cache: 'no-store' })
      if (!res.ok) throw new Error(await readErrorMessage(res, `HTTP ${res.status}`))
      const list = normalizeSuggestionList(await res.json())
      setPending(list)
      setDisposed((prev) => pruneDisposed(prev, list))
      if (!keepFeedback) setFeedback(null)
    } catch (e) {
      setFeedback({
        success: false,
        text: e instanceof Error && e.message ? `读取待确认建议失败：${e.message}` : '读取待确认建议失败，请确认后端服务运行正常',
        privacyText: '读取待确认建议失败，请确认后端服务运行正常',
      })
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => {
    void fetchPending()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const act = async (item: PendingSuggestion, action: 'confirm' | 'dismiss' | 'undo') => {
    if (busyId != null) return
    setBusyId(item.id)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/suggestions/${item.id}/${action}`, { method: 'POST' })
      if (!res.ok) {
        setFeedback({ success: false, text: await readErrorMessage(res, '操作失败，请稍后重试') })
        return
      }
      const updated = normalizeSuggestion(await res.json())
      if (action === 'undo') {
        setDisposed((prev) => removeDisposed(prev, item.id))
        setFeedback({ success: true, text: '已撤销，恢复为待确认', privacyText: '已撤销一条建议' })
      } else if (updated) {
        setDisposed((prev) => upsertDisposed(prev, updated))
        setFeedback({
          success: true,
          text:
            action === 'confirm'
              ? item.kind === 'BLACKLIST_COMPANY'
                ? '已确认，公司已加入黑名单；点「撤销」可恢复（只移除本次确认新建的条目）'
                : '已确认已知悉，岗位未删除，仍可手动投递；点「撤销」可恢复'
              : '已忽略，之后同类信号不再重复生成；点「撤销」可恢复',
          privacyText: action === 'confirm' ? '已确认一条建议' : '已忽略一条建议',
        })
      }
      await fetchPending(true)
    } catch {
      setFeedback({ success: false, text: '操作失败，请检查后端连接' })
    } finally {
      setBusyId(null)
    }
  }

  const scanLocal = async () => {
    if (scanning) return
    setScanning(true)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/suggestions/scan-local-rejections`, { method: 'POST' })
      if (!res.ok) {
        setFeedback({ success: false, text: await readErrorMessage(res, '扫描失败，请稍后重试') })
        return
      }
      const data = (await res.json()) as { created?: number }
      const created = typeof data.created === 'number' ? data.created : 0
      setFeedback({
        success: true,
        text:
          created > 0
            ? `扫描本地记录完成，新生成 ${created} 条待确认建议；确认前不会生效`
            : '扫描本地记录完成，没有新的拒绝记录需要生成建议',
        privacyText: '扫描本地记录完成',
      })
      await fetchPending(true)
    } catch {
      setFeedback({ success: false, text: '扫描失败，请检查后端连接' })
    } finally {
      setScanning(false)
    }
  }

  const submitManual = async (which: 'blacklist' | 'skip') => {
    if (submitting) return
    const invalid =
      which === 'blacklist'
        ? validateManualBlacklist(blacklistCompany)
        : validateManualSkip(skipCompany, skipJob)
    if (invalid) {
      setFeedback({ success: false, text: invalid })
      return
    }
    setSubmitting(which)
    setFeedback(null)
    try {
      const res = await fetch(
        `${API_BASE}/api/suggestions/${which === 'blacklist' ? 'manual-blacklist' : 'manual-skip'}`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(
            which === 'blacklist'
              ? { companyName: blacklistCompany.trim(), jobName: blacklistJob.trim() || undefined }
              : {
                  companyName: skipCompany.trim() || undefined,
                  jobName: skipJob.trim() || undefined,
                  note: skipNote.trim() || undefined,
                }
          ),
        }
      )
      if (!res.ok) {
        setFeedback({ success: false, text: await readErrorMessage(res, '生成建议失败，请稍后重试') })
        return
      }
      if (which === 'blacklist') {
        setBlacklistCompany('')
        setBlacklistJob('')
      } else {
        setSkipCompany('')
        setSkipJob('')
        setSkipNote('')
      }
      setFeedback({
        success: true,
        text: '已生成待确认建议；确认前不会生效，可在下方确认或忽略',
        privacyText: '已生成一条待确认建议',
      })
      await fetchPending(true)
    } catch {
      setFeedback({ success: false, text: '生成建议失败，请检查后端连接' })
    } finally {
      setSubmitting(null)
    }
  }

  const renderItem = (item: PendingSuggestion) => {
    const busy = busyId === item.id
    const title =
      item.kind === 'BLACKLIST_COMPANY'
        ? item.companyName || '未注明公司'
        : [item.companyName, item.jobName].filter(Boolean).join(' · ') || '未注明岗位'
    return (
      <div
        key={item.id}
        className="rounded-lg border border-slate-200/70 dark:border-white/10 bg-white dark:bg-[#171d29] px-3 py-2.5 text-xs space-y-1.5"
      >
        <div className="flex flex-wrap items-center gap-1.5">
          <span
            className={`shrink-0 rounded px-1.5 py-0.5 text-[10px] font-medium ${
              item.kind === 'BLACKLIST_COMPANY'
                ? 'bg-orange-500/12 text-orange-700 dark:text-orange-300'
                : 'bg-sky-500/12 text-sky-700 dark:text-sky-300'
            }`}
          >
            {kindLabel(item.kind)}
          </span>
          <span className="font-medium text-foreground privacy-mask">{title}</span>
          {item.kind === 'BLACKLIST_COMPANY' && item.jobName && (
            <span className="text-muted-foreground privacy-mask">岗位：{item.jobName}</span>
          )}
          <span className="ml-auto shrink-0 text-[11px] text-muted-foreground">
            {statusLabel(item.status)}
          </span>
        </div>
        {item.reason && <p className="leading-5 text-muted-foreground privacy-mask">{item.reason}</p>}
        <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-muted-foreground">
          <span>来源：{sourceLabel(item)}</span>
          <span>{platformLabel(item.platform)}</span>
          <span>{formatSuggestionTime(item.createdAt)}</span>
        </div>
        <div className="flex flex-wrap gap-1.5 pt-0.5">
          {isActionable(item) && (
            <>
              <Button
                type="button"
                size="sm"
                disabled={busyId != null}
                onClick={() => void act(item, 'confirm')}
              >
                {busy ? <Loader2 className="animate-spin" /> : <Check />}
                {confirmLabel(item.kind)}
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={busyId != null}
                onClick={() => void act(item, 'dismiss')}
              >
                <X />
                忽略
              </Button>
            </>
          )}
          {canUndo(item) && (
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={busyId != null}
              onClick={() => void act(item, 'undo')}
            >
              {busy ? <Loader2 className="animate-spin" /> : <RotateCcw />}
              撤销
            </Button>
          )}
        </div>
      </div>
    )
  }

  return (
    <Card className="border-sky-500/20">
      <CardHeader className="pb-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <CardTitle className="flex flex-wrap items-center gap-2 text-base">
            <Inbox className="h-4.5 w-4.5 text-sky-500 shrink-0" />
            <span>待确认建议（{pending.length} 条）</span>
            <span className="rounded-full bg-sky-500/12 text-sky-700 dark:text-sky-300 px-2.5 py-0.5 text-[11px] font-semibold">
              确认前无副作用
            </span>
            <InfoTip
              maxWidth={380}
              content="这里只生成建议：确认前不会拉黑任何公司、不会删岗；点确认才生效，确认或忽略后都可撤销。生成入口全部手动触发且只读本地数据，不联网、不同步平台、不新增平台请求。"
            />
          </CardTitle>
          <Button type="button" size="sm" variant="outline" disabled={scanning} onClick={() => void scanLocal()}>
            {scanning ? <Loader2 className="animate-spin" /> : <ScanSearch />}
            扫描本地拒绝记录
          </Button>
        </div>
        <p className="text-[11.5px] leading-5 text-muted-foreground">
          扫描只读本地已同步的沟通记录（不联网、不同步平台），把 HR 已回复「不合适」类状态的公司生成「建议加入黑名单」；
          你确认后才真正拉黑，忽略后不再重复提醒，两者都可撤销。
        </p>
      </CardHeader>

      <CardContent className="space-y-3.5">
        <div className="grid grid-cols-1 lg:grid-cols-2 gap-3.5">
          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.02] p-3.5 space-y-2">
            <h3 className="text-sm font-semibold">手动标记已拒绝公司</h3>
            <p className="text-[11.5px] leading-5 text-muted-foreground">
              只生成一条待确认建议，不会直接拉黑；确认后才加入黑名单。
            </p>
            <Input
              className="privacy-mask"
              value={blacklistCompany}
              onChange={(e) => setBlacklistCompany(e.target.value)}
              placeholder="公司名称（必填）"
              aria-label="已拒绝公司名称"
            />
            <Input
              className="privacy-mask"
              value={blacklistJob}
              onChange={(e) => setBlacklistJob(e.target.value)}
              placeholder="岗位名称（可选）"
              aria-label="已拒绝岗位名称"
            />
            <Button
              type="button"
              size="sm"
              disabled={submitting != null || !blacklistCompany.trim()}
              onClick={() => void submitManual('blacklist')}
            >
              {submitting === 'blacklist' ? <Loader2 className="animate-spin" /> : <Inbox />}
              生成拉黑建议
            </Button>
          </div>

          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.02] p-3.5 space-y-2">
            <h3 className="text-sm font-semibold">手动标记建议跳过岗位</h3>
            <p className="text-[11.5px] leading-5 text-muted-foreground">
              只做标记，不删岗、不挡手动投递；确认只是标记已知悉。
            </p>
            <Input
              className="privacy-mask"
              value={skipCompany}
              onChange={(e) => setSkipCompany(e.target.value)}
              placeholder="公司名称（与岗位至少填一项）"
              aria-label="建议跳过公司名称"
            />
            <Input
              className="privacy-mask"
              value={skipJob}
              onChange={(e) => setSkipJob(e.target.value)}
              placeholder="岗位名称（与公司至少填一项）"
              aria-label="建议跳过岗位名称"
            />
            <Input
              className="privacy-mask"
              value={skipNote}
              onChange={(e) => setSkipNote(e.target.value)}
              placeholder="备注（可选）"
              aria-label="建议跳过备注"
            />
            <Button
              type="button"
              size="sm"
              disabled={submitting != null || (!skipCompany.trim() && !skipJob.trim())}
              onClick={() => void submitManual('skip')}
            >
              {submitting === 'skip' ? <Loader2 className="animate-spin" /> : <SkipForward />}
              生成跳过建议
            </Button>
          </div>
        </div>

        {feedback && (
          <div
            className={`rounded-xl border px-3 py-2 text-xs flex items-center justify-between gap-2 ${
              feedback.success
                ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
                : 'border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300'
            }`}
          >
            <span>{privacyMode ? feedback.privacyText ?? feedback.text : feedback.text}</span>
            <button
              type="button"
              onClick={() => setFeedback(null)}
              className="opacity-70 hover:opacity-100 shrink-0"
              aria-label="关闭提示"
            >
              ×
            </button>
          </div>
        )}

        {loading ? (
          <div className="py-8 text-center text-xs text-muted-foreground flex items-center justify-center gap-2">
            <Loader2 className="h-4 w-4 animate-spin" />
            <span>正在加载待确认建议...</span>
          </div>
        ) : pending.length === 0 ? (
          <div className="text-center py-6 text-muted-foreground bg-white/60 dark:bg-white/[0.02] rounded-lg border border-dashed border-slate-200/80 dark:border-white/10 px-3">
            <p className="text-xs leading-5">
              暂无待确认建议。可点右上角「扫描本地拒绝记录」，或在上方手动标记生成。
            </p>
          </div>
        ) : (
          <div className="space-y-1.5">{pending.map(renderItem)}</div>
        )}

        {disposed.length > 0 && (
          <div className="space-y-1.5">
            <h3 className="text-xs font-semibold text-muted-foreground">
              本次已处置（{disposed.length} 条，可撤销恢复为待确认；刷新页面后此列表清空，已确认的黑名单仍在上方黑名单中管理）
            </h3>
            {disposed.map(renderItem)}
          </div>
        )}
      </CardContent>
    </Card>
  )
}
