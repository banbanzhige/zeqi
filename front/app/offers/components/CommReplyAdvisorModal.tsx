'use client'

import { useEffect, useRef, useState } from 'react'
import {
  AlertTriangle,
  Check,
  Copy,
  ExternalLink,
  Loader2,
  MessageSquare,
  Save,
  ShieldAlert,
  Sparkles,
  UserCheck,
  X,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { API_BASE } from '@/lib/api'
import { openInControlledBrowser } from '@/lib/controlled-browser'
import type { PlatformId } from '@/lib/platforms'

export interface CommReplySnapshotRef {
  id: number
  platform: PlatformId
  platformLabel: string
  companyName?: string | null
  jobName?: string | null
  salaryText?: string | null
  hrName?: string | null
  hrTitle?: string | null
  commStatus: string
  commStatusLabel: string
  lastMessagePreview?: string | null
  cardType?: string | null
  cardTypeLabel?: string | null
  followupState?: string | null
  followupStateLabel?: string | null
  manualFollowupLocked?: boolean
  chatUrl?: string | null
  externalUrl?: string | null
}

interface CommReplyRiskItem {
  code: string
  label: string
  advice: string
}

interface CommReplyTemplate {
  code: string
  title: string
  description: string
  draftText: string
  strategyNotes: string
}

interface CommReplyDraft {
  id?: number | null
  snapshotId: number
  contextPaste?: string | null
  draftText: string
  strategyNotes?: string | null
  riskTags: string[]
  riskItems: CommReplyRiskItem[]
  risky: boolean
  modelUsed?: string | null
  updatedAt?: string | null
}

interface CommReplyAdvisorModalProps {
  snapshot: CommReplySnapshotRef | null
  onClose: () => void
  onFollowupUpdated?: (snapshotId: number, nextState: string, nextLabel: string, locked: boolean) => void
}

export default function CommReplyAdvisorModal({ snapshot, ...props }: CommReplyAdvisorModalProps) {
  const pendingWrites = useRef(new Map<number, Promise<void>>())
  return snapshot ? (
    <CommReplyAdvisorEditor key={snapshot.id} snapshot={snapshot} pendingWrites={pendingWrites.current} {...props} />
  ) : null
}

function CommReplyAdvisorEditor({
  snapshot,
  onClose,
  onFollowupUpdated,
  pendingWrites,
}: Omit<CommReplyAdvisorModalProps, 'snapshot'> & {
  snapshot: CommReplySnapshotRef
  pendingWrites: Map<number, Promise<void>>
}) {
  const [loading, setLoading] = useState(true)
  const [writing, setWriting] = useState<'generate' | 'save' | null>(null)
  const generating = writing === 'generate'
  const saving = writing === 'save'
  const draftControlsDisabled = loading || writing !== null
  const reqSeqRef = useRef(0)
  const [updatingState, setUpdatingState] = useState(false)
  const [copied, setCopied] = useState(false)
  const [aiConfigured, setAiConfigured] = useState(false)
  const [templates, setTemplates] = useState<CommReplyTemplate[]>([])
  const [contextPaste, setContextPaste] = useState('')
  const [userGoal, setUserGoal] = useState('')
  const [draftText, setDraftText] = useState('')
  const [strategyNotes, setStrategyNotes] = useState('')
  const [riskItems, setRiskItems] = useState<CommReplyRiskItem[]>([])
  const [isRisky, setIsRisky] = useState(false)
  const [modelUsed, setModelUsed] = useState<string | null>(null)
  const [notice, setNotice] = useState<{ ok: boolean; text: string } | null>(null)
  const [followupState, setFollowupState] = useState(snapshot.followupState || 'NONE')

  const snapshotId = snapshot.id
  useEffect(() => {
    const request = ++reqSeqRef.current
    const controller = new AbortController()
    const load = async () => {
      try {
        // Reopening the same conversation waits for its previous write before reading the draft.
        await pendingWrites.get(snapshotId)
        if (request !== reqSeqRef.current) return
        const res = await fetch(`${API_BASE}/api/scoring/offers/comm/snapshots/${snapshotId}/reply-draft`, {
          cache: 'no-store',
          signal: controller.signal,
        })
        const data = await res.json().catch(() => ({}))
        if (request !== reqSeqRef.current) return
        if (!res.ok || !data.success) throw new Error('读取历史草稿失败')
        setAiConfigured(Boolean(data.aiConfigured))
        setTemplates(Array.isArray(data.templates) ? data.templates : [])
        const draft = data.draft as CommReplyDraft | null
        setContextPaste(draft?.contextPaste || '')
        setDraftText(draft?.draftText || '')
        setStrategyNotes(draft?.strategyNotes || '')
        setRiskItems(Array.isArray(draft?.riskItems) ? draft.riskItems : [])
        setIsRisky(Boolean(draft?.risky))
        setModelUsed(draft?.modelUsed || null)
      } catch {
        if (request === reqSeqRef.current) setNotice({ ok: false, text: '读取历史草稿失败，可直接编写草稿' })
      } finally {
        if (request === reqSeqRef.current) setLoading(false)
      }
    }
    void load()
    return () => {
      reqSeqRef.current++
      controller.abort()
    }
  }, [snapshotId, pendingWrites])

  const applyDraftPayload = (draft: CommReplyDraft | null, fallbackMsg?: string) => {
    if (!draft) return
    setDraftText(draft.draftText || '')
    setStrategyNotes(draft.strategyNotes || '')
    setRiskItems(Array.isArray(draft.riskItems) ? draft.riskItems : [])
    setIsRisky(Boolean(draft.risky))
    setModelUsed(draft.modelUsed || null)
    if (fallbackMsg) setNotice({ ok: true, text: fallbackMsg })
  }

  const writeDraft = (operation: 'generate' | 'save', body: object) => {
    if (draftControlsDisabled || pendingWrites.has(snapshotId)) return
    setWriting(operation)
    setNotice(null)
    const request = ++reqSeqRef.current
    const generate = operation === 'generate'
    const errorText = generate ? '生成回复草稿失败' : '保存草稿失败'
    const write = async () => {
      try {
        const res = await fetch(
          `${API_BASE}/api/scoring/offers/comm/snapshots/${snapshotId}/reply-draft${generate ? '/generate' : ''}`,
          {
            method: generate ? 'POST' : 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ contextPaste: contextPaste.trim() || null, ...body }),
          }
        )
        const data = await res.json().catch(() => ({}))
        if (request !== reqSeqRef.current) return
        if (res.ok && data.success && data.draft?.snapshotId === snapshotId) {
          applyDraftPayload(data.draft, data.message || (generate ? '已生成回复草稿' : '草稿已保存到本地'))
        } else {
          setNotice({ ok: false, text: data.message || errorText })
        }
      } catch {
        if (request === reqSeqRef.current) setNotice({ ok: false, text: `${errorText}，请检查后端连接` })
      } finally {
        if (request === reqSeqRef.current) setWriting(null)
        pendingWrites.delete(snapshotId)
      }
    }
    pendingWrites.set(snapshotId, write())
  }

  const handleGenerate = (options: { useAi: boolean; templateCode?: string }) =>
    writeDraft('generate', {
      userGoal: userGoal.trim() || null,
      useAi: options.useAi,
      templateCode: options.templateCode || null,
    })

  const handleSave = () => {
    if (!draftText.trim()) return
    writeDraft('save', {
      draftText: draftText.trim(),
      strategyNotes: strategyNotes.trim() || null,
    })
  }

  const handleCopy = async () => {
    if (draftControlsDisabled || !draftText.trim()) return
    try {
      await navigator.clipboard.writeText(draftText.trim())
      setCopied(true)
      setNotice({ ok: true, text: '已复制回复话术，可在手机 APP 或择栖专用窗口原聊天页粘贴确认后发送' })
      window.setTimeout(() => setCopied(false), 1800)
    } catch {
      setNotice({ ok: false, text: '剪贴板复制失败，请手动全选复制' })
    }
  }

  const handleOpenChat = async () => {
    const targetUrl = snapshot.chatUrl || snapshot.externalUrl
    if (!targetUrl) return
    await openInControlledBrowser(targetUrl, snapshot.platform)
  }

  const handleSetFollowup = async (nextState: string) => {
    if (updatingState) return
    setUpdatingState(true)
    try {
      const res = await fetch(
        `${API_BASE}/api/scoring/offers/comm/snapshots/${snapshot.id}/followup-state`,
        {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ followupState: nextState }),
        }
      )
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success && data.snapshot) {
        setFollowupState(data.snapshot.followupState || nextState)
        setNotice({ ok: true, text: data.message || '跟进标记已更新' })
        onFollowupUpdated?.(
          snapshot.id,
          data.snapshot.followupState || nextState,
          data.snapshot.followupStateLabel || '',
          Boolean(data.snapshot.manualFollowupLocked)
        )
      } else {
        setNotice({ ok: false, text: data.message || '更新跟进标记失败' })
      }
    } catch {
      setNotice({ ok: false, text: '更新跟进标记失败' })
    } finally {
      setUpdatingState(false)
    }
  }

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-4 backdrop-blur-[2px]"
      onClick={onClose}
    >
      <div
        onClick={(e) => e.stopPropagation()}
        className="flex max-h-[90vh] w-full max-w-2xl flex-col overflow-hidden rounded-2xl border border-border bg-card shadow-2xl"
      >
        {/* 头部 */}
        <div className="flex items-start justify-between gap-3 border-b border-border/70 px-5 py-4">
          <div className="min-w-0 space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <MessageSquare className="h-4 w-4 text-primary shrink-0" />
              <h3 className="text-sm font-semibold text-foreground">AI 沟通回复参谋</h3>
              <span className="rounded-full bg-muted px-2 py-0.5 text-[10.5px] font-medium text-muted-foreground">
                只生成草稿 · 严禁代发消息
              </span>
              {snapshot.cardType && snapshot.cardType !== 'NONE' && snapshot.cardTypeLabel && (
                <span className="rounded-full bg-amber-500/15 px-2 py-0.5 text-[10.5px] font-semibold text-amber-700 dark:text-amber-300">
                  {snapshot.cardTypeLabel}
                </span>
              )}
            </div>
            <div className="text-xs text-muted-foreground truncate privacy-mask">
              [{snapshot.platformLabel}] {snapshot.companyName || '未知公司'} · {snapshot.jobName || '沟通职位'}
              {snapshot.hrName ? ` · ${snapshot.hrName}` : ''}
            </div>
          </div>
          <button
            type="button"
            onClick={onClose}
            className="rounded-lg p-1 text-muted-foreground hover:bg-muted hover:text-foreground"
            aria-label="关闭回复参谋"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* 主体 */}
        <div className="flex-1 overflow-y-auto px-5 py-4 space-y-4">
          {snapshot.lastMessagePreview && (
            <div className="rounded-xl border border-border/70 bg-muted/35 px-3.5 py-2.5 text-xs">
              <div className="text-[11px] font-medium text-muted-foreground mb-1">最新列表摘要（只读读取，未点进聊天窗）</div>
              <div className="text-foreground/90 leading-relaxed privacy-mask-strong">
                「{snapshot.lastMessagePreview}」
              </div>
            </div>
          )}

          {/* 5 类敏感红牌警示 */}
          {isRisky && riskItems.length > 0 && (
            <div className="rounded-xl border border-rose-500/35 bg-rose-500/[0.07] px-3.5 py-3 space-y-1.5">
              <div className="flex items-center gap-1.5 text-xs font-semibold text-rose-700 dark:text-rose-300">
                <ShieldAlert className="h-4 w-4 shrink-0" />
                敏感话题红牌拦截 · 需本人拍板后再发送
              </div>
              <div className="space-y-1 text-[11.5px] text-rose-800/90 dark:text-rose-200/90">
                {riskItems.map((item) => (
                  <div key={item.code} className="leading-relaxed">
                    <span className="font-semibold">[{item.label}]</span> {item.advice}
                  </div>
                ))}
              </div>
            </div>
          )}

          {/* 可选聊天上下文粘贴 + 意图 */}
          <div className="space-y-2">
            <label className="block text-xs font-medium text-foreground">
              粘贴近期聊天记录（可选，仅存本机，调用 AI 前自动本地脱敏手机号/微信/邮箱）
            </label>
            <Textarea
              rows={3}
              value={contextPaste}
              disabled={draftControlsDisabled}
              onChange={(e) => setContextPaste(e.target.value)}
              placeholder="可从平台复制 2~5 轮关键对话粘贴到这里，帮参谋更准确拿捏语境..."
              className="text-xs resize-none privacy-mask-strong"
            />
            <Input
              value={userGoal}
              disabled={draftControlsDisabled}
              onChange={(e) => setUserGoal(e.target.value)}
              placeholder="可选：补充你的回复意图（例如：想先确认是否双休与业务方向 / 礼貌询问面试安排）"
              className="h-8 text-xs privacy-mask-strong"
            />
          </div>

          {/* 0-Key 内置模板 + AI 生成触发条 */}
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-1.5">
              {templates.map((tpl) => (
                <button
                  key={tpl.code}
                  type="button"
                  disabled={draftControlsDisabled}
                  onClick={() => void handleGenerate({ useAi: false, templateCode: tpl.code })}
                  title={tpl.description}
                  className="rounded-full border border-border/80 bg-background px-2.5 py-1 text-[11px] font-medium text-foreground/85 hover:border-primary/45 hover:bg-primary/8 hover:text-primary transition-colors disabled:opacity-50"
                >
                  0-Key · {tpl.title}
                </button>
              ))}
            </div>

            <Button
              type="button"
              size="sm"
              disabled={draftControlsDisabled}
              onClick={() => void handleGenerate({ useAi: true })}
              className="h-8 rounded-full px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
            >
              {generating ? (
                <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
              ) : (
                <Sparkles className="mr-1.5 h-3.5 w-3.5" />
              )}
              {aiConfigured ? 'AI 起草脱敏回复' : '0-Key 智能套用模板'}
            </Button>
          </div>

          {/* 草稿编辑框 */}
          <div className="space-y-1.5">
            <div className="flex items-center justify-between">
              <label className="text-xs font-medium text-foreground">回复草稿（可自由修改后复制）</label>
              {modelUsed && (
                <span className="text-[10.5px] text-muted-foreground">由 {modelUsed} 起草</span>
              )}
            </div>
            <Textarea
              rows={5}
              value={draftText}
              disabled={draftControlsDisabled}
              onChange={(e) => setDraftText(e.target.value)}
              placeholder={loading ? '正在加载草稿...' : '点击上方「0-Key 模板」或「AI 起草脱敏回复」生成草稿，也可直接手写保存'}
              className="text-xs leading-relaxed privacy-mask"
            />
          </div>

          {strategyNotes && (
            <div className="rounded-xl border border-amber-500/25 bg-amber-500/[0.06] px-3.5 py-2.5 text-[11.5px] text-foreground/85 leading-relaxed whitespace-pre-line">
              <div className="flex items-center gap-1 font-semibold text-amber-700 dark:text-amber-300 mb-1">
                <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
                沟通策略与核对要点
              </div>
              <div className="privacy-mask-strong">{strategyNotes}</div>
            </div>
          )}

          {notice && (
            <div
              className={`rounded-lg px-3 py-2 text-xs ${
                notice.ok
                  ? 'bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                  : 'bg-rose-500/10 text-rose-700 dark:text-rose-300'
              }`}
            >
              {notice.text}
            </div>
          )}
        </div>

        {/* 底部动作条 */}
        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border/70 bg-muted/20 px-5 py-3">
          <div className="flex flex-wrap items-center gap-1.5">
            <Button
              type="button"
              size="sm"
              variant={followupState === 'NEEDS_HUMAN' ? 'default' : 'outline'}
              disabled={updatingState}
              onClick={() => void handleSetFollowup('NEEDS_HUMAN')}
              className="h-8 text-xs"
            >
              <UserCheck className="mr-1 h-3.5 w-3.5" />
              需本人处理
            </Button>
            <Button
              type="button"
              size="sm"
              variant={followupState === 'DONE' ? 'default' : 'outline'}
              disabled={updatingState}
              onClick={() => void handleSetFollowup('DONE')}
              className="h-8 text-xs"
            >
              <Check className="mr-1 h-3.5 w-3.5" />
              标为已收尾
            </Button>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={draftControlsDisabled || !draftText.trim()}
              onClick={() => void handleSave()}
              className="h-8 text-xs"
            >
              {saving ? <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" /> : <Save className="mr-1 h-3.5 w-3.5" />}
              保存草稿
            </Button>
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={draftControlsDisabled || !draftText.trim()}
              onClick={() => void handleCopy()}
              className="h-8 text-xs"
            >
              {copied ? <Check className="mr-1 h-3.5 w-3.5 text-emerald-600" /> : <Copy className="mr-1 h-3.5 w-3.5" />}
              {copied ? '已复制' : '一键复制话术'}
            </Button>
            {(() => {
              const targetUrl = (snapshot.chatUrl || snapshot.externalUrl || '').trim()
              const isBossListFallback =
                snapshot.platform === 'boss' &&
                /^https?:\/\/(?:www\.)?zhipin\.com\/web\/geek\/chat\/?$/i.test(targetUrl)
              return (
                <Button
                  type="button"
                  size="sm"
                  onClick={() => void handleOpenChat()}
                  title={
                    isBossListFallback
                      ? '该历史记录暂缺招聘者直达编号，将在择栖专用窗口打开 Boss 聊天列表'
                      : '在择栖专用窗口打开原聊天页（保持登录态不顶号，日常沟通也推荐手机 APP）'
                  }
                  className="h-8 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                >
                  <ExternalLink className="mr-1 h-3.5 w-3.5" />
                  {isBossListFallback ? '在择栖专用窗口打开聊天列表' : '在择栖专用窗口打开原聊天页'}
                </Button>
              )
            })()}
          </div>
        </div>
      </div>
    </div>
  )
}
