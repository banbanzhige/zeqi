package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.mapper.BlacklistMapper;
import com.zeqi.application.scoring.entity.PendingSuggestionEntity;
import com.zeqi.application.scoring.mapper.PendingSuggestionMapper;
import com.zeqi.application.scoring.mapper.PlatformCommSnapshotMapper;
import com.zeqi.application.scoring.service.PendingSuggestionService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.BossService;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 待确认建议（安全增量）合成数据测试：只生成建议、确认才生效、可撤销不误删。
 * 不登录任何招聘账号，全部为本地临时 SQLite 合成数据。
 */
class PendingSuggestionServiceTest {
    @TempDir Path tempDir;
    private JdbcTemplate jdbc;
    private BossService bossService;
    private PendingSuggestionService service;

    @BeforeEach
    void initializeDatabase() {
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("suggestions.db").toAbsolutePath());
        MybatisConfiguration configuration = new MybatisConfiguration(
                new Environment("test", new SpringManagedTransactionFactory(), dataSource));
        configuration.addMapper(PendingSuggestionMapper.class);
        configuration.addMapper(BlacklistMapper.class);
        configuration.addMapper(PlatformCommSnapshotMapper.class);
        SqlSessionTemplate sql = new SqlSessionTemplate(
                new MybatisSqlSessionFactoryBuilder().build(configuration));
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS boss_blacklist (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    type TEXT, value TEXT, created_at TEXT, updated_at TEXT
                )""");
        new ScoringSchemaInitializer(dataSource).ensureSchema();
        bossService = new BossService(null, null, null, sql.getMapper(BlacklistMapper.class), null, dataSource);
        service = new PendingSuggestionService(sql.getMapper(PendingSuggestionMapper.class), bossService,
                sql.getMapper(PlatformCommSnapshotMapper.class));
    }

    private boolean blacklisted(String company) {
        return bossService.getAllBlacklist().stream()
                .anyMatch(row -> "company".equals(row.getType()) && company.equals(row.getValue()));
    }

    @Test
    void rejectionOnlySuggestsBlacklistUntilUserConfirms() {
        PendingSuggestionEntity suggestion = service.suggestBlacklistFromRejection(
                "boss", "合成科技有限公司", "job-1", "合成岗位", "不合适");
        assertNotNull(suggestion);
        assertEquals(PendingSuggestionService.STATUS_PENDING, suggestion.getStatus());
        assertFalse(blacklisted("合成科技有限公司"), "确认前绝不自动拉黑");
        assertEquals(1, service.listPending().size());

        // 同公司重复信号不重复生成
        assertNull(service.suggestBlacklistFromRejection(
                "boss", "合成科技有限公司", "job-2", "另一合成岗位", "不合适"));
        assertEquals(1, service.listPending().size());

        PendingSuggestionEntity confirmed = service.confirm(suggestion.getId());
        assertEquals(PendingSuggestionService.STATUS_CONFIRMED, confirmed.getStatus());
        assertEquals(1, confirmed.getBlacklistCreated());
        assertTrue(blacklisted("合成科技有限公司"), "确认后才入黑名单");

        PendingSuggestionEntity undone = service.undo(suggestion.getId());
        assertEquals(PendingSuggestionService.STATUS_PENDING, undone.getStatus());
        assertFalse(blacklisted("合成科技有限公司"), "撤销移除本次确认新建的黑名单条目");
    }

    @Test
    void undoNeverRemovesManuallyAddedBlacklist() {
        PendingSuggestionEntity suggestion = service.suggestBlacklistFromRejection(
                "boss", "手动拉黑公司", "job-3", "合成岗位", "不合适");
        assertNotNull(suggestion);
        // 用户在确认前已手动把该公司加入黑名单
        assertTrue(bossService.addBlacklist("company", "手动拉黑公司"));

        PendingSuggestionEntity confirmed = service.confirm(suggestion.getId());
        assertEquals(0, confirmed.getBlacklistCreated(), "已存在条目不归本次确认创建");

        service.undo(suggestion.getId());
        assertTrue(blacklisted("手动拉黑公司"), "撤销绝不误删用户手动添加的黑名单");
    }

    @Test
    void alreadyBlacklistedCompanyGetsNoSuggestionAndDismissSuppressesRegeneration() {
        bossService.addBlacklist("company", "已拉黑公司");
        assertNull(service.suggestBlacklistFromRejection(
                "boss", "已拉黑公司", "job-4", "合成岗位", "不合适"));

        PendingSuggestionEntity suggestion = service.suggestBlacklistFromRejection(
                "boss", "忽略测试公司", "job-5", "合成岗位", "不合适");
        assertNotNull(suggestion);
        service.dismiss(suggestion.getId());
        assertTrue(service.listPending().isEmpty());
        assertNull(service.suggestBlacklistFromRejection(
                "boss", "忽略测试公司", "job-6", "合成岗位", "不合适"),
                "忽略后同类信号不再重复打扰");
        assertEquals(PendingSuggestionService.STATUS_PENDING,
                service.undo(suggestion.getId()).getStatus(), "忽略可撤销恢复");
    }

    @Test
    void manualSkipOnlyMarksSuggestionAndConfirmDoesNotBlacklist() {
        PendingSuggestionEntity suggestion = service.suggestSkipManually(
                "boss", "合成科技有限公司", "job-key-1", "合成岗位", "方向不对口");
        assertNotNull(suggestion);
        assertEquals(PendingSuggestionService.KIND_SKIP_JOB, suggestion.getKind());
        assertTrue(suggestion.getReason().contains("仍可手动投递"));
        assertNull(service.suggestSkipManually(
                "boss", "合成科技有限公司", "job-key-1", "合成岗位", null),
                "同一岗位不重复标记");

        PendingSuggestionEntity confirmed = service.confirm(suggestion.getId());
        assertEquals(PendingSuggestionService.STATUS_CONFIRMED, confirmed.getStatus());
        assertFalse(blacklisted("合成科技有限公司"), "确认建议跳过不拉黑、不删岗");
        assertEquals(PendingSuggestionService.STATUS_PENDING,
                service.undo(suggestion.getId()).getStatus());
    }

    @Test
    void rejectionTextMatchesWithoutNegationFalsePositives() {
        assertTrue(PendingSuggestionService.isRejectionText("不合适"));
        assertTrue(PendingSuggestionService.isRejectionText("您与该岗位不匹配，感谢投递"));
        assertTrue(PendingSuggestionService.isRejectionText("很遗憾，暂不考虑您的简历"));
        assertTrue(PendingSuggestionService.isRejectionText("未录用"));
        assertFalse(PendingSuggestionService.isRejectionText("不是不合适，只是流程较慢"));
        assertFalse(PendingSuggestionService.isRejectionText("没有不合适，正在安排面试"));
        assertFalse(PendingSuggestionService.isRejectionText("并非不匹配，欢迎继续沟通"));
        assertFalse(PendingSuggestionService.isRejectionText("已查看您的简历，合适的话会联系"));
        assertFalse(PendingSuggestionService.isRejectionText(null));
        assertFalse(PendingSuggestionService.isRejectionText("  "));
    }

    @Test
    void scanLocalRejectionsOnlyReadsLocalSnapshotAndDedupes() {
        jdbc.update("INSERT INTO platform_comm_snapshot(platform, external_thread_key, company_name, job_name,"
                + " comm_status, comm_status_label, last_synced_at, created_at, updated_at)"
                + " VALUES('boss','t1','本地拒绝公司','合成岗位','REJECTED','不合适','t','t','t')");
        jdbc.update("INSERT INTO platform_comm_snapshot(platform, external_thread_key, company_name, job_name,"
                + " comm_status, comm_status_label, last_synced_at, created_at, updated_at)"
                + " VALUES('boss','t2','本地拒绝公司','另一岗位','REJECTED','不合适','t','t','t')");
        jdbc.update("INSERT INTO platform_comm_snapshot(platform, external_thread_key, company_name, job_name,"
                + " comm_status, comm_status_label, last_synced_at, created_at, updated_at)"
                + " VALUES('boss','t3','正常沟通公司','合成岗位','REPLIED','已回复','t','t','t')");
        jdbc.update("INSERT INTO platform_comm_snapshot(platform, external_thread_key, company_name, job_name,"
                + " comm_status, comm_status_label, last_synced_at, created_at, updated_at)"
                + " VALUES('boss','t4',NULL,'无公司岗位','REJECTED','不合适','t','t','t')");

        assertEquals(1, service.scanLocalRejections(),
                "只读本地快照：同公司去重、非拒绝不生成、缺公司名跳过");
        assertFalse(blacklisted("本地拒绝公司"), "扫描只生成建议，确认前不拉黑");
        assertEquals(0, service.scanLocalRejections(), "重复扫描不重复生成");
    }

    @Test
    void imageResumeAndAiGreetingStayOffByDefault() throws Exception {
        String defaults = Files.readString(
                Path.of("src/main/resources/defaults/page-config.json"));
        assertTrue(defaults.contains("\"send_img_resume\": 0"),
                "图片简历默认关，用户确认/主动开启才发");
        assertTrue(defaults.contains("\"enable_ai\": 0"), "AI 打招呼默认关");
        assertTrue(defaults.contains("\"allow_repeat_chat\": 0"), "重复沟通默认关");
    }
}
