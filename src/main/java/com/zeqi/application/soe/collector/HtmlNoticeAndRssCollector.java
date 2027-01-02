package com.zeqi.application.soe.collector;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.SoePlatformJobAdapter;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.SoeConfigDto;
import com.zeqi.application.soe.dto.SoeModels.SourceItemView;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.mapper.SoeJobMapper;
import com.zeqi.application.soe.service.SoeSourceValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 配置化静态 HTML 公告（国务院及省市国资委招聘专栏）与公开 RSS/Atom 订阅采集引擎。
 * <p>
 * 关键质量守护：
 * 1. 对通知公告页严格执行“正排招聘词 + 负排招投标/采购词”双过滤，杜绝政务采购/招标公告混入岗位列表；
 * 2. RSS/Atom 解析严格禁用 XXE 外部实体，并对自定义 URL 执行公网 DNS 防 SSRF 校验。
 */
@Slf4j
@Component
public class HtmlNoticeAndRssCollector implements SoeCollector {

    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int MAX_ITEMS_PER_SOURCE = 40;
    private static final Pattern ANCHOR_PATTERN = Pattern.compile(
            "<a\\b[^>]*?href\\s*=\\s*[\"']([^\"'#][^\"']*)[\"'][^>]*>([\\s\\S]*?)</a>",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern HTML_COMMENT_PATTERN = Pattern.compile("<!--[\\s\\S]*?-->");
    private static final Pattern TITLE_ATTR_PATTERN = Pattern.compile("title\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern POSITIVE_RECRUIT = Pattern.compile("(招聘|招录|招考|选聘|校招|社招|人才引进|博士后|管培生|实习生|诚聘|纳贤|英培计划)");
    private static final Pattern NEGATIVE_PROCUREMENT = Pattern.compile(
            "(招标|中标|采购|成交公告|竞价|竞争性谈判|磋商|询价|拍卖|比选|审计中介|评估机构|施工工程|行政决策|停车泊位|资产转让|产权交易|公示结果|拟(?:聘用|录用|聘|录)(?:人员|人选)?(?:名单)?公示|录用公示|聘用公示|成绩公示|笔试成绩|面试成绩|笔试结果|面试结果|招聘结果|招录结果|资格审查结果|资格复审|面试公告|面试通知|面试名单|笔试名单|笔试公告|笔试通知|入围名单|体检公告|考察公告|递补公告)"
    );
    private static final Pattern CARD_LEADING_DATE_BOX = Pattern.compile(
            "^(?:\\d{1,2}\\s+20\\d{2}[./-]\\d{1,2}|20\\d{2}[./-]\\d{1,2}\\s+\\d{1,2}|20\\d{2}[./-]\\d{1,2}[./-]\\d{1,2})\\s+"
    );
    private static final Pattern CARD_TRAILING_ACTION = Pattern.compile(
            "(?:\\s+(?:查看详情|点击查看|了解详情|阅读全文|查看全文|详情(?:>>|&gt;&gt;)?))+$"
    );
    private static final Pattern DATE_IN_TEXT = Pattern.compile("(20\\d{2})[-/年.](\\d{1,2})[-/月.](\\d{1,2})");
    private static final Pattern LEADING_STANDARD_DATE = Pattern.compile("^\\s*(20\\d{2})[-/年.](\\d{1,2})[-/月.](\\d{1,2})日?(?=\\s|$)");
    private static final Pattern TRAILING_STANDARD_DATE = Pattern.compile("(?:\\s|[\\[（(])(20\\d{2})[-/年.](\\d{1,2})[-/月.](\\d{1,2})日?[\\]）)]?\\s*$");
    private static final Pattern DEADLINE_DATE_PREFIX = Pattern.compile("(?:截止|截至|止于|报满即止|报名至|时间至|日期至|至|[-~—–])\\s*(?:日期|时间)?\\s*[:：为到]?\\s*[\\[（(]?\\s*$");
    private static final Pattern DEADLINE_DATE_SUFFIX = Pattern.compile("^\\s*日?\\s*(?:前|之前)?\\s*(?:截止|截至)");
    private static final Pattern DAY_YEAR_MONTH_PREFIX = Pattern.compile("^\\s*(\\d{1,2})\\s+(20\\d{2})[./-](\\d{1,2})(?=\\s|$)");
    private static final Pattern YEAR_MONTH_DAY_PREFIX = Pattern.compile("^\\s*(20\\d{2})[./-](\\d{1,2})\\s+(\\d{1,2})(?=\\s|$)");
    private static final Pattern DATE_IN_URL_FULL = Pattern.compile("/t?(20\\d{2})(\\d{2})(\\d{2})[_.-]");
    private static final Pattern DATE_IN_URL = Pattern.compile("/(20\\d{2})(\\d{2})/");

    private final HttpClient httpClient;

    @Autowired(required = false)
    private SoeJobMapper soeJobMapper;

    @Autowired(required = false)
    private SoePlatformJobAdapter soePlatformJobAdapter;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired
    public HtmlNoticeAndRssCollector() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(12))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    public HtmlNoticeAndRssCollector(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public HtmlNoticeAndRssCollector(
            HttpClient httpClient,
            SoeJobMapper soeJobMapper,
            SoePlatformJobAdapter soePlatformJobAdapter,
            JobChangeLogService jobChangeLogService
    ) {
        this.httpClient = httpClient;
        this.soeJobMapper = soeJobMapper;
        this.soePlatformJobAdapter = soePlatformJobAdapter;
        this.jobChangeLogService = jobChangeLogService;
    }

    @Override
    public boolean supports(String engine) {
        return SoeModels.ENGINE_HTML_NOTICE.equalsIgnoreCase(engine)
                || SoeModels.ENGINE_RSS_FEED.equalsIgnoreCase(engine);
    }

    public int probeRss(String rawUrl) throws Exception {
        URI uri = SoeSourceValidator.validatePublicHttpUrl(rawUrl, false);
        HttpResponse<String> resp = sendGet(uri);
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("RSS 源返回 HTTP " + resp.statusCode());
        }
        SourceItemView tmp = SourceItemView.builder()
                .id("probe")
                .name("RSS")
                .engine(SoeModels.ENGINE_RSS_FEED)
                .officialDomain(uri.getHost())
                .listUrl(uri.toString())
                .build();
        return parseRssXml(resp.body(), tmp).size();
    }

    @Override
    public List<CollectedSoeItem> collect(
            SourceItemView source,
            SoeConfigDto config,
            List<String> targetCities,
            List<String> trackKeywords,
            BooleanSupplier stopRequested
    ) throws Exception {
        if (stopRequested.getAsBoolean()) return List.of();
        String targetUrl = source.getListUrl() != null && !source.getListUrl().isBlank()
                ? source.getListUrl()
                : source.getHomeUrl();
        URI uri = SoeSourceValidator.validatePublicHttpUrl(targetUrl, false);
        HttpResponse<String> resp = sendGet(uri);
        if (resp.statusCode() == 412 || isDynamicWafChallengePage(resp.body())) {
            throw new IllegalStateException("目标站点触发动态安全防护（HTTP " + resp.statusCode() + "），已跳过");
        }
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("站点返回 HTTP " + resp.statusCode());
        }

        List<String> allowedTypes = config != null ? config.getRecruitmentTypes() : null;
        if (SoeModels.ENGINE_RSS_FEED.equalsIgnoreCase(source.getEngine())) {
            return parseRssXml(resp.body(), source, allowedTypes);
        }
        if (SydwGxrcNoticeParser.isSydwSource(source)) {
            return collectSydwGxrc(source, uri, resp, allowedTypes, stopRequested);
        }
        return parseNoticeHtml(resp.body(), resp.uri(), source, allowedTypes);
    }

