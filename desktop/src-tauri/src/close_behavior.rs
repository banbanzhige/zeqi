use std::fs;
use std::path::{Path, PathBuf};

use crate::platform::fallback_logs_dir;

/// 点击桌面端主窗口关闭按钮（×）时的行为策略。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub(crate) enum CloseBehavior {
    /// 每次弹窗询问（最小化到托盘 / 直接退出）
    Ask = 0,
    /// 直接隐藏主窗口到右下角系统托盘，保持后台任务运行
    Tray = 1,
    /// 优雅停止本地后端服务并直接退出程序
    Exit = 2,
}

impl CloseBehavior {
    pub(crate) fn parse_strict(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "ask" => Some(Self::Ask),
            "tray" => Some(Self::Tray),
            "exit" => Some(Self::Exit),
            _ => None,
        }
    }

    pub(crate) fn parse_or_default(raw: &str) -> Self {
        Self::parse_strict(raw).unwrap_or(Self::Ask)
    }

    pub(crate) const fn from_u8(val: u8) -> Self {
        match val {
            1 => Self::Tray,
            2 => Self::Exit,
            _ => Self::Ask,
        }
    }

    pub(crate) const fn as_u8(self) -> u8 {
        self as u8
    }

    pub(crate) const fn as_str(self) -> &'static str {
        match self {
            Self::Ask => "ask",
            Self::Tray => "tray",
            Self::Exit => "exit",
        }
    }

    /// 当系统托盘不可用时，所有关闭策略统一降级为直接退出，避免隐藏窗口后无托盘入口唤回或退出。
    pub(crate) const fn effective_for_tray(self, tray_available: bool) -> Self {
        if tray_available {
            self
        } else {
            Self::Exit
        }
    }
}

pub(crate) fn desktop_pref_file(file_name: &str) -> PathBuf {
    let exe_dir = std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(PathBuf::from));
    let home = std::env::var_os("HOME").map(PathBuf::from);
    resolve_pref_dir(exe_dir.as_deref(), home.as_deref()).join(file_name)
}

/// 偏好文件与后端数据目录同源。往已签名的 `.app` 内部写入任何文件都会作废签名密封
/// （`codesign --verify` 报 `a sealed resource is missing or invalid`），因此 bundle
/// 布局必须改走用户目录；便携布局沿用便携根，保证已分发的 Windows 行为不变。
fn resolve_pref_dir(exe_dir: Option<&Path>, home: Option<&Path>) -> PathBuf {
    if let Some(exe_dir) = exe_dir {
        if exe_dir.join("app").join("zeqi.jar").is_file() {
            return exe_dir.join("data");
        }
        if let Some(home) = home.filter(|_| is_app_bundle_exe_dir(exe_dir)) {
            return home
                .join("Library")
                .join("Application Support")
                .join("ZeQi")
                .join("data");
        }
    }
    fallback_pref_dir()
}

/// macOS 的 `.app` 把可执行文件放在 `<Name>.app/Contents/MacOS` 下。
fn is_app_bundle_exe_dir(exe_dir: &Path) -> bool {
    let Some(contents) = exe_dir.parent() else {
        return false;
    };
    exe_dir.file_name() == Some(std::ffi::OsStr::new("MacOS"))
        && contents.file_name() == Some(std::ffi::OsStr::new("Contents"))
        && contents.parent().and_then(|b| b.extension()) == Some(std::ffi::OsStr::new("app"))
}

fn fallback_pref_dir() -> PathBuf {
    fallback_logs_dir()
        .parent()
        .map(|p| p.to_path_buf())
        .unwrap_or_else(|| PathBuf::from("."))
}

fn close_behavior_file() -> PathBuf {
    desktop_pref_file("close-behavior.txt")
}

pub(crate) fn load_preferred_close_behavior() -> CloseBehavior {
    load_close_behavior_from(&close_behavior_file())
}

