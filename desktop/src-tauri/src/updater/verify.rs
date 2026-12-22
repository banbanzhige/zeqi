use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::Path;

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use ed25519_dalek::{Signature, VerifyingKey};
use sha2::{Digest, Sha256};

use super::fs_guard::{assert_plain_path, copy_synced};
use super::model::ManifestComponent;

const MAX_ZIP_EXTRACT_BYTES: u64 = 512 * 1024 * 1024;
pub(super) const ALLOWED_FILE_TARGETS: &[&str] = &["app/zeqi.jar", "app/template/zeqi.db"];
pub(super) const ALLOWED_DIR_TARGETS: &[&str] = &["runtime/patchright-driver", "runtime/jre", "runtime/node"];
pub(super) const OVERLAY_ALLOWED_DIR_TARGETS: &[&str] = &["runtime/patchright-driver"];
pub(super) const ALLOWED_LEGAL_ENTRIES: &[&str] = &["LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md"];

const FORBIDDEN_OVERLAY_NATIVE_EXTENSIONS: &[&str] = &[
    "dylib",
    "so",
    "dll",
    "exe",
    "node",
    "pdb",
    "framework",
    "app",
    "pkg",
    "dmg",
    "o",
    "a",
    "jnilib",
];

pub fn verify_ed25519(
    public_key: &[u8; 32],
    payload: &[u8],
    sig_base64: &str,
) -> Result<(), String> {
    let key = VerifyingKey::from_bytes(public_key)
        .map_err(|e| format!("初始化 Ed25519 公钥失败: {e}"))?;
    let sig_bytes = BASE64
        .decode(sig_base64.trim())
        .map_err(|e| format!("签名 Base64 解码失败: {e}"))?;
    let sig_arr: [u8; 64] = sig_bytes
        .try_into()
        .map_err(|_| "Ed25519 签名长度必须为 64 字节".to_string())?;
    key.verify_strict(payload, &Signature::from_bytes(&sig_arr))
        .map_err(|_| "更新清单 Ed25519 数字签名校验失败，已拒绝应用".to_string())
}

pub(super) fn validate_component_whitelist(id: &str, comp: &ManifestComponent) -> Result<(), String> {
    validate_component_whitelist_with_dirs(id, comp, ALLOWED_DIR_TARGETS)
}

pub(super) fn validate_overlay_component_whitelist(
    id: &str,
    comp: &ManifestComponent,
) -> Result<(), String> {
    validate_component_whitelist_with_dirs(id, comp, OVERLAY_ALLOWED_DIR_TARGETS)
}

fn validate_component_whitelist_with_dirs(
    id: &str,
    comp: &ManifestComponent,
    allowed_dirs: &[&str],
) -> Result<(), String> {
    let target = comp.target.trim().replace('\\', "/");
    let lower = target.to_ascii_lowercase();
    if target.contains("..")
        || target.starts_with('/')
        || target.contains(':')
        || lower == "data"
        || lower.starts_with("data/")
    {
        return Err(format!("拒绝非法目标路径 ({id}): {target}"));
    }
    match comp.kind.as_str() {
        "file" => {
            if !ALLOWED_FILE_TARGETS.contains(&target.as_str()) {
                return Err(format!("文件目标不在白名单内 ({id}): {target}"));
            }
        }
        "zip-dir" => {
            if !allowed_dirs.contains(&target.as_str()) {
                return Err(format!("目录目标不在白名单内 ({id}): {target}"));
            }
        }
        "zip-files" => {
            if target != "." {
                return Err(format!("zip-files 仅允许根目录白名单释放 ({id}): {target}"));
            }
            if comp.allowed_entries.is_empty() {
                return Err(format!("zip-files 缺少 allowedEntries ({id})"));
            }
            for entry in &comp.allowed_entries {
                if !ALLOWED_LEGAL_ENTRIES.contains(&entry.as_str()) {
                    return Err(format!("zip-files 条目不在白名单内: {entry}"));
                }
            }
        }
        "zip-bundle" => {
            if target != "." {
                return Err(format!("zip-bundle 仅允许根目录白名单释放 ({id}): {target}"));
            }
            if comp.allowed_entries.is_empty() {
                return Err(format!("zip-bundle 缺少 allowedEntries ({id})"));
            }
            let mut seen = std::collections::BTreeSet::new();
            for entry in &comp.allowed_entries {
                let s = entry.as_str();
                if !is_bundle_file_target(s) && !allowed_dirs.contains(&s) {
                    return Err(format!("zip-bundle 条目不在白名单内: {entry}"));
                }
                if !seen.insert(s.to_ascii_lowercase()) {
                    return Err(format!("zip-bundle 存在重复目标: {entry}"));
                }
            }
        }
        other => return Err(format!("不支持自动替换的组件类型 ({id}): {other}")),
    }
    Ok(())
}

