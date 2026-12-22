package com.zeqi.application.controller;

import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SystemLifecycleControllerTest {

    @Test
    void rejectsWhenShutdownTokenNotConfigured() {
        AtomicBoolean triggered = new AtomicBoolean(false);
        SystemLifecycleController controller = new SystemLifecycleController(null, "", () -> triggered.set(true));
        HttpServletRequest req = loopbackRequest("127.0.0.1");

        ResponseEntity<Map<String, Object>> res = controller.shutdown("any-token", req);
        assertEquals(HttpStatus.FORBIDDEN, res.getStatusCode());
        assertFalse(triggered.get());
    }

    @Test
    void rejectsNonLoopbackRequestsEvenWithValidToken() {
        AtomicBoolean triggered = new AtomicBoolean(false);
        SystemLifecycleController controller = new SystemLifecycleController(null, "secret-123", () -> triggered.set(true));
        HttpServletRequest req = loopbackRequest("192.168.1.50");

        ResponseEntity<Map<String, Object>> res = controller.shutdown("secret-123", req);
        assertEquals(HttpStatus.FORBIDDEN, res.getStatusCode());
        assertFalse(triggered.get());
    }

    @Test
    void rejectsInvalidTokenAndAcceptsValidLoopbackToken() {
        AtomicBoolean triggered = new AtomicBoolean(false);
        SystemLifecycleController controller = new SystemLifecycleController(null, "secret-123", () -> triggered.set(true));
        HttpServletRequest req = loopbackRequest("127.0.0.1");

        ResponseEntity<Map<String, Object>> bad = controller.shutdown("wrong-token", req);
        assertEquals(HttpStatus.FORBIDDEN, bad.getStatusCode());
        assertFalse(triggered.get());

        ResponseEntity<Map<String, Object>> ok = controller.shutdown("secret-123", req);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertTrue(triggered.get());
    }

    @Test
    void shutdownRequiresTheCurrentOwnerAndDoesNotKillAnUnfinishedSubmission() {
        var context = mock(ConfigurableApplicationContext.class);
        var queue = mock(com.zeqi.worker.service.ManualBatchDeliverService.class);
        when(context.getBean(com.zeqi.worker.service.ManualBatchDeliverService.class)).thenReturn(queue);
        var triggered = new AtomicBoolean(false);
        var controller = new SystemLifecycleController(context, "local-token", () -> triggered.set(true));
        var req = loopbackRequest("127.0.0.1");
        when(req.getHeader("X-ZeQi-Exit-Id")).thenReturn("current-id");
        when(queue.desktopExit("current-id", "commit")).thenReturn(
                com.zeqi.worker.service.ManualBatchDeliverService.ExitResult.BUSY,
                com.zeqi.worker.service.ManualBatchDeliverService.ExitResult.READY);
        assertEquals(HttpStatus.FORBIDDEN, controller.shutdown("wrong", req).getStatusCode());
        assertEquals(HttpStatus.ACCEPTED, controller.shutdown("local-token", req).getStatusCode());
        assertFalse(triggered.get());
        assertEquals(HttpStatus.OK, controller.shutdown("local-token", req).getStatusCode());
        assertTrue(triggered.get());
    }

    @Test
    void closesActiveSseStreamsBeforeSpringShutdown() {
        ConfigurableApplicationContext ctx = mock(ConfigurableApplicationContext.class);
        JobController jobController = mock(JobController.class);
        BossController bossController = mock(BossController.class);
        JobAnalysisQueueService queueService = mock(JobAnalysisQueueService.class);

        when(ctx.isActive()).thenReturn(true);
        when(ctx.getBeansOfType(JobController.class, false, false)).thenReturn(Map.of("jobController", jobController));
        when(ctx.getBeansOfType(BossController.class, false, false)).thenReturn(Map.of("bossController", bossController));
        when(ctx.getBeansOfType(JobAnalysisQueueService.class, false, false)).thenReturn(Map.of("queueService", queueService));

        SystemLifecycleController.closeActiveSseStreams(ctx);

        verify(jobController).closeAllEmitters();
        verify(bossController).closeAllEmitters();
        verify(queueService).closeAllEmitters();
    }

    private static HttpServletRequest loopbackRequest(String ip) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn(ip);
        return req;
    }
}
