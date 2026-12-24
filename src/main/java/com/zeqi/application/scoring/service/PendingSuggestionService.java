package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zeqi.application.entity.BlacklistEntity;
import com.zeqi.application.scoring.entity.PendingSuggestionEntity;
import com.zeqi.application.scoring.entity.PlatformCommSnapshotEntity;
import com.zeqi.application.scoring.mapper.PendingSuggestionMapper;
import com.zeqi.application.scoring.mapper.PlatformCommSnapshotMapper;
import com.zeqi.application.service.BossService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 待确认建议服务（安全增量，摘思路自写，不复制任何第三方代码）。
 * <p>
 * 两条规则都只「建议」、不自动执行，且生成入口全部纯本地：
 * <ul>
 *   <li>用户手动触发扫描本地已同步沟通快照（comm_status=REJECTED），或手动标记
 *       「已拒绝」→ 生成「建议加入黑名单」待确认项；用户确认才写入现有黑名单，
 *       撤销只移除本次确认新建的条目，绝不误删用户手动添加的黑名单。</li>
 *   <li>用户手动标记「建议跳过」→ 生成带理由的待确认标记；
 *       确认只是已知悉，不删岗、不影响手动投递。</li>
 * </ul>
 * 保守边界：不挂投递/打招呼/沟通同步/采集任何平台路径，不新增平台请求；
 * 扫描只读本地 platform_comm_snapshot 表，是否同步、何时同步仍由原有流程决定。
 * 去重：同一 dedupe_key 只生成一条；用户忽略（dismiss）后不再重复生成，
 * 但可通过 undo 恢复为待确认。
 */
@Slf4j
@Service
public class PendingSuggestionService {

    public static final String KIND_BLACKLIST_COMPANY = "BLACKLIST_COMPANY";
    public static final String KIND_SKIP_JOB = "SKIP_JOB";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_CONFIRMED = "CONFIRMED";
    public static final String STATUS_DISMISSED = "DISMISSED";

    private final PendingSuggestionMapper mapper;
    private final BossService bossService;
    private final PlatformCommSnapshotMapper snapshotMapper;

    @Autowired
    public PendingSuggestionService(
            @Autowired(required = false) PendingSuggestionMapper mapper,
            @Autowired(required = false) BossService bossService,
            @Autowired(required = false) PlatformCommSnapshotMapper snapshotMapper) {
        this.mapper = mapper;
        this.bossService = bossService;
        this.snapshotMapper = snapshotMapper;
    }

    // ---------- 生成建议（只生成，绝不直接生效） ----------

    /**
     * HR 拒绝后建议拉黑该公司。已在黑名单、同公司已有建议（含已忽略）时不重复生成。
     *
     * @return 新生成的建议；未生成返回 null
     */
    public PendingSuggestionEntity suggestBlacklistFromRejection(
            String platform, String companyName, String jobKey, String jobName, String evidenceText) {
        String company = trimToNull(companyName);
        if (mapper == null || company == null) return null;
        if (isAlreadyBlacklisted(company)) return null;
        String reason = "本地记录显示 HR 已回复不合适类状态"
                + (trimToNull(jobName) != null ? "（岗位：" + jobName.trim() + "）" : "")
                + "，建议加入黑名单，后续筛岗自动跳过该公司。确认前不会生效。";
        return insertIfAbsent(KIND_BLACKLIST_COMPANY, platform, company, jobKey, jobName, reason,
                dedupeKey(KIND_BLACKLIST_COMPANY, company));
    }

    /**
     * 用户手动标记「建议跳过」该岗位。纯本地入口：不进入打招呼/投递流程，
     * 不新增平台请求；只标记，不删岗、不挡手动投递。
     * （本地筛岗的 veto 是硬红线规则判定、并非 AI 返回 false，故不拿它冒充
     * AI 不匹配信号自动生成，只保留手动标记。）
     *
     * @return 新生成的建议；未生成返回 null
     */
    public PendingSuggestionEntity suggestSkipManually(
            String platform, String companyName, String jobKey, String jobName, String note) {
        if (mapper == null) return null;
        String company = trimToNull(companyName);
        String job = trimToNull(jobName);
        if (company == null && job == null) return null;
        String reason = "你手动标记建议跳过该岗位"
                + (trimToNull(note) != null ? "（备注：" + note.trim() + "）" : "")
                + "。岗位未删除，仍可手动投递；确认只是标记已知悉。";
        String keyBasis = trimToNull(jobKey) != null ? jobKey.trim()
                : (company == null ? "" : company) + "|" + (job == null ? "" : job);
        return insertIfAbsent(KIND_SKIP_JOB, platform, company, jobKey, jobName, reason,
                dedupeKey(KIND_SKIP_JOB, keyBasis));
    }

