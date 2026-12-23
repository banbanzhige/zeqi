'use client'

import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useId,
  useMemo,
  useRef,
  useState,
} from 'react'
import { createPortal } from 'react-dom'
import {
  CheckCircle2,
  ChevronDown,
  ExternalLink,
  Loader2,
  X,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Switch } from '@/components/ui/switch'
import BrandLogo from '@/app/components/BrandLogo'
import { API_BASE } from '@/lib/api'
import { BRAND } from '@/lib/brand'
import {
  DISCLAIMER_SECTIONS,
  DISCLAIMER_STORAGE_KEY,
  DISCLAIMER_VERSION,
} from '@/lib/disclaimer'
import {
  type PresenceUserMode,
  buildPresenceSchemaExampleJson,
  describePresencePayload,
  fetchPresenceStatus,
  updatePresenceMode,
} from '@/lib/presence'

type DisclaimerContextValue = {
  /** 是否已完成当前版本免责声明确认 */
  accepted: boolean
  /** 首次启动确认闸门是否处于阻断/加载态（用于延后其他页面引导避免叠弹窗） */
  gateActive: boolean
  /** 最近一次确认时间（ISO 字符串） */
  acceptedAt: string | null
  /** 当前要求确认的声明版本号 */
  requiredVersion: string
  /** 随时以只读回看模式打开使用须知与免责声明弹窗 */
  openReview: () => void
}

const DEFAULT_CONTEXT: DisclaimerContextValue = {
  accepted: true,
  gateActive: false,
  acceptedAt: null,
  requiredVersion: DISCLAIMER_VERSION,
  openReview: () => {},
}

const DisclaimerContext = createContext<DisclaimerContextValue>(DEFAULT_CONTEXT)

export function useDisclaimer() {
  return useContext(DisclaimerContext)
}

function readCachedAcceptedVersion(): string | null {
  if (typeof window === 'undefined') return null
  try {
    return window.localStorage.getItem(DISCLAIMER_STORAGE_KEY)
  } catch {
    return null
  }
}

function writeCachedAcceptedVersion(version: string | null) {
  if (typeof window === 'undefined') return
  try {
    if (version) {
      window.localStorage.setItem(DISCLAIMER_STORAGE_KEY, version)
    } else {
      window.localStorage.removeItem(DISCLAIMER_STORAGE_KEY)
    }
  } catch {
    // 忽略无痕模式 storage 异常
  }
}

