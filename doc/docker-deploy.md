# 择栖（ZeQi）NAS / Linux 官方全功能单卷 Docker 部署指南

本文档介绍如何在 Linux 主机或家庭 NAS（群晖 x86 / 飞牛 fnOS / Unraid / PVE / 极空间等）上通过 Docker / Docker Compose 常驻运行择栖（ZeQi），全部数据统一持久化至单一 `/data` 挂载卷。

> [!IMPORTANT]
> **官方唯一全功能镜像**：择栖对外只维护**唯一一个全功能官方 Docker 镜像**（不拆分 `lite` / `full` 双镜像），内置与 Patchright 对齐的开源 Chromium（BSD-3-Clause）与单端口 `9527` 认证远程扫码画布（`Xvfb + noVNC`），与桌面正式版功能完全对等、零阉割。未开启商业平台抓岗时浏览器与投屏进程保持懒启动，不占额外内存。

> [!CAUTION]
> **安全红线：切勿明文 HTTP 直接暴露公网！**
> - 容器在 `ZEQI_RUN_MODE=server` 模式下默认强制开启 **Web 访问密码锁**，单端口 `9527` 同时承载工作台与认证远程扫码画布（严禁暴露 5900 / 6080 等内部 VNC 端口）；
> - **默认安全绑定**：`docker-compose.yml` 默认映射为 `127.0.0.1:9527:9527`（仅本机可访问）。如在家庭/办公局域网（LAN）或 NAS 上使用，可改为 `9527:9527` 或指定内网网卡 IP，并配合 **Tailscale / WireGuard** 组网远程访问；
> - 如确需公网访问，务必在前端反向代理层（Nginx / Caddy / Traefik 等）启用 **HTTPS** 并设置 `ZEQI_TRUST_PROXY=true`，避免登录口令、会话与远程画布明文传输。

---

## 一、能力清单与容器形态差异

| 能力模块 | 支持状态 | 说明 |
| :--- | :---: | :--- |
| **商业平台全链路抓岗**（Boss / 智联 / 猎聘 / 51job / 外聘网 / 广西人才网） | 开箱即用 | 内置开源 Chromium 运行在 `Xvfb :99` 真图形模式，默认保留原生沙箱；支持电脑鼠标与手机触屏通过内嵌认证画布远程扫码登录与过滑块 |
| **免登录央国企招聘（`soe`）采集** | 开箱即用 | 纯 HTTP 采集、零账号风控，不占用浏览器进程 |
| **Web 访问密码锁 & 远程画布联动** | 开箱即用 | `server` 模式默认强制开启；`/remote-browser/**` 与 `WS /api/remote-browser/ws` 统一经 `ZEQI_SESSION` 鉴权与同源校验，锁屏/改密/下线全部设备/过期时活跃画布立即断开 |
| **10 维规则评分 & 市场行情大盘** | 开箱即用 | 0-Key 独立可用，完整支持行情图表、商圈分布、星标看护、存活核验与 3 层清理 |
| **简历中心 & PDF / MD 转图片简历** | 开箱即用 | 镜像内置 `fonts-noto-cjk` 与 `fonts-wqy-zenhei` 中文字体，Markdown 与 PDF 渲染均无方框乱码 |
| **AI 参谋、Offer 决策台 & 多通道推送** | 开箱即用 | 支持微信 / 飞书 / 钉钉 / 邮件 / Bark / PushPlus 与 `Alt + P` 全局隐私打码（同步遮蔽远程画布） |
| **版本升级方式** | 容器形态差异 | 不走桌面端应用内热更新，统一通过 `git pull && docker compose build && docker compose up -d` 升级（后续使用预构建镜像时可执行 `docker compose pull && docker compose up -d`） |

---

## 二、快速开始

### 1. 环境要求

