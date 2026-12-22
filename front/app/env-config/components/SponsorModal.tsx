'use client'

import { useEffect, useId, useRef, useState } from 'react'
import { useTheme } from 'next-themes'
import { Coffee, ExternalLink, ShieldCheck, Sparkles, X } from 'lucide-react'
import { BRAND } from '@/lib/brand'

export default function SponsorModal({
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
    onClose()
  }

  const isWhaleTheme = mounted && theme === 'whale'

  return (
    <dialog
      ref={dialogRef}
      {...({ closedby: 'any' } as Record<string, string>)}
      aria-labelledby={titleId}
      onClose={handleNativeClose}
      className="m-auto w-[min(94vw,40rem)] max-h-[88vh] rounded-2xl border border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#121824] p-0 text-slate-900 dark:text-slate-100 shadow-2xl backdrop:bg-slate-950/55 backdrop:backdrop-blur-[2px] open:flex open:flex-col overflow-hidden"
    >
      {/* 顶栏 */}
      <header className="flex items-center justify-between gap-3 border-b border-slate-200/80 dark:border-white/10 px-5 py-3.5 shrink-0">
        <div className="flex items-center gap-2.5 min-w-0">
          {isWhaleTheme ? (
            <img
              src="/whale-tea.webp"
              alt=""
              width={36}
              height={36}
              className="h-9 w-9 rounded-xl object-contain shrink-0"
            />
          ) : (
            <div className="flex h-8 w-8 items-center justify-center rounded-xl bg-primary/12 text-primary shrink-0">
              <Coffee className="h-4 w-4" />
            </div>
          )}
          <div className="min-w-0">
            <h1 id={titleId} className="text-sm font-semibold truncate">
              支持择栖 · 随缘请喝杯茶
            </h1>
            <p className="text-[11px] text-slate-500 dark:text-slate-400 truncate">
              面向个人求职者永久免费开源，赞赏纯属自愿
            </p>
          </div>
        </div>
        <button
          type="button"
          onClick={() => dialogRef.current?.close()}
          aria-label="关闭支持择栖窗口"
          className="inline-flex h-8 w-8 items-center justify-center rounded-full text-slate-500 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-800 dark:hover:text-white transition-colors cursor-pointer"
        >
          <X className="h-4 w-4" />
        </button>
      </header>

      {/* 主体 */}
      <div className="flex-1 overflow-y-auto px-5 py-4 space-y-4">
        <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/[0.03] px-4 py-3 text-xs leading-6 text-slate-600 dark:text-slate-300 space-y-1">
          <p>
            如果你正在求职或手头偏紧，完全不必破费——安心用择栖少走弯路、早日拿到心仪 Offer，就是对项目最好的回馈。
          </p>
          <p>
            若择栖帮你省下了刷岗精力，或等你顺利上岸、手头宽裕时，欢迎随缘请作者喝杯茶，一起分担项目日常高频迭代的
            <strong className="font-medium text-slate-800 dark:text-slate-100"> AI 算力（Token）开销</strong>
            与
            <strong className="font-medium text-slate-800 dark:text-slate-100">域名等基础公益服务成本</strong>。
          </p>
        </div>

        {/* 双轨支持卡片 */}
        <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
          {/* 左：微信赞赏码 */}
          <div className="flex flex-col items-center justify-between rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-white/[0.03] p-4 text-center">
            <div className="space-y-0.5">
              <div className="inline-flex items-center gap-1.5 text-xs font-semibold text-slate-900 dark:text-slate-100">
                <span className="h-2 w-2 rounded-full bg-emerald-500" />
                <span>微信赞赏码</span>
                <span className="rounded-full bg-emerald-500/12 px-1.5 py-0.5 text-[10px] font-medium text-emerald-700 dark:text-emerald-300">
                  推荐
                </span>
              </div>
              <p className="text-[11px] text-slate-500 dark:text-slate-400">
                微信直扫随缘支持，免登录零抽成
              </p>
            </div>

            {/* 强制纯白静区底框，确保深邃冷炭暗黑模式下也能秒扫 */}
            <div className="my-3 rounded-xl bg-white p-2.5 border border-slate-200/80 shadow-2xs">
              <img
                src="/sponsor-wechat.png"
                alt={`择栖微信赞赏码（请核对收款昵称：${BRAND.wechatSponsorNickname}）`}
                width={168}
                height={168}
                className="h-[168px] w-[168px] object-contain"
              />
            </div>

            <p className="text-[11.5px] text-slate-600 dark:text-slate-300">
              扫码请核对收款昵称：
              <strong className="font-semibold text-slate-900 dark:text-white">
                {BRAND.wechatSponsorNickname}
              </strong>
            </p>
          </div>

          {/* 右：爱发电 */}
          <div className="flex flex-col items-center justify-between rounded-xl border border-slate-200/85 dark:border-white/10 bg-white dark:bg-white/[0.03] p-4 text-center">
            <div className="space-y-0.5">
              <div className="inline-flex items-center gap-1.5 text-xs font-semibold text-slate-900 dark:text-slate-100">
                <Sparkles className="h-3.5 w-3.5 text-violet-500 dark:text-violet-400" />
                <span>爱发电主页</span>
              </div>
              <p className="text-[11px] text-slate-500 dark:text-slate-400">
                支持微信 / 支付宝 · 留言墙互动
              </p>
            </div>

            <div className="my-4 space-y-3 px-2">
              <p className="text-xs leading-5 text-slate-600 dark:text-slate-300">
                适合习惯使用<strong className="font-medium text-slate-800 dark:text-slate-100">支付宝</strong>，或希望在主页留言分享上岸喜讯与建议的小伙伴。
              </p>
              <p className="text-[11px] text-slate-500 dark:text-slate-400">
                主页已开启「自选金额发电」，可单次随缘支持。
              </p>
              <a
                href={BRAND.afdianUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex h-9 items-center justify-center gap-1.5 rounded-full bg-primary px-4 text-xs font-medium text-primary-foreground shadow-2xs hover:opacity-92 transition-opacity"
              >
                <span>前往爱发电主页</span>
                <ExternalLink className="h-3.5 w-3.5" />
              </a>
            </div>

            <p className="font-mono text-[11px] text-slate-400 dark:text-slate-500 truncate max-w-full">
              ifdian.net/a/banbanzhige
            </p>
          </div>
        </div>

        {/* 透明与防骗边界说明 */}
        <div className="flex items-start gap-2 rounded-xl border border-slate-200/75 dark:border-white/8 bg-slate-50/70 dark:bg-white/[0.02] px-3.5 py-2.5 text-[11px] leading-5 text-slate-500 dark:text-slate-400">
          <ShieldCheck className="h-3.5 w-3.5 text-primary shrink-0 mt-0.5" />
          <p>
            赞赏完全自愿，不解锁任何隐藏功能或特权，亦不构成商业授权（企业或商用请按协议联系邮箱）。官方唯一免费发布源为 GitHub Releases，请警惕第三方二次打包或收费倒卖。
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
