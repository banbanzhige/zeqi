use std::path::{Path, PathBuf};
use std::process::Command;

use tauri::Url;

#[cfg(windows)]
use std::os::windows::io::AsRawHandle;
#[cfg(windows)]
use std::process::Child;

#[cfg(windows)]
pub(crate) const CREATE_NO_WINDOW: u32 = 0x0800_0000;

#[cfg(windows)]
pub(crate) struct WinJobGuard {
    handle: windows_sys::Win32::Foundation::HANDLE,
}

#[cfg(windows)]
unsafe impl Send for WinJobGuard {}
#[cfg(windows)]
unsafe impl Sync for WinJobGuard {}

#[cfg(windows)]
impl WinJobGuard {
    pub(crate) fn create() -> Option<Self> {
        use windows_sys::Win32::System::JobObjects::{
            CreateJobObjectW, JobObjectExtendedLimitInformation, SetInformationJobObject,
            JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
        };
        unsafe {
            let handle = CreateJobObjectW(std::ptr::null(), std::ptr::null());
            if handle.is_null() {
                return None;
            }
            let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = std::mem::zeroed();
            info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            let ok = SetInformationJobObject(
                handle,
                JobObjectExtendedLimitInformation,
                &info as *const _ as *const _,
                std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
            );
            if ok == 0 {
                windows_sys::Win32::Foundation::CloseHandle(handle);
                return None;
            }
            Some(Self { handle })
        }
    }

    pub(crate) fn assign(&self, child: &Child) {
        use windows_sys::Win32::System::JobObjects::AssignProcessToJobObject;
        unsafe {
            let raw = child.as_raw_handle();
            let _ = AssignProcessToJobObject(self.handle, raw as _);
        }
    }
}

#[cfg(windows)]
impl Drop for WinJobGuard {
    fn drop(&mut self) {
        unsafe {
            windows_sys::Win32::Foundation::CloseHandle(self.handle);
        }
    }
}

/// 当前可执行文件所在目录（`.app` 布局下是 `Contents/MacOS`）。
pub(crate) fn exe_dir() -> Option<PathBuf> {
    std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(PathBuf::from))
}

/// macOS 的 `.app` 把可执行文件放在 `<Name>.app/Contents/MacOS` 下。
pub(crate) fn is_app_bundle_exe_dir(exe_dir: &Path) -> bool {
    let Some(contents) = exe_dir.parent() else {
        return false;
    };
    exe_dir.file_name() == Some(std::ffi::OsStr::new("MacOS"))
        && contents.file_name() == Some(std::ffi::OsStr::new("Contents"))
        && contents
            .parent()
            .and_then(|b| b.extension())
            == Some(std::ffi::OsStr::new("app"))
}

pub(crate) fn is_running_in_app_bundle() -> bool {
    exe_dir().is_some_and(|dir| is_app_bundle_exe_dir(&dir))
}

/// 若 `exe_dir` 位于 `<Name>.app/Contents/MacOS`，返回外层 `<Name>.app` 根目录。
pub(crate) fn app_bundle_root(exe_dir: &Path) -> Option<PathBuf> {
    if !is_app_bundle_exe_dir(exe_dir) {
        return None;
    }
    exe_dir.parent().and_then(Path::parent).map(Path::to_path_buf)
}

/// 纯词法规范化路径（折叠 `.` 与 `..`），用于在不触碰文件系统的前提下做包边界判断。
fn normalize_lexical(path: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for comp in path.components() {
        match comp {
            std::path::Component::CurDir => {}
            std::path::Component::ParentDir => {
                out.pop();
            }
            other => out.push(other.as_os_str()),
        }
    }
    out
}

/// 检查目标路径是否落在已签名 `.app` 包边界之内（含词法 `..` 折叠与已存在路径的真实符号链接解析）。
pub(crate) fn is_path_inside_bundle(path: &Path, exe_dir: &Path) -> bool {
    let Some(bundle_root) = app_bundle_root(exe_dir) else {
        return false;
    };
    let lex_target = normalize_lexical(path);
    let lex_root = normalize_lexical(&bundle_root);
    if lex_target.starts_with(&lex_root) {
        return true;
    }
    if let Ok(real_root) = std::fs::canonicalize(&bundle_root) {
        let mut probe = lex_target.as_path();
        while !probe.as_os_str().is_empty() {
            if let Ok(real_probe) = std::fs::canonicalize(probe) {
                return real_probe.starts_with(&real_root);
            }
            match probe.parent() {
                Some(parent) if parent != probe => probe = parent,
                _ => break,
            }
        }
    }
    false
}

/// bundle 布局在用户目录下的应用支撑根目录（`~/Library/Application Support/ZeQi`）。
pub(crate) fn app_bundle_support_dir(home: &Path) -> PathBuf {
    normalize_lexical(home)
        .join("Library")
        .join("Application Support")
        .join("ZeQi")
}

/// bundle 布局唯一允许写入的用户数据根目录。
pub(crate) fn app_bundle_data_dir(home: &Path) -> PathBuf {
    app_bundle_support_dir(home).join("data")
}

/// bundle 布局包外只读覆层根目录（与 `data/` 同卷同级隔离，严禁落入 `.app`）。
pub(crate) fn app_bundle_overlay_dir(home: &Path) -> PathBuf {
    app_bundle_support_dir(home).join("overlay")
}

/// 探测 `.app` 是否运行在只读挂载卷（`/Volumes/`）或 Gatekeeper 随机转译目录（`/AppTranslocation/`）。
/// 覆层热更位于用户目录，在只读挂载下仍可安全工作，但可用于启动日志排查与换壳引导提示。
pub(crate) fn is_read_only_bundle_location(exe_dir: &Path) -> bool {
    let raw = normalize_lexical(exe_dir).to_string_lossy().replace('\\', "/");
    raw.starts_with("/Volumes/")
        || raw.contains("/AppTranslocation/")
        || raw.starts_with("/private/var/folders/") && raw.contains("/AppTranslocation/")
}

/// 只有非空且绝对的 `HOME` 才可用：空串或相对值会算出随当前目录漂移的落点。
pub(crate) fn usable_home_dir() -> Option<PathBuf> {
    normalize_home(std::env::var_os("HOME").as_deref())
}

fn normalize_home(raw: Option<&std::ffi::OsStr>) -> Option<PathBuf> {
    let home = PathBuf::from(raw?);
    is_usable_home(&home).then_some(home)
}

fn is_usable_home(home: &Path) -> bool {
    !home.as_os_str().is_empty() && home.is_absolute()
}

/// 桌面壳自有文件（偏好 + 启动日志）的写入根，也是后端 `ZEQI_DATA_DIR` 的同源目录。
/// `.app` 布局优先于便携 JAR 判定，必须逃出已签名包——往包内写任何文件都会作废签名密封
/// （`codesign --verify` 报 `a sealed resource is missing or invalid`）；`HOME` 缺失、
/// 相对或指向包内时宁可退到包外临时目录。
///
/// `home` 在本函数内校验，调用方无法用空串、相对值或包内路径把落点带回包内。
pub(crate) fn resolve_data_root(exe_dir: Option<&Path>, home: Option<&Path>) -> PathBuf {
    let Some(exe_dir) = exe_dir else {
        return PathBuf::from(".");
    };
    if is_app_bundle_exe_dir(exe_dir) {
        if let Some(valid_home) = home.filter(|h| is_usable_home(h)) {
            let candidate = app_bundle_data_dir(valid_home);
            if !is_path_inside_bundle(&candidate, exe_dir)
                && !is_path_inside_bundle(&candidate.join("logs"), exe_dir)
                && !is_path_inside_bundle(&candidate.join("db"), exe_dir)
            {
                return candidate;
            }
        }
        let tmp_cand = std::env::temp_dir().join("ZeQi").join("data");
        if !is_path_inside_bundle(&tmp_cand, exe_dir)
            && !is_path_inside_bundle(&tmp_cand.join("logs"), exe_dir)
        {
            return tmp_cand;
        }
        return PathBuf::from("/tmp").join("ZeQi").join("data");
    }
    if exe_dir.join("app").join("zeqi.jar").is_file() {
        return exe_dir.join("data");
    }
    exe_dir.join("data")
}

