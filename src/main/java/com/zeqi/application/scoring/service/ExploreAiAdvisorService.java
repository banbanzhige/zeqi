package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.dto.ExploreSearchModels.*;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * T-47：探索寻岗 AI 参谋服务（严格按需手动触发、0-Key 可优雅降级）。
 * <p>
 * 1. 搜索前「AI 帮我找方向」：面向不确定求职方向的应届生/跨行求职者，结合自然语言描述与可选脱敏简历，
 *    零编造生成 3-5 张结构化探索方向卡与可直接点搜的招聘标准词胶囊；
 * 2. 搜索后「两档 AI 岗位全景分析」：
 *    - OVERVIEW：基于当前聚合样本分布 + 本机已有 JD + 个人背景给出真实市场水位与匹配差距；
 *    - DEEP_JD：基于用户主动抽样拉取的代表岗完整 JD 正文，生成《一页看懂这个岗位》。
 */
@Slf4j
@Service
public class ExploreAiAdvisorService {

    @FunctionalInterface
    public interface LlmCaller {
        AiService.AiChatResult call(String systemPrompt, String userPrompt, boolean expectJson, int timeoutSeconds);
    }

    private static final int AI_TIMEOUT_SECONDS = 75;
    private static final int AI_REPAIR_TIMEOUT_SECONDS = 40;
    private static final int MAX_RESUME_SNIPPET_CHARS = 1800;
    private static final int MAX_SAMPLE_JDS = 8;
    private static final int MAX_JD_CHARS_EACH = 700;

    private static final String DIRECTION_SYSTEM_PROMPT = """
            你是「择栖 ZeQi」本地求职决策工作台的职业探索参谋，服务对象覆盖全行业求职者（包括应届大学生、实习生、待业转行人员和在职看机会人群，绝不默认假定对方是程序员）。
            你的任务是根据用户描述的兴趣、已有技能/经历/诉求（以及可选提供的脱敏简历摘要），帮对方拆解出 3 到 5 个现实可落地、在招聘网站上真实搜得到的求职探索方向。

            【必须严格遵守的硬约束】
            1. 严禁编造经历：适配理由只能基于用户明确提到的专业、技能、经历或诉求，绝不替用户凭空捏造项目、实习或技能。
            2. 搜索词必须贴合招聘市场真实岗位名：每个方向给 2-3 个简短、在 Boss直聘/智联/猎聘/51job 直接能搜出精准岗位的标准词（如「内容运营」「活动策划」「客户成功」「供应链计划」「售前方案」），不要写抽象大词（如「综合发展岗」）。
            3. 说人话、不灌鸡汤：明确说出真实入门门槛（如作品集/实习/证书/学历偏好）与常见防踩坑提醒（如警惕挂运营羊头卖电销狗肉、培训贷等）。
            4. 仅输出单个严格合法的 JSON 对象，不要包含任何多余文字。

            输出 JSON Schema：
            {
              "overallSummary": "用 2-3 句话温和清晰地总结用户的核心优势与探索切入点",
              "directions": [
                {
                  "directionName": "方向名称（如：新媒体与内容运营）",
                  "fitSummary": "1-2 句说明为什么适合用户（紧扣用户真实描述）",
                  "searchKeywords": ["标准搜索词1", "标准搜索词2", "标准搜索词3"],
                  "entryThreshold": "常见入门门槛（如：看重文字/剪辑样本，应届可投，多数不限专业）",
                  "pitfallWarning": "防坑提醒（如：注意区分纯电话销售或要求自费培训的岗位）",
                  "suggestedCoreSkills": ["核心技能1", "核心技能2", "核心技能3"],
                  "suggestedCity": "如用户提到城市则填入，否则留空字符串"
                }
              ]
            }
            """;

