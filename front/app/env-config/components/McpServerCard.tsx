'use client'

import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  Check,
  ChevronDown,
  Copy,
  History,
  KeyRound,
  Loader2,
  Plug,
  RefreshCw,
  ShieldCheck,
  Trash2,
} from 'lucide-react'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Button } from '@/components/ui/button'
import { Switch } from '@/components/ui/switch'
import { InfoTip } from '@/components/ui/tooltip'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { API_BASE } from '@/lib/api'

type McpConfigView = {
  enabled: boolean
  allowWriteTools: boolean
  sanitizeNotesOutput: boolean
  hardSanitizeResume: boolean
  allowNonLoopbackInServerMode: boolean
  hasToken: boolean
  tokenPrefix: string | null
  tokenCreatedAt: string | null
  updatedAt: string | null
  endpointPath: string
  runMode: string
  serverMode: boolean
  activeSessionCount: number
  readOnlyToolCount: number
  readWriteToolCount: number
  promptCount: number
  plainToken?: string
}

type McpAuditEntry = {
  id: number
  timestamp: string
  sessionShortId: string
  method: string
  toolName: string | null
  riskLevel: string | null
  sanitized: boolean
  elapsedMs: number
  status: string
  argKeys: string[]
  errorHint: string | null
}

const DEFAULT_CONFIG: McpConfigView = {
  enabled: false,
  allowWriteTools: false,
  sanitizeNotesOutput: true,
  hardSanitizeResume: true,
  allowNonLoopbackInServerMode: false,
  hasToken: false,
  tokenPrefix: null,
  tokenCreatedAt: null,
  updatedAt: null,
  endpointPath: '/api/mcp',
  runMode: 'DEV',
  serverMode: false,
  activeSessionCount: 0,
  readOnlyToolCount: 6,
  readWriteToolCount: 9,
  promptCount: 4,
}

const TOOL_SUMMARY_L0 = [
  'zeqi_market_insights（市场薪资分位与技能热榜）',
  'zeqi_list_tracks（求职方向与权重配置）',
  'zeqi_list_jobs（分页筛选精简岗位摘要）',
  'zeqi_get_job_detail（单岗完整 JD / 打分 / 异动 / 情报）',
  'zeqi_get_resume（永久硬脱敏简历快照）',
  'zeqi_get_daily_status（漏斗 / 待回复 / 平台健康）',
]

const TOOL_SUMMARY_L1 = [
  'zeqi_explore_jobs（受控第 1 页只读探索，不可绕过风控）',
  'zeqi_save_job_intel（外部背调/情报回写并可选增量重评）',
  'zeqi_save_resume_advice（改写清单与开场白回写，不覆盖母版）',
]

