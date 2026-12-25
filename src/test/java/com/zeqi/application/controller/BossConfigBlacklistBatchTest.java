package com.zeqi.application.controller;

import com.zeqi.application.controller.BossConfigController.BatchBlacklistItem;
import com.zeqi.application.controller.BossConfigController.BatchBlacklistRequest;
import com.zeqi.application.entity.BlacklistEntity;
import com.zeqi.application.scoring.service.PendingQueueCountService;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.scheduler.BossMonitorScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BossConfigBlacklistBatchTest {

    @Test
    void batchAddNormalizesTypesDeduplicatesAndTriggersSingleRefresh() {
        BossService bossService = mock(BossService.class);
        PendingQueueCountService pendingQueueCountService = mock(PendingQueueCountService.class);
        BossConfigController controller = new BossConfigController(
                bossService,
                mock(BossResumeImageService.class),
                mock(BossMonitorScheduler.class)
        );
        ReflectionTestUtils.setField(controller, "pendingQueueCountService", pendingQueueCountService);

        when(bossService.addBlacklist("company", "劳务派遣")).thenReturn(true);
        when(bossService.addBlacklist("job_content", "培训贷")).thenReturn(true);
        when(bossService.addBlacklist("job", "兼职")).thenReturn(false); // 库中已存在
        when(bossService.addBlacklist("recruiter", "猎头")).thenReturn(true);
        when(bossService.addBlacklist("company", "未知类型回退公司")).thenReturn(true);

        BlacklistEntity existing = new BlacklistEntity();
        existing.setId(1L);
        existing.setType("company");
        existing.setValue("现东家");
        when(bossService.getAllBlacklist()).thenReturn(List.of(existing));

        BatchBlacklistRequest req = new BatchBlacklistRequest(List.of(
                new BatchBlacklistItem("COMPANY", "  劳务派遣 "),
                new BatchBlacklistItem("company", "劳务派遣"), // 同批重复
                new BatchBlacklistItem("job_content", "培训贷"),
                new BatchBlacklistItem("job", "兼职"),
                new BatchBlacklistItem("recruiter", "猎头"),
                new BatchBlacklistItem("invalid_type", "未知类型回退公司"),
                new BatchBlacklistItem("job", "   ")
        ));

        ResponseEntity<Map<String, Object>> resp = controller.addBlacklistBatch(req);

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals(true, resp.getBody().get("success"));
        assertEquals(4, resp.getBody().get("addedCount"));
        assertEquals(2, resp.getBody().get("skippedCount"));
        assertEquals(1, resp.getBody().get("totalCount"));

        verify(bossService, times(1)).addBlacklist("company", "劳务派遣");
        verify(bossService, times(1)).addBlacklist("job_content", "培训贷");
        verify(bossService, times(1)).addBlacklist("job", "兼职");
        verify(bossService, times(1)).addBlacklist("recruiter", "猎头");
        verify(bossService, times(1)).addBlacklist("company", "未知类型回退公司");
        verify(bossService, never()).removeBlacklist(anyString(), anyString());
        verify(pendingQueueCountService, times(1)).invalidateAll();
    }

    @Test
    void batchAddWithNoNewEntriesSkipsRefresh() {
        BossService bossService = mock(BossService.class);
        PendingQueueCountService pendingQueueCountService = mock(PendingQueueCountService.class);
        BossConfigController controller = new BossConfigController(
                bossService,
                mock(BossResumeImageService.class),
                mock(BossMonitorScheduler.class)
        );
        ReflectionTestUtils.setField(controller, "pendingQueueCountService", pendingQueueCountService);

        when(bossService.addBlacklist("company", "劳务派遣")).thenReturn(false);
        when(bossService.getAllBlacklist()).thenReturn(List.of());

        ResponseEntity<Map<String, Object>> resp = controller.addBlacklistBatch(
                new BatchBlacklistRequest(List.of(new BatchBlacklistItem("company", "劳务派遣")))
        );

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals(0, resp.getBody().get("addedCount"));
        assertEquals(1, resp.getBody().get("skippedCount"));
        verify(pendingQueueCountService, never()).invalidateAll();
    }

    @Test
    void batchAddRejectsOversizedPayload() {
        BossService bossService = mock(BossService.class);
        BossConfigController controller = new BossConfigController(
                bossService,
                mock(BossResumeImageService.class),
                mock(BossMonitorScheduler.class)
        );
        List<BatchBlacklistItem> tooMany = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            tooMany.add(new BatchBlacklistItem("job", "词" + i));
        }

        ResponseEntity<Map<String, Object>> resp = controller.addBlacklistBatch(new BatchBlacklistRequest(tooMany));

        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals(false, resp.getBody().get("success"));
        verify(bossService, never()).addBlacklist(anyString(), anyString());
    }
}
