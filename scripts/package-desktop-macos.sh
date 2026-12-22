#!/usr/bin/env bash
#
# 择栖 ZeQi macOS 打包脚本（对应 scripts/package-desktop.ps1 的 macOS 版）
#
# 产出：
#   build/macos-dist/ZeQi.app
#   build/macos-dist/ZeQi-v<版本>-mac-<arch>.dmg
#
# 用法：
#   ./scripts/package-desktop-macos.sh
#   ZEQI_JDK_HOME=/path/to/jdk-21 ./scripts/package-desktop-macos.sh
#   ZEQI_TEMPLATE_DB=/path/to/zeqi.db.template ./scripts/package-desktop-macos.sh
#
# 环境变量（可选）：
#   ZEQI_JDK_HOME                 指定包含 jlink 的 JDK 21 目录
#   ZEQI_TEMPLATE_DB              指定已脱敏的纯净模板库（优先于本地 db/zeqi.db 与远程下载）
#   ZEQI_TEMPLATE_RELEASE_VERSION 无本地 db/zeqi.db 时，仅用于提取脱敏模板库的已签发版本号（默认与包版本一致）
#   ZEQI_NODE_VERSION             固定下载的 Node.js 版本（默认 22.24.0）
#   ZEQI_NODE_BIN                 显式指定宿主机 node 二进制（仍校验架构）
#   ZEQI_SKIP_SHELL_BUILD=1       显式跳过 cargo build --release（默认始终执行增量编译防复用到旧壳）
#
# 说明：
#   - 严格限定使用同版本后端产物（build/libs/zeqi-<版本>.jar），不兜底选取其他版本 JAR；
#   - 远程下载的官方更新资产强制校验 Ed25519 签名（scripts/SignUpdateManifest.java）、文件大小与 SHA-256（fail-closed）；
#   - 先在临时 stage 目录完成组装、ad-hoc 签名、codesign --verify 与 .dmg 生成，全部通过后再替换 build/macos-dist/ 产物；
#   - 不内置浏览器：默认使用宿主机 Google Chrome / Microsoft Edge；
#   - 自更新采用包外版本化覆层（~/Library/Application Support/ZeQi/overlay/），严禁向 .app 包内写入任何文件。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$REPO_ROOT"

APP_NAME="ZeQi"
DIST_DIR="$REPO_ROOT/build/macos-dist"
WORK_DIR="$REPO_ROOT/build/macos-work"
APP_BUNDLE="$DIST_DIR/$APP_NAME.app"
UPDATE_PUBLIC_KEY="94b5b312f441ff6cb719f09f798e38d416987d7d10690f15aae14a391156d56a"
RELEASE_REPO="banbanzhige/zeqi"

ARCH="$(uname -m)"
case "$ARCH" in
  arm64)  NODE_ARCH="arm64"; DMG_ARCH="arm64" ;;
  x86_64) NODE_ARCH="x64";   DMG_ARCH="x64"   ;;
  *) echo "不支持的架构: $ARCH" >&2; exit 1 ;;
esac

VERSION="${1:-$(grep -oE '^[[:space:]]*version[[:space:]]*=[[:space:]]*"[^"]+"' build.gradle.kts | head -n 1 | sed -E 's/.*"([^"]+)".*/\1/')}"
[ -n "$VERSION" ] || { echo "无法从 build.gradle.kts 解析版本号" >&2; exit 1; }

