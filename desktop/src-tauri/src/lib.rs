mod backend;
mod close_behavior;
mod commands;
mod platform;
#[cfg(unix)]
mod signals;
mod state;
mod theme;
mod tray;
pub mod updater;

use std::sync::atomic::Ordering;

use tauri::webview::{DownloadEvent, PageLoadEvent};
use tauri::{Manager, WebviewUrl, WebviewWindowBuilder, WindowEvent};

use backend::{append_fallback_launcher_log, spawn_backend_worker, stop_backend_gracefully};
use close_behavior::{is_loopback_workbench_url, CloseBehavior};
use platform::open_external_url;
use state::AppState;
use theme::{apply_window_theme, load_preferred_window_theme};
use tray::{initiate_app_exit, setup_tray, show_and_focus_main};

const DISPATCH_CLOSE_PROMPT_JS: &str = r#"(() => {
  if (typeof window.__zeqiRequestClosePrompt === 'function') {
    window.__zeqiRequestClosePrompt();
  } else {
    window.__zeqiPendingClosePrompt = true;
  }
})();"#;

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .manage(AppState::new())
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            show_and_focus_main(app);
        }))
        .invoke_handler(commands::invoke_handler())
        .setup(|app| {
            let app_handle = app.handle().clone();
            // 托盘图标创建失败不应阻断整个桌面壳启动（例如受限 Windows 环境下
            // 临时图标文件写入返回“拒绝访问”时），降级为记录日志并继续启动主窗口。
            let state = app.state::<AppState>();
            match setup_tray(&app_handle) {
                Ok(()) => state.set_tray_available(true),
                Err(err) => {
                    let detail = err.to_string();
                    eprintln!("[zeqi] 托盘初始化失败，已降级为无托盘模式（不影响主窗口与后端）: {detail}");
                    if let Ok(mut guard) = state.tray_init_error.lock() {
                        *guard = Some(detail);
                    }
                }
            }

            let main_win = WebviewWindowBuilder::new(
                app,
                "main",
                WebviewUrl::App("index.html".into()),
            )
            .title("择栖 ZeQi · AI 求职决策工作台")
            .inner_size(1400.0, 900.0)
            .min_inner_size(1024.0, 680.0)
            .center()
            .resizable(true)
            .on_page_load(|window, event| {
                if matches!(event.event(), PageLoadEvent::Started) {
                    let st = window.state::<AppState>();
                    let owner = st.exit_prompt.lock().ok().and_then(|g| g.clone());
                    if let Some(id) = owner {
                        let _ = tray::respond_to_exit(window.app_handle(), &id, "cancel");
                    }
                    st.close_prompt_ready.store(false, Ordering::SeqCst);
                    st.pending_close_prompt.store(false, Ordering::SeqCst);
                }
                let url = event.url();
                if (url.scheme() == "tauri" || url.host_str() == Some("tauri.localhost"))
                    && (url.path() == "/" || url.path() == "/index.html")
                {
                    if let Ok(mut splash) = window.state::<AppState>().splash_url.lock() {
                        *splash = Some(url.clone());
                    }
                }
            })
            .on_navigation(|url| {
                // 允许 tauri 内部启动页与本机回环工作台；外部网页链接（如 Boss 岗位原链/背调来源）交由系统浏览器打开
                let scheme = url.scheme();
                if scheme == "tauri" || scheme == "asset" {
                    return true;
                }
                if scheme == "http" || scheme == "https" {
                    let host = url.host_str().unwrap_or("");
                    if host == "127.0.0.1" || host == "localhost" || host == "tauri.localhost" {
                        return true;
                    }
                    open_external_url(url.as_str());
                    return false;
                }
                true
            })
            .on_new_window(|url, _features| {
                // target="_blank" 外链统一交由系统默认浏览器打开，避免弹出多余 WebView2 窗口
                let scheme = url.scheme();
                if scheme == "http" || scheme == "https" {
                    open_external_url(url.as_str());
                }
                tauri::webview::NewWindowResponse::Deny
            })
            .on_download(|webview, event| {
                if let DownloadEvent::Requested { destination, .. } = event {
                    let dl_dir = webview.app_handle().path().download_dir().ok();
                    match platform::resolve_download_destination(dl_dir.as_deref(), destination.as_path()) {
                        Some(resolved) => {
                            *destination = resolved;
                            return true;
                        }
                        None => return false,
                    }
                }
                true
            })
            .build()
            .map_err(|e| {
                let msg = format!("创建主窗口（WebView2）失败: {e}");
                append_fallback_launcher_log(&msg);
                msg
            })?;

            apply_window_theme(&main_win, load_preferred_window_theme());

            let handle_for_close = app.handle().clone();
            main_win.on_window_event(move |event| {
                if let WindowEvent::CloseRequested { api, .. } = event {
                    let state = handle_for_close.state::<AppState>();
                    if state.quitting.load(Ordering::SeqCst) {
                        return;
                    }
                    api.prevent_close();
                    if state.checking_exit.load(Ordering::SeqCst) {
                        show_and_focus_main(&handle_for_close);
                        return;
                    }
                    match state
                        .get_close_behavior()
                        .effective_for_tray(state.is_tray_available())
                    {
                        CloseBehavior::Tray => {
                            if let Some(w) = handle_for_close.get_webview_window("main") {
                                let _ = w.hide();
                            }
                        }
                        CloseBehavior::Exit => {
                            initiate_app_exit(&handle_for_close);
                        }
                        CloseBehavior::Ask => {
                            if let Some(w) = handle_for_close.get_webview_window("main") {
                                let on_workbench = w
                                    .url()
                                    .ok()
                                    .is_some_and(|u| is_loopback_workbench_url(&u));
                                if on_workbench {
                                    if state.close_prompt_ready.load(Ordering::SeqCst) {
                                        show_and_focus_main(&handle_for_close);
                                        state.pending_close_prompt.store(true, Ordering::SeqCst);
                                        if w.eval(DISPATCH_CLOSE_PROMPT_JS).is_ok() {
                                            return;
                                        }
                                    }
                                    state.pending_close_prompt.store(false, Ordering::SeqCst);
                                    let _ = w.hide();
                                    return;
                                }
                            }
                            // 启动页或错误页可以直接退出。
                            initiate_app_exit(&handle_for_close);
                        }
                    }
                }
            });

            // 从终端直启时，Ctrl+C / kill 必须走同一条优雅停机路径：后端已独立成组，
            // 终端信号不再下发给它，壳按默认处置消亡会让后端残留并占住端口。
            #[cfg(unix)]
            signals::watch(app_handle.clone());

            spawn_backend_worker(app_handle);
            Ok(())
        })
        .build(app_context())
        .expect("启动择栖桌面壳失败")
        .run(|app_handle, event| {
            if let tauri::RunEvent::ExitRequested { ref api, .. } = event {
                if !app_handle.state::<AppState>().quitting.load(Ordering::SeqCst) {
                    api.prevent_exit();
                    initiate_app_exit(app_handle);
                    return;
                }
            }
            if let tauri::RunEvent::Exit = event {
                app_handle
                    .state::<AppState>()
                    .quitting
                    .store(true, Ordering::SeqCst);
                stop_backend_gracefully(app_handle, true);
            }
            // 主窗口隐藏到托盘后，macOS 点击 Dock 图标只派发 Reopen 而不重建窗口，需显式唤回。
            #[cfg(target_os = "macos")]
            if let tauri::RunEvent::Reopen { .. } = event {
                show_and_focus_main(app_handle);
            }
        });
}

