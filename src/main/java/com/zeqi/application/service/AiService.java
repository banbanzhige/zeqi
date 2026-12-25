package com.zeqi.application.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.entity.AiEntity;
import com.zeqi.application.mapper.AiMapper;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.ProxySelector;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import javax.net.ssl.SSLHandshakeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * AI 服务（Spring 管理）
 * 兼容 OpenAI Chat Completions / Responses API、自建中转站（如 OneAPI / NewAPI）、
 * DeepSeek / 通义 / 硅基流动 / Ollama 等主流 OpenAI 兼容端点。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AiService {
    public static final String CONFIG_KEY_REASONING_EFFORT = "AI_REASONING_EFFORT";
    private static final Set<String> SUPPORTED_REASONING_EFFORTS = Set.of("none", "minimal", "low", "medium", "high", "xhigh");
    private static final int DEFAULT_TIMEOUT_SECONDS = 60;
    private static final int DEFAULT_DEEP_TIMEOUT_SECONDS = 120;
    private static final Pattern LEADING_THINK_BLOCK = Pattern.compile("(?is)^<think>.*?</think>\\s*");
    private static final Pattern API_VERSION_SEGMENT_PATTERN = Pattern.compile("(?i)(?:^|/)v\\d+(?:[a-z0-9._-]*)?(?:/|$)");
    private static final Pattern CODE_FENCE_START = Pattern.compile("(?is)^\\s*```(?:json)?\\s*");
    private static final Pattern CODE_FENCE_END = Pattern.compile("(?is)\\s*```\\s*$");
    private static final Pattern ZHIPU_PARAM_ERROR_CODE_PATTERN = Pattern.compile("\"code\"\\s*:\\s*\"?(?:1210|1214)\"?");
    private static final Pattern SECRET_REDACT_PATTERN = Pattern.compile("(?i)(bearer\\s+\\S+|\\bsk-[a-z0-9_-]{8,}|(?:api[_-]?key|token|secret)\\s*[=:]\\s*[^\\s,;\"'}]+)");
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<[^>]+>");

    private final ConfigService configService;
    private final AiMapper aiMapper;
    private volatile RawJsonTransport customRawJsonTransport = null;
    private volatile LongSupplier nanoClock = System::nanoTime;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public enum NativeWebSearchDialect {
        OPENAI_RESPONSES,
        DASHSCOPE_NATIVE,
        ZHIPU_CHAT,
        HUNYUAN_CHAT,
        QIANFAN_CHAT,
        OPENROUTER_CHAT
    }

    public record RawJsonResponse(int statusCode, String body) {}

    @FunctionalInterface
    public interface RawJsonTransport {
        RawJsonResponse send(String endpoint, String apiKey, String overrideProxy, JSONObject payload, int timeoutSeconds) throws Exception;
    }

    /** 便于单元测试替换底层原生联网 HTTP 传输而不发起真实外网请求。 */
    public void setRawJsonTransportForTesting(RawJsonTransport transport) {
        this.customRawJsonTransport = transport;
    }

    /** 便于单元测试确定性验证超时预算扣减。 */
    public void setNanoClockForTesting(LongSupplier clock) {
        this.nanoClock = clock != null ? clock : System::nanoTime;
    }

    public record WebCitation(
            String title,
            String url,
            String snippet,
            String publishedDate,
            String sourceName
    ) {
        public WebCitation(String title, String url, String snippet) {
            this(title, url, snippet, "", "");
        }
    }

    public record NativeWebSearchFailure(
            NativeWebSearchDialect dialect,
            String endpoint,
            int httpStatus,
            String providerErrorCode,
            String providerErrorMessage,
            String failureKind
    ) {
        public static final String KIND_HTTP_ERROR = "HTTP_ERROR";
        public static final String KIND_NO_SEARCH_TRIGGERED = "NO_SEARCH_TRIGGERED";
        public static final String KIND_TIMEOUT = "TIMEOUT";
        public static final String KIND_NETWORK_ERROR = "NETWORK_ERROR";
        public static final String KIND_EMPTY_RESPONSE = "EMPTY_RESPONSE";
        public static final String KIND_PARSE_ERROR = "PARSE_ERROR";
        public static final String KIND_BUDGET_EXHAUSTED = "BUDGET_EXHAUSTED";
        public static final String KIND_INTERRUPTED = "INTERRUPTED";
        public static final String KIND_UNKNOWN = "UNKNOWN";

        public static NativeWebSearchFailure budgetExhausted(NativeWebSearchDialect dialect, String endpoint) {
            return new NativeWebSearchFailure(dialect, endpoint, -1, "", "", KIND_BUDGET_EXHAUSTED);
        }
    }

    private record DialectAttempt(AiChatResult result, NativeWebSearchFailure failure, String endpoint) {
        static DialectAttempt succeeded(AiChatResult result) {
            return new DialectAttempt(result, null, result != null ? result.endpointUsed() : "");
        }

        static DialectAttempt failed(NativeWebSearchFailure failure) {
            return new DialectAttempt(null, failure, failure != null ? failure.endpoint() : "");
        }
    }

    public record AiChatResult(
            String content,
            String modelUsed,
            String endpointUsed,
            int promptTokens,
            int completionTokens,
            int totalTokens,
            long elapsedMs,
            String reasoningEffortApplied,
            boolean webSearchApplied,
            List<WebCitation> citations,
            NativeWebSearchFailure webSearchFailure
    ) {
        public AiChatResult(
                String content,
                String modelUsed,
                String endpointUsed,
                int promptTokens,
                int completionTokens,
                int totalTokens,
                long elapsedMs
        ) {
            this(content, modelUsed, endpointUsed, promptTokens, completionTokens, totalTokens, elapsedMs, null, false, List.of(), null);
        }

        public AiChatResult(
                String content,
                String modelUsed,
                String endpointUsed,
                int promptTokens,
                int completionTokens,
                int totalTokens,
                long elapsedMs,
                String reasoningEffortApplied
        ) {
            this(content, modelUsed, endpointUsed, promptTokens, completionTokens, totalTokens, elapsedMs, reasoningEffortApplied, false, List.of(), null);
        }

        public AiChatResult(
                String content,
                String modelUsed,
                String endpointUsed,
                int promptTokens,
                int completionTokens,
                int totalTokens,
                long elapsedMs,
                String reasoningEffortApplied,
                boolean webSearchApplied,
                List<WebCitation> citations
        ) {
            this(content, modelUsed, endpointUsed, promptTokens, completionTokens, totalTokens,
                    elapsedMs, reasoningEffortApplied, webSearchApplied, citations, null);
        }
    }

    /**
     * 发送 AI 请求（非流式）并返回回复内容（向后兼容旧打招呼调用）。
     */
    public String sendRequest(String content) {
        return sendChatCompletion(null, content, false, DEFAULT_TIMEOUT_SECONDS).content();
    }

    /**
     * 发送带模型原生联网搜索的请求（自动识别并适配 Responses API、阿里云百炼通义、智谱 GLM、
     * 腾讯混元、百度千帆、火山方舟豆包与 OpenRouter）；
     * 若当前网关或模型不支持返回可溯源网页引用的联网协议，自动返回 webSearchApplied=false 而不抛异常阻断主流程。
     */
    public AiChatResult sendWebSearchCompletion(
            String systemPrompt,
            String userPrompt,
            int timeoutSeconds
    ) {
        var cfg = configService.getAiConfigs();
        String baseUrl = cfg.get("BASE_URL");
        String apiKey = cfg.get("API_KEY");
        String model = cfg.get("MODEL");
        String reasoningEffort = normalizeReasoningEffort(configService.getConfigValue(CONFIG_KEY_REASONING_EFFORT));
        return sendWebSearchCompletionWithConfig(baseUrl, apiKey, model, null, reasoningEffort, systemPrompt, userPrompt, timeoutSeconds);
    }

    public AiChatResult sendWebSearchCompletionWithConfig(
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String reasoningEffort,
            String systemPrompt,
            String userPrompt,
            int timeoutSeconds
    ) {
        if (baseUrl == null || baseUrl.isBlank() || apiKey == null || apiKey.isBlank() || model == null || model.isBlank()) {
            throw new IllegalStateException("模型尚未配置（BASE_URL / API_KEY / MODEL），无法执行原生联网背调");
        }
        int effectiveTimeout = Math.max(15, timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS);
        String trimmedModel = model.trim();
        String trimmedKey = apiKey.trim();
        String normalizedEffort = normalizeReasoningEffort(reasoningEffort);
        long startMs = System.currentTimeMillis();
        long deadlineNanos = nanoClock.getAsLong() + TimeUnit.SECONDS.toNanos(effectiveTimeout);

        List<NativeWebSearchDialect> plan = resolveNativeWebSearchPlan(baseUrl, trimmedModel);
        AiChatResult bestNoCitationResult = null;
        List<NativeWebSearchFailure> failures = new ArrayList<>();
        String lastEndpoint = buildResponsesEndpoint(baseUrl);

        for (NativeWebSearchDialect dialect : plan) {
            if (Thread.currentThread().isInterrupted()) {
                log.warn("模型原生联网线程已中断，停止尝试后续协议: model={}", trimmedModel);
                failures.add(new NativeWebSearchFailure(dialect, lastEndpoint, -1, "", "", NativeWebSearchFailure.KIND_INTERRUPTED));
                break;
            }
            if (remainingTimeoutSeconds(deadlineNanos, effectiveTimeout) <= 0) {
                log.warn("模型原生联网总超时预算已耗尽，停止尝试后续协议: dialect={}, model={}", dialect, trimmedModel);
                failures.add(NativeWebSearchFailure.budgetExhausted(dialect, lastEndpoint));
                break;
            }
            String dialectEndpoint = endpointForDialect(dialect, baseUrl);
            if (dialectEndpoint != null && !dialectEndpoint.isBlank()) {
                lastEndpoint = dialectEndpoint;
            }
            try {
                DialectAttempt attempt = executeNativeWebSearchDialect(
                        dialect, baseUrl, trimmedKey, trimmedModel, overrideProxy, normalizedEffort,
                        systemPrompt, userPrompt, effectiveTimeout, startMs, deadlineNanos
                );
                if (attempt != null && attempt.endpoint() != null && !attempt.endpoint().isBlank()) {
                    lastEndpoint = attempt.endpoint();
                }
                AiChatResult result = attempt != null ? attempt.result() : null;
                if (result != null && result.webSearchApplied()) {
                    if (!result.citations().isEmpty()) {
                        return result;
                    }
                    if (bestNoCitationResult == null) {
                        bestNoCitationResult = result;
                    }
                } else if (attempt != null && attempt.failure() != null) {
                    failures.add(attempt.failure());
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("模型原生联网调用被中断，立即终止后续协议尝试: dialect={}, model={}", dialect, trimmedModel);
                failures.add(new NativeWebSearchFailure(dialect, lastEndpoint, -1, "", "", NativeWebSearchFailure.KIND_INTERRUPTED));
                break;
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) {
                    log.warn("模型原生联网调用期间线程被中断，立即终止后续协议尝试: dialect={}, model={}", dialect, trimmedModel);
                    failures.add(new NativeWebSearchFailure(dialect, lastEndpoint, -1, "", "", NativeWebSearchFailure.KIND_INTERRUPTED));
                    break;
                }
                log.warn("模型原生联网协议调用异常 (dialect={}, model={}): {}", dialect, trimmedModel, e.getMessage());
                failures.add(classifyNativeSearchException(dialect, lastEndpoint, trimmedKey, e));
            }
        }

        if (bestNoCitationResult != null) {
            return bestNoCitationResult;
        }
        NativeWebSearchFailure primaryFailure = selectPrimaryFailure(failures);
        String finalEndpoint = primaryFailure != null && primaryFailure.endpoint() != null && !primaryFailure.endpoint().isBlank()
                ? primaryFailure.endpoint()
                : lastEndpoint;
        return new AiChatResult("", trimmedModel, finalEndpoint, -1, -1, -1,
                Math.max(1L, System.currentTimeMillis() - startMs), null, false, List.of(), primaryFailure);
    }

    /**
     * 按网关域名与模型家族规划原生联网搜索协议顺序：
     * 仅路由到可返回服务端结构化网页出处的单轮联网协议，避免触发扣费却无出处的兼容回退。
     */
    public static List<NativeWebSearchDialect> resolveNativeWebSearchPlan(String baseUrl, String model) {
        String host = extractHostLower(baseUrl);
        String modelTail = normalizeModelFamilyKey(model);
        List<NativeWebSearchDialect> plan = new ArrayList<>();

        if (isDashScopeStandardHost(host)) {
            plan.add(NativeWebSearchDialect.DASHSCOPE_NATIVE);
            plan.add(NativeWebSearchDialect.OPENAI_RESPONSES);
            return List.copyOf(plan);
        }
        if (host.endsWith(".maas.aliyuncs.com")) {
            plan.add(NativeWebSearchDialect.OPENAI_RESPONSES);
            plan.add(NativeWebSearchDialect.DASHSCOPE_NATIVE);
            return List.copyOf(plan);
        }
        if (isHostOrSubdomain(host, "bigmodel.cn") || isHostOrSubdomain(host, "z.ai")) {
            return List.of(NativeWebSearchDialect.ZHIPU_CHAT);
        }
        if (isHostOrSubdomain(host, "hunyuan.cloud.tencent.com")) {
            return List.of(NativeWebSearchDialect.HUNYUAN_CHAT);
        }
        if (host.equals("qianfan.baidubce.com") || host.endsWith(".baidubce.com")) {
            return List.of(NativeWebSearchDialect.QIANFAN_CHAT);
        }
        if (isHostOrSubdomain(host, "volces.com")) {
            return List.of(NativeWebSearchDialect.OPENAI_RESPONSES);
        }
        if (isHostOrSubdomain(host, "openrouter.ai")) {
            return List.of(NativeWebSearchDialect.OPENROUTER_CHAT, NativeWebSearchDialect.OPENAI_RESPONSES);
        }

        // OpenAI / Gemini / OneAPI / NewAPI / 自定义中转站：默认优先标准 Responses API；
        // 仅对明确能通过 Chat Completions 返回结构化网页出处的国产协议补充回退
        // （百炼标准 compatible-mode Chat Completions 默认不返回 search_info 来源，故不做盲目回退以避免白耗搜索额度）
        plan.add(NativeWebSearchDialect.OPENAI_RESPONSES);
        if (modelTail.startsWith("glm") || modelTail.startsWith("chatglm")) {
            plan.add(NativeWebSearchDialect.ZHIPU_CHAT);
        } else if (modelTail.startsWith("hunyuan")) {
            plan.add(NativeWebSearchDialect.HUNYUAN_CHAT);
        } else if (modelTail.startsWith("ernie")) {
            plan.add(NativeWebSearchDialect.QIANFAN_CHAT);
        }
        return List.copyOf(plan);
    }

    private int remainingTimeoutSeconds(long deadlineNanos, int maxSeconds) {
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoClock.getAsLong());
        if (remainingMs < 1_000L) {
            return 0;
        }
        return (int) Math.min(maxSeconds, remainingMs / 1_000L);
    }

    private RawJsonResponse sendWithinDeadline(
            String endpoint,
            String apiKey,
            String overrideProxy,
            JSONObject payload,
            long deadlineNanos,
            int maxSeconds
    ) throws Exception {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("模型原生联网请求已中断");
        }
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoClock.getAsLong());
        if (remainingMs < 1_000L) {
            log.warn("模型原生联网剩余超时预算不足，跳过本次发送: endpoint={}", endpoint);
            return null;
        }
        long maxMs = TimeUnit.SECONDS.toMillis(Math.max(1, maxSeconds));
        long boundedMs = Math.min(maxMs, remainingMs);
        RawJsonTransport overrideTransport = this.customRawJsonTransport;
        if (overrideTransport != null) {
            int remainingSec = (int) Math.min(maxSeconds, boundedMs / 1_000L);
            if (remainingSec <= 0) {
                log.warn("模型原生联网剩余超时预算不足，跳过本次发送: endpoint={}", endpoint);
                return null;
            }
            return overrideTransport.send(endpoint, apiKey, overrideProxy, payload, remainingSec);
        }
        HttpResponse<String> resp = sendRawJsonWithBudgetMs(endpoint, apiKey, overrideProxy, payload, boundedMs);
        return new RawJsonResponse(resp.statusCode(), resp.body());
    }

    private DialectAttempt executeNativeWebSearchDialect(
            NativeWebSearchDialect dialect,
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String reasoningEffort,
            String systemPrompt,
            String userPrompt,
            int maxTimeoutSeconds,
            long startMs,
            long deadlineNanos
    ) throws Exception {
        return switch (dialect) {
            case OPENAI_RESPONSES -> executeOpenAiResponsesWebSearch(
                    baseUrl, apiKey, model, overrideProxy, reasoningEffort, systemPrompt, userPrompt, maxTimeoutSeconds, startMs, deadlineNanos);
            case DASHSCOPE_NATIVE -> executeDashScopeNativeWebSearch(
                    baseUrl, apiKey, model, overrideProxy, systemPrompt, userPrompt, maxTimeoutSeconds, startMs, deadlineNanos);
            case ZHIPU_CHAT -> executeZhipuWebSearch(
                    baseUrl, apiKey, model, overrideProxy, systemPrompt, userPrompt, maxTimeoutSeconds, startMs, deadlineNanos);
            case HUNYUAN_CHAT -> executeHunyuanWebSearch(
                    baseUrl, apiKey, model, overrideProxy, systemPrompt, userPrompt, maxTimeoutSeconds, startMs, deadlineNanos);
            case QIANFAN_CHAT -> executeQianfanWebSearch(
                    baseUrl, apiKey, model, overrideProxy, systemPrompt, userPrompt, maxTimeoutSeconds, startMs, deadlineNanos);
            case OPENROUTER_CHAT -> executeOpenRouterWebSearch(
                    baseUrl, apiKey, model, overrideProxy, systemPrompt, userPrompt, maxTimeoutSeconds, startMs, deadlineNanos);
        };
    }

    private String endpointForDialect(NativeWebSearchDialect dialect, String baseUrl) {
        return switch (dialect) {
            case OPENAI_RESPONSES -> buildResponsesEndpoint(baseUrl);
            case DASHSCOPE_NATIVE -> buildDashScopeNativeEndpoint(baseUrl);
            case ZHIPU_CHAT, HUNYUAN_CHAT, QIANFAN_CHAT, OPENROUTER_CHAT -> buildChatCompletionsEndpoint(baseUrl);
        };
    }

    private DialectAttempt finalizeNativeSearchAttempt(
            NativeWebSearchDialect dialect,
            String endpoint,
            String apiKey,
            RawJsonResponse resp,
            boolean isResponses,
            String model,
            long startMs,
            String appliedEffort,
            String logLabel
    ) {
        if (resp == null) {
            return DialectAttempt.failed(NativeWebSearchFailure.budgetExhausted(dialect, endpoint));
        }
        if (resp.statusCode() == 200) {
            AiChatResult parsed = parseSuccessResponse(resp.body(), endpoint, isResponses, model, startMs, appliedEffort, true);
            if (parsed.webSearchApplied()) {
                return DialectAttempt.succeeded(parsed);
            }
            return DialectAttempt.failed(new NativeWebSearchFailure(
                    dialect, endpoint, 200, "", "", NativeWebSearchFailure.KIND_NO_SEARCH_TRIGGERED));
        }
        log.warn("{}返回非 200 (status={}, endpoint={}): {}",
                logLabel, resp.statusCode(), endpoint, truncate(resp.body(), 320));
        return DialectAttempt.failed(buildHttpFailure(dialect, endpoint, apiKey, resp.statusCode(), resp.body()));
    }

    private DialectAttempt executeOpenAiResponsesWebSearch(
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String reasoningEffort,
            String systemPrompt,
            String userPrompt,
            int maxTimeoutSeconds,
            long startMs,
            long deadlineNanos
    ) throws Exception {
        String endpoint = buildResponsesEndpoint(baseUrl);
        JSONObject payload = buildWebSearchResponsesPayload(model, systemPrompt, userPrompt, reasoningEffort);
        RawJsonResponse resp = sendWithinDeadline(endpoint, apiKey, overrideProxy, payload, deadlineNanos, maxTimeoutSeconds);
        if (resp == null) return DialectAttempt.failed(NativeWebSearchFailure.budgetExhausted(NativeWebSearchDialect.OPENAI_RESPONSES, endpoint));
        String appliedEffort = reasoningEffort;
        if ((resp.statusCode() == 400 || resp.statusCode() == 422) && reasoningEffort != null && isParameterCompatibilityError(resp.body())) {
            JSONObject plainPayload = buildWebSearchResponsesPayload(model, systemPrompt, userPrompt, null);
            RawJsonResponse retryResp = sendWithinDeadline(endpoint, apiKey, overrideProxy, plainPayload, deadlineNanos, maxTimeoutSeconds);
            if (retryResp != null) {
                resp = retryResp;
                appliedEffort = null;
            }
        }
        return finalizeNativeSearchAttempt(NativeWebSearchDialect.OPENAI_RESPONSES, endpoint, apiKey, resp,
                true, model, startMs, appliedEffort, "Responses 原生联网接口未启用或");
    }

    private DialectAttempt executeDashScopeNativeWebSearch(
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String systemPrompt,
            String userPrompt,
            int maxTimeoutSeconds,
            long startMs,
            long deadlineNanos
    ) throws Exception {
        String endpoint = buildDashScopeNativeEndpoint(baseUrl);
        if (endpoint == null) {
            return DialectAttempt.failed(new NativeWebSearchFailure(
                    NativeWebSearchDialect.DASHSCOPE_NATIVE, "", -1, "", "无法构建百炼原生联网接口地址", NativeWebSearchFailure.KIND_UNKNOWN));
        }
        boolean disableThinking = isQwenThinkingSensitiveModel(model);
        JSONObject payload = buildDashScopeNativeWebSearchPayload(model, systemPrompt, userPrompt, true, disableThinking);
        RawJsonResponse resp = sendWithinDeadline(endpoint, apiKey, overrideProxy, payload, deadlineNanos, maxTimeoutSeconds);
        if (resp == null) return DialectAttempt.failed(NativeWebSearchFailure.budgetExhausted(NativeWebSearchDialect.DASHSCOPE_NATIVE, endpoint));
        if ((resp.statusCode() == 400 || resp.statusCode() == 422) && isDashScopeRetryableParamError(resp.body())) {
            boolean needDisableThinking = disableThinking || mentionsEnableThinkingError(resp.body());
            JSONObject retryPayload = buildDashScopeNativeWebSearchPayload(model, systemPrompt, userPrompt, false, needDisableThinking);
            RawJsonResponse retryResp = sendWithinDeadline(endpoint, apiKey, overrideProxy, retryPayload, deadlineNanos, maxTimeoutSeconds);
            if (retryResp != null) {
                resp = retryResp;
            }
        }
        return finalizeNativeSearchAttempt(NativeWebSearchDialect.DASHSCOPE_NATIVE, endpoint, apiKey, resp,
                false, model, startMs, null, "阿里云百炼原生联网接口");
    }

    private DialectAttempt executeZhipuWebSearch(
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String systemPrompt,
            String userPrompt,
            int maxTimeoutSeconds,
            long startMs,
            long deadlineNanos
    ) throws Exception {
        String endpoint = buildChatCompletionsEndpoint(baseUrl);
        JSONObject payload = buildZhipuWebSearchPayload(model, systemPrompt, userPrompt, true);
        RawJsonResponse resp = sendWithinDeadline(endpoint, apiKey, overrideProxy, payload, deadlineNanos, maxTimeoutSeconds);
        if (resp == null) return DialectAttempt.failed(NativeWebSearchFailure.budgetExhausted(NativeWebSearchDialect.ZHIPU_CHAT, endpoint));
        if ((resp.statusCode() == 400 || resp.statusCode() == 422) && isZhipuRetryableSearchParamError(resp.body())) {
            JSONObject retryPayload = buildZhipuWebSearchPayload(model, systemPrompt, userPrompt, false);
            RawJsonResponse retryResp = sendWithinDeadline(endpoint, apiKey, overrideProxy, retryPayload, deadlineNanos, maxTimeoutSeconds);
            if (retryResp != null) {
                resp = retryResp;
            }
        }
        return finalizeNativeSearchAttempt(NativeWebSearchDialect.ZHIPU_CHAT, endpoint, apiKey, resp,
                false, model, startMs, null, "智谱 GLM 原生联网接口");
    }

    private DialectAttempt executeHunyuanWebSearch(
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String systemPrompt,
            String userPrompt,
            int maxTimeoutSeconds,
            long startMs,
            long deadlineNanos
    ) throws Exception {
        String endpoint = buildChatCompletionsEndpoint(baseUrl);
        JSONObject payload = buildHunyuanWebSearchPayload(model, systemPrompt, userPrompt, true);
        RawJsonResponse resp = sendWithinDeadline(endpoint, apiKey, overrideProxy, payload, deadlineNanos, maxTimeoutSeconds);
        if (resp == null) return DialectAttempt.failed(NativeWebSearchFailure.budgetExhausted(NativeWebSearchDialect.HUNYUAN_CHAT, endpoint));
        if ((resp.statusCode() == 400 || resp.statusCode() == 422) && isParameterCompatibilityError(resp.body())) {
            JSONObject retryPayload = buildHunyuanWebSearchPayload(model, systemPrompt, userPrompt, false);
            RawJsonResponse retryResp = sendWithinDeadline(endpoint, apiKey, overrideProxy, retryPayload, deadlineNanos, maxTimeoutSeconds);
            if (retryResp != null) {
                resp = retryResp;
            }
        }
        return finalizeNativeSearchAttempt(NativeWebSearchDialect.HUNYUAN_CHAT, endpoint, apiKey, resp,
                false, model, startMs, null, "腾讯混元原生联网接口");
    }

    private DialectAttempt executeQianfanWebSearch(
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String systemPrompt,
            String userPrompt,
            int maxTimeoutSeconds,
            long startMs,
            long deadlineNanos
    ) throws Exception {
        String endpoint = buildChatCompletionsEndpoint(baseUrl);
        JSONObject payload = buildQianfanWebSearchPayload(model, systemPrompt, userPrompt, true);
        RawJsonResponse resp = sendWithinDeadline(endpoint, apiKey, overrideProxy, payload, deadlineNanos, maxTimeoutSeconds);
        if (resp == null) return DialectAttempt.failed(NativeWebSearchFailure.budgetExhausted(NativeWebSearchDialect.QIANFAN_CHAT, endpoint));
        if ((resp.statusCode() == 400 || resp.statusCode() == 422) && isParameterCompatibilityError(resp.body())) {
            JSONObject retryPayload = buildQianfanWebSearchPayload(model, systemPrompt, userPrompt, false);
            RawJsonResponse retryResp = sendWithinDeadline(endpoint, apiKey, overrideProxy, retryPayload, deadlineNanos, maxTimeoutSeconds);
            if (retryResp != null) {
                resp = retryResp;
            }
        }
        return finalizeNativeSearchAttempt(NativeWebSearchDialect.QIANFAN_CHAT, endpoint, apiKey, resp,
                false, model, startMs, null, "百度千帆原生联网接口");
    }

    private DialectAttempt executeOpenRouterWebSearch(
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String systemPrompt,
            String userPrompt,
            int maxTimeoutSeconds,
            long startMs,
            long deadlineNanos
    ) throws Exception {
        String endpoint = buildChatCompletionsEndpoint(baseUrl);
        JSONObject payload = buildOpenRouterWebSearchPayload(model, systemPrompt, userPrompt, false);
        RawJsonResponse resp = sendWithinDeadline(endpoint, apiKey, overrideProxy, payload, deadlineNanos, maxTimeoutSeconds);
        if (resp == null) return DialectAttempt.failed(NativeWebSearchFailure.budgetExhausted(NativeWebSearchDialect.OPENROUTER_CHAT, endpoint));
        if (resp.statusCode() == 400 || resp.statusCode() == 422) {
            JSONObject legacyPayload = buildOpenRouterWebSearchPayload(model, systemPrompt, userPrompt, true);
            RawJsonResponse retryResp = sendWithinDeadline(endpoint, apiKey, overrideProxy, legacyPayload, deadlineNanos, maxTimeoutSeconds);
            if (retryResp != null) {
                resp = retryResp;
            }
        }
        return finalizeNativeSearchAttempt(NativeWebSearchDialect.OPENROUTER_CHAT, endpoint, apiKey, resp,
                false, model, startMs, null, "OpenRouter 原生联网接口");
    }

    private static boolean isZhipuRetryableSearchParamError(String body) {
        if (body == null) return false;
        return isParameterCompatibilityError(body) || body.toLowerCase(Locale.ROOT).contains("search_engine");
    }

    private static NativeWebSearchFailure buildHttpFailure(
            NativeWebSearchDialect dialect,
            String endpoint,
            String apiKey,
            int statusCode,
            String rawBody
    ) {
        String errorCode = "";
        String errorMessage = "";
        if (rawBody != null && !rawBody.isBlank()) {
            String trimmed = rawBody.trim();
            if (trimmed.startsWith("{")) {
                try {
                    JSONObject root = new JSONObject(trimmed);
                    JSONObject errObj = root.optJSONObject("error");
                    if (errObj != null) {
                        errorCode = firstNonBlank(optScalarString(errObj, "code"), optScalarString(errObj, "type"));
                        errorMessage = firstNonBlank(optScalarString(errObj, "message"), optScalarString(errObj, "msg"));
                    } else if (root.opt("error") instanceof String errStr && !errStr.isBlank()) {
                        errorMessage = errStr;
                    }
                    if (errorCode == null || errorCode.isBlank()) {
                        errorCode = firstNonBlank(optScalarString(root, "code"), optScalarString(root, "error_code"));
                    }
                    if (errorMessage == null || errorMessage.isBlank()) {
                        errorMessage = firstNonBlank(
                                optScalarString(root, "message"),
                                firstNonBlank(optScalarString(root, "error_msg"),
                                        firstNonBlank(optScalarString(root, "msg"), optScalarString(root, "detail")))
                        );
                    }
                } catch (Exception ignore) {
                    errorMessage = trimmed;
                }
            } else {
                errorMessage = trimmed;
            }
        }
        return new NativeWebSearchFailure(
                dialect,
                endpoint != null ? endpoint : "",
                statusCode,
                sanitizeDiagnosticText(errorCode, apiKey, 40),
                sanitizeDiagnosticText(errorMessage, apiKey, 160),
                NativeWebSearchFailure.KIND_HTTP_ERROR
        );
    }

    private static NativeWebSearchFailure classifyNativeSearchException(
            NativeWebSearchDialect dialect,
            String endpoint,
            String apiKey,
            Exception e
    ) {
        String kind;
        String msg = e != null ? e.getMessage() : "";
        if (hasCauseOfType(e, HttpTimeoutException.class, SocketTimeoutException.class, TimeoutException.class)) {
            kind = NativeWebSearchFailure.KIND_TIMEOUT;
        } else if (hasCauseOfType(e, UnknownHostException.class, ConnectException.class, NoRouteToHostException.class,
                SSLHandshakeException.class, IOException.class)) {
            kind = NativeWebSearchFailure.KIND_NETWORK_ERROR;
        } else if (msg != null && msg.contains("AI 返回内容为空")) {
            kind = NativeWebSearchFailure.KIND_EMPTY_RESPONSE;
        } else if (e instanceof org.json.JSONException) {
            kind = NativeWebSearchFailure.KIND_PARSE_ERROR;
        } else {
            kind = NativeWebSearchFailure.KIND_UNKNOWN;
        }
        return new NativeWebSearchFailure(
                dialect,
                endpoint != null ? endpoint : "",
                -1,
                "",
                sanitizeDiagnosticText(msg, apiKey, 160),
                kind
        );
    }

    private static NativeWebSearchFailure selectPrimaryFailure(List<NativeWebSearchFailure> failures) {
        if (failures == null || failures.isEmpty()) return null;
        NativeWebSearchFailure best = null;
        int bestScore = Integer.MIN_VALUE;
        for (NativeWebSearchFailure candidate : failures) {
            if (candidate == null) continue;
            int score = failurePriority(candidate);
            if (score > bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        return best;
    }

    private static int failurePriority(NativeWebSearchFailure f) {
        if (f == null) return Integer.MIN_VALUE;
        if (NativeWebSearchFailure.KIND_HTTP_ERROR.equals(f.failureKind())) {
            int status = f.httpStatus();
            if (status == 401 || status == 402 || status == 403 || status == 429) return 100;
            if (status == 400 || status == 422) return 80;
            if (status >= 500 && status != 501) return 70;
            if (status == 404 || status == 405 || status == 501) return 20;
            return 60;
        }
        return switch (f.failureKind()) {
            case NativeWebSearchFailure.KIND_NO_SEARCH_TRIGGERED -> 90;
            case NativeWebSearchFailure.KIND_EMPTY_RESPONSE -> 85;
            case NativeWebSearchFailure.KIND_TIMEOUT -> 65;
            case NativeWebSearchFailure.KIND_NETWORK_ERROR -> 60;
            case NativeWebSearchFailure.KIND_PARSE_ERROR, NativeWebSearchFailure.KIND_UNKNOWN -> 50;
            case NativeWebSearchFailure.KIND_BUDGET_EXHAUSTED, NativeWebSearchFailure.KIND_INTERRUPTED -> 10;
            default -> 40;
        };
    }

    private static String optScalarString(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null;
        Object val = obj.opt(key);
        if (val instanceof String s) {
            return s.isBlank() ? null : s.trim();
        }
        if (val instanceof Number || val instanceof Boolean) {
            return String.valueOf(val);
        }
        return null;
    }

    private static String sanitizeDiagnosticText(String raw, String apiKey, int maxLen) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw.trim();
        if (cleaned.startsWith("<")) {
            cleaned = HTML_TAG_PATTERN.matcher(cleaned).replaceAll(" ");
        }
        if (apiKey != null && apiKey.trim().length() >= 6) {
            cleaned = cleaned.replace(apiKey.trim(), "[已隐藏密钥]");
        }
        cleaned = SECRET_REDACT_PATTERN.matcher(cleaned).replaceAll("[已隐藏密钥]");
        cleaned = cleaned.replaceAll("\\s+", " ").trim();
        return truncate(cleaned, maxLen);
    }

    @SafeVarargs
    private static boolean hasCauseOfType(Throwable t, Class<? extends Throwable>... types) {
        Throwable cursor = t;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            for (Class<? extends Throwable> type : types) {
                if (type.isInstance(cursor)) return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    public static JSONObject buildWebSearchResponsesPayload(
            String model,
            String systemPrompt,
            String userPrompt,
            String reasoningEffort
    ) {
        JSONObject req = buildRequestPayload(model, systemPrompt, userPrompt, true, false, false, reasoningEffort);
        JSONArray tools = new JSONArray();
        JSONObject ws = new JSONObject();
        ws.put("type", "web_search");
        tools.put(ws);
        req.put("tools", tools);
        return req;
    }

    public static String buildDashScopeNativeEndpoint(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.isBlank()) return null;
        try {
            URI uri = URI.create(normalized);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) return null;
            int port = uri.getPort();
            String origin = port >= 0 ? (scheme + "://" + host + ":" + port) : (scheme + "://" + host);
            return origin + "/api/v1/services/aigc/text-generation/generation";
        } catch (Exception e) {
            return null;
        }
    }

    public static JSONObject buildDashScopeNativeWebSearchPayload(
            String model,
            String systemPrompt,
            String userPrompt,
            boolean forcedSearch,
            boolean disableThinking
    ) {
        JSONObject req = new JSONObject();
        req.put("model", model);
        JSONObject input = new JSONObject();
        input.put("messages", buildChatMessages(systemPrompt, userPrompt));
        req.put("input", input);

        JSONObject parameters = new JSONObject();
        parameters.put("result_format", "message");
        parameters.put("enable_search", true);
        JSONObject searchOptions = new JSONObject();
        searchOptions.put("enable_source", true);
        if (forcedSearch) {
            searchOptions.put("forced_search", true);
        }
        parameters.put("search_options", searchOptions);
        if (disableThinking) {
            parameters.put("enable_thinking", false);
        }
        req.put("parameters", parameters);
        return req;
    }

    public static JSONObject buildZhipuWebSearchPayload(
            String model,
            String systemPrompt,
            String userPrompt,
            boolean includeSearchEngine
    ) {
        JSONObject req = buildRequestPayload(model, systemPrompt, userPrompt, false, false, false, null);
        JSONObject wsCfg = new JSONObject();
        wsCfg.put("enable", true);
        wsCfg.put("search_result", true);
        if (includeSearchEngine) {
            wsCfg.put("search_engine", "search_std");
        }
        JSONObject tool = new JSONObject();
        tool.put("type", "web_search");
        tool.put("web_search", wsCfg);
        req.put("tools", new JSONArray().put(tool));
        return req;
    }

    public static JSONObject buildHunyuanWebSearchPayload(
            String model,
            String systemPrompt,
            String userPrompt,
            boolean forceSearch
    ) {
        JSONObject req = buildRequestPayload(model, systemPrompt, userPrompt, false, false, false, null);
        req.put("enable_enhancement", true);
        req.put("search_info", true);
        req.put("citation", true);
        if (forceSearch) {
            req.put("force_search_enhancement", true);
        }
        return req;
    }

    public static JSONObject buildQianfanWebSearchPayload(
            String model,
            String systemPrompt,
            String userPrompt,
            boolean includeTrace
    ) {
        JSONObject req = buildRequestPayload(model, systemPrompt, userPrompt, false, false, false, null);
        JSONObject ws = new JSONObject();
        ws.put("enable", true);
        ws.put("enable_citation", true);
        if (includeTrace) {
            ws.put("enable_trace", true);
        }
        req.put("web_search", ws);
        return req;
    }

    public static JSONObject buildOpenRouterWebSearchPayload(
            String model,
            String systemPrompt,
            String userPrompt,
            boolean useLegacyPlugin
    ) {
        JSONObject req = buildRequestPayload(model, systemPrompt, userPrompt, false, false, false, null);
        if (useLegacyPlugin) {
            JSONObject plugin = new JSONObject();
            plugin.put("id", "web");
            plugin.put("max_results", 5);
            req.put("plugins", new JSONArray().put(plugin));
        } else {
            JSONObject tool = new JSONObject();
            tool.put("type", "openrouter:web_search");
            req.put("tools", new JSONArray().put(tool));
        }
        return req;
    }

    private static JSONArray buildChatMessages(String systemPrompt, String userPrompt) {
        JSONArray messages = new JSONArray();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            JSONObject sys = new JSONObject();
            sys.put("role", "system");
            sys.put("content", systemPrompt);
            messages.put(sys);
        }
        JSONObject usr = new JSONObject();
        usr.put("role", "user");
        usr.put("content", userPrompt != null ? userPrompt : "");
        messages.put(usr);
        return messages;
    }

    private static String extractHostLower(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.isBlank()) return "";
        try {
            String host = URI.create(normalized).getHost();
            return host != null ? host.trim().toLowerCase(Locale.ROOT) : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isDashScopeStandardHost(String host) {
        return host.equals("dashscope.aliyuncs.com")
                || host.equals("dashscope-intl.aliyuncs.com")
                || host.equals("dashscope-us.aliyuncs.com");
    }

    private static boolean isHostOrSubdomain(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    private static String normalizeModelFamilyKey(String model) {
        if (model == null || model.isBlank()) return "";
        String lower = model.trim().toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < lower.length()) {
            lower = lower.substring(slash + 1);
        }
        return lower;
    }

    private static boolean isQwenThinkingSensitiveModel(String model) {
        String m = normalizeModelFamilyKey(model);
        return m.startsWith("qwen3") && !m.contains("instruct");
    }

    private static boolean mentionsEnableThinkingError(String body) {
        if (body == null) return false;
        String lower = body.toLowerCase(Locale.ROOT);
        return lower.contains("enable_thinking") || lower.contains("non-streaming");
    }

    private static boolean isDashScopeRetryableParamError(String body) {
        return mentionsEnableThinkingError(body) || isParameterCompatibilityError(body)
                || (body != null && body.toLowerCase(Locale.ROOT).contains("search_options"))
                || (body != null && body.toLowerCase(Locale.ROOT).contains("forced_search"));
    }

    private HttpResponse<String> sendRawJson(
            String endpoint,
            String apiKey,
            String overrideProxy,
            JSONObject payload,
            int timeoutSeconds
    ) throws Exception {
        return sendRawJsonWithBudgetMs(endpoint, apiKey, overrideProxy, payload,
                TimeUnit.SECONDS.toMillis(Math.max(1, timeoutSeconds)));
    }

    /**
     * 使用 sendAsync + 总截止时间等待完整响应（含响应头与响应正文），到期立即取消底层请求。
     */
    HttpResponse<String> sendRawJsonWithBudgetMs(
            String endpoint,
            String apiKey,
            String overrideProxy,
            JSONObject payload,
            long timeoutMillis
    ) throws Exception {
        long effectiveMs = Math.max(1L, timeoutMillis);
        URI uri = URI.create(endpoint);
        int connectSec = (int) Math.max(1L, Math.min(30L, (effectiveMs + 999L) / 1_000L));
        HttpClient client = buildHttpClient(uri, overrideProxy, connectSec);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofMillis(effectiveMs))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .header("api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();
        CompletableFuture<HttpResponse<String>> future =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return future.get(effectiveMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            throw new HttpTimeoutException("AI 请求超时（含响应正文超过 " + effectiveMs + "ms）");
        } catch (InterruptedException ie) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw ie;
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw new RuntimeException(cause != null ? cause : ee);
        }
    }

    /**
     * 发送系统+用户双角色结构化请求，自动适配 Chat Completions / Responses API、推理强度与模型参数差异。
     */
    public AiChatResult sendChatCompletion(
            String systemPrompt,
            String userPrompt,
            boolean expectJson,
            int timeoutSeconds
    ) {
        var cfg = configService.getAiConfigs();
        String reasoningEffort = configService.getConfigValue(CONFIG_KEY_REASONING_EFFORT);
        return sendChatCompletionWithConfig(
                cfg.get("BASE_URL"),
                cfg.get("API_KEY"),
                cfg.get("MODEL"),
                null,
                reasoningEffort,
                systemPrompt,
                userPrompt,
                expectJson,
                timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_DEEP_TIMEOUT_SECONDS
        );
    }

    /**
     * 发送多模态识图请求（同时兼容 Chat Completions image_url 与 Responses API input_image）。
     * 若当前模型为纯文本模型不支持识图，抛出明确提示而非模糊底层错误。
     */
    public AiChatResult sendVisionCompletion(
            String systemPrompt,
            String userPrompt,
            List<String> imageDataUrls,
            int timeoutSeconds
    ) {
        var cfg = configService.getAiConfigs();
        String baseUrl = cfg.get("BASE_URL");
        String apiKey = cfg.get("API_KEY");
        String model = cfg.get("MODEL");
        if (baseUrl == null || baseUrl.isBlank() || apiKey == null || apiKey.isBlank() || model == null || model.isBlank()) {
            throw new IllegalStateException("尚未配置 AI 模型（BASE_URL / API_KEY / MODEL）");
        }
        if (imageDataUrls == null || imageDataUrls.isEmpty()) {
            throw new IllegalArgumentException("请至少提供一张需要识别的图片");
        }

        int effectiveTimeout = Math.max(20, timeoutSeconds > 0 ? timeoutSeconds : 90);
        boolean preferResponses = shouldPreferResponsesEndpoint(baseUrl, model);
        String primaryEndpoint = preferResponses
                ? buildResponsesEndpoint(baseUrl)
                : buildChatCompletionsEndpoint(baseUrl);
        String fallbackEndpoint = preferResponses
                ? buildChatCompletionsEndpoint(baseUrl)
                : buildResponsesEndpoint(baseUrl);
        long startMs = System.currentTimeMillis();

        try {
            JSONObject primaryPayload = buildVisionPayload(model.trim(), systemPrompt, userPrompt, imageDataUrls, preferResponses);
            HttpResponse<String> resp = sendRawJson(primaryEndpoint, apiKey.trim(), null, primaryPayload, effectiveTimeout);
            if (resp.statusCode() == 200) {
                return parseSuccessResponse(resp.body(), primaryEndpoint, preferResponses, model.trim(), startMs, null);
            }

            int status = resp.statusCode();
            String errBody = resp.body();
            if (!primaryEndpoint.equals(fallbackEndpoint) && shouldTryFallbackEndpoint(status, errBody)) {
                boolean fbResponses = isResponsesEndpoint(fallbackEndpoint);
                JSONObject fbPayload = buildVisionPayload(model.trim(), systemPrompt, userPrompt, imageDataUrls, fbResponses);
                HttpResponse<String> fbResp = sendRawJson(fallbackEndpoint, apiKey.trim(), null, fbPayload, effectiveTimeout);
                if (fbResp.statusCode() == 200) {
                    return parseSuccessResponse(fbResp.body(), fallbackEndpoint, fbResponses, model.trim(), startMs, null);
                }
                status = fbResp.statusCode();
                errBody = fbResp.body();
            }

            String lower = errBody != null ? errBody.toLowerCase(Locale.ROOT) : "";
            if (status == 400 || status == 415 || status == 422
                    || lower.contains("image") || lower.contains("vision") || lower.contains("multimodal")) {
                throw new IllegalStateException("当前模型（" + model.trim()
                        + "）暂不支持识图。截图仍可正常本地存档，如需自动识图请切换多模态模型（如 GPT-4o / Gemini / Claude / Qwen-VL）。");
            }
            throw new RuntimeException("AI 识图请求失败（HTTP " + status + "）：" + truncate(errBody, 300));
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("AI 识图调用异常 (model={}): {}", model, e.getMessage());
            throw new RuntimeException("AI 识图调用失败：" + summarizeError(e.getMessage()), e);
        }
    }

    public static JSONObject buildVisionPayload(
            String model,
            String systemPrompt,
            String userPrompt,
            List<String> imageDataUrls,
            boolean useResponsesFormat
    ) {
        JSONObject req = new JSONObject();
        req.put("model", model);
        if (useResponsesFormat) {
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                req.put("instructions", systemPrompt);
            }
            JSONArray content = new JSONArray();
            content.put(new JSONObject().put("type", "input_text").put("text", userPrompt != null ? userPrompt : ""));
            for (String url : imageDataUrls) {
                if (url != null && !url.isBlank()) {
                    content.put(new JSONObject().put("type", "input_image").put("image_url", url));
                }
            }
            JSONArray input = new JSONArray();
            input.put(new JSONObject().put("role", "user").put("content", content));
            req.put("input", input);
        } else {
            JSONArray messages = new JSONArray();
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                messages.put(new JSONObject().put("role", "system").put("content", systemPrompt));
            }
            JSONArray content = new JSONArray();
            content.put(new JSONObject().put("type", "text").put("text", userPrompt != null ? userPrompt : ""));
            for (String url : imageDataUrls) {
                if (url != null && !url.isBlank()) {
                    content.put(new JSONObject()
                            .put("type", "image_url")
                            .put("image_url", new JSONObject().put("url", url)));
                }
            }
            messages.put(new JSONObject().put("role", "user").put("content", content));
            req.put("messages", messages);
        }
        return req;
    }

    /**
     * 从配置的 OpenAI 兼容网关（OpenAI / DeepSeek / OneAPI / NewAPI / Ollama）拉取可用模型列表。
     */
    public Map<String, Object> fetchAvailableModels(
            String overrideBaseUrl,
            String overrideApiKey,
            String overrideProxy
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        GatewayConfig gateway;
        try {
            gateway = resolveGateway(overrideBaseUrl, overrideApiKey, null);
        } catch (IllegalArgumentException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return resp;
        }

        String endpoint = buildModelsEndpoint(gateway.baseUrl());
        long startMs = System.currentTimeMillis();
        try {
            URI uri = URI.create(endpoint);
            HttpClient client = buildHttpClient(uri, overrideProxy, 20);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + gateway.apiKey())
                    .header("api-key", gateway.apiKey())
                    .GET()
                    .build();
            HttpResponse<String> httpResp = client.send(req, HttpResponse.BodyHandlers.ofString());
            long elapsedMs = Math.max(1L, System.currentTimeMillis() - startMs);
            if (httpResp.statusCode() != 200) {
                resp.put("success", false);
                resp.put("endpointUsed", endpoint);
                resp.put("message", String.format("获取模型列表失败（HTTP %d）：%s",
                        httpResp.statusCode(), summarizeError(httpResp.body())));
                return resp;
            }

            List<Map<String, String>> models = parseModelsResponse(httpResp.body());
            resp.put("success", true);
            resp.put("models", models);
            resp.put("count", models.size());
            resp.put("endpointUsed", endpoint);
            resp.put("elapsedMs", elapsedMs);
            resp.put("message", models.isEmpty()
                    ? "接口连接成功，但网关未返回模型列表（你仍可手动输入模型名）"
                    : String.format("成功获取 %d 个可用模型（耗时 %dms）", models.size(), elapsedMs));
            return resp;
        } catch (Exception e) {
            log.warn("拉取可用模型列表异常 (endpoint={}): {}", endpoint, e.getMessage());
            resp.put("success", false);
            resp.put("endpointUsed", endpoint);
            resp.put("message", "获取模型列表失败：" + summarizeError(e.getMessage()));
            return resp;
        }
    }

    /**
     * 测试 LLM 连通性（支持前端传入未保存的表单覆盖值与思考强度，也支持留空读取已保存配置）。
     */
    public Map<String, Object> testConnection(
            String overrideBaseUrl,
            String overrideApiKey,
            String overrideModel,
            String overrideProxy
    ) {
        return testConnection(overrideBaseUrl, overrideApiKey, overrideModel, overrideProxy, null);
    }

    public Map<String, Object> testConnection(
            String overrideBaseUrl,
            String overrideApiKey,
            String overrideModel,
            String overrideProxy,
            String overrideReasoningEffort
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        String effort = overrideReasoningEffort != null
                ? overrideReasoningEffort
                : configService.getConfigValue(CONFIG_KEY_REASONING_EFFORT);
        String requestedEffort = normalizeReasoningEffort(effort);

        GatewayConfig gateway;
        try {
            gateway = resolveGateway(overrideBaseUrl, overrideApiKey, overrideModel);
        } catch (IllegalArgumentException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return resp;
        }
        String model = gateway.model();
        if (model == null || model.isBlank()) {
            resp.put("success", false);
            resp.put("message", "请先填写 AI 模型名称");
            return resp;
        }

        try {
            AiChatResult result = sendChatCompletionWithConfig(
                    gateway.baseUrl(),
                    gateway.apiKey(),
                    model,
                    overrideProxy,
                    requestedEffort,
                    "You are a concise connectivity probe. Reply with valid JSON only.",
                    "请仅回复 JSON: {\"ok\":true,\"reply\":\"pong\"}",
                    true,
                    30
            );
            String resolvedModel = firstNonBlank(result.modelUsed(), model);
            String effortHint = "";
            if (requestedEffort != null) {
                effortHint = result.reasoningEffortApplied() != null
                        ? "，推理强度：" + result.reasoningEffortApplied()
                        : "（该模型未接受推理强度参数，已自动兼容降级）";
            }
            resp.put("success", true);
            resp.put("modelUsed", resolvedModel);
            resp.put("endpointUsed", result.endpointUsed());
            resp.put("elapsedMs", result.elapsedMs());
            resp.put("totalTokens", result.totalTokens());
            resp.put("reasoningEffortApplied", result.reasoningEffortApplied());
            resp.put("message", String.format(
                    "LLM 连接成功！模型：%s，耗时 %dms（端点：%s）%s",
                    resolvedModel,
                    result.elapsedMs(),
                    shortEndpointMode(result.endpointUsed()),
                    effortHint
            ));
            return resp;
        } catch (Exception e) {
            resp.put("success", false);
            resp.put("message", "LLM 连接失败：" + summarizeError(e.getMessage()));
            return resp;
        }
    }

    public AiChatResult sendChatCompletionWithConfig(
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String systemPrompt,
            String userPrompt,
            boolean expectJson,
            int timeoutSeconds
    ) {
        return sendChatCompletionWithConfig(
                baseUrl, apiKey, model, overrideProxy, null,
                systemPrompt, userPrompt, expectJson, timeoutSeconds
        );
    }

    /**
     * 使用指定配置发送聊天补全请求，支持：
     * 1. 本地/内网地址自动绕过 AI_PROXY（确保本机兼容网关 / Ollama 127.0.0.1 直连不撞外网代理）；
     * 2. 自动兼容 Chat Completions 与 Responses API，并在端点/参数 400/404 时自愈回退；
     * 3. 兼容推理模型思考强度参数（reasoning.effort / reasoning_effort），非推理模型遇到 400 自动剥离降级。
     */
    public AiChatResult sendChatCompletionWithConfig(
            String baseUrl,
            String apiKey,
            String model,
            String overrideProxy,
            String reasoningEffort,
            String systemPrompt,
            String userPrompt,
            boolean expectJson,
            int timeoutSeconds
    ) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("缺少必要配置: BASE_URL");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("缺少必要配置: API_KEY");
        }
        if (model == null || model.isBlank()) {
            throw new IllegalStateException("缺少必要配置: MODEL");
        }

        int effectiveTimeout = Math.max(10, timeoutSeconds);
        String normalizedEffort = normalizeReasoningEffort(reasoningEffort);
        boolean preferResponses = shouldPreferResponsesEndpoint(baseUrl, model);
        String primaryEndpoint = preferResponses
                ? buildResponsesEndpoint(baseUrl)
                : buildChatCompletionsEndpoint(baseUrl);
        String fallbackEndpoint = preferResponses
                ? buildChatCompletionsEndpoint(baseUrl)
                : buildResponsesEndpoint(baseUrl);

        boolean allowTemperature = !isRestrictedParameterModel(model);
        boolean allowResponseFormat = expectJson && !preferResponses && !isRestrictedParameterModel(model);

        long startMs = System.currentTimeMillis();
        try {
            return executeWithFallbacks(
                    primaryEndpoint,
                    fallbackEndpoint,
                    apiKey.trim(),
                    model.trim(),
                    overrideProxy,
                    normalizedEffort,
                    systemPrompt,
                    userPrompt,
                    allowTemperature,
                    allowResponseFormat,
                    effectiveTimeout,
                    startMs
            );
        } catch (Exception e) {
            log.error("调用 AI 服务异常 (model={}, endpoint={})", model, primaryEndpoint, e);
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    private AiChatResult executeWithFallbacks(
            String primaryEndpoint,
            String fallbackEndpoint,
            String apiKey,
            String model,
            String overrideProxy,
            String reasoningEffort,
            String systemPrompt,
            String userPrompt,
            boolean allowTemperature,
            boolean allowResponseFormat,
            int timeoutSeconds,
            long startMs
    ) throws Exception {
        boolean isPrimaryResponses = isResponsesEndpoint(primaryEndpoint);
        HttpResponse<String> response = invokeHttp(
                primaryEndpoint, apiKey, model, overrideProxy, reasoningEffort, systemPrompt, userPrompt,
                isPrimaryResponses, allowTemperature, allowResponseFormat, timeoutSeconds
        );

        if (response.statusCode() == 200) {
            return parseSuccessResponse(response.body(), primaryEndpoint, isPrimaryResponses, model, startMs, reasoningEffort);
        }

        int status = response.statusCode();
        String errBody = response.body();
        log.warn("AI 主端点返回非 200: status={}, endpoint={}, body={}", status, primaryEndpoint, truncate(errBody, 600));

        // 1) 参数不兼容（如 temperature / response_format / reasoning_effort / reasoning 限制，兼容 400 与 422）先在同端点剥离可选参数重试
        if ((status == 400 || status == 422) && (allowTemperature || allowResponseFormat || reasoningEffort != null) && isParameterCompatibilityError(errBody)) {
            log.warn("检测到参数兼容性错误，剥离 temperature/response_format/reasoning 重试同一端点: {}", primaryEndpoint);
            HttpResponse<String> strippedResp = invokeHttp(
                    primaryEndpoint, apiKey, model, overrideProxy, null, systemPrompt, userPrompt,
                    isPrimaryResponses, false, false, timeoutSeconds
            );
            if (strippedResp.statusCode() == 200) {
                return parseSuccessResponse(strippedResp.body(), primaryEndpoint, isPrimaryResponses, model, startMs, null);
            }
            status = strippedResp.statusCode();
            errBody = strippedResp.body();
        }

        // 2) 端点协议不兼容（Chat Completions ↔ Responses API）时自动切换备用端点重试一次（先尝试保留 reasoningEffort，失败再剥离）
        if (!primaryEndpoint.equals(fallbackEndpoint) && shouldTryFallbackEndpoint(status, errBody)) {
            boolean isFallbackResponses = isResponsesEndpoint(fallbackEndpoint);
            log.warn("自动切换兼容端点重试: {} -> {}", primaryEndpoint, fallbackEndpoint);
            HttpResponse<String> fbResp = invokeHttp(
                    fallbackEndpoint, apiKey, model, overrideProxy, reasoningEffort, systemPrompt, userPrompt,
                    isFallbackResponses, false, false, timeoutSeconds
            );
            if (fbResp.statusCode() == 200) {
                return parseSuccessResponse(fbResp.body(), fallbackEndpoint, isFallbackResponses, model, startMs, reasoningEffort);
            }
            if ((fbResp.statusCode() == 400 || fbResp.statusCode() == 422) && reasoningEffort != null && isParameterCompatibilityError(fbResp.body())) {
                HttpResponse<String> fbPlain = invokeHttp(
                        fallbackEndpoint, apiKey, model, overrideProxy, null, systemPrompt, userPrompt,
                        isFallbackResponses, false, false, timeoutSeconds
                );
                if (fbPlain.statusCode() == 200) {
                    return parseSuccessResponse(fbPlain.body(), fallbackEndpoint, isFallbackResponses, model, startMs, null);
                }
                fbResp = fbPlain;
            }
            log.error("AI 备用端点仍失败: status={}, endpoint={}, body={}", fbResp.statusCode(), fallbackEndpoint, truncate(fbResp.body(), 600));
            throw new RuntimeException("AI请求失败，状态码: " + fbResp.statusCode() + ", 详情: " + truncate(fbResp.body(), 500));
        }

        throw new RuntimeException("AI请求失败，状态码: " + status + ", 详情: " + truncate(errBody, 500));
    }

    private HttpResponse<String> invokeHttp(
            String endpoint,
            String apiKey,
            String model,
            String overrideProxy,
            String reasoningEffort,
            String systemPrompt,
            String userPrompt,
            boolean useResponsesFormat,
            boolean includeTemperature,
            boolean includeJsonResponseFormat,
            int timeoutSeconds
    ) throws Exception {
        URI uri = URI.create(endpoint);
        HttpClient client = buildHttpClient(uri, overrideProxy, timeoutSeconds);

        JSONObject requestData = buildRequestPayload(
                model, systemPrompt, userPrompt, useResponsesFormat,
                includeTemperature, includeJsonResponseFormat, reasoningEffort
        );

        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .header("api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestData.toString()))
                .build();

        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /**
     * 构造 Chat Completions / Responses 请求体（公开便于单测断言 reasoning_effort 与 reasoning.effort 字段）。
     */
    public static JSONObject buildRequestPayload(
            String model,
            String systemPrompt,
            String userPrompt,
            boolean useResponsesFormat,
            boolean includeTemperature,
            boolean includeJsonResponseFormat,
            String reasoningEffort
    ) {
        JSONObject requestData = new JSONObject();
        requestData.put("model", model);
        if (includeTemperature) {
            requestData.put("temperature", 0.35);
        }
        String normalizedEffort = normalizeReasoningEffort(reasoningEffort);

        if (useResponsesFormat) {
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                requestData.put("instructions", systemPrompt);
            }
            requestData.put("input", userPrompt != null ? userPrompt : "");
            if (normalizedEffort != null) {
                JSONObject reasoning = new JSONObject();
                reasoning.put("effort", normalizedEffort);
                requestData.put("reasoning", reasoning);
            }
        } else {
            JSONArray messages = new JSONArray();
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                JSONObject sys = new JSONObject();
                sys.put("role", "system");
                sys.put("content", systemPrompt);
                messages.put(sys);
            }
            JSONObject usr = new JSONObject();
            usr.put("role", "user");
            usr.put("content", userPrompt != null ? userPrompt : "");
            messages.put(usr);
            requestData.put("messages", messages);
            if (includeJsonResponseFormat) {
                JSONObject rf = new JSONObject();
                rf.put("type", "json_object");
                requestData.put("response_format", rf);
            }
            if (normalizedEffort != null) {
                requestData.put("reasoning_effort", normalizedEffort);
            }
        }
        return requestData;
    }

    private AiChatResult parseSuccessResponse(
            String rawBody,
            String endpoint,
            boolean isResponses,
            String requestedModel,
            long startMs,
            String appliedEffort
    ) {
        return parseSuccessResponse(rawBody, endpoint, isResponses, requestedModel, startMs, appliedEffort, false);
    }

    private AiChatResult parseSuccessResponse(
            String rawBody,
            String endpoint,
            boolean isResponses,
            String requestedModel,
            long startMs,
            String appliedEffort,
            boolean requestedWebSearch
    ) {
        JSONObject responseObject = new JSONObject(rawBody);
        String requestId = responseObject.optString("id");
        long created = responseObject.optLong("created", responseObject.optLong("created_at", 0));
        String usedModel = firstNonBlank(responseObject.optString("model", null), requestedModel);

        String responseContent = extractResponseText(responseObject, isResponses);
        if (responseContent == null || responseContent.isBlank()) {
            throw new RuntimeException("AI 返回内容为空（模型：" + usedModel + "）");
        }

        List<WebCitation> citations = extractWebCitations(responseObject);
        boolean searchExecuted = requestedWebSearch && (hasWebSearchCallItem(responseObject) || !citations.isEmpty());

        JSONObject usageObject = responseObject.optJSONObject("usage");
        int promptTokens = usageObject != null
                ? usageObject.optInt("prompt_tokens", usageObject.optInt("input_tokens", -1)) : -1;
        int completionTokens = usageObject != null
                ? usageObject.optInt("completion_tokens", usageObject.optInt("output_tokens", -1)) : -1;
        int totalTokens = usageObject != null ? usageObject.optInt("total_tokens", -1) : -1;
        if (totalTokens < 0 && promptTokens >= 0 && completionTokens >= 0) {
            totalTokens = promptTokens + completionTokens;
        }

        long elapsedMs = Math.max(1L, System.currentTimeMillis() - startMs);
        LocalDateTime createdTime = created > 0
                ? Instant.ofEpochSecond(created).atZone(ZoneId.systemDefault()).toLocalDateTime()
                : LocalDateTime.now();
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        log.info("AI响应: id={}, time={}, model={}, endpoint={}, effort={}, webSearch={}({}), elapsedMs={}, tokens={}/{}/{}",
                requestId, createdTime.format(formatter), usedModel, shortEndpointMode(endpoint),
                appliedEffort != null ? appliedEffort : "auto",
                searchExecuted, citations.size(),
                elapsedMs, promptTokens, completionTokens, totalTokens);

        return new AiChatResult(responseContent, usedModel, endpoint, promptTokens, completionTokens, totalTokens,
                elapsedMs, appliedEffort, searchExecuted, citations);
    }

    /**
     * 从 OpenAI / 火山豆包 / 百炼 Responses API、百炼原生 search_info、智谱 web_search/search_result、
     * 腾讯混元 search_info、百度千帆 search_results/references、OpenRouter annotations 及 Gemini groundingMetadata
     * 中统一提取真实网页引用链接（严格防幻觉白名单来源）。
     */
    public static List<WebCitation> extractWebCitations(JSONObject root) {
        if (root == null) return List.of();
        Map<String, WebCitation> byUrl = new LinkedHashMap<>();

        // 1. OpenAI / 火山豆包 / 百炼 Responses API: output[] 数组
        JSONArray output = root.optJSONArray("output");
        if (output != null) {
            for (int i = 0; i < output.length(); i++) {
                JSONObject item = output.optJSONObject(i);
                if (item == null) continue;
                JSONArray content = item.optJSONArray("content");
                if (content != null) {
                    for (int j = 0; j < content.length(); j++) {
                        JSONObject part = content.optJSONObject(j);
                        if (part == null) continue;
                        collectAnnotations(part.optJSONArray("annotations"), byUrl);
                    }
                }
                JSONObject action = item.optJSONObject("action");
                if (action != null) {
                    collectSources(action.optJSONArray("sources"), byUrl);
                    collectSources(action.optJSONArray("results"), byUrl);
                }
                collectSources(item.optJSONArray("sources"), byUrl);
                collectSources(item.optJSONArray("results"), byUrl);
                collectSources(item.optJSONArray("search_results"), byUrl);
                collectSearchInfo(item.opt("search_info"), byUrl);
            }
        }

        // 2. 阿里云百炼 DashScope 原生接口: output 对象（含 output.search_info.search_results[]）
        JSONObject outputObj = root.optJSONObject("output");
        if (outputObj != null) {
            collectSearchInfo(outputObj.opt("search_info"), byUrl);
            collectSources(outputObj.optJSONArray("search_results"), byUrl);
            JSONArray outChoices = outputObj.optJSONArray("choices");
            if (outChoices != null && !outChoices.isEmpty()) {
                JSONObject first = outChoices.optJSONObject(0);
                JSONObject msg = first != null ? first.optJSONObject("message") : null;
                if (msg != null) {
                    collectAnnotations(msg.optJSONArray("annotations"), byUrl);
                }
            }
        }

        // 3. Chat Completions: choices[0].message.annotations[] / citations[] / search_results[]
        JSONArray choices = root.optJSONArray("choices");
        if (choices != null && !choices.isEmpty()) {
            JSONObject first = choices.optJSONObject(0);
            if (first != null) {
                JSONObject msg = first.optJSONObject("message");
                if (msg != null) {
                    collectAnnotations(msg.optJSONArray("annotations"), byUrl);
                    collectSources(msg.optJSONArray("citations"), byUrl);
                    collectSources(msg.optJSONArray("search_results"), byUrl);
                }
            }
        }

        // 4. 顶层联网引用：Perplexity/中转 citations、智谱 web_search/search_result、混元 search_info、千帆 search_results/references
        collectSources(root.optJSONArray("citations"), byUrl);
        collectSources(root.optJSONArray("web_search"), byUrl);
        collectSources(root.optJSONArray("search_result"), byUrl);
        collectSources(root.optJSONArray("search_results"), byUrl);
        collectSources(root.optJSONArray("references"), byUrl);
        collectSearchInfo(root.opt("search_info"), byUrl);

        // 5. Gemini groundingMetadata.groundingChunks[].web
        JSONObject grounding = root.optJSONObject("groundingMetadata");
        if (grounding == null) {
            JSONArray candidates = root.optJSONArray("candidates");
            if (candidates != null && !candidates.isEmpty() && candidates.optJSONObject(0) != null) {
                grounding = candidates.optJSONObject(0).optJSONObject("groundingMetadata");
            }
        }
        if (grounding != null) {
            JSONArray chunks = grounding.optJSONArray("groundingChunks");
            if (chunks != null) {
                for (int i = 0; i < chunks.length(); i++) {
                    JSONObject c = chunks.optJSONObject(i);
                    JSONObject web = c != null ? c.optJSONObject("web") : null;
                    if (web != null) {
                        addCitation(byUrl, web.optString("title", ""), web.optString("uri", web.optString("url", "")), "", "", "");
                    }
                }
            }
        }
        return new ArrayList<>(byUrl.values());
    }

    private static boolean hasWebSearchCallItem(JSONObject root) {
        if (root == null) return false;
        JSONArray output = root.optJSONArray("output");
        if (output != null) {
            for (int i = 0; i < output.length(); i++) {
                JSONObject item = output.optJSONObject(i);
                if (item == null) continue;
                String t = item.optString("type", "").toLowerCase(Locale.ROOT);
                if (t.contains("web_search")) return true;
            }
        }
        JSONObject outputObj = root.optJSONObject("output");
        if (outputObj != null && outputObj.has("search_info") && !outputObj.isNull("search_info")) {
            return true;
        }
        JSONObject usage = root.optJSONObject("usage");
        if (usage != null) {
            JSONObject plugins = usage.optJSONObject("plugins");
            JSONObject searchPlugin = plugins != null ? plugins.optJSONObject("search") : null;
            if (searchPlugin != null && searchPlugin.optInt("count", 0) > 0) return true;
            JSONObject xTools = usage.optJSONObject("x_tools");
            JSONObject wsTool = xTools != null ? xTools.optJSONObject("web_search") : null;
            if (wsTool != null && wsTool.optInt("count", 0) > 0) return true;
        }
        if (hasNonEmptyArray(root, "web_search") || hasNonEmptyArray(root, "search_result")
                || hasNonEmptyArray(root, "search_results") || hasNonEmptyArray(root, "references")) {
            return true;
        }
        Object searchInfo = root.opt("search_info");
        if (searchInfo instanceof JSONArray arr && !arr.isEmpty()) return true;
        if (searchInfo instanceof JSONObject obj && (hasNonEmptyArray(obj, "search_results") || hasNonEmptyArray(obj, "results"))) {
            return true;
        }
        return false;
    }

    private static boolean hasNonEmptyArray(JSONObject obj, String key) {
        JSONArray arr = obj.optJSONArray(key);
        return arr != null && !arr.isEmpty();
    }

    private static void collectSearchInfo(Object searchInfoObj, Map<String, WebCitation> byUrl) {
        if (searchInfoObj instanceof JSONArray arr) {
            collectSources(arr, byUrl);
        } else if (searchInfoObj instanceof JSONObject obj) {
            collectSources(obj.optJSONArray("search_results"), byUrl);
            collectSources(obj.optJSONArray("results"), byUrl);
        }
    }

    private static void collectAnnotations(JSONArray anns, Map<String, WebCitation> byUrl) {
        if (anns == null) return;
        for (int i = 0; i < anns.length(); i++) {
            JSONObject a = anns.optJSONObject(i);
            if (a == null) continue;
            JSONObject nested = a.optJSONObject("url_citation");
            JSONObject src = nested != null ? nested : a;
            String url = firstNonBlank(src.optString("url", ""), src.optString("link", ""));
            String title = firstNonBlank(src.optString("title", ""), src.optString("name", ""));
            String snippet = firstNonBlank(
                    src.optString("snippet", ""),
                    firstNonBlank(
                            src.optString("summary", ""),
                            firstNonBlank(src.optString("content", ""), src.optString("text", ""))
                    )
            );
            String date = cleanCitationDate(firstNonBlank(
                    src.optString("publish_date", ""),
                    firstNonBlank(
                            src.optString("publish_time", ""),
                            firstNonBlank(src.optString("published_date", ""), src.optString("date", ""))
                    )
            ));
            String sourceName = firstNonBlank(
                    src.optString("site_name", ""),
                    firstNonBlank(src.optString("media", ""), src.optString("source", ""))
            );
            addCitation(byUrl, title, url, snippet, date, sourceName);
        }
    }

    private static void collectSources(JSONArray arr, Map<String, WebCitation> byUrl) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            Object el = arr.opt(i);
            if (el instanceof String s) {
                addCitation(byUrl, "", s, "", "", "");
            } else if (el instanceof JSONObject obj) {
                String url = firstNonBlank(
                        obj.optString("url", ""),
                        firstNonBlank(obj.optString("link", ""), obj.optString("uri", ""))
                );
                String title = firstNonBlank(obj.optString("title", ""), obj.optString("name", ""));
                String snippet = firstNonBlank(
                        obj.optString("snippet", ""),
                        firstNonBlank(
                                obj.optString("content", ""),
                                firstNonBlank(obj.optString("summary", ""), obj.optString("text", ""))
                        )
                );
                String date = cleanCitationDate(firstNonBlank(
                        obj.optString("publish_date", ""),
                        firstNonBlank(
                                obj.optString("publish_time", ""),
                                firstNonBlank(
                                        obj.optString("published_date", ""),
                                        firstNonBlank(obj.optString("date", ""), obj.optString("datePublished", ""))
                                )
                        )
                ));
                String sourceName = firstNonBlank(
                        obj.optString("site_name", ""),
                        firstNonBlank(
                                obj.optString("media", ""),
                                firstNonBlank(obj.optString("source", ""), obj.optString("website", ""))
                        )
                );
                addCitation(byUrl, title, url, snippet, date, sourceName);
            }
        }
    }

    private static void addCitation(
            Map<String, WebCitation> byUrl,
            String title,
            String rawUrl,
            String snippet,
            String publishedDate,
            String sourceName
    ) {
        String url = normalizeCitationUrl(rawUrl);
        if (url == null) return;
        WebCitation incoming = new WebCitation(
                title != null ? title.trim() : "",
                url,
                snippet != null ? truncate(snippet.replaceAll("\\s+", " ").trim(), 280) : "",
                publishedDate != null ? publishedDate.trim() : "",
                sourceName != null ? sourceName.trim() : ""
        );
        mergeCitation(byUrl, incoming);
    }

    private static void mergeCitation(Map<String, WebCitation> byUrl, WebCitation incoming) {
        if (incoming == null || incoming.url() == null || incoming.url().isBlank()) return;
        String inTitle = incoming.title() != null ? incoming.title() : "";
        String inSnippet = incoming.snippet() != null ? incoming.snippet() : "";
        String inDate = incoming.publishedDate() != null ? incoming.publishedDate() : "";
        String inSource = incoming.sourceName() != null ? incoming.sourceName() : "";
        WebCitation existing = byUrl.get(incoming.url());
        if (existing == null) {
            byUrl.put(incoming.url(), new WebCitation(inTitle, incoming.url(), inSnippet, inDate, inSource));
            return;
        }
        String exTitle = existing.title() != null ? existing.title() : "";
        String exSnippet = existing.snippet() != null ? existing.snippet() : "";
        String exDate = existing.publishedDate() != null ? existing.publishedDate() : "";
        String exSource = existing.sourceName() != null ? existing.sourceName() : "";
        // 首次非空字段优先，后续同 URL 仅补齐缺失的标题/摘要/日期/站点名
        byUrl.put(incoming.url(), new WebCitation(
                !exTitle.isBlank() ? exTitle : inTitle,
                existing.url(),
                !exSnippet.isBlank() ? exSnippet : inSnippet,
                !exDate.isBlank() ? exDate : inDate,
                !exSource.isBlank() ? exSource : inSource
        ));
    }

    private static String normalizeCitationUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        return parseValidHttpUri(rawUrl.trim());
    }

    private static String parseValidHttpUri(String candidate) {
        if (candidate == null || candidate.isBlank()) return null;
        try {
            URI uri = URI.create(candidate);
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

    private static String cleanCitationDate(String rawDate) {
        if (rawDate == null || rawDate.isBlank()) return "";
        String t = rawDate.trim();
        if (t.matches("\\d{4}-\\d{2}-\\d{2}(?:[T ].*)?")) {
            try {
                return LocalDate.parse(t.substring(0, 10)).toString();
            } catch (Exception ignore) {
                return "";
            }
        }
        if (t.matches("\\d{10}")) {
            try {
                long epochSec = Long.parseLong(t);
                if (epochSec >= 946684800L) {
                    return Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()).toLocalDate().toString();
                }
            } catch (Exception ignore) {
                return "";
            }
        }
        return "";
    }

    /**
     * 统一解析 Chat Completions、OpenAI Responses API 与阿里云百炼 DashScope 原生接口响应正文，
     * 并自动清洗国产推理模型可能混入的 &lt;think&gt;...&lt;/think&gt; 思考过程标签。
     */
    public static String extractResponseText(JSONObject root, boolean preferResponses) {
        if (root == null) return "";
        if (preferResponses) {
            String fromResp = extractFromResponsesPayload(root);
            if (!fromResp.isBlank()) return stripThinkingBlocks(fromResp);
            String fromChat = extractFromChatChoices(root);
            if (!fromChat.isBlank()) return stripThinkingBlocks(fromChat);
            String fromDash = extractFromDashScopeNative(root);
            if (!fromDash.isBlank()) return stripThinkingBlocks(fromDash);
        } else {
            String fromChat = extractFromChatChoices(root);
            if (!fromChat.isBlank()) return stripThinkingBlocks(fromChat);
            String fromDash = extractFromDashScopeNative(root);
            if (!fromDash.isBlank()) return stripThinkingBlocks(fromDash);
            String fromResp = extractFromResponsesPayload(root);
            if (!fromResp.isBlank()) return stripThinkingBlocks(fromResp);
        }
        return "";
    }

    private static String extractFromDashScopeNative(JSONObject root) {
        JSONObject outputObj = root.optJSONObject("output");
        if (outputObj == null) return "";
        String fromChoices = extractFromChatChoices(outputObj);
        if (!fromChoices.isBlank()) return fromChoices;
        return outputObj.optString("text", "").trim();
    }

    /**
     * 丢弃前导思考段，保留结构化正文里的字面标签。
     */
    public static String stripThinkingBlocks(String rawText) {
        if (rawText == null || rawText.isBlank()) return "";
        String cleaned = rawText.strip();
        boolean strippedBlock = false;
        var prefix = LEADING_THINK_BLOCK.matcher(cleaned);
        while (prefix.find()) {
            strippedBlock = true;
            cleaned = cleaned.substring(prefix.end()).stripLeading();
            prefix = LEADING_THINK_BLOCK.matcher(cleaned);
        }
        if (cleaned.startsWith("{") || cleaned.startsWith("[") || cleaned.startsWith("```")) return cleaned;

        String lower = cleaned.toLowerCase(Locale.ROOT);
        if (lower.startsWith("<think>")) return "";
        if (strippedBlock) return cleaned;
        int closeIdx = lower.indexOf("</think>");
        return closeIdx >= 0 && !lower.substring(0, closeIdx).contains("<think>")
                ? cleaned.substring(closeIdx + "</think>".length()).strip() : cleaned;
    }

    private static String extractFromResponsesPayload(JSONObject root) {
        String outputText = root.optString("output_text", "");
        if (!outputText.isBlank()) {
            return outputText;
        }
        JSONArray output = root.optJSONArray("output");
        if (output == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < output.length(); i++) {
            JSONObject item = output.optJSONObject(i);
            if (item == null) continue;
            String directText = item.optString("text", "");
            if (!directText.isBlank() && !"reasoning".equalsIgnoreCase(item.optString("type"))) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(directText);
            }
            JSONArray content = item.optJSONArray("content");
            if (content != null) {
                for (int j = 0; j < content.length(); j++) {
                    JSONObject part = content.optJSONObject(j);
                    if (part == null) continue;
                    String partType = part.optString("type", "");
                    if ("output_text".equalsIgnoreCase(partType) || "text".equalsIgnoreCase(partType) || partType.isBlank()) {
                        String text = part.optString("text", "");
                        if (!text.isBlank()) {
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(text);
                        }
                    }
                }
            }
        }
        return sb.toString().trim();
    }

    private static String extractFromChatChoices(JSONObject root) {
        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.isEmpty()) return "";
        JSONObject first = choices.optJSONObject(0);
        if (first == null) return "";
        JSONObject msg = first.optJSONObject("message");
        if (msg == null) {
            return first.optString("text", "").trim();
        }
        Object contentObj = msg.opt("content");
        if (contentObj instanceof String s) {
            return s.trim();
        }
        if (contentObj instanceof JSONArray arr) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject part = arr.optJSONObject(i);
                if (part != null) {
                    String text = part.optString("text", "");
                    if (!text.isBlank()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(text);
                    }
                }
            }
            return sb.toString().trim();
        }
        return "";
    }

    /**
     * 从可能夹杂思考标签（<think>）、Markdown 代码块或前后解释文案的模型回复中稳健提取首个完整 JSON 对象。
     */
    public static JSONObject extractJsonObject(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            throw new IllegalArgumentException("AI 返回为空，无法解析 JSON");
        }
        String cleaned = stripThinkingBlocks(rawText);
        cleaned = CODE_FENCE_START.matcher(cleaned).replaceFirst("");
        cleaned = CODE_FENCE_END.matcher(cleaned).replaceFirst("").trim();

        if (cleaned.startsWith("{") && cleaned.endsWith("}")) {
            try {
                return new JSONObject(cleaned);
            } catch (Exception ignore) {
                // 继续走平衡括号扫描
            }
        }

        int start = -1;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                if (depth == 0) start = i;
                depth++;
            } else if (c == '}') {
                if (depth > 0) {
                    depth--;
                    if (depth == 0 && start >= 0) {
                        String candidate = cleaned.substring(start, i + 1);
                        try {
                            return new JSONObject(candidate);
                        } catch (Exception ignore) {
                            start = -1;
                        }
                    }
                }
            }
        }
        throw new IllegalArgumentException("未能从 AI 回复中解析出合法 JSON 对象");
    }

    /**
     * 判断目标主机是否为本机或局域网私有地址（本地兼容网关 / Ollama 自动绕过 AI_PROXY）。
     */
    public static boolean isLocalOrPrivateHost(String host) {
        if (host == null || host.isBlank()) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if ("localhost".equals(h) || "::1".equals(h) || "0.0.0.0".equals(h) || h.endsWith(".local")) {
            return true;
        }
        if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.")) {
            return true;
        }
        if (h.startsWith("172.")) {
            String[] parts = h.split("\\.");
            if (parts.length >= 2) {
                try {
                    int second = Integer.parseInt(parts[1]);
                    return second >= 16 && second <= 31;
                } catch (NumberFormatException ignore) {
                    return false;
                }
            }
        }
        return false;
    }

    private HttpClient buildHttpClient(URI targetUri, String overrideProxy, int timeoutInSeconds) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(30, Math.max(5, timeoutInSeconds))));

        if (targetUri != null && isLocalOrPrivateHost(targetUri.getHost())) {
            log.debug("检测到本地/局域网 AI 端点 ({})，自动直连绕过 AI_PROXY", targetUri.getHost());
            return builder.build();
        }

        String proxyUrl = overrideProxy != null ? overrideProxy : configService.getConfigValue("AI_PROXY");
        if (proxyUrl == null || proxyUrl.isBlank()) {
            proxyUrl = System.getenv("AI_PROXY");
        }
        if (proxyUrl != null && !proxyUrl.isBlank()) {
            try {
                String normalized = proxyUrl.trim();
                if (!normalized.contains("://")) {
                    normalized = "http://" + normalized;
                }
                URI proxyUri = URI.create(normalized);
                if (proxyUri.getHost() != null && proxyUri.getPort() > 0) {
                    builder.proxy(ProxySelector.of(new InetSocketAddress(proxyUri.getHost(), proxyUri.getPort())));
                    log.debug("AI 请求使用显式代理: {}:{}", proxyUri.getHost(), proxyUri.getPort());
                }
            } catch (Exception e) {
                log.warn("解析 AI_PROXY 失败（将回退默认网络出口）: {} -> {}", proxyUrl, e.getMessage());
            }
        }
        return builder.build();
    }

    public record GatewayConfig(String baseUrl, String apiKey, String model) {
        @Override
        public String toString() { return "GatewayConfig[baseUrl=" + baseUrl + ", model=" + model + "]"; }
    }

    public GatewayConfig resolveGateway(String overrideBaseUrl, String overrideApiKey, String overrideModel) {
        return resolveGateway(configService.getAiGatewaySettings(), overrideBaseUrl, overrideApiKey, overrideModel);
    }

    public static GatewayConfig resolveGateway(Map<String, String> saved, String overrideBaseUrl,
                                               String overrideApiKey, String overrideModel) {
        String savedUrl = saved.get("BASE_URL");
        String savedKey = Objects.toString(saved.get("API_KEY"), "").trim();
        String baseUrl = normalizeBaseUrl(overrideBaseUrl != null ? overrideBaseUrl : savedUrl);
        if (baseUrl.isBlank()) throw new IllegalArgumentException("请先填写 API Base URL");
        gatewayOrigin(baseUrl);
        boolean sameOrigin = sameGatewayOrigin(baseUrl, savedUrl);
        String apiKey = Objects.toString(overrideApiKey, "").trim();
        if (apiKey.isEmpty()) apiKey = sameOrigin ? savedKey : "";
        if (apiKey.isEmpty()) throw new IllegalArgumentException("请填写当前网关的 API Key");
        String model = firstNonBlank(overrideModel, sameOrigin ? saved.get("MODEL") : null);
        return new GatewayConfig(baseUrl, apiKey, model == null ? "" : model.trim());
    }

    static boolean sameGatewayOrigin(String first, String second) {
        if (first == null || second == null || first.isBlank() || second.isBlank()) return false;
        try {
            return gatewayOrigin(first).equals(gatewayOrigin(second));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String gatewayOrigin(String baseUrl) {
        try {
            URI uri = URI.create(baseUrl.trim());
            String scheme = Objects.toString(uri.getScheme(), "").toLowerCase(Locale.ROOT);
            if (("http".equals(scheme) || "https".equals(scheme)) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null) {
                int port = uri.getPort() >= 0 ? uri.getPort() : "https".equals(scheme) ? 443 : 80;
                return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + ":" + port;
            }
        } catch (IllegalArgumentException ignored) {
            // 无效地址由调用方显示统一提示。
        }
        throw new IllegalArgumentException("API Base URL 必须是有效的 HTTP 或 HTTPS 网关地址");
    }

    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) return "";
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static boolean hasApiVersionPath(String normalizedBaseUrl) {
        if (normalizedBaseUrl == null || normalizedBaseUrl.isBlank()) return false;
        String path = "";
        try {
            String p = URI.create(normalizedBaseUrl).getPath();
            path = p != null ? p : "";
        } catch (IllegalArgumentException ignore) {
            int schemeIdx = normalizedBaseUrl.indexOf("://");
            int pathStart = schemeIdx >= 0 ? normalizedBaseUrl.indexOf('/', schemeIdx + 3) : normalizedBaseUrl.indexOf('/');
            path = pathStart >= 0 ? normalizedBaseUrl.substring(pathStart) : "";
        }
        return !path.isBlank() && API_VERSION_SEGMENT_PATTERN.matcher(path).find();
    }

    public static String buildModelsEndpoint(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.endsWith("/models")) {
            return normalized;
        }
        if (normalized.endsWith("/chat/completions")) {
            return normalized.substring(0, normalized.length() - "/chat/completions".length()) + "/models";
        }
        if (normalized.endsWith("/responses")) {
            return normalized.substring(0, normalized.length() - "/responses".length()) + "/models";
        }
        if (hasApiVersionPath(normalized)) {
            return normalized + "/models";
        }
        return normalized + "/v1/models";
    }

    /**
     * 规范化推理/思考强度档位（auto/空白 返回 null，表示不显式传参沿用网关默认）。
     */
    public static String normalizeReasoningEffort(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if ("auto".equals(lower) || "default".equals(lower)) return null;
        return SUPPORTED_REASONING_EFFORTS.contains(lower) ? lower : null;
    }

    /**
     * 解析 OpenAI 标准 (/v1/models -> data[]) 与 Ollama Bridge (models[]) 模型列表响应。
     */
    public static List<Map<String, String>> parseModelsResponse(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) return List.of();
        String trimmed = rawBody.trim();
        Map<String, Map<String, String>> dedup = new LinkedHashMap<>();

        if (trimmed.startsWith("[")) {
            JSONArray arr = new JSONArray(trimmed);
            for (int i = 0; i < arr.length(); i++) {
                addModelEntry(dedup, arr.opt(i));
            }
        } else {
            JSONObject root = new JSONObject(trimmed);
            JSONArray data = root.optJSONArray("data");
            if (data != null) {
                for (int i = 0; i < data.length(); i++) {
                    addModelEntry(dedup, data.opt(i));
                }
            }
            JSONArray models = root.optJSONArray("models");
            if (models != null) {
                for (int i = 0; i < models.length(); i++) {
                    addModelEntry(dedup, models.opt(i));
                }
            }
        }

        List<Map<String, String>> list = new ArrayList<>(dedup.values());
        list.sort(Comparator.comparing(m -> m.getOrDefault("id", "").toLowerCase(Locale.ROOT)));
        return list;
    }

    private static void addModelEntry(Map<String, Map<String, String>> dedup, Object item) {
        if (item instanceof String s && !s.isBlank()) {
            String id = s.trim();
            dedup.putIfAbsent(id, Map.of("id", id, "ownedBy", ""));
        } else if (item instanceof JSONObject obj) {
            String id = firstNonBlank(obj.optString("id", null), obj.optString("name", null));
            if (id != null && !id.isBlank()) {
                String owner = obj.optString("owned_by", obj.optString("provider", "")).trim();
                dedup.putIfAbsent(id, Map.of("id", id, "ownedBy", owner));
            }
        }
    }

    public static String buildChatCompletionsEndpoint(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.endsWith("/chat/completions")) {
            return normalized;
        }
        if (normalized.endsWith("/responses")) {
            return normalized.substring(0, normalized.length() - "/responses".length()) + "/chat/completions";
        }
        if (hasApiVersionPath(normalized)) {
            return normalized + "/chat/completions";
        }
        return normalized + "/v1/chat/completions";
    }

    public static String buildResponsesEndpoint(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.endsWith("/responses")) {
            return normalized;
        }
        if (normalized.endsWith("/chat/completions")) {
            return normalized.substring(0, normalized.length() - "/chat/completions".length()) + "/responses";
        }
        if (hasApiVersionPath(normalized)) {
            return normalized + "/responses";
        }
        return normalized + "/v1/responses";
    }

    private static boolean isResponsesEndpoint(String endpoint) {
        return endpoint != null && endpoint.endsWith("/responses");
    }

    private static boolean shouldPreferResponsesEndpoint(String baseUrl, String model) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.endsWith("/responses")) return true;
        if (normalized.endsWith("/chat/completions")) return false;
        if (model == null) return false;
        String m = model.toLowerCase(Locale.ROOT);
        return m.contains("codex");
    }

    public static boolean isRestrictedParameterModel(String model) {
        if (model == null) return false;
        String m = model.toLowerCase(Locale.ROOT);
        return m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")
                || m.contains("/o1") || m.contains("/o3") || m.contains("/o4")
                || m.contains("gpt-5") || m.contains("codex") || m.contains("reasoner")
                || m.contains("deepseek-r1")
                || m.startsWith("qwq") || m.contains("/qwq") || m.contains("-qwq")
                || m.startsWith("qvq") || m.contains("/qvq") || m.contains("-qvq")
                || m.contains("glm-z1")
                || m.contains("hunyuan-t1")
                || m.contains("thinking");
    }

    public static boolean isParameterCompatibilityError(String body) {
        if (body == null) return false;
        String s = body.toLowerCase(Locale.ROOT);
        return s.contains("temperature")
                || s.contains("response_format")
                || s.contains("json_object")
                || s.contains("reasoning_effort")
                || s.contains("reasoning")
                || s.contains("effort")
                || s.contains("unsupported")
                || s.contains("unknown parameter")
                || s.contains("invalid parameter")
                || s.contains("unrecognized request argument")
                || s.contains("extra inputs are not permitted")
                || s.contains("not supported")
                || s.contains("不支持")
                || s.contains("无效参数")
                || s.contains("参数无效")
                || s.contains("参数错误")
                || s.contains("参数有误")
                || s.contains("非法参数")
                || s.contains("参数非法")
                || s.contains("未知参数")
                || s.contains("不允许的参数")
                || ZHIPU_PARAM_ERROR_CODE_PATTERN.matcher(body).find();
    }

    private static boolean shouldTryFallbackEndpoint(int status, String body) {
        if (status == 404 || status == 405 || status == 501) return true;
        if (status != 400 && status != 422) return false;
        if (body == null) return false;
        String s = body.toLowerCase(Locale.ROOT);
        return s.contains("/responses")
                || s.contains("responses api")
                || s.contains("not a chat model")
                || s.contains("chat/completions")
                || s.contains("reasoning.summary")
                || (s.contains("reasoning") && s.contains("unsupported_value"))
                || s.contains("only supported in v1/responses");
    }

    private static String shortEndpointMode(String endpoint) {
        if (endpoint == null) return "-";
        if (endpoint.endsWith("/responses")) return "/responses";
        if (endpoint.endsWith("/text-generation/generation")) return "/dashscope-native";
        return "/chat/completions";
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        return (b != null && !b.isBlank()) ? b.trim() : null;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    private static String summarizeError(String raw) {
        if (raw == null || raw.isBlank()) return "未知网络或服务异常";
        return truncate(raw.replaceAll("\\s+", " ").trim(), 220);
    }

    // ================= 合并的 AI 配置管理方法 =================

    private void lockAiWrites() {
        aiMapper.update(null, new UpdateWrapper<AiEntity>().setSql("id = id").apply("1 = 0"));
    }

    private AiEntity findLatestAiConfig() {
        var list = aiMapper.selectList(null);
        return (list == null || list.isEmpty()) ? null : list.get(list.size() - 1);
    }

    public AiEntity getAiConfig() {
        AiEntity aiEntity = findLatestAiConfig();
        if (aiEntity != null) {
            return aiEntity;
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockAiWrites,
                () -> {
                    AiEntity existing = findLatestAiConfig();
                    if (existing != null) {
                        return existing;
                    }
                    return createDefaultConfig();
                }
        );
    }

    @Transactional(readOnly = true)
    public java.util.List<AiEntity> getAllAiConfigs() {
        return aiMapper.selectList(null);
    }

    @Transactional(readOnly = true)
    public AiEntity getAiConfigById(Long id) {
        return aiMapper.selectById(id);
    }

    public AiEntity saveOrUpdateAiConfig(String introduce, String prompt) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockAiWrites,
                () -> {
                    AiEntity aiEntity = findLatestAiConfig();

                    if (aiEntity == null) {
                        aiEntity = new AiEntity();
                        aiEntity.setIntroduce(introduce != null ? introduce : "");
                        aiEntity.setPrompt(prompt != null ? prompt : "");
                        aiEntity.setCreatedAt(java.time.LocalDateTime.now());
                        aiEntity.setUpdatedAt(java.time.LocalDateTime.now());
                        aiMapper.insert(aiEntity);
                        log.info("创建新的AI配置，ID: {}", aiEntity.getId());
                    } else {
                        AiEntity patch = new AiEntity();
                        patch.setId(aiEntity.getId());
                        patch.setIntroduce(introduce);
                        patch.setPrompt(prompt);
                        patch.setUpdatedAt(LocalDateTime.now());
                        aiMapper.updateById(patch);
                        if (introduce != null) aiEntity.setIntroduce(introduce);
                        if (prompt != null) aiEntity.setPrompt(prompt);
                        aiEntity.setUpdatedAt(patch.getUpdatedAt());
                        log.info("更新AI配置，ID: {}", aiEntity.getId());
                    }

                    return aiEntity;
                }
        );
    }

    public boolean deleteAiConfig(Long id) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockAiWrites,
                () -> {
                    int result = aiMapper.deleteById(id);
                    if (result > 0) {
                        log.info("删除AI配置成功，ID: {}", id);
                        return true;
                    }
                    return false;
                }
        );
    }

    protected AiEntity createDefaultConfig() {
        AiEntity aiEntity = new AiEntity();
        aiEntity.setIntroduce("请在此填写您的技能介绍");
        aiEntity.setPrompt("请在此填写AI提示词模板");
        aiEntity.setCreatedAt(java.time.LocalDateTime.now());
        aiEntity.setUpdatedAt(java.time.LocalDateTime.now());
        aiMapper.insert(aiEntity);
        log.info("创建默认AI配置，ID: {}", aiEntity.getId());
        return aiEntity;
    }
}
