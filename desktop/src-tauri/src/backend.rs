mod discovery;
mod probe;

use std::fs::{self, OpenOptions};
use std::io::Write;
#[cfg(windows)]
use std::os::windows::process::CommandExt;
#[cfg(unix)]
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::{Command, Stdio};
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use tauri::{AppHandle, Manager, Url};

use crate::platform::{
    app_bundle_data_dir, app_bundle_overlay_dir, app_bundle_root, exe_dir, fallback_logs_dir,
    is_path_inside_bundle, is_read_only_bundle_location, is_running_in_app_bundle,
    open_path_in_os, usable_home_dir,
};
#[cfg(windows)]
use crate::platform::{WinJobGuard, CREATE_NO_WINDOW};
use crate::state::{
    update_startup_state, AppState, BackendHandle, LaunchLayout, StartupState, DEFAULT_PORT,
};
use crate::updater;

use discovery::discover_launch_layout;
use probe::{
    choose_available_port, generate_shutdown_token, http_check_health_version, http_post_shutdown,
};

const HEALTH_POLL_TIMEOUT_SECS: u64 = 55;
const GRACEFUL_SHUTDOWN_TIMEOUT_MS: u64 = 5_000;
/// 优雅停机超时后，整组 SIGTERM 留给 Node driver 清理浏览器子进程的窗口。
#[cfg(unix)]
const GROUP_TERMINATE_GRACE_MS: u64 = 1_500;

pub(crate) fn open_logs_dir(app: AppHandle) -> Result<(), String> {
    let state = app.state::<AppState>();
    let dir = state
        .layout
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|l| l.logs_dir.clone()))
        .unwrap_or_else(|| fallback_logs_dir());
    let _ = fs::create_dir_all(&dir);
    open_path_in_os(&dir)
}

fn rotate_launcher_log(log_path: &Path) {
    if let Some(parent) = log_path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if log_path.is_file() {
        let prev = log_path.with_file_name("launcher.prev.log");
        let _ = fs::remove_file(&prev);
        let _ = fs::rename(log_path, &prev);
    }
}

pub(crate) fn append_fallback_launcher_log(line: &str) {
    let log_file = fallback_logs_dir().join("launcher.log");
    append_launcher_log(&log_file, line);
}

pub(crate) fn log_launcher_event(app: &AppHandle, line: &str) {
    let state = app.state::<AppState>();
    let dir = state
        .layout
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|l| l.logs_dir.clone()))
        .unwrap_or_else(fallback_logs_dir);
    append_launcher_log(&dir.join("launcher.log"), line);
}

fn append_launcher_log(log_path: &Path, line: &str) {
    if let Some(parent) = log_path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(mut f) = OpenOptions::new().create(true).append(true).open(log_path) {
        let secs = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        let _ = writeln!(f, "[launcher ts={}] {}", secs, line);
    }
}

fn read_log_tail(log_path: &Path, max_lines: usize) -> String {
    let content = match fs::read_to_string(log_path) {
        Ok(c) => c,
        Err(_) => return String::new(),
    };
    let lines: Vec<&str> = content.lines().collect();
    let start = lines.len().saturating_sub(max_lines);
    lines[start..].join("\n")
}

pub(crate) fn next_exit_id() -> String {
    generate_shutdown_token()
}

pub(crate) fn request_exit_step(app: &AppHandle, id: &str, step: &str) -> Option<bool> {
    let state = app.state::<AppState>();
    let (port, token) = {
        let backend = state.backend.lock().ok()?;
        let handle = backend.as_ref()?;
        (handle.port, handle.shutdown_token.clone())
    };
    probe::exit_step(port, &token, id, step)
}

pub(crate) fn stop_backend_gracefully(app: &AppHandle, detach_webview: bool) -> bool {
    finish_backend(app, detach_webview, false)
}

