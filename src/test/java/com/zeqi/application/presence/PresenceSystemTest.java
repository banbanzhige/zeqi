package com.zeqi.application.presence;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.ConfigEntity;
import com.zeqi.application.mapper.ConfigMapper;
import com.zeqi.application.presence.PresenceModels.PresenceMode;
import com.zeqi.application.presence.PresenceModels.PresenceStatusDto;
import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.service.ConfigService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PresenceSystemTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ConfigMapper configMapper;
    private ConfigService configService;
    private Map<String, ConfigEntity> store;
    private long seq;

    @BeforeAll
    static void initTableInfo() {
        MybatisConfiguration cfg = new MybatisConfiguration();
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(cfg, "");
        TableInfoHelper.initTableInfo(assistant, ConfigEntity.class);
    }

    @BeforeEach
    void setUp() {
        store = new LinkedHashMap<>();
        seq = 1L;
        configMapper = mock(ConfigMapper.class);

        when(configMapper.selectOne(any(LambdaQueryWrapper.class))).thenAnswer(inv -> {
            LambdaQueryWrapper<ConfigEntity> wrapper = inv.getArgument(0);
            wrapper.getSqlSegment();
            Map<String, Object> params = wrapper.getParamNameValuePairs();
            Object key = params.values().stream().findFirst().orElse(null);
            return key != null ? store.get(String.valueOf(key)) : null;
        });
        when(configMapper.selectList(any(LambdaQueryWrapper.class))).thenAnswer(inv -> List.copyOf(store.values()));
        when(configMapper.insert(any(ConfigEntity.class))).thenAnswer(inv -> {
            ConfigEntity entity = inv.getArgument(0);
            entity.setId(seq++);
            store.put(entity.getConfigKey(), entity);
            return 1;
        });
        when(configMapper.updateById(any(ConfigEntity.class))).thenAnswer(inv -> {
            ConfigEntity entity = inv.getArgument(0);
            store.put(entity.getConfigKey(), entity);
            return 1;
        });
        when(configMapper.update(any(), any())).thenReturn(0);

        configService = new ConfigService(configMapper, null, null, null, null);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration d) {
            this.current = this.current.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    private ZeQiRuntimeProperties desktopProps(String endpoint) {
        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setRunMode("desktop");
        props.getPresence().setEnabled(true);
        props.getPresence().setEndpoint(endpoint);
        props.getPresence().setConnectTimeoutMillis(1000);
        props.getPresence().setTimeoutMillis(1500);
        props.getPresence().setLeaveTimeoutMillis(400);
        return props;
    }

    @Test
    void unsetOfflineAndLegacyInvisibleMakeZeroRequests() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            requests.incrementAndGet();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PresenceTransport transport = new PresenceTransport(1000, 1500, 400, true);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-16T02:00:00Z"));

            PresenceService service = new PresenceService(
                    desktopProps(base), configService, transport, clock,
                    "1.2.1", "win", "x64", "desktop", "", false
            );
            assertEquals("UNSET", service.getStatus().mode());
            assertEquals("OFFLINE", service.getStatus().syncState());
            service.safeTick();
            service.executeHeartbeatNow();
            assertEquals(0, requests.get());
            assertNull(service.getCurrentInMemorySidForTest());

            service.updateMode("OFFLINE");
            service.safeTick();
            service.executeHeartbeatNow();
            assertEquals(0, requests.get());

            // 历史旧值 INVISIBLE 自动折算为 OFFLINE
            assertEquals(PresenceMode.OFFLINE, PresenceMode.parseStored("INVISIBLE"));
            assertThrows(IllegalArgumentException.class, () -> service.updateMode("INVISIBLE"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void onlineHeartbeatMatchesPreviewBytesAndLeaveClearsSidWith24hRotation() throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>();
        List<String> leaveBodies = new CopyOnWriteArrayList<>();
        AtomicReference<String> lastHeartbeatBody = new AtomicReference<>();
        AtomicReference<String> lastUserAgent = new AtomicReference<>();
        AtomicReference<String> lastLeaveBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/heartbeat", ex -> {
            paths.add("/v1/heartbeat");
            lastUserAgent.set(ex.getRequestHeaders().getFirst("User-Agent"));
            lastHeartbeatBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"online\":42,\"windowMinutes\":22,\"serverTime\":1797360000}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/v1/leave", ex -> {
            paths.add("/v1/leave");
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            leaveBodies.add(body);
            lastLeaveBody.set(body);
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.start();

        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PresenceTransport transport = new PresenceTransport(1000, 1500, 400, true);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-16T02:00:00Z"));

            PresenceService service = new PresenceService(
                    desktopProps(base), configService, transport, clock,
                    "1.2.1", "win", "x64", "desktop", "", false
            );

            PresenceStatusDto afterOnline = service.updateMode("ONLINE");
            assertEquals("ONLINE", afterOnline.mode());
            assertEquals("OK", afterOnline.syncState());
            assertEquals(42, afterOnline.onlineCount());
            assertEquals(22, afterOnline.windowMinutes());
            assertEquals(PresenceTransport.USER_AGENT, lastUserAgent.get());

            String sentJson = lastHeartbeatBody.get();
            assertNotNull(sentJson);
            assertTrue(sentJson.getBytes(StandardCharsets.UTF_8).length < 128);
            assertEquals(service.previewPayloadJson(), sentJson);

            JsonNode node = MAPPER.readTree(sentJson);
            assertEquals(5, node.size());
            String firstSid = node.get("sid").asText();
            assertEquals("1.2.1", node.get("v").asText());
            assertEquals("win", node.get("os").asText());
            assertEquals("x64", node.get("arch").asText());
            assertEquals("desktop", node.get("dist").asText());

            // 数据库中严禁落盘任何 sid
            for (ConfigEntity item : store.values()) {
                assertFalse(String.valueOf(item.getConfigValue()).contains(firstSid));
            }

            // 持续运行 24 小时后自动轮换 sid，且在发送新心跳前先同步摘除旧 sid 避免服务端短暂双计数
            int pathsBeforeRotation = paths.size();
            clock.advance(Duration.ofHours(24).plusMinutes(1));
            service.executeHeartbeatNow();
            String rotatedSid = MAPPER.readTree(lastHeartbeatBody.get()).get("sid").asText();
            assertNotEquals(firstSid, rotatedSid);
            assertEquals(List.of("/v1/leave", "/v1/heartbeat"), paths.subList(pathsBeforeRotation, paths.size()));
            assertEquals(List.of("{\"sid\":\"" + firstSid + "\"}"), leaveBodies);

            // 切回离线时触发 leave 并立即销毁内存 sid
            PresenceStatusDto afterOffline = service.updateMode("OFFLINE");
            assertEquals("OFFLINE", afterOffline.mode());
            assertEquals("OFFLINE", afterOffline.syncState());
            assertNull(afterOffline.onlineCount());
            assertNull(service.getCurrentInMemorySidForTest());
            assertTrue(paths.contains("/v1/leave"));
            assertEquals("{\"sid\":\"" + rotatedSid + "\"}", lastLeaveBody.get());
            assertEquals(2, leaveBodies.size());

            // 再次开启必生成全新 sid
            service.updateMode("ONLINE");
            String thirdSid = service.getCurrentInMemorySidForTest();
            assertNotNull(thirdSid);
            assertNotEquals(rotatedSid, thirdSid);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void badResponsesNonHttpsRedirectsAndOversizedBodiesDegradeSilently() throws Exception {
        // 生产模式传输层拒绝非 HTTPS 地址
        PresenceTransport prodTransport = new PresenceTransport(1000, 1500, 400);
        assertFalse(prodTransport.isAllowedEndpoint("http://127.0.0.1:9527"));
        assertFalse(prodTransport.isAllowedEndpoint("http://zeqi-presence.88888115.xyz"));
        assertTrue(prodTransport.isAllowedEndpoint("https://zeqi-presence.88888115.xyz"));

        AtomicInteger responseKind = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/heartbeat", ex -> {
            int kind = responseKind.get();
            if (kind == 0) {
                ex.getResponseHeaders().set("Location", "https://example.com/");
                ex.sendResponseHeaders(302, -1);
                ex.close();
            } else if (kind == 1) {
                ex.sendResponseHeaders(429, -1);
                ex.close();
            } else if (kind == 2) {
                ex.sendResponseHeaders(500, -1);
                ex.close();
            } else {
                byte[] huge = ("{\"online\":10,\"pad\":\"" + "x".repeat(2048) + "\"}").getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, huge.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(huge);
                }
            }
        });
        server.start();

        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PresenceTransport transport = new PresenceTransport(500, 800, 300, true);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-16T02:00:00Z"));
            PresenceService service = new PresenceService(
                    desktopProps(base), configService, transport, clock,
                    "1.2.1", "win", "x64", "desktop", "", false
            );

            for (int k = 0; k < 4; k++) {
                responseKind.set(k);
                if (k == 0) {
                    service.updateMode("ONLINE");
                } else {
                    service.executeHeartbeatNow();
                }
                PresenceStatusDto st = service.getStatus();
                assertEquals("ONLINE", st.mode());
                assertEquals("UNREACHABLE", st.syncState());
                assertNull(st.onlineCount());
            }

            // 校验指数退避：15m -> 30m -> 60m 封顶
            assertEquals(15 * 60_000L, service.computeBackoffDelayMs(1));
            assertEquals(30 * 60_000L, service.computeBackoffDelayMs(2));
            assertEquals(60 * 60_000L, service.computeBackoffDelayMs(3));
            assertEquals(60 * 60_000L, service.computeBackoffDelayMs(4));
            assertEquals(60 * 60_000L, service.computeBackoffDelayMs(8));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void controllerEnforcesLocalOrAuthGuardAndConfigServiceProtectsPresenceKeys() throws Exception {
        PresenceService service = new PresenceService(
                desktopProps("https://zeqi-presence.88888115.xyz"),
                configService,
                new PresenceTransport(500, 800, 300),
                Clock.systemUTC(),
                "1.2.1", "win", "x64", "desktop", "", false
        );
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new PresenceController(service)).build();

        // 非本机未认证请求一律 403
        mvc.perform(get("/api/presence/status").with(req -> {
            req.setServerName("192.168.1.10");
            req.setRemoteAddr("192.168.1.99");
            return req;
        })).andExpect(status().isForbidden());

        // 通过密码锁认证的 NAS 远端会话放行
        mvc.perform(get("/api/presence/status").with(req -> {
            req.setServerName("nas.home.lan");
            req.setRemoteAddr("192.168.1.99");
            req.setAttribute(LocalAccessGuard.AUTH_VERIFIED_ATTR, Boolean.TRUE);
            return req;
        })).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));

        // 本机回环可正常切换
        mvc.perform(put("/api/presence/settings")
                        .contentType("application/json")
                        .content("{\"mode\":\"OFFLINE\"}")
                        .with(req -> {
                            req.setServerName("127.0.0.1");
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("OFFLINE"));

        // 通用配置写接口禁止绕过修改受保护的在线状态键
        assertThrows(IllegalArgumentException.class, () -> configService.updateConfig(ConfigService.KEY_ANONYMOUS_PRESENCE_MODE, "ONLINE"));
        assertThrows(IllegalArgumentException.class, () -> configService.updateConfig(ConfigService.KEY_PRESENCE_MANIFEST_ENDPOINT, "https://evil.example"));
        assertThrows(IllegalArgumentException.class, () -> configService.updateConfig(ConfigService.KEY_PRESENCE_MANIFEST_ENABLED, "false"));
    }

    @Test
    void devModeSkipsOutboundAndShutdownHonorsHardTimeout() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowServer.createContext("/v1/heartbeat", ex -> {
            calls.incrementAndGet();
            byte[] resp = "{\"online\":5,\"windowMinutes\":22}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        slowServer.createContext("/v1/leave", ex -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        slowServer.start();

        try {
            String base = "http://127.0.0.1:" + slowServer.getAddress().getPort();
            ZeQiRuntimeProperties devProps = desktopProps(base);
            devProps.setRunMode("dev");
            devProps.getPresence().setAllowInDevMode(false);

            PresenceTransport transport = new PresenceTransport(500, 800, 300, true);
            PresenceService devService = new PresenceService(
                    devProps, configService, transport, Clock.systemUTC(),
                    "1.2.1", "win", "x64", "other", "", false
            );
            PresenceStatusDto st = devService.updateMode("ONLINE");
            assertEquals("DEV_SKIPPED", st.syncState());
            assertEquals(0, calls.get());

            // 远端挂死时 @PreDestroy 在硬超时内退出
            PresenceService desktopService = new PresenceService(
                    desktopProps(base), configService, transport, Clock.systemUTC(),
                    "1.2.1", "win", "x64", "desktop", "", false
            );
            desktopService.updateMode("ONLINE");
            long start = System.nanoTime();
            desktopService.shutdown();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 900, "shutdown took too long: " + elapsedMs + "ms");
        } finally {
            slowServer.stop(0);
        }
    }

    @Test
    void manifestOverrideUpdatesEndpointAndCanCircuitBreakWhileRejectingNonHttps() {
        // 非 HTTPS 清单端点必须被静默拒绝
        configService.applyVerifiedPresenceManifest("http://insecure.example", null);
        assertNull(configService.getPresenceConfigSnapshot().manifestEndpoint());

        // 合法 HTTPS 覆写生效
        configService.applyVerifiedPresenceManifest("https://presence-backup.example/", Boolean.TRUE);
        ConfigService.PresenceConfigSnapshot snap = configService.getPresenceConfigSnapshot();
        assertEquals("https://presence-backup.example", snap.manifestEndpoint());
        assertEquals(Boolean.TRUE, snap.manifestEnabled());

        PresenceService svc = new PresenceService(
                desktopProps("https://zeqi-presence.88888115.xyz"),
                configService,
                new PresenceTransport(500, 800, 300),
                Clock.systemUTC(),
                "1.2.1", "win", "x64", "desktop", "", false
        );
        assertEquals("presence-backup.example", svc.getStatus().endpointHost());

        // 清单熔断开关生效
        configService.applyVerifiedPresenceManifest(null, Boolean.FALSE);
        PresenceStatusDto status = svc.updateMode("ONLINE");
        assertEquals("DISABLED_BY_MANIFEST", status.syncState());
        assertNull(status.onlineCount());
    }

    @Test
    void concurrentModeUpdatesKeepDbAndMemoryConsistent() throws Exception {
        AtomicInteger heartbeats = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/heartbeat", ex -> {
            heartbeats.incrementAndGet();
            byte[] resp = "{\"online\":8,\"windowMinutes\":22}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/v1/leave", ex -> {
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.start();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            AtomicReference<String> persistedMode = new AtomicReference<>("UNSET");
            AtomicReference<String> persistedUpdatedAt = new AtomicReference<>(null);
            CountDownLatch onlineEnteredSave = new CountDownLatch(1);
            CountDownLatch offlineStarted = new CountDownLatch(1);

            ConfigService slowSaveConfig = new ConfigService(configMapper, null, null, null, null) {
                @Override
                public PresenceConfigSnapshot getPresenceConfigSnapshot() {
                    return new PresenceConfigSnapshot(persistedMode.get(), persistedUpdatedAt.get(), null, null);
                }

                @Override
                public void savePresenceMode(String mode, String updatedAt) {
                    if ("ONLINE".equals(mode)) {
                        onlineEnteredSave.countDown();
                        try {
                            offlineStarted.await(1, TimeUnit.SECONDS);
                            Thread.sleep(80);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    persistedMode.set(mode);
                    persistedUpdatedAt.set(updatedAt);
                }
            };

            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PresenceService service = new PresenceService(
                    desktopProps(base),
                    slowSaveConfig,
                    new PresenceTransport(500, 800, 300, true),
                    Clock.systemUTC(),
                    "1.2.1", "win", "x64", "desktop", "", false
            );

            Future<PresenceStatusDto> onlineFuture = pool.submit(() -> service.updateMode("ONLINE"));
            assertTrue(onlineEnteredSave.await(2, TimeUnit.SECONDS));
            Future<PresenceStatusDto> offlineFuture = pool.submit(() -> {
                offlineStarted.countDown();
                return service.updateMode("OFFLINE");
            });

            onlineFuture.get(5, TimeUnit.SECONDS);
            PresenceStatusDto offlineResult = offlineFuture.get(5, TimeUnit.SECONDS);

            assertEquals("OFFLINE", persistedMode.get());
            assertEquals("OFFLINE", offlineResult.mode());
            assertEquals(persistedMode.get(), service.getStatus().mode(), "数据库与内存模式必须完全一致");
            assertEquals("OFFLINE", service.getStatus().syncState());
            assertNull(service.getCurrentInMemorySidForTest());

            int beforeTick = heartbeats.get();
            service.executeHeartbeatNow();
            assertEquals(beforeTick, heartbeats.get(), "关闭后不得再触发心跳上报");
        } finally {
            pool.shutdownNow();
            server.stop(0);
        }
    }

    @Test
    void configReadExceptionFailsClosedAndHonorsCachedManifestKillSwitch() throws Exception {
        AtomicInteger heartbeats = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/heartbeat", ex -> {
            heartbeats.incrementAndGet();
            byte[] resp = "{\"online\":12,\"windowMinutes\":22}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            AtomicBoolean failReads = new AtomicBoolean(false);
            AtomicReference<Boolean> manifestEnabled = new AtomicReference<>(Boolean.FALSE);
            AtomicReference<String> storedMode = new AtomicReference<>("ONLINE");

            ConfigService flakyConfig = new ConfigService(configMapper, null, null, null, null) {
                @Override
                public PresenceConfigSnapshot getPresenceConfigSnapshot() {
                    if (failReads.get()) {
                        throw new IllegalStateException("simulated db error");
                    }
                    return new PresenceConfigSnapshot(storedMode.get(), "2026-12-16T02:00:00", null, manifestEnabled.get());
                }

                @Override
                public void savePresenceMode(String mode, String updatedAt) {
                    storedMode.set(mode);
                }
            };

            PresenceService service = new PresenceService(
                    desktopProps(base),
                    flakyConfig,
                    new PresenceTransport(500, 800, 300, true),
                    Clock.systemUTC(),
                    "1.2.1", "win", "x64", "desktop", "", false
            );

            assertEquals("DISABLED_BY_MANIFEST", service.getStatus().syncState());
            service.executeHeartbeatNow();
            assertEquals(0, heartbeats.get());

            // 数据库读取异常时必须继续维持停发，绝不回退默认服务器
            failReads.set(true);
            assertEquals("DISABLED_BY_MANIFEST", service.getStatus().syncState());
            service.executeHeartbeatNow();
            assertEquals(0, heartbeats.get());

            // 即使此前未缓存过停发指令，读取异常时也必须 fail-closed 暂停上报
            failReads.set(false);
            manifestEnabled.set(Boolean.TRUE);
            PresenceService enabledService = new PresenceService(
                    desktopProps(base),
                    flakyConfig,
                    new PresenceTransport(500, 800, 300, true),
                    Clock.systemUTC(),
                    "1.2.1", "win", "x64", "desktop", "", false
            );
            failReads.set(true);
            assertEquals("UNREACHABLE", enabledService.getStatus().syncState());
            enabledService.executeHeartbeatNow();
            assertEquals(0, heartbeats.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void slowResponseBodyRespectsTotalRequestTimeout() throws Exception {
        ExecutorService serverPool = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverPool);
        server.createContext("/v1/heartbeat", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                os.write("{\"onl".getBytes(StandardCharsets.UTF_8));
                os.flush();
                Thread.sleep(1500);
                os.write("ine\":9,\"windowMinutes\":22}".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Exception ignored) {
                // 客户端超时断开时忽略写流异常
            }
        });
        server.start();

        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PresenceTransport transport = new PresenceTransport(300, 300, 300, true);
            PresenceModels.PresencePayload payload = new PresenceModels.PresencePayload(
                    "00000000-0000-4000-8000-000000000001", "1.2.1", "win", "x64", "desktop"
            );

            long start = System.nanoTime();
            PresenceModels.HeartbeatTransportResult result = transport.sendHeartbeat(base, payload);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertFalse(result.ok(), "响应正文超时必须判定失败");
            assertTrue(elapsedMs < 900, "响应正文超时应尽快返回，实际耗时: " + elapsedMs + "ms");
        } finally {
            server.stop(0);
            serverPool.shutdownNow();
        }
    }

    @Test
    void staleHeartbeatResponseDoesNotOverwriteNewerSessionState() throws Exception {
        ExecutorService serverPool = Executors.newCachedThreadPool();
        ExecutorService clientPool = Executors.newSingleThreadExecutor();
        CountDownLatch firstRequestEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstFailure = new CountDownLatch(1);
        AtomicInteger callSeq = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverPool);
        server.createContext("/v1/heartbeat", ex -> {
            int seq = callSeq.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            if (seq == 1) {
                firstRequestEntered.countDown();
                try {
                    releaseFirstFailure.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                ex.sendResponseHeaders(500, -1);
                ex.close();
            } else {
                byte[] resp = "{\"online\":17,\"windowMinutes\":22}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, resp.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(resp);
                }
            }
        });
        server.createContext("/v1/leave", ex -> {
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.start();

        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PresenceService service = new PresenceService(
                    desktopProps(base),
                    configService,
                    new PresenceTransport(1000, 3000, 300, true),
                    Clock.systemUTC(),
                    "1.2.1", "win", "x64", "desktop", "", false
            );

            // 旧会话发起心跳并卡在远端
            Future<PresenceStatusDto> firstOnline = clientPool.submit(() -> service.updateMode("ONLINE"));
            assertTrue(firstRequestEntered.await(2, TimeUnit.SECONDS));

            // 用户快速切离线再切回在线，新会话成功拿到 17 人在线
            service.updateMode("OFFLINE");
            PresenceStatusDto secondOnline = service.updateMode("ONLINE");
            assertEquals("ONLINE", secondOnline.mode());
            assertEquals("OK", secondOnline.syncState());
            assertEquals(17, secondOnline.onlineCount());

            // 放行旧会话的失败响应，等待旧线程结束
            releaseFirstFailure.countDown();
            firstOnline.get(5, TimeUnit.SECONDS);

            // 新会话的 OK 与 17 人必须完好保留
            PresenceStatusDto afterStaleFailure = service.getStatus();
            assertEquals("ONLINE", afterStaleFailure.mode());
            assertEquals("OK", afterStaleFailure.syncState());
            assertEquals(17, afterStaleFailure.onlineCount());
        } finally {
            releaseFirstFailure.countDown();
            clientPool.shutdownNow();
            server.stop(0);
            serverPool.shutdownNow();
        }
    }
}
