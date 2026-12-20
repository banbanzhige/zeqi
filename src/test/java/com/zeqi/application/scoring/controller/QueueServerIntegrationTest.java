package com.zeqi.application.scoring.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.ZeQiApplication;
import com.zeqi.application.scoring.service.MonitorPlanService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 使用构建产生的纯净模板副本，拒绝指向个人数据库。仅回环端口，不运行采集或发送。 */
@EnabledIfEnvironmentVariable(named = "ZEQI_TEST_CLEAN_TEMPLATE", matches = ".+")
class QueueServerIntegrationTest {
    private final ObjectMapper json = new ObjectMapper();
    private final String password = "Test9-" + UUID.randomUUID();
    private String base;

    @Test
    void lockedServerPersistsSevenPausedPlansAndRevokesStreamOnLogout(@TempDir Path temp) throws Exception {
        var source = Path.of(System.getenv("ZEQI_TEST_CLEAN_TEMPLATE")).toAbsolutePath().normalize();
        assertEquals("zeqi.db.template", source.getFileName().toString());
        assertEquals(source, source.toRealPath());
        var db = temp.toRealPath().resolve("server.db");
        Files.copy(source, db);
        String first;
        try (var ctx = boot(temp, db); var client = client()) {
            assertEquals(401, send(client, "GET", "/queue-center/overview", null, false).statusCode());
            login(client);
            var state = get(client, "/queue-center/overview");
            assertEquals(400, send(client, "PUT", "/queue-center/capacity", "{\"mode\":\"CUSTOM\",\"limit\":7}", true).statusCode());
            assertEquals(200, send(client, "PUT", "/queue-center/capacity", "{\"mode\":\"CUSTOM\",\"limit\":1}", true).statusCode());
            var history = ctx.getBean(com.zeqi.worker.service.ScanHistory.class);
            for (String key : MonitorPlanService.PLATFORMS) {
                for (int i = 0; i < 22; i++) {
                    history.record(key, new com.zeqi.worker.service.BossJobService.RunHistoryItem("MONITOR_SCAN",
                            "SCHEDULED", "COMPLETED", "2026-12-19 22:35:00", "2026-12-19 22:36:00",
                            60L, 40, i, 0, 0, "PRIVATE-SAMPLE"));
                }
                assertEquals(20, history.recent(key).size());
            }
            assertTrue(get(client, "/scoring/analysis/policy").path("success").asBoolean());
            first = state.path("instanceId").asText();
            assertFalse(first.isBlank());
            assertEquals(7, state.path("activities").size());
            assertEquals(7, state.path("plans").size());
            assertEquals(403, send(client, "PUT", "/queue-center/plans/boss", "{\"enabled\":false}", false).statusCode());
            var stream = client.send(HttpRequest.newBuilder(URI.create(base + "/queue-center/stream"))
                    .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, stream.statusCode());
            try (var reader = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
                var seen = new CompletableFuture<Void>();
                var drained = CompletableFuture.runAsync(() -> {
                    try {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (line.startsWith("event:snapshot")) seen.complete(null);
                        }
                    } catch (java.io.IOException closed) {
                        if (!seen.isDone()) seen.completeExceptionally(closed);
                    }
                });
                seen.get(10, TimeUnit.SECONDS);
                for (String platform : MonitorPlanService.PLATFORMS) {
                    var plan = state.path("plans").path(platform);
                    assertFalse(plan.path("enabled").asBoolean(true), platform);
                    var body = "{\"enabled\":false,\"intervalMinutes\":" + (plan.path("minMinutes").asInt() + 1)
                            + ",\"activeHours\":\"22:35-06:10\"}";
                    var saved = send(client, "PUT", "/queue-center/plans/" + platform, body, true);
                    assertEquals(200, saved.statusCode(), platform + " " + json.readTree(saved.body()).path("message"));
                    verifyPlan(platform, json.readTree(saved.body()).path("plan"));
                }
                var digest = state.at("/notifications/digest");
                assertTrue(digest.has("revision"));
                assertFalse(digest.has("markdown"));
                var patch = "{\"revision\":" + digest.get("revision") + ",\"enabled\":false,\"times\":[\"18:35\"]}";
                assertEquals(200, send(client, "PUT", "/queue-center/digest", patch, true).statusCode());
                assertEquals(409, send(client, "PUT", "/queue-center/digest", patch, true).statusCode());
                assertFalse(get(client, "/queue-center/digest/preview").has("html"));
                assertEquals(200, send(client, "POST", "/auth/logout", "{}", true).statusCode());
                drained.get(8, TimeUnit.SECONDS);
                assertEquals(401, send(client, "GET", "/queue-center/overview", null, false).statusCode());
            }
        }
        try (var ctx = boot(temp, db); var client = client()) {
            login(client);
            var restored = get(client, "/queue-center/overview");
            assertNotEquals(first, restored.path("instanceId").asText());
            assertEquals("CUSTOM", restored.at("/coordinator/capacityMode").asText());
            assertEquals(1, restored.at("/coordinator/browserCapacity").asInt());
            for (var activity : restored.path("activities")) {
                var records = activity.at("/snapshot/recentRuns");
                assertEquals(20, records.size(), activity.path("platform").asText());
                assertEquals(21, records.get(0).path("newJobCount").asInt());
                assertFalse(records.toString().contains("PRIVATE-SAMPLE"));
            }
            for (String platform : MonitorPlanService.PLATFORMS) verifyPlan(platform, restored.path("plans").path(platform));
            assertEquals("18:35", restored.at("/notifications/digest/times/0").asText());
            assertFalse(restored.at("/notifications/digest/enabled").asBoolean(true));
            assertEquals(0, restored.path("deliveries").size());
        }
    }

    private void verifyPlan(String key, JsonNode plan) {
        assertEquals(key, plan.path("platform").asText());
        assertFalse(plan.path("enabled").asBoolean(true), key);
        assertEquals("22:35-06:10", plan.path("activeHours").asText(), key);
        assertEquals(plan.path("minMinutes").asInt() + 1, plan.path("intervalMinutes").asInt(), key);
    }

    private ConfigurableApplicationContext boot(Path dir, Path db) {
        var ctx = new SpringApplicationBuilder(ZeQiApplication.class).run(
                "--spring.datasource.url=jdbc:sqlite:" + db.toString().replace('\\', '/') + "?busy_timeout=5000&journal_mode=WAL",
                "--server.address=127.0.0.1", "--server.port=0", "--zeqi.data-dir=" + dir,
                "--zeqi.run-mode=SERVER", "--zeqi.auth.mode=on", "--zeqi.auth.access-password=" + password,
                "--zeqi.browser.auto-open-ui=false", "--zeqi.browser.eager-init=false",
                "--zeqi.static-server.extra-port-enabled=false", "--zeqi.presence.enabled=false",
                "--zeqi.update.enabled=false", "--zeqi.update.auto-check=false",
                "--logging.file.name=", "--logging.level.root=WARN");
        base = "http://127.0.0.1:" + ctx.getEnvironment().getRequiredProperty("local.server.port") + "/api";
        return ctx;
    }

    private HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).proxy(HttpClient.Builder.NO_PROXY)
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)).build();
    }

    private void login(HttpClient client) throws Exception {
        assertEquals(200, send(client, "POST", "/auth/login", "{\"password\":\"" + password + "\"}", true).statusCode());
    }

    private JsonNode get(HttpClient client, String path) throws Exception {
        var res = send(client, "GET", path, null, false);
        assertEquals(200, res.statusCode(), path);
        return json.readTree(res.body());
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, String body, boolean header) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15));
        if (header) req.header("X-ZeQi-Request", "1");
        if (body != null) req.header("Content-Type", "application/json");
        return client.send(req.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
