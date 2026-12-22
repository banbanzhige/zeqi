use std::fs;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use super::fs_guard::{
    assert_plain_path, copy_synced, is_link_or_reparse, new_nonce, present, remove_file_if_present,
    remove_tree_if_present, rename_with_retry, sanitize_relative_path,
};
use super::model::PendingUpdateDescriptor;
use super::version::normalize_version;
use super::sha256_file_hex;

pub(super) fn snapshot_database_at_cutover(
    work: &Path,
    data: &Path,
    pending: &PendingUpdateDescriptor,
    ignore_env_override: bool,
) -> Result<bool, String> {
    let source = if ignore_env_override {
        data.join("db").join("zeqi.db")
    } else {
        configured_database_path(work)?.unwrap_or_else(|| data.join("db").join("zeqi.db"))
    };
    assert_plain_path(&source)?;
    if let Some(raw) = pending.database_path.as_deref() {
        let path = Path::new(raw);
        let expected = if path.is_absolute() {
            path.to_path_buf()
        } else {
            data.join(sanitize_relative_path(raw)?)
        };
        assert_plain_path(&expected)?;
        if fs::canonicalize(&expected).map_err(|e| e.to_string())?
            != fs::canonicalize(&source).map_err(|e| e.to_string())?
        {
            return Err("当前数据库路径与预约更新时不一致，请重新检查或选择立即更新".into());
        }
    }
    if !present(&source)? {
        return if pending.database_path.is_none() && pending.db_backup_path.is_none() {
            Ok(false)
        } else {
            Err("实际切换前找不到待备份的数据库".into())
        };
    }
    if !source.is_file() {
        return Err("待备份的数据库不是普通文件".into());
    }
    let file_name = source
        .file_name()
        .ok_or("缺少数据库文件名")?
        .to_string_lossy();
    // WAL 与回滚日志包含数据库内容，SQLite 共享内存索引可从 WAL 重建。
    let files = [
        (source.clone(), "zeqi.db"),
        (
            source.with_file_name(format!("{file_name}-wal")),
            "zeqi.db-wal",
        ),
        (
            source.with_file_name(format!("{file_name}-journal")),
            "zeqi.db-journal",
        ),
    ];
    let fingerprint = |path: &Path| -> Result<Option<String>, String> {
        assert_plain_path(path)?;
        if !present(path)? {
            return Ok(None);
        }
        if !path.is_file() {
            return Err("数据库日志不是普通文件".into());
        }
        Ok(Some(sha256_file_hex(path).map_err(|e| e.to_string())?))
    };
    let before = files
        .iter()
        .map(|(path, _)| fingerprint(path))
        .collect::<Result<Vec<_>, _>>()?;
    let backups = data.join("backups");
    assert_plain_path(&backups)?;
    fs::create_dir_all(&backups).map_err(|e| e.to_string())?;
    let nonce = new_nonce();
    let temp = backups.join(format!(".cutover-{nonce}.tmp"));
    let dest = backups.join(format!(
        "zeqi-pre-v{}-{nonce}-cutover",
        normalize_version(&pending.from_version)
    ));
    assert_plain_path(&dest)?;
    fs::create_dir(&temp).map_err(|e| e.to_string())?;
    let result = (|| {
        for ((path, name), expected) in files.iter().zip(&before) {
            let Some(expected) = expected else { continue };
            let output = temp.join(name);
            copy_synced(path, &output)?;
            if sha256_file_hex(&output).map_err(|e| e.to_string())? != *expected {
                return Err("复制期间数据库发生变化，暂缓更新".into());
            }
        }
        let after = files
            .iter()
            .map(|(path, _)| fingerprint(path))
            .collect::<Result<Vec<_>, _>>()?;
        if after != before {
            return Err("备份期间数据库仍有写入，暂缓更新".into());
        }
        rename_with_retry(&temp, &dest).map_err(|e| e.to_string())?;
        Ok(true)
    })();
    if result.is_err() {
        let _ = remove_tree_if_present(&temp);
    } else {
        let _ = prune_database_backups(&backups);
    }
    result
}

fn configured_database_path(work: &Path) -> Result<Option<PathBuf>, String> {
    let Some(value) = ["SPRING_DATASOURCE_URL", "ZEQI_DB_URL"]
        .iter()
        .find_map(|name| std::env::var(name).ok().filter(|v| !v.trim().is_empty()))
    else {
        return Ok(None);
    };
    let raw = value
        .trim()
        .strip_prefix("jdbc:sqlite:")
        .ok_or("数据源不是可备份的 SQLite 文件")?;
    let file = raw.split('?').next().unwrap_or_default();
    if file.starts_with("file:/") {
        return tauri::Url::parse(file)
            .ok()
            .and_then(|uri| uri.to_file_path().ok())
            .map(Some)
            .ok_or_else(|| "无法识别 SQLite 数据库地址".into());
    }
    let path = Path::new(file.strip_prefix("file:").unwrap_or(file));
    if path.as_os_str().is_empty() || path == Path::new(":memory:") {
        return Err("数据源缺少可备份的 SQLite 数据库文件".into());
    }
    Ok(Some(work.join(path)))
}

fn prune_database_backups(dir: &Path) -> Result<(), String> {
    assert_plain_path(dir)?;
    let mut entries = Vec::new();
    for item in fs::read_dir(dir).map_err(|e| e.to_string())? {
        let item = item.map_err(|e| e.to_string())?;
        let path = item.path();
        let name = item.file_name();
        let name = name.to_string_lossy();
        let meta = fs::symlink_metadata(&path).map_err(|e| e.to_string())?;
        if !is_link_or_reparse(&path, &meta) && name.starts_with("zeqi-pre-v") {
            if (meta.is_file() && name.ends_with(".db"))
                || (meta.is_dir() && name.ends_with("-cutover") && owns_database_snapshot(&path))
            {
                entries.push((meta.modified().unwrap_or(UNIX_EPOCH), path));
            }
        }
    }
    entries.sort_by(|a, b| b.cmp(a));
    for (_, path) in entries.into_iter().skip(5) {
        if path.is_dir() {
            remove_tree_if_present(&path)?;
        } else {
            remove_file_if_present(&path)?;
        }
    }
    Ok(())
}

fn owns_database_snapshot(path: &Path) -> bool {
    path.join("zeqi.db").is_file()
        && fs::read_dir(path).is_ok_and(|mut items| {
            items.all(|item| {
                item.is_ok_and(|item| {
                    item.file_type().is_ok_and(|kind| kind.is_file())
                        && matches!(
                            item.file_name().to_str(),
                            Some("zeqi.db" | "zeqi.db-wal" | "zeqi.db-shm" | "zeqi.db-journal")
                        )
                })
            })
        })
}