    /**
     * 用户手动触发：只读本地已同步沟通快照，把 comm_status=REJECTED 的公司
     * 生成「建议加入黑名单」待确认项。不触发同步、不新增任何平台请求；
     * 快照缺公司名的记录跳过，同公司靠 dedupe_key 去重，已拉黑/已忽略不重复生成。
     *
     * @return 本次新生成的建议条数
     */
    public int scanLocalRejections() {
        if (mapper == null || snapshotMapper == null) return 0;
        LambdaQueryWrapper<PlatformCommSnapshotEntity> query = new LambdaQueryWrapper<>();
        query.eq(PlatformCommSnapshotEntity::getCommStatus, "REJECTED")
                .isNotNull(PlatformCommSnapshotEntity::getCompanyName);
        int created = 0;
        for (PlatformCommSnapshotEntity row : snapshotMapper.selectList(query)) {
            if (row == null || trimToNull(row.getCompanyName()) == null) continue;
            PendingSuggestionEntity suggestion = suggestBlacklistFromRejection(
                    row.getPlatform(), row.getCompanyName(),
                    trimToNull(row.getMatchedJobKey()) != null ? row.getMatchedJobKey() : row.getExternalJobKey(),
                    row.getJobName(), row.getCommStatusLabel());
            if (suggestion != null) created++;
        }
        return created;
    }

    private PendingSuggestionEntity insertIfAbsent(
            String kind, String platform, String company, String jobKey,
            String jobName, String reason, String dedupeKey) {
        LambdaQueryWrapper<PendingSuggestionEntity> query = new LambdaQueryWrapper<>();
        query.eq(PendingSuggestionEntity::getDedupeKey, dedupeKey);
        if (mapper.selectCount(query) > 0) return null;
        PendingSuggestionEntity entity = new PendingSuggestionEntity();
        entity.setKind(kind);
        entity.setPlatform(trimToNull(platform));
        entity.setCompanyName(company);
        entity.setJobKey(trimToNull(jobKey));
        entity.setJobName(trimToNull(jobName));
        entity.setReason(reason);
        entity.setStatus(STATUS_PENDING);
        entity.setDedupeKey(dedupeKey);
        entity.setBlacklistCreated(0);
        LocalDateTime now = LocalDateTime.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        try {
            return mapper.insert(entity) > 0 ? entity : null;
        } catch (RuntimeException e) {
            // 并发下 dedupe_key 唯一约束兜底：已存在即视为不重复生成
            log.debug("待确认建议生成跳过（可能已存在）kind={} key={}", kind, dedupeKey);
            return null;
        }
    }

    // ---------- 用户处置：确认 / 忽略 / 撤销 ----------

    public List<PendingSuggestionEntity> listPending() {
        if (mapper == null) return List.of();
        LambdaQueryWrapper<PendingSuggestionEntity> query = new LambdaQueryWrapper<>();
        query.eq(PendingSuggestionEntity::getStatus, STATUS_PENDING)
                .orderByDesc(PendingSuggestionEntity::getCreatedAt);
        return mapper.selectList(query);
    }

    /**
     * 确认建议。黑名单类：此时才写入现有黑名单，并记录条目是否为本次新建，
     * 供撤销时只删自己创建的。建议跳过类：只标记已知悉。
     */
    public PendingSuggestionEntity confirm(Long id) {
        PendingSuggestionEntity entity = requirePending(id);
        if (KIND_BLACKLIST_COMPANY.equals(entity.getKind())) {
            if (bossService == null) throw new IllegalStateException("黑名单服务不可用，未确认");
            boolean alreadyThere = isAlreadyBlacklisted(entity.getCompanyName());
            boolean created = !alreadyThere && bossService.addBlacklist("company", entity.getCompanyName());
            if (!alreadyThere && !created) {
                throw new IllegalStateException("写入黑名单失败，未确认，请重试");
            }
            entity.setBlacklistCreated(created ? 1 : 0);
        }
        entity.setStatus(STATUS_CONFIRMED);
        entity.setUpdatedAt(LocalDateTime.now());
        mapper.updateById(entity);
        return entity;
    }

