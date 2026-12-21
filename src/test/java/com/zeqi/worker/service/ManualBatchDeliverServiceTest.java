package com.zeqi.worker.service;

import com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverItemRequest;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverSnapshot;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ManualBatchDeliverServiceTest {

    private static BatchDeliverItemRequest bossItem(long id) {
        return new BatchDeliverItemRequest(
                id, "后端工程师-" + id, "示例科技", "20-30K",
                "您好，看到贵司岗位非常匹配", false, false, null, 1L,
                new PreviewSelection(10L, 1L, "ACTIVE_RESUME", null)
        );
    }

    private static BatchDeliverItemRequest zhilianItem(long id) {
        return new BatchDeliverItemRequest(
                id, "产品经理-" + id, "测试公司", "15-22K",
                null, null, null, null, null, null
        );
    }

    private static BatchDeliverSnapshot awaitTerminal(ManualBatchDeliverService svc, String platform) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            BatchDeliverSnapshot snap = svc.getStatus(platform);
            if (!"RUNNING".equals(snap.state())) return snap;
            Thread.sleep(15);
        }
        return svc.getStatus(platform);
    }

    private static PlatformJobAdapter liveAdapter(String platform) {
        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn(platform);
        when(adapter.getJobById(anyLong())).thenAnswer(input -> {
            long id = input.getArgument(0);
            return CanonicalJob.builder().platform(platform).id(id).jobKey(platform + ":" + id).build();
        });
        return adapter;
    }

    private static ManualBatchDeliverService service(
            String platform,
            ManualBatchDeliverService.SingleDeliverInvoker invoker,
            ManualBatchDeliverService.PlatformLimitResolver limit,
            ManualBatchDeliverService.PauseSleeper sleeper,
            long minIntervalMs,
            long maxIntervalMs
    ) {
        return new ManualBatchDeliverService(invoker, limit, sleeper, minIntervalMs, maxIntervalMs,
                new PlatformJobAdapterRegistry(List.of(liveAdapter(platform))), mock(ApplicationTrackerService.class));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"job51", "zhilian"})
    void stopTimesOutButKeepsBrowserReservedForUnfinishedJob(String key) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var svc = service(key, (platform, item) -> {
            entered.countDown();
            try {
                release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Map.of("success", true);
        }, p -> 10, ms -> {}, 0, 0);
        var jobs = List.of(zhilianItem(1), zhilianItem(2));
        try {
            var run = svc.startBatch(key, jobs);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            svc.stopBatch(key, run.runId());
            var stopped = awaitTerminal(svc, key);
            assertEquals("CIRCUIT_BROKEN", stopped.state());
            assertEquals("UNCONFIRMED", stopped.items().getFirst().status());
            assertEquals("SKIPPED", stopped.items().getLast().status());
            assertThrows(IllegalStateException.class, () -> svc.startBatch(key, jobs));
        } finally {
            release.countDown();
            svc.shutdown();
        }
    }

    @Test
    void runsSeriallyInBackgroundAndCompletesAllItems() throws Exception {
        List<Long> executed = new CopyOnWriteArrayList<>();
        ManualBatchDeliverService svc = service("boss",
                (platform, item) -> {
                    executed.add(item.jobId());
                    return Map.of("success", true, "message", "打招呼成功");
                },
                platform -> 10,
                ms -> {},
                1000L,
                2000L
        );
        try {
            BatchDeliverSnapshot started = svc.startBatch("boss", List.of(bossItem(1), bossItem(2), bossItem(3)));
            assertEquals(3, started.total());

            BatchDeliverSnapshot done = awaitTerminal(svc, "boss");
            assertEquals("COMPLETED", done.state());
            assertEquals(3, done.successCount());
            assertEquals(0, done.failedCount());
            assertEquals(0, done.skippedCount());
            assertEquals(List.of(1L, 2L, 3L), executed);
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void enforcesPlatformConfiguredLimit() {
        ManualBatchDeliverService svc = service("zhilian",
                (platform, item) -> Map.of("success", true),
                platform -> 2,
                ms -> {},
                0L,
                0L
        );
        try {
            IllegalArgumentException ex = assertThrows(
                    IllegalArgumentException.class,
                    () -> svc.startBatch("zhilian", List.of(zhilianItem(1), zhilianItem(2), zhilianItem(3)))
            );
            assertTrue(ex.getMessage().contains("单次批量上限"));
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void restoringProtectionStopsAnActiveBatchAtTheDefaultCeiling() throws Exception {
        List<Long> attempted = new CopyOnWriteArrayList<>();
        ManualBatchDeliverService svc = service("zhilian",
                (platform, item) -> {
                    attempted.add(item.jobId());
                    if (item.jobId() == 1) CollectionLimitPolicy.setUnrestrictedPlatformLimitsEnabled(false);
                    return Map.of("success", true);
                },
                platform -> 40, ms -> {}, 0L, 0L);
        try {
            CollectionLimitPolicy.setUnrestrictedPlatformLimitsEnabled(true);
            svc.startBatch("zhilian", LongStream.rangeClosed(1, 40).mapToObj(ManualBatchDeliverServiceTest::zhilianItem).toList());
            var done = awaitTerminal(svc, "zhilian");
            assertEquals("CIRCUIT_BROKEN", done.state());
            assertEquals(30, attempted.size());
            assertEquals(30, done.successCount());
            assertEquals(10, done.skippedCount());
            assertTrue(done.circuitBreakReason().contains("已恢复默认安全上限"));
        } finally {
            svc.shutdown();
            CollectionLimitPolicy.setUnrestrictedPlatformLimitsEnabled(false);
        }
    }

    @Test
    void tripsCircuitBreakerOnCaptchaAndSkipsRemaining() throws Exception {
        ManualBatchDeliverService svc = service("zhilian",
                (platform, item) -> {
                    if (item.jobId() == 1L) return Map.of("success", true, "message", "投递成功");
                    return Map.of("success", false, "message", "页面弹出滑块验证码，请人工验证后重试");
                },
                platform -> 10,
                ms -> {},
                0L,
                0L
        );
        try {
            svc.startBatch("zhilian", List.of(zhilianItem(1), zhilianItem(2), zhilianItem(3)));
            BatchDeliverSnapshot done = awaitTerminal(svc, "zhilian");
            assertEquals("CIRCUIT_BROKEN", done.state());
            assertEquals(1, done.successCount());
            assertEquals(1, done.failedCount());
            assertEquals(1, done.skippedCount());
            assertNotNull(done.circuitBreakReason());
            assertEquals("SKIPPED", done.items().get(2).status());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void stopsGracefullyWhenStopRequestedDuringWait() throws Exception {
        CountDownLatch inSleep = new CountDownLatch(1);
        ManualBatchDeliverService svc = service("liepin",
                (platform, item) -> Map.of("success", true, "message", "成功"),
                platform -> 10,
                ms -> {
                    inSleep.countDown();
                    Thread.sleep(5000L);
                },
                1000L,
                2000L
        );
        try {
            svc.startBatch("liepin", List.of(zhilianItem(1), zhilianItem(2), zhilianItem(3)));
            assertTrue(inSleep.await(3, TimeUnit.SECONDS));
            svc.stopBatch("liepin", null);

            BatchDeliverSnapshot stopped = awaitTerminal(svc, "liepin");
            assertEquals("STOPPED", stopped.state());
            assertEquals(1, stopped.successCount());
            assertEquals(2, stopped.skippedCount());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void skipsLiveBlacklistDeliveryAndClosureChangesBeforeSending() throws Exception {
        PlatformJobAdapter adapter = liveAdapter("zhilian");
        ApplicationTrackerService tracker = mock(ApplicationTrackerService.class);
        AtomicBoolean changedAfterFirstSend = new AtomicBoolean();
        when(adapter.getJobById(2L)).thenReturn(CanonicalJob.builder()
                .id(2L).jobKey("zhilian:2").companyName("新加入黑名单公司").build());
        when(adapter.getBlackCompanies()).thenAnswer(input -> changedAfterFirstSend.get() ? Set.of("黑名单公司") : Set.of());
        when(adapter.getJobById(3L)).thenAnswer(input -> CanonicalJob.builder().id(3L).jobKey("zhilian:3")
                .recruitmentStatus(changedAfterFirstSend.get() ? "已停止招聘" : "招聘中").build());
        when(adapter.getJobById(4L)).thenAnswer(input -> CanonicalJob.builder().id(4L).jobKey("zhilian:4")
                .deliveryStatus(changedAfterFirstSend.get() ? "已网申" : "未投递").build());
        when(adapter.getJobById(5L)).thenAnswer(input -> CanonicalJob.builder().id(5L).jobKey("zhilian:5")
                .userIgnored(changedAfterFirstSend.get() ? 1 : 0).build());
        when(tracker.getTrackerByJobKey("zhilian", "zhilian:6")).thenAnswer(input -> changedAfterFirstSend.get()
                ? ApplicationTrackerDto.builder().stage(ApplicationTrackerService.STAGE_APPLIED).build() : null);
        List<Long> sent = new CopyOnWriteArrayList<>();
        ManualBatchDeliverService svc = new ManualBatchDeliverService(
                (platform, item) -> {
                    sent.add(item.jobId());
                    changedAfterFirstSend.set(true);
                    return Map.of("success", true);
                },
                platform -> 10, ms -> {}, 0, 0,
                new PlatformJobAdapterRegistry(List.of(adapter)), tracker
        );
        try {
            svc.startBatch("zhilian", List.of(zhilianItem(1), zhilianItem(2), zhilianItem(3),
                    zhilianItem(4), zhilianItem(5), zhilianItem(6)));
            BatchDeliverSnapshot done = awaitTerminal(svc, "zhilian");
            assertEquals("COMPLETED", done.state());
            assertEquals(1, done.successCount());
            assertEquals(5, done.skippedCount());
            assertEquals(List.of(1L), sent);
            assertTrue(done.items().get(1).message().contains("黑名单"));
            assertTrue(done.items().get(2).message().contains("关闭"));
            assertTrue(done.items().get(3).message().contains("已投递"));
            assertTrue(done.items().get(4).message().contains("忽略"));
            assertTrue(done.items().get(5).message().contains("跟进"));
        } finally {
            svc.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"loginExpired,false,FAILED", "riskPaused,true,SUCCESS", "unconfirmed,true,UNCONFIRMED"})
    void stopsOnStructuredFlagsEvenWithoutMatchingFailureText(String flag, boolean success, String status) throws Exception {
        List<Long> sent = new CopyOnWriteArrayList<>();
        ManualBatchDeliverService svc = service("zhilian",
                (platform, item) -> {
                    sent.add(item.jobId());
                    return Map.of("success", success, "message", "平台返回了结果", flag, true);
                },
                platform -> 10, ms -> {}, 0, 0
        );
        try {
            svc.startBatch("zhilian", List.of(zhilianItem(1), zhilianItem(2)));
            BatchDeliverSnapshot done = awaitTerminal(svc, "zhilian");
            assertEquals("CIRCUIT_BROKEN", done.state());
            assertEquals(status, done.items().getFirst().status());
            assertEquals("SKIPPED", done.items().getLast().status());
            assertEquals(List.of(1L), sent);
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void keepsActiveBatchRunningWhenStopReferencesOlderRun() throws Exception {
        CountDownLatch inSleep = new CountDownLatch(1);
        ManualBatchDeliverService svc = service("liepin",
                (platform, item) -> Map.of("success", true),
                platform -> 10,
                ms -> {
                    inSleep.countDown();
                    Thread.sleep(5000);
                },
                1000, 1000
        );
        try {
            String oldRunId = svc.startBatch("liepin", List.of(zhilianItem(1))).runId();
            assertEquals("COMPLETED", awaitTerminal(svc, "liepin").state());
            List<BatchDeliverItemRequest> items = List.of(zhilianItem(2), zhilianItem(3));
            String runId = "0123456789abcdef0123456789abcdef";
            assertEquals(runId, svc.startBatch("liepin", items, runId).runId());
            assertTrue(inSleep.await(3, TimeUnit.SECONDS));
            assertEquals(runId, svc.startBatch("liepin", items, runId).runId());

            BatchDeliverSnapshot stillRunning = svc.stopBatch("liepin", oldRunId);
            assertEquals(runId, stillRunning.runId());
            assertEquals("RUNNING", stillRunning.state());
            assertFalse(stillRunning.stopRequested());

            svc.stopBatch("liepin", runId);
            assertEquals("STOPPED", awaitTerminal(svc, "liepin").state());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void reportsHistoricalApplicationAsSkippedAndContinuesQueue() throws Exception {
        ManualBatchDeliverService svc = service("wpin",
                (platform, item) -> item.jobId() == 1
                        ? Map.of("success", true, "alreadyApplied", true, "message", "已同步历史申请")
                        : Map.of("success", true),
                platform -> 10, ms -> {}, 0, 0
        );
        try {
            svc.startBatch("wpin", List.of(zhilianItem(1), zhilianItem(2)));
            BatchDeliverSnapshot done = awaitTerminal(svc, "wpin");
            assertEquals("COMPLETED", done.state());
            assertEquals(1, done.successCount());
            assertEquals(1, done.skippedCount());
            assertEquals("已同步历史申请", done.items().getFirst().message());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void consecutiveNonFailureSkippedJobsDoNotTripCircuitBreaker() throws Exception {
        List<Long> executed = new CopyOnWriteArrayList<>();
        ManualBatchDeliverService svc = service("zhilian",
                (platform, item) -> {
                    executed.add(item.jobId());
                    if (item.jobId() <= 2) {
                        return Map.of(
                                "success", false,
                                "alreadyApplied", false,
                                "skipped", true,
                                "message", "智联详情页当前仅显示「继续沟通」（可能已投递或已与同一 HR 沟通过），已跳过本次投递"
                        );
                    }
                    return Map.of("success", true, "message", "已提交申请");
                },
                platform -> 10, ms -> {}, 0, 0
        );
        try {
            svc.startBatch("zhilian", List.of(zhilianItem(1), zhilianItem(2), zhilianItem(3)));
            BatchDeliverSnapshot done = awaitTerminal(svc, "zhilian");
            assertEquals("COMPLETED", done.state(), "连续两个仅显示继续沟通的非失败跳过岗绝不应触发熔断暂停");
            assertNull(done.circuitBreakReason());
            assertEquals(1, done.successCount());
            assertEquals(0, done.failedCount());
            assertEquals(2, done.skippedCount());
            assertEquals(List.of(1L, 2L, 3L), executed);
            assertEquals("SKIPPED", done.items().get(0).status());
            assertEquals("SKIPPED", done.items().get(1).status());
            assertEquals("SUCCESS", done.items().get(2).status());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void tracksBossImageResumeBreakdownIndependentlyWithoutTrippingCircuitBreaker() throws Exception {
        ManualBatchDeliverService svc = service("boss",
                (platform, item) -> {
                    if (item.jobId() == 1L) {
                        return Map.of("success", true, "imageResumeStatus", "SENT", "imageResumeWarning", false, "message", "文字与图片均已发送");
                    }
                    if (item.jobId() == 2L) {
                        return Map.of("success", true, "imageResumeStatus", "UNCONFIRMED", "imageResumeWarning", true, "message", "图片已提交待核对");
                    }
                    return Map.of("success", true, "imageResumeStatus", "FAILED", "imageResumeWarning", true, "message", "图片发送失败，请手动补发");
                },
                platform -> 10, ms -> {}, 0, 0
        );
        try {
            svc.startBatch("boss", List.of(bossItem(1), bossItem(2), bossItem(3)));
            BatchDeliverSnapshot done = awaitTerminal(svc, "boss");
            assertEquals("COMPLETED", done.state());
            assertEquals(3, done.successCount(), "3 条文字打招呼均已发出，不应触发失败熔断");
            assertEquals(1, done.imageSentCount());
            assertEquals(1, done.imageUnconfirmedCount());
            assertEquals(1, done.imageFailedCount());
            assertFalse(done.items().get(0).imageResumeWarning());
            assertTrue(done.items().get(1).imageResumeWarning());
            assertEquals("UNCONFIRMED", done.items().get(1).imageResumeStatus());
            assertTrue(done.items().get(2).imageResumeWarning());
            assertEquals("FAILED", done.items().get(2).imageResumeStatus());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void dismissFinishedRunClearsCompletedSnapshotAndKeepsRunningBatch() throws Exception {
        ManualBatchDeliverService svc = service("boss",
                (platform, item) -> Map.of("success", true, "message", "已打招呼"),
                platform -> 10, ms -> {}, 0, 0
        );
        try {
            BatchDeliverSnapshot started = svc.startBatch("boss", List.of(bossItem(1), bossItem(2)));
            BatchDeliverSnapshot done = awaitTerminal(svc, "boss");
            assertEquals("COMPLETED", done.state());
            assertEquals(2, done.successCount());

            // 传入不匹配的旧 runId 不应误清
            BatchDeliverSnapshot untouched = svc.dismissFinishedRun("boss", "other-run-id");
            assertEquals("COMPLETED", untouched.state());

            // 传入匹配的 runId 后持久清除为 IDLE，后续轮询不再重现
            BatchDeliverSnapshot dismissed = svc.dismissFinishedRun("boss", started.runId());
            assertEquals("IDLE", dismissed.state());
            assertEquals("IDLE", svc.getStatus("boss").state());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void consecutiveClosedJobSkipsDoNotTripCircuitBreaker() throws Exception {
        List<Long> executed = new CopyOnWriteArrayList<>();
        ManualBatchDeliverService svc = service("zhilian",
                (platform, item) -> {
                    executed.add(item.jobId());
                    if (item.jobId() <= 2) {
                        return Map.of(
                                "success", false,
                                "skipped", true,
                                "jobClosed", true,
                                "message", "智联招聘显示该职位已失效或已下线，已自动标记为停招并跳过"
                        );
                    }
                    return Map.of("success", true, "message", "已提交申请");
                },
                platform -> 10, ms -> {}, 0, 0
        );
        try {
            svc.startBatch("zhilian", List.of(zhilianItem(1), zhilianItem(2), zhilianItem(3)));
            BatchDeliverSnapshot done = awaitTerminal(svc, "zhilian");
            assertEquals("COMPLETED", done.state(), "连续两个停招岗位自动跳过绝不应触发安全熔断");
            assertNull(done.circuitBreakReason());
            assertEquals(1, done.successCount());
            assertEquals(0, done.failedCount());
            assertEquals(2, done.skippedCount());
            assertEquals(List.of(1L, 2L, 3L), executed);
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void dismissFinishedRunPreservesSameRunIdIdempotency() throws Exception {
        // 独立验收反例 #5：投递待核对后关闭横幅，再用同一 runId 重试绝不可再次执行；新 runId 可正常发起
        AtomicInteger invokerCalls = new AtomicInteger();
        ManualBatchDeliverService svc = service("zhilian",
                (platform, item) -> {
                    invokerCalls.incrementAndGet();
                    return Map.of("success", false, "unconfirmed", true, "message", "结果待核对");
                },
                platform -> 10, ms -> {}, 0, 0
        );
        try {
            String runId = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
            List<BatchDeliverItemRequest> items = List.of(zhilianItem(1));
            svc.startBatch("zhilian", items, runId);
            BatchDeliverSnapshot terminal = awaitTerminal(svc, "zhilian");
            assertEquals("CIRCUIT_BROKEN", terminal.state());
            assertEquals(1, invokerCalls.get());

            // 关闭前重试同一 runId -> 幂等返回原快照，执行次数仍为 1
            BatchDeliverSnapshot retryBeforeDismiss = svc.startBatch("zhilian", items, runId);
            assertEquals(runId, retryBeforeDismiss.runId());
            assertEquals(1, invokerCalls.get());

            // 点击「知道了」关闭横幅 -> 轮询返回 IDLE
            BatchDeliverSnapshot dismissed = svc.dismissFinishedRun("zhilian", runId);
            assertEquals("IDLE", dismissed.state());
            assertEquals("IDLE", svc.getStatus("zhilian").state());

            // 关闭后再以同一 runId 重试 -> 仍受幂等防重保护，绝不可执行第 2 次，且横幅保持隐藏
            BatchDeliverSnapshot retryAfterDismiss = svc.startBatch("zhilian", items, runId);
            assertEquals(runId, retryAfterDismiss.runId());
            assertEquals(1, invokerCalls.get(), "关闭完成横幅后同一 runId 重试不得重复执行投递");
            assertEquals("IDLE", svc.getStatus("zhilian").state());

            // 换用新的 runId 可正常启动新一轮批量任务
            String nextRunId = "b2c3d4e5f60718293a4b5c6d7e8f9011";
            svc.startBatch("zhilian", items, nextRunId);
            awaitTerminal(svc, "zhilian");
            assertEquals(2, invokerCalls.get());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void skipsJobContentAndRecruiterNameBlacklistWhileKeepingSafeTitleJobs() throws Exception {
        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn("zhilian");
        when(adapter.getBlackCompanies()).thenReturn(Set.of());
        when(adapter.getBlackJobs()).thenReturn(Set.of("销售"));
        when(adapter.getBlackJobContents()).thenReturn(Set.of("招转培"));
        when(adapter.getBlackRecruiters()).thenReturn(Set.of("王代招"));

        // 岗位 1：标题正常但正文含「招转培」 -> 命中正文黑名单跳过
        when(adapter.getJobById(1L)).thenReturn(CanonicalJob.builder()
                .platform("zhilian").id(1L).jobKey("z1").companyName("某科技").jobName("Java开发")
                .jobDescription("入职前需参加招转培课程").deliveryStatus("未投递").build());
        // 岗位 2：HR 姓名命中招聘者黑名单 -> 跳过
        when(adapter.getJobById(2L)).thenReturn(CanonicalJob.builder()
                .platform("zhilian").id(2L).jobKey("z2").companyName("某公司").jobName("后端开发")
                .hrName("王代招").hrPosition("人事专员").deliveryStatus("未投递").build());
        // 岗位 3：正文提“销售数据分析”且无销售任务 -> 标题黑名单「销售」绝不误杀，正常发送
        when(adapter.getJobById(3L)).thenReturn(CanonicalJob.builder()
                .platform("zhilian").id(3L).jobKey("z3").companyName("某自研").jobName("数据分析师")
                .jobDescription("负责销售数据分析，非招转培").hrName("陈女士").hrPosition("HRBP").deliveryStatus("未投递").build());

        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(adapter));
        ApplicationTrackerService tracker = mock(ApplicationTrackerService.class);
        List<Long> executed = new java.util.concurrent.CopyOnWriteArrayList<>();

        ManualBatchDeliverService svc = new ManualBatchDeliverService(
                (platform, item) -> {
                    executed.add(item.jobId());
                    return Map.of("success", true, "message", "已提交申请");
                },
                platform -> 10, ms -> {}, 0, 0,
                registry, tracker
        );
        try {
            svc.startBatch("zhilian", List.of(zhilianItem(1), zhilianItem(2), zhilianItem(3)));
            BatchDeliverSnapshot done = awaitTerminal(svc, "zhilian");
            assertEquals("COMPLETED", done.state());
            assertEquals(1, done.successCount());
            assertEquals(2, done.skippedCount());
            assertEquals(List.of(3L), executed);
        } finally {
            svc.shutdown();
        }
    }
}
