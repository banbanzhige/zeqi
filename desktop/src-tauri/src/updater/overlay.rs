use std::fs;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;

use super::db_snapshot::snapshot_database_at_cutover;
use super::fs_guard::{
    assert_plain_path, assert_plain_tree, copy_synced, new_nonce, present, remove_file_if_present,
    remove_tree_if_present, rename_with_retry, sanitize_relative_path, verified_overlay_roots,
    write_json_durable,
};
use super::model::{
    InstalledComponent, InstalledManifest, ManifestPayload, OverlayActivePointer,
    PendingUpdateDescriptor,
};
use super::verify::{
    assert_overlay_non_jar_file_safe, extract_bundle_for_overlay, extract_zip_for_overlay,
    prepare_verified_file, sha256_eq, sha256_file_hex, strip_unix_exec_bit,
    validate_overlay_component_whitelist, verify_bundle_dir_complete, verify_ed25519,
    OVERLAY_ALLOWED_DIR_TARGETS,
};
use super::version::{compare_versions, normalize_version, now_epoch_string, read_app_version, valid_version};
use super::{
    has_pending_update, pending_update_path, write_last_outcome, INSTALLED_FILE, UPDATER_DIR,
};

pub const OVERLAY_ACTIVE_FILE: &str = "active.json";
pub const OVERLAY_VERSIONS_DIR: &str = "versions";
const STAGE_PREFIX: &str = ".stage-";

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct VerifiedOverlayVersion {
    pub version: String,
    pub version_dir: PathBuf,
    pub jar_path: PathBuf,
    pub template_db: Option<PathBuf>,
    pub driver_dir: PathBuf,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum OverlayColdBootResolution {
    UseOverlay(VerifiedOverlayVersion),
    UseBundleBaseline {
        /// 新版 `.dmg` 包内版本 `>=` 旧覆层版本时，延迟到新 `.app` 健康通过后再清理。
        stale_overlay_to_cleanup: Option<String>,
        note: Option<String>,
    },
}

/// 已将新版解压并校验到独立目录 `overlay/versions/<target>/`，尚未修改 `active.json`。
/// 试运行成功时通过 `commit()` 原子切换指针；失败时通过 `rollback()` 删除候选目录秒退旧版。
#[derive(Debug)]
pub struct AppliedOverlayTx {
    overlay_dir: PathBuf,
    data_dir: PathBuf,
    candidate_dir: PathBuf,
    candidate_jar_sha256: String,
    effective_min_shell_version: Option<String>,
    manifest: ManifestPayload,
    shell_version: String,
    applied_ids: Vec<String>,
    staged_files: Vec<String>,
    database_snapshot: bool,
    pub from_version: String,
    pub target_version: String,
}

/// 覆层提交事务失败阶段区分，避免调用方盲目重启造成无限循环或在停机前误删运行中目录。
#[derive(Debug)]
pub enum OverlayCommitError {
    /// 尚未原子切换 `active.json` 即失败：保留仍在运行的 `tx`（暂不删候选目录），
    /// 交由调用方先确认 JVM 已停止后再调用 `tx.cleanup_after_commit_failure()` 回收候选目录。
    BeforeActivation {
        message: String,
        tx: AppliedOverlayTx,
    },
    /// `active.json` 已原子切换至新版本，仅目录同步或收尾清理（写安装清单/删票据/裁旧目录）失败；
    /// 当前新版后端已健康运行，无需杀进程重启，绝不可删除候选目录。
    AfterActivation {
        message: String,
        pending_cleared: bool,
    },
}

impl std::fmt::Display for OverlayCommitError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::BeforeActivation { message, .. } => write!(f, "激活覆层指针前提交失败: {message}"),
            Self::AfterActivation { message, .. } => {
                write!(f, "覆层已激活但收尾清理未完全成功: {message}")
            }
        }
    }
}

enum ApplyOverlayInnerError {
    /// 已验签票据完好，但当前启动的旧桌面壳版本不满足最低壳门槛（如误开旧 DMG）。
    /// 必须保留 `pending-update.json` 且不写 `ERROR`，避免吞掉新版应用的预约更新。
    DeferredIncompatibleShell(String),
    /// 票据损坏、验签/哈希/安全检查失败或其他不可恢复错误。
    Failed(String),
}

impl From<String> for ApplyOverlayInnerError {
    fn from(value: String) -> Self {
        Self::Failed(value)
    }
}

impl From<&str> for ApplyOverlayInnerError {
    fn from(value: &str) -> Self {
        Self::Failed(value.to_string())
    }
}

#[derive(Debug)]
enum VerifyOverlayError {
    /// 共享覆层目录与文件完好，但当前启动的桌面壳版本低于其 `min_shell_version`（例如误打开旧版 DMG）。
    /// 此情况严禁修改或删除共享 `active.json` 与覆层目录，仅对本次启动降级。
    IncompatibleShell(String),
    /// 覆层文件缺失、摘要不符、路径含符号链接或版本号损坏。
    Corrupted(String),
}

impl std::fmt::Display for VerifyOverlayError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::IncompatibleShell(msg) | Self::Corrupted(msg) => f.write_str(msg),
        }
    }
}

impl AppliedOverlayTx {
    pub fn candidate_dir(&self) -> &Path {
        &self.candidate_dir
    }

