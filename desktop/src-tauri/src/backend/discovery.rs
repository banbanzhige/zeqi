use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

#[cfg(any(target_os = "macos", test))]
use crate::platform;
use crate::state::LaunchLayout;
#[cfg(any(target_os = "macos", test))]
use crate::updater;

/// `APP_BUNDLE` 布局严格限定仅使用已签名应用包内自带的 JRE，禁止回退宿主机 `JAVA_HOME` 或 `PATH`。
#[cfg(any(target_os = "macos", test))]
fn find_bundled_java_only(runtime_dir: &Path) -> Option<PathBuf> {
    let base = runtime_dir.join("jre").join("bin");
    #[cfg(windows)]
    let candidates = [base.join("javaw.exe"), base.join("java.exe")];
    #[cfg(not(windows))]
    let candidates = [base.join("java")];
    candidates.into_iter().find(|cand| cand.is_file())
}

fn find_java_executable(runtime_dir: Option<&Path>, repo_root: Option<&Path>) -> Option<PathBuf> {
    let candidates_in = |base: &Path| -> Vec<PathBuf> {
        #[cfg(windows)]
        {
            vec![
                base.join("bin").join("javaw.exe"),
                base.join("bin").join("java.exe"),
            ]
        }
        #[cfg(not(windows))]
        {
            vec![base.join("bin").join("java")]
        }
    };

    // 1. 便携内置精简 JRE（优先级最高）
    if let Some(rt) = runtime_dir {
        for cand in candidates_in(&rt.join("jre")) {
            if cand.is_file() {
                return Some(cand);
            }
        }
    }

    // 2. 环境变量 JAVA_HOME
    if let Ok(java_home) = std::env::var("JAVA_HOME") {
        let trimmed = java_home.trim();
        if !trimmed.is_empty() {
            for cand in candidates_in(Path::new(trimmed)) {
                if cand.is_file() {
                    return Some(cand);
                }
            }
        }
    }

    // 3. 开发仓库外层 ../.tools/jdk21/*
    if let Some(root) = repo_root {
        if let Some(parent) = root.parent() {
            let jdk_dir = parent.join(".tools").join("jdk21");
            if let Ok(entries) = fs::read_dir(&jdk_dir) {
                for entry in entries.flatten() {
                    for cand in candidates_in(&entry.path()) {
                        if cand.is_file() {
                            return Some(cand);
                        }
                    }
                }
            }
        }
    }

    // 4. PATH 兜底
    #[cfg(windows)]
    {
        if let Ok(path_env) = std::env::var("PATH") {
            for entry in std::env::split_paths(&path_env) {
                let javaw = entry.join("javaw.exe");
                if javaw.is_file() {
                    return Some(javaw);
                }
                let java = entry.join("java.exe");
                if java.is_file() {
                    return Some(java);
                }
            }
        }
    }
    #[cfg(not(windows))]
    {
        if let Ok(path_env) = std::env::var("PATH") {
            for entry in std::env::split_paths(&path_env) {
                let java = entry.join("java");
                if java.is_file() {
                    return Some(java);
                }
            }
        }
    }

    None
}

fn find_repo_jar(repo_root: &Path) -> Option<PathBuf> {
    let libs = repo_root.join("build").join("libs");
    let current_version_jar = libs.join(format!("zeqi-{}.jar", env!("CARGO_PKG_VERSION")));
    if current_version_jar.is_file() {
        return Some(current_version_jar);
    }
    let mut candidates: Vec<(SystemTime, PathBuf)> = Vec::new();
    if let Ok(entries) = fs::read_dir(&libs) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.extension().and_then(|e| e.to_str()) == Some("jar") {
                let name = p.file_name().and_then(|n| n.to_str()).unwrap_or("");
                if !name.ends_with("-plain.jar") {
                    let modified = p
                        .metadata()
                        .and_then(|m| m.modified())
                        .unwrap_or(UNIX_EPOCH);
                    candidates.push((modified, p));
                }
            }
        }
    }
    candidates.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| b.1.cmp(&a.1)));
    candidates.into_iter().next().map(|(_, p)| p)
}

#[cfg(any(target_os = "macos", test))]
fn discover_app_bundle_layout(
    exe_dir: &Path,
    home: Option<&Path>,
) -> Option<Result<LaunchLayout, String>> {
    discover_app_bundle_layout_with_shell(exe_dir, home, env!("CARGO_PKG_VERSION"))
}

