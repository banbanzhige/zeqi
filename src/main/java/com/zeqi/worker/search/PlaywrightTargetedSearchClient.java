package com.zeqi.worker.search;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.entity.Job51OptionEntity;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.dto.ExploreSearchModels;
import com.zeqi.application.scoring.dto.ExploreSearchModels.ExploreJobItemDto;
import com.zeqi.application.scoring.dto.ExploreSearchModels.PlatformReadinessDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.Job51PlatformJobAdapter;
import com.zeqi.application.scoring.platform.LiepinPlatformJobAdapter;
import com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter;
import com.zeqi.application.scoring.service.GeoLocationService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.TargetedPlatformSearchClient;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.soe.collector.IguopinSoeCollector;
import com.zeqi.application.soe.collector.Ncss24365SoeCollector;
import com.zeqi.application.soe.collector.SoeCollector;
import com.zeqi.worker.job51.Job51;
import com.zeqi.worker.liepin.Liepin;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.application.gxrc.GxrcJobKey;
import com.zeqi.worker.gxrc.GxrcCollector;
import com.zeqi.worker.gxrc.GxrcDictionaries;
import com.zeqi.worker.gxrc.GxrcReadPage;
import com.zeqi.worker.wpin.WpinCollector;
import com.zeqi.worker.zhilian.ZhiLian;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * T-44：基于 PlaywrightManager.callWithReadOnlyTab 的跨平台只读定向搜索实现。
 * <p>
 * 安全护栏：
 * 1. 全程使用短生命周期只读标签页，严格服从同账号串行调度，绝不修改平台期望、不发消息、不投递；
 * 2. 仅抓取每个选中平台的第 1 页卡片（最多 20 条），绝不自动逐条点击详情页；
 * 3. 登录失效、安全验证或风控冷却期立即停止该平台并返回明确人话原因，不阻断其他平台。
 */
@Slf4j
@Component
public class PlaywrightTargetedSearchClient implements TargetedPlatformSearchClient {

    private static final int DEFAULT_MAX_ITEMS = 20;
    private static final int MAX_ITEMS_CAP = 25;
    private static final int NAV_TIMEOUT_MS = 18_000;
    private static final int API_WAIT_MAX_MS = 7_500;

    @Autowired(required = false)
    private PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private BossService bossService;

    @Autowired(required = false)
    private ZhilianService zhilianService;

    @Autowired(required = false)
    private LiepinService liepinService;

    @Autowired(required = false)
    private Job51Service job51Service;

    @Autowired(required = false)
    private IguopinSoeCollector iguopinSoeCollector;

    @Autowired(required = false)
    private Ncss24365SoeCollector ncss24365SoeCollector;

    public void setPlaywrightManagerForTesting(PlaywrightManager playwrightManager) {
        this.playwrightManager = playwrightManager;
    }

    @Override
    public List<PlatformReadinessDto> listPlatformReadiness() {
        List<PlatformReadinessDto> out = new ArrayList<>();
        Instant now = Instant.now();
        for (String p : ScoringModels.ALL_PLATFORMS) {
            boolean isSoe = ScoringModels.PLATFORM_SOE.equals(p);
            boolean isWpin = ScoringModels.PLATFORM_WPIN.equals(p);
            boolean supportsLive = true;
            boolean requiresLogin = !isSoe && !isWpin;
            String mgrKey = toManagerPlatformKey(p);
            boolean loggedIn = !isSoe && playwrightManager != null && playwrightManager.isLoggedIn(mgrKey);
            boolean savedSession = !isSoe && playwrightManager != null && playwrightManager.hasSavedSession(mgrKey);
            boolean cooldown = platformRiskCooldown != null && platformRiskCooldown.isActive(p, now);

            boolean ready;
            String statusText;
            if (isSoe) {
                ready = iguopinSoeCollector != null || ncss24365SoeCollector != null;
                statusText = ready
                        ? "免登录公开源（国聘网 + 24365），纯 HTTP 只读实时查第 1 页"
                        : "央国企采集引擎未就绪";
            } else if (playwrightManager == null) {
                ready = false;
                statusText = "浏览器引擎未就绪";
            } else if (cooldown) {
                ready = false;
                statusText = "风控冷却保护中，暂不可发起实时搜索";
            } else if (requiresLogin && !loggedIn && !savedSession) {
                ready = false;
                statusText = "未登录，请先前往平台页扫码登录";
            } else if (loggedIn) {
                ready = true;
                statusText = "已登录，可只读查第 1 页";
            } else if (savedSession) {
                ready = true;
                statusText = "已存会话，可尝试只读查第 1 页";
            } else {
                ready = true;
                statusText = "免登录公开页，可只读查第 1 页";
            }

            out.add(PlatformReadinessDto.builder()
                    .platform(p)
                    .displayName(ScoringModels.platformLabel(p))
                    .shortLabel(ScoringModels.platformShortLabel(p))
                    .supportsLiveSearch(supportsLive)
                    .requiresLogin(requiresLogin)
                    .loggedIn(loggedIn)
                    .savedSession(savedSession)
                    .riskCooldown(cooldown)
                    .cooldownRemainSeconds(0L)
                    .readyForLiveSearch(ready)
                    .statusText(statusText)
                    .build());
        }
        return out;
    }

    @Override
    public LivePlatformSearchResult searchPlatformFirstPage(String rawPlatform, String query, String city, int maxItems) {
        long start = System.currentTimeMillis();
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        String q = safeTrim(query);
        int limit = Math.max(1, Math.min(MAX_ITEMS_CAP, maxItems > 0 ? maxItems : DEFAULT_MAX_ITEMS));

        if (q.isEmpty()) {
            return new LivePlatformSearchResult(platform, ExploreSearchModels.STATUS_SKIPPED, "搜索词为空", 0L, List.of());
        }
        if (ScoringModels.PLATFORM_SOE.equals(platform)) {
            return searchSoeFirstPage(q, city, limit, start);
        }
        if (playwrightManager == null) {
            return new LivePlatformSearchResult(platform, ExploreSearchModels.STATUS_ERROR,
                    "浏览器引擎未就绪，请稍后重试", elapsed(start), List.of());
        }
        if (platformRiskCooldown != null && platformRiskCooldown.isActive(platform, Instant.now())) {
            return new LivePlatformSearchResult(platform, ExploreSearchModels.STATUS_RISK_COOLDOWN,
                    ScoringModels.platformLabel(platform) + "处于风控冷却保护期，已跳过实时查询", elapsed(start), List.of());
        }

        String mgrKey = toManagerPlatformKey(platform);
        boolean requiresLogin = !ScoringModels.PLATFORM_WPIN.equals(platform);
        if (requiresLogin && !playwrightManager.isLoggedIn(mgrKey) && !playwrightManager.hasSavedSession(mgrKey)) {
            return new LivePlatformSearchResult(platform, ExploreSearchModels.STATUS_NOT_LOGGED_IN,
                    "尚未登录" + ScoringModels.platformLabel(platform) + "，请先扫码登录后再实时查找", elapsed(start), List.of());
        }

        try {
            return playwrightManager.callWithReadOnlyTab(mgrKey, page -> {
                try {
                    return switch (platform) {
                        case ScoringModels.PLATFORM_BOSS -> searchBossFirstPage(page, q, city, limit, start);
                        case ScoringModels.PLATFORM_ZHILIAN -> searchZhilianFirstPage(page, q, city, limit, start);
                        case ScoringModels.PLATFORM_LIEPIN -> searchLiepinFirstPage(page, q, city, limit, start);
                        case ScoringModels.PLATFORM_JOB51 -> searchJob51FirstPage(page, q, city, limit, start);
                        case ScoringModels.PLATFORM_WPIN -> searchWpinFirstPage(page, q, city, limit, start);
                        case ScoringModels.PLATFORM_GXRC -> searchGxrcFirstPage(page, q, city, limit, start);
                        default -> new LivePlatformSearchResult(platform, ExploreSearchModels.STATUS_SKIPPED,
                                "该平台暂不支持实时搜索", elapsed(start), List.of());
                    };
                } catch (Exception e) {
                    log.warn("跨平台定向只读搜索失败 (platform={}, query={}): {}", platform, q, e.getMessage());
                    return new LivePlatformSearchResult(platform, ExploreSearchModels.STATUS_ERROR,
                            "查询异常：" + friendlyReason(e), elapsed(start), List.of());
                }
            });
        } catch (Exception e) {
            log.warn("申请只读标签页执行定向搜索失败 (platform={}): {}", platform, e.getMessage());
            return new LivePlatformSearchResult(platform, ExploreSearchModels.STATUS_ERROR,
                    "未能打开只读页面：" + friendlyReason(e), elapsed(start), List.of());
        }
    }