    pub fn commit(self) -> Result<(), OverlayCommitError> {
        let active_path = self.overlay_dir.join(OVERLAY_ACTIVE_FILE);
        let prev_ptr = read_active_pointer(&active_path).ok().flatten();
        let (prev_ver, prev_sha, prev_min) = match prev_ptr {
            Some(p)
                if valid_version(&p.active_version)
                    && compare_versions(&p.active_version, &self.target_version) != 0 =>
            {
                (
                    Some(normalize_version(&p.active_version)),
                    (!p.jar_sha256.trim().is_empty()).then_some(p.jar_sha256),
                    p.min_shell_version,
                )
            }
            _ => (None, None, None),
        };

        let next_pointer = OverlayActivePointer {
            schema_version: 1,
            active_version: self.target_version.clone(),
            jar_sha256: self.candidate_jar_sha256.clone(),
            min_shell_version: self.effective_min_shell_version.clone(),
            previous_version: prev_ver.clone(),
            previous_jar_sha256: prev_sha,
            previous_min_shell_version: prev_min,
            shell_version: self.shell_version.clone(),
            updated_at: now_epoch_string(),
        };

        let mut post_errors = Vec::new();
        // 阶段 1（激活前）：若写 active.json 报错，先回读确认 rename 是否实际已落地
        // （例如 rename 成功但父目录 sync_all 失败），严禁误删已激活目录留下悬空指针。
        if let Err(err) = write_json_durable(&active_path, &next_pointer) {
            let already_activated = read_active_pointer(&active_path)
                .ok()
                .flatten()
                .map(|p| {
                    p.schema_version == 1
                        && valid_version(&p.active_version)
                        && compare_versions(&p.active_version, &self.target_version) == 0
                        && sha256_eq(&p.jar_sha256, &self.candidate_jar_sha256)
                })
                .unwrap_or(false);
            if already_activated {
                post_errors.push(format!("激活指针已切换但目录落盘同步告警: {err}"));
            } else {
                // 候选目录正由当前 JVM 运行，此处绝不提前删除；先清票据防下次启动循环，
                // 交由调用方确认 JVM 停机后再调用 cleanup_after_commit_failure() 清理目录。
                let pending_err = remove_file_if_present(&pending_update_path(&self.data_dir)).err();
                write_last_outcome(
                    &self.data_dir,
                    "ERROR",
                    &self.from_version,
                    &self.target_version,
                    "写入覆层激活指针失败，已保留原版本。可在启动日志中查看原因。",
                );
                let detail = match pending_err {
                    Some(pe) => format!("{err}；且清理更新票据失败: {pe}"),
                    None => err,
                };
                return Err(OverlayCommitError::BeforeActivation {
                    message: detail,
                    tx: self,
                });
            }
        }

        // 阶段 2（激活后）：active.json 已指向新版，尽力完成收尾并如实上报错误（绝不回退重启健康新版）
        match self.build_installed_manifest() {
            Ok(installed) => {
                if let Err(e) = write_json_durable(
                    &self.data_dir.join(UPDATER_DIR).join(INSTALLED_FILE),
                    &installed,
                ) {
                    post_errors.push(format!("写入已装清单失败: {e}"));
                }
            }
            Err(e) => post_errors.push(format!("构造已装清单失败: {e}")),
        }

        // 清理已消费的暂存更新包与交接票据
        let staging = self.data_dir.join(UPDATER_DIR).join("staging");
        for file in &self.staged_files {
            if let Ok(rel) = sanitize_relative_path(file) {
                let path = self.data_dir.join(rel);
                if path.starts_with(&staging) && path != staging {
                    let _ = remove_file_if_present(&path);
                    if let Some(parent) = path.parent().filter(|p| *p != staging) {
                        let _ = fs::remove_dir(parent);
                    }
                }
            }
        }
        let pending_cleared = match remove_file_if_present(&pending_update_path(&self.data_dir)) {
            Ok(()) => true,
            Err(e) => {
                post_errors.push(format!("清理更新票据失败: {e}"));
                false
            }
        };

        // 裁剪旧版本目录：仅保留当前激活版 + 至多 1 份上一已验证版
        let _ = prune_overlay_versions(
            &self.overlay_dir,
            Some(&self.target_version),
            prev_ver.as_deref(),
        );

        let mut message = format!("已升级至 v{}。", self.target_version);
        if self.database_snapshot {
            message.push_str(" 数据库备份保存在数据目录的 backups 文件夹。");
        }
        write_last_outcome(
            &self.data_dir,
            "SUCCESS",
            &self.from_version,
            &self.target_version,
            &message,
        );
        if post_errors.is_empty() {
            Ok(())
        } else {
            Err(OverlayCommitError::AfterActivation {
                message: post_errors.join("；"),
                pending_cleared,
            })
        }
    }

    pub fn rollback(self) -> Result<(), String> {
        let active_path = self.overlay_dir.join(OVERLAY_ACTIVE_FILE);
        let active_ver = read_active_pointer(&active_path)
            .ok()
            .flatten()
            .map(|p| normalize_version(&p.active_version));
        let mut errors = Vec::new();
        // 仅删除未激活的候选目录，绝不误删已激活版本
        if active_ver.as_deref() != Some(self.target_version.as_str()) {
            if let Err(err) = remove_tree_if_present(&self.candidate_dir) {
                errors.push(format!("清理失败候选目录失败: {err}"));
            }
        }
        // 票据删除失败必须向上报错，防止下一次启动再次读取旧票据陷入无限循环
        if let Err(err) = remove_file_if_present(&pending_update_path(&self.data_dir)) {
            errors.push(format!("清理待应用更新票据失败: {err}"));
        }
        if !errors.is_empty() {
            write_last_outcome(
                &self.data_dir,
                "ERROR",
                &self.from_version,
                &self.target_version,
                "更新回滚清理未完成，请关闭占用文件的程序后重试。",
            );
            return Err(errors.join("；"));
        }
        let mut message = format!("更新未完成，已恢复至 v{}。", self.from_version);
        if self.database_snapshot {
            message.push_str(" 数据库备份保存在数据目录的 backups 文件夹。");
        }
        write_last_outcome(
            &self.data_dir,
            "ROLLED_BACK",
            &self.from_version,
            &self.target_version,
            &message,
        );
        Ok(())
    }

