package com.zeqi.application.scoring.service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 跨平台只读沟通与投递进展拉取器契约（T-16）。
 * <p>
 * 严格约束：
 * 1. 纯只读拉取列表/反馈接口或列表 DOM，严禁发送消息、严禁点击具体聊天窗口导致未读红点被误消；
 * 2. 未登录或触发安全验证时返回对应状态，不抛异常阻塞其他平台。
 */
public interface PlatformCommFetcher {

    String STATUS_SUCCESS = "SUCCESS";
    String STATUS_PARTIAL = "PARTIAL";
    String STATUS_CLOSED = "CLOSED";
    String STATUS_LINK_INVALID = "LINK_INVALID";
    String STATUS_NOT_LOGGED_IN = "SKIPPED_NOT_LOGGED_IN";
    String STATUS_RISK_PAUSED = "RISK_PAUSED";
    String STATUS_BROWSER_BUSY = "BROWSER_BUSY";
    String STATUS_QUOTA_EXHAUSTED = "QUOTA_EXHAUSTED";
    String STATUS_ERROR = "ERROR";

    /**
     * 按需单岗只读补抓返回的标准化岗位详情（用于将库外打招呼岗位原地拉取 JD 并入库初筛）。
     */
    record FetchedJobDetail(
            String status,
            String message,
            String externalJobKey,
            String encryptUserId,
            String jobName,
            String companyName,
            String salary,
            String location,
            String experience,
            String degree,
            String industry,
            String companyScale,
            String financingStage,
            String companyAddress,
            String hrName,
            String hrPosition,
            String hrActiveStatus,
            String jobDescription,
            String jobLabels,
            String jobUrl
    ) {
        public static FetchedJobDetail closed(String message) {
            return new FetchedJobDetail(STATUS_CLOSED, message, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }

        public static FetchedJobDetail closed(String message, String externalJobKey, String jobUrl) {
            return new FetchedJobDetail(STATUS_CLOSED, message, externalJobKey, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, jobUrl);
        }

        public static FetchedJobDetail linkInvalid(String message) {
            return new FetchedJobDetail(STATUS_LINK_INVALID, message, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }

        public static FetchedJobDetail notLoggedIn(String message) {
            return new FetchedJobDetail(STATUS_NOT_LOGGED_IN, message, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }

        public static FetchedJobDetail riskPaused(String message) {
            return new FetchedJobDetail(STATUS_RISK_PAUSED, message, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }

        public static FetchedJobDetail browserBusy(String message) {
            return new FetchedJobDetail(STATUS_BROWSER_BUSY, message, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }

        public static FetchedJobDetail quotaExhausted(String message) {
            return new FetchedJobDetail(STATUS_QUOTA_EXHAUSTED, message, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }

        public static FetchedJobDetail error(String message) {
            return new FetchedJobDetail(STATUS_ERROR, message, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }
    }

    /**
     * 智联抓取层将纯数字投递反馈与唯一完整 IM 会话在内存合并时保留的原始条目，
     * 供入库层结合本地岗位库与历史快照复核是否存在多候选后缀冲突；一旦冲突可无损拆回。
     */
    record NumericReconcileOrigin(
            FetchedCommItem originalFeedback,
            FetchedCommItem originalFull
    ) {}

    /**
     * 规范化的单条平台沟通/投递进展条目。
     */
    record FetchedCommItem(
            String platform,
            String externalThreadKey,
            String externalJobKey,
            String companyName,
            String jobName,
            String salaryText,
            String hrName,
            String hrTitle,
            String commStatus,
            String commStatusLabel,
            int unreadCount,
            String lastMessagePreview,
            boolean lastMessageFromHr,
            LocalDateTime lastActivityAt,
            String lastActivityLabel,
            String externalUrl,
            String rawSource,
            String cardType,
            String deliveryEventId,
            NumericReconcileOrigin numericReconcileOrigin,
            String interviewEvidence,
            String interviewEventKey,
            LocalDateTime interviewEventAt,
            boolean hasImChat
    ) {
        public FetchedCommItem(String platform, String externalThreadKey, String externalJobKey,
                String companyName, String jobName, String salaryText, String hrName, String hrTitle,
                String commStatus, String commStatusLabel, int unreadCount, String lastMessagePreview,
                boolean lastMessageFromHr, LocalDateTime lastActivityAt, String lastActivityLabel,
                String externalUrl, String rawSource, String cardType, String deliveryEventId,
                NumericReconcileOrigin numericReconcileOrigin, String interviewEvidence,
                String interviewEventKey, LocalDateTime interviewEventAt) {
            this(platform, externalThreadKey, externalJobKey, companyName, jobName, salaryText, hrName,
                    hrTitle, commStatus, commStatusLabel, unreadCount, lastMessagePreview, lastMessageFromHr,
                    lastActivityAt, lastActivityLabel, externalUrl, rawSource, cardType, deliveryEventId,
                    numericReconcileOrigin, interviewEvidence, interviewEventKey, interviewEventAt,
                    PlatformCommSyncService.isZhilianImSource(rawSource));
        }
        public FetchedCommItem(String platform, String externalThreadKey, String externalJobKey,
                String companyName, String jobName, String salaryText, String hrName, String hrTitle,
                String commStatus, String commStatusLabel, int unreadCount, String lastMessagePreview,
                boolean lastMessageFromHr, LocalDateTime lastActivityAt, String lastActivityLabel,
                String externalUrl, String rawSource, String cardType, String deliveryEventId,
                NumericReconcileOrigin numericReconcileOrigin, String interviewEvidence) {
            this(platform, externalThreadKey, externalJobKey, companyName, jobName, salaryText, hrName,
                    hrTitle, commStatus, commStatusLabel, unreadCount, lastMessagePreview, lastMessageFromHr,
                    lastActivityAt, lastActivityLabel, externalUrl, rawSource, cardType, deliveryEventId,
                    numericReconcileOrigin, interviewEvidence, null, null);
        }

        public FetchedCommItem(String platform, String externalThreadKey, String externalJobKey,
                String companyName, String jobName, String salaryText, String hrName, String hrTitle,
                String commStatus, String commStatusLabel, int unreadCount, String lastMessagePreview,
                boolean lastMessageFromHr, LocalDateTime lastActivityAt, String lastActivityLabel,
                String externalUrl, String rawSource, String cardType, String deliveryEventId,
                NumericReconcileOrigin numericReconcileOrigin) {
            this(platform, externalThreadKey, externalJobKey, companyName, jobName, salaryText, hrName,
                    hrTitle, commStatus, commStatusLabel, unreadCount, lastMessagePreview, lastMessageFromHr,
                    lastActivityAt, lastActivityLabel, externalUrl, rawSource, cardType, deliveryEventId,
                    numericReconcileOrigin, null, null, null);
        }

        public FetchedCommItem(String platform, String externalThreadKey, String externalJobKey,
                String companyName, String jobName, String salaryText, String hrName, String hrTitle,
                String commStatus, String commStatusLabel, int unreadCount, String lastMessagePreview,
                boolean lastMessageFromHr, LocalDateTime lastActivityAt, String lastActivityLabel,
                String externalUrl, String rawSource, String cardType, String deliveryEventId) {
            this(platform, externalThreadKey, externalJobKey, companyName, jobName, salaryText, hrName,
                    hrTitle, commStatus, commStatusLabel, unreadCount, lastMessagePreview, lastMessageFromHr,
                    lastActivityAt, lastActivityLabel, externalUrl, rawSource, cardType, deliveryEventId, null, null, null, null);
        }

        public FetchedCommItem(String platform, String externalThreadKey, String externalJobKey,
                String companyName, String jobName, String salaryText, String hrName, String hrTitle,
                String commStatus, String commStatusLabel, int unreadCount, String lastMessagePreview,
                boolean lastMessageFromHr, LocalDateTime lastActivityAt, String lastActivityLabel,
                String externalUrl, String rawSource, String cardType) {
            this(platform, externalThreadKey, externalJobKey, companyName, jobName, salaryText, hrName,
                    hrTitle, commStatus, commStatusLabel, unreadCount, lastMessagePreview, lastMessageFromHr,
                    lastActivityAt, lastActivityLabel, externalUrl, rawSource, cardType, null, null, null, null, null);
        }

        public FetchedCommItem withNumericReconcileOrigin(NumericReconcileOrigin origin) {
            return new FetchedCommItem(platform, externalThreadKey, externalJobKey, companyName, jobName,
                    salaryText, hrName, hrTitle, commStatus, commStatusLabel, unreadCount, lastMessagePreview,
                    lastMessageFromHr, lastActivityAt, lastActivityLabel, externalUrl, rawSource, cardType,
                    deliveryEventId, origin, interviewEvidence, interviewEventKey, interviewEventAt, hasImChat);
        }

        public FetchedCommItem withInterviewEvidence(String evidence) {
            return new FetchedCommItem(platform, externalThreadKey, externalJobKey, companyName, jobName,
                    salaryText, hrName, hrTitle, commStatus, commStatusLabel, unreadCount, lastMessagePreview,
                    lastMessageFromHr, lastActivityAt, lastActivityLabel, externalUrl, rawSource, cardType,
                    deliveryEventId, numericReconcileOrigin, evidence, interviewEventKey, interviewEventAt, hasImChat);
        }

        public FetchedCommItem withInterviewSignal(String evidence, String eventKey, LocalDateTime eventAt) {
            return new FetchedCommItem(platform, externalThreadKey, externalJobKey, companyName, jobName,
                    salaryText, hrName, hrTitle, commStatus, commStatusLabel, unreadCount, lastMessagePreview,
                    lastMessageFromHr, lastActivityAt, lastActivityLabel, externalUrl, rawSource, cardType,
                    deliveryEventId, numericReconcileOrigin, evidence, eventKey, eventAt, hasImChat);
        }

        public FetchedCommItem(
                String platform,
                String externalThreadKey,
                String externalJobKey,
                String companyName,
                String jobName,
                String salaryText,
                String hrName,
                String hrTitle,
                String commStatus,
                String commStatusLabel,
                int unreadCount,
                String lastMessagePreview,
                boolean lastMessageFromHr,
                LocalDateTime lastActivityAt,
                String lastActivityLabel,
                String externalUrl,
                String rawSource
        ) {
            this(platform, externalThreadKey, externalJobKey, companyName, jobName, salaryText,
                    hrName, hrTitle, commStatus, commStatusLabel, unreadCount, lastMessagePreview,
                    lastMessageFromHr, lastActivityAt, lastActivityLabel, externalUrl, rawSource, "NONE");
        }
    }

    /**
     * 单平台拉取批次结果。
     */
    record FetchedCommBatch(
            String platform,
            String status,
            String message,
            int unreadTotal,
            List<FetchedCommItem> items,
            boolean authoritativeInterviewSet
    ) {
        public FetchedCommBatch(
                String platform,
                String status,
                String message,
                int unreadTotal,
                List<FetchedCommItem> items
        ) {
            this(platform, status, message, unreadTotal, items, false);
        }

        public static FetchedCommBatch skippedNotLoggedIn(String platform, String message) {
            return new FetchedCommBatch(platform, STATUS_NOT_LOGGED_IN, message, 0, List.of(), false);
        }

        public static FetchedCommBatch riskPaused(String platform, String message) {
            return new FetchedCommBatch(platform, STATUS_RISK_PAUSED, message, 0, List.of(), false);
        }

        public static FetchedCommBatch browserBusy(String platform, String message) {
            return new FetchedCommBatch(platform, STATUS_BROWSER_BUSY, message, 0, List.of(), false);
        }

        public static FetchedCommBatch error(String platform, String message) {
            return new FetchedCommBatch(platform, STATUS_ERROR, message, 0, List.of(), false);
        }
    }

    boolean isPlatformLoggedIn(String platform);

    boolean hasPlatformSavedSession(String platform);

    /**
     * 检查平台在本地是否存有可恢复的持久化会话凭证（不因平台正处于懒初始化阶段而被短路为 false）。
     */
    default boolean hasPlatformPersistedSession(String platform) {
        return hasPlatformSavedSession(platform);
    }

    default boolean isPlatformHot(String platform) {
        return false;
    }

    FetchedCommBatch fetchPlatformComm(String platform);

    default FetchedCommBatch fetchPlatformCommHot(String platform) {
        return FetchedCommBatch.skippedNotLoggedIn(platform, "平台会话未在线，已跳过");
    }

    default FetchedJobDetail fetchSingleJobDetail(String platform, String jobUrl, String externalJobKey) {
        return FetchedJobDetail.error("当前环境暂不支持按需拉取原岗详情");
    }

    /**
     * 严格后台不抢焦点的单岗只读补拉：仅在已热态在线且成功创建后台标签页后执行 {@code beforeNavigateBudgetGate}
     * 并导航，避免后台页不可用时抢焦点或空扣详情配额。
     */
    default FetchedJobDetail fetchSingleJobDetailHot(
            String platform,
            String jobUrl,
            String externalJobKey,
            java.util.function.BooleanSupplier beforeNavigateBudgetGate
    ) {
        if (beforeNavigateBudgetGate != null && !beforeNavigateBudgetGate.getAsBoolean()) {
            return FetchedJobDetail.quotaExhausted("今日详情与收藏保底配额已用完，已自动跳过补拉");
        }
        return fetchSingleJobDetail(platform, jobUrl, externalJobKey);
    }
}
