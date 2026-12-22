mod db_snapshot;
mod fs_guard;
mod model;
mod overlay;
mod verify;
mod version;

use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use serde::{Deserialize, Serialize};

use db_snapshot::snapshot_database_at_cutover;
pub(crate) use fs_guard::assert_plain_path;
use fs_guard::{
    assert_path_safe_under_work, assert_plain_tree, new_nonce, present, remove_file_if_present,
    remove_tree_if_present, rename_with_retry, sanitize_relative_path, verified_roots,
    write_json_durable,
};
pub use model::*;
pub use overlay::*;
use verify::{
    extract_bundle_safely, extract_zip_safely, prepare_verified_file, sha256_eq,
    validate_component_whitelist, verify_bundle_dir_complete, ALLOWED_DIR_TARGETS,
    ALLOWED_FILE_TARGETS, ALLOWED_LEGAL_ENTRIES,
};
pub use verify::{sha256_file_hex, verify_ed25519};
use version::{now_epoch_string, valid_version};
pub use version::{compare_versions, normalize_version, read_app_version};

/// 后端向桌面壳移交「立即重启并应用已校验更新」的专用退出码。
pub const EXIT_CODE_APPLY_UPDATE: i32 = 42;

/// 与 Java UpdateTrustAnchor.PRODUCTION_PUBLIC_KEY_HEX 保持字节级一致的 32 字节 Ed25519 生产公钥。
pub const PRODUCTION_PUBLIC_KEY: [u8; 32] = [
    0x94, 0xb5, 0xb3, 0x12, 0xf4, 0x41, 0xff, 0x6c, 0xb7, 0x19, 0xf0, 0x9f, 0x79, 0x8e, 0x38, 0xd4,
    0x16, 0x98, 0x7d, 0x7d, 0x10, 0x69, 0x0f, 0x15, 0xaa, 0xe1, 0x4a, 0x39, 0x11, 0x56, 0xd5, 0x6a,
];

pub(super) const UPDATER_DIR: &str = ".updater";
pub(super) const PENDING_FILE: &str = "pending-update.json";
pub(super) const INSTALLED_FILE: &str = "installed-manifest.json";
const LAST_OUTCOME_FILE: &str = "last-outcome.json";
const JOURNAL_FILE: &str = "tx-journal.json";

#[derive(Clone, Copy, PartialEq, Eq, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
enum JournalPhase {
    Applying,
    RolledBack,
    Committed,
}

#[derive(Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct JournalEntry {
    target: String,
    is_dir: bool,
    had_original: bool,
}

#[derive(Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct UpdateJournal {
    nonce: String,
    phase: JournalPhase,
    from_version: String,
    target_version: String,
    entries: Vec<JournalEntry>,
    staged_files: Vec<String>,
    database_snapshot: bool,
    installed: Option<InstalledManifest>,
}

/// 已替换程序文件，等待新版后端的健康自检。
#[derive(Debug)]
pub struct AppliedUpdateTx {
    work_dir: PathBuf,
    data_dir: PathBuf,
    journal: UpdateJournal,
    manifest: ManifestPayload,
    shell_version: String,
    applied_ids: Vec<String>,
    pub from_version: String,
    pub target_version: String,
}

pub fn pending_update_path(data_dir: &Path) -> PathBuf {
    data_dir.join(UPDATER_DIR).join(PENDING_FILE)
}

pub fn has_pending_update(data_dir: &Path) -> bool {
    pending_update_path(data_dir).is_file()
}

pub fn has_update_journal(data_dir: &Path) -> bool {
    !matches!(
        fs::symlink_metadata(data_dir.join(UPDATER_DIR).join(JOURNAL_FILE)),
        Err(e) if e.kind() == io::ErrorKind::NotFound
    )
}

pub(super) fn write_last_outcome(
    data_dir: &Path,
    status: &str,
    from: &str,
    target: &str,
    message: &str,
) {
    let outcome = LastUpdateOutcome {
        status: status.into(),
        from_version: normalize_version(from),
        target_version: normalize_version(target),
        message: message.into(),
        timestamp: now_epoch_string(),
    };
    let _ = write_json_durable(
        &data_dir.join(UPDATER_DIR).join(LAST_OUTCOME_FILE),
        &outcome,
    );
}