- Docker 24+ 与 Docker Compose v2+（`docker compose version`）
- 架构支持：首发正式支持并实测 **`linux/amd64`**（群晖 x86 / 飞牛 fnOS / Unraid / PVE / 主流 Linux），`linux/arm64` 待真机实测通过后再开放
- 内存建议：不开商业平台浏览器时常驻占用约 `500 MB`；**启用单/双商业平台采集建议宿主机预留 ≥ 2 GB 可用内存**，若同时登录并活跃采集 **4 个以上商业平台建议预留 3–4 GB 内存**（2 GB 内存机型建议将采集并发保持「单平台串行」或设置 `JAVA_OPTS="-Xmx512m"`），并始终保持 `docker-compose.yml` 中的 `shm_size: "2gb"`

### 2. 构建并启动

在仓库根目录执行：

```bash
docker compose build
docker compose up -d
```

> **国内网络 / 镜像源加速提示**：构建阶段默认从官方 GitHub Releases 拉取 `update-manifest.json` 及 `.sig` 签名，强制校验 **Ed25519 签名 + 文件大小 + SHA-256** 后提取 `app/template/zeqi.db`，再经 `scripts/BuildCleanTemplateDb.java` 二次脱敏断言。如遇 GitHub / npm 访问较慢，**推荐**通过构建参数指定镜像前缀（仍完整保留官方 Ed25519 与 SHA-256 验签）：
> ```bash
> docker compose build \
>   --build-arg ZEQI_RELEASE_MIRROR_PREFIX="https://your-gh-mirror/" \
>   --build-arg NPM_REGISTRY="https://registry.npmmirror.com"
> ```
> 如需使用自定义直链模板库，也可通过 `ZEQI_TEMPLATE_URL`（支持 `.zip` 更新包或 `.db` 文件）与可选 `ZEQI_TEMPLATE_SHA256` 指定：
> ```bash
> docker compose build \
>   --build-arg ZEQI_TEMPLATE_URL="https://your-mirror/zeqi-update-v<版本号>.zip" \
>   --build-arg ZEQI_TEMPLATE_SHA256="<64位sha256>"
> ```
> 注意：使用 `ZEQI_TEMPLATE_URL` 会跳过官方 Ed25519 签名校验（`BuildCleanTemplateDb` 仅清空非字典表数据，不会清理恶意 trigger/view 或校验字典表内容），请确保来源完全可信。

### 3. 验证服务健康并完成首次设密

```bash
# 查看容器健康状态（约 15~45 秒变为 healthy）
docker compose ps

# 查看启动日志（首次启动会初始化 /data/db/zeqi.db 并打印一次性初始化口令）
docker compose logs -f zeqi

# 探测健康检查接口
curl -fsS http://127.0.0.1:9527/api/health
```

看到 `status` 为 `UP` 后：
- **本机访问**：浏览器直接打开 `http://127.0.0.1:9527`，按页面提示输入容器日志或 `/data/setup-token.txt` 中的一次性初始化口令即可设置你的访问密码；
- **NAS / 局域网其他设备访问**：`docker-compose.yml` 默认仅绑定 `127.0.0.1:9527:9527`，需先按文件内注释将 `ports` 改为 `9527:9527`（或指定内网网卡 IP）并执行 `docker compose up -d` 后，再通过 `http://<NAS内网IP>:9527` 访问（公网访问务必套 HTTPS 反向代理并开启 `ZEQI_TRUST_PROXY=true`）。

---

## 三、远程扫码画布与 Chromium 沙箱说明

1. **单端口认证远程扫码（零暴露 VNC 端口）**：
   - 解锁工作台后，点击商业平台「去登录 / 扫码」或左侧边栏底部「远程浏览器」图标，即可在网页弹窗中打开内嵌远程画布（兼容桌面鼠标与手机触屏）；
   - `x11vnc`（`127.0.0.1:5900`）与 `websockify`（`127.0.0.1:6080`）仅监听容器回环并按需拉起，**无操作 15 分钟自动停止投屏**以节省资源，且绝不中断后台抓岗与 `Xvfb`；**请保持默认容器桥接网络，切勿使用 `--network=host` / `network_mode: host`**，以免宿主机其他进程共享容器回环端口；
   - 按 `Alt + P`（macOS 支持 `Option + P`）开启隐私演示模式时，远程画布画面会立即彻底隐藏并锁定键盘输入，防止屏幕共享泄露简历或聊天记录；
   - 浏览器登录态持久化在 `/data/browser-data*`，关闭弹窗或重启容器均不丢失；异常断电/强杀重启时入口脚本会自动清理孤儿 `Singleton*` 锁文件恢复浏览器启动。
