use std::fs;
use std::path::PathBuf;
use std::sync::atomic::Ordering;

use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::TrayIconBuilder;
#[cfg(not(target_os = "macos"))]
use tauri::tray::{MouseButton, MouseButtonState, TrayIconEvent};
use tauri::{AppHandle, Manager};

use crate::backend::{finish_backend, next_exit_id, open_logs_dir, request_exit_step};
use crate::close_behavior::is_loopback_workbench_url;
use crate::platform::open_path_in_os;
use crate::state::AppState;

pub(crate) fn show_and_focus_main(app: &AppHandle) {
    if let Some(win) = app.get_webview_window("main") {
        let _ = win.unminimize();
        let _ = win.show();
        let _ = win.set_focus();
    }
}

/// 幂等发起应用优雅退出（供系统托盘菜单、直接退出模式与关闭确认弹窗共用）。
pub(crate) fn initiate_app_exit(app: &AppHandle) {
    let state = app.state::<AppState>();
    if state.quitting.load(Ordering::SeqCst)
        || state.checking_exit.swap(true, Ordering::SeqCst) {
        return;
    }
    let app = app.clone();
    std::thread::spawn(move || {
        let state = app.state::<AppState>();
        let ready = state.startup.lock().map(|s| s.phase == "ready").unwrap_or(true);
        let running = state.backend.lock().map(|b| b.is_some()).unwrap_or(true);
        if !ready || !running {
            state.quitting.store(true, Ordering::SeqCst);
            finish_backend(&app, true, false);
            app.exit(0);
            return;
        }
        let id = next_exit_id();
        match request_exit_step(&app, &id, "prepare") {
            Some(true) => commit_exit(&app, &id),
            Some(false) if show_delivery_prompt(&app, &id) => {
                // 用户阅读提示时续期。原弹窗关闭后不能再影响下一次退出。
                loop {
                    std::thread::sleep(std::time::Duration::from_secs(20));
                    if !owns_prompt(&state, &id) { break; }
                    if request_exit_step(&app, &id, "status").is_none() {
                        if take_exit_prompt(&state, &id) { abort_exit(&app, &id, true); }
                        break;
                    }
                }
            }
            _ => abort_exit(&app, &id, true),
        }
    });
}

fn owns_prompt(state: &AppState, id: &str) -> bool {
    state.exit_prompt.lock().is_ok_and(|g| g.as_deref() == Some(id))
}

fn take_exit_prompt(state: &AppState, id: &str) -> bool {
    let Ok(mut prompt) = state.exit_prompt.lock() else { return false; };
    if prompt.as_deref() != Some(id) { return false; }
    *prompt = None;
    true
}

fn show_delivery_prompt(app: &AppHandle, id: &str) -> bool {
    let state = app.state::<AppState>();
    let Some(win) = app.get_webview_window("main") else { return false; };
    if !state.close_prompt_ready.load(Ordering::SeqCst)
        || !win.url().ok().is_some_and(|u| is_loopback_workbench_url(&u)) {
        return false;
    }
    let Ok(mut guard) = state.exit_prompt.lock() else { return false; };
    *guard = Some(id.to_owned());
    drop(guard);
    show_and_focus_main(app);
    let js = format!("window.__zeqiRequestClosePrompt?.('{id}', {})", state.is_tray_available());
    if win.eval(&js).is_err() {
        take_exit_prompt(&state, id);
        return false;
    }
    true
}

fn abort_exit(app: &AppHandle, id: &str, failed: bool) {
    let cancelled = request_exit_step(app, id, "cancel") == Some(true);
    app.state::<AppState>().checking_exit.store(false, Ordering::SeqCst);
    if failed || !cancelled {
        show_and_focus_main(app);
        if let Some(win) = app.get_webview_window("main") {
            let _ = win.eval("window.__zeqiExitCheckFailed?.()");
        }
    }
}