validate_semver() {
  local label="$1"
  local val="$2"
  case "$val" in
    ""|*..*|*/*|*\\*)
      echo "${label} 格式非法（禁止空值、路径分隔符与回退段）: ${val}" >&2
      exit 1
      ;;
  esac
  if ! printf '%s\n' "$val" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$'; then
    echo "${label} 格式非法（仅允许标准语义化版本号）: ${val}" >&2
    exit 1
  fi
}

validate_semver "构建版本号" "$VERSION"

assert_no_symlink_under_repo() {
  local target="$1"
  local cur="$target"
  while [ -n "$cur" ] && [ "$cur" != "/" ] && [ "$cur" != "." ]; do
    if [ -L "$cur" ]; then
      echo "路径包含符号链接，已中止打包: $cur" >&2
      exit 1
    fi
    if [ "$cur" = "$REPO_ROOT" ]; then
      break
    fi
    cur="$(dirname "$cur")"
  done
}

download_atomic() {
  local url="$1"
  local dest="$2"
  local max_time="${3:-180}"
  local tmp="${dest}.tmp.$$"
  rm -f "$tmp"
  if ! curl -fsSL --max-time "$max_time" -o "$tmp" "$url"; then
    rm -f "$tmp"
    return 1
  fi
  [ -s "$tmp" ] || { rm -f "$tmp"; return 1; }
  mv -f "$tmp" "$dest"
}

assert_no_symlink_under_repo "$DIST_DIR"
assert_no_symlink_under_repo "$WORK_DIR"
mkdir -p "$DIST_DIR" "$WORK_DIR"

STAGE_DIR="$(mktemp -d "$WORK_DIR/stage.XXXXXX")"
cleanup() {
  local rc=$?
  rm -rf "${STAGE_DIR:-}"
  exit "$rc"
}
trap cleanup EXIT

echo "== 择栖 ZeQi macOS 打包 v$VERSION ($ARCH) =="

# ---------------------------------------------------------------- 1. JDK 21
jdk_major_version() {
  local home="$1"
  [ -f "$home/release" ] || return 1
  grep -E '^JAVA_VERSION=' "$home/release" | head -n 1 | sed -E 's/^JAVA_VERSION="([0-9]+).*/\1/'
}

find_jdk() {
  local cand="" major=""
  for cand in "${ZEQI_JDK_HOME:-}" "${JAVA_HOME:-}" \
    "$REPO_ROOT"/../.tools/jdk21/* \
    "$REPO_ROOT"/../.tools/jdk21/*/Contents/Home \
    "$HOME"/.gradle/jdks/* \
    "$HOME"/.gradle/jdks/*/Contents/Home \
    /Library/Java/JavaVirtualMachines/*/Contents/Home \
    "$HOME"/Library/Java/JavaVirtualMachines/*/Contents/Home \
    /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
    /usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; do
    [ -x "$cand/bin/jlink" ] && [ -x "$cand/bin/java" ] || continue
    major="$(jdk_major_version "$cand" || true)"
    if [ "$major" = "21" ]; then
      printf '%s\n' "$cand"
      return 0
    fi
  done
  if [ -x /usr/libexec/java_home ]; then
    cand="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
    if [ -n "$cand" ] && [ -x "$cand/bin/jlink" ] && [ -x "$cand/bin/java" ]; then
      printf '%s\n' "$cand"
      return 0
    fi
  fi
  return 1
}

JDK_HOME="$(find_jdk || true)"
[ -n "$JDK_HOME" ] || { echo "未找到包含 jlink 的 JDK 21（已检查环境变量、../.tools/jdk21、~/.gradle/jdks、系统虚拟机目录与 Homebrew）" >&2; exit 1; }
echo "-- JDK: $JDK_HOME"

