package com.zeqi.application.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zeqi.application.backup.BackupModels.SanitizedSummary;
import com.zeqi.application.backup.BackupModels.TableRowSummary;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 迁徙包 SQLite 快照脱敏与完整性校验器。
 * <p>
 * 仅对临时导出的副本库执行脱敏与 {@code VACUUM} 擦除空闲页，绝不触碰运行中的源库。
 */
final class BackupDatabaseSanitizer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 默认脱敏时必须清空的 config 表显式敏感键 */
    private static final Set<String> SECRET_CONFIG_KEYS = Set.of(
            "API_KEY",
            "API_KEY_MASKED",
            "WEB_SEARCH_API_KEY",
            "AMAP_WEB_KEY",
            "HOOK_URL",
            "WEBHOOK",
            "CUSTOM_WEBHOOK",
            "GENERIC_WEBHOOK"
    );

    /** 跨端迁徙导出时需清空的本机强绑定路径键（换机/跨系统后必然失效） */
    private static final Set<String> MACHINE_LOCAL_CONFIG_KEYS = Set.of(
            "BROWSER_CUSTOM_PATH"
    );

    /** 默认脱敏时需剥离 user:pass@ 凭据的代理配置键 */
    private static final Set<String> PROXY_CONFIG_KEYS = Set.of(
            "AI_PROXY",
            "HTTP_PROXY",
            "HTTPS_PROXY",
            "ALL_PROXY"
    );

    /** 兜底正则：防止新增敏感 config_key 遗漏 */
    private static final Pattern SECRET_CONFIG_KEY_PATTERN = Pattern.compile(
            "(?i).*(API_KEY|SECRET|TOKEN|PASSWORD|PASSWD|WEBHOOK|HOOK_URL).*"
    );

    /** 通知通道 config_json 中需剥离的显式敏感字段 */
    private static final Set<String> SECRET_NOTIFICATION_FIELDS = Set.of(
            "webhookurl",
            "secret",
            "token",
            "sendkey",
            "devicekey",
            "pushurl",
            "password",
            "authtoken",
            "apikey",
            "accesstoken",
            "signingsecret"
    );

    private static final Pattern SECRET_NOTIFICATION_FIELD_PATTERN = Pattern.compile(
            "(?i).*(secret|token|password|passwd|webhook|key|auth|pass).*"
    );

    /** 恢复预检时至少应包含的核心业务表，用于拦截无关 SQLite 文件 */
    private static final Set<String> REQUIRED_CORE_TABLES = Set.of(
            "config",
            "boss_config"
    );

    /** 汇总岗位数量的 7 平台主表 */
    private static final List<String> PLATFORM_JOB_TABLES = List.of(
            "boss_data",
            "zhilian_data",
            "liepin_data",
            "job51_data",
            "soe_data",
            "wpin_data",
            "gxrc_data"
    );

    private BackupDatabaseSanitizer() {
    }

    /**
     * 对导出的临时 SQLite 快照执行脱敏（始终清空 cookie；默认清空 AI/推送/地图密钥并剥离代理密码），
     * 最后切换 DELETE 日志模式、执行 VACUUM 物理擦除空闲页残留并做完整性检查。
     */
    static SanitizedSummary sanitizeAndFinalizeSnapshot(
            Path snapshotDb,
            boolean includeSecrets,
            boolean preserveMachineLocalPaths,
            Map<String, Set<String>> channelSecretFieldsByType
    ) throws IOException {
        if (!Files.isRegularFile(snapshotDb)) {
            throw new IOException("临时数据库快照不存在");
        }
        String url = "jdbc:sqlite:" + snapshotDb.toAbsolutePath().normalize().toString().replace('\\', '/');
        int cookiesCleared = 0;
        int aiKeysCleared = 0;
        int customHeadersCleared = 0;
        int configSecretsCleared = 0;
        int notificationSecretsCleared = 0;
        int proxyCredentialsStripped = 0;

        try (Connection conn = DriverManager.getConnection(url);
             Statement stmt = conn.createStatement()) {
            Set<String> tables = listTables(stmt);

            // 1. 平台 Cookie 与浏览器会话绑死，无论 includeSecrets 如何均强制清空，杜绝跨机泄露登录态
            if (tables.contains("cookie")) {
                cookiesCleared = stmt.executeUpdate(
                        "UPDATE cookie SET cookie_value = '' WHERE cookie_value IS NOT NULL AND TRIM(cookie_value) <> ''");
                stmt.executeUpdate("DELETE FROM cookie");
            }

            // 2. 跨端迁徙包顺带清空跨系统会失效的本机浏览器自定义路径，并把 CUSTOM 引擎模式重置为默认（本机回滚包保留）
            if (!preserveMachineLocalPaths && tables.contains("config")) {
                clearMachineLocalConfigKeys(conn);
            }

            if (!includeSecrets) {
                // 3. 清空 AI 模型池 api_key、剥离 proxy_url 中的账号密码，并移除 extra_params_json 中的 customHeaders 凭据头
                if (tables.contains("ai_provider_profile")) {
                    aiKeysCleared = stmt.executeUpdate(
                            "UPDATE ai_provider_profile SET api_key = '' WHERE api_key IS NOT NULL AND TRIM(api_key) <> ''");
                    proxyCredentialsStripped += stripProxyUrlsInTable(conn, "ai_provider_profile", "id", "proxy_url");
                    if (hasColumn(conn, "ai_provider_profile", "extra_params_json")) {
                        customHeadersCleared += stripCustomHeadersInAiProviders(conn);
                    }
                }

                // 4. 清空 config 表中的 API Key / Webhook / 搜索 Key / 高德 Key，并剥离代理键中的账号密码
                if (tables.contains("config")) {
                    int[] cfgStats = sanitizeConfigTable(conn);
                    configSecretsCleared += cfgStats[0];
                    proxyCredentialsStripped += cfgStats[1];
                }

                // 5. 复用 NotificationChannelSender.secretFieldNames() 清空推送通道密钥，并暂停对应通道避免空密钥报错
                if (tables.contains("notification_channel")) {
                    notificationSecretsCleared += sanitizeNotificationChannels(conn, channelSecretFieldsByType);
                }
            }

            // 6. 切回 DELETE 日志模式并 VACUUM，物理清除 SQLite 空闲页中的明文残片，确保单文件跨端一致
            try (ResultSet rs = stmt.executeQuery("PRAGMA journal_mode = DELETE")) {
                if (!rs.next() || !"delete".equalsIgnoreCase(rs.getString(1))) {
                    throw new IOException("导出快照未能切换到 DELETE 日志模式");
                }
            }
            stmt.execute("VACUUM");
            assertIntegrityOk(stmt, "导出快照完整性校验失败");
        } catch (SQLException e) {
            throw new IOException("处理导出数据库快照失败: " + e.getMessage(), e);
        }

        return SanitizedSummary.builder()
                .cookiesCleared(cookiesCleared)
                .aiKeysCleared(aiKeysCleared)
                .customHeadersCleared(customHeadersCleared)
                .configSecretsCleared(configSecretsCleared)
                .notificationSecretsCleared(notificationSecretsCleared)
                .proxyCredentialsStripped(proxyCredentialsStripped)
                .build();
    }

    /**
     * 只读校验恢复包中的 SQLite 数据库快照（integrity_check + 核心表结构校验 + 摘要计数）。
     */
    static TableRowSummary verifyDatabaseSnapshot(Path dbFile) throws IOException {
        if (!Files.isRegularFile(dbFile) || Files.size(dbFile) < 100) {
            throw new IOException("备份包中的数据库文件缺失或已损坏");
        }
        String url = "jdbc:sqlite:" + dbFile.toAbsolutePath().normalize().toString().replace('\\', '/');
        SQLiteConfig readOnlyConfig = new SQLiteConfig();
        readOnlyConfig.setReadOnly(true);
        try (Connection conn = DriverManager.getConnection(url, readOnlyConfig.toProperties());
             Statement stmt = conn.createStatement()) {
            assertIntegrityOk(stmt, "备份数据库损坏，未能通过 SQLite integrity_check");

            Set<String> tables = listTables(stmt);
            for (String required : REQUIRED_CORE_TABLES) {
                if (!tables.contains(required)) {
                    throw new IOException("备份数据库缺少核心结构表（" + required + "），不是有效的择栖备份库");
                }
            }

            long jobs = 0L;
            for (String table : PLATFORM_JOB_TABLES) {
                if (tables.contains(table)) {
                    jobs += countRows(stmt, table);
                }
            }
            long resumes = tables.contains("user_resume") ? countRows(stmt, "user_resume") : 0L;
            long tracks = tables.contains("job_track") ? countRows(stmt, "job_track") : 0L;
            long intelLogs = tables.contains("job_intel_log") ? countRows(stmt, "job_intel_log") : 0L;
            long tracker = tables.contains("job_application_tracker") ? countRows(stmt, "job_application_tracker") : 0L;

            return TableRowSummary.builder()
                    .jobsCount(jobs)
                    .resumesCount(resumes)
                    .tracksCount(tracks)
                    .intelLogsCount(intelLogs)
                    .trackerCount(tracker)
                    .build();
        } catch (SQLException e) {
            throw new IOException("无法读取或校验备份数据库（文件可能损坏）: " + e.getMessage(), e);
        }
    }

    static String stripProxyCredentials(String rawProxyUrl) {
        if (rawProxyUrl == null || rawProxyUrl.isBlank()) {
            return rawProxyUrl;
        }
        String trimmed = rawProxyUrl.trim();
        if (!trimmed.contains("@")) {
            return trimmed;
        }
        try {
            String candidate = trimmed.contains("://") ? trimmed : ("http://" + trimmed);
            URI uri = URI.create(candidate);
            if (uri.getRawUserInfo() == null) {
                return trimmed;
            }
            String scheme = trimmed.contains("://") ? (uri.getScheme() + "://") : "";
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return "";
            }
            String portPart = uri.getPort() > 0 ? (":" + uri.getPort()) : "";
            String pathPart = uri.getRawPath() != null ? uri.getRawPath() : "";
            return scheme + host + portPart + pathPart;
        } catch (IllegalArgumentException e) {
            // 无法安全解析但含 @ 凭据形态，宁可清空也不外泄密码
            return "";
        }
    }

    private static int[] sanitizeConfigTable(Connection conn) throws SQLException {
        int secretsCleared = 0;
        int proxiesStripped = 0;
        List<String[]> updates = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT config_key, config_value FROM config")) {
            while (rs.next()) {
                String key = rs.getString(1);
                String val = rs.getString(2);
                if (key == null || val == null || val.isBlank()) {
                    continue;
                }
                String upper = key.trim().toUpperCase(Locale.ROOT);
                if (SECRET_CONFIG_KEYS.contains(upper) || SECRET_CONFIG_KEY_PATTERN.matcher(upper).matches()) {
                    updates.add(new String[]{key, ""});
                    secretsCleared++;
                } else if (PROXY_CONFIG_KEYS.contains(upper)) {
                    String stripped = stripProxyCredentials(val);
                    if (!val.equals(stripped)) {
                        updates.add(new String[]{key, stripped});
                        proxiesStripped++;
                    }
                }
            }
        }
        if (!updates.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement("UPDATE config SET config_value = ? WHERE config_key = ?")) {
                for (String[] row : updates) {
                    ps.setString(1, row[1]);
                    ps.setString(2, row[0]);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        return new int[]{secretsCleared, proxiesStripped};
    }

    private static int stripProxyUrlsInTable(Connection conn, String table, String idCol, String proxyCol) throws SQLException {
        int strippedCount = 0;
        List<String[]> updates = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT " + idCol + ", " + proxyCol + " FROM " + table)) {
            while (rs.next()) {
                String id = rs.getString(1);
                String proxy = rs.getString(2);
                if (proxy == null || proxy.isBlank()) {
                    continue;
                }
                String cleaned = stripProxyCredentials(proxy);
                if (!proxy.equals(cleaned)) {
                    updates.add(new String[]{id, cleaned});
                    strippedCount++;
                }
            }
        }
        if (!updates.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement("UPDATE " + table + " SET " + proxyCol + " = ? WHERE " + idCol + " = ?")) {
                for (String[] row : updates) {
                    ps.setString(1, row[1]);
                    ps.setString(2, row[0]);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        return strippedCount;
    }

    private static void clearMachineLocalConfigKeys(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE config SET config_value = '' WHERE UPPER(config_key) = ?")) {
            for (String key : MACHINE_LOCAL_CONFIG_KEYS) {
                ps.setString(1, key);
                ps.addBatch();
            }
            ps.executeBatch();
        }
        // 原机器若选择了 CUSTOM 自定义浏览器路径模式，迁徙清空路径后需联动重置为默认模式，避免新机器拉起浏览器必败
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE config SET config_value = 'BUNDLED_FIRST' "
                        + "WHERE UPPER(config_key) = 'BROWSER_ENGINE_MODE' AND UPPER(TRIM(COALESCE(config_value, ''))) = 'CUSTOM'")) {
            ps.executeUpdate();
        }
    }

    private static int stripCustomHeadersInAiProviders(Connection conn) throws SQLException {
        int strippedCount = 0;
        List<String[]> updates = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT id, extra_params_json FROM ai_provider_profile")) {
            while (rs.next()) {
                String id = rs.getString(1);
                String rawExtra = rs.getString(2);
                if (rawExtra == null || rawExtra.isBlank()) {
                    continue;
                }
                String cleaned = stripCustomHeadersFromExtraJson(rawExtra);
                if (cleaned != null) {
                    updates.add(new String[]{cleaned, id});
                    strippedCount++;
                }
            }
        }
        if (!updates.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE ai_provider_profile SET extra_params_json = ? WHERE id = ?")) {
                for (String[] row : updates) {
                    ps.setString(1, row[0]);
                    ps.setString(2, row[1]);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        return strippedCount;
    }

    /**
     * 剥离 ai_provider_profile.extra_params_json 中的 customHeaders（可能含 Authorization / Cookie / 企业网关凭据头），
     * 完整保留 modelMetaOverrides 等非敏感配置字段；对齐主干 AiGatewayMirrorStore.stripCustomHeadersFromExtraJson。
     * 返回 null 表示不包含 customHeaders、无需改写。
     */
    static String stripCustomHeadersFromExtraJson(String rawExtraJson) {
        if (rawExtraJson == null || rawExtraJson.isBlank()) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(rawExtraJson);
            if (!(root instanceof ObjectNode obj)) {
                return "{}";
            }
            if (!obj.has("customHeaders")) {
                return null;
            }
            obj.remove("customHeaders");
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            // 畸形 JSON 宁可清空，避免携带未知凭据头
            return "{}";
        }
    }

    private static int sanitizeNotificationChannels(
            Connection conn,
            Map<String, Set<String>> channelSecretFieldsByType
    ) throws SQLException {
        int strippedChannels = 0;
        List<Object[]> updates = new ArrayList<>();
        boolean hasChannelTypeCol = hasColumn(conn, "notification_channel", "channel_type");
        String sql = hasChannelTypeCol
                ? "SELECT id, channel_type, config_json FROM notification_channel"
                : "SELECT id, '' AS channel_type, config_json FROM notification_channel";
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                long id = rs.getLong(1);
                String channelType = rs.getString(2);
                String rawJson = rs.getString(3);
                if (rawJson == null || rawJson.isBlank()) {
                    continue;
                }
                Set<String> declaredSecrets = resolveDeclaredSecretFields(channelSecretFieldsByType, channelType);
                String sanitized = sanitizeNotificationConfigJson(rawJson, declaredSecrets);
                if (sanitized != null) {
                    updates.add(new Object[]{sanitized, id});
                    strippedChannels++;
                }
            }
        }
        if (!updates.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE notification_channel SET config_json = ?, enabled = 0 WHERE id = ?")) {
                for (Object[] row : updates) {
                    ps.setString(1, (String) row[0]);
                    ps.setLong(2, (Long) row[1]);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        return strippedChannels;
    }

    private static Set<String> resolveDeclaredSecretFields(
            Map<String, Set<String>> channelSecretFieldsByType,
            String channelType
    ) {
        if (channelSecretFieldsByType == null || channelSecretFieldsByType.isEmpty()
                || channelType == null || channelType.isBlank()) {
            return Set.of();
        }
        Set<String> matched = channelSecretFieldsByType.get(channelType.trim().toUpperCase(Locale.ROOT));
        return matched != null ? matched : Set.of();
    }

    private static boolean hasColumn(Connection conn, String table, String columnName) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA table_info(\"" + table.replace("\"", "\"\"") + "\")")) {
            while (rs.next()) {
                if (columnName.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String sanitizeNotificationConfigJson(String rawJson, Set<String> declaredSecretFields) {
        try {
            JsonNode root = MAPPER.readTree(rawJson);
            if (!(root instanceof ObjectNode obj)) {
                return "{}";
            }
            boolean changed = false;
            List<String> keysToClear = new ArrayList<>();
            for (Map.Entry<String, JsonNode> entry : obj.properties()) {
                String k = entry.getKey();
                if (k == null) continue;
                String lower = k.toLowerCase(Locale.ROOT);
                boolean sensitive = (declaredSecretFields != null && (declaredSecretFields.contains(k) || declaredSecretFields.contains(lower)))
                        || SECRET_NOTIFICATION_FIELDS.contains(lower)
                        || SECRET_NOTIFICATION_FIELD_PATTERN.matcher(lower).matches();
                if (sensitive && entry.getValue() != null && !entry.getValue().asText("").isBlank()) {
                    keysToClear.add(k);
                }
            }
            for (String key : keysToClear) {
                obj.put(key, "");
                changed = true;
            }
            return changed ? MAPPER.writeValueAsString(obj) : null;
        } catch (Exception e) {
            // 配置 JSON 异常时宁可清空也绝不放行疑似明文密钥
            return "{}";
        }
    }

    private static Set<String> listTables(Statement stmt) throws SQLException {
        Set<String> tables = new HashSet<>();
        try (ResultSet rs = stmt.executeQuery(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT GLOB 'sqlite_*'")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        return tables;
    }

    private static void assertIntegrityOk(Statement stmt, String errorPrefix) throws SQLException, IOException {
        try (ResultSet rs = stmt.executeQuery("PRAGMA integrity_check")) {
            if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
                String detail = rs.getRow() > 0 ? rs.getString(1) : "empty result";
                throw new IOException(errorPrefix + ": " + detail);
            }
        }
    }

    private static long countRows(Statement stmt, String table) throws SQLException {
        try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM \"" + table.replace("\"", "\"\"") + "\"")) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }
}
