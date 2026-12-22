use std::fs::{self, File};
use std::io;
use std::path::{Component, Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::Serialize;

pub(super) fn verified_roots(work: &Path, data: &Path) -> Result<(PathBuf, PathBuf), String> {
    assert_plain_path(work)?;
    assert_plain_path(data)?;
    let work = fs::canonicalize(work).map_err(|e| format!("无法解析安装目录: {e}"))?;
    let data = fs::canonicalize(data).map_err(|e| format!("无法解析数据目录: {e}"))?;
    if data != work.join("data") {
        return Err("更新数据目录不在当前便携安装内".into());
    }
    Ok((work, data))
}

/// 校验 macOS 包外覆层根（`.../ZeQi/overlay`）与数据根（`.../ZeQi/data`）：
/// - 二者必须为同一支撑父目录下的直接兄弟目录（保证同卷原子重命名且物理隔离）；
/// - 允许首次热更前 `overlay` 尚不存在（按需校验父目录后创建）；
/// - 严禁 `overlay`、`data` 或支撑目录包含符号链接，或落入已签名 `.app` 包内。
pub(super) fn verified_overlay_roots(
    overlay: &Path,
    data: &Path,
    bundle_root: Option<&Path>,
    create_overlay_if_missing: bool,
) -> Result<(PathBuf, PathBuf), String> {
    assert_plain_path(data)?;
    assert_plain_path(overlay)?;
    let Some(data_parent) = data.parent() else {
        return Err("更新数据目录缺少有效父目录".into());
    };
    let Some(overlay_parent) = overlay.parent() else {
        return Err("覆层目录缺少有效父目录".into());
    };
    if data.file_name().and_then(|s| s.to_str()) != Some("data")
        || overlay.file_name().and_then(|s| s.to_str()) != Some("overlay")
    {
        return Err("macOS 热更新要求 data 与 overlay 目录命名固定且相互隔离".into());
    }
    assert_plain_path(data_parent)?;
    assert_plain_path(overlay_parent)?;
    let data_canon = fs::canonicalize(data).map_err(|e| format!("无法解析数据目录: {e}"))?;
    let support_canon =
        fs::canonicalize(data_parent).map_err(|e| format!("无法解析应用支撑目录: {e}"))?;
    let overlay_parent_canon =
        fs::canonicalize(overlay_parent).map_err(|e| format!("无法解析覆层父目录: {e}"))?;
    if support_canon != overlay_parent_canon || data_canon != support_canon.join("data") {
        return Err("覆层目录必须与数据目录位于同一应用支撑目录的同级位置".into());
    }
    let overlay_expected = support_canon.join("overlay");
    if let Some(bundle) = bundle_root {
        let bundle_canon = fs::canonicalize(bundle).unwrap_or_else(|_| bundle.to_path_buf());
        if data_canon.starts_with(&bundle_canon)
            || overlay_expected.starts_with(&bundle_canon)
            || support_canon.starts_with(&bundle_canon)
        {
            return Err("拒绝将更新数据或覆层目录落入已签名的 .app 应用包内".into());
        }
    }
    if present(&overlay_expected)? {
        assert_plain_path(&overlay_expected)?;
        if !overlay_expected.is_dir() {
            return Err("覆层目标路径已存在但不是普通目录".into());
        }
        let overlay_canon =
            fs::canonicalize(&overlay_expected).map_err(|e| format!("无法解析覆层目录: {e}"))?;
        if overlay_canon != overlay_expected {
            return Err("覆层目录路径包含未预期的重定向".into());
        }
        return Ok((overlay_canon, data_canon));
    }
    if create_overlay_if_missing {
        fs::create_dir(&overlay_expected).map_err(|e| format!("创建包外覆层目录失败: {e}"))?;
        let overlay_canon =
            fs::canonicalize(&overlay_expected).map_err(|e| format!("无法解析新建覆层目录: {e}"))?;
        if overlay_canon != overlay_expected {
            return Err("新建覆层目录路径包含未预期的重定向".into());
        }
        return Ok((overlay_canon, data_canon));
    }
    Ok((overlay_expected, data_canon))
}

pub(super) fn present(path: &Path) -> Result<bool, String> {
    match fs::symlink_metadata(path) {
        Ok(_) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e.to_string()),
    }
}

