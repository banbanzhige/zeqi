use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use ed25519_dalek::{Signer, SigningKey, VerifyingKey};
use zip::write::SimpleFileOptions;

#[cfg(windows)]
use super::assert_plain_path;
use super::fs_guard::{
    durable_rename, is_benign_windows_reparse_tag, new_nonce, remove_tree_if_present,
    verified_roots, write_json_durable,
};
#[cfg(windows)]
use super::fs_guard::{assert_plain_tree, windows_reparse_tag};
use super::verify::{extract_zip_safely, validate_component_whitelist};
use super::version::valid_version;
use super::{
    apply_pending_update, compare_versions, has_pending_update, has_update_journal, journal_path,
    journal_scratch, pending_update_path, plan_entry, read_app_version, recover_interrupted_update,
    sha256_file_hex, verify_ed25519, JournalPhase, LastUpdateOutcome, ManifestComponent,
    ManifestPayload, PendingUpdateDescriptor, StagedComponent, UpdateJournal, INSTALLED_FILE,
    LAST_OUTCOME_FILE, PRODUCTION_PUBLIC_KEY, UPDATER_DIR,
};

fn make_keypair() -> (SigningKey, [u8; 32]) {
    let seed: [u8; 32] = [7u8; 32];
    let sk = SigningKey::from_bytes(&seed);
    let pk = sk.verifying_key().to_bytes();
    (sk, pk)
}

fn write_zip(path: &Path, entries: &[(&str, &[u8])]) {
    let f = File::create(path).expect("create zip");
    let mut zw = zip::ZipWriter::new(f);
    let opts = SimpleFileOptions::default();
    for (name, data) in entries {
        zw.start_file(*name, opts).expect("start zip entry");
        zw.write_all(data).expect("write zip entry");
    }
    zw.finish().expect("finish zip");
}

/// `$TMPDIR` 在 macOS 上位于 `/var -> /private/var` 符号链接之下，而更新器的路径守卫
/// 会拒绝任何符号链接祖先，因此夹具根目录需要先解析成真实路径。
fn temp_fixture_base() -> PathBuf {
    std::fs::canonicalize(std::env::temp_dir()).unwrap_or_else(|_| std::env::temp_dir())
}

