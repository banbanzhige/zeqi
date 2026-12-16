'use client'

import { useEffect, useId, useMemo, useState } from 'react'
import {
  AlertCircle,
  CheckCircle2,
  ChevronDown,
  Eye,
  EyeOff,
  KeyRound,
  Loader2,
  Lock,
  LogOut,
  ShieldAlert,
  ShieldCheck,
  Unlock,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { useAuthLock } from '@/app/components/AuthLockProvider'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import {
  DEFAULT_MAX_PASSWORD_LENGTH,
  DEFAULT_MIN_PASSWORD_LENGTH,
  changeAuthPassword,
  disableAuthLock,
  enableAuthLock,
  evaluatePasswordStrength,
} from '@/lib/auth'

type PanelAction = 'none' | 'enable' | 'change' | 'disable'

export default function AccessLockSettingsCard() {
  const { status, applyStatus, refreshStatus, lockNow, logoutAllDevices } = useAuthLock()
  const { privacyMode } = usePrivacy()
  const [activeAction, setActiveAction] = useState<PanelAction>('none')
  const [currentPassword, setCurrentPassword] = useState('')
  const [newPassword, setNewPassword] = useState('')
  const [confirmPassword, setConfirmPassword] = useState('')
  const [showPasswords, setShowPasswords] = useState(false)
  const [showResetGuide, setShowResetGuide] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [notice, setNotice] = useState<{ ok: boolean; text: string } | null>(null)

  const currentId = useId()
  const newId = useId()
  const confirmId = useId()

  const minLen = status?.minPasswordLength ?? DEFAULT_MIN_PASSWORD_LENGTH
  const maxLen = status?.maxPasswordLength ?? DEFAULT_MAX_PASSWORD_LENGTH
  const ttlDays = status?.sessionTtlDays ?? 7
  const lockFileName = status?.lockFileName || 'auth-lock.json'
  const resetFileName = status?.resetFileName || 'reset-password.txt'
  const lockEnabled = Boolean(status?.lockEnabled)
  const lockRequired = Boolean(status?.lockRequired)
  const authDisabledByEnv = Boolean(status?.authDisabledByEnv)
  const canDisableInUi = Boolean(status?.canDisableInUi)
  const activeSessions = status?.activeSessionCount ?? 0
  const showMultiDeviceControls = status?.runMode === 'SERVER' || activeSessions > 1
  const effectiveShowPasswords = showPasswords && !privacyMode

  useEffect(() => {
    if (privacyMode) {
      setShowPasswords(false)
    }
  }, [privacyMode])

  // 打开设置页或重新聚焦窗口时刷新活跃设备数，确保其他浏览器新增登录后能及时看到「下线全部设备」
  useEffect(() => {
    void refreshStatus()
    const handleFocusOrVisible = () => {
      if (document.visibilityState === 'visible') {
        void refreshStatus()
      }
    }
    window.addEventListener('focus', handleFocusOrVisible)
    document.addEventListener('visibilitychange', handleFocusOrVisible)
    return () => {
      window.removeEventListener('focus', handleFocusOrVisible)
      document.removeEventListener('visibilitychange', handleFocusOrVisible)
    }
  }, [refreshStatus])

  const strength = useMemo(
    () => evaluatePasswordStrength(newPassword, minLen, maxLen),
    [newPassword, minLen, maxLen]
  )

  const resetForm = (nextAction: PanelAction = 'none') => {
    setActiveAction(nextAction)
    setCurrentPassword('')
    setNewPassword('')
    setConfirmPassword('')
    setShowPasswords(false)
    setNotice(null)
  }

  const handleEnableSubmit = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault()
    if (submitting) return
    setNotice(null)
    if (!strength.valid) {
      setNotice({ ok: false, text: strength.hint })
      return
    }
    if (newPassword !== confirmPassword) {
      setNotice({ ok: false, text: '两次输入的新密码不一致' })
      return
    }
    setSubmitting(true)
    try {
      const resp = await enableAuthLock(newPassword, true)
      if (resp.success && resp.data) {
        applyStatus(resp.data, { broadcast: true })
        resetForm('none')
        setNotice({ ok: true, text: resp.message || '已开启访问密码锁' })
      } else {
        setNotice({ ok: false, text: resp.message || '开启访问密码锁失败' })
      }
    } catch {
      setNotice({ ok: false, text: '网络连接异常，开启失败' })
    } finally {
      setSubmitting(false)
    }
  }

  const handleChangeSubmit = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault()
    if (submitting) return
    setNotice(null)
    if (!currentPassword) {
      setNotice({ ok: false, text: '请输入当前访问密码' })
      return
    }
    if (!strength.valid) {
      setNotice({ ok: false, text: strength.hint })
      return
    }
    if (newPassword !== confirmPassword) {
      setNotice({ ok: false, text: '两次输入的新密码不一致' })
      return
    }
    setSubmitting(true)
    try {
      // 不覆盖 rememberMe，由后端保持当前会话原有的临时或 7 天持久登录偏好
      const resp = await changeAuthPassword(currentPassword, newPassword)
      if (resp.success && resp.data) {
        applyStatus(resp.data)
        resetForm('none')
        setNotice({ ok: true, text: resp.message || '密码已更新，其他设备需重新登录' })
      } else {
        setNotice({ ok: false, text: resp.message || '修改密码失败' })
      }
    } catch {
      setNotice({ ok: false, text: '网络连接异常，修改密码失败' })
    } finally {
      setSubmitting(false)
    }
  }

  const handleDisableSubmit = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault()
    if (submitting) return
    setNotice(null)
    if (!currentPassword) {
      setNotice({ ok: false, text: '请先输入当前访问密码以确认关闭' })
      return
    }
    setSubmitting(true)
    try {
      const resp = await disableAuthLock(currentPassword)
      if (resp.success && resp.data) {
        applyStatus(resp.data, { broadcast: true })
        resetForm('none')
        setNotice({ ok: true, text: resp.message || '已关闭访问密码锁' })
      } else {
        setNotice({ ok: false, text: resp.message || '关闭密码锁失败' })
      }
    } catch {
      setNotice({ ok: false, text: '网络连接异常，关闭密码锁失败' })
    } finally {
      setSubmitting(false)
    }
  }

  const handleLogoutAll = async () => {
    if (submitting) return
    setSubmitting(true)
    setNotice(null)
    try {
      await logoutAllDevices()
    } finally {
      setSubmitting(false)
    }
  }

  const strengthBarColor =
    strength.score === 3
      ? 'bg-emerald-500'
      : strength.score === 2
        ? 'bg-primary'
        : strength.score === 1
          ? 'bg-amber-500'
          : 'bg-border'

  return (
    <Card>
      <CardHeader className="pb-3">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <CardTitle className="flex items-center gap-2 text-base">
            <Lock className={`h-4 w-4 ${lockEnabled ? 'text-emerald-600 dark:text-emerald-400' : 'text-primary'}`} />
            <span>访问密码锁</span>
            <span className="text-xs font-normal text-muted-foreground">
              全端通用 · 防他人翻看与局域网未授权访问
            </span>
          </CardTitle>
          <div className="flex items-center gap-2">
            {authDisabledByEnv ? (
              <span className="rounded-full bg-amber-500/15 px-2.5 py-0.5 text-[11px] font-medium text-amber-700 dark:text-amber-300">
                环境变量已关闭
              </span>
            ) : lockEnabled ? (
              <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/15 px-2.5 py-0.5 text-[11px] font-medium text-emerald-700 dark:text-emerald-300">
                <ShieldCheck className="h-3 w-3" />
                已开启{lockRequired ? '（服务端必选）' : ''}
              </span>
            ) : (
              <span className="rounded-full bg-slate-200/75 dark:bg-white/10 px-2.5 py-0.5 text-[11px] font-medium text-muted-foreground">
                未开启（本机免密）
              </span>
            )}
          </div>
        </div>
      </CardHeader>

      <CardContent className="space-y-3.5 text-xs text-muted-foreground leading-6">
        {authDisabledByEnv ? (
          <div className="rounded-xl border border-amber-500/35 bg-amber-500/[0.08] p-3.5 flex items-start gap-2.5 text-amber-900 dark:text-amber-200">
            <ShieldAlert className="h-4 w-4 shrink-0 mt-0.5" />
            <div className="space-y-1">
              <div className="font-semibold">当前已通过环境变量 ZEQI_AUTH_MODE=off 关闭内置密码锁</div>
              <p className="text-[11.5px] opacity-90">
                仅建议在你已经在前端反向代理（如 Authelia / Cloudflare Access / Nginx Basic Auth）配置强身份认证或纯可信内网时使用；如需重新启用内置密码锁，请移除该环境变量并重启服务。
              </p>
            </div>
          </div>
        ) : lockEnabled ? (
          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-3.5 space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="space-y-0.5">
                <div className="text-foreground font-medium">
                  已启用密码保护（勾选记住时 {ttlDays} 天免重复输入）
                </div>
                <p className="text-[11.5px]">
                  {showMultiDeviceControls ? (
                    <>
                      当前活跃登录会话：
                      <span className="font-mono font-semibold text-foreground">{activeSessions}</span> 个设备。
                      {lockRequired
                        ? ' NAS / 服务端模式下，登录后全站功能（含面试与 Offer 决策台、一键体检）均完整可用。'
                        : ' 多终端或浏览器同时登录时，可随时一键下线全部设备。'}
                    </>
                  ) : (
                    '桌面端离开工位时，可随时点侧栏顶部锁图标一键锁屏。'
                  )}
                </p>
              </div>
              <div className="flex flex-wrap items-center gap-2 shrink-0">
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={submitting}
                  onClick={() => void lockNow()}
                  className="h-8 rounded-lg px-3 text-xs"
                >
                  <Lock className="mr-1.5 h-3.5 w-3.5" />
                  立即锁屏
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={submitting}
                  onClick={() => resetForm(activeAction === 'change' ? 'none' : 'change')}
                  className="h-8 rounded-lg px-3 text-xs"
                >
                  <KeyRound className="mr-1.5 h-3.5 w-3.5" />
                  修改密码
                </Button>
                {showMultiDeviceControls && (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={submitting}
                    onClick={() => void handleLogoutAll()}
                    className="h-8 rounded-lg px-3 text-xs"
                  >
                    <LogOut className="mr-1.5 h-3.5 w-3.5" />
                    下线全部设备
                  </Button>
                )}
                {canDisableInUi && (
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    disabled={submitting}
                    onClick={() => resetForm(activeAction === 'disable' ? 'none' : 'disable')}
                    className="h-8 rounded-lg px-3 text-xs text-muted-foreground hover:text-rose-600 dark:hover:text-rose-400"
                  >
                    <Unlock className="mr-1.5 h-3.5 w-3.5" />
                    关闭密码锁
                  </Button>
                )}
              </div>
            </div>
          </div>
        ) : (
          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-3.5 flex flex-wrap items-center justify-between gap-3">
            <div className="space-y-0.5 max-w-2xl">
              <div className="text-foreground font-medium">
                当前为本机免密模式，按需可手动开启访问密码
              </div>
              <p className="text-[11.5px]">
                如果你在公司电脑或多人共用设备上使用择栖，可以手动开启 {minLen} 位以上访问密码锁；忘密时直接删除本地数据目录下的{' '}
                <code className="font-mono text-[11px] text-foreground">{lockFileName}</code> 重启即可无损解除，不会丢失任何求职数据。
              </p>
            </div>
            <Button
              type="button"
              size="sm"
              onClick={() => resetForm(activeAction === 'enable' ? 'none' : 'enable')}
              className="h-8 rounded-lg px-3.5 text-xs shrink-0"
            >
              <Lock className="mr-1.5 h-3.5 w-3.5" />
              {activeAction === 'enable' ? '收起设置' : '开启访问密码锁'}
            </Button>
          </div>
        )}

        {/* 展开表单：开启 / 修改 / 关闭 */}
        {activeAction === 'enable' && (
          <form
            onSubmit={(e) => void handleEnableSubmit(e)}
            className="rounded-xl border border-primary/25 bg-primary/[0.03] p-4 space-y-3"
          >
            <div className="flex items-center justify-between">
              <span className="text-xs font-semibold text-foreground">
                设置访问密码（{minLen}–{maxLen} 位）
              </span>
              <button
                type="button"
                disabled={privacyMode}
                onClick={() => {
                  if (!privacyMode) setShowPasswords((v) => !v)
                }}
                title={privacyMode ? '隐私模式（Alt+P）已开启，禁止显示明文密码' : undefined}
                className="inline-flex items-center gap-1 text-[11px] text-muted-foreground hover:text-foreground cursor-pointer disabled:opacity-45 disabled:cursor-not-allowed"
              >
                {effectiveShowPasswords ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
                <span>
                  {privacyMode ? '隐私模式禁显明文' : effectiveShowPasswords ? '隐藏输入' : '显示明文'}
                </span>
              </button>
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <div className="space-y-1">
                <label htmlFor={newId} className="block text-[11.5px] font-medium text-foreground">
                  新访问密码
                </label>
                <input
                  id={newId}
                  type={effectiveShowPasswords ? 'text' : 'password'}
                  value={newPassword}
                  onChange={(e) => setNewPassword(e.target.value)}
                  autoComplete="new-password"
                  minLength={minLen}
                  maxLength={maxLen}
                  placeholder={`至少 ${minLen} 位字符`}
                  className="w-full h-9 rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-primary/25 focus:border-primary"
                />
              </div>
              <div className="space-y-1">
                <label htmlFor={confirmId} className="block text-[11.5px] font-medium text-foreground">
                  确认新密码
                </label>
                <input
                  id={confirmId}
                  type={effectiveShowPasswords ? 'text' : 'password'}
                  value={confirmPassword}
                  onChange={(e) => setConfirmPassword(e.target.value)}
                  autoComplete="new-password"
                  minLength={minLen}
                  maxLength={maxLen}
                  placeholder="再次输入以确认"
                  className="w-full h-9 rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-primary/25 focus:border-primary"
                />
              </div>
            </div>

            <div className="space-y-1">
              <div className="flex items-center gap-1.5">
                {[1, 2, 3].map((step) => (
                  <span
                    key={step}
                    className={`h-1 flex-1 rounded-full ${strength.score >= step ? strengthBarColor : 'bg-muted'}`}
                  />
                ))}
                {strength.label && <span className="text-[11px] font-medium text-muted-foreground">{strength.label}</span>}
              </div>
              <p className="text-[11px] text-muted-foreground">{strength.hint}</p>
            </div>

            <div className="flex items-center justify-end gap-2 pt-1">
              <Button type="button" size="sm" variant="ghost" onClick={() => resetForm('none')} className="h-8 text-xs">
                取消
              </Button>
              <Button type="submit" size="sm" disabled={submitting} className="h-8 text-xs px-4">
                {submitting && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                确认开启
              </Button>
            </div>
          </form>
        )}

        {activeAction === 'change' && (
          <form
            onSubmit={(e) => void handleChangeSubmit(e)}
            className="rounded-xl border border-primary/25 bg-primary/[0.03] p-4 space-y-3"
          >
            <div className="flex items-center justify-between">
              <span className="text-xs font-semibold text-foreground">
                修改访问密码（修改后其他设备需重新登录）
              </span>
              <button
                type="button"
                disabled={privacyMode}
                onClick={() => {
                  if (!privacyMode) setShowPasswords((v) => !v)
                }}
                title={privacyMode ? '隐私模式（Alt+P）已开启，禁止显示明文密码' : undefined}
                className="inline-flex items-center gap-1 text-[11px] text-muted-foreground hover:text-foreground cursor-pointer disabled:opacity-45 disabled:cursor-not-allowed"
              >
                {effectiveShowPasswords ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
                <span>
                  {privacyMode ? '隐私模式禁显明文' : effectiveShowPasswords ? '隐藏输入' : '显示明文'}
                </span>
              </button>
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
              <div className="space-y-1">
                <label htmlFor={currentId} className="block text-[11.5px] font-medium text-foreground">
                  当前密码
                </label>
                <input
                  id={currentId}
                  type={effectiveShowPasswords ? 'text' : 'password'}
                  value={currentPassword}
                  onChange={(e) => setCurrentPassword(e.target.value)}
                  autoComplete="current-password"
                  placeholder="输入当前密码"
                  className="w-full h-9 rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-primary/25 focus:border-primary"
                />
              </div>
              <div className="space-y-1">
                <label htmlFor={newId} className="block text-[11.5px] font-medium text-foreground">
                  新密码（{minLen}–{maxLen} 位）
                </label>
                <input
                  id={newId}
                  type={effectiveShowPasswords ? 'text' : 'password'}
                  value={newPassword}
                  onChange={(e) => setNewPassword(e.target.value)}
                  autoComplete="new-password"
                  minLength={minLen}
                  maxLength={maxLen}
                  placeholder={`至少 ${minLen} 位字符`}
                  className="w-full h-9 rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-primary/25 focus:border-primary"
                />
              </div>
              <div className="space-y-1">
                <label htmlFor={confirmId} className="block text-[11.5px] font-medium text-foreground">
                  确认新密码
                </label>
                <input
                  id={confirmId}
                  type={effectiveShowPasswords ? 'text' : 'password'}
                  value={confirmPassword}
                  onChange={(e) => setConfirmPassword(e.target.value)}
                  autoComplete="new-password"
                  minLength={minLen}
                  maxLength={maxLen}
                  placeholder="再次输入新密码"
                  className="w-full h-9 rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-primary/25 focus:border-primary"
                />
              </div>
            </div>

            <div className="space-y-1">
              <div className="flex items-center gap-1.5">
                {[1, 2, 3].map((step) => (
                  <span
                    key={step}
                    className={`h-1 flex-1 rounded-full ${strength.score >= step ? strengthBarColor : 'bg-muted'}`}
                  />
                ))}
                {strength.label && <span className="text-[11px] font-medium text-muted-foreground">{strength.label}</span>}
              </div>
              <p className="text-[11px] text-muted-foreground">{strength.hint}</p>
            </div>

            <div className="flex items-center justify-end gap-2 pt-1">
              <Button type="button" size="sm" variant="ghost" onClick={() => resetForm('none')} className="h-8 text-xs">
                取消
              </Button>
              <Button type="submit" size="sm" disabled={submitting} className="h-8 text-xs px-4">
                {submitting && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                保存新密码
              </Button>
            </div>
          </form>
        )}

        {activeAction === 'disable' && canDisableInUi && (
          <form
            onSubmit={(e) => void handleDisableSubmit(e)}
            className="rounded-xl border border-rose-500/25 bg-rose-500/[0.04] p-4 space-y-3"
          >
            <div className="text-xs font-semibold text-foreground">
              确认关闭访问密码锁（验证当前密码后恢复本机免密访问）
            </div>
            <div className="flex flex-wrap items-center gap-2.5">
              <input
                type={effectiveShowPasswords ? 'text' : 'password'}
                value={currentPassword}
                onChange={(e) => setCurrentPassword(e.target.value)}
                autoComplete="current-password"
                aria-label="当前访问密码"
                placeholder="请输入当前密码确认关闭"
                className="flex-1 min-w-[200px] h-9 rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-rose-500/25 focus:border-rose-500/60"
              />
              <Button type="button" size="sm" variant="ghost" onClick={() => resetForm('none')} className="h-9 text-xs">
                取消
              </Button>
              <Button type="submit" size="sm" variant="destructive" disabled={submitting} className="h-9 text-xs px-4">
                {submitting && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
                确认关闭
              </Button>
            </div>
          </form>
        )}

        {notice && (
          <div
            role={notice.ok ? 'status' : 'alert'}
            className={`flex items-center gap-2 rounded-xl border px-3.5 py-2 text-xs ${
              notice.ok
                ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                : 'border-rose-500/30 bg-rose-500/10 text-rose-700 dark:text-rose-200'
            }`}
          >
            {notice.ok ? <CheckCircle2 className="h-3.5 w-3.5 shrink-0" /> : <AlertCircle className="h-3.5 w-3.5 shrink-0" />}
            <span>{notice.text}</span>
          </div>
        )}

        {/* 本地无损重置指引 */}
        <div>
          <button
            type="button"
            onClick={() => setShowResetGuide((v) => !v)}
            aria-expanded={showResetGuide}
            className="inline-flex items-center gap-1 text-[11.5px] font-medium text-muted-foreground hover:text-primary transition-colors cursor-pointer"
          >
            <span>本地手动修改 / 重置密码说明（忘密绝不丢数据）</span>
            <ChevronDown
              className={`h-3.5 w-3.5 transition-transform duration-200 ${showResetGuide ? 'rotate-180' : ''}`}
            />
          </button>

          {showResetGuide && (
            <div className="mt-2 rounded-xl border border-border/70 bg-muted/30 dark:bg-white/[0.02] p-3.5 space-y-1.5 text-[11.5px] leading-5">
              <p>
                密码哈希独立保存在数据目录下的 <code className="font-mono text-[11px] text-foreground">{lockFileName}</code>
                （与业务数据库 <code className="font-mono text-[11px] text-foreground">zeqi.db</code> 物理分离）：
              </p>
              <ul className="list-disc pl-4 space-y-1">
                <li>
                  <span className="font-medium text-foreground">删文件重置</span>：删除{' '}
                  <code className="font-mono text-[11px] text-foreground">{lockFileName}</code> 并重启择栖，桌面端恢复免密，NAS 端生成新初始化口令并回到首次设密。
                </li>
                <li>
                  <span className="font-medium text-foreground">放文件改密</span>：在数据目录新建{' '}
                  <code className="font-mono text-[11px] text-foreground">{resetFileName}</code>
                  ，首行写新密码（至少 {minLen} 位）或留空表示关闭，重启生效后自动销毁该明文文件。
                </li>
                <li>
                  <span className="font-medium text-foreground">NAS 环境变量</span>：修改{' '}
                  <code className="font-mono text-[11px] text-foreground">ZEQI_ACCESS_PASSWORD</code> 或设{' '}
                  <code className="font-mono text-[11px] text-foreground">ZEQI_RESET_PASSWORD=true</code> 重启容器即可。
                </li>
              </ul>
            </div>
          )}
        </div>
      </CardContent>
    </Card>
  )
}