2. **Chromium 原生沙箱与封闭 NAS 兜底**：
   - `docker-compose.yml` 默认通过 `security_opt: [seccomp:unconfined]` 保留 Chromium 原生沙箱（不附加 `--no-sandbox`），尽量避免暴露自动化特征；
   - 若极少数封闭图形化 NAS 面板完全不支持配置 `security_opt`，可删去该项并显式设置 `ZEQI_BROWSER_NO_SANDBOX="true"` 作为兜底（系统会在「一键环境体检」与「采集浏览器与网络」设置中明确提示可能增加滑块验证概率）。

---

## 四、Web 访问密码锁与本地无损重置

`v1.2.1` 已内置全端统一 Web 访问密码锁（凭证采用 `PBKDF2WithHmacSHA256` 存储于独立文件 `/data/auth-lock.json`，与业务 SQLite 库物理隔离）：

1. **首次设密两种方式**：
   - **一次性初始化口令（默认）**：首次启动容器时自动生成口令，同时写入 `/data/setup-token.txt` 并打印到 `docker compose logs zeqi`；网页端完成设密后该口令文件自动销毁；
   - **环境变量预设密码**：在 `docker-compose.yml` 中配置 `ZEQI_ACCESS_PASSWORD`（8–64 位），启动时自动生效，无需手动输入初始化口令。
2. **忘记密码？3 种零数据丢失本地重置方式**（绝不影响 SQLite 数据库、简历档案与配置）：
   - **方式 A（删凭证文件）**：在宿主机删除 `./zeqi-data/auth-lock.json` 后重启容器，重新按首次启动流程通过新生成的 `setup-token.txt` 设密。注意：如果 `docker-compose.yml` 中仍配置着 `ZEQI_ACCESS_PASSWORD`，重启后会直接重新应用该预设密码，不会进入 `setup-token.txt` 设密流程；如需彻底重设，请先移除或修改该环境变量并执行 `docker compose up -d`；
   - **方式 B（触发文件）**：在宿主机创建 `./zeqi-data/reset-password.txt`（写入 8–64 位新密码直接改密，或留空以清空旧密码重新设密），重启容器生效后该文件会自动销毁；
   - **方式 C（环境变量）**：在 `docker-compose.yml` 中临时设置 `ZEQI_RESET_PASSWORD=true`（可同时配合新的 `ZEQI_ACCESS_PASSWORD`），执行 `docker compose up -d`（或 `docker compose up -d --force-recreate`，注意 `docker compose restart` 不会重新加载修改后的环境变量）完成重置；重置完成后从 `docker-compose.yml` 移除 `ZEQI_RESET_PASSWORD=true` 并再次执行 `docker compose up -d`。
3. **反向代理与关闭开关**：
   - 通过 Nginx / Caddy / Traefik 等 HTTPS 反代访问时，请设置 `ZEQI_TRUST_PROXY=true`，并确保反代层**覆写（而非追加）** `X-Forwarded-Host` 与 `X-Forwarded-Proto`，以保证会话 Cookie、来源 IP 限流与远程画布 WebSocket 同源校验识别准确；
   - 仅在完全受信任的隔离局域网中如需关闭密码锁，可显式设置 `ZEQI_AUTH_MODE=off`（不推荐）。

---

## 五、单卷持久化与目录结构

容器将全部持久化数据收口在单个卷 `/data` 下（默认映射到宿主机 `./zeqi-data`）：