fn setup_portable_env(tag: &str) -> (PathBuf, PathBuf) {
    let root = temp_fixture_base().join(format!(
        "zeqi-updater-test-{}-{}-{}",
        tag,
        std::process::id(),
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let _ = fs::remove_dir_all(&root);
    let data = root.join("data");
    fs::create_dir_all(root.join("app")).unwrap();
    fs::create_dir_all(root.join("runtime").join("patchright-driver")).unwrap();
    fs::create_dir_all(data.join(".updater").join("staging").join("1.4.1")).unwrap();
    write_zip(
        &root.join("app").join("zeqi.jar"),
        &[(
            "BOOT-INF/classes/META-INF/build-info.properties",
            b"build.version=1.4.0\n",
        )],
    );
    fs::write(root.join("LICENSE"), b"OLD-LICENSE").unwrap();
    fs::write(root.join("NOTICE"), b"OLD-NOTICE").unwrap();
    fs::write(root.join("THIRD_PARTY_NOTICES.md"), b"OLD-TPN").unwrap();
    fs::write(
        root.join("runtime")
            .join("patchright-driver")
            .join(".version"),
        b"1.62.0",
    )
    .unwrap();
    fs::write(data.join("personal.txt"), b"USER-RESUME-DO-NOT-TOUCH").unwrap();
    (root, data)
}

#[test]
fn interrupted_swap_recovers_even_when_the_installed_jar_is_missing() {
    let (root, data) = setup_portable_env("interrupted");
    let (root, data) = verified_roots(&root, &data).unwrap();
    let mut journal = fixture_journal();
    let scratch = journal_scratch(&data, &journal);
    fs::create_dir(&scratch).unwrap();
    let target = root.join("app/zeqi.jar");
    let new_jar = plan_entry(&root, &scratch, &mut journal, "app/zeqi.jar", false).unwrap();
    fs::write(&new_jar, b"prepared replacement").unwrap();
    fs::write(pending_update_path(&data), b"pending fixture").unwrap();
    write_json_durable(&journal_path(&data), &journal).unwrap();
    durable_rename(&target, &scratch.join("old-0")).unwrap();
    assert!(!target.exists());

    assert!(recover_interrupted_update(&root, &data).unwrap());
    assert_eq!(read_app_version(&target).unwrap(), "1.4.0");
    assert!(!has_pending_update(&data));
    assert!(!has_update_journal(&data));
    assert!(!recover_interrupted_update(&root, &data).unwrap());
    remove_tree_if_present(&root).unwrap();
}

#[test]
fn recovery_retains_journal_and_backup_until_it_can_restore_every_target() {
    let (root, data) = setup_portable_env("rollback-retry");
    let (root, data) = verified_roots(&root, &data).unwrap();
    let mut journal = fixture_journal();
    let scratch = journal_scratch(&data, &journal);
    fs::create_dir(&scratch).unwrap();
    let target = root.join("app/zeqi.jar");
    let prepared = plan_entry(&root, &scratch, &mut journal, "app/zeqi.jar", false).unwrap();
    fs::write(&prepared, b"new jar").unwrap();
    write_json_durable(&journal_path(&data), &journal).unwrap();
    durable_rename(&target, &scratch.join("old-0")).unwrap();
    durable_rename(&prepared, &target).unwrap();
    // 模拟恢复前发现事务暂存位置不能安全写入。
    fs::create_dir(&prepared).unwrap();
    assert!(recover_interrupted_update(&root, &data).is_err());
    assert!(has_update_journal(&data));
    assert!(scratch.join("old-0").is_file());
    let outcome: LastUpdateOutcome = serde_json::from_slice(
        &fs::read(data.join(UPDATER_DIR).join(LAST_OUTCOME_FILE)).unwrap(),
    )
    .unwrap();
    assert_eq!(outcome.status, "ERROR");
    fs::remove_dir(&prepared).unwrap();
    assert!(recover_interrupted_update(&root, &data).unwrap());
    assert_eq!(read_app_version(&target).unwrap(), "1.4.0");
    assert!(!has_update_journal(&data));
    remove_tree_if_present(&root).unwrap();
}

fn fixture_journal() -> UpdateJournal {
    UpdateJournal {
        nonce: new_nonce(),
        phase: JournalPhase::Applying,
        from_version: "1.4.0".into(),
        target_version: "1.4.1".into(),
        entries: Vec::new(),
        staged_files: Vec::new(),
        database_snapshot: false,
        installed: None,
    }
}

#[test]
fn semver_compares_numeric_prerelease_parts_and_ignores_build_metadata() {
    assert!(compare_versions("v1.4.1-rc.10", "1.4.1-rc.9") > 0);
    assert!(compare_versions("1.4.1-rc.9", "1.4.1-rc.beta") < 0);
    assert_eq!(compare_versions("1.4.1+x", "1.4.1+y"), 0);
    assert!(!valid_version("1.4.1-rc.01"));
}

#[test]
fn apply_commit_and_rollback_preserve_user_data_and_verify_ed25519() {
    let (sk, pk) = make_keypair();
    let (root, data) = setup_portable_env("commit");

    let new_jar = data
        .join(".updater")
        .join("staging")
        .join("1.4.1")
        .join("zeqi-app-v1.4.1.jar");
    fs::write(&new_jar, b"NEW-JAR-V141-BYTES").unwrap();
    let jar_sha = sha256_file_hex(&new_jar).unwrap();

    let legal_zip = data
        .join(".updater")
        .join("staging")
        .join("1.4.1")
        .join("zeqi-legal-v1.4.1.zip");
    write_zip(
        &legal_zip,
        &[
            ("LICENSE", b"NEW-LICENSE"),
            ("NOTICE", b"NEW-NOTICE"),
            ("THIRD_PARTY_NOTICES.md", b"NEW-TPN"),
        ],
    );
    let legal_sha = sha256_file_hex(&legal_zip).unwrap();

    let manifest = ManifestPayload {
        schema_version: 1,
        version: "1.4.1".into(),
        min_shell_version: Some("1.1.0".into()),
        min_mac_shell_version: None,
        components: BTreeMap::from([
            (
                "app".into(),
                ManifestComponent {
                    version: Some("1.4.1".into()),
                    kind: "file".into(),
                    target: "app/zeqi.jar".into(),
                    asset: Some("zeqi-app-v1.4.1.jar".into()),
                    allowed_entries: vec![],
                    size: fs::metadata(&new_jar).unwrap().len(),
                    sha256: jar_sha.clone(),
                },
            ),
            (
                "legal".into(),
                ManifestComponent {
                    version: Some("1.4.1".into()),
                    kind: "zip-files".into(),
                    target: ".".into(),
                    asset: Some("zeqi-legal-v1.4.1.zip".into()),
                    allowed_entries: vec![
                        "LICENSE".into(),
                        "NOTICE".into(),
                        "THIRD_PARTY_NOTICES.md".into(),
                    ],
                    size: fs::metadata(&legal_zip).unwrap().len(),
                    sha256: legal_sha.clone(),
                },
            ),
        ]),
    };

    let manifest_bytes = serde_json::to_vec(&manifest).unwrap();
    let sig_b64 = BASE64.encode(sk.sign(&manifest_bytes).to_bytes());
    let pending = PendingUpdateDescriptor {
        schema_version: 1,
        from_version: "1.4.0".into(),
        target_version: "1.4.1".into(),
        created_at: Some("2026-12-01T00:00:00Z".into()),
        mode: Some("NOW".into()),
        manifest_base64: BASE64.encode(&manifest_bytes),
        signature_base64: sig_b64,
        db_backup_path: None,
        database_path: None,
        components: vec![
            StagedComponent {
                id: "app".into(),
                kind: "file".into(),
                target: "app/zeqi.jar".into(),
                staged_relative_path: ".updater/staging/1.4.1/zeqi-app-v1.4.1.jar".into(),
                allowed_entries: vec![],
                sha256: jar_sha,
                size: fs::metadata(&new_jar).unwrap().len(),
                version: Some("1.4.1".into()),
            },
            StagedComponent {
                id: "legal".into(),
                kind: "zip-files".into(),
                target: ".".into(),
                staged_relative_path: ".updater/staging/1.4.1/zeqi-legal-v1.4.1.zip".into(),
                allowed_entries: vec![
                    "LICENSE".into(),
                    "NOTICE".into(),
                    "THIRD_PARTY_NOTICES.md".into(),
                ],
                sha256: legal_sha,
                size: fs::metadata(&legal_zip).unwrap().len(),
                version: Some("1.4.1".into()),
            },
        ],
    };
    fs::write(
        pending_update_path(&data),
        serde_json::to_vec(&pending).unwrap(),
    )
    .unwrap();
    let (newer_install, newer_data) = setup_portable_env("stale-pending");
    let newer_jar = newer_install.join("app/zeqi.jar");
    write_zip(
        &newer_jar,
        &[(
            "BOOT-INF/classes/META-INF/build-info.properties",
            b"build.version=1.4.2\n",
        )],
    );
    fs::write(
        pending_update_path(&newer_data),
        serde_json::to_vec(&pending).unwrap(),
    )
    .unwrap();
    assert!(
        apply_pending_update(&newer_install, &newer_data, "1.1.0", &pk)
            .unwrap()
            .is_none()
    );
    assert_eq!(read_app_version(&newer_jar).unwrap(), "1.4.2");
    assert!(!has_pending_update(&newer_data));
    remove_tree_if_present(&newer_install).unwrap();

    // 1. 正常应用并提交
    let tx = apply_pending_update(&root, &data, "1.1.0", &pk)
        .expect("apply should succeed")
        .expect("tx should exist");
    assert_eq!(
        fs::read(root.join("app").join("zeqi.jar")).unwrap(),
        b"NEW-JAR-V141-BYTES"
    );
    assert_eq!(fs::read(root.join("LICENSE")).unwrap(), b"NEW-LICENSE");
    assert_eq!(
        fs::read(data.join("personal.txt")).unwrap(),
        b"USER-RESUME-DO-NOT-TOUCH"
    );
    tx.commit().unwrap();
    assert!(!has_pending_update(&data));
    assert!(data.join(".updater").join(INSTALLED_FILE).is_file());
    assert!(data.join(".updater").join(LAST_OUTCOME_FILE).is_file());

    // 2. 模拟应用后自检失败 -> 自动回滚
    let (root2, data2) = setup_portable_env("rollback");
    let new_jar2 = data2
        .join(".updater")
        .join("staging")
        .join("1.4.1")
        .join("zeqi-app-v1.4.1.jar");
    fs::write(&new_jar2, b"BROKEN-NEW-JAR").unwrap();
    let jar2_sha = sha256_file_hex(&new_jar2).unwrap();
    let manifest2 = ManifestPayload {
        schema_version: 1,
        version: "1.4.1".into(),
        min_shell_version: Some("1.1.0".into()),
        min_mac_shell_version: None,
        components: BTreeMap::from([(
            "app".into(),
            ManifestComponent {
                version: Some("1.4.1".into()),
                kind: "file".into(),
                target: "app/zeqi.jar".into(),
                asset: Some("zeqi-app-v1.4.1.jar".into()),
                allowed_entries: vec![],
                size: fs::metadata(&new_jar2).unwrap().len(),
                sha256: jar2_sha.clone(),
            },
        )]),
    };
    let mb2 = serde_json::to_vec(&manifest2).unwrap();
    let sig2 = BASE64.encode(sk.sign(&mb2).to_bytes());
    let pending2 = PendingUpdateDescriptor {
        schema_version: 1,
        from_version: "1.4.0".into(),
        target_version: "1.4.1".into(),
        created_at: None,
        mode: Some("NOW".into()),
        manifest_base64: BASE64.encode(&mb2),
        signature_base64: sig2,
        db_backup_path: None,
        database_path: None,
        components: vec![StagedComponent {
            id: "app".into(),
            kind: "file".into(),
            target: "app/zeqi.jar".into(),
            staged_relative_path: ".updater/staging/1.4.1/zeqi-app-v1.4.1.jar".into(),
            allowed_entries: vec![],
            sha256: jar2_sha,
            size: fs::metadata(&new_jar2).unwrap().len(),
            version: Some("1.4.1".into()),
        }],
    };
    fs::write(
        pending_update_path(&data2),
        serde_json::to_vec(&pending2).unwrap(),
    )
    .unwrap();

    let tx2 = apply_pending_update(&root2, &data2, "1.1.0", &pk)
        .expect("apply should stage")
        .expect("tx2");
    assert_eq!(
        fs::read(root2.join("app").join("zeqi.jar")).unwrap(),
        b"BROKEN-NEW-JAR"
    );
    tx2.rollback().unwrap();
    assert_eq!(
        read_app_version(&root2.join("app").join("zeqi.jar")).unwrap(),
        "1.4.0"
    );
    assert_eq!(
        fs::read(data2.join("personal.txt")).unwrap(),
        b"USER-RESUME-DO-NOT-TOUCH"
    );
    let outcome: LastUpdateOutcome = serde_json::from_slice(
        &fs::read(data2.join(".updater").join(LAST_OUTCOME_FILE)).unwrap(),
    )
    .unwrap();
    assert_eq!(outcome.status, "ROLLED_BACK");

    let _ = fs::remove_dir_all(&root);
    let _ = fs::remove_dir_all(&root2);
}

#[test]
fn next_boot_snapshots_database_and_sidecars() {
    // Run the fixture with the default database path when the caller has a datasource override.
    if ["SPRING_DATASOURCE_URL", "ZEQI_DB_URL"]
        .into_iter()
        .any(|name| std::env::var_os(name).is_some())
    {
        let output = std::process::Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "updater::tests::next_boot_snapshots_database_and_sidecars",
            ])
            .env_remove("SPRING_DATASOURCE_URL")
            .env_remove("ZEQI_DB_URL")
            .output()
            .unwrap();
        let stdout = String::from_utf8_lossy(&output.stdout);
        assert!(
            output.status.success() && stdout.contains("1 passed; 0 failed"),
            "{stdout}\n{}",
            String::from_utf8_lossy(&output.stderr)
        );
        return;
    }

    let (root, data) = setup_portable_env("next-boot");
    let db_dir = data.join("db");
    fs::create_dir(&db_dir).unwrap();
    let db_files: [(&str, &[u8]); 3] = [
        ("zeqi.db", b"database contents"),
        ("zeqi.db-wal", b"write-ahead log"),
        ("zeqi.db-journal", b"rollback journal"),
    ];
    for (name, contents) in db_files {
        fs::write(db_dir.join(name), contents).unwrap();
    }
    let shm_contents = b"rebuildable shared memory index";
    fs::write(db_dir.join("zeqi.db-shm"), shm_contents).unwrap();

    let staged_path = ".updater/staging/1.4.1/zeqi-next-boot.jar";
    let staged_jar = data.join(staged_path);
    write_zip(
        &staged_jar,
        &[(
            "BOOT-INF/classes/META-INF/build-info.properties",
            b"build.version=1.4.1\n",
        )],
    );
    let staged = StagedComponent {
        id: "app".into(),
        kind: "file".into(),
        target: "app/zeqi.jar".into(),
        staged_relative_path: staged_path.into(),
        allowed_entries: vec![],
        sha256: sha256_file_hex(&staged_jar).unwrap(),
        size: fs::metadata(&staged_jar).unwrap().len(),
        version: Some("1.4.1".into()),
    };
    let manifest = ManifestPayload {
        schema_version: 1,
        version: "1.4.1".into(),
        min_shell_version: None,
        min_mac_shell_version: None,
        components: BTreeMap::from([(
            staged.id.clone(),
            ManifestComponent {
                version: staged.version.clone(),
                kind: staged.kind.clone(),
                target: staged.target.clone(),
                asset: None,
                allowed_entries: vec![],
                size: staged.size,
                sha256: staged.sha256.clone(),
            },
        )]),
    };
    let manifest_bytes = serde_json::to_vec(&manifest).unwrap();
    let (sk, pk) = make_keypair();
    let pending = PendingUpdateDescriptor {
        schema_version: 1,
        from_version: "1.4.0".into(),
        target_version: "1.4.1".into(),
        created_at: None,
        mode: Some("NEXT_BOOT".into()),
        manifest_base64: BASE64.encode(&manifest_bytes),
        signature_base64: BASE64.encode(sk.sign(&manifest_bytes).to_bytes()),
        db_backup_path: None,
        database_path: Some("db/zeqi.db".into()),
        components: vec![staged],
    };
    fs::write(
        pending_update_path(&data),
        serde_json::to_vec(&pending).unwrap(),
    )
    .unwrap();

    let tx = apply_pending_update(&root, &data, "1.1.0", &pk)
        .unwrap()
        .expect("apply scheduled update");
    let journal: UpdateJournal =
        serde_json::from_slice(&fs::read(journal_path(&data)).unwrap()).unwrap();
    assert_eq!(journal.phase, JournalPhase::Applying);
    assert!(journal.database_snapshot);
    assert_eq!(read_app_version(&root.join("app/zeqi.jar")).unwrap(), "1.4.1");

    let backups = fs::read_dir(data.join("backups"))
        .unwrap()
        .collect::<Result<Vec<_>, _>>()
        .unwrap();
    assert_eq!(backups.len(), 1);
    let snapshot = &backups[0];
    let snapshot_name = snapshot.file_name();
    let snapshot_name = snapshot_name.to_str().unwrap();
    assert!(snapshot_name.starts_with("zeqi-pre-v1.4.0-"));
    assert!(snapshot_name.ends_with("-cutover"));
    let snapshot_path = snapshot.path();
    for (name, contents) in db_files {
        assert_eq!(fs::read(snapshot_path.join(name)).unwrap(), contents);
        assert_eq!(fs::read(db_dir.join(name)).unwrap(), contents);
    }
    assert!(!snapshot_path.join("zeqi.db-shm").exists());
    assert_eq!(fs::read(db_dir.join("zeqi.db-shm")).unwrap(), shm_contents);

    tx.commit().unwrap();
    assert!(!has_update_journal(&data));
    assert!(snapshot_path.join("zeqi.db").is_file());
    remove_tree_if_present(&root).unwrap();
}

