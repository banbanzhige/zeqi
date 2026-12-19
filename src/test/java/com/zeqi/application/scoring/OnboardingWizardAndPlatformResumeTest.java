package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.config.CorsConfig;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.controller.JobTrackController;
import com.zeqi.application.scoring.controller.ResumeController;
import com.zeqi.application.scoring.dto.JobTrackModels.*;
import com.zeqi.application.scoring.dto.PlatformResumeModels;
import com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.HardVetoRules;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.mapper.PlatformExpectationBindingMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.mapper.UserResumeMapper;
import com.zeqi.application.scoring.service.*;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.worker.boss.BossPlatformResumeProvider;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 新手 5 步上手向导 & 平台在线简历同步全链路单测：
 * 1. Boss 在线简历结构化 JSON 解析与无关响应过滤；
 * 2. 平台在线简历只读同步本地脱敏（手机号/邮箱屏蔽）、首次自动激活默认母版与幂等更新不重复建档；
 * 3. 全局默认母版简历解析回退（修复「跟随全局默认简历」在 AI 研判中空跑的问题）；
 * 4. 偏好问卷批量应用 + 新建方向自动继承基线求职倾向与 10 维权重（不再重置为 BALANCED）；
 * 5. 一键分析简历智能填充（0-Key 本地规则 & AI 模式）：同方向精准填充 + 跨方向诚实留白零编造。
 */
class OnboardingWizardAndPlatformResumeTest {

    @TempDir
    Path tempDir;

    private record Env(
            UserResumeService resumeService,
            JobTrackService trackService,
            PreferenceProfileService profileService,
            UserResumeMapper resumeMapper,
            JobEvaluationMapper evaluationMapper,
            JobTrackMapper trackMapper,
            JdbcTemplate jdbc
    ) {}

    private Env createEnv(String dbName) {
        return createEnv(dbName, new ResumeParserService(null, null));
    }

