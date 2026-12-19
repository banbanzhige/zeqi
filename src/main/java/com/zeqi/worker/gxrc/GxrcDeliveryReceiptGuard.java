package com.zeqi.worker.gxrc;

import com.zeqi.application.gxrc.GxrcJobKey;
import org.json.JSONObject;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 广西人才网（gxrc）单岗投递离线守卫与回执校验器（M4.3–M4.6 / 调研 3.4.1–3.4.3）。
 * <p>
 * 重要安全边界（M4.3）：
 * - 产品内投递仍严格保持关闭（DELIVERY_EXTERNAL_LINK_ONLY、supportsSingleDeliver=false、supportsAutoDeliver=false）；
 * - 本类纯离线、零网络、零浏览器调用，仅承载未来验收所需的双编码契约校验、严格布尔 IsOK 回执判别、
 *   提交前后差异交叉核验，以及按「账号指纹 + 规范岗位键」原子单飞锁（防双击/并发/重启重发）。
 */
public final class GxrcDeliveryReceiptGuard {

    public static final String DELIVER_HOST = GxrcReadPage.HOST_WWW;
    public static final String DELIVER_PATH = "/home/jobDeliver";
    public static final String RESULT_PATH = "/home/JobDeliveryResult";
    public static final String CONTENT_TYPE_FORM_URLENCODED = "application/x-www-form-urlencoded";
    public static final String CONTENT_TYPE_MULTIPART = "multipart/form-data";

    public enum SubmitBranch {
        RESUME_SELECTION_FORM_URLENCODED,
        DEFAULT_RESUME_MULTIPART
    }

    public enum ReceiptVerdict {
        CONFIRMED_NEW_DELIVERY,
        ALREADY_DELIVERED_HISTORY,
        DEFINITE_FAILURE,
        UNKNOWN_PENDING_VERIFY
    }

    public enum StrictBool {
        TRUE,
        FALSE,
        UNKNOWN
    }

    /** 投递前置核验快照（M4.4） */
    public record PreSubmitSnapshot(
            String accountFingerprint,
            String positionGuid,
            String enterpriseGuid,
            boolean pageOnAllowedHost,
            boolean jobVerifiedActive,
            boolean isAuthenticated,
            boolean hasDeliveredBefore,
            boolean isUseDefaultResume,
            String defaultResumeId,
            String selectedResumeId,
            String selectedResumeGuid,
            boolean resumeComplete,
            boolean hasCaptchaOrRisk,
            String viewerErrorMessage,
            Set<String> baselineDeliveryIds
    ) {}

    public record PreSubmitDecision(boolean allowed, String reasonCode, String message) {}

