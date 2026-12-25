package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ExploreSearchModels;
import com.zeqi.application.scoring.dto.ExploreSearchModels.*;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.TargetedSearchHistoryEntity;
import com.zeqi.application.scoring.entity.UserStarredJobEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.TargetedSearchHistoryMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.PlatformRiskCooldown;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

/**
 * T-44：探索寻岗核心编排服务。
 * <p>
 * 1. 两段式安全检索：先毫秒级扫描本机 6 平台已有岗位；仅在用户明确勾选并触发 liveSearch 时，
 *    调用 {@link TargetedPlatformSearchClient} 只读抓取所选平台第 1 页卡片（默认不落库污染主表）；
 * 2. 合并去重与熟人标记：按 (platform, job_key) 融合本地状态（评分/投递/忽略/首次观测），
 *    对新卡片纯内存跑一遍 0-Key 规则预筛分；按公司搜时自动精确置顶并降权外包噪音；
 * 3. 即时综合数据统计：基于去重聚合样本计算薪资分位、平台对比、门槛分布与高频技能 Top 10；
 * 4. 本机保留最近 10 条搜索记录，支持一键复查；支持用户主动抽样补拉 3-5 条代表岗完整 JD。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExploreSearchService {

    public static final int MAX_HISTORY_RECORDS = 10;
    public static final int LOW_SAMPLE_THRESHOLD = 15;
    private static final int DEFAULT_LIVE_LIMIT_PER_PLATFORM = 20;
    private static final int MAX_SAMPLE_JD_FETCH = 5;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final List<String> OUTSOURCE_HINTS = List.of(
            "外包", "外派", "驻场", "劳务派遣", "人力派遣", "人力资源", "人才服务",
            "猎头", "代招", "委托招聘", "代理招聘", "中软国际", "软通动力", "法本", "博彦", "德科", "科锐", "外企德科", "易宝软件"
    );

    private static final List<String> EXPERIENCE_ORDER = List.of(
            "在校/应届", "经验不限", "1年以内", "1-3年", "3-5年", "5-10年", "10年以上", "未标注"
    );

    private static final List<String> DEGREE_ORDER = List.of(
            "学历不限", "高中/中专", "大专", "本科", "硕士", "博士", "未标注"
    );

    private final TargetedSearchHistoryMapper historyMapper;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private TargetedPlatformSearchClient searchClient;

    @Autowired(required = false)
    private StarredJobService starredJobService;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private JobEvaluationMapper evaluationMapper;

    @Autowired(required = false)
    private PlatformCommSyncService platformCommSyncService;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private javax.sql.DataSource dataSource;

    private javax.sql.DataSource resolveDataSource() {
        if (dataSource != null) return dataSource;
        if (transactionManager instanceof org.springframework.jdbc.datasource.DataSourceTransactionManager dtm) {
            return dtm.getDataSource();
        }
        return null;
    }

    public void setSearchClientForTesting(TargetedPlatformSearchClient client) {
        this.searchClient = client;
    }

    public void setPlatformCommSyncServiceForTesting(PlatformCommSyncService service) {
        this.platformCommSyncService = service;
    }

    public void setPlatformRiskCooldownForTesting(PlatformRiskCooldown cooldown) {
        this.platformRiskCooldown = cooldown;
    }

    public void setEvaluationMapperForTesting(JobEvaluationMapper mapper) {
        this.evaluationMapper = mapper;
    }

    public void setJobTrackServiceForTesting(JobTrackService service) {
        this.jobTrackService = service;
    }

    public void setAdapterRegistryForTesting(PlatformJobAdapterRegistry registry) {
        this.adapterRegistry = registry;
    }

    public List<PlatformReadinessDto> listPlatformReadiness() {
        if (searchClient != null) {
            return searchClient.listPlatformReadiness();
        }
        List<PlatformReadinessDto> fallback = new ArrayList<>();
        for (String p : ScoringModels.ALL_PLATFORMS) {
            boolean isSoe = ScoringModels.PLATFORM_SOE.equals(p);
            fallback.add(PlatformReadinessDto.builder()
                    .platform(p)
                    .displayName(ScoringModels.platformLabel(p))
                    .shortLabel(ScoringModels.platformShortLabel(p))
                    .supportsLiveSearch(!isSoe)
                    .requiresLogin(!isSoe && !ScoringModels.PLATFORM_WPIN.equals(p))
                    .readyForLiveSearch(false)
                    .statusText(isSoe ? "免登录定时公开源，直接检索本地库" : "浏览器搜索客户端未就绪")
                    .build());
        }
        return fallback;
    }

    /**
     * 执行两段式探索寻岗。
     */
    public TargetedSearchResponse search(TargetedSearchRequest req) {
        if (req == null) throw new IllegalArgumentException("搜索请求不能为空");
        String company = safeTrim(req.getCompany());
        String role = safeTrim(req.getRole());
        String city = safeTrim(req.getCity());
        if (company.isEmpty() && role.isEmpty()) {
            throw new IllegalArgumentException("请至少填写「公司名」或「岗位关键词」之一");
        }
        String queryText = buildCombinedQuery(company, role);
        Long trackId = req.getTrackId() != null && req.getTrackId() > 0 ? req.getTrackId() : null;
        PreferenceProfileDto profile = resolveProfile(trackId);
        Map<String, UserStarredJobEntity> starredMap = starredJobService != null
                ? starredJobService.loadAllStarredByCompositeKey()
                : Collections.emptyMap();

        // 1. 预加载本机 6 平台全量索引（按 (platform|jobKey) 索引，用于秒搜 + 实时卡片熟人比对）
        Map<String, CanonicalJob> localByComposite = new LinkedHashMap<>();
        Map<String, List<CanonicalJob>> localHitsByPlatform = new LinkedHashMap<>();
        for (String p : ScoringModels.ALL_PLATFORMS) {
            localHitsByPlatform.put(p, new ArrayList<>());
        }
        if (adapterRegistry != null) {
            for (PlatformJobAdapter adapter : adapterRegistry.listAllAdapters()) {
                String p = adapter.platform();
                List<CanonicalJob> rows = adapter.listAllJobs();
                if (rows == null) continue;
                for (CanonicalJob job : rows) {
                    if (job == null) continue;
                    String key = isNonBlank(job.getJobKey()) ? job.getJobKey().trim()
                            : (job.getId() != null ? "row:" + job.getId() : "");
                    if (key.isEmpty()) continue;
                    localByComposite.putIfAbsent(StarredJobService.compositeKey(p, key), job);
                    if (matchesLocalQuery(job, company, role, city)) {
                        localHitsByPlatform.computeIfAbsent(p, k -> new ArrayList<>()).add(job);
                    }
                }
            }
        }

        // 预加载本机已有预筛评分与链接失效态（仅查实际命中本地岗位的平台，跳过 0 命中与免登录央国企平台）
        Map<String, JobEvaluationEntity> localPreEvalMap = loadPreScreenEvalMap(trackId);
        Map<String, Map<Long, com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView>> linkStatusByPlatform = new LinkedHashMap<>();
        javax.sql.DataSource ds = resolveDataSource();
        if (ds != null && !localHitsByPlatform.isEmpty()) {
            for (Map.Entry<String, List<CanonicalJob>> entry : localHitsByPlatform.entrySet()) {
                String p = entry.getKey();
                if (entry.getValue() == null || entry.getValue().isEmpty() || ScoringModels.PLATFORM_SOE.equals(p)) {
                    continue;
                }
                linkStatusByPlatform.put(p, com.zeqi.application.scoring.platform.SqlPlatformTableHelper.loadJobLinkStatusMap(ds, p));
            }
        }

        // 2. 放入本机命中集合
        Map<String, ExploreJobItemDto> mergedByKey = new LinkedHashMap<>();
        int totalLocalHits = 0;
        for (Map.Entry<String, List<CanonicalJob>> entry : localHitsByPlatform.entrySet()) {
            String p = entry.getKey();
            var platformLinkMap = linkStatusByPlatform.getOrDefault(p, Map.of());
            for (CanonicalJob job : entry.getValue()) {
                String key = isNonBlank(job.getJobKey()) ? job.getJobKey().trim() : "row:" + job.getId();
                String ck = StarredJobService.compositeKey(p, key);
                ExploreJobItemDto dto = buildFromLocalJob(p, key, job, localPreEvalMap.get(ck), starredMap.get(ck), platformLinkMap);
                applyRelevanceAndNoise(dto, company, role);
                mergedByKey.putIfAbsent(ck, dto);
                totalLocalHits++;
            }
        }

        // 3. 若用户明确勾选了实时查找，仅对选中平台发起只读首页抓取
        List<String> requestedLivePlatforms = normalizeSelectedPlatforms(req.getPlatforms());
        int maxPerPlatform = req.getMaxPerPlatform() != null && req.getMaxPerPlatform() > 0
                ? Math.min(25, req.getMaxPerPlatform())
                : DEFAULT_LIVE_LIMIT_PER_PLATFORM;
        Map<String, PlatformSearchStatusDto> statusMap = new LinkedHashMap<>();
        for (String p : ScoringModels.ALL_PLATFORMS) {
            int localCount = localHitsByPlatform.getOrDefault(p, List.of()).size();
            statusMap.put(p, PlatformSearchStatusDto.builder()
                    .platform(p)
                    .displayName(ScoringModels.platformLabel(p))
                    .shortLabel(ScoringModels.platformShortLabel(p))
                    .status(ExploreSearchModels.STATUS_LOCAL_ONLY)
                    .localHitCount(localCount)
                    .liveHitCount(0)
                    .elapsedMs(0L)
                    .message(localCount > 0 ? "本机命中 " + localCount + " 条" : "本机暂未命中")
                    .build());
        }

        int totalLiveNew = 0;
        if (req.isLiveSearch() && !requestedLivePlatforms.isEmpty()) {
            for (String p : requestedLivePlatforms) {
                int localCount = localHitsByPlatform.getOrDefault(p, List.of()).size();
                if (searchClient == null) {
                    statusMap.put(p, PlatformSearchStatusDto.builder()
                            .platform(p)
                            .displayName(ScoringModels.platformLabel(p))
                            .shortLabel(ScoringModels.platformShortLabel(p))
                            .status(ExploreSearchModels.STATUS_ERROR)
                            .localHitCount(localCount)
                            .liveHitCount(0)
                            .elapsedMs(0L)
                            .message("实时搜索客户端未就绪")
                            .build());
                    continue;
                }
                TargetedPlatformSearchClient.LivePlatformSearchResult res =
                        searchClient.searchPlatformFirstPage(p, queryText, city, maxPerPlatform);
                List<ExploreJobItemDto> liveList = res != null && res.items() != null ? res.items() : List.of();
                int liveCount = liveList.size();
                int platformLiveNew = 0;
                int platformLiveOverlap = 0;
                for (ExploreJobItemDto liveItem : liveList) {
                    if (liveItem == null || !isNonBlank(liveItem.getJobKey())) continue;
                    String normP = ScoringModels.normalizePlatform(liveItem.getPlatform());
                    String ck = StarredJobService.compositeKey(normP, liveItem.getJobKey());
                    CanonicalJob localExisting = localByComposite.get(ck);
                    ExploreJobItemDto merged = mergedByKey.get(ck);

                    if (merged != null) {
                        // 本机搜索已命中 + 实时再次出现 → 标记 BOTH，合并更新鲜的展示与时效字段后重算排名
                        merged.setSourceOrigin(ExploreSearchModels.ORIGIN_BOTH);
                        platformLiveOverlap++;
                        mergeLiveFieldsIntoLocalDto(merged, liveItem);
                        applyRelevanceAndNoise(merged, company, role);
                    } else if (localExisting != null) {
                        // 本机存在该记录（可能因城市或词未命中本地过滤），补齐熟人徽章并标 BOTH（按需懒加载该平台链接失效态）
                        var lazyLinkMap = linkStatusByPlatform.computeIfAbsent(normP, plat ->
                                ds != null && !ScoringModels.PLATFORM_SOE.equals(plat)
                                        ? com.zeqi.application.scoring.platform.SqlPlatformTableHelper.loadJobLinkStatusMap(ds, plat)
                                        : Map.of());
                        ExploreJobItemDto hydrated = buildFromLocalJob(
                                normP, liveItem.getJobKey(), localExisting, localPreEvalMap.get(ck), starredMap.get(ck),
                                lazyLinkMap);
                        hydrated.setSourceOrigin(ExploreSearchModels.ORIGIN_BOTH);
                        platformLiveOverlap++;
                        mergeLiveFieldsIntoLocalDto(hydrated, liveItem);
                        applyRelevanceAndNoise(hydrated, company, role);
                        mergedByKey.put(ck, hydrated);
                    } else {
                        // 全新实时卡片：不落库，纯内存跑 0-Key 规则预筛预览分
                        enrichLiveCandidateWithPreview(liveItem, profile, starredMap.get(ck));
                        applyRelevanceAndNoise(liveItem, company, role);
                        mergedByKey.put(ck, liveItem);
                        totalLiveNew++;
                        platformLiveNew++;
                    }
                }
                String statusMsg = res != null ? res.message() : "查询无响应";
                if (res != null && ExploreSearchModels.STATUS_SUCCESS.equals(res.status()) && liveCount > 0) {
                    if (platformLiveNew > 0 && platformLiveOverlap > 0) {
                        statusMsg = statusMsg + "（新增 " + platformLiveNew + " 条，" + platformLiveOverlap + " 条已在本地库）";
                    } else if (platformLiveNew > 0) {
                        statusMsg = statusMsg + "（新增 " + platformLiveNew + " 条）";
                    } else if (platformLiveOverlap > 0) {
                        statusMsg = statusMsg + "（均已在本地库）";
                    }
                }
                statusMap.put(p, PlatformSearchStatusDto.builder()
                        .platform(p)
                        .displayName(ScoringModels.platformLabel(p))
                        .shortLabel(ScoringModels.platformShortLabel(p))
                        .status(res != null ? res.status() : ExploreSearchModels.STATUS_ERROR)
                        .localHitCount(localCount)
                        .liveHitCount(liveCount)
                        .elapsedMs(res != null ? res.elapsedMs() : 0L)
                        .message(statusMsg)
                        .build());
            }
        }

        // 4. 综合排序：精确命中优先 → 非外包噪音优先 → 综合分（本地分/预览分）降序 → 已在本地/星标优先
        List<ExploreJobItemDto> finalItems = new ArrayList<>(mergedByKey.values());
        finalItems.sort(Comparator
                .comparing(ExploreJobItemDto::isOutsourceSuspect)
                .thenComparing(Comparator.comparingInt(ExploreJobItemDto::getRelevanceRank).reversed())
                .thenComparing(Comparator.comparingDouble(ExploreSearchService::effectiveDisplayScore).reversed())
                .thenComparing(ExploreJobItemDto::isStarred, Comparator.reverseOrder()));

        // 5. 即时综合数据统计（0-Key）
        ExploreSearchAnalyticsDto analytics = computeAnalytics(finalItems);

        // 6. 写入最近 10 条历史
        recordHistory(company, role, city, trackId, requestedLivePlatforms, totalLocalHits, totalLiveNew);
        List<SearchHistoryItemDto> history = listHistory();

        return TargetedSearchResponse.builder()
                .company(company)
                .role(role)
                .city(city)
                .trackId(trackId)
                .liveSearch(req.isLiveSearch())
                .searchQueryText(queryText)
                .platformStatuses(new ArrayList<>(statusMap.values()))
                .items(finalItems)
                .analytics(analytics)
                .history(history)
                .generatedAt(LocalDateTime.now())
                .build();
    }

    /**
     * T-47 档位 2 前置：用户主动触发，抽样收录并只读拉取最多 3–5 条代表岗的完整 JD 正文。
     */
    public SampleJdFetchResponse fetchSampleJds(SampleJdFetchRequest req) {
        if (req == null || req.getCandidates() == null || req.getCandidates().isEmpty()) {
            throw new IllegalArgumentException("请选择至少 1 条需要补拉完整 JD 的岗位");
        }
        int limit = Math.max(1, Math.min(MAX_SAMPLE_JD_FETCH,
                req.getMaxSamples() != null && req.getMaxSamples() > 0 ? req.getMaxSamples() : MAX_SAMPLE_JD_FETCH));
        List<ExploreJobItemDto> targets = pickRepresentativeSamples(req.getCandidates(), limit);
        List<SampleJdFetchItemResult> results = new ArrayList<>();
        Map<String, String> blockedPlatformReasons = new HashMap<>();
        int successCount = 0;
        int closedCount = 0;

        for (ExploreJobItemDto cand : targets) {
            String p = ScoringModels.normalizePlatform(cand.getPlatform());
            if (cand.isHasFullJd() && isNonBlank(cand.getJobDescription())) {
                successCount++;
                results.add(SampleJdFetchItemResult.builder()
                        .platform(p)
                        .jobKey(cand.getJobKey())
                        .localRowId(cand.getLocalRowId())
                        .companyName(cand.getCompanyName())
                        .jobName(cand.getJobName())
                        .fetched(true)
                        .closed(false)
                        .jdLength(cand.getJobDescription().trim().length())
                        .message("已有完整 JD，已直接复用")
                        .jobDescription(cand.getJobDescription())
                        .degree(cand.getDegree())
                        .localScore(cand.getLocalScore())
                        .localGrade(cand.getLocalGrade())
                        .build());
                continue;
            }
            if (ScoringModels.PLATFORM_SOE.equals(p)) {
                results.add(SampleJdFetchItemResult.builder()
                        .platform(p)
                        .jobKey(cand.getJobKey())
                        .localRowId(cand.getLocalRowId())
                        .companyName(cand.getCompanyName())
                        .jobName(cand.getJobName())
                        .fetched(false)
                        .closed(false)
                        .jdLength(cand.getJobDescription() != null ? cand.getJobDescription().length() : 0)
                        .message("央国企公开源暂不支持详情页补拉")
                        .jobDescription(cand.getJobDescription())
                        .build());
                continue;
            }
            if (blockedPlatformReasons.containsKey(p)) {
                results.add(SampleJdFetchItemResult.builder()
                        .platform(p)
                        .jobKey(cand.getJobKey())
                        .localRowId(cand.getLocalRowId())
                        .companyName(cand.getCompanyName())
                        .jobName(cand.getJobName())
                        .fetched(false)
                        .closed(false)
                        .message("同平台已暂停补拉：" + blockedPlatformReasons.get(p))
                        .build());
                continue;
            }
            if (platformRiskCooldown != null && platformRiskCooldown.isActive(p, Instant.now())) {
                String reason = ScoringModels.platformLabel(p) + "处于风控冷却保护期，已停止本平台剩余抽样";
                blockedPlatformReasons.put(p, reason);
                results.add(SampleJdFetchItemResult.builder()
                        .platform(p)
                        .jobKey(cand.getJobKey())
                        .localRowId(cand.getLocalRowId())
                        .companyName(cand.getCompanyName())
                        .jobName(cand.getJobName())
                        .fetched(false)
                        .closed(false)
                        .message(reason)
                        .build());
                continue;
            }
            try {
                // 先确保岗位在对应平台表中有行（star=false，不强行加入关注）
                Long rowId = cand.getLocalRowId();
                if (rowId == null && starredJobService != null) {
                    StarredJobService.IngestResult ingested = starredJobService.ingestCandidate(
                            IngestAndStarRequest.builder()
                                    .candidate(cand)
                                    .trackId(req.getTrackId())
                                    .searchKeyword(req.getSearchKeyword())
                                    .star(false)
                                    .build()
                    );
                    rowId = ingested.sourceRowId();
                }
                if (rowId == null || platformCommSyncService == null) {
                    results.add(SampleJdFetchItemResult.builder()
                            .platform(p)
                            .jobKey(cand.getJobKey())
                            .companyName(cand.getCompanyName())
                            .jobName(cand.getJobName())
                            .fetched(false)
                            .message("详情补拉服务未就绪")
                            .build());
                    continue;
                }
                PlatformCommSyncService.LocalJobJdFetchResult fetchRes =
                        platformCommSyncService.fetchLocalJobOriginalJd(p, rowId, req.getTrackId());
                String jd = fetchRes.item() != null ? fetchRes.item().getJobDescription() : null;
                boolean ok = fetchRes.fetched() && isNonBlank(jd);
                if (ok) successCount++;
                if (fetchRes.closed()) closedCount++;
                var preSummary = fetchRes.item() != null ? fetchRes.item().getPreScreen() : null;
                results.add(SampleJdFetchItemResult.builder()
                        .platform(p)
                        .jobKey(cand.getJobKey())
                        .localRowId(rowId)
                        .companyName(cand.getCompanyName())
                        .jobName(cand.getJobName())
                        .fetched(ok)
                        .closed(fetchRes.closed())
                        .jdLength(jd != null ? jd.trim().length() : 0)
                        .message(fetchRes.message())
                        .jobDescription(jd)
                        .degree(fetchRes.item() != null ? fetchRes.item().getDegree() : null)
                        .localScore(preSummary != null ? preSummary.getTotalScore() : null)
                        .localGrade(preSummary != null ? preSummary.getGrade() : null)
                        .build());
            } catch (Exception e) {
                String errMsg = e.getMessage() != null ? e.getMessage() : "拉取失败";
                log.warn("抽样补拉岗位 JD 失败 (platform={}, job={}): {}", p, cand.getJobName(), errMsg);
                if (isPlatformBlockFailure(p, e, errMsg)) {
                    blockedPlatformReasons.put(p, errMsg);
                }
                results.add(SampleJdFetchItemResult.builder()
                        .platform(p)
                        .jobKey(cand.getJobKey())
                        .localRowId(cand.getLocalRowId())
                        .companyName(cand.getCompanyName())
                        .jobName(cand.getJobName())
                        .fetched(false)
                        .closed(false)
                        .message(errMsg)
                        .build());
            }
        }

        return SampleJdFetchResponse.builder()
                .attemptedCount(targets.size())
                .successCount(successCount)
                .closedCount(closedCount)
                .results(results)
                .build();
    }

    /**
     * 计算聚合结果的 0-Key 即时综合数据图表。
     */
    public static ExploreSearchAnalyticsDto computeAnalytics(List<ExploreJobItemDto> items) {
        if (items == null || items.isEmpty()) {
            return ExploreSearchAnalyticsDto.builder()
                    .totalCount(0)
                    .lowSampleWarning(true)
                    .lowSampleMessage("暂无符合条件的岗位样本")
                    .build();
        }

        int total = items.size();
        Set<String> platforms = new LinkedHashSet<>();
        int localObserved = 0;
        int liveNew = 0;
        int jdCoverage = 0;

        List<Double> validSalaries = new ArrayList<>();
        Map<String, List<Double>> salariesByPlatform = new LinkedHashMap<>();
        Map<String, Integer> countByPlatform = new LinkedHashMap<>();
        Map<String, Integer> salaryBucketMap = new LinkedHashMap<>();
        for (String b : List.of("8K以下", "8-12K", "12-18K", "18-25K", "25-35K", "35K以上")) {
            salaryBucketMap.put(b, 0);
        }
        Map<String, Integer> expMap = new LinkedHashMap<>();
        Map<String, Integer> degMap = new LinkedHashMap<>();
        Map<String, Integer> skillMap = new HashMap<>();
        Map<String, Integer> cityMap = new HashMap<>();

        for (ExploreJobItemDto item : items) {
            if (item == null) continue;
            String p = isNonBlank(item.getPlatform()) ? item.getPlatform() : ScoringModels.PLATFORM_BOSS;
            platforms.add(p);
            countByPlatform.merge(p, 1, Integer::sum);

            if (item.isLocalExists()) localObserved++;
            if (ExploreSearchModels.ORIGIN_LIVE.equals(item.getSourceOrigin())) liveNew++;
            if (item.isHasFullJd()) jdCoverage++;

            Double medK = item.getParsedSalaryMedianK();
            if (medK == null && isNonBlank(item.getSalary())) {
                BossService.SalaryInfo sInfo = BossService.parseSalary(item.getSalary());
                if (sInfo != null) medK = sInfo.medianK;
            }
            if (medK != null && medK > 0 && medK <= 500) {
                validSalaries.add(medK);
                salariesByPlatform.computeIfAbsent(p, k -> new ArrayList<>()).add(medK);
                salaryBucketMap.merge(classifySalaryBucket(medK), 1, Integer::sum);
            }

            expMap.merge(normalizeExperienceBucket(item.getExperience()), 1, Integer::sum);
            degMap.merge(normalizeDegreeBucket(item.getDegree()), 1, Integer::sum);

            String cityLabel = extractCityLabel(item.getLocation());
            if (!cityLabel.isEmpty()) {
                cityMap.merge(cityLabel, 1, Integer::sum);
            }

            // 提取高频技能与标签（融合 CrossIndustrySkillCatalog 217 词库 + 平台标签）
            Set<String> jobSkillSet = new LinkedHashSet<>();
            StringBuilder textBuf = new StringBuilder();
            if (isNonBlank(item.getJobName())) textBuf.append(item.getJobName()).append(' ');
            if (isNonBlank(item.getJobDescription())) textBuf.append(item.getJobDescription()).append(' ');
            if (item.getJobLabels() != null) {
                for (String lbl : item.getJobLabels()) {
                    if (isNonBlank(lbl)) {
                        String clean = lbl.trim();
                        textBuf.append(clean).append(' ');
                        if (isMeaningfulSkillLabel(clean)) {
                            jobSkillSet.add(clean);
                        }
                    }
                }
            }
            for (String catalogSkill : CrossIndustrySkillCatalog.extractSkillsFromText(textBuf.toString(), 8)) {
                if (isNonBlank(catalogSkill)) {
                    jobSkillSet.add(catalogSkill.trim());
                }
            }
            for (String s : jobSkillSet) {
                skillMap.merge(s, 1, Integer::sum);
            }
        }

        Collections.sort(validSalaries);
        Double p25 = percentile(validSalaries, 0.25);
        Double median = percentile(validSalaries, 0.50);
        Double p75 = percentile(validSalaries, 0.75);
        boolean lowSample = validSalaries.size() < LOW_SAMPLE_THRESHOLD;
        String lowMsg = lowSample
                ? (validSalaries.isEmpty()
                ? "当前结果缺少可解析的月薪标价，薪资分位暂不可用"
                : "当前有效薪资样本为 " + validSalaries.size() + " 条（少于 " + LOW_SAMPLE_THRESHOLD + " 条），分位仅供趋势观察")
                : "";

        List<BucketCountDto> salaryBuckets = new ArrayList<>();
        int salDenom = Math.max(1, validSalaries.size());
        for (Map.Entry<String, Integer> e : salaryBucketMap.entrySet()) {
            salaryBuckets.add(BucketCountDto.builder()
                    .label(e.getKey())
                    .count(e.getValue())
                    .ratio(round1(e.getValue() * 100.0 / salDenom))
                    .build());
        }

        List<PlatformComparisonDto> platformComparisons = new ArrayList<>();
        for (String p : ScoringModels.ALL_PLATFORMS) {
            Integer cnt = countByPlatform.get(p);
            if (cnt == null || cnt <= 0) continue;
            List<Double> pSals = salariesByPlatform.getOrDefault(p, List.of());
            List<Double> sorted = new ArrayList<>(pSals);
            Collections.sort(sorted);
            platformComparisons.add(PlatformComparisonDto.builder()
                    .platform(p)
                    .platformLabel(ScoringModels.platformShortLabel(p))
                    .jobCount(cnt)
                    .salaryValidCount(sorted.size())
                    .salaryMedianK(percentile(sorted, 0.50))
                    .salaryMinK(sorted.isEmpty() ? null : round1(sorted.get(0)))
                    .salaryMaxK(sorted.isEmpty() ? null : round1(sorted.get(sorted.size() - 1)))
                    .build());
        }

        return ExploreSearchAnalyticsDto.builder()
                .totalCount(total)
                .platformCount(platforms.size())
                .localObservedCount(localObserved)
                .liveNewCount(liveNew)
                .jdCoverageCount(jdCoverage)
                .salaryValidCount(validSalaries.size())
                .salaryP25K(p25)
                .salaryMedianK(median)
                .salaryP75K(p75)
                .lowSampleWarning(lowSample)
                .lowSampleMessage(lowMsg)
                .salaryBuckets(salaryBuckets)
                .platformComparisons(platformComparisons)
                .experienceBuckets(toOrderedBuckets(expMap, EXPERIENCE_ORDER, total))
                .degreeBuckets(toOrderedBuckets(degMap, DEGREE_ORDER, total))
                .topSkills(toTopBuckets(skillMap, total, 12))
                .topCities(toTopBuckets(cityMap, total, 8))
                .build();
    }

    // ==================== 最近 10 条搜索历史 ====================

    public List<SearchHistoryItemDto> listHistory() {
        if (historyMapper == null) return Collections.emptyList();
        List<TargetedSearchHistoryEntity> rows = historyMapper.selectList(
                new QueryWrapper<TargetedSearchHistoryEntity>()
                        .orderByDesc("last_searched_at", "id")
                        .last("LIMIT " + MAX_HISTORY_RECORDS)
        );
        if (rows == null || rows.isEmpty()) return Collections.emptyList();
        List<SearchHistoryItemDto> out = new ArrayList<>(rows.size());
        for (TargetedSearchHistoryEntity row : rows) {
            if (row == null) continue;
            out.add(SearchHistoryItemDto.builder()
                    .id(row.getId())
                    .companyQuery(row.getCompanyQuery())
                    .roleQuery(row.getRoleQuery())
                    .cityQuery(row.getCityQuery())
                    .trackId(row.getTrackId())
                    .selectedPlatforms(parseStringListJson(row.getSelectedPlatformsJson()))
                    .localHitCount(row.getLocalHitCount() != null ? row.getLocalHitCount() : 0)
                    .liveHitCount(row.getLiveHitCount() != null ? row.getLiveHitCount() : 0)
                    .lastSearchedAt(row.getLastSearchedAt())
                    .build());
        }
        return out;
    }

    public boolean deleteHistory(Long id) {
        if (historyMapper == null || id == null) return false;
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::acquireHistoryWriteLock,
                () -> historyMapper.deleteById(id) > 0
        );
    }

    public void clearHistory() {
        if (historyMapper == null) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::acquireHistoryWriteLock,
                () -> {
                    historyMapper.delete(null);
                    return null;
                }
        );
    }

    private void recordHistory(
            String company, String role, String city, Long trackId,
            List<String> platforms, int localHits, int liveHits
    ) {
        if (historyMapper == null) return;
        try {
            ScoringWriteLock.executeInWriteTransaction(
                    transactionManager,
                    this::acquireHistoryWriteLock,
                    () -> {
                        LocalDateTime now = LocalDateTime.now();
                        List<TargetedSearchHistoryEntity> all = historyMapper.selectList(
                                new QueryWrapper<TargetedSearchHistoryEntity>().orderByDesc("last_searched_at", "id")
                        );
                        TargetedSearchHistoryEntity matched = null;
                        if (all != null) {
                            for (TargetedSearchHistoryEntity row : all) {
                                if (equalsIgnoreCaseTrim(row.getCompanyQuery(), company)
                                        && equalsIgnoreCaseTrim(row.getRoleQuery(), role)
                                        && equalsIgnoreCaseTrim(row.getCityQuery(), city)) {
                                    matched = row;
                                    break;
                                }
                            }
                        }
                        String platformsJson = writeJson(platforms);
                        if (matched != null) {
                            matched.setTrackId(trackId);
                            if (platforms != null && !platforms.isEmpty()) {
                                matched.setSelectedPlatformsJson(platformsJson);
                            }
                            matched.setLocalHitCount(localHits);
                            matched.setLiveHitCount(liveHits);
                            matched.setLastSearchedAt(now);
                            historyMapper.updateById(matched);
                        } else {
                            TargetedSearchHistoryEntity entity = new TargetedSearchHistoryEntity();
                            entity.setCompanyQuery(company.isEmpty() ? null : company);
                            entity.setRoleQuery(role.isEmpty() ? null : role);
                            entity.setCityQuery(city.isEmpty() ? null : city);
                            entity.setTrackId(trackId);
                            entity.setSelectedPlatformsJson(platformsJson);
                            entity.setLocalHitCount(localHits);
                            entity.setLiveHitCount(liveHits);
                            entity.setLastSearchedAt(now);
                            entity.setCreatedAt(now);
                            historyMapper.insert(entity);
                        }

                        // 严格截断只保留最近 10 条
                        List<TargetedSearchHistoryEntity> refreshed = historyMapper.selectList(
                                new QueryWrapper<TargetedSearchHistoryEntity>().orderByDesc("last_searched_at", "id")
                        );
                        if (refreshed != null && refreshed.size() > MAX_HISTORY_RECORDS) {
                            for (int i = MAX_HISTORY_RECORDS; i < refreshed.size(); i++) {
                                Long oldId = refreshed.get(i).getId();
                                if (oldId != null) historyMapper.deleteById(oldId);
                            }
                        }
                        return null;
                    }
            );
        } catch (Exception e) {
            log.debug("记录定向寻岗历史失败: {}", e.getMessage());
        }
    }

    private void acquireHistoryWriteLock() {
        historyMapper.update(null, new UpdateWrapper<TargetedSearchHistoryEntity>().setSql("id = id").apply("1 = 0"));
    }

    // ==================== 内部匹配、预览评分与排序逻辑 ====================

    private ExploreJobItemDto buildFromLocalJob(
            String platform,
            String jobKey,
            CanonicalJob job,
            JobEvaluationEntity eval,
            UserStarredJobEntity star
    ) {
        return buildFromLocalJob(platform, jobKey, job, eval, star, Map.of());
    }

    private ExploreJobItemDto buildFromLocalJob(
            String platform,
            String jobKey,
            CanonicalJob job,
            JobEvaluationEntity eval,
            UserStarredJobEntity star,
            Map<Long, com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView> linkStatusMap
    ) {
        BossService.SalaryInfo sInfo = BossService.parseSalary(job.getSalary());
        boolean objectiveClosed = BossService.OBS_CLOSED_CONFIRMED.equals(job.getObservationStatus())
                || BossService.isClosedRecruitmentStatus(job.getRecruitmentStatus());
        boolean hardManualClosed = Integer.valueOf(BossService.ARCHIVE_MANUAL_CLOSED).equals(job.getUserArchived());
        boolean closed = objectiveClosed || hardManualClosed;
        var linkView = (linkStatusMap != null && job.getId() != null)
                ? linkStatusMap.getOrDefault(job.getId(), com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView.NONE)
                : com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView.NONE;
        boolean linkInvalid = !objectiveClosed && linkView.linkInvalid();
        String fallbackUrl = com.zeqi.application.scoring.platform.SqlPlatformTableHelper.resolveFallbackExternalUrl(
                platform, job.getJobUrl(), linkInvalid, objectiveClosed, hardManualClosed, linkView.zhilianHasImChat());
        boolean ignored = Integer.valueOf(1).equals(job.getUserIgnored())
                || BossService.OBS_IGNORED.equals(job.getObservationStatus());
        boolean hasJd;
        if (Boolean.TRUE.equals(job.getJdComplete())) {
            hasJd = isNonBlank(job.getJobDescription());
        } else if (Boolean.FALSE.equals(job.getJdComplete())) {
            hasJd = false;
        } else {
            hasJd = isNonBlank(job.getJobDescription())
                    && (job.getLastDetailFetchedAt() != null || job.getJobDescription().trim().length() >= 60);
        }
        String jdForDegree = Boolean.FALSE.equals(job.getJdComplete()) ? null : job.getJobDescription();
        String effectiveDegree = PreScreenScoringService.resolveEffectiveDegree(
                job.getDegree(), job.getJobName(), jdForDegree, job.getEntryType());
        return ExploreJobItemDto.builder()
                .platform(platform)
                .platformLabel(ScoringModels.platformLabel(platform))
                .jobKey(jobKey)
                .localRowId(job.getId())
                .encryptId(job.getEncryptId())
                .encryptUserId(job.getEncryptUserId())
                .companyName(job.getCompanyName())
                .jobName(job.getJobName())
                .salary(job.getSalary())
                .parsedSalaryMedianK(sInfo != null ? sInfo.medianK : null)
                .location(job.getLocation())
                .district(job.getBusinessDistrict())
                .experience(job.getExperience())
                .degree(effectiveDegree.isBlank() ? null : effectiveDegree)
                .rawDegree(safeTrim(job.getDegree()))
                .industry(job.getIndustry())
                .companyScale(job.getCompanyScale())
                .financingStage(job.getFinancingStage())
                .companyAddress(job.getCompanyAddress())
                .hrName(job.getHrName())
                .hrPosition(job.getHrPosition())
                .hrActiveStatus(job.getHrActiveStatus())
                .jobDescription(job.getJobDescription())
                .hasFullJd(hasJd)
                .jobLabels(PreScreenScoringService.parseStringList(job.getJobLabels()))
                .jobUrl(job.getJobUrl())
                .longitude(job.getLongitude())
                .latitude(job.getLatitude())
                .sourceOrigin(ExploreSearchModels.ORIGIN_LOCAL)
                .localExists(true)
                .localDeliveryStatus(isNonBlank(job.getDeliveryStatus()) ? job.getDeliveryStatus() : "未投递")
                .localObservationStatus(job.getObservationStatus())
                .localIgnored(ignored)
                .localClosed(closed)
                .linkInvalid(linkInvalid)
                .linkInvalidNote(linkInvalid ? linkView.note() : null)
                .linkFallback(fallbackUrl != null)
                .fallbackExternalUrl(fallbackUrl)
                .localFirstSeenAt(job.getFirstSeenAt())
                .localLastSeenAt(job.getLastSeenAt())
                .publishedAt(job.getPublishedAt())
                .deadlineAt(job.getDeadlineAt())
                .entryType(job.getEntryType())
                .localScore(eval != null ? eval.getTotalScore() : null)
                .localGrade(eval != null ? eval.getGrade() : null)
                .starred(star != null)
                .starredAt(star != null ? star.getCreatedAt() : null)
                .build();
    }

    private static void mergeLiveFieldsIntoLocalDto(ExploreJobItemDto target, ExploreJobItemDto liveItem) {
        if (target == null || liveItem == null) return;
        if (!isNonBlank(target.getSalary()) && isNonBlank(liveItem.getSalary())) {
            target.setSalary(liveItem.getSalary());
            target.setParsedSalaryMedianK(liveItem.getParsedSalaryMedianK());
        }
        if (!isNonBlank(target.getHrActiveStatus()) && isNonBlank(liveItem.getHrActiveStatus())) {
            target.setHrActiveStatus(liveItem.getHrActiveStatus());
        }
        if (!target.isHasFullJd() && liveItem.isHasFullJd()) {
            target.setJobDescription(liveItem.getJobDescription());
            target.setHasFullJd(true);
        }
        // 实时识别为公告时允许纠正历史误标为 JOB 的记录
        if ("NOTICE".equalsIgnoreCase(liveItem.getEntryType())) {
            target.setEntryType(liveItem.getEntryType());
        } else if (!isNonBlank(target.getEntryType()) && isNonBlank(liveItem.getEntryType())) {
            target.setEntryType(liveItem.getEntryType());
        }
        if (liveItem.getPublishedAt() != null
                && (target.getPublishedAt() == null || liveItem.getPublishedAt().isAfter(target.getPublishedAt()))) {
            target.setPublishedAt(liveItem.getPublishedAt());
        }
        if (liveItem.getDeadlineAt() != null
                && (target.getDeadlineAt() == null || liveItem.getDeadlineAt().isAfter(target.getDeadlineAt()))) {
            target.setDeadlineAt(liveItem.getDeadlineAt());
        }
        String liveRawDeg = liveItem.getRawDegree() != null ? liveItem.getRawDegree().trim() : safeTrim(liveItem.getDegree());
        String targetRawDeg = target.getRawDegree() != null ? target.getRawDegree().trim() : safeTrim(target.getDegree());
        String effectiveRawDeg = isNonBlank(liveRawDeg) && !PreScreenScoringService.isBlankOrUnrestrictedDegree(liveRawDeg)
                ? liveRawDeg
                : (isNonBlank(targetRawDeg) ? targetRawDeg : liveRawDeg);
        target.setRawDegree(effectiveRawDeg);
        String jdForDegree = target.isHasFullJd() ? target.getJobDescription() : null;
        String resolvedDegree = PreScreenScoringService.resolveEffectiveDegree(
                effectiveRawDeg, target.getJobName(), jdForDegree, target.getEntryType());
        target.setDegree(resolvedDegree.isBlank() ? null : resolvedDegree);
    }

    private void enrichLiveCandidateWithPreview(
            ExploreJobItemDto item,
            PreferenceProfileDto profile,
            UserStarredJobEntity star
    ) {
        item.setLocalExists(false);
        item.setStarred(star != null);
        item.setStarredAt(star != null ? star.getCreatedAt() : null);
        // 明确用空字符串区分「源站确无学历」与「旧调用未传 rawDegree」，防止推断值回流覆盖源数据
        String rawDeg = item.getRawDegree() != null ? item.getRawDegree().trim() : safeTrim(item.getDegree());
        item.setRawDegree(rawDeg);
        // 展示学历与预览打分共用同一完整正文开关，杜绝卡片展示与预览否决口径打架
        String resolvedDegree = PreScreenScoringService.resolveEffectiveDegree(
                rawDeg, item.getJobName(), item.isHasFullJd() ? item.getJobDescription() : null, item.getEntryType());
        item.setDegree(resolvedDegree.isBlank() ? null : resolvedDegree);
        if (preScreenScoringService == null || profile == null) return;
        try {
            BossJobDataEntity view = new BossJobDataEntity();
            view.setEncryptId(item.getJobKey());
            view.setCompanyName(item.getCompanyName());
            view.setJobName(item.getJobName());
            view.setSalary(item.getSalary());
            view.setLocation(item.getLocation());
            view.setBusinessDistrict(item.getDistrict());
            view.setExperience(item.getExperience());
            view.setDegree(rawDeg);
            view.setIndustry(item.getIndustry());
            view.setCompanyScale(item.getCompanyScale());
            view.setFinancingStage(item.getFinancingStage());
            view.setCompanyAddress(item.getCompanyAddress());
            view.setHrName(item.getHrName());
            view.setHrPosition(item.getHrPosition());
            view.setHrActiveStatus(item.getHrActiveStatus());
            view.setJobDescription(item.getJobDescription());
            view.setJdComplete(item.isHasFullJd());
            view.setJobLabels(item.getJobLabels() != null && !item.getJobLabels().isEmpty()
                    ? writeJson(item.getJobLabels()) : null);
            view.setFirstSeenAt(LocalDateTime.now());
            view.setLastSeenAt(LocalDateTime.now());
            view.setPublishedAt(item.getPublishedAt());
            view.setDeadlineAt(item.getDeadlineAt());
            view.setEntryType(item.getEntryType());

            BossService.BlacklistSnapshot blacklist = BossService.BlacklistSnapshot.EMPTY;
            if (adapterRegistry != null) {
                var opt = adapterRegistry.find(item.getPlatform());
                if (opt.isPresent()) {
                    blacklist = PlatformJobAdapter.blacklistSnapshotOf(opt.get());
                }
            }

            JobEvaluationEntity eval = preScreenScoringService.evaluateSingleJob(
                    item.getPlatform(), view, profile, blacklist,
                    null, Collections.emptyList(), LocalDateTime.now(), item.isHasFullJd()
            );
            if (eval != null) {
                item.setPreviewScore(eval.getTotalScore());
                item.setPreviewGrade(eval.getGrade());
                item.setPreviewVetoed(Integer.valueOf(1).equals(eval.getVetoTriggered()));
                item.setPreviewVetoReasons(PreScreenScoringService.parseStringList(eval.getVetoReasonsJson()));
                item.setPreviewReasons(PreScreenScoringService.parseStringList(eval.getRecommendReasonsJson()));
            }
        } catch (Exception e) {
            log.debug("定向寻岗纯内存预览打分异常: {}", e.getMessage());
        }
    }

    static void applyRelevanceAndNoise(ExploreJobItemDto item, String companyQuery, String roleQuery) {
        if (item == null) return;
        String comp = safeTrim(item.getCompanyName()).toLowerCase(Locale.ROOT);
        String title = safeTrim(item.getJobName()).toLowerCase(Locale.ROOT);
        String jd = safeTrim(item.getJobDescription()).toLowerCase(Locale.ROOT);
        String cq = safeTrim(companyQuery).toLowerCase(Locale.ROOT);
        String rq = safeTrim(roleQuery).toLowerCase(Locale.ROOT);

        int rank = 0;
        boolean exactCompany = false;
        if (!cq.isEmpty()) {
            if (comp.equals(cq)) {
                rank += 100;
                exactCompany = true;
            } else if (comp.startsWith(cq) || comp.contains(cq)) {
                rank += 80;
                exactCompany = true;
            } else {
                rank -= 20;
            }
        }
        if (!rq.isEmpty()) {
            String[] tokens = rq.split("[\\s,/，、]+");
            int titleHits = 0;
            int bodyOnlyHits = 0;
            for (String tok : tokens) {
                if (tok.isEmpty()) continue;
                if (title.contains(tok)) {
                    titleHits++;
                } else if (jd.contains(tok)) {
                    bodyOnlyHits++;
                }
            }
            if (titleHits == 0 && bodyOnlyHits == 0) {
                // 上游模糊召回但标题与正文均未出现查询词时显著降权
                rank -= 30;
            } else {
                rank += titleHits * 40 + bodyOnlyHits * 10;
            }
        }
        // 通用时效降权：过滤或后置已截止与陈年旧岗，不做单个关键词特判
        LocalDateTime now = LocalDateTime.now();
        if (item.getDeadlineAt() != null && item.getDeadlineAt().isBefore(now)) {
            rank -= 40;
        }
        if (item.getPublishedAt() != null && !item.getPublishedAt().isAfter(now)) {
            long ageDays = java.time.Duration.between(item.getPublishedAt(), now).toDays();
            if (ageDays >= 180) {
                rank -= 30;
            } else if (ageDays >= 90) {
                rank -= 15;
            } else if (ageDays >= 60) {
                rank -= 8;
            }
        }
        item.setExactCompanyMatch(exactCompany);
        item.setRelevanceRank(rank);

        // 外包/驻场/代招/蹭大厂噪音识别
        String combined = comp + " " + title + " " + String.join(" ", item.getJobLabels() != null ? item.getJobLabels() : List.of());
        String matchedHint = null;
        for (String hint : OUTSOURCE_HINTS) {
            if (matchesOutsourceHint(combined, hint)) {
                matchedHint = hint;
                break;
            }
        }
        if (matchedHint != null && (!cq.isEmpty() && !exactCompany || !comp.contains(cq))) {
            item.setOutsourceSuspect(true);
            item.setOutsourceHint("疑似外包/代理（含「" + matchedHint + "」）");
        } else if (!cq.isEmpty() && !exactCompany && matchedHint != null) {
            item.setOutsourceSuspect(true);
            item.setOutsourceHint("公司名未直接匹配，且含「" + matchedHint + "」");
        } else if (matchedHint != null && (matchesOutsourceHint(title, "外包")
                || matchesOutsourceHint(title, "驻场")
                || matchesOutsourceHint(title, "派遣")
                || matchesOutsourceHint(title, "代招")
                || matchesOutsourceHint(title, "委托招聘")
                || matchesOutsourceHint(title, "代理招聘"))) {
            item.setOutsourceSuspect(true);
            item.setOutsourceHint("岗位标题标明「" + matchedHint + "」");
        }
    }

    private static boolean matchesOutsourceHint(String textLower, String hint) {
        if (textLower == null || textLower.isBlank() || hint == null || hint.isBlank()) return false;
        String target = hint.toLowerCase(Locale.ROOT);
        if ("代招".equals(target) || "委托招聘".equals(target) || "代理招聘".equals(target)) {
            return PreScreenScoringService.containsPositiveProxyHireTerm(textLower, target);
        }
        return PreScreenScoringService.containsPositiveTerm(textLower, target);
    }

    private static boolean matchesLocalQuery(CanonicalJob job, String company, String role, String city) {
        if (job == null) return false;
        if (isNonBlank(city) && !"全国".equals(city) && !"不限".equals(city)) {
            String cleanCity = city.replaceAll("市$", "").toLowerCase(Locale.ROOT);
            String loc = (safeTrim(job.getLocation()) + " " + safeTrim(job.getCompanyAddress())).toLowerCase(Locale.ROOT);
            if (!loc.contains(cleanCity)) return false;
        }
        if (isNonBlank(company)) {
            String comp = safeTrim(job.getCompanyName()).toLowerCase(Locale.ROOT);
            String cq = company.toLowerCase(Locale.ROOT);
            if (!comp.contains(cq)) return false;
        }
        if (isNonBlank(role)) {
            String hay = (safeTrim(job.getJobName()) + " " + safeTrim(job.getJobLabels()) + " "
                    + safeTrim(job.getJobDescription())).toLowerCase(Locale.ROOT);
            String[] tokens = role.toLowerCase(Locale.ROOT).split("[\\s,/，、]+");
            for (String tok : tokens) {
                if (!tok.isEmpty() && !hay.contains(tok)) {
                    return false;
                }
            }
        }
        return true;
    }

    private List<ExploreJobItemDto> pickRepresentativeSamples(List<ExploreJobItemDto> candidates, int limit) {
        if (candidates.size() <= limit) return new ArrayList<>(candidates);
        // 优先挑选无完整 JD 但有薪资的高/中/低分位代表样本
        List<ExploreJobItemDto> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparing((ExploreJobItemDto c) -> c.getParsedSalaryMedianK() != null ? c.getParsedSalaryMedianK() : -1.0));
        List<ExploreJobItemDto> picked = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int n = sorted.size();
        for (int i = 0; i < limit; i++) {
            int idx = (int) Math.round(i * (n - 1.0) / Math.max(1, limit - 1));
            ExploreJobItemDto item = sorted.get(Math.min(n - 1, Math.max(0, idx)));
            String ck = StarredJobService.compositeKey(item.getPlatform(), item.getJobKey());
            if (seen.add(ck)) picked.add(item);
        }
        for (ExploreJobItemDto item : sorted) {
            if (picked.size() >= limit) break;
            String ck = StarredJobService.compositeKey(item.getPlatform(), item.getJobKey());
            if (seen.add(ck)) picked.add(item);
        }
        return picked;
    }

    private boolean isPlatformBlockFailure(String platform, Exception e, String message) {
        if (e instanceof PlatformCommSyncService.PlatformAccessBlockedException) {
            return true;
        }
        if (platformRiskCooldown != null && platformRiskCooldown.isActive(platform, Instant.now())) {
            return true;
        }
        if (!isNonBlank(message)) return false;
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("验证")
                || lower.contains("滑块")
                || lower.contains("风控")
                || lower.contains("冷却")
                || lower.contains("登录")
                || lower.contains("安全检查")
                || lower.contains("安全校验")
                || lower.contains("暂停保护")
                || lower.contains("人机")
                || lower.contains("waf")
                || lower.contains("captcha")
                || lower.contains("verify")
                || lower.contains("risk_paused")
                || lower.contains("not_logged_in");
    }

    private long resolveEffectiveTrackId(Long requestedTrackId) {
        if (jobTrackService != null) {
            try {
                return jobTrackService.resolveTrackIdOrDefault(requestedTrackId);
            } catch (Exception ignored) {}
        }
        return (requestedTrackId != null && requestedTrackId > 0)
                ? requestedTrackId
                : JobTrackModels.DEFAULT_TRACK_ID;
    }

    private Map<String, JobEvaluationEntity> loadPreScreenEvalMap(Long trackId) {
        if (evaluationMapper == null) return Collections.emptyMap();
        long effectiveTrackId = resolveEffectiveTrackId(trackId);
        QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<JobEvaluationEntity>()
                .eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN)
                .eq("track_id", effectiveTrackId);
        List<JobEvaluationEntity> rows = evaluationMapper.selectList(qw);
        if (rows == null || rows.isEmpty()) return Collections.emptyMap();
        Map<String, JobEvaluationEntity> map = new HashMap<>(rows.size() * 2);
        for (JobEvaluationEntity ev : rows) {
            if (ev == null || !isNonBlank(ev.getPlatform()) || !isNonBlank(ev.getJobKey())) continue;
            String ck = StarredJobService.compositeKey(ev.getPlatform(), ev.getJobKey());
            map.merge(ck, ev, (a, b) -> {
                LocalDateTime ta = a.getAnalyzedAt();
                LocalDateTime tb = b.getAnalyzedAt();
                if (ta != null && tb != null && !ta.equals(tb)) {
                    return tb.isAfter(ta) ? b : a;
                }
                long ia = a.getId() != null ? a.getId() : 0L;
                long ib = b.getId() != null ? b.getId() : 0L;
                return ib >= ia ? b : a;
            });
        }
        return map;
    }

    private PreferenceProfileDto resolveProfile(Long trackId) {
        if (trackId != null && jobTrackService != null) {
            try {
                PreferenceProfileDto p = jobTrackService.getProfileForTrack(trackId);
                if (p != null) return p;
            } catch (Exception ignored) {}
        }
        return preferenceProfileService != null ? preferenceProfileService.getOrCreateActiveProfile() : null;
    }

    private static List<String> normalizeSelectedPlatforms(List<String> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String p : raw) {
            if (!isNonBlank(p)) continue;
            try {
                set.add(ScoringModels.normalizePlatform(p));
            } catch (IllegalArgumentException ignored) {}
        }
        return new ArrayList<>(set);
    }

    private static double effectiveDisplayScore(ExploreJobItemDto item) {
        if (item.getLocalScore() != null) return item.getLocalScore();
        if (item.getPreviewScore() != null) return item.getPreviewScore();
        return -1.0;
    }

    private static String buildCombinedQuery(String company, String role) {
        if (!company.isEmpty() && !role.isEmpty()) return company + " " + role;
        return !company.isEmpty() ? company : role;
    }

    private static String classifySalaryBucket(double k) {
        if (k < 8.0) return "8K以下";
        if (k < 12.0) return "8-12K";
        if (k < 18.0) return "12-18K";
        if (k < 25.0) return "18-25K";
        if (k < 35.0) return "25-35K";
        return "35K以上";
    }

    private static String normalizeExperienceBucket(String raw) {
        if (!isNonBlank(raw)) return "未标注";
        String s = raw.trim();
        if (s.contains("应届") || s.contains("在校") || s.contains("实习")) return "在校/应届";
        if (s.contains("不限") || s.contains("无经验")) return "经验不限";
        if (s.contains("1年以内") || s.contains("1年以下")) return "1年以内";
        if (s.contains("1-3") || s.contains("1年") || s.contains("2年")) return "1-3年";
        if (s.contains("3-5") || s.contains("3年") || s.contains("4年")) return "3-5年";
        if (s.contains("5-10") || s.contains("5年") || s.contains("6年") || s.contains("8年")) return "5-10年";
        if (s.contains("10年以上") || s.contains("10年")) return "10年以上";
        return "未标注";
    }

    private static String normalizeDegreeBucket(String raw) {
        if (!isNonBlank(raw)) return "未标注";
        String s = raw.trim();
        if (s.contains("不限")) return "学历不限";
        if (s.contains("博士")) return "博士";
        if (s.contains("硕士") || s.contains("研究生")) return "硕士";
        if (s.contains("本科") || s.contains("统招")) return "本科";
        if (s.contains("大专") || s.contains("专科")) return "大专";
        if (s.contains("高中") || s.contains("中专") || s.contains("中技") || s.contains("初中")) return "高中/中专";
        return "未标注";
    }

    private static String extractCityLabel(String loc) {
        if (!isNonBlank(loc)) return "";
        String first = loc.trim().split("[·\\-\\s,/]+")[0].trim();
        return first.replaceAll("市$", "");
    }

    private static final List<String> NON_SKILL_LABEL_FRAGMENTS = List.of(
            "五险", "公积金", "年终奖", "带薪年假", "双休", "单休", "大小周", "节假日",
            "餐补", "房补", "交通补", "体检", "团建", "股票期权", "绩效奖金", "加班补助",
            "经验", "学历", "不限", "全职", "兼职", "临时", "实习", "驻场", "外包",
            "互联网", "新零售", "生活服务", "O2O", "外卖平台", "社交平台", "信息流平台",
            "广告/公关", "企业服务", "医疗健康", "教育培训", "房地产", "物业", "制造业",
            "物流/仓储", "贸易/进出口", "批发/零售", "旅游", "餐饮", "酒店", "金融/银行",
            "消费品", "家电电商", "跨境电商平台", "产业平台", "电子/半导体", "汽车/零配件"
    );

    private static boolean isMeaningfulSkillLabel(String label) {
        if (label.length() < 2 || label.length() > 14) return false;
        if (label.contains("（") || label.contains("(") || label.endsWith("平台") || label.endsWith("行业")) {
            return false;
        }
        String lower = label.toLowerCase(Locale.ROOT);
        for (String frag : NON_SKILL_LABEL_FRAGMENTS) {
            if (lower.contains(frag.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private static Double percentile(List<Double> sorted, double q) {
        if (sorted == null || sorted.isEmpty()) return null;
        if (sorted.size() == 1) return round1(sorted.get(0));
        double pos = q * (sorted.size() - 1);
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        double val = sorted.get(lo) + (pos - lo) * (sorted.get(hi) - sorted.get(lo));
        return round1(val);
    }

    private static List<BucketCountDto> toOrderedBuckets(Map<String, Integer> map, List<String> order, int total) {
        List<BucketCountDto> out = new ArrayList<>();
        int denom = Math.max(1, total);
        for (String key : order) {
            int cnt = map.getOrDefault(key, 0);
            if (cnt > 0) {
                out.add(BucketCountDto.builder().label(key).count(cnt).ratio(round1(cnt * 100.0 / denom)).build());
            }
        }
        return out;
    }

    private static List<BucketCountDto> toTopBuckets(Map<String, Integer> map, int total, int limit) {
        int denom = Math.max(1, total);
        return map.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(limit)
                .map(e -> BucketCountDto.builder()
                        .label(e.getKey())
                        .count(e.getValue())
                        .ratio(round1(e.getValue() * 100.0 / denom))
                        .build())
                .toList();
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static List<String> parseStringListJson(String json) {
        if (!isNonBlank(json)) return List.of();
        try {
            return JSON.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String writeJson(Object obj) {
        try {
            return JSON.writeValueAsString(obj != null ? obj : List.of());
        } catch (Exception e) {
            return "[]";
        }
    }

    private static boolean equalsIgnoreCaseTrim(String a, String b) {
        return safeTrim(a).equalsIgnoreCase(safeTrim(b));
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }
}