/// 必须先于便携 JAR 和运行时的布局探测执行。
pub fn recover_interrupted_update(work_dir: &Path, data_dir: &Path) -> Result<bool, String> {
    if !has_update_journal(data_dir) {
        return Ok(false);
    }
    let (work, data) = verified_roots(work_dir, data_dir)?;
    let path = journal_path(&data);
    assert_plain_path(&path)?;
    let raw = fs::read(&path).map_err(|e| format!("读取更新事务日志失败: {e}"))?;
    let mut journal: UpdateJournal =
        serde_json::from_slice(&raw).map_err(|e| format!("解析更新事务日志失败: {e}"))?;
    finish_transaction(&work, &data, &mut journal)?;
    Ok(true)
}

pub fn apply_pending_update(
    work_dir: &Path,
    data_dir: &Path,
    current_shell_version: &str,
    public_key: &[u8; 32],
) -> Result<Option<AppliedUpdateTx>, String> {
    if !has_pending_update(data_dir) {
        return Ok(None);
    }
    let (work, data) = verified_roots(work_dir, data_dir)?;
    let path = pending_update_path(&data);
    assert_plain_path(&path)?;
    if has_update_journal(&data) {
        return Err("仍有一笔更新事务等待恢复".into());
    }
    let raw = fs::read(&path).map_err(|e| format!("读取待应用更新票据失败: {e}"))?;
    let pending: PendingUpdateDescriptor = match serde_json::from_slice(&raw) {
        Ok(pending) => pending,
        Err(e) => {
            remove_file_if_present(&path)?;
            return Err(format!("解析待应用更新票据失败: {e}"));
        }
    };
    match apply_pending_inner(&work, &data, current_shell_version, public_key, &pending) {
        Ok(tx) => Ok(tx),
        Err(err) => {
            // 已经开始替换的事务要保留交接票据，待下次启动恢复。
            if !has_update_journal(&data) && path.is_file() {
                remove_file_if_present(&path)?;
                write_last_outcome(
                    &data,
                    "ERROR",
                    &pending.from_version,
                    &pending.target_version,
                    "更新文件未能应用，已保留当前版本。可在启动日志中查看原因。",
                );
            }
            Err(err)
        }
    }
}

