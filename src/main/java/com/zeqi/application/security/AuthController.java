package com.zeqi.application.security;

import com.zeqi.application.security.AuthLockService.AuthActionResult;
import com.zeqi.application.security.AuthLockService.AuthStatePersistenceException;
import com.zeqi.application.security.AuthLockService.AuthStatusDto;
import com.zeqi.application.security.AuthLockService.LoginOutcome;
import com.zeqi.application.security.AuthLockService.SetupOutcome;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全端统一 Web 访问密码锁管理与登录接口。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthLockService authLockService;

    public AuthController(AuthLockService authLockService) {
        this.authLockService = authLockService;
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status(HttpServletRequest request) {
        AuthStatusDto dto = authLockService.getStatus(request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", dto);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @PostMapping("/setup")
    public ResponseEntity<Map<String, Object>> setup(
            HttpServletRequest request,
            @RequestBody(required = false) SetupRequest req
    ) {
        if (!authLockService.isServerMode()) {
            LocalAccessGuard.requireLocalAccess(request, "桌面端仅允许在本机设置访问密码");
        }
        String password = req != null ? req.getPassword() : null;
        String setupToken = req != null ? req.getSetupToken() : null;
        boolean rememberMe = req == null || req.getRememberMe() == null || req.getRememberMe();
        String clientIp = authLockService.resolveClientIp(request);
        try {
            SetupOutcome outcome = authLockService.setupInitialPassword(password, rememberMe, setupToken, clientIp);
            if (outcome.lockedOut()) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("success", false);
                body.put("code", "AUTH_RATE_LIMITED");
                body.put("retryAfterSeconds", outcome.retryAfterSeconds());
                body.put("message", "初始化口令连续输错次数过多，请在 " + outcome.retryAfterSeconds() + " 秒后重试");
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .cacheControl(CacheControl.noStore())
                        .header(HttpHeaders.RETRY_AFTER, String.valueOf(outcome.retryAfterSeconds()))
                        .body(body);
            }
            if (outcome.invalidToken()) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("success", false);
                body.put("code", "INVALID_SETUP_TOKEN");
                body.put("remainingAttempts", outcome.remainingAttempts());
                body.put("message", outcome.remainingAttempts() > 0
                        ? "初始化口令不正确，请核对容器日志或 setup-token.txt（还可尝试 " + outcome.remainingAttempts() + " 次）"
                        : "初始化口令不正确");
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .cacheControl(CacheControl.noStore())
                        .body(body);
            }
            ResponseCookie cookie = authLockService.buildSessionCookie(outcome.sessionToken(), outcome.rememberMe(), request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", "访问密码已设置并解锁工作台");
            body.put("data", buildUnlockedStatus());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.SET_COOKIE, cookie.toString())
                    .body(body);
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (AuthStatePersistenceException e) {
            return persistenceError(e.getMessage());
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(
            HttpServletRequest request,
            @RequestBody(required = false) LoginRequest req
    ) {
        String password = req != null ? req.getPassword() : null;
        boolean rememberMe = req == null || req.getRememberMe() == null || req.getRememberMe();
        String clientIp = authLockService.resolveClientIp(request);

        LoginOutcome outcome = authLockService.login(password, rememberMe, clientIp);
        if (outcome.configCorrupted()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("code", "AUTH_CONFIG_CORRUPTED");
            body.put("configCorrupted", true);
            body.put("message", "访问密码配置文件已损坏或无法读取，请按界面指引在本地重置后重启");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .cacheControl(CacheControl.noStore())
                    .body(body);
        }
        if (outcome.setupRequired()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("code", "AUTH_SETUP_REQUIRED");
            body.put("setupRequired", true);
            body.put("message", "尚未设置访问密码，请先完成首次设置");
            return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).body(body);
        }
        if (outcome.lockedOut()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("code", "AUTH_RATE_LIMITED");
            body.put("retryAfterSeconds", outcome.retryAfterSeconds());
            body.put("message", "密码连续输错次数过多，请在 " + outcome.retryAfterSeconds() + " 秒后重试");
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(outcome.retryAfterSeconds()))
                    .body(body);
        }
        if (!outcome.success()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("code", "INVALID_PASSWORD");
            body.put("remainingAttempts", outcome.remainingAttempts());
            body.put("message", outcome.remainingAttempts() > 0
                    ? "访问密码不正确，还可尝试 " + outcome.remainingAttempts() + " 次"
                    : "访问密码不正确");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore()).body(body);
        }

        ResponseEntity.BodyBuilder resp = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if (outcome.sessionToken() != null) {
            ResponseCookie cookie = authLockService.buildSessionCookie(outcome.sessionToken(), outcome.rememberMe(), request);
            resp.header(HttpHeaders.SET_COOKIE, cookie.toString());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("message", "已解锁择栖工作台");
        body.put("data", buildUnlockedStatus());
        return resp.body(body);
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout(HttpServletRequest request) {
        if (!AuthLockService.CSRF_HEADER_VALUE.equals(request.getHeader(AuthLockService.CSRF_HEADER_NAME))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of("success", false, "message", "请求缺少安全校验头，请刷新页面后重试"));
        }
        authLockService.logoutCurrentSession(request);
        ResponseCookie clear = authLockService.buildClearSessionCookie(request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("message", "已锁定工作台");
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, clear.toString())
                .body(body);
    }

    @PostMapping("/logout-all")
    public ResponseEntity<Map<String, Object>> logoutAll(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "请先解锁后再执行下线全部设备");
        try {
            authLockService.logoutAllSessions();
            ResponseCookie clear = authLockService.buildClearSessionCookie(request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", "已下线全部登录设备，所有端需重新输入密码");
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.SET_COOKIE, clear.toString())
                    .body(body);
        } catch (AuthStatePersistenceException e) {
            return persistenceError(e.getMessage());
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/enable")
    public ResponseEntity<Map<String, Object>> enable(
            HttpServletRequest request,
            @RequestBody(required = false) SetupRequest req
    ) {
        LocalAccessGuard.requireLocalAccess(request, "仅允许在本机或已解锁会话开启访问密码锁");
        String password = req != null ? req.getPassword() : null;
        boolean rememberMe = req == null || req.getRememberMe() == null || req.getRememberMe();
        try {
            AuthActionResult result = authLockService.enableLock(password, rememberMe);
            ResponseCookie cookie = authLockService.buildSessionCookie(result.sessionToken(), result.rememberMe(), request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", "已开启访问密码锁，当前设备保持已解锁状态");
            body.put("data", buildUnlockedStatus());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.SET_COOKIE, cookie.toString())
                    .body(body);
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (AuthStatePersistenceException e) {
            return persistenceError(e.getMessage());
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/disable")
    public ResponseEntity<Map<String, Object>> disable(
            HttpServletRequest request,
            @RequestBody(required = false) DisableRequest req
    ) {
        LocalAccessGuard.requireLocalAccess(request, "请先解锁后再关闭访问密码锁");
        String currentPassword = req != null ? req.getCurrentPassword() : null;
        try {
            authLockService.disableLock(currentPassword);
            ResponseCookie clear = authLockService.buildClearSessionCookie(request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", "已关闭访问密码锁");
            body.put("data", authLockService.getStatus(request));
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.SET_COOKIE, clear.toString())
                    .body(body);
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (AuthStatePersistenceException e) {
            return persistenceError(e.getMessage());
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/change-password")
    public ResponseEntity<Map<String, Object>> changePassword(
            HttpServletRequest request,
            @RequestBody(required = false) ChangePasswordRequest req
    ) {
        LocalAccessGuard.requireLocalAccess(request, "请先解锁后再修改访问密码");
        String currentPassword = req != null ? req.getCurrentPassword() : null;
        String newPassword = req != null ? req.getNewPassword() : null;
        boolean rememberMe = (req != null && req.getRememberMe() != null)
                ? req.getRememberMe()
                : authLockService.resolveCurrentSessionRememberMe(request, false);
        try {
            AuthActionResult result = authLockService.changePassword(currentPassword, newPassword, rememberMe);
            ResponseCookie cookie = authLockService.buildSessionCookie(result.sessionToken(), result.rememberMe(), request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", "密码已更新，其他已登录设备将需要重新验证");
            body.put("data", buildUnlockedStatus());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.SET_COOKIE, cookie.toString())
                    .body(body);
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (AuthStatePersistenceException e) {
            return persistenceError(e.getMessage());
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    private AuthStatusDto buildUnlockedStatus() {
        return authLockService.getStatusAssumingAuthenticated();
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String message) {
        return ResponseEntity.badRequest()
                .cacheControl(CacheControl.noStore())
                .body(Map.of("success", false, "message", message != null ? message : "请求参数无效"));
    }

    private static ResponseEntity<Map<String, Object>> persistenceError(String message) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .cacheControl(CacheControl.noStore())
                .body(Map.of(
                        "success", false,
                        "code", "AUTH_PERSIST_FAILED",
                        "message", message != null ? message : "保存访问密码配置失败，请检查数据目录写入权限"
                ));
    }

    @Data
    public static class SetupRequest {
        private String password;
        private Boolean rememberMe;
        private String setupToken;
    }

    @Data
    public static class LoginRequest {
        private String password;
        private Boolean rememberMe;
    }

    @Data
    public static class DisableRequest {
        private String currentPassword;
    }

    @Data
    public static class ChangePasswordRequest {
        private String currentPassword;
        private String newPassword;
        private Boolean rememberMe;
    }
}
