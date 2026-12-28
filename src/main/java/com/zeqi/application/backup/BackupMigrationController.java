package com.zeqi.application.backup;

import com.zeqi.application.backup.BackupModels.BackupOverviewDto;
import com.zeqi.application.backup.BackupModels.RestoreApplyDto;
import com.zeqi.application.backup.BackupModels.RestoreInspectDto;
import com.zeqi.application.security.LocalAccessGuard;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局一键数据备份与跨端迁徙包控制器（Issue #26 / T-34）。
 * <p>
 * 遵循统一访问守卫（{@link LocalAccessGuard#requireLocalAccess} + {@code AccessAuthFilter}）：
 * 桌面端仅允许本机回环访问，NAS / Docker 服务端需通过 Web 访问密码锁解锁后方可导出与恢复。
 */
@Slf4j
@RestController
@RequestMapping("/api/backup")
@RequiredArgsConstructor
public class BackupMigrationController {

    private static final String ACCESS_DENIED_MSG = "数据备份与恢复仅允许本机或已通过访问密码锁解锁的会话访问";

    private final BackupMigrationService backupService;

    @GetMapping("/overview")
    public ResponseEntity<BackupOverviewDto> overview(HttpServletRequest request) throws IOException {
        LocalAccessGuard.requireLocalAccess(request, ACCESS_DENIED_MSG);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(backupService.getOverview());
    }

    /**
     * 导出跨端迁徙包（默认 includeSecrets=false 安全脱敏，不含 API Key、推送密钥与登录态）。
     * 使用 POST 配合自定义头触发 CSRF 校验，防止恶意页面跨站诱导下载。
     */
    @PostMapping("/export")
    public ResponseEntity<StreamingResponseBody> exportBackup(
            @RequestParam(name = "includeSecrets", defaultValue = "false") boolean includeSecrets,
            HttpServletRequest request
    ) throws IOException {
        LocalAccessGuard.requireLocalAccess(request, ACCESS_DENIED_MSG);
        BackupMigrationService.ExportedZip exported = backupService.exportBackup(includeSecrets);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.setContentLength(exported.sizeBytes());
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(exported.fileName(), StandardCharsets.UTF_8)
                .build());
        headers.setCacheControl(CacheControl.noStore());
        headers.set("X-ZeQi-Backup-Include-Secrets", String.valueOf(includeSecrets));
        headers.set("X-ZeQi-Backup-File-Count", String.valueOf(exported.manifest().getFiles().size()));

        StreamingResponseBody body = outputStream -> {
            try (InputStream in = Files.newInputStream(exported.tempFile())) {
                in.transferTo(outputStream);
                outputStream.flush();
            } finally {
                try {
                    Files.deleteIfExists(exported.tempFile());
                } catch (IOException ignored) {
                }
            }
        };
        return ResponseEntity.ok().headers(headers).body(body);
    }

    /**
     * 第 1 步（只读预检）：支持原始二进制流（application/zip / application/octet-stream，不受 10MB 简历表单限制）
     * 以及常规 multipart/form-data 上传，返回校验摘要与短时预检令牌。
     */
    @PostMapping("/inspect")
    public ResponseEntity<?> inspectBackup(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, ACCESS_DENIED_MSG);
        try {
            RestoreInspectDto dto;
            if (request instanceof MultipartHttpServletRequest multipartRequest) {
                MultipartFile file = multipartRequest.getFile("file");
                if (file == null || file.isEmpty()) {
                    return badRequest("请选择有效的 .zip 备份文件");
                }
                try (InputStream in = file.getInputStream()) {
                    dto = backupService.inspectBackup(in);
                }
            } else {
                try (InputStream in = request.getInputStream()) {
                    dto = backupService.inspectBackup(in);
                }
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(dto);
        } catch (IllegalArgumentException | IOException e) {
            log.warn("备份包预检未通过: {}", e.getMessage());
            return badRequest(e.getMessage());
        }
    }

    /**
     * 第 2 步（二次确认恢复）：凭预检令牌执行冻结互斥、自动留存回滚副本与原子切换。
     */
    @PostMapping("/restore")
    public ResponseEntity<?> applyRestore(
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request
    ) {
        LocalAccessGuard.requireLocalAccess(request, ACCESS_DENIED_MSG);
        String inspectToken = body != null && body.get("inspectToken") != null
                ? String.valueOf(body.get("inspectToken")).trim()
                : "";
        boolean confirmed = body != null && Boolean.TRUE.equals(body.get("confirmed"));
        if (!confirmed) {
            return badRequest("请先勾选或确认覆盖当前数据后再执行恢复");
        }
        try {
            RestoreApplyDto result = backupService.applyRestore(inspectToken);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(result);
        } catch (BackupMigrationService.BusyTaskException e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("busy", true);
            err.put("message", e.getMessage());
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .cacheControl(CacheControl.noStore())
                    .body(err);
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (BackupMigrationService.RestoreFailedAndRolledBackException e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("rolledBack", true);
            err.put("message", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .cacheControl(CacheControl.noStore())
                    .body(err);
        } catch (IOException e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("rolledBack", false);
            err.put("message", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .cacheControl(CacheControl.noStore())
                    .body(err);
        }
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("success", false);
        err.put("message", (message != null && !message.isBlank()) ? message : "请求参数或备份文件无效");
        return ResponseEntity.badRequest()
                .cacheControl(CacheControl.noStore())
                .body(err);
    }
}