pub(crate) fn finish_backend(app: &AppHandle, detach_webview: bool, acknowledged: bool) -> bool {
    let handle_opt = app.state::<AppState>().backend.lock().ok().and_then(|mut g| g.take());
    let Some(mut handle) = handle_opt else {
        return true;
    };
    if !acknowledged && http_post_shutdown(handle.port, &handle.shutdown_token) == Some(false) {
        // 后端明确拒绝停机时保留进程和工作台，不能在五秒后强杀在途投递。
        if let Ok(mut backend) = app.state::<AppState>().backend.lock() {
            *backend = Some(handle);
        }
        return false;
    }

    let log_path = app
        .state::<AppState>()
        .layout
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|l| l.launcher_log.clone()));

    if let Some(ref lp) = log_path {
        append_launcher_log(
            lp,
            &format!("收到退出信号，向 127.0.0.1:{} 发送优雅停机请求", handle.port),
        );
    }

    // 仅在真正退出应用时断开主工作台 WebView 的 SSE 长连接；retry_backend 必须保留启动页以展示重试进度与错误信息
    if detach_webview {
        if let Some(win) = app.get_webview_window("main") {
            let _ = win.hide();
            if let Ok(blank) = Url::parse("about:blank") {
                let _ = win.navigate(blank);
            }
        }
    }

    if let Some(mut child) = handle.child.take() {
        let deadline = Instant::now() + Duration::from_millis(GRACEFUL_SHUTDOWN_TIMEOUT_MS);
        let mut exited_cleanly = false;
        while Instant::now() < deadline {
            match child.try_wait() {
                Ok(Some(status)) => {
                    exited_cleanly = true;
                    if let Some(ref lp) = log_path {
                        append_launcher_log(lp, &format!("后端进程已优雅退出: {}", status));
                    }
                    break;
                }
                Ok(None) => std::thread::sleep(Duration::from_millis(120)),
                Err(_) => break,
            }
        }
        if !exited_cleanly {
            if let Some(ref lp) = log_path {
                append_launcher_log(lp, "优雅停机超时，强制结束后端子进程树");
            }
            #[cfg(windows)]
            {
                let pid = child.id().to_string();
                let _ = Command::new("taskkill")
                    .args(["/PID", &pid, "/T", "/F"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .output();
            }
            #[cfg(unix)]
            {
                // 先对整组发 SIGTERM：patchright 的 Node driver 与 Java 同组且自带 SIGTERM
                // 处理器，由它去回收起在**另一个**进程组的浏览器。短暂等待后再整组 SIGKILL，
                // 避免直接 KILL 让 driver 来不及交接。
                let pgid = format!("-{}", child.id());
                let _ = Command::new("/bin/kill")
                    .args(["-TERM", "--", &pgid])
                    .output();
                let term_deadline =
                    Instant::now() + Duration::from_millis(GROUP_TERMINATE_GRACE_MS);
                while Instant::now() < term_deadline {
                    match child.try_wait() {
                        Ok(Some(_)) => break,
                        Ok(None) => std::thread::sleep(Duration::from_millis(100)),
                        Err(_) => break,
                    }
                }
                let _ = Command::new("/bin/kill")
                    .args(["-KILL", "--", &pgid])
                    .output();
            }
            let _ = child.kill();
            let _ = child.wait();
        }
    }
    // 确认后端进程已彻底退出后，顺带清理此前因拒绝停机而延迟回收的未激活覆层候选目录
    let deferred_tx = app
        .state::<AppState>()
        .deferred_overlay_cleanup
        .lock()
        .ok()
        .and_then(|mut g| g.take());
    if let Some(tx) = deferred_tx {
        if let Err(err) = tx.cleanup_after_commit_failure() {
            if let Some(ref lp) = log_path {
                append_launcher_log(lp, &format!("停机后回收延迟清理的覆层候选目录告警: {err}"));
            }
        }
    }
    true
}

enum ActiveUpdateTx {
    Portable(updater::AppliedUpdateTx),
    Overlay(updater::AppliedOverlayTx),
}

enum CommitOutcome {
    Committed,
    CommittedWithWarning(String),
    FailedBeforeActivation {
        message: String,
        portable_journal: bool,
        overlay_tx: Option<updater::AppliedOverlayTx>,
    },
}

impl ActiveUpdateTx {
    fn from_version(&self) -> &str {
        match self {
            Self::Portable(tx) => &tx.from_version,
            Self::Overlay(tx) => &tx.from_version,
        }
    }

    fn target_version(&self) -> &str {
        match self {
            Self::Portable(tx) => &tx.target_version,
            Self::Overlay(tx) => &tx.target_version,
        }
    }

    fn commit(self) -> CommitOutcome {
        match self {
            Self::Portable(tx) => match tx.commit() {
                Ok(()) => CommitOutcome::Committed,
                Err(message) => CommitOutcome::FailedBeforeActivation {
                    message,
                    portable_journal: true,
                    overlay_tx: None,
                },
            },
            Self::Overlay(tx) => match tx.commit() {
                Ok(()) => CommitOutcome::Committed,
                Err(updater::OverlayCommitError::AfterActivation { message, .. }) => {
                    CommitOutcome::CommittedWithWarning(message)
                }
                Err(updater::OverlayCommitError::BeforeActivation { message, tx }) => {
                    CommitOutcome::FailedBeforeActivation {
                        message,
                        portable_journal: false,
                        overlay_tx: Some(tx),
                    }
                }
            },
        }
    }

    fn rollback(self) -> Result<(), String> {
        match self {
            Self::Portable(tx) => tx.rollback(),
            Self::Overlay(tx) => tx.rollback(),
        }
    }
}

fn build_overlay_trial_layout(base: &LaunchLayout, tx: &updater::AppliedOverlayTx) -> LaunchLayout {
    let candidate_dir = tx.candidate_dir().to_path_buf();
    let tpl = candidate_dir.join("app").join("template").join("zeqi.db");
    let mut trial = base.clone();
    trial.jar_path = candidate_dir.join("app").join("zeqi.jar");
    trial.template_db = if tpl.is_file() {
        Some(tpl)
    } else {
        base.template_db.clone()
    };
    trial.active_app_dir = Some(candidate_dir.clone());
    trial.patchright_driver_override = Some(candidate_dir.join("runtime").join("patchright-driver"));
    trial.overlay_active = true;
    // 试运行期间严禁触发新 DMG 延迟清理
    trial.stale_overlay_to_cleanup = None;
    trial
}

pub(crate) fn spawn_backend_worker(app: AppHandle) {
    spawn_backend_worker_inner(app, true);
}

fn spawn_backend_worker_inner(app: AppHandle, allow_apply_pending: bool) {
    std::thread::spawn(move || {
        // 状态 1：启动期中断恢复 / 残片清理
        if is_running_in_app_bundle() {
            // macOS .app：仅清理中断残留的 .stage-* 目录，已激活版本与 active.json 纹丝不动
            if let (Some(ed), Some(home)) = (exe_dir(), usable_home_dir()) {
                let data = app_bundle_data_dir(&home);
                let overlay = app_bundle_overlay_dir(&home);
                if !is_path_inside_bundle(&data, &ed) && !is_path_inside_bundle(&overlay, &ed) {
                    let bundle = app_bundle_root(&ed);
                    let _ = updater::cleanup_incomplete_overlay_staging(
                        &overlay,
                        &data,
                        bundle.as_deref(),
                    );
                }
            }
        } else if let Ok(exe) = std::env::current_exe() {
            if let Some(work) = exe.parent() {
                let data = work.join("data");
                if updater::has_update_journal(&data) {
                    let logs = data.join("logs");
                    update_startup_state(&app, StartupState {
                        phase: "updating".into(),
                        message: "正在恢复上一次中断的更新…".into(),
                        log_tail: String::new(),
                        port: DEFAULT_PORT,
                        logs_dir: logs.display().to_string(),
                    });
                    if let Err(err) = updater::recover_interrupted_update(work, &data) {
                        show_update_recovery_error(&app, &logs, &err);
                        return;
                    }
                }
            }
        }

        // 状态 2：正常冷启动布局发现
        let mut layout = match discover_launch_layout() {
            Ok(l) => l,
            Err(err) => {
                let fallback_dir = fallback_logs_dir();
                let log_file = fallback_dir.join("launcher.log");
                if let Ok(guard) = app.state::<AppState>().tray_init_error.lock() {
                    if let Some(ref tray_err) = *guard {
                        append_launcher_log(
                            &log_file,
                            &format!("托盘初始化失败，已降级为无托盘模式（关闭主窗口将直接退出）: {tray_err}"),
                        );
                    }
                }
                append_launcher_log(&log_file, &format!("布局探测失败: {err}"));
                update_startup_state(
                    &app,
                    StartupState {
                        phase: "error".into(),
                        message: err,
                        log_tail: read_log_tail(&log_file, 25),
                        port: DEFAULT_PORT,
                        logs_dir: fallback_dir.display().to_string(),
                    },
                );
                return;
            }
        };

        rotate_launcher_log(&layout.launcher_log);
        append_launcher_log(
            &layout.launcher_log,
            &format!(
                "启动择栖桌面壳 mode={} update_mode={} overlay_active={} work_dir={} jar={} java={}",
                layout.mode,
                layout.update_mode,
                layout.overlay_active,
                layout.work_dir.display(),
                layout.jar_path.display(),
                layout.java_exe.display()
            ),
        );
        if layout.mode == "APP_BUNDLE" {
            if let Some(ref ed) = exe_dir() {
                if is_read_only_bundle_location(ed) {
                    append_launcher_log(
                        &layout.launcher_log,
                        "检测到应用包运行在只读卷或 AppTranslocation 路径；覆层热更可正常工作，如需更换完整版建议先拖入「应用程序」。",
                    );
                }
            }
            if let Some(ref drv) = layout.patchright_driver_override {
                append_launcher_log(
                    &layout.launcher_log,
                    &format!("已启用包外覆层采集驱动: {}", drv.display()),
                );
            }
        }
        if let Ok(guard) = app.state::<AppState>().tray_init_error.lock() {
            if let Some(ref tray_err) = *guard {
                append_launcher_log(
                    &layout.launcher_log,
                    &format!("托盘初始化失败，已降级为无托盘模式（关闭主窗口将直接退出）: {tray_err}"),
                );
            }
        }

        if let Ok(mut guard) = app.state::<AppState>().layout.lock() {
            *guard = Some(layout.clone());
        }

        // 状态 3：更新试运行（每条启动链路最多自动试运行一次，防止票据异常导致无限重启循环）
        let mut active_update_tx: Option<ActiveUpdateTx> = None;
        if allow_apply_pending && layout.supports_hot_update() {
            if let Some(ref data_dir) = layout.data_dir {
                if updater::has_pending_update(data_dir) {
                    append_launcher_log(
                        &layout.launcher_log,
                        "检测到待应用更新票据，开始二次验签与应用…",
                    );
                    update_startup_state(
                        &app,
                        StartupState {
                            phase: "updating".into(),
                            message: "正在校验数字签名并应用择栖新版本…".into(),
                            log_tail: String::new(),
                            port: DEFAULT_PORT,
                            logs_dir: layout.logs_dir.display().to_string(),
                        },
                    );
                    if layout.mode == "PORTABLE" {
                        match updater::apply_pending_update(
                            &layout.work_dir,
                            data_dir,
                            env!("CARGO_PKG_VERSION"),
                            &updater::PRODUCTION_PUBLIC_KEY,
                        ) {
                            Ok(Some(tx)) => {
                                append_launcher_log(
                                    &layout.launcher_log,
                                    &format!(
                                        "已完成组件原子替换（v{} -> v{}），准备拉起新版后端进行健康自检",
                                        tx.from_version, tx.target_version
                                    ),
                                );
                                match discover_launch_layout() {
                                    Ok(next) => layout = next,
                                    Err(err) => {
                                        rollback_and_restart(
                                            app,
                                            &layout,
                                            ActiveUpdateTx::Portable(tx),
                                            &err,
                                        );
                                        return;
                                    }
                                }
                                active_update_tx = Some(ActiveUpdateTx::Portable(tx));
                            }
                            Ok(None) => {}
                            Err(err) => {
                                if updater::has_update_journal(data_dir) {
                                    show_update_recovery_error(&app, &layout.logs_dir, &err);
                                    return;
                                }
                                append_launcher_log(
                                    &layout.launcher_log,
                                    &format!("应用待定更新未通过校验，已保留现有版本继续启动: {err}"),
                                );
                            }
                        }
                    } else if layout.mode == "APP_BUNDLE" {
                        if let (Some(ref overlay_root), Some(ref bundle_res)) =
                            (layout.overlay_root_dir.as_ref(), layout.bundle_resources_dir.as_ref())
                        {
                            let bundle_root = exe_dir().and_then(|ed| app_bundle_root(&ed));
                            match updater::apply_pending_overlay_update(
                                overlay_root,
                                data_dir,
                                bundle_res,
                                bundle_root.as_deref(),
                                &layout.jar_path,
                                env!("CARGO_PKG_VERSION"),
                                &updater::PRODUCTION_PUBLIC_KEY,
                            ) {
                                Ok(Some(tx)) => {
                                    append_launcher_log(
                                        &layout.launcher_log,
                                        &format!(
                                            "已准备版本化覆层候选目录（v{} -> v{}），直接进入试运行并核验服务健康",
                                            tx.from_version, tx.target_version
                                        ),
                                    );
                                    // 试运行直接基于当前已验签事务构造候选布局，绝不重走普通冷启动探测与清理
                                    layout = build_overlay_trial_layout(&layout, &tx);
                                    if let Ok(mut guard) = app.state::<AppState>().layout.lock() {
                                        *guard = Some(layout.clone());
                                    }
                                    active_update_tx = Some(ActiveUpdateTx::Overlay(tx));
                                }
                                Ok(None) => {}
                                Err(err) => {
                                    append_launcher_log(
                                        &layout.launcher_log,
                                        &format!("应用 macOS 覆层更新未通过校验，已保留现有版本继续启动: {err}"),
                                    );
                                }
                            }
                        }
                    }
                }
            }
        }

        let port = choose_available_port(DEFAULT_PORT);
        if port != DEFAULT_PORT {
            append_launcher_log(
                &layout.launcher_log,
                &format!(
                    "首选端口 {} 不可用，已自动切换至空闲端口 {}",
                    DEFAULT_PORT, port
                ),
            );
        }
        let shutdown_token = generate_shutdown_token();

        let starting_msg = match active_update_tx.as_ref() {
            Some(tx) => format!("正在启动择栖 v{} 并验证服务健康…", tx.target_version()),
            None => format!("正在启动择栖后端引擎（127.0.0.1:{}）…", port),
        };
        update_startup_state(
            &app,
            StartupState {
                phase: if active_update_tx.is_some() { "updating".into() } else { "starting".into() },
                message: starting_msg,
                log_tail: String::new(),
                port,
                logs_dir: layout.logs_dir.display().to_string(),
            },
        );

        let (log_file, err_file) = match OpenOptions::new()
            .create(true)
            .append(true)
            .open(&layout.launcher_log)
            .and_then(|file| file.try_clone().map(|stderr| (file, stderr)))
        {
            Ok(f) => f,
            Err(e) => {
                if let Some(tx) = active_update_tx.take() {
                    rollback_and_restart(app, &layout, tx, &format!("无法写入启动日志: {e}"));
                    return;
                }
                update_startup_state(
                    &app,
                    StartupState {
                        phase: "error".into(),
                        message: format!("无法写入启动日志文件（请检查目录写入权限）: {e}"),
                        log_tail: String::new(),
                        port,
                        logs_dir: layout.logs_dir.display().to_string(),
                    },
                );
                return;
            }
        };

        let mut cmd = Command::new(&layout.java_exe);
        cmd.current_dir(&layout.work_dir)
            .arg("-Dfile.encoding=UTF-8")
            .arg("-Dstdout.encoding=UTF-8")
            .arg("-Dstderr.encoding=UTF-8")
            .arg("-Xms128m")
            .arg("-Xmx768m")
            .arg("-jar")
            .arg(&layout.jar_path)
            .env("ZEQI_RUN_MODE", "desktop")
            .env("ZEQI_SHELL_VERSION", env!("CARGO_PKG_VERSION"))
            .env("SERVER_ADDRESS", "127.0.0.1")
            .env("SERVER_PORT", port.to_string())
            .env("ZEQI_SHUTDOWN_TOKEN", &shutdown_token)
            .stdin(Stdio::null())
            .stdout(Stdio::from(log_file))
            .stderr(Stdio::from(err_file));

        // Windows 便携布局沿用协议 1 原地替换；macOS `.app` 布局启用协议 2 包外版本化覆层，
        // 同时清除父进程可能继承的数据库/日志/Node 路径覆盖，防止写入 Contents/Resources 或劫持包内运行时。
        if layout.mode == "PORTABLE" {
            cmd.env("ZEQI_UPDATER_PROTOCOL", "1");
            cmd.env("ZEQI_UPDATE_MODE", "portable");
        } else if layout.mode == "APP_BUNDLE" || is_running_in_app_bundle() {
            cmd.env_remove("ZEQI_DB_URL");
            cmd.env_remove("ZEQI_LOG_FILE");
            cmd.env_remove("SPRING_DATASOURCE_URL");
            cmd.env_remove("LOGGING_FILE_NAME");
            cmd.env_remove("PLAYWRIGHT_NODEJS_PATH");
            cmd.env_remove("ZEQI_ACTIVE_APP_DIR");
            cmd.env_remove("ZEQI_PATCHRIGHT_DRIVER_DIR");
            if let Some(ref overlay_root) = layout.overlay_root_dir {
                cmd.env("ZEQI_UPDATER_PROTOCOL", "2");
                cmd.env("ZEQI_UPDATE_MODE", "overlay");
                cmd.env("ZEQI_OVERLAY_DIR", overlay_root);
            } else {
                cmd.env("ZEQI_UPDATER_PROTOCOL", "0");
            }
            if let Some(ref active_app) = layout.active_app_dir {
                cmd.env("ZEQI_ACTIVE_APP_DIR", active_app);
            }
            if let Some(ref driver_override) = layout.patchright_driver_override {
                cmd.env("ZEQI_PATCHRIGHT_DRIVER_DIR", driver_override);
            }
        }

        if let Some(ref rt) = layout.runtime_dir {
            cmd.env("ZEQI_RUNTIME_DIR", rt);
        }
        if let Some(ref data) = layout.data_dir {
            cmd.env("ZEQI_DATA_DIR", data);
        }
        if let Some(ref tpl) = layout.template_db {
            cmd.env("ZEQI_DB_TEMPLATE", tpl);
        }
        #[cfg(windows)]
        {
            cmd.creation_flags(CREATE_NO_WINDOW);
            if let Ok(sys_root) = std::env::var("SystemRoot") {
                cmd.arg(format!("-Djdk.net.unixdomain.tmpdir={}\\Temp", sys_root));
            }
        }
        // 独立成组，使 Java 与其派生的 Node driver 能随整组一并回收。已知边界：driver 用
        // `detached` 把浏览器起在另一个进程组，整组信号只能寄望 driver 自己的清理逻辑。
        #[cfg(unix)]
        {
            cmd.process_group(0);
        }

        let child = match cmd.spawn() {
            Ok(c) => c,
            Err(e) => {
                append_launcher_log(&layout.launcher_log, &format!("拉起 Java 进程失败: {e}"));
                if let Some(tx) = active_update_tx.take() {
                    rollback_and_restart(app, &layout, tx, &format!("拉起新版 Java 进程失败: {e}"));
                    return;
                }
                update_startup_state(
                    &app,
                    StartupState {
                        phase: "error".into(),
                        message: format!("拉起 Java 后端失败: {e}"),
                        log_tail: read_log_tail(&layout.launcher_log, 25),
                        port,
                        logs_dir: layout.logs_dir.display().to_string(),
                    },
                );
                return;
            }
        };
        let spawned_pid = child.id();

        #[cfg(windows)]
        let job = {
            let j = WinJobGuard::create();
            if let Some(ref guard) = j {
                guard.assign(&child);
            }
            j
        };

        if let Ok(mut guard) = app.state::<AppState>().backend.lock() {
            *guard = Some(BackendHandle {
                child: Some(child),
                port,
                shutdown_token,
                #[cfg(windows)]
                _job: job,
            });
        }

        // 若退出请求恰好在 spawn 完成、写入 BackendHandle 之前抵达，立即回收刚拉起的子进程防止残留
        if app.state::<AppState>().quitting.load(Ordering::SeqCst) {
            stop_backend_gracefully(&app, false);
            return;
        }

        let start = Instant::now();
        let timeout = Duration::from_secs(HEALTH_POLL_TIMEOUT_SECS);
        while start.elapsed() < timeout {
            if app.state::<AppState>().quitting.load(Ordering::SeqCst) {
                return;
            }

            if let Some(live_ver) = http_check_health_version(port) {
                if let Some(tx) = active_update_tx.take() {
                    if let updater::OverlayTrialDecision::Rollback(reason) =
                        updater::decide_overlay_trial_outcome(tx.target_version(), Some(&live_ver), None)
                    {
                        rollback_and_restart(app, &layout, tx, &reason);
                        return;
                    }
                    append_launcher_log(
                        &layout.launcher_log,
                        &format!(
                            "择栖 v{} 更新自检通过（from v{}），提交更新事务",
                            tx.target_version(),
                            tx.from_version()
                        ),
                    );
                    match tx.commit() {
                        CommitOutcome::Committed => {}
                        CommitOutcome::CommittedWithWarning(warn) => {
                            append_launcher_log(
                                &layout.launcher_log,
                                &format!("新版覆层已激活并健康运行，收尾清理存在非致命告警: {warn}"),
                            );
                        }
                        CommitOutcome::FailedBeforeActivation {
                            message: err,
                            portable_journal,
                            overlay_tx,
                        } => {
                            append_launcher_log(
                                &layout.launcher_log,
                                &format!("提交更新事务失败: {err}"),
                            );
                            if !stop_backend_gracefully(&app, false) {
                                // 后端拒绝停机时绝不删除仍在运行的候选目录，暂存事务待后续停机成功后再清理
                                if let Some(unactivated) = overlay_tx {
                                    if let Ok(mut guard) = app.state::<AppState>().deferred_overlay_cleanup.lock() {
                                        *guard = Some(unactivated);
                                    }
                                }
                                show_update_recovery_error(
                                    &app,
                                    &layout.logs_dir,
                                    &format!("提交更新事务失败且当前后端拒绝停机（已保留现有进程与候选目录防双开）: {err}"),
                                );
                                return;
                            }
                            if let Some(unactivated) = overlay_tx {
                                if let Err(cleanup_err) = unactivated.cleanup_after_commit_failure() {
                                    append_launcher_log(
                                        &layout.launcher_log,
                                        &format!("停机后清理未激活覆层候选目录告警: {cleanup_err}"),
                                    );
                                }
                            }
                            if portable_journal {
                                // 便携模式交由持久事务日志在禁止重复套用票据前提下完成恢复。
                                spawn_backend_worker_inner(app, false);
                            } else {
                                // 覆层激活指针写入前失败：直接进入恢复错误页，绝不循环试运行同一票据。
                                show_update_recovery_error(&app, &layout.logs_dir, &err);
                            }
                            return;
                        }
                    }
                } else if let Some(ref bundle_ver) = layout.stale_overlay_to_cleanup {
                    // 仅当健康检查返回的实际运行版本严格等于新版安装包版本时，才安全淘汰过时旧覆层
                    let norm_live = updater::normalize_version(&live_ver);
                    if let (Some(ref overlay_root), Some(ref data_dir)) =
                        (layout.overlay_root_dir.as_ref(), layout.data_dir.as_ref())
                    {
                        let bundle_root = exe_dir().and_then(|ed| app_bundle_root(&ed));
                        match updater::finalize_stale_overlay_cleanup_on_health(
                            overlay_root,
                            data_dir,
                            bundle_root.as_deref(),
                            bundle_ver,
                            Some(&live_ver),
                        ) {
                            Ok(true) => append_launcher_log(
                                &layout.launcher_log,
                                &format!("新版安装包 v{bundle_ver} 已稳定启动，已自动清理过时的旧覆层目录"),
                            ),
                            Ok(false) if norm_live != *bundle_ver => append_launcher_log(
                                &layout.launcher_log,
                                &format!(
                                    "健康检查版本 v{norm_live} 与预期包内基线 v{bundle_ver} 不一致，已跳过自动清理旧覆层"
                                ),
                            ),
                            Ok(false) => {}
                            Err(err) => append_launcher_log(
                                &layout.launcher_log,
                                &format!("清理过时旧覆层失败（不影响运行）: {err}"),
                            ),
                        }
                    }
                }

                append_launcher_log(
                    &layout.launcher_log,
                    &format!("后端健康检查通过（v{}），用时 {} ms，跳转主工作台", live_ver, start.elapsed().as_millis()),
                );
                update_startup_state(
                    &app,
                    StartupState {
                        phase: "ready".into(),
                        message: "服务已就绪，正在进入择栖工作台…".into(),
                        log_tail: String::new(),
                        port,
                        logs_dir: layout.logs_dir.display().to_string(),
                    },
                );
                if let Some(win) = app.get_webview_window("main") {
                    if let Ok(url) = Url::parse(&format!("http://127.0.0.1:{port}/")) {
                        let _ = win.navigate(url);
                    }
                }

                // 支持热更新的布局（Windows 便携 + macOS 包外覆层）持续监听退出码 42
                if layout.supports_hot_update() {
                    watch_backend_for_update_restart(app, layout, spawned_pid);
                }
                return;
            }

            // 检测 Java 子进程是否已异常提前退出，避免白等超时
            let exited_status = app
                .state::<AppState>()
                .backend
                .lock()
                .ok()
                .and_then(|mut g| {
                    g.as_mut()
                        .and_then(|h| h.child.as_mut())
                        .and_then(|c| c.try_wait().ok().flatten())
                });

            if let Some(status) = exited_status {
                if let Some(tx) = active_update_tx.take() {
                    let exit_str = status.to_string();
                    let reason = match updater::decide_overlay_trial_outcome(
                        tx.target_version(),
                        None,
                        Some(&exit_str),
                    ) {
                        updater::OverlayTrialDecision::Rollback(r) => r,
                        updater::OverlayTrialDecision::Commit => format!("新版本进程提前退出（{exit_str}）"),
                    };
                    rollback_and_restart(app, &layout, tx, &reason);
                    return;
                }
                let msg = format!("择栖后端进程提前退出（退出码: {}），请查看下方日志排查。", status);
                append_launcher_log(&layout.launcher_log, &msg);
                if status.code() == Some(updater::EXIT_CODE_APPLY_UPDATE)
                    && update_restart_is_pending(&app, &layout)
                {
                    if !stop_backend_gracefully(&app, false) {
                        show_update_recovery_error(
                            &app,
                            &layout.logs_dir,
                            "当前后端进程尚未释放，暂缓重启更新以避免启动重复实例。",
                        );
                        return;
                    }
                    restart_for_update(app, &layout);
                    return;
                }
                update_startup_state(
                    &app,
                    StartupState {
                        phase: "error".into(),
                        message: msg,
                        log_tail: read_log_tail(&layout.launcher_log, 25),
                        port,
                        logs_dir: layout.logs_dir.display().to_string(),
                    },
                );
                return;
            }

            std::thread::sleep(Duration::from_millis(250));
        }

        let timeout_msg = format!(
            "等待本地服务就绪超时（{} 秒，端口 {}），请点击下方打开日志目录检查报错。",
            HEALTH_POLL_TIMEOUT_SECS, port
        );
        append_launcher_log(&layout.launcher_log, &timeout_msg);
        if let Some(tx) = active_update_tx.take() {
            let reason = match updater::decide_overlay_trial_outcome(tx.target_version(), None, None) {
                updater::OverlayTrialDecision::Rollback(r) => r,
                updater::OverlayTrialDecision::Commit => "新版本启动健康检查超时".into(),
            };
            rollback_and_restart(app, &layout, tx, &reason);
            return;
        }
        update_startup_state(
            &app,
            StartupState {
                phase: "error".into(),
                message: timeout_msg,
                log_tail: read_log_tail(&layout.launcher_log, 25),
                port,
                logs_dir: layout.logs_dir.display().to_string(),
            },
        );
    });
}

fn show_update_recovery_error(app: &AppHandle, logs: &Path, detail: &str) {
    let log = logs.join("launcher.log");
    let log_tail = if updater::assert_plain_path(&log).is_ok() {
        append_launcher_log(&log, detail);
        read_log_tail(&log, 25)
    } else {
        String::new()
    };
    update_startup_state(app, StartupState {
        phase: "error".into(),
        message: "更新恢复暂未完成，已保留备份。请关闭占用安装文件的程序后点击重试。".into(),
        log_tail,
        port: DEFAULT_PORT,
        logs_dir: logs.display().to_string(),
    });
}

fn rollback_and_restart(app: AppHandle, layout: &LaunchLayout, tx: ActiveUpdateTx, reason: &str) {
    append_launcher_log(&layout.launcher_log, &format!("开始恢复更新: {reason}"));
    // 必须确认旧进程已经真正退出，否则严禁删除候选目录或拉起第二个 JVM 争抢 SQLite 数据库
    if !stop_backend_gracefully(&app, false) {
        show_update_recovery_error(
            &app,
            &layout.logs_dir,
            &format!("更新回滚前未能停止现有后端进程（已中止回滚并保留进程以防双开）: {reason}"),
        );
        return;
    }
    match tx.rollback() {
        Ok(()) => spawn_backend_worker_inner(app, false),
        Err(err) => show_update_recovery_error(&app, &layout.logs_dir, &err),
    }
}

fn update_restart_is_pending(app: &AppHandle, layout: &LaunchLayout) -> bool {
    !app.state::<AppState>().quitting.load(Ordering::SeqCst)
        && layout.supports_hot_update()
        && layout.data_dir.as_deref().is_some_and(updater::has_pending_update)
}

fn restart_for_update(app: AppHandle, layout: &LaunchLayout) {
    append_launcher_log(&layout.launcher_log, "收到后端更新重启请求，切回启动页");
    update_startup_state(&app, StartupState {
        phase: "updating".into(),
        message: "正在重启并应用择栖新版本…".into(),
        log_tail: String::new(),
        port: DEFAULT_PORT,
        logs_dir: layout.logs_dir.display().to_string(),
    });
    if let Some(win) = app.get_webview_window("main") {
        if let Ok(guard) = app.state::<AppState>().splash_url.lock() {
            if let Some(splash) = guard.as_ref() {
                let _ = win.navigate(splash.clone());
            }
        }
        let _ = win.show();
    }
    if !app.state::<AppState>().quitting.load(Ordering::SeqCst) {
        spawn_backend_worker(app);
    }
}

fn watch_backend_for_update_restart(
    app: AppHandle,
    layout: LaunchLayout,
    expected_pid: u32,
) {
    loop {
        std::thread::sleep(Duration::from_millis(350));
        if app.state::<AppState>().quitting.load(Ordering::SeqCst) {
            return;
        }
        let exit_code_opt: Option<Option<i32>> = {
            let state = app.state::<AppState>();
            let Ok(mut guard) = state.backend.lock() else {
                return;
            };
            let Some(handle) = guard.as_mut() else {
                return;
            };
            let Some(child) = handle.child.as_mut() else {
                return;
            };
            if child.id() != expected_pid {
                return;
            }
            match child.try_wait() {
                Ok(Some(status)) => {
                    let code = status.code();
                    // 进程已退出，立即释放 BackendHandle 以便 Windows 释放 JAR 句柄
                    *guard = None;
                    Some(code)
                }
                Ok(None) => None,
                Err(_) => return,
            }
        };

        if let Some(code) = exit_code_opt {
            if code == Some(updater::EXIT_CODE_APPLY_UPDATE) && update_restart_is_pending(&app, &layout) {
                restart_for_update(app, &layout);
            }
            return;
        }
    }
}
