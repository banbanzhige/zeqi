package com.zeqi.worker.gxrc;

import com.microsoft.playwright.Page;
import com.zeqi.application.gxrc.GxrcJobKey;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import static com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformExpectationProvider;
import com.zeqi.application.scoring.service.PlatformFavoriteSyncer;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.PlatformWebReadUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.time.Instant;
import java.util.*;

/**
 * 广西人才网（gxrc）只读「求职意向探测（M3.1）」与「职位收藏夹全量分页同步（M3.2）」实现。
 * <p>
 * 严格单向只读（my.gxrc.com → 择栖），严守调研 3.5 与工程红线：
 * 1. 先查 /api/my/info 核验登录态并触发 SHA-256 切号守卫；切号冲突立即中止，不改动任何旧绑定或旧收藏；
 * 2. 求职意向解析 /api/resumepart/career?resumeid=<id> 与 /api/resume/affirmjobintension/0，
 *    按启用标志读取最多 3 项职业意向，稳定键区分账号/简历/职业/城市；仅完整读取后设置 authoritativeComplete=true；
 * 3. 收藏夹分页读取 /api/my/mycollection?page=N&pagesize=15，兼容 enterPriseGuid 拼写与 addTime，
 *    绝不凭 positionState 推断 platformClosed 或 platformActiveConfirmed；仅同账号确认取全后设置 confirmedApiOk=true & truncated=false。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GxrcPlatformFeedProvider implements PlatformExpectationProvider, PlatformFavoriteSyncer {

    public static final String MY_HOME_URL = "https://my.gxrc.com/";
    public static final String MY_INFO_API_URL = "https://my.gxrc.com/api/my/info";
    public static final String RESUME_LIST_API_URL = "https://my.gxrc.com/api/resume/resumelist";
    public static final String CAREER_API_PREFIX = "https://my.gxrc.com/api/resumepart/career?resumeid=";
    public static final String AFFIRM_INTENSION_API_URL = "https://my.gxrc.com/api/resume/affirmjobintension/0";
    public static final String FAVORITES_API_PREFIX = "https://my.gxrc.com/api/my/mycollection?page=";
    public static final int FAVORITES_PAGE_SIZE = 15;
    public static final int MAX_FAVORITE_PAGES = 40;

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private GxrcService gxrcService;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    public void setGxrcServiceForTesting(GxrcService gxrcService) {
        this.gxrcService = gxrcService;
    }

    public void setPlatformRiskCooldownForTesting(PlatformRiskCooldown platformRiskCooldown) {
        this.platformRiskCooldown = platformRiskCooldown;
    }

    @Override
    public boolean supportsExpectationDetection(String platform) {
        return ScoringModels.PLATFORM_GXRC.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public boolean supportsFavoriteSync(String platform) {
        return ScoringModels.PLATFORM_GXRC.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public ExpectationDetectionResult detectExpectations(String platform) {
        if (playwrightManager == null) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR, "浏览器管理器未就绪");
        }
        if (!playwrightManager.isLoggedIn(ScoringModels.PLATFORM_GXRC)
                && !playwrightManager.hasSavedSession(ScoringModels.PLATFORM_GXRC)) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_NOT_LOGGED_IN,
                    "请先登录广西人才网后再同步自选求职意向");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(ScoringModels.PLATFORM_GXRC, this::detectExpectationsInTab);
        } catch (Exception e) {
            log.warn("广西人才网只读探测求职意向失败: {}", e.getMessage());
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR,
                    "探测广西人才网求职意向失败，请确认登录状态后重试");
        }
    }

    @Override
    public FavoriteListFetchResult fetchFavoriteList(String platform) {
        if (playwrightManager == null) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR, "浏览器管理器未就绪");
        }
        if (!playwrightManager.isLoggedIn(ScoringModels.PLATFORM_GXRC)
                && !playwrightManager.hasSavedSession(ScoringModels.PLATFORM_GXRC)) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_NOT_LOGGED_IN,
                    "请先登录广西人才网后再同步职位收藏夹");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(ScoringModels.PLATFORM_GXRC, this::fetchFavoritesInTab);
        } catch (Exception e) {
            log.warn("广西人才网只读拉取职位收藏夹失败: {}", e.getMessage());
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR,
                    "读取广西人才网职位收藏夹失败，请确认登录状态后重试");
        }
    }

    // ==================== 浏览器标签页内同源只读执行 ====================

    public record MyAccountContext(
            String status,
            String message,
            String accountScope,
            String defaultResumeId,
            boolean accountIdentityVerified
    ) {
        boolean isOk() {
            return STATUS_SUCCESS.equals(status);
        }
    }

    ExpectationDetectionResult detectExpectationsInTab(Page page) {
        MyAccountContext ctx = ensureMyOriginAndVerifyAccount(page);
        if (!ctx.isOk()) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, ctx.status(), ctx.message());
        }

        String resumeId = ctx.defaultResumeId();
        boolean resumeLookupFailed = false;
        if (!isNonBlank(resumeId)) {
            GxrcReadPage listResp = GxrcReadPage.getJsonSameOrigin(page, RESUME_LIST_API_URL, GxrcReadPage.HOST_MY);
            String interrupt = checkApiInterrupt(listResp);
            if (interrupt != null) {
                return expectationInterruptError(interrupt);
            }
            if (listResp.ok() && listResp.statusCode() == 200) {
                var selection = GxrcPlatformResumeProvider.selectTargetResume(listResp.body(), null);
                resumeId = selection.resumeId();
                resumeLookupFailed = !selection.validPayload() || selection.conflictMessage() != null;
            } else {
                resumeLookupFailed = true;
            }
        }

        GxrcReadPage affirmResp = GxrcReadPage.getJsonSameOrigin(page, AFFIRM_INTENSION_API_URL, GxrcReadPage.HOST_MY);
        String affirmInterrupt = checkApiInterrupt(affirmResp);
        if (affirmInterrupt != null) {
            return expectationInterruptError(affirmInterrupt);
        }
        Boolean affirmed = affirmResp.ok() && affirmResp.statusCode() == 200 ? readAffirmation(affirmResp.body()) : null;
        boolean affirmOk = affirmed != null;

        if (!isNonBlank(resumeId)) {
            if (resumeLookupFailed) {
                return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR,
                        "未能完整读取广西人才网简历列表，已保留原有求职意向绑定");
            }
            if (!Boolean.FALSE.equals(affirmed) || !ctx.accountIdentityVerified()) {
                return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR,
                        "未能完整确认广西人才网求职意向，已保留原有绑定");
            }
            return ExpectationDetectionResult.success(ScoringModels.PLATFORM_GXRC,
                    "未在广西人才网检测到已创建在线简历与求职意向，你仍可直接按求职方向关键词采集",
                    List.of(), true);
        }

        GxrcReadPage careerResp = GxrcReadPage.getJsonSameOrigin(page, CAREER_API_PREFIX + resumeId, GxrcReadPage.HOST_MY);
        String careerInterrupt = checkApiInterrupt(careerResp);
        if (careerInterrupt != null) {
            return expectationInterruptError(careerInterrupt);
        }
        if (!careerResp.ok() || careerResp.statusCode() != 200) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR,
                    "未能完整读取广西人才网求职意向，已保留原有期望绑定，请稍后重试");
        }

        ParsedCareerExpectations parsed = parseCareerExpectations(
                careerResp.body(), affirmOk ? affirmResp.body() : null, ctx.accountScope(), resumeId);
        if (!parsed.validPayload()) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR,
                    "广西人才网求职意向响应结构异常，已保留原有期望绑定");
        }
        boolean authoritative = parsed.complete() && affirmOk && ctx.accountIdentityVerified();
        if (parsed.expectations().isEmpty()) {
            if (!authoritative) {
                return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR,
                        "未能完整确认广西人才网求职意向，已保留原有绑定");
            }
            return ExpectationDetectionResult.success(ScoringModels.PLATFORM_GXRC,
                    "未在广西人才网在线简历中检测到已启用的求职意向，你仍可直接按关键词采集",
                    List.of(), true);
        }
        String msg = authoritative
                ? ("已同步广西人才网 " + parsed.expectations().size() + " 条求职意向")
                : ("已读取广西人才网 " + parsed.expectations().size() + " 条求职意向（部分信息未完整返回，已保留原有绑定）");
        return ExpectationDetectionResult.success(ScoringModels.PLATFORM_GXRC, msg, parsed.expectations(), authoritative);
    }

    FavoriteListFetchResult fetchFavoritesInTab(Page page) {
        MyAccountContext ctx = ensureMyOriginAndVerifyAccount(page);
        if (!ctx.isOk()) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_GXRC, ctx.status(), ctx.message());
        }

        Map<String, PlatformFavoriteItem> dedup = new LinkedHashMap<>();
        Set<String> seenPageSignatures = new HashSet<>();
        boolean truncated = false;
        boolean confirmedComplete = false;
        int expectedTotal = -1;
        int expectedPages = -1;

        for (int pageNum = 1; pageNum <= MAX_FAVORITE_PAGES; pageNum++) {
            String url = FAVORITES_API_PREFIX + pageNum + "&pagesize=" + FAVORITES_PAGE_SIZE;
            GxrcReadPage resp = GxrcReadPage.getJsonSameOrigin(page, url, GxrcReadPage.HOST_MY);
            String interrupt = checkApiInterrupt(resp);
            if (interrupt != null) {
                if (pageNum == 1) {
                    return favoriteInterruptError(interrupt);
                }
                truncated = true;
                break;
            }
            if (!resp.ok() || resp.statusCode() != 200) {
                if (pageNum == 1) {
                    return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR,
                            "读取广西人才网职位收藏夹失败，已保留原有收藏标记");
                }
                truncated = true;
                break;
            }
            ParsedFavoritesPage parsed = parseFavoritesPageJson(resp.body());
            if (parsed.loginRequired()) {
                if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
                if (pageNum == 1) {
                    return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_NOT_LOGGED_IN,
                            "广西人才网登录态已失效，请重新登录");
                }
                truncated = true;
                break;
            }
            if (!parsed.valid()) {
                if (pageNum == 1) {
                    return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_GXRC, STATUS_ERROR,
                            "广西人才网收藏夹响应格式异常，已保留原有收藏标记");
                }
                truncated = true;
                break;
            }
            if (pageNum == 1) {
                expectedTotal = parsed.totalCount();
                expectedPages = parsed.totalPages();
            }
            if (parsed.pageIndex() != pageNum || parsed.totalCount() != expectedTotal
                    || parsed.totalPages() != expectedPages || expectedTotal < 0 || expectedPages < 0
                    || !seenPageSignatures.add(buildFavoritePageSignature(parsed.items()))) {
                truncated = true;
                break;
            }
            for (PlatformFavoriteItem item : parsed.items()) {
                if (dedup.putIfAbsent(item.externalJobKey(), item) != null) truncated = true;
            }
            if (!parsed.intact()) truncated = true;
            if (truncated || !parsed.hasNextPages() || parsed.items().isEmpty() || pageNum >= expectedPages) {
                confirmedComplete = !truncated && !parsed.hasNextPages() && dedup.size() == expectedTotal
                        && (expectedTotal == 0 ? pageNum == 1 && expectedPages <= 1 : pageNum == expectedPages);
                truncated = !confirmedComplete;
                break;
            }
            if (pageNum == MAX_FAVORITE_PAGES) {
                truncated = true;
            }
        }

        List<PlatformFavoriteItem> items = new ArrayList<>(dedup.values());
        boolean confirmedApiOk = confirmedComplete && !truncated && ctx.accountIdentityVerified();
        String msg;
        if (items.isEmpty()) {
            msg = confirmedApiOk ? "广西人才网职位收藏夹当前为空" : "未能确认广西人才网完整收藏列表";
        } else if (truncated) {
            msg = "已读取广西人才网 " + items.size() + " 条收藏岗位（列表未读完，仅合并已确认项）";
        } else if (!ctx.accountIdentityVerified()) {
            msg = "已读取广西人才网 " + items.size() + " 条收藏岗位（未确认账号身份，仅合并已确认项，保留原有收藏标记）";
        } else {
            msg = "已读取广西人才网 " + items.size() + " 条收藏岗位";
        }
        return new FavoriteListFetchResult(ScoringModels.PLATFORM_GXRC, STATUS_SUCCESS, msg, items, truncated, confirmedApiOk);
    }

    MyAccountContext ensureMyOriginAndVerifyAccount(Page page) {
        if (page == null) {
            return new MyAccountContext(STATUS_ERROR, "浏览器标签页未就绪", null, null, false);
        }
        String currentUrl = safeUrl(page);
        if (!GxrcReadPage.isSameOriginHost(currentUrl, GxrcReadPage.HOST_MY)) {
            GxrcReadPage nav = GxrcReadPage.navigateSameOrigin(page, MY_HOME_URL, GxrcReadPage.HOST_MY, 600);
            String interrupt = checkApiInterrupt(nav);
            if (interrupt != null) {
                return new MyAccountContext(interrupt, interruptMessage(interrupt), null, null, false);
            }
            if (!GxrcReadPage.isSameOriginHost(nav.finalUrl(), GxrcReadPage.HOST_MY)) {
                return new MyAccountContext(STATUS_ERROR, "未能进入广西人才网个人中心，请稍后重试", null, null, false);
            }
        }

        GxrcReadPage infoResp = GxrcReadPage.getJsonSameOrigin(page, MY_INFO_API_URL, GxrcReadPage.HOST_MY);
        String interrupt = checkApiInterrupt(infoResp);
        if (interrupt != null) {
            return new MyAccountContext(interrupt, interruptMessage(interrupt), null, null, false);
        }
        if (!infoResp.ok() || infoResp.statusCode() != 200 || !isNonBlank(infoResp.body())) {
            return new MyAccountContext(STATUS_ERROR, "未能确认广西人才网个人中心身份，请稍后重试", null, null, false);
        }

        try {
            JSONObject root = new JSONObject(infoResp.body().trim());
            int code = root.optInt("code", 0);
            if (code == 401) {
                if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
                return new MyAccountContext(STATUS_NOT_LOGGED_IN, "广西人才网登录态已失效，请重新登录", null, null, false);
            }
            JSONObject data = root.optJSONObject("data");
            if (code != 1 || data == null) {
                return new MyAccountContext(STATUS_ERROR, "广西人才网个人中心返回结构异常，已保留本地数据", null, null, false);
            }
            String seekerId = firstPositiveNumeric(data.opt("jobSeekerID"), data.opt("jobSeekerId"), data.opt("userId"));
            // 调研 3.2：/api/my/info 可能不含 jobSeekerID，需经 s.gxrc.com/api/User/Identity 独立只读补验账号身份
            if (!isNonBlank(seekerId)) {
                seekerId = probeSeekerIdViaSearchOrigin(playwrightManager);
            }
            String accountScope = "default";
            boolean accountVerified = false;
            if (isNonBlank(seekerId)) {
                if (gxrcService != null) {
                    GxrcService.AccountGuardResult guard = gxrcService.verifyOrRecordAccountFingerprint(seekerId);
                    if (!guard.isAllowed()) {
                        return new MyAccountContext(STATUS_ERROR, guard.message(), null, null, false);
                    }
                    if (isNonBlank(guard.fingerprint())) {
                        accountScope = guard.fingerprint().substring(0, Math.min(8, guard.fingerprint().length()));
                        accountVerified = true;
                    }
                } else {
                    String hashed = GxrcService.hashAccountIdentity(seekerId);
                    if (isNonBlank(hashed)) {
                        accountScope = hashed.substring(0, Math.min(8, hashed.length()));
                        accountVerified = true;
                    }
                }
            } else {
                // 已登记本机账号指纹却无法核验当前 jobSeekerID -> 暂停个人同步，绝不绕过切号守卫或反向撤销旧收藏/意向
                return new MyAccountContext(STATUS_ERROR,
                        "未能核验广西人才网当前登录账号身份（无法确认是否切号），已暂停个人同步并完整保留本地数据",
                        null, null, false);
            }
            String defaultResumeId = firstPositiveNumeric(
                    data.opt("defaultResumeId"), data.opt("defaultResumeID"), data.opt("resumeId"), data.opt("resumeID"));
            return new MyAccountContext(STATUS_SUCCESS, "OK", accountScope, defaultResumeId, accountVerified);
        } catch (Exception e) {
            return new MyAccountContext(STATUS_ERROR, "解析广西人才网个人中心信息失败", null, null, false);
        }
    }

    /**
     * 当 my.gxrc.com/api/my/info 未返回 jobSeekerID 时，通过受控后台临时页在 s.gxrc.com 同源只读探针获取 jobSeekerID。
     */
    public static String probeSeekerIdViaSearchOrigin(PlaywrightManager pm) {
        if (pm == null) return null;
        Page probePage = null;
        try {
            probePage = pm.openBackgroundReadOnlySubTab(ScoringModels.PLATFORM_GXRC, "广西人才网账号身份只读核验页");
            if (probePage == null) return null;
            if (!GxrcReadPage.isSameOriginHost(safeUrl(probePage), GxrcReadPage.HOST_SEARCH)) {
                GxrcReadPage nav = GxrcReadPage.navigateSameOrigin(probePage, "https://s.gxrc.com/", GxrcReadPage.HOST_SEARCH, 400);
                if (GxrcReadPage.isLoginUrl(nav.finalUrl())) return null;
            }
            GxrcReadPage idResp = GxrcReadPage.getJsonSameOrigin(probePage, GxrcCollector.IDENTITY_API_URL, GxrcReadPage.HOST_SEARCH);
            if (idResp == null || !idResp.ok() || idResp.statusCode() != 200 || !isNonBlank(idResp.body())) {
                return null;
            }
            JSONObject root = new JSONObject(idResp.body().trim());
            if (root.optInt("code", 0) != 1) return null;
            JSONObject data = root.optJSONObject("data");
            return data != null ? firstPositiveNumeric(data.opt("jobSeekerID"), data.opt("jobSeekerId")) : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (probePage != null) {
                try { probePage.close(); } catch (Exception ignored) {}
            }
        }
    }

    // ==================== 纯函数静态解析（供单元测试 100% 离线覆盖） ====================

    public record ParsedCareerExpectations(
            boolean validPayload,
            boolean complete,
            String workingState,
            List<DetectedExpectation> expectations
    ) {}

    /**
     * 解析 my.gxrc.com/api/resumepart/career 与 /api/resume/affirmjobintension/0：
     * - 最多提取 3 条启用状态的职业意向（expectCareer1..3）；
     * - 兼容 expectWorkPlaceIds / expectWorkPlaceName 数组及 expectIndustry1..3Names 数组；
     * - 稳定键格式：gxrc:<accountScope>:<resumeId>:<careerIdOrSlot>:<escapedCityScope>。
     */
    public static ParsedCareerExpectations parseCareerExpectations(
            String careerJson,
            String affirmJson,
            String accountScope,
            String resumeId
    ) {
        if (!isNonBlank(careerJson)) {
            return new ParsedCareerExpectations(false, false, null, List.of());
        }
        try {
            JSONObject root = new JSONObject(careerJson.trim());
            if (root.optInt("code", 0) != 1) {
                return new ParsedCareerExpectations(false, false, null, List.of());
            }
            Object rawData = root.opt("data");
            if (rawData == null || rawData == JSONObject.NULL) {
                return new ParsedCareerExpectations(false, false, null, List.of());
            }
            if (!(rawData instanceof JSONObject data)) {
                return new ParsedCareerExpectations(false, false, null, List.of());
            }
            if (data.opt("career") instanceof JSONObject nestedCareer && !hasAnyCareerSlotField(data)) {
                data = nestedCareer;
            }

            // 解析可选的求职意向确认态
            Boolean affirmHasExpect = readAffirmation(affirmJson);
            String returnedResume = firstPositiveNumeric(data.opt("resumeId"), data.opt("resumeID"));
            if (isNonBlank(returnedResume) && !returnedResume.equals(resumeId)) {
                return new ParsedCareerExpectations(false, false, null, List.of());
            }

            List<String> placeIds = filterPositiveLocationCodes(readStringArrayFlexible(data.opt("expectWorkPlaceIds")));
            List<String> placeNames = readStringArrayFlexible(data.opt("expectWorkPlaceName"));
            if (placeNames.isEmpty()) {
                placeNames = readStringArrayFlexible(data.opt("expectWorkPlaceNames"));
            }
            List<String> resolvedCityNames = resolveExpectationCityNames(placeIds, placeNames);
            String cityNameJoined = resolvedCityNames.isEmpty() ? null : String.join("、", resolvedCityNames);
            String primaryCityCode = placeIds.isEmpty() ? null : String.join(",", placeIds);

            ParsedCareerSalary parsedSalary = parseCareerSalary(data);
            String salaryDesc = parsedSalary.salaryDesc();
            Integer minK = parsedSalary.minK();
            Integer maxK = parsedSalary.maxK();

            String workingState = firstNonBlank(optText(data, "workingState"), optText(data, "workStatusName"));
            String acctToken = isNonBlank(accountScope) ? accountScope.trim() : "default";
            String resToken = isNonBlank(resumeId) ? resumeId.trim() : "0";
            String cityKeyToken = resolvedCityNames.isEmpty()
                    ? (placeIds.isEmpty() ? "any" : escapeIdentity(String.join(",", placeIds)))
                    : escapeIdentity(String.join(",", resolvedCityNames));

            List<DetectedExpectation> out = new ArrayList<>();
            Set<String> seenIds = new HashSet<>();
            for (int slot = 1; slot <= 3; slot++) {
                if (!isCareerSlotEnabled(data, slot)) {
                    continue;
                }
                int careerId = parseNonNegativeInt(data.opt("expectCareer" + slot));
                String careerName = GxrcCollector.stripHtml(firstNonBlank(
                        optText(data, "expectCareer" + slot + "Name"),
                        optText(data, "expectPosition" + slot + "Name")));
                if (!isNonBlank(careerName) && careerId <= 0) {
                    continue;
                }
                String effectiveName = isNonBlank(careerName) ? careerName : ("职业意向 #" + careerId);
                String careerToken = careerId > 0 ? String.valueOf(careerId) : ("slot" + slot + "_" + escapeIdentity(effectiveName));
                String expectId = "gxrc:" + acctToken + ":" + resToken + ":" + careerToken + ":" + cityKeyToken;
                if (!seenIds.add(expectId)) continue;

                String label = isNonBlank(cityNameJoined)
                        ? (effectiveName + " · " + cityNameJoined)
                        : effectiveName;
                String posCode = careerId > 0 ? String.valueOf(careerId) : null;
                String feedPath = careerId > 0 ? ("recommend:" + careerId) : null;

                out.add(new DetectedExpectation(
                        expectId,
                        label,
                        effectiveName,
                        posCode,
                        cityNameJoined,
                        primaryCityCode,
                        isNonBlank(salaryDesc) ? salaryDesc : null,
                        minK,
                        maxK,
                        feedPath
                ));
            }

            boolean explicitEmpty = Boolean.FALSE.equals(affirmHasExpect);
            for (int slot = 1; slot <= 3; slot++) {
                String key = "expectCareer" + slot;
                explicitEmpty &= data.has(key) && data.optInt(key, -1) == 0
                        && !isNonBlank(optText(data, key + "Name"));
            }
            boolean allSlots = true;
            for (int slot = 1; slot <= 3; slot++) {
                String key = "expectCareer" + slot;
                if (!data.has(key) || data.optInt(key, -1) < 0) allSlots = false;
            }
            return new ParsedCareerExpectations(true, allSlots && (!out.isEmpty() || explicitEmpty), workingState, out);
        } catch (Exception e) {
            return new ParsedCareerExpectations(false, false, null, List.of());
        }
    }

    public record ParsedFavoritesPage(
            boolean valid,
            boolean loginRequired,
            int pageIndex,
            int totalPages,
            int totalCount,
            boolean hasNextPages,
            boolean intact,
            List<PlatformFavoriteItem> items
    ) {}

    /**
     * 解析 my.gxrc.com/api/my/mycollection 分页响应：
     * - 兼容 enterPriseGuid 拼写；
     * - 保留 addTime 到 PlatformFavoriteItem.favoritedAt；
     * - 绝不凭 positionState 推断 platformClosed 或 platformActiveConfirmed。
     */
    public static ParsedFavoritesPage parseFavoritesPageJson(String jsonBody) {
        if (!isNonBlank(jsonBody)) {
            return new ParsedFavoritesPage(false, false, 0, 0, 0, false, false, List.of());
        }
        try {
            JSONObject root = new JSONObject(jsonBody.trim());
            int code = root.optInt("code", 0);
            if (code == 401) {
                return new ParsedFavoritesPage(false, true, 0, 0, 0, false, false, List.of());
            }
            JSONObject data = root.optJSONObject("data");
            if (code != 1 || data == null || !data.has("items") || !(data.opt("items") instanceof JSONArray arr)) {
                return new ParsedFavoritesPage(false, false, 0, 0, 0, false, false, List.of());
            }

            List<PlatformFavoriteItem> out = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String guidHex = GxrcJobKey.extractGuidHex(firstNonBlank(
                        optText(item, "positionGuid"), optText(item, "positionGUID")));
                if (guidHex == null || !seen.add(guidHex)) continue;

                String jobName = GxrcCollector.stripHtml(optText(item, "positionName"));
                String companyName = GxrcCollector.stripHtml(optText(item, "enterpriseName"));
                if (!isNonBlank(jobName)) continue;

                String salary = GxrcCollector.stripHtml(firstNonBlank(
                        optText(item, "payPackage"), optText(item, "paypackage")));
                String location = GxrcCollector.stripHtml(firstNonBlank(
                        optText(item, "workDistrict"), optText(item, "workPlace")));
                String exp = GxrcCollector.stripHtml(optText(item, "workAge"));
                String degree = GxrcCollector.stripHtml(firstNonBlank(
                        optText(item, "degree"), optText(item, "degreeName")));
                String industry = GxrcCollector.stripHtml(optText(item, "enterpriseIndustryName"));
                String scale = GxrcCollector.stripHtml(optText(item, "enterpriseEmployeeNumberName"));
                String nature = GxrcCollector.stripHtml(optText(item, "enterprisePropertyName"));
                String addTime = firstNonBlank(optText(item, "addTime"), optText(item, "createTime"));
                // 兼容拼写 enterPriseGuid / enterpriseGuid（仅作为扩展字段安全读取，绝不替代 positionGuid）
                String entGuid = GxrcJobKey.extractGuidHex(firstNonBlank(
                        optText(item, "enterPriseGuid"), optText(item, "enterpriseGuid")));

                List<String> labels = new ArrayList<>();
                for (String kw : readStringArrayFlexible(item.opt("positionKeywords"))) {
                    String clean = GxrcCollector.stripHtml(kw);
                    if (isNonBlank(clean) && clean.length() <= 24 && !labels.contains(clean)) {
                        labels.add(clean);
                    }
                }
                String labelsJson = labels.isEmpty() ? null : GxrcService.writeJson(labels);

                // M3.2 红线：严禁凭 positionState 推断 platformClosed 或 platformActiveConfirmed
                out.add(new PlatformFavoriteItem(
                        GxrcJobKey.PREFIX + guidHex,
                        entGuid,
                        jobName,
                        isNonBlank(companyName) ? companyName : "未知公司",
                        isNonBlank(salary) ? salary : null,
                        isNonBlank(location) ? location : null,
                        isNonBlank(exp) ? exp : null,
                        isNonBlank(degree) ? degree : null,
                        isNonBlank(industry) ? industry : null,
                        isNonBlank(scale) ? scale : null,
                        isNonBlank(nature) ? nature : null,
                        null,
                        null,
                        null,
                        GxrcJobKey.canonicalDetailUrl(guidHex),
                        labelsJson,
                        false,
                        false,
                        isNonBlank(addTime) ? addTime : null,
                        GxrcCollector.hasDeliveryEvidence(item)
                ));
            }

            int pageIndex = data.optInt("pageIndex", 1);
            int totalPages = data.optInt("totalPages", 0);
            int totalCount = data.optInt("totalCount", 0);
            boolean hasNext = data.has("hasNextPages")
                    ? data.optBoolean("hasNextPages", false)
                    : (totalPages > 0 && pageIndex < totalPages);
            return new ParsedFavoritesPage(true, false, pageIndex, totalPages, totalCount, hasNext,
                    arr.length() == out.size() && data.optInt("pageIndex", -1) > 0
                            && data.optInt("totalCount", -1) >= 0 && data.optInt("totalPages", -1) >= 0
                            && (!data.has("hasNextPages") || (data.opt("hasNextPages") instanceof Boolean
                            && hasNext == (pageIndex < totalPages))), out);
        } catch (Exception e) {
            return new ParsedFavoritesPage(false, false, 0, 0, 0, false, false, List.of());
        }
    }

    public static String extractDefaultResumeIdFromListJson(String jsonBody) {
        if (!isNonBlank(jsonBody)) return null;
        try {
            JSONObject root = new JSONObject(jsonBody.trim());
            if (root.optInt("code", 0) != 1) return null;
            JSONArray list = extractResumeListArray(root);
            if (list == null || list.isEmpty()) return null;
            String fallbackId = null;
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                String rid = firstPositiveNumeric(item.opt("resumeId"), item.opt("resumeID"), item.opt("id"));
                if (!isNonBlank(rid)) continue;
                if (fallbackId == null) fallbackId = rid;
                if (isTruthyFlag(item.opt("isDefault")) || isTruthyFlag(item.opt("defaultFlag"))) {
                    return rid;
                }
            }
            return fallbackId;
        } catch (Exception e) {
            return null;
        }
    }

    static JSONArray extractResumeListArray(JSONObject root) {
        if (root == null) return null;
        Object dataObj = root.opt("data");
        if (dataObj instanceof JSONArray arr) return arr;
        if (dataObj instanceof JSONObject data) {
            if (data.opt("resumeList") instanceof JSONArray arr) return arr;
            if (data.opt("items") instanceof JSONArray arr) return arr;
            if (data.opt("list") instanceof JSONArray arr) return arr;
        }
        if (root.opt("resumeList") instanceof JSONArray arr) return arr;
        return null;
    }

    // ==================== 内部工具 ====================

    /**
     * 校验意向槽位是否被显式禁用：
     * 注意 my.gxrc.com 实网字段 {@code isExpectCareer1..3} 表示「职位分类已升级待完善」告警标记（正常已完善意向恒为 false），
     * 绝不可将其误作“启用开关”过滤，否则所有正常账号都会同步出 0 条意向。
     */
    private static boolean isCareerSlotEnabled(JSONObject data, int slot) {
        String[] flagKeys = {
                "expectCareer" + slot + "Flag",
                "expectCareer" + slot + "Enabled",
                "career" + slot + "Flag"
        };
        for (String key : flagKeys) {
            if (data.has(key) && !data.isNull(key)) {
                return isTruthyFlag(data.opt(key));
            }
        }
        return true;
    }

    private static boolean hasAnyCareerSlotField(JSONObject data) {
        if (data == null) return false;
        for (int slot = 1; slot <= 3; slot++) {
            if (data.has("expectCareer" + slot) || data.has("expectCareer" + slot + "Name")
                    || data.has("expectPosition" + slot + "Name")) {
                return true;
            }
        }
        return data.has("expectWorkPlaceIds") || data.has("expectWorkPlaceName") || data.has("expectWorkPlaceNames");
    }

    private static List<String> filterPositiveLocationCodes(List<String> rawIds) {
        if (rawIds == null || rawIds.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String raw : rawIds) {
            if (!isNonBlank(raw)) continue;
            String trimmed = raw.trim();
            if (trimmed.matches("0+")) continue;
            if (!out.contains(trimmed)) out.add(trimmed);
        }
        return out;
    }

    public record ParsedCareerSalary(String salaryDesc, Integer minK, Integer maxK) {}

    /**
     * 解析 my.gxrc.com/api/resumepart/career 的真实薪资字段：
     * - expectSalaryVisible=true 在官网简历视图固定渲染为「面议」；
     * - salary 为实际月薪文案/数字（官网渲染为 `{salary}元/月`，可为 "6000-8000" 或单值 "8000"）；
     * - expectSalary 可能为薪资字典码（如 "809" -> "6-8K"）或文本区间（如 "8K-12K"）。
     */
    public static ParsedCareerSalary parseCareerSalary(JSONObject data) {
        if (data == null) return new ParsedCareerSalary(null, null, null);
        if (data.has("expectSalaryVisible") && !data.isNull("expectSalaryVisible")
                && isTruthyFlag(data.opt("expectSalaryVisible"))) {
            return new ParsedCareerSalary("面议", null, null);
        }
        String named = firstNonBlank(optText(data, "expectSalaryName"), optText(data, "salaryName"));
        if (isNonBlank(named) && !"0".equals(named)) {
            int[] range = PlatformWebReadUtils.parseSalaryKRange(named);
            return new ParsedCareerSalary(named, range != null ? range[0] : null, range != null ? range[1] : null);
        }
        String rawSalary = optText(data, "salary");
        if (isNonBlank(rawSalary) && !rawSalary.matches("0+")) {
            ParsedCareerSalary parsed = interpretSalaryToken(rawSalary, true);
            if (parsed.salaryDesc() != null) return parsed;
        }
        String rawExpectSalary = optText(data, "expectSalary");
        if (isNonBlank(rawExpectSalary) && !rawExpectSalary.matches("0+")) {
            String mappedLabel = GxrcDictionaries.paypackageLabelByCode(rawExpectSalary);
            if (mappedLabel != null) {
                int[] range = PlatformWebReadUtils.parseSalaryKRange(mappedLabel);
                return new ParsedCareerSalary(mappedLabel, range != null ? range[0] : null, range != null ? range[1] : null);
            }
            ParsedCareerSalary parsed = interpretSalaryToken(rawExpectSalary, false);
            if (parsed.salaryDesc() != null) return parsed;
        }
        return new ParsedCareerSalary(null, null, null);
    }

    private static ParsedCareerSalary interpretSalaryToken(String raw, boolean appendMonthlyUnitIfBare) {
        String clean = GxrcCollector.stripHtml(raw);
        if (!isNonBlank(clean) || clean.matches("0+")) {
            return new ParsedCareerSalary(null, null, null);
        }
        if (clean.contains("面议")) {
            return new ParsedCareerSalary("面议", null, null);
        }
        int[] range = PlatformWebReadUtils.parseSalaryKRange(clean);
        if (range != null) {
            String display = appendMonthlyUnitIfBare && clean.matches("\\d{4,6}\\s*[-~—至]\\s*\\d{4,6}")
                    ? (clean + "元/月") : clean;
            return new ParsedCareerSalary(display, range[0], range[1]);
        }
        if (clean.matches("\\d{4,6}")) {
            try {
                int yuan = Integer.parseInt(clean);
                if (yuan >= 1000 && yuan <= 500_000) {
                    int k = Math.max(1, Math.round(yuan / 1000f));
                    String display = appendMonthlyUnitIfBare ? (clean + "元/月") : (k + "K");
                    return new ParsedCareerSalary(display, k, k);
                }
            } catch (NumberFormatException ignored) {}
        }
        // 避免把未知的短字典码（如 "1" / "99"）原样当成薪资展示
        if (clean.matches("\\d{1,3}")) {
            return new ParsedCareerSalary(null, null, null);
        }
        return new ParsedCareerSalary(clean, null, null);
    }

    private static List<String> resolveExpectationCityNames(List<String> placeIds, List<String> placeNames) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String name : placeNames) {
            String clean = normalizeExpectationPlaceName(GxrcCollector.stripHtml(name));
            if (isNonBlank(clean) && !"不限".equals(clean) && !clean.matches("0+")) {
                out.add(clean);
            }
        }
        if (out.isEmpty()) {
            for (String code : placeIds) {
                String resolved = resolveCityCodeToName(code);
                if (isNonBlank(resolved)) {
                    out.add(resolved);
                }
            }
        }
        return new ArrayList<>(out);
    }

    private static String normalizeExpectationPlaceName(String raw) {
        if (!isNonBlank(raw)) return "";
        String s = raw.trim();
        if (s.startsWith("广西壮族自治区/")) {
            s = s.substring("广西壮族自治区/".length()).trim().replace("/", "·");
        } else if (s.startsWith("广西/")) {
            s = s.substring("广西/".length()).trim().replace("/", "·");
        }
        return s;
    }

    private static String resolveCityCodeToName(String code) {
        if (!isNonBlank(code)) return null;
        String c = code.trim();
        if (GxrcDictionaries.ALL_GUANGXI_CODE.equals(c)) return GxrcDictionaries.ALL_GUANGXI_NAME;
        String city = GxrcDictionaries.cityNameByCode(c);
        if (city != null) return city;
        GxrcDictionaries.DistrictOption dist = GxrcDictionaries.resolveDistrict(c, null);
        if (dist != null) {
            return isNonBlank(dist.parentCityName())
                    ? (dist.parentCityName() + "·" + dist.name())
                    : dist.name();
        }
        return null;
    }

    private static List<String> readStringArrayFlexible(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return List.of();
        List<String> out = new ArrayList<>();
        if (raw instanceof JSONArray arr) {
            for (int i = 0; i < arr.length(); i++) {
                Object v = arr.opt(i);
                if (v == null || v == JSONObject.NULL) continue;
                String s = String.valueOf(v).trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        } else {
            String s = String.valueOf(raw).trim();
            if (!s.isEmpty()) {
                for (String part : s.split("[,，、;；]+")) {
                    String p = part.trim();
                    if (!p.isEmpty() && !out.contains(p)) out.add(p);
                }
            }
        }
        return out;
    }

    private String checkApiInterrupt(GxrcReadPage resp) {
        if (resp == null) return null;
        if (resp.statusCode() == 403 || resp.statusCode() == 429
                || GxrcReadPage.isRiskOrChallengePage(resp.finalUrl(), resp.title(), resp.body())) {
            if (platformRiskCooldown != null) {
                platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
            }
            return STATUS_RISK_PAUSED;
        }
        if (resp.statusCode() == 401 || GxrcReadPage.isLoginUrl(resp.finalUrl())) {
            if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
            return STATUS_NOT_LOGGED_IN;
        }
        return null;
    }

    private static String interruptMessage(String status) {
        return switch (status) {
            case STATUS_NOT_LOGGED_IN -> "广西人才网登录态已失效，请重新登录";
            case STATUS_RISK_PAUSED -> "访问广西人才网个人中心时触发安全验证，已自动暂停保护账号";
            default -> "未能读取广西人才网个人中心数据，请稍后重试";
        };
    }

    private static ExpectationDetectionResult expectationInterruptError(String status) {
        return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_GXRC, status, interruptMessage(status));
    }

    private static FavoriteListFetchResult favoriteInterruptError(String status) {
        return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_GXRC, status, interruptMessage(status));
    }

    private static Boolean readAffirmation(String body) {
        try {
            JSONObject root = new JSONObject(body);
            Object flag = root.getJSONObject("data").opt("isExpectCareer");
            return root.optInt("code", 0) == 1 && flag instanceof Boolean value ? value : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String buildFavoritePageSignature(List<PlatformFavoriteItem> items) {
        StringBuilder sb = new StringBuilder();
        for (PlatformFavoriteItem it : items) {
            sb.append(it.externalJobKey()).append('|');
        }
        return sb.toString();
    }

    private static boolean isTruthyFlag(Object val) {
        if (val == null || val == JSONObject.NULL) return false;
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(val).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    private static int parseNonNegativeInt(Object val) {
        if (val == null || val == JSONObject.NULL) return 0;
        try {
            int n = val instanceof Number num ? num.intValue() : Integer.parseInt(String.valueOf(val).trim());
            return Math.max(0, n);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String firstPositiveNumeric(Object... vals) {
        for (Object v : vals) {
            if (v == null || v == JSONObject.NULL) continue;
            String s = String.valueOf(v).trim();
            if (s.matches("\\d+") && !s.matches("0+")) {
                return s;
            }
        }
        return null;
    }

    private static String escapeIdentity(String value) {
        if (value == null) return "";
        String norm = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .strip().replaceAll("(?U)\\s+", " ").toLowerCase(Locale.ROOT);
        return norm.replace("%", "%25").replace(":", "%3A");
    }

    private static String optText(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return "";
        Object v = obj.opt(key);
        return v != null ? String.valueOf(v).trim() : "";
    }

    private static String safeUrl(Page page) {
        try { return page.url() != null ? page.url() : ""; } catch (Exception e) { return ""; }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (isNonBlank(v)) return v.trim();
        }
        return "";
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }
}
