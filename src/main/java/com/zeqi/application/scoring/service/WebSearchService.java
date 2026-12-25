package com.zeqi.application.scoring.service;

import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 联网背调搜索引擎适配器（方案 A：可选配置，0-Key 优雅降级）。
 * <p>
 * 支持：
 * - BOCHA（博查搜索：中文公司/融资/裁员舆情最稳，https://api.bochaai.com/v1/web-search）
 * - TAVILY（Tavily Search：通用国际/技术生态搜索，https://api.tavily.com/search）
 * - NONE（默认：不启用联网检索，仅走本地全上下文 AI 深度评估）
 */
@Slf4j
@Service
public class WebSearchService {

    public static final String CONFIG_KEY_PROVIDER = "WEB_SEARCH_PROVIDER";
    public static final String CONFIG_KEY_API_KEY = "WEB_SEARCH_API_KEY";

    public static final String PROVIDER_NONE = "NONE";
    public static final String PROVIDER_BOCHA = "BOCHA";
    public static final String PROVIDER_TAVILY = "TAVILY";
    public static final String PROVIDER_LLM_NATIVE = "LLM_NATIVE";

    private static final String BOCHA_ENDPOINT = "https://api.bochaai.com/v1/web-search";
    private static final String TAVILY_ENDPOINT = "https://api.tavily.com/search";
    private static final int DEFAULT_TIMEOUT_SECONDS = 20;

    public record SearchHit(
            String title,
            String url,
            String snippet,
            String publishedDate,
            String sourceName,
            String query
    ) {}

    @FunctionalInterface
    public interface SearchTransport {
        List<SearchHit> execute(String provider, String apiKey, String query, int maxResults) throws Exception;
    }

    private final ConfigService configService;
    private volatile SearchTransport transport;

    @Autowired(required = false)
    private AiService aiService;

    @Autowired
    public WebSearchService(ConfigService configService) {
        this.configService = configService;
        this.transport = this::executeHttpSearch;
    }

    /** 便于单元测试注入自定义 AiService */
    public void setAiServiceForTesting(AiService aiService) {
        this.aiService = aiService;
    }

    /** 便于单元测试替换底层 HTTP 传输 */
    public void setTransportForTesting(SearchTransport transport) {
        this.transport = transport != null ? transport : this::executeHttpSearch;
    }

    public String getConfiguredProvider() {
        String raw = configService != null ? configService.getConfigValue(CONFIG_KEY_PROVIDER) : null;
        return normalizeProvider(raw);
    }

    public String getConfiguredApiKey() {
        String raw = configService != null ? configService.getConfigValue(CONFIG_KEY_API_KEY) : null;
        return raw != null ? raw.trim() : "";
    }

    public boolean isNativeLlmSearchEnabled() {
        return PROVIDER_LLM_NATIVE.equals(getConfiguredProvider());
    }

    public boolean isConfigured() {
        String provider = getConfiguredProvider();
        if (PROVIDER_LLM_NATIVE.equals(provider)) {
            return configService != null
                    && !safeTrim(configService.getConfigValue("BASE_URL")).isBlank()
                    && !safeTrim(configService.getConfigValue("API_KEY")).isBlank()
                    && !safeTrim(configService.getConfigValue("MODEL")).isBlank();
        }
        return !PROVIDER_NONE.equals(provider) && !getConfiguredApiKey().isBlank();
    }

    public List<SearchHit> search(String query, int maxResults) throws Exception {
        String provider = getConfiguredProvider();
        String apiKey = getConfiguredApiKey();
        if (PROVIDER_NONE.equals(provider) || PROVIDER_LLM_NATIVE.equals(provider) || apiKey.isBlank()) {
            return Collections.emptyList();
        }
        return searchWithCredentials(provider, apiKey, query, maxResults);
    }