pub(crate) fn save_preferred_close_behavior(behavior: CloseBehavior) -> Result<(), String> {
    save_close_behavior_to(&close_behavior_file(), behavior)
}

fn load_close_behavior_from(path: &Path) -> CloseBehavior {
    fs::read_to_string(path)
        .map(|s| CloseBehavior::parse_or_default(&s))
        .unwrap_or(CloseBehavior::Ask)
}

fn save_close_behavior_to(path: &Path, behavior: CloseBehavior) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("无法创建配置目录: {e}"))?;
    }
    fs::write(path, behavior.as_str()).map_err(|e| format!("保存关闭行为配置失败: {e}"))
}

pub(crate) fn is_loopback_workbench_url(url: &tauri::Url) -> bool {
    let scheme = url.scheme();
    if scheme != "http" && scheme != "https" {
        return false;
    }
    matches!(url.host_str(), Some("127.0.0.1" | "localhost"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_strict_and_defaults_safely() {
        assert_eq!(CloseBehavior::parse_strict("ask"), Some(CloseBehavior::Ask));
        assert_eq!(CloseBehavior::parse_strict(" TRAY "), Some(CloseBehavior::Tray));
        assert_eq!(CloseBehavior::parse_strict("Exit"), Some(CloseBehavior::Exit));
        assert_eq!(CloseBehavior::parse_strict("invalid"), None);
        assert_eq!(CloseBehavior::parse_or_default("unknown"), CloseBehavior::Ask);
        assert_eq!(CloseBehavior::parse_or_default(""), CloseBehavior::Ask);

        for b in [CloseBehavior::Ask, CloseBehavior::Tray, CloseBehavior::Exit] {
            assert_eq!(CloseBehavior::from_u8(b.as_u8()), b);
            assert_eq!(CloseBehavior::parse_strict(b.as_str()), Some(b));
        }
    }

    #[test]
    fn round_trips_close_behavior_file() {
        let dir = std::env::temp_dir().join(format!("zeqi-close-pref-test-{}", std::process::id()));
        let file = dir.join("close-behavior.txt");
        let _ = fs::remove_dir_all(&dir);

        assert_eq!(load_close_behavior_from(&file), CloseBehavior::Ask);
        save_close_behavior_to(&file, CloseBehavior::Tray).expect("save tray");
        assert_eq!(load_close_behavior_from(&file), CloseBehavior::Tray);
        save_close_behavior_to(&file, CloseBehavior::Exit).expect("save exit");
        assert_eq!(load_close_behavior_from(&file), CloseBehavior::Exit);
        fs::write(&file, "corrupted").expect("write corrupted");
        assert_eq!(load_close_behavior_from(&file), CloseBehavior::Ask);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn app_bundle_prefs_stay_outside_the_signed_bundle() {
        let home = PathBuf::from("/Users/tester");
        let exe_dir = Path::new("/Users/tester/Applications/ZeQi.app/Contents/MacOS");
        assert!(is_app_bundle_exe_dir(exe_dir));

        let dir = resolve_pref_dir(Some(exe_dir), Some(&home));
        assert_eq!(
            dir,
            home.join("Library")
                .join("Application Support")
                .join("ZeQi")
                .join("data")
        );
        assert!(!dir.starts_with("/Users/tester/Applications/ZeQi.app"));
    }

    #[test]
    fn only_a_bundle_directory_shape_is_redirected_to_home() {
        let home = PathBuf::from("/Users/tester");
        for not_bundle in [
            "/opt/zeqi/Contents/MacOS",
            "/Users/tester/Applications/ZeQi.app/Contents/Resources",
            "/repo/desktop/src-tauri/target/debug",
        ] {
            let dir = Path::new(not_bundle);
            assert!(!is_app_bundle_exe_dir(dir), "{not_bundle} 不应判为 bundle");
            assert_eq!(resolve_pref_dir(Some(dir), Some(&home)), fallback_pref_dir());
        }
    }

    #[test]
    fn portable_root_keeps_prefs_in_the_portable_data_dir() {
        let root = std::env::temp_dir().join(format!("zeqi-pref-portable-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(root.join("app")).expect("create app dir");
        fs::write(root.join("app").join("zeqi.jar"), b"jar").expect("write jar");

        let home = PathBuf::from("/Users/tester");
        assert_eq!(resolve_pref_dir(Some(&root), Some(&home)), root.join("data"));

        let _ = fs::remove_dir_all(&root);
    }

    /// 把本测试可执行文件真正放进 `<Name>.app/Contents/MacOS` 下再跑一次子进程，
    /// 校验由 `current_exe()` 驱动的落点，而不只是校验纯函数的入参。
    #[cfg(target_os = "macos")]
    #[test]
    fn desktop_pref_file_escapes_a_bundle_at_runtime() {
        use std::os::unix::fs::PermissionsExt;

        if std::env::var_os("ZEQI_PREF_PROBE").is_some() {
            print!("{}", desktop_pref_file("window-theme.txt").display());
            return;
        }

        let base = fs::canonicalize(std::env::temp_dir())
            .unwrap_or_else(|_| std::env::temp_dir())
            .join(format!("zeqi-pref-probe-{}", std::process::id()));
        let exe_dir = base.join("ZeQi.app").join("Contents").join("MacOS");
        let home = base.join("fakehome");
        let _ = fs::remove_dir_all(&base);
        fs::create_dir_all(&exe_dir).expect("create bundle dirs");
        fs::create_dir_all(&home).expect("create fake home");

        let probe = exe_dir.join("pref_probe");
        fs::copy(std::env::current_exe().expect("current exe"), &probe).expect("copy probe");
        fs::set_permissions(&probe, fs::Permissions::from_mode(0o755)).expect("chmod probe");

        let out = std::process::Command::new(&probe)
            .arg("--exact")
            .arg("close_behavior::tests::desktop_pref_file_escapes_a_bundle_at_runtime")
            .arg("--nocapture")
            .env("ZEQI_PREF_PROBE", "1")
            .env("HOME", &home)
            .output()
            .expect("spawn probe");
        let printed = String::from_utf8_lossy(&out.stdout).to_string();
        let _ = fs::remove_dir_all(&base);

        let expected = home
            .join("Library")
            .join("Application Support")
            .join("ZeQi")
            .join("data")
            .join("window-theme.txt");
        assert!(out.status.success(), "探针子进程失败: {printed}");
        assert!(printed.contains(&expected.display().to_string()), "实际落点 {printed}");
        assert!(
            !printed.contains(&base.join("ZeQi.app").display().to_string()),
            "偏好文件仍在 bundle 内部: {printed}"
        );
    }

    #[test]
    fn recognizes_only_loopback_http_workbench_urls() {
        assert!(is_loopback_workbench_url(&tauri::Url::parse("http://127.0.0.1:9527/").unwrap()));
        assert!(is_loopback_workbench_url(&tauri::Url::parse("http://localhost:6866/env-config").unwrap()));
        assert!(!is_loopback_workbench_url(&tauri::Url::parse("tauri://localhost/index.html").unwrap()));
        assert!(!is_loopback_workbench_url(&tauri::Url::parse("http://tauri.localhost/").unwrap()));
        assert!(!is_loopback_workbench_url(&tauri::Url::parse("https://example.com/").unwrap()));
        assert!(!is_loopback_workbench_url(&tauri::Url::parse("about:blank").unwrap()));
    }

    #[test]
    fn falls_back_to_exit_when_tray_is_unavailable() {
        for b in [CloseBehavior::Ask, CloseBehavior::Tray, CloseBehavior::Exit] {
            assert_eq!(b.effective_for_tray(true), b);
            assert_eq!(b.effective_for_tray(false), CloseBehavior::Exit);
        }
    }
}
