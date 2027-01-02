package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.mapper.BossConfigMapper;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ResumeModels.AdvantageVersionDto;
import com.zeqi.application.scoring.dto.ResumeModels.CreateBlankResumeRequest;
import com.zeqi.application.scoring.dto.ResumeModels.DuplicateResumeHintDto;
import com.zeqi.application.scoring.dto.ResumeModels.OnlineResumeCompareRequest;
import com.zeqi.application.scoring.dto.ResumeModels.OnlineResumeCompareResponse;
import com.zeqi.application.scoring.dto.ResumeModels.OnlineSyncCheckItemDto;
import com.zeqi.application.scoring.dto.ResumeModels.OptimizeAdvantageRequest;
import com.zeqi.application.scoring.dto.ResumeModels.OptimizeAdvantageResponse;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeDraftDto;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeProjectDto;
import com.zeqi.application.scoring.dto.ResumeModels.ResumeSummaryDto;
import com.zeqi.application.scoring.dto.ResumeModels.SanitizeSummaryDto;
import com.zeqi.application.scoring.dto.ResumeModels.SaveTailoredResumeRequest;
import com.zeqi.application.scoring.dto.ResumeModels.StoredParsePayload;
import com.zeqi.application.scoring.dto.ResumeModels.UpdateResumeContentRequest;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.UserPreferenceProfileEntity;
import com.zeqi.application.scoring.entity.UserResumeEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.mapper.UserResumeMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.ai.AiRoutingModels.AiScene;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 本地简历档案中心服务：
 * - 安全落盘到 ZEQI_DATA_DIR/resumes/{resumeId}/source.{ext}（绝不进库、不进 JAR、不入 Git）
 * - SHA-256 重复检测（支持复用或强制新建副本）
 * - 上传与重解析严格不修改 user_preference_profile（只有用户 Diff 确认保存后才回填）
 * - 删除简历时同步清理磁盘目录并解除 active_resume_id 绑定，绝不误清空用户已保存的 resume_text
 */
