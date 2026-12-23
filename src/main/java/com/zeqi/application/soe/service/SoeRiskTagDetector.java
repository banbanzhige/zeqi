package com.zeqi.application.soe.service;

import com.zeqi.application.scoring.service.PreScreenScoringService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 央国企招聘 0-Key 本地排雷识别器（劳务派遣 / 第三方合同 / 代招 / 外包 / 非编制等）。
 * 支持常见否定前缀豁免（如“非劳务派遣”“非代招”“无外包”），防止误伤。
 */
public final class SoeRiskTagDetector {

    private static final List<String> NEGATION_PREFIXES = List.of(
            "非", "不是", "并非", "绝非", "无", "不属", "非属", "不含", "杜绝", "禁止", "拒绝", "不采取", "不涉及"
    );

    private static final Map<String, List<String>> RISK_RULES = new LinkedHashMap<>();

    static {
        RISK_RULES.put("劳务派遣", List.of("劳务派遣", "人才派遣", "派遣制", "派遣用工", "劳务用工"));
        RISK_RULES.put("第三方签约", List.of("第三方签订", "第三方劳动合同", "与第三方签", "第三方人力资源", "第三方人力", "第三方公司签", "人力外包公司签订", "外服签约", "中智派遣", "FESCO派遣"));
        // 代招标签与跨词防御为本 PR 实现；词表并入上游「第三方代招/委托招聘/代理招聘」口径，融合为单规则避免重复打标签
        RISK_RULES.put("代招", List.of("第三方代招", "委托招聘", "代理招聘", "代招"));
        RISK_RULES.put("外包/驻场", List.of("劳务外包", "业务外包", "项目外包", "驻场外包", "技术外包", "外包岗", "外包人员"));
        RISK_RULES.put("非正式编制", List.of("非正式编制", "非在编", "编外聘用", "编外人员", "合同制临时", "项目制外聘", "劳务协议"));
        RISK_RULES.put("警惕收费字样", List.of("培训费", "押金", "保证金", "内推费", "安置费", "服装费自理"));
    }

    private SoeRiskTagDetector() {}

    public static List<String> detect(String jobName, String jobDescription, String jobLabels) {
        StringBuilder sb = new StringBuilder();
        if (jobName != null) sb.append(jobName).append('\n');
        if (jobLabels != null) sb.append(jobLabels).append('\n');
        if (jobDescription != null) sb.append(jobDescription);
        String text = sb.toString();
        if (text.isBlank()) return List.of();

        List<String> flags = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : RISK_RULES.entrySet()) {
            boolean isProxyRule = "代招".equals(entry.getKey());
            boolean matched = false;
            for (String kw : entry.getValue()) {
                // 代招融合判定：上游统一语义（复合否定/供应商管理豁免）与本 PR 正向出现（时代招聘跨词+否定前缀）须同时成立
                boolean hit = isProxyRule
                        ? PreScreenScoringService.containsPositiveProxyHireTerm(text, kw)
                                && containsPositiveOccurrence(text, kw)
                        : containsPositiveOccurrence(text, kw);
                if (hit) {
                    matched = true;
                    break;
                }
            }
            if (matched) {
                flags.add(entry.getKey());
            }
        }
        return flags;
    }

    private static boolean containsPositiveOccurrence(String text, String keyword) {
        int idx = text.indexOf(keyword);
        while (idx >= 0) {
            if (!isCrossWordDaiZhao(text, keyword, idx) && !hasNegationPrefix(text, idx)) {
                return true;
            }
            idx = text.indexOf(keyword, idx + keyword.length());
        }
        return false;
    }

    /**
     * “新时代招聘”中的“代招”是“时代”+“招聘”的跨词子串，不是代招用工，跳过该次出现。
     */
    private static boolean isCrossWordDaiZhao(String text, String keyword, int idx) {
        return "代招".equals(keyword)
                && idx > 0
                && idx + 2 < text.length()
                && text.charAt(idx - 1) == '时'
                && text.charAt(idx + 2) == '聘';
    }

    private static boolean hasNegationPrefix(String text, int matchIndex) {
        int start = Math.max(0, matchIndex - 5);
        String prefix = text.substring(start, matchIndex).replaceAll("[\\s:：,，(（]", "");
        for (String neg : NEGATION_PREFIXES) {
            if (prefix.endsWith(neg)) {
                return true;
            }
        }
        return false;
    }
}
