'use client'

import { useEffect, useState } from 'react'
import { BiBuilding, BiPlus, BiTrash } from 'react-icons/bi'
import { Loader2 } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Select } from '@/components/ui/select'
import { InfoTip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import { isImeSafeEnter } from '@/lib/utils'
import { usePrivacy } from '@/app/components/PrivacyProvider'

export type BlacklistItem = {
  id: number
  value: string
  type: 'company' | 'job' | 'recruiter'
}

type Props = {
  onCountChange?: (count: number) => void
}

export default function GlobalBlacklistPanel({ onCountChange }: Props) {
  const { privacyMode } = usePrivacy()
  const [items, setItems] = useState<BlacklistItem[]>([])
  const [loading, setLoading] = useState(true)
  const [submitting, setSubmitting] = useState(false)
  const [deletingId, setDeletingId] = useState<number | null>(null)
  const [keyword, setKeyword] = useState('')
  const [type, setType] = useState<'company' | 'job' | 'recruiter'>('company')
  const [feedback, setFeedback] = useState<{ success: boolean; text: string; privacyText?: string } | null>(null)

  const fetchBlacklist = async () => {
    try {
      setLoading(true)
      const res = await fetch(`${API_BASE}/api/boss/config`, { cache: 'no-store' })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      const raw: Array<{ id: number; value: string; type?: string }> = Array.isArray(data?.blacklist)
        ? data.blacklist
        : []
      const normalized: BlacklistItem[] = raw.map((item) => {
        const t = item.type === 'job' || item.type === 'recruiter' ? item.type : 'company'
        return { id: item.id, value: item.value, type: t }
      })
      setItems(normalized)
      onCountChange?.(normalized.length)
      setFeedback(null)
    } catch {
      setFeedback({ success: false, text: '读取全局黑名单失败，请确认后端服务运行正常' })
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => {
    void fetchBlacklist()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const handleAdd = async () => {
    const clean = keyword.trim()
    if (!clean || submitting) return
    setSubmitting(true)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ value: clean, type }),
      })
      if (!res.ok) {
        const err = await res.json().catch(() => ({}))
        const fallback = '添加黑名单失败，请稍后重试'
        setFeedback({ success: false, text: err.message || fallback, privacyText: fallback })
        return
      }
      setKeyword('')
      await fetchBlacklist()
      setFeedback({
        success: true,
        text: `已添加「${clean}」至全局屏蔽黑名单，全平台立即生效`,
        privacyText: '已添加全局黑名单条目，全平台立即生效',
      })
    } catch {
      setFeedback({ success: false, text: '添加黑名单失败，请检查后端连接' })
    } finally {
      setSubmitting(false)
    }
  }

  const handleDelete = async (item: BlacklistItem) => {
    if (deletingId != null) return
    setDeletingId(item.id)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist/${item.id}`, {
        method: 'DELETE',
      })
      if (!res.ok) {
        setFeedback({ success: false, text: '移除黑名单失败，请稍后重试' })
        return
      }
      const next = items.filter((x) => x.id !== item.id)
      setItems(next)
      onCountChange?.(next.length)
      setFeedback({ success: true, text: `已移出黑名单：${item.value}`, privacyText: '已移出黑名单条目' })
    } catch {
      setFeedback({ success: false, text: '移除黑名单失败，请检查后端连接' })
    } finally {
      setDeletingId(null)
    }
  }

  const columns: Array<{
    key: 'company' | 'job' | 'recruiter'
    title: string
    emptyText: string
    accentClass: string
  }> = [
    { key: 'company', title: '公司黑名单', emptyText: '暂无公司黑名单（可添加现东家/关联集团）', accentClass: 'text-orange-500' },
    { key: 'job', title: '岗位关键词黑名单', emptyText: '暂无岗位关键词黑名单', accentClass: 'text-rose-500' },
    { key: 'recruiter', title: 'HR / 招聘者黑名单', emptyText: '暂无 HR 黑名单', accentClass: 'text-amber-500' },
  ]

  return (
    <Card className="animate-in fade-in slide-in-from-bottom-4 duration-300">
      <CardHeader className="pb-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <CardTitle className="flex flex-wrap items-center gap-2 text-base">
            <BiBuilding className="text-orange-500 shrink-0" />
            <span>全局黑名单管理 ({items.length} 条)</span>
            <span className="rounded-full bg-orange-500/12 text-orange-700 dark:text-orange-300 px-2 py-0.5 text-[11px] font-medium">
              全平台 &amp; 评分红线共享
            </span>
            <InfoTip
              maxWidth={380}
              content="用于全站永久屏蔽不想触达的对象（如现东家防撞、拉黑公司或特定 HR/岗位词）；增删后即时落库，对全平台采集、推送、投递与评分红线生效。按方向灵活排除外包或猎头，建议在「求职意向 → 避坑与红线」用开关控制。"
            />
          </CardTitle>
          <span className="text-[11px] text-muted-foreground">增删即刻生效，无需点击保存</span>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        <div className="flex flex-col sm:flex-row gap-2">
          <Select
            aria-label="黑名单类型"
            value={type}
            onChange={(e) => setType(e.target.value as 'company' | 'job' | 'recruiter')}
            className="sm:w-36"
          >
            <option value="company">公司名称</option>
            <option value="job">岗位关键词</option>
            <option value="recruiter">HR 职位/称呼</option>
          </Select>
          <Input
            className="privacy-mask"
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            placeholder={
              type === 'company'
                ? '输入公司名称（如现东家、外包集团名）后按回车添加'
                : type === 'job'
                ? '输入不想看的岗位关键词（如电销、外派）'
                : '输入想永久跳过的 HR 称呼/职位（常规筛猎头请用「避坑与红线」开关）'
            }
            onKeyDown={(e) => {
              if (isImeSafeEnter(e)) {
                e.preventDefault()
                void handleAdd()
              }
            }}
          />
          <Button
            type="button"
            disabled={submitting || !keyword.trim()}
            onClick={() => void handleAdd()}
            className="whitespace-nowrap shrink-0"
          >
            {submitting ? <Loader2 className="mr-1 h-4 w-4 animate-spin" /> : <BiPlus className="mr-0.5 text-base" />}
            添加屏蔽
          </Button>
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
            >
              ×
            </button>
          </div>
        )}

        {loading ? (
          <div className="py-10 text-center text-xs text-muted-foreground flex items-center justify-center gap-2">
            <Loader2 className="h-4 w-4 animate-spin" />
            <span>正在加载全局黑名单...</span>
          </div>
        ) : (
          <div className="grid grid-cols-1 lg:grid-cols-3 gap-4">
            {columns.map((col) => {
              const list = items.filter((item) => item.type === col.key)
              return (
                <div
                  key={col.key}
                  className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.02] p-3.5 space-y-2.5"
                >
                  <h3 className="text-sm font-semibold flex items-center justify-between gap-2">
                    <span className="flex items-center gap-1.5">
                      <BiBuilding className={col.accentClass} />
                      <span>{col.title}</span>
                    </span>
                    <span className="rounded-full bg-slate-200/70 dark:bg-white/10 px-2 py-0.5 text-[11px] font-medium text-muted-foreground tabular-nums">
                      {list.length}
                    </span>
                  </h3>
                  <div className="space-y-1.5 max-h-80 overflow-y-auto pr-1">
                    {list.length === 0 ? (
                      <div className="text-center py-6 text-muted-foreground bg-white/60 dark:bg-white/[0.02] rounded-lg border border-dashed border-slate-200/80 dark:border-white/10 px-3">
                        <p className="text-xs">{col.emptyText}</p>
                      </div>
                    ) : (
                      list.map((item) => (
                        <div
                          key={item.id}
                          className="flex items-center justify-between gap-2 rounded-lg border border-slate-200/70 dark:border-white/10 bg-white dark:bg-[#171d29] px-3 py-2 text-xs hover:border-rose-300/70 dark:hover:border-rose-500/40 transition-colors"
                        >
                          <span className="truncate font-medium text-foreground privacy-mask">{item.value}</span>
                          <button
                            type="button"
                            disabled={deletingId === item.id}
                            onClick={() => void handleDelete(item)}
                            title="移出黑名单"
                            aria-label={privacyMode ? '移出黑名单条目' : `移出黑名单 ${item.value}`}
                            className="inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-md text-muted-foreground hover:text-rose-600 hover:bg-rose-500/10 transition-colors disabled:opacity-40"
                          >
                            {deletingId === item.id ? (
                              <Loader2 className="h-3.5 w-3.5 animate-spin" />
                            ) : (
                              <BiTrash className="text-sm" />
                            )}
                          </button>
                        </div>
                      ))
                    )}
                  </div>
                </div>
              )
            })}
          </div>
        )}
      </CardContent>
    </Card>
  )
}
