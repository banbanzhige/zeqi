use std::fs;
use std::path::PathBuf;
use std::sync::atomic::Ordering;

use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::TrayIconBuilder;
#[cfg(not(target_os = "macos"))]
use tauri::tray::{MouseButton, MouseButtonState, TrayIconEvent};
use tauri::{AppHandle, Manager};

use crate::backend::{open_logs_dir, stop_backend_gracefully};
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
    if app.state::<AppState>().quitting.swap(true, Ordering::SeqCst) {
        return;
    }
    let handle = app.clone();
    std::thread::spawn(move || {
        stop_backend_gracefully(&handle, true);
        handle.exit(0);
    });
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