    /**
     * M4.4 提交前严格核验：任何任一条件不满足即停止，绝不强行提交或修改用户默认偏好。
     */
    public static PreSubmitDecision validatePreSubmit(PreSubmitSnapshot snap, SubmitBranch branch) {
        if (snap == null || branch == null) {
            return new PreSubmitDecision(false, "INVALID_INPUT", "缺少提交前核验上下文");
        }
        if (isBlank(snap.accountFingerprint())) {
            return new PreSubmitDecision(false, "ACCOUNT_UNCONFIRMED", "账号身份未确认，已停止");
        }
        String guidHex = GxrcJobKey.extractGuidHex(snap.positionGuid());
        if (guidHex == null) {
            return new PreSubmitDecision(false, "INVALID_GUID", "岗位 GUID 不合法，禁止提交");
        }
        if (!snap.pageOnAllowedHost()) {
            return new PreSubmitDecision(false, "WRONG_HOST", "当前页面不在 www.gxrc.com 同源主机");
        }
        if (!snap.isAuthenticated()) {
            return new PreSubmitDecision(false, "NOT_AUTHENTICATED", "当前未登录，已停止");
        }
        if (snap.hasCaptchaOrRisk()) {
            return new PreSubmitDecision(false, "RISK_OR_CAPTCHA", "检测到安全验证或风控状态，已停止");
        }
        if (!isBlank(snap.viewerErrorMessage())) {
            return new PreSubmitDecision(false, "VIEWER_ERROR", "岗位状态接口返回错误，已停止");
        }
        if (!snap.jobVerifiedActive()) {
            return new PreSubmitDecision(false, "JOB_NOT_ACTIVE", "原岗位未确认为在招（可能已下线或状态未知），禁止重放提交");
        }
        if (snap.hasDeliveredBefore()) {
            return new PreSubmitDecision(false, "ALREADY_DELIVERED", "原岗位已显示历史投递记录，禁止重复提交");
        }
        if (!snap.resumeComplete()) {
            return new PreSubmitDecision(false, "RESUME_INCOMPLETE", "所选在线简历不完整，已停止");
        }
        if (!isPositiveNumeric(snap.selectedResumeId())) {
            return new PreSubmitDecision(false, "MISSING_RESUME", "未匹配到有效的已选在线简历，交回官网选择");
        }
        if (branch == SubmitBranch.DEFAULT_RESUME_MULTIPART) {
            if (!snap.isUseDefaultResume()) {
                return new PreSubmitDecision(false, "DEFAULT_RESUME_NOT_ENABLED", "官网未开启默认直投偏好，严禁代改偏好或改走默认直投分支");
            }
            if (!isPositiveNumeric(snap.defaultResumeId())
                    || !snap.defaultResumeId().trim().equals(snap.selectedResumeId().trim())) {
                return new PreSubmitDecision(false, "DEFAULT_RESUME_MISMATCH", "默认简历 ID 与所选简历不一致，已停止");
            }
        }
        return new PreSubmitDecision(true, "OK", "提交前只读核验通过");
    }

    /** 提交请求报文描述符（用于校验两种编码分支严禁混用） */
    public record SubmitRequestSpec(
            String method,
            String url,
            String contentType,
            Map<String, String> headers,
            Map<String, String> formFields,
            boolean userCheckedUseDefaultResume
    ) {}

    public record RequestValidationResult(boolean valid, String reason) {}

