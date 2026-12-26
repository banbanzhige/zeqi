package com.zeqi.application.remotebrowser;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.AccessAuthFilter;
import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import com.zeqi.worker.manager.PlaywrightManager;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 容器单端口 9527 认证远程扫码画布控制器：
 * <ul>
 *     <li>{@code GET /api/remote-browser/status}：返回远程画布可用性、投屏状态、内置浏览器待命状态与沙箱信息（全模式安全可读）；</li>
 *     <li>{@code POST /api/remote-browser/launch-browser}：在远程画布空白待命态下按需拉起择栖专用浏览器窗口（打开引导页，不触碰招聘平台）；</li>
 *     <li>{@code POST /api/remote-browser/stop-stream}：手动停止投屏进程（不影响后台抓岗）；</li>
 *     <li>{@code GET /remote-browser/**}：严格规范化路径并防穿越的 noVNC 静态资源代理（由 {@code AccessAuthFilter} 统一鉴权）。</li>
 * </ul>
 */
@Slf4j
@RestController
public class RemoteBrowserController {

    static final String NOVNC_CSP =
            "frame-ancestors 'self'; connect-src 'self'; object-src 'none'; base-uri 'none'";

    private final ZeQiRuntimeProperties runtimeProperties;
    private final RemoteBrowserProcessManager processManager;
    private final ObjectProvider<PlaywrightManager> playwrightManagerProvider;

    @Autowired
    public RemoteBrowserController(
            ZeQiRuntimeProperties runtimeProperties,
            RemoteBrowserProcessManager processManager,
            ObjectProvider<PlaywrightManager> playwrightManagerProvider
    ) {
        this.runtimeProperties = runtimeProperties;
        this.processManager = processManager;
        this.playwrightManagerProvider = playwrightManagerProvider;
    }

    RemoteBrowserController(
            ZeQiRuntimeProperties runtimeProperties,
            RemoteBrowserProcessManager processManager
    ) {
        this(runtimeProperties, processManager, null);
    }

    @GetMapping("/api/remote-browser/status")
    public ResponseEntity<Map<String, Object>> status() {
        Map<String, Object> snapshot = new LinkedHashMap<>(processManager.getStatusSnapshot());
        snapshot.put("browserRunning", isControlledBrowserRunning());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(snapshot);
    }

    @PostMapping("/api/remote-browser/launch-browser")
    public ResponseEntity<Map<String, Object>> launchBrowser(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "打开远程浏览器窗口仅允许已认证会话或本机访问");
        if (!runtimeProperties.isRemoteBrowserActive()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "success", false,
                    "message", "当前未启用远程浏览器画布"
            ));
        }
        if (!processManager.isAvailable()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                    "success", false,
                    "message", "远程画布虚拟显示服务当前未就绪，请检查容器日志或重启容器"
            ));
        }
        PlaywrightManager pm = resolvePlaywrightManager();
        if (pm == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                    "success", false,
                    "message", "浏览器管理器尚未就绪，请稍后重试"
            ));
        }
        try {
            pm.ensureBrowserContextReady();
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of(
                            "success", true,
                            "browserRunning", isControlledBrowserRunning(),
                            "message", "已打开择栖专用浏览器窗口"
                    ));
        } catch (Exception e) {
            log.warn("远程画布一键拉起内置浏览器失败: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of(
                            "success", false,
                            "browserRunning", isControlledBrowserRunning(),
                            "message", UserFriendlyErrorTranslator.translate(e, "打开容器内置浏览器失败，请检查容器内存与日志后重试")
                    ));
        }
    }

    private PlaywrightManager resolvePlaywrightManager() {
        return playwrightManagerProvider != null ? playwrightManagerProvider.getIfAvailable() : null;
    }

    private boolean isControlledBrowserRunning() {
        PlaywrightManager pm = resolvePlaywrightManager();
        return pm != null && pm.getActiveBrowserSession() != null;
    }

    @PostMapping("/api/remote-browser/stop-stream")
    public ResponseEntity<Map<String, Object>> stopStream(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "停止远程画布投屏仅允许已认证会话或本机访问");
        if (!runtimeProperties.isRemoteBrowserActive()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "success", false,
                    "message", "当前未启用远程浏览器画布"
            ));
        }
        processManager.stopStreamingNow();
        return ResponseEntity.ok(Map.of(
                "success", true,
                "streamingActive", false,
                "message", "已停止远程画布投屏进程（不影响后台抓岗任务）"
        ));
    }

    @GetMapping({"/remote-browser", "/remote-browser/", "/remote-browser/**"})
    public ResponseEntity<Resource> serveNovncAsset(HttpServletRequest request) {
        if (!runtimeProperties.isRemoteBrowserActive()) {
            return ResponseEntity.notFound().build();
        }
        Path novncRoot = processManager.resolveNovncRoot();
        if (!Files.isDirectory(novncRoot)) {
            return ResponseEntity.notFound().build();
        }

        String rawUri = request.getRequestURI() != null ? request.getRequestURI() : "";
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && rawUri.startsWith(contextPath)) {
            rawUri = rawUri.substring(contextPath.length());
        }
        if (containsUnsafeTraversal(rawUri)) {
            log.warn("拦截疑似路径穿越请求: uri={}", sanitizeForLog(rawUri));
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }

        // 严禁对未严格匹配 /remote-browser 前缀的畸形/编码/双斜杠路径静默回退到 vnc.html
        if (!"/remote-browser".equals(rawUri) && !rawUri.startsWith("/remote-browser/")) {
            log.warn("拦截非规范远程画布路径: uri={}", sanitizeForLog(rawUri));
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }

        String canonical = AccessAuthFilter.canonicalizePath(rawUri);
        if (!"/remote-browser".equals(canonical) && !canonical.startsWith("/remote-browser/")) {
            log.warn("拦截规范化后越界远程画布路径: uri={}", sanitizeForLog(rawUri));
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }

        String subPath = canonical.substring("/remote-browser".length());
        while (subPath.startsWith("/")) {
            subPath = subPath.substring(1);
        }
        if (subPath.isEmpty() || "viewer.html".equals(subPath)) {
            subPath = "vnc.html";
        }

        Path resolved = resolveSafeAssetPath(novncRoot, subPath);
        if (resolved == null) {
            log.warn("拦截非法远程画布静态资源路径: subPath={}", sanitizeForLog(subPath));
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!Files.isRegularFile(resolved) || !Files.isReadable(resolved)) {
            return ResponseEntity.notFound().build();
        }

        MediaType mediaType = detectMediaType(resolved.getFileName().toString());
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .contentType(mediaType)
                .header("X-Frame-Options", "SAMEORIGIN")
                .header("Content-Security-Policy", NOVNC_CSP)
                .header("X-Content-Type-Options", "nosniff");

        if (MediaType.TEXT_HTML.equals(mediaType)) {
            builder.cacheControl(CacheControl.noStore());
        } else {
            builder.header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600");
        }
        return builder.body(new FileSystemResource(resolved));
    }

    static boolean containsUnsafeTraversal(String rawUri) {
        if (rawUri == null) {
            return true;
        }
        String lower = rawUri.toLowerCase(Locale.ROOT);
        return rawUri.indexOf('\0') >= 0
                || rawUri.indexOf('\\') >= 0
                || rawUri.indexOf(';') >= 0
                || rawUri.contains("..")
                || rawUri.contains("//")
                || lower.contains("%2e")
                || lower.contains("%2f")
                || lower.contains("%5c")
                || lower.contains("%3b")
                || lower.contains("%00");
    }

    static Path resolveSafeAssetPath(Path novncRoot, String relativeSubPath) {
        if (novncRoot == null || relativeSubPath == null || relativeSubPath.isBlank()) {
            return null;
        }
        if (containsUnsafeTraversal(relativeSubPath) || relativeSubPath.startsWith("/")) {
            return null;
        }
        try {
            Path realRoot = novncRoot.toRealPath();
            Path candidate = realRoot.resolve(relativeSubPath).normalize();
            if (!candidate.startsWith(realRoot)) {
                return null;
            }
            if (Files.exists(candidate)) {
                Path realCandidate = candidate.toRealPath();
                if (!realCandidate.startsWith(realRoot)) {
                    return null;
                }
                return realCandidate;
            }
            return candidate;
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    private static String sanitizeForLog(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(value.length(), 160));
        int limit = Math.min(value.length(), 160);
        for (int i = 0; i < limit; i++) {
            char c = value.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? '_' : c);
        }
        return sb.toString();
    }

    private static MediaType detectMediaType(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            return MediaType.TEXT_HTML;
        }
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) {
            return MediaType.valueOf("application/javascript;charset=UTF-8");
        }
        if (lower.endsWith(".css")) {
            return MediaType.valueOf("text/css;charset=UTF-8");
        }
        if (lower.endsWith(".svg")) {
            return MediaType.valueOf("image/svg+xml");
        }
        if (lower.endsWith(".png")) {
            return MediaType.IMAGE_PNG;
        }
        if (lower.endsWith(".ico")) {
            return MediaType.valueOf("image/x-icon");
        }
        if (lower.endsWith(".json")) {
            return MediaType.APPLICATION_JSON;
        }
        if (lower.endsWith(".woff2")) {
            return MediaType.valueOf("font/woff2");
        }
        if (lower.endsWith(".woff")) {
            return MediaType.valueOf("font/woff");
        }
        if (lower.endsWith(".ttf")) {
            return MediaType.valueOf("font/ttf");
        }
        if (lower.endsWith(".mp3")) {
            return MediaType.valueOf("audio/mpeg");
        }
        if (lower.endsWith(".oga") || lower.endsWith(".ogg")) {
            return MediaType.valueOf("audio/ogg");
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }
}