@Slf4j
@Service
public class UserResumeService {
    private static final int MAX_CONFIRMED_RESUME_CHARS = 200_000;

    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\u0000-\\u001F\\u007F]");

    private final UserResumeMapper userResumeMapper;
    private final UserPreferenceProfileMapper profileMapper;
    private final ResumeDocumentExtractor documentExtractor;
    private final ResumeParserService parserService;
    private final ZeQiRuntimeProperties runtimeProperties;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private BossResumeImageService bossResumeImageService;

    @Autowired(required = false)
    private BossConfigMapper bossConfigMapper;

    @Autowired(required = false)
    private com.zeqi.application.scoring.mapper.JobTrackMapper jobTrackMapper;

    @Autowired(required = false)
    private JobApplicationTrackerMapper trackerMapper;

    @Autowired(required = false)
    private BossService bossService;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private List<PlatformResumeProvider> platformResumeProviders = List.of();

    @Autowired(required = false)
    private AiService aiService;

    @Autowired(required = false)
    @Lazy
    private PreScreenScoringService preScreenScoringService;

    @Lazy
    @Autowired(required = false)
    private com.zeqi.application.career.AgentMemoryService careerMemory;

    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.zeqi.worker.scheduler.PlatformMonitorCoordinator> monitorProvider;

    private void offerCareerCandidates(UserResumeEntity master, ParsedResumeDraftDto draft) {
        if (careerMemory == null || master == null || "AI_OPTIMIZED".equals(master.getGeneratedOrigin())
                || ResumeModels.KIND_TAILORED.equalsIgnoreCase(master.getResumeKind())) return;
        try {
            careerMemory.onMasterParsed(master.getId(), draft);
        } catch (RuntimeException e) {
            // 原件已落盘，不把可单独重试的素材整理失败误报为上传失败。
            log.warn("简历已保存，可在职业档案重新整理素材 (id={}, reason={})", master.getId(), e.getClass().getSimpleName());
        }
    }

    private ResumeParserService.LlmCaller llmCallerOverrideForTesting;
    private volatile Clock clock = Clock.systemDefaultZone();
    private final java.util.concurrent.atomic.AtomicReference<PendingReview> pendingReview =
            new java.util.concurrent.atomic.AtomicReference<>();

    private record PendingReview(String token, PlatformSyncSession session, PlatformResumeBaseline baseline,
            com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult sanitized,
            PlatformResumeSyncResult preview, long expiresAt) {}

    private PendingReview currentReview() {
        PendingReview review = pendingReview.get();
        if (review == null) return null;
        if (!review.session().current() || clock.millis() >= review.expiresAt()
                || !review.baseline().matches(findPlatformSyncResume(review.sanitized().platform()))) {
            pendingReview.compareAndSet(review, null);
            return null;
        }
        return review;
    }

    public PlatformResumeSyncResult getPendingResumeReview(String platform) {
        PendingReview review = currentReview();
        return review != null && review.sanitized().platform().equals(platform) ? review.preview() : null;
    }

    private static boolean needsResumeReview(UserResumeEntity existing, String sourceIdentity, String incoming) {
        // 默认简历换源、旧档尚无可比身份或正文缩短超过三成，才需要人工核对。
        String previous = existing.getSanitizedText();
        return sourceIdentity == null || !sourceIdentity.equals(existing.getPlatformResumeIdentity())
                || (previous != null && incoming.length() * 10L < previous.length() * 7L);
    }

    private static boolean needsCommercialShrinkOrIdentityReview(UserResumeEntity existing, String sourceIdentity, String incoming) {
        if (existing == null) return false;
        if (hasIdentityConflict(existing, sourceIdentity)) return true;
        String previous = firstNonBlank(existing.getSanitizedText(), existing.getStructuredMarkdown());
        return previous != null && previous.length() >= 200
                && incoming != null && incoming.length() * 10L < previous.length() * 7L;
    }

    public void setPlatformResumeProvidersForTesting(List<PlatformResumeProvider> providers) {
        this.platformResumeProviders = providers != null ? providers : List.of();
    }

    public void setLlmCallerForTesting(ResumeParserService.LlmCaller caller) {
        this.llmCallerOverrideForTesting = caller;
    }

    public void setClockForTesting(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    private LocalDateTime currentTime() {
        return LocalDateTime.now(clock);
    }

    /**
     * [PIT-07] Windows 粗粒度时钟（0.5–15.6ms）同毫秒连续写入会触发乐观锁冲突，updated_at 必须严格单调递增（2026-12-14 真机实证）。
     * 生成严格递增的简历更新时间戳：
     * {@code updated_at} 同时承担预览确认与并发写回的乐观锁版本校验；
     * 在 Windows 粗粒度系统时钟（0.5–15.6ms）或系统时间回拨时，连续写入可能取到相同时间导致冲突漏判。
     */
    LocalDateTime nextUpdatedAt(LocalDateTime previous) {
        LocalDateTime now = currentTime();
        if (previous != null && !now.isAfter(previous)) {
            return previous.plus(1, ChronoUnit.MILLIS);
        }
        return now;
    }

    private static final int DEFAULT_RENDER_MAX_PAGES = 4;
    private static final float PDF_RENDER_DPI = 160f;
    private static final int PRIMARY_MAX_WIDTH_PX = 1400;
    private static final int FALLBACK_MAX_WIDTH_PX = 1080;
    private static final int PAGE_DIVIDER_PX = 12;
    private static final long PNG_SWITCH_THRESHOLD_BYTES = 4L * 1024 * 1024;
    private static final long JPEG_DOWNSCALE_THRESHOLD_BYTES = 9L * 1024 * 1024;

    public record UploadResumeResult(
            ResumeSummaryDto resume,
            DuplicateResumeHintDto duplicateOf,
            boolean reusedExisting,
            String extractionStatus,
            String parseMode,
            SanitizeSummaryDto sanitizeSummary,
            ParsedResumeDraftDto draft,
            String sanitizedText,
            List<String> warnings,
            boolean aiFailed
    ) {}

    public record ReplaceMasterFileResult(
            UploadResumeResult upload,
            boolean imageRefreshed,
            boolean staleImageCleared
    ) {}

    public record ResumeDetailResult(
            ResumeSummaryDto resume,
            ParsedResumeDraftDto draft,
            String sanitizedText,
            String summaryText,
            SanitizeSummaryDto sanitizeSummary,
            List<String> warnings,
            ResumeModels.ResumeTailorWorkbenchDto tailorReport
    ) {}

    public record PlatformResumeSyncResult(
            boolean success,
            String platform,
            String status,
            String message,
            ResumeSummaryDto resume,
            ParsedResumeDraftDto draft,
            String sanitizedText,
            String summaryText,
            SanitizeSummaryDto sanitizeSummary,
            List<String> warnings,
            boolean reusedExisting,
            List<String> detectedAttachments,
            int staleAiReportsMarked,
            String reviewToken,
            String previousText
    ) {
        public PlatformResumeSyncResult(boolean success, String platform, String status, String message,
                ResumeSummaryDto resume, ParsedResumeDraftDto draft, String sanitizedText, String summaryText,
                SanitizeSummaryDto sanitizeSummary, List<String> warnings, boolean reusedExisting,
                List<String> detectedAttachments, int staleAiReportsMarked) {
            this(success, platform, status, message, resume, draft, sanitizedText, summaryText,
                    sanitizeSummary, warnings, reusedExisting, detectedAttachments, staleAiReportsMarked, null, null);
        }
    }

    public record ResumeSyncProgress(
            String stage,
            String message,
            Long resumeId,
            String resumeTitle,
            String parseMode,
            String modelUsed,
            boolean useAi,
            boolean reusedExisting
    ) {}

    public record ResumeFileInfo(
            Path path,
            String fileName,
            String contentType,
            long size
    ) {}

    public record DeleteResumeResult(
            Long deletedId,
            Long activeResumeId
    ) {}

    public record SyncBossImageResult(
            ResumeSummaryDto resume,
            Map<String, Object> resumeImage,
            int renderedPages,
            int totalPages,
            int width,
            int height,
            String format,
            long sizeBytes,
            List<String> warnings
    ) {}

    public record ActiveResumeStructuredContext(
            Long resumeId,
            String title,
            LocalDateTime updatedAt,
            List<ParsedResumeProjectDto> projects
    ) {}

    @Autowired
    public UserResumeService(
            UserResumeMapper userResumeMapper,
            UserPreferenceProfileMapper profileMapper,
            ResumeDocumentExtractor documentExtractor,
            ResumeParserService parserService,
            ZeQiRuntimeProperties runtimeProperties
    ) {
        this.userResumeMapper = userResumeMapper;
        this.profileMapper = profileMapper;
        this.documentExtractor = documentExtractor;
        this.parserService = parserService;
        this.runtimeProperties = runtimeProperties != null ? runtimeProperties : new ZeQiRuntimeProperties();
    }

    public boolean isAiConfigured() {
        return parserService != null && parserService.isAiConfigured();
    }

    /**
     * 上传本地简历文件，完成安全校验、落盘、本地提取、本地脱敏与双轨结构化识别。
     * 严禁在本方法内修改 user_preference_profile。
     */
    public UploadResumeResult uploadResume(
            MultipartFile file,
            String customTitle,
            boolean useAi,
            boolean forceDuplicate
    ) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的简历文件");
        }
        if (file.getSize() > ResumeDocumentExtractor.MAX_FILE_SIZE_BYTES) {
            throw new IllegalArgumentException("简历文件大小不能超过 10MB");
        }

        Path storageDir = resolveStorageDir();
        Files.createDirectories(storageDir);
        Path tempFile = Files.createTempFile(storageDir, "resume-upload-", ".tmp");
        try {
            file.transferTo(tempFile);
            long actualSize = Files.size(tempFile);
            if (actualSize <= 0) {
                throw new IllegalArgumentException("简历文件内容为空");
            }
            if (actualSize > ResumeDocumentExtractor.MAX_FILE_SIZE_BYTES) {
                throw new IllegalArgumentException("简历文件大小不能超过 10MB");
            }

            String cleanFileName = sanitizeFileName(file.getOriginalFilename());
            boolean isPureImageUpload = isImageExtension(extractLowerExtension(cleanFileName));
            String imageFormatIfImage = isPureImageUpload ? detectValidatedImageExtension(tempFile) : null;
            ResumeDocumentExtractor.ExtractionResult extraction = isPureImageUpload
                    ? new ResumeDocumentExtractor.ExtractionResult(
                            imageFormatIfImage,
                            1,
                            ResumeModels.EXTRACT_IMAGE_ONLY,
                            "",
                            0,
                            List.of("已作为纯图片简历建档，可直接用于 Boss 图片简历发送；如需 AI 识别学历与技能，建议同时上传 PDF/Word 版"))
                    : documentExtractor.validateAndExtract(tempFile, cleanFileName);
            String sha256 = computeSha256(tempFile);

            // 检查同 SHA-256 重复原件
            UserResumeEntity existingDup = findLatestBySha256(sha256);
            DuplicateResumeHintDto duplicateHint = existingDup != null ? toDuplicateHint(existingDup) : null;
            if (existingDup != null && !forceDuplicate && hasReadableSourceFile(existingDup)) {
                ResumeDetailResult detail = buildDetailResult(existingDup, getCurrentProfileActiveResumeId());
                List<String> warnings = new ArrayList<>(detail.warnings());
                warnings.addFirst("检测到相同简历原件，已复用已有识别结果");
                return new UploadResumeResult(
                        detail.resume(),
                        duplicateHint,
                        true,
                        existingDup.getExtractionStatus(),
                        existingDup.getParseMode(),
                        detail.sanitizeSummary(),
                        detail.draft(),
                        detail.sanitizedText(),
                        warnings,
                        false
                );
            }

            // 本地脱敏（必须在任何 AI 外发前执行）
            ResumeSanitizer.SanitizeReport sanitizeReport =
                    ResumeSanitizer.sanitizeResumeWithReport(extraction.rawText());

            // 在 SQLite 写锁外执行双轨结构化识别，避免长时间持锁阻塞其他操作
            List<String> allWarnings = new ArrayList<>(extraction.warnings());
            String parseMode;
            String modelUsed = null;
            boolean aiFailed = false;
            ParsedResumeDraftDto draft;
            if (ResumeModels.EXTRACT_OK.equals(extraction.extractionStatus())) {
                ResumeParserService.ParseResult parseResult =
                        parserService.parse(sanitizeReport.sanitizedText(), useAi);
                parseMode = parseResult.parseMode();
                modelUsed = parseResult.modelUsed();
                aiFailed = parseResult.aiFailed();
                draft = parseResult.draft();
                allWarnings.addAll(parseResult.warnings());
                int rawSanitizedLen = sanitizeReport.sanitizedText() != null ? sanitizeReport.sanitizedText().trim().length() : 0;
                if (rawSanitizedLen > ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN
                        && allWarnings.stream().noneMatch(w -> w != null && w.contains("上限"))) {
                    allWarnings.add("简历正文共 " + rawSanitizedLen + " 字，超出 "
                            + ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN + " 字上限，解析正文仅保留前 "
                            + ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN + " 字；请先精简过长描述，避免末尾经历缺失。");
                }
            } else {
                parseMode = ResumeModels.PARSE_RAW_ONLY;
                draft = ParsedResumeDraftDto.builder()
                        .structuredMarkdown("")
                        .summaryText("")
                        .build();
            }

            String title = resolveTitle(customTitle, cleanFileName);
            StoredParsePayload payload = StoredParsePayload.builder()
                    .draft(draft)
                    .sanitizeSummary(sanitizeReport.summary())
                    .parserVersion(ResumeParserService.CURRENT_PARSER_VERSION)
                    .warnings(allWarnings)
                    .build();
            String payloadJson = toJson(payload);

            // 纯图简历同时初始化独立的投递附件，之后替换附件不影响原件。
            final Path sourceTemp = tempFile;
            final long finalSize = actualSize;
            final String finalParseMode = parseMode;
            final String finalModelUsed = modelUsed;
            final boolean pureImage = isPureImageUpload;
            final String initialRoleTagsJson = toJson(
                    draft.getSuggestedTargetRoles() != null ? draft.getSuggestedTargetRoles() : Collections.emptyList()
            );
            UserResumeEntity savedEntity = ScoringWriteLock.executeInWriteTransaction(
                    transactionManager,
                    this::primeResumeWriteLock,
                    () -> {
                        LocalDateTime now = currentTime();
                        UserResumeEntity entity = new UserResumeEntity();
                        entity.setTitle(title);
                        entity.setFileName(cleanFileName);
                        entity.setFileExt(extraction.fileExt());
                        entity.setFileSize(finalSize);
                        entity.setPageCount(extraction.pageCount());
                        entity.setFileSha256(sha256);
                        entity.setRelativePath("pending");
                        entity.setRoleTagsJson(initialRoleTagsJson);
                        entity.setResumeKind(ResumeModels.KIND_MASTER);
                        entity.setExtractionStatus(extraction.extractionStatus());
                        entity.setParseMode(finalParseMode);
                        entity.setModelUsed(finalModelUsed);
                        entity.setRawText(extraction.rawText());
                        entity.setSanitizedText(sanitizeReport.sanitizedText());
                        entity.setStructuredMarkdown(draft.getStructuredMarkdown());
                        entity.setSummaryText(draft.getSummaryText());
                        entity.setParsedProfileJson(payloadJson);
                        entity.setMaskedCount(sanitizeReport.summary().getTotalMasked());
                        entity.setIsActive(0);
                        entity.setCreatedAt(now);
                        entity.setUpdatedAt(now);
                        userResumeMapper.insert(entity);

                        String relPath = entity.getId() + "/source." + extraction.fileExt();
                        String imageRelPath = pureImage ? entity.getId() + "/image." + extraction.fileExt() : null;
                        Path targetPath = resolveSafePath(storageDir, relPath);
                        try {
                            Files.createDirectories(targetPath.getParent());
                            if (pureImage) {
                                Files.copy(sourceTemp, resolveSafePath(storageDir, imageRelPath), StandardCopyOption.REPLACE_EXISTING);
                            }
                            moveReplacing(sourceTemp, targetPath);
                        } catch (IOException ioEx) {
                            throw new IllegalStateException("简历原件写入本地磁盘失败：" + ioEx.getMessage(), ioEx);
                        }

                        UserResumeEntity pathPatch = new UserResumeEntity();
                        pathPatch.setId(entity.getId());
                        pathPatch.setRelativePath(relPath);
                        if (pureImage) {
                            pathPatch.setImageRelativePath(imageRelPath);
                        }
                        userResumeMapper.updateById(pathPatch);
                        entity.setRelativePath(relPath);
                        if (pureImage) {
                            entity.setImageRelativePath(imageRelPath);
                        }
                        return entity;
                    }
            );

            Long activeProfileResumeId = getCurrentProfileActiveResumeId();
            offerCareerCandidates(savedEntity, draft);
            ResumeSummaryDto summaryDto = toSummaryDto(savedEntity, activeProfileResumeId);
            log.info("已上传并解析本地简历档案: id={}, ext={}, size={}, extraction={}, parseMode={}, masked={}",
                    savedEntity.getId(), savedEntity.getFileExt(), savedEntity.getFileSize(),
                    savedEntity.getExtractionStatus(), savedEntity.getParseMode(), savedEntity.getMaskedCount());

            return new UploadResumeResult(
                    summaryDto,
                    duplicateHint,
                    false,
                    savedEntity.getExtractionStatus(),
                    savedEntity.getParseMode(),
                    sanitizeReport.summary(),
                    draft,
                    sanitizeReport.sanitizedText(),
                    allWarnings,
                    aiFailed
            );
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    /**
     * 原地上传新版文件替换已有本地母版原件：
     * - 严格保留原 ID、标题、全局默认态、适用求职方向绑定、自定义打招呼精炼简介及关联的岗位优化稿；
     * - 采用先备份再替换 + 事务失败自动回滚恢复机制，防止数据库写入异常导致原件被覆盖或残留孤儿文件；
     * - 更新磁盘原件、提取正文、脱敏统计、解析画像并单调推进 updated_at（关联定制稿自动标记待刷新）；
     * - 图片简历防错发保障：
     *   1) 纯图替换：更新为新版图片并在提交后清理旧扩展名图片；
     *   2) 新版 PDF 且此前有图简：先清空旧图引用再尝试自动重渲，重渲失败则清除旧图并持久化告警；
     *   3) 新版 DOCX/MD/TXT 且此前有图简：自动清除旧版图简并持久化提示，避免投递错发旧版本截图。
     */
    public ReplaceMasterFileResult replaceMasterFile(Long id, MultipartFile file, boolean useAi) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要替换上传的新版简历文件");
        }
        if (file.getSize() > ResumeDocumentExtractor.MAX_FILE_SIZE_BYTES) {
            throw new IllegalArgumentException("简历文件大小不能超过 10MB");
        }
        UserResumeEntity initial = requireResume(id);
        if (ResumeModels.KIND_TAILORED.equalsIgnoreCase(initial.getResumeKind())) {
            throw new IllegalArgumentException("岗位优化方案不支持替换原件，请在来源母版中上传新版文件");
        }
        if (initial.getPlatformSyncSource() != null && !initial.getPlatformSyncSource().isBlank()) {
            throw new IllegalArgumentException("平台在线简历为单向同步副本，请前往对应平台修改后再点「同步在线」刷新");
        }

        Path storageDir = resolveStorageDir();
        Files.createDirectories(storageDir);
        Path tempFile = Files.createTempFile(storageDir, "resume-replace-", ".tmp");
        try {
            file.transferTo(tempFile);
            long actualSize = Files.size(tempFile);
            if (actualSize <= 0) {
                throw new IllegalArgumentException("简历文件内容为空");
            }
            if (actualSize > ResumeDocumentExtractor.MAX_FILE_SIZE_BYTES) {
                throw new IllegalArgumentException("简历文件大小不能超过 10MB");
            }

            String cleanFileName = sanitizeFileName(file.getOriginalFilename());
            boolean isPureImageUpload = isImageExtension(extractLowerExtension(cleanFileName));
            String imageFormatIfImage = isPureImageUpload ? detectValidatedImageExtension(tempFile) : null;
            ResumeDocumentExtractor.ExtractionResult extraction = isPureImageUpload
                    ? new ResumeDocumentExtractor.ExtractionResult(
                            imageFormatIfImage,
                            1,
                            ResumeModels.EXTRACT_IMAGE_ONLY,
                            "",
                            0,
                            List.of("已替换为纯图片简历原件，可直接用于 Boss 图片简历发送"))
                    : documentExtractor.validateAndExtract(tempFile, cleanFileName);
            String sha256 = computeSha256(tempFile);

            if (!isPureImageUpload && !ResumeModels.EXTRACT_OK.equals(extraction.extractionStatus())) {
                if (ResumeModels.EXTRACT_SCANNED_IMAGE_ONLY.equals(extraction.extractionStatus())) {
                    throw new IllegalArgumentException(
                            "检测到新版文件为扫描件或纯图片型文档，无法提取可编辑文字；为避免清空现有正文与画像，已保留原母版，请导出文字版 PDF / DOCX 后再替换，或通过「导入简历」新建纯图片档案");
                }
                throw new IllegalArgumentException(
                        "未能从新版文件中提取到有效简历正文；为避免清空现有内容，已保留原母版，请检查文件完整性后重试");
            }

            ResumeSanitizer.SanitizeReport sanitizeReport =
                    ResumeSanitizer.sanitizeResumeWithReport(extraction.rawText());

            List<String> allWarnings = new ArrayList<>(extraction.warnings());
            String parseMode;
            String modelUsed = null;
            boolean aiFailed = false;
            ParsedResumeDraftDto draft;
            if (ResumeModels.EXTRACT_OK.equals(extraction.extractionStatus())) {
                ResumeParserService.ParseResult parseResult =
                        parserService.parse(sanitizeReport.sanitizedText(), useAi);
                parseMode = parseResult.parseMode();
                modelUsed = parseResult.modelUsed();
                aiFailed = parseResult.aiFailed();
                draft = parseResult.draft();
                allWarnings.addAll(parseResult.warnings());
                int rawSanitizedLen = sanitizeReport.sanitizedText() != null ? sanitizeReport.sanitizedText().trim().length() : 0;
                if (rawSanitizedLen > ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN
                        && allWarnings.stream().noneMatch(w -> w != null && w.contains("上限"))) {
                    allWarnings.add("简历正文共 " + rawSanitizedLen + " 字，超出 "
                            + ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN + " 字上限，解析正文仅保留前 "
                            + ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN + " 字；请先精简过长描述，避免末尾经历缺失。");
                }
            } else {
                parseMode = ResumeModels.PARSE_RAW_ONLY;
                draft = ParsedResumeDraftDto.builder()
                        .structuredMarkdown("")
                        .summaryText("")
                        .build();
            }

            final long finalSize = actualSize;
            final String finalParseMode = parseMode;
            final String finalModelUsed = modelUsed;
            final boolean pureImage = isPureImageUpload;
            final boolean isPdfUpload = !pureImage && ResumeModels.EXT_PDF.equals(extraction.fileExt());

            boolean hadImageBefore;
            boolean staleImageCleared = false;
            Path prevSourcePath;
            Path prevImagePath;
            Path targetSourcePath;
            Path targetImagePath;
            UserResumeEntity updated;

            ScoringWriteLock.LOCK.lock();
            try {
                UserResumeEntity existing = requireResume(id);
                if (ResumeModels.KIND_TAILORED.equalsIgnoreCase(existing.getResumeKind())) {
                    throw new IllegalArgumentException("岗位优化方案不支持替换原件");
                }
                if (existing.getPlatformSyncSource() != null && !existing.getPlatformSyncSource().isBlank()) {
                    throw new IllegalArgumentException("平台在线简历为单向同步副本，请前往对应平台修改后再同步");
                }

                prevSourcePath = hasReadableSourceFile(existing)
                        ? resolveSafePath(storageDir, existing.getRelativePath())
                        : null;
                prevImagePath = resolveResumeImagePath(existing).orElse(null);
                hadImageBefore = existing.getImageRelativePath() != null
                        && !existing.getImageRelativePath().isBlank();

                String newRelPath = existing.getId() + "/source." + extraction.fileExt();
                String newImageRelPath = pureImage ? existing.getId() + "/image." + extraction.fileExt() : null;
                targetSourcePath = resolveSafePath(storageDir, newRelPath);
                targetImagePath = pureImage ? resolveSafePath(storageDir, newImageRelPath) : null;
                Files.createDirectories(targetSourcePath.getParent());

                boolean clearingStaleForNonPdf = !pureImage && !isPdfUpload && hadImageBefore;
                if (clearingStaleForNonPdf) {
                    allWarnings.add("母版已升级为新版文档，为防投递错发已自动清除旧版配套图片简历；如需 Boss 图片简历，可在「图片与原件」按正文生成或重新上传");
                }

                // 落盘前先为将被覆盖的正式文件建立同目录备份，DB 事务失败时无损恢复
                Path sourceBackup = Files.isRegularFile(targetSourcePath)
                        ? Files.createTempFile(targetSourcePath.getParent(), "source-backup-", ".tmp")
                        : null;
                Path imageBackup = (targetImagePath != null && Files.isRegularFile(targetImagePath))
                        ? Files.createTempFile(targetImagePath.getParent(), "image-backup-", ".tmp")
                        : null;
                boolean sourceSwapped = false;
                boolean imageSwapped = false;
                try {
                    if (sourceBackup != null) {
                        Files.copy(targetSourcePath, sourceBackup,
                                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                    if (imageBackup != null) {
                        Files.copy(targetImagePath, imageBackup,
                                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                    if (targetImagePath != null) {
                        Files.copy(tempFile, targetImagePath, StandardCopyOption.REPLACE_EXISTING);
                        imageSwapped = true;
                    }
                    moveReplacing(tempFile, targetSourcePath);
                    sourceSwapped = true;

                    final List<String> snapshotWarnings = new ArrayList<>(allWarnings);
                    updated = ScoringWriteLock.executeInWriteTransaction(
                            transactionManager,
                            this::primeResumeWriteLock,
                            () -> {
                                UserResumeEntity current = requireResume(id);
                                if (ResumeModels.KIND_TAILORED.equalsIgnoreCase(current.getResumeKind())) {
                                    throw new IllegalArgumentException("岗位优化方案不支持替换原件");
                                }
                                if (current.getPlatformSyncSource() != null && !current.getPlatformSyncSource().isBlank()) {
                                    throw new IllegalArgumentException("平台在线简历为单向同步副本，请前往对应平台修改后再同步");
                                }

                                StoredParsePayload prevStored = parseStoredPayload(current.getParsedProfileJson());

                                // 保留用户此前打磨好的自定义打招呼简介与备注标签；仅为空时采用新版提取值
                                String keptSummary = current.getSummaryText() != null && !current.getSummaryText().isBlank()
                                        ? current.getSummaryText()
                                        : (draft.getSummaryText() != null ? draft.getSummaryText() : "");
                                draft.setSummaryText(keptSummary);

                                List<String> existingRoleTags = parseStringListJson(current.getRoleTagsJson());
                                boolean keepRoleTags = (prevStored != null && prevStored.isManuallyEditedRoleTags())
                                        || !existingRoleTags.isEmpty();
                                String nextRoleTagsJson = keepRoleTags
                                        ? current.getRoleTagsJson()
                                        : toJson(normalizeRoleTags(draft.getSuggestedTargetRoles() != null
                                                ? draft.getSuggestedTargetRoles()
                                                : Collections.emptyList()));

                                StoredParsePayload payload = StoredParsePayload.builder()
                                        .draft(draft)
                                        .sanitizeSummary(sanitizeReport.summary())
                                        .manuallyEditedTitle(prevStored != null && prevStored.isManuallyEditedTitle())
                                        .manuallyEditedRoleTags(prevStored != null && prevStored.isManuallyEditedRoleTags())
                                        .parserVersion(ResumeParserService.CURRENT_PARSER_VERSION)
                                        .warnings(new ArrayList<>(snapshotWarnings))
                                        .build();
                                String payloadJson = toJson(payload);

                                LocalDateTime now = nextUpdatedAt(current.getUpdatedAt());
                                current.setFileName(cleanFileName);
                                current.setFileExt(extraction.fileExt());
                                current.setFileSize(finalSize);
                                current.setPageCount(extraction.pageCount());
                                current.setFileSha256(sha256);
                                current.setRelativePath(newRelPath);
                                current.setImageRelativePath(newImageRelPath);
                                current.setRoleTagsJson(nextRoleTagsJson);
                                current.setExtractionStatus(extraction.extractionStatus());
                                current.setParseMode(finalParseMode);
                                current.setModelUsed(finalModelUsed);
                                current.setRawText(extraction.rawText());
                                current.setSanitizedText(sanitizeReport.sanitizedText());
                                current.setStructuredMarkdown(draft.getStructuredMarkdown());
                                current.setSummaryText(keptSummary);
                                current.setParsedProfileJson(payloadJson);
                                current.setMaskedCount(sanitizeReport.summary().getTotalMasked());
                                current.setUpdatedAt(now);

                                userResumeMapper.update(current, new UpdateWrapper<UserResumeEntity>()
                                        .eq("id", current.getId())
                                        .set(current.getModelUsed() == null, "model_used", null)
                                        .set(current.getPageCount() == null, "page_count", null)
                                        .set(newImageRelPath == null, "image_relative_path", null));
                                return current;
                            }
                    );
                } catch (RuntimeException | Error | IOException ex) {
                    if (sourceSwapped) {
                        try {
                            if (sourceBackup == null) {
                                Files.deleteIfExists(targetSourcePath);
                            } else {
                                moveReplacing(sourceBackup, targetSourcePath);
                                sourceBackup = null;
                            }
                        } catch (IOException restoreEx) {
                            ex.addSuppressed(restoreEx);
                            sourceBackup = null;
                        }
                    }
                    if (imageSwapped && targetImagePath != null) {
                        try {
                            if (imageBackup == null) {
                                Files.deleteIfExists(targetImagePath);
                            } else {
                                moveReplacing(imageBackup, targetImagePath);
                                imageBackup = null;
                            }
                        } catch (IOException restoreEx) {
                            ex.addSuppressed(restoreEx);
                            imageBackup = null;
                        }
                    }
                    throw ex;
                } finally {
                    deleteQuietlyIfNotEqual(sourceBackup, targetSourcePath, targetImagePath);
                    deleteQuietlyIfNotEqual(imageBackup, targetSourcePath, targetImagePath);
                }

                // 数据库已提交：清理旧扩展名原件；非 PDF 文档替换或纯图换格式时清理旧图片文件
                deleteQuietlyIfNotEqual(prevSourcePath, targetSourcePath, targetImagePath);
                if (pureImage) {
                    deletePreviousImage(prevImagePath, targetSourcePath, targetImagePath);
                } else if (clearingStaleForNonPdf) {
                    deletePreviousImage(prevImagePath, targetSourcePath, null);
                    staleImageCleared = true;
                }
            } finally {
                ScoringWriteLock.LOCK.unlock();
            }

            boolean imageRefreshed = pureImage;
            if (isPdfUpload && hadImageBefore) {
                try {
                    syncPdfToBossImage(id, null);
                    updated = requireResume(id);
                    imageRefreshed = true;
                    Path newRenderedImagePath = resolveResumeImagePath(updated).orElse(null);
                    deletePreviousImage(prevImagePath, targetSourcePath, newRenderedImagePath);
                } catch (Exception e) {
                    log.warn("母版原地升级后自动刷新 Boss 图片简历失败 (id={}): {}", id, e.getMessage());
                    deletePreviousImage(prevImagePath, targetSourcePath, null);
                    staleImageCleared = true;
                    String refreshWarn = "新版 PDF 已替换成功，自动刷新配套图片简历失败；为防错发已清除旧版图片简历，可在「图片与原件」手动点击从 PDF 渲染";
                    allWarnings.add(refreshWarn);
                    try {
                        updated = appendWarningToParsedPayload(id, refreshWarn);
                    } catch (Exception persistEx) {
                        log.warn("持久化母版替换图片刷新失败警告异常 (id={}): {}", id, persistEx.getMessage());
                    }
                }
            }

            markRelatedAiReportsStaleOnResumeChange(updated.getId());
            offerCareerCandidates(updated, draft);
            Long activeProfileResumeId = getCurrentProfileActiveResumeId();
            ResumeSummaryDto summaryDto = toSummaryDto(updated, activeProfileResumeId);
            log.info("已原地替换本地母版原件: id={}, ext={}, size={}, extraction={}, parseMode={}, imageRefreshed={}, staleImageCleared={}",
                    updated.getId(), updated.getFileExt(), updated.getFileSize(),
                    updated.getExtractionStatus(), updated.getParseMode(), imageRefreshed, staleImageCleared);

            UploadResumeResult uploadResult = new UploadResumeResult(
                    summaryDto,
                    null,
                    false,
                    updated.getExtractionStatus(),
                    updated.getParseMode(),
                    sanitizeReport.summary(),
                    draft,
                    sanitizeReport.sanitizedText(),
                    allWarnings,
                    aiFailed
            );
            return new ReplaceMasterFileResult(uploadResult, imageRefreshed, staleImageCleared);
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    private UserResumeEntity appendWarningToParsedPayload(Long id, String warning) {
        if (warning == null || warning.isBlank()) {
            return requireResume(id);
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeResumeWriteLock,
                () -> {
                    UserResumeEntity current = requireResume(id);
                    StoredParsePayload stored = parseStoredPayload(current.getParsedProfileJson());
                    if (stored == null) {
                        stored = StoredParsePayload.builder().build();
                    }
                    List<String> nextWarnings = new ArrayList<>();
                    if (stored.getWarnings() != null) {
                        nextWarnings.addAll(stored.getWarnings());
                    }
                    if (!nextWarnings.contains(warning)) {
                        nextWarnings.add(warning);
                    }
                    stored.setWarnings(nextWarnings);
                    current.setParsedProfileJson(toJson(stored));
                    current.setUpdatedAt(nextUpdatedAt(current.getUpdatedAt()));
                    userResumeMapper.updateById(current);
                    return current;
                }
        );
    }

    private static void deleteQuietlyIfNotEqual(Path candidate, Path keepA, Path keepB) {
        if (candidate == null || candidate.equals(keepA) || candidate.equals(keepB)) {
            return;
        }
        try {
            Files.deleteIfExists(candidate);
        } catch (IOException e) {
            log.warn("清理临时或旧版原件失败 ({}): {}", candidate.getFileName(), e.getMessage());
        }
    }

    public long countResumes() {
        Long cnt = userResumeMapper.selectCount(null);
        return cnt != null ? cnt : 0L;
    }

    public long countMasterResumes() {
        Long cnt = userResumeMapper.selectCount(
                new QueryWrapper<UserResumeEntity>()
                        .and(w -> w.isNull("resume_kind").or().eq("resume_kind", ResumeModels.KIND_MASTER))
        );
        return cnt != null ? cnt : 0L;
    }

    public long countTailoredResumes() {
        Long cnt = userResumeMapper.selectCount(
                new QueryWrapper<UserResumeEntity>().eq("resume_kind", ResumeModels.KIND_TAILORED)
        );
        return cnt != null ? cnt : 0L;
    }

    /**
     * 查找针对特定平台岗位已保存的「岗位定制版」简历（最新一条），供投递弹窗与解析底座自动推荐。
     */
    /**
     * 纯只读判断指定简历档案是否包含用户手工编辑正文标记（不触发旧定制稿升级写库副作用）。
     */
    public boolean isManuallyEditedText(UserResumeEntity entity) {
        if (entity == null) return false;
        StoredParsePayload stored = parseStoredPayload(entity.getParsedProfileJson());
        return stored != null && stored.isManuallyEditedText();
    }

    public UserResumeEntity findTailoredResumeForJob(String platform, Long jobId) {
        return findTailoredResumeForJob(platform, jobId, null);
    }

    public UserResumeEntity findTailoredResumeForJob(String platform, Long jobId, Long trackId) {
        UserResumeEntity row = findTailorWorkspaceForJob(platform, jobId, trackId);
        return row != null && row.isDeliverable() ? row : null;
    }

    public UserResumeEntity findTailorWorkspaceForJob(String platform, Long jobId, Long trackId) {
        if (jobId == null || jobId <= 0) {
            return null;
        }
        QueryWrapper<UserResumeEntity> qw = new QueryWrapper<UserResumeEntity>()
                .eq("resume_kind", ResumeModels.KIND_TAILORED)
                .eq("is_default_for_job",1)
                .eq("target_job_id", jobId);
        qw.apply(TAILOR_PLATFORM_SQL, normalizeTailorPlatform(platform,jobId));
        if (trackId == null) {
            qw.isNull("target_track_id");
        } else {
            qw.eq("target_track_id", trackId);
        }
        qw.orderByDesc("updated_at", "id").last("LIMIT 1");
        return userResumeMapper.selectOne(qw);
    }

    private static final String TAILOR_PLATFORM_SQL = "coalesce(nullif(lower(trim(target_platform)),''),'boss') = {0}";

    // 旧版无方向的数据只对默认方向可见。投递选稿继续严格匹配方向。
    static Long legacyTrack(Long track) {
        return track == null ? 1L : null;
    }

    static boolean defaultTrack(Long track) {
        return track == null || track == 1L;
    }

    UserResumeEntity advisorWorkspace(String platform, Long job, Long track) {
        var exact = findTailorWorkspaceForJob(platform,job,track);
        if (exact!=null || !defaultTrack(track) || wasTailorDismissed(platform,job,track)) return exact;
        return findTailorWorkspaceForJob(platform,job,legacyTrack(track));
    }

    record JobScope(Long jobId, Long trackId) {}
    Set<JobScope> tailorScopes(String platform) {
        return userResumeMapper.selectList(new QueryWrapper<UserResumeEntity>()
                .select("target_job_id","target_track_id").eq("resume_kind","TAILORED").apply(TAILOR_PLATFORM_SQL,ScoringModels.normalizePlatform(platform))
                .eq("is_default_for_job",1).isNotNull("target_job_id")).stream()
                .map(r -> new JobScope(r.getTargetJobId(),r.getTargetTrackId())).collect(java.util.stream.Collectors.toSet());
    }

    public boolean wasTailorDismissed(String platform, Long jobId, Long trackId) {
        var normalized = normalizeTailorPlatform(platform,jobId);
        return userResumeMapper.isTailorDismissed(normalized,jobId,trackId)
                || (defaultTrack(trackId) && userResumeMapper.isTailorDismissed(normalized,jobId,legacyTrack(trackId)));
    }

    public UserResumeEntity findOptimization(Long master, String mode, String platform, Long job, Long track, Long id) {
        return versions().find(master,mode,platform,job,track,id);
    }

    static String normalizeTailorPlatform(String platform, Long jobId) {
        if (platform == null || platform.isBlank()) return jobId==null ? "custom" : ScoringModels.PLATFORM_BOSS;
        return "custom".equalsIgnoreCase(platform.trim()) ? "custom" : ScoringModels.normalizePlatform(platform);
    }

    /**
     * 列出全部本地简历档案（先母版后定制版，优先活跃项，其次按更新时间倒序）。
     */
    public List<ResumeSummaryDto> listResumes() {
        List<UserResumeEntity> rows = userResumeMapper.selectList(
                new QueryWrapper<UserResumeEntity>().orderByDesc("is_active", "updated_at", "id")
        );
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }
        Long activeResumeId = getCurrentProfileActiveResumeId();
        List<ResumeSummaryDto> list = new ArrayList<>(rows.size());
        for (UserResumeEntity row : rows) {
            list.add(toSummaryDto(row, activeResumeId));
        }
        enrichTailoredJobStatus(list);
        return list;
    }

    /**
     * 批量删除多份简历记录与磁盘目录（供岗位定制库批量清理已停招/过期版本使用）。
     */
    public List<Long> deleteResumesBatch(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyList();
        }
        List<Long> deleted = new ArrayList<>();
        for (Long id : new LinkedHashSet<>(ids)) {
            if (id == null || id <= 0) continue;
            try {
                deleteResume(id);
                deleted.add(id);
            } catch (NoSuchElementException ignore) {
            }
        }
        return deleted;
    }

    /**
     * 为定制版简历实时注入绑定岗位的投递状态、面试跟进阶段与停招标记（支持多维分组管理与过期清理）。
     */
    private void enrichTailoredJobStatus(List<ResumeSummaryDto> summaries) {
        if (summaries == null || summaries.isEmpty()) {
            return;
        }
        boolean hasBoundJob = false;
        for (ResumeSummaryDto dto : summaries) {
            if (!ResumeModels.KIND_TAILORED.equalsIgnoreCase(dto.getResumeKind())) {
                continue;
            }
            if (dto.getTargetJobId() == null || dto.getTargetJobId() <= 0) {
                String mode = dto.getTailorMode();
                boolean general = "GENERAL".equals(mode), track = "TRACK".equals(mode);
                dto.setTargetJobStatusBucket(general || track ? mode : "CUSTOM");
                dto.setTargetJobStatusLabel(general ? "通用优化" : track ? "方向优化" : "外部 JD");
                dto.setTargetJobClosed(false);
            } else {
                hasBoundJob = true;
            }
        }
        if (!hasBoundJob) {
            return;
        }

        // 批量加载有效追踪记录（removed_at IS NULL）
        Map<String, JobApplicationTrackerEntity> trackerByKey = new java.util.HashMap<>();
        if (trackerMapper != null) {
            try {
                List<JobApplicationTrackerEntity> trackers = trackerMapper.selectList(
                        new QueryWrapper<JobApplicationTrackerEntity>()
                                .isNull("removed_at")
                                .isNotNull("source_row_id")
                );
                if (trackers != null) {
                    for (JobApplicationTrackerEntity t : trackers) {
                        if (t.getSourceRowId() == null) continue;
                        String p = t.getPlatform() != null && !t.getPlatform().isBlank()
                                ? t.getPlatform().trim().toLowerCase(Locale.ROOT)
                                : ScoringModels.PLATFORM_BOSS;
                        trackerByKey.putIfAbsent(p + ":" + t.getSourceRowId(), t);
                    }
                }
            } catch (Exception e) {
                log.debug("加载定制简历关联投递追踪状态失败: {}", e.getMessage());
            }
        }

        for (ResumeSummaryDto dto : summaries) {
            if (!ResumeModels.KIND_TAILORED.equalsIgnoreCase(dto.getResumeKind())
                    || dto.getTargetJobId() == null || dto.getTargetJobId() <= 0) {
                continue;
            }
            String normPlat = dto.getTargetPlatform() != null && !dto.getTargetPlatform().isBlank()
                    ? ScoringModels.normalizePlatform(dto.getTargetPlatform())
                    : ScoringModels.PLATFORM_BOSS;
            BossJobDataEntity job = loadBoundJobQuietly(normPlat, dto.getTargetJobId());
            if (job != null) {
                if (job.getSalary() != null && !job.getSalary().isBlank()) {
                    dto.setTargetJobSalary(job.getSalary().trim());
                }
                if (job.getJobUrl() != null && !job.getJobUrl().isBlank()) {
                    dto.setTargetJobUrl(job.getJobUrl().trim());
                }
            }

            JobApplicationTrackerEntity tracker = trackerByKey.get(normPlat + ":" + dto.getTargetJobId());
            if (tracker != null && tracker.getStage() != null && !tracker.getStage().isBlank()) {
                String st = tracker.getStage().trim().toUpperCase(Locale.ROOT);
                switch (st) {
                    case ApplicationTrackerService.STAGE_OFFER -> {
                        dto.setTargetJobStatusBucket("INTERVIEW");
                        dto.setTargetJobStatusLabel("Offer");
                        dto.setTargetJobClosed(false);
                        continue;
                    }
                    case ApplicationTrackerService.STAGE_INTERVIEWING -> {
                        dto.setTargetJobStatusBucket("INTERVIEW");
                        dto.setTargetJobStatusLabel(
                                tracker.getInterviewRound() != null && !tracker.getInterviewRound().isBlank()
                                        ? "面试中·" + tracker.getInterviewRound().trim()
                                        : "面试中"
                        );
                        dto.setTargetJobClosed(false);
                        continue;
                    }
                    case ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED -> {
                        dto.setTargetJobStatusBucket("INTERVIEW");
                        dto.setTargetJobStatusLabel("已约面");
                        dto.setTargetJobClosed(false);
                        continue;
                    }
                    case ApplicationTrackerService.STAGE_REJECTED -> {
                        dto.setTargetJobStatusBucket("CLOSED");
                        dto.setTargetJobStatusLabel("已淘汰");
                        dto.setTargetJobClosed(true);
                        continue;
                    }
                    case ApplicationTrackerService.STAGE_WITHDRAWN -> {
                        dto.setTargetJobStatusBucket("CLOSED");
                        dto.setTargetJobStatusLabel("已放弃");
                        dto.setTargetJobClosed(true);
                        continue;
                    }
                    case ApplicationTrackerService.STAGE_REPLIED -> {
                        dto.setTargetJobStatusBucket("DELIVERED");
                        dto.setTargetJobStatusLabel("沟通中");
                        dto.setTargetJobClosed(false);
                        continue;
                    }
                    case ApplicationTrackerService.STAGE_APPLIED -> {
                        dto.setTargetJobStatusBucket("DELIVERED");
                        dto.setTargetJobStatusLabel("已投递");
                        dto.setTargetJobClosed(false);
                        continue;
                    }
                    default -> {}
                }
            }

            if (job == null) {
                dto.setTargetJobStatusBucket("CLOSED");
                dto.setTargetJobStatusLabel("岗位已移除");
                dto.setTargetJobClosed(true);
                continue;
            }
            boolean closed = "CLOSED_CONFIRMED".equalsIgnoreCase(job.getObservationStatus())
                    || Integer.valueOf(1).equals(job.getUserArchived())
                    || Integer.valueOf(1).equals(job.getUserIgnored());
            if (closed) {
                dto.setTargetJobStatusBucket("CLOSED");
                dto.setTargetJobStatusLabel("岗已停招/归档");
                dto.setTargetJobClosed(true);
                continue;
            }
            String ds = job.getDeliveryStatus() != null ? job.getDeliveryStatus().trim() : "";
            if ("已投递".equals(ds) || "沟通中".equals(ds) || "已沟通".equals(ds)) {
                dto.setTargetJobStatusBucket("DELIVERED");
                dto.setTargetJobStatusLabel(ds);
                dto.setTargetJobClosed(false);
            } else {
                dto.setTargetJobStatusBucket("PENDING");
                dto.setTargetJobStatusLabel("待投递");
                dto.setTargetJobClosed(false);
            }
        }
    }

    private BossJobDataEntity loadBoundJobQuietly(String normPlatform, Long jobId) {
        try {
            if (adapterRegistry != null && adapterRegistry.find(normPlatform).isPresent()) {
                return adapterRegistry.getScoringViewById(normPlatform, jobId);
            }
            if (ScoringModels.PLATFORM_BOSS.equals(normPlatform) && bossService != null) {
                return bossService.getBossJobById(jobId);
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    /**
     * 在线新建空白 / 自定义 Markdown 简历母版（无需先准备 PDF/Word 文件）。
     */
    public ResumeDetailResult createBlankResume(CreateBlankResumeRequest req) throws IOException {
        String rawTitle = req != null ? req.getTitle() : null;
        String cleanTitle = resolveTitle(rawTitle, "新建简历模板");
        String defaultMd = """
                # %s

                ## 个人概要
                在这里写下你的核心优势、从业经验与量化成果（200~300字）。

                ## 核心技能
                - 核心技能 1、核心技能 2、核心技能 3

                ## 工作经历
                ### 公司名称 · 职位（2023.01 - 至今）
                - 负责的核心业务与职责
                - 取得的可量化成果（如业绩增长 / 效率提升）

                ## 项目经历
                ### 代表项目名称（担任角色 · 2023.06 - 2024.12）
                - 项目背景、核心职责与落地结果

                ## 教育背景
                - 本科 / 专业（毕业年份）
                """.formatted(cleanTitle);

        boolean usingDefaultTemplate = req == null
                || req.getStructuredMarkdown() == null
                || req.getStructuredMarkdown().isBlank();
        String inputMd = !usingDefaultTemplate
                ? req.getStructuredMarkdown().trim()
                : defaultMd;
        ResumeSanitizer.SanitizeReport sanitizeReport = ResumeSanitizer.sanitizeResumeWithReport(inputMd);
        String sanitizedMd = requireMarkdownWithinLimit(sanitizeReport.sanitizedText(), "新建简历");

        ParsedResumeDraftDto draft;
        if (req != null && req.getDraft() != null) {
            draft = normalizeUserDraft(req.getDraft(), sanitizedMd);
        } else if (usingDefaultTemplate) {
            // 默认空白模板仅提供写作骨架，不将占位示例解析进结构化项目块与技能标签，避免污染后续岗位定制
            draft = ParsedResumeDraftDto.builder()
                    .structuredMarkdown(sanitizedMd)
                    .summaryText("")
                    .build();
        } else {
            ResumeParserService.ParseResult localParse = parserService.parse(sanitizedMd, false);
            draft = localParse.draft();
            draft.setStructuredMarkdown(sanitizedMd);
        }
        String summaryText = req != null && req.getSummaryText() != null && !req.getSummaryText().isBlank()
                ? truncateLen(ResumeSanitizer.sanitizeForExternalAi(req.getSummaryText().trim()), 500)
                : truncateLen(draft.getSummaryText() != null ? draft.getSummaryText() : "", 500);
        draft.setSummaryText(summaryText);

        List<String> roleTags = normalizeRoleTags(
                req != null && req.getRoleTags() != null ? req.getRoleTags() : draft.getSuggestedTargetRoles()
        );
        StoredParsePayload payload = StoredParsePayload.builder()
                .draft(draft)
                .sanitizeSummary(sanitizeReport.summary())
                .warnings(new ArrayList<>())
                .build();
        String payloadJson = toJson(payload);
        byte[] mdBytes = sanitizedMd.getBytes(StandardCharsets.UTF_8);
        String sha256 = computeSha256Bytes(mdBytes);
        String fileName = cleanTitle.replaceAll("[\\\\/:*?\"<>|]", "_") + ".md";

        Path storageDir = resolveStorageDir();
        Files.createDirectories(storageDir);
        UserResumeEntity saved = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeResumeWriteLock,
                () -> {
                    LocalDateTime now = currentTime();
                    UserResumeEntity entity = new UserResumeEntity();
                    entity.setTitle(cleanTitle);
                    entity.setFileName(fileName);
                    entity.setFileExt(ResumeModels.EXT_MD);
                    entity.setFileSize((long) mdBytes.length);
                    entity.setPageCount(1);
                    entity.setFileSha256(sha256);
                    entity.setRelativePath("pending");
                    entity.setRoleTagsJson(toJson(roleTags));
                    entity.setResumeKind(ResumeModels.KIND_MASTER);
                    entity.setExtractionStatus(ResumeModels.EXTRACT_MANUAL);
                    entity.setParseMode(ResumeModels.PARSE_LOCAL_RULE);
                    entity.setRawText(sanitizedMd);
                    entity.setSanitizedText(sanitizedMd);
                    entity.setStructuredMarkdown(sanitizedMd);
                    entity.setSummaryText(summaryText);
                    entity.setParsedProfileJson(payloadJson);
                    entity.setMaskedCount(sanitizeReport.summary().getTotalMasked());
                    entity.setIsActive(0);
                    entity.setCreatedAt(now);
                    entity.setUpdatedAt(now);
                    userResumeMapper.insert(entity);

                    String relPath = entity.getId() + "/source.md";
                    Path target = resolveSafePath(storageDir, relPath);
                    try {
                        Files.createDirectories(target.getParent());
                        Files.write(target, mdBytes);
                    } catch (IOException e) {
                        throw new IllegalStateException("写入新建简历文件失败：" + e.getMessage(), e);
                    }
                    UserResumeEntity patch = new UserResumeEntity();
                    patch.setId(entity.getId());
                    patch.setRelativePath(relPath);
                    userResumeMapper.updateById(patch);
                    entity.setRelativePath(relPath);
                    return entity;
                }
        );
        log.info("已在线新建简历模板: id={}, title={}", saved.getId(), saved.getTitle());
        return buildDetailResult(saved, getCurrentProfileActiveResumeId());
    }

    /**
     * 查询当前已接入「在线简历只读同步」的招聘平台列表（80/20 多平台能力探测）。
     */
    public List<String> listResumeSyncSupportedPlatforms() {
        List<String> supported = new ArrayList<>();
        if (platformResumeProviders == null || platformResumeProviders.isEmpty()) return supported;
        for (String p : com.zeqi.application.scoring.dto.JobTrackModels.ALL_PLATFORMS) {
            if (findPlatformResumeProvider(p) != null) {
                supported.add(p);
            }
        }
        return supported;
    }

    private PlatformResumeProvider findPlatformResumeProvider(String normPlatform) {
        if (platformResumeProviders == null) return null;
        for (PlatformResumeProvider provider : platformResumeProviders) {
            if (provider != null && provider.supportsResumeSync(normPlatform)) {
                return provider;
            }
        }
        return null;
    }

    /**
     * 只读同步招聘平台在线简历 -> 本地脱敏 ->（若启用 AI 先落库本机脱敏版，再执行 AI 结构化整理回写）-> 幂等落库为本地母版简历。
     */
    public PlatformResumeSyncResult syncPlatformOnlineResume(String rawPlatform, boolean useAi) throws IOException {
        return syncPlatformOnlineResume(rawPlatform, useAi, null);
    }

    public PlatformResumeSyncResult syncPlatformOnlineResume(
            String rawPlatform,
            boolean useAi,
            Consumer<ResumeSyncProgress> progressListener
    ) throws IOException {
        return syncPlatformOnlineResume(rawPlatform, useAi, progressListener, null);
    }

    public PlatformResumeSyncResult syncPlatformOnlineResume(
            String rawPlatform, boolean useAi, Consumer<ResumeSyncProgress> progressListener, String reviewToken
    ) throws IOException {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        boolean gxrc = ScoringModels.PLATFORM_GXRC.equals(platform);
        var session = PlatformSyncSession.capture(platform);
        boolean wantsAi = useAi && isAiConfigured();
        String platName = platformLabel(platform);
        PlatformResumeProvider provider = findPlatformResumeProvider(platform);
        if (provider == null) {
            return new PlatformResumeSyncResult(
                    false, platform, com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_UNSUPPORTED,
                    "该平台暂未接入在线简历自动同步，请直接上传本地 PDF / Word 简历",
                    null, null, null, null, null, List.of(), false, List.of(), 0
            );
        }

        emitSyncProgress(progressListener, new ResumeSyncProgress(
                OnboardingTaskService.STAGE_FETCHING,
                wantsAi
                        ? "正在读取 " + platName + " 在线简历（随后将本地脱敏并调用 AI 整理，约 20–60 秒）…"
                        : "正在读取 " + platName + " 在线简历（将仅在本机脱敏整理）…",
                null, null, null, null, wantsAi, false
        ));

        com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult fetched;
        PendingReview confirmed = null;
        if (reviewToken != null) {
            confirmed = currentReview();
            if (confirmed == null || !confirmed.sanitized().platform().equals(platform)) {
                throw new IllegalArgumentException("核对内容已过期或发生变化，请重新同步");
            }
            if (!confirmed.token().equals(reviewToken)) return confirmed.preview();
            if (!pendingReview.compareAndSet(confirmed, null)) throw new IllegalStateException("本次更新已处理，请刷新");
            fetched = confirmed.sanitized();
        } else {
            PendingReview prev = pendingReview.get();
            if (prev != null && platform.equals(prev.sanitized().platform())) {
                pendingReview.compareAndSet(prev, null);
            }
            fetched = provider.fetchOnlineResume(platform);
        }
        if (fetched != null && !platform.equals(fetched.platform())) {
            throw new IllegalStateException("同步来源与所选平台不符，已停止更新简历");
        }
        if (fetched == null) {
            return new PlatformResumeSyncResult(
                    false, platform, com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_ERROR,
                    "未能读取到平台在线简历，请稍后重试",
                    null, null, null, null, null, List.of(), false, List.of(), 0
            );
        }
        if (!com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_SUCCESS.equals(fetched.status())
                || fetched.rawText() == null || fetched.rawText().isBlank()) {
            return new PlatformResumeSyncResult(
                    false, platform, fetched.status(),
                    fetched.message() != null ? fetched.message() : "未读取到可用的平台在线简历内容",
                    null, null, null, null, null, List.of(), false,
                    fetched.detectedAttachments() != null ? fetched.detectedAttachments() : List.of(), 0
            );
        }

        // 允许把过期、换号等明确的失败原因显示给用户，任何有效正文都必须先验证会话。
        session.check();
        String syncFileName = platform + "-online-resume.md";
        String cleanTitle = resolveTitle(fetched.title(), platName + "在线简历");
        ResumeSanitizer.SanitizeReport sanitizeReport = ResumeSanitizer.sanitizeResumeWithReport(fetched.rawText().trim());
        String sanitizedMd = truncateLen(sanitizeReport.sanitizedText(), ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN);
        byte[] mdBytes = sanitizedMd.getBytes(StandardCharsets.UTF_8);
        String sha256 = computeSha256Bytes(mdBytes);
        List<String> attachments = fetched.detectedAttachments() != null ? fetched.detectedAttachments() : List.of();

        UserResumeEntity existingSynced = findPlatformSyncResume(platform);
        if (confirmed != null && !confirmed.baseline().matches(existingSynced)) {
            throw new IllegalStateException("本地母版已变化，请重新核对");
        }
        String identity = fetched.sourceIdentity();
        boolean forceOverwrite = confirmed != null;
        boolean hasManualEdit = hasManualTextOrProfileEdit(existingSynced);
        boolean manualEditAtRisk = existingSynced != null && hasManualEdit
                && (!sha256.equals(existingSynced.getFileSha256()) || hasIdentityConflict(existingSynced, identity));
        boolean gxrcMajorChange = gxrc && existingSynced != null && !sha256.equals(existingSynced.getFileSha256())
                && needsResumeReview(existingSynced, identity, sanitizedMd);
        boolean commercialMajorShrink = !gxrc && existingSynced != null
                && needsCommercialShrinkOrIdentityReview(existingSynced, identity, sanitizedMd);
        if (existingSynced != null && !forceOverwrite && (manualEditAtRisk || gxrcMajorChange || commercialMajorShrink)) {
            String token = java.util.UUID.randomUUID().toString();
            String previousText = manualEditAtRisk
                    ? firstNonBlank(existingSynced.getStructuredMarkdown(), existingSynced.getSanitizedText())
                    : firstNonBlank(existingSynced.getSanitizedText(), existingSynced.getStructuredMarkdown());
            String reviewMessage = manualEditAtRisk
                    ? "本地在线简历包含手工编辑内容，原有母版已保留；请核对官网正文差异后再决定是否覆盖"
                    : (commercialMajorShrink
                            ? "本次同步到的官网简历正文较本地已有版本明显变短或切换了简历，原有完整母版已保留；请核对后再决定是否覆盖"
                            : "默认简历或正文有较大变化，请核对后再更新。原有母版已保留");
            var preview = new PlatformResumeSyncResult(false, platform, "REVIEW_REQUIRED",
                    reviewMessage,
                    null, null, sanitizedMd, null, sanitizeReport.summary(), List.of(), false, attachments, 0,
                    token, previousText);
            // 只暂存最后一次脱敏快照。确认复用所见内容，不再访问招聘网站。
            var clean = new com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult(
                    platform, fetched.status(), fetched.message(), cleanTitle, sanitizedMd,
                    fetched.sourceType(), List.copyOf(attachments), identity);
            pendingReview.set(new PendingReview(token, session, PlatformResumeBaseline.capture(existingSynced),
                    clean, preview, clock.millis() + 5 * 60_000L));
            return preview;
        }
        if (canReusePlatformResume(existingSynced, sha256, wantsAi, identity, forceOverwrite)) {
            ResumeDetailResult detail = buildDetailResult(existingSynced, getCurrentProfileActiveResumeId());
            String reuseMsg = hasManualEdit
                    ? "在线简历无变化，已保留本机手工编辑内容"
                    : "在线简历无变化，已复用现有简历";
            return new PlatformResumeSyncResult(
                    true, platform, com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_SUCCESS,
                    reuseMsg,
                    detail.resume(), detail.draft(), detail.sanitizedText(), detail.summaryText(),
                    detail.sanitizeSummary(), detail.warnings(), true,
                    attachments, 0
            );
        }

        Path storageDir = resolveStorageDir();
        Files.createDirectories(storageDir);
        PlatformResumeBaseline initialBaseline = existingSynced != null
                ? PlatformResumeBaseline.capture(existingSynced) : null;

        if (wantsAi) {
            boolean existedBefore = existingSynced != null;
            boolean needLocalBaseline = existingSynced == null
                    || !canReusePlatformResume(existingSynced, sha256, false, identity, forceOverwrite);
            UserResumeEntity baselineEntity = existingSynced;
            boolean localSaved = false;
            int staleAiMarked = 0;

            if (needLocalBaseline) {
                ResumeParserService.ParseResult localParse = parserService.parse(sanitizedMd, false);
                PlatformResumeWrite localWrite = persistPlatformOnlineResume(
                        platform, syncFileName, cleanTitle, sanitizedMd, mdBytes, sha256,
                        sanitizeReport, localParse, storageDir, false, initialBaseline, session, identity, forceOverwrite
                );
                if (localWrite.baselineChanged()) {
                    return describeChangedPlatformResume(platform, localWrite.resume(), attachments, staleAiMarked, "在线简历同步");
                }
                baselineEntity = localWrite.resume();
                localSaved = !localWrite.reused();
                existedBefore = localWrite.existed();
                if (localWrite.existed() && !localWrite.reused()) {
                    staleAiMarked = markRelatedAiReportsStaleOnResumeChange(baselineEntity.getId());
                }
            }

            PlatformResumeBaseline baseline = PlatformResumeBaseline.capture(baselineEntity);
            emitSyncProgress(progressListener, new ResumeSyncProgress(
                    OnboardingTaskService.STAGE_SAVED_LOCAL,
                    "已保存 " + platName + " 脱敏简历（本机版），准备启动 AI 结构化整理…",
                    baselineEntity.getId(), baselineEntity.getTitle(),
                    baselineEntity.getParseMode(), baselineEntity.getModelUsed(), true, false
            ));
            emitSyncProgress(progressListener, new ResumeSyncProgress(
                    OnboardingTaskService.STAGE_AI_PARSING,
                    "已保存脱敏简历，AI 正在零编造整理结构与亮点摘要（约 20–60 秒）…",
                    baselineEntity.getId(), baselineEntity.getTitle(),
                    baselineEntity.getParseMode(), baselineEntity.getModelUsed(), true, false
            ));

            ResumeParserService.ParseResult aiParse = null;
            String aiErrorReason = null;
            try {
                aiParse = parserService.parse(sanitizedMd, true);
            } catch (Exception aiEx) {
                log.warn("平台 {} 在线简历 AI 整理异常，保留已落库的本机脱敏版: {}", platform, aiEx.getMessage());
                aiErrorReason = aiEx.getMessage();
            }

            if (aiParse != null && ResumeModels.PARSE_AI_STRUCTURED.equalsIgnoreCase(aiParse.parseMode())) {
                PlatformResumeWrite aiWrite = persistPlatformOnlineResume(
                        platform, syncFileName, cleanTitle, sanitizedMd, mdBytes, sha256,
                        sanitizeReport, aiParse, storageDir, true, baseline, session, identity, forceOverwrite
                );
                if (aiWrite.baselineChanged()) {
                    return describeChangedPlatformResume(platform, aiWrite.resume(), attachments, staleAiMarked);
                }
                UserResumeEntity saved = aiWrite.resume();
                if (staleAiMarked == 0 && existedBefore && !aiWrite.reused()) {
                    staleAiMarked = markRelatedAiReportsStaleOnResumeChange(saved.getId());
                }
                ResumeDetailResult detail = buildDetailResult(saved, getCurrentProfileActiveResumeId());
                String msg = (existedBefore ? "已更新平台在线简历" : "已同步并导入平台在线简历") + "（AI 已结构化提取）";
                if (staleAiMarked > 0) {
                    msg += "，并已标记 " + staleAiMarked + " 份旧 AI 研判报告待刷新";
                }
                if (!aiWrite.reused()) offerCareerCandidates(saved, detail.draft());
                log.info("平台 {} 在线简历两阶段同步完成: resumeId={}, parseMode={}, staleAiMarked={}",
                        platform, saved.getId(), saved.getParseMode(), staleAiMarked);
                return new PlatformResumeSyncResult(
                        true, platform, com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_SUCCESS,
                        msg, detail.resume(), detail.draft(), detail.sanitizedText(), detail.summaryText(),
                        detail.sanitizeSummary(), detail.warnings(), false, attachments, staleAiMarked
                );
            }

            // AI 暂不可用或降级：保留阶段一已安全落库的脱敏本机版
            UserResumeEntity current = userResumeMapper.selectById(baseline.id());
            if (!baseline.matches(current)) {
                return describeChangedPlatformResume(platform, current, attachments, staleAiMarked);
            }
            ResumeDetailResult fallbackDetail = buildDetailResult(current, getCurrentProfileActiveResumeId());
            List<String> mergedWarnings = new ArrayList<>(fallbackDetail.warnings());
            if (aiParse != null && aiParse.warnings() != null) {
                for (String w : aiParse.warnings()) {
                    if (w != null && !w.isBlank() && !mergedWarnings.contains(w)) mergedWarnings.add(w);
                }
            } else if (aiErrorReason != null && !aiErrorReason.isBlank()) {
                mergedWarnings.add("AI 整理暂不可用，已保留本机脱敏整理版");
            }
            String fallbackMsg = (existedBefore && needLocalBaseline ? "已更新平台在线简历" : "已保存平台在线简历")
                    + "（AI 暂不可用，已保留本机脱敏整理版）";
            if (staleAiMarked > 0) {
                fallbackMsg += "，并已标记 " + staleAiMarked + " 份旧 AI 研判报告待刷新";
            }
            if (localSaved) offerCareerCandidates(current, fallbackDetail.draft());
            log.info("平台 {} 在线简历 AI 整理降级，已保留本机版: resumeId={}, staleAiMarked={}",
                    platform, baselineEntity.getId(), staleAiMarked);
            return new PlatformResumeSyncResult(
                    true, platform, com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_SUCCESS,
                    fallbackMsg, fallbackDetail.resume(), fallbackDetail.draft(),
                    fallbackDetail.sanitizedText(), fallbackDetail.summaryText(),
                    fallbackDetail.sanitizeSummary(), mergedWarnings, false, attachments, staleAiMarked
            );
        }

        ResumeParserService.ParseResult parseResult = parserService.parse(sanitizedMd, useAi);
        boolean parsedWithAi = ResumeModels.PARSE_AI_STRUCTURED.equalsIgnoreCase(parseResult.parseMode());
        PlatformResumeWrite write = persistPlatformOnlineResume(
                platform, syncFileName, cleanTitle, sanitizedMd, mdBytes, sha256,
                sanitizeReport, parseResult, storageDir, parsedWithAi, initialBaseline, session, identity, forceOverwrite
        );
        if (write.baselineChanged()) {
            return describeChangedPlatformResume(platform, write.resume(), attachments, 0, "在线简历同步");
        }
        UserResumeEntity saved = write.resume();
        emitSyncProgress(progressListener, new ResumeSyncProgress(
                OnboardingTaskService.STAGE_SAVED_LOCAL,
                "已保存 " + platName + " 脱敏简历（本机整理版）",
                saved.getId(), saved.getTitle(), saved.getParseMode(), saved.getModelUsed(), false, write.reused()
        ));
        int staleAiMarked = write.existed() && !write.reused() ? markRelatedAiReportsStaleOnResumeChange(saved.getId()) : 0;

        ResumeDetailResult detail = buildDetailResult(saved, getCurrentProfileActiveResumeId());
        String msg = (write.reused() ? "在线简历无变化，已复用现有简历"
                : write.existed() ? "已更新平台在线简历" : "已同步并导入平台在线简历")
                + (ResumeModels.PARSE_AI_STRUCTURED.equalsIgnoreCase(saved.getParseMode()) ? "（AI 已结构化提取）" : "（已完成本地脱敏提取）");
        if (staleAiMarked > 0) {
            msg += "，并已标记 " + staleAiMarked + " 份旧 AI 研判报告待刷新";
        }
        if (!write.reused()) offerCareerCandidates(saved, detail.draft());
        log.info("平台 {} 在线简历同步完成: resumeId={}, parseMode={}, staleAiMarked={}",
                platform, saved.getId(), saved.getParseMode(), staleAiMarked);
        return new PlatformResumeSyncResult(
                true, platform, com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_SUCCESS,
                msg, detail.resume(), detail.draft(), detail.sanitizedText(), detail.summaryText(),
                detail.sanitizeSummary(), detail.warnings(), write.reused(),
                attachments, staleAiMarked
        );
    }

    private PlatformResumeSyncResult describeChangedPlatformResume(
            String platform, UserResumeEntity current, List<String> attachments, int staleAiMarked
    ) {
        return describeChangedPlatformResume(platform, current, attachments, staleAiMarked, "AI 整理");
    }

    private PlatformResumeSyncResult describeChangedPlatformResume(
            String platform, UserResumeEntity current, List<String> attachments, int staleAiMarked, String stageLabel
    ) {
        String phase = (stageLabel != null && !stageLabel.isBlank()) ? stageLabel : "AI 整理";
        if (current == null) {
            return new PlatformResumeSyncResult(
                    false, platform, com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_ERROR,
                    "你在 " + phase + "期间删除了这份简历，已取消回写。",
                    null, null, null, null, null, List.of(), false, attachments, staleAiMarked
            );
        }
        ResumeDetailResult detail = buildDetailResult(current, getCurrentProfileActiveResumeId());
        return new PlatformResumeSyncResult(
                true, platform, com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_SUCCESS,
                phase + "期间，这份简历有更新。已保留最新版本。",
                detail.resume(), detail.draft(), detail.sanitizedText(), detail.summaryText(),
                detail.sanitizeSummary(), detail.warnings(), false, attachments, staleAiMarked
        );
    }

    private record PlatformResumeBaseline(
            Long id, LocalDateTime updatedAt, String sha256, String title, String structuredMarkdown, String parseMode
    ) {
        static PlatformResumeBaseline capture(UserResumeEntity resume) {
            return new PlatformResumeBaseline(resume.getId(), resume.getUpdatedAt(), resume.getFileSha256(),
                    resume.getTitle(), resume.getStructuredMarkdown(), resume.getParseMode());
        }

        boolean matches(UserResumeEntity resume) {
            return resume != null && Objects.equals(id, resume.getId())
                    && Objects.equals(updatedAt, resume.getUpdatedAt())
                    && Objects.equals(sha256, resume.getFileSha256())
                    && Objects.equals(title, resume.getTitle())
                    && Objects.equals(structuredMarkdown, resume.getStructuredMarkdown())
                    && Objects.equals(parseMode, resume.getParseMode());
        }
    }

    private record PlatformResumeWrite(UserResumeEntity resume, boolean existed, boolean reused, boolean baselineChanged) {}

    private PlatformResumeWrite persistPlatformOnlineResume(
            String platform,
            String syncFileName,
            String cleanTitle,
            String sanitizedMd,
            byte[] mdBytes,
            String sha256,
            ResumeSanitizer.SanitizeReport sanitizeReport,
            ResumeParserService.ParseResult parseResult,
            Path storageDir,
            boolean parsedWithAi,
            PlatformResumeBaseline baseline,
            PlatformSyncSession session,
            String identity,
            boolean forceOverwrite
    ) {
        ParsedResumeDraftDto draft = parseResult.draft();
        if (draft.getStructuredMarkdown() == null || draft.getStructuredMarkdown().isBlank()) {
            draft.setStructuredMarkdown(sanitizedMd);
        }
        String finalMd = truncateLen(draft.getStructuredMarkdown(), ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN);
        String summaryText = truncateLen(draft.getSummaryText() != null ? draft.getSummaryText() : "", 500);
        List<String> roleTags = normalizeRoleTags(draft.getSuggestedTargetRoles());
        List<String> warnings = new ArrayList<>(parseResult.warnings());

        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeResumeWriteLock,
                () -> {
                    session.check();
                    UserResumeEntity current = baseline == null
                            ? findPlatformSyncResume(platform)
                            : userResumeMapper.selectById(baseline.id());
                    if (current != null && !platform.equals(current.getPlatformSyncSource())) {
                        throw new IllegalStateException("简历来源已变化，已停止本次更新");
                    }
                    if (ScoringModels.PLATFORM_GXRC.equals(platform) && baseline == null && current != null) {
                        return new PlatformResumeWrite(current, true, false, true);
                    }
                    if (baseline != null && !baseline.matches(current)) {
                        return new PlatformResumeWrite(current, current != null, false, true);
                    }
                    if (canReusePlatformResume(current, sha256, parsedWithAi, identity, forceOverwrite)) {
                        return new PlatformResumeWrite(current, true, true, false);
                    }
                    StoredParsePayload prevStored = current != null ? parseStoredPayload(current.getParsedProfileJson()) : null;
                    boolean sameHashReParse = current != null && !forceOverwrite && sha256.equals(current.getFileSha256());
                    boolean keepTitle = current != null && !forceOverwrite
                            && ((prevStored != null && prevStored.isManuallyEditedTitle())
                            || (sameHashReParse && current.getTitle() != null && !current.getTitle().isBlank()
                            && !current.getTitle().equals(cleanTitle)));
                    boolean keepRoleTags = current != null && !forceOverwrite
                            && ((prevStored != null && prevStored.isManuallyEditedRoleTags())
                            || (sameHashReParse && current.getRoleTagsJson() != null
                            && !current.getRoleTagsJson().isBlank() && !"[]".equals(current.getRoleTagsJson().trim())));

                    String effectiveTitle = keepTitle ? current.getTitle() : cleanTitle;
                    String effectiveRoleTagsJson = keepRoleTags ? current.getRoleTagsJson() : toJson(roleTags);
                    StoredParsePayload payload = StoredParsePayload.builder()
                            .draft(draft)
                            .sanitizeSummary(sanitizeReport.summary())
                            .parserVersion(ResumeParserService.CURRENT_PARSER_VERSION)
                            .manuallyEditedTitle(keepTitle && ((prevStored != null && prevStored.isManuallyEditedTitle()) || sameHashReParse))
                            .manuallyEditedRoleTags(keepRoleTags && ((prevStored != null && prevStored.isManuallyEditedRoleTags()) || sameHashReParse))
                            .warnings(warnings)
                            .build();
                    String payloadJson = toJson(payload);

                    LocalDateTime now = current != null ? nextUpdatedAt(current.getUpdatedAt()) : currentTime();
                    UserResumeEntity entity = new UserResumeEntity();
                    entity.setTitle(effectiveTitle);
                    entity.setPlatformResumeIdentity(identity);
                    entity.setFileSize((long) mdBytes.length);
                    entity.setFileSha256(sha256);
                    entity.setExtractionStatus(ResumeModels.EXTRACT_OK);
                    entity.setParseMode(parseResult.parseMode());
                    entity.setModelUsed(parseResult.modelUsed());
                    entity.setRawText(sanitizedMd);
                    entity.setSanitizedText(sanitizedMd);
                    entity.setStructuredMarkdown(finalMd);
                    entity.setSummaryText(summaryText);
                    entity.setParsedProfileJson(payloadJson);
                    entity.setMaskedCount(sanitizeReport.summary().getTotalMasked());
                    entity.setRoleTagsJson(effectiveRoleTagsJson);
                    entity.setUpdatedAt(now);
                    if (current != null) {
                        entity.setId(current.getId());
                        userResumeMapper.update(entity, new UpdateWrapper<UserResumeEntity>().eq("id", current.getId())
                                .set(entity.getModelUsed() == null, "model_used", null));
                    } else {
                        entity.setFileName(syncFileName);
                        entity.setFileExt(ResumeModels.EXT_MD);
                        entity.setPageCount(1);
                        entity.setRelativePath("pending");
                        entity.setResumeKind(ResumeModels.KIND_MASTER);
                        entity.setTargetPlatform(platform);
                        entity.setPlatformSyncSource(platform);
                        entity.setIsActive(resolveGlobalDefaultMasterResumeId(false) == null ? 1 : 0);
                        entity.setCreatedAt(now);
                        userResumeMapper.insert(entity);
                    }

                    String relPath = entity.getId() + "/source.md";
                    Path target = resolveSafePath(storageDir, relPath);
                    try {
                        Files.createDirectories(target.getParent());
                        Files.write(target, mdBytes);
                    } catch (IOException e) {
                        throw new IllegalStateException("写入平台在线简历文件失败：" + e.getMessage(), e);
                    }
                    UserResumeEntity patch = new UserResumeEntity();
                    patch.setId(entity.getId());
                    patch.setRelativePath(relPath);
                    userResumeMapper.updateById(patch);
                    return new PlatformResumeWrite(userResumeMapper.selectById(entity.getId()), current != null, false, false);
                }
        );
    }

    private static void emitSyncProgress(Consumer<ResumeSyncProgress> listener, ResumeSyncProgress progress) {
        if (listener == null || progress == null) return;
        try {
            listener.accept(progress);
        } catch (Exception ignored) {
        }
    }

    private int markRelatedAiReportsStaleOnResumeChange(Long resumeId) {
        if (resumeId == null || preScreenScoringService == null) return 0;
        int totalMarked = 0;
        try {
            Long globalDefaultId = resolveGlobalDefaultMasterResumeId(false);
            boolean isGlobalDefault = Objects.equals(resumeId, globalDefaultId);
            if (jobTrackMapper != null) {
                List<com.zeqi.application.scoring.entity.JobTrackEntity> tracks = jobTrackMapper.selectList(null);
                if (tracks != null && !tracks.isEmpty()) {
                    for (var t : tracks) {
                        if (t == null || t.getId() == null) continue;
                        boolean boundHere = Objects.equals(resumeId, t.getResumeId())
                                || (t.getResumeId() == null && isGlobalDefault);
                        if (!boundHere) continue;
                        totalMarked += preScreenScoringService.markAiDeepReportsStaleForTrack(t.getId());
                    }
                    return totalMarked;
                }
            }
            if (isGlobalDefault) {
                totalMarked += preScreenScoringService.markAiDeepReportsStaleForTrack(0L);
            }
        } catch (Exception e) {
            log.debug("在线简历更新后标记旧 AI 报告过期失败（忽略）: {}", e.getMessage());
        }
        return totalMarked;
    }

    // ==================== 在线简历进阶能力 ①：在线简历 vs 本地母版一致性体检 ====================

    public OnlineResumeCompareResponse compareOnlineResumeWithMaster(OnlineResumeCompareRequest req) {
        List<UserResumeEntity> allMasters = userResumeMapper.selectList(
                new QueryWrapper<UserResumeEntity>()
                        .and(w -> w.isNull("resume_kind").or().ne("resume_kind", ResumeModels.KIND_TAILORED))
                        .orderByDesc("is_active", "updated_at", "id")
        );
        if (allMasters == null || allMasters.isEmpty()) {
            throw new IllegalArgumentException("简历中心尚无母版简历，请先同步平台在线简历并上传一份本地 PDF / Word 母版");
        }

        UserResumeEntity onlineEntity = null;
        if (req != null && req.getOnlineResumeId() != null) {
            onlineEntity = requireResume(req.getOnlineResumeId());
        } else {
            for (UserResumeEntity r : allMasters) {
                if (detectPlatformSyncSource(r) != null) {
                    onlineEntity = r;
                    break;
                }
            }
        }
        if (onlineEntity == null) {
            throw new IllegalArgumentException("尚未同步平台在线简历，请先点击顶部「同步在线简历」");
        }

        UserResumeEntity localEntity = null;
        if (req != null && req.getLocalMasterResumeId() != null) {
            localEntity = requireResume(req.getLocalMasterResumeId());
        } else {
            for (UserResumeEntity r : allMasters) {
                if (!Objects.equals(r.getId(), onlineEntity.getId()) && detectPlatformSyncSource(r) == null) {
                    localEntity = r;
                    break;
                }
            }
        }
        if (localEntity == null) {
            throw new IllegalArgumentException("暂无可对照的本地母版简历，请先导入一份本地 PDF / Word 简历原件后再做一致性体检");
        }

        if (detectPlatformSyncSource(onlineEntity) == null || detectPlatformSyncSource(localEntity) != null
                || Objects.equals(onlineEntity.getId(), localEntity.getId())
                || ResumeModels.KIND_TAILORED.equalsIgnoreCase(localEntity.getResumeKind())) {
            throw new IllegalArgumentException("请选择一份平台在线简历和一份不同的本地母版");
        }
        String onlineText = firstNonBlank(onlineEntity.getStructuredMarkdown(), onlineEntity.getSanitizedText(), "");
        String localText = firstNonBlank(localEntity.getStructuredMarkdown(), localEntity.getSanitizedText(), "");
        if (onlineText.isBlank() || localText.isBlank()) {
            throw new IllegalArgumentException("两份简历都需要可比较的正文。请补充文字或导入 PDF / Word 原件后重试");
        }
        String onlineLower = onlineText.toLowerCase(Locale.ROOT);

        ParsedResumeDraftDto onlineDraft = extractDraftSafe(onlineEntity);
        ParsedResumeDraftDto localDraft = extractDraftSafe(localEntity);

        // 1. 0-Key 本地确定性差异体检
        List<String> missingCoreSkills = new ArrayList<>();
        if (localDraft.getCoreSkills() != null) {
            for (String skill : localDraft.getCoreSkills()) {
                if (skill != null && !skill.isBlank()
                        && !CrossIndustrySkillCatalog.matchesSkillEvidence(onlineLower, skill.trim())) {
                    missingCoreSkills.add(skill.trim());
                }
            }
        }
        List<String> missingBonusSkills = new ArrayList<>();
        if (localDraft.getBonusSkills() != null) {
            for (String skill : localDraft.getBonusSkills()) {
                if (skill != null && !skill.isBlank()
                        && !CrossIndustrySkillCatalog.matchesSkillEvidence(onlineLower, skill.trim())) {
                    missingBonusSkills.add(skill.trim());
                }
            }
        }

        List<String> missingQuantifiedHighlights = findMissingQuantifiedHighlights(localDraft, localText, onlineText);
        List<String> profileMismatches = computeProfileMismatches(localDraft, onlineDraft);

        int penalty = Math.min(35, missingCoreSkills.size() * 4)
                + Math.min(12, missingBonusSkills.size() * 2)
                + Math.min(28, missingQuantifiedHighlights.size() * 7)
                + Math.min(20, profileMismatches.size() * 8);
        int consistencyScore = Math.max(25, Math.min(100, 100 - penalty));

        List<OnlineSyncCheckItemDto> checklist = buildLocalSyncChecklist(
                missingCoreSkills, missingBonusSkills, missingQuantifiedHighlights, profileMismatches
        );
        String onlinePlatform = firstNonBlank(detectPlatformSyncSource(onlineEntity), onlineEntity.getTargetPlatform(), "boss");
        String platName = platformLabel(onlinePlatform);
        String executiveSummary = buildLocalCompareSummary(platName, consistencyScore, missingCoreSkills.size(),
                missingQuantifiedHighlights.size(), profileMismatches.size());

        String mode = "LOCAL_DIFF";
        String modelUsed = null;
        boolean wantAi = req == null || req.isUseAi();
        if (wantAi && hasLlmAvailable()) {
            try {
                AiCompareEnhancement aiRes = runAiOnlineCompare(
                        platName,
                        ResumeSanitizer.sanitizeForExternalAi(onlineText),
                        ResumeSanitizer.sanitizeForExternalAi(localText),
                        missingCoreSkills,
                        missingQuantifiedHighlights,
                        profileMismatches
                );
                if (aiRes != null) {
                    if (aiRes.executiveSummary() != null && !aiRes.executiveSummary().isBlank()) {
                        executiveSummary = aiRes.executiveSummary();
                    }
                    if (!aiRes.checklist().isEmpty()) {
                        checklist = aiRes.checklist();
                    }
                    mode = "AI_ENHANCED";
                    modelUsed = aiRes.modelUsed();
                }
            } catch (Exception e) {
                log.warn("AI 在线简历一致性深度体检失败，平滑回退本地 diff 清单: {}", e.getMessage());
            }
        }

        return OnlineResumeCompareResponse.builder()
                .onlineResumeId(onlineEntity.getId())
                .onlineResumeTitle(onlineEntity.getTitle())
                .onlinePlatform(onlinePlatform)
                .localMasterResumeId(localEntity.getId())
                .localMasterResumeTitle(localEntity.getTitle())
                .mode(mode)
                .modelUsed(modelUsed)
                .consistencyScore(consistencyScore)
                .executiveSummary(executiveSummary)
                .missingCoreSkills(missingCoreSkills)
                .missingBonusSkills(missingBonusSkills)
                .missingQuantifiedHighlights(missingQuantifiedHighlights)
                .profileMismatches(profileMismatches)
                .checklist(checklist)
                .build();
    }

    // ==================== 在线简历进阶能力 ③：HR 第一眼黄金区（150 字「个人优势」）优化 ====================

    public OptimizeAdvantageResponse optimizeOnlineAdvantage(Long resumeId, OptimizeAdvantageRequest req) {
        UserResumeEntity entity = requireResume(resumeId);
        String sanitizedMd = ResumeSanitizer.sanitizeForExternalAi(
                firstNonBlank(entity.getStructuredMarkdown(), entity.getSanitizedText(), "")
        );
        if (sanitizedMd.isBlank()) {
            throw new IllegalArgumentException("当前简历暂无可用正文，请先上传或补充简历内容");
        }
        ParsedResumeDraftDto draft = extractDraftSafe(entity);
        String currentAdvantage = extractCurrentAdvantageSection(sanitizedMd, entity.getSummaryText());

        String targetTrackName = null;
        List<String> targetKeywords = new ArrayList<>();
        if (req != null && req.getTrackId() != null && req.getTrackId() > 0 && jobTrackMapper != null) {
            var track = jobTrackMapper.selectById(req.getTrackId());
            if (track != null) {
                targetTrackName = track.getName();
                targetKeywords.add(track.getName());
                targetKeywords.addAll(JobTrackService.parseStringList(track.getSearchKeywordsJson()));
            }
        }
        if (targetTrackName == null && draft.getSuggestedTargetRoles() != null && !draft.getSuggestedTargetRoles().isEmpty()) {
            targetTrackName = draft.getSuggestedTargetRoles().get(0);
            targetKeywords.addAll(draft.getSuggestedTargetRoles());
        }

        List<String> diagnostics = diagnoseGoldenAdvantage(currentAdvantage, targetKeywords);
        List<AdvantageVersionDto> versions = buildLocalAdvantageVersions(draft, targetTrackName);
        String mode = "LOCAL_RULE";
        String modelUsed = null;

        boolean wantAi = req == null || req.isUseAi();
        if (wantAi && hasLlmAvailable()) {
            try {
                AiAdvantageResult aiRes = runAiOptimizeAdvantage(sanitizedMd, currentAdvantage, targetTrackName, targetKeywords);
                if (aiRes != null && !aiRes.versions().isEmpty()) {
                    versions = aiRes.versions();
                    mode = "AI_POLISHED";
                    modelUsed = aiRes.modelUsed();
                }
            } catch (Exception e) {
                log.warn("AI 优化 HR 首屏个人优势失败，平滑回退本地精炼版: {}", e.getMessage());
            }
        }

        return OptimizeAdvantageResponse.builder()
                .resumeId(entity.getId())
                .resumeTitle(entity.getTitle())
                .targetTrackName(targetTrackName)
                .mode(mode)
                .modelUsed(modelUsed)
                .currentAdvantage(currentAdvantage)
                .currentCharCount(currentAdvantage.length())
                .diagnosticChecks(diagnostics)
                .versions(versions)
                .build();
    }

    private boolean hasLlmAvailable() {
        return llmCallerOverrideForTesting != null || (aiService != null && isAiConfigured());
    }

    private ParsedResumeDraftDto extractDraftSafe(UserResumeEntity entity) {
        StoredParsePayload payload = parseStoredPayload(entity.getParsedProfileJson());
        return (payload != null && payload.getDraft() != null)
                ? payload.getDraft()
                : ParsedResumeDraftDto.builder().build();
    }

    private static List<String> findMissingQuantifiedHighlights(
            ParsedResumeDraftDto localDraft,
            String localText,
            String onlineText
    ) {
        Pattern quantPattern = Pattern.compile("\\d+(?:\\.\\d+)?\\s*(?:%|倍|万|亿|千|K|k|w|W|\\+|年|个|家|人)");
        String onlineNorm = onlineText.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        LinkedHashSet<String> candidates = new LinkedHashSet<>();

        if (localDraft.getProjects() != null) {
            for (ParsedResumeProjectDto proj : localDraft.getProjects()) {
                if (proj.getHighlights() == null) continue;
                for (String hl : proj.getHighlights()) {
                    if (hl != null && quantPattern.matcher(hl).find()) {
                        candidates.add(hl.trim());
                    }
                }
            }
        }
        if (candidates.size() < 5 && localText != null) {
            for (String line : localText.split("\\r?\\n")) {
                String clean = line.replaceFirst("^[-*•\\d.、\\s]+", "").trim();
                if (clean.length() >= 14 && clean.length() <= 140
                        && !clean.startsWith("#")
                        && !clean.contains("[已脱敏")
                        && quantPattern.matcher(clean).find()) {
                    candidates.add(clean);
                }
            }
        }

        List<String> missing = new ArrayList<>();
        for (String item : candidates) {
            var m = quantPattern.matcher(item);
            boolean matchedInOnline = false;
            while (m.find()) {
                String metricToken = m.group().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
                if (metricToken.length() >= 2 && onlineNorm.contains(metricToken)) {
                    matchedInOnline = true;
                    break;
                }
            }
            if (!matchedInOnline) {
                missing.add(truncateLen(item, 120));
                if (missing.size() >= 5) break;
            }
        }
        return missing;
    }

    private static List<String> computeProfileMismatches(ParsedResumeDraftDto local, ParsedResumeDraftDto online) {
        List<String> list = new ArrayList<>();
        if (local.getYearsOfExperience() != null && online.getYearsOfExperience() != null
                && !local.getYearsOfExperience().equals(online.getYearsOfExperience())) {
            list.add(String.format("工作年限不一致：本地母版识别为 %d 年，在线简历为 %d 年",
                    local.getYearsOfExperience(), online.getYearsOfExperience()));
        }
        if (local.getUserDegree() != null && !local.getUserDegree().isBlank()
                && online.getUserDegree() != null && !online.getUserDegree().isBlank()
                && !local.getUserDegree().trim().equalsIgnoreCase(online.getUserDegree().trim())) {
            list.add(String.format("学历表述不一致：本地母版为「%s」，在线简历为「%s」",
                    local.getUserDegree(), online.getUserDegree()));
        }
        if (local.getExpectedSalaryMinK() != null && online.getExpectedSalaryMinK() != null
                && Math.abs(local.getExpectedSalaryMinK() - online.getExpectedSalaryMinK()) >= 2) {
            list.add(String.format("期望月薪区间有差异：本地母版 %d-%sK，在线简历 %d-%sK",
                    local.getExpectedSalaryMinK(),
                    local.getExpectedSalaryMaxK() != null ? local.getExpectedSalaryMaxK() : "?",
                    online.getExpectedSalaryMinK(),
                    online.getExpectedSalaryMaxK() != null ? online.getExpectedSalaryMaxK() : "?"));
        }
        if (local.getHomeCity() != null && !local.getHomeCity().isBlank()
                && online.getHomeCity() != null && !online.getHomeCity().isBlank()
                && !local.getHomeCity().replace("市", "").equals(online.getHomeCity().replace("市", ""))) {
            list.add(String.format("意向城市不一致：本地母版为「%s」，在线简历为「%s」",
                    local.getHomeCity(), online.getHomeCity()));
        }
        return list;
    }

    private static List<OnlineSyncCheckItemDto> buildLocalSyncChecklist(
            List<String> missingCoreSkills,
            List<String> missingBonusSkills,
            List<String> missingHighlights,
            List<String> mismatches
    ) {
        List<OnlineSyncCheckItemDto> list = new ArrayList<>();
        if (!missingCoreSkills.isEmpty()) {
            String topSkills = String.join("、", missingCoreSkills.stream().limit(8).toList());
            list.add(OnlineSyncCheckItemDto.builder()
                    .section("核心技能 / 个人优势")
                    .severity("HIGH")
                    .gap("本地母版包含但在线简历未体现 " + missingCoreSkills.size() + " 项核心技能：" + topSkills)
                    .suggestedCopy("核心能力涵盖：" + topSkills + "。")
                    .build());
        }
        for (int i = 0; i < Math.min(3, missingHighlights.size()); i++) {
            String hl = missingHighlights.get(i);
            list.add(OnlineSyncCheckItemDto.builder()
                    .section("工作 / 项目成果亮点")
                    .severity("HIGH")
                    .gap("本地母版中的一条关键量化成果未同步到平台在线简历")
                    .suggestedCopy(hl)
                    .build());
        }
        if (!mismatches.isEmpty()) {
            list.add(OnlineSyncCheckItemDto.builder()
                    .section("基础信息 / 求职期望")
                    .severity("MEDIUM")
                    .gap(String.join("；", mismatches))
                    .suggestedCopy("建议在平台「在线简历 → 基本信息 / 求职期望」中统一核对年限与期望薪资。")
                    .build());
        }
        if (!missingBonusSkills.isEmpty()) {
            String bonus = String.join("、", missingBonusSkills.stream().limit(6).toList());
            list.add(OnlineSyncCheckItemDto.builder()
                    .section("加分技能补充")
                    .severity("INFO")
                    .gap("可顺手补充 " + missingBonusSkills.size() + " 项加分亮点：" + bonus)
                    .suggestedCopy("附加特长：" + bonus + "。")
                    .build());
        }
        if (list.isEmpty()) {
            list.add(OnlineSyncCheckItemDto.builder()
                    .section("整体一致性")
                    .severity("INFO")
                    .gap("平台在线简历与本地母版核心技能、量化成果与基础信息高度一致，无需大幅修改。")
                    .suggestedCopy("")
                    .build());
        }
        return list;
    }

    private static String buildLocalCompareSummary(
            String platName, int score, int missingCore, int missingHl, int mismatchCnt
    ) {
        if (score >= 88 && missingCore == 0 && missingHl == 0) {
            return platName + "在线简历与你的本地母版高度一致（一致性 " + score + "/100），可直接放心展示给 HR。";
        }
        return String.format("%s在线简历与本地母版一致性 %d/100：发现 %d 项核心技能、%d 条量化成果与 %d 处基础信息尚未同步，按下方清单 1 分钟即可补齐。",
                platName, score, missingCore, missingHl, mismatchCnt);
    }

    private record AiCompareEnhancement(String modelUsed, String executiveSummary, List<OnlineSyncCheckItemDto> checklist) {}

    private AiCompareEnhancement runAiOnlineCompare(
            String platName,
            String sanitizedOnline,
            String sanitizedLocal,
            List<String> missingCoreSkills,
            List<String> missingHighlights,
            List<String> mismatches
    ) {
        String sysPrompt = """
                你是择栖（ZeQi）零编造简历体检助手。
                请对比求职者的【平台在线简历】与【本地最新母版简历】，找出本地母版里更有说服力但平台在线简历遗漏/过时的内容，输出一份 1 分钟可直接复制粘贴更新平台在线简历的体检清单。
                严格规则：
                1. 严禁编造本地母版中不存在的任何数字、项目、技能或经历；suggestedCopy 必须 100% 源自本地母版真实事实！
                2. 输出纯 JSON，不要 Markdown 代码块，格式：
                {"executiveSummary":"不超过90字的总体诊断","checklist":[{"section":"建议修改模块","severity":"HIGH|MEDIUM|INFO","gap":"差异说明","suggestedCopy":"可直接复制到平台在线简历的精炼文案"}]}
                3. checklist 最多 5 条，按对 HR 回复率影响从高到低排序。
                """;
        String userPrompt = "### 招聘平台\n" + platName
                + "\n\n### 本地规则预检差异\n- 缺失核心技能：" + String.join("、", missingCoreSkills)
                + "\n- 缺失量化成果：" + String.join("；", missingHighlights)
                + "\n- 基础资料差异：" + String.join("；", mismatches)
                + "\n\n### 平台在线简历（已脱敏）\n" + truncateLen(sanitizedOnline, 3800)
                + "\n\n### 本地最新母版简历（已脱敏）\n" + truncateLen(sanitizedLocal, 3800);

        String sanitizedPrompt = ResumeSanitizer.sanitizeForExternalAi(userPrompt);
        AiService.AiChatResult res = llmCallerOverrideForTesting != null
                ? llmCallerOverrideForTesting.call(sysPrompt, sanitizedPrompt, true, 60)
                : aiService.sendChatCompletion(AiScene.RESUME_OPTIMIZE, sysPrompt, sanitizedPrompt, true, 60);
        JSONObject root = parseLenientJsonObject(res != null ? res.content() : null);
        if (root == null) return null;
        String summary = truncateLen(root.optString("executiveSummary", "").trim(), 220);
        JSONArray arr = root.optJSONArray("checklist");
        List<OnlineSyncCheckItemDto> items = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < Math.min(6, arr.length()); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String gap = truncateLen(obj.optString("gap", "").trim(), 200);
                if (gap.isBlank()) continue;
                String sev = obj.optString("severity", "MEDIUM").trim().toUpperCase(Locale.ROOT);
                if (!Set.of("HIGH", "MEDIUM", "INFO").contains(sev)) sev = "MEDIUM";
                items.add(OnlineSyncCheckItemDto.builder()
                        .section(truncateLen(obj.optString("section", "在线简历模块").trim(), 40))
                        .severity(sev)
                        .gap(gap)
                        .suggestedCopy(truncateLen(obj.optString("suggestedCopy", "").trim(), 360))
                        .build());
            }
        }
        return new AiCompareEnhancement(res != null ? res.modelUsed() : null, summary, items);
    }

    private static String extractCurrentAdvantageSection(String md, String fallbackSummary) {
        if (md != null && !md.isBlank()) {
            Matcher m = Pattern.compile("(?m)^##\\s*(?:个人优势|个人概要|自我评价)[^\\n]*\\n([\\s\\S]*?)(?=^##\\s|\\z)").matcher(md);
            if (m.find()) {
                String body = m.group(1).replaceAll("(?m)^[-*•]\\s*", "").trim();
                if (!body.isBlank()) return truncateLen(body, 600);
            }
        }
        return fallbackSummary != null ? fallbackSummary.trim() : "";
    }

    private static List<String> diagnoseGoldenAdvantage(String advantage, List<String> targetKeywords) {
        List<String> checks = new ArrayList<>();
        int len = advantage != null ? advantage.trim().length() : 0;
        if (len == 0) {
            checks.add("当前缺少独立的「个人优势」摘要，HR 刷列表时第一眼难以抓住你的核心卖点");
        } else if (len < 80) {
            checks.add("当前「个人优势」偏短（" + len + " 字），建议扩充至 120–180 字黄金速读区");
        } else if (len > 260) {
            checks.add("当前「个人优势」偏长（" + len + " 字），移动端首屏容易被折叠，建议精炼至 150 字左右");
        } else {
            checks.add("篇幅落在 HR 首屏黄金速读区（" + len + " 字）");
        }

        boolean hasQuant = advantage != null && Pattern.compile("\\d+(?:\\.\\d+)?\\s*(?:%|倍|万|亿|年|K|k|w|W|\\+)").matcher(advantage).find();
        checks.add(hasQuant ? "已包含量化数字成果，说服力较好" : "缺少具体量化成果（如业绩涨幅、带队规模或项目指标），建议把简历里的真实数字前置到前两行");

        if (targetKeywords != null && !targetKeywords.isEmpty() && advantage != null) {
            String lower = advantage.toLowerCase(Locale.ROOT);
            boolean hitRole = targetKeywords.stream().filter(k -> k != null && k.length() >= 2)
                    .anyMatch(k -> lower.contains(k.toLowerCase(Locale.ROOT)));
            checks.add(hitRole ? "首屏已命中目标求职方向关键词" : "建议在开头第一句直接点出目标岗位关键词，方便 HR 3 秒匹配");
        }

        boolean hasCliche = advantage != null && Pattern.compile("吃苦耐劳|认真负责|抗压能力强|学习能力强|性格开朗").matcher(advantage).find();
        if (hasCliche) {
            checks.add("检测到偏空泛的形容词（如吃苦耐劳/学习能力强），建议替换为具体业务成果与核心工具");
        }
        return checks;
    }

    private static List<AdvantageVersionDto> buildLocalAdvantageVersions(
            ParsedResumeDraftDto draft, String targetTrackName
    ) {
        List<String> facts = new ArrayList<>();
        if (draft.getUserDegree() != null && !draft.getUserDegree().isBlank()) {
            facts.add("学历：" + draft.getUserDegree());
        }
        if (draft.getYearsOfExperience() != null && draft.getYearsOfExperience() > 0) {
            facts.add("工作经验：" + draft.getYearsOfExperience() + " 年");
        }
        if (draft.getCoreSkills() != null && !draft.getCoreSkills().isEmpty()) {
            facts.add("核心技能：" + String.join("、", draft.getCoreSkills().stream().limit(6).toList()));
        }
        if (draft.getProjects() != null) {
            draft.getProjects().stream().filter(Objects::nonNull)
                    .filter(p -> p.getHighlights() != null)
                    .flatMap(p -> p.getHighlights().stream())
                    .filter(h -> h != null && !h.isBlank())
                    .findFirst()
                    .ifPresent(h -> facts.add("代表成果：" + truncateLen(h.trim(), 72)));
        }
        if (facts.isEmpty()) return List.of();
        if (targetTrackName != null && !targetTrackName.isBlank()) {
            facts.addFirst("求职方向：" + targetTrackName);
        }
        String text = String.join("。", facts) + "。";
        return List.of(AdvantageVersionDto.builder()
                .label("0-Key 本地精炼版")
                .styleTag("基于简历")
                .text(text)
                .charCount(text.length())
                .highlights(List.of("根据简历中的已有信息整理"))
                .build());
    }

    private record AiAdvantageResult(String modelUsed, List<AdvantageVersionDto> versions) {}

    private AiAdvantageResult runAiOptimizeAdvantage(
            String sanitizedResume,
            String currentAdvantage,
            String targetTrackName,
            List<String> targetKeywords
    ) {
        String sysPrompt = """
                你是择栖（ZeQi）零编造求职文案顾问。
                请基于求职者【已脱敏的真实简历】，为其在招聘平台（如 Boss直聘）的「个人优势」板块撰写 2 个不同侧重的 HR 第一眼黄金区版本（每版严格控制在 115–185 个汉字，便于移动端 3 秒看完不被折叠）。
                严格规则：
                1. 零编造底线：每一个年限、行业、工具、项目与量化指标都必须真实出自简历，绝不允许虚构任何数据或头衔！
                2. 禁止出现“吃苦耐劳、性格开朗、学习能力强”等空洞套话，第一句即点出年限+主攻方向+硬核成果。
                3. 输出纯 JSON，不要 Markdown 代码块，格式：
                {"versions":[
                  {"label":"稳健实战版","styleTag":"全链路 · 靠谱落地","text":"120-180字文案","highlights":["亮点1","亮点2"]},
                  {"label":"结果量化版","styleTag":"数据前置 · 高回复率","text":"120-180字文案","highlights":["亮点1","亮点2"]}
                ]}
                """;
        String userPrompt = "### 目标求职方向\n" + (targetTrackName != null ? targetTrackName : "结合简历主方向")
                + (targetKeywords != null && !targetKeywords.isEmpty() ? "（关键词：" + String.join("、", targetKeywords) + "）" : "")
                + "\n\n### 当前「个人优势」原文\n" + (currentAdvantage.isBlank() ? "（暂无）" : currentAdvantage)
                + "\n\n### 求职者真实脱敏简历全文\n" + truncateLen(sanitizedResume, 5000);

        AiService.AiChatResult res = llmCallerOverrideForTesting != null
                ? llmCallerOverrideForTesting.call(sysPrompt, userPrompt, true, 60)
                : aiService.sendChatCompletion(AiScene.RESUME_OPTIMIZE, sysPrompt, userPrompt, true, 60);
        JSONObject root = parseLenientJsonObject(res != null ? res.content() : null);
        if (root == null) return null;
        JSONArray arr = root.optJSONArray("versions");
        if (arr == null || arr.isEmpty()) return null;

        List<AdvantageVersionDto> versions = new ArrayList<>();
        for (int i = 0; i < Math.min(3, arr.length()); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String text = obj.optString("text", "").trim();
            if (text.isBlank()) continue;
            List<String> hls = new ArrayList<>();
            JSONArray hlArr = obj.optJSONArray("highlights");
            if (hlArr != null) {
                for (int j = 0; j < Math.min(3, hlArr.length()); j++) {
                    String h = hlArr.optString(j, "").trim();
                    if (!h.isBlank()) hls.add(h);
                }
            }
            versions.add(AdvantageVersionDto.builder()
                    .label(truncateLen(obj.optString("label", "优化版 " + (i + 1)).trim(), 24))
                    .styleTag(truncateLen(obj.optString("styleTag", "HR 首屏优化").trim(), 24))
                    .text(text)
                    .charCount(text.length())
                    .highlights(hls)
                    .build());
        }
        return new AiAdvantageResult(res != null ? res.modelUsed() : null, versions);
    }

    private static JSONObject parseLenientJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int firstNl = trimmed.indexOf('\n');
            int lastFence = trimmed.lastIndexOf("```");
            if (firstNl > 0 && lastFence > firstNl) {
                trimmed = trimmed.substring(firstNl + 1, lastFence).trim();
            }
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        return new JSONObject(trimmed.substring(start, end + 1));
    }

    private UserResumeEntity findPlatformSyncResume(String platform) {
        return userResumeMapper.selectOne(new QueryWrapper<UserResumeEntity>()
                .eq("platform_sync_source", platform)
                .eq("resume_kind", ResumeModels.KIND_MASTER)
                .orderByDesc("updated_at", "id")
                .last("LIMIT 1"));
    }

    private static boolean hasManualTextOrProfileEdit(UserResumeEntity current) {
        if (current == null) return false;
        StoredParsePayload stored = parseStoredPayload(current.getParsedProfileJson());
        return stored != null && (stored.isManuallyEditedText() || stored.isManuallyEditedProfile());
    }

    private static boolean hasIdentityConflict(UserResumeEntity current, String incomingIdentity) {
        if (current == null || incomingIdentity == null || incomingIdentity.isBlank()) return false;
        String existingIdentity = current.getPlatformResumeIdentity();
        return existingIdentity != null && !existingIdentity.isBlank() && !incomingIdentity.equals(existingIdentity);
    }

    private static boolean canReusePlatformResume(
            UserResumeEntity current, String hash, boolean wantsAi, String incomingIdentity, boolean forceOverwrite
    ) {
        if (forceOverwrite || current == null || !hash.equals(current.getFileSha256())) return false;
        StoredParsePayload stored = parseStoredPayload(current.getParsedProfileJson());
        boolean manualEdit = stored != null && (stored.isManuallyEditedText() || stored.isManuallyEditedProfile());
        if (manualEdit) {
            // 官网正文哈希未变且无来源身份冲突时，绝对保护用户本机手工编辑内容，禁止因解析器版本升级静默覆写
            return !hasIdentityConflict(current, incomingIdentity);
        }
        if (wantsAi && !ResumeModels.PARSE_AI_STRUCTURED.equalsIgnoreCase(current.getParseMode())) return false;
        if (incomingIdentity != null && !incomingIdentity.isBlank()
                && !incomingIdentity.equals(current.getPlatformResumeIdentity())) {
            return false;
        }
        return stored != null && stored.getParserVersion() >= ResumeParserService.CURRENT_PARSER_VERSION;
    }

    public static String detectPlatformSyncSource(UserResumeEntity entity) {
        if (entity == null || entity.getPlatformSyncSource() == null) return null;
        String source = entity.getPlatformSyncSource().trim().toLowerCase(Locale.ROOT);
        return switch (source) {
            case "boss", "zhilian", "liepin", "job51", "wpin", "gxrc" -> source;
            default -> null;
        };
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return "";
    }

    private static String platformLabel(String platform) {
        return switch (ScoringModels.normalizePlatform(platform)) {
            case ScoringModels.PLATFORM_BOSS -> "Boss直聘";
            case ScoringModels.PLATFORM_LIEPIN -> "猎聘";
            case ScoringModels.PLATFORM_JOB51 -> "51job";
            case ScoringModels.PLATFORM_ZHILIAN -> "智联招聘";
            case ScoringModels.PLATFORM_SOE -> "央国企招聘";
            case ScoringModels.PLATFORM_WPIN -> "外聘网";
            case ScoringModels.PLATFORM_GXRC -> "广西人才网";
            default -> platform;
        };
    }

    /**
     * 一键复制/派生已有简历版本（含画像、项目块、正文、打招呼简介、方向标签与配套图片，0 AI 消耗）。
     */
    public ResumeDetailResult duplicateResume(Long sourceId, String customTitle) throws IOException {
        UserResumeEntity src = requireResume(sourceId);
        if ("TAILORED".equals(src.getResumeKind())) throw new IllegalArgumentException("请从定制详情另存已采纳的版本");
        return duplicateVersion(src, customTitle, false);
    }

    ResumeDetailResult duplicateVersion(UserResumeEntity src, String customTitle, boolean asMaster) throws IOException {
        Long sourceId = src.getId();
        boolean tailored = "TAILORED".equals(src.getResumeKind());
        String newTitle = (customTitle != null && !customTitle.isBlank())
                ? resolveTitle(customTitle, src.getFileName())
                : resolveTitle(src.getTitle() + " - 副本", src.getFileName());
        Path storageDir = resolveStorageDir();
        Files.createDirectories(storageDir);
        Path srcFile = hasReadableSourceFile(src) ? resolveSafePath(storageDir, src.getRelativePath()) : null;
        Path srcImage = resolveResumeImagePath(src).orElse(null);

        UserResumeEntity cloned = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeResumeWriteLock,
                () -> {
                    LocalDateTime now = currentTime();
                    UserResumeEntity entity = new UserResumeEntity();
                    entity.setTitle(newTitle);
                    String clonedFileName = detectPlatformSyncSource(src) != null
                            ? src.getFileName().replace("-online-resume.md", "-resume-copy.md")
                            : src.getFileName();
                    entity.setFileName(tailored ? TailorWorkspace.downloadName(newTitle) : clonedFileName);
                    entity.setFileExt(src.getFileExt());
                    entity.setFileSize(src.getFileSize());
                    entity.setPageCount(src.getPageCount());
                    entity.setFileSha256(src.getFileSha256() != null ? src.getFileSha256() : "");
                    entity.setRelativePath("pending");
                    entity.setRoleTagsJson(src.getRoleTagsJson());
                    TailorWorkspace.checkVersion(requireResume(sourceId), src.getUpdatedAt());
                    entity.setResumeKind(tailored && !asMaster ? "TAILORED" : "MASTER");
                    entity.setGeneratedOrigin(asMaster ? "AI_OPTIMIZED" : src.getGeneratedOrigin());
                    entity.setParentResumeId(tailored || "AI_OPTIMIZED".equals(src.getGeneratedOrigin()) ? src.getParentResumeId() : src.getId());
                    if (tailored && !asMaster) {
                        entity.setCopyOfResumeId(sourceId);
                        entity.setDefaultForJob(0);
                        entity.setHasAccepted(1);
                        entity.setTargetJobId(src.getTargetJobId());
                        entity.setTargetJobTitle(src.getTargetJobTitle());
                        entity.setTargetCompanyName(src.getTargetCompanyName());
                        entity.setTargetTrackId(src.getTargetTrackId());
                        entity.setTargetPlatform(src.getTargetPlatform());
                        entity.setTailorMode(src.getTailorMode());
                        entity.setTailorReportJson(src.getTailorReportJson());
                    }
                    entity.setExtractionStatus(src.getExtractionStatus());
                    entity.setParseMode(src.getParseMode());
                    entity.setModelUsed(src.getModelUsed());
                    entity.setRawText(src.getRawText());
                    entity.setSanitizedText(src.getSanitizedText());
                    entity.setStructuredMarkdown(src.getStructuredMarkdown());
                    entity.setSummaryText(src.getSummaryText());
                    entity.setParsedProfileJson(src.getParsedProfileJson());
                    if (asMaster) {
                        entity.setSummaryText("");
                        entity.setParsedProfileJson(toJson(StoredParsePayload.builder()
                                .draft(ParsedResumeDraftDto.builder().structuredMarkdown(src.getStructuredMarkdown()).build())
                                .warnings(List.of("该母版由优化稿另存，新增描述不会自动作为能力证据。")).build()));
                    }
                    entity.setMaskedCount(src.getMaskedCount() != null ? src.getMaskedCount() : 0);
                    entity.setIsActive(0);
                    entity.setCreatedAt(now);
                    entity.setUpdatedAt(now);
                    userResumeMapper.insert(entity);

                    String newRelPath = entity.getId() + "/source." + (src.getFileExt() != null ? src.getFileExt() : "md");
                    String newImgRelPath = null;
                    String finalFileExt = src.getFileExt();
                    Long finalFileSize = src.getFileSize();
                    String finalFileSha256 = entity.getFileSha256();
                    try {
                        Path dir = resolveSafePath(storageDir, String.valueOf(entity.getId()));
                        Files.createDirectories(dir);
                        if (!tailored && srcFile != null && Files.isRegularFile(srcFile)) {
                            Files.copy(srcFile, resolveSafePath(storageDir, newRelPath), StandardCopyOption.REPLACE_EXISTING);
                        } else {
                            String fallbackText = src.getStructuredMarkdown() != null ? src.getStructuredMarkdown() : "";
                            byte[] fallbackBytes = fallbackText.getBytes(StandardCharsets.UTF_8);
                            Path dst = resolveSafePath(storageDir, entity.getId() + "/source.md");
                            Files.write(dst, fallbackBytes);
                            newRelPath = entity.getId() + "/source.md";
                            finalFileExt = "md";
                            finalFileSize = (long) fallbackBytes.length;
                            finalFileSha256 = computeSha256Bytes(fallbackBytes);
                        }
                        if (!tailored && srcImage != null && Files.isRegularFile(srcImage)) {
                            String imgExt = extractLowerExtension(srcImage.getFileName().toString());
                            if (imgExt.isBlank()) imgExt = "png";
                            newImgRelPath = entity.getId() + "/image." + imgExt;
                            Path dstImg = resolveSafePath(storageDir, newImgRelPath);
                            Files.copy(srcImage, dstImg, StandardCopyOption.REPLACE_EXISTING);
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException("复制简历磁盘文件失败：" + e.getMessage(), e);
                    }

                    UserResumeEntity patch = new UserResumeEntity();
                    patch.setId(entity.getId());
                    patch.setRelativePath(newRelPath);
                    patch.setImageRelativePath(newImgRelPath);
                    patch.setFileExt(finalFileExt);
                    patch.setFileSize(finalFileSize);
                    patch.setFileSha256(finalFileSha256);
                    userResumeMapper.updateById(patch);
                    entity.setRelativePath(newRelPath);
                    entity.setImageRelativePath(newImgRelPath);
                    entity.setFileExt(finalFileExt);
                    entity.setFileSize(finalFileSize);
                    entity.setFileSha256(finalFileSha256);
                    return entity;
                }
        );
        log.info("已复制简历版本: sourceId={}, newId={}, title={}", sourceId, cloned.getId(), cloned.getTitle());
        return buildDetailResult(cloned, getCurrentProfileActiveResumeId());
    }

    /**
     * 全面自由编辑简历内容（标题、打招呼简介、方向标签、结构化画像、项目块、Markdown 正文）。
     * 自动走本地脱敏检查，不静默覆写 user_preference_profile。
     */
    public ResumeDetailResult updateResumeContent(Long id, UpdateResumeContentRequest req) throws IOException {
        if (req == null) {
            throw new IllegalArgumentException("编辑请求不能为空");
        }
        UserResumeEntity existing = requireResume(id);
        if (req.getExpectedUpdatedAt() != null) TailorWorkspace.checkVersion(existing,req.getExpectedUpdatedAt());
        if ("TAILORED".equals(existing.getResumeKind()) && !TailorWorkspace.accepted(existing))
            throw new IllegalArgumentException("请在候选草稿中编辑正文");
        StoredParsePayload stored = parseStoredPayload(existing.getParsedProfileJson());
        ParsedResumeDraftDto currentDraft = stored != null && stored.getDraft() != null
                ? stored.getDraft()
                : ParsedResumeDraftDto.builder()
                        .structuredMarkdown(existing.getStructuredMarkdown() != null ? existing.getStructuredMarkdown() : "")
                        .summaryText(existing.getSummaryText() != null ? existing.getSummaryText() : "")
                        .build();

        String nextTitle = existing.getTitle();
        if (req.getTitle() != null) {
            String t = CONTROL_CHARS.matcher(req.getTitle()).replaceAll("").trim();
            if (t.isEmpty()) {
                throw new IllegalArgumentException("简历版本名称不能为空");
            }
            nextTitle = t.length() > 60 ? t.substring(0, 60).trim() : t;
        }

        ParsedResumeDraftDto nextDraft = req.getDraft() != null
                ? normalizeUserDraft(req.getDraft(), existing.getStructuredMarkdown())
                : currentDraft;

        String prevSummary = existing.getSummaryText() != null ? existing.getSummaryText().trim() : "";
        String nextSummary = existing.getSummaryText();
        boolean summaryExplicitlyChanged = false;
        if (req.getSummaryText() != null) {
            String candidate = truncateLen(ResumeSanitizer.sanitizeForExternalAi(req.getSummaryText().trim()), 500);
            summaryExplicitlyChanged = !Objects.equals(prevSummary, candidate.trim());
            nextSummary = candidate;
        } else if (req.getDraft() != null && req.getDraft().getSummaryText() != null) {
            String candidate = truncateLen(ResumeSanitizer.sanitizeForExternalAi(req.getDraft().getSummaryText().trim()), 500);
            summaryExplicitlyChanged = !Objects.equals(prevSummary, candidate.trim());
            nextSummary = candidate;
        }
        nextDraft.setSummaryText(nextSummary != null ? nextSummary : "");

        String prevMarkdown = existing.getStructuredMarkdown() != null ? existing.getStructuredMarkdown().trim() : "";
        String nextMarkdown;
        if (req.isRebuildMarkdownFromDraft()) {
            String preserveBase = firstNonBlank(
                    req.getStructuredMarkdown() != null
                            ? ResumeSanitizer.sanitizeForExternalAi(req.getStructuredMarkdown().trim())
                            : null,
                    existing.getStructuredMarkdown(),
                    existing.getSanitizedText()
            );
            ParsedResumeDraftDto layout = nextDraft;
            if (stored!=null && stored.isManuallyEditedText() && currentDraft.getProjects()!=null && nextDraft.getProjects()!=null) {
                // 旧卡片不再反推删除；重排只包含仍在正文或本次明确新增的经历。
                layout = copyDraftWithMarkdown(nextDraft, preserveBase, nextSummary);
                String baseText = Objects.toString(preserveBase, "");
                layout.setProjects(nextDraft.getProjects().stream().filter(p -> baseText.contains(p.getName())
                        || currentDraft.getProjects().stream().noneMatch(prev -> Objects.equals(prev.getName(),p.getName()))).toList());
            }
            nextMarkdown = requireMarkdownWithinLimit(
                    buildStructuredMarkdownFromDraft(nextTitle, layout, preserveBase),
                    "重排后的简历"
            );
        } else if (req.getStructuredMarkdown() != null) {
            nextMarkdown = requireMarkdownWithinLimit(
                    ResumeSanitizer.sanitizeForExternalAi(req.getStructuredMarkdown().trim()),
                    "简历"
            );
            if (req.getDraft() == null && !Objects.equals(prevMarkdown, nextMarkdown.trim())) {
                ResumeParserService.ParseResult freshResult = parserService != null
                        ? parserService.parse(nextMarkdown, false)
                        : null;
                ParsedResumeDraftDto freshLocal = freshResult != null ? freshResult.draft() : null;
                if (freshLocal!=null && (stored==null || !stored.isManuallyEditedProfile())) {
                    nextDraft.setCoreSkills(freshLocal.getCoreSkills());
                    nextDraft.setBonusSkills(freshLocal.getBonusSkills());
                }
                boolean isMasterResume = !ResumeModels.KIND_TAILORED.equalsIgnoreCase(existing.getResumeKind());
                if (isMasterResume && !summaryExplicitlyChanged
                        && (stored == null || !stored.isManuallyEditedSummary())
                        && freshLocal != null) {
                    nextSummary = truncateLen(
                            ResumeSanitizer.sanitizeForExternalAi(
                                    freshLocal.getSummaryText() != null ? freshLocal.getSummaryText().trim() : ""),
                            500
                    );
                    nextDraft.setSummaryText(nextSummary);
                }
            }
        } else {
            String baseMd = existing.getStructuredMarkdown() != null ? existing.getStructuredMarkdown() : "";
            nextMarkdown = baseMd;
        }
        nextDraft.setStructuredMarkdown(nextMarkdown);

        String nextTagsJson = existing.getRoleTagsJson();
        if (req.getRoleTags() != null) {
            nextTagsJson = toJson(normalizeRoleTags(req.getRoleTags()));
        }

        SanitizeSummaryDto nextSanitizeSummary = stored != null && stored.getSanitizeSummary() != null
                ? stored.getSanitizeSummary()
                : ResumeSanitizer.sanitizeResumeWithReport(existing.getRawText()).summary();
        List<String> existingWarnings = stored != null && stored.getWarnings() != null
                ? new ArrayList<>(stored.getWarnings())
                : new ArrayList<>();

        boolean markdownChanged = !Objects.equals(prevMarkdown, nextMarkdown.trim());
        boolean nextManualText = (stored != null && stored.isManuallyEditedText())
                || (req.getStructuredMarkdown() != null && !req.isRebuildMarkdownFromDraft() && markdownChanged);
        boolean nextAiComposed = !nextManualText && stored != null && stored.isAiComposedText();
        LocalDateTime preservedMarkdownUpdatedAt = stored != null ? stored.getMarkdownUpdatedAt() : null;

        final boolean finalManualSummary = (stored != null && stored.isManuallyEditedSummary()) || summaryExplicitlyChanged;
        final ParsedResumeDraftDto finalDraft = nextDraft;
        final String finalTitle = nextTitle;
        final String finalSummary = nextSummary;
        final String finalMarkdown = nextMarkdown;
        final String finalTagsJson = nextTagsJson;
        UserResumeEntity updated = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeResumeWriteLock,
                () -> {
                    UserResumeEntity cur = requireResume(id);
                    if (!Objects.equals(existing.getUpdatedAt(), cur.getUpdatedAt())) {
                        throw new ResumeVersionConflictException();
                    }
                    LocalDateTime nextAt = nextUpdatedAt(cur.getUpdatedAt());
                    LocalDateTime nextMarkdownAt = markdownChanged
                            ? resolveMarkdownUpdatedAtAfterImage(cur, nextAt)
                            : preservedMarkdownUpdatedAt;
                    StoredParsePayload nextPayload = StoredParsePayload.builder()
                            .draft(finalDraft)
                            .sanitizeSummary(nextSanitizeSummary)
                            .parserVersion(stored != null ? stored.getParserVersion() : ResumeParserService.CURRENT_PARSER_VERSION)
                            .warnings(existingWarnings)
                            .manuallyEditedText(nextManualText)
                            .aiComposedText(nextAiComposed)
                            .manuallyEditedProfile((stored != null && stored.isManuallyEditedProfile())
                                    || req.getDraft() != null || req.getSummaryText() != null || req.isRebuildMarkdownFromDraft())
                            .manuallyEditedSummary(finalManualSummary)
                            .manuallyEditedTitle((stored != null && stored.isManuallyEditedTitle())
                                    || (req.getTitle() != null && !Objects.equals(finalTitle, existing.getTitle())))
                            .manuallyEditedRoleTags((stored != null && stored.isManuallyEditedRoleTags())
                                    || (req.getRoleTags() != null && !Objects.equals(finalTagsJson, existing.getRoleTagsJson())))
                            .markdownUpdatedAt(nextMarkdownAt)
                            .build();
                    if ("TAILORED".equals(cur.getResumeKind()) && (markdownChanged
                            || !Objects.equals(cur.getSummaryText(),finalSummary))) {
                        if (cur.getPendingCandidateJson()!=null)
                            throw new ResumeVersionConflictException("请先处理候选稿，避免覆盖新的修改");
                        cur.setPreviousAcceptedSnapshotJson(TailorWorkspace.snapshot(cur));
                        var change = new UpdateWrapper<UserResumeEntity>().eq("id",id);
                        writeVersionFile(cur,change,finalMarkdown);
                        userResumeMapper.update(null, change);
                    }
                    cur.setTitle(finalTitle);
                    if ("TAILORED".equals(cur.getResumeKind())) cur.setFileName(TailorWorkspace.downloadName(finalTitle));
                    cur.setSummaryText(finalSummary);
                    cur.setStructuredMarkdown(finalMarkdown);
                    cur.setRoleTagsJson(finalTagsJson);
                    cur.setParsedProfileJson(toJson(nextPayload));
                    cur.setUpdatedAt(nextAt);
                    userResumeMapper.updateById(cur);
                    return cur;
                }
        );
        log.info("已保存简历自由编辑内容: id={}, title={}, projects={}, mdLen={}",
                updated.getId(), updated.getTitle(),
                nextDraft.getProjects() != null ? nextDraft.getProjects().size() : 0,
                finalMarkdown.length());
        return buildDetailResult(updated, getCurrentProfileActiveResumeId());
    }

    TailorWorkspace versions() { return new TailorWorkspace(this, userResumeMapper); }

    <T> T inResumeWrite(java.util.function.Supplier<T> action) {
        return ScoringWriteLock.executeInWriteTransaction(transactionManager,this::primeResumeWriteLock,action);
    }

    void checkTrack(Long id) {
        if (id != null && (id <= 0 || (jobTrackMapper != null && jobTrackMapper.selectById(id)==null)))
            throw new IllegalArgumentException("所选求职方向已不存在");
    }

    // 每次换版先写入全新文件，事务提交后才淘汰上一份托管正文。回滚时旧文件从未被覆盖。
    void writeVersionFile(UserResumeEntity row, UpdateWrapper<UserResumeEntity> patch, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        String rel = row.getId()+"/version-"+java.util.UUID.randomUUID()+".md";
        Path root = resolveStorageDir();
        Path next = resolveSafePath(root,rel);
        String old = row.getRelativePath();
        try {
            Files.createDirectories(next.getParent());
            Files.write(next,bytes,java.nio.file.StandardOpenOption.CREATE_NEW);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("定稿文件写入失败",e);
        }
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCompletion(int status) {
                            try {
                                if (status == STATUS_ROLLED_BACK) Files.deleteIfExists(next);
                                if (status == STATUS_COMMITTED && old != null && old.startsWith(row.getId()+"/version-")
                                        && old.endsWith(".md") && !old.substring(old.indexOf('/')+1).contains("/")
                                        && !old.contains("\\")) Files.deleteIfExists(resolveSafePath(root,old));
                            } catch (IOException e) { log.warn("定稿临时文件未清理，简历编号 {}",row.getId()); }
                        }
                    });
        }
        row.setFileSize((long)bytes.length);
        row.setFileSha256(computeSha256Bytes(bytes));
        row.setRelativePath(rel);
        patch.set("relative_path",rel).set("file_size",row.getFileSize()).set("file_sha256",row.getFileSha256());
    }

    LocalDateTime resolveMarkdownUpdatedAtAfterImage(UserResumeEntity entity, LocalDateTime baseline) {
        LocalDateTime candidate = baseline != null ? baseline : currentTime();
        Optional<Path> imgOpt = resolveResumeImagePath(entity);
        if (imgOpt.isPresent()) {
            try {
                LocalDateTime imgAt = LocalDateTime.ofInstant(
                        Files.getLastModifiedTime(imgOpt.get()).toInstant(), ZoneId.systemDefault());
                if (!candidate.isAfter(imgAt)) {
                    return imgAt.plus(1, ChronoUnit.MILLIS);
                }
            } catch (IOException ignored) {
            }
        }
        return candidate;
    }

    /**
     * 将 AI 岗位定制 / 二次精修结果落盘为独立「岗位定制版」简历档案（不挤占 10 份母版配额）。
     */
    public ResumeDetailResult saveTailoredResume(Long parentResumeId, SaveTailoredResumeRequest req) throws IOException {
        return saveJobSuggestion(parentResumeId,req);
    }

    public ResumeDetailResult saveJobSuggestion(Long parentResumeId, SaveTailoredResumeRequest req) throws IOException {
        if (req == null) throw new IllegalArgumentException("缺少候选稿");
        if (req.getTailorReport()==null) {
            var source = parentResumeId==null ? null : requireResume(parentResumeId);
            var evidence = originalMaster(source);
            req.setTailorReport(ResumeModels.ResumeTailorWorkbenchDto.builder()
                    .sourceResumeId(parentResumeId).sourceResumeUpdatedAt(source==null?null:source.getUpdatedAt())
                    .evidenceResumeId(evidence==null?null:evidence.getId()).evidenceResumeUpdatedAt(evidence==null?null:evidence.getUpdatedAt())
                    .targetPlatform(req.getTargetPlatform()).targetJobId(req.getTargetJobId())
                    .targetTrackId(req.getTargetTrackId()).targetJobTitle(req.getTargetJobTitle())
                    .targetCompanyName(req.getTargetCompanyName()).generatedAt(currentTime()).build());
        }
        return versions().stage(parentResumeId,req);
    }

    public boolean importJobSuggestion(Long parentResumeId, SaveTailoredResumeRequest req) throws IOException {
        return inResumeWrite(() -> {
            var job = req.getTargetJobId();
            var track = req.getTargetTrackId();
            var platform = normalizeTailorPlatform(req.getTargetPlatform(),job);
            if (job==null || wasTailorDismissed(platform,job,track) || advisorWorkspace(platform,job,track)!=null) return false;
            try { saveJobSuggestion(parentResumeId,req); }
            catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            return true;
        });
    }

    /**
     * 将当前简历版本的 Markdown 正文直接渲染为高清排版长图并保存为该版本专属 Boss 图片简历。
     */
    public SyncBossImageResult renderMarkdownToBossImage(Long id) throws IOException {
        return renderMarkdownToBossImage(id, null);
    }

    /**
     * 将当前简历版本的 Markdown 正文直接渲染为高清排版长图；
     * 可选附带仅本次渲染在内存中生效的本机抬头联系方式（绝不落库覆盖脱敏正文，绝不外发给 AI）。
     */
    public SyncBossImageResult renderMarkdownToBossImage(Long id, ResumeModels.LocalContactHeaderDto contactHeader) throws IOException {
        return renderMarkdownToBossImage(id,contactHeader,null);
    }

    public SyncBossImageResult renderMarkdownToBossImage(Long id, ResumeModels.LocalContactHeaderDto contactHeader,
                                                          LocalDateTime expected) throws IOException {
        UserResumeEntity entity = requireResume(id);
        if (expected!=null) TailorWorkspace.checkVersion(entity,expected);
        if (!TailorWorkspace.accepted(entity)) throw new IllegalArgumentException("请先采纳定稿");
        String markdown = entity.getStructuredMarkdown() != null && !entity.getStructuredMarkdown().isBlank()
                ? entity.getStructuredMarkdown()
                : (entity.getSanitizedText() != null ? entity.getSanitizedText() : "");
        if (markdown.isBlank()) {
            throw new IllegalArgumentException("当前简历没有可渲染的正文内容，请先填写或识别简历正文");
        }

        HydratedLocalExport hydrated = hydrateMarkdownForLocalRender(markdown, contactHeader);
        BufferedImage rendered = renderMarkdownToImage(entity.getTitle(), hydrated.markdown(), hydrated.headerMetaItems());
        String chosenFormat = "png";
        byte[] encoded = encodeImage(rendered, "png", 1.0f);
        if (encoded.length > PNG_SWITCH_THRESHOLD_BYTES) {
            chosenFormat = "jpg";
            encoded = encodeImage(rendered, "jpg", 0.90f);
        }
        if (encoded.length > BossResumeImageService.MAX_FILE_SIZE) {
            encoded = encodeImage(rendered, "jpg", 0.78f);
        }

        Path storageDir = resolveStorageDir();
        Path resumeDir = resolveSafePath(storageDir, String.valueOf(entity.getId()));
        Files.createDirectories(resumeDir);
        Path tempImg = Files.createTempFile(resumeDir, "md-render-", ".tmp");
        UserResumeEntity updatedEntity;
        try {
            Files.write(tempImg, encoded);
            ScoringWriteLock.LOCK.lock();
            try {
                TailorWorkspace.checkVersion(requireResume(id),entity.getUpdatedAt());
                updatedEntity = replaceResumeImage(id,tempImg,chosenFormat);
            } finally {
                ScoringWriteLock.LOCK.unlock();
            }
        } finally {
            Files.deleteIfExists(tempImg);
        }

        Map<String, Object> metadata = Map.of(
                "exists", true,
                "fileName", "image." + chosenFormat,
                "size", encoded.length,
                "previewUrl", "/api/resumes/" + id + "/image"
        );
        ResumeSummaryDto summary = toSummaryDto(updatedEntity, getCurrentProfileActiveResumeId());
        log.info("已将 Markdown 正文渲染生成专属图片简历: resumeId={}, size={}x{}, format={}, bytes={}",
                id, rendered.getWidth(), rendered.getHeight(), chosenFormat, encoded.length);
        return new SyncBossImageResult(
                summary,
                metadata,
                1,
                1,
                rendered.getWidth(),
                rendered.getHeight(),
                chosenFormat,
                encoded.length,
                Collections.emptyList()
        );
    }

    /**
     * 将结构化画像与项目块一键重排为清晰规范的脱敏 Markdown 正文。
     */
    public static String buildStructuredMarkdownFromDraft(String title, ParsedResumeDraftDto draft) {
        return buildStructuredMarkdownFromDraft(title, draft, null);
    }

    /**
     * 将结构化画像与项目块重排为规范 Markdown 正文，并无损保留原正文中未被画像托管的章节（工作经历、实习经历、教育背景、荣誉证书等）。
     */
    public static String buildStructuredMarkdownFromDraft(String title, ParsedResumeDraftDto draft, String existingMarkdown) {
        StringBuilder sb = new StringBuilder();
        String heading = title != null && !title.isBlank() ? title.trim() : "个人简历";
        sb.append("# ").append(heading).append("\n\n");

        List<String> metaParts = new ArrayList<>();
        if (draft.getUserDegree() != null && !draft.getUserDegree().isBlank()) {
            metaParts.add("学历：" + draft.getUserDegree());
        }
        if (draft.getYearsOfExperience() != null) {
            metaParts.add("经验：" + draft.getYearsOfExperience() + " 年");
        }
        if (draft.getHomeCity() != null && !draft.getHomeCity().isBlank()) {
            metaParts.add("城市：" + draft.getHomeCity());
        }
        if (draft.getExpectedSalaryMinK() != null || draft.getExpectedSalaryMaxK() != null) {
            String minS = draft.getExpectedSalaryMinK() != null ? draft.getExpectedSalaryMinK() + "K" : "";
            String maxS = draft.getExpectedSalaryMaxK() != null ? draft.getExpectedSalaryMaxK() + "K" : "";
            metaParts.add("期望薪资：" + minS + (minS.isEmpty() || maxS.isEmpty() ? "" : "-") + maxS);
        }
        if (!metaParts.isEmpty()) {
            sb.append("> ").append(String.join(" | ", metaParts)).append("\n\n");
        }

        if (draft.getSummaryText() != null && !draft.getSummaryText().isBlank()) {
            sb.append("## 个人概要\n").append(draft.getSummaryText().trim()).append("\n\n");
        }

        boolean hasCore = draft.getCoreSkills() != null && !draft.getCoreSkills().isEmpty();
        boolean hasBonus = draft.getBonusSkills() != null && !draft.getBonusSkills().isEmpty();
        if (hasCore || hasBonus) {
            sb.append("## 核心技能\n");
            if (hasCore) {
                sb.append("- **核心技能**：").append(String.join("、", draft.getCoreSkills())).append("\n");
            }
            if (hasBonus) {
                sb.append("- **加分技能**：").append(String.join("、", draft.getBonusSkills())).append("\n");
            }
            sb.append("\n");
        }

        var blocks = new ResumeBlocks(Objects.toString(existingMarkdown,""));
        List<ParsedResumeProjectDto> projects = draft.getProjects()==null ? List.of() : draft.getProjects().stream()
                .filter(p -> p!=null && p.getName()!=null && !p.getName().isBlank())
                .filter(p -> !AiDeepAnalysisService.isLegacyBlankTemplateProject(p)).toList();
        String preservedSections = blocks.preserveForLayout(draft,projects);
        var cleanProjects = projects.stream().filter(p -> !ResumeBlocks.alreadyInText(preservedSections,p)).toList();
        boolean preservedHasWork = !preservedSections.isBlank()
                && (preservedSections.contains("## 工作经历") || preservedSections.contains("## 工作经验")
                || preservedSections.contains("## 实习经历") || preservedSections.contains("## 工作/实习经历"));

        if (!cleanProjects.isEmpty()) {
            sb.append(preservedHasWork ? "## 核心项目经历\n" : "## 核心项目与工作经历\n");
            for (ParsedResumeProjectDto p : cleanProjects) {
                String name = p.getName().trim();
                sb.append("### ").append(name);
                List<String> sub = new ArrayList<>();
                if (p.getRole() != null && !p.getRole().isBlank()) sub.add(p.getRole().trim());
                if (p.getPeriod() != null && !p.getPeriod().isBlank()) sub.add(p.getPeriod().trim());
                if (!sub.isEmpty()) {
                    sb.append("（").append(String.join(" · ", sub)).append("）");
                }
                sb.append("\n");
                if (p.getTechStack() != null && !p.getTechStack().isEmpty()) {
                    sb.append("- **关键词**：").append(String.join("、", p.getTechStack())).append("\n");
                }
                if (p.getHighlights() != null) {
                    for (String hl : p.getHighlights()) {
                        if (hl != null && !hl.isBlank()) {
                            sb.append("- ").append(hl.trim()).append("\n");
                        }
                    }
                }
                sb.append("\n");
            }
        }

        if (!preservedSections.isBlank()) {
            sb.append(preservedSections).append("\n");
        }
        return ResumeSanitizer.sanitizeForExternalAi(sb.toString().trim());
    }

    private static String requireMarkdownWithinLimit(String sanitizedMarkdown, String sceneLabel) {
        String text = sanitizedMarkdown != null ? sanitizedMarkdown : "";
        if (text.length() > ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN) {
            throw new IllegalArgumentException(sceneLabel + "正文超出 " + ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN
                    + " 字上限（当前 " + text.length() + " 字），为避免截断末尾工作经历或教育背景已取消保存，请先精简后再试");
        }
        return text;
    }

    public Long getCurrentProfileActiveResumeId() {
        if (profileMapper == null) {
            return null;
        }
        UserPreferenceProfileEntity profile = profileMapper.selectOne(
                new QueryWrapper<UserPreferenceProfileEntity>()
                        .eq("is_active", 1)
                        .orderByDesc("updated_at")
                        .last("LIMIT 1")
        );
        return profile != null ? profile.getActiveResumeId() : null;
    }

    /**
     * 获取当前求职偏好已关联的简历轻量摘要（供 GET /api/scoring/profile 附带返回）。
     */
    public ResumeSummaryDto getActiveResumeSummary(Long activeResumeId) {
        if (activeResumeId == null) {
            return null;
        }
        UserResumeEntity entity = userResumeMapper.selectById(activeResumeId);
        if (entity == null) {
            return null;
        }
        return toSummaryDto(entity, activeResumeId);
    }

    /**
     * 查询单份简历详情（含脱敏正文、分项脱敏统计、结构化草稿）。
     */
    public void requireClientVersion(Long id, LocalDateTime expected) {
        UserResumeEntity row = requireResume(id);
        if ("TAILORED".equals(row.getResumeKind()) || expected != null) TailorWorkspace.checkVersion(row,expected);
    }

    // 调用方已在同一事务中校验定制稿版本和职业资料 revision。
    void markAnswerSaved(Long id, ResumeModels.ResumeTailorWorkbenchDto dto, boolean pending) {
        var row = requireResume(id);
        var at = nextUpdatedAt(row.getUpdatedAt());
        dto.setExpectedTailoredUpdatedAt(at);
        userResumeMapper.update(null,new UpdateWrapper<UserResumeEntity>().eq("id",id)
                .set(pending?"pending_candidate_json":"tailor_report_json",toJson(dto)).set("updated_at",at));
    }

    public ResumeDetailResult changeTailored(Long id, String action, ResumeModels.VersionAction body) {
        return versions().change(id, action, body);
    }

    public <T> T withClientVersion(Long id, LocalDateTime expected, java.util.concurrent.Callable<T> action) throws Exception {
        ScoringWriteLock.LOCK.lock();
        try {
            requireClientVersion(id,expected);
            return action.call();
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public static LocalDateTime parseExpectedVersion(Object value) {
        if (value==null) return null;
        if (value instanceof String date && !date.isBlank()) {
            try { return LocalDateTime.parse(date); }
            catch (java.time.format.DateTimeParseException ignored) { /* 统一返回请求错误 */ }
        }
        throw new IllegalArgumentException("简历版本时间无效，请刷新后重试");
    }

    public List<Long> deleteChecked(List<Long> ids, Map<?,?> versions) {
        ScoringWriteLock.LOCK.lock();
        try {
            for (Long id : ids) {
                Object value = versions.get(id.toString());
                try { requireClientVersion(id,parseExpectedVersion(value)); }
                catch (NoSuchElementException missing) { throw new ResumeVersionConflictException(); }
            }
            return deleteResumesBatch(ids);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public ResumeDetailResult getResumeDetail(Long id) {
        UserResumeEntity entity = requireResume(id);
        return buildDetailResult(entity, getCurrentProfileActiveResumeId());
    }

    /**
     * 使用当前 AI 配置或本地规则重新解析已有简历原件（严禁修改 user_preference_profile）。
     */
    public UploadResumeResult reparseResume(Long id, boolean useAi) {
        return reparseResume(id, useAi, null, null);
    }

    public UploadResumeResult reparseResume(Long id, boolean useAi, String overrideText) {
        return reparseResume(id, useAi, overrideText, null);
    }

    public static final class ResumePreviewConflictException extends IllegalArgumentException {
        private ResumePreviewConflictException() {
            super("这份简历已在别处更新。请刷新后重新核对正文。");
        }
    }

    /**
     * 使用当前 AI 配置或本地规则重新解析已有简历；若传入 {@code overrideText}（用户在预览弹窗中核对/微调后的脱敏正文），
     * 会先二次脱敏再送入解析器，并同步覆盖持久化原文，防止已手动删改的隐私信息在后续重解析中重新出现。
     */
    public UploadResumeResult reparseResume(Long id, boolean useAi, String overrideText, String expectedUpdatedAt) {
        return reparseResume(id, useAi, overrideText, expectedUpdatedAt, false);
    }

    /**
     * 使用当前 AI 配置或本地规则重新解析已有简历；若传入 {@code overrideText}（用户在预览弹窗中核对/微调后的脱敏正文），
     * 会先二次脱敏再送入解析器，并同步覆盖持久化原文，防止已手动删改的隐私信息在后续重解析中重新出现。
     * 当 {@code preserveSummary} 为 {@code true}（例如原地替换母版原件后衔接脱敏预览确认 AI 整理）时，
     * 保留已有的非空自定义打招呼精炼简介及原件替换产生的配套图片告警。
     */
    public UploadResumeResult reparseResume(
            Long id,
            boolean useAi,
            String overrideText,
            String expectedUpdatedAt,
            boolean preserveSummary
    ) {
        UserResumeEntity existing = requireResume(id);
        if ("TAILORED".equals(existing.getResumeKind())) throw new IllegalArgumentException("请在来源母版重新识别");
        if (expectedUpdatedAt != null) {
            LocalDateTime expected;
            try {
                expected = LocalDateTime.parse(expectedUpdatedAt.trim().replace(' ', 'T'));
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("无法核对简历版本，请刷新后重新核对正文");
            }
            if (!expected.equals(existing.getUpdatedAt())) {
                throw new ResumePreviewConflictException();
            }
        }
        boolean hasOverride = overrideText != null;
        String sourceText = hasOverride
                ? overrideText.trim()
                : (existing.getRawText() != null ? existing.getRawText() : "");
        if (hasOverride && sourceText.length() > MAX_CONFIRMED_RESUME_CHARS) {
            throw new IllegalArgumentException("核对后的正文超过 20 万字，请缩短后再保存");
        }
        int effectiveChars = ResumeDocumentExtractor.countEffectiveChars(sourceText);
        boolean pdf = ResumeModels.EXT_PDF.equals(existing.getFileExt());
        if (sourceText.isBlank() || (hasOverride && effectiveChars < ResumeDocumentExtractor.MIN_USABLE_PDF_CHARS)
                || (!hasOverride && pdf && effectiveChars < ResumeDocumentExtractor.MIN_USABLE_PDF_CHARS)) {
            throw new IllegalArgumentException(hasOverride
                    ? "核对后的简历正文过短，请保留至少 10 个有效字符后再继续"
                    : "原件没有足够的文字可重新识别，已保留当前编辑内容");
        }

        ResumeSanitizer.SanitizeReport sanitizeReport = ResumeSanitizer.sanitizeResumeWithReport(sourceText);
        String confirmedSanitized = sanitizeReport.sanitizedText();
        var parseResult = parserService.parse(confirmedSanitized, useAi);
        ParsedResumeDraftDto draft = parseResult.draft();
        StoredParsePayload prevStored = parseStoredPayload(existing.getParsedProfileJson());
        List<String> warnings = new ArrayList<>(parseResult.warnings());
        if (preserveSummary && prevStored != null && prevStored.getWarnings() != null) {
            for (String prevWarn : prevStored.getWarnings()) {
                if (prevWarn != null && prevWarn.contains("配套图片简历") && !warnings.contains(prevWarn)) {
                    warnings.add(prevWarn);
                }
            }
        }
        if (pdf && effectiveChars < ResumeDocumentExtractor.MIN_EFFECTIVE_CHARS_FOR_TEXT_PDF) {
            warnings.add("PDF 提取到的文字较少，请核对识别结果是否完整");
        }
        if (!hasOverride && ResumeModels.PARSE_LOCAL_RULE.equals(parseResult.parseMode())
                && (draft.getProjects() == null || draft.getProjects().isEmpty())) {
            var existingProjects = extractStructuredProjects(existing);
            if (!existingProjects.isEmpty()) {
                draft.setProjects(existingProjects);
                warnings.add("本地规则未提取到项目，已保留原有项目");
            }
        }
        if (preserveSummary && existing.getSummaryText() != null && !existing.getSummaryText().isBlank()) {
            draft.setSummaryText(existing.getSummaryText());
        }

        StoredParsePayload payload = StoredParsePayload.builder()
                .draft(draft)
                .sanitizeSummary(sanitizeReport.summary())
                .manuallyEditedTitle(prevStored != null && prevStored.isManuallyEditedTitle())
                .manuallyEditedRoleTags(prevStored != null && prevStored.isManuallyEditedRoleTags())
                .parserVersion(ResumeParserService.CURRENT_PARSER_VERSION)
                .warnings(warnings)
                .build();
        String payloadJson = toJson(payload);
        int nextMaskedCount = hasOverride
                ? Math.max(existing.getMaskedCount() != null ? existing.getMaskedCount() : 0,
                        sanitizeReport.summary().getTotalMasked())
                : sanitizeReport.summary().getTotalMasked();

        UserResumeEntity updated = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeResumeWriteLock,
                () -> {
                    UserResumeEntity current = requireResume(id);
                    if (!Objects.equals(existing.getUpdatedAt(), current.getUpdatedAt())) {
                        if (expectedUpdatedAt != null) {
                            throw new ResumePreviewConflictException();
                        }
                        throw new IllegalArgumentException("识别期间简历已更新，已保留最新编辑。请刷新后再试");
                    }
                    LocalDateTime now = nextUpdatedAt(current.getUpdatedAt());
                    current.setParseMode(parseResult.parseMode());
                    current.setModelUsed(parseResult.modelUsed());
                    if (ResumeModels.EXTRACT_SCANNED_IMAGE_ONLY.equals(current.getExtractionStatus())
                            && (hasOverride || pdf)) {
                        current.setExtractionStatus(ResumeModels.EXTRACT_OK);
                    }
                    if (hasOverride) {
                        current.setRawText(confirmedSanitized);
                    }
                    current.setSanitizedText(confirmedSanitized);
                    current.setStructuredMarkdown(draft.getStructuredMarkdown());
                    current.setSummaryText(draft.getSummaryText());
                    current.setParsedProfileJson(payloadJson);
                    current.setMaskedCount(nextMaskedCount);
                    current.setUpdatedAt(now);
                    userResumeMapper.update(current, new UpdateWrapper<UserResumeEntity>()
                            .eq("id", current.getId())
                            .set(current.getModelUsed() == null, "model_used", null));
                    return current;
                }
        );

        offerCareerCandidates(updated, draft);
        Long activeResumeId = getCurrentProfileActiveResumeId();
        return new UploadResumeResult(
                toSummaryDto(updated, activeResumeId),
                null,
                false,
                updated.getExtractionStatus(),
                updated.getParseMode(),
                sanitizeReport.summary(),
                draft,
                confirmedSanitized,
                warnings,
                parseResult.aiFailed()
        );
    }

    /**
     * 删除简历记录及磁盘原件目录；若正被 active_resume_id 引用则仅置空该引用，严禁清空用户已保存的 resume_text。
     */
    public DeleteResumeResult deleteResume(Long id) {
        UserResumeEntity deleted = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeResumeWriteLock,
                () -> {
                    UserResumeEntity entity = requireResume(id);
                    if (ResumeModels.KIND_TAILORED.equalsIgnoreCase(entity.getResumeKind())
                            && !Integer.valueOf(0).equals(entity.getDefaultForJob()) && entity.getTargetJobId() != null && entity.getTargetJobId() > 0) {
                        userResumeMapper.dismissTailor(normalizeTailorPlatform(entity.getTargetPlatform(),entity.getTargetJobId()),
                                entity.getTargetJobId(), entity.getTargetTrackId());
                    }
                    userResumeMapper.deleteById(id);
                    if (profileMapper != null) {
                        // 显式只将 active_resume_id 置 NULL，绝不修改 resume_text、profile_input_hash 或其他偏好字段
                        profileMapper.update(null, new UpdateWrapper<UserPreferenceProfileEntity>()
                                .eq("active_resume_id", id)
                                .set("active_resume_id", null));
                    }
                    if (bossConfigMapper != null) {
                        bossConfigMapper.update(null, new UpdateWrapper<BossConfigEntity>()
                                .eq("default_resume_id", id)
                                .set("default_resume_id", null));
                    }
                    if (jobTrackMapper != null) {
                        jobTrackMapper.update(null, new UpdateWrapper<com.zeqi.application.scoring.entity.JobTrackEntity>()
                                .eq("resume_id", id)
                                .set("resume_id", null));
                    }
                    return entity;
                }
        );

        deleteResumeDirectoryQuietly(deleted.getId());
        Long remainingActiveId = getCurrentProfileActiveResumeId();
        log.info("已删除本地简历档案及原件目录: id={}, fileName={}", deleted.getId(), deleted.getFileName());
        return new DeleteResumeResult(deleted.getId(), remainingActiveId);
    }

    /**
     * 解析可读的本地简历原件路径供预览/下载接口流式返回。
     */
    public ResumeFileInfo resolveReadableFile(Long id) throws IOException {
        UserResumeEntity entity = requireResume(id);
        Path storageDir = resolveStorageDir();
        Path filePath = resolveSafePath(storageDir, entity.getRelativePath());
        if (!Files.isRegularFile(filePath) || !Files.isReadable(filePath)) {
            throw new NoSuchElementException("本地简历原件文件不存在或已被移走");
        }
        String contentType = resolveContentType(entity.getFileExt());
        return new ResumeFileInfo(filePath, entity.getFileName(), contentType, Files.size(filePath));
    }

    /**
     * R2：重命名简历版本显示名。
     */
    public ResumeSummaryDto renameResume(Long id, String newTitle) {
        return updateResumeMetadata(id, newTitle, null, null);
    }

    /**
     * 更新简历档案包的元数据：标题、该版本专属打招呼精炼简介、主攻方向标签（传 null 表示保持原值）。
     */
    public ResumeSummaryDto updateResumeMetadata(
            Long id,
            String newTitle,
            String newSummaryText,
            List<String> newRoleTags
    ) {
        final String cleanedTitle;
        if (newTitle != null) {
            String t = CONTROL_CHARS.matcher(newTitle).replaceAll("").trim();
            if (t.isEmpty()) {
                throw new IllegalArgumentException("简历版本名称不能为空");
            }
            cleanedTitle = t.length() > 60 ? t.substring(0, 60).trim() : t;
        } else {
            cleanedTitle = null;
        }

        final String cleanedSummary;
        if (newSummaryText != null) {
            String s = ResumeSanitizer.sanitizeForExternalAi(newSummaryText.trim());
            cleanedSummary = s.length() > 500 ? s.substring(0, 500).trim() : s;
        } else {
            cleanedSummary = null;
        }

        final String cleanedTagsJson;
        if (newRoleTags != null) {
            Set<String> dedup = new LinkedHashSet<>();
            for (String tag : newRoleTags) {
                if (tag == null) continue;
                String t = CONTROL_CHARS.matcher(tag).replaceAll("").trim();
                if (!t.isEmpty() && dedup.size() < 8) {
                    dedup.add(t.length() <= 24 ? t : t.substring(0, 24));
                }
            }
            cleanedTagsJson = toJson(new ArrayList<>(dedup));
        } else {
            cleanedTagsJson = null;
        }

        UserResumeEntity updated = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeResumeWriteLock,
                () -> {
                    UserResumeEntity entity = requireResume(id);
                    boolean titleChanged = cleanedTitle != null && !Objects.equals(cleanedTitle, entity.getTitle());
                    boolean summaryChanged = cleanedSummary != null && !Objects.equals(cleanedSummary, entity.getSummaryText());
                    boolean tagsChanged = cleanedTagsJson != null && !Objects.equals(cleanedTagsJson, entity.getRoleTagsJson());
                    if (cleanedTitle != null) entity.setTitle(cleanedTitle);
                    if (cleanedSummary != null) entity.setSummaryText(cleanedSummary);
                    if (cleanedTagsJson != null) entity.setRoleTagsJson(cleanedTagsJson);
                    if (titleChanged || summaryChanged || tagsChanged) {
                        StoredParsePayload payload = parseStoredPayload(entity.getParsedProfileJson());
                        if (payload == null) {
                            payload = StoredParsePayload.builder().build();
                        }
                        if (cleanedSummary != null && payload.getDraft() != null) {
                            payload.getDraft().setSummaryText(cleanedSummary);
                        }
                        if (titleChanged) payload.setManuallyEditedTitle(true);
                        if (summaryChanged) payload.setManuallyEditedProfile(true);
                        if (tagsChanged) payload.setManuallyEditedRoleTags(true);
                        entity.setParsedProfileJson(toJson(payload));
                    }
                    entity.setUpdatedAt(nextUpdatedAt(entity.getUpdatedAt()));
                    userResumeMapper.updateById(entity);
                    return entity;
                }
        );
        return toSummaryDto(updated, getCurrentProfileActiveResumeId());
    }

    /**
     * 为指定简历版本单独上传或替换专属图片简历（存储于 {resumeId}/image.{ext}，彻底解耦单图限制）。
     */
    public ResumeSummaryDto uploadResumeImage(Long id, MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的图片简历");
        }
        if (file.getSize() > BossResumeImageService.MAX_FILE_SIZE) {
            throw new IllegalArgumentException("图片大小不能超过 10MB");
        }
        UserResumeEntity existing = requireResume(id);
        Path storageDir = resolveStorageDir();
        Path resumeDir = resolveSafePath(storageDir, String.valueOf(existing.getId()));
        Files.createDirectories(resumeDir);
        Path tempFile = Files.createTempFile(resumeDir, "img-upload-", ".tmp");
        try {
            file.transferTo(tempFile);
            if (Files.size(tempFile) > BossResumeImageService.MAX_FILE_SIZE) {
                throw new IllegalArgumentException("图片大小不能超过 10MB");
            }
            String ext = detectValidatedImageExtension(tempFile);
            UserResumeEntity updated = replaceResumeImage(id, tempFile, ext);
            log.info("已为简历档案上传专属图片简历: resumeId={}", id);
            return toSummaryDto(updated, getCurrentProfileActiveResumeId());
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    /** 删除配套图片。仍与原件共用路径的旧版纯图档案可先替换附件。 */
    public ResumeSummaryDto deleteResumeImage(Long id) throws IOException {
        ScoringWriteLock.LOCK.lock();
        try {
            UserResumeEntity existing = requireResume(id);
            Path original = resolveSafePath(resolveStorageDir(), existing.getRelativePath());
            Path oldImage = resolveResumeImagePath(existing).orElse(null);
            if (original.equals(oldImage)) {
                throw new IllegalArgumentException("该旧版图片附件与原件共用文件，请先替换附件");
            }
            UserResumeEntity updated = ScoringWriteLock.executeInWriteTransaction(
                    transactionManager, this::primeResumeWriteLock, () -> {
                        UserResumeEntity current = requireResume(id);
                        LocalDateTime now = nextUpdatedAt(current.getUpdatedAt());
                        userResumeMapper.update(null, new UpdateWrapper<UserResumeEntity>()
                                .eq("id", id).set("image_relative_path", null).set("updated_at", now));
                        current.setImageRelativePath(null);
                        current.setUpdatedAt(now);
                        return current;
                    });
            deletePreviousImage(oldImage, original, null);
            return toSummaryDto(updated, getCurrentProfileActiveResumeId());
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /**
     * 读取指定简历版本的专属图片简历文件流供前端预览。
     */
    public ResumeFileInfo resolveReadableImage(Long id) throws IOException {
        UserResumeEntity entity = requireResume(id);
        Path imgPath = resolveResumeImagePath(entity)
                .orElseThrow(() -> new NoSuchElementException("该简历版本尚未配置图片简历"));
        String name = imgPath.getFileName().toString();
        String ext = extractLowerExtension(name);
        String contentType = switch (ext) {
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            default -> "image/jpeg";
        };
        return new ResumeFileInfo(imgPath, name, contentType, Files.size(imgPath));
    }

    public Optional<Path> resolveResumeImagePath(UserResumeEntity entity) {
        if (entity == null || entity.getImageRelativePath() == null || entity.getImageRelativePath().isBlank()) {
            return Optional.empty();
        }
        try {
            Path p = resolveSafePath(resolveStorageDir(), entity.getImageRelativePath());
            if (Files.isRegularFile(p) && Files.isReadable(p)) {
                return Optional.of(p);
            }
        } catch (Exception ignore) {
        }
        return Optional.empty();
    }

    public boolean isOutdatedResumeImage(UserResumeEntity row) {
        if (row == null || !"TAILORED".equals(row.getResumeKind())) return false;
        var own = resolveResumeImagePath(row);
        if (own.isEmpty()) return row.getParentResumeId()!=null
                && resolveResumeImagePath(userResumeMapper.selectById(row.getParentResumeId())).isPresent();
        return toSummaryDto(row,null).isImagePredatesSuggestion();
    }

    public List<ParsedResumeProjectDto> extractStructuredProjects(UserResumeEntity entity) {
        if (entity == null) return Collections.emptyList();
        StoredParsePayload payload = parseStoredPayload(entity.getParsedProfileJson());
        if (payload != null && payload.getDraft() != null && payload.getDraft().getProjects() != null) {
            return payload.getDraft().getProjects();
        }
        return Collections.emptyList();
    }

    /**
     * R2：切换当前活跃简历版本（仅更新 is_active 与 active_resume_id，绝不静默覆盖 resume_text 或改变 profile_input_hash）。
     */
    public ResumeDetailResult activateResume(Long id) {
        UserResumeEntity activated = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeResumeWriteLock,
                () -> {
                    UserResumeEntity entity = requireResume(id);
                    if ("TAILORED".equals(entity.getResumeKind())) throw new IllegalArgumentException("请选择母版作为默认简历");
                    userResumeMapper.update(null, new UpdateWrapper<UserResumeEntity>()
                            .ne("id", id)
                            .eq("is_active", 1)
                            .set("is_active", 0));
                    entity.setIsActive(1);
                    userResumeMapper.update(null, new UpdateWrapper<UserResumeEntity>()
                            .eq("id", id).set("is_active", 1));

                    if (profileMapper != null) {
                        UserPreferenceProfileEntity activeProfile = profileMapper.selectOne(
                                new QueryWrapper<UserPreferenceProfileEntity>()
                                        .eq("is_active", 1)
                                        .orderByDesc("id")
                                        .last("LIMIT 1")
                        );
                        if (activeProfile != null) {
                            profileMapper.update(null, new UpdateWrapper<UserPreferenceProfileEntity>()
                                    .eq("id", activeProfile.getId())
                                    .set("active_resume_id", id));
                        }
                    }
                    return entity;
                }
        );
        log.info("已切换当前活跃简历版本: id={}, title={}", activated.getId(), activated.getTitle());
        return buildDetailResult(activated, activated.getId());
    }

    /**
     * R2：将本地 PDF 简历一键渲染为高清长图并写入当前简历版本专属图片简历（同时兼容同步 BossResumeImageService）。
     */
    public SyncBossImageResult syncPdfToBossImage(Long id, Integer requestedMaxPages) throws IOException {
        UserResumeEntity entity = requireResume(id);
        if (!ResumeModels.EXT_PDF.equalsIgnoreCase(entity.getFileExt())) {
            throw new IllegalArgumentException("仅 PDF 简历支持一键渲染为 Boss 图片简历；请先将 Word/Markdown 导出为 PDF 后上传");
        }
        Path pdfPath = resolveSafePath(resolveStorageDir(), entity.getRelativePath());
        if (!Files.isRegularFile(pdfPath) || !Files.isReadable(pdfPath)) {
            throw new NoSuchElementException("本地 PDF 原件不存在或无法读取");
        }

        int maxPages = requestedMaxPages == null
                ? DEFAULT_RENDER_MAX_PAGES
                : Math.max(1, Math.min(DEFAULT_RENDER_MAX_PAGES, requestedMaxPages));

        List<BufferedImage> renderedList = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int totalPages;
        try (PDDocument doc = Loader.loadPDF(pdfPath.toFile())) {
            totalPages = doc.getNumberOfPages();
            if (totalPages <= 0) {
                throw new IllegalArgumentException("该 PDF 不包含可渲染页面");
            }
            int pagesToRender = Math.min(totalPages, maxPages);
            if (totalPages > pagesToRender) {
                warnings.add("简历共 " + totalPages + " 页，为保证 Boss 聊天清晰度已选取前 " + pagesToRender + " 页拼接");
            }
            PDFRenderer renderer = new PDFRenderer(doc);
            for (int pageIndex = 0; pageIndex < pagesToRender; pageIndex++) {
                renderedList.add(renderer.renderImageWithDPI(pageIndex, PDF_RENDER_DPI, ImageType.RGB));
            }
        }

        BufferedImage stitched = stitchPagesVertically(renderedList, PRIMARY_MAX_WIDTH_PX, PAGE_DIVIDER_PX);
        String chosenFormat = "png";
        byte[] encoded = encodeImage(stitched, "png", 1.0f);
        if (encoded.length > PNG_SWITCH_THRESHOLD_BYTES) {
            chosenFormat = "jpg";
            encoded = encodeImage(stitched, "jpg", 0.88f);
        }
        if (encoded.length > JPEG_DOWNSCALE_THRESHOLD_BYTES) {
            stitched = stitchPagesVertically(renderedList, FALLBACK_MAX_WIDTH_PX, PAGE_DIVIDER_PX);
            chosenFormat = "jpg";
            encoded = encodeImage(stitched, "jpg", 0.85f);
        }
        if (encoded.length > BossResumeImageService.MAX_FILE_SIZE) {
            encoded = encodeImage(stitched, "jpg", 0.72f);
        }

        // 1. 写入当前简历版本专属目录 {resumeId}/image.{format} 并落库 image_relative_path
        Path storageDir = resolveStorageDir();
        Path resumeDir = resolveSafePath(storageDir, String.valueOf(entity.getId()));
        Files.createDirectories(resumeDir);
        Path tempImg = Files.createTempFile(resumeDir, "render-", ".tmp");
        UserResumeEntity updatedEntity;
        try {
            Files.write(tempImg, encoded);
            updatedEntity = replaceResumeImage(id, tempImg, chosenFormat);
        } finally {
            Files.deleteIfExists(tempImg);
        }

        // 2. 向后兼容同步写入旧版 BossResumeImageService（若注入）
        Map<String, Object> metadata;
        if (bossResumeImageService != null) {
            bossResumeImageService.saveRenderedImage(encoded, chosenFormat);
            metadata = bossResumeImageService.getMetadata();
        } else {
            metadata = Map.of(
                    "exists", true,
                    "fileName", "image." + chosenFormat,
                    "size", encoded.length,
                    "previewUrl", "/api/resumes/" + id + "/image"
            );
        }

        ResumeSummaryDto summary = toSummaryDto(updatedEntity, getCurrentProfileActiveResumeId());
        log.info("已将本地 PDF 简历渲染生成专属图片简历并同步: resumeId={}, pages={}/{}, size={}x{}, format={}, bytes={}",
                id, renderedList.size(), totalPages, stitched.getWidth(), stitched.getHeight(), chosenFormat, encoded.length);
        return new SyncBossImageResult(
                summary,
                metadata,
                renderedList.size(),
                totalPages,
                stitched.getWidth(),
                stitched.getHeight(),
                chosenFormat,
                encoded.length,
                warnings
        );
    }

    /**
     * R3：读取当前关联简历版本的结构化项目块，供 Stage 3「一岗一策简历微调」精准锚定真实项目。
     */
    public ActiveResumeStructuredContext getActiveResumeStructuredContext(Long activeResumeId) {
        UserResumeEntity entity = null;
        if (activeResumeId != null && activeResumeId > 0) {
            entity = userResumeMapper.selectById(activeResumeId);
        }
        if (entity == null) {
            entity = userResumeMapper.selectOne(
                    new QueryWrapper<UserResumeEntity>()
                            .eq("is_active", 1)
                            .orderByDesc("updated_at", "id")
                            .last("LIMIT 1")
            );
        }
        if (entity == null) {
            return null;
        }
        StoredParsePayload payload = parseStoredPayload(entity.getParsedProfileJson());
        List<ParsedResumeProjectDto> projects = (payload != null
                && payload.getDraft() != null
                && payload.getDraft().getProjects() != null)
                ? payload.getDraft().getProjects()
                : Collections.emptyList();
        return new ActiveResumeStructuredContext(entity.getId(), entity.getTitle(), entity.getUpdatedAt(), projects);
    }

    record AiResumeSource(Long id, String title, String kind, String text, String fileHash,
                          LocalDateTime updatedAt, ParsedResumeDraftDto draft) {}

    /**
     * 解析全局默认母版简历 ID（供「跟随全局默认简历」的多方向 AI 研判、精修与一键填充统一复用）：
     * 优先级：活跃默认档案 active_resume_id(母版) > user_resume.is_active=1(母版) > （可选）最新有效母版兜底。
     */
    public Long resolveGlobalDefaultMasterResumeId(boolean fallbackToLatestMaster) {
        if (userResumeMapper == null) return null;
        Long activeProfileResumeId = getCurrentProfileActiveResumeId();
        if (activeProfileResumeId != null && activeProfileResumeId > 0) {
            UserResumeEntity linked = userResumeMapper.selectById(activeProfileResumeId);
            if (linked != null && !ResumeModels.KIND_TAILORED.equalsIgnoreCase(linked.getResumeKind())) {
                return linked.getId();
            }
        }
        List<UserResumeEntity> activeList = userResumeMapper.selectList(
                new QueryWrapper<UserResumeEntity>()
                        .eq("is_active", 1)
                        .orderByDesc("updated_at", "id")
        );
        if (activeList != null) {
            for (UserResumeEntity r : activeList) {
                if (r != null && !ResumeModels.KIND_TAILORED.equalsIgnoreCase(r.getResumeKind())) {
                    return r.getId();
                }
            }
        }
        if (!fallbackToLatestMaster) {
            return null;
        }
        List<UserResumeEntity> all = userResumeMapper.selectList(
                new QueryWrapper<UserResumeEntity>().orderByDesc("updated_at", "id")
        );
        if (all != null) {
            for (UserResumeEntity r : all) {
                if (r != null && !ResumeModels.KIND_TAILORED.equalsIgnoreCase(r.getResumeKind())) {
                    String txt = (r.getStructuredMarkdown() != null && !r.getStructuredMarkdown().isBlank())
                            ? r.getStructuredMarkdown() : r.getSanitizedText();
                    if (txt != null && !txt.isBlank()) {
                        return r.getId();
                    }
                }
            }
        }
        return null;
    }

    UserResumeEntity originalMaster(UserResumeEntity row) {
        var visited = new LinkedHashSet<Long>();
        while (row != null && "AI_OPTIMIZED".equals(row.getGeneratedOrigin())) {
            if (!visited.add(row.getId()) || row.getParentResumeId()==null) return null;
            row = userResumeMapper.selectById(row.getParentResumeId());
        }
        return row != null && !"TAILORED".equals(row.getResumeKind()) ? row : null;
    }

    public ResumeDetailResult evidenceForScoring(Long id) {
        var parent = originalMaster(requireResume(id));
        if (parent==null) throw new IllegalArgumentException("没有可核对的原始母版，请先选择原始简历");
        return getResumeDetail(parent.getId());
    }

    /** 草稿和追问也会更新记录时间，投递归因只跟随已采纳正文的版本。 */
    public static String deliveryRevisionTag(UserResumeEntity row) {
        if (row==null || row.getId()==null) return null;
        var payload=parseStoredPayload(row.getParsedProfileJson());
        var at=payload!=null && payload.getMarkdownUpdatedAt()!=null ? payload.getMarkdownUpdatedAt() : row.getUpdatedAt();
        return at==null ? null : row.getId()+"@"+at;
    }

    /** 方向探索等能力只能使用原始底稿。来源已删除时不回退到模型生成的文案。 */
    public String contextResumeText(Long resumeId) {
        if (resumeId==null) return "";
        var row=userResumeMapper.selectById(resumeId);
        if (row!=null && "TAILORED".equals(row.getResumeKind()))
            row=row.getParentResumeId()==null ? null : userResumeMapper.selectById(row.getParentResumeId());
        return originalText(originalMaster(row));
    }

    static String originalText(UserResumeEntity original) {
        if (original==null) return "";
        return com.zeqi.application.career.CareerPrivacy.resume(
                firstNonBlank(original.getStructuredMarkdown(),original.getSanitizedText()),original.getTitle());
    }

    AiResumeSource readAiResumeSource(Long resumeId) {
        if (resumeId == null || resumeId <= 0) return null;
        UserResumeEntity entity = userResumeMapper.selectById(resumeId);
        if (entity == null) return null;
        // 方向绑定优化母版后，研判仍只读原始证据，不让生成文案抬高评分。
        if ("AI_OPTIMIZED".equals(entity.getGeneratedOrigin())) {
            var parent = originalMaster(entity);
            if (parent == null) return new AiResumeSource(entity.getId(),entity.getTitle(),"MASTER","",null,entity.getUpdatedAt(),null);
            entity = parent;
        }
        StoredParsePayload payload = parseStoredPayload(entity.getParsedProfileJson());
        String text = entity.getStructuredMarkdown() != null && !entity.getStructuredMarkdown().isBlank()
                ? entity.getStructuredMarkdown() : entity.getSanitizedText();
        return new AiResumeSource(entity.getId(), entity.getTitle(), entity.getResumeKind(), text,
                entity.getFileSha256(), entity.getUpdatedAt(), payload != null ? payload.getDraft() : null);
    }

    boolean sourceVersionsMatch(ResumeModels.ResumeTailorWorkbenchDto dto) {
        if (dto.getSourceResumeId()==null) return dto.getEvidenceResumeId()==null;
        var source = userResumeMapper.selectById(dto.getSourceResumeId());
        if (source==null || "TAILORED".equals(source.getResumeKind())
                || !Objects.equals(source.getUpdatedAt(),dto.getSourceResumeUpdatedAt())) return false;
        if (dto.getEvidenceResumeId()==null) return !"AI_OPTIMIZED".equals(source.getGeneratedOrigin());
        var evidence = originalMaster(source);
        return evidence!=null && Objects.equals(evidence.getId(),dto.getEvidenceResumeId())
                && Objects.equals(evidence.getUpdatedAt(),dto.getEvidenceResumeUpdatedAt());
    }

    boolean matchesResumeVersion(Long resumeId, LocalDateTime updatedAt) {
        if (resumeId == null) return true;
        UserResumeEntity current = userResumeMapper.selectById(resumeId);
        return current != null && updatedAt != null && updatedAt.equals(current.getUpdatedAt());
    }

    static BufferedImage stitchPagesVertically(List<BufferedImage> pages, int maxWidthPx, int dividerPx) {
        List<BufferedImage> scaled = new ArrayList<>(pages.size());
        int canvasWidth = 1;
        int totalHeight = 0;
        for (int i = 0; i < pages.size(); i++) {
            BufferedImage src = pages.get(i);
            BufferedImage pageImg = src;
            if (src.getWidth() > maxWidthPx) {
                int targetW = maxWidthPx;
                int targetH = Math.max(1, (int) Math.round(src.getHeight() * (targetW / (double) src.getWidth())));
                BufferedImage resized = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = resized.createGraphics();
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, targetW, targetH);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.drawImage(src, 0, 0, targetW, targetH, null);
                g.dispose();
                pageImg = resized;
            }
            scaled.add(pageImg);
            canvasWidth = Math.max(canvasWidth, pageImg.getWidth());
            totalHeight += pageImg.getHeight();
            if (i < pages.size() - 1) {
                totalHeight += dividerPx;
            }
        }

        BufferedImage canvas = new BufferedImage(canvasWidth, Math.max(1, totalHeight), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, canvas.getWidth(), canvas.getHeight());
        Color dividerColor = new Color(0xE2, 0xE8, 0xF0);

        int y = 0;
        for (int i = 0; i < scaled.size(); i++) {
            BufferedImage img = scaled.get(i);
            int x = (canvasWidth - img.getWidth()) / 2;
            g.drawImage(img, x, y, null);
            y += img.getHeight();
            if (i < scaled.size() - 1) {
                g.setColor(dividerColor);
                g.fillRect(0, y, canvasWidth, dividerPx);
                y += dividerPx;
            }
        }
        g.dispose();
        return canvas;
    }

    private static byte[] encodeImage(BufferedImage img, String format, float quality) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if ("png".equalsIgnoreCase(format)) {
            ImageIO.write(img, "png", baos);
            return baos.toByteArray();
        }
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpg");
        if (!writers.hasNext()) {
            ImageIO.write(img, "jpg", baos);
            return baos.toByteArray();
        }
        ImageWriter writer = writers.next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
            }
            writer.write(null, new IIOImage(img, null, null), param);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }

    private UserResumeEntity requireResume(Long id) {
        if (id == null || id <= 0) {
            throw new NoSuchElementException("无效的简历档案 ID");
        }
        UserResumeEntity entity = userResumeMapper.selectById(id);
        if (entity == null) {
            throw new NoSuchElementException("未找到该简历档案（可能已被删除）");
        }
        return entity;
    }

    private UserResumeEntity findLatestBySha256(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return null;
        }
        return userResumeMapper.selectOne(
                new QueryWrapper<UserResumeEntity>()
                        .eq("file_sha256", sha256)
                        .orderByDesc("updated_at", "id")
                        .last("LIMIT 1")
        );
    }

    private boolean hasReadableSourceFile(UserResumeEntity entity) {
        if (entity == null || entity.getRelativePath() == null || entity.getRelativePath().isBlank()) {
            return false;
        }
        try {
            Path p = resolveSafePath(resolveStorageDir(), entity.getRelativePath());
            return Files.isRegularFile(p) && Files.isReadable(p);
        } catch (Exception e) {
            return false;
        }
    }

    private ResumeDetailResult buildDetailResult(UserResumeEntity entity, Long activeProfileResumeId) {
        StoredParsePayload payload = parseStoredPayload(entity.getParsedProfileJson());
        ParsedResumeDraftDto draft = payload != null && payload.getDraft() != null
                ? payload.getDraft()
                : ParsedResumeDraftDto.builder()
                        .structuredMarkdown(entity.getStructuredMarkdown() != null ? entity.getStructuredMarkdown() : "")
                        .summaryText(entity.getSummaryText() != null ? entity.getSummaryText() : "")
                        .build();
        SanitizeSummaryDto sanitizeSummary = payload != null && payload.getSanitizeSummary() != null
                ? payload.getSanitizeSummary()
                : ResumeSanitizer.sanitizeResumeWithReport(entity.getRawText() != null ? entity.getRawText() : "").summary();
        List<String> warnings = payload != null && payload.getWarnings() != null
                ? new ArrayList<>(payload.getWarnings())
                : new ArrayList<>();
        ResumeSummaryDto summaryDto = toSummaryDto(entity, activeProfileResumeId);
        summaryDto.setManuallyEditedText(payload != null && payload.isManuallyEditedText());
        summaryDto.setManuallyEditedProfile(payload != null && payload.isManuallyEditedProfile());
        enrichTailoredJobStatus(List.of(summaryDto));
        ResumeModels.ResumeTailorWorkbenchDto tailorReport = parseTailorReport(entity.getTailorReportJson());
        summaryDto.setPendingCandidate(TailorWorkspace.pending(entity));
        if (summaryDto.getPendingCandidate()!=null && careerMemory!=null)
            summaryDto.getPendingCandidate().setCareerRevision(careerMemory.workspaceRevision());
        if (tailorReport != null) {
            if (careerMemory!=null) tailorReport.setCareerRevision(careerMemory.workspaceRevision());
            tailorReport.setSavedResumeId(entity.getId());
            if (entity.getStructuredMarkdown()!=null) tailorReport.setTailoredMarkdown(entity.getStructuredMarkdown());
            if (entity.getSummaryText()!=null) tailorReport.setTailoredGreeting(entity.getSummaryText());
        }
        return new ResumeDetailResult(
                summaryDto,
                draft,
                entity.getSanitizedText() != null ? entity.getSanitizedText() : "",
                entity.getSummaryText() != null ? entity.getSummaryText()
                        : tailorReport != null ? Objects.toString(tailorReport.getTailoredGreeting(), "") : "",
                sanitizeSummary,
                warnings,
                tailorReport
        );
    }

    private static ResumeModels.ResumeTailorWorkbenchDto parseTailorReport(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, ResumeModels.ResumeTailorWorkbenchDto.class);
        } catch (Exception e) {
            return null;
        }
    }

    private ResumeSummaryDto toSummaryDto(UserResumeEntity entity, Long activeProfileResumeId) {
        boolean isActive = (activeProfileResumeId != null && Objects.equals(activeProfileResumeId, entity.getId()))
                || (activeProfileResumeId == null && Integer.valueOf(1).equals(entity.getIsActive()));
        Optional<Path> imgPathOpt = resolveResumeImagePath(entity);
        boolean hasImg = imgPathOpt.isPresent();
        Long imgSize = null;
        LocalDateTime imageUpdatedAt = null;
        if (hasImg) {
            try {
                imgSize = Files.size(imgPathOpt.get());
                imageUpdatedAt = LocalDateTime.ofInstant(Files.getLastModifiedTime(imgPathOpt.get()).toInstant(), ZoneId.systemDefault());
            } catch (IOException ignore) {}
        }
        List<String> roleTags = parseStringListJson(entity.getRoleTagsJson());
        List<ParsedResumeProjectDto> projects = extractStructuredProjects(entity);
        String kind = entity.getResumeKind() != null && !entity.getResumeKind().isBlank()
                ? entity.getResumeKind().trim().toUpperCase(Locale.ROOT)
                : ResumeModels.KIND_MASTER;
        boolean hasSrcFile = hasReadableSourceFile(entity);
        ResumeModels.ResumeTailorWorkbenchDto parsedReport = parseTailorReport(entity.getTailorReportJson());
        boolean hasReport = parsedReport != null;
        var shownReport = entity.getPendingCandidateJson() != null ? TailorWorkspace.pending(entity) : parsedReport;
        StoredParsePayload summaryPayload = parseStoredPayload(entity.getParsedProfileJson());
        LocalDateTime markdownUpdatedAt = summaryPayload != null ? summaryPayload.getMarkdownUpdatedAt() : null;
        boolean imagePredatesSuggestion = ResumeModels.KIND_TAILORED.equals(kind) && imageUpdatedAt != null && (
                (hasReport && parsedReport.getGeneratedAt() != null && imageUpdatedAt.isBefore(parsedReport.getGeneratedAt()))
                || (markdownUpdatedAt != null && imageUpdatedAt.isBefore(markdownUpdatedAt))
        );
        int rewriteCnt = shownReport != null && shownReport.getRewriteSuggestions() != null
                ? shownReport.getRewriteSuggestions().size()
                : 0;
        return ResumeSummaryDto.builder()
                .id(entity.getId())
                .title(entity.getTitle())
                .fileName(entity.getFileName())
                .fileExt(entity.getFileExt())
                .fileSize(entity.getFileSize())
                .pageCount(entity.getPageCount())
                .fileSha256(entity.getFileSha256())
                .extractionStatus(entity.getExtractionStatus())
                .parseMode(entity.getParseMode())
                .modelUsed(entity.getModelUsed())
                .maskedCount(entity.getMaskedCount() != null ? entity.getMaskedCount() : 0)
                .active(isActive)
                .rawTextLength(entity.getRawText() != null ? entity.getRawText().length() : 0)
                .sanitizedTextLength(entity.getSanitizedText() != null ? entity.getSanitizedText().length() : 0)
                .structuredMarkdownLength(entity.getStructuredMarkdown() != null ? entity.getStructuredMarkdown().length() : 0)
                .fileUrl("/api/resumes/" + entity.getId() + "/file")
                .hasSourceFile(hasSrcFile)
                .hasImageResume(hasImg)
                .imageUrl(hasImg ? "/api/resumes/" + entity.getId() + "/image" : null)
                .imageSize(imgSize)
                .imagePredatesSuggestion(imagePredatesSuggestion)
                .summaryText(entity.getSummaryText())
                .roleTags(roleTags)
                .projectCount(projects.size())
                .resumeKind(kind)
                .parentResumeId(entity.getParentResumeId())
                .targetPlatform(entity.getTargetPlatform())
                .platformSyncSource(detectPlatformSyncSource(entity))
                .targetJobId(entity.getTargetJobId())
                .targetTrackId(entity.getTargetTrackId())
                .targetJobTitle(entity.getTargetJobTitle())
                .targetCompanyName(entity.getTargetCompanyName())
                .hasTailorReport(hasReport || entity.getPendingCandidateJson()!=null)
                .hasPendingCandidate(entity.getPendingCandidateJson()!=null)
                .hasAccepted(TailorWorkspace.accepted(entity))
                .defaultForJob(!Integer.valueOf(0).equals(entity.getDefaultForJob()))
                .canRollback(entity.getPreviousAcceptedSnapshotJson()!=null)
                .generatedOrigin(entity.getGeneratedOrigin())
                .copyOfResumeId(entity.getCopyOfResumeId())
                .tailorMode("TAILORED".equals(kind) ? TailorWorkspace.modeOf(entity) : null)
                .tailorStale(shownReport != null && isSavedSuggestionStale(entity, shownReport))
                .rewriteCount(rewriteCnt)
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .manuallyEditedText(summaryPayload != null && summaryPayload.isManuallyEditedText())
                .manuallyEditedProfile(summaryPayload != null && summaryPayload.isManuallyEditedProfile())
                .build();
    }

    private boolean isSavedSuggestionStale(UserResumeEntity entity, ResumeModels.ResumeTailorWorkbenchDto report) {
        if (report.getEvidenceResumeId()!=null && !sourceVersionsMatch(report)) return true;
        if (report.getSourceResumeId() != null && report.getEvidenceResumeId()==null) {
            UserResumeEntity source = userResumeMapper.selectById(report.getSourceResumeId());
            if (source == null || "AI_OPTIMIZED".equals(source.getGeneratedOrigin())) return true;
            if (report.getSourceResumeUpdatedAt() != null) {
                if (!report.getSourceResumeUpdatedAt().equals(source.getUpdatedAt())) return true;
            } else if (report.getGeneratedAt() != null && source.getUpdatedAt() != null
                    && source.getUpdatedAt().isAfter(report.getGeneratedAt())) {
                return true;
            }
        }
        if (entity.getTargetJobId() == null) return false;
        BossJobDataEntity job = loadBoundJobQuietly(ScoringModels.normalizePlatform(entity.getTargetPlatform()), entity.getTargetJobId());
        return job == null || (report.getSourceJobInputHash() != null
                && !AiDeepAnalysisService.resumeTailorJobInputHash(job).equals(report.getSourceJobInputHash()));
    }

    private static List<String> normalizeRoleTags(List<String> raw) {
        if (raw == null) return new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();
        for (String tag : raw) {
            if (tag == null) continue;
            String t = CONTROL_CHARS.matcher(tag).replaceAll("").trim();
            if (!t.isEmpty() && dedup.size() < 8) {
                dedup.add(t.length() <= 24 ? t : t.substring(0, 24));
            }
        }
        return new ArrayList<>(dedup);
    }

    private static List<String> normalizeStringTags(List<String> raw, int maxCount, int maxLen) {
        if (raw == null) return new ArrayList<>();
        Map<String, String> dedup = new LinkedHashMap<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) continue;
            for (String part : PreferenceProfileService.TAG_SPLIT_PATTERN.split(item)) {
                String s = ResumeSanitizer.sanitizeField(CONTROL_CHARS.matcher(part).replaceAll("").trim());
                if (!s.isEmpty() && !s.contains("[已脱敏") && dedup.size() < maxCount) {
                    String clipped = s.length() <= maxLen ? s : s.substring(0, maxLen);
                    dedup.putIfAbsent(clipped.toLowerCase(Locale.ROOT), clipped);
                }
            }
        }
        return new ArrayList<>(dedup.values());
    }

    private static ParsedResumeDraftDto normalizeUserDraft(ParsedResumeDraftDto in, String fallbackMd) {
        String degree = in.getUserDegree() != null ? in.getUserDegree().trim() : "";
        if (!ResumeParserService.ALLOWED_DEGREES.contains(degree)) {
            degree = "";
        }
        Integer years = in.getYearsOfExperience();
        if (years != null && (years < 0 || years > 50)) {
            years = Math.max(0, Math.min(50, years));
        }
        List<String> levels = new ArrayList<>();
        if (in.getSuggestedTargetLevels() != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (String lv : in.getSuggestedTargetLevels()) {
                if (lv == null) continue;
                String norm = lv.trim().toUpperCase(Locale.ROOT);
                if (ResumeParserService.ALLOWED_TARGET_LEVELS.contains(norm) && seen.add(norm)) {
                    levels.add(norm);
                }
            }
        }
        List<ParsedResumeProjectDto> cleanProjects = new ArrayList<>();
        if (in.getProjects() != null) {
            for (ParsedResumeProjectDto p : in.getProjects()) {
                if (p == null || cleanProjects.size() >= 15) continue;
                String name = ResumeSanitizer.sanitizeField(p.getName()).trim();
                if (name.isEmpty()) continue;
                String period = truncateLen(ResumeSanitizer.sanitizeField(p.getPeriod()).trim(), 48);
                String role = truncateLen(ResumeSanitizer.sanitizeField(p.getRole()).trim(), 60);
                List<String> tech = normalizeStringTags(p.getTechStack(), 12, 32);
                List<String> hls = new ArrayList<>();
                if (p.getHighlights() != null) {
                    for (String hl : p.getHighlights()) {
                        if (hl == null) continue;
                        String cleanHl = ResumeSanitizer.sanitizeField(hl.trim());
                        if (!cleanHl.isEmpty() && hls.size() < 12) {
                            hls.add(truncateLen(cleanHl, 320));
                        }
                    }
                }
                cleanProjects.add(ParsedResumeProjectDto.builder()
                        .name(truncateLen(name, 80))
                        .period(period)
                        .role(role)
                        .techStack(tech)
                        .highlights(hls)
                        .build());
            }
        }
        String city = in.getHomeCity() != null ? truncateLen(in.getHomeCity().trim(), 24) : "";
        Integer minK = in.getExpectedSalaryMinK();
        Integer maxK = in.getExpectedSalaryMaxK();
        if (minK != null && minK <= 0) minK = null;
        if (maxK != null && maxK <= 0) maxK = null;
        if (minK != null && maxK != null && minK > maxK) {
            int tmp = minK;
            minK = maxK;
            maxK = tmp;
        }
        return ParsedResumeDraftDto.builder()
                .userDegree(degree)
                .yearsOfExperience(years)
                .suggestedTargetLevels(levels)
                .suggestedTargetRoles(normalizeStringTags(in.getSuggestedTargetRoles(), 10, 32))
                .coreSkills(normalizeStringTags(in.getCoreSkills(), 24, 32))
                .bonusSkills(normalizeStringTags(in.getBonusSkills(), 24, 32))
                .homeCity(city)
                .expectedSalaryMinK(minK)
                .expectedSalaryMaxK(maxK)
                .summaryText(in.getSummaryText() != null ? truncateLen(ResumeSanitizer.sanitizeForExternalAi(in.getSummaryText().trim()), 500) : "")
                .structuredMarkdown(in.getStructuredMarkdown() != null ? in.getStructuredMarkdown() : (fallbackMd != null ? fallbackMd : ""))
                .projects(cleanProjects)
                .build();
    }

    private static ParsedResumeDraftDto copyDraftWithMarkdown(ParsedResumeDraftDto src, String md, String summary) {
        return ParsedResumeDraftDto.builder()
                .userDegree(src.getUserDegree())
                .yearsOfExperience(src.getYearsOfExperience())
                .suggestedTargetLevels(src.getSuggestedTargetLevels() != null ? new ArrayList<>(src.getSuggestedTargetLevels()) : new ArrayList<>())
                .suggestedTargetRoles(src.getSuggestedTargetRoles() != null ? new ArrayList<>(src.getSuggestedTargetRoles()) : new ArrayList<>())
                .coreSkills(src.getCoreSkills() != null ? new ArrayList<>(src.getCoreSkills()) : new ArrayList<>())
                .bonusSkills(src.getBonusSkills() != null ? new ArrayList<>(src.getBonusSkills()) : new ArrayList<>())
                .homeCity(src.getHomeCity())
                .expectedSalaryMinK(src.getExpectedSalaryMinK())
                .expectedSalaryMaxK(src.getExpectedSalaryMaxK())
                .summaryText(summary)
                .structuredMarkdown(md)
                .projects(src.getProjects() != null ? new ArrayList<>(src.getProjects()) : new ArrayList<>())
                .build();
    }

    private static String truncateLen(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen).trim();
    }

    private static String computeSha256Bytes(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 摘要算法", e);
        }
    }

    public record HydratedLocalExport(String markdown, List<String> headerMetaItems) {}

    private static final Pattern LEGACY_CONTACT_PROMPT_PATTERN = Pattern.compile(
            "(?:\\s*\\|\\s*)?联系方式\\s*[:：]\\s*\\[投递前请补回[^\\]]*\\](?:\\s*\\|\\s*)?"
    );
    private static final Pattern WECHAT_MASK_WITH_QQ_GUARD = Pattern.compile(
            "(?i)(qq(?:\\s*(?:账号|号|id))?(?:\\s*[:：=]\\s*|\\s+))?\\[已脱敏(?:即时通讯账号|微信)\\]"
    );

    /**
     * 仅在本地渲染图片简历的内存中还原脱敏占位符并提取抬头联系项（与前端 tailored-resume-print.ts 口径完全对齐，绝不回写数据库）。
     */
    public static HydratedLocalExport hydrateMarkdownForLocalRender(
            String markdown,
            ResumeModels.LocalContactHeaderDto contact
    ) {
        String text = markdown == null ? "" : markdown.replace("\r\n", "\n").replace('\r', '\n');
        if (contact == null || !contact.hasAny()) {
            return new HydratedLocalExport(stripLegacyContactPrompt(text), Collections.emptyList());
        }
        String name = trimLimited(contact.getName(), 30);
        String phone = trimLimited(contact.getPhone(), 30);
        String email = trimLimited(contact.getEmail(), 60);
        String wechat = trimLimited(contact.getWechat(), 40);
        String city = trimLimited(contact.getCity(), 30);

        boolean replacedName = false;
        boolean replacedPhone = false;
        boolean replacedEmail = false;
        boolean replacedWechat = false;

        if (!name.isEmpty() && text.contains("[已脱敏姓名]")) {
            text = text.replace("[已脱敏姓名]", name);
            replacedName = true;
        }
        if (!phone.isEmpty() && Pattern.compile("\\[已脱敏(?:手机号|手机|电话)\\]").matcher(text).find()) {
            text = text.replaceAll("\\[已脱敏(?:手机号|手机|电话)\\]", Matcher.quoteReplacement(phone));
            replacedPhone = true;
        }
        if (!email.isEmpty() && text.contains("[已脱敏邮箱]")) {
            text = text.replace("[已脱敏邮箱]", email);
            replacedEmail = true;
        }
        if (!wechat.isEmpty()) {
            Matcher m = WECHAT_MASK_WITH_QQ_GUARD.matcher(text);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                if (m.group(1) != null) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                } else {
                    replacedWechat = true;
                    m.appendReplacement(sb, Matcher.quoteReplacement(wechat));
                }
            }
            m.appendTail(sb);
            text = sb.toString();
        }

        text = stripLegacyContactPrompt(text);

        String[] lines = text.split("\n");
        StringBuilder headerZone = new StringBuilder();
        for (int i = 0; i < Math.min(8, lines.length); i++) {
            headerZone.append(lines[i]).append('\n');
        }
        String headerZoneStr = headerZone.toString();

        List<String> headerMetaItems = new ArrayList<>();
        if (!name.isEmpty() && !replacedName && !headerZoneStr.contains(name)) {
            headerMetaItems.add(name);
        }
        if (!phone.isEmpty() && !replacedPhone && !text.contains(phone)) {
            headerMetaItems.add("电话：" + phone);
        }
        if (!email.isEmpty() && !replacedEmail && !text.contains(email)) {
            headerMetaItems.add("邮箱：" + email);
        }
        if (!wechat.isEmpty() && !replacedWechat && !text.contains(wechat)) {
            headerMetaItems.add("微信：" + wechat);
        }
        if (!city.isEmpty() && !headerZoneStr.contains(city)) {
            headerMetaItems.add("城市：" + city);
        }
        return new HydratedLocalExport(text, headerMetaItems);
    }

    private static String stripLegacyContactPrompt(String text) {
        if (text == null || !text.contains("投递前请补回")) return text == null ? "" : text;
        String[] lines = text.split("\n", -1);
        List<String> out = new ArrayList<>(lines.length);
        for (String line : lines) {
            if (!line.contains("投递前请补回")) {
                out.add(line);
                continue;
            }
            String cleaned = LEGACY_CONTACT_PROMPT_PATTERN.matcher(line).replaceAll(" | ");
            cleaned = cleaned.replaceAll("^(>\\s*)\\|\\s*", "$1")
                    .replaceAll("\\s*\\|\\s*$", "")
                    .replaceAll("\\s*\\|\\s*\\|\\s*", " | ")
                    .trim();
            if (!cleaned.isEmpty() && !cleaned.equals(">")) {
                out.add(cleaned);
            }
        }
        return String.join("\n", out);
    }

    private static String trimLimited(String raw, int maxLen) {
        if (raw == null) return "";
        String cleaned = CONTROL_CHARS.matcher(raw).replaceAll("").trim();
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen).trim();
    }

    /**
     * 使用 Java2D 将 Markdown 简历渲染为高清 A4 比例长图（支持中文自动换行与简洁视觉层级）。
     */
    static BufferedImage renderMarkdownToImage(String fallbackTitle, String markdown) {
        return renderMarkdownToImage(fallbackTitle, markdown, Collections.emptyList());
    }

    static BufferedImage renderMarkdownToImage(String fallbackTitle, String markdown, List<String> headerMetaItems) {
        final int width = 1120;
        final int marginX = 68;
        final int contentWidth = width - marginX * 2;
        final String fontFamily = pickCjkFontFamily();

        Font h1Font = new Font(fontFamily, Font.BOLD, 30);
        Font h2Font = new Font(fontFamily, Font.BOLD, 21);
        Font h3Font = new Font(fontFamily, Font.BOLD, 17);
        Font bodyFont = new Font(fontFamily, Font.PLAIN, 16);
        Font quoteFont = new Font(fontFamily, Font.PLAIN, 15);
        Font contactFont = new Font(fontFamily, Font.PLAIN, 15);
        Font footerFont = new Font(fontFamily, Font.PLAIN, 12);

        String normalized = markdown.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (!normalized.startsWith("# ") && fallbackTitle != null && !fallbackTitle.isBlank()) {
            normalized = "# " + fallbackTitle.trim() + "\n\n" + normalized;
        }
        String[] rawLines = normalized.split("\n");
        String contactBarText = headerMetaItems != null && !headerMetaItems.isEmpty()
                ? String.join("  ·  ", headerMetaItems)
                : "";
        boolean hasH1Line = false;
        for (String rawLine : rawLines) {
            if (rawLine.trim().startsWith("# ")) {
                hasH1Line = true;
                break;
            }
        }
        boolean injectedContactBar = false;

        BufferedImage probe = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        Graphics2D pg = probe.createGraphics();
        pg.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        record DrawOp(String kind, String text, int y, int height) {}
        List<DrawOp> ops = new ArrayList<>();
        int cursorY = 54;
        final int maxCanvasHeight = 5600;

        if (!contactBarText.isEmpty() && !hasH1Line) {
            FontMetrics cfm = pg.getFontMetrics(contactFont);
            List<String> wrappedContact = wrapText(contactBarText, cfm, contentWidth);
            for (String cw : wrappedContact) {
                ops.add(new DrawOp("CONTACT_BAR", cw, cursorY, 26));
                cursorY += 26;
            }
            ops.add(new DrawOp("H1_LINE", "", cursorY + 2, 10));
            cursorY += 18;
            injectedContactBar = true;
        }

        for (String rawLine : rawLines) {
            if (cursorY >= maxCanvasHeight - 120) {
                break;
            }
            String line = rawLine.trim();
            if (line.isEmpty()) {
                cursorY += 10;
                continue;
            }
            if (line.matches("^---+$")) {
                ops.add(new DrawOp("HR", "", cursorY + 8, 16));
                cursorY += 20;
                continue;
            }
            if (line.startsWith("# ")) {
                String text = stripInlineMd(line.substring(2).trim());
                FontMetrics fm = pg.getFontMetrics(h1Font);
                List<String> wrapped = wrapText(text, fm, contentWidth);
                for (String w : wrapped) {
                    ops.add(new DrawOp("H1", w, cursorY, 40));
                    cursorY += 40;
                }
                if (!contactBarText.isEmpty() && !injectedContactBar) {
                    FontMetrics cfm = pg.getFontMetrics(contactFont);
                    List<String> wrappedContact = wrapText(contactBarText, cfm, contentWidth);
                    for (String cw : wrappedContact) {
                        ops.add(new DrawOp("CONTACT_BAR", cw, cursorY, 26));
                        cursorY += 26;
                    }
                    cursorY += 4;
                    injectedContactBar = true;
                }
                ops.add(new DrawOp("H1_LINE", "", cursorY + 2, 10));
                cursorY += 18;
                continue;
            }
            if (line.startsWith("## ")) {
                cursorY += 12;
                String text = stripInlineMd(line.substring(3).trim());
                FontMetrics fm = pg.getFontMetrics(h2Font);
                List<String> wrapped = wrapText(text, fm, contentWidth - 16);
                for (int i = 0; i < wrapped.size(); i++) {
                    ops.add(new DrawOp(i == 0 ? "H2_START" : "H2_CONT", wrapped.get(i), cursorY, 32));
                    cursorY += 32;
                }
                ops.add(new DrawOp("H2_LINE", "", cursorY + 2, 8));
                cursorY += 14;
                continue;
            }
            if (line.startsWith("### ")) {
                cursorY += 6;
                String text = stripInlineMd(line.substring(4).trim());
                FontMetrics fm = pg.getFontMetrics(h3Font);
                List<String> wrapped = wrapText(text, fm, contentWidth);
                for (String w : wrapped) {
                    ops.add(new DrawOp("H3", w, cursorY, 28));
                    cursorY += 28;
                }
                cursorY += 4;
                continue;
            }
            if (line.startsWith("> ")) {
                String text = stripInlineMd(line.substring(2).trim());
                FontMetrics fm = pg.getFontMetrics(quoteFont);
                List<String> wrapped = wrapText(text, fm, contentWidth - 28);
                int blockH = wrapped.size() * 25 + 16;
                ops.add(new DrawOp("QUOTE_BG", "", cursorY, blockH));
                int qy = cursorY + 8;
                for (String w : wrapped) {
                    ops.add(new DrawOp("QUOTE_TEXT", w, qy, 25));
                    qy += 25;
                }
                cursorY += blockH + 10;
                continue;
            }
            if (line.matches("^[-*•]\\s+.*")) {
                String text = stripInlineMd(line.replaceFirst("^[-*•]\\s+", "").trim());
                FontMetrics fm = pg.getFontMetrics(bodyFont);
                List<String> wrapped = wrapText(text, fm, contentWidth - 24);
                for (int i = 0; i < wrapped.size(); i++) {
                    ops.add(new DrawOp(i == 0 ? "BULLET_FIRST" : "BULLET_CONT", wrapped.get(i), cursorY, 27));
                    cursorY += 27;
                }
                cursorY += 3;
                continue;
            }
            String text = stripInlineMd(line);
            FontMetrics fm = pg.getFontMetrics(bodyFont);
            List<String> wrapped = wrapText(text, fm, contentWidth);
            for (String w : wrapped) {
                ops.add(new DrawOp("BODY", w, cursorY, 27));
                cursorY += 27;
            }
            cursorY += 5;
        }
        pg.dispose();

        int finalHeight = Math.max(760, Math.min(maxCanvasHeight, cursorY + 72));
        BufferedImage canvas = new BufferedImage(width, finalHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);

        g.setColor(Color.WHITE);
        g.fillRect(0, 0, width, finalHeight);
        // 顶部青绿装饰条
        g.setColor(new Color(0x0D, 0x94, 0x88));
        g.fillRect(0, 0, width, 10);

        Color slate900 = new Color(0x0F, 0x17, 0x2A);
        Color slate700 = new Color(0x33, 0x41, 0x55);
        Color slate500 = new Color(0x64, 0x74, 0x8B);
        Color teal700 = new Color(0x0F, 0x76, 0x6E);
        Color teal500 = new Color(0x14, 0xB8, 0xA6);
        Color divider = new Color(0xE2, 0xE8, 0xF0);
        Color quoteBg = new Color(0xF1, 0xF5, 0xF9);

        for (DrawOp op : ops) {
            switch (op.kind()) {
                case "H1" -> {
                    g.setFont(h1Font);
                    g.setColor(slate900);
                    g.drawString(op.text(), marginX, op.y() + 28);
                }
                case "CONTACT_BAR" -> {
                    g.setFont(contactFont);
                    g.setColor(slate500);
                    g.drawString(op.text(), marginX, op.y() + 19);
                }
                case "H1_LINE" -> {
                    g.setColor(teal500);
                    g.fillRect(marginX, op.y(), 96, 3);
                    g.setColor(divider);
                    g.fillRect(marginX + 96, op.y() + 1, contentWidth - 96, 1);
                }
                case "H2_START" -> {
                    g.setColor(teal500);
                    g.fillRoundRect(marginX, op.y() + 5, 5, 22, 3, 3);
                    g.setFont(h2Font);
                    g.setColor(teal700);
                    g.drawString(op.text(), marginX + 14, op.y() + 23);
                }
                case "H2_CONT" -> {
                    g.setFont(h2Font);
                    g.setColor(teal700);
                    g.drawString(op.text(), marginX + 14, op.y() + 23);
                }
                case "H2_LINE" -> {
                    g.setColor(divider);
                    g.fillRect(marginX, op.y(), contentWidth, 1);
                }
                case "H3" -> {
                    g.setFont(h3Font);
                    g.setColor(slate900);
                    g.drawString(op.text(), marginX, op.y() + 20);
                }
                case "QUOTE_BG" -> {
                    g.setColor(quoteBg);
                    g.fillRoundRect(marginX, op.y(), contentWidth, op.height(), 10, 10);
                    g.setColor(teal500);
                    g.fillRect(marginX, op.y(), 4, op.height());
                }
                case "QUOTE_TEXT" -> {
                    g.setFont(quoteFont);
                    g.setColor(slate700);
                    g.drawString(op.text(), marginX + 16, op.y() + 18);
                }
                case "BULLET_FIRST" -> {
                    g.setColor(teal500);
                    g.fillOval(marginX + 5, op.y() + 11, 6, 6);
                    g.setFont(bodyFont);
                    g.setColor(slate700);
                    g.drawString(op.text(), marginX + 22, op.y() + 20);
                }
                case "BULLET_CONT" -> {
                    g.setFont(bodyFont);
                    g.setColor(slate700);
                    g.drawString(op.text(), marginX + 22, op.y() + 20);
                }
                case "HR" -> {
                    g.setColor(divider);
                    g.fillRect(marginX, op.y(), contentWidth, 1);
                }
                default -> {
                    g.setFont(bodyFont);
                    g.setColor(slate700);
                    g.drawString(op.text(), marginX, op.y() + 20);
                }
            }
        }

        // 页脚
        g.setColor(divider);
        g.fillRect(marginX, finalHeight - 44, contentWidth, 1);
        g.setFont(footerFont);
        g.setColor(slate500);
        g.drawString("择栖 ZeQi · 简历中心排版渲染", marginX, finalHeight - 22);
        g.dispose();
        return canvas;
    }

    private static String pickCjkFontFamily() {
        try {
            Set<String> available = Set.of(
                    GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()
            );
            for (String candidate : List.of(
                    "Microsoft YaHei", "Microsoft YaHei UI", "PingFang SC",
                    "Hiragino Sans GB", "Noto Sans CJK SC", "Source Han Sans SC", "SimHei"
            )) {
                if (available.contains(candidate)) {
                    return candidate;
                }
            }
        } catch (Throwable ignore) {
        }
        return Font.SANS_SERIF;
    }

    private static String stripInlineMd(String s) {
        if (s == null) return "";
        return s.replaceAll("\\*\\*([^*]+)\\*\\*", "$1")
                .replaceAll("`([^`]+)`", "$1")
                .replaceAll("\\[([^\\]]+)]\\([^)]+\\)", "$1");
    }

    private static List<String> wrapText(String text, FontMetrics fm, int maxWidth) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return lines;
        }
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            cur.append(ch);
            if (fm.stringWidth(cur.toString()) > maxWidth && cur.length() > 1) {
                cur.deleteCharAt(cur.length() - 1);
                lines.add(cur.toString());
                cur.setLength(0);
                cur.append(ch);
            }
        }
        if (!cur.isEmpty()) {
            lines.add(cur.toString());
        }
        return lines;
    }

    private static boolean isImageExtension(String ext) {
        return "png".equals(ext) || "jpg".equals(ext) || "jpeg".equals(ext) || "gif".equals(ext);
    }

    private static String extractLowerExtension(String fileName) {
        if (fileName == null || fileName.isBlank()) return "";
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) return "";
        return fileName.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
    }

    private static String detectValidatedImageExtension(Path imagePath) throws IOException {
        try (ImageInputStream input = ImageIO.createImageInputStream(imagePath.toFile())) {
            if (input == null) {
                throw new IllegalArgumentException("无法读取图片文件");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("文件不是有效的 PNG、JPG 或 GIF 图片");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                if (reader.getWidth(0) <= 0 || reader.getHeight(0) <= 0) {
                    throw new IllegalArgumentException("图片尺寸无效");
                }
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                return switch (format) {
                    case "png" -> "png";
                    case "jpeg", "jpg" -> "jpg";
                    case "gif" -> "gif";
                    default -> throw new IllegalArgumentException("仅支持 PNG、JPG、JPEG 和 GIF 图片");
                };
            } finally {
                reader.dispose();
            }
        }
    }

    private UserResumeEntity replaceResumeImage(Long id, Path staged, String ext) throws IOException {
        ScoringWriteLock.LOCK.lock();
        try {
            UserResumeEntity existing = requireResume(id);
            Path storage = resolveStorageDir();
            Path original = resolveSafePath(storage, existing.getRelativePath());
            Path oldImage = resolveResumeImagePath(existing).orElse(null);
            String relative = id + "/image." + ext;
            if (original.equals(resolveSafePath(storage, relative))) {
                // 同扩展名替换旧版附件时，另存一份，原路径和原件哈希仍有效。
                relative = id + "/attachment/image." + ext;
            }
            String imagePath = relative;
            Path target = resolveSafePath(storage, imagePath);
            Files.createDirectories(target.getParent());
            Path backup = target.equals(oldImage) ? Files.createTempFile(target.getParent(), "image-backup-", ".tmp") : null;
            try {
                if (backup != null) Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                moveReplacing(staged, target);
                try {
                    UserResumeEntity updated = ScoringWriteLock.executeInWriteTransaction(
                            transactionManager, this::primeResumeWriteLock, () -> {
                                UserResumeEntity current = requireResume(id);
                                current.setImageRelativePath(imagePath);
                                current.setUpdatedAt(nextUpdatedAt(current.getUpdatedAt()));
                                userResumeMapper.updateById(current);
                                return current;
                            });
                    deletePreviousImage(oldImage, original, target);
                    return updated;
                } catch (RuntimeException e) {
                    try {
                        if (backup == null) Files.deleteIfExists(target);
                        else moveReplacing(backup, target);
                    } catch (IOException restoreError) {
                        e.addSuppressed(restoreError);
                        backup = null;
                    }
                    throw e;
                }
            } finally {
                deletePreviousImage(backup, original, target);
            }
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    private static void deletePreviousImage(Path previous, Path original, Path retained) {
        if (previous == null || previous.equals(original) || previous.equals(retained)) return;
        try {
            Files.deleteIfExists(previous);
        } catch (IOException e) {
            log.warn("清理旧图片附件失败: {}", e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> parseStringListJson(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            List<Object> raw = MAPPER.readValue(json, List.class);
            List<String> out = new ArrayList<>();
            for (Object item : raw) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item).trim());
                }
            }
            return out;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private static DuplicateResumeHintDto toDuplicateHint(UserResumeEntity entity) {
        return DuplicateResumeHintDto.builder()
                .id(entity.getId())
                .title(entity.getTitle())
                .fileName(entity.getFileName())
                .createdAt(entity.getCreatedAt())
                .build();
    }

    private void primeResumeWriteLock() {
        var monitor = monitorProvider==null ? null : monitorProvider.getIfAvailable();
        if (monitor!=null && monitor.isMaintenanceFrozen()) {
            throw new ResumeVersionConflictException("备份恢复中，请稍后重试");
        }
        userResumeMapper.update(null, new UpdateWrapper<UserResumeEntity>()
                .setSql("masked_count = masked_count").apply("1 = 0"));
    }

    private Path resolveStorageDir() {
        return runtimeProperties.resolveResumeDir().toAbsolutePath().normalize();
    }

    private static Path resolveSafePath(Path baseDir, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("简历存储路径为空");
        }
        Path normalizedBase = baseDir.toAbsolutePath().normalize();
        Path resolved = normalizedBase.resolve(relativePath).normalize();
        if (!resolved.startsWith(normalizedBase) || resolved.equals(normalizedBase)) {
            throw new IllegalArgumentException("非法的简历存储路径");
        }
        return resolved;
    }

    private void deleteResumeDirectoryQuietly(Long resumeId) {
        if (resumeId == null || resumeId <= 0) {
            return;
        }
        try {
            Path storageDir = resolveStorageDir();
            Path dir = resolveSafePath(storageDir, String.valueOf(resumeId));
            if (!Files.exists(dir)) {
                return;
            }
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ex) {
                        log.warn("清理简历文件失败: {} ({})", path, ex.getMessage());
                    }
                });
            }
        } catch (Exception e) {
            log.warn("清理简历目录失败 (id={}): {}", resumeId, e.getMessage());
        }
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String computeSha256(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            try (InputStream is = Files.newInputStream(file)) {
                int read;
                while ((read = is.read(buf)) != -1) {
                    md.update(buf, 0, read);
                }
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 摘要算法", e);
        }
    }

    private static String sanitizeFileName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return "resume";
        }
        String clean = rawName.replace('\\', '/');
        int slash = clean.lastIndexOf('/');
        if (slash >= 0) {
            clean = clean.substring(slash + 1);
        }
        clean = CONTROL_CHARS.matcher(clean).replaceAll("").trim();
        if (clean.isEmpty()) {
            return "resume";
        }
        return clean.length() <= 120 ? clean : clean.substring(0, 120);
    }

    private static String resolveTitle(String customTitle, String cleanFileName) {
        String candidate = customTitle != null && !customTitle.isBlank() ? customTitle.trim() : cleanFileName;
        if (customTitle == null || customTitle.isBlank()) {
            int dot = candidate.lastIndexOf('.');
            if (dot > 0) {
                candidate = candidate.substring(0, dot);
            }
        }
        candidate = CONTROL_CHARS.matcher(candidate).replaceAll("").trim();
        if (candidate.isEmpty()) {
            candidate = "我的简历";
        }
        return candidate.length() <= 60 ? candidate : candidate.substring(0, 60);
    }

    private static String resolveContentType(String ext) {
        if (ext == null) return "application/octet-stream";
        return switch (ext.toLowerCase(Locale.ROOT)) {
            case ResumeModels.EXT_PDF -> "application/pdf";
            case ResumeModels.EXT_DOCX -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case ResumeModels.EXT_MD -> "text/markdown; charset=UTF-8";
            case ResumeModels.EXT_TXT -> "text/plain; charset=UTF-8";
            default -> "application/octet-stream";
        };
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static StoredParsePayload parseStoredPayload(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            StoredParsePayload payload = MAPPER.readValue(json, StoredParsePayload.class);
            if (payload != null && payload.getDraft() != null && payload.getDraft().getProjects() != null) {
                for (ParsedResumeProjectDto proj : payload.getDraft().getProjects()) {
                    if (proj != null && proj.getRole() != null && proj.getRole().contains("[已脱敏姓名]")) {
                        proj.setRole(ResumeParserService.sanitizeProjectRole(proj.getRole()));
                    }
                }
            }
            return payload;
        } catch (Exception e) {
            return null;
        }
    }
}
