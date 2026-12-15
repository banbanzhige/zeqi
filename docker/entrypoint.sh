#!/usr/bin/env bash
# 择栖（ZeQi）Docker / NAS 容器入口脚本
# 职责：
#   1. 确保单卷持久化目录 /data 及其子目录存在；
#   2. 首次启动且目标数据库不存在（或为空文件）时，从镜像内置脱敏模板库自动初始化；
#      若已有数据库则绝不覆盖，保障升级与重建零数据丢失；
#   3. 以非 root 用户运行 Java 进程（支持 PUID/PGID 或直接 docker --user），并通过 exec 透传 SIGTERM。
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

# 1. 确保核心持久化目录存在
mkdir -p \
  "$DATA_DIR" \
  "$DB_DIR" \
  "$DATA_DIR/logs" \
  "$DATA_DIR/resumes" \
  "$DATA_DIR/boss/resume" \
  "$DATA_DIR/intel-images"

# 2. 首次启动空库自动初始化（已有库绝不覆盖）
if [ -f "$DB_FILE" ] && [ -s "$DB_FILE" ]; then
  echo "[zeqi-docker] 检测到已有数据库 ${DB_FILE}，跳过模板初始化（保留既有数据）"
else
  if [ ! -f "$TEMPLATE_DB" ] || [ ! -s "$TEMPLATE_DB" ]; then
    echo "[zeqi-docker] 错误：未找到内置模板库 ${TEMPLATE_DB}，无法完成首次初始化" >&2
    exit 1
  fi
  echo "[zeqi-docker] 首次启动，正在从内置脱敏模板库初始化数据库 -> ${DB_FILE}"
  tmp_db="${DB_FILE}.init.$$"
  cp "$TEMPLATE_DB" "$tmp_db"
  chmod 0644 "$tmp_db"
  # 原子落盘且不覆盖并发创建的已有文件
  mv -n "$tmp_db" "$DB_FILE"
  rm -f "$tmp_db"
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
  "-Dfile.encoding=UTF-8"
  "-jar" "/app/zeqi.jar"
)

# 3. 权限适配与降权启动
if [ "$(id -u)" -eq 0 ]; then
  TARGET_UID="${PUID:-1000}"
  TARGET_GID="${PGID:-1000}"

  if ! [[ "$TARGET_UID" =~ ^[0-9]+$ ]] || ! [[ "$TARGET_GID" =~ ^[0-9]+$ ]]; then
    echo "[zeqi-docker] 错误：PUID (${TARGET_UID}) 与 PGID (${TARGET_GID}) 必须为非负整数" >&2
    exit 1
  fi

  # 仅当目标 UID/GID 与当前归属不一致时执行 chown，兼顾 NAS 首次挂载权限修正与重启速度
  if [ "$(stat -c '%u:%g' "$DATA_DIR" 2>/dev/null || echo '')" != "${TARGET_UID}:${TARGET_GID}" ] \
     || [ "$(stat -c '%u:%g' "$DB_FILE" 2>/dev/null || echo '')" != "${TARGET_UID}:${TARGET_GID}" ]; then
    chown -R "${TARGET_UID}:${TARGET_GID}" "$DATA_DIR"
  fi

  echo "[zeqi-docker] 启动择栖服务（UID=${TARGET_UID}, GID=${TARGET_GID}, RUN_MODE=${ZEQI_RUN_MODE:-server}, PORT=${SERVER_PORT:-9527}）"
  exec gosu "${TARGET_UID}:${TARGET_GID}" java "${JAVA_ARGS[@]}" "$@"
else
  echo "[zeqi-docker] 启动择栖服务（UID=$(id -u), GID=$(id -g), RUN_MODE=${ZEQI_RUN_MODE:-server}, PORT=${SERVER_PORT:-9527}）"
  exec java "${JAVA_ARGS[@]}" "$@"
fi
