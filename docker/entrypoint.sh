#!/usr/bin/env bash
# 择栖（ZeQi）官方全功能 Docker / NAS 容器入口脚本（由 tini 作为 PID 1 拉起）
# 职责：
#   1. 确保单卷持久化目录 /data 及其子目录存在，并自动清理异常断电遗留的 Chromium Singleton* 孤儿锁；
#   2. 首次启动且目标数据库不存在（或为 0 字节空文件）时，从镜像内置脱敏模板库自动初始化并收紧为 0600 权限；
#      若已有非空数据库则绝不覆盖，保障升级与重建零数据丢失；
#   3. 兼容群晖 PUID=1026 等非 /etc/passwd UID：chown -h 精确修正归属并兜底可写 HOME / XDG_* / PDFBox 缓存；
#   4. 启用远程浏览器时按配置拉起 Xvfb 虚拟显示与极简 openbox（Chromium 与 x11vnc/websockify 保持按需懒启动）；
#   5. 降权 exec 启动 Java 进程，由 tini 回收短命子进程并透传 SIGTERM 实现优雅停机。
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
IS_ROOT=0
TARGET_UID="$(id -u)"
TARGET_GID="$(id -g)"
if [ "$TARGET_UID" -eq 0 ]; then
  IS_ROOT=1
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

# 1.2 数据卷单实例互斥锁：防止误启两个容器同时挂载同一 /data 破坏 SQLite 与正在使用的 Chromium 资料
# 锁文件句柄（fd 9）将由 exec 后的 Java 主进程持续持有，正常退出或 SIGKILL 崩溃时由内核自动释放
INSTANCE_LOCK_FILE="$DATA_DIR/.zeqi-instance.lock"
INSTANCE_LOCK_ACQUIRED=0
if [ -L "$INSTANCE_LOCK_FILE" ]; then
  echo "[zeqi-docker] 错误：检测到实例锁路径为符号链接 (${INSTANCE_LOCK_FILE})，已拒绝启动" >&2
  exit 1
fi
if command -v flock >/dev/null 2>&1; then
  exec 9>>"$INSTANCE_LOCK_FILE"
  set +e
  flock -E 75 -n 9
  lock_rc=$?
  set -e
  if [ "$lock_rc" -eq 75 ]; then
    echo "[zeqi-docker] 错误：检测到已有另一个择栖容器实例正在使用数据目录 ${DATA_DIR}，已拒绝启动以防数据库与浏览器登录态损坏" >&2
    exit 1
  elif [ "$lock_rc" -ne 0 ]; then
    echo "[zeqi-docker] 警告：当前挂载卷文件系统不支持 flock 文件锁 (code=${lock_rc})，跳过多实例互斥锁检测与浏览器锁自动清理" >&2
    exec 9>&-
  else
    INSTANCE_LOCK_ACQUIRED=1
    chmod 0600 "$INSTANCE_LOCK_FILE" 2>/dev/null || true
  fi
else
  echo "[zeqi-docker] 警告：容器内未找到 flock 命令，跳过多实例互斥锁检测与浏览器锁自动清理" >&2
fi

# 1.5 异常断电/强杀自愈（严格仅在获取单实例互斥锁后执行）：清理所有 browser-data* 目录下的残留 Chromium Singleton* 孤儿锁文件（跳过目录符号链接避免越界）
if [ "$INSTANCE_LOCK_ACQUIRED" -eq 1 ]; then
  for bdir in "$DATA_DIR"/browser-data "$DATA_DIR"/browser-data-*; do
    if [ -d "$bdir" ] && [ ! -L "$bdir" ]; then
      rm -f "$bdir/SingletonLock" "$bdir/SingletonSocket" "$bdir/SingletonCookie"
    fi
  done
else
  for bdir in "$DATA_DIR"/browser-data "$DATA_DIR"/browser-data-*; do
    if [ -d "$bdir" ] && [ ! -L "$bdir" ] && { [ -e "$bdir/SingletonLock" ] || [ -L "$bdir/SingletonLock" ]; }; then
      echo "[zeqi-docker] 提示：未获取数据卷互斥锁，已保留 ${bdir}/SingletonLock；若确认无其他实例运行且浏览器报资料目录占用，请手动删除后重启" >&2
    fi
  done
