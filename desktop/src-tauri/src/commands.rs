use std::sync::atomic::Ordering;

use tauri::{ipc::Invoke, AppHandle, Manager, Wry};

use crate::backend::{self, spawn_backend_worker, stop_backend_gracefully};
use crate::close_behavior::{save_preferred_close_behavior, CloseBehavior};
use crate::platform;
use crate::state::{AppState, StartupState, DEFAULT_PORT};
use crate::theme::{apply_window_theme, save_preferred_window_theme, DesktopTheme};
use crate::tray::initiate_app_exit;

pub(crate) fn invoke_handler() -> impl Fn(Invoke<Wry>) -> bool + Send + Sync + 'static {
    tauri::generate_handler![
        get_startup_state,
        open_logs_dir,
        retry_backend,
        set_window_theme,
        get_close_behavior,
        set_close_behavior,
        perform_window_close,
        save_exported_file,
        get_windows_shortcut_status,
        create_windows_shortcut
    ]
}

#[tauri::command]
fn get_startup_state(state: tauri::State<'_, AppState>) -> StartupState {
    state.startup.lock().map(|g| g.clone()).unwrap_or(StartupState {
        phase: "starting".into(),
        message: "正在唤醒本地服务引擎…".into(),
        log_tail: String::new(),
        port: DEFAULT_PORT,
        logs_dir: String::new(),
    })
}

#[tauri::command]
fn open_logs_dir(app: AppHandle) -> Result<(), String> {
    backend::open_logs_dir(app)
}

#[tauri::command]
fn set_window_theme(app: AppHandle, theme: String) {
    let parsed = DesktopTheme::parse(&theme);
    if let Some(win) = app.get_webview_window("main") {
        apply_window_theme(&win, parsed);
    }
    save_preferred_window_theme(parsed);
}

#[tauri::command]
fn get_close_behavior(state: tauri::State<'_, AppState>, ready: Option<bool>) -> String {
    if ready == Some(true) {
        state.close_prompt_ready.store(true, Ordering::SeqCst);
    }
    state.get_close_behavior().as_str().to_string()
}

#[tauri::command]
fn set_close_behavior(
    state: tauri::State<'_, AppState>,
    behavior: String,
) -> Result<String, String> {
    let parsed = CloseBehavior::parse_strict(&behavior)
        .ok_or_else(|| "不支持的窗口关闭行为（仅支持 ask / tray / exit）".to_string())?;
    save_preferred_close_behavior(parsed)?;
    state.set_close_behavior(parsed);
    Ok(parsed.as_str().to_string())
}

fn validate_and_consume_close_action(
    pending: &std::sync::atomic::AtomicBool,
    raw_action: &str,
) -> Result<&'static str, String> {
    let action = match raw_action.trim().to_ascii_lowercase().as_str() {
        "tray" => "tray",
        "exit" => "exit",
        "cancel" => "cancel",
        _ => return Err("无效的关闭操作（仅支持 tray / exit / cancel）".to_string()),
    };
    // 仅在宿主真实收到操作系统 CloseRequested 事件后才放行，防止非用户点击触发隐藏/退出
    if !pending.swap(false, Ordering::SeqCst) {
        return Err("当前没有待处理的窗口关闭请求".to_string());
    }
    Ok(action)
}

#[derive(serde::Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum CloseActionError {
    InvalidRequest { message: String },
    SavePreference { message: String },
}

fn remember_close_behavior(
    state: &AppState,
    target: CloseBehavior,
    save: impl FnOnce(CloseBehavior) -> Result<(), String>,
) -> Result<(), CloseActionError> {
    if let Err(message) = save(target) {
        state.pending_close_prompt.store(true, Ordering::SeqCst);
        return Err(CloseActionError::SavePreference { message });
    }
    state.set_close_behavior(target);
    Ok(())
}