#[test]
fn rejects_tampered_signature_and_data_dir_or_zip_slip() {
    let (sk, pk) = make_keypair();
    let (root, data) = setup_portable_env("security");
    let new_jar = data
        .join(".updater")
        .join("staging")
        .join("1.4.1")
        .join("zeqi-app-v1.4.1.jar");
    fs::write(&new_jar, b"NEW-JAR").unwrap();
    let jar_sha = sha256_file_hex(&new_jar).unwrap();

    // Case 1: 篡改签名拒绝
    let manifest = ManifestPayload {
        schema_version: 1,
        version: "1.4.1".into(),
        min_shell_version: None,
        min_mac_shell_version: None,
        components: BTreeMap::from([(
            "app".into(),
            ManifestComponent {
                version: Some("1.4.1".into()),
                kind: "file".into(),
                target: "app/zeqi.jar".into(),
                asset: Some("zeqi-app-v1.4.1.jar".into()),
                allowed_entries: vec![],
                size: 7,
                sha256: jar_sha.clone(),
            },
        )]),
    };
    let mb = serde_json::to_vec(&manifest).unwrap();
    let mut bad_sig = sk.sign(&mb).to_bytes();
    bad_sig[0] ^= 0xFF;
    let bad_pending = PendingUpdateDescriptor {
        schema_version: 1,
        from_version: "1.4.0".into(),
        target_version: "1.4.1".into(),
        created_at: None,
        mode: Some("NOW".into()),
        manifest_base64: BASE64.encode(&mb),
        signature_base64: BASE64.encode(bad_sig),
        db_backup_path: None,
        database_path: None,
        components: vec![StagedComponent {
            id: "app".into(),
            kind: "file".into(),
            target: "app/zeqi.jar".into(),
            staged_relative_path: ".updater/staging/1.4.1/zeqi-app-v1.4.1.jar".into(),
            allowed_entries: vec![],
            sha256: jar_sha.clone(),
            size: 7,
            version: Some("1.4.1".into()),
        }],
    };
    fs::write(
        pending_update_path(&data),
        serde_json::to_vec(&bad_pending).unwrap(),
    )
    .unwrap();
    let err = apply_pending_update(&root, &data, "1.1.0", &pk).unwrap_err();
    assert!(err.contains("签名校验失败"), "unexpected err: {err}");
    assert_eq!(
        read_app_version(&root.join("app").join("zeqi.jar")).unwrap(),
        "1.4.0"
    );

    // Case 2: 目标试图指向 data/ 被白名单拦截
    let evil_comp = ManifestComponent {
        version: Some("1.4.1".into()),
        kind: "file".into(),
        target: "data/zeqi.db".into(),
        asset: Some("evil.db".into()),
        allowed_entries: vec![],
        size: 7,
        sha256: jar_sha.clone(),
    };
    assert!(validate_component_whitelist("evil", &evil_comp).is_err());

    // Case 3: Zip-Slip 被拦截
    let evil_zip = data
        .join(".updater")
        .join("staging")
        .join("1.4.1")
        .join("evil.zip");
    write_zip(&evil_zip, &[("../escaped.txt", b"pwn")]);
    let unpack = root.join("unpack-test");
    assert!(extract_zip_safely(&evil_zip, &unpack, None).is_err());

    let _ = fs::remove_dir_all(&root);
}

#[test]
fn production_public_key_is_valid_ed25519_point() {
    let vk = VerifyingKey::from_bytes(&PRODUCTION_PUBLIC_KEY).expect("valid production pubkey");
    assert_eq!(
        hex::encode(vk.to_bytes()),
        "94b5b312f441ff6cb719f09f798e38d416987d7d10690f15aae14a391156d56a"
    );
}

