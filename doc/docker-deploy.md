# 择栖（ZeQi）NAS / Linux 单卷 Docker 部署指南

本文档介绍如何在 Linux 主机或家庭 NAS（群晖 / 飞牛 fnOS / Unraid / 极空间等）上通过 Docker / Docker Compose 常驻运行择栖（ZeQi），所有数据统一持久化至单一 `/data` 挂载卷。

> [!CAUTION]
> **安全红线：切勿无鉴权直接暴露公网！**
> 首版 Docker 镜像暂未内置 Web 登录密码锁，而择栖的 `/data` 目录存放了你的个人简历、求职意向、公司备注、AI API Key 等敏感信息。
> - **默认安全绑定**：`docker-compose.yml` 默认映射为 `127.0.0.1:9527:9527`（仅本机可访问）。如在家庭/办公局域网（LAN）或 NAS 上使用，可改为 `9527:9527` 或指定内网网卡 IP，并配合 **Tailscale / WireGuard** 组网远程访问；
> - 如确需公网访问，务必在前端反向代理层（Nginx / Caddy / Traefik / Authelia / Cloudflare Access 等）启用 HTTPS 与强身份认证。

---

## 一、首版能力边界

| 能力模块 | 首版支持状态 | 说明 |
| :--- | :---: | :--- |
| **免登录央国企招聘（`soe`）采集** | ✅ 开箱即用 | 纯 HTTP 采集、零账号风控，支持规则筛选与定时拉取 |
| **10 维规则评分 & 市场行情大盘** | ✅ 开箱即用 | 0-Key 独立可用，完整支持行情图表、商圈分布与红线排雷 |
| **简历中心 & PDF / MD 转图片简历** | ✅ 开箱即用 | 镜像内置 `fonts-noto-cjk` 中文字体，渲染无方框乱码 |
| **AI 参谋 & 多通道定时推送** | ✅ 开箱即用 | 配合 Webhook / 邮件实现 NAS 低功耗后台盯盘与每日简报 |
| **商业平台浏览器扫码抓岗**（Boss / 智联 / 猎聘 / 51job / 外聘网） | 🚧 二期跟进 | 依赖图形浏览器环境，将在二期 `Xvfb + noVNC` 可视抓岗镜像中提供 |
| **Web 登录密码锁** | 🚧 独立任务 | 另立任务跟进，首版请通过局域网隔离或反代鉴权保护 |

---

## 二、快速开始

### 1. 环境要求

- Docker 24+ 与 Docker Compose v2+（`docker compose version`）
- 架构支持：`linux/amd64`、`linux/arm64`
- 建议可用内存 ≥ 1 GB（低配 NAS 可通过 `JAVA_OPTS="-Xmx512m"` 限制堆内存）

### 2. 构建并启动

在仓库根目录执行：

```bash
docker compose build
docker compose up -d
```

> **国内网络 / 离线构建提示**：构建阶段默认从官方 GitHub Releases 拉取 `update-manifest.json` 及 `.sig` 签名，强制校验 **Ed25519 签名 + 文件大小 + SHA-256** 后提取 `app/template/zeqi.db`，再经 `scripts/BuildCleanTemplateDb.java` 二次校验脱敏。如遇 GitHub 访问较慢，可通过构建参数指定自定义镜像地址（支持 `.zip` 更新包或 `.db` 模板文件）：
> ```bash
> docker compose build --build-arg ZEQI_TEMPLATE_URL="https://your-mirror/zeqi-update-v1.2.0.zip"
> ```

### 3. 验证服务健康

```bash
# 查看容器健康状态（约 15~45 秒变为 healthy）
docker compose ps

# 查看启动日志（首次启动会自动初始化 /data/db/zeqi.db）
docker compose logs -f zeqi

# 探测健康检查接口
curl -fsS http://127.0.0.1:9527/api/health
```

看到 `status` 为 `UP` 或 `HEALTHY` 后，浏览器访问 `http://<NAS或宿主机IP>:9527` 即可进入择栖工作台。

---

## 三、单卷持久化与目录结构

