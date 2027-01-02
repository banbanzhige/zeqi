'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import {
  AlertTriangle,
  Archive,
  CheckCircle2,
  Download,
  FileArchive,
  Loader2,
  RefreshCw,
  RotateCcw,
  ShieldAlert,
  ShieldCheck,
  Upload,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { Switch } from '@/components/ui/switch'
import {
  type BackupOverviewDto,
  type RestoreApplyDto,
  type RestoreInspectDto,
  applyBackupRestore,
  cancelBackupInspection,
  downloadBackupArchive,
  fetchBackupOverview,
  formatBackupBytes,
  inspectBackupArchive,
} from '@/lib/backup'

function formatLocalTime(iso?: string | null): string {
  if (!iso) return '-'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

function formatRunModeLabel(rawMode?: string | null): string {
  switch ((rawMode || '').toUpperCase()) {
    case 'DESKTOP':
      return '桌面端'
    case 'SERVER':
      return 'NAS / 容器服务端'
    case 'DEV':
      return '本地开发模式'
    default:
      return rawMode || '未知环境'
  }
}

export default function BackupMigrationCard({ isServerMode }: { isServerMode: boolean }) {
  const [overview, setOverview] = useState<BackupOverviewDto | null>(null)
  const [loadingOverview, setLoadingOverview] = useState(true)
  const [overviewError, setOverviewError] = useState<string | null>(null)

  const [includeSecrets, setIncludeSecrets] = useState(false)
  const [confirmSecretExportOpen, setConfirmSecretExportOpen] = useState(false)
  const [exporting, setExporting] = useState(false)
  const [exportFeedback, setExportFeedback] = useState<{
    ok: boolean
    fileName?: string
    sizeText?: string
    text: string
  } | null>(null)

  const fileInputRef = useRef<HTMLInputElement | null>(null)
  const [selectedFileName, setSelectedFileName] = useState<string | null>(null)
  const [inspecting, setInspecting] = useState(false)
  const [inspectError, setInspectError] = useState<string | null>(null)
  const [inspected, setInspected] = useState<RestoreInspectDto | null>(null)
  const inspectedTokenRef = useRef<string | null>(null)
  inspectedTokenRef.current = inspected?.inspectToken ?? null

  const [confirmRestoreOpen, setConfirmRestoreOpen] = useState(false)
  const [restoring, setRestoring] = useState(false)
  const [cancellingInspect, setCancellingInspect] = useState(false)
  const [restoreResult, setRestoreResult] = useState<RestoreApplyDto | null>(null)
  const [restoreError, setRestoreError] = useState<string | null>(null)

  const loadOverview = useCallback(async () => {
    setLoadingOverview(true)
    setOverviewError(null)
    try {
      const data = await fetchBackupOverview()
      setOverview(data)
      setInspected((prev) => (prev ? { ...prev, busyReason: data.busyReason } : prev))
    } catch (err) {
      setOverviewError(err instanceof Error ? err.message : '读取本机数据概览失败')
    } finally {
      setLoadingOverview(false)
    }
  }, [])

  useEffect(() => {
    void loadOverview()
  }, [loadOverview])

  const restartPending = Boolean(overview?.restartRequiredPending || restoreResult?.restartRecommended)
  const rollbackIncomplete = Boolean(overview?.rollbackIncompletePendingRecovery)
  const effectiveBusyReason = overview ? overview.busyReason : inspected?.busyReason ?? null

  const executeExport = async (withSecrets: boolean) => {
    if (exporting || restoring || restartPending || rollbackIncomplete) return
    setExporting(true)
    setExportFeedback(null)
    try {
      const res = await downloadBackupArchive(withSecrets)
      setExportFeedback({
        ok: true,
        fileName: res.fileName,
        sizeText: formatBackupBytes(res.sizeBytes),
        text: withSecrets
          ? '包含 AI 与推送配置密钥，请妥善保管离线文件并在迁移后及时删除。'
          : '已自动剥离 API Key、自定义请求头、推送密钥与平台登录态。',
      })
    } catch (err) {
      setExportFeedback({
        ok: false,
        text: err instanceof Error ? err.message : '导出备份包失败，请重试',
      })
    } finally {
      setExporting(false)
    }
  }

  const handleClickExport = () => {
    if (exporting || restoring || restartPending || rollbackIncomplete) return
    if (includeSecrets) {
      setConfirmSecretExportOpen(true)
      return
    }
    void executeExport(false)
  }

  const handleSelectZipFile = async (file?: File | null) => {
    if (!file || cancellingInspect) return
    setSelectedFileName(file.name)
    setInspecting(true)
    setInspectError(null)
    setInspected(null)
    setRestoreResult(null)
    setRestoreError(null)
    try {
      const result = await inspectBackupArchive(file)
      setInspected(result)
      setOverview((prev) => (prev ? { ...prev, busyReason: result.busyReason } : prev))
    } catch (err) {
      setInspectError(err instanceof Error ? err.message : '备份包校验失败，请确认文件完整')
    } finally {
      setInspecting(false)
      if (fileInputRef.current) {
        fileInputRef.current.value = ''
      }
    }
  }

  const handleConfirmRestore = async () => {
    if (!inspected?.inspectToken || restoring) return
    setConfirmRestoreOpen(false)
    setRestoring(true)
    setRestoreError(null)
    setRestoreResult(null)
    try {
      const res = await applyBackupRestore(inspected.inspectToken)
      setRestoreResult(res)
      setInspected(null)
      setSelectedFileName(null)
      await loadOverview()
    } catch (err) {
      setRestoreError(err instanceof Error ? err.message : '恢复备份包失败')
      await loadOverview()
    } finally {
      setRestoring(false)
    }
  }

  return (
    <Card className="border-border/80 bg-card/85 shadow-sm">
      <CardHeader className="pb-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <CardTitle className="flex items-center gap-2 text-base">
            <Archive className="h-4 w-4 text-primary" />
            <span>数据备份与跨端迁移</span>
            <span className="rounded-full bg-primary/10 px-2 py-0.5 text-[10.5px] font-medium text-primary">
              Windows / macOS / NAS Docker 互通
            </span>
          </CardTitle>
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={loadingOverview}
            onClick={() => void loadOverview()}
            className="h-7 px-2.5 text-xs"
          >
            <RefreshCw className={`mr-1 h-3 w-3 ${loadingOverview ? 'animate-spin' : ''}`} />
            刷新概览
          </Button>
        </div>
        <p className="text-xs text-muted-foreground leading-5 mt-1">
          换电脑、重装系统或迁移至家庭 NAS 容器时，一键导出包含岗位数据库、简历原件与一手情报截图的标准 ZIP 迁徙包；恢复前自动在本地保留一份完整回滚副本，失败自动还原不损原库。
        </p>
      </CardHeader>

      <CardContent className="space-y-4">
        {/* 自动回滚未完整完成时的冻结保护与自救恢复提示（不阻断用户直接上传回滚包恢复） */}
        {rollbackIncomplete && (
          <div
            role="alert"
            className="flex items-start gap-2.5 rounded-xl border border-rose-500/45 bg-rose-500/12 px-3.5 py-3 text-xs text-rose-900 dark:text-rose-200"
          >
            <ShieldAlert className="h-4 w-4 shrink-0 mt-0.5" />
            <div className="space-y-1 leading-5">
              <div className="font-semibold">上次恢复自动回滚未能完整完成 · 后台已保持冻结保护</div>
              <p>
                为避免数据库与附件不一致时继续写入脏数据，后台采集、投递、简报与 AI 研判已保持冻结并暂停导出。
                {overview?.rollbackIncompleteBackupPath ? (
                  <>
                    恢复前自动留存的完整回滚副本位于{' '}
                    <code className="font-mono font-semibold privacy-mask-strong">
                      {overview.rollbackIncompleteBackupPath}
                    </code>
                    。
                  </>
                ) : null}
              </p>
              <p>
                恢复步骤：1）直接点击下方「选择备份 ZIP 文件」上传上述回滚副本再次执行恢复；2）若无法在线恢复，请先停止择栖并用该回滚副本手动覆盖数据目录后重启。
              </p>
            </div>
          </div>
        )}

        {/* 恢复后待重启持久化提示（刷新页面不丢失） */}
        {overview?.restartRequiredPending && (
          <div
            role="status"
            className="flex items-start gap-2.5 rounded-xl border border-amber-500/40 bg-amber-500/12 px-3.5 py-3 text-xs text-amber-900 dark:text-amber-200"
          >
            <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
            <div className="space-y-0.5 leading-5">
              <div className="font-semibold">数据已恢复完成，等待重启生效</div>
              <p>
                为防止内存里的旧配置覆盖刚恢复的新数据，后台采集与分析任务已自动暂停。
                {isServerMode
                  ? '请在 NAS / Docker 容器管理面板重启择栖容器（或执行 docker compose restart），重启后即可恢复正常使用。'
                  : '请先完全关闭并重新打开择栖桌面应用，重启后即可恢复正常使用。'}
              </p>
            </div>
          </div>
        )}

        {/* 当前数据概览 */}
        {overviewError ? (
          <div role="alert" className="rounded-xl border border-amber-500/30 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-800 dark:text-amber-200 privacy-mask">
            {overviewError}
          </div>
        ) : (
          <div className="grid grid-cols-2 sm:grid-cols-4 gap-2.5">
            <div className="rounded-xl border border-border/70 bg-background/70 px-3 py-2.5">
              <div className="text-[11px] text-muted-foreground">核心业务库</div>
              <div className="mt-0.5 text-sm font-semibold tabular-nums text-foreground privacy-mask">
                {overview ? formatBackupBytes(overview.dbSizeBytes) : '加载中…'}
              </div>
            </div>
            <div className="rounded-xl border border-border/70 bg-background/70 px-3 py-2.5">
              <div className="text-[11px] text-muted-foreground">简历母版 / 图片简历</div>
              <div className="mt-0.5 text-sm font-semibold tabular-nums text-foreground privacy-mask">
                {overview ? `${overview.resumeFileCount} / ${overview.bossResumeFileCount} 份` : '加载中…'}
              </div>
            </div>
            <div className="rounded-xl border border-border/70 bg-background/70 px-3 py-2.5">
              <div className="text-[11px] text-muted-foreground">一手情报截图</div>
              <div className="mt-0.5 text-sm font-semibold tabular-nums text-foreground privacy-mask">
                {overview ? `${overview.intelImageFileCount} 张` : '加载中…'}
              </div>
            </div>
            <div className="rounded-xl border border-border/70 bg-background/70 px-3 py-2.5">
              <div className="text-[11px] text-muted-foreground">预计备份体积</div>
              <div className="mt-0.5 text-sm font-semibold tabular-nums text-foreground privacy-mask">
                {overview ? formatBackupBytes(overview.totalEstimatedBytes) : '加载中…'}
              </div>
            </div>
          </div>
        )}

        {overview && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-border/60 bg-muted/35 px-3.5 py-2 text-[11.5px] text-muted-foreground">
            <span>
              当前数据根目录：<code className="font-mono text-foreground/85 privacy-mask-strong">{overview.dataRootDisplay}</code>
            </span>
            <span>
              自动回滚目录：<code className="font-mono text-foreground/85 privacy-mask-strong">{overview.backupDirDisplay}</code>
            </span>
          </div>
        )}

        {/* 区块一：一键安全热备导出 */}
        <div className="rounded-xl border border-border/80 bg-background/60 p-4 space-y-3">
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div className="space-y-1 min-w-0 flex-1">
              <div className="flex items-center gap-1.5 text-sm font-semibold text-foreground">
                <Download className="h-4 w-4 text-primary shrink-0" />
                <span>导出跨端迁徙包（ZIP）</span>
              </div>
              <p className="text-xs text-muted-foreground leading-5">
                采用在线一致性热备，无需停止服务即可安全打包数据库、简历原件与一手情报截图；永不打包浏览器登录目录与访问密码锁文件。
              </p>
            </div>
            <Button
              type="button"
              size="sm"
              disabled={exporting || restoring || restartPending || rollbackIncomplete}
              onClick={handleClickExport}
              className="h-9 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground shrink-0"
            >
              {exporting ? (
                <>
                  <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                  正在热备打包…
                </>
              ) : (
                <>
                  <Download className="mr-1.5 h-3.5 w-3.5" />
                  一键导出备份包
                </>
              )}
            </Button>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] px-3 py-2.5">
            <div className="space-y-0.5 min-w-0 flex-1">
              <div className="flex flex-wrap items-center gap-1.5 text-xs font-medium text-foreground">
                <span>同时保留 AI 与推送配置密钥（仅限本人离线迁移）</span>
                {!includeSecrets && (
                  <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/12 px-2 py-0.5 text-[10px] font-medium text-emerald-700 dark:text-emerald-300">
                    <ShieldCheck className="h-3 w-3" />
                    当前默认安全脱敏
                  </span>
                )}
              </div>
              <p className="text-[11px] text-muted-foreground leading-4">
                默认关闭：自动清空 AI API Key、自定义请求头、推送密钥、高德 Key、代理密码及平台 Cookie 并清理残留片段；开启后仍不会打包浏览器登录态与密码锁。
              </p>
            </div>
            <Switch
              checked={includeSecrets}
              disabled={exporting || restoring || restartPending || rollbackIncomplete}
              onCheckedChange={setIncludeSecrets}
              aria-label="同时保留 AI 与推送配置密钥"
            />
          </div>

          {includeSecrets && (
            <div className="flex items-start gap-2 rounded-lg border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-800 dark:text-amber-200">
              <ShieldAlert className="h-4 w-4 shrink-0 mt-0.5" />
              <span>
                已选择保留 AI API Key 与推送密钥：导出的压缩包仅限本人离线存放与换机迁移，切勿上传至公开网盘或发给他人；点击导出时需再次确认。
              </span>
            </div>
          )}

          {exportFeedback && (
            <div
              role="status"
              className={`flex items-start gap-2 rounded-lg border px-3 py-2 text-xs ${
                exportFeedback.ok
                  ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300'
                  : 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-300'
              }`}
            >
              {exportFeedback.ok ? (
                <CheckCircle2 className="h-4 w-4 shrink-0 mt-0.5" />
              ) : (
                <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
              )}
              {exportFeedback.ok && exportFeedback.fileName ? (
                <span className="break-all">
                  已导出迁徙包{' '}
                  <code className="font-mono privacy-mask-strong">{exportFeedback.fileName}</code>
                  {exportFeedback.sizeText ? `（${exportFeedback.sizeText}）` : ''}，{exportFeedback.text}
                </span>
              ) : (
                <span className="privacy-mask break-all">{exportFeedback.text}</span>
              )}
            </div>
          )}
        </div>

        {/* 区块二：两步式安全恢复 */}
        <div className="rounded-xl border border-border/80 bg-background/60 p-4 space-y-3">
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div className="space-y-1 min-w-0 flex-1">
              <div className="flex items-center gap-1.5 text-sm font-semibold text-foreground">
                <Upload className="h-4 w-4 text-primary shrink-0" />
                <span>从迁徙包校验并恢复</span>
              </div>
              <p className="text-xs text-muted-foreground leading-5">
                采用「先只读校验摘要，再二次确认恢复」两步流程。覆盖前会自动把当前数据热备为回滚包，不会破坏本机访问密码锁。
              </p>
            </div>
            <div>
              <input
                ref={fileInputRef}
                type="file"
                accept=".zip,application/zip"
                className="hidden"
                onChange={(e) => void handleSelectZipFile(e.target.files?.[0])}
              />
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={inspecting || restoring || restartPending || cancellingInspect}
                onClick={() => fileInputRef.current?.click()}
                className="h-9 px-3.5 text-xs shrink-0"
              >
                {inspecting ? (
                  <>
                    <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                    正在校验包完整性…
                  </>
                ) : (
                  <>
                    <FileArchive className="mr-1.5 h-3.5 w-3.5" />
                    选择备份 ZIP 文件
                  </>
                )}
              </Button>
            </div>
          </div>

          {inspectError && (
            <div role="alert" className="flex items-start gap-2 rounded-lg border border-rose-500/35 bg-rose-500/10 px-3 py-2.5 text-xs text-rose-700 dark:text-rose-300">
              <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
              <div className="space-y-0.5">
                <div className="font-semibold">
                  校验未通过{selectedFileName ? <span className="ml-1 font-normal privacy-mask-strong">（{selectedFileName}）</span> : null}
                </div>
                <p className="privacy-mask break-all">{inspectError}</p>
              </div>
            </div>
          )}

          {inspected && (
            <div className="rounded-xl border border-primary/30 bg-primary/[0.04] p-3.5 space-y-3 text-xs">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="inline-flex items-center gap-1 font-semibold text-foreground">
                    <CheckCircle2 className="h-4 w-4 text-emerald-600 dark:text-emerald-400" />
                    备份包校验通过
                  </span>
                  {selectedFileName && (
                    <span className="font-mono text-[11px] text-muted-foreground privacy-mask-strong">{selectedFileName}</span>
                  )}
                </div>
                <span
                  className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium ${
                    inspected.versionCompatible
                      ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                      : 'bg-amber-500/15 text-amber-800 dark:text-amber-300'
                  }`}
                >
                  {inspected.versionCompatible
                    ? `版本兼容（v${inspected.appVersion} -> v${inspected.currentAppVersion}）`
                    : `来源版本较新（v${inspected.appVersion}）`}
                </span>
              </div>

              <div className="grid grid-cols-2 sm:grid-cols-4 gap-2 text-[11.5px]">
                <div className="rounded-lg border border-border/60 bg-background/80 px-2.5 py-1.5">
                  <div className="text-muted-foreground">导出时间</div>
                  <div className="font-medium text-foreground tabular-nums">{formatLocalTime(inspected.exportedAt)}</div>
                </div>
                <div className="rounded-lg border border-border/60 bg-background/80 px-2.5 py-1.5">
                  <div className="text-muted-foreground">来源环境</div>
                  <div className="font-medium text-foreground truncate">
                    {inspected.sourceOs} · {formatRunModeLabel(inspected.sourceRunMode)}
                  </div>
                </div>
                <div className="rounded-lg border border-border/60 bg-background/80 px-2.5 py-1.5">
                  <div className="text-muted-foreground">岗位 / 方向 / 跟踪</div>
                  <div className="font-medium text-foreground tabular-nums privacy-mask">
                    {inspected.tableRowSummary.jobsCount} / {inspected.tableRowSummary.tracksCount} / {inspected.tableRowSummary.trackerCount}
                  </div>
                </div>
                <div className="rounded-lg border border-border/60 bg-background/80 px-2.5 py-1.5">
                  <div className="text-muted-foreground">包内文件 / 总大小</div>
                  <div className="font-medium text-foreground tabular-nums privacy-mask">
                    {inspected.fileCount} 项 · {formatBackupBytes(inspected.totalSizeBytes)}
                  </div>
                </div>
              </div>

              <div className="text-[11.5px] text-muted-foreground privacy-mask">
                包含简历档案 {inspected.tableRowSummary.resumesCount} 条（原件 {inspected.resumeFileCount} 份、图片简历 {inspected.bossResumeFileCount} 份）、一手情报 {inspected.tableRowSummary.intelLogsCount} 条（截图 {inspected.intelImageFileCount} 张）；
                密钥状态：<strong className="text-foreground">{inspected.includeSecrets ? '含 AI 与推送密钥' : '安全脱敏包（无密钥）'}</strong>
              </div>

              {(inspected.warnings.length > 0 || Boolean(effectiveBusyReason)) && (
                <ul className="space-y-1 rounded-lg border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-800 dark:text-amber-200">
                  {inspected.warnings.map((w, idx) => (
                    <li key={idx} className="leading-5">• {w}</li>
                  ))}
                  {effectiveBusyReason && (
                    <li className="leading-5">• 当前检测到后台任务正在运行：{effectiveBusyReason}</li>
                  )}
                </ul>
              )}

              <div className="flex flex-wrap items-center justify-end gap-2 pt-1">
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={restoring || exporting || cancellingInspect}
                  onClick={async () => {
                    const tokenToCancel = inspected.inspectToken
                    setCancellingInspect(true)
                    setRestoreError(null)
                    try {
                      const outcome = await cancelBackupInspection(tokenToCancel)
                      if (outcome === 'cleared') {
                        if (inspectedTokenRef.current === tokenToCancel) {
                          setInspected(null)
                          setSelectedFileName(null)
                        }
                      } else if (outcome === 'busy') {
                        setRestoreError(
                          '当前有导出或恢复任务正在占用锁，暂存文件尚未立即删除；请等待当前操作结束后再点「取消本次预检」（系统也会自动过期回收）。'
                        )
                      } else {
                        setRestoreError(
                          '取消预检请求失败（网络异常或登录态已失效），暂存状态尚未确认；请检查服务状态后重试。'
                        )
                      }
                    } finally {
                      setCancellingInspect(false)
                    }
                  }}
                  className="h-8 px-3 text-xs"
                >
                  {cancellingInspect ? '正在清理暂存…' : '取消本次预检'}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  disabled={restoring || restartPending || cancellingInspect || Boolean(effectiveBusyReason)}
                  onClick={() => {
                    setRestoreError(null)
                    setConfirmRestoreOpen(true)
                  }}
                  className="h-8 px-4 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                >
                  {restoring ? (
                    <>
                      <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                      {rollbackIncomplete ? '正在使用备份包执行自救恢复…' : '正在安全恢复并生成回滚副本…'}
                    </>
                  ) : (
                    <>
                      <RotateCcw className="mr-1.5 h-3.5 w-3.5" />
                      {rollbackIncomplete ? '确认自救覆盖恢复' : '确认覆盖恢复'}
                    </>
                  )}
                </Button>
              </div>
            </div>
          )}

          {restoreError && (
            <div role="alert" className="flex items-start gap-2 rounded-lg border border-rose-500/35 bg-rose-500/10 px-3 py-2.5 text-xs text-rose-700 dark:text-rose-300">
              <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
              <span className="privacy-mask break-all">{restoreError}</span>
            </div>
          )}

          {restoreResult?.success && (
            <div role="status" className="rounded-xl border border-emerald-500/35 bg-emerald-500/10 px-3.5 py-3 text-xs text-emerald-900 dark:text-emerald-200 space-y-1.5">
              <div className="flex items-center gap-1.5 font-semibold">
                <CheckCircle2 className="h-4 w-4 shrink-0" />
                <span>数据恢复已完成</span>
              </div>
              <p className="leading-5 break-words">{restoreResult.message}</p>
              {restoreResult.rollbackBackupPath && (
                <p className="text-[11px] opacity-90">
                  自动回滚副本路径：<code className="font-mono privacy-mask-strong">{restoreResult.rollbackBackupPath}</code>
                  {isServerMode
                    ? '（请在 NAS / 容器管理面板重启容器，或执行 docker compose restart 使全部配置刷新生效）'
                    : '（请关闭并重新打开择栖桌面应用，使全部配置与定时计划刷新生效）'}
                </p>
              )}
            </div>
          )}
        </div>

        {/* 最近自动保留的本机回滚副本 */}
        {overview && overview.recentRollbackBackups.length > 0 && (
          <div className="rounded-xl border border-border/60 bg-muted/25 px-3.5 py-2.5 space-y-1.5">
            <div className="text-[11.5px] font-medium text-foreground">
              最近自动留存的恢复前回滚副本（最多保留 5 份，位于 <code className="font-mono privacy-mask-strong">{overview.backupDirDisplay}</code>）
            </div>
            <div className="space-y-1">
              {overview.recentRollbackBackups.map((item) => (
                <div
                  key={item.fileName}
                  className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-muted-foreground"
                >
                  <code className="font-mono text-foreground/85 privacy-mask-strong">{item.fileName}</code>
                  <span className="tabular-nums">
                    {formatBackupBytes(item.sizeBytes)} · {formatLocalTime(item.createdAt)}
                  </span>
                </div>
              ))}
            </div>
          </div>
        )}
      </CardContent>

      <ConfirmDialog
        open={confirmSecretExportOpen}
        onClose={() => setConfirmSecretExportOpen(false)}
        title="确认导出包含明文密钥的备份包？"
        description="本次导出的 ZIP 将保留您的 AI 大模型 API Key、推送通道 Webhook/密钥与高德 Key（仍不包含浏览器登录态与密码锁）。请确保仅在本人可信设备间离线传输，并在迁移完成后及时删除该压缩包。"
        confirmLabel="我已了解风险，继续导出"
        cancelLabel="返回脱敏导出"
        tone="warning"
        onConfirm={() => {
          setConfirmSecretExportOpen(false)
          void executeExport(true)
        }}
      />

      <ConfirmDialog
        open={confirmRestoreOpen}
        onClose={() => {
          if (!restoring) {
            setConfirmRestoreOpen(false)
            setRestoreError(null)
          }
        }}
        title={rollbackIncomplete ? '确认执行自救恢复并覆盖当前数据？' : '确认覆盖恢复当前业务数据？'}
        description={
          inspected
            ? rollbackIncomplete
              ? (
                <>
                  {`将使用备份包（v${inspected.appVersion}，共 ${inspected.fileCount} 项文件，含 ${inspected.tableRowSummary.jobsCount} 条岗位与 ${inspected.tableRowSummary.resumesCount} 份简历档案）执行自救恢复，覆盖当前处于不完整状态的本地数据库与附件目录。本次自救会继续保护最初留存的完好回滚副本（`}
                  <code className="font-mono privacy-mask-strong">{overview?.rollbackIncompleteBackupPath || 'backups/'}</code>
                  {'），不会生成新的正式回滚包。'}
                </>
              )
              : `将使用备份包（v${inspected.appVersion}，共 ${inspected.fileCount} 项文件，含 ${inspected.tableRowSummary.jobsCount} 条岗位与 ${inspected.tableRowSummary.resumesCount} 份简历档案）覆盖当前本地数据库与附件目录。执行前系统会自动在 backups/ 目录留存当前完整数据回滚副本，若发生异常将自动回滚不损原库。`
            : '确认从已校验的备份包恢复数据？'
        }
        confirmLabel="确认覆盖并恢复"
        cancelLabel="暂不恢复"
        tone="danger"
        loading={restoring}
        loadingLabel="正在恢复数据..."
        onConfirm={() => void handleConfirmRestore()}
      />
    </Card>
  )
}
