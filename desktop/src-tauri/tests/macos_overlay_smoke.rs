//! macOS 云端真机端到端包外覆层热更新冒烟集成测试（仅 `cargo test` 编译，绝不进入 release 二进制）。
//!
//! 由 `.github/workflows/package-macos.yml` 在 `macos-latest` 上传入刚完成签名校验的真实 `ZeQi.app`：
//! `ZEQI_SMOKE_APP="$SMOKE_APP" cargo test --test macos_overlay_smoke -- --ignored --nocapture`

use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use ed25519_dalek::{Signer, SigningKey};
use zip::write::SimpleFileOptions;
use zip::{ZipArchive, ZipWriter};

use zeqi_desktop_lib::updater::{
    apply_pending_overlay_update, cleanup_incomplete_overlay_staging,
    decide_overlay_trial_outcome, finalize_stale_overlay_cleanup_on_health, pending_update_path,
    read_app_version, resolve_verified_active_overlay, sha256_file_hex, ManifestComponent,
    ManifestPayload, OverlayColdBootResolution, OverlayTrialDecision, PendingUpdateDescriptor,
    StagedComponent,
};

fn pick_free_port() -> u16 {
    TcpListener::bind(("127.0.0.1", 0))
        .expect("bind ephemeral port")
        .local_addr()
        .unwrap()
        .port()
}

fn http_get(port: u16, path: &str) -> Option<String> {
    let addr: SocketAddr = ([127, 0, 0, 1], port).into();
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_millis(400)).ok()?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(1)));
    // 使用 HTTP/1.0 禁止 Transfer-Encoding: chunked，同时在解析端仍保留 chunked 解码兜底
    let req = format!("GET {path} HTTP/1.0\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n");
    stream.write_all(req.as_bytes()).ok()?;
    let mut data = Vec::new();
    let _ = stream.read_to_end(&mut data);
    Some(String::from_utf8_lossy(&data).to_string())
}

fn http_post_shutdown(port: u16, token: &str) {
    let addr: SocketAddr = ([127, 0, 0, 1], port).into();
    if let Ok(mut stream) = TcpStream::connect_timeout(&addr, Duration::from_millis(500)) {
        let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
        let req = format!(
            "POST /api/system/shutdown HTTP/1.0\r\nHost: 127.0.0.1:{port}\r\nX-ZeQi-Shutdown-Token: {token}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        );
        let _ = stream.write_all(req.as_bytes());
        let mut buf = [0u8; 256];
        let _ = stream.read(&mut buf);
    }
}

fn decode_chunked_body(raw: &str) -> Option<String> {
    let mut out = String::new();
    let mut rest = raw;
    loop {
        let (size_line, after_size) = rest.split_once("\r\n")?;
        let size_hex = size_line.split(';').next()?.trim();
        let size = usize::from_str_radix(size_hex, 16).ok()?;
        if size == 0 {
            break;
        }
        if after_size.len() < size {
            return None;
        }
        let chunk = after_size.get(..size)?;
        out.push_str(chunk);
        rest = after_size.get(size..)?.strip_prefix("\r\n")?;
    }
    Some(out)
}

fn parse_ready_health_version(resp: &str) -> Option<String> {
    let (head, raw_body) = resp.split_once("\r\n\r\n").or_else(|| resp.split_once("\n\n"))?;
    let status_line = head.lines().next()?;
    if !status_line.contains(" 200 ") {
        return None;
    }
    let is_chunked = head.lines().skip(1).any(|line| {
        let lower = line.to_ascii_lowercase();
        lower.starts_with("transfer-encoding:") && lower.contains("chunked")
    });
    let decoded = if is_chunked {
        decode_chunked_body(raw_body)?
    } else {
        raw_body.to_string()
    };
    let val: serde_json::Value = serde_json::from_str(decoded.trim()).ok()?;
    let status_ok = val.get("status").and_then(|v| v.as_str()) == Some("UP");
    let service_ok = val.get("service").and_then(|v| v.as_str()) == Some("ZeQi");
    let ready_ok = val.get("ready").and_then(|v| v.as_bool()) == Some(true);
    if !status_ok || !service_ok || !ready_ok {
        return None;
    }
    val.get("version")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned)
}