    /**
     * M4.2 / M4.4 / M4.5 双分支请求校验：
     * - 选简历分支必须为 POST /home/jobDeliver + application/x-www-form-urlencoded + X-Requested-With 请求头与表单字段，
     *   字段名必须为实测拼写 PostionGuid（32 位无连字符）、resumeDeliveryType、ResumeID；
     *   未勾选「以后使用默认简历」时严禁发送 isUseDefaultResume 字段；
     * - 默认直投分支必须为 multipart/form-data，同样校验 PostionGuid / resumeDeliveryType / ResumeID。
     */
    public static RequestValidationResult validateSubmitRequest(
            SubmitRequestSpec req,
            SubmitBranch branch,
            String expectedGuid,
            String expectedResumeId
    ) {
        if (req == null || branch == null) {
            return new RequestValidationResult(false, "请求描述为空");
        }
        if (!"POST".equalsIgnoreCase(req.method())) {
            return new RequestValidationResult(false, "提交方法必须为 POST");
        }
        if (!isExactDeliverUrl(req.url())) {
            return new RequestValidationResult(false, "目标主机或路径非 https://www.gxrc.com/home/jobDeliver");
        }
        String ct = req.contentType() != null ? req.contentType().toLowerCase(Locale.ROOT) : "";
        if (branch == SubmitBranch.RESUME_SELECTION_FORM_URLENCODED) {
            if (!ct.startsWith(CONTENT_TYPE_FORM_URLENCODED)) {
                return new RequestValidationResult(false, "选简历分支必须使用 application/x-www-form-urlencoded，不可混用 multipart");
            }
        } else {
            if (!ct.startsWith(CONTENT_TYPE_MULTIPART)) {
                return new RequestValidationResult(false, "默认直投分支必须使用 multipart/form-data，不可混用 urlencoded");
            }
        }
        Map<String, String> fields = req.formFields() != null ? req.formFields() : Map.of();
        String expectedHex = GxrcJobKey.extractGuidHex(expectedGuid);
        String actualGuid = fields.get("PostionGuid");
        if (expectedHex == null || actualGuid == null || !expectedHex.equals(actualGuid.trim().toLowerCase(Locale.ROOT))
                || actualGuid.contains("-")) {
            return new RequestValidationResult(false, "PostionGuid 必须为与原岗一致的 32 位无连字符十六进制");
        }
        if (!isPositiveNumeric(expectedResumeId)
                || !expectedResumeId.trim().equals(Objects.toString(fields.get("ResumeID"), "").trim())) {
            return new RequestValidationResult(false, "ResumeID 与用户确认简历不一致");
        }
        if (!fields.containsKey("resumeDeliveryType") || isBlank(fields.get("resumeDeliveryType"))) {
            return new RequestValidationResult(false, "缺少 resumeDeliveryType 字段");
        }
        if (!req.userCheckedUseDefaultResume() && fields.containsKey("isUseDefaultResume")) {
            return new RequestValidationResult(false, "用户未勾选长期默认简历偏好，禁止发送 isUseDefaultResume 字段");
        }
        if (branch == SubmitBranch.RESUME_SELECTION_FORM_URLENCODED) {
            boolean hasHeaderXhr = false;
            if (req.headers() != null) {
                for (Map.Entry<String, String> h : req.headers().entrySet()) {
                    if ("x-requested-with".equalsIgnoreCase(h.getKey())
                            && "XMLHttpRequest".equalsIgnoreCase(Objects.toString(h.getValue(), "").trim())) {
                        hasHeaderXhr = true;
                        break;
                    }
                }
            }
            if (!hasHeaderXhr || !"XMLHttpRequest".equalsIgnoreCase(Objects.toString(fields.get("X-Requested-With"), "").trim())) {
                return new RequestValidationResult(false, "选简历 XHR 分支缺少 X-Requested-With=XMLHttpRequest 请求头或表单字段");
            }
        }
        return new RequestValidationResult(true, "OK");
    }

