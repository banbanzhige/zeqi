package com.zeqi.worker.service;

import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverItemRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeliveryJournalTest {
    @TempDir Path temp;
    private final SQLiteDataSource source = new SQLiteDataSource();
    private final PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> secondKey = new AtomicReference<>("second");

    private BatchDeliverItemRequest item(long id) {
        return new BatchDeliverItemRequest(id, "样本岗位", "样本公司", null, "正文不能入库", false, false, null, 7L, null);
    }

    private ManualBatchDeliverService open(DeliveryTestFixture.SingleDeliverInvoker fake) {
        source.setUrl("jdbc:sqlite:" + temp.resolve("queue.db"));
        var adapter = mock(PlatformJobAdapter.class);
        when(adapter.capabilities()).thenReturn(PlatformCapabilities.builder().supportsSingleDeliver(true).build());
        when(adapter.platform()).thenReturn("job51");
        when(adapter.getJobById(anyLong())).thenAnswer(call -> {
            long id = call.getArgument(0);
            return CanonicalJob.builder().id(id).platform("job51")
                    .jobKey(id == 2L ? secondKey.get() : "key-" + id).build();
        });
        var queue = DeliveryTestFixture.create((platform, request) -> {
            calls.incrementAndGet();
            return fake.deliver(platform, request);
        }, p -> 10, null, 0, 0, new PlatformJobAdapterRegistry(List.of(adapter)), mock(ApplicationTrackerService.class));
        ReflectionTestUtils.setField(queue, "dataSource", source);
        ReflectionTestUtils.setField(queue, "coordinator", coordinator);
        queue.recoverJournal();
        return queue;
    }

    private void done(ManualBatchDeliverService queue) {
        assertTimeoutPreemptively(Duration.ofSeconds(6), () -> {
            while (queue.getStatus("job51").state().equals("RUNNING")) Thread.sleep(5);
        });
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(6, TimeUnit.SECONDS)); }
        catch (InterruptedException ex) { throw new AssertionError(ex); }
    }

    @Test
    void desktopStopRevokesLegacyClickAlreadyWaitingForTheBrowser() throws Exception {
        var queue = open((p, r) -> fail("旧入口不应重新入队"));
        var browser = new com.zeqi.worker.manager.PlaywrightManager();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var clicks = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var result = executor.submit(() -> queue.legacy("job51", 6L, () -> browser.callOnPlaywright(() -> {
                entered.countDown();
                await(release);
                DeliveryAttempt.submit("提交申请");
                clicks.incrementAndGet();
                return Map.of("success", true);
            })));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertEquals(ManualBatchDeliverService.ExitResult.BUSY, queue.desktopExit("exit-owner", "prepare"));
                assertEquals(ManualBatchDeliverService.ExitResult.BUSY, queue.desktopExit("exit-owner", "stop"));
            } finally { release.countDown(); }
            assertEquals(true, result.get(4, TimeUnit.SECONDS).get("skipped"));
            assertEquals(0, clicks.get());
            assertEquals("SKIPPED", queue.records(0, 5, false).getFirst().status());
            assertEquals(ManualBatchDeliverService.ExitResult.READY, queue.desktopExit("exit-owner", "status"));
        } finally { release.countDown(); browser.destroy(); queue.shutdown(); }
    }

    @Test
    void revokedDeliveryAttemptCannotSubmitAfterDesktopStop() {
        var attempt = new DeliveryAttempt(() -> false, ignored -> {});
        attempt.execute(() -> { DeliveryAttempt.opening(); return null; });
        attempt.revoke();
        assertThrows(java.util.concurrent.CancellationException.class,
                () -> attempt.execute(() -> { DeliveryAttempt.submit("提交申请"); return null; }));
        assertTrue(attempt.stoppedBeforeSubmit());
        assertEquals(Boolean.TRUE, attempt.expire().get("skipped"));
    }

    @Test
    void legacyReceiptIsRecordedAndAnUnknownOutcomeAlsoBlocksTheNewEntry() {
        var queue = open((p, r) -> { throw new AssertionError("不得重新发送"); });
        try {
            queue.legacy("51job", 6L, 7L, () -> Map.of("unconfirmed", true));
            var row = queue.records(0, 10, true).getFirst();
            assertEquals("UNCONFIRMED", row.status());
            assertEquals(7L, row.trackId());
            assertEquals("job51", row.platform());
            assertThrows(IllegalStateException.class, () -> queue.enqueue("job51", "new-confirmation", item(6)));
            assertEquals(0, calls.get());
            queue.review("job51", row.itemId(), "NOT_SENT");
            assertEquals(0, queue.actionCount());
        } finally { queue.shutdown(); }
    }

    @Test
    void realJournalIncludesBatchesAndAppendsButNeverReplaysOrStoresContent() {
        var first = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var queue = open((platform, request) -> {
            assertEquals("SENDING", new JdbcTemplate(source).queryForObject(
                    "SELECT status FROM manual_deliver_queue_record WHERE job_id=?", String.class, request.jobId()));
            first.countDown();
            await(release);
            return Map.of("success", true, "message", "平台原始文本");
        });
        var batch = List.of(item(1), item(2));
        try {
            var run = queue.startBatch("51job", batch, "batch_1234");
            await(first);
            assertFalse(coordinator.tryFreezeMaintenance());
            var third = queue.enqueue("job51", "request_333", item(3));
            assertEquals(3, third.position());
            assertEquals(run.runId(), third.runId());
            assertThrows(IllegalStateException.class, () -> queue.cancelItem("51job", run.runId(), "bogus-item-2"));
            assertThrows(IllegalStateException.class, () -> queue.cancelItem("51job", run.runId(), run.items().getFirst().itemId()));
            queue.cancelItem("51job", run.runId(), third.itemId());
            queue.cancelItem("51job", run.runId(), third.itemId());
            release.countDown();
            done(queue);
            assertEquals("SKIPPED", queue.getRequest(third.requestId()).state());
            assertEquals(2, calls.get());
            assertEquals(2, queue.getStatus("job51").successCount());
            assertFalse(coordinator.hasDeliveries());
            var all = new JdbcTemplate(source).queryForList("SELECT * FROM manual_deliver_queue_record");
            assertEquals(3, all.size());
            for (String secret : List.of("正文不能入库", "样本岗位", "样本公司", "平台原始文本")) {
                assertFalse(all.toString().contains(secret));
            }
        } finally { release.countDown(); queue.shutdown(); }
        var restarted = open((platform, request) -> fail("重启或重放不得触发投递"));
        try {
            var old = restarted.enqueue("51job", "request_333", item(3));
            assertEquals(3, old.position());
            assertEquals("SKIPPED", old.snapshot().items().get(2).status());
            assertEquals(2, restarted.startBatch("job51", batch, "batch_1234").successCount());
            assertThrows(IllegalStateException.class, () -> restarted.enqueue("job51", "request_333", item(4)));
            assertEquals(2, calls.get());
            var page = restarted.records(0, 2, false);
            assertEquals(2, page.size());
            assertEquals(1, restarted.records(page.getLast().sequence(), 2, false).size());
        } finally { restarted.shutdown(); }
    }

    @Test
    void unknownSurvivesDismissAndRestartAndReviewDoesNotSend() {
        var queue = open((platform, request) -> Map.of("unconfirmed", true));
        var receipt = queue.enqueue("job51", "request_444", item(4));
        done(queue);
        queue.dismissFinishedRun("job51", receipt.runId());
        queue.shutdown();
        var restarted = open((platform, request) -> fail("核对不得重发"));
        try {
            assertEquals(1, restarted.actionCount());
            assertThrows(IllegalStateException.class, () -> restarted.enqueue("51job", "request_555", item(4)));
            assertFalse((boolean) restarted.legacy("51job", 4L, () -> fail("旧接口也必须防重")).get("success"));
            assertThrows(IllegalStateException.class, () -> restarted.review("job51", receipt.itemId(), "READ"));
            restarted.review("job51", receipt.itemId(), "NOT_SENT");
            assertEquals("SKIPPED", restarted.getRequest(receipt.requestId()).state());
            assertEquals(0, restarted.actionCount());
            assertEquals(1, calls.get());
        } finally { restarted.shutdown(); }
    }

    @Test
    void previousJobTimeDoesNotUseLaterJobsWaitBudgetAndReservationIsOwned() {
        var clock = new java.util.concurrent.atomic.AtomicLong(10);
        var queue = open((platform, request) -> {
            assertTrue(coordinator.tryAcquireBrowserSlot("51job"));
            assertFalse(coordinator.tryAcquireBrowserSlot("liepin"));
            coordinator.releaseBrowserSlot("job51");
            assertTrue(coordinator.isAccountBusy("51job"), "旧释放入口不能释放领取时预留的名额");
            clock.addAndGet(TimeUnit.SECONDS.toNanos(40));
            return Map.of("success", true);
        });
        ReflectionTestUtils.setField(queue, "waitClock", (java.util.function.LongSupplier) clock::get);
        try {
            assertEquals(6, coordinator.getCoordinatorSnapshot().get("browserCapacity"));
            queue.startBatch("job51", List.of(item(1), item(2), item(3)), "long_run_1", true);
            done(queue);
            assertEquals(3, queue.getStatus("job51").successCount());
            assertFalse(coordinator.hasActiveRuns());
        } finally { queue.shutdown(); }
    }

    @Test
    void consentIsBoundToTheWaitingItemAndDoesNotCarryOverToNextJob() {
        var queue = open((p, r) -> Map.of("success", true));
        var clock = new java.util.concurrent.atomic.AtomicLong(10);
        ReflectionTestUtils.setField(queue, "waitClock", (java.util.function.LongSupplier) clock::get);
        try (var scan = coordinator.tryAcquire("job51", PlatformMonitorCoordinator.Operation.SCAN)) {
            scan.releaseBrowser();
            assertThrows(ManualBatchDeliverService.BrowserBusy.class, () -> queue.enqueue("job51", "no_wait_11", item(1)));
            var first = queue.enqueue("job51", "consent_11", item(1), true);
            var next = queue.enqueue("job51", "consent_22", item(2));
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                while (!queue.getStatus("job51").items().getFirst().message().contains("等待浏览器")) Thread.sleep(10);
                clock.addAndGet(TimeUnit.SECONDS.toNanos(21));
                while (!"WAIT_CONFIRM".equals(queue.getStatus("job51").items().getLast().resultCode())) Thread.sleep(10);
            });
            assertThrows(IllegalStateException.class, () -> queue.allowWait("job51", next.runId(), first.itemId()));
            scan.close();
            assertEquals(0, calls.get());
            queue.allowWait("job51", next.runId(), next.itemId());
            done(queue);
            assertEquals(1, calls.get());
            assertEquals("SKIPPED", queue.getRequest(first.requestId()).state());
            assertEquals("SUCCESS", queue.getRequest(next.requestId()).state());
            assertThrows(IllegalStateException.class, () -> queue.allowWait("job51", next.runId(), next.itemId()));
        } finally { queue.shutdown(); }
    }

    @Test
    void waitsOnlyAfterConsentAndChecksCanonicalKeysOnClaim() {
        var queue = open((platform, request) -> Map.of("success", true));
        try {
            assertTrue(coordinator.tryAcquireBrowserSlot("boss"));
            assertThrows(ManualBatchDeliverService.BrowserBusy.class, () -> queue.enqueue("51job", "request_111", item(1)));
            assertNull(queue.getRequest("request_111"));
            var first = queue.enqueue("51job", "request_111", item(1), true);
            secondKey.set("key-1");
            assertThrows(IllegalStateException.class, () -> queue.enqueue("51job", "request_222", item(2), true));
            secondKey.set("second");
            queue.enqueue("51job", "request_222", item(2), true);
            secondKey.set("changed");
            assertEquals(0, calls.get());
            queue.cancelItem("job51", first.runId(), first.itemId());
            coordinator.releaseBrowserSlot("boss");
            done(queue);
            assertEquals(0, calls.get());
            assertEquals(2, queue.getStatus("51job").skippedCount());
        } finally { queue.shutdown(); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"INSERT", "UPDATE"})
    void storageFailureBeforeExternalActionFailsClosed(String operation) {
        var queue = open((p, item) -> fail("本地记录不可写时禁止发送"));
        try {
            new JdbcTemplate(source).execute("CREATE TRIGGER reject_write BEFORE " + operation
                    + " ON manual_deliver_queue_record BEGIN SELECT RAISE(ABORT, 'fixture'); END");
            if ("INSERT".equals(operation)) {
                assertThrows(IllegalStateException.class, () -> queue.enqueue("job51", "request_111", item(1)));
                assertNull(queue.getRequest("request_111"));
            } else {
                queue.enqueue("job51", "request_111", item(1));
                done(queue);
                assertEquals("CIRCUIT_BROKEN", queue.getStatus("job51").state());
            }
            assertEquals(0, calls.get());
            assertFalse(coordinator.hasDeliveries());
        } finally { queue.shutdown(); }
    }

    @Test
    void appendAtLastCompletionNeverLosesAcceptedItem() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var queue = open((platform, request) -> {
            started.countDown();
            await(release);
            return Map.of("success", true);
        });
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            queue.enqueue("51job", "request_001", item(1));
            await(started);
            var added = tasks.submit(() -> queue.enqueue("job51", "request_002", item(2)));
            release.countDown();
            var receipt = added.get(3, TimeUnit.SECONDS);
            done(queue);
            assertEquals("SUCCESS", queue.getRequest(receipt.requestId()).state());
            assertEquals(2, calls.get());
        } finally { release.countDown(); queue.shutdown(); }
    }

    @Test
    void journalTrimTriggerBoundsSettledHistoryWhilePreservingUnconfirmedRows() {
        var queue = open((platform, request) -> Map.of("success", true));
        try {
            var jdbc = new JdbcTemplate(source);
            jdbc.update("""
                    INSERT INTO manual_deliver_queue_record(
                        request_id,run_id,item_id,platform,job_id,job_key,position,status,
                        result_code,acknowledged,job_closed,created_at,updated_at)
                    VALUES('unconfirmed_keep','run_u','item_u','job51',999,'key-999',0,'UNCONFIRMED',
                        'RESTART',0,0,'2026-01-01T00:00:00Z','2026-01-01T00:00:00Z')
                    """);
            for (int i = 0; i < 515; i++) {
                jdbc.update("""
                        INSERT INTO manual_deliver_queue_record(
                            request_id,run_id,item_id,platform,job_id,job_key,position,status,
                            result_code,acknowledged,job_closed,created_at,updated_at)
                        VALUES(?,?,?,?,?,?,0,'SUCCESS','',1,0,'2026-01-02T00:00:00Z','2026-01-02T00:00:00Z')
                        """, "settled_" + i, "run_s", "item_" + i, "job51", 1000L + i, "key-s-" + i);
            }
            Integer settledCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM manual_deliver_queue_record WHERE status='SUCCESS' AND acknowledged=1",
                    Integer.class);
            Integer unconfirmedCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM manual_deliver_queue_record WHERE request_id='unconfirmed_keep'",
                    Integer.class);
            assertEquals(500, settledCount, "已确认终态投递记录应由触发器自动裁剪在 500 条内");
            assertEquals(1, unconfirmedCount, "待核对 UNCONFIRMED 记录绝不可被历史裁剪误删");
        } finally { queue.shutdown(); }
    }

    @Test
    void transientSqliteBusyDoesNotPermanentlyDisableDeliveryService() {
        var queue = open((platform, request) -> Map.of("success", true));
        try {
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("CREATE TRIGGER busy_once BEFORE UPDATE ON manual_deliver_queue_record "
                    + "BEGIN SELECT RAISE(ABORT, 'SQLITE_BUSY: database is locked'); END");
            queue.enqueue("job51", "req_busy_1", item(1));
            done(queue);
            assertEquals("CIRCUIT_BROKEN", queue.getStatus("job51").state());
            assertEquals(0, calls.get(), "写日志撞忙失败时当批必须 fail-closed 停止发送");

            jdbc.execute("DROP TRIGGER busy_once");
            var receipt = queue.enqueue("job51", "req_after_busy", item(2));
            done(queue);
            assertEquals("SUCCESS", queue.getRequest(receipt.requestId()).state());
            assertEquals(1, calls.get(), "瞬时 SQLITE_BUSY 恢复后不应把整个投递服务永久锁死到重启");
        } finally { queue.shutdown(); }
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 10, 30})
    void desktopSafeExitPreservesReceiptWindowDuringImageUpload(int receiptDelaySeconds) throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        var pollsAfterStop = new java.util.concurrent.atomic.AtomicInteger();
        var stopRequested = new java.util.concurrent.atomic.AtomicBoolean();
        var uploading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var queue = open((platform, request) -> {
            DeliveryAttempt.imageChat();
            DeliveryAttempt.upload();
            DeliveryAttempt.receipt();
            uploading.countDown();
            await(release);
            return Map.of("success", true, "imageResumeStatus", "SENT", "message", "文字与图简均已送达");
        });
        ReflectionTestUtils.setField(queue, "deliveryClock", (java.util.function.LongSupplier) () -> {
            if (stopRequested.get()) pollsAfterStop.incrementAndGet();
            return clock.get();
        });
        try {
            var run = queue.startBatch("job51", List.of(item(1), item(2)), "safe_exit_" + receiptDelaySeconds);
            await(uploading);
            assertEquals(ManualBatchDeliverService.ExitResult.BUSY, queue.desktopExit("safe-owner", "prepare"));
            assertEquals(ManualBatchDeliverService.ExitResult.BUSY, queue.desktopExit("safe-owner", "stop"));
            stopRequested.set(true);

            // 确保 deliverOne 已在停止态下完成至少一次超时轮询，再推进时钟至 5s / 10s / 30s
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                while (pollsAfterStop.get() < 1) Thread.sleep(10);
            });
            clock.addAndGet(TimeUnit.SECONDS.toNanos(receiptDelaySeconds));
            int beforeAdvance = pollsAfterStop.get();
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                while (pollsAfterStop.get() < beforeAdvance + 2) Thread.sleep(10);
            });
            assertEquals(ManualBatchDeliverService.ExitResult.BUSY, queue.desktopExit("safe-owner", "status"),
                    "图简回执尚未超时前必须继续等待，不得在 4 秒处误标 UNCONFIRMED");

            release.countDown();
            done(queue);
            assertEquals(ManualBatchDeliverService.ExitResult.READY, queue.desktopExit("safe-owner", "commit"));
            var status = queue.getStatus("job51");
            assertEquals("STOPPED", status.state());
            assertEquals("SUCCESS", status.items().get(0).status());
            assertEquals("SENT", status.items().get(0).imageResumeStatus());
            assertEquals("SKIPPED", status.items().get(1).status());
            assertEquals(1, calls.get(), "安全退出只停止后续投递，严禁重发");
            assertEquals(0, queue.actionCount(), "图简回执送达后不应残留待核对项");
            assertEquals("SENT", new JdbcTemplate(source).queryForObject(
                    "SELECT image_status FROM manual_deliver_queue_record WHERE run_id=? AND job_id=1",
                    String.class, run.runId()));
        } finally {
            release.countDown();
            queue.shutdown();
        }
        var restarted = open((platform, request) -> fail("重启后不得自动重发"));
        try {
            assertEquals(0, restarted.actionCount(), "重启恢复后队列与数据库状态保持一致，无误报待核对");
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void genuineImageReceiptTimeoutStaysUnconfirmedAndLateConfirmedReceiptReconcilesExactItemOnly() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        var uploading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var outcome = new AtomicReference<>(Map.<String, Object>of("success", true, "imageResumeStatus", "SENT", "message", "迟到图简已送达"));
        var queue = open((platform, request) -> {
            DeliveryAttempt.imageChat();
            DeliveryAttempt.upload();
            DeliveryAttempt.receipt();
            uploading.countDown();
            await(release);
            return outcome.get();
        });
        ReflectionTestUtils.setField(queue, "deliveryClock", (java.util.function.LongSupplier) clock::get);
        try {
            var jdbc = new JdbcTemplate(source);
            jdbc.update("""
                    INSERT INTO manual_deliver_queue_record(
                        request_id,run_id,item_id,platform,job_id,job_key,position,status,image_status,
                        result_code,acknowledged,job_closed,created_at,updated_at)
                    VALUES('hist_unconfirmed','run_old','item_old','job51',1,'key-1',1,'SUCCESS','UNCONFIRMED',
                        'SUCCESS',0,0,'2026-01-01T00:00:00Z','2026-01-01T00:00:00Z')
                    """);
            var receipt = queue.enqueue("job51", "late_receipt_req", item(1));
            await(uploading);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(91));
            done(queue);
            assertEquals("UNCONFIRMED", jdbc.queryForObject(
                    "SELECT image_status FROM manual_deliver_queue_record WHERE item_id=?",
                    String.class, receipt.itemId()), "超过完整超时期限未收到回执时应如实记为待核对");
            assertEquals(2, queue.actionCount());

            // 放行同一次在途投递的迟到确认回执
            release.countDown();
            assertTimeoutPreemptively(Duration.ofSeconds(4), () -> {
                while (!"SENT".equals(jdbc.queryForObject(
                        "SELECT image_status FROM manual_deliver_queue_record WHERE item_id=?",
                        String.class, receipt.itemId()))) {
                    Thread.sleep(10);
                }
            });
            assertEquals("UNCONFIRMED", jdbc.queryForObject(
                    "SELECT image_status FROM manual_deliver_queue_record WHERE item_id='item_old'",
                    String.class), "迟到回执仅按精确 item_id 纠正，绝不可误改同岗历史待核对记录");
            assertEquals(1, queue.actionCount());
            assertEquals(1, calls.get());
        } finally {
            release.countDown();
            queue.shutdown();
        }
    }

    @Test
    void genuineNoReceiptReturnedAfterTimeoutRemainsUnconfirmed() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        var uploading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var queue = open((platform, request) -> {
            DeliveryAttempt.imageChat();
            DeliveryAttempt.upload();
            DeliveryAttempt.receipt();
            uploading.countDown();
            await(release);
            return Map.of("success", true, "imageResumeStatus", "UNCONFIRMED", "message", "图简未确认");
        });
        ReflectionTestUtils.setField(queue, "deliveryClock", (java.util.function.LongSupplier) clock::get);
        try {
            var receipt = queue.enqueue("job51", "real_unconfirmed_req", item(3));
            await(uploading);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(91));
            done(queue);
            release.countDown();
            Thread.sleep(150);
            assertEquals("UNCONFIRMED", new JdbcTemplate(source).queryForObject(
                    "SELECT image_status FROM manual_deliver_queue_record WHERE item_id=?",
                    String.class, receipt.itemId()));
            assertEquals(1, queue.actionCount(), "真正未拿到送达回执的记录仍需保留待核对");
            assertEquals(1, calls.get());
        } finally {
            release.countDown();
            queue.shutdown();
        }
    }

    @Test
    void latePlainFailureAfterSubmitTimeoutMustNotClearDuplicateDeliveryProtection() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        var submitted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var queue = open((platform, request) -> {
            DeliveryAttempt.receipt();
            submitted.countDown();
            await(release);
            try {
                return Map.of("success", false, "message", "网络异常未收到应答");
            } finally {
                finished.countDown();
            }
        });
        ReflectionTestUtils.setField(queue, "deliveryClock", (java.util.function.LongSupplier) clock::get);
        try {
            var receipt = queue.enqueue("job51", "late_fail_req", item(42));
            await(submitted);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(91));
            done(queue);
            var jdbc = new JdbcTemplate(source);
            assertEquals("UNCONFIRMED", jdbc.queryForObject(
                    "SELECT status FROM manual_deliver_queue_record WHERE item_id=?",
                    String.class, receipt.itemId()));
            assertEquals(1, queue.actionCount());

            release.countDown();
            await(finished);
            Thread.sleep(150);

            assertEquals("UNCONFIRMED", jdbc.queryForObject(
                    "SELECT status FROM manual_deliver_queue_record WHERE item_id=?",
                    String.class, receipt.itemId()), "迟到的普通失败结果绝不可将 UNCONFIRMED 覆写为 FAILED");
            assertEquals(1, queue.actionCount(), "待核对计数必须保持，不可解除防重投保护");
            var journal = (DeliveryJournal) ReflectionTestUtils.getField(queue, "journal");
            assertNotNull(journal);
            assertTrue(journal.blocked("job51", "key-42", 42L), "迟到普通失败后防重投检查必须仍然返回 blocked=true");
            var duplicate = assertThrows(IllegalStateException.class,
                    () -> queue.enqueue("job51", "retry_same_job_42", item(42)));
            assertTrue(duplicate.getMessage().contains("核对"), duplicate.getMessage());
            assertEquals(1, calls.get());
        } finally {
            release.countDown();
            queue.shutdown();
        }
    }

    @Test
    void lateImageFailureAfterUploadTimeoutMustNotDowngradeUnconfirmedToFailed() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        var uploading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var queue = open((platform, request) -> {
            DeliveryAttempt.imageChat();
            DeliveryAttempt.upload();
            DeliveryAttempt.receipt();
            uploading.countDown();
            await(release);
            try {
                return Map.of("success", true, "imageResumeStatus", "FAILED", "message", "上传后网络断开");
            } finally {
                finished.countDown();
            }
        });
        ReflectionTestUtils.setField(queue, "deliveryClock", (java.util.function.LongSupplier) clock::get);
        try {
            var receipt = queue.enqueue("job51", "late_img_fail_req", item(43));
            await(uploading);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(91));
            done(queue);

            release.countDown();
            await(finished);
            Thread.sleep(150);

            assertEquals("UNCONFIRMED", new JdbcTemplate(source).queryForObject(
                    "SELECT image_status FROM manual_deliver_queue_record WHERE item_id=?",
                    String.class, receipt.itemId()), "上传超时后迟到的普通失败结果不可降级覆盖 UNCONFIRMED");
            assertEquals(1, queue.actionCount());
        } finally {
            release.countDown();
            queue.shutdown();
        }
    }

    @Test
    void boundaryRaceBetweenTimeoutAndImageReceiptNeverLeavesUnconfirmed() throws Exception {
        for (int round = 0; round < 10; round++) {
            var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
            var uploading = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var pollCount = new java.util.concurrent.atomic.AtomicInteger();
            var queue = open((platform, request) -> {
                DeliveryAttempt.imageChat();
                DeliveryAttempt.upload();
                DeliveryAttempt.receipt();
                uploading.countDown();
                await(release);
                return Map.of("success", true, "imageResumeStatus", "SENT", "message", "临界点图简送达");
            });
            ReflectionTestUtils.setField(queue, "deliveryClock", (java.util.function.LongSupplier) () -> {
                int step = pollCount.incrementAndGet();
                if (step == 2 && uploading.getCount() == 0) {
                    // 在判超时的同一临界时刻放行虚拟线程返回 SENT，制造原 expired 锁外竞态窗口
                    release.countDown();
                    return clock.get() + TimeUnit.SECONDS.toNanos(91);
                }
                return clock.get();
            });
            try {
                int jobId = 100 + round;
                var receipt = queue.enqueue("job51", "race_req_" + round, item(jobId));
                await(uploading);
                done(queue);
                var jdbc = new JdbcTemplate(source);
                assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                    while (!"SENT".equals(jdbc.queryForObject(
                            "SELECT image_status FROM manual_deliver_queue_record WHERE item_id=?",
                            String.class, receipt.itemId()))) {
                        Thread.sleep(10);
                    }
                });
                assertEquals("SUCCESS", jdbc.queryForObject(
                        "SELECT status FROM manual_deliver_queue_record WHERE item_id=?",
                        String.class, receipt.itemId()));
                assertEquals(0, queue.actionCount(), "第 " + round + " 轮临界点送达不得残留待核对");
            } finally {
                release.countDown();
                queue.shutdown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {1005L, 1015L, 1060L})
    void realClockBoundaryPlainFailurePastDeadlinePreservesDuplicateDeliveryProtection(long delayMs) throws Exception {
        source.setUrl("jdbc:sqlite:" + temp.resolve("queue.db"));
        var adapter = mock(PlatformJobAdapter.class);
        when(adapter.capabilities()).thenReturn(PlatformCapabilities.builder().supportsSingleDeliver(true).build());
        when(adapter.platform()).thenReturn("job51");
        when(adapter.getJobById(anyLong())).thenAnswer(call -> {
            long id = call.getArgument(0);
            return CanonicalJob.builder().id(id).platform("job51").jobKey("key-" + id).build();
        });
        PlatformDeliveryExecutor shortTimeoutPlugin = new PlatformDeliveryExecutor() {
            public String platformKey() { return "job51"; }
            public Integer configuredLimit() { return 10; }
            public int timeoutSeconds() { return 1; }
            public Map<String, Object> deliver(BatchDeliverItemRequest item, java.util.function.BooleanSupplier cancelled) {
                calls.incrementAndGet();
                DeliveryAttempt.submit("已点击发送");
                DeliveryAttempt.receipt();
                try { Thread.sleep(delayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return Map.of("success", false, "message", "临界超时普通失败");
            }
        };
        var queue = new ManualBatchDeliverService(
                List.of(shortTimeoutPlugin), null, 0, 0,
                new PlatformJobAdapterRegistry(List.of(adapter)), mock(ApplicationTrackerService.class));
        ReflectionTestUtils.setField(queue, "dataSource", source);
        ReflectionTestUtils.setField(queue, "coordinator", coordinator);
        queue.recoverJournal();
        try {
            long jobId = 300 + delayMs;
            var receipt = queue.enqueue("job51", "boundary_fail_" + delayMs, item((int) jobId));
            done(queue);
            Thread.sleep(200);
            var jdbc = new JdbcTemplate(source);
            assertEquals("UNCONFIRMED", jdbc.queryForObject(
                    "SELECT status FROM manual_deliver_queue_record WHERE item_id=?",
                    String.class, receipt.itemId()), "超过 1s 期限后返回的普通失败（" + delayMs + "ms）必须保持 UNCONFIRMED");
            var journal = (DeliveryJournal) ReflectionTestUtils.getField(queue, "journal");
            assertNotNull(journal);
            assertTrue(journal.blocked("job51", "key-" + jobId, jobId));
            assertThrows(IllegalStateException.class,
                    () -> queue.enqueue("job51", "retry_boundary_" + delayMs, item((int) jobId)));
        } finally {
            queue.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateConfirmedReceiptClearsStaleBatchWarningForSingleAndStopsWithoutResumingForMulti(boolean imageStage) throws Exception {
        source.setUrl("jdbc:sqlite:" + temp.resolve("late-batch-" + imageStage + ".db"));
        var adapter = mock(PlatformJobAdapter.class);
        when(adapter.capabilities()).thenReturn(PlatformCapabilities.builder().supportsSingleDeliver(true).build());
        when(adapter.platform()).thenReturn("job51");
        when(adapter.getJobById(anyLong())).thenAnswer(call -> {
            long id = call.getArgument(0);
            return CanonicalJob.builder().id(id).platform("job51").jobKey("key-" + id).build();
        });
        var singleRelease = new CountDownLatch(1);
        var multiRelease = new CountDownLatch(1);
        var currentRelease = new java.util.concurrent.atomic.AtomicReference<>(singleRelease);
        PlatformDeliveryExecutor plugin = new PlatformDeliveryExecutor() {
            public String platformKey() { return "job51"; }
            public Integer configuredLimit() { return 10; }
            public int timeoutSeconds() { return 1; }
            public Map<String, Object> deliver(BatchDeliverItemRequest item, java.util.function.BooleanSupplier cancelled) {
                calls.incrementAndGet();
                DeliveryAttempt.submit("已点击发送");
                if (imageStage) {
                    DeliveryAttempt.imageChat();
                    DeliveryAttempt.upload();
                }
                DeliveryAttempt.receipt();
                await(currentRelease.get());
                return imageStage
                        ? Map.of("success", true, "imageResumeStatus", "SENT", "message", "文字与图简均已送达")
                        : Map.of("success", true, "message", "文字已送达");
            }
        };
        var queue = new ManualBatchDeliverService(
                List.of(plugin), null, 0, 0,
                new PlatformJobAdapterRegistry(List.of(adapter)), mock(ApplicationTrackerService.class));
        ReflectionTestUtils.setField(queue, "dataSource", source);
        ReflectionTestUtils.setField(queue, "coordinator", coordinator);
        queue.recoverJournal();
        try {
            // 场景 1：单条投递超时后进入 CIRCUIT_BROKEN，迟到确认成功后应同步更新批次为 COMPLETED 且清除旧待核对提示
            var single = queue.enqueue("job51", "late_single_" + imageStage, item(701));
            done(queue);
            var pausedSingle = queue.getStatus("job51");
            assertEquals("CIRCUIT_BROKEN", pausedSingle.state());
            assertNotNull(pausedSingle.circuitBreakReason());

            singleRelease.countDown();
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                while (!"COMPLETED".equals(queue.getStatus("job51").state())) {
                    Thread.sleep(15);
                }
            });
            var resolvedSingle = queue.getStatus("job51");
            assertEquals("COMPLETED", resolvedSingle.state());
            assertNull(resolvedSingle.circuitBreakReason(), "单条迟到确认成功后必须清除旧的待核对批次提示");
            assertEquals(0, queue.actionCount());
            assertEquals(1, resolvedSingle.successCount());
            assertEquals(0, resolvedSingle.failedCount());
            assertEquals(0, resolvedSingle.imageUnconfirmedCount());
            if (imageStage) {
                assertEquals(1, resolvedSingle.imageSentCount());
            }
            assertEquals("SUCCESS", new JdbcTemplate(source).queryForObject(
                    "SELECT status FROM manual_deliver_queue_record WHERE item_id=?",
                    String.class, single.itemId()));

            // 场景 2：多条批次首条超时导致后续条目已停止；迟到确认成功后应转为 STOPPED、清除旧待核对提示，且绝不自动续发第 2 条
            calls.set(0);
            currentRelease.set(multiRelease);
            queue.enqueue("job51", "late_multi_1_" + imageStage, item(702));
            queue.enqueue("job51", "late_multi_2_" + imageStage, item(703));
            done(queue);
            var pausedMulti = queue.getStatus("job51");
            assertEquals("CIRCUIT_BROKEN", pausedMulti.state());
            assertEquals(1, pausedMulti.skippedCount());

            multiRelease.countDown();
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                while (!"STOPPED".equals(queue.getStatus("job51").state())) {
                    Thread.sleep(15);
                }
            });
            Thread.sleep(150);
            var resolvedMulti = queue.getStatus("job51");
            assertEquals("STOPPED", resolvedMulti.state());
            assertNotNull(resolvedMulti.circuitBreakReason());
            assertFalse(resolvedMulti.circuitBreakReason().contains("核对"), resolvedMulti.circuitBreakReason());
            assertFalse(resolvedMulti.circuitBreakReason().contains("图简"), resolvedMulti.circuitBreakReason());
            assertTrue(resolvedMulti.circuitBreakReason().contains("未发送"), resolvedMulti.circuitBreakReason());
            assertEquals(0, queue.actionCount());
            assertEquals(1, calls.get(), "迟到确认成功后严禁自动恢复发送已停止的后续岗位");
            assertEquals(1, resolvedMulti.successCount());
            assertEquals(1, resolvedMulti.skippedCount());
            assertEquals("SKIPPED", resolvedMulti.items().get(1).status());
            assertEquals("STOPPED", resolvedMulti.items().get(1).resultCode());
        } finally {
            singleRelease.countDown();
            multiRelease.countDown();
            queue.shutdown();
        }
    }

    @Test
    void lateConfirmedReceiptClearsCircuitBreakEvenWhenEarlierSuccessHasUnconfirmedImage() throws Exception {
        source.setUrl("jdbc:sqlite:" + temp.resolve("late-batch-earlier-image-unconfirmed.db"));
        var adapter = mock(PlatformJobAdapter.class);
        when(adapter.capabilities()).thenReturn(PlatformCapabilities.builder().supportsSingleDeliver(true).build());
        when(adapter.platform()).thenReturn("boss");
        when(adapter.getJobById(anyLong())).thenAnswer(call -> {
            long id = call.getArgument(0);
            return CanonicalJob.builder().id(id).platform("boss").jobKey("key-" + id).build();
        });
        var releaseB = new CountDownLatch(1);
        PlatformDeliveryExecutor plugin = new PlatformDeliveryExecutor() {
            public String platformKey() { return "boss"; }
            public Integer configuredLimit() { return 10; }
            public int timeoutSeconds() { return 1; }
            public Map<String, Object> deliver(BatchDeliverItemRequest item, java.util.function.BooleanSupplier cancelled) {
                calls.incrementAndGet();
                if (item.jobId() == 801L) {
                    return Map.of(
                            "success", true,
                            "imageResumeStatus", "UNCONFIRMED",
                            "imageResumeWarning", true,
                            "message", "招呼语已发，图片简历待核对"
                    );
                }
                DeliveryAttempt.submit("已点击发送");
                DeliveryAttempt.receipt();
                await(releaseB);
                return Map.of("success", true, "message", "已发送");
            }
        };
        var queue = new ManualBatchDeliverService(
                List.of(plugin), null, 0, 0,
                new PlatformJobAdapterRegistry(List.of(adapter)), mock(ApplicationTrackerService.class));
        ReflectionTestUtils.setField(queue, "dataSource", source);
        ReflectionTestUtils.setField(queue, "coordinator", coordinator);
        queue.recoverJournal();
        try {
            var itemA = queue.enqueue("boss", "mix_img_item_a", item(801));
            queue.enqueue("boss", "mix_img_item_b", item(802));
            queue.enqueue("boss", "mix_img_item_c", item(803));
            assertTimeoutPreemptively(Duration.ofSeconds(6), () -> {
                while ("RUNNING".equals(queue.getStatus("boss").state())) Thread.sleep(10);
            });

            var paused = queue.getStatus("boss");
            assertEquals("CIRCUIT_BROKEN", paused.state());
            assertEquals("SUCCESS", paused.items().get(0).status());
            assertEquals("UNCONFIRMED", paused.items().get(0).imageResumeStatus());
            assertEquals("UNCONFIRMED", paused.items().get(1).status());
            assertEquals("SKIPPED", paused.items().get(2).status());

            // 用户对 A 的图简待核对点了「知道了」
            queue.review("boss", itemA.itemId(), "READ");

            // B 迟到回执确认成功：批次必须解除旧熔断转为 STOPPED，A 的图简状态独立保留，C 绝不续发
            releaseB.countDown();
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                while (!"STOPPED".equals(queue.getStatus("boss").state())) {
                    Thread.sleep(15);
                }
            });
            Thread.sleep(150);

            var resolved = queue.getStatus("boss");
            assertEquals("STOPPED", resolved.state());
            assertNotNull(resolved.circuitBreakReason());
            assertFalse(resolved.circuitBreakReason().contains("核对"), resolved.circuitBreakReason());
            assertTrue(resolved.circuitBreakReason().contains("未发送"), resolved.circuitBreakReason());
            assertEquals(0, queue.actionCount());
            assertEquals(2, resolved.successCount());
            assertEquals(1, resolved.imageUnconfirmedCount());
            assertEquals("UNCONFIRMED", resolved.items().get(0).imageResumeStatus());
            assertEquals("SUCCESS", resolved.items().get(1).status());
            assertEquals("SKIPPED", resolved.items().get(2).status());
            assertEquals("STOPPED", resolved.items().get(2).resultCode());
            assertEquals(2, calls.get(), "迟到确认成功后严禁自动恢复发送第 3 岗 C");
        } finally {
            releaseB.countDown();
            queue.shutdown();
        }
    }
}