fn apply_pending_inner(
    work: &Path,
    data: &Path,
    shell_version: &str,
    public_key: &[u8; 32],
    pending: &PendingUpdateDescriptor,
) -> Result<Option<AppliedUpdateTx>, String> {
    if pending.schema_version != 1 || pending.components.is_empty() {
        return Err("更新票据协议不受支持或没有待替换组件".into());
    }
    let bytes = BASE64
        .decode(pending.manifest_base64.trim())
        .map_err(|e| format!("清单 Base64 解码失败: {e}"))?;
    verify_ed25519(public_key, &bytes, &pending.signature_base64)?;
    let manifest: ManifestPayload =
        serde_json::from_slice(&bytes).map_err(|e| format!("已验签清单解析失败: {e}"))?;
    let target = normalize_version(&manifest.version);
    if manifest.schema_version != 1
        || !valid_version(&manifest.version)
        || target != normalize_version(&pending.target_version)
    {
        return Err("已验签清单的协议或目标版本与票据不符".into());
    }
    if let Some(min_shell) = manifest
        .min_shell_version
        .as_deref()
        .filter(|v| !v.trim().is_empty())
    {
        if !valid_version(min_shell) || compare_versions(shell_version, min_shell) < 0 {
            return Err("当前桌面壳低于清单要求的最低兼容版本".into());
        }
    }

    let current_jar = work.join("app").join("zeqi.jar");
    assert_plain_path(&current_jar)?;
    let disk_version = read_app_version(&current_jar)?;
    if compare_versions(&target, &disk_version) <= 0 {
        remove_file_if_present(&pending_update_path(data))?;
        return Ok(None);
    }
    // 票据是针对当时安装的组件集计算的。安装基线变了要重新检查，不能直接套用旧差异集。
    if !valid_version(&pending.from_version)
        || compare_versions(&disk_version, &pending.from_version) != 0
    {
        return Err("当前安装已变更，请重新检查更新".into());
    }

    let staging = data.join(UPDATER_DIR).join("staging");
    assert_plain_path(&staging)?;
    let staging = fs::canonicalize(&staging).map_err(|e| format!("找不到更新暂存目录: {e}"))?;
    if !staging.starts_with(data) {
        return Err("更新暂存目录越出数据目录".into());
    }

    let mut journal = UpdateJournal {
        nonce: new_nonce(),
        phase: JournalPhase::Applying,
        from_version: disk_version,
        target_version: target,
        entries: Vec::new(),
        staged_files: Vec::new(),
        database_snapshot: pending.db_backup_path.is_some(),
        installed: None,
    };
    let scratch = journal_scratch(data, &journal);
    assert_plain_path(&scratch)?;
    fs::create_dir(&scratch).map_err(|e| format!("创建更新事务目录失败: {e}"))?;

    let mut applied_ids = Vec::new();
    let result = (|| {
        for (idx, sc) in pending.components.iter().enumerate() {
            let comp = manifest
                .components
                .get(&sc.id)
                .ok_or_else(|| format!("票据组件 {} 未在清单中声明", sc.id))?;
            if applied_ids.contains(&sc.id)
                || comp.kind != sc.kind
                || comp.target != sc.target
                || !sha256_eq(&comp.sha256, &sc.sha256)
                || comp.allowed_entries != sc.allowed_entries
                || comp.size != sc.size
            {
                return Err(format!("组件 {} 重复或与已签名清单不一致", sc.id));
            }
            validate_component_whitelist(&sc.id, comp)?;
            let staged_rel = sanitize_relative_path(&sc.staged_relative_path)?;
            let staged = data.join(&staged_rel);
            assert_plain_path(&staged)?;
            let staged =
                fs::canonicalize(&staged).map_err(|e| format!("更新暂存文件不存在: {e}"))?;
            if !staged.starts_with(&staging) || !staged.is_file() {
                return Err("暂存文件路径越界或类型不符".into());
            }
            if fs::metadata(&staged).map_err(|e| e.to_string())?.len() != comp.size {
                return Err(format!("组件 {} 大小校验失败", sc.id));
            }
            match comp.kind.as_str() {
                "file" => {
                    let path = plan_entry(work, &scratch, &mut journal, &comp.target, false)?;
                    prepare_verified_file(&staged, &path, comp)?;
                }
                "zip-dir" => {
                    let path = plan_entry(work, &scratch, &mut journal, &comp.target, true)?;
                    let archive = scratch.join(format!("verified-{idx}.zip"));
                    prepare_verified_file(&staged, &archive, comp)?;
                    extract_zip_safely(&archive, &path, None)?;
                    remove_file_if_present(&archive)?;
                }
                "zip-files" => {
                    let unpacked = scratch.join(format!("unpack-{idx}"));
                    let archive = scratch.join(format!("verified-{idx}.zip"));
                    prepare_verified_file(&staged, &archive, comp)?;
                    extract_zip_safely(&archive, &unpacked, Some(&comp.allowed_entries))?;
                    remove_file_if_present(&archive)?;
                    for name in &comp.allowed_entries {
                        let prepared = plan_entry(work, &scratch, &mut journal, name, false)?;
                        rename_with_retry(&unpacked.join(name), &prepared)
                            .map_err(|e| format!("整理更新文件 {name} 失败: {e}"))?;
                    }
                }
                "zip-bundle" => {
                    let unpacked = scratch.join(format!("unpack-{idx}"));
                    let archive = scratch.join(format!("verified-{idx}.zip"));
                    prepare_verified_file(&staged, &archive, comp)?;
                    extract_bundle_safely(&archive, &unpacked, &comp.allowed_entries)?;
                    remove_file_if_present(&archive)?;
                    for entry_name in &comp.allowed_entries {
                        let src = unpacked.join(entry_name);
                        let is_dir = ALLOWED_DIR_TARGETS.contains(&entry_name.as_str());
                        if is_dir {
                            verify_bundle_dir_complete(&src, entry_name)?;
                            assert_plain_tree(&src)?;
                        } else {
                            let meta = fs::metadata(&src)
                                .map_err(|_| format!("更新包缺少目标文件: {entry_name}"))?;
                            if !meta.is_file() || meta.len() == 0 {
                                return Err(format!("更新包目标文件无效或为空: {entry_name}"));
                            }
                            assert_plain_path(&src)?;
                        }
                        let prepared =
                            plan_entry(work, &scratch, &mut journal, entry_name, is_dir)?;
                        rename_with_retry(&src, &prepared)
                            .map_err(|e| format!("整理更新条目 {entry_name} 失败: {e}"))?;
                    }
                    let _ = remove_tree_if_present(&unpacked);
                }
                _ => unreachable!("validated component"),
            }
            applied_ids.push(sc.id.clone());
            journal.staged_files.push(sc.staged_relative_path.clone());
        }
        if pending.mode.as_deref() == Some("NEXT_BOOT") {
            journal.database_snapshot |= snapshot_database_at_cutover(work, data, pending, false)?;
        }
        write_json_durable(&journal_path(data), &journal)?;
        for (i, entry) in journal.entries.iter().enumerate() {
            let target_path = work.join(&entry.target);
            assert_path_safe_under_work(work, &target_path)?;
            if let Some(parent) = target_path.parent() {
                fs::create_dir_all(parent).map_err(|e| format!("创建目标父目录失败: {e}"))?;
            }
            if entry.had_original {
                rename_with_retry(&target_path, &scratch.join(format!("old-{i}")))
                    .map_err(|e| format!("备份 {} 失败: {e}", target_path.display()))?;
            }
            rename_with_retry(&scratch.join(format!("new-{i}")), &target_path)
                .map_err(|e| format!("写入 {} 失败: {e}", target_path.display()))?;
        }
        Ok(())
    })();

    if let Err(err) = result {
        if has_update_journal(data) {
            if let Err(restore_err) = finish_transaction(work, data, &mut journal) {
                return Err(format!("{err}；{restore_err}"));
            }
            return Err(err);
        }
        let _ = remove_tree_if_present(&scratch);
        return Err(err);
    }

    Ok(Some(AppliedUpdateTx {
        work_dir: work.into(),
        data_dir: data.into(),
        shell_version: normalize_version(shell_version),
        from_version: journal.from_version.clone(),
        target_version: journal.target_version.clone(),
        journal,
        manifest,
        applied_ids,
    }))
}

