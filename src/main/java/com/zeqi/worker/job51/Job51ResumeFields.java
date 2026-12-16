package com.zeqi.worker.job51;

import com.fasterxml.jackson.databind.JsonNode;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.DetectedExpectation;
import com.zeqi.worker.utils.PlatformWebReadUtils;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 简历中心和自选方向共用同一套职位、地区与薪资字段。 */
final class Job51ResumeFields {
    private Job51ResumeFields() {}

    private static final Pattern SALARY_UNITS = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*([千万kK])\\s*[-~至—]\\s*(\\d+(?:\\.\\d+)?)\\s*([千万kK])");

    // 平台标签和采集地区按首选城市匹配，简历和展示标签保留全部城市。
    static String primaryCity(String areas) {
        if (areas == null || areas.isBlank()) return null;
        String city = areas.split("[,，、/;；]", 2)[0].trim();
        return city.isEmpty() || city.matches("\\d+") ? null : city;
    }

    static int[] salaryRange(String text) {
        if (text == null) return null;
        Matcher match = SALARY_UNITS.matcher(text);
        if (!match.find()) return PlatformWebReadUtils.parseSalaryKRange(text);
        long lo = Math.round(Double.parseDouble(match.group(1)) * ("万".equals(match.group(2)) ? 10 : 1));
        long hi = Math.round(Double.parseDouble(match.group(3)) * ("万".equals(match.group(4)) ? 10 : 1));
        return lo > 0 && lo <= 300 && hi >= lo && hi <= 500 ? new int[]{(int) lo, (int) hi} : null;
    }

    static JsonNode unwrapJob51Body(JsonNode root) {
        if (root == null || !root.isObject()) return root;
        JsonNode rb = PlatformWebReadUtils.getFieldIgnoreCase(root, "resultbody");
        if (rb != null && (rb.isObject() || rb.isArray())) return rb;
        JsonNode data = PlatformWebReadUtils.getFieldIgnoreCase(root, "data");
        if (data != null && (data.isObject() || data.isArray())) return data;
        JsonNode result = PlatformWebReadUtils.getFieldIgnoreCase(root, "result");
        if (result != null && (result.isObject() || result.isArray())) return result;
        return root;
    }

    static DetectedExpectation parseIntention(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        String positionName = PlatformWebReadUtils.firstText(node,
                "expectFunctionName", "expectFunctionString", "positionName", "position_name", "jobTitle", "job_title", "expectPosition", "expect_position",
                "funtypeName", "funtype_name", "expectJob", "expect_job",
                "jobName", "job_name", "expectJobName", "expect_job_name", "position", "funtype", "title");
        if (positionName == null || positionName.isBlank()) {
            JsonNode arr = PlatformWebReadUtils.firstArray(node, "funtypeList", "positionList", "expectJobs", "positions");
            List<String> names = PlatformWebReadUtils.extractStringList(arr, "name", "label", "funtypeName", "value");
            if (!names.isEmpty()) positionName = names.getFirst();
        }
        if (positionName == null || positionName.isBlank() || positionName.matches("\\d+|请选择.*|期望职位|添加求职意向")) return null;

        String areas = PlatformWebReadUtils.firstText(node,
                "expectAreaString", "jobAreaName", "job_area_name", "cityName", "city_name", "workCity", "work_city",
                "jobArea", "job_area", "city", "areaName", "area_name", "location", "expectArea", "expect_area");
        String cityName = primaryCity(areas);
        String cityCode = PlatformWebReadUtils.firstText(node,
                "jobAreaCode", "job_area_code", "cityCode", "city_code", "areaCode", "area_code");
        String salaryDesc = PlatformWebReadUtils.firstText(node,
                "salaryString", "salaryDesc", "salary_desc", "expectSalary", "expect_salary",
                "salaryName", "salary_name", "salary", "expectSalaryText", "providesalary");
        Integer minK = PlatformWebReadUtils.parseOptionalPositiveInt(node, "minSalary", "min_salary", "salaryMin", "lowSalary");
        Integer maxK = PlatformWebReadUtils.parseOptionalPositiveInt(node, "maxSalary", "max_salary", "salaryMax", "highSalary");
        if (minK != null && minK >= 1000) minK = Math.round(minK / 1000f);
        if (maxK != null && maxK >= 1000) maxK = Math.round(maxK / 1000f);
        if ((minK == null || maxK == null) && salaryDesc != null) {
            int[] range = salaryRange(salaryDesc);
            if (range != null) {
                if (minK == null) minK = range[0];
                if (maxK == null) maxK = range[1];
            }
        }
        if ((salaryDesc == null || salaryDesc.isBlank()) && minK != null && maxK != null) {
            salaryDesc = minK + "-" + maxK + "K";
        }
        String expectId = PlatformWebReadUtils.firstText(node, "intentionId", "intention_id", "expectId", "expect_id", "id");
        if (expectId == null || expectId.isBlank()) {
            expectId = "job51:" + positionName.trim() + "@" + (cityName != null ? cityName.trim() : "all");
        }
        String label = PlatformWebReadUtils.buildExpectLabel(positionName, areas, salaryDesc);
        return new DetectedExpectation(
                expectId.trim(),
                label,
                positionName.trim(),
                PlatformWebReadUtils.firstText(node, "funtypeCode", "funtype_code", "positionCode", "position_code"),
                cityName,
                cityCode != null && cityCode.matches("\\d+") ? cityCode : null,
                salaryDesc,
                minK,
                maxK
        );
    }
}