function formatShortTime(raw: string | null): string {
  if (!raw) return '—'
  const date = new Date(raw)
  if (Number.isNaN(date.getTime())) return raw
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

export default function McpServerCard() {
  const { privacyMode } = usePrivacy()

  const [config, setConfig] = useState<McpConfigView>(DEFAULT_CONFIG)
  const [loading, setLoading] = useState(true)
  const [saving, setSaving] = useState(false)
  const [expanded, setExpanded] = useState(false)
  const [showSetupGuide, setShowSetupGuide] = useState(false)
  const [showAudit, setShowAudit] = useState(false)

  const [oneTimeToken, setOneTimeToken] = useState<string | null>(null)
  const [copiedKey, setCopiedKey] = useState<string | null>(null)
  const [feedback, setFeedback] = useState<{ success: boolean; text: string } | null>(null)

  const [confirmDisableNotesSanitize, setConfirmDisableNotesSanitize] = useState(false)
  const [riskAckChecked, setRiskAckChecked] = useState(false)
  const [confirmRotateOpen, setConfirmRotateOpen] = useState(false)

  const [auditEntries, setAuditEntries] = useState<McpAuditEntry[]>([])
  const [auditLoading, setAuditLoading] = useState(false)

  const endpointUrl = useMemo(() => `${API_BASE}${config.endpointPath || '/api/mcp'}`, [config.endpointPath])

  const clientJsonSnippet = useMemo(() => {
    const tokenValue = oneTimeToken || '<请替换为一次性生成的密钥>'
    return JSON.stringify(
      {
        mcpServers: {
          zeqi: {
            type: 'streamable-http',
            url: endpointUrl,
            headers: {
              Authorization: `Bearer ${tokenValue}`,
            },
          },
        },
      },
      null,
      2
    )
  }, [endpointUrl, oneTimeToken])

  const stdioBridgeCommand = useMemo(() => {
    const tokenValue = oneTimeToken || '<请替换为一次性生成的密钥>'
    return `npx -y mcp-remote ${endpointUrl} --header "Authorization: Bearer ${tokenValue}"`
  }, [endpointUrl, oneTimeToken])

  const loadConfig = useCallback(async () => {
    try {
      setLoading(true)
      const res = await fetch(`${API_BASE}/api/mcp/config`, { cache: 'no-store' })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      if (data?.success) {
        const next: McpConfigView = {
          ...DEFAULT_CONFIG,
          ...data,
        }
        setConfig(next)
        if (next.enabled) {
          setExpanded(true)
        }
      }
    } catch {
      setFeedback({ success: false, text: '读取本地 MCP 服务状态失败，请确认后端运行正常' })
    } finally {
      setLoading(false)
    }
  }, [])

  const loadAudit = useCallback(async () => {
    try {
      setAuditLoading(true)
      const res = await fetch(`${API_BASE}/api/mcp/config/audit?limit=50`, { cache: 'no-store' })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      setAuditEntries(Array.isArray(data?.entries) ? data.entries : [])
    } catch {
      setFeedback({ success: false, text: '读取调用审计日志失败' })
    } finally {
      setAuditLoading(false)
    }
  }, [])

  useEffect(() => {
    void loadConfig()
  }, [loadConfig])

  useEffect(() => {
    if (showAudit) {
      void loadAudit()
    }
  }, [showAudit, loadAudit])

  const copyText = async (key: string, text: string) => {
    if (privacyMode) {
      setFeedback({ success: false, text: '隐私模式下已暂停明文复制，按 Alt + P 退出隐私模式后再复制' })
      return
    }
    try {
      await navigator.clipboard.writeText(text)
      setCopiedKey(key)
      setTimeout(() => {
        setCopiedKey((prev) => (prev === key ? null : prev))
      }, 1800)
    } catch {
      setFeedback({ success: false, text: '浏览器剪贴板写入失败，请手动选中复制' })
    }
  }

  const updateConfig = async (payload: Record<string, unknown>, successText: string) => {
    try {
      setSaving(true)
      setFeedback(null)
      const res = await fetch(`${API_BASE}/api/mcp/config`, {
        method: 'PUT',
        headers: {
          'Content-Type': 'application/json',
          'X-ZeQi-Request': '1',
        },
        body: JSON.stringify(payload),
      })
      const data = await res.json()
      if (!res.ok || !data?.success) {
        setFeedback({ success: false, text: data?.message || '更新 MCP 配置失败' })
        return
      }
      setConfig({ ...DEFAULT_CONFIG, ...data })
      if (data.plainToken) {
        setOneTimeToken(String(data.plainToken))
        setShowSetupGuide(true)
      }
      setFeedback({ success: true, text: successText })
    } catch {
      setFeedback({ success: false, text: '保存 MCP 配置失败，请检查网络连接' })
    } finally {
      setSaving(false)
    }
  }

  const handleRotateToken = async () => {
    try {
      setSaving(true)
      setFeedback(null)
      const res = await fetch(`${API_BASE}/api/mcp/config/rotate-token`, {
        method: 'POST',
        headers: {
          'X-ZeQi-Request': '1',
        },
      })
      const data = await res.json()
      if (!res.ok || !data?.success) {
        setFeedback({ success: false, text: data?.message || '重置密钥失败' })
        return
      }
      setConfig({ ...DEFAULT_CONFIG, ...data })
      if (data.plainToken) {
        setOneTimeToken(String(data.plainToken))
        setShowSetupGuide(true)
      }
      setConfirmRotateOpen(false)
      setFeedback({ success: true, text: '已生成新密钥并自动失效旧连接，请及时复制保存（离开本页后不再明文显示）' })
    } catch {
      setFeedback({ success: false, text: '重置密钥失败，请重试' })
    } finally {
      setSaving(false)
    }
  }

  const handleClearAudit = async () => {
    try {
      setAuditLoading(true)
      const res = await fetch(`${API_BASE}/api/mcp/config/audit`, {
        method: 'DELETE',
        headers: { 'X-ZeQi-Request': '1' },
      })
      if (res.ok) {
        setAuditEntries([])
      }
    } finally {
      setAuditLoading(false)
    }
  }

  const handleToggleEnabled = (nextEnabled: boolean) => {
    if (nextEnabled) {
      setExpanded(true)
    }
    void updateConfig(
      { enabled: nextEnabled },
      nextEnabled
        ? '已开启本地 MCP 服务（默认仅本机回环访问）'
        : '已关闭本地 MCP 服务并断开现有会话'
    )
  }

  const handleToggleNotesSanitize = (nextSanitize: boolean) => {
    if (nextSanitize) {
      void updateConfig({ sanitizeNotesOutput: true }, '已恢复聊天预览与笔记强制脱敏')
      return
    }
    setRiskAckChecked(false)
    setConfirmDisableNotesSanitize(true)
  }

  return (
    <>
      <Card id="mcp-server-card" className="animate-in fade-in slide-in-from-bottom-5 duration-300">
        <CardHeader className="pb-3">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="min-w-0 flex-1 space-y-1">
              <CardTitle className="flex flex-wrap items-center gap-2 text-base">
                <Plug className="h-4 w-4 text-primary shrink-0" />
                <span>连接外部 AI 助手（MCP）</span>
                <span
                  className={`rounded-full px-2 py-0.5 text-xs font-medium ${
                    config.enabled
                      ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                      : 'bg-muted text-muted-foreground'
                  }`}
                >
                  {loading ? '读取中...' : config.enabled ? (config.allowWriteTools ? '已开启 · 9 工具含回写' : '已开启 · 6 工具只读') : '默认关闭'}
                </span>
                <InfoTip
                  maxWidth={380}
                  content="无需在择栖重复买 API Key。开启后，可用你已有的 Claude Desktop、Cherry Studio、Cursor 或 Antigravity 直连本机择栖，查行情、挑岗位，并把外部深度背调和简历改写建议写回择栖工作台。"
                />
              </CardTitle>
              <p className="text-xs text-muted-foreground leading-relaxed">
                让外部 AI 助手按「查 · 择 · 研」读取本地求职情报或回写分析建议；永久禁止自动投递、打招呼、读取账号 Cookie 与未脱敏原简历。
              </p>
            </div>
            <div className="flex items-center gap-2.5 shrink-0">
              <Switch
                checked={config.enabled}
                disabled={loading || saving}
                onCheckedChange={handleToggleEnabled}
                aria-label="开启本地 MCP 服务"
              />
              <Button
                type="button"
                variant="ghost"
                size="sm"
                onClick={() => setExpanded((v) => !v)}
                aria-expanded={expanded}
                className="gap-1 text-xs text-muted-foreground"
              >
                <span>{expanded ? '收起' : '展开配置'}</span>
                <ChevronDown className={`h-3.5 w-3.5 transition-transform ${expanded ? 'rotate-180' : ''}`} />
              </Button>
            </div>
          </div>
        </CardHeader>

        {expanded && (
          <CardContent className="space-y-4 pt-1">
            {feedback && (
              <div
                role="status"
                className={`rounded-lg border px-3 py-2 text-xs flex items-center justify-between gap-2 ${
                  feedback.success
                    ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
                    : 'border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-300'
                }`}
              >
                <span>{feedback.text}</span>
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

            {/* 1. 双档权限模式 */}
            <div className="space-y-2">
              <div className="text-xs font-semibold text-foreground">权限档位（实时生效）</div>
              <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
                <button
                  type="button"
                  disabled={saving}
                  onClick={() =>
                    void updateConfig(
                      { allowWriteTools: false },
                      '已切换为「仅本地只读」模式（仅开放 6 个只读工具）'
                    )
                  }
                  className={`rounded-xl border p-3 text-left transition-colors ${
                    !config.allowWriteTools
                      ? 'border-primary/50 bg-primary/[0.06]'
                      : 'border-border/70 bg-background/60 hover:bg-muted/40'
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <span className="text-xs font-semibold text-foreground">仅本地只读（推荐 · 6 工具）</span>
                    {!config.allowWriteTools && (
                      <span className="rounded-full bg-primary/15 px-2 py-0.5 text-[11px] font-medium text-primary">
                        当前
                      </span>
                    )}
                  </div>
                  <p className="mt-1 text-[11px] leading-relaxed text-muted-foreground">
                    0 浏览器唤醒、0 写库、0 风控消耗。支持查市场行情、求职方向、筛选岗位、看单岗详情与异动、读取脱敏简历和每日进展。
                  </p>
                </button>

                <button
                  type="button"
                  disabled={saving}
                  onClick={() =>
                    void updateConfig(
                      { allowWriteTools: true },
                      '已开启「控量探索与决策回写」（开放全部 9 个工具）'
                    )
                  }
                  className={`rounded-xl border p-3 text-left transition-colors ${
                    config.allowWriteTools
                      ? 'border-primary/50 bg-primary/[0.06]'
                      : 'border-border/70 bg-background/60 hover:bg-muted/40'
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <span className="text-xs font-semibold text-foreground">允许控量探索与决策回写（9 工具）</span>
                    {config.allowWriteTools && (
                      <span className="rounded-full bg-primary/15 px-2 py-0.5 text-[11px] font-medium text-primary">
                        当前
                      </span>
                    )}
                  </div>
                  <p className="mt-1 text-[11px] leading-relaxed text-muted-foreground">
                    额外开放受控第 1 页探索寻岗、把外部背调/薪资情报写回「一岗一档」并重评、把改写清单与开场白写回简历优化工作台（绝不改母版）。
                  </p>
                </button>
              </div>
              <p className="text-[11px] text-amber-700 dark:text-amber-300/90">
                硬红线保护：两档均永久禁止自动打招呼、批量投递、拉黑公司、读取 Cookie / API Key 及绕过平台风控限额。
              </p>
            </div>

            {/* 2. 隐私脱敏与网络守卫 */}
            <div className="rounded-xl border border-border/70 bg-muted/25 p-3 space-y-2.5">
              <div className="flex flex-wrap items-center gap-2 text-xs text-emerald-700 dark:text-emerald-300">
                <ShieldCheck className="h-4 w-4 shrink-0" />
                <span className="font-medium">原简历快照永久强制脱敏</span>
                <span className="text-[11px] text-muted-foreground">
                  （姓名、手机号、邮箱、证件号、住址与原件路径永远不会经 MCP 输出）
                </span>
              </div>

              <div className="flex flex-wrap items-center justify-between gap-3 pt-1 border-t border-border/50">
                <div className="space-y-0.5 min-w-0">
                  <div className="text-xs font-medium text-foreground">聊天预览与岗位笔记脱敏</div>
                  <div className="text-[11px] text-muted-foreground">
                    默认开启；仅在全部流量直连本机离线模型（如 Ollama / LM Studio）时可按需关闭。
                  </div>
                </div>
                <Switch
                  checked={config.sanitizeNotesOutput}
                  disabled={saving}
                  onCheckedChange={handleToggleNotesSanitize}
                  aria-label="聊天预览与岗位笔记脱敏开关"
                />
              </div>

              {config.serverMode && (
                <div className="flex flex-wrap items-center justify-between gap-3 pt-2 border-t border-border/50">
                  <div className="space-y-0.5 min-w-0">
                    <div className="text-xs font-medium text-foreground">允许局域网 / 反代访问 MCP（SERVER 模式）</div>
                    <div className="text-[11px] text-muted-foreground">
                      默认仅允许容器本机回环；开启后仍强制校验独立 Bearer 密钥与防爆破限流。
                    </div>
                  </div>
                  <Switch
                    checked={config.allowNonLoopbackInServerMode}
                    disabled={saving}
                    onCheckedChange={(checked) =>
                      void updateConfig(
                        { allowNonLoopbackInServerMode: checked },
                        checked ? '已允许 SERVER 模式下非回环来源凭密钥访问 MCP' : '已收紧为仅本机回环访问 MCP'
                      )
                    }
                    aria-label="允许非回环访问 MCP"
                  />
                </div>
              )}
            </div>

            {/* 3. 连接信息与独立密钥 */}
            <div className="rounded-xl border border-border/70 bg-background/70 p-3 space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
                  <KeyRound className="h-3.5 w-3.5 text-primary" />
                  <span>接入地址与独立访问密钥</span>
                </div>
                <div className="flex flex-wrap items-center gap-2">
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={saving}
                    onClick={() => {
                      if (config.hasToken) {
                        setConfirmRotateOpen(true)
                      } else {
                        void handleRotateToken()
                      }
                    }}
                    className="h-7 text-xs gap-1"
                  >
                    <RefreshCw className="h-3 w-3" />
                    <span>{config.hasToken ? '重新生成密钥' : '生成访问密钥'}</span>
                  </Button>
                </div>
              </div>

              <div className="grid grid-cols-1 gap-2 sm:grid-cols-2 text-xs">
                <div className="rounded-lg border border-border/60 bg-muted/30 px-3 py-2 flex items-center justify-between gap-2">
                  <div className="min-w-0">
                    <div className="text-[11px] text-muted-foreground">Streamable HTTP 端点</div>
                    <div className="font-mono text-xs truncate privacy-mask">{endpointUrl}</div>
                  </div>
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    onClick={() => void copyText('url', endpointUrl)}
                    className="h-7 px-2 shrink-0"
                    aria-label="复制端点地址"
                  >
                    {copiedKey === 'url' ? <Check className="h-3.5 w-3.5 text-emerald-600" /> : <Copy className="h-3.5 w-3.5" />}
                  </Button>
                </div>

                <div className="rounded-lg border border-border/60 bg-muted/30 px-3 py-2 flex items-center justify-between gap-2">
                  <div className="min-w-0">
                    <div className="text-[11px] text-muted-foreground">当前密钥状态（磁盘仅存 SHA-256 哈希）</div>
                    <div className="font-mono text-xs truncate privacy-mask-strong">
                      {config.hasToken ? `${config.tokenPrefix || 'zq_mcp_****'}（已签发）` : '尚未生成（开启服务时自动生成）'}
                    </div>
                  </div>
                </div>
              </div>

              {oneTimeToken && (
                <div className="rounded-lg border border-amber-500/35 bg-amber-500/[0.08] p-3 space-y-2">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span className="text-xs font-semibold text-amber-800 dark:text-amber-300">
                      一次性密钥（请立即复制，刷新或离开页面后不再明文展示）
                    </span>
                    <div className="flex items-center gap-1.5">
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        onClick={() => void copyText('token', oneTimeToken)}
                        className="h-7 text-xs gap-1"
                      >
                        {copiedKey === 'token' ? <Check className="h-3 w-3 text-emerald-600" /> : <Copy className="h-3 w-3" />}
                        <span>{copiedKey === 'token' ? '已复制' : '复制密钥'}</span>
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        onClick={() => setOneTimeToken(null)}
                        className="h-7 text-xs"
                      >
                        隐藏
                      </Button>
                    </div>
                  </div>
                  <div className="rounded-md bg-background/80 px-2.5 py-1.5 font-mono text-xs break-all select-all privacy-mask-strong">
                    {privacyMode ? '••••••••••••••••••••••••••••••••' : oneTimeToken}
                  </div>
                </div>
              )}

              {/* 接入配置片段折叠区 */}
              <div className="pt-1 border-t border-border/50">
                <button
                  type="button"
                  onClick={() => setShowSetupGuide((v) => !v)}
                  className="flex w-full items-center justify-between text-xs font-medium text-muted-foreground hover:text-foreground transition-colors"
                >
                  <span>客户端配置示例（Claude Desktop / Cherry Studio / Cursor / Antigravity）与工具清单</span>
                  <ChevronDown className={`h-3.5 w-3.5 transition-transform ${showSetupGuide ? 'rotate-180' : ''}`} />
                </button>

                {showSetupGuide && (
                  <div className="mt-3 space-y-3">
                    <div className="space-y-1.5">
                      <div className="flex items-center justify-between">
                        <span className="text-[11px] font-medium text-muted-foreground">通用 Streamable HTTP JSON 配置</span>
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          onClick={() => void copyText('json', clientJsonSnippet)}
                          className="h-6 px-2 text-[11px] gap-1"
                        >
                          {copiedKey === 'json' ? <Check className="h-3 w-3 text-emerald-600" /> : <Copy className="h-3 w-3" />}
                          <span>{copiedKey === 'json' ? '已复制' : '一键复制 JSON'}</span>
                        </Button>
                      </div>
                      <pre className="overflow-x-auto rounded-lg border border-border/60 bg-muted/40 p-2.5 font-mono text-[11px] leading-relaxed privacy-mask-strong">
                        {clientJsonSnippet}
                      </pre>
                    </div>

                    <div className="space-y-1">
                      <div className="flex items-center justify-between">
                        <span className="text-[11px] font-medium text-muted-foreground">
                          仅支持 stdio 的旧客户端桥接命令（mcp-remote）
                        </span>
                        <Button
                          type="button"
                          variant="ghost"
                          size="sm"
                          onClick={() => void copyText('stdio', stdioBridgeCommand)}
                          className="h-6 px-2 text-[11px] gap-1"
                        >
                          {copiedKey === 'stdio' ? <Check className="h-3 w-3 text-emerald-600" /> : <Copy className="h-3 w-3" />}
                          <span>复制</span>
                        </Button>
                      </div>
                      <pre className="overflow-x-auto rounded-lg border border-border/60 bg-muted/40 p-2 font-mono text-[11px] privacy-mask-strong">
                        {stdioBridgeCommand}
                      </pre>
                    </div>

                    <div className="grid grid-cols-1 gap-2 sm:grid-cols-2 text-[11px] text-muted-foreground">
                      <div className="rounded-lg border border-border/50 bg-muted/20 p-2.5 space-y-1">
                        <div className="font-semibold text-foreground">L0 纯本地只读（6 个）</div>
                        <ul className="space-y-0.5 list-disc pl-4">
                          {TOOL_SUMMARY_L0.map((item) => (
                            <li key={item}>{item}</li>
                          ))}
                        </ul>
                      </div>
                      <div className="rounded-lg border border-border/50 bg-muted/20 p-2.5 space-y-1">
                        <div className="font-semibold text-foreground">L1 控量探索与决策回写（3 个）</div>
                        <ul className="space-y-0.5 list-disc pl-4">
                          {TOOL_SUMMARY_L1.map((item) => (
                            <li key={item}>{item}</li>
                          ))}
                        </ul>
                      </div>
                    </div>
                  </div>
                )}
              </div>
            </div>

            {/* 4. 最近调用审计面板 */}
            <div className="rounded-xl border border-border/70 bg-background/70 p-3">
              <div className="flex items-center justify-between gap-2">
                <button
                  type="button"
                  onClick={() => setShowAudit((v) => !v)}
                  className="flex items-center gap-1.5 text-xs font-semibold text-foreground hover:text-primary transition-colors"
                >
                  <History className="h-3.5 w-3.5 text-primary" />
                  <span>最近外部 AI 调用记录（内存 200 条）</span>
                  <ChevronDown className={`h-3.5 w-3.5 transition-transform ${showAudit ? 'rotate-180' : ''}`} />
                </button>
                {showAudit && (
                  <div className="flex items-center gap-1.5">
                    <Button
                      type="button"
                      variant="ghost"
                      size="sm"
                      disabled={auditLoading}
                      onClick={() => void loadAudit()}
                      className="h-7 px-2 text-xs gap-1"
                    >
                      {auditLoading ? <Loader2 className="h-3 w-3 animate-spin" /> : <RefreshCw className="h-3 w-3" />}
                      <span>刷新</span>
                    </Button>
                    <Button
                      type="button"
                      variant="ghost"
                      size="sm"
                      disabled={auditLoading || auditEntries.length === 0}
                      onClick={() => void handleClearAudit()}
                      className="h-7 px-2 text-xs gap-1 text-muted-foreground"
                    >
                      <Trash2 className="h-3 w-3" />
                      <span>清空</span>
                    </Button>
                  </div>
                )}
              </div>

              {showAudit && (
                <div className="mt-3">
                  {auditEntries.length === 0 ? (
                    <div className="rounded-lg border border-dashed border-border/70 py-5 text-center text-xs text-muted-foreground">
                      暂无外部 MCP 调用记录
                    </div>
                  ) : (
                    <div className="max-h-60 overflow-y-auto divide-y divide-border/50 rounded-lg border border-border/60">
                      {auditEntries.map((entry) => (
                        <div key={entry.id} className="flex flex-wrap items-center justify-between gap-2 px-3 py-2 text-xs">
                          <div className="flex flex-wrap items-center gap-2 min-w-0">
                            <span className="font-mono text-[11px] text-muted-foreground shrink-0">
                              {formatShortTime(entry.timestamp)}
                            </span>
                            <span className="font-mono font-medium text-foreground">
                              {entry.toolName || entry.method}
                            </span>
                            {entry.riskLevel && (
                              <span
                                className={`rounded px-1.5 py-0.5 text-[10px] font-medium ${
                                  entry.riskLevel === 'L0_READ_ONLY'
                                    ? 'bg-sky-500/12 text-sky-700 dark:text-sky-300'
                                    : 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                                }`}
                              >
                                {entry.riskLevel === 'L0_READ_ONLY' ? 'L0 只读' : 'L1 控量/回写'}
                              </span>
                            )}
                            {entry.argKeys.length > 0 && (
                              <span className="text-[11px] text-muted-foreground truncate privacy-mask">
                                参数: {entry.argKeys.join(', ')}
                              </span>
                            )}
                          </div>
                          <div className="flex items-center gap-2 shrink-0 text-[11px]">
                            <span className="text-muted-foreground">{entry.elapsedMs}ms</span>
                            <span
                              className={`rounded-full px-2 py-0.5 font-medium ${
                                entry.status === 'OK'
                                  ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                                  : entry.status === 'DENIED'
                                  ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                                  : 'bg-rose-500/15 text-rose-700 dark:text-rose-300'
                              }`}
                            >
                              {entry.status}
                            </span>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}
            </div>
          </CardContent>
        )}
      </Card>

      {/* 二次风险确认：关闭非简历笔记/聊天预览脱敏 */}
      <ConfirmDialog
        open={confirmDisableNotesSanitize}
        onClose={() => setConfirmDisableNotesSanitize(false)}
        onConfirm={async () => {
          setConfirmDisableNotesSanitize(false)
          await updateConfig(
            { sanitizeNotesOutput: false, confirmLocalOnlyRisk: true },
            '已为本机离线模型关闭聊天预览与笔记脱敏（原简历仍永久强制脱敏）'
          )
        }}
        tone="warning"
        title="确认关闭聊天预览与岗位笔记脱敏？"
        description="关闭后，外部 AI 客户端通过 MCP 读取到的 HR 沟通预览、岗位一手情报和个人备注将不再自动遮蔽其中的电话或联系方式。如果连接的是云端大模型（如 Claude / OpenAI / Gemini），强烈建议保持开启。"
        note="注：原简历快照（zeqi_get_resume）永久硬性强制脱敏，不受此开关影响。"
        confirmLabel="确认关闭笔记脱敏"
        cancelLabel="保持开启（推荐）"
        defaultFocus="cancel"
        confirmDisabled={!riskAckChecked || saving}
      >
        <label className="mt-2 flex items-start gap-2 rounded-lg border border-amber-500/25 bg-amber-500/[0.06] p-2.5 text-xs text-foreground cursor-pointer select-none">
          <input
            type="checkbox"
            checked={riskAckChecked}
            onChange={(e) => setRiskAckChecked(e.target.checked)}
            className="mt-0.5 rounded border-border"
          />
          <span>我确认仅连接本机离线大模型（如 Ollama / LM Studio），知晓关闭笔记脱敏的风险</span>
        </label>
      </ConfirmDialog>

      {/* 二次确认：重新生成密钥 */}
      <ConfirmDialog
        open={confirmRotateOpen}
        onClose={() => setConfirmRotateOpen(false)}
        onConfirm={handleRotateToken}
        tone="warning"
        title="重新生成 MCP 访问密钥？"
        description="生成新密钥后，旧密钥及现有外部 AI 客户端连接将立即失效，需要在 Claude / Cherry Studio / Cursor 等工具里更新为新密钥。"
        confirmLabel="确认重新生成"
        cancelLabel="取消"
        loading={saving}
        defaultFocus="cancel"
      />
    </>
  )
}