fn is_bundle_file_target(entry: &str) -> bool {
    ALLOWED_FILE_TARGETS.contains(&entry) || ALLOWED_LEGAL_ENTRIES.contains(&entry)
}

pub(super) fn verify_bundle_dir_complete(dir: &Path, target: &str) -> Result<(), String> {
    if !dir.is_dir() {
        return Err(format!("更新包缺少目标目录: {target}"));
    }
    let marker = match target {
        "runtime/patchright-driver" => "package/cli.js",
        "runtime/jre" => "bin/java.exe",
        "runtime/node" => "node.exe",
        _ => return Err(format!("未知运行时目录目标: {target}")),
    };
    let marker_path = dir.join(marker);
    let meta = fs::metadata(&marker_path)
        .map_err(|_| format!("更新包目录 {target} 缺少关键文件 {marker}"))?;
    if !meta.is_file() || meta.len() == 0 {
        return Err(format!("更新包目录 {target} 关键文件 {marker} 无效"));
    }
    Ok(())
}

enum ZipEntryPolicy<'a> {
    Any,
    FlatFiles(&'a [String]),
    Bundle(&'a [String]),
}

pub(super) fn extract_zip_safely(
    zip_path: &Path,
    dest_dir: &Path,
    allowed_flat_entries: Option<&[String]>,
) -> Result<(), String> {
    let policy = match allowed_flat_entries {
        Some(allowed) => ZipEntryPolicy::FlatFiles(allowed),
        None => ZipEntryPolicy::Any,
    };
    extract_zip_with_policy(zip_path, dest_dir, policy, false)
}

pub(super) fn extract_zip_for_overlay(
    zip_path: &Path,
    dest_dir: &Path,
    allowed_flat_entries: Option<&[String]>,
) -> Result<(), String> {
    let policy = match allowed_flat_entries {
        Some(allowed) => ZipEntryPolicy::FlatFiles(allowed),
        None => ZipEntryPolicy::Any,
    };
    extract_zip_with_policy(zip_path, dest_dir, policy, true)
}

pub(super) fn extract_bundle_safely(
    zip_path: &Path,
    dest_dir: &Path,
    allowed_entries: &[String],
) -> Result<(), String> {
    extract_zip_with_policy(zip_path, dest_dir, ZipEntryPolicy::Bundle(allowed_entries), false)
}

pub(super) fn extract_bundle_for_overlay(
    zip_path: &Path,
    dest_dir: &Path,
    allowed_entries: &[String],
) -> Result<(), String> {
    extract_zip_with_policy(zip_path, dest_dir, ZipEntryPolicy::Bundle(allowed_entries), true)
}

fn has_forbidden_native_extension(rel_path: &Path) -> bool {
    rel_path
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| e.to_ascii_lowercase())
        .is_some_and(|ext| FORBIDDEN_OVERLAY_NATIVE_EXTENSIONS.contains(&ext.as_str()))
}

