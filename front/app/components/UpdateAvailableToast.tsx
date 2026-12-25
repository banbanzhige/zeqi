'use client'

import { useEffect, useState } from 'react'
import { createPortal } from 'react-dom'
import { ArrowUpCircle, Download, ExternalLink, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { useAuthLock } from '@/app/components/AuthLockProvider'
import { useDisclaimer } from '@/app/components/DisclaimerGate'
import { BRAND, formatVersionTag } from '@/lib/brand'
import {
  UPDATE_STATUS_CHANGED_EVENT,
  type UpdateStatusDto,
  fetchUpdateStatus,
  latestUpdateStatus,
  notifyUpdateStatusChanged,
  readSkippedUpdateVersion,
  requestOpenUpdateModal,
  writeSkippedUpdateVersion,
} from '@/lib/updater'

/**
 * 全局非阻断新版本更新提醒浮卡（右下角）：
 * - 自动避让密码锁、首次免责声明以及其他正在打开的模态弹窗；
 * - 同版本号每次启动最多主动提醒一次；「稍后提醒」仅本次关闭，侧栏底部仍保留入口；
 * - 「跳过此版本」记住版本号，直到发布更高版本时才重新提醒。
 */
export default function UpdateAvailableToast() {
  const { phase: authPhase, status: authStatus } = useAuthLock()
  const { accepted: disclaimerAccepted, gateActive: disclaimerGateActive } = useDisclaimer()
  const isServerMode = authStatus?.runMode === 'SERVER'

  const [status, setStatus] = useState<UpdateStatusDto | null>(null)
  const [dismissedVersion, setDismissedVersion] = useState<string | null>(null)
  const [skippedVersion, setSkippedVersion] = useState<string | null>(() => readSkippedUpdateVersion())
  const [modalConflict, setModalConflict] = useState(false)

  const readyToShow = authPhase === 'unlocked' && disclaimerAccepted && !disclaimerGateActive

  useEffect(() => {
    const onChanged = (ev: Event) => {
      const custom = ev as CustomEvent<UpdateStatusDto | null>
      if (custom.detail) {
        setStatus((current) => latestUpdateStatus(current, custom.detail))
      }
    }
    window.addEventListener(UPDATE_STATUS_CHANGED_EVENT, onChanged)
    return () => window.removeEventListener(UPDATE_STATUS_CHANGED_EVENT, onChanged)
  }, [])

  // 首屏在后端 5 秒启动检查后补拉一次，确保几秒内就能看到新版提醒（SERVER 容器模式通过 Docker 镜像升级，跳过探测）
  useEffect(() => {
    if (!readyToShow || isServerMode) return
    let active = true
    const timer = window.setTimeout(async () => {
      const next = await fetchUpdateStatus(AbortSignal.timeout(3000))
      if (!active || !next) return
      setStatus((current) => latestUpdateStatus(current, next))
      notifyUpdateStatusChanged(next)
    }, 7500)
    return () => {
      active = false
      window.clearTimeout(timer)
    }
  }, [readyToShow, isServerMode])

  // 检测页面是否存在其他正在显示的模态框（如老用户在线状态确认卡片、版本更新弹窗），避免叠弹窗
  useEffect(() => {
    if (!readyToShow || !status?.updateAvailable) return
    const checkModals = () => {
      const openModal = document.querySelector('[role="dialog"][aria-modal="true"]')
      setModalConflict(Boolean(openModal))
    }
    checkModals()
    const observer = new MutationObserver(checkModals)
    observer.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['aria-modal'] })
    return () => observer.disconnect()
  }, [readyToShow, status?.updateAvailable])

  const latestVer = status?.latestVersion || null
  const shouldRender = Boolean(
    !isServerMode &&
      readyToShow &&
      !modalConflict &&
      status?.updateAvailable &&
      latestVer &&
      dismissedVersion !== latestVer &&
      skippedVersion !== latestVer
  )

  if (!shouldRender || !status || !latestVer || typeof document === 'undefined') {
    return null
  }

  const isMac = status.platformOs === 'mac'
  const canOneClickApply = Boolean(status.autoApplySupported && !status.shellUpgradeRequired)
  const releaseUrl = status.releasePageUrl || `${BRAND.repoUrl}/releases`
  const downloadUrl = status.recommendedDownloadUrl || status.fullPackageUrl || releaseUrl
  const allHighlights = (status.highlights || []).filter((item) => item && item.trim())
  const highlights = allHighlights.slice(0, 3)
  const extraHighlightsCount = Math.max(0, allHighlights.length - highlights.length)

  const handleLater = () => {
    setDismissedVersion(latestVer)
  }

  const handleSkipVersion = () => {
    writeSkippedUpdateVersion(latestVer)
    setSkippedVersion(latestVer)
  }

  const handleOpenModal = () => {
    setDismissedVersion(latestVer)
    requestOpenUpdateModal()
  }

  return createPortal(
    <aside
      role="status"
      aria-live="polite"
      aria-label={`发现新版本 ${formatVersionTag(latestVer)}`}
      className="fixed bottom-5 right-5 z-[9980] w-[356px] max-w-[calc(100vw-2rem)] animate-in fade-in slide-in-from-bottom-3 duration-200"
    >
      <div className="celadon-corners rounded-2xl border border-primary/25 dark:border-white/[0.14] bg-white dark:bg-[#141a26] p-4 text-foreground shadow-[0_18px_46px_rgba(15,23,42,0.18)] dark:shadow-[0_22px_54px_rgba(0,0,0,0.65)] space-y-3">
        <div className="flex items-start justify-between gap-2.5">
          <div className="flex items-center gap-2.5 min-w-0">
            <span className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-primary/12 text-primary">
              <ArrowUpCircle className="h-4 w-4" />
            </span>
            <div className="min-w-0">
              <div className="flex flex-wrap items-center gap-1.5">
                <h3 className="text-[13.5px] font-bold text-foreground leading-snug">
                  发现新版本 {formatVersionTag(latestVer)}
                </h3>
              </div>
              <p className="text-[11px] text-muted-foreground tabular-nums">
                当前 {formatVersionTag(status.currentVersion || BRAND.version)} → 最新 {formatVersionTag(latestVer)}
              </p>
            </div>
          </div>

          <button
            type="button"
            onClick={handleLater}
            aria-label="稍后提醒"
            className="inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-lg text-muted-foreground hover:bg-muted/70 hover:text-foreground transition-colors cursor-pointer"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>

        {highlights.length > 0 ? (
          <div className="space-y-1.5">
            <ul className="space-y-1 text-xs leading-[1.55] text-muted-foreground">
              {highlights.map((item, idx) => (
                <li key={idx} className="flex items-start gap-1.5">
                  <span className="mt-1.5 h-1.5 w-1.5 shrink-0 rounded-full bg-primary/80" />
                  <span className="min-w-0 break-words line-clamp-2">{item}</span>
                </li>
              ))}
            </ul>
            {extraHighlightsCount > 0 && (
              <button
                type="button"
                onClick={handleOpenModal}
                className="text-[11px] font-medium text-primary/90 hover:text-primary hover:underline underline-offset-2 transition-colors cursor-pointer"
              >
                另有 {extraHighlightsCount} 项更新，点击查看完整内容
              </button>
            )}
          </div>
        ) : (
          <p className="text-xs leading-[1.6] text-muted-foreground">
            择栖已发布新版本，包含最新功能优化与问题修复，建议及时升级。
          </p>
        )}

        {isMac && !canOneClickApply && (
          <p className="rounded-lg bg-muted/50 dark:bg-white/[0.04] px-2.5 py-1.5 text-[11px] leading-4 text-muted-foreground">
            下载新版安装包后拖入「应用程序」替换即可，你的简历与岗位数据 100% 保留。
          </p>
        )}

        <div className="flex items-center gap-2 pt-0.5">
          {canOneClickApply ? (
            <Button
              type="button"
              size="sm"
              onClick={handleOpenModal}
              className="flex-1 h-8 rounded-xl text-xs font-medium"
            >
              <Download className="mr-1.5 h-3.5 w-3.5" />
              查看并一键更新
            </Button>
          ) : isMac ? (
            <>
              <a
                href={downloadUrl}
                target="_blank"
                rel="noopener noreferrer"
                onClick={handleLater}
                className="inline-flex flex-1 h-8 items-center justify-center gap-1.5 rounded-xl bg-primary px-3 text-xs font-medium text-primary-foreground hover:bg-primary/90 transition-colors"
              >
                <ExternalLink className="h-3.5 w-3.5" />
                下载新版安装包
              </a>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={handleOpenModal}
                className="h-8 rounded-xl px-3 text-xs"
              >
                查看详情
              </Button>
            </>
          ) : (
            <Button
              type="button"
              size="sm"
              onClick={handleOpenModal}
              className="flex-1 h-8 rounded-xl text-xs font-medium"
            >
              <ExternalLink className="mr-1.5 h-3.5 w-3.5" />
              查看更新与下载
            </Button>
          )}
        </div>

        <div className="flex items-center justify-between pt-1 border-t border-border/60 text-[11px] text-muted-foreground">
          <button
            type="button"
            onClick={handleSkipVersion}
            className="hover:text-foreground transition-colors cursor-pointer"
          >
            跳过此版本
          </button>
          <button
            type="button"
            onClick={handleLater}
            className="hover:text-primary transition-colors cursor-pointer"
          >
            稍后提醒
          </button>
        </div>
      </div>
    </aside>,
    document.body
  )
}