    private List<CollectedSoeItem> collectSydwGxrc(
            SourceItemView source,
            URI requestedUri,
            HttpResponse<String> firstResponse,
            List<String> allowedTypes,
            BooleanSupplier stopRequested
    ) throws Exception {
        int maxItems = com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(MAX_ITEMS_PER_SOURCE);
        int maxPages = SydwGxrcNoticeParser.DEFAULT_MAX_PAGES;
        URI originBaseUri = firstResponse.uri() != null ? firstResponse.uri() : requestedUri;

        Map<String, CollectedSoeItem> activeByKey = new LinkedHashMap<>();
        Map<String, CollectedSoeItem> expiredByKey = new LinkedHashMap<>();
        Set<String> visitedUrls = new LinkedHashSet<>();
        visitedUrls.add(requestedUri.toString());
        visitedUrls.add(originBaseUri.toString());
        Set<String> seenPageSignatures = new HashSet<>();

        HttpResponse<String> currentResp = firstResponse;
        URI currentUri = originBaseUri;
        int pageIndex = 1;

        while (true) {
            SydwGxrcNoticeParser.ParsedPage parsed = SydwGxrcNoticeParser.parsePage(
                    currentResp.body(), currentUri, source, allowedTypes);

            if (pageIndex > 1 && parsed.totalRows() == 0) {
                break;
            }
            String signature = String.join("\n", parsed.rowSignatureKeys());
            if (!signature.isEmpty() && !seenPageSignatures.add(signature)) {
                log.debug("sydw_gxrc_recruit 第 {} 页检测到重复内容，已停止翻页", pageIndex);
                break;
            }

            for (CollectedSoeItem active : parsed.activeItems()) {
                expiredByKey.remove(active.getJobKey());
                if (!activeByKey.containsKey(active.getJobKey()) && activeByKey.size() < maxItems) {
                    activeByKey.put(active.getJobKey(), active);
                }
            }
            for (CollectedSoeItem expired : parsed.expiredItems()) {
                if (!activeByKey.containsKey(expired.getJobKey())) {
                    expiredByKey.putIfAbsent(expired.getJobKey(), expired);
                }
            }

            if (stopRequested.getAsBoolean() || activeByKey.size() >= maxItems || pageIndex >= maxPages) {
                break;
            }

            int nextPage = pageIndex + 1;
            Optional<URI> nextUriOpt = SydwGxrcNoticeParser.resolveNextPageUri(originBaseUri, parsed.pagination(), nextPage);
            if (nextUriOpt.isEmpty()) {
                break;
            }
            URI nextUri = nextUriOpt.get();
            if (!visitedUrls.add(nextUri.toString())) {
                break;
            }

            URI validatedNextUri = SoeSourceValidator.validatePublicHttpUrl(nextUri.toString(), false);
            HttpResponse<String> nextResp = sendGet(validatedNextUri);
            if (nextResp.statusCode() == 412 || isDynamicWafChallengePage(nextResp.body())) {
                log.warn("sydw_gxrc_recruit 翻页第 {} 页触发动态安全防护（HTTP {}），保留已采集页", nextPage, nextResp.statusCode());
                break;
            }
            if (nextResp.statusCode() != 200) {
                log.warn("sydw_gxrc_recruit 翻页第 {} 页返回 HTTP {}，保留已采集页", nextPage, nextResp.statusCode());
                break;
            }

            URI resolvedNextUri = nextResp.uri() != null ? nextResp.uri() : validatedNextUri;
            if (!SydwGxrcNoticeParser.isSameOrigin(originBaseUri, resolvedNextUri)) {
                log.warn("sydw_gxrc_recruit 翻页第 {} 页跳转到非同源地址 {}，已拒绝", nextPage, resolvedNextUri);
                break;
            }
            if (!resolvedNextUri.toString().equals(nextUri.toString()) && !visitedUrls.add(resolvedNextUri.toString())) {
                log.debug("sydw_gxrc_recruit 翻页第 {} 页重定向回已访问页面 {}，已停止", nextPage, resolvedNextUri);
                break;
            }

            currentResp = nextResp;
            currentUri = resolvedNextUri;
            pageIndex = nextPage;
        }

        if (!stopRequested.getAsBoolean() && !expiredByKey.isEmpty()) {
            int closedCount = closeExistingExpiredNotices(source.getId(), expiredByKey.values());
            if (closedCount > 0) {
                log.info("sydw_gxrc_recruit 复查已过期公告并关闭已有在招记录 {} 条", closedCount);
            }
        }

        return new ArrayList<>(activeByKey.values());
    }

