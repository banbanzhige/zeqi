package com.zeqi.application.scoring;

import com.zeqi.application.scoring.service.WebSearchService;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.AiService.NativeWebSearchDialect;
import com.zeqi.application.service.ConfigService;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class DomesticNativeWebSearchTest {

    @Test
    void resolveNativeWebSearchPlanRoutesDomesticGatewaysAndSafeRelayFallbacks() {
        assertEquals(
                List.of(NativeWebSearchDialect.DASHSCOPE_NATIVE, NativeWebSearchDialect.OPENAI_RESPONSES),
                AiService.resolveNativeWebSearchPlan("https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.DASHSCOPE_NATIVE, NativeWebSearchDialect.OPENAI_RESPONSES),
                AiService.resolveNativeWebSearchPlan("https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "qwen-max")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.OPENAI_RESPONSES, NativeWebSearchDialect.DASHSCOPE_NATIVE),
                AiService.resolveNativeWebSearchPlan("https://ws123.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", "qwen3-max")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.ZHIPU_CHAT),
                AiService.resolveNativeWebSearchPlan("https://open.bigmodel.cn/api/paas/v4", "glm-4-plus")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.ZHIPU_CHAT),
                AiService.resolveNativeWebSearchPlan("https://api.z.ai/api/paas/v4", "glm-4.5")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.HUNYUAN_CHAT),
                AiService.resolveNativeWebSearchPlan("https://api.hunyuan.cloud.tencent.com/v1", "hunyuan-turbos-latest")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.QIANFAN_CHAT),
                AiService.resolveNativeWebSearchPlan("https://qianfan.baidubce.com/v2", "ernie-4.0-8k")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.OPENAI_RESPONSES),
                AiService.resolveNativeWebSearchPlan("https://ark.cn-beijing.volces.com/api/v3", "doubao-seed-1-6")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.OPENROUTER_CHAT, NativeWebSearchDialect.OPENAI_RESPONSES),
                AiService.resolveNativeWebSearchPlan("https://openrouter.ai/api/v1", "openai/gpt-5")
        );

        // 自定义中转站：仅对明确返回结构化出处的 Chat 协议补充回退；
        // 百炼标准 Chat Completions 不返回结构化出处，故中转站 qwen 不做盲目回退；Kimi 不再走旧版 $web_search
        assertEquals(
                List.of(NativeWebSearchDialect.OPENAI_RESPONSES),
                AiService.resolveNativeWebSearchPlan("https://relay.example.com/v1", "alibaba/qwen-max")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.OPENAI_RESPONSES),
                AiService.resolveNativeWebSearchPlan("https://api.moonshot.cn/v1", "kimi-k3.1-pro")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.OPENAI_RESPONSES, NativeWebSearchDialect.ZHIPU_CHAT),
                AiService.resolveNativeWebSearchPlan("https://relay.example.com/v1", "zhipu/glm-4-plus")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.OPENAI_RESPONSES, NativeWebSearchDialect.HUNYUAN_CHAT),
                AiService.resolveNativeWebSearchPlan("https://relay.example.com/v1", "hunyuan-turbos-latest")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.OPENAI_RESPONSES, NativeWebSearchDialect.QIANFAN_CHAT),
                AiService.resolveNativeWebSearchPlan("https://relay.example.com/v1", "ernie-4.5-turbo")
        );
        assertEquals(
                List.of(NativeWebSearchDialect.OPENAI_RESPONSES),
                AiService.resolveNativeWebSearchPlan("https://api.deepseek.com/v1", "deepseek-chat")
        );
    }

    @Test
    void dashScopeNativeUsesSameOriginHandlesQwen3ThinkingAndExtractsSearchInfo() {
        AiService ai = new AiService(mock(ConfigService.class), null);
        List<String> endpoints = new ArrayList<>();
        List<JSONObject> payloads = new ArrayList<>();

        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            endpoints.add(endpoint);
            payloads.add(new JSONObject(payload.toString()));
            assertEquals("sk-dash-test", apiKey);
            if (payloads.size() == 1) {
                return new AiService.RawJsonResponse(400, """
                        {"code":"InvalidParameter","message":"parameter forced_search is not supported"}
                        """);
            }
            return new AiService.RawJsonResponse(200, """
                    {
                      "request_id": "dash-req-1",
                      "output": {
                        "choices": [
                          {
                            "finish_reason": "stop",
                            "message": {
                              "role": "assistant",
                              "content": "{\\"businessSummary\\":\\"星海科技专注工业软件\\"}"
                            }
                          }
                        ],
                        "search_info": {
                          "search_results": [
                            {
                              "index": 1,
                              "title": "星海科技完成B轮融资",
                              "url": "https://36kr.com/p/10086",
                              "site_name": "36氪"
                            },
                            {
                              "index": 2,
                              "title": "非法协议应过滤",
                              "url": "javascript:alert(1)",
                              "site_name": "bad"
                            }
                          ]
                        }
                      },
                      "usage": { "input_tokens": 120, "output_tokens": 60, "total_tokens": 180 }
                    }
                    """);
        });

        AiService.AiChatResult result = ai.sendWebSearchCompletionWithConfig(
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "sk-dash-test",
                "qwen3-max",
                null,
                "medium",
                "system prompt",
                "search company",
                30
        );

        assertTrue(result.webSearchApplied());
        assertEquals(2, endpoints.size());
        assertEquals("https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation", endpoints.get(0));
        assertEquals("https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation", endpoints.get(1));

        JSONObject firstParams = payloads.get(0).getJSONObject("parameters");
        assertTrue(firstParams.getBoolean("enable_search"));
        assertTrue(firstParams.getJSONObject("search_options").getBoolean("enable_source"));
        assertTrue(firstParams.getJSONObject("search_options").getBoolean("forced_search"));
        assertFalse(firstParams.getBoolean("enable_thinking"));

        JSONObject retryParams = payloads.get(1).getJSONObject("parameters");
        assertTrue(retryParams.getJSONObject("search_options").getBoolean("enable_source"));
        assertFalse(retryParams.getJSONObject("search_options").has("forced_search"));
        assertFalse(retryParams.getBoolean("enable_thinking"));

        assertEquals("{\"businessSummary\":\"星海科技专注工业软件\"}", result.content());
        assertEquals(1, result.citations().size());
        assertEquals("https://36kr.com/p/10086", result.citations().get(0).url());
        assertEquals("星海科技完成B轮融资", result.citations().get(0).title());
        assertEquals("36氪", result.citations().get(0).sourceName());
    }

    @Test
    void dashScopeFallsBackToResponsesWhenNativeReturnsZeroCitations() {
        AiService ai = new AiService(mock(ConfigService.class), null);
        List<String> endpoints = new ArrayList<>();

        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            endpoints.add(endpoint);
            if (endpoint.endsWith("/text-generation/generation")) {
                return new AiService.RawJsonResponse(200, """
                        {
                          "output": {
                            "choices": [{"message": {"role": "assistant", "content": "无引用正文"}}],
                            "search_info": {"search_results": []}
                          }
                        }
                        """);
            }
            return new AiService.RawJsonResponse(200, """
                    {
                      "id": "resp-dash-2",
                      "model": "qwen-plus",
                      "output": [
                        { "type": "web_search_call", "status": "completed" },
                        {
                          "type": "message",
                          "content": [
                            {
                              "type": "output_text",
                              "text": "{\\"businessSummary\\":\\"来自 Responses 联网\\"}",
                              "annotations": [
                                { "type": "url_citation", "url": "https://www.zhihu.com/question/9988", "title": "知乎评价" }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                    """);
        });

        AiService.AiChatResult result = ai.sendWebSearchCompletionWithConfig(
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "sk-dash-test",
                "qwen-plus",
                null,
                null,
                "sys",
                "usr",
                30
        );

        assertTrue(result.webSearchApplied());
        assertEquals(2, endpoints.size());
        assertTrue(endpoints.get(0).endsWith("/text-generation/generation"));
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/responses", endpoints.get(1));
        assertEquals(1, result.citations().size());
        assertEquals("https://www.zhihu.com/question/9988", result.citations().get(0).url());
    }

    @Test
    void zhipuHunyuanAndQianfanNativeSearchProtocolsAndCitationsWork() {
        AiService ai = new AiService(mock(ConfigService.class), null);

        // 1. 智谱 BigModel（含 search_engine 400 降级重试 + web_search[].link 解析）
        AtomicInteger zhipuCalls = new AtomicInteger();
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            assertEquals("https://open.bigmodel.cn/api/paas/v4/chat/completions", endpoint);
            int call = zhipuCalls.incrementAndGet();
            JSONObject wsCfg = payload.getJSONArray("tools").getJSONObject(0).getJSONObject("web_search");
            assertTrue(wsCfg.getBoolean("enable"));
            assertTrue(wsCfg.getBoolean("search_result"));
            if (call == 1) {
                assertEquals("search_std", wsCfg.getString("search_engine"));
                return new AiService.RawJsonResponse(400, "{\"error\":{\"message\":\"invalid parameter search_engine\"}}");
            }
            assertFalse(wsCfg.has("search_engine"));
            return new AiService.RawJsonResponse(200, """
                    {
                      "id": "zhipu-1",
                      "model": "glm-4-plus",
                      "choices": [{"message": {"role": "assistant", "content": "{\\"businessSummary\\":\\"智谱检索结论\\"}"}}],
                      "web_search": [
                        {
                          "title": "智谱查证来源",
                          "link": "https://www.qcc.com/firm/demo123",
                          "content": "工商公开注册信息摘要",
                          "media": "企查查",
                          "publish_date": "2026-08-15"
                        }
                      ]
                    }
                    """);
        });
        AiService.AiChatResult zhipuRes = ai.sendWebSearchCompletionWithConfig(
                "https://open.bigmodel.cn/api/paas/v4", "sk-zhipu", "glm-4-plus", null, null, "sys", "usr", 30);
        assertTrue(zhipuRes.webSearchApplied());
        assertEquals(2, zhipuCalls.get());
        assertEquals(1, zhipuRes.citations().size());
        assertEquals("https://www.qcc.com/firm/demo123", zhipuRes.citations().get(0).url());
        assertEquals("2026-08-15", zhipuRes.citations().get(0).publishedDate());
        assertEquals("企查查", zhipuRes.citations().get(0).sourceName());

        // 2. 腾讯混元（enable_enhancement + search_info[] 数组解析）
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            assertEquals("https://api.hunyuan.cloud.tencent.com/v1/chat/completions", endpoint);
            assertTrue(payload.getBoolean("enable_enhancement"));
            assertTrue(payload.getBoolean("search_info"));
            assertTrue(payload.getBoolean("citation"));
            assertTrue(payload.getBoolean("force_search_enhancement"));
            return new AiService.RawJsonResponse(200, """
                    {
                      "id": "hy-1",
                      "model": "hunyuan-turbos-latest",
                      "choices": [{"message": {"role": "assistant", "content": "{\\"businessSummary\\":\\"混元检索结论\\"}"}}],
                      "search_info": [
                        {
                          "index": 1,
                          "title": "腾讯混元口碑来源",
                          "url": "https://www.zhihu.com/question/5566",
                          "source": "知乎",
                          "content": "加班强度正常，双休为主"
                        }
                      ]
                    }
                    """);
        });
        AiService.AiChatResult hyRes = ai.sendWebSearchCompletionWithConfig(
                "https://api.hunyuan.cloud.tencent.com/v1", "sk-hy", "hunyuan-turbos-latest", null, null, "sys", "usr", 30);
        assertTrue(hyRes.webSearchApplied());
        assertEquals(1, hyRes.citations().size());
        assertEquals("https://www.zhihu.com/question/5566", hyRes.citations().get(0).url());
        assertEquals("知乎", hyRes.citations().get(0).sourceName());

        // 3. 百度千帆 v2（web_search 对象 + search_results/references 合并去重）
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            assertEquals("https://qianfan.baidubce.com/v2/chat/completions", endpoint);
            JSONObject ws = payload.getJSONObject("web_search");
            assertTrue(ws.getBoolean("enable"));
            assertTrue(ws.getBoolean("enable_citation"));
            assertTrue(ws.getBoolean("enable_trace"));
            return new AiService.RawJsonResponse(200, """
                    {
                      "id": "qf-1",
                      "model": "ernie-4.0-8k",
                      "choices": [{"message": {"role": "assistant", "content": "{\\"businessSummary\\":\\"千帆检索结论\\"}"}}],
                      "search_results": [
                        {
                          "id": 1,
                          "title": "千帆工商信息",
                          "url": "https://aiqicha.baidu.com/company_detail_123",
                          "content": "注册资本 5000 万",
                          "date": "2026-09-01",
                          "website": "爱企查"
                        }
                      ],
                      "references": [
                        {
                          "id": 1,
                          "title": "重复链接应去重",
                          "url": "https://aiqicha.baidu.com/company_detail_123",
                          "content": "重复内容"
                        }
                      ]
                    }
                    """);
        });
        AiService.AiChatResult qfRes = ai.sendWebSearchCompletionWithConfig(
                "https://qianfan.baidubce.com/v2", "sk-qf", "ernie-4.0-8k", null, null, "sys", "usr", 30);
        assertTrue(qfRes.webSearchApplied());
        assertEquals(1, qfRes.citations().size());
        assertEquals("https://aiqicha.baidu.com/company_detail_123", qfRes.citations().get(0).url());
        assertEquals("千帆工商信息", qfRes.citations().get(0).title());
        assertEquals("2026-09-01", qfRes.citations().get(0).publishedDate());
        assertEquals("爱企查", qfRes.citations().get(0).sourceName());
    }

    @Test
    void volcengineArkCitationsPreserveSummaryPublishTimeAndPairedParenthesesUrls() {
        JSONObject arkResp = new JSONObject("""
                {
                  "id": "ark-1",
                  "model": "doubao-seed-1-6",
                  "output": [
                    { "type": "web_search_call", "status": "completed" },
                    {
                      "type": "message",
                      "content": [
                        {
                          "type": "output_text",
                          "text": "{\\"businessSummary\\":\\"火山方舟联网\\"}",
                          "annotations": [
                            {
                              "type": "url_citation",
                              "title": "Java Wiki",
                              "url": "https://en.wikipedia.org/wiki/Java_(programming_language)",
                              "site_name": "Wikipedia",
                              "summary": "Java 是一门面向对象的编程语言，广泛应用于企业服务端开发。",
                              "publish_time": "2026-06-01 12:00:00"
                            },
                            {
                              "type": "url_citation",
                              "title": "含右括号查询参数的合法链接",
                              "url": "https://example.com/search?q=report)",
                              "summary": "报告摘录",
                              "publish_time": "2026-07-02T09:30:00Z"
                            },
                            {
                              "type": "url_citation",
                              "title": "非法未转义右方括号链接应丢弃",
                              "url": "https://example.com/path]",
                              "summary": "非法链接"
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """);

        List<AiService.WebCitation> citations = AiService.extractWebCitations(arkResp);
        assertEquals(2, citations.size());

        AiService.WebCitation wiki = citations.get(0);
        assertEquals("https://en.wikipedia.org/wiki/Java_(programming_language)", wiki.url());
        assertEquals("Java 是一门面向对象的编程语言，广泛应用于企业服务端开发。", wiki.snippet());
        assertEquals("2026-06-01", wiki.publishedDate());
        assertEquals("Wikipedia", wiki.sourceName());

        AiService.WebCitation report = citations.get(1);
        assertEquals("https://example.com/search?q=report)", report.url());
        assertEquals("2026-07-02", report.publishedDate());

        // 结构化 URL 通过校验后必须原样保留（含成对括号或合法查询尾括号），非法 URI 拒绝
        assertEquals(
                "https://en.wikipedia.org/wiki/Java_(programming_language)",
                WebSearchService.normalizeValidHttpUrl("https://en.wikipedia.org/wiki/Java_(programming_language)")
        );
        assertEquals(
                "https://example.com/a_(b_(c))",
                WebSearchService.normalizeValidHttpUrl("https://example.com/a_(b_(c))")
        );
        assertEquals(
                "https://example.com/search?q=report)",
                WebSearchService.normalizeValidHttpUrl("https://example.com/search?q=report)")
        );
        assertNull(WebSearchService.normalizeValidHttpUrl("https://example.com/path]"));
        assertNull(WebSearchService.normalizeValidHttpUrl("javascript:alert(1)"));
    }

    @Test
    void retriesAndFallbacksStrictlyRespectSharedDeadlineBudget() {
        AiService ai = new AiService(mock(ConfigService.class), null);
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        ai.setNanoClockForTesting(fakeNanos::get);

        List<String> endpoints = new ArrayList<>();
        List<Integer> timeouts = new ArrayList<>();

        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeoutSec) -> {
            endpoints.add(endpoint);
            timeouts.add(timeoutSec);
            if (endpoints.size() == 1) {
                // 首次请求消耗 8.5 秒后返回参数错误
                fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(8_500));
                return new AiService.RawJsonResponse(400, "{\"message\":\"parameter forced_search is not supported\"}");
            }
            // 同协议重试消耗 6.1 秒（总计已用 14.6 秒，剩余仅 0.4 秒）
            fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(6_100));
            return new AiService.RawJsonResponse(500, "{\"message\":\"upstream error\"}");
        });

        AiService.AiChatResult result = ai.sendWebSearchCompletionWithConfig(
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "sk-dash",
                "qwen-plus",
                null,
                null,
                "sys",
                "usr",
                15
        );

        assertFalse(result.webSearchApplied());
        // 首次拿到 15s，重试严格只拿到剩余 6s（不再给 15s 或强抬到 8s），且预算耗尽后不再发起 Responses 备用请求
        assertEquals(2, endpoints.size());
        assertEquals(List.of(15, 6), timeouts);
        assertTrue(endpoints.stream().allMatch(ep -> ep.endsWith("/text-generation/generation")));
    }

    @Test
    void interruptedRequestRestoresInterruptFlagAndStopsFallback() {
        AiService ai = new AiService(mock(ConfigService.class), null);
        AtomicInteger calls = new AtomicInteger();

        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeoutSec) -> {
            calls.incrementAndGet();
            throw new InterruptedException("worker shutdown");
        });

        try {
            AiService.AiChatResult result = ai.sendWebSearchCompletionWithConfig(
                    "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    "sk-dash",
                    "qwen-plus",
                    null,
                    null,
                    "sys",
                    "usr",
                    30
            );
            assertFalse(result.webSearchApplied());
            assertEquals(1, calls.get(), "收到 InterruptedException 后绝不能继续发起备用协议请求");
            assertTrue(Thread.currentThread().isInterrupted(), "必须恢复当前线程的中断标志");
        } finally {
            // 清理当前测试线程的中断状态，避免影响同进程后续 JUnit 测试
            Thread.interrupted();
        }
    }

    @Test
    void relayFallbackOpenRouterAndUnsupportedGatewayDegradeGracefully() {
        AiService ai = new AiService(mock(ConfigService.class), null);

        // 1. 自定义中转站 + glm 模型：Responses 返回 404 时自动回退到智谱 Chat 联网协议
        List<String> relayEndpoints = new ArrayList<>();
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            relayEndpoints.add(endpoint);
            if (endpoint.endsWith("/responses")) {
                return new AiService.RawJsonResponse(404, "{\"error\":\"not found\"}");
            }
            return new AiService.RawJsonResponse(200, """
                    {
                      "choices": [{"message": {"role": "assistant", "content": "{\\"businessSummary\\":\\"中转回退成功\\"}"}}],
                      "web_search": [{"title": "来源", "link": "https://example.com/relay-hit", "content": "命中"}]
                    }
                    """);
        });
        AiService.AiChatResult relayRes = ai.sendWebSearchCompletionWithConfig(
                "https://relay.example.com/v1", "sk-relay", "zhipu/glm-4-plus", null, null, "sys", "usr", 30);
        assertTrue(relayRes.webSearchApplied());
        assertEquals(List.of("https://relay.example.com/v1/responses", "https://relay.example.com/v1/chat/completions"), relayEndpoints);
        assertEquals(1, relayRes.citations().size());

        // 2. OpenRouter：解析 url_citation.content 摘要
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            assertEquals("https://openrouter.ai/api/v1/chat/completions", endpoint);
            assertEquals("openrouter:web_search", payload.getJSONArray("tools").getJSONObject(0).getString("type"));
            return new AiService.RawJsonResponse(200, """
                    {
                      "choices": [{
                        "message": {
                          "role": "assistant",
                          "content": "{\\"businessSummary\\":\\"OpenRouter 联网\\"}",
                          "annotations": [{
                            "type": "url_citation",
                            "url_citation": {
                              "url": "https://example.org/or-doc",
                              "title": "OR 来源",
                              "content": "这是 OpenRouter 返回的正文摘录"
                            }
                          }]
                        }
                      }]
                    }
                    """);
        });
        AiService.AiChatResult orRes = ai.sendWebSearchCompletionWithConfig(
                "https://openrouter.ai/api/v1", "sk-or", "openai/gpt-5", null, null, "sys", "usr", 30);
        assertTrue(orRes.webSearchApplied());
        assertEquals(1, orRes.citations().size());
        assertEquals("这是 OpenRouter 返回的正文摘录", orRes.citations().get(0).snippet());

        // 3. 纯对话接口（如 DeepSeek）：404 安全降级为 webSearchApplied=false，不抛异常，并保留诊断详情
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) ->
                new AiService.RawJsonResponse(404, "{\"error\":\"responses endpoint unsupported\"}"));
        AiService.AiChatResult unsupported = ai.sendWebSearchCompletionWithConfig(
                "https://api.deepseek.com/v1", "sk-ds", "deepseek-chat", null, null, "sys", "usr", 30);
        assertFalse(unsupported.webSearchApplied());
        assertTrue(unsupported.citations().isEmpty());
        assertNotNull(unsupported.webSearchFailure());
        assertEquals(404, unsupported.webSearchFailure().httpStatus());
    }

    @Test
    void zhipuChineseParamErrors1210And1214TriggerSearchEngineFallbackRetry() {
        AiService ai = new AiService(mock(ConfigService.class), null);

        // 1. 智谱 1210：「API 调用参数有误，请检查文档。」应触发去掉 search_engine 的重试
        AtomicInteger calls1210 = new AtomicInteger();
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            int n = calls1210.incrementAndGet();
            JSONObject wsCfg = payload.getJSONArray("tools").getJSONObject(0).getJSONObject("web_search");
            if (n == 1) {
                assertEquals("search_std", wsCfg.getString("search_engine"));
                return new AiService.RawJsonResponse(400, "{\"error\":{\"code\":\"1210\",\"message\":\"API 调用参数有误，请检查文档。\"}}");
            }
            assertFalse(wsCfg.has("search_engine"));
            return new AiService.RawJsonResponse(200, """
                    {
                      "choices": [{"message": {"role": "assistant", "content": "已联网回答"}}],
                      "web_search": [{"title": "来源1210", "link": "https://example.com/1210", "content": "摘要"}]
                    }
                    """);
        });
        AiService.AiChatResult res1210 = ai.sendWebSearchCompletionWithConfig(
                "https://open.bigmodel.cn/api/paas/v4", "sk-zhipu", "glm-4.5", null, null, "sys", "usr", 30);
        assertTrue(res1210.webSearchApplied());
        assertEquals(2, calls1210.get());
        assertEquals(1, res1210.citations().size());

        // 2. 智谱 1214：「search_engine 参数非法。请检查文档。」同样应触发降级重试
        AtomicInteger calls1214 = new AtomicInteger();
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            int n = calls1214.incrementAndGet();
            JSONObject wsCfg = payload.getJSONArray("tools").getJSONObject(0).getJSONObject("web_search");
            if (n == 1) {
                assertEquals("search_std", wsCfg.getString("search_engine"));
                return new AiService.RawJsonResponse(400, "{\"error\":{\"code\":\"1214\",\"message\":\"search_engine 参数非法。请检查文档。\"}}");
            }
            assertFalse(wsCfg.has("search_engine"));
            return new AiService.RawJsonResponse(200, """
                    {
                      "choices": [{"message": {"role": "assistant", "content": "已联网回答"}}],
                      "web_search": [{"title": "来源1214", "link": "https://example.com/1214", "content": "摘要"}]
                    }
                    """);
        });
        AiService.AiChatResult res1214 = ai.sendWebSearchCompletionWithConfig(
                "https://open.bigmodel.cn/api/paas/v4", "sk-zhipu", "glm-4.7", null, null, "sys", "usr", 30);
        assertTrue(res1214.webSearchApplied());
        assertEquals(2, calls1214.get());
        assertEquals(1, res1214.citations().size());
    }

    @Test
    void testSearchSurfacesActionableDiagnosticsForGlmCodingPlanBalanceAuthTimeoutAndNoCitations() {
        ConfigService configService = mock(ConfigService.class);
        AiService ai = new AiService(configService, null);
        WebSearchService ws = new WebSearchService(configService);
        ws.setAiServiceForTesting(ai);

        // 1. 智谱 Coding Plan 专属地址：明确告知与标准按量 API 隔离
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) ->
                new AiService.RawJsonResponse(400, "{\"error\":{\"code\":\"1210\",\"message\":\"API 调用参数有误，请检查文档。\"}}"));
        Map<String, Object> codingRes = ws.testSearch(WebSearchService.PROVIDER_LLM_NATIVE, null,
                new WebSearchService.NativeSearchConfig("https://open.bigmodel.cn/api/coding/paas/v4", "zhipu-coding-key", "glm-4.7", "", "auto"));
        assertEquals(false, codingRes.get("success"));
        assertEquals(400, codingRes.get("httpStatus"));
        assertEquals("1210", codingRes.get("providerErrorCode"));
        String codingMsg = String.valueOf(codingRes.get("message"));
        assertTrue(codingMsg.contains("Coding Plan"), codingMsg);
        assertTrue(codingMsg.contains("open.bigmodel.cn/api/paas/v4"), codingMsg);
        assertTrue(codingMsg.contains("1210"), codingMsg);

        // 2. 智谱免费 Flash 零余额触发 1113：提示联网搜索单独计费与余额排查
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) ->
                new AiService.RawJsonResponse(429, "{\"error\":{\"code\":\"1113\",\"message\":\"余额不足或无可用资源包，请充值。\"}}"));
        Map<String, Object> balanceRes = ws.testSearch(WebSearchService.PROVIDER_LLM_NATIVE, null,
                new WebSearchService.NativeSearchConfig("https://open.bigmodel.cn/api/paas/v4", "zhipu-std-key", "glm-4-flash", "", "auto"));
        assertEquals(false, balanceRes.get("success"));
        assertEquals(429, balanceRes.get("httpStatus"));
        assertEquals("1113", balanceRes.get("providerErrorCode"));
        String balanceMsg = String.valueOf(balanceRes.get("message"));
        assertTrue(balanceMsg.contains("余额"), balanceMsg);
        assertTrue(balanceMsg.contains("按次计费"), balanceMsg);
        assertTrue(balanceMsg.contains("1113"), balanceMsg);

        // 3. 智谱 HTTP 200 但模型未触发搜索返回空引用：给出 0 条有效网页引用说明而非笼统“不支持”
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) ->
                new AiService.RawJsonResponse(200, """
                        {"choices": [{"message": {"role": "assistant", "content": "直接回答但没联网"}}]}
                        """));
        Map<String, Object> noSearchRes = ws.testSearch(WebSearchService.PROVIDER_LLM_NATIVE, null,
                new WebSearchService.NativeSearchConfig("https://open.bigmodel.cn/api/paas/v4", "zhipu-std-key", "glm-4.5", "", "auto"));
        assertEquals(false, noSearchRes.get("success"));
        assertEquals(AiService.NativeWebSearchFailure.KIND_NO_SEARCH_TRIGGERED, noSearchRes.get("failureKind"));
        String noSearchMsg = String.valueOf(noSearchRes.get("message"));
        assertTrue(noSearchMsg.contains("0 条有效网页引用"), noSearchMsg);
        assertTrue(noSearchMsg.contains("智谱 GLM"), noSearchMsg);

        // 4. 鉴权失败（HTTP 401）且上游原文回显密钥：必须自动脱敏，严禁泄漏 API Key
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) ->
                new AiService.RawJsonResponse(401, "{\"error\":{\"code\":\"401\",\"message\":\"invalid Bearer sk-live-secret-999999 token\"}}"));
        Map<String, Object> authRes = ws.testSearch(WebSearchService.PROVIDER_LLM_NATIVE, null,
                new WebSearchService.NativeSearchConfig("https://open.bigmodel.cn/api/paas/v4", "sk-live-secret-999999", "glm-4-plus", "", "auto"));
        assertEquals(false, authRes.get("success"));
        assertEquals(401, authRes.get("httpStatus"));
        String authMsg = String.valueOf(authRes.get("message"));
        assertTrue(authMsg.contains("API Key 无效"), authMsg);
        assertFalse(authMsg.contains("sk-live-secret-999999"), "报错信息不得回显用户 API Key: " + authMsg);
        assertTrue(authMsg.contains("[已隐藏密钥]"), authMsg);

        // 5. 请求超时（如思考模型叠加联网）：明确提示超时与代理/模型排查建议
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            throw new HttpTimeoutException("request timed out");
        });
        Map<String, Object> timeoutRes = ws.testSearch(WebSearchService.PROVIDER_LLM_NATIVE, null,
                new WebSearchService.NativeSearchConfig("https://open.bigmodel.cn/api/paas/v4", "zhipu-std-key", "glm-5", "", "auto"));
        assertEquals(false, timeoutRes.get("success"));
        assertEquals(AiService.NativeWebSearchFailure.KIND_TIMEOUT, timeoutRes.get("failureKind"));
        String timeoutMsg = String.valueOf(timeoutRes.get("message"));
        assertTrue(timeoutMsg.contains("超时"), timeoutMsg);
        assertTrue(timeoutMsg.contains("AI 请求代理"), timeoutMsg);

        // 6. 中转站 + glm 模型：Responses 404 后回退 ZHIPU_CHAT 报 400 参数拒绝，应优先展示 400 而非无关的 404
        ai.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeout) -> {
            if (endpoint.endsWith("/responses")) {
                return new AiService.RawJsonResponse(404, "{\"error\":\"not found\"}");
            }
            return new AiService.RawJsonResponse(400, "{\"error\":{\"message\":\"unsupported tool type: web_search\"}}");
        });
        Map<String, Object> relayFailRes = ws.testSearch(WebSearchService.PROVIDER_LLM_NATIVE, null,
                new WebSearchService.NativeSearchConfig("https://relay.example.com/v1", "sk-relay-key", "glm-4.5", "", "auto"));
        assertEquals(false, relayFailRes.get("success"));
        assertEquals(400, relayFailRes.get("httpStatus"));
        assertEquals("ZHIPU_CHAT", relayFailRes.get("dialect"));
        String relayMsg = String.valueOf(relayFailRes.get("message"));
        assertTrue(relayMsg.contains("拒绝了原生联网请求参数"), relayMsg);
        assertTrue(relayMsg.contains("unsupported tool type: web_search"), relayMsg);
    }
}