function formatAcceptedAt(iso?: string | null): string | null {
  if (!iso) return null
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

export function DisclaimerProvider({ children }: { children: React.ReactNode }) {
  const [status, setStatus] = useState<'checking' | 'pending' | 'accepted'>('checking')
  const [requiredVersion, setRequiredVersion] = useState<string>(DISCLAIMER_VERSION)
  const [acceptedAt, setAcceptedAt] = useState<string | null>(null)
  const [reviewOpen, setReviewOpen] = useState(false)

  const syncFromBackend = useCallback(async () => {
    const cached = readCachedAcceptedVersion()
    if (cached === DISCLAIMER_VERSION) {
      setStatus((prev) => (prev === 'checking' ? 'accepted' : prev))
    }
    try {
      const res = await fetch(`${API_BASE}/api/config/disclaimer`, { cache: 'no-store' })
      const data = await res.json().catch(() => null)
      if (res.ok && data?.success && data.data) {
        const reqVer =
          typeof data.data.requiredVersion === 'string' && data.data.requiredVersion.trim()
            ? data.data.requiredVersion.trim()
            : DISCLAIMER_VERSION
        setRequiredVersion(reqVer)
        if (data.data.accepted === true) {
          setStatus('accepted')
          setAcceptedAt(typeof data.data.acceptedAt === 'string' ? data.data.acceptedAt : null)
          writeCachedAcceptedVersion(reqVer)
        } else {
          // 以本地数据库状态为准：全新便携包或版本升级时清除旧缓存并弹出确认
          writeCachedAcceptedVersion(null)
          setAcceptedAt(null)
          setStatus('pending')
        }
        return
      }
    } catch {
      // 后端短暂未就绪时回退本地缓存判断
    }
    if (cached === DISCLAIMER_VERSION) {
      setStatus('accepted')
    } else {
      setStatus('pending')
    }
  }, [])

  useEffect(() => {
    void syncFromBackend()
  }, [syncFromBackend])

  const openReview = useCallback(() => {
    setReviewOpen(true)
  }, [])

  const handleAccepted = useCallback((version: string, timestamp: string | null) => {
    writeCachedAcceptedVersion(version)
    setRequiredVersion(version)
    setAcceptedAt(timestamp)
    setStatus('accepted')
    setReviewOpen(false)
  }, [])

  const contextValue = useMemo<DisclaimerContextValue>(
    () => ({
      accepted: status === 'accepted',
      gateActive: status !== 'accepted',
      acceptedAt,
      requiredVersion,
      openReview,
    }),
    [status, acceptedAt, requiredVersion, openReview]
  )

  const isGateMode = status === 'pending'
  const modalOpen = isGateMode || reviewOpen

  return (
    <DisclaimerContext.Provider value={contextValue}>
      {children}
      {modalOpen && (
        <DisclaimerModal
          mode={isGateMode ? 'gate' : 'review'}
          requiredVersion={requiredVersion}
          acceptedAt={acceptedAt}
          onAccepted={handleAccepted}
          onCloseReview={() => setReviewOpen(false)}
          onReloadStatus={syncFromBackend}
        />
      )}
    </DisclaimerContext.Provider>
  )
}

function DisclaimerModal({
  mode,
  requiredVersion,
  acceptedAt,
  onAccepted,
  onCloseReview,
  onReloadStatus,
}: {
  mode: 'gate' | 'review'
  requiredVersion: string
  acceptedAt: string | null
  onAccepted: (version: string, timestamp: string | null) => void
  onCloseReview: () => void
  onReloadStatus: () => Promise<void>
}) {
  const titleId = useId()
  const descId = useId()
  const dialogRef = useRef<HTMLDivElement | null>(null)
  const [checked, setChecked] = useState(false)
  const [showFullTerms, setShowFullTerms] = useState(false)
  // 在线状态首次引导默认关闭，用户主动打开开关后确认才开启
  const [presenceEnabled, setPresenceEnabled] = useState(false)
  const [showPresenceJson, setShowPresenceJson] = useState(false)
  const [presencePreviewJson, setPresencePreviewJson] = useState<string | null>(null)
  const [presenceEndpointHost, setPresenceEndpointHost] = useState<string>('')
  const [submitting, setSubmitting] = useState(false)
  const [declinedNotice, setDeclinedNotice] = useState(false)
  const [errorMsg, setErrorMsg] = useState<string | null>(null)

  const isGate = mode === 'gate'
  const formattedAcceptedAt = formatAcceptedAt(acceptedAt)

  useEffect(() => {
    if (!isGate) return
    let active = true
    void fetchPresenceStatus().then((snap) => {
      if (!active || !snap) return
      if (snap.previewPayloadJson) setPresencePreviewJson(snap.previewPayloadJson)
      if (snap.endpointHost) setPresenceEndpointHost(snap.endpointHost)
      // 已明确开启过的用户重走引导（如声明版本更新）时保持开启；UNSET/OFFLINE 保持默认关闭
      if (snap.mode === 'ONLINE') setPresenceEnabled(true)
    })
    return () => {
      active = false
    }
  }, [isGate])

  useEffect(() => {
    const prevOverflow = document.body.style.overflow
    const prevFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
    document.body.style.overflow = 'hidden'

    const focusTimer = window.setTimeout(() => {
      dialogRef.current?.focus()
    }, 20)

    const onKeyDown = (e: KeyboardEvent) => {
      // 若桌面端系统关闭确认框已浮于本弹层之上，交由其自行处理键盘事件
      if (document.getElementById('zeqi-close-dialog-title')) {
        return
      }
      if (e.key === 'Escape') {
        e.preventDefault()
        e.stopImmediatePropagation()
        if (!isGate && !submitting) {
          onCloseReview()
        }
        return
      }
      if (e.key === 'Tab' && dialogRef.current) {
        const focusables = Array.from(
          dialogRef.current.querySelectorAll<HTMLElement>(
            'a[href], button:not([disabled]), input:not([disabled]), [tabindex]:not([tabindex="-1"])'
          )
        )
        if (focusables.length === 0) {
          e.preventDefault()
          return
        }
        const first = focusables[0]
        const last = focusables[focusables.length - 1]
        if (e.shiftKey && (document.activeElement === first || document.activeElement === dialogRef.current)) {
          e.preventDefault()
          last.focus()
        } else if (!e.shiftKey && document.activeElement === last) {
          e.preventDefault()
          first.focus()
        }
      }
    }

    window.addEventListener('keydown', onKeyDown, true)
    return () => {
      window.clearTimeout(focusTimer)
      document.body.style.overflow = prevOverflow
      window.removeEventListener('keydown', onKeyDown, true)
      prevFocus?.focus()
    }
  }, [isGate, submitting, onCloseReview])

  const handleConfirm = async () => {
    if (!checked || submitting) return
    setSubmitting(true)
    setErrorMsg(null)
    setDeclinedNotice(false)
    try {
      const res = await fetch(`${API_BASE}/api/config/disclaimer/accept`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ version: requiredVersion }),
      })
      const data = await res.json().catch(() => null)
      if (res.ok && data?.success) {
        const savedVer =
          typeof data?.data?.acceptedVersion === 'string' && data.data.acceptedVersion.trim()
            ? data.data.acceptedVersion.trim()
            : requiredVersion
        const savedAt = typeof data?.data?.acceptedAt === 'string' ? data.data.acceptedAt : null
        const targetPresenceMode: PresenceUserMode = presenceEnabled ? 'ONLINE' : 'OFFLINE'
        try {
          await updatePresenceMode(targetPresenceMode)
        } catch {
          // 在线状态保存偶发失败不阻断用户进入工作台
        }
        onAccepted(savedVer, savedAt)
        return
      }
      if (res.status === 400) {
        setErrorMsg(data?.message || '声明版本已更新，请重新确认')
        void onReloadStatus()
        return
      }
      setErrorMsg(data?.message || '保存确认状态失败，请稍后重试')
    } catch {
      setErrorMsg('暂未连接到本地服务，请等待后端就绪后重试')
    } finally {
      setSubmitting(false)
    }
  }

  if (typeof document === 'undefined') return null

  return createPortal(
    <div
      className="fixed inset-0 z-[10060] flex items-center justify-center bg-slate-950/50 dark:bg-black/70 backdrop-blur-[3px] p-4 animate-in fade-in duration-150"
      onMouseDown={(e) => {
        if (!isGate && !submitting && e.target === e.currentTarget) {
          onCloseReview()
        }
      }}
    >
      <div
        ref={dialogRef}
        tabIndex={-1}
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        aria-describedby={descId}
        onClick={(e) => e.stopPropagation()}
        className="celadon-corners relative flex max-h-[88vh] w-full max-w-[528px] flex-col overflow-hidden rounded-2xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#141a26] text-foreground shadow-[0_24px_60px_rgba(15,23,42,0.24)] dark:shadow-[0_28px_68px_rgba(0,0,0,0.65)] outline-none animate-in zoom-in-95 duration-150"
      >
        {/* 1. 极简品牌头（留白克制，无沉重底色） */}
        <div className="flex shrink-0 items-start justify-between gap-3 px-6 pt-5 pb-4">
          <div className="flex items-center gap-3 min-w-0">
            <BrandLogo size={34} className="shrink-0" />
            <div className="min-w-0">
              <div className="flex flex-wrap items-center gap-2">
                <h2
                  id={titleId}
                  className="celadon-serif text-[16px] font-bold tracking-wide text-slate-900 dark:text-white"
                >
                  {isGate ? '开始使用择栖前' : '使用须知与免责声明'}
                </h2>
                <span className="rounded-full bg-primary/10 px-2 py-0.5 font-mono text-[10.5px] font-medium text-primary">
                  {requiredVersion}
                </span>
                {!isGate && (
                  <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/12 px-2 py-0.5 text-[10.5px] font-medium text-emerald-700 dark:text-emerald-300">
                    <CheckCircle2 className="h-3 w-3" />
                    已确认{formattedAcceptedAt ? ` · ${formattedAcceptedAt}` : ''}
                  </span>
                )}
              </div>
              <p id={descId} className="mt-0.5 text-xs text-muted-foreground">
                {BRAND.slogan} · 使用须知与免责声明
              </p>
            </div>
          </div>

          {!isGate && (
            <button
              type="button"
              onClick={onCloseReview}
              aria-label="关闭使用须知与免责声明"
              className="inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-lg text-slate-400 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-700 dark:hover:text-slate-200 transition-colors cursor-pointer"
            >
              <X className="h-4 w-4" />
            </button>
          )}
        </div>

        {/* 2. 单列宣纸阅读流（去框化、高留白、10 秒扫完要点） */}
        <div className="min-h-0 flex-1 overflow-y-auto px-6 pb-5 space-y-4">
          {/* 左侧色条式防骗提示（克制醒目，不套厚边框） */}
          <div className="rounded-r-xl border-l-[3px] border-amber-500/85 bg-amber-500/[0.06] dark:bg-amber-500/[0.11] px-4 py-3 space-y-1">
            <div className="text-[12.5px] font-semibold text-amber-900 dark:text-amber-200">
              个人永久免费 · 遇到任何收费即为倒卖或受骗
            </div>
            <p className="text-[12px] leading-[1.65] text-amber-950/80 dark:text-amber-100/85">
              从未在闲鱼、淘宝、小红书或付费社群售卖安装包、会员或代装。花钱购得请立即退款并勿运行来历不明的打包文件，官方免费源：
              <a
                href={BRAND.repoUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="ml-1 inline-flex items-center gap-0.5 font-mono text-[11.5px] font-medium text-primary underline decoration-primary/35 underline-offset-2 hover:decoration-primary"
              >
                github.com/banbanzhige/zeqi
                <ExternalLink className="h-3 w-3" />
              </a>
            </p>
          </div>

          {/* 单列 4 条精炼要点（统一天青序号 + 极淡分隔线，零嵌套卡片） */}
          <ol className="divide-y divide-border/60">
            {DISCLAIMER_SECTIONS.map((sec, idx) => (
              <li
                key={sec.id}
                className={`flex items-start gap-3.5 ${
                  idx === 0 ? 'pt-0.5 pb-3' : idx === DISCLAIMER_SECTIONS.length - 1 ? 'pt-3 pb-0.5' : 'py-3'
                }`}
              >
                <span className="mt-0.5 w-5 shrink-0 font-mono text-[11px] font-semibold text-primary/80 tabular-nums">
                  {sec.num}
                </span>
                <div className="min-w-0 space-y-0.5">
                  <div className="text-[12.5px] font-semibold text-foreground leading-snug">
                    {sec.title}
                  </div>
                  <p className="text-[12px] leading-[1.65] text-muted-foreground">
                    {sec.summary}
                  </p>
                </div>
              </li>
            ))}
          </ol>

          {/* 可展开的完整细则（默认收起，兼顾首屏轻盈与法律完备性） */}
          <div className="pt-1">
            <button
              type="button"
              onClick={() => setShowFullTerms((v) => !v)}
              aria-expanded={showFullTerms}
              className="inline-flex items-center gap-1 text-[11.5px] font-medium text-muted-foreground hover:text-primary transition-colors cursor-pointer"
            >
              <span>{showFullTerms ? '收起完整免责条款与许可细则' : '展开完整免责条款与许可细则'}</span>
              <ChevronDown
                className={`h-3.5 w-3.5 transition-transform duration-200 ${showFullTerms ? 'rotate-180' : ''}`}
              />
            </button>

            {showFullTerms && (
              <div className="mt-2.5 rounded-xl bg-muted/35 dark:bg-white/[0.03] px-4 py-3 space-y-2.5 text-[11.5px] leading-[1.7] text-muted-foreground">
                {DISCLAIMER_SECTIONS.map((sec) => (
                  <p key={`full-${sec.id}`}>
                    <span className="font-semibold text-foreground/90">
                      {sec.num} · {sec.title}：
                    </span>
                    {sec.detail}
                  </p>
                ))}
              </div>
            )}
          </div>

          {declinedNotice && isGate && (
            <div
              role="status"
              className="rounded-xl bg-slate-100/90 dark:bg-white/[0.06] px-3.5 py-2.5 text-xs leading-5 text-slate-700 dark:text-slate-200"
            >
              未确认使用须知前无法进入择栖工作台。你可以直接点击右上角关闭本窗口或浏览器标签页退出；如需继续使用，请勾选下方确认框。
            </div>
          )}

          {errorMsg && (
            <div
              role="alert"
              className="rounded-xl border border-rose-500/30 bg-rose-500/10 px-3.5 py-2 text-xs text-rose-700 dark:text-rose-200"
            >
              {errorMsg}
            </div>
          )}
        </div>

        {/* 3. 底部确认栏（上下呼吸分层，不拥挤） */}
        <div className="shrink-0 border-t border-border/70 bg-[#fafbfd] dark:bg-[#0e131d] px-6 py-4">
          {isGate ? (
            <div className="space-y-3">
              {/* 可选：在线状态默认关闭，用户主动打开才开启、大白话说明（确认前严格不发请求） */}
              {(() => {
                const info = describePresencePayload(presencePreviewJson)
                return (
                  <div className="rounded-xl border border-border/75 bg-white/80 dark:bg-white/[0.03] px-3.5 py-2.5 space-y-2">
                    <div className="flex items-start justify-between gap-3">
                      <div className="min-w-0 space-y-0.5">
                        <div className="text-xs font-semibold text-foreground leading-snug">
                          开启在线状态，和小伙伴一起努力
                        </div>
                        <p className="text-[11px] leading-[1.55] text-muted-foreground">
                          {presenceEnabled
                            ? '开启后可同步看到正在一起用择栖找工作的小伙伴人数，随时可关闭；仅向公益统计服务器发送临时随机编号、版本号、系统类型、设备架构与发行类型共 5 项环境字段，不含简历或任何个人求职信息。'
                            : '已关闭，不连接公益统计服务器；进入后随时可在左上角重新开启。'}
                        </p>
                      </div>
                      <Switch
                        size="sm"
                        checked={presenceEnabled}
                        disabled={submitting}
                        onCheckedChange={setPresenceEnabled}
                        aria-label="开启在线状态"
                        className="mt-0.5"
                      />
                    </div>
                    <div>
                      <button
                        type="button"
                        onClick={() => setShowPresenceJson((v) => !v)}
                        aria-expanded={showPresenceJson}
                        className="inline-flex items-center gap-0.5 text-[11px] font-medium text-muted-foreground hover:text-primary transition-colors cursor-pointer"
                      >
                        <span>{showPresenceJson ? '收起发送内容说明' : '会发送哪些信息？'}</span>
                        <ChevronDown
                          className={`h-3 w-3 transition-transform ${showPresenceJson ? 'rotate-180' : ''}`}
                        />
                      </button>
                      {showPresenceJson && (
                        <div className="mt-1.5 rounded-lg bg-muted/50 dark:bg-white/[0.04] px-3 py-2 space-y-2 text-[11px] leading-4 text-muted-foreground">
                          <ul className="space-y-1">
                            <li>
                              <span className="font-medium text-foreground/90">临时随机编号（sid）：</span>
                              每次打开随机生成，关闭即失效，不绑定账号或设备
                            </li>
                            <li>
                              <span className="font-medium text-foreground/90">择栖版本（v）：</span>
                              {info.versionLabel}
                            </li>
                            <li>
                              <span className="font-medium text-foreground/90">系统与架构（os / arch）：</span>
                              {info.osLabel} · {info.archLabel}（架构如 x64 / arm64，仅用于区分设备类型）
                            </li>
                            <li>
                              <span className="font-medium text-foreground/90">运行形态（dist）：</span>
                              {info.distLabel}（桌面版 / Docker 版 / 服务版）
                            </li>
                            {presenceEndpointHost && (
                              <li>
                                <span className="font-medium text-foreground/90">接收服务：</span>
                                <span className="font-mono text-[10.5px]">{presenceEndpointHost}</span>
                              </li>
                            )}
                            <li className="pt-0.5 text-[10.5px] text-primary/90">
                              仅用于公益服务器统计在线人数，绝不上传简历、岗位、薪资等个人数据。
                            </li>
                          </ul>
                          <details className="pt-1 border-t border-border/50">
                            <summary className="text-[10.5px] text-muted-foreground hover:text-foreground cursor-pointer select-none">
                              {info.isLive ? '技术明细（发送报文预览）' : '技术明细（报文格式示例）'}
                            </summary>
                            <pre className="mt-1.5 whitespace-pre-wrap break-all font-mono text-[10.5px] leading-4 text-foreground/80">
                              {presencePreviewJson || buildPresenceSchemaExampleJson()}
                            </pre>
                            {!info.isLive ? (
                              <p className="mt-1 text-[10px] text-muted-foreground">
                                暂未读取到本机实时环境，以上为 5 字段格式示例（实际值按当前系统动态生成）。
                              </p>
                            ) : info.isPlaceholderSid ? (
                              <p className="mt-1 text-[10px] text-muted-foreground">
                                确认前尚未发送任何请求，sid 为占位预览，开启后将在本机内存动态生成随机编号。
                              </p>
                            ) : null}
                          </details>
                        </div>
                      )}
                    </div>
                  </div>
                )
              })()}

              <label className="flex items-start gap-2 text-xs leading-5 text-foreground/90 cursor-pointer select-none">
                <input
                  type="checkbox"
                  checked={checked}
                  disabled={submitting}
                  onChange={(e) => {
                    setChecked(e.target.checked)
                    if (e.target.checked) setDeclinedNotice(false)
                  }}
                  className="mt-0.5 h-4 w-4 rounded border-slate-300 accent-primary cursor-pointer shrink-0"
                />
                <span>我已阅读并知晓以上声明，仅将择栖用于本人合法求职用途</span>
              </label>

              <div className="flex items-center justify-between gap-3">
                <span className="text-[11px] text-muted-foreground/80">
                  {BRAND.licenseName}
                </span>
                <div className="flex items-center gap-2 shrink-0">
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    disabled={submitting}
                    onClick={() => setDeclinedNotice(true)}
                    className="h-8 rounded-lg px-3 text-xs text-muted-foreground hover:text-foreground"
                  >
                    暂不使用
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    disabled={!checked || submitting}
                    onClick={() => void handleConfirm()}
                    className="h-8 rounded-lg px-4 text-xs font-medium"
                  >
                    {submitting && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                    {submitting ? '记录中…' : '同意并开始使用'}
                  </Button>
                </div>
              </div>
            </div>
          ) : (
            <div className="flex items-center justify-between gap-2">
              <span className="text-[11px] text-muted-foreground">
                {BRAND.licenseName} · 个人永久免费，严禁未经授权商用
              </span>
              <Button
                type="button"
                size="sm"
                onClick={onCloseReview}
                className="h-8 rounded-lg px-4 text-xs"
              >
                我知道了
              </Button>
            </div>
          )}
        </div>
      </div>
    </div>,
    document.body
  )
}
