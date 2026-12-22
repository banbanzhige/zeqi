package com.zeqi.worker.dto;

import com.zeqi.application.scoring.entity.JobTrackEntity;

import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.function.Consumer;

/** 每轮独立的进度接收器。方向仅进入任务中心快照，不追加到广播文案和历史记录。 */
public final class MonitorProgress implements Consumer<JobProgressMessage> {
    private record Track(Long id, String name, int index, int total) {}

    private final String runId;
    private final Consumer<JobProgressMessage> messages;
    private volatile Track current;

    public MonitorProgress(String runId, Consumer<JobProgressMessage> messages) {
        this.runId = runId;
        this.messages = messages;
    }

    @Override
    public void accept(JobProgressMessage message) {
        messages.accept(message);
    }

    /** 多个方向共享一次列表读取时，不随意选取第一个方向。 */
    public void select(JobTrackEntity track, int index, int total) {
        current = track == null || track.getId() == null ? null
                : new Track(track.getId(), track.getName(), index, total);
    }

    public void clearTrack() {
        current = null;
    }

    public void selectOwners(List<Long> owners, SequencedMap<Long, JobTrackEntity> orderedTracks) {
        if (owners.size() != 1 || !orderedTracks.containsKey(owners.getFirst())) {
            clearTrack();
            return;
        }
        Long id = owners.getFirst();
        select(orderedTracks.get(id), List.copyOf(orderedTracks.keySet()).indexOf(id) + 1, orderedTracks.size());
    }

    public void appendTrack(Map<String, Object> status) {
        Track track = current;
        if (track != null && runId != null && runId.equals(status.get("runId"))) {
            putTrack(status, track.id(), track.name(), track.index(), track.total());
        }
    }

    public static void putTrack(Map<String, Object> status, Long id, String name, Integer index, Integer total) {
        if (id == null || status.get("runId") == null) return;
        status.put("currentActiveTrackId", id);
        status.put("currentActiveTrackName", name);
        status.put("currentActiveTrackIndex", index);
        status.put("currentTotalActiveTracks", total);
    }
}
