package com.zeqi.application.presence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.presence.PresenceModels.HeartbeatTransportResult;
import com.zeqi.application.presence.PresenceModels.PresencePayload;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 纯 JDK 21 HttpClient 传输层：
 * 仅允许 HTTPS（测试回环白名单除外）、禁止重定向、固定最小请求头、严格响应字节上限与硬超时。
 */
@Slf4j
public class PresenceTransport {

    public static final String USER_AGENT = "ZeQi-Presence/1";
    public static final int MAX_RESPONSE_BYTES = 1024;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient httpClient;
    private final int requestTimeoutMillis;
    private final int leaveTimeoutMillis;
    private final boolean allowLoopbackHttpForTest;

    public PresenceTransport(int connectTimeoutMillis, int requestTimeoutMillis, int leaveTimeoutMillis) {
        this(connectTimeoutMillis, requestTimeoutMillis, leaveTimeoutMillis, false);
    }

    PresenceTransport(
            int connectTimeoutMillis,
            int requestTimeoutMillis,
            int leaveTimeoutMillis,
            boolean allowLoopbackHttpForTest
    ) {
        int safeConnect = Math.max(200, Math.min(connectTimeoutMillis, 10_000));
        this.requestTimeoutMillis = Math.max(200, Math.min(requestTimeoutMillis, 10_000));
        this.leaveTimeoutMillis = Math.max(100, Math.min(leaveTimeoutMillis, 3_000));
        this.allowLoopbackHttpForTest = allowLoopbackHttpForTest;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(safeConnect))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public boolean isAllowedEndpoint(String endpoint) {
        return parseValidBaseUri(endpoint) != null;
    }

    public String extractHost(String endpoint) {
        URI uri = parseValidBaseUri(endpoint);
        return uri != null && uri.getHost() != null ? uri.getHost() : "";
    }

    public HeartbeatTransportResult sendHeartbeat(String baseEndpoint, PresencePayload payload) {
        URI base = parseValidBaseUri(baseEndpoint);
        if (base == null || payload == null) {
            return HeartbeatTransportResult.failure(0);
        }
        String wireJson = payload.toWireJson();
        if (wireJson.getBytes(StandardCharsets.UTF_8).length > 128) {
            return HeartbeatTransportResult.failure(0);
        }
        try {
            URI target = URI.create(stripTrailingSlashes(base.toString()) + "/v1/heartbeat");
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofMillis(requestTimeoutMillis))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", USER_AGENT)
                    .POST(HttpRequest.BodyPublishers.ofString(wireJson, StandardCharsets.UTF_8))
                    .build();

            CompletableFuture<HttpResponse<byte[]>> future = httpClient.sendAsync(
                    request,
                    info -> new BoundedByteArraySubscriber(MAX_RESPONSE_BYTES)
            );
            HttpResponse<byte[]> response;
            try {
                response = future.get(requestTimeoutMillis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                log.debug("在线状态心跳读取超时({}ms)，已主动取消", requestTimeoutMillis);
                return HeartbeatTransportResult.failure(0);
            }
            int status = response.statusCode();
            if (status != 200) {
                return HeartbeatTransportResult.failure(status);
            }
            byte[] bytes = response.body();
            if (bytes == null) {
                return HeartbeatTransportResult.failure(status);
            }
            JsonNode root = MAPPER.readTree(bytes);
            if (root == null || !root.isObject() || !root.has("online") || !root.get("online").canConvertToInt()) {
                return HeartbeatTransportResult.failure(status);
            }
            int online = Math.max(0, root.get("online").asInt());
            int windowMinutes = root.has("windowMinutes") && root.get("windowMinutes").canConvertToInt()
                    ? Math.max(1, root.get("windowMinutes").asInt())
                    : 22;
            return HeartbeatTransportResult.success(online, windowMinutes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return HeartbeatTransportResult.failure(0);
        } catch (Exception e) {
            log.debug("在线状态心跳请求静默降级: {}", e.getClass().getSimpleName());
            return HeartbeatTransportResult.failure(0);
        }
    }

    public boolean sendLeave(String baseEndpoint, String sid) {
        URI base = parseValidBaseUri(baseEndpoint);
        if (base == null || sid == null || sid.isBlank()) {
            return false;
        }
        String body = "{\"sid\":\"" + sid.replace("\"", "").replace("\\", "") + "\"}";
        try {
            URI target = URI.create(stripTrailingSlashes(base.toString()) + "/v1/leave");
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofMillis(leaveTimeoutMillis))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", USER_AGENT)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            CompletableFuture<HttpResponse<Void>> future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            HttpResponse<Void> response;
            try {
                response = future.get(leaveTimeoutMillis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                return false;
            }
            int code = response.statusCode();
            return code >= 200 && code < 300;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.debug("在线状态离场请求静默忽略: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    private URI parseValidBaseUri(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(stripTrailingSlashes(raw.trim()));
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank() || uri.getUserInfo() != null) {
                return null;
            }
            if ("https".equalsIgnoreCase(scheme)) {
                return uri;
            }
            if (allowLoopbackHttpForTest && "http".equalsIgnoreCase(scheme)
                    && ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
                return uri;
            }
            return null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String stripTrailingSlashes(String value) {
        String s = value;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /**
     * 带硬字节上限的响应体订阅器：超限时立即取消订阅并返回 null，同时配合外层 sendAsync().get(timeout)
     * 让超时机制完整覆盖响应头与响应正文读取全过程。
     */
    private static final class BoundedByteArraySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private int total;
        private boolean overflowed;

        private BoundedByteArraySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (overflowed || result.isDone()) {
                return;
            }
            for (ByteBuffer bb : items) {
                int len = bb.remaining();
                if (len <= 0) continue;
                total += len;
                if (total > maxBytes) {
                    overflowed = true;
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    result.complete(null);
                    return;
                }
                byte[] chunk = new byte[len];
                bb.get(chunk);
                buffer.write(chunk, 0, len);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!result.isDone()) {
                result.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!result.isDone()) {
                result.complete(overflowed ? null : buffer.toByteArray());
            }
        }
    }
}