    LivePlatformSearchResult searchBossFirstPage(Page page, String query, String city, int limit, long start) {
        String cityCode = resolveBossCityCode(city);
        String encodedQ = URLEncoder.encode(query, StandardCharsets.UTF_8);
        String url = "https://www.zhipin.com/web/geek/jobs?query=" + encodedQ
                + (isNonBlank(cityCode) ? "&city=" + URLEncoder.encode(cityCode, StandardCharsets.UTF_8) : "");

        List<ExploreJobItemDto> captured = new CopyOnWriteArrayList<>();
        AtomicBoolean apiReceived = new AtomicBoolean(false);
        AtomicReference<ApiPayloadVerdict> apiError = new AtomicReference<>();
        Consumer<Response> listener = resp -> {
            try {
                String rUrl = resp.url();
                if (rUrl == null || !rUrl.contains("/wapi/zpgeek/search/joblist.json")) return;
                String body = safeResponseText(resp);
                ApiPayloadVerdict verdict = classifySearchApiPayload(ScoringModels.PLATFORM_BOSS, resp.status(), body);
                if (verdict.isOk()) {
                    List<ExploreJobItemDto> parsed = parseBossSearchJson(body, limit);
                    if (!parsed.isEmpty()) {
                        captured.clear();
                        captured.addAll(parsed);
                    }
                    apiReceived.set(true);
                } else if (!apiReceived.get()) {
                    apiError.set(verdict);
                }
            } catch (Exception ignored) {}
        };

        page.onResponse(listener);
        try {
            page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(NAV_TIMEOUT_MS));
            waitForCondition(page, () -> !captured.isEmpty() || apiReceived.get() || apiError.get() != null || isBossBlocked(page), API_WAIT_MAX_MS);
            ApiPayloadVerdict err = apiError.get();
            String landedUrl = safeUrl(page);
            if ((err != null && err.isVerify()) || isSecurityVerifyUrl(landedUrl)) {
                if (com.zeqi.worker.boss.BossRiskDetector.isBossAccountRestrictedUrl(landedUrl)) {
                    var risk = com.zeqi.worker.boss.BossRiskDetector.inspectPage(page);
                    if (platformRiskCooldown != null) {
                        try {
                            platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now(), risk.cooldownUntil(), risk.reason());
                        } catch (Exception ignored) {}
                    }
                    return new LivePlatformSearchResult(ScoringModels.PLATFORM_BOSS, ExploreSearchModels.STATUS_VERIFY_REQUIRED,
                            risk.reason() != null ? risk.reason() : "Boss 直聘提示账户访问受限（403），已立即停止并跳过",
                            elapsed(start), List.of());
                }
                recordRiskCooldown(ScoringModels.PLATFORM_BOSS);
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_BOSS, ExploreSearchModels.STATUS_VERIFY_REQUIRED,
                        "触发 Boss 直聘安全验证，已立即停止并跳过", elapsed(start), List.of());
            }
            if ((err != null && err.isNotLoggedIn()) || isLoginPageUrl(ScoringModels.PLATFORM_BOSS, safeUrl(page))) {
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_BOSS, ExploreSearchModels.STATUS_NOT_LOGGED_IN,
                        "Boss 直聘登录态已失效，请重新登录后再试", elapsed(start), List.of());
            }
            if (captured.isEmpty() && !apiReceived.get()) {
                String reason = err != null && isNonBlank(err.message())
                        ? "Boss 直聘搜索接口异常：" + err.message()
                        : "Boss 直聘搜索接口未及时返回，请稍后重试";
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_BOSS, ExploreSearchModels.STATUS_ERROR,
                        reason, elapsed(start), List.of());
            }
            List<ExploreJobItemDto> items = trimLimit(captured, limit);
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_BOSS, ExploreSearchModels.STATUS_SUCCESS,
                    items.isEmpty() ? "未查到匹配岗位" : "已只读获取第 1 页 " + items.size() + " 条", elapsed(start), items);
        } finally {
            try { page.offResponse(listener); } catch (Exception ignored) {}
        }
    }

    LivePlatformSearchResult searchZhilianFirstPage(Page page, String query, String city, int limit, long start) {
        String cityCode = resolveZhilianCityCode(city);
        String url = ZhiLian.buildSearchUrl(isNonBlank(cityCode) ? cityCode : "0", "", query);

        List<ZhilianJobDataEntity> captured = new CopyOnWriteArrayList<>();
        AtomicBoolean apiReceived = new AtomicBoolean(false);
        AtomicReference<ApiPayloadVerdict> apiError = new AtomicReference<>();
        Consumer<Response> listener = resp -> {
            try {
                String rUrl = resp.url();
                if (rUrl == null) return;
                String lower = rUrl.toLowerCase(Locale.ROOT);
                if (!lower.contains("search/positions")) return;
                String body = safeResponseText(resp);
                ApiPayloadVerdict verdict = classifySearchApiPayload(ScoringModels.PLATFORM_ZHILIAN, resp.status(), body);
                if (verdict.isOk()) {
                    Map<String, ZhilianJobDataEntity> parsed = ZhiLian.parseSearchApiJson(body);
                    if (!parsed.isEmpty()) {
                        captured.clear();
                        captured.addAll(parsed.values());
                    }
                    apiReceived.set(true);
                } else if (!apiReceived.get()) {
                    apiError.set(verdict);
                }
            } catch (Exception ignored) {}
        };

        page.onResponse(listener);
        try {
            page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(NAV_TIMEOUT_MS));
            waitForCondition(page, () -> !captured.isEmpty() || apiReceived.get() || apiError.get() != null
                    || isSecurityVerifyUrl(safeUrl(page))
                    || isLoginPageUrl(ScoringModels.PLATFORM_ZHILIAN, safeUrl(page)), API_WAIT_MAX_MS);
            ApiPayloadVerdict err = apiError.get();
            if ((err != null && err.isVerify()) || isSecurityVerifyUrl(safeUrl(page))) {
                recordRiskCooldown(ScoringModels.PLATFORM_ZHILIAN);
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_ZHILIAN, ExploreSearchModels.STATUS_VERIFY_REQUIRED,
                        "触发智联安全验证，已立即停止", elapsed(start), List.of());
            }
            if ((err != null && err.isNotLoggedIn()) || isLoginPageUrl(ScoringModels.PLATFORM_ZHILIAN, safeUrl(page))) {
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_ZHILIAN, ExploreSearchModels.STATUS_NOT_LOGGED_IN,
                        "智联登录态已失效，请重新登录", elapsed(start), List.of());
            }
            // SSR 兜底读取 __INITIAL_STATE__.positionList
            boolean ssrFound = false;
            if (captured.isEmpty()) {
                try {
                    Object raw = page.evaluate("""
                            () => {
                              const st = window.__INITIAL_STATE__;
                              if (!st) return null;
                              const list = st.positionList || (st.searchResult && st.searchResult.list) || null;
                              return Array.isArray(list) ? JSON.stringify({ list }) : null;
                            }
                            """);
                    if (raw instanceof String json && !json.isBlank()) {
                        ssrFound = true;
                        Map<String, ZhilianJobDataEntity> ssr = ZhiLian.parseSearchApiJson(json);
                        captured.addAll(ssr.values());
                    }
                } catch (Exception ignored) {}
            }
            if (captured.isEmpty() && !apiReceived.get() && !ssrFound) {
                String reason = err != null && isNonBlank(err.message())
                        ? "智联搜索接口异常：" + err.message()
                        : "智联搜索接口未及时返回，请稍后重试";
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_ZHILIAN, ExploreSearchModels.STATUS_ERROR,
                        reason, elapsed(start), List.of());
            }
            List<ExploreJobItemDto> items = new ArrayList<>();
            for (ZhilianJobDataEntity e : captured) {
                if (items.size() >= limit) break;
                ExploreJobItemDto dto = fromZhilianEntity(e);
                if (dto != null) items.add(dto);
            }
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_ZHILIAN, ExploreSearchModels.STATUS_SUCCESS,
                    items.isEmpty() ? "未查到匹配岗位" : "已只读获取第 1 页 " + items.size() + " 条", elapsed(start), items);
        } finally {
            try { page.offResponse(listener); } catch (Exception ignored) {}
        }
    }

    LivePlatformSearchResult searchLiepinFirstPage(Page page, String query, String city, int limit, long start) {
        String cityCode = resolveLiepinCityCode(city);
        StringBuilder sb = new StringBuilder("https://www.liepin.com/zhaopin/?");
        if (isNonBlank(cityCode)) {
            String enc = URLEncoder.encode(cityCode, StandardCharsets.UTF_8);
            sb.append("city=").append(enc).append("&dq=").append(enc).append("&");
        }
        sb.append("key=").append(URLEncoder.encode(query, StandardCharsets.UTF_8));
        String url = sb.toString();

        List<LiepinEntity> captured = new CopyOnWriteArrayList<>();
        AtomicBoolean apiReceived = new AtomicBoolean(false);
        AtomicReference<ApiPayloadVerdict> apiError = new AtomicReference<>();
        Consumer<Response> listener = resp -> {
            try {
                String rUrl = resp.url();
                if (rUrl == null) return;
                if (!rUrl.contains("com.liepin.searchfront4c.pc-search-job")
                        || rUrl.contains("pc-search-job-cond-init")) return;
                String body = safeResponseText(resp);
                ApiPayloadVerdict verdict = classifySearchApiPayload(ScoringModels.PLATFORM_LIEPIN, resp.status(), body);
                if (verdict.isOk()) {
                    List<LiepinEntity> parsed = Liepin.parseSearchApiJson(body);
                    if (!parsed.isEmpty()) {
                        captured.clear();
                        captured.addAll(parsed);
                    }
                    apiReceived.set(true);
                } else if (!apiReceived.get()) {
                    apiError.set(verdict);
                }
            } catch (Exception ignored) {}
        };

        page.onResponse(listener);
        try {
            page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(NAV_TIMEOUT_MS));
            waitForCondition(page, () -> !captured.isEmpty() || apiReceived.get() || apiError.get() != null
                    || isSecurityVerifyUrl(safeUrl(page))
                    || isLoginPageUrl(ScoringModels.PLATFORM_LIEPIN, safeUrl(page)), API_WAIT_MAX_MS);
            ApiPayloadVerdict err = apiError.get();
            if ((err != null && err.isVerify()) || isSecurityVerifyUrl(safeUrl(page))) {
                recordRiskCooldown(ScoringModels.PLATFORM_LIEPIN);
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_LIEPIN, ExploreSearchModels.STATUS_VERIFY_REQUIRED,
                        "触发猎聘安全验证，已立即停止", elapsed(start), List.of());
            }
            if ((err != null && err.isNotLoggedIn()) || isLoginPageUrl(ScoringModels.PLATFORM_LIEPIN, safeUrl(page))) {
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_LIEPIN, ExploreSearchModels.STATUS_NOT_LOGGED_IN,
                        "猎聘登录态已失效，请重新登录", elapsed(start), List.of());
            }
            if (captured.isEmpty() && !apiReceived.get()) {
                String reason = err != null && isNonBlank(err.message())
                        ? "猎聘搜索接口异常：" + err.message()
                        : "猎聘搜索接口未及时返回，请稍后重试";
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_LIEPIN, ExploreSearchModels.STATUS_ERROR,
                        reason, elapsed(start), List.of());
            }
            List<ExploreJobItemDto> items = new ArrayList<>();
            for (LiepinEntity e : captured) {
                if (items.size() >= limit) break;
                ExploreJobItemDto dto = fromLiepinEntity(e);
                if (dto != null) items.add(dto);
            }
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_LIEPIN, ExploreSearchModels.STATUS_SUCCESS,
                    items.isEmpty() ? "未查到匹配岗位" : "已只读获取第 1 页 " + items.size() + " 条", elapsed(start), items);
        } finally {
            try { page.offResponse(listener); } catch (Exception ignored) {}
        }
    }

    LivePlatformSearchResult searchJob51FirstPage(Page page, String query, String city, int limit, long start) {
        String areaCode = resolveJob51AreaCode(city);
        StringBuilder sb = new StringBuilder("https://we.51job.com/pc/search?searchType=2&sortType=0");
        if (isNonBlank(areaCode)) {
            sb.append("&jobArea=").append(URLEncoder.encode(areaCode, StandardCharsets.UTF_8));
        }
        sb.append("&keyword=").append(URLEncoder.encode(query, StandardCharsets.UTF_8));
        String url = sb.toString();

        List<Job51Entity> captured = new CopyOnWriteArrayList<>();
        AtomicBoolean apiReceived = new AtomicBoolean(false);
        AtomicReference<ApiPayloadVerdict> apiError = new AtomicReference<>();
        Consumer<Response> listener = resp -> {
            try {
                String rUrl = resp.url();
                if (rUrl == null) return;
                if (!rUrl.contains("/api/job/search-pc")) return;
                String body = safeResponseText(resp);
                ApiPayloadVerdict verdict = classifySearchApiPayload(ScoringModels.PLATFORM_JOB51, resp.status(), body);
                if (verdict.isOk()) {
                    List<Job51Entity> parsed = Job51.parseSearchApiJson(body);
                    if (!parsed.isEmpty()) {
                        captured.clear();
                        captured.addAll(parsed);
                    }
                    apiReceived.set(true);
                } else if (!apiReceived.get()) {
                    apiError.set(verdict);
                }
            } catch (Exception ignored) {}
        };

        page.onResponse(listener);
        try {
            page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(NAV_TIMEOUT_MS));
            waitForCondition(page, () -> !captured.isEmpty() || apiReceived.get() || apiError.get() != null
                    || isSecurityVerifyUrl(safeUrl(page))
                    || isLoginPageUrl(ScoringModels.PLATFORM_JOB51, safeUrl(page)), API_WAIT_MAX_MS);
            ApiPayloadVerdict err = apiError.get();
            if ((err != null && err.isVerify()) || isSecurityVerifyUrl(safeUrl(page))) {
                recordRiskCooldown(ScoringModels.PLATFORM_JOB51);
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_JOB51, ExploreSearchModels.STATUS_VERIFY_REQUIRED,
                        "触发 51job 安全验证，已立即停止", elapsed(start), List.of());
            }
            if ((err != null && err.isNotLoggedIn()) || isLoginPageUrl(ScoringModels.PLATFORM_JOB51, safeUrl(page))) {
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_JOB51, ExploreSearchModels.STATUS_NOT_LOGGED_IN,
                        "51job 登录态已失效，请重新登录", elapsed(start), List.of());
            }
            if (captured.isEmpty() && !apiReceived.get()) {
                String reason = err != null && isNonBlank(err.message())
                        ? "51job 搜索接口异常：" + err.message()
                        : "51job 搜索接口未及时返回，请稍后重试";
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_JOB51, ExploreSearchModels.STATUS_ERROR,
                        reason, elapsed(start), List.of());
            }
            List<ExploreJobItemDto> items = new ArrayList<>();
            for (Job51Entity e : captured) {
                if (items.size() >= limit) break;
                ExploreJobItemDto dto = fromJob51Entity(e);
                if (dto != null) items.add(dto);
            }
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_JOB51, ExploreSearchModels.STATUS_SUCCESS,
                    items.isEmpty() ? "未查到匹配岗位" : "已只读获取第 1 页 " + items.size() + " 条", elapsed(start), items);
        } finally {
            try { page.offResponse(listener); } catch (Exception ignored) {}
        }
    }

    private LivePlatformSearchResult searchSoeFirstPage(String query, String city, int limit, long start) {
        if (iguopinSoeCollector == null && ncss24365SoeCollector == null) {
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_SOE, ExploreSearchModels.STATUS_ERROR,
                    "央国企公开源采集器未就绪", elapsed(start), List.of());
        }
        Map<String, ExploreJobItemDto> dedup = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();

        if (iguopinSoeCollector != null) {
            try {
                for (SoeCollector.CollectedSoeItem item : iguopinSoeCollector.searchFirstPage(query, city, limit)) {
                    ExploreJobItemDto dto = fromSoeItem(item);
                    if (dto != null) dedup.putIfAbsent(dto.getJobKey(), dto);
                }
            } catch (Exception e) {
                log.debug("国聘网实时定向搜索失败: {}", e.getMessage());
                errors.add("国聘网: " + friendlyReason(e));
            }
        }
        if (ncss24365SoeCollector != null && dedup.size() < limit) {
            try {
                for (SoeCollector.CollectedSoeItem item : ncss24365SoeCollector.searchFirstPage(query, city, limit)) {
                    ExploreJobItemDto dto = fromSoeItem(item);
                    if (dto != null) dedup.putIfAbsent(dto.getJobKey(), dto);
                    if (dedup.size() >= limit) break;
                }
            } catch (Exception e) {
                log.debug("24365 实时定向搜索失败: {}", e.getMessage());
                errors.add("24365: " + friendlyReason(e));
            }
        }

        List<ExploreJobItemDto> out = trimLimit(new ArrayList<>(dedup.values()), limit);
        if (out.isEmpty() && !errors.isEmpty()) {
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_SOE, ExploreSearchModels.STATUS_ERROR,
                    "央国企公开源暂不可达（" + String.join("；", errors) + "）", elapsed(start), List.of());
        }
        return new LivePlatformSearchResult(ScoringModels.PLATFORM_SOE, ExploreSearchModels.STATUS_SUCCESS,
                out.isEmpty() ? "未查到匹配的央国企岗位" : "已免登录实时获取 " + out.size() + " 条", elapsed(start), out);
    }

    public static ExploreJobItemDto fromSoeItem(SoeCollector.CollectedSoeItem item) {
        if (item == null || !isNonBlank(item.getJobKey()) || !isNonBlank(item.getJobName())) return null;
        BossService.SalaryInfo sInfo = BossService.parseSalary(item.getSalary());
        LinkedHashSet<String> labels = new LinkedHashSet<>();
        if (isNonBlank(item.getCompanyNature())) labels.add(item.getCompanyNature().trim());
        if (isNonBlank(item.getRecruitmentType())) {
            String rt = switch (item.getRecruitmentType().trim().toUpperCase(Locale.ROOT)) {
                case "CAMPUS" -> "校招";
                case "INTERN" -> "实习";
                case "SOCIAL" -> "社招";
                default -> "";
            };
            if (!rt.isEmpty()) labels.add(rt);
        }
        if (item.getJobLabels() != null) {
            for (String lbl : item.getJobLabels()) {
                if (isNonBlank(lbl)) labels.add(lbl.trim());
            }
        }
        String jd = item.getJobDescription();
        return ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_SOE)
                .platformLabel(ScoringModels.platformLabel(ScoringModels.PLATFORM_SOE))
                .jobKey(item.getJobKey().trim())
                .externalJobId(item.getJobKey().trim())
                .companyName(item.getCompanyName())
                .jobName(item.getJobName())
                .salary(item.getSalary())
                .parsedSalaryMedianK(sInfo != null ? sInfo.medianK : null)
                .location(item.getLocation())
                .experience(item.getExperience())
                .degree(item.getDegree())
                .rawDegree(safeTrim(item.getDegree()))
                .industry(item.getIndustry())
                .companyScale(item.getCompanyScale())
                .companyAddress(item.getCompanyAddress())
                .jobDescription(jd)
                .hasFullJd(isNonBlank(jd) && jd.trim().length() >= 60)
                .jobLabels(new ArrayList<>(labels))
                .jobUrl(item.getJobUrl())
                .publishedAt(item.getPublishedAt())
                .deadlineAt(item.getDeadlineAt())
                .entryType(item.getEntryType())
                .sourceOrigin(ExploreSearchModels.ORIGIN_LIVE)
                .build();
    }

    private LivePlatformSearchResult searchWpinFirstPage(Page page, String query, String city, int limit, long start) {
        String effectiveQ = isNonBlank(city) && !query.contains(city.trim()) ? (query + " " + city.trim()) : query;
        String url = WpinCollector.buildListUrl(effectiveQ, 1);
        page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(NAV_TIMEOUT_MS));
        try { page.waitForTimeout(1200); } catch (Exception ignored) {}
        if (isSecurityVerifyUrl(safeUrl(page))) {
            recordRiskCooldown(ScoringModels.PLATFORM_WPIN);
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_WPIN, ExploreSearchModels.STATUS_VERIFY_REQUIRED,
                    "触发外聘网安全校验，已立即停止", elapsed(start), List.of());
        }
        String html = page.content();
        List<WpinCollector.WpinCardDraft> cards = WpinCollector.parseListPageHtml(html);
        List<ExploreJobItemDto> items = new ArrayList<>();
        for (WpinCollector.WpinCardDraft card : cards) {
            if (items.size() >= limit) break;
            ExploreJobItemDto dto = fromWpinCard(card);
            if (dto != null) items.add(dto);
        }
        return new LivePlatformSearchResult(ScoringModels.PLATFORM_WPIN, ExploreSearchModels.STATUS_SUCCESS,
                items.isEmpty() ? "未查到匹配岗位" : "已只读获取第 1 页 " + items.size() + " 条", elapsed(start), items);
    }

    /**
     * 广西人才网（gxrc）首屏只读探索寻岗（M3.5）：
     * - 严格复用 GxrcDictionaries 广西地区守卫：指定区外城市时直接跳过不发查询；
     * - 未指定城市或「全国/不限」时允许显式按全广西（workPlace=[1]）做单页探索查询；
     * - 复用 SearchWithPush 同源 POST 与 GxrcJobKey 归一化，遇 401/403/429 立即停手。
     */
    LivePlatformSearchResult searchGxrcFirstPage(Page page, String query, String city, int limit, long start) {
        String trimmedCity = safeTrim(city);
        GxrcDictionaries.LocationResolution loc;
        if (trimmedCity.isEmpty() || "全国".equals(trimmedCity) || "不限".equals(trimmedCity)
                || "全广西".equals(trimmedCity) || "广西".equals(trimmedCity)) {
            loc = GxrcDictionaries.resolveSearchLocations(List.of(GxrcDictionaries.ALL_GUANGXI_CODE), List.of());
        } else {
            loc = GxrcDictionaries.resolveSearchLocations(List.of(trimmedCity), List.of());
            if (!loc.hasValidTarget()) {
                return new LivePlatformSearchResult(ScoringModels.PLATFORM_GXRC, ExploreSearchModels.STATUS_SKIPPED,
                        "所选城市「" + trimmedCity + "」不在广西范围内，广西人才网已自动跳过在线查询", elapsed(start), List.of());
            }
        }
        List<GxrcDictionaries.LocationQuerySlice> slices = loc.toQuerySlices();
        if (slices.isEmpty()) {
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_GXRC, ExploreSearchModels.STATUS_SKIPPED,
                    "广西人才网缺少有效的广西地区编码，已跳过在线查询", elapsed(start), List.of());
        }
        if (slices.size() != 1 || !loc.skippedInputs().isEmpty()) {
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_GXRC, ExploreSearchModels.STATUS_SKIPPED,
                    "请指定一个可识别的广西地区后再查询", elapsed(start), List.of());
        }
        GxrcDictionaries.LocationQuerySlice slice = slices.getFirst();
        GxrcCollector.SearchQueryParams params = GxrcCollector.SearchQueryParams.builder()
                .keyword(query)
                .page(1)
                .pageSize(Math.min(GxrcCollector.LOGGED_IN_PAGE_SIZE, Math.max(10, limit)))
                .workPlace(slice.workPlaceCodes())
                .businessDistinct(slice.businessDistinctCodes())
                .orderType(GxrcDictionaries.DEFAULT_ORDER_TYPE)
                .build();
        GxrcReadPage resp = GxrcReadPage.postJsonSameOrigin(
                page, GxrcCollector.SEARCH_API_URL, GxrcReadPage.HOST_SEARCH, GxrcCollector.buildSearchPayload(params));
        if (resp.statusCode() == 401 || GxrcReadPage.isLoginUrl(resp.finalUrl())) {
            if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_GXRC, ExploreSearchModels.STATUS_NOT_LOGGED_IN,
                    "广西人才网登录态已失效，请重新登录后再试", elapsed(start), List.of());
        }
        if (resp.statusCode() == 403 || resp.statusCode() == 429
                || GxrcReadPage.isRiskOrChallengePage(resp.finalUrl(), resp.title(), resp.body())) {
            recordRiskCooldown(ScoringModels.PLATFORM_GXRC);
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_GXRC, ExploreSearchModels.STATUS_VERIFY_REQUIRED,
                    "触发广西人才网安全验证，已立即停止", elapsed(start), List.of());
        }
        if (!resp.ok() || resp.statusCode() != 200) {
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_GXRC, ExploreSearchModels.STATUS_ERROR,
                    "广西人才网探索查询失败，请稍后重试", elapsed(start), List.of());
        }
        GxrcCollector.SearchPageResult parsed = GxrcCollector.parseSearchResponse(resp.body(), slice.parentCityHint());
        if (parsed.isLoginRequired()) {
            if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_GXRC, ExploreSearchModels.STATUS_NOT_LOGGED_IN,
                    "广西人才网登录态已失效，请重新登录后再试", elapsed(start), List.of());
        }
        if (!parsed.isValidResponse()) {
            return new LivePlatformSearchResult(ScoringModels.PLATFORM_GXRC, ExploreSearchModels.STATUS_ERROR,
                    "广西人才网返回格式异常", elapsed(start), List.of());
        }
        List<ExploreJobItemDto> items = new ArrayList<>();
        for (GxrcCollector.GxrcCardDraft card : parsed.getItems()) {
            if (items.size() >= limit) break;
            ExploreJobItemDto dto = fromGxrcCard(card);
            if (dto != null) items.add(dto);
        }
        String scopeLabel = isNonBlank(slice.parentCityHint()) ? slice.parentCityHint() : GxrcDictionaries.ALL_GUANGXI_NAME;
        return new LivePlatformSearchResult(ScoringModels.PLATFORM_GXRC, ExploreSearchModels.STATUS_SUCCESS,
                items.isEmpty()
                        ? "未查到匹配岗位（" + scopeLabel + "）"
                        : "已只读获取" + scopeLabel + "第 1 页 " + items.size() + " 条",
                elapsed(start), items);
    }

    // ==================== 静态解析转换器（便于离线单元测试覆盖） ====================

    public static List<ExploreJobItemDto> parseBossSearchJson(String body, int limit) {
        List<ExploreJobItemDto> out = new ArrayList<>();
        if (!isNonBlank(body)) return out;
        try {
            JSONObject root = new JSONObject(body);
            if (root.has("code") && root.optInt("code", -1) != 0) return out;
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return out;
            JSONArray arr = zpData.optJSONArray("jobList");
            if (arr == null) return out;

            for (int i = 0; i < arr.length() && out.size() < limit; i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String eid = safeTrim(item.optString("encryptJobId", item.optString("encryptId", "")));
                String jobName = safeTrim(item.optString("jobName", ""));
                if (eid.isEmpty() || jobName.isEmpty()) continue;
                String uid = safeTrim(item.optString("encryptBossId", item.optString("encryptUserId", "")));
                String jobKey = BossService.buildBossJobKey(eid, uid.isEmpty() ? null : uid, null);

                String cityName = safeTrim(item.optString("cityName", ""));
                String areaDistrict = safeTrim(item.optString("areaDistrict", ""));
                String biz = safeTrim(item.optString("businessDistrict", ""));
                if (biz.isEmpty()) biz = areaDistrict;
                String location = joinNonBlank("·", cityName, areaDistrict, biz.equals(areaDistrict) ? "" : biz);

                JSONObject gps = item.optJSONObject("gps");
                Double lng = readFiniteDouble(gps != null ? gps : item, "longitude", "lon", "lng");
                Double lat = readFiniteDouble(gps != null ? gps : item, "latitude", "lat");
                if (!GeoLocationService.isValidChinaCoord(lng, lat)) {
                    lng = null;
                    lat = null;
                }

                LinkedHashSet<String> labelSet = new LinkedHashSet<>();
                collectStrings(item.optJSONArray("skills"), labelSet);
                collectStrings(item.optJSONArray("welfareList"), labelSet);
                collectStrings(item.optJSONArray("jobLabels"), labelSet);
                labelSet.removeIf(l -> l.equals(cityName) || l.equals(item.optString("jobExperience", ""))
                        || l.equals(item.optString("jobDegree", "")));

                String salary = safeTrim(item.optString("salaryDesc", ""));
                BossService.SalaryInfo sInfo = BossService.parseSalary(salary);
                String activeTime = safeTrim(item.optString("activeTimeDesc", ""));
                if (activeTime.isEmpty() && item.optBoolean("bossOnline", false)) {
                    activeTime = "在线";
                }

                out.add(ExploreJobItemDto.builder()
                        .platform(ScoringModels.PLATFORM_BOSS)
                        .platformLabel(ScoringModels.platformLabel(ScoringModels.PLATFORM_BOSS))
                        .jobKey(jobKey)
                        .externalJobId(eid)
                        .encryptId(eid)
                        .encryptUserId(uid.isEmpty() ? null : uid)
                        .companyName(safeTrim(item.optString("brandName", "")))
                        .jobName(jobName)
                        .salary(salary)
                        .parsedSalaryMedianK(sInfo != null ? sInfo.medianK : null)
                        .location(location)
                        .district(biz.isEmpty() ? null : biz)
                        .experience(safeTrim(item.optString("jobExperience", "")))
                        .degree(safeTrim(item.optString("jobDegree", "")))
                        .rawDegree(safeTrim(item.optString("jobDegree", "")))
                        .industry(safeTrim(item.optString("brandIndustry", "")))
                        .companyScale(safeTrim(item.optString("brandScaleName", "")))
                        .financingStage(safeTrim(item.optString("brandStageName", "")))
                        .hrName(safeTrim(item.optString("bossName", "")))
                        .hrPosition(safeTrim(item.optString("bossTitle", "")))
                        .hrActiveStatus(activeTime.isEmpty() ? null : activeTime)
                        .jobLabels(new ArrayList<>(labelSet))
                        .jobUrl("https://www.zhipin.com/job_detail/" + eid + ".html")
                        .longitude(lng)
                        .latitude(lat)
                        .sourceOrigin(ExploreSearchModels.ORIGIN_LIVE)
                        .hasFullJd(false)
                        .build());
            }
        } catch (Exception e) {
            log.debug("解析 Boss 搜索列表 JSON 失败: {}", e.getMessage());
        }
        return out;
    }

    public static ExploreJobItemDto fromZhilianEntity(ZhilianJobDataEntity e) {
        if (e == null || !isNonBlank(e.getJobTitle())) return null;
        String key = ZhilianPlatformJobAdapter.buildZhilianJobKey(e);
        if (key.isEmpty()) return null;
        BossService.SalaryInfo sInfo = BossService.parseSalary(e.getSalary());
        String jd = e.getJobDescription();
        return ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .platformLabel(ScoringModels.platformLabel(ScoringModels.PLATFORM_ZHILIAN))
                .jobKey(key)
                .externalJobId(e.getJobId())
                .companyName(e.getCompanyName())
                .jobName(e.getJobTitle())
                .salary(e.getSalary())
                .parsedSalaryMedianK(sInfo != null ? sInfo.medianK : null)
                .location(e.getLocation())
                .district(e.getBusinessDistrict())
                .experience(e.getExperience())
                .degree(e.getDegree())
                .rawDegree(safeTrim(e.getDegree()))
                .industry(e.getIndustry())
                .companyScale(e.getCompanyScale())
                .financingStage(e.getFinancingStage())
                .companyAddress(e.getCompanyAddress())
                .hrName(e.getHrName())
                .hrPosition(e.getHrTitle())
                .hrActiveStatus(e.getHrActiveStatus())
                .jobDescription(jd)
                .hasFullJd(Integer.valueOf(1).equals(e.getJdComplete())
                        || (e.getLastDetailFetchedAt() != null && isNonBlank(jd)))
                .jobLabels(PreScreenScoringService.parseStringList(e.getJobLabels()))
                .jobUrl(e.getJobLink())
                .longitude(e.getLongitude())
                .latitude(e.getLatitude())
                .sourceOrigin(ExploreSearchModels.ORIGIN_LIVE)
                .build();
    }

    public static ExploreJobItemDto fromLiepinEntity(LiepinEntity e) {
        if (e == null || e.getJobId() == null || !isNonBlank(e.getJobTitle())) return null;
        String key = LiepinPlatformJobAdapter.buildLiepinJobKey(e);
        BossService.SalaryInfo sInfo = BossService.parseSalary(e.getJobSalaryText());
        return ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_LIEPIN)
                .platformLabel(ScoringModels.platformLabel(ScoringModels.PLATFORM_LIEPIN))
                .jobKey(key)
                .externalJobId(String.valueOf(e.getJobId()))
                .companyName(e.getCompName())
                .jobName(e.getJobTitle())
                .salary(e.getJobSalaryText())
                .parsedSalaryMedianK(sInfo != null ? sInfo.medianK : null)
                .location(e.getJobArea())
                .district(e.getBusinessDistrict())
                .experience(e.getJobExpReq())
                .degree(e.getJobEduReq())
                .rawDegree(safeTrim(e.getJobEduReq()))
                .industry(e.getCompIndustry())
                .companyScale(e.getCompScale())
                .financingStage(e.getFinancingStage())
                .hrName(e.getHrName())
                .hrPosition(e.getHrTitle())
                .hrActiveStatus(e.getHrActiveStatus())
                .jobLabels(PreScreenScoringService.parseStringList(e.getJobLabels()))
                .jobUrl(e.getJobLink())
                .sourceOrigin(ExploreSearchModels.ORIGIN_LIVE)
                .hasFullJd(false)
                .build();
    }

    public static ExploreJobItemDto fromJob51Entity(Job51Entity e) {
        if (e == null || e.getJobId() == null || !isNonBlank(e.getJobTitle())) return null;
        String key = Job51PlatformJobAdapter.buildJob51JobKey(e);
        BossService.SalaryInfo sInfo = BossService.parseSalary(e.getJobSalaryText());
        return ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_JOB51)
                .platformLabel(ScoringModels.platformLabel(ScoringModels.PLATFORM_JOB51))
                .jobKey(key)
                .externalJobId(String.valueOf(e.getJobId()))
                .companyName(e.getCompName())
                .jobName(e.getJobTitle())
                .salary(e.getJobSalaryText())
                .parsedSalaryMedianK(sInfo != null ? sInfo.medianK : null)
                .location(e.getJobArea())
                .district(e.getBusinessDistrict())
                .experience(e.getJobExpReq())
                .degree(e.getJobEduReq())
                .rawDegree(safeTrim(e.getJobEduReq()))
                .industry(e.getCompIndustry())
                .companyScale(e.getCompScale())
                .financingStage(e.getFinancingStage())
                .companyAddress(e.getCompanyAddress())
                .hrName(e.getHrName())
                .hrPosition(e.getHrTitle())
                .hrActiveStatus(e.getHrActiveStatus())
                .jobLabels(PreScreenScoringService.parseStringList(e.getJobLabels()))
                .jobUrl(e.getJobLink())
                .longitude(e.getLongitude())
                .latitude(e.getLatitude())
                .sourceOrigin(ExploreSearchModels.ORIGIN_LIVE)
                .hasFullJd(false)
                .build();
    }

    public static ExploreJobItemDto fromWpinCard(WpinCollector.WpinCardDraft card) {
        if (card == null || !isNonBlank(card.getExternalJobId()) || !isNonBlank(card.getJobName())) return null;
        BossService.SalaryInfo sInfo = BossService.parseSalary(card.getSalary());
        List<String> labels = new ArrayList<>();
        if (isNonBlank(card.getCountryRegion())) labels.add("驻外:" + card.getCountryRegion().trim());
        if (isNonBlank(card.getVisaSupport())) labels.add(card.getVisaSupport().trim());
        if (card.getWelfareTags() != null) labels.addAll(card.getWelfareTags());
        return ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_WPIN)
                .platformLabel(ScoringModels.platformLabel(ScoringModels.PLATFORM_WPIN))
                .jobKey("wpin:" + card.getExternalJobId().trim())
                .externalJobId(card.getExternalJobId().trim())
                .companyName(card.getCompanyName())
                .jobName(card.getJobName())
                .salary(card.getSalary())
                .parsedSalaryMedianK(sInfo != null ? sInfo.medianK : null)
                .location(isNonBlank(card.getLocation()) ? card.getLocation() : card.getCountryRegion())
                .experience(card.getExperience())
                .degree(card.getDegree())
                .rawDegree(safeTrim(card.getDegree()))
                .jobLabels(labels)
                .jobUrl(card.getSourceUrl())
                .sourceOrigin(ExploreSearchModels.ORIGIN_LIVE)
                .hasFullJd(false)
                .build();
    }

    public static ExploreJobItemDto fromGxrcCard(GxrcCollector.GxrcCardDraft card) {
        if (card == null || !isNonBlank(card.getJobName())) return null;
        String normKey = GxrcJobKey.normalize(card.getJobKey());
        String guidHex = GxrcJobKey.extractGuidHex(normKey != null ? normKey : card.getExternalJobId());
        if (guidHex == null) return null;
        BossService.SalaryInfo sInfo = BossService.parseSalary(card.getSalary());
        LinkedHashSet<String> labels = new LinkedHashSet<>();
        if (card.getWelfareTags() != null) labels.addAll(card.getWelfareTags());
        if (card.getJobLabels() != null) labels.addAll(card.getJobLabels());
        String location = card.getLocation();
        String district = null;
        if (isNonBlank(location)) {
            String[] locParts = location.trim().split("[·•・\\-/\\s]+");
            if (locParts.length >= 2 && isNonBlank(locParts[1])) {
                district = locParts[1].trim();
            }
        }
        return ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_GXRC)
                .platformLabel(ScoringModels.platformLabel(ScoringModels.PLATFORM_GXRC))
                .jobKey(GxrcJobKey.PREFIX + guidHex)
                .externalJobId(guidHex)
                .companyName(card.getCompanyName())
                .jobName(card.getJobName())
                .salary(card.getSalary())
                .parsedSalaryMedianK(sInfo != null ? sInfo.medianK : null)
                .location(location)
                .district(district)
                .experience(card.getExperience())
                .degree(card.getDegree())
                .rawDegree(safeTrim(card.getDegree()))
                .industry(card.getIndustry())
                .companyScale(card.getCompanyScale())
                .financingStage(card.getCompanyNature())
                .hrActiveStatus(card.getHrActiveStatus())
                .jobDescription(card.getSummaryDescription())
                .jobLabels(new ArrayList<>(labels))
                .jobUrl(GxrcJobKey.canonicalDetailUrl(guidHex))
                .longitude(card.getLongitude())
                .latitude(card.getLatitude())
                .sourceOrigin(ExploreSearchModels.ORIGIN_LIVE)
                .hasFullJd(false)
                .build();
    }

    // ==================== 城市码映射与辅助工具 ====================

    private String resolveBossCityCode(String city) {
        if (!isNonBlank(city) || bossService == null) return "";
        String raw = city.trim();
        if ("全国".equals(raw) || "不限".equals(raw)) return BossService.NATIONWIDE_CITY_CODE;
        String clean = raw.replaceAll("市$", "");
        String code = bossService.getCityCodeByName(clean);
        if (!isNonBlank(code) && !clean.equals(raw)) code = bossService.getCityCodeByName(raw);
        return isNonBlank(code) && !"0".equals(code.trim()) ? code.trim() : "";
    }

    public String resolveZhilianCityCode(String city) {
        if (!isNonBlank(city)) return "0";
        String raw = city.trim();
        if ("全国".equals(raw) || "不限".equals(raw)) return "0";
        if (zhilianService == null) return "0";
        String clean = raw.replaceAll("市$", "");
        String code = zhilianService.getCodeByTypeAndName("city", raw);
        if (!isNonBlank(code)) code = zhilianService.getCodeByTypeAndName("city", clean);
        return isNonBlank(code) ? code.trim() : "0";
    }

    private String resolveLiepinCityCode(String city) {
        if (!isNonBlank(city) || liepinService == null) return "";
        String raw = city.trim();
        if ("全国".equals(raw) || "不限".equals(raw)) return "";
        String clean = raw.replaceAll("市$", "");
        String code = liepinService.getCodeByTypeAndName("city", raw);
        if (!isNonBlank(code)) code = liepinService.getCodeByTypeAndName("city", clean);
        return isNonBlank(code) ? code.trim() : "";
    }

    private String resolveJob51AreaCode(String city) {
        if (!isNonBlank(city) || job51Service == null) return "";
        String raw = city.trim();
        if ("全国".equals(raw) || "不限".equals(raw)) return "";
        String clean = raw.replaceAll("市$", "");
        List<Job51OptionEntity> options = job51Service.getOptionsByType("jobArea");
        if (options != null) {
            for (Job51OptionEntity opt : options) {
                if (opt != null && (raw.equals(opt.getName()) || clean.equals(opt.getName()))) {
                    return isNonBlank(opt.getCode()) ? opt.getCode().trim() : "";
                }
            }
        }
        return "";
    }

    private static String toManagerPlatformKey(String platform) {
        return ScoringModels.PLATFORM_JOB51.equals(platform) ? "51job" : platform;
    }

    private void recordRiskCooldown(String platform) {
        if (platformRiskCooldown != null) {
            try {
                platformRiskCooldown.recordPause(platform, Instant.now());
            } catch (Exception ignored) {}
        }
    }

    private static void waitForCondition(Page page, java.util.function.BooleanSupplier cond, long maxMs) {
        long deadline = System.currentTimeMillis() + maxMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            long step = Math.min(250L, remain);
            if (page != null) {
                try {
                    page.waitForTimeout((double) step);
                } catch (Exception e) {
                    return;
                }
            } else {
                try {
                    Thread.sleep(step);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        cond.getAsBoolean();
    }

    private static boolean isBossBlocked(Page page) {
        String u = safeUrl(page);
        return isSecurityVerifyUrl(u) || isLoginPageUrl(ScoringModels.PLATFORM_BOSS, u);
    }

    public static boolean isSecurityVerifyUrl(String url) {
        if (!isNonBlank(url)) return false;
        if (com.zeqi.worker.boss.BossRiskDetector.isBossRiskUrl(url)) {
            return true;
        }
        String base = stripQueryAndFragment(url).toLowerCase(Locale.ROOT);
        return base.contains("verify-slider")
                || base.contains("verify")
                || base.contains("captcha")
                || base.contains("waf")
                || base.contains("sec.zhipin.com");
    }

    public static boolean isLoginPageUrl(String platform, String url) {
        if (!isNonBlank(url)) return false;
        String base = stripQueryAndFragment(url).toLowerCase(Locale.ROOT);
        return switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> base.contains("/web/user") && !base.contains("/web/geek/");
            case ScoringModels.PLATFORM_ZHILIAN -> base.contains("passport.zhaopin.com");
            case ScoringModels.PLATFORM_LIEPIN -> base.contains("passport.liepin.com") || base.contains("/login");
            case ScoringModels.PLATFORM_JOB51 -> base.contains("login.51job.com");
            default -> false;
        };
    }

    public record ApiPayloadVerdict(String kind, String message) {
        public boolean isOk() { return "OK".equals(kind); }
        public boolean isVerify() { return "VERIFY".equals(kind); }
        public boolean isNotLoggedIn() { return "NOT_LOGGED_IN".equals(kind); }
    }

    public static ApiPayloadVerdict classifySearchApiPayload(String platform, int httpStatus, String body) {
        if (httpStatus == 401) {
            return new ApiPayloadVerdict("NOT_LOGGED_IN", "登录态已失效");
        }
        String trimmed = body == null ? "" : body.trim();
        if (httpStatus != 200) {
            if (!trimmed.isEmpty()) {
                if (isLoginMessage(trimmed)) return new ApiPayloadVerdict("NOT_LOGGED_IN", "登录态已失效");
                if (isVerifyMessage(trimmed)) return new ApiPayloadVerdict("VERIFY", "触发安全验证");
            }
            if (httpStatus == 429) {
                return new ApiPayloadVerdict("VERIFY", "访问频繁，已暂停");
            }
            return new ApiPayloadVerdict("ERROR", "接口返回 HTTP " + httpStatus);
        }
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
            if (isLoginMessage(trimmed)) return new ApiPayloadVerdict("NOT_LOGGED_IN", "登录态已失效");
            if (isVerifyMessage(trimmed)) return new ApiPayloadVerdict("VERIFY", "触发安全验证");
            return new ApiPayloadVerdict("ERROR", "接口未返回有效 JSON");
        }
        JSONObject root;
        try {
            root = new JSONObject(trimmed);
        } catch (Exception e) {
            return new ApiPayloadVerdict("ERROR", "接口 JSON 解析失败");
        }
        String msg = firstNonBlank(
                readFieldAsString(root, "message"),
                readFieldAsString(root, "msg"),
                readFieldAsString(root, "errMsg"),
                readFieldAsString(root, "errorMsg"),
                readFieldAsString(root, "error")
        );
        String codeStr = readFieldAsString(root, "code");
        String statusStr = readFieldAsString(root, "status");

        return switch (ScoringModels.normalizePlatform(platform)) {
            case ScoringModels.PLATFORM_BOSS -> {
                int code = root.has("code") ? root.optInt("code", -1) : 0;
                if (code == 36 || code == 37 || isVerifyMessage(msg)) {
                    yield new ApiPayloadVerdict("VERIFY", isNonBlank(msg) ? msg : "触发安全验证");
                }
                if (code == 401 || code == 403 || code == 1000 || code == 35 || isLoginMessage(msg)) {
                    yield new ApiPayloadVerdict("NOT_LOGGED_IN", isNonBlank(msg) ? msg : "登录态已失效");
                }
                if (code != 0) {
                    yield new ApiPayloadVerdict("ERROR", isNonBlank(msg) ? msg : "业务码 " + code);
                }
                JSONObject zpData = root.optJSONObject("zpData");
                boolean hasList = zpData != null && (zpData.optJSONArray("jobList") != null
                        || (zpData.has("totalCount") && zpData.optInt("totalCount", -1) == 0));
                yield hasList ? new ApiPayloadVerdict("OK", "") : new ApiPayloadVerdict("ERROR", "缺少岗位列表数据");
            }
            case ScoringModels.PLATFORM_ZHILIAN -> {
                if (isAuthErrorCode(codeStr) || isAuthErrorCode(statusStr) || isLoginMessage(msg)) {
                    yield new ApiPayloadVerdict("NOT_LOGGED_IN", isNonBlank(msg) ? msg : "登录态已失效");
                }
                if (isVerifyMessage(msg)) {
                    yield new ApiPayloadVerdict("VERIFY", msg);
                }
                if (isNonBlank(codeStr) && !isZeroOr200(codeStr)) {
                    yield new ApiPayloadVerdict("ERROR", isNonBlank(msg) ? msg : "业务码 " + codeStr);
                }
                if (isNonBlank(statusStr) && !isGenericOkStatus(statusStr)) {
                    yield new ApiPayloadVerdict("ERROR", isNonBlank(msg) ? msg : "状态码 " + statusStr);
                }
                JSONObject data = root.optJSONObject("data");
                boolean hasList = (data != null && (data.optJSONArray("list") != null || data.optJSONArray("positions") != null))
                        || root.optJSONArray("list") != null
                        || root.optJSONArray("positionList") != null;
                yield hasList ? new ApiPayloadVerdict("OK", "") : new ApiPayloadVerdict("ERROR", "缺少岗位列表数据");
            }
            case ScoringModels.PLATFORM_LIEPIN -> {
                if (isAuthErrorCode(codeStr) || isAuthErrorCode(statusStr) || isLoginMessage(msg)) {
                    yield new ApiPayloadVerdict("NOT_LOGGED_IN", isNonBlank(msg) ? msg : "登录态已失效");
                }
                if (isVerifyMessage(msg)) {
                    yield new ApiPayloadVerdict("VERIFY", msg);
                }
                if (root.has("flag") && root.optInt("flag", -1) != 1) {
                    yield new ApiPayloadVerdict("ERROR", isNonBlank(msg) ? msg : "接口返回 flag=" + root.opt("flag"));
                }
                if (isNonBlank(codeStr) && !isZeroOr200(codeStr)) {
                    yield new ApiPayloadVerdict("ERROR", isNonBlank(msg) ? msg : "业务码 " + codeStr);
                }
                JSONObject data = root.optJSONObject("data");
                JSONObject inner = data != null ? data.optJSONObject("data") : null;
                boolean hasList = (inner != null && inner.optJSONArray("jobCardList") != null)
                        || (data != null && data.optJSONArray("jobCardList") != null);
                yield hasList ? new ApiPayloadVerdict("OK", "") : new ApiPayloadVerdict("ERROR", "缺少岗位列表数据");
            }
            case ScoringModels.PLATFORM_JOB51 -> {
                if (isAuthErrorCode(codeStr) || isAuthErrorCode(statusStr) || isLoginMessage(msg)) {
                    yield new ApiPayloadVerdict("NOT_LOGGED_IN", isNonBlank(msg) ? msg : "登录态已失效");
                }
                if (isVerifyMessage(msg)) {
                    yield new ApiPayloadVerdict("VERIFY", msg);
                }
                if (isNonBlank(statusStr) && !isJob51OkStatus(statusStr)) {
                    yield new ApiPayloadVerdict("ERROR", isNonBlank(msg) ? msg : "状态码 " + statusStr);
                }
                if (isNonBlank(codeStr) && !isJob51OkCode(codeStr)) {
                    yield new ApiPayloadVerdict("ERROR", isNonBlank(msg) ? msg : "业务码 " + codeStr);
                }
                JSONObject resultbody = root.optJSONObject("resultbody");
                JSONObject rbJob = resultbody != null ? resultbody.optJSONObject("job") : null;
                JSONObject data = root.optJSONObject("data");
                JSONObject job = root.optJSONObject("job");
                boolean hasList = (rbJob != null && rbJob.optJSONArray("items") != null)
                        || (resultbody != null && resultbody.optJSONArray("items") != null)
                        || (data != null && (data.optJSONArray("items") != null
                                || data.optJSONArray("jobList") != null
                                || data.optJSONArray("list") != null
                                || data.optJSONArray("jobs") != null))
                        || (job != null && job.optJSONArray("items") != null);
                yield hasList ? new ApiPayloadVerdict("OK", "") : new ApiPayloadVerdict("ERROR", "缺少岗位列表数据");
            }
            default -> new ApiPayloadVerdict("OK", "");
        };
    }

    private static String safeResponseText(Response resp) {
        try {
            return resp != null ? resp.text() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String readFieldAsString(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return "";
        Object val = obj.opt(key);
        return val == null ? "" : String.valueOf(val).trim();
    }

    private static boolean isAuthErrorCode(String code) {
        if (!isNonBlank(code)) return false;
        String c = code.trim().toLowerCase(Locale.ROOT);
        return "401".equals(c) || "403".equals(c) || "40100".equals(c) || "40101".equals(c)
                || "1000".equals(c) || "1001".equals(c) || "40001".equals(c) || "unauthorized".equals(c);
    }

    private static boolean isZeroOr200(String code) {
        String c = code.trim();
        return "0".equals(c) || "200".equals(c);
    }

    private static boolean isGenericOkStatus(String status) {
        String s = status.trim().toLowerCase(Locale.ROOT);
        return "0".equals(s) || "1".equals(s) || "200".equals(s) || "ok".equals(s) || "success".equals(s) || "true".equals(s);
    }

    private static boolean isJob51OkStatus(String status) {
        String s = status.trim().toLowerCase(Locale.ROOT);
        return "1".equals(s) || "200".equals(s) || "ok".equals(s) || "success".equals(s) || "true".equals(s);
    }

    private static boolean isJob51OkCode(String code) {
        String c = code.trim();
        return "0".equals(c) || "1".equals(c) || "200".equals(c);
    }

    private static boolean isLoginMessage(String text) {
        if (!isNonBlank(text)) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("未登录") || lower.contains("请登录") || lower.contains("请先登录")
                || lower.contains("登录失效") || lower.contains("登录已过期") || lower.contains("重新登录")
                || lower.contains("unauthorized") || lower.contains("not login") || lower.contains("not logged in");
    }

    private static boolean isVerifyMessage(String text) {
        if (!isNonBlank(text)) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("安全验证") || lower.contains("滑块") || lower.contains("风控")
                || lower.contains("人机") || lower.contains("访问频繁") || lower.contains("操作频繁")
                || lower.contains("captcha") || lower.contains("verify-slider") || lower.contains("waf");
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (isNonBlank(v)) return v.trim();
        }
        return "";
    }

    private static String stripQueryAndFragment(String url) {
        String s = url.trim();
        int qIdx = s.indexOf('?');
        int hIdx = s.indexOf('#');
        int cut = -1;
        if (qIdx >= 0 && hIdx >= 0) cut = Math.min(qIdx, hIdx);
        else if (qIdx >= 0) cut = qIdx;
        else if (hIdx >= 0) cut = hIdx;
        return cut >= 0 ? s.substring(0, cut) : s;
    }

    private static String safeUrl(Page page) {
        try { return page != null ? page.url() : ""; } catch (Exception e) { return ""; }
    }

    private static String friendlyReason(Exception e) {
        String msg = e != null && e.getMessage() != null ? e.getMessage() : "请求超时或页面结构变化";
        if (msg.contains("Timeout")) return "页面加载超时，请稍后重试";
        return msg.length() > 80 ? msg.substring(0, 80) + "…" : msg;
    }

    private static List<ExploreJobItemDto> trimLimit(List<ExploreJobItemDto> list, int limit) {
        if (list.size() <= limit) return new ArrayList<>(list);
        return new ArrayList<>(list.subList(0, limit));
    }

    private static long elapsed(long start) {
        return Math.max(0L, System.currentTimeMillis() - start);
    }

    private static void collectStrings(JSONArray arr, Set<String> out) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            String s = safeTrim(arr.optString(i, ""));
            if (!s.isEmpty()) out.add(s);
        }
    }

    private static Double readFiniteDouble(JSONObject obj, String... keys) {
        if (obj == null) return null;
        for (String k : keys) {
            if (!obj.has(k) || obj.isNull(k)) continue;
            double v = obj.optDouble(k, Double.NaN);
            if (Double.isFinite(v) && Math.abs(v) > 0.0001) return v;
        }
        return null;
    }

    private static String joinNonBlank(String sep, String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!isNonBlank(p)) continue;
            if (!sb.isEmpty()) sb.append(sep);
            sb.append(p.trim());
        }
        return sb.toString();
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }
}