/// 同上，入参取自真实环境。
pub(crate) fn desktop_data_root() -> PathBuf {
    resolve_data_root(exe_dir().as_deref(), usable_home_dir().as_deref())
}

/// 布局识别尚未完成时的日志兜底落点。
pub(crate) fn fallback_logs_dir() -> PathBuf {
    desktop_data_root().join("logs")
}

pub(crate) fn open_path_in_os(path: &Path) -> Result<(), String> {
    #[cfg(windows)]
    {
        Command::new("explorer")
            .arg(path)
            .spawn()
            .map_err(|e| format!("无法打开目录: {e}"))?;
        Ok(())
    }
    #[cfg(target_os = "macos")]
    {
        Command::new("open")
            .arg(path)
            .spawn()
            .map_err(|e| format!("无法打开目录: {e}"))?;
        Ok(())
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        Command::new("xdg-open")
            .arg(path)
            .spawn()
            .map_err(|e| format!("无法打开目录: {e}"))?;
        Ok(())
    }
}

pub(crate) fn open_external_url(url: &str) {
    let parsed = match Url::parse(url) {
        Ok(u) if u.scheme() == "http" || u.scheme() == "https" => u,
        _ => return,
    };
    let safe_url = parsed.as_str();

    #[cfg(windows)]
    {
        use std::ffi::OsStr;
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::UI::Shell::ShellExecuteW;
        use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;

        let verb: Vec<u16> = OsStr::new("open")
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let target: Vec<u16> = OsStr::new(safe_url)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        unsafe {
            ShellExecuteW(
                std::ptr::null_mut(),
                verb.as_ptr(),
                target.as_ptr(),
                std::ptr::null(),
                std::ptr::null(),
                SW_SHOWNORMAL,
            );
        }
    }
    #[cfg(target_os = "macos")]
    {
        let _ = Command::new("open").arg(safe_url).spawn();
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        let _ = Command::new("xdg-open").arg(safe_url).spawn();
    }
}

pub(crate) const MAX_EXPORT_FILE_BYTES: usize = 10 * 1024 * 1024;
const ALLOWED_EXPORT_EXTENSIONS: &[&str] = &["md", "txt", "csv", "json"];

/// 规范化导出默认文件名：剥离目录穿越字符、控制字符与非法文件名符号，并校验扩展名白名单。
pub(crate) fn sanitize_export_filename(raw: &str) -> Result<(String, String), String> {
    let base = raw
        .trim()
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or("")
        .trim();
    let cleaned: String = base
        .chars()
        .map(|ch| {
            if ch.is_control() || matches!(ch, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*') {
                '_'
            } else {
                ch
            }
        })
        .collect();
    let trimmed = cleaned.trim().trim_start_matches('.').trim();
    if trimmed.is_empty() {
        return Err("导出文件名不能为空".into());
    }
    let ext = Path::new(trimmed)
        .extension()
        .and_then(|s| s.to_str())
        .map(|s| s.trim().to_ascii_lowercase())
        .unwrap_or_default();
    if !ALLOWED_EXPORT_EXTENSIONS.contains(&ext.as_str()) {
        return Err(format!("不支持导出 .{ext} 类型文件（仅允许 .md / .txt / .csv / .json）"));
    }
    let stem = Path::new(trimmed)
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("export")
        .trim()
        .trim_end_matches(['.', ' ']);
    let safe_stem: String = if stem.is_empty() {
        "export".to_string()
    } else {
        stem.chars().take(80).collect()
    };
    Ok((format!("{safe_stem}.{ext}"), ext))
}

fn path_slot_occupied(path: &Path) -> bool {
    match std::fs::symlink_metadata(path) {
        Ok(_) => true,
        Err(err) => err.kind() != std::io::ErrorKind::NotFound,
    }
}

