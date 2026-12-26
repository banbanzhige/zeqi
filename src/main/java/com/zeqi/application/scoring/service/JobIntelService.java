package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.M3DecisionModels;
import com.zeqi.application.scoring.dto.M3DecisionModels.*;
import com.zeqi.application.scoring.dto.Phase3Models.InterviewQuestionDto;
import com.zeqi.application.scoring.dto.Phase3Models.RedFlagDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.DimensionMeta;
import com.zeqi.application.scoring.dto.ScoringModels.DimensionScore;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobEvaluationHistoryEntity;
import com.zeqi.application.scoring.entity.JobIntelLogEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationHistoryMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.JobIntelLogMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * M3（T-10）：一手情报日志（job_intel_log）、引导式反问核查、脱敏增量重评上下文组装与 Score Diff 版本快照服务。
 */
@Slf4j
@Service
@DependsOn("scoringSchemaInitializer")
public class JobIntelService {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024;
    private static final int MAX_IMAGES_PER_LOG = 6;
    private static final int MAX_IMAGES_PER_EXTRACTION = 4;
    private static final int INTEL_PROMPT_TARGET = 3600;
    private static final Pattern FUNDING_TOPIC = Pattern.compile("融资|资金|预算|盈利|亏损|现金流|经费|产线投入|核心业务线");
    private static final Pattern OUTLOOK_TOPIC = Pattern.compile("行业|赛道|竞品|市场前景|政策周期|增长空间|市场需求|监管政策");
    private static final Pattern FUNDING_DETAIL = Pattern.compile("\\d|充足|不足|充裕|有限|紧张|到位|获批|完成|到账|增加|减少|缩减|扩大|已获|获得|没有|无预算|未融资|转正|正向|负向|持续盈利|持续亏损|尚未盈利|转亏为盈");
    private static final Pattern OUTLOOK_DETAIL = Pattern.compile("\\d|增长(?!空间)|增速|扩张|收缩|下滑|下行|上行|放缓|饱和|增长空间(?:大|小|有限)|竞争激烈|需求旺盛|需求疲弱|扶持|收紧|下降|上升|份额|成熟|集中度");
    private static final Pattern UNCERTAIN_INTEL = Pattern.compile("[？?]|未知|不清楚|不确定|不详|不了解|待核实|待确认|待查|待补|没问|没说|未透露|未披露|未公开|未说明|未确认|想了解|需了解|是否|能否|多少|如何|听说|传闻|猜测|假设");
    private static final Pattern SAFE_IMAGE_NAME = Pattern.compile("^intel_[a-f0-9-]{8,64}\\.(png|jpg|jpeg|webp|gif)$");
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /** 0-Key 或尚未运行 AI 深度分析时提供给求职者（特别是应届生）的 4 条必问引导清单 */
    private static final List<GuidedQuestionDto> DEFAULT_GUIDED_QUESTIONS = List.of(
            GuidedQuestionDto.builder()
                    .category("薪资结构")
                    .question("税前月薪、年度发放月数、年终奖兑现口径，以及试用期薪资是否打折？")
                    .purpose("核实真实年包与试用期成本，避免被虚高挂牌月薪或绩效扣款误导")
                    .fromAi(false)
                    .build(),
            GuidedQuestionDto.builder()
                    .category("作息与加班")
                    .question("团队日常上下班时间、是否双休、加班频率以及调休/加班费制度如何？")
                    .purpose("折算真实有效时薪，判断工作强度是否符合自身节奏")
                    .fromAi(false)
                    .build(),
            GuidedQuestionDto.builder()
                    .category("团队与核心度")
                    .question("该岗位属于核心业务线还是支持/外包性质？团队人数与直属汇报对象是谁？")
                    .purpose("判断岗位话语权、团队稳定性与长期履历含金量")
                    .fromAi(false)
                    .build(),
            GuidedQuestionDto.builder()
                    .category("考核与成长")
                    .question("试用期（或实习）的考核标准与转正率如何？入职前半年最看重哪项产出？")
                    .purpose("摸清真实工作预期，降低试用期或实习转正的不确定性")
                    .fromAi(false)
                    .build()
    );

    private final JobIntelLogMapper intelMapper;
    private final JobEvaluationHistoryMapper historyMapper;
    private final JobEvaluationMapper evaluationMapper;
    private final BossService bossService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private ConfigService configService;

    @Autowired(required = false)
    private ZeQiRuntimeProperties runtimeProperties;

    @Autowired(required = false)
    private AiService aiService;

    private volatile Path imageDirOverride;

    public void setImageDirOverride(Path imageDirOverride) {
        this.imageDirOverride = imageDirOverride;
    }

    public Path resolveImageDir() {
        if (imageDirOverride != null) {
            return imageDirOverride.toAbsolutePath().normalize();
        }
        if (runtimeProperties != null) {
            return runtimeProperties.resolveIntelImageDir();
        }
        return Paths.get(System.getProperty("user.dir", "."), "data", "intel-images").toAbsolutePath().normalize();
    }

    private boolean isAiConfigured() {
        if (configService == null) return false;
        return isNonBlank(configService.getConfigValue("BASE_URL"))
                && isNonBlank(configService.getConfigValue("API_KEY"))
                && isNonBlank(configService.getConfigValue("MODEL"));
    }

    @Autowired
    public JobIntelService(
            JobIntelLogMapper intelMapper,
            JobEvaluationHistoryMapper historyMapper,
            @Autowired(required = false) JobEvaluationMapper evaluationMapper,
            @Autowired(required = false) BossService bossService
    ) {
        this.intelMapper = intelMapper;
        this.historyMapper = historyMapper;
        this.evaluationMapper = evaluationMapper;
        this.bossService = bossService;
    }

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    private BossJobDataEntity loadPlatformJobById(String platform, Long id) {
        if (id == null) return null;
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.getScoringViewById(p, id);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.getBossJobById(id) : null;
    }

    private long resolveTrackId(Long requestedTrackId) {
        if (requestedTrackId != null && requestedTrackId > 0) return requestedTrackId;
        return jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
    }

    // ==================== 情报日志 CRUD ====================

    public List<JobIntelLogDto> listIntelLogs(String platform, String jobKey) {
        if (intelMapper == null || jobKey == null || jobKey.isBlank()) return Collections.emptyList();
        String p = ScoringModels.normalizePlatform(platform);
        List<JobIntelLogEntity> rows = intelMapper.selectList(
                new QueryWrapper<JobIntelLogEntity>()
                        .eq("platform", p)
                        .eq("job_key", jobKey)
                        .orderByAsc("created_at")
                        .orderByAsc("id"));
        List<JobIntelLogDto> out = new ArrayList<>(rows.size());
        for (JobIntelLogEntity e : rows) {
            out.add(toDto(e));
        }
        return out;
    }