# -------------------------------------- 工具：强制验签下载官方更新包（fail-closed）
fetch_verified_update_bundle() {
  local rel_ver="$1"
  local out_dir="$2"
  validate_semver "官方更新包版本号" "$rel_ver"
  local cache_dir="$WORK_DIR/verified-v$rel_ver"
  mkdir -p "$cache_dir"

  local manifest="$cache_dir/update-manifest.json"
  local manifest_sig="$cache_dir/update-manifest.json.sig"
  local zip_path="$cache_dir/zeqi-update-v$rel_ver.zip"
  local base_url="https://github.com/$RELEASE_REPO/releases/download/v$rel_ver"

  echo "-- 拉取并验证官方更新清单 v${rel_ver}（强制 Ed25519 验签）"
  download_atomic "$base_url/update-manifest.json" "$manifest" 30 \
    || { echo "无法下载官方清单 $base_url/update-manifest.json，已中止打包（禁止跳过校验）" >&2; exit 1; }
  download_atomic "$base_url/update-manifest.json.sig" "$manifest_sig" 30 \
    || { echo "无法下载官方签名 $base_url/update-manifest.json.sig，已中止打包（禁止跳过校验）" >&2; exit 1; }

  "$JDK_HOME/bin/java" "$REPO_ROOT/scripts/SignUpdateManifest.java" \
    verify "$UPDATE_PUBLIC_KEY" "$manifest" "$manifest_sig" \
    || { echo "官方更新清单 Ed25519 验签失败，已中止打包" >&2; exit 1; }

  local bundle_block="" expected_asset="" expected_size="" expected_sha=""
  bundle_block="$(sed -nE '/"bundle"[[:space:]]*:[[:space:]]*\{/,/\}/p' "$manifest")"
  expected_asset="$(printf '%s' "$bundle_block" | grep -E '"asset"' | head -n 1 | sed -E 's/.*"asset"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/' || true)"
  expected_size="$(printf '%s' "$bundle_block" | grep -E '"size"' | head -n 1 | sed -E 's/.*"size"[[:space:]]*:[[:space:]]*([0-9]+).*/\1/' || true)"
  expected_sha="$(printf '%s' "$bundle_block" | grep -E '"sha256"' | head -n 1 | sed -E 's/.*"sha256"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/' || true)"
  if [ -z "$expected_asset" ] || [ -z "$expected_size" ] || [ -z "$expected_sha" ]; then
    echo "无法从已验签的 update-manifest.json 解析 bundle 校验元数据，已中止打包" >&2
    exit 1
  fi
  if [ "$expected_asset" != "zeqi-update-v$rel_ver.zip" ]; then
    echo "清单中的更新包文件名异常: 期望 zeqi-update-v$rel_ver.zip，实际 $expected_asset" >&2
    exit 1
  fi

  local need_download=1
  if [ -f "$zip_path" ]; then
    local cached_size="" cached_sha=""
    cached_size="$(stat -f %z "$zip_path" 2>/dev/null || echo 0)"
    cached_sha="$(shasum -a 256 "$zip_path" | awk '{print $1}')"
    if [ "$cached_size" = "$expected_size" ] && [ "$cached_sha" = "$expected_sha" ]; then
      need_download=0
    else
      rm -f "$zip_path"
    fi
  fi

  if [ "$need_download" -eq 1 ]; then
    echo "-- 下载官方更新包 $expected_asset"
    download_atomic "$base_url/$expected_asset" "$zip_path" 300 \
      || { echo "下载 $base_url/$expected_asset 失败，已中止打包" >&2; exit 1; }
  fi

  local actual_size="" actual_sha=""
  actual_size="$(stat -f %z "$zip_path")"
  [ "$actual_size" = "$expected_size" ] \
    || { echo "更新包大小不符: 期望 $expected_size 字节，实际 $actual_size 字节" >&2; exit 1; }
  actual_sha="$(shasum -a 256 "$zip_path" | awk '{print $1}')"
  [ "$actual_sha" = "$expected_sha" ] \
    || { echo "更新包 sha256 不符: 期望 ${expected_sha}，实际 ${actual_sha}" >&2; exit 1; }

  local zip_entries=""
  zip_entries="$(unzip -Z1 "$zip_path")" \
    || { echo "无法读取更新包目录清单（ZIP 可能损坏）: ${zip_path}" >&2; exit 1; }
  [ -n "$zip_entries" ] || { echo "更新包内容为空，装配中止" >&2; exit 1; }
  if printf '%s\n' "$zip_entries" | grep -Eq '(^/|(^|/)\.\.(/|$))'; then
    echo "更新包包含绝对路径或路径回退段，装配中止" >&2
    exit 1
  fi
  if printf '%s\n' "$zip_entries" | grep -Eiq '\.(exe|dll|pdb)$'; then
    echo "更新包包含 Windows 二进制（.exe/.dll/.pdb），装配中止" >&2
    exit 1
  fi
  local bad_entries="" grep_rc=0
  bad_entries="$(printf '%s\n' "$zip_entries" \
    | grep -vE '/$|^(app/zeqi\.jar|app/template/zeqi\.db|LICENSE|NOTICE|THIRD_PARTY_NOTICES\.md|runtime/patchright-driver/.*)$')" || grep_rc=$?
  if [ "$grep_rc" -eq 0 ] || [ "$grep_rc" -ge 2 ]; then
    echo "更新包包含未允许条目或清单校验失败: ${bad_entries}" >&2
    exit 1
  fi

  echo "-- 更新包验签与哈希校验通过: $expected_asset ($actual_size 字节)"
  rm -rf "$out_dir"
  mkdir -p "$out_dir"
  unzip -q "$zip_path" -d "$out_dir"
}

