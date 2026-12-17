#!/usr/bin/env bash
# 择栖（ZeQi）Docker / NAS 容器入口脚本
# 职责：
#   1. 确保单卷持久化目录 /data 及其子目录存在；
#   2. 首次启动且目标数据库不存在（或为 0 字节空文件）时，从镜像内置脱敏模板库自动初始化并收紧为 0600 权限；
#      若已有非空数据库则绝不覆盖，保障升级与重建零数据丢失；
#   3. 以非 root 用户运行 Java 进程（支持 PUID/PGID 或直接 docker --user），对齐 /data 下归属并通过 exec 透传 SIGTERM。
set -euo pipefail

DATA_DIR="${ZEQI_DATA_DIR:-/data}"
DATA_DIR="${DATA_DIR%/}"
TEMPLATE_DB="${ZEQI_DB_TEMPLATE:-/app/template/zeqi.db}"

# 从 ZEQI_DB_URL 解析目标 SQLite 文件路径（默认回落到 ${DATA_DIR}/db/zeqi.db）
resolve_db_file() {
  local url="${ZEQI_DB_URL:-}"
  if [ -n "$url" ]; then
    local stripped="${url#jdbc:sqlite:}"
    stripped="${stripped%%\?*}"
    if [ -n "$stripped" ]; then
      printf '%s\n' "$stripped"
      return 0
    fi
  fi
  printf '%s/db/zeqi.db\n' "$DATA_DIR"
}

DB_FILE="$(resolve_db_file)"
DB_DIR="$(dirname "$DB_FILE")"

# 若以 root 启动，预先校验 PUID/PGID 参数合法性
TARGET_UID=""
TARGET_GID=""
if [ "$(id -u)" -eq 0 ]; then
  TARGET_UID="${PUID:-1000}"
  TARGET_GID="${PGID:-1000}"
  if ! [[ "$TARGET_UID" =~ ^[0-9]+$ ]] || ! [[ "$TARGET_GID" =~ ^[0-9]+$ ]]; then
    echo "[zeqi-docker] 错误：PUID (${TARGET_UID}) 与 PGID (${TARGET_GID}) 必须为非负整数" >&2
    exit 1
  fi
fi

# 1. 确保核心持久化目录存在
mkdir -p \
  "$DATA_DIR" \
  "$DB_DIR" \
  "$DATA_DIR/logs" \
  "$DATA_DIR/resumes" \
  "$DATA_DIR/boss/resume" \
  "$DATA_DIR/intel-images"

# 2. 首次启动空库自动初始化（已有非空库绝不覆盖）
if [ -f "$DB_FILE" ] && [ -s "$DB_FILE" ]; then
  echo "[zeqi-docker] 检测到已有数据库 ${DB_FILE}，跳过模板初始化（保留既有数据）"
else
  if [ ! -f "$TEMPLATE_DB" ] || [ ! -s "$TEMPLATE_DB" ]; then
    echo "[zeqi-docker] 错误：未找到内置模板库 ${TEMPLATE_DB}，无法完成首次初始化" >&2
    exit 1
  fi
  # 若目标路径残留 0 字节空文件（如异常中断遗留），先清理再原子落盘，避免 mv -n 静默跳过
  if [ -f "$DB_FILE" ] && [ ! -s "$DB_FILE" ]; then
    echo "[zeqi-docker] 检测到 0 字节空数据库文件 ${DB_FILE}，清理后重新从模板库初始化"
    rm -f "$DB_FILE"
  else
    echo "[zeqi-docker] 首次启动，正在从内置脱敏模板库初始化数据库 -> ${DB_FILE}"
  fi

  tmp_db="${DB_FILE}.init.$$"
  cp "$TEMPLATE_DB" "$tmp_db"
  chmod 0600 "$tmp_db"
  mv -n "$tmp_db" "$DB_FILE"
  rm -f "$tmp_db"

  if [ ! -s "$DB_FILE" ]; then
    echo "[zeqi-docker] 错误：数据库初始化后文件仍为空或不存在: ${DB_FILE}" >&2
    exit 1
  fi
  echo "[zeqi-docker] 数据库初始化完成: ${DB_FILE}"
fi

# 构造 Java 启动参数
JAVA_ARGS=()
if [ -n "${JAVA_OPTS:-}" ]; then
  # shellcheck disable=SC2206
  JAVA_ARGS+=($JAVA_OPTS)
fi
JAVA_ARGS+=(
  "-Djava.awt.headless=true"
  "-Dpdfbox.fontcache=/tmp"
  "-Dspring.lifecycle.timeout-per-shutdown-phase=10s"
  "-Dfile.encoding=UTF-8"
  "-jar" "/app/zeqi.jar"
)

# 3. 权限适配与降权启动
if [ "$(id -u)" -eq 0 ]; then
  # 精确修正 /data 下归属不一致的目录与文件（覆盖新建子目录与迁移旧库场景，同时避免重复无谓 chown）
  find "$DATA_DIR" \( ! -user "$TARGET_UID" -o ! -group "$TARGET_GID" \) \
    -exec chown "${TARGET_UID}:${TARGET_GID}" {} +

  # 兼容群晖 PUID=1026 等未登记在 /etc/passwd 的 UID：兜底可写 HOME=/tmp，避免 PDFBox / fontconfig 缓存告警
  TARGET_HOME="$(getent passwd "$TARGET_UID" | cut -d: -f6 || true)"
  if [ -z "$TARGET_HOME" ] || [ ! -d "$TARGET_HOME" ] || ! gosu "${TARGET_UID}:${TARGET_GID}" test -w "$TARGET_HOME" 2>/dev/null; then
    export HOME=/tmp
  else
    export HOME="$TARGET_HOME"
  fi
  export XDG_CACHE_HOME="${XDG_CACHE_HOME:-/tmp/.cache}"

  echo "[zeqi-docker] 启动择栖服务（UID=${TARGET_UID}, GID=${TARGET_GID}, RUN_MODE=${ZEQI_RUN_MODE:-server}, PORT=${SERVER_PORT:-9527}）"
  exec gosu "${TARGET_UID}:${TARGET_GID}" java "${JAVA_ARGS[@]}" "$@"
else
  if [ -z "${HOME:-}" ] || [ ! -d "$HOME" ] || [ ! -w "$HOME" ]; then
    export HOME=/tmp
  fi
  export XDG_CACHE_HOME="${XDG_CACHE_HOME:-/tmp/.cache}"

  echo "[zeqi-docker] 启动择栖服务（UID=$(id -u), GID=$(id -g), RUN_MODE=${ZEQI_RUN_MODE:-server}, PORT=${SERVER_PORT:-9527}）"
  exec java "${JAVA_ARGS[@]}" "$@"
fi