    /// 仅在调用方确认试运行 JVM 已停止后，回收未激活的候选版本目录（并复核票据已清除）。
    /// 若 `active.json` 已指向目标版本，绝不删除候选目录。
    pub fn cleanup_after_commit_failure(self) -> Result<(), String> {
        let active_path = self.overlay_dir.join(OVERLAY_ACTIVE_FILE);
        let active_ver = read_active_pointer(&active_path)
            .ok()
            .flatten()
            .map(|p| normalize_version(&p.active_version));
        let mut errors = Vec::new();
        if active_ver.as_deref() != Some(self.target_version.as_str()) {
            if let Err(err) = remove_tree_if_present(&self.candidate_dir) {
                errors.push(format!("清理未激活候选目录失败: {err}"));
            }
        }
        if let Err(err) = remove_file_if_present(&pending_update_path(&self.data_dir)) {
            errors.push(format!("清理待应用更新票据失败: {err}"));
        }
        if errors.is_empty() {
            Ok(())
        } else {
            Err(errors.join("；"))
        }
    }

    fn build_installed_manifest(&self) -> Result<InstalledManifest, String> {
        let path = self.data_dir.join(UPDATER_DIR).join(INSTALLED_FILE);
        assert_plain_path(&path)?;
        let mut components = fs::read(&path)
            .ok()
            .and_then(|b| serde_json::from_slice::<InstalledManifest>(&b).ok())
            .map(|m| m.components)
            .unwrap_or_default();
        for id in &self.applied_ids {
            let comp = &self.manifest.components[id];
            let modified = fs::metadata(self.candidate_dir.join(&comp.target))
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
            min_shell_version: self.effective_min_shell_version.clone(),
            updated_at: now_epoch_string(),
            components,
        })
    }
}

/// 启动期清理因断电/强杀或提交失败停机被拒后残留的 `.stage-*` 与未激活孤儿版本目录
/// （`active.json` 所引用的 `active_version` 与 `previous_version` 纹丝不动）。
pub fn cleanup_incomplete_overlay_staging(
    overlay_dir: &Path,
    data_dir: &Path,
    bundle_root: Option<&Path>,
) -> Result<usize, String> {
    if !present(overlay_dir)? {
        return Ok(0);
    }
    let (overlay, _data) = verified_overlay_roots(overlay_dir, data_dir, bundle_root, false)?;
    let versions_dir = overlay.join(OVERLAY_VERSIONS_DIR);
    if !present(&versions_dir)? {
        return Ok(0);
    }
    assert_plain_path(&versions_dir)?;
    if !versions_dir.is_dir() {
        return Ok(0);
    }
    let active_path = overlay.join(OVERLAY_ACTIVE_FILE);
    // 仅当 active.json 不存在或可正常解析时才顺带清理未被引用的孤儿版本目录；
    // 若 active.json 损坏则只清 `.stage-*`，其余交由冷启动校验逻辑处置。
    let (prune_orphans, keep_active, keep_prev) = match read_active_pointer(&active_path) {
        Ok(Some(ptr)) if ptr.schema_version == 1 && valid_version(&ptr.active_version) => (
            true,
            Some(normalize_version(&ptr.active_version)),
            ptr.previous_version
                .as_deref()
                .filter(|v| valid_version(v))
                .map(normalize_version),
        ),
        Ok(None) => (true, None, None),
        Ok(_) | Err(_) => (false, None, None),
    };
    let mut removed = 0usize;
    for entry in fs::read_dir(&versions_dir).map_err(|e| format!("扫描覆层暂存目录失败: {e}"))? {
        let entry = entry.map_err(|e| e.to_string())?;
        let name = entry.file_name().to_string_lossy().to_string();
        let is_stage = name.starts_with(STAGE_PREFIX);
        let is_orphan_version = prune_orphans
            && valid_version(&name)
            && keep_active.as_deref() != Some(name.as_str())
            && keep_prev.as_deref() != Some(name.as_str());
        if is_stage || is_orphan_version {
            let path = entry.path();
            if present(&path)? {
                remove_tree_if_present(&path)?;
                removed += 1;
            }
        }
    }
    Ok(removed)
}

