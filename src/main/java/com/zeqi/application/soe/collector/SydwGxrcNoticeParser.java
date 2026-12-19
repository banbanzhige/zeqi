package com.zeqi.application.soe.collector;

import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.soe.collector.SoeCollector.CollectedSoeItem;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.SourceItemView;

import java.net.URI;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 广西人才网事业单位招聘报名频道（sydw.gxrc.com，sourceId = sydw_gxrc_recruit）专用行解析与分页工具。
 * <p>
 * 现网 DOM 实测基线：2026-12-19
 * 1. 仅解析 #Newslist 内的 &lt;li&gt; 行，同行读取 .state-wrap .state（或 .state）、.tit a[href] 与 .date span；
 * 2. 严格区分「报名中 / 已过期 / 未知」，列表日期仅落入 publishedAt，严禁写入 deadlineAt；
 * 3. 链接域名与路径白名单锁定 sydw.gxrc.com/Sydw/ArticleDetail/&lt;uuid&gt; 与 www.gxrc.com/Article/info/&lt;uuid&gt;，
 *    保留原始可访问链接，按「主机 + 路径族 + 规范 32 位小写 GUID」构造去重身份（排除 ?v= 等易变参数）；
 * 4. 翻页读取 #mvcPaper 的同源 data-urlformat（/?articleType=0&amp;pageindex=N），供采集器按预算有界回看并防重复页。
 */
public final class SydwGxrcNoticeParser {

    public static final String SOURCE_ID = "sydw_gxrc_recruit";
    public static final String STATUS_ACTIVE_LABEL = "在招";
    public static final String STATUS_EXPIRED_LABEL = "已过报名截止";
    static final int DEFAULT_MAX_PAGES = 5;

    private static final String HOST_SYDW = "sydw.gxrc.com";
    private static final String HOST_WWW = "www.gxrc.com";
    private static final String FAMILY_SYDW_DETAIL = "sydw_articledetail";
    private static final String FAMILY_WWW_ARTICLE = "article_info";
    private static final String ZERO_GUID_32 = "00000000000000000000000000000000";

