package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.DimensionScore;
import com.zeqi.application.scoring.dto.ScoringModels.ScoreAggregationResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 纯无状态评分聚合与互斥分档引擎。
 * <p>
 * 规则要点：
 * 1. UNKNOWN 维度不计入加权分母，对已知维度做权重重归一化，并显式输出证据覆盖率。
 * 2. 等级判定按顺序串行执行，100% 互斥且全区间无空洞（先红线 -> 再扣分后总分分档 + AI 阶段客观覆盖率约束）。
 * 3. 主客观象限标签独立作为决策解释输出，不与 S/A/B/C/D 冲突。
 */
public final class ScoringAggregator {

    private static final double MAX_RISK_PENALTY = 32.0;

    private ScoringAggregator() {}

    /**
     * 将各维度权重归一化到总和 100.0；若非法或全 0 则回退到 BALANCED 预设。
     */
    public static Map<String, Double> normalizeWeights(Map<String, Double> rawWeights) {
        return ScoringModels.normalizeDimensionWeights(rawWeights);
    }

    /**
     * 计算主观轴权重占比（0.0 ~ 1.0）
     */
    public static double computeSubjectiveRatio(Map<String, Double> normalizedWeights) {
        double subSum = 0.0;
        double total = 0.0;
        for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
            double w = normalizedWeights != null ? normalizedWeights.getOrDefault(key, 0.0) : 0.0;
            total += w;
            if (ScoringModels.SUBJECTIVE_KEYS.contains(key)) {
                subSum += w;
            }
        }
        if (total <= 0.0001) return 0.55;
        return round2(subSum / total);
    }

    /**
     * 按已存分项原始分 + 当前归一化权重 + 风险扣分 + 红线状态，计算总分与互斥等级。
     */
    public static ScoreAggregationResult aggregate(
            Map<String, DimensionScore> dimensions,
            Map<String, Double> rawWeights,
            double riskPenalty,
            boolean vetoTriggered,
            List<String> vetoReasons,
            String evalStage
    ) {
        return aggregate(dimensions, rawWeights, riskPenalty, vetoTriggered, vetoReasons, evalStage, null);
    }

    /**
     * 按已存分项原始分 + 当前归一化权重 + 风险扣分 + 红线状态 + 可选等级封顶（如学历硬门槛不符封顶 B/C），计算总分与互斥等级。
     */
    public static ScoreAggregationResult aggregate(
            Map<String, DimensionScore> dimensions,
            Map<String, Double> rawWeights,
            double riskPenalty,
            boolean vetoTriggered,
            List<String> vetoReasons,
            String evalStage,
            String maxGradeCap
    ) {
        Map<String, Double> weights = normalizeWeights(rawWeights);
        double clampedPenalty = Math.max(0.0, Math.min(MAX_RISK_PENALTY, round1(riskPenalty)));

        double subTotalWeight = 0.0;
        double objTotalWeight = 0.0;
        for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
            double w = weights.getOrDefault(key, 0.0);
            if (ScoringModels.SUBJECTIVE_KEYS.contains(key)) {
                subTotalWeight += w;
            } else {
                objTotalWeight += w;
            }
        }

        double subWeightedSum = 0.0, subWeightSum = 0.0;
        double objWeightedSum = 0.0, objWeightSum = 0.0;

        int scoredCount = 0;
        int weightedScoredCount = 0;
        int objScoredCount = 0;
        int highConfCount = 0;
        int medConfCount = 0;

        for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
            DimensionScore ds = dimensions != null ? dimensions.get(key) : null;
            if (ds == null || !ScoringModels.STATUS_SCORED.equals(ds.getStatus()) || ds.getScore() == null) {
                continue;
            }
            double score = clamp(ds.getScore(), 0.0, 100.0);
            double w = weights.getOrDefault(key, 0.0);
            scoredCount++;

            if ("HIGH".equalsIgnoreCase(ds.getConfidence())) highConfCount++;
            else if ("MEDIUM".equalsIgnoreCase(ds.getConfidence())) medConfCount++;

            boolean isSub = ScoringModels.SUBJECTIVE_KEYS.contains(key);
            if (!isSub) {
                objScoredCount++;
            }
            // 0 星（权重为 0）的维度不参与加权求和，绝不被拉回等权平均
            if (w <= 0.0001) {
                continue;
            }
            weightedScoredCount++;
            if (isSub) {
                subWeightedSum += score * w;
                subWeightSum += w;
            } else {
                objWeightedSum += score * w;
                objWeightSum += w;
            }
        }

        Double subScore = subWeightSum > 0.0001 ? round1(subWeightedSum / subWeightSum) : null;
        Double objScore = objWeightSum > 0.0001 ? round1(objWeightedSum / objWeightSum) : null;

        // 严格三分支聚合公式（与 v2.0 计划完全一致）：
        // 1. 两轴均有正权重证据：先各自轴内重归一化，再按用户设定的主客观配比合成，缺证据绝不扭曲主客观大盘比例；
        // 2. 仅单轴有正权重证据：采用有证据轴分数；
        // 3. 所有已评分维度权重全为 0（例如用户只给 UNKNOWN 维度打了星）：不拉 0 星算分，落兜底 C / 证据待补齐。
        double rawTotal;
        boolean hasWeightedEvidence;
        if (subScore != null && objScore != null) {
            double axisSum = subTotalWeight + objTotalWeight;
            double subRatio = axisSum > 0.0001 ? (subTotalWeight / axisSum) : 0.55;
            double objRatio = 1.0 - subRatio;
            rawTotal = subScore * subRatio + objScore * objRatio;
            hasWeightedEvidence = true;
        } else if (subScore != null) {
            rawTotal = subScore;
            hasWeightedEvidence = true;
        } else if (objScore != null) {
            rawTotal = objScore;
            hasWeightedEvidence = true;
        } else {
            rawTotal = 0.0;
            hasWeightedEvidence = false;
        }

        double totalScore = !hasWeightedEvidence
                ? 0.0
                : round1(clamp(rawTotal - clampedPenalty, 0.0, 100.0));

        int totalDims = ScoringModels.ALL_DIMENSION_KEYS.size();
        double coverageRatio = round2((double) scoredCount / totalDims);
        double objCoverageRatio = round2((double) objScoredCount / ScoringModels.OBJECTIVE_KEYS.size());

        String grade = recommendationGrade(totalScore, hasWeightedEvidence, vetoTriggered,
                ScoringModels.STAGE_AI_DEEP.equals(evalStage) && objCoverageRatio < 0.5);
        if (!vetoTriggered && maxGradeCap != null && !maxGradeCap.isBlank()) {
            grade = capGrade(grade, maxGradeCap);
        }
        String quadrantLabel = recommendationQuadrant(subScore, objScore, vetoTriggered);

        String overallConfidence;
        if (!hasWeightedEvidence || weightedScoredCount == 0 || coverageRatio < 0.4) {
            overallConfidence = "LOW";
        } else if (subScore == null || objScore == null) {
            overallConfidence = coverageRatio >= 0.5 ? "MEDIUM" : "LOW";
        } else if (coverageRatio >= 0.78 && (highConfCount + medConfCount) >= scoredCount * 0.7) {
            overallConfidence = "HIGH";
        } else if (coverageRatio >= 0.5 && (highConfCount + medConfCount) >= scoredCount * 0.4) {
            overallConfidence = "MEDIUM";
        } else {
            overallConfidence = "LOW";
        }

        return ScoreAggregationResult.builder()
                .totalScore(totalScore)
                .subjectiveScore(subScore)
                .objectiveScore(objScore)
                .riskPenalty(clampedPenalty)
                .grade(grade)
                .quadrantLabel(quadrantLabel)
                .vetoTriggered(vetoTriggered)
                .vetoReasons(vetoReasons != null ? new ArrayList<>(vetoReasons) : new ArrayList<>())
                .coverageRatio(coverageRatio)
                .objectiveCoverageRatio(objCoverageRatio)
                .scoredCount(scoredCount)
                .totalDimensionCount(totalDims)
                .overallConfidence(overallConfidence)
                .build();
    }

    static String recommendationGrade(double total, boolean hasWeightedEvidence, boolean vetoed,
                                      boolean limitTopGrade) {
        if (vetoed) return "D";
        if (!hasWeightedEvidence) return "C";
        if (total >= 82.0) return limitTopGrade ? "A" : "S";
        if (total >= 72.0) return "A";
        if (total >= 60.0) return "B";
        return total >= 45.0 ? "C" : "D";
    }

    /**
     * 施加最高等级上限约束（只降不升，如封顶 C 级时 S/A/B -> C，D 保持 D）。
     */
    public static String capGrade(String grade, String maxGradeCap) {
        if (grade == null || maxGradeCap == null || maxGradeCap.isBlank()) return grade;
        int cur = gradeRank(grade);
        int cap = gradeRank(maxGradeCap);
        if (cur <= 0 || cap <= 0) return grade;
        return cur > cap ? maxGradeCap.trim().toUpperCase(java.util.Locale.ROOT) : grade;
    }

    /**
     * 从已持久化的 red_flags_json 推导最高等级封顶，确保 0ms 权重重算与首次预筛保持完全一致。
     */
    public static String inferGradeCapFromRiskNotes(List<String> riskNotes) {
        if (riskNotes == null || riskNotes.isEmpty()) return null;
        String cap = null;
        for (String note : riskNotes) {
            if (note == null) continue;
            if (note.contains("封顶C级")) {
                return "C";
            }
            if (note.contains("封顶B级")) {
                cap = "B";
            }
        }
        return cap;
    }

    private static int gradeRank(String grade) {
        return switch (grade.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "S" -> 5;
            case "A" -> 4;
            case "B" -> 3;
            case "C" -> 2;
            case "D" -> 1;
            default -> 0;
        };
    }

    static String recommendationQuadrant(Double subjective, Double objective, boolean vetoed) {
        if (vetoed) return "红线避坑";
        if (subjective == null || objective == null) return "证据待补齐";
        if (subjective >= 72.0) return objective >= 72.0 ? "综合优选" : "高匹配·稳妥保底";
        return objective >= 72.0 ? "好机会·值得冲刺" : "性价比偏低";
    }

    public static double clamp(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }

    public static double round1(double val) {
        return Math.round(val * 10.0) / 10.0;
    }

    public static double round2(double val) {
        return Math.round(val * 100.0) / 100.0;
    }
}