fi

# 2. 首次启动空库自动初始化（已有非空库绝不覆盖）
if [ -f "$DB_FILE" ] && [ -s "$DB_FILE" ]; then
  echo "[zeqi-docker] 检测到已有数据库 ${DB_FILE}，跳过模板初始化（保留既有数据）"
else
  if [ ! -f "$TEMPLATE_DB" ] || [ ! -s "$TEMPLATE_DB" ]; then
    echo "[zeqi-docker] 错误：未找到内置模板库 ${TEMPLATE_DB}，无法完成首次初始化" >&2
    exit 1
  fi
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

# 3. 权限对齐与非 /etc/passwd UID 可写目录兜底（支持群晖 PUID=1026 等）
if [ "$IS_ROOT" -eq 1 ]; then
  # 使用 chown -h 避免穿透 Chromium Singleton* 等符号链接
  find "$DATA_DIR" \( ! -user "$TARGET_UID" -o ! -group "$TARGET_GID" \) \
    -exec chown -h "${TARGET_UID}:${TARGET_GID}" {} +

  TARGET_HOME="$(getent passwd "$TARGET_UID" | cut -d: -f6 || true)"
  if [ -z "$TARGET_HOME" ] || [ ! -d "$TARGET_HOME" ] || ! gosu "${TARGET_UID}:${TARGET_GID}" test -w "$TARGET_HOME" 2>/dev/null; then
    export HOME="/tmp/zeqi-home-${TARGET_UID}"
    mkdir -p "$HOME"
    chown -Rh "${TARGET_UID}:${TARGET_GID}" "$HOME"
  else
    export HOME="$TARGET_HOME"
  fi
else
  if [ -z "${HOME:-}" ] || [ ! -d "$HOME" ] || [ ! -w "$HOME" ]; then
    export HOME="/tmp/zeqi-home-${TARGET_UID}"
    mkdir -p "$HOME"
  fi
fi

export XDG_CONFIG_HOME="${XDG_CONFIG_HOME:-/tmp/zeqi-xdg-${TARGET_UID}/config}"
export XDG_CACHE_HOME="${XDG_CACHE_HOME:-/tmp/zeqi-xdg-${TARGET_UID}/cache}"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/zeqi-xdg-${TARGET_UID}/runtime}"
mkdir -p "$XDG_CONFIG_HOME" "$XDG_CACHE_HOME" "$XDG_RUNTIME_DIR"
chmod 0700 "$XDG_RUNTIME_DIR" || true
if [ "$IS_ROOT" -eq 1 ]; then
  if [ -d "/tmp/zeqi-xdg-${TARGET_UID}" ] && [ ! -L "/tmp/zeqi-xdg-${TARGET_UID}" ]; then
    chown -Rh "${TARGET_UID}:${TARGET_GID}" "/tmp/zeqi-xdg-${TARGET_UID}"
  fi
  for xdg_dir in "$XDG_CONFIG_HOME" "$XDG_CACHE_HOME" "$XDG_RUNTIME_DIR"; do
    if [ -d "$xdg_dir" ] && [ ! -L "$xdg_dir" ]; then
      chown -Rh "${TARGET_UID}:${TARGET_GID}" "$xdg_dir"
    fi
  done
fi