    private Env createEnv(String dbName, ResumeParserService parserService) {
        Path dbFile = tempDir.resolve(dbName);
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.addMapper(JobTrackMapper.class);
        cfg.addMapper(JobEvaluationMapper.class);
        cfg.addMapper(PlatformExpectationBindingMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);

        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);
        JobTrackMapper trackMapper = sqlSessionTemplate.getMapper(JobTrackMapper.class);
        JobEvaluationMapper evaluationMapper = sqlSessionTemplate.getMapper(JobEvaluationMapper.class);
        PlatformExpectationBindingMapper bindingMapper = sqlSessionTemplate.getMapper(PlatformExpectationBindingMapper.class);
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, null);
        ReflectionTestUtils.setField(profileService, "userResumeMapper", resumeMapper);

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("data-" + dbName).toString());
        BossResumeImageService bossImageService = new BossResumeImageService(runtimeProps);
        ResumeDocumentExtractor extractor = new ResumeDocumentExtractor();

        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, extractor, parserService, runtimeProps
        );
        ReflectionTestUtils.setField(resumeService, "transactionManager", txManager);
        ReflectionTestUtils.setField(resumeService, "bossResumeImageService", bossImageService);
        ReflectionTestUtils.setField(resumeService, "jobTrackMapper", trackMapper);

        JobTrackService trackService = new JobTrackService(trackMapper, profileService);
        ReflectionTestUtils.setField(trackService, "userResumeMapper", resumeMapper);
        ReflectionTestUtils.setField(trackService, "userResumeService", resumeService);
        ReflectionTestUtils.setField(trackService, "evaluationMapper", evaluationMapper);
        ReflectionTestUtils.setField(trackService, "expectationBindingMapper", bindingMapper);
        ReflectionTestUtils.setField(trackService, "transactionManager", txManager);

        PreScreenScoringService preScreenService = new PreScreenScoringService(null, evaluationMapper);
        ReflectionTestUtils.setField(preScreenService, "profileMapper", profileMapper);
        ReflectionTestUtils.setField(preScreenService, "transactionManager", txManager);
        ReflectionTestUtils.setField(preScreenService, "jobTrackService", trackService);

        ReflectionTestUtils.setField(resumeService, "preScreenScoringService", preScreenService);

        return new Env(resumeService, trackService, profileService, resumeMapper, evaluationMapper, trackMapper, new JdbcTemplate(ds));
    }

    @Test
    void bossOnlineResumeJsonParserExtractsSectionsAndIgnoresUnrelatedPayloads() {
        String sampleJson = """
                {
                  "code": 0,
                  "zpData": {
                    "geekBaseInfo": {
                      "degreeCategory": "本科",
                      "workYearsDesc": "6年",
                      "cityName": "上海"
                    },
                    "advantage": "6年电商运营经验，主导天猫与拼多多店铺从0到1增长，擅长数据分析与推广投放。",
                    "expectPositionList": [
                      {"positionName": "电商运营", "cityName": "上海", "lowSalary": 15, "highSalary": 25}
                    ],
                    "skillList": [{"skillName": "电商运营"}, {"skillName": "数据分析"}],
                    "workExpList": [
                      {
                        "company": "某品牌电商公司",
                        "positionName": "电商运营主管",
                        "startDate": "2022.03",
                        "endDate": "至今",
                        "responsibility": "负责淘宝天猫与拼多多店铺日常运营、活动策划及直通车投流优化。",
                        "workPerformance": "年度 GMV 提升 140%，投产比稳定在 4.2 以上。"
                      }
                    ],
                    "eduExpList": [
                      {"school": "某大学", "major": "应用统计学", "degreeName": "本科", "startDate": "2015", "endDate": "2019"}
                    ],
                    "attachmentList": [
                      {"origName": "电商运营简历-2026.pdf"}
                    ]
                  }
                }
                """;
        var parsed = BossPlatformResumeProvider.parseResumeJsonSnapshot(sampleJson);
        assertNotNull(parsed);
        assertEquals("Boss直聘在线简历", parsed.title());
        assertTrue(parsed.markdown().contains("电商运营主管"));
        assertTrue(parsed.markdown().contains("应用统计学"));
        assertTrue(parsed.markdown().contains("GMV 提升 140%"));
        assertEquals(List.of("电商运营简历-2026.pdf"), parsed.attachments());

        // 不相关小接口应返回 null，绝不误入库
        assertNull(BossPlatformResumeProvider.parseResumeJsonSnapshot("{\"code\":0,\"zpData\":{\"unread\":3}}"));
        assertNull(BossPlatformResumeProvider.parseResumeJsonSnapshot("{\"code\":37,\"message\":\"need verify\"}"));
    }

    @Test
    void gxrcChangesRequireReviewAndNeverWriteMismatchedProviderData() throws Exception {
        Env env = createEnv("review_gxrc.db");
        var provider = mock(PlatformResumeProvider.class);
        when(provider.supportsResumeSync("gxrc")).thenReturn(true);
        String text = "# 在线简历\n## 工作经历\n负责门店运营及市场推广，以下为用于合成测试的工作经历。";
        var first = PlatformResumeFetchResult.success("gxrc", "ok", "在线简历", text.repeat(12), List.of());
        var changed = PlatformResumeFetchResult.success("gxrc", "ok", "在线简历", text, List.of());
        var wrong = PlatformResumeFetchResult.success("boss", "ok", "其他来源", text, List.of());
        when(provider.fetchOnlineResume("gxrc")).thenReturn(first, changed, wrong);
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(provider));
        var initial = env.resumeService.syncPlatformOnlineResume("gxrc", false);
        assertTrue(initial.success());
        var id = initial.resume().getId();
        var before = env.resumeMapper.selectById(id).getFileSha256();
        var review = env.resumeService.syncPlatformOnlineResume("gxrc", false);
        assertEquals("REVIEW_REQUIRED", review.status());
        assertNotNull(review.reviewToken());
        assertTrue(review.previousText().length() > review.sanitizedText().length());
        assertEquals("REVIEW_REQUIRED", env.resumeService.syncPlatformOnlineResume("gxrc", false, null, "stale").status());
        assertEquals(before, env.resumeMapper.selectById(id).getFileSha256());
        var confirmed = env.resumeService.syncPlatformOnlineResume("gxrc", false, null, review.reviewToken());
        assertTrue(confirmed.success());
        assertEquals(id, confirmed.resume().getId());
        assertNotEquals(before, env.resumeMapper.selectById(id).getFileSha256());
        verify(provider,times(2)).fetchOnlineResume("gxrc");
        assertNull(env.resumeService.getPendingResumeReview("gxrc"));
        assertThrows(IllegalArgumentException.class, () ->
                env.resumeService.syncPlatformOnlineResume("gxrc", false, null, review.reviewToken()));
        assertThrows(IllegalStateException.class, () -> env.resumeService.syncPlatformOnlineResume("gxrc", false));
        assertEquals(1, env.resumeService.countMasterResumes());
        verify(provider, never()).fetchOnlineResume("boss");
    }

    @Test
    void gxrcSmallEditIsSilentAndNewDefaultGetsAReviewTask() throws Exception {
        Env env = createEnv("gxrc-change.db");
        var provider = mock(PlatformResumeProvider.class);
        when(provider.supportsResumeSync("gxrc")).thenReturn(true);
        String content = "# 测试母版\n## 工作经历\n负责门店管理与活动执行。".repeat(12);
        when(provider.fetchOnlineResume("gxrc")).thenReturn(
                new PlatformResumeFetchResult("gxrc","SUCCESS","ok","在线简历",content,"ONLINE_RESUME",List.of(),"A"),
                new PlatformResumeFetchResult("gxrc","SUCCESS","ok","在线简历",content + "。","ONLINE_RESUME",List.of(),"A"),
                new PlatformResumeFetchResult("gxrc","SUCCESS","ok","在线简历",content + "更新","ONLINE_RESUME",List.of(),"B"));
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(provider));
        assertTrue(env.resumeService.syncPlatformOnlineResume("gxrc",false).success());
        assertTrue(env.resumeService.syncPlatformOnlineResume("gxrc",false).success());
        assertNull(env.resumeService.getPendingResumeReview("gxrc"));
        var tasks = new com.zeqi.application.scoring.service.OnboardingTaskService(env.resumeService,null,null,null);
        try {
            tasks.startResumeSyncAsync("gxrc",false,List.of());
            long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (tasks.getSnapshot().latestResumeSync().running() && System.nanoTime() < until) Thread.sleep(20);
            assertEquals("REVIEW_REQUIRED",tasks.getSnapshot().latestResumeSync().stage());
            var preview = env.resumeService.getPendingResumeReview("gxrc");
            assertNotNull(preview);
            var controller = new com.zeqi.application.scoring.controller.ResumeController(env.resumeService);
            ReflectionTestUtils.setField(controller, "onboardingTaskService", tasks);
            var aliasResp = controller.pendingReview("GXRC");
            assertEquals(org.springframework.http.HttpStatus.OK, aliasResp.getStatusCode());
            assertEquals(preview.reviewToken(), aliasResp.getBody().get("reviewToken"));
            assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, controller.pendingReview("unknown_platform").getStatusCode());
            assertTrue(tasks.runResumeSyncBlocking("gxrc",false,List.of(),preview.reviewToken()).result().success());
            assertEquals("DONE",tasks.getSnapshot().latestResumeSync().stage());
            verify(provider,times(3)).fetchOnlineResume("gxrc");
        } finally {
            ReflectionTestUtils.invokeMethod(tasks,"shutdown");
        }
    }

    @Test
    void legacyResumeWithSameHashReParsesAfterParserUpgradeAndBackfillsIdentity() throws Exception {
        Env env = createEnv("gxrc-parser-upgrade.db");
        var provider = mock(PlatformResumeProvider.class);
        when(provider.supportsResumeSync("gxrc")).thenReturn(true);
        String content = """
                # 电商主管
                ## 基本概况
                - 最高学历：本科 | 工作年限：6年 | 所在地区：南宁市
                ## 工作经历
                ### 某电商公司 · 电商运营主管（2021.05 - 至今）
                负责淘宝天猫店铺日常运营、直通车投放与数据分析，年度 GMV 提升 120%。
                ## 教育经历
                - 广西某高校 · 统计学 · 本科（2015.09 - 2019.06）
                """;
        when(provider.fetchOnlineResume("gxrc")).thenReturn(
                new PlatformResumeFetchResult("gxrc", "SUCCESS", "ok", "电商主管", content, "ONLINE_RESUME", List.of(), "id-hash-1"),
                new PlatformResumeFetchResult("gxrc", "SUCCESS", "ok", "电商主管", content, "ONLINE_RESUME", List.of(), "id-hash-1"),
                new PlatformResumeFetchResult("gxrc", "SUCCESS", "ok", "电商主管", content, "ONLINE_RESUME", List.of(), "id-hash-1")
        );
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(provider));
        var first = env.resumeService.syncPlatformOnlineResume("gxrc", false);
        assertTrue(first.success());
        assertFalse(first.reusedExisting());
        Long id = first.resume().getId();

        // 模拟旧版数据库遗留记录：同正文 hash，但 parserVersion=0（旧解析空画像）且缺少 platform_resume_identity
        var legacyPatch = new com.zeqi.application.scoring.entity.UserResumeEntity();
        legacyPatch.setId(id);
        legacyPatch.setParsedProfileJson("{\"draft\":{\"coreSkills\":[\"电商运营\"]},\"warnings\":[]}");
        env.resumeMapper.update(legacyPatch, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<com.zeqi.application.scoring.entity.UserResumeEntity>()
                .eq("id", id)
                .set("platform_resume_identity", null));

        var upgraded = env.resumeService.syncPlatformOnlineResume("gxrc", false);
        assertTrue(upgraded.success());
        assertFalse(upgraded.reusedExisting(), "旧 parserVersion=0 或缺失 identity 时，同哈希重同步必须重新提取，绝不能静默复用旧空画像");
        assertNotNull(upgraded.draft());
        assertEquals("本科", upgraded.draft().getUserDegree());
        assertNotNull(upgraded.draft().getProjects());
        assertFalse(upgraded.draft().getProjects().isEmpty(), "重新提取后必须生成结构化项目块");
        assertEquals("id-hash-1", env.resumeMapper.selectById(id).getPlatformResumeIdentity());

        // 升级完成后再次同步同正文同身份 -> 正常幂等复用
        var third = env.resumeService.syncPlatformOnlineResume("gxrc", false);
        assertTrue(third.success());
        assertTrue(third.reusedExisting(), "已是最新 parserVersion 且身份一致时应正常复用");
    }

    @Test
    void parserUpgradeProtectsManualEditsAcrossPlatformsAndPreservesCustomTitleAndTags() throws Exception {
        String originalContent = """
                # 电商运营主管
                ## 基本概况
                - 最高学历：本科 | 工作年限：6年 | 所在地区：南宁市
                ## 工作经历
                ### 某电商公司 · 电商运营主管（2021.05 - 至今）
                负责淘宝天猫店铺日常运营与数据分析。
                """;
        String updatedContent = originalContent + "\n## 新增业绩\n双十一单月成交额突破 500 万元，ROI 提升 35%。\n";

        // 1. 跨平台（广西人才网 + BOSS）覆盖验证：手工编辑正文/画像/标题/标签后，旧版 parserVersion=0 同哈希重同步绝不静默覆盖；
        //    官网正文实际变更时则必须返回 REVIEW_REQUIRED 展示差异，仅用户显式确认后才允许覆盖。
        for (String platform : List.of("gxrc", "boss")) {
            Env env = createEnv("manual-edit-protect-" + platform + ".db");
            var provider = mock(PlatformResumeProvider.class);
            when(provider.supportsResumeSync(platform)).thenReturn(true);
            when(provider.fetchOnlineResume(platform)).thenReturn(
                    new PlatformResumeFetchResult(platform, "SUCCESS", "ok", "官网默认标题", originalContent, "ONLINE_RESUME", List.of(), "src-id-1"),
                    new PlatformResumeFetchResult(platform, "SUCCESS", "ok", "官网默认标题", originalContent, "ONLINE_RESUME", List.of(), "src-id-1"),
                    new PlatformResumeFetchResult(platform, "SUCCESS", "ok", "官网默认标题", updatedContent, "ONLINE_RESUME", List.of(), "src-id-1")
            );
            env.resumeService.setPlatformResumeProvidersForTesting(List.of(provider));

            var synced = env.resumeService.syncPlatformOnlineResume(platform, false);
            assertTrue(synced.success(), platform + " 首次同步应成功");
            Long resumeId = synced.resume().getId();

            // 用户手工修改正文、画像项目、标题与方向标签
            var manualDraft = ResumeModels.ParsedResumeDraftDto.builder()
                    .userDegree("硕士")
                    .yearsOfExperience(7)
                    .coreSkills(List.of("全域电商", "手工核心技能"))
                    .projects(List.of(ResumeModels.ParsedResumeProjectDto.builder()
                            .name("手工精修核心项目").role("负责人").period("2022-2026")
                            .highlights(List.of("手工补充量化成果")).build()))
                    .build();
            var editReq = ResumeModels.UpdateResumeContentRequest.builder()
                    .title("我的手工精修母版-" + platform)
                    .structuredMarkdown("# 我的手工精修正文\n这是用户亲自改写的版本，绝对不能静默覆盖。")
                    .roleTags(List.of("自定义主攻方向"))
                    .draft(manualDraft)
                    .build();
            var edited = env.resumeService.updateResumeContent(resumeId, editReq);
            assertTrue(edited.resume().isManuallyEditedText(), platform + " 应打上 manuallyEditedText 标记");

            // 模拟旧版数据库缺少 parserVersion（=0）和 platform_resume_identity
            var beforeRow = env.resumeMapper.selectById(resumeId);
            String downgradedJson = beforeRow.getParsedProfileJson()
                    .replaceAll("\"parserVersion\"\\s*:\\s*\\d+,?", "")
                    .replace(",}", "}");
            env.resumeMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<com.zeqi.application.scoring.entity.UserResumeEntity>()
                    .eq("id", resumeId)
                    .set("parsed_profile_json", downgradedJson)
                    .set("platform_resume_identity", null));

            // 同官网正文重同步：绝对保留用户手工正文、画像、标题与标签
            var sameHashSync = env.resumeService.syncPlatformOnlineResume(platform, false);
            assertTrue(sameHashSync.success(), platform + " 同哈希重同步应保护并成功返回");
            assertTrue(sameHashSync.reusedExisting(), platform + " 手工编辑简历在官网正文未变时必须复用保护，不得因 parserVersion 升级覆写");
            var afterSameHash = env.resumeMapper.selectById(resumeId);
            assertTrue(afterSameHash.getStructuredMarkdown().contains("我的手工精修正文"), platform + " 手工正文必须完整保留");
            assertEquals("我的手工精修母版-" + platform, afterSameHash.getTitle(), platform + " 自定义标题必须保留");
            assertTrue(afterSameHash.getRoleTagsJson().contains("自定义主攻方向"), platform + " 自定义标签必须保留");
            assertEquals("硕士", sameHashSync.draft().getUserDegree(), platform + " 手工画像必须保留");

            // 官网正文真的变了：不得静默覆写，必须先返回 REVIEW_REQUIRED 展示差异
            var changedSync = env.resumeService.syncPlatformOnlineResume(platform, false);
            assertFalse(changedSync.success(), platform + " 存在手工编辑且官网变更时必须暂停等待用户确认");
            assertEquals("REVIEW_REQUIRED", changedSync.status(), platform + " 应返回 REVIEW_REQUIRED");
            assertNotNull(changedSync.reviewToken(), platform + " 应提供确认令牌");
            assertTrue(changedSync.previousText().contains("我的手工精修正文"), platform + " 差异对比旧稿应展示用户手工正文");
            assertTrue(changedSync.sanitizedText().contains("双十一单月成交额"), platform + " 差异对比新稿应展示官网新正文");
            assertTrue(env.resumeMapper.selectById(resumeId).getStructuredMarkdown().contains("我的手工精修正文"),
                    platform + " 确认前数据库手工正文不得被改动");

            // 用户显式确认后才允许覆盖更新
            var confirmed = env.resumeService.syncPlatformOnlineResume(platform, false, null, changedSync.reviewToken());
            assertTrue(confirmed.success(), platform + " 用户确认后应成功更新");
            assertFalse(confirmed.reusedExisting());
            assertTrue(env.resumeMapper.selectById(resumeId).getStructuredMarkdown().contains("双十一单月成交额"));
        }

        // 2. 未手工修改正文/画像的旧版在线简历，若仅重命名标题或调整标签，解析器升级应重提画像且保留自定义标题和标签
        Env envMeta = createEnv("meta-only-upgrade.db");
        var providerMeta = mock(PlatformResumeProvider.class);
        when(providerMeta.supportsResumeSync("gxrc")).thenReturn(true);
        when(providerMeta.fetchOnlineResume("gxrc")).thenReturn(
                new PlatformResumeFetchResult("gxrc", "SUCCESS", "ok", "电商运营主管", originalContent, "ONLINE_RESUME", List.of(), "src-id-meta"),
                new PlatformResumeFetchResult("gxrc", "SUCCESS", "ok", "电商运营主管", originalContent, "ONLINE_RESUME", List.of(), "src-id-meta")
        );
        envMeta.resumeService.setPlatformResumeProvidersForTesting(List.of(providerMeta));
        var initMeta = envMeta.resumeService.syncPlatformOnlineResume("gxrc", false);
        Long metaId = initMeta.resume().getId();
        envMeta.resumeService.updateResumeMetadata(metaId, "我的广西运营母版", null, List.of("南宁电商"));
        envMeta.resumeMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<com.zeqi.application.scoring.entity.UserResumeEntity>()
                .eq("id", metaId)
                .set("parsed_profile_json", "{\"draft\":{\"coreSkills\":[\"电商\"]},\"manuallyEditedTitle\":true,\"manuallyEditedRoleTags\":true,\"warnings\":[]}"));
        var upgradedMeta = envMeta.resumeService.syncPlatformOnlineResume("gxrc", false);
        assertTrue(upgradedMeta.success());
        assertFalse(upgradedMeta.reusedExisting(), "仅改标题/标签的旧解析版本仍应完成画像重提");
        assertEquals("本科", upgradedMeta.draft().getUserDegree());
        var metaRow = envMeta.resumeMapper.selectById(metaId);
        assertEquals("我的广西运营母版", metaRow.getTitle(), "重提画像时必须保留用户自定义标题");
        assertTrue(metaRow.getRoleTagsJson().contains("南宁电商"), "重提画像时必须保留用户自定义标签");
    }

    @Test
    void syncPlatformOnlineResumeSanitizesAutoActivatesAndUpdatesIdempotently() throws Exception {
        Env env = createEnv("platform_online_resume.db");
        final String[] currentText = {
                """
                # Boss直聘在线简历
                联系方式：13812345678，邮箱：test_seeker@example.com
                ## 个人优势
                6年电商运营与数据分析实战经验，精通淘宝天猫运营、拼多多运营、活动策划与私域运营。
                ## 工作经历
                ### 某电商公司 · 电商运营主管（2021.05 - 至今）
                负责国内电商运营、直通车投放、数据分析与团队管理。
                ## 教育经历
                - 某高校 · 应用统计学 · 本科（2015 - 2019）
                """
        };
        PlatformResumeProvider stubProvider = new PlatformResumeProvider() {
            @Override
            public boolean supportsResumeSync(String platform) {
                return ScoringModels.PLATFORM_BOSS.equals(platform);
            }

            @Override
            public PlatformResumeFetchResult fetchOnlineResume(String platform) {
                return PlatformResumeFetchResult.success(
                        platform, "ok", "Boss直聘在线简历", currentText[0], List.of("我的简历.pdf")
                );
            }
        };
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(stubProvider));

        assertEquals(List.of("boss"), env.resumeService.listResumeSyncSupportedPlatforms());

        // 1. 首次同步：完成手机号/邮箱脱敏 + 自动激活为全局默认母版
        var first = env.resumeService.syncPlatformOnlineResume("boss", false);
        assertTrue(first.success());
        assertFalse(first.reusedExisting());
        assertNotNull(first.resume());
        assertFalse(first.sanitizedText().contains("13812345678"), "手机号必须脱敏");
        assertFalse(first.sanitizedText().contains("test_seeker@example.com"), "邮箱必须脱敏");
        assertEquals(first.resume().getId(), env.resumeService.resolveGlobalDefaultMasterResumeId(false),
                "首次同步在线简历时若无默认母版，应自动激活为全局默认母版");

        // 2. 内容不变再次同步：幂等复用，不重复建档
        var second = env.resumeService.syncPlatformOnlineResume("boss", false);
        assertTrue(second.success());
        assertTrue(second.reusedExisting());
        assertEquals(first.resume().getId(), second.resume().getId());
        assertEquals(1, env.resumeService.countMasterResumes());

        // 3. 平台侧更新在线简历内容后再次同步：原地更新同一条档案，不产生冗余副本
        currentText[0] = currentText[0] + "\n补充掌握短视频剪辑与直播运营。";
        var third = env.resumeService.syncPlatformOnlineResume("boss", false);
        assertTrue(third.success());
        assertFalse(third.reusedExisting());
        assertEquals(first.resume().getId(), third.resume().getId());
        assertEquals(1, env.resumeService.countMasterResumes());
        assertTrue(third.sanitizedText().contains("直播运营"));
    }

    @Test
    void onboardingPreferencesPersistPresetAndNewTracksAutomaticallyInheritIt() throws Exception {
        Env env = createEnv("onboarding_preset_inherit.db");
        var defaultTrack = env.trackService.ensureDefaultTrackExists();
        var opsTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("电商运营"))
                .build());

        // 应用 15 秒偏好问卷：选择「冲刺高薪型」+ 底线 + 城市学历底薪
        var res = env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .presetMode("HIGH_PAY")
                .trackIds(List.of(opsTrack.getId()))
                .homeCity("上海")
                .preferredDistricts(List.of("浦东新区", "张江"))
                .userDegree("本科")
                .hardFloorSalaryK(18)
                .hardVetoRules(HardVetoRules.builder()
                        .vetoBlacklist(true)
                        .vetoOutsource(true)
                        .vetoSingleRest(true)
                        .vetoHeadhunter(false)
                        .vetoBelowFloorSalary(true)
                        .build())
                .filterDeadHr(true)
                .build());

        assertEquals("HIGH_PAY", res.getPresetMode());
        assertEquals(1, res.getUpdatedTrackCount()); // 空白基线已自动退位清理，仅更新真实选中的电商运营方向

        PreferenceProfileDto opsProfile = env.trackService.getProfileForTrack(opsTrack.getId());
        assertEquals("HIGH_PAY", opsProfile.getPresetMode());
        assertEquals(10, opsProfile.getDimensionStars().get(ScoringModels.DIM_SALARY_FIT));
        assertEquals("上海", opsProfile.getHomeCity());
        assertEquals(List.of("浦东新区", "张江"), opsProfile.getPreferredDistricts());
        assertEquals("本科", opsProfile.getUserDegree());
        assertEquals(18, opsProfile.getHardFloorSalaryK());
        assertTrue(opsProfile.getHardVetoRules().isVetoSingleRest());

        var master = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("新方向母版").structuredMarkdown("# 新方向母版\n负责拼多多运营").build()).resume();
        // 同时套用简历草稿也应保留继承的底薪红线。
        JobTrackDto laterImported = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("拼多多运营")
                .resumeId(master.getId())
                .applyResumeDraft(true)
                .platforms(List.of("boss"))
                .searchKeywords(List.of("拼多多运营"))
                .inheritBaseline(true)
                .build());
        PreferenceProfileDto laterProfile = env.trackService.getProfileForTrack(laterImported.getId());
        assertEquals("HIGH_PAY", laterProfile.getPresetMode(), "新方向应自动继承已选定的求职倾向");
        assertEquals(10, laterProfile.getDimensionStars().get(ScoringModels.DIM_SALARY_FIT));
        assertEquals("本科", laterProfile.getUserDegree());
        assertEquals(18, laterProfile.getHardFloorSalaryK());
        assertEquals(opsTrack.getId(), env.trackService.resolveTrackIdOrDefault(null), "空白基线退位后主方向应为首个真实方向");
        assertNull(env.trackService.getTrackEntityById(defaultTrack.getId()), "空白默认基线轨道应已被物理清理");
    }

    @Test
    void onboardingCityChangePreservesUnselectedCityAndRescoresUnselectedTrackThatWasBlank() {
        Env env = createEnv("onboarding_city_propagation.db");
        var defaultTrack = env.trackService.ensureDefaultTrackExists();
        var selectedTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("国内电商运营").platforms(List.of("boss")).searchKeywords(List.of("国内电商运营")).build());
        var defaultProf = env.trackService.getProfileForTrack(selectedTrack.getId());
        defaultProf.setHomeCity("上海");
        env.profileService.saveProfileById(selectedTrack.getProfileId(), defaultProf, true);
        var blankCityTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营").platforms(List.of("liepin")).inheritBaseline(false).build());
        var shanghaiTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("上海产品").platforms(List.of("boss")).build());
        var shanghaiProfile = env.trackService.getProfileForTrack(shanghaiTrack.getId());
        shanghaiProfile.setHomeCity("上海");
        shanghaiProfile.setPreferredDistricts(List.of("浦东新区"));
        env.profileService.saveProfileById(shanghaiTrack.getProfileId(), shanghaiProfile, false);

        // 用户在向导第 4 步将城市从旧默认「上海」改为「南宁」，且仅勾选了「国内电商运营」
        var scorer = mock(PreScreenScoringService.class);
        var controller = new JobTrackController(env.trackService, env.profileService, scorer);
        var response = controller.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .presetMode("BALANCED")
                .trackIds(List.of(selectedTrack.getId()))
                .homeCity("南宁")
                .preferredDistricts(List.of("青秀区"))
                .overwriteTrackCity(true)
                .build());

        assertTrue(response.getStatusCode().is2xxSuccessful());
        var result = (ApplyOnboardingPreferencesResponse) response.getBody().get("result");
        assertNull(env.trackService.getTrackEntityById(defaultTrack.getId()));
        assertEquals("南宁", env.trackService.getProfileForTrack(selectedTrack.getId()).getHomeCity());
        var filledProfile = env.trackService.getProfileForTrack(blankCityTrack.getId());
        assertEquals("南宁", filledProfile.getHomeCity());
        assertEquals(List.of("青秀区"), filledProfile.getPreferredDistricts());
        assertEquals(List.of(selectedTrack.getId(), blankCityTrack.getId()), result.getUpdatedTrackIds());
        assertFalse(result.getWeightsOnlyTrackIds().contains(blankCityTrack.getId()));
        verify(scorer).markAiDeepReportsStale(argThat(profile -> "南宁".equals(profile.getHomeCity())), eq(blankCityTrack.getId()));
        verify(scorer).rescoreAllPlatforms(argThat(profile -> "南宁".equals(profile.getHomeCity())), eq(blankCityTrack.getId()));
        verify(scorer, never()).rescoreAllPlatforms(any(), eq(shanghaiTrack.getId()));
        var preservedProfile = env.trackService.getProfileForTrack(shanghaiTrack.getId());
        assertEquals("上海", preservedProfile.getHomeCity());
        assertEquals(List.of("浦东新区"), preservedProfile.getPreferredDistricts());
    }

    @Test
    void onboardingDoesNotFillUnselectedCitiesWithoutAnExplicitCityChange() {
        Env env = createEnv("onboarding_city_unedited.db");
        var primaryTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("国内电商运营").platforms(List.of("boss")).build());
        var primaryProfile = env.trackService.getProfileForTrack(primaryTrack.getId());
        primaryProfile.setHomeCity("上海");
        env.profileService.saveProfileById(primaryTrack.getProfileId(), primaryProfile, true);
        var unselectedTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营").platforms(List.of("liepin")).inheritBaseline(false).build());

        var result = env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .trackIds(List.of(primaryTrack.getId()))
                .homeCity("南宁")
                .overwriteTrackCity(false)
                .build());

        assertEquals("上海", env.trackService.getProfileForTrack(primaryTrack.getId()).getHomeCity());
        assertTrue(env.trackService.getProfileForTrack(unselectedTrack.getId()).getHomeCity().isBlank());
        assertEquals(List.of(primaryTrack.getId()), result.getUpdatedTrackIds());
    }

    @Test
    void onboardingPrefilledBlankDefaultCityBackfillsUnselectedBlankTracksWithoutOverwritingExistingCities() {
        Env env = createEnv("onboarding_city_blank_default.db");
        var defaultTrack = env.trackService.ensureDefaultTrackExists();

        var selectedTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("国内电商运营").platforms(List.of("boss")).inheritBaseline(false).build());
        var unselectedBlankTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("跨境电商运营").platforms(List.of("zhilian")).inheritBaseline(false).build());
        var unselectedExplicitTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("深圳运营").platforms(List.of("liepin")).inheritBaseline(false).build());
        var explicitProf = env.trackService.getProfileForTrack(unselectedExplicitTrack.getId());
        explicitProf.setHomeCity("深圳");
        env.profileService.saveProfileById(unselectedExplicitTrack.getProfileId(), explicitProf, false);

        // 向导第 4 步自动预填城市且用户直接确认（overwriteTrackCity=false）：默认基线由空补齐后，未勾选空白方向也应一并补齐
        var result = env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .presetMode("BALANCED")
                .trackIds(List.of(selectedTrack.getId()))
                .homeCity("南宁")
                .preferredDistricts(List.of("青秀区"))
                .overwriteTrackCity(false)
                .build());

        assertNull(env.trackService.getTrackEntityById(defaultTrack.getId()));
        assertEquals("南宁", env.trackService.getProfileForTrack(selectedTrack.getId()).getHomeCity());
        assertEquals("南宁", env.trackService.getProfileForTrack(unselectedBlankTrack.getId()).getHomeCity());
        assertEquals(List.of("青秀区"), env.trackService.getProfileForTrack(unselectedBlankTrack.getId()).getPreferredDistricts());
        assertEquals("深圳", env.trackService.getProfileForTrack(unselectedExplicitTrack.getId()).getHomeCity());
        assertEquals(List.of(selectedTrack.getId(), unselectedBlankTrack.getId()), result.getUpdatedTrackIds());
    }

    @Test
    void blankBaselineRetiresOnRealTrackCreationAndAllTracksSalaryAggregatesCleanly() {
        Env env = createEnv("plan_a_retire_and_salary.db");
        var blankDefault = env.trackService.ensureDefaultTrackExists();
        var blankProfile = env.trackService.getProfileForTrack(blankDefault.getId());
        assertNull(blankProfile.getExpectedSalaryMinK(), "全新冷启动不得默认写死 15-30K / 20-50K");
        assertNull(blankProfile.getExpectedSalaryMaxK());
        assertNull(blankProfile.getHardFloorSalaryK());

        // 未设置期望薪资时，预筛 salary_fit 应诚实标为 UNKNOWN 而非按硬编码 15-30K 打低分
        PreScreenScoringService scorer = new PreScreenScoringService(null, null);
        BossJobDataEntity nanningJob = new BossJobDataEntity();
        nanningJob.setId(1L);
        nanningJob.setEncryptId("nn_1");
        nanningJob.setJobName("国内电商运营");
        nanningJob.setSalary("7-8K");
        nanningJob.setLocation("南宁·青秀区");
        nanningJob.setJobDescription("负责店铺日常运营与活动策划，双休五险一金");
        var eval = scorer.evaluateSingleBossJob(nanningJob, blankProfile, Set.of(), Set.of(), Set.of(), null, java.time.LocalDateTime.now());
        var dims = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
        assertEquals(ScoringModels.STATUS_UNKNOWN, dims.get(ScoringModels.DIM_SALARY_FIT).getStatus());

        // 1. 创建第 1 个真实方向 -> 空白默认基线自动退位并从数据库物理删除
        var ecom = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("国内电商运营").platforms(List.of("boss")).searchKeywords(List.of("国内电商运营")).build());
        assertNull(env.trackService.getTrackEntityById(blankDefault.getId()), "空白基线轨道应物理删除");
        assertNull(env.profileService.getProfileById(blankDefault.getProfileId()), "空白基线 profile 应同步删除");
        assertEquals(1, env.trackService.listTrackEntities().size());
        assertEquals(ecom.getId(), env.trackService.resolveTrackIdOrDefault(null));
        assertNull(env.trackService.resolveProfileForAllTracks().getExpectedSalaryMinK(), "未填薪资时全部方向期望应为 null");

        // 2. 创建第 2 个真实方向并写入平台同步到的 8-12K
        var ops = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("运维工程师").platforms(List.of("boss")).searchKeywords(List.of("运维工程师")).build());
        var opsProf = env.trackService.getProfileForTrack(ops.getId());
        opsProf.setExpectedSalaryMinK(8);
        opsProf.setExpectedSalaryMaxK(12);
        opsProf.setHomeCity("南宁");
        env.profileService.saveProfileById(ops.getProfileId(), opsProf, false);

        var aggBefore = env.trackService.resolveProfileForAllTracks();
        assertEquals(8, aggBefore.getExpectedSalaryMinK());
        assertEquals(12, aggBefore.getExpectedSalaryMaxK());

        // 3. 新手引导 Step 4 补齐空白方向薪资（overwriteTrackSalary=false 不覆盖已设 8-12K）
        env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .presetMode("BALANCED")
                .trackIds(List.of(ecom.getId(), ops.getId()))
                .homeCity("南宁")
                .expectedSalaryMinK(6)
                .expectedSalaryMaxK(9)
                .overwriteTrackSalary(false)
                .build());
        assertEquals(6, env.trackService.getProfileForTrack(ecom.getId()).getExpectedSalaryMinK());
        assertEquals(9, env.trackService.getProfileForTrack(ecom.getId()).getExpectedSalaryMaxK());
        assertEquals(8, env.trackService.getProfileForTrack(ops.getId()).getExpectedSalaryMinK());
        assertEquals(12, env.trackService.getProfileForTrack(ops.getId()).getExpectedSalaryMaxK());

        var aggAfterFill = env.trackService.resolveProfileForAllTracks();
        assertEquals(6, aggAfterFill.getExpectedSalaryMinK(), "全部方向应汇总启用方向的最小期望下限");
        assertEquals(12, aggAfterFill.getExpectedSalaryMaxK(), "全部方向应汇总启用方向的最大期望上限");

        // 4. 用户显式覆盖所选方向薪资（overwriteTrackSalary=true）时只更新勾选方向，不碰未勾选方向
        env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .presetMode("BALANCED")
                .trackIds(List.of(ecom.getId()))
                .expectedSalaryMinK(7)
                .expectedSalaryMaxK(10)
                .overwriteTrackSalary(true)
                .build());
        assertEquals(7, env.trackService.getProfileForTrack(ecom.getId()).getExpectedSalaryMinK());
        assertEquals(10, env.trackService.getProfileForTrack(ecom.getId()).getExpectedSalaryMaxK());
        assertEquals(8, env.trackService.getProfileForTrack(ops.getId()).getExpectedSalaryMinK());
        assertEquals(12, env.trackService.getProfileForTrack(ops.getId()).getExpectedSalaryMaxK());
    }

    @Test
    void startupCleanupRetiresLegacyGhostBaselineWith20To50KWhenRealTracksExist() {
        Env env = createEnv("legacy_ghost_cleanup.db");
        var ghost = env.trackService.ensureDefaultTrackExists();
        env.jdbc.update("""
                UPDATE user_preference_profile
                SET expected_salary_min_k = 20, expected_salary_max_k = 50, hard_floor_salary_k = 17
                WHERE id = ?
                """, ghost.getProfileId());
        var beforeCleanup = env.profileService.getProfileById(ghost.getProfileId());
        assertEquals(1L, beforeCleanup.getScoringRevision());
        assertTrue(env.trackService.clearLegacyFactorySalaryOnBlankBaseline());
        var afterCleanup = env.profileService.getProfileById(ghost.getProfileId());
        assertNull(afterCleanup.getExpectedSalaryMinK());
        assertNull(afterCleanup.getExpectedSalaryMaxK());
        assertNull(afterCleanup.getHardFloorSalaryK());
        assertEquals(beforeCleanup.getScoringRevision(), afterCleanup.getScoringRevision());
        assertFalse(env.trackService.clearLegacyFactorySalaryOnBlankBaseline());

        // 模拟老库中已存在真实方向但幽灵默认基线仍残留在表里
        var realProf = env.profileService.createProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("国内电商运营"))
                .homeCity("南宁")
                .expectedSalaryMinK(6)
                .expectedSalaryMaxK(9)
                .build(), false);
        JobTrackEntity realTrack = new JobTrackEntity();
        realTrack.setName("国内电商运营");
        realTrack.setColorTag("teal");
        realTrack.setEnabled(1);
        realTrack.setIsDefault(0);
        realTrack.setPriority(110);
        realTrack.setQuotaWeight(1);
        realTrack.setProfileId(realProf.getId());
        realTrack.setPlatformsJson("[\"boss\"]");
        realTrack.setSearchKeywordsJson("[\"国内电商运营\"]");
        realTrack.setAutoGreet(0);
        env.trackMapper.insert(realTrack);

        assertTrue(env.trackService.retireBlankBaselineIfRealTrackExists());
        assertNull(env.trackService.getTrackEntityById(ghost.getId()));
        assertNull(env.profileService.getProfileById(ghost.getProfileId()));
        assertEquals(realTrack.getId(), env.trackService.resolveTrackIdOrDefault(null));
        var active = env.profileService.getOrCreateActiveProfile();
        assertEquals(6, active.getExpectedSalaryMinK());
        assertEquals(9, active.getExpectedSalaryMaxK());
    }

    @Test
    void editedBaselineSurvivesRealTrackCreationAndStartupCleanup() {
        Env env = createEnv("edited_baseline.db");
        var baseline = env.trackService.ensureDefaultTrackExists();
        var profile = env.profileService.getProfileById(baseline.getProfileId());
        profile.setHomeCity("深圳");
        profile.setUserDegree("本科");
        profile.setExcludeKeywords(List.of("单休"));
        profile.setExpectedSalaryMinK(20);
        profile.setExpectedSalaryMaxK(50);
        profile.setHardFloorSalaryK(17);
        env.profileService.saveProfileById(baseline.getProfileId(), profile, false);

        env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("运营").platforms(List.of("boss")).inheritBaseline(false).build());
        assertFalse(env.trackService.clearLegacyFactorySalaryOnBlankBaseline());
        assertFalse(env.trackService.retireBlankBaselineIfRealTrackExists());

        assertEquals(baseline.getId(), env.trackService.resolveTrackIdOrDefault(null));
        var preserved = env.profileService.getProfileById(baseline.getProfileId());
        assertEquals("深圳", preserved.getHomeCity());
        assertEquals("本科", preserved.getUserDegree());
        assertEquals(List.of("单休"), preserved.getExcludeKeywords());
        assertEquals(20, preserved.getExpectedSalaryMinK());
        assertEquals(50, preserved.getExpectedSalaryMaxK());
        assertEquals(17, preserved.getHardFloorSalaryK());
    }

    @Test
    void smartFillFromResumePopulatesRelevantTrackAndHonestlySkipsCrossDomainTrack() throws Exception {
        Env env = createEnv("smart_fill_resume.db");
        env.trackService.ensureDefaultTrackExists();

        PlatformResumeProvider stub = new PlatformResumeProvider() {
            @Override
            public boolean supportsResumeSync(String platform) {
                return ScoringModels.PLATFORM_BOSS.equals(platform);
            }

            @Override
            public PlatformResumeFetchResult fetchOnlineResume(String platform) {
                return PlatformResumeFetchResult.success(
                        platform,
                        "ok",
                        "电商运营母版",
                        """
                        # 电商运营母版
                        本科，上海，6年国内电商运营、拼多多运营、私域运营与数据分析经验。
                        核心技能：电商运营、私域运营、数据分析、活动运营、内容运营、Excel。
                        """,
                        List.of()
                );
            }
        };
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(stub));
        var synced = env.resumeService.syncPlatformOnlineResume("boss", false);
        Long resumeId = synced.resume().getId();

        JobTrackDto ecomTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("国内电商运营")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("电商运营"))
                .build());
        JobTrackDto opsTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("运维工程师")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("运维工程师"))
                .build());

        // 1. 0-Key 本地规则智能填充：国内电商运营命中填充，运维工程师诚实判定为跨方向跳过
        var localRes = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(resumeId)
                .trackIds(List.of(ecomTrack.getId(), opsTrack.getId()))
                .useAi(false)
                .build());

        assertEquals("LOCAL_MATCHED", localRes.getMode());
        assertEquals(1, localRes.getFilledCount());
        assertEquals(1, localRes.getSkippedCrossDomainCount());

        PreferenceProfileDto ecomProf = env.trackService.getProfileForTrack(ecomTrack.getId());
        assertFalse(ecomProf.getCoreSkills().isEmpty(), "高度相关的电商运营方向应填入核心技能");
        assertEquals(resumeId, env.trackService.getTrackDto(ecomTrack.getId()).getResumeId());

        PreferenceProfileDto opsProf = env.trackService.getProfileForTrack(opsTrack.getId());
        assertTrue(opsProf.getCoreSkills().isEmpty(), "跨方向运维工程师绝不应误填电商技能");
        assertNull(env.trackService.getTrackDto(opsTrack.getId()).getResumeId(), "跨方向不应误绑定电商简历");

        // 2. AI 模式验证（桩返回定向 JSON）：验证零编造解析与状态回写
        env.trackService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> new AiService.AiChatResult(
                String.format("""
                        {"tracks":[
                          {"trackId":%d,"relevance":"HIGH","coreSkills":["电商运营","数据分析","伪造K8s"],"bonusSkills":["私域运营"],"targetLevels":["SENIOR"],"reason":"6年电商实战完全契合"},
                          {"trackId":%d,"relevance":"LOW","coreSkills":["伪造K8s"],"bonusSkills":[],"targetLevels":[],"reason":"简历为电商背景，跨度较大"}
                        ]}
                        """, ecomTrack.getId(), opsTrack.getId()),
                "mock-model",
                "chat/completions",
                100,
                50,
                150,
                200L
        ));
        var aiRes = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(resumeId)
                .trackIds(List.of(ecomTrack.getId(), opsTrack.getId()))
                .useAi(true)
                .overwriteExisting(true)
                .build());
        assertEquals("AI_MATCHED", aiRes.getMode());
        assertEquals("mock-model", aiRes.getModelUsed());
        assertEquals(1, aiRes.getFilledCount());
        assertEquals(1, aiRes.getSkippedCrossDomainCount());
        assertEquals(List.of("电商运营", "数据分析"), env.trackService.getProfileForTrack(ecomTrack.getId()).getCoreSkills());
        // 即使模型在 LOW 相关性下带出了技能词，服务端硬规则也强制清空，守住零编造底线
        assertTrue(env.trackService.getProfileForTrack(opsTrack.getId()).getCoreSkills().isEmpty());
    }

    @Test
    void aiSmartFillDowngradesUnrelatedTrackWhenAllClaimedSkillsLackEvidence() throws Exception {
        Env env = createEnv("smart_fill_ai_ungrounded.db");
        env.trackService.ensureDefaultTrackExists();
        var resume = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("电商运营母版")
                .structuredMarkdown("# 电商运营母版\n负责天猫与拼多多电商运营、数据分析和用户转化。")
                .build()).resume();
        var civilTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("基建施工")
                .searchKeywords(List.of("工程制图", "土建预算"))
                .build());

        // 1. 模型误判 MEDIUM 且给出的技能在简历中全无证据 -> 降级 LOW，不回退塞入电商草稿技能、不绑定简历
        env.trackService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> new AiService.AiChatResult(
                String.format("""
                        {"tracks":[
                          {"trackId":%d,"relevance":"MEDIUM","coreSkills":["CAD","土建预算"],"bonusSkills":["广联达"],"targetLevels":["SENIOR"],"reason":"误判相关"}
                        ]}
                        """, civilTrack.getId()),
                "mock-model", "chat/completions", 50, 30, 80, 100L
        ));
        var hallucinated = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(resume.getId()).trackIds(List.of(civilTrack.getId())).useAi(true).build());
        assertEquals(0, hallucinated.getFilledCount());
        assertEquals(1, hallucinated.getSkippedCrossDomainCount());
        assertTrue(env.trackService.getProfileForTrack(civilTrack.getId()).getCoreSkills().isEmpty());
        assertNull(env.trackService.getTrackDto(civilTrack.getId()).getResumeId());

        // 2. 模型误判 MEDIUM 但未提取出任何技能且本地零命中 -> 同样降级 LOW
        env.trackService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> new AiService.AiChatResult(
                String.format("""
                        {"tracks":[
                          {"trackId":%d,"relevance":"MEDIUM","coreSkills":[],"bonusSkills":[],"targetLevels":[],"reason":"空证据"}
                        ]}
                        """, civilTrack.getId()),
                "mock-model", "chat/completions", 50, 30, 80, 100L
        ));
        var emptyEvidence = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(resume.getId()).trackIds(List.of(civilTrack.getId())).useAi(true).build());
        assertEquals(0, emptyEvidence.getFilledCount());
        assertEquals(1, emptyEvidence.getSkippedCrossDomainCount());
        assertNull(env.trackService.getTrackDto(civilTrack.getId()).getResumeId());
    }

    @Test
    void onlineResumeSourceDoesNotDependOnAUserEditableFileName() throws Exception {
        Env env = createEnv("platform-source.db");
        var local = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("boss-online-resume").structuredMarkdown("# 本地母版\n用户本地文档").build()).resume();
        var other = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("personal-online-resume").structuredMarkdown("# 另一份本地母版\n用户本地文档").build()).resume();
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(onlineProvider()));

        var online = env.resumeService.syncPlatformOnlineResume("boss", false).resume();
        assertNotEquals(local.getId(), online.getId());
        assertEquals("boss", online.getPlatformSyncSource());
        assertNull(env.resumeService.getResumeDetail(local.getId()).resume().getPlatformSyncSource());
        assertNull(env.resumeService.getResumeDetail(other.getId()).resume().getPlatformSyncSource());
        assertEquals(3, env.resumeService.listResumes().size());
    }

    @Test
    void concurrentFirstSyncsReuseOneOnlineResumeAndOneActiveFlag() throws Exception {
        ResumeParserService actual = new ResumeParserService(null, null);
        ResumeParserService blocked = mock(ResumeParserService.class);
        CyclicBarrier bothParsed = new CyclicBarrier(2);
        when(blocked.parse(anyString(), eq(false))).thenAnswer(call -> {
            bothParsed.await(10, TimeUnit.SECONDS);
            return actual.parse(call.getArgument(0), false);
        });
        Env env = createEnv("platform-source-race.db", blocked);
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(onlineProvider()));

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> env.resumeService.syncPlatformOnlineResume("boss", false));
            var second = executor.submit(() -> env.resumeService.syncPlatformOnlineResume("boss", false));
            assertEquals(first.get(15, TimeUnit.SECONDS).resume().getId(),
                    second.get(15, TimeUnit.SECONDS).resume().getId());
        }
        assertEquals(1, env.resumeService.countMasterResumes());
        assertEquals(1, env.resumeService.listResumes().stream().filter(ResumeModels.ResumeSummaryDto::isActive).count());
    }

    @Test
    void onlineImportRejectsUntrustedOriginAndRequiresAnExplicitAiOptIn() throws Exception {
        UserResumeService resumeService = mock(UserResumeService.class);
        var unavailable = new UserResumeService.PlatformResumeSyncResult(false, "boss", PlatformResumeModels.STATUS_EMPTY,
                "empty", null, null, null, null, null, List.of(), false, List.of(), 0);
        when(resumeService.syncPlatformOnlineResume("boss", false)).thenReturn(unavailable);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new ResumeController(resumeService))
                .addFilters(new CorsConfig().corsFilter(new ZeQiRuntimeProperties())).build();

        mvc.perform(post("/api/resumes/sync-platform/boss").header("Origin", "https://untrusted.invalid"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(resumeService);
        mvc.perform(post("/api/resumes/sync-platform/boss")).andExpect(status().isOk());
        verify(resumeService).syncPlatformOnlineResume("boss", false);
    }

    @Test
    void smartFillPreservesExplicitResumeAndSkipsASingleUnrelatedTrack() throws Exception {
        Env env = createEnv("smart-fill-guards.db");
        var bound = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("运营专属").structuredMarkdown("# 运营专属\n投递用").build()).resume();
        var other = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("电商运营").structuredMarkdown("# 电商运营\n负责电商运营和短视频投放").build()).resume();
        var operations = env.trackService.createTrack(CreateJobTrackRequest.builder().name("电商运营")
                .resumeId(bound.getId()).applyResumeDraft(false).build());
        var engineering = env.trackService.createTrack(CreateJobTrackRequest.builder().name("基建施工")
                .searchKeywords(List.of("工程制图", "土建预算")).build());

        var guarded = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .trackIds(List.of(operations.getId())).resumeId(other.getId()).useAi(false).build());
        assertEquals(1, guarded.getKeptExistingCount());
        assertEquals(bound.getId(), env.trackService.getTrackDto(operations.getId()).getResumeId());

        var unrelated = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .trackIds(List.of(engineering.getId())).resumeId(other.getId()).useAi(false).build());
        assertEquals(1, unrelated.getSkippedCrossDomainCount());
        assertNull(env.trackService.getTrackDto(engineering.getId()).getResumeId());
    }

    @Test
    void smartFillRequiresExplicitConfirmationForSpecificBigramsAndIgnoresGenericOnes() throws Exception {
        Env env = createEnv("smart-fill-weak.db");
        var resume = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("测试简历")
                .structuredMarkdown("# 工作经历\n负责跨境贸易与工程项目计划")
                .draft(ResumeModels.ParsedResumeDraftDto.builder().coreSkills(List.of("贸易跟单")).build())
                .build()).resume();
        var weak = env.trackService.createTrack(CreateJobTrackRequest.builder().name("跨境仓储").build());
        var generic = env.trackService.createTrack(CreateJobTrackRequest.builder().name("土建工程师").build());
        var req = SmartFillTracksFromResumeRequest.builder()
                .trackIds(List.of(weak.getId(), generic.getId())).resumeId(resume.getId()).useAi(false).build();

        var preview = env.trackService.smartFillTracksFromResume(req);
        assertEquals(0, preview.getFilledCount());
        assertEquals(List.of("NEEDS_CONFIRMATION", "SKIPPED_CROSS_DOMAIN"),
                preview.getItems().stream().map(item -> item.getStatus()).toList());
        assertNull(env.trackService.getTrackDto(weak.getId()).getResumeId());
        assertTrue(env.trackService.getProfileForTrack(weak.getId()).getCoreSkills().isEmpty());

        req.setConfirmedWeakTrackIds(List.of(weak.getId(), generic.getId()));
        var confirmed = env.trackService.smartFillTracksFromResume(req);
        assertEquals(1, confirmed.getFilledCount());
        assertEquals(resume.getId(), env.trackService.getTrackDto(weak.getId()).getResumeId());
        assertEquals(List.of("贸易跟单"), env.trackService.getProfileForTrack(weak.getId()).getCoreSkills());
        assertNull(env.trackService.getTrackDto(generic.getId()).getResumeId());
    }

    @Test
    void questionnaireRejectsExplicitEmptyAndPreservesAnotherCityAndExistingRedLines() {
        Env env = createEnv("onboarding-scope.db");
        var track = env.trackService.createTrack(CreateJobTrackRequest.builder().name("运营").build());
        var profile = env.trackService.getProfileForTrack(track.getId());
        profile.setHomeCity("上海");
        profile.setPreferredDistricts(List.of());
        profile.setHardFloorSalaryK(12);
        profile.setHardVetoRules(HardVetoRules.builder().vetoBlacklist(false).build());
        env.profileService.saveProfileById(track.getProfileId(), profile, false);

        assertThrows(IllegalArgumentException.class, () -> env.trackService.applyOnboardingPreferences(
                ApplyOnboardingPreferencesRequest.builder().trackIds(List.of()).presetMode("HIGH_PAY").build()));
        env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .trackIds(List.of(track.getId())).homeCity("北京").preferredDistricts(List.of("朝阳区"))
                .vetoPatch(new OnboardingVetoPatch(true, null, null, null)).build());

        var saved = env.trackService.getProfileForTrack(track.getId());
        assertEquals("上海", saved.getHomeCity());
        assertFalse(saved.getPreferredDistricts().contains("朝阳区"));
        assertEquals(12, saved.getHardFloorSalaryK());
        assertFalse(saved.getHardVetoRules().isVetoBlacklist());
        assertTrue(saved.getHardVetoRules().isVetoOutsource());
    }

    @Test
    void questionnaireClearsExpectedRangeIndependentlyOfTheHardFloor() {
        Env env = createEnv("questionnaire_salary.db");
        var track = env.trackService.createTrack(CreateJobTrackRequest.builder().name("运营").build());
        var original = env.trackService.getProfileForTrack(track.getId());
        original.setExpectedSalaryMinK(18);
        original.setExpectedSalaryMaxK(30);
        original.setHardFloorSalaryK(20);
        env.profileService.saveProfileById(track.getProfileId(), original, false);

        env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .trackIds(List.of(track.getId())).expectedSalaryMinK(8).expectedSalaryMaxK(14)
                .overwriteTrackSalary(true).build());
        var lowered = env.trackService.getProfileForTrack(track.getId());
        assertEquals(8, lowered.getExpectedSalaryMinK());
        assertEquals(14, lowered.getExpectedSalaryMaxK());
        assertEquals(20, lowered.getHardFloorSalaryK());

        env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .trackIds(List.of(track.getId())).overwriteTrackSalary(true).build());
        var cleared = env.trackService.getProfileForTrack(track.getId());
        assertNull(cleared.getExpectedSalaryMinK());
        assertNull(cleared.getExpectedSalaryMaxK());
        assertEquals(20, cleared.getHardFloorSalaryK());

        env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .trackIds(List.of(track.getId())).hardFloorSalaryK(12).build());
        var floorOnly = env.trackService.getProfileForTrack(track.getId());
        assertNull(floorOnly.getExpectedSalaryMinK());
        assertNull(floorOnly.getExpectedSalaryMaxK());
        assertEquals(12, floorOnly.getHardFloorSalaryK());
    }

    @Test
    void questionnaireCityEditOnNonDefaultTrackLeavesUnselectedCitiesBlank() {
        Env env = createEnv("questionnaire_city.db");
        var defaultTrack = env.trackService.createTrack(CreateJobTrackRequest.builder().name("运营").build());
        var selected = env.trackService.createTrack(CreateJobTrackRequest.builder().name("编辑").build());
        var unselected = env.trackService.createTrack(CreateJobTrackRequest.builder().name("策划").build());

        env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .trackIds(List.of(selected.getId())).homeCity("上海").build());
        assertEquals("上海", env.trackService.getProfileForTrack(selected.getId()).getHomeCity());
        assertEquals("", env.trackService.getProfileForTrack(defaultTrack.getId()).getHomeCity());
        assertEquals("", env.trackService.getProfileForTrack(unselected.getId()).getHomeCity());

    }

    @Test
    void resumeSourceMigrationRecoversOnlyPreviouslyMarkedPlatformMasters() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("resume-source-migration.db"));
        var schema = new ScoringSchemaInitializer(ds);
        schema.ensureSchema();
        try (var conn = ds.getConnection(); var sql = conn.createStatement()) {
            sql.executeUpdate("ALTER TABLE user_resume DROP COLUMN platform_sync_source");
            sql.executeUpdate("""
                    INSERT INTO user_resume (title, file_name, file_ext, file_sha256, relative_path, target_platform)
                    VALUES ('同步母版','boss-online-resume.md','md','one','1/source.md','boss'),
                           ('本地母版','boss-online-resume.md','md','two','2/source.md',NULL)
                    """);
        }
        schema.ensureSchema();
        schema.ensureSchema();
        try (var conn = ds.getConnection(); var sql = conn.createStatement();
             var rows = sql.executeQuery("SELECT platform_sync_source FROM user_resume ORDER BY id")) {
            assertTrue(rows.next());
            assertEquals("boss", rows.getString(1));
            assertTrue(rows.next());
            assertNull(rows.getString(1));
        }
    }

    @Test
    void comparisonRequiresTextAndLocalAdvantageDoesNotInventExperience() throws Exception {
        Env env = createEnv("resume-evidence.db");
        var local = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("应届求职").structuredMarkdown("# 应届求职\n只有学历信息")
                .draft(ResumeModels.ParsedResumeDraftDto.builder().userDegree("本科").yearsOfExperience(0).build())
                .build()).resume();
        var result = env.resumeService.optimizeOnlineAdvantage(local.getId(),
                ResumeModels.OptimizeAdvantageRequest.builder().useAi(false).build());
        var text = result.getVersions().getFirst().getText();
        assertTrue(text.contains("本科"));
        assertFalse(text.contains("多年") || text.contains("全链路") || text.contains("跨团队"));

        env.resumeService.setPlatformResumeProvidersForTesting(List.of(onlineProvider()));
        var online = env.resumeService.syncPlatformOnlineResume("boss", false).resume();
        env.resumeMapper.update(null, new UpdateWrapper<com.zeqi.application.scoring.entity.UserResumeEntity>()
                .eq("id", local.getId()).set("structured_markdown", "").set("sanitized_text", ""));
        assertThrows(IllegalArgumentException.class, () -> env.resumeService.compareOnlineResumeWithMaster(
                ResumeModels.OnlineResumeCompareRequest.builder().onlineResumeId(online.getId())
                        .localMasterResumeId(local.getId()).useAi(false).build()));
    }

    private static PlatformResumeProvider onlineProvider() {
        PlatformResumeProvider provider = mock(PlatformResumeProvider.class);
        when(provider.supportsResumeSync("boss")).thenReturn(true);
        when(provider.fetchOnlineResume("boss")).thenReturn(PlatformResumeFetchResult.success(
                "boss", "ok", "在线简历", "# 在线简历\n负责电商运营、用户研究及效果追踪", List.of()));
        return provider;
    }

    @Test
    void onlineResumeSyncMarksRelatedTrackAiDeepReportsStaleAndExposesPlatformSource() throws Exception {
        Env env = createEnv("online_resume_stale_reports.db");
        env.trackService.ensureDefaultTrackExists();

        final String[] content = {
                """
                # Boss直聘在线简历
                ## 个人优势
                5年电商运营经验，熟悉淘宝与拼多多店铺日常运营。
                """
        };
        PlatformResumeProvider stub = new PlatformResumeProvider() {
            @Override
            public boolean supportsResumeSync(String platform) {
                return ScoringModels.PLATFORM_BOSS.equals(platform);
            }

            @Override
            public PlatformResumeFetchResult fetchOnlineResume(String platform) {
                return PlatformResumeFetchResult.success(platform, "ok", "Boss直聘在线简历", content[0], List.of());
            }
        };
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(stub));

        var firstSync = env.resumeService.syncPlatformOnlineResume("boss", false);
        assertTrue(firstSync.success());
        assertEquals("boss", firstSync.resume().getPlatformSyncSource());
        assertEquals(0, firstSync.staleAiReportsMarked());

        // 克隆在线简历产生的副本应视为本地母版（platformSyncSource == null），避免后续同步误覆盖副本
        var cloned = env.resumeService.duplicateResume(firstSync.resume().getId(), "在线简历自改版");
        assertNull(cloned.resume().getPlatformSyncSource());

        var localMaster = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("本地专属简历")
                .structuredMarkdown("# 本地专属简历\n专注后端架构设计。")
                .build());
        assertNull(localMaster.resume().getPlatformSyncSource());

        JobTrackDto boundTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营方向")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("电商运营"))
                .resumeId(firstSync.resume().getId())
                .build());
        JobTrackDto unrelatedTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("后端开发方向")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("Java"))
                .resumeId(localMaster.resume().getId())
                .build());

        JobEvaluationEntity boundEval = new JobEvaluationEntity();
        boundEval.setPlatform("boss");
        boundEval.setSourceRowId(1001L);
        boundEval.setJobKey("boss:1001");
        boundEval.setTrackId(boundTrack.getId());
        boundEval.setEvalStage(ScoringModels.STAGE_AI_DEEP);
        boundEval.setStaleFlag(0);
        env.evaluationMapper.insert(boundEval);

        JobEvaluationEntity unrelatedEval = new JobEvaluationEntity();
        unrelatedEval.setPlatform("boss");
        unrelatedEval.setSourceRowId(1002L);
        unrelatedEval.setJobKey("boss:1002");
        unrelatedEval.setTrackId(unrelatedTrack.getId());
        unrelatedEval.setEvalStage(ScoringModels.STAGE_AI_DEEP);
        unrelatedEval.setStaleFlag(0);
        env.evaluationMapper.insert(unrelatedEval);

        // 平台侧更新在线简历内容并再次同步 -> 仅关联方向旧 AI 报告应被标为 stale_flag = 1
        content[0] = content[0] + "\n新增抖音小店从0到1起盘经验，单月GMV突破180万。";
        var updatedSync = env.resumeService.syncPlatformOnlineResume("boss", false);
        assertTrue(updatedSync.success());
        assertFalse(updatedSync.reusedExisting());
        assertEquals(1, updatedSync.staleAiReportsMarked());
        assertTrue(updatedSync.message().contains("待刷新"));

        assertEquals(1, env.evaluationMapper.selectById(boundEval.getId()).getStaleFlag(),
                "绑定了该在线简历的方向旧 AI 报告必须标为过期待刷新");
        assertEquals(0, env.evaluationMapper.selectById(unrelatedEval.getId()).getStaleFlag(),
                "绑定了其他本地简历的方向不应被误标过期");
    }

    @Test
    void compareOnlineResumeWithMasterDetectsMissingSkillsMetricsMismatchesAndSupportsAiEnhancement() throws Exception {
        Env env = createEnv("online_resume_compare.db");

        PlatformResumeProvider stub = new PlatformResumeProvider() {
            @Override
            public boolean supportsResumeSync(String platform) {
                return ScoringModels.PLATFORM_BOSS.equals(platform);
            }

            @Override
            public PlatformResumeFetchResult fetchOnlineResume(String platform) {
                return PlatformResumeFetchResult.success(
                        platform,
                        "ok",
                        "Boss直聘在线简历",
                        """
                        # Boss直聘在线简历
                        ## 个人优势
                        4年电商运营经验，上海，期望薪资 10-15K，主要做淘宝店铺日常维护。
                        ## 工作经历
                        ### 某电商公司 · 运营专员
                        负责商品上架与日常客服配合。
                        """,
                        List.of()
                );
            }
        };
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(stub));
        var online = env.resumeService.syncPlatformOnlineResume("boss", false);

        var local = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("最新本地母版简历")
                .structuredMarkdown("""
                        # 最新本地母版简历
                        本科，上海，6年国内电商运营经验，期望薪资 18-25K。
                        ## 核心技能
                        电商运营、数据分析、直通车投放、私域运营、拼多多运营
                        ## 项目成果
                        - 主导旗舰店大促活动策划，实现年度 GMV 提升 140%，投产比稳定 4.2 倍。
                        """)
                .draft(ResumeModels.ParsedResumeDraftDto.builder()
                        .userDegree("本科")
                        .yearsOfExperience(6)
                        .homeCity("上海")
                        .expectedSalaryMinK(18)
                        .expectedSalaryMaxK(25)
                        .coreSkills(List.of("电商运营", "数据分析", "直通车投放", "私域运营"))
                        .bonusSkills(List.of("直播运营"))
                        .projects(List.of(ResumeModels.ParsedResumeProjectDto.builder()
                                .name("旗舰店增长重构")
                                .highlights(List.of("主导旗舰店大促活动策划，实现年度 GMV 提升 140%，投产比稳定 4.2 倍"))
                                .build()))
                        .build())
                .build());

        // 1. 0-Key 本地确定性差异比对
        var localDiff = env.resumeService.compareOnlineResumeWithMaster(ResumeModels.OnlineResumeCompareRequest.builder()
                .onlineResumeId(online.resume().getId())
                .localMasterResumeId(local.resume().getId())
                .useAi(false)
                .build());

        assertEquals("LOCAL_DIFF", localDiff.getMode());
        assertTrue(localDiff.getConsistencyScore() < 100, "存在明显缺失时一致性分应低于 100");
        assertTrue(localDiff.getMissingCoreSkills().contains("直通车投放"));
        assertTrue(localDiff.getMissingCoreSkills().contains("数据分析"));
        assertFalse(localDiff.getMissingQuantifiedHighlights().isEmpty(), "应检出在线简历缺失的量化成果");
        assertFalse(localDiff.getProfileMismatches().isEmpty(), "应检出工作年限或薪资区间差异");
        assertFalse(localDiff.getChecklist().isEmpty());

        // 2. AI 增强体检模式（桩返回零编造清单）
        env.resumeService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> new AiService.AiChatResult(
                """
                {"executiveSummary":"Boss在线简历遗漏了140% GMV增长与直通车投放能力，建议优先补齐。",
                 "checklist":[
                   {"section":"个人优势","severity":"HIGH","gap":"缺少核心投流技能与年度GMV量化成果","suggestedCopy":"6年电商运营实战，精通数据分析与直通车投放，主导大促实现年度GMV提升140%。"}
                 ]}
                """,
                "mock-compare-model",
                "chat/completions",
                120, 60, 180, 150L
        ));
        var aiDiff = env.resumeService.compareOnlineResumeWithMaster(ResumeModels.OnlineResumeCompareRequest.builder()
                .onlineResumeId(online.resume().getId())
                .localMasterResumeId(local.resume().getId())
                .useAi(true)
                .build());
        assertEquals("AI_ENHANCED", aiDiff.getMode());
        assertEquals("mock-compare-model", aiDiff.getModelUsed());
        assertTrue(aiDiff.getExecutiveSummary().contains("140%"));
        assertEquals(1, aiDiff.getChecklist().size());
        assertEquals("HIGH", aiDiff.getChecklist().get(0).getSeverity());
    }

    @Test
    void aiResumeComparisonResanitizesAssembledDiffAtTheModelBoundary() {
        Env env = createEnv("online-compare-privacy.db");
        var received = new java.util.concurrent.atomic.AtomicReference<String>();
        env.resumeService.setLlmCallerForTesting((system, user, expectJson, timeout) -> {
            received.set(user);
            return null;
        });
        ReflectionTestUtils.invokeMethod(env.resumeService, "runAiOnlineCompare", "Boss",
                "在线内容", "本地内容", List.of("数据分析", "fixture.hr@example.test"),
                List.of("协调项目交付，邮箱 example@example.test"), List.of("当前招呼号码 13800138000"));
        assertNotNull(received.get());
        assertTrue(received.get().contains("数据分析"));
        assertFalse(received.get().contains("fixture.hr@example.test"));
        assertFalse(received.get().contains("example@example.test"));
        assertFalse(received.get().contains("13800138000"));
    }

    @Test
    void optimizeOnlineAdvantageDiagnosesGoldenZoneAndGeneratesZeroFabricationVersions() throws Exception {
        Env env = createEnv("online_resume_advantage.db");
        env.trackService.ensureDefaultTrackExists();

        var track = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营主管")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("电商运营", "直通车"))
                .build());

        var resume = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("测试母版简历")
                .structuredMarkdown("""
                        # 测试母版简历
                        ## 个人优势
                        吃苦耐劳，学习能力强，性格开朗。
                        ## 工作经历
                        6年电商运营主管经验，主导天猫与拼多多店铺增长，年度 GMV 提升 140%。
                        """)
                .draft(ResumeModels.ParsedResumeDraftDto.builder()
                        .userDegree("本科")
                        .yearsOfExperience(6)
                        .coreSkills(List.of("电商运营", "直通车投放", "数据分析"))
                        .projects(List.of(ResumeModels.ParsedResumeProjectDto.builder()
                                .name("天猫旗舰店增长")
                                .highlights(List.of("主导大促活动使年度 GMV 提升 140%"))
                                .build()))
                        .build())
                .build());

        // 1. 0-Key 模式：4 项诊断 + 本地精炼版
        var localRes = env.resumeService.optimizeOnlineAdvantage(
                resume.resume().getId(),
                ResumeModels.OptimizeAdvantageRequest.builder().trackId(track.getId()).useAi(false).build()
        );
        assertEquals("LOCAL_RULE", localRes.getMode());
        assertEquals("电商运营主管", localRes.getTargetTrackName());
        assertTrue(localRes.getDiagnosticChecks().stream().anyMatch(s -> s.contains("偏短")));
        assertTrue(localRes.getDiagnosticChecks().stream().anyMatch(s -> s.contains("量化成果")));
        assertTrue(localRes.getDiagnosticChecks().stream().anyMatch(s -> s.contains("空泛")));
        assertEquals(1, localRes.getVersions().size());
        assertEquals(localRes.getVersions().get(0).getText().length(), localRes.getVersions().get(0).getCharCount());
        assertTrue(localRes.getVersions().get(0).getText().contains("140%"));

        // 2. AI 双版本模式
        env.resumeService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> new AiService.AiChatResult(
                """
                {"versions":[
                  {"label":"稳健实战版","styleTag":"全链路 · 靠谱落地","text":"本科，6年电商运营主管一线实战，精通直通车投放与数据分析，独立操盘天猫与拼多多店铺全链路增长，主导大促实现年度GMV提升140%。","highlights":["年限+方向首句前置","140%真实指标"]},
                  {"label":"结果量化版","styleTag":"数据前置 · 高回复率","text":"6年电商运营主管，曾主导天猫旗舰店大促实现年度GMV提升140%；擅长直通车精细化投放与数据分析复盘，具备成熟店铺从0到1落地能力。","highlights":["结果先行抓HR眼球"]}
                ]}
                """,
                "mock-adv-model",
                "chat/completions",
                140, 90, 230, 180L
        ));
        var aiRes = env.resumeService.optimizeOnlineAdvantage(
                resume.resume().getId(),
                ResumeModels.OptimizeAdvantageRequest.builder().trackId(track.getId()).useAi(true).build()
        );
        assertEquals("AI_POLISHED", aiRes.getMode());
        assertEquals("mock-adv-model", aiRes.getModelUsed());
        assertEquals(2, aiRes.getVersions().size());
        assertEquals("稳健实战版", aiRes.getVersions().get(0).getLabel());
        assertEquals("结果量化版", aiRes.getVersions().get(1).getLabel());
        assertEquals(aiRes.getVersions().get(0).getText().length(), aiRes.getVersions().get(0).getCharCount());
    }

    @Test
    void resolveExecutionTracksScopesToRequestedSubsetAndParsesTrackIds() throws Exception {
        Env env = createEnv("scoped_quick_scan_tracks.db");
        env.trackService.ensureDefaultTrackExists();

        JobTrackDto opsTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("运维工程师")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("运维工程师"))
                .build());
        JobTrackDto ecomTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("国内电商运营")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("国内电商运营"))
                .build());
        JobTrackDto pddTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("拼多多运营")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("拼多多运营"))
                .build());

        var scope = JobTrackService.parseRequestedTrackIds(Map.of(
                "trackIds", List.of(ecomTrack.getId(), String.valueOf(pddTrack.getId()), ecomTrack.getId())), null);
        assertEquals(JobTrackService.TrackIdScope.State.VALID, scope.state());
        assertEquals(List.of(ecomTrack.getId(), pddTrack.getId()), scope.ids());
        assertTrue(JobTrackService.parseRequestedTrackIds(Map.of(
                "trackIds", List.of(ecomTrack.getId(), "bad")), String.valueOf(pddTrack.getId())).isInvalid());

        var singleSubset = env.trackService.resolveExecutionTracksForIds("boss", List.of(ecomTrack.getId()));
        assertEquals(List.of(ecomTrack.getId()), singleSubset.stream().map(JobTrackEntity::getId).toList(),
                "新手向导仅选 1 个方向时，快扫不得误扫其他已绑定方向");

        var multiSubset = env.trackService.resolveExecutionTracksForIds("boss", List.of(ecomTrack.getId(), pddTrack.getId()));
        assertEquals(List.of(ecomTrack.getId(), pddTrack.getId()), multiSubset.stream().map(JobTrackEntity::getId).toList(),
                "传入多方向子集时应严格只执行指定子集");

        var fullTracks = env.trackService.resolveExecutionTracksForIds("boss", null);
        assertEquals(3, fullTracks.size(), "未指定子集时应照常覆盖全部启用方向");
        assertTrue(env.trackService.hasExecutableTracks("boss", List.of(opsTrack.getId())));
        assertFalse(env.trackService.hasExecutableTracks("boss", List.of(999999L)));
    }

    @Test
    void twoStageOnlineResumeSyncPersistsSanitizedLocalCopyBeforeAiAndSurvivesAiException() throws Exception {
        ResumeParserService parser = new ResumeParserService(null, null);
        Env env = createEnv("two_stage_resume_sync.db", parser);
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(onlineProvider()));

        java.util.List<String> stages = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean localSavedBeforeAi = new java.util.concurrent.atomic.AtomicBoolean(false);
        parser.setLlmCallerForTesting((sys, user, json, timeout) -> {
            // 在大模型调用尚未返回前，脱敏本机版必须已经安全落库
            var rows = env.resumeService.listResumes();
            localSavedBeforeAi.set(rows.size() == 1
                    && ResumeModels.PARSE_LOCAL_RULE.equals(rows.getFirst().getParseMode()));
            return new AiService.AiChatResult(
                    """
                    {
                      "userDegree": "本科",
                      "yearsOfExperience": 4,
                      "suggestedTargetLevels": ["MID"],
                      "suggestedTargetRoles": ["电商运营"],
                      "coreSkills": ["电商运营", "用户研究"],
                      "bonusSkills": ["效果追踪"],
                      "homeCity": "南宁",
                      "summaryText": "4年电商运营与用户研究经验，擅长效果追踪。",
                      "structuredMarkdown": "# 在线简历\\n## 核心技能\\n- 电商运营、用户研究、效果追踪"
                    }
                    """,
                    "test-model",
                    "chat/completions",
                    100,
                    80,
                    180,
                    120L
            );
        });

        var result = env.resumeService.syncPlatformOnlineResume("boss", true, p -> stages.add(p.stage()));
        assertTrue(result.success());
        assertTrue(localSavedBeforeAi.get(), "AI 调用期间数据库必须已保存脱敏本机版简历");
        assertEquals(List.of("FETCHING", "SAVED_LOCAL", "AI_PARSING"), stages);
        assertEquals(ResumeModels.PARSE_AI_STRUCTURED, result.resume().getParseMode());
        assertEquals(1, env.resumeService.countMasterResumes());

        // 若新内容在 AI 整理阶段抛出未捕获异常，阶段一写入的脱敏本机版仍应保留并返回 success=true
        ResumeParserService throwingParser = mock(ResumeParserService.class);
        ResumeParserService localFallback = new ResumeParserService(null, null);
        when(throwingParser.isAiConfigured()).thenReturn(true);
        when(throwingParser.parse(anyString(), eq(false)))
                .thenAnswer(inv -> localFallback.parse(inv.getArgument(0), false));
        when(throwingParser.parse(anyString(), eq(true)))
                .thenThrow(new RuntimeException("simulated llm crash"));
        Env crashEnv = createEnv("two_stage_resume_crash.db", throwingParser);
        crashEnv.resumeService.setPlatformResumeProvidersForTesting(List.of(onlineProvider()));

        var survived = crashEnv.resumeService.syncPlatformOnlineResume("boss", true);
        assertTrue(survived.success());
        assertNotNull(survived.resume());
        assertEquals(ResumeModels.PARSE_LOCAL_RULE, survived.resume().getParseMode());
        assertTrue(survived.message().contains("本机"));
        assertEquals(1, crashEnv.resumeService.countMasterResumes());
    }

    @Test
    void platformResumeAiWritePreservesEditsMadeWhileAiWasRunning() throws Exception {
        ResumeParserService parser = aiReadyResumeParser();
        Env env = createEnv("online_resume_ai_edit.db", parser);
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(onlineProvider()));
        when(parser.parse(anyString(), eq(true))).thenAnswer(invocation -> {
            var baseline = env.resumeService.listResumes().getFirst();
            env.resumeService.updateResumeContent(baseline.getId(), ResumeModels.UpdateResumeContentRequest.builder()
                    .title("我的最新简历")
                    .structuredMarkdown("# 我的最新简历\n手动补充了用户研究经历。")
                    .build());
            return structuredAiParse();
        });

        var result = env.resumeService.syncPlatformOnlineResume("boss", true);
        assertTrue(result.success(), result.message());
        assertTrue(result.message().contains("已保留最新版本"));
        assertEquals("我的最新简历", result.resume().getTitle());
        var current = env.resumeMapper.selectById(result.resume().getId());
        assertTrue(current.getStructuredMarkdown().contains("手动补充了用户研究经历"));
        assertNotEquals(ResumeModels.PARSE_AI_STRUCTURED, current.getParseMode());
        assertEquals(1, env.resumeService.countMasterResumes());
    }

    @Test
    void platformResumeAiWriteDoesNotRecreateADeletedResume() throws Exception {
        ResumeParserService parser = aiReadyResumeParser();
        Env env = createEnv("online_resume_ai_delete.db", parser);
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(onlineProvider()));
        when(parser.parse(anyString(), eq(true))).thenAnswer(invocation -> {
            var baseline = env.resumeService.listResumes().getFirst();
            env.resumeService.deleteResume(baseline.getId());
            return structuredAiParse();
        });

        var result = env.resumeService.syncPlatformOnlineResume("boss", true);
        assertFalse(result.success());
        assertTrue(result.message().contains("删除了这份简历"));
        assertNull(result.resume());
        assertTrue(env.resumeService.listResumes().isEmpty());
    }

    private static ResumeParserService aiReadyResumeParser() {
        ResumeParserService parser = mock(ResumeParserService.class);
        ResumeParserService local = new ResumeParserService(null, null);
        when(parser.isAiConfigured()).thenReturn(true);
        when(parser.parse(anyString(), eq(false))).thenAnswer(invocation -> local.parse(invocation.getArgument(0), false));
        return parser;
    }

    private static ResumeParserService.ParseResult structuredAiParse() {
        return new ResumeParserService.ParseResult(ResumeModels.PARSE_AI_STRUCTURED, "test-model",
                ResumeModels.ParsedResumeDraftDto.builder()
                        .structuredMarkdown("# AI 整理版\n电商运营与用户研究。")
                        .build(),
                List.of(), false);
    }

    @Test
    void onboardingTaskServiceDeduplicatesAsyncSyncAndChainsAutoFill() throws Exception {
        Env env = createEnv("onboarding_task_service.db");
        var ecom = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("电商运营"))
                .build());
        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger fetchCount = new java.util.concurrent.atomic.AtomicInteger(0);
        PlatformResumeProvider slowProvider = new PlatformResumeProvider() {
            @Override
            public boolean supportsResumeSync(String platform) {
                return ScoringModels.PLATFORM_BOSS.equals(platform);
            }

            @Override
            public PlatformResumeFetchResult fetchOnlineResume(String platform) {
                fetchCount.incrementAndGet();
                fetchStarted.countDown();
                try {
                    releaseFetch.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return PlatformResumeFetchResult.success(
                        platform, "ok", "Boss在线简历",
                        "# 电商运营\n5年电商运营、数据分析、用户运营、活动策划经验。", List.of()
                );
            }
        };
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(slowProvider));

        List<OnboardingTaskService.OnboardingTasksSnapshot> emitted = new CopyOnWriteArrayList<>();
        OnboardingTaskService taskService = new OnboardingTaskService(env.resumeService, env.trackService, null, event -> {
            if (event instanceof OnboardingTaskService.OnboardingTaskUpdated updated) {
                emitted.add(updated.snapshot());
            }
        });
        try {
            long beforeStart = taskService.getSnapshot().version();
            var first = taskService.startResumeSyncAsync("boss", false, List.of());
            assertTrue(first.accepted());
            assertFalse(first.alreadyRunning());
            assertTrue(fetchStarted.await(5, TimeUnit.SECONDS));

            // 并发二次触发应命中防重锁，不再重复调用 provider，且允许挂载 autoFillTrackIds
            var second = taskService.startResumeSyncAsync("boss", false, List.of(ecom.getId()));
            assertTrue(second.alreadyRunning());
            assertEquals(1, fetchCount.get());

            // 运行中 dismiss 不得清掉进行中的任务
            taskService.dismissCompleted("all", null);
            assertTrue(taskService.getSnapshot().resumeSyncs().get("boss").running());

            releaseFetch.countDown();
            long deadline = System.currentTimeMillis() + 10_000L;
            while (System.currentTimeMillis() < deadline) {
                var snap = taskService.getSnapshot();
                if (snap.latestResumeSync() != null && !snap.latestResumeSync().running()
                        && snap.smartFill() != null && !snap.smartFill().running()) {
                    break;
                }
                Thread.sleep(50);
            }
            var finalSnap = taskService.getSnapshot();
            assertEquals(1, fetchCount.get());
            assertEquals(OnboardingTaskService.STAGE_DONE, finalSnap.latestResumeSync().stage());
            assertNotNull(finalSnap.smartFill());
            assertEquals(OnboardingTaskService.STAGE_DONE, finalSnap.smartFill().stage());
            assertNotNull(finalSnap.smartFill().result());

            // 完成后可被 dismiss 清理
            var afterDismiss = taskService.dismissCompleted("all", null);
            assertTrue(afterDismiss.resumeSyncs().isEmpty());
            assertNull(afterDismiss.smartFill());
            assertTrue(emitted.getFirst().version() > beforeStart);
            for (int i = 1; i < emitted.size(); i++) {
                assertTrue(emitted.get(i).version() > emitted.get(i - 1).version());
            }
            assertEquals(afterDismiss.version(), emitted.getLast().version());
        } finally {
            ReflectionTestUtils.invokeMethod(taskService, "shutdown");
        }
    }

    @Test
    void onboardingAutoFillReportsBusyOnCompletionAndOnLateAttachment() throws Exception {
        Env env = createEnv("onboarding_autofill_busy.db");
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(onlineProvider()));
        JobTrackService fillingTracks = mock(JobTrackService.class);
        CountDownLatch fillStarted = new CountDownLatch(1);
        CountDownLatch releaseFill = new CountDownLatch(1);
        when(fillingTracks.smartFillTracksFromResume(any())).thenAnswer(invocation -> {
            fillStarted.countDown();
            assertTrue(releaseFill.await(10, TimeUnit.SECONDS));
            return SmartFillTracksFromResumeResponse.builder().resumeId(99L).message("已完成").build();
        });

        OnboardingTaskService taskService = new OnboardingTaskService(env.resumeService, fillingTracks, null, null);
        try {
            taskService.startSmartFillAsync(SmartFillTracksFromResumeRequest.builder()
                    .resumeId(99L).trackIds(List.of(1L)).build());
            assertTrue(fillStarted.await(5, TimeUnit.SECONDS));

            var sync = taskService.runResumeSyncBlocking("boss", false, List.of(2L));
            assertTrue(sync.result().success());
            assertEquals(OnboardingTaskService.STAGE_DONE, sync.task().stage());
            assertFalse(sync.task().autoFillRequested());
            assertTrue(sync.task().message().contains("请稍后手动点击一键填充"));

            var late = taskService.attachAutoFillToResumeSync("boss", List.of(2L), false, true);
            assertTrue(late.alreadyCompleted());
            assertFalse(late.triggeredNow());
            assertTrue(late.message().contains("请稍后手动点击一键填充"));
            assertEquals(99L, taskService.getSnapshot().smartFill().resumeId());
            verify(fillingTracks, times(1)).smartFillTracksFromResume(any());
        } finally {
            releaseFill.countDown();
            ReflectionTestUtils.invokeMethod(taskService, "shutdown");
        }
    }

    @Test
    void smartFillPreFiltersCompletedAndDedicatedTracksAndUses90sTimeout() throws Exception {
        Env env = createEnv("smart_fill_prefilter_ai.db");
        var dedicatedResume = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("专属简历").structuredMarkdown("# 专属简历\nPython 后端开发").build()).resume();
        var masterResume = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("电商母版").structuredMarkdown("# 电商母版\n负责电商运营、拼多多运营、数据分析与活动策划。").build()).resume();

        var dedicatedTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("后端开发").resumeId(dedicatedResume.getId()).applyResumeDraft(false).build());
        var populatedTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营").searchKeywords(List.of("电商运营")).build());
        var emptyTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("拼多多运营").searchKeywords(List.of("拼多多运营")).build());

        // 先用本地规则把 populatedTrack 填满核心技能与经历
        env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(masterResume.getId()).trackIds(List.of(populatedTrack.getId())).useAi(false).build());

        List<String> prompts = new java.util.ArrayList<>();
        List<Integer> timeouts = new java.util.ArrayList<>();
        env.trackService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            prompts.add(user);
            timeouts.add(timeout);
            return new AiService.AiChatResult(
                    String.format("""
                            {"tracks":[{"trackId":%d,"relevance":"HIGH","coreSkills":["拼多多运营","数据分析"],"bonusSkills":[],"targetLevels":["MID"],"reason":"经历契合"}]}
                            """, emptyTrack.getId()),
                    "mock-model", "chat/completions", 80, 40, 120, 100L
            );
        });

        // 1. 全是已完善/已绑专属简历的方向 -> 根本不调用 AI
        var skipAll = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(masterResume.getId())
                .trackIds(List.of(dedicatedTrack.getId(), populatedTrack.getId()))
                .useAi(true)
                .overwriteExisting(false)
                .build());
        assertTrue(prompts.isEmpty(), "已完善方向不应触发 AI 调用");
        assertEquals(2, skipAll.getKeptExistingCount());
        assertFalse(skipAll.isAiTimedOutOrFailed());
        assertEquals(0, skipAll.getFallbackCount());
        assertTrue(skipAll.getItems().stream().allMatch(i -> SmartFillTrackItemDto.SOURCE_KEPT_EXISTING.equals(i.getMatchSource())));

        // 2. 混合 3 个方向 -> 只把空白的 emptyTrack 发给 AI，且超时为 90 秒
        var mixed = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(masterResume.getId())
                .trackIds(List.of(dedicatedTrack.getId(), populatedTrack.getId(), emptyTrack.getId()))
                .useAi(true)
                .overwriteExisting(false)
                .build());
        assertEquals(1, prompts.size());
        assertEquals(List.of(90), timeouts);
        assertTrue(prompts.getFirst().contains("拼多多运营"));
        assertFalse(prompts.getFirst().contains("后端开发"), "已绑其他专属简历的方向不应陪跑发给 AI");
        assertFalse(prompts.getFirst().contains("\"trackId\":" + populatedTrack.getId()), "已完善方向不应陪跑发给 AI");
        assertEquals("AI_MATCHED", mixed.getMode());
        assertEquals(1, mixed.getFilledCount());
        assertEquals(2, mixed.getKeptExistingCount());
        var emptyItem = mixed.getItems().stream().filter(i -> emptyTrack.getId().equals(i.getTrackId())).findFirst().orElseThrow();
        assertEquals(SmartFillTrackItemDto.SOURCE_AI_EXTRACTED, emptyItem.getMatchSource());
    }

    @Test
    void smartFillGroundsSkillsAgainstOriginalSanitizedTextWhenMarkdownSummarized() throws Exception {
        Env env = createEnv("smart_fill_raw_grounding.db");
        var created = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("电商简历")
                .structuredMarkdown("# 电商简历\n熟练使用电商数据分析工具与 ERP 系统做复盘。")
                .build()).resume();

        // 模拟第一阶段 AI 改写把具体词精简掉了，但原始 sanitized_text 仍保留真实证据
        var entity = env.resumeMapper.selectById(created.getId());
        entity.setSanitizedText("3年电商运营经验，熟练使用生意参谋、聚水潭 ERP、SQL 做销售复盘。");
        env.resumeMapper.updateById(entity);

        var track = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营").searchKeywords(List.of("电商运营")).build());

        env.trackService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> new AiService.AiChatResult(
                String.format("""
                        {"tracks":[{"trackId":%d,"relevance":"HIGH","coreSkills":["生意参谋","SQL","Kubernetes"],"bonusSkills":["聚水潭"],"targetLevels":[],"reason":"原始简历明确提及"}]}
                        """, track.getId()),
                "mock-model", "chat/completions", 80, 40, 120, 100L
        ));

        var res = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(created.getId()).trackIds(List.of(track.getId())).useAi(true).build());
        assertEquals(1, res.getFilledCount());
        var prof = env.trackService.getProfileForTrack(track.getId());
        assertTrue(prof.getCoreSkills().contains("生意参谋"), "应回源原始 sanitizedText 保留真实技能");
        assertTrue(prof.getCoreSkills().contains("SQL"), "应回源原始 sanitizedText 保留 SQL");
        assertFalse(prof.getCoreSkills().contains("Kubernetes"), "未在任何文本出现的技能仍须过滤");
        assertTrue(prof.getBonusSkills().contains("聚水潭"));
    }

    @Test
    void smartFillReportsPerItemProvenanceForOmittedTrackAndTimeoutFallback() throws Exception {
        Env env = createEnv("smart_fill_provenance.db");
        var resume = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("运营母版")
                .structuredMarkdown("# 运营母版\n负责电商运营、拼多多运营、数据分析。")
                .build()).resume();
        var trackA = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营").searchKeywords(List.of("电商运营")).build());
        var trackB = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("拼多多运营").searchKeywords(List.of("拼多多运营")).build());

        // 1. AI 返回漏掉 trackB -> trackA 标 AI_EXTRACTED，trackB 诚实标 LOCAL_FALLBACK
        env.trackService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> new AiService.AiChatResult(
                String.format("""
                        {"tracks":[{"trackId":%d,"relevance":"HIGH","coreSkills":["电商运营","数据分析"],"bonusSkills":[],"targetLevels":[],"reason":"高度契合"}]}
                        """, trackA.getId()),
                "mock-model", "chat/completions", 80, 40, 120, 100L
        ));
        var partial = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(resume.getId()).trackIds(List.of(trackA.getId(), trackB.getId())).useAi(true).build());
        assertEquals("AI_MATCHED", partial.getMode());
        assertFalse(partial.isAiTimedOutOrFailed());
        assertEquals(1, partial.getFallbackCount());
        var itemA = partial.getItems().stream().filter(i -> trackA.getId().equals(i.getTrackId())).findFirst().orElseThrow();
        var itemB = partial.getItems().stream().filter(i -> trackB.getId().equals(i.getTrackId())).findFirst().orElseThrow();
        assertEquals(SmartFillTrackItemDto.SOURCE_AI_EXTRACTED, itemA.getMatchSource());
        assertEquals(SmartFillTrackItemDto.SOURCE_LOCAL_FALLBACK, itemB.getMatchSource());
        assertNotNull(itemB.getFallbackReason());
        assertTrue(itemB.getFallbackReason().contains("未包含该方向"));

        // 2. AI 超时异常 -> 明确标 aiTimedOutOrFailed=true 与 90 秒超时原因
        env.trackService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            throw new RuntimeException("request failed", new java.net.http.HttpTimeoutException("request timed out"));
        });
        var timedOut = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(resume.getId()).trackIds(List.of(trackA.getId())).useAi(true).overwriteExisting(true).build());
        assertEquals("LOCAL_MATCHED", timedOut.getMode());
        assertTrue(timedOut.isAiTimedOutOrFailed());
        assertNotNull(timedOut.getAiFallbackReason());
        assertTrue(timedOut.getAiFallbackReason().contains("90 秒"));
        assertEquals(1, timedOut.getFallbackCount());
        assertEquals(SmartFillTrackItemDto.SOURCE_LOCAL_FALLBACK, timedOut.getItems().getFirst().getMatchSource());
    }

    @Test
    void reparseResumeWithOverrideTextResanitizesAndReplacesStoredRawText() throws Exception {
        Env env = createEnv("resume_reparse_override.db");
        var uploaded = env.resumeService.uploadResume(
                new org.springframework.mock.web.MockMultipartFile(
                        "file", "cv.txt", "text/plain",
                        "漏网私密代号XYZ\n手机：13800138000\n3年电商运营与数据分析经验，熟悉SQL与Excel。".getBytes(java.nio.charset.StandardCharsets.UTF_8)
                ),
                "本地测试简历",
                false,
                false
        );
        Long id = uploaded.resume().getId();
        assertTrue(uploaded.sanitizedText().contains("漏网私密代号XYZ"));

        String edited = "3年电商运营与拼多多运营经验，熟悉SQL与Excel。\n备用电话：13912345678";
        var reparsed = env.resumeService.reparseResume(id, false, edited);
        assertFalse(reparsed.sanitizedText().contains("漏网私密代号XYZ"), "用户手动删除的敏感词必须移除");
        assertFalse(reparsed.sanitizedText().contains("13912345678"), "核对文本中新出现的手机号必须二次脱敏");
        assertTrue(reparsed.sanitizedText().contains("拼多多运营"));

        assertTrue(reparsed.resume().getMaskedCount() >= 1);

        // 再次无参重解析不得把旧 rawText 里已手动删掉的敏感词复活
        var reparsedAgain = env.resumeService.reparseResume(id, false);
        assertFalse(reparsedAgain.sanitizedText().contains("漏网私密代号XYZ"), "后续重解析绝不能复活已删除的隐私内容");
        assertFalse(reparsedAgain.sanitizedText().contains("13912345678"), "后续重解析绝不能复活已脱敏手机号");
    }

    @Test
    void reviewedResumeTextDoesNotBringBackTheOldProjects() throws Exception {
        Env env = createEnv("reviewed_resume_projects.db");
        var uploaded = uploadResumeText(env, "3 年电商运营经验，负责演示项目代号与销售分析。");
        Long id = uploaded.resume().getId();
        var draft = uploaded.draft();
        draft.setProjects(List.of(ResumeModels.ParsedResumeProjectDto.builder().name("演示项目代号").build()));
        env.resumeService.updateResumeContent(id, ResumeModels.UpdateResumeContentRequest.builder().draft(draft).build());

        assertEquals(1, env.resumeService.reparseResume(id, false).draft().getProjects().size());
        var reviewed = env.resumeService.reparseResume(id, false, "3 年电商运营经验，负责销售分析和报表复核。");
        assertTrue(reviewed.draft().getProjects().isEmpty());
        assertTrue(env.resumeService.extractStructuredProjects(env.resumeMapper.selectById(id)).isEmpty());
        assertFalse(env.resumeMapper.selectById(id).getParsedProfileJson().contains("演示项目代号"));
    }

    @Test
    void reviewedResumeKeepsTheEntireLongSourceAndAcceptsEquivalentVersionFormatting() throws Exception {
        Env env = createEnv("reviewed_resume_long.db");
        var uploaded = uploadResumeText(env, "3 年电商运营经验，熟悉数据分析与用户研究。");
        Long id = uploaded.resume().getId();
        String version = uploaded.resume().getUpdatedAt()
                .format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSSSSS"));
        String longText = "电".repeat(7494) + "最后一条经历";
        assertEquals(7500, longText.length());

        var result = env.resumeService.reparseResume(id, false, longText, version);

        var saved = env.resumeMapper.selectById(id);
        assertEquals(longText, result.sanitizedText());
        assertEquals(longText, saved.getRawText());
        assertEquals(longText, saved.getSanitizedText());
    }

    @Test
    void reviewedResumeRejectsAnOldPreviewBeforeCallingAi() throws Exception {
        ResumeParserService parser = aiReadyResumeParser();
        Env env = createEnv("reviewed_resume_stale.db", parser);
        var uploaded = uploadResumeText(env, "3 年电商运营经验，熟悉数据分析与用户研究。");
        Long id = uploaded.resume().getId();
        String previewVersion = uploaded.resume().getUpdatedAt().toString();
        String newMarkdown = "# 新版简历\n补充了从事用户研究的经历。";
        env.resumeService.updateResumeContent(id, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown(newMarkdown).build());

        var response = new ResumeController(env.resumeService).reparseResume(id, Map.of(
                "useAi", true, "sanitizedText", uploaded.sanitizedText(), "expectedUpdatedAt", previewVersion));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertTrue(response.getBody().get("message").toString().contains("重新核对正文"));
        verify(parser, never()).parse(anyString(), eq(true));
        assertEquals(newMarkdown, env.resumeMapper.selectById(id).getStructuredMarkdown());
    }

    @Test
    void reviewedResumeChecksTheVersionAgainBeforeWritingAiResults() throws Exception {
        ResumeParserService parser = aiReadyResumeParser();
        Env env = createEnv("reviewed_resume_ai_race.db", parser);
        var uploaded = uploadResumeText(env, "3 年电商运营经验，熟悉数据分析与用户研究。");
        Long id = uploaded.resume().getId();
        String newMarkdown = "# 新版简历\n正在 AI 整理时保存了新版内容。";
        when(parser.parse(anyString(), eq(true))).thenAnswer(invocation -> {
            env.resumeService.updateResumeContent(id, ResumeModels.UpdateResumeContentRequest.builder()
                    .structuredMarkdown(newMarkdown).build());
            return structuredAiParse();
        });

        var response = new ResumeController(env.resumeService).reparseResume(id, Map.of(
                "useAi", true, "sanitizedText", uploaded.sanitizedText(),
                "expectedUpdatedAt", uploaded.resume().getUpdatedAt().toString()));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        verify(parser).parse(anyString(), eq(true));
        assertEquals(newMarkdown, env.resumeMapper.selectById(id).getStructuredMarkdown());
    }

    @Test
    void reviewedResumeRejectsStalePreviewEvenWithinSameClockTickOrBackwardClock() throws Exception {
        ResumeParserService parser = aiReadyResumeParser();
        Env env = createEnv("reviewed_resume_coarse_clock.db", parser);
        Clock frozenClock = Clock.fixed(Instant.parse("2026-12-14T12:00:00.123456700Z"), ZoneOffset.UTC);
        env.resumeService.setClockForTesting(frozenClock);

        var uploaded = uploadResumeText(env, "3 年电商运营经验，熟悉数据分析与用户研究。");
        Long id = uploaded.resume().getId();
        LocalDateTime initialUpdatedAt = uploaded.resume().getUpdatedAt();
        String stalePreviewVersion = initialUpdatedAt.toString();

        // 模拟 Windows 粗粒度时钟（0.5–15.6ms）：连续编辑落在同一时钟刻度内，updatedAt 仍须严格递增
        String editedMarkdown = "# 同一时钟刻度保存的新版\n补充了活动复盘经验。";
        var updated = env.resumeService.updateResumeContent(id, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown(editedMarkdown).build());
        assertTrue(updated.resume().getUpdatedAt().isAfter(initialUpdatedAt));

        var controller = new ResumeController(env.resumeService);
        var staleResp = controller.reparseResume(id, Map.of(
                "useAi", true, "sanitizedText", uploaded.sanitizedText(), "expectedUpdatedAt", stalePreviewVersion));
        assertEquals(HttpStatus.CONFLICT, staleResp.getStatusCode());
        assertTrue(staleResp.getBody().get("message").toString().contains("重新核对正文"));
        verify(parser, never()).parse(anyString(), eq(true));
        assertEquals(editedMarkdown, env.resumeMapper.selectById(id).getStructuredMarkdown());

        // 同一固定时钟下模拟 AI 执行期间并发保存：写回前二次校验也必须稳定命中 409
        String raceMarkdown = "# AI 整理期间并发保存的新版\n补充了渠道投放指标。";
        LocalDateTime beforeRaceUpdatedAt = updated.resume().getUpdatedAt();
        when(parser.parse(anyString(), eq(true))).thenAnswer(invocation -> {
            env.resumeService.updateResumeContent(id, ResumeModels.UpdateResumeContentRequest.builder()
                    .structuredMarkdown(raceMarkdown).build());
            return structuredAiParse();
        });
        var raceResp = controller.reparseResume(id, Map.of(
                "useAi", true, "sanitizedText", uploaded.sanitizedText(),
                "expectedUpdatedAt", beforeRaceUpdatedAt.toString()));
        assertEquals(HttpStatus.CONFLICT, raceResp.getStatusCode());
        verify(parser, times(1)).parse(anyString(), eq(true));
        assertEquals(raceMarkdown, env.resumeMapper.selectById(id).getStructuredMarkdown());

        // 模拟 NTP 系统时钟回拨 10 秒：元数据更新仍须严格推进版本并拦截旧版预览
        LocalDateTime afterRaceUpdatedAt = env.resumeMapper.selectById(id).getUpdatedAt();
        env.resumeService.setClockForTesting(Clock.fixed(Instant.parse("2026-12-14T11:59:50Z"), ZoneOffset.UTC));
        var metaUpdated = env.resumeService.updateResumeMetadata(id, "时钟回拨后重命名", null, null);
        assertTrue(metaUpdated.getUpdatedAt().isAfter(afterRaceUpdatedAt));

        var afterBackwardResp = controller.reparseResume(id, Map.of(
                "useAi", true, "sanitizedText", uploaded.sanitizedText(),
                "expectedUpdatedAt", afterRaceUpdatedAt.toString()));
        assertEquals(HttpStatus.CONFLICT, afterBackwardResp.getStatusCode());
        verify(parser, times(1)).parse(anyString(), eq(true));
    }

    @Test
    void smartFillRetryMergesOneDirectionAndKeepsAnotherResumeBinding() throws Exception {
        Env env = createEnv("smart_fill_retry_merge.db");
        var uploaded = uploadResumeText(env, "3 年电商运营经验，负责拼多多运营、客户支持和数据分析。");
        Long resumeId = uploaded.resume().getId();
        Long firstId = env.trackService.createTrack(CreateJobTrackRequest.builder().name("电商运营").build()).getId();
        Long retryId = env.trackService.createTrack(CreateJobTrackRequest.builder().name("拼多多运营").build()).getId();
        Long reboundId = env.trackService.createTrack(CreateJobTrackRequest.builder().name("客户支持").build()).getId();
        List<OnboardingTaskService.SmartFillTaskSnapshot> events = new CopyOnWriteArrayList<>();
        OnboardingTaskService tasks = new OnboardingTaskService(env.resumeService, env.trackService, null, event -> {
            if (event instanceof OnboardingTaskService.OnboardingTaskUpdated updated && updated.snapshot().smartFill() != null) {
                events.add(updated.snapshot().smartFill());
            }
        });
        try {
            env.trackService.setLlmCallerForTesting((sys, user, json, timeout) -> modelTrackResult(firstId, "电商运营", "first-model"));
            var initial = tasks.runSmartFillBlocking(SmartFillTracksFromResumeRequest.builder()
                    .resumeId(resumeId).trackIds(List.of(firstId, retryId, reboundId)).useAi(true).build()).result();
            assertEquals(2, initial.getFallbackCount());

            env.trackService.setLlmCallerForTesting((sys, user, json, timeout) -> modelTrackResult(retryId, "拼多多运营", "retry-model"));
            var retried = tasks.runSmartFillBlocking(SmartFillTracksFromResumeRequest.builder()
                    .resumeId(resumeId).trackIds(List.of(retryId)).useAi(true)
                    .overwriteExisting(true).mergeIntoPrevious(true).build()).result();

            assertEquals(initial, events.stream().filter(event -> event.running() && event.trackIds().equals(List.of(retryId)))
                    .findFirst().orElseThrow().result());
            assertEquals(List.of(firstId, retryId, reboundId), retried.getItems().stream().map(SmartFillTrackItemDto::getTrackId).toList());
            assertEquals(SmartFillTrackItemDto.SOURCE_AI_EXTRACTED, retried.getItems().get(1).getMatchSource());
            assertEquals(1, retried.getFallbackCount());
            assertEquals("retry-model", retried.getModelUsed());

            Long otherResumeId = uploadResumeText(env, "专属客服简历，熟悉客户支持和售后服务。").resume().getId();
            env.trackService.updateTrack(reboundId, UpdateJobTrackRequest.builder().resumeId(otherResumeId).build());
            env.trackService.setLlmCallerForTesting((sys, user, json, timeout) -> {
                fail("已绑定另一份简历的方向不能发给 AI");
                return null;
            });
            var kept = tasks.runSmartFillBlocking(SmartFillTracksFromResumeRequest.builder()
                    .resumeId(resumeId).trackIds(List.of(reboundId)).useAi(true)
                    .overwriteExisting(true).mergeIntoPrevious(true).build()).result();
            assertEquals(otherResumeId, env.trackMapper.selectById(reboundId).getResumeId());
            assertEquals("KEPT_EXISTING", kept.getItems().get(2).getStatus());
            assertEquals(1, kept.getKeptExistingCount());
            assertEquals(0, kept.getFallbackCount());
            assertFalse(kept.isAiTimedOutOrFailed());
            assertNull(kept.getAiFallbackReason());
            assertEquals("AI_MATCHED", kept.getMode());
            assertEquals("retry-model", kept.getModelUsed());

            assertThrows(IllegalArgumentException.class, () -> tasks.runSmartFillBlocking(
                    SmartFillTracksFromResumeRequest.builder().resumeId(resumeId).trackIds(List.of(Long.MAX_VALUE))
                            .useAi(true).overwriteExisting(true).mergeIntoPrevious(true).build()));
            assertEquals(OnboardingTaskService.STAGE_FAILED, tasks.getSnapshot().smartFill().stage());
            assertEquals(kept, tasks.getSnapshot().smartFill().result());
        } finally {
            ReflectionTestUtils.invokeMethod(tasks, "shutdown");
        }
    }

    @Test
    void smartFillDoesNotReviveDirectionsAndSkillsRemovedFromEditedMarkdown() throws Exception {
        Env env = createEnv("smart_fill_edited_resume.db");
        var uploaded = uploadResumeText(env, "曾担任后端架构师，负责 Kubernetes、微服务架构和后端研发。");
        Long resumeId = uploaded.resume().getId();
        Long trackId = env.trackService.createTrack(CreateJobTrackRequest.builder().name("后端架构师").build()).getId();
        env.resumeService.updateResumeContent(resumeId, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown("# 电商运营\n负责门店商品和客群调研。").build());
        assertTrue(env.resumeMapper.selectById(resumeId).getSanitizedText().contains("后端架构师"));

        var local = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(resumeId).trackIds(List.of(trackId)).useAi(false).build());
        assertEquals("SKIPPED_CROSS_DOMAIN", local.getItems().getFirst().getStatus());
        assertNull(env.trackMapper.selectById(trackId).getResumeId());

        env.trackService.setLlmCallerForTesting((sys, user, json, timeout) -> modelTrackResult(trackId, "Kubernetes", "mock-model"));
        var ai = env.trackService.smartFillTracksFromResume(SmartFillTracksFromResumeRequest.builder()
                .resumeId(resumeId).trackIds(List.of(trackId)).useAi(true).build());
        assertEquals("SKIPPED_CROSS_DOMAIN", ai.getItems().getFirst().getStatus());
        assertNull(env.trackMapper.selectById(trackId).getResumeId());
    }

    private static UserResumeService.UploadResumeResult uploadResumeText(Env env, String text) throws Exception {
        return env.resumeService.uploadResume(new MockMultipartFile(
                "file", "resume.txt", "text/plain", text.getBytes(StandardCharsets.UTF_8)), null, false, false);
    }

    private static AiService.AiChatResult modelTrackResult(Long trackId, String skill, String model) {
        return new AiService.AiChatResult("""
                {"tracks":[{"trackId":%d,"relevance":"HIGH","coreSkills":["%s"],"bonusSkills":[],"targetLevels":[]}]}
                """.formatted(trackId, skill), model, "chat/completions", 80, 40, 120, 100L);
    }
}
