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