#[test]
fn rust_verifies_signature_generated_by_jdk21_sign_tool() {
    // 由 scripts/SignUpdateManifest.java (JDK 21 Ed25519) 实际签发的跨语言互操作测试向量
    let pub_hex = "f0f60913cc206d96caa119afd0112a799206c870411c2670c83482ac327b1a87";
    let pub_vec = hex::decode(pub_hex).expect("decode hex");
    let pub_bytes: [u8; 32] = pub_vec.try_into().expect("32 bytes");
    let payload = br#"{"version":"1.4.1"}"#;
    let sig_b64 = "tIeuMUMwSxrlx6DnzBUH/iwor3JRT8X/s3PQQQHmN7FO1qQYEIuiGantZUwj/ufRK8Fl/lppMCFg74smKe/8AA==";

    assert!(verify_ed25519(&pub_bytes, payload, sig_b64).is_ok());
    assert!(verify_ed25519(&pub_bytes, br#"{"version":"1.4.2"}"#, sig_b64).is_err());
}

#[test]
fn benign_windows_reparse_tags_allow_cloud_and_wof_but_reject_redirects() {
    assert!(is_benign_windows_reparse_tag(0x9000_001A)); // IO_REPARSE_TAG_CLOUD
    assert!(is_benign_windows_reparse_tag(0x9000_101A)); // IO_REPARSE_TAG_CLOUD_1
    assert!(is_benign_windows_reparse_tag(0x9000_601A)); // IO_REPARSE_TAG_CLOUD_6
    assert!(is_benign_windows_reparse_tag(0x9000_F01A)); // IO_REPARSE_TAG_CLOUD_F
    assert!(is_benign_windows_reparse_tag(0x8000_0021)); // IO_REPARSE_TAG_ONEDRIVE
    assert!(is_benign_windows_reparse_tag(0x8000_0017)); // IO_REPARSE_TAG_WOF

    assert!(!is_benign_windows_reparse_tag(0xA000_000C)); // IO_REPARSE_TAG_SYMLINK
    assert!(!is_benign_windows_reparse_tag(0xA000_0003)); // IO_REPARSE_TAG_MOUNT_POINT
    assert!(!is_benign_windows_reparse_tag(0xA000_001D)); // IO_REPARSE_TAG_LX_SYMLINK
    assert!(!is_benign_windows_reparse_tag(0x8000_001B)); // IO_REPARSE_TAG_APPEXECLINK
    assert!(!is_benign_windows_reparse_tag(0));
}

#[test]
fn zip_bundle_applies_rolls_back_commits_and_rejects_unlisted_or_incomplete_entries() {
    let allowed = vec![
        "app/zeqi.jar".to_string(),
        "app/template/zeqi.db".to_string(),
        "LICENSE".to_string(),
        "NOTICE".to_string(),
        "THIRD_PARTY_NOTICES.md".to_string(),
        "runtime/patchright-driver".to_string(),
    ];

    // 1. 白名单校验：非法目标、重复条目、非根目录均拒绝
    assert!(validate_component_whitelist(
        "bundle",
        &ManifestComponent {
            version: Some("1.4.1".into()),
            kind: "zip-bundle".into(),
            target: ".".into(),
            asset: Some("zeqi-update-v1.4.1.zip".into()),
            allowed_entries: allowed.clone(),
            size: 100,
            sha256: "a".repeat(64),
        }
    )
    .is_ok());
    assert!(validate_component_whitelist(
        "bundle",
        &ManifestComponent {
            version: Some("1.4.1".into()),
            kind: "zip-bundle".into(),
            target: ".".into(),
            asset: Some("zeqi-update-v1.4.1.zip".into()),
            allowed_entries: vec!["data/zeqi.db".into()],
            size: 100,
            sha256: "a".repeat(64),
        }
    )
    .is_err());
    assert!(validate_component_whitelist(
        "bundle",
        &ManifestComponent {
            version: Some("1.4.1".into()),
            kind: "zip-bundle".into(),
            target: ".".into(),
            asset: Some("zeqi-update-v1.4.1.zip".into()),
            allowed_entries: vec!["LICENSE".into(), "LICENSE".into()],
            size: 100,
            sha256: "a".repeat(64),
        }
    )
    .is_err());

    // 2. 构造完整合法单包，先演练回滚，再演练提交
    let (sk, pk) = make_keypair();
    let (work, data) = setup_portable_env("zip-bundle");
    fs::create_dir_all(work.join("app/template")).unwrap();
    fs::create_dir_all(work.join("runtime/patchright-driver/package")).unwrap();
    fs::write(work.join("app/template/zeqi.db"), b"OLD-TPL").unwrap();
    fs::write(work.join("LICENSE"), b"OLD-LIC").unwrap();
    fs::write(work.join("NOTICE"), b"OLD-NOT").unwrap();
    fs::write(work.join("THIRD_PARTY_NOTICES.md"), b"OLD-TPN").unwrap();
    fs::write(work.join("runtime/patchright-driver/.version"), b"1.62.0").unwrap();
    fs::write(
        work.join("runtime/patchright-driver/package/cli.js"),
        b"old-cli",
    )
    .unwrap();
    fs::write(data.join("user-secret.txt"), b"KEEP-ME").unwrap();

    let new_jar_tmp = data.join("tmp-new.jar");
    write_zip(
        &new_jar_tmp,
        &[(
            "BOOT-INF/classes/META-INF/build-info.properties",
            b"build.version=1.4.1\n",
        )],
    );
    let new_jar_bytes = fs::read(&new_jar_tmp).unwrap();
    fs::remove_file(&new_jar_tmp).unwrap();

    let bundle_path = data.join(".updater/staging/1.4.1/zeqi-update-v1.4.1.zip");
    write_zip(
        &bundle_path,
        &[
            ("app/zeqi.jar", &new_jar_bytes),
            ("app/template/zeqi.db", b"NEW-TPL"),
            ("LICENSE", b"NEW-LIC"),
            ("NOTICE", b"NEW-NOT"),
            ("THIRD_PARTY_NOTICES.md", b"NEW-TPN"),
            ("runtime/patchright-driver/.version", b"1.62.1"),
            ("runtime/patchright-driver/package/cli.js", b"new-cli"),
        ],
    );
    let write_pending_for = |zip_file: &Path| {
        let sha = sha256_file_hex(zip_file).unwrap();
        let size = fs::metadata(zip_file).unwrap().len();
        let manifest = ManifestPayload {
            schema_version: 1,
            version: "1.4.1".into(),
            min_shell_version: Some("1.1.0".into()),
            min_mac_shell_version: None,
            components: BTreeMap::from([(
                "bundle".into(),
                ManifestComponent {
                    version: Some("1.4.1".into()),
                    kind: "zip-bundle".into(),
                    target: ".".into(),
                    asset: Some("zeqi-update-v1.4.1.zip".into()),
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
            from_version: "1.4.0".into(),
            target_version: "1.4.1".into(),
            created_at: Some("2026-12-05T00:00:00Z".into()),
            mode: Some("NOW".into()),
            manifest_base64: BASE64.encode(&manifest_bytes),
            signature_base64: sig_b64,
            db_backup_path: None,
            database_path: None,
            components: vec![StagedComponent {
                id: "bundle".into(),
                kind: "zip-bundle".into(),
                target: ".".into(),
                staged_relative_path: ".updater/staging/1.4.1/zeqi-update-v1.4.1.zip".into(),
                allowed_entries: allowed.clone(),
                sha256: sha,
                size,
                version: Some("1.4.1".into()),
            }],
        };
        fs::write(
            pending_update_path(&data),
            serde_json::to_vec(&pending).unwrap(),
        )
        .unwrap();
    };

    // 应用后回滚：全部文件与目录恢复旧版，data 不受影响
    write_pending_for(&bundle_path);
    let tx = apply_pending_update(&work, &data, "1.1.5", &pk)
        .expect("apply bundle")
        .expect("has tx");
    assert_eq!(read_app_version(&work.join("app/zeqi.jar")).unwrap(), "1.4.1");
    assert_eq!(fs::read(work.join("app/template/zeqi.db")).unwrap(), b"NEW-TPL");
    assert_eq!(fs::read(work.join("LICENSE")).unwrap(), b"NEW-LIC");
    assert_eq!(
        fs::read(work.join("runtime/patchright-driver/package/cli.js")).unwrap(),
        b"new-cli"
    );
    tx.rollback().expect("rollback bundle");
    assert_eq!(read_app_version(&work.join("app/zeqi.jar")).unwrap(), "1.4.0");
    assert_eq!(fs::read(work.join("app/template/zeqi.db")).unwrap(), b"OLD-TPL");
    assert_eq!(fs::read(work.join("LICENSE")).unwrap(), b"OLD-LIC");
    assert_eq!(
        fs::read(work.join("runtime/patchright-driver/package/cli.js")).unwrap(),
        b"old-cli"
    );
    assert_eq!(fs::read(data.join("user-secret.txt")).unwrap(), b"KEEP-ME");

    // 3. 拒绝夹带白名单外文件的单包（且不触碰原文件）
    let evil_zip = data.join(".updater/staging/1.4.1/zeqi-update-v1.4.1.zip");
    write_zip(
        &evil_zip,
        &[
            ("app/zeqi.jar", &new_jar_bytes),
            ("app/template/zeqi.db", b"NEW-TPL"),
            ("LICENSE", b"NEW-LIC"),
            ("NOTICE", b"NEW-NOT"),
            ("THIRD_PARTY_NOTICES.md", b"NEW-TPN"),
            ("runtime/patchright-driver/package/cli.js", b"new-cli"),
            ("evil.exe", b"nope"),
        ],
    );
    write_pending_for(&evil_zip);
    assert!(apply_pending_update(&work, &data, "1.1.5", &pk).is_err());
    assert_eq!(read_app_version(&work.join("app/zeqi.jar")).unwrap(), "1.4.0");

    // 4. 拒绝缺少 patchright 关键入口 cli.js 的残缺单包
    write_zip(
        &evil_zip,
        &[
            ("app/zeqi.jar", &new_jar_bytes),
            ("app/template/zeqi.db", b"NEW-TPL"),
            ("LICENSE", b"NEW-LIC"),
            ("NOTICE", b"NEW-NOT"),
            ("THIRD_PARTY_NOTICES.md", b"NEW-TPN"),
            ("runtime/patchright-driver/.version", b"1.62.1"),
        ],
    );
    write_pending_for(&evil_zip);
    assert!(apply_pending_update(&work, &data, "1.1.5", &pk).is_err());
    assert_eq!(
        fs::read(work.join("runtime/patchright-driver/package/cli.js")).unwrap(),
        b"old-cli"
    );

    // 5. 正常提交：落盘 installed-manifest.json 并清理暂存单包
    write_zip(
        &bundle_path,
        &[
            ("app/zeqi.jar", &new_jar_bytes),
            ("app/template/zeqi.db", b"NEW-TPL"),
            ("LICENSE", b"NEW-LIC"),
            ("NOTICE", b"NEW-NOT"),
            ("THIRD_PARTY_NOTICES.md", b"NEW-TPN"),
            ("runtime/patchright-driver/.version", b"1.62.1"),
            ("runtime/patchright-driver/package/cli.js", b"new-cli"),
        ],
    );
    write_pending_for(&bundle_path);
    let tx2 = apply_pending_update(&work, &data, "1.1.5", &pk)
        .expect("apply bundle 2")
        .expect("has tx2");
    tx2.commit().expect("commit bundle");
    assert_eq!(read_app_version(&work.join("app/zeqi.jar")).unwrap(), "1.4.1");
    assert!(!bundle_path.exists());
    let installed_raw = fs::read_to_string(data.join(UPDATER_DIR).join(INSTALLED_FILE)).unwrap();
    assert!(installed_raw.contains("\"bundle\""));
    assert_eq!(fs::read(data.join("user-secret.txt")).unwrap(), b"KEEP-ME");

    let _ = fs::remove_dir_all(&work);
}

#[cfg(windows)]
#[test]
fn rejects_ntfs_junctions_in_plain_path_and_tree() {
    let base = std::env::temp_dir().join(format!(
        "zeqi-junction-test-{}-{}",
        std::process::id(),
        new_nonce()
    ));
    let real_target = base.join("outside");
    let work_box = base.join("work");
    let junction = work_box.join("staging");
    fs::create_dir_all(&real_target).unwrap();
    fs::create_dir_all(&work_box).unwrap();

    let output = std::process::Command::new("cmd")
        .args(["/C", "mklink", "/J"])
        .arg(&junction)
        .arg(&real_target)
        .output()
        .expect("invoke mklink /J");
    if !output.status.success() {
        // 受限沙箱环境可能禁止创建 NTFS 重解析点；普通 Windows 会话下会完整执行以下断言
        let _ = fs::remove_dir_all(&base);
        return;
    }

    assert_eq!(windows_reparse_tag(&junction), Some(0xA000_0003));
    let extended = PathBuf::from(format!(r"\\?\{}", junction.display()));
    assert_eq!(windows_reparse_tag(&extended), Some(0xA000_0003));
    assert!(assert_plain_path(&junction).is_err());
    assert!(assert_plain_path(&junction.join("app.jar")).is_err());
    assert!(assert_plain_tree(&work_box).is_err());

    // 删除目标使联接点悬空后也必须继续拒绝
    fs::remove_dir(&real_target).unwrap();
    assert!(assert_plain_path(&junction).is_err());

    let _ = fs::remove_dir(&junction);
    let _ = fs::remove_dir_all(&base);
}

fn build_jar_bytes(version: &str, extra: &[(&str, &[u8])]) -> Vec<u8> {
    let tmp = temp_fixture_base().join(format!(
        "zeqi-jar-bytes-{}-{}.jar",
        std::process::id(),
        new_nonce()
    ));
    let mut entries: Vec<(&str, Vec<u8>)> = vec![(
        "BOOT-INF/classes/META-INF/build-info.properties",
        format!("build.version={version}\n").into_bytes(),
    )];
    for (k, v) in extra {
        entries.push((*k, v.to_vec()));
    }
    let refs: Vec<(&str, &[u8])> = entries.iter().map(|(k, v)| (*k, v.as_slice())).collect();
    write_zip(&tmp, &refs);
    let bytes = fs::read(&tmp).unwrap();
    let _ = fs::remove_file(&tmp);
    bytes
}

struct OverlayFixture {
    root: PathBuf,
    bundle_root: PathBuf,
    bundle_res: PathBuf,
    data: PathBuf,
    overlay: PathBuf,
}

fn setup_overlay_env(tag: &str, bundle_version: &str) -> OverlayFixture {
    let root = temp_fixture_base().join(format!(
        "zeqi-overlay-test-{}-{}-{}",
        tag,
        std::process::id(),
        new_nonce()
    ));
    let _ = fs::remove_dir_all(&root);
    let bundle_root = root.join("ZeQi.app");
    let bundle_res = bundle_root.join("Contents").join("Resources");
    let support = root.join("home").join("Library").join("Application Support").join("ZeQi");
    let data = support.join("data");
    let overlay = support.join("overlay");
    fs::create_dir_all(bundle_res.join("app").join("template")).unwrap();
    fs::create_dir_all(bundle_res.join("runtime").join("patchright-driver").join("package")).unwrap();
    fs::create_dir_all(data.join(".updater").join("staging")).unwrap();
    fs::create_dir_all(data.join("db")).unwrap();

    fs::write(
        bundle_res.join("app").join("zeqi.jar"),
        build_jar_bytes(bundle_version, &[]),
    )
    .unwrap();
    fs::write(bundle_res.join("app").join("template").join("zeqi.db"), b"TPL-BASE").unwrap();
    fs::write(
        bundle_res
            .join("runtime")
            .join("patchright-driver")
            .join("package")
            .join("cli.js"),
        b"base-cli",
    )
    .unwrap();
    fs::write(data.join("personal.txt"), b"KEEP-MAC-USER-DATA").unwrap();

    OverlayFixture {
        root,
        bundle_root,
        bundle_res,
        data,
        overlay,
    }
}

fn stage_overlay_bundle(
    fix: &OverlayFixture,
    sk: &SigningKey,
    from_ver: &str,
    target_ver: &str,
    min_shell: Option<&str>,
    min_mac_shell: Option<&str>,
    mode: &str,
    extra_entries: &[(&str, &[u8])],
) {
    let allowed = vec![
        "app/zeqi.jar".to_string(),
        "app/template/zeqi.db".to_string(),
        "LICENSE".to_string(),
        "NOTICE".to_string(),
        "THIRD_PARTY_NOTICES.md".to_string(),
        "runtime/patchright-driver".to_string(),
    ];
    let jar_bytes = build_jar_bytes(target_ver, &[]);
    let stage_dir = fix.data.join(".updater").join("staging").join(target_ver);
    fs::create_dir_all(&stage_dir).unwrap();
    let zip_name = format!("zeqi-update-v{target_ver}.zip");
    let zip_path = stage_dir.join(&zip_name);

    let mut entries: Vec<(&str, &[u8])> = vec![
        ("app/zeqi.jar", &jar_bytes),
        ("app/template/zeqi.db", b"TPL-NEW"),
        ("LICENSE", b"LIC-NEW"),
        ("NOTICE", b"NOT-NEW"),
        ("THIRD_PARTY_NOTICES.md", b"TPN-NEW"),
        ("runtime/patchright-driver/.version", b"1.62.1"),
        ("runtime/patchright-driver/package/cli.js", b"new-cli"),
        // 合法的 Patchright 脚本与 WASM 必须被放行
        ("runtime/patchright-driver/package/bin/reinstall_chrome_stable_mac.sh", b"#!/bin/sh\necho ok\n"),
        ("runtime/patchright-driver/package/bin/install_media_pack.ps1", b"Write-Host ok\n"),
        ("runtime/patchright-driver/package/lib/webp_codec.wasm", b"\x00asm\x01\x00\x00\x00"),
        ("runtime/patchright-driver/package/lib/xdg-open", b"#!/bin/sh\n# xdg-open\n"),
    ];
    entries.extend_from_slice(extra_entries);
    write_zip(&zip_path, &entries);

    let sha = sha256_file_hex(&zip_path).unwrap();
    let size = fs::metadata(&zip_path).unwrap().len();
    let manifest = ManifestPayload {
        schema_version: 1,
        version: target_ver.into(),
        min_shell_version: min_shell.map(str::to_string),
        min_mac_shell_version: min_mac_shell.map(str::to_string),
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
        mode: Some(mode.into()),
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
        pending_update_path(&fix.data),
        serde_json::to_vec(&pending).unwrap(),
    )
    .unwrap();
}

#[test]
fn overlay_first_update_rollback_commit_pruning_demotion_and_delayed_dmg_cleanup() {
    use super::{
        apply_pending_overlay_update, cleanup_incomplete_overlay_staging,
        cleanup_stale_overlay_after_bundle_ready, resolve_verified_active_overlay,
        OverlayColdBootResolution, OVERLAY_ACTIVE_FILE, OVERLAY_VERSIONS_DIR,
    };

    let (sk, pk) = make_keypair();
    let fix = setup_overlay_env("lifecycle", "1.2.8");
    let bundle_jar = fix.bundle_res.join("app").join("zeqi.jar");
    let bundle_jar_sha_before = sha256_file_hex(&bundle_jar).unwrap();

    // 1. 首次热更（空 overlay）试运行失败 -> rollback：active.json 未被写入，候选目录清理，.app 零写入
    stage_overlay_bundle(&fix, &sk, "1.2.8", "1.2.9", Some("1.1.0"), Some("1.2.8"), "NOW", &[]);
    let tx_fail = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &bundle_jar,
        "1.2.8",
        &pk,
    )
    .expect("first overlay apply")
    .expect("has tx");
    assert_eq!(tx_fail.from_version, "1.2.8");
    assert_eq!(tx_fail.target_version, "1.2.9");
    assert!(!fix.overlay.join(OVERLAY_ACTIVE_FILE).exists());
    assert!(tx_fail.candidate_dir().join("app").join("zeqi.jar").is_file());
    tx_fail.rollback().expect("rollback first trial");
    assert!(!fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.9").exists());
    assert!(!fix.overlay.join(OVERLAY_ACTIVE_FILE).exists());
    let outcome: LastUpdateOutcome = serde_json::from_slice(
        &fs::read(fix.data.join(UPDATER_DIR).join(LAST_OUTCOME_FILE)).unwrap(),
    )
    .unwrap();
    assert_eq!(outcome.status, "ROLLED_BACK");

    // 2. 首次热更成功提交 1.2.8 -> 1.2.9
    stage_overlay_bundle(&fix, &sk, "1.2.8", "1.2.9", Some("1.1.0"), Some("1.2.8"), "NOW", &[]);
    let tx_129 = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &bundle_jar,
        "1.2.8",
        &pk,
    )
    .unwrap()
    .unwrap();
    tx_129.commit().expect("commit 1.2.9");
    let resolved_129 = match resolve_verified_active_overlay(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.8",
        "1.2.8",
    ) {
        OverlayColdBootResolution::UseOverlay(v) => v,
        other => panic!("expected UseOverlay 1.2.9, got {other:?}"),
    };
    assert_eq!(resolved_129.version, "1.2.9");

    // 3. 二次热更 1.2.9 -> 1.2.10 提交，并验证三次热更 1.2.10 -> 1.2.11 自动裁剪只留最近 2 版
    stage_overlay_bundle(&fix, &sk, "1.2.9", "1.2.10", Some("1.1.0"), Some("1.2.8"), "NOW", &[]);
    let tx_1210 = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &resolved_129.jar_path,
        "1.2.8",
        &pk,
    )
    .unwrap()
    .unwrap();
    tx_1210.commit().expect("commit 1.2.10");

    let jar_1210 = fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.10").join("app").join("zeqi.jar");
    stage_overlay_bundle(&fix, &sk, "1.2.10", "1.2.11", Some("1.1.0"), Some("1.2.8"), "NOW", &[]);
    let tx_1211 = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &jar_1210,
        "1.2.8",
        &pk,
    )
    .unwrap()
    .unwrap();
    tx_1211.commit().expect("commit 1.2.11");
    assert!(!fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.9").exists());
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.10").is_dir());
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.11").is_dir());

    // 4. 模拟中断残留 .stage-* 目录被安全清理，不伤已激活版本
    let leftover_stage = fix.overlay.join(OVERLAY_VERSIONS_DIR).join(".stage-1.2.12-999");
    fs::create_dir_all(&leftover_stage).unwrap();
    fs::write(leftover_stage.join("partial.bin"), b"partial").unwrap();
    assert_eq!(
        cleanup_incomplete_overlay_staging(&fix.overlay, &fix.data, Some(&fix.bundle_root)).unwrap(),
        1
    );
    assert!(!leftover_stage.exists());
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.11").is_dir());

    // 5. 冷启动完整性校验：篡改 1.2.11 JAR -> 自动隔离并瞬时降级至上一已验证版 1.2.10
    fs::write(
        fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.11").join("app").join("zeqi.jar"),
        build_jar_bytes("1.2.11", &[("tampered.txt", b"oops")]),
    )
    .unwrap();
    let demoted = match resolve_verified_active_overlay(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.8",
        "1.2.8",
    ) {
        OverlayColdBootResolution::UseOverlay(v) => v,
        other => panic!("expected demotion to 1.2.10, got {other:?}"),
    };
    assert_eq!(demoted.version, "1.2.10");
    assert!(!fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.11").exists());

    // 6. 新版 DMG 延迟清理：bundle 1.2.12 >= active 1.2.10 -> 探测期不删，健康通过后才清理
    match resolve_verified_active_overlay(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.12",
        "1.2.12",
    ) {
        OverlayColdBootResolution::UseBundleBaseline {
            stale_overlay_to_cleanup,
            ..
        } => assert_eq!(stale_overlay_to_cleanup.as_deref(), Some("1.2.12")),
        other => panic!("expected UseBundleBaseline with stale cleanup, got {other:?}"),
    }
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.10").is_dir());

    // 如果包内版本低于激活版（1.2.8 < 1.2.10），防呆拒删
    assert!(!cleanup_stale_overlay_after_bundle_ready(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.8"
    )
    .unwrap());
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.10").is_dir());

    // 包内版本 1.2.12 健康通过后 -> 清理过时覆层与陈旧 installed-manifest
    assert!(cleanup_stale_overlay_after_bundle_ready(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.12"
    )
    .unwrap());
    assert!(!fix.overlay.exists());
    assert!(!fix.data.join(UPDATER_DIR).join(INSTALLED_FILE).exists());

    // 全程 .app 内 JAR 零变更、用户数据完好
    assert_eq!(sha256_file_hex(&bundle_jar).unwrap(), bundle_jar_sha_before);
    assert_eq!(fs::read(fix.data.join("personal.txt")).unwrap(), b"KEEP-MAC-USER-DATA");
    let _ = fs::remove_dir_all(&fix.root);
}

#[test]
fn overlay_rejects_native_binaries_runtime_overrides_and_enforces_min_mac_shell() {
    use super::apply_pending_overlay_update;
    use super::verify::validate_overlay_component_whitelist;

    // 1. 白名单严禁 runtime/jre、runtime/node 与 shell-exe
    for forbidden in ["runtime/jre", "runtime/node"] {
        let comp = ManifestComponent {
            version: Some("1.2.9".into()),
            kind: "zip-dir".into(),
            target: forbidden.into(),
            asset: Some("bad.zip".into()),
            allowed_entries: vec![],
            size: 10,
            sha256: "a".repeat(64),
        };
        assert!(validate_overlay_component_whitelist("rt", &comp).is_err());
    }
    let bundle_with_jre = ManifestComponent {
        version: Some("1.2.9".into()),
        kind: "zip-bundle".into(),
        target: ".".into(),
        asset: Some("bad.zip".into()),
        allowed_entries: vec!["app/zeqi.jar".into(), "runtime/jre".into()],
        size: 10,
        sha256: "a".repeat(64),
    };
    assert!(validate_overlay_component_whitelist("bundle", &bundle_with_jre).is_err());

    let (sk, pk) = make_keypair();
    let fix = setup_overlay_env("security", "1.2.8");
    let bundle_jar = fix.bundle_res.join("app").join("zeqi.jar");

    // 2. 拒绝扩展名黑名单 (.dylib) 与 Mach-O / Fat / ELF / PE 魔数伪装的无后缀文件
    let bad_payloads: &[(&str, &[u8])] = &[
        ("runtime/patchright-driver/package/evil.dylib", b"not-even-macho"),
        ("runtime/patchright-driver/package/macho64", &[0xCF, 0xFA, 0xED, 0xFE, 0, 0, 0, 0]),
        ("runtime/patchright-driver/package/macho_fat", &[0xCA, 0xFE, 0xBA, 0xBE, 0, 0, 0, 2]),
        ("runtime/patchright-driver/package/elfbin", &[0x7F, b'E', b'L', b'F', 2, 1, 1, 0]),
        ("runtime/patchright-driver/package/pebin", &[0x4D, 0x5A, 0x90, 0x00]),
    ];
    for &(entry_name, bytes) in bad_payloads {
        stage_overlay_bundle(
            &fix,
            &sk,
            "1.2.8",
            "1.2.9",
            Some("1.1.0"),
            Some("1.2.8"),
            "NOW",
            &[(entry_name, bytes)],
        );
        let res = apply_pending_overlay_update(
            &fix.overlay,
            &fix.data,
            &fix.bundle_res,
            Some(&fix.bundle_root),
            &bundle_jar,
            "1.2.8",
            &pk,
        );
        assert!(res.is_err(), "expected native binary entry {entry_name} to be rejected");
    }

    // 3. minMacShellVersion 独立门槛：仅抬高 minMacShellVersion 时旧壳跳过本次应用但完整保留票据，
    //    让用户随后打开正确的新版 DMG 时仍可消费该预约更新；
    //    仅抬高 Windows minShellVersion 但显式满足 minMacShellVersion 时放行 Mac 壳
    let _ = fs::remove_file(fix.data.join(UPDATER_DIR).join(LAST_OUTCOME_FILE));
    stage_overlay_bundle(&fix, &sk, "1.2.8", "1.2.9", Some("1.1.0"), Some("1.2.9"), "NOW", &[]);
    let mac_blocked = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &bundle_jar,
        "1.2.8",
        &pk,
    );
    assert!(mac_blocked.is_err());
    assert!(
        pending_update_path(&fix.data).is_file(),
        "old shell encountering higher minMacShellVersion must preserve pending-update.json"
    );
    assert!(
        !fix.data.join(UPDATER_DIR).join(LAST_OUTCOME_FILE).exists(),
        "deferred incompatible shell must not overwrite last-outcome.json with ERROR"
    );
    // 随后使用满足门槛的新壳 1.2.9 启动，直接消费前面保留下来的同一张票据
    let preserved_tx = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &bundle_jar,
        "1.2.9",
        &pk,
    )
    .expect("new shell 1.2.9 must consume the preserved ticket")
    .expect("has preserved tx");
    preserved_tx.rollback().unwrap();

    stage_overlay_bundle(&fix, &sk, "1.2.8", "1.2.9", Some("1.3.0"), Some("1.2.8"), "NOW", &[]);
    let mac_allowed = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &bundle_jar,
        "1.2.8",
        &pk,
    )
    .expect("mac shell meets minMacShellVersion even if minShellVersion is higher")
    .expect("has tx");
    mac_allowed.rollback().unwrap();

    let _ = fs::remove_dir_all(&fix.root);
}

#[test]
fn overlay_next_boot_snapshots_database_ignoring_zeqi_db_url() {
    use super::apply_pending_overlay_update;

    const POISON_DB_URL: &str = "jdbc:sqlite:non-existent-poison.db";
    // 子进程隔离环境变量注入，避免并行运行其他数据库快照测试时发生进程级环境污染
    if std::env::var("ZEQI_DB_URL").ok().as_deref() != Some(POISON_DB_URL) {
        let output = std::process::Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "updater::tests::overlay_next_boot_snapshots_database_ignoring_zeqi_db_url",
            ])
            .env("ZEQI_DB_URL", POISON_DB_URL)
            .output()
            .unwrap();
        let stdout = String::from_utf8_lossy(&output.stdout);
        assert!(
            output.status.success() && stdout.contains("1 passed; 0 failed"),
            "{stdout}\n{}",
            String::from_utf8_lossy(&output.stderr)
        );
        return;
    }

    let (sk, pk) = make_keypair();
    let fix = setup_overlay_env("next-boot-iso", "1.2.8");
    let bundle_jar = fix.bundle_res.join("app").join("zeqi.jar");
    fs::write(fix.data.join("db").join("zeqi.db"), b"SQLITE-REAL-USER-DB").unwrap();
    stage_overlay_bundle(&fix, &sk, "1.2.8", "1.2.9", Some("1.1.0"), Some("1.2.8"), "NEXT_BOOT", &[]);
    let tx = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &bundle_jar,
        "1.2.8",
        &pk,
    )
    .expect("overlay NEXT_BOOT must ignore inherited ZEQI_DB_URL")
    .expect("has tx");
    tx.rollback().unwrap();
    let backups = fs::read_dir(fix.data.join("backups"))
        .unwrap()
        .flatten()
        .count();
    assert!(backups >= 1, "expected cutover DB backup under data/backups");

    let _ = fs::remove_dir_all(&fix.root);
}

