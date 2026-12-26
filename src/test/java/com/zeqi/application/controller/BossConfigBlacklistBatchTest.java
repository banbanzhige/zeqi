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

    @Test
    void singleAndBatchAddSplitDelimitedTermsAndPreserveEnglishCommaInCompanyNames() {
        assertEquals(
                List.of("暖通", "机电", "排水", "精密空调", "制冷", "蓄电池", "PLC", "NPU", "DPU"),
                BossService.splitBlacklistInput("job_content", "暖通、机电、排水、精密空调、制冷、蓄电池、PLC、NPU、DPU、plc")
        );
        assertEquals(
                List.of("暖通", "PLC", "Senior Java", "NPU"),
                BossService.splitBlacklistInput("job_content", "暖通、\u3000PLC、\u00A0PLC 、\u202Fplc、Senior\u00A0Java、\uFEFFNPU"),
                "全角空格、NBSP(U+00A0/U+202F)与零宽字符应被统一归一化并正确去重"
        );
        assertEquals(
                List.of("Apple, Inc.", "某外包公司"),
                BossService.splitBlacklistInput("company", "Apple, Inc.、某外包公司；apple, inc.")
        );
        assertEquals(
                List.of("Smith, John", "猎头"),
                BossService.splitBlacklistInput("recruiter", "Smith, John、猎头；smith, john"),
                "招聘者英文姓名/头衔中的半角逗号应保留不误拆"
        );

        BossService bossService = mock(BossService.class);
        PendingQueueCountService pendingQueueCountService = mock(PendingQueueCountService.class);
        BossConfigController controller = new BossConfigController(
                bossService,
                mock(BossResumeImageService.class),
                mock(BossMonitorScheduler.class)
        );
        ReflectionTestUtils.setField(controller, "pendingQueueCountService", pendingQueueCountService);

        when(bossService.addBlacklist(eq("job_content"), anyString())).thenReturn(true);
        when(bossService.addBlacklist("job_content", "NPU")).thenReturn(false); // 模拟库中已存在
        when(bossService.getAllBlacklist()).thenReturn(List.of());

        ResponseEntity<Map<String, Object>> batchResp = controller.addBlacklistBatch(new BatchBlacklistRequest(List.of(
                new BatchBlacklistItem("job_content", "暖通、机电、PLC、NPU、DPU"),
                new BatchBlacklistItem("job_content", "DPU、NPU")
        )));

        assertEquals(HttpStatus.OK, batchResp.getStatusCode());
        assertEquals(4, batchResp.getBody().get("addedCount"));
        assertEquals(3, batchResp.getBody().get("skippedCount"));
        verify(bossService, times(1)).addBlacklist("job_content", "暖通");
        verify(bossService, times(1)).addBlacklist("job_content", "机电");
        verify(bossService, times(1)).addBlacklist("job_content", "PLC");
        verify(bossService, times(1)).addBlacklist("job_content", "NPU");
        verify(bossService, times(1)).addBlacklist("job_content", "DPU");
        verify(pendingQueueCountService, times(1)).invalidateAll();
    }

    @Test
    void sanitizeLegacyCompositeBlacklistSplitsAndDeduplicatesExistingRowsIdempotently() {
        com.zeqi.application.mapper.BlacklistMapper mapper = mock(com.zeqi.application.mapper.BlacklistMapper.class);
        BlacklistEntity row1 = new BlacklistEntity();
        row1.setId(19L);
        row1.setType("job_content");
        row1.setValue("暖通、机电、PLC、NPU、DPU");
        BlacklistEntity row2 = new BlacklistEntity();
        row2.setId(21L);
        row2.setType("job_content");
        row2.setValue("DPU、NPU");
        BlacklistEntity row3 = new BlacklistEntity();
        row3.setId(22L);
        row3.setType("job_content");
        row3.setValue("NPU");
        BlacklistEntity row4 = new BlacklistEntity();
        row4.setId(23L);
        row4.setType("job_content");
        row4.setValue("npu");
        BlacklistEntity row5 = new BlacklistEntity();
        row5.setId(24L);
        row5.setType("recruiter");
        row5.setValue("Smith, John");
        BlacklistEntity row6 = new BlacklistEntity();
        row6.setId(25L);
        row6.setType("job_content");
        row6.setValue("\u00A0PLC");

        List<BlacklistEntity> inserted = new ArrayList<>();
        when(mapper.selectList(null)).thenReturn(List.of(row1, row2, row3, row4, row5, row6));
        when(mapper.insert(any(BlacklistEntity.class))).thenAnswer(inv -> {
            inserted.add(inv.getArgument(0));
            return 1;
        });
        when(mapper.deleteById(any(Long.class))).thenReturn(1);

        BossService service = new BossService(null, null, null, mapper, null, null);
        int cleaned = service.sanitizeLegacyCompositeBlacklist();

        assertEquals(4, cleaned);
        assertEquals(
                List.of("暖通", "机电", "PLC", "DPU"),
                inserted.stream().map(BlacklistEntity::getValue).toList(),
                "已有的独立词 NPU 应原样保留，带 NBSP 的脏行应被清洗并去重，仅补插缺失子词"
        );
        verify(mapper).deleteById(19L);
        verify(mapper).deleteById(21L);
        verify(mapper).deleteById(23L);
        verify(mapper).deleteById(25L);
        verify(mapper, never()).deleteById(22L);
        verify(mapper, never()).deleteById(24L);
    }
}