    private static final Pattern COMMENT_PATTERN = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern SCRIPT_STYLE_PATTERN = Pattern.compile(
            "<(script|style)\\b[^>]*>.*?</\\1\\s*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern TAG_PATTERN = Pattern.compile("<(/?)([a-zA-Z][a-zA-Z0-9:-]*)\\b([^>]*)>");
    private static final Pattern ENTITY_NUMERIC_DEC = Pattern.compile("&#(\\d+);");
    private static final Pattern ENTITY_NUMERIC_HEX = Pattern.compile("&#[xX]([0-9a-fA-F]+);");

    private static final Pattern SYDW_DETAIL_PATH = Pattern.compile(
            "^/Sydw/ArticleDetail/([0-9a-fA-F]{32}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?:\\.html|\\.htm)?/?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern WWW_ARTICLE_PATH = Pattern.compile(
            "^/Article/info/([0-9a-fA-F]{32}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?:\\.html|\\.htm)?/?$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern POSITIVE_RECRUIT = Pattern.compile(
            "(招聘|招录|招考|选聘|选调|公开选调|招募|招收|博士后招收|博士后|校招|社招|人才引进|引才|管培生|实习生|诚聘|纳贤|英培计划|特岗教师|三支一扶|西部计划|见习岗位|就业见习|公开遴选|遴选)"
    );
    private static final Pattern NEGATIVE_NOTICE = Pattern.compile(
            "(招标|中标|采购|成交公告|竞价|竞争性谈判|磋商|询价|拍卖|比选|审计中介|评估机构|施工工程|行政决策|停车泊位|资产转让|产权交易"
                    + "|公示|成绩|分数线|取消|核减|终止招聘|暂停招聘|作废"
                    + "|拟聘用|拟录用|拟聘人员|拟录人员|聘用名单|录用名单|入围名单|入围人选|面试名单|体检名单|考察名单|递补名单|递补人员|递补公告|递补通知"
                    + "|笔试公告|笔试安排|笔试通知|笔试时间|笔试考点|考场安排|考点安排|准考证打印|打印准考证|面试公告|面试通知|面试安排|面试时间|面试有关事项|面试方案"
                    + "|体检通知|体检公告|体检安排|体检有关事项|考察通知|考察公告|资格复审|资格审查结果|资格审核结果"
                    + "|系统维护|系统升级|网站维护|考务通知|注意事项通知|温馨提示|报考指南|考试大纲|政策解答|常见问题)"
    );

    private static final Pattern DATE_TIME_PATTERN = Pattern.compile(
            "(20\\d{2})[-/年.](\\d{1,2})[-/月.](\\d{1,2})(?:日)?(?:\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?"
    );
    private static final Pattern COMPANY_PREFIX_PATTERN = Pattern.compile(
            "^([\\u4e00-\\u9fa5A-Za-z0-9（()）·]{2,32}?(?:有限公司|集团|公司|银行|证券|研究院|研究所|学院|大学|医院|国资委|委属单位|委属事业单位|直属事业单位|事业单位|委员会|中心|小学|中学|学校|幼儿园|厅|局|馆|院|站|所))"
    );

    private static final Set<String> ACTIVE_STATES = Set.of("报名中", "正在报名");
    private static final Set<String> EXPIRED_STATES = Set.of(
            "已过期", "已结束", "已截止", "报名已截止", "报名结束", "报名截止", "过期"
    );

    private SydwGxrcNoticeParser() {}

    public enum NoticeState {
        ACTIVE,
        EXPIRED,
        UNKNOWN
    }

    public record CanonicalNoticeIdentity(
            String host,
            String pathFamily,
            String normalizedGuid32,
            String clickableUrl
    ) {
        public String canonicalId() {
            return host + "/" + pathFamily + "/" + normalizedGuid32;
        }

        public String toJobKey(String sourceId) {
            String sid = (sourceId != null && !sourceId.isBlank()) ? sourceId.trim() : SOURCE_ID;
            return "notice:" + sid + ":" + host + ":" + pathFamily + ":" + normalizedGuid32;
        }
    }

    public record PaginationInfo(
            String urlFormat,
            String pageParameter,
            Integer totalPages,
            Set<Integer> discoveredPages,
            boolean hasActiveNextLink,
            Map<Integer, String> explicitPageUrls
    ) {
        public static PaginationInfo empty() {
            return new PaginationInfo(null, "pageindex", null, Set.of(), false, Map.of());
        }

        public boolean hasPage(int pageNumber) {
            if (pageNumber < 2) return false;
            if (totalPages != null && totalPages > 0) {
                return pageNumber <= totalPages;
            }
            if (discoveredPages != null) {
                for (Integer p : discoveredPages) {
                    if (p != null && p >= pageNumber) {
                        return true;
                    }
                }
            }
            return hasActiveNextLink && urlFormat != null && !urlFormat.isBlank();
        }
    }

    public record ParsedPage(
            List<CollectedSoeItem> activeItems,
            List<CollectedSoeItem> expiredItems,
            List<String> rowSignatureKeys,
            int totalRows,
            int unknownStatusCount,
            int filteredOutCount,
            PaginationInfo pagination
    ) {}

    public static boolean isSydwSource(SourceItemView source) {
        return source != null && source.getId() != null
                && SOURCE_ID.equalsIgnoreCase(source.getId().trim());
    }

    public static boolean isValidNoticeTitle(String title) {
        if (title == null || title.isBlank()) return false;
        String clean = title.trim();
        if (clean.length() < 8 || clean.length() > 180) return false;
        if (NEGATIVE_NOTICE.matcher(clean).find()) return false;
        return POSITIVE_RECRUIT.matcher(clean).find();
    }

    public static NoticeState classifyState(String rawStateText) {
        String cleaned = cleanHtmlText(rawStateText);
        if (cleaned == null) return NoticeState.UNKNOWN;
        String normalized = cleaned.replaceAll("[\\[\\]【】()（）\\s:：]", "");
        if (normalized.isEmpty()) return NoticeState.UNKNOWN;
        if (ACTIVE_STATES.contains(normalized)) return NoticeState.ACTIVE;
        if (EXPIRED_STATES.contains(normalized)) return NoticeState.EXPIRED;
        return NoticeState.UNKNOWN;
    }

    /**
     * 校验并规范化广西事业单位公告链接：
     * 仅放行 sydw.gxrc.com/Sydw/ArticleDetail/&lt;uuid&gt; 与 www.gxrc.com/Article/info/&lt;uuid&gt;，
     * 保留原始可访问链接（含 ?v= 等参数），身份基于「主机 + 路径族 + 规范 32 位小写 GUID」且排除查询串。
     */
    public static Optional<CanonicalNoticeIdentity> resolveCanonicalIdentity(URI baseUri, String rawHref) {
        if (baseUri == null || rawHref == null) return Optional.empty();
        String href = decodeHtmlEntities(rawHref).trim();
        if (href.isEmpty()
                || href.startsWith("#")
                || href.toLowerCase(Locale.ROOT).startsWith("javascript:")
                || href.toLowerCase(Locale.ROOT).startsWith("mailto:")) {
            return Optional.empty();
        }
        URI resolved;
        try {
            resolved = baseUri.resolve(href);
        } catch (Exception e) {
            return Optional.empty();
        }
        String scheme = resolved.getScheme() != null ? resolved.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) return Optional.empty();
        if (resolved.getUserInfo() != null) return Optional.empty();
        int port = resolved.getPort();
        if (port != -1 && !("http".equals(scheme) && port == 80) && !("https".equals(scheme) && port == 443)) {
            return Optional.empty();
        }
        String rawHost = resolved.getHost();
        if (rawHost == null || rawHost.isBlank()) return Optional.empty();
        String host = rawHost.toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
        String path = resolved.getPath();
        if (path == null || path.isBlank()) return Optional.empty();

        String pathFamily;
        String rawGuid;
        if (HOST_SYDW.equals(host)) {
            Matcher m = SYDW_DETAIL_PATH.matcher(path);
            if (!m.matches()) return Optional.empty();
            pathFamily = FAMILY_SYDW_DETAIL;
            rawGuid = m.group(1);
        } else if (HOST_WWW.equals(host)) {
            Matcher m = WWW_ARTICLE_PATH.matcher(path);
            if (!m.matches()) return Optional.empty();
            pathFamily = FAMILY_WWW_ARTICLE;
            rawGuid = m.group(1);
        } else {
            return Optional.empty();
        }

        String guid32 = rawGuid.replace("-", "").toLowerCase(Locale.ROOT);
        if (guid32.length() != 32 || ZERO_GUID_32.equals(guid32)) {
            return Optional.empty();
        }
        String clickableUrl = stripFragment(resolved);
        return Optional.of(new CanonicalNoticeIdentity(host, pathFamily, guid32, clickableUrl));
    }