/// 拦截原生可执行文件与动态库魔数（Mach-O 32/64、Mach-O Universal Fat、ELF、PE/MZ）。
/// 显式保留 Patchright 驱动内合法的 `.sh` / `.ps1` / `.wasm` 与纯文本 `xdg-open` 脚本。
fn is_native_binary_magic(header: &[u8]) -> bool {
    if header.len() >= 2 && header[0] == 0x4D && header[1] == 0x5A {
        // PE / MZ（Windows .exe / .dll）
        return true;
    }
    if header.len() < 4 {
        return false;
    }
    let magic = &header[..4];
    if matches!(
        magic,
        [0x7F, b'E', b'L', b'F'] // ELF
            | [0xFE, 0xED, 0xFA, 0xCE] // Mach-O 32 BE
            | [0xFE, 0xED, 0xFA, 0xCF] // Mach-O 64 BE
            | [0xCE, 0xFA, 0xED, 0xFE] // Mach-O 32 LE
            | [0xCF, 0xFA, 0xED, 0xFE] // Mach-O 64 LE
            | [0xBE, 0xBA, 0xFE, 0xCA] // Mach-O Fat LE
    ) {
        return true;
    }
    // Mach-O Universal Fat (BE) 与 Java .class 共享 0xCAFEBABE；
    // Fat binary 后 4 字节是大端架构数 nfat_arch（1..=20），而 Java classfile major >= 45。
    if magic == [0xCA, 0xFE, 0xBA, 0xBE] && header.len() >= 8 {
        let nfat_arch = u32::from_be_bytes([header[4], header[5], header[6], header[7]]);
        if (1..=20).contains(&nfat_arch) {
            return true;
        }
    }
    false
}

pub(super) fn assert_overlay_non_jar_file_safe(rel_path: &Path, header: &[u8]) -> Result<(), String> {
    let norm = rel_path.to_string_lossy().replace('\\', "/");
    if has_forbidden_native_extension(rel_path) {
        return Err(format!("覆层更新拒绝原生二进制或可执行安装包文件: {norm}"));
    }
    if !norm.eq_ignore_ascii_case("app/zeqi.jar") && is_native_binary_magic(header) {
        return Err(format!("覆层更新检测到未允许的原生可执行二进制头: {norm}"));
    }
    Ok(())
}

#[cfg(unix)]
pub(super) fn strip_unix_exec_bit(path: &Path) -> Result<(), String> {
    use std::os::unix::fs::PermissionsExt;
    fs::set_permissions(path, fs::Permissions::from_mode(0o644))
        .map_err(|e| format!("收紧覆层文件权限失败: {e}"))
}

#[cfg(not(unix))]
pub(super) fn strip_unix_exec_bit(_path: &Path) -> Result<(), String> {
    Ok(())
}

fn is_allowed_bundle_dir(norm: &str, allowed: &[String]) -> bool {
    allowed.iter().any(|entry| {
        let e = entry.as_str();
        if ALLOWED_DIR_TARGETS.contains(&e) {
            norm == e || norm.starts_with(&format!("{e}/")) || e.starts_with(&format!("{norm}/"))
        } else {
            e.starts_with(&format!("{norm}/"))
        }
    })
}

fn is_allowed_bundle_file(norm: &str, allowed: &[String]) -> bool {
    allowed.iter().any(|entry| {
        let e = entry.as_str();
        if ALLOWED_DIR_TARGETS.contains(&e) {
            norm.starts_with(&format!("{e}/"))
        } else {
            norm == e
        }
    })
}

