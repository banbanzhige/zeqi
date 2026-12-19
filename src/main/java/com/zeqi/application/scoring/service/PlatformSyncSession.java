package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.dto.ScoringModels;
import java.util.concurrent.ConcurrentHashMap;

/** 在远程读取前获取，持写锁提交前校验。退出或切号时只使对应平台的在途结果过期。 */
public final class PlatformSyncSession {
    private static final ConcurrentHashMap<String, PlatformSyncSession> CURRENT = new ConcurrentHashMap<>();
    private final String platform;

    private PlatformSyncSession(String platform) { this.platform = platform; }

    public static PlatformSyncSession capture(String platform) {
        return CURRENT.computeIfAbsent(ScoringModels.normalizePlatform(platform), PlatformSyncSession::new);
    }

    public static void invalidate(String platform) {
        ScoringWriteLock.LOCK.lock();
        try {
            CURRENT.remove(ScoringModels.normalizePlatform(platform));
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public boolean current() { return CURRENT.get(platform) == this; }

    public void check() {
        if (!current()) throw new IllegalStateException("登录状态已变化，已丢弃旧会话的同步结果");
    }
}