/// 全 crate 唯一的 `generate_context!` 展开点。macOS 上每次展开都会定义同名
/// `_EMBED_INFO_PLIST`，因此 `run()` 与单测各展开一处时 `cargo test` 会在编译期报
/// 重复定义；`cargo build` 只涉及一处展开，问题不显形。
fn app_context() -> tauri::Context<tauri::Wry> {
    tauri::generate_context!()
}

#[cfg(test)]
mod tests {
    #[test]
    fn workbench_remote_acl_allows_only_set_window_theme() {
        use tauri::ipc::Origin;

        let mut ctx: tauri::Context<tauri::Wry> = super::app_context();
        let authority = ctx.runtime_authority_mut();
        let loopback_url = tauri::Url::parse("http://127.0.0.1:9527/boss").expect("parse loopback url");
        let loopback_origin = Origin::Remote { url: loopback_url };
        let external_url = tauri::Url::parse("https://example.com/").expect("parse external url");
        let external_origin = Origin::Remote { url: external_url };

        // 工作台回环 HTTP（根路径 / 子路由 / query / localhost）仅允许调用主题与关闭行为命令
        for allowed_url in [
            "http://127.0.0.1:9527/",
            "http://127.0.0.1:9527/boss?tab=config",
            "http://localhost:9527/env-config?tab=ai",
        ] {
            let origin = Origin::Remote {
                url: tauri::Url::parse(allowed_url).expect("parse allowed loopback url"),
            };
            for cmd in [
                "set_window_theme",
                "get_close_behavior",
                "set_close_behavior",
                "perform_window_close",
                "save_exported_file",
                "get_windows_shortcut_status",
                "create_windows_shortcut",
            ] {
                assert!(
                    authority
                        .resolve_access(cmd, "main", "main", &origin)
                        .is_some(),
                    "loopback workbench origin {allowed_url} should be allowed to call {cmd}"
                );
            }
        }
        assert!(
            authority
                .resolve_access("open_logs_dir", "main", "main", &loopback_origin)
                .is_none(),
            "loopback workbench origin must NOT be allowed to call open_logs_dir"
        );
        assert!(
            authority
                .resolve_access("retry_backend", "main", "main", &loopback_origin)
                .is_none(),
            "loopback workbench origin must NOT be allowed to call retry_backend"
        );
        // 任意第三方远端域名一律拒绝
        for cmd in [
            "set_window_theme",
            "get_close_behavior",
            "set_close_behavior",
            "perform_window_close",
            "save_exported_file",
            "get_windows_shortcut_status",
            "create_windows_shortcut",
        ] {
            assert!(
                authority
                    .resolve_access(cmd, "main", "main", &external_origin)
                    .is_none(),
                "external remote origin must NOT be allowed to call {cmd}"
            );
        }
        // 本地启动页允许调用全部启动/主题/关闭行为/导出保存/快捷方式命令
        for cmd in [
            "get_startup_state",
            "open_logs_dir",
            "retry_backend",
            "set_window_theme",
            "get_close_behavior",
            "set_close_behavior",
            "perform_window_close",
            "save_exported_file",
            "get_windows_shortcut_status",
            "create_windows_shortcut",
        ] {
            assert!(
                authority
                    .resolve_access(cmd, "main", "main", &Origin::Local)
                    .is_some(),
                "local splash origin should be allowed to call {cmd}"
            );
        }
    }
}