    public List<SearchHit> searchWithCredentials(String provider, String apiKey, String query, int maxResults) throws Exception {
        String normalizedProvider = normalizeProvider(provider);
        if (PROVIDER_NONE.equals(normalizedProvider) || PROVIDER_LLM_NATIVE.equals(normalizedProvider)) {
            return Collections.emptyList();
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("请先填写联网搜索引擎 API Key");
        }
        if (query == null || query.isBlank()) {
            return Collections.emptyList();
        }
        int limit = Math.max(1, Math.min(10, maxResults));
        List<SearchHit> rawHits = transport.execute(normalizedProvider, apiKey.trim(), query.trim(), limit);
        return deduplicateAndValidate(rawHits);
    }

    /**
     * 连通性测试（供「环境配置」页面一键校验模型原生联网 / 博查 Bocha / Tavily Key）
     */
    public Map<String, Object> testSearch(String overrideProvider, String overrideApiKey) {
        return testSearch(overrideProvider, overrideApiKey, null);
    }

    public record NativeSearchConfig(String baseUrl, String apiKey, String model, String proxy, String reasoningEffort) {}

    public Map<String, Object> testSearch(String overrideProvider, String overrideApiKey, NativeSearchConfig draft) {
        Map<String, Object> resp = new LinkedHashMap<>();
        String provider = normalizeProvider(
                overrideProvider != null && !overrideProvider.isBlank() ? overrideProvider : getConfiguredProvider()
        );
        String apiKey = (overrideApiKey != null && !overrideApiKey.isBlank())
                ? overrideApiKey.trim()
                : provider.equals(getConfiguredProvider()) ? getConfiguredApiKey() : "";

        if (PROVIDER_NONE.equals(provider)) {
            resp.put("success", false);
            resp.put("message", "当前未启用联网背调，请先开启「模型原生联网」后再测试");
            return resp;
        }
        if (PROVIDER_LLM_NATIVE.equals(provider)) {
            if (aiService == null) {
                resp.put("success", false);
                resp.put("provider", provider);
                resp.put("message", "AI 服务未初始化，无法测试模型原生联网搜索");
                return resp;
            }
            long startMs = System.currentTimeMillis();
            try {
                int currentYear = LocalDate.now().getYear();
                String systemPrompt = "你必须先执行实时联网搜索，再基于最新公开网页简短回答问题，并保留网页来源引用。";
                String userPrompt = String.format(
                        "请立即联网检索 %d 年最新公开新闻：中国人工智能大模型行业近期动态或招聘趋势（限 80 字以内）。",
                        currentYear
                );
                String targetBaseUrl = null;
                AiService.AiChatResult res;
                if (draft == null) {
                    targetBaseUrl = configService != null ? configService.getConfigValue("BASE_URL") : null;
                    res = aiService.sendWebSearchCompletion(systemPrompt, userPrompt, 45);
                } else {
                    if (safeTrim(draft.baseUrl()).isEmpty() || safeTrim(draft.apiKey()).isEmpty() || safeTrim(draft.model()).isEmpty()) {
                        throw new IllegalArgumentException("请先填写当前表单的大模型网关地址、API Key 和模型");
                    }
                    AiService.GatewayConfig gateway = AiService.resolveGateway(configService.getAiGatewaySettings(),
                            draft.baseUrl(), draft.apiKey(), draft.model());
                    targetBaseUrl = gateway.baseUrl();
                    res = aiService.sendWebSearchCompletionWithConfig(gateway.baseUrl(), gateway.apiKey(), gateway.model(),
                            draft.proxy(), draft.reasoningEffort(), systemPrompt, userPrompt, 45);
                }
                long elapsedMs = Math.max(1L, System.currentTimeMillis() - startMs);
                if (!res.webSearchApplied()) {
                    AiService.NativeWebSearchFailure failure = res.webSearchFailure();
                    resp.put("success", false);
                    resp.put("provider", provider);
                    resp.put("elapsedMs", elapsedMs);
                    if (failure != null) {
                        resp.put("failureKind", failure.failureKind());
                        if (failure.httpStatus() > 0) resp.put("httpStatus", failure.httpStatus());
                        if (failure.providerErrorCode() != null && !failure.providerErrorCode().isBlank()) {
                            resp.put("providerErrorCode", failure.providerErrorCode());
                        }
                        if (failure.dialect() != null) resp.put("dialect", failure.dialect().name());
                    }
                    resp.put("message", buildNativeSearchFailureMessage(failure, targetBaseUrl, elapsedMs));
                    return resp;
                }
                List<AiService.WebCitation> usable = res.citations().stream()
                        .filter(citation -> normalizeValidHttpUrl(citation.url()) != null).toList();
                if (usable.isEmpty()) {
                    resp.put("success", false);
                    resp.put("provider", provider);
                    resp.put("elapsedMs", elapsedMs);
                    resp.put("failureKind", AiService.NativeWebSearchFailure.KIND_NO_SEARCH_TRIGGERED);
                    resp.put("message", "原生联网返回 0 条有效网页引用（为防止编造来源，深度研判时将退回纯本地分析，请检查当前模型与网关是否支持返回溯源链接）");
                    return resp;
                }
                resp.put("success", true);
                resp.put("provider", provider);
                resp.put("hitCount", usable.size());
                resp.put("elapsedMs", elapsedMs);
                String sample = usable.getFirst().title();
                resp.put("sampleTitle", sample);
                resp.put("message", String.format(
                        "模型原生联网搜索连通成功！模型 %s 返回 %d 条可溯源网页引用，耗时 %dms",
                        res.modelUsed(), usable.size(), elapsedMs
                ));
                return resp;
            } catch (Exception e) {
                resp.put("success", false);
                resp.put("provider", provider);
                resp.put("message", "模型原生联网测试失败：" + truncate(e.getMessage(), 200));
                return resp;
            }
        }
        if (apiKey.isBlank()) {
            resp.put("success", false);
            resp.put("message", "请先填写搜索引擎 API Key");
            return resp;
        }

        long startMs = System.currentTimeMillis();
        try {
            List<SearchHit> hits = searchWithCredentials(provider, apiKey, "中国科技互联网 招聘行业动态", 3);
            long elapsedMs = Math.max(1L, System.currentTimeMillis() - startMs);
            resp.put("success", true);
            resp.put("provider", provider);
            resp.put("hitCount", hits.size());
            resp.put("elapsedMs", elapsedMs);
            String sample = hits.isEmpty() ? "" : hits.get(0).title();
            resp.put("sampleTitle", sample);
            resp.put("message", String.format(
                    "%s 连通成功！返回 %d 条结果，耗时 %dms%s",
                    providerDisplayName(provider),
                    hits.size(),
                    elapsedMs,
                    sample.isBlank() ? "" : "（示例：" + truncate(sample, 28) + "）"
            ));
            return resp;
        } catch (Exception e) {
            resp.put("success", false);
            resp.put("provider", provider);
            resp.put("message", providerDisplayName(provider) + " 测试失败：" + truncate(e.getMessage(), 200));
            return resp;
        }
    }