    private int closeExistingExpiredNotices(String sourceId, Collection<CollectedSoeItem> expiredItems) {
        if (soeJobMapper == null || expiredItems == null || expiredItems.isEmpty()) {
            return 0;
        }
        int closedCount = 0;
        LocalDateTime now = LocalDateTime.now();
        for (CollectedSoeItem expired : expiredItems) {
            if (expired == null || expired.getJobKey() == null || expired.getJobKey().isBlank()) continue;
            SoeJobEntity existing = soeJobMapper.selectOne(new QueryWrapper<SoeJobEntity>()
                    .eq("job_key", expired.getJobKey())
                    .eq("source_id", sourceId)
                    .last("LIMIT 1"));
            if (existing == null || existing.getId() == null) continue;
            if (BossService.OBS_CLOSED_CONFIRMED.equals(existing.getObservationStatus())) continue;
            if (Integer.valueOf(1).equals(existing.getUserIgnored())) continue;
            if (Integer.valueOf(BossService.ARCHIVE_MANUAL_CLOSED).equals(existing.getUserArchived())) continue;

            boolean marked;
            if (soePlatformJobAdapter != null) {
                marked = soePlatformJobAdapter.markObjectivePlatformClosed(existing.getId());
            } else {
                UpdateWrapper<SoeJobEntity> update = new UpdateWrapper<SoeJobEntity>()
                        .eq("id", existing.getId())
                        .set("observation_status", BossService.OBS_CLOSED_CONFIRMED)
                        .set("recruitment_status", SydwGxrcNoticeParser.STATUS_EXPIRED_LABEL)
                        .set("closed_at", existing.getClosedAt() != null
                                ? existing.getClosedAt()
                                : (existing.getDeadlineAt() != null ? existing.getDeadlineAt() : now));
                if (Integer.valueOf(BossService.ARCHIVE_STALE_FOLDED).equals(existing.getUserArchived())) {
                    update.set("user_archived", BossService.ARCHIVE_NONE);
                }
                marked = soeJobMapper.update(null, update) > 0;
            }

            if (marked) {
                closedCount++;
                if (jobChangeLogService != null) {
                    try {
                        var canonical = SoePlatformJobAdapter.toCanonical(existing);
                        if (canonical != null) {
                            jobChangeLogService.recordManualLifecycleChange(
                                    ScoringModels.PLATFORM_SOE,
                                    canonical.toScoringView(),
                                    JobChangeLogService.TYPE_CLOSED,
                                    firstNonBlank(existing.getRecruitmentStatus(), SydwGxrcNoticeParser.STATUS_ACTIVE_LABEL),
                                    SydwGxrcNoticeParser.STATUS_EXPIRED_LABEL,
                                    "广西人才网事业单位公告列表标记为已过期，已自动关闭在招状态"
                            );
                        }
                    } catch (Exception ignored) {}
                }
            }
        }
        return closedCount;
    }