pub(super) fn remove_file_if_present(path: &Path) -> Result<(), String> {
    assert_plain_path(path)?;
    match fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(format!("删除 {} 失败: {e}", path.display())),
    }
}

pub(super) fn remove_tree_if_present(path: &Path) -> Result<(), String> {
    assert_plain_path(path)?;
    if present(path)? {
        assert_plain_tree(path)?;
        fs::remove_dir_all(path).map_err(|e| format!("清理 {} 失败: {e}", path.display()))?;
    }
    Ok(())
}

pub(super) fn copy_synced(from: &Path, to: &Path) -> Result<(), String> {
    assert_plain_path(from)?;
    assert_plain_path(to)?;
    let mut input = File::open(from).map_err(|e| e.to_string())?;
    let mut output = File::create_new(to).map_err(|e| e.to_string())?;
    io::copy(&mut input, &mut output).map_err(|e| e.to_string())?;
    output.sync_all().map_err(|e| e.to_string())
}

pub(super) fn rename_with_retry(from: &Path, to: &Path) -> io::Result<()> {
    let mut last_err = None;
    for attempt in 0..20 {
        match durable_rename(from, to) {
            Ok(()) => return Ok(()),
            Err(e) => {
                last_err = Some(e);
                if attempt < 19 {
                    std::thread::sleep(Duration::from_millis(150));
                }
            }
        }
    }
    Err(last_err.unwrap_or_else(|| io::Error::other("rename failed")))
}

#[cfg(windows)]
pub(super) fn durable_rename(from: &Path, to: &Path) -> io::Result<()> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Storage::FileSystem::{
        MoveFileExW, MOVEFILE_REPLACE_EXISTING, MOVEFILE_WRITE_THROUGH,
    };
    let wide = |p: &Path| {
        p.as_os_str()
            .encode_wide()
            .chain(std::iter::once(0))
            .collect::<Vec<_>>()
    };
    // 不允许跨盘复制。事务目录与应用文件位于同一便携安装。
    let result = unsafe {
        MoveFileExW(
            wide(from).as_ptr(),
            wide(to).as_ptr(),
            MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH,
        )
    };
    if result == 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

#[cfg(not(windows))]
pub(super) fn durable_rename(from: &Path, to: &Path) -> io::Result<()> {
    fs::rename(from, to)?;
    if let Some(parent) = to.parent() {
        File::open(parent)?.sync_all()?;
    }
    if let Some(parent) = from.parent().filter(|p| Some(*p) != to.parent()) {
        File::open(parent)?.sync_all()?;
    }
    Ok(())
}

pub(super) fn write_json_durable(path: &Path, value: &impl Serialize) -> Result<(), String> {
    assert_plain_path(path)?;
    let tmp = path.with_extension(format!("{}.tmp", new_nonce()));
    let result = (|| {
        let mut file = File::create_new(&tmp).map_err(|e| e.to_string())?;
        serde_json::to_writer_pretty(&mut file, value).map_err(|e| e.to_string())?;
        file.sync_all().map_err(|e| e.to_string())?;
        drop(file);
        rename_with_retry(&tmp, path).map_err(|e| e.to_string())
    })();
    if result.is_err() {
        let _ = remove_file_if_present(&tmp);
    }
    result
}

pub(super) fn new_nonce() -> String {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    format!("{now}-{}", std::process::id())
}

pub(super) fn sanitize_relative_path(raw: &str) -> Result<PathBuf, String> {
    let normalized = raw.trim().replace('\\', "/");
    let p = Path::new(&normalized);
    let mut clean = PathBuf::new();
    for comp in p.components() {
        match comp {
            Component::Normal(seg) => clean.push(seg),
            Component::CurDir => {}
            _ => return Err(format!("拒绝非法相对路径: {raw}")),
        }
    }
    if clean.as_os_str().is_empty() {
        return Err("相对路径不能为空".into());
    }
    Ok(clean)
}

pub(crate) fn assert_plain_path(path: &Path) -> Result<(), String> {
    let ancestors: Vec<_> = path.ancestors().collect();
    for ancestor in ancestors.into_iter().rev() {
        match fs::symlink_metadata(ancestor) {
            Ok(meta) if is_link_or_reparse(ancestor, &meta) => {
                return Err(format!(
                    "拒绝含符号链接或重解析点的路径: {}",
                    ancestor.display()
                ));
            }
            Ok(_) => {}
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(format!("检查 {} 失败: {e}", ancestor.display())),
        }
    }
    Ok(())
}