```text
/data
├── db/
│   └── zeqi.db           # SQLite 主数据库（0600 权限，开启 WAL 模式，可能伴随 -wal / -shm）
├── browser-data/         # 内置开源 Chromium 持久化资料与各平台登录态（重启不丢）
├── logs/
│   └── zeqi.log          # 应用运行日志（按 10MB 滚动，保留 30 天）
├── resumes/              # 用户上传的简历母版档案
├── boss/
│   └── resume/           # 渲染或上传的图片简历
├── intel-images/         # 一手情报截图
├── auth-lock.json        # 访问密码锁哈希凭证（0600 权限，删除即可无损重置密码）
├── .auth-sessions.json   # 持久化会话哈希表（重启不掉 7 天登录态）
└── setup-token.txt       # 仅首次待设密态临时存在，设密完成后自动销毁
```

### 首次启动自动初始化机制

- **空卷首次启动**：入口脚本 `docker/entrypoint.sh` 检测到 `/data/db/zeqi.db` 不存在（或为 0 字节空文件）时，自动从镜像内置的脱敏纯净模板库 `/app/template/zeqi.db` 原子复制初始化并收紧为 `0600` 权限；
- **已有数据重启/重建**：只要 `/data/db/zeqi.db` 已存在且非空，入口脚本会**跳过初始化，绝不覆盖既有数据**。

---

## 六、宿主机目录权限（NAS 适配）

容器使用 `tini` 作为 PID 1 回收短命子进程与转发停机信号，默认以非 root 用户（`UID=1000`, `GID=1000`）运行服务，支持两种方式对齐宿主机权限：

1. **通过 `PUID` / `PGID` 环境变量（推荐，适配群晖 / 飞牛 / Unraid）**
   在 `docker-compose.yml` 或 `.env` 中设置宿主机目标用户的 UID/GID：
   ```bash
   # 在 NAS 终端执行 id 命令查看当前用户的 uid 与 gid
   id
   ```
   常见参考值：
   - 群晖 Synology：`PUID=1026`、`PGID=100`
   - Unraid：`PUID=99`、`PGID=100`
   - 常规 Linux / 飞牛 fnOS：`PUID=1000`、`PGID=1000`

   入口脚本会在启动前使用 `chown -h` 精确对齐 `/data` 下归属不一致的目录与文件（不穿透 Chromium 符号链接），同时为未登记在 `/etc/passwd` 的 UID 自动兜底可写 `HOME`、`XDG_*` 目录与 `-Dpdfbox.fontcache=/tmp`，随后通过 `gosu` 降权启动服务。

2. **直接指定容器运行用户（适合严格禁止 root 入口的场景）**
   先在宿主机确保数据目录对目标 UID/GID 可写，再在 `docker-compose.yml` 中增加：
   ```yaml
   user: "1000:1000"
   ```
   此时入口脚本检测到非 root 身份，会直接以当前 UID/GID 启动 `Xvfb` 与 Java 进程，不执行 `chown`。

---

## 七、备份、恢复与升级

### 1. 备份数据

因为 SQLite 启用了 WAL 日志模式，**强烈建议先停止容器再备份**，并将备份文件保存到仓库目录之外（如上级目录 `../`），避免冷拷贝遗漏 `-wal` 未落盘事务或误把个人备份留在源码目录中。如自定义了 `ZEQI_HOST_DATA_DIR`，可先导出该变量再执行：

```bash
DATA_DIR="${ZEQI_HOST_DATA_DIR:-./zeqi-data}"
BACKUP_FILE="../zeqi-backup-$(date +%Y%m%d).tar.gz"

docker compose stop
tar -czf "$BACKUP_FILE" -C "$DATA_DIR" .
docker compose start
```

### 2. 安全恢复数据

恢复前先校验压缩包完整性，并把现有数据目录改名保留为回滚副本，确认恢复启动正常后再删除旧副本（切勿先 `rm -rf`）：

