package com.zeqi.application.scoring.service;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.JobChangeItemDto;
import com.zeqi.application.service.BossService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 跨平台岗位复扫异动与生命周期变更追踪服务（job_change_log）。
 * <p>
 * 仅在复扫检测到实质变化时记录轻量增量 Diff，不存全量历史快照，避免 SQLite 体积膨胀。
 * 语义化归类 8 类高价值信号：
 * - SALARY_UP / SALARY_DOWN（涨薪抢人 / 薪资下调）
 * - REQ_RELAXED / REQ_TIGHTENED（经验或学历门槛放宽 / 收紧）
 * - JD_UPDATED（JD 正文实质改写）
 * - HR_WARMED / HR_COOLED（HR 活跃度显著升温 / 转冷）
 * - CLOSED / REOPENED（停止招聘归档 / 停招或沉寂后重启）
 */
@Slf4j
@Service
public class JobChangeLogService {

    public static final String TYPE_SALARY_UP = "SALARY_UP";
    public static final String TYPE_SALARY_DOWN = "SALARY_DOWN";
    public static final String TYPE_REQ_RELAXED = "REQ_RELAXED";
    public static final String TYPE_REQ_TIGHTENED = "REQ_TIGHTENED";
    public static final String TYPE_JD_UPDATED = "JD_UPDATED";
    public static final String TYPE_HR_WARMED = "HR_WARMED";
    public static final String TYPE_HR_COOLED = "HR_COOLED";
    public static final String TYPE_CLOSED = "CLOSED";
    public static final String TYPE_REOPENED = "REOPENED";

    private final DataSource dataSource;