build_clean_template_db() {
  local source_db="$1"
  local boot_jar="$2"
  local out_db="$3"

  [ -f "$source_db" ] && [ ! -L "$source_db" ] \
    || { echo "模板源数据库必须是普通文件（禁止符号链接）: $source_db" >&2; exit 1; }

  local tools_dir="$STAGE_DIR/template-tools"
  rm -rf "$tools_dir"
  mkdir -p "$tools_dir"

  local lib_entries=""
  lib_entries="$(unzip -Z1 "$boot_jar" | grep -E '^BOOT-INF/lib/(sqlite-jdbc|slf4j-api)-[^/]+\.jar$' | grep -Ev -- '-(sources|javadoc)\.jar$' || true)"
  local sqlite_count=""
  sqlite_count="$(printf '%s\n' "$lib_entries" | grep -c '^BOOT-INF/lib/sqlite-jdbc-' || true)"
  if [ "$sqlite_count" -ne 1 ]; then
    echo "后端 JAR 中应包含且仅包含一份 sqlite-jdbc 驱动，请重新构建 bootJar" >&2
    exit 1
  fi

  local cp_list="" entry="" base=""
  for entry in $lib_entries; do
    base="$(basename "$entry")"
    unzip -p "$boot_jar" "$entry" > "$tools_dir/$base"
    if [ -z "$cp_list" ]; then
      cp_list="$tools_dir/$base"
    else
      cp_list="$cp_list:$tools_dir/$base"
    fi
  done

  "$JDK_HOME/bin/java" -cp "$cp_list" "$REPO_ROOT/scripts/BuildCleanTemplateDb.java" "$source_db" "$out_db"
}

# -------------------------------------------------------- 2. 后端 JAR 与驱动
EXACT_LOCAL_JAR="$REPO_ROOT/build/libs/zeqi-$VERSION.jar"
LOCAL_DRIVER_PKG="$REPO_ROOT/build/patchright-driver/package"

JAR=""
DRIVER_PKG=""
LEGAL_DIR="$REPO_ROOT"
REMOTE_UNPACK=""

if [ -f "$EXACT_LOCAL_JAR" ] && [ -f "$LOCAL_DRIVER_PKG/cli.js" ]; then
  JAR="$EXACT_LOCAL_JAR"
  DRIVER_PKG="$LOCAL_DRIVER_PKG"
  echo "-- 使用本地同版后端构建产物（不混拼远程资产）"
elif [ ! -f "$EXACT_LOCAL_JAR" ] && [ ! -f "$LOCAL_DRIVER_PKG/cli.js" ]; then
  REMOTE_UNPACK="$STAGE_DIR/verified-release"
  fetch_verified_update_bundle "$VERSION" "$REMOTE_UNPACK"
  JAR="$REMOTE_UNPACK/app/zeqi.jar"
  DRIVER_PKG="$REMOTE_UNPACK/runtime/patchright-driver/package"
  LEGAL_DIR="$REMOTE_UNPACK"
else
  echo "检测到本地构建产物不完整（禁止混拼本地旧产物与远程更新包）：" >&2
  echo "  - 期望本地 JAR : $EXACT_LOCAL_JAR" >&2
  echo "  - 期望本地驱动 : $LOCAL_DRIVER_PKG/cli.js" >&2
  echo "请先执行：./gradlew installPatchrightDriver buildFrontend -PrebuildFrontend bootJar" >&2
  exit 1
fi

[ -f "$JAR" ] || { echo "未找到同版本后端 JAR: $JAR" >&2; exit 1; }
[ -f "$DRIVER_PKG/cli.js" ] || { echo "Patchright 驱动缺少 package/cli.js: $DRIVER_PKG" >&2; exit 1; }
echo "-- 后端 JAR: $JAR"

