import { saveExportedFileViaDesktop } from '@/lib/desktop-bridge'

export type ExportTextFileResult =
  | { ok: true; cancelled: true; method: 'desktop-dialog'; fileName: string; path: null }
  | { ok: true; cancelled: false; method: 'desktop-dialog' | 'browser-download'; fileName: string; path: string | null }
  | { ok: false; cancelled: false; method: 'desktop-dialog' | 'browser-download'; fileName: string; path: null; error: string }

function sanitizeFileName(raw: string, fallbackExt: string): string {
  const cleanExt = fallbackExt.replace(/^\.+/, '').trim().toLowerCase() || 'txt'
  const cleaned = (raw || 'export')
    .replace(/[\\/:*?"<>|\r\n]+/g, '_')
    .replace(/\s+/g, '_')
    .replace(/^\.+/, '')
    .slice(0, 80)
  const base = cleaned || 'export'
  return base.toLowerCase().endsWith(`.${cleanExt}`) ? base : `${base}.${cleanExt}`
}

/**
 * 统一文本导出助手（.md / .txt / .csv / .json）：
 * 1) Tauri 桌面端优先调起原生「另存为」对话框，彻底规避 WebView2 / WKWebView 对 blob 下载的拦截与静默失败；
 * 2) 浏览器或旧版桌面壳平滑回退 `<a download>`，并延迟 30 秒再调用 `URL.revokeObjectURL` 防止同步销毁流竞态。
 */
export async function exportTextFile(
  rawFileName: string,
  content: string,
  options: {
    mimeType: string
    fallbackExt: string
  }
): Promise<ExportTextFileResult> {
  const fileName = sanitizeFileName(rawFileName, options.fallbackExt)
  try {
    const desktopRes = await saveExportedFileViaDesktop(fileName, content)
    if (desktopRes.handled) {
      if (!desktopRes.saved) {
        return { ok: true, cancelled: true, method: 'desktop-dialog', fileName, path: null }
      }
      return {
        ok: true,
        cancelled: false,
        method: 'desktop-dialog',
        fileName: desktopRes.fileName || fileName,
        path: desktopRes.path,
      }
    }
  } catch (err) {
    return {
      ok: false,
      cancelled: false,
      method: 'desktop-dialog',
      fileName,
      path: null,
      error: err instanceof Error ? err.message : '保存文件失败，请稍后重试',
    }
  }

  try {
    const blob = new Blob([content], { type: options.mimeType })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = fileName
    a.rel = 'noopener'
    a.style.display = 'none'
    document.body.appendChild(a)
    a.click()
    a.remove()
    window.setTimeout(() => URL.revokeObjectURL(url), 30_000)
    return { ok: true, cancelled: false, method: 'browser-download', fileName, path: null }
  } catch {
    return {
      ok: false,
      cancelled: false,
      method: 'browser-download',
      fileName,
      path: null,
      error: '导出文件失败，请稍后重试或使用「复制」按钮',
    }
  }
}