容器将全部持久化数据收口在单个卷 `/data` 下（默认映射到宿主机 `./zeqi-data`）：

```text
/data
├── db/
│   └── zeqi.db           # SQLite 主数据库（开启 WAL 模式，可能伴随 -wal / -shm）
├── logs/
│   └── zeqi.log          # 应用运行日志（按 10MB 滚动，保留 30 天）
├── resumes/              # 用户上传的简历母版档案
├── boss/
│   └── resume/           # 渲染或上传的图片简历
└── intel-images/         # 一手情报截图
```

### 首次启动自动初始化机制

- **空卷首次启动**：入口脚本 `docker/entrypoint.sh` 检测到 `/data/db/zeqi.db` 不存在（或为空文件）时，自动从镜像内置的脱敏纯净模板库 `/app/template/zeqi.db` 原子复制初始化；
- **已有数据重启/重建**：只要 `/data/db/zeqi.db` 已存在且非空，入口脚本会**跳过初始化，绝不覆盖既有数据**。

---

## 四、宿主机目录权限（NAS 适配）

容器默认以非 root 用户（`UID=1000`, `GID=1000`）运行 Java 进程，支持两种方式对齐宿主机权限：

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

   入口脚本会在启动前自动将 `/data` 归属权对齐到 `PUID:PGID`，随后通过 `gosu` 降权启动服务。

2. **直接指定容器运行用户（适合严格禁止 root 入口的场景）**
   先在宿主机确保数据目录对目标 UID/GID 可写，再在 `docker-compose.yml` 中增加：
   ```yaml
   user: "1000:1000"
   ```
   此时入口脚本检测到非 root 身份，会直接以当前 UID/GID 启动 Java 进程，不执行 `chown`。

---

## 五、备份、恢复与升级

### 1. 备份数据

因为 SQLite 启用了 WAL 日志模式，**强烈建议先停止容器再备份**，避免冷拷贝时遗漏 `-wal` 未落盘事务：

```bash
docker compose stop
tar -czf zeqi-backup-$(date +%Y%m%d).tar.gz ./zeqi-data
docker compose start
```

### 2. 恢复数据

```bash
docker compose down
rm -rf ./zeqi-data
tar -xzf zeqi-backup-YYYYMMDD.tar.gz
docker compose up -d
```

### 3. 升级新版本

拉取最新源码后重新构建并替换容器即可，`/data` 挂载卷内的数据会自动保留并完成增量表结构兼容：

```bash
git pull
docker compose build
docker compose up -d
```

---

## 六、常用环境变量一览

| 变量名 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ZEQI_HOST_PORT` | `9527` | 宿主机对外映射端口（`docker-compose.yml` 使用） |
| `ZEQI_HOST_DATA_DIR` | `./zeqi-data` | 宿主机持久化目录路径（挂载到容器 `/data`） |
| `ZEQI_RUN_MODE` | `server` | 固定为 `server`，禁用本地浏览器弹窗 |
| `SERVER_ADDRESS` | `0.0.0.0` | 容器内监听地址 |
| `SERVER_PORT` | `9527` | 容器内监听端口 |
| `ZEQI_AUTO_OPEN_UI` | `false` | 禁止启动后自动打开浏览器 |
| `ZEQI_UI_APP_WINDOW` | `false` | 禁止桌面应用窗模式 |
| `ZEQI_DATA_DIR` | `/data` | 容器内统一数据根目录 |
| `ZEQI_DB_URL` | `jdbc:sqlite:/data/db/zeqi.db?busy_timeout=5000&journal_mode=WAL` | SQLite 连接串 |
| `ZEQI_UPDATE_ENABLED` / `ZEQI_UPDATER_PROTOCOL` | `false` / `0` | 关闭容器内应用自更新（通过重建/拉取镜像升级） |
| `TZ` | `Asia/Shanghai` | 容器时区 |
| `PUID` / `PGID` | `1000` / `1000` | 降权运行与 `/data` 归属 UID / GID |
| `JAVA_OPTS` | `-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0` | JVM 参数，低配 NAS 可设为 `-Xmx512m` |