#[test]
fn health_parser_handles_http10_and_chunked_http11_responses() {
    let plain = "HTTP/1.0 200 OK\r\nContent-Type: application/json\r\n\r\n{\"status\":\"UP\",\"service\":\"ZeQi\",\"ready\":true,\"version\":\"9.9.1\"}";
    assert_eq!(parse_ready_health_version(plain).as_deref(), Some("9.9.1"));

    let chunk1 = "{\"status\":\"UP\",\"service\":\"ZeQi\",";
    let chunk2 = "\"ready\":true,\"version\":\"9.9.1\"}";
    let chunked = format!(
        "HTTP/1.1 200 \r\nTransfer-Encoding: chunked\r\nContent-Type: application/json\r\n\r\n{:x}\r\n{}\r\n{:x}\r\n{}\r\n0\r\n\r\n",
        chunk1.len(),
        chunk1,
        chunk2.len(),
        chunk2
    );
    assert_eq!(parse_ready_health_version(&chunked).as_deref(), Some("9.9.1"));

    let not_ready = "HTTP/1.0 200 OK\r\n\r\n{\"status\":\"UP\",\"service\":\"ZeQi\",\"ready\":false,\"version\":\"9.9.1\"}";
    assert_eq!(parse_ready_health_version(not_ready), None);
}

struct SpawnedOverlayBackend {
    child: std::process::Child,
    port: u16,
    token: String,
    live_version: Option<String>,
    early_exit: Option<String>,
}