```bash
DATA_DIR="${ZEQI_HOST_DATA_DIR:-./zeqi-data}"
BACKUP_FILE="../zeqi-backup-YYYYMMDD.tar.gz"
ROLLBACK_DIR="${DATA_DIR}.bak-$(date +%Y%m%d%H%M%S)"

# 1. 校验备份包可读且完整
tar -tzf "$BACKUP_FILE" >/dev/null

# 2. 停止容器并保留原目录作为回滚副本
docker compose down
if [ -d "$DATA_DIR" ]; then
  mv "$DATA_DIR" "$ROLLBACK_DIR"
fi

# 3. 解压恢复并启动验证
mkdir -p "$DATA_DIR"
tar -xzf "$BACKUP_FILE" -C "$DATA_DIR"
docker compose up -d

# 4. 确认 /api/health 返回 UP 且页面数据无误后，再手动清理回滚副本：
# rm -rf "$ROLLBACK_DIR"
```

### 3. 升级新版本

拉取最新源码重新构建并替换容器即可，`/data` 挂载卷内的数据与平台登录态会自动保留并完成增量表结构兼容：

```bash
# 当前默认源码本地构建升级：
git pull && docker compose build && docker compose up -d

# 后续若切换为官方预构建镜像：
# docker compose pull && docker compose up -d
```

---

## 八、常用环境变量一览

| 变量名 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ZEQI_HOST_PORT` | `9527` | 宿主机对外映射唯一端口（`docker-compose.yml` 默认仅绑定 `127.0.0.1`） |
| `ZEQI_HOST_DATA_DIR` | `./zeqi-data` | 宿主机持久化目录路径（挂载到容器 `/data`） |
| `ZEQI_RUN_MODE` | `server` | 固定为 `server`，禁用本地浏览器弹窗并默认开启 Web 访问密码锁 |
| `SERVER_ADDRESS` | `0.0.0.0` | 容器内监听地址 |
| `SERVER_PORT` | `9527` | 容器内监听端口 |
| `ZEQI_DATA_DIR` | `/data` | 容器内统一数据根目录 |
| `ZEQI_DB_URL` | `jdbc:sqlite:/data/db/zeqi.db?busy_timeout=5000&journal_mode=WAL` | SQLite 连接串 |
| `ZEQI_REMOTE_BROWSER_ENABLED` | `true` | 开启单端口 `9527` 认证远程浏览器扫码画布及容器内 `Xvfb` 虚拟显示（设为 `false` 时将同时停用 `Xvfb` 与商业平台浏览器采集，仅保留纯 HTTP 央国企源与本地分析） |
| `ZEQI_SCREEN_RESOLUTION` | `1366x860x24` | `Xvfb` 虚拟画布分辨率 |
| `ZEQI_REMOTE_BROWSER_IDLE_MINUTES` | `15` | 远程画布无操作自动停止投屏（`x11vnc`/`websockify`）的空闲分钟数 |
| `ZEQI_BROWSER_NO_SANDBOX` | `false` | 显式关闭 Chromium 沙箱的兜底开关（默认关闭保留原生沙箱；仅封闭 NAS 面板按需设为 `true`） |
| `ZEQI_UPDATE_ENABLED` / `ZEQI_UPDATER_PROTOCOL` | `false` / `0` | 关闭容器内应用自更新（通过重建/拉取镜像升级） |
| `ZEQI_ACCESS_PASSWORD` | 空 | 可选：预设 Web 访问密码（8–64 位），设置后无需使用 `setup-token.txt` |
| `ZEQI_RESET_PASSWORD` | `false` | 可选：设为 `true` 并执行 `docker compose up -d` 可无损重置密码（生效后请移除并再次 `up -d`） |
| `ZEQI_AUTH_MODE` | 空（`server` 下默认开启） | 可选：设为 `off` 显式关闭密码锁（仅限受信任隔离内网，不推荐） |
| `ZEQI_TRUST_PROXY` | `false` | 经 HTTPS 反向代理接入时设为 `true` |
| `TZ` | `Asia/Shanghai` | 容器时区 |
| `PUID` / `PGID` | `1000` / `1000` | 降权运行与 `/data` 归属 UID / GID |
| `JAVA_OPTS` | `-XX:+UseContainerSupport -XX:MaxRAMPercentage=45.0` | JVM 参数，为容器内 Chromium + Xvfb 预留内存（单/双平台建议 ≥ 2 GB，4 平台同时在线建议 3–4 GB；2 GB 机型可设 `-Xmx512m`） |