/// 正常冷启动阶段校验并解析当前激活的版本化覆层：
/// - 若 `bundle_version >= active_version`：不立即删除旧覆层，返回 `stale_overlay_to_cleanup` 交由新 `.app` 健康通过后清理；
/// - 若 `active_version` 损坏（JAR 摘要不符 / 缺 `cli.js` / 壳版本不满足）：自动尝试降级 `previous_version`，否则安全回退 `.app` 基线。
pub fn resolve_verified_active_overlay(
    overlay_dir: &Path,
    data_dir: &Path,
    bundle_root: Option<&Path>,
    bundle_version: &str,
    shell_version: &str,
) -> OverlayColdBootResolution {
    if !matches!(present(overlay_dir), Ok(true)) {
        return OverlayColdBootResolution::UseBundleBaseline {
            stale_overlay_to_cleanup: None,
            note: None,
        };
    }
    let (overlay, data) = match verified_overlay_roots(overlay_dir, data_dir, bundle_root, false) {
        Ok(roots) => roots,
        Err(err) => {
            return OverlayColdBootResolution::UseBundleBaseline {
                stale_overlay_to_cleanup: None,
                note: Some(format!("包外覆层路径守卫未通过，已回退应用包内基线: {err}")),
            };
        }
    };
    let active_path = overlay.join(OVERLAY_ACTIVE_FILE);
    if !matches!(present(&active_path), Ok(true)) {
        return OverlayColdBootResolution::UseBundleBaseline {
            stale_overlay_to_cleanup: None,
            note: None,
        };
    }
    let pointer = match read_active_pointer(&active_path) {
        Ok(Some(ptr)) if ptr.schema_version == 1 && valid_version(&ptr.active_version) => ptr,
        Ok(_) | Err(_) => {
            let _ = remove_file_if_present(&active_path);
            let _ = remove_file_if_present(&data.join(UPDATER_DIR).join(INSTALLED_FILE));
            return OverlayColdBootResolution::UseBundleBaseline {
                stale_overlay_to_cleanup: None,
                note: Some("覆层激活指针损坏，已回退应用包内基线".into()),
            };
        }
    };

    let active_ver = normalize_version(&pointer.active_version);
    let norm_bundle = normalize_version(bundle_version);
    if compare_versions(&active_ver, &norm_bundle) <= 0 {
        return OverlayColdBootResolution::UseBundleBaseline {
            stale_overlay_to_cleanup: Some(norm_bundle),
            note: Some(format!(
                "检测到安装包基线 v{} >= 覆层 v{}，先使用新版安装包启动，健康通过后再清理旧覆层",
                bundle_version, active_ver
            )),
        };
    }

    match verify_version_dir(
        &overlay,
        &active_ver,
        &pointer.jar_sha256,
        pointer.min_shell_version.as_deref(),
        shell_version,
    ) {
        Ok(verified) => OverlayColdBootResolution::UseOverlay(verified),
        Err(VerifyOverlayError::IncompatibleShell(reason)) => {
            // 仅当前启动的桌面壳版本低于覆层要求（例如误打开下载目录里的旧版 .dmg）：
            // 严禁修改或删除共享的 active.json 与新版覆层目录，只对本次启动尝试兼容版本或回退包内基线。
            if let (Some(prev_raw), Some(prev_sha)) = (
                pointer.previous_version.as_deref(),
                pointer.previous_jar_sha256.as_deref(),
            ) {
                let prev_ver = normalize_version(prev_raw);
                if valid_version(&prev_ver)
                    && compare_versions(&prev_ver, &norm_bundle) > 0
                    && compare_versions(&prev_ver, &active_ver) != 0
                {
                    if let Ok(prev_verified) = verify_version_dir(
                        &overlay,
                        &prev_ver,
                        prev_sha,
                        pointer.previous_min_shell_version.as_deref(),
                        shell_version,
                    ) {
                        return OverlayColdBootResolution::UseOverlay(prev_verified);
                    }
                }
            }
            OverlayColdBootResolution::UseBundleBaseline {
                stale_overlay_to_cleanup: None,
                note: Some(format!(
                    "共享覆层 v{} 需要更高版本桌面壳（{}），本次启动回退应用包内基线并完整保留共享覆层",
                    active_ver, reason
                )),
            }
        }
        Err(VerifyOverlayError::Corrupted(active_err)) => {
            // 仅确认文件损坏时才隔离坏目录，并同步作废陈旧 installed-manifest.json 以便用户重新下载最新版
            let _ = remove_file_if_present(&data.join(UPDATER_DIR).join(INSTALLED_FILE));
            if let (Some(prev_raw), Some(prev_sha)) = (
                pointer.previous_version.as_deref(),
                pointer.previous_jar_sha256.as_deref(),
            ) {
                let prev_ver = normalize_version(prev_raw);
                if valid_version(&prev_ver)
                    && compare_versions(&prev_ver, &norm_bundle) > 0
                    && compare_versions(&prev_ver, &active_ver) != 0
                {
                    if let Ok(prev_verified) = verify_version_dir(
                        &overlay,
                        &prev_ver,
                        prev_sha,
                        pointer.previous_min_shell_version.as_deref(),
                        shell_version,
                    ) {
                        let demoted = OverlayActivePointer {
                            schema_version: 1,
                            active_version: prev_ver.clone(),
                            jar_sha256: prev_sha.to_string(),
                            min_shell_version: pointer.previous_min_shell_version.clone(),
                            previous_version: None,
                            previous_jar_sha256: None,
                            previous_min_shell_version: None,
                            shell_version: normalize_version(shell_version),
                            updated_at: now_epoch_string(),
                        };
                        let _ = write_json_durable(&active_path, &demoted);
                        let _ = remove_tree_if_present(
                            &overlay.join(OVERLAY_VERSIONS_DIR).join(&active_ver),
                        );
                        return OverlayColdBootResolution::UseOverlay(prev_verified);
                    }
                }
            }
            // 无法降级到上一覆层版时，隔离损坏指针与目录并安全退回 `.app` 基线
            let _ = remove_file_if_present(&active_path);
            let _ = remove_tree_if_present(&overlay.join(OVERLAY_VERSIONS_DIR).join(&active_ver));
            OverlayColdBootResolution::UseBundleBaseline {
                stale_overlay_to_cleanup: None,
                note: Some(format!(
                    "激活覆层 v{} 完整性校验失败（{}），已隔离损坏目录并回退应用包内基线",
                    active_ver, active_err
                )),
            }
        }
    }
}