fn extract_zip_with_policy(
    zip_path: &Path,
    dest_dir: &Path,
    policy: ZipEntryPolicy<'_>,
    reject_native_binaries: bool,
) -> Result<(), String> {
    assert_plain_path(dest_dir)?;
    fs::create_dir(dest_dir).map_err(|e| format!("创建临时解压目录失败: {e}"))?;

    let file = File::open(zip_path).map_err(|e| format!("打开更新压缩包失败: {e}"))?;
    let mut archive =
        zip::ZipArchive::new(file).map_err(|e| format!("解析 ZIP 更新包失败: {e}"))?;
    let mut total_written: u64 = 0;

    for i in 0..archive.len() {
        let mut entry = archive
            .by_index(i)
            .map_err(|e| format!("读取 ZIP 条目失败: {e}"))?;
        if entry.is_symlink() {
            return Err("拒绝包含符号链接的更新压缩包".into());
        }
        let Some(rel_path) = entry.enclosed_name().map(|p| p.to_path_buf()) else {
            return Err(format!("检测到非法 ZIP 路径（Zip-Slip）: {}", entry.name()));
        };

        match policy {
            ZipEntryPolicy::Any => {}
            ZipEntryPolicy::FlatFiles(allowed) => {
                if entry.is_dir() {
                    continue;
                }
                let flat_name = rel_path.to_string_lossy().replace('\\', "/");
                if !allowed.iter().any(|a| a == &flat_name) {
                    return Err(format!("压缩包包含白名单外条目: {flat_name}"));
                }
            }
            ZipEntryPolicy::Bundle(allowed) => {
                let norm = rel_path.to_string_lossy().replace('\\', "/");
                let norm = norm.trim_end_matches('/');
                if norm.is_empty() {
                    if entry.is_dir() {
                        continue;
                    }
                    return Err("压缩包包含空路径条目".into());
                }
                if entry.is_dir() {
                    if !is_allowed_bundle_dir(norm, allowed) {
                        return Err(format!("压缩包包含白名单外目录: {norm}"));
                    }
                } else if !is_allowed_bundle_file(norm, allowed) {
                    return Err(format!("压缩包包含白名单外条目: {norm}"));
                }
            }
        }

        let out_path = dest_dir.join(&rel_path);
        if entry.is_dir() {
            fs::create_dir_all(&out_path).map_err(|e| format!("创建解压子目录失败: {e}"))?;
            continue;
        }
        if reject_native_binaries && has_forbidden_native_extension(&rel_path) {
            return Err(format!(
                "覆层更新拒绝原生二进制或可执行安装包文件: {}",
                rel_path.to_string_lossy().replace('\\', "/")
            ));
        }
        if let Some(parent) = out_path.parent() {
            fs::create_dir_all(parent).map_err(|e| format!("创建解压父目录失败: {e}"))?;
        }
        let mut out_file =
            File::create_new(&out_path).map_err(|e| format!("写入解压文件失败: {e}"))?;
        let mut buf = [0u8; 32768];
        let mut header = [0u8; 8];
        let mut header_len = 0usize;
        loop {
            let n = entry
                .read(&mut buf)
                .map_err(|e| format!("读取压缩条目内容失败: {e}"))?;
            if n == 0 {
                break;
            }
            if reject_native_binaries && header_len < header.len() {
                let take = (header.len() - header_len).min(n);
                header[header_len..header_len + take].copy_from_slice(&buf[..take]);
                header_len += take;
            }
            total_written = total_written.saturating_add(n as u64);
            if total_written > MAX_ZIP_EXTRACT_BYTES {
                return Err("更新压缩包解压体积超过安全上限".into());
            }
            out_file
                .write_all(&buf[..n])
                .map_err(|e| format!("写出解压文件失败: {e}"))?;
        }
        if reject_native_binaries {
            assert_overlay_non_jar_file_safe(&rel_path, &header[..header_len])?;
        }
        out_file
            .sync_all()
            .map_err(|e| format!("保存解压文件失败: {e}"))?;
        drop(out_file);
        if reject_native_binaries {
            strip_unix_exec_bit(&out_path)?;
        }
    }

    Ok(())
}

pub fn sha256_file_hex(path: &Path) -> io::Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

pub(super) fn sha256_eq(a: &str, b: &str) -> bool {
    a.len() == 64 && b.len() == 64 && a.eq_ignore_ascii_case(b)
}

pub(super) fn prepare_verified_file(
    from: &Path,
    to: &Path,
    component: &ManifestComponent,
) -> Result<(), String> {
    copy_synced(from, to)?;
    let size = fs::metadata(to).map_err(|e| e.to_string())?.len();
    let hash = sha256_file_hex(to).map_err(|e| e.to_string())?;
    if size != component.size || !sha256_eq(&hash, &component.sha256) {
        return Err(format!("组件 {} 复制后校验失败", component.target));
    }
    Ok(())
}