# ----------------------------------------------------- 2.5 纯净模板库三级解析
TEMPLATE_DB=""
if [ -n "${ZEQI_TEMPLATE_DB:-}" ]; then
  [ -f "$ZEQI_TEMPLATE_DB" ] && [ ! -L "$ZEQI_TEMPLATE_DB" ] \
    || { echo "ZEQI_TEMPLATE_DB 指定的模板库不存在或为符号链接: $ZEQI_TEMPLATE_DB" >&2; exit 1; }
  TEMPLATE_DB="$STAGE_DIR/zeqi.db.template"
  echo "-- 校验并脱敏显式指定的模板库: $ZEQI_TEMPLATE_DB"
  build_clean_template_db "$ZEQI_TEMPLATE_DB" "$JAR" "$TEMPLATE_DB"
elif [ -f "$REPO_ROOT/db/zeqi.db" ]; then
  TEMPLATE_DB="$STAGE_DIR/zeqi.db.template"
  echo "-- 从本地 db/zeqi.db 现场生成脱敏纯净模板库"
  build_clean_template_db "$REPO_ROOT/db/zeqi.db" "$JAR" "$TEMPLATE_DB"
elif [ -n "$REMOTE_UNPACK" ] && [ -f "$REMOTE_UNPACK/app/template/zeqi.db" ]; then
  TEMPLATE_DB="$STAGE_DIR/zeqi.db.template"
  echo "-- 校验已验签同版本官方更新包中的模板库"
  build_clean_template_db "$REMOTE_UNPACK/app/template/zeqi.db" "$JAR" "$TEMPLATE_DB"
else
  TPL_REL_VER="${ZEQI_TEMPLATE_RELEASE_VERSION:-$VERSION}"
  validate_semver "模板库来源版本号" "$TPL_REL_VER"
  TPL_UNPACK="$STAGE_DIR/verified-template-release"
  echo "-- 未找到本地 db/zeqi.db，尝试从已验签官方发布 v$TPL_REL_VER 获取纯净模板库"
  fetch_verified_update_bundle "$TPL_REL_VER" "$TPL_UNPACK"
  [ -f "$TPL_UNPACK/app/template/zeqi.db" ] \
    || { echo "官方更新包 v$TPL_REL_VER 缺少 app/template/zeqi.db，已中止打包" >&2; exit 1; }
  TEMPLATE_DB="$STAGE_DIR/zeqi.db.template"
  build_clean_template_db "$TPL_UNPACK/app/template/zeqi.db" "$JAR" "$TEMPLATE_DB"
fi
echo "-- 纯净模板库: $TEMPLATE_DB"

# --------------------------------------------------------------- 3. Node 运行时
# 默认总是下载固定版本，避免发布构建随宿主 nvm/系统 node 版本漂移；
# 只有显式设置 ZEQI_NODE_BIN 时才复用宿主 node（仍做架构校验）。
NODE_VER="${ZEQI_NODE_VERSION:-22.24.0}"
validate_semver "Node.js 版本号" "$NODE_VER"
if [ -n "${ZEQI_NODE_BIN:-}" ]; then
  NODE_BIN="$ZEQI_NODE_BIN"
  [ -x "$NODE_BIN" ] || { echo "ZEQI_NODE_BIN 指定的 node 不可执行: $NODE_BIN" >&2; exit 1; }
  if ! file -b "$NODE_BIN" | grep -q "$ARCH"; then
    echo "ZEQI_NODE_BIN 指定的 node 架构与 $ARCH 不匹配" >&2
    exit 1
  fi
  echo "-- Node: 使用 ZEQI_NODE_BIN $NODE_BIN ($("$NODE_BIN" -v))"