    public static ParsedPage parsePage(
            String html,
            URI baseUri,
            SourceItemView source,
            List<String> allowedTypes
    ) {
        if (html == null || html.isBlank() || baseUri == null) {
            return new ParsedPage(List.of(), List.of(), List.of(), 0, 0, 0, PaginationInfo.empty());
        }
        String sanitized = stripCommentsAndScripts(html);
        PaginationInfo pagination = parsePagination(sanitized, baseUri);

        ElementMatch newsList = extractElementById(sanitized, "Newslist");
        if (newsList == null) {
            return new ParsedPage(List.of(), List.of(), List.of(), 0, 0, 0, pagination);
        }

        List<String> liRows = extractTopLevelElements(newsList.innerHtml(), "li");
        if (liRows.isEmpty()) {
            return new ParsedPage(List.of(), List.of(), List.of(), 0, 0, 0, pagination);
        }

        String sourceId = (source != null && source.getId() != null && !source.getId().isBlank())
                ? source.getId().trim()
                : SOURCE_ID;
        String subPlatform = (source != null && source.getName() != null && !source.getName().isBlank())
                ? source.getName().trim()
                : "广西人才网 · 事业单位招聘报名";
        String province = (source != null && source.getProvince() != null && !source.getProvince().isBlank())
                ? source.getProvince().trim()
                : "广西";
        String groupName = (source != null && source.getGroupName() != null && !source.getGroupName().isBlank())
                ? source.getGroupName().trim()
                : "广西人才网事业单位频道";
        String companyNature = (source != null && source.getCompanyNature() != null && !source.getCompanyNature().isBlank())
                ? source.getCompanyNature().trim()
                : "机关事业单位";
        String companyTier = (source != null && source.getCompanyTier() != null && !source.getCompanyTier().isBlank())
                ? source.getCompanyTier().trim()
                : SoeModels.TIER_PUBLIC_INSTITUTION;
        String industry = (source != null && source.getIndustry() != null && !source.getIndustry().isBlank())
                ? source.getIndustry().trim()
                : "全行业";

        Map<String, CollectedSoeItem> activeByKey = new LinkedHashMap<>();
        Map<String, CollectedSoeItem> expiredByKey = new LinkedHashMap<>();
        List<String> rowSignatureKeys = new ArrayList<>();
        int unknownCount = 0;
        int filteredOutCount = 0;

        for (String rowHtml : liRows) {
            AnchorInfo anchor = extractTitleAnchor(rowHtml);
            if (anchor == null) {
                filteredOutCount++;
                continue;
            }
            Optional<CanonicalNoticeIdentity> idOpt = resolveCanonicalIdentity(baseUri, anchor.rawHref());
            if (idOpt.isEmpty()) {
                filteredOutCount++;
                continue;
            }
            CanonicalNoticeIdentity identity = idOpt.get();
            String jobKey = identity.toJobKey(sourceId);
            NoticeState state = classifyState(extractStateHtml(rowHtml));
            rowSignatureKeys.add(jobKey + "|" + state.name());

            String title = chooseBestTitle(anchor.titleAttr(), anchor.innerText());
            if (!isValidNoticeTitle(title)) {
                filteredOutCount++;
                continue;
            }

            if (state == NoticeState.UNKNOWN) {
                unknownCount++;
                continue;
            }

            LocalDateTime publishedAt = extractRowPublishDate(rowHtml);
            String recType = inferRecruitType(title);
            String company = inferCompanyName(title, subPlatform);

            if (state == NoticeState.ACTIVE) {
                if (allowedTypes != null && !allowedTypes.isEmpty() && !allowedTypes.contains(recType)) {
                    filteredOutCount++;
                    continue;
                }
                if (activeByKey.containsKey(jobKey)) {
                    continue;
                }
                expiredByKey.remove(jobKey);
                activeByKey.put(jobKey, buildItem(
                        jobKey, sourceId, subPlatform, groupName, companyNature, companyTier,
                        industry, province, identity, company, title, recType, publishedAt, true
                ));
            } else if (state == NoticeState.EXPIRED) {
                if (activeByKey.containsKey(jobKey) || expiredByKey.containsKey(jobKey)) {
                    continue;
                }
                expiredByKey.put(jobKey, buildItem(
                        jobKey, sourceId, subPlatform, groupName, companyNature, companyTier,
                        industry, province, identity, company, title, recType, publishedAt, false
                ));
            }
        }

        return new ParsedPage(
                new ArrayList<>(activeByKey.values()),
                new ArrayList<>(expiredByKey.values()),
                rowSignatureKeys,
                liRows.size(),
                unknownCount,
                filteredOutCount,
                pagination
        );
    }