    public int countIntelLogs(String platform, String jobKey) {
        if (intelMapper == null || jobKey == null || jobKey.isBlank()) return 0;
        Long cnt = intelMapper.selectCount(new QueryWrapper<JobIntelLogEntity>()
                .eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("job_key", jobKey));
        return cnt != null ? cnt.intValue() : 0;
    }

    public Map<String, List<JobIntelLogDto>> loadAllIntelGroupedByCompositeKey() {
        if (intelMapper == null) return Collections.emptyMap();
        List<JobIntelLogEntity> rows = intelMapper.selectList(
                new QueryWrapper<JobIntelLogEntity>()
                        .orderByAsc("created_at")
                        .orderByAsc("id"));
        Map<String, List<JobIntelLogDto>> map = new LinkedHashMap<>();
        for (JobIntelLogEntity e : rows) {
            if (e == null || e.getJobKey() == null || e.getJobKey().isBlank()) continue;
            String key = ScoringModels.normalizePlatform(e.getPlatform()) + ":" + e.getJobKey();
            map.computeIfAbsent(key, k -> new ArrayList<>()).add(toDto(e));
        }
        return map;
    }

    public JobIntelLogDto addIntelLog(String platform, Long jobId, IntelUpsertRequest req) {
        if (req == null) throw new IllegalArgumentException("情报内容不能为空");
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = loadPlatformJobById(p, jobId);
        if (job == null) {
            throw new IllegalArgumentException("未找到对应" + ScoringModels.platformLabel(p) + "岗位（ID=" + jobId + "）");
        }
        String jobKey = BossService.buildBossJobKey(job);
        if (jobKey.isBlank()) throw new IllegalArgumentException("该岗位缺少有效标识");

        String sourceType = M3DecisionModels.normalizeSourceType(req.getSourceType());
        String content = clampNullable(req.getContent(), 6000);
        List<IntelQaAnswerDto> cleanQa = cleanQaAnswers(req.getQaAnswers());
        StructuredIntelFactsDto cleanFacts = cleanStructuredFacts(req.getStructuredFacts());

        String rawTitle = clampNullable(req.getTitle(), 100);
        String title = rawTitle != null ? rawTitle : M3DecisionModels.sourceTypeLabel(sourceType);
        String now = LocalDateTime.now().format(TS_FMT);

        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeIntelWriteLock,
                () -> {
                    List<IntelImageDto> cleanImages = cleanImages(req.getImages());
                    requireIntelContent(content, cleanQa, cleanFacts, cleanImages);
                    JobIntelLogEntity entity = new JobIntelLogEntity();
                    entity.setPlatform(p);
                    entity.setJobKey(jobKey);
                    entity.setSourceRowId(job.getId());
                    entity.setSourceType(sourceType);
                    entity.setTitle(title);
                    entity.setContent(content);
                    entity.setQaAnswersJson(cleanQa.isEmpty() ? null : writeJson(cleanQa));
                    entity.setStructuredFactsJson(cleanFacts == null || cleanFacts.isEmpty() ? null : writeJson(cleanFacts));
                    entity.setImagesJson(cleanImages.isEmpty() ? null : writeJson(cleanImages));
                    entity.setCreatedAt(now);
                    entity.setUpdatedAt(now);
                    intelMapper.insert(entity);
                    return toDto(entity);
                }
        );
    }

    public JobIntelLogDto updateIntelLog(Long intelId, IntelUpsertRequest req) {
        if (intelId == null || req == null) throw new IllegalArgumentException("情报 ID 与内容不能为空");
        String content = clampNullable(req.getContent(), 6000);
        List<IntelQaAnswerDto> cleanQa = cleanQaAnswers(req.getQaAnswers());
        StructuredIntelFactsDto cleanFacts = cleanStructuredFacts(req.getStructuredFacts());

        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeIntelWriteLock,
                () -> {
                    JobIntelLogEntity existing = intelMapper.selectById(intelId);
                    if (existing == null) throw new IllegalArgumentException("未找到对应情报记录: " + intelId);
                    List<IntelImageDto> previousImages = parseImages(existing.getImagesJson());
                    List<IntelImageDto> cleanImages = req.getImages() == null ? previousImages : cleanImages(req.getImages());
                    requireIntelContent(content, cleanQa, cleanFacts, cleanImages);
                    String sourceType = req.getSourceType() != null && !req.getSourceType().isBlank()
                            ? M3DecisionModels.normalizeSourceType(req.getSourceType())
                            : existing.getSourceType();
                    String title = clampNullable(req.getTitle(), 100);
                    if (title == null) title = M3DecisionModels.sourceTypeLabel(sourceType);

                    existing.setSourceType(sourceType);
                    existing.setTitle(title);
                    existing.setContent(content);
                    existing.setQaAnswersJson(cleanQa.isEmpty() ? null : writeJson(cleanQa));
                    existing.setStructuredFactsJson(cleanFacts == null || cleanFacts.isEmpty() ? null : writeJson(cleanFacts));
                    if (req.getImages() != null) {
                        existing.setImagesJson(cleanImages.isEmpty() ? null : writeJson(cleanImages));
                    }
                    existing.setUpdatedAt(LocalDateTime.now().format(TS_FMT));
                    intelMapper.update(null, new UpdateWrapper<JobIntelLogEntity>().eq("id", intelId)
                            .set("source_type", existing.getSourceType()).set("title", existing.getTitle())
                            .set("content", existing.getContent()).set("qa_answers_json", existing.getQaAnswersJson())
                            .set("structured_facts_json", existing.getStructuredFactsJson())
                            .set("images_json", existing.getImagesJson()).set("updated_at", existing.getUpdatedAt()));
                    if (req.getImages() != null) cleanImagesAfterCommit(previousImages);
                    return toDto(existing);
                }
        );
    }

    public boolean deleteIntelLog(Long intelId) {
        if (intelMapper == null || intelId == null) return false;
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeIntelWriteLock, () -> {
            JobIntelLogEntity existing = intelMapper.selectById(intelId);
            if (existing == null || intelMapper.deleteById(intelId) == 0) return false;
            cleanImagesAfterCommit(parseImages(existing.getImagesJson()));
            return true;
        });
    }

    public int deleteAllIntelForJob(String platform, String jobKey) {
        if (intelMapper == null || jobKey == null || jobKey.isBlank()) return 0;
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeIntelWriteLock, () -> {
            DeletedIntel deleted = deleteIntelInCurrentTransaction(platform, jobKey);
            cleanImagesAfterCommit(deleted.images());
            return deleted.count();
        });
    }

    record DeletedIntel(int count, List<IntelImageDto> images) {}

    DeletedIntel deleteIntelInCurrentTransaction(String platform, String jobKey) {
        if (intelMapper == null) return new DeletedIntel(0, List.of());
        var matching = new QueryWrapper<JobIntelLogEntity>()
                .eq("platform", ScoringModels.normalizePlatform(platform)).eq("job_key", jobKey);
        List<IntelImageDto> images = intelMapper.selectList(matching).stream()
                .flatMap(row -> parseImages(row.getImagesJson()).stream()).toList();
        int count = intelMapper.delete(matching);
        return new DeletedIntel(count, count > 0 ? images : List.of());
    }

    private static void requireIntelContent(String content, List<IntelQaAnswerDto> qa,
                                            StructuredIntelFactsDto facts, List<IntelImageDto> images) {
        if (content == null && qa.isEmpty() && (facts == null || facts.isEmpty()) && images.isEmpty()) {
            throw new IllegalArgumentException("请至少填写一条核实答复、聊天或面试纪要、事实数据，或添加截图");
        }
    }

    private void primeIntelWriteLock() {
        intelMapper.update(null, new UpdateWrapper<JobIntelLogEntity>().setSql("id = id").apply("1 = 0"));
    }

    // ==================== 情报截图本地存储与可选多模态识图 ====================

    public record LoadedIntelImage(Path path, String mimeType) {}

    public IntelImageDto saveUploadedImage(byte[] bytes, String originalName, String declaredContentType) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("上传的图片内容为空");
        }
        if (bytes.length > MAX_IMAGE_BYTES) {
            throw new IllegalArgumentException("单张截图不能超过 5MB");
        }
        String[] detected = detectImageType(bytes);
        if (detected == null) {
            throw new IllegalArgumentException("仅支持 PNG / JPG / WebP / GIF 格式图片");
        }
        String ext = detected[0];
        String mime = detected[1];
        String fileName = "intel_" + UUID.randomUUID().toString().replace("-", "") + "." + ext;
        Path dir = resolveImageDir();
        try {
            Files.createDirectories(dir);
            Path target = dir.resolve(fileName).normalize();
            if (!target.startsWith(dir)) {
                throw new IllegalArgumentException("非法图片路径");
            }
            Files.write(target, bytes);
        } catch (IOException e) {
            throw new RuntimeException("保存截图文件失败：" + e.getMessage(), e);
        }
        String cleanOrig = clampNullable(originalName, 120);
        if (cleanOrig == null) cleanOrig = "截图." + ext;
        return IntelImageDto.builder()
                .fileName(fileName)
                .originalName(cleanOrig)
                .mimeType(mime)
                .sizeBytes(bytes.length)
                .url("/api/scoring/intel/images/" + fileName)
                .build();
    }

    public LoadedIntelImage loadImageFile(String fileName) {
        if (fileName == null || !SAFE_IMAGE_NAME.matcher(fileName).matches()) {
            throw new IllegalArgumentException("无效的图片文件名");
        }
        Path dir = resolveImageDir();
        Path file = dir.resolve(fileName).normalize();
        if (!file.startsWith(dir) || !Files.isRegularFile(file)) {
            return null;
        }
        return new LoadedIntelImage(file, mimeByExtension(fileName));
    }

    public boolean deleteDraftImage(String fileName) {
        if (fileName == null || !SAFE_IMAGE_NAME.matcher(fileName).matches()) {
            return false;
        }
        ScoringWriteLock.LOCK.lock();
        try {
            if (intelMapper != null) {
                boolean referenced = intelMapper.selectList(new QueryWrapper<JobIntelLogEntity>()
                                .select("images_json").like("images_json", fileName)).stream()
                        .flatMap(row -> parseImages(row.getImagesJson()).stream())
                        .anyMatch(image -> image != null && fileName.equals(image.getFileName()));
                if (referenced) return false;
            }
            Path dir = resolveImageDir();
            Path file = dir.resolve(fileName).normalize();
            if (!file.startsWith(dir)) return false;
            return Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("无法清理无引用的情报截图 ({})", e.getClass().getSimpleName());
            return false;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public String extractTextFromImages(List<String> fileNames) {
        if (fileNames == null || fileNames.isEmpty()) {
            throw new IllegalArgumentException("请先粘贴或上传至少一张截图");
        }
        if (fileNames.size() > MAX_IMAGES_PER_EXTRACTION) {
            throw new IllegalArgumentException("每次识别最多 4 张截图，可以分批识别");
        }
        if (!isAiConfigured() || aiService == null) {
            throw new IllegalStateException("尚未配置 AI 模型，请先在「设置 → AI 模型」中填写模型接口与密钥（截图仍可正常本地存档）");
        }
        List<String> dataUrls = new ArrayList<>();
        for (String name : fileNames) {
            LoadedIntelImage loaded = loadImageFile(name);
            if (loaded == null) throw new IllegalArgumentException("有截图已不存在，请移除后重试");
            try {
                byte[] raw = Files.readAllBytes(loaded.path());
                String b64 = Base64.getEncoder().encodeToString(raw);
                dataUrls.add("data:" + loaded.mimeType() + ";base64," + b64);
            } catch (IOException e) {
                throw new IllegalStateException("读取截图失败，请重新上传后重试", e);
            }
        }
        if (dataUrls.isEmpty()) {
            throw new IllegalArgumentException("未找到可识别的本地截图文件");
        }
        String systemPrompt = """
                你是求职情报整理助手。请忠实提取用户提供的 Boss/微信聊天记录、面试邀请或 Offer 截图中的关键事实，整理成简洁清晰的中文要点。
                重点保留：薪资结构（月薪/月数/年终/试用期折扣）、作息与加班、五险一金与福利、团队/汇报线/业务方向、面试反馈或 Offer 截止日期。
                规则：
                1. 严禁编造截图中没有出现的信息；
                2. 自动省略手机号、微信号、个人邮箱、身份证号等敏感隐私；
                3. 直接输出整理后的纯文本要点，不要加开场白或 Markdown 代码块。
                """;
        String userPrompt = "请提取这些沟通或 Offer 截图中的求职关键信息：";
        AiService.AiChatResult result = aiService.sendVisionCompletion(systemPrompt, userPrompt, dataUrls, 90);
        return sanitize(result.content(), 4000);
    }

    // ==================== 完整情报包（引导问题 + 合并事实 + 历史快照 + Score Diff） ====================

    public JobIntelBundleDto buildIntelBundle(String platform, Long jobId, Long requestedTrackId) {
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = loadPlatformJobById(p, jobId);
        if (job == null) {
            throw new IllegalArgumentException("未找到对应" + ScoringModels.platformLabel(p) + "岗位（ID=" + jobId + "）");
        }
        String jobKey = BossService.buildBossJobKey(job);
        long trackId = resolveTrackId(requestedTrackId);

        List<JobIntelLogDto> logs = listIntelLogs(p, jobKey);
        StructuredIntelFactsDto mergedFacts = mergeStructuredFacts(logs);

        JobEvaluationEntity aiEval = findAiEvaluation(p, jobKey, trackId);
        List<GuidedQuestionDto> guided = buildGuidedQuestions(aiEval, logs);
        List<EvaluationHistoryDto> history = listEvaluationHistory(p, jobKey, trackId);
        ScoreDiffDto latestDiff = history.stream()
                .map(EvaluationHistoryDto::getDeltaSummary)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);

        String lastIntelAt = logs.stream()
                .map(l -> l.getUpdatedAt() != null ? l.getUpdatedAt() : l.getCreatedAt())
                .filter(Objects::nonNull)
                .max(Comparator.naturalOrder())
                .orElse(null);
        String lastAnalyzedAt = aiEval != null && aiEval.getAnalyzedAt() != null
                ? aiEval.getAnalyzedAt().format(TS_FMT) : null;
        boolean hasUnapplied = hasUnappliedIntel(logs, aiEval);

        return JobIntelBundleDto.builder()
                .platform(p)
                .jobId(job.getId())
                .jobKey(jobKey)
                .companyName(job.getCompanyName())
                .jobName(job.getJobName())
                .trackId(trackId)
                .logs(logs)
                .mergedFacts(mergedFacts)
                .guidedQuestions(guided)
                .history(history)
                .latestDiff(latestDiff)
                .hasUnappliedIntel(hasUnapplied)
                .lastIntelAt(lastIntelAt)
                .lastAnalyzedAt(lastAnalyzedAt)
                .aiConfigured(isAiConfigured())
                .build();
    }

    public boolean hasUnappliedIntel(String platform, String jobKey, JobEvaluationEntity aiEval) {
        return hasUnappliedIntel(listIntelLogs(platform, jobKey), aiEval);
    }

    public static boolean hasUnappliedIntel(List<JobIntelLogDto> logs, JobEvaluationEntity aiEval) {
        String applied = aiEval != null ? aiEval.getAiIntelInputHash() : null;
        if (applied == null) return logs != null && !logs.isEmpty();
        return !applied.equals(intelInputHash(logs));
    }

    private static String intelInputHash(List<JobIntelLogDto> logs) {
        if (logs == null || logs.isEmpty()) return "";
        try {
            byte[] snapshot = MAPPER.writeValueAsBytes(logs);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(snapshot));
        } catch (NoSuchAlgorithmException | JsonProcessingException e) {
            throw new IllegalStateException("无法记录情报输入版本", e);
        }
    }

    public static StructuredIntelFactsDto mergeStructuredFacts(List<JobIntelLogDto> logs) {
        StructuredIntelFactsDto merged = new StructuredIntelFactsDto();
        if (logs == null) return merged;
        for (JobIntelLogDto log : logs) {
            StructuredIntelFactsDto f = log.getStructuredFacts();
            if (f == null) continue;
            if (f.getMonthlySalaryK() != null) merged.setMonthlySalaryK(f.getMonthlySalaryK());
            if (f.getSalaryMonths() != null) merged.setSalaryMonths(f.getSalaryMonths());
            if (f.getAnnualBonusK() != null) merged.setAnnualBonusK(f.getAnnualBonusK());
            if (f.getProbationDiscountPct() != null) merged.setProbationDiscountPct(f.getProbationDiscountPct());
            if (f.getProbationMonths() != null) merged.setProbationMonths(f.getProbationMonths());
            if (isNonBlank(f.getWorkSchedule())) merged.setWorkSchedule(f.getWorkSchedule());
            if (f.getWeeklyWorkHours() != null) merged.setWeeklyWorkHours(f.getWeeklyWorkHours());
            if (f.getCommuteMinutesOneWay() != null) merged.setCommuteMinutesOneWay(f.getCommuteMinutesOneWay());
            if (isNonBlank(f.getTeamSize())) merged.setTeamSize(f.getTeamSize());
            if (isNonBlank(f.getReportTo())) merged.setReportTo(f.getReportTo());
            if (isNonBlank(f.getConversionRate())) merged.setConversionRate(f.getConversionRate());
            if (isNonBlank(f.getBenefitsSummary())) merged.setBenefitsSummary(f.getBenefitsSummary());
            if (isNonBlank(f.getOfferDeadline())) merged.setOfferDeadline(f.getOfferDeadline());
            if (isNonBlank(f.getOtherTerms())) merged.setOtherTerms(f.getOtherTerms());
        }
        return merged;
    }

    private List<GuidedQuestionDto> buildGuidedQuestions(JobEvaluationEntity aiEval, List<JobIntelLogDto> logs) {
        Map<String, String> answeredByQuestion = new LinkedHashMap<>();
        for (JobIntelLogDto l : logs) {
            if (l.getQaAnswers() == null) continue;
            for (IntelQaAnswerDto qa : l.getQaAnswers()) {
                if (qa == null || !isNonBlank(qa.getQuestion())) continue;
                String normQ = normalizeQuestionKey(qa.getQuestion());
                if (isNonBlank(qa.getAnswer())) {
                    answeredByQuestion.put(normQ, qa.getAnswer().trim());
                } else if (qa.isResolved()) {
                    answeredByQuestion.putIfAbsent(normQ, "已核实");
                }
            }
        }

        List<GuidedQuestionDto> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (aiEval != null && isNonBlank(aiEval.getInterviewQuestionsJson())) {
            List<InterviewQuestionDto> aiQuestions = parseInterviewQuestions(aiEval.getInterviewQuestionsJson());
            for (InterviewQuestionDto q : aiQuestions) {
                if (q == null || !isNonBlank(q.getQuestion())) continue;
                String key = normalizeQuestionKey(q.getQuestion());
                if (!seen.add(key)) continue;
                String ans = answeredByQuestion.get(key);
                out.add(GuidedQuestionDto.builder()
                        .category(isNonBlank(q.getCategory()) ? q.getCategory().trim() : "待核实")
                        .question(q.getQuestion().trim())
                        .purpose(q.getPurpose())
                        .fromAi(true)
                        .answered(ans != null)
                        .latestAnswer(ans)
                        .build());
            }
        }
        if (out.isEmpty()) {
            for (GuidedQuestionDto def : DEFAULT_GUIDED_QUESTIONS) {
                String key = normalizeQuestionKey(def.getQuestion());
                String ans = answeredByQuestion.get(key);
                out.add(GuidedQuestionDto.builder()
                        .category(def.getCategory())
                        .question(def.getQuestion())
                        .purpose(def.getPurpose())
                        .fromAi(false)
                        .answered(ans != null)
                        .latestAnswer(ans)
                        .build());
            }
        }
        return out;
    }

    // ==================== 供 AiDeepAnalysisService 使用的脱敏一手情报上下文 ====================

    public record SanitizedIntelContext(int logCount, int answeredQuestionCount, String promptBlock,
                                        Set<String> supportedExternalDims, String inputHash) {
        public static SanitizedIntelContext empty() {
            return new SanitizedIntelContext(0, 0, "", Set.of(), "");
        }
    }

    public SanitizedIntelContext buildSanitizedIntelContext(String platform, String jobKey) {
        List<JobIntelLogDto> logs = listIntelLogs(platform, jobKey);
        if (logs.isEmpty()) return SanitizedIntelContext.empty();
        // 基于同一次读取生成输入版本，分析完成时不会把稍后新增、编辑或删除的情报当成已应用。
        String inputHash = intelInputHash(logs);
        StructuredIntelFactsDto merged = mergeStructuredFacts(logs);
        StringBuilder sb = new StringBuilder();
        Set<String> supported = new HashSet<>();
        if (merged != null && !merged.isEmpty()) {
            sb.append("【已核实结构化事实汇总】\n");
            if (merged.getMonthlySalaryK() != null) {
                sb.append("- 实聊月薪：").append(merged.getMonthlySalaryK()).append("K");
                if (merged.getSalaryMonths() != null) sb.append(" × ").append(merged.getSalaryMonths()).append("薪");
                if (merged.getAnnualBonusK() != null && merged.getAnnualBonusK() > 0) {
                    sb.append(" + 额外年终/补贴 ").append(merged.getAnnualBonusK()).append("K");
                }
                sb.append("\n");
            } else {
                if (merged.getSalaryMonths() != null) sb.append("- 发薪月数：").append(merged.getSalaryMonths()).append("\n");
                if (merged.getAnnualBonusK() != null) sb.append("- 年终/补贴：").append(merged.getAnnualBonusK()).append("K\n");
            }
            if (merged.getProbationDiscountPct() != null) {
                sb.append("- 试用期薪资比例：").append(merged.getProbationDiscountPct()).append("%");
                if (merged.getProbationMonths() != null) sb.append("（").append(merged.getProbationMonths()).append("个月）");
                sb.append("\n");
            }
            if (isNonBlank(merged.getWorkSchedule()) || merged.getWeeklyWorkHours() != null) {
                sb.append("- 实际作息：").append(M3DecisionModels.workScheduleLabel(
                        merged.getWorkSchedule(), merged.getWeeklyWorkHours())).append("\n");
            }
            if (merged.getCommuteMinutesOneWay() != null) {
                sb.append("- 单程通勤：约 ").append(merged.getCommuteMinutesOneWay()).append(" 分钟\n");
            }
            appendIntelFact(sb, supported, "团队规模", sanitize(merged.getTeamSize(), 80));
            appendIntelFact(sb, supported, "汇报对象", sanitize(merged.getReportTo(), 80));
            appendIntelFact(sb, supported, "转正/试用期资料", sanitize(merged.getConversionRate(), 120));
            appendIntelFact(sb, supported, "五险一金与福利", sanitize(merged.getBenefitsSummary(), 300));
            appendIntelFact(sb, supported, "其他核实条款", sanitize(merged.getOtherTerms(), 400));
        }

        sb.append("【按时间顺序记录的一线沟通 / 面试纪要】\n");
        Comparator<JobIntelLogDto> chronological = Comparator.comparing(JobIntelLogDto::getCreatedAt,
                Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(JobIntelLogDto::getId);
        List<JobIntelLogDto> newestFirst = logs.stream().sorted(Comparator.comparing(
                        (JobIntelLogDto row) -> row.getUpdatedAt(), Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(chronological).reversed()).toList();
        Map<Long, IntelPromptEntry> selected = new HashMap<>();
        int length = sb.length();
        for (JobIntelLogDto row : newestFirst) {
            IntelPromptEntry entry = renderPromptEntry(row);
            if (!selected.isEmpty() && length + entry.text().length() > INTEL_PROMPT_TARGET) break;
            selected.put(row.getId(), entry);
            length += entry.text().length();
        }
        int answeredCount = 0;
        for (JobIntelLogDto row : logs) {
            IntelPromptEntry entry = selected.get(row.getId());
            if (entry == null) continue;
            sb.append(entry.text());
            supported.addAll(entry.supportedDims());
            answeredCount += entry.answeredCount();
        }
        return new SanitizedIntelContext(selected.size(), answeredCount, sb.toString().trim(), Set.copyOf(supported), inputHash);
    }

    private record IntelPromptEntry(String text, Set<String> supportedDims, int answeredCount) {}

    private static IntelPromptEntry renderPromptEntry(JobIntelLogDto log) {
        StringBuilder text = new StringBuilder("- [").append(log.getCreatedAt() != null ? log.getCreatedAt() : "-")
                .append(" · ").append(log.getSourceTypeLabel()).append("] ").append(sanitize(log.getTitle(), 100)).append('\n');
        Set<String> supported = new HashSet<>();
        int answered = 0;
        for (IntelQaAnswerDto qa : log.getQaAnswers()) {
            if (qa == null || !isNonBlank(qa.getQuestion()) || (!qa.isResolved() && !isNonBlank(qa.getAnswer()))) continue;
            answered++;
            String question = sanitize(qa.getQuestion(), 220);
            String answer = sanitize(qa.getAnswer(), Integer.MAX_VALUE);
            text.append("  - 已核实问题：").append(question);
            if (answer.isBlank()) {
                text.append("（已确认）\n");
            } else {
                text.append(" → 答复：").append(answer).append('\n');
                collectExternalEvidence(supported, question, answer);
            }
        }
        appendIntelFact(text, supported, "沟通/面试纪要", sanitize(log.getContent(), Integer.MAX_VALUE));
        if (!log.getImages().isEmpty()) text.append("  - 本地存档截图：").append(log.getImages().size()).append(" 张\n");
        return new IntelPromptEntry(text.toString(), supported, answered);
    }

    private static void appendIntelFact(StringBuilder target, Set<String> supported, String label, String value) {
        if (value.isBlank()) return;
        target.append("- ").append(label).append("：").append(value).append('\n');
        collectExternalEvidence(supported, "", value);
    }

    private static void collectExternalEvidence(Set<String> supported, String question, String evidence) {
        boolean fundingQuestion = FUNDING_TOPIC.matcher(question).find();
        boolean outlookQuestion = OUTLOOK_TOPIC.matcher(question).find();
        for (String clause : evidence.split("[。；;，,\\r\\n！!]+")) {
            if (UNCERTAIN_INTEL.matcher(clause).find()) continue;
            boolean funding = FUNDING_TOPIC.matcher(clause).find();
            boolean outlook = OUTLOOK_TOPIC.matcher(clause).find();
            if ((funding || fundingQuestion && !outlookQuestion && !outlook) && FUNDING_DETAIL.matcher(clause).find()) {
                supported.add(ScoringModels.DIM_PROJECT_FUNDING);
            }
            if ((outlook || outlookQuestion && !fundingQuestion && !funding) && OUTLOOK_DETAIL.matcher(clause).find()) {
                supported.add(ScoringModels.DIM_INDUSTRY_OUTLOOK);
            }
        }
    }

    // ==================== 历史版本快照与 Score Diff ====================

    public EvaluationHistoryDto recordEvaluationHistory(
            JobEvaluationEntity previousEval,
            JobEvaluationEntity currentEval,
            int intelCount,
            int resolvedQuestionCount
    ) {
        if (historyMapper == null || currentEval == null || !isNonBlank(currentEval.getJobKey())) {
            return null;
        }
        String p = ScoringModels.normalizePlatform(currentEval.getPlatform());
        String jobKey = currentEval.getJobKey();
        long trackId = currentEval.getTrackId() != null && currentEval.getTrackId() > 0 ? currentEval.getTrackId() : 1L;

        List<JobEvaluationHistoryEntity> existingHist = historyMapper.selectList(
                new QueryWrapper<JobEvaluationHistoryEntity>()
                        .eq("platform", p)
                        .eq("job_key", jobKey)
                        .eq("track_id", trackId)
                        .orderByDesc("revision_no")
                        .last("LIMIT 1"));
        int prevRev = existingHist.isEmpty() || existingHist.get(0).getRevisionNo() == null
                ? 0 : existingHist.get(0).getRevisionNo();

        // 若此前已有旧 AI 评估但尚无历史记录（老数据升级兼容），先补一条 revision 1 基线快照，保证首次增量重评就能看到 Score Diff！
        if (prevRev == 0 && previousEval != null) {
            JobEvaluationHistoryEntity baseline = toHistoryEntity(previousEval, 1, "INITIAL_AI_DEEP", 0, null);
            historyMapper.insert(baseline);
            prevRev = 1;
        }

        int nextRev = prevRev + 1;
        String triggerReason = previousEval == null
                ? "INITIAL_AI_DEEP"
                : (intelCount > 0 ? "INTEL_REEVAL" : "MANUAL_REEVAL");

        ScoreDiffDto diff = previousEval != null
                ? computeScoreDiff(previousEval, currentEval, prevRev, nextRev, resolvedQuestionCount)
                : null;

        JobEvaluationHistoryEntity row = toHistoryEntity(currentEval, nextRev, triggerReason, intelCount, diff);
        historyMapper.insert(row);
        return toHistoryDto(row);
    }

    public List<EvaluationHistoryDto> listEvaluationHistory(String platform, String jobKey, long trackId) {
        if (historyMapper == null || !isNonBlank(jobKey)) return Collections.emptyList();
        List<JobEvaluationHistoryEntity> rows = historyMapper.selectList(
                new QueryWrapper<JobEvaluationHistoryEntity>()
                        .eq("platform", ScoringModels.normalizePlatform(platform))
                        .eq("job_key", jobKey)
                        .eq("track_id", trackId > 0 ? trackId : 1L)
                        .orderByDesc("revision_no")
                        .last("LIMIT 12"));
        List<EvaluationHistoryDto> out = new ArrayList<>(rows.size());
        for (JobEvaluationHistoryEntity e : rows) {
            out.add(toHistoryDto(e));
        }
        return out;
    }

    public ScoreDiffDto loadLatestScoreDiff(String platform, String jobKey, long trackId) {
        List<EvaluationHistoryDto> list = listEvaluationHistory(platform, jobKey, trackId);
        for (EvaluationHistoryDto h : list) {
            if (h.getDeltaSummary() != null) {
                return h.getDeltaSummary();
            }
        }
        return null;
    }

    public static ScoreDiffDto computeScoreDiff(
            JobEvaluationEntity prev,
            JobEvaluationEntity curr,
            int prevRev,
            int currRev,
            int resolvedQuestionCount
    ) {
        if (prev == null || curr == null) return null;
        Double prevScore = prev.getTotalScore();
        Double currScore = curr.getTotalScore();
        Double scoreDelta = (prevScore != null && currScore != null)
                ? ScoringAggregator.round1(currScore - prevScore) : null;

        Double prevCov = prev.getCoverageRatio();
        Double currCov = curr.getCoverageRatio();
        Double covDelta = (prevCov != null && currCov != null)
                ? Math.round((currCov - prevCov) * 1000.0) / 1000.0 : null;

        Map<String, DimensionScore> prevDims = PreScreenScoringService.parseDimensions(prev.getDimensionScoresJson());
        Map<String, DimensionScore> currDims = PreScreenScoringService.parseDimensions(curr.getDimensionScoresJson());

        List<DimensionDeltaDto> deltas = new ArrayList<>();
        List<String> newlyIlluminatedNames = new ArrayList<>();
        for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
            DimensionMeta meta = ScoringModels.DIMENSION_META_MAP.get(key);
            String label = meta != null ? meta.getLabel() : key;
            DimensionScore pd = prevDims.get(key);
            DimensionScore cd = currDims.get(key);
            boolean pScored = pd != null && ScoringModels.STATUS_SCORED.equals(pd.getStatus()) && pd.getScore() != null;
            boolean cScored = cd != null && ScoringModels.STATUS_SCORED.equals(cd.getStatus()) && cd.getScore() != null;

            boolean newlyIlluminated = !pScored && cScored;
            Double dVal = (pScored && cScored) ? ScoringAggregator.round1(cd.getScore() - pd.getScore()) : null;
            if (newlyIlluminated) {
                newlyIlluminatedNames.add(label);
            }
            if (newlyIlluminated || (pScored && !cScored) || (dVal != null && Math.abs(dVal) >= 1.0)) {
                deltas.add(DimensionDeltaDto.builder()
                        .key(key)
                        .label(label)
                        .previousStatus(pScored ? ScoringModels.STATUS_SCORED : ScoringModels.STATUS_UNKNOWN)
                        .currentStatus(cScored ? ScoringModels.STATUS_SCORED : ScoringModels.STATUS_UNKNOWN)
                        .previousScore(pScored ? pd.getScore() : null)
                        .currentScore(cScored ? cd.getScore() : null)
                        .delta(dVal)
                        .newlyIlluminated(newlyIlluminated)
                        .currentReason(cd != null ? cd.getReason() : null)
                        .build());
            }
        }
        // 新点亮维度排最前，其次按变化绝对值降序
        deltas.sort((a, b) -> {
            if (a.isNewlyIlluminated() != b.isNewlyIlluminated()) {
                return a.isNewlyIlluminated() ? -1 : 1;
            }
            double absA = a.getDelta() != null ? Math.abs(a.getDelta()) : 0.0;
            double absB = b.getDelta() != null ? Math.abs(b.getDelta()) : 0.0;
            return Double.compare(absB, absA);
        });

        List<RedFlagDto> prevFlags = parseRedFlags(prev.getRedFlagsJson());
        List<RedFlagDto> currFlags = parseRedFlags(curr.getRedFlagsJson());
        Set<String> prevFlagTitles = new HashSet<>();
        for (RedFlagDto f : prevFlags) {
            if (f != null && isNonBlank(f.getTitle())) prevFlagTitles.add(f.getTitle().trim().toLowerCase(Locale.ROOT));
        }
        List<String> newFlagTitles = new ArrayList<>();
        for (RedFlagDto f : currFlags) {
            if (f != null && isNonBlank(f.getTitle())
                    && !prevFlagTitles.contains(f.getTitle().trim().toLowerCase(Locale.ROOT))) {
                newFlagTitles.add(f.getTitle().trim());
            }
        }

        StringBuilder summary = new StringBuilder();
        if (prevScore != null && currScore != null) {
            String sign = scoreDelta != null && scoreDelta > 0 ? "+" : "";
            summary.append(String.format(Locale.ROOT, "总分 %.1f → %.1f（%s%.1f）",
                    prevScore, currScore, sign, scoreDelta != null ? scoreDelta : 0.0));
        }
        if (isNonBlank(prev.getGrade()) && isNonBlank(curr.getGrade()) && !prev.getGrade().equals(curr.getGrade())) {
            summary.append("，评级 ").append(prev.getGrade()).append(" → ").append(curr.getGrade());
        }
        if (!newlyIlluminatedNames.isEmpty()) {
            summary.append("，点亮 ").append(newlyIlluminatedNames.size()).append(" 个待查证维度（")
                    .append(String.join("、", newlyIlluminatedNames.subList(0, Math.min(3, newlyIlluminatedNames.size()))))
                    .append("）");
        }
        if (prevCov != null && currCov != null && Math.abs(currCov - prevCov) >= 0.01) {
            summary.append(String.format(Locale.ROOT, "，证据覆盖率 %d%% → %d%%",
                    Math.round(prevCov * 100), Math.round(currCov * 100)));
        }
        if (!newFlagTitles.isEmpty()) {
            summary.append("，新增风险提示：").append(newFlagTitles.get(0));
        }
        if (summary.isEmpty()) {
            summary.append("已完成新一轮增量重评，核心评分保持稳定");
        }

        return ScoreDiffDto.builder()
                .previousRevision(prevRev)
                .currentRevision(currRev)
                .previousScore(prevScore)
                .currentScore(currScore)
                .scoreDelta(scoreDelta)
                .previousGrade(prev.getGrade())
                .currentGrade(curr.getGrade())
                .previousCoverageRatio(prevCov)
                .currentCoverageRatio(currCov)
                .coverageDelta(covDelta)
                .newlyIlluminatedCount(newlyIlluminatedNames.size())
                .dimensionDeltas(deltas)
                .newRedFlagTitles(newFlagTitles)
                .resolvedQuestionCount(resolvedQuestionCount)
                .summary(summary.toString())
                .build();
    }

    // ==================== 内部工具 ====================

    private JobEvaluationEntity findAiEvaluation(String platform, String jobKey, long trackId) {
        if (evaluationMapper == null || !isNonBlank(jobKey)) return null;
        return evaluationMapper.selectOne(new QueryWrapper<JobEvaluationEntity>()
                .eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("job_key", jobKey)
                .eq("eval_stage", ScoringModels.STAGE_AI_DEEP)
                .eq("track_id", trackId > 0 ? trackId : 1L));
    }

    private JobEvaluationHistoryEntity toHistoryEntity(
            JobEvaluationEntity eval, int revNo, String triggerReason, int intelCount, ScoreDiffDto diff
    ) {
        JobEvaluationHistoryEntity e = new JobEvaluationHistoryEntity();
        e.setPlatform(ScoringModels.normalizePlatform(eval.getPlatform()));
        e.setJobKey(eval.getJobKey());
        e.setTrackId(eval.getTrackId() != null && eval.getTrackId() > 0 ? eval.getTrackId() : 1L);
        e.setRevisionNo(revNo);
        e.setTriggerReason(triggerReason);
        e.setIntelCount(intelCount);
        e.setTotalScore(eval.getTotalScore());
        e.setSubjectiveScore(eval.getSubjectiveScore());
        e.setObjectiveScore(eval.getObjectiveScore());
        e.setRiskPenalty(eval.getRiskPenalty());
        e.setGrade(eval.getGrade());
        e.setQuadrantLabel(eval.getQuadrantLabel());
        e.setCoverageRatio(eval.getCoverageRatio());
        e.setDimensionScoresJson(eval.getDimensionScoresJson());
        e.setRedFlagsJson(eval.getRedFlagsJson());
        e.setInterviewQuestionsJson(eval.getInterviewQuestionsJson());
        e.setDeltaSummaryJson(diff != null ? writeJson(diff) : null);
        e.setModelUsed(eval.getModelUsed());
        e.setAnalyzedAt(eval.getAnalyzedAt() != null ? eval.getAnalyzedAt().format(TS_FMT) : LocalDateTime.now().format(TS_FMT));
        e.setCreatedAt(LocalDateTime.now().format(TS_FMT));
        return e;
    }

    private EvaluationHistoryDto toHistoryDto(JobEvaluationHistoryEntity e) {
        ScoreDiffDto diff = null;
        if (isNonBlank(e.getDeltaSummaryJson())) {
            try {
                diff = MAPPER.readValue(e.getDeltaSummaryJson(), ScoreDiffDto.class);
            } catch (Exception ignore) {}
        }
        return EvaluationHistoryDto.builder()
                .id(e.getId())
                .revisionNo(e.getRevisionNo())
                .triggerReason(e.getTriggerReason())
                .intelCount(e.getIntelCount())
                .totalScore(e.getTotalScore())
                .grade(e.getGrade())
                .coverageRatio(e.getCoverageRatio())
                .modelUsed(e.getModelUsed())
                .analyzedAt(e.getAnalyzedAt())
                .deltaSummary(diff)
                .build();
    }

    private JobIntelLogDto toDto(JobIntelLogEntity e) {
        List<IntelQaAnswerDto> qa = Collections.emptyList();
        if (isNonBlank(e.getQaAnswersJson())) {
            try {
                qa = MAPPER.readValue(e.getQaAnswersJson(), new TypeReference<>() {});
            } catch (Exception ignore) {}
        }
        StructuredIntelFactsDto facts = null;
        if (isNonBlank(e.getStructuredFactsJson())) {
            try {
                facts = MAPPER.readValue(e.getStructuredFactsJson(), StructuredIntelFactsDto.class);
            } catch (Exception ignore) {}
        }
        List<IntelImageDto> images = parseImages(e.getImagesJson());
        return JobIntelLogDto.builder()
                .id(e.getId())
                .platform(e.getPlatform())
                .jobKey(e.getJobKey())
                .sourceRowId(e.getSourceRowId())
                .sourceType(e.getSourceType())
                .sourceTypeLabel(M3DecisionModels.sourceTypeLabel(e.getSourceType()))
                .title(e.getTitle())
                .content(e.getContent())
                .qaAnswers(qa != null ? qa : Collections.emptyList())
                .structuredFacts(facts)
                .images(images)
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .build();
    }

    private List<IntelImageDto> cleanImages(List<IntelImageDto> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        List<IntelImageDto> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (IntelImageDto item : raw) {
            if (item == null || item.getFileName() == null) continue;
            String fn = item.getFileName().trim();
            if (!SAFE_IMAGE_NAME.matcher(fn).matches() || !seen.add(fn)) continue;
            LoadedIntelImage loaded = loadImageFile(fn);
            if (loaded == null) continue;
            long size = item.getSizeBytes();
            try {
                size = Files.size(loaded.path());
            } catch (IOException ignore) {}
            out.add(IntelImageDto.builder()
                    .fileName(fn)
                    .originalName(clampNullable(item.getOriginalName(), 120))
                    .mimeType(loaded.mimeType())
                    .sizeBytes(size)
                    .url("/api/scoring/intel/images/" + fn)
                    .build());
            if (out.size() >= MAX_IMAGES_PER_LOG) break;
        }
        return out;
    }

    private static List<IntelImageDto> parseImages(String json) {
        if (!isNonBlank(json)) return Collections.emptyList();
        try {
            List<IntelImageDto> list = MAPPER.readValue(json, new TypeReference<>() {});
            return list != null ? list : Collections.emptyList();
        } catch (Exception ignore) {
            return Collections.emptyList();
        }
    }

    private void deleteUnreferencedImages(List<IntelImageDto> images) {
        for (IntelImageDto img : images) {
            if (img == null) continue;
            try {
                deleteDraftImage(img.getFileName());
            } catch (RuntimeException e) {
                log.warn("无法确认情报截图是否仍有引用 ({})", e.getClass().getSimpleName());
            }
        }
    }

    void cleanImagesAfterCommit(List<IntelImageDto> images) {
        if (images.isEmpty()) return;
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            deleteUnreferencedImages(images);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        deleteUnreferencedImages(images);
                    }
                });
    }

    private static String[] detectImageType(byte[] b) {
        if (b.length >= 8
                && (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) {
            return new String[]{"png", "image/png"};
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return new String[]{"jpg", "image/jpeg"};
        }
        if (b.length >= 12
                && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return new String[]{"webp", "image/webp"};
        }
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') {
            return new String[]{"gif", "image/gif"};
        }
        return null;
    }

    private static String mimeByExtension(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        return "image/jpeg";
    }

    private static List<IntelQaAnswerDto> cleanQaAnswers(List<IntelQaAnswerDto> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        List<IntelQaAnswerDto> out = new ArrayList<>();
        for (IntelQaAnswerDto item : raw) {
            if (item == null || !isNonBlank(item.getQuestion())) continue;
            String ans = clampNullable(item.getAnswer(), 1000);
            if (ans == null && !item.isResolved()) continue;
            out.add(IntelQaAnswerDto.builder()
                    .category(clampNullable(item.getCategory(), 40))
                    .question(clampNullable(item.getQuestion(), 220))
                    .purpose(clampNullable(item.getPurpose(), 200))
                    .answer(ans)
                    .resolved(ans != null || item.isResolved())
                    .build());
            if (out.size() >= 12) break;
        }
        return out;
    }

    private static StructuredIntelFactsDto cleanStructuredFacts(StructuredIntelFactsDto raw) {
        if (raw == null) return null;
        StructuredIntelFactsDto f = new StructuredIntelFactsDto();
        if (raw.getMonthlySalaryK() != null && raw.getMonthlySalaryK() > 0 && raw.getMonthlySalaryK() <= 500) {
            f.setMonthlySalaryK(Math.round(raw.getMonthlySalaryK() * 10.0) / 10.0);
        }
        if (raw.getSalaryMonths() != null && raw.getSalaryMonths() >= 1 && raw.getSalaryMonths() <= 36) {
            f.setSalaryMonths(Math.round(raw.getSalaryMonths() * 10.0) / 10.0);
        }
        if (raw.getAnnualBonusK() != null && raw.getAnnualBonusK() >= 0 && raw.getAnnualBonusK() <= 2000) {
            f.setAnnualBonusK(Math.round(raw.getAnnualBonusK() * 10.0) / 10.0);
        }
        if (raw.getProbationDiscountPct() != null && raw.getProbationDiscountPct() >= 50 && raw.getProbationDiscountPct() <= 100) {
            f.setProbationDiscountPct(raw.getProbationDiscountPct());
        }
        if (raw.getProbationMonths() != null && raw.getProbationMonths() >= 0 && raw.getProbationMonths() <= 12) {
            f.setProbationMonths(raw.getProbationMonths());
        }
        if (isNonBlank(raw.getWorkSchedule())) {
            f.setWorkSchedule(M3DecisionModels.normalizeWorkSchedule(raw.getWorkSchedule()));
        }
        if (raw.getWeeklyWorkHours() != null && raw.getWeeklyWorkHours() >= 10 && raw.getWeeklyWorkHours() <= 100) {
            f.setWeeklyWorkHours(Math.round(raw.getWeeklyWorkHours() * 10.0) / 10.0);
        }
        if (raw.getCommuteMinutesOneWay() != null && raw.getCommuteMinutesOneWay() >= 0 && raw.getCommuteMinutesOneWay() <= 240) {
            f.setCommuteMinutesOneWay(raw.getCommuteMinutesOneWay());
        }
        f.setTeamSize(clampNullable(raw.getTeamSize(), 80));
        f.setReportTo(clampNullable(raw.getReportTo(), 80));
        f.setConversionRate(clampNullable(raw.getConversionRate(), 120));
        f.setBenefitsSummary(clampNullable(raw.getBenefitsSummary(), 300));
        f.setOfferDeadline(clampNullable(raw.getOfferDeadline(), 60));
        f.setOtherTerms(clampNullable(raw.getOtherTerms(), 400));
        return f.isEmpty() ? null : f;
    }

    private static List<InterviewQuestionDto> parseInterviewQuestions(String json) {
        if (!isNonBlank(json)) return Collections.emptyList();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private static List<RedFlagDto> parseRedFlags(String json) {
        if (!isNonBlank(json)) return Collections.emptyList();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private static String normalizeQuestionKey(String q) {
        if (q == null) return "";
        return q.trim().replaceAll("[\\s？?。！!，,：:]+", "").toLowerCase(Locale.ROOT);
    }

    private static String sanitize(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = ResumeSanitizer.sanitizeForExternalAi(raw).trim();
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen) + "...";
    }

    private static String clampNullable(String raw, int maxLen) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }
}
