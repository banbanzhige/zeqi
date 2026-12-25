# macOS 本地运行与常见排坑

本文只覆盖**在 Mac 上从源码跑起来**这一段：后端、前端、桌面壳，以及几个必然会被撞到的报错。

实测环境：Apple Silicon `arm64`、macOS 27.2.1（26B131）。Intel（`x86_64`）Mac 与 macOS 11–26 区间**尚未实测**，`tauri.conf.json` 的下限设置不代表验证过。

## 一句话边界

| 能力 | Mac 当前状态 |
| --- | --- |
| 后端 + 前端源码运行 | 可用，需显式指向 JDK 21（见下） |
| 桌面壳 `cargo build --release` | 可通过 |
| 桌面壳 `cargo test` | 可通过（依赖本目录下的单点 `generate_context!` 展开） |
| 免登录采集（央国企：国聘 / 24365 / 官网公告） | 可用——纯 `java.net.http.HttpClient`，不碰浏览器 |
| 需登录四平台采集（Boss / 智联 / 猎聘 / 51job） | 驱动与启动入口代码已接通，**四平台真机登录采集尚待验证**，见「采集链路接通到哪一步」 |
| `.app` / `.dmg` 打包 | 已接通 `scripts/package-desktop-macos.sh` 与 GitHub Actions Apple Silicon 自动化打包冒烟（ad-hoc 签名，复用宿主 Chrome / Edge） |

> 因此对外表述只能是「macOS 已提供源码运行与预览版 `.dmg` 构建，四平台采集代码已接通、真机登录采集尚待验证」，不能写成「已完整验证 macOS 全平台采集」。

## 1. JDK：必须显式给到 21

`build.gradle.kts` 把工具链钉在 `JavaLanguageVersion 21`，而 `settings.gradle` 既没有 foojay resolver，`auto-download` 也是关闭的。macOS 上 `/usr/libexec/java_home -V` 常常干脆报 `Unable to locate a Java Runtime`，PATH 上只有 Homebrew 的 JDK 27，于是：

```
Unsupported class file major version 71
```

两种修法，任选其一：

```bash
# A. 每次显式指定
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home

# B. 写进本机 Gradle 配置（不入库，新贡献者容易漏）
echo 'org.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@21' >> ~/.gradle/gradle.properties
```

只改前端或后端时不需要 Rust 工具链，见 [`CONTRIBUTING.md`](../CONTRIBUTING.md) 第三节。

## 2. 后端与前端

```bash
corepack pnpm install --frozen-lockfile          # 在 front/ 下
./gradlew installPatchrightDriver buildFrontend -PrebuildFrontend bootJar
./scripts/start-local.sh                         # 推荐：自动定位 JDK 21、校验 db/zeqi.db、端口防冲突与防多开
# 或手动：./gradlew bootRun                      # 默认监听 http://127.0.0.1:9527
```

- 端口被占：`lsof -nP -iTCP:9527 -sTCP:LISTEN` 先看是谁占的。开发态与桌面壳会抢同一个端口，二选一。
- 前端热更新：`front/` 下 `corepack pnpm dev`；要重新生成后端内置的静态页，回到根目录跑 `./gradlew buildFrontend -PrebuildFrontend`。
- 后端全量单测：`./gradlew test -x buildFrontend --no-daemon`。
- Mac 上这条命令原本有 6 条红，全在 `UpdateSystemTest` 一类，与采集链路无关：`$TMPDIR` 落在 `/var -> /private/var` 之下，而 `UpdatePaths.checked()` 对任何符号链接祖先一律抛 `拒绝更新路径中的重解析点`。本 PR 用自定义 `TempDirFactory`（该测试类内的 `RealPathTempDir`）让夹具根先取真实路径，把夹具与产品守卫分开。

## 3. 采集链路接通到哪一步

四平台（Boss / 智联 / 猎聘 / 51job）在 Mac 上的准确状态是**代码链路已接通、真机登录采集尚未验证**，分两段看。

**开发态（`./gradlew bootRun`）已经接通**：`bootRun` 依赖 `installPatchrightDriver`（`build.gradle.kts:254`，任务内部 `npm install patchright-core@1.62.1` 并摊平成 `package/cli.js`）并把 `playwright.cli.dir` 指到 `build/patchright-driver`（`:265`）；即使没走 bootRun，`BrowserLauncherResolver.resolvePatchrightDriver()` 也会按 `runtime/patchright-driver` → `build/patchright-driver` → 仓库父目录的顺序自行探测 `package/cli.js`。前提是本机有 node/npm 且能联网装包。

