package com.zeqi.application.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.entity.LiepinOptionEntity;
import com.zeqi.application.mapper.LiepinConfigMapper;
import com.zeqi.application.mapper.LiepinOptionMapper;
import com.zeqi.application.mapper.LiepinMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.LiepinJobKey;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.scoring.platform.LiepinPlatformJobAdapter;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.PlatformCommFetcher;
import com.zeqi.application.util.JobLabels;
import com.zeqi.worker.liepin.LiepinConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.stream.Collectors;

/**
 * 猎聘数据服务（Phase 5-B2 升级版）：
 * 统一管理猎聘配置、观测生命周期 Upsert、异动日志、当日沟通与详情预算统计。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class LiepinService {

    private final LiepinConfigMapper liepinConfigMapper;
    private final LiepinOptionMapper liepinOptionMapper;
    // 记录持久化相关依赖（整合自 LiepinRecordService）
    private final LiepinMapper liepinMapper;
    private final DataSource dataSource;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    public record UpsertObservationResult(
            LiepinEntity entity,
            boolean isNew,
            boolean changed
    ) {}

    // ==================== 记录表初始化与快照保存 ====================

    @PostConstruct
    public void ensureTableExists() {
        String createSql = "CREATE TABLE IF NOT EXISTS liepin_data (" +
                " job_id            BIGINT PRIMARY KEY," +
                " job_title         VARCHAR(200)," +
                " job_link          VARCHAR(300)," +
                " job_salary_text   VARCHAR(100)," +
                " job_area          VARCHAR(100)," +
                " job_edu_req       VARCHAR(50)," +
                " job_exp_req       VARCHAR(50)," +
                " job_publish_time  VARCHAR(50)," +
                " comp_id           BIGINT," +
                " comp_name         VARCHAR(200)," +
                " comp_industry     VARCHAR(100)," +
                " comp_scale        VARCHAR(50)," +
                " hr_id             VARCHAR(64)," +
                " hr_name           VARCHAR(50)," +
                " hr_title          VARCHAR(100)," +
                " hr_im_id          VARCHAR(64)," +
                " delivered         INTEGER DEFAULT 0," +
                " create_time       DATETIME," +
                " update_time       DATETIME" +
                ")";
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(createSql);
            // 兼容旧库：尝试添加 delivered 列（如已存在则忽略错误）
            try {
                stmt.execute("ALTER TABLE liepin_data ADD COLUMN delivered INTEGER DEFAULT 0");
            } catch (Exception ignored) {}
            // 兼容旧库：尝试移除无数据列（SQLite 3.35+ 支持；不支持则忽略错误）
            try { stmt.execute("ALTER TABLE liepin_data DROP COLUMN job_function"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE liepin_data DROP COLUMN job_city"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE liepin_data DROP COLUMN comp_full_name"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE liepin_data DROP COLUMN comp_kind"); } catch (Exception ignored) {}
            log.info("确保 liepin_data 表已存在");
        } catch (Exception e) {
            log.warn("创建 liepin_data 表失败: {}", e.getMessage());
        }
        ensureLiepinCityOptions();
    }

    /**
     * 启动时幂等补全猎聘官方城市编码字典（覆盖直辖市、全部省会及重点二三线城市，共 64 城，绝不覆盖已有记录）。
     */
    public void ensureLiepinCityOptions() {
        if (dataSource == null) return;
        String[][] officialCities = {
                {"全国", "410"}, {"北京", "010"}, {"上海", "020"}, {"天津", "030"}, {"重庆", "040"},
                {"广州", "050020"}, {"深圳", "050090"}, {"苏州", "060080"}, {"南京", "060020"}, {"杭州", "070020"},
                {"大连", "210040"}, {"成都", "280020"}, {"武汉", "170020"}, {"西安", "270020"},
                {"南宁", "110020"}, {"桂林", "110040"}, {"柳州", "110050"},
                {"长沙", "180020"}, {"郑州", "150020"}, {"合肥", "080020"}, {"福州", "090020"}, {"厦门", "090040"},
                {"青岛", "250070"}, {"济南", "250020"}, {"昆明", "310020"}, {"贵阳", "120020"}, {"南昌", "200020"},
                {"沈阳", "210020"}, {"哈尔滨", "160020"}, {"长春", "190020"}, {"石家庄", "140020"}, {"太原", "260020"},
                {"海口", "130020"}, {"三亚", "130030"}, {"兰州", "100020"}, {"乌鲁木齐", "300020"}, {"呼和浩特", "220020"},
                {"银川", "230020"}, {"西宁", "240020"}, {"拉萨", "290020"},
                {"宁波", "070030"}, {"无锡", "060100"}, {"东莞", "050040"}, {"佛山", "050050"}, {"珠海", "050140"},
                {"常州", "060040"}, {"温州", "070040"}, {"泉州", "090030"}, {"烟台", "250120"}, {"南通", "060070"},
                {"徐州", "060110"}, {"惠州", "050060"}, {"中山", "050130"}, {"嘉兴", "070090"}, {"绍兴", "070050"},
                {"金华", "070060"}, {"洛阳", "150040"}, {"保定", "140030"}, {"廊坊", "140060"}, {"唐山", "140080"},
                {"芜湖", "080050"}, {"香港", "320"}, {"澳门", "330"}, {"台湾", "340"}
        };
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE IF NOT EXISTS liepin_option (" +
                    " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    " type VARCHAR(50)," +
                    " name VARCHAR(100)," +
                    " code VARCHAR(100)," +
                    " created_at DATETIME," +
                    " updated_at DATETIME," +
                    " sort_order INTEGER)");
            Set<String> existingNames = new HashSet<>();
            Set<String> existingCodes = new HashSet<>();
            try (var rs = stmt.executeQuery("SELECT name, code FROM liepin_option WHERE type = 'city'")) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    String code = rs.getString(2);
                    if (nonBlank(name)) existingNames.add(name.trim().replaceFirst("市$", ""));
                    if (nonBlank(code)) existingCodes.add(code.trim());
                }
            }
            int added = 0;
            String nowStr = LocalDateTime.now().toString();
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO liepin_option (type, name, code, created_at, updated_at, sort_order) VALUES ('city', ?, ?, ?, ?, ?)")) {
                for (int i = 0; i < officialCities.length; i++) {
                    String name = officialCities[i][0];
                    String code = officialCities[i][1];
                    if (existingNames.contains(name) || existingCodes.contains(code)) continue;
                    ps.setString(1, name);
                    ps.setString(2, code);
                    ps.setString(3, nowStr);
                    ps.setString(4, nowStr);
                    ps.setInt(5, i + 1);
                    ps.addBatch();
                    existingNames.add(name);
                    existingCodes.add(code);
                    added++;
                }
                if (added > 0) {
                    ps.executeBatch();
                    log.info("已幂等补全猎聘城市字典 {} 条（现覆盖主要省会与二三线城市）", added);
                }
            }
        } catch (Exception e) {
            log.debug("补全猎聘城市字典跳过: {}", e.getMessage());
        }
    }

    /**
     * 保存或更新一条岗位快照（以 job_id 作为主键）
     */
    public void saveOrUpdateSnapshot(LiepinEntity entity) {
        if (entity == null || entity.getJobId() == null) {
            return;
        }
        try {
            LiepinEntity existing = liepinMapper.selectById(entity.getJobId());
            LocalDateTime now = LocalDateTime.now();
            if (existing == null) {
                entity.setCreateTime(now);
                entity.setUpdateTime(now);
                if (entity.getDelivered() == null) entity.setDelivered(0);
                liepinMapper.insert(entity);
            } else {
                // 保留 create_time，更新其他字段与 update_time
                entity.setCreateTime(existing.getCreateTime());
                entity.setUpdateTime(now);
                if (entity.getDelivered() == null) entity.setDelivered(existing.getDelivered());
                liepinMapper.updateById(entity);
            }
        } catch (Exception e) {
            log.warn("保存猎聘岗位快照失败 job_id={}: {}", entity.getJobId(), e.getMessage());
        }
    }

    /**
     * 仅在不存在时插入岗位快照（默认 delivered=0）；存在则跳过
     */
    public void insertSnapshotIfNotExists(LiepinEntity entity) {
        if (entity == null || entity.getJobId() == null) {
            return;
        }
        try {
            LiepinEntity existing = liepinMapper.selectById(entity.getJobId());
            if (existing == null) {
                LocalDateTime now = LocalDateTime.now();
                entity.setCreateTime(now);
                entity.setUpdateTime(now);
                if (entity.getDelivered() == null) entity.setDelivered(0);
                liepinMapper.insert(entity);
            } else {
                // already exists, skip
            }
        } catch (Exception e) {
            log.warn("插入猎聘岗位快照失败 job_id={}: {}", entity.getJobId(), e.getMessage());
        }
    }

    public LiepinEntity getLiepinJobById(Long jobId) {
        if (jobId == null || liepinMapper == null) return null;
        return liepinMapper.selectById(jobId);
    }

    public long countAllJobs() {
        if (liepinMapper == null) return 0L;
        Long c = liepinMapper.selectCount(null);
        return c != null ? c : 0L;
    }

    public long countTodayDeliveredJobs() {
        return countDeliveredOn(LocalDate.now());
    }

    private long countDeliveredOn(LocalDate day) {
        if (liepinMapper == null) return 0L;
        Long c = liepinMapper.selectCount(
                new QueryWrapper<LiepinEntity>()
                        .and(w -> w.eq("delivery_status", "已投递").or().eq("delivered", 1))
                        .isNotNull("delivered_at")
                        .apply(
                                "date(CASE WHEN typeof(delivered_at) IN ('integer', 'real') " +
                                "THEN datetime(CASE WHEN ABS(delivered_at) >= 100000000000 THEN delivered_at / 1000.0 ELSE delivered_at END, 'unixepoch', 'localtime') " +
                                "ELSE delivered_at END) = {0}",
                                day.toString()
                        )
        );
        return c != null ? c : 0L;
    }

    public void recordDeliverAttempt() {
        reserveDeliverAttempt(Long.MAX_VALUE);
    }

    public long countTodayDeliverAttempts() {
        LocalDate today = LocalDate.now();
        return PlatformAttemptBudget.count(dataSource, ScoringModels.PLATFORM_LIEPIN,
                PlatformAttemptBudget.Kind.DELIVERY, today, () -> countDeliveredOn(today));
    }

    public boolean reserveDeliverAttempt(long limit) {
        LocalDate today = LocalDate.now();
        return PlatformAttemptBudget.reserve(dataSource, ScoringModels.PLATFORM_LIEPIN,
                PlatformAttemptBudget.Kind.DELIVERY, today, limit, () -> countDeliveredOn(today));
    }

    public long countTodayDetailFetches() {
        LocalDate today = LocalDate.now();
        return PlatformAttemptBudget.count(dataSource, ScoringModels.PLATFORM_LIEPIN,
                PlatformAttemptBudget.Kind.DETAIL, today, () -> countDetailRowsOn(today));
    }

    public boolean reserveDetailAttempt(int limit) {
        LocalDate today = LocalDate.now();
        return PlatformAttemptBudget.reserve(dataSource, ScoringModels.PLATFORM_LIEPIN,
                PlatformAttemptBudget.Kind.DETAIL, today, limit, () -> countDetailRowsOn(today));
    }

    private long countDetailRowsOn(LocalDate day) {
        if (liepinMapper == null) return 0L;
        Long c = liepinMapper.selectCount(
                new QueryWrapper<LiepinEntity>()
                        .apply("date(last_detail_fetched_at) = {0}", day.toString())
        );
        return c != null ? c : 0L;
    }

    /**
     * 观测生命周期 Upsert（以 job_id 主键精确匹配，绝不串岗；不以列表摘要占用详情日预算）。
     */
    public UpsertObservationResult upsertObservedJob(LiepinEntity incoming, String sourceKeyword, boolean markBaseline) {
        // 收藏列表对账也持有此锁，按岗位键的查询和插入必须在同一临界区。
        ScoringWriteLock.LOCK.lock();
        try {
            return upsertObservedJobLocked(incoming, sourceKeyword, markBaseline);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    private LiepinEntity findObservedJobByKey(LiepinEntity incoming) {
        Long jobId = incoming.getJobId();
        LiepinEntity exact = liepinMapper.selectById(jobId);
        if (exact != null || jobId <= 0) return exact;
        List<Long> aliases = LiepinJobKey.aliasesOf(jobId);
        if (aliases.isEmpty()) return null;
        List<LiepinEntity> matches = liepinMapper.selectList(new QueryWrapper<LiepinEntity>()
                .in("job_id", aliases).last("LIMIT 2"));
        if (matches.size() != 1) return null;
        LiepinEntity match = matches.getFirst();
        return sameKnownText(incoming.getCompName(), match.getCompName())
                || sameKnownText(incoming.getJobTitle(), match.getJobTitle()) ? match : null;
    }

    private static boolean sameKnownText(String incoming, String stored) {
        return nonBlank(incoming) && nonBlank(stored) && incoming.strip().equalsIgnoreCase(stored.strip());
    }

    private UpsertObservationResult upsertObservedJobLocked(LiepinEntity incoming, String sourceKeyword, boolean markBaseline) {
        if (incoming == null || incoming.getJobId() == null) return null;
        LocalDateTime now = LocalDateTime.now();
        LiepinEntity existing = findObservedJobByKey(incoming);

        if (existing == null) {
            Long originalJobId = incoming.getJobId();
            incoming.setFirstSeenAt(now);
            incoming.setLastSeenAt(now);
            incoming.setSeenCount(1);
            incoming.setObservationStatus("ACTIVE");
            incoming.setUserIgnored(0);
            incoming.setUserArchived(0);
            incoming.setIsBaseline(markBaseline ? 1 : 0);
            incoming.setSourceType(CanonicalJob.normalizeSourceType(incoming.getSourceType()));
            if (incoming.getIsPlatformFavorite() == null) {
                incoming.setIsPlatformFavorite(0);
            }
            if (nonBlank(incoming.getHrActiveStatus()) && incoming.getHrStatusObservedAt() == null) {
                incoming.setHrStatusObservedAt(now);
            }
            if ("已投递".equals(incoming.getDeliveryStatus())) {
                incoming.setDelivered(1);
                if (incoming.getDeliveredAt() == null) {
                    incoming.setDeliveredAtUnknown(1);
                }
            }
            if (incoming.getDelivered() == null) incoming.setDelivered(0);
            if (incoming.getDeliveryStatus() == null || incoming.getDeliveryStatus().isBlank()) {
                incoming.setDeliveryStatus(Integer.valueOf(1).equals(incoming.getDelivered()) ? "已投递" : "未投递");
            }
            if (sourceKeyword != null && !sourceKeyword.isBlank()) {
                incoming.setSearchKeywords(mergeSearchKeywords(null, sourceKeyword));
            }
            incoming.setCreateTime(now);
            incoming.setUpdateTime(now);
            liepinMapper.insert(incoming);
            incoming.setJobId(originalJobId);
            return new UpsertObservationResult(incoming, true, false);
        }

        LiepinEntity update = new LiepinEntity();
        update.setJobId(existing.getJobId());
        update.setLastSeenAt(now);
        update.setSeenCount((existing.getSeenCount() != null ? existing.getSeenCount() : 1) + 1);
        if (existing.getFirstSeenAt() == null) {
            update.setFirstSeenAt(existing.getCreateTime() != null ? existing.getCreateTime() : now);
        }
        if (sourceKeyword != null && !sourceKeyword.isBlank()) {
            update.setSearchKeywords(mergeSearchKeywords(existing.getSearchKeywords(), sourceKeyword));
            if (CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED.equals(existing.getSourceType())) {
                update.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
            }
        }
        if (nonBlank(incoming.getTrackIdsJson())) {
            update.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJsonList(
                    existing.getTrackIdsJson(), incoming.getTrackIdsJson()));
        }
        if (nonBlank(incoming.getSourceExpectId()) && !nonBlank(existing.getSourceExpectId())) {
            update.setSourceExpectId(incoming.getSourceExpectId().trim());
        }
        if (nonBlank(incoming.getSourceExpectLabel()) && !nonBlank(existing.getSourceExpectLabel())) {
            update.setSourceExpectLabel(incoming.getSourceExpectLabel().trim());
        }
        String curObs = existing.getObservationStatus() != null ? existing.getObservationStatus().trim() : "";
        boolean staleFolded = Integer.valueOf(BossService.ARCHIVE_STALE_FOLDED).equals(existing.getUserArchived());
        if (!Integer.valueOf(1).equals(existing.getUserIgnored())
                && !Integer.valueOf(BossService.ARCHIVE_MANUAL_CLOSED).equals(existing.getUserArchived())
                && !"CLOSED_CONFIRMED".equalsIgnoreCase(curObs)) {
            update.setObservationStatus("ACTIVE");
            if (staleFolded) {
                update.setUserArchived(BossService.ARCHIVE_NONE);
            }
        }

        if (nonBlank(incoming.getJobTitle())) update.setJobTitle(incoming.getJobTitle().trim());
        if (nonBlank(incoming.getJobLink()) && !nonBlank(existing.getJobLink())) update.setJobLink(incoming.getJobLink().trim());
        if (nonBlank(incoming.getJobSalaryText())) update.setJobSalaryText(incoming.getJobSalaryText().trim());
        if (nonBlank(incoming.getJobArea())) update.setJobArea(incoming.getJobArea().trim());
        if (nonBlank(incoming.getJobEduReq())) update.setJobEduReq(incoming.getJobEduReq().trim());
        if (nonBlank(incoming.getJobExpReq())) update.setJobExpReq(incoming.getJobExpReq().trim());
        if (nonBlank(incoming.getJobPublishTime())) update.setJobPublishTime(incoming.getJobPublishTime().trim());
        if (incoming.getCompId() != null && existing.getCompId() == null) update.setCompId(incoming.getCompId());
        if (nonBlank(incoming.getCompName()) && !nonBlank(existing.getCompName())) update.setCompName(incoming.getCompName().trim());
        if (nonBlank(incoming.getCompIndustry()) && !nonBlank(existing.getCompIndustry())) update.setCompIndustry(incoming.getCompIndustry().trim());
        if (nonBlank(incoming.getCompScale()) && !nonBlank(existing.getCompScale())) update.setCompScale(incoming.getCompScale().trim());
        if (nonBlank(incoming.getFinancingStage()) && !nonBlank(existing.getFinancingStage())) update.setFinancingStage(incoming.getFinancingStage().trim());
        if (nonBlank(incoming.getHrId()) && !nonBlank(existing.getHrId())) update.setHrId(incoming.getHrId().trim());
        if (nonBlank(incoming.getHrName()) && !nonBlank(existing.getHrName())) update.setHrName(incoming.getHrName().trim());
        if (nonBlank(incoming.getHrTitle()) && !nonBlank(existing.getHrTitle())) update.setHrTitle(incoming.getHrTitle().trim());
        if (nonBlank(incoming.getHrImId()) && !nonBlank(existing.getHrImId())) update.setHrImId(incoming.getHrImId().trim());
        if (nonBlank(incoming.getHrActiveStatus())) {
            update.setHrActiveStatus(incoming.getHrActiveStatus().trim());
            update.setHrStatusObservedAt(now);
        }
        if (nonBlank(incoming.getBusinessDistrict()) && !nonBlank(existing.getBusinessDistrict())) {
            update.setBusinessDistrict(incoming.getBusinessDistrict().trim());
        }
        if (nonBlank(incoming.getJobLabels())) {
            update.setJobLabels(JobLabels.mergeJson(existing.getJobLabels(), incoming.getJobLabels()));
        }
        if ("已投递".equals(incoming.getDeliveryStatus())
                && !"已投递".equals(existing.getDeliveryStatus())
                && !Integer.valueOf(1).equals(existing.getDelivered())) {
            update.setDelivered(1);
            update.setDeliveryStatus("已投递");
            if (existing.getDeliveredAt() == null) {
                update.setDeliveredAtUnknown(1);
            }
        }
        // 监控复扫仅刷新观测字段与缺失补全，严禁修改 update_time
        liepinMapper.updateById(update);

        LiepinEntity refreshed = liepinMapper.selectById(existing.getJobId());
        LiepinEntity effectiveAfter = refreshed != null ? refreshed : existing;
        boolean anyChanged = false;
        if (jobChangeLogService != null) {
            try {
                var beforeView = LiepinPlatformJobAdapter.toCanonical(existing).toScoringView();
                var afterView = LiepinPlatformJobAdapter.toCanonical(effectiveAfter).toScoringView();
                var changes = jobChangeLogService.detectAndRecordChanges(ScoringModels.PLATFORM_LIEPIN, beforeView, afterView, now);
                if (!changes.isEmpty()) anyChanged = true;
            } catch (Exception ex) {
                log.debug("记录猎聘复扫异动失败: {}", ex.getMessage());
            }
        }
        return new UpsertObservationResult(effectiveAfter, false, anyChanged);
    }

    public void updateDetailFields(
            Long jobId,
            String jobDescription,
            String companyAddress,
            String introduce,
            String jobLabels
    ) {
        updateDetailFields(jobId, jobDescription, companyAddress, introduce, jobLabels, null, null, null);
    }

    public void updateDetailFields(
            Long jobId,
            String jobDescription,
            String companyAddress,
            String introduce,
            String jobLabels,
            String compIndustry,
            String compScale,
            String financingStage
    ) {
        if (jobId == null || liepinMapper == null) return;
        LocalDateTime now = LocalDateTime.now();
        LiepinEntity existing = liepinMapper.selectById(jobId);
        LiepinEntity upd = new LiepinEntity();
        upd.setJobId(jobId);
        boolean hasDetailPayload = false;
        if (nonBlank(jobDescription)) { upd.setJobDescription(jobDescription.trim()); hasDetailPayload = true; }
        if (nonBlank(companyAddress)) { upd.setCompanyAddress(companyAddress.trim()); hasDetailPayload = true; }
        if (nonBlank(introduce)) { upd.setIntroduce(introduce.trim()); hasDetailPayload = true; }
        if (nonBlank(jobLabels)) {
            String merged = JobLabels.mergeJson(existing != null ? existing.getJobLabels() : null, jobLabels);
            if (nonBlank(merged)) { upd.setJobLabels(merged); hasDetailPayload = true; }
        }
        if (nonBlank(compIndustry) && (existing == null || !nonBlank(existing.getCompIndustry()))) {
            upd.setCompIndustry(compIndustry.trim());
            hasDetailPayload = true;
        }
        if (nonBlank(compScale) && (existing == null || !nonBlank(existing.getCompScale()))) {
            upd.setCompScale(compScale.trim());
            hasDetailPayload = true;
        }
        if (nonBlank(financingStage) && (existing == null || !nonBlank(existing.getFinancingStage())
                || "融资未公开".equals(existing.getFinancingStage().trim()))) {
            upd.setFinancingStage(financingStage.trim());
            hasDetailPayload = true;
        }
        upd.setLastDetailFetchedAt(now);
        if (hasDetailPayload) {
            upd.setLastVerifiedActiveAt(now);
            if (existing != null && BossService.OBS_UNSEEN_RECENTLY.equalsIgnoreCase(existing.getObservationStatus())) {
                upd.setObservationStatus(BossService.OBS_ACTIVE);
            }
        }
        // 详情补抓仅更新内容与观测时间，不修改 update_time
        liepinMapper.updateById(upd);

        if (jobChangeLogService != null && existing != null && nonBlank(existing.getJobDescription()) && nonBlank(jobDescription)) {
            try {
                LiepinEntity after = liepinMapper.selectById(jobId);
                if (after != null) {
                    var beforeView = LiepinPlatformJobAdapter.toCanonical(existing).toScoringView();
                    var afterView = LiepinPlatformJobAdapter.toCanonical(after).toScoringView();
                    jobChangeLogService.detectAndRecordChanges(ScoringModels.PLATFORM_LIEPIN, beforeView, afterView, now);
                }
            } catch (Exception ex) {
                log.debug("记录猎聘详情复扫 JD 异动失败: {}", ex.getMessage());
            }
        }
    }

    public void touchDetailAttempted(Long jobId) {
        if (jobId == null || liepinMapper == null) return;
        LocalDateTime now = LocalDateTime.now();
        LiepinEntity upd = new LiepinEntity();
        upd.setJobId(jobId);
        upd.setLastDetailFetchedAt(now);
        liepinMapper.updateById(upd);
    }

    public List<LiepinEntity> listAllLiepinJobs() {
        if (liepinMapper == null) return Collections.emptyList();
        List<LiepinEntity> rows = liepinMapper.selectList(null);
        return rows != null ? rows : Collections.emptyList();
    }

    public void insertLiepinJob(LiepinEntity entity) {
        if (liepinMapper == null || entity == null || entity.getJobId() == null) return;
        Long originalJobId = entity.getJobId();
        LocalDateTime now = LocalDateTime.now();
        if (entity.getFirstSeenAt() == null) entity.setFirstSeenAt(now);
        if (entity.getLastSeenAt() == null) entity.setLastSeenAt(now);
        if (entity.getSeenCount() == null) entity.setSeenCount(1);
        if (entity.getUserIgnored() == null) entity.setUserIgnored(0);
        if (entity.getUserArchived() == null) entity.setUserArchived(0);
        if (entity.getIsBaseline() == null) entity.setIsBaseline(0);
        if (entity.getDelivered() == null) entity.setDelivered(0);
        if (entity.getDeliveryStatus() == null || entity.getDeliveryStatus().isBlank()) {
            entity.setDeliveryStatus("未投递");
        }
        if (entity.getSourceType() == null || entity.getSourceType().isBlank()) {
            entity.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        }
        if (entity.getIsPlatformFavorite() == null) entity.setIsPlatformFavorite(0);
        if (entity.getCreateTime() == null) entity.setCreateTime(now);
        if (entity.getUpdateTime() == null) entity.setUpdateTime(now);
        liepinMapper.insert(entity);
        entity.setJobId(originalJobId);
    }

    /** 标记或取消猎聘平台收藏状态（绝不修改 update_time 与投递状态）。 */
    public void markLiepinJobFavorite(Long jobId, boolean favorite) {
        if (liepinMapper == null || jobId == null) return;
        liepinMapper.update(null, new UpdateWrapper<LiepinEntity>()
                .eq("job_id", jobId)
                .set("is_platform_favorite", favorite ? 1 : 0));
    }

    /** 标记猎聘收藏/同步岗位已在平台关闭停招（绝不修改 update_time 与投递状态，首次转闭同步记 CLOSED 异动）。 */
    public boolean markLiepinJobClosedWithoutTouchingUpdatedAt(Long jobId) {
        if (liepinMapper == null || jobId == null) return false;
        LiepinEntity existing = liepinMapper.selectById(jobId);
        boolean wasOpen = existing != null
                && !BossService.OBS_CLOSED_CONFIRMED.equals(existing.getObservationStatus())
                && !BossService.isClosedRecruitmentStatus(existing.getRecruitmentStatus());
        boolean updated = liepinMapper.update(null, new UpdateWrapper<LiepinEntity>()
                .eq("job_id", jobId)
                .set("observation_status", BossService.OBS_CLOSED_CONFIRMED)
                .set("recruitment_status", "已关闭")
                .setSql("user_archived = CASE WHEN COALESCE(user_archived, 0) = 2 THEN 0 ELSE COALESCE(user_archived, 0) END")
                .setSql("closed_at = COALESCE(closed_at, {0})", LocalDateTime.now().toString())) > 0;
        if (updated && wasOpen && jobChangeLogService != null) {
            try {
                var canonical = LiepinPlatformJobAdapter.toCanonical(existing);
                if (canonical != null) {
                    String oldRec = (existing.getRecruitmentStatus() != null && !existing.getRecruitmentStatus().isBlank())
                            ? existing.getRecruitmentStatus().trim() : "招聘中";
                    jobChangeLogService.recordManualLifecycleChange(
                            ScoringModels.PLATFORM_LIEPIN,
                            canonical.toScoringView(),
                            JobChangeLogService.TYPE_CLOSED,
                            oldRec,
                            "已关闭",
                            "详情核验确认该猎聘岗位已暂停或停止招聘"
                    );
                }
            } catch (Exception e) {
                log.debug("记录猎聘停招异动失败（忽略）(jobId={}): {}", jobId, e.getMessage());
            }
        }
        return updated;
    }

    public void reopenLiepinJobWithoutTouchingUpdatedAt(Long jobId) {
        if (liepinMapper == null || jobId == null) return;
        liepinMapper.update(null, new UpdateWrapper<LiepinEntity>()
                .eq("job_id", jobId)
                .eq("observation_status", BossService.OBS_CLOSED_CONFIRMED)
                .set("observation_status", BossService.OBS_ACTIVE)
                .set("recruitment_status", "在招")
                .set("closed_at", null));
    }

    public void replaceExpectationSourceId(String derivedId, String platformId) {
        if (liepinMapper == null) return;
        liepinMapper.update(null, new UpdateWrapper<LiepinEntity>()
                .eq("source_expect_id", derivedId).set("source_expect_id", platformId));
    }

    /** 迁移某条猎聘自选期望已采岗位的轨道归属（绝不修改 update_time）。 */
    public int reassignExpectationJobsTrack(String expectId, Long oldTrackId, Long newTrackId) {
        if (liepinMapper == null || expectId == null || expectId.isBlank() || newTrackId == null) return 0;
        String newJson = "[" + newTrackId + "]";
        UpdateWrapper<LiepinEntity> uw = new UpdateWrapper<LiepinEntity>()
                .eq("source_expect_id", expectId.trim())
                .set("track_ids_json", newJson);
        if (oldTrackId == null) {
            uw.and(w -> w.isNull("track_ids_json").or().eq("track_ids_json", "").or().eq("track_ids_json", "[]"));
        } else {
            String oldJson = "[" + oldTrackId + "]";
            uw.and(w -> w.isNull("track_ids_json").or().eq("track_ids_json", "")
                    .or().eq("track_ids_json", "[]").or().eq("track_ids_json", oldJson));
        }
        return liepinMapper.update(null, uw);
    }

    /** 仅当猎聘老岗缺失来源期望标签时补充记录（绝不覆盖 source_type，绝不修改 update_time）。 */
    public void backfillLiepinJobSourceExpectIfMissing(Long jobId, String expectId, String expectLabel) {
        if (liepinMapper == null || jobId == null) return;
        LiepinEntity existing = liepinMapper.selectById(jobId);
        if (existing == null) return;
        LiepinEntity upd = new LiepinEntity();
        upd.setJobId(jobId);
        boolean changed = false;
        if (nonBlank(expectId) && !nonBlank(existing.getSourceExpectId())) {
            upd.setSourceExpectId(expectId.trim());
            changed = true;
        }
        if (nonBlank(expectLabel) && !nonBlank(existing.getSourceExpectLabel())) {
            upd.setSourceExpectLabel(expectLabel.trim());
            changed = true;
        }
        if (changed) liepinMapper.updateById(upd);
    }

    /** 猎聘收藏补抓缺失详情：只补齐空缺字段，绝不覆盖已有正文、绝不修改 update_time 与投递状态。 */
    public void fillMissingFavoriteJobDetail(Long jobId, PlatformCommFetcher.FetchedJobDetail detail) {
        if (liepinMapper == null || jobId == null || detail == null) return;
        LiepinEntity existing = liepinMapper.selectById(jobId);
        if (existing == null) return;
        LocalDateTime now = LocalDateTime.now();
        LiepinEntity upd = new LiepinEntity();
        upd.setJobId(jobId);
        boolean changed = false;
        if (nonBlank(detail.jobDescription()) && !nonBlank(existing.getJobDescription())) {
            upd.setJobDescription(detail.jobDescription().trim());
            upd.setLastDetailFetchedAt(now);
            changed = true;
        }
        if (nonBlank(detail.jobName()) && (!nonBlank(existing.getJobTitle()) || "猎聘收藏岗位".equals(existing.getJobTitle()))) {
            upd.setJobTitle(detail.jobName().trim());
            changed = true;
        }
        if (nonBlank(detail.companyName()) && (!nonBlank(existing.getCompName()) || "未知公司".equals(existing.getCompName()))) {
            upd.setCompName(detail.companyName().trim());
            changed = true;
        }
        if (nonBlank(detail.salary()) && !nonBlank(existing.getJobSalaryText())) { upd.setJobSalaryText(detail.salary().trim()); changed = true; }
        if (nonBlank(detail.location()) && !nonBlank(existing.getJobArea())) { upd.setJobArea(detail.location().trim()); changed = true; }
        if (nonBlank(detail.experience()) && !nonBlank(existing.getJobExpReq())) { upd.setJobExpReq(detail.experience().trim()); changed = true; }
        if (nonBlank(detail.degree()) && !nonBlank(existing.getJobEduReq())) { upd.setJobEduReq(detail.degree().trim()); changed = true; }
        if (nonBlank(detail.industry()) && !nonBlank(existing.getCompIndustry())) { upd.setCompIndustry(detail.industry().trim()); changed = true; }
        if (nonBlank(detail.companyScale()) && !nonBlank(existing.getCompScale())) { upd.setCompScale(detail.companyScale().trim()); changed = true; }
        if (nonBlank(detail.financingStage()) && !nonBlank(existing.getFinancingStage())) { upd.setFinancingStage(detail.financingStage().trim()); changed = true; }
        if (nonBlank(detail.companyAddress()) && !nonBlank(existing.getCompanyAddress())) { upd.setCompanyAddress(detail.companyAddress().trim()); changed = true; }
        if (nonBlank(detail.hrName()) && !nonBlank(existing.getHrName())) { upd.setHrName(detail.hrName().trim()); changed = true; }
        if (nonBlank(detail.hrPosition()) && !nonBlank(existing.getHrTitle())) { upd.setHrTitle(detail.hrPosition().trim()); changed = true; }
        if (nonBlank(detail.hrActiveStatus()) && !nonBlank(existing.getHrActiveStatus())) {
            upd.setHrActiveStatus(detail.hrActiveStatus().trim());
            if (existing.getHrStatusObservedAt() == null) upd.setHrStatusObservedAt(now);
            changed = true;
        }
        if (nonBlank(detail.jobLabels()) && !nonBlank(existing.getJobLabels())) {
            upd.setJobLabels(JobLabels.mergeJson(existing.getJobLabels(), detail.jobLabels()));
            changed = true;
        }
        if (changed) liepinMapper.updateById(upd);
    }

    /**
     * 标记岗位为今日已投递（delivered=1, delivery_status='已投递', delivered_at=now）
     */
    public void markDelivered(Long jobId) {
        if (jobId == null) return;
        try {
            LiepinEntity existing = liepinMapper.selectById(jobId);
            if (existing != null) {
                LocalDateTime now = LocalDateTime.now();
                LiepinEntity update = new LiepinEntity();
                update.setJobId(jobId);
                update.setDelivered(1);
                update.setDeliveryStatus("已投递");
                update.setDeliveredAt(now);
                update.setDeliveredAtUnknown(0);
                update.setCreateTime(existing.getCreateTime());
                update.setUpdateTime(now);
                liepinMapper.updateById(update);
            }
        } catch (Exception e) {
            log.warn("更新猎聘投递状态失败 job_id={}: {}", jobId, e.getMessage());
        }
    }

    /**
     * 同步官网已处于「继续聊/已沟通」的历史沟通状态，不写入今天的 delivered_at，避免白占今日新沟通额度。
     */
    public void syncAlreadyDelivered(Long jobId) {
        if (jobId == null) return;
        try {
            LiepinEntity existing = liepinMapper.selectById(jobId);
            if (existing != null) {
                LiepinEntity update = new LiepinEntity();
                update.setJobId(jobId);
                update.setDelivered(1);
                update.setDeliveryStatus("已投递");
                if (existing.getDeliveredAt() == null) update.setDeliveredAtUnknown(1);
                update.setCreateTime(existing.getCreateTime());
                update.setUpdateTime(LocalDateTime.now());
                liepinMapper.updateById(update);
            }
        } catch (Exception e) {
            log.warn("同步猎聘已有沟通状态失败 job_id={}: {}", jobId, e.getMessage());
        }
    }

    private static String mergeSearchKeywords(String existing, String keyword) {
        if (keyword == null || keyword.isBlank()) return existing;
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (existing != null && !existing.isBlank()) {
            for (String part : existing.split("[,，]")) {
                String clean = part.trim();
                if (!clean.isEmpty()) set.add(clean);
            }
        }
        set.add(keyword.trim());
        return String.join(",", set);
    }

    private static boolean nonBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    /**
     * 批量插入岗位快照（仅不存在时），减少单次网络响应后的数据库操作时间
     */
    public void insertSnapshotsIfNotExistsBatch(java.util.List<LiepinEntity> entities) {
        if (entities == null || entities.isEmpty()) return;

        // 收集待处理的 jobId
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (LiepinEntity e : entities) {
            if (e != null && e.getJobId() != null) ids.add(e.getJobId());
        }
        if (ids.isEmpty()) return;

        // 批量查询已存在的记录
        java.util.List<Long> idList = new java.util.ArrayList<>(ids);
        java.util.List<LiepinEntity> existing = liepinMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<LiepinEntity>()
                        .in("job_id", idList)
        );
        java.util.Set<Long> existingIds = new java.util.HashSet<>();
        if (existing != null) {
            for (LiepinEntity e : existing) {
                if (e != null && e.getJobId() != null) existingIds.add(e.getJobId());
            }
        }

        // 过滤出需要插入的记录
        java.util.List<LiepinEntity> toInsert = new java.util.ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (LiepinEntity e : entities) {
            if (e == null || e.getJobId() == null) continue;
            if (existingIds.contains(e.getJobId())) continue;
            if (e.getCreateTime() == null) e.setCreateTime(now);
            e.setUpdateTime(now);
            if (e.getDelivered() == null) e.setDelivered(0);
            toInsert.add(e);
        }
        if (toInsert.isEmpty()) return;

        // 使用JDBC批量插入以提升性能
        String sql = "INSERT INTO liepin_data (" +
                "job_id, job_title, job_link, job_salary_text, job_area, job_edu_req, job_exp_req, job_publish_time, " +
                "comp_id, comp_name, comp_industry, comp_scale, " +
                "hr_id, hr_name, hr_title, hr_im_id, delivered, create_time, update_time) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            conn.setAutoCommit(false);
            for (LiepinEntity e : toInsert) {
                // 1 job_id
                if (e.getJobId() == null) ps.setNull(1, Types.BIGINT); else ps.setLong(1, e.getJobId());
                // 2 job_title
                if (e.getJobTitle() == null) ps.setNull(2, Types.VARCHAR); else ps.setString(2, e.getJobTitle());
                // 3 job_link
                if (e.getJobLink() == null) ps.setNull(3, Types.VARCHAR); else ps.setString(3, e.getJobLink());
                // 4 job_salary_text
                if (e.getJobSalaryText() == null) ps.setNull(4, Types.VARCHAR); else ps.setString(4, e.getJobSalaryText());
                // 5 job_area
                if (e.getJobArea() == null) ps.setNull(5, Types.VARCHAR); else ps.setString(5, e.getJobArea());
                // 6 job_edu_req
                if (e.getJobEduReq() == null) ps.setNull(6, Types.VARCHAR); else ps.setString(6, e.getJobEduReq());
                // 7 job_exp_req
                if (e.getJobExpReq() == null) ps.setNull(7, Types.VARCHAR); else ps.setString(7, e.getJobExpReq());
                // 8 job_publish_time
                if (e.getJobPublishTime() == null) ps.setNull(8, Types.VARCHAR); else ps.setString(8, e.getJobPublishTime());
                // 9 comp_id
                if (e.getCompId() == null) ps.setNull(9, Types.BIGINT); else ps.setLong(9, e.getCompId());
                // 10 comp_name
                if (e.getCompName() == null) ps.setNull(10, Types.VARCHAR); else ps.setString(10, e.getCompName());
                // 11 comp_industry
                if (e.getCompIndustry() == null) ps.setNull(11, Types.VARCHAR); else ps.setString(11, e.getCompIndustry());
                // 12 comp_scale
                if (e.getCompScale() == null) ps.setNull(12, Types.VARCHAR); else ps.setString(12, e.getCompScale());
                // 13 hr_id
                if (e.getHrId() == null) ps.setNull(13, Types.VARCHAR); else ps.setString(13, e.getHrId());
                // 14 hr_name
                if (e.getHrName() == null) ps.setNull(14, Types.VARCHAR); else ps.setString(14, e.getHrName());
                // 15 hr_title
                if (e.getHrTitle() == null) ps.setNull(15, Types.VARCHAR); else ps.setString(15, e.getHrTitle());
                // 16 hr_im_id
                if (e.getHrImId() == null) ps.setNull(16, Types.VARCHAR); else ps.setString(16, e.getHrImId());
                // 17 delivered
                if (e.getDelivered() == null) ps.setNull(17, Types.INTEGER); else ps.setInt(17, e.getDelivered());
                // 18 create_time
                if (e.getCreateTime() == null) ps.setNull(18, Types.TIMESTAMP); else ps.setTimestamp(18, Timestamp.valueOf(e.getCreateTime()));
                // 19 update_time
                if (e.getUpdateTime() == null) ps.setNull(19, Types.TIMESTAMP); else ps.setTimestamp(19, Timestamp.valueOf(e.getUpdateTime()));

                ps.addBatch();
            }
            ps.executeBatch();
            conn.commit();
        } catch (Exception e) {
            log.warn("批量插入猎聘岗位快照失败: {}", e.getMessage());
        }
    }

    // ==================== Config相关方法 ====================

    /**
     * 获取第一条配置记录（通常只有一条）
     */
    public LiepinConfigEntity getFirstConfig() {
        QueryWrapper<LiepinConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.orderByAsc("id");
        wrapper.last("LIMIT 1");
        return liepinConfigMapper.selectOne(wrapper);
    }

    /**
     * 从专表构建 LiepinConfig（默认纯采集模式 autoDeliver=false）
     */
    public LiepinConfig loadLiepinConfig() {
        LiepinConfigEntity entity = getFirstConfig();
        LiepinConfig config = new LiepinConfig();
        if (entity == null) {
            config.setKeywords(new ArrayList<>());
            config.setCityCode("");
            config.setSalary("");
            config.setAutoDeliver(Boolean.FALSE);
            config.setMonitorEnabled(Boolean.FALSE);
            return config;
        }

        // 关键词解析：支持 JSON 数组 / 逗号 / 中文逗号
        List<String> keywords = new ArrayList<>();
        if (entity.getKeywords() != null && !entity.getKeywords().isBlank()) {
            String raw = entity.getKeywords().trim().replace('，', ',');
            if (raw.startsWith("[") && raw.endsWith("]")) {
                raw = raw.substring(1, raw.length() - 1);
            }
            for (String s : raw.split(",")) {
                String t = s.trim();
                if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
                    t = t.substring(1, t.length() - 1).trim();
                }
                if (!t.isEmpty()) keywords.add(t);
            }
        }
        config.setKeywords(com.zeqi.application.scoring.service.PreferenceProfileService
                .splitAndCleanTagList(keywords));

        // 城市编码：支持中文名、去除“市”后缀、直接填编码，空或“不限”视为全国
        String cityCode = "";
        String rawCity = entity.getCity() != null ? entity.getCity().trim() : "";
        if (!rawCity.isEmpty() && !"不限".equals(rawCity) && !"全国".equals(rawCity)) {
            String codeByName = getCodeByTypeAndName("city", rawCity);
            if ((codeByName == null || codeByName.isEmpty()) && rawCity.endsWith("市") && rawCity.length() > 1) {
                codeByName = getCodeByTypeAndName("city", rawCity.substring(0, rawCity.length() - 1));
            }
            if (codeByName != null && !codeByName.isEmpty()) {
                cityCode = codeByName;
            } else if (rawCity.chars().allMatch(Character::isDigit)) {
                cityCode = rawCity;
            } else {
                log.warn("猎聘配置中的城市 {} 未在 liepin_option 中找到，回退为不限", rawCity);
            }
        }
        config.setCityCode(cityCode);

        String salaryCode = entity.getSalaryCode() != null ? entity.getSalaryCode().trim() : "";
        if (salaryCode.isEmpty() || "不限".equals(salaryCode)) {
            config.setSalary("");
        } else {
            String codeByName = getCodeByTypeAndName("salary", salaryCode);
            config.setSalary((codeByName != null && !codeByName.isEmpty()) ? codeByName : salaryCode);
        }

        // Phase 5：默认安全纯采集模式（auto_deliver == 1 才允许自动聊一聊）
        config.setAutoDeliver(Integer.valueOf(1).equals(entity.getAutoDeliver()));
        config.setMonitorEnabled(Integer.valueOf(1).equals(entity.getMonitorEnabled()));
        config.setMonitorIntervalMinutes(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorIntervalMinutes(entity.getMonitorIntervalMinutes()));
        config.setMonitorActiveHours(nonBlankOr(entity.getMonitorActiveHours(), LiepinConfig.DEFAULT_MONITOR_ACTIVE_HOURS));
        config.setMonitorMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(entity.getMonitorMaxScan()));
        config.setFullMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(entity.getFullMaxScan()));
        int safeDailyDetail = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(entity.getMonitorDailyDetailLimit(), true);
        config.setMonitorDailyDetailLimit(safeDailyDetail);
        config.setMonitorDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                entity.getMonitorDetailClickLimit(), true, safeDailyDetail));
        config.setFullDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                entity.getFullDetailClickLimit(), true, safeDailyDetail));
        config.setFullRefreshExisting(Integer.valueOf(1).equals(entity.getFullRefreshExisting()));
        config.setMonitorDetailCooldownHours(com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(entity.getMonitorDetailCooldownHours()));
        config.setMonitorRescanGrades(parseRescanGrades(entity.getMonitorRescanGrades()));
        config.setDailyDeliverLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDeliverLimit(entity.getDailyDeliverLimit()));
        config.setEnableExpectFeed(Integer.valueOf(1).equals(entity.getEnableExpectFeed()));
        config.setEnableKeywordSearch(!Integer.valueOf(0).equals(entity.getEnableKeywordSearch()));
        int safePendingLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(entity.getPendingQueueLimit());
        config.setPendingQueueLimit(safePendingLimit);
        config.setPendingQueueResumeLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueResumeLimit(
                entity.getPendingQueueResumeLimit(), safePendingLimit));
        return config;
    }

    private static int positiveOr(Integer v, int fallback, int min) {
        return (v == null || v < min) ? fallback : v;
    }

    private static int nonNegativeOr(Integer v, int fallback) {
        return (v == null || v < 0) ? fallback : v;
    }

    private static String nonBlankOr(String v, String fallback) {
        return (v == null || v.trim().isEmpty()) ? fallback : v.trim();
    }

    private static List<String> parseRescanGrades(String raw) {
        if (raw == null) return List.of("S", "A");
        String s = raw.trim();
        if (s.isEmpty() || "NONE".equalsIgnoreCase(s)) return Collections.emptyList();
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        List<String> valid = List.of("S", "A", "B", "C", "D");
        Set<String> parsed = Arrays.stream(s.split("[,，、;；\\s]+"))
                .map(t -> t.replace("\"", "").replace("'", "").trim().toUpperCase(Locale.ROOT))
                .filter(valid::contains)
                .collect(Collectors.toSet());
        if (parsed.isEmpty()) return List.of("S", "A");
        return valid.stream().filter(parsed::contains).toList();
    }

    /**
     * 更新配置
     */
    public LiepinConfigEntity updateConfig(LiepinConfigEntity config) {
        sanitizeLiepinCollectionLimits(config);
        config.setUpdatedAt(LocalDateTime.now());
        liepinConfigMapper.updateById(config);
        return liepinMapper != null && config.getId() != null
                ? liepinConfigMapper.selectById(config.getId()) : config;
    }

    /**
     * 保存或更新第一条配置（选择性更新全部 P5 监控与安全开关字段，统一强制硬上限裁剪）
     */
    public LiepinConfigEntity saveOrUpdateFirstSelective(LiepinConfigEntity config) {
        LiepinConfigEntity existing = getFirstConfig();
        LocalDateTime now = LocalDateTime.now();
        if (existing == null) {
            if (config.getAutoDeliver() == null) config.setAutoDeliver(0);
            if (config.getMonitorEnabled() == null) config.setMonitorEnabled(0);
            if (config.getMonitorActiveHours() == null || config.getMonitorActiveHours().isBlank()) config.setMonitorActiveHours(LiepinConfig.DEFAULT_MONITOR_ACTIVE_HOURS);
            if (config.getMonitorRescanGrades() == null || config.getMonitorRescanGrades().isBlank()) config.setMonitorRescanGrades("S,A");
            sanitizeLiepinCollectionLimits(config);
            config.setCreatedAt(now);
            config.setUpdatedAt(now);
            liepinConfigMapper.insert(config);
            return getFirstConfig();
        }
        if (config.getKeywords() != null) existing.setKeywords(config.getKeywords());
        if (config.getCity() != null) existing.setCity(config.getCity());
        if (config.getSalaryCode() != null) existing.setSalaryCode(config.getSalaryCode());
        if (config.getAutoDeliver() != null) existing.setAutoDeliver(config.getAutoDeliver());
        if (config.getMonitorEnabled() != null) existing.setMonitorEnabled(config.getMonitorEnabled());
        if (config.getMonitorIntervalMinutes() != null) existing.setMonitorIntervalMinutes(config.getMonitorIntervalMinutes());
        if (config.getMonitorActiveHours() != null) existing.setMonitorActiveHours(config.getMonitorActiveHours());
        if (config.getMonitorMaxScan() != null) existing.setMonitorMaxScan(config.getMonitorMaxScan());
        if (config.getFullMaxScan() != null) existing.setFullMaxScan(config.getFullMaxScan());
        if (config.getMonitorDetailClickLimit() != null) existing.setMonitorDetailClickLimit(config.getMonitorDetailClickLimit());
        if (config.getFullDetailClickLimit() != null) existing.setFullDetailClickLimit(config.getFullDetailClickLimit());
        if (config.getFullRefreshExisting() != null) existing.setFullRefreshExisting(config.getFullRefreshExisting());
        if (config.getMonitorDailyDetailLimit() != null) existing.setMonitorDailyDetailLimit(config.getMonitorDailyDetailLimit());
        if (config.getMonitorDetailCooldownHours() != null) existing.setMonitorDetailCooldownHours(config.getMonitorDetailCooldownHours());
        if (config.getMonitorRescanGrades() != null) existing.setMonitorRescanGrades(config.getMonitorRescanGrades());
        if (config.getDailyDeliverLimit() != null) existing.setDailyDeliverLimit(config.getDailyDeliverLimit());
        if (config.getManualBatchDeliverLimit() != null) existing.setManualBatchDeliverLimit(config.getManualBatchDeliverLimit());
        if (config.getEnableExpectFeed() != null) existing.setEnableExpectFeed(config.getEnableExpectFeed());
        if (config.getEnableKeywordSearch() != null) existing.setEnableKeywordSearch(config.getEnableKeywordSearch());
        if (config.getPendingQueueLimit() != null) existing.setPendingQueueLimit(config.getPendingQueueLimit());
        if (config.getPendingQueueResumeLimit() != null) existing.setPendingQueueResumeLimit(config.getPendingQueueResumeLimit());
        sanitizeLiepinCollectionLimits(existing);
        existing.setUpdatedAt(now);
        liepinConfigMapper.updateById(existing);
        return liepinConfigMapper.selectById(existing.getId());
    }

    public static void sanitizeLiepinCollectionLimits(LiepinConfigEntity target) {
        if (target == null) return;
        int safeDaily = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(target.getMonitorDailyDetailLimit(), true);
        target.setMonitorIntervalMinutes(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorIntervalMinutes(target.getMonitorIntervalMinutes()));
        target.setMonitorMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(target.getMonitorMaxScan()));
        target.setFullMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(target.getFullMaxScan()));
        target.setMonitorDailyDetailLimit(safeDaily);
        target.setMonitorDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                target.getMonitorDetailClickLimit(), true, safeDaily));
        target.setFullDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                target.getFullDetailClickLimit(), true, safeDaily));
        target.setFullRefreshExisting(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(target.getFullRefreshExisting()));
        target.setMonitorDetailCooldownHours(com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(target.getMonitorDetailCooldownHours()));
        target.setDailyDeliverLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDeliverLimit(target.getDailyDeliverLimit()));
        target.setManualBatchDeliverLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampManualBatchDeliverLimit(target.getManualBatchDeliverLimit()));
        target.setEnableExpectFeed(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(target.getEnableExpectFeed()));
        target.setEnableKeywordSearch(target.getEnableKeywordSearch() == null ? 1 : com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(target.getEnableKeywordSearch()));
        int safePendingLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(target.getPendingQueueLimit());
        target.setPendingQueueLimit(safePendingLimit);
        target.setPendingQueueResumeLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueResumeLimit(
                target.getPendingQueueResumeLimit(), safePendingLimit));
    }

    // ==================== Option相关方法 ====================

    /**
     * 根据类型获取选项列表
     */
    public List<LiepinOptionEntity> getOptionsByType(String type) {
        QueryWrapper<LiepinOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.orderByAsc("sort_order", "id");
        return liepinOptionMapper.selectList(wrapper);
    }

    /**
     * 根据类型和代码获取选项
     */
    public LiepinOptionEntity getOptionByTypeAndCode(String type, String code) {
        QueryWrapper<LiepinOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.eq("code", code);
        if ("city".equals(type)) wrapper.orderByAsc("id").last("LIMIT 1");
        return liepinOptionMapper.selectOne(wrapper);
    }

    /**
     * 根据类型和名称获取代码
     */
    public String getCodeByTypeAndName(String type, String name) {
        QueryWrapper<LiepinOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.eq("name", name);
        LiepinOptionEntity entity = liepinOptionMapper.selectOne(wrapper);
        return entity != null ? entity.getCode() : "";
    }

    /**
     * 根据类型和代码获取名称
     */
    public String getNameByTypeAndCode(String type, String code) {
        LiepinOptionEntity entity = getOptionByTypeAndCode(type, code);
        return entity != null ? entity.getName() : code;
    }

    /**
     * 规范化城市为名称
     * 如果传入的是代码，则查找对应的名称；否则直接返回
     */
    public String normalizeCityToName(String cityCodeOrName) {
        if (cityCodeOrName == null || cityCodeOrName.isEmpty()) {
            return "";
        }
        // 尝试作为代码查找
        LiepinOptionEntity entity = getOptionByTypeAndCode("city", cityCodeOrName);
        if (entity != null) {
            return entity.getName();
        }
        // 如果找不到，直接返回原值（可能是手动输入的城市名）
        return cityCodeOrName;
    }

    // ==================== 分析与列表（参考 BossService） ====================

    public static class SalaryInfo {
        public Integer minK;
        public Integer maxK;
        public Integer months;
        public Double medianK;
        public Long annualTotal;
    }

    /** 统一复用 P5 多平台薪资解析器 */
    public static SalaryInfo parseSalary(String salaryText) {
        BossService.SalaryInfo unified = BossService.parseSalary(salaryText);
        if (unified == null) return null;
        SalaryInfo info = new SalaryInfo();
        info.minK = unified.minK;
        info.maxK = unified.maxK;
        info.months = unified.months;
        info.medianK = unified.medianK;
        info.annualTotal = unified.annualTotal;
        return info;
    }

    public static class Kpi {
        public long total;
        public long delivered;
        public long pending;
        public long filtered; // 猎聘暂无，置0
        public long failed;   // 猎聘暂无，置0
        public Double avgMonthlyK; // 平均中位数K
    }

    public static class NameValue { public String name; public long value; public NameValue(){} public NameValue(String n,long v){name=n;value=v;} }
    public static class BucketValue { public String bucket; public long value; public BucketValue(){} public BucketValue(String b,long v){bucket=b;value=v;} }

    public static class Charts {
        public List<NameValue> byStatus;
        public List<NameValue> byCity;
        public List<NameValue> byIndustry;
        public List<NameValue> byCompany;
        public List<NameValue> byExperience;
        public List<NameValue> byDegree;
        public List<BucketValue> salaryBuckets;
        public List<NameValue> dailyTrend;
        public List<NameValue> hrActivity;
    }

    public static class StatsResponse {
        public Kpi kpi;
        public Charts charts;
    }

    public static class PagedResult {
        public List<LiepinEntity> items;
        public long total;
        public int page;
        public int size;
    }

    private String nullSafe(String s) { return (s == null || s.trim().isEmpty()) ? "未知" : s.trim(); }

    /**
     * 获取投递分析统计与图表数据（按筛选条件）
     */
    public StatsResponse getLiepinStats(
            List<String> statuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword
    ) {
        StatsResponse resp = new StatsResponse();
        resp.kpi = new Kpi();
        Charts charts = new Charts();
        charts.byStatus = new ArrayList<>();
        charts.byCity = new ArrayList<>();
        charts.byIndustry = new ArrayList<>();
        charts.byCompany = new ArrayList<>();
        charts.byExperience = new ArrayList<>();
        charts.byDegree = new ArrayList<>();
        charts.salaryBuckets = new ArrayList<>();
        charts.dailyTrend = new ArrayList<>();
        charts.hrActivity = new ArrayList<>();

        try {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<LiepinEntity> wrapper = new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<>();

            // 状态：已投递/未投递 -> delivered 1/0
            if (statuses != null && !statuses.isEmpty()) {
                Set<Integer> deliveredSet = new HashSet<>();
                for (String s : statuses) {
                    if (s != null) {
                        String t = s.trim();
                        if ("已投递".equals(t)) deliveredSet.add(1);
                        if ("未投递".equals(t)) deliveredSet.add(0);
                    }
                }
                if (!deliveredSet.isEmpty()) {
                    wrapper.in("delivered", deliveredSet);
                }
            }
            if (location != null && !location.trim().isEmpty()) wrapper.eq("job_area", location.trim());
            if (experience != null && !experience.trim().isEmpty()) wrapper.eq("job_exp_req", experience.trim());
            if (degree != null && !degree.trim().isEmpty()) wrapper.eq("job_edu_req", degree.trim());

            if (keyword != null && !keyword.trim().isEmpty()) {
                String kw = keyword.trim();
                wrapper.and(w -> w.like("comp_name", kw)
                        .or().like("job_title", kw)
                        .or().like("hr_name", kw));
            }

            wrapper.orderByDesc("create_time");
            List<LiepinEntity> all = liepinMapper.selectList(wrapper);

            // 薪资区间过滤（按中位数K）
            List<LiepinEntity> filtered = new ArrayList<>();
            double sumMedian = 0.0; long countMedian = 0;
            for (LiepinEntity e : all) {
                SalaryInfo info = parseSalary(e.getJobSalaryText());
                boolean passSalary;
                if (minK == null && maxK == null) passSalary = true;
                else {
                    if (info == null || info.medianK == null) passSalary = false;
                    else {
                        boolean ok = true;
                        if (minK != null) ok = ok && (info.medianK >= minK);
                        if (maxK != null) ok = ok && (info.medianK <= maxK);
                        passSalary = ok;
                    }
                }
                if (passSalary) {
                    filtered.add(e);
                    if (info != null && info.medianK != null) { sumMedian += info.medianK; countMedian++; }
                }
            }

            // KPI
            resp.kpi.total = filtered.size();
            resp.kpi.delivered = filtered.stream().filter(e -> Objects.equals(e.getDelivered(), 1)).count();
            resp.kpi.pending = filtered.stream().filter(e -> e.getDelivered() == null || Objects.equals(e.getDelivered(), 0)).count();
            resp.kpi.filtered = 0;
            resp.kpi.failed = 0;
            resp.kpi.avgMonthlyK = countMedian > 0 ? Math.round((sumMedian / countMedian) * 100.0) / 100.0 : null;

            // Charts 聚合
            Map<String, Long> byStatus = filtered.stream()
                    .collect(Collectors.groupingBy(e -> Objects.equals(e.getDelivered(), 1) ? "已投递" : "未投递", Collectors.counting()));
            byStatus.forEach((k, v) -> charts.byStatus.add(new NameValue(k, v)));

            Map<String, Long> byCity = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getJobArea()), Collectors.counting()));
            byCity.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(10)
                    .forEach(en -> charts.byCity.add(new NameValue(en.getKey(), en.getValue())));

            Map<String, Long> byIndustry = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getCompIndustry()), Collectors.counting()));
            byIndustry.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(10)
                    .forEach(en -> charts.byIndustry.add(new NameValue(en.getKey(), en.getValue())));

            Map<String, Long> byCompany = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getCompName()), Collectors.counting()));
            byCompany.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(10)
                    .forEach(en -> charts.byCompany.add(new NameValue(en.getKey(), en.getValue())));

            Map<String, Long> byExp = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getJobExpReq()), Collectors.counting()));
            byExp.forEach((k, v) -> charts.byExperience.add(new NameValue(k, v)));

            Map<String, Long> byDeg = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getJobEduReq()), Collectors.counting()));
            byDeg.forEach((k, v) -> charts.byDegree.add(new NameValue(k, v)));

            Map<String, Long> byDay = filtered.stream()
                    .collect(Collectors.groupingBy(e -> {
                        LocalDateTime t = e.getCreateTime();
                        return t == null ? "未知" : String.format("%04d-%02d-%02d", t.getYear(), t.getMonthValue(), t.getDayOfMonth());
                    }, Collectors.counting()));
            byDay.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(en -> charts.dailyTrend.add(new NameValue(en.getKey(), en.getValue())));

            Map<String, Long> hrAct = filtered.stream()
                    .filter(e -> e.getHrName() != null && !e.getHrName().trim().isEmpty())
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getHrName()), Collectors.counting()));
            hrAct.forEach((k, v) -> charts.hrActivity.add(new NameValue(k, v)));

            // 薪资桶
            long b0_10=0,b10_15=0,b15_20=0,b20_top=0,b_ge_top=0;
            double maxMedian = 0.0;
            List<Double> medians = new ArrayList<>();
            for (LiepinEntity e : filtered) {
                SalaryInfo info = parseSalary(e.getJobSalaryText());
                if (info == null || info.medianK == null) continue;
                double m = info.medianK;
                medians.add(m);
                if (m > maxMedian) maxMedian = m;
            }
            int topEdge = (int) Math.ceil(maxMedian / 5.0) * 5;
            if (topEdge <= 20) topEdge = 25;
            for (double m : medians) {
                if (m < 10) b0_10++;
                else if (m < 15) b10_15++;
                else if (m < 20) b15_20++;
                else if (m < topEdge) b20_top++;
                else b_ge_top++;
            }
            charts.salaryBuckets.add(new BucketValue("0-10K", b0_10));
            charts.salaryBuckets.add(new BucketValue("10-15K", b10_15));
            charts.salaryBuckets.add(new BucketValue("15-20K", b15_20));
            charts.salaryBuckets.add(new BucketValue("20-" + topEdge + "K", b20_top));
            charts.salaryBuckets.add(new BucketValue(">=" + topEdge + "K", b_ge_top));

            resp.charts = charts;
            return resp;
        } catch (Exception e) {
            log.error("获取猎聘统计失败: {}", e.getMessage(), e);
            resp.charts = charts;
            return resp;
        }
    }

    /**
     * 列表查询（分页 + 筛选 + 关键词 + 薪资区间基于中位数K）
     */
    public PagedResult listLiepinJobs(
            List<String> statuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            int page,
            int size
    ) {
        if (page <= 0) page = 1;
        if (size <= 0) size = 20;

        com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<LiepinEntity> wrapper = new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<>();

        if (statuses != null && !statuses.isEmpty()) {
            Set<Integer> deliveredSet = new HashSet<>();
            for (String s : statuses) {
                if (s != null) {
                    String t = s.trim();
                    if ("已投递".equals(t)) deliveredSet.add(1);
                    if ("未投递".equals(t)) deliveredSet.add(0);
                }
            }
            if (!deliveredSet.isEmpty()) wrapper.in("delivered", deliveredSet);
        }
        if (location != null && !location.trim().isEmpty()) wrapper.eq("job_area", location.trim());
        if (experience != null && !experience.trim().isEmpty()) wrapper.eq("job_exp_req", experience.trim());
        if (degree != null && !degree.trim().isEmpty()) wrapper.eq("job_edu_req", degree.trim());

        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            wrapper.and(w -> w.like("comp_name", kw)
                    .or().like("job_title", kw)
                    .or().like("hr_name", kw));
        }

        wrapper.orderByDesc("create_time");
        List<LiepinEntity> all = liepinMapper.selectList(wrapper);

        List<LiepinEntity> filtered = new ArrayList<>();
        for (LiepinEntity e : all) {
            if (minK == null && maxK == null) {
                filtered.add(e);
            } else {
                SalaryInfo info = parseSalary(e.getJobSalaryText());
                if (info == null || info.medianK == null) continue;
                boolean ok = true;
                if (minK != null) ok = ok && (info.medianK >= minK);
                if (maxK != null) ok = ok && (info.medianK <= maxK);
                if (ok) filtered.add(e);
            }
        }

        int total = filtered.size();
        int from = Math.max(0, (page - 1) * size);
        int to = Math.min(total, from + size);

        PagedResult pr = new PagedResult();
        pr.items = filtered.subList(from, to);
        pr.total = total;
        pr.page = page;
        pr.size = size;
        return pr;
    }
    /** 任务中心只更新巡检三项。禁止读出整份平台设置再覆盖同期修改的简历、筛选或自动联系选项。 */
    public void updateMonitorPlan(Integer enabled, Integer minutes, String hours) {
        var existing = getFirstConfig();
        if (existing == null) {
            var first = new LiepinConfigEntity();
            first.setMonitorEnabled(enabled);
            first.setMonitorIntervalMinutes(minutes);
            first.setMonitorActiveHours(hours);
            saveOrUpdateFirstSelective(first);
            return;
        }
        var patch = new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<LiepinConfigEntity>()
                .eq("id", existing.getId())
                .set(enabled != null, "monitor_enabled", enabled)
                .set(minutes != null, "monitor_interval_minutes", minutes)
                .set(hours != null, "monitor_active_hours", hours);
        if (liepinConfigMapper.update(null, patch) != 1) throw new IllegalStateException("巡检计划已变化，请刷新后重试");
    }
}
