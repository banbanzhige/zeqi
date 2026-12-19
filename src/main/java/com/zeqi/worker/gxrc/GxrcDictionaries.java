package com.zeqi.worker.gxrc;

import org.json.JSONObject;

import java.util.*;

/**
 * 广西人才网（s.gxrc.com）广西区内城市/区县及筛选字典（随版本更新的站内地区编码）。
 * <p>
 * 地区红线（调研 3.3 / M2.2）：
 * 1. 区分行政层级与平台层级：广西 15 个站内一级选项含 14 个地级市 + 单列叶节点「凭祥市(150)」（崇左 77 下不含凭祥）；
 * 2. 首期仅覆盖已确认的广西范围：空值、区外城市（如北京/广东/9）或未知编码绝不静默回退南宁或全广西；
 * 3. 全广西("1") 仅在显式选择时启用；混合城市仅保留广西匹配项并记录跳过项；
 * 4. 组合薪资档如 "807,808" 必须完整保留为单个元素，绝不拆散。
 */
public final class GxrcDictionaries {

    public static final String ALL_GUANGXI_CODE = "1";
    public static final String ALL_GUANGXI_NAME = "全广西";
    public static final int DEFAULT_ORDER_TYPE = 2;

    public record DistrictOption(String code, String name, String parentCityCode, String parentCityName) {}

    public record CityOption(String code, String name, boolean leaf, List<DistrictOption> districts) {}

    public record FilterOption(Object code, String label) {}

    public record LocationQuerySlice(
            List<Integer> workPlaceCodes,
            List<String> businessDistinctCodes,
            String parentCityHint
    ) {}

    public record LocationResolution(
            List<Integer> workPlaceCodes,
            List<String> businessDistinctCodes,
            List<String> matchedCityNames,
            List<String> skippedInputs,
            boolean explicitAllGuangxi,
            String parentCityHint
    ) {
        public boolean hasValidTarget() {
            return !workPlaceCodes.isEmpty() || !businessDistinctCodes.isEmpty();
        }

        /**
         * 拆分为严格已证实的独立查询分片（绝不在单次 POST 中混传 workPlace 与 businessDistinct）：
         * - 区县集合 -> businessDistinct 非空且 workPlace 为空；
         * - 其余独立城市集合 -> workPlace 非空且 businessDistinct 为空。
         */
        public List<LocationQuerySlice> toQuerySlices() {
            List<LocationQuerySlice> slices = new ArrayList<>();
            if (!businessDistinctCodes.isEmpty()) {
                Map<String, List<String>> byCity = new LinkedHashMap<>();
                for (String code : businessDistinctCodes) {
                    DistrictOption district = resolveDistrict(code, null);
                    if (district != null) byCity.computeIfAbsent(district.parentCityName(), k -> new ArrayList<>()).add(code);
                }
                byCity.forEach((parent, codes) -> slices.add(new LocationQuerySlice(List.of(), List.copyOf(codes), parent)));
            }
            if (!workPlaceCodes.isEmpty()) {
                String singleCode = workPlaceCodes.size() == 1 ? String.valueOf(workPlaceCodes.get(0)) : null;
                String cityHint = singleCode != null && !ALL_GUANGXI_CODE.equals(singleCode)
                        ? cityNameByCode(singleCode) : null;
                slices.add(new LocationQuerySlice(workPlaceCodes, List.of(), cityHint));
            }
            return slices;
        }
    }

    private static final List<CityOption> BUILTIN_CITIES = buildBuiltinCities();
    private static final Map<String, CityOption> CITY_BY_CODE;
    private static final Map<String, CityOption> CITY_BY_NORMALIZED_NAME;
    private static final Map<String, DistrictOption> DISTRICT_BY_CODE;
    private static final Map<String, List<DistrictOption>> DISTRICTS_BY_NORMALIZED_NAME;
    private static final Set<String> VALID_SALARY_CODES;
    private static final Set<String> VALID_WORK_AGES;
    private static final Set<String> VALID_FIRST_DAYS;

    static {
        Map<String, CityOption> byCode = new LinkedHashMap<>();
        Map<String, CityOption> byName = new LinkedHashMap<>();
        Map<String, DistrictOption> distByCode = new LinkedHashMap<>();
        Map<String, List<DistrictOption>> distByName = new LinkedHashMap<>();

        for (CityOption city : BUILTIN_CITIES) {
            byCode.put(city.code(), city);
            byName.put(normalizeRegionToken(city.name()), city);
            for (DistrictOption dist : city.districts()) {
                distByCode.put(dist.code(), dist);
                distByName.computeIfAbsent(normalizeRegionToken(dist.name()), k -> new ArrayList<>()).add(dist);
            }
        }
        CITY_BY_CODE = Collections.unmodifiableMap(byCode);
        CITY_BY_NORMALIZED_NAME = Collections.unmodifiableMap(byName);
        DISTRICT_BY_CODE = Collections.unmodifiableMap(distByCode);
        DISTRICTS_BY_NORMALIZED_NAME = Collections.unmodifiableMap(distByName);

        VALID_SALARY_CODES = Set.of(
                "", "802,803,804", "805,806", "807,808", "809", "810",
                "811", "812", "813", "1039", "1040"
        );
        VALID_WORK_AGES = Set.of("", "1 TO *", "3 TO *", "5 TO *", "8 TO *", "12 TO *");
        VALID_FIRST_DAYS = Set.of("", "1Day", "3Day", "7Day", "14Day", "30Day");
    }

