fn main() {
    tauri_build::try_build(
        tauri_build::Attributes::new().app_manifest(
            tauri_build::AppManifest::new().commands(&[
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
            ]),
        ),
    )
    .expect("failed to run tauri-build");
}
