package com.zeqi.worker.utils;

import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * 线程休眠工具。
 * <p>
 * 这里原来还有一整套独立的浏览器初始化（launch + newContext + 伪造 UA + addInitScript 注入 stealth 脚本），
 * 那是迁到 patchright 之前的旧方案，全部是反检测的泄漏点，已删除。
 * 浏览器统一由 {@link com.zeqi.worker.manager.PlaywrightManager} 管理，不要在这里再起一个。
 */
@Slf4j
public class PlaywrightUtil {

    /**
     * 等待指定时间（秒）
     *
     * @param seconds 等待的秒数
     */
    public static void sleep(int seconds) {
        try {
            TimeUnit.SECONDS.sleep(seconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Sleep被中断", e);
        }
    }

    /**
     * 等待指定时间（毫秒）
     */
    /**
     * 把固定停顿改为随机区间 [base, base*1.5]：只会比原固定值更慢、不会更快，
     * 目的是降低自动化采集的固定节奏、保护账号；每日上限与熔断逻辑不受影响。
     * random01 为 [0,1] 随机数，抽成纯函数便于单测断言区间。
     */
    public static long jitteredPauseMs(long baseMillis, double random01) {
        if (baseMillis <= 0) return 0;
        double clamped = Math.max(0.0, Math.min(1.0, random01));
        return baseMillis + Math.round(baseMillis * 0.5 * clamped);
    }

    /** 固定停顿的随机化版本，见 {@link #jitteredPauseMs}。 */
    public static long randomPauseMs(long baseMillis) {
        return jitteredPauseMs(baseMillis, ThreadLocalRandom.current().nextDouble());
    }

    public static void sleepMs(long millis) {
        if (millis <= 0) return;
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Sleep被中断", e);
        }
    }
}