    private List<SearchHit> executeHttpSearch(String provider, String apiKey, String query, int maxResults) throws Exception {
        if (PROVIDER_BOCHA.equals(provider)) {
            return executeBochaSearch(apiKey, query, maxResults);
        }
        if (PROVIDER_TAVILY.equals(provider)) {
            return executeTavilySearch(apiKey, query, maxResults);
        }
        throw new IllegalArgumentException("不支持的搜索引擎类型: " + provider);
    }

    private List<SearchHit> executeBochaSearch(String apiKey, String query, int maxResults) throws Exception {
        JSONObject payload = new JSONObject();
        payload.put("query", query);
        payload.put("summary", true);
        payload.put("freshness", "noLimit");
        payload.put("count", maxResults);

        // 博查位于国内，直连更稳，不强制走海外 AI 代理
        HttpClient client = buildClient(URI.create(BOCHA_ENDPOINT), false);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BOCHA_ENDPOINT))
                .timeout(Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();

        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new RuntimeException("HTTP " + resp.statusCode() + " - " + truncate(resp.body(), 240));
        }
        return parseBochaResponse(resp.body(), query);
    }

    private List<SearchHit> executeTavilySearch(String apiKey, String query, int maxResults) throws Exception {
        JSONObject payload = new JSONObject();
        payload.put("query", query);
        payload.put("search_depth", "basic");
        payload.put("max_results", maxResults);
        payload.put("include_answer", false);
        payload.put("include_published_date", true);

        HttpClient client = buildClient(URI.create(TAVILY_ENDPOINT), true);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(TAVILY_ENDPOINT))
                .timeout(Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();

        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new RuntimeException("HTTP " + resp.statusCode() + " - " + truncate(resp.body(), 240));
        }
        return parseTavilyResponse(resp.body(), query);
    }

    private HttpClient buildClient(URI targetUri, boolean allowProxy) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(12));
        if (!allowProxy || (targetUri != null && AiService.isLocalOrPrivateHost(targetUri.getHost()))) {
            return builder.build();
        }
        String proxyUrl = configService != null ? configService.getConfigValue("AI_PROXY") : null;
        if (proxyUrl == null || proxyUrl.isBlank()) {
            proxyUrl = System.getenv("AI_PROXY");
        }
        if (proxyUrl != null && !proxyUrl.isBlank()) {
            try {
                String normalized = proxyUrl.trim();
                if (!normalized.contains("://")) normalized = "http://" + normalized;
                URI proxyUri = URI.create(normalized);
                if (proxyUri.getHost() != null && proxyUri.getPort() > 0) {
                    builder.proxy(ProxySelector.of(new InetSocketAddress(proxyUri.getHost(), proxyUri.getPort())));
                }
            } catch (Exception ignore) {}
        }
        return builder.build();
    }

    /**
     * 解析博查（Bocha）Web Search JSON 响应。
     */
    public static List<SearchHit> parseBochaResponse(String rawJson, String query) {
        if (rawJson == null || rawJson.isBlank()) return Collections.emptyList();
        JSONObject root = new JSONObject(rawJson);
        int code = root.optInt("code", 200);
        if (code != 200 && code != 0) {
            String msg = root.optString("msg", root.optString("message", "博查接口返回错误 code=" + code));
            throw new RuntimeException(msg);
        }
        JSONObject data = root.optJSONObject("data");
        JSONObject webPages = data != null ? data.optJSONObject("webPages") : root.optJSONObject("webPages");
        JSONArray values = webPages != null ? webPages.optJSONArray("value") : null;
        if (values == null) return Collections.emptyList();

        List<SearchHit> hits = new ArrayList<>();
        for (int i = 0; i < values.length(); i++) {
            JSONObject item = values.optJSONObject(i);
            if (item == null) continue;
            String url = normalizeValidHttpUrl(item.optString("url", ""));
            if (url == null) continue;
            String title = cleanText(item.optString("name", item.optString("title", "")));
            String snippet = cleanText(firstNonBlank(item.optString("summary", ""), item.optString("snippet", "")));
            String date = cleanDate(item.optString("datePublished", ""));
            String source = cleanText(item.optString("siteName", extractDomain(url)));
            hits.add(new SearchHit(
                    title.isBlank() ? source : title,
                    url,
                    truncate(snippet, 360),
                    date,
                    source,
                    query
            ));
        }
        return hits;
    }

    /**
     * 解析 Tavily Search JSON 响应。
     */
    public static List<SearchHit> parseTavilyResponse(String rawJson, String query) {
        if (rawJson == null || rawJson.isBlank()) return Collections.emptyList();
        JSONObject root = new JSONObject(rawJson);
        JSONArray results = root.optJSONArray("results");
        if (results == null) return Collections.emptyList();

        List<SearchHit> hits = new ArrayList<>();
        for (int i = 0; i < results.length(); i++) {
            JSONObject item = results.optJSONObject(i);
            if (item == null) continue;
            String url = normalizeValidHttpUrl(item.optString("url", ""));
            if (url == null) continue;
            String title = cleanText(item.optString("title", ""));
            String snippet = cleanText(firstNonBlank(item.optString("content", ""), item.optString("raw_content", "")));
            String date = cleanDate(item.optString("published_date", ""));
            String source = extractDomain(url);
            hits.add(new SearchHit(
                    title.isBlank() ? source : title,
                    url,
                    truncate(snippet, 360),
                    date,
                    source,
                    query
            ));
        }
        return hits;
    }

    public static List<SearchHit> deduplicateAndValidate(List<SearchHit> hits) {
        if (hits == null || hits.isEmpty()) return Collections.emptyList();
        Map<String, SearchHit> byUrl = new LinkedHashMap<>();
        for (SearchHit hit : hits) {
            if (hit == null) continue;
            String url = normalizeValidHttpUrl(hit.url());
            if (url == null) continue;
            byUrl.putIfAbsent(url, new SearchHit(
                    hit.title(),
                    url,
                    hit.snippet(),
                    hit.publishedDate(),
                    hit.sourceName(),
                    hit.query()
            ));
        }
        return new ArrayList<>(byUrl.values());
    }

    public static String normalizeValidHttpUrl(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return null;
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            return uri.toString();
        } catch (Exception e) {
            return null;
        }
    }

    public static String normalizeProvider(String raw) {
        if (raw == null || raw.isBlank()) return PROVIDER_NONE;
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (PROVIDER_BOCHA.equals(upper)) return PROVIDER_BOCHA;
        if (PROVIDER_TAVILY.equals(upper)) return PROVIDER_TAVILY;
        if (PROVIDER_LLM_NATIVE.equals(upper)) return PROVIDER_LLM_NATIVE;
        return PROVIDER_NONE;
    }

    public static String providerDisplayName(String provider) {
        return switch (normalizeProvider(provider)) {
            case PROVIDER_BOCHA -> "博查搜索 (Bocha)";
            case PROVIDER_TAVILY -> "Tavily Search";
            case PROVIDER_LLM_NATIVE -> "模型原生联网";
            default -> "未启用";
        };
    }

    /**
     * 将原生联网底层失败信息转译为面向普通用户的简短原因（供公司背调降级提示复用）。
     */
    public static String formatNativeSearchFailureBrief(AiService.NativeWebSearchFailure failure) {
        if (failure == null) return null;
        if (isZhipuCodingPlanEndpoint(failure.endpoint(), null)
                && failure.httpStatus() != 401 && failure.httpStatus() != 403) {
            return "智谱 Coding Plan 接口暂不支持标准对话联网";
        }
        String kind = safeTrim(failure.failureKind());
        if (AiService.NativeWebSearchFailure.KIND_TIMEOUT.equals(kind)
                || AiService.NativeWebSearchFailure.KIND_BUDGET_EXHAUSTED.equals(kind)) {
            return "原生联网请求超时";
        }
        if (AiService.NativeWebSearchFailure.KIND_NETWORK_ERROR.equals(kind)) {
            return "大模型网关网络连接异常";
        }
        if (AiService.NativeWebSearchFailure.KIND_NO_SEARCH_TRIGGERED.equals(kind)) {
            return "模型未触发联网搜索（返回 0 条有效网页引用）";
        }
        if (AiService.NativeWebSearchFailure.KIND_EMPTY_RESPONSE.equals(kind)) {
            return "模型返回空正文";
        }
        if (AiService.NativeWebSearchFailure.KIND_HTTP_ERROR.equals(kind)) {
            int status = failure.httpStatus();
            String code = safeTrim(failure.providerErrorCode());
            if (status == 401 || status == 403) {
                return "API Key 无效或无权限（HTTP " + status + "）";
            }
            if ("1309".equals(code)) return "智谱 Coding Plan 套餐已到期";
            if ("1315".equals(code)) return "智谱 Key 仅限编程套餐，不可直接调用标准联网";
            if (isQuotaOrBalanceError(failure)) return "账户余额或可用资源包不足";
            if (status == 429 || "1302".equals(code) || "1308".equals(code)) {
                return "触发接口频率或并发限流（HTTP 429）";
            }
            if (status == 400 || status == 422) {
                return "网关拒绝联网请求参数（HTTP " + status + "）";
            }
            if (status == 404 || status == 405 || status == 501) {
                return "当前模型网关暂不支持原生联网协议";
            }
            if (status >= 500) {
                return "大模型服务端临时异常（HTTP " + status + "）";
            }
        }
        return null;
    }

    /**
     * 将原生联网测试失败诊断转译为面向用户的排查建议，同时保留脱敏后的简短网关返回信息方便定位修复。
     */
    public static String buildNativeSearchFailureMessage(
            AiService.NativeWebSearchFailure failure,
            String targetBaseUrl,
            long elapsedMs
    ) {
        String fallbackUnsupported = "当前大模型网关暂不支持模型原生联网协议（已适配 Responses、阿里云百炼通义、智谱 GLM、火山豆包、腾讯混元、百度千帆与 OpenRouter；深度研判时会自动退回纯本地分析，不影响评分，报告内仍支持一键检索知乎/小红书/脉脉/企查查并补充人工背调备注）";
        if (failure == null) {
            return fallbackUnsupported;
        }

        boolean isZhipu = isZhipuFailure(failure, targetBaseUrl);
        boolean isZhipuCoding = isZhipuCodingPlanEndpoint(failure.endpoint(), targetBaseUrl);
        String detail = formatFailureDetail(failure);
        String detailSuffix = detail.isBlank() ? "" : "（诊断信息：" + detail + "）";
        String kind = safeTrim(failure.failureKind());
        int status = failure.httpStatus();
        String code = safeTrim(failure.providerErrorCode());

        if (AiService.NativeWebSearchFailure.KIND_HTTP_ERROR.equals(kind) && (status == 401 || status == 403)) {
            if (isZhipu) {
                return "智谱 API Key 无效、已过期或无当前接口/模型权限（HTTP " + status
                        + "）。请先点「测试 LLM 连接」核对 Key，并确认没有把开放平台标准 Key 与 Coding Plan 套餐 Key 混用。" + detailSuffix;
            }
            return "大模型 API Key 无效、已过期或无当前模型/联网接口权限（HTTP " + status
                    + "），请先点「测试 LLM 连接」核对 Key 与服务商控制台权限。" + detailSuffix;
        }

        if (isZhipuCoding && (AiService.NativeWebSearchFailure.KIND_HTTP_ERROR.equals(kind)
                || AiService.NativeWebSearchFailure.KIND_NO_SEARCH_TRIGGERED.equals(kind))) {
            return "检测到当前使用的是智谱 Coding Plan 编程套餐接口（/api/coding/...）。该套餐与开放平台标准按量 API 隔离，通常不支持在对话接口中直接开启标准原生联网；如需使用智谱原生联网，请改用开放平台标准地址 https://open.bigmodel.cn/api/paas/v4 及对应的按量 API Key，否则关闭联网背调开关即可（深度研判会自动退回纯本地分析，不影响评分）。"
                    + detailSuffix;
        }

        if (AiService.NativeWebSearchFailure.KIND_TIMEOUT.equals(kind)
                || AiService.NativeWebSearchFailure.KIND_BUDGET_EXHAUSTED.equals(kind)) {
            double sec = Math.max(1L, elapsedMs) / 1000.0;
            return String.format(Locale.ROOT,
                    "模型原生联网请求超时（已等待 %.1f 秒）。带深度思考的模型（如 GLM-4.5/5 等）叠加联网搜索耗时较长，或当前网络/AI 代理较慢；请稍后重试、切换响应更快的模型，或检查「AI 请求代理」设置（深度研判会自动退回纯本地分析，不影响评分）。",
                    sec) + detailSuffix;
        }

        if (AiService.NativeWebSearchFailure.KIND_NETWORK_ERROR.equals(kind)) {
            return "无法连接到大模型网关，请检查本机网络或「AI 请求代理」设置（国内模型直连一般留空即可）。" + detailSuffix;
        }

        if (AiService.NativeWebSearchFailure.KIND_NO_SEARCH_TRIGGERED.equals(kind)) {
            if (isZhipu) {
                return "模型已正常响应，但本次返回 0 条有效网页引用（模型未触发搜索或网关未返回网页来源）。请确认当前模型与套餐支持对话联网（部分中转站、Coding Plan 或未开通搜索权限的模型会忽略 web_search 参数）；深度研判时将自动退回纯本地分析，不影响评分。"
                        + detailSuffix;
            }
            return "模型已正常响应，但本次返回 0 条有效网页引用（当前模型或中转网关可能忽略了原生联网参数，或未返回结构化网页来源）。为防编造来源，深度研判时将自动退回纯本地分析，不影响评分。"
                    + detailSuffix;
        }

        if (AiService.NativeWebSearchFailure.KIND_EMPTY_RESPONSE.equals(kind)) {
            return "大模型返回了空正文，原生联网测试未通过（部分深度思考模型可能因思考过程占满输出长度导致正文为空）。请稍后重试或切换其他模型，若持续出现可将此提示截图反馈给我们排查。"
                    + detailSuffix;
        }

        if (AiService.NativeWebSearchFailure.KIND_HTTP_ERROR.equals(kind)) {
            if (isZhipu && "1309".equals(code)) {
                return "智谱 Coding Plan 套餐已到期或暂不可用，无法执行原生联网测试；请前往智谱控制台续期或改用标准按量 API（深度研判会自动退回纯本地分析，不影响评分）。"
                        + detailSuffix;
            }
            if (isZhipu && "1315".equals(code)) {
                return "当前智谱 API Key 仅限编程套餐场景，无法直接调用标准原生联网接口；请改用开放平台标准按量 API Key，或关闭联网背调开关（不影响纯本地评分与深度分析）。"
                        + detailSuffix;
            }
            if (isQuotaOrBalanceError(failure)) {
                if (isZhipu) {
                    return "智谱账户余额或可用资源包不足，原生联网测试失败。注意：glm-4-flash 等免费模型仅对话免费，原生联网搜索（web_search）需单独按次计费；若你使用的是 Coding Plan 套餐，其额度也与标准按量账户隔离。请检查智谱控制台通用余额，或关闭联网背调（不影响纯本地深度分析）。"
                            + detailSuffix;
                }
                return "大模型账户余额不足或额度已用尽，原生联网测试失败，请检查服务商控制台余额或资源包（深度研判会自动退回纯本地分析，不影响评分）。"
                        + detailSuffix;
            }
            if (status == 429 || "1302".equals(code) || "1308".equals(code)) {
                return "大模型接口触发频率或并发限制（HTTP 429），请稍等片刻后重试，或检查当前账号的并发与用量上限。" + detailSuffix;
            }
            if (status == 400 || status == 422) {
                return "大模型网关拒绝了原生联网请求参数（HTTP " + status
                        + "），当前模型版本、套餐或中转站可能不支持该联网参数格式。可尝试切换同服务商的标准联网模型，若确认官方支持请将此提示截图反馈给我们修复（深度研判会自动退回纯本地分析，不影响评分）。"
                        + detailSuffix;
            }
            if (status == 404 || status == 405 || status == 501) {
                return fallbackUnsupported + (detail.isBlank() ? "" : "（诊断信息：" + detail + "）");
            }
            if (status >= 500) {
                return "大模型服务端暂时异常（HTTP " + status + "），属于上游服务临时波动，请稍后重试。" + detailSuffix;
            }
            return "模型原生联网接口返回异常（HTTP " + status + "），请检查模型配置或将此提示截图反馈给我们排查（深度研判会自动退回纯本地分析，不影响评分）。"
                    + detailSuffix;
        }

        return "模型原生联网测试未通过，响应异常或当前网关暂不兼容；请检查接口地址与模型名，或将此提示截图反馈给我们排查（深度研判会自动退回纯本地分析，不影响评分）。"
                + detailSuffix;
    }

    private static boolean isZhipuFailure(AiService.NativeWebSearchFailure failure, String targetBaseUrl) {
        if (failure != null && failure.dialect() == AiService.NativeWebSearchDialect.ZHIPU_CHAT) {
            return true;
        }
        return isZhipuHost(failure != null ? failure.endpoint() : null) || isZhipuHost(targetBaseUrl);
    }

    private static boolean isZhipuHost(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return false;
        try {
            String host = URI.create(rawUrl.trim()).getHost();
            if (host == null) return false;
            String lower = host.toLowerCase(Locale.ROOT);
            return lower.equals("bigmodel.cn") || lower.endsWith(".bigmodel.cn")
                    || lower.equals("z.ai") || lower.endsWith(".z.ai");
        } catch (Exception ignore) {
            return false;
        }
    }

    private static boolean isZhipuCodingPlanEndpoint(String endpoint, String baseUrl) {
        return hasCodingPathOnZhipu(endpoint) || hasCodingPathOnZhipu(baseUrl);
    }

    private static boolean hasCodingPathOnZhipu(String rawUrl) {
        if (!isZhipuHost(rawUrl)) return false;
        try {
            String path = URI.create(rawUrl.trim()).getPath();
            if (path == null) return false;
            String lower = path.toLowerCase(Locale.ROOT);
            return lower.contains("/coding/") || lower.endsWith("/coding");
        } catch (Exception ignore) {
            return false;
        }
    }

    private static boolean isQuotaOrBalanceError(AiService.NativeWebSearchFailure failure) {
        if (failure == null) return false;
        if (failure.httpStatus() == 402) return true;
        String code = safeTrim(failure.providerErrorCode()).toLowerCase(Locale.ROOT);
        if ("1113".equals(code) || "insufficient_quota".equals(code) || "arrearage".equals(code)) {
            return true;
        }
        String msg = safeTrim(failure.providerErrorMessage()).toLowerCase(Locale.ROOT);
        return msg.contains("余额不足")
                || msg.contains("已欠费")
                || msg.contains("欠费")
                || msg.contains("无可用资源包")
                || msg.contains("insufficient_quota")
                || msg.contains("insufficient balance")
                || msg.contains("insufficient credit")
                || msg.contains("out of credits");
    }

    private static String dialectDisplayName(AiService.NativeWebSearchDialect dialect) {
        if (dialect == null) return "";
        return switch (dialect) {
            case OPENAI_RESPONSES -> "Responses 联网";
            case DASHSCOPE_NATIVE -> "阿里云百炼";
            case ZHIPU_CHAT -> "智谱 GLM";
            case HUNYUAN_CHAT -> "腾讯混元";
            case QIANFAN_CHAT -> "百度千帆";
            case OPENROUTER_CHAT -> "OpenRouter";
        };
    }

    private static String formatFailureDetail(AiService.NativeWebSearchFailure failure) {
        if (failure == null) return "";
        List<String> parts = new ArrayList<>();
        String dialectLabel = dialectDisplayName(failure.dialect());
        if (!dialectLabel.isBlank()) {
            parts.add(dialectLabel);
        }
        if (failure.httpStatus() > 0 && AiService.NativeWebSearchFailure.KIND_HTTP_ERROR.equals(failure.failureKind())) {
            StringBuilder statusPart = new StringBuilder("HTTP ").append(failure.httpStatus());
            String code = safeTrim(failure.providerErrorCode());
            if (!code.isBlank()) {
                statusPart.append(" / 错误码 ").append(code);
            }
            parts.add(statusPart.toString());
        }
        String msg = safeTrim(failure.providerErrorMessage());
        String header = String.join(" · ", parts);
        if (msg.isBlank()) {
            return header;
        }
        String shortMsg = truncate(msg, 120);
        return header.isBlank() ? shortMsg : (header + "：" + shortMsg);
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String extractDomain(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null) return "";
            return host.startsWith("www.") ? host.substring(4) : host;
        } catch (Exception e) {
            return "";
        }
    }

    private static String cleanText(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").trim();
    }

    private static String cleanDate(String s) {
        if (s == null || s.isBlank()) return "";
        String t = s.trim();
        try {
            if (t.matches("\\d{4}-\\d{2}-\\d{2}(?:[T ].*)?")) {
                return LocalDate.parse(t.substring(0, 10)).toString();
            }
            return ZonedDateTime.parse(t, DateTimeFormatter.RFC_1123_DATE_TIME).toLocalDate().toString();
        } catch (DateTimeParseException e) {
            return "";
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        return b != null ? b : "";
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}