    public static List<CollectedSoeItem> parseActiveNotices(
            String html,
            URI baseUri,
            SourceItemView source,
            List<String> allowedTypes,
            int maxItems
    ) {
        ParsedPage page = parsePage(html, baseUri, source, allowedTypes);
        if (maxItems > 0 && page.activeItems().size() > maxItems) {
            return new ArrayList<>(page.activeItems().subList(0, maxItems));
        }
        return page.activeItems();
    }

    /**
     * 基于 #mvcPaper 构造下一页同源 URL，并做严格同源与非降级校验。
     */
    public static Optional<URI> resolveNextPageUri(URI originBaseUri, PaginationInfo pagination, int nextPageIndex) {
        if (originBaseUri == null || pagination == null || !pagination.hasPage(nextPageIndex)) {
            return Optional.empty();
        }
        String rawTarget = null;
        if (pagination.urlFormat() != null && !pagination.urlFormat().isBlank()) {
            rawTarget = formatPageUrl(pagination.urlFormat(), pagination.pageParameter(), nextPageIndex);
        }
        if ((rawTarget == null || rawTarget.isBlank()) && pagination.explicitPageUrls() != null) {
            rawTarget = pagination.explicitPageUrls().get(nextPageIndex);
        }
        if (rawTarget == null || rawTarget.isBlank()) {
            return Optional.empty();
        }
        URI resolved;
        try {
            resolved = originBaseUri.resolve(rawTarget.trim());
        } catch (Exception e) {
            return Optional.empty();
        }
        if (!isSameOrigin(originBaseUri, resolved)) {
            return Optional.empty();
        }
        return Optional.of(URI.create(stripFragment(resolved)));
    }

