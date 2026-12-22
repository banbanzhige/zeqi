package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.ConfigEntity;
import com.zeqi.application.mapper.ConfigMapper;
import com.zeqi.application.scoring.dto.Phase3Models;
import com.zeqi.application.scoring.dto.Phase3Models.AiAdvisorPolicyDto;
import com.zeqi.application.scoring.dto.Phase3Models.AiAdvisorPoolItemDto;
import com.zeqi.application.scoring.dto.Phase3Models.AiDeepReportDto;
import com.zeqi.application.scoring.dto.Phase3Models.AnalysisTaskDto;
import com.zeqi.application.scoring.dto.Phase3Models.InterviewPrepPackDto;
import com.zeqi.application.scoring.dto.Phase3Models.ResumeTailorPackDto;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobAnalysisTaskEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.CompanyResearchCacheMapper;
import com.zeqi.application.scoring.mapper.JobAnalysisTaskMapper;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.mapper.UserResumeMapper;
import com.zeqi.application.scoring.service.AiAdvisorService;
import com.zeqi.application.scoring.service.AiDeepAnalysisService;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.CompanyResearchService;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeDocumentExtractor;
import com.zeqi.application.scoring.service.ResumeParserService;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import com.zeqi.application.scoring.service.ResumeTailorService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.UserResumeService;
import com.zeqi.application.scoring.service.WebSearchService;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.worker.boss.Boss;
import org.apache.ibatis.mapping.Environment;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiDeepAnalysisPhase3Test {

    @TempDir
    Path tempDir;

    @Test
    void gatewayOverrideOnlyDefaultsToSavedKeyWithinSameOrigin() {
        ConfigService configService = mock(ConfigService.class);
        when(configService.getAiGatewaySettings()).thenReturn(Map.of(
                "BASE_URL", "https://saved-gateway.example/v1", "API_KEY", "fixture-saved-key", "MODEL", "saved-model"));
        AiService ai = new AiService(configService, null);

        assertEquals("fixture-saved-key", ai.resolveGateway("https://SAVED-GATEWAY.example:443/custom", null, null).apiKey());
        assertThrows(IllegalArgumentException.class, () -> ai.resolveGateway("http://saved-gateway.example/v1", null, null));
        assertEquals(false, ai.fetchAvailableModels("https://another-gateway.example/v1", "", "").get("success"));
        assertEquals(false, ai.testConnection("https://saved-gateway.example:8443/v1", "  ", "draft", "")
                .get("success"));
        assertEquals("fixture-saved-key",
                ai.resolveGateway("https://saved-gateway.example:8443/v1", "fixture-saved-key", "draft").apiKey());
        assertEquals("fixture-draft-key", ai.resolveGateway("https://another-gateway.example/v1", "fixture-draft-key", "draft").apiKey());
        assertThrows(IllegalArgumentException.class, () -> ai.resolveGateway("", "fixture-draft-key", "draft"));
    }

    @Test
    void gatewayUpdateAcceptsExplicitlyReusedKeyAndRejectsOmission() {
        String alternate = "http://localhost:11434/v1";
        ConfigEntity savedUrl = new ConfigEntity();
        savedUrl.setConfigKey("BASE_URL");
        savedUrl.setConfigValue("http://127.0.0.1:11434/v1");
        ConfigEntity savedKey = new ConfigEntity();
        savedKey.setConfigKey("API_KEY");
        savedKey.setConfigValue("ollama");
        ConfigMapper configMapper = mock(ConfigMapper.class);
        when(configMapper.selectList(any())).thenReturn(List.of(savedUrl, savedKey));
        when(configMapper.updateById(any(ConfigEntity.class))).thenReturn(1);
        ConfigService config = spy(new ConfigService(configMapper, null, null, null, null));
        doReturn(savedUrl).when(config).getConfigByKey("BASE_URL");
        doReturn(savedKey).when(config).getConfigByKey("API_KEY");

        assertThrows(IllegalArgumentException.class, () -> config.batchUpdateConfigs(Map.of("BASE_URL", alternate)));
        Map<String, String> unsetKey = new HashMap<>();
        unsetKey.put("BASE_URL", alternate);
        unsetKey.put("API_KEY", null);
        assertThrows(IllegalArgumentException.class, () -> config.batchUpdateConfigs(unsetKey));
        verify(configMapper, never()).updateById(any(ConfigEntity.class));

        assertEquals(2, config.batchUpdateConfigs(Map.of("BASE_URL", alternate, "API_KEY", "ollama")));
        assertEquals(alternate, savedUrl.getConfigValue());
        assertEquals("ollama", savedKey.getConfigValue());

        assertEquals(2, config.batchUpdateConfigs(Map.of("BASE_URL", "http://localhost:1234/v1", "API_KEY", "")));
        assertEquals("", savedKey.getConfigValue());
    }

    @Test
    void resumeRedactionAndBlankGreetingTemplateAreShared() {
        String resume = """
                8 年 Java 与 Spring Boot 研发经历
                  家庭地址：海州市星辰区，松柏路 36 号 5 栋 201 室
                微信号：fixture_jd_2026；QQ：17123456
                曾住海州市梧桐路12号3栋601室；目标城市：海州
                项目地址：https://example.org/spring
                """;
        String sanitized = ResumeSanitizer.sanitize(resume);
        assertFalse(sanitized.contains("松柏路"));
        assertFalse(sanitized.contains("601室"));
        assertFalse(sanitized.contains("fixture_jd_2026"));
        assertFalse(sanitized.contains("17123456"));
        assertTrue(sanitized.contains("目标城市：海州"));
        assertTrue(sanitized.contains("https://example.org/spring"));
        assertEquals(sanitized, ResumeSanitizer.sanitize(sanitized));

        String defaultPrompt = Boss.buildSanitizedAiGreetingPrompt(resume, null, "Java", "后端", "应用开发", "您好");
        assertEquals(defaultPrompt, Boss.buildSanitizedAiGreetingPrompt(resume, "  \t", "Java", "后端", "应用开发", "您好"));
        assertTrue(defaultPrompt.contains("[已脱敏住址]"));
    }

    @Test
    void aiServiceHandlesLocalHostBypassResponsesPayloadAndJsonExtraction() {
        // 1. 本地/内网 Cockpit Tools 与 Ollama 端点自动绕过 AI_PROXY
        assertTrue(AiService.isLocalOrPrivateHost("127.0.0.1"));
        assertTrue(AiService.isLocalOrPrivateHost("localhost"));
        assertTrue(AiService.isLocalOrPrivateHost("192.168.27.1"));
        assertTrue(AiService.isLocalOrPrivateHost("10.0.0.8"));
        assertTrue(AiService.isLocalOrPrivateHost("172.20.1.3"));
        assertFalse(AiService.isLocalOrPrivateHost("api.openai.com"));
        assertFalse(AiService.isLocalOrPrivateHost("api.deepseek.com"));

        // 2. OpenAI Responses API 标准 output[].content[].text 解析（跳过 reasoning 项）
        JSONObject responsesPayload = new JSONObject("""
                {
                  "id": "resp_1",
                  "model": "gpt-5-codex",
                  "output": [
                    { "type": "reasoning", "text": "internal thought" },
                    { "type": "message", "content": [ { "type": "output_text", "text": "{\\"ok\\":true,\\"score\\":88}" } ] }
                  ]
                }
                """);
        String extractedResp = AiService.extractResponseText(responsesPayload, true);
        assertEquals("{\"ok\":true,\"score\":88}", extractedResp);

        // 3. 剥离 <think>、Markdown 代码块与前后解释文本，稳健提取 JSON 对象
        String messy = "<think>先分析一下薪资与公司稳定性...</think>\n好的，这是评估结果：\n```json\n{\"total\": 86, \"note\": \"含花括号{demo}\"}\n```\n祝求职顺利！";
        JSONObject parsed = AiService.extractJsonObject(messy);
        assertEquals(86, parsed.getInt("total"));
        assertEquals("含花括号{demo}", parsed.getString("note"));

        // 4. 模型列表端点规范化、OpenAI + Ollama 解析与推理强度字段构造
        assertEquals("http://127.0.0.1:45501/v1/models", AiService.buildModelsEndpoint("http://127.0.0.1:45501/v1"));
        assertEquals("http://127.0.0.1:45501/v1/models", AiService.buildModelsEndpoint("http://127.0.0.1:45501/"));
        assertEquals("https://api.openai.com/v1/models", AiService.buildModelsEndpoint("https://api.openai.com/v1/chat/completions"));
        assertEquals("http://127.0.0.1:45501/v1/models", AiService.buildModelsEndpoint("http://127.0.0.1:45501/v1/responses"));

        var openAiModels = AiService.parseModelsResponse("""
                {"data":[{"id":"gpt-5-codex","owned_by":"openai"},{"id":"claude-sonnet-4","owned_by":"anthropic"},{"id":"gpt-5-codex","owned_by":"openai"}]}
                """);
        assertEquals(2, openAiModels.size());
        assertEquals("claude-sonnet-4", openAiModels.get(0).get("id"));
        assertEquals("gpt-5-codex", openAiModels.get(1).get("id"));

        var ollamaModels = AiService.parseModelsResponse("""
                {"models":[{"name":"qwen2.5:14b"},{"name":"deepseek-r1:14b"}]}
                """);
        assertEquals(2, ollamaModels.size());

        assertNull(AiService.normalizeReasoningEffort("auto"));
        assertNull(AiService.normalizeReasoningEffort("invalid-tier"));
        assertEquals("high", AiService.normalizeReasoningEffort("HIGH"));
        assertEquals("xhigh", AiService.normalizeReasoningEffort("xhigh"));

        JSONObject chatWithEffort = AiService.buildRequestPayload("gpt-5", "sys", "usr", false, false, false, "high");
        assertEquals("high", chatWithEffort.getString("reasoning_effort"));
        assertFalse(chatWithEffort.has("reasoning"));

        JSONObject respWithEffort = AiService.buildRequestPayload("gpt-5-codex", "sys", "usr", true, false, false, "xhigh");
        assertEquals("xhigh", respWithEffort.getJSONObject("reasoning").getString("effort"));
        assertFalse(respWithEffort.has("reasoning_effort"));

        JSONObject autoPayload = AiService.buildRequestPayload("gpt-4o-mini", "sys", "usr", false, true, true, "auto");
        assertFalse(autoPayload.has("reasoning_effort"));
        assertFalse(autoPayload.has("reasoning"));
    }

    @Test
    void webSearchParsersHandleBochaTavilyAndRejectInvalidUrls() {
        String bochaJson = """
                {
                  "code": 200,
                  "data": {
                    "webPages": {
                      "value": [
                        {
                          "name": "星辰科技完成B轮融资",
                          "url": "https://news.example.com/xingchen-b-round",
                          "summary": "星辰科技宣布完成1亿元B轮融资，主营企业级AI产品。",
                          "datePublished": "2026-05-12T08:00:00Z",
                          "siteName": "示例财经"
                        },
                        {
                          "name": "非法链接应被丢弃",
                          "url": "javascript:alert(1)",
                          "summary": "bad"
                        }
                      ]
                    }
                  }
                }
                """;
        List<WebSearchService.SearchHit> bochaHits = WebSearchService.parseBochaResponse(bochaJson, "星辰科技");
        assertEquals(1, bochaHits.size());
        assertEquals("https://news.example.com/xingchen-b-round", bochaHits.get(0).url());
        assertEquals("2026-05-12", bochaHits.get(0).publishedDate());
        assertEquals("示例财经", bochaHits.get(0).sourceName());

        String tavilyJson = """
                {
                  "results": [
                    {
                      "title": "Xingchen Tech Review",
                      "url": "https://review.example.org/xc",
                      "content": "Strong engineering culture.",
                      "published_date": "Mon, 01 Jun 2026 12:00:00 GMT"
                    },
                    {
                      "title": "Duplicate URL",
                      "url": "https://review.example.org/xc",
                      "content": "dup"
                    }
                  ]
                }
                """;
        List<WebSearchService.SearchHit> tavilyHits = WebSearchService.deduplicateAndValidate(
                WebSearchService.parseTavilyResponse(tavilyJson, "Xingchen"));
        assertEquals(1, tavilyHits.size());
        assertEquals("2026-06-01", tavilyHits.getFirst().publishedDate());
        assertEquals("", WebSearchService.parseBochaResponse("""
                {"data":{"webPages":{"value":[{"url":"https://example.com/crawled",
                  "dateLastCrawled":"2026-06-01T12:00:00Z"}]}}}
                """, "fixture").getFirst().publishedDate());
        assertEquals("review.example.org", tavilyHits.get(0).sourceName());
    }

    @Test
    void zeroKeyFallbackForcesUnknownObjectiveDimsCapsTopGradeStripsFakeUrlsAndRecalculatesInZeroMs() throws Exception {
        TestHarness h = createHarness("zero_key_test.db", WebSearchService.PROVIDER_NONE, "");

        BossJobDataEntity job = sampleJob(101L, "e101", "u101", "星云智算", "AI产品经理", "15-22K");
        when(h.bossService.getBossJobById(101L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));

        // 模拟不老实的 LLM：未联网却试图编造 project_funding/industry_outlook、假网址，并在开场白夹带手机号
        String overclaimingJson = """
                {
                  "dimensions": {
                    "role_skill_fit": { "status": "SCORED", "score": 92, "confidence": "HIGH", "reason": "技能高度吻合" },
                    "personal_growth_fit": { "status": "SCORED", "score": 88, "confidence": "HIGH", "reason": "从0到1主导项目" },
                    "salary_fit": { "status": "SCORED", "score": 90, "confidence": "HIGH", "reason": "高于期望区间" },
                    "location_fit": { "status": "SCORED", "score": 90, "confidence": "HIGH", "reason": "同城意向商圈" },
                    "welfare_fit": { "status": "SCORED", "score": 85, "confidence": "MEDIUM", "reason": "双休五险一金" },
                    "role_coreness": { "status": "SCORED", "score": 90, "confidence": "HIGH", "reason": "直报总监" },
                    "company_stability": { "status": "UNKNOWN", "score": null, "confidence": "UNKNOWN", "reason": "资料不足" },
                    "job_freshness": { "status": "SCORED", "score": 92, "confidence": "HIGH", "reason": "近2天新出热岗" },
                    "project_funding": { "status": "SCORED", "score": 95, "confidence": "HIGH", "reason": "编造C轮融资5亿" },
                    "industry_outlook": { "status": "SCORED", "score": 94, "confidence": "HIGH", "reason": "编造行业爆发" }
                  },
                  "riskPenalty": 0,
                  "recommendReasons": ["技能高度吻合", "薪资达标"],
                  "signals": {
                    "vacancyDiagnosis": "近期新岗，招聘意愿明确",
                    "companyMatrixDiagnosis": "核心AI岗位",
                    "skillGaps": ["RAG评估"],
                    "highlights": ["AI产品落地"]
                  },
                  "companySnapshot": { "businessSummary": "企业级AI服务" },
                  "pros": ["业务方向匹配"],
                  "cons": ["公开财报缺失"],
                  "redFlags": [
                    { "severity": "MEDIUM", "category": "舆情", "title": "假新闻", "detail": "编造链接", "sourceUrl": "https://fake.hallucinated.example/news" }
                  ],
                  "evidences": [
                    { "dimension": "project_funding", "title": "假融资报道", "snippet": "C轮5亿", "url": "https://fake.hallucinated.example/funding" }
                  ],
                  "interviewQuestions": [
                    { "category": "业务真实性", "question": "该产品线目前商业化进展如何？", "purpose": "核实预算稳定性" }
                  ],
                  "tailoredGreeting": "您好，我有丰富AI产品经验，电话13800138000，期待沟通！"
                }
                """;
        AtomicInteger llmCalls = new AtomicInteger(0);
        h.aiDeepService.setLlmCallerForTesting((sys, usr, json, timeout) -> {
            llmCalls.incrementAndGet();
            assertFalse(usr.contains("13912345678"), "发给 AI 的简历必须已脱敏手机号");
            assertTrue(usr.contains("[已脱敏手机号]"));
            return new AiService.AiChatResult(overclaimingJson, "gpt-5-codex", "http://127.0.0.1:45501/v1/responses", 500, 300, 800, 1200);
        });

        JobEvaluationEntity eval = h.aiDeepService.analyzeBossJob(job, null);
        assertEquals(1, llmCalls.get());
        assertEquals(ScoringModels.STAGE_AI_DEEP, eval.getEvalStage());
        assertEquals("gpt-5-codex", eval.getModelUsed());
        // 客观5维中仅 role_coreness + job_freshness 共 2 维 SCORED（覆盖率 40% < 50%），尽管总分 >= 82，AI_DEEP 必须将 S 封顶为 A！
        assertTrue(eval.getTotalScore() >= 82.0);
        assertEquals("A", eval.getGrade(), "AI_DEEP 客观覆盖率 <50% 时 S 必须封顶为 A");
        assertFalse(eval.getTailoredGreeting().contains("13800138000"), "定制开场白外发结果也必须脱敏");

        AiDeepReportDto report = h.aiDeepService.getAiReportForBossJob(101L, null);
        assertTrue(report.isEvaluated());
        assertFalse(report.isWebSearchEnabled());
        assertEquals(ScoringModels.STATUS_UNKNOWN, report.getSummary().getDimensions().get(ScoringModels.DIM_PROJECT_FUNDING).getStatus());
        assertNull(report.getSummary().getDimensions().get(ScoringModels.DIM_PROJECT_FUNDING).getScore());
        assertEquals(ScoringModels.STATUS_UNKNOWN, report.getSummary().getDimensions().get(ScoringModels.DIM_INDUSTRY_OUTLOOK).getStatus());
        assertTrue(report.getEvidences().stream().allMatch(e -> e.getUrl() == null && !e.isVerified()), "0-Key 模式下所有编造 URL 必须被剥离");
        assertTrue(report.getRedFlags().stream().allMatch(f -> f.getSourceUrl() == null && !f.isVerified()), "0-Key 模式下红旗假链接必须被剥离");

        // 调整权重后 0ms 重算 AI_DEEP（不重新调 LLM）
        PreScreenScoringService preScreen = new PreScreenScoringService(h.bossService, h.evaluationMapper);
        PreferenceProfileDto updatedProfile = h.profile;
        // 先补一条兼容 PRE_SCREEN 快照让 recalculateWeightsOnly 命中快算路径
        preScreen.rescoreAllBossJobs(updatedProfile);
        PreferenceProfileDto shifted = PreferenceProfileDto.builder()
                .id(updatedProfile.getId())
                .profileInputHash(updatedProfile.getProfileInputHash())
                .scoringRevision(updatedProfile.getScoringRevision() + 1)
                .weights(ScoringModels.starsToWeights(ScoringModels.orderedStars(10, 2, 10, 2, 2, 2, 2, 2, 0, 0)))
                .build();
        int updatedCount = preScreen.recalculateWeightsOnly(shifted);
        assertTrue(updatedCount >= 2, "快算应同时更新 PRE_SCREEN 与 AI_DEEP 快照");
        assertEquals(shifted.getScoringRevision(), h.evaluationMapper.selectById(eval.getId()).getScoringRevision());
        assertEquals(1, llmCalls.get(), "调整星级权重重算 AI_DEEP 绝不重新消耗 AI Token");
    }

    @Test
    void webSearchCacheReusesWithin14DaysAndManualRefreshMarksStaleWithoutCascadingLlm() throws Exception {
        TestHarness h = createHarness("cache_and_provenance.db", WebSearchService.PROVIDER_BOCHA, "sk-bocha-test");

        AtomicInteger searchCalls = new AtomicInteger(0);
        String realUrl = "https://news.example.com/cloud-corp-report";
        h.webSearchService.setTransportForTesting((provider, key, query, max) -> {
            searchCalls.incrementAndGet();
            return List.of(new WebSearchService.SearchHit(
                    "云翼科技公开经营报告",
                    realUrl,
                    "云翼科技披露已连续三个月未按时发放工资。",
                    "2026-08-10",
                    "示例财经",
                    query
            ));
        });

        BossJobDataEntity job1 = sampleJob(201L, "e201", "u201", "云翼科技", "资深Java工程师", "20-30K");
        BossJobDataEntity job2 = sampleJob(202L, "e202", "u202", "云翼科技", "后端架构师", "25-35K");
        when(h.bossService.getBossJobById(201L)).thenReturn(job1);
        when(h.bossService.getBossJobById(202L)).thenReturn(job2);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job1, job2));

        // 模拟首次输出畸形 JSON，第 2 次修复调用返回合法 JSON（同时包含 1 个真实 URL 与 1 个编造 URL）
        String repairedJson = """
                {
                  "dimensions": {
                    "role_skill_fit": { "status": "SCORED", "score": 88, "confidence": "HIGH", "reason": "Java匹配" },
                    "personal_growth_fit": { "status": "SCORED", "score": 84, "confidence": "MEDIUM", "reason": "高并发" },
                    "salary_fit": { "status": "SCORED", "score": 86, "confidence": "HIGH", "reason": "薪资契合" },
                    "location_fit": { "status": "SCORED", "score": 80, "confidence": "HIGH", "reason": "同城" },
                    "welfare_fit": { "status": "SCORED", "score": 82, "confidence": "MEDIUM", "reason": "双休" },
                    "role_coreness": { "status": "SCORED", "score": 85, "confidence": "HIGH", "reason": "核心后端" },
                    "company_stability": { "status": "SCORED", "score": 86, "confidence": "HIGH", "reason": "业务稳定" },
                    "job_freshness": { "status": "SCORED", "score": 90, "confidence": "HIGH", "reason": "新出热岗" },
                    "project_funding": { "status": "SCORED", "score": 84, "confidence": "MEDIUM", "reason": "公开报告显示稳步增长" },
                    "industry_outlook": { "status": "SCORED", "score": 85, "confidence": "MEDIUM", "reason": "赛道景气" }
                  },
                  "actionVerdict": "GO",
                  "riskPenalty": 0,
                  "evidences": [
                    { "dimension": "company_stability", "title": "真实报道", "snippet": "稳步增长", "url": "https://news.example.com/cloud-corp-report", "publishedDate": "2026-08-10" },
                    { "dimension": "project_funding", "title": "AI编造链接", "snippet": "不存在", "url": "https://invented.fake.example/404" }
                  ],
                  "redFlags": [
                    { "severity": "HIGH", "title": "发薪延迟线索", "detail": "核实发薪安排", "sourceUrl": "https://news.example.com/cloud-corp-report", "sourceQuote": "云翼科技披露已连续三个月未按时发放工资" },
                    { "severity": "HIGH", "title": "假链接红旗", "detail": "应剥离链接", "sourceUrl": "https://invented.fake.example/rf" }
                  ],
                  "pros": ["业务稳定"],
                  "cons": ["竞争激烈"],
                  "interviewQuestions": [
                    { "category": "技术挑战", "question": "核心系统当前 QPS 与演进瓶颈是什么？", "purpose": "核实架构含金量" }
                  ],
                  "tailoredGreeting": "您好，我在高并发 Java 架构方向有多年实战经验，期待与您沟通！"
                }
                """;

        AtomicInteger llmCalls = new AtomicInteger(0);
        h.aiDeepService.setLlmCallerForTesting((sys, usr, expectJson, timeout) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                return new AiService.AiChatResult("非JSON故障文本 {{{", "gpt-5-codex", "http://127.0.0.1:45501/v1/chat/completions", 100, 20, 120, 300);
            }
            return new AiService.AiChatResult(repairedJson, "gpt-5-codex", "http://127.0.0.1:45501/v1/chat/completions", 500, 350, 850, 900);
        });

        // 岗位 1：触发 3 次检索建缓存 v1 + 1 次主调 + 1 次 JSON 修复调用
        JobEvaluationEntity eval1 = h.aiDeepService.analyzeBossJob(job1, null);
        assertEquals(3, searchCalls.get(), "首次应运行 3 组定向联网检索");
        assertEquals(2, llmCalls.get(), "首次 JSON 畸形应自动触发 1 次修复调用");
        assertEquals("S", eval1.getGrade(), "10 维全覆盖且高分应评 S");
        assertEquals(1, eval1.getCompanyCacheVersion());
        JSONObject savedSignals = new JSONObject(eval1.getSignalsJson());
        assertEquals(Phase3Models.VERDICT_VERIFY, savedSignals.getString("actionVerdict"));

        // 模拟同一家公司下旧版本已落库的 GO，读报告和参谋池都应按来源纠正。
        savedSignals.put("actionVerdict", Phase3Models.VERDICT_GO);
        eval1.setSignalsJson(savedSignals.toString());
        h.evaluationMapper.updateById(eval1);

        AiDeepReportDto report1 = h.aiDeepService.getAiReportForBossJob(201L, null);
        assertTrue(report1.isWebSearchEnabled());
        assertTrue(report1.getEvidences().stream().anyMatch(e -> realUrl.equals(e.getUrl()) && e.isVerified()), "白名单内的真实链接应保留并标 verified");
        assertTrue(report1.getEvidences().stream().noneMatch(e -> "https://invented.fake.example/404".equals(e.getUrl())), "非白名单编造链接必须被剥离");
        assertTrue(report1.getRedFlags().stream().noneMatch(f -> "https://invented.fake.example/rf".equals(f.getSourceUrl())), "红旗中的假链接必须被剥离");
        assertTrue(report1.getRedFlags().stream().anyMatch(f -> realUrl.equals(f.getSourceUrl()) && !f.isVerified()));
        assertEquals(Phase3Models.VERDICT_VERIFY, report1.getSignals().getActionVerdict());
        AiAdvisorService advisor = new AiAdvisorService(h.configService, h.bossService, h.evaluationMapper,
                h.queueService, h.aiDeepService, h.webSearchService);
        @SuppressWarnings("unchecked")
        List<AiAdvisorPoolItemDto> pool = (List<AiAdvisorPoolItemDto>) advisor.getAdvisorPool().get("items");
        assertEquals(1, pool.getFirst().getHighRedFlagCount());
        assertEquals(Phase3Models.VERDICT_VERIFY, pool.getFirst().getActionVerdict());

        // 岗位 2（同公司）：14 天内应 100% 复用缓存，searchCalls 保持 3 不变！
        JobEvaluationEntity eval2 = h.aiDeepService.analyzeBossJob(job2, null);
        assertEquals(3, searchCalls.get(), "同公司 14 天内必须复用缓存，0 次额外搜索");
        assertEquals(3, llmCalls.get());
        assertEquals(1, eval2.getCompanyCacheVersion());

        // 手动刷新公司背调：缓存升至 v2，将该公司 2 份旧 AI_DEEP 报告标为 stale_flag=1，绝不级联重跑 LLM！
        CompanyResearchService.RefreshResult refreshed = h.companyResearchService.refreshCompanyResearch(
                job1.getCompanyName(), job1.getIndustry(), job1.getLocation());
        assertEquals(2, refreshed.context().cacheVersion());
        assertEquals(2, refreshed.staleReportsMarked(), "应将同公司 2 份旧报告标为待重评");
        assertEquals(3, llmCalls.get(), "刷新公司背调绝不能级联触发任何 LLM 重跑");

        AiDeepReportDto afterRefresh = h.aiDeepService.getAiReportForBossJob(201L, null);
        assertTrue(afterRefresh.getSummary().isStale());
        assertTrue(afterRefresh.isCompanyCacheStale());
        assertEquals(2, afterRefresh.getLatestCompanyCacheVersion());
    }

    @Test
    void overlappingCancellationsPublishWorkbenchSummariesInVersionOrder() throws Exception {
        TestHarness h = createHarness("queue-summary.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);
        when(h.bossService.getBossJobById(301L))
                .thenReturn(sampleJob(301L, "e301", "u301", "甲公司", "岗位甲", "20-30K"));
        when(h.bossService.getBossJobById(302L))
                .thenReturn(sampleJob(302L, "e302", "u302", "乙公司", "岗位乙", "18-25K"));

        var events = new CopyOnWriteArrayList<JobAnalysisQueueService.AiQueueSummarySnapshot>();
        var firstPublishStarted = new CountDownLatch(1);
        var releaseFirstPublish = new CountDownLatch(1);
        ReflectionTestUtils.setField(h.queueService, "eventPublisher", (ApplicationEventPublisher) event -> {
            if (event instanceof JobAnalysisQueueService.AiQueueSummaryChanged change) {
                var summary = change.snapshot();
                if (summary.activeTotal() == 1) {
                    firstPublishStarted.countDown();
                    try {
                        assertTrue(releaseFirstPublish.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                events.add(summary);
            }
        });

        var queued = h.queueService.enqueueBossJobs(List.of(301L, 302L), false).queuedTasks();
        Long firstId = queued.get(0).getId();
        Long secondId = queued.get(1).getId();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = executor.submit(() -> h.queueService.cancelTask(firstId));
                assertTrue(firstPublishStarted.await(5, TimeUnit.SECONDS));
                var second = executor.submit(() -> h.queueService.cancelTask(secondId));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!JobAnalysisQueueService.STATUS_CANCELLED.equals(h.taskMapper.selectById(secondId).getStatus())
                        && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertEquals(JobAnalysisQueueService.STATUS_CANCELLED, h.taskMapper.selectById(secondId).getStatus());
                assertEquals(1, events.size(), "旧摘要发布完前，归零事件不能先到达");
                releaseFirstPublish.countDown();
                first.get(5, TimeUnit.SECONDS);
                second.get(5, TimeUnit.SECONDS);
            } finally {
                releaseFirstPublish.countDown();
            }
        }
        assertEquals(List.of(2L, 1L, 0L), events.stream().map(JobAnalysisQueueService.AiQueueSummarySnapshot::activeTotal).toList());
        assertEquals("乙公司·岗位乙", events.get(1).runningLabel());
        for (int i = 1; i < events.size(); i++) {
            assertTrue(events.get(i).version() > events.get(i - 1).version());
        }
        assertTrue(h.queueService.getActiveSummarySnapshot().version() > events.getLast().version());
    }

    @Test
    void analysisQueueSupportsDedupCancelRetryProcessAndStartupRecovery() throws Exception {
        TestHarness h = createHarness("queue_test.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);

        BossJobDataEntity job1 = sampleJob(301L, "e301", "u301", "天枢科技", "AI算法工程师", "20-30K");
        BossJobDataEntity job2 = sampleJob(302L, "e302", "u302", "天枢科技", "大模型应用开发", "18-25K");
        when(h.bossService.getBossJobById(301L)).thenReturn(job1);
        when(h.bossService.getBossJobById(302L)).thenReturn(job2);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job1, job2));

        String okJson = """
                {
                  "dimensions": {
                    "role_skill_fit": { "status": "SCORED", "score": 85, "confidence": "HIGH", "reason": "匹配" },
                    "salary_fit": { "status": "SCORED", "score": 80, "confidence": "HIGH", "reason": "达标" },
                    "role_coreness": { "status": "SCORED", "score": 82, "confidence": "MEDIUM", "reason": "核心" },
                    "company_stability": { "status": "SCORED", "score": 78, "confidence": "MEDIUM", "reason": "平稳" },
                    "job_freshness": { "status": "SCORED", "score": 88, "confidence": "HIGH", "reason": "新岗" }
                  },
                  "tailoredGreeting": "您好，对贵司 AI 岗位非常感兴趣，期待沟通！"
                }
                """;
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) ->
                new AiService.AiChatResult(okJson, "gpt-5-codex", "http://127.0.0.1:45501/v1/responses", 200, 150, 350, 400));

        // 1. 批量入队 + 同批去重 + 活动任务防重复提交
        JobAnalysisQueueService.EnqueueResult r1 = h.queueService.enqueueBossJobs(List.of(301L, 301L, 302L), false);
        assertEquals(2, r1.queuedTasks().size());
        JobAnalysisQueueService.EnqueueResult r2 = h.queueService.enqueueBossJobs(List.of(301L), false);
        assertEquals(0, r2.queuedTasks().size());
        assertEquals(1, r2.skippedDuplicateCount());

        // 2. 取消任务 2 -> 再重试任务 2（retryCount 递增为 1，状态恢复 QUEUED）
        Long task2Id = r1.queuedTasks().get(1).getId();
        AnalysisTaskDto cancelled = h.queueService.cancelTask(task2Id);
        assertEquals(JobAnalysisQueueService.STATUS_CANCELLED, cancelled.getStatus());
        JobAnalysisQueueService.EnqueueResult replacement = h.queueService.enqueueBossJobs(List.of(302L), false);
        assertThrows(IllegalStateException.class, () -> h.queueService.retryTask(task2Id));
        h.queueService.cancelTask(replacement.queuedTasks().getFirst().getId());
        JobAnalysisTaskEntity priorAttempt = h.taskMapper.selectById(task2Id);
        priorAttempt.setStartedAt(LocalDateTime.now().minusMinutes(1));
        h.taskMapper.updateById(priorAttempt);
        AnalysisTaskDto retried = h.queueService.retryTask(task2Id);
        assertEquals(JobAnalysisQueueService.STATUS_QUEUED, retried.getStatus());
        assertEquals(1, retried.getRetryCount());
        JobAnalysisTaskEntity retriedRow = h.taskMapper.selectById(task2Id);
        assertNull(retriedRow.getErrorMessage());
        assertNull(retriedRow.getStartedAt());
        assertNull(retriedRow.getFinishedAt());

        // 3. 确定性消费任务 1 -> 状态流转至 DONE 且落库 AI_DEEP 报告
        assertTrue(h.queueService.processNextQueuedTaskOnce());
        JobAnalysisTaskEntity t1Row = h.taskMapper.selectById(r1.queuedTasks().get(0).getId());
        assertEquals(JobAnalysisQueueService.STATUS_DONE, t1Row.getStatus());
        assertNotNull(t1Row.getFinishedAt());
        assertTrue(h.aiDeepService.getAiReportForBossJob(301L, null).isEvaluated());

        // 4. 模拟服务重启崩溃恢复：滞留 ANALYZING 的任务必须自动回收为 FAILED
        JobAnalysisTaskEntity stuck = new JobAnalysisTaskEntity();
        stuck.setPlatform(ScoringModels.PLATFORM_BOSS);
        stuck.setSourceRowId(302L);
        stuck.setJobKey("e302|u302");
        stuck.setCompanyName("天枢科技");
        stuck.setJobName("大模型应用开发");
        stuck.setStatus(JobAnalysisQueueService.STATUS_ANALYZING);
        stuck.setPriority(0);
        stuck.setForceRefreshCompany(0);
        stuck.setRetryCount(0);
        stuck.setCreatedAt(LocalDateTime.now().minusMinutes(5));
        h.taskMapper.insert(stuck);

        int recovered = h.queueService.recoverInterruptedTasks();
        assertEquals(1, recovered);
        JobAnalysisTaskEntity afterRecover = h.taskMapper.selectById(stuck.getId());
        assertEquals(JobAnalysisQueueService.STATUS_FAILED, afterRecover.getStatus());
        assertNotNull(afterRecover.getErrorMessage());
        assertNotNull(afterRecover.getFinishedAt());
    }

    @Test
    void cancellationDuringModelCallPreservesPreviouslyPublishedReport() throws Exception {
        TestHarness h = createHarness("cancel_while_analyzing.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);
        BossJobDataEntity job = sampleJob(301L, "e301", "u301", "参谋测试公司", "应用开发", "20K");
        when(h.bossService.getBossJobById(301L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> stageOneResponse("您好，这是已有报告的开场白。"));
        JobEvaluationEntity previous = h.aiDeepService.analyzeBossJob(job, null);
        Long taskId = h.queueService.enqueueBossJobs(List.of(301L), false).queuedTasks().getFirst().getId();
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            assertEquals(JobAnalysisQueueService.STATUS_ANALYZING, h.queueService.cancelTask(taskId).getStatus());
            return stageOneResponse("这是取消后的迟到结果。");
        });

        assertTrue(h.queueService.processNextQueuedTaskOnce());
        assertEquals(JobAnalysisQueueService.STATUS_CANCELLED, h.taskMapper.selectById(taskId).getStatus());
        assertEquals(previous.getTailoredGreeting(), h.evaluationMapper.selectById(previous.getId()).getTailoredGreeting());
    }

    @Test
    void advisorPoolShowsActivityBeyondRecentTaskLimit() throws Exception {
        TestHarness h = createHarness("large_advisor_pool.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);
        List<BossJobDataEntity> jobs = new ArrayList<>();
        for (long id = 1; id <= 200; id++) {
            BossJobDataEntity job = sampleJob(id, "job" + id, "hr", "批量测试公司", "开发 " + id, "20K");
            jobs.add(job);
            when(h.bossService.getBossJobById(id)).thenReturn(job);
        }
        when(h.bossService.listAllBossJobs()).thenReturn(jobs);
        var enqueued = h.queueService.enqueueBossJobs(jobs.stream().map(BossJobDataEntity::getId).toList(), false);
        assertEquals(200, enqueued.queuedTasks().size());
        assertEquals(200, h.queueService.listActiveTasks().size());

        Map<String, Object> snapshot = ReflectionTestUtils.invokeMethod(h.queueService, "queueSnapshot");
        assertNotNull(snapshot);
        @SuppressWarnings("unchecked")
        List<AnalysisTaskDto> snapshotTasks = (List<AnalysisTaskDto>) snapshot.get("tasks");
        assertEquals(200, snapshotTasks.size());
        assertTrue(snapshotTasks.stream().anyMatch(task -> task.getSourceRowId() == 1L));

        AiAdvisorService advisor = new AiAdvisorService(h.configService, h.bossService, h.evaluationMapper,
                h.queueService, h.aiDeepService, h.webSearchService);
        @SuppressWarnings("unchecked")
        List<AiAdvisorPoolItemDto> pool = (List<AiAdvisorPoolItemDto>) advisor.getAdvisorPool().get("items");
        assertEquals(200, pool.size());
        assertTrue(pool.stream().anyMatch(item -> item.getJobId() == 1L && item.getActiveTask() != null));
    }

    @Test
    void selectedActionsRecheckTaskStatusAndOnlyChangeTheConfirmedIds() throws Exception {
        var h = createHarness("selected_tasks.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);
        for (long i = 1; i <= 3; i++) {
            when(h.bossService.getBossJobById(i)).thenReturn(sampleJob(i, "id-" + i, "hr", "示例", "运营", "10K"));
        }
        var tasks = h.queueService.enqueueBossJobs(List.of(1L, 2L, 3L), false).queuedTasks();
        assertTrue(tasks.stream().allMatch(t -> "MANUAL".equals(t.getTaskSource())));
        var started = h.taskMapper.selectById(tasks.getFirst().getId());
        started.setStatus("COLLECTING");
        h.taskMapper.updateById(started);
        var selection = List.of(started.getId(), tasks.get(1).getId(), tasks.get(1).getId());
        var cancelled = h.queueService.changeSelected(selection, "CANCEL");
        assertEquals(1, cancelled.changed());
        assertEquals(1, cancelled.skipped().get("状态已变化"));
        assertEquals("COLLECTING", h.taskMapper.selectById(started.getId()).getStatus());
        assertEquals("QUEUED", h.taskMapper.selectById(tasks.getLast().getId()).getStatus());
        assertEquals(0, h.queueService.changeSelected(selection, "RETRY").changed());
        started.setStatus("FAILED");
        h.taskMapper.updateById(started);
        assertEquals(1, h.queueService.changeSelected(selection, "RETRY").changed());
        assertEquals(0, h.queueService.changeSelected(selection, "RETRY").changed());
        assertEquals("CANCELLED", h.taskMapper.selectById(tasks.get(1).getId()).getStatus());
    }

    @Test
    void loweringDailyLimitRechecksQueuedAutomaticTasksBeforeExternalWork() throws Exception {
        var h = createHarness("reduced_daily_limit.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);
        var advisor = new AiAdvisorService(h.configService, h.bossService, h.evaluationMapper, h.queueService,
                h.aiDeepService, h.webSearchService);
        ReflectionTestUtils.setField(h.queueService, "advisor", advisor);
        ReflectionTestUtils.setField(h.queueService, "configService", h.configService);
        when(h.configService.getConfigValue(AiAdvisorService.CFG_AUTO_ENABLED)).thenReturn("1");
        when(h.configService.getConfigValue(AiAdvisorService.CFG_DAILY_LIMIT)).thenReturn("2");
        for (long id : List.of(51L, 52L)) {
            var job = sampleJob(id, "key" + id, "hr", "样本" + id, "运营", "6-8K");
            when(h.bossService.getBossJobById(id)).thenReturn(job);
            var pre = new JobEvaluationEntity();
            pre.setPlatform("boss");
            pre.setSourceRowId(id);
            pre.setJobKey(BossService.buildBossJobKey(job));
            pre.setTrackId(1L);
            pre.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
            pre.setTotalScore(90.0);
            pre.setGrade("S");
            pre.setVetoTriggered(0);
            h.evaluationMapper.insert(pre);
        }
        assertEquals(2, advisor.enqueueNewJobsFromScan("boss", List.of(51L, 52L), 1L).get("queuedCount"));
        when(h.configService.getConfigValue(AiAdvisorService.CFG_DAILY_LIMIT)).thenReturn("1");
        h.aiDeepService.setLlmCallerForTesting((a, b, c, d) -> { throw new IllegalStateException("离线模拟失败"); });
        assertTrue(h.queueService.processNextQueuedTaskOnce());
        assertTrue(h.queueService.processNextQueuedTaskOnce());
        var tasks = h.taskMapper.selectList(null);
        assertEquals(1, tasks.stream().filter(t -> t.getLastAttemptAt() != null).count());
        assertEquals(1, tasks.stream().filter(t -> "CANCELLED".equals(t.getStatus())
                && t.getErrorMessage().contains("额度")).count());
        assertEquals(1, h.queueService.advisorQuotaUsed(LocalDateTime.now()));
    }

    @Test
    void advisorQuotaReservesQueueSlotsAndFailedAttemptsUnderConcurrency() throws Exception {
        TestHarness h = createHarness("advisor_quota.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);
        BossJobDataEntity first = sampleJob(1L, "first", "hr", "甲", "研发", "20K");
        BossJobDataEntity second = sampleJob(2L, "second", "hr", "乙", "研发", "20K");
        when(h.bossService.getBossJobById(1L)).thenReturn(first);
        when(h.bossService.getBossJobById(2L)).thenReturn(second);

        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var one = executor.submit(() -> { start.await(); return h.queueService.enqueueAdvisorJobs(List.of(1L), 1, 50); });
            var two = executor.submit(() -> { start.await(); return h.queueService.enqueueAdvisorJobs(List.of(2L), 1, 50); });
            start.countDown();
            assertEquals(1, one.get(5, TimeUnit.SECONDS).queuedTasks().size() + two.get(5, TimeUnit.SECONDS).queuedTasks().size());
        }
        assertEquals(1, h.queueService.advisorQuotaUsed(LocalDateTime.now()));
        AnalysisTaskDto reserved = h.queueService.listActiveTasks().getFirst();
        h.queueService.cancelTask(reserved.getId());
        assertEquals(0, h.queueService.advisorQuotaUsed(LocalDateTime.now()), "尚未发出模型请求的取消释放席位");

        var replacement = h.queueService.enqueueAdvisorJobs(List.of(1L, 2L), 1, 50).queuedTasks().getFirst();
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> { throw new IllegalStateException("模拟模型失败"); });
        assertTrue(h.queueService.processNextQueuedTaskOnce());
        assertEquals(JobAnalysisQueueService.STATUS_FAILED, h.taskMapper.selectById(replacement.getId()).getStatus());
        assertEquals(1, h.queueService.advisorQuotaUsed(LocalDateTime.now()));
        assertTrue(h.queueService.enqueueAdvisorJobs(List.of(2L), 1, 50).queuedTasks().isEmpty());

        h.queueService.retryTask(replacement.getId());
        h.queueService.cancelTask(replacement.getId());
        assertEquals(1, h.queueService.advisorQuotaUsed(LocalDateTime.now()), "重试后取消不能抹掉当日已尝试记录");
    }

    @Test
    void failedAnalysisTasksExposeSanitizedReasonsWithoutLeakingSecrets() throws Exception {
        TestHarness h = createHarness("analysis_failure_reasons.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);
        BossJobDataEntity job1 = sampleJob(101L, "enc101", "hr1", "甲司", "产品经理", "20K");
        BossJobDataEntity job2 = sampleJob(102L, "enc102", "hr2", "乙司", "运营专家", "18K");
        when(h.bossService.getBossJobById(101L)).thenReturn(job1);
        when(h.bossService.getBossJobById(102L)).thenReturn(job2);

        var t1 = h.queueService.enqueueBossJobs(List.of(101L), false).queuedTasks().getFirst();
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            throw new IllegalStateException("HTTP 401 Unauthorized from https://api.secret.test/v1 Bearer sk-secret123456");
        });
        assertTrue(h.queueService.processNextQueuedTaskOnce());
        AnalysisTaskDto dto1 = JobAnalysisQueueService.toDto(h.taskMapper.selectById(t1.getId()));
        assertEquals(JobAnalysisQueueService.STATUS_FAILED, dto1.getStatus());
        assertEquals("AI 接口密钥无效或无权限，请检查 API Key", dto1.getErrorMessage());
        assertFalse(dto1.getErrorMessage().contains("sk-"));
        assertFalse(dto1.getErrorMessage().contains("secret.test"));

        var t2 = h.queueService.enqueueBossJobs(List.of(102L), false).queuedTasks().getFirst();
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            throw new IllegalStateException("上游接口返回状态码 429: rate_limit_exceeded");
        });
        assertTrue(h.queueService.processNextQueuedTaskOnce());
        AnalysisTaskDto dto2 = JobAnalysisQueueService.toDto(h.taskMapper.selectById(t2.getId()));
        assertEquals("AI 接口限流或余额不足，请稍后重试或检查账户额度", dto2.getErrorMessage());

        // 历史库里残留的原始堆栈/密钥文本在 DTO 层必须兜底脱敏，而重启恢复文案应完整保留
        JobAnalysisTaskEntity dirty = new JobAnalysisTaskEntity();
        dirty.setStatus(JobAnalysisQueueService.STATUS_FAILED);
        dirty.setErrorMessage("java.lang.RuntimeException: key=sk-leak999999");
        assertEquals("研判未完成，请检查模型配置或稍后重试", JobAnalysisQueueService.toDto(dirty).getErrorMessage());

        JobAnalysisTaskEntity restarted = new JobAnalysisTaskEntity();
        restarted.setStatus(JobAnalysisQueueService.STATUS_FAILED);
        restarted.setErrorMessage("服务重启中断，请点击重试");
        assertEquals("服务重启中断，请点击重试", JobAnalysisQueueService.toDto(restarted).getErrorMessage());
    }

    @Test
    void customGreetingTakesPrecedenceAndSkipsRuntimeAiCall() {
        AtomicBoolean runtimeAiCalled = new AtomicBoolean(false);
        Boss.DeliveryGreetingDecision custom = Boss.resolveDeliveryGreeting(
                false,
                null,
                "  您好，我在 LLM Agent 方向有 3 年落地经验，期待交流！  ",
                true,
                () -> {
                    runtimeAiCalled.set(true);
                    return new Boss.AiMessageDecision(false, "runtime ai msg");
                },
                "默认招呼语"
        );
        assertFalse(custom.skipCurrentJob());
        assertTrue(custom.usedCustomGreeting());
        assertEquals("您好，我在 LLM Agent 方向有 3 年落地经验，期待交流！", custom.message());
        assertFalse(runtimeAiCalled.get(), "传入定制开场白后必须跳过运行时二次调 AI");

        // 未传定制开场白时保持原有列表打招呼逻辑（走运行时 AI 或默认招呼语）
        Boss.DeliveryGreetingDecision normalAi = Boss.resolveDeliveryGreeting(
                false,
                null,
                null,
                true,
                () -> {
                    runtimeAiCalled.set(true);
                    return new Boss.AiMessageDecision(false, "runtime ai msg");
                },
                "默认招呼语"
        );
        assertFalse(normalAi.usedCustomGreeting());
        assertEquals("runtime ai msg", normalAi.message());
        assertTrue(runtimeAiCalled.get());

        // 重复沟通未传定制开场白时沿用 repeatMessage
        Boss.DeliveryGreetingDecision repeat = Boss.resolveDeliveryGreeting(
                true,
                "再次打扰一下",
                "   ",
                true,
                () -> new Boss.AiMessageDecision(false, "should not run"),
                "默认招呼语"
        );
        assertFalse(repeat.usedCustomGreeting());
        assertEquals("再次打扰一下", repeat.message());

        // 重复沟通时若用户在确认框提供了定制跟进消息，优先直发确认文本（忽略随机话术库与二次 AI）
        Boss.DeliveryGreetingDecision repeatCustom = Boss.resolveDeliveryGreeting(
                true,
                "再次打扰一下",
                "您好，之前沟通的岗位我依然很感兴趣，附上最新项目经历供参考！",
                true,
                () -> new Boss.AiMessageDecision(false, "should not run"),
                "默认招呼语"
        );
        assertTrue(repeatCustom.usedCustomGreeting());
        assertEquals("您好，之前沟通的岗位我依然很感兴趣，附上最新项目经历供参考！", repeatCustom.message());

        // 单次手动确认覆盖项优先级高于平台配置默认值
        assertTrue(Boss.resolveEffectiveFlag(Boolean.TRUE, Boolean.FALSE));
        assertFalse(Boss.resolveEffectiveFlag(Boolean.FALSE, Boolean.TRUE));
        assertTrue(Boss.resolveEffectiveFlag(null, Boolean.TRUE));
        assertFalse(Boss.resolveEffectiveFlag(null, Boolean.FALSE));
        assertFalse(Boss.resolveEffectiveFlag(null, null));

        // 验证打招呼 AI 拒绝判定逻辑（用于试跑预览与实际投递同源一致）
        assertTrue(Boss.isAiRejectResponse("false"));
        assertTrue(Boss.isAiRejectResponse("  `FALSE`。 "));
        assertFalse(Boss.isAiRejectResponse("您好，这个岗位不会是 false 匹配，我对贵司非常感兴趣！"));
    }

    @Test
    void searchKeywordsMergeDedupAndSourceKeywordFiltering() {
        String merged1 = BossService.mergeSearchKeywordsJson(null, "AI应用");
        assertEquals("[\"AI应用\"]", merged1);

        String merged2 = BossService.mergeSearchKeywordsJson(merged1, "  ai应用 ");
        assertEquals("[\"AI应用\"]", merged2, "大小写不敏感去重并保留首次大小写");

        String merged3 = BossService.mergeSearchKeywordsJson(merged2, "Agent开发");
        assertEquals(List.of("AI应用", "Agent开发"), BossService.parseSearchKeywords(merged3));

        BossJobDataEntity jobA = new BossJobDataEntity();
        jobA.setId(1L);
        jobA.setSearchKeywords(merged3);

        BossJobDataEntity jobB = new BossJobDataEntity();
        jobB.setId(2L);
        jobB.setSearchKeywords(null);

        assertTrue(BossService.matchesSourceKeyword(jobA, null));
        assertTrue(BossService.matchesSourceKeyword(jobA, "ai应用"));
        assertTrue(BossService.matchesSourceKeyword(jobA, "Agent开发"));
        assertFalse(BossService.matchesSourceKeyword(jobA, "Java"));
        assertFalse(BossService.matchesSourceKeyword(jobA, BossService.UNTAGGED_SOURCE_KEYWORD_LABEL));

        assertTrue(BossService.matchesSourceKeyword(jobB, BossService.UNTAGGED_SOURCE_KEYWORD));
        assertTrue(BossService.matchesSourceKeyword(jobB, BossService.UNTAGGED_SOURCE_KEYWORD_LABEL));
        assertFalse(BossService.matchesSourceKeyword(jobB, "AI应用"));

        var counts = BossRecommendationService.buildSourceKeywordCounts(List.of(jobA, jobB));
        assertEquals(3, counts.size());
        assertEquals(BossService.UNTAGGED_SOURCE_KEYWORD_LABEL, counts.get(2).getName());
        assertEquals(1, counts.get(2).getCount());
    }

    @Test
    void savingGlobalPreferenceAutoSyncsNonOverriddenBossFiltersAndPreservesOverrides(@TempDir Path dir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dir.resolve("pref-cascade.db"));
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT,
                        encrypt_user_id TEXT,
                        company_name TEXT,
                        job_name TEXT,
                        salary TEXT,
                        location TEXT,
                        delivery_status TEXT,
                        recruitment_status TEXT,
                        hr_active_status TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
        }
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        cfg.addMapper(com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper.class);
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSession = new SqlSessionTemplate(sessionFactory);
        var profileMapper = sqlSession.getMapper(com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper.class);

        // 模拟 Boss 当前配置：关键词与旧全局一致（跟随全局），工作经验被 Boss 单独覆写
        com.zeqi.application.entity.BossConfigEntity bossCfg = new com.zeqi.application.entity.BossConfigEntity();
        bossCfg.setKeywords("[\"ai\",\"ai视频图片\"]");
        bossCfg.setCityCode("南宁");
        bossCfg.setJobType("全职");
        bossCfg.setExperience("[1-3年, 3-5年]"); // 单独覆写（旧全局为不限）
        bossCfg.setDegree("[不限]");
        bossCfg.setIndustry("[互联网/AI]");
        bossCfg.setScale("[不限]");
        bossCfg.setStage("[不限]");
        bossCfg.setFilterDeadHr(1);

        BossService mockBoss = mock(BossService.class);
        when(mockBoss.getFirstConfig()).thenReturn(bossCfg);
        when(mockBoss.normalizeCityToName(any())).thenAnswer(inv -> {
            String raw = inv.getArgument(0);
            return raw == null ? null : raw.trim();
        });
        when(mockBoss.toBracketListString(any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> list = inv.getArgument(0);
            return "[" + String.join(", ", list) + "]";
        });
        org.mockito.ArgumentCaptor<com.zeqi.application.entity.BossConfigEntity> patchCaptor =
                org.mockito.ArgumentCaptor.forClass(com.zeqi.application.entity.BossConfigEntity.class);
        when(mockBoss.saveOrUpdateFirstSelective(patchCaptor.capture())).thenAnswer(inv -> bossCfg);

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, mockBoss);

        // 1. 先保存旧全局偏好（关键词 = [ai, ai视频图片]，经验 = 空/不限，行业 = [互联网/AI]）
        PreferenceProfileDto oldProfile = profileService.getOrCreateActiveProfile();
        oldProfile.setTargetRoles(List.of("ai", "ai视频图片"));
        oldProfile.setHomeCity("南宁");
        oldProfile.setJobType("全职");
        oldProfile.setPreferredExperiences(List.of());
        oldProfile.setPreferredIndustries(List.of("互联网/AI"));
        oldProfile.setFilterDeadHr(true);
        profileService.saveProfile(oldProfile);

        // 重置 mock 记录，聚焦第二次全局修改的联动行为
        reset(mockBoss);
        when(mockBoss.getFirstConfig()).thenReturn(bossCfg);
        when(mockBoss.normalizeCityToName(any())).thenAnswer(inv -> {
            String raw = inv.getArgument(0);
            return raw == null ? null : raw.trim();
        });
        when(mockBoss.toBracketListString(any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> list = inv.getArgument(0);
            return "[" + String.join(", ", list) + "]";
        });
        when(mockBoss.saveOrUpdateFirstSelective(patchCaptor.capture())).thenAnswer(inv -> bossCfg);

        // 2. 用户修改全局偏好：关键词删成 [ai]，经验改成 [3-5年]，行业改成 [互联网/AI, 电子商务]
        PreferenceProfileDto newProfile = profileService.getOrCreateActiveProfile();
        newProfile.setTargetRoles(List.of("ai"));
        newProfile.setPreferredExperiences(List.of("3-5年"));
        newProfile.setPreferredIndustries(List.of("互联网/AI", "电子商务"));

        PreferenceProfileService.SaveProfileOutcome outcome = profileService.saveProfile(newProfile);

        // 关键词 & 行业 原本与旧全局一致 -> 必须自动联动更新到 Boss；
        // 工作经验 原本已在 Boss 单独覆写为 [1-3年, 3-5年] -> 必须保留覆写不被覆盖！
        assertTrue(outcome.bossSyncedFields().contains("搜索关键词"), "未覆写的关键词必须随全局自动同步");
        assertTrue(outcome.bossSyncedFields().contains("公司行业"), "未覆写的行业必须随全局自动同步");
        assertTrue(outcome.bossPreservedOverrides().contains("工作经验"), "已在 Boss 单独覆写的工作经验必须保留");

        com.zeqi.application.entity.BossConfigEntity appliedPatch = patchCaptor.getValue();
        assertEquals("[\"ai\"]", appliedPatch.getKeywords());
        assertEquals("[互联网/AI, 电子商务]", appliedPatch.getIndustry());
        assertNull(appliedPatch.getExperience(), "单独覆写的字段绝不能出现在同步补丁里");
    }

    private record TestHarness(
            JobEvaluationMapper evaluationMapper,
            JobAnalysisTaskMapper taskMapper,
            CompanyResearchCacheMapper cacheMapper,
            JobApplicationTrackerMapper trackerMapper,
            BossService bossService,
            ConfigService configService,
            PreferenceProfileService profileService,
            PreferenceProfileDto profile,
            WebSearchService webSearchService,
            CompanyResearchService companyResearchService,
            AiDeepAnalysisService aiDeepService,
            JobAnalysisQueueService queueService,
            ApplicationTrackerService trackerService,
            UserResumeService resumeService
    ) {}

    private TestHarness createHarness(String dbName, String searchProvider, String searchApiKey) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve(dbName));
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT,
                        encrypt_user_id TEXT,
                        company_name TEXT,
                        job_name TEXT,
                        salary TEXT,
                        location TEXT,
                        delivery_status TEXT,
                        recruitment_status TEXT,
                        hr_active_status TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
        }
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        cfg.addMapper(JobEvaluationMapper.class);
        cfg.addMapper(JobAnalysisTaskMapper.class);
        cfg.addMapper(CompanyResearchCacheMapper.class);
        cfg.addMapper(JobApplicationTrackerMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSession = new SqlSessionTemplate(sessionFactory);

        JobEvaluationMapper evalMapper = sqlSession.getMapper(JobEvaluationMapper.class);
        JobAnalysisTaskMapper taskMapper = sqlSession.getMapper(JobAnalysisTaskMapper.class);
        CompanyResearchCacheMapper cacheMapper = sqlSession.getMapper(CompanyResearchCacheMapper.class);
        JobApplicationTrackerMapper trackerMapper = sqlSession.getMapper(JobApplicationTrackerMapper.class);

        BossService bossService = mock(BossService.class);
        when(bossService.getBlackCompanies()).thenReturn(Collections.emptySet());
        when(bossService.getBlackJobs()).thenReturn(Collections.emptySet());
        when(bossService.getBlackRecruiters()).thenReturn(Collections.emptySet());

        ConfigService configService = mock(ConfigService.class);
        when(configService.getConfigValue("BASE_URL")).thenReturn("http://127.0.0.1:45501/v1");
        when(configService.getConfigValue("API_KEY")).thenReturn("agt_codex_test");
        when(configService.getConfigValue("MODEL")).thenReturn("gpt-5-codex");
        when(configService.getConfigValue(WebSearchService.CONFIG_KEY_PROVIDER)).thenReturn(searchProvider);
        when(configService.getConfigValue(WebSearchService.CONFIG_KEY_API_KEY)).thenReturn(searchApiKey);

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .id(1L)
                .profileInputHash("hash-v1")
                .scoringRevision(1L)
                .homeCity("南宁")
                .targetRoles(List.of("AI产品经理", "Java架构师"))
                .coreSkills(List.of("AI", "Java", "Agent"))
                .expectedSalaryMinK(12)
                .expectedSalaryMaxK(25)
                .resumeText("8年研发与AI产品落地经验，联系电话 13912345678，邮箱 dev@example.com")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .dimensionStars(ScoringModels.defaultPresets().get(0).getStars())
                .build();

        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        when(profileService.getOrCreateActiveProfile()).thenReturn(profile);

        WebSearchService webSearchService = new WebSearchService(configService);
        CompanyResearchService companyResearchService = new CompanyResearchService(cacheMapper, evalMapper, webSearchService);
        AiDeepAnalysisService aiDeepService = new AiDeepAnalysisService(
                null, configService, bossService, profileService, evalMapper, companyResearchService, webSearchService
        );
        JobAnalysisQueueService queueService = new JobAnalysisQueueService(
                taskMapper, bossService, companyResearchService, aiDeepService
        );
        ApplicationTrackerService trackerService = new ApplicationTrackerService(trackerMapper, bossService, evalMapper);
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(ds);
        ReflectionTestUtils.setField(aiDeepService, "transactionManager", transactionManager);
        ReflectionTestUtils.setField(aiDeepService, "applicationTrackerService", trackerService);
        ReflectionTestUtils.setField(queueService, "transactionManager", transactionManager);
        ReflectionTestUtils.setField(companyResearchService, "transactionManager", transactionManager);
        ReflectionTestUtils.setField(trackerService, "transactionManager", transactionManager);

        ZeQiRuntimeProperties runtime = new ZeQiRuntimeProperties();
        runtime.setDataDir(tempDir.resolve(dbName + "-data").toString());
        var resumeService = new UserResumeService(sqlSession.getMapper(UserResumeMapper.class), null,
                new ResumeDocumentExtractor(), new ResumeParserService(null, null), runtime);
        ReflectionTestUtils.setField(resumeService, "transactionManager", transactionManager);
        ReflectionTestUtils.setField(resumeService, "bossService", bossService);
        return new TestHarness(
                evalMapper, taskMapper, cacheMapper, trackerMapper, bossService, configService,
                profileService, profile, webSearchService, companyResearchService, aiDeepService, queueService, trackerService, resumeService
        );
    }

    @Test
    void stage1MarketBenchmarkAndStage2InterviewPrepPersistCacheAndSurviveReeval() throws Exception {
        TestHarness h = createHarness("stage1_stage2_advisor.db", WebSearchService.PROVIDER_NONE, "");

        BossJobDataEntity target = sampleJob(301L, "e301", "u301", "桂数智联科技", "AI 应用开发工程师", "12-18K");
        target.setSearchKeywords("[\"ai\"]");
        BossJobDataEntity peer1 = sampleJob(302L, "e302", "u302", "本地公司A", "AI工程师", "6-8K");
        peer1.setSearchKeywords("[\"ai\"]");
        BossJobDataEntity peer2 = sampleJob(303L, "e303", "u303", "本地公司B", "AI应用", "8-10K");
        peer2.setSearchKeywords("[\"ai\"]");
        BossJobDataEntity peer3 = sampleJob(304L, "e304", "u304", "本地公司C", "AI开发", "9-11K");
        peer3.setSearchKeywords("[\"ai\"]");
        BossJobDataEntity peer4 = sampleJob(305L, "e305", "u305", "本地公司D", "大模型工程师", "10-12K");
        peer4.setSearchKeywords("[\"ai\"]");
        List<BossJobDataEntity> market = List.of(target, peer1, peer2, peer3, peer4);
        when(h.bossService.getBossJobById(301L)).thenReturn(target);
        when(h.bossService.listAllBossJobs()).thenReturn(market);

        // 先写入一条 P2 规则初筛（72.0 分），验证 Stage 1 会带入初筛并计算纠偏差值
        JobEvaluationEntity pre = new JobEvaluationEntity();
        pre.setPlatform(ScoringModels.PLATFORM_BOSS);
        pre.setSourceRowId(301L);
        pre.setJobKey(BossService.buildBossJobKey(target));
        pre.setCompanyName(target.getCompanyName());
        pre.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        pre.setTotalScore(72.0);
        pre.setGrade("A");
        pre.setVetoTriggered(0);
        pre.setRecommendReasonsJson("[\"薪资符合预期\"]");
        h.evaluationMapper.insert(pre);

        AtomicInteger stage1Calls = new AtomicInteger(0);
        AtomicInteger stage2Calls = new AtomicInteger(0);
        h.aiDeepService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            if (sys.contains("Stage 2")) {
                stage2Calls.incrementAndGet();
                assertTrue(user.contains("桂数智联科技"));
                assertFalse(user.contains("13912345678"), "Stage 2 简历外发同样必须已脱敏");
                return new AiService.AiChatResult("""
                        {
                          "openingPitch": "我有8年后端与AI工程落地经验，非常契合贵司Agent与私有化部署诉求。",
                          "predictedQuestions": [
                            { "category": "核心技术", "question": "RAG与Agent出现幻觉怎么治理？", "whyAsked": "验证生产落地深度", "answerStrategy": "从结构化校验、检索重排与熔断回退三层作答" }
                          ],
                          "starScripts": [
                            { "title": "高可用AI编排落地", "targetCompetency": "工程化落地", "situation": "早期Demo不稳定", "task": "搭建高可用流水线", "action": "队列+规则AI双轨分流", "resultGuide": "（面试前填入你的真实数据：可用率与耗时）", "avoidPitfall": "不要只谈调API" }
                          ],
                          "weaknessDefenses": [
                            { "weakness": "未写LangGraph", "likelyFollowUp": "没用过这个框架怎么上手？", "defenseScript": "底层状态机与编排机制相通，一周可切换" }
                          ],
                          "reverseQuestions": [
                            { "category": "业务真实性", "question": "目前是否有付费标杆客户在跑？", "purpose": "核实项目资金" }
                          ],
                          "salaryNegotiationScript": "结合本地前15%水位与8年经验，首轮锚定15-17K，底线不低于14K。"
                        }
                        """, "gpt-5-codex", "http://127.0.0.1:45501/v1/responses", 400, 350, 750, 900L);
            }
            stage1Calls.incrementAndGet();
            assertTrue(user.contains("本地市场挂牌薪资参照"), "Stage 1 必须把本地 P25/P50/P75 市场水位喂给 AI");
            assertTrue(user.contains("72.0 分"), "Stage 1 必须把 P2 规则初筛基线喂给 AI");
            return new AiService.AiChatResult("""
                    {
                      "actionVerdict": "GO",
                      "jobArchetype": "真实 AI 应用落地工程师",
                      "executiveVerdict": "南宁高薪真自研 AI 岗，建议优先投递。",
                      "scoreDeltaReason": "AI 精读 JD 后发现核心栈高度吻合，上调评分。",
                      "dimensions": {
                        "role_skill_fit": { "status": "SCORED", "score": 92, "confidence": "HIGH", "reason": "高度契合" },
                        "personal_growth_fit": { "status": "SCORED", "score": 85, "confidence": "HIGH", "reason": "履历增值明显" },
                        "salary_fit": { "status": "SCORED", "score": 88, "confidence": "HIGH", "reason": "高于本地P75" },
                        "location_fit": { "status": "SCORED", "score": 95, "confidence": "HIGH", "reason": "同城青秀区" },
                        "welfare_fit": { "status": "SCORED", "score": 80, "confidence": "MEDIUM", "reason": "双休五险一金" },
                        "role_coreness": { "status": "SCORED", "score": 86, "confidence": "HIGH", "reason": "核心编制" },
                        "company_stability": { "status": "SCORED", "score": 82, "confidence": "MEDIUM", "reason": "B轮百人规模" },
                        "job_freshness": { "status": "SCORED", "score": 90, "confidence": "HIGH", "reason": "HR刚刚活跃" },
                        "project_funding": { "status": "UNKNOWN", "score": null, "confidence": "UNKNOWN", "reason": "待查证" },
                        "industry_outlook": { "status": "UNKNOWN", "score": null, "confidence": "UNKNOWN", "reason": "待查证" }
                      },
                      "riskPenalty": 0,
                      "recommendReasons": ["高于本地P75", "真自研AI岗"],
                      "entryAngles": [
                        { "jdNeed": "Agent 生产稳定落地", "cvProof": "8年研发与AI产品落地经验", "pitchAngle": "强调工程确定性" }
                      ],
                      "gapMitigations": ["提前准备 LangGraph 对比思路"],
                      "negotiationAnchor": "首轮预期 15-17K",
                      "signals": { "vacancyDiagnosis": "新出热岗", "companyMatrixDiagnosis": "研发核心" },
                      "pros": ["薪资高出本地中位数"],
                      "cons": ["外部舆情待核实"],
                      "redFlags": [],
                      "evidences": [],
                      "interviewQuestions": [
                        { "category": "业务真实性", "question": "项目是否有付费客户？", "purpose": "核实落地" }
                      ],
                      "tailoredGreeting": "您好，我有8年研发与AI落地经验，很匹配贵司岗位，期待交流！"
                    }
                    """, "gpt-5-codex", "http://127.0.0.1:45501/v1/responses", 500, 420, 920, 1100L);
        });

        // 1. 执行 Stage 1
        h.aiDeepService.analyzeBossJob(target, null);
        AiDeepReportDto report = h.aiDeepService.getAiReportForBossJob(301L, null);
        assertTrue(report.isEvaluated());
        assertEquals(Phase3Models.VERDICT_GO, report.getSignals().getActionVerdict());
        assertEquals("真实 AI 应用落地工程师", report.getSignals().getJobArchetype());
        assertNotNull(report.getSignals().getMarketBenchmark());
        assertEquals(5, report.getSignals().getMarketBenchmark().getSampleCount());
        assertEquals(15.0, report.getSignals().getMarketBenchmark().getJobMedianK());
        assertEquals(72.0, report.getSignals().getPreScreenScore());
        assertTrue(report.getSignals().getScoreDelta() > 10.0);
        assertEquals(1, report.getSignals().getEntryAngles().size());
        assertNotNull(report.getPreScreenSummary(), "AI 报告应附带 P2 初筛摘要供 10 维雷达图叠加对照");
        assertNull(report.getInterviewPrep(), "两段式设计：Stage 1 完成后 Stage 2 应保持按需未生成状态");

        // 2. 按需触发 Stage 2 生成并验证持久化与二次命中缓存
        InterviewPrepPackDto prep1 = h.aiDeepService.generateInterviewPrepForBossJob(301L, false);
        assertNotNull(prep1);
        assertEquals(1, stage2Calls.get());
        assertEquals(1, prep1.getPredictedQuestions().size());
        assertEquals(1, prep1.getStarScripts().size());
        assertTrue(prep1.getMarkdownBrief().contains("桂数智联科技"));

        InterviewPrepPackDto prepCached = h.aiDeepService.generateInterviewPrepForBossJob(301L, false);
        assertEquals(1, stage2Calls.get(), "force=false 再次读取 Stage 2 必须命中数据库缓存，零重复消耗 Token");
        assertEquals(prep1.getOpeningPitch(), prepCached.getOpeningPitch());

        // 3. 重跑 Stage 1 不应误删已保存的 Stage 2 面试腹稿
        h.aiDeepService.analyzeBossJob(target, null);
        assertEquals(2, stage1Calls.get());
        AiDeepReportDto afterReeval = h.aiDeepService.getAiReportForBossJob(301L, null);
        assertNotNull(afterReeval.getInterviewPrep(), "重跑 Stage 1 必须保留既有 Stage 2 面试腹稿");
    }

    @Test
    void nativeLlmWebSearchExtractsCitationsAndFallsBackSafelyWhenUnsupported() throws Exception {
        // 1. 验证 OpenAI Responses API url_citation 解析
        JSONObject responsesWithCitations = new JSONObject("""
                {
                  "id": "resp_ws_1",
                  "model": "gpt-5",
                  "output": [
                    { "type": "web_search_call", "status": "completed" },
                    {
                      "type": "message",
                      "content": [
                        {
                          "type": "output_text",
                          "text": "{\\"businessSummary\\":\\"企业AI服务\\"}",
                          "annotations": [
                            { "type": "url_citation", "url": "https://www.zhihu.com/question/12345", "title": "知乎评价" },
                            { "type": "url_citation", "url": "https://www.zhihu.com/question/12345", "title": "重复链接应去重" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """);
        var citations = AiService.extractWebCitations(responsesWithCitations);
        assertEquals(1, citations.size());
        assertEquals("https://www.zhihu.com/question/12345", citations.get(0).url());
        assertEquals("知乎评价", citations.get(0).title());

        // 2. 当模型网关不支持 web_search（webSearchApplied=false）时，CompanyResearchService 优雅降级为纯本地模式
        TestHarness h = createHarness("native_ws_fallback.db", WebSearchService.PROVIDER_LLM_NATIVE, "");
        AiService mockAi = mock(AiService.class);
        when(mockAi.sendWebSearchCompletion(anyString(), anyString(), anyInt()))
                .thenReturn(new AiService.AiChatResult("", "gpt-5", "http://127.0.0.1:45501/v1/responses",
                        -1, -1, -1, 50L, null, false, List.of()));
        h.companyResearchService.setAiServiceForTesting(mockAi);

        CompanyResearchService.CompanyResearchContext ctx =
                h.companyResearchService.getOrResearchCompany("南宁某某有限责任公司", "人工智能", "南宁", false);
        assertFalse(ctx.webSearchEnabled(), "网关不支持 web_search 时必须降级为 webSearchEnabled=false 触发防幻觉护栏");
        assertTrue(ctx.warnings().stream().anyMatch(w -> w.contains("降级")));

        when(mockAi.sendWebSearchCompletion(anyString(), anyString(), anyInt()))
                .thenReturn(new AiService.AiChatResult("检索已执行", "gpt-5", "local",
                        0, 0, 0, 5L, null, true, List.of()));
        CompanyResearchService.RefreshResult emptySearch = h.companyResearchService.refreshCompanyResearch(
                "南宁某某有限责任公司", "人工智能", "南宁");
        assertFalse(emptySearch.refreshed());
        assertFalse(emptySearch.context().webSearchEnabled());
        assertEquals(0L, h.cacheMapper.selectCount(null));
    }

    @Test
    void nativeSearchProbeUsesDraftConfigurationAndRequiresCitations() throws Exception {
        TestHarness h = createHarness("native_probe.db", WebSearchService.PROVIDER_NONE, "");
        AiService mockAi = mock(AiService.class);
        h.webSearchService.setAiServiceForTesting(mockAi);
        var draft = new WebSearchService.NativeSearchConfig("http://localhost:4545/v1", "draft-key", "draft-model", "", "low");
        when(mockAi.sendWebSearchCompletionWithConfig(eq(draft.baseUrl()), eq(draft.apiKey()), eq(draft.model()),
                eq(draft.proxy()), eq(draft.reasoningEffort()), anyString(), anyString(), anyInt()))
                .thenReturn(new AiService.AiChatResult("检索已执行", draft.model(), "local", 0, 0, 0, 5L, null, true, List.of()));

        Map<String, Object> result = h.webSearchService.testSearch(WebSearchService.PROVIDER_LLM_NATIVE, null, draft);
        assertEquals(false, result.get("success"));
        assertTrue(result.get("message").toString().contains("0 条有效网页引用"));
        verify(mockAi, never()).sendWebSearchCompletion(anyString(), anyString(), anyInt());
    }

    @Test
    void nativeAndStageOneRiskHintsCannotBorrowAnUnrelatedLinkOrRewriteEvidence() throws Exception {
        TestHarness h = createHarness("citation_provenance.db", WebSearchService.PROVIDER_LLM_NATIVE, "");
        BossJobDataEntity job = sampleJob(301L, "e301", "hr", "星海", "应用研发", "18-22K");
        when(h.bossService.getBossJobById(301L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));
        AiService nativeSearch = mock(AiService.class);
        h.companyResearchService.setAiServiceForTesting(nativeSearch);
        when(nativeSearch.sendWebSearchCompletion(anyString(), anyString(), anyInt())).thenReturn(new AiService.AiChatResult(
                """
                {"businessSummary":"企业软件",
                 "riskHints":[{"severity":"HIGH","title":"欠薪线索","detail":"待核实",
                   "sourceUrl":"https://example.com/about","sourceQuote":"星海公司有欠薪争议"}]}
                """, "test", "local", 0, 0, 0, 1, null, true,
                List.of(new AiService.WebCitation("星海官网", "https://example.com/about", "星海公司提供企业软件"),
                        new AiService.WebCitation("行业报告", "https://example.org/report", "其他企业存在欠薪"))));
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            JSONObject answer = new JSONObject(stageOneResponse("您好").content());
            answer.put("actionVerdict", Phase3Models.VERDICT_GO);
            answer.put("redFlags", new org.json.JSONArray("""
                    [{"severity":"HIGH","title":"另一条风险","sourceUrl":"https://example.com/about","sourceQuote":"公司被执行"}]
                    """));
            answer.put("evidences", new org.json.JSONArray("""
                    [{"url":"https://example.com/about","title":"假标题","publishedDate":"2026-11-20","snippet":"假摘录"}]
                    """));
            return stubAnswer(answer.toString());
        });

        h.aiDeepService.analyzeBossJob(job, null);
        var report = h.aiDeepService.getAiReportForBossJob(job.getId(), null);
        assertEquals(2, report.getRedFlags().size(), "行业报告中的其他公司风险不能变成目标公司的线索");
        assertTrue(report.getRedFlags().stream().noneMatch(r -> r.isVerified() || r.getSourceUrl() != null));
        assertEquals(Phase3Models.VERDICT_GO, report.getSignals().getActionVerdict());
        var evidence = report.getEvidences().stream().filter(e -> "https://example.com/about".equals(e.getUrl())).findFirst().orElseThrow();
        assertEquals("星海官网", evidence.getTitle());
        assertEquals("星海公司提供企业软件", evidence.getSnippet());
        assertEquals("", evidence.getPublishedDate());
    }

    @Test
    void companyCacheSeparatesCitiesAndIndustriesAndOnlyMarksMatchingReports() throws Exception {
        TestHarness h = createHarness("company_scope.db", WebSearchService.PROVIDER_BOCHA, "fixture-search");
        BossJobDataEntity south = sampleJob(301L, "south", "hr", "同名科技", "后端", "18-22K");
        BossJobDataEntity north = sampleJob(302L, "north", "hr", "同名科技", "后端", "18-22K");
        south.setLocation("南宁市·青秀区");
        north.setLocation("北京·海淀区");
        when(h.bossService.getBossJobById(301L)).thenReturn(south);
        when(h.bossService.getBossJobById(302L)).thenReturn(north);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(south, north));
        h.webSearchService.setTransportForTesting((provider, key, query, max) ->
                List.of(new WebSearchService.SearchHit("公开资料", "https://example.com/company", query, "", "示例", query)));
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> stageOneResponse("您好"));

        JobEvaluationEntity southReport = h.aiDeepService.analyzeBossJob(south, null);
        JobEvaluationEntity northReport = h.aiDeepService.analyzeBossJob(north, null);
        var otherIndustry = h.companyResearchService.getOrResearchCompany("同名科技", "服装", "南宁", false);
        assertFalse(otherIndustry.fromCache());
        assertEquals(3L, h.cacheMapper.selectCount(null));
        assertNotEquals(southReport.getCompanyResearchKey(), northReport.getCompanyResearchKey());

        var refreshed = h.companyResearchService.refreshCompanyResearch("同名科技", south.getIndustry(), "南宁·青秀区·某园区");
        assertEquals(2, refreshed.context().cacheVersion());
        assertEquals(1, refreshed.staleReportsMarked());
        assertTrue(h.aiDeepService.getAiReportForBossJob(301L, null).isCompanyCacheStale());
        assertFalse(h.aiDeepService.getAiReportForBossJob(302L, null).isCompanyCacheStale());
        assertEquals(0, h.evaluationMapper.selectById(northReport.getId()).getStaleFlag());
    }

    @Test
    void invalidAndStaleStageOneRepliesKeepThePreviousReport() throws Exception {
        TestHarness h = createHarness("stage_one_rejected.db", WebSearchService.PROVIDER_BOCHA, "fixture-search");
        BossJobDataEntity job = sampleJob(301L, "job", "hr", "研判科技", "Java 应用研发", "18-22K");
        when(h.bossService.getBossJobById(301L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));
        h.webSearchService.setTransportForTesting((provider, key, query, max) ->
                List.of(new WebSearchService.SearchHit("机构信息", "https://example.com/company", "示例", "", "示例", query)));
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> stageOneResponse("已有有效报告"));
        JobEvaluationEntity original = h.aiDeepService.analyzeBossJob(job, null);

        AtomicInteger invalidCalls = new AtomicInteger();
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> stubAnswer(invalidCalls.incrementAndGet() == 1
                ? "{\"tailoredGreeting\":\"缺少分数\"}" : "{}"));
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.analyzeBossJob(job, null));
        assertEquals(2, invalidCalls.get());
        assertEquals(original.getTailoredGreeting(), h.evaluationMapper.selectById(original.getId()).getTailoredGreeting());

        var newProfile = PreferenceProfileDto.builder().profileInputHash("new-hash").scoringRevision(2L).build();
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            when(h.profileService.getOrCreateActiveProfile()).thenReturn(newProfile);
            return stageOneResponse("旧画像结果");
        });
        assertTrue(assertThrows(IllegalStateException.class, () -> h.aiDeepService.analyzeBossJob(job, null))
                .getMessage().contains("求职意向已更新"));
        when(h.profileService.getOrCreateActiveProfile()).thenReturn(h.profile);

        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            var fresh = h.companyResearchService.refreshCompanyResearch(job.getCompanyName(), job.getIndustry(), job.getLocation());
            assertEquals(2, fresh.context().cacheVersion());
            return stageOneResponse("旧公司资料结果");
        });
        assertTrue(assertThrows(IllegalStateException.class, () -> h.aiDeepService.analyzeBossJob(job, null))
                .getMessage().contains("公司背调已更新"));
        JobEvaluationEntity saved = h.evaluationMapper.selectById(original.getId());
        assertEquals(original.getAnalyzedAt(), saved.getAnalyzedAt());
        assertEquals(1, saved.getStaleFlag());
    }

    @Test
    void stageTwoRefusesEmptyReplyAndDoesNotWriteOverANewerStageOne() throws Exception {
        TestHarness h = createHarness("stage_two_revision.db", WebSearchService.PROVIDER_NONE, "");
        BossJobDataEntity job = sampleJob(301L, "job", "hr", "备考科技", "Java 应用研发", "18-22K");
        when(h.bossService.getBossJobById(301L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));
        String prep = """
                {"openingPitch":"原备考自我介绍","predictedQuestions":[{"question":"你如何排查超时？","answerStrategy":"按链路拆解延迟"}]}
                """;
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) ->
                s.contains("openingPitch") ? stubAnswer(prep) : stageOneResponse("第一版报告"));
        JobEvaluationEntity original = h.aiDeepService.analyzeBossJob(job, null);
        h.aiDeepService.generateInterviewPrepForBossJob(301L, false);
        String originalPrep = h.evaluationMapper.selectById(original.getId()).getInterviewPrepJson();

        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> stubAnswer("{}"));
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.generateInterviewPrepForBossJob(301L, true));
        assertEquals(originalPrep, h.evaluationMapper.selectById(original.getId()).getInterviewPrepJson());

        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            if (!s.contains("openingPitch")) return stageOneResponse("第二版报告");
            h.aiDeepService.analyzeBossJob(job, null);
            return stubAnswer(prep.replace("原备考", "迟到备考"));
        });
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.generateInterviewPrepForBossJob(301L, true));
        assertEquals(originalPrep, h.evaluationMapper.selectById(original.getId()).getInterviewPrepJson());
        assertTrue(h.aiDeepService.getAiReportForBossJob(301L, null).getInterviewPrep().isStale());
    }

    @Test
    void tiedSalariesUseMidpointAndKeepNativeResearchSummary() throws Exception {
        TestHarness h = createHarness("native_summary_and_salary.db", WebSearchService.PROVIDER_LLM_NATIVE, "");
        BossJobDataEntity job = sampleJob(301L, "e301", "hr", "并列测试公司", "应用工程师", "18-22K");
        BossJobDataEntity same = sampleJob(302L, "e302", "hr", "同行公司甲", "开发", "18-22K");
        BossJobDataEntity sameToo = sampleJob(303L, "e303", "hr", "同行公司乙", "开发", "19-21K");
        BossJobDataEntity ignored = sampleJob(304L, "e304", "hr", "已忽略公司", "开发", "30-40K");
        ignored.setUserIgnored(1);
        when(h.bossService.getBossJobById(301L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job, same, sameToo, ignored));
        AiService mockAi = mock(AiService.class);
        h.companyResearchService.setAiServiceForTesting(mockAi);
        when(mockAi.sendWebSearchCompletion(anyString(), anyString(), anyInt())).thenReturn(new AiService.AiChatResult(
                "{\"businessSummary\":\"企业知识库和问答系统\"}", "test", "local", 0, 0, 0, 5L, null,
                true, List.of(new AiService.WebCitation("企业介绍", "https://example.com/about", ""))));
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            assertTrue(u.contains("企业知识库和问答系统"));
            assertTrue(u.contains("https://example.com/about"));
            return stageOneResponse("您好，想了解应用研发岗位。");
        });
        h.aiDeepService.analyzeBossJob(job, null);
        var benchmark = h.aiDeepService.getAiReportForBossJob(301L, null).getSignals().getMarketBenchmark();
        assertEquals(3, benchmark.getSampleCount());
        assertEquals(0.5, benchmark.getPercentileRank());
        assertTrue(benchmark.getSummary().contains("与样本中位数持平"));
    }

    @Test
    void aiAdvisorPoolSortsByActionVerdictAndRespectsAutoEnqueueDailyLimit() throws Exception {
        TestHarness h = createHarness("advisor_pool_policy.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);

        BossJobDataEntity jGo = sampleJob(401L, "e401", "u401", "优质科技", "AI架构师", "15-22K");
        BossJobDataEntity jSkip = sampleJob(402L, "e402", "u402", "营销教育", "AI课程顾问", "8-20K");
        BossJobDataEntity jUnanalyzedS = sampleJob(403L, "e403", "u403", "新发现S公司", "大模型研发", "16-24K");
        BossJobDataEntity jUnanalyzedA = sampleJob(404L, "e404", "u404", "新发现A公司", "Agent工程师", "12-18K");
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(jGo, jSkip, jUnanalyzedS, jUnanalyzedA));
        when(h.bossService.getBossJobById(403L)).thenReturn(jUnanalyzedS);
        when(h.bossService.getBossJobById(404L)).thenReturn(jUnanalyzedA);

        // 写入 2 条已研判 AI_DEEP（1 条 SKIP 85分故意给高分测试结论排序优先级，1 条 GO 82分）
        JobEvaluationEntity evalSkip = new JobEvaluationEntity();
        evalSkip.setPlatform(ScoringModels.PLATFORM_BOSS);
        evalSkip.setSourceRowId(402L);
        evalSkip.setJobKey(BossService.buildBossJobKey(jSkip));
        evalSkip.setCompanyName(jSkip.getCompanyName());
        evalSkip.setEvalStage(ScoringModels.STAGE_AI_DEEP);
        evalSkip.setTotalScore(55.0);
        evalSkip.setGrade("C");
        evalSkip.setVetoTriggered(0);
        evalSkip.setSignalsJson("{\"actionVerdict\":\"SKIP\",\"jobArchetype\":\"伪AI电销\"}");
        evalSkip.setAnalyzedAt(LocalDateTime.now().minusDays(1));
        h.evaluationMapper.insert(evalSkip);

        JobEvaluationEntity evalGo = new JobEvaluationEntity();
        evalGo.setPlatform(ScoringModels.PLATFORM_BOSS);
        evalGo.setSourceRowId(401L);
        evalGo.setJobKey(BossService.buildBossJobKey(jGo));
        evalGo.setCompanyName(jGo.getCompanyName());
        evalGo.setEvalStage(ScoringModels.STAGE_AI_DEEP);
        evalGo.setTotalScore(86.0);
        evalGo.setGrade("S");
        evalGo.setVetoTriggered(0);
        evalGo.setSignalsJson("{\"actionVerdict\":\"GO\",\"jobArchetype\":\"真自研AI架构\"}");
        evalGo.setAnalyzedAt(LocalDateTime.now().minusDays(1));
        h.evaluationMapper.insert(evalGo);

        // 写入 2 条待分析的 PRE_SCREEN（S 级 88 分 & A 级 76 分）
        JobEvaluationEntity preS = new JobEvaluationEntity();
        preS.setPlatform(ScoringModels.PLATFORM_BOSS);
        preS.setSourceRowId(403L);
        preS.setJobKey(BossService.buildBossJobKey(jUnanalyzedS));
        preS.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        preS.setTotalScore(88.0);
        preS.setGrade("S");
        preS.setVetoTriggered(0);
        h.evaluationMapper.insert(preS);

        JobEvaluationEntity preA = new JobEvaluationEntity();
        preA.setPlatform(ScoringModels.PLATFORM_BOSS);
        preA.setSourceRowId(404L);
        preA.setJobKey(BossService.buildBossJobKey(jUnanalyzedA));
        preA.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        preA.setTotalScore(76.0);
        preA.setGrade("A");
        preA.setVetoTriggered(0);
        h.evaluationMapper.insert(preA);

        when(h.configService.getConfigValue(AiAdvisorService.CFG_AUTO_ENABLED)).thenReturn("1");
        when(h.configService.getConfigValue(AiAdvisorService.CFG_AUTO_GRADES)).thenReturn("S,A");
        when(h.configService.getConfigValue(AiAdvisorService.CFG_DAILY_LIMIT)).thenReturn("1");
        when(h.configService.getConfigValue(AiAdvisorService.CFG_ONLY_UNDELIVERED)).thenReturn("1");

        AiAdvisorService advisorService = new AiAdvisorService(
                h.configService, h.bossService, h.evaluationMapper, h.queueService, h.aiDeepService, h.webSearchService
        );

        Map<String, Object> pool = advisorService.getAdvisorPool();
        @SuppressWarnings("unchecked")
        List<AiAdvisorPoolItemDto> items = (List<AiAdvisorPoolItemDto>) pool.get("items");
        assertEquals(2, items.size());
        assertEquals(401L, items.get(0).getJobId(), "GO 行动结论必须排在 SKIP 前面");
        assertEquals(402L, items.get(1).getJobId());

        AiAdvisorPolicyDto policy = (AiAdvisorPolicyDto) pool.get("policy");
        assertEquals(2, policy.getEligibleUnanalyzedCount());

        when(h.configService.getConfigValue(AiAdvisorService.CFG_AUTO_RULE)).thenReturn("SCORE");
        when(h.configService.getConfigValue(AiAdvisorService.CFG_AUTO_MIN_SCORE)).thenReturn("88");
        assertEquals(List.of(403L), advisorService.getPolicy().getEligibleJobIds());
        assertEquals(0, advisorService.enqueueNewJobsFromScan(List.of(404L)).get("queuedCount"));
        when(h.configService.getConfigValue(AiAdvisorService.CFG_AUTO_RULE)).thenReturn("GRADE");

        // 历史 S 岗分数更高，定时入队仍只能选本轮新发现的 A 岗。
        assertEquals(List.of(403L, 404L), policy.getEligibleJobIds());
        assertEquals(0, advisorService.enqueueNewJobsFromScan(List.of()).get("queuedCount"));
        Map<String, Object> enq = advisorService.enqueueNewJobsFromScan(List.of(404L));
        assertEquals(1, enq.get("queuedCount"));
        List<JobAnalysisTaskEntity> tasks = h.taskMapper.selectList(null);
        assertEquals(1, tasks.size());
        assertEquals(404L, tasks.get(0).getSourceRowId());
        assertEquals(List.of(403L), advisorService.getPolicy().getEligibleJobIds());
        when(h.bossService.getBlackCompanies()).thenReturn(Set.of(jUnanalyzedS.getCompanyName()));
        assertTrue(advisorService.getPolicy().getEligibleJobIds().isEmpty(), "新增黑名单应立即排除尚未重算的 S 岗");
        assertEquals(0, advisorService.enqueueNewJobsFromScan(List.of(403L)).get("queuedCount"));

        // 恢复公司黑名单、改用岗位正文黑名单，验证 AI 参谋候选入池同步拦截正文雷词
        when(h.bossService.getBlackCompanies()).thenReturn(Set.of());
        jUnanalyzedS.setJobDescription("高薪Java后端，入职前需参加招转培实训。");
        when(h.bossService.getBlackJobContents()).thenReturn(Set.of("招转培"));
        assertTrue(advisorService.getPolicy().getEligibleJobIds().isEmpty(), "新增岗位正文黑名单必须立即拦截未重算的 S 岗入池");
        assertEquals(0, advisorService.enqueueNewJobsFromScan(List.of(403L)).get("queuedCount"));

        assertEquals("AUTO", tasks.getFirst().getTaskSource());
        ReflectionTestUtils.setField(h.queueService, "advisor", advisorService);
        when(h.configService.getConfigValue(AiAdvisorService.CFG_AUTO_ENABLED)).thenReturn("0");
        h.aiDeepService.setLlmCallerForTesting((a, b, c, d) -> { throw new AssertionError("关闭后不得调用模型"); });
        assertTrue(h.queueService.processNextQueuedTaskOnce());
        assertEquals("CANCELLED", h.taskMapper.selectById(tasks.getFirst().getId()).getStatus());
        assertEquals(0, h.queueService.advisorQuotaUsed(LocalDateTime.now()));
        assertEquals(List.of(404L), advisorService.getPolicy().getEligibleJobIds(), "取消后仅未命中黑名单的 A 岗重新成为候选");
    }

    @Test
    void aiAdvisorPoolHidesIgnoredAndClosedJobsWithoutDeletingReport() throws Exception {
        TestHarness h = createHarness("advisor_pool_inactive.db", WebSearchService.PROVIDER_NONE, "");
        h.queueService.setAutoDispatchForTesting(false);

        BossJobDataEntity jActive = sampleJob(501L, "e501", "u501", "星河研发", "AI工程架构师", "20-30K");
        BossJobDataEntity jIgnoredSkip = sampleJob(502L, "e502", "u502", "漫剧工坊", "AI漫剧编剧", "15-20K");
        jIgnoredSkip.setUserIgnored(1);
        jIgnoredSkip.setObservationStatus(BossService.OBS_ACTIVE);
        BossJobDataEntity jClosed = sampleJob(503L, "e503", "u503", "已停招公司", "算法工程师", "18-25K");
        jClosed.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(jActive, jIgnoredSkip, jClosed));

        for (Object[] row : new Object[][]{
                {jActive, "GO", 85.0, "S"},
                {jIgnoredSkip, "SKIP", 40.5, "D"},
                {jClosed, "VERIFY", 74.0, "A"}
        }) {
            BossJobDataEntity job = (BossJobDataEntity) row[0];
            JobEvaluationEntity eval = new JobEvaluationEntity();
            eval.setPlatform(ScoringModels.PLATFORM_BOSS);
            eval.setSourceRowId(job.getId());
            eval.setJobKey(BossService.buildBossJobKey(job));
            eval.setCompanyName(job.getCompanyName());
            eval.setEvalStage(ScoringModels.STAGE_AI_DEEP);
            eval.setTotalScore((Double) row[2]);
            eval.setGrade((String) row[3]);
            eval.setVetoTriggered(0);
            eval.setSignalsJson("{\"actionVerdict\":\"" + row[1] + "\"}");
            eval.setAnalyzedAt(LocalDateTime.now());
            h.evaluationMapper.insert(eval);
        }

        // 同时给 jIgnoredSkip 挂高分规则初筛，验证忽略后绝不会被自动入队重烧 Token
        JobEvaluationEntity preHigh = new JobEvaluationEntity();
        preHigh.setPlatform(ScoringModels.PLATFORM_BOSS);
        preHigh.setSourceRowId(502L);
        preHigh.setJobKey(BossService.buildBossJobKey(jIgnoredSkip));
        preHigh.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        preHigh.setTotalScore(86.7);
        preHigh.setGrade("S");
        preHigh.setVetoTriggered(0);
        h.evaluationMapper.insert(preHigh);

        AiAdvisorService advisorService = new AiAdvisorService(
                h.configService, h.bossService, h.evaluationMapper, h.queueService, h.aiDeepService, h.webSearchService
        );

        Map<String, Object> pool = advisorService.getAdvisorPool();
        @SuppressWarnings("unchecked")
        List<AiAdvisorPoolItemDto> activeItems = (List<AiAdvisorPoolItemDto>) pool.get("items");
        @SuppressWarnings("unchecked")
        List<AiAdvisorPoolItemDto> inactiveItems = (List<AiAdvisorPoolItemDto>) pool.get("inactiveItems");
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) pool.get("counts");

        assertEquals(1, activeItems.size());
        assertEquals(501L, activeItems.getFirst().getJobId());
        assertEquals(2, inactiveItems.size());
        assertEquals(1, counts.get("total"));
        assertEquals(1, counts.get("evaluated"));
        assertEquals(0, counts.get("SKIP"));
        assertEquals(2, counts.get("inactive"));

        AiAdvisorPoolItemDto ignoredDto = inactiveItems.stream()
                .filter(it -> Long.valueOf(502L).equals(it.getJobId())).findFirst().orElseThrow();
        AiAdvisorPoolItemDto closedDto = inactiveItems.stream()
                .filter(it -> Long.valueOf(503L).equals(it.getJobId())).findFirst().orElseThrow();
        assertTrue(ignoredDto.isUserIgnored());
        assertTrue(ignoredDto.isRestorable(), "手动忽略的岗位必须允许恢复");
        assertTrue(closedDto.isPlatformClosed());
        assertFalse(closedDto.isRestorable(), "平台已确认停招的岗位不可假复活");
        assertTrue(advisorService.getPolicy().getEligibleJobIds().isEmpty(), "已忽略岗位不得重新进入未分析入队");

        // 恢复手动忽略后，原 AI 报告原样回到活跃池
        jIgnoredSkip.setUserIgnored(0);
        Map<String, Object> restoredPool = advisorService.getAdvisorPool();
        @SuppressWarnings("unchecked")
        List<AiAdvisorPoolItemDto> restoredActive = (List<AiAdvisorPoolItemDto>) restoredPool.get("items");
        assertEquals(2, restoredActive.size());
        assertTrue(restoredActive.stream().anyMatch(it -> Long.valueOf(502L).equals(it.getJobId()) && it.isEvaluated()));
    }

    @Test
    void advisorPoolProtectsSkipsFavoredInOtherTracks() throws Exception {
        TestHarness h = createHarness("advisor_other_track.db", WebSearchService.PROVIDER_NONE, "");
        var aiFavored = sampleJob(501L, "e501", "u501", "甲公司", "应用工程师", "20-30K");
        var ruleFavored = sampleJob(502L, "e502", "u502", "乙公司", "应用工程师", "20-30K");
        var skip = sampleJob(503L, "e503", "u503", "丙公司", "应用工程师", "20-30K");
        var jobs = List.of(aiFavored, ruleFavored, skip);
        var primary = new JobTrackEntity();
        primary.setId(1L);
        primary.setName("方向 A");
        primary.setIsDefault(1);
        var other = new JobTrackEntity();
        other.setId(2L);
        other.setName("方向 B");
        JobTrackMapper trackMapper = mock(JobTrackMapper.class);
        when(trackMapper.selectList(any())).thenReturn(List.of(primary, other));
        when(trackMapper.selectById(1L)).thenReturn(primary);
        when(h.bossService.listAllBossJobs()).thenReturn(jobs);

        for (var job : jobs) {
            job.setTrackIdsJson("[1,2]");
            insertAdvisorEvaluation(h.evaluationMapper, job, 1L, ScoringModels.STAGE_AI_DEEP, "D", "SKIP", false);
        }
        insertAdvisorEvaluation(h.evaluationMapper, aiFavored, 2L, ScoringModels.STAGE_AI_DEEP, "B", "GO", false);
        insertAdvisorEvaluation(h.evaluationMapper, ruleFavored, 2L, ScoringModels.STAGE_PRE_SCREEN, "A", null, false);
        // 方向 B 的旧高分初筛（S）若已被方向 B 的 AI 研判否决/打成 SKIP，不得误判为其他方向潜力岗
        insertAdvisorEvaluation(h.evaluationMapper, skip, 2L, ScoringModels.STAGE_PRE_SCREEN, "S", null, false);
        insertAdvisorEvaluation(h.evaluationMapper, skip, 2L, ScoringModels.STAGE_AI_DEEP, "D", "GO", true);
        insertAdvisorEvaluation(h.evaluationMapper, skip, 1L, ScoringModels.STAGE_PRE_SCREEN, "S", null, false);

        var advisor = new AiAdvisorService(
                h.configService, h.bossService, h.evaluationMapper, h.queueService, h.aiDeepService, h.webSearchService
        );
        ReflectionTestUtils.setField(advisor, "jobTrackService", new JobTrackService(trackMapper, h.profileService));

        @SuppressWarnings("unchecked")
        List<AiAdvisorPoolItemDto> scoped = (List<AiAdvisorPoolItemDto>) advisor
                .getAdvisorPool(ScoringModels.PLATFORM_BOSS, 1L).get("items");
        assertEquals(jobs.size(), scoped.size());
        assertTrue(scoped.stream().allMatch(item -> Phase3Models.VERDICT_SKIP.equals(item.getActionVerdict())));
        assertEquals(Set.of(aiFavored.getId(), ruleFavored.getId()), scoped.stream()
                .filter(AiAdvisorPoolItemDto::isFavoredInOtherTrack)
                .map(AiAdvisorPoolItemDto::getJobId)
                .collect(java.util.stream.Collectors.toSet()));
    }

    private static void insertAdvisorEvaluation(JobEvaluationMapper mapper, BossJobDataEntity job, long trackId,
                                                String stage, String grade, String verdict, boolean veto) {
        var evaluation = new JobEvaluationEntity();
        evaluation.setPlatform(ScoringModels.PLATFORM_BOSS);
        evaluation.setJobKey(BossService.buildBossJobKey(job));
        evaluation.setSourceRowId(job.getId());
        evaluation.setTrackId(trackId);
        evaluation.setEvalStage(stage);
        evaluation.setTotalScore(70.0);
        evaluation.setGrade(grade);
        evaluation.setVetoTriggered(veto ? 1 : 0);
        if (verdict != null) evaluation.setSignalsJson(new JSONObject().put("actionVerdict", verdict).toString());
        evaluation.setAnalyzedAt(LocalDateTime.now());
        mapper.insert(evaluation);
    }

    @Test
    void customAdvisorPromptsInjectIntoStage1AndStage2WhilePreservingProtectedSchema() throws Exception {
        TestHarness h = createHarness("custom_prompts.db", WebSearchService.PROVIDER_NONE, "");
        BossJobDataEntity job = sampleJob(501L, "e501", "u501", "智远数科", "AI 架构师", "15-22K");
        when(h.bossService.getBossJobById(501L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));

        when(h.configService.getConfigValue(AiAdvisorService.CFG_SCORING_STYLE)).thenReturn("EXPLORE");
        when(h.configService.getConfigValue(AiAdvisorService.CFG_STAGE1_PROMPT)).thenReturn("自定义规则：优先看重远程与双休，对兼职直接跳过。");
        when(h.configService.getConfigValue(AiAdvisorService.CFG_STAGE2_PROMPT)).thenReturn("自定义面试风格：多追问高并发与成本控制。");

        AiAdvisorService advisorService = new AiAdvisorService(
                h.configService, h.bossService, h.evaluationMapper, h.queueService, h.aiDeepService, h.webSearchService
        );
        Map<String, Object> cfg = advisorService.getPromptConfig();
        assertEquals("EXPLORE", cfg.get("scoringStyle"));
        assertEquals(true, cfg.get("stage1UsingCustom"));
        assertEquals(true, cfg.get("stage2UsingCustom"));
        assertNotNull(cfg.get("defaultStage1Presets"));

        List<String> seenStage1Sys = new ArrayList<>();
        List<String> seenStage2Sys = new ArrayList<>();
        h.aiDeepService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            if (sys.contains("openingPitch")) {
                seenStage2Sys.add(sys);
                return new AiService.AiChatResult("""
                        {
                          "openingPitch": "开场白",
                          "predictedQuestions": [{"category":"架构","question":"并发怎么抗？","whyAsked":"核实深度","answerStrategy":"限流降级"}],
                          "starScripts": [],
                          "weaknessDefenses": [],
                          "reverseQuestions": [],
                          "salaryNegotiationScript": "谈薪脚本"
                        }
                        """, "gpt-5", "http://127.0.0.1:45501/v1/responses", 100, 100, 200, 100L);
            }
            seenStage1Sys.add(sys);
            return new AiService.AiChatResult("""
                    {
                      "actionVerdict": "GO",
                      "jobArchetype": "自研AI架构岗",
                      "executiveVerdict": "核心匹配",
                      "dimensions": {
                        "role_skill_fit": { "status": "SCORED", "score": 88, "confidence": "HIGH", "reason": "匹配" },
                        "personal_growth_fit": { "status": "SCORED", "score": 82, "confidence": "MEDIUM", "reason": "成长" },
                        "salary_fit": { "status": "SCORED", "score": 84, "confidence": "HIGH", "reason": "合理" },
                        "location_fit": { "status": "SCORED", "score": 90, "confidence": "HIGH", "reason": "同城" },
                        "welfare_fit": { "status": "SCORED", "score": 80, "confidence": "MEDIUM", "reason": "双休" },
                        "role_coreness": { "status": "SCORED", "score": 85, "confidence": "HIGH", "reason": "核心" },
                        "company_stability": { "status": "SCORED", "score": 78, "confidence": "MEDIUM", "reason": "稳定" },
                        "job_freshness": { "status": "SCORED", "score": 88, "confidence": "HIGH", "reason": "活跃" },
                        "project_funding": { "status": "UNKNOWN", "score": null, "confidence": "UNKNOWN", "reason": "待查" },
                        "industry_outlook": { "status": "UNKNOWN", "score": null, "confidence": "UNKNOWN", "reason": "待查" }
                      },
                      "riskPenalty": 0,
                      "pros": ["匹配"],
                      "cons": [],
                      "redFlags": [],
                      "evidences": [],
                      "interviewQuestions": [],
                      "tailoredGreeting": "您好，非常匹配贵司AI架构师岗位，期待沟通！"
                    }
                    """, "gpt-5", "http://127.0.0.1:45501/v1/responses", 100, 100, 200, 100L);
        });

        h.aiDeepService.analyzeBossJob(job, null);
        h.aiDeepService.generateInterviewPrepForBossJob(501L, false);

        assertEquals(1, seenStage1Sys.size());
        assertTrue(seenStage1Sys.get(0).contains("优先看重远程与双休"), "自定义 Stage 1 提示词必须生效");
        assertTrue(seenStage1Sys.get(0).contains("role_skill_fit"), "受保护 10 维雷达字段契约必须保留");
        assertTrue(seenStage1Sys.get(0).contains("返回 JSON Schema"), "受保护 JSON Schema 必须保留");

        assertEquals(1, seenStage2Sys.size());
        assertTrue(seenStage2Sys.get(0).contains("多追问高并发与成本控制"), "自定义 Stage 2 提示词必须生效");
        assertTrue(seenStage2Sys.get(0).contains("starScripts"), "Stage 2 受保护 JSON Schema 必须保留");
    }

    @Test
    void nativeCitationsClassifyTopicsAndAllowSnippetlessReputationSourceOnlyWithCompanyCue() throws Exception {
        TestHarness h = createHarness("native_classify_and_snippetless_risk.db", WebSearchService.PROVIDER_LLM_NATIVE, "");
        BossJobDataEntity job = sampleJob(501L, "e501", "hr", "星海科技有限公司", "AI 应用研发", "20-28K");
        when(h.bossService.getBossJobById(501L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));

        AiService nativeSearch = mock(AiService.class);
        h.companyResearchService.setAiServiceForTesting(nativeSearch);
        when(nativeSearch.sendWebSearchCompletion(anyString(), anyString(), anyInt())).thenReturn(new AiService.AiChatResult(
                """
                {
                  "businessSummary": "企业 AI 工具服务商",
                  "riskHints": [
                    {"severity":"HIGH","title":"社区加班避雷","detail":"员工反馈长期加班","sourceUrl":"https://www.zhihu.com/question/12345"},
                    {"severity":"HIGH","title":"借用官网","detail":"不该挂载官网","sourceUrl":"https://xinghai.example.com/about"},
                    {"severity":"HIGH","title":"借用无关报告","detail":"不该挂载无关报告","sourceUrl":"https://36kr.com/p/2026"},
                    {"severity":"HIGH","title":"欠薪推断","sourceUrl":"https://news.example.com/no-arrears"},
                    {"severity":"HIGH","title":"裁员推断","sourceUrl":"https://news.example.com/no-layoffs"}
                  ]
                }
                """,
                "gpt-5.2-sol", "local", 0, 0, 0, 12L, null, true,
                List.of(
                        new AiService.WebCitation("星海科技加班避雷评价怎么样 - 知乎", "https://www.zhihu.com/question/12345", ""),
                        new AiService.WebCitation("星海科技官网简介", "https://xinghai.example.com/about", ""),
                        new AiService.WebCitation("2026 AI 行业趋势白皮书", "https://36kr.com/p/2026", ""),
                        new AiService.WebCitation("星海科技不存在欠薪，发布雇主口碑报告", "https://news.example.com/no-arrears", ""),
                        new AiService.WebCitation("星海科技裁员传闻不实", "https://news.example.com/no-layoffs", ""),
                        new AiService.WebCitation("星海科技完成 B 轮融资，有望重塑竞争格局", "https://36kr.com/p/2027", "")
                )
        ));

        CompanyResearchService.CompanyResearchContext ctx =
                h.companyResearchService.getOrResearchCompany(job.getCompanyName(), job.getIndustry(), job.getLocation(), false);
        assertEquals(6, ctx.evidences().size());
        assertEquals("COMMUNITY", ctx.evidences().get(0).getQueryTopic());
        assertEquals(ScoringModels.DIM_COMPANY_STABILITY, ctx.evidences().get(0).getDimension());
        assertEquals("COMPANY_PROFILE", ctx.evidences().get(1).getQueryTopic());
        assertEquals(ScoringModels.DIM_PROJECT_FUNDING, ctx.evidences().get(1).getDimension());
        assertEquals("INDUSTRY_OUTLOOK", ctx.evidences().get(2).getQueryTopic());
        assertEquals(ScoringModels.DIM_INDUSTRY_OUTLOOK, ctx.evidences().get(2).getDimension());
        assertEquals("COMPANY_PROFILE", ctx.evidences().get(5).getQueryTopic());

        assertTrue(ctx.redFlags().stream().anyMatch(f -> "https://www.zhihu.com/question/12345".equals(f.getSourceUrl())),
                "无 snippet 但标题含公司简称与风险口碑词的真实社区引用应保留来源链接");
        assertTrue(ctx.redFlags().stream().noneMatch(f -> "https://xinghai.example.com/about".equals(f.getSourceUrl())),
                "无风险词的官网标题不能被借用为红旗来源");
        assertTrue(ctx.redFlags().stream().noneMatch(f -> "https://36kr.com/p/2026".equals(f.getSourceUrl())),
                "未提及目标公司的行业报告不能被借用为红旗来源");
        var deniedFlags = ctx.redFlags().stream().filter(f -> f.getTitle().endsWith("推断")).toList();
        assertEquals(2, deniedFlags.size());
        assertTrue(deniedFlags.stream().allMatch(f -> f.getSourceUrl() == null),
                "否定或澄清标题不能为模型风险推断背书");

        var legacyCache = h.cacheMapper.selectList(null).get(0);
        JSONArray legacyCitations = new JSONArray(legacyCache.getEvidencesJson());
        legacyCitations.getJSONObject(2).put("dimension", ScoringModels.DIM_PROJECT_FUNDING).put("queryTopic", "COMPANY_PROFILE");
        JSONArray legacyFlags = new JSONArray().put(new JSONObject().put("severity", "HIGH")
                .put("title", "欠薪推断").put("sourceUrl", "https://news.example.com/no-arrears"));
        legacyCache.setEvidencesJson(legacyCitations.toString());
        legacyCache.setRedFlagsJson(legacyFlags.toString());
        h.cacheMapper.updateById(legacyCache);
        var cached = h.companyResearchService.getOrResearchCompany(job.getCompanyName(), job.getIndustry(), job.getLocation(), false);
        assertTrue(cached.fromCache());
        assertEquals("INDUSTRY_OUTLOOK", cached.evidences().get(2).getQueryTopic());
        assertNull(cached.redFlags().get(0).getSourceUrl());

        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> stageOneResponse("您好，关注到贵司 AI 应用研发岗位。"));
        var legacyReportRow = h.aiDeepService.analyzeBossJob(job, null);
        legacyReportRow.setRedFlagsJson(legacyFlags.toString());
        h.evaluationMapper.updateById(legacyReportRow);
        var legacyReport = h.aiDeepService.getAiReportForBossJob(job.getId(), null);
        assertTrue(legacyReport.getSummary().isStale());
        assertNull(legacyReport.getRedFlags().get(0).getSourceUrl());
    }

    @Test
    void companyUserNotesFeedStageOneAndTwoAndSurviveWebCacheRefresh() throws Exception {
        TestHarness h = createHarness("company_user_notes.db", WebSearchService.PROVIDER_LLM_NATIVE, "");
        BossJobDataEntity job = sampleJob(502L, "e502", "hr", "启明智算", "大模型研发", "22-30K");
        when(h.bossService.getBossJobById(502L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));

        String manualIntel = "朋友内推核实：单双休，试用期薪资打8折，但 AI 组今年刚拿到新预算";
        CompanyResearchService.SaveNotesResult firstSave =
                h.companyResearchService.saveUserNotes(job.getCompanyName(), job.getIndustry(), job.getLocation(), manualIntel);
        assertEquals(manualIntel, firstSave.userNotes());
        assertEquals(0, firstSave.staleReportsMarked());

        AiService nativeSearch = mock(AiService.class);
        h.companyResearchService.setAiServiceForTesting(nativeSearch);
        when(nativeSearch.sendWebSearchCompletion(anyString(), anyString(), anyInt())).thenReturn(new AiService.AiChatResult(
                "{\"businessSummary\":\"企业级智算平台\"}", "gpt-5.2-sol", "local", 0, 0, 0, 10L, null, true,
                List.of(new AiService.WebCitation("启明智算融资新闻 - 36氪", "https://36kr.com/p/999", "启明智算完成 B 轮融资"))
        ));

        List<String> seenStage1User = new ArrayList<>();
        List<String> seenStage2User = new ArrayList<>();
        String prepJson = """
                {"openingPitch":"开场自我介绍","predictedQuestions":[{"question":"如何评估推理成本？","answerStrategy":"拆解吞吐与延迟"}]}
                """;
        h.aiDeepService.setLlmCallerForTesting((sys, user, json, timeout) -> {
            if (sys.contains("openingPitch")) {
                seenStage2User.add(user);
                return stubAnswer(prepJson);
            }
            seenStage1User.add(user);
            return stageOneResponse("您好，关注到贵司大模型研发岗位。");
        });

        h.aiDeepService.analyzeBossJob(job, null);
        assertEquals(1, seenStage1User.size());
        assertTrue(seenStage1User.get(0).contains(manualIntel), "Stage 1 Prompt 必须带入用户人工背调备注");

        var report = h.aiDeepService.getAiReportForBossJob(job.getId(), null);
        assertEquals(manualIntel, report.getCompanyUserNotes());
        assertEquals(manualIntel, report.getCompanySnapshot().getUserNotes());

        h.aiDeepService.generateInterviewPrepForBossJob(job.getId(), false);
        assertEquals(1, seenStage2User.size());
        assertTrue(seenStage2User.get(0).contains(manualIntel), "Stage 2 Prompt 必须带入用户人工背调备注");

        // 强制刷新联网缓存后，人工备注必须完整保留不被覆盖
        CompanyResearchService.RefreshResult refreshed =
                h.companyResearchService.refreshCompanyResearch(job.getCompanyName(), job.getIndustry(), job.getLocation());
        assertTrue(refreshed.refreshed());
        assertEquals(manualIntel, refreshed.context().userNotes(), "刷新联网缓存绝不能覆盖人工背调备注");
        assertEquals(manualIntel, refreshed.context().snapshot().getUserNotes());

        // 更新人工备注后应将旧 AI 报告标为待重评
        CompanyResearchService.SaveNotesResult updatedNotes =
                h.companyResearchService.saveUserNotes(job.getCompanyName(), job.getIndustry(), job.getLocation(), manualIntel + "；二面重系统设计");
        assertEquals(1, updatedNotes.staleReportsMarked(), "修改人工备注应标记已有 AI 报告待重评");
        assertEquals(1, h.evaluationMapper.selectList(null).get(0).getStaleFlag());

        String legacySnapshot = h.evaluationMapper.selectList(null).get(0).getCompanySnapshotJson();
        assertTrue(legacySnapshot.contains(manualIntel));
        h.companyResearchService.saveUserNotes(job.getCompanyName(), job.getIndustry(), job.getLocation(), "");
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.generateInterviewPrepForBossJob(job.getId(), true));
        assertEquals(1, seenStage2User.size(), "清空备注后不得基于旧情报再次请求模型");

        JobEvaluationEntity freshStageOne = h.aiDeepService.analyzeBossJob(job, null);
        freshStageOne.setCompanySnapshotJson(legacySnapshot);
        h.evaluationMapper.updateById(freshStageOne);
        assertNull(h.aiDeepService.getAiReportForBossJob(job.getId(), null).getCompanyUserNotes());
        h.aiDeepService.generateInterviewPrepForBossJob(job.getId(), true);
        assertEquals(2, seenStage2User.size());
        assertFalse(seenStage2User.get(1).contains(manualIntel), "旧快照里的备注不能替代已清空的缓存列");
    }

    @Test
    void applicationTrackerLifecycleAutoEnrollNeverDowngradesAndIntegratesWithAdvisor() throws Exception {
        TestHarness h = createHarness("application_tracker.db", WebSearchService.PROVIDER_NONE, "");
        BossJobDataEntity j1 = sampleJob(601L, "e601", "hr1", "星河智算", "大模型架构师", "25-35K");
        BossJobDataEntity j2 = sampleJob(602L, "e602", "hr2", "远景科技", "AI 应用开发", "18-24K");
        j2.setDeliveryStatus("已投递");
        when(h.bossService.getBossJobById(601L)).thenReturn(j1);
        when(h.bossService.getBossJobById(602L)).thenReturn(j2);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(j1, j2));

        // 启动时独立补录历史投递，重复启动不产生重复记录。
        h.trackerService.run(new DefaultApplicationArguments());
        h.trackerService.run(new DefaultApplicationArguments());
        assertEquals(1, h.trackerService.getPipelineSummary().get("totalTracked"));
        assertEquals("APPLIED", h.trackerService.getBossTrackerByJobKey(BossService.buildBossJobKey(j2)).getStage());

        // 1. 成功打招呼自动入轨 APPLIED
        var applied = h.trackerService.ensureAppliedForBossJob(j1);
        assertNotNull(applied);
        assertEquals(ApplicationTrackerService.STAGE_APPLIED, applied.getStage());

        // 2. 推进至已约面并填写轮次、时间、谈薪与笔记
        var scheduled = h.trackerService.upsertBossJobTracker(
                601L, "INTERVIEW_SCHEDULED", "一面技术面", "11-29 14:30", "28-32K·14薪", "重点准备 Agent 架构");
        assertEquals("INTERVIEW_SCHEDULED", scheduled.getStage());
        assertEquals("一面技术面", scheduled.getInterviewRound());
        assertEquals("11-29 14:30", scheduled.getNextActionAt());

        // 3. 再次触发 ensureApplied 绝不能把已约面降级回 APPLIED
        var afterRepeatGreet = h.trackerService.ensureAppliedForBossJob(j1);
        assertEquals("INTERVIEW_SCHEDULED", afterRepeatGreet.getStage(), "重复打招呼绝不能回退用户已推进的漏斗阶段");
        assertEquals("一面技术面", afterRepeatGreet.getInterviewRound());

        // 4. 批量同步不重复补录已入轨的 j2
        assertEquals(0, h.trackerService.syncDeliveredBossJobsToTracker());

        // 5. 漏斗汇总优先把已约面的 j1 排在最前
        Map<String, Object> summary = h.trackerService.getPipelineSummary();
        assertEquals(2, summary.get("totalTracked"));
        assertEquals(2, summary.get("activeTotal"));
        assertEquals(1, summary.get("interviewTotal"));
        @SuppressWarnings("unchecked")
        List<Phase3Models.ApplicationTrackerDto> items = (List<Phase3Models.ApplicationTrackerDto>) summary.get("items");
        assertEquals(601L, items.get(0).getSourceRowId(), "已约面岗位应排在漏斗优先队列首位");

        // 6. AI 参谋池能直接呈现已入轨的岗位（哪怕尚未 AI 研判）及对应计数
        AiAdvisorService advisor = new AiAdvisorService(
                h.configService, h.bossService, h.evaluationMapper, h.queueService, h.aiDeepService, h.webSearchService);
        advisor.setApplicationTrackerServiceForTesting(h.trackerService);
        Map<String, Object> pool = advisor.getAdvisorPool();
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) pool.get("counts");
        assertEquals(2, counts.get("tracked"));
        assertEquals(1, counts.get("interviewing"));

        // 7. 显式清空字段与移出追踪
        var cleared = h.trackerService.upsertBossJobTracker(601L, "OFFER", "", "", "30K·15薪", "");
        assertEquals("OFFER", cleared.getStage());
        assertNull(cleared.getInterviewRound(), "留空轮次应显式置 NULL");
        assertNull(cleared.getUserNotes(), "留空笔记应显式置 NULL");
        assertTrue(h.trackerService.removeBossJobTracker(602L));
        assertEquals(1, h.trackerService.getPipelineSummary().get("totalTracked"));
        String removedJobKey = BossService.buildBossJobKey(j2);
        assertNull(h.trackerService.getBossTrackerByJobKey(removedJobKey));
        assertFalse(h.trackerService.loadBossTrackerMap().containsKey(removedJobKey));
        assertNull(h.trackerService.ensureAppliedForBossJob(j2));
        assertEquals(0, h.trackerService.syncDeliveredBossJobsToTracker());
        h.trackerService.run(new DefaultApplicationArguments());
        assertFalse(h.trackerService.removeBossJobTracker(602L));
        assertEquals(1, h.trackerService.getPipelineSummary().get("totalTracked"));
        assertEquals("REPLIED", h.trackerService.upsertBossJobTracker(602L, "REPLIED", "", "", "", "").getStage());
        assertEquals(2, h.trackerService.getPipelineSummary().get("totalTracked"));
    }

    @Test
    void resumeTailorGeneratesCachesExportsMarkdownRejectsEmptyAndSurvivesStageOneReeval() throws Exception {
        TestHarness h = createHarness("resume_tailor.db", WebSearchService.PROVIDER_NONE, "");
        BossJobDataEntity job = sampleJob(701L, "e701", "hr7", "云帆智算", "大模型应用架构师", "24-32K");
        when(h.bossService.getBossJobById(701L)).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));

        String validTailorJson = """
                {
                  "targetPositioning": "8年研发与 AI 产品落地经验",
                  "tailoredSummary": "8年研发与 AI 产品落地经验。核心技能包括 AI、Java 和 Agent，可结合目标岗位优先展示相关经历。",
                  "priorityOrder": [
                    "优先展示简历已有的 AI 产品落地经历",
                    "在技能栏保留 Java 与 Agent"
                  ],
                  "rewriteSuggestions": [
                    {
                      "section": "个人优势",
                      "originalFocus": "8年研发与AI产品落地经验",
                      "suggestedRewrite": "8年研发与 AI 产品落地经验。AI 产品的实际落地成果可补充为 [待补充真实数据，如：上线后使用规模]。",
                      "rationale": "把简历已有的 AI 产品落地经验前置"
                    }
                  ],
                  "keywordAlignments": [
                    { "keyword": "Java", "status": "MATCHED", "actionHint": "保留在核心技能首位" },
                    { "keyword": "Agent", "status": "EMPHASIZE", "actionHint": "在核心技能中突出已有的 Agent 技能" },
                    { "keyword": "vLLM算子调优", "status": "NOT_MATCHED", "actionHint": "现有简历无对应经历，可准备学习思路" },
                    { "keyword": "私有化交付", "status": "未命中", "actionHint": "当前简历未体现，投递前仅补充确有的经历" }
                  ],
                  "trimSuggestions": [
                    "压缩与岗位需求无关的内容"
                  ]
                }
                """;

        AtomicInteger tailorCalls = new AtomicInteger(0);
        h.aiDeepService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            if (sys.contains("tailoredSummary")) {
                tailorCalls.incrementAndGet();
                assertTrue(sys.contains("零编造"), "System Prompt 必须包含零编造约束");
                assertTrue(sys.contains("待补充真实数据"), "System Prompt 必须约束缺失指标使用占位符");
                assertFalse(user.contains("13912345678"), "简历微调外发 Prompt 必须已脱敏手机号");
                assertFalse(user.contains("dev@example.com"), "简历微调外发 Prompt 必须已脱敏邮箱");
                assertTrue(user.contains("云帆智算"));
                return stubAnswer(validTailorJson);
            }
            return stageOneResponse("您好，关注到贵司大模型应用架构师岗位。");
        });

        // 1. Stage 1 完成后 resumeTailor 应保持按需未生成
        JobEvaluationEntity stage1 = h.aiDeepService.analyzeBossJob(job, null);
        assertNull(h.aiDeepService.getAiReportForBossJob(701L, null).getResumeTailor());

        // 2. 首次按需生成并校验结构化字段与 Markdown 导出
        ResumeTailorPackDto pack1 = h.aiDeepService.generateResumeTailorForBossJob(701L, false);
        assertEquals(1, tailorCalls.get());
        assertFalse(pack1.isStale());
        assertEquals(1, pack1.getRewriteSuggestions().size());
        assertEquals(4, pack1.getKeywordAlignments().size());
        assertEquals("GAP", pack1.getKeywordAlignments().get(2).getStatus());
        assertEquals("GAP", pack1.getKeywordAlignments().get(3).getStatus());
        assertTrue(pack1.getMarkdownExport().contains("# 一岗一策简历微调方案：云帆智算 · 大模型应用架构师"));
        assertTrue(pack1.getMarkdownExport().contains("[待补充真实数据"));
        assertTrue(pack1.getMarkdownExport().contains("真实缺口（勿虚构）"));
        assertTrue(pack1.getMarkdownExport().contains("零编造约束，投递前请对照原简历复核"));

        // 3. AI 参谋池正确标记 hasResumeTailor & 计数
        AiAdvisorService advisor = new AiAdvisorService(
                h.configService, h.bossService, h.evaluationMapper, h.queueService, h.aiDeepService, h.webSearchService);
        Map<String, Object> pool = advisor.getAdvisorPool();
        @SuppressWarnings("unchecked")
        List<AiAdvisorPoolItemDto> items = (List<AiAdvisorPoolItemDto>) pool.get("items");
        assertTrue(items.get(0).isHasResumeTailor());
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) pool.get("counts");
        assertEquals(1, counts.get("resumeTailor"));

        // 4. force=false 二次读取命中数据库缓存，零重复调用 LLM
        ResumeTailorPackDto cached = h.aiDeepService.generateResumeTailorForBossJob(701L, false);
        assertEquals(1, tailorCalls.get());
        assertEquals(pack1.getTailoredSummary(), cached.getTailoredSummary());

        // 5. 空 JSON 响应被拦截，既有微调方案不被覆写
        String savedJson = h.evaluationMapper.selectById(stage1.getId()).getResumeTailorJson();
        h.aiDeepService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> stubAnswer("{}"));
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.generateResumeTailorForBossJob(701L, true));
        assertEquals(savedJson, h.evaluationMapper.selectById(stage1.getId()).getResumeTailorJson());
        h.aiDeepService.setLlmCallerForTesting((sys, user, expectJson, timeout) ->
                stubAnswer(validTailorJson.replace("\"NOT_MATCHED\"", "\"UNKNOWN\"")));
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.generateResumeTailorForBossJob(701L, true));
        assertEquals(savedJson, h.evaluationMapper.selectById(stage1.getId()).getResumeTailorJson());

        // 6. 生成期间 Stage 1 并发更新：迟到微调结果被拒写，且重跑 Stage 1 保留旧微调并标为 stale
        h.aiDeepService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            if (!sys.contains("tailoredSummary")) return stageOneResponse("第二版研判打招呼");
            h.aiDeepService.analyzeBossJob(job, null);
            return stubAnswer(validTailorJson.replace("8年研发", "迟到覆写"));
        });
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.generateResumeTailorForBossJob(701L, true));
        assertEquals(savedJson, h.evaluationMapper.selectById(stage1.getId()).getResumeTailorJson());
        ResumeTailorPackDto afterReeval = h.aiDeepService.getAiReportForBossJob(701L, null).getResumeTailor();
        assertNotNull(afterReeval, "重跑 Stage 1 必须保留既有简历微调方案");
        assertTrue(afterReeval.isStale(), "Stage 1 更新后旧微调方案必须标为 stale 提示重生成");
        assertNull(afterReeval.getMarkdownExport());
    }

    @Test
    void resumeTailorUsesCurrentJdAndWeightsWithoutSendingRawCompanyNotes() throws Exception {
        TestHarness h = createHarness("tailor_current_inputs.db", WebSearchService.PROVIDER_NONE, "");
        BossJobDataEntity job = sampleJob(705L, "e705", "hr7", "云帆智算", "AI 研发", "24-32K");
        when(h.bossService.getBossJobById(job.getId())).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));
        String contact = "13800009999";
        String enterpriseContact = "企业微信：张三";
        String rawNote = "仅供公司人工背调的内推备注 " + enterpriseContact + "，电话 " + contact;
        h.companyResearchService.saveUserNotes(job.getCompanyName(), job.getIndustry(), job.getLocation(), rawNote);
        JSONObject stageOneJson = new JSONObject(stageOneResponse("您好，关注到贵司 AI 研发岗位。").content());
        stageOneJson.put("executiveVerdict", "如需进一步了解，请联系 " + enterpriseContact + "，电话 " + contact);
        h.aiDeepService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> stubAnswer(stageOneJson.toString()));
        JobEvaluationEntity stageOne = h.aiDeepService.analyzeBossJob(job, null);

        List<String> tailorPrompts = new ArrayList<>();
        h.aiDeepService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            tailorPrompts.add(user);
            assertFalse(user.contains(rawNote));
            assertFalse(user.contains(contact));
            assertFalse(user.contains(enterpriseContact));
            return stubAnswer(simpleTailorDraft());
        });
        ResumeTailorPackDto first = h.aiDeepService.generateResumeTailorForBossJob(job.getId(), false);
        assertFalse(first.isStale());

        job.setJobDescription("新的 JD 只要求 Java 服务开发。");
        ResumeTailorPackDto oldJd = h.aiDeepService.getAiReportForBossJob(job.getId(), null).getResumeTailor();
        assertTrue(oldJd.isStale());
        assertNull(oldJd.getMarkdownExport());

        h.profile.setScoringRevision(h.profile.getScoringRevision() + 1);
        assertEquals(0, new PreScreenScoringService(h.bossService, h.evaluationMapper).recalculateWeightsOnly(h.profile),
                "预筛缺失时仍应触发控制器原有的重算回退");
        assertEquals(h.profile.getScoringRevision(), h.evaluationMapper.selectById(stageOne.getId()).getScoringRevision());
        ResumeTailorPackDto current = h.aiDeepService.generateResumeTailorForBossJob(job.getId(), false);
        assertEquals(h.profile.getScoringRevision(), current.getSourceScoringRevision());
        assertNotEquals(first.getSourceJobInputHash(), current.getSourceJobInputHash());
        assertFalse(current.isStale());
        assertEquals(2, tailorPrompts.size());
        assertTrue(tailorPrompts.get(1).contains(job.getJobDescription()));
        assertFalse(h.aiDeepService.generateResumeTailorForBossJob(job.getId(), false).isStale());
        assertEquals(2, tailorPrompts.size(), "当前方案应复用缓存");

        String saved = h.evaluationMapper.selectById(stageOne.getId()).getResumeTailorJson();
        h.aiDeepService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            job.setJobDescription("生成期间又复扫到新的岗位描述。");
            return stubAnswer(simpleTailorDraft());
        });
        IllegalStateException changedJd = assertThrows(IllegalStateException.class,
                () -> h.aiDeepService.generateResumeTailorForBossJob(job.getId(), true));
        assertTrue(changedJd.getMessage().contains("岗位信息已更新"));
        assertEquals(saved, h.evaluationMapper.selectById(stageOne.getId()).getResumeTailorJson());
    }

    @Test
    void concurrentResumeTailorRequestsShareOneModelCallPerJob() throws Exception {
        TestHarness h = createHarness("tailor_concurrency.db", WebSearchService.PROVIDER_NONE, "");
        BossJobDataEntity job = sampleJob(706L, "e706", "hr7", "云帆智算", "AI 研发", "24-32K");
        when(h.bossService.getBossJobById(job.getId())).thenReturn(job);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(job));
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> stageOneResponse("您好，关注到贵司 AI 研发岗位。"));
        h.aiDeepService.analyzeBossJob(job, null);

        CountDownLatch enteredModel = new CountDownLatch(1);
        CountDownLatch releaseModel = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            calls.incrementAndGet();
            enteredModel.countDown();
            try {
                assertTrue(releaseModel.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
            return stubAnswer(simpleTailorDraft());
        });

        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> h.aiDeepService.generateResumeTailorForBossJob(job.getId(), false));
            try {
                assertTrue(enteredModel.await(10, TimeUnit.SECONDS));
                IllegalStateException busy = assertThrows(IllegalStateException.class,
                        () -> h.aiDeepService.generateResumeTailorForBossJob(job.getId(), false));
                assertTrue(busy.getMessage().contains("正在生成"));
            } finally {
                releaseModel.countDown();
            }
            assertFalse(first.get(10, TimeUnit.SECONDS).isStale());
        }
        assertFalse(h.aiDeepService.generateResumeTailorForBossJob(job.getId(), false).isStale());
        assertEquals(1, calls.get());
    }

    private static String simpleTailorDraft() {
        return """
                {"tailoredSummary":"8年研发与 AI 产品落地经验",
                 "keywordAlignments":[{"keyword":"Java","status":"MATCHED","actionHint":"保留在技能栏"}]}
                """;
    }

    @Test
    void changingMotherResumeContentInvalidatesReportsAndRejectsLateWrites() throws Exception {
        TestHarness h = createHarness("mother_resume_fingerprint.db", WebSearchService.PROVIDER_NONE, "");
        var job = sampleJob(904L, "e904", "hr", "测试制造", "质量工程师", "15-20K");
        when(h.bossService.getBossJobById(job.getId())).thenReturn(job);
        var resumes = h.resumeService;
        h.aiDeepService.setUserResumeServiceForTesting(resumes);
        Long resumeId = resumes.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("质量母版").structuredMarkdown("负责机加工质量抽检流程").build()).resume().getId();
        h.profile.setActiveResumeId(resumeId);
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            assertTrue(u.contains("机加工质量抽检"));
            return stageOneResponse("旧版开场白");
        });
        var saved = h.aiDeepService.analyzeBossJob(job, null);
        assertNotNull(saved.getAiResumeInputHash());
        assertFalse(h.aiDeepService.getAiReportForBossJob(job.getId(), null).getSummary().isStale());

        var changed = ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown("负责装配件缺陷复盘流程").build();
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            try {
                resumes.updateResumeContent(resumeId, changed);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return stageOneResponse("迟到的开场白");
        });
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.analyzeBossJob(job, null));
        var report = h.aiDeepService.getAiReportForBossJob(job.getId(), null);
        assertTrue(report.getSummary().isStale());
        assertEquals("旧版开场白", report.getTailoredGreeting());
        assertTrue(h.aiDeepService.getSanitizedResumePreview().get("sanitizedText").toString().contains("装配件缺陷复盘"));
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.generateInterviewPrepForBossJob(job.getId(), true));
        assertThrows(IllegalStateException.class, () -> h.aiDeepService.generateResumeTailorForBossJob(job.getId(), true));
    }

    @Test
    void explicitTailoringUsesSelectedFactsChecksVersionsAndExcludesPrivateNotes() throws Exception {
        TestHarness h = createHarness("tailor_explicit_source.db", WebSearchService.PROVIDER_NONE, "");
        BossJobDataEntity job = sampleJob(903L, "e903", "hr", "测试制造", "现场工艺", "15-20K");
        when(h.bossService.getBossJobById(job.getId())).thenReturn(job);
        h.profile.setUserDegree("博士");
        h.profile.setCoreSkills(List.of("A_ONLY_SKILL"));
        String manualNote = "内推备注 PRIVATE_COMPANY_CONTACT";
        h.companyResearchService.saveUserNotes(job.getCompanyName(), job.getIndustry(), job.getLocation(), manualNote);
        JSONObject stageOne = new JSONObject(stageOneResponse("旧母版 A_ONLY_SKILL").content());
        stageOne.put("executiveVerdict", "建议先通过 " + manualNote + " 沟通");
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> stubAnswer(stageOne.toString()));
        h.aiDeepService.analyzeBossJob(job, null);

        var resumes = h.resumeService;
        ReflectionTestUtils.setField(h.aiDeepService, "userResumeService", resumes);
        Long selectedId = resumes.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("私用简历标签 13800009999").build()).resume().getId();
        var selected = resumes.updateResumeContent(selectedId, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown("## 工作经历\n负责焊接流程的现场培训")
                .draft(ResumeModels.ParsedResumeDraftDto.builder()
                        .userDegree("大专").coreSkills(List.of("焊接", "雅思"))
                        .projects(List.of(ResumeModels.ParsedResumeProjectDto.builder()
                                .name("支教").period("2020.06 - 2022.01 | 微信：synthetic_contact").build()))
                        .build())
                .build());
        var photo = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", photo);
        Long imageId = resumes.uploadResume(new MockMultipartFile("file", "photo.png", "image/png", photo.toByteArray()),
                null, false, false).resume().getId();
        AtomicInteger calls = new AtomicInteger();
        AiDeepAnalysisService.LlmCaller tailor = (s, u, j, t) -> {
            calls.incrementAndGet();
            assertTrue(u.contains("大专"));
            assertTrue(u.contains("焊接"));
            assertTrue(u.contains("雅思"));
            assertTrue(u.contains("支教"));
            assertTrue(u.contains("2020.06 - 2022.01"));
            for (String excluded : List.of("博士", "A_ONLY_SKILL", "PRIVATE_COMPANY_CONTACT", "synthetic_contact", "13800009999")) {
                assertFalse(u.contains(excluded), excluded);
            }
            return stubAnswer("{\"tailoredSummary\":\"负责焊接流程培训\",\"keywordAlignments\":[{\"keyword\":\"焊接\",\"status\":\"MATCHED\"}]}");
        };
        h.aiDeepService.setLlmCallerForTesting(tailor);
        assertThrows(IllegalArgumentException.class, () -> h.aiDeepService.generateResumeTailorForJob("boss", job.getId(), false, 999L));
        assertThrows(IllegalArgumentException.class, () -> h.aiDeepService.generateResumeTailorForJob("boss", job.getId(), false, imageId));
        assertEquals(0, calls.get());
        var pack = h.aiDeepService.generateResumeTailorForJob("boss", job.getId(), false, selectedId);
        assertEquals(selected.resume().getUpdatedAt(), pack.getSourceResumeUpdatedAt());
        assertTrue(pack.getTailoredResumeMarkdown().contains("大专"));
        assertFalse(pack.getTailoredResumeMarkdown().contains("A_ONLY_SKILL"));
        assertEquals(pack.getGeneratedAt(), h.aiDeepService.generateResumeTailorForJob("boss", job.getId(), false, selectedId).getGeneratedAt());
        assertEquals(1, calls.get());

        resumes.updateResumeContent(selectedId, ResumeModels.UpdateResumeContentRequest.builder().structuredMarkdown("## 履历\n修订焊接培训流程").build());
        assertTrue(h.aiDeepService.getAiReportForBossJob(job.getId(), null).getResumeTailor().isStale());
        assertTrue(resumes.getResumeDetail(resumes.findTailoredResumeForJob("boss", job.getId()).getId()).resume().isTailorStale());
        assertNotEquals(pack.getGeneratedAt(), h.aiDeepService.generateResumeTailorForJob("boss", job.getId(), false, selectedId).getGeneratedAt());
        assertEquals(2, calls.get());

        var center = new ResumeTailorService(resumes, null, null);
        ReflectionTestUtils.setField(center, "bossService", h.bossService);
        ReflectionTestUtils.setField(center, "evaluationMapper", h.evaluationMapper);
        ReflectionTestUtils.setField(center, "companyResearchService", h.companyResearchService);
        center.setLlmCaller(tailor::call);
        center.tailorResume(selectedId, ResumeModels.TailorResumeRequest.builder().platform("boss").jobId(job.getId()).build());
        assertEquals(3, calls.get());
    }

    @Test
    void jobListTrackerFilterPreservesClosedInterviewingJobAndMidFlightNotesChangeBlocksStaleStageOne() throws Exception {
        TestHarness h = createHarness("p4_audit_hardening.db", WebSearchService.PROVIDER_NONE, "");
        BossJobDataEntity activeApplied = sampleJob(801L, "e801", "hr1", "智航科技", "AI 平台研发", "20-26K");
        BossJobDataEntity closedInterview = sampleJob(802L, "e802", "hr2", "星耀数智", "Agent 架构师", "26-34K");
        closedInterview.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        BossJobDataEntity untracked = sampleJob(803L, "e803", "hr3", "普通公司", "后端开发", "15-20K");
        when(h.bossService.getBossJobById(801L)).thenReturn(activeApplied);
        when(h.bossService.getBossJobById(802L)).thenReturn(closedInterview);
        when(h.bossService.getBossJobById(803L)).thenReturn(untracked);
        when(h.bossService.listAllBossJobs()).thenReturn(List.of(activeApplied, closedInterview, untracked));

        h.trackerService.ensureAppliedForBossJob(activeApplied);
        h.trackerService.upsertBossJobTracker(802L, "INTERVIEW_SCHEDULED", "二面总监", "11-30 15:00", "30K", "重点聊落地");

        PreScreenScoringService preService = new PreScreenScoringService(h.bossService, h.evaluationMapper);
        preService.rescoreAllBossJobs(h.profile);
        BossRecommendationService recService = new BossRecommendationService(
                h.bossService, h.profileService, preService, h.evaluationMapper
        );
        recService.setApplicationTrackerServiceForTesting(h.trackerService);

        var defaultPage = recService.listRecommendations(
                null, null, null, null, null, null, null, false, null,
                "DEFAULT", false, false, false, false, "score", 1, 20, null, null, null
        );
        assertEquals(2L, defaultPage.getTrackedCount());
        assertEquals(1L, defaultPage.getInterviewingCount());
        assertEquals(0L, defaultPage.getOfferCount());
        assertEquals(2L, defaultPage.getTotal(), "默认推荐池应隐藏已停招岗位");

        // 显式按「待面试」筛选时，即使 Boss 原岗位已被标停招，仍必须保留已约面的跟进岗
        var interviewPage = recService.listRecommendations(
                null, null, null, null, null, null, null, false, null,
                "DEFAULT", false, false, false, false, "score", 1, 20, null, null, "INTERVIEW"
        );
        assertEquals(1L, interviewPage.getTotal());
        assertEquals(802L, interviewPage.getItems().get(0).getId());
        assertEquals("INTERVIEW_SCHEDULED", interviewPage.getItems().get(0).getTracker().getStage());
        assertEquals("二面总监", recService.getRecommendationById(802L).getTracker().getInterviewRound());

        var activeInterviewPage = recService.listRecommendations(
                null, null, null, null, null, null, null, false, null,
                "ACTIVE_ONLY", false, false, false, false, "score", 1, 20, null, null, "INTERVIEW"
        );
        assertEquals(0L, activeInterviewPage.getTotal());
        assertEquals(0L, activeInterviewPage.getInterviewingCount());
        assertEquals(1L, activeInterviewPage.getTrackedCount());

        // Stage 1 执行期间若用户并发更新了该公司的人工背调备注，必须拒绝写入过期报告并保留旧数据
        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> stageOneResponse("首版有效报告"));
        JobEvaluationEntity first = h.aiDeepService.analyzeBossJob(activeApplied, null);

        h.aiDeepService.setLlmCallerForTesting((s, u, j, t) -> {
            h.companyResearchService.saveUserNotes(
                    activeApplied.getCompanyName(), activeApplied.getIndustry(), activeApplied.getLocation(),
                    "并发新增内幕：团队刚刚换了负责人");
            return stageOneResponse("基于旧备注的过期报告");
        });
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> h.aiDeepService.analyzeBossJob(activeApplied, null));
        assertTrue(ex.getMessage().contains("人工背调备注已更新"));
        JobEvaluationEntity afterRace = h.evaluationMapper.selectById(first.getId());
        assertEquals("首版有效报告", afterRace.getTailoredGreeting());
        assertEquals(1, afterRace.getStaleFlag(), "并发修改人工备注后旧报告必须保持 stale_flag=1");
    }

    @Test
    void domesticModelCompatibilityHandlesVersionPaths422FallbackAndThinkStripping() throws Exception {
        // 1. 非 /v1 版本号路径（智谱 v4 / 火山方舟 v3 / 百度千帆 v2 / 阿里百炼 / Gemini v1beta）绝不重复拼 /v1
        assertEquals("https://open.bigmodel.cn/api/paas/v4/chat/completions",
                AiService.buildChatCompletionsEndpoint("https://open.bigmodel.cn/api/paas/v4"));
        assertEquals("https://open.bigmodel.cn/api/paas/v4/models",
                AiService.buildModelsEndpoint("https://open.bigmodel.cn/api/paas/v4/"));
        assertEquals("https://ark.cn-beijing.volces.com/api/v3/chat/completions",
                AiService.buildChatCompletionsEndpoint("https://ark.cn-beijing.volces.com/api/v3"));
        assertEquals("https://ark.cn-beijing.volces.com/api/v3/responses",
                AiService.buildResponsesEndpoint("https://ark.cn-beijing.volces.com/api/v3"));
        assertEquals("https://ark.cn-beijing.volces.com/api/v3/models",
                AiService.buildModelsEndpoint("https://ark.cn-beijing.volces.com/api/v3"));
        assertEquals("https://qianfan.baidubce.com/v2/chat/completions",
                AiService.buildChatCompletionsEndpoint("https://qianfan.baidubce.com/v2"));
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
                AiService.buildChatCompletionsEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1"));
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
                AiService.buildChatCompletionsEndpoint("https://generativelanguage.googleapis.com/v1beta/openai"));
        // 仅域名含 v2 而路径无版本号时，仍按 OpenAI 标准补 /v1
        assertEquals("https://v2.relay.example/v1/chat/completions",
                AiService.buildChatCompletionsEndpoint("https://v2.relay.example"));
        assertEquals("https://api.deepseek.com/v1/chat/completions",
                AiService.buildChatCompletionsEndpoint("https://api.deepseek.com"));

        // 2. 国产推理模型识别
        assertTrue(AiService.isRestrictedParameterModel("deepseek-r1"));
        assertTrue(AiService.isRestrictedParameterModel("Pro/deepseek-ai/DeepSeek-R1"));
        assertTrue(AiService.isRestrictedParameterModel("qwq-32b"));
        assertTrue(AiService.isRestrictedParameterModel("glm-z1-flash"));
        assertTrue(AiService.isRestrictedParameterModel("kimi-k2-thinking"));
        assertTrue(AiService.isRestrictedParameterModel("hunyuan-t1-latest"));
        assertFalse(AiService.isRestrictedParameterModel("deepseek-chat"));
        assertFalse(AiService.isRestrictedParameterModel("qwen-plus"));
        assertFalse(AiService.isRestrictedParameterModel("glm-4-plus"));

        // 3. 中文与 422 参数报错识别（不误伤余额/模型不存在）
        assertTrue(AiService.isParameterCompatibilityError("参数错误：不支持该参数 response_format"));
        assertTrue(AiService.isParameterCompatibilityError("无效参数 temperature"));
        assertTrue(AiService.isParameterCompatibilityError("Extra inputs are not permitted"));
        assertFalse(AiService.isParameterCompatibilityError("当前账号余额不足，请充值"));

        // 4. 纯文本 <think> 清洗（含标准闭合块、无开头标签的仅闭合前缀、以及纯思考兜底）
        assertEquals("您好，看到贵司招聘产品运营岗位，期待进一步交流！",
                AiService.stripThinkingBlocks("<think>先分析岗位需求与匹配点...</think>\n您好，看到贵司招聘产品运营岗位，期待进一步交流！"));
        assertEquals("正式招呼语正文",
                AiService.stripThinkingBlocks("内部思考过程...</think>\n正式招呼语正文"));
        assertEquals("",
                AiService.stripThinkingBlocks("<think>仅含思考内容</think>"));
        assertEquals("", AiService.stripThinkingBlocks("<think>尚未完成的思考"));
        assertEquals("", AiService.stripThinkingBlocks("仅含思考内容</think>"));
        String json = "{\"content\":\"字面的标签 </think>\"}";
        assertEquals(json, AiService.stripThinkingBlocks(json));
        assertEquals(json, AiService.stripThinkingBlocks("<think>一</think><THINK>二</THINK>\n" + json));
        assertEquals("[\"<think>示例</think>\"]", AiService.stripThinkingBlocks("[\"<think>示例</think>\"]"));

        JSONObject chatWithThink = new JSONObject("""
                {"choices":[{"message":{"content":"<think>推理过程</think>\\n您好，期待沟通"}}]}
                """);
        assertEquals("您好，期待沟通", AiService.extractResponseText(chatWithThink, false));

        // 5. 端到端回环验证：/api/paas/v4 精准路由 + HTTP 422 中文报错自动剥离参数重试 + 纯文本清洗 <think>
        AtomicInteger attempts = new AtomicInteger(0);
        List<String> capturedPaths = Collections.synchronizedList(new ArrayList<>());
        List<String> capturedBodies = Collections.synchronizedList(new ArrayList<>());
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            capturedPaths.add(exchange.getRequestURI().getPath());
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            capturedBodies.add(reqBody);
            int n = attempts.incrementAndGet();
            byte[] respBytes;
            int code;
            if (n == 1) {
                code = 422;
                respBytes = "{\"error\":{\"message\":\"参数错误：不支持该参数 response_format\"}}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            } else {
                code = 200;
                respBytes = "{\"id\":\"cmpl_v4\",\"model\":\"glm-4-plus\",\"choices\":[{\"message\":{\"content\":\"<think>思考细节</think>\\n您好，我对贵司岗位很感兴趣\"}}]}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, respBytes.length);
            try (java.io.OutputStream os = exchange.getResponseBody()) {
                os.write(respBytes);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            ConfigService cfgMock = mock(ConfigService.class);
            AiService ai = new AiService(cfgMock, null);
            AiService.AiChatResult res = ai.sendChatCompletionWithConfig(
                    "http://127.0.0.1:" + port + "/api/paas/v4",
                    "test-key",
                    "glm-4-plus",
                    null,
                    "medium",
                    "你是求职助手",
                    "生成一句打招呼",
                    true,
                    15
            );
            assertEquals(2, attempts.get());
            assertEquals(List.of("/api/paas/v4/chat/completions", "/api/paas/v4/chat/completions"), capturedPaths);
            JSONObject firstReq = new JSONObject(capturedBodies.get(0));
            assertTrue(firstReq.has("response_format"));
            assertTrue(firstReq.has("temperature"));
            assertTrue(firstReq.has("reasoning_effort"));
            JSONObject secondReq = new JSONObject(capturedBodies.get(1));
            assertFalse(secondReq.has("response_format"));
            assertFalse(secondReq.has("temperature"));
            assertFalse(secondReq.has("reasoning_effort"));
            assertEquals("您好，我对贵司岗位很感兴趣", res.content());
        } finally {
            server.stop(0);
        }

        // 6. 方案 A：WebSearchService 提示语不再出现前端无入口的过时博查 / Tavily 引导
        ConfigService wsConfig = mock(ConfigService.class);
        AiService mockAi = mock(AiService.class);
        when(mockAi.sendWebSearchCompletion(anyString(), anyString(), anyInt())).thenReturn(
                new AiService.AiChatResult("", "deepseek-chat", "https://api.deepseek.com/v1/responses",
                        -1, -1, -1, 10, null, false, List.of()));
        WebSearchService ws = new WebSearchService(wsConfig);
        ReflectionTestUtils.setField(ws, "aiService", mockAi);

        Map<String, Object> noneRes = ws.testSearch("NONE", null, null);
        assertEquals(false, noneRes.get("success"));
        assertFalse(String.valueOf(noneRes.get("message")).contains("博查"));
        assertFalse(String.valueOf(noneRes.get("message")).contains("Tavily"));

        Map<String, Object> nativeRes = ws.testSearch("LLM_NATIVE", null, null);
        assertEquals(false, nativeRes.get("success"));
        String nativeMsg = String.valueOf(nativeRes.get("message"));
        assertFalse(nativeMsg.contains("博查"));
        assertFalse(nativeMsg.contains("Tavily"));
        assertTrue(nativeMsg.contains("Responses"));
    }

    private static AiService.AiChatResult stageOneResponse(String greeting) {
        JSONObject result = new JSONObject().put("dimensions", new JSONObject().put("role_skill_fit",
                new JSONObject().put("status", "SCORED").put("score", 80).put("reason", "岗位要求与技能匹配")));
        return stubAnswer(result.put("tailoredGreeting", greeting).toString());
    }

    private static AiService.AiChatResult stubAnswer(String content) {
        return new AiService.AiChatResult(content, "test", "local", 0, 0, 0, 1);
    }

    private static BossJobDataEntity sampleJob(Long id, String encId, String userId, String company, String jobName, String salary) {
        BossJobDataEntity j = new BossJobDataEntity();
        j.setId(id);
        j.setEncryptId(encId);
        j.setEncryptUserId(userId);
        j.setCompanyName(company);
        j.setJobName(jobName);
        j.setSalary(salary);
        j.setLocation("南宁·青秀区");
        j.setExperience("3-5年");
        j.setDegree("本科");
        j.setIndustry("人工智能");
        j.setFinancingStage("B轮");
        j.setCompanyScale("100-499人");
        j.setHrName("张总");
        j.setHrPosition("研发总监");
        j.setHrActiveStatus("刚刚活跃");
        j.setHrStatusObservedAt(LocalDateTime.now());
        j.setJobDescription("负责企业级 AI 产品与核心架构落地，周末双休，五险一金。");
        j.setFirstSeenAt(LocalDateTime.now().minusDays(1));
        j.setLastSeenAt(LocalDateTime.now());
        j.setSeenCount(2);
        j.setIsBaseline(0);
        j.setObservationStatus(BossService.OBS_ACTIVE);
        j.setDeliveryStatus("未投递");
        return j;
    }
}