fn reject_if_symlink_or_dir(path: &Path) -> Result<(), String> {
    match std::fs::symlink_metadata(path) {
        Ok(meta) if meta.file_type().is_symlink() => Err("拒绝写入符号链接路径".into()),
        Ok(meta) if meta.is_dir() => Err("目标路径是目录，无法写入文件".into()),
        Ok(_) => Ok(()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(err) => Err(format!("检查目标路径状态失败: {err}")),
    }
}

fn split_safe_filename(filename: &str) -> (String, String, String) {
    let safe_name = filename
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or("download")
        .trim()
        .trim_start_matches('.');
    let safe_name = if safe_name.is_empty() { "download" } else { safe_name };
    let path = Path::new(safe_name);
    let stem = path.file_stem().and_then(|s| s.to_str()).unwrap_or("download");
    let ext = path.extension().and_then(|s| s.to_str()).unwrap_or("");
    (safe_name.to_string(), stem.to_string(), ext.to_string())
}

fn format_numbered_name(stem: &str, ext: &str, suffix: &str) -> String {
    if ext.is_empty() {
        format!("{stem}{suffix}")
    } else {
        format!("{stem}{suffix}.{ext}")
    }
}

/// 在目标目录中构造不覆盖既有文件与悬空符号链接的唯一落盘路径（如 `foo.md` -> `foo (1).md`）。
/// 若 `1..=999` 均已被占用，自动切换至纳秒级唯一后缀，绝不回落覆盖原始文件。
pub(crate) fn unique_destination_in_dir(dir: &Path, filename: &str) -> Option<PathBuf> {
    let (safe_name, stem, ext) = split_safe_filename(filename);
    let candidate = dir.join(&safe_name);
    if !path_slot_occupied(&candidate) {
        return Some(candidate);
    }
    for idx in 1..=999 {
        let next = dir.join(format_numbered_name(&stem, &ext, &format!(" ({idx})")));
        if !path_slot_occupied(&next) {
            return Some(next);
        }
    }
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let pid = std::process::id();
    for attempt in 0..32u32 {
        let suffix = if attempt == 0 {
            format!("-{pid}-{nanos}")
        } else {
            format!("-{pid}-{nanos}-{attempt}")
        };
        let next = dir.join(format_numbered_name(&stem, &ext, &suffix));
        if !path_slot_occupied(&next) {
            return Some(next);
        }
    }
    None
}

/// 为 WebView 原生 `on_download` 事件规范化保存路径（兼容 Windows WebView2 与 macOS WKWebView 相对文件名）。
pub(crate) fn resolve_download_destination(
    download_dir: Option<&Path>,
    suggested: &Path,
) -> Option<PathBuf> {
    let file_name = suggested.file_name()?.to_str()?.trim();
    if file_name.is_empty() {
        return None;
    }
    let safe_name: String = file_name
        .chars()
        .map(|ch| {
            if ch.is_control() || matches!(ch, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*') {
                '_'
            } else {
                ch
            }
        })
        .collect();
    let safe_name = safe_name.trim().trim_start_matches('.');
    if safe_name.is_empty() {
        return None;
    }
    let target_dir = download_dir
        .filter(|d| d.is_absolute())
        .map(Path::to_path_buf)
        .or_else(|| suggested.parent().filter(|p| p.is_absolute()).map(Path::to_path_buf))?;
    if exe_dir().is_some_and(|ed| is_path_inside_bundle(&target_dir, &ed)) {
        return None;
    }
    let _ = std::fs::create_dir_all(&target_dir);
    unique_destination_in_dir(&target_dir, safe_name)
}

pub(crate) enum ExportSaveTarget {
    /// 用户在系统「另存为」对话框中主动选定的路径（普通文件可安全替换，绝不跟随符号链接）。
    Explicit(PathBuf),
    /// 无原生对话框时自动落盘到目录并采用 `create_new` 原子不覆盖重试（Windows/macOS 走原生对话框，仅在 Linux 路径与单测构造）。
    #[allow(dead_code)]
    AutoUnique {
        dir: PathBuf,
        file_name: String,
        expected_ext: String,
    },
}

fn validate_export_target_path(chosen: &Path, expected_ext: &str) -> Result<PathBuf, String> {
    if !chosen.is_absolute() {
        return Err("保存路径无效".into());
    }
    let mut final_path = chosen.to_path_buf();
    let chosen_ext = final_path
        .extension()
        .and_then(|s| s.to_str())
        .map(|s| s.trim().to_ascii_lowercase())
        .unwrap_or_default();
    if chosen_ext.is_empty() {
        final_path.set_extension(expected_ext);
    } else if !ALLOWED_EXPORT_EXTENSIONS.contains(&chosen_ext.as_str()) {
        return Err(format!(
            "仅允许保存为 .md / .txt / .csv / .json 文件，不支持 .{chosen_ext}"
        ));
    }
    if exe_dir().is_some_and(|ed| is_path_inside_bundle(&final_path, &ed)) {
        return Err("不允许将导出文件写入应用程序包内部".into());
    }
    reject_if_symlink_or_dir(&final_path)?;
    Ok(final_path)
}

#[cfg(windows)]
fn build_windows_save_filter(ext: &str) -> Vec<u16> {
    let (label, pattern) = match ext {
        "md" => ("Markdown 文档 (*.md)", "*.md"),
        "csv" => ("CSV 表格 (*.csv)", "*.csv"),
        "json" => ("JSON 文件 (*.json)", "*.json"),
        _ => ("文本文档 (*.txt)", "*.txt"),
    };
    let mut out = Vec::new();
    for segment in [label, pattern, "所有文件 (*.*)", "*.*"] {
        out.extend(segment.encode_utf16());
        out.push(0);
    }
    out.push(0);
    out
}

/// 打开系统原生「另存为」对话框并返回用户选择的落盘目标；用户取消返回 `Ok(None)`。
pub(crate) fn pick_export_save_path(
    default_name: &str,
    expected_ext: &str,
    initial_dir: Option<&Path>,
) -> Result<Option<ExportSaveTarget>, String> {
    #[cfg(windows)]
    {
        use std::ffi::{OsStr, OsString};
        use std::os::windows::ffi::{OsStrExt, OsStringExt};
        use windows_sys::Win32::UI::Controls::Dialogs::{
            CommDlgExtendedError, GetSaveFileNameW, OFN_EXPLORER, OFN_NOCHANGEDIR,
            OFN_OVERWRITEPROMPT, OFN_PATHMUSTEXIST, OPENFILENAMEW,
        };

        let mut file_buf = vec![0u16; 4096];
        let initial_name: Vec<u16> = OsStr::new(default_name).encode_wide().collect();
        let copy_len = initial_name.len().min(file_buf.len() - 1);
        file_buf[..copy_len].copy_from_slice(&initial_name[..copy_len]);

        let filter = build_windows_save_filter(expected_ext);
        let def_ext: Vec<u16> = OsStr::new(expected_ext)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let title: Vec<u16> = OsStr::new("保存导出文件")
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let init_dir_wide: Option<Vec<u16>> = initial_dir.filter(|d| d.is_dir()).map(|d| {
            d.as_os_str()
                .encode_wide()
                .chain(std::iter::once(0))
                .collect()
        });

        let mut ofn: OPENFILENAMEW = unsafe { std::mem::zeroed() };
        ofn.lStructSize = std::mem::size_of::<OPENFILENAMEW>() as u32;
        ofn.hwndOwner = std::ptr::null_mut();
        ofn.lpstrFilter = filter.as_ptr();
        ofn.nFilterIndex = 1;
        ofn.lpstrFile = file_buf.as_mut_ptr();
        ofn.nMaxFile = file_buf.len() as u32;
        ofn.lpstrInitialDir = init_dir_wide
            .as_ref()
            .map_or(std::ptr::null(), |v| v.as_ptr());
        ofn.lpstrTitle = title.as_ptr();
        ofn.lpstrDefExt = def_ext.as_ptr();
        ofn.Flags = OFN_EXPLORER | OFN_OVERWRITEPROMPT | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR;

        let accepted = unsafe { GetSaveFileNameW(&mut ofn) };
        if accepted == 0 {
            let err_code = unsafe { CommDlgExtendedError() };
            if err_code == 0 {
                return Ok(None);
            }
            return Err(format!("打开系统保存对话框失败（错误码 0x{err_code:X}）"));
        }
        let end = file_buf.iter().position(|&c| c == 0).unwrap_or(file_buf.len());
        let chosen = PathBuf::from(OsString::from_wide(&file_buf[..end]));
        return Ok(Some(ExportSaveTarget::Explicit(validate_export_target_path(
            &chosen,
            expected_ext,
        )?)));
    }

    #[cfg(target_os = "macos")]
    {
        let output = Command::new("osascript")
            .arg("-e")
            .arg("on run argv")
            .arg("-e")
            .arg("set fn to item 1 of argv")
            .arg("-e")
            .arg("POSIX path of (choose file name with prompt \"保存导出文件\" default name fn default location (path to downloads folder))")
            .arg("-e")
            .arg("end run")
            .arg("--")
            .arg(default_name)
            .output()
            .map_err(|e| format!("无法打开系统保存对话框: {e}"))?;
        if !output.status.success() {
            let stderr = String::from_utf8_lossy(&output.stderr);
            if stderr.contains("-128") || stderr.to_ascii_lowercase().contains("cancel") {
                return Ok(None);
            }
            return Err(format!("打开系统保存对话框失败: {}", stderr.trim()));
        }
        let raw_path = String::from_utf8_lossy(&output.stdout).trim().to_string();
        if raw_path.is_empty() {
            return Ok(None);
        }
        return Ok(Some(ExportSaveTarget::Explicit(validate_export_target_path(
            Path::new(&raw_path),
            expected_ext,
        )?)));
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    {
        let dir = initial_dir
            .filter(|d| d.is_absolute())
            .map(Path::to_path_buf)
            .or_else(|| usable_home_dir().map(|h| h.join("Downloads")))
            .unwrap_or_else(std::env::temp_dir);
        if exe_dir().is_some_and(|ed| is_path_inside_bundle(&dir, &ed)) {
            return Err("不允许将导出文件写入应用程序包内部".into());
        }
        Ok(Some(ExportSaveTarget::AutoUnique {
            dir,
            file_name: default_name.to_string(),
            expected_ext: expected_ext.to_string(),
        }))
    }
}

/// 按选定的保存目标落盘导出文本并返回最终落盘路径。
pub(crate) fn save_export_target(
    target: ExportSaveTarget,
    content: &str,
) -> Result<PathBuf, String> {
    match target {
        ExportSaveTarget::Explicit(path) => {
            write_exported_text_file(&path, content)?;
            Ok(path)
        }
        ExportSaveTarget::AutoUnique {
            dir,
            file_name,
            expected_ext,
        } => write_exported_text_file_unique(&dir, &file_name, &expected_ext, content),
    }
}

/// 在目标目录中使用 `create_new(true)` 原子创建不覆盖文件：
/// 拒绝跟随符号链接（含悬空符号链接），在竞态重名（AlreadyExists）下自动顺延新文件名，绝不覆盖原文件。
pub(crate) fn write_exported_text_file_unique(
    dir: &Path,
    filename: &str,
    expected_ext: &str,
    content: &str,
) -> Result<PathBuf, String> {
    use std::io::Write;

    if content.len() > MAX_EXPORT_FILE_BYTES {
        return Err("导出内容超过 10MB 上限".into());
    }
    std::fs::create_dir_all(dir).map_err(|e| format!("无法准备目标目录: {e}"))?;
    let (safe_name, stem, ext) = split_safe_filename(filename);

    let try_create = |candidate: PathBuf| -> Result<Option<PathBuf>, String> {
        if path_slot_occupied(&candidate) {
            return Ok(None);
        }
        let validated = validate_export_target_path(&candidate, expected_ext)?;
        match std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&validated)
        {
            Ok(mut file) => {
                if let Err(err) = file
                    .write_all(content.as_bytes())
                    .and_then(|_| file.flush())
                {
                    drop(file);
                    let _ = std::fs::remove_file(&validated);
                    return Err(format!("写入文件失败: {err}"));
                }
                Ok(Some(validated))
            }
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => Ok(None),
            Err(err) => Err(format!("写入文件失败: {err}")),
        }
    };

    if let Some(saved) = try_create(dir.join(&safe_name))? {
        return Ok(saved);
    }
    for idx in 1..=999 {
        let next = dir.join(format_numbered_name(&stem, &ext, &format!(" ({idx})")));
        if let Some(saved) = try_create(next)? {
            return Ok(saved);
        }
    }
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let pid = std::process::id();
    for attempt in 0..32u32 {
        let suffix = if attempt == 0 {
            format!("-{pid}-{nanos}")
        } else {
            format!("-{pid}-{nanos}-{attempt}")
        };
        let next = dir.join(format_numbered_name(&stem, &ext, &suffix));
        if let Some(saved) = try_create(next)? {
            return Ok(saved);
        }
    }
    Err("目标目录同名导出文件过多，无法生成不覆盖的新文件名".into())
}

pub(crate) fn write_exported_text_file(target: &Path, content: &str) -> Result<(), String> {
    use std::io::Write;

    if content.len() > MAX_EXPORT_FILE_BYTES {
        return Err("导出内容超过 10MB 上限".into());
    }
    reject_if_symlink_or_dir(target)?;
    let parent = target
        .parent()
        .ok_or_else(|| "保存路径缺少父目录".to_string())?;
    std::fs::create_dir_all(parent).map_err(|e| format!("无法准备目标目录: {e}"))?;

    // 新文件优先通过 create_new(true) 原子创建，既避免竞态也绝不跟随悬空符号链接
    match std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(target)
    {
        Ok(mut file) => {
            if let Err(err) = file
                .write_all(content.as_bytes())
                .and_then(|_| file.flush())
            {
                drop(file);
                let _ = std::fs::remove_file(target);
                return Err(format!("写入文件失败: {err}"));
            }
            return Ok(());
        }
        Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {}
        Err(err) => return Err(format!("写入文件失败: {err}")),
    }

    // 目标已存在（用户在系统「另存为」已明确确认覆盖普通文件）：再次拒绝符号链接，
    // 先以 create_new(true) 落盘到同目录临时文件，再原子替换目标目录项。
    reject_if_symlink_or_dir(target)?;
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let pid = std::process::id();
    let mut tmp_path = None;
    let mut tmp_file = None;
    for attempt in 0..32u32 {
        let candidate = parent.join(format!(".zeqi-export-{pid}-{nanos}-{attempt}.tmp"));
        match std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&candidate)
        {
            Ok(file) => {
                tmp_path = Some(candidate);
                tmp_file = Some(file);
                break;
            }
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(err) => return Err(format!("创建临时导出文件失败: {err}")),
        }
    }
    let (tmp_path, mut tmp_file) = match (tmp_path, tmp_file) {
        (Some(p), Some(f)) => (p, f),
        _ => return Err("无法创建临时导出文件".into()),
    };
    if let Err(err) = tmp_file
        .write_all(content.as_bytes())
        .and_then(|_| tmp_file.flush())
    {
        drop(tmp_file);
        let _ = std::fs::remove_file(&tmp_path);
        return Err(format!("写入临时导出文件失败: {err}"));
    }
    drop(tmp_file);

    if let Err(err) = reject_if_symlink_or_dir(target) {
        let _ = std::fs::remove_file(&tmp_path);
        return Err(err);
    }
    if let Err(err) = replace_file_atomically(&tmp_path, target) {
        let _ = std::fs::remove_file(&tmp_path);
        return Err(err);
    }
    Ok(())
}

