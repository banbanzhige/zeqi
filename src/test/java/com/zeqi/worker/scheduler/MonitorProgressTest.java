package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.worker.dto.MonitorProgress;
import com.zeqi.worker.service.ZhilianJobService;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MonitorProgressTest {
    @Test
    void queueShowsOnlyTheCurrentScanAndNeverWakesTheBrowser() {
        var service = mock(ZhilianJobService.class);
        var scheduler = new ZhilianMonitorScheduler(null, null, service, null, null);
        when(service.currentScanId()).thenReturn("scan");
        when(service.getCurrentActiveTrackId()).thenReturn(7L);
        when(service.getCurrentActiveTrackName()).thenReturn("运营");
        when(service.getCurrentActiveTrackIndex()).thenReturn(2);
        when(service.getCurrentTotalActiveTracks()).thenReturn(2);
        assertTrack(scheduler.queueStatus());
        when(service.currentScanId()).thenReturn(null);
        assertFalse(scheduler.queueStatus().containsKey("currentActiveTrackName"));
    }

    @Test
    void mergedKeywordsUnboundTasksAndOldCallbacksCannotMislabelTheActiveTrack() {
        var progress = new MonitorProgress("scan", msg -> fail("方向不应进入广播文案"));
        var ordered = new LinkedHashMap<Long, JobTrackEntity>();
        var first = new JobTrackEntity();
        first.setId(3L);
        var second = new JobTrackEntity();
        second.setId(7L);
        second.setName("运营");
        ordered.put(3L, first);
        ordered.put(7L, second);
        progress.selectOwners(List.of(7L), ordered);
        assertTrack(snapshot(progress, "scan"));
        assertEquals(1, snapshot(progress, "next").size());
        progress.selectOwners(List.of(3L, 7L), ordered);
        assertEquals(1, snapshot(progress, "scan").size());
        progress.selectOwners(List.of(7L), ordered);
        progress.selectOwners(List.of(), ordered);
        assertEquals(1, snapshot(progress, "scan").size());
    }

    private static Map<String, Object> snapshot(MonitorProgress progress, String id) {
        var status = new LinkedHashMap<String, Object>();
        status.put("runId", id);
        progress.appendTrack(status);
        return status;
    }

    private static void assertTrack(Map<String, Object> status) {
        assertEquals(7L, status.get("currentActiveTrackId"));
        assertEquals("运营", status.get("currentActiveTrackName"));
        assertEquals(2, status.get("currentActiveTrackIndex"));
        assertEquals(2, status.get("currentTotalActiveTracks"));
    }
}
