package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.dto.M3DecisionModels.CommReplyDraftDto;
import com.zeqi.application.scoring.dto.M3DecisionModels.CommReplyGenerateRequest;
import com.zeqi.application.scoring.dto.M3DecisionModels.CommReplyRiskItemDto;
import com.zeqi.application.scoring.dto.M3DecisionModels.CommReplySaveRequest;
import com.zeqi.application.scoring.dto.M3DecisionModels.CommReplyTemplateDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.CommReplyDraftEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.PlatformCommSnapshotEntity;
import com.zeqi.application.scoring.mapper.CommReplyDraftMapper;
import com.zeqi.application.scoring.mapper.PlatformCommSnapshotMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * M4（Issue #2 Part A）：AI 沟通回复草稿参谋服务。
 * <p>
 * 严格工程与安全边界：
 * 1. 只读生成回复草稿，绝不代发消息、绝不自动同意换微信或发简历，发送严格交由用户复制后在受控浏览器人工发送；
 * 2. 5 类敏感话题（薪资报价 / 面试时间 / Offer 条款 / 交换联系方式与简历 / 接受或入职决定）前置确定性正则拦截，标红提示需本人拍板；
 * 3. 外发大模型前全部文本（简历画像、聊天摘要、用户粘贴上下文与目标补充）必须先经 ResumeSanitizer 本地脱敏；
 * 4. 0-Key 完全独立可用：未配置大模型 Key 时提供 3 套无风险礼貌模板一键套用。
 */
@Slf4j
@Service
public class CommReplyAdvisorService {

    public static final String RISK_SALARY_QUOTE = "SALARY_QUOTE";
    public static final String RISK_INTERVIEW_TIME = "INTERVIEW_TIME";
    public static final String RISK_OFFER_DECISION = "OFFER_DECISION";
    public static final String RISK_CONTACT_EXCHANGE = "CONTACT_EXCHANGE";
    public static final String RISK_ACCEPT_DECISION = "ACCEPT_DECISION";

