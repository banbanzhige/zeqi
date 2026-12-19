package com.zeqi.application.gxrc.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonSetter;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 广西人才网（gxrc）前后端共享配置 DTO。
 */
public final class GxrcModels {

    private GxrcModels() {}

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GxrcConfigDto {
        @Builder.Default
        private boolean monitorEnabled = false;
        @Builder.Default
        private int monitorIntervalMinutes = 60;
        @Builder.Default
        private String monitorActiveHours = "08:00-22:00";
        @Builder.Default
        private List<String> keywords = new ArrayList<>();
        /** 广西站内一级城市码（"2" 南宁市 .. "150" 凭祥市，或显式勾选 "1" 全广西）；为空时不扫描。 */
        @Builder.Default
        private List<String> targetCities = new ArrayList<>();
        /** 广西站内区县码（如 "230" 青秀区、"234" 良庆区、"66" 横州市）。 */
        @Builder.Default
        private List<String> targetDistricts = new ArrayList<>();
        /** 排序：0 智能匹配 / 1 薪资 / 2 更新日（默认）/ 3 回复率 / 4 竞争 */
        @Builder.Default
        private int orderType = 2;
        /** 工作性质：0 不限 / -1 毕业生 / 915 全职 / 916 兼职 / 1009 实习 */
        @Builder.Default
        private int workProperty = 0;
        /** 薪资档字符串（完整保留组合串如 "807,808"，绝不拆散） */
        @Builder.Default
        private List<String> salaryCodes = new ArrayList<>();
        /** 学历要求编码（0 不限 / 355 大专 / 356 本科等） */
        @Builder.Default
        private int degreeCode = 0;
        /** 工作经验（"" 不限 / "1 TO *" / "3 TO *" 等） */
        @Builder.Default
        private String workAge = "";
        /** 首发日限制（"" 全部 / "1Day" / "3Day" / "7Day" / "14Day" / "30Day"） */
        @Builder.Default
        private String firstDay = "";
        /** 企业性质编码列表 */
        @Builder.Default
        private List<Integer> enterpriseProperties = new ArrayList<>();
        /** 福利待遇编码列表 */
        @Builder.Default
        private List<Integer> welfares = new ArrayList<>();
        /** 企业规模编码列表 */
        @Builder.Default
        private List<Integer> employeeNumbers = new ArrayList<>();
        /** 仅看急聘（0/1，反序列化兼容布尔值） */
        @Builder.Default
        private int emergencyOnly = 0;
        /** 仅看在线 HR（0/1，反序列化兼容布尔值） */
        @Builder.Default
        private int onlyOnlineHr = 0;
        @Builder.Default
        private int maxJobsPerKeyword = 60;
        @Builder.Default
        private int detailBudgetPerRun = 30;
        @Builder.Default
        private int dailyDetailBudget = 150;
        private int dailyDetailUsed;
        private String dailyDetailDate;
        @Builder.Default
        private int pendingQueueLimit = 150;
        @Builder.Default
        private int pendingQueueResumeLimit = 100;
        @Builder.Default
        private boolean enableExpectFeed = false;
        @Builder.Default
        private boolean enableKeywordSearch = true;
        @Builder.Default
        private int monitorMaxScan = 60;
        @Builder.Default
        private int fullMaxScan = 120;

        @JsonSetter("emergencyOnly")
        public void setEmergencyOnlyFromJson(Object raw) {
            this.emergencyOnly = parseFlag01(raw);
        }

        @JsonSetter("onlyOnlineHr")
        public void setOnlyOnlineHrFromJson(Object raw) {
            this.onlyOnlineHr = parseFlag01(raw);
        }

        private static int parseFlag01(Object raw) {
            if (raw == null) return 0;
            if (raw instanceof Boolean b) return b ? 1 : 0;
            if (raw instanceof Number n) return n.intValue() != 0 ? 1 : 0;
            String s = String.valueOf(raw).trim();
            return ("1".equals(s) || "true".equalsIgnoreCase(s)) ? 1 : 0;
        }
    }
}