    static boolean isSameOrigin(URI origin, URI candidate) {
        if (origin == null || candidate == null) return false;
        if (candidate.getUserInfo() != null) return false;
        String originScheme = origin.getScheme() != null ? origin.getScheme().toLowerCase(Locale.ROOT) : "";
        String candScheme = candidate.getScheme() != null ? candidate.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!originScheme.equals(candScheme)) return false;
        if (!"http".equals(candScheme) && !"https".equals(candScheme)) return false;
        String originHost = origin.getHost() != null ? origin.getHost().toLowerCase(Locale.ROOT).replaceFirst("\\.$", "") : "";
        String candHost = candidate.getHost() != null ? candidate.getHost().toLowerCase(Locale.ROOT).replaceFirst("\\.$", "") : "";
        if (originHost.isEmpty() || !originHost.equals(candHost)) return false;
        return effectivePort(origin) == effectivePort(candidate);
    }

    static String formatPageUrl(String rawFormat, String pageParam, int pageNumber) {
        if (rawFormat == null || rawFormat.isBlank() || pageNumber < 1) return null;
        String format = decodeHtmlEntities(rawFormat).trim();
        String param = (pageParam != null && !pageParam.isBlank()) ? pageParam.trim() : "pageindex";
        String pageStr = String.valueOf(pageNumber);

        String placeholderRegex = "(?i)__" + Pattern.quote(param) + "__";
        if (Pattern.compile(placeholderRegex).matcher(format).find()) {
            return format.replaceAll(placeholderRegex, pageStr);
        }
        if (Pattern.compile("(?i)__pageindex__|__page__").matcher(format).find()) {
            return format.replaceAll("(?i)__pageindex__|__page__", pageStr);
        }
        if (Pattern.compile("(?i)\\{(?:0|page|pageindex)\\}").matcher(format).find()) {
            return format.replaceAll("(?i)\\{(?:0|page|pageindex)\\}", pageStr);
        }
        Pattern paramQuery = Pattern.compile("(?i)([?&]" + Pattern.quote(param) + "=)(\\d*)");
        Matcher pm = paramQuery.matcher(format);
        if (pm.find()) {
            return pm.replaceFirst("$1" + pageStr);
        }
        Pattern fallbackQuery = Pattern.compile("(?i)([?&]pageindex=)(\\d*)");
        Matcher fm = fallbackQuery.matcher(format);
        if (fm.find()) {
            return fm.replaceFirst("$1" + pageStr);
        }
        return null;
    }

    static PaginationInfo parsePagination(String sanitizedHtml, URI baseUri) {
        ElementMatch pager = extractElementById(sanitizedHtml, "mvcPaper");
        if (pager == null) {
            return PaginationInfo.empty();
        }
        String urlFormat = extractAttribute(pager.openTag(), "data-urlformat");
        if (urlFormat != null) {
            urlFormat = decodeHtmlEntities(urlFormat).trim();
            if (urlFormat.isEmpty()) urlFormat = null;
        }
        String pageParam = extractAttribute(pager.openTag(), "data-pageparameter");
        if (pageParam == null || pageParam.isBlank()) {
            pageParam = "pageindex";
        } else {
            pageParam = pageParam.trim();
        }
        Integer totalPages = parsePositiveInt(firstNonBlank(
                extractAttribute(pager.openTag(), "data-pagecount"),
                extractAttribute(pager.openTag(), "data-totalpages"),
                extractAttribute(pager.openTag(), "data-maxpage")
        ));

        Set<Integer> discovered = new TreeSet<>();
        Map<Integer, String> explicitUrls = new LinkedHashMap<>();
        boolean hasActiveNext = false;

        List<ElementMatch> anchors = extractTopLevelElementsWithTag(pager.innerHtml(), "a");
        for (ElementMatch anchor : anchors) {
            if (isDisabledTag(anchor.openTag())) continue;
            String rawHref = extractAttribute(anchor.openTag(), "href");
            if (rawHref == null) continue;
            String href = decodeHtmlEntities(rawHref).trim();
            if (href.isEmpty() || href.startsWith("#") || href.toLowerCase(Locale.ROOT).startsWith("javascript:")) {
                continue;
            }
            URI resolved;
            try {
                resolved = baseUri.resolve(href);
            } catch (Exception e) {
                continue;
            }
            if (!isSameOrigin(baseUri, resolved)) continue;
            Integer pageNo = extractQueryPageNumber(resolved.getRawQuery(), pageParam);
            if (pageNo != null && pageNo >= 1) {
                discovered.add(pageNo);
                explicitUrls.putIfAbsent(pageNo, stripFragment(resolved));
            }
            String text = cleanHtmlText(anchor.innerHtml());
            if (text != null && (text.contains("下一页") || ">".equals(text) || "»".equals(text))) {
                hasActiveNext = true;
            }
        }

        return new PaginationInfo(urlFormat, pageParam, totalPages, discovered, hasActiveNext, explicitUrls);
    }

    private static CollectedSoeItem buildItem(
            String jobKey,
            String sourceId,
            String subPlatform,
            String groupName,
            String companyNature,
            String companyTier,
            String industry,
            String province,
            CanonicalNoticeIdentity identity,
            String companyName,
            String title,
            String recType,
            LocalDateTime publishedAt,
            boolean active
    ) {
        List<String> labels = new ArrayList<>();
        labels.add("官方公告");
        if (province != null && !province.isBlank()) labels.add(province);
        labels.add("事业单位频道");
        labels.add(active ? "报名中" : "已过期");
        labels.add("编制以原文为准");
        if (SoeModels.RECRUIT_CAMPUS.equals(recType)) labels.add("校招");
        else if (SoeModels.RECRUIT_SOCIAL.equals(recType)) labels.add("社招");
        else if (SoeModels.RECRUIT_INTERN.equals(recType)) labels.add("实习");

        String statusNote = active ? "状态：报名中" : "状态：已过期";
        String desc = "来自「" + subPlatform + "」的公开招聘报名公告（" + statusNote
                + "；编制与用工性质以公告原文为准）。点击下方链接可查看公告原文与附件岗位表，或在抽屉中上传官方 Excel/Word 岗位表按简历一键筛岗。";

        return CollectedSoeItem.builder()
                .jobKey(jobKey)
                .sourceId(sourceId)
                .sourceEngine(SoeModels.ENGINE_HTML_NOTICE)
                .sourceSubPlatform(subPlatform)
                .officialDomain(identity.host())
                .entryType(SoeModels.ENTRY_NOTICE)
                .companyName(companyName)
                .groupName(groupName)
                .companyNature(companyNature)
                .companyTier(companyTier)
                .industry(industry)
                .jobName(title)
                .recruitmentType(recType)
                .salary(null)
                .location(!"全国".equals(province) ? province : null)
                .jobDescription(desc)
                .jobLabels(labels)
                .jobUrl(identity.clickableUrl())
                .recruitmentStatus(active ? STATUS_ACTIVE_LABEL : STATUS_EXPIRED_LABEL)
                .publishedAt(publishedAt)
                .deadlineAt(null) // 列表日期仅代表发布日期，严禁写入报名截止日
                .sourceType(CanonicalJob.SOURCE_SUBSCRIPTION)
                .build();
    }

    private static String extractStateHtml(String rowHtml) {
        ElementMatch stateWrap = extractFirstElementByClass(rowHtml, "state-wrap");
        if (stateWrap != null) {
            ElementMatch innerState = extractFirstElementByClass(stateWrap.innerHtml(), "state");
            return innerState != null ? innerState.innerHtml() : stateWrap.innerHtml();
        }
        ElementMatch directState = extractFirstElementByClass(rowHtml, "state");
        return directState != null ? directState.innerHtml() : null;
    }

    private record AnchorInfo(String rawHref, String titleAttr, String innerText) {}

    private static AnchorInfo extractTitleAnchor(String rowHtml) {
        ElementMatch titEl = extractFirstElementByClass(rowHtml, "tit");
        if (titEl == null) return null;
        ElementMatch anchorEl;
        if ("a".equalsIgnoreCase(titEl.tagName())) {
            anchorEl = titEl;
        } else {
            List<ElementMatch> anchors = extractTopLevelElementsWithTag(titEl.innerHtml(), "a");
            if (anchors.isEmpty()) return null;
            anchorEl = anchors.getFirst();
        }
        String rawHref = extractAttribute(anchorEl.openTag(), "href");
        if (rawHref == null || rawHref.isBlank()) return null;
        String titleAttr = cleanHtmlText(extractAttribute(anchorEl.openTag(), "title"));
        String innerText = cleanHtmlText(anchorEl.innerHtml());
        return new AnchorInfo(rawHref, titleAttr, innerText);
    }

    private static LocalDateTime extractRowPublishDate(String rowHtml) {
        ElementMatch dateEl = extractFirstElementByClass(rowHtml, "date");
        if (dateEl == null) return null;
        List<ElementMatch> spans = extractTopLevelElementsWithTag(dateEl.innerHtml(), "span");
        for (ElementMatch span : spans) {
            LocalDateTime dt = parseDateText(cleanHtmlText(span.innerHtml()));
            if (dt != null) return dt;
        }
        return parseDateText(cleanHtmlText(dateEl.innerHtml()));
    }

    static LocalDateTime parseDateText(String text) {
        if (text == null || text.isBlank()) return null;
        Matcher m = DATE_TIME_PATTERN.matcher(text);
        if (!m.find()) return null;
        try {
            int year = Integer.parseInt(m.group(1));
            int month = Integer.parseInt(m.group(2));
            int day = Integer.parseInt(m.group(3));
            LocalDate date = LocalDate.of(year, month, day);
            if (m.group(4) != null && m.group(5) != null) {
                int hour = Integer.parseInt(m.group(4));
                int minute = Integer.parseInt(m.group(5));
                int second = m.group(6) != null ? Integer.parseInt(m.group(6)) : 0;
                return date.atTime(hour, minute, second);
            }
            return date.atStartOfDay();
        } catch (Exception e) {
            return null;
        }
    }

    private static String chooseBestTitle(String titleAttr, String innerText) {
        if (titleAttr != null && !titleAttr.isBlank()) {
            if (innerText == null || innerText.isBlank()) {
                return titleAttr;
            }
            if (titleAttr.length() > innerText.length()) {
                return titleAttr;
            }
            boolean innerEllipsized = innerText.endsWith("...") || innerText.endsWith("…");
            boolean titleEllipsized = titleAttr.endsWith("...") || titleAttr.endsWith("…");
            if (innerEllipsized && !titleEllipsized && titleAttr.length() >= Math.max(8, innerText.length() - 3)) {
                return titleAttr;
            }
            if (titleAttr.length() == innerText.length() && titleAttr.length() >= 8) {
                return titleAttr;
            }
        }
        return innerText;
    }

    private static String inferCompanyName(String title, String fallback) {
        if (title == null || title.isBlank()) return fallback;
        String clean = title.replaceAll("^【[^】]{1,10}】", "")
                .replaceAll("^关于", "")
                .replaceAll("^20\\d{2}年(?:度)?(?:“[^”]+”)?", "")
                .trim();
        Matcher m = COMPANY_PREFIX_PATTERN.matcher(clean);
        if (m.find()) {
            return m.group(1);
        }
        return fallback;
    }

    private static String inferRecruitType(String title) {
        if (title == null) return SoeModels.RECRUIT_GENERAL;
        if (title.contains("实习") || title.contains("见习")) return SoeModels.RECRUIT_INTERN;
        if (title.contains("校招") || title.contains("校园") || title.contains("毕业生") || title.contains("应届") || title.contains("届")) {
            return SoeModels.RECRUIT_CAMPUS;
        }
        if (title.contains("社招") || title.contains("社会招聘") || title.contains("市场化选聘")) {
            return SoeModels.RECRUIT_SOCIAL;
        }
        return SoeModels.RECRUIT_GENERAL;
    }

    private static Integer extractQueryPageNumber(String rawQuery, String pageParam) {
        if (rawQuery == null || rawQuery.isBlank()) return null;
        String targetParam = (pageParam != null && !pageParam.isBlank()) ? pageParam : "pageindex";
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq).trim();
            if (k.equalsIgnoreCase(targetParam) || k.equalsIgnoreCase("pageindex")) {
                return parsePositiveInt(pair.substring(eq + 1).trim());
            }
        }
        return null;
    }

    private static Integer parsePositiveInt(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            int val = Integer.parseInt(raw.trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static String stripFragment(URI uri) {
        String s = uri.toString();
        int hash = s.indexOf('#');
        return hash >= 0 ? s.substring(0, hash) : s;
    }

    private static String stripCommentsAndScripts(String html) {
        String noComments = COMMENT_PATTERN.matcher(html).replaceAll("");
        return SCRIPT_STYLE_PATTERN.matcher(noComments).replaceAll("");
    }

    private record ElementMatch(String tagName, String openTag, String innerHtml) {}

    private static ElementMatch extractElementById(String html, String targetId) {
        Matcher m = TAG_PATTERN.matcher(html);
        while (m.find()) {
            if (!m.group(1).isEmpty()) continue; // skip closing tags
            String attrs = m.group(3);
            String id = extractAttribute(attrs, "id");
            if (id != null && id.trim().equalsIgnoreCase(targetId)) {
                return extractBalancedElement(html, m.group(2), m.group(0), m.end());
            }
        }
        return null;
    }

    private static ElementMatch extractFirstElementByClass(String html, String requiredClassToken) {
        Matcher m = TAG_PATTERN.matcher(html);
        while (m.find()) {
            if (!m.group(1).isEmpty()) continue;
            String cls = extractAttribute(m.group(3), "class");
            if (hasClassToken(cls, requiredClassToken)) {
                return extractBalancedElement(html, m.group(2), m.group(0), m.end());
            }
        }
        return null;
    }

    private static List<String> extractTopLevelElements(String html, String targetTagName) {
        List<ElementMatch> matches = extractTopLevelElementsWithTag(html, targetTagName);
        List<String> out = new ArrayList<>(matches.size());
        for (ElementMatch match : matches) {
            out.add(match.innerHtml());
        }
        return out;
    }

    private static List<ElementMatch> extractTopLevelElementsWithTag(String html, String targetTagName) {
        List<ElementMatch> out = new ArrayList<>();
        if (html == null || html.isEmpty()) return out;
        Matcher m = TAG_PATTERN.matcher(html);
        int depth = 0;
        String currentOpenTag = null;
        int innerStart = -1;
        while (m.find()) {
            String tag = m.group(2);
            if (!tag.equalsIgnoreCase(targetTagName)) continue;
            boolean closing = !m.group(1).isEmpty();
            boolean selfClosing = !closing && m.group(0).endsWith("/>");
            if (!closing) {
                if (depth == 0) {
                    if (selfClosing) {
                        out.add(new ElementMatch(tag, m.group(0), ""));
                    } else {
                        depth = 1;
                        currentOpenTag = m.group(0);
                        innerStart = m.end();
                    }
                } else if (!selfClosing) {
                    depth++;
                }
            } else if (depth > 0) {
                depth--;
                if (depth == 0 && innerStart >= 0) {
                    out.add(new ElementMatch(tag, currentOpenTag, html.substring(innerStart, m.start())));
                    currentOpenTag = null;
                    innerStart = -1;
                }
            }
        }
        return out;
    }

    private static ElementMatch extractBalancedElement(String html, String tagName, String openTag, int innerStart) {
        if (openTag.endsWith("/>")) {
            return new ElementMatch(tagName, openTag, "");
        }
        Matcher m = TAG_PATTERN.matcher(html);
        m.region(innerStart, html.length());
        int depth = 1;
        while (m.find()) {
            if (!m.group(2).equalsIgnoreCase(tagName)) continue;
            boolean closing = !m.group(1).isEmpty();
            boolean selfClosing = !closing && m.group(0).endsWith("/>");
            if (!closing) {
                if (!selfClosing) depth++;
            } else {
                depth--;
                if (depth == 0) {
                    return new ElementMatch(tagName, openTag, html.substring(innerStart, m.start()));
                }
            }
        }
        return new ElementMatch(tagName, openTag, html.substring(innerStart));
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Pattern> ATTR_PATTERN_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String extractAttribute(String tagOrAttrs, String attrName) {
        if (tagOrAttrs == null || tagOrAttrs.isEmpty() || attrName == null || attrName.isEmpty()) return null;
        String source = tagOrAttrs;
        if (source.startsWith("<")) {
            int spaceIdx = -1;
            for (int i = 1; i < source.length(); i++) {
                if (Character.isWhitespace(source.charAt(i))) {
                    spaceIdx = i;
                    break;
                }
            }
            if (spaceIdx < 0) return null;
            int end = source.length();
            if (end > spaceIdx && source.charAt(end - 1) == '>') end--;
            if (end > spaceIdx && source.charAt(end - 1) == '/') end--;
            source = source.substring(spaceIdx, end);
        }
        Pattern p = ATTR_PATTERN_CACHE.computeIfAbsent(attrName.toLowerCase(Locale.ROOT), key -> Pattern.compile(
                "(?:^|\\s)" + Pattern.quote(key) + "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))",
                Pattern.CASE_INSENSITIVE
        ));
        Matcher m = p.matcher(source);
        if (!m.find()) return null;
        if (m.group(1) != null) return m.group(1);
        if (m.group(2) != null) return m.group(2);
        return m.group(3);
    }

    private static boolean isDisabledTag(String openTag) {
        if (openTag == null) return false;
        if (Pattern.compile("(?:^|\\s)disabled(?:\\s*=|\\s|>|/>)", Pattern.CASE_INSENSITIVE).matcher(openTag).find()) {
            return true;
        }
        String cls = extractAttribute(openTag, "class");
        return hasClassToken(cls, "disabled");
    }

    private static boolean hasClassToken(String classAttr, String requiredToken) {
        if (classAttr == null || classAttr.isBlank()) return false;
        for (String token : classAttr.trim().split("\\s+")) {
            if (token.equalsIgnoreCase(requiredToken)) return true;
        }
        return false;
    }

    private static String cleanHtmlText(String raw) {
        if (raw == null) return null;
        String stripped = raw.replaceAll("<[^>]+>", " ");
        String decoded = decodeHtmlEntities(stripped)
                .replaceAll("\\s+", " ")
                .trim();
        return decoded.isEmpty() ? null : decoded;
    }

    static String decodeHtmlEntities(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&middot;", "·")
                .replace("&mdash;", "—")
                .replace("&ldquo;", "“")
                .replace("&rdquo;", "”");
        Matcher hex = ENTITY_NUMERIC_HEX.matcher(s);
        StringBuilder sbHex = new StringBuilder();
        while (hex.find()) {
            try {
                int cp = Integer.parseInt(hex.group(1), 16);
                if (Character.isValidCodePoint(cp)) {
                    hex.appendReplacement(sbHex, Matcher.quoteReplacement(new String(Character.toChars(cp))));
                }
            } catch (Exception ignored) {}
        }
        hex.appendTail(sbHex);

        Matcher dec = ENTITY_NUMERIC_DEC.matcher(sbHex.toString());
        StringBuilder sbDec = new StringBuilder();
        while (dec.find()) {
            try {
                int cp = Integer.parseInt(dec.group(1));
                if (Character.isValidCodePoint(cp)) {
                    dec.appendReplacement(sbDec, Matcher.quoteReplacement(new String(Character.toChars(cp))));
                }
            } catch (Exception ignored) {}
        }
        dec.appendTail(sbDec);
        return sbDec.toString();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }
}
