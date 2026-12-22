package com.zeqi.application.mcp;

import com.zeqi.application.toolfacade.ToolRiskLevel;
import com.zeqi.application.toolfacade.ZeQiToolFacade;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 择栖本地 MCP Server 工具目录（定稿 9 工具 MVP）与 4 个内置 Prompts 定义。
 * <p>
 * 永久禁区（绝不在此注册）：自动打招呼、单投/批投、代回 HR、读取 Cookie/API Key、
 * 修改密码锁或求职偏好、拉黑公司、覆盖母版简历、绕过风控参数、删库或停机。
 */
@Component
public class McpToolCatalog {

    public record ToolDefinition(
            String name,
            String title,
            String description,
            ToolRiskLevel riskLevel,
            boolean idempotent,
            boolean openWorld,
            Map<String, Object> inputSchema
    ) {
        public Map<String, Object> toMcpSchema() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("description", description);
            m.put("inputSchema", inputSchema);
            Map<String, Object> annotations = new LinkedHashMap<>();
            annotations.put("title", title);
            annotations.put("readOnlyHint", riskLevel == ToolRiskLevel.L0_READ_ONLY);
            annotations.put("destructiveHint", false);
            annotations.put("idempotentHint", idempotent);
            annotations.put("openWorldHint", openWorld);
            m.put("annotations", annotations);
            return m;
        }
    }

    public record PromptArgument(String name, String description, boolean required) {}

    public record PromptDefinition(
            String name,
            String description,
            List<PromptArgument> arguments
    ) {
        public Map<String, Object> toMcpSchema() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("description", description);
            List<Map<String, Object>> args = new ArrayList<>();
            for (PromptArgument a : arguments) {
                Map<String, Object> am = new LinkedHashMap<>();
                am.put("name", a.name());
                am.put("description", a.description());
                am.put("required", a.required());
                args.add(am);
            }
            m.put("arguments", args);
            return m;
        }
    }

    private final Map<String, ToolDefinition> tools = new LinkedHashMap<>();
    private final Map<String, PromptDefinition> prompts = new LinkedHashMap<>();

    public McpToolCatalog() {
        registerTools();
        registerPrompts();
    }

    public List<Map<String, Object>> listMcpTools(boolean writeAllowed) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ToolDefinition def : tools.values()) {
            if (!writeAllowed && def.riskLevel() != ToolRiskLevel.L0_READ_ONLY) {
                continue;
            }
            out.add(def.toMcpSchema());
        }
        return out;
    }

    public Optional<ToolDefinition> findTool(String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        return Optional.ofNullable(tools.get(name.trim()));
    }

    public List<Map<String, Object>> listMcpPrompts() {
        return prompts.values().stream().map(PromptDefinition::toMcpSchema).toList();
    }

    public Map<String, Object> renderPrompt(String name, Map<String, Object> rawArgs) {
        PromptDefinition def = prompts.get(name);
        if (def == null) {
            throw new IllegalArgumentException("未知的 Prompt：" + name);
        }
        Map<String, Object> args = rawArgs != null ? rawArgs : Map.of();
        String userText = switch (name) {
            case "daily_job_brief" -> {
                String trackId = strArg(args, "track_id");
                String trackHint = trackId != null ? "（聚焦求职方向 track_id=" + trackId + "）" : "";
                yield "请作为我的理性求职参谋" + trackHint + "：先调用 zeqi_get_daily_status 查看今日投递漏斗、待我回复 HR、沉默会话、近期截止与平台健康状态，"
                        + "再调用 zeqi_list_jobs(min_grade=\"A\", status=\"NEW\", limit=10) 挑选最新高分未投岗位。"
                        + "请输出简洁、反焦虑的《今日求职简报》：1）最急需处理的 3 件事；2）最值得优先看的 3-5 个新岗（附 job_ref 与未知维度提醒）；3）今日 1 个可立刻落地的小行动。";
            }
            case "evaluate_job_deeply" -> {
                String jobRef = requireStrArg(args, "job_ref");
                yield "请深度剖析岗位 " + jobRef + "：依次调用 zeqi_get_job_detail(job_ref=\"" + jobRef + "\")、zeqi_get_resume() 与 zeqi_market_insights()。"
                        + "严守「诚实未知、零编造」原则：1）对照我的真实经历列出核心匹配点与真实短板；2）对比本地同方向 P25/中位/P75 薪资水位与异动历史；"
                        + "3）针对当前 UNKNOWN 维度和潜在风险给出向 HR 核实的 5 个高价值问题；4）给出明确建议（优先投 / 先核实再投 / 保底 / 跳过）。"
                        + "若我后续补充了外部背调或沟通信息，可经我确认后用 zeqi_save_job_intel 回写择栖。";
            }
            case "tailor_resume_for_job" -> {
                String jobRef = requireStrArg(args, "job_ref");
                String trackId = strArg(args, "track_id");
                String trackClause = trackId != null ? "（track_id=" + trackId + "）" : "";
                yield "请为岗位 " + jobRef + trackClause + " 生成零编造的简历优化方案与专属开场白："
                        + "先调用 zeqi_get_job_detail(job_ref=\"" + jobRef + "\") 和 zeqi_get_resume() 获取脱敏简历快照。"
                        + "严格基于真实经历，禁止编造项目、学历或数字（缺量化指标请用 [待补充真实数据，如：...] 占位），输出："
                        + "1）一句话投递定位；2）JD 关键词对齐矩阵（MATCHED/EMPHASIZE/GAP）；3）原文→建议改写对照清单；4）克制真诚的专属开场白。"
                        + "如当前已开启写入权限且我确认满意，请调用 zeqi_save_resume_advice 回写至择栖「AI 岗位优化建议」工作台。";
            }
            case "offer_negotiation_advisor" -> {
                String jobRef = requireStrArg(args, "job_ref");
                yield "请为岗位 " + jobRef + " 制定谈薪与入职决策参考："
                        + "先调用 zeqi_get_job_detail(job_ref=\"" + jobRef + "\") 读取 JD、已有结构化情报（实聊薪资/作息/年终）与公司背调，再调用 zeqi_market_insights() 获取同城同方向 P25/中位/P75 薪资基准。"
                        + "请帮我测算折合有效时薪、给出期望报价区间/保底线/可谈替代条款（签字费、试用期不打折、职级、年终口径）与入职前避坑检查清单。";
            }
            default -> throw new IllegalArgumentException("未知的 Prompt：" + name);
        };

        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("content", Map.of("type", "text", "text", userText));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("description", def.description());
        result.put("messages", List.of(msg));
        return result;
    }

    private void registerTools() {
        // 1. 查：市场行情
        register(new ToolDefinition(
                ZeQiToolFacade.TOOL_MARKET_INSIGHTS,
                "市场行情摸底",
                "【查 · 只读】返回本地聚合的同城/跨平台市场行情：P25/中位数/P75 薪资分位、技能热榜 TOP20、平台水位对比与样本置信度。",
                ToolRiskLevel.L0_READ_ONLY,
                true,
                false,
                objSchema(
                        mapOf(
                                "city", prop("string", "可选，城市筛选，如 深圳 / 上海 / 南宁"),
                                "track_or_keyword", prop("string", "可选，求职方向 ID、方向名称或岗位关键词，如 1 / Java后端 / AI产品"),
                                "platform", prop("string", "可选，指定单个平台（boss/zhilian/liepin/job51/soe/wpin/gxrc），留空默认全平台聚合")
                        ),
                        List.of(),
                        false
                )
        ));

        // 2. 择：求职方向列表
        register(new ToolDefinition(
                ZeQiToolFacade.TOOL_LIST_TRACKS,
                "求职方向与权重配置",
                "【择 · 只读】列出当前所有求职方向（Job Track）配置、期望城市与薪资、核心技能、排雷词、10 维评分权重及已匹配岗位统计。",
                ToolRiskLevel.L0_READ_ONLY,
                true,
                false,
                objSchema(
                        mapOf("include_disabled", prop("boolean", "可选，是否包含已停用的方向，默认 false")),
                        List.of(),
                        false
                )
        ));

        // 3. 择：分页岗位摘要
        register(new ToolDefinition(
                ZeQiToolFacade.TOOL_LIST_JOBS,
                "筛选本地岗位摘要",
                "【择 · 只读】分页返回本地精简岗位摘要（含跨平台 job_ref、总分/分档、未知维度数、星标/跟进态，不吐长 JD）。",
                ToolRiskLevel.L0_READ_ONLY,
                true,
                false,
                objSchema(
                        mapOf(
                                "track_id", prop("integer", "可选，按求职方向 ID 过滤并读取该方向独立评分"),
                                "platform", prop("string", "可选，限定平台（boss/zhilian/liepin/job51/soe/wpin/gxrc 或 all）"),
                                "min_grade", enumProp("可选，最低分档过滤", List.of("S", "A", "B", "C", "D")),
                                "status", enumProp("可选，状态筛选（默认 ACTIVE 排除已忽略与停招）",
                                        List.of("ACTIVE", "NEW", "STARRED", "APPLIED", "INTERVIEWING", "OFFER", "IGNORED", "ALL")),
                                "keyword", prop("string", "可选，按标题/公司/标签/地点模糊筛选"),
                                "company", prop("string", "可选，按公司名模糊筛选"),
                                "sort_by", enumProp("可选，排序方式，默认 score", List.of("score", "latest")),
                                "limit", intProp("可选，每页条数，默认 20，最大 50", 1, 50),
                                "offset", intProp("可选，分页偏移量，默认 0", 0, 10000)
                        ),
                        List.of(),
                        false
                )
        ));

        // 4. 择/研：单岗完整详情
        register(new ToolDefinition(
                ZeQiToolFacade.TOOL_GET_JOB_DETAIL,
                "岗位完整档案详情",
                "【择/研 · 只读】按需获取单个岗位的完整 JD、10 维打分拆解与未知维度、薪资/急招/JD 异动历史、已有情报日志、公司背调缓存与投后状态。",
                ToolRiskLevel.L0_READ_ONLY,
                true,
                false,
                objSchema(
                        mapOf(
                                "job_ref", prop("string", "推荐，zeqi_list_jobs 返回的跨平台复合句柄，如 boss:<jobKey>"),
                                "platform", prop("string", "可选，与 job_id / job_key 搭配定位"),
                                "job_id", prop("integer", "可选，平台表主键 ID（建议优先用 job_ref 防跨平台撞 ID）"),
                                "job_key", prop("string", "可选，平台内岗位唯一键"),
                                "track_id", prop("integer", "可选，读取指定求职方向的评分报告")
                        ),
                        List.of(),
                        false
                )
        ));

        // 5. 择/研：强制脱敏简历快照
        register(new ToolDefinition(
                ZeQiToolFacade.TOOL_GET_RESUME,
                "脱敏简历快照",
                "【择/研 · 只读 · 永久强制脱敏】返回当前主用或指定求职方向绑定母版经 ResumeSanitizer 脱敏后的简历结构化画像与正文，绝不暴露姓名/手机号/邮箱/原件路径。",
                ToolRiskLevel.L0_READ_ONLY,
                true,
                false,
                objSchema(
                        mapOf("track_id", prop("integer", "可选，按求职方向解析对应绑定的母版简历")),
                        List.of(),
                        false
                )
        ));

        // 6. 择/日常：每日态势总览
        register(new ToolDefinition(
                ZeQiToolFacade.TOOL_GET_DAILY_STATUS,
                "每日求职态势总览",
                "【择 · 只读】一页聚合投递漏斗统计、待我回复 HR 会话、沉默超时提醒、近期面试/央国企截止、常拒原因 Top3 及 7 平台登录/风控健康状态。",
                ToolRiskLevel.L0_READ_ONLY,
                true,
                false,
                objSchema(
                        mapOf(
                                "silent_days", intProp("可选，对方沉默判定天数，默认 3", 1, 30),
                                "limit", intProp("可选，待处理明细上限，默认 15，最大 30", 1, 30)
                        ),
                        List.of(),
                        false
                )
        ));

        // 7. 查（L1）：受控额度只读探索寻岗
        register(new ToolDefinition(
                ZeQiToolFacade.TOOL_EXPLORE_JOBS,
                "受控探索寻岗",
                "【查 · 控量只读探索】先毫秒级搜本地库；传 live=true 时触发一次严格受控第 1 页只读探索抓实时样本（不污染主库、服从风控冷却与 30 秒节流、绝不支持绕过限额）。",
                ToolRiskLevel.L1_CONTROLLED_EXPLORE_OR_WRITE,
                false,
                true,
                objSchema(
                        mapOf(
                                "city", prop("string", "可选，目标城市，如 深圳 / 杭州"),
                                "keyword", prop("string", "岗位关键词（与 company 至少填一项）"),
                                "company", prop("string", "目标公司名（与 keyword 至少填一项）"),
                                "platforms", arrayProp("可选，参与实时探索的平台列表（如 [\"boss\",\"zhilian\"]）", "string"),
                                "live", prop("boolean", "可选，默认 false 仅查本地库；true 时在冷却允许下触发第 1 页实时只读拉取"),
                                "track_id", prop("integer", "可选，按指定方向做纯内存 0-Key 预览打分")
                        ),
                        List.of(),
                        false
                )
        ));

        // 8. 研（L1）：情报回写 + 可选增量重评
        register(new ToolDefinition(
                ZeQiToolFacade.TOOL_SAVE_JOB_INTEL,
                "回写岗位情报并重评",
                "【研 · 决策回写】把外部联网背调、HR 聊天或面试新情报写回择栖「一岗一档」（可附结构化薪资/作息与公司备注），本机有 AI Key 时自动入队增量重评。",
                ToolRiskLevel.L1_CONTROLLED_EXPLORE_OR_WRITE,
                false,
                false,
                objSchema(
                        mapOf(
                                "job_ref", prop("string", "目标岗位复合句柄，如 boss:<jobKey>"),
                                "platform", prop("string", "可选，与 job_id 搭配"),
                                "job_id", prop("integer", "可选，平台内岗位 ID"),
                                "job_key", prop("string", "可选，平台内 job_key"),
                                "source_type", enumProp("情报来源类型，默认 USER_INVESTIGATION",
                                        List.of("HR_CHAT", "INTERVIEW_ROUND_1", "INTERVIEW_ROUND_2", "INTERVIEW_HR", "OFFER_TERMS", "USER_INVESTIGATION")),
                                "title", prop("string", "简短标题，系统自动加 [MCP] 来源前缀"),
                                "content", prop("string", "情报正文或外部背调摘要（最多 3000 字）"),
                                "structured_facts", objSchema(
                                        mapOf(
                                                "monthlySalaryK", prop("number", "实聊税前月薪（单位 K）"),
                                                "salaryMonths", prop("number", "年度发放月数（如 14）"),
                                                "annualBonusK", prop("number", "额外年终/签字费（单位 K）"),
                                                "probationDiscountPct", prop("integer", "试用期薪资比例（如 100 或 80）"),
                                                "workSchedule", prop("string", "作息档位：965 / FLEXIBLE / 995 / BIG_SMALL / 996 / OTHER"),
                                                "weeklyWorkHours", prop("number", "自定义周工时"),
                                                "commuteMinutesOneWay", prop("integer", "单程通勤分钟数"),
                                                "teamSize", prop("string", "团队规模"),
                                                "reportTo", prop("string", "汇报对象/层级"),
                                                "benefitsSummary", prop("string", "五险一金与福利说明"),
                                                "otherTerms", prop("string", "其他关键条款")
                                        ),
                                        List.of(),
                                        true
                                ),
                                "company_note", prop("string", "可选，同步写入该公司跨平台共享背调备注（最多 1500 字）"),
                                "trigger_reeval", prop("boolean", "可选，默认 true；本机有 AI Key 时入队增量重评，0-Key 时温和跳过"),
                                "track_id", prop("integer", "可选，重评关联的求职方向 ID")
                        ),
                        List.of(),
                        false
                )
        ));

        // 9. 研（L1）：简历改写建议与开场白回写
        register(new ToolDefinition(
                ZeQiToolFacade.TOOL_SAVE_RESUME_ADVICE,
                "回写简历改写建议与开场白",
                "【研 · 决策回写】把针对该岗生成的零编造简历改写对照清单、JD 关键词对齐与专属开场白回写至择栖「简历中心 → AI 岗位优化建议」，绝不覆盖原始母版简历。",
                ToolRiskLevel.L1_CONTROLLED_EXPLORE_OR_WRITE,
                false,
                false,
                objSchema(
                        mapOf(
                                "job_ref", prop("string", "目标岗位复合句柄，如 boss:<jobKey>"),
                                "platform", prop("string", "可选，与 job_id 搭配"),
                                "job_id", prop("integer", "可选，平台内岗位 ID"),
                                "job_key", prop("string", "可选，平台内 job_key"),
                                "track_id", prop("integer", "可选，关联求职方向 ID"),
                                "parent_resume_id", prop("integer", "可选，来源母版简历 ID（留空自动匹配当前方向或主用母版）"),
                                "positioning_summary", prop("string", "一句话投递定位策略"),
                                "tailored_summary", prop("string", "针对该岗微调后的个人优势/简介建议"),
                                "tailored_greeting", prop("string", "专属开场白/打招呼底稿（桌面端打招呼弹窗可直接复用）"),
                                "tailored_markdown", prop("string", "可选，完整定制版 Markdown 简历草稿"),
                                "section_order_tips", arrayProp("可选，推荐模块前置排序建议", "string"),
                                "trim_suggestions", arrayProp("可选，建议弱化/精简的内容", "string"),
                                "keyword_alignments", arrayOfObjProp("可选，JD 关键词对齐矩阵", mapOf(
                                        "keyword", prop("string", "JD 关键词"),
                                        "status", enumProp("对齐状态", List.of("MATCHED", "EMPHASIZE", "GAP")),
                                        "actionHint", prop("string", "具体操作建议")
                                )),
                                "rewrite_items", arrayOfObjProp("可选，原文→建议改写对照清单（严禁虚构经历与指标）", mapOf(
                                        "section", prop("string", "所属模块，如 项目经历 / 技能栈"),
                                        "projectName", prop("string", "锚定的原简历真实项目名"),
                                        "originalFocus", prop("string", "原表述要点"),
                                        "suggestedRewrite", prop("string", "零编造建议改写（缺指标用 [待补充真实数据] 占位）"),
                                        "rationale", prop("string", "对应 JD 诉求的改写意图")
                                ))
                        ),
                        List.of(),
                        false
                )
        ));
    }

    private void registerPrompts() {
        prompts.put("daily_job_brief", new PromptDefinition(
                "daily_job_brief",
                "生成今日求职简报：汇总待回复 HR、近期面试/截止、平台健康与精选高分新岗",
                List.of(new PromptArgument("track_id", "可选，限定某个求职方向 ID", false))
        ));
        prompts.put("evaluate_job_deeply", new PromptDefinition(
                "evaluate_job_deeply",
                "深度剖析指定岗位：结合 JD、市场薪资分位、脱敏简历与异动历史给出客观判断与反问清单",
                List.of(new PromptArgument("job_ref", "必填，岗位复合句柄（如 boss:<jobKey>）", true))
        ));
        prompts.put("tailor_resume_for_job", new PromptDefinition(
                "tailor_resume_for_job",
                "零编造生成逐岗简历改写清单与专属开场白，并可选回写至择栖简历优化工作台",
                List.of(
                        new PromptArgument("job_ref", "必填，岗位复合句柄（如 boss:<jobKey>）", true),
                        new PromptArgument("track_id", "可选，关联求职方向 ID", false)
                )
        ));
        prompts.put("offer_negotiation_advisor", new PromptDefinition(
                "offer_negotiation_advisor",
                "谈薪与入职权衡参谋：结合同城薪资分位与已有结构化情报拆解报价与避坑清单",
                List.of(new PromptArgument("job_ref", "必填，岗位复合句柄（如 boss:<jobKey>）", true))
        ));
    }

    private void register(ToolDefinition def) {
        tools.put(def.name(), def);
    }

    private static Map<String, Object> objSchema(
            Map<String, Object> properties,
            List<String> required,
            boolean additionalProperties
    ) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            s.put("required", required);
        }
        s.put("additionalProperties", additionalProperties);
        return s;
    }

    private static Map<String, Object> prop(String type, String description) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", description);
        return m;
    }

    private static Map<String, Object> intProp(String description, int min, int max) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "integer");
        m.put("description", description);
        m.put("minimum", min);
        m.put("maximum", max);
        return m;
    }

    private static Map<String, Object> enumProp(String description, List<String> values) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "string");
        m.put("description", description);
        m.put("enum", values);
        return m;
    }

    private static Map<String, Object> arrayProp(String description, String itemType) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "array");
        m.put("description", description);
        m.put("items", Map.of("type", itemType));
        return m;
    }

    private static Map<String, Object> arrayOfObjProp(String description, Map<String, Object> itemProps) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "array");
        m.put("description", description);
        m.put("items", objSchema(itemProps, List.of(), true));
        return m;
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static String strArg(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static String requireStrArg(Map<String, Object> args, String key) {
        String s = strArg(args, key);
        if (s == null) {
            throw new IllegalArgumentException("缺少必填 Prompt 参数：" + key);
        }
        return s;
    }
}