fn replace_file_atomically(tmp: &Path, target: &Path) -> Result<(), String> {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::Storage::FileSystem::{MoveFileExW, MOVEFILE_REPLACE_EXISTING};

        let src: Vec<u16> = tmp
            .as_os_str()
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let dst: Vec<u16> = target
            .as_os_str()
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let ok = unsafe { MoveFileExW(src.as_ptr(), dst.as_ptr(), MOVEFILE_REPLACE_EXISTING) };
        if ok == 0 {
            let err = std::io::Error::last_os_error();
            return Err(format!("替换目标文件失败: {err}"));
        }
        Ok(())
    }
    #[cfg(not(windows))]
    {
        std::fs::rename(tmp, target).map_err(|e| format!("替换目标文件失败: {e}"))
    }
}

pub(crate) const WINDOWS_SHORTCUT_FILE_NAME: &str = "择栖 ZeQi.lnk";
#[cfg(windows)]
const WINDOWS_SHORTCUT_DESCRIPTION: &str = "择栖 ZeQi · AI 求职决策工作台";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum WindowsShortcutTarget {
    Desktop,
    StartMenu,
}

impl WindowsShortcutTarget {
    pub(crate) fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "desktop" => Some(Self::Desktop),
            "start_menu" => Some(Self::StartMenu),
            _ => None,
        }
    }

    pub(crate) fn as_str(self) -> &'static str {
        match self {
            Self::Desktop => "desktop",
            Self::StartMenu => "start_menu",
        }
    }
}

#[derive(Clone, Debug, serde::Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub(crate) struct WindowsShortcutStatus {
    pub supported: bool,
    pub desktop_exists: bool,
    pub desktop_points_here: bool,
    pub start_menu_exists: bool,
    pub start_menu_points_here: bool,
}

impl WindowsShortcutStatus {
    pub(crate) fn unsupported() -> Self {
        Self {
            supported: false,
            desktop_exists: false,
            desktop_points_here: false,
            start_menu_exists: false,
            start_menu_points_here: false,
        }
    }
}

#[derive(Clone, Debug, serde::Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CreateWindowsShortcutResult {
    pub target: String,
    pub file_name: String,
    pub created: bool,
    pub status: WindowsShortcutStatus,
}

pub(crate) fn get_windows_shortcut_status() -> WindowsShortcutStatus {
    #[cfg(windows)]
    {
        win_shortcut::inspect_current_shortcuts()
    }
    #[cfg(not(windows))]
    {
        WindowsShortcutStatus::unsupported()
    }
}

pub(crate) fn create_windows_shortcut(
    target: WindowsShortcutTarget,
) -> Result<CreateWindowsShortcutResult, String> {
    #[cfg(windows)]
    {
        win_shortcut::create_shortcut_for_current_exe(target)
    }
    #[cfg(not(windows))]
    {
        let _ = target;
        Err("当前操作系统不支持创建 Windows 快捷方式".into())
    }
}

#[cfg(windows)]
mod win_shortcut {
    use std::ffi::{c_void, OsStr, OsString};
    use std::os::windows::ffi::{OsStrExt, OsStringExt};
    use std::path::{Path, PathBuf};