    private HttpResponse<String> sendGet(URI uri) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .GET()
                .build();
        return SoeSourceValidator.sendPublic(httpClient, req);
    }

    public static List<CollectedSoeItem> parseNoticeHtml(String html, URI baseUri, SourceItemView source) {
        return parseNoticeHtml(html, baseUri, source, null);
    }

    static List<CollectedSoeItem> parseNoticeHtml(
            String html, URI baseUri, SourceItemView source, List<String> allowedTypes
    ) {
        if (html == null || html.isBlank()) return List.of();
        int maxItems = com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(MAX_ITEMS_PER_SOURCE);
        if (SydwGxrcNoticeParser.isSydwSource(source)) {
            return SydwGxrcNoticeParser.parseActiveNotices(html, baseUri, source, allowedTypes, maxItems);
        }
        Map<String, CollectedSoeItem> dedup = new LinkedHashMap<>();
        Matcher m = ANCHOR_PATTERN.matcher(html);

        String sourceId = source != null ? source.getId() : "html_notice";
        String subPlatform = source != null && source.getName() != null ? source.getName() : baseUri.getHost();
        String province = source != null ? source.getProvince() : null;

        while (m.find() && dedup.size() < maxItems) {
            String fullTag = m.group(0);
            String rawHref = m.group(1).trim();
            if (rawHref.startsWith("javascript:") || rawHref.startsWith("mailto:") || rawHref.equals("/") || rawHref.equals("./")) {
                continue;
            }
            String innerText = cleanHtmlText(m.group(2));
            String titleAttr = extractTitleAttr(fullTag);
            // 任一来源文本命中招投标/拟录用/面试结果等负排词时直接跳过，防止旧 title 属性掩盖可见文本中的结果公示后缀。
            if (containsNegativeNoticeSignal(titleAttr) || containsNegativeNoticeSignal(innerText)) continue;
            String title = resolveNoticeTitle(titleAttr, innerText);
            if (!isUsableNoticeTitle(title)) continue;

            URI resolved;
            try {
                resolved = baseUri.resolve(rawHref);
            } catch (Exception e) {
                continue;
            }
            String finalUrl = resolved.toString();
            if (!finalUrl.startsWith("http://") && !finalUrl.startsWith("https://")) continue;
            // 跳过栏目索引页自身（仅保留具体公告详情页或微信推文）
            if (finalUrl.equals(baseUri.toString()) || finalUrl.endsWith("/index.html") || finalUrl.endsWith("/index.shtml")) {
                continue;
            }

            String domain = resolved.getHost() != null ? resolved.getHost() : baseUri.getHost();
            String key = "notice:" + sourceId + ":" + sha256Short(finalUrl);
            if (dedup.containsKey(key)) continue;

            String company = inferCompanyFromNoticeTitle(title, subPlatform);
            String recType = inferNoticeRecruitType(title);
            if (allowedTypes != null && !allowedTypes.isEmpty() && !allowedTypes.contains(recType)) continue;
            LocalDateTime pubDate = extractDateHint(innerText, title, finalUrl);

            List<String> labels = new ArrayList<>();
            labels.add("官方公告");
            if (province != null && !province.isBlank()) labels.add(province);
            if (SoeModels.RECRUIT_CAMPUS.equals(recType)) labels.add("校招");
            else if (SoeModels.RECRUIT_SOCIAL.equals(recType)) labels.add("社招");

            dedup.put(key, CollectedSoeItem.builder()
                    .jobKey(key)
                    .sourceId(sourceId)
                    .sourceEngine(SoeModels.ENGINE_HTML_NOTICE)
                    .sourceSubPlatform(subPlatform)
                    .officialDomain(domain)
                    .entryType(SoeModels.ENTRY_NOTICE)
                    .industry(source != null ? source.getIndustry() : null)
                    .companyName(company)
                    .groupName(source != null ? source.getGroupName() : subPlatform)
                    .companyNature(source != null && source.getCompanyNature() != null ? source.getCompanyNature() : "国资公告")
                    .companyTier(source != null && source.getCompanyTier() != null
                            ? source.getCompanyTier()
                            : ("全国".equals(province) ? SoeModels.TIER_CENTRAL_SOE : SoeModels.TIER_PROVINCIAL_SOE))
                    .jobName(title)
                    .recruitmentType(recType)
                    .salary(null)
                    .location(province != null && !"全国".equals(province) ? province : null)
                    .jobDescription("来自「" + subPlatform + "」的官方招聘公告。点击下方链接可查看公告原文与附件岗位表，或在抽屉中上传官方 Excel/Word 岗位表按简历一键筛岗。")
                    .jobLabels(labels)
                    .jobUrl(finalUrl)
                    .recruitmentStatus("在招")
                    .publishedAt(pubDate)
                    .sourceType(CanonicalJob.SOURCE_SUBSCRIPTION)
                    .build());
        }
        return new ArrayList<>(dedup.values());
    }

    public static List<CollectedSoeItem> parseRssXml(String xml, SourceItemView source) throws Exception {
        return parseRssXml(xml, source, null);
    }

    private static List<CollectedSoeItem> parseRssXml(
            String xml, SourceItemView source, List<String> allowedTypes
    ) throws Exception {
        if (xml == null || xml.isBlank()) return List.of();
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        // 严格防 XXE
        dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        dbf.setExpandEntityReferences(false);
        DocumentBuilder builder = dbf.newDocumentBuilder();
        Document doc = builder.parse(new InputSource(new StringReader(xml.trim())));

        List<CollectedSoeItem> out = new ArrayList<>();
        String sourceId = source != null ? source.getId() : "rss_custom";
        String subPlatform = source != null && source.getName() != null ? source.getName() : "自定义 RSS 招聘源";
        String fallbackDomain = source != null ? source.getOfficialDomain() : "";

        // 兼容 RSS 2.0 <item> 与 Atom <entry>
        NodeList items = doc.getElementsByTagName("item");
        if (items.getLength() == 0) {
            items = doc.getElementsByTagName("entry");
        }
        int maxItems = com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(MAX_ITEMS_PER_SOURCE);
        for (int i = 0; i < items.getLength() && out.size() < maxItems; i++) {
            if (!(items.item(i) instanceof Element el)) continue;
            String title = cleanHtmlText(childText(el, "title"));
            String link = extractFeedLink(el);
            if (title == null || title.isBlank() || link == null || link.isBlank()) continue;
            if (!link.startsWith("http://") && !link.startsWith("https://")) continue;
            String recType = inferNoticeRecruitType(title);
            if (allowedTypes != null && !allowedTypes.isEmpty() && !allowedTypes.contains(recType)) continue;

            String desc = cleanHtmlText(firstNonBlank(
                    childText(el, "description"),
                    childText(el, "summary"),
                    childText(el, "content")
            ));
            String pubRaw = firstNonBlank(childText(el, "pubDate"), childText(el, "updated"), childText(el, "published"));
            LocalDateTime pub = parseRssDate(pubRaw);
            String domain = fallbackDomain;
            try {
                String h = URI.create(link).getHost();
                if (h != null && !h.isBlank()) domain = h;
            } catch (Exception ignored) {}

            out.add(CollectedSoeItem.builder()
                    .jobKey("notice:" + sourceId + ":" + sha256Short(link))
                    .sourceId(sourceId)
                    .sourceEngine(SoeModels.ENGINE_RSS_FEED)
                    .sourceSubPlatform(subPlatform)
                    .officialDomain(domain != null ? domain : "")
                    .entryType(SoeModels.ENTRY_NOTICE)
                    .companyName(inferCompanyFromNoticeTitle(title, subPlatform))
                    .companyNature("公开订阅源")
                    .companyTier(SoeModels.TIER_OTHER)
                    .jobName(title)
                    .recruitmentType(recType)
                    .location(source != null ? source.getProvince() : null)
                    .jobDescription(desc != null && !desc.isBlank() ? desc : "来自公开 RSS 订阅源，点击查看详情原文。")
                    .jobLabels(List.of("RSS订阅", "招聘公告"))
                    .jobUrl(link)
                    .recruitmentStatus("在招")
                    .publishedAt(pub)
                    .sourceType(CanonicalJob.SOURCE_SUBSCRIPTION)
                    .build());
        }
        return out;
    }

    public static boolean isValidRecruitmentNoticeTitle(String title) {
        if (title == null || title.isBlank()) return false;
        if (NEGATIVE_PROCUREMENT.matcher(title).find()) return false;
        return POSITIVE_RECRUIT.matcher(title).find();
    }

    static String inferCompanyFromNoticeTitle(String title, String fallback) {
        if (title == null || title.isBlank()) return fallback;
        String clean = title.replaceAll("^【[^】]{1,8}】", "")
                .replaceAll("^关于", "")
                .replaceAll("^20\\d{2}年(?:度)?(?:“[^”]+”)?", "")
                .trim();
        Matcher m = Pattern.compile("^([\\u4e00-\\u9fa5A-Za-z0-9（()）]{2,26}?(?:有限公司|集团|公司|银行|证券|研究院|研究所|学院|大学|医院|国资委|委属单位|委属事业单位|中心))").matcher(clean);
        if (m.find()) {
            return m.group(1);
        }
        return fallback;
    }

    private static String inferNoticeRecruitType(String title) {
        if (title == null) return SoeModels.RECRUIT_GENERAL;
        if (title.contains("实习")) return SoeModels.RECRUIT_INTERN;
        if (title.contains("校招") || title.contains("校园") || title.contains("毕业生") || title.contains("应届") || title.contains("届")) {
            return SoeModels.RECRUIT_CAMPUS;
        }
        if (title.contains("社招") || title.contains("社会招聘") || title.contains("市场化选聘")) {
            return SoeModels.RECRUIT_SOCIAL;
        }
        return SoeModels.RECRUIT_GENERAL;
    }

    private static boolean isUsableNoticeTitle(String title) {
        return title != null && title.length() >= 8 && title.length() <= 120 && isValidRecruitmentNoticeTitle(title);
    }

    private static boolean containsNegativeNoticeSignal(String text) {
        return text != null && !text.isBlank() && NEGATIVE_PROCUREMENT.matcher(text).find();
    }

    static String resolveNoticeTitle(String titleAttr, String innerText) {
        String cleanAttr = cleanNoticeCardNoise(titleAttr);
        String cleanInner = cleanNoticeCardNoise(innerText);
        if (cleanAttr != null && cleanAttr.length() >= 8 && !endsWithEllipsis(cleanAttr)) {
            if (cleanInner == null) return cleanAttr;
            // 通用 title 属性可能缺少卡片可见的校招、社招或实习信息。
            if (!endsWithEllipsis(cleanInner) && isUsableNoticeTitle(cleanInner)) {
                boolean moreSpecific = SoeModels.RECRUIT_GENERAL.equals(inferNoticeRecruitType(cleanAttr))
                        && !SoeModels.RECRUIT_GENERAL.equals(inferNoticeRecruitType(cleanInner));
                if (cleanInner.startsWith(cleanAttr) || moreSpecific) return cleanInner;
            }
            if (isValidRecruitmentNoticeTitle(cleanAttr) || cleanAttr.length() >= cleanInner.length()) {
                return cleanAttr;
            }
        }
        if (cleanInner != null && !cleanInner.isBlank()) {
            return cleanInner;
        }
        return cleanAttr;
    }

    private static boolean endsWithEllipsis(String text) {
        return text.endsWith("...") || text.endsWith("…") || text.endsWith("……");
    }

    private static String cleanNoticeCardNoise(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        s = CARD_LEADING_DATE_BOX.matcher(s).replaceFirst("");
        s = stripCardAction(s);
        Matcher trailing = trailingPublishDate(s);
        if (trailing != null) s = stripCardAction(s.substring(0, trailing.start()));
        return s.isEmpty() ? null : s;
    }

    private static String stripCardAction(String text) {
        return CARD_TRAILING_ACTION.matcher(text.trim()).replaceFirst("").trim();
    }

    // 标题清洗和发布日期提取共用同一判断，不能把报名截止日从正文中截掉。
    private static Matcher trailingPublishDate(String text) {
        Matcher date = TRAILING_STANDARD_DATE.matcher(text);
        if (!date.find() || isDeadlineContext(text, date.start(1), date.end(3))) return null;
        return date;
    }

    private static LocalDateTime extractDateHint(String rawAnchorText, String title, String url) {
        // 1. 优先读取卡片首尾的发布日期，避免被标题里的“报名截至”等截止日覆盖
        LocalDateTime fromCard = parseCardDate(rawAnchorText);
        if (fromCard != null) return fromCard;
        // 2. 其次读取 URL 中精确到日的发布路径（如 TRS WCM 的 t20261210_xxx.shtml）
        if (url != null) {
            Matcher full = DATE_IN_URL_FULL.matcher(url);
            if (full.find()) {
                LocalDateTime parsed = safeDate(full.group(1), full.group(2), full.group(3));
                if (parsed != null) return parsed;
            }
        }
        // 3. 标题日期仅作后备，且显式排除“报名截至 / 截止日期 / ...截止”等截止日语境
        LocalDateTime fromTitle = parseNonDeadlineDateFromText(title);
        if (fromTitle != null) return fromTitle;
        // 4. 兜底读取 URL 中的年月目录（当月 1 日）
        if (url != null) {
            Matcher ym = DATE_IN_URL.matcher(url);
            if (ym.find()) {
                LocalDateTime parsed = safeDate(ym.group(1), ym.group(2), "1");
                if (parsed != null) return parsed;
            }
        }
        return null;
    }

    private static LocalDateTime parseCardDate(String text) {
        if (text == null || text.isBlank()) return null;
        Matcher dym = DAY_YEAR_MONTH_PREFIX.matcher(text);
        if (dym.find()) {
            LocalDateTime parsed = safeDate(dym.group(2), dym.group(3), dym.group(1));
            if (parsed != null) return parsed;
        }
        Matcher ymd = YEAR_MONTH_DAY_PREFIX.matcher(text);
        if (ymd.find()) {
            LocalDateTime parsed = safeDate(ymd.group(1), ymd.group(2), ymd.group(3));
            if (parsed != null) return parsed;
        }
        Matcher leading = LEADING_STANDARD_DATE.matcher(text);
        if (leading.find()) {
            LocalDateTime parsed = safeDate(leading.group(1), leading.group(2), leading.group(3));
            if (parsed != null) return parsed;
        }
        Matcher trailing = trailingPublishDate(stripCardAction(text));
        return trailing == null ? null : safeDate(trailing.group(1), trailing.group(2), trailing.group(3));
    }

    private static LocalDateTime parseNonDeadlineDateFromText(String text) {
        if (text == null || text.isBlank()) return null;
        Matcher m = DATE_IN_TEXT.matcher(text);
        while (m.find()) {
            if (isDeadlineContext(text, m.start(), m.end())) continue;
            LocalDateTime parsed = safeDate(m.group(1), m.group(2), m.group(3));
            if (parsed != null) return parsed;
        }
        return null;
    }

    private static boolean isDeadlineContext(String text, int start, int end) {
        String before = text.substring(Math.max(0, start - 14), start);
        if (DEADLINE_DATE_PREFIX.matcher(before).find()) return true;
        String after = text.substring(end, Math.min(text.length(), end + 12));
        return DEADLINE_DATE_SUFFIX.matcher(after).find();
    }

    private static LocalDateTime safeDate(String year, String month, String day) {
        try {
            return LocalDate.of(Integer.parseInt(year), Integer.parseInt(month), Integer.parseInt(day)).atStartOfDay();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static LocalDateTime parseRssDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        try {
            return ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME).toLocalDateTime();
        } catch (Exception ignored) {}
        try {
            return ZonedDateTime.parse(s).toLocalDateTime();
        } catch (Exception ignored) {}
        return IguopinSoeCollector.parseDateTime(s);
    }

    private static String extractFeedLink(Element el) {
        NodeList links = el.getElementsByTagName("link");
        if (links.getLength() == 0) return null;
        for (int i = 0; i < links.getLength(); i++) {
            if (links.item(i) instanceof Element linkEl) {
                String href = linkEl.getAttribute("href");
                if (href != null && !href.isBlank()) return href.trim();
                String txt = linkEl.getTextContent();
                if (txt != null && !txt.isBlank()) return txt.trim();
            }
        }
        return null;
    }

    private static String childText(Element el, String tag) {
        NodeList list = el.getElementsByTagName(tag);
        if (list.getLength() == 0) return null;
        String txt = list.item(0).getTextContent();
        return txt != null ? txt.trim() : null;
    }

    private static String extractTitleAttr(String tagHtml) {
        Matcher m = TITLE_ATTR_PATTERN.matcher(tagHtml);
        return m.find() ? cleanHtmlText(m.group(1)) : null;
    }

    static boolean isDynamicWafChallengePage(String body) {
        if (body == null || body.isEmpty()) return false;
        return body.contains("$_ts")
                || (body.contains("HuaweiCloudWAF") && body.contains("Please Enable JavaScript"));
    }

    private static String cleanHtmlText(String raw) {
        if (raw == null) return null;
        String s = HTML_COMMENT_PATTERN.matcher(raw).replaceAll(" ")
                .replaceAll("<[^>]+>", " ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replaceAll("\\s+", " ")
                .trim();
        return s.isEmpty() ? null : s;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    public static String sha256Short(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