    @Autowired
    public JobChangeLogService(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 对比 Boss 岗位复扫前后的实质变化并持久化变更日志，返回本次捕获的变更列表。
     */
    public List<JobChangeItemDto> detectAndRecordBossChanges(
            BossJobDataEntity before,
            BossJobDataEntity after,
            LocalDateTime detectedAt
    ) {
        return detectAndRecordChanges(ScoringModels.PLATFORM_BOSS, before, after, detectedAt);
    }

    /**
     * 对比任意平台规范化岗位视图复扫前后的实质变化并持久化变更日志（按 platform 隔离）。
     */
    public List<JobChangeItemDto> detectAndRecordChanges(
            String platform,
            BossJobDataEntity before,
            BossJobDataEntity after,
            LocalDateTime detectedAt
    ) {
        List<JobChangeItemDto> changes = computeBossDiffs(before, after, detectedAt);
        String normPlatform = ScoringModels.normalizePlatform(platform);
        for (JobChangeItemDto item : changes) {
            item.setPlatform(normPlatform);
        }
        if (!changes.isEmpty() && dataSource != null) {
            insertChanges(changes);
        }
        return changes;
    }

    /**
     * 纯内存计算复扫 Diff（无外部副作用，便于单元测试）。
     */
    public static List<JobChangeItemDto> computeBossDiffs(
            BossJobDataEntity before,
            BossJobDataEntity after,
            LocalDateTime detectedAt
    ) {
        if (before == null || after == null) return Collections.emptyList();
        LocalDateTime ts = detectedAt != null ? detectedAt : LocalDateTime.now();
        String jobKey = BossService.buildBossJobKey(before);
        if (jobKey.isBlank()) jobKey = BossService.buildBossJobKey(after);
        Long rowId = before.getId() != null ? before.getId() : after.getId();
        String company = nonBlank(after.getCompanyName(), before.getCompanyName());
        String jobName = nonBlank(after.getJobName(), before.getJobName());

        List<JobChangeItemDto> list = new ArrayList<>();

        // 1. 薪资变更（按月薪中位数比较，过滤微小文本格式波动）
        String oldSal = safe(before.getSalary());
        String newSal = safe(after.getSalary());
        if (!oldSal.isEmpty() && !newSal.isEmpty() && !oldSal.equals(newSal)) {
            BossService.SalaryInfo sOld = BossService.parseSalary(oldSal);
            BossService.SalaryInfo sNew = BossService.parseSalary(newSal);
            if (sOld != null && sOld.medianK != null && sNew != null && sNew.medianK != null) {
                double delta = Math.round((sNew.medianK - sOld.medianK) * 10.0) / 10.0;
                if (Math.abs(delta) >= 0.5) {
                    boolean up = delta > 0;
                    String summary = String.format("%s：%s → %s (%s%.1fK)",
                            up ? "薪资上调" : "薪资下调", oldSal, newSal, up ? "+" : "", delta);
                    list.add(buildChange(rowId, jobKey, company, jobName, "salary",
                            up ? TYPE_SALARY_UP : TYPE_SALARY_DOWN, oldSal, newSal, summary, ts));
                }
            }
        }

        // 2. 经验要求变化（放宽 vs 收紧）
        String oldExp = safe(before.getExperience());
        String newExp = safe(after.getExperience());
        if (!oldExp.isEmpty() && !newExp.isEmpty() && !oldExp.equals(newExp)) {
            int rOld = experienceRank(oldExp);
            int rNew = experienceRank(newExp);
            if (rOld >= 0 && rNew >= 0 && rOld != rNew) {
                boolean relaxed = rNew < rOld;
                String summary = String.format("%s：%s → %s",
                        relaxed ? "经验门槛放宽" : "经验门槛收紧", oldExp, newExp);
                list.add(buildChange(rowId, jobKey, company, jobName, "experience",
                        relaxed ? TYPE_REQ_RELAXED : TYPE_REQ_TIGHTENED, oldExp, newExp, summary, ts));
            }
        }

        // 3. 学历要求变化（放宽 vs 收紧）
        String oldDeg = safe(before.getDegree());
        String newDeg = safe(after.getDegree());
        if (!oldDeg.isEmpty() && !newDeg.isEmpty() && !oldDeg.equals(newDeg)) {
            int rOld = degreeRank(oldDeg);
            int rNew = degreeRank(newDeg);
            if (rOld >= 0 && rNew >= 0 && rOld != rNew) {
                boolean relaxed = rNew < rOld;
                String summary = String.format("%s：%s → %s",
                        relaxed ? "学历门槛放宽" : "学历门槛收紧", oldDeg, newDeg);
                list.add(buildChange(rowId, jobKey, company, jobName, "degree",
                        relaxed ? TYPE_REQ_RELAXED : TYPE_REQ_TIGHTENED, oldDeg, newDeg, summary, ts));
            }
        }

        // 4. JD 正文实质改写（归一化空白，提取可读增删要点摘要，避免仅排版空格触发噪声）
        String oldJd = normalizeJd(before.getJobDescription());
        String newJd = normalizeJd(after.getJobDescription());
        if (oldJd.length() >= 20 && newJd.length() >= 20 && !oldJd.equals(newJd)) {
            int lenDiff = newJd.length() - oldJd.length();
            double sim = tokenOverlapSimilarity(oldJd, newJd);
            if (Math.abs(lenDiff) >= 15 || sim < 0.88) {
                String deltaLabel = lenDiff > 0 ? ("+" + lenDiff + "字")
                        : (lenDiff < 0 ? (lenDiff + "字") : "措辞调整");
                JdReadableDiff jdDiff = buildJdReadableDiff(before.getJobDescription(), after.getJobDescription(), deltaLabel, oldJd, newJd);
                list.add(buildChange(rowId, jobKey, company, jobName, "job_description",
                        TYPE_JD_UPDATED, jdDiff.oldValue(), jdDiff.newValue(), jdDiff.summary(), ts));
            }
        }

        // 5. HR 活跃度显著跨档变化（避免同档微抖刷屏）
        String oldHr = safe(before.getHrActiveStatus());
        String newHr = safe(after.getHrActiveStatus());
        if (!oldHr.isEmpty() && !newHr.isEmpty() && !oldHr.equals(newHr)) {
            int hOld = hrHeatRank(oldHr);
            int hNew = hrHeatRank(newHr);
            if (hOld >= 0 && hNew >= 0 && Math.abs(hNew - hOld) >= 2) {
                boolean warmed = hNew > hOld;
                String summary = String.format("%s：%s → %s",
                        warmed ? "HR 活跃升温" : "HR 活跃转冷", oldHr, newHr);
                list.add(buildChange(rowId, jobKey, company, jobName, "hr_active_status",
                        warmed ? TYPE_HR_WARMED : TYPE_HR_COOLED, oldHr, newHr, summary, ts));
            }
        }

        // 6. 招聘生命周期转换（停招归档 / 停招或久未见软收起后重启）
        boolean wasObjectiveClosed = BossService.isObjectivePlatformClosed(before);
        boolean nowObjectiveClosed = BossService.isObjectivePlatformClosed(after);
        boolean wasStaleArchived = BossService.isStaleArchived(before);
        boolean wasHardArchived = BossService.isHardManualArchived(before);
        boolean nowHardArchived = BossService.isHardManualArchived(after);
        boolean wasClosedOrFolded = wasObjectiveClosed || wasHardArchived || wasStaleArchived;
        boolean nowClosedOrFolded = nowObjectiveClosed || nowHardArchived || BossService.isStaleArchived(after);
        boolean wasUnseen = BossService.OBS_UNSEEN_RECENTLY.equals(before.getObservationStatus());
        boolean nowActive = BossService.OBS_ACTIVE.equals(after.getObservationStatus());
        if (!wasObjectiveClosed && nowObjectiveClosed) {
            String rec = safe(after.getRecruitmentStatus());
            String summary = "岗位已停止招聘" + (rec.isEmpty() ? "" : "（" + rec + "）");
            list.add(buildChange(rowId, jobKey, company, jobName, "recruitment_status",
                    TYPE_CLOSED, nonBlank(before.getRecruitmentStatus(), "招聘中"),
                    nonBlank(rec, "已停招"), summary, ts));
        } else if (!wasHardArchived && !wasObjectiveClosed && nowHardArchived) {
            String rec = safe(after.getRecruitmentStatus());
            String summary = "岗位已停止招聘" + (rec.isEmpty() ? "" : "（" + rec + "）");
            list.add(buildChange(rowId, jobKey, company, jobName, "recruitment_status",
                    TYPE_CLOSED, nonBlank(before.getRecruitmentStatus(), "招聘中"),
                    nonBlank(rec, "已停招"), summary, ts));
        } else if ((wasClosedOrFolded || wasUnseen) && !nowClosedOrFolded && nowActive) {
            String summary = wasStaleArchived
                    ? "久未见已收起岗位重新出现并恢复在招"
                    : (wasClosedOrFolded ? "停招岗位重新开放招聘" : "近期未见岗位重新出现并恢复在招");
            list.add(buildChange(rowId, jobKey, company, jobName, "observation_status",
                    TYPE_REOPENED,
                    wasStaleArchived ? BossService.OBS_STALE_ARCHIVED : before.getObservationStatus(),
                    BossService.OBS_ACTIVE, summary, ts));
        }

        return list;
    }

    /**
     * 手动记录单条生命周期事件（如用户在详情抽屉手动点击「标记已停招」）。
     */
    public void recordManualLifecycleChange(
            BossJobDataEntity job,
            String changeType,
            String oldVal,
            String newVal,
            String summary
    ) {
        recordManualLifecycleChange(ScoringModels.PLATFORM_BOSS, job, changeType, oldVal, newVal, summary);
    }

    public void recordManualLifecycleChange(
            String platform,
            BossJobDataEntity job,
            String changeType,
            String oldVal,
            String newVal,
            String summary
    ) {
        if (dataSource == null || job == null) return;
        recordManualLifecycleChangesBatch(platform, List.of(job), changeType, oldVal, newVal, summary);
    }

    /**
     * 批量记录手动生命周期事件（如批量标记停招归档 / 一键清理久未出现岗位）。
     */
    public void recordManualLifecycleChangesBatch(
            String platform,
            List<BossJobDataEntity> jobs,
            String changeType,
            String oldVal,
            String newVal,
            String summary
    ) {
        if (dataSource == null || jobs == null || jobs.isEmpty()) return;
        String normPlatform = ScoringModels.normalizePlatform(platform);
        LocalDateTime now = LocalDateTime.now();
        List<JobChangeItemDto> items = new ArrayList<>(jobs.size());
        for (BossJobDataEntity job : jobs) {
            if (job == null) continue;
            String jobKey = BossService.buildBossJobKey(job);
            if (jobKey.isBlank()) continue;
            JobChangeItemDto item = buildChange(
                    job.getId(), jobKey, job.getCompanyName(), job.getJobName(),
                    "observation_status", changeType, oldVal, newVal, summary, now
            );
            item.setPlatform(normPlatform);
            items.add(item);
        }
        if (!items.isEmpty()) {
            insertChanges(items);
        }
    }

    /**
     * 批量加载某平台近 N 天内的变更记录（按 jobKey 分组，每条时间倒序，避免 N+1 SQL）。
     */
    public Map<String, List<JobChangeItemDto>> loadRecentChangesByJobKey(String platform, int days) {
        if (dataSource == null) return Collections.emptyMap();
        LocalDateTime cutoff = LocalDateTime.now().minusDays(Math.max(1, days));
        String sql = "SELECT id, platform, source_row_id, job_key, company_name, job_name, field_name, " +
                "change_type, old_value, new_value, summary, detected_at " +
                "FROM job_change_log WHERE platform = ? AND detected_at >= ? " +
                "ORDER BY detected_at DESC, id DESC";
        Map<String, List<JobChangeItemDto>> map = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, platform);
            ps.setString(2, cutoff.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JobChangeItemDto dto = mapRow(rs);
                    map.computeIfAbsent(dto.getJobKey(), k -> new ArrayList<>()).add(dto);
                }
            }
        } catch (Exception e) {
            log.debug("批量读取 job_change_log 失败: {}", e.getMessage());
        }
        return map;
    }

    /**
     * 加载单条岗位近 N 天内的全部变更记录（按时间倒序，与批量列表口径保持完全一致）。
     */
    public List<JobChangeItemDto> loadRecentChangesForJob(String platform, String jobKey, int days) {
        if (dataSource == null || jobKey == null || jobKey.isBlank()) return Collections.emptyList();
        LocalDateTime cutoff = LocalDateTime.now().minusDays(Math.max(1, days));
        String sql = "SELECT id, platform, source_row_id, job_key, company_name, job_name, field_name, " +
                "change_type, old_value, new_value, summary, detected_at " +
                "FROM job_change_log WHERE platform = ? AND job_key = ? AND detected_at >= ? " +
                "ORDER BY detected_at DESC, id DESC";
        List<JobChangeItemDto> list = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, platform);
            ps.setString(2, jobKey);
            ps.setString(3, cutoff.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
            }
        } catch (Exception e) {
            log.debug("读取单岗近期 job_change_log 失败: {}", e.getMessage());
        }
        return list;
    }

    /**
     * 加载单条岗位的完整历史变更时间轴（按时间倒序）。
     */
    public List<JobChangeItemDto> loadChangesForJob(String platform, String jobKey, int limit) {
        if (dataSource == null || jobKey == null || jobKey.isBlank()) return Collections.emptyList();
        String sql = "SELECT id, platform, source_row_id, job_key, company_name, job_name, field_name, " +
                "change_type, old_value, new_value, summary, detected_at " +
                "FROM job_change_log WHERE platform = ? AND job_key = ? " +
                "ORDER BY detected_at DESC, id DESC LIMIT ?";
        List<JobChangeItemDto> list = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, platform);
            ps.setString(2, jobKey);
            ps.setInt(3, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
            }
        } catch (Exception e) {
            log.debug("读取单岗 job_change_log 失败: {}", e.getMessage());
        }
        return list;
    }

    /**
     * 加载某平台近期全量异动流（供 P2 市场洞察「近期招聘条件异动」面板展示）。
     */
    public List<JobChangeItemDto> loadRecentChangesFeed(String platform, int days, int limit) {
        if (dataSource == null) return Collections.emptyList();
        LocalDateTime cutoff = LocalDateTime.now().minusDays(Math.max(1, days));
        String sql = "SELECT id, platform, source_row_id, job_key, company_name, job_name, field_name, " +
                "change_type, old_value, new_value, summary, detected_at " +
                "FROM job_change_log WHERE platform = ? AND detected_at >= ? " +
                "ORDER BY detected_at DESC, id DESC LIMIT ?";
        List<JobChangeItemDto> list = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, platform);
            ps.setString(2, cutoff.toString());
            ps.setInt(3, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
            }
        } catch (Exception e) {
            log.debug("读取近期变更动态失败: {}", e.getMessage());
        }
        return list;
    }

    private void insertChanges(List<JobChangeItemDto> changes) {
        String sql = "INSERT INTO job_change_log " +
                "(platform, source_row_id, job_key, company_name, job_name, field_name, change_type, old_value, new_value, summary, detected_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        new JdbcTemplate(dataSource).batchUpdate(sql, changes, changes.size(), (ps, change) -> {
            ps.setString(1, change.getPlatform());
            ps.setObject(2, change.getSourceRowId(), java.sql.Types.BIGINT);
            ps.setString(3, change.getJobKey());
            ps.setString(4, change.getCompanyName());
            ps.setString(5, change.getJobName());
            ps.setString(6, change.getFieldName());
            ps.setString(7, change.getChangeType());
            ps.setString(8, change.getOldValue());
            ps.setString(9, change.getNewValue());
            ps.setString(10, change.getSummary());
            ps.setString(11, change.getDetectedAt().toString());
        });
    }

    private static JobChangeItemDto mapRow(ResultSet rs) throws Exception {
        LocalDateTime detected = null;
        String rawTs = rs.getString("detected_at");
        if (rawTs != null && !rawTs.isBlank()) {
            try {
                detected = LocalDateTime.parse(rawTs.trim());
            } catch (Exception ignore) {}
        }
        return JobChangeItemDto.builder()
                .id(rs.getLong("id"))
                .platform(rs.getString("platform"))
                .sourceRowId(rs.getObject("source_row_id") != null ? rs.getLong("source_row_id") : null)
                .jobKey(rs.getString("job_key"))
                .companyName(rs.getString("company_name"))
                .jobName(rs.getString("job_name"))
                .fieldName(rs.getString("field_name"))
                .changeType(rs.getString("change_type"))
                .changeLabel(toShortLabel(rs.getString("change_type")))
                .oldValue(rs.getString("old_value"))
                .newValue(rs.getString("new_value"))
                .summary(rs.getString("summary"))
                .detectedAt(detected)
                .build();
    }

    private static JobChangeItemDto buildChange(
            Long sourceRowId,
            String jobKey,
            String companyName,
            String jobName,
            String fieldName,
            String changeType,
            String oldValue,
            String newValue,
            String summary,
            LocalDateTime detectedAt
    ) {
        return JobChangeItemDto.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .sourceRowId(sourceRowId)
                .jobKey(jobKey)
                .companyName(companyName)
                .jobName(jobName)
                .fieldName(fieldName)
                .changeType(changeType)
                .changeLabel(toShortLabel(changeType))
                .oldValue(oldValue)
                .newValue(newValue)
                .summary(summary)
                .detectedAt(detectedAt)
                .build();
    }

    public static String toShortLabel(String changeType) {
        if (changeType == null) return "条件更新";
        return switch (changeType) {
            case TYPE_SALARY_UP -> "涨薪 ↑";
            case TYPE_SALARY_DOWN -> "降薪 ↓";
            case TYPE_REQ_RELAXED -> "放宽门槛";
            case TYPE_REQ_TIGHTENED -> "收紧门槛";
            case TYPE_JD_UPDATED -> "JD改写";
            case TYPE_HR_WARMED -> "HR升温";
            case TYPE_HR_COOLED -> "HR转冷";
            case TYPE_CLOSED -> "已停招";
            case TYPE_REOPENED -> "重启招聘";
            default -> "条件更新";
        };
    }

    private static final java.util.regex.Pattern EXP_YEAR_RANGE_PATTERN =
            java.util.regex.Pattern.compile("(?<![0-9])(\\d{1,2})\\s*[-~～至到]\\s*(\\d{1,2})\\s*年");
    private static final java.util.regex.Pattern EXP_SINGLE_YEAR_PATTERN =
            java.util.regex.Pattern.compile("(?<![0-9])(\\d{1,2})\\s*年(?:以[上下]|及以上|以内)?");
    private static final java.util.regex.Pattern HR_DAYS_PATTERN =
            java.util.regex.Pattern.compile("(?<![0-9])(\\d{1,3})\\s*[天日]");
    private static final java.util.regex.Pattern HR_WEEKS_PATTERN =
            java.util.regex.Pattern.compile("(?<![0-9])(\\d{1,2})\\s*周");
    private static final java.util.regex.Pattern HR_PROCESS_RATE_PATTERN =
            java.util.regex.Pattern.compile("处理率\\s*(\\d{1,3})%");

    public static int experienceRank(String exp) {
        String s = safe(exp);
        if (s.isEmpty()) return -1;
        if (s.contains("不限") || s.contains("在校") || s.contains("应届") || s.contains("无需") || s.contains("无经验")) return 0;
        if (s.contains("1年以内") || s.contains("1年以下") || s.contains("一年以内") || s.contains("一年以下")) return 1;
        // 防御日历年份误入（如 2026年）
        if (s.matches(".*\\b(?:19|20)\\d{2}\\s*年.*")) return -1;

        var rangeMatcher = EXP_YEAR_RANGE_PATTERN.matcher(s);
        if (rangeMatcher.find()) {
            int minY = Integer.parseInt(rangeMatcher.group(1));
            int maxY = Integer.parseInt(rangeMatcher.group(2));
            if (minY >= 10) return 5;
            if (minY >= 5 || maxY >= 7) return 4;
            if (minY >= 3 || (minY == 2 && maxY >= 4)) return 3;
            if (minY >= 1) return 2;
            return 1;
        }
        var singleMatcher = EXP_SINGLE_YEAR_PATTERN.matcher(s);
        if (singleMatcher.find()) {
            int years = Integer.parseInt(singleMatcher.group(1));
            if (s.contains("以下") || s.contains("以内")) {
                return years <= 1 ? 1 : 2;
            }
            if (years >= 10) return 5;
            if (years >= 5) return 4;
            if (years >= 3) return 3;
            if (years >= 1) return 2;
            return 1;
        }
        return -1;
    }

    public static int degreeRank(String deg) {
        String s = safe(deg);
        if (s.isEmpty()) return -1;
        if (s.contains("不限") || s.contains("初中") || s.contains("中专") || s.contains("中技") || s.contains("高中")) return 0;
        if (s.contains("大专") || s.contains("专科")) return 1;
        if (s.contains("本科")) return 2;
        if (s.contains("硕士") || s.contains("研究生")) return 3;
        if (s.contains("博士")) return 4;
        return -1;
    }

    public static int hrHeatRank(String hrStatus) {
        String s = safe(hrStatus);
        if (s.isEmpty()) return -1;
        // 1. 优先识别明确长周期/陈旧状态（避免被「在线」「近」等字眼误抬高）
        if (s.contains("年") || s.contains("很久") || s.contains("半年")) return 0;
        if (s.contains("超30天")) return 1;
        if (s.contains("本月") || s.contains("2周") || s.contains("两周")) return 2;
        if (s.contains("月")) return 1;

        var weekMatcher = HR_WEEKS_PATTERN.matcher(s);
        if (weekMatcher.find()) {
            int weeks = Integer.parseInt(weekMatcher.group(1));
            return weeks <= 1 ? 3 : 2;
        }
        var dayMatcher = HR_DAYS_PATTERN.matcher(s);
        if (dayMatcher.find()) {
            int days = Integer.parseInt(dayMatcher.group(1));
            if (days <= 1) return 4;
            if (days <= 7) return 3;
            if (days <= 30) return 2;
            return 1;
        }

        // 2. 实时 / 今日级高活跃信号
        if (s.contains("刚刚") || s.contains("今日") || s.contains("今天") || s.contains("小时")
                || s.contains("当前活跃") || s.contains("当前在线") || s.contains("分钟")) return 4;
        if (s.contains("在线")) return 4;

        // 3. 近期温和活跃信号（覆盖智联「高回复率/昨日活跃」、51job「本周人才搜索」、外聘网「本周活跃/处理率」）
        if (s.contains("昨日") || s.contains("昨天") || s.contains("本周") || s.contains("一周")
                || s.contains("近期活跃") || s.contains("高回复率") || s.contains("回复率高")) return 3;

        var rateMatcher = HR_PROCESS_RATE_PATTERN.matcher(s);
        if (rateMatcher.find()) {
            int pct = Integer.parseInt(rateMatcher.group(1));
            if (pct >= 60) return 3;
            if (pct >= 30) return 2;
        }
        return -1;
    }

    private static final java.util.regex.Pattern JD_CLAUSE_SPLIT_PATTERN =
            java.util.regex.Pattern.compile("[\\r\\n]+|[。；;！!]+");
    private static final java.util.regex.Pattern JD_INLINE_BULLET_SPLIT_PATTERN =
            java.util.regex.Pattern.compile("(?<=\\S)\\s+(?=(?:\\d{1,2}(?:[、\\)）]|\\.(?!\\d))|[（(]\\d{1,2}[）)]|[•·▪■●]))");
    private static final java.util.regex.Pattern JD_LEADING_BULLET_PATTERN =
            java.util.regex.Pattern.compile("^(?:\\d{1,2}(?:[、\\)）]|\\.(?!\\d))\\s*|[（(]\\d{1,2}[）)]\\s*|[•·▪■●\\-*—]+\\s*)");
    private static final java.util.regex.Pattern JD_DIGITS_PATTERN =
            java.util.regex.Pattern.compile("\\d+(?:\\.\\d+)?");

    public record JdReadableDiff(String summary, String oldValue, String newValue, List<String> addedClauses, List<String> removedClauses) {}

    /**
     * 按语义要点/短句提取 JD 改写的新增与移除内容，生成 0-Key 可读摘要（不存全量历史文本）。
     */
    public static JdReadableDiff buildJdReadableDiff(
            String oldRawJd, String newRawJd, String deltaLabel, String oldNorm, String newNorm
    ) {
        List<String> oldClauses = splitJdClauses(oldRawJd);
        List<String> newClauses = splitJdClauses(newRawJd);

        List<String> added = new ArrayList<>();
        for (String clause : newClauses) {
            if (!hasMatchingClause(clause, oldClauses)) {
                added.add(clause);
                if (added.size() >= 2) break;
            }
        }

        List<String> removed = new ArrayList<>();
        for (String clause : oldClauses) {
            if (!hasMatchingClause(clause, newClauses)) {
                removed.add(clause);
                if (removed.size() >= 2) break;
            }
        }

        StringBuilder summary = new StringBuilder();
        if (!added.isEmpty() || !removed.isEmpty()) {
            summary.append("JD 改写（").append(deltaLabel).append("）：");
            if (!added.isEmpty()) {
                summary.append("新增");
                for (String a : added) {
                    summary.append("「").append(truncate(a, 34)).append("」");
                }
            }
            if (!added.isEmpty() && !removed.isEmpty()) {
                summary.append("；");
            }
            if (!removed.isEmpty()) {
                summary.append("移除");
                for (String r : removed) {
                    summary.append("「").append(truncate(r, 34)).append("」");
                }
            }
        } else {
            summary.append("JD 内容更新（").append(deltaLabel).append("）");
        }

        String oldVal = !removed.isEmpty()
                ? "移除：" + removed.stream().map(r -> truncate(r, 75)).collect(java.util.stream.Collectors.joining("；"))
                : truncate(oldNorm, 120);
        String newVal = !added.isEmpty()
                ? "新增：" + added.stream().map(a -> truncate(a, 75)).collect(java.util.stream.Collectors.joining("；"))
                : truncate(newNorm, 120);

        return new JdReadableDiff(summary.toString(), oldVal, newVal, added, removed);
    }

    private static List<String> splitJdClauses(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        Set<String> seenCompact = new HashSet<>();
        for (String block : JD_CLAUSE_SPLIT_PATTERN.split(raw)) {
            if (block == null || block.isBlank()) continue;
            for (String sub : JD_INLINE_BULLET_SPLIT_PATTERN.split(block.trim())) {
                String cleaned = JD_LEADING_BULLET_PATTERN.matcher(sub.trim()).replaceFirst("").trim();
                cleaned = cleaned.replaceAll("[\\s\\p{Z}\\u00A0]+", " ");
                if (cleaned.length() < 5) continue;
                if (cleaned.endsWith("：") || cleaned.endsWith(":")) continue;
                String compact = compactClause(cleaned);
                if (compact.length() < 4 || !seenCompact.add(compact)) continue;
                out.add(cleaned);
            }
        }
        return out;
    }

    private static boolean hasMatchingClause(String target, List<String> pool) {
        String targetCompact = compactClause(target);
        List<String> targetDigits = extractDigits(target);
        for (String candidate : pool) {
            String candCompact = compactClause(candidate);
            if (targetCompact.equals(candCompact)) return true;
            if (!targetDigits.equals(extractDigits(candidate))) {
                // 数字门槛/年限/薪资比例发生变化时，按实质改动保留，不当作相同句跳过
                continue;
            }
            int minLen = Math.min(targetCompact.length(), candCompact.length());
            if (minLen >= 8 && (targetCompact.contains(candCompact) || candCompact.contains(targetCompact))) {
                return true;
            }
            if (tokenOverlapSimilarity(target, candidate) >= 0.78) {
                return true;
            }
        }
        return false;
    }

    private static String compactClause(String s) {
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{Punct}，。；：、（）()【】《》“”‘’·•]+", "");
    }

    private static List<String> extractDigits(String s) {
        List<String> digits = new ArrayList<>();
        var m = JD_DIGITS_PATTERN.matcher(s);
        while (m.find()) {
            digits.add(m.group());
        }
        return digits;
    }

    private static String normalizeJd(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\s\\p{Z}\\u00A0]+", " ").trim();
    }

    private static double tokenOverlapSimilarity(String a, String b) {
        Set<String> sa = extractNgrams(a);
        Set<String> sb = extractNgrams(b);
        if (sa.isEmpty() || sb.isEmpty()) return 1.0;
        int inter = 0;
        for (String g : sa) {
            if (sb.contains(g)) inter++;
        }
        return (2.0 * inter) / (sa.size() + sb.size());
    }

    private static Set<String> extractNgrams(String s) {
        String clean = s.replaceAll("[\\s\\p{Punct}，。；：、（）()【】《》“”‘’]+", "");
        Set<String> grams = new HashSet<>();
        if (clean.length() < 2) {
            if (!clean.isEmpty()) grams.add(clean);
            return grams;
        }
        for (int i = 0; i < clean.length() - 1; i++) {
            grams.add(clean.substring(i, i + 2));
        }
        return grams;
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String nonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) return primary.trim();
        return fallback != null ? fallback.trim() : "";
    }
}