    use windows_sys::core::{GUID, HRESULT, PWSTR};
    use windows_sys::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_INPROC_SERVER,
        COINIT_APARTMENTTHREADED, STGM_READ,
    };
    use windows_sys::Win32::UI::Shell::{
        FOLDERID_Desktop, FOLDERID_Programs, SHChangeNotify, SHGetKnownFolderPath, ShellLink,
        SHCNE_CREATE, SHCNE_UPDATEDIR, SHCNE_UPDATEITEM, SHCNF_FLUSHNOWAIT, SHCNF_PATHW,
        SLGP_RAWPATH,
    };

    use super::{
        reject_if_symlink_or_dir, replace_file_atomically, CreateWindowsShortcutResult,
        WindowsShortcutStatus, WindowsShortcutTarget, WINDOWS_SHORTCUT_DESCRIPTION,
        WINDOWS_SHORTCUT_FILE_NAME,
    };

    const RPC_E_CHANGED_MODE: HRESULT = 0x8001_0106u32 as i32;
    const IID_ISHELL_LINK_W: GUID = GUID::from_u128(0x0002_14f9_0000_0000_c000_0000_0000_0046);
    const IID_IPERSIST_FILE: GUID = GUID::from_u128(0x0000_010b_0000_0000_c000_0000_0000_0046);

    #[repr(C)]
    struct IShellLinkWVtbl {
        query_interface: unsafe extern "system" fn(
            this: *mut IShellLinkW,
            riid: *const GUID,
            ppv: *mut *mut c_void,
        ) -> HRESULT,
        add_ref: unsafe extern "system" fn(this: *mut IShellLinkW) -> u32,
        release: unsafe extern "system" fn(this: *mut IShellLinkW) -> u32,
        get_path: unsafe extern "system" fn(
            this: *mut IShellLinkW,
            psz_file: *mut u16,
            cch: i32,
            pfd: *mut c_void,
            f_flags: u32,
        ) -> HRESULT,
        get_id_list: unsafe extern "system" fn(this: *mut IShellLinkW, ppidl: *mut *mut c_void) -> HRESULT,
        set_id_list: unsafe extern "system" fn(this: *mut IShellLinkW, pidl: *const c_void) -> HRESULT,
        get_description: unsafe extern "system" fn(this: *mut IShellLinkW, psz_name: *mut u16, cch: i32) -> HRESULT,
        set_description: unsafe extern "system" fn(this: *mut IShellLinkW, psz_name: *const u16) -> HRESULT,
        get_working_directory: unsafe extern "system" fn(this: *mut IShellLinkW, psz_dir: *mut u16, cch: i32) -> HRESULT,
        set_working_directory: unsafe extern "system" fn(this: *mut IShellLinkW, psz_dir: *const u16) -> HRESULT,
        get_arguments: unsafe extern "system" fn(this: *mut IShellLinkW, psz_args: *mut u16, cch: i32) -> HRESULT,
        set_arguments: unsafe extern "system" fn(this: *mut IShellLinkW, psz_args: *const u16) -> HRESULT,
        get_hotkey: unsafe extern "system" fn(this: *mut IShellLinkW, pw_hotkey: *mut u16) -> HRESULT,
        set_hotkey: unsafe extern "system" fn(this: *mut IShellLinkW, w_hotkey: u16) -> HRESULT,
        get_show_cmd: unsafe extern "system" fn(this: *mut IShellLinkW, pi_show_cmd: *mut i32) -> HRESULT,
        set_show_cmd: unsafe extern "system" fn(this: *mut IShellLinkW, i_show_cmd: i32) -> HRESULT,
        get_icon_location: unsafe extern "system" fn(
            this: *mut IShellLinkW,
            psz_icon_path: *mut u16,
            cch: i32,
            pi_icon: *mut i32,
        ) -> HRESULT,
        set_icon_location: unsafe extern "system" fn(
            this: *mut IShellLinkW,
            psz_icon_path: *const u16,
            i_icon: i32,
        ) -> HRESULT,
        set_relative_path: unsafe extern "system" fn(
            this: *mut IShellLinkW,
            psz_path_rel: *const u16,
            dw_reserved: u32,
        ) -> HRESULT,
        resolve: unsafe extern "system" fn(this: *mut IShellLinkW, hwnd: *mut c_void, f_flags: u32) -> HRESULT,
        set_path: unsafe extern "system" fn(this: *mut IShellLinkW, psz_file: *const u16) -> HRESULT,
    }

    #[repr(C)]
    struct IShellLinkW {
        vtbl: *const IShellLinkWVtbl,
    }

    #[repr(C)]
    struct IPersistFileVtbl {
        query_interface: unsafe extern "system" fn(
            this: *mut IPersistFile,
            riid: *const GUID,
            ppv: *mut *mut c_void,
        ) -> HRESULT,
        add_ref: unsafe extern "system" fn(this: *mut IPersistFile) -> u32,
        release: unsafe extern "system" fn(this: *mut IPersistFile) -> u32,
        get_class_id: unsafe extern "system" fn(this: *mut IPersistFile, p_class_id: *mut GUID) -> HRESULT,
        is_dirty: unsafe extern "system" fn(this: *mut IPersistFile) -> HRESULT,
        load: unsafe extern "system" fn(
            this: *mut IPersistFile,
            psz_file_name: *const u16,
            dw_mode: u32,
        ) -> HRESULT,
        save: unsafe extern "system" fn(
            this: *mut IPersistFile,
            psz_file_name: *const u16,
            f_remember: i32,
        ) -> HRESULT,
        save_completed: unsafe extern "system" fn(this: *mut IPersistFile, psz_file_name: *const u16) -> HRESULT,
        get_cur_file: unsafe extern "system" fn(this: *mut IPersistFile, ppsz_file_name: *mut *mut u16) -> HRESULT,
    }

    #[repr(C)]
    struct IPersistFile {
        vtbl: *const IPersistFileVtbl,
    }

    struct ComGuard {
        should_uninit: bool,
    }

    impl ComGuard {
        fn init() -> Result<Self, String> {
            let hr = unsafe { CoInitializeEx(std::ptr::null(), COINIT_APARTMENTTHREADED as u32) };
            if hr == 0 || hr == 1 {
                Ok(Self { should_uninit: true })
            } else if hr == RPC_E_CHANGED_MODE {
                Ok(Self { should_uninit: false })
            } else {
                Err(format!("初始化 Windows COM 失败（HRESULT 0x{:08X}）", hr as u32))
            }
        }
    }

    impl Drop for ComGuard {
        fn drop(&mut self) {
            if self.should_uninit {
                unsafe { CoUninitialize() };
            }
        }
    }

    struct ShellLinkGuard(*mut IShellLinkW);
    impl Drop for ShellLinkGuard {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    ((*(*self.0).vtbl).release)(self.0);
                }
            }
        }
    }

    struct PersistFileGuard(*mut IPersistFile);
    impl Drop for PersistFileGuard {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    ((*(*self.0).vtbl).release)(self.0);
                }
            }
        }
    }

    fn to_wide_null(s: &OsStr) -> Vec<u16> {
        s.encode_wide().chain(std::iter::once(0)).collect()
    }

    fn strip_win_extended_prefix(path: &Path) -> PathBuf {
        let raw = path.to_string_lossy();
        if let Some(unc) = raw.strip_prefix(r"\\?\UNC\") {
            return PathBuf::from(format!(r"\\{unc}"));
        }
        if let Some(local) = raw.strip_prefix(r"\\?\") {
            return PathBuf::from(local);
        }
        path.to_path_buf()
    }

    fn normalize_path_key(path: &Path) -> String {
        let resolved = std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
        let clean = strip_win_extended_prefix(&resolved);
        clean
            .to_string_lossy()
            .replace('/', "\\")
            .trim_end_matches('\\')
            .to_ascii_lowercase()
    }

    fn known_folder_path(folder_id: &GUID) -> Result<PathBuf, String> {
        let mut raw_ptr: PWSTR = std::ptr::null_mut();
        let hr = unsafe { SHGetKnownFolderPath(folder_id, 0, std::ptr::null_mut(), &mut raw_ptr) };
        if hr < 0 || raw_ptr.is_null() {
            return Err(format!("获取系统目录失败（HRESULT 0x{:08X}）", hr as u32));
        }
        let path = unsafe {
            let mut len = 0usize;
            while *raw_ptr.add(len) != 0 {
                len += 1;
            }
            let slice = std::slice::from_raw_parts(raw_ptr, len);
            let out = PathBuf::from(OsString::from_wide(slice));
            CoTaskMemFree(raw_ptr as *const c_void);
            out
        };
        if !path.is_absolute() {
            return Err("系统目录路径无效".into());
        }
        Ok(path)
    }

    fn resolve_current_exe() -> Result<PathBuf, String> {
        let raw = std::env::current_exe().map_err(|e| format!("无法定位当前程序路径: {e}"))?;
        let canonical = std::fs::canonicalize(&raw).unwrap_or(raw);
        let clean = strip_win_extended_prefix(&canonical);
        let meta = std::fs::symlink_metadata(&clean)
            .map_err(|e| format!("检查当前程序文件失败: {e}"))?;
        if !meta.is_file() || meta.file_type().is_symlink() {
            return Err("当前程序路径异常，已拒绝创建快捷方式".into());
        }
        let is_exe = clean
            .extension()
            .and_then(|s| s.to_str())
            .is_some_and(|e| e.eq_ignore_ascii_case("exe"));
        if !is_exe {
            return Err("当前可执行文件不是有效的 Windows 程序".into());
        }
        Ok(clean)
    }

    fn create_shell_link_objects() -> Result<(ShellLinkGuard, PersistFileGuard), String> {
        let mut link_raw: *mut c_void = std::ptr::null_mut();
        let hr = unsafe {
            CoCreateInstance(
                &ShellLink,
                std::ptr::null_mut(),
                CLSCTX_INPROC_SERVER,
                &IID_ISHELL_LINK_W,
                &mut link_raw,
            )
        };
        if hr < 0 || link_raw.is_null() {
            return Err(format!("创建 ShellLink 组件失败（HRESULT 0x{:08X}）", hr as u32));
        }
        let link = ShellLinkGuard(link_raw as *mut IShellLinkW);

        let mut persist_raw: *mut c_void = std::ptr::null_mut();
        let hr_qi = unsafe {
            ((*(*link.0).vtbl).query_interface)(link.0, &IID_IPERSIST_FILE, &mut persist_raw)
        };
        if hr_qi < 0 || persist_raw.is_null() {
            return Err(format!(
                "获取 IPersistFile 接口失败（HRESULT 0x{:08X}）",
                hr_qi as u32
            ));
        }
        Ok((link, PersistFileGuard(persist_raw as *mut IPersistFile)))
    }

    pub(super) fn read_shortcut_target_path(lnk_path: &Path) -> Option<PathBuf> {
        if reject_if_symlink_or_dir(lnk_path).is_err() {
            return None;
        }
        let _com = ComGuard::init().ok()?;
        let (link, persist) = create_shell_link_objects().ok()?;
        let wide_lnk = to_wide_null(lnk_path.as_os_str());
        let hr_load = unsafe { ((*(*persist.0).vtbl).load)(persist.0, wide_lnk.as_ptr(), STGM_READ) };
        if hr_load < 0 {
            return None;
        }
        let mut buf = vec![0u16; 4096];
        let mut hr_get = unsafe {
            ((*(*link.0).vtbl).get_path)(
                link.0,
                buf.as_mut_ptr(),
                buf.len() as i32,
                std::ptr::null_mut(),
                SLGP_RAWPATH as u32,
            )
        };
        let mut end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
        if hr_get < 0 || end == 0 {
            buf.fill(0);
            hr_get = unsafe {
                ((*(*link.0).vtbl).get_path)(
                    link.0,
                    buf.as_mut_ptr(),
                    buf.len() as i32,
                    std::ptr::null_mut(),
                    0,
                )
            };
            end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
        }
        if hr_get < 0 || end == 0 {
            return None;
        }
        Some(strip_win_extended_prefix(&PathBuf::from(
            OsString::from_wide(&buf[..end]),
        )))
    }

    pub(super) fn inspect_shortcut_in_dir(dir: &Path, expected_exe: &Path) -> (bool, bool) {
        let lnk_path = dir.join(WINDOWS_SHORTCUT_FILE_NAME);
        let Ok(meta) = std::fs::symlink_metadata(&lnk_path) else {
            return (false, false);
        };
        if !meta.is_file() || meta.file_type().is_symlink() {
            return (false, false);
        }
        let expected_key = normalize_path_key(expected_exe);
        let points_here = read_shortcut_target_path(&lnk_path)
            .is_some_and(|actual| normalize_path_key(&actual) == expected_key);
        (true, points_here)
    }

    pub(super) fn create_shortcut_in_dir(dir: &Path, target_exe: &Path) -> Result<PathBuf, String> {
        let clean_exe = strip_win_extended_prefix(target_exe);
        let exe_meta = std::fs::symlink_metadata(&clean_exe)
            .map_err(|e| format!("检查目标程序失败: {e}"))?;
        if !exe_meta.is_file() || exe_meta.file_type().is_symlink() {
            return Err("目标程序路径无效".into());
        }
        let work_dir = clean_exe
            .parent()
            .filter(|p| p.is_dir())
            .ok_or_else(|| "无法确定当前程序工作目录".to_string())?;

        std::fs::create_dir_all(dir).map_err(|e| format!("准备快捷方式目录失败: {e}"))?;
        if !dir.is_dir() {
            return Err("快捷方式目标目录不可用".into());
        }

        let dest = dir.join(WINDOWS_SHORTCUT_FILE_NAME);
        reject_if_symlink_or_dir(&dest)?;

        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let pid = std::process::id();
        let mut tmp_path = None;
        for attempt in 0..32u32 {
            let candidate = dir.join(format!(".zeqi-shortcut-{pid}-{nanos}-{attempt}.lnk.tmp"));
            match std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&candidate)
            {
                Ok(file) => {
                    drop(file);
                    tmp_path = Some(candidate);
                    break;
                }
                Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(err) => return Err(format!("创建快捷方式临时文件失败: {err}")),
            }
        }
        let tmp_path = tmp_path.ok_or_else(|| "无法分配快捷方式临时文件".to_string())?;

        let write_result = (|| -> Result<(), String> {
            let _com = ComGuard::init()?;
            let (link, persist) = create_shell_link_objects()?;

            let exe_wide = to_wide_null(clean_exe.as_os_str());
            let work_wide = to_wide_null(work_dir.as_os_str());
            let empty_wide = to_wide_null(OsStr::new(""));
            let desc_wide = to_wide_null(OsStr::new(WINDOWS_SHORTCUT_DESCRIPTION));
            let tmp_wide = to_wide_null(tmp_path.as_os_str());

            unsafe {
                let hr_path = ((*(*link.0).vtbl).set_path)(link.0, exe_wide.as_ptr());
                if hr_path < 0 {
                    return Err(format!("写入快捷方式程序路径失败（0x{:08X}）", hr_path as u32));
                }
                let hr_dir = ((*(*link.0).vtbl).set_working_directory)(link.0, work_wide.as_ptr());
                if hr_dir < 0 {
                    return Err(format!("写入快捷方式工作目录失败（0x{:08X}）", hr_dir as u32));
                }
                let hr_args = ((*(*link.0).vtbl).set_arguments)(link.0, empty_wide.as_ptr());
                if hr_args < 0 {
                    return Err(format!("写入快捷方式参数失败（0x{:08X}）", hr_args as u32));
                }
                let hr_desc = ((*(*link.0).vtbl).set_description)(link.0, desc_wide.as_ptr());
                if hr_desc < 0 {
                    return Err(format!("写入快捷方式说明失败（0x{:08X}）", hr_desc as u32));
                }
                let hr_icon = ((*(*link.0).vtbl).set_icon_location)(link.0, exe_wide.as_ptr(), 0);
                if hr_icon < 0 {
                    return Err(format!("写入快捷方式图标失败（0x{:08X}）", hr_icon as u32));
                }
                let hr_save = ((*(*persist.0).vtbl).save)(persist.0, tmp_wide.as_ptr(), 0);
                if hr_save < 0 {
                    return Err(format!("保存快捷方式文件失败（0x{:08X}）", hr_save as u32));
                }
            }
            Ok(())
        })();

        if let Err(err) = write_result {
            let _ = std::fs::remove_file(&tmp_path);
            return Err(err);
        }
        if let Err(err) = reject_if_symlink_or_dir(&dest) {
            let _ = std::fs::remove_file(&tmp_path);
            return Err(err);
        }
        if let Err(err) = replace_file_atomically(&tmp_path, &dest) {
            let _ = std::fs::remove_file(&tmp_path);
            return Err(err);
        }
        Ok(dest)
    }

    pub(super) fn inspect_current_shortcuts() -> WindowsShortcutStatus {
        let Ok(exe) = resolve_current_exe() else {
            return WindowsShortcutStatus::unsupported();
        };
        let (desktop_exists, desktop_points_here) = known_folder_path(&FOLDERID_Desktop)
            .map(|dir| inspect_shortcut_in_dir(&dir, &exe))
            .unwrap_or((false, false));
        let (start_menu_exists, start_menu_points_here) = known_folder_path(&FOLDERID_Programs)
            .map(|dir| inspect_shortcut_in_dir(&dir, &exe))
            .unwrap_or((false, false));
        WindowsShortcutStatus {
            supported: true,
            desktop_exists,
            desktop_points_here,
            start_menu_exists,
            start_menu_points_here,
        }
    }

    pub(super) fn notify_shell_shortcut_changed(dir: &Path, dest: &Path, existed_before: bool) {
        let dest_wide = to_wide_null(strip_win_extended_prefix(dest).as_os_str());
        let dir_wide = to_wide_null(strip_win_extended_prefix(dir).as_os_str());
        let item_event = if existed_before {
            SHCNE_UPDATEITEM
        } else {
            SHCNE_CREATE
        };
        unsafe {
            SHChangeNotify(
                item_event as i32,
                SHCNF_PATHW | SHCNF_FLUSHNOWAIT,
                dest_wide.as_ptr() as *const c_void,
                std::ptr::null(),
            );
            SHChangeNotify(
                SHCNE_UPDATEDIR as i32,
                SHCNF_PATHW | SHCNF_FLUSHNOWAIT,
                dir_wide.as_ptr() as *const c_void,
                std::ptr::null(),
            );
        }
    }

    pub(super) fn create_shortcut_for_current_exe(
        target: WindowsShortcutTarget,
    ) -> Result<CreateWindowsShortcutResult, String> {
        let exe = resolve_current_exe()?;
        let folder_id = match target {
            WindowsShortcutTarget::Desktop => &FOLDERID_Desktop,
            WindowsShortcutTarget::StartMenu => &FOLDERID_Programs,
        };
        let dir = known_folder_path(folder_id)?;
        let existed_before = std::fs::symlink_metadata(dir.join(WINDOWS_SHORTCUT_FILE_NAME)).is_ok();
        let dest = create_shortcut_in_dir(&dir, &exe)?;
        notify_shell_shortcut_changed(&dir, &dest, existed_before);
        Ok(CreateWindowsShortcutResult {
            target: target.as_str().to_string(),
            file_name: WINDOWS_SHORTCUT_FILE_NAME.to_string(),
            created: true,
            status: inspect_current_shortcuts(),
        })
    }
}

