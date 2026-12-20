package com.zeqi.worker.service;

import com.zeqi.application.scoring.platform.CanonicalJob;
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

    private ManualBatchDeliverService open(ManualBatchDeliverService.SingleDeliverInvoker fake) {
        source.setUrl("jdbc:sqlite:" + temp.resolve("queue.db"));
        var adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn("job51");
        when(adapter.getJobById(anyLong())).thenAnswer(call -> {
            long id = call.getArgument(0);
            return CanonicalJob.builder().id(id).platform("job51")
                    .jobKey(id == 2L ? secondKey.get() : "key-" + id).build();
        });
        var queue = new ManualBatchDeliverService((platform, request) -> {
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
}