    /**
     * 严格布尔解析 IsOK（调研 3.4.1 & 3.4.3）：
     * - 仅原生 JSON boolean true -> TRUE，boolean false -> FALSE；
     * - 字符串 "false" / "true"、数字、空对象、HTTP 非 200、HTTP 200 登录 HTML、子框架销毁导致响应体缺失 -> 一律返回 UNKNOWN（严禁自动重发）。
     */
    public static StrictBool parseStrictIsOkResponse(int httpStatus, String contentType, String rawBody, boolean iframeDestroyedBodyLost) {
        if (iframeDestroyedBodyLost || httpStatus != 200 || isBlank(rawBody)) {
            return StrictBool.UNKNOWN;
        }
        String trimmed = rawBody.trim();
        if (trimmed.startsWith("<") || (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html"))) {
            return StrictBool.UNKNOWN;
        }
        try {
            JSONObject obj = new JSONObject(trimmed);
            if (!obj.has("IsOK") || obj.isNull("IsOK")) {
                return StrictBool.UNKNOWN;
            }
            Object val = obj.get("IsOK");
            if (val instanceof Boolean b) {
                return b ? StrictBool.TRUE : StrictBool.FALSE;
            }
            // 字符串 "false"/"true" 等非原生布尔绝不当成成功或失败断言
            return StrictBool.UNKNOWN;
        } catch (Exception e) {
            return StrictBool.UNKNOWN;
        }
    }

    /** 个人中心复查到的单条投递记录证据 */
    public record DeliveryHistoryRecord(
            String deliveryId,
            String positionGuid,
            String enterpriseGuid,
            String resumeId,
            String resumeGuid,
            String deliverDate,
            boolean isActive
    ) {}

    /** 提交后交叉核验上下文（M4.5 / 调研 3.4.2） */
    public record PostSubmitEvidence(
            int httpStatus,
            String responseContentType,
            String responseBody,
            boolean iframeDestroyedBodyLost,
            boolean rateLimitedOrChallenge,
            String resultPageUrl,
            boolean resultPageShowsSuccessCopy,
            boolean hasDeliveredBefore,
            boolean hasDeliveredAfter,
            String expectedAccountFingerprint,
            String observedAfterAccountFingerprint,
            String expectedPositionGuid,
            String expectedEnterpriseGuid,
            String expectedResumeId,
            String expectedResumeGuid,
            LocalDate operationDate,
            Set<String> baselineDeliveryIds,
            List<DeliveryHistoryRecord> afterDeliveryRecords
    ) {}

    public record ReceiptEvaluation(
            ReceiptVerdict verdict,
            boolean allowIncrementCount,
            boolean allowAutoRetry,
            String matchedNewDeliveryId,
            String reason
    ) {}

    /**
     * M4.5 综合回执与前后差异交叉核验：
     * - 任何超时/缺正文/限流/账号切换/结果冲突均禁止自动重发（allowAutoRetry 永远为 false）；
     * - 仅当同账号下出现 1 条未在 baselineDeliveryIds 中的新 deliveryID，且 positionGuid/enterpriseGuid/resumeId/resumeGuid 与操作日匹配，
     *   结合 HasDelivered 前后差异或同岗结果页校验通过时，才判定为 CONFIRMED_NEW_DELIVERY 并允许新增 1 次投递计数；
     * - 明确容忍新记录 isActive=false（绝不判失败或下线），严防同日历史旧记录冒充本次新增。
     */
    public static ReceiptEvaluation evaluateReceipt(PostSubmitEvidence ev) {
        if (ev == null) {
            return new ReceiptEvaluation(ReceiptVerdict.UNKNOWN_PENDING_VERIFY, false, false, null, "缺少回执核验证据");
        }
        if (ev.hasDeliveredBefore()) {
            return new ReceiptEvaluation(ReceiptVerdict.ALREADY_DELIVERED_HISTORY, false, false, null, "提交前已存在历史投递记录");
        }
        if (!isBlank(ev.expectedAccountFingerprint()) && !isBlank(ev.observedAfterAccountFingerprint())
                && !ev.expectedAccountFingerprint().trim().equalsIgnoreCase(ev.observedAfterAccountFingerprint().trim())) {
            return new ReceiptEvaluation(ReceiptVerdict.UNKNOWN_PENDING_VERIFY, false, false, null, "提交后账号指纹不一致，保留待核验且禁止重发");
        }
        if (ev.rateLimitedOrChallenge() || ev.httpStatus() == 429 || ev.httpStatus() == 403) {
            return new ReceiptEvaluation(ReceiptVerdict.UNKNOWN_PENDING_VERIFY, false, false, null, "遇到限流或安全校验，保留待核验且禁止自动重试");
        }

        String expectedGuidHex = GxrcJobKey.extractGuidHex(ev.expectedPositionGuid());
        String expectedEntHex = GxrcJobKey.extractGuidHex(ev.expectedEnterpriseGuid());
        String expectedResGuidHex = GxrcJobKey.extractGuidHex(ev.expectedResumeGuid());
        Set<String> baselineIds = ev.baselineDeliveryIds() != null ? ev.baselineDeliveryIds() : Set.of();

        // 1. 检查个人中心新增记录（isActive=false 完全容忍，且必须排除 baselineDeliveryIds 中的同日历史记录）
        List<DeliveryHistoryRecord> matchedNew = new ArrayList<>();
        if (ev.afterDeliveryRecords() != null && expectedGuidHex != null) {
            for (DeliveryHistoryRecord rec : ev.afterDeliveryRecords()) {
                if (rec == null || !isPositiveNumeric(rec.deliveryId())) continue;
                if (baselineIds.contains(rec.deliveryId().trim())) continue;
                String recGuid = GxrcJobKey.extractGuidHex(rec.positionGuid());
                if (!expectedGuidHex.equals(recGuid)) continue;
                if (expectedEntHex != null) {
                    String recEnt = GxrcJobKey.extractGuidHex(rec.enterpriseGuid());
                    if (recEnt != null && !expectedEntHex.equals(recEnt)) continue;
                }
                if (isPositiveNumeric(ev.expectedResumeId()) && isPositiveNumeric(rec.resumeId())
                        && !ev.expectedResumeId().trim().equals(rec.resumeId().trim())) {
                    continue;
                }
                if (expectedResGuidHex != null) {
                    String recResGuid = GxrcJobKey.extractGuidHex(rec.resumeGuid());
                    if (recResGuid != null && !expectedResGuidHex.equals(recResGuid)) continue;
                }
                if (ev.operationDate() != null && !isBlank(rec.deliverDate())) {
                    String d = rec.deliverDate().trim();
                    if (d.length() >= 10 && !d.startsWith(ev.operationDate().toString())) {
                        continue;
                    }
                }
                matchedNew.add(rec);
            }
        }

        StrictBool strictIsOk = parseStrictIsOkResponse(
                ev.httpStatus(), ev.responseContentType(), ev.responseBody(), ev.iframeDestroyedBodyLost());

        boolean resultPageMatched = isMatchingResultPageUrl(ev.resultPageUrl(), expectedGuidHex) && ev.resultPageShowsSuccessCopy();
        boolean viewerFlippedToDelivered = !ev.hasDeliveredBefore() && ev.hasDeliveredAfter();

        // 若个人中心复查到唯一匹配的新 deliveryID（且结合 HasDelivered 前后翻转或结果页/IsOK 佐证），即便子框架销毁丢正文或 isActive=false 也确认成功
        if (matchedNew.size() == 1 && (viewerFlippedToDelivered || resultPageMatched || strictIsOk == StrictBool.TRUE)) {
            return new ReceiptEvaluation(
                    ReceiptVerdict.CONFIRMED_NEW_DELIVERY,
                    true,
                    false,
                    matchedNew.get(0).deliveryId().trim(),
                    "已通过新增 deliveryID 及前后差异交叉确认本次投递成功"
            );
        }

        // 若没有新增记录但明确收到原生布尔 IsOK=false 且 viewer 仍未投递 -> 明确失败
        if (strictIsOk == StrictBool.FALSE && matchedNew.isEmpty() && !ev.hasDeliveredAfter()) {
            return new ReceiptEvaluation(ReceiptVerdict.DEFINITE_FAILURE, false, false, null, "服务端明确返回 IsOK=false 且无新增投递记录");
        }

        // 孤立的 HTTP 200、结果页跳转、IsOK:"false" 或孤立的 HasDelivered=true 均不能直接计作新投
        return new ReceiptEvaluation(
                ReceiptVerdict.UNKNOWN_PENDING_VERIFY,
                false,
                false,
                null,
                "未取得可交叉确认的新增 deliveryID，保留待核验状态且严禁自动重发"
        );
    }

    public static boolean isMatchingResultPageUrl(String rawUrl, String expectedGuidHex) {
        if (isBlank(rawUrl) || expectedGuidHex == null) return false;
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) return false;
            if (!DELIVER_HOST.equalsIgnoreCase(uri.getHost())) return false;
            if (uri.getPath() == null || !RESULT_PATH.equalsIgnoreCase(uri.getPath())) return false;
            String query = uri.getRawQuery();
            if (isBlank(query)) return false;
            for (String pair : query.split("&")) {
                String[] kv = pair.split("=", 2);
                if (kv.length == 2 && "positionId".equalsIgnoreCase(kv[0])) {
                    return expectedGuidHex.equals(GxrcJobKey.extractGuidHex(kv[1]));
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isExactDeliverUrl(String rawUrl) {
        if (isBlank(rawUrl)) return false;
        try {
            URI uri = URI.create(rawUrl.trim());
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getUserInfo() == null
                    && DELIVER_HOST.equalsIgnoreCase(uri.getHost())
                    && uri.getPath() != null
                    && DELIVER_PATH.equalsIgnoreCase(uri.getPath());
        } catch (Exception e) {
            return false;
        }
    }

    // ==================== M4.5/M4.6 原子单飞与持久化防重状态机（每确认至多 1 次） ====================

    public enum GuardState {
        PENDING_VERIFY,
        CONFIRMED_SUCCESS,
        DEFINITE_FAILURE
    }

    public record GuardRecord(
            String lockKey,
            String confirmationToken,
            GuardState state,
            Instant updatedAt
    ) {}

    /**
     * 按「账号指纹 + 规范岗位键」维护单次确认原子防重表，可由调用方持久化恢复以抵御双击、并发与重启重发。
     */
    public static final class SingleFlightRegistry {
        private final ConcurrentHashMap<String, GuardRecord> records = new ConcurrentHashMap<>();

        public static String keyOf(String accountFingerprint, String jobKeyOrGuid) {
            String fp = isBlank(accountFingerprint) ? "" : accountFingerprint.trim().toLowerCase(Locale.ROOT);
            String normKey = GxrcJobKey.normalize(jobKeyOrGuid);
            if (fp.isEmpty() || normKey == null) return null;
            return fp + "|" + normKey;
        }

        /**
         * 发送前原子占位：同一 (account, jobKey) 只要已有 PENDING_VERIFY 或 CONFIRMED_SUCCESS 记录，
         * 或同 confirmationToken 已使用，即拒绝二次发送，保证每次确认至多触发 1 次提交。
         */
        public boolean tryAcquireBeforeSubmit(String accountFingerprint, String jobKeyOrGuid, String confirmationToken) {
            String key = keyOf(accountFingerprint, jobKeyOrGuid);
            if (key == null || isBlank(confirmationToken)) return false;
            String token = confirmationToken.trim();
            final boolean[] acquired = {false};
            records.compute(key, (k, existing) -> {
                if (existing != null) {
                    if (existing.state() == GuardState.PENDING_VERIFY || existing.state() == GuardState.CONFIRMED_SUCCESS) {
                        return existing;
                    }
                    if (existing.confirmationToken().equals(token)) {
                        return existing;
                    }
                }
                acquired[0] = true;
                return new GuardRecord(k, token, GuardState.PENDING_VERIFY, Instant.now());
            });
            return acquired[0];
        }

        public void recordOutcome(String accountFingerprint, String jobKeyOrGuid, ReceiptVerdict verdict) {
            String key = keyOf(accountFingerprint, jobKeyOrGuid);
            if (key == null || verdict == null) return;
            records.computeIfPresent(key, (k, existing) -> {
                GuardState next = switch (verdict) {
                    case CONFIRMED_NEW_DELIVERY, ALREADY_DELIVERED_HISTORY -> GuardState.CONFIRMED_SUCCESS;
                    case DEFINITE_FAILURE -> GuardState.DEFINITE_FAILURE;
                    case UNKNOWN_PENDING_VERIFY -> GuardState.PENDING_VERIFY;
                };
                return new GuardRecord(k, existing.confirmationToken(), next, Instant.now());
            });
        }

        public GuardRecord getRecord(String accountFingerprint, String jobKeyOrGuid) {
            String key = keyOf(accountFingerprint, jobKeyOrGuid);
            return key != null ? records.get(key) : null;
        }

        public Map<String, GuardRecord> snapshot() {
            return Collections.unmodifiableMap(new LinkedHashMap<>(records));
        }

        /** 模拟重启恢复持久化状态：重启后处于 PENDING_VERIFY / CONFIRMED_SUCCESS 的岗位禁止重发。 */
        public static SingleFlightRegistry restoreFromSnapshot(Map<String, GuardRecord> persisted) {
            SingleFlightRegistry reg = new SingleFlightRegistry();
            if (persisted != null) {
                reg.records.putAll(persisted);
            }
            return reg;
        }
    }

    private static boolean isPositiveNumeric(String s) {
        if (isBlank(s)) return false;
        String t = s.trim();
        return t.matches("\\d+") && !t.matches("0+");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