#[cfg(test)]
mod tests {
    use std::fs;

    use super::*;

    const BUNDLE_EXE: &str = "/Applications/ZeQi.app/Contents/MacOS";
    const BUNDLE_ROOT: &str = "/Applications/ZeQi.app";
    const USER_HOME: &str = "/Users/tester";

    /// 这些断言依赖「绝对路径」语义，而 Windows 上 `/Users/...` 只有根没有盘符前缀、判为
    /// 相对路径。夹具挂在 `temp_dir()` 这个平台自身的绝对根下（同一批 CI 里
    /// `bundle_without_usable_home_still_avoids_the_bundle` 对临时目录的 `is_absolute`
    /// 断言已成立），目录形状与判定逻辑都不变。
    fn abs(path: &str) -> PathBuf {
        std::env::temp_dir().join(path.trim_start_matches('/'))
    }

    #[test]
    fn bundle_data_root_moves_outside_the_signed_bundle() {
        let home = abs(USER_HOME);
        let bundle_exe = abs(BUNDLE_EXE);
        assert!(is_app_bundle_exe_dir(&bundle_exe));

        let root = resolve_data_root(Some(&bundle_exe), Some(&home));
        assert_eq!(root, home.join("Library").join("Application Support").join("ZeQi").join("data"));
        assert!(!root.starts_with(abs(BUNDLE_ROOT)));
        assert_eq!(
            resolve_data_root(Some(&bundle_exe), Some(&home)).join("logs"),
            home.join("Library").join("Application Support").join("ZeQi").join("data").join("logs")
        );
    }

