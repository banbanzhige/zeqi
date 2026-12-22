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
}