else
  NODE_DIR="$WORK_DIR/node-v$NODE_VER-darwin-$NODE_ARCH"
  if [ -x "$NODE_DIR/bin/node" ]; then
    cached_node_ver="$("$NODE_DIR/bin/node" -v 2>/dev/null || true)"
    if [ "$cached_node_ver" != "v$NODE_VER" ] || ! file -b "$NODE_DIR/bin/node" | grep -q "$ARCH"; then
      echo "-- 本地 Node 缓存版本或架构不匹配（期望 v${NODE_VER}/${ARCH}，实际 ${cached_node_ver:-未知}），将重新下载校验"
      rm -rf "$NODE_DIR"
    fi
  fi
  if [ ! -x "$NODE_DIR/bin/node" ]; then
    echo "-- 下载并校验固定版本 Node v$NODE_VER ($NODE_ARCH)"
    NODE_TGZ="$WORK_DIR/node-v$NODE_VER-darwin-$NODE_ARCH.tar.gz"
    NODE_SHASUMS="$WORK_DIR/node-v$NODE_VER.SHASUMS256.txt"
    download_atomic \
      "https://nodejs.org/dist/v$NODE_VER/node-v$NODE_VER-darwin-$NODE_ARCH.tar.gz" \
      "$NODE_TGZ" 300 \
      || { echo "下载 Node v$NODE_VER 失败" >&2; exit 1; }
    download_atomic \
      "https://nodejs.org/dist/v$NODE_VER/SHASUMS256.txt" \
      "$NODE_SHASUMS" 30 \
      || { echo "下载 Node SHASUMS256.txt 失败" >&2; exit 1; }

    expected_sha="$(awk -v f="node-v$NODE_VER-darwin-$NODE_ARCH.tar.gz" '$2 == f { print $1 }' "$NODE_SHASUMS")"
    [ -n "$expected_sha" ] || { echo "无法从 SHASUMS256.txt 取得 Node 压缩包校验和" >&2; exit 1; }
    actual_sha="$(shasum -a 256 "$NODE_TGZ" | awk '{print $1}')"
    [ "$expected_sha" = "$actual_sha" ] \
      || { echo "Node 压缩包 sha256 校验失败（期望 ${expected_sha}，实际 ${actual_sha}）" >&2; rm -f "$NODE_TGZ"; exit 1; }

    NODE_STAGE="$STAGE_DIR/node-extract"
    mkdir -p "$NODE_STAGE"
    tar xzf "$NODE_TGZ" -C "$NODE_STAGE" --strip-components=1
    rm -rf "$NODE_DIR"
    mv "$NODE_STAGE" "$NODE_DIR"
  fi
  NODE_BIN="$NODE_DIR/bin/node"
  echo "-- Node: 固定版本 $NODE_BIN ($("$NODE_BIN" -v))"
fi

# ------------------------------------------------------------- 4. 编译桌面壳
# 默认始终执行 cargo build --release（Cargo 增量编译无改动仅约 1 秒），
# 彻底避免同版本号改动或切分支后静默打进旧二进制。
SHELL_BIN="$REPO_ROOT/desktop/src-tauri/target/release/zeqi-desktop"
if [ "${ZEQI_SKIP_SHELL_BUILD:-0}" = "1" ] && [ -x "$SHELL_BIN" ]; then
  echo "-- 按 ZEQI_SKIP_SHELL_BUILD=1 复用现有桌面壳: $SHELL_BIN"
else
  echo "-- 编译 Tauri 桌面壳（release）"
  ( cd "$REPO_ROOT/desktop/src-tauri" && cargo build --release )
fi
[ -x "$SHELL_BIN" ] || { echo "未找到已编译桌面壳二进制: $SHELL_BIN" >&2; exit 1; }

# ------------------------------------------------------- 5. 在 stage 中组装 .app
STAGED_APP="$STAGE_DIR/$APP_NAME.app"
CONTENTS="$STAGED_APP/Contents"
RES="$CONTENTS/Resources"
echo "-- 在暂存目录组装 $APP_NAME.app"
mkdir -p "$CONTENTS/MacOS" "$RES/app/template" "$RES/runtime/node/bin" "$RES/runtime/patchright-driver"

cp "$SHELL_BIN" "$CONTENTS/MacOS/zeqi-desktop"
chmod +x "$CONTENTS/MacOS/zeqi-desktop"

cat > "$CONTENTS/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>$APP_NAME</string>
  <key>CFBundleDisplayName</key><string>择栖 ZeQi</string>
  <key>CFBundleIdentifier</key><string>com.zeqi.desktop</string>
  <key>CFBundleVersion</key><string>$VERSION</string>
  <key>CFBundleShortVersionString</key><string>$VERSION</string>
  <key>CFBundleExecutable</key><string>zeqi-desktop</string>
  <key>CFBundleIconFile</key><string>icon.icns</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>LSMinimumSystemVersion</key><string>11.0</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>LSApplicationCategoryType</key><string>public.app-category.productivity</string>
  <!-- macOS 通过 ~/Library/Application Support/ZeQi/overlay/ 包外版本化覆层支持应用内热更新；桌面壳与后端全程严禁修改 .app 包内任何文件 -->