    private static final String INSIGHT_SYSTEM_PROMPT = """
            你是「择栖 ZeQi」本地求职决策工作台的岗位情报分析参谋，服务全行业普通求职者（包含应届生与转行人士，说人话、零黑话）。
            你的任务是基于提供的「本次定向搜索样本统计分布 + 代表岗位数据（及可选完整 JD 正文）+ 求职者个人背景」，帮助用户真正看懂这个岗位/方向在真实市场里长什么样。

            【必须严格遵守的硬约束】
            1. 严格忠于给定样本：薪资、门槛、技能判断必须与提供的样本数据一致，严禁编造未出现的数字或大厂政策。
            2. 诚实声明样本与 JD 覆盖局限：
               - 若有效薪资样本 < 15，必须在 sampleDisclaimer 中明确提示样本量偏少仅供趋势参考；
               - 若处于 OVERVIEW 模式且完整 JD 正文样本 < 3 条，必须在 dailyWorkPlainText 与 sampleDisclaimer 中坦诚说明当前主要依据列表概览与标签推断，建议用户点击「抽样拉取代表岗完整 JD」后再看细化职责，严禁假装读过完整 JD。
            3. 零编造个人差距与准备建议：给用户的优劣势对比、1-2 周准备行动和简历突出点，严禁教唆虚构经历或造假数据。
            4. 仅输出单个严格合法的 JSON 对象，不要包含额外文字。

            输出 JSON Schema：
            {
              "headline": "一句话点破这个方向/岗位当前市场格局（<= 36 字）",
              "marketVerdict": "2-4 句话说清楚当前薪资水位、经验学历门槛、平台差异与竞争直觉",
              "dailyWorkPlainText": "用大白话讲清楚这个岗位日常实际在干什么（让没干过这行的应届生也能秒懂）",
              "coreRequirements": ["高频硬门槛/核心必备项1", "核心必备项2", "核心必备项3"],
              "bonusSkills": ["常见加分项1", "加分项2"],
              "hiddenRisks": ["从样本中看到的隐性雷区或注意事项1", "注意事项2"],
              "personalGapSummary": "结合用户描述/脱敏简历，客观指出已有优势与明显短板（未提供背景时给出通用应届/转行参考）",
              "prepActionPlan": ["未来 1-2 周可落地的低成本准备动作1", "动作2", "动作3"],
              "interviewTopics": ["面试高频可能问到的实操问题/话题1", "话题2", "话题3"],
              "sampleDisclaimer": "样本量、JD 覆盖率与使用边界的诚实说明"
            }
            """;

    private static final String REPAIR_SYSTEM_PROMPT = """
            你是严格的 JSON 修复器。请将损坏的模型输出修复为单个严格合法的 JSON 对象，保持原意不编造内容，仅输出纯 JSON。
            """;

    private final ConfigService configService;
    private volatile LlmCaller llmCaller;
    private volatile boolean customCallerInjected;

    @Autowired(required = false)
    private UserResumeService userResumeService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private ResumeResolutionService resumeResolutionService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired
    public ExploreAiAdvisorService(
            @Autowired(required = false) AiService aiService,
            @Autowired(required = false) ConfigService configService
    ) {
        this.configService = configService;
        this.llmCaller = aiService != null ? aiService::sendChatCompletion : null;
        this.customCallerInjected = false;
    }

    public void setLlmCallerForTesting(LlmCaller caller) {
        this.llmCaller = caller;
        this.customCallerInjected = (caller != null);
    }

    public void setResumeResolutionServiceForTesting(ResumeResolutionService resumeResolutionService) {
        this.resumeResolutionService = resumeResolutionService;
    }

    public void setJobTrackServiceForTesting(JobTrackService jobTrackService) {
        this.jobTrackService = jobTrackService;
    }

