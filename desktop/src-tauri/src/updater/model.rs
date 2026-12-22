use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingUpdateDescriptor {
    pub schema_version: u32,
    pub from_version: String,
    pub target_version: String,
    pub created_at: Option<String>,
    pub mode: Option<String>,
    pub manifest_base64: String,
    pub signature_base64: String,
    pub db_backup_path: Option<String>,
    pub database_path: Option<String>,
    #[serde(default)]
    pub components: Vec<StagedComponent>,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StagedComponent {
    pub id: String,
    pub kind: String,
    pub target: String,
    pub staged_relative_path: String,
    #[serde(default)]
    pub allowed_entries: Vec<String>,
    pub sha256: String,
    pub size: u64,
    pub version: Option<String>,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ManifestPayload {
    pub schema_version: u32,
    pub version: String,
    pub min_shell_version: Option<String>,
    #[serde(default)]
    pub min_mac_shell_version: Option<String>,
    #[serde(default)]
    pub components: BTreeMap<String, ManifestComponent>,
}

impl ManifestPayload {
    /// macOS 包外覆层优先使用 `minMacShellVersion`，未声明时平滑回退 `minShellVersion`。
    pub fn effective_min_shell_version(&self, is_overlay: bool) -> Option<&str> {
        if is_overlay {
            if let Some(mac_min) = self
                .min_mac_shell_version
                .as_deref()
                .map(str::trim)
                .filter(|v| !v.is_empty())
            {
                return Some(mac_min);
            }
        }
        self.min_shell_version
            .as_deref()
            .map(str::trim)
            .filter(|v| !v.is_empty())
    }
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ManifestComponent {
    pub version: Option<String>,
    pub kind: String,
    pub target: String,
    pub asset: Option<String>,
    #[serde(default)]
    pub allowed_entries: Vec<String>,
    pub size: u64,
    pub sha256: String,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct InstalledManifest {
    pub schema_version: u32,
    pub version: String,
    pub shell_version: String,
    #[serde(default)]
    pub min_shell_version: Option<String>,
    pub updated_at: String,
    #[serde(default)]
    pub components: BTreeMap<String, InstalledComponent>,
}

/// macOS 版本化覆层原子切换指针（`~/Library/Application Support/ZeQi/overlay/active.json`）。
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OverlayActivePointer {
    pub schema_version: u32,
    pub active_version: String,
    #[serde(default)]
    pub jar_sha256: String,
    #[serde(default)]
    pub min_shell_version: Option<String>,
    #[serde(default)]
    pub previous_version: Option<String>,
    #[serde(default)]
    pub previous_jar_sha256: Option<String>,
    #[serde(default)]
    pub previous_min_shell_version: Option<String>,
    pub shell_version: String,
    pub updated_at: String,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct InstalledComponent {
    pub version: Option<String>,
    pub sha256: String,
    pub size: u64,
    pub last_modified_millis: u64,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LastUpdateOutcome {
    pub status: String,
    pub from_version: String,
    pub target_version: String,
    pub message: String,
    pub timestamp: String,
}