**`.app` 打包分发态已内置运行时，但浏览器仍复用宿主**：`scripts/package-desktop-macos.sh` 现已将精简 JRE 21、固定版本 Node.js、Patchright 驱动（`Contents/Resources/runtime/patchright-driver/package/cli.js`）与脱敏模板库一并打入 `ZeQi.app`。但为控制包体积与简化签名，`.app` 暂未内置开源 Chromium，运行时由 `BrowserLauncherResolver` 探测宿主机安装的 Google Chrome / Microsoft Edge；因宿主浏览器版本可能随自动更新漂移，且尚未在 macOS 真机跑通四平台实机登录与采集回归，目前仍标为「四平台真机登录采集尚待验证」。

## 4. 桌面壳

```bash
cd desktop/src-tauri
cargo test --offline
cargo build --release
```

- 从终端直启后按 `Ctrl+C`（或 `kill <壳的 pid>`）：壳会先优雅停后端再退出，之后 `lsof -nP -iTCP:9527 -sTCP:LISTEN` 应为空。后端被 `process_group(0)` 独立成组，终端信号不再下发给它，所以这条退出路径由壳自己接管；连按两次 `Ctrl+C` 会恢复默认处置直接终止壳（此时后端可能残留，需手工回收）。
- `cargo test` 的前提取决于 `generate_context!` 只在全 crate 展开一次：Mac 上每次展开都会定义同名 `_EMBED_INFO_PLIST`，两处展开在**编译期**就报重复定义，而 `cargo build` 只涉及一处展开，所以这个坑平时不显形。
- 更新器单测的夹具根需要先 canonicalize：macOS 的 `$TMPDIR` 落在 `/var -> /private/var` 之下，而更新器的路径守卫会拒绝任何符号链接祖先。
- 仓库**不是** rustfmt-clean，请不要顺手跑 `cargo fmt`，那会带出一大片无关 diff。

## 5. 偏好文件与数据目录落点

| 布局 | 判定依据 | 后端业务库 | 桌面壳自有文件（偏好 + 启动日志） |
| --- | --- | --- | --- |
| 便携分发 | `<exe 目录>/app/zeqi.jar` 存在 | 壳注入 `ZEQI_DATA_DIR`，落在 `<exe 目录>/data/db/zeqi.db` | `<exe 目录>/data/` |
| 开发态（仓库内产物） | 以上都不满足 | **仓库根 `db/zeqi.db`**（`application.yaml` 的 `./db/zeqi.db`，相对 work dir；壳不注入 `ZEQI_DATA_DIR`） | 可执行文件同级的 `data/`——**只有偏好与启动日志**，备份数据请找仓库根 `db/` |
| macOS `.app` | `<名称>.app/Contents/MacOS`（优先于便携 JAR 判定） | 壳通过 `APP_BUNDLE` 布局加载 `Contents/Resources/app/zeqi.jar`，注入 `ZEQI_DATA_DIR` 并清除父进程继承的数据库/日志覆盖，落盘于 `~/Library/Application Support/ZeQi/data/db/zeqi.db` | `~/Library/Application Support/ZeQi/data`（启动前校验落点绝不在 `.app` 包内；`HOME` 缺失或指向包内时拒绝启动后端，壳日志退至包外临时目录） |

`.app` 之所以必须改走用户目录：往已签名的 bundle 内部写入任何一个文件，都会作废签名密封，`codesign --verify --deep --strict` 报 `a sealed resource is missing or invalid`；而在 `.dmg` 里直接运行时 App Translocation 会让写入静默丢失。偏好文件（主题、关闭行为）、启动日志与后端数据目录共用 `platform::resolve_data_root()` 这同一个判定，不再各写一套。

同一个根目录判定也决定热更新落点：便携根布局在 `<exe 目录>` 原地事务替换并宣告 `ZEQI_UPDATER_PROTOCOL=1`；macOS `.app` 布局**严禁向 `.app` 包内写入**，改为在包外兄弟目录 `~/Library/Application Support/ZeQi/overlay` 执行版本化覆层热更新（同样校验 Ed25519 签名、启动前自动热备数据库、新覆层健康检查失败时自动降级回滚至 `.app` 内置版本，若发布包升级了 `min_mac_shell` 则自动提示下载新版 `.dmg`）。

## 6. Gatekeeper 与运行时路径

- 本仓库**不要求** Apple 商业开发者证书签名与公证。ad-hoc 签名的产物首次打开会遇 Gatekeeper 拦截，按需 `xattr -dr com.apple.quarantine <路径>`，或在 Finder 里右键「打开」。
- 从 Finder / LaunchServices 启动的进程**拿不到** nvm、Homebrew 注入的 PATH。任何依赖 `node` 的链路都必须自带运行时，不能指望 PATH 兜底。
- 同一份便携目录整包拷到 Mac 是危险动作：`data/` 里同时含 cookie 库与浏览器持久上下文，等于把另一台机器上铸的登录态放进指纹完全不同的浏览器。跨平台迁移请只拷需要的业务库文件。
