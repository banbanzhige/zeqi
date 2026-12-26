package com.zeqi.worker.boss;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.Cookie;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.diagnostics.DiagnosticLogSanitizer;
import com.zeqi.application.diagnostics.DiagnosticMode;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.BossMonitorScheduler;
import com.zeqi.worker.service.BossJobService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class BossRiskDetectorAndCooldownTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsBoss403AccountRestrictedAndVerifyUrlsAcrossAllChannels() {
        String boss403 = "https://www.zhipin.com/web/passport/zp/403.html?t=123&code=32";
        assertTrue(BossRiskDetector.isBossRiskUrl(boss403));
        assertTrue(BossRiskDetector.isBossAccountRestrictedUrl(boss403));
        assertTrue(PlaywrightPlatformCommFetcher.isBossLoginOrVerifyUrl(boss403));
        assertTrue(com.zeqi.worker.search.PlaywrightTargetedSearchClient.isSecurityVerifyUrl(boss403));
        assertTrue(com.zeqi.worker.utils.PlatformWebReadUtils.isCommonVerificationUrl(boss403));

        assertTrue(BossRiskDetector.isBossRiskUrl("https://www.zhipin.com/web/passport/zp/verify.html"));
        assertFalse(BossRiskDetector.isBossAccountRestrictedUrl("https://www.zhipin.com/web/passport/zp/verify.html"));
        assertTrue(BossRiskDetector.isBossRiskUrl("https://www.zhipin.com/web/user/safe/verify-slider?callbackUrl=abc"));
        assertTrue(BossRiskDetector.isBossRiskUrl("https://www.zhipin.com/web/passport/zp/security"));

        assertFalse(BossRiskDetector.isBossRiskUrl("https://www.zhipin.com/web/geek/jobs"));
        assertFalse(BossRiskDetector.isBossRiskUrl("https://example.com/web/passport/zp/403.html"));
    }

    @Test
    void extractsAccountRestrictedRecoveryTimeWithBufferAndCap() {
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        Instant now = LocalDateTime.of(2026, 12, 26, 8, 1, 0).atZone(zone).toInstant();
        String pageText = "访问受限\n抱歉，您暂时无法访问此页面\n您的账户存在异常行为，已暂时被限制访问！\n将于 2026-12-28 20:37 恢复正常\n请勿频繁提交刷新请求，耐心等待";

        assertTrue(BossRiskDetector.isBossAccountRestrictedText(pageText));
        Optional<Instant> parsed = BossRiskDetector.extractAccountRestrictedRecoveryTime(pageText, now, zone);
        assertTrue(parsed.isPresent());
        Instant expected = LocalDateTime.of(2026, 12, 28, 20, 42, 0).atZone(zone).toInstant();
        assertEquals(expected, parsed.get());

        // 超出 14 天上限应被安全截断
        String farFuture = "将于 2027-06-01 12:00 恢复正常";
        Optional<Instant> capped = BossRiskDetector.extractAccountRestrictedRecoveryTime(farFuture, now, zone);
        assertTrue(capped.isPresent());
        assertEquals(now.plus(Duration.ofDays(BossRiskDetector.MAX_DYNAMIC_COOLDOWN_DAYS)), capped.get());

        // 过去时间忽略
        String past = "将于 2026-12-25 20:37 恢复正常";
        assertTrue(BossRiskDetector.extractAccountRestrictedRecoveryTime(past, now, zone).isEmpty());
    }

    @Test
    void platformRiskCooldownPersistsDynamicWindowAndMigratesLegacyTwoColumnTable() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("cooldown_403.db"));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            // 模拟历史旧库仅含 2 列
            stmt.execute("""
                    CREATE TABLE platform_risk_cooldown (
                        platform TEXT PRIMARY KEY,
                        last_paused_at_ms INTEGER NOT NULL
                    )
                    """);
        }

        PlatformRiskCooldown cooldown = new PlatformRiskCooldown(ds);
        Instant pausedAt = Instant.parse("2026-12-26T00:01:00Z");
        Instant until72h = pausedAt.plus(Duration.ofHours(72));
        String reason = "Boss直聘提示账户访问受限（403），预计 2026-12-28 20:37 恢复正常";

        cooldown.recordPause("boss", pausedAt, until72h, reason);

        // 超过默认 24h 后仍在 72h 动态冷却窗内
        Instant after30h = pausedAt.plus(Duration.ofHours(30));
        assertTrue(cooldown.isActive("boss", after30h));
        Optional<PlatformRiskCooldown.CooldownState> active = cooldown.getActiveState("boss", after30h);
        assertTrue(active.isPresent());
        assertEquals(until72h, active.get().cooldownUntil());
        assertEquals(reason, active.get().pauseReason());

        // 超过 72h 后自动失效
        assertFalse(cooldown.isActive("boss", until72h.plusSeconds(1)));

        // 重建实例（模拟重启后）仍能完整读取冷却窗与原因
        PlatformRiskCooldown reopened = new PlatformRiskCooldown(ds);
        assertTrue(reopened.isActive("boss", after30h));
        assertEquals(reason, reopened.getActiveState("boss", after30h).orElseThrow().pauseReason());
    }

    @Test
    void observeBossLoginNeverMarksBoss403PageAsSignedInEvenWithValidAuthCookies() {
        PlaywrightManager pm = new PlaywrightManager();
        try {
            BrowserContext ctx = mock(BrowserContext.class);
            Cookie wt2 = new Cookie("wt2", "valid-token");
            wt2.setDomain(".zhipin.com");
            wt2.setExpires((double) (Instant.now().plusSeconds(360000).getEpochSecond()));
            when(ctx.cookies()).thenReturn(List.of(wt2));
            ReflectionTestUtils.setField(pm, "context", ctx);

            Page page = mock(Page.class);
            when(page.isClosed()).thenReturn(false);
            when(page.url()).thenReturn("https://www.zhipin.com/web/passport/zp/403.html?code=32");
            Locator emptyLocator = mock(Locator.class);
            when(page.locator(any())).thenReturn(emptyLocator);

            Object state = ReflectionTestUtils.invokeMethod(pm, "observeBossLogin", page);
            assertNotNull(state);
            assertEquals("UNKNOWN", state.toString(), "Boss 403 访问受限页绝不可被误判为 SIGNED_IN");
        } finally {
            pm.destroy();
        }
    }

    @Test
    void bossMonitorSchedulerHydratesPausedByRiskAndReasonFromPersistedCooldown() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("scheduler_403.db"));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE platform_risk_cooldown (
                        platform TEXT PRIMARY KEY,
                        last_paused_at_ms INTEGER NOT NULL
                    )
                    """);
        }
        PlatformRiskCooldown cooldown = new PlatformRiskCooldown(ds);
        String reason = "Boss直聘提示账户访问受限（403），预计 2026-12-28 20:37 恢复正常";
        cooldown.recordPause("boss", Instant.now(), Instant.now().plus(Duration.ofHours(48)), reason);

        PlaywrightManager pm = mock(PlaywrightManager.class);
        ConfigService configService = mock(ConfigService.class);
        BossConfig cfg = new BossConfig();
        cfg.setMonitorEnabled(true);
        cfg.setMonitorActiveHours("00:00-23:59");
        when(configService.getBossConfig()).thenReturn(cfg);
        BossService bossService = mock(BossService.class);

        BossJobService jobService = new BossJobService(pm, configService, bossService, cooldown, null, null, null);
        BossMonitorScheduler scheduler = new BossMonitorScheduler(configService, bossService, jobService, pm);

        Map<String, Object> snap = scheduler.getStatusSnapshot(true);
        assertEquals(true, snap.get("pausedByRisk"));
        assertEquals(true, snap.get("inRiskCooldown"));
        assertEquals(reason, snap.get("pauseReason"));
        assertNull(snap.get("nextScanAt"));
    }

    @Test
    void callOnPlaywrightBoundedThrowsStalledExceptionAndRecordsDiagnosticWhenThreadHangs() throws Exception {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserDiagnosticsService diag = new BrowserDiagnosticsService(new DiagnosticLogSanitizer(), Optional.empty());
        diag.setMode(DiagnosticMode.DETAILED);
        ReflectionTestUtils.setField(pm, "diagnosticsService", diag);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread blocker = Thread.ofVirtual().start(() -> {
            try {
                pm.runOnPlaywright(() -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });
            } catch (RuntimeException ignored) {
            }
        });
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            PlaywrightManager.PlaywrightStalledException ex = assertThrows(
                    PlaywrightManager.PlaywrightStalledException.class,
                    () -> pm.callOnPlaywrightBounded("readonly-step", Duration.ofMillis(200), () -> "never")
            );
            assertEquals("readonly-step", ex.operationLabel());
            assertTrue(diag.getRecentEvents(10).stream()
                    .anyMatch(e -> "PLAYWRIGHT_THREAD_STALLED".equals(e.code())));
        } finally {
            release.countDown();
            blocker.join(3_000);
            pm.destroy();
        }
    }

    @Test
    void bossMonitorSchedulerAutoResumesAfter403CooldownExpires() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("scheduler_auto_resume.db"));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE platform_risk_cooldown (
                        platform TEXT PRIMARY KEY,
                        last_paused_at_ms INTEGER NOT NULL
                    )
                    """);
        }
        PlatformRiskCooldown cooldown = new PlatformRiskCooldown(ds);

        PlaywrightManager pm = mock(PlaywrightManager.class);
        when(pm.ensureLoggedInOrWake("boss")).thenReturn(true);
        ConfigService configService = mock(ConfigService.class);
        BossConfig cfg = new BossConfig();
        cfg.setMonitorEnabled(true);
        cfg.setMonitorActiveHours("00:00-23:59");
        when(configService.getBossConfig()).thenReturn(cfg);
        BossService bossService = mock(BossService.class);

        BossJobService jobService = mock(BossJobService.class);
        Instant futureUntil = Instant.now().plus(Duration.ofHours(72));
        String reason = "Boss直聘提示账户访问受限（403），预计 2026-12-28 20:37 恢复正常";
        when(jobService.executeMonitorScan(any(), eq("MANUAL"))).thenAnswer(inv -> {
            cooldown.recordPause("boss", Instant.now(), futureUntil, reason);
            return new Boss.RunSummary(Boss.ExecutionMode.MONITOR_SCAN, 0, 0, 0, 0, true, false, List.of())
                    .withRiskPauseDetails(futureUntil, reason);
        });
        when(jobService.isInRiskCooldown()).thenAnswer(inv -> cooldown.isActive("boss", Instant.now()));
        when(jobService.getActiveRiskCooldownState()).thenAnswer(inv -> cooldown.getActiveState("boss", Instant.now()));

        BossMonitorScheduler scheduler = new BossMonitorScheduler(configService, bossService, jobService, pm);
        assertEquals(true, scheduler.triggerScanNow(null).get("success"));
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (!Boolean.TRUE.equals(scheduler.getStatusSnapshot(true).get("pausedByRisk"))) {
                Thread.sleep(10);
            }
        });
        Map<String, Object> during = scheduler.getStatusSnapshot(true);
        assertEquals(true, during.get("inRiskCooldown"));
        assertEquals(true, during.get("pausedByRisk"));
        assertNull(during.get("nextScanAt"));

        // 模拟 72 小时冷却已到期
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            long expiredMs = Instant.now().minus(Duration.ofHours(1)).toEpochMilli();
            stmt.executeUpdate("UPDATE platform_risk_cooldown SET last_paused_at_ms = " + expiredMs
                    + ", cooldown_until_ms = " + expiredMs + " WHERE platform = 'boss'");
        }
        Map<String, Object> afterExpiry = scheduler.getStatusSnapshot(true);
        assertEquals(false, afterExpiry.get("inRiskCooldown"));
        assertEquals(false, afterExpiry.get("pausedByRisk"), "403 冷却到期后应自动解除 pausedByRisk，不可永久暂停");
    }

    @Test
    void checkLoginStatusDoesNotInfinitelyRenewCooldownForSameUnrefreshed403Page() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("no_infinite_renew.db"));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE platform_risk_cooldown (
                        platform TEXT PRIMARY KEY,
                        last_paused_at_ms INTEGER NOT NULL
                    )
                    """);
        }
        PlatformRiskCooldown cooldown = new PlatformRiskCooldown(ds);
        PlaywrightManager pm = new PlaywrightManager();
        ReflectionTestUtils.setField(pm, "platformRiskCooldown", cooldown);
        try {
            Page page = mock(Page.class);
            when(page.isClosed()).thenReturn(false);
            when(page.url()).thenReturn("https://www.zhipin.com/web/passport/zp/403.html?code=32");
            Locator body = mock(Locator.class);
            when(body.first()).thenReturn(body);
            when(body.textContent(any())).thenReturn("访问受限 您的账户存在异常行为 已暂时被限制访问");
            when(page.locator("body")).thenReturn(body);

            // 第 1 次巡检命中 403 -> 记录冷却
            ReflectionTestUtils.invokeMethod(pm, "checkLoginStatus", page, "boss");
            assertTrue(cooldown.isActive("boss", Instant.now()));

            // 模拟冷却到期后，同一张未刷新/未导航的旧 403 页再次被后台每 3 秒巡检 -> 严禁续期新的 24h 冷却
            cooldown.clear("boss");
            ReflectionTestUtils.invokeMethod(pm, "checkLoginStatus", page, "boss");
            assertFalse(cooldown.isActive("boss", Instant.now()), "未关闭/未刷新的同一旧 403 页绝不可无限续期冷却");

            // 若页面重新导航（导航世代递增）后再次命中 403 -> 作为新命中记录冷却
            ReflectionTestUtils.invokeMethod(pm, "bumpPlatformNavGeneration", "boss");
            ReflectionTestUtils.invokeMethod(pm, "checkLoginStatus", page, "boss");
            assertTrue(cooldown.isActive("boss", Instant.now()), "重新导航后再次命中 403 应记录新冷却");
        } finally {
            pm.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void hotBossCommSyncShortCircuitsInPlaceOn403WithoutOpeningTemporaryTab() {
        PlaywrightManager pm = mock(PlaywrightManager.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        when(pm.isInitialized()).thenReturn(true);
        when(pm.isLoggedIn("boss")).thenReturn(true);
        when(pm.isPlatformReady("boss")).thenReturn(true);

        String futureDate = LocalDateTime.now().plusDays(2).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        Page hot403Page = mock(Page.class);
        when(hot403Page.isClosed()).thenReturn(false);
        when(hot403Page.url()).thenReturn("https://www.zhipin.com/web/passport/zp/403.html?code=32");
        Locator body = mock(Locator.class);
        when(body.first()).thenReturn(body);
        when(body.textContent(any())).thenReturn("访问受限 您的账户存在异常行为 将于 " + futureDate + " 恢复正常");
        when(hot403Page.locator("body")).thenReturn(body);

        when(pm.callWithHotPlatformPage(eq("boss"), any())).thenAnswer(inv -> {
            java.util.function.Function<Page, ?> fn = inv.getArgument(1);
            return Optional.ofNullable(fn.apply(hot403Page));
        });

        PlaywrightPlatformCommFetcher fetcher = new PlaywrightPlatformCommFetcher(pm);
        ReflectionTestUtils.setField(fetcher, "platformRiskCooldown", cooldown);

        var batch = fetcher.fetchPlatformCommHot("boss");
        assertEquals(com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_RISK_PAUSED, batch.status());
        assertTrue(batch.message().contains("403"));
        verify(pm, never()).callWithHotReadOnlyTab(anyString(), any());
        verify(cooldown, times(1)).recordPause(eq("boss"), any(), notNull(), contains("403"));
    }

    @Test
    void targetedSearchPreservesOfficialRecoveryTimeOnBoss403() {
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        com.zeqi.worker.search.PlaywrightTargetedSearchClient client =
                new com.zeqi.worker.search.PlaywrightTargetedSearchClient();
        ReflectionTestUtils.setField(client, "platformRiskCooldown", cooldown);

        String futureDate = LocalDateTime.now().plusDays(2).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        Page page = mock(Page.class);
        when(page.isClosed()).thenReturn(false);
        when(page.url()).thenReturn("https://www.zhipin.com/web/passport/zp/403.html?code=32");
        Locator body = mock(Locator.class);
        when(body.first()).thenReturn(body);
        when(body.textContent(any())).thenReturn("访问受限 您的账户存在异常行为 将于 " + futureDate + " 恢复正常");
        when(page.locator("body")).thenReturn(body);

        var result = ReflectionTestUtils.invokeMethod(
                client, "searchBossFirstPage", page, "运维", "成都", 10, System.currentTimeMillis());
        assertNotNull(result);
        verify(cooldown, times(1)).recordPause(eq("boss"), any(), notNull(), contains("403"));
    }

    @Test
    void expired403ReasonDoesNotPolluteSubsequentNormalVerifyCooldown() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("cooldown_no_pollution.db"));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE platform_risk_cooldown (
                        platform TEXT PRIMARY KEY,
                        last_paused_at_ms INTEGER NOT NULL
                    )
                    """);
        }
        PlatformRiskCooldown cooldown = new PlatformRiskCooldown(ds);

        Instant day1 = Instant.parse("2026-12-26T00:00:00Z");
        Instant until72h = day1.plus(Duration.ofHours(72));
        String old403Reason = "Boss直聘提示账户访问受限（403），预计 2026-12-29 00:00 恢复正常";
        cooldown.recordPause("boss", day1, until72h, old403Reason);

        // 1. 仍在 72h 冷却有效期内调用 2 参 recordPause -> 应保留未过期的 403 原因与 72h 截止时间
        Instant day1Plus10h = day1.plus(Duration.ofHours(10));
        cooldown.recordPause("boss", day1Plus10h);
        var activeDuring = cooldown.getActiveState("boss", day1Plus10h.plusSeconds(60)).orElseThrow();
        assertEquals(until72h, activeDuring.cooldownUntil());
        assertEquals(old403Reason, activeDuring.pauseReason());

        // 2. 72h 过期后再遇普通滑块调用 2 参 recordPause -> 严禁继承已过期的 403 原因
        Instant day5 = day1.plus(Duration.ofDays(5));
        cooldown.recordPause("boss", day5);
        var activeAfter = cooldown.getActiveState("boss", day5.plusSeconds(60)).orElseThrow();
        assertEquals(day5.plus(Duration.ofHours(24)), activeAfter.cooldownUntil());
        assertNull(activeAfter.pauseReason(), "已过期的旧 403 原因绝不可污染后续新的普通滑块冷却");
    }

    @Test
    @SuppressWarnings("unchecked")
    void hotBossCommSyncShortCircuitsWhenFetchRedirectsTo403Html() {
        PlaywrightManager pm = mock(PlaywrightManager.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        when(pm.isInitialized()).thenReturn(true);
        when(pm.isLoggedIn("boss")).thenReturn(true);
        when(pm.isPlatformReady("boss")).thenReturn(true);

        String futureDate = LocalDateTime.now().plusDays(2).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        Page normalPageWithRedirectFetch = mock(Page.class);
        when(normalPageWithRedirectFetch.isClosed()).thenReturn(false);
        when(normalPageWithRedirectFetch.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
        when(normalPageWithRedirectFetch.evaluate(anyString())).thenReturn(Map.of(
                "ok", false,
                "status", 403,
                "url", "https://www.zhipin.com/web/passport/zp/403.html?code=32",
                "text", "<html><body>访问受限 您的账户存在异常行为 将于 " + futureDate + " 恢复正常</body></html>"
        ));

        when(pm.callWithHotPlatformPage(eq("boss"), any())).thenAnswer(inv -> {
            java.util.function.Function<Page, ?> fn = inv.getArgument(1);
            return Optional.ofNullable(fn.apply(normalPageWithRedirectFetch));
        });

        PlaywrightPlatformCommFetcher fetcher = new PlaywrightPlatformCommFetcher(pm);
        ReflectionTestUtils.setField(fetcher, "platformRiskCooldown", cooldown);

        var batch = fetcher.fetchPlatformCommHot("boss");
        assertEquals(com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_RISK_PAUSED, batch.status());
        assertTrue(batch.message().contains("403"));
        verify(pm, never()).callWithHotReadOnlyTab(anyString(), any());
        verify(cooldown, times(1)).recordPause(eq("boss"), any(), notNull(), contains("403"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void releaseBackgroundWorkPageCompletesCleanupAfterControlThreadUnblocks() throws Exception {
        PlaywrightManager pm = new PlaywrightManager();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch pageClosed = new CountDownLatch(1);

        Page scanPage = mock(Page.class);
        when(scanPage.isClosed()).thenReturn(false);
        when(scanPage.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
        doAnswer(inv -> {
            pageClosed.countDown();
            return null;
        }).when(scanPage).close();

        Map<Page, String> scanPages = (Map<Page, String>) ReflectionTestUtils.getField(pm, "scanPages");
        assertNotNull(scanPages);
        scanPages.put(scanPage, "boss");

        Thread blocker = Thread.ofVirtual().start(() -> {
            try {
                pm.runOnPlaywright(() -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });
            } catch (RuntimeException ignored) {
            }
        });
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            // 等待 100ms 即超时放行调用方，但不取消已排队的回收任务
            ReflectionTestUtils.invokeMethod(pm, "releaseBackgroundWorkPage",
                    "boss", scanPage, false, false, Duration.ofMillis(100));
            // 释放阻塞后，排队中的清理任务应自动关闭页面并移出 scanPages
            release.countDown();
            assertTrue(pageClosed.await(3, TimeUnit.SECONDS), "控制线程恢复后迟到回收任务应自动关闭扫描页");
            pm.runOnPlaywright(() -> assertFalse(scanPages.containsKey(scanPage), "页面回收后应移出 scanPages"));
        } finally {
            release.countDown();
            blocker.join(3_000);
            pm.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void hotBossCommSyncDoesNotFalseTrigger403WhenFriendChatPreviewContainsRestrictedPhrase() {
        PlaywrightManager pm = mock(PlaywrightManager.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        when(pm.isInitialized()).thenReturn(true);
        when(pm.isLoggedIn("boss")).thenReturn(true);
        when(pm.isPlatformReady("boss")).thenReturn(true);

        Page normalPage = mock(Page.class);
        when(normalPage.isClosed()).thenReturn(false);
        when(normalPage.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
        when(normalPage.evaluate(anyString()))
                .thenReturn(Map.of(
                        "ok", true,
                        "status", 200,
                        "url", "https://www.zhipin.com/wapi/zprelation/friend/getGeekFriendList.json?page=1",
                        "text", "{\"code\":0,\"message\":\"Success\",\"zpData\":{\"result\":[{\"encryptBossId\":\"boss-1\",\"name\":\"王HR\",\"brandName\":\"示例科技\",\"lastMsg\":\"提醒：您的账户存在异常行为，已暂时被限制访问，请注意防骗\",\"unreadMsgCount\":1}]}}"
                ))
                .thenReturn(Map.of(
                        "ok", true,
                        "status", 200,
                        "url", "https://www.zhipin.com/wapi/zprelation/friend/geekFilterByLabel?labelId=4",
                        "text", "{\"code\":0,\"zpData\":{\"friendList\":[]}}"
                ));

        when(pm.callWithHotPlatformPage(eq("boss"), any())).thenAnswer(inv -> {
            java.util.function.Function<Page, ?> fn = inv.getArgument(1);
            return Optional.ofNullable(fn.apply(normalPage));
        });

        PlaywrightPlatformCommFetcher fetcher = new PlaywrightPlatformCommFetcher(pm);
        ReflectionTestUtils.setField(fetcher, "platformRiskCooldown", cooldown);

        var batch = fetcher.fetchPlatformCommHot("boss");
        assertEquals(com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_SUCCESS, batch.status(),
                "正常 code=0 好友列表里的聊天预览文本绝不可被误判为 403 风控");
        assertEquals(1, batch.items().size());
        verify(cooldown, never()).recordPause(anyString(), any());
        verify(cooldown, never()).recordPause(anyString(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void hotBossCommSyncShortCircuitsWhenInterviewLabelEndpointRedirectsTo403() {
        PlaywrightManager pm = mock(PlaywrightManager.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        when(pm.isInitialized()).thenReturn(true);
        when(pm.isLoggedIn("boss")).thenReturn(true);
        when(pm.isPlatformReady("boss")).thenReturn(true);

        String futureDate = LocalDateTime.now().plusDays(2).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        Page normalPage = mock(Page.class);
        when(normalPage.isClosed()).thenReturn(false);
        when(normalPage.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
        when(normalPage.evaluate(anyString()))
                .thenReturn(Map.of(
                        "ok", true,
                        "status", 200,
                        "url", "https://www.zhipin.com/wapi/zprelation/friend/getGeekFriendList.json?page=1",
                        "text", "{\"code\":0,\"message\":\"Success\",\"zpData\":{\"result\":[{\"encryptBossId\":\"boss-1\",\"name\":\"王HR\",\"brandName\":\"示例科技\",\"lastMsg\":\"您好\",\"unreadMsgCount\":0}]}}"
                ))
                .thenReturn(Map.of(
                        "ok", false,
                        "status", 403,
                        "url", "https://www.zhipin.com/web/passport/zp/403.html?code=32",
                        "text", "<html><body>访问受限 您的账户存在异常行为 将于 " + futureDate + " 恢复正常</body></html>"
                ));

        when(pm.callWithHotPlatformPage(eq("boss"), any())).thenAnswer(inv -> {
            java.util.function.Function<Page, ?> fn = inv.getArgument(1);
            return Optional.ofNullable(fn.apply(normalPage));
        });

        PlaywrightPlatformCommFetcher fetcher = new PlaywrightPlatformCommFetcher(pm);
        ReflectionTestUtils.setField(fetcher, "platformRiskCooldown", cooldown);

        var batch = fetcher.fetchPlatformCommHot("boss");
        assertEquals(com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_RISK_PAUSED, batch.status(),
                "面试标签接口重定向到 403 时必须立刻短路并返回 RISK_PAUSED，不能返回同步成功");
        assertTrue(batch.message().contains("403"));
        verify(pm, never()).callWithHotReadOnlyTab(anyString(), any());
        verify(cooldown, times(1)).recordPause(eq("boss"), any(), notNull(), contains("403"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void hotBossCommSyncDetects403InTopLevelJsonErrorField() {
        PlaywrightManager pm = mock(PlaywrightManager.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        when(pm.isInitialized()).thenReturn(true);
        when(pm.isLoggedIn("boss")).thenReturn(true);
        when(pm.isPlatformReady("boss")).thenReturn(true);

        String futureDate = LocalDateTime.now().plusDays(2).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        Page normalPage = mock(Page.class);
        when(normalPage.isClosed()).thenReturn(false);
        when(normalPage.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
        when(normalPage.evaluate(anyString())).thenReturn(Map.of(
                "ok", true,
                "status", 200,
                "url", "https://www.zhipin.com/wapi/zprelation/friend/getGeekFriendList.json?page=1",
                "text", "{\"code\":32,\"message\":\"您的账户存在异常行为，已暂时被限制访问，将于 " + futureDate + " 恢复正常\"}"
        ));

        when(pm.callWithHotPlatformPage(eq("boss"), any())).thenAnswer(inv -> {
            java.util.function.Function<Page, ?> fn = inv.getArgument(1);
            return Optional.ofNullable(fn.apply(normalPage));
        });

        PlaywrightPlatformCommFetcher fetcher = new PlaywrightPlatformCommFetcher(pm);
        ReflectionTestUtils.setField(fetcher, "platformRiskCooldown", cooldown);

        var batch = fetcher.fetchPlatformCommHot("boss");
        assertEquals(com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_RISK_PAUSED, batch.status());
        verify(cooldown, times(1)).recordPause(eq("boss"), any(), notNull(), contains("403"));
    }

    @Test
    void expectationAutoSyncSkipsWhenPlatformIsInRiskCooldown() {
        var bindingMapper = mock(com.zeqi.application.scoring.mapper.PlatformExpectationBindingMapper.class);
        var syncStateMapper = mock(com.zeqi.application.scoring.mapper.PlatformExpectationSyncStateMapper.class);
        var provider = mock(com.zeqi.application.scoring.service.PlatformExpectationProvider.class);
        when(provider.supportsExpectationDetection("boss")).thenReturn(true);
        when(bindingMapper.selectList(any())).thenReturn(List.of());

        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        Instant now = Instant.now();
        String reason = "Boss直聘提示账户访问受限（403），预计 2026-12-28 20:37 恢复正常";
        when(cooldown.isActive(eq("boss"), any())).thenReturn(true);
        when(cooldown.getActiveState(eq("boss"), any())).thenReturn(
                Optional.of(new PlatformRiskCooldown.CooldownState(now, now.plus(Duration.ofHours(48)), reason)));

        var service = new com.zeqi.application.scoring.service.PlatformExpectationService(bindingMapper, syncStateMapper);
        service.setExpectationProvidersForTesting(List.of(provider));
        service.setPlatformRiskCooldownForTesting(cooldown);

        assertFalse(service.shouldAutoSyncOnLogin("boss"), "风控冷却期内不应允许登录后自动同步求职期望");
        var resp = service.detectAndSync("boss", true);
        assertEquals(reason, resp.message());
        verify(provider, never()).detectExpectations(anyString());

        when(cooldown.isActive(eq("boss"), any())).thenReturn(false);
        assertTrue(service.shouldAutoSyncOnLogin("boss"), "风控冷却到期后应恢复允许自动同步");
    }

    @Test
    @SuppressWarnings("unchecked")
    void hotBossCommSyncShortCircuitsOnSameOriginHttp403Forbidden() {
        PlaywrightManager pm = mock(PlaywrightManager.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        when(pm.isInitialized()).thenReturn(true);
        when(pm.isLoggedIn("boss")).thenReturn(true);
        when(pm.isPlatformReady("boss")).thenReturn(true);

        Page normalPage = mock(Page.class);
        when(normalPage.isClosed()).thenReturn(false);
        when(normalPage.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
        when(normalPage.evaluate(anyString()))
                .thenReturn(Map.of(
                        "ok", true,
                        "status", 200,
                        "url", "https://www.zhipin.com/wapi/zprelation/friend/getGeekFriendList.json?page=1",
                        "text", "{\"code\":0,\"message\":\"Success\",\"zpData\":{\"result\":[{\"encryptBossId\":\"boss-1\",\"name\":\"王HR\",\"brandName\":\"示例科技\",\"lastMsg\":\"您好\",\"unreadMsgCount\":0}]}}"
                ))
                .thenReturn(Map.of(
                        "ok", false,
                        "status", 403,
                        "url", "https://www.zhipin.com/wapi/zprelation/friend/geekFilterByLabel?labelId=4",
                        "text", "Forbidden"
                ));

        when(pm.callWithHotPlatformPage(eq("boss"), any())).thenAnswer(inv -> {
            java.util.function.Function<Page, ?> fn = inv.getArgument(1);
            return Optional.ofNullable(fn.apply(normalPage));
        });

        PlaywrightPlatformCommFetcher fetcher = new PlaywrightPlatformCommFetcher(pm);
        ReflectionTestUtils.setField(fetcher, "platformRiskCooldown", cooldown);

        var batch = fetcher.fetchPlatformCommHot("boss");
        assertEquals(com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_RISK_PAUSED, batch.status(),
                "同源接口直接返回 HTTP 403 Forbidden 时也必须立刻短路返回 RISK_PAUSED");
        assertTrue(batch.message().contains("403"));
        verify(pm, never()).callWithHotReadOnlyTab(anyString(), any());
        verify(cooldown, times(1)).recordPause(eq("boss"), any(), isNull(), contains("403"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void tempTabBossCommSyncShortCircuitsWhenInterviewLabelHits403() {
        PlaywrightManager pm = mock(PlaywrightManager.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);

        Page tempPage = mock(Page.class);
        when(tempPage.isClosed()).thenReturn(false);
        when(tempPage.url()).thenReturn("https://www.zhipin.com/web/geek/chat");
        var responseHandler = new java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<com.microsoft.playwright.Response>>();
        doAnswer(inv -> {
            responseHandler.set(inv.getArgument(0));
            return null;
        }).when(tempPage).onResponse(any());
        doAnswer(inv -> {
            var resp = mock(com.microsoft.playwright.Response.class);
            when(resp.status()).thenReturn(200);
            when(resp.url()).thenReturn("https://www.zhipin.com/wapi/zprelation/friend/getGeekFriendList.json?page=1");
            when(resp.text()).thenReturn("{\"code\":0,\"message\":\"Success\",\"zpData\":{\"result\":[{\"encryptBossId\":\"boss-1\",\"name\":\"王HR\",\"brandName\":\"示例科技\",\"lastMsg\":\"您好\",\"unreadMsgCount\":0}]}}");
            responseHandler.get().accept(resp);
            return null;
        }).when(tempPage).navigate(anyString(), any());
        when(tempPage.evaluate(anyString())).thenReturn(Map.of(
                "ok", false,
                "status", 403,
                "url", "https://www.zhipin.com/wapi/zprelation/friend/geekFilterByLabel?labelId=4",
                "text", "Forbidden"
        ));

        PlaywrightPlatformCommFetcher fetcher = new PlaywrightPlatformCommFetcher(pm);
        ReflectionTestUtils.setField(fetcher, "platformRiskCooldown", cooldown);

        var batch = (com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommBatch)
                ReflectionTestUtils.invokeMethod(fetcher, "fetchBossComm", tempPage);
        assertNotNull(batch);
        assertEquals(com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_RISK_PAUSED, batch.status(),
                "普通临时页路径的面试标签接口返回 403 时同样必须短路返回 RISK_PAUSED，不可返回同步成功");
        assertTrue(batch.message().contains("403"));
        verify(cooldown, times(1)).recordPause(eq("boss"), any(), isNull(), contains("403"));
    }
}