/// 在 `APP_BUNDLE` 模式下应用待定热更新：
/// 将验签后的更新包释放到独立版本目录 `overlay/versions/<target>/`，不改动 `active.json` 与 `.app`。
pub fn apply_pending_overlay_update(
    overlay_dir: &Path,
    data_dir: &Path,
    bundle_resources: &Path,
    bundle_root: Option<&Path>,
    current_active_jar: &Path,
    current_shell_version: &str,
    public_key: &[u8; 32],
) -> Result<Option<AppliedOverlayTx>, String> {
    if !has_pending_update(data_dir) {
        return Ok(None);
    }
    let (overlay, data) = verified_overlay_roots(overlay_dir, data_dir, bundle_root, true)?;
    let path = pending_update_path(&data);
    assert_plain_path(&path)?;
    let raw = fs::read(&path).map_err(|e| format!("读取待应用更新票据失败: {e}"))?;
    let pending: PendingUpdateDescriptor = match serde_json::from_slice(&raw) {
        Ok(pending) => pending,
        Err(e) => {
            remove_file_if_present(&path)?;
            return Err(format!("解析待应用更新票据失败: {e}"));
        }
    };
    match apply_pending_overlay_inner(
        &overlay,
        &data,
        bundle_resources,
        current_active_jar,
        current_shell_version,
        public_key,
        &pending,
    ) {
        Ok(tx) => Ok(tx),
        Err(ApplyOverlayInnerError::DeferredIncompatibleShell(err)) => {
            // 仅当前启动的旧桌面壳不满足新票据要求：原样保留 pending-update.json 且不写 ERROR，
            // 避免用户误开旧 DMG 时删掉新版应用的预约更新。
            Err(err)
        }
        Err(ApplyOverlayInnerError::Failed(err)) => {
            if path.is_file() {
                let _ = remove_file_if_present(&path);
            }
            write_last_outcome(
                &data,
                "ERROR",
                &pending.from_version,
                &pending.target_version,
                "更新文件未能应用，已保留当前版本。可在启动日志中查看原因。",
            );
            Err(err)
        }
    }
}

