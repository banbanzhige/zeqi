package com.zeqi.application.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 择栖（ZeQi）统一运行时路径、运行模式与浏览器行为配置。
 * <p>
 * 同一套后端代码同时支撑三种形态：
 * <ul>
 *     <li>{@link RunMode#DEV}：本地开发运行（默认兼容现有 ./db、./browser-data、./data/boss/resume、./target/logs）</li>
 *     <li>{@link RunMode#DESKTOP}：Tauri 2 等桌面壳托管运行（所有用户数据收敛到 ZEQI_DATA_DIR，窗口由桌面壳负责）</li>
 *     <li>{@link RunMode#SERVER}：NAS / Docker 无头常驻服务（单卷挂载 ZEQI_DATA_DIR，不弹本地浏览器窗口）</li>
 * </ul>
 */
@Data
@Component
@ConfigurationProperties(prefix = "zeqi")
public class ZeQiRuntimeProperties {

    public enum RunMode {
        DEV,
        DESKTOP,
        SERVER;

        public static RunMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return DEV;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "desktop", "tauri" -> DESKTOP;
                case "server", "nas", "docker", "headless" -> SERVER;
                default -> DEV;
            };
        }
    }

    /** 运行模式：dev | desktop | server */
    private String runMode = "dev";

    /**
     * 统一用户数据根目录（对应环境变量 ZEQI_DATA_DIR）。
     * 留空时保持开发态默认目录布局，避免破坏现有本地数据。
     */
    private String dataDir = "";

    /**
     * 便携运行时根目录（对应环境变量 ZEQI_RUNTIME_DIR），
     * 约定子目录：jre/、node/、patchright-driver/、chrome/。
     */
    private String runtimeDir = "";

    /**
     * 可选覆层 Patchright 驱动目录（对应环境变量 ZEQI_PATCHRIGHT_DRIVER_DIR）。
     * macOS 覆层热更激活时由桌面壳注入，优先级高于 .app 内默认驱动；JRE 与 Node 仍严格从 runtimeDir 启动。
     */
    private String patchrightDriverDir = "";

    private BrowserProperties browser = new BrowserProperties();

    private RemoteBrowserProperties remoteBrowser = new RemoteBrowserProperties();

    private StaticServerProperties staticServer = new StaticServerProperties();

    private UpdateProperties update = new UpdateProperties();

    private AuthProperties auth = new AuthProperties();

    private PresenceProperties presence = new PresenceProperties();

    @Data
    public static class BrowserProperties {
        /** 显式指定的浏览器可执行文件路径（最高优先级） */
        private String executable = "";

        /** DEV 模式下主界面窗口是否优先以 Chrome/Edge --app= 独立无地址栏窗口打开 */
        private boolean uiAppWindow = true;

        /** DEV 模式下应用就绪后是否自动打开主界面（DESKTOP / SERVER 模式下强制跳过） */
        private boolean autoOpenUi = true;

        /** 是否在应用启动时即拉起抓岗自动化浏览器（默认 false，改为按需懒启动） */
        private boolean eagerInit = false;

        /**
         * 显式兜底开关：是否关闭 Chromium 原生沙箱（对应环境变量 ZEQI_BROWSER_NO_SANDBOX）。
         * 默认 false 保留原生沙箱；仅在极少数禁止 seccomp:unconfined 的封闭 NAS 面板下按需开启。
         */
        private boolean noSandbox = false;
    }

    @Data
    public static class RemoteBrowserProperties {
        /** 是否启用容器内认证远程浏览器画布（仅 SERVER 模式且显式开启时生效） */
        private boolean enabled = false;

        /** 本机回环 x11vnc 监听地址（严禁对外暴露） */
        private String vncHost = "127.0.0.1";

        /** 本机回环 x11vnc 监听端口 */
        private int vncPort = 5900;

        /** 本机回环 websockify 监听地址（严禁对外暴露） */
        private String websockifyHost = "127.0.0.1";

        /** 本机回环 websockify 监听端口 */
        private int websockifyPort = 6080;

        /** Xvfb 虚拟显示编号 */
        private String display = ":99";

        /** Xvfb 分辨率配置 */
        private String screenResolution = "1366x860x24";

        /** 容器内 noVNC 静态资源根目录 */
        private String novncDir = "/usr/share/novnc";

        /** 无操作自动停止投屏（x11vnc + websockify）的空闲分钟数，不中断 Xvfb 与抓岗浏览器 */
        private int idleTimeoutMinutes = 15;
    }

    @Data
    public static class StaticServerProperties {
        /** 是否额外监听 6866 端口提供静态页（默认 false，统一走 9527 单端口） */
        private boolean extraPortEnabled = false;
    }

    @Data
    public static class UpdateProperties {
        /** 是否启用内置版本检查与自更新接口 */
        private boolean enabled = true;

        /** 启动后是否延迟静默检查更新（默认 true，6 小时节流且失败不打扰） */
        private boolean autoCheck = true;

        /** 静默检查最小间隔（小时） */
        private int checkIntervalHours = 6;

        /** 更新清单固定入口（默认 GitHub Releases latest） */
        private String manifestUrl = "https://github.com/banbanzhige/zeqi/releases/latest/download/update-manifest.json";

        /** 更新清单 Ed25519 签名固定入口 */
        private String manifestSigUrl = "https://github.com/banbanzhige/zeqi/releases/latest/download/update-manifest.json.sig";

        /** 可选备用清单镜像前缀列表（用于国内加速回退） */
        private List<String> manifestMirrors = new ArrayList<>();

        /** 由桌面壳通过 ZEQI_SHELL_VERSION 注入的当前 ZeQi.exe 外壳版本 */
        private String shellVersion = "";

        /** 由支持停机交接的桌面壳注入。缺失时只提供检查和手动下载。 */
        private int updaterProtocol;

        /** 热更新模式（对应 ZEQI_UPDATE_MODE：portable | overlay | 空）。 */
        private String mode = "";

        /** macOS 包外版本化覆层根目录（对应 ZEQI_OVERLAY_DIR）。 */
        private String overlayDir = "";

        /** macOS 覆层激活时的当前运行版本目录（对应 ZEQI_ACTIVE_APP_DIR，用于组件哈希基线比对）。 */
        private String activeAppDir = "";
    }

    @Data
    public static class AuthProperties {
        /**
         * 访问密码锁模式（对应 ZEQI_AUTH_MODE）：
         * 留空/auto：SERVER 模式默认强制开启，DEV/DESKTOP 默认关闭（可在界面手动开启）；
         * required/on：任意模式强制开启；
         * off/disabled：显式关闭内置密码锁（用于前置反代自管鉴权）。
         */
        private String mode = "";

        /** 启动期预置/覆写访问密码（对应 ZEQI_ACCESS_PASSWORD，配合指纹仅在变化时生效） */
        private String accessPassword = "";

        /** 启动期重置访问密码开关（对应 ZEQI_RESET_PASSWORD=true） */
        private boolean resetPassword = false;

        /** 是否信任反向代理转发的 X-Forwarded-For 作为限流来源 IP（对应 ZEQI_TRUST_PROXY） */
        private boolean trustProxy = false;

        /** 勾选「免重复输入」时的会话有效期（天，默认 7 天） */
        private int sessionTtlDays = 7;
    }

    @Data
    public static class PresenceProperties {
        /** 是否启用在线状态模块 */
        private boolean enabled = true;

        /** 默认采集端点（HTTPS 自定义域名，可被 ZEQI_PRESENCE_ENDPOINT 或 Ed25519 签名清单覆写） */
        private String endpoint = "https://zeqi-presence.88888115.xyz";

        /** 心跳基准间隔（分钟，实际发送带 ±30s 随机抖动） */
        private int heartbeatIntervalMinutes = 15;

        /** TCP+TLS 建连超时（毫秒） */
        private int connectTimeoutMillis = 2000;

        /** 单次心跳请求总超时（毫秒） */
        private int timeoutMillis = 3000;

        /** 优雅停机发送离场通知的硬超时（毫秒） */
        private int leaveTimeoutMillis = 600;

        /** DEV 开发运行模式默认跳过真实外发，避免调试期污染统计 */
        private boolean allowInDevMode = false;
    }

    public RunMode getResolvedRunMode() {
        return RunMode.parse(runMode);
    }

    public boolean isRemoteBrowserActive() {
        return getResolvedRunMode() == RunMode.SERVER
                && remoteBrowser != null
                && remoteBrowser.isEnabled();
    }

    public boolean hasExplicitDataDir() {
        return dataDir != null && !dataDir.isBlank();
    }

    public Path resolveWorkDir() {
        return Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    public Path resolveDataRoot() {
        if (hasExplicitDataDir()) {
            return Paths.get(dataDir.trim()).toAbsolutePath().normalize();
        }
        return resolveWorkDir();
    }

    /** 首次安装的默认 Chromium 资料目录，也是旧版所有内核共用的资料目录。 */
    public Path resolveBrowserDataDir() {
        return resolveDataRoot().resolve("browser-data").toAbsolutePath().normalize();
    }

    /** 内核默认目录。运行中的目录还取决于旧资料目录的内核归属。 */
    public Path resolveBrowserDataDir(com.zeqi.worker.manager.BrowserLauncherResolver.BrowserSource source) {
        String dirName = source != null
                ? source.getProfileDirName()
                : com.zeqi.worker.manager.BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME.getProfileDirName();
        return resolveDataRoot().resolve(dirName).toAbsolutePath().normalize();
    }

    /** DEV 模式 --app= 主界面独立窗口的专用轻量 profile（与抓岗 browser-data 严格隔离，避免锁冲突） */
    public Path resolveUiBrowserProfileDir() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("ui-profile").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("browser-ui-data").toAbsolutePath().normalize();
    }

    /** Boss 上传图片简历存储目录 */
    public Path resolveBossResumeDir() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("boss").resolve("resume").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("data").resolve("boss").resolve("resume").toAbsolutePath().normalize();
    }

    /** 用户上传简历母版存储根目录（与 Boss 图片简历目录同级隔离，不进 JAR） */
    public Path resolveResumeDir() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("resumes").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("data").resolve("resumes").toAbsolutePath().normalize();
    }

    /** 一手情报粘贴/上传截图本地存储目录 */
    public Path resolveIntelImageDir() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("intel-images").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("data").resolve("intel-images").toAbsolutePath().normalize();
    }

    /** SQLite 数据库文件路径 */
    public Path resolveDbFile() {
        return resolveDataRoot().resolve("db").resolve("zeqi.db").toAbsolutePath().normalize();
    }

    /** 日志文件路径 */
    public Path resolveLogFile() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("logs").resolve("zeqi.log").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("target").resolve("logs").resolve("zeqi.log").toAbsolutePath().normalize();
    }

    /** 桌面壳启动日志路径（仅 Tauri 桌面壳存在，开发态/脚本/Docker 下按存在性可选读取） */
    public Path resolveLauncherLogFile() {
        Path logParent = resolveLogFile().getParent();
        if (logParent != null) {
            return logParent.resolve("launcher.log").toAbsolutePath().normalize();
        }
        return resolveDataRoot().resolve("logs").resolve("launcher.log").toAbsolutePath().normalize();
    }

    /** 访问密码锁独立配置与哈希凭证路径（与 SQLite 业务库解耦，支持本地直接删除无损重置） */
    public Path resolveAuthLockFile() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("auth-lock.json").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("data").resolve("auth-lock.json").toAbsolutePath().normalize();
    }

    /** 访问密码锁持久化会话哈希表路径（仅存 Token SHA-256，重启不掉 7 天登录态） */
    public Path resolveAuthSessionsFile() {
        Path parent = resolveAuthLockFile().getParent();
        return (parent != null ? parent : resolveDataRoot()).resolve(".auth-sessions.json").toAbsolutePath().normalize();
    }

    /** 本地零命令行重置密码触发文件路径（启动读取生效后自动删除，不留明文） */
    public Path resolveAuthResetFile() {
        Path parent = resolveAuthLockFile().getParent();
        return (parent != null ? parent : resolveDataRoot()).resolve("reset-password.txt").toAbsolutePath().normalize();
    }

    /** 服务端首次设密一次性初始化口令文件路径（仅 SERVER 待设密态存在，设密完成后自动销毁） */
    public Path resolveAuthSetupTokenFile() {
        Path parent = resolveAuthLockFile().getParent();
        return (parent != null ? parent : resolveDataRoot()).resolve("setup-token.txt").toAbsolutePath().normalize();
    }

    /** 本地 MCP Server 独立配置与哈希令牌路径（与 SQLite 业务库解耦，不入模板库，删除即可本地无损重置） */
    public Path resolveMcpConfigFile() {
        Path parent = resolveAuthLockFile().getParent();
        return (parent != null ? parent : resolveDataRoot()).resolve("mcp-server.json").toAbsolutePath().normalize();
    }

    /**
     * 解析显式覆层 Patchright 驱动目录（对应 ZEQI_PATCHRIGHT_DRIVER_DIR）。
     */
    public Path resolvePatchrightDriverOverride() {
        if (patchrightDriverDir == null || patchrightDriverDir.isBlank()) {
            return null;
        }
        return Paths.get(patchrightDriverDir.trim()).toAbsolutePath().normalize();
    }

    /**
     * 按优先级返回便携运行时根目录候选列表：
     * 1. 显式配置的 zeqi.runtime-dir / ZEQI_RUNTIME_DIR
     * 2. 工作目录下的 ./runtime
     * 3. 工作目录父目录下的 ../runtime（适配 ZeQi/app/zeqi.jar 布局）
     */
    public List<Path> resolveRuntimeDirCandidates() {
        Set<Path> candidates = new LinkedHashSet<>();
        if (runtimeDir != null && !runtimeDir.isBlank()) {
            candidates.add(Paths.get(runtimeDir.trim()).toAbsolutePath().normalize());
        }
        Path workDir = resolveWorkDir();
        candidates.add(workDir.resolve("runtime").normalize());
        Path parent = workDir.getParent();
        if (parent != null) {
            candidates.add(parent.resolve("runtime").normalize());
        }
        return new ArrayList<>(candidates);
    }
}