pub(super) fn is_link_or_reparse(path: &Path, meta: &fs::Metadata) -> bool {
    if meta.file_type().is_symlink() {
        #[cfg(target_os = "macos")]
        if is_benign_macos_system_link(path) {
            return false;
        }
        return true;
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        use windows_sys::Win32::Storage::FileSystem::FILE_ATTRIBUTE_REPARSE_POINT;
        if meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
            return !windows_reparse_tag(path).is_some_and(is_benign_windows_reparse_tag);
        }
    }
    #[cfg(not(windows))]
    let _ = path;
    false
}

/// macOS 根目录下 `/var -> private/var` 与 `/tmp -> private/tmp` 为系统 SIP 只读软链。
/// 仅精确放行这两处根级系统软链，用户目录、`ZeQi/`、`data/`、`overlay/` 及其内部任意软链仍一律拒绝。
#[cfg(target_os = "macos")]
fn is_benign_macos_system_link(path: &Path) -> bool {
    let expected = match path.to_str() {
        Some("/var") => ("private/var", "/private/var"),
        Some("/tmp") => ("private/tmp", "/private/tmp"),
        _ => return false,
    };
    fs::read_link(path)
        .ok()
        .and_then(|target| target.to_str().map(str::to_string))
        .is_some_and(|t| t == expected.0 || t == expected.1)
}

/// 仅放行不会重定向路径的 Windows 系统透明标签（OneDrive / Cloud Files API 与 WOF 压缩），
/// 所有符号链接、NTFS 目录联接点（MOUNT_POINT）、应用别名与未知标签一律拒绝。
#[cfg(any(windows, test))]
pub(super) fn is_benign_windows_reparse_tag(tag: u32) -> bool {
    const IO_REPARSE_TAG_CLOUD: u32 = 0x9000_001A;
    const IO_REPARSE_TAG_CLOUD_MASK: u32 = 0x0000_F000;
    const IO_REPARSE_TAG_ONEDRIVE: u32 = 0x8000_0021;
    const IO_REPARSE_TAG_WOF: u32 = 0x8000_0017;

    (tag & !IO_REPARSE_TAG_CLOUD_MASK) == IO_REPARSE_TAG_CLOUD
        || tag == IO_REPARSE_TAG_ONEDRIVE
        || tag == IO_REPARSE_TAG_WOF
}

#[cfg(windows)]
pub(super) fn windows_reparse_tag(path: &Path) -> Option<u32> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Foundation::INVALID_HANDLE_VALUE;
    use windows_sys::Win32::Storage::FileSystem::{FindClose, FindFirstFileW, WIN32_FIND_DATAW};

    let mut wide: Vec<u16> = path.as_os_str().encode_wide().collect();
    if path.parent().is_some() {
        while matches!(wide.last(), Some(&b) if b == b'\\' as u16 || b == b'/' as u16) {
            wide.pop();
        }
    }
    if wide.is_empty() {
        return None;
    }
    wide.push(0);

    let mut data: WIN32_FIND_DATAW = unsafe { std::mem::zeroed() };
    let handle = unsafe { FindFirstFileW(wide.as_ptr(), &mut data) };
    if handle == INVALID_HANDLE_VALUE {
        return None;
    }
    unsafe {
        FindClose(handle);
    }
    Some(data.dwReserved0)
}

pub(super) fn assert_plain_tree(path: &Path) -> Result<(), String> {
    assert_plain_path(path)?;
    let mut dirs = vec![path.to_path_buf()];
    while let Some(dir) = dirs.pop() {
        for child in fs::read_dir(dir).map_err(|e| e.to_string())? {
            let child = child.map_err(|e| e.to_string())?.path();
            let meta = fs::symlink_metadata(&child).map_err(|e| e.to_string())?;
            if is_link_or_reparse(&child, &meta) {
                return Err(format!("拒绝操作含重解析点的目录: {}", child.display()));
            }
            if meta.is_dir() {
                dirs.push(child);
            }
        }
    }
    Ok(())
}

pub(super) fn assert_path_safe_under_work(work: &Path, target: &Path) -> Result<(), String> {
    if !target.starts_with(work) || target == work || target.starts_with(work.join("data")) {
        return Err(format!("更新目标越出允许的安装路径: {}", target.display()));
    }
    assert_plain_path(target)
}
