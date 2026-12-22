package com.zeqi.application.scoring.controller;

import com.zeqi.worker.service.ManualBatchDeliverService;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverItemRequest;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QueueCenterControllerTest {
    @Test
    void enqueueRequestLookupAndItemCancelExposeStableQueueContract() {
        var service = mock(ManualBatchDeliverService.class);
        var controller = new ManualBatchDeliverController(service);
        var snapshot = BatchDeliverSnapshot.idle("zhilian");
        var receipt = new ManualBatchDeliverService.QueueReceipt(
                "request_a1", "run_a1", "request_a1-item-1", "zhilian", 7L, 1, "ACCEPTED", snapshot);
        when(service.isSupportedPlatform("zhilian")).thenReturn(true);
        when(service.enqueue(eq("zhilian"), eq("request_a1"), any(BatchDeliverItemRequest.class))).thenReturn(receipt);
        when(service.getRequest("request_a1")).thenReturn(receipt);
        when(service.cancelItem("zhilian", "run_a1", "request_a1-item-1")).thenReturn(snapshot);

        var body = Map.<String, Object>of(
                "requestId", "request_a1",
                "items", List.of(Map.of("jobId", 7, "jobName", "测试岗位")));
        var accepted = controller.enqueue("zhilian", body);
        assertEquals(200, accepted.getStatusCode().value());
        assertEquals(true, accepted.getBody().get("success"));

        var found = controller.getRequest("zhilian", "request_a1");
        assertEquals(true, found.getBody().get("found"));
        assertSame(receipt, found.getBody().get("receipt"));

        var cancelled = controller.cancelItem("zhilian", "run_a1", "request_a1-item-1");
        assertSame(snapshot, cancelled.getBody().get("snapshot"));
        verify(service).enqueue(eq("zhilian"), eq("request_a1"), any(BatchDeliverItemRequest.class));
    }

    @Test
    void missingImageConsentIsFalseAndMalformedConsentIsRejected() {
        var service = mock(ManualBatchDeliverService.class);
        var controller = new ManualBatchDeliverController(service);
        when(service.isSupportedPlatform("boss")).thenReturn(true);
        when(service.enqueue(eq("boss"), eq("consent_01"), any())).thenReturn(
                new ManualBatchDeliverService.QueueReceipt("consent_01", "run-1", "item-1", "boss", 12L, 1,
                        "PENDING", ManualBatchDeliverService.BatchDeliverSnapshot.idle("boss")));
        var ok = controller.enqueue("boss", Map.of("requestId", "consent_01", "jobId", 12L));
        assertEquals(200, ok.getStatusCode().value());
        verify(service).enqueue(eq("boss"), eq("consent_01"), argThat(item -> Boolean.FALSE.equals(item.sendImgResume())));
        var invalid = controller.enqueue("boss", Map.of("requestId", "consent_02", "jobId", 12L, "sendImgResume", "maybe"));
        assertEquals(400, invalid.getStatusCode().value());
        verify(service, never()).enqueue(eq("boss"), eq("consent_02"), any());
    }

    @Test
    void unknownRequestNeverPretendsItWasAccepted() {
        var service = mock(ManualBatchDeliverService.class);
        var controller = new ManualBatchDeliverController(service);
        when(service.isSupportedPlatform("boss")).thenReturn(true);
        when(service.getRequest("missing_request")).thenReturn(null);
        var response = controller.getRequest("boss", "missing_request");
        assertEquals(false, response.getBody().get("found"));
        assertTrue(String.valueOf(response.getBody().get("message")).contains("暂未确认"));
    }
}