#[test]
fn overlay_recovery_demotion_invalidates_manifest_old_shell_preserves_overlay_and_commit_failure_is_bounded() {
    use super::{
        apply_pending_overlay_update, decide_overlay_trial_outcome,
        finalize_stale_overlay_cleanup_on_health, resolve_verified_active_overlay,
        OverlayColdBootResolution, OverlayCommitError, OverlayTrialDecision, OVERLAY_ACTIVE_FILE,
        OVERLAY_VERSIONS_DIR,
    };

    let (sk, pk) = make_keypair();
    let fix = setup_overlay_env("recovery-edge", "1.2.10");
    let bundle_jar = fix.bundle_res.join("app").join("zeqi.jar");

    // 1. P0-1：从 1.2.10 升级至 1.2.11（均兼容 1.2.8 壳）并提交 -> installed-manifest 指向 1.2.11；
    //    随后 1.2.11 的 JAR 损坏，冷启动自动降级至 1.2.10 时必须同步作废陈旧 installed-manifest.json
    stage_overlay_bundle(&fix, &sk, "1.2.10", "1.2.11", Some("1.1.0"), Some("1.2.8"), "NOW", &[]);
    let tx11 = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &bundle_jar,
        "1.2.10",
        &pk,
    )
    .unwrap()
    .unwrap();
    tx11.commit().unwrap();
    assert!(fix.data.join(UPDATER_DIR).join(INSTALLED_FILE).is_file());

    stage_overlay_bundle(&fix, &sk, "1.2.11", "1.2.12", Some("1.1.0"), Some("1.2.8"), "NOW", &[]);
    let tx12 = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.11").join("app").join("zeqi.jar"),
        "1.2.10",
        &pk,
    )
    .unwrap()
    .unwrap();
    tx12.commit().unwrap();
    assert!(fix.data.join(UPDATER_DIR).join(INSTALLED_FILE).is_file());

    fs::write(
        fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.12").join("app").join("zeqi.jar"),
        build_jar_bytes("1.2.12", &[("corrupt.txt", b"bad")]),
    )
    .unwrap();
    let demoted = match resolve_verified_active_overlay(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.10",
        "1.2.10",
    ) {
        OverlayColdBootResolution::UseOverlay(v) => v,
        other => panic!("expected demotion to 1.2.11, got {other:?}"),
    };
    assert_eq!(demoted.version, "1.2.11");
    assert!(
        !fix.data.join(UPDATER_DIR).join(INSTALLED_FILE).exists(),
        "demotion must invalidate stale installed-manifest.json so user can re-download 1.2.12"
    );

    // 2. P1-1：安装要求最低 1.2.10 壳的 1.2.13 覆层；若用户误打开旧 1.2.8 DMG，
    //    仅本次启动回退兼容版本，绝不可修改 active.json 或删除 1.2.13 目录
    stage_overlay_bundle(&fix, &sk, "1.2.11", "1.2.13", Some("1.1.0"), Some("1.2.10"), "NOW", &[]);
    let tx13 = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &demoted.jar_path,
        "1.2.10",
        &pk,
    )
    .unwrap()
    .unwrap();
    tx13.commit().unwrap();

    let active_json_before = fs::read(fix.overlay.join(OVERLAY_ACTIVE_FILE)).unwrap();
    // 旧 1.2.8 壳启动：previous 1.2.11 兼容 1.2.8，回退到 1.2.11 运行，但共享指针与 1.2.13 目录毫发无损
    let fallback_prev = match resolve_verified_active_overlay(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.8",
        "1.2.8",
    ) {
        OverlayColdBootResolution::UseOverlay(v) => v,
        other => panic!("expected read-only fallback to compatible previous 1.2.11, got {other:?}"),
    };
    assert_eq!(fallback_prev.version, "1.2.11");
    assert_eq!(fs::read(fix.overlay.join(OVERLAY_ACTIVE_FILE)).unwrap(), active_json_before);
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.13").join("app").join("zeqi.jar").is_file());

    // 更旧 1.2.7 壳启动（连 1.2.11 的 min=1.2.8 都不满足）：回退包内基线，仍不删除 1.2.13 与 active.json
    match resolve_verified_active_overlay(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.7",
        "1.2.7",
    ) {
        OverlayColdBootResolution::UseBundleBaseline {
            stale_overlay_to_cleanup,
            ..
        } => assert!(stale_overlay_to_cleanup.is_none()),
        other => panic!("expected read-only UseBundleBaseline for 1.2.7 shell, got {other:?}"),
    }
    assert_eq!(fs::read(fix.overlay.join(OVERLAY_ACTIVE_FILE)).unwrap(), active_json_before);
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.13").is_dir());

    // 重新用 1.2.10 壳启动：1.2.13 完好可用
    match resolve_verified_active_overlay(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.10",
        "1.2.10",
    ) {
        OverlayColdBootResolution::UseOverlay(v) => assert_eq!(v.version, "1.2.13"),
        other => panic!("expected 1.2.13 intact for 1.2.10 shell, got {other:?}"),
    }

    // 3. P1-3：新版 DMG 健康检查失败或返回版本不符时，finalize_stale_overlay_cleanup_on_health 绝不删旧覆层
    assert!(!finalize_stale_overlay_cleanup_on_health(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.15",
        None,
    )
    .unwrap());
    assert!(!finalize_stale_overlay_cleanup_on_health(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
        "1.2.15",
        Some("1.2.13"),
    )
    .unwrap());
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.13").is_dir());

    // 试运行决策共用规则：版本匹配才 Commit，不符/早退/超时一律 Rollback
    assert_eq!(
        decide_overlay_trial_outcome("1.2.14", Some("v1.2.14"), None),
        OverlayTrialDecision::Commit
    );
    assert!(matches!(
        decide_overlay_trial_outcome("1.2.14", Some("1.2.13"), None),
        OverlayTrialDecision::Rollback(_)
    ));
    assert!(matches!(
        decide_overlay_trial_outcome("1.2.14", None, Some("exit status: 1")),
        OverlayTrialDecision::Rollback(_)
    ));
    assert!(matches!(
        decide_overlay_trial_outcome("1.2.14", None, None),
        OverlayTrialDecision::Rollback(_)
    ));

    // 4. P0-2：提交阶段写入 active.json 失败返回 BeforeActivation { tx }，
    //    停机前绝不删除仍在运行的候选目录，先清票据防循环，待调用方确认 JVM 停机后再清理候选目录
    stage_overlay_bundle(&fix, &sk, "1.2.13", "1.2.14", Some("1.1.0"), Some("1.2.10"), "NOW", &[]);
    let tx14 = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.13").join("app").join("zeqi.jar"),
        "1.2.10",
        &pk,
    )
    .unwrap()
    .unwrap();
    let active_path = fix.overlay.join(OVERLAY_ACTIVE_FILE);
    fs::remove_file(&active_path).unwrap();
    fs::create_dir_all(active_path.join("blocker")).unwrap();
    fs::write(active_path.join("blocker").join("lock.txt"), b"x").unwrap();

    let commit_err = tx14.commit().expect_err("commit must fail when active.json is a non-empty dir");
    let unactivated_tx = match commit_err {
        OverlayCommitError::BeforeActivation { tx, .. } => tx,
        other => panic!("expected BeforeActivation with deferred tx, got {other:?}"),
    };
    assert!(
        fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.14").join("app").join("zeqi.jar").is_file(),
        "candidate dir must remain intact until caller confirms JVM stopped"
    );
    assert!(!pending_update_path(&fix.data).exists());
    let outcome: LastUpdateOutcome = serde_json::from_slice(
        &fs::read(fix.data.join(UPDATER_DIR).join(LAST_OUTCOME_FILE)).unwrap(),
    )
    .unwrap();
    assert_eq!(outcome.status, "ERROR");

    // 模拟调用方确认 JVM 已安全停机后，再执行候选目录清理
    unactivated_tx.cleanup_after_commit_failure().unwrap();
    assert!(!fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.14").exists());

    // 恢复 active.json 后验证：
    // (a) P2：若停机被拒后应用被强杀，残留的未激活孤儿版本目录在下次冷启动清理阶段会被自动回收，
    //     且已激活版本（1.2.13）与上一验证版（1.2.11）均毫发无损
    fs::remove_dir_all(&active_path).unwrap();
    fs::write(&active_path, &active_json_before).unwrap();
    let orphan_unactivated = fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.14");
    fs::create_dir_all(orphan_unactivated.join("app")).unwrap();
    fs::write(orphan_unactivated.join("app").join("zeqi.jar"), b"orphan").unwrap();
    let cleaned = super::cleanup_incomplete_overlay_staging(
        &fix.overlay,
        &fix.data,
        Some(&fix.bundle_root),
    )
    .unwrap();
    assert_eq!(cleaned, 1);
    assert!(!orphan_unactivated.exists());
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.13").is_dir());
    assert!(fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.11").is_dir());

    // (b) P1-1：尚无 active.json（首次热更新前）时，1.2.10 预约了 1.2.11（minMacShell=1.2.8）；
    //     用户误打开旧 1.2.8 DMG 时绝不可删票据，随后打开正确的 1.2.10 仍可正常接管更新
    let first_fix = setup_overlay_env("old-dmg-no-overlay", "1.2.10");
    let first_bundle_jar = first_fix.bundle_res.join("app").join("zeqi.jar");
    let old_dmg_jar = first_fix.root.join("old-1.2.8-zeqi.jar");
    fs::write(&old_dmg_jar, build_jar_bytes("1.2.8", &[])).unwrap();
    stage_overlay_bundle(
        &first_fix,
        &sk,
        "1.2.10",
        "1.2.11",
        Some("1.1.0"),
        Some("1.2.8"),
        "NEXT_BOOT",
        &[],
    );
    let old_dmg_res = apply_pending_overlay_update(
        &first_fix.overlay,
        &first_fix.data,
        &first_fix.bundle_res,
        Some(&first_fix.bundle_root),
        &old_dmg_jar,
        "1.2.8",
        &pk,
    );
    assert!(old_dmg_res.is_err());
    assert!(
        pending_update_path(&first_fix.data).is_file(),
        "old 1.2.8 DMG must preserve 1.2.10->1.2.11 ticket even before active.json exists"
    );
    assert!(!first_fix.data.join(UPDATER_DIR).join(LAST_OUTCOME_FILE).exists());
    let resumed_tx = apply_pending_overlay_update(
        &first_fix.overlay,
        &first_fix.data,
        &first_fix.bundle_res,
        Some(&first_fix.bundle_root),
        &first_bundle_jar,
        "1.2.10",
        &pk,
    )
    .expect("real 1.2.10 DMG must consume preserved ticket")
    .expect("has tx");
    resumed_tx.commit().unwrap();
    let _ = fs::remove_dir_all(&first_fix.root);

    // (c) 验证 rollback 若票据无法删除必须返回 Err 而非静默忽略
    stage_overlay_bundle(&fix, &sk, "1.2.13", "1.2.14", Some("1.1.0"), Some("1.2.10"), "NOW", &[]);
    let tx14_rb = apply_pending_overlay_update(
        &fix.overlay,
        &fix.data,
        &fix.bundle_res,
        Some(&fix.bundle_root),
        &fix.overlay.join(OVERLAY_VERSIONS_DIR).join("1.2.13").join("app").join("zeqi.jar"),
        "1.2.10",
        &pk,
    )
    .unwrap()
    .unwrap();
    let pending = pending_update_path(&fix.data);
    fs::remove_file(&pending).unwrap();
    fs::create_dir_all(pending.join("stuck")).unwrap();
    fs::write(pending.join("stuck").join("x"), b"1").unwrap();
    let rb_err = tx14_rb.rollback().expect_err("rollback must surface pending-update delete failure");
    assert!(rb_err.contains("清理待应用更新票据失败"), "unexpected rollback error: {rb_err}");

    let _ = fs::remove_dir_all(&fix.root);
}