</dict>
</plist>
PLIST

# 图标：从仓库内的 PNG 现场生成 .icns，仓库不放二进制图标
SRC_ICON="$REPO_ROOT/desktop/src-tauri/icons/icon.png"
ICONSET="$STAGE_DIR/icon.iconset"
mkdir -p "$ICONSET"
for size in 16 32 128 256 512; do
  sips -z "$size" "$size" "$SRC_ICON" --out "$ICONSET/icon_${size}x${size}.png" >/dev/null
  sips -z $((size * 2)) $((size * 2)) "$SRC_ICON" --out "$ICONSET/icon_${size}x${size}@2x.png" >/dev/null
done
iconutil -c icns "$ICONSET" -o "$RES/icon.icns"

cp "$JAR" "$RES/app/zeqi.jar"
cp "$TEMPLATE_DB" "$RES/app/template/zeqi.db"
for f in LICENSE NOTICE THIRD_PARTY_NOTICES.md; do
  [ -f "$LEGAL_DIR/$f" ] && cp "$LEGAL_DIR/$f" "$RES/$f"
done

cp "$NODE_BIN" "$RES/runtime/node/bin/node"
chmod +x "$RES/runtime/node/bin/node"

# Java 端按 runtime/patchright-driver/package/cli.js 解析驱动，需保留 package/ 目录层级
DRIVER_DEST="$RES/runtime/patchright-driver/package"
mkdir -p "$DRIVER_DEST"
cp -R "$DRIVER_PKG/." "$DRIVER_DEST/"
rm -rf "$DRIVER_DEST/.local-browsers"
DRIVER_VERSION_MARKER="$(dirname "$DRIVER_PKG")/.version"
[ -f "$DRIVER_VERSION_MARKER" ] && cp "$DRIVER_VERSION_MARKER" "$RES/runtime/patchright-driver/.version"
[ -f "$DRIVER_DEST/cli.js" ] || { echo "Patchright 驱动缺少 package/cli.js，装配中止" >&2; exit 1; }

# ------------------------------------------------------- 6. jlink 精简 JRE 21
echo "-- jlink 生成精简 JRE"
MODULES="java.base,java.compiler,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.transaction.xa,java.xml,jdk.crypto.ec,jdk.httpserver,jdk.jfr,jdk.management,jdk.naming.dns,jdk.unsupported,jdk.zipfs"
"$JDK_HOME/bin/jlink" --add-modules "$MODULES" --strip-debug --no-man-pages --no-header-files \
  --compress=zip-6 --output "$RES/runtime/jre"
chmod +x "$RES/runtime/jre/bin/java"

# --------------------------------------------------- 7. 在 stage 中签名与校验
echo "-- ad-hoc 签名并校验暂存 .app"
while IFS= read -r -d '' bin; do
  codesign --force --timestamp=none -s - "$bin" \
    || { echo "签名内置 JRE 文件失败: ${bin}" >&2; exit 1; }
done < <(find "$RES/runtime/jre" -type f \( -name '*.dylib' -o -name 'jspawnhelper' -o -name 'java' \) -print0)
codesign --force --timestamp=none -s - "$RES/runtime/node/bin/node" \
  || { echo "签名内置 Node 失败: $RES/runtime/node/bin/node" >&2; exit 1; }
codesign --verify --strict "$RES/runtime/jre/bin/java"
codesign --verify --strict "$RES/runtime/node/bin/node"
codesign --force --deep --timestamp=none -s - "$STAGED_APP"
codesign --verify --deep --strict "$STAGED_APP"

DMG_NAME="ZeQi-v$VERSION-mac-$DMG_ARCH.dmg"
STAGED_DMG="$STAGE_DIR/$DMG_NAME"
echo "-- 生成暂存 DMG: $DMG_NAME"
hdiutil create -volname "$APP_NAME" -srcfolder "$STAGED_APP" -ov -format UDZO "$STAGED_DMG" >/dev/null
[ -s "$STAGED_DMG" ] || { echo "生成的 DMG 文件为空，已中止替换旧产物" >&2; exit 1; }