    /// `HOME` 不可用时也不能写回包内：宁走临时目录，保住签名密封，也不留下相对路径。
    #[test]
    fn bundle_without_usable_home_still_avoids_the_bundle() {
        let bundle_exe = abs(BUNDLE_EXE);
        for bad_home in [
            None,
            Some(PathBuf::from("")),
            Some(PathBuf::from("relative/home")),
        ] {
            let root = resolve_data_root(Some(&bundle_exe), bad_home.as_deref());
            assert!(
                !root.starts_with(abs(BUNDLE_ROOT)),
                "HOME={bad_home:?} 时仍写进包内: {}",
                root.display()
            );
            assert!(
                root.is_absolute() && root.starts_with(std::env::temp_dir()),
                "HOME={bad_home:?} 时应退到临时目录，实际: {}",
                root.display()
            );
        }
    }

    #[test]
    fn dev_and_non_bundle_roots_stay_next_to_the_executable() {
        let home = abs(USER_HOME);
        for exe_dir in ["/repo/desktop/src-tauri/target/debug", "/opt/zeqi/Contents/MacOS"] {
            let exe_dir = abs(exe_dir);
            assert_eq!(resolve_data_root(Some(&exe_dir), Some(&home)), exe_dir.join("data"));
        }
        // 只有 MacOS 那一层算 bundle 入口，Resources 与缺 Contents 的目录形状都不算。
        for not_bundle_exe_dir in [
            "/Users/tester/Applications/ZeQi.app/Contents/Resources",
            "/opt/zeqi/MacOS",
        ] {
            assert!(
                !is_app_bundle_exe_dir(&abs(not_bundle_exe_dir)),
                "{not_bundle_exe_dir} 不应判为 bundle"
            );
        }
        assert_eq!(resolve_data_root(None, Some(&home)), PathBuf::from("."));
    }

