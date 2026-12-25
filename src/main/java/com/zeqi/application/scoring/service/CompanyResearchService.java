package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zeqi.application.scoring.dto.Phase3Models.CompanySnapshotDto;
import com.zeqi.application.scoring.dto.Phase3Models.EvidenceItemDto;
import com.zeqi.application.scoring.dto.Phase3Models.RedFlagDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.CompanyResearchCacheEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.CompanyResearchCacheMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.service.AiService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 公司级联网背调与 14 天缓存服务（company_research_cache）。
 * <p>
 * 设计守则：
 * 1. 同公司 14 天内复用缓存，零重复联网检索开销；
 * 2. 未配置搜索引擎 Key（0-Key）时优雅降级为本地上下文模式，不报错、不编造外部财报/舆情；
 * 3. 手动刷新公司背调仅更新 company_research_cache（cache_version++），并将依赖该公司的旧 AI_DEEP 报告标为 stale_flag=1，
 *    绝不级联重跑该公司全部岗位浪费 Token。
 */
@Slf4j
@Service
public class CompanyResearchService {

    public static final int CACHE_TTL_DAYS = 14;

    private static final List<String> HIGH_RISK_TERMS = List.of(
            "欠薪", "拖欠工资", "集体讨薪", "破产", "跑路", "失信被执行", "资金链断裂", "暴雷", "停发工资"
    );
    private static final List<String> MEDIUM_RISK_TERMS = List.of(
            "裁员", "大裁员", "劳动仲裁", "被执行人", "合同纠纷", "降薪", "变相辞退", "离职补偿纠纷"
    );

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final int RESEARCH_LOCK_STRIPE_COUNT = 64;

    private final ReentrantLock[] researchLockStripes = initResearchLockStripes();
    private final CompanyResearchCacheMapper cacheMapper;
    private final JobEvaluationMapper evaluationMapper;
    private final WebSearchService webSearchService;

    private static ReentrantLock[] initResearchLockStripes() {
        ReentrantLock[] locks = new ReentrantLock[RESEARCH_LOCK_STRIPE_COUNT];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    private ReentrantLock lockForResearchKey(String key) {
        return researchLockStripes[Math.floorMod(key.hashCode(), researchLockStripes.length)];
    }

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private AiService aiService;

    @Autowired(required = false)
    private ZhilianCompanyCardFetcher zhilianCompanyCardFetcher;

    @Autowired
    public CompanyResearchService(
            CompanyResearchCacheMapper cacheMapper,
            JobEvaluationMapper evaluationMapper,
            WebSearchService webSearchService
    ) {
        this.cacheMapper = cacheMapper;
        this.evaluationMapper = evaluationMapper;
        this.webSearchService = webSearchService;
    }

    public void setAiServiceForTesting(AiService aiService) {
        this.aiService = aiService;
    }

    public void setZhilianCompanyCardFetcherForTesting(ZhilianCompanyCardFetcher fetcher) {
        this.zhilianCompanyCardFetcher = fetcher;
    }

    /** 平台公开企业名片查询线索（如智联企业编号 CZ... 或岗位编号 CC...J...，用于按需拉取公司主页与职Q职场名片） */
    public record PlatformCardHint(
            String platform,
            String companyNumber,
            String jobKey,
            String jobUrl
    ) {
        public static PlatformCardHint none() {
            return new PlatformCardHint(null, null, null, null);
        }

        public boolean isZhilian() {
            if (ScoringModels.PLATFORM_ZHILIAN.equalsIgnoreCase(platform)) return true;
            return !ZhilianCompanyCardFetcher.candidateCompanyNumbers(companyNumber, jobKey, jobUrl).isEmpty();
        }
    }

    public record CompanyResearchContext(
            String companyName,
            boolean webSearchEnabled,
            String searchProvider,
            boolean fromCache,
            int cacheVersion,
            LocalDateTime updatedAt,
            LocalDateTime expiresAt,
            CompanySnapshotDto snapshot,
            List<EvidenceItemDto> evidences,
            List<RedFlagDto> redFlags,
            List<String> warnings,
            int staleReportsMarked,
            String userNotes,
            String requestedResearchKey,
            String cacheSourceKey
    ) {
        public CompanyResearchContext(
                String companyName,
                boolean webSearchEnabled,
                String searchProvider,
                boolean fromCache,
                int cacheVersion,
                LocalDateTime updatedAt,
                LocalDateTime expiresAt,
                CompanySnapshotDto snapshot,
                List<EvidenceItemDto> evidences,
                List<RedFlagDto> redFlags,
                List<String> warnings,
                int staleReportsMarked
        ) {
            this(companyName, webSearchEnabled, searchProvider, fromCache, cacheVersion, updatedAt, expiresAt,
                    snapshot, evidences, redFlags, warnings, staleReportsMarked, "", null, null);
        }

        public CompanyResearchContext(
                String companyName,
                boolean webSearchEnabled,
                String searchProvider,
                boolean fromCache,
                int cacheVersion,
                LocalDateTime updatedAt,
                LocalDateTime expiresAt,
                CompanySnapshotDto snapshot,
                List<EvidenceItemDto> evidences,
                List<RedFlagDto> redFlags,
                List<String> warnings,
                int staleReportsMarked,
                String userNotes
        ) {
            this(companyName, webSearchEnabled, searchProvider, fromCache, cacheVersion, updatedAt, expiresAt,
                    snapshot, evidences, redFlags, warnings, staleReportsMarked, userNotes, null, null);
        }

        /** 岗位精确主体键（始终锚定当前请求岗位的 company + city + industry） */
        public String researchKey() {
            if (requestedResearchKey != null && !requestedResearchKey.isBlank()) {
                return requestedResearchKey;
            }
            return companyResearchKey(companyName, snapshot != null ? snapshot.getIndustry() : "",
                    snapshot != null ? snapshot.getCityHint() : "");
        }

        /** 实际提供公开背调证据的缓存主键（命中跨平台共享缓存时指向来源缓存行） */
        public String effectiveCacheKey() {
            if (cacheSourceKey != null && !cacheSourceKey.isBlank()) {
                return cacheSourceKey;
            }
            return researchKey();
        }
    }

    public record SaveNotesResult(
            String researchKey,
            String companyName,
            String userNotes,
            LocalDateTime updatedAt,
            int staleReportsMarked
    ) {}

    public record RefreshResult(
            CompanyResearchContext context,
            int staleReportsMarked
    ) {
        public boolean refreshed() {
            boolean hasPublicPayload = context.webSearchEnabled()
                    || (context.snapshot() != null && context.snapshot().getPlatformCard() != null);
            return hasPublicPayload && !context.fromCache() && !context.evidences().isEmpty();
        }
    }

    static String companyResearchKey(String name, String industry, String cityHint) {
        String company = normalizeCompanyName(name).toLowerCase(Locale.ROOT);
        if (company.isEmpty()) return "";
        String city = GeoLocationService.extractCity(cityHint, null).toLowerCase(Locale.ROOT);
        return writeJson(List.of(company, city, normalizeCompanyName(industry).toLowerCase(Locale.ROOT)));
    }

    public CompanyResearchCacheEntity findCachedEntity(String researchKey) {
        if (researchKey == null || researchKey.isBlank() || cacheMapper == null) return null;
        return cacheMapper.selectOne(new QueryWrapper<CompanyResearchCacheEntity>().eq("research_key", researchKey));
    }

    private static final List<String> STRICT_CORPORATE_SUFFIXES = List.of(
            "有限责任公司", "股份有限公司", "有限公司"
    );

    /**
     * 跨平台公开背调共享专用的严格主体名标准化：
     * 保留括号内容与「集团」等主体区分，仅剥离公司法律形式后缀。
     */
    static String canonicalEntityNameForCacheShare(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = normalizeCompanyName(raw).toLowerCase(Locale.ROOT)
                .replace('(', '（').replace(')', '）')
                .replaceAll("\\s+", "");
        for (String suffix : STRICT_CORPORATE_SUFFIXES) {
            if (s.endsWith(suffix) && s.length() - suffix.length() >= 2) {
                s = s.substring(0, s.length() - suffix.length());
                break;
            }
        }
        return s.trim();
    }

    /**
     * 跨平台安全公开背调缓存回退查找：
     * 1. 仅复用未过期的公开联网证据（绝不跨行复用个人人工备注 user_notes）；
     * 2. 严格保留括号区分，仅在精确公司名或仅差纯法定公司后缀（如「有限公司」）、同城市且至少一方缺失行业时，
     *    匹配到唯一无歧义的公开缓存行才允许共享；若双方均提供不同行业或不同城市，严格隔离。
     */
    private CompanyResearchCacheEntity findCrossPlatformFallbackCache(
            String normalizedName,
            String industry,
            String cityHint,
            LocalDateTime now
    ) {
        if (cacheMapper == null || normalizedName == null || normalizedName.isBlank()) {
            return null;
        }
        String reqIndustry = normalizeCompanyName(industry).toLowerCase(Locale.ROOT);
        String reqCity = GeoLocationService.extractCity(cityHint, null).toLowerCase(Locale.ROOT);
        String reqEntityKey = canonicalEntityNameForCacheShare(normalizedName);
        if (reqEntityKey.length() < 2) {
            return null;
        }

        List<CompanyResearchCacheEntity> sameName = cacheMapper.selectList(
                new QueryWrapper<CompanyResearchCacheEntity>()
                        .eq("company_name", normalizedName)
        );
        List<CompanyResearchCacheEntity> compatible = compatiblePublicCaches(sameName, reqEntityKey, reqIndustry, reqCity, now);
        if (compatible.isEmpty()) {
            List<CompanyResearchCacheEntity> aliases = cacheMapper.selectList(
                    new QueryWrapper<CompanyResearchCacheEntity>().ne("company_name", normalizedName));
            compatible = compatiblePublicCaches(aliases, reqEntityKey, reqIndustry, reqCity, now);
        }
        return compatible.size() == 1 ? compatible.getFirst() : null;
    }

    private static List<CompanyResearchCacheEntity> compatiblePublicCaches(
            List<CompanyResearchCacheEntity> candidates, String entityKey, String industry, String city, LocalDateTime now
    ) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }

        List<CompanyResearchCacheEntity> compatible = new ArrayList<>();
        for (CompanyResearchCacheEntity cand : candidates) {
            if (cand == null || !entityKey.equals(canonicalEntityNameForCacheShare(cand.getCompanyName()))) {
                continue;
            }
            String candCity = GeoLocationService.extractCity(cand.getCityHint(), null).toLowerCase(Locale.ROOT);
            if (!city.isEmpty() && !candCity.isEmpty() && !city.equals(candCity)) {
                continue;
            }
            String candIndustry = normalizeCompanyName(cand.getIndustry()).toLowerCase(Locale.ROOT);
            if (!industry.isEmpty() && !candIndustry.isEmpty() && !industry.equals(candIndustry)) {
                continue;
            }
            if (hasUsablePublicCache(cand, now)) {
                compatible.add(cand);
            }
        }
        return compatible;
    }

    static boolean hasUsablePublicCache(CompanyResearchCacheEntity cache, LocalDateTime now) {
        if (cache == null || cache.getExpiresAt() == null || !cache.getExpiresAt().isAfter(now)) return false;
        CompanySnapshotDto snapshot = parseSnapshot(cache.getSnapshotJson());
        if (snapshot == null || parseEvidences(cache.getEvidencesJson()).isEmpty()) return false;
        return snapshot.isWebSearchEnabled() || snapshot.getPlatformCard() != null;
    }

    static String reportedCacheSourceKey(CompanySnapshotDto snapshot, String exactKey) {
        String sourceKey = snapshot != null ? snapshot.getSourceResearchKey() : null;
        return sourceKey != null && !sourceKey.isBlank() ? sourceKey : exactKey;
    }

    /**
     * 获取公司背调上下文：优先复用未过期的 14 天公开缓存（支持跨平台缺行业字段时的无歧义复用）；
     * 人工背调备注（user_notes）严格按精确主体键读写，绝不从共享缓存或其他公司行带入。
     */
    public CompanyResearchContext getOrResearchCompany(
            String companyName,
            String industry,
            String cityHint,
            boolean forceRefresh
    ) {
        return getOrResearchCompany(companyName, industry, cityHint, forceRefresh, null, PlatformCardHint.none());
    }

    public CompanyResearchContext getOrResearchCompany(
            String companyName,
            String industry,
            String cityHint,
            boolean forceRefresh,
            PlatformCardHint cardHint
    ) {
        return getOrResearchCompany(companyName, industry, cityHint, forceRefresh, null, cardHint);
    }

    CompanyResearchContext getOrResearchCompany(
            String companyName,
            String industry,
            String cityHint,
            boolean forceRefresh,
            LocalDateTime refreshRequestedAt
    ) {
        return getOrResearchCompany(companyName, industry, cityHint, forceRefresh, refreshRequestedAt, PlatformCardHint.none());
    }

    CompanyResearchContext getOrResearchCompany(
            String companyName,
            String industry,
            String cityHint,
            boolean forceRefresh,
            LocalDateTime refreshRequestedAt,
            PlatformCardHint cardHint
    ) {
        String normalizedName = normalizeCompanyName(companyName);
        cityHint = GeoLocationService.extractCity(cityHint, null);
        if (normalizedName.isBlank()) {
            return buildLocalFallbackContext("", industry, cityHint, 0, List.of("缺少公司名称，跳过联网背调"));
        }

        String exactKey = companyResearchKey(normalizedName, industry, cityHint);
        // 并发研判同一家公司时按主体键串行合并，避免缓存未命中时重复触发多次联网背调
        ReentrantLock lock = lockForResearchKey(canonicalEntityNameForCacheShare(normalizedName));
        lock.lock();
        try {
            return getOrResearchCompanyLocked(
                    normalizedName, industry, cityHint, exactKey, forceRefresh, refreshRequestedAt,
                    cardHint != null ? cardHint : PlatformCardHint.none());
        } finally {
            lock.unlock();
        }
    }

    private boolean canFetchZhilianCard(PlatformCardHint cardHint) {
        return zhilianCompanyCardFetcher != null && cardHint != null && cardHint.isZhilian();
    }

    private ZhilianCompanyCardFetcher.FetchResult fetchZhilianCardQuietly(String companyName, PlatformCardHint cardHint) {
        if (!canFetchZhilianCard(cardHint)) return null;
        try {
            return zhilianCompanyCardFetcher.fetch(
                    companyName, cardHint.companyNumber(), cardHint.jobKey(), cardHint.jobUrl());
        } catch (Exception e) {
            log.debug("拉取智联公司名片失败 (company={}): {}", companyName, e.getMessage());
            return null;
        }
    }

    private CompanyResearchContext getOrResearchCompanyLocked(
            String normalizedName,
            String industry,
            String cityHint,
            String exactKey,
            boolean forceRefresh,
            LocalDateTime refreshRequestedAt,
            PlatformCardHint cardHint
    ) {
        LocalDateTime now = LocalDateTime.now();
        CompanyResearchCacheEntity existing = findCachedEntity(exactKey);
        // 人工背调备注严格按精确主体键读取，绝不从跨平台回退缓存行继承（清空精确行后也不会重新读回）
        String existingNotes = existing != null && existing.getUserNotes() != null ? existing.getUserNotes().trim() : "";
        LocalDateTime existingNotesAt = existing != null ? existing.getUserNotesUpdatedAt() : null;

        CompanyResearchCacheEntity evidenceCache = existing;
        boolean mayReuseCache = !forceRefresh || refreshRequestedAt != null;
        if (mayReuseCache && !hasUsablePublicCache(existing, now)) {
            CompanyResearchCacheEntity sharedPublic = findCrossPlatformFallbackCache(normalizedName, industry, cityHint, now);
            if (sharedPublic != null) {
                evidenceCache = sharedPublic;
            }
        }
        boolean searchConfigured = webSearchService != null && webSearchService.isConfigured();
        boolean zhilianHintAvailable = canFetchZhilianCard(cardHint);

        if (mayReuseCache && evidenceCache != null && evidenceCache.getExpiresAt() != null
                && evidenceCache.getExpiresAt().isAfter(now)) {
            CompanySnapshotDto cachedSnap = parseSnapshot(evidenceCache.getSnapshotJson());
            List<EvidenceItemDto> cachedEvidences = parseEvidences(evidenceCache.getEvidencesJson());
            // 批量任务共用入队时间。先获得锁的任务刷新，其余只接受此次入队后生成的证据。
            LocalDateTime cachedUpdatedAt = cachedSnap != null && cachedSnap.getUpdatedAt() != null
                    ? cachedSnap.getUpdatedAt() : evidenceCache.getUpdatedAt();
            boolean cacheSatisfiesSearchMode = cachedSnap != null && !cachedEvidences.isEmpty()
                    && (cachedSnap.isWebSearchEnabled() || (!searchConfigured && cachedSnap.getPlatformCard() != null));
            if (cacheSatisfiesSearchMode
                    && (!forceRefresh || (cachedUpdatedAt != null
                            && !cachedUpdatedAt.isBefore(refreshRequestedAt)))) {
                List<RedFlagDto> cachedRisks = parseRedFlags(evidenceCache.getRedFlagsJson());
                if (WebSearchService.PROVIDER_LLM_NATIVE.equals(cachedSnap.getSearchProvider())) {
                    revalidateNativeCitations(cachedEvidences, cachedRisks, normalizedName);
                }
                // 已有联网缓存但尚未附带智联公开名片时，按需一次性补全智联名片并增量升版（仅发生一次，后续14天直接命中缓存）
                if (cachedSnap.getPlatformCard() == null && zhilianHintAvailable) {
                    ZhilianCompanyCardFetcher.FetchResult cardResult = fetchZhilianCardQuietly(normalizedName, cardHint);
                    if (cardResult != null && cardResult.hasData()) {
                        CompanySnapshotDto mergedSnap = mergePlatformCardIntoSnapshot(cachedSnap, cardResult);
                        List<EvidenceItemDto> mergedEvidences = mergePlatformCardEvidences(cachedEvidences, cardResult.evidences());
                        List<RedFlagDto> mergedRisks = mergePlatformCardRisks(cachedRisks, cardResult.redFlags());
                        return persistCache(mergedSnap, mergedEvidences, mergedRisks, Collections.emptyList());
                    }
                }
                String sourceKey = evidenceCache.getResearchKey() != null && !evidenceCache.getResearchKey().isBlank()
                        ? evidenceCache.getResearchKey() : exactKey;
                cachedSnap.setFromCache(true);
                cachedSnap.setCacheVersion(evidenceCache.getCacheVersion());
                cachedSnap.setUpdatedAt(evidenceCache.getUpdatedAt());
                cachedSnap.setExpiresAt(evidenceCache.getExpiresAt());
                cachedSnap.setSourceResearchKey(sourceKey);
                // 明确覆盖为精确主体行的备注，彻底杜绝共享缓存行自带的他司备注进入快照与模型请求
                cachedSnap.setUserNotes(existingNotes.isEmpty() ? null : existingNotes);
                cachedSnap.setUserNotesUpdatedAt(existingNotesAt);
                return new CompanyResearchContext(
                        normalizedName,
                        cachedSnap.isWebSearchEnabled(),
                        cachedSnap.getSearchProvider(),
                        true,
                        evidenceCache.getCacheVersion() != null ? evidenceCache.getCacheVersion() : 1,
                        evidenceCache.getUpdatedAt(),
                        evidenceCache.getExpiresAt(),
                        cachedSnap,
                        cachedEvidences,
                        cachedRisks,
                        Collections.emptyList(), 0, existingNotes,
                        exactKey,
                        sourceKey
                );
            }
        }

        // 无论是否配置外部搜索 Key，智联岗位按需抓取公开公司主页与职Q职场名片（零登录、零搜索 Key）
        ZhilianCompanyCardFetcher.FetchResult zhilianCard = fetchZhilianCardQuietly(normalizedName, cardHint);

        // 0-Key 降级模式：未开启模型原生联网（也未配置外部搜索 Key）
        if (!searchConfigured) {
            if (zhilianCard != null && zhilianCard.hasData()) {
                CompanySnapshotDto cardSnap = buildSnapshotFromPlatformCardOnly(normalizedName, industry, cityHint, zhilianCard);
                return persistCache(cardSnap, zhilianCard.evidences(), zhilianCard.redFlags(), Collections.emptyList());
            }
            int version = existing != null && existing.getCacheVersion() != null ? existing.getCacheVersion() : 0;
            return buildLocalFallbackContext(
                    normalizedName,
                    industry,
                    cityHint,
                    version,
                    List.of("未开启模型原生联网，本次仅使用本地简历、JD、复扫历史、市场水位与同社矩阵深度分析"),
                    existingNotes,
                    existingNotesAt
            );
        }

        // 模型原生联网模式（Responses API web_search 工具，不支持时自动优雅降级为 0-Key 本地模式或智联名片模式）
        String provider = webSearchService.getConfiguredProvider();
        if (WebSearchService.PROVIDER_LLM_NATIVE.equals(provider)) {
            return executeNativeLlmCompanyResearch(normalizedName, industry, cityHint, existing, zhilianCard);
        }

        // 外置引擎（博查 Bocha / Tavily）：执行 3 组中文社区与企业定向联网检索
        List<EvidenceItemDto> collected = new ArrayList<>();
        Set<String> seenUrls = new LinkedHashSet<>();
        List<String> warnings = new ArrayList<>();

        List<QuerySpec> queries = buildTargetedQueries(normalizedName, industry, cityHint);
        for (QuerySpec qs : queries) {
            try {
                List<WebSearchService.SearchHit> hits = webSearchService.search(qs.query(), 4);
                for (WebSearchService.SearchHit hit : hits) {
                    String url = WebSearchService.normalizeValidHttpUrl(hit.url());
                    if (url == null || !seenUrls.add(url)) continue;
                    collected.add(EvidenceItemDto.builder()
                            .dimension(qs.dimensionHint())
                            .title(hit.title())
                            .url(url)
                            .snippet(hit.snippet())
                            .publishedDate(hit.publishedDate())
                            .sourceName(hit.sourceName())
                            .queryTopic(qs.topic())
                            .verified(true)
                            .build());
                }
            } catch (Exception e) {
                log.warn("公司联网检索部分失败 (company={}, topic={}): {}", normalizedName, qs.topic(), e.getMessage());
                warnings.add(qs.topicLabel() + "检索失败：" + truncate(e.getMessage(), 100));
            }
        }

        if (collected.isEmpty()) {
            if (zhilianCard != null && zhilianCard.hasData()) {
                warnings.add("联网检索未返回有效结果，已自动保留智联公司主页与职Q职场名片背调资料");
                CompanySnapshotDto cardSnap = buildSnapshotFromPlatformCardOnly(normalizedName, industry, cityHint, zhilianCard);
                return persistCache(cardSnap, zhilianCard.evidences(), zhilianCard.redFlags(), warnings);
            }
            CompanySnapshotDto oldSnap = existing != null ? parseSnapshot(existing.getSnapshotJson()) : null;
            List<EvidenceItemDto> oldEvidences = existing != null
                    ? parseEvidences(existing.getEvidencesJson()) : List.of();
            if (oldSnap != null && oldSnap.isWebSearchEnabled() && !oldEvidences.isEmpty()) {
                oldSnap.setFromCache(true);
                oldSnap.setUserNotes(existingNotes.isEmpty() ? null : existingNotes);
                oldSnap.setUserNotesUpdatedAt(existingNotesAt);
                warnings.add("本次联网检索失败，已回退至历史公司缓存（v" + existing.getCacheVersion() + "）");
                return new CompanyResearchContext(
                        normalizedName,
                        oldSnap.isWebSearchEnabled(),
                        oldSnap.getSearchProvider(),
                        true,
                        existing.getCacheVersion() != null ? existing.getCacheVersion() : 1,
                        existing.getUpdatedAt(),
                        existing.getExpiresAt(),
                        oldSnap,
                        oldEvidences,
                        parseRedFlags(existing.getRedFlagsJson()),
                        warnings, 0, existingNotes
                );
            }
            warnings.add("联网检索未返回有效结果，已自动降级为纯本地深度评估模式");
            return buildLocalFallbackContext(normalizedName, industry, cityHint, 0, warnings, existingNotes, existingNotesAt);
        }

        List<RedFlagDto> extractedRisks = extractRiskSignalsFromEvidences(normalizedName, collected);
        CompanySnapshotDto snapshot = CompanySnapshotDto.builder()
                .companyName(normalizedName)
                .legalEntityName("")
                .industry(industry != null ? industry.trim() : "")
                .cityHint(cityHint != null ? cityHint.trim() : "")
                .businessSummary(buildSearchDigest(collected, "COMPANY_PROFILE", "已通过联网检索收集公开企业资料，供 AI 综合研判"))
                .fundingAndScale(buildSearchDigest(collected, "INDUSTRY_OUTLOOK", "已收集行业与融资公开线索"))
                .reputationSummary(extractedRisks.isEmpty()
                        ? "公开舆情检索未命中高危欠薪/破产关键词，具体稳定性请结合 AI 深度报告研判"
                        : "联网检索命中 " + extractedRisks.size() + " 条风险舆情线索，请核查下方来源链接")
                .webSearchEnabled(true)
                .searchProvider(provider)
                .build();

        if (zhilianCard != null && zhilianCard.hasData()) {
            snapshot = mergePlatformCardIntoSnapshot(snapshot, zhilianCard);
            collected = mergePlatformCardEvidences(collected, zhilianCard.evidences());
            extractedRisks = mergePlatformCardRisks(extractedRisks, zhilianCard.redFlags());
        }
        return persistCache(snapshot, collected, extractedRisks, warnings);
    }

    /**
     * 手动刷新单个公司的联网背调缓存，并将依赖该公司的既有 AI_DEEP 报告标为 stale_flag = 1（绝不级联重跑 AI）。
     */
    public RefreshResult refreshCompanyResearch(String companyName, String industry, String cityHint) {
        return refreshCompanyResearch(companyName, industry, cityHint, PlatformCardHint.none());
    }

    public RefreshResult refreshCompanyResearch(String companyName, String industry, String cityHint, PlatformCardHint cardHint) {
        String normalizedName = normalizeCompanyName(companyName);
        if (normalizedName.isBlank()) {
            throw new IllegalArgumentException("请提供需要刷新的公司名称");
        }
        boolean searchReady = webSearchService != null && webSearchService.isConfigured();
        if (!searchReady && !canFetchZhilianCard(cardHint)) {
            throw new IllegalStateException("尚未开启联网背调，请先在「设置 → 大模型 API 与推理配置」打开「模型原生联网背调」");
        }

        CompanyResearchContext ctx = getOrResearchCompany(normalizedName, industry, cityHint, true, null, cardHint);
        return new RefreshResult(ctx, ctx.staleReportsMarked());
    }

    /**
     * 保存或清空公司级「人工背调备注」（刷新联网缓存时绝不覆盖，且备注变更后将该公司已有 AI 报告标为待重评）。
     */
    public SaveNotesResult saveUserNotes(String companyName, String industry, String cityHint, String rawUserNotes) {
        String normalizedName = normalizeCompanyName(companyName);
        if (normalizedName.isBlank()) {
            throw new IllegalArgumentException("请提供公司名称");
        }
        String normalizedCity = GeoLocationService.extractCity(cityHint, null);
        String normalizedIndustry = industry != null ? industry.trim() : "";
        String key = companyResearchKey(normalizedName, normalizedIndustry, normalizedCity);
        String notes = rawUserNotes == null ? "" : rawUserNotes.trim();
        if (notes.length() > 1500) {
            notes = notes.substring(0, 1500);
        }
        String finalNotes = notes;

        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                cacheMapper == null ? null : () -> cacheMapper.update(null, new UpdateWrapper<CompanyResearchCacheEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    CompanyResearchCacheEntity current = findCachedEntity(key);
                    String prevNotes = current != null && current.getUserNotes() != null ? current.getUserNotes().trim() : "";
                    boolean changed = !Objects.equals(prevNotes, finalNotes);
                    LocalDateTime now = LocalDateTime.now();
                    LocalDateTime notesAt = finalNotes.isEmpty() ? null : now;

                    if (cacheMapper != null) {
                        if (current == null) {
                            if (!finalNotes.isEmpty()) {
                                CompanyResearchCacheEntity entity = new CompanyResearchCacheEntity();
                                entity.setResearchKey(key);
                                entity.setCompanyName(normalizedName);
                                entity.setIndustry(normalizedIndustry);
                                entity.setCityHint(normalizedCity);
                                entity.setCacheVersion(0);
                                entity.setUserNotes(finalNotes);
                                entity.setUserNotesUpdatedAt(now);
                                entity.setUpdatedAt(now);
                                cacheMapper.insert(entity);
                            }
                        } else if (changed) {
                            cacheMapper.update(null, new UpdateWrapper<CompanyResearchCacheEntity>()
                                    .eq("id", current.getId())
                                    .set("user_notes", finalNotes.isEmpty() ? null : finalNotes)
                                    .set("user_notes_updated_at", notesAt));
                        }
                    }

                    int marked = 0;
                    if (changed && evaluationMapper != null) {
                        marked = evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                                .eq("eval_stage", ScoringModels.STAGE_AI_DEEP)
                                .eq("company_research_key", key)
                                .set("stale_flag", 1)
                                .set("updated_at", now));
                    }
                    return new SaveNotesResult(key, normalizedName, finalNotes, notesAt, marked);
                }
        );
    }

    /**
     * 仅标记依赖该公司旧版本缓存的 AI_DEEP 报告为待重评（含精确主体键依赖与跨平台共享来源缓存依赖），绝不自动触发 AI 批量重跑。
     */
    private int markCompanyAiReportsStale(String researchKey, int latestCacheVersion, LocalDateTime now) {
        if (evaluationMapper == null) return 0;
        List<JobEvaluationEntity> candidates = evaluationMapper.selectList(
                new QueryWrapper<JobEvaluationEntity>()
                        .eq("eval_stage", ScoringModels.STAGE_AI_DEEP)
                        .and(q -> q.eq("company_research_key", researchKey).or().isNotNull("company_snapshot_json"))
        );
        if (candidates == null) return 0;
        int marked = 0;
        for (JobEvaluationEntity eval : candidates) {
            if (eval == null || eval.getId() == null) continue;
            String exactKey = eval.getCompanyResearchKey();
            boolean exactRefreshed = researchKey.equals(exactKey);
            Integer version = eval.getCompanyCacheVersion();
            String sourceKey = reportedCacheSourceKey(parseSnapshot(eval.getCompanySnapshotJson()), exactKey);
            boolean sourceRefreshed = researchKey.equals(sourceKey);
            // 精确缓存刷新后优先采用本行证据。版本号只用于判断同一来源行有没有刷新。
            if (sourceRefreshed ? version == null || version < latestCacheVersion : exactRefreshed) {
                marked += evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                        .eq("id", eval.getId()).set("stale_flag", 1).set("updated_at", now));
            }
        }
        return marked;
    }

    private CompanyResearchContext persistCache(
            CompanySnapshotDto snapshot,
            List<EvidenceItemDto> evidences,
            List<RedFlagDto> redFlags,
            List<String> warnings
    ) {
        String key = companyResearchKey(snapshot.getCompanyName(), snapshot.getIndustry(), snapshot.getCityHint());
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                cacheMapper == null ? null : () -> cacheMapper.update(null, new UpdateWrapper<CompanyResearchCacheEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    CompanyResearchCacheEntity current = findCachedEntity(key);
                    int nextVersion = current == null || current.getCacheVersion() == null ? 1 : current.getCacheVersion() + 1;
                    LocalDateTime now = LocalDateTime.now();
                    LocalDateTime expiresAt = now.plusDays(CACHE_TTL_DAYS);
                    String keptNotes = current != null && current.getUserNotes() != null ? current.getUserNotes().trim() : "";
                    LocalDateTime keptNotesAt = current != null ? current.getUserNotesUpdatedAt() : null;
                    snapshot.setCacheVersion(nextVersion);
                    snapshot.setUpdatedAt(now);
                    snapshot.setExpiresAt(expiresAt);
                    snapshot.setUserNotes(keptNotes.isEmpty() ? null : keptNotes);
                    snapshot.setUserNotesUpdatedAt(keptNotesAt);
                    CompanyResearchCacheEntity entity = current != null ? current : new CompanyResearchCacheEntity();
                    entity.setResearchKey(key);
                    entity.setCompanyName(snapshot.getCompanyName());
                    entity.setLegalEntityName(snapshot.getLegalEntityName());
                    entity.setIndustry(snapshot.getIndustry());
                    entity.setCityHint(snapshot.getCityHint());
                    entity.setCacheVersion(nextVersion);
                    entity.setSnapshotJson(writeJson(snapshot));
                    entity.setEvidencesJson(writeJson(evidences));
                    entity.setRedFlagsJson(writeJson(redFlags));
                    entity.setUserNotes(keptNotes.isEmpty() ? null : keptNotes);
                    entity.setUserNotesUpdatedAt(keptNotesAt);
                    entity.setUpdatedAt(now);
                    entity.setExpiresAt(expiresAt);
                    if (cacheMapper != null && current == null) {
                        cacheMapper.insert(entity);
                    } else if (cacheMapper != null) {
                        cacheMapper.updateById(entity);
                    }
                    int marked = cacheMapper != null ? markCompanyAiReportsStale(key, nextVersion, now) : 0;
                    return new CompanyResearchContext(snapshot.getCompanyName(), snapshot.isWebSearchEnabled(), snapshot.getSearchProvider(),
                            false, nextVersion, now, expiresAt, snapshot, evidences, redFlags, warnings, marked, keptNotes);
                }
        );
    }

    private static CompanySnapshotDto buildSnapshotFromPlatformCardOnly(
            String companyName,
            String industry,
            String cityHint,
            ZhilianCompanyCardFetcher.FetchResult cardResult
    ) {
        var card = cardResult.card();
        String profileSnippet = ZhilianCompanyCardFetcher.buildCompanyProfileSnippet(card);
        String zqSnippet = ZhilianCompanyCardFetcher.buildZhiQSnippet(card);
        return CompanySnapshotDto.builder()
                .companyName(companyName)
                .legalEntityName(cardResult.legalEntityName() != null ? cardResult.legalEntityName() : "")
                .industry(industry != null ? industry.trim() : "")
                .cityHint(cityHint != null ? cityHint.trim() : "")
                .businessSummary(!profileSnippet.isBlank()
                        ? "智联公开公司档案：" + profileSnippet
                        : "已获取智联公开企业名片，其余维度基于岗位详情与同社矩阵综合研判。")
                .fundingAndScale(card != null && card.getRegisteredCapital() != null && !card.getRegisteredCapital().isBlank()
                        ? "工商注册资本 " + card.getRegisteredCapital()
                                + (card.getBusinessType() != null && !card.getBusinessType().isBlank() ? "（" + card.getBusinessType() + "）" : "")
                                + "；未开启外部联网检索，暂无额外融资/财报核验。"
                        : "参考岗位页面与智联企业名片，未开启外部联网检索，暂无额外融资/财报核验。")
                .reputationSummary(!zqSnippet.isBlank()
                        ? zqSnippet
                        : "已抓取智联公开公司主页信息（职Q暂无公开评分或面经样本）。")
                .webSearchEnabled(false)
                .searchProvider(WebSearchService.PROVIDER_NONE)
                .platformCard(card)
                .build();
    }

    private static CompanySnapshotDto mergePlatformCardIntoSnapshot(
            CompanySnapshotDto base,
            ZhilianCompanyCardFetcher.FetchResult cardResult
    ) {
        if (base == null || cardResult == null || !cardResult.hasData()) return base;
        base.setPlatformCard(cardResult.card());
        if ((base.getLegalEntityName() == null || base.getLegalEntityName().isBlank())
                && cardResult.legalEntityName() != null && !cardResult.legalEntityName().isBlank()) {
            base.setLegalEntityName(cardResult.legalEntityName());
        }
        String zqSnippet = ZhilianCompanyCardFetcher.buildZhiQSnippet(cardResult.card());
        if (!zqSnippet.isBlank()) {
            String rep = base.getReputationSummary() != null ? base.getReputationSummary().trim() : "";
            if (rep.isBlank() || rep.contains("未发现明确高危舆情") || rep.contains("未命中高危")) {
                base.setReputationSummary(truncate(rep.isBlank() ? ("智联职Q：" + zqSnippet) : (rep + "；智联职Q：" + zqSnippet), 320));
            }
        }
        return base;
    }

    private static List<EvidenceItemDto> mergePlatformCardEvidences(
            List<EvidenceItemDto> existing,
            List<EvidenceItemDto> cardEvidences
    ) {
        List<EvidenceItemDto> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (existing != null) {
            for (EvidenceItemDto ev : existing) {
                if (ev == null) continue;
                String u = WebSearchService.normalizeValidHttpUrl(ev.getUrl());
                if (u == null || seen.add(u)) out.add(ev);
            }
        }
        if (cardEvidences != null) {
            for (EvidenceItemDto ev : cardEvidences) {
                if (ev == null) continue;
                String u = WebSearchService.normalizeValidHttpUrl(ev.getUrl());
                if (u != null && seen.add(u)) out.add(ev);
            }
        }
        return out;
    }

    private static List<RedFlagDto> mergePlatformCardRisks(
            List<RedFlagDto> existing,
            List<RedFlagDto> cardRisks
    ) {
        List<RedFlagDto> out = new ArrayList<>();
        Set<String> titles = new HashSet<>();
        if (existing != null) {
            for (RedFlagDto rf : existing) {
                if (rf == null) continue;
                out.add(rf);
                if (rf.getTitle() != null) titles.add(rf.getTitle().trim());
            }
        }
        if (cardRisks != null) {
            for (RedFlagDto rf : cardRisks) {
                if (rf == null || out.size() >= 6) continue;
                String t = rf.getTitle() != null ? rf.getTitle().trim() : "";
                if (t.isEmpty() || titles.add(t)) {
                    out.add(rf);
                }
            }
        }
        return out;
    }

    private record QuerySpec(String topic, String topicLabel, String dimensionHint, String query) {}

    /**
     * 通过模型原生联网工具（Responses API web_search）执行公司公开背景与知乎/小红书/脉脉口碑检索；
     * 若当前网关不支持 web_search 或未返回可溯源引用，则优雅降级为纯本地评估，绝不编造链接。
     */
    private CompanyResearchContext executeNativeLlmCompanyResearch(
            String companyName,
            String industry,
            String cityHint,
            CompanyResearchCacheEntity existing,
            ZhilianCompanyCardFetcher.FetchResult zhilianCard
    ) {
        int oldVer = existing != null && existing.getCacheVersion() != null ? existing.getCacheVersion() : 0;
        String existingNotes = existing != null && existing.getUserNotes() != null ? existing.getUserNotes().trim() : "";
        LocalDateTime existingNotesAt = existing != null ? existing.getUserNotesUpdatedAt() : null;
        if (aiService == null) {
            if (zhilianCard != null && zhilianCard.hasData()) {
                CompanySnapshotDto cardSnap = buildSnapshotFromPlatformCardOnly(companyName, industry, cityHint, zhilianCard);
                return persistCache(cardSnap, zhilianCard.evidences(), zhilianCard.redFlags(),
                        List.of("AI 服务未就绪，已保留智联公开企业名片与职Q面经资料"));
            }
            return buildLocalFallbackContext(companyName, industry, cityHint, oldVer,
                    List.of("AI 服务未就绪，已降级为纯本地深度评估"), existingNotes, existingNotesAt);
        }

        String brandCore = extractBrandCore(companyName);
        int year = LocalDate.now().getYear();
        String sysPrompt = """
                你是严谨的中国企业招聘背调助理。请使用联网搜索核查目标公司的公开信息与中文求职社区口碑，并只输出一个合法 JSON 对象（不要 Markdown 代码块）。
                严格守则：
                1. 只基于本次真实搜索到的网页事实总结，严禁编造融资额、裁员传闻或公司评价；
                2. 若查无明显公开信息或社区评价，请明确写“公开检索未见足够资料”；
                3. JSON 结构：
                {
                  "legalEntityName": "工商全称或空字符串",
                  "businessSummary": "主营业务与产品定位(<=150字)",
                  "fundingAndScale": "融资阶段、团队规模与资金线索(<=150字)",
                  "reputationSummary": "知乎/小红书/脉脉/新闻中的加班、裁员、薪资或避雷口碑简评(<=180字)",
                  "industryOutlook": "所在细分行业近1-2年趋势简评(<=150字)",
                  "riskHints": [{"severity":"HIGH|MEDIUM|LOW","title":"待核实风险","detail":"线索说明","sourceUrl":"相关网页或 null","sourceQuote":"该网页指向目标公司的原文或 null"}]
                }
                """;
        String userPrompt = String.format(
                "请联网检索公司「%s」（简称：%s，城市线索：%s，行业：%s）的以下公开信息：\n" +
                "1. 主营业务、官网/核心产品、融资与人员规模；\n" +
                "2. 知乎、小红书、脉脉或公开新闻中关于该公司的面试体验、加班强度、薪资结构、裁员/欠薪/仲裁避雷评价；\n" +
                "3. %d-%d 年该细分行业的景气度与竞争格局。",
                companyName,
                brandCore,
                cityHint != null && !cityHint.isBlank() ? cityHint : "未知",
                industry != null && !industry.isBlank() ? industry : "未知",
                year,
                year + 1
        );

        AiService.AiChatResult res = aiService.sendWebSearchCompletion(sysPrompt, userPrompt, 60);
        if (res == null || !res.webSearchApplied()) {
            String briefReason = res != null ? WebSearchService.formatNativeSearchFailureBrief(res.webSearchFailure()) : null;
            if (zhilianCard != null && zhilianCard.hasData()) {
                CompanySnapshotDto cardSnap = buildSnapshotFromPlatformCardOnly(companyName, industry, cityHint, zhilianCard);
                String warn = (briefReason != null && !briefReason.isBlank())
                        ? "原生联网背调未生效（" + briefReason + "），已自动采用智联公开企业名片与职Q口碑资料"
                        : "当前模型网关未启用或暂不支持原生联网搜索，已自动采用智联公开企业名片与职Q口碑资料";
                return persistCache(cardSnap, zhilianCard.evidences(), zhilianCard.redFlags(), List.of(warn));
            }
            String warn = (briefReason != null && !briefReason.isBlank())
                    ? "原生联网背调未生效（" + briefReason + "），已自动降级为纯本地深度评估"
                    : "当前模型网关未启用或暂不支持原生联网搜索，已自动降级为纯本地深度评估";
            return buildLocalFallbackContext(
                    companyName,
                    industry,
                    cityHint,
                    oldVer,
                    List.of(warn),
                    existingNotes,
                    existingNotesAt
            );
        }

        List<EvidenceItemDto> collected = new ArrayList<>();
        Map<String, EvidenceItemDto> sources = new LinkedHashMap<>();
        for (AiService.WebCitation c : res.citations()) {
            String url = WebSearchService.normalizeValidHttpUrl(c.url());
            if (url == null || sources.containsKey(url)) continue;
            String title = c.title() != null && !c.title().isBlank() ? c.title() : url;
            String snippet = c.snippet() != null ? c.snippet() : "";
            String publishedDate = c.publishedDate() != null ? c.publishedDate().trim() : "";
            String sourceName = c.sourceName() != null && !c.sourceName().isBlank()
                    ? c.sourceName().trim() : extractDomainFromUrl(url);
            EvidenceCategory category = classifyNativeEvidence(url, title, snippet);
            EvidenceItemDto evidence = EvidenceItemDto.builder()
                    .dimension(category.dimension())
                    .title(title)
                    .url(url)
                    .snippet(snippet)
                    .publishedDate(publishedDate)
                    .sourceName(sourceName)
                    .queryTopic(category.topic())
                    .verified(true)
                    .build();
            collected.add(evidence);
            sources.put(url, evidence);
        }

        if (collected.isEmpty()) {
            if (zhilianCard != null && zhilianCard.hasData()) {
                CompanySnapshotDto cardSnap = buildSnapshotFromPlatformCardOnly(companyName, industry, cityHint, zhilianCard);
                return persistCache(cardSnap, zhilianCard.evidences(), zhilianCard.redFlags(),
                        List.of("模型原生联网未返回有效网页引用，已保留智联公开企业名片与职Q口碑资料"));
            }
            return buildLocalFallbackContext(companyName, industry, cityHint, oldVer,
                    List.of("模型原生联网未返回有效网页引用，保持原有缓存，本次仅依据本地资料研判"),
                    existingNotes, existingNotesAt);
        }

        String legal = "";
        String biz = "";
        String fund = "";
        String rep = "";
        List<RedFlagDto> risks = new ArrayList<>(extractRiskSignalsFromEvidences(companyName, collected));
        try {
            JSONObject obj = AiService.extractJsonObject(res.content());
            legal = truncate(obj.optString("legalEntityName", "").trim(), 80);
            biz = truncate(obj.optString("businessSummary", "").trim(), 240);
            fund = truncate(obj.optString("fundingAndScale", "").trim(), 240);
            rep = truncate(obj.optString("reputationSummary", "").trim(), 260);
            String indOut = truncate(obj.optString("industryOutlook", "").trim(), 220);
            if (!indOut.isBlank()) {
                fund = fund.isBlank() ? indOut : (fund + "；行业趋势：" + indOut);
            }
            JSONArray rh = obj.optJSONArray("riskHints");
            if (rh != null) {
                for (int i = 0; i < rh.length() && risks.size() < 6; i++) {
                    JSONObject item = rh.optJSONObject(i);
                    if (item == null) continue;
                    String title = truncate(item.optString("title", "").trim(), 80);
                    String detail = truncate(item.optString("detail", "").trim(), 200);
                    if (title.isBlank() && detail.isBlank()) continue;
                    String sev = item.optString("severity", "MEDIUM").trim().toUpperCase(Locale.ROOT);
                    if (!"HIGH".equals(sev) && !"MEDIUM".equals(sev) && !"LOW".equals(sev)) sev = "MEDIUM";
                    risks.add(RedFlagDto.builder()
                            .severity(sev)
                            .category("舆情")
                            .title(title.isBlank() ? "公开背调提示" : title)
                            .detail(detail)
                            .sourceUrl(supportedRiskSource(item, sources, companyName))
                            .verified(false)
                            .build());
                }
            }
        } catch (Exception parseEx) {
            log.debug("模型原生联网背调返回非 JSON，按纯文本摘要收纳: {}", parseEx.getMessage());
            biz = truncate(res.content().replaceAll("\\s+", " ").trim(), 240);
        }

        CompanySnapshotDto snapshot = CompanySnapshotDto.builder()
                .companyName(companyName)
                .legalEntityName(legal)
                .industry(industry != null ? industry.trim() : "")
                .cityHint(cityHint != null ? cityHint.trim() : "")
                .businessSummary(!biz.isBlank() ? biz : "模型原生联网已检索公开企业资料")
                .fundingAndScale(!fund.isBlank() ? fund : "已通过模型原生联网核查融资与行业公开线索")
                .reputationSummary(!rep.isBlank() ? rep : "模型原生联网检索未发现明确高危舆情实锤")
                .webSearchEnabled(true)
                .searchProvider(WebSearchService.PROVIDER_LLM_NATIVE)
                .build();

        if (zhilianCard != null && zhilianCard.hasData()) {
            snapshot = mergePlatformCardIntoSnapshot(snapshot, zhilianCard);
            collected = mergePlatformCardEvidences(collected, zhilianCard.evidences());
            risks = mergePlatformCardRisks(risks, zhilianCard.redFlags());
        }
        return persistCache(snapshot, collected, risks, List.of());
    }

    private static List<QuerySpec> buildTargetedQueries(String companyName, String industry, String cityHint) {
        String brandCore = extractBrandCore(companyName);
        String cityPrefix = (cityHint != null && !cityHint.isBlank() && !brandCore.contains(cityHint.trim()) && brandCore.length() <= 6)
                ? (cityHint.trim() + " ") : "";
        int year = LocalDate.now().getYear();
        String q1 = cityPrefix + brandCore + " 主营业务 融资 规模 官网 简介";
        String q2 = brandCore + " 知乎 小红书 脉脉 避雷 评价 加班 裁员 欠薪 仲裁";
        String q3 = (industry != null && !industry.isBlank())
                ? (industry.trim() + " 行业前景 发展趋势 " + year + " " + (year + 1))
                : (brandCore + " 所在行业 前景 竞争格局 " + year);
        return List.of(
                new QuerySpec("COMPANY_PROFILE", "企业背景", ScoringModels.DIM_PROJECT_FUNDING, q1),
                new QuerySpec("RISK_REPUTATION", "舆情与社区口碑", ScoringModels.DIM_COMPANY_STABILITY, q2),
                new QuerySpec("INDUSTRY_OUTLOOK", "行业前景", ScoringModels.DIM_INDUSTRY_OUTLOOK, q3)
        );
    }

    /**
     * 提取中文公司核心字号（剥离“有限责任公司/股份有限公司/有限公司”等工商后缀），大幅提升中小企业在知乎/小红书/博查中的召回率。
     */
    static String extractBrandCore(String companyName) {
        if (companyName == null || companyName.isBlank()) return "";
        String cleaned = companyName.trim()
                .replaceAll("(?:有限责任公司|股份有限公司|集团有限公司|有限公司|集团)$", "")
                .trim();
        return cleaned.length() >= 2 ? cleaned : companyName.trim();
    }

    private static String extractDomainFromUrl(String url) {
        try {
            String host = java.net.URI.create(url).getHost();
            if (host == null) return "";
            return host.startsWith("www.") ? host.substring(4) : host;
        } catch (Exception e) {
            return "";
        }
    }

    private static List<RedFlagDto> extractRiskSignalsFromEvidences(String companyName, List<EvidenceItemDto> evidences) {
        List<RedFlagDto> flags = new ArrayList<>();
        Set<String> dedup = new HashSet<>();
        for (EvidenceItemDto ev : evidences) {
            if (ev == null || ev.getUrl() == null) continue;
            String text = evidenceText(ev);
            if (!mentionsCompany(text, companyName)) continue;
            String matchedHigh = findMatchedTerm(text, HIGH_RISK_TERMS);
            if (matchedHigh != null && dedup.add("HIGH:" + ev.getUrl())) {
                flags.add(RedFlagDto.builder()
                        .severity("HIGH")
                        .category("舆情")
                        .title("公开检索命中高危词「" + matchedHigh + "」")
                        .detail(truncate(ev.getTitle() + "：" + ev.getSnippet(), 180))
                        .sourceUrl(ev.getUrl())
                        .verified(false)
                        .build());
                continue;
            }
            String matchedMed = findMatchedTerm(text, MEDIUM_RISK_TERMS);
            if (matchedMed != null && dedup.add("MED:" + ev.getUrl())) {
                flags.add(RedFlagDto.builder()
                        .severity("MEDIUM")
                        .category("舆情")
                        .title("公开检索命中关注词「" + matchedMed + "」")
                        .detail(truncate(ev.getTitle() + "：" + ev.getSnippet(), 180))
                        .sourceUrl(ev.getUrl())
                        .verified(false)
                        .build());
            }
        }
        return flags.size() > 5 ? flags.subList(0, 5) : flags;
    }

    private record EvidenceCategory(String dimension, String topic) {}

    private static final List<String> COMMUNITY_DOMAINS = List.of(
            "zhihu.com", "xiaohongshu.com", "maimai.cn", "kanzhun.com", "nowcoder.com",
            "v2ex.com", "tieba.baidu.com", "douban.com", "weibo.com"
    );
    private static final List<String> REGISTRY_MEDIA_DOMAINS = List.of(
            "tianyancha.com", "qcc.com", "aiqicha.baidu.com", "36kr.com", "itjuzi.com",
            "pedaily.cn", "cyzone.cn", "crunchbase.com", "gov.cn", "cninfo.com.cn"
    );
    private static final List<String> INDUSTRY_CUES = List.of(
            "行业", "趋势", "前景", "市场规模", "白皮书", "景气", "赛道", "竞争格局"
    );
    private static final List<String> INDUSTRY_REPORT_TITLE_CUES = List.of(
            "白皮书", "行业报告", "产业报告"
    );
    private static final List<String> PROFILE_CUES = List.of(
            "官网", "简介", "融资", "工商", "天眼", "企查", "公司介绍", "核心产品"
    );
    private static final List<String> REPUTATION_CUES = List.of(
            "加班", "诉讼", "纠纷", "投诉", "维权"
    );
    private static final List<String> TITLE_RISK_TERMS = java.util.stream.Stream
            .of(HIGH_RISK_TERMS, MEDIUM_RISK_TERMS, REPUTATION_CUES).flatMap(List::stream).toList();

    static EvidenceCategory classifyNativeEvidence(String url, String title, String snippet) {
        String domain = extractDomainFromUrl(url).toLowerCase(Locale.ROOT);
        for (String cd : COMMUNITY_DOMAINS) {
            if (domain.equals(cd) || domain.endsWith("." + cd)) {
                return new EvidenceCategory(ScoringModels.DIM_COMPANY_STABILITY, "COMMUNITY");
            }
        }
        String headline = Objects.toString(title, "");
        if (INDUSTRY_REPORT_TITLE_CUES.stream().anyMatch(headline::contains)) {
            return new EvidenceCategory(ScoringModels.DIM_INDUSTRY_OUTLOOK, "INDUSTRY_OUTLOOK");
        }
        for (String rd : REGISTRY_MEDIA_DOMAINS) {
            if (domain.equals(rd) || domain.endsWith("." + rd)) {
                return new EvidenceCategory(ScoringModels.DIM_PROJECT_FUNDING, "COMPANY_PROFILE");
            }
        }
        String combined = headline + " " + Objects.toString(snippet, "");
        for (String cue : INDUSTRY_CUES) {
            if (combined.contains(cue)) {
                return new EvidenceCategory(ScoringModels.DIM_INDUSTRY_OUTLOOK, "INDUSTRY_OUTLOOK");
            }
        }
        for (String cue : PROFILE_CUES) {
            if (combined.contains(cue)) {
                return new EvidenceCategory(ScoringModels.DIM_PROJECT_FUNDING, "COMPANY_PROFILE");
            }
        }
        return new EvidenceCategory(ScoringModels.DIM_COMPANY_STABILITY, "LLM_NATIVE");
    }

    /**
     * 链接仅指向包含目标公司的真实来源：
     * - 来源含摘录（snippet）时，要求原摘录严格包含所引原文且提及目标公司；
     * - 仅含标题的原生联网引用须提及目标公司，并支持红旗描述里的具体风险。
     */
    static String supportedRiskSource(JSONObject item, Map<String, EvidenceItemDto> sources, String companyName) {
        String url = WebSearchService.normalizeValidHttpUrl(item.optString("sourceUrl", item.optString("url", "")));
        EvidenceItemDto source = url != null ? sources.get(url) : null;
        if (source == null) return null;
        boolean hasSnippet = source.getSnippet() != null && !source.getSnippet().isBlank();
        if (hasSnippet) {
            String quote = normalizeCompanyName(item.optString("sourceQuote", ""));
            if (quote.length() < 8 || !mentionsCompany(quote, companyName) || !evidenceText(source).contains(quote)) return null;
            return url;
        }
        return supportsRiskTitle(source.getTitle(), item.optString("title"), item.optString("detail"), companyName)
                ? url : null;
    }

    private static boolean supportsRiskTitle(String sourceTitle, String riskTitle, String riskDetail, String companyName) {
        String title = normalizeCompanyName(sourceTitle);
        if (!mentionsCompany(title, companyName)) return false;
        String claim = normalizeCompanyName(Objects.toString(riskTitle, "") + " " + Objects.toString(riskDetail, ""));
        List<String> claimedTerms = TITLE_RISK_TERMS.stream()
                .filter(term -> findMatchedTerm(claim, List.of(term)) != null)
                .toList();
        return claimedTerms.isEmpty() ? findMatchedTerm(title, TITLE_RISK_TERMS) != null
                : claimedTerms.stream().allMatch(term -> findMatchedTerm(title, List.of(term)) != null);
    }

    /** Rechecks native citations cached before the current title validation and topic classification. */
    static boolean revalidateNativeCitations(List<EvidenceItemDto> evidences, List<RedFlagDto> risks, String companyName) {
        Map<String, EvidenceItemDto> byUrl = new HashMap<>();
        boolean changed = false;
        for (EvidenceItemDto evidence : evidences) {
            if (evidence == null || !evidence.isVerified() || evidence.getUrl() == null) continue;
            byUrl.put(evidence.getUrl(), evidence);
            EvidenceCategory category = classifyNativeEvidence(evidence.getUrl(), evidence.getTitle(), evidence.getSnippet());
            changed |= !Objects.equals(evidence.getDimension(), category.dimension())
                    || !Objects.equals(evidence.getQueryTopic(), category.topic());
            evidence.setDimension(category.dimension());
            evidence.setQueryTopic(category.topic());
        }
        for (RedFlagDto risk : risks) {
            if (risk == null || risk.getSourceUrl() == null) continue;
            EvidenceItemDto evidence = byUrl.get(risk.getSourceUrl());
            if (evidence != null && (evidence.getSnippet() == null || evidence.getSnippet().isBlank())
                    && !supportsRiskTitle(evidence.getTitle(), risk.getTitle(), risk.getDetail(), companyName)) {
                risk.setSourceUrl(null);
                risk.setVerified(false);
                changed = true;
            }
        }
        return changed;
    }

    private static String evidenceText(EvidenceItemDto source) {
        return normalizeCompanyName(Objects.toString(source.getTitle(), "") + " " + Objects.toString(source.getSnippet(), ""));
    }

    private static boolean mentionsCompany(String text, String name) {
        if (text == null || text.isBlank()) return false;
        String lowerText = text.toLowerCase(Locale.ROOT);
        String normalized = normalizeCompanyName(name).toLowerCase(Locale.ROOT);
        if (!normalized.isEmpty() && lowerText.contains(normalized)) return true;
        String core = extractBrandCore(name).toLowerCase(Locale.ROOT);
        return core.length() >= 2 && !core.equals(normalized) && lowerText.contains(core);
    }
    private static final List<String> NEGATION_CONTEXT_PREFIXES = List.of(
            "未见", "未发现", "未发生", "未出现", "暂无", "无明显", "没有", "并未", "从未",
            "不存在", "不涉及", "辟谣", "否认", "不实", "虚假", "零", "无"
    );
    private static final List<String> NEGATION_CONTEXT_SUFFIXES = List.of(
            "不实", "不属实", "不成立", "系谣言", "是谣言", "为谣言", "已辟谣", "遭否认", "被否认"
    );

    private static String findMatchedTerm(String text, List<String> terms) {
        if (text == null || text.isBlank()) return null;
        for (String term : terms) {
            int from = 0;
            while (from < text.length()) {
                int idx = text.indexOf(term, from);
                if (idx < 0) break;
                if (!isNegatedAt(text, idx, idx + term.length())) {
                    return term;
                }
                from = idx + term.length();
            }
        }
        return null;
    }

    private static boolean isNegatedAt(String text, int termIndex, int termEnd) {
        int start = Math.max(0, termIndex - 8);
        String window = text.substring(start, termIndex);
        // 截断到最近一个分句标点之后，避免跨句误判
        int sepIdx = Math.max(
                Math.max(window.lastIndexOf('，'), window.lastIndexOf('。')),
                Math.max(Math.max(window.lastIndexOf('；'), window.lastIndexOf(',')), window.lastIndexOf('.'))
        );
        if (sepIdx >= 0) {
            window = window.substring(sepIdx + 1);
        }
        for (String prefix : NEGATION_CONTEXT_PREFIXES) {
            if (window.contains(prefix)) {
                return true;
            }
        }
        String following = text.substring(termEnd, Math.min(text.length(), termEnd + 8))
                .split("[，。；,.!?！？;]", 2)[0];
        return NEGATION_CONTEXT_SUFFIXES.stream().anyMatch(following::contains);
    }

    private static String buildSearchDigest(List<EvidenceItemDto> evidences, String topic, String fallback) {
        for (EvidenceItemDto ev : evidences) {
            if (topic.equals(ev.getQueryTopic()) && ev.getSnippet() != null && !ev.getSnippet().isBlank()) {
                return truncate(ev.getSnippet(), 160);
            }
        }
        return fallback;
    }

    private static CompanyResearchContext buildLocalFallbackContext(
            String companyName,
            String industry,
            String cityHint,
            int version,
            List<String> warnings
    ) {
        return buildLocalFallbackContext(companyName, industry, cityHint, version, warnings, "", null);
    }

    private static CompanyResearchContext buildLocalFallbackContext(
            String companyName,
            String industry,
            String cityHint,
            int version,
            List<String> warnings,
            String userNotes,
            LocalDateTime userNotesUpdatedAt
    ) {
        String cleanNotes = userNotes != null ? userNotes.trim() : "";
        CompanySnapshotDto snapshot = CompanySnapshotDto.builder()
                .companyName(companyName)
                .industry(industry != null ? industry.trim() : "")
                .cityHint(cityHint != null ? cityHint.trim() : "")
                .businessSummary("未开启联网背调，仅基于平台页面公司简介与在招岗位矩阵进行分析。")
                .fundingAndScale("参考岗位页面标注的融资阶段与人员规模，暂无外部公开融资/财报核验。")
                .reputationSummary("未进行外部公开舆情检索（可在「设置 → 大模型 API 与推理配置」开启模型原生联网背调）。")
                .webSearchEnabled(false)
                .searchProvider(WebSearchService.PROVIDER_NONE)
                .cacheVersion(version)
                .fromCache(false)
                .userNotes(cleanNotes.isEmpty() ? null : cleanNotes)
                .userNotesUpdatedAt(userNotesUpdatedAt)
                .build();
        return new CompanyResearchContext(
                companyName,
                false,
                WebSearchService.PROVIDER_NONE,
                false,
                version,
                null,
                null,
                snapshot,
                Collections.emptyList(),
                Collections.emptyList(),
                warnings, 0, cleanNotes
        );
    }

    public static String normalizeCompanyName(String raw) {
        return raw == null ? "" : raw.trim().replaceAll("\\s+", " ");
    }

    public static CompanySnapshotDto parseSnapshot(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, CompanySnapshotDto.class);
        } catch (Exception e) {
            return null;
        }
    }

    public static List<EvidenceItemDto> parseEvidences(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return MAPPER.readValue(json, new TypeReference<List<EvidenceItemDto>>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    public static List<RedFlagDto> parseRedFlags(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return MAPPER.readValue(json, new TypeReference<List<RedFlagDto>>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}