#[cfg(any(target_os = "macos", test))]
fn discover_app_bundle_layout_with_shell(
    exe_dir: &Path,
    home: Option<&Path>,
    shell_version: &str,
) -> Option<Result<LaunchLayout, String>> {
    if !platform::is_app_bundle_exe_dir(exe_dir) {
        return None;
    }
    let contents_dir = exe_dir.parent()?;
    let bundle_root = contents_dir.parent();
    let resources = contents_dir.join("Resources");
    let bundle_jar = resources.join("app").join("zeqi.jar");
    if !bundle_jar.is_file() {
        return Some(Err(format!(
            "macOS 应用包缺少后端程序 {}，请重新下载完整安装包。",
            bundle_jar.display()
        )));
    }
    let Some(valid_home) = home.filter(|h| !h.as_os_str().is_empty() && h.is_absolute()) else {
        return Some(Err(
            "无法解析有效的用户主目录 HOME，为避免个人数据落入临时目录已中止启动。".to_string(),
        ));
    };
    let runtime_dir = resources.join("runtime");
    let data_dir = platform::app_bundle_data_dir(valid_home);
    let overlay_dir = platform::app_bundle_overlay_dir(valid_home);
    let logs_dir = data_dir.join("logs");
    let db_dir = data_dir.join("db");
    if platform::is_path_inside_bundle(&data_dir, exe_dir)
        || platform::is_path_inside_bundle(&overlay_dir, exe_dir)
        || platform::is_path_inside_bundle(&logs_dir, exe_dir)
        || platform::is_path_inside_bundle(&db_dir, exe_dir)
    {
        return Some(Err(format!(
            "当前 HOME（{}）会导致用户数据、覆层或日志/数据库子目录落入已签名的应用包内部，已中止启动以保护签名完整性。",
            valid_home.display()
        )));
    }
    // 严格锁定仅从已签名 .app 内启动 JRE，严禁回退 JAVA_HOME / PATH
    let java_exe = match find_bundled_java_only(&runtime_dir) {
        Some(java) => java,
        None => {
            return Some(Err(format!(
                "未找到应用包内置的 Java 21 运行时（已检查 {}）。请重新下载完整安装包，不要依赖系统 JAVA_HOME。",
                runtime_dir.join("jre").display()
            )));
        }
    };

    let bundle_template_db = resources.join("app").join("template").join("zeqi.db");
    let bundle_template_opt = bundle_template_db.is_file().then_some(bundle_template_db);
    let bundle_version = updater::read_app_version(&bundle_jar)
        .unwrap_or_else(|_| updater::normalize_version(shell_version));

    let (
        jar_path,
        template_db,
        active_app_dir,
        patchright_driver_override,
        overlay_active,
        stale_overlay_to_cleanup,
    ) = match updater::resolve_verified_active_overlay(
        &overlay_dir,
        &data_dir,
        bundle_root,
        &bundle_version,
        shell_version,
    ) {
        updater::OverlayColdBootResolution::UseOverlay(verified) => (
            verified.jar_path,
            verified.template_db.or(bundle_template_opt),
            Some(verified.version_dir),
            Some(verified.driver_dir),
            true,
            None,
        ),
        updater::OverlayColdBootResolution::UseBundleBaseline {
            stale_overlay_to_cleanup,
            ..
        } => (
            bundle_jar,
            bundle_template_opt,
            None,
            None,
            false,
            stale_overlay_to_cleanup,
        ),
    };

    Some(Ok(LaunchLayout {
        mode: "APP_BUNDLE",
        work_dir: resources.clone(),
        jar_path,
        java_exe,
        runtime_dir: Some(runtime_dir),
        data_dir: Some(data_dir),
        template_db,
        launcher_log: logs_dir.join("launcher.log"),
        logs_dir,
        bundle_resources_dir: Some(resources),
        overlay_root_dir: Some(overlay_dir),
        active_app_dir,
        patchright_driver_override,
        overlay_active,
        stale_overlay_to_cleanup,
        update_mode: "overlay",
    }))
}