impl AppliedUpdateTx {
    pub fn commit(mut self) -> Result<(), String> {
        self.journal.installed = Some(self.installed_manifest()?);
        self.journal.phase = JournalPhase::Committed;
        write_json_durable(&journal_path(&self.data_dir), &self.journal)?;
        finish_transaction(&self.work_dir, &self.data_dir, &mut self.journal)
    }

    pub fn rollback(mut self) -> Result<(), String> {
        finish_transaction(&self.work_dir, &self.data_dir, &mut self.journal)
    }

    fn installed_manifest(&self) -> Result<InstalledManifest, String> {
        let path = self.data_dir.join(UPDATER_DIR).join(INSTALLED_FILE);
        assert_plain_path(&path)?;
        let mut components = fs::read(path)
            .ok()
            .and_then(|b| serde_json::from_slice::<InstalledManifest>(&b).ok())
            .map(|m| m.components)
            .unwrap_or_default();
        for id in &self.applied_ids {
            let comp = &self.manifest.components[id];
            let modified = fs::metadata(self.work_dir.join(&comp.target))
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0);
            components.insert(
                id.clone(),
                InstalledComponent {
                    version: comp.version.clone(),
                    sha256: comp.sha256.to_ascii_lowercase(),
                    size: comp.size,
                    last_modified_millis: modified,
                },
            );
        }
        Ok(InstalledManifest {
            schema_version: 1,
            version: self.target_version.clone(),
            shell_version: self.shell_version.clone(),
            min_shell_version: self
                .manifest
                .effective_min_shell_version(false)
                .map(normalize_version),
            updated_at: now_epoch_string(),
            components,
        })
    }
}

fn plan_entry(
    work: &Path,
    scratch: &Path,
    journal: &mut UpdateJournal,
    target: &str,
    is_dir: bool,
) -> Result<PathBuf, String> {
    if journal
        .entries
        .iter()
        .any(|entry| entry.target.eq_ignore_ascii_case(target))
    {
        return Err(format!("更新目标重复: {target}"));
    }
    let path = work.join(target);
    assert_path_safe_under_work(work, &path)?;
    let had_original = present(&path)?;
    if had_original {
        if is_dir {
            assert_plain_tree(&path)?;
        } else if !path.is_file() {
            return Err(format!("目标不是普通文件: {target}"));
        }
    }
    let index = journal.entries.len();
    journal.entries.push(JournalEntry {
        target: target.into(),
        is_dir,
        had_original,
    });
    Ok(scratch.join(format!("new-{index}")))
}

fn journal_path(data: &Path) -> PathBuf {
    data.join(UPDATER_DIR).join(JOURNAL_FILE)
}

fn journal_scratch(data: &Path, journal: &UpdateJournal) -> PathBuf {
    data.join(UPDATER_DIR).join(format!("tx-{}", journal.nonce))
}

