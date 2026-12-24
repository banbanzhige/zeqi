'use client'

import { useEffect, useId, useRef, useState } from 'react'
import { useTheme } from 'next-themes'
import { Check, Copy, ExternalLink, MessageSquare, ShieldCheck, X } from 'lucide-react'
import { BRAND } from '@/lib/brand'

export default function FeedbackModal({
  open,
  onClose,
}: {
  open: boolean
  onClose: () => void
}) {
  const titleId = useId()
  const dialogRef = useRef<HTMLDialogElement | null>(null)
  const { theme } = useTheme()
  const [mounted, setMounted] = useState(false)
  const [copiedGroup, setCopiedGroup] = useState(false)

  useEffect(() => {
    setMounted(true)
  }, [])

  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog) return
    if (open) {
      if (!dialog.open) {
        dialog.showModal()
      }
    } else if (dialog.open) {
      dialog.close()
    }
  }, [open])

  // Fallback for browsers without native HTMLDialogElement.prototype.closedBy ("any")
  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog) return
    if (typeof HTMLDialogElement !== 'undefined' && 'closedBy' in HTMLDialogElement.prototype) {
      return
    }
    let pressedOutside = false
    const isOutside = (e: PointerEvent) => {
      const r = dialog.getBoundingClientRect()
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom
    }
    const onPointerDown = (e: PointerEvent) => {
      pressedOutside = isOutside(e)
    }
    const onPointerUp = (e: PointerEvent) => {
      if (pressedOutside && isOutside(e) && dialog.open) {
        dialog.close()
      }
      pressedOutside = false
    }
    dialog.addEventListener('pointerdown', onPointerDown)
    dialog.addEventListener('pointerup', onPointerUp)
    return () => {
      dialog.removeEventListener('pointerdown', onPointerDown)
      dialog.removeEventListener('pointerup', onPointerUp)
    }
  }, [])

  const handleNativeClose = () => {
    const dialog = dialogRef.current
    if (dialog) {
      dialog.returnValue = ''
    }
    setCopiedGroup(false)
    onClose()
  }

  const handleCopyGroupNumber = async () => {
    try {
      await navigator.clipboard.writeText(BRAND.qqGroupNumber)
      setCopiedGroup(true)
      window.setTimeout(() => setCopiedGroup(false), 2000)
    } catch {
      // ignore clipboard errors in restricted environments
    }
  }

  const isWhaleTheme = mounted && theme === 'whale'

  return (
    <dialog
      ref={dialogRef}
      {...({ closedby: 'any' } as Record<string, string>)}
      aria-labelledby={titleId}
      onClose={handleNativeClose}
      className="m-auto w-[min(94vw,42rem)] max-h-[88vh] rounded-2xl border border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#121824] p-0 text-slate-900 dark:text-slate-100 shadow-2xl backdrop:bg-slate-950/55 backdrop:backdrop-blur-[2px] open:flex open:flex-col overflow-hidden"
    >
      {/* 顶栏 */}
      <header className="flex items-center justify-between gap-3 border-b border-slate-200/80 dark:border-white/10 px-5 py-3.5 shrink-0">
        <div className="flex items-center gap-2.5 min-w-0">
          {isWhaleTheme ? (
            <img
              src="/whale-empty-note.webp"
              alt=""
              width={36}
              height={36}
              className="h-9 w-9 rounded-xl object-contain shrink-0"
            />
          ) : (
            <div className="flex h-8 w-8 items-center justify-center rounded-xl bg-sky-500/12 text-sky-600 dark:text-sky-400 shrink-0">
              <MessageSquare className="h-4 w-4" />
            </div>
          )}
          <div className="min-w-0">
            <h1 id={titleId} className="text-sm font-semibold truncate">
              意见反馈与内测交流群
            </h1>
            <p className="text-[11px] text-slate-500 dark:text-slate-400 truncate">
              遇到报错、平台改版或有新想法，任选顺手的方式提交
            </p>
          </div>
        </div>
        <button
          type="button"
          onClick={() => dialogRef.current?.close()}
          aria-label="关闭意见反馈窗口"
          className="inline-flex h-8 w-8 items-center justify-center rounded-full text-slate-500 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-800 dark:hover:text-white transition-colors cursor-pointer"
        >
          <X className="h-4 w-4" />
        </button>
      </header>

      {/* 主体 */}
      <div className="flex-1 overflow-y-auto px-5 py-4 space-y-4">
        {/* 双轨反馈卡片 */}
        <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
          {/* 左：QQ 内测交流群 */}
          <div className="flex flex-col items-center justify-between rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-white/[0.03] p-4 text-center">
            <div className="space-y-0.5">
              <div className="inline-flex items-center gap-1.5 text-xs font-semibold text-slate-900 dark:text-slate-100">
                <span className="h-2 w-2 rounded-full bg-sky-500" />
                <span>{BRAND.qqGroupName}</span>
                <span className="rounded-full bg-sky-500/12 px-1.5 py-0.5 text-[10px] font-medium text-sky-700 dark:text-sky-300">
                  免费
                </span>
              </div>
              <p className="text-[11px] text-slate-500 dark:text-slate-400">
                不便上 GitHub 或日常交流 · 群内 @大肥鱼 自动记小本本
              </p>
            </div>

            {/* 强制纯白静区底框，确保暗黑模式下也能秒扫 */}
            <div className="my-3 rounded-xl bg-white p-2 border border-slate-200/80 shadow-2xs">
              <img
                src="/qq-group-qr.png"
                alt={`${BRAND.qqGroupName} QQ 二维码（群号：${BRAND.qqGroupNumber}）`}
                width={168}
                height={220}
                className="w-[168px] h-auto object-contain rounded-lg"
              />
            </div>

            <div className="w-full space-y-1.5">
              <div className="flex items-center justify-center gap-2 text-[11.5px] text-slate-600 dark:text-slate-300">
                <span>
                  群号：<strong className="font-mono font-semibold text-slate-900 dark:text-white">{BRAND.qqGroupNumber}</strong>
                </span>
                <button
                  type="button"
                  onClick={() => void handleCopyGroupNumber()}
                  className="inline-flex h-6 items-center gap-1 rounded-full border border-slate-200/90 dark:border-white/15 bg-slate-50 dark:bg-white/[0.06] px-2 text-[10.5px] font-medium text-slate-700 dark:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/12 transition-colors cursor-pointer"
                >
                  {copiedGroup ? <Check className="h-3 w-3 text-emerald-500" /> : <Copy className="h-3 w-3" />}
                  <span>{copiedGroup ? '已复制' : '复制'}</span>
                </button>
              </div>
              <p className="text-[11px] text-slate-500 dark:text-slate-400">
                入群暗号：<strong className="font-medium text-slate-800 dark:text-slate-200">{BRAND.qqGroupPasscode}</strong> · 进群发 <code className="font-mono">/反馈指南</code> 或 <code className="font-mono">/我的反馈</code>
              </p>
            </div>
          </div>

          {/* 右：GitHub Issues */}
          <div className="flex flex-col items-center justify-between rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-white/[0.03] p-4 text-center">
            <div className="space-y-0.5">
              <div className="inline-flex items-center gap-1.5 text-xs font-semibold text-slate-900 dark:text-slate-100">
                <MessageSquare className="h-3.5 w-3.5 text-primary" />
                <span>GitHub Issues</span>
                <span className="rounded-full bg-primary/12 px-1.5 py-0.5 text-[10px] font-medium text-primary">
                  推荐追踪
                </span>
              </div>
              <p className="text-[11px] text-slate-500 dark:text-slate-400">
                带标准 Bug 与平台改版模板 · 便于公开追踪排期
              </p>
            </div>

            <div className="my-4 space-y-3 px-2 text-left">
              <ul className="space-y-2 text-xs leading-5 text-slate-600 dark:text-slate-300 list-disc pl-4">
                <li>
                  能正常访问 GitHub 时，优先在仓库提交 Issue，处理状态与修复版本一目了然。
                </li>
                <li>
                  报 Bug 建议附带本页的<strong className="font-medium text-slate-800 dark:text-slate-100">「复制诊断信息」</strong>或<strong className="font-medium text-slate-800 dark:text-slate-100">「导出脱敏诊断包 (.zip)」</strong>，定位更快。
                </li>
                <li>
                  也欢迎在仓库 <strong className="font-medium text-slate-800 dark:text-slate-100">任务认领大厅</strong> 参与代码与平台适配共建。
                </li>
              </ul>

              <div className="pt-1 text-center">
                <a
                  href={`${BRAND.repoUrl}/issues`}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="inline-flex h-9 items-center justify-center gap-1.5 rounded-full bg-primary px-4 text-xs font-medium text-primary-foreground shadow-2xs hover:opacity-92 transition-opacity"
                >
                  <span>前往 GitHub Issues</span>
                  <ExternalLink className="h-3.5 w-3.5" />
                </a>
              </div>
            </div>

            <p className="font-mono text-[11px] text-slate-400 dark:text-slate-500 truncate max-w-full">
              github.com/{BRAND.author}/zeqi/issues
            </p>
          </div>
        </div>

        {/* 隐私与免费声明 */}
        <div className="flex items-start gap-2 rounded-xl border border-slate-200/75 dark:border-white/8 bg-slate-50/70 dark:bg-white/[0.02] px-3.5 py-2.5 text-[11px] leading-5 text-slate-500 dark:text-slate-400">
          <ShieldCheck className="h-3.5 w-3.5 text-primary shrink-0 mt-0.5" />
          <p>
            进群与软件本身面向个人求职永久免费，请警惕任何收费代装或倒卖。反馈截图前请务必先按{' '}
            <kbd className="rounded border border-slate-300/80 dark:border-white/15 bg-white dark:bg-white/10 px-1 py-0.5 font-mono text-[10px] text-slate-700 dark:text-slate-200">
              Alt + P
            </kbd>{' '}
            开启全局隐私遮蔽，切勿上传未打码简历、手机号、Cookie 或大模型 API Key。
          </p>
        </div>
      </div>

      {/* 底栏 */}
      <footer className="flex items-center justify-end border-t border-slate-200/80 dark:border-white/10 px-5 py-3 bg-slate-50/60 dark:bg-white/[0.02] shrink-0">
        <button
          type="button"
          autoFocus
          onClick={() => dialogRef.current?.close()}
          className="inline-flex h-8 items-center rounded-full border border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/[0.06] px-4 text-xs font-medium text-slate-700 dark:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/10 transition-colors cursor-pointer"
        >
          我知道了
        </button>
      </footer>
    </dialog>
  )
}