    public boolean isAiConfigured() {
        if (customCallerInjected && llmCaller != null) return true;
        if (configService == null || llmCaller == null) return false;
        try {
            return isNonBlank(configService.getConfigValue("BASE_URL"))
                    && isNonBlank(configService.getConfigValue("API_KEY"))
                    && isNonBlank(configService.getConfigValue("MODEL"));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * T-47 搜索前：AI 帮我找方向（输出 3-5 张方向卡与可直接点搜的搜索词胶囊）。
     */
    public DirectionExploreResponse exploreDirections(DirectionExploreRequest req) {
        if (req == null) throw new IllegalArgumentException("请求参数不能为空");
        String desc = safeTrim(req.getSelfDescription());
        String resumeSnippet = req.isIncludeResume()
                ? loadSanitizedResumeSnippet(req.getResumeId(), req.getTrackId())
                : "";
        if (desc.isEmpty() && resumeSnippet.isEmpty()) {
            throw new IllegalArgumentException("请简单描述你想做什么或擅长什么，或先勾选附带一份本机简历");
        }
        if (!isAiConfigured()) {
            throw new IllegalStateException("尚未配置大模型 API Key，请前往「设置 → AI 与模型配置」填写后再使用 AI 探索方向");
        }

        String sanitizedDesc = ResumeSanitizer.sanitizeForExternalAi(desc);
        String sanitizedCity = ResumeSanitizer.sanitizeField(safeTrim(req.getPreferredCity()));

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("【求职者自我描述与偏好】\n");
        userPrompt.append(sanitizedDesc.isEmpty() ? "（未单独输入文字，请依据下方脱敏简历推荐方向）" : sanitizedDesc).append("\n\n");
        if (!sanitizedCity.isEmpty()) {
            userPrompt.append("【期望城市】").append(sanitizedCity).append("\n\n");
        }
        if (!resumeSnippet.isEmpty()) {
            userPrompt.append("【本机脱敏简历摘要】\n").append(resumeSnippet).append("\n\n");
        }
        userPrompt.append("请输出 3 到 5 个最靠谱、可直接在招聘平台搜索验证的具体岗位方向，严格按 JSON Schema 返回。");

        AiService.AiChatResult raw = invokeJsonWithRepair(DIRECTION_SYSTEM_PROMPT, userPrompt.toString());
        JSONObject root = parseJsonObject(raw.content());
        List<DirectionCardDto> cards = parseDirectionCards(root.optJSONArray("directions"), sanitizedCity);
        if (cards.isEmpty()) {
            throw new IllegalStateException("AI 未能返回有效的方向建议，请补充几句你的专业、技能或偏好后重试");
        }

        return DirectionExploreResponse.builder()
                .overallSummary(cleanText(root.optString("overallSummary", ""), 400))
                .directions(cards)
                .resumeIncluded(!resumeSnippet.isEmpty())
                .modelUsed(raw.modelUsed())
                .generatedAt(LocalDateTime.now())
                .build();
    }

    /**
     * T-47 搜索后：两档 AI 岗位全景分析（OVERVIEW / DEEP_JD）。
     */
    public ExploreAiInsightResponse analyzeSearchResults(ExploreAiInsightRequest req) {
        if (req == null) throw new IllegalArgumentException("分析请求不能为空");
        List<ExploreJobItemDto> items = req.getItems() != null ? req.getItems() : List.of();
        if (items.isEmpty()) {
            throw new IllegalArgumentException("请先完成一次定向寻岗获得岗位样本，再生成 AI 岗位透视");
        }
        if (!isAiConfigured()) {
            throw new IllegalStateException("尚未配置大模型 API Key，请前往「设置 → AI 与模型配置」填写后再生成 AI 分析");
        }

        ExploreSearchAnalyticsDto analytics = req.getAnalytics() != null
                ? req.getAnalytics()
                : ExploreSearchService.computeAnalytics(items);
        String resumeSnippet = req.isIncludeResume()
                ? loadSanitizedResumeSnippet(req.getResumeId(), req.getTrackId())
                : "";
        String sanitizedSelf = ResumeSanitizer.sanitizeForExternalAi(safeTrim(req.getSelfDescription()));

        int jdSampleCount = 0;
        List<ExploreJobItemDto> jdItems = new ArrayList<>();
        List<ExploreJobItemDto> cardItems = new ArrayList<>();
        for (ExploreJobItemDto item : items) {
            if (item == null) continue;
            if (item.isHasFullJd() && isNonBlank(item.getJobDescription())) {
                jdSampleCount++;
                if (jdItems.size() < MAX_SAMPLE_JDS) jdItems.add(item);
            } else if (cardItems.size() < 12) {
                cardItems.add(item);
            }
        }
        String mode = ("DEEP_JD".equalsIgnoreCase(safeTrim(req.getMode())) && jdSampleCount > 0)
                ? "DEEP_JD" : "OVERVIEW";

        StringBuilder prompt = new StringBuilder();
        prompt.append("【本次搜索主题】")
                .append("公司=").append(nonEmptyOr(req.getCompany(), "不限"))
                .append("，岗位=").append(nonEmptyOr(req.getRole(), "不限"))
                .append("，城市=").append(nonEmptyOr(req.getCity(), "全国/不限"))
                .append("，分析档位=").append(mode).append("\n\n");

        prompt.append("【聚合样本统计摘要（严格真实数据）】\n");
        prompt.append("- 总样本数：").append(analytics.getTotalCount())
                .append("，覆盖平台数：").append(analytics.getPlatformCount())
                .append("，含完整 JD 正文样本数：").append(jdSampleCount).append("\n");
        prompt.append("- 有效薪资样本数：").append(analytics.getSalaryValidCount());
        if (analytics.getSalaryMedianK() != null) {
            prompt.append("，P25=").append(analytics.getSalaryP25K()).append("K")
                    .append("，中位数=").append(analytics.getSalaryMedianK()).append("K")
                    .append("，P75=").append(analytics.getSalaryP75K()).append("K");
        }
        prompt.append("\n");
        if (analytics.getPlatformComparisons() != null && !analytics.getPlatformComparisons().isEmpty()) {
            prompt.append("- 各平台分布：");
            for (PlatformComparisonDto pc : analytics.getPlatformComparisons()) {
                prompt.append(pc.getPlatformLabel()).append("(").append(pc.getJobCount()).append("岗");
                if (pc.getSalaryMedianK() != null) prompt.append(", 中位").append(pc.getSalaryMedianK()).append("K");
                prompt.append(") ");
            }
            prompt.append("\n");
        }
        appendBucketLine(prompt, "经验门槛", analytics.getExperienceBuckets());
        appendBucketLine(prompt, "学历门槛", analytics.getDegreeBuckets());
        appendBucketLine(prompt, "高频技能/标签", analytics.getTopSkills());
        prompt.append("\n");

        if (!jdItems.isEmpty()) {
            prompt.append("【代表性岗位完整 JD 样本（已脱敏）】\n");
            int idx = 1;
            for (ExploreJobItemDto j : jdItems) {
                prompt.append(idx++).append(". [").append(nonEmptyOr(j.getPlatformLabel(), j.getPlatform())).append("] ")
                        .append(safeTrim(j.getCompanyName())).append(" · ").append(safeTrim(j.getJobName()))
                        .append(" | 薪资:").append(nonEmptyOr(j.getSalary(), "面议"))
                        .append(" | 门槛:").append(nonEmptyOr(j.getExperience(), "-")).append("/").append(nonEmptyOr(j.getDegree(), "-"))
                        .append("\n   JD正文：")
                        .append(truncate(ResumeSanitizer.sanitizeForExternalAi(j.getJobDescription()), MAX_JD_CHARS_EACH))
                        .append("\n");
            }
            prompt.append("\n");
        }

        if (!cardItems.isEmpty()) {
            prompt.append("【代表性列表卡片概览（无完整 JD 正文）】\n");
            int idx = 1;
            for (ExploreJobItemDto j : cardItems) {
                prompt.append(idx++).append(". [").append(nonEmptyOr(j.getPlatformLabel(), j.getPlatform())).append("] ")
                        .append(safeTrim(j.getCompanyName())).append(" · ").append(safeTrim(j.getJobName()))
                        .append(" | 薪资:").append(nonEmptyOr(j.getSalary(), "面议"))
                        .append(" | 地点:").append(nonEmptyOr(j.getLocation(), "-"))
                        .append(" | 门槛:").append(nonEmptyOr(j.getExperience(), "-")).append("/").append(nonEmptyOr(j.getDegree(), "-"));
                if (j.getJobLabels() != null && !j.getJobLabels().isEmpty()) {
                    prompt.append(" | 标签:").append(String.join("、", j.getJobLabels().stream().limit(6).toList()));
                }
                prompt.append("\n");
            }
            prompt.append("\n");
        }

        if (!sanitizedSelf.isEmpty() || !resumeSnippet.isEmpty()) {
            prompt.append("【求职者自身背景（已脱敏）】\n");
            if (!sanitizedSelf.isEmpty()) prompt.append("自述：").append(sanitizedSelf).append("\n");
            if (!resumeSnippet.isEmpty()) prompt.append("简历摘要：").append(resumeSnippet).append("\n");
            prompt.append("\n");
        }

        prompt.append("请严格按 JSON Schema 生成客观、说人话的岗位全景分析。");

        AiService.AiChatResult raw = invokeJsonWithRepair(INSIGHT_SYSTEM_PROMPT, prompt.toString());
        JSONObject root = parseJsonObject(raw.content());

        String disclaimer = cleanText(root.optString("sampleDisclaimer", ""), 320);
        if (disclaimer.isEmpty()) {
            if (jdSampleCount < 3) {
                disclaimer = "本次分析基于 " + analytics.getTotalCount() + " 条搜索样本（其中含完整 JD 正文 "
                        + jdSampleCount + " 条），职责解读以概览为主，建议抽样拉取 3-5 条代表岗完整 JD 后查看深拆。";
            } else if (analytics.isLowSampleWarning()) {
                disclaimer = analytics.getLowSampleMessage();
            } else {
                disclaimer = "基于本次 " + analytics.getTotalCount() + " 条聚合样本与 " + jdSampleCount + " 份真实 JD 正文生成，仅供求职决策参考。";
            }
        }

        return ExploreAiInsightResponse.builder()
                .mode(mode)
                .headline(cleanText(root.optString("headline", ""), 100))
                .marketVerdict(cleanText(root.optString("marketVerdict", ""), 600))
                .dailyWorkPlainText(cleanText(root.optString("dailyWorkPlainText", ""), 700))
                .coreRequirements(readStringList(root.optJSONArray("coreRequirements"), 6, 120))
                .bonusSkills(readStringList(root.optJSONArray("bonusSkills"), 5, 100))
                .hiddenRisks(readStringList(root.optJSONArray("hiddenRisks"), 5, 160))
                .personalGapSummary(cleanText(root.optString("personalGapSummary", ""), 500))
                .prepActionPlan(readStringList(root.optJSONArray("prepActionPlan"), 5, 160))
                .interviewTopics(readStringList(root.optJSONArray("interviewTopics"), 6, 140))
                .sampleDisclaimer(disclaimer)
                .totalSampleCount(analytics.getTotalCount())
                .jdSampleCount(jdSampleCount)
                .resumeIncluded(!resumeSnippet.isEmpty())
                .modelUsed(raw.modelUsed())
                .generatedAt(LocalDateTime.now())
                .build();
    }

    private String loadSanitizedResumeSnippet(Long resumeId, Long trackId) {
        if (resumeResolutionService != null) {
            try {
                Long explicitResumeId = (resumeId != null && resumeId > 0) ? resumeId : null;
                Long effectiveTrackId = (trackId != null && trackId > 0) ? trackId : null;
                if (effectiveTrackId == null && jobTrackService != null) {
                    try {
                        effectiveTrackId = jobTrackService.resolveTrackIdOrDefault(null);
                    } catch (Exception ignored) {}
                }
                ResumeResolutionService.ResumeContext ctx = new ResumeResolutionService.ResumeContext(
                        explicitResumeId,
                        null,
                        null,
                        null,
                        null,
                        effectiveTrackId != null && effectiveTrackId > 0 ? String.valueOf(effectiveTrackId) : null
                );
                ResumeResolutionService.ResolvedResumeSnapshot snapshot = resumeResolutionService.resolve(ctx);
                if (snapshot != null) {
                    if (isNonBlank(snapshot.sanitizedResumeText())) {
                        return truncate(ResumeSanitizer.sanitizeForExternalAi(snapshot.sanitizedResumeText()), MAX_RESUME_SNIPPET_CHARS);
                    }
                    if (snapshot.resumeId() != null && snapshot.resumeId() > 0 && userResumeService != null) {
                        UserResumeService.ResumeDetailResult detail = userResumeService.getResumeDetail(snapshot.resumeId());
                        if (detail != null) {
                            String text = isNonBlank(detail.sanitizedText()) ? detail.sanitizedText() : detail.summaryText();
                            if (isNonBlank(text)) {
                                return truncate(ResumeSanitizer.sanitizeForExternalAi(text), MAX_RESUME_SNIPPET_CHARS);
                            }
                        }
                    }
                }
                return "";
            } catch (ResumeResolutionService.SelectedResumeMissingException e) {
                throw e;
            } catch (Exception e) {
                log.debug("通过 ResumeResolutionService 按求职方向解析简历失败: {}", e.getMessage());
                return "";
            }
        }
        if (userResumeService != null) {
            try {
                Long targetId = resumeId;
                if (targetId == null || targetId <= 0) {
                    var list = userResumeService.listResumes();
                    if (list != null) {
                        for (ResumeModels.ResumeSummaryDto r : list) {
                            if (r != null && r.isActive() && ResumeModels.KIND_MASTER.equalsIgnoreCase(r.getResumeKind())) {
                                targetId = r.getId();
                                break;
                            }
                        }
                        if ((targetId == null || targetId <= 0) && !list.isEmpty() && list.get(0) != null) {
                            targetId = list.get(0).getId();
                        }
                    }
                }
                if (targetId != null && targetId > 0) {
                    UserResumeService.ResumeDetailResult detail = userResumeService.getResumeDetail(targetId);
                    if (detail != null) {
                        String text = isNonBlank(detail.sanitizedText()) ? detail.sanitizedText() : detail.summaryText();
                        if (isNonBlank(text)) {
                            return truncate(ResumeSanitizer.sanitizeForExternalAi(text), MAX_RESUME_SNIPPET_CHARS);
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("读取脱敏简历摘要失败，回退偏好简历正文: {}", e.getMessage());
            }
        }
        if (preferenceProfileService != null) {
            try {
                var profile = preferenceProfileService.getOrCreateActiveProfile();
                if (profile != null && isNonBlank(profile.getResumeText())) {
                    return truncate(ResumeSanitizer.sanitizeForExternalAi(profile.getResumeText()), MAX_RESUME_SNIPPET_CHARS);
                }
            } catch (Exception ignored) {}
        }
        return "";
    }

    private AiService.AiChatResult invokeJsonWithRepair(String systemPrompt, String userPrompt) {
        LlmCaller caller = this.llmCaller;
        if (caller == null) throw new IllegalStateException("AI 服务未就绪");
        AiService.AiChatResult first = caller.call(systemPrompt, userPrompt, true, AI_TIMEOUT_SECONDS);
        if (first == null || !isNonBlank(first.content())) {
            throw new IllegalStateException("AI 未返回有效内容，请稍后重试");
        }
        try {
            parseJsonObject(first.content());
            return first;
        } catch (Exception ignored) {
            AiService.AiChatResult repaired = caller.call(
                    REPAIR_SYSTEM_PROMPT,
                    "请修复为合法 JSON 对象：\n" + first.content(),
                    true,
                    AI_REPAIR_TIMEOUT_SECONDS
            );
            if (repaired != null && isNonBlank(repaired.content())) {
                return repaired;
            }
            return first;
        }
    }

    private static JSONObject parseJsonObject(String raw) {
        String cleaned = safeTrim(raw)
                .replaceAll("(?is)^```(?:json)?\\s*", "")
                .replaceAll("(?is)\\s*```\\s*$", "")
                .trim();
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start >= 0 && end > start) {
            cleaned = cleaned.substring(start, end + 1);
        }
        return new JSONObject(cleaned);
    }

    private static List<DirectionCardDto> parseDirectionCards(JSONArray arr, String fallbackCity) {
        List<DirectionCardDto> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length() && out.size() < 5; i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String name = cleanText(obj.optString("directionName", ""), 48);
            List<String> keywords = readStringList(obj.optJSONArray("searchKeywords"), 4, 24);
            if (name.isEmpty() || keywords.isEmpty()) continue;
            String city = cleanText(obj.optString("suggestedCity", ""), 24);
            if (city.isEmpty()) city = fallbackCity;
            out.add(DirectionCardDto.builder()
                    .directionName(name)
                    .fitSummary(cleanText(obj.optString("fitSummary", ""), 240))
                    .searchKeywords(keywords)
                    .entryThreshold(cleanText(obj.optString("entryThreshold", ""), 180))
                    .pitfallWarning(cleanText(obj.optString("pitfallWarning", ""), 180))
                    .suggestedCoreSkills(readStringList(obj.optJSONArray("suggestedCoreSkills"), 6, 28))
                    .suggestedCity(city)
                    .build());
        }
        return out;
    }

    private static void appendBucketLine(StringBuilder sb, String title, List<BucketCountDto> buckets) {
        if (buckets == null || buckets.isEmpty()) return;
        sb.append("- ").append(title).append("：");
        int shown = 0;
        for (BucketCountDto b : buckets) {
            if (b == null || b.getCount() <= 0 || shown >= 8) continue;
            if (shown > 0) sb.append("、");
            sb.append(b.getLabel()).append("(").append(b.getCount()).append(")");
            shown++;
        }
        sb.append("\n");
    }

    private static List<String> readStringList(JSONArray arr, int maxCount, int maxLen) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (arr != null) {
            for (int i = 0; i < arr.length() && set.size() < maxCount; i++) {
                String s = cleanText(arr.optString(i, ""), maxLen);
                if (!s.isEmpty()) set.add(s);
            }
        }
        return new ArrayList<>(set);
    }

    private static String cleanText(String raw, int maxLen) {
        String s = safeTrim(raw).replaceAll("\\s+", " ");
        if (s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "…";
    }

    private static String truncate(String raw, int maxLen) {
        String s = safeTrim(raw);
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "…";
    }

    private static String nonEmptyOr(String val, String fallback) {
        return isNonBlank(val) ? val.trim() : fallback;
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }
}