fn resolve_close_action_for_tray(normalized: &'static str, tray_available: bool) -> &'static str {
    if !tray_available && normalized == "tray" {
        "exit"
    } else {
        normalized
    }
}

#[tauri::command]
fn perform_window_close(
    app: AppHandle,
    state: tauri::State<'_, AppState>,
    action: String,
    remember: Option<bool>,
    exit_id: Option<String>,
) -> Result<String, CloseActionError> {
    if let Some(id) = exit_id {
        crate::tray::respond_to_exit(&app, &id, &action)
            .map_err(|message| CloseActionError::InvalidRequest { message })?;
        return Ok(action);
    }
    let normalized = validate_and_consume_close_action(&state.pending_close_prompt, &action)
        .map_err(|message| CloseActionError::InvalidRequest { message })?;

    match resolve_close_action_for_tray(normalized, state.is_tray_available()) {
        "cancel" => Ok("cancel".to_string()),
        "tray" => {
            if remember == Some(true) {
                remember_close_behavior(&state, CloseBehavior::Tray, save_preferred_close_behavior)?;
            }
            if let Some(win) = app.get_webview_window("main") {
                let _ = win.hide();
            }
            Ok("tray".to_string())
        }
        "exit" => {
            // 仅在用户主动选择退出时持久化偏好，避免无托盘降级覆盖用户原本偏好
            if remember == Some(true) && normalized == "exit" {
                remember_close_behavior(&state, CloseBehavior::Exit, save_preferred_close_behavior)?;
            }
            initiate_app_exit(&app);
            Ok("exit".to_string())
        }
        _ => unreachable!(),
    }
}

#[tauri::command]
fn retry_backend(app: AppHandle) -> Result<(), String> {
    // 重试时保留启动页窗口，不能隐藏或跳转 about:blank，确保用户能持续看到进度/错误与重试按钮
    if !stop_backend_gracefully(&app, false) {
        return Err("后台任务尚未结束，请稍后重试".into());
    }
    spawn_backend_worker(app);
    Ok(())
}

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct SaveExportedFileResult {
    saved: bool,
    path: Option<String>,
    file_name: Option<String>,
}

#[tauri::command]
async fn save_exported_file(
    app: AppHandle,
    default_name: String,
    content: String,
) -> Result<SaveExportedFileResult, String> {
    if content.len() > platform::MAX_EXPORT_FILE_BYTES {
        return Err("导出内容超过 10MB 上限".into());
    }
    let (safe_name, ext) = platform::sanitize_export_filename(&default_name)?;
    let initial_dir = app.path().download_dir().ok();

    tauri::async_runtime::spawn_blocking(move || {
        let Some(target) = platform::pick_export_save_path(
            &safe_name,
            &ext,
            initial_dir.as_deref(),
        )? else {
            return Ok(SaveExportedFileResult {
                saved: false,
                path: None,
                file_name: None,
            });
        };
        let saved_path = platform::save_export_target(target, &content)?;
        let file_name = saved_path
            .file_name()
            .and_then(|s| s.to_str())
            .map(ToString::to_string);
        Ok(SaveExportedFileResult {
            saved: true,
            path: Some(saved_path.to_string_lossy().to_string()),
            file_name,
        })
    })
    .await
    .map_err(|e| format!("保存导出文件任务异常中断: {e}"))?
}

#[tauri::command]
async fn get_windows_shortcut_status(
    window: tauri::WebviewWindow,
    state: tauri::State<'_, AppState>,
) -> Result<platform::WindowsShortcutStatus, String> {
    verify_trusted_workbench_caller(&window, &state)?;
    tauri::async_runtime::spawn_blocking(platform::get_windows_shortcut_status)
        .await
        .map_err(|e| format!("读取快捷方式状态失败: {e}"))
}

#[tauri::command]
async fn create_windows_shortcut(
    window: tauri::WebviewWindow,
    state: tauri::State<'_, AppState>,
    target: String,
) -> Result<platform::CreateWindowsShortcutResult, String> {
    verify_trusted_workbench_caller(&window, &state)?;
    let parsed = platform::WindowsShortcutTarget::parse(&target)
        .ok_or_else(|| "不支持的快捷方式位置（仅支持 desktop / start_menu）".to_string())?;
    tauri::async_runtime::spawn_blocking(move || platform::create_windows_shortcut(parsed))
        .await
        .map_err(|e| format!("创建快捷方式任务异常中断: {e}"))?
}

fn verify_trusted_workbench_caller(
    window: &tauri::WebviewWindow,
    state: &AppState,
) -> Result<(), String> {
    if window.label() != "main" {
        return Err("仅允许在择栖主窗口中执行快捷方式操作".into());
    }
    let url = window
        .url()
        .map_err(|_| "无法校验当前页面来源，已拒绝执行快捷方式操作".to_string())?;
    let active_port = state
        .backend
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|h| h.port));
    if is_trusted_workbench_origin(&url, active_port) {
        Ok(())
    } else {
        Err("仅允许在当前择栖工作台页面执行快捷方式操作".into())
    }
}

