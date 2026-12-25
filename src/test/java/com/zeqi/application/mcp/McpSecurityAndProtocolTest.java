package com.zeqi.application.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.ZeQiApplication;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.AccessAuthFilter;
import com.zeqi.application.security.AuthLockService;
import com.zeqi.application.toolfacade.ZeQiToolFacade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class McpSecurityAndProtocolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private ZeQiRuntimeProperties runtimeProps;
    private McpConfigStore configStore;
    private McpSessionRegistry sessionRegistry;
    private McpAuditRingBuffer auditRingBuffer;
    private McpToolCatalog toolCatalog;
    private ZeQiToolFacade toolFacade;
    private AuthLockService authLockService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setRunMode("desktop");
        runtimeProps.setDataDir(tempDir.toString());

        configStore = new McpConfigStore(runtimeProps, Clock.fixed(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC), Duration.ofSeconds(30));
        configStore.initialize();
        sessionRegistry = new McpSessionRegistry();
        auditRingBuffer = new McpAuditRingBuffer();
        toolCatalog = new McpToolCatalog();
        toolFacade = mock(ZeQiToolFacade.class);
        authLockService = mock(AuthLockService.class);

        when(authLockService.isAuthDisabledByConfig()).thenReturn(false);
        when(authLockService.isLockActive()).thenReturn(false);
        when(authLockService.isConfigCorrupted()).thenReturn(false);
        when(authLockService.isSetupRequired()).thenReturn(false);
        when(authLockService.isTrustProxyEnabled()).thenReturn(false);

        McpProtocolHandler handler = new McpProtocolHandler(
                configStore, sessionRegistry, auditRingBuffer, toolCatalog, toolFacade, "1.2.8-beta.5"
        );
        handler.wireRateLimiter();

        McpEndpointController endpointController = new McpEndpointController(
                configStore, sessionRegistry, handler, authLockService
        );
        McpConfigController configController = new McpConfigController(
                configStore, sessionRegistry, auditRingBuffer, toolCatalog
        );

        mockMvc = MockMvcBuilders.standaloneSetup(endpointController, configController)
                .addFilters(new AccessAuthFilter(authLockService))
                .build();
    }

    @Test
    void disabledByDefaultReturns404AndNeverExposesPlainTokenOnDisk() throws Exception {
        mockMvc.perform(post("/api/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/mcp"))
                .andExpect(status().isNotFound());

        // 开启并自动签发一次性令牌
        MvcResult enabledRes = mockMvc.perform(put("/api/mcp/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.hardSanitizeResume").value(true))
                .andExpect(jsonPath("$.plainToken").isString())
                .andReturn();

        JsonNode body = MAPPER.readTree(enabledRes.getResponse().getContentAsString());
        String plainToken = body.get("plainToken").asText();
        assertThat(plainToken).startsWith(McpConfigStore.TOKEN_PREFIX);

        // 磁盘文件仅存哈希，绝不存明文 Token
        String diskJson = Files.readString(runtimeProps.resolveMcpConfigFile());
        assertThat(diskJson).doesNotContain(plainToken);
        assertThat(diskJson).contains(McpConfigStore.sha256Hex(plainToken));

        // 后续 GET /api/mcp/config 不再回传明文 Token 与 tokenHash
        mockMvc.perform(get("/api/mcp/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plainToken").doesNotExist())
                .andExpect(jsonPath("$.tokenHash").doesNotExist())
                .andExpect(jsonPath("$.hasToken").value(true));
    }

    @Test
    void enforcesOriginDnsRebindingAuthLockFailClosedAndBruteForceRateLimit() throws Exception {
        String token = enableAndGetToken(false);

        // 1. 跨站 Origin 被 403 拒绝
        mockMvc.perform(post("/api/mcp")
                        .header("Origin", "https://evil.example")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isForbidden());

        // 2. DNS Rebinding（非回环 Host）被 403 拒绝
        mockMvc.perform(post("/api/mcp")
                        .with(req -> {
                            req.setServerName("attacker.evil");
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        })
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isForbidden());

        // 3. Web 密码锁损坏或待设密时同步 Fail-Closed 返回 503
        when(authLockService.isSetupRequired()).thenReturn(true);
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isServiceUnavailable());
        when(authLockService.isSetupRequired()).thenReturn(false);

        // 4. 开启 Web 密码锁时：/api/mcp 仍可凭独立 Bearer Token 通行，但 /api/mcp/config 被拦截返回 401
        when(authLockService.isLockActive()).thenReturn(true);
        when(authLockService.authenticateRequestWithDetails(any(), anyBoolean()))
                .thenReturn(new AuthLockService.AuthRequestOutcome(false, null, null, false, false));

        mockMvc.perform(get("/api/mcp/config")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isOk());

        // 5. 同 IP 连续 10 次错 Token 触发 429 防爆破锁定
        for (int i = 0; i < 10; i++) {
            mockMvc.perform(post("/api/mcp")
                            .header("Authorization", "Bearer wrong-token-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("WWW-Authenticate", "Bearer realm=\"ZeQi MCP\""));
        }
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));
    }

    @Test
    void fullStreamableHttpLifecycleAndTwoTierToolPermissionEnforcement() throws Exception {
        String token = enableAndGetToken(false);
        when(toolFacade.listTracks(false)).thenReturn(Map.of("total", 1));

        // 1. initialize 协商协议版本并分配 Mcp-Session-Id
        MvcResult initRes = mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"clientInfo\":{\"name\":\"test-client\",\"version\":\"1.0\"}}}"))
                .andExpect(status().isOk())
                .andExpect(header().string(McpEndpointController.HEADER_PROTOCOL_VERSION, "2025-06-18"))
                .andExpect(header().exists(McpEndpointController.HEADER_SESSION_ID))
                .andExpect(jsonPath("$.result.serverInfo.name").value("zeqi-mcp-server"))
                .andReturn();
        String sessionId = initRes.getResponse().getHeader(McpEndpointController.HEADER_SESSION_ID);

        // 2. notifications/initialized -> 202 Accepted
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .andExpect(status().isAccepted());

        // 3. GET /api/mcp -> 405 Method Not Allowed
        mockMvc.perform(get("/api/mcp")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "POST, DELETE"));

        // 4. L0 只读模式：tools/list 严格只返回 6 个只读工具，不含 L1 写工具
        MvcResult listL0 = mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.tools.length()").value(6))
                .andReturn();
        assertThat(listL0.getResponse().getContentAsString())
                .doesNotContain(ZeQiToolFacade.TOOL_EXPLORE_JOBS)
                .doesNotContain(ZeQiToolFacade.TOOL_SAVE_JOB_INTEL)
                .doesNotContain(ZeQiToolFacade.TOOL_SAVE_RESUME_ADVICE);

        // 5. L0 模式下硬调用 L1 工具被二次拦截并记入审计
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"zeqi_save_job_intel\",\"arguments\":{\"job_ref\":\"boss:1\",\"content\":\"test\"}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true));
        verify(toolFacade, never()).saveJobIntel(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        // 6. 调用 L0 工具成功返回 content + structuredContent
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"zeqi_list_tracks\",\"arguments\":{}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(false))
                .andExpect(jsonPath("$.result.structuredContent.total").value(1));

        // 7. 开启 L1 后 tools/list 返回全部 9 工具；zeqi_explore_jobs 拒绝风控绕过参数
        configStore.updateConfig(McpConfigStore.UpdateConfigRequest.builder().allowWriteTools(true).build());
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/list\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.tools.length()").value(9));

        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"zeqi_explore_jobs\",\"arguments\":{\"keyword\":\"Java\",\"maxPerPlatform\":999}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true));
        verify(toolFacade, never()).exploreJobs(any(), any(), any(), any(), any(), any(), any());

        // 8. prompts/list 与 prompts/get
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"prompts/list\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.prompts.length()").value(4));

        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"prompts/get\",\"params\":{\"name\":\"evaluate_job_deeply\",\"arguments\":{\"job_ref\":\"boss:k1\"}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.messages[0].role").value("user"));

        // 9. DELETE /api/mcp 销毁会话，旧会话后续请求返 404
        mockMvc.perform(delete("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ping\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void disablingNotesSanitizeRequiresExplicitRiskAckAndRotateTokenInvalidatesOld() throws Exception {
        String oldToken = enableAndGetToken(false);

        // 缺确认标记直接拒绝 400
        mockMvc.perform(put("/api/mcp/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sanitizeNotesOutput\":false}"))
                .andExpect(status().isBadRequest());

        // 带显式确认标记允许关闭非简历笔记脱敏，但 hardSanitizeResume 仍永久为 true
        mockMvc.perform(put("/api/mcp/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sanitizeNotesOutput\":false,\"confirmLocalOnlyRisk\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sanitizeNotesOutput").value(false))
                .andExpect(jsonPath("$.hardSanitizeResume").value(true));

        // 轮换密钥后旧密钥立即失效
        MvcResult rot = mockMvc.perform(post("/api/mcp/config/rotate-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plainToken").isString())
                .andReturn();
        String newToken = MAPPER.readTree(rot.getResponse().getContentAsString()).get("plainToken").asText();
        assertThat(newToken).isNotEqualTo(oldToken);

        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + oldToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + newToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void rejectsMalformedToolArgumentsStrictlyWithoutSilentCoercion() throws Exception {
        String token = enableAndGetToken(true);

        // P2-1：非整数字符串、小数、空串、布尔值作为整数参数均直接报错，绝不静默回退默认简历或截断
        for (String badTrackArg : java.util.List.of("\"unknown\"", "1.8", "\"1.8\"", "\"\"", "true")) {
            mockMvc.perform(post("/api/mcp")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\"zeqi_get_resume\",\"arguments\":{\"track_id\":" + badTrackArg + "}}}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.result.isError").value(true))
                    .andExpect(jsonPath("$.result.content[0].text").value(org.hamcrest.Matchers.containsString("整数")));
        }
        verify(toolFacade, never()).getResume(any());

        // limit 小数截断拒绝
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\",\"params\":{\"name\":\"zeqi_list_jobs\",\"arguments\":{\"limit\":10.5}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true));
        verify(toolFacade, never()).listJobs(any(), any(), any(), any(), any(), any(), any(), any(), any());

        // 布尔参数非法字符串拒绝
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"tools/call\",\"params\":{\"name\":\"zeqi_list_tracks\",\"arguments\":{\"include_disabled\":\"maybe\"}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true));
        verify(toolFacade, never()).listTracks(anyBoolean());

        // platforms 传字符串而非数组直接拒绝，绝不静默当成省略 platforms
        mockMvc.perform(post("/api/mcp")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"tools/call\",\"params\":{\"name\":\"zeqi_explore_jobs\",\"arguments\":{\"keyword\":\"Java\",\"platforms\":\"boss\"}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true));
        verify(toolFacade, never()).exploreJobs(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void liveSpringBootContextBootsAndServesMcpStreamableHttpEndToEnd(@TempDir Path liveDir) throws Exception {
        Path dbFile = liveDir.resolve("db").resolve("zeqi.db");
        Files.createDirectories(dbFile.getParent());
        initMinimalLegacySqliteSchema(dbFile);
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ZeQiApplication.class).run(
                "--spring.datasource.url=jdbc:sqlite:" + dbFile.toString().replace('\\', '/') + "?busy_timeout=5000&journal_mode=WAL",
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--zeqi.data-dir=" + liveDir,
                "--zeqi.run-mode=DESKTOP",
                "--zeqi.browser.auto-open-ui=false",
                "--zeqi.browser.eager-init=false",
                "--zeqi.static-server.extra-port-enabled=false",
                "--zeqi.presence.enabled=false",
                "--zeqi.update.enabled=false",
                "--zeqi.update.auto-check=false",
                "--logging.file.name=",
                "--logging.level.root=WARN"
        )) {
            String port = ctx.getEnvironment().getRequiredProperty("local.server.port");
            String base = "http://127.0.0.1:" + port + "/api";
            HttpClient http = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .build();

            // 1. 默认关闭态返回 404
            HttpResponse<String> disabled = http.send(HttpRequest.newBuilder(URI.create(base + "/mcp"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(disabled.statusCode()).isEqualTo(404);

            // 2. 开启 MCP 并拿一次性令牌
            HttpResponse<String> enableRes = http.send(HttpRequest.newBuilder(URI.create(base + "/mcp/config"))
                    .header("Content-Type", "application/json")
                    .header("X-ZeQi-Request", "1")
                    .PUT(HttpRequest.BodyPublishers.ofString("{\"enabled\":true}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(enableRes.statusCode()).isEqualTo(200);
            String token = MAPPER.readTree(enableRes.body()).path("plainToken").asText();
            assertThat(token).startsWith(McpConfigStore.TOKEN_PREFIX);

            // 3. 真实 Streamable HTTP initialize 握手
            HttpResponse<String> initRes = http.send(HttpRequest.newBuilder(URI.create(base + "/mcp"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"clientInfo\":{\"name\":\"live-smoke\",\"version\":\"1.0\"}}}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(initRes.statusCode()).isEqualTo(200);
            String sessionId = initRes.headers().firstValue(McpEndpointController.HEADER_SESSION_ID).orElse("");
            assertThat(sessionId).isNotBlank();

            // 4. 调用真实业务工具 zeqi_list_tracks 与 zeqi_get_daily_status
            HttpResponse<String> tracksRes = http.send(HttpRequest.newBuilder(URI.create(base + "/mcp"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"zeqi_list_tracks\",\"arguments\":{}}}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(tracksRes.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(tracksRes.body()).at("/result/isError").asBoolean(true)).isFalse();

            HttpResponse<String> dailyRes = http.send(HttpRequest.newBuilder(URI.create(base + "/mcp"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .header(McpEndpointController.HEADER_SESSION_ID, sessionId)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"zeqi_get_daily_status\",\"arguments\":{}}}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(dailyRes.statusCode()).isEqualTo(200);
            JsonNode dailyJson = MAPPER.readTree(dailyRes.body());
            assertThat(dailyJson.at("/result/isError").asBoolean(true)).isFalse();
            assertThat(dailyJson.at("/result/structuredContent/platformHealth").isArray()).isTrue();
            assertThat(dailyJson.at("/result/structuredContent/platformHealth").size()).isEqualTo(7);

            // 5. 审计面板可查到刚才的真实调用
            HttpResponse<String> auditRes = http.send(HttpRequest.newBuilder(URI.create(base + "/mcp/config/audit?limit=10"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(auditRes.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(auditRes.body()).path("total").asInt()).isGreaterThanOrEqualTo(3);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void initializePrefersBuildPropertiesVersionOverFallback() {
        Properties props = new Properties();
        props.setProperty("version", "9.9.9-build");
        ObjectProvider<BuildProperties> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(new BuildProperties(props));

        McpProtocolHandler withBuildInfo = new McpProtocolHandler(
                configStore, sessionRegistry, auditRingBuffer, toolCatalog, toolFacade, provider, "1.2.8-fallback"
        );
        McpProtocolHandler.HandleResult buildRes = withBuildInfo.handle(
                Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of("protocolVersion", "2025-06-18")),
                null,
                null
        );
        Map<?, ?> buildServerInfo = (Map<?, ?>) ((Map<?, ?>) buildRes.responseBody().get("result")).get("serverInfo");
        assertThat(buildServerInfo.get("version")).isEqualTo("9.9.9-build");

        ObjectProvider<BuildProperties> emptyProvider = mock(ObjectProvider.class);
        when(emptyProvider.getIfAvailable()).thenReturn(null);
        McpProtocolHandler fallbackOnly = new McpProtocolHandler(
                configStore, sessionRegistry, auditRingBuffer, toolCatalog, toolFacade, emptyProvider, "1.2.8-fallback"
        );
        McpProtocolHandler.HandleResult fallbackRes = fallbackOnly.handle(
                Map.of("jsonrpc", "2.0", "id", 2, "method", "initialize", "params", Map.of("protocolVersion", "2025-06-18")),
                null,
                null
        );
        Map<?, ?> fallbackServerInfo = (Map<?, ?>) ((Map<?, ?>) fallbackRes.responseBody().get("result")).get("serverInfo");
        assertThat(fallbackServerInfo.get("version")).isEqualTo("1.2.8-fallback");
    }

    private String enableAndGetToken(boolean allowWrite) {
        McpConfigStore.UpdateOutcome outcome = configStore.updateConfig(
                McpConfigStore.UpdateConfigRequest.builder()
                        .enabled(true)
                        .allowWriteTools(allowWrite)
                        .build()
        );
        return outcome.generatedPlainToken();
    }

    private static void initMinimalLegacySqliteSchema(Path dbFile) throws Exception {
        String url = "jdbc:sqlite:" + dbFile.toString().replace('\\', '/');
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        config_key TEXT UNIQUE, config_value TEXT, config_type TEXT,
                        category TEXT, description TEXT, created_at TEXT, updated_at TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS ai (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        introduce TEXT, prompt TEXT, created_at TEXT, updated_at TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS boss_blacklist (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        type TEXT, value TEXT, created_at TEXT, updated_at TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS boss_config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        debugger INTEGER, wait_time INTEGER, keywords TEXT, city_code TEXT,
                        industry TEXT, job_type TEXT, experience TEXT, degree TEXT, salary TEXT,
                        scale TEXT, stage TEXT, say_hi TEXT, expected_salary_min INTEGER,
                        expected_salary_max INTEGER, enable_ai INTEGER, send_img_resume INTEGER,
                        default_resume_id INTEGER, allow_repeat_chat INTEGER, repeat_chat_messages TEXT,
                        filter_dead_hr INTEGER, dead_status TEXT, auto_greet INTEGER,
                        monitor_enabled INTEGER, monitor_interval_minutes INTEGER, monitor_active_hours TEXT,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS zhilian_config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        keywords TEXT, city_code TEXT, salary TEXT, auto_deliver INTEGER,
                        monitor_enabled INTEGER, monitor_interval_minutes INTEGER, monitor_active_hours TEXT,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS liepin_config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        keywords TEXT, city TEXT, salary_code TEXT, auto_deliver INTEGER,
                        monitor_enabled INTEGER, monitor_interval_minutes INTEGER, monitor_active_hours TEXT,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS job51_config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        keywords TEXT, job_area TEXT, salary TEXT, auto_deliver INTEGER,
                        monitor_enabled INTEGER, monitor_interval_minutes INTEGER, monitor_active_hours TEXT,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT, encrypt_user_id TEXT, company_name TEXT, job_name TEXT,
                        salary TEXT, location TEXT, experience TEXT, degree TEXT,
                        hr_name TEXT, hr_position TEXT, hr_active_status TEXT,
                        delivery_status TEXT DEFAULT '未投递', job_description TEXT, job_url TEXT,
                        recruitment_status TEXT, company_address TEXT, industry TEXT, introduce TEXT,
                        financing_stage TEXT, company_scale TEXT, created_at TEXT, updated_at TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS zhilian_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        job_id TEXT, job_title TEXT, job_link TEXT, salary TEXT, location TEXT,
                        experience TEXT, degree TEXT, company_name TEXT, create_time TEXT, update_time TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS liepin_data (
                        job_id BIGINT PRIMARY KEY, job_title TEXT, job_link TEXT, job_salary_text TEXT,
                        job_area TEXT, job_edu_req TEXT, job_exp_req TEXT, job_publish_time TEXT,
                        comp_id BIGINT, comp_name TEXT, comp_industry TEXT, comp_scale TEXT,
                        hr_id TEXT, hr_name TEXT, hr_title TEXT, hr_im_id TEXT,
                        delivered INTEGER DEFAULT 0, create_time TEXT, update_time TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS job51_data (
                        job_id BIGINT PRIMARY KEY, job_title TEXT, job_link TEXT, job_salary_text TEXT,
                        job_area TEXT, job_edu_req TEXT, job_exp_req TEXT, job_publish_time TEXT,
                        comp_id BIGINT, comp_name TEXT, comp_industry TEXT, comp_scale TEXT,
                        hr_id TEXT, hr_name TEXT, hr_title TEXT,
                        delivered INTEGER DEFAULT 0, create_time TEXT, update_time TEXT
                    )
                    """);
        }
    }
}
