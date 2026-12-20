package com.zeqi.worker.service;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** 任务身份与停止标志一次替换，旧页面不能停止接替任务或同账号的单投。 */
public final class PlatformTaskState {
    private record Task(String scanId, boolean stopping) {}
    private final AtomicReference<Task> current = new AtomicReference<>();

    public boolean tryStartScan() {
        return current.compareAndSet(null, new Task(UUID.randomUUID().toString(), false));
    }

    boolean tryStart() {
        return current.compareAndSet(null, new Task(null, false));
    }

    public String scanId() {
        var task = current.get();
        return task == null ? null : task.scanId();
    }

    public boolean requestStop(String expectedScanId) {
        var task = current.get();
        if (task == null || task.stopping() || expectedScanId == null || !expectedScanId.equals(task.scanId())) return false;
        return current.compareAndSet(task, new Task(task.scanId(), true));
    }

    public boolean requestStop() {
        var task = current.get();
        return task != null && !task.stopping() && current.compareAndSet(task, new Task(task.scanId(), true));
    }

    public boolean isRunning() { return current.get() != null; }

    public boolean isStopping() {
        var task = current.get();
        return task != null && task.stopping();
    }

    public void finish() { current.set(null); }
}