fn is_trusted_workbench_origin(url: &tauri::Url, active_backend_port: Option<u16>) -> bool {
    let scheme = url.scheme();
    if scheme == "tauri" {
        return true;
    }
    if scheme == "http" && url.host_str() == Some("tauri.localhost") && url.port().is_none() {
        return true;
    }
    if scheme != "http" {
        return false;
    }
    let Some(expected_port) = active_backend_port else {
        return false;
    };
    matches!(url.host_str(), Some("127.0.0.1" | "localhost"))
        && url.port_or_known_default() == Some(expected_port)
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicBool, Ordering};

    use super::{
        is_trusted_workbench_origin, remember_close_behavior, resolve_close_action_for_tray,
        validate_and_consume_close_action, CloseActionError,
    };
    use crate::{close_behavior::CloseBehavior, state::AppState};

    #[test]
    fn rejects_unsolicited_close_and_preserves_pending_on_invalid_action() {
        let pending = AtomicBool::new(false);
        assert!(validate_and_consume_close_action(&pending, "exit").is_err());
        assert!(validate_and_consume_close_action(&pending, "tray").is_err());

        pending.store(true, Ordering::SeqCst);
        assert!(validate_and_consume_close_action(&pending, "bogus").is_err());
        assert!(
            pending.load(Ordering::SeqCst),
            "invalid action must not consume pending close prompt"
        );

        assert_eq!(validate_and_consume_close_action(&pending, " TRAY ").as_deref(), Ok("tray"));
        assert!(!pending.load(Ordering::SeqCst));
        assert!(
            validate_and_consume_close_action(&pending, "exit").is_err(),
            "second close command must be rejected once consumed"
        );
    }

    #[test]
    fn failed_save_keeps_the_old_preference_and_allows_retry_without_remembering() {
        let state = AppState::new();
        state.set_close_behavior(CloseBehavior::Ask);

        for target in [CloseBehavior::Tray, CloseBehavior::Exit] {
            state.pending_close_prompt.store(true, Ordering::SeqCst);
            assert!(validate_and_consume_close_action(&state.pending_close_prompt, target.as_str()).is_ok());
            assert!(!state.pending_close_prompt.load(Ordering::SeqCst));

            let result = remember_close_behavior(&state, target, |_| Err("配置文件只读".into()));
            assert!(matches!(result, Err(CloseActionError::SavePreference { .. })));
            assert_eq!(state.get_close_behavior(), CloseBehavior::Ask);
            assert!(validate_and_consume_close_action(&state.pending_close_prompt, target.as_str()).is_ok());
        }
    }

    #[test]
    fn degrades_tray_close_action_to_exit_when_tray_unavailable() {
        assert_eq!(resolve_close_action_for_tray("tray", true), "tray");
        assert_eq!(resolve_close_action_for_tray("tray", false), "exit");
        assert_eq!(resolve_close_action_for_tray("exit", false), "exit");
        assert_eq!(resolve_close_action_for_tray("cancel", false), "cancel");
    }

    #[test]
    fn shortcut_origin_check_pins_to_active_backend_port_and_local_splash() {
        let parse = |raw: &str| tauri::Url::parse(raw).expect("valid test url");

        // 合法：本地启动页与当前实例实际后端端口的工作台页面
        assert!(is_trusted_workbench_origin(&parse("tauri://localhost/index.html"), None));
        assert!(is_trusted_workbench_origin(&parse("http://tauri.localhost/index.html"), None));
        assert!(is_trusted_workbench_origin(
            &parse("http://127.0.0.1:19527/env-config?tab=about"),
            Some(19527)
        ));
        assert!(is_trusted_workbench_origin(
            &parse("http://localhost:19527/env-config"),
            Some(19527)
        ));

        // 拒绝：其他本地端口、后端未启动、非 http 回环、自定义端口 tauri.localhost 及外站
        for (raw, port) in [
            ("http://127.0.0.1:9527/env-config", Some(19527)),
            ("http://localhost:8080/", Some(19527)),
            ("http://127.0.0.1:19527/env-config", None),
            ("https://127.0.0.1:19527/env-config", Some(19527)),
            ("http://tauri.localhost:9999/index.html", Some(19527)),
            ("https://example.com/", Some(19527)),
        ] {
            assert!(
                !is_trusted_workbench_origin(&parse(raw), port),
                "应拒绝非当前实例工作台来源: {raw} (active_port={port:?})"
            );
        }
    }
}
