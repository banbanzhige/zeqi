'use client'

import { useEffect, useId, useState } from 'react'
import { createPortal } from 'react-dom'
import { ChevronDown, Loader2, Users } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { useAuthLock } from '@/app/components/AuthLockProvider'
import { useDisclaimer } from '@/app/components/DisclaimerGate'
import {
  PRESENCE_STATUS_CHANGED_EVENT,
  type PresenceStatusDto,
  type PresenceUserMode,
  buildPresenceSchemaExampleJson,
  describePresencePayload,
  fetchPresenceStatus,
  updatePresenceMode,
} from '@/lib/presence'

/**
 * 已签过旧版免责的老用户升级后的单次轻确认卡片：
 * 仅当密码锁已解锁、免责声明已同意且在线状态为 UNSET 时出现 1 次；
 * 选择「开启在线」或「保持离线」后持久化，以后永不再弹。
 */
export default function PresenceUpgradeNoticeCard() {
  const { phase: authPhase } = useAuthLock()
  const { accepted: disclaimerAccepted, gateActive: disclaimerGateActive } = useDisclaimer()
  const titleId = useId()

  const [status, setStatus] = useState<PresenceStatusDto | null>(null)
  const [visible, setVisible] = useState(false)
  const [showPayload, setShowPayload] = useState(false)
  const [savingMode, setSavingMode] = useState<PresenceUserMode | null>(null)
  const [errorMsg, setErrorMsg] = useState<string | null>(null)

  const readyToCheck = authPhase === 'unlocked' && disclaimerAccepted && !disclaimerGateActive

  useEffect(() => {
    if (!readyToCheck) return
    let active = true
    const timer = window.setTimeout(async () => {
      const data = await fetchPresenceStatus()
      if (!active || !data) return
      setStatus(data)
      if (data.mode === 'UNSET') {
        setVisible(true)
      }
    }, 500)

    const onChanged = (ev: Event) => {
      const custom = ev as CustomEvent<PresenceStatusDto | null>
      if (custom.detail && custom.detail.mode !== 'UNSET') {
        setVisible(false)
      }
    }
    window.addEventListener(PRESENCE_STATUS_CHANGED_EVENT, onChanged)
    return () => {
      active = false
      window.clearTimeout(timer)
      window.removeEventListener(PRESENCE_STATUS_CHANGED_EVENT, onChanged)
    }
  }, [readyToCheck])

  const handleChoose = async (nextMode: PresenceUserMode) => {
    if (savingMode) return
    setSavingMode(nextMode)
    setErrorMsg(null)
    try {
      const next = await updatePresenceMode(nextMode)
      if (next) setStatus(next)
      setVisible(false)
    } catch (e) {
      setErrorMsg(e instanceof Error ? e.message : '保存失败，请稍后重试')
    } finally {
      setSavingMode(null)
    }
  }

  if (!visible || typeof document === 'undefined') return null

  const payloadInfo = describePresencePayload(status?.previewPayloadJson)

  return createPortal(
    <div
      className="fixed inset-0 z-[10040] flex items-center justify-center bg-slate-950/35 dark:bg-black/60 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-labelledby={titleId}
    >
      <div className="celadon-corners w-full max-w-[404px] rounded-2xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#141a26] p-5 text-foreground shadow-[0_20px_50px_rgba(15,23,42,0.22)] dark:shadow-[0_24px_60px_rgba(0,0,0,0.65)] space-y-3.5 animate-in zoom-in-95 duration-150">
        <div className="flex items-center gap-2.5">
          <span className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-primary/12 text-primary">
            <Users className="h-4 w-4" />
          </span>
          <div className="min-w-0">
            <h2 id={titleId} className="celadon-serif text-[15px] font-bold text-foreground">
              开启在线状态，和小伙伴一起找工作
            </h2>
            <p className="text-[11.5px] text-muted-foreground">
              仅询问一次 · 随时可在左上角一键关闭
            </p>
          </div>
        </div>

        <p className="text-xs leading-[1.75] text-muted-foreground">
          开启后，你可以同步看到此刻有多少位小伙伴正和你一起用择栖努力找工作。开启时只会向公益统计服务器发送「临时随机编号、软件版本、系统类型」用于统计人数，绝不上传简历、岗位或任何个人求职信息，随时可以关闭。
        </p>

        <div>
          <button
            type="button"
            onClick={() => setShowPayload((v) => !v)}
            aria-expanded={showPayload}
            className="inline-flex items-center gap-1 text-[11.5px] font-medium text-muted-foreground hover:text-primary transition-colors cursor-pointer"
          >
            <span>{showPayload ? '收起发送内容说明' : '会发送哪些信息？'}</span>
            <ChevronDown className={`h-3.5 w-3.5 transition-transform ${showPayload ? 'rotate-180' : ''}`} />
          </button>
          {showPayload && (
            <div className="mt-2 rounded-xl bg-muted/50 dark:bg-white/[0.04] px-3 py-2.5 space-y-2 text-[11.5px] leading-4 text-muted-foreground">
              <ul className="space-y-1.5">
                <li>
                  <span className="font-medium text-foreground/90">临时随机编号（sid）：</span>
                  本次打开随机生成，关闭即失效，不绑定账号或设备
                </li>
                <li>
                  <span className="font-medium text-foreground/90">择栖版本（v）：</span>
                  {payloadInfo.versionLabel}
                </li>
                <li>
                  <span className="font-medium text-foreground/90">系统与架构（os / arch）：</span>
                  {payloadInfo.osLabel} · {payloadInfo.archLabel}
                </li>
                <li>
                  <span className="font-medium text-foreground/90">运行形态（dist）：</span>
                  {payloadInfo.distLabel}
                </li>
                {status?.endpointHost && (
                  <li>
                    <span className="font-medium text-foreground/90">接收服务：</span>
                    <span className="font-mono text-[10.5px]">{status.endpointHost}</span>
                  </li>
                )}
                <li className="pt-0.5 text-[11px] text-primary/90">
                  不含简历、岗位、薪资或任何个人求职数据，全部留在本机。
                </li>
              </ul>
              <details className="pt-1 border-t border-border/50">
                <summary className="text-[10.5px] text-muted-foreground hover:text-foreground cursor-pointer select-none">
                  {payloadInfo.isLive ? '技术明细（发送报文预览）' : '技术明细（报文格式示例）'}
                </summary>
                <pre className="mt-1.5 whitespace-pre-wrap break-all font-mono text-[10.5px] leading-4 text-foreground/80">
                  {status?.previewPayloadJson || buildPresenceSchemaExampleJson()}
                </pre>
                {!payloadInfo.isLive ? (
                  <p className="mt-1 text-[10px] text-muted-foreground">
                    暂未读取到本机实时环境，以上为 5 字段格式示例（实际值按当前系统动态生成）。
                  </p>
                ) : payloadInfo.isPlaceholderSid ? (
                  <p className="mt-1 text-[10px] text-muted-foreground">
                    尚未开启在线状态，sid 为占位预览，开启后将在本机内存动态生成随机编号。
                  </p>
                ) : null}
              </details>
            </div>
          )}
        </div>

        {errorMsg && (
          <p role="alert" className="text-xs text-rose-600 dark:text-rose-400">
            {errorMsg}
          </p>
        )}

        <div className="flex items-center gap-2 pt-1">
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={savingMode !== null}
            onClick={() => void handleChoose('OFFLINE')}
            className="flex-1 h-9 rounded-xl text-xs"
          >
            {savingMode === 'OFFLINE' && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
            暂不开启
          </Button>
          <Button
            type="button"
            size="sm"
            disabled={savingMode !== null}
            onClick={() => void handleChoose('ONLINE')}
            className="flex-1 h-9 rounded-xl text-xs font-medium"
          >
            {savingMode === 'ONLINE' && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
            好的，开启在线
          </Button>
        </div>
      </div>
    </div>,
    document.body
  )
}