    #[test]
    fn portable_root_keeps_the_data_dir_beside_the_jar() {
        let root = std::env::temp_dir().join(format!("zeqi-portable-root-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(root.join("app")).expect("create app dir");
        fs::write(root.join("app").join("zeqi.jar"), b"jar").expect("write jar");

        let home = abs(USER_HOME);
        assert_eq!(resolve_data_root(Some(&root), Some(&home)), root.join("data"));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn only_an_absolute_non_empty_home_is_usable() {
        assert_eq!(normalize_home(Some(std::ffi::OsStr::new(""))), None);
        assert_eq!(normalize_home(Some(std::ffi::OsStr::new("relative/home"))), None);
        let home = abs(USER_HOME);
        assert_eq!(normalize_home(Some(home.as_os_str())), Some(home));
    }

    #[test]
    fn app_bundle_takes_precedence_over_stray_portable_jar_and_blocks_in_bundle_home() {
        let tmp = std::env::temp_dir().join(format!("zeqi-hybrid-bundle-{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        let bundle_root = tmp.join("ZeQi.app");
        let exe_dir = bundle_root.join("Contents").join("MacOS");
        fs::create_dir_all(exe_dir.join("app")).expect("create stray app dir");
        fs::write(exe_dir.join("app").join("zeqi.jar"), b"stray").expect("write stray jar");

        // 即使 Contents/MacOS/app/zeqi.jar 异常存在，.app 布局仍必须优先识别并逃出包外
        let safe_home = tmp.join("user-home");
        let resolved = resolve_data_root(Some(&exe_dir), Some(&safe_home));
        assert_eq!(resolved, app_bundle_data_dir(&safe_home));
        assert!(!is_path_inside_bundle(&resolved, &exe_dir));

        // HOME 指向包内（直接或经 .. 折叠）时绝不能落回 .app 内部
        let in_bundle_home = bundle_root.join("Contents").join("Resources");
        assert!(is_path_inside_bundle(&app_bundle_data_dir(&in_bundle_home), &exe_dir));
        let escaped = resolve_data_root(Some(&exe_dir), Some(&in_bundle_home));
        assert!(!is_path_inside_bundle(&escaped, &exe_dir));

        let traversal_home = tmp.join("other").join("..").join("ZeQi.app");
        assert!(is_path_inside_bundle(&app_bundle_data_dir(&traversal_home), &exe_dir));
        let escaped_traversal = resolve_data_root(Some(&exe_dir), Some(&traversal_home));
        assert!(!is_path_inside_bundle(&escaped_traversal, &exe_dir));

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn bundle_overlay_dir_is_sibling_of_data_dir_and_outside_bundle() {
        let home = abs(USER_HOME);
        let bundle_exe = abs(BUNDLE_EXE);
        let data = app_bundle_data_dir(&home);
        let overlay = app_bundle_overlay_dir(&home);

        assert_eq!(data.parent(), overlay.parent());
        assert_ne!(data, overlay);
        assert!(!overlay.starts_with(&data));
        assert!(!data.starts_with(&overlay));
        assert!(!is_path_inside_bundle(&overlay, &bundle_exe));
        assert!(is_read_only_bundle_location(Path::new(
            "/Volumes/ZeQi/ZeQi.app/Contents/MacOS"
        )));
        assert!(is_read_only_bundle_location(Path::new(
            "/private/var/folders/xx/yy/T/AppTranslocation/ABC/d/ZeQi.app/Contents/MacOS"
        )));
        assert!(!is_read_only_bundle_location(Path::new(
            "/Applications/ZeQi.app/Contents/MacOS"
        )));
    }

    #[test]
    fn sanitize_export_filename_enforces_extension_allowlist_and_strips_traversal() {
        assert_eq!(
            sanitize_export_filename("../../定制简历:星澜*科技.md").expect("valid md"),
            ("定制简历_星澜_科技.md".to_string(), "md".to_string())
        );
        assert_eq!(
            sanitize_export_filename("jobs.CSV").expect("valid csv"),
            ("jobs.csv".to_string(), "csv".to_string())
        );
        assert!(sanitize_export_filename("evil.exe").is_err());
        assert!(sanitize_export_filename("script.ps1").is_err());
        assert!(sanitize_export_filename("noext").is_err());
        assert!(sanitize_export_filename("   ").is_err());
    }

    #[test]
    fn resolve_download_destination_normalizes_and_deduplicates_files() {
        let tmp = std::env::temp_dir().join(format!("zeqi-dl-dest-{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).expect("create dl dir");

        let first = resolve_download_destination(Some(&tmp), Path::new("定制简历.md"))
            .expect("first destination");
        assert_eq!(first, tmp.join("定制简历.md"));
        fs::write(&first, b"v1").expect("write first");

        let second = resolve_download_destination(Some(&tmp), Path::new("../dir/定制简历.md"))
            .expect("second destination");
        assert_eq!(second, tmp.join("定制简历 (1).md"));

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn unique_export_never_overwrites_past_999_collisions_and_uses_atomic_create_new() {
        let tmp = std::env::temp_dir().join(format!("zeqi-export-999-{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).expect("create dir");

        let original = tmp.join("resume.md");
        fs::write(&original, b"original-content").expect("seed base file");
        for idx in 1..=999 {
            fs::write(tmp.join(format!("resume ({idx}).md")), b"occupied").expect("seed numbered");
        }

        let unique_dest = unique_destination_in_dir(&tmp, "resume.md")
            .expect("should fall back to unique timestamp name instead of overwriting");
        assert_ne!(unique_dest, original, "绝不可回落覆盖原始文件");
        assert!(!path_slot_occupied(&unique_dest));

        let saved = save_export_target(
            ExportSaveTarget::AutoUnique {
                dir: tmp.clone(),
                file_name: "resume.md".into(),
                expected_ext: "md".into(),
            },
            "new-export",
        )
        .expect("atomic unique write should succeed past 999 collisions");
        assert_ne!(saved, original);
        assert_eq!(fs::read_to_string(&original).expect("read original"), "original-content");
        assert_eq!(fs::read_to_string(&saved).expect("read saved"), "new-export");

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn write_exported_text_file_replaces_regular_file_cleanly_and_rejects_dir_or_symlink() {
        let tmp = std::env::temp_dir().join(format!("zeqi-export-safe-{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).expect("create dir");

        // 1. 新建与安全覆盖既有普通文件，且不残留 .tmp
        let target = tmp.join("report.md");
        write_exported_text_file(&target, "v1").expect("create new file");
        assert_eq!(fs::read_to_string(&target).expect("read v1"), "v1");
        write_exported_text_file(&target, "v2-updated").expect("replace existing regular file");
        assert_eq!(fs::read_to_string(&target).expect("read v2"), "v2-updated");
        for entry in fs::read_dir(&tmp).expect("list dir") {
            let name = entry.expect("entry").file_name().to_string_lossy().to_string();
            assert!(!name.ends_with(".tmp"), "不应残留临时文件: {name}");
        }

        // 2. 拒绝写入目录路径
        let sub_dir = tmp.join("as_dir.md");
        fs::create_dir_all(&sub_dir).expect("create subdir");
        assert!(write_exported_text_file(&sub_dir, "bad").is_err());

        // 3. 符号链接与悬空符号链接防护（Windows 若无开发者模式/特权会跳过创建，POSIX 与有权限环境全量实测）
        let dangling_link = tmp.join("dangling.md");
        let missing_target = tmp.join("missing_target.md");
        #[cfg(unix)]
        let symlink_created = std::os::unix::fs::symlink(&missing_target, &dangling_link).is_ok();
        #[cfg(windows)]
        let symlink_created = std::os::windows::fs::symlink_file(&missing_target, &dangling_link).is_ok();
        if symlink_created {
            assert!(path_slot_occupied(&dangling_link), "悬空符号链接必须视为已占用");
            let dest = unique_destination_in_dir(&tmp, "dangling.md").expect("skip dangling");
            assert_eq!(dest, tmp.join("dangling (1).md"));
            assert!(
                write_exported_text_file(&dangling_link, "should-fail").is_err(),
                "必须拒绝写入悬空符号链接"
            );
            assert!(
                !missing_target.exists(),
                "拒绝写入后绝不可通过悬空符号链接创建目标文件"
            );
            let unique_saved = write_exported_text_file_unique(&tmp, "dangling.md", "md", "safe")
                .expect("unique write skips dangling symlink");
            assert_eq!(unique_saved, tmp.join("dangling (1).md"));
            assert!(!missing_target.exists());
        }

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn windows_shortcut_target_parse_only_accepts_desktop_and_start_menu() {
        assert_eq!(
            WindowsShortcutTarget::parse("desktop"),
            Some(WindowsShortcutTarget::Desktop)
        );
        assert_eq!(
            WindowsShortcutTarget::parse(" START_MENU "),
            Some(WindowsShortcutTarget::StartMenu)
        );
        for bad in ["", "   ", "startup", "../desktop", "C:\\Windows", "all"] {
            assert_eq!(WindowsShortcutTarget::parse(bad), None, "非法目标应拒绝: {bad}");
        }
    }

    #[cfg(windows)]
    #[test]
    fn windows_shortcut_creates_reads_updates_and_rejects_dir_or_symlink() {
        let tmp = std::env::temp_dir().join(format!("zeqi-win-shortcut-{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        let dir_v1 = tmp.join("v1");
        let dir_v2 = tmp.join("v2");
        let shortcut_dir = tmp.join("desktop-sim");
        fs::create_dir_all(&dir_v1).expect("create v1 dir");
        fs::create_dir_all(&dir_v2).expect("create v2 dir");
        fs::create_dir_all(&shortcut_dir).expect("create shortcut dir");

        let exe_v1 = dir_v1.join("ZeQi.exe");
        let exe_v2 = dir_v2.join("ZeQi.exe");
        fs::write(&exe_v1, b"MZ-v1").expect("write v1 exe");
        fs::write(&exe_v2, b"MZ-v2").expect("write v2 exe");

        // 1. 初始无快捷方式
        assert_eq!(
            win_shortcut::inspect_shortcut_in_dir(&shortcut_dir, &exe_v1),
            (false, false)
        );

        // 2. 创建指向 v1 的快捷方式，无临时残留，且可精确回读目标路径
        let created = win_shortcut::create_shortcut_in_dir(&shortcut_dir, &exe_v1)
            .expect("create v1 shortcut");
        assert_eq!(created, shortcut_dir.join(WINDOWS_SHORTCUT_FILE_NAME));
        assert!(created.is_file());
        for entry in fs::read_dir(&shortcut_dir).expect("list shortcut dir") {
            let name = entry.expect("entry").file_name().to_string_lossy().to_string();
            assert!(!name.ends_with(".tmp"), "不应残留临时文件: {name}");
        }
        assert_eq!(
            win_shortcut::inspect_shortcut_in_dir(&shortcut_dir, &exe_v1),
            (true, true)
        );
        // 挪动目录到 v2 后，检测应识别为“已存在但未指向当前路径”
        assert_eq!(
            win_shortcut::inspect_shortcut_in_dir(&shortcut_dir, &exe_v2),
            (true, false)
        );

        // 3. 再次创建可原地刷新为 v2 路径
        win_shortcut::create_shortcut_in_dir(&shortcut_dir, &exe_v2)
            .expect("update shortcut to v2");
        assert_eq!(
            win_shortcut::inspect_shortcut_in_dir(&shortcut_dir, &exe_v2),
            (true, true)
        );
        assert_eq!(
            win_shortcut::inspect_shortcut_in_dir(&shortcut_dir, &exe_v1),
            (true, false)
        );

        // 4. 目标路径为目录时必须拒绝覆盖
        let blocked_dir = tmp.join("blocked-desktop");
        fs::create_dir_all(blocked_dir.join(WINDOWS_SHORTCUT_FILE_NAME)).expect("create blocking dir");
        assert!(win_shortcut::create_shortcut_in_dir(&blocked_dir, &exe_v2).is_err());

        let _ = fs::remove_dir_all(&tmp);
    }
}
