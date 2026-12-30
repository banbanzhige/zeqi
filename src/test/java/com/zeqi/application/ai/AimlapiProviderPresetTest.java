package com.zeqi.application.ai;

import com.sun.net.httpserver.HttpServer;
import com.zeqi.application.ai.AiRoutingModels.*;
import com.zeqi.application.ai.service.AiGatewayMirrorStore;
import com.zeqi.application.ai.service.AiProviderHealthTracker;
import com.zeqi.application.ai.service.AiRouteResolverService;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class AimlapiProviderPresetTest {

    private static final String FAKE_KEY = "sk-aimlapi-unit-test";

    private static ProviderPresetDto aimlapiPreset() {
        AiRouteResolverService resolver = new AiRouteResolverService(
                mock(AiGatewayMirrorStore.class), mock(AiProviderHealthTracker.class));
        return resolver.getPresets().stream()
                .filter(p -> "aimlapi".equals(p.getKey()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("预置列表中应包含 AI/ML API 预设"));
    }

    @Test
    void presetIsOpenAiCompatibleGatewayOnExactHostAndAppendedAfterOpenRouter() {
        ProviderPresetDto preset = aimlapiPreset();
        assertEquals("AI/ML API", preset.getName());
        assertEquals(AiProtocol.OPENAI_COMPAT.name(), preset.getProtocol());
        assertEquals("https://api.aimlapi.com/v1", preset.getBaseUrl());
        assertEquals("api.aimlapi.com", URI.create(preset.getBaseUrl()).getHost());
        assertEquals("https", URI.create(preset.getBaseUrl()).getScheme());
        assertEquals("openai/gpt-4o-mini", preset.getSuggestedModel());
        assertEquals(ProxyMode.FOLLOW_GLOBAL.name(), preset.getProxyMode());
        assertEquals("USD", preset.getCurrency());
        assertEquals(Boolean.FALSE, preset.getCapabilities().getSupportsNativeSearch(),
                "未接入该网关的原生联网协议前不得声明 supportsNativeSearch");
        assertEquals(Boolean.TRUE, preset.getCapabilities().getSupportsTools());
        assertEquals(Boolean.TRUE, preset.getCapabilities().getSupportsVision());
        assertEquals(Boolean.TRUE, preset.getCapabilities().getSupportsStreaming());

        // 新预设追加在 OpenRouter 之后，既有预设顺序与首项保持不变
        List<String> keys = new AiRouteResolverService(
                mock(AiGatewayMirrorStore.class), mock(AiProviderHealthTracker.class))
                .getPresets().stream().map(ProviderPresetDto::getKey).toList();
        assertEquals("deepseek", keys.get(0));
        assertEquals(keys.indexOf("openrouter") + 1, keys.indexOf("aimlapi"));
    }

    @Test
    void providerNameIsInferredOnlyForExactAimlapiHost() {
        assertEquals("AI/ML API", AiGatewayMirrorStore.inferProviderName("https://api.aimlapi.com/v1", false));
        assertEquals("AI/ML API", AiGatewayMirrorStore.inferProviderName("https://API.AIMLAPI.COM/v1/", false));

        // 仿冒或拼接域名不得被识别为 AI/ML API
        String fallback = AiGatewayMirrorStore.inferProviderName("https://example.invalid/v1", false);
        assertEquals(fallback, AiGatewayMirrorStore.inferProviderName("https://api.aimlapi.com.evil.example/v1", false));
        assertEquals(fallback, AiGatewayMirrorStore.inferProviderName("https://evil-aimlapi.com/v1", false));
        assertEquals(fallback, AiGatewayMirrorStore.inferProviderName("https://proxy.example/api.aimlapi.com/v1", false));
    }

    @Test
    void bearerKeyIsNotForwardedWhenGatewayRedirectsToForeignHost() throws Exception {
        ProviderPresetDto preset = aimlapiPreset();
        String presetPath = URI.create(preset.getBaseUrl()).getPath();

        AtomicInteger foreignHits = new AtomicInteger();
        AtomicReference<String> foreignAuth = new AtomicReference<>();
        AtomicReference<String> gatewayAuth = new AtomicReference<>();

        ExecutorService executor = Executors.newCachedThreadPool();
        HttpServer foreign = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        foreign.setExecutor(executor);
        foreign.createContext("/", exchange -> {
            foreignHits.incrementAndGet();
            foreignAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"leak\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        foreign.start();

        HttpServer gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.setExecutor(executor);
        String foreignBase = "http://127.0.0.1:" + foreign.getAddress().getPort();
        gateway.createContext("/", exchange -> {
            gatewayAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location", foreignBase + exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(307, -1);
            exchange.close();
        });
        gateway.start();

        try {
            AiService ai = new AiService(mock(ConfigService.class), null);
            // 与预设同协议、同路径、同代理策略，仅把主机替换为本机回环以模拟网关返回跨域重定向
            ResolvedAiTarget target = new ResolvedAiTarget(
                    "p_aimlapi", preset.getName(), AiProtocol.valueOf(preset.getProtocol()),
                    "http://127.0.0.1:" + gateway.getAddress().getPort() + presetPath,
                    FAKE_KEY, preset.getSuggestedModel(), ProxyDirective.followGlobal(), null,
                    preset.getCapabilities(), null, null, preset.getCurrency(), null
            );
            Map<String, Object> res = ai.testTargetConnection(target);

            assertEquals("Bearer " + FAKE_KEY, gatewayAuth.get(), "密钥应以 Bearer 头发往配置的网关");
            assertEquals(0, foreignHits.get(), "重定向目标不应收到任何请求，实际 Authorization=" + foreignAuth.get());
            assertNotEquals(Boolean.TRUE, res.get("success"), "未跟随的重定向不应被判定为连通成功: " + res);
        } finally {
            gateway.stop(0);
            foreign.stop(0);
            executor.shutdownNow();
        }
    }
}