fn validate_journal(journal: &UpdateJournal) -> Result<(), String> {
    if journal.nonce.is_empty()
        || journal.nonce.len() > 64
        || !journal
            .nonce
            .bytes()
            .all(|b| b.is_ascii_digit() || b == b'-')
    {
        return Err("事务编号格式无效".into());
    }
    let mut targets = std::collections::BTreeSet::new();
    for entry in &journal.entries {
        let allowed = if entry.is_dir {
            ALLOWED_DIR_TARGETS.contains(&entry.target.as_str())
        } else {
            ALLOWED_FILE_TARGETS.contains(&entry.target.as_str())
                || ALLOWED_LEGAL_ENTRIES.contains(&entry.target.as_str())
        };
        if !allowed || !targets.insert(&entry.target) {
            return Err("事务日志包含白名单外或重复目标".into());
        }
    }
    Ok(())
}

fn finish_transaction(work: &Path, data: &Path, journal: &mut UpdateJournal) -> Result<(), String> {
    validate_journal(journal)?;
    let scratch = journal_scratch(data, journal);
    assert_plain_path(&scratch)?;
    if journal.phase == JournalPhase::Applying {
        if !scratch.is_dir() {
            return Err("更新事务缺少备份目录，需核对安装文件".into());
        }
        if let Err(errors) = restore_backups_reverse(work, &scratch, &journal.entries) {
            write_last_outcome(
                data,
                "ERROR",
                &journal.from_version,
                &journal.target_version,
                "更新恢复暂未完成。备份已保留，下次启动会继续恢复。",
            );
            return Err(format!("恢复更新事务失败: {}", errors.join("；")));
        }
        journal.phase = JournalPhase::RolledBack;
        write_json_durable(&journal_path(data), journal)?;
    }

    let (status, message) = if journal.phase == JournalPhase::Committed {
        let installed = journal.installed.as_ref().ok_or("已提交事务缺少安装记录")?;
        write_json_durable(&data.join(UPDATER_DIR).join(INSTALLED_FILE), installed)?;
        let staging = data.join(UPDATER_DIR).join("staging");
        for file in &journal.staged_files {
            let path = data.join(sanitize_relative_path(file)?);
            if !path.starts_with(&staging) || path == staging {
                return Err("事务日志中的暂存文件越界".into());
            }
            remove_file_if_present(&path)?;
            if let Some(parent) = path.parent().filter(|p| *p != staging) {
                let _ = fs::remove_dir(parent);
            }
        }
        ("SUCCESS", format!("已升级至 v{}。", journal.target_version))
    } else {
        (
            "ROLLED_BACK",
            format!("更新未完成，已恢复至 v{}。", journal.from_version),
        )
    };
    remove_file_if_present(&pending_update_path(data))?;
    remove_tree_if_present(&scratch)?;
    let message = if journal.database_snapshot {
        format!("{message} 数据库备份保存在数据目录的 backups 文件夹。")
    } else {
        message
    };
    write_last_outcome(
        data,
        status,
        &journal.from_version,
        &journal.target_version,
        &message,
    );
    remove_file_if_present(&journal_path(data))
}

fn restore_backups_reverse(
    work: &Path,
    scratch: &Path,
    entries: &[JournalEntry],
) -> Result<(), Vec<String>> {
    let mut errors = Vec::new();
    for (i, entry) in entries.iter().enumerate().rev() {
        let target = work.join(&entry.target);
        let backup = scratch.join(format!("old-{i}"));
        let prepared = scratch.join(format!("new-{i}"));
        let result: Result<(), String> = (|| {
            assert_path_safe_under_work(work, &target)?;
            assert_plain_path(&backup)?;
            assert_plain_path(&prepared)?;
            let target_present = present(&target)?;
            let prepared_present = present(&prepared)?;
            let backup_present = present(&backup)?;
            if entry.had_original && !backup_present {
                return if target_present && prepared_present {
                    Ok(())
                } else {
                    Err("无法确认目标已还原，原组件备份缺失".into())
                };
            }
            if target_present {
                if prepared_present {
                    return Err("目标与待应用组件同时存在，无法安全恢复".into());
                }
                if entry.is_dir {
                    assert_plain_tree(&target)?;
                }
                // 先把新版移回暂存。这样恢复旧版后即使立刻断电，目录状态也能证明该项已还原。
                rename_with_retry(&target, &prepared).map_err(|e| e.to_string())?;
            }
            if entry.had_original {
                if entry.is_dir {
                    assert_plain_tree(&backup)?;
                }
                rename_with_retry(&backup, &target).map_err(|e| e.to_string())?;
            }
            Ok(())
        })();
        if let Err(err) = result {
            errors.push(format!("{}: {err}", entry.target));
        }
    }
    if errors.is_empty() {
        Ok(())
    } else {
        Err(errors)
    }
}

#[cfg(test)]
mod tests;
