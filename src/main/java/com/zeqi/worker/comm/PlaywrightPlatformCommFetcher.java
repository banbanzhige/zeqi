package com.zeqi.worker.comm;

import com.zeqi.application.scoring.platform.LiepinJobKey;
import com.zeqi.application.scoring.platform.ZhilianJobKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.diagnostics.DiagnosticLogSanitizer;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformCommFetcher;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import com.zeqi.worker.job51.Job51ApplicationPages;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.wpin.WpinCollector;
import com.zeqi.worker.wpin.WpinReadPage;
import com.zeqi.application.service.PlatformRiskCooldown;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * T-16：基于共享 Playwright 登录上下文的四平台纯只读沟通与投递进展拉取器。
 * <p>
 * 绝对安全边界：
 * 1. 仅打开短生命周期临时标签页，监听列表/反馈接口或只读列表 DOM，用毕立即关闭；
 * 2. 严禁点击任何具体聊天会话项、严禁发送消息，保证绝不误消手机 App 的未读红点；
 * 3. 命中登录重定向或安全验证页立即优雅退回，不干扰其他平台。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlaywrightPlatformCommFetcher implements PlatformCommFetcher {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern ZHILIAN_FULL_NUMBER = Pattern.compile("CC(?:[0-9]{9}|L[0-9]{10})J([0-9]{11})");
    private static final Pattern JOB51_ID_HTML = Pattern.compile("/(\\d+)\\.html");
    private static final Pattern JOB51_ID_PARAM = Pattern.compile("[?&]jobId=(\\d+)");
    private static final Pattern LIEPIN_JOB_ID = Pattern.compile("/job/(\\d+)\\.shtml");
    private static final String WPIN_ORIGIN = "https://www.wpinjobs.com";
    private static final String WPIN_APPLY_PATH = "/personal/jobs_apply.htm";
    private static final String WPIN_INTERVIEW_PATH = "/personal/jobs_interview.htm";
    private static final String WPIN_ATTENTION_PATH = "/personal/attention_me.htm";
    private static final Pattern WPIN_DETAIL_PATH = Pattern.compile("^/jobs/jobs-show-(\\d+)-\\.htm/?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern WPIN_JOB_LINK_PATTERN = Pattern.compile(
            "(?is)<a[^>]*href=[\"'](?:https?://www\\.wpinjobs\\.com)?(/jobs/jobs-show-(\\d+)-\\.htm)[\"'][^>]*>(.*?)</a>"
    );
    private static final Pattern WPIN_COMPANY_LINK_PATTERN = Pattern.compile(
            "(?is)<a[^>]*href=[\"'][^\"']*company-show-\\d+-\\.htm[\"'][^>]*>(.*?)</a>"
    );
    private static final Pattern BOSS_DETAIL_PATH = Pattern.compile("^/job_detail/([A-Za-z0-9_-]+)\\.html/?$");
    private static final Pattern CARD_EXCHANGE_CONTACT_PATTERN = Pattern.compile(
            "交换微信|交换电话|请求交换|换微信|联系方式|加您微信|加个微信|发个微信|微信联系"
    );
    private static final Pattern CARD_RESUME_REQUEST_PATTERN = Pattern.compile(
            "想要一份您的简历|请求发送简历|求一份简历|发送附件简历|发一份简历|发份简历|求简历|投递附件简历"
    );
    private static final Pattern ZHILIAN_DETAIL_PATH = Pattern.compile("^/jobdetail/([A-Za-z0-9_-]+)\\.html?/?$");
    private static final Pattern ZHILIAN_LEGACY_DETAIL_PATH = Pattern.compile("^/([A-Za-z0-9_-]+)\\.html?/?$");
    private static final DateTimeFormatter FLEX_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FLEX_DT_MIN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private BrowserDiagnosticsService diagnosticsService;

    @Autowired(required = false)
    private com.zeqi.application.gxrc.service.GxrcService gxrcService;

    /**
     * E01 严格守护开关（默认绝对关闭 false）：
     * 在维护者完成自然未读对照验收 E01 前，所有自动/定时/进页/后台同步路径严禁请求
     * latestsessions 或 dialogueposition，确保手机端未读数零干扰（0 次直聊请求）。
     */
    private volatile boolean gxrcChatSummaryVerifiedE01 = false;

    public void setGxrcServiceForTesting(com.zeqi.application.gxrc.service.GxrcService gxrcService) {
        this.gxrcService = gxrcService;
    }

    public boolean isGxrcChatSummaryVerifiedE01() {
        return gxrcChatSummaryVerifiedE01;
    }

    void setGxrcChatSummaryVerifiedE01ForTesting(boolean enabled) {
        this.gxrcChatSummaryVerifiedE01 = enabled;
    }

    @Override
    public boolean isPlatformLoggedIn(String platform) {
        if (playwrightManager == null) return false;
        return playwrightManager.isLoggedIn(toManagerPlatformKey(platform));
    }

    @Override
    public boolean hasPlatformSavedSession(String platform) {
        if (playwrightManager == null) return false;
        return playwrightManager.hasSavedSession(toManagerPlatformKey(platform));
    }

    @Override
    public boolean hasPlatformPersistedSession(String platform) {
        if (playwrightManager == null) return false;
        return playwrightManager.hasPersistedSessionCookie(toManagerPlatformKey(platform));
    }

    @Override
    public FetchedCommBatch fetchPlatformComm(String rawPlatform) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (playwrightManager == null) {
            return FetchedCommBatch.error(platform, "浏览器管理器未就绪");
        }
        if (!isPlatformLoggedIn(platform) && !hasPlatformSavedSession(platform)) {
            return FetchedCommBatch.skippedNotLoggedIn(platform, "未登录，已跳过");
        }
        return playwrightManager.callWithReadOnlyTab(toManagerPlatformKey(platform), page -> fetchCommInTab(platform, page));
    }

    @Override
    public boolean isPlatformHot(String platform) {
        return playwrightManager != null && playwrightManager.isInitialized() && isPlatformLoggedIn(platform);
    }

    @Override
    public FetchedCommBatch fetchPlatformCommHot(String rawPlatform) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (playwrightManager == null) return FetchedCommBatch.error(platform, "浏览器管理器未就绪");
        if (!isPlatformHot(platform)) {
            return FetchedCommBatch.skippedNotLoggedIn(platform, "平台会话未在线，已跳过");
        }
        if (ScoringModels.PLATFORM_BOSS.equals(platform)) {
            Optional<FetchedCommBatch> zeroTab = playwrightManager.callWithHotPlatformPage(
                    toManagerPlatformKey(platform), this::tryFetchBossCommInPlace);
            if (zeroTab.isPresent()) {
                return zeroTab.get();
            }
        }
        return playwrightManager.callWithHotReadOnlyTab(toManagerPlatformKey(platform), page ->
                ScoringModels.PLATFORM_GXRC.equals(platform) ? fetchGxrcComm(page, true) : fetchCommInTab(platform, page))
                .orElseGet(() -> isPlatformHot(platform)
                        ? FetchedCommBatch.browserBusy(platform, "后台只读页暂不可用，稍后自动重试")
                        : FetchedCommBatch.skippedNotLoggedIn(platform, "平台会话未在线，已跳过"));
    }

    /**
     * Boss 热态零开页只读快路径：当 bossPage 已停留在 www.zhipin.com 正常页面时，
     * 直接复用同源会话发起只读 fetch，无需新建标签页、零跳转、零焦点打断；
     * 若接口未返回有效列表或遇风控/跳登，返回 null 由调用方平滑回退后台临时页流程。
     */
    private FetchedCommBatch tryFetchBossCommInPlace(Page page) {
        try {
            if (page == null || page.isClosed()) return null;
            String url = safeUrl(page);
            // [PIT-12] 主标签页已处于 Boss 403/安全验证页时直接原地短路并写冷却，严禁返回 null 回退新建临时页再次访问（2026-12-26 真机实证）
            if (com.zeqi.worker.boss.BossRiskDetector.isBossRiskUrl(url)) {
                var risk = com.zeqi.worker.boss.BossRiskDetector.inspectPage(page);
                if (platformRiskCooldown != null) {
                    if (risk.accountRestricted()) {
                        platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now(), risk.cooldownUntil(), risk.reason());
                    } else {
                        platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now());
                    }
                }
                String msg = risk.accountRestricted() && risk.reason() != null
                        ? risk.reason()
                        : "Boss直聘需要安全验证，请完成验证后再同步";
                return FetchedCommBatch.riskPaused(ScoringModels.PLATFORM_BOSS, msg);
            }
            if (!isAllowedDetailUrl(ScoringModels.PLATFORM_BOSS, url)
                    || !url.toLowerCase(Locale.ROOT).startsWith("https://www.zhipin.com/")
                    || isBossLoginOrVerify(page)) {
                log.debug("Boss 零开页只读快路径跳过（当前页非 www.zhipin.com 正常态: url={}）",
                        DiagnosticLogSanitizer.stripUrlQuery(url));
                return null;
            }
            Object rawFriend = page.evaluate("""
                async () => {
                  const controller = new AbortController();
                  const deadline = setTimeout(() => controller.abort(), 5000);
                  try {
                    const r = await fetch('/wapi/zprelation/friend/getGeekFriendList.json?page=1', {
                      credentials: 'include', signal: controller.signal
                    });
                    const text = await r.text().catch(() => '');
                    return { ok: r.ok, status: r.status, url: r.url || '', text };
                  } catch (e) { return { ok: false, status: -1, url: '', text: String(e) }; }
                  finally { clearTimeout(deadline); }
                }
                """);
            String friendJson = null;
            if (rawFriend instanceof String s) {
                friendJson = s;
            } else if (rawFriend instanceof Map<?, ?> m) {
                boolean ok = Boolean.TRUE.equals(m.get("ok"));
                int status = parseHttpStatus(m.get("status"));
                Object respUrlObj = m.get("url");
                String respUrl = respUrlObj != null ? String.valueOf(respUrlObj) : "";
                Object textObj = m.get("text");
                String txt = textObj != null ? String.valueOf(textObj) : "";
                FetchedCommBatch riskBatch = inspectBossFetchRiskResponse(ok, status, respUrl, txt);
                if (riskBatch != null) {
                    return riskBatch;
                }
                if (!ok || !txt.stripLeading().startsWith("{")) {
                    log.debug("Boss 零开页快路径接口未返回有效 JSON（status={}, json={}, length={}），回退后台临时页",
                            status, txt.stripLeading().startsWith("{"), txt.length());
                    return null;
                }
                friendJson = txt;
            }
            if (friendJson == null || !friendJson.stripLeading().startsWith("{")) {
                return null;
            }
            List<String> friendListPayloads = new ArrayList<>();
            captureListPayload(friendListPayloads, friendJson, PlaywrightPlatformCommFetcher::bossFriendArray);
            if (friendListPayloads.isEmpty()) {
                Integer apiCode = extractJsonCodeForLog(friendJson);
                log.debug("Boss 零开页快路径未命中好友列表结构（code={}, length={}），回退后台临时页",
                        apiCode, friendJson.length());
                return null;
            }

            Set<String> interviewBossIds = new HashSet<>();
            BossInterviewLabelFetchResult labelResult = fetchBossInterviewLabelsInPage(page, interviewBossIds);
            if (labelResult.riskBatch() != null) {
                return labelResult.riskBatch();
            }
            boolean authoritativeInterviewSet = labelResult.authoritative();

            Map<String, FetchedCommItem> merged = new LinkedHashMap<>();
            for (String payload : friendListPayloads) {
                for (FetchedCommItem item : parseBossFriendListJson(payload, interviewBossIds)) {
                    mergeItem(merged, item);
                }
            }
            if (merged.isEmpty() && !confirmedEmpty(friendListPayloads, PlaywrightPlatformCommFetcher::bossFriendArray)) {
                return null;
            }
            int unreadTotal = merged.values().stream().mapToInt(FetchedCommItem::unreadCount).sum();
            log.debug("Boss 零开页只读快路径命中，共读取 {} 条动态（未读 {}，官方有面试集合已核验={}），零新建标签页、零焦点打断",
                    merged.size(), unreadTotal, authoritativeInterviewSet);
            return new FetchedCommBatch(ScoringModels.PLATFORM_BOSS, STATUS_SUCCESS,
                    "Boss直聘静默同步成功", unreadTotal, new ArrayList<>(merged.values()), authoritativeInterviewSet);
        } catch (Exception e) {
            log.debug("Boss 零开页只读快路径未命中，回退后台临时页: {}", e.getMessage());
            return null;
        }
    }

    private record BossInterviewLabelFetchResult(FetchedCommBatch riskBatch, boolean authoritative) {}

    /**
     * 在当前 Boss 页面内同源拉取「有面试」标签集合（热态零开页与普通临时后台页共用同一实现）：
     * - 保留最终响应 URL 与 HTTP 状态码，命中风控 URL、同源 HTTP 403 或受限文案立刻短路并记录冷却；
     * - 仅正常业务 JSON 才解析官方有面试集合。
     */
    private BossInterviewLabelFetchResult fetchBossInterviewLabelsInPage(Page page, Set<String> interviewBossIds) {
        try {
            Object labelRaw = page.evaluate("""
                async () => {
                  const controller = new AbortController();
                  const deadline = setTimeout(() => controller.abort(), 5000);
                  try {
                    for (const path of [
                      '/wapi/zprelation/friend/geekFilterByLabel?labelId=4',
                      '/wapi/zprelation/friend/geekFilterByLabel.json?labelId=4'
                    ]) {
                      const r = await fetch(path, { credentials: 'include', signal: controller.signal });
                      const text = await r.text().catch(() => '');
                      const respUrl = r.url || '';
                      const trimmed = text.trimStart();
                      const lowerUrl = respUrl.toLowerCase();
                      const looksRiskUrl = lowerUrl.includes('/web/passport/zp/403')
                        || lowerUrl.includes('/web/passport/zp/verify')
                        || lowerUrl.includes('/web/passport/zp/security')
                        || lowerUrl.includes('/web/user/safe/verify-slider')
                        || lowerUrl.includes('security-check')
                        || lowerUrl.includes('sec.zhipin.com');
                      if (looksRiskUrl || r.status === 403) {
                        return { ok: r.ok, status: r.status, url: respUrl, text };
                      }
                      if (r.ok && trimmed.startsWith('{')) {
                        return { ok: true, status: r.status, url: respUrl, text };
                      }
                      if (!trimmed.startsWith('{') && (text.includes('您的账户存在异常行为') || text.includes('已暂时被限制访问'))) {
                        return { ok: r.ok, status: r.status, url: respUrl, text };
                      }
                    }
                    return { ok: false, status: 0, url: '', text: '' };
                  } catch (e) { return { ok: false, status: -1, url: '', text: String(e) }; }
                  finally { clearTimeout(deadline); }
                }
                """);
            String labelJson = null;
            if (labelRaw instanceof String s) {
                labelJson = s;
            } else if (labelRaw instanceof Map<?, ?> m) {
                boolean ok = Boolean.TRUE.equals(m.get("ok"));
                int status = parseHttpStatus(m.get("status"));
                Object respUrlObj = m.get("url");
                String respUrl = respUrlObj != null ? String.valueOf(respUrlObj) : "";
                Object textObj = m.get("text");
                String txt = textObj != null ? String.valueOf(textObj) : "";
                FetchedCommBatch labelRisk = inspectBossFetchRiskResponse(ok, status, respUrl, txt);
                if (labelRisk != null) {
                    return new BossInterviewLabelFetchResult(labelRisk, false);
                }
                if (ok && txt.stripLeading().startsWith("{")) {
                    labelJson = txt;
                }
            }
            if (labelJson != null && labelJson.stripLeading().startsWith("{")) {
                return new BossInterviewLabelFetchResult(null, collectBossInterviewIds(labelJson, interviewBossIds));
            }
        } catch (Exception ignored) {
        }
        return new BossInterviewLabelFetchResult(null, false);
    }

    /**
     * 校验 Boss 同源 fetch 响应是否命中风控/403：
     * 1. 最终响应 URL 为 Boss 风控/403 URL -> 立刻短路并记录动态冷却；
     * 2. 同源 HTTP 状态码为 403（即使未跳转 403 HTML 页或正文仅含 "Forbidden"）-> 立刻短路并写冷却；
     * 3. 响应为正常成功业务 JSON（ok && code == 0）-> 绝不扫描好友聊天预览等用户可编辑文本；
     * 4. 响应为非 0 错误 JSON -> 仅检查顶层错误字段；
     * 5. 响应为非 JSON（如 403 HTML 错误页）-> 兜底检查受限文案并解析恢复时间。
     */
    private FetchedCommBatch inspectBossFetchRiskResponse(boolean ok, int status, String respUrl, String txt) {
        String safeUrl = respUrl != null ? respUrl : "";
        String safeTxt = txt != null ? txt : "";
        if (com.zeqi.worker.boss.BossRiskDetector.isBossRiskUrl(safeUrl)) {
            boolean restricted = com.zeqi.worker.boss.BossRiskDetector.isBossAccountRestrictedUrl(safeUrl)
                    || com.zeqi.worker.boss.BossRiskDetector.isBossAccountRestrictedText(safeTxt);
            if (restricted) {
                return recordBossAccountRestrictedPause(safeTxt);
            }
            if (platformRiskCooldown != null) {
                platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now());
            }
            return FetchedCommBatch.riskPaused(ScoringModels.PLATFORM_BOSS, "Boss直聘需要安全验证，请完成验证后再同步");
        }
        if (status == 403) {
            return recordBossAccountRestrictedPause(safeTxt);
        }
        String trimmed = safeTxt.stripLeading();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode root = MAPPER.readTree(trimmed);
                if (root != null && root.isObject()) {
                    boolean hasCode = root.has("code") && root.get("code").isInt();
                    int code = hasCode ? root.get("code").asInt() : Integer.MIN_VALUE;
                    if (ok && hasCode && code == 0) {
                        return null;
                    }
                    String topLevelError = extractTopLevelJsonErrorText(root);
                    if (com.zeqi.worker.boss.BossRiskDetector.isBossAccountRestrictedText(topLevelError)) {
                        return recordBossAccountRestrictedPause(topLevelError);
                    }
                    return null;
                }
            } catch (Exception ignored) {
                // 非合法 JSON，走下方非 JSON 兜底判断
            }
        }
        if (com.zeqi.worker.boss.BossRiskDetector.isBossAccountRestrictedText(safeTxt)) {
            return recordBossAccountRestrictedPause(safeTxt);
        }
        return null;
    }

    private FetchedCommBatch recordBossAccountRestrictedPause(String textForRecoveryTime) {
        Instant until = com.zeqi.worker.boss.BossRiskDetector
                .extractAccountRestrictedRecoveryTime(textForRecoveryTime, Instant.now()).orElse(null);
        String reason = com.zeqi.worker.boss.BossRiskDetector
                .buildAccountRestrictedPauseReason(until, java.time.ZoneId.systemDefault());
        if (platformRiskCooldown != null) {
            platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now(), until, reason);
        }
        return FetchedCommBatch.riskPaused(ScoringModels.PLATFORM_BOSS, reason);
    }

    private static String extractTopLevelJsonErrorText(JsonNode root) {
        if (root == null || !root.isObject()) return "";
        StringBuilder sb = new StringBuilder();
        for (String field : List.of("message", "msg", "errorMsg", "error", "zpData")) {
            JsonNode node = root.get(field);
            if (node != null && node.isTextual()) {
                if (!sb.isEmpty()) sb.append(' ');
                sb.append(node.asText());
            }
        }
        return sb.toString();
    }

    private static int parseHttpStatus(Object raw) {
        if (raw instanceof Number n) return n.intValue();
        if (raw == null) return -1;
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (Exception ignored) {
            return -1;
        }
    }

    private static Integer extractJsonCodeForLog(String json) {
        if (json == null || !json.startsWith("{")) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            return root.has("code") && root.get("code").isInt() ? root.get("code").asInt() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private FetchedCommBatch fetchCommInTab(String platform, Page page) {
        return switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> fetchBossComm(page);
            case ScoringModels.PLATFORM_ZHILIAN -> fetchZhilianComm(page);
            case ScoringModels.PLATFORM_LIEPIN -> fetchLiepinComm(page);
            case ScoringModels.PLATFORM_JOB51 -> fetchJob51Comm(page);
            case ScoringModels.PLATFORM_WPIN -> fetchWpinComm(page);
            case ScoringModels.PLATFORM_GXRC -> fetchGxrcComm(page);
            default -> FetchedCommBatch.error(platform, "不支持的平台：" + platform);
        };
    }

    /**
     * 按需单岗只读补抓原岗详情页（仅用户主动点击时打开 1 个临时标签页，不碰聊天窗、不消未读红点）。
     */
    @Override
    public FetchedJobDetail fetchSingleJobDetail(String rawPlatform, String rawJobUrl, String externalJobKey) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (playwrightManager == null) {
            return FetchedJobDetail.error("浏览器管理器未就绪");
        }
        String targetUrl = resolveSingleJobDetailUrl(platform, rawJobUrl, externalJobKey);
        String targetKey = detailJobKey(platform, targetUrl);
        if (targetKey == null) {
            if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                    && (ZhilianJobKey.isNumericOnlyJobId(externalJobKey)
                    || ZhilianJobKey.isBrokenDetailUrl(rawJobUrl)
                    || (!isBlank(externalJobKey) && !ZhilianJobKey.isValidDetailJobNumber(externalJobKey)))) {
                return FetchedJobDetail.linkInvalid(
                        "该智联记录缺少完整职位编号，原链接不可直接打开（请先点击「同步进展」尝试补齐，或前往智联求职进展核对）");
            }
            return FetchedJobDetail.error("该条动态缺少可用的原岗详情链接");
        }
        String expectedKey = isMatchingPlatformDetailKey(platform, externalJobKey, targetKey)
                ? (ScoringModels.PLATFORM_ZHILIAN.equals(platform) ? targetKey : externalJobKey.trim())
                : targetKey;
        try {
            return playwrightManager.callWithReadOnlyTab(toManagerPlatformKey(platform),
                    page -> fetchDetailOnPage(platform, page, targetUrl, targetKey, expectedKey));
        } catch (Exception e) {
            log.warn("按需只读拉取 {} 单岗详情失败", platform, e);
            return FetchedJobDetail.error(UserFriendlyErrorTranslator.translate(e, "拉取原岗 JD 失败"));
        }
    }

    @Override
    public FetchedJobDetail fetchSingleJobDetailHot(
            String rawPlatform,
            String rawJobUrl,
            String externalJobKey,
            java.util.function.BooleanSupplier beforeNavigateBudgetGate
    ) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (playwrightManager == null) {
            return FetchedJobDetail.browserBusy("浏览器管理器未就绪");
        }
        String targetUrl = resolveSingleJobDetailUrl(platform, rawJobUrl, externalJobKey);
        String targetKey = detailJobKey(platform, targetUrl);
        if (targetKey == null) {
            if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                    && (ZhilianJobKey.isNumericOnlyJobId(externalJobKey)
                    || ZhilianJobKey.isBrokenDetailUrl(rawJobUrl)
                    || (!isBlank(externalJobKey) && !ZhilianJobKey.isValidDetailJobNumber(externalJobKey)))) {
                return FetchedJobDetail.linkInvalid(
                        "该智联记录缺少完整职位编号，原链接不可直接打开（请先点击「同步进展」尝试补齐，或前往智联求职进展核对）");
            }
            return FetchedJobDetail.error("该条动态缺少可用的原岗详情链接");
        }
        String expectedKey = isMatchingPlatformDetailKey(platform, externalJobKey, targetKey)
                ? (ScoringModels.PLATFORM_ZHILIAN.equals(platform) ? targetKey : externalJobKey.trim())
                : targetKey;
        try {
            return playwrightManager.callWithHotReadOnlyTab(toManagerPlatformKey(platform), page -> {
                // 仅在确认后台标签页已创建完成后扣减配额，杜绝后台页不可用时无故消耗额度
                if (beforeNavigateBudgetGate != null && !beforeNavigateBudgetGate.getAsBoolean()) {
                    return FetchedJobDetail.quotaExhausted("今日详情与收藏保底配额已用完，已自动跳过补拉");
                }
                return fetchDetailOnPage(platform, page, targetUrl, targetKey, expectedKey);
            }).orElseGet(() -> FetchedJobDetail.browserBusy("后台只读页暂不可用，已自动跳过补拉"));
        } catch (Exception e) {
            log.warn("后台静默补拉 {} 单岗详情失败: {}", platform, e.getMessage());
            return FetchedJobDetail.error(UserFriendlyErrorTranslator.translate(e, "拉取原岗 JD 失败"));
        }
    }

    private FetchedJobDetail fetchDetailOnPage(
            String platform, Page page, String targetUrl, String targetKey, String expectedKey
    ) {
        try {
            return switch (platform) {
                case ScoringModels.PLATFORM_BOSS -> fetchBossSingleDetail(page, targetUrl, targetKey);
                case ScoringModels.PLATFORM_ZHILIAN -> fetchZhilianSingleDetail(page, targetUrl, targetKey);
                case ScoringModels.PLATFORM_LIEPIN -> fetchLiepinSingleDetail(page, targetUrl, expectedKey);
                case ScoringModels.PLATFORM_JOB51 -> fetchJob51SingleDetail(page, targetUrl, targetKey);
                case ScoringModels.PLATFORM_WPIN -> fetchWpinSingleDetail(page, targetUrl, targetKey);
                case ScoringModels.PLATFORM_GXRC -> fetchGxrcSingleDetail(page, targetUrl, targetKey);
                default -> FetchedJobDetail.error("不支持的平台：" + platform);
            };
        } catch (PlaywrightException e) {
            FetchedJobDetail blocked = checkDetailPage(platform, page);
            if (blocked != null) return blocked;
            throw e;
        }
    }

    public static String resolveSingleJobDetailUrl(String rawPlatform, String rawJobUrl, String externalJobKey) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        String key = externalJobKey != null ? externalJobKey.trim() : "";
        if (ScoringModels.PLATFORM_WPIN.equals(platform) && !key.isEmpty()) {
            key = PlatformCommSyncService.wpinExternalJobId(key);
            if (key == null) return null;
        }
        if (ScoringModels.PLATFORM_GXRC.equals(platform) && !key.isEmpty()) {
            key = com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(key);
            if (key == null) return null;
        }
        URI supplied = parseUri(rawJobUrl);
        if (supplied != null && !supplied.isAbsolute()) {
            String base = switch (platform) {
                case ScoringModels.PLATFORM_BOSS -> "https://www.zhipin.com/";
                case ScoringModels.PLATFORM_ZHILIAN -> "https://www.zhaopin.com/";
                case ScoringModels.PLATFORM_LIEPIN -> "https://www.liepin.com/";
                case ScoringModels.PLATFORM_JOB51 -> "https://we.51job.com/";
                case ScoringModels.PLATFORM_WPIN -> WPIN_ORIGIN + "/";
                case ScoringModels.PLATFORM_GXRC -> "https://www.gxrc.com/";
                default -> null;
            };
            if (base != null) supplied = URI.create(base).resolve(supplied);
        }
        String url = supplied != null ? supplied.toString() : null;
        String suppliedKey = detailJobKey(platform, url);
        if (suppliedKey != null && (key.isEmpty() || isMatchingPlatformDetailKey(platform, key, suppliedKey))) {
            if (ScoringModels.PLATFORM_JOB51.equals(platform)
                    && com.zeqi.worker.job51.Job51.isLegacyPlaceholderDetailUrl(url)) {
                return "https://jobs.51job.com/all/" + suppliedKey + ".html";
            }
            return url;
        }
        if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
            return com.zeqi.application.gxrc.GxrcJobKey.canonicalDetailUrl(key);
        }
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
            return ZhilianJobKey.canonicalDetailUrl(key);
        }
        String keyPattern = ScoringModels.PLATFORM_JOB51.equals(platform)
                || ScoringModels.PLATFORM_LIEPIN.equals(platform)
                || ScoringModels.PLATFORM_WPIN.equals(platform)
                ? "[0-9]{1,18}" : "[A-Za-z0-9_-]+";
        if (!key.matches(keyPattern)) return null;
        return switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> "https://www.zhipin.com/job_detail/" + key + ".html";
            case ScoringModels.PLATFORM_LIEPIN -> "https://www.liepin.com/job/" + key + ".shtml";
            case ScoringModels.PLATFORM_JOB51 -> "https://jobs.51job.com/all/" + key + ".html";
            case ScoringModels.PLATFORM_WPIN -> WPIN_ORIGIN + "/jobs/jobs-show-" + key + "-.htm";
            default -> null;
        };
    }

    public static boolean isMatchingPlatformDetailKey(String rawPlatform, String expectedKey, String actualKey) {
        if (expectedKey == null || actualKey == null) return false;
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
            return ZhilianJobKey.matchesKey(expectedKey, actualKey);
        }
        if (ScoringModels.PLATFORM_LIEPIN.equals(platform)) {
            return LiepinJobKey.matches(expectedKey, actualKey);
        }
        if (ScoringModels.PLATFORM_WPIN.equals(platform)) {
            String jid = PlatformCommSyncService.wpinExternalJobId(expectedKey);
            return jid != null && jid.equals(PlatformCommSyncService.wpinExternalJobId(actualKey));
        }
        if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
            return com.zeqi.application.gxrc.GxrcJobKey.matches(expectedKey, actualKey);
        }
        return !expectedKey.isBlank() && expectedKey.trim().equals(actualKey.trim());
    }

    public static boolean isAllowedDetailUrl(String rawPlatform, String rawUrl) {
        URI uri = parseUri(rawUrl);
        if (uri == null || uri.getUserInfo() != null) return false;
        String scheme = lower(uri.getScheme());
        if (!"https".equals(scheme) && !"http".equals(scheme)) return false;
        String host = lower(uri.getHost());
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        return switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> host.equals("zhipin.com") || host.endsWith(".zhipin.com");
            case ScoringModels.PLATFORM_ZHILIAN -> host.equals("zhaopin.com") || host.endsWith(".zhaopin.com");
            case ScoringModels.PLATFORM_LIEPIN -> host.equals("liepin.com") || host.endsWith(".liepin.com");
            case ScoringModels.PLATFORM_JOB51 -> host.equals("51job.com") || host.endsWith(".51job.com");
            case ScoringModels.PLATFORM_WPIN -> host.equals("wpinjobs.com") || host.endsWith(".wpinjobs.com");
            case ScoringModels.PLATFORM_GXRC -> host.equals("gxrc.com") || host.endsWith(".gxrc.com");
            default -> false;
        };
    }

    private static String detailJobKey(String platform, String url) {
        if (!isAllowedDetailUrl(platform, url)) return null;
        URI uri = parseUri(url);
        String path = uri.getPath();
        return switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> matchedPathId(BOSS_DETAIL_PATH, path);
            case ScoringModels.PLATFORM_ZHILIAN -> ZhilianJobKey.extractDetailNumberFromUrl(url);
            case ScoringModels.PLATFORM_LIEPIN -> extractLiepinJobId(path);
            case ScoringModels.PLATFORM_JOB51 -> {
                if ("jobs.51job.com".equals(lower(uri.getHost()))) yield extractJob51Id(path);
                if ("/pc/jobdetail".equalsIgnoreCase(path) || "/pc/jobdetail/".equalsIgnoreCase(path)) {
                    yield extractJob51Id(url);
                }
                yield null;
            }
            case ScoringModels.PLATFORM_WPIN -> matchedPathId(WPIN_DETAIL_PATH, path);
            case ScoringModels.PLATFORM_GXRC -> com.zeqi.application.gxrc.GxrcJobKey.extractGuidFromDetailUrl(url);
            default -> null;
        };
    }

    private static String matchedPathId(Pattern pattern, String path) {
        Matcher match = pattern.matcher(path);
        return match.matches() ? match.group(1) : null;
    }

    private static FetchedJobDetail wrongJobPage() {
        return FetchedJobDetail.error("详情链接没有打开对应岗位，无法确认岗位状态");
    }

    private FetchedJobDetail fetchBossSingleDetail(Page page, String targetUrl, String externalJobKey) {
        List<String> apiPayloads = new CopyOnWriteArrayList<>();
        page.onResponse((Response resp) -> {
            try {
                if (resp.status() == 200 && resp.url() != null && resp.url().contains("/wapi/zpgeek/job/detail.json")) {
                    String body = resp.text();
                    if (body != null && body.startsWith("{")) apiPayloads.add(body);
                }
            } catch (Exception ignored) {}
        });

        page.navigate(targetUrl, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        waitUntil(page, () -> !apiPayloads.isEmpty() || isBossLoginOrVerify(page) || hasBossDetailDom(page), 7_000);
        FetchedJobDetail blocked = checkDetailPage(ScoringModels.PLATFORM_BOSS, page);
        if (blocked != null) return blocked;
        String landedUrl = safeUrl(page);
        if (!externalJobKey.equals(detailJobKey(ScoringModels.PLATFORM_BOSS, landedUrl))) return wrongJobPage();

        for (String payload : apiPayloads) {
            FetchedJobDetail parsed = parseBossJobDetailJson(payload, landedUrl);
            if (parsed != null && STATUS_SUCCESS.equals(parsed.status())) {
                return parsed;
            }
            if (parsed != null && STATUS_CLOSED.equals(parsed.status())) {
                return parsed;
            }
        }

        Map<String, Object> dom = evaluateDetailMap(page, """
            () => {
              const txt = (sel) => {
                const el = document.querySelector(sel);
                return el ? (el.innerText || el.textContent || '').trim() : '';
              };
              const isVis = (el) => {
                if (!el || !el.getClientRects().length) return false;
                const st = getComputedStyle(el);
                return st.display !== 'none' && st.visibility !== 'hidden' && st.opacity !== '0';
              };
              const bodyHead = (document.body?.innerText || '').slice(0, 600);
              const descText = txt('.job-sec-text, .job-detail-section .job-sec-text');
              const titleText = txt('.info-primary .name h1, .job-primary .name h1, h1');
              const notFound = !descText && !titleText && /您访问的页面不存在|页面不存在|404\\s*Not\\s*Found/i.test(bodyHead);
              const activeChatBtns = Array.from(document.querySelectorAll('.job-op .btn-startchat, .btn-startchat, .job-op a, .job-op button'))
                .filter(el => isVis(el) && !el.matches(':disabled, [aria-disabled="true"], .disabled, [class*="disabled"]'));
              const hasActiveChat = activeChatBtns.some(el => {
                const t = (el.innerText || el.textContent || '').replace(/\\s+/g, '');
                return t === '立即沟通' || t === '继续沟通' || t === '立即投递';
              });
              const statusNodes = Array.from(document.querySelectorAll('.job-status, .job-op, .error-content, .error-box, .not-found, .info-primary .job-status'))
                .filter(el => isVis(el) && !el.closest('.job-sec-text, .job-detail-section'));
              const statusLines = [];
              for (const node of statusNodes) {
                for (const rawLine of (node.innerText || '').split(/\\r?\\n/)) {
                  const line = rawLine.replace(/^[\\u24B6-\\u24FF\\u2139\\uFE0F\\s•·]+/, '').replace(/\\s+/g, '');
                  if (line && line.length <= 80) statusLines.push(line);
                }
              }
              const closedPattern = /^(?:(?:提示|很抱歉|抱歉)[，,:：！!]?)?(?:(?:该|本)?(?:岗位|职位)(?:已经|已)?(?:暂停招聘|停止招聘|下线|失效|关闭|不存在|结束招聘)|已暂停招聘|已停止招聘|停止招聘|暂停招聘|已下线|已失效|职位已关闭|招聘已结束|已关闭)(?:[，,。！!：:、~～].*)?$/;
              const closed = !notFound && !hasActiveChat && statusLines.some(line => closedPattern.test(line));
              const labels = Array.from(document.querySelectorAll('.job-keyword-list li, .job-tags span'))
                .map(el => (el.textContent || '').trim()).filter(Boolean).slice(0, 12);
              const compMeta = Array.from(document.querySelectorAll('.sider-company p'))
                .map(el => (el.innerText || '').trim()).filter(Boolean);
              const hrAttr = txt('.boss-info-attr');
              return {
                closed,
                notFound,
                jobName: titleText,
                salary: txt('.info-primary .salary, .job-primary .salary'),
                location: txt('.info-primary .text-city, .text-desc.text-city'),
                experience: txt('.info-primary .text-experiece, .text-desc.text-experiece'),
                degree: txt('.info-primary .text-degree, .text-desc.text-degree'),
                companyName: txt('.sider-company a[ka="job-detail-company_custompage"], .company-info a[title], .sider-company .company-name'),
                companyAddress: txt('.location-address'),
                companyMeta: compMeta.join(' | '),
                hrName: txt('.job-boss-info .name, .boss-info-attr').split(/[\\n·]/)[0]?.trim() || '',
                hrPosition: hrAttr,
                hrActiveStatus: txt('.boss-active-time, .boss-online-tag'),
                jobDescription: descText,
                jobLabels: labels.join(',')
              };
            }
            """);
        if (dom == null || dom.isEmpty() || isBlank(strVal(dom.get("jobDescription")))) {
            log.debug("Boss 单岗详情 DOM 未含 JD（url={}, apiCount={}, closed={}）",
                    DiagnosticLogSanitizer.stripUrlQuery(landedUrl), apiPayloads.size(),
                    dom != null ? dom.get("closed") : null);
        }
        return parseSingleJobDetailDom(ScoringModels.PLATFORM_BOSS, dom, safeUrl(page), externalJobKey);
    }

    private boolean hasBossDetailDom(Page page) {
        try {
            Object ok = page.evaluate("() => Boolean(document.querySelector('.job-sec-text, .job-status, .error-content'))");
            return Boolean.TRUE.equals(ok);
        } catch (Exception ignored) {
            return false;
        }
    }

    private FetchedJobDetail fetchZhilianSingleDetail(Page page, String targetUrl, String externalJobKey) {
        Response navResp = page.navigate(targetUrl, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        page.waitForTimeout(2500);
        FetchedJobDetail blocked = checkDetailPage(ScoringModels.PLATFORM_ZHILIAN, page);
        if (blocked != null) return blocked;
        String landedUrl = safeUrl(page);
        if (navResp != null && navResp.status() == 404) {
            return FetchedJobDetail.linkInvalid("原平台链接返回 404（页面不存在），未能确认停招，请前往智联核对");
        }
        String landedKey = detailJobKey(ScoringModels.PLATFORM_ZHILIAN, landedUrl);
        if (landedKey == null || !isMatchingPlatformDetailKey(ScoringModels.PLATFORM_ZHILIAN, externalJobKey, landedKey)) {
            if (isZhilianHomeOrNotFoundUrl(landedUrl)) {
                return FetchedJobDetail.linkInvalid("原平台详情页不存在或已跳回首页（404），未能确认停招，请前往智联核对");
            }
            return wrongJobPage();
        }
        Map<String, Object> dom = evaluateDetailMap(page, """
            () => {
              const txt = (sel) => {
                const el = document.querySelector(sel);
                return el ? (el.innerText || el.textContent || '').trim() : '';
              };
              const isVis = (el) => {
                if (!el || !el.getClientRects().length) return false;
                const st = getComputedStyle(el);
                return st.display !== 'none' && st.visibility !== 'hidden' && st.opacity !== '0';
              };
              const dp = window.__INITIAL_STATE__?.jobDetail?.detailedPosition || {};
              const dc = window.__INITIAL_STATE__?.jobDetail?.detailedCompany || {};
              const descText = txt('.describtion-card__detail-content, .job-detail-desc__content, .job-detail-desc, .describtion__detail-content, .job-detail__content, .pos-ul')
                || dp.description || dp.jobSummary || '';
              const titleText = txt('.summary-planes__title, .summary-plane__title, h1') || dp.positionName || '';
              const bodyHead = (document.body?.innerText || '').slice(0, 600);
              const notFound = !descText && !titleText
                && /啊哦，页面不小心走丢了|页面不小心走丢了|您访问的页面不存在|页面不存在|404\\s*Not\\s*Found/i.test(bodyHead);

              const descExclude = '.describtion-card__detail-content, .job-detail-desc__content, .job-detail-desc, '
                + '.describtion__detail-content, .job-detail__content, .pos-ul, [class*="describtion" i], [class*="job-desc" i]';
              const otherExclude = 'aside, [role="complementary"], [class*="recommend" i], [class*="similar" i], '
                + '[class*="related" i], [class*="other-job" i], .job-card, .joblist-box__item, [class*="chat" i]';
              const excludeAll = descExclude + ', ' + otherExclude + ', [hidden], [aria-hidden="true"]';

              const actionBtns = Array.from(document.querySelectorAll(
                '.summary-planes__action button, .summary-planes__action a, .summary-planes__action .a-button, '
                + '.summary-plane__action button, .summary-plane__action a, .summary-plane__action .a-button, '
                + '.job-detail-summary__apply button, .job-detail-summary__apply a, '
                + 'button.a-job-apply-button, a.a-job-apply-button, button.collect-and-apply__btn'
              )).filter(el => isVis(el) && !el.closest(otherExclude)
                && !el.matches(':disabled, [aria-disabled="true"], .is-disabled, [class*="disabled"]'));
              const hasActiveApply = actionBtns.some(el => {
                const t = (el.innerText || el.textContent || '').replace(/\\s+/g, '');
                return t === '立即投递' || t === '申请职位' || t === '立即申请' || t === '同意并投递';
              });

              const isLoadedVisibleImg = (img) => {
                if (!img || !isVis(img) || img.closest(excludeAll)) return false;
                const rect = img.getBoundingClientRect();
                if (rect.width <= 0 || rect.height <= 0) return false;
                return Boolean(img.complete && img.naturalWidth > 0);
              };
              const hasInvalidImg = Array.from(document.querySelectorAll(
                'img.summary-planes__invalid-text, img.summary-plane__invalid-text, '
                + '[class*="summary-plane" i] img[class*="invalid-text" i], [class*="summary-plane" i] img[src*="ic-offline" i], '
                + '.job-detail-summary img[class*="invalid-text" i], .job-detail-summary img[src*="ic-offline" i], '
                + '.job-summary img[class*="invalid-text" i], .job-summary img[src*="ic-offline" i]'
              )).some(isLoadedVisibleImg);
              const hasInvalidSalary = Array.from(document.querySelectorAll('.summary-planes__salary.invalid, .summary-plane__salary.invalid'))
                .some(el => isVis(el) && !el.closest(excludeAll));
              const hasInvalidInfo = Array.from(document.querySelectorAll('.summary-planes__info.invalid, .summary-plane__info.invalid'))
                .some(el => isVis(el) && !el.closest(excludeAll));
              const hasInvalidSummaryClass = hasInvalidSalary && hasInvalidInfo;

              const statusLines = [];
              const pushLines = (el) => {
                const t = (el.innerText || '').trim();
                if (!t || t.length > 260) return;
                for (const rawLine of t.split(/\\r?\\n/)) {
                  const line = rawLine.replace(/^[\\u24B6-\\u24FF\\u2139\\uFE0F\\s•·]+/, '').replace(/\\s+/g, '');
                  if (line && line.length <= 80) statusLines.push(line);
                }
              };
              const scopeSelectors = '.summary-planes__action, .summary-plane__action, .job-detail-summary__actions, '
                + '.summary-planes__top, .summary-plane__top, .summary-planes__status, .summary-plane__status, '
                + '.summary-planes__tip, .summary-plane__tip, .summary-planes, .summary-plane, .job-detail-summary, '
                + '.job-detail-header, .job-detail-status, .position-status, .job-status, .error-content, .error-box, '
                + '.not-found, .empty-box, [class*="offline" i], [class*="expired" i], [class*="invalid" i]';
              for (const el of document.querySelectorAll(scopeSelectors)) {
                if (el.closest(excludeAll) || !isVis(el)) continue;
                pushLines(el);
              }
              if (!statusLines.length) {
                const topNodes = Array.from(document.querySelectorAll('main > div, #root > div, #app > div, header, [class*="tip" i], [class*="notice" i]'));
                for (const el of topNodes) {
                  if (el.closest(excludeAll) || el.querySelector(descExclude) || !isVis(el)) continue;
                  pushLines(el);
                }
              }
              const closedPattern = /^(?:(?:提示|很抱歉|抱歉)[，,:：！!]?)?(?:(?:该|本)?(?:岗位|职位)(?:已经|已)?(?:暂停招聘|停止招聘|下线|失效|关闭|不存在|结束招聘)|已暂停招聘|已停止招聘|停止招聘|暂停招聘|已下线|已失效|职位已关闭|招聘已结束)(?:[或/、](?:已经|已)?(?:暂停招聘|停止招聘|下线|失效|关闭|不存在|结束招聘))*(?:了|啦)?(?:[，,。！!：:、~～].*)?$/;
              const closed = !notFound && !hasActiveApply
                && (hasInvalidImg || hasInvalidSummaryClass || statusLines.some(line => closedPattern.test(line)));

              const labels = Array.from(document.querySelectorAll('.describtion__skills-item, .summary-plane__tag, .summary-planes__tag, .highlights__content-item'))
                .map(el => (el.textContent || '').trim()).filter(Boolean);
              for (const arr of [dp.welfareTags, dp.labels]) {
                if (Array.isArray(arr)) {
                  for (const t of arr) {
                    const s = typeof t === 'string' ? t.trim() : (t?.name || t?.value || '').trim();
                    if (s && !labels.includes(s)) labels.push(s);
                  }
                }
              }
              for (const cat of [dp.subJobTypeLevelName, dp.jobTypeLevelName]) {
                if (typeof cat === 'string' && cat.trim() && cat.trim().length <= 20 && !labels.includes(cat.trim())) {
                  labels.push(cat.trim());
                }
              }
              const infoItems = Array.from(document.querySelectorAll('.summary-planes__info li, .summary-plane__info li')).map(el => (el.innerText || '').trim());
              return {
                closed,
                notFound,
                jobName: titleText,
                salary: txt('.summary-planes__salary, .summary-plane__salary') || dp.salary || '',
                location: infoItems[0] || dp.positionWorkCity || '',
                experience: infoItems[1] || dp.positionWorkingExp || '',
                degree: infoItems[2] || dp.education || '',
                companyName: txt('.company__title, .company-name') || dc.companyName || '',
                industry: dc.industryNameLevel || '',
                companyScale: dc.companySize || '',
                financingStage: dc.financingStageName || '',
                companyAddress: txt('.job-address__content-text') || dp.workAddress || '',
                hrName: txt('.manager__detail-name'),
                hrPosition: txt('.manager__detail-job'),
                hrActiveStatus: txt('.manager__detail-active'),
                jobDescription: descText,
                jobLabels: labels.slice(0, 20).join(',')
              };
            }
            """);
        return parseSingleJobDetailDom(ScoringModels.PLATFORM_ZHILIAN, dom, landedUrl, externalJobKey);
    }

    private static boolean isZhilianHomeOrNotFoundUrl(String rawUrl) {
        URI uri = parseUri(rawUrl);
        if (uri == null) return false;
        String host = lower(uri.getHost());
        if (!host.equals("zhaopin.com") && !host.endsWith(".zhaopin.com")) return false;
        String path = uri.getPath() == null ? "" : uri.getPath().trim().toLowerCase(Locale.ROOT);
        return path.isEmpty() || "/".equals(path) || path.contains("404") || path.contains("notfound") || path.contains("error");
    }

    private FetchedJobDetail fetchLiepinSingleDetail(Page page, String targetUrl, String externalJobKey) {
        page.navigate(targetUrl, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        page.waitForTimeout(2500);
        FetchedJobDetail blocked = checkDetailPage(ScoringModels.PLATFORM_LIEPIN, page);
        if (blocked != null) return blocked;
        if (!isMatchingPlatformDetailKey(ScoringModels.PLATFORM_LIEPIN, externalJobKey, detailJobKey(ScoringModels.PLATFORM_LIEPIN, safeUrl(page)))) return wrongJobPage();
        Map<String, Object> dom = evaluateDetailMap(page, """
            () => {
              const txt = (sel) => {
                const el = document.querySelector(sel);
                return el ? (el.innerText || el.textContent || '').trim() : '';
              };
              const isVis = (el) => {
                if (!el || !el.getClientRects().length) return false;
                const st = getComputedStyle(el);
                return st.display !== 'none' && st.visibility !== 'hidden' && st.opacity !== '0';
              };
              const descText = txt('.job-intro-container dd[data-selector="job-intro-content"], .job-intro-container dd');
              const titleText = txt('.name-box .name, .job-apply-content .name, h1');
              const bodyHead = (document.body?.innerText || '').slice(0, 600);
              const notFound = !descText && !titleText && /页面不存在|404\\s*Not\\s*Found|抱歉，您访问的页面/i.test(bodyHead);
              const hasActiveChat = Array.from(document.querySelectorAll('.job-apply-container button, .job-apply-container a, .btn-box button, .btn-box a'))
                .filter(el => isVis(el) && !el.matches(':disabled, [aria-disabled="true"], .disabled'))
                .some(el => /聊一聊|立即沟通|投递简历|立即申请/.test((el.innerText || el.textContent || '').replace(/\\s+/g, '')));
              const statusLines = [];
              for (const el of document.querySelectorAll('.job-apply-container, .name-box, .job-status, .error-content, .not-found, [class*="offline" i], [class*="expired" i]')) {
                if (el.closest('.job-intro-container') || !isVis(el)) continue;
                for (const rawLine of (el.innerText || '').split(/\\r?\\n/)) {
                  const line = rawLine.replace(/^[\\u24B6-\\u24FF\\u2139\\uFE0F\\s•·]+/, '').replace(/\\s+/g, '');
                  if (line && line.length <= 80) statusLines.push(line);
                }
              }
              const closedPattern = /^(?:(?:提示|很抱歉|抱歉)[，,:：！!]?)?(?:(?:该|本)?(?:岗位|职位)(?:已经|已)?(?:暂停招聘|停止招聘|下线|失效|关闭|不存在|结束招聘)|已暂停招聘|已停止招聘|停止招聘|暂停招聘|已下线|已失效|职位已关闭|招聘已结束)(?:[，,。！!：:、~～].*)?$/;
              const closed = !notFound && !hasActiveChat && statusLines.some(line => closedPattern.test(line));
              const labels = Array.from(document.querySelectorAll('.job-apply-container-desc .labels span, .job-intro-container .labels span, .tag-box span'))
                .map(el => (el.textContent || '').trim()).filter(Boolean).slice(0, 20);
              const props = Array.from(document.querySelectorAll('.job-properties span')).map(el => (el.innerText || '').trim()).filter(Boolean);
              const readCompanyOther = (...keys) => {
                for (const box of document.querySelectorAll('.company-other .label-box')) {
                  const lb = (box.querySelector('.label')?.textContent || '').replace(/[：:\\s]+/g, '');
                  if (keys.some(k => lb.includes(k))) {
                    const val = (box.querySelector('.text')?.textContent || '').trim();
                    if (val) return val;
                  }
                }
                return '';
              };
              return {
                closed,
                notFound,
                jobName: titleText,
                salary: txt('.name-box .salary, .job-apply-content .salary'),
                location: props[0] || '',
                experience: props[1] || '',
                degree: props[2] || '',
                companyName: txt('.company-info-container .name, .company-card .name'),
                industry: readCompanyOther('企业行业'),
                companyScale: readCompanyOther('人数规模', '公司规模'),
                financingStage: readCompanyOther('融资阶段'),
                companyAddress: readCompanyOther('职位地址', '办公地址', '工作地址', '公司地址') || txt('.work-address, [class*="company-address"]'),
                hrName: txt('.recruiter-info-box .name'),
                hrPosition: txt('.recruiter-info-box .title'),
                hrActiveStatus: txt('.recruiter-info-box .active-text'),
                jobDescription: descText,
                jobLabels: labels.join(',')
              };
            }
            """);
        return parseSingleJobDetailDom(ScoringModels.PLATFORM_LIEPIN, dom, safeUrl(page), externalJobKey);
    }

    private FetchedJobDetail fetchJob51SingleDetail(Page page, String targetUrl, String externalJobKey) {
        page.navigate(targetUrl, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        page.waitForTimeout(2500);
        FetchedJobDetail blocked = checkDetailPage(ScoringModels.PLATFORM_JOB51, page);
        if (blocked != null) return blocked;
        if (!externalJobKey.equals(detailJobKey(ScoringModels.PLATFORM_JOB51, safeUrl(page)))) return wrongJobPage();
        Map<String, Object> dom = evaluateDetailMap(page, """
            () => {
              const txt = (sel) => {
                const el = document.querySelector(sel);
                return el ? (el.innerText || el.textContent || '').trim() : '';
              };
              const isVis = (el) => {
                if (!el || !el.getClientRects().length) return false;
                const st = getComputedStyle(el);
                return st.display !== 'none' && st.visibility !== 'hidden' && st.opacity !== '0';
              };
              const descText = txt('.bmsg.job_msg.inbox, .job_msg, [class*="job-detail-desc"], [class*="job-desc"], .job-description');
              const titleText = txt('.cn h1, h1');
              const bodyHead = (document.body?.innerText || '').slice(0, 600);
              const notFound = !descText && !titleText && /页面不存在|404\\s*Not\\s*Found|访问的页面走丢了/i.test(bodyHead);
              const hasActiveApply = Array.from(document.querySelectorAll('.op a, .op button, .apply-btn-new, #app_ck, .but_sq'))
                .filter(el => isVis(el) && !el.matches(':disabled, [aria-disabled="true"], .disabled'))
                .some(el => /申请职位|立即申请|立即投递/.test((el.innerText || el.textContent || '').replace(/\\s+/g, '')));
              const statusLines = [];
              for (const el of document.querySelectorAll('.op, .cn, .tHeader, .research, .job-status, .error-content, .not-found, [class*="offline" i], [class*="expired" i]')) {
                if (el.closest('.bmsg, .job_msg') || !isVis(el)) continue;
                for (const rawLine of (el.innerText || '').split(/\\r?\\n/)) {
                  const line = rawLine.replace(/^[\\u24B6-\\u24FF\\u2139\\uFE0F\\s•·]+/, '').replace(/\\s+/g, '');
                  if (line && line.length <= 100) statusLines.push(line);
                }
              }
              const closedPattern = /很抱歉，你选择的职位目前已经暂停招聘|^(?:(?:提示|很抱歉|抱歉)[，,:：！!]?)?(?:(?:该|本)?(?:岗位|职位)(?:已经|已)?(?:暂停招聘|停止招聘|下线|失效|关闭|过期|不存在|结束招聘)|已暂停招聘|已停止招聘|停止招聘|暂停招聘|已下线|已失效|职位已关闭|招聘已结束)(?:[，,。！!：:、~～].*)?$/;
              const closed = !notFound && !hasActiveApply && statusLines.some(line => closedPattern.test(line));
              const labels = Array.from(document.querySelectorAll('.t1 span, .jtag span')).map(el => (el.textContent || '').trim()).filter(Boolean).slice(0, 12);
              const msgEls = Array.from(document.querySelectorAll('.msg.ltype'));
              let rawMsg = '';
              let rawMsgTitle = '';
              if (msgEls.length) {
                const leafParts = [];
                const titles = [];
                for (const msgEl of msgEls) {
                  const titleAttr = (msgEl.getAttribute('title') || '').replace(/\\u00a0/g, ' ').trim();
                  if (titleAttr) titles.push(titleAttr);
                  const walker = document.createTreeWalker(msgEl, NodeFilter.SHOW_TEXT);
                  let node;
                  while ((node = walker.nextNode())) {
                    const piece = (node.nodeValue || '').replace(/\\u00a0/g, ' ').trim();
                    if (piece && !/^[|｜·•・]+$/.test(piece)) leafParts.push(piece);
                  }
                }
                rawMsgTitle = titles.join(' | ');
                rawMsg = leafParts.length > 1
                  ? leafParts.join(' | ')
                  : (rawMsgTitle || (msgEls[0].innerText || msgEls[0].textContent || '').replace(/\\u00a0/g, ' ').trim());
              }
              const splitMetaParts = (line) => line
                ? ((line.includes('|') || line.includes('｜'))
                    ? line.split(/[|｜\\r\\n]+/)
                    : line.split(/\\s+/)).map(s => s.trim()).filter(Boolean)
                : [];
              const msgParts = splitMetaParts(rawMsg);
              const isEdu = (s) => /^(?:中技\\/中专|中专\\/中技|中专\\/高中|高中\\/中专|(?:博士|硕士|本科|大专|中专|中技|高中|初中)(?:及以上|以上)?|学历不限)$/.test(s);
              const isExp = (s) => /^(?:无需经验|无工作经验|经验不限|在校生\\/应届生|在校\\/应届|应届毕业生|应届生|在校生|[0-9]+\\s*[-~～至]\\s*[0-9]+\\s*年(?:工作)?(?:经验)?|[0-9]+\\s*年(?:及以上|以上|以下|以内|工作经验|经验)?)$/.test(s);
              const isNonArea = (s) => /^(?:(?:客户公司|客户企业|入职公司|用工单位|代招企业|代招公司|招聘企业|合作企业|所属公司|公司名称|工作性质|职位类型)\\s*[:：].*|.*[:：].*|.{4,}(?:有限公司|有限责任公司|股份有限公司|集团有限公司)|招(?:若干|[0-9]+)人|(?:[0-9]{2,4}-)?[0-9]{1,2}-[0-9]{1,2}发布|今日发布|刚刚发布|全职|兼职|实习|校园招聘|社会招聘)$/.test(s);
              let parsedLoc = '';
              let parsedExp = '';
              let parsedEdu = '';
              for (const part of msgParts) {
                if (!part || isNonArea(part)) continue;
                if (!parsedEdu && isEdu(part)) parsedEdu = part;
                else if (!parsedExp && isExp(part)) parsedExp = part;
                else if (!parsedLoc && !parsedExp && !parsedEdu && part.length <= 32) parsedLoc = part;
              }
              if ((!parsedLoc || !parsedExp || !parsedEdu) && rawMsgTitle) {
                let titleLoc = '';
                let titleExp = '';
                let titleEdu = '';
                for (const part of splitMetaParts(rawMsgTitle)) {
                  if (!part || isNonArea(part)) continue;
                  if (!titleEdu && isEdu(part)) titleEdu = part;
                  else if (!titleExp && isExp(part)) titleExp = part;
                  else if (!titleLoc && !titleExp && !titleEdu && part.length <= 32) titleLoc = part;
                }
                if (!parsedLoc && titleLoc) parsedLoc = titleLoc;
                if (!parsedExp && titleExp) parsedExp = titleExp;
                if (!parsedEdu && titleEdu) parsedEdu = titleEdu;
              }
              const normMeta = (s) => (s || '').replace(/\\u00a0/g, ' ').replace(/\\s+/g, '').trim().toLowerCase();
              const expNorm = normMeta(parsedExp);
              const eduNorm = normMeta(parsedEdu);
              const filteredLabels = labels.filter((lbl) => {
                const n = normMeta(lbl);
                return n && n !== expNorm && n !== eduNorm;
              });
              const cleanSep = (s) => (s || '').replace(/^[\\s·•・|/]+|[\\s·•・|/]+$/g, '').trim();
              const activeRe = /^(?:(?:刚刚|今日|本日|昨日|昨天|本周|本月|当前|近期|最近|近[一二两三四五六七\\d]+(?:日|天|周|月)|\\d+\\s*(?:秒|分钟|小时|天|日|周|个月)前)?(?:活跃|在线)|活跃(?:中|度高)?)$/;
              // [PIT-11] 51job 详情页登录前后旧 .hr-name/.hr-title/.hr-active 均为 0，现网「职位招聘官」统一为 .hr-card .ict .iname 与 .itag span.at（2026-12-24 真机实证）
              const hrCard = document.querySelector('.hr-card');
              const cardTxt = (sel) => {
                const el = hrCard ? hrCard.querySelector(sel) : null;
                return el ? (el.innerText || el.textContent || '').trim() : '';
              };
              const cardHrName = cleanSep(cardTxt('.ict .iname') || cardTxt('.iname'));
              let hrTagNodes = hrCard ? Array.from(hrCard.querySelectorAll('.ict .itag span.at')) : [];
              if (!hrTagNodes.length && hrCard) hrTagNodes = Array.from(hrCard.querySelectorAll('.itag span.at'));
              let hrTagParts = hrTagNodes.slice(0, 4).map(el => cleanSep(el.textContent || '')).filter(Boolean);
              if (!hrTagParts.length && hrCard) {
                const rawTag = cardTxt('.ict .itag') || cardTxt('.itag');
                if (rawTag) hrTagParts = rawTag.split(/[·•・|]/).map(cleanSep).filter(Boolean);
              }
              let cardHrTitle = '';
              let cardHrActive = '';
              if (hrTagParts.length >= 2) {
                cardHrTitle = hrTagParts[0];
                cardHrActive = hrTagParts[1];
              } else if (hrTagParts.length === 1) {
                if (activeRe.test(hrTagParts[0].replace(/\\s+/g, ''))) cardHrActive = hrTagParts[0];
                else cardHrTitle = hrTagParts[0];
              }
              return {
                closed,
                notFound,
                jobName: titleText,
                salary: txt('.cn strong'),
                rawMsg,
                location: parsedLoc,
                experience: parsedExp,
                degree: parsedEdu,
                companyName: txt('.cname a, .com_name'),
                companyAddress: txt('.bmsg.inbox p.fp'),
                hrName: cardHrName || cleanSep(txt('.hr-name')),
                hrPosition: cardHrTitle || cleanSep(txt('.hr-title')),
                hrActiveStatus: cardHrActive || cleanSep(txt('.hr-active')),
                jobDescription: descText,
                jobLabels: filteredLabels.join(',')
              };
            }
            """);
        return parseSingleJobDetailDom(ScoringModels.PLATFORM_JOB51, dom, safeUrl(page), externalJobKey);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> evaluateDetailMap(Page page, String script) {
        try {
            Object raw = page.evaluate(script);
            if (raw instanceof Map<?, ?> m) {
                return (Map<String, Object>) m;
            }
        } catch (Exception e) {
            log.debug("读取单岗详情 DOM 失败: {}", e.getMessage());
        }
        return Collections.emptyMap();
    }

    public static FetchedJobDetail parseBossJobDetailJson(String json, String fallbackUrl) {
        if (isBlank(json)) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root.path("code").asInt(-1) != 0) return null;
            JsonNode data = root.path("zpData");
            JsonNode jobInfo = data.path("jobInfo");
            if (!jobInfo.isObject()) return null;
            String encryptId = readText(jobInfo, "encryptId");
            if (encryptId == null || !encryptId.equals(detailJobKey(ScoringModels.PLATFORM_BOSS, fallbackUrl))) return null;
            int invalidStatus = jobInfo.path("invalidStatus").asInt(0);
            int jobStatus = jobInfo.path("jobStatus").asInt(1);
            if (invalidStatus == 1 || jobStatus == 0) {
                return FetchedJobDetail.closed("该岗位在 Boss直聘 已关闭或下线");
            }
            JsonNode brandInfo = data.path("brandComInfo");
            JsonNode bossInfo = data.path("bossInfo");
            String encryptUserId = readText(jobInfo, "encryptUserId");
            String jobName = readText(jobInfo, "jobName");
            String jd = readText(jobInfo, "postDescription");
            if (isBlank(jd)) return null;

            LinkedHashSet<String> labels = new LinkedHashSet<>();
            for (JsonNode arr : List.of(
                    jobInfo.path("showSkills"),
                    jobInfo.path("skills"),
                    jobInfo.path("welfareList"),
                    brandInfo.path("welfareList"))) {
                if (arr != null && arr.isArray()) {
                    for (JsonNode s : arr) {
                        if (s != null && !isBlank(s.asText())) labels.add(s.asText().trim());
                    }
                }
            }
            String location = firstNonBlank(readText(jobInfo, "locationName"), readText(jobInfo, "cityName"));
            String district = readText(jobInfo, "areaDistrict");
            if (!isBlank(location) && !isBlank(district) && !location.contains(district)) {
                location = location + "·" + district;
            }
            return new FetchedJobDetail(
                    STATUS_SUCCESS,
                    "已拉取 Boss直聘 原岗 JD",
                    encryptId,
                    encryptUserId,
                    jobName,
                    firstNonBlank(readText(brandInfo, "brandName"), readText(brandInfo, "comName")),
                    readText(jobInfo, "salaryDesc"),
                    location,
                    readText(jobInfo, "experienceName"),
                    readText(jobInfo, "degreeName"),
                    readText(brandInfo, "industryName"),
                    readText(brandInfo, "scaleName"),
                    readText(brandInfo, "stageName"),
                    readText(jobInfo, "address"),
                    readText(bossInfo, "name"),
                    readText(bossInfo, "title"),
                    readText(bossInfo, "activeTimeDesc"),
                    jd,
                    labels.isEmpty() ? null : String.join(",", labels),
                    !isBlank(encryptId) ? ("https://www.zhipin.com/job_detail/" + encryptId + ".html") : fallbackUrl
            );
        } catch (Exception e) {
            log.debug("解析 Boss 单岗详情 JSON 失败: {}", e.getMessage());
            return null;
        }
    }

    public static FetchedJobDetail parseSingleJobDetailDom(
            String rawPlatform,
            Map<String, Object> dom,
            String targetUrl,
            String externalJobKey
    ) {
        String actualJobKey = detailJobKey(ScoringModels.normalizePlatform(rawPlatform), targetUrl);
        if (actualJobKey == null || (!isBlank(externalJobKey)
                && !isMatchingPlatformDetailKey(rawPlatform, externalJobKey, actualJobKey))) {
            return wrongJobPage();
        }
        if (dom == null || dom.isEmpty()) {
            return FetchedJobDetail.error("未能读取到岗位详情内容");
        }
        boolean notFound = Boolean.TRUE.equals(dom.get("notFound"));
        boolean closed = Boolean.TRUE.equals(dom.get("closed"));
        String jobName = strVal(dom.get("jobName"));
        String jd = strVal(dom.get("jobDescription"));
        if (notFound) {
            return FetchedJobDetail.linkInvalid("原平台链接已失效或页面不存在（404），未能确认停招，请前往原平台核对");
        }
        if (closed) {
            return FetchedJobDetail.closed(
                    "该岗位在原平台已关闭或下线，无法拉取 JD",
                    firstNonBlank(externalJobKey, actualJobKey),
                    targetUrl);
        }
        String jdPlainCheck = com.zeqi.application.util.JobTextSanitizer.cleanRichText(jd);
        if (isBlank(jdPlainCheck) || jdPlainCheck.matches("(?s)^(?:(?:职位描述|岗位职责)[\\s：:]*)+$")) {
            return FetchedJobDetail.error("原岗页面暂未提供有效的 JD 正文");
        }
        String companyMeta = strVal(dom.get("companyMeta"));
        String industry = strVal(dom.get("industry"));
        String scale = strVal(dom.get("companyScale"));
        String financing = strVal(dom.get("financingStage"));
        if (!isBlank(companyMeta)) {
            for (String part : companyMeta.split("\\|")) {
                String p = part.trim();
                if (p.isEmpty()) continue;
                if (p.contains("人") && isBlank(scale)) scale = p;
                else if ((p.contains("融资") || p.contains("上市") || p.contains("轮")) && isBlank(financing)) financing = p;
                else if (isBlank(industry)) industry = p;
            }
        }
        String loc = strVal(dom.get("location"));
        String exp = strVal(dom.get("experience"));
        String deg = strVal(dom.get("degree"));
        if (ScoringModels.PLATFORM_JOB51.equals(ScoringModels.normalizePlatform(rawPlatform))) {
            boolean locDirty = com.zeqi.worker.job51.Job51.isDirtyJobArea(loc);
            String rawMsg = firstNonBlank(strVal(dom.get("rawMsg")), loc);
            if (!isBlank(rawMsg) && (isBlank(loc) || isBlank(exp) || isBlank(deg) || locDirty)) {
                var parsed = com.zeqi.worker.job51.Job51.parseDetailMsgMeta(rawMsg);
                if (isBlank(loc) || locDirty) {
                    loc = !isBlank(parsed.area()) ? parsed.area() : (locDirty ? null : loc);
                }
                if (!isBlank(parsed.experience()) && isBlank(exp)) exp = parsed.experience();
                if (!isBlank(parsed.degree()) && isBlank(deg)) deg = parsed.degree();
            } else if (locDirty) {
                loc = null;
            }
        }
        return new FetchedJobDetail(
                STATUS_SUCCESS,
                "已拉取" + ScoringModels.platformLabel(rawPlatform) + "原岗 JD",
                firstNonBlank(externalJobKey, actualJobKey),
                null,
                jobName,
                strVal(dom.get("companyName")),
                strVal(dom.get("salary")),
                loc,
                exp,
                deg,
                industry,
                scale,
                financing,
                strVal(dom.get("companyAddress")),
                strVal(dom.get("hrName")),
                strVal(dom.get("hrPosition")),
                strVal(dom.get("hrActiveStatus")),
                jd,
                strVal(dom.get("jobLabels")),
                targetUrl
        );
    }

    // ==================== 1. Boss直聘只读同步 ====================

    private FetchedCommBatch fetchBossComm(Page page) {
        List<String> friendListPayloads = new CopyOnWriteArrayList<>();
        Set<String> interviewBossIds = Collections.synchronizedSet(new HashSet<>());
        java.util.concurrent.atomic.AtomicBoolean authoritativeInterviewSet = new java.util.concurrent.atomic.AtomicBoolean(false);

        page.onResponse((Response resp) -> {
            try {
                if (resp.status() != 200) return;
                String url = resp.url();
                if (!isAllowedDetailUrl(ScoringModels.PLATFORM_BOSS, url)) return;
                if (url.contains("/wapi/zprelation/friend/getGeekFriendList")) {
                    log.debug("Boss 后台临时页捕获好友列表接口: {}", DiagnosticLogSanitizer.stripUrlQuery(url));
                    captureListPayload(friendListPayloads, resp.text(), PlaywrightPlatformCommFetcher::bossFriendArray);
                } else if (url.contains("/wapi/zprelation/friend/geekFilterByLabel") && url.contains("labelId=4")) {
                    if (collectBossInterviewIds(resp.text(), interviewBossIds)) {
                        authoritativeInterviewSet.set(true);
                    }
                }
            } catch (Exception ignored) {}
        });

        page.navigate("https://www.zhipin.com/web/geek/chat", new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        waitUntil(page, () -> !friendListPayloads.isEmpty() || isBossLoginOrVerify(page), 8_000);
        FetchedCommBatch blocked = checkSyncPage(ScoringModels.PLATFORM_BOSS, page);
        if (blocked != null) return blocked;
        if (friendListPayloads.isEmpty()) return missingList(ScoringModels.PLATFORM_BOSS);

        // [PIT-09] 后台同步严禁点进聊天窗或拉取单会话历史（会立刻清未读并触发风控），仅只读拉取「有面试」标签集合与联系人列表最新一条摘要（2026-12-21 真机实证）
        BossInterviewLabelFetchResult labelResult = fetchBossInterviewLabelsInPage(page, interviewBossIds);
        if (labelResult.riskBatch() != null) {
            return labelResult.riskBatch();
        }
        if (labelResult.authoritative()) {
            authoritativeInterviewSet.set(true);
        }
        blocked = checkSyncPage(ScoringModels.PLATFORM_BOSS, page);
        if (blocked != null) return blocked;

        Map<String, FetchedCommItem> merged = new LinkedHashMap<>();
        for (String payload : friendListPayloads) {
            for (FetchedCommItem item : parseBossFriendListJson(payload, interviewBossIds)) {
                mergeItem(merged, item);
            }
        }
        if (merged.isEmpty() && !confirmedEmpty(friendListPayloads, PlaywrightPlatformCommFetcher::bossFriendArray)) {
            return missingList(ScoringModels.PLATFORM_BOSS);
        }
        int unreadTotal = merged.values().stream().mapToInt(FetchedCommItem::unreadCount).sum();
        return new FetchedCommBatch(ScoringModels.PLATFORM_BOSS, STATUS_SUCCESS,
                "Boss直聘同步成功", unreadTotal, new ArrayList<>(merged.values()), authoritativeInterviewSet.get());
    }

    public static List<FetchedCommItem> parseBossFriendListJson(String json, Set<String> interviewBossIds) {
        List<FetchedCommItem> out = new ArrayList<>();
        if (isBlank(json)) return out;
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode list = bossFriendArray(root);
            if (list == null) return out;

            Set<String> interviewSet = interviewBossIds != null ? interviewBossIds : Set.of();
            for (JsonNode item : list) {
                if (item == null || !item.isObject()) continue;
                String encryptJobId = readText(item, "encryptJobId");
                String encryptBossId = readText(item, "encryptBossId", "encryptUid");
                String threadKey = (!isBlank(encryptJobId) && !isBlank(encryptBossId))
                        ? (encryptJobId + ":" + encryptBossId)
                        : firstNonBlank(encryptJobId, !isBlank(encryptBossId) ? "boss:" + encryptBossId : null);
                if (isBlank(threadKey)) continue;

                String brandName = readText(item, "brandName", "companyName");
                String jobName = readText(item, "jobName", "positionName", "sourceTitle");
                String hrName = readText(item, "name", "bossName");
                String hrTitle = readText(item, "title", "bossTitle");
                int unread = Math.max(0, item.path("unreadMsgCount").asInt(0));
                long bossUid = item.path("uid").asLong(0L);

                JsonNode lastInfo = item.path("lastMessageInfo");
                String preview = firstNonBlank(readText(lastInfo, "showText"), readText(item, "lastMsg"));
                long fromId = lastInfo.path("fromId").asLong(0L);
                boolean senderKnown = bossUid > 0 && fromId > 0;
                boolean confirmedFromHr = senderKnown && fromId == bossUid;
                boolean fromHr = senderKnown ? confirmedFromHr : unread > 0;
                long tsMs = lastInfo.path("msgTime").asLong(0L);
                if (tsMs <= 0) tsMs = item.path("lastTS").asLong(0L);
                LocalDateTime activityAt = epochToDateTime(tsMs);
                String activityLabel = firstNonBlank(readText(item, "lastTime"),
                        activityAt != null ? activityAt.format(FLEX_DT_MIN) : null);

                boolean filtered = item.path("filtered").asBoolean(false) || item.path("isFiltered").asBoolean(false);
                int lastMsgType = lastInfo.path("type").asInt(0);
                boolean rejected = filtered || (confirmedFromHr && isRejectedProgress(preview));
                boolean officialInterview = interviewSet.contains(threadKey)
                        || (!isBlank(encryptBossId) && interviewSet.contains(encryptBossId));
                // 仅认 Boss 官方「有面试」标签集合或 HR 发出的结构化面试卡片消息（type == 8），严禁凭普通聊天正文关键词推定面试
                boolean structuredInterviewMsg = confirmedFromHr && lastMsgType == 8 && !isRejectedProgress(preview);
                boolean interview = !rejected && (officialInterview || structuredInterviewMsg);
                String interviewEvidence = !interview ? null
                        : (structuredInterviewMsg
                        ? PlatformCommSyncService.EVIDENCE_STRUCTURED_CARD
                        : PlatformCommSyncService.EVIDENCE_OFFICIAL_LABEL);
                String interviewEventKey = (interview && structuredInterviewMsg)
                        ? PlatformCommSyncService.buildInterviewEventKey(
                                "boss-card", activityAt != null ? activityAt.toString() : activityLabel, preview)
                        : null;
                LocalDateTime interviewEventAt = interviewEventKey != null ? activityAt : null;
                String cardType = detectReadOnlyCardType(preview, confirmedFromHr ? lastMsgType : 0, interview, fromHr);

                String commStatus;
                if (rejected) {
                    commStatus = PlatformCommSyncService.COMM_REJECTED;
                } else if (interview) {
                    commStatus = PlatformCommSyncService.COMM_INTERVIEW_INVITED;
                } else if (unread > 0 || fromHr) {
                    commStatus = PlatformCommSyncService.COMM_REPLIED;
                } else {
                    commStatus = PlatformCommSyncService.COMM_APPLIED;
                }

                // [PIT-10] Boss 无岗纯聊天会话使用 `/web/geek/chat?id=<encryptBossId>` 深链直达具体会话，严禁拼入 encryptJobId（2026-12-24 真机实证）
                String bossDetailUrl = !isBlank(encryptJobId)
                        ? ("https://www.zhipin.com/job_detail/" + encryptJobId.trim() + ".html")
                        : PlatformCommSyncService.buildBossChatUrl(encryptBossId);

                out.add(new FetchedCommItem(
                        ScoringModels.PLATFORM_BOSS,
                        threadKey,
                        encryptJobId,
                        brandName,
                        jobName,
                        readText(item, "salaryDesc", "salary"),
                        hrName,
                        hrTitle,
                        commStatus,
                        PlatformCommSyncService.commStatusLabel(commStatus),
                        unread,
                        preview,
                        fromHr,
                        activityAt,
                        activityLabel,
                        bossDetailUrl,
                        "BOSS_FRIEND_LIST",
                        cardType
                ).withInterviewSignal(interviewEvidence, interviewEventKey, interviewEventAt));
            }
        } catch (Exception e) {
            log.debug("解析 Boss 联系人列表 JSON 失败: {}", e.getMessage());
        }
        return out;
    }

    public static boolean collectBossInterviewIds(String json, Set<String> sink) {
        if (isBlank(json) || sink == null) return false;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root.path("code").asInt(-1) != 0) return false;
            JsonNode data = root.path("zpData");
            JsonNode list = data.path("friendList");
            if (!list.isArray()) list = data.path("result");
            if (!list.isArray()) return false;
            boolean complete = !isTruthyFlag(data.path("hasMore"))
                    && !isTruthyFlag(data.path("more"))
                    && data.path("page").asInt(1) <= 1;
            int totalCount = data.path("totalCount").asInt(-1);
            if (totalCount < 0) totalCount = data.path("total").asInt(-1);
            if (totalCount > list.size()) {
                complete = false;
            }
            for (JsonNode n : list) {
                if (n == null || !n.isObject()) {
                    complete = false;
                    continue;
                }
                String id = readText(n, "encryptBossId", "encryptUid");
                String jobId = readText(n, "encryptJobId");
                if (id == null) {
                    complete = false;
                    continue;
                }
                sink.add(jobId != null ? jobId + ":" + id : id);
            }
            return complete;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isTruthyFlag(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return false;
        if (node.isBoolean()) return node.asBoolean(false);
        if (node.isNumber()) return node.asInt(0) != 0;
        String text = node.asText("").trim();
        return "true".equalsIgnoreCase(text) || "1".equals(text);
    }

    // ==================== 2. 智联招聘只读同步 ====================

    private FetchedCommBatch fetchZhilianComm(Page page) {
        List<String> feedbackPayloads = new CopyOnWriteArrayList<>();
        List<String> interviewPayloads = new CopyOnWriteArrayList<>();
        List<String> talkPayloads = new CopyOnWriteArrayList<>();
        List<ZhilianFeedbackDomHint> domHints = new ArrayList<>();
        AtomicInteger reportedUnread = new AtomicInteger(-1);

        page.onResponse((Response resp) -> {
            try {
                if (resp.status() != 200) return;
                String url = resp.url();
                if (!isAllowedDetailUrl(ScoringModels.PLATFORM_ZHILIAN, url)) return;
                if (url.contains("/schedule/feedback")) {
                    captureListPayload(feedbackPayloads, resp.text(), PlaywrightPlatformCommFetcher::zhilianListArray);
                } else if (url.contains("listInterview") || url.contains("/interview/list") || url.contains("/schedule/interview")) {
                    captureListPayload(interviewPayloads, resp.text(), PlaywrightPlatformCommFetcher::zhilianInterviewArray);
                } else if (url.contains("/imV2/getTalkList")) {
                    captureListPayload(talkPayloads, resp.text(), PlaywrightPlatformCommFetcher::zhilianListArray);
                } else if (url.contains("/feedback/notify/countUnread")) {
                    int cnt = readZhilianUnreadCount(resp.text());
                    if (cnt >= 0) reportedUnread.set(cnt);
                }
            } catch (Exception ignored) {}
        });

        page.navigate("https://i.zhaopin.com/schedule", new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        waitUntil(page, () -> !feedbackPayloads.isEmpty() || isZhilianLoginOrVerify(page), 6_000);
        FetchedCommBatch blocked = checkSyncPage(ScoringModels.PLATFORM_ZHILIAN, page);
        if (blocked != null) {
            recordZhilianCommSyncDiag(blocked.status(), feedbackPayloads.size(), "BLOCKED_ON_SCHEDULE", 0, 0, 0, 0, 0);
            return blocked;
        }

        int initialFeedbackBatches = feedbackPayloads.size();
        collectZhilianScheduleDomHints(page, domHints);
        List<String> tabTrace = new ArrayList<>();
        blocked = readMoreZhilianFeedback(page, feedbackPayloads, initialFeedbackBatches, domHints);
        if (blocked != null) return blocked;
        // 智联「求职进展」按状态分栏（默认仅拉取 status=send 投递成功），顺手只读切换「被查看 / 有意向 / 不合适」以补全已流转的投递反馈
        for (String statusTab : List.of("被查看", "有意向", "不合适")) {
            try {
                int before = feedbackPayloads.size();
                var tab = page.locator(
                        ".scheduletab li a:has-text('" + statusTab + "'), .st li a:has-text('" + statusTab + "'), " +
                        ".scheduletab :is(button, span, li):has-text('" + statusTab + "'), " +
                        "[role='tab']:has-text('" + statusTab + "')"
                ).first();
                if (tab.count() > 0 && tab.isVisible()) {
                    tab.click(new com.microsoft.playwright.Locator.ClickOptions().setTimeout(2_000));
                    waitUntil(page, () -> feedbackPayloads.size() > before || isZhilianLoginOrVerify(page), 2_000);
                    int received = feedbackPayloads.size() - before;
                    if (received > 0) {
                        collectZhilianScheduleDomHints(page, domHints);
                        blocked = readMoreZhilianFeedback(page, feedbackPayloads, received, domHints);
                        if (blocked != null) return blocked;
                    }
                    tabTrace.add(statusTab + ":" + (received > 0 ? feedbackPayloads.size() - before : "noResp"));
                } else {
                    tabTrace.add(statusTab + ":missing");
                }
            } catch (Exception ignored) {
                tabTrace.add(statusTab + ":err");
            }
            blocked = checkSyncPage(ScoringModels.PLATFORM_ZHILIAN, page);
            if (blocked != null) {
                recordZhilianCommSyncDiag(blocked.status(), initialFeedbackBatches, String.join(",", tabTrace),
                        feedbackPayloads.size(), 0, 0, 0, 0);
                return blocked;
            }
        }

        // 只读访问消息页列表（绝不点击任何会话项）
        try {
            page.navigate("https://i.zhaopin.com/im", new Page.NavigateOptions()
                    .setTimeout(20_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            waitUntil(page, () -> !talkPayloads.isEmpty() || isZhilianLoginOrVerify(page), 5_000);
        } catch (Exception ignored) {}

        blocked = checkSyncPage(ScoringModels.PLATFORM_ZHILIAN, page);
        if (blocked != null) return blocked;

        // 现网智联面试邀请入口已迁移至 /schedule?component=interview（原 /interview 已下线返回 404 Not Found）
        if (interviewPayloads.isEmpty()) {
            try {
                page.navigate("https://i.zhaopin.com/schedule?component=interview", new Page.NavigateOptions()
                        .setTimeout(15_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                waitUntil(page, () -> !interviewPayloads.isEmpty() || isZhilianLoginOrVerify(page), 4_000);
            } catch (Exception ignored) {}
            blocked = checkSyncPage(ScoringModels.PLATFORM_ZHILIAN, page);
            if (blocked != null) return blocked;
        }

        Map<String, FetchedCommItem> merged = new LinkedHashMap<>();
        boolean anyNonEmptyUnparsed = false;
        int feedbackItemsCount = 0;
        int talkDeliveredCount = 0;
        int talkChatOnlyCount = 0;
        for (String payload : feedbackPayloads) {
            List<FetchedCommItem> parsed = parseZhilianFeedbackJson(payload);
            feedbackItemsCount += parsed.size();
            if (parsed.isEmpty() && hasNonEmptyListPayload(payload, PlaywrightPlatformCommFetcher::zhilianListArray)) {
                anyNonEmptyUnparsed = true;
            }
            for (FetchedCommItem item : parsed) {
                mergeItem(merged, item);
            }
        }
        for (String payload : talkPayloads) {
            List<FetchedCommItem> parsed = parseZhilianTalkListJson(payload);
            if (parsed.isEmpty() && hasNonEmptyListPayload(payload, PlaywrightPlatformCommFetcher::zhilianListArray)) {
                anyNonEmptyUnparsed = true;
            }
            for (FetchedCommItem item : parsed) {
                if ("ZHILIAN_IM_DELIVERED".equals(item.rawSource())) {
                    talkDeliveredCount++;
                } else {
                    talkChatOnlyCount++;
                }
                mergeItem(merged, item);
            }
        }
        for (String payload : interviewPayloads) {
            List<FetchedCommItem> parsed = parseZhilianInterviewJson(payload);
            if (parsed.isEmpty() && hasNonEmptyListPayload(payload, PlaywrightPlatformCommFetcher::zhilianInterviewArray)) {
                anyNonEmptyUnparsed = true;
            }
            for (FetchedCommItem item : parsed) {
                mergeItem(merged, item);
            }
        }
        // 任一来源返回非空数组但解析不出记录时绝不让其他来源的空列表掩盖失败，保留上次同步结果并跳过成功冷却
        if (anyNonEmptyUnparsed) {
            recordZhilianCommSyncDiag("UNPARSED", initialFeedbackBatches, String.join(",", tabTrace),
                    feedbackItemsCount, talkDeliveredCount, talkChatOnlyCount, interviewPayloads.size(), merged.size());
            return missingList(ScoringModels.PLATFORM_ZHILIAN);
        }
        boolean feedbackOrTalkEmpty = confirmedEmpty(feedbackPayloads, PlaywrightPlatformCommFetcher::zhilianListArray)
                || confirmedEmpty(talkPayloads, PlaywrightPlatformCommFetcher::zhilianListArray);
        if (merged.isEmpty() && !feedbackOrTalkEmpty) {
            recordZhilianCommSyncDiag("MISSING_LIST", initialFeedbackBatches, String.join(",", tabTrace),
                    feedbackItemsCount, talkDeliveredCount, talkChatOnlyCount, interviewPayloads.size(), 0);
            return missingList(ScoringModels.PLATFORM_ZHILIAN);
        }
        reconcileZhilianFeedbackWithDomHints(merged, domHints);
        reconcileZhilianFeedback(merged);
        recordZhilianCommSyncDiag(STATUS_SUCCESS, initialFeedbackBatches, String.join(",", tabTrace),
                feedbackItemsCount, talkDeliveredCount, talkChatOnlyCount, interviewPayloads.size(), merged.size());
        int unreadSum = merged.values().stream().mapToInt(FetchedCommItem::unreadCount).sum();
        return new FetchedCommBatch(ScoringModels.PLATFORM_ZHILIAN, STATUS_SUCCESS,
                "智联招聘同步成功", reportedUnread.get() >= 0 ? reportedUnread.get() : unreadSum, new ArrayList<>(merged.values()));
    }

    public record ZhilianFeedbackDomHint(String jobNumber, String jobName, String companyName, String jobUrl) {}

    // [PIT-03] 智联反馈行必须锚定 .ji-item 整行容器，禁止用 [class*="ji-item"] 做 closest（会先命中职位链接自身漏抓公司名）（2026-12-20 真机实证）
    public static void collectZhilianScheduleDomHints(Page page, List<ZhilianFeedbackDomHint> sink) {
        if (page == null || sink == null) return;
        try {
            Object raw = page.evaluate("""
                () => {
                  const out = [];
                  const seen = new Set();
                  const exclude = 'aside, [role="complementary"], [class*="recommend" i], [class*="similar" i], '
                    + '[class*="related" i], [class*="guess" i], [hidden], [aria-hidden="true"]';
                  const rowSelector = '.ji-item, .schedule-item, .feedback-item, .delivery-item';
                  const anchors = document.querySelectorAll(
                    '.ji-item-info-jobName[href], .ji-item-info-jobName a[href], '
                    + '.ji-item a[href*="/jobdetail/"], .ji-item a[href*="jobs.zhaopin.com/"], '
                    + '.schedule-item a[href*="/jobdetail/"], .schedule-item a[href*="jobs.zhaopin.com/"], '
                    + '.feedback-item a[href*="/jobdetail/"], .feedback-item a[href*="jobs.zhaopin.com/"], '
                    + '.delivery-item a[href*="/jobdetail/"], .delivery-item a[href*="jobs.zhaopin.com/"]'
                  );
                  for (const a of anchors) {
                    if (a.closest(exclude)) continue;
                    const card = a.closest(rowSelector);
                    if (!card || card.closest(exclude)) continue;
                    const href = a.href || a.getAttribute('href') || '';
                    if (!href || seen.has(href)) continue;
                    const compEl = card.querySelector('.ji-item-info-companyName, a[href*="company.zhaopin.com"], [class*="companyName" i]');
                    const jobName = (a.innerText || a.textContent || '').trim();
                    const companyName = compEl ? (compEl.innerText || compEl.textContent || '').trim() : '';
                    seen.add(href);
                    out.push({ href, jobName, companyName });
                    if (out.length >= 200) break;
                  }
                  return out;
                }
                """);
            if (!(raw instanceof List<?> rows)) return;
            for (Object row : rows) {
                if (!(row instanceof Map<?, ?> m)) continue;
                String href = strVal(m.get("href"));
                String fullNumber = ZhilianJobKey.extractDetailNumberFromUrl(href);
                if (fullNumber == null) continue;
                String canonicalUrl = ZhilianJobKey.canonicalDetailUrl(fullNumber);
                sink.add(new ZhilianFeedbackDomHint(
                        fullNumber,
                        strVal(m.get("jobName")),
                        strVal(m.get("companyName")),
                        canonicalUrl != null ? canonicalUrl : href
                ));
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 智联求职进展页面 DOM 卡片（.ji-item-info-jobName / .ji-item-info-companyName）直接包含完整 CC/CCL…J… 职位链接与公司名，
     * 优先用于将仅含纯数字 jobId 的投递反馈原地升级为完整编号与合法详情链接。
     */
    public static void reconcileZhilianFeedbackWithDomHints(
            Map<String, FetchedCommItem> items,
            List<ZhilianFeedbackDomHint> hints
    ) {
        if (items == null || items.isEmpty() || hints == null || hints.isEmpty()) return;
        Map<String, Map<String, ZhilianFeedbackDomHint>> byNumber = new HashMap<>();
        for (ZhilianFeedbackDomHint hint : hints) {
            if (hint == null || !ZhilianJobKey.isValidDetailJobNumber(hint.jobNumber())) continue;
            String suffix = ZhilianJobKey.extractNumericSuffix(hint.jobNumber());
            if (suffix == null) continue;
            byNumber.computeIfAbsent(suffix, ignored -> new LinkedHashMap<>())
                    .putIfAbsent(hint.jobNumber().trim(), hint);
        }
        List<String> numericKeys = new ArrayList<>();
        for (Map.Entry<String, FetchedCommItem> entry : items.entrySet()) {
            FetchedCommItem fb = entry.getValue();
            if (fb != null && "ZHILIAN_FEEDBACK".equals(fb.rawSource())
                    && ZhilianJobKey.isNumericOnlyJobId(fb.externalJobKey())
                    && entry.getKey().equals(fb.externalJobKey())) {
                numericKeys.add(entry.getKey());
            }
        }
        for (String number : numericKeys) {
            FetchedCommItem feedback = items.get(number);
            if (feedback == null || isBlank(feedback.jobName())) continue;
            Map<String, ZhilianFeedbackDomHint> candidates = byNumber.get(number);
            if (candidates == null || candidates.size() != 1) continue;
            ZhilianFeedbackDomHint hint = candidates.values().iterator().next();
            if (!isBlank(hint.jobName()) && !feedback.jobName().trim().equalsIgnoreCase(hint.jobName().trim())) {
                continue;
            }
            if (!isBlank(feedback.companyName()) && !isBlank(hint.companyName())
                    && !feedback.companyName().trim().equalsIgnoreCase(hint.companyName().trim())) {
                continue;
            }
            String fullKey = hint.jobNumber().trim();
            String fullUrl = firstNonBlank(ZhilianJobKey.canonicalDetailUrl(fullKey), hint.jobUrl(), feedback.externalUrl());
            items.remove(number);
            mergeItem(items, new FetchedCommItem(
                    feedback.platform(), fullKey, fullKey,
                    firstNonBlank(feedback.companyName(), hint.companyName()),
                    feedback.jobName(), feedback.salaryText(),
                    feedback.hrName(), feedback.hrTitle(), feedback.commStatus(), feedback.commStatusLabel(),
                    feedback.unreadCount(), feedback.lastMessagePreview(), feedback.lastMessageFromHr(),
                    feedback.lastActivityAt(), feedback.lastActivityLabel(),
                    fullUrl, feedback.rawSource(), feedback.cardType(),
                    feedback.deliveryEventId(), feedback.numericReconcileOrigin(),
                    feedback.interviewEvidence(), feedback.interviewEventKey(), feedback.interviewEventAt(),
                    feedback.hasImChat()));
        }
    }

    /**
     * 同一职位在投递反馈中可能只有数字 jobId，在会话中则为 CC…J + jobId。
     * 仅用本批唯一且职位信息一致的完整编号补齐反馈。投递证据始终来自反馈。
     */
    private static void reconcileZhilianFeedback(Map<String, FetchedCommItem> items) {
        Map<String, List<FetchedCommItem>> byNumber = new HashMap<>();
        for (FetchedCommItem item : items.values()) {
            if (!ZhilianJobKey.isValidDetailJobNumber(item.externalJobKey())) continue;
            String suffix = ZhilianJobKey.extractNumericSuffix(item.externalJobKey());
            if (suffix != null) {
                byNumber.computeIfAbsent(suffix, ignored -> new ArrayList<>()).add(item);
            }
        }
        byNumber.forEach((number, candidates) -> {
            if (candidates.size() != 1) return;
            FetchedCommItem feedback = items.get(number);
            if (feedback == null || !"ZHILIAN_FEEDBACK".equals(feedback.rawSource())
                    || !number.equals(feedback.externalJobKey()) || isBlank(feedback.jobName())) return;
            FetchedCommItem full = candidates.getFirst();
            if (!feedback.jobName().equals(full.jobName())
                    || (!isBlank(feedback.companyName()) && !isBlank(full.companyName())
                    && !feedback.companyName().equals(full.companyName()))) return;
            String key = full.externalJobKey().trim();
            if (!key.equals(full.externalThreadKey())) return;
            String detailUrl = firstNonBlank(ZhilianJobKey.canonicalDetailUrl(key), "https://i.zhaopin.com/schedule");
            items.remove(number);
            mergeItem(items, new FetchedCommItem(
                    feedback.platform(), key, key,
                    firstNonBlank(feedback.companyName(), full.companyName()),
                    feedback.jobName(), feedback.salaryText(),
                    feedback.hrName(), feedback.hrTitle(), feedback.commStatus(), feedback.commStatusLabel(),
                    feedback.unreadCount(), feedback.lastMessagePreview(), feedback.lastMessageFromHr(),
                    feedback.lastActivityAt(), feedback.lastActivityLabel(),
                    detailUrl, feedback.rawSource(), feedback.cardType(),
                    feedback.deliveryEventId(), feedback.numericReconcileOrigin(),
                    feedback.interviewEvidence(), feedback.interviewEventKey(), feedback.interviewEventAt(),
                    feedback.hasImChat()));
            FetchedCommItem mergedItem = items.get(key);
            if (mergedItem != null) {
                items.put(key, mergedItem.withNumericReconcileOrigin(
                        new PlatformCommFetcher.NumericReconcileOrigin(feedback, full)));
            }
        });
    }

    // 每个分栏最多三页。仅在进展区操作明确的下一页，重复页、未收到列表和验证页立即停止。
    private FetchedCommBatch readMoreZhilianFeedback(
            Page page, List<String> payloads, int received, List<ZhilianFeedbackDomHint> domHints
    ) {
        if (received <= 0 || payloads.isEmpty()) return null;
        for (int n = 1; n < 3; n++) {
            FetchedCommBatch blocked = checkSyncPage(ScoringModels.PLATFORM_ZHILIAN, page);
            if (blocked != null) return blocked;
            try {
                String last = payloads.getLast();
                if (!hasNonEmptyListPayload(last, PlaywrightPlatformCommFetcher::zhilianListArray)) break;
                var next = page.locator(":is(.schedule, .schedule-content, .schedule-list, .feedback-list, "
                        + ".scheduletab ~ div, main) :is(.pagination, .el-pagination, .soupager, .page-box, .a-pagination) "
                        + ":is(button.btn-next, a.next, button.next, [aria-label='下一页'], a:text-is('下一页'), button:text-is('下一页'))"
                        + ":visible:not(:disabled, [aria-disabled='true'], [class*='disabled'], [class*='disabled'] *)");
                if (next.count() != 1 || !next.isEnabled(new com.microsoft.playwright.Locator.IsEnabledOptions().setTimeout(800))) break;
                int before = payloads.size();
                next.click(new com.microsoft.playwright.Locator.ClickOptions().setTimeout(1500));
                waitUntil(page, () -> payloads.size() > before || isZhilianLoginOrVerify(page), 2000);
                blocked = checkSyncPage(ScoringModels.PLATFORM_ZHILIAN, page);
                if (blocked != null) return blocked;
                if (payloads.size() == before || last.equals(payloads.getLast())) break;
                collectZhilianScheduleDomHints(page, domHints);
            } catch (RuntimeException unavailable) {
                break;
            }
        }
        return checkSyncPage(ScoringModels.PLATFORM_ZHILIAN, page);
    }

    private void recordZhilianCommSyncDiag(
            String status,
            int initialFeedbackBatches,
            String tabTrace,
            int feedbackItems,
            int talkDelivered,
            int talkChatOnly,
            int interviewBatches,
            int mergedCount
    ) {
        if (diagnosticsService == null) return;
        if (!diagnosticsService.isDetailedEnabled()) {
            diagnosticsService.recordBasicFailure("zhilian", BrowserDiagnosticsService.CAT_COMM_SYNC_DIAG,
                    "ZHILIAN_COMM_SYNC_" + status);
            return;
        }
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("status", status);
            meta.put("initialFeedbackBatches", initialFeedbackBatches);
            meta.put("tabs", tabTrace);
            meta.put("feedbackItems", feedbackItems);
            meta.put("talkDelivered", talkDelivered);
            meta.put("talkChatOnly", talkChatOnly);
            meta.put("interviewBatches", interviewBatches);
            meta.put("mergedCount", mergedCount);
            String level = STATUS_SUCCESS.equals(status) ? "INFO" : "WARN";
            diagnosticsService.record("zhilian", BrowserDiagnosticsService.CAT_COMM_SYNC_DIAG, level,
                    "ZHILIAN_COMM_SYNC_" + status,
                    "智联进展同步诊断: " + status + "（feedback=" + feedbackItems
                            + ", imDelivered=" + talkDelivered + ", imChatOnly=" + talkChatOnly
                            + ", merged=" + mergedCount + "）",
                    meta);
        } catch (Exception ignored) {
        }
    }

    private static String extractZhilianJsonJobNumber(JsonNode item) {
        if (item == null || !item.isObject()) return null;
        for (String urlField : new String[]{"positionUrl", "positionDetailUrl", "jobUrl", "detailUrl", "url"}) {
            String rawUrl = readText(item, urlField);
            String extracted = ZhilianJobKey.extractDetailNumberFromUrl(rawUrl);
            if (extracted != null) return extracted;
        }
        for (String codeField : new String[]{"jobNumber", "positionNumber", "positionCode", "number"}) {
            String candidate = readText(item, codeField);
            if (ZhilianJobKey.isValidDetailJobNumber(candidate)) return candidate.trim();
        }
        return readText(item, "jobNumber", "positionNumber", "positionCode", "number", "jobId");
    }

    private static String readZhilianCompanyName(JsonNode item) {
        String direct = readText(item, "companyName", "orgName", "corpName");
        if (!isBlank(direct)) return direct;
        JsonNode comp = item.path("company");
        if (comp.isObject()) {
            return readText(comp, "name", "companyName", "orgName");
        }
        return null;
    }

    public static List<FetchedCommItem> parseZhilianFeedbackJson(String json) {
        List<FetchedCommItem> out = new ArrayList<>();
        if (isBlank(json)) return out;
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode list = zhilianListArray(root);
            if (list == null) return out;
            for (JsonNode item : list) {
                if (item == null || !item.isObject()) continue;
                String jobNumber = extractZhilianJsonJobNumber(item);
                String companyName = readZhilianCompanyName(item);
                String jobName = readText(item, "jobName", "positionName", "title");
                String threadKey = firstNonBlank(jobNumber, buildSyntheticKey("zl", companyName, jobName));
                if (isBlank(threadKey)) continue;

                String statusText = readText(item, "feedbackStatusName", "statusName", "stateText", "feedbackStatus", "status");
                String commStatus = classifyZhilianFeedbackStatus(statusText);
                String timeText = readText(item, "updateTime", "feedbackTime", "deliveryTime", "createTime");
                LocalDateTime activityAt = parseFlexibleDateTime(timeText);
                String jobUrl = firstNonBlank(
                        ZhilianJobKey.canonicalDetailUrl(jobNumber),
                        "https://i.zhaopin.com/schedule");

                out.add(new FetchedCommItem(
                        ScoringModels.PLATFORM_ZHILIAN,
                        threadKey,
                        jobNumber,
                        companyName,
                        jobName,
                        readText(item, "salary60", "salary"),
                        readText(item, "hrName", "staffName"),
                        readText(item, "hrTitle", "hrJob"),
                        commStatus,
                        firstNonBlank(statusText, PlatformCommSyncService.commStatusLabel(commStatus)),
                        0,
                        firstNonBlank(readText(item, "feedbackContent", "remark", "latestMsg"), statusText),
                        PlatformCommSyncService.isStrongProgress(commStatus),
                        activityAt,
                        timeText,
                        jobUrl,
                        "ZHILIAN_FEEDBACK"
                ).withInterviewEvidence(PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(commStatus)
                        ? PlatformCommSyncService.EVIDENCE_OFFICIAL_LABEL : null));
            }
        } catch (Exception e) {
            log.debug("解析智联投递反馈 JSON 失败: {}", e.getMessage());
        }
        return out;
    }

    public static List<FetchedCommItem> parseZhilianInterviewJson(String json) {
        List<FetchedCommItem> out = new ArrayList<>();
        if (isBlank(json)) return out;
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode list = zhilianInterviewArray(root);
            if (list == null) return out;
            for (JsonNode item : list) {
                if (item == null || !item.isObject()) continue;
                String jobNumber = extractZhilianJsonJobNumber(item);
                String companyName = readZhilianCompanyName(item);
                String jobName = readText(item, "jobName", "positionName", "title");
                String threadKey = firstNonBlank(jobNumber, readText(item, "interviewId", "id"),
                        buildSyntheticKey("zl-iv", companyName, jobName));
                if (isBlank(threadKey)) continue;

                String interviewId = readText(item, "interviewId", "id");
                String interviewTime = readText(item, "interviewTime", "startTime", "interviewDate");
                String addr = readText(item, "interviewAddress", "address");
                String statusText = readText(item, "interviewStatusName", "statusName", "stateText");
                boolean rejected = isRejectedProgress(statusText);
                String updatedTime = readText(item, "updateTime", "createTime", "inviteTime");
                LocalDateTime parsedUpdatedAt = parseFlexibleDateTime(updatedTime);
                // 事件更新时间严格只取接口自身的 updateTime/createTime/inviteTime，绝不用面试举行时间（interviewTime）顶替，
                // 避免面试改期提前（如 11-10 改至 11-09）被误判为乱序旧通知而漏提醒。
                LocalDateTime eventAt = parsedUpdatedAt;
                String eventKey = rejected ? null
                        : PlatformCommSyncService.buildInterviewEventKey(
                                "zl-iv", firstNonBlank(interviewId, threadKey), interviewTime, updatedTime);
                String preview = (rejected ? statusText : "面试邀请")
                        + (!isBlank(interviewTime) ? " · 时间：" + interviewTime : "")
                        + (!isBlank(addr) ? " · 地点：" + addr : "");
                String interviewJobUrl = firstNonBlank(
                        ZhilianJobKey.canonicalDetailUrl(jobNumber),
                        "https://i.zhaopin.com/schedule?component=interview");
                out.add(new FetchedCommItem(
                        ScoringModels.PLATFORM_ZHILIAN,
                        threadKey,
                        jobNumber,
                        companyName,
                        jobName,
                        readText(item, "salary60", "salary"),
                        readText(item, "hrName", "contactName"),
                        readText(item, "hrTitle"),
                        rejected ? PlatformCommSyncService.COMM_REJECTED : PlatformCommSyncService.COMM_INTERVIEW_INVITED,
                        rejected ? statusText : "邀面试",
                        0,
                        preview,
                        true,
                        parsedUpdatedAt,
                        updatedTime,
                        interviewJobUrl,
                        "ZHILIAN_INTERVIEW",
                        rejected ? PlatformCommSyncService.CARD_NONE : PlatformCommSyncService.CARD_INTERVIEW_CARD
                ).withInterviewSignal(
                        rejected ? null : PlatformCommSyncService.EVIDENCE_OFFICIAL_LABEL,
                        eventKey,
                        eventAt
                ));
            }
        } catch (Exception e) {
            log.debug("解析智联面试邀请 JSON 失败: {}", e.getMessage());
        }
        return out;
    }

    public static List<FetchedCommItem> parseZhilianTalkListJson(String json) {
        List<FetchedCommItem> out = new ArrayList<>();
        if (isBlank(json)) return out;
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode list = zhilianListArray(root);
            if (list == null) return out;
            for (JsonNode item : list) {
                if (item == null || !item.isObject()) continue;
                String jobNumber = extractZhilianJsonJobNumber(item);
                String talkId = readText(item, "talkId", "sessionId", "sessionid", "chatId", "id");
                String companyName = readZhilianCompanyName(item);
                String jobName = readText(item, "jobName", "positionName", "jobTitle");
                String threadKey = firstNonBlank(jobNumber, talkId, buildSyntheticKey("zl-im", companyName, jobName));
                if (isBlank(threadKey)) continue;

                int unread = Math.max(0, item.path("unreadCount").asInt(item.path("unReadCount").asInt(0)));
                String preview = readText(item, "lastMsg", "lastMessage", "msgContent", "content", "text");
                String preTitle = readText(item, "lastSentencePreTitle");
                String senderRole = readText(item, "lastSenderRole", "fromRole");
                boolean confirmedFromHr;
                boolean fromHr;
                if (senderRole != null) {
                    confirmedFromHr = "HR".equalsIgnoreCase(senderRole);
                    fromHr = confirmedFromHr;
                } else if (item.path("isHrLast").isBoolean()) {
                    confirmedFromHr = item.path("isHrLast").asBoolean(false);
                    fromHr = confirmedFromHr;
                } else if (item.path("senderType").isNumber()) {
                    confirmedFromHr = item.path("senderType").asInt(0) == 1;
                    fromHr = confirmedFromHr;
                } else {
                    confirmedFromHr = false;
                    fromHr = unread > 0;
                }
                // 区分“当前消息本身为结构化面试标签”与“会话级常驻面试布尔标记（showInterviewInviteStatus / todayInterview）”
                // 常驻标记归为 OFFICIAL_LABEL，不生成新面试事件指纹，避免 HR 发普通文字反复重亮提醒
                boolean structuredPreTitleMsg = fromHr && !isBlank(preTitle) && isStructuredInterviewStatusTag(preTitle);
                boolean persistentInterviewFlag = item.path("showInterviewInviteStatus").asBoolean(false)
                        || item.path("todayInterview").asBoolean(false);
                boolean hasInterviewSignal = persistentInterviewFlag || structuredPreTitleMsg;
                boolean rejectedFlag = item.path("inappropriateC").asBoolean(false);
                String commStatus;
                if (rejectedFlag) {
                    commStatus = PlatformCommSyncService.COMM_REJECTED;
                } else if (hasInterviewSignal) {
                    commStatus = PlatformCommSyncService.COMM_INTERVIEW_INVITED;
                } else {
                    commStatus = progressFromChatMessage(preview, fromHr, confirmedFromHr);
                }

                String timeText = readText(item, "lastMsgTime", "updateTime", "sendTime");
                LocalDateTime activityAt = item.path("lastMsgTime").isNumber()
                        ? epochToDateTime(item.path("lastMsgTime").asLong(0L))
                        : (item.path("sendTime").isNumber()
                        ? epochToDateTime(item.path("sendTime").asLong(0L))
                        : parseFlexibleDateTime(timeText));

                // 智联服务端 jobResumeId > 0 表示该会话已产生真实投递记录，0 仅为先聊聊/HR 主动打招呼（保守判定，防误标已投）
                boolean hasDeliveredResumeRecord = item.path("jobResumeId").asLong(0L) > 0L;
                String interviewEvidence = !PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(commStatus) ? null
                        : (structuredPreTitleMsg
                        ? PlatformCommSyncService.EVIDENCE_STRUCTURED_CARD
                        : PlatformCommSyncService.EVIDENCE_OFFICIAL_LABEL);
                String interviewEventKey = (PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(commStatus) && structuredPreTitleMsg)
                        ? PlatformCommSyncService.buildInterviewEventKey(
                                "zl-im", activityAt != null ? activityAt.toString() : timeText, preTitle, preview)
                        : null;
                LocalDateTime interviewEventAt = interviewEventKey != null ? activityAt : null;

                out.add(new FetchedCommItem(
                        ScoringModels.PLATFORM_ZHILIAN,
                        threadKey,
                        jobNumber,
                        companyName,
                        jobName,
                        readText(item, "salary60", "salary"),
                        readText(item, "hrName", "staffName", "targetName"),
                        readText(item, "hrJob", "hrTitle", "staffJob"),
                        commStatus,
                        PlatformCommSyncService.commStatusLabel(commStatus),
                        unread,
                        preview,
                        fromHr,
                        activityAt,
                        firstNonBlank(timeText, activityAt != null ? activityAt.format(FLEX_DT_MIN) : null),
                        "https://i.zhaopin.com/im",
                        hasDeliveredResumeRecord ? "ZHILIAN_IM_DELIVERED" : "ZHILIAN_IM",
                        detectReadOnlyCardType(preview, 0, PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(commStatus), fromHr)
                ).withInterviewSignal(interviewEvidence, interviewEventKey, interviewEventAt));
            }
        } catch (Exception e) {
            log.debug("解析智联沟通列表 JSON 失败: {}", e.getMessage());
        }
        return out;
    }

    public static int parseZhilianUnreadCountJson(String json) {
        return Math.max(0, readZhilianUnreadCount(json));
    }

    private static int readZhilianUnreadCount(String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!validZhilianResponse(root)) return -1;
            JsonNode d = root.path("data");
            if (d.path("data").isObject()) d = d.path("data");
            if (!(d.hasNonNull("totalCount") || d.hasNonNull("communicationMsgCount")
                    || d.hasNonNull("greetMsgCount") || d.hasNonNull("humanChatCount"))) return -1;
            if (d.hasNonNull("totalCount")) return Math.max(0, d.path("totalCount").asInt(0));
            int sum = d.path("communicationMsgCount").asInt(0)
                    + d.path("greetMsgCount").asInt(0)
                    + d.path("humanChatCount").asInt(0);
            return Math.max(0, sum);
        } catch (Exception ignored) {
            return -1;
        }
    }

    public static String classifyZhilianFeedbackStatus(String text) {
        if (isBlank(text)) return PlatformCommSyncService.COMM_APPLIED;
        String s = text.trim();
        if (isRejectedProgress(s)) return PlatformCommSyncService.COMM_REJECTED;
        if (isStructuredInterviewStatusTag(s)) return PlatformCommSyncService.COMM_INTERVIEW_INVITED;
        if (s.contains("回复") || s.contains("沟通")) return PlatformCommSyncService.COMM_REPLIED;
        if (s.contains("意向") || s.contains("兴趣")) return PlatformCommSyncService.COMM_INTERESTED;
        if (s.contains("查看") || s.contains("已读") || s.contains("查阅")) return PlatformCommSyncService.COMM_VIEWED;
        return PlatformCommSyncService.COMM_APPLIED;
    }

    // ==================== 3. 51job 只读同步 ====================

    private FetchedCommBatch fetchJob51Comm(Page page) {
        page.navigate(Job51ApplicationPages.HISTORY_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        page.waitForTimeout(2000);
        FetchedCommBatch blocked = checkSyncPage(ScoringModels.PLATFORM_JOB51, page);
        if (blocked != null) {
            recordJob51CommSyncDiag(page, blocked.status(), -1, 0, 0, 0);
            return blocked;
        }

        List<Map<String, Object>> firstPageRows = extractJob51ApplyRowsFromDom(page);
        if (firstPageRows == null) {
            recordJob51CommSyncDiag(page, "MISSING_LIST", -1, 0, 0, 0);
            return missingList(ScoringModels.PLATFORM_JOB51);
        }
        List<Map<String, Object>> allRows = new ArrayList<>(firstPageRows);
        // 有记录时轻量翻读最多前 3 页，覆盖用户连续手动投递多条岗位的场景
        if (!firstPageRows.isEmpty()) {
            for (int pageNo = 2; pageNo <= 3; pageNo++) {
                try {
                    var nextBtn = page.locator(".p_in a:has-text('下一页'), .dw_page a:has-text('下一页'), a[href*='curr_page=" + pageNo + "']").first();
                    if (nextBtn.count() == 0 || !nextBtn.isVisible()) break;
                    nextBtn.click(new com.microsoft.playwright.Locator.ClickOptions().setTimeout(3_000));
                    page.waitForTimeout(1500);
                    blocked = checkSyncPage(ScoringModels.PLATFORM_JOB51, page);
                    if (blocked != null) {
                        recordJob51CommSyncDiag(page, blocked.status(), firstPageRows.size(), allRows.size(), 0, 0);
                        return blocked;
                    }
                    List<Map<String, Object>> nextRows = extractJob51ApplyRowsFromDom(page);
                    if (nextRows == null || nextRows.isEmpty()) break;
                    allRows.addAll(nextRows);
                } catch (Exception ignored) {
                    break;
                }
            }
            blocked = checkSyncPage(ScoringModels.PLATFORM_JOB51, page);
            if (blocked != null) {
                recordJob51CommSyncDiag(page, blocked.status(), firstPageRows.size(), allRows.size(), 0, 0);
                return blocked;
            }
        }
        List<Map<String, Object>> interviewRows = List.of();
        try {
            page.navigate("https://i.51job.com/userset/my_apply.php?type=sh&tagType=ms&lang=c", new Page.NavigateOptions()
                    .setTimeout(20_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            page.waitForTimeout(1500);
            blocked = checkSyncPage(ScoringModels.PLATFORM_JOB51, page);
            if (blocked != null) {
                recordJob51CommSyncDiag(page, blocked.status(), firstPageRows.size(), allRows.size(), 0, 0);
                return blocked;
            }
            List<Map<String, Object>> iv = extractJob51ApplyRowsFromDom(page);
            if (iv != null) interviewRows = iv;
        } catch (Exception ignored) {}

        List<FetchedCommItem> items = parseJob51ApplyRows(allRows, interviewRows);
        if (items.isEmpty() && !allRows.isEmpty()) {
            recordJob51CommSyncDiag(page, "UNPARSED", firstPageRows.size(), allRows.size(), interviewRows.size(), 0);
            return missingList(ScoringModels.PLATFORM_JOB51);
        }
        recordJob51CommSyncDiag(page, STATUS_SUCCESS, firstPageRows.size(), allRows.size(), interviewRows.size(), items.size());
        int unread = items.stream().mapToInt(FetchedCommItem::unreadCount).sum();
        return new FetchedCommBatch(ScoringModels.PLATFORM_JOB51, STATUS_SUCCESS,
                "51job 同步成功", unread, items);
    }

    private void recordJob51CommSyncDiag(
            Page page,
            String status,
            int firstPageRows,
            int totalRows,
            int interviewRows,
            int parsedItems
    ) {
        if (diagnosticsService == null) return;
        if (!diagnosticsService.isDetailedEnabled()) {
            diagnosticsService.recordBasicFailure("51job", BrowserDiagnosticsService.CAT_COMM_SYNC_DIAG,
                    "JOB51_COMM_SYNC_" + status);
            return;
        }
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("status", status);
            meta.put("pagePath", DiagnosticLogSanitizer.stripUrlQuery(safeUrl(page)));
            meta.put("firstPageRows", firstPageRows);
            meta.put("totalRows", totalRows);
            meta.put("interviewRows", interviewRows);
            meta.put("parsedItems", parsedItems);
            if (firstPageRows < 0 && page != null) {
                try {
                    Object skel = page.evaluate("""
                        () => {
                          const classes = Array.from(document.querySelectorAll('main, section, table, ul, div[class]'))
                            .map(el => String(el.className || '').trim().split(/\\s+/)[0] || '')
                            .filter(c => c && /(apply|list|job|item|apox|exrt|myCont|none|empty|waf|captcha)/i.test(c));
                          return Array.from(new Set(classes)).slice(0, 14).join(',');
                        }
                        """);
                    if (skel != null && !String.valueOf(skel).isBlank()) {
                        meta.put("domClasses", String.valueOf(skel));
                    }
                } catch (Exception ignored) {
                }
            }
            String level = STATUS_SUCCESS.equals(status) ? "INFO" : "WARN";
            diagnosticsService.record("51job", BrowserDiagnosticsService.CAT_COMM_SYNC_DIAG, level,
                    "JOB51_COMM_SYNC_" + status,
                    "51job 进展同步诊断: " + status + "（rows=" + totalRows + ", interview=" + interviewRows + ", parsed=" + parsedItems + "）",
                    meta);
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractJob51ApplyRowsFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                () => {
                  const rows = [];
                  const seen = new Set();
                  const containers = document.querySelectorAll('.apox .e, .myApply .e, .exrt .e, .myCont .e, .list .e, table tr, [class*="apply"] [class*="item"]');
                  const pushRow = (el) => {
                    const jobAnchor = el.querySelector('a[href*="jobs.51job.com/"], a[href*="/pc/jobdetail"], a[href*="jobId="]');
                    if (!jobAnchor) return;
                    let href = (jobAnchor.getAttribute('href') || '').trim();
                    if (!href) return;
                    if (href.startsWith('//')) href = 'https:' + href;
                    if (seen.has(href)) return;
                    seen.add(href);
                    const compAnchor = el.querySelector('a[href*="jobs.51job.com/all/co"], a[href*="/co"], .gs a, .cname, [class*="company"]');
                    const salEl = el.querySelector('.xz, .sal, [class*="salary"]');
                    const statusEl = el.querySelector('.st, .state, .status, .rq, .h_head span, [class*="status"]');
                    const timeEl = el.querySelector('.tm, .time, .date, [class*="time"]');
                    rows.push({
                      href,
                      jobName: (jobAnchor.textContent || '').trim(),
                      companyName: (compAnchor?.textContent || '').trim(),
                      salary: (salEl?.textContent || '').trim(),
                      statusText: (statusEl?.textContent || '').trim(),
                      timeText: (timeEl?.textContent || '').trim(),
                      fullText: (el.innerText || '').trim().slice(0, 240)
                    });
                  };
                  containers.forEach(pushRow);
                  const text = document.body?.innerText || '';
                  const hasEmptyMarker = Boolean(document.querySelector('.exrt .none, .myCont .none.n7'))
                    || /暂无[^\\n]{0,6}(?:投递|申请|面试)记录|还没有申请|没有[^\\n]{0,6}(?:投递|申请|面试)记录/.test(text);
                  return rows.length || hasEmptyMarker ? rows : null;
                }
                """);
            if (raw instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
                }
                return out;
            }
        } catch (Exception e) {
            log.debug("提取 51job 我的申请列表 DOM 失败: {}", e.getMessage());
        }
        return null;
    }

    public static List<FetchedCommItem> parseJob51ApplyRows(
            List<Map<String, Object>> allRows,
            List<Map<String, Object>> interviewRows
    ) {
        Map<String, FetchedCommItem> merged = new LinkedHashMap<>();
        if (allRows != null) {
            for (Map<String, Object> row : allRows) {
                FetchedCommItem item = buildJob51Item(row, false);
                if (item != null) mergeItem(merged, item);
            }
        }
        if (interviewRows != null) {
            for (Map<String, Object> row : interviewRows) {
                FetchedCommItem item = buildJob51Item(row, true);
                if (item != null) mergeItem(merged, item);
            }
        }
        return new ArrayList<>(merged.values());
    }

    private static FetchedCommItem buildJob51Item(Map<String, Object> row, boolean fromInterviewTab) {
        if (row == null) return null;
        String href = strVal(row.get("href"));
        String jobName = strVal(row.get("jobName"));
        String companyName = strVal(row.get("companyName"));
        String salary = strVal(row.get("salary"));
        String statusText = strVal(row.get("statusText"));
        String timeText = strVal(row.get("timeText"));
        String fullText = strVal(row.get("fullText"));

        String jobId = extractJob51Id(href);
        String threadKey = firstNonBlank(jobId, buildSyntheticKey("51", companyName, jobName));
        if (isBlank(threadKey)) return null;

        String commStatus = !isBlank(statusText)
                ? classifyJob51Status(statusText, fromInterviewTab)
                : classifyJob51FallbackStatus(fullText, fromInterviewTab);
        String normalizedHref = firstNonBlank(resolveSingleJobDetailUrl(ScoringModels.PLATFORM_JOB51, href, jobId),
                "https://i.51job.com/userset/my_apply.php?type=sh&lang=c");

        LocalDateTime parsedAt = parseFlexibleDateTime(timeText);
        String eventKey = (fromInterviewTab && PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(commStatus))
                ? PlatformCommSyncService.buildInterviewEventKey("j51-iv", threadKey, timeText, statusText)
                : null;
        return new FetchedCommItem(
                ScoringModels.PLATFORM_JOB51,
                threadKey,
                jobId,
                companyName,
                jobName,
                salary,
                null,
                null,
                commStatus,
                PlatformCommSyncService.commStatusLabel(commStatus),
                0,
                firstNonBlank(statusText, fromInterviewTab ? "收到前程无忧面试邀请" : "已投递前程无忧岗位"),
                PlatformCommSyncService.isStrongProgress(commStatus),
                parsedAt,
                timeText,
                normalizedHref,
                fromInterviewTab ? "JOB51_INTERVIEW" : "JOB51_APPLY"
        ).withInterviewSignal(
                PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(commStatus)
                        ? PlatformCommSyncService.EVIDENCE_OFFICIAL_LABEL : null,
                eventKey,
                eventKey != null ? parsedAt : null
        );
    }

    public static String classifyJob51Status(String text, boolean fromInterviewTab) {
        if (isRejectedProgress(text)) return PlatformCommSyncService.COMM_REJECTED;
        if (fromInterviewTab) return PlatformCommSyncService.COMM_INTERVIEW_INVITED;
        if (isBlank(text)) return PlatformCommSyncService.COMM_APPLIED;
        String s = text.trim();
        if (isStructuredInterviewStatusTag(s)) return PlatformCommSyncService.COMM_INTERVIEW_INVITED;
        if (s.contains("感兴趣") || s.contains("意向")) return PlatformCommSyncService.COMM_INTERESTED;
        if (s.contains("回复") || s.contains("沟通")) return PlatformCommSyncService.COMM_REPLIED;
        if (s.contains("查阅") || s.contains("查看") || s.contains("已读")) return PlatformCommSyncService.COMM_VIEWED;
        if (s.contains("不合适") || s.contains("已下线") || s.contains("停止招聘")) return PlatformCommSyncService.COMM_REJECTED;
        return PlatformCommSyncService.COMM_APPLIED;
    }

    /**
     * 51job 列表行缺失独立状态列时，仅从整行文本识别非面试的明确反馈（拒绝/已回复/感兴趣/查阅），绝不凭整行文本推定面试。
     */
    private static String classifyJob51FallbackStatus(String fullText, boolean fromInterviewTab) {
        if (isRejectedProgress(fullText)) return PlatformCommSyncService.COMM_REJECTED;
        if (fromInterviewTab) return PlatformCommSyncService.COMM_INTERVIEW_INVITED;
        if (isBlank(fullText)) return PlatformCommSyncService.COMM_APPLIED;
        String s = fullText.trim();
        if (s.contains("HR已回复") || s.contains("企业已回复") || s.contains("已回复")) return PlatformCommSyncService.COMM_REPLIED;
        if (s.contains("HR感兴趣") || s.contains("感兴趣")) return PlatformCommSyncService.COMM_INTERESTED;
        if (s.contains("HR已查阅") || s.contains("已查阅") || s.contains("已查看")) return PlatformCommSyncService.COMM_VIEWED;
        if (s.contains("不合适") || s.contains("已下线") || s.contains("停止招聘")) return PlatformCommSyncService.COMM_REJECTED;
        return PlatformCommSyncService.COMM_APPLIED;
    }

    // ==================== 4. 猎聘只读同步 ====================

    private FetchedCommBatch fetchLiepinComm(Page page) {
        List<String> payloads = new CopyOnWriteArrayList<>();
        AtomicInteger reportedUnread = new AtomicInteger(-1);

        page.onResponse((Response resp) -> {
            try {
                if (resp.status() != 200) return;
                String url = resp.url();
                if (!isAllowedDetailUrl(ScoringModels.PLATFORM_LIEPIN, url)) return;
                if (url.contains("com.liepin.im.c.chat.unread-count")) {
                    int cnt = readLiepinUnreadCount(resp.text());
                    if (cnt >= 0) reportedUnread.set(cnt);
                } else if (url.contains("com.liepin.imbusiness.superchat.get-home-card")
                        || ((url.contains("api-c.liepin.com") || url.contains("api-im.liepin.com"))
                        && (url.contains("chat") || url.contains("session") || url.contains("conversation")
                        || url.contains("apply") || url.contains("deliver")))) {
                    captureListPayload(payloads, resp.text(), PlaywrightPlatformCommFetcher::liepinListArray);
                }
            } catch (Exception ignored) {}
        });

        page.navigate("https://c.liepin.com/im/", new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        // 首次冷启动时 c.liepin.com 可能先经 passport.liepin.com 做一次短 SSO 跳回，等待其稳定后再判定登录态
        waitUntil(page, () -> !payloads.isEmpty() || isVerificationUrl(ScoringModels.PLATFORM_LIEPIN, safeUrl(page)), 7_000);
        FetchedCommBatch blocked = checkSyncPage(ScoringModels.PLATFORM_LIEPIN, page);
        if (blocked != null) return blocked;

        List<FetchedCommItem> apiItems = payloads.stream().flatMap(payload -> parseLiepinSuperchatJson(payload).stream()).toList();
        // 只读提取猎聘 IM 左侧已渲染会话列表（绝不点击任何会话，不消未读红点）
        List<Map<String, Object>> rows = extractLiepinImRowsFromDom(page);
        List<FetchedCommItem> items = mergeLiepinSources(apiItems, parseLiepinDomConversations(rows));
        if (items.isEmpty() && !(rows != null && rows.isEmpty())
                && !confirmedEmpty(payloads, PlaywrightPlatformCommFetcher::liepinListArray)) {
            return missingList(ScoringModels.PLATFORM_LIEPIN);
        }

        int unreadSum = items.stream().mapToInt(FetchedCommItem::unreadCount).sum();
        return new FetchedCommBatch(ScoringModels.PLATFORM_LIEPIN, STATUS_SUCCESS,
                "猎聘同步成功", reportedUnread.get() >= 0 ? reportedUnread.get() : unreadSum, items);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractLiepinImRowsFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                () => {
                  const rows = [];
                  const candidates = document.querySelectorAll(
                    '[class*="contact-item"], [class*="session-item"], [class*="chat-item"], [class*="im-list"] li, [class*="conversation-item"]'
                  );
                  candidates.forEach((el, idx) => {
                    if (idx >= 50) return;
                    const text = (el.innerText || '').trim();
                    if (!text || text.length < 2) return;
                    const nameEl = el.querySelector('[class*="name"], [class*="recruiter"], [class*="user"]');
                    const compEl = el.querySelector('[class*="comp"], [class*="company"]');
                    const jobEl = el.querySelector('[class*="job"], [class*="title"]');
                    const msgEl = el.querySelector('[class*="msg"], [class*="content"], [class*="last"], [class*="preview"]');
                    const timeEl = el.querySelector('[class*="time"], [class*="date"]');
                    const badgeEl = el.querySelector('[class*="unread"], [class*="badge"], .ant-badge-count');
                    const linkEl = el.querySelector('a[href*="/job/"]');
                    rows.push({
                      hrName: (nameEl?.textContent || '').trim(),
                      companyName: (compEl?.textContent || '').trim(),
                      jobName: (jobEl?.textContent || '').trim(),
                      preview: (msgEl?.textContent || '').trim(),
                      timeText: (timeEl?.textContent || '').trim(),
                      unreadText: (badgeEl?.textContent || '').trim(),
                      href: linkEl?.getAttribute('href') || '',
                      jobId: el.getAttribute('data-job-id') || el.getAttribute('data-jobid') || '',
                      threadId: el.getAttribute('data-id') || el.getAttribute('data-session-id') || ''
                    });
                  });
                  const text = document.body?.innerText || '';
                  return rows.length || /暂无(?:会话|联系人|聊天记录|沟通记录)|没有(?:会话|聊天记录)/.test(text)
                    ? rows : null;
                }
                """);
            if (raw instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
                }
                return out;
            }
        } catch (Exception e) {
            log.debug("提取猎聘 IM 左侧列表 DOM 失败: {}", e.getMessage());
        }
        return null;
    }

    public static List<FetchedCommItem> parseLiepinSuperchatJson(String json) {
        List<FetchedCommItem> out = new ArrayList<>();
        if (isBlank(json)) return out;
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode list = liepinListArray(root);
            if (list == null) return out;
            JsonNode data = root.path("data");
            boolean isSuperchatCard = data.path("messageCardVo").isArray();
            for (JsonNode item : list) {
                if (item == null || !item.isObject()) continue;
                String jobId = readText(item, "jobId", "ejobId");
                String imId = readText(item, "imId", "recruiterImId", "sessionId", "conversationId");
                String companyName = readText(item, "compName", "companyName", "ecompName");
                String jobName = readText(item, "jobTitle", "title", "jobName");
                String hrName = readText(item, "recruiterName", "hrName", "userName", "name");
                if (isBlank(jobId) && isBlank(imId) && isBlank(companyName) && isBlank(hrName)) continue;

                String threadKey = firstNonBlank(
                        (!isBlank(imId) && !isBlank(jobId)) ? (imId + ":" + jobId) : null,
                        jobId, imId, buildSyntheticKey("lp", companyName, firstNonBlank(jobName, hrName)));
                if (isBlank(threadKey)) continue;

                int unread = Math.max(0, item.path("unreadCount").asInt(item.path("unreadNum").asInt(0)));
                String preview = readText(item, "lastMsg", "lastMessage", "message", "content", "showText");
                boolean hasExplicitSender = item.has("fromRecruiter") || item.has("isRecruiterLast");
                boolean confirmedFromHr = item.path("fromRecruiter").asBoolean(item.path("isRecruiterLast").asBoolean(false));
                boolean fromHr = hasExplicitSender ? confirmedFromHr : unread > 0 || isSuperchatCard;
                String commStatus = progressFromChatMessage(preview, fromHr, confirmedFromHr);

                long tsMs = item.path("lastMsgTime").asLong(item.path("updateTime").asLong(0L));
                LocalDateTime activityAt = tsMs > 0 ? epochToDateTime(tsMs) : parseFlexibleDateTime(readText(item, "timeText", "lastTime"));

                String liepinUrl = !isBlank(jobId)
                        ? ("https://www.liepin.com/job/" + jobId.trim() + ".shtml")
                        : "https://c.liepin.com/im/";

                out.add(new FetchedCommItem(
                        ScoringModels.PLATFORM_LIEPIN,
                        threadKey,
                        jobId,
                        companyName,
                        jobName,
                        readText(item, "salary", "salaryShow"),
                        hrName,
                        readText(item, "recruiterTitle", "hrTitle"),
                        commStatus,
                        PlatformCommSyncService.commStatusLabel(commStatus),
                        unread,
                        preview,
                        fromHr,
                        activityAt,
                        firstNonBlank(readText(item, "timeText", "lastTime"),
                                activityAt != null ? activityAt.format(FLEX_DT_MIN) : null),
                        liepinUrl,
                        "LIEPIN_IM",
                        detectReadOnlyCardType(preview, 0, PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(commStatus), fromHr)
                ));
            }
        } catch (Exception e) {
            log.debug("解析猎聘 IM JSON 失败: {}", e.getMessage());
        }
        return out;
    }

    public static List<FetchedCommItem> parseLiepinDomConversations(List<Map<String, Object>> rows) {
        List<FetchedCommItem> out = new ArrayList<>();
        if (rows == null) return out;
        for (Map<String, Object> row : rows) {
            if (row == null) continue;
            String hrName = strVal(row.get("hrName"));
            String companyName = strVal(row.get("companyName"));
            String jobName = strVal(row.get("jobName"));
            String preview = strVal(row.get("preview"));
            String timeText = strVal(row.get("timeText"));
            String href = strVal(row.get("href"));
            String jobId = firstNonBlank(strVal(row.get("jobId")), extractLiepinJobId(href));
            String threadId = strVal(row.get("threadId"));

            if (isBlank(hrName) && isBlank(companyName) && isBlank(jobName)) continue;
            String threadKey = firstNonBlank(threadId != null && jobId != null ? threadId + ":" + jobId : null,
                    jobId, threadId,
                    buildSyntheticKey("lp-dom", firstNonBlank(companyName, hrName), firstNonBlank(jobName, hrName)));
            if (isBlank(threadKey)) continue;

            int unread = parsePositiveInt(strVal(row.get("unreadText")));
            boolean fromHr = unread > 0;
            String commStatus = progressFromChatMessage(preview, fromHr, false);

            String liepinDomUrl = !isBlank(jobId)
                    ? ("https://www.liepin.com/job/" + jobId.trim() + ".shtml")
                    : "https://c.liepin.com/im/";

            out.add(new FetchedCommItem(
                    ScoringModels.PLATFORM_LIEPIN,
                    threadKey,
                    jobId,
                    companyName,
                    jobName,
                    null,
                    hrName,
                    null,
                    commStatus,
                    PlatformCommSyncService.commStatusLabel(commStatus),
                    unread,
                    preview,
                    fromHr,
                    parseFlexibleDateTime(timeText),
                    timeText,
                    liepinDomUrl,
                    "LIEPIN_IM_DOM",
                    detectReadOnlyCardType(preview, 0, PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(commStatus), fromHr)
            ));
        }
        return out;
    }

    public static int parseLiepinUnreadCountJson(String json) {
        return Math.max(0, readLiepinUnreadCount(json));
    }

    private static int readLiepinUnreadCount(String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root.path("flag").asInt(0) != 1) return -1;
            return root.path("data").path("count").asInt(-1);
        } catch (Exception ignored) {
            return -1;
        }
    }

    // ==================== 辅助方法 ====================

    private static JsonNode bossFriendArray(JsonNode root) {
        if (root.path("code").asInt(-1) != 0) return null;
        JsonNode data = root.path("zpData");
        return firstArray(data.path("result"), data.path("friendList"));
    }

    private static boolean validZhilianResponse(JsonNode root) {
        if (root == null || !root.isObject()) return false;
        int code = root.path("code").asInt(-1);
        int statusCode = root.path("statusCode").asInt(-1);
        boolean codeOk = !root.has("code") || code == 0 || code == 200;
        boolean statusOk = !root.has("statusCode") || statusCode == 0 || statusCode == 200;
        return root.path("success").asBoolean(true) && codeOk && statusOk;
    }

    private static JsonNode zhilianListArray(JsonNode root) {
        if (!validZhilianResponse(root)) return null;
        JsonNode data = root.path("data");
        return firstArray(data.path("list"), data.path("data").path("list"), data.path("data"), data);
    }

    private static JsonNode zhilianInterviewArray(JsonNode root) {
        if (!validZhilianResponse(root)) return null;
        JsonNode data = root.path("data");
        JsonNode arr = firstArray(data.path("list"), data.path("interviewList"),
                data.path("data").path("list"), data.path("data"), data);
        if (arr != null) return arr;
        // 现网 cgate /feedback/interview/listInterview 无面邀时返回 {"statusCode":200,"statusDescription":"成功"} 且不含 data
        if (root.has("statusCode") && (data.isMissingNode() || data.isNull())) {
            return MAPPER.createArrayNode();
        }
        return null;
    }

    private static JsonNode liepinListArray(JsonNode root) {
        if (!root.path("success").asBoolean(true) || (root.has("flag") && root.path("flag").asInt(0) != 1)) return null;
        JsonNode data = root.path("data");
        return firstArray(data.path("messageCardVo"), data.path("list"), data.path("sessionList"), data.path("conversations"), data);
    }

    private static JsonNode readListArray(String payload, Function<JsonNode, JsonNode> readArray) {
        if (isBlank(payload)) return null;
        try {
            JsonNode root = MAPPER.readTree(payload);
            return root != null ? readArray.apply(root) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void captureListPayload(List<String> payloads, String payload, Function<JsonNode, JsonNode> readArray) {
        if (readListArray(payload, readArray) != null) payloads.add(payload);
    }

    private static boolean confirmedEmpty(List<String> payloads, Function<JsonNode, JsonNode> readArray) {
        return !payloads.isEmpty() && payloads.stream().allMatch(payload -> {
            JsonNode array = readListArray(payload, readArray);
            return array != null && array.isEmpty();
        });
    }

    private static boolean hasNonEmptyListPayload(String payload, Function<JsonNode, JsonNode> readArray) {
        JsonNode array = readListArray(payload, readArray);
        return array != null && !array.isEmpty();
    }

    private static FetchedCommBatch missingList(String platform) {
        return FetchedCommBatch.error(platform, "未能读取" + ScoringModels.platformLabel(platform) + "进展列表，已保留上次同步结果");
    }

    public static List<FetchedCommItem> mergeLiepinSources(List<FetchedCommItem> apiItems, List<FetchedCommItem> domItems) {
        Map<String, FetchedCommItem> merged = new LinkedHashMap<>();
        for (FetchedCommItem item : apiItems) mergeItem(merged, item);
        for (FetchedCommItem item : domItems) {
            String key = item.externalThreadKey();
            String jobId = item.externalJobKey();
            if (!merged.containsKey(key) && !isBlank(jobId)) {
                List<FetchedCommItem> candidates = merged.values().stream()
                        .filter(candidate -> jobId.equals(candidate.externalJobKey()))
                        .filter(candidate -> key.equals(jobId) || candidate.externalThreadKey().equals(jobId))
                        .filter(candidate -> isBlank(candidate.hrName()) || isBlank(item.hrName())
                                || candidate.hrName().equals(item.hrName()))
                        .toList();
                if (candidates.size() == 1) {
                    mergeItem(merged, candidates.get(0).externalThreadKey(), item);
                    continue;
                }
            }
            mergeItem(merged, item);
        }
        return new ArrayList<>(merged.values());
    }

    public static List<FetchedCommItem> mergeZhilianSourcesForTest(
            List<FetchedCommItem> feedbackItems,
            List<FetchedCommItem> talkItems,
            List<FetchedCommItem> interviewItems
    ) {
        Map<String, FetchedCommItem> merged = new LinkedHashMap<>();
        if (feedbackItems != null) feedbackItems.forEach(item -> mergeItem(merged, item));
        if (talkItems != null) talkItems.forEach(item -> mergeItem(merged, item));
        if (interviewItems != null) interviewItems.forEach(item -> mergeItem(merged, item));
        return new ArrayList<>(merged.values());
    }

    private static void mergeItem(Map<String, FetchedCommItem> sink, FetchedCommItem incoming) {
        if (incoming == null || isBlank(incoming.externalThreadKey())) return;
        mergeItem(sink, incoming.externalThreadKey().trim(), incoming);
    }

    private static void mergeItem(Map<String, FetchedCommItem> sink, String key, FetchedCommItem incoming) {
        FetchedCommItem prev = sink.get(key);
        if (prev == null) {
            sink.put(key, incoming);
            return;
        }
        boolean keepIncomingStatus = PlatformCommSyncService.commStatusRank(incoming.commStatus())
                >= PlatformCommSyncService.commStatusRank(prev.commStatus());
        String status = keepIncomingStatus ? incoming.commStatus() : prev.commStatus();
        String statusLabel = keepIncomingStatus ? incoming.commStatusLabel() : prev.commStatusLabel();
        boolean incomingIsLater = incoming.lastActivityAt() != null
                && (prev.lastActivityAt() == null || incoming.lastActivityAt().isAfter(prev.lastActivityAt()));
        FetchedCommItem latest = incomingIsLater || (prev.lastActivityAt() == null && isBlank(prev.lastMessagePreview()))
                ? incoming : prev;
        String jobKey = firstNonBlank(incoming.externalJobKey(), prev.externalJobKey());
        String url = firstNonBlank(resolveSingleJobDetailUrl(prev.platform(), incoming.externalUrl(), jobKey),
                resolveSingleJobDetailUrl(prev.platform(), prev.externalUrl(), jobKey),
                incoming.externalUrl(), prev.externalUrl());
        String source = pickPreferredRawSource(prev.rawSource(), incoming.rawSource(), latest.rawSource());
        String mergedCardType = PlatformCommSyncService.pickHigherPriorityCardType(prev.cardType(), incoming.cardType());
        String mergedEvidence = PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(status)
                ? PlatformCommSyncService.pickHigherInterviewEvidence(prev.interviewEvidence(), incoming.interviewEvidence())
                : null;
        String mergedEventKey = null;
        LocalDateTime mergedEventAt = null;
        if (PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(status)) {
            boolean prevHasEv = !isBlank(prev.interviewEventKey());
            boolean incHasEv = !isBlank(incoming.interviewEventKey());
            if (prevHasEv && !incHasEv) {
                mergedEventKey = prev.interviewEventKey();
                mergedEventAt = prev.interviewEventAt();
            } else if (!prevHasEv && incHasEv) {
                mergedEventKey = incoming.interviewEventKey();
                mergedEventAt = incoming.interviewEventAt();
            } else if (prevHasEv) {
                boolean prevDed = PlatformCommSyncService.isDedicatedInterviewEventKey(prev.interviewEventKey());
                boolean incDed = PlatformCommSyncService.isDedicatedInterviewEventKey(incoming.interviewEventKey());
                LocalDateTime prevAt = prev.interviewEventAt();
                LocalDateTime incAt = incoming.interviewEventAt();
                boolean preferIncoming;
                // 双方均有有效事件时间且不同时，优先保留更新的面试事件（防止缓存延迟的旧面试列表压过更新的二面聊天卡片）
                if (prevAt != null && incAt != null && !prevAt.equals(incAt)) {
                    preferIncoming = incAt.isAfter(prevAt);
                } else if (prevDed != incDed) {
                    preferIncoming = incDed;
                } else {
                    preferIncoming = incAt != null || prevAt == null;
                }
                mergedEventKey = preferIncoming ? incoming.interviewEventKey() : prev.interviewEventKey();
                mergedEventAt = preferIncoming ? incAt : prevAt;
            }
        }
        boolean mergedHasImChat = prev.hasImChat() || incoming.hasImChat()
                || PlatformCommSyncService.isZhilianImSource(prev.rawSource())
                || PlatformCommSyncService.isZhilianImSource(incoming.rawSource());
        sink.put(key, new FetchedCommItem(
                prev.platform(),
                key,
                jobKey,
                firstNonBlank(incoming.companyName(), prev.companyName()),
                firstNonBlank(incoming.jobName(), prev.jobName()),
                firstNonBlank(incoming.salaryText(), prev.salaryText()),
                firstNonBlank(incoming.hrName(), prev.hrName()),
                firstNonBlank(incoming.hrTitle(), prev.hrTitle()),
                status,
                statusLabel,
                Math.max(prev.unreadCount(), incoming.unreadCount()),
                latest.lastMessagePreview(),
                latest.lastMessageFromHr(),
                latest.lastActivityAt(),
                latest.lastActivityLabel(),
                url,
                source,
                mergedCardType,
                firstNonBlank(incoming.deliveryEventId(), prev.deliveryEventId()),
                incoming.numericReconcileOrigin() != null ? incoming.numericReconcileOrigin() : prev.numericReconcileOrigin(),
                mergedEvidence,
                mergedEventKey,
                mergedEventAt,
                mergedHasImChat
        ));
    }

    /**
     * M4（Issue #4 列表只读版）：仅依据已拦截的列表摘要、发件人方向与结构化消息类型识别卡片事件，严禁点击聊天会话。
     */
    // [PIT-09] 列表级只读不可凭自由文本推定面试卡片，且索要简历/换联系方式仅在发件人为 HR 时生效（2026-12-21 真机实证）
    public static String detectReadOnlyCardType(String preview, int bossMsgType, boolean isInterview) {
        return detectReadOnlyCardType(preview, bossMsgType, isInterview, true);
    }

    public static String detectReadOnlyCardType(String preview, int bossMsgType, boolean isInterview, boolean fromHr) {
        if (isInterview) {
            return PlatformCommSyncService.CARD_INTERVIEW_CARD;
        }
        String text = preview != null ? preview.trim() : "";
        if (fromHr && bossMsgType == 8 && !isRejectedProgress(text)) {
            return PlatformCommSyncService.CARD_INTERVIEW_CARD;
        }
        if (fromHr && !text.isEmpty()) {
            if (CARD_EXCHANGE_CONTACT_PATTERN.matcher(text).find()) {
                return PlatformCommSyncService.CARD_EXCHANGE_CONTACT;
            }
            if (CARD_RESUME_REQUEST_PATTERN.matcher(text).find()) {
                return PlatformCommSyncService.CARD_RESUME_REQUEST;
            }
        }
        return PlatformCommSyncService.CARD_NONE;
    }

    private static void waitUntil(Page page, java.util.function.BooleanSupplier condition, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            page.waitForTimeout(250);
        }
    }

    private static boolean isBossLoginOrVerify(Page page) {
        return isBossLoginOrVerifyUrl(safeUrl(page));
    }

    private static boolean isZhilianLoginOrVerify(Page page) {
        return isZhilianLoginOrVerifyUrl(safeUrl(page)) || hasVisibleZhilianVerification(page);
    }

    private static boolean isJob51LoginOrVerify(Page page) {
        return isJob51LoginOrVerifyUrl(safeUrl(page)) || hasVisibleJob51Verification(page);
    }

    private static boolean isLiepinLoginOrVerify(Page page) {
        return isLiepinLoginOrVerifyUrl(safeUrl(page));
    }

    public static boolean isBossLoginOrVerifyUrl(String rawUrl) {
        URI uri = parseUri(rawUrl);
        if (uri == null) return false;
        String host = lower(uri.getHost());
        String path = lower(uri.getPath());
        if (!(host.equals("zhipin.com") || host.endsWith(".zhipin.com"))) return false;
        return path.startsWith("/web/user/") || isVerificationUrl(ScoringModels.PLATFORM_BOSS, rawUrl);
    }

    public static boolean isZhilianLoginOrVerifyUrl(String rawUrl) {
        URI uri = parseUri(rawUrl);
        if (uri == null) return false;
        String host = lower(uri.getHost());
        String path = lower(uri.getPath());
        if (host.equals("passport.zhaopin.com") || host.equals("login.zhaopin.com")) return true;
        return (host.equals("zhaopin.com") || host.endsWith(".zhaopin.com"))
                && (path.equals("/login") || path.startsWith("/login/") || isVerificationUrl(ScoringModels.PLATFORM_ZHILIAN, rawUrl));
    }

    public static boolean isJob51LoginOrVerifyUrl(String rawUrl) {
        URI uri = parseUri(rawUrl);
        if (uri == null) return false;
        String host = lower(uri.getHost());
        String path = lower(uri.getPath());
        if (host.equals("login.51job.com")) return true;
        return (host.equals("51job.com") || host.endsWith(".51job.com"))
                && (path.equals("/login") || path.startsWith("/login/") || path.contains("/login.php")
                || path.startsWith("/signin") || isVerificationUrl(ScoringModels.PLATFORM_JOB51, rawUrl));
    }

    public static boolean isLiepinLoginOrVerifyUrl(String rawUrl) {
        URI uri = parseUri(rawUrl);
        if (uri == null) return false;
        String host = lower(uri.getHost());
        String path = lower(uri.getPath());
        if (host.equals("passport.liepin.com") || host.equals("safe.liepin.com")) return true;
        return (host.equals("liepin.com") || host.endsWith(".liepin.com"))
                && (path.equals("/login") || path.startsWith("/login/") || isVerificationUrl(ScoringModels.PLATFORM_LIEPIN, rawUrl));
    }

    private static boolean isVerificationUrl(String platform, String url) {
        if (!isAllowedDetailUrl(platform, url)) return false;
        // [PIT-12] Boss 403 账户受限页必须纳入统一风控识别，禁止当瞬时异常退避重试（2026-12-26 真机实证）
        if (ScoringModels.PLATFORM_BOSS.equals(platform) && com.zeqi.worker.boss.BossRiskDetector.isBossRiskUrl(url)) {
            return true;
        }
        URI uri = parseUri(url);
        String path = lower(uri.getPath());
        return path.contains("/verify") || path.contains("captcha") || path.contains("security-check")
                || path.startsWith("/web/passport/zp/security") || path.contains("/waf")
                || "safe.liepin.com".equals(lower(uri.getHost()));
    }

    private static boolean hasVisibleJob51Verification(Page page) {
        try {
            return page.locator("p.waf-nc-title:visible, #nc_1_n1z:visible").count() > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    public static boolean isZhilianEdgeOneChallenge(String title, String bodyText) {
        String t = title != null ? title : "";
        String b = bodyText != null ? bodyText : "";
        return t.contains("Security Verification")
                || b.contains("Protected by Tencent Cloud EdgeOne")
                || (b.contains("正在验证连接安全性") && b.contains("复选框"));
    }

    private static boolean hasVisibleZhilianVerification(Page page) {
        if (page == null) return false;
        try {
            String title = safeTitle(page);
            String bodyHead = "";
            try {
                Object txt = page.evaluate("() => (document.body?.innerText || '').slice(0, 400)");
                if (txt != null) bodyHead = String.valueOf(txt);
            } catch (Exception ignored) {}
            if (isZhilianEdgeOneChallenge(title, bodyHead)) return true;
            return page.locator("div[class*='captcha']:visible, div[class*='nc_wrapper']:visible, iframe[src*='captcha']:visible").count() > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String pickPreferredRawSource(String prevSource, String incomingSource, String latestSource) {
        for (String preferred : List.of("ZHILIAN_INTERVIEW", "ZHILIAN_FEEDBACK", "ZHILIAN_IM_DELIVERED")) {
            if (preferred.equals(prevSource) || preferred.equals(incomingSource)) {
                return preferred;
            }
        }
        return latestSource;
    }

    private FetchedJobDetail checkDetailPage(String platform, Page page) {
        String url = safeUrl(page);
        if (!isAllowedDetailUrl(platform, url)) return null;
        boolean verification = isVerificationUrl(platform, url)
                || (ScoringModels.PLATFORM_WPIN.equals(platform)
                && WpinCollector.isAliyunWafOrSliderPage(url, safeTitle(page), safeContent(page)))
                || (ScoringModels.PLATFORM_GXRC.equals(platform)
                && com.zeqi.worker.gxrc.GxrcReadPage.isRiskOrChallengePage(url, safeTitle(page), safeContent(page)))
                || (ScoringModels.PLATFORM_JOB51.equals(platform) && hasVisibleJob51Verification(page))
                || (ScoringModels.PLATFORM_ZHILIAN.equals(platform) && hasVisibleZhilianVerification(page));
        if (!verification) {
            try {
                verification = page.locator(".geetest_panel:visible, .nc-container:visible, "
                        + "[class*='captcha-modal']:visible, iframe[src*='captcha']:visible, iframe[src*='turing']:visible")
                        .count() > 0;
            } catch (Exception ignored) {}
        }
        String label = ScoringModels.platformLabel(platform);
        if (verification) {
            if (ScoringModels.PLATFORM_BOSS.equals(platform)
                    && com.zeqi.worker.boss.BossRiskDetector.isBossAccountRestrictedUrl(url)) {
                var risk = com.zeqi.worker.boss.BossRiskDetector.inspectPage(page);
                if (platformRiskCooldown != null) {
                    platformRiskCooldown.recordPause(platform, Instant.now(), risk.cooldownUntil(), risk.reason());
                }
                return FetchedJobDetail.riskPaused(risk.reason() != null ? risk.reason() : label + "账户访问受限（403），已暂停保护账号");
            }
            if (platformRiskCooldown != null) platformRiskCooldown.recordPause(platform, Instant.now());
            return FetchedJobDetail.riskPaused(label + "详情页需要安全验证，已暂停保护账号");
        }
        boolean login = switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> isBossLoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_ZHILIAN -> isZhilianLoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_LIEPIN -> isLiepinLoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_JOB51 -> isJob51LoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_WPIN -> isWpinLoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_GXRC -> com.zeqi.worker.gxrc.GxrcReadPage.isLoginUrl(url);
            default -> false;
        };
        if (login && playwrightManager != null) {
            if (ScoringModels.PLATFORM_WPIN.equals(platform)) {
                playwrightManager.invalidateWpinLogin();
            } else if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
                playwrightManager.invalidateGxrcLogin();
            } else {
                playwrightManager.markLoginExpired(toManagerPlatformKey(platform));
            }
        }
        return login ? FetchedJobDetail.notLoggedIn(label + "登录态已失效，请重新登录后再试") : null;
    }

    private FetchedCommBatch checkSyncPage(String platform, Page page) {
        String url = safeUrl(page);
        String label = ScoringModels.platformLabel(platform);
        if (!isAllowedDetailUrl(platform, url)) return missingList(platform);
        if (isVerificationUrl(platform, url)
                || (ScoringModels.PLATFORM_JOB51.equals(platform) && hasVisibleJob51Verification(page))
                || (ScoringModels.PLATFORM_ZHILIAN.equals(platform) && hasVisibleZhilianVerification(page))) {
            if (ScoringModels.PLATFORM_BOSS.equals(platform)
                    && com.zeqi.worker.boss.BossRiskDetector.isBossAccountRestrictedUrl(url)) {
                var risk = com.zeqi.worker.boss.BossRiskDetector.inspectPage(page);
                if (platformRiskCooldown != null) {
                    platformRiskCooldown.recordPause(platform, Instant.now(), risk.cooldownUntil(), risk.reason());
                }
                return FetchedCommBatch.riskPaused(platform,
                        risk.reason() != null ? risk.reason() : label + "账户访问受限（403），已自动暂停同步保护账号");
            }
            if (platformRiskCooldown != null) {
                platformRiskCooldown.recordPause(platform, Instant.now());
            }
            return FetchedCommBatch.riskPaused(platform, label + "需要安全验证，请完成验证后再同步");
        }
        boolean needsLogin = switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> isBossLoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_ZHILIAN -> isZhilianLoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_LIEPIN -> isLiepinLoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_JOB51 -> isJob51LoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_WPIN -> isWpinLoginOrVerifyUrl(url);
            case ScoringModels.PLATFORM_GXRC -> com.zeqi.worker.gxrc.GxrcReadPage.isLoginUrl(url);
            default -> false;
        };
        if (needsLogin && playwrightManager != null) {
            if (ScoringModels.PLATFORM_WPIN.equals(platform)) {
                playwrightManager.invalidateWpinLogin();
            } else if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
                playwrightManager.invalidateGxrcLogin();
            } else {
                playwrightManager.markLoginExpired(toManagerPlatformKey(platform));
            }
        }
        return needsLogin ? FetchedCommBatch.skippedNotLoggedIn(platform, label + "登录已失效，请重新登录后再同步") : null;
    }

    public static boolean isWpinLoginOrVerifyUrl(String rawUrl) {
        URI uri = parseUri(rawUrl);
        if (uri == null) return false;
        String host = lower(uri.getHost());
        String path = lower(uri.getPath());
        return (host.equals("wpinjobs.com") || host.endsWith(".wpinjobs.com"))
                && (path.contains("/members/login") || path.contains("/members/register")
                || isVerificationUrl(ScoringModels.PLATFORM_WPIN, rawUrl));
    }

    private FetchedCommBatch fetchWpinComm(Page page) {
        WpinReadPage applications = WpinReadPage.navigate(page, WPIN_ORIGIN + WPIN_APPLY_PATH, 700);
        FetchedCommBatch failure = checkWpinCommPage(applications, WPIN_APPLY_PATH, "apply_jobs_list", "投递记录");
        if (failure != null) return failure;

        WpinReadPage interviews = WpinReadPage.fetchInPage(page, WPIN_ORIGIN + WPIN_INTERVIEW_PATH);
        failure = checkWpinCommPage(interviews, WPIN_INTERVIEW_PATH, "interview_list", "面试邀请");
        if (failure != null) return failure;

        WpinReadPage attention = WpinReadPage.fetchInPage(page, WPIN_ORIGIN + WPIN_ATTENTION_PATH);
        failure = checkWpinCommPage(attention, WPIN_ATTENTION_PATH, "attention_me_", "简历浏览记录");
        if (failure != null) return failure;

        Map<String, FetchedCommItem> merged = new LinkedHashMap<>();
        for (FetchedCommItem item : parseWpinInterviewHtml(interviews.html())) {
            merged.merge(item.externalThreadKey(), item, (previous, candidate) -> {
                LocalDateTime candidateAt = candidate.lastActivityAt();
                LocalDateTime previousAt = previous.lastActivityAt();
                return candidateAt != null && (previousAt == null || candidateAt.isAfter(previousAt))
                        ? candidate : previous;
            });
        }
        for (FetchedCommItem item : parseWpinApplyHtml(applications.html())) {
            merged.merge(item.externalThreadKey(), item, (previous, application) -> {
                LocalDateTime previousAt = previous.lastActivityAt();
                LocalDateTime appliedAt = application.lastActivityAt();
                boolean older = previousAt != null && appliedAt != null && appliedAt.isBefore(previousAt);
                return PlatformCommSyncService.COMM_REJECTED.equals(application.commStatus()) && !older
                        ? application : previous;
            });
        }
        for (FetchedCommItem item : parseWpinAttentionHtml(attention.html())) {
            merged.putIfAbsent(item.externalThreadKey(), item);
        }

        List<FetchedCommItem> items = new ArrayList<>(merged.values());
        int unread = items.stream().mapToInt(FetchedCommItem::unreadCount).sum();
        return new FetchedCommBatch(ScoringModels.PLATFORM_WPIN, STATUS_SUCCESS,
                items.isEmpty() ? "暂无外聘网投递或面试记录" : ("读取 " + items.size() + " 条"), unread, items);
    }

    private FetchedCommBatch checkWpinCommPage(WpinReadPage response, String path, String marker, String label) {
        String platform = ScoringModels.PLATFORM_WPIN;
        if (response.isRiskPage() || isVerificationUrl(platform, response.finalUrl())) {
            if (platformRiskCooldown != null) platformRiskCooldown.recordPause(platform, Instant.now());
            return FetchedCommBatch.riskPaused(platform, "外聘网需要完成安全验证后再同步");
        }
        if (response.isLoginPage()) {
            playwrightManager.invalidateWpinLogin();
            return FetchedCommBatch.skippedNotLoggedIn(platform, "外聘网登录已失效，请重新登录后再同步");
        }
        if (!response.isSuccess() || !response.isAtPath(path)
                || !(response.html().contains(marker) || isWpinEmptyList(response.html()))) {
            return FetchedCommBatch.error(platform, "外聘网" + label + "读取失败，已保留上次同步结果");
        }
        return null;
    }

    private FetchedJobDetail fetchWpinSingleDetail(Page page, String targetUrl, String externalJobKey) {
        page.navigate(targetUrl, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        page.waitForTimeout(800);
        String landedUrl = safeUrl(page);
        String html = safeContent(page);
        String title = safeTitle(page);
        if (WpinCollector.isAliyunWafOrSliderPage(landedUrl, title, html)
                || isVerificationUrl(ScoringModels.PLATFORM_WPIN, landedUrl)) {
            if (platformRiskCooldown != null) platformRiskCooldown.recordPause(ScoringModels.PLATFORM_WPIN, Instant.now());
            return FetchedJobDetail.riskPaused("外聘网详情页需要安全验证，已暂停保护账号");
        }
        if (isWpinLoginOrVerifyUrl(landedUrl)) {
            playwrightManager.invalidateWpinLogin();
            return FetchedJobDetail.notLoggedIn("外聘网登录态已失效，请重新登录后再试");
        }
        if (html.contains("该职位已关闭") || html.contains("该职位不存在") || html.contains("职位已下线")) {
            return FetchedJobDetail.closed("外聘网该岗位已关闭或下线");
        }
        if (!externalJobKey.equals(detailJobKey(ScoringModels.PLATFORM_WPIN, landedUrl))) {
            return wrongJobPage();
        }
        WpinCollector.WpinDetailDraft detail = WpinCollector.parseDetailPageHtml(html, landedUrl);
        String jobName = cleanHtmlInline(firstMatchGroupLocal(html, "(?is)<div[^>]*class=[\"'][^\"']*\\bjobname\\b[^\"']*[\"'][^>]*>(.*?)</div>"));
        String companyName = cleanHtmlInline(firstMatchGroupLocal(html, "(?is)<div[^>]*class=[\"'][^\"']*\\bcomname\\b[^\"']*[\"'][^>]*>(.*?)</div>"));
        LinkedHashSet<String> mergedTags = new LinkedHashSet<>();
        if (detail.getWelfareTags() != null) mergedTags.addAll(detail.getWelfareTags());
        if (detail.getJobLabels() != null) mergedTags.addAll(detail.getJobLabels());
        return new FetchedJobDetail(
                STATUS_SUCCESS,
                "已读取外聘网原岗详情",
                externalJobKey,
                null,
                isBlank(jobName) ? null : jobName,
                isBlank(companyName) ? null : companyName,
                detail.getSalary(),
                detail.getLocation(),
                detail.getExperience(),
                detail.getDegree(),
                detail.getIndustry(),
                detail.getCompanyScale(),
                detail.getCompanyNature(),
                detail.getCompanyAddress(),
                null,
                null,
                detail.getHrActiveStatus(),
                detail.getJobDescription(),
                !mergedTags.isEmpty()
                        ? com.zeqi.application.wpin.service.WpinService.writeJson(new ArrayList<>(mergedTags)) : null,
                landedUrl
        );
    }

    private FetchedJobDetail fetchGxrcSingleDetail(Page page, String targetUrl, String externalJobKey) {
        String canonicalUrl = com.zeqi.application.gxrc.GxrcJobKey.canonicalDetailUrl(externalJobKey);
        String urlToVisit = canonicalUrl != null ? canonicalUrl : targetUrl;
        com.zeqi.worker.gxrc.GxrcReadPage resp = com.zeqi.worker.gxrc.GxrcReadPage.navigateSameOrigin(
                page, urlToVisit, com.zeqi.worker.gxrc.GxrcReadPage.HOST_WWW, 600);
        var local = gxrcService == null ? null : gxrcService.findByExternalJobId(
                com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(externalJobKey));
        com.zeqi.worker.gxrc.GxrcReadPage.AvailabilityVerdict verdict =
                com.zeqi.worker.gxrc.GxrcReadPage.evaluateDetailAvailability(
                        externalJobKey, local == null ? null : local.getNumericPositionId(), resp.finalUrl(), resp.statusCode(), resp.title(), resp.body());
        if (verdict == com.zeqi.worker.gxrc.GxrcReadPage.AvailabilityVerdict.RISK_PAUSED) {
            if (platformRiskCooldown != null) {
                platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
            }
            return FetchedJobDetail.riskPaused("广西人才网详情页需要安全验证，已暂停保护账号");
        }
        if (verdict == com.zeqi.worker.gxrc.GxrcReadPage.AvailabilityVerdict.NOT_LOGGED_IN) {
            if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
            return FetchedJobDetail.notLoggedIn("广西人才网登录态已失效，请重新登录后再试");
        }
        if (verdict == com.zeqi.worker.gxrc.GxrcReadPage.AvailabilityVerdict.CLOSED) {
            return FetchedJobDetail.closed("广西人才网该岗位已下线或过期");
        }
        if (verdict != com.zeqi.worker.gxrc.GxrcReadPage.AvailabilityVerdict.ACTIVE) {
            return FetchedJobDetail.error("未能确认广西人才网岗位详情状态，保持原状态");
        }
        String landedKey = com.zeqi.application.gxrc.GxrcJobKey.extractGuidFromDetailUrl(resp.finalUrl());
        if (!isMatchingPlatformDetailKey(ScoringModels.PLATFORM_GXRC, externalJobKey, landedKey)) {
            return wrongJobPage();
        }
        com.zeqi.worker.gxrc.GxrcCollector.GxrcDetailDraft detail =
                com.zeqi.worker.gxrc.GxrcCollector.parseDetailPageHtml(resp.body(), resp.finalUrl(), null, null, null);
        LinkedHashSet<String> mergedTags = new LinkedHashSet<>();
        if (detail.getWelfareTags() != null) mergedTags.addAll(detail.getWelfareTags());
        if (detail.getJobLabels() != null) mergedTags.addAll(detail.getJobLabels());
        return new FetchedJobDetail(
                STATUS_SUCCESS,
                "已读取广西人才网原岗详情",
                landedKey,
                null,
                detail.getJobName(),
                detail.getCompanyName(),
                detail.getSalary(),
                detail.getLocation(),
                detail.getExperience(),
                detail.getDegree(),
                detail.getIndustry(),
                detail.getCompanyScale(),
                detail.getCompanyNature(),
                detail.getCompanyAddress(),
                detail.getHrName(),
                null,
                null,
                detail.getJobDescription(),
                !mergedTags.isEmpty()
                        ? com.zeqi.application.gxrc.service.GxrcService.writeJson(new ArrayList<>(mergedTags)) : null,
                resp.finalUrl()
        );
    }

    // ==================== 广西人才网（gxrc）投递进展、企业访问与 E01 守护直聊（M3.4 / M3.6） ====================

    public static final String GXRC_DELIVERY_API_PREFIX = "https://my.gxrc.com/api/my/delivery?state=0&ordertype=0&page=";
    public static final String GXRC_VISIT_API_URL = "https://my.gxrc.com/api/my/enterprisevisit?page=1&pageSize=20&state=0";
    public static final String GXRC_CHAT_LATEST_API_PREFIX = "https://my.gxrc.com/chat/api/im/latestsessions?page=1&size=20&positionId=0&_=";
    public static final String GXRC_CHAT_DIALOGUE_POS_PREFIX = "https://my.gxrc.com/chat/api/im/dialogueposition/ent";

    FetchedCommBatch fetchGxrcComm(Page page) {
        return fetchGxrcComm(page, false);
    }

    // 后台每次刷新首页，另轮转一页历史。手动同步完整翻页，达到上限明确告知。
    private final Map<String, Integer> gxrcNextPages = new java.util.concurrent.ConcurrentHashMap<>();

    FetchedCommBatch fetchGxrcComm(Page page, boolean recentOnly) {
        String platform = ScoringModels.PLATFORM_GXRC;
        if (page == null) {
            return FetchedCommBatch.error(platform, "浏览器标签页未就绪");
        }
        String currentUrl = safeUrl(page);
        if (!com.zeqi.worker.gxrc.GxrcReadPage.isSameOriginHost(currentUrl, com.zeqi.worker.gxrc.GxrcReadPage.HOST_MY)) {
            var nav = com.zeqi.worker.gxrc.GxrcReadPage.navigateSameOrigin(
                    page, com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.MY_HOME_URL,
                    com.zeqi.worker.gxrc.GxrcReadPage.HOST_MY, 600);
            FetchedCommBatch interrupt = checkGxrcCommInterrupt(nav);
            if (interrupt != null) return interrupt;
        }

        // 1. 先查 /api/my/info 核验登录与 SHA-256 切号守卫
        var infoResp = com.zeqi.worker.gxrc.GxrcReadPage.getJsonSameOrigin(
                page, com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.MY_INFO_API_URL,
                com.zeqi.worker.gxrc.GxrcReadPage.HOST_MY);
        FetchedCommBatch interrupt = checkGxrcCommInterrupt(infoResp);
        if (interrupt != null) return interrupt;
        if (!infoResp.ok() || infoResp.statusCode() != 200 || isBlank(infoResp.body())) {
            return FetchedCommBatch.error(platform, "未能确认广西人才网个人中心身份，已保留上次同步结果");
        }
        String accountScope = "default";
        try {
            JsonNode infoRoot = MAPPER.readTree(infoResp.body());
            if (infoRoot.path("code").asInt(0) == 401) {
                if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
                return FetchedCommBatch.skippedNotLoggedIn(platform, "广西人才网登录已失效，请重新登录后再同步");
            }
            JsonNode data = infoRoot.path("data");
            if (infoRoot.path("code").asInt(0) != 1 || !data.isObject()) {
                return FetchedCommBatch.error(platform, "广西人才网个人中心返回异常，已保留上次同步结果");
            }
            String seekerId = firstPositiveNumericJson(data, "jobSeekerID", "jobSeekerId", "userId");
            if (isBlank(seekerId)) {
                seekerId = com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.probeSeekerIdViaSearchOrigin(playwrightManager);
            }
            if (!isBlank(seekerId)) {
                if (gxrcService != null) {
                    var guard = gxrcService.verifyOrRecordAccountFingerprint(seekerId);
                    if (!guard.isAllowed()) {
                        return FetchedCommBatch.error(platform, guard.message());
                    }
                    if (!isBlank(guard.fingerprint())) {
                        accountScope = guard.fingerprint().substring(0, Math.min(8, guard.fingerprint().length()));
                    }
                } else {
                    String fp = com.zeqi.application.gxrc.service.GxrcService.hashAccountIdentity(seekerId);
                    if (!isBlank(fp)) accountScope = fp.substring(0, Math.min(8, fp.length()));
                }
            } else {
                return FetchedCommBatch.error(platform,
                        "未能核验广西人才网当前登录账号身份（无法确认是否切号），已暂停进展同步并保留本地记录");
            }
        } catch (Exception e) {
            return FetchedCommBatch.error(platform, "解析广西人才网账号信息失败");
        }

        // 每个来源独立翻页。异常时保留已核实的正向记录，不得把未读完的部分当成全量。
        Map<String, FetchedCommItem> merged = new LinkedHashMap<>();
        boolean sampled = false;
        for (boolean delivery : new boolean[]{true, false}) {
            Set<String> pageKeys = new HashSet<>();
            int received = 0;
            String cursorKey = accountScope + (delivery ? ":delivery" : ":visit");
            int historyPage = 2;
            for (int step = 1; step <= (recentOnly ? 2 : GXRC_COMM_PAGE_LIMIT); step++) {
                int p = recentOnly && step == 2 ? historyPage : step;
                String url = delivery ? GXRC_DELIVERY_API_PREFIX + p + "&pagesize=20"
                        : GXRC_VISIT_API_URL.replace("page=1&", "page=" + p + "&");
                var response = com.zeqi.worker.gxrc.GxrcReadPage.getJsonSameOrigin(
                        page, url, com.zeqi.worker.gxrc.GxrcReadPage.HOST_MY);
                interrupt = checkGxrcCommInterrupt(response);
                if (interrupt != null) return gxrcIncomplete(merged, interrupt.status(), interrupt.message());
                if (!response.ok() || response.statusCode() != 200) {
                    return gxrcIncomplete(merged, STATUS_ERROR, "进展列表读取失败");
                }
                try {
                    JsonNode root = MAPPER.readTree(response.body());
                    int code = root.path("code").asInt(-1);
                    if (code == 401) {
                        if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
                        return gxrcIncomplete(merged, STATUS_NOT_LOGGED_IN, "登录失效，请重新登录");
                    }
                    if (code == 429 || code == 403) {
                        if (platformRiskCooldown != null) platformRiskCooldown.recordPause(platform, Instant.now());
                        return gxrcIncomplete(merged, STATUS_RISK_PAUSED, "需要安全验证，已暂停读取");
                    }
                    JsonNode data = root.path("data");
                    JsonNode rows = data.path("items");
                    if (code != 1 || !rows.isArray() || data.path("pageIndex").asInt(1) != p)
                        return gxrcIncomplete(merged, STATUS_ERROR, "进展列表或页码异常");
                    int total = data.path("totalPages").asInt(0);
                    boolean more = data.path("hasNextPages").asBoolean(total > p);
                    if (rows.isEmpty() && (more || data.path("totalCount").asInt(0) > 0)
                            || total > 0 && more != (p < total)
                            || !pageKeys.add(rows.toString())) {
                        return gxrcIncomplete(merged, STATUS_PARTIAL, "进展分页不完整或重复");
                    }
                    if (delivery) {
                        var parsed = parseGxrcDeliveryPageJson(response.body(), accountScope, null);
                        if (!parsed.valid() || (!rows.isEmpty() && parsed.items().isEmpty()))
                            return gxrcIncomplete(merged, STATUS_PARTIAL, "投递记录未能完整识别");
                        for (var item : parsed.items())
                            merged.merge(item.externalThreadKey(), item, PlaywrightPlatformCommFetcher::mergeGxrcDeliveryItem);
                    } else {
                        var visits = parseGxrcEnterpriseVisitJson(response.body(), accountScope);
                        if (!rows.isEmpty() && visits.isEmpty()) return gxrcIncomplete(merged, STATUS_PARTIAL, "企业访问记录未能完整识别");
                        for (var visit : visits) merged.putIfAbsent(visit.externalThreadKey(), visit);
                    }
                    received += rows.size();
                    if (recentOnly && step == 2) {
                        gxrcNextPages.put(cursorKey, more && p < GXRC_COMM_PAGE_LIMIT ? p + 1 : 2);
                        sampled |= more || p > 2;
                        if (more || p > 2) break;
                    }
                    if (recentOnly && step == 1 && more) {
                        int next = gxrcNextPages.getOrDefault(cursorKey, 2);
                        historyPage = total <= 0 || total >= next ? next : 2;
                    }
                    if (!more) {
                        gxrcNextPages.remove(cursorKey);
                        if (data.has("totalCount") && data.path("totalCount").asInt(-1) != received)
                            return gxrcIncomplete(merged, STATUS_PARTIAL, "记录总数与分页不符");
                        break;
                    }
                    if (p == GXRC_COMM_PAGE_LIMIT) return gxrcIncomplete(merged, STATUS_PARTIAL, "本轮达到读取上限");
                    page.waitForTimeout(800);
                } catch (Exception ex) {
                    return gxrcIncomplete(merged, STATUS_ERROR, "进展列表格式异常");
                }
            }
        }

        // 4. E01 严格守护：在未通过手机未读核验前，严禁发起任何 latestsessions / dialogueposition 请求！
        //    绝对禁止打开 IM UI、加载云信 NIM SDK 或调用 /chat/api/im/account。
        if (gxrcChatSummaryVerifiedE01) {
            var chatResp = com.zeqi.worker.gxrc.GxrcReadPage.getJsonSameOrigin(
                    page, GXRC_CHAT_LATEST_API_PREFIX + System.currentTimeMillis(),
                    com.zeqi.worker.gxrc.GxrcReadPage.HOST_MY);
            if (chatResp != null && chatResp.ok() && chatResp.statusCode() == 200) {
                for (FetchedCommItem chatItem : parseGxrcLatestSessionsJson(chatResp.body(), accountScope, Map.of())) {
                    merged.putIfAbsent(chatItem.externalThreadKey(), chatItem);
                }
            }
        }

        return buildGxrcSuccessBatch(merged, sampled);
    }

    private static final int GXRC_COMM_PAGE_LIMIT = 20;

    private static FetchedCommBatch gxrcIncomplete(Map<String, FetchedCommItem> merged,
                                                    String status, String reason) {
        if (!merged.isEmpty() && STATUS_ERROR.equals(status)) status = STATUS_PARTIAL;
        return new FetchedCommBatch(ScoringModels.PLATFORM_GXRC, status,
                reason + "，未完整同步，已读取 " + merged.size() + " 项", 0, List.copyOf(merged.values()));
    }

    private static FetchedCommBatch buildGxrcSuccessBatch(Map<String, FetchedCommItem> merged,
                                                          boolean sampled) {
        List<FetchedCommItem> items = new ArrayList<>(merged.values());
        int unread = items.stream().mapToInt(FetchedCommItem::unreadCount).sum();
        return new FetchedCommBatch(
                ScoringModels.PLATFORM_GXRC,
                STATUS_SUCCESS,
                sampled ? "已同步近期进展，手动同步可查更多历史" :
                        items.isEmpty() ? "暂无广西人才网投递或企业访问记录" : ("读取 " + items.size() + " 条"),
                unread,
                items
        );
    }

    private FetchedCommBatch checkGxrcCommInterrupt(com.zeqi.worker.gxrc.GxrcReadPage resp) {
        if (resp == null) return null;
        if (resp.statusCode() == 403 || resp.statusCode() == 429
                || com.zeqi.worker.gxrc.GxrcReadPage.isRiskOrChallengePage(resp.finalUrl(), resp.title(), resp.body())) {
            if (platformRiskCooldown != null) {
                platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
            }
            return FetchedCommBatch.riskPaused(ScoringModels.PLATFORM_GXRC, "广西人才网需要完成安全验证后再同步");
        }
        if (resp.statusCode() == 401 || com.zeqi.worker.gxrc.GxrcReadPage.isLoginUrl(resp.finalUrl())) {
            if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
            return FetchedCommBatch.skippedNotLoggedIn(ScoringModels.PLATFORM_GXRC, "广西人才网登录已失效，请重新登录后再同步");
        }
        return null;
    }

    public record GxrcDeliveryPageResult(
            boolean valid,
            boolean loginRequired,
            boolean hasNextPages,
            List<FetchedCommItem> items
    ) {}

    /**
     * 解析 my.gxrc.com/api/my/delivery 响应（M3.4 / E02）：
     * - 用 deliveryID 幂等去重，按 positionGuid 聚合（positionID=0 绝不造键）；
     * - 仅映射已证实的 statusType：0 待查看、1 被查看、5 不合适（E02 未验证前绝不按 state=2 反推 statusType=2）；
     * - 保留 deliverTime 精度于 lastActivityLabel，绝不用 statusTime 冒充 deliverTime，绝不凭 isActive=false 判失败或停招。
     */
    public static GxrcDeliveryPageResult parseGxrcDeliveryPageJson(
            String jsonBody,
            String accountScope,
            Set<String> seenDeliveryIds
    ) {
        if (isBlank(jsonBody)) {
            return new GxrcDeliveryPageResult(false, false, false, List.of());
        }
        try {
            JsonNode root = MAPPER.readTree(jsonBody.trim());
            int code = root.path("code").asInt(0);
            if (code == 401) {
                return new GxrcDeliveryPageResult(false, true, false, List.of());
            }
            JsonNode data = root.path("data");
            JsonNode itemsNode = data.path("items");
            if (code != 1 || !data.isObject() || !itemsNode.isArray()) {
                return new GxrcDeliveryPageResult(false, false, false, List.of());
            }

            String scope = !isBlank(accountScope) ? accountScope.trim() : "default";
            Map<String, FetchedCommItem> grouped = new LinkedHashMap<>();
            for (JsonNode row : itemsNode) {
                if (row == null || !row.isObject()) continue;
                String deliveryId = firstPositiveNumericJson(row, "deliveryID", "deliveryId");
                if (!isBlank(deliveryId) && seenDeliveryIds != null && !seenDeliveryIds.add(deliveryId)) {
                    continue;
                }
                String guidHex = com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(
                        firstNonBlankText(row.path("positionGuid").asText(""), row.path("positionGUID").asText("")));
                if (guidHex == null) continue;

                String posName = com.zeqi.worker.gxrc.GxrcCollector.stripHtml(row.path("positionName").asText(""));
                String entName = com.zeqi.worker.gxrc.GxrcCollector.stripHtml(row.path("enterpriseName").asText(""));
                String salary = com.zeqi.worker.gxrc.GxrcCollector.stripHtml(
                        firstNonBlankText(row.path("paypackage").asText(""), row.path("payPackage").asText("")));

                int statusType = row.has("statusType") && !row.path("statusType").isNull()
                        ? row.path("statusType").asInt(-1) : -1;
                boolean entViewed = row.path("enterpriseViewFlag").asBoolean(false);
                String rawStatusText = com.zeqi.worker.gxrc.GxrcCollector.stripHtml(row.path("status").asText(""));

                // M3.4 / E02 严格枚举：仅已证实的 0/1/5 直接映射；其余未知状态保留原文等待人工确认，绝不推定面试
                String commStatus;
                String statusLabel;
                if (statusType == 5) {
                    commStatus = PlatformCommSyncService.COMM_REJECTED;
                    statusLabel = !isBlank(rawStatusText) ? rawStatusText : "不合适";
                } else if (statusType == 1 || entViewed) {
                    commStatus = PlatformCommSyncService.COMM_VIEWED;
                    statusLabel = !isBlank(rawStatusText) ? rawStatusText : "企业已查看";
                } else if (statusType == 0) {
                    commStatus = PlatformCommSyncService.COMM_APPLIED;
                    statusLabel = !isBlank(rawStatusText) ? rawStatusText : "待企业查看";
                } else {
                    commStatus = PlatformCommSyncService.COMM_APPLIED;
                    statusLabel = !isBlank(rawStatusText) ? (rawStatusText + "（待确认）") : "已投递（状态待确认）";
                }

                String deliverTimeRaw = row.path("deliverTime").asText("").trim();
                String statusTimeRaw = row.path("statusTime").asText("").trim();
                LocalDateTime statusAt = parseGxrcDateTime(statusTimeRaw);
                LocalDateTime activityAt = statusAt != null ? statusAt : parseGxrcDateTime(deliverTimeRaw);
                // 明确区分 deliverTime 精度与 statusTime：缺失 deliverTime 时不把 statusTime 伪装成投递日期
                String activityLabel = !isBlank(deliverTimeRaw)
                        ? ("投递日期 " + deliverTimeRaw)
                        : "投递日期未知";
                String preview = !isBlank(statusTimeRaw)
                        ? (statusLabel + "（状态更新 " + statusTimeRaw + "）")
                        : statusLabel;

                String threadKey = "gxrc:del:" + scope + ":" + guidHex;
                FetchedCommItem candidate = new FetchedCommItem(
                        ScoringModels.PLATFORM_GXRC,
                        threadKey,
                        com.zeqi.application.gxrc.GxrcJobKey.PREFIX + guidHex,
                        entName,
                        posName,
                        isBlank(salary) ? null : salary,
                        null,
                        null,
                        commStatus,
                        statusLabel,
                        0,
                        com.zeqi.application.scoring.service.ResumeSanitizer.sanitizeForExternalAi(preview),
                        false,
                        activityAt,
                        activityLabel,
                        com.zeqi.application.gxrc.GxrcJobKey.canonicalDetailUrl(guidHex),
                        "GXRC_DELIVERY",
                        "NONE", deliveryId
                );
                grouped.merge(threadKey, candidate, PlaywrightPlatformCommFetcher::mergeGxrcDeliveryItem);
            }

            int pageIndex = data.path("pageIndex").asInt(1);
            int totalPages = data.path("totalPages").asInt(0);
            boolean hasNext = data.has("hasNextPages")
                    ? data.path("hasNextPages").asBoolean(false)
                    : (totalPages > 0 && pageIndex < totalPages);
            return new GxrcDeliveryPageResult(true, false, hasNext, new ArrayList<>(grouped.values()));
        } catch (Exception e) {
            return new GxrcDeliveryPageResult(false, false, false, List.of());
        }
    }

    /** 不同投递批次先比投递日期，再比状态时间。编号仅用于同一时刻的稳定排序。 */
    public static int compareGxrcBatches(String aLabel, LocalDateTime aTime, String aId,
                                         String bLabel, LocalDateTime bTime, String bId) {
        LocalDateTime aDate = parseGxrcDateTime(Objects.toString(aLabel, "").replace("投递日期 ", ""));
        LocalDateTime bDate = parseGxrcDateTime(Objects.toString(bLabel, "").replace("投递日期 ", ""));
        if (aDate != null && bDate != null && !aDate.equals(bDate)) return aDate.compareTo(bDate);
        int order = Comparator.nullsFirst(LocalDateTime::compareTo).compare(aTime, bTime);
        if (order != 0) return order;
        return Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()).compare(aId, bId);
    }

    private static FetchedCommItem mergeGxrcDeliveryItem(FetchedCommItem prev, FetchedCommItem incoming) {
        if (prev == null) return incoming;
        if (incoming == null) return prev;
        LocalDateTime pa = prev.lastActivityAt();
        LocalDateTime ia = incoming.lastActivityAt();
        if (!isBlank(prev.deliveryEventId()) && !isBlank(incoming.deliveryEventId())
                && !prev.deliveryEventId().equals(incoming.deliveryEventId())) {
            int order = compareGxrcBatches(incoming.lastActivityLabel(), ia, incoming.deliveryEventId(),
                    prev.lastActivityLabel(), pa, prev.deliveryEventId());
            return order > 0 ? incoming : prev;
        }
        if (pa != null && ia != null) {
            if (ia.isBefore(pa)) return prev;
            if (ia.isAfter(pa)) {
                if (PlatformCommSyncService.COMM_REJECTED.equals(prev.commStatus())
                        && (PlatformCommSyncService.COMM_APPLIED.equals(incoming.commStatus())
                        || PlatformCommSyncService.COMM_VIEWED.equals(incoming.commStatus()))) {
                    return prev;
                }
                return incoming;
            }
        }
        if (PlatformCommSyncService.COMM_REJECTED.equals(incoming.commStatus())) return incoming;
        if (PlatformCommSyncService.COMM_REJECTED.equals(prev.commStatus())) return prev;
        return PlatformCommSyncService.commStatusRank(incoming.commStatus())
                >= PlatformCommSyncService.commStatusRank(prev.commStatus()) ? incoming : prev;
    }

    /**
     * 解析 my.gxrc.com/api/my/enterprisevisit：仅作为被动企业关注信号（externalJobKey=null、unread=0、lastMessageFromHr=false）。
     */
    public static List<FetchedCommItem> parseGxrcEnterpriseVisitJson(String jsonBody, String accountScope) {
        if (isBlank(jsonBody)) return List.of();
        try {
            JsonNode root = MAPPER.readTree(jsonBody.trim());
            if (root.path("code").asInt(0) != 1) return List.of();
            JsonNode itemsNode = root.path("data").path("items");
            if (!itemsNode.isArray()) return List.of();
            String scope = !isBlank(accountScope) ? accountScope.trim() : "default";
            Map<String, FetchedCommItem> out = new LinkedHashMap<>();
            for (JsonNode row : itemsNode) {
                if (row == null || !row.isObject()) continue;
                String entName = com.zeqi.worker.gxrc.GxrcCollector.stripHtml(row.path("enterpriseName").asText(""));
                if (isBlank(entName)) continue;
                String entGuid = com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(row.path("enterpriseGuid").asText(""));
                String entKey = entGuid != null ? entGuid : entName.toLowerCase(Locale.ROOT);
                String lastView = row.path("lastViewTime").asText("").trim();
                int viewCount = Math.max(1, row.path("viewCount").asInt(1));
                String preview = "企业查看了你的简历（共 " + viewCount + " 次）";
                String threadKey = "gxrc:visit:" + scope + ":" + entKey;
                out.putIfAbsent(threadKey, new FetchedCommItem(
                        ScoringModels.PLATFORM_GXRC,
                        threadKey,
                        null,
                        entName,
                        "谁看过我 · 企业关注",
                        null,
                        null,
                        null,
                        PlatformCommSyncService.COMM_VIEWED,
                        "企业查看简历",
                        0,
                        preview,
                        false,
                        parseGxrcDateTime(lastView),
                        !isBlank(lastView) ? lastView : null,
                        "https://my.gxrc.com/WhoViewedMe",
                        "GXRC_VISIT",
                        "NONE"
                ));
            }
            return new ArrayList<>(out.values());
        } catch (Exception e) {
            return List.of();
        }
    }

    public record GxrcDialoguePositionRef(
            String enterpriseId,
            String positionGuid,
            String positionName,
            String enterpriseName
    ) {}

    /**
     * 解析 my.gxrc.com/chat/api/im/latestsessions 与可选 dialogueposition 关联结果（M3.4 / E01 / E09）：
     * - 按 accountScope + accID/localID 生成独立 externalThreadKey（与 delivery/visit 隔离）；
     * - 仅当 dialogueposition 返回合法 GUID 且企业名与当前职位名与会话一致时才挂接 externalJobKey；
     *   仅凭企业名+岗位名或岗位已切换时保留 externalJobKey=null（候选态，不自动迁移投递阶段）；
     * - 【邀投递】/【新招呼】仅标注为 GXRC_CHAT_INVITE（绝不算已投递、邀面试或已读）；
     * - 摘要经 ResumeSanitizer 脱敏并截断，未确认发送方不标 HR 发言（lastMessageFromHr=false）。
     */
    public static List<FetchedCommItem> parseGxrcLatestSessionsJson(
            String jsonBody,
            String accountScope,
            Map<String, GxrcDialoguePositionRef> dialoguePosByEnterprise
    ) {
        if (isBlank(jsonBody)) return List.of();
        try {
            JsonNode root = MAPPER.readTree(jsonBody.trim());
            if (root.path("code").asInt(0) != 1) return List.of();
            JsonNode dataNode = root.path("data");
            if (!dataNode.isArray()) return List.of();
            String scope = !isBlank(accountScope) ? accountScope.trim() : "default";
            Map<String, FetchedCommItem> out = new LinkedHashMap<>();
            for (JsonNode row : dataNode) {
                if (row == null || !row.isObject()) continue;
                String sessionId = firstNonBlankText(row.path("accID").asText(""), row.path("localID").asText(""));
                if (isBlank(sessionId)) continue;
                String entName = com.zeqi.worker.gxrc.GxrcCollector.stripHtml(row.path("name").asText(""));
                String curPosName = com.zeqi.worker.gxrc.GxrcCollector.stripHtml(row.path("curPositionName").asText(""));
                String tagStr = com.zeqi.worker.gxrc.GxrcCollector.stripHtml(row.path("sessionTagString").asText(""));
                String lastContent = com.zeqi.worker.gxrc.GxrcCollector.stripHtml(row.path("lastContent").asText(""));
                String timeText = row.path("time").asText("").trim();
                long updateTs = row.path("updatetime").asLong(0L);
                LocalDateTime actAt = updateTs > 0
                        ? LocalDateTime.ofInstant(Instant.ofEpochMilli(updateTs > 1_000_000_000_000L ? updateTs : updateTs * 1000L), ZoneId.systemDefault())
                        : parseGxrcDateTime(timeText);

                boolean isInviteTag = tagStr.contains("邀投递") || tagStr.contains("新招呼");
                String rawSource = isInviteTag ? "GXRC_CHAT_INVITE" : "GXRC_CHAT";
                String commStatus = isInviteTag ? PlatformCommSyncService.COMM_APPLIED : PlatformCommSyncService.COMM_VIEWED;
                String statusLabel = isInviteTag ? "对方邀投递（待确认）" : "直聊摘要（待确认）";

                // E09 核对：dialogueposition 返回 GUID 时必须与当前企业和当前职位匹配，否则仅留候选（externalJobKey=null）
                String verifiedJobKey = null;
                String externalUrl = "https://my.gxrc.com/Chat";
                if (dialoguePosByEnterprise != null && !dialoguePosByEnterprise.isEmpty()) {
                    GxrcDialoguePositionRef ref = dialoguePosByEnterprise.get(sessionId);
                    if (ref == null && !isBlank(entName)) {
                        ref = dialoguePosByEnterprise.get(entName);
                    }
                    if (ref != null) {
                        String guidHex = com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(ref.positionGuid());
                        boolean companyMatch = isBlank(ref.enterpriseName()) || isBlank(entName)
                                || ref.enterpriseName().trim().equalsIgnoreCase(entName.trim());
                        boolean positionMatch = isBlank(ref.positionName()) || isBlank(curPosName)
                                || ref.positionName().trim().equalsIgnoreCase(curPosName.trim());
                        if (guidHex != null && companyMatch && positionMatch) {
                            verifiedJobKey = com.zeqi.application.gxrc.GxrcJobKey.PREFIX + guidHex;
                            externalUrl = com.zeqi.application.gxrc.GxrcJobKey.canonicalDetailUrl(guidHex);
                        }
                    }
                }

                String sanitizedPreview = com.zeqi.application.scoring.service.ResumeSanitizer.sanitizeForExternalAi(
                        !isBlank(lastContent) ? lastContent : tagStr);
                if (sanitizedPreview.length() > 80) {
                    sanitizedPreview = sanitizedPreview.substring(0, 80) + "…";
                }
                String threadKey = "gxrc:chat:" + scope + ":" + sessionId.trim();
                out.putIfAbsent(threadKey, new FetchedCommItem(
                        ScoringModels.PLATFORM_GXRC,
                        threadKey,
                        verifiedJobKey,
                        entName,
                        curPosName,
                        null,
                        null,
                        null,
                        commStatus,
                        statusLabel,
                        0,
                        sanitizedPreview,
                        false, // 未确定发送方，严禁标 lastMessageFromHr=true
                        actAt,
                        !isBlank(timeText) ? timeText : null,
                        externalUrl,
                        rawSource,
                        "NONE"
                ));
            }
            return new ArrayList<>(out.values());
        } catch (Exception e) {
            return List.of();
        }
    }

    private static LocalDateTime parseGxrcDateTime(String raw) {
        if (isBlank(raw)) return null;
        String s = raw.trim().replace('T', ' ');
        try {
            if (s.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")) {
                return LocalDateTime.parse(s, FLEX_DT);
            }
            if (s.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")) {
                return LocalDateTime.parse(s, FLEX_DT_MIN);
            }
            if (s.matches("\\d{4}-\\d{2}-\\d{2}")) {
                return java.time.LocalDate.parse(s).atStartOfDay();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String firstPositiveNumericJson(JsonNode obj, String... keys) {
        if (obj == null || !obj.isObject()) return null;
        for (String k : keys) {
            JsonNode n = obj.path(k);
            if (!n.isMissingNode() && !n.isNull()) {
                String s = n.asText("").trim();
                if (s.matches("\\d+") && !s.matches("0+")) return s;
            }
        }
        return null;
    }

    private static String firstNonBlankText(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    public static List<FetchedCommItem> parseWpinInterviewHtml(String html) {
        if (isBlank(html)) return List.of();
        String scope = sliceAfter(html, "interview_list_th");
        if (isWpinEmptyList(scope)) return List.of();
        List<FetchedCommItem> out = new ArrayList<>();
        String[] rows = scope.split("(?i)<div[^>]*class=[\"'][^\"']*(?:interview_list|J_hoverbut)[^\"']*[\"'][^>]*>");
        for (int i = 1; i < rows.length; i++) {
            String row = rows[i].length() > 3500 ? rows[i].substring(0, 3500) : rows[i];
            Matcher jm = WPIN_JOB_LINK_PATTERN.matcher(row);
            if (!jm.find()) continue;
            String jid = jm.group(2);
            String jobName = cleanHtmlInline(jm.group(3));
            Matcher cm = WPIN_COMPANY_LINK_PATTERN.matcher(row);
            String company = cm.find() ? cleanHtmlInline(cm.group(1)) : "";
            String plain = cleanHtmlInline(row);
            boolean unread = plain.contains("未查看") || plain.contains("未读");
            String ts = extractDateTimeToken(plain);
            LocalDateTime parsedWpinAt = parseWpinDateTime(ts);
            String wpinEventKey = PlatformCommSyncService.buildInterviewEventKey("wpin-iv", jid, ts);
            out.add(new FetchedCommItem(
                    ScoringModels.PLATFORM_WPIN,
                    "wpin:" + jid,
                    jid,
                    company,
                    jobName,
                    null,
                    null,
                    null,
                    PlatformCommSyncService.COMM_INTERVIEW_INVITED,
                    "面试邀请",
                    unread ? 1 : 0,
                    "收到外聘网面试邀请" + (isBlank(ts) ? "" : "（" + ts + "）"),
                    true,
                    parsedWpinAt,
                    ts,
                    WPIN_ORIGIN + WPIN_INTERVIEW_PATH,
                    "WPIN_INTERVIEW",
                    PlatformCommSyncService.CARD_INTERVIEW_CARD
            ).withInterviewSignal(PlatformCommSyncService.EVIDENCE_OFFICIAL_LABEL, wpinEventKey, parsedWpinAt));
        }
        return out;
    }

    public static List<FetchedCommItem> parseWpinApplyHtml(String html) {
        if (isBlank(html)) return List.of();
        String scope = sliceAfter(html, "apply_jobs_list_th");
        if (isWpinEmptyList(scope)) return List.of();
        List<FetchedCommItem> out = new ArrayList<>();
        String[] rows = scope.split("(?i)<div[^>]*class=[\"'][^\"']*(?:apply_jobs_list|J_hoverbut)[^\"']*[\"'][^>]*>");
        for (int i = 1; i < rows.length; i++) {
            String row = rows[i].length() > 3500 ? rows[i].substring(0, 3500) : rows[i];
            Matcher jm = WPIN_JOB_LINK_PATTERN.matcher(row);
            if (!jm.find()) continue;
            String jid = jm.group(2);
            String jobName = cleanHtmlInline(jm.group(3));
            Matcher cm = WPIN_COMPANY_LINK_PATTERN.matcher(row);
            String company = cm.find() ? cleanHtmlInline(cm.group(1)) : "";
            String plain = cleanHtmlInline(row);
            String status;
            String statusLabel;
            String snippet;
            if (plain.contains("不合适")) {
                status = PlatformCommSyncService.COMM_REJECTED;
                statusLabel = "不合适";
                snippet = "投递反馈：企业标记不合适";
            } else if (plain.contains("合适")) {
                status = PlatformCommSyncService.COMM_INTERESTED;
                statusLabel = "企业有意向";
                snippet = "投递反馈：企业标记合适";
            } else if (plain.contains("已下载简历")) {
                status = PlatformCommSyncService.COMM_INTERESTED;
                statusLabel = "企业已下载简历";
                snippet = "投递反馈：企业已下载简历";
            } else if (plain.contains("已查看") || plain.contains("待定") || plain.contains("浏览简历")) {
                status = PlatformCommSyncService.COMM_VIEWED;
                statusLabel = plain.contains("待定") ? "企业待定" : "企业已查看";
                snippet = plain.contains("待定") ? "投递反馈：企业待定" : "投递反馈：企业已查看简历";
            } else {
                status = PlatformCommSyncService.COMM_APPLIED;
                statusLabel = "已投递";
                snippet = "已投递简历（企业未查看）";
            }
            String ts = extractDateTimeToken(plain);
            out.add(new FetchedCommItem(
                    ScoringModels.PLATFORM_WPIN,
                    "wpin:" + jid,
                    jid,
                    company,
                    jobName,
                    null,
                    null,
                    null,
                    status,
                    statusLabel,
                    0,
                    snippet,
                    false,
                    parseWpinDateTime(ts),
                    ts,
                    WPIN_ORIGIN + "/jobs/jobs-show-" + jid + "-.htm",
                    "WPIN_APPLY",
                    PlatformCommSyncService.CARD_NONE
            ));
        }
        return out;
    }

    public static List<FetchedCommItem> parseWpinAttentionHtml(String html) {
        if (isBlank(html)) return List.of();
        String scope = sliceAfter(html, "attention_me_th");
        if (isWpinEmptyList(scope)) return List.of();
        List<FetchedCommItem> out = new ArrayList<>();
        String[] rows = scope.split("(?i)<div[^>]*class=[\"'][^\"']*(?:attention_me_list|J_hoverbut)[^\"']*[\"'][^>]*>");
        for (int i = 1; i < rows.length; i++) {
            String row = rows[i].length() > 3500 ? rows[i].substring(0, 3500) : rows[i];
            Matcher cm = WPIN_COMPANY_LINK_PATTERN.matcher(row);
            if (!cm.find()) continue;
            String company = cleanHtmlInline(cm.group(1));
            if (isBlank(company)) continue;
            String plain = cleanHtmlInline(row);
            boolean downloaded = plain.contains("已下载");
            String ts = extractDateTimeToken(plain);
            out.add(new FetchedCommItem(
                    ScoringModels.PLATFORM_WPIN,
                    "wpin:att:" + company,
                    null,
                    company,
                    "企业关注了你的简历",
                    null,
                    null,
                    null,
                    downloaded ? PlatformCommSyncService.COMM_INTERESTED : PlatformCommSyncService.COMM_VIEWED,
                    downloaded ? "企业已下载简历" : "企业查看了简历",
                    0,
                    downloaded ? "该企业已下载你的简历" : "该企业查看了你的简历",
                    false,
                    parseWpinDateTime(ts),
                    ts,
                    WPIN_ORIGIN + WPIN_ATTENTION_PATH,
                    "WPIN_ATTENTION",
                    PlatformCommSyncService.CARD_NONE
            ));
        }
        return out;
    }

    private static boolean isWpinEmptyList(String html) {
        return html.contains("list_empty") || html.contains("res_empty");
    }

    private static String sliceAfter(String html, String marker) {
        int idx = html.indexOf(marker);
        return idx >= 0 ? html.substring(idx) : html;
    }

    private static String cleanHtmlInline(String raw) {
        if (isBlank(raw)) return "";
        return raw.replaceAll("(?s)<[^>]+>", " ").replace("&nbsp;", " ").replace("&amp;", "&").replaceAll("\\s+", " ").trim();
    }

    private static String firstMatchGroupLocal(String text, String pattern) {
        if (isBlank(text)) return null;
        Matcher m = Pattern.compile(pattern).matcher(text);
        return m.find() && m.groupCount() >= 1 ? m.group(1) : null;
    }

    private static String extractDateTimeToken(String text) {
        if (isBlank(text)) return null;
        Matcher m = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}(?:\\s+\\d{2}:\\d{2}(?::\\d{2})?)?)").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static LocalDateTime parseWpinDateTime(String ts) {
        if (isBlank(ts)) return null;
        String trimmed = ts.trim();
        try {
            if (trimmed.length() == 16) return LocalDateTime.parse(trimmed, FLEX_DT_MIN);
            if (trimmed.length() == 19) return LocalDateTime.parse(trimmed, FLEX_DT);
            if (trimmed.length() == 10) return java.time.LocalDate.parse(trimmed).atStartOfDay();
        } catch (Exception ignored) {}
        return null;
    }

    private static String safeTitle(Page page) {
        try { return page != null && page.title() != null ? page.title() : ""; } catch (Exception ignored) { return ""; }
    }

    private static String safeContent(Page page) {
        try { return page != null && page.content() != null ? page.content() : ""; } catch (Exception ignored) { return ""; }
    }

    private static URI parseUri(String rawUrl) {
        if (isBlank(rawUrl)) return null;
        try {
            return URI.create(rawUrl.trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    private static String safeUrl(Page page) {
        try {
            return page != null && page.url() != null ? page.url() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String toManagerPlatformKey(String platform) {
        String norm = ScoringModels.normalizePlatform(platform);
        return ScoringModels.PLATFORM_JOB51.equals(norm) ? "51job" : norm;
    }

    private static boolean isRejectedProgress(String text) {
        return !isBlank(text) && (text.contains("未通过") || text.contains("不通过")
                || text.contains("不合适") || text.contains("未录用") || text.contains("已拒绝")
                || text.equals("拒绝") || text.contains("已结束") || text.contains("取消面试")
                || text.contains("面试取消") || text.contains("已取消"));
    }

    /**
     * IM 自由聊天正文仅用于识别明确拒绝/已回复/已投递，绝不凭“线上面试/现场面试/约面试”等聊天关键词推定面试邀请。
     */
    private static String progressFromChatMessage(String text, boolean fromHr, boolean confirmedFromHr) {
        if (confirmedFromHr && isRejectedProgress(text)) return PlatformCommSyncService.COMM_REJECTED;
        return fromHr ? PlatformCommSyncService.COMM_REPLIED : PlatformCommSyncService.COMM_APPLIED;
    }

    /**
     * 仅用于平台官方结构化状态标签/系统前缀（如智联投递反馈状态列、51job 申请状态列、智联会话系统 preTitle），
     * 严禁喂入自由聊天正文，且不包含“线上面试/现场面试/视频面试/电话面试”等沟通方式描述词。
     */
    private static boolean isStructuredInterviewStatusTag(String raw) {
        if (isBlank(raw)) return false;
        String text = raw.trim().replaceAll("^[\\[【\\s]+|[\\]】\\s]+$", "");
        if (text.isEmpty() || text.length() > 24) return false;
        if (isRejectedProgress(text) || text.contains("暂无面试") || text.contains("?") || text.contains("？")
                || text.contains("是否") || text.contains("能否") || text.contains("可否")
                || text.matches("(?s).*吗[\\s。!！]*$")) {
            return false;
        }
        return text.equals("面试") || text.equals("约面") || text.equals("已约面")
                || text.contains("面试邀请") || text.contains("邀请面试") || text.contains("邀面试")
                || text.contains("面试邀约") || text.contains("待面试") || text.contains("已接受面试")
                || text.contains("邀请您参加面试") || text.contains("邀请你参加面试");
    }

    private static String extractJob51Id(String href) {
        if (isBlank(href)) return null;
        Matcher m1 = JOB51_ID_HTML.matcher(href);
        if (m1.find()) return m1.group(1);
        Matcher m2 = JOB51_ID_PARAM.matcher(href);
        if (m2.find()) return m2.group(1);
        return null;
    }

    private static String extractLiepinJobId(String href) {
        if (isBlank(href)) return null;
        Matcher m = LIEPIN_JOB_ID.matcher(href);
        return m.find() ? m.group(1) : null;
    }

    private static JsonNode firstArray(JsonNode... candidates) {
        for (JsonNode n : candidates) {
            if (n != null && n.isArray()) return n;
        }
        return null;
    }

    private static String readText(JsonNode node, String... keys) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        for (String k : keys) {
            JsonNode v = node.path(k);
            if (!v.isMissingNode() && !v.isNull()) {
                String s = v.asText(null);
                if (s != null && !s.isBlank() && !"null".equalsIgnoreCase(s)) return s.trim();
            }
        }
        return null;
    }

    private static LocalDateTime epochToDateTime(long ts) {
        if (ts <= 0) return null;
        long ms = ts < 100_000_000_000L ? ts * 1000L : ts;
        try {
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static LocalDateTime parseFlexibleDateTime(String raw) {
        if (isBlank(raw)) return null;
        String s = raw.trim().replace('T', ' ');
        try {
            if (s.matches("\\d{10,13}")) return epochToDateTime(Long.parseLong(s));
            if (s.length() >= 19) return LocalDateTime.parse(s.substring(0, 19), FLEX_DT);
            if (s.length() >= 16) return LocalDateTime.parse(s.substring(0, 16), FLEX_DT_MIN);
            if (s.matches("\\d{4}-\\d{2}-\\d{2}")) return LocalDateTime.parse(s + " 00:00", FLEX_DT_MIN);
        } catch (Exception ignored) {}
        return null;
    }

    private static int parsePositiveInt(String raw) {
        if (isBlank(raw)) return 0;
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return 0;
        try {
            return Math.max(0, Integer.parseInt(digits));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String buildSyntheticKey(String prefix, String a, String b) {
        String sa = a != null ? a.trim() : "";
        String sb = b != null ? b.trim() : "";
        if (sa.isEmpty() && sb.isEmpty()) return null;
        return prefix + ":" + sa + "|" + sb;
    }

    private static String strVal(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() || "null".equalsIgnoreCase(s) ? null : s;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (!isBlank(v)) return v.trim();
        }
        return null;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