fn apply_pending_overlay_inner(
    overlay: &Path,
    data: &Path,
    bundle_resources: &Path,
    current_active_jar: &Path,
    shell_version: &str,
    public_key: &[u8; 32],
    pending: &PendingUpdateDescriptor,
) -> Result<Option<AppliedOverlayTx>, ApplyOverlayInnerError> {
    if pending.schema_version != 1 || pending.components.is_empty() {
        return Err(ApplyOverlayInnerError::Failed("更新票据协议不受支持或没有待替换组件".into()));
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
        return Err(ApplyOverlayInnerError::Failed("已验签清单的协议或目标版本与票据不符".into()));
    }
    let effective_min_shell = manifest
        .effective_min_shell_version(true)
        .map(normalize_version);
    if let Some(min_shell) = effective_min_shell.as_deref() {
        if !valid_version(min_shell) {
            return Err(ApplyOverlayInnerError::Failed(format!(
                "已验签清单的最低壳版本格式无效: {min_shell}"
            )));
        }
        if compare_versions(shell_version, min_shell) < 0 {
            return Err(ApplyOverlayInnerError::DeferredIncompatibleShell(format!(
                "当前 macOS 桌面壳 v{shell_version} 低于待应用更新要求的最低版本 v{min_shell}，已保留待更新票据"
            )));
        }
    }

    assert_plain_path(current_active_jar)?;
    let disk_version = read_app_version(current_active_jar)?;
    if compare_versions(&target, &disk_version) <= 0 {
        remove_file_if_present(&pending_update_path(data))?;
        return Ok(None);
    }
    if !valid_version(&pending.from_version) {
        return Err(ApplyOverlayInnerError::Failed("更新票据的来源版本格式无效".into()));
    }
    let from_cmp = compare_versions(&disk_version, &pending.from_version);
    if from_cmp < 0 {
        // 已验签票据的来源版本高于当前运行副本（例如尚未产生 active.json 时误开了旧 DMG）：
        // 延迟应用并原样保留 pending-update.json，留给正确的新版应用副本消费。
        return Err(ApplyOverlayInnerError::DeferredIncompatibleShell(format!(
            "当前运行版本 v{disk_version} 低于待应用票据来源版本 v{}，已保留待更新票据",
            normalize_version(&pending.from_version)
        )));
    }
    if from_cmp > 0 {
        return Err(ApplyOverlayInnerError::Failed("当前安装基线已变更，请重新检查更新".into()));
    }

    let staging = data.join(UPDATER_DIR).join("staging");
    assert_plain_path(&staging)?;
    let staging = fs::canonicalize(&staging).map_err(|e| format!("找不到更新暂存目录: {e}"))?;
    if !staging.starts_with(data) {
        return Err("更新暂存目录越出数据目录".into());
    }

    let versions_dir = overlay.join(OVERLAY_VERSIONS_DIR);
    assert_plain_path(&versions_dir)?;
    fs::create_dir_all(&versions_dir).map_err(|e| format!("创建覆层版本目录失败: {e}"))?;

    let stage_dir = versions_dir.join(format!("{STAGE_PREFIX}{target}-{}", new_nonce()));
    assert_plain_path(&stage_dir)?;
    fs::create_dir(&stage_dir).map_err(|e| format!("创建覆层暂存目录失败: {e}"))?;

    let mut applied_ids = Vec::new();
    let mut staged_files = Vec::new();
    let mut database_snapshot = pending.db_backup_path.is_some();

    let prep_result: Result<String, String> = (|| {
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
            validate_overlay_component_whitelist(&sc.id, comp)?;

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
                    let target_rel = sanitize_relative_path(&comp.target)?;
                    let dest = stage_dir.join(&target_rel);
                    if let Some(parent) = dest.parent() {
                        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
                    }
                    prepare_verified_file(&staged, &dest, comp)?;
                    let header = read_file_header(&dest)?;
                    assert_overlay_non_jar_file_safe(&target_rel, &header)?;
                    strip_unix_exec_bit(&dest)?;
                }
                "zip-dir" => {
                    let target_rel = sanitize_relative_path(&comp.target)?;
                    let dest = stage_dir.join(&target_rel);
                    if let Some(parent) = dest.parent() {
                        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
                    }
                    let archive = stage_dir.join(format!(".verified-{idx}.zip"));
                    prepare_verified_file(&staged, &archive, comp)?;
                    extract_zip_for_overlay(&archive, &dest, None)?;
                    remove_file_if_present(&archive)?;
                    verify_bundle_dir_complete(&dest, &comp.target)?;
                }
                "zip-files" => {
                    let unpacked = stage_dir.join(format!(".unpack-{idx}"));
                    let archive = stage_dir.join(format!(".verified-{idx}.zip"));
                    prepare_verified_file(&staged, &archive, comp)?;
                    extract_zip_for_overlay(&archive, &unpacked, Some(&comp.allowed_entries))?;
                    remove_file_if_present(&archive)?;
                    for name in &comp.allowed_entries {
                        let dest = stage_dir.join(name);
                        rename_with_retry(&unpacked.join(name), &dest)
                            .map_err(|e| format!("整理覆层文件 {name} 失败: {e}"))?;
                    }
                    let _ = remove_tree_if_present(&unpacked);
                }
                "zip-bundle" => {
                    let unpacked = stage_dir.join(format!(".unpack-{idx}"));
                    let archive = stage_dir.join(format!(".verified-{idx}.zip"));
                    prepare_verified_file(&staged, &archive, comp)?;
                    extract_bundle_for_overlay(&archive, &unpacked, &comp.allowed_entries)?;
                    remove_file_if_present(&archive)?;
                    for entry_name in &comp.allowed_entries {
                        let src = unpacked.join(entry_name);
                        let is_dir = OVERLAY_ALLOWED_DIR_TARGETS.contains(&entry_name.as_str());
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
                        let dest = stage_dir.join(entry_name);
                        if let Some(parent) = dest.parent() {
                            fs::create_dir_all(parent).map_err(|e| e.to_string())?;
                        }
                        rename_with_retry(&src, &dest)
                            .map_err(|e| format!("整理覆层条目 {entry_name} 失败: {e}"))?;
                    }
                    let _ = remove_tree_if_present(&unpacked);
                }
                _ => return Err(format!("覆层模式不支持该组件类型: {}", comp.kind)),
            }

            applied_ids.push(sc.id.clone());
            staged_files.push(sc.staged_relative_path.clone());
        }

        // 若采用分组件更新仅下发了部分条目，从当前运行基线补齐完整版本目录
        let active_root = current_active_jar
            .parent()
            .and_then(Path::parent)
            .unwrap_or(bundle_resources);
        seed_missing_overlay_assets(&stage_dir, active_root, bundle_resources)?;

        // 严格核验候选题材完整性（JAR 版本号 + SHA-256 + 驱动入口 + 零符号链接）
        let candidate_jar = stage_dir.join("app").join("zeqi.jar");
        assert_plain_path(&candidate_jar)?;
        let candidate_ver = read_app_version(&candidate_jar)?;
        if compare_versions(&candidate_ver, &target) != 0 {
            return Err(format!(
                "候选用后端 JAR 版本（v{}）与清单目标版本（v{}）不一致",
                candidate_ver, target
            ));
        }
        verify_bundle_dir_complete(
            &stage_dir.join("runtime").join("patchright-driver"),
            "runtime/patchright-driver",
        )?;
        assert_plain_tree(&stage_dir)?;
        let candidate_jar_sha =
            sha256_file_hex(&candidate_jar).map_err(|e| format!("计算候选 JAR 摘要失败: {e}"))?;

        if pending.mode.as_deref() == Some("NEXT_BOOT") {
            database_snapshot |= snapshot_database_at_cutover(bundle_resources, data, pending, true)?;
        }

        Ok(candidate_jar_sha)
    })();

    let candidate_jar_sha256 = match prep_result {
        Ok(sha) => sha,
        Err(err) => {
            let _ = remove_tree_if_present(&stage_dir);
            return Err(ApplyOverlayInnerError::Failed(err));
        }
    };

    let candidate_dir = versions_dir.join(&target);
    assert_plain_path(&candidate_dir)?;
    if present(&candidate_dir)? {
        let active_ver = read_active_pointer(&overlay.join(OVERLAY_ACTIVE_FILE))
            .ok()
            .flatten()
            .map(|p| normalize_version(&p.active_version));
        if active_ver.as_deref() == Some(target.as_str()) {
            let _ = remove_tree_if_present(&stage_dir);
            return Err(ApplyOverlayInnerError::Failed(format!(
                "目标版本 v{target} 已处于激活状态，拒绝覆盖运行中版本"
            )));
        }
        if let Err(err) = remove_tree_if_present(&candidate_dir) {
            let _ = remove_tree_if_present(&stage_dir);
            return Err(ApplyOverlayInnerError::Failed(err));
        }
    }
    if let Err(err) = rename_with_retry(&stage_dir, &candidate_dir) {
        let _ = remove_tree_if_present(&stage_dir);
        return Err(ApplyOverlayInnerError::Failed(format!(
            "激活候选版本目录失败: {err}"
        )));
    }

    Ok(Some(AppliedOverlayTx {
        overlay_dir: overlay.to_path_buf(),
        data_dir: data.to_path_buf(),
        candidate_dir,
        candidate_jar_sha256,
        effective_min_shell_version: effective_min_shell,
        manifest,
        shell_version: normalize_version(shell_version),
        applied_ids,
        staged_files,
        database_snapshot,
        from_version: disk_version,
        target_version: target,
    }))
}