    /** 忽略建议：保留去重记录，之后同类信号不再重复生成；可用 undo 恢复。 */
    public PendingSuggestionEntity dismiss(Long id) {
        PendingSuggestionEntity entity = requirePending(id);
        entity.setStatus(STATUS_DISMISSED);
        entity.setUpdatedAt(LocalDateTime.now());
        mapper.updateById(entity);
        return entity;
    }

    /**
     * 撤销已确认/已忽略的建议，恢复为待确认。
     * 黑名单类仅当条目由本次确认新建时才移除；用户手动添加的绝不误删。
     */
    public PendingSuggestionEntity undo(Long id) {
        if (mapper == null || id == null) throw new IllegalArgumentException("建议不存在");
        PendingSuggestionEntity entity = mapper.selectById(id);
        if (entity == null) throw new IllegalArgumentException("建议不存在");
        if (STATUS_PENDING.equals(entity.getStatus())) return entity;
        if (KIND_BLACKLIST_COMPANY.equals(entity.getKind())
                && Integer.valueOf(1).equals(entity.getBlacklistCreated())
                && bossService != null) {
            bossService.removeBlacklist("company", entity.getCompanyName());
        }
        entity.setBlacklistCreated(0);
        entity.setStatus(STATUS_PENDING);
        entity.setUpdatedAt(LocalDateTime.now());
        mapper.updateById(entity);
        return entity;
    }

    private PendingSuggestionEntity requirePending(Long id) {
        if (mapper == null || id == null) throw new IllegalArgumentException("建议不存在");
        PendingSuggestionEntity entity = mapper.selectById(id);
        if (entity == null) throw new IllegalArgumentException("建议不存在");
        if (!STATUS_PENDING.equals(entity.getStatus())) {
            throw new IllegalStateException("该建议已处置（" + entity.getStatus() + "），请先撤销再操作");
        }
        return entity;
    }

    private boolean isAlreadyBlacklisted(String company) {
        if (bossService == null || company == null) return false;
        try {
            for (BlacklistEntity row : bossService.getAllBlacklist()) {
                if (row != null && "company".equalsIgnoreCase(row.getType())
                        && row.getValue() != null
                        && row.getValue().trim().equalsIgnoreCase(company.trim())) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            log.debug("读取黑名单失败，按未拉黑处理（建议仍需用户确认）: {}", e.getMessage());
        }
        return false;
    }

    // ---------- 纯函数（便于单测） ----------

    static String dedupeKey(String kind, String basis) {
        return kind + "|" + (basis == null ? "" : basis.trim().toLowerCase(Locale.ROOT));
    }

    private static final Pattern REJECT_CORE = Pattern.compile(
            "不合适|不匹配|不符合|已拒绝|未录用|不予录用|暂不考虑|不予考虑");
    /** 明确否定前缀 + 至多 2 字修饰（如「不是完全不合适」），防止否定句误判为拒绝。 */
    private static final Pattern NEGATED_REJECT = Pattern.compile(
            "(?:不是|并非|并不|没有|绝非|算不上|谈不上)[^。！？!?;；\\n]{0,2}"
                    + "(?:不合适|不匹配|不符合|已拒绝|未录用|不予录用|暂不考虑|不予考虑)");

    /**
     * 文本是否表达 HR 拒绝/不合适。先遮蔽否定短语（「不是不合适」），
     * 剩余文本仍命中拒绝短语才算拒绝。
     */
    public static boolean isRejectionText(String text) {
        if (text == null || text.isBlank()) return false;
        String masked = NEGATED_REJECT.matcher(text.trim()).replaceAll(m -> " ".repeat(m.group().length()));
        return REJECT_CORE.matcher(masked).find();
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