    public static final String TPL_FOLLOWUP_PROGRESS = "FOLLOWUP_PROGRESS";
    public static final String TPL_CONFIRM_INTERVIEW = "CONFIRM_INTERVIEW";
    public static final String TPL_DEFER_SALARY = "DEFER_SALARY";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private static final Pattern SALARY_QUOTE_PATTERN = Pattern.compile(
            "期望薪资|薪资要求|目前薪资|现在薪资|底薪|月薪|年薪|总包|谈薪|多少[kK千万]|给多少|报个价|报一下薪|薪资范围|能接受.{0,6}薪",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern INTERVIEW_TIME_PATTERN = Pattern.compile(
            "面试时间|约.?面试|安排面试|什么时候方便|哪天方便|几点方便|周[一二三四五六日天].{0,4}面|明天.{0,4}面|后天.{0,4}面|视频面试|线下面试|面试邀请|发个面试"
    );
    private static final Pattern OFFER_DECISION_PATTERN = Pattern.compile(
            "\\boffer\\b|录用|定薪|谈薪审批|薪资审批|审批流程|入职日期|什么时候能到岗|最快入职|谈条件|试用期薪资|薪资结构",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CONTACT_EXCHANGE_PATTERN = Pattern.compile(
            "交换微信|换微信|加微信|加个微信|微信号|手机号|电话联系|留个电话|联系方式|发个简历|附件简历|求简历|发份简历|发一份简历|想要一份您的简历"
    );
    private static final Pattern ACCEPT_DECISION_PATTERN = Pattern.compile(
            "是否接受|接受\\s*offer|接不接|确定入职|确认入职|毁约|拒掉|拒绝\\s*offer|签三方|签协议|入职确认",
            Pattern.CASE_INSENSITIVE
    );

    private static final Map<String, CommReplyRiskItemDto> RISK_CATALOG = new LinkedHashMap<>();
    static {
        RISK_CATALOG.put(RISK_SALARY_QUOTE, CommReplyRiskItemDto.builder()
                .code(RISK_SALARY_QUOTE)
                .label("涉及薪资报价")
                .advice("请由本人确认期望区间与底薪后再回复，切勿在未了解岗位级别与薪资结构前过早亮明最低底牌。")
                .build());
        RISK_CATALOG.put(RISK_INTERVIEW_TIME, CommReplyRiskItemDto.builder()
                .code(RISK_INTERVIEW_TIME)
                .label("涉及面试时间约定")
                .advice("请先核对本人日程，替换草稿中的 [请填写你方便的时间] 占位符后再发送。")
                .build());
        RISK_CATALOG.put(RISK_OFFER_DECISION, CommReplyRiskItemDto.builder()
                .code(RISK_OFFER_DECISION)
                .label("涉及 Offer / 录用条款")
                .advice("涉及定薪、试用期打折、年终奖或到岗日期等关键条款，建议先记入「一手情报」并由本人仔细复核。")
                .build());
        RISK_CATALOG.put(RISK_CONTACT_EXCHANGE, CommReplyRiskItemDto.builder()
                .code(RISK_CONTACT_EXCHANGE)
                .label("涉及交换联系方式或简历")
                .advice("请由本人决定是否同意交换微信/电话或发送附件简历，系统绝不会替你点击同意按钮。")
                .build());
        RISK_CATALOG.put(RISK_ACCEPT_DECISION, CommReplyRiskItemDto.builder()
                .code(RISK_ACCEPT_DECISION)
                .label("涉及录用接受/拒绝决定")
                .advice("接受或拒绝 Offer 属于不可逆重大决策，务必由本人确认后再发出最终表态。")
                .build());
    }

    private final PlatformCommSnapshotMapper snapshotMapper;
    private final CommReplyDraftMapper draftMapper;
    private final AiService aiService;
    private final ConfigService configService;
    private final JobTrackService jobTrackService;
    private final ResumeResolutionService resumeResolutionService;
    private final PlatformJobAdapterRegistry adapterRegistry;
    private volatile AiDeepAnalysisService.LlmCaller llmCallerOverride;

    @Autowired
    public CommReplyAdvisorService(
            @Autowired(required = false) PlatformCommSnapshotMapper snapshotMapper,
            @Autowired(required = false) CommReplyDraftMapper draftMapper,
            @Autowired(required = false) AiService aiService,
            @Autowired(required = false) ConfigService configService,
            @Autowired(required = false) JobTrackService jobTrackService,
            @Autowired(required = false) ResumeResolutionService resumeResolutionService,
            @Autowired(required = false) PlatformJobAdapterRegistry adapterRegistry
    ) {
        this.snapshotMapper = snapshotMapper;
        this.draftMapper = draftMapper;
        this.aiService = aiService;
        this.configService = configService;
        this.jobTrackService = jobTrackService;
        this.resumeResolutionService = resumeResolutionService;
        this.adapterRegistry = adapterRegistry;
    }

    public void setLlmCallerForTesting(AiDeepAnalysisService.LlmCaller caller) {
        this.llmCallerOverride = caller;
    }

    public boolean isAiConfigured() {
        if (llmCallerOverride != null) return true;
        if (configService == null) return false;
        return isNonBlank(configService.getConfigValue("BASE_URL"))
                && isNonBlank(configService.getConfigValue("API_KEY"))
                && isNonBlank(configService.getConfigValue("MODEL"));
    }

    /**
     * 5 类敏感话题前置正则拦截（0-Key 确定性执行，同时兼容列表卡片类型）。
     */
    public static List<String> detectRiskTags(String cardType, String... texts) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        String normCard = PlatformCommSyncService.normalizeCardType(cardType);
        if (PlatformCommSyncService.CARD_EXCHANGE_CONTACT.equals(normCard)
                || PlatformCommSyncService.CARD_RESUME_REQUEST.equals(normCard)) {
            tags.add(RISK_CONTACT_EXCHANGE);
        } else if (PlatformCommSyncService.CARD_INTERVIEW_CARD.equals(normCard)) {
            tags.add(RISK_INTERVIEW_TIME);
        }
        StringBuilder joined = new StringBuilder();
        if (texts != null) {
            for (String t : texts) {
                if (isNonBlank(t)) {
                    joined.append('\n').append(t.trim());
                }
            }
        }
        String merged = joined.toString();
        if (!merged.isEmpty()) {
            if (SALARY_QUOTE_PATTERN.matcher(merged).find()) tags.add(RISK_SALARY_QUOTE);
            if (INTERVIEW_TIME_PATTERN.matcher(merged).find()) tags.add(RISK_INTERVIEW_TIME);
            if (OFFER_DECISION_PATTERN.matcher(merged).find()) tags.add(RISK_OFFER_DECISION);
            if (CONTACT_EXCHANGE_PATTERN.matcher(merged).find()) tags.add(RISK_CONTACT_EXCHANGE);
            if (ACCEPT_DECISION_PATTERN.matcher(merged).find()) tags.add(RISK_ACCEPT_DECISION);
        }
        return new ArrayList<>(tags);
    }

    public static List<CommReplyRiskItemDto> toRiskItems(List<String> tags) {
        if (tags == null || tags.isEmpty()) return List.of();
        List<CommReplyRiskItemDto> items = new ArrayList<>();
        for (String tag : tags) {
            CommReplyRiskItemDto item = RISK_CATALOG.get(tag);
            if (item != null) items.add(item);
        }
        return items;
    }

    /**
     * 3 套内置 0-Key 礼貌无风险回复模板（占位符清晰，不编造经历、不擅自承诺）。
     */
    public List<CommReplyTemplateDto> listBuiltInTemplatesForSnapshot(Long snapshotId) {
        PlatformCommSnapshotEntity snap = (snapshotId != null && snapshotMapper != null)
                ? snapshotMapper.selectById(snapshotId) : null;
        return listBuiltInTemplates(snap);
    }

    public List<CommReplyTemplateDto> listBuiltInTemplates(PlatformCommSnapshotEntity snap) {
        String jobName = snap != null && isNonBlank(snap.getJobName()) ? snap.getJobName().trim() : "贵司该岗位";
        String hrPrefix = buildPoliteHrAddress(snap != null ? snap.getHrName() : null);
        return List.of(
                CommReplyTemplateDto.builder()
                        .code(TPL_FOLLOWUP_PROGRESS)
                        .title("礼貌跟进进展")
                        .description("适用于投递或沟通后对方沉默，温和确认当前评估进度")
                        .draftText(hrPrefix + "您好！之前沟通的「" + jobName + "」岗位我很感兴趣，想礼貌跟进一下目前的简历评估进展。如方便进一步了解团队业务方向或岗位侧重点，随时可以沟通，感谢您的时间！")
                        .strategyNotes("简短礼貌、不催促，给对方留出回复台阶；建议工作日上午 10:00 或下午 14:30 发送。")
                        .build(),
                CommReplyTemplateDto.builder()
                        .code(TPL_CONFIRM_INTERVIEW)
                        .title("确认面试安排")
                        .description("适用于收到面试邀请或对方询问时间，保留时间占位符防误约")
                        .draftText(hrPrefix + "您好！非常感谢「" + jobName + "」的面试机会。我这边目前方便的时间段为：[请填写你方便的具体日期与时段]，面试形式（线上/线下）和需要提前准备的材料也麻烦您同步一下，谢谢！")
                        .strategyNotes("请务必将 [请填写你方便的具体日期与时段] 替换为真实空闲时间后再发送，并顺手确认面试形式与面试官角色。")
                        .build(),
                CommReplyTemplateDto.builder()
                        .code(TPL_DEFER_SALARY)
                        .title("暂缓报价沟通")
                        .description("适用于前期被直接问薪资，先了解岗位范围与职级再报价")
                        .draftText(hrPrefix + "您好！我比较看重「" + jobName + "」的岗位内容与团队发展空间，薪资方面希望结合岗位具体职责、职级和薪资结构综合评估。方便先请教一下这个岗位目前的预算范围和构成吗？如果有必要我也可以补充我的区间预期：[可选填写区间或删除此句]。")
                        .strategyNotes("先锚定岗位预算范围与薪资结构（月薪/年终/绩效占比），避免信息不对称时过早报出底线。")
                        .build()
        );
    }

    public CommReplyDraftDto getLatestDraft(Long snapshotId) {
        if (snapshotId == null || snapshotMapper == null) return null;
        PlatformCommSnapshotEntity snap = snapshotMapper.selectById(snapshotId);
        if (snap == null) {
            throw new IllegalArgumentException("未找到该条平台沟通记录");
        }
        if (draftMapper == null) return null;
        List<CommReplyDraftEntity> rows = draftMapper.selectList(
                new QueryWrapper<CommReplyDraftEntity>()
                        .eq("snapshot_id", snapshotId)
                        .orderByDesc("updated_at", "id"));
        if (rows == null || rows.isEmpty()) return null;
        return toDto(rows.getFirst(), snap);
    }

    public CommReplyDraftDto generateDraft(Long snapshotId, CommReplyGenerateRequest req) {
        if (snapshotId == null || snapshotMapper == null) {
            throw new IllegalArgumentException("无效的沟通记录 ID");
        }
        PlatformCommSnapshotEntity snap = snapshotMapper.selectById(snapshotId);
        if (snap == null) {
            throw new IllegalArgumentException("未找到该条平台沟通记录");
        }

        String rawContext = req != null ? req.getContextPaste() : null;
        String rawGoal = req != null ? req.getUserGoal() : null;
        String contextPaste = clampNullable(rawContext, 4000);
        String templateCode = req != null ? clampNullable(req.getTemplateCode(), 40) : null;
        boolean wantAi = req == null || req.getUseAi() == null || Boolean.TRUE.equals(req.getUseAi());

        String effectiveCard = PlatformCommSyncService.effectiveCardType(snap);
        String incomingPreviewForRisk = PlatformCommSyncService.isConfirmedOutgoing(snap)
                ? null : snap.getLastMessagePreview();
        List<String> riskTags = detectRiskTags(
                effectiveCard,
                incomingPreviewForRisk,
                contextPaste,
                clampNullable(rawGoal, 400)
        );

        String draftText;
        String strategyNotes;
        String modelUsed = null;

        if (wantAi && !isNonBlank(templateCode) && isAiConfigured()) {
            String safeContext = clampNullable(ResumeSanitizer.sanitizeForExternalAi(rawContext), 4000);
            String safeGoal = clampNullable(ResumeSanitizer.sanitizeForExternalAi(rawGoal), 400);
            GeneratedAiReply aiReply = generateWithLlm(snap, safeContext, safeGoal, riskTags);
            draftText = aiReply.draftText();
            strategyNotes = aiReply.strategyNotes();
            modelUsed = aiReply.modelUsed();
            Set<String> allRiskTags = new LinkedHashSet<>(riskTags);
            allRiskTags.addAll(detectRiskTags(null, draftText));
            riskTags = List.copyOf(allRiskTags);
        } else {
            CommReplyTemplateDto tpl = pickTemplate(snap, templateCode, riskTags);
            draftText = tpl.getDraftText();
            strategyNotes = tpl.getStrategyNotes();
            if (wantAi && !isAiConfigured() && !isNonBlank(templateCode)) {
                strategyNotes = "当前未配置大模型 API Key，已自动使用 0-Key 内置模板兜底。" + strategyNotes;
            }
        }

        boolean risky = !riskTags.isEmpty();
        if (risky) {
            String warnSummary = "【需本人拍板】命中敏感话题（"
                    + String.join(" / ", toRiskItems(riskTags).stream().map(CommReplyRiskItemDto::getLabel).toList())
                    + "），请核对并替换草稿中的占位符后再人工发送。";
            strategyNotes = isNonBlank(strategyNotes) ? (warnSummary + "\n" + strategyNotes) : warnSummary;
        }

        return persistDraft(snap, contextPaste, draftText, strategyNotes, riskTags, risky, modelUsed);
    }

    public CommReplyDraftDto saveDraft(Long snapshotId, CommReplySaveRequest req) {
        if (snapshotId == null || snapshotMapper == null) {
            throw new IllegalArgumentException("无效的沟通记录 ID");
        }
        PlatformCommSnapshotEntity snap = snapshotMapper.selectById(snapshotId);
        if (snap == null) {
            throw new IllegalArgumentException("未找到该条平台沟通记录");
        }
        if (req == null || !isNonBlank(req.getDraftText())) {
            throw new IllegalArgumentException("回复草稿内容不能为空");
        }
        String contextPaste = clampNullable(req.getContextPaste(), 4000);
        String draftText = req.getDraftText().trim();
        String strategyNotes = clampNullable(req.getStrategyNotes(), 1500);
        String effectiveCard = PlatformCommSyncService.effectiveCardType(snap);
        String incomingPreviewForRisk = PlatformCommSyncService.isConfirmedOutgoing(snap)
                ? null : snap.getLastMessagePreview();
        List<String> riskTags = detectRiskTags(
                effectiveCard,
                incomingPreviewForRisk,
                contextPaste,
                draftText
        );
        return persistDraft(snap, contextPaste, draftText, strategyNotes, riskTags, !riskTags.isEmpty(), null);
    }

    private record GeneratedAiReply(String draftText, String strategyNotes, String modelUsed) {}

    private GeneratedAiReply generateWithLlm(
            PlatformCommSnapshotEntity snap,
            String contextPaste,
            String userGoal,
            List<String> riskTags
    ) {
        String systemPrompt = """
                你是择栖（ZeQi）的「求职沟通回复参谋」，帮助普通求职者起草自然、简洁、得体的招聘平台回复草稿。
                必须严守以下底线（违反任意一条均视为严重失误）：
                1. 零编造：严禁编造求职者未提供的工作经历、项目成果、学历或数据指标；
                2. 严禁擅自拍板：绝不替用户报死具体薪资数字、绝不替用户定死具体面试时间、绝不替用户承诺发送微信/手机号/附件简历或接受 Offer；
                3. 若命中敏感话题（薪资报价 / 面试时间 / Offer 条款 / 交换联系方式与简历 / 录用决定），必须优先给出稳妥话术框架并使用显式方括号占位符（如 [请填写你方便的时间]、[请确认是否同意交换]、[请确认期望区间]）；
                4. 语气自然克制、说人话，不堆砌过度客套词或 AI 模板腔，字数控制在 40~160 字内，直接可粘贴发送；
                5. 严格返回 JSON 对象：{"draftText":"回复草稿正文","strategyNotes":"1-2句沟通策略与核对提醒"}，不要输出多余 Markdown 围栏。
                """;

        StringBuilder user = new StringBuilder();
        user.append("【沟通背景】\n");
        user.append("- 招聘平台：").append(ScoringModels.platformLabel(snap.getPlatform())).append('\n');
        user.append("- 公司：").append(nullToDash(snap.getCompanyName())).append('\n');
        user.append("- 岗位：").append(nullToDash(snap.getJobName())).append('\n');
        if (isNonBlank(snap.getSalaryText())) {
            user.append("- 挂牌薪资：").append(snap.getSalaryText().trim()).append('\n');
        }
        if (isNonBlank(snap.getHrTitle())) {
            user.append("- 对方职位：").append(snap.getHrTitle().trim()).append('\n');
        }
        user.append("- 沟通状态：").append(PlatformCommSyncService.commStatusLabel(snap.getCommStatus())).append('\n');
        String effectiveCard = PlatformCommSyncService.effectiveCardType(snap);
        if (!PlatformCommSyncService.CARD_NONE.equals(effectiveCard)) {
            user.append("- 识别到的系统卡片事件：").append(PlatformCommSyncService.cardTypeLabel(effectiveCard)).append('\n');
        }
        if (isNonBlank(snap.getLastMessagePreview())) {
            user.append("- 最新消息摘要：").append(ResumeSanitizer.sanitizeForExternalAi(snap.getLastMessagePreview())).append('\n');
        }
        if (isNonBlank(contextPaste)) {
            user.append("\n【用户粘贴的近期聊天片段（已脱敏）】\n")
                    .append(contextPaste).append('\n');
        }
        if (isNonBlank(userGoal)) {
            user.append("\n【用户本次回复意图（已脱敏）】\n")
                    .append(userGoal).append('\n');
        }
        if (!riskTags.isEmpty()) {
            user.append("\n【已触发敏感话题红牌】\n");
            for (CommReplyRiskItemDto item : toRiskItems(riskTags)) {
                user.append("- ").append(item.getLabel()).append("：").append(item.getAdvice()).append('\n');
            }
        }

        // 附加脱敏后的真实求职背景（仅岗位方向、核心技能与精简简历摘要，严禁附带隐私信息）
        appendSanitizedProfileAndJobContext(user, snap);

        // 兜底整段脱敏后再外发大模型
        String safeUserPrompt = ResumeSanitizer.sanitizeForExternalAi(user.toString());
        AiService.AiChatResult res = callLlm(systemPrompt, safeUserPrompt);
        String raw = res != null ? res.content() : null;
        String model = res != null && isNonBlank(res.modelUsed()) ? res.modelUsed() : "AI";
        return parseAiReplyJson(raw, model, snap, riskTags);
    }

    private void appendSanitizedProfileAndJobContext(StringBuilder user, PlatformCommSnapshotEntity snap) {
        CanonicalJob job = findMatchedJob(snap);
        if (job == null) return;

        String jd = clampNullable(ResumeSanitizer.sanitizeForExternalAi(job.getJobDescription()), 450);
        if (jd != null) {
            user.append("\n【原岗位 JD 摘录】\n").append(jd).append('\n');
        }
        if (jobTrackService == null) return;

        try {
            List<Long> activeTracks = JobTrackService.parseTrackIds(job.getTrackIdsJson()).stream()
                    .map(jobTrackService::getTrackEntityById)
                    .filter(track -> track != null && Integer.valueOf(1).equals(track.getEnabled()))
                    .map(JobTrackEntity::getId)
                    .toList();
            if (activeTracks.size() != 1) return;

            Long trackId = activeTracks.getFirst();
            PreferenceProfileDto profile = jobTrackService.getProfileForTrack(trackId);
            if (profile != null) {
                if (profile.getTargetRoles() != null && !profile.getTargetRoles().isEmpty()) {
                    user.append("- 目标方向：").append(String.join(" / ", profile.getTargetRoles())).append('\n');
                }
                if (profile.getCoreSkills() != null && !profile.getCoreSkills().isEmpty()) {
                    user.append("- 核心技能：").append(String.join("、", profile.getCoreSkills().stream().limit(12).toList())).append('\n');
                }
            }
            if (resumeResolutionService != null) {
                var resume = resumeResolutionService.resolve(ResumeResolutionService.ResumeContext.forJobAndTrack(
                        snap.getPlatform(), job.getId(), trackId, null, job.getJobName()));
                if (resume != null && Objects.equals(trackId, resume.trackId())
                        && (ResumeResolutionService.SOURCE_TRACK_BOUND.equals(resume.source())
                        || ResumeResolutionService.SOURCE_JOB_TAILORED.equals(resume.source()))) {
                    String sanitized = clampNullable(resume.sanitizedResumeText(), 600);
                    if (sanitized != null) user.append("- 简历摘要：").append(sanitized).append('\n');
                }
            }
        } catch (Exception e) {
            log.debug("沟通草稿无法载入方向画像，snapshotId={}", snap.getId());
        }
    }

    private CanonicalJob findMatchedJob(PlatformCommSnapshotEntity snap) {
        if (adapterRegistry == null) return null;
        try {
            var adapter = adapterRegistry.find(ScoringModels.normalizePlatform(snap.getPlatform())).orElse(null);
            if (adapter == null) return null;
            CanonicalJob job = snap.getMatchedSourceRowId() == null ? null : adapter.getJobById(snap.getMatchedSourceRowId());
            String jobKey = snap.getMatchedJobKey();
            if (isNonBlank(jobKey) && (job == null || !jobKey.equals(job.getJobKey()))) {
                return adapter.getJobByKey(jobKey);
            }
            return job;
        } catch (Exception e) {
            return null;
        }
    }

    private AiService.AiChatResult callLlm(String systemPrompt, String safeUserPrompt) {
        if (llmCallerOverride != null) {
            return llmCallerOverride.call(systemPrompt, safeUserPrompt, true, 60);
        }
        if (aiService == null) {
            throw new IllegalStateException("AI 服务未配置，请先在「设置 → AI 模型」中填写接口与密钥");
        }
        return aiService.sendChatCompletion(systemPrompt, safeUserPrompt, true, 60);
    }

    private GeneratedAiReply parseAiReplyJson(
            String raw, String model, PlatformCommSnapshotEntity snap, List<String> riskTags
    ) {
        if (isNonBlank(raw)) {
            String trimmed = stripCodeFences(raw.trim());
            try {
                JsonNode node = MAPPER.readTree(trimmed);
                String draft = node.path("draftText").asText("").trim();
                String notes = node.path("strategyNotes").asText("").trim();
                if (!draft.isEmpty()) {
                    return new GeneratedAiReply(draft, notes, model);
                }
            } catch (Exception ignored) {
                // 模型未返回严格 JSON 时，若正文可用则直接回退为纯文本草稿
                if (trimmed.length() >= 8 && !trimmed.startsWith("{")) {
                    return new GeneratedAiReply(trimmed, "已由模型生成回复草稿，发送前请本人核对关键信息。", model);
                }
            }
        }
        CommReplyTemplateDto fallback = pickTemplate(snap, null, riskTags);
        return new GeneratedAiReply(fallback.getDraftText(), fallback.getStrategyNotes(), model);
    }

    private CommReplyTemplateDto pickTemplate(
            PlatformCommSnapshotEntity snap, String templateCode, List<String> riskTags
    ) {
        List<CommReplyTemplateDto> all = listBuiltInTemplates(snap);
        if (isNonBlank(templateCode)) {
            for (CommReplyTemplateDto tpl : all) {
                if (tpl.getCode().equalsIgnoreCase(templateCode.trim())) return tpl;
            }
        }
        if (riskTags.contains(RISK_SALARY_QUOTE) || riskTags.contains(RISK_OFFER_DECISION)) {
            return all.get(2); // DEFER_SALARY
        }
        if (riskTags.contains(RISK_INTERVIEW_TIME)
                || PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(snap.getCommStatus())) {
            return all.get(1); // CONFIRM_INTERVIEW
        }
        return all.get(0); // FOLLOWUP_PROGRESS
    }

    private CommReplyDraftDto persistDraft(
            PlatformCommSnapshotEntity snap,
            String contextPaste,
            String draftText,
            String strategyNotes,
            List<String> riskTags,
            boolean risky,
            String modelUsed
    ) {
        LocalDateTime now = LocalDateTime.now();
        String tagsJson = writeJsonList(riskTags);
        CommReplyDraftEntity entity = new CommReplyDraftEntity();
        entity.setSnapshotId(snap.getId());
        entity.setPlatform(ScoringModels.normalizePlatform(snap.getPlatform()));
        entity.setExternalThreadKey(snap.getExternalThreadKey());
        entity.setContextPaste(contextPaste);
        entity.setDraftText(draftText);
        entity.setStrategyNotes(strategyNotes);
        entity.setRiskTagsJson(tagsJson);
        entity.setIsRisky(risky ? 1 : 0);
        entity.setModelUsed(modelUsed);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        if (draftMapper != null) {
            ScoringWriteLock.LOCK.lock();
            try {
                List<CommReplyDraftEntity> existing = draftMapper.selectList(
                        new QueryWrapper<CommReplyDraftEntity>()
                                .eq("snapshot_id", snap.getId())
                                .orderByDesc("updated_at", "id"));
                if (existing != null && !existing.isEmpty()) {
                    CommReplyDraftEntity prev = existing.getFirst();
                    entity.setId(prev.getId());
                    entity.setCreatedAt(prev.getCreatedAt() != null ? prev.getCreatedAt() : now);
                    draftMapper.update(null, new UpdateWrapper<CommReplyDraftEntity>()
                            .eq("id", prev.getId())
                            .set("context_paste", entity.getContextPaste())
                            .set("draft_text", entity.getDraftText())
                            .set("strategy_notes", entity.getStrategyNotes())
                            .set("risk_tags_json", entity.getRiskTagsJson())
                            .set("is_risky", entity.getIsRisky())
                            .set("model_used", entity.getModelUsed())
                            .set("updated_at", entity.getUpdatedAt()));
                } else {
                    draftMapper.insert(entity);
                }
            } finally {
                ScoringWriteLock.LOCK.unlock();
            }
        }
        return toDto(entity, snap);
    }

    private CommReplyDraftDto toDto(CommReplyDraftEntity entity, PlatformCommSnapshotEntity snap) {
        List<String> tags = readJsonList(entity.getRiskTagsJson());
        if (tags.isEmpty() && Integer.valueOf(1).equals(entity.getIsRisky())) {
            String effectiveCard = PlatformCommSyncService.effectiveCardType(snap);
            String incomingPreviewForRisk = snap != null && PlatformCommSyncService.isConfirmedOutgoing(snap)
                    ? null : (snap != null ? snap.getLastMessagePreview() : null);
            tags = detectRiskTags(effectiveCard, incomingPreviewForRisk,
                    entity.getContextPaste(), entity.getDraftText());
        }
        return CommReplyDraftDto.builder()
                .id(entity.getId())
                .snapshotId(entity.getSnapshotId())
                .platform(entity.getPlatform())
                .externalThreadKey(entity.getExternalThreadKey())
                .contextPaste(entity.getContextPaste())
                .draftText(entity.getDraftText())
                .strategyNotes(entity.getStrategyNotes())
                .riskTags(tags)
                .riskItems(toRiskItems(tags))
                .risky(Integer.valueOf(1).equals(entity.getIsRisky()) || !tags.isEmpty())
                .modelUsed(entity.getModelUsed())
                .updatedAt(entity.getUpdatedAt() != null ? entity.getUpdatedAt().format(TS_FMT) : null)
                .build();
    }

    private static String buildPoliteHrAddress(String hrName) {
        if (!isNonBlank(hrName)) return "";
        String trimmed = hrName.trim();
        if (trimmed.endsWith("先生") || trimmed.endsWith("女士") || trimmed.endsWith("老师") || trimmed.endsWith("HR")) {
            return trimmed;
        }
        return trimmed.substring(0, 1) + "老师";
    }

    private static String stripCodeFences(String s) {
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) s = s.substring(firstNl + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
        }
        return s.trim();
    }

    private static String writeJsonList(List<String> list) {
        try {
            return MAPPER.writeValueAsString(list != null ? list : List.of());
        } catch (Exception e) {
            return "[]";
        }
    }

    private static List<String> readJsonList(String json) {
        if (!isNonBlank(json)) return List.of();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String nullToDash(String s) {
        return isNonBlank(s) ? s.trim() : "未注明";
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String clampNullable(String s, int maxLen) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }
}
