'use client'

import { useEffect, useState } from 'react'
import { createPortal } from 'react-dom'
import { Check, ShieldCheck, Trash2, UserRound, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import {
  EMPTY_LOCAL_PRINT_CONTACT,
  hasLocalPrintContact,
  loadLocalPrintContact,
  saveLocalPrintContact,
  type LocalPrintContact,
} from '@/app/boss/analysis/tailored-resume-print'

type Props = {
  open: boolean
  onClose: () => void
  onSaved?: (contact: LocalPrintContact) => void
}

/**
 * 本机导出 PDF 抬头联系方式设置弹窗：
 * - 严格仅存储在用户本机浏览器 localStorage，绝不上传服务端、绝不发给外部大模型；
 * - 所有输入字段与预览均带 privacy-mask-strong，支持全局 Alt + P 隐私遮蔽；
 * - 点击「存 PDF / 打印 A4」时自动将正文中 [已脱敏姓名]/[已脱敏手机号]/[已脱敏邮箱]/[已脱敏即时通讯账号] 还原，
 *   若正文中未含占位符则在 PDF 标题下方自动渲染一行商务抬头栏。
 */
export default function PrintContactModal({ open, onClose, onSaved }: Props) {
  if (!open || typeof document === 'undefined') return null
  return <PrintContactModalContent onClose={onClose} onSaved={onSaved} />
}

function PrintContactModalContent({
  onClose,
  onSaved,
}: {
  onClose: () => void
  onSaved?: (contact: LocalPrintContact) => void
}) {
  const [form, setForm] = useState<LocalPrintContact>(() => loadLocalPrintContact())

  useEffect(() => {
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', handleKey)
    return () => window.removeEventListener('keydown', handleKey)
  }, [onClose])

  const previewItems = [
    form.name.trim(),
    form.phone.trim() ? `电话：${form.phone.trim()}` : '',
    form.email.trim() ? `邮箱：${form.email.trim()}` : '',
    form.wechat.trim() ? `微信：${form.wechat.trim()}` : '',
    form.city.trim() ? `城市：${form.city.trim()}` : '',
  ].filter(Boolean)

  const handleSave = () => {
    const saved = saveLocalPrintContact(form)
    onSaved?.(saved)
    onClose()
  }

  const handleClear = () => {
    const cleared = saveLocalPrintContact(EMPTY_LOCAL_PRINT_CONTACT)
    setForm(cleared)
    onSaved?.(cleared)
  }

  return createPortal(
    <div
      className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 backdrop-blur-[2px] p-4 animate-in fade-in duration-150"
      role="dialog"
      aria-modal="true"
      aria-label="设置本机导出 PDF 抬头资料"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose()
      }}
    >
      <div
        className="w-full max-w-md rounded-2xl border border-border bg-card p-5 shadow-2xl space-y-4 animate-in zoom-in-95 duration-150"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-start justify-between gap-2">
          <div className="space-y-1">
            <div className="flex items-center gap-2 text-sm font-bold text-foreground">
              <UserRound className="h-4 w-4 text-primary" />
              <span>导出 PDF 抬头资料（仅存本机）</span>
            </div>
            <p className="text-[11.5px] text-muted-foreground leading-5">
              点击「存 PDF」时自动还原正文中的脱敏占位符并在抬头补齐联系方式，无需每次导出前手动重填。
            </p>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="关闭弹窗"
            className="rounded-lg p-1 text-muted-foreground hover:bg-muted hover:text-foreground cursor-pointer"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="flex items-start gap-2 rounded-xl border border-emerald-500/25 bg-emerald-500/[0.06] px-3 py-2 text-[11.5px] text-emerald-800 dark:text-emerald-300">
          <ShieldCheck className="h-4 w-4 shrink-0 mt-0.5" />
          <span>仅保存在本机浏览器缓存中，绝不上传云端、绝不发给 AI 大模型，且全程受 Alt+P 隐私遮蔽保护。</span>
        </div>

        <div className="grid grid-cols-2 gap-3 text-xs">
          <div className="space-y-1">
            <label className="text-[11px] font-medium text-muted-foreground">姓名</label>
            <Input
              value={form.name}
              onChange={(e) => setForm((p) => ({ ...p, name: e.target.value }))}
              placeholder="如：张明"
              maxLength={30}
              className="h-9 text-xs privacy-mask-strong"
            />
          </div>
          <div className="space-y-1">
            <label className="text-[11px] font-medium text-muted-foreground">手机号</label>
            <Input
              value={form.phone}
              onChange={(e) => setForm((p) => ({ ...p, phone: e.target.value }))}
              placeholder="如：138-xxxx-xxxx"
              maxLength={30}
              className="h-9 text-xs privacy-mask-strong"
            />
          </div>
          <div className="space-y-1">
            <label className="text-[11px] font-medium text-muted-foreground">联系邮箱</label>
            <Input
              value={form.email}
              onChange={(e) => setForm((p) => ({ ...p, email: e.target.value }))}
              placeholder="如：name@example.com"
              maxLength={60}
              className="h-9 text-xs privacy-mask-strong"
            />
          </div>
          <div className="space-y-1">
            <label className="text-[11px] font-medium text-muted-foreground">微信号（可选）</label>
            <Input
              value={form.wechat}
              onChange={(e) => setForm((p) => ({ ...p, wechat: e.target.value }))}
              placeholder="可选，与手机一致可留空"
              maxLength={40}
              className="h-9 text-xs privacy-mask-strong"
            />
          </div>
          <div className="col-span-2 space-y-1">
            <label className="text-[11px] font-medium text-muted-foreground">所在 / 意向城市（可选）</label>
            <Input
              value={form.city}
              onChange={(e) => setForm((p) => ({ ...p, city: e.target.value }))}
              placeholder="如：南宁 / 杭州"
              maxLength={30}
              className="h-9 text-xs privacy-mask-strong"
            />
          </div>
        </div>

        {previewItems.length > 0 && (
          <div className="rounded-xl border border-border/80 bg-muted/35 px-3 py-2 space-y-1">
            <div className="text-[10.5px] font-medium text-muted-foreground">PDF 抬头预览效果</div>
            <div className="text-xs text-foreground/90 privacy-mask-strong">
              {previewItems.join(' · ')}
            </div>
          </div>
        )}

        <div className="flex items-center justify-between gap-2 pt-1">
          {hasLocalPrintContact(form) ? (
            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={handleClear}
              className="h-8 rounded-xl text-xs text-rose-600 hover:text-rose-700 shadow-none"
            >
              <Trash2 className="mr-1 h-3.5 w-3.5" />
              清空本机抬头
            </Button>
          ) : (
            <span />
          )}

          <div className="flex items-center gap-2">
            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={onClose}
              className="h-8 rounded-xl text-xs shadow-none"
            >
              取消
            </Button>
            <Button
              type="button"
              size="sm"
              onClick={handleSave}
              className="h-8 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3.5 text-xs"
            >
              <Check className="mr-1 h-3.5 w-3.5" />
              保存本机抬头
            </Button>
          </div>
        </div>
      </div>
    </div>,
    document.body
  )
}