/// 仅在新版 `.dmg` 的 `.app` 启动并通过 `/api/health` 之后执行：
/// 安全清理版本号 `<= bundle_version` 的陈旧覆层、过期 `installed-manifest.json` 与过期 `pending-update.json`。
pub fn cleanup_stale_overlay_after_bundle_ready(
    overlay_dir: &Path,
    data_dir: &Path,
    bundle_root: Option<&Path>,
    bundle_version: &str,
) -> Result<bool, String> {
    let norm_bundle = normalize_version(bundle_version);
    if !valid_version(&norm_bundle) {
        return Ok(false);
    }
    let mut cleaned_any = false;
    if present(overlay_dir)? {
        let (overlay, data) = verified_overlay_roots(overlay_dir, data_dir, bundle_root, false)?;
        let active_path = overlay.join(OVERLAY_ACTIVE_FILE);
        if let Ok(Some(ptr)) = read_active_pointer(&active_path) {
            if valid_version(&ptr.active_version)
                && compare_versions(&ptr.active_version, &norm_bundle) > 0
            {
                // 防呆：如果当前激活覆层实际高于包内版本，绝不误删
                return Ok(false);
            }
            remove_file_if_present(&active_path)?;
            cleaned_any = true;
        }
        let versions_dir = overlay.join(OVERLAY_VERSIONS_DIR);
        if present(&versions_dir)? && versions_dir.is_dir() {
            assert_plain_path(&versions_dir)?;
            for entry in fs::read_dir(&versions_dir).map_err(|e| e.to_string())? {
                let entry = entry.map_err(|e| e.to_string())?;
                let name = entry.file_name().to_string_lossy().to_string();
                let should_remove = name.starts_with(STAGE_PREFIX)
                    || (valid_version(&name) && compare_versions(&name, &norm_bundle) <= 0);
                if should_remove {
                    remove_tree_if_present(&entry.path())?;
                    cleaned_any = true;
                }
            }
            let _ = fs::remove_dir(&versions_dir);
        }
        let _ = fs::remove_dir(&overlay);

        // 同步清理版本号 <= 新包内版本的陈旧 installed-manifest 与 pending-update
        let installed_path = data.join(UPDATER_DIR).join(INSTALLED_FILE);
        if present(&installed_path)? && installed_path.is_file() {
            if let Ok(raw) = fs::read(&installed_path) {
                if let Ok(installed) = serde_json::from_slice::<InstalledManifest>(&raw) {
                    if valid_version(&installed.version)
                        && compare_versions(&installed.version, &norm_bundle) <= 0
                    {
                        remove_file_if_present(&installed_path)?;
                        cleaned_any = true;
                    }
                }
            }
        }
        let pending_path = pending_update_path(&data);
        if present(&pending_path)? && pending_path.is_file() {
            if let Ok(raw) = fs::read(&pending_path) {
                if let Ok(pending) = serde_json::from_slice::<PendingUpdateDescriptor>(&raw) {
                    if valid_version(&pending.target_version)
                        && compare_versions(&pending.target_version, &norm_bundle) <= 0
                    {
                        remove_file_if_present(&pending_path)?;
                        cleaned_any = true;
                    }
                }
            }
        }
    }
    Ok(cleaned_any)
}

fn read_active_pointer(path: &Path) -> Result<Option<OverlayActivePointer>, String> {
    if !present(path)? {
        return Ok(None);
    }
    assert_plain_path(path)?;
    let raw = fs::read(path).map_err(|e| format!("读取覆层激活指针失败: {e}"))?;
    let parsed: OverlayActivePointer =
        serde_json::from_slice(&raw).map_err(|e| format!("解析覆层激活指针失败: {e}"))?;
    Ok(Some(parsed))
}

fn verify_version_dir(
    overlay: &Path,
    version: &str,
    expected_jar_sha: &str,
    min_shell_version: Option<&str>,
    current_shell_version: &str,
) -> Result<VerifiedOverlayVersion, VerifyOverlayError> {
    if !valid_version(version) {
        return Err(VerifyOverlayError::Corrupted("版本号格式非法".into()));
    }
    if let Some(min_shell) = min_shell_version
        .map(str::trim)
        .filter(|v| !v.is_empty())
    {
        if !valid_version(min_shell) {
            return Err(VerifyOverlayError::Corrupted("覆层最低壳版本号格式非法".into()));
        }
        if compare_versions(current_shell_version, min_shell) < 0 {
            return Err(VerifyOverlayError::IncompatibleShell(format!(
                "当前桌面壳 v{} 低于覆层要求的最低版本 v{}",
                current_shell_version, min_shell
            )));
        }
    }
    let version_dir = overlay.join(OVERLAY_VERSIONS_DIR).join(version);
    if !present(&version_dir).map_err(VerifyOverlayError::Corrupted)? || !version_dir.is_dir() {
        return Err(VerifyOverlayError::Corrupted(format!(
            "覆层版本目录不存在: v{version}"
        )));
    }
    assert_plain_tree(&version_dir).map_err(VerifyOverlayError::Corrupted)?;
    let jar_path = version_dir.join("app").join("zeqi.jar");
    if !jar_path.is_file() {
        return Err(VerifyOverlayError::Corrupted("覆层缺少 app/zeqi.jar".into()));
    }
    let actual_ver = read_app_version(&jar_path).map_err(VerifyOverlayError::Corrupted)?;
    if compare_versions(&actual_ver, version) != 0 {
        return Err(VerifyOverlayError::Corrupted(format!(
            "覆层 JAR 版本（v{}）与激活指针（v{}）不符",
            actual_ver, version
        )));
    }
    let actual_sha = sha256_file_hex(&jar_path)
        .map_err(|e| VerifyOverlayError::Corrupted(format!("校验 JAR 摘要失败: {e}")))?;
    if !sha256_eq(&actual_sha, expected_jar_sha) {
        return Err(VerifyOverlayError::Corrupted(
            "覆层 app/zeqi.jar SHA-256 完整性校验未通过".into(),
        ));
    }
    let driver_dir = version_dir.join("runtime").join("patchright-driver");
    verify_bundle_dir_complete(&driver_dir, "runtime/patchright-driver")
        .map_err(VerifyOverlayError::Corrupted)?;
    let tpl = version_dir.join("app").join("template").join("zeqi.db");
    Ok(VerifiedOverlayVersion {
        version: normalize_version(version),
        version_dir,
        jar_path,
        template_db: tpl.is_file().then_some(tpl),
        driver_dir,
    })
}

