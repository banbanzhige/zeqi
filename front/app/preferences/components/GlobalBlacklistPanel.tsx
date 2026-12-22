'use client'

import { useEffect, useMemo, useState } from 'react'
import { BiBuilding, BiPlus, BiTrash } from 'react-icons/bi'
import { Check, Loader2, ShieldBan, UserX, Briefcase } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Select } from '@/components/ui/select'
import { InfoTip } from '@/components/ui/tooltip'
import { API_BASE } from '@/lib/api'
import { isImeSafeEnter } from '@/lib/utils'
import { usePrivacy } from '@/app/components/PrivacyProvider'

export type BlacklistType = 'company' | 'job' | 'job_content' | 'recruiter'

export type BlacklistItem = {
  id: number
  value: string
  type: BlacklistType
}

type Props = {
  onCountChange?: (count: number) => void
}

const QUICK_SUGGESTIONS: Record<BlacklistType, { hint: string; terms: string[] }> = {
  company: {
    hint: '按公司名称拦截（常见中介/人力参考，点击才加入，出厂默认为空）：',
    terms: ['劳务派遣', '人力资源', '人才服务', '外包'],
  },
  job: {
    hint: '只查岗位标题与标签，不误伤正文背景（点击才加入）：',
    terms: ['电销', '纯销售', '客服', '实习'],
  },
  job_content: {
    hint: '连岗位说明正文一起严查，自动跳过“非/无/不”否定句（点击才加入）：',
    terms: ['招转培', '培训贷', '付费培训', '无底薪'],
  },
  recruiter: {
    hint: '同时匹配 HR 姓名和 HR 职位（点击才加入）：',
    terms: ['猎头', '招聘顾问'],
  },
}

const PLACEHOLDERS: Record<BlacklistType, string> = {
  company: '输入公司名称或简称（如现东家、劳务派遣、人力资源）回车添加',
  job: '输入不想投的岗位标题词（如电销、销售、实习），不误伤正文背景描述',
  job_content: '输入藏在正文里的雷词（如招转培、培训贷、无底薪），自动跳过“非/无/不”否定句',
  recruiter: '输入要跳过的 HR 姓名或职位（如某位 HR 名字、猎头），姓名和职位都会匹配',
}

function normalizeBlacklistType(raw?: string): BlacklistType {
  const t = (raw || '').trim().toLowerCase()
  if (t === 'job' || t === 'job_content' || t === 'recruiter') return t
  return 'company'
}