impl SpawnedOverlayBackend {
    fn shutdown(mut self) {
        if self.child.try_wait().ok().flatten().is_none() {
            http_post_shutdown(self.port, &self.token);
            let stop_deadline = Instant::now() + Duration::from_secs(15);
            while Instant::now() < stop_deadline {
                if self.child.try_wait().ok().flatten().is_some() {
                    break;
                }
                std::thread::sleep(Duration::from_millis(200));
            }
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
    }
}

fn spawn_and_probe_overlay_backend(
    java_bin: &Path,
    res: &Path,
    data_dir: &Path,
    overlay_dir: &Path,
    active_dir: &Path,
    bundle_ver: &str,
    log_tag: &str,
    timeout_secs: u64,
) -> SpawnedOverlayBackend {
    let port = pick_free_port();
    let token = format!("macos-overlay-smoke-{log_tag}");
    let mut child = Command::new(java_bin)
        .current_dir(res)
        .args(["-Dfile.encoding=UTF-8", "-Xms128m", "-Xmx512m", "-jar"])
        .arg(active_dir.join("app").join("zeqi.jar"))
        .env_remove("ZEQI_DB_URL")
        .env_remove("ZEQI_LOG_FILE")
        .env_remove("SPRING_DATASOURCE_URL")
        .env_remove("LOGGING_FILE_NAME")
        .env_remove("PLAYWRIGHT_NODEJS_PATH")
        .env("ZEQI_RUN_MODE", "desktop")
        .env("ZEQI_SHELL_VERSION", bundle_ver)
        .env("ZEQI_UPDATER_PROTOCOL", "2")
        .env("ZEQI_UPDATE_MODE", "overlay")
        .env("ZEQI_OVERLAY_DIR", overlay_dir)
        .env("ZEQI_ACTIVE_APP_DIR", active_dir)
        .env(
            "ZEQI_PATCHRIGHT_DRIVER_DIR",
            active_dir.join("runtime").join("patchright-driver"),
        )
        .env("ZEQI_RUNTIME_DIR", res.join("runtime"))
        .env("ZEQI_DATA_DIR", data_dir)
        .env(
            "ZEQI_DB_TEMPLATE",
            active_dir.join("app").join("template").join("zeqi.db"),
        )
        .env("SERVER_ADDRESS", "127.0.0.1")
        .env("SERVER_PORT", port.to_string())
        .env("ZEQI_SHUTDOWN_TOKEN", &token)
        .stdin(Stdio::null())
        .stdout(Stdio::from(
            File::create(data_dir.join("logs").join(format!("{log_tag}-out.log"))).unwrap(),
        ))
        .stderr(Stdio::from(
            File::create(data_dir.join("logs").join(format!("{log_tag}-err.log"))).unwrap(),
        ))
        .spawn()
        .unwrap_or_else(|e| panic!("spawn overlay backend {log_tag}: {e}"));

    let deadline = Instant::now() + Duration::from_secs(timeout_secs);
    let mut live_version = None;
    let mut early_exit = None;
    while Instant::now() < deadline {
        if let Some(resp) = http_get(port, "/api/health") {
            if let Some(ver) = parse_ready_health_version(&resp) {
                println!("[smoke] {log_tag} 健康检查通过: {resp}");
                live_version = Some(ver);
                break;
            }
        }
        if let Ok(Some(status)) = child.try_wait() {
            early_exit = Some(status.to_string());
            break;
        }
        std::thread::sleep(Duration::from_millis(300));
    }

    SpawnedOverlayBackend {
        child,
        port,
        token,
        live_version,
        early_exit,
    }
}

/// 复制真实 Spring Boot fat JAR 并仅改写 `build-info.properties` 的 `build.version`（保留压缩方式与嵌套 JAR 零压缩要求）。
fn repack_jar_with_version(src_jar: &Path, dst_jar: &Path, new_version: &str) {
    let src_file = File::open(src_jar).expect("open source jar");
    let mut reader = ZipArchive::new(src_file).expect("read source jar");
    let dst_file = File::create(dst_jar).expect("create repacked jar");
    let mut writer = ZipWriter::new(dst_file);

    for i in 0..reader.len() {
        let mut entry = reader.by_index(i).expect("read jar entry");
        let name = entry.name().to_string();
        if name == "BOOT-INF/classes/META-INF/build-info.properties"
            || name == "META-INF/build-info.properties"
        {
            let mut text = String::new();
            entry.read_to_string(&mut text).expect("read build-info");
            let updated: String = text
                .lines()
                .map(|line| {
                    if line.trim_start().starts_with("build.version=") {
                        format!("build.version={new_version}")
                    } else {
                        line.to_string()
                    }
                })
                .collect::<Vec<_>>()
                .join("\n")
                + "\n";
            writer
                .start_file(&name, SimpleFileOptions::default())
                .expect("write build-info header");
            writer
                .write_all(updated.as_bytes())
                .expect("write build-info body");
        } else {
            // 保留原始条目（含 BOOT-INF/lib/*.jar 所需的 STORED 零压缩格式）
            writer
                .raw_copy_file(entry)
                .expect("raw copy jar entry");
        }
    }
    writer.finish().expect("finish repacked jar");
}

fn write_broken_jar(dst_jar: &Path, version: &str) {
    let f = File::create(dst_jar).expect("create broken jar");
    let mut zw = ZipWriter::new(f);
    zw.start_file(
        "BOOT-INF/classes/META-INF/build-info.properties",
        SimpleFileOptions::default(),
    )
    .unwrap();
    zw.write_all(format!("build.version={version}\n").as_bytes())
        .unwrap();
    zw.finish().unwrap();
}

fn add_dir_to_zip(zw: &mut ZipWriter<File>, base: &Path, zip_prefix: &str) {
    let mut stack = vec![base.to_path_buf()];
    while let Some(dir) = stack.pop() {
        for entry in fs::read_dir(&dir).expect("read dir") {
            let entry = entry.expect("dir entry");
            let path = entry.path();
            let rel = path
                .strip_prefix(base)
                .unwrap()
                .to_string_lossy()
                .replace('\\', "/");
            let zip_name = format!("{zip_prefix}/{rel}");
            let meta = fs::symlink_metadata(&path).expect("metadata");
            if meta.is_dir() {
                stack.push(path);
            } else if meta.is_file() {
                zw.start_file(&zip_name, SimpleFileOptions::default())
                    .expect("start zip file");
                let data = fs::read(&path).expect("read driver file");
                zw.write_all(&data).expect("write driver file");
            }
        }
    }
}

fn stage_signed_bundle(
    data_dir: &Path,
    sk: &SigningKey,
    from_ver: &str,
    target_ver: &str,
    jar_path: &Path,
    template_db: &Path,
    driver_dir: &Path,
    shell_ver: &str,
) {
    let allowed = vec![
        "app/zeqi.jar".to_string(),
        "app/template/zeqi.db".to_string(),
        "LICENSE".to_string(),
        "NOTICE".to_string(),
        "THIRD_PARTY_NOTICES.md".to_string(),
        "runtime/patchright-driver".to_string(),
    ];
    let stage_dir = data_dir.join(".updater").join("staging").join(target_ver);
    fs::create_dir_all(&stage_dir).unwrap();
    let zip_name = format!("zeqi-update-v{target_ver}.zip");
    let zip_path = stage_dir.join(&zip_name);

    {
        let f = File::create(&zip_path).expect("create bundle zip");
        let mut zw = ZipWriter::new(f);
        zw.start_file(
            "app/zeqi.jar",
            SimpleFileOptions::default().compression_method(zip::CompressionMethod::Stored),
        )
        .unwrap();
        let mut jar_file = File::open(jar_path).unwrap();
        std::io::copy(&mut jar_file, &mut zw).unwrap();

        zw.start_file("app/template/zeqi.db", SimpleFileOptions::default())
            .unwrap();
        zw.write_all(&fs::read(template_db).unwrap()).unwrap();

        for legal in ["LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md"] {
            zw.start_file(legal, SimpleFileOptions::default()).unwrap();
            zw.write_all(format!("ZeQi {legal} v{target_ver}\n").as_bytes())
                .unwrap();
        }
        add_dir_to_zip(&mut zw, driver_dir, "runtime/patchright-driver");
        zw.finish().unwrap();
    }

    let sha = sha256_file_hex(&zip_path).unwrap();
    let size = fs::metadata(&zip_path).unwrap().len();
    let manifest = ManifestPayload {
        schema_version: 1,
        version: target_ver.into(),
        min_shell_version: Some("1.1.0".into()),
        min_mac_shell_version: Some(shell_ver.into()),
        components: BTreeMap::from([(
            "bundle".into(),
            ManifestComponent {
                version: Some(target_ver.into()),
                kind: "zip-bundle".into(),
                target: ".".into(),
                asset: Some(zip_name.clone()),
                allowed_entries: allowed.clone(),
                size,
                sha256: sha.clone(),
            },
        )]),
    };
    let manifest_bytes = serde_json::to_vec(&manifest).unwrap();
    let sig_b64 = BASE64.encode(sk.sign(&manifest_bytes).to_bytes());
    let pending = PendingUpdateDescriptor {
        schema_version: 1,
        from_version: from_ver.into(),
        target_version: target_ver.into(),
        created_at: Some("2026-12-22T00:00:00Z".into()),
        mode: Some("NOW".into()),
        manifest_base64: BASE64.encode(&manifest_bytes),
        signature_base64: sig_b64,
        db_backup_path: None,
        database_path: None,
        components: vec![StagedComponent {
            id: "bundle".into(),
            kind: "zip-bundle".into(),
            target: ".".into(),
            staged_relative_path: format!(".updater/staging/{target_ver}/{zip_name}"),
            allowed_entries: allowed,
            sha256: sha,
            size,
            version: Some(target_ver.into()),
        }],
    };
    fs::write(
        pending_update_path(data_dir),
        serde_json::to_vec(&pending).unwrap(),
    )
    .unwrap();
}

#[test]
#[ignore]
fn macos_real_app_bundle_overlay_upgrade_rollback_and_delayed_eviction_smoke() {
    let app_path = PathBuf::from(
        std::env::var("ZEQI_SMOKE_APP")
            .expect("请设置环境变量 ZEQI_SMOKE_APP 指向已签名 ZeQi.app"),
    );
    let app_canon = fs::canonicalize(&app_path).expect("canonicalize ZeQi.app");
    let res = app_canon.join("Contents").join("Resources");
    let bundle_jar = res.join("app").join("zeqi.jar");
    let bundle_tpl = res.join("app").join("template").join("zeqi.db");
    let bundle_driver = res.join("runtime").join("patchright-driver");
    let java_bin = res.join("runtime").join("jre").join("bin").join("java");
    assert!(bundle_jar.is_file(), "missing {}", bundle_jar.display());
    assert!(java_bin.is_file(), "missing {}", java_bin.display());

    let bundle_ver = read_app_version(&bundle_jar).expect("read bundle version");
    println!("[smoke] 真实 ZeQi.app 基线版本: v{bundle_ver}");

    let temp_root = fs::canonicalize(std::env::temp_dir())
        .unwrap_or_else(|_| std::env::temp_dir())
        .join(format!(
            "zeqi-mac-overlay-smoke-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
    let support_dir = temp_root.join("Library").join("Application Support").join("ZeQi");
    let data_dir = support_dir.join("data");
    let overlay_dir = support_dir.join("overlay");
    let work_artifacts = temp_root.join("artifacts");
    fs::create_dir_all(data_dir.join("logs")).unwrap();
    fs::create_dir_all(&work_artifacts).unwrap();

    let sk = SigningKey::from_bytes(&[42u8; 32]);
    let pk = sk.verifying_key().to_bytes();

    // ----------------------------------------------------------------- 1. 首次覆层升级 -> 9.9.1
    let upgraded_jar = work_artifacts.join("zeqi-9.9.1.jar");
    repack_jar_with_version(&bundle_jar, &upgraded_jar, "9.9.1");
    stage_signed_bundle(
        &data_dir,
        &sk,
        &bundle_ver,
        "9.9.1",
        &upgraded_jar,
        &bundle_tpl,
        &bundle_driver,
        &bundle_ver,
    );

    let tx_991 = apply_pending_overlay_update(
        &overlay_dir,
        &data_dir,
        &res,
        Some(&app_canon),
        &bundle_jar,
        &bundle_ver,
        &pk,
    )
    .expect("apply overlay 9.9.1")
    .expect("has overlay tx");

    let candidate_dir = tx_991.candidate_dir().to_path_buf();
    let booted_991 = spawn_and_probe_overlay_backend(
        &java_bin,
        &res,
        &data_dir,
        &overlay_dir,
        &candidate_dir,
        &bundle_ver,
        "overlay-991",
        55,
    );
    assert_eq!(
        decide_overlay_trial_outcome(
            &tx_991.target_version,
            booted_991.live_version.as_deref(),
            booted_991.early_exit.as_deref(),
        ),
        OverlayTrialDecision::Commit,
        "覆层 v9.9.1 必须通过生产共用试运行判定"
    );

    let update_status =
        http_get(booted_991.port, "/api/system/update/status").expect("query update status");
    println!("[smoke] 覆层 v9.9.1 更新状态: {update_status}");
    assert!(update_status.contains("\"autoApplySupported\":true"));
    assert!(update_status.contains("\"updateMode\":\"overlay\""));
    assert!(update_status.contains("\"platformOs\":\"mac\""));

    booted_991.shutdown();

    tx_991.commit().expect("commit overlay 9.9.1");
    let active_991 = match resolve_verified_active_overlay(
        &overlay_dir,
        &data_dir,
        Some(&app_canon),
        &bundle_ver,
        &bundle_ver,
    ) {
        OverlayColdBootResolution::UseOverlay(v) => v,
        other => panic!("expected UseOverlay 9.9.1 after commit, got {other:?}"),
    };
    assert_eq!(active_991.version, "9.9.1");

    // ----------------------------------------------------------------- 2. 损坏 JAR 走生产共用回滚决策 -> 重启 9.9.1 并验证健康
    let broken_jar = work_artifacts.join("zeqi-9.9.2-broken.jar");
    write_broken_jar(&broken_jar, "9.9.2");
    stage_signed_bundle(
        &data_dir,
        &sk,
        "9.9.1",
        "9.9.2",
        &broken_jar,
        &bundle_tpl,
        &bundle_driver,
        &bundle_ver,
    );
    let tx_broken = apply_pending_overlay_update(
        &overlay_dir,
        &data_dir,
        &res,
        Some(&app_canon),
        &active_991.jar_path,
        &bundle_ver,
        &pk,
    )
    .expect("apply broken 9.9.2")
    .expect("has broken tx");

    let broken_probe = spawn_and_probe_overlay_backend(
        &java_bin,
        &res,
        &data_dir,
        &overlay_dir,
        tx_broken.candidate_dir(),
        &bundle_ver,
        "overlay-992-broken",
        20,
    );
    let trial_decision = decide_overlay_trial_outcome(
        &tx_broken.target_version,
        broken_probe.live_version.as_deref(),
        broken_probe.early_exit.as_deref(),
    );
    broken_probe.shutdown();
    match trial_decision {
        OverlayTrialDecision::Rollback(reason) => {
            println!("[smoke] 损坏 v9.9.2 触发生产共用回滚决策: {reason}");
            tx_broken.rollback().expect("rollback broken 9.9.2");
        }
        OverlayTrialDecision::Commit => panic!("broken 9.9.2 jar must trigger Rollback decision"),
    }

    let after_rollback = match resolve_verified_active_overlay(
        &overlay_dir,
        &data_dir,
        Some(&app_canon),
        &bundle_ver,
        &bundle_ver,
    ) {
        OverlayColdBootResolution::UseOverlay(v) => v,
        other => panic!("expected rollback back to 9.9.1, got {other:?}"),
    };
    assert_eq!(after_rollback.version, "9.9.1");
    assert!(!overlay_dir.join("versions").join("9.9.2").exists());

    // 真实拉起回滚后的 v9.9.1 后端，验证 /api/health 返回版本 9.9.1 且 ready=true
    let recovered_991 = spawn_and_probe_overlay_backend(
        &java_bin,
        &res,
        &data_dir,
        &overlay_dir,
        &after_rollback.version_dir,
        &bundle_ver,
        "overlay-991-after-rollback",
        55,
    );
    assert_eq!(
        recovered_991.live_version.as_deref(),
        Some("9.9.1"),
        "回滚后重新拉起的 v9.9.1 必须通过 /api/health 就绪校验"
    );
    recovered_991.shutdown();

    // ----------------------------------------------------------------- 3. 中断暂存清理 + 新 DMG 失败保留 / 成功淘汰
    let orphan_stage = overlay_dir.join("versions").join(".stage-9.9.3-aborted");
    fs::create_dir_all(&orphan_stage).unwrap();
    assert_eq!(
        cleanup_incomplete_overlay_staging(&overlay_dir, &data_dir, Some(&app_canon)).unwrap(),
        1
    );

    match resolve_verified_active_overlay(
        &overlay_dir,
        &data_dir,
        Some(&app_canon),
        "9.9.5",
        "9.9.5",
    ) {
        OverlayColdBootResolution::UseBundleBaseline {
            stale_overlay_to_cleanup,
            ..
        } => assert_eq!(stale_overlay_to_cleanup.as_deref(), Some("9.9.5")),
        other => panic!("expected delayed cleanup for newer bundle 9.9.5, got {other:?}"),
    }
    // 新版 DMG 9.9.5 健康检查失败或返回版本不符时，旧覆层 9.9.1 必须完整保留
    assert!(!finalize_stale_overlay_cleanup_on_health(
        &overlay_dir,
        &data_dir,
        Some(&app_canon),
        "9.9.5",
        None,
    )
    .unwrap());
    assert!(!finalize_stale_overlay_cleanup_on_health(
        &overlay_dir,
        &data_dir,
        Some(&app_canon),
        "9.9.5",
        Some("9.9.1"),
    )
    .unwrap());
    assert!(overlay_dir.join("versions").join("9.9.1").is_dir());
    assert!(overlay_dir.join("active.json").is_file());

    // 仅当新版 DMG 9.9.5 健康检查返回 9.9.5 后才淘汰旧覆层
    assert!(finalize_stale_overlay_cleanup_on_health(
        &overlay_dir,
        &data_dir,
        Some(&app_canon),
        "9.9.5",
        Some("9.9.5"),
    )
    .unwrap());
    assert!(!overlay_dir.exists());
    assert!(data_dir.join("db").join("zeqi.db").is_file());

    let _ = fs::remove_dir_all(&temp_root);
    println!("[smoke] macOS 真实 ZeQi.app 覆层升级 / 共用回滚重启 / 中断清理 / 延迟淘汰全部通过");
}
