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
| 需登录四平台采集（Boss / 智联 / 猎聘 / 51job） | **默认硬失败**，见「采集链路为什么起不来」 |
| `.app` / `.dmg` 打包 | 由另一条 PR 负责，本文不涉及 |

> 因此对外表述只能是「macOS 可源码运行、桌面壳可构建」，不能写成「支持 macOS 采集」。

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
./gradlew bootRun                                 # 默认监听 http://127.0.0.1:9527
```

- 端口被占：`lsof -nP -iTCP:9527 -sTCP:LISTEN` 先看是谁占的。开发态与桌面壳会抢同一个端口，二选一。
- 前端热更新：`front/` 下 `corepack pnpm dev`；要重新生成后端内置的静态页，回到根目录跑 `./gradlew buildFrontend -PrebuildFrontend`。
- 后端全量单测：`./gradlew test -x buildFrontend --no-daemon`。
- Mac 上这条命令原本有 6 条红，全在 `UpdateSystemTest` 一类，与采集链路无关：`$TMPDIR` 落在 `/var -> /private/var` 之下，而 `UpdatePaths.checked()` 对任何符号链接祖先一律抛 `拒绝更新路径中的重解析点`。本 PR 用自定义 `TempDirFactory`（该测试类内的 `RealPathTempDir`）让夹具根先取真实路径，把夹具与产品守卫分开。

## 3. 采集链路为什么起不来

这不是 Mac 上「没适配」，而是三件事叠在一起，按发生顺序：

1. **驱动缺失只 warn，不降级**。`PlaywrightManager` 找不到 patchright driver 时仅记日志、不会置 `playwright.cli.dir`，随后的 node 解析以它为前提，于是走到无参 `Playwright.create()`；
2. **没有兜底**。`build.gradle.kts` 在两个平台都排除了 `driver-bundle`（为了省体积），Windows 靠打包脚本内置 driver，Mac 缺这一环 → 直接抛 `Failed to create driver`；
3. **`BrowserLauncherResolver` 里 Mac 的系统 Chrome 候选根本没轮到执行**——它在 driver 层之前就死了。

即便手工补上 `runtime/patchright-driver/package/cli.js`（注意是 `package/` 这一层，Java 侧按这个层级找），起的是**宿主 Chrome**，其版本随浏览器自动升级漂移；Windows 打包期会用 `browsers.json` 的 Chromium 主版本做硬校验并拒绝不匹配，Mac 目前没有这一步。所以 Mac 上「浏览器能起」≠「跑的是与 patchright 配对的那个构建」，故障不可复现，不宜拿真实账号做采集验证。

## 4. 桌面壳

```bash
cd desktop/src-tauri
cargo test --offline
cargo build --release
```

- `cargo test` 的前提取决于 `generate_context!` 只在全 crate 展开一次：Mac 上每次展开都会定义同名 `_EMBED_INFO_PLIST`，两处展开在**编译期**就报重复定义，而 `cargo build` 只涉及一处展开，所以这个坑平时不显形。
- 更新器单测的夹具根需要先 canonicalize：macOS 的 `$TMPDIR` 落在 `/var -> /private/var` 之下，而更新器的路径守卫会拒绝任何符号链接祖先。
- 仓库**不是** rustfmt-clean，请不要顺手跑 `cargo fmt`，那会带出一大片无关 diff。

## 5. 偏好文件与数据目录落点

| 布局 | 判定依据 | 数据 / 偏好目录 |
| --- | --- | --- |
| 便携分发 | `<exe 目录>/app/zeqi.jar` 存在 | 便携根下的 `data/` |
| macOS `.app`（且 `HOME` 可读） | `<名称>.app/Contents/MacOS` | `~/Library/Application Support/ZeQi/data` |
| 开发态（仓库内产物） | 以上都不满足 | 可执行文件同级的 `data/`（行为沿用旧版） |

`.app` 之所以必须改走用户目录：往已签名的 bundle 内部写入任何一个文件，都会作废签名密封，`codesign --verify --deep --strict` 报 `a sealed resource is missing or invalid`；而在 `.dmg` 里直接运行时 App Translocation 会让写入静默丢失。偏好文件（主题、关闭行为）与后端数据目录保持同源，换机迁移和「打开数据目录」才指向同一个地方。

## 6. Gatekeeper 与运行时路径

- 本仓库**不要求** Apple 商业开发者证书签名与公证。ad-hoc 签名的产物首次打开会遇 Gatekeeper 拦截，按需 `xattr -dr com.apple.quarantine <路径>`，或在 Finder 里右键「打开」。
- 从 Finder / LaunchServices 启动的进程**拿不到** nvm、Homebrew 注入的 PATH。任何依赖 `node` 的链路都必须自带运行时，不能指望 PATH 兜底。
- 同一份便携目录整包拷到 Mac 是危险动作：`data/` 里同时含 cookie 库与浏览器持久上下文，等于把另一台机器上铸的登录态放进指纹完全不同的浏览器。跨平台迁移请只拷需要的业务库文件。
