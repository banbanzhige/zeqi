package com.zeqi.application.soe.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.soe.collector.BeisenZhiyeSoeCollector;
import com.zeqi.application.soe.collector.DayeeWecruitSoeCollector;
import com.zeqi.application.soe.collector.HtmlNoticeAndRssCollector;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.*;
import com.zeqi.application.soe.entity.SoeCatalogOverrideEntity;
import com.zeqi.application.soe.entity.SoeSourceSubscriptionEntity;
import com.zeqi.application.soe.mapper.SoeCatalogOverrideMapper;
import com.zeqi.application.soe.mapper.SoeSourceSubscriptionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 央国企官方源目录加载、在线刷新、用户订阅管理与单源健康熔断服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SoeSourceCatalogService {

    public static final String BUILTIN_CATALOG_PATH = "soe/soe-source-catalog.json";
    public static final String DEFAULT_REMOTE_CATALOG_URL =
            "https://raw.githubusercontent.com/banbanzhige/zeqi/main/src/main/resources/soe/soe-source-catalog.json";
    public static final int CIRCUIT_BREAKER_THRESHOLD = 3;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    // enabled 为 -1 时，已有健康记录仍沿用内置目录和城市推荐。
    private static final int INHERIT_SUBSCRIPTION = -1;

    private final SoeSourceSubscriptionMapper subscriptionMapper;
    private final SoeCatalogOverrideMapper catalogOverrideMapper;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private BeisenZhiyeSoeCollector beisenCollector;

    @Autowired(required = false)
    private DayeeWecruitSoeCollector dayeeCollector;

    @Autowired(required = false)
    private HtmlNoticeAndRssCollector noticeAndRssCollector;

    @Autowired(required = false)
    private SoeService soeService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    private volatile SourceCatalogFile cachedBuiltin;

    public SourceCatalogFile loadEffectiveCatalog() {
        SoeCatalogOverrideEntity override = catalogOverrideMapper != null ? catalogOverrideMapper.selectById(1L) : null;
        if (override != null && override.getCatalogJson() != null && !override.getCatalogJson().isBlank()) {
            try {
                SourceCatalogFile parsed = MAPPER.readValue(override.getCatalogJson(), SourceCatalogFile.class);
                if (parsed != null && parsed.getSources() != null && !parsed.getSources().isEmpty()) {
                    validateOfficialPortals(parsed);
                    inheritBuiltinDefaults(parsed);
                    return parsed;
                }
            } catch (Exception e) {
                log.warn("解析在线刷新目录缓存失败，回退内置目录: {}", e.getMessage());
            }
        }
        return loadBuiltinCatalog();
    }

    /** 旧版本在线刷新保存的目录缓存可能缺失新增的可选元数据字段，加载时按内置同 ID 定义补齐默认值。 */
    private void inheritBuiltinDefaults(SourceCatalogFile effective) {
        if (effective == null || effective.getSources() == null || effective.getSources().isEmpty()) return;
        SourceCatalogFile builtin = loadBuiltinCatalog();
        if (builtin == null || builtin.getSources() == null || builtin.getSources().isEmpty()) return;
        Map<String, CatalogSourceDef> builtinById = new HashMap<>();
        for (CatalogSourceDef def : builtin.getSources()) {
            if (def != null && def.getId() != null) {
                builtinById.put(def.getId(), def);
            }
        }
        for (CatalogSourceDef def : effective.getSources()) {
            if (def == null || def.getId() == null) continue;
            if (def.getAutoEnableByProvince() == null) {
                CatalogSourceDef builtinDef = builtinById.get(def.getId());
                if (builtinDef != null && builtinDef.getAutoEnableByProvince() != null) {
                    def.setAutoEnableByProvince(builtinDef.getAutoEnableByProvince());
                }
            }
        }
    }

    public SourceCatalogFile loadBuiltinCatalog() {
        if (cachedBuiltin != null) return cachedBuiltin;
        try (InputStream is = new ClassPathResource(BUILTIN_CATALOG_PATH, SoeSourceCatalogService.class.getClassLoader()).getInputStream()) {
            SourceCatalogFile file = MAPPER.readValue(is, SourceCatalogFile.class);
            cachedBuiltin = file != null ? file : new SourceCatalogFile();
            return cachedBuiltin;
        } catch (Exception e) {
            log.error("加载内置央国企官方源目录失败: {}", e.getMessage());
            return new SourceCatalogFile();
        }
    }

    /**
     * 解析从用户求职方向与全局意向继承而来的定位城市（不含央国企独立配置覆盖）。
     */
    public List<String> resolveInheritedCities() {
        return SoeTrackMatcher.resolveScope(jobTrackService, preferenceProfileService, null).inheritedCities();
    }

    /**
     * 解析央国企当前实际生效的目标城市：若央国企配置已显式填写则以其为准，否则自动继承求职意向城市。
     */
    public List<String> resolveEffectiveTargetCities() {
        return SoeTrackMatcher.resolveScope(jobTrackService, preferenceProfileService, null)
                .cities(soeService != null ? soeService.getConfig() : null, null);
    }

    public List<SourceItemView> listAllSources() {
        return listAllSources(resolveEffectiveTargetCities());
    }

    List<SourceItemView> listAllSources(List<String> effectiveCities) {
        SourceCatalogFile catalog = loadEffectiveCatalog();
        Map<String, SoeSourceSubscriptionEntity> subs = new LinkedHashMap<>();
        if (subscriptionMapper != null) {
            for (SoeSourceSubscriptionEntity e : subscriptionMapper.selectList(null)) {
                if (e != null && e.getSourceId() != null) {
                    subs.put(e.getSourceId(), e);
                }
            }
        }

        Set<String> matchedProvinces = new LinkedHashSet<>();
        for (String city : effectiveCities) {
            SoeCityCodes.resolveProvinceName(city).ifPresent(matchedProvinces::add);
        }

        List<SourceItemView> views = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (catalog.getSources() != null) {
            for (CatalogSourceDef def : catalog.getSources()) {
                if (def == null || def.getId() == null) continue;
                seen.add(def.getId());
                SoeSourceSubscriptionEntity sub = subs.get(def.getId());
                boolean matchedByCity = "L4_OFFICIAL_NOTICE".equals(def.getTier())
                        && def.getProvince() != null
                        && !"全国".equals(def.getProvince())
                        && matchedProvinces.contains(def.getProvince());
                boolean autoEnableForCity = matchedByCity && !Boolean.FALSE.equals(def.getAutoEnableByProvince());
                boolean enabled = sub != null && !Integer.valueOf(INHERIT_SUBSCRIPTION).equals(sub.getEnabled())
                        ? Integer.valueOf(1).equals(sub.getEnabled())
                        : (def.isDefaultEnabled() || autoEnableForCity);
                views.add(SourceItemView.builder()
                        .id(def.getId())
                        .name(def.getName())
                        .engine(def.getEngine())
                        .tier(def.getTier())
                        .tenant(def.getTenant())
                        .groupName(def.getGroupName())
                        .companyNature(def.getCompanyNature())
                        .companyTier(def.getCompanyTier())
                        .industry(def.getIndustry())
                        .province(def.getProvince())
                        .officialDomain(def.getOfficialDomain())
                        .homeUrl(def.getHomeUrl())
                        .listUrl(def.getListUrl())
                        .description(def.getDescription())
                        .custom(false)
                        .enabled(enabled)
                        .recommendedByCity(matchedByCity)
                        .autoPaused(sub != null && Integer.valueOf(1).equals(sub.getAutoPaused()))
                        .consecutiveFailures(sub != null && sub.getConsecutiveFailures() != null ? sub.getConsecutiveFailures() : 0)
                        .lastFetchedCount(sub != null && sub.getLastFetchedCount() != null ? sub.getLastFetchedCount() : 0)
                        .lastAttemptAt(sub != null ? sub.getLastAttemptAt() : null)
                        .lastSuccessAt(sub != null ? sub.getLastSuccessAt() : null)
                        .lastError(sub != null ? sub.getLastError() : null)
                        .build());
            }
        }

        // 追加用户自定义北森 / 大易 / RSS 订阅源
        for (SoeSourceSubscriptionEntity sub : subs.values()) {
            if (!Integer.valueOf(1).equals(sub.getIsCustom()) || seen.contains(sub.getSourceId())) continue;
            String domain = resolveCustomDomain(sub);
            String homeUrl = resolveCustomHomeUrl(sub);
            views.add(SourceItemView.builder()
                    .id(sub.getSourceId())
                    .name(sub.getCustomName() != null ? sub.getCustomName() : sub.getSourceId())
                    .engine(sub.getCustomEngine())
                    .tier(SoeModels.ENGINE_RSS_FEED.equalsIgnoreCase(sub.getCustomEngine()) ? "L4_OFFICIAL_NOTICE" : "L2_ENTERPRISE_ATS")
                    .tenant(sub.getCustomTenant())
                    .companyNature("自定义官方源")
                    .industry(sub.getCustomIndustry() != null ? sub.getCustomIndustry() : "自定义")
                    .province(sub.getCustomProvince() != null ? sub.getCustomProvince() : "全国")
                    .officialDomain(domain)
                    .homeUrl(homeUrl)
                    .listUrl(sub.getCustomUrl())
                    .custom(true)
                    .enabled(Integer.valueOf(1).equals(sub.getEnabled()))
                    .autoPaused(Integer.valueOf(1).equals(sub.getAutoPaused()))
                    .consecutiveFailures(sub.getConsecutiveFailures() != null ? sub.getConsecutiveFailures() : 0)
                    .lastFetchedCount(sub.getLastFetchedCount() != null ? sub.getLastFetchedCount() : 0)
                    .lastAttemptAt(sub.getLastAttemptAt())
                    .lastSuccessAt(sub.getLastSuccessAt())
                    .lastError(sub.getLastError())
                    .build());
        }
        return views;
    }

    public List<SourceItemView> listRunnableEnabledSources() {
        return listRunnableEnabledSources(resolveEffectiveTargetCities());
    }

    List<SourceItemView> listRunnableEnabledSources(List<String> effectiveCities) {
        return listAllSources(effectiveCities).stream()
                .filter(s -> s.isEnabled() && !s.isAutoPaused())
                .toList();
    }

    public void saveSubscriptions(Map<String, Boolean> enabledBySourceId) {
        if (enabledBySourceId == null || enabledBySourceId.isEmpty() || subscriptionMapper == null) return;
        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            for (Map.Entry<String, Boolean> entry : enabledBySourceId.entrySet()) {
                String sourceId = entry.getKey();
                if (sourceId == null || sourceId.isBlank()) continue;
                boolean enabled = Boolean.TRUE.equals(entry.getValue());
                SoeSourceSubscriptionEntity existing = subscriptionMapper.selectById(sourceId);
                if (existing == null) {
                    SoeSourceSubscriptionEntity created = new SoeSourceSubscriptionEntity();
                    created.setSourceId(sourceId);
                    created.setEnabled(enabled ? 1 : 0);
                    created.setIsCustom(0);
                    created.setConsecutiveFailures(0);
                    created.setLastFetchedCount(0);
                    created.setAutoPaused(0);
                    created.setUpdatedAt(now);
                    subscriptionMapper.insert(created);
                } else {
                    existing.setEnabled(enabled ? 1 : 0);
                    if (enabled && Integer.valueOf(1).equals(existing.getAutoPaused())) {
                        existing.setAutoPaused(0);
                        existing.setConsecutiveFailures(0);
                    }
                    existing.setUpdatedAt(now);
                    subscriptionMapper.updateById(existing);
                }
            }
            return null;
        });
    }

    /**
     * 添加自定义官方源（北森 *.zhiye.com / 大易新版 wecruit.hotjob.cn / 公开 RSS），严格防 SSRF 并实测连通性。
     */
    public SourceItemView addCustomSource(
            String rawEngine,
            String rawName,
            String rawInput,
            String industry,
            String province,
            boolean skipProbeForTesting
    ) throws Exception {
        String engine = rawEngine != null ? rawEngine.trim().toUpperCase(Locale.ROOT) : "";
        String name = rawName != null ? rawName.trim() : "";
        if (name.isEmpty()) {
            throw new IllegalArgumentException("请填写数据源或企业名称");
        }
        String sourceId;
        String tenant = null;
        String customUrl = null;
        int probedCount = 0;

        if (SoeModels.ENGINE_BEISEN_ZHIYE.equals(engine)) {
            tenant = SoeSourceValidator.parseAndValidateBeisenTenant(rawInput);
            sourceId = "custom_beisen:" + tenant;
            if (!skipProbeForTesting && beisenCollector != null) {
                probedCount = beisenCollector.probeTenant(tenant);
            }
        } else if (SoeModels.ENGINE_DAYEE_WECRUIT.equals(engine)) {
            tenant = SoeSourceValidator.parseAndValidateDayeeTenant(rawInput);
            sourceId = "custom_dayee:" + tenant;
            if (!skipProbeForTesting && dayeeCollector != null) {
                probedCount = dayeeCollector.probeTenant(tenant);
            }
        } else if (SoeModels.ENGINE_RSS_FEED.equals(engine)) {
            URI uri = SoeSourceValidator.validatePublicHttpUrl(rawInput, false);
            customUrl = uri.toString();
            sourceId = "custom_rss:" + HtmlNoticeAndRssCollector.sha256Short(customUrl);
            if (!skipProbeForTesting && noticeAndRssCollector != null) {
                probedCount = noticeAndRssCollector.probeRss(customUrl);
            }
        } else {
            throw new IllegalArgumentException("自定义源仅支持北森（BEISEN_ZHIYE）、大易新版（DAYEE_WECRUIT）或公开 RSS（RSS_FEED）");
        }

        LocalDateTime now = LocalDateTime.now();
        String finalSourceId = sourceId;
        String finalTenant = tenant;
        String finalCustomUrl = customUrl;
        int finalProbedCount = probedCount;

        ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            SoeSourceSubscriptionEntity entity = subscriptionMapper.selectById(finalSourceId);
            boolean exists = entity != null;
            if (!exists) entity = new SoeSourceSubscriptionEntity();
            entity.setSourceId(finalSourceId);
            entity.setEnabled(1);
            entity.setIsCustom(1);
            entity.setCustomName(name);
            entity.setCustomEngine(engine);
            entity.setCustomTenant(finalTenant);
            entity.setCustomUrl(finalCustomUrl);
            entity.setCustomIndustry(industry != null && !industry.isBlank() ? industry.trim() : "自定义");
            entity.setCustomProvince(province != null && !province.isBlank() ? province.trim() : "全国");
            entity.setConsecutiveFailures(0);
            entity.setAutoPaused(0);
            entity.setLastError(null);
            entity.setLastFetchedCount(finalProbedCount);
            entity.setUpdatedAt(now);
            if (exists) subscriptionMapper.updateById(entity);
            else subscriptionMapper.insert(entity);
            return null;
        });

        return listAllSources().stream()
                .filter(s -> finalSourceId.equals(s.getId()))
                .findFirst()
                .orElseThrow();
    }

    public boolean deleteCustomSource(String sourceId) {
        if (subscriptionMapper == null || sourceId == null || sourceId.isBlank()) return false;
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            SoeSourceSubscriptionEntity existing = subscriptionMapper.selectById(sourceId);
            if (existing == null || !Integer.valueOf(1).equals(existing.getIsCustom())) {
                return false;
            }
            return subscriptionMapper.deleteById(sourceId) > 0;
        });
    }

    public void recordSuccess(String sourceId, int fetchedCount) {
        if (subscriptionMapper == null || sourceId == null) return;
        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            SoeSourceSubscriptionEntity e = subscriptionMapper.selectById(sourceId);
            boolean exists = e != null;
            if (!exists) {
                e = new SoeSourceSubscriptionEntity();
                e.setSourceId(sourceId);
                e.setEnabled(INHERIT_SUBSCRIPTION);
                e.setIsCustom(0);
            }
            e.setLastAttemptAt(now);
            e.setLastSuccessAt(now);
            e.setLastFetchedCount(fetchedCount);
            e.setConsecutiveFailures(0);
            e.setAutoPaused(0);
            e.setLastError(null);
            e.setUpdatedAt(now);
            if (exists) subscriptionMapper.updateById(e);
            else subscriptionMapper.insert(e);
            return null;
        });
    }

    public boolean recordFailure(String sourceId, String errorMessage) {
        if (subscriptionMapper == null || sourceId == null) return false;
        LocalDateTime now = LocalDateTime.now();
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            SoeSourceSubscriptionEntity e = subscriptionMapper.selectById(sourceId);
            boolean exists = e != null;
            if (!exists) {
                e = new SoeSourceSubscriptionEntity();
                e.setSourceId(sourceId);
                e.setEnabled(INHERIT_SUBSCRIPTION);
                e.setIsCustom(0);
                e.setConsecutiveFailures(0);
                e.setLastFetchedCount(0);
            }
            int nextFailures = (e.getConsecutiveFailures() != null ? e.getConsecutiveFailures() : 0) + 1;
            boolean paused = nextFailures >= CIRCUIT_BREAKER_THRESHOLD;
            e.setLastAttemptAt(now);
            e.setConsecutiveFailures(nextFailures);
            e.setAutoPaused(paused ? 1 : 0);
            e.setLastError(errorMessage != null && errorMessage.length() > 240 ? errorMessage.substring(0, 240) : errorMessage);
            e.setUpdatedAt(now);
            if (exists) subscriptionMapper.updateById(e);
            else subscriptionMapper.insert(e);
            return paused;
        });
    }

    public boolean resetSourceCircuitBreaker(String sourceId) {
        if (subscriptionMapper == null || sourceId == null) return false;
        LocalDateTime now = LocalDateTime.now();
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            SoeSourceSubscriptionEntity e = subscriptionMapper.selectById(sourceId);
            if (e == null) return false;
            e.setConsecutiveFailures(0);
            e.setAutoPaused(0);
            e.setLastError(null);
            e.setUpdatedAt(now);
            return subscriptionMapper.updateById(e) > 0;
        });
    }

    /**
     * 在线一键刷新内置源目录（仅允许 HTTPS 公网地址，校验 JSON Schema 后写入 soe_catalog_override，不覆盖用户订阅）。
     */
    public Map<String, Object> refreshCatalogOnline(String customRemoteUrl) throws Exception {
        String urlStr = (customRemoteUrl != null && !customRemoteUrl.isBlank())
                ? customRemoteUrl.trim()
                : DEFAULT_REMOTE_CATALOG_URL;
        URI uri = SoeSourceValidator.validatePublicHttpUrl(urlStr, true);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(12))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> resp = SoeSourceValidator.sendPublic(client, req);
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("拉取远程官方源目录失败（HTTP " + resp.statusCode() + "）");
        }
        return saveValidatedCatalogOverride(resp.body(), uri.toString());
    }

    public Map<String, Object> saveValidatedCatalogOverride(String rawJson, String sourceUrl) throws Exception {
        SourceCatalogFile parsed = MAPPER.readValue(rawJson, SourceCatalogFile.class);
        if (parsed == null || parsed.getCatalogVersion() == null || parsed.getCatalogVersion().isBlank()
                || parsed.getSources() == null || parsed.getSources().isEmpty()) {
            throw new IllegalArgumentException("远程目录格式非法：缺少 catalogVersion 或 sources");
        }
        // 校验每条源声明的引擎与域名安全性
        for (CatalogSourceDef def : parsed.getSources()) {
            if (def.getId() == null || def.getId().isBlank() || def.getEngine() == null) {
                throw new IllegalArgumentException("远程目录存在缺少 id 或 engine 的非法源条目");
            }
            if (SoeModels.ENGINE_BEISEN_ZHIYE.equalsIgnoreCase(def.getEngine())) {
                SoeSourceValidator.parseAndValidateBeisenTenant(def.getTenant());
            } else if (SoeModels.ENGINE_DAYEE_WECRUIT.equalsIgnoreCase(def.getEngine())) {
                SoeSourceValidator.parseAndValidateDayeeTenant(def.getTenant());
            } else if (SoeModels.ENGINE_HTML_NOTICE.equalsIgnoreCase(def.getEngine())
                    || SoeModels.ENGINE_RSS_FEED.equalsIgnoreCase(def.getEngine())) {
                SoeSourceValidator.validatePublicHttpUrl(def.getListUrl() != null ? def.getListUrl() : def.getHomeUrl(), false);
            }
        }
        validateOfficialPortals(parsed);
        LocalDateTime now = LocalDateTime.now();
        String canonicalJson = MAPPER.writeValueAsString(parsed);
        ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            SoeCatalogOverrideEntity entity = new SoeCatalogOverrideEntity();
            entity.setId(1L);
            entity.setCatalogVersion(parsed.getCatalogVersion());
            entity.setCatalogJson(canonicalJson);
            entity.setSourceUrl(sourceUrl);
            entity.setRefreshedAt(now);
            if (catalogOverrideMapper.selectById(1L) == null) {
                catalogOverrideMapper.insert(entity);
            } else {
                catalogOverrideMapper.updateById(entity);
            }
            return null;
        });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("catalogVersion", parsed.getCatalogVersion());
        out.put("sourceCount", parsed.getSources().size());
        out.put("portalCount", parsed.getOfficialPortals() != null ? parsed.getOfficialPortals().size() : 0);
        out.put("refreshedAt", now.toString());
        return out;
    }

    private static void validateOfficialPortals(SourceCatalogFile catalog) {
        if (catalog.getOfficialPortals() != null) catalog.getOfficialPortals().forEach(SoeSourceCatalogService::validateOfficialPortal);
    }

    private static void validateOfficialPortal(OfficialPortalDef portal) {
        if (portal == null || portal.getOfficialDomain() == null || portal.getOfficialDomain().isBlank()) {
            throw new IllegalArgumentException("远程目录的官方入口缺少核验域名");
        }
        URI uri = SoeSourceValidator.validatePublicHttpUrl(portal.getUrl(), false);
        String host = uri.getHost().toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
        boolean domainMatched = false;
        for (String entry : portal.getOfficialDomain().split("/")) {
            String domain = entry.trim().toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
            if (!domain.isEmpty() && (host.equals(domain) || host.endsWith("." + domain))) {
                domainMatched = true;
                break;
            }
        }
        if (!domainMatched) {
            throw new IllegalArgumentException("官方入口链接与核验域名不符：" + portal.getName());
        }
        // 企业与商业招聘官网强制要求 HTTPS；仅对确仅提供明文 HTTP 的政务官网（*.gov.cn，如人社部中国公共招聘网）放行
        if (!"https".equalsIgnoreCase(uri.getScheme()) && !host.endsWith(".gov.cn")) {
            throw new IllegalArgumentException("官方入口仅允许 HTTPS 地址：" + portal.getName());
        }
    }

    private static String resolveCustomDomain(SoeSourceSubscriptionEntity sub) {
        if (SoeModels.ENGINE_BEISEN_ZHIYE.equalsIgnoreCase(sub.getCustomEngine()) && sub.getCustomTenant() != null) {
            return sub.getCustomTenant() + ".zhiye.com";
        }
        if (SoeModels.ENGINE_DAYEE_WECRUIT.equalsIgnoreCase(sub.getCustomEngine())) {
            return "wecruit.hotjob.cn";
        }
        if (sub.getCustomUrl() != null) {
            try {
                String h = URI.create(sub.getCustomUrl()).getHost();
                if (h != null) return h;
            } catch (Exception ignored) {}
        }
        return "";
    }

    private static String resolveCustomHomeUrl(SoeSourceSubscriptionEntity sub) {
        if (SoeModels.ENGINE_BEISEN_ZHIYE.equalsIgnoreCase(sub.getCustomEngine()) && sub.getCustomTenant() != null) {
            return "https://" + sub.getCustomTenant() + ".zhiye.com/";
        }
        if (SoeModels.ENGINE_DAYEE_WECRUIT.equalsIgnoreCase(sub.getCustomEngine()) && sub.getCustomTenant() != null) {
            return "https://wecruit.hotjob.cn/" + sub.getCustomTenant() + "/pb/school.html";
        }
        return sub.getCustomUrl();
    }
}