pub(super) fn discover_launch_layout() -> Result<LaunchLayout, String> {
    let exe_dir = std::env::current_exe()
        .map_err(|e| format!("无法获取当前可执行文件路径: {e}"))?
        .parent()
        .ok_or_else(|| "无法解析程序所在目录".to_string())?
        .to_path_buf();

    // 0. macOS .app 包：<ZeQi.app>/Contents/Resources/app/zeqi.jar，数据放用户目录
    #[cfg(target_os = "macos")]
    {
        let home = platform::usable_home_dir();
        if let Some(result) = discover_app_bundle_layout(&exe_dir, home.as_deref()) {
            return result;
        }
    }

    // 1. 便携分发目录：<exe_dir>/app/zeqi.jar
    let portable_jar = exe_dir.join("app").join("zeqi.jar");
    if portable_jar.is_file() {
        let runtime_dir = exe_dir.join("runtime");
        let data_dir = exe_dir.join("data");
        let logs_dir = data_dir.join("logs");
        let template_db = exe_dir.join("app").join("template").join("zeqi.db");
        let java_exe = find_java_executable(Some(&runtime_dir), None).ok_or_else(|| {
            format!(
                "未找到 Java 21 运行时（已检查 {} 与系统 JAVA_HOME）。请确认安装包 runtime/jre 目录完整。",
                runtime_dir.join("jre").display()
            )
        })?;
        return Ok(LaunchLayout {
            mode: "PORTABLE",
            work_dir: exe_dir.clone(),
            jar_path: portable_jar,
            java_exe,
            runtime_dir: Some(runtime_dir),
            data_dir: Some(data_dir),
            template_db: template_db.is_file().then_some(template_db),
            launcher_log: logs_dir.join("launcher.log"),
            logs_dir,
            bundle_resources_dir: None,
            overlay_root_dir: None,
            active_app_dir: None,
            patchright_driver_override: None,
            overlay_active: false,
            stale_overlay_to_cleanup: None,
            update_mode: "portable",
        });
    }

    // 2. 开发调试模式：从 exe 目录或当前目录向上寻找源码仓库根目录
    let mut probe = Some(exe_dir.as_path());
    while let Some(dir) = probe {
        if dir.join("build.gradle.kts").is_file() {
            let jar_path = find_repo_jar(dir).ok_or_else(|| {
                format!(
                    "开发模式下未找到后端 JAR（请先在仓库目录执行 gradlew bootJar）：{}",
                    dir.join("build").join("libs").display()
                )
            })?;
            let runtime_opt = dir.join("runtime");
            let runtime_dir = runtime_opt.is_dir().then_some(runtime_opt);
            let java_exe = find_java_executable(runtime_dir.as_deref(), Some(dir))
                .ok_or_else(|| "未找到 JDK/JRE 21，请配置 JAVA_HOME 或保留 ../.tools/jdk21".to_string())?;
            let logs_dir = dir.join("target").join("logs");
            return Ok(LaunchLayout {
                mode: "DEV_REPO",
                work_dir: dir.to_path_buf(),
                jar_path,
                java_exe,
                runtime_dir,
                data_dir: None,
                template_db: None,
                launcher_log: logs_dir.join("launcher.log"),
                logs_dir,
                bundle_resources_dir: None,
                overlay_root_dir: None,
                active_app_dir: None,
                patchright_driver_override: None,
                overlay_active: false,
                stale_overlay_to_cleanup: None,
                update_mode: "none",
            });
        }
        probe = dir.parent();
    }

    Err(format!(
        "未找到择栖核心程序 app/zeqi.jar（当前目录: {}），请重新解压完整分发包。",
        exe_dir.display()
    ))
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::path::PathBuf;

    use super::{discover_app_bundle_layout, find_repo_jar};

    #[test]
    fn find_repo_jar_prefers_current_crate_version_over_older_jars() {
        let tmp = std::env::temp_dir().join(format!("zeqi-jar-test-{}", std::process::id()));
        let libs = tmp.join("build").join("libs");
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&libs).expect("create libs");
        fs::write(libs.join("zeqi-1.0.0.jar"), b"old").expect("write old jar");
        let expected_name = format!("zeqi-{}.jar", env!("CARGO_PKG_VERSION"));
        fs::write(libs.join(&expected_name), b"new").expect("write current jar");
        fs::write(libs.join("zeqi-9.9.9-plain.jar"), b"plain").expect("write plain jar");

        let found = find_repo_jar(&tmp).expect("should find jar");
        assert_eq!(found.file_name().and_then(|n| n.to_str()), Some(expected_name.as_str()));
        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn app_bundle_layout_uses_user_library_data_dir_and_rejects_missing_home() {
        let tmp = std::env::temp_dir().join(format!("zeqi-bundle-layout-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        let exe_dir = tmp.join("ZeQi.app").join("Contents").join("MacOS");
        let res_dir = tmp.join("ZeQi.app").join("Contents").join("Resources");
        let home_dir = tmp.join("fake-home");
        fs::create_dir_all(&exe_dir).expect("create MacOS");
        fs::create_dir_all(res_dir.join("app").join("template")).expect("create app");
        fs::create_dir_all(res_dir.join("runtime").join("jre").join("bin")).expect("create jre");
        fs::create_dir_all(&home_dir).expect("create home");

        fs::write(res_dir.join("app").join("zeqi.jar"), b"jar").expect("write jar");
        fs::write(res_dir.join("app").join("template").join("zeqi.db"), b"db").expect("write db");
        #[cfg(windows)]
        let fake_java = res_dir.join("runtime").join("jre").join("bin").join("java.exe");
        #[cfg(not(windows))]
        let fake_java = res_dir.join("runtime").join("jre").join("bin").join("java");
        fs::write(&fake_java, b"java").expect("write java");

        let layout = discover_app_bundle_layout(&exe_dir, Some(&home_dir))
            .expect("bundle recognized")
            .expect("valid bundle layout");
        assert_eq!(layout.mode, "APP_BUNDLE");
        assert_eq!(layout.work_dir, res_dir);
        assert_eq!(layout.jar_path, res_dir.join("app").join("zeqi.jar"));
        assert_eq!(layout.java_exe, fake_java);
        let expected_data = home_dir
            .join("Library")
            .join("Application Support")
            .join("ZeQi")
            .join("data");
        assert_eq!(layout.data_dir, Some(expected_data.clone()));
        assert_eq!(layout.logs_dir, expected_data.join("logs"));
        assert_eq!(
            layout.template_db,
            Some(res_dir.join("app").join("template").join("zeqi.db"))
        );

        for bad_home in [
            None,
            Some(PathBuf::from("")),
            Some(PathBuf::from("relative/home")),
            Some(tmp.join("ZeQi.app").join("Contents")),
        ] {
            let err = discover_app_bundle_layout(&exe_dir, bad_home.as_deref())
                .expect("bundle recognized")
                .expect_err("must reject missing, relative, or in-bundle HOME without falling back to /tmp");
            assert!(err.contains("HOME"), "unexpected error: {err}");
        }

        // 非 .app 路径返回 None（继续走便携/开发模式），不误判为应用包。
        assert!(discover_app_bundle_layout(&tmp.join("ZeQi").join("Contents").join("MacOS"), Some(&home_dir)).is_none());

        // .app 内缺少 jar 时应直接报错，而不是静默回退到开发态或包内写盘。
        fs::remove_file(res_dir.join("app").join("zeqi.jar")).expect("remove jar");
        let missing_jar_err = discover_app_bundle_layout(&exe_dir, Some(&home_dir))
            .expect("bundle recognized")
            .expect_err("must fail when jar missing");
        assert!(missing_jar_err.contains("zeqi.jar"), "unexpected error: {missing_jar_err}");

        // .app 内缺少内置 JRE 时严禁回退 JAVA_HOME / PATH
        fs::write(res_dir.join("app").join("zeqi.jar"), b"jar").expect("restore jar");
        fs::remove_file(&fake_java).expect("remove bundled java");
        let missing_jre_err = discover_app_bundle_layout(&exe_dir, Some(&home_dir))
            .expect("bundle recognized")
            .expect_err("must reject missing bundled jre without falling back to system java");
        assert!(missing_jre_err.contains("Java 21"), "unexpected error: {missing_jre_err}");

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn app_bundle_activates_verified_overlay_and_defers_stale_cleanup_when_bundle_is_newer() {
        use std::io::Write;
        use zip::write::SimpleFileOptions;

        let base = std::fs::canonicalize(std::env::temp_dir()).unwrap_or_else(|_| std::env::temp_dir());
        let tmp = base.join(format!("zeqi-bundle-overlay-disc-{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        let exe_dir = tmp.join("ZeQi.app").join("Contents").join("MacOS");
        let res_dir = tmp.join("ZeQi.app").join("Contents").join("Resources");
        let home_dir = tmp.join("home");
        fs::create_dir_all(&exe_dir).unwrap();
        fs::create_dir_all(res_dir.join("app").join("template")).unwrap();
        fs::create_dir_all(res_dir.join("runtime").join("jre").join("bin")).unwrap();
        fs::create_dir_all(&home_dir).unwrap();

        let write_jar = |p: &PathBuf, ver: &str| {
            let f = fs::File::create(p).unwrap();
            let mut zw = zip::ZipWriter::new(f);
            zw.start_file(
                "BOOT-INF/classes/META-INF/build-info.properties",
                SimpleFileOptions::default(),
            )
            .unwrap();
            zw.write_all(format!("build.version={ver}\n").as_bytes())
                .unwrap();
            zw.finish().unwrap();
        };

        write_jar(&res_dir.join("app").join("zeqi.jar"), "1.2.8");
        fs::write(res_dir.join("app").join("template").join("zeqi.db"), b"tpl").unwrap();
        #[cfg(windows)]
        let fake_java = res_dir.join("runtime").join("jre").join("bin").join("java.exe");
        #[cfg(not(windows))]
        let fake_java = res_dir.join("runtime").join("jre").join("bin").join("java");
        fs::write(&fake_java, b"java").unwrap();

        let data_dir = crate::platform::app_bundle_data_dir(&home_dir);
        let overlay_dir = crate::platform::app_bundle_overlay_dir(&home_dir);
        let ver_dir = overlay_dir.join("versions").join("1.2.9");
        fs::create_dir_all(&data_dir).unwrap();
        fs::create_dir_all(ver_dir.join("app").join("template")).unwrap();
        fs::create_dir_all(ver_dir.join("runtime").join("patchright-driver").join("package")).unwrap();
        write_jar(&ver_dir.join("app").join("zeqi.jar"), "1.2.9");
        fs::write(ver_dir.join("app").join("template").join("zeqi.db"), b"tpl-129").unwrap();
        fs::write(
            ver_dir.join("runtime").join("patchright-driver").join("package").join("cli.js"),
            b"cli-129",
        )
        .unwrap();
        let jar_sha = crate::updater::sha256_file_hex(&ver_dir.join("app").join("zeqi.jar")).unwrap();
        let ptr = crate::updater::OverlayActivePointer {
            schema_version: 1,
            active_version: "1.2.9".into(),
            jar_sha256: jar_sha,
            min_shell_version: Some("1.2.8".into()),
            previous_version: None,
            previous_jar_sha256: None,
            previous_min_shell_version: None,
            shell_version: "1.2.8".into(),
            updated_at: "1".into(),
        };
        fs::write(
            overlay_dir.join("active.json"),
            serde_json::to_vec_pretty(&ptr).unwrap(),
        )
        .unwrap();

        // 1. overlay 1.2.9 > bundle 1.2.8 -> 激活覆层，但 JRE 与 runtime_dir 仍锁定在 .app 内
        let layout = super::discover_app_bundle_layout_with_shell(&exe_dir, Some(&home_dir), "1.2.8")
            .unwrap()
            .unwrap();
        assert!(layout.overlay_active);
        assert!(layout.supports_hot_update());
        assert_eq!(layout.jar_path, ver_dir.join("app").join("zeqi.jar"));
        assert_eq!(layout.java_exe, fake_java);
        assert_eq!(layout.runtime_dir, Some(res_dir.join("runtime")));
        assert_eq!(layout.active_app_dir, Some(ver_dir.clone()));
        assert_eq!(
            layout.patchright_driver_override,
            Some(ver_dir.join("runtime").join("patchright-driver"))
        );
        assert!(layout.stale_overlay_to_cleanup.is_none());

        // 2. 用户拖入新版 DMG（bundle 1.2.10 >= overlay 1.2.9）-> 切回 .app 且延迟清理（不提前删目录）
        write_jar(&res_dir.join("app").join("zeqi.jar"), "1.2.10");
        let newer = super::discover_app_bundle_layout_with_shell(&exe_dir, Some(&home_dir), "1.2.10")
            .unwrap()
            .unwrap();
        assert!(!newer.overlay_active);
        assert_eq!(newer.jar_path, res_dir.join("app").join("zeqi.jar"));
        assert_eq!(newer.stale_overlay_to_cleanup.as_deref(), Some("1.2.10"));
        assert!(
            ver_dir.is_dir(),
            "新版 DMG 启动验证前不得提前删除旧覆层"
        );

        let _ = fs::remove_dir_all(&tmp);
    }
}