fn commit_exit(app: &AppHandle, id: &str) {
    if request_exit_step(app, id, "commit") != Some(true) {
        abort_exit(app, id, true);
        return;
    }
    app.state::<AppState>().quitting.store(true, Ordering::SeqCst);
    finish_backend(app, true, true);
    app.exit(0);
}

pub(crate) fn respond_to_exit(app: &AppHandle, id: &str, action: &str) -> Result<(), String> {
    let state = app.state::<AppState>();
    if !matches!(action, "cancel" | "tray" | "stop_exit")
        || (action == "tray" && !state.is_tray_available())
        || !take_exit_prompt(&state, id) {
        return Err("退出请求已失效，请重新确认".into());
    }
    let app = app.clone();
    let owner = id.to_string();
    let stop = action == "stop_exit";
    let tray = action == "tray";
    std::thread::spawn(move || {
        if !stop {
            if tray {
                if let Some(win) = app.get_webview_window("main") { let _ = win.hide(); }
            }
            abort_exit(&app, &owner, false);
            return;
        }
        let mut result = request_exit_step(&app, &owner, "stop");
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(195);
        while result == Some(false) && std::time::Instant::now() < deadline {
            std::thread::sleep(std::time::Duration::from_millis(350));
            result = request_exit_step(&app, &owner, "status");
        }
        if result == Some(true) { commit_exit(&app, &owner); }
        else { abort_exit(&app, &owner, true); }
    });
    Ok(())
}

#[cfg(test)]
mod exit_tests {
    use super::*;

    #[test]
    fn exit_prompt_is_single_use_and_old_decision_cannot_cancel_new_one() {
        let state = AppState::new();
        *state.exit_prompt.lock().unwrap() = Some("current".into());
        assert!(!take_exit_prompt(&state, "previous"));
        assert!(owns_prompt(&state, "current"));
        assert!(take_exit_prompt(&state, "current"));
        assert!(!take_exit_prompt(&state, "current"));
    }
}

pub(crate) fn setup_tray(app: &AppHandle) -> tauri::Result<()> {
    let open_item = MenuItem::with_id(app, "open", "打开择栖工作台", true, None::<&str>)?;
    let logs_item = MenuItem::with_id(app, "logs", "打开日志目录", true, None::<&str>)?;
    let data_item = MenuItem::with_id(app, "data", "打开数据目录", true, None::<&str>)?;
    let sep = PredefinedMenuItem::separator(app)?;
    let quit_item = MenuItem::with_id(app, "quit", "退出择栖", true, None::<&str>)?;

    let menu = Menu::with_items(app, &[&open_item, &logs_item, &data_item, &sep, &quit_item])?;

    let mut builder = TrayIconBuilder::with_id("zeqi-tray")
        .menu(&menu)
        .tooltip("择栖 ZeQi · AI 求职决策工作台")
        // macOS 菜单栏惯例是左键展开菜单；其余平台保留左键唤回窗口、右键出菜单。
        .show_menu_on_left_click(cfg!(target_os = "macos"))
        .on_menu_event(|app, event| match event.id().as_ref() {
            "open" => show_and_focus_main(app),
            "logs" => {
                let _ = open_logs_dir(app.clone());
            }
            "data" => {
                let dir = app
                    .state::<AppState>()
                    .layout
                    .lock()
                    .ok()
                    .and_then(|g| {
                        g.as_ref().map(|l| {
                            l.data_dir
                                .clone()
                                .unwrap_or_else(|| l.work_dir.clone())
                        })
                    })
                    .unwrap_or_else(|| PathBuf::from("."));
                let _ = fs::create_dir_all(&dir);
                let _ = open_path_in_os(&dir);
            }
            "quit" => {
                initiate_app_exit(app);
            }
            _ => {}
        });

    #[cfg(not(target_os = "macos"))]
    {
        builder = builder.on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_and_focus_main(tray.app_handle());
            }
        });
    }

    // 品牌图标是实心彩色圆角方块，不做 template 处理（macOS 默认 false）：
    // 一旦按模板取 alpha 通道，整块都会渲染成不透明黑色剪影。
    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }
    builder.build(app)?;
    Ok(())
}
