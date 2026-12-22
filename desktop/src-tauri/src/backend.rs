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

use crate::platform::{fallback_logs_dir, is_running_in_app_bundle, open_path_in_os};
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
    true
}

pub(crate) fn spawn_backend_worker(app: AppHandle) {
    std::thread::spawn(move || {
        // .app 布局禁止触碰可执行文件同级 Contents/MacOS/data，中断更新恢复仅用于便携布局
        if !is_running_in_app_bundle() {
            if let Ok(exe) = std::env::current_exe() {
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
        }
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
                "启动择栖桌面壳 mode={} work_dir={} jar={} java={}",
                layout.mode,
                layout.work_dir.display(),
                layout.jar_path.display(),
                layout.java_exe.display()
            ),
        );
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

        // 便携模式下启动后端前检查并应用已验签的待定更新（支持立即重启与下次启动两种模式）
        let mut active_update_tx: Option<updater::AppliedUpdateTx> = None;
        if layout.mode == "PORTABLE" {
            if let Some(ref data_dir) = layout.data_dir {
                if updater::has_pending_update(data_dir) {
                    append_launcher_log(
                        &layout.launcher_log,
                        "检测到待应用更新票据，开始二次验签与原子替换…",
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
                            // 运行时入口或模板库可能随组件一起变更。
                            match discover_launch_layout() {
                                Ok(next) => layout = next,
                                Err(err) => {
                                    rollback_and_restart(app, &layout, tx, &err);
                                    return;
                                }
                            }
                            active_update_tx = Some(tx);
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
            Some(tx) => format!("正在启动择栖 v{} 并验证服务健康…", tx.target_version),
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

        // 「壳停机交接 + 原子替换」协议只在便携根布局成立。`.app` 包内允许静默检查新版本
        // 并提示用户下载新版 .dmg（状态仅落盘至用户数据目录），但必须将协议归零以禁止原地替换，
        // 同时清除父进程可能继承的数据库/日志路径覆盖，防止写入 Contents/Resources。
        if layout.mode == "PORTABLE" {
            cmd.env("ZEQI_UPDATER_PROTOCOL", "1");
        } else if layout.mode == "APP_BUNDLE" || is_running_in_app_bundle() {
            cmd.env("ZEQI_UPDATER_PROTOCOL", "0");
            cmd.env_remove("ZEQI_DB_URL");
            cmd.env_remove("ZEQI_LOG_FILE");
            cmd.env_remove("SPRING_DATASOURCE_URL");
            cmd.env_remove("LOGGING_FILE_NAME");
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
                    let norm_live = updater::normalize_version(&live_ver);
                    if norm_live != tx.target_version {
                        let reason = format!(
                            "健康检查返回版本 v{}，与预期 v{} 不符",
                            norm_live, tx.target_version
                        );
                        rollback_and_restart(app, &layout, tx, &reason);
                        return;
                    }
                    append_launcher_log(
                        &layout.launcher_log,
                        &format!("择栖 v{} 更新自检通过，提交更新事务", tx.target_version),
                    );
                    if let Err(err) = tx.commit() {
                        append_launcher_log(&layout.launcher_log, &format!("提交更新事务失败: {err}"));
                        stop_backend_gracefully(&app, false);
                        // 再读持久事务，按实际记录的提交状态完成清理或回滚。
                        spawn_backend_worker(app);
                        return;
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

                // 便携模式下持续监听当前后端子进程：若收到退出码 42 且存在待应用更新，自动原地切换并重启
                if layout.mode == "PORTABLE" {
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
                    rollback_and_restart(app, &layout, tx, &format!("新版本进程提前退出（{status}）"));
                    return;
                }
                let msg = format!("择栖后端进程提前退出（退出码: {}），请查看下方日志排查。", status);
                append_launcher_log(&layout.launcher_log, &msg);
                if status.code() == Some(updater::EXIT_CODE_APPLY_UPDATE)
                    && update_restart_is_pending(&app, &layout)
                {
                    stop_backend_gracefully(&app, false);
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
            rollback_and_restart(app, &layout, tx, "新版本启动健康检查超时");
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

fn rollback_and_restart(app: AppHandle, layout: &LaunchLayout, tx: updater::AppliedUpdateTx, reason: &str) {
    append_launcher_log(&layout.launcher_log, &format!("开始恢复更新: {reason}"));
    stop_backend_gracefully(&app, false);
    match tx.rollback() {
        Ok(()) => spawn_backend_worker(app),
        Err(err) => show_update_recovery_error(&app, &layout.logs_dir, &err),
    }
}

fn update_restart_is_pending(app: &AppHandle, layout: &LaunchLayout) -> bool {
    !app.state::<AppState>().quitting.load(Ordering::SeqCst)
        && layout.mode == "PORTABLE"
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