export default function GlobalBlacklistPanel({ onCountChange }: Props) {
  const { privacyMode } = usePrivacy()
  const [items, setItems] = useState<BlacklistItem[]>([])
  const [loading, setLoading] = useState(true)
  const [submitting, setSubmitting] = useState(false)
  const [deletingId, setDeletingId] = useState<number | null>(null)
  const [keyword, setKeyword] = useState('')
  const [type, setType] = useState<BlacklistType>('company')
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
      const normalized: BlacklistItem[] = raw.map((item) => ({
        id: item.id,
        value: item.value,
        type: normalizeBlacklistType(item.type),
      }))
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

  const existingKeys = useMemo(() => {
    const set = new Set<string>()
    for (const item of items) {
      set.add(`${item.type}:${item.value.trim().toLowerCase()}`)
    }
    return set
  }, [items])

  const addEntry = async (rawValue: string, targetType: BlacklistType, clearInput: boolean) => {
    const clean = rawValue.trim()
    if (!clean || submitting) return
    if (existingKeys.has(`${targetType}:${clean.toLowerCase()}`)) {
      setFeedback({
        success: true,
        text: `「${clean}」已在对应黑名单中`,
        privacyText: '该条目已在对应黑名单中',
      })
      return
    }
    setSubmitting(true)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ value: clean, type: targetType }),
      })
      if (!res.ok) {
        const err = await res.json().catch(() => ({}))
        const fallback = '添加黑名单失败，请稍后重试'
        setFeedback({ success: false, text: err.message || fallback, privacyText: fallback })
        return
      }
      if (clearInput) setKeyword('')
      await fetchBlacklist()
      setFeedback({
        success: true,
        text: `已添加「${clean}」至全局黑名单，所有方向与平台立即生效`,
        privacyText: '已添加全局黑名单条目，所有方向与平台立即生效',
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

  const companyItems = useMemo(() => items.filter((item) => item.type === 'company'), [items])
  const jobItems = useMemo(
    () => items.filter((item) => item.type === 'job' || item.type === 'job_content'),
    [items]
  )
  const recruiterItems = useMemo(() => items.filter((item) => item.type === 'recruiter'), [items])

  const columns = [
    {
      key: 'company',
      title: '屏蔽公司',
      subtitle: '查公司名称',
      list: companyItems,
      emptyText: '暂无屏蔽公司（可添加现东家、讨厌的外包或人力公司）',
      icon: <BiBuilding className="text-orange-500 text-base shrink-0" />,
    },
    {
      key: 'job',
      title: '屏蔽岗位',
      subtitle: '标题或正文严查',
      list: jobItems,
      emptyText: '暂无屏蔽岗位词（可按「只查标题」或「含正文严查」添加）',
      icon: <Briefcase className="h-3.5 w-3.5 text-rose-500 shrink-0" />,
    },
    {
      key: 'recruiter',
      title: '屏蔽招聘者',
      subtitle: '查 HR 姓名和职位',
      list: recruiterItems,
      emptyText: '暂无屏蔽招聘者（填 HR 姓名或职位均可生效）',
      icon: <UserX className="h-3.5 w-3.5 text-amber-500 shrink-0" />,
    },
  ]

  const activeSuggestions = QUICK_SUGGESTIONS[type]

  return (
    <Card className="border-orange-500/20">
      <CardHeader className="pb-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <CardTitle className="flex flex-wrap items-center gap-2 text-base">
            <ShieldBan className="h-4.5 w-4.5 text-orange-500 shrink-0" />
            <span>全局黑名单（{items.length} 条）</span>
            <span className="rounded-full bg-orange-500/12 text-orange-700 dark:text-orange-300 px-2.5 py-0.5 text-[11px] font-semibold">
              所有方向共享
            </span>
            <span className="rounded-full bg-rose-500/10 text-rose-700 dark:text-rose-300 px-2.5 py-0.5 text-[11px] font-medium">
              自动 / 批量投递强制跳过
            </span>
            <InfoTip
              maxWidth={380}
              content="用于全站坚决屏蔽不想触达的对象（如现东家防撞、拉黑的公司、雷区岗位词或指定 HR）。命中后全平台判 D 级，且在自动投递与手动批量投递中均会强制跳过；出厂默认为空，全部由你按需添加。工位浏览按 Alt+P 可一键隐私打码。"
            />
          </CardTitle>
          <span className="text-[11px] text-muted-foreground">即添即存，无需点击右上角保存</span>
        </div>
      </CardHeader>

      <CardContent className="space-y-3.5">
        <div className="flex flex-col sm:flex-row gap-2">
          <Select
            aria-label="黑名单类型"
            value={type}
            onChange={(e) => setType(e.target.value as BlacklistType)}
            className="sm:w-52 shrink-0"
          >
            <option value="company">屏蔽公司（查公司名）</option>
            <option value="job">屏蔽岗位（只查标题和标签）</option>
            <option value="job_content">屏蔽岗位（含正文严查）</option>
            <option value="recruiter">屏蔽招聘者（查姓名和职位）</option>
          </Select>
          <Input
            className="privacy-mask"
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            placeholder={PLACEHOLDERS[type]}
            onKeyDown={(e) => {
              if (isImeSafeEnter(e)) {
                e.preventDefault()
                void addEntry(keyword, type, true)
              }
            }}
          />
          <Button
            type="button"
            disabled={submitting || !keyword.trim()}
            onClick={() => void addEntry(keyword, type, true)}
            className="whitespace-nowrap shrink-0"
          >
            {submitting ? <Loader2 className="mr-1 h-4 w-4 animate-spin" /> : <BiPlus className="mr-0.5 text-base" />}
            添加屏蔽
          </Button>
        </div>

        {/* 按需点选快捷参考（出厂空白，绝不替用户预设） */}
        <div className="flex flex-wrap items-center gap-1.5 text-[11.5px] text-muted-foreground">
          <span>{activeSuggestions.hint}</span>
          {activeSuggestions.terms.map((term) => {
            const added = existingKeys.has(`${type}:${term.toLowerCase()}`)
            return (
              <button
                key={`${type}-${term}`}
                type="button"
                disabled={submitting || added}
                onClick={() => void addEntry(term, type, false)}
                className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors ${
                  added
                    ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300 cursor-default'
                    : 'border-slate-200 dark:border-white/15 bg-white dark:bg-white/[0.04] text-foreground/80 hover:border-orange-400/70 hover:text-orange-700 dark:hover:text-orange-300 cursor-pointer'
                }`}
              >
                {added ? <Check className="h-3 w-3 shrink-0" /> : <BiPlus className="text-xs shrink-0 opacity-75" />}
                <span>{term}</span>
              </button>
            )
          })}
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
            <span>正在加载全局黑名单...</span>
          </div>
        ) : (
          <div className="grid grid-cols-1 lg:grid-cols-3 gap-3.5">
            {columns.map((col) => (
              <div
                key={col.key}
                className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.02] p-3.5 space-y-2.5"
              >
                <div className="flex items-center justify-between gap-2">
                  <h3 className="text-sm font-semibold flex items-center gap-1.5 min-w-0">
                    {col.icon}
                    <span className="truncate">{col.title}</span>
                    <span className="text-[11px] font-normal text-muted-foreground truncate">· {col.subtitle}</span>
                  </h3>
                  <span className="rounded-full bg-slate-200/70 dark:bg-white/10 px-2 py-0.5 text-[11px] font-medium text-muted-foreground tabular-nums shrink-0">
                    {col.list.length}
                  </span>
                </div>
                <div className="space-y-1.5 max-h-72 overflow-y-auto pr-1">
                  {col.list.length === 0 ? (
                    <div className="text-center py-6 text-muted-foreground bg-white/60 dark:bg-white/[0.02] rounded-lg border border-dashed border-slate-200/80 dark:border-white/10 px-3">
                      <p className="text-xs leading-5">{col.emptyText}</p>
                    </div>
                  ) : (
                    col.list.map((item) => (
                      <div
                        key={item.id}
                        className="flex items-center justify-between gap-2 rounded-lg border border-slate-200/70 dark:border-white/10 bg-white dark:bg-[#171d29] px-3 py-2 text-xs hover:border-rose-300/70 dark:hover:border-rose-500/40 transition-colors"
                      >
                        <div className="flex items-center gap-1.5 min-w-0">
                          <span className="truncate font-medium text-foreground privacy-mask">{item.value}</span>
                          {col.key === 'job' && (
                            <span
                              title={
                                item.type === 'job_content'
                                  ? '同时检查岗位标题、标签与说明正文（自动跳过“非/无/不”否定句）'
                                  : '只检查岗位标题与标签，不误伤正文背景描述'
                              }
                              className={`shrink-0 rounded px-1.5 py-0.2 text-[10px] font-medium ${
                                item.type === 'job_content'
                                  ? 'bg-rose-500/12 text-rose-700 dark:text-rose-300'
                                  : 'bg-slate-100 dark:bg-white/10 text-muted-foreground'
                              }`}
                            >
                              {item.type === 'job_content' ? '含正文' : '标题'}
                            </span>
                          )}
                        </div>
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
            ))}
          </div>
        )}
      </CardContent>
    </Card>
  )
}