fn prune_overlay_versions(
    overlay: &Path,
    keep_active: Option<&str>,
    keep_previous: Option<&str>,
) -> Result<(), String> {
    let versions_dir = overlay.join(OVERLAY_VERSIONS_DIR);
    if !present(&versions_dir)? || !versions_dir.is_dir() {
        return Ok(());
    }
    assert_plain_path(&versions_dir)?;
    for entry in fs::read_dir(&versions_dir).map_err(|e| e.to_string())? {
        let entry = entry.map_err(|e| e.to_string())?;
        let name = entry.file_name().to_string_lossy().to_string();
        let keep = keep_active == Some(name.as_str()) || keep_previous == Some(name.as_str());
        if !keep {
            let _ = remove_tree_if_present(&entry.path());
        }
    }
    Ok(())
}

fn seed_missing_overlay_assets(
    stage_dir: &Path,
    active_root: &Path,
    bundle_resources: &Path,
) -> Result<(), String> {
    let seed_file = |rel: &str| -> Result<(), String> {
        let dest = stage_dir.join(rel);
        if dest.is_file() {
            return Ok(());
        }
        for base in [active_root, bundle_resources] {
            let src = base.join(rel);
            if src.is_file() {
                if let Some(parent) = dest.parent() {
                    fs::create_dir_all(parent).map_err(|e| e.to_string())?;
                }
                copy_synced(&src, &dest)?;
                strip_unix_exec_bit(&dest)?;
                return Ok(());
            }
        }
        Ok(())
    };
    for rel in [
        "app/template/zeqi.db",
        "LICENSE",
        "NOTICE",
        "THIRD_PARTY_NOTICES.md",
    ] {
        seed_file(rel)?;
    }
    let dest_driver = stage_dir.join("runtime").join("patchright-driver");
    if !dest_driver.join("package").join("cli.js").is_file() {
        for base in [active_root, bundle_resources] {
            let src_driver = base.join("runtime").join("patchright-driver");
            if src_driver.join("package").join("cli.js").is_file() {
                copy_dir_plain(&src_driver, &dest_driver)?;
                break;
            }
        }
    }
    Ok(())
}

fn copy_dir_plain(src: &Path, dest: &Path) -> Result<(), String> {
    assert_plain_tree(src)?;
    fs::create_dir_all(dest).map_err(|e| format!("创建目标目录失败: {e}"))?;
    let mut stack = vec![(src.to_path_buf(), dest.to_path_buf())];
    while let Some((from_dir, to_dir)) = stack.pop() {
        for entry in fs::read_dir(&from_dir).map_err(|e| e.to_string())? {
            let entry = entry.map_err(|e| e.to_string())?;
            let from_path = entry.path();
            let to_path = to_dir.join(entry.file_name());
            let meta = fs::symlink_metadata(&from_path).map_err(|e| e.to_string())?;
            if meta.is_dir() {
                fs::create_dir_all(&to_path).map_err(|e| e.to_string())?;
                stack.push((from_path, to_path));
            } else if meta.is_file() {
                copy_synced(&from_path, &to_path)?;
                strip_unix_exec_bit(&to_path)?;
            }
        }
    }
    Ok(())
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum OverlayTrialDecision {
    Commit,
    Rollback(String),
}

/// 生产启动循环与 macOS 集成冒烟共用的覆层试运行判定规则：
/// - 仅当健康检查返回就绪且版本号与目标候选版本一致时允许提交；
/// - 若进程提前退出、健康检查超时或返回版本不符，一律判定回滚。
pub fn decide_overlay_trial_outcome(
    target_version: &str,
    live_health_version: Option<&str>,
    early_exit: Option<&str>,
) -> OverlayTrialDecision {
    let expected = normalize_version(target_version);
    if let Some(live) = live_health_version {
        let actual = normalize_version(live);
        if actual == expected {
            return OverlayTrialDecision::Commit;
        }
        return OverlayTrialDecision::Rollback(format!(
            "健康检查返回版本 v{actual}，与预期 v{expected} 不符"
        ));
    }
    if let Some(status) = early_exit {
        return OverlayTrialDecision::Rollback(format!("新版本进程提前退出（{status}）"));
    }
    OverlayTrialDecision::Rollback("新版本启动健康检查超时".into())
}

/// 生产启动循环与 macOS 集成冒烟共用的「新版安装包健康通过后再清理旧覆层」门禁：
/// 仅当健康检查成功且返回的运行版本严格等于 `expected_bundle_version` 时，才调用清理。
pub fn finalize_stale_overlay_cleanup_on_health(
    overlay_dir: &Path,
    data_dir: &Path,
    bundle_root: Option<&Path>,
    expected_bundle_version: &str,
    live_health_version: Option<&str>,
) -> Result<bool, String> {
    let Some(live) = live_health_version else {
        return Ok(false);
    };
    let expected = normalize_version(expected_bundle_version);
    if normalize_version(live) != expected {
        return Ok(false);
    }
    cleanup_stale_overlay_after_bundle_ready(overlay_dir, data_dir, bundle_root, &expected)
}

fn read_file_header(path: &Path) -> Result<[u8; 8], String> {
    use std::io::Read;
    let mut file = fs::File::open(path).map_err(|e| e.to_string())?;
    let mut buf = [0u8; 8];
    let _ = file.read(&mut buf).map_err(|e| e.to_string())?;
    Ok(buf)
}