# 全部校验通过后再成组替换 .app 与 .dmg；备份放在 STAGE_DIR 之外，确保任何失败都能完整回滚（含清理首次新增的新产物）
DMG="$DIST_DIR/$DMG_NAME"
BACKUP_DIR="$(mktemp -d "$WORK_DIR/swap-backup.XXXXXX")"
BACKUP_APP="$BACKUP_DIR/$APP_NAME.app"
BACKUP_DMG="$BACKUP_DIR/$DMG_NAME"
INSTALLED_APP=0
INSTALLED_DMG=0

rollback_swap() {
  local rollback_ok=1
  if [ -e "$BACKUP_APP" ]; then
    rm -rf "$APP_BUNDLE" 2>/dev/null || true
    if ! mv "$BACKUP_APP" "$APP_BUNDLE"; then
      rollback_ok=0
    fi
  elif [ "$INSTALLED_APP" -eq 1 ]; then
    rm -rf "$APP_BUNDLE" 2>/dev/null || rollback_ok=0
  fi
  if [ -e "$BACKUP_DMG" ]; then
    rm -f "$DMG" 2>/dev/null || true
    if ! mv "$BACKUP_DMG" "$DMG"; then
      rollback_ok=0
    fi
  elif [ "$INSTALLED_DMG" -eq 1 ]; then
    rm -f "$DMG" 2>/dev/null || rollback_ok=0
  fi
  if [ "$rollback_ok" -eq 1 ]; then
    rm -rf "$BACKUP_DIR"
    echo "替换或终检失败，已回滚至操作前状态: $APP_BUNDLE 与 $DMG" >&2
  else
    echo "警告：自动回滚未完全成功，旧版产物备份已保留在: $BACKUP_DIR" >&2
  fi
}

if [ -e "$APP_BUNDLE" ]; then
  mv "$APP_BUNDLE" "$BACKUP_APP"
fi
if [ -e "$DMG" ]; then
  if ! mv "$DMG" "$BACKUP_DMG"; then
    rollback_swap
    exit 1
  fi
fi
if ! mv "$STAGED_APP" "$APP_BUNDLE"; then
  rollback_swap
  exit 1
fi
INSTALLED_APP=1
if ! mv "$STAGED_DMG" "$DMG"; then
  rollback_swap
  exit 1
fi
INSTALLED_DMG=1
if ! codesign --verify --deep --strict "$APP_BUNDLE"; then
  rollback_swap
  exit 1
fi
rm -rf "$BACKUP_DIR"

# ------------------------------------------------- 8. 驱动/宿主浏览器版本对照
echo "-- 浏览器版本对照"
if [ -f "$DRIVER_PKG/browsers.json" ]; then
  chromium_block="$(sed -nE '/"name"[[:space:]]*:[[:space:]]*"chromium"/,/\}/p' "$DRIVER_PKG/browsers.json")"
  driver_rev="$(printf '%s' "$chromium_block" | grep -E '"revision"' | head -n 1 | sed -E 's/.*"revision"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/' || true)"
  driver_bver="$(printf '%s' "$chromium_block" | grep -E '"browserVersion"' | head -n 1 | sed -E 's/.*"browserVersion"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/' || true)"
  echo "  Patchright chromium: revision=${driver_rev:-未知} browserVersion=${driver_bver:-未知}"
else
  echo "  （未找到 $DRIVER_PKG/browsers.json）"
fi
for host_app in \
  "/Applications/Google Chrome.app/Contents/Info.plist|Google Chrome" \
  "/Applications/Microsoft Edge.app/Contents/Info.plist|Microsoft Edge"; do
  plist="${host_app%%|*}"; host_name="${host_app##*|}"
  if [ -f "$plist" ]; then
    host_ver="$(/usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' "$plist" 2>/dev/null || true)"
    echo "  宿主 $host_name: ${host_ver:-未知}"
  else
    echo "  宿主 $host_name: 未安装"
  fi
done

echo "== 完成 =="
du -sh "$APP_BUNDLE" "$DMG"
shasum -a 256 "$DMG"
echo "安装：cp -R \"$APP_BUNDLE\" /Applications/"