# 4. 启动虚拟图形显示 Xvfb + 极简窗口管理器 openbox（Chromium 与 x11vnc/websockify 保持按需懒启动）
start_virtual_display() {
  local enabled="${ZEQI_REMOTE_BROWSER_ENABLED:-false}"
  case "${enabled,,}" in
    1|true|yes|on) ;;
    *) return 0 ;;
  esac

  if ! command -v Xvfb >/dev/null 2>&1; then
    echo "[zeqi-docker] 警告：未安装 Xvfb，跳过虚拟图形显示启动" >&2
    return 0
  fi

  local disp="${DISPLAY:-:99}"
  local disp_num="99"
  if [[ "$disp" =~ ^:([0-9]+)(\.[0-9]+)?$ ]]; then
    disp_num="${BASH_REMATCH[1]}"
  else
    echo "[zeqi-docker] 警告：非法 DISPLAY (${disp})，自动回落为 :99" >&2
    disp=":99"
    disp_num="99"
  fi
  local xvfb_disp=":${disp_num}"
  export DISPLAY="$disp"
  local resolution="${ZEQI_SCREEN_RESOLUTION:-1366x860x24}"

  mkdir -p /tmp/.X11-unix
  chmod 1777 /tmp/.X11-unix 2>/dev/null || true
  rm -f "/tmp/.X${disp_num}-lock" "/tmp/.X11-unix/X${disp_num}" 2>/dev/null || true

  echo "[zeqi-docker] 启动虚拟显示 Xvfb ${xvfb_disp} (${resolution})（浏览器与投屏保持按需懒启动）"
  local xvfb_pid=""
  if [ "$IS_ROOT" -eq 1 ]; then
    gosu "${TARGET_UID}:${TARGET_GID}" Xvfb "$xvfb_disp" -screen 0 "$resolution" -ac -nolisten tcp 9>&- >/dev/null 2>&1 &
    xvfb_pid=$!
  else
    Xvfb "$xvfb_disp" -screen 0 "$resolution" -ac -nolisten tcp 9>&- >/dev/null 2>&1 &
    xvfb_pid=$!
  fi

  local waited=0
  while [ ! -S "/tmp/.X11-unix/X${disp_num}" ] && [ "$waited" -lt 50 ]; do
    if ! kill -0 "$xvfb_pid" 2>/dev/null; then
      break
    fi
    sleep 0.1
    waited=$((waited + 1))
  done

  if [ -S "/tmp/.X11-unix/X${disp_num}" ] && kill -0 "$xvfb_pid" 2>/dev/null; then
    if command -v openbox >/dev/null 2>&1; then
      if [ "$IS_ROOT" -eq 1 ]; then
        DISPLAY="$disp" gosu "${TARGET_UID}:${TARGET_GID}" openbox --config-file /etc/xdg/openbox/rc.xml 9>&- >/dev/null 2>&1 &
      else
        DISPLAY="$disp" openbox --config-file /etc/xdg/openbox/rc.xml 9>&- >/dev/null 2>&1 &
      fi
    fi
  else
    echo "[zeqi-docker] 警告：Xvfb ${disp} 未就绪或已异常退出，远程扫码画布与容器内置浏览器可能不可用" >&2
  fi
}

start_virtual_display

# 构造 Java 启动参数
JAVA_ARGS=()
if [ -n "${JAVA_OPTS:-}" ]; then
  # shellcheck disable=SC2206
  JAVA_ARGS+=($JAVA_OPTS)
fi
if [ -f "/app/runtime/patchright-driver/package/cli.js" ]; then
  JAVA_ARGS+=("-Dplaywright.cli.dir=/app/runtime/patchright-driver")
fi
JAVA_ARGS+=(
  "-Djava.awt.headless=true"
  "-Dpdfbox.fontcache=/tmp"
  "-Dspring.lifecycle.timeout-per-shutdown-phase=10s"
  "-Dfile.encoding=UTF-8"
  "-jar" "/app/zeqi.jar"
)

# 5. 降权启动主服务
if [ "$IS_ROOT" -eq 1 ]; then
  echo "[zeqi-docker] 启动择栖服务（UID=${TARGET_UID}, GID=${TARGET_GID}, RUN_MODE=${ZEQI_RUN_MODE:-server}, PORT=${SERVER_PORT:-9527}）"
  exec gosu "${TARGET_UID}:${TARGET_GID}" java "${JAVA_ARGS[@]}" "$@"
else
  echo "[zeqi-docker] 启动择栖服务（UID=${TARGET_UID}, GID=${TARGET_GID}, RUN_MODE=${ZEQI_RUN_MODE:-server}, PORT=${SERVER_PORT:-9527}）"
  exec java "${JAVA_ARGS[@]}" "$@"
fi