    private GxrcDictionaries() {}

    public static Map<String, Object> allGuangxiOptionMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", ALL_GUANGXI_CODE);
        m.put("name", ALL_GUANGXI_NAME);
        return m;
    }

    public static List<CityOption> listCities() {
        return BUILTIN_CITIES;
    }

    /**
     * 供 GET /api/gxrc/config 返回给前端消费的稳定 JSON 列表结构。
     */
    public static List<Map<String, Object>> toCityOptionsPayload() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (CityOption city : listCities()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", city.code());
            item.put("name", city.name());
            List<Map<String, String>> distList = new ArrayList<>();
            for (DistrictOption d : city.districts()) {
                Map<String, String> dm = new LinkedHashMap<>();
                dm.put("code", d.code());
                dm.put("name", d.name());
                distList.add(dm);
            }
            item.put("districts", distList);
            list.add(item);
        }
        return list;
    }

    /**
     * 供 GET /api/gxrc/config 返回的筛选字典（严格对齐调研 3.3 实测码值）。
     */
    public static Map<String, List<Map<String, Object>>> toFilterOptionsPayload() {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        out.put("orderTypes", toOptionList(List.of(
                new FilterOption(0, "智能匹配"),
                new FilterOption(1, "薪资"),
                new FilterOption(2, "更新日"),
                new FilterOption(3, "回复率"),
                new FilterOption(4, "竞争")
        )));
        out.put("workProperties", toOptionList(List.of(
                new FilterOption(0, "不限"),
                new FilterOption(-1, "毕业生"),
                new FilterOption(915, "全职"),
                new FilterOption(916, "兼职"),
                new FilterOption(1009, "实习")
        )));
        out.put("paypackages", toOptionList(List.of(
                new FilterOption("", "不限"),
                new FilterOption("802,803,804", "2K以内"),
                new FilterOption("805,806", "2-4K"),
                new FilterOption("807,808", "4-6K"),
                new FilterOption("809", "6-8K"),
                new FilterOption("810", "8-10K"),
                new FilterOption("811", "10-15K"),
                new FilterOption("812", "15-20K"),
                new FilterOption("813", "20-30K"),
                new FilterOption("1039", "30-50K"),
                new FilterOption("1040", "50K以上")
        )));
        out.put("degrees", toOptionList(List.of(
                new FilterOption(0, "不限"),
                new FilterOption(351, "初中以下"),
                new FilterOption(352, "初中"),
                new FilterOption(353, "高中"),
                new FilterOption(354, "中专"),
                new FilterOption(355, "大专"),
                new FilterOption(356, "本科"),
                new FilterOption(357, "研究生"),
                new FilterOption(358, "硕士"),
                new FilterOption(359, "博士"),
                new FilterOption(360, "博士后")
        )));
        out.put("workAges", toOptionList(List.of(
                new FilterOption("", "不限"),
                new FilterOption("1 TO *", "1年以上"),
                new FilterOption("3 TO *", "3年以上"),
                new FilterOption("5 TO *", "5年以上"),
                new FilterOption("8 TO *", "8年以上"),
                new FilterOption("12 TO *", "12年以上")
        )));
        out.put("firstDateOptions", toOptionList(List.of(
                new FilterOption("", "全部"),
                new FilterOption("1Day", "近1天"),
                new FilterOption("3Day", "近3天"),
                new FilterOption("7Day", "近7天"),
                new FilterOption("14Day", "近14天"),
                new FilterOption("30Day", "近30天")
        )));
        out.put("enterpriseProperties", toOptionList(List.of(
                new FilterOption(871, "国有单位"),
                new FilterOption(872, "个体经营"),
                new FilterOption(873, "民营企业"),
                new FilterOption(874, "股份制公司"),
                new FilterOption(875, "三资企业"),
                new FilterOption(876, "集体企业"),
                new FilterOption(879, "有限责任公司"),
                new FilterOption(880, "中外合资企业"),
                new FilterOption(881, "民办非企业性质"),
                new FilterOption(882, "事业单位"),
                new FilterOption(883, "有限公司"),
                new FilterOption(1563, "社会团体法人"),
                new FilterOption(1564, "党政机关"),
                new FilterOption(1565, "行政机关"),
                new FilterOption(1566, "行政机构")
        )));
        out.put("employeeNumbers", toOptionList(List.of(
                new FilterOption(503, "1-50人"),
                new FilterOption(504, "51-100人"),
                new FilterOption(505, "101-300人"),
                new FilterOption(506, "301-500人"),
                new FilterOption(507, "501-1000人"),
                new FilterOption(508, "1001人以上")
        )));
        out.put("welfares", toOptionList(List.of(
                new FilterOption(1063, "周末双休"),
                new FilterOption(1064, "五险"),
                new FilterOption(1065, "住房公积金"),
                new FilterOption(1066, "带薪年假"),
                new FilterOption(1067, "年终奖金"),
                new FilterOption(1068, "绩效奖金"),
                new FilterOption(1069, "季度奖金"),
                new FilterOption(1070, "节日福利"),
                new FilterOption(1071, "生日福利"),
                new FilterOption(1072, "通讯补贴"),
                new FilterOption(1073, "餐饮补贴"),
                new FilterOption(1074, "交通补贴"),
                new FilterOption(1075, "住房补贴"),
                new FilterOption(1076, "差旅费补贴"),
                new FilterOption(1077, "员工旅游"),
                new FilterOption(1078, "员工培训"),
                new FilterOption(1079, "包吃"),
                new FilterOption(1080, "包住"),
                new FilterOption(1096, "补充养老保险"),
                new FilterOption(1097, "补充医疗保险"),
                new FilterOption(1098, "企业年金"),
                new FilterOption(1099, "定期体检")
        )));
        return out;
    }

    /**
     * 按广西城市守卫解析搜索地区：
     * - 指定区县 -> businessDistinct:["230","234"] 且 workPlace:[]（同时记录父级城市名）；
     * - 指定城市 -> workPlace:[2] 且 businessDistinct:[]；
     * - 显式勾选全广西("1"/"全广西") -> workPlace:[1] 且 businessDistinct:[]；
     * - 空值、未知或区外城市 -> skippedInputs 记录跳过项，绝不静默回退到南宁或全广西。
     */
    public static LocationResolution resolveSearchLocations(List<String> targetCities, List<String> targetDistricts) {
        return resolveLocations(targetCities, targetDistricts, false);
    }

    /** 工作台选择器允许同时选整座城市及另一座城市的区县；方向偏好只允许本城下属区县。 */
    public static LocationResolution resolvePickerLocations(List<String> targetCities, List<String> targetDistricts) {
        return resolveLocations(targetCities, targetDistricts, true);
    }

    private static LocationResolution resolveLocations(List<String> targetCities, List<String> targetDistricts,
                                                       boolean independentDistricts) {
        LinkedHashSet<Integer> workPlaces = new LinkedHashSet<>();
        LinkedHashSet<String> businessDistincts = new LinkedHashSet<>();
        LinkedHashSet<String> refinedParentCityCodes = new LinkedHashSet<>();
        LinkedHashSet<String> matchedCityNames = new LinkedHashSet<>();
        LinkedHashSet<String> skipped = new LinkedHashSet<>();
        boolean explicitAllGx = false;
        String parentCityHint = null;

        List<String> expandedCities = expandRegionInputs(targetCities);
        List<String> expandedDistricts = expandRegionInputs(targetDistricts);

        Set<String> cityScope = new HashSet<>();
        for (String token : expandedCities) {
            CityOption city = resolveCity(token);
            if (city != null) cityScope.add(city.code());
        }
        if (!expandedDistricts.isEmpty()) {
            for (String raw : expandedDistricts) {
                if (raw == null || raw.isBlank()) continue;
                DistrictOption dist = resolveDistrict(raw, expandedCities);
                if (dist != null && (cityScope.isEmpty() || independentDistricts || cityScope.contains(dist.parentCityCode()))) {
                    businessDistincts.add(dist.code());
                    refinedParentCityCodes.add(dist.parentCityCode());
                    matchedCityNames.add(dist.parentCityName());
                    if (parentCityHint == null) {
                        parentCityHint = dist.parentCityName();
                    }
                } else {
                    skipped.add(raw.trim());
                }
            }
        }

        // 无法识别用户明确指定的区县时，不得扩大到整座城市。
        if (!skipped.isEmpty()) {
            return new LocationResolution(List.of(), List.of(), List.of(), List.copyOf(skipped), false, null);
        }
        if (!expandedCities.isEmpty()) {
            for (String raw : expandedCities) {
                if (raw == null || raw.isBlank()) continue;
                String trimmed = raw.trim();
                if (ALL_GUANGXI_CODE.equals(trimmed) || "全广西".equals(trimmed)
                        || "广西".equals(trimmed) || "广西壮族自治区".equals(trimmed)) {
                    explicitAllGx = true;
                    matchedCityNames.add(ALL_GUANGXI_NAME);
                    continue;
                }
                CityOption city = resolveCity(trimmed);
                if (city != null) {
                    // 仅当该市未被区县集合细化时才保留在 workPlaces 中；其他独立城市（如桂林 3 + 南宁青秀 230）完整保留
                    if (!refinedParentCityCodes.contains(city.code())) {
                        workPlaces.add(Integer.parseInt(city.code()));
                    }
                    matchedCityNames.add(city.name());
                    if (parentCityHint == null) {
                        parentCityHint = city.name();
                    }
                    continue;
                }
                // 兼容在 targetCities 字段中传入的已确认区县名/区县码（如 "青秀区" / "横州市" / "230" / "南宁市·青秀区"）
                DistrictOption dist = resolveDistrict(trimmed, expandedCities);
                if (dist != null) {
                    businessDistincts.add(dist.code());
                    refinedParentCityCodes.add(dist.parentCityCode());
                    workPlaces.remove(Integer.parseInt(dist.parentCityCode()));
                    matchedCityNames.add(dist.parentCityName());
                    if (parentCityHint == null) {
                        parentCityHint = dist.parentCityName();
                    }
                } else {
                    skipped.add(trimmed);
                }
            }
        }

        // 移除已被细化到区县的父级城市码，保留其他未细化的独立城市；全广西仅在显式勾选且无更细城市/区县时生效
        for (String refinedCode : refinedParentCityCodes) {
            try {
                workPlaces.remove(Integer.parseInt(refinedCode));
            } catch (NumberFormatException ignored) {
            }
        }
        if (explicitAllGx && workPlaces.isEmpty() && businessDistincts.isEmpty()) {
            workPlaces.add(1);
        }

        return new LocationResolution(
                List.copyOf(workPlaces),
                List.copyOf(businessDistincts),
                List.copyOf(matchedCityNames),
                List.copyOf(skipped),
                explicitAllGx,
                parentCityHint
        );
    }

    public static CityOption resolveCity(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String t = raw.trim();
        CityOption byCode = CITY_BY_CODE.get(t);
        if (byCode != null) return byCode;
        String norm = normalizeRegionToken(t);
        if (norm.isEmpty()) return null;
        return CITY_BY_NORMALIZED_NAME.get(norm);
    }

    public static DistrictOption resolveDistrict(String raw, List<String> cityContext) {
        if (raw == null || raw.isBlank()) return null;
        String t = raw.trim();
        DistrictOption byCode = DISTRICT_BY_CODE.get(t);
        if (byCode != null) return byCode;
        // 兼容 "南宁市·青秀区" / "南宁-青秀区" 复合地区串：拆出父城上下文 + 区县名
        String[] composite = t.split("[·•・/\\-]+");
        if (composite.length >= 2) {
            String cityPart = composite[0].trim();
            String distPart = composite[composite.length - 1].trim();
            CityOption parent = resolveCity(cityPart);
            if (parent != null && !distPart.isEmpty()) {
                DistrictOption nested = resolveDistrict(distPart, List.of(parent.code()));
                if (nested != null && parent.code().equals(nested.parentCityCode())) {
                    return nested;
                }
            }
        }
        String norm = normalizeRegionToken(t);
        if (norm.isEmpty()) return null;
        List<DistrictOption> candidates = new ArrayList<>();
        List<DistrictOption> builtin = DISTRICTS_BY_NORMALIZED_NAME.get(norm);
        if (builtin != null) candidates.addAll(builtin);
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        if (candidates.size() > 1 && cityContext != null) {
            Set<String> allowedCityCodes = new HashSet<>();
            for (String ctx : cityContext) {
                CityOption c = resolveCity(ctx);
                if (c != null) allowedCityCodes.add(c.code());
            }
            List<DistrictOption> narrowed = candidates.stream()
                    .filter(d -> allowedCityCodes.contains(d.parentCityCode()))
                    .toList();
            if (narrowed.size() == 1) return narrowed.get(0);
        }
        return null;
    }

    public static boolean isGuangxiLocation(String text) {
        if (text == null || text.isBlank()) return false;
        String t = text.trim();
        if (t.contains("广西")) return true;
        for (CityOption city : BUILTIN_CITIES) {
            String base = normalizeRegionToken(city.name());
            if (!base.isEmpty() && t.contains(base)) return true;
            for (DistrictOption d : city.districts()) {
                String dn = normalizeRegionToken(d.name());
                if (dn.length() >= 2 && t.contains(dn)) return true;
            }
        }
        return false;
    }

    public static String cityNameByCode(String code) {
        if (code == null || code.isBlank()) return null;
        String t = code.trim();
        if (ALL_GUANGXI_CODE.equals(t)) return ALL_GUANGXI_NAME;
        CityOption city = CITY_BY_CODE.get(t);
        return city != null ? city.name() : null;
    }

    public static String districtNameByCode(String code) {
        DistrictOption d = resolveDistrict(code, null);
        return d != null ? d.name() : null;
    }

    public record NormalizedLocation(
            String displayLocation,
            String cityCode,
            String cityName,
            String districtCode,
            String districtName
    ) {
        public boolean hasDistrict() {
            return districtCode != null && !districtCode.isBlank();
        }

        public boolean hasCity() {
            return cityCode != null && !cityCode.isBlank();
        }
    }

    /**
     * 规范化广西人才网各种来源的地区字符串（搜索列表 workPlace、推荐流、详情 p.detail）：
     * - 剥离「广西壮族自治区/」「广西/」前缀与重复拼接段；
     * - 裸区县（如「青秀区」「江南区」「武鸣区」）自动反查父级城市并统一输出「南宁市·青秀区」；
     * - 同步解析出标准 cityCode / districtCode（绝不伪造商圈字段）。
     */
    public static NormalizedLocation normalizeLocation(String rawLocation, String parentCityHint) {
        List<String> hintCities = new ArrayList<>();
        CityOption hintCity = null;
        DistrictOption hintDistrict = null;
        if (parentCityHint != null && !parentCityHint.isBlank() && !ALL_GUANGXI_NAME.equals(parentCityHint.trim())) {
            for (String tok : splitLocationTokens(parentCityHint)) {
                if (isProvinceOrAllGxToken(tok)) continue;
                CityOption c = resolveCity(tok);
                if (c != null) {
                    if (hintCity == null) hintCity = c;
                    hintCities.add(c.code());
                    continue;
                }
                DistrictOption d = resolveDistrict(tok, hintCities.isEmpty() ? null : hintCities);
                if (d != null) {
                    if (hintDistrict == null) hintDistrict = d;
                    if (hintCity == null) hintCity = CITY_BY_CODE.get(d.parentCityCode());
                    hintCities.add(d.parentCityCode());
                }
            }
        }

        CityOption matchedCity = null;
        DistrictOption matchedDistrict = null;
        List<String> residualTokens = new ArrayList<>();
        if (rawLocation != null && !rawLocation.isBlank()) {
            List<String> rawTokens = splitLocationTokens(rawLocation);
            // 先找城市上下文，再匹配区县，确保跨市同名区县（若有）能精确消歧
            List<String> localCityCtx = new ArrayList<>();
            for (String tok : rawTokens) {
                if (isProvinceOrAllGxToken(tok)) continue;
                CityOption c = resolveCity(tok);
                if (c != null) {
                    if (matchedCity == null) matchedCity = c;
                    localCityCtx.add(c.code());
                }
            }
            List<String> combinedCtx = !localCityCtx.isEmpty() ? localCityCtx : hintCities;
            for (String tok : rawTokens) {
                if (isProvinceOrAllGxToken(tok)) continue;
                CityOption c = resolveCity(tok);
                if (c != null) continue;
                DistrictOption d = resolveDistrict(tok, combinedCtx.isEmpty() ? null : combinedCtx);
                if (d != null) {
                    if (matchedDistrict == null) matchedDistrict = d;
                    if (matchedCity == null) matchedCity = CITY_BY_CODE.get(d.parentCityCode());
                    continue;
                }
                if (!residualTokens.contains(tok)) {
                    residualTokens.add(tok);
                }
            }
        }

        if (matchedDistrict != null) {
            String display = matchedDistrict.parentCityName() + "·" + matchedDistrict.name();
            return new NormalizedLocation(
                    display,
                    matchedDistrict.parentCityCode(),
                    matchedDistrict.parentCityName(),
                    matchedDistrict.code(),
                    matchedDistrict.name()
            );
        }
        if (matchedCity != null) {
            if (!residualTokens.isEmpty()) {
                String sub = residualTokens.getFirst();
                if (looksLikeSubAreaToken(sub)) {
                    return new NormalizedLocation(
                            matchedCity.name() + "·" + sub,
                            matchedCity.code(),
                            matchedCity.name(),
                            null,
                            sub
                    );
                }
            }
            return new NormalizedLocation(matchedCity.name(), matchedCity.code(), matchedCity.name(), null, null);
        }
        if (!residualTokens.isEmpty()) {
            String sub = residualTokens.getFirst();
            if (hintCity != null && looksLikeSubAreaToken(sub) && !sub.contains(normalizeRegionToken(hintCity.name()))) {
                return new NormalizedLocation(
                        hintCity.name() + "·" + sub,
                        hintCity.code(),
                        hintCity.name(),
                        null,
                        sub
                );
            }
            String joined = String.join("·", residualTokens);
            return new NormalizedLocation(joined, null, null, null, null);
        }
        if (hintDistrict != null) {
            return new NormalizedLocation(
                    hintDistrict.parentCityName() + "·" + hintDistrict.name(),
                    hintDistrict.parentCityCode(),
                    hintDistrict.parentCityName(),
                    hintDistrict.code(),
                    hintDistrict.name()
            );
        }
        if (hintCity != null) {
            return new NormalizedLocation(hintCity.name(), hintCity.code(), hintCity.name(), null, null);
        }
        String fallback = rawLocation != null ? rawLocation.trim() : "";
        return new NormalizedLocation(fallback.isEmpty() ? null : fallback, null, null, null, null);
    }

    public static boolean isDirtyLocationFormat(String raw) {
        if (raw == null || raw.isBlank()) return true;
        String trimmed = raw.trim();
        if (trimmed.contains("/") || trimmed.contains("广西壮族自治区")) return true;
        NormalizedLocation norm = normalizeLocation(trimmed, null);
        return norm.displayLocation() != null && !norm.displayLocation().equals(trimmed);
    }

    private static List<String> splitLocationTokens(String text) {
        List<String> out = new ArrayList<>();
        for (String part : text.trim().split("[·•・/|\\s,，-]+")) {
            String t = part.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static boolean isProvinceOrAllGxToken(String tok) {
        return "广西".equals(tok) || "广西壮族自治区".equals(tok) || "广西省".equals(tok)
                || ALL_GUANGXI_NAME.equals(tok);
    }

    private static boolean looksLikeSubAreaToken(String tok) {
        return tok.endsWith("区") || tok.endsWith("县") || tok.endsWith("镇")
                || tok.endsWith("高新区") || tok.endsWith("经开区") || tok.endsWith("开发区")
                || tok.endsWith("新区") || tok.endsWith("园区");
    }

    public static String normalizeFirstPublishDate(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim();
        if (VALID_FIRST_DAYS.contains(t)) return t;
        // 兼容纯数字（调研 3.3：URL 传 3，请求体传 3Day，严禁拼出 3DayDay）
        String digits = t.replaceFirst("(?i)day$", "").trim();
        String candidate = digits + "Day";
        return VALID_FIRST_DAYS.contains(candidate) ? candidate : "";
    }

    public static String normalizeWorkAge(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim();
        return VALID_WORK_AGES.contains(t) ? t : "";
    }

    public static List<String> sanitizeSalaryCodes(List<String> rawCodes) {
        if (rawCodes == null || rawCodes.isEmpty()) return List.of();
        // 调研 3.3 & E05：当前已证实单薪资档（含组合串如 "807,808"），绝不拆散组合串
        LinkedHashSet<String> valid = new LinkedHashSet<>();
        for (String code : rawCodes) {
            if (code == null) continue;
            String trimmed = code.trim();
            if (!trimmed.isEmpty() && VALID_SALARY_CODES.contains(trimmed)) {
                valid.add(trimmed);
                break;
            }
        }
        return new ArrayList<>(valid);
    }

    /**
     * 将期望月薪区间（单位 K）映射为单个已确认的广西人才网薪资档（保持组合串完整，供 PreferenceProfileService 使用）。
     */
    public static String mapExpectedSalaryToPaypackage(Integer minK, Integer maxK) {
        if (minK == null && maxK == null) return "";
        double mid;
        if (minK != null && maxK != null && minK > 0 && maxK > 0) {
            mid = (minK + maxK) / 2.0;
        } else if (minK != null && minK > 0) {
            mid = minK;
        } else if (maxK != null && maxK > 0) {
            mid = maxK;
        } else {
            return "";
        }
        if (mid < 2.0) return "802,803,804";
        if (mid < 4.0) return "805,806";
        if (mid < 6.0) return "807,808";
        if (mid < 8.0) return "809";
        if (mid < 10.0) return "810";
        if (mid < 15.0) return "811";
        if (mid < 20.0) return "812";
        if (mid < 30.0) return "813";
        if (mid < 50.0) return "1039";
        return "1040";
    }

    /**
     * 将广西人才网学历字典码（351–360）转为可读学历文案，未命中返回 null。
     */
    public static String degreeLabelByCode(Object rawCode) {
        if (rawCode == null || rawCode == JSONObject.NULL) return null;
        String t = String.valueOf(rawCode).trim();
        if (t.isEmpty()) return null;
        return switch (t) {
            case "351" -> "初中以下";
            case "352" -> "初中";
            case "353" -> "高中";
            case "354" -> "中专";
            case "355" -> "大专";
            case "356" -> "本科";
            case "357" -> "研究生";
            case "358" -> "硕士";
            case "359" -> "博士";
            case "360" -> "博士后";
            default -> null;
        };
    }

    /**
     * 将广西人才网薪资字典码（如 "809" / "807,808"）转为可读月薪文案（如 "6-8K" / "4-6K"），未命中返回 null。
     */
    public static String paypackageLabelByCode(String rawCode) {
        if (rawCode == null || rawCode.isBlank()) return null;
        return switch (rawCode.trim()) {
            case "802,803,804", "802", "803", "804" -> "2K以内";
            case "805,806", "805", "806" -> "2-4K";
            case "807,808", "807", "808" -> "4-6K";
            case "809" -> "6-8K";
            case "810" -> "8-10K";
            case "811" -> "10-15K";
            case "812" -> "15-20K";
            case "813" -> "20-30K";
            case "1039" -> "30-50K";
            case "1040" -> "50K以上";
            default -> null;
        };
    }

    public static String normalizeRegionToken(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if ("荔浦市".equals(s)) return "荔浦";
        if ("平桂区".equals(s)) return "平桂管理";
        if (s.startsWith("广西壮族自治区")) s = s.substring("广西壮族自治区".length()).trim();
        else if (s.startsWith("广西")) s = s.substring(2).trim();
        s = s.replaceFirst("^[·•・/|\\s,，-]+", "").trim();
        if (s.length() > 2 && (s.endsWith("市") || s.endsWith("区") || s.endsWith("县"))) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static List<String> expandRegionInputs(List<String> rawInputs) {
        if (rawInputs == null || rawInputs.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String raw : rawInputs) {
            if (raw == null || raw.isBlank()) continue;
            for (String part : raw.split("[,，、;；]+")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty() && !out.contains(trimmed)) {
                    out.add(trimmed);
                }
            }
        }
        return out;
    }

    private static List<Map<String, Object>> toOptionList(List<FilterOption> items) {
        List<Map<String, Object>> list = new ArrayList<>(items.size());
        for (FilterOption item : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", item.code());
            m.put("label", item.label());
            list.add(m);
        }
        return list;
    }

    private static List<CityOption> buildBuiltinCities() {
        List<DistrictOption> nanningDistricts = List.of(
                new DistrictOption("230", "青秀区", "2", "南宁市"),
                new DistrictOption("233", "兴宁区", "2", "南宁市"),
                new DistrictOption("232", "江南区", "2", "南宁市"),
                new DistrictOption("231", "西乡塘区", "2", "南宁市"),
                new DistrictOption("234", "良庆区", "2", "南宁市"),
                new DistrictOption("59", "邕宁区", "2", "南宁市"),
                new DistrictOption("61", "武鸣区", "2", "南宁市"),
                new DistrictOption("66", "横州市", "2", "南宁市"),
                new DistrictOption("62", "隆安县", "2", "南宁市"),
                new DistrictOption("63", "马山县", "2", "南宁市"),
                new DistrictOption("64", "上林县", "2", "南宁市"),
                new DistrictOption("65", "宾阳县", "2", "南宁市")
        );
        return List.of(
                new CityOption("2", "南宁市", false, nanningDistricts),
                new CityOption("3", "桂林市", false, List.of(
                        new DistrictOption("235", "叠彩区", "3", "桂林市"),
                        new DistrictOption("236", "七星区", "3", "桂林市"),
                        new DistrictOption("237", "象山区", "3", "桂林市"),
                        new DistrictOption("238", "秀峰区", "3", "桂林市"),
                        new DistrictOption("239", "雁山区", "3", "桂林市"),
                        new DistrictOption("83", "阳朔县", "3", "桂林市"),
                        new DistrictOption("84", "临桂区", "3", "桂林市"),
                        new DistrictOption("85", "灵川县", "3", "桂林市"),
                        new DistrictOption("86", "全州县", "3", "桂林市"),
                        new DistrictOption("87", "兴安县", "3", "桂林市"),
                        new DistrictOption("88", "永福县", "3", "桂林市"),
                        new DistrictOption("89", "灌阳县", "3", "桂林市"),
                        new DistrictOption("90", "龙胜各族自治县", "3", "桂林市"),
                        new DistrictOption("91", "资源县", "3", "桂林市"),
                        new DistrictOption("92", "平乐县", "3", "桂林市"),
                        new DistrictOption("93", "荔浦县", "3", "桂林市"),
                        new DistrictOption("94", "恭城瑶族自治县", "3", "桂林市")
                )),
                new CityOption("4", "柳州市", false, List.of(
                        new DistrictOption("240", "城中区", "4", "柳州市"),
                        new DistrictOption("242", "柳北区", "4", "柳州市"),
                        new DistrictOption("243", "柳东区", "4", "柳州市"),
                        new DistrictOption("244", "柳南区", "4", "柳州市"),
                        new DistrictOption("245", "鱼峰区", "4", "柳州市"),
                        new DistrictOption("241", "柳州新区", "4", "柳州市"),
                        new DistrictOption("67", "柳江区", "4", "柳州市"),
                        new DistrictOption("68", "柳城县", "4", "柳州市"),
                        new DistrictOption("79", "鹿寨县", "4", "柳州市"),
                        new DistrictOption("80", "融安县", "4", "柳州市"),
                        new DistrictOption("81", "融水苗族自治县", "4", "柳州市"),
                        new DistrictOption("82", "三江侗族自治县", "4", "柳州市")
                )),
                new CityOption("10", "河池市", false, List.of(
                        new DistrictOption("136", "金城江区", "10", "河池市"),
                        new DistrictOption("126", "宜州区", "10", "河池市"),
                        new DistrictOption("127", "南丹县", "10", "河池市"),
                        new DistrictOption("128", "天峨县", "10", "河池市"),
                        new DistrictOption("129", "凤山县", "10", "河池市"),
                        new DistrictOption("130", "东兰县", "10", "河池市"),
                        new DistrictOption("131", "巴马瑶族自治县", "10", "河池市"),
                        new DistrictOption("132", "都安瑶族自治县", "10", "河池市"),
                        new DistrictOption("133", "大化瑶族自治县", "10", "河池市"),
                        new DistrictOption("134", "环江毛南族自治县", "10", "河池市"),
                        new DistrictOption("135", "罗城仫佬族自治县", "10", "河池市")
                )),
                new CityOption("12", "贵港市", false, List.of(
                        new DistrictOption("106", "覃塘区", "12", "贵港市"),
                        new DistrictOption("256", "港南区", "12", "贵港市"),
                        new DistrictOption("257", "港北区", "12", "贵港市"),
                        new DistrictOption("104", "桂平市", "12", "贵港市"),
                        new DistrictOption("105", "平南县", "12", "贵港市")
                )),
                new CityOption("13", "百色市", false, List.of(
                        new DistrictOption("112", "田东县", "13", "百色市"),
                        new DistrictOption("113", "田阳区", "13", "百色市"),
                        new DistrictOption("260", "右江区", "13", "百色市"),
                        new DistrictOption("114", "平果市", "13", "百色市"),
                        new DistrictOption("115", "德保县", "13", "百色市"),
                        new DistrictOption("116", "靖西市", "13", "百色市"),
                        new DistrictOption("117", "那坡县", "13", "百色市"),
                        new DistrictOption("118", "凌云县", "13", "百色市"),
                        new DistrictOption("119", "乐业县", "13", "百色市"),
                        new DistrictOption("120", "田林县", "13", "百色市"),
                        new DistrictOption("121", "隆林各族自治县", "13", "百色市"),
                        new DistrictOption("122", "西林县", "13", "百色市")
                )),
                new CityOption("69", "梧州市", false, List.of(
                        new DistrictOption("248", "万秀区", "69", "梧州市"),
                        new DistrictOption("250", "长洲区", "69", "梧州市"),
                        new DistrictOption("291", "龙圩区", "69", "梧州市"),
                        new DistrictOption("95", "岑溪市", "69", "梧州市"),
                        new DistrictOption("96", "苍梧县", "69", "梧州市"),
                        new DistrictOption("97", "藤县", "69", "梧州市"),
                        new DistrictOption("98", "蒙山县", "69", "梧州市")
                )),
                new CityOption("70", "北海市", false, List.of(
                        new DistrictOption("246", "银海区", "70", "北海市"),
                        new DistrictOption("247", "海城区", "70", "北海市"),
                        new DistrictOption("251", "铁山港区", "70", "北海市"),
                        new DistrictOption("99", "合浦县", "70", "北海市")
                )),
                new CityOption("71", "防城港市", false, List.of(
                        new DistrictOption("225", "防城区", "71", "防城港市"),
                        new DistrictOption("226", "港口区", "71", "防城港市"),
                        new DistrictOption("100", "东兴市", "71", "防城港市"),
                        new DistrictOption("101", "上思县", "71", "防城港市")
                )),
                new CityOption("72", "钦州市", false, List.of(
                        new DistrictOption("252", "钦南区", "72", "钦州市"),
                        new DistrictOption("253", "钦北区", "72", "钦州市"),
                        new DistrictOption("254", "钦州港区", "72", "钦州市"),
                        new DistrictOption("102", "灵山县", "72", "钦州市"),
                        new DistrictOption("103", "浦北县", "72", "钦州市")
                )),
                new CityOption("74", "贺州市", false, List.of(
                        new DistrictOption("263", "平桂管理区", "74", "贺州市"),
                        new DistrictOption("264", "八步区", "74", "贺州市"),
                        new DistrictOption("123", "昭平县", "74", "贺州市"),
                        new DistrictOption("124", "钟山县", "74", "贺州市"),
                        new DistrictOption("125", "富川瑶族自治县", "74", "贺州市")
                )),
                new CityOption("75", "来宾市", false, List.of(
                        new DistrictOption("140", "兴宾区", "75", "来宾市"),
                        new DistrictOption("142", "合山市", "75", "来宾市"),
                        new DistrictOption("141", "金秀瑶族自治县", "75", "来宾市"),
                        new DistrictOption("137", "忻城县", "75", "来宾市"),
                        new DistrictOption("138", "武宣县", "75", "来宾市"),
                        new DistrictOption("139", "象州县", "75", "来宾市")
                )),
                new CityOption("77", "崇左市", false, List.of(
                        new DistrictOption("149", "江州区", "77", "崇左市"),
                        new DistrictOption("144", "宁明县", "77", "崇左市"),
                        new DistrictOption("145", "扶绥县", "77", "崇左市"),
                        new DistrictOption("146", "龙州县", "77", "崇左市"),
                        new DistrictOption("147", "大新县", "77", "崇左市"),
                        new DistrictOption("148", "天等县", "77", "崇左市")
                )),
                new CityOption("78", "玉林市", false, List.of(
                        new DistrictOption("258", "玉州区", "78", "玉林市"),
                        new DistrictOption("259", "福绵区", "78", "玉林市"),
                        new DistrictOption("107", "北流市", "78", "玉林市"),
                        new DistrictOption("108", "陆川县", "78", "玉林市"),
                        new DistrictOption("109", "容县", "78", "玉林市"),
                        new DistrictOption("110", "博白县", "78", "玉林市"),
                        new DistrictOption("111", "兴业县", "78", "玉林市")
                )),
                new CityOption("150", "凭祥市", true, List.of())
        );
    }
}
