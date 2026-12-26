package com.zeqi.application.notification;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.notification.channel.*;
import com.zeqi.application.notification.controller.NotificationController;
import com.zeqi.application.notification.dto.NotificationModels;
import com.zeqi.application.notification.dto.NotificationModels.*;
import com.zeqi.application.notification.entity.NotificationChannelEntity;
import com.zeqi.application.notification.entity.NotificationDeliveryLogEntity;
import com.zeqi.application.notification.mapper.NotificationChannelMapper;
import com.zeqi.application.notification.mapper.NotificationDeliveryLogMapper;
import com.zeqi.application.notification.service.NotificationDispatchService;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.worker.utils.Bot;
import com.sun.net.httpserver.HttpServer;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NotificationSystemTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void truncationPreservesSurrogatePairsWithinBothLimits() {
        String prefix = "A中";
        String emoji = "📈";
        String text = prefix + emoji + "🍀✨".repeat(80);
        String byteSuffix = "\n> ...(内容较长已截断，请打开择栖查看全部)";
        int prefixBytes = (prefix + emoji + byteSuffix).getBytes(StandardCharsets.UTF_8).length;

        for (int maxBytes = 0; maxBytes < prefixBytes + 8; maxBytes++) {
            String result = HttpNotificationSupport.truncateUtf8(text, maxBytes);
            assertTrue(StandardCharsets.UTF_8.newEncoder().canEncode(result));
            assertTrue(result.getBytes(StandardCharsets.UTF_8).length <= maxBytes);
        }
        assertEquals(prefix + emoji + byteSuffix, HttpNotificationSupport.truncateUtf8(text, prefixBytes));
        assertEquals(prefix + byteSuffix, HttpNotificationSupport.truncateUtf8(text, prefixBytes - 1));
        assertEquals(prefix, HttpNotificationSupport.truncateUtf8(text, 7));
        assertEquals(text, HttpNotificationSupport.truncateUtf8(text, text.getBytes(StandardCharsets.UTF_8).length));

        String charSuffix = "\n...(已截断，请打开择栖查看全部)";
        int charLimit = prefix.length() + emoji.length() + charSuffix.length();
        assertEquals(prefix + emoji + charSuffix, HttpNotificationSupport.truncateChars(text, charLimit));
        assertEquals(prefix + charSuffix, HttpNotificationSupport.truncateChars(text, charLimit - 1));
        assertEquals(prefix, HttpNotificationSupport.truncateChars(text, prefix.length() + 1));
    }

    @Test
    void serverChanValidatesBothSendKeyFormatsBeforeSending() {
        var sender = new ServerChanChannelSender();
        assertNull(sender.validateConfig(Map.of("sendKey", " SCT12345abc ")));
        assertNull(sender.validateConfig(Map.of("sendKey", "sctp9876tXYZ_-")));
        for (String invalid : List.of("", "SCTa bc", "SCTa?x=1", "SCTa#frag", "SCTa/b",
                "https://sctapi.ftqq.com/SCT12345abc.send", "sctpNotAnId", "sctp9876t")) {
            assertNotNull(sender.validateConfig(Map.of("sendKey", invalid)));
        }
    }

    @Test
    void genericWebhookValidatesOptionalAuthHeaderBeforeSending() {
        var sender = new GenericWebhookChannelSender();
        String url = "https://example.test/notify";
        assertNull(sender.validateConfig(Map.of("webhookUrl", url)));
        for (String name : List.of("", "Authorization", "X-API-Key", "X_Custom+Auth")) {
            assertNull(sender.validateConfig(Map.of("webhookUrl", url, "authHeader", name)));
        }
        for (String name : List.of("X Header", " X-Header", "X:Header", "认证", "X-Header\n", "Host")) {
            assertNotNull(sender.validateConfig(Map.of("webhookUrl", url, "authHeader", name)));
        }
    }

    @Test
    void channelSendersBuildValidPayloadsSignaturesAndEndpoints() throws Exception {
        NotificationMessage msg = NotificationMessage.builder()
                .eventType(NotificationModels.EVENT_HIGH_SCORE_JOB)
                .eventScope(NotificationModels.SCOPE_INSTANT_HIGH_SCORE)
                .title("命中 S 级好岗：高级产品经理（25-35K）")
                .stealthTitle("ZeQi · 新增 1 条高匹配线索")
                .markdown("## 🍀 命中 S 级好岗\n- **高级产品经理** `25-35K`")
                .stealthMarkdown("## ZeQi 实时线索提醒\n1. 某互联网企业 · S级 (88分)")
                .linkUrl("https://www.zhipin.com/job/123")
                .groupTag("择栖高分岗")
                .build();

        // 1. WeCom
        JsonNode wecom = MAPPER.readTree(WeComChannelSender.buildPayload(msg, false));
        assertEquals("markdown", wecom.path("msgtype").asText());
        assertTrue(wecom.path("markdown").path("content").asText().contains("高级产品经理"));

        // 2. Feishu + HMAC-SHA256 sign
        long tsSec = 1700000000L;
        JsonNode feishu = MAPPER.readTree(FeishuChannelSender.buildPayload(msg, false, "sec-demo", tsSec));
        assertEquals("interactive", feishu.path("msg_type").asText());
        assertEquals(String.valueOf(tsSec), feishu.path("timestamp").asText());
        assertEquals(FeishuChannelSender.computeSign(tsSec, "sec-demo"), feishu.path("sign").asText());

        // 3. DingTalk + keyword + sign query
        String signedUrl = DingTalkChannelSender.appendSignIfNeeded("https://oapi.dingtalk.com/robot/send?access_token=abc", "SEC123", 1700000000000L);
        assertTrue(signedUrl.contains("&timestamp=1700000000000&sign="));
        JsonNode ding = MAPPER.readTree(DingTalkChannelSender.buildPayload(msg, false, "求职"));
        assertTrue(ding.path("markdown").path("title").asText().startsWith("[求职]"));

        // 4. Bark endpoint resolution + stealth mode hides linkUrl and salary
        BarkChannelSender.EndpointAndKey barkEp = BarkChannelSender.resolveEndpoint(Map.of("pushUrl", "https://api.day.app/MyDeviceKey123/"));
        assertEquals("https://api.day.app/push", barkEp.url());
        assertEquals("MyDeviceKey123", barkEp.deviceKey());
        JsonNode barkStealth = MAPPER.readTree(BarkChannelSender.buildPayload(Map.of(), barkEp.deviceKey(), msg, true));
        assertEquals("ZeQi · 新增 1 条高匹配线索", barkStealth.path("title").asText());
        assertFalse(barkStealth.path("body").asText().contains("25-35K"));
        assertTrue(barkStealth.path("url").isMissingNode());

        // 5. PushPlus markdown / html
        JsonNode pp = MAPPER.readTree(PushPlusChannelSender.buildPayload(Map.of("token", "tok_abc"), msg, false));
        assertEquals("tok_abc", pp.path("token").asText());
        assertEquals("markdown", pp.path("template").asText());

        // 6. ServerChan Turbo vs ServerChan 3 auto-routing
        assertEquals("https://sctapi.ftqq.com/SCT12345abc.send", ServerChanChannelSender.resolveEndpoint("SCT12345abc"));
        assertEquals("https://9876.push.ft07.com/send/sctp9876tXYZ.send", ServerChanChannelSender.resolveEndpoint("sctp9876tXYZ"));

        // 7. Generic Webhook
        JsonNode wh = MAPPER.readTree(GenericWebhookChannelSender.buildPayload(msg, true));
        assertEquals("ZeQi", wh.path("source").asText());
        assertTrue(wh.path("stealthMode").asBoolean());
        assertTrue(wh.path("linkUrl").isMissingNode());

        // 8. Email SMTP validation & HTML rendering
        EmailSmtpChannelSender mail = new EmailSmtpChannelSender();
        assertNull(mail.validateConfig(Map.of(
                "host", "smtp.qq.com", "port", 465, "username", "me@qq.com", "password", "authcode123", "toAddress", "me@qq.com")));
        assertNotNull(mail.validateConfig(Map.of("host", "smtp.qq.com", "port", 465, "username", "invalid", "password", "x")));
        String html = EmailSmtpChannelSender.renderSimpleEmailHtml(msg.getTitle(), msg.getMarkdown());
        assertTrue(html.contains("#196b67"));
        assertTrue(html.contains("高级产品经理"));
        var mailSender = ReflectionTestUtils.<org.springframework.mail.javamail.JavaMailSenderImpl>invokeMethod(
                EmailSmtpChannelSender.class, "buildMailSender", "smtp.example.com", 587, "jobs@example.com", "demo", "STARTTLS");
        assertNotNull(mailSender);
        assertEquals("true", mailSender.getJavaMailProperties().getProperty("mail.smtp.ssl.checkserveridentity"));
        assertNull(mailSender.getJavaMailProperties().getProperty("mail.smtp.ssl.trust"));
    }

    @Test
    void outboundHttpRejectsRedirectsOversizedBodiesAndUndocumentedReceipts() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger destinationRequests = new AtomicInteger();
        server.createContext("/redirect", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/receiver");
                exchange.sendResponseHeaders(307, -1);
            }
        });
        server.createContext("/receiver", exchange -> {
            try (exchange) {
                destinationRequests.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.createContext("/large", exchange -> {
            try (exchange) {
                byte[] response = new byte[65_537];
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.createContext("/page", exchange -> {
            try (exchange) {
                byte[] response = "<html>本地模拟网关</html>".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertEquals(307, HttpNotificationSupport.postJson(base + "/redirect", "{}", Map.of()).statusCode());
            assertEquals(0, destinationRequests.get());
            assertThrows(IOException.class, () -> HttpNotificationSupport.postJson(base + "/large", "{}", Map.of()));
            assertFalse(new WeComChannelSender().send(Map.of("webhookUrl", base + "/page"),
                    NotificationMessage.builder().title("模拟测试").markdown("测试").build(), false).success());
            assertTrue(HttpNotificationSupport.checkJsonAcknowledgment("企微",
                    new HttpNotificationSupport.HttpResponseData(200, "{\"errcode\":0}"), 0, "errcode").success());
            assertFalse(HttpNotificationSupport.checkJsonAcknowledgment("企微",
                    new HttpNotificationSupport.HttpResponseData(200, "{\"ok\":true}"), 0, "errcode").success());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void quietHoursAndThresholdRulesBehaveAccurately() {
        NotificationPolicyDto policy = NotificationPolicyDto.defaults();
        assertEquals(5, policy.getInstantDailyMaxBatches());
        assertEquals(List.of("18:00"), policy.getDigestTimes());
        // 默认 22:30 - 08:30 跨午夜免打扰
        assertTrue(NotificationRhythmService.isWithinQuietHours(policy, LocalTime.of(23, 15)));
        assertTrue(NotificationRhythmService.isWithinQuietHours(policy, LocalTime.of(2, 0)));
        assertTrue(NotificationRhythmService.isWithinQuietHours(policy, LocalTime.of(8, 29)));
        assertFalse(NotificationRhythmService.isWithinQuietHours(policy, LocalTime.of(8, 30)));
        assertFalse(NotificationRhythmService.isWithinQuietHours(policy, LocalTime.of(14, 0)));
        assertFalse(NotificationRhythmService.isWithinQuietHours(policy, LocalTime.of(22, 29)));

        JobEvaluationEntity sClean = new JobEvaluationEntity();
        sClean.setGrade("S");
        sClean.setTotalScore(86.0);
        sClean.setVetoTriggered(0);
        assertTrue(NotificationRhythmService.meetsInstantThreshold(sClean, policy));

        JobEvaluationEntity sVetoed = new JobEvaluationEntity();
        sVetoed.setGrade("S");
        sVetoed.setTotalScore(88.0);
        sVetoed.setVetoTriggered(1);
        assertFalse(NotificationRhythmService.meetsInstantThreshold(sVetoed, policy));

        JobEvaluationEntity aClean = new JobEvaluationEntity();
        aClean.setGrade("A");
        aClean.setTotalScore(76.0);
        aClean.setVetoTriggered(0);
        assertFalse(NotificationRhythmService.meetsInstantThreshold(aClean, policy));

        policy.setInstantMinGrade("A");
        assertTrue(NotificationRhythmService.meetsInstantThreshold(aClean, policy));

        policy.setInstantMinGrade("CUSTOM");
        policy.setInstantMinScore(75.0);
        assertTrue(NotificationRhythmService.meetsInstantThreshold(aClean, policy));
        policy.setInstantMinScore(78.0);
        assertFalse(NotificationRhythmService.meetsInstantThreshold(aClean, policy));
    }

    @Test
    void schemaInitializerMigratesLegacyWeComHookIdempotently(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("legacy-notify.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile.toAbsolutePath().toString().replace('\\', '/'));

        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    CREATE TABLE config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        config_key TEXT,
                        config_value TEXT,
                        config_type TEXT,
                        category TEXT,
                        description TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
            stmt.executeUpdate("INSERT INTO config (config_key, config_value) VALUES ('HOOK_URL', 'https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=legacy123')");
            stmt.executeUpdate("INSERT INTO config (config_key, config_value) VALUES ('BOT_IS_SEND', '1')");
        }

        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();
        initializer.ensureSchema(); // 二次执行必须幂等

        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT name, channel_type, enabled, config_json FROM notification_channel")) {
            assertTrue(rs.next());
            assertEquals("WECOM", rs.getString("channel_type"));
            assertEquals(1, rs.getInt("enabled"));
            assertTrue(rs.getString("config_json").contains("legacy123"));
            assertFalse(rs.next(), "不应重复迁移");
        }
    }

    @Test
    void savedCredentialsAndVerificationFollowTheSavedEndpoint(@TempDir Path tempDir) throws Exception {
        SqlSessionTemplate sql = notificationDatabase(tempDir);
        NotificationChannelMapper channels = sql.getMapper(NotificationChannelMapper.class);
        NotificationDeliveryLogMapper logs = sql.getMapper(NotificationDeliveryLogMapper.class);
        AtomicBoolean slowTest = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        NotificationChannelSender mail = new EmailSmtpChannelSender() {
            @Override
            public SendResult send(Map<String, Object> config, NotificationMessage message, boolean stealth) {
                if (slowTest.get()) {
                    started.countDown();
                    await(release);
                }
                return SendResult.ok("模拟 SMTP 测试成功");
            }
        };
        NotificationChannelSender webhook = new GenericWebhookChannelSender() {
            @Override
            public SendResult send(Map<String, Object> config, NotificationMessage message, boolean stealth) {
                return SendResult.fail("测试地址 " + config.get("webhookUrl") + "，凭据 " + config.get("authToken"));
            }
        };
        ConfigService configService = mock(ConfigService.class);
        var dispatch = new NotificationDispatchService(channels, logs, configService,
                List.of(mail, webhook, new BarkChannelSender(), new FeishuChannelSender()));
        var smtp = dispatch.createChannel(ChannelUpsertRequest.builder().channelType(NotificationModels.TYPE_EMAIL_SMTP)
                .config(smtpConfig("smtp.example.com", "synthetic-first")).build());

        assertFalse(dispatch.testChannel(ChannelTestRequest.builder().channelId(smtp.getId())
                .config(smtpConfig("smtp.other.example", "")).build()).success());
        assertThrows(IllegalArgumentException.class, () -> dispatch.updateChannel(smtp.getId(),
                ChannelUpsertRequest.builder().config(smtpConfig("smtp.other.example", "")).build()));
        assertTrue(dispatch.testChannel(ChannelTestRequest.builder().channelId(smtp.getId()).build()).success());
        assertEquals(NotificationModels.STATUS_SENT, channels.selectById(smtp.getId()).getLastTestStatus());

        assertTrue(dispatch.testChannel(ChannelTestRequest.builder().channelId(smtp.getId())
                .config(smtpConfig("smtp.other.example", "synthetic-second")).build()).success());
        assertEquals("smtp.example.com", dispatch.listChannels().getFirst().getConfig().get("host"));

        slowTest.set(true);
        var pending = CompletableFuture.supplyAsync(() ->
                dispatch.testChannel(ChannelTestRequest.builder().channelId(smtp.getId()).build()));
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            dispatch.updateChannel(smtp.getId(), ChannelUpsertRequest.builder().enabled(false)
                    .privacyMode(NotificationModels.PRIVACY_STEALTH)
                    .config(smtpConfig("smtp.other.example", "synthetic-second")).build());
        } finally {
            release.countDown();
        }
        assertTrue(pending.get(5, TimeUnit.SECONDS).success());
        var changed = channels.selectById(smtp.getId());
        assertNull(changed.getLastTestStatus());
        assertEquals(0, changed.getEnabled());
        assertEquals(NotificationModels.PRIVACY_STEALTH, changed.getPrivacyMode());
        assertTrue(changed.getConfigJson().contains("synthetic-second"));

        String oldUrl = "https://notify.example.com/private/path?token=UrlSecret99";
        var hook = dispatch.createChannel(ChannelUpsertRequest.builder().channelType(NotificationModels.TYPE_WEBHOOK)
                .config(Map.of("webhookUrl", oldUrl, "authToken", "TestSecret99")).build());
        assertEquals("https://notify.example.com/****", hook.getConfig().get("webhookUrlMask"));
        assertFalse(dispatch.testChannel(ChannelTestRequest.builder().channelId(hook.getId())
                .config(Map.of("webhookUrl", "https://other.example.com/new", "authToken", "")).build()).success());
        SendResult failure = dispatch.testChannel(ChannelTestRequest.builder().channelId(hook.getId()).build());
        assertFalse(failure.message().contains("UrlSecret99"));
        assertFalse(failure.message().contains("TestSecret99"));
        assertTrue(dispatch.listRecentLogs(20).stream().noneMatch(l -> l.getErrorMessage() != null
                && l.getErrorMessage().contains("Secret99")));

        var bark = dispatch.createChannel(ChannelUpsertRequest.builder().channelType(NotificationModels.TYPE_BARK)
                .config(Map.of("serverUrl", "https://bark.example.com", "deviceKey", "OldBarkKey")).build());
        assertThrows(IllegalArgumentException.class, () -> dispatch.updateChannel(bark.getId(),
                ChannelUpsertRequest.builder().config(Map.of("serverUrl", "https://other.example.com")).build()));
        assertTrue(dispatch.updateChannel(bark.getId(), ChannelUpsertRequest.builder()
                .config(Map.of("serverUrl", "https://other.example.com", "deviceKey", "NewBarkKey"))
                .build()).getSecretFieldsPresent().get("deviceKey"));

        var feishu = dispatch.createChannel(ChannelUpsertRequest.builder().channelType(NotificationModels.TYPE_FEISHU)
                .config(Map.of("webhookUrl", "https://open.feishu.cn/open-apis/bot/v2/hook/old-hook", "secret", "OldFeishuSign"))
                .build());
        assertFalse(dispatch.testChannel(ChannelTestRequest.builder().channelId(feishu.getId())
                .config(Map.of("webhookUrl", "https://open.feishu.cn/open-apis/bot/v2/hook/new-hook", "secret", ""))
                .build()).success());
        assertThrows(IllegalArgumentException.class, () -> dispatch.updateChannel(feishu.getId(),
                ChannelUpsertRequest.builder()
                        .config(Map.of("webhookUrl", "https://open.feishu.cn/open-apis/bot/v2/hook/new-hook", "secret", ""))
                        .build()));
        assertTrue(dispatch.updateChannel(feishu.getId(), ChannelUpsertRequest.builder()
                .config(Map.of("webhookUrl", "https://open.feishu.cn/open-apis/bot/v2/hook/new-hook", "secret", "NewFeishuSign"))
                .build()).getSecretFieldsPresent().get("secret"));
    }

    @Test
    void deletingOrDisablingTheMigratedChannelDoesNotRestoreTheLegacyHook(@TempDir Path tempDir) throws Exception {
        SqlSessionTemplate sql = notificationDatabase(tempDir);
        ConfigService config = mock(ConfigService.class);
        when(config.getConfigValue("HOOK_URL")).thenReturn("http://127.0.0.1:1/unused");
        when(config.getConfigValue("BOT_IS_SEND")).thenReturn("1");
        when(config.getConfigValue(NotificationModels.CFG_LEGACY_WECOM_MIGRATED)).thenReturn("1");
        NotificationDispatchService dispatch = spy(new NotificationDispatchService(sql.getMapper(NotificationChannelMapper.class),
                sql.getMapper(NotificationDeliveryLogMapper.class), config, List.of(new WeComChannelSender())));
        var migrated = dispatch.createChannel(ChannelUpsertRequest.builder().channelType(NotificationModels.TYPE_WECOM)
                .config(Map.of("webhookUrl", "http://127.0.0.1:1/unused")).enabled(false).build());
        Object priorBot = ReflectionTestUtils.getField(Bot.class, "INSTANCE");
        try {
            Bot bot = new Bot(config);
            @SuppressWarnings("unchecked")
            ObjectProvider<NotificationDispatchService> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(dispatch);
            ReflectionTestUtils.setField(bot, "dispatchServiceProvider", provider);
            bot.sendMarkdownInstance("本地合成提醒");
            dispatch.deleteChannel(migrated.getId());
            bot.sendMessageInstance("本地合成提醒");
            verify(dispatch, times(2)).dispatch(any(NotificationMessage.class));
            assertFalse(bot.sendTestMessage(null).success());
        } finally {
            ReflectionTestUtils.setField(Bot.class, "INSTANCE", priorBot);
        }
    }

    @Test
    void dispatchPreservesSecretsIsolatesErrorsAndRhythmDeduplicatesJobs() {
        List<NotificationChannelEntity> channelStore = new ArrayList<>();
        List<NotificationDeliveryLogEntity> logStore = new ArrayList<>();
        AtomicInteger nextChannelId = new AtomicInteger(1);
        AtomicInteger nextLogId = new AtomicInteger(1);

        NotificationChannelMapper chMapper = mock(NotificationChannelMapper.class);
        NotificationDeliveryLogMapper logMapper = mock(NotificationDeliveryLogMapper.class);
        ConfigService configService = mock(ConfigService.class);

        Map<String, String> cfgKv = new HashMap<>();
        when(configService.getConfigValue(anyString())).thenAnswer(inv -> cfgKv.get(inv.getArgument(0)));
        when(configService.updateConfig(anyString(), anyString())).thenAnswer(inv -> {
            cfgKv.put(inv.getArgument(0), inv.getArgument(1));
            return true;
        });

        when(chMapper.insert(any(NotificationChannelEntity.class))).thenAnswer(inv -> {
            NotificationChannelEntity e = inv.getArgument(0);
            e.setId((long) nextChannelId.getAndIncrement());
            channelStore.add(e);
            return 1;
        });
        when(chMapper.updateById(any(NotificationChannelEntity.class))).thenAnswer(inv -> {
            NotificationChannelEntity e = inv.getArgument(0);
            channelStore.removeIf(x -> Objects.equals(x.getId(), e.getId()));
            channelStore.add(e);
            return 1;
        });
        when(chMapper.selectById(any())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            return channelStore.stream().filter(x -> Objects.equals(x.getId(), id)).findFirst().orElse(null);
        });
        when(chMapper.selectList(any())).thenAnswer(inv -> new ArrayList<>(channelStore));
        when(chMapper.selectCount(any())).thenAnswer(inv -> channelStore.stream().filter(x -> Integer.valueOf(1).equals(x.getEnabled())).count());

        Set<String> sentDedupKeys = new HashSet<>();
        when(logMapper.insert(any(NotificationDeliveryLogEntity.class))).thenAnswer(inv -> {
            NotificationDeliveryLogEntity e = inv.getArgument(0);
            e.setId((long) nextLogId.getAndIncrement());
            logStore.add(e);
            if (NotificationModels.STATUS_SENT.equals(e.getStatus()) && e.getDedupKey() != null) {
                sentDedupKeys.add(e.getDedupKey());
            }
            return 1;
        });
        when(logMapper.selectList(any())).thenAnswer(inv -> new ArrayList<>(logStore));
        when(logMapper.selectCount(any())).thenAnswer(inv -> {
            Object qw = inv.getArgument(0);
            if (qw instanceof com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> wrapper) {
                wrapper.getSqlSegment();
                var pairs = wrapper.getParamNameValuePairs();
                for (Object v : pairs.values()) {
                    if (v instanceof String s && sentDedupKeys.contains(s)) {
                        return 1L;
                    }
                }
            }
            return 0L;
        });

        List<String> capturedBarkTitles = new ArrayList<>();
        List<String> capturedEmailBodies = new ArrayList<>();

        NotificationChannelSender fakeBark = new NotificationChannelSender() {
            @Override public String channelType() { return NotificationModels.TYPE_BARK; }
            @Override public String displayName() { return "Bark"; }
            @Override public Set<String> secretFieldNames() { return Set.of("deviceKey"); }
            @Override public String validateConfig(Map<String, Object> c) { return c.get("deviceKey") == null ? "缺Key" : null; }
            @Override public SendResult send(Map<String, Object> c, NotificationMessage m, boolean stealth) {
                capturedBarkTitles.add(m.effectiveTitle(stealth));
                return SendResult.ok("ok");
            }
        };
        NotificationChannelSender failingWeCom = new NotificationChannelSender() {
            @Override public String channelType() { return NotificationModels.TYPE_WECOM; }
            @Override public String displayName() { return "WeCom"; }
            @Override public Set<String> secretFieldNames() { return Set.of("webhookUrl"); }
            @Override public String validateConfig(Map<String, Object> c) { return null; }
            @Override public SendResult send(Map<String, Object> c, NotificationMessage m, boolean stealth) {
                return SendResult.fail("模拟网络超时");
            }
        };
        NotificationChannelSender fakeEmail = new NotificationChannelSender() {
            @Override public String channelType() { return NotificationModels.TYPE_EMAIL_SMTP; }
            @Override public String displayName() { return "Email"; }
            @Override public Set<String> secretFieldNames() { return Set.of("password"); }
            @Override public String validateConfig(Map<String, Object> c) { return null; }
            @Override public SendResult send(Map<String, Object> c, NotificationMessage m, boolean stealth) {
                capturedEmailBodies.add(m.effectiveMarkdown(stealth));
                return SendResult.ok("ok");
            }
        };

        NotificationDispatchService dispatch = new NotificationDispatchService(
                chMapper, logMapper, configService, List.of(fakeBark, failingWeCom, fakeEmail));

        // 1. 创建通道并验证 GET 不回传明文秘钥、PUT 留空保留原秘钥
        NotificationChannelDto barkDto = dispatch.createChannel(ChannelUpsertRequest.builder()
                .name("我的 iPhone Bark")
                .channelType(NotificationModels.TYPE_BARK)
                .enabled(true)
                .config(Map.of("deviceKey", "SECRET_BARK_KEY_999"))
                .eventScopes(List.of(NotificationModels.SCOPE_INSTANT_HIGH_SCORE, NotificationModels.SCOPE_SYSTEM_ALERT))
                .privacyMode(NotificationModels.PRIVACY_STEALTH)
                .build());
        assertEquals("", barkDto.getConfig().get("deviceKey"));
        assertTrue(Boolean.TRUE.equals(barkDto.getSecretFieldsPresent().get("deviceKey")));

        dispatch.updateChannel(barkDto.getId(), ChannelUpsertRequest.builder()
                .name("我的 iPhone Bark（改名）")
                .config(Map.of("deviceKey", "")) // 留空保留原密钥
                .build());
        NotificationChannelEntity persisted = channelStore.stream().filter(x -> x.getId().equals(barkDto.getId())).findFirst().orElseThrow();
        assertTrue(persisted.getConfigJson().contains("SECRET_BARK_KEY_999"));

        // 添加一个会失败的企微通道和一个只订阅每日简报的邮箱通道
        dispatch.createChannel(ChannelUpsertRequest.builder()
                .name("故障企微")
                .channelType(NotificationModels.TYPE_WECOM)
                .enabled(true)
                .config(Map.of("webhookUrl", "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=bad"))
                .eventScopes(List.of(NotificationModels.SCOPE_INSTANT_HIGH_SCORE))
                .privacyMode(NotificationModels.PRIVACY_FULL)
                .build());
        dispatch.createChannel(ChannelUpsertRequest.builder()
                .name("QQ 简报邮箱")
                .channelType(NotificationModels.TYPE_EMAIL_SMTP)
                .enabled(true)
                .config(Map.of("host", "smtp.qq.com", "port", 465, "username", "a@qq.com", "password", "auth123"))
                .eventScopes(List.of(NotificationModels.SCOPE_DAILY_DIGEST))
                .privacyMode(NotificationModels.PRIVACY_FULL)
                .build());

        // 2. 构造 S 级岗位与 B 级岗位，验证高分即时推送 + 通道故障隔离 + 在岗隐身 + 邮箱不收即时推送
        BossJobDataEntity sJob = new BossJobDataEntity();
        sJob.setId(101L);
        sJob.setCompanyName("星辰科技");
        sJob.setJobName("高级增长运营");
        sJob.setSalary("22-30K");
        sJob.setIndustry("互联网");
        sJob.setLocation("杭州·西湖区");
        sJob.setDeliveryStatus("未投递");
        sJob.setObservationStatus(BossService.OBS_ACTIVE);
        sJob.setFirstSeenAt(LocalDateTime.of(2026, 11, 30, 11, 0));

        BossJobDataEntity bJob = new BossJobDataEntity();
        bJob.setId(102L);
        bJob.setCompanyName("普通公司");
        bJob.setJobName("初级运营");
        bJob.setSalary("8-10K");
        bJob.setDeliveryStatus("未投递");
        bJob.setObservationStatus(BossService.OBS_ACTIVE);
        bJob.setFirstSeenAt(LocalDateTime.of(2026, 11, 30, 11, 5));

        PlatformJobAdapter mockBossAdapter = mock(PlatformJobAdapter.class);
        when(mockBossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(mockBossAdapter.capabilities()).thenReturn(PlatformCapabilities.builder().platform("boss").build());
        CanonicalJob cjS = CanonicalJob.fromBossEntity(sJob);
        CanonicalJob cjB = CanonicalJob.fromBossEntity(bJob);
        when(mockBossAdapter.getJobById(101L)).thenReturn(cjS);
        when(mockBossAdapter.getJobById(102L)).thenReturn(cjB);
        when(mockBossAdapter.listAllJobs()).thenReturn(List.of(cjS, cjB));

        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(mockBossAdapter));
        JobEvaluationMapper evalMapper = mock(JobEvaluationMapper.class);

        JobEvaluationEntity evalS = new JobEvaluationEntity();
        evalS.setPlatform("boss");
        evalS.setJobKey(cjS.getJobKey());
        evalS.setTrackId(1L);
        evalS.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        evalS.setGrade("S");
        evalS.setTotalScore(88.5);
        evalS.setVetoTriggered(0);

        JobEvaluationEntity evalB = new JobEvaluationEntity();
        evalB.setPlatform("boss");
        evalB.setJobKey(cjB.getJobKey());
        evalB.setTrackId(1L);
        evalB.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        evalB.setGrade("B");
        evalB.setTotalScore(62.0);
        evalB.setVetoTriggered(0);

        when(evalMapper.selectList(any())).thenReturn(List.of(evalS, evalB));

        NotificationRhythmService rhythm = new NotificationRhythmService(dispatch, registry, evalMapper, null, null);
        // 在非免打扰时间 14:00 触发扫描推送
        DispatchSummary res = rhythm.evaluateAndPushNewJobs(
                "boss", Map.of(1L, List.of(101L, 102L)), List.of(), LocalDateTime.of(2026, 11, 30, 14, 0));

        assertFalse(res.isSkipped());
        assertEquals(2, res.getAttemptedChannels()); // Bark + 企微（不含仅订阅简报的邮箱）
        assertEquals(1, res.getSentChannels());      // 企微失败不影响 Bark 成功
        assertEquals(1, res.getFailedChannels());
        assertEquals(1, capturedBarkTitles.size());
        assertTrue(capturedBarkTitles.get(0).contains("ZeQi"), "隐身通道必须收到脱敏中性标题");
        assertFalse(capturedBarkTitles.get(0).contains("星辰科技"));
        assertTrue(capturedEmailBodies.isEmpty(), "仅订阅每日简报的邮箱不应收到即时推送");

        // 2B. 再次扫描同一岗位必须自动去重，不重复推送
        DispatchSummary dupRes = rhythm.evaluateAndPushNewJobs(
                "boss", Map.of(1L, List.of(101L, 102L)), List.of(), LocalDateTime.of(2026, 11, 30, 14, 30));
        assertTrue(dupRes.isSkipped());
        assertEquals(1, capturedBarkTitles.size());

        // 2C. 平台异常告警：首次发送成功，冷却期内第二次跳过
        DispatchSummary alert1 = rhythm.sendPlatformAlert(
                "zhilian", NotificationModels.EVENT_LOGIN_EXPIRED, "智联过期", LocalDateTime.of(2026, 11, 30, 15, 0));
        assertFalse(alert1.isSkipped());
        assertEquals(1, alert1.getSentChannels());
        DispatchSummary alert2 = rhythm.sendPlatformAlert(
                "zhilian", NotificationModels.EVENT_LOGIN_EXPIRED, "智联过期", LocalDateTime.of(2026, 11, 30, 15, 10));
        assertTrue(alert2.isSkipped());

        // 3. 验证每日简报精准只投递给订阅 DAILY_DIGEST 的 QQ 邮箱通道，且同时间点不重发
        DigestPreviewDto preview = rhythm.buildDailyDigest(
                LocalDateTime.of(2026, 11, 30, 18, 0), NotificationPolicyDto.defaults());
        assertTrue(preview.isHasContent());
        assertEquals(2, preview.getNewJobCount());
        assertEquals(1, preview.getHighScoreCount());
        assertTrue(preview.getMarkdown().contains("高级增长运营"));
        assertFalse(preview.getStealthMarkdown().contains("星辰科技"));

        DispatchSummary digestRes = rhythm.processScheduledDigestTick(LocalDateTime.of(2026, 11, 30, 18, 2));
        assertNotNull(digestRes);
        assertEquals(1, digestRes.getSentChannels());
        assertEquals(1, capturedEmailBodies.size());
        assertTrue(capturedEmailBodies.get(0).contains("高级增长运营"));

        DispatchSummary digestDup = rhythm.processScheduledDigestTick(LocalDateTime.of(2026, 11, 30, 18, 5));
        assertNull(digestDup, "同一简报时间点在当日不得重复发送");
    }

    @Test
    void policyWriteReportsPersistenceFailureAndRejectsAStaleRevision() {
        String key = NotificationModels.CFG_POLICY_JSON;
        var stored = new AtomicReference<>("{\"enabled\":false,\"digestTopN\":12}");
        var config = mock(ConfigService.class);
        when(config.getConfigValue(key)).thenAnswer(call -> stored.get());
        when(config.updateConfig(eq(key), anyString())).thenReturn(false).thenAnswer(call -> {
            stored.set(call.getArgument(1));
            return true;
        });
        var dispatch = new NotificationDispatchService(mock(NotificationChannelMapper.class),
                mock(NotificationDeliveryLogMapper.class), config, List.of());
        var rhythm = new NotificationRhythmService(dispatch, null, null, null, null);
        var controller = new NotificationController(dispatch, rhythm);
        var old = dispatch.readStoredPolicy();
        assertEquals(0L, old.getRevision());
        assertFalse(old.isEnabled());

        var edit = old.toBuilder().enabled(true).digestTimes(List.of("18:00", "18:00")).build();
        var failed = controller.updatePolicy(edit);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, failed.getStatusCode());
        assertEquals(false, failed.getBody().get("success"));
        assertEquals(old, dispatch.readStoredPolicy());

        var updated = controller.updatePolicy(edit);
        assertEquals(HttpStatus.OK, updated.getStatusCode());
        var saved = dispatch.readStoredPolicy();
        assertEquals(1L, saved.getRevision());
        assertTrue(saved.isEnabled());
        assertEquals(12, saved.getDigestTopN());
        assertEquals(List.of("18:00"), saved.getDigestTimes());
        assertEquals(saved, updated.getBody().get("policy"));

        var conflict = controller.updatePolicy(old);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        assertEquals(saved, conflict.getBody().get("policy"));
        assertEquals(saved, dispatch.readStoredPolicy());
        verify(config, times(2)).updateConfig(eq(key), anyString());

        var legacy = dispatch.updatePolicy(saved.toBuilder().revision(null).enabled(false).build());
        assertEquals(2L, legacy.getRevision());
        assertFalse(legacy.isEnabled());

        when(config.getConfigValue(key)).thenThrow(new IllegalStateException("模拟数据库读取失败"));
        assertThrows(IllegalStateException.class, () -> controller.getOverview(30));
        assertThrows(IllegalStateException.class, controller::previewDigest);
        assertThrows(IllegalStateException.class, controller::sendDigestNow);
        assertFalse(dispatch.getPolicy().isEnabled());
    }

    @Test
    void stealthContentDoesNotFallBackToFullTextOrHtml() {
        var message = NotificationMessage.builder().title("完整标题").plainText("完整内容")
                .html("<p>完整内容</p>").stealthMarkdown("**隐身内容**").build();

        assertEquals("完整标题", message.effectiveTitle(false));
        assertEquals("完整内容", message.effectiveMarkdown(false));
        assertEquals("ZeQi 通知提醒", message.effectiveTitle(true));
        assertEquals("隐身内容", message.effectivePlainText(true));
        assertNull(message.effectiveHtml(true));
        assertEquals("", NotificationMessage.builder().build().effectiveMarkdown(true));
    }

    @Test
    void dispatchUsesCurrentChannelsAfterAnEarlierChannelBlocks(@TempDir Path tempDir) throws Exception {
        var sql = notificationDatabase(tempDir);
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        List<String> deliveries = new ArrayList<>();
        var sender = new GenericWebhookChannelSender() {
            @Override
            public SendResult send(Map<String, Object> config, NotificationMessage message, boolean stealth) {
                Object endpoint = config.get("webhookUrl");
                deliveries.add(endpoint + " " + message.effectiveTitle(stealth));
                if ("https://example.com/first".equals(endpoint)) {
                    firstEntered.countDown();
                    await(releaseFirst);
                }
                return SendResult.ok("模拟成功");
            }
        };
        var dispatch = new NotificationDispatchService(sql.getMapper(NotificationChannelMapper.class),
                sql.getMapper(NotificationDeliveryLogMapper.class), null, List.of(sender));
        var first = createAlertChannel(dispatch, "first");
        var changed = createAlertChannel(dispatch, "changed");
        var disabled = createAlertChannel(dispatch, "disabled");
        var unsubscribed = createAlertChannel(dispatch, "unsubscribed");
        var deleted = createAlertChannel(dispatch, "deleted");
        var alert = NotificationMessage.builder().eventScope(NotificationModels.SCOPE_SYSTEM_ALERT)
                .eventType(NotificationModels.EVENT_LOGIN_EXPIRED).title("完整提醒").stealthTitle("隐身提醒").build();

        var pending = CompletableFuture.supplyAsync(() -> dispatch.dispatch(alert));
        try {
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
            dispatch.updateChannel(changed.getId(), ChannelUpsertRequest.builder()
                    .config(Map.of("webhookUrl", "https://example.com/replaced"))
                    .privacyMode(NotificationModels.PRIVACY_STEALTH).build());
            dispatch.toggleChannel(disabled.getId(), false);
            dispatch.updateChannel(unsubscribed.getId(), ChannelUpsertRequest.builder()
                    .eventScopes(List.of(NotificationModels.SCOPE_DAILY_DIGEST)).build());
            assertTrue(dispatch.deleteChannel(deleted.getId()));
        } finally {
            releaseFirst.countDown();
        }
        var result = pending.get(5, TimeUnit.SECONDS);
        assertEquals(2, result.getAttemptedChannels());
        assertEquals(2, result.getSentChannels());
        assertEquals(List.of(first.getId(), changed.getId()),
                result.getOutcomes().stream().map(ChannelSendOutcome::getChannelId).toList());
        assertEquals(List.of("https://example.com/first 完整提醒", "https://example.com/replaced 隐身提醒"), deliveries);
    }

    @Test
    void disablingGlobalPushStopsRemainingAutomaticRecipients(@TempDir Path tempDir) throws Exception {
        var sql = notificationDatabase(tempDir);
        var config = mock(ConfigService.class);
        String key = NotificationModels.CFG_POLICY_JSON;
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var sender = new GenericWebhookChannelSender() {
            @Override
            public SendResult send(Map<String, Object> config, NotificationMessage message, boolean stealth) {
                firstEntered.countDown();
                await(releaseFirst);
                return SendResult.ok("模拟成功");
            }
        };
        var dispatch = new NotificationDispatchService(sql.getMapper(NotificationChannelMapper.class),
                sql.getMapper(NotificationDeliveryLogMapper.class), config, List.of(sender));
        createAlertChannel(dispatch, "first");
        createAlertChannel(dispatch, "second");
        var alert = NotificationMessage.builder().eventScope(NotificationModels.SCOPE_SYSTEM_ALERT)
                .eventType(NotificationModels.EVENT_LOGIN_EXPIRED).title("测试提醒").build();

        var pending = CompletableFuture.supplyAsync(() -> dispatch.dispatch(alert));
        try {
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
            when(config.getConfigValue(key)).thenReturn("{\"enabled\":false}");
        } finally {
            releaseFirst.countDown();
        }
        assertEquals(1, pending.get(5, TimeUnit.SECONDS).getSentChannels());
        assertTrue(dispatch.dispatch(alert).isSkipped());
        assertEquals(2, dispatch.dispatch(alert, true).getSentChannels());
    }

    @Test
    void concurrentAlertsSuppressOnlyTheSameKeyAndReleaseItOnFailure() throws Exception {
        var dispatch = mock(NotificationDispatchService.class);
        when(dispatch.getPolicy()).thenReturn(NotificationPolicyDto.defaults());
        when(dispatch.hasEnabledChannelForScope(NotificationModels.SCOPE_SYSTEM_ALERT)).thenReturn(true);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        when(dispatch.dispatch(any(NotificationMessage.class))).thenAnswer(call -> {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                await(release);
                throw new IllegalStateException("模拟分发失败");
            }
            return DispatchSummary.builder().sentChannels(1).build();
        });
        var rhythm = new NotificationRhythmService(dispatch, null, null, null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 30, 15, 0);
        String login = NotificationModels.EVENT_LOGIN_EXPIRED;
        var first = CompletableFuture.supplyAsync(() -> rhythm.sendPlatformAlert("boss", login, "登录失效", now));
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(rhythm.sendPlatformAlert("boss", login, "重复登录失效", now).isSkipped());
            assertEquals(1, rhythm.sendPlatformAlert("boss", NotificationModels.EVENT_SECURITY_VERIFY, "验证", now).getSentChannels());
            assertEquals(1, rhythm.sendPlatformAlert("zhilian", login, "登录失效", now).getSentChannels());
        } finally {
            release.countDown();
        }
        assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
        assertEquals(1, rhythm.sendPlatformAlert("boss", login, "重试登录失效", now).getSentChannels());
        assertEquals(4, calls.get());
    }

    @Test
    void aiUpgradeRequiresCrossingTheCurrentThresholdInTheSameTrack() {
        var dispatch = mock(NotificationDispatchService.class);
        var policy = NotificationPolicyDto.builder().instantMinGrade("CUSTOM").instantMinScore(85).build();
        when(dispatch.getPolicy()).thenReturn(policy);
        when(dispatch.hasEnabledChannelForScope(NotificationModels.SCOPE_INSTANT_HIGH_SCORE)).thenReturn(true);
        when(dispatch.dispatch(any(NotificationMessage.class))).thenReturn(DispatchSummary.builder().sentChannels(1).build());

        LocalDateTime now = LocalDateTime.of(2026, 11, 30, 14, 0);
        var job = notificationJob(1L, "测试公司", now.minusHours(1));
        var mapper = mock(JobEvaluationMapper.class);
        var otherTrack = evaluation(job, 1, ScoringModels.STAGE_PRE_SCREEN, "B", 72, false);
        var alreadyHigh = evaluation(job, 2, ScoringModels.STAGE_PRE_SCREEN, "A", 85, false);
        var vetoed = evaluation(job, 2, ScoringModels.STAGE_PRE_SCREEN, "B", 78, true);
        var belowThreshold = evaluation(job, 2, ScoringModels.STAGE_PRE_SCREEN, "B", 80, false);
        var ai = evaluation(job, 2, ScoringModels.STAGE_AI_DEEP, "S", 85, false);
        var vetoedAi = evaluation(job, 2, ScoringModels.STAGE_AI_DEEP, "S", 91, true);
        when(mapper.selectList(any())).thenReturn(List.of(otherTrack, ai))
                .thenReturn(List.of(otherTrack, alreadyHigh, ai))
                .thenReturn(List.of(vetoed, ai))
                .thenReturn(List.of(otherTrack, belowThreshold, ai));
        var rhythm = new NotificationRhythmService(dispatch, new PlatformJobAdapterRegistry(List.of(bossAdapter(job))),
                mapper, null, null);

        assertTrue(rhythm.evaluateAndPushAiUpgrade("boss", job, ai, 2, now).isSkipped());
        assertTrue(rhythm.evaluateAndPushAiUpgrade("boss", job, ai, 2, now).isSkipped());
        assertTrue(rhythm.evaluateAndPushAiUpgrade("boss", job, ai, 2, now).isSkipped());
        assertTrue(rhythm.evaluateAndPushAiUpgrade("boss", job, vetoedAi, 2, now).isSkipped());
        assertEquals(1, rhythm.evaluateAndPushAiUpgrade("boss", job, ai, 2, now).getSentChannels());
        verify(dispatch, times(1)).dispatch(argThat(message -> NotificationModels.EVENT_AI_UPGRADE_JOB.equals(message.getEventType())));
    }

    @Test
    void scanAndAiShareOneSlotAndJobDedupWithRealLogs(@TempDir Path tempDir) throws Exception {
        SqlSessionTemplate sql = notificationDatabase(tempDir);
        NotificationDeliveryLogMapper logs = sql.getMapper(NotificationDeliveryLogMapper.class);
        CountDownLatch senderEntered = new CountDownLatch(1);
        CountDownLatch releaseSender = new CountDownLatch(1);
        NotificationChannelSender sender = new GenericWebhookChannelSender() {
            @Override
            public SendResult send(Map<String, Object> config, NotificationMessage message, boolean stealth) {
                senderEntered.countDown();
                await(releaseSender);
                return SendResult.ok("模拟成功");
            }
        };
        var dispatch = spy(new NotificationDispatchService(sql.getMapper(NotificationChannelMapper.class),
                logs, null, List.of(sender)));
        NotificationPolicyDto policy = NotificationPolicyDto.defaults();
        policy.setInstantDailyMaxBatches(1);
        policy.setInstantIncludeAiUpgrade(true);
        policy.setQuietHoursEnabled(false);
        doReturn(policy).when(dispatch).getPolicy();
        dispatch.createChannel(ChannelUpsertRequest.builder().channelType(NotificationModels.TYPE_WEBHOOK)
                .config(Map.of("webhookUrl", "https://example.com/local-test")).build());

        LocalDateTime now = LocalDate.now().atTime(13, 0);
        var first = notificationJob(1L, "星辰公司", now.minusHours(1));
        var second = notificationJob(2L, "海港公司", now.minusHours(1));
        var adapter = bossAdapter(first, second);
        var mapper = mock(JobEvaluationMapper.class);
        var firstPre = evaluation(first, 1, ScoringModels.STAGE_PRE_SCREEN, "S", 90, false);
        var firstPreTrackTwo = evaluation(first, 2, ScoringModels.STAGE_PRE_SCREEN, "A", 81, false);
        var firstAi = evaluation(first, 2, ScoringModels.STAGE_AI_DEEP, "S", 95, false);
        var secondPre = evaluation(second, 1, ScoringModels.STAGE_PRE_SCREEN, "S", 91, false);
        when(mapper.selectList(any())).thenReturn(List.of(firstPre, firstPreTrackTwo, firstAi, secondPre));
        var rhythm = new NotificationRhythmService(dispatch, new PlatformJobAdapterRegistry(List.of(adapter)), mapper, null, null);

        var ai = CompletableFuture.supplyAsync(() -> rhythm.evaluateAndPushAiUpgrade("boss", first, firstAi, 2, now));
        assertTrue(senderEntered.await(5, TimeUnit.SECONDS));
        var scan = CompletableFuture.supplyAsync(() ->
                rhythm.evaluateAndPushNewJobs("boss", Map.of(1L, List.of(second.getId())), List.of(), now));
        releaseSender.countDown();
        assertEquals(1, ai.get(5, TimeUnit.SECONDS).getSentChannels());
        assertTrue(scan.get(5, TimeUnit.SECONDS).isSkipped());

        policy.setInstantDailyMaxBatches(3);
        assertTrue(rhythm.evaluateAndPushNewJobs("boss", Map.of(1L, List.of(first.getId())), List.of(), now).isSkipped());
        dispatch.recordJobDedupMarker("synthetic-marker");
        var legacyMarker = new NotificationDeliveryLogEntity();
        legacyMarker.setEventType(NotificationModels.EVENT_HIGH_SCORE_JOB);
        legacyMarker.setDedupKey("legacy-marker");
        legacyMarker.setStatus(NotificationModels.STATUS_SENT);
        legacyMarker.setCreatedAt(now.toLocalDate() + " 12:00:00");
        logs.insert(legacyMarker);
        assertEquals(1, dispatch.countSentBatchesToday(
                List.of(NotificationModels.EVENT_HIGH_SCORE_JOB, NotificationModels.EVENT_AI_UPGRADE_JOB), now.toLocalDate()));
    }

    @Test
    void digestUsesPreviousSlotAndKeepsTheBestEligibleDirection() {
        var dispatch = mock(NotificationDispatchService.class);
        NotificationPolicyDto policy = NotificationPolicyDto.defaults();
        policy.setDigestTimes(List.of("18:00"));
        when(dispatch.getPolicy()).thenReturn(policy);
        when(dispatch.hasEnabledChannelForScope(anyString())).thenReturn(true);
        when(dispatch.hasProcessedDedupKey("DIGEST:2026-11-29:18:00")).thenReturn(true);
        when(dispatch.dispatch(any(NotificationMessage.class), eq(false)))
                .thenReturn(DispatchSummary.builder().sentChannels(1).build());

        LocalDateTime slot = LocalDateTime.of(2026, 11, 30, 18, 0);
        var overnight = notificationJob(1L, "夜间公司", slot.minusHours(19));
        var blacklisted = notificationJob(2L, "黑名单公司", slot.minusHours(2));
        var old = notificationJob(3L, "上一时段公司", slot.minusHours(25));
        var adapter = bossAdapter(overnight, blacklisted, old);
        when(adapter.getBlackCompanies()).thenReturn(Set.of("黑名单公司"));
        var mapper = mock(JobEvaluationMapper.class);
        var vetoedAi = evaluation(overnight, 1, ScoringModels.STAGE_AI_DEEP, "S", 99, true);
        var goodTrack = evaluation(overnight, 2, ScoringModels.STAGE_PRE_SCREEN, "S", 91, false);
        var oldAi = evaluation(blacklisted, 1, ScoringModels.STAGE_AI_DEEP, "S", 97, false);
        when(mapper.selectList(any())).thenReturn(List.of(vetoedAi, goodTrack, oldAi));
        var rhythm = new NotificationRhythmService(dispatch, new PlatformJobAdapterRegistry(List.of(adapter)), mapper, null, null);

        assertNull(rhythm.processScheduledDigestTick(slot.minusSeconds(30)));
        var preview = rhythm.buildDailyDigest(slot, policy);
        assertEquals(1, preview.getNewJobCount());
        assertEquals(1, preview.getHighScoreCount());
        assertTrue(preview.getMarkdown().contains("夜间公司"));
        assertFalse(preview.getMarkdown().contains("黑名单公司"));
        assertFalse(preview.getMarkdown().contains("上一时段公司"));
        assertTrue(rhythm.evaluateAndPushAiUpgrade("boss", blacklisted, oldAi, 1, slot).isSkipped());
        assertNotNull(rhythm.processScheduledDigestTick(slot));
        verify(dispatch).dispatch(any(NotificationMessage.class), eq(false));
    }

    @Test
    void digestPlanIncludesYesterdayThroughoutTheCatchUpWindow() {
        var dispatch = mock(NotificationDispatchService.class);
        var policy = NotificationPolicyDto.defaults();
        policy.setDigestTimes(List.of("23:55", "00:05"));
        when(dispatch.readStoredPolicy()).thenReturn(policy);
        when(dispatch.hasEnabledChannelForScope(anyString())).thenReturn(true);
        var rhythm = new NotificationRhythmService(dispatch, null, null, null, null);

        var evening = LocalDateTime.of(2026, 12, 31, 23, 55);
        var morning = evening.plusMinutes(10);
        assertEquals(evening.toString(), rhythm.digestPlan(evening.plusMinutes(15)).nextAt());
        assertEquals(morning.toString(), rhythm.digestPlan(evening.plusMinutes(15).plusSeconds(1)).nextAt());
        assertEquals(evening.plusDays(1).toString(), rhythm.digestPlan(morning.plusMinutes(16)).nextAt());
    }

    @Test
    void digestCatchesUpInChronologicalOrderAcrossMidnight() {
        var dispatch = mock(NotificationDispatchService.class);
        var policy = NotificationPolicyDto.defaults();
        policy.setDigestTimes(List.of("00:05", "23:55"));
        when(dispatch.getPolicy()).thenReturn(policy);
        when(dispatch.readStoredPolicy()).thenReturn(policy);
        when(dispatch.hasEnabledChannelForScope(anyString())).thenReturn(true);
        List<NotificationMessage> sent = new ArrayList<>();
        when(dispatch.hasProcessedDedupKey(anyString())).thenAnswer(inv ->
                sent.stream().anyMatch(msg -> msg.getDedupKey().equals(inv.getArgument(0))));
        when(dispatch.dispatch(any(NotificationMessage.class), eq(false))).thenAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return DispatchSummary.builder().sentChannels(1).build();
        });

        var now = LocalDateTime.of(2026, 12, 1, 0, 6);
        var before = notificationJob(1L, "晚间公司", now.minusMinutes(11));
        var after = notificationJob(2L, "凌晨公司", now.minusMinutes(5));
        var mapper = mock(JobEvaluationMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of(
                evaluation(before, 1, ScoringModels.STAGE_PRE_SCREEN, "S", 91, false),
                evaluation(after, 1, ScoringModels.STAGE_PRE_SCREEN, "S", 90, false)));
        var rhythm = new NotificationRhythmService(dispatch,
                new PlatformJobAdapterRegistry(List.of(bossAdapter(before, after))), mapper, null, null);

        assertNotNull(rhythm.processScheduledDigestTick(now));
        var nextAfterFirst = rhythm.digestPlan(now).nextAt();
        assertNotNull(rhythm.processScheduledDigestTick(now));
        assertNull(rhythm.processScheduledDigestTick(now));
        assertEquals(2, sent.size());
        assertAll(
                () -> assertEquals("DIGEST:2026-11-30:23:55", sent.get(0).getDedupKey()),
                () -> assertEquals("2026-12-01T00:05", nextAfterFirst),
                () -> assertEquals("DIGEST:2026-12-01:00:05", sent.get(1).getDedupKey()),
                () -> assertTrue(sent.get(0).getMarkdown().contains("晚间公司")),
                () -> assertFalse(sent.get(0).getMarkdown().contains("凌晨公司")),
                () -> assertFalse(sent.get(1).getMarkdown().contains("晚间公司")),
                () -> assertTrue(sent.get(1).getMarkdown().contains("凌晨公司")),
                () -> assertEquals(1, sent.stream().filter(msg -> msg.getMarkdown().contains("晚间公司")).count()));
        assertEquals("2026-12-01T23:55", rhythm.digestPlan(now).nextAt());
    }

    @Test
    void scheduledDigestReturnsWhileTheChannelIsStillSending() throws Exception {
        var dispatch = mock(NotificationDispatchService.class);
        NotificationPolicyDto policy = NotificationPolicyDto.defaults();
        policy.setDigestTimes(List.of(LocalTime.now().withSecond(0).withNano(0).toString()));
        policy.setDigestSkipWhenEmpty(false);
        when(dispatch.getPolicy()).thenReturn(policy);
        when(dispatch.hasEnabledChannelForScope(NotificationModels.SCOPE_DAILY_DIGEST)).thenReturn(true);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        when(dispatch.dispatch(any(NotificationMessage.class), eq(false))).thenAnswer(call -> {
            entered.countDown();
            try {
                await(release);
                return DispatchSummary.builder().sentChannels(1).build();
            } finally {
                finished.countDown();
            }
        });
        var rhythm = new NotificationRhythmService(dispatch, null, null, null, null);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(2), rhythm::tickDailyDigest);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            rhythm.tickDailyDigest();
            verify(dispatch, times(1)).dispatch(any(NotificationMessage.class), eq(false));
        } finally {
            release.countDown();
        }
        assertTrue(finished.await(5, TimeUnit.SECONDS));
    }

    private static NotificationChannelDto createAlertChannel(NotificationDispatchService dispatch, String alias) {
        return dispatch.createChannel(ChannelUpsertRequest.builder().name(alias).channelType(NotificationModels.TYPE_WEBHOOK)
                .config(Map.of("webhookUrl", "https://example.com/" + alias))
                .eventScopes(List.of(NotificationModels.SCOPE_SYSTEM_ALERT)).build());
    }

    private static BossJobDataEntity notificationJob(long id, String company, LocalDateTime firstSeenAt) {
        var job = new BossJobDataEntity();
        job.setId(id);
        job.setEncryptId("synthetic-" + id);
        job.setCompanyName(company);
        job.setJobName("测试岗位");
        job.setDeliveryStatus("未投递");
        job.setObservationStatus(BossService.OBS_ACTIVE);
        job.setFirstSeenAt(firstSeenAt);
        return job;
    }

    private static PlatformJobAdapter bossAdapter(BossJobDataEntity... jobs) {
        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        var canonical = Arrays.stream(jobs).map(CanonicalJob::fromBossEntity).toList();
        when(adapter.listAllJobs()).thenReturn(canonical);
        for (CanonicalJob job : canonical) {
            when(adapter.getJobById(job.getId())).thenReturn(job);
        }
        return adapter;
    }

    private static JobEvaluationEntity evaluation(BossJobDataEntity job, long track, String stage, String grade, double score, boolean veto) {
        var evaluation = new JobEvaluationEntity();
        evaluation.setJobKey(BossService.buildBossJobKey(job));
        evaluation.setPlatform(ScoringModels.PLATFORM_BOSS);
        evaluation.setTrackId(track);
        evaluation.setEvalStage(stage);
        evaluation.setGrade(grade);
        evaluation.setTotalScore(score);
        evaluation.setVetoTriggered(veto ? 1 : 0);
        return evaluation;
    }

    private static Map<String, Object> smtpConfig(String host, String password) {
        return Map.of("host", host, "port", 465, "username", "notify@example.com", "password", password);
    }

    private static SqlSessionTemplate notificationDatabase(Path tempDir) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("notifications.db"));
        new ScoringSchemaInitializer(ds).ensureSchema();
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setEnvironment(new Environment("notification-test", new SpringManagedTransactionFactory(), ds));
        config.addMapper(NotificationChannelMapper.class);
        config.addMapper(NotificationDeliveryLogMapper.class);
        return new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
