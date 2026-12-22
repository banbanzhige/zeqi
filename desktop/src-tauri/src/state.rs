use std::path::PathBuf;
use std::process::Child;
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{Arc, Mutex};

use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, Url};

use crate::close_behavior::{load_preferred_close_behavior, CloseBehavior};

#[cfg(windows)]
use crate::platform::WinJobGuard;

pub(crate) const DEFAULT_PORT: u16 = 9527;

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct StartupState {
    pub(crate) phase: String,
    pub(crate) message: String,
    pub(crate) log_tail: String,
    pub(crate) port: u16,
    pub(crate) logs_dir: String,
}

#[derive(Clone, Debug)]
pub(crate) struct LaunchLayout {
    pub(crate) mode: &'static str,
    pub(crate) work_dir: PathBuf,
    pub(crate) jar_path: PathBuf,
    pub(crate) java_exe: PathBuf,
    pub(crate) runtime_dir: Option<PathBuf>,
    pub(crate) data_dir: Option<PathBuf>,
    pub(crate) template_db: Option<PathBuf>,
    pub(crate) logs_dir: PathBuf,
    pub(crate) launcher_log: PathBuf,
    /// `APP_BUNDLE` 下的 `<ZeQi.app>/Contents/Resources` 只读目录。
    pub(crate) bundle_resources_dir: Option<PathBuf>,
    /// `APP_BUNDLE` 下的包外版本化覆层根目录（`~/Library/Application Support/ZeQi/overlay`）。
    pub(crate) overlay_root_dir: Option<PathBuf>,
    /// 覆层激活时指向当前运行版本目录（`overlay/versions/<ver>`），用于后端比对组件基线。
    pub(crate) active_app_dir: Option<PathBuf>,
    /// 覆层激活时指向覆层驱动目录（`overlay/versions/<ver>/runtime/patchright-driver`）。
    pub(crate) patchright_driver_override: Option<PathBuf>,
    pub(crate) overlay_active: bool,
    /// 新版 `.dmg` 的包内版本 `>=` 旧覆层版本时，延迟到新 `.app` 健康检查通过后再清理旧覆层。
    pub(crate) stale_overlay_to_cleanup: Option<String>,
    /// 热更新模式：`"portable"` | `"overlay"` | `"none"`。
    pub(crate) update_mode: &'static str,
}

impl LaunchLayout {
    pub(crate) fn supports_hot_update(&self) -> bool {
        self.data_dir.is_some()
            && match self.update_mode {
                "portable" => self.mode == "PORTABLE",
                "overlay" => {
                    self.mode == "APP_BUNDLE"
                        && self.overlay_root_dir.is_some()
                        && self.bundle_resources_dir.is_some()
                }
                _ => false,
            }
    }
}

pub(crate) struct BackendHandle {
    pub(crate) child: Option<Child>,
    pub(crate) port: u16,
    pub(crate) shutdown_token: String,
    #[cfg(windows)]
    pub(crate) _job: Option<WinJobGuard>,
}

pub(crate) struct AppState {
    pub(crate) layout: Mutex<Option<LaunchLayout>>,
    pub(crate) backend: Mutex<Option<BackendHandle>>,
    pub(crate) startup: Mutex<StartupState>,
    pub(crate) splash_url: Mutex<Option<Url>>,
    pub(crate) quitting: Arc<AtomicBool>,
    pub(crate) tray_available: AtomicBool,
    pub(crate) tray_init_error: Mutex<Option<String>>,
    pub(crate) close_behavior: AtomicU8,
    pub(crate) close_prompt_ready: AtomicBool,
    pub(crate) pending_close_prompt: AtomicBool,
    pub(crate) checking_exit: AtomicBool,
    pub(crate) exit_prompt: Mutex<Option<String>>,
    /// 提交失败且后端拒绝停机时暂存的未激活覆层事务，待确认进程停止后立即清理。
    pub(crate) deferred_overlay_cleanup: Mutex<Option<crate::updater::AppliedOverlayTx>>,
}

impl AppState {
    pub(crate) fn new() -> Self {
        Self {
            layout: Mutex::new(None),
            backend: Mutex::new(None),
            startup: Mutex::new(StartupState {
                phase: "starting".into(),
                message: "正在初始化择栖桌面环境…".into(),
                log_tail: String::new(),
                port: DEFAULT_PORT,
                logs_dir: String::new(),
            }),
            splash_url: Mutex::new(None),
            quitting: Arc::new(AtomicBool::new(false)),
            tray_available: AtomicBool::new(false),
            tray_init_error: Mutex::new(None),
            close_behavior: AtomicU8::new(load_preferred_close_behavior().as_u8()),
            close_prompt_ready: AtomicBool::new(false),
            pending_close_prompt: AtomicBool::new(false),
            checking_exit: AtomicBool::new(false),
            exit_prompt: Mutex::new(None),
            deferred_overlay_cleanup: Mutex::new(None),
        }
    }

    pub(crate) fn is_tray_available(&self) -> bool {
        self.tray_available.load(Ordering::SeqCst)
    }

    pub(crate) fn set_tray_available(&self, available: bool) {
        self.tray_available.store(available, Ordering::SeqCst);
    }

    pub(crate) fn get_close_behavior(&self) -> CloseBehavior {
        CloseBehavior::from_u8(self.close_behavior.load(Ordering::SeqCst))
    }

    pub(crate) fn set_close_behavior(&self, behavior: CloseBehavior) {
        self.close_behavior.store(behavior.as_u8(), Ordering::SeqCst);
    }
}

pub(crate) fn update_startup_state(app: &AppHandle, next: StartupState) {
    if let Ok(mut guard) = app.state::<AppState>().startup.lock() {
        *guard = next.clone();
    }
    let _ = app.emit("startup-state", next);
}
