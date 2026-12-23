package com.zeqi.worker.boss;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.zeqi.application.controller.BossConfigController;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.BossMonitorScheduler;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.PlaywrightUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BossDeliveryAndGreetingTest {

    @Test
    void detectsStoppedHiringAndMarksJobClosedWithoutFailure() {
        BossService bossService = mock(BossService.class);
        Boss boss = new Boss(bossService, null, null);
        BossConfig config = new BossConfig();
        config.setSayHi("您好，期待沟通");
        boss.setConfig(config);

        Page listing = mock(Page.class);
        Page detail = mock(Page.class);
        BrowserContext context = mock(BrowserContext.class);
        Locator statusNodes = mock(Locator.class);
        when(listing.context()).thenReturn(context);
        when(context.newPage()).thenReturn(detail);
        when(detail.url()).thenReturn("https://www.zhipin.com/job_detail/closed123.html");
        when(detail.locator(contains(".job-status"))).thenReturn(statusNodes);
        when(statusNodes.count()).thenReturn(1);
        when(statusNodes.nth(0)).thenReturn(statusNodes);
        when(statusNodes.isVisible()).thenReturn(true);
        when(statusNodes.textContent()).thenReturn("该职位已停止招聘");
        when(bossService.markBossJobClosedWithoutTouchingUpdatedAt(42L)).thenReturn(true);
        boss.setPage(listing);

        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(42L);
        job.setEncryptId("closed123");
        job.setCompanyName("示例科技");
        job.setJobName("产品经理");

        try (var ignored = mockStatic(PlaywrightUtil.class);
             var navigators = mockConstruction(BossChatNavigator.class)) {
            Boss.SingleDeliverResult result = boss.deliverSingleJobWithResult(job, "您好", false, false, null, null, null);
            assertFalse(result.success());
            assertTrue(result.skipped());
            assertTrue(result.jobClosed());
            assertEquals(DeliveryBlock.NONE, result.block());
            assertTrue(result.message().contains("已自动标记为已关闭"));
            verify(bossService).markBossJobClosedWithoutTouchingUpdatedAt(42L);
            verify(bossService, never()).updateDeliveryStatus(anyString(), any(), anyString());
            verify(detail).close();
            verify(navigators.constructed().getFirst()).close();
        }

        // 当本地停招状态回写失败时，文案应诚实区分“已跳过但本地未写完”，不得误报“已自动标记为已关闭”
        BossService failBossService = mock(BossService.class);
        when(failBossService.markBossJobClosedWithoutTouchingUpdatedAt(42L)).thenReturn(false);
        Boss failBoss = new Boss(failBossService, null, null);
        failBoss.setConfig(config);
        failBoss.setPage(listing);
        try (var ignored = mockStatic(PlaywrightUtil.class);
             var navigators = mockConstruction(BossChatNavigator.class)) {
            Boss.SingleDeliverResult failResult = failBoss.deliverSingleJobWithResult(job, "您好", false, false, null, null, null);
            assertTrue(failResult.jobClosed());
            assertTrue(failResult.skipped());
            assertTrue(failResult.message().contains("本地状态回写未完成"),
                    "本地回写失败时不应提示已自动标记为已关闭: " + failResult.message());
            assertFalse(failResult.message().contains("已自动标记为已关闭"));
        }
    }

    @Test
    void recognizesClosedDetailJsonPayloads() {
        assertTrue(Boss.isBossDetailJsonClosed("{\"code\":0,\"zpData\":{\"jobInfo\":{\"invalidStatus\":1,\"jobStatus\":1}}}"));
        assertTrue(Boss.isBossDetailJsonClosed("{\"code\":0,\"zpData\":{\"jobInfo\":{\"invalidStatus\":0,\"jobStatus\":0}}}"));
        assertFalse(Boss.isBossDetailJsonClosed("{\"code\":0,\"zpData\":{\"jobInfo\":{\"invalidStatus\":0,\"jobStatus\":1}}}"));
        assertFalse(Boss.isBossDetailJsonClosed("{\"code\":37,\"zpData\":{}}"));
        assertTrue(Boss.isClosedJobText("Oops! 您访问的页面不存在～ 将于5秒后自动跳转首页"));
        assertTrue(Boss.isClosedJobText("该职位已暂停招聘"));
        assertFalse(Boss.isClosedJobText("立即沟通"));
    }

    @Test
    void bossJobServiceSurfacesImageResumeWarningAndRecordsResumeSentStatus() {
        PlaywrightManager pm = mock(PlaywrightManager.class);
        ConfigService configService = mock(ConfigService.class);
        BossService bossService = mock(BossService.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        Boss bossMock = mock(Boss.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<Boss> bossProvider = mock(ObjectProvider.class);
        when(bossProvider.getObject()).thenReturn(bossMock);

        ApplicationTrackerService trackerService = mock(ApplicationTrackerService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ApplicationTrackerService> trackerProvider = mock(ObjectProvider.class);
        when(trackerProvider.getIfAvailable()).thenReturn(trackerService);

        BossJobService jobService = new BossJobService(pm, configService, bossService, cooldown, bossProvider, null, null);
        ReflectionTestUtils.setField(jobService, "applicationTrackerServiceProvider", trackerProvider);

        BossJobDataEntity entity = new BossJobDataEntity();
        entity.setId(7L);
        entity.setEncryptId("enc7");
        entity.setCompanyName("栖木科技");
        entity.setJobName("运营经理");
        entity.setDeliveryStatus("未投递");

        when(bossService.getBossJobById(7L)).thenReturn(entity);
        when(pm.acquireDeliveryBackgroundPage("boss")).thenReturn(mock(Page.class));
        when(pm.isLoggedIn("boss")).thenReturn(true);
        when(configService.getBossConfig()).thenReturn(new BossConfig());
        when(pm.callTrackingLoginExpiry(eq("boss"), any(), any())).thenAnswer(inv -> {
            java.util.concurrent.Callable<?> task = inv.getArgument(1);
            return task.call();
        });

        // 场景 1：招呼语发出但图片简历未找到上传入口 -> 显式告警，记 NOT_SENT
        when(bossMock.deliverSingleJobWithResult(eq(entity), any(), eq(true), any(), any(), any(), any()))
                .thenReturn(new Boss.SingleDeliverResult(true, false, DeliveryBlock.NONE, null, false, false,
                        Boss.ImageResumeOutcome.FAILED));
        Map<String, Object> warnRes = jobService.deliverSingleJob(7L, "您好", true, false);
        assertEquals(true, warnRes.get("success"));
        assertEquals(true, warnRes.get("imageResumeWarning"));
        assertEquals("FAILED", warnRes.get("imageResumeStatus"));
        assertTrue(String.valueOf(warnRes.get("message")).contains("手动补发图片简历"));
        verify(trackerService).ensureAppliedForBossJob(entity, ApplicationTrackerService.RESUME_NOT_SENT);

        // 场景 1b：图片简历已提交文件但未确认回执（UNCONFIRMED）-> 显式提醒核对勿重发，持久化为图简待核对（UNCONFIRMED）
        when(bossMock.deliverSingleJobWithResult(eq(entity), any(), eq(true), any(), any(), any(), any()))
                .thenReturn(new Boss.SingleDeliverResult(true, false, DeliveryBlock.NONE, null, false, false,
                        Boss.ImageResumeOutcome.UNCONFIRMED));
        Map<String, Object> unconfirmedRes = jobService.deliverSingleJob(7L, "您好", true, false);
        assertEquals(true, unconfirmedRes.get("success"));
        assertEquals(true, unconfirmedRes.get("imageResumeWarning"));
        assertEquals("UNCONFIRMED", unconfirmedRes.get("imageResumeStatus"));
        assertTrue(String.valueOf(unconfirmedRes.get("message")).contains("避免重复发送"));
        verify(trackerService).ensureAppliedForBossJob(entity, ApplicationTrackerService.RESUME_UNCONFIRMED);

        // 场景 2：岗位已停止招聘 -> 标 jobClosed + skipped，不写成「投递失败」
        when(bossMock.deliverSingleJobWithResult(eq(entity), any(), eq(false), any(), any(), any(), any()))
                .thenReturn(new Boss.SingleDeliverResult(false, false, DeliveryBlock.NONE,
                        "Boss 直聘显示该岗位已停止招聘或已下线，已自动标记为已关闭", true, true,
                        Boss.ImageResumeOutcome.NOT_REQUESTED));
        Map<String, Object> closedRes = jobService.deliverSingleJob(7L, "您好", false, false);
        assertEquals(false, closedRes.get("success"));
        assertEquals(true, closedRes.get("jobClosed"));
        assertEquals(true, closedRes.get("skipped"));
        assertEquals("CLOSED_CONFIRMED", closedRes.get("observationStatus"));
        assertEquals("未投递", closedRes.get("deliveryStatus"));

        // 场景 3：图片简历发送成功 -> 无告警，记 IMAGE_SENT
        when(bossMock.deliverSingleJobWithResult(eq(entity), any(), eq(true), any(), any(), any(), any()))
                .thenReturn(new Boss.SingleDeliverResult(true, false, DeliveryBlock.NONE, null, false, false,
                        Boss.ImageResumeOutcome.SENT));
        Map<String, Object> sentRes = jobService.deliverSingleJob(7L, "您好", true, false);
        assertEquals(true, sentRes.get("success"));
        assertEquals(false, sentRes.get("imageResumeWarning"));
        assertEquals("SENT", sentRes.get("imageResumeStatus"));
        assertTrue(String.valueOf(sentRes.get("message")).contains("已附带图片简历"));
        verify(trackerService).ensureAppliedForBossJob(entity, ApplicationTrackerService.RESUME_IMAGE_SENT);
    }

    @Test
    void trackerTracksResumeSentStatusAndUsesChatFirstLabels(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("tracker_resume_status.db"));
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE job_application_tracker (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        platform TEXT NOT NULL,
                        job_key TEXT NOT NULL,
                        source_row_id INTEGER,
                        company_name TEXT,
                        job_name TEXT,
                        stage TEXT NOT NULL DEFAULT 'APPLIED',
                        interview_round TEXT,
                        next_action_at TEXT,
                        salary_notes TEXT,
                        user_notes TEXT,
                        applied_at TEXT,
                        stage_updated_at TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
        }
        new ScoringSchemaInitializer(ds).ensureSchema();

        boolean hasCol = false;
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA table_info('job_application_tracker')")) {
            while (rs.next()) {
                if ("resume_sent_status".equals(rs.getString("name"))) hasCol = true;
            }
        }
        assertTrue(hasCol, "应自动补齐 resume_sent_status 列");

        assertEquals("已打招呼", ApplicationTrackerService.stageLabel("boss", ApplicationTrackerService.STAGE_APPLIED));
        assertEquals("已打招呼", ApplicationTrackerService.stageLabel("liepin", ApplicationTrackerService.STAGE_APPLIED));
        assertEquals("已投递", ApplicationTrackerService.stageLabel("zhilian", ApplicationTrackerService.STAGE_APPLIED));
        assertEquals("已沟通", ApplicationTrackerService.stageLabel("boss", ApplicationTrackerService.STAGE_REPLIED));
        assertEquals("未发简历", ApplicationTrackerService.resumeSentLabel(ApplicationTrackerService.RESUME_NOT_SENT));
        assertEquals("图简待核对", ApplicationTrackerService.resumeSentLabel(ApplicationTrackerService.RESUME_UNCONFIRMED));
        assertEquals("含图简", ApplicationTrackerService.resumeSentLabel(ApplicationTrackerService.RESUME_IMAGE_SENT));
        assertEquals("已发简历", ApplicationTrackerService.resumeSentLabel(ApplicationTrackerService.RESUME_SENT));
        assertTrue(ApplicationTrackerService.resumeSentRank(ApplicationTrackerService.RESUME_NOT_SENT)
                < ApplicationTrackerService.resumeSentRank(ApplicationTrackerService.RESUME_UNCONFIRMED));
        assertTrue(ApplicationTrackerService.resumeSentRank(ApplicationTrackerService.RESUME_UNCONFIRMED)
                < ApplicationTrackerService.resumeSentRank(ApplicationTrackerService.RESUME_IMAGE_SENT));
        assertEquals(ApplicationTrackerService.RESUME_SENT, ApplicationTrackerService.defaultResumeSentStatusForPlatform("zhilian"));
        assertNull(ApplicationTrackerService.defaultResumeSentStatusForPlatform("boss"));

        // 验证自动入轨单向升级 resume_sent_status 且不降级
        JobApplicationTrackerMapper mapper = mock(JobApplicationTrackerMapper.class);
        AtomicReference<JobApplicationTrackerEntity> stored = new AtomicReference<>();
        when(mapper.selectOne(any())).thenAnswer(inv -> stored.get());
        when(mapper.insert(any(JobApplicationTrackerEntity.class))).thenAnswer(inv -> {
            JobApplicationTrackerEntity e = inv.getArgument(0);
            e.setId(1L);
            stored.set(e);
            return 1;
        });
        when(mapper.update(isNull(), any())).thenReturn(1);

        ApplicationTrackerService svc = new ApplicationTrackerService(mapper, null, null);
        BossJobDataEntity bossJob = new BossJobDataEntity();
        bossJob.setId(10L);
        bossJob.setEncryptId("boss_key_1");
        bossJob.setCompanyName("测试公司");
        bossJob.setJobName("前端工程师");

        ApplicationTrackerDto first = svc.ensureAppliedForBossJob(bossJob, ApplicationTrackerService.RESUME_NOT_SENT);
        assertEquals("已打招呼", first.getStageLabel());
        assertEquals("NOT_SENT", first.getResumeSentStatus());
        assertEquals("未发简历", first.getResumeSentLabel());

        ApplicationTrackerDto pendingCheck = svc.ensureAppliedForBossJob(bossJob, ApplicationTrackerService.RESUME_UNCONFIRMED);
        assertEquals("UNCONFIRMED", pendingCheck.getResumeSentStatus());
        assertEquals("图简待核对", pendingCheck.getResumeSentLabel());

        ApplicationTrackerDto upgraded = svc.ensureAppliedForBossJob(bossJob, ApplicationTrackerService.RESUME_IMAGE_SENT);
        assertEquals("IMAGE_SENT", upgraded.getResumeSentStatus());
        assertEquals("含图简", upgraded.getResumeSentLabel());

        // 再次仅文字或待核对绝不降级已发送的图简状态
        ApplicationTrackerDto keptAfterNotSent = svc.ensureAppliedForBossJob(bossJob, ApplicationTrackerService.RESUME_NOT_SENT);
        assertEquals("IMAGE_SENT", keptAfterNotSent.getResumeSentStatus());
        ApplicationTrackerDto keptAfterUnconfirmed = svc.ensureAppliedForBossJob(bossJob, ApplicationTrackerService.RESUME_UNCONFIRMED);
        assertEquals("IMAGE_SENT", keptAfterUnconfirmed.getResumeSentStatus());
    }

    @Test
    void bossConfigControllerSavesGlobalOrTrackDefaultSayHiSafely() {
        BossService bossService = mock(BossService.class);
        BossResumeImageService imgService = mock(BossResumeImageService.class);
        BossMonitorScheduler scheduler = mock(BossMonitorScheduler.class);
        JobTrackService trackService = mock(JobTrackService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<JobTrackService> trackProvider = mock(ObjectProvider.class);
        when(trackProvider.getIfAvailable()).thenReturn(trackService);

        BossConfigController controller = new BossConfigController(bossService, imgService, scheduler);
        ReflectionTestUtils.setField(controller, "jobTrackServiceProvider", trackProvider);

        // 1. 空白拦截
        var bad = controller.saveDefaultSayHi(Map.of("sayHi", "   "));
        assertEquals(HttpStatus.BAD_REQUEST, bad.getStatusCode());

        // 2. 全局默认保存：仅写入 sayHi，不碰其他字段，且不重置风控暂停（resetRiskPause=false）
        var globalResp = controller.saveDefaultSayHi(Map.of("sayHi", "您好，我有 5 年相关经验，方便进一步沟通吗？", "scope", "global"));
        assertEquals(HttpStatus.OK, globalResp.getStatusCode());
        ArgumentCaptor<BossConfigEntity> cfgCaptor = ArgumentCaptor.forClass(BossConfigEntity.class);
        verify(bossService).saveOrUpdateFirstSelective(cfgCaptor.capture());
        assertEquals("您好，我有 5 年相关经验，方便进一步沟通吗？", cfgCaptor.getValue().getSayHi());
        assertNull(cfgCaptor.getValue().getAutoGreet());
        verify(scheduler).onConfigUpdated(false);
        verify(scheduler, never()).onConfigUpdated();

        // 3. 方向专属保存
        JobTrackModels.JobTrackDto updatedTrack = JobTrackModels.JobTrackDto.builder()
                .id(3L).name("产品经理").sayHiOverride("您好，关注贵司产品岗").build();
        when(trackService.updateTrack(eq(3L), any())).thenReturn(updatedTrack);
        var trackResp = controller.saveDefaultSayHi(Map.of("sayHi", "您好，关注贵司产品岗", "scope", "track", "trackId", 3));
        assertEquals(HttpStatus.OK, trackResp.getStatusCode());
        assertEquals("track", trackResp.getBody().get("scope"));
        assertTrue(String.valueOf(trackResp.getBody().get("message")).contains("产品经理"));
    }

    @Test
    void sendImageResumeNeverSubmitsFileTwiceWhenReceiptTimesOut(@TempDir Path tempDir) throws Exception {
        java.nio.file.Path fakePng = tempDir.resolve("resume.png");
        java.nio.file.Files.write(fakePng, new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47});

        BossService bossService = mock(BossService.class);
        BossResumeImageService imgService = mock(BossResumeImageService.class);
        when(imgService.getCurrentImagePath()).thenReturn(Optional.of(fakePng));

        Boss boss = new Boss(bossService, null, null);
        ReflectionTestUtils.setField(boss, "bossResumeImageService", imgService);

        Page chatPage = mock(Page.class);
        com.microsoft.playwright.Frame frame = mock(com.microsoft.playwright.Frame.class);
        Locator uploadInput = mock(Locator.class);
        when(chatPage.isClosed()).thenReturn(false);
        when(chatPage.url()).thenReturn("https://www.zhipin.com/web/geek/chat");
        when(chatPage.frames()).thenReturn(List.of(frame));
        when(frame.isDetached()).thenReturn(false);
        when(frame.locator(anyString())).thenReturn(uploadInput);
        when(chatPage.locator(anyString())).thenReturn(uploadInput);
        when(uploadInput.count()).thenReturn(1);
        when(uploadInput.first()).thenReturn(uploadInput);
        String emptyBaseline = "{\"imageCount\":0,\"totalOwnCount\":1,\"totalMessageCount\":1,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":false,\"lastImageKey\":\"\",\"lastImageHistorical\":false,\"imageKeys\":[]}";
        java.util.concurrent.atomic.AtomicBoolean submitted = new java.util.concurrent.atomic.AtomicBoolean(false);
        AtomicReference<String> afterSubmitState = new AtomicReference<>(emptyBaseline);
        when(frame.evaluate(anyString())).thenAnswer(inv -> submitted.get() ? afterSubmitState.get() : emptyBaseline);
        doAnswer(inv -> {
            submitted.set(true);
            throw new RuntimeException("detached frame after submit");
        }).when(uploadInput).setInputFiles(any(java.nio.file.Path.class));

        // 1. 首次提交抛异常且未出现新图片 -> 返回 UNCONFIRMED，且绝不二次调用 setInputFiles
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome outcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, outcome);
            verify(uploadInput, times(1)).setInputFiles(any(java.nio.file.Path.class));
        }

        // 2. 提交抛异常但聊天页新图片气泡标红失败（failed=true）-> 必须返回 FAILED，绝不误判 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        afterSubmitState.set("{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":true,\"status\":\"发送失败\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:new-fail\",\"lastImageHistorical\":false,\"imageKeys\":[\"id:new-fail\"]}");
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome failedOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.FAILED, failedOutcome);
            verify(uploadInput, times(1)).setInputFiles(any(java.nio.file.Path.class));
        }

        // 3. 提交抛异常但新图片仍在上传（sending=true），等待超时未完成 -> 必须返回 UNCONFIRMED，绝不误判 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        afterSubmitState.set("{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":true,\"failed\":false,\"status\":\"上传中\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:new-sending\",\"lastImageHistorical\":false,\"imageKeys\":[\"id:new-sending\"]}");
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome stillSendingOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, stillSendingOutcome);
            verify(uploadInput, times(1)).setInputFiles(any(java.nio.file.Path.class));
        }

        // 4. 新增图片位于历史位置（lastOwnIsImage=false）或带历史标记 -> 绝不能误判为 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        doAnswer(inv -> {
            submitted.set(true);
            return null;
        }).when(uploadInput).setInputFiles(any(java.nio.file.Path.class));
        afterSubmitState.set("{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"已读\",\"rootFound\":true,\"lastOwnIsImage\":false,\"lastImageKey\":\"id:old-hist\",\"lastImageHistorical\":true,\"imageKeys\":[\"id:old-hist\"]}");
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome histOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, histOutcome, "历史聊天图片绝不能误判为本次发送成功");
            verify(uploadInput, times(1)).setInputFiles(any(java.nio.file.Path.class));
        }

        // 5. 仅出现本地 blob: 预览（0 次上传成功响应、无失败标红） -> 必须保持 UNCONFIRMED，绝不误判为 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        afterSubmitState.set("{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:blobonly:30\",\"lastImageMsgId\":\"id:p1\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":true,\"lastImageRemoteUrl\":false,\"imageKeys\":[\"h:blobonly:30\"]}");
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome localPreviewOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, localPreviewOutcome, "仅有本地 blob: 预览且无真实上传成功响应时，绝不能误判为 SENT");
            verify(uploadInput, times(1)).setInputFiles(any(java.nio.file.Path.class));
        }

        // 6. P1-2 回归：本地预览气泡消失后加载出另一条不同消息 ID 的历史图片（0 次上传请求） -> 绝不能误判为 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        java.util.concurrent.atomic.AtomicInteger pollTick = new java.util.concurrent.atomic.AtomicInteger(0);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            int tick = pollTick.incrementAndGet();
            if (tick == 1) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:preview-1\",\"lastImageMsgId\":\"id:preview-1\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":true,\"lastImageRemoteUrl\":false,\"imageKeys\":[\"id:preview-1\"]}";
            }
            if (tick == 2) {
                return emptyBaseline; // 本地预览消失
            }
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"已读\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:hist-9\",\"lastImageMsgId\":\"id:hist-9\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"id:hist-9\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome swappedOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, swappedOutcome,
                    "本地预览消失后出现另一条不同消息 ID 的历史图片，绝不能误判为 SENT");
        }

        // 7. P1-2 回归：本地预览未消失但被不同消息 ID 替代（或非远端空地址） -> 仍必须保持 UNCONFIRMED
        clearInvocations(uploadInput);
        submitted.set(false);
        pollTick.set(0);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            int tick = pollTick.incrementAndGet();
            if (tick == 1) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:preview-2\",\"lastImageMsgId\":\"id:preview-2\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":true,\"lastImageRemoteUrl\":false,\"imageKeys\":[\"id:preview-2\"]}";
            }
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"已读\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:hist-other\",\"lastImageMsgId\":\"id:hist-other\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"id:hist-other\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome diffIdOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, diffIdOutcome,
                    "不同消息 ID 替换本地预览时绝不能误判为 SENT");
        }

        // 8. P1-2 对照：同一消息 ID 由本地 blob: 预览原地转为有效远端 https:// 地址 -> 正常确认为 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        pollTick.set(0);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            int tick = pollTick.incrementAndGet();
            if (tick == 1) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:msg-same\",\"lastImageMsgId\":\"id:msg-same\",\"lastImageDomId\":\"dom:1\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":true,\"lastImageRemoteUrl\":false,\"imageKeys\":[\"id:msg-same\"]}";
            }
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"送达\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:msg-same\",\"lastImageMsgId\":\"id:msg-same\",\"lastImageDomId\":\"dom:1\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"id:msg-same\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome sameIdOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.SENT, sameIdOutcome,
                    "同一消息 ID 由本地预览切换为有效远端地址时应正常确认为 SENT");
        }

        // 9. 无消息 ID 时本地预览（dom:1）被不同 DOM 节点的历史图片（dom:2）原位替代，即便消息数与图片数不变 -> 绝不误判为 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        pollTick.set(0);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            int tick = pollTick.incrementAndGet();
            if (tick == 1) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:blob1:20\",\"lastImageMsgId\":\"\",\"lastImageDomId\":\"dom:1\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":true,\"lastImageRemoteUrl\":false,\"imageKeys\":[\"h:blob1:20\"]}";
            }
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"已读\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:hist2:25\",\"lastImageMsgId\":\"\",\"lastImageDomId\":\"dom:2\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"h:hist2:25\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome noIdDiffDomOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, noIdDiffDomOutcome,
                    "无消息 ID 时不同 DOM 节点替代本地预览，绝不能误判为 SENT");
        }

        // 10. 同一预览转为远端地址后在稳定窗口内消失并被另一条历史图片接替 -> 必须重置发送证据和稳定计数，返回 UNCONFIRMED
        clearInvocations(uploadInput);
        submitted.set(false);
        pollTick.set(0);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            int tick = pollTick.incrementAndGet();
            if (tick == 1) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:blob3:20\",\"lastImageMsgId\":\"\",\"lastImageDomId\":\"dom:1\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":true,\"lastImageRemoteUrl\":false,\"imageKeys\":[\"h:blob3:20\"]}";
            }
            if (tick == 2) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:remote3:25\",\"lastImageMsgId\":\"\",\"lastImageDomId\":\"dom:1\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"h:remote3:25\"]}";
            }
            if (tick == 3) {
                return emptyBaseline; // 气泡消失
            }
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"已读\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:hist4:25\",\"lastImageMsgId\":\"\",\"lastImageDomId\":\"dom:9\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"h:hist4:25\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome replacedAfterRemoteOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, replacedAfterRemoteOutcome,
                    "预览转远端后若气泡消失或被不同历史图接替，必须清空证据并返回 UNCONFIRMED");
        }

        // 11. 对照：无消息 ID 但同一 DOM 节点（dom:1）原地从本地预览转为远端地址并稳定 3 秒 -> 正常确认为 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        pollTick.set(0);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            int tick = pollTick.incrementAndGet();
            if (tick == 1) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:blob5:20\",\"lastImageMsgId\":\"\",\"lastImageDomId\":\"dom:7\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":true,\"lastImageRemoteUrl\":false,\"imageKeys\":[\"h:blob5:20\"]}";
            }
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"送达\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:remote5:25\",\"lastImageMsgId\":\"\",\"lastImageDomId\":\"dom:7\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"h:remote5:25\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome sameDomOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.SENT, sameDomOutcome,
                    "无消息 ID 但同一 DOM 节点原地切换为有效远端地址并稳定时应正常确认为 SENT");
        }

        // 12. P1 回归（复检员核心场景）：发送前已有本人文字，选图后 0 网络上传/0 本地预览/0 sending，随后异步出现带可见「送达」的历史远端图 -> 绝不能误判为 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        pollTick.set(0);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"送达\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:boss-hist-delivered\",\"lastImageMsgId\":\"id:boss-hist-delivered\",\"lastImageDomId\":\"dom:10\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"id:boss-hist-delivered\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome noUploadDeliveredOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, noUploadDeliveredOutcome,
                    "0 上传且无本地预览/发送态跃迁时，即便历史图片可见显示「送达」也绝不能误判为 SENT");
        }

        // 13. 防历史图误判：无上传/无预览跃迁，尾部出现带「已读」的图片（常见于历史旧图） -> 绝不能误判为 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"已读\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:hist-read-1\",\"lastImageMsgId\":\"id:hist-read-1\",\"lastImageDomId\":\"dom:11\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"id:hist-read-1\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome readOnlyHistOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, readOnlyHistOutcome,
                    "无上传与预览跃迁证据时，仅凭历史常见的「已读」绝不能误判为 SENT");
        }

        // 14. 空容器基线（totalOwnCount=0）+ 延迟加载出带「送达」的图片 -> 仍必须保持 UNCONFIRMED，且基础诊断记录纯数字计数
        clearInvocations(uploadInput);
        submitted.set(false);
        String zeroOwnBaseline = "{\"imageCount\":0,\"totalOwnCount\":0,\"totalMessageCount\":0,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":false,\"lastImageKey\":\"\",\"lastImageHistorical\":false,\"imageKeys\":[]}";
        var stableProps = new java.util.Properties();
        stableProps.setProperty("version", "1.2.4");
        var basicDiag = new com.zeqi.application.diagnostics.BrowserDiagnosticsService(
                new com.zeqi.application.diagnostics.DiagnosticLogSanitizer(),
                Optional.of(new org.springframework.boot.info.BuildProperties(stableProps)));
        boss.setDiagnosticsService(basicDiag);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return zeroOwnBaseline;
            return "{\"imageCount\":1,\"totalOwnCount\":1,\"totalMessageCount\":1,\"sending\":false,\"failed\":false,\"status\":\"送达\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:zero-base-1\",\"lastImageMsgId\":\"id:zero-base-1\",\"lastImageDomId\":\"dom:12\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"id:zero-base-1\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome zeroBaseOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, zeroBaseOutcome,
                    "发送前本人消息数为 0（空容器基线）时，绝不能仅凭「送达」误判为 SENT");
            var events = basicDiag.getRecentEvents(10);
            assertTrue(events.stream().anyMatch(ev -> "BOSS_IMAGE_UNCONFIRMED".equals(ev.code())
                    && Long.valueOf(1L).equals(ev.meta().get("statusDelivered"))
                    && Long.valueOf(1L).equals(ev.meta().get("rootFound"))),
                    "正式版基础诊断模式下，图简未确认必须记录脱敏数值事件 BOSS_IMAGE_UNCONFIRMED");
        } finally {
            boss.setDiagnosticsService(null);
        }

        // 15. 预览转远端后连续观察 3 次（约 2 秒）在第 4 次轮询翻红失败 -> 绝不能提前确认 SENT，必须识别为 FAILED
        clearInvocations(uploadInput);
        submitted.set(false);
        pollTick.set(0);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            int tick = pollTick.incrementAndGet();
            if (tick == 1) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:late-fail-1\",\"lastImageMsgId\":\"id:late-fail-1\",\"lastImageDomId\":\"dom:20\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":true,\"lastImageRemoteUrl\":false,\"imageKeys\":[\"id:late-fail-1\"]}";
            }
            if (tick <= 4) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"送达\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:late-fail-1\",\"lastImageMsgId\":\"id:late-fail-1\",\"lastImageDomId\":\"dom:20\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"id:late-fail-1\"]}";
            }
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":true,\"status\":\"发送失败\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:late-fail-1\",\"lastImageMsgId\":\"id:late-fail-1\",\"lastImageDomId\":\"dom:20\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"id:late-fail-1\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome lateFailOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.FAILED, lateFailOutcome,
                    "转远端后仅观察 3 次（约 2 秒）、第 4 次转为发送失败时，必须拦截并返回 FAILED");
        }

        // 16. 同一新气泡预览转远端后亮出「送达」，稳定等待期间 HR 秒读变为「已读」 -> 仍应正常确认为 SENT
        clearInvocations(uploadInput);
        submitted.set(false);
        pollTick.set(0);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            if (!submitted.get()) return emptyBaseline;
            int tick = pollTick.incrementAndGet();
            if (tick == 1) {
                return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:instant-read-1\",\"lastImageMsgId\":\"id:instant-read-1\",\"lastImageDomId\":\"dom:21\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":true,\"lastImageRemoteUrl\":false,\"imageKeys\":[\"id:instant-read-1\"]}";
            }
            String st = tick == 2 ? "送达" : "已读";
            return "{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"" + st + "\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"id:instant-read-1\",\"lastImageMsgId\":\"id:instant-read-1\",\"lastImageDomId\":\"dom:21\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"imageKeys\":[\"id:instant-read-1\"]}";
        });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome readAfterDeliveredOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.SENT, readAfterDeliveredOutcome,
                    "同一新气泡预览转远端后被 HR 秒读为已读并稳定满 3 秒，应正常确认为 SENT");
        }

        // 17. 图片内容魔数/Base64 上传请求识别：仅认真实图片魔数或 Base64 图片头，大体积普通 JSON/普通二进制/遥测请求绝不误判
        byte[] realPngHeader = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D};
        com.microsoft.playwright.Request customPngUpload = mock(com.microsoft.playwright.Request.class);
        when(customPngUpload.method()).thenReturn("POST");
        when(customPngUpload.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/custom-bin-push");
        when(customPngUpload.headers()).thenReturn(Map.of("content-type", "application/x-custom-bin"));
        when(customPngUpload.postDataBuffer()).thenReturn(realPngHeader);
        assertTrue(Boss.isLikelyImageUploadRequest(customPngUpload), "陌生路径携带真实 PNG 魔数头的二进制上传请求应被识别");

        String base64PngJson = "{\"payload\":\"data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
                + "A".repeat(80) + "\"}";
        com.microsoft.playwright.Request realBase64Json = mock(com.microsoft.playwright.Request.class);
        when(realBase64Json.method()).thenReturn("POST");
        when(realBase64Json.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/msg");
        when(realBase64Json.headers()).thenReturn(Map.of("content-type", "application/json"));
        when(realBase64Json.postDataBuffer()).thenReturn(base64PngJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(Boss.isLikelyImageUploadRequest(realBase64Json), "陌生路径携带真实 Base64 图片头的 JSON 载荷应被识别");

        String largePlainSettingsJson = "{\"settings\":\"" + "normal-text-setting-".repeat(260) + "\"}";
        com.microsoft.playwright.Request largePlainJson = mock(com.microsoft.playwright.Request.class);
        when(largePlainJson.method()).thenReturn("POST");
        when(largePlainJson.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/save-settings");
        when(largePlainJson.headers()).thenReturn(Map.of("content-type", "application/json", "content-length", String.valueOf(largePlainSettingsJson.length())));
        when(largePlainJson.postDataBuffer()).thenReturn(largePlainSettingsJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertFalse(Boss.isLikelyImageUploadRequest(largePlainJson), "5KB+ 大体积普通文字 JSON 保存请求绝不能误判为图片上传");

        com.microsoft.playwright.Request largePlainBinary = mock(com.microsoft.playwright.Request.class);
        when(largePlainBinary.method()).thenReturn("POST");
        when(largePlainBinary.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/sync-blob");
        when(largePlainBinary.headers()).thenReturn(Map.of("content-type", "application/x-protobuf", "content-length", "2048"));
        when(largePlainBinary.postDataBuffer()).thenReturn(new byte[2048]);
        assertFalse(Boss.isLikelyImageUploadRequest(largePlainBinary), "2KB 无图片魔数的普通二进制业务请求绝不能误判为图片上传");

        com.microsoft.playwright.Request largeTelemetryLog = mock(com.microsoft.playwright.Request.class);
        when(largeTelemetryLog.method()).thenReturn("POST");
        when(largeTelemetryLog.url()).thenReturn("https://www.zhipin.com/wapi/metrics/report");
        when(largeTelemetryLog.headers()).thenReturn(Map.of("content-type", "application/json", "content-length", "20480"));
        when(largeTelemetryLog.postDataBuffer()).thenReturn(base64PngJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertFalse(Boss.isLikelyImageUploadRequest(largeTelemetryLog), "遥测/日志上报路径绝不能误判为图片上传");

        // 18. 连写前缀 zpupload、multipart 表单体偏移魔数与脱敏样本格式验证
        com.microsoft.playwright.Request zpUploadReq = mock(com.microsoft.playwright.Request.class);
        when(zpUploadReq.method()).thenReturn("POST");
        when(zpUploadReq.url()).thenReturn("https://www.zhipin.com/wapi/zpupload/tiny");
        when(zpUploadReq.headers()).thenReturn(Map.of());
        assertTrue(Boss.isLikelyImageUploadRequest(zpUploadReq), "Boss 连写前缀 /wapi/zpupload/... 必须被识别为上传路径");

        byte[] multipartPrefix = ("------WebKitFormBoundaryDemo123\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"resume.png\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        byte[] multipartWithPng = new byte[multipartPrefix.length + realPngHeader.length];
        System.arraycopy(multipartPrefix, 0, multipartWithPng, 0, multipartPrefix.length);
        System.arraycopy(realPngHeader, 0, multipartWithPng, multipartPrefix.length, realPngHeader.length);
        com.microsoft.playwright.Request multipartMissingHeader = mock(com.microsoft.playwright.Request.class);
        when(multipartMissingHeader.method()).thenReturn("POST");
        when(multipartMissingHeader.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/custom-form");
        when(multipartMissingHeader.headers()).thenReturn(Map.of());
        when(multipartMissingHeader.postDataBuffer()).thenReturn(multipartWithPng);
        assertTrue(Boss.isLikelyImageUploadRequest(multipartMissingHeader),
                "即使 headers() 丢失 content-type，multipart/form-data 表单段内含 PNG 魔数仍必须被识别");

        byte[] plainTextMultipart = ("------WebKitFormBoundaryDemo123\r\n"
                + "Content-Disposition: form-data; name=\"note\"\r\n\r\n"
                + "just plain text form field without any image").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        com.microsoft.playwright.Request plainMultipartReq = mock(com.microsoft.playwright.Request.class);
        when(plainMultipartReq.method()).thenReturn("POST");
        when(plainMultipartReq.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/custom-form");
        when(plainMultipartReq.headers()).thenReturn(Map.of());
        when(plainMultipartReq.postDataBuffer()).thenReturn(plainTextMultipart);
        assertFalse(Boss.isLikelyImageUploadRequest(plainMultipartReq),
                "不含图片 Content-Type 与图片魔数的纯文本 multipart 表单绝不能误判为图片上传");

        com.microsoft.playwright.Request sensitiveUrlReq = mock(com.microsoft.playwright.Request.class);
        when(sensitiveUrlReq.method()).thenReturn("POST");
        when(sensitiveUrlReq.url()).thenReturn("https://www.zhipin.com/wapi/zpchat/123456/secretTokenVeryLongSegmentValue999?uid=888&token=abc");
        when(sensitiveUrlReq.headers()).thenReturn(Map.of("content-type", "application/json"));
        String diagSample = Boss.formatSanitizedPostSample(sensitiveUrlReq, 200);
        assertEquals("POST 200 json www.zhipin.com/wapi/zpchat/*/*", diagSample,
                "详细诊断路径样本必须彻底抹除 query 参数、数字 ID 与长随机段");
    }

    @Test
    void bossUnmarkDeliveredUpdatesOnlyExactPrimaryKeyRow(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("boss_unmark_pk.db").toAbsolutePath().toString().replace('\\', '/'));
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT,
                        encrypt_user_id TEXT,
                        company_name TEXT,
                        job_name TEXT,
                        delivery_status TEXT,
                        updated_at TEXT
                    )
                    """);
            stmt.execute("INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, delivery_status) VALUES (1, 'jobA', NULL, '甲公司', '运营', '已投递')");
            stmt.execute("INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, delivery_status) VALUES (2, 'jobA', 'hr2', '甲公司', '运营', '已投递')");
            stmt.execute("INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, delivery_status) VALUES (3, NULL, NULL, '乙公司', '产品', '已投递')");
        }
        var cfg = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.setEnvironment(new org.apache.ibatis.mapping.Environment("boss-pk-test",
                new org.mybatis.spring.transaction.SpringManagedTransactionFactory(), ds));
        cfg.addMapper(com.zeqi.application.mapper.BossJobDataMapper.class);
        var sqlSession = new org.mybatis.spring.SqlSessionTemplate(
                new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(cfg));
        var jobMapper = sqlSession.getMapper(com.zeqi.application.mapper.BossJobDataMapper.class);

        BossService realBossService = new BossService(null, null, null, null, jobMapper, ds);
        var adapter = new com.zeqi.application.scoring.platform.BossPlatformJobAdapter(realBossService);
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);

        assertTrue(adapter.unmarkDelivered(1L), "按主键撤销缺少 encrypt_user_id 的记录应成功");
        assertEquals("未投递", jdbc.queryForObject("SELECT delivery_status FROM boss_data WHERE id = 1", String.class));
        assertEquals("已投递", jdbc.queryForObject("SELECT delivery_status FROM boss_data WHERE id = 2", String.class),
                "同 encrypt_id 的另一位招聘者岗位绝不能被误改");

        assertTrue(adapter.unmarkDelivered(3L), "按主键撤销缺少 encrypt_id 的记录也应精确成功");
        assertEquals("未投递", jdbc.queryForObject("SELECT delivery_status FROM boss_data WHERE id = 3", String.class));

        assertFalse(adapter.unmarkDelivered(9999L), "不存在的主键应如实返回 false");
    }

    @Test
    void unmarkDeliveredResetsBossStatusAndRespectsTrackerProgressGuard() {
        var adapter = mock(com.zeqi.application.scoring.platform.PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn("boss");
        when(adapter.unmarkDelivered(99L)).thenReturn(true);
        when(adapter.unmarkDelivered(100L)).thenReturn(true);
        var registry = new com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry(List.of(adapter));
        ApplicationTrackerService trackerService = mock(ApplicationTrackerService.class);
        when(trackerService.cleanupTrackerForDeliveryUndo("boss", 99L))
                .thenReturn(ApplicationTrackerService.UndoTrackerOutcome.DELETED);
        when(trackerService.cleanupTrackerForDeliveryUndo("boss", 100L))
                .thenReturn(ApplicationTrackerService.UndoTrackerOutcome.PRESERVED_HAS_PROGRESS);

        var controller = new com.zeqi.application.scoring.controller.ScoringController(
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                trackerService, registry
        );
        // 1. 纯误触空跟进记录 -> 同步清理
        var resp = controller.unmarkPlatformJobDelivered("boss", 99L);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals(true, resp.getBody().get("success"));
        assertEquals("未投递", resp.getBody().get("deliveryStatus"));
        assertEquals(true, resp.getBody().get("trackerRemoved"));
        assertEquals(false, resp.getBody().get("trackerPreserved"));
        assertTrue(String.valueOf(resp.getBody().get("message")).contains("已打招呼"));
        verify(adapter).unmarkDelivered(99L);
        verify(trackerService).cleanupTrackerForDeliveryUndo("boss", 99L);
        verify(trackerService, never()).removeJobTracker(anyString(), anyLong());

        // 2. 已有面试阶段或笔记的岗位 -> 仅撤销投递标记，保留投后档案并明确告知
        var preservedResp = controller.unmarkPlatformJobDelivered("boss", 100L);
        assertEquals(HttpStatus.OK, preservedResp.getStatusCode());
        assertEquals(true, preservedResp.getBody().get("success"));
        assertEquals(false, preservedResp.getBody().get("trackerRemoved"));
        assertEquals(true, preservedResp.getBody().get("trackerPreserved"));
        assertTrue(String.valueOf(preservedResp.getBody().get("message")).contains("已为你保留投后档案"));
    }

    @Test
    void recommendationTrackerFilterSeparatesPendingAndUnconfirmedResumeStatuses() {
        var unmarked = ApplicationTrackerDto.builder().stage(ApplicationTrackerService.STAGE_APPLIED).resumeSentStatus(null).build();
        var notSent = ApplicationTrackerDto.builder().stage(ApplicationTrackerService.STAGE_APPLIED).resumeSentStatus(ApplicationTrackerService.RESUME_NOT_SENT).build();
        var unconfirmed = ApplicationTrackerDto.builder().stage(ApplicationTrackerService.STAGE_APPLIED).resumeSentStatus(ApplicationTrackerService.RESUME_UNCONFIRMED).build();
        var imgSent = ApplicationTrackerDto.builder().stage(ApplicationTrackerService.STAGE_REPLIED).resumeSentStatus(ApplicationTrackerService.RESUME_IMAGE_SENT).build();
        var resumeSent = ApplicationTrackerDto.builder().stage(ApplicationTrackerService.STAGE_INTERVIEWING).resumeSentStatus(ApplicationTrackerService.RESUME_SENT).build();
        var rejected = ApplicationTrackerDto.builder().stage(ApplicationTrackerService.STAGE_REJECTED).resumeSentStatus(ApplicationTrackerService.RESUME_NOT_SENT).build();

        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(
                com.zeqi.application.scoring.service.BossRecommendationService.class, "matchesTrackerFilter", unmarked, "RESUME_NOT_SENT"));
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(
                com.zeqi.application.scoring.service.BossRecommendationService.class, "matchesTrackerFilter", notSent, "RESUME_NOT_SENT"));
        assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(
                com.zeqi.application.scoring.service.BossRecommendationService.class, "matchesTrackerFilter", unconfirmed, "RESUME_NOT_SENT"),
                "「未发简历」与「图简待核对」筛选必须严格分离");
        assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(
                com.zeqi.application.scoring.service.BossRecommendationService.class, "matchesTrackerFilter", rejected, "RESUME_NOT_SENT"));

        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(
                com.zeqi.application.scoring.service.BossRecommendationService.class, "matchesTrackerFilter", unconfirmed, "RESUME_UNCONFIRMED"));
        assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(
                com.zeqi.application.scoring.service.BossRecommendationService.class, "matchesTrackerFilter", notSent, "RESUME_UNCONFIRMED"));

        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(
                com.zeqi.application.scoring.service.BossRecommendationService.class, "matchesTrackerFilter", imgSent, "RESUME_IMAGE_SENT"));
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(
                com.zeqi.application.scoring.service.BossRecommendationService.class, "matchesTrackerFilter", resumeSent, "RESUME_SENT"));
    }

    @Test
    void syncUploadCheckNeverCallsAllHeadersAndReceiptRequiresDeliveryOrRead(@TempDir Path tempDir) throws Exception {
        // 1. onRequest 专用同步识别绝不调用会触发驱动 RPC 的 req.allHeaders()
        com.microsoft.playwright.Request quicklyUploadReq = mock(com.microsoft.playwright.Request.class);
        when(quicklyUploadReq.method()).thenReturn("POST");
        when(quicklyUploadReq.url()).thenReturn("https://www.zhipin.com/wapi/zpupload/quicklyUpload");
        when(quicklyUploadReq.headers()).thenReturn(Map.of("content-type", "application/x-www-form-urlencoded"));
        when(quicklyUploadReq.allHeaders()).thenThrow(new AssertionError("onRequest 同步判定绝不能调用阻塞 RPC allHeaders()"));
        assertTrue(Boss.isLikelyImageUploadRequestSync(quicklyUploadReq),
                "同步判定应仅靠本地 URL/headers 准确命中 /wapi/zpupload/quicklyUpload");
        verify(quicklyUploadReq, never()).allHeaders();

        com.microsoft.playwright.Request nonUploadReq = mock(com.microsoft.playwright.Request.class);
        when(nonUploadReq.method()).thenReturn("POST");
        when(nonUploadReq.url()).thenReturn("https://www.zhipin.com/wapi/zprelation/friend/getGeekFriendList.json");
        when(nonUploadReq.headers()).thenReturn(Map.of("content-type", "application/x-www-form-urlencoded"));
        when(nonUploadReq.allHeaders()).thenThrow(new AssertionError("非上传请求的 onRequest 同步判定也绝不能调用 allHeaders()"));
        assertFalse(Boss.isLikelyImageUploadRequestSync(nonUploadReq));
        verify(nonUploadReq, never()).allHeaders();

        // 2. 复现「中国人寿 seq 201」：quicklyUpload 返回 200 且渲染了 https:// 图片气泡，但始终无「送达/已读」回执 -> 绝不能误判 SENT
        java.nio.file.Path fakePng = tempDir.resolve("resume-beta.png");
        java.nio.file.Files.write(fakePng, new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
        BossService bossService = mock(BossService.class);
        BossResumeImageService imgService = mock(BossResumeImageService.class);
        when(imgService.getCurrentImagePath()).thenReturn(Optional.of(fakePng));

        java.util.Properties betaProps = new java.util.Properties();
        betaProps.setProperty("version", "1.2.6-beta.1");
        var betaDiag = new com.zeqi.application.diagnostics.BrowserDiagnosticsService(
                new com.zeqi.application.diagnostics.DiagnosticLogSanitizer(),
                Optional.of(new org.springframework.boot.info.BuildProperties(betaProps)));
        assertTrue(betaDiag.isDetailedEnabled(), "1.2.6-beta.1 必须默认开启详细诊断模式");

        Boss boss = new Boss(bossService, null, null);
        ReflectionTestUtils.setField(boss, "bossResumeImageService", imgService);
        boss.setDiagnosticsService(betaDiag);

        Page chatPage = mock(Page.class);
        com.microsoft.playwright.Frame frame = mock(com.microsoft.playwright.Frame.class);
        Locator uploadInput = mock(Locator.class);
        when(chatPage.isClosed()).thenReturn(false);
        when(chatPage.url()).thenReturn("https://www.zhipin.com/web/geek/chat");
        when(chatPage.frames()).thenReturn(List.of(frame));
        when(frame.isDetached()).thenReturn(false);
        when(frame.locator(anyString())).thenReturn(uploadInput);
        when(chatPage.locator(anyString())).thenReturn(uploadInput);
        when(uploadInput.count()).thenReturn(1);
        when(uploadInput.first()).thenReturn(uploadInput);

        List<java.util.function.Consumer<com.microsoft.playwright.Request>> reqListeners = new java.util.ArrayList<>();
        List<java.util.function.Consumer<com.microsoft.playwright.Response>> respListeners = new java.util.ArrayList<>();
        doAnswer(inv -> { reqListeners.add(inv.getArgument(0)); return null; }).when(chatPage).onRequest(any());
        doAnswer(inv -> { respListeners.add(inv.getArgument(0)); return null; }).when(chatPage).onResponse(any());
        doAnswer(inv -> { reqListeners.remove(inv.getArgument(0)); return null; }).when(chatPage).offRequest(any());
        doAnswer(inv -> { respListeners.remove(inv.getArgument(0)); return null; }).when(chatPage).offResponse(any());

        String emptyBaseline = "{\"imageCount\":0,\"totalOwnCount\":1,\"totalMessageCount\":1,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":false,\"lastImageKey\":\"\",\"lastImageHistorical\":false,\"imageKeys\":[]}";
        java.util.concurrent.atomic.AtomicBoolean submitted = new java.util.concurrent.atomic.AtomicBoolean(false);
        AtomicReference<String> afterSubmitState = new AtomicReference<>(emptyBaseline);
        when(frame.evaluate(anyString())).thenAnswer(inv -> {
            String script = inv.getArgument(0);
            if (script.contains("visibleNoticeCount")) {
                return "{\"lastImgLoaded\":true,\"lastImgWidth\":800,\"bubbleClasses\":\"message-item|item-myself|message-content\",\"visibleNoticeCount\":0,\"toastCategory\":\"none\"}";
            }
            return submitted.get() ? afterSubmitState.get() : emptyBaseline;
        });

        // 模拟真实重入/乱序：onResponse 甚至早于 onRequest 触发，验证 completedUploads 防重入，inFlightAtEnd 必为 0
        doAnswer(inv -> {
            submitted.set(true);
            com.microsoft.playwright.Response fakeResp = mock(com.microsoft.playwright.Response.class);
            when(fakeResp.request()).thenReturn(quicklyUploadReq);
            when(fakeResp.status()).thenReturn(200);
            for (var l : List.copyOf(respListeners)) l.accept(fakeResp);
            for (var l : List.copyOf(reqListeners)) l.accept(quicklyUploadReq);
            return null;
        }).when(uploadInput).setInputFiles(any(java.nio.file.Path.class));

        // 2a. 无送达回执（status=""）-> 必须返回 UNCONFIRMED，且 inFlightAtEnd=0、statusBucket="empty"
        afterSubmitState.set("{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:cdn-1:40\",\"lastImageMsgId\":\"id:msg-201\",\"lastImageDomId\":\"dom:201\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"lastSrcScheme\":\"https\",\"imageKeys\":[\"h:cdn-1:40\"]}");
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome noReceiptOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.UNCONFIRMED, noReceiptOutcome,
                    "仅 HTTP quicklyUpload 200 与 https 乐观气泡但无送达/已读回执时，绝不能误判为 SENT");
            var ev = betaDiag.getRecentEvents(1).getFirst();
            assertEquals("BOSS_IMAGE_RECEIPT", ev.code());
            assertEquals("UNCONFIRMED", ev.meta().get("outcome"));
            assertEquals(0, ((Number) ev.meta().get("inFlightAtEnd")).intValue(),
                    "即使 onResponse 先于 onRequest 到达，completedUploads 也必须确保 inFlightAtEnd 归零");
            assertEquals("empty", ev.meta().get("statusBucket"));
            assertEquals(Boolean.TRUE, ev.meta().get("observedUploadOk"));
            assertTrue(String.valueOf(ev.meta().get("uploadSamples")).contains("quicklyUpload"));
            assertEquals("message-item|item-myself|message-content", ev.meta().get("lastBubbleClasses"));
        }

        // 2b. 同一流程有明确「送达」回执 -> 必须快速返回 SENT，且 inFlightAtEnd=0、statusBucket="delivered"
        submitted.set(false);
        afterSubmitState.set("{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"送达\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:cdn-2:40\",\"lastImageMsgId\":\"id:msg-205\",\"lastImageDomId\":\"dom:205\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"lastSrcScheme\":\"https\",\"imageKeys\":[\"h:cdn-2:40\"]}");
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome deliveredOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.SENT, deliveredOutcome,
                    "上传成功且读到「送达」且 inFlight 清零后，必须确认为 SENT");
            var ev = betaDiag.getRecentEvents(1).getFirst();
            assertEquals("SENT", ev.meta().get("outcome"));
            assertEquals(0, ((Number) ev.meta().get("inFlightAtEnd")).intValue());
            assertEquals("delivered", ev.meta().get("statusBucket"));
        }

        // 2c. HR 秒读直接变为「已读」+ 上传成功 -> 也必须正常确认为 SENT
        submitted.set(false);
        afterSubmitState.set("{\"imageCount\":1,\"totalOwnCount\":2,\"totalMessageCount\":2,\"sending\":false,\"failed\":false,\"status\":\"已读\",\"rootFound\":true,\"lastOwnIsImage\":true,\"lastImageKey\":\"h:cdn-3:40\",\"lastImageMsgId\":\"id:msg-206\",\"lastImageDomId\":\"dom:206\",\"lastImageHistorical\":false,\"lastImageLocalPreview\":false,\"lastImageRemoteUrl\":true,\"lastSrcScheme\":\"https\",\"imageKeys\":[\"h:cdn-3:40\"]}");
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome readOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.SENT, readOutcome,
                    "上传成功且 HR 秒读显示「已读」时也必须正常确认为 SENT");
            var ev = betaDiag.getRecentEvents(1).getFirst();
            assertEquals("SENT", ev.meta().get("outcome"));
            assertEquals("read", ev.meta().get("statusBucket"));
        }

        // 3. 找不到上传控件（target == null）时，在 Beta 详诊模式下必须记录 locateStage=not_found 的 FAILED 事件
        when(uploadInput.count()).thenReturn(0);
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome noInputOutcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.FAILED, noInputOutcome);
            var ev = betaDiag.getRecentEvents(1).getFirst();
            assertEquals("BOSS_IMAGE_RECEIPT", ev.code());
            assertEquals("FAILED", ev.meta().get("outcome"));
            assertEquals("not_found", ev.meta().get("locateStage"));
        }
    }

    @Test
    void halfOpenDeadBossChatWsAbortsImageUploadWithoutCallingSetInputFiles(@TempDir Path tempDir) throws Exception {
        java.nio.file.Path fakePng = tempDir.resolve("resume-ws-guard.png");
        java.nio.file.Files.write(fakePng, new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
        BossService bossService = mock(BossService.class);
        BossResumeImageService imgService = mock(BossResumeImageService.class);
        when(imgService.getCurrentImagePath()).thenReturn(Optional.of(fakePng));

        java.util.Properties betaProps = new java.util.Properties();
        betaProps.setProperty("version", "1.2.6-beta.1");
        var betaDiag = new com.zeqi.application.diagnostics.BrowserDiagnosticsService(
                new com.zeqi.application.diagnostics.DiagnosticLogSanitizer(),
                Optional.of(new org.springframework.boot.info.BuildProperties(betaProps)));

        Boss boss = new Boss(bossService, null, null);
        ReflectionTestUtils.setField(boss, "bossResumeImageService", imgService);
        boss.setDiagnosticsService(betaDiag);

        Page chatPage = mock(Page.class);
        com.microsoft.playwright.Frame frame = mock(com.microsoft.playwright.Frame.class);
        Locator uploadInput = mock(Locator.class);
        when(chatPage.isClosed()).thenReturn(false);
        when(chatPage.url()).thenReturn("https://www.zhipin.com/web/geek/chat");
        when(chatPage.frames()).thenReturn(List.of(frame));
        when(frame.isDetached()).thenReturn(false);
        when(frame.locator(anyString())).thenReturn(uploadInput);
        when(chatPage.locator(anyString())).thenReturn(uploadInput);
        when(uploadInput.count()).thenReturn(1);
        when(uploadInput.first()).thenReturn(uploadInput);
        when(frame.evaluate(anyString())).thenReturn(
                "{\"imageCount\":0,\"totalOwnCount\":0,\"totalMessageCount\":0,\"sending\":false,\"failed\":false,\"status\":\"\",\"rootFound\":true,\"lastOwnIsImage\":false,\"lastImageKey\":\"\",\"lastImageHistorical\":false,\"imageKeys\":[]}");

        // 模拟复现 seq 239：ws6.zhipin.com/chatws 已创建且 open，但始终收到 0 帧
        com.microsoft.playwright.WebSocket halfOpenWs = mock(com.microsoft.playwright.WebSocket.class);
        when(halfOpenWs.isClosed()).thenReturn(false);
        when(halfOpenWs.url()).thenReturn("wss://ws6.zhipin.com/chatws?token=secret123");
        List<java.util.function.Consumer<com.microsoft.playwright.WebSocket>> wsListeners = new java.util.ArrayList<>();
        doAnswer(inv -> {
            java.util.function.Consumer<com.microsoft.playwright.WebSocket> l = inv.getArgument(0);
            wsListeners.add(l);
            l.accept(halfOpenWs);
            return null;
        }).when(chatPage).onWebSocket(any());

        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            Boss.ImageResumeOutcome outcome = ReflectionTestUtils.invokeMethod(
                    boss, "sendImageResume", chatPage, null, null, null);
            assertEquals(Boss.ImageResumeOutcome.FAILED, outcome,
                    "聊天 IM WebSocket 始终 0 收帧（半开连接）时必须安全中止并返回 FAILED");
            verify(uploadInput, never()).setInputFiles(any(java.nio.file.Path.class));
            verify(uploadInput, never()).setInputFiles(any(com.microsoft.playwright.options.FilePayload.class));
            var ev = betaDiag.getRecentEvents(1).getFirst();
            assertEquals("BOSS_IMAGE_RECEIPT", ev.code());
            assertEquals("FAILED", ev.meta().get("outcome"));
            assertEquals(0, ((Number) ev.meta().get("wsFramesRecvBefore")).intValue());
            assertTrue(String.valueOf(ev.meta().get("timeline")).contains("ws_half_open_abort"));
            assertFalse(String.valueOf(ev.meta().get("wsHosts")).contains("secret123"),
                    "WebSocket URL 诊断必须脱敏去掉 query 参数");
        }

        // 验证前置阶段超时诊断事件脱敏记录（不泄漏 query 参数或业务内容）
        Page detailPage = mock(Page.class);
        when(detailPage.url()).thenReturn("https://www.zhipin.com/job_detail/abc1234567890abcdef.html?lid=secret");
        ReflectionTestUtils.invokeMethod(boss, "recordBossPreChatFailureDiag",
                "open_chat", "playwright_exception",
                new com.microsoft.playwright.TimeoutError("Timeout 20000ms exceeded"),
                System.nanoTime() - 500_000_000L, detailPage);
        var preEv = betaDiag.getRecentEvents(1).getFirst();
        assertEquals("BOSS_DELIVER_PRECHAT_FAIL", preEv.code());
        assertEquals("open_chat", preEv.meta().get("stage"));
        assertEquals("TimeoutError", preEv.meta().get("errorType"));
        assertFalse(String.valueOf(preEv.meta().get("pageUrlPath")).contains("secret"));
    }

    @Test
    void wsWaitPumpsPlaywrightEventsAndEvaluatesPerActiveChatSocket() throws Exception {
        BossService bossService = mock(BossService.class);
        Boss boss = new Boss(bossService, null, null);
        java.util.concurrent.atomic.AtomicBoolean stopFlag = new java.util.concurrent.atomic.AtomicBoolean(false);
        boss.setShouldStopCallback(stopFlag::get);

        Page chatPage = mock(Page.class);
        when(chatPage.isClosed()).thenReturn(false);
        when(chatPage.url()).thenReturn("https://www.zhipin.com/web/geek/chat");

        List<java.util.function.Consumer<com.microsoft.playwright.WebSocket>> pageWsListeners = new java.util.ArrayList<>();
        doAnswer(inv -> {
            pageWsListeners.add(inv.getArgument(0));
            return null;
        }).when(chatPage).onWebSocket(any());

        // 构造 3 个 WS：1) 已关闭的旧聊天 WS（收过 3 帧）；2) 非聊天遥测 WS（收过 5 帧）；3) 当前存活的聊天 WS（初始 0 帧）
        com.microsoft.playwright.WebSocket closedOldChatWs = mock(com.microsoft.playwright.WebSocket.class);
        java.util.concurrent.atomic.AtomicBoolean oldClosed = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(closedOldChatWs.isClosed()).thenAnswer(inv -> oldClosed.get());
        when(closedOldChatWs.url()).thenReturn("wss://ws.zhipin.com/chatws");
        List<java.util.function.Consumer<com.microsoft.playwright.WebSocket>> oldCloseListeners = new java.util.ArrayList<>();
        List<java.util.function.Consumer<com.microsoft.playwright.WebSocketFrame>> oldRecvListeners = new java.util.ArrayList<>();
        doAnswer(inv -> { oldCloseListeners.add(inv.getArgument(0)); return null; }).when(closedOldChatWs).onClose(any());
        doAnswer(inv -> { oldRecvListeners.add(inv.getArgument(0)); return null; }).when(closedOldChatWs).onFrameReceived(any());

        com.microsoft.playwright.WebSocket telemetryWs = mock(com.microsoft.playwright.WebSocket.class);
        when(telemetryWs.isClosed()).thenReturn(false);
        when(telemetryWs.url()).thenReturn("wss://log.zhipin.com/telemetry");
        List<java.util.function.Consumer<com.microsoft.playwright.WebSocketFrame>> telRecvListeners = new java.util.ArrayList<>();
        doAnswer(inv -> { telRecvListeners.add(inv.getArgument(0)); return null; }).when(telemetryWs).onFrameReceived(any());

        // 额外反例：/image 前缀与 /im 相撞、空 URL 与 URL 读异常连接均不得作为聊天连接健康证明
        com.microsoft.playwright.WebSocket imagePathWs = mock(com.microsoft.playwright.WebSocket.class);
        when(imagePathWs.isClosed()).thenReturn(false);
        when(imagePathWs.url()).thenReturn("wss://ws6.zhipin.com/image/stream");
        List<java.util.function.Consumer<com.microsoft.playwright.WebSocketFrame>> imgRecvListeners = new java.util.ArrayList<>();
        doAnswer(inv -> { imgRecvListeners.add(inv.getArgument(0)); return null; }).when(imagePathWs).onFrameReceived(any());

        com.microsoft.playwright.WebSocket blankUrlWs = mock(com.microsoft.playwright.WebSocket.class);
        when(blankUrlWs.isClosed()).thenReturn(false);
        when(blankUrlWs.url()).thenReturn("");
        List<java.util.function.Consumer<com.microsoft.playwright.WebSocketFrame>> blankRecvListeners = new java.util.ArrayList<>();
        doAnswer(inv -> { blankRecvListeners.add(inv.getArgument(0)); return null; }).when(blankUrlWs).onFrameReceived(any());

        com.microsoft.playwright.WebSocket activeChatWs = mock(com.microsoft.playwright.WebSocket.class);
        when(activeChatWs.isClosed()).thenReturn(false);
        when(activeChatWs.url()).thenReturn("wss://ws6.zhipin.com/chatws");
        List<java.util.function.Consumer<com.microsoft.playwright.WebSocketFrame>> activeRecvListeners = new java.util.ArrayList<>();
        doAnswer(inv -> { activeRecvListeners.add(inv.getArgument(0)); return null; }).when(activeChatWs).onFrameReceived(any());

        Class<?> trackerCls = Class.forName("com.zeqi.worker.boss.Boss$BossChatWsTracker");
        var ctor = trackerCls.getDeclaredConstructor(boolean.class);
        ctor.setAccessible(true);
        AutoCloseable tracker = (AutoCloseable) ctor.newInstance(true);
        try {
            ReflectionTestUtils.invokeMethod(tracker, "attachPage", chatPage);
            com.microsoft.playwright.WebSocketFrame dummyFrame = mock(com.microsoft.playwright.WebSocketFrame.class);

            // 旧聊天 WS 收到 3 帧后关闭
            for (var l : List.copyOf(pageWsListeners)) l.accept(closedOldChatWs);
            for (var l : List.copyOf(oldRecvListeners)) { l.accept(dummyFrame); l.accept(dummyFrame); l.accept(dummyFrame); }
            oldClosed.set(true);
            for (var l : List.copyOf(oldCloseListeners)) l.accept(closedOldChatWs);

            // 非聊天遥测 WS、/image 路径 WS 与空 URL 未知 WS 均收到 5 帧
            for (var l : List.copyOf(pageWsListeners)) {
                l.accept(telemetryWs);
                l.accept(imagePathWs);
                l.accept(blankUrlWs);
            }
            for (var l : List.copyOf(telRecvListeners)) {
                for (int i = 0; i < 5; i++) l.accept(dummyFrame);
            }
            for (var l : List.copyOf(imgRecvListeners)) {
                for (int i = 0; i < 5; i++) l.accept(dummyFrame);
            }
            for (var l : List.copyOf(blankRecvListeners)) {
                for (int i = 0; i < 5; i++) l.accept(dummyFrame);
            }

            // 新的当前存活聊天 WS 已连上但 0 收帧 -> 绝不能被旧聊天 WS 或遥测 WS 的累计帧数误放行
            for (var l : List.copyOf(pageWsListeners)) l.accept(activeChatWs);
            assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(tracker, "isWaitingForInitialHandshake", chatPage),
                    "已关闭旧连接与非聊天 WS 的累计收帧不得误放行当前 0 收帧聊天连接");
            assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(tracker, "isHalfOpenDeadWs", chatPage),
                    "当前存活聊天连接 0 收帧必须仍判为半开连接");

            // 1) stopFlag 置位时立即退出且 0 次等待
            stopFlag.set(true);
            Boolean waitedWhenStopped = ReflectionTestUtils.invokeMethod(boss, "waitForChatConnectionReady", chatPage, tracker);
            assertEquals(Boolean.FALSE, waitedWhenStopped);
            verify(chatPage, never()).waitForTimeout(anyDouble());
            stopFlag.set(false);

            // 2) 事件驱动等待：必须调用 page.waitForTimeout（泵出 Playwright 回调），在第 2 次切片收到帧后立刻解除等待
            java.util.concurrent.atomic.AtomicInteger ticks = new java.util.concurrent.atomic.AtomicInteger(0);
            doAnswer(inv -> {
                if (ticks.incrementAndGet() == 2) {
                    for (var l : List.copyOf(activeRecvListeners)) l.accept(dummyFrame);
                }
                return null;
            }).when(chatPage).waitForTimeout(anyDouble());

            Boolean waited = ReflectionTestUtils.invokeMethod(boss, "waitForChatConnectionReady", chatPage, tracker);
            assertEquals(Boolean.TRUE, waited);
            verify(chatPage, times(2)).waitForTimeout(anyDouble());
            assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(tracker, "isHalfOpenDeadWs", chatPage),
                    "当前存活聊天连接收到首帧后必须立即转为健康态");
        } finally {
            tracker.close();
        }
    }

    @Test
    void bossAutoGreetBlacklistFailsClosedAndRefreshesLiveMidScan() {
        // 1. 读库失败 -> fail-closed 降级为纯采集，暂停自动打招呼
        BossService failingBoss = mock(BossService.class);
        when(failingBoss.getBlackCompanies()).thenReturn(java.util.Set.of("现东家"));
        when(failingBoss.getBlackJobs()).thenReturn(java.util.Set.of());
        when(failingBoss.getBlackJobContents()).thenReturn(java.util.Set.of());
        when(failingBoss.getBlackRecruiters()).thenThrow(new RuntimeException("db locked"));

        java.util.List<String> notices = new java.util.ArrayList<>();
        Boss failingWorker = new Boss(failingBoss, mock(com.zeqi.application.service.AiService.class), mock(BossResumeImageService.class));
        failingWorker.setProgressCallback((msg, cur, tot) -> notices.add(msg));
        failingWorker.prepare();

        BossJobDataEntity employer = new BossJobDataEntity();
        employer.setCompanyName("现东家科技有限公司");
        employer.setJobName("Java开发");
        employer.setJobDescription("正常研发岗位");
        assertTrue(failingWorker.isBlacklistUnavailable());
        assertEquals(1, notices.size());
        assertTrue(failingWorker.evaluateBossAutoGreetBlockReasons(employer).stream()
                .anyMatch(r -> r.contains("全局黑名单读取失败")));
        assertTrue(failingWorker.evaluateBossBlacklistHits(employer).isEmpty(),
                "纯采集侧遇到黑名单不可用时不应抛异常中断扫描");

        // 2. 扫描中途新增黑名单 -> 无需重新 prepare，立即生效
        java.util.concurrent.atomic.AtomicBoolean midScanAdded = new java.util.concurrent.atomic.AtomicBoolean(false);
        BossService liveBoss = mock(BossService.class);
        when(liveBoss.getBlackCompanies()).thenAnswer(inv -> midScanAdded.get() ? java.util.Set.of("现东家") : java.util.Set.of());
        when(liveBoss.getBlackJobs()).thenReturn(java.util.Set.of());
        when(liveBoss.getBlackJobContents()).thenReturn(java.util.Set.of());
        when(liveBoss.getBlackRecruiters()).thenReturn(java.util.Set.of());

        Boss liveWorker = new Boss(liveBoss, mock(com.zeqi.application.service.AiService.class), mock(BossResumeImageService.class));
        liveWorker.prepare();
        assertTrue(liveWorker.evaluateBossAutoGreetBlockReasons(employer).isEmpty());
        midScanAdded.set(true);
        assertTrue(liveWorker.evaluateBossAutoGreetBlockReasons(employer).stream()
                .anyMatch(r -> r.contains("命中公司黑名单")));
    }

    @Test
    void bossRecheckCatchesUpdatedDetailWhenBlacklistVersionUnchangedAndIgnoresForeignDetailJson() {
        BossService bossSvc = mock(BossService.class);
        when(bossSvc.getBlacklistVersion()).thenReturn(1L);
        when(bossSvc.loadLiveBlacklistSnapshot()).thenReturn(new BossService.BlacklistSnapshot(
                java.util.Set.of(),
                java.util.Set.of(),
                java.util.Set.of("招转培"),
                java.util.Set.of(),
                1L
        ));

        Boss worker = new Boss(bossSvc, mock(com.zeqi.application.service.AiService.class), mock(BossResumeImageService.class));
        worker.prepare();

        BossJobDataEntity candidate = new BossJobDataEntity();
        candidate.setEncryptId("enc_target_001");
        candidate.setCompanyName("正规自研公司");
        candidate.setJobName("Java开发工程师");
        candidate.setJobDescription("负责核心后端业务研发与架构演进。");

        assertTrue(worker.recheckAutoGreetBlocksBeforeClick(candidate).isEmpty(), "原正文正常时应放行");

        // 1. 匹配本岗的 detail.json 更新了正文含「招转培」：即使黑名单版本号仍为 1L 未变化，复检也必须命中拦截
        String targetDetailJson = """
                {"zpData":{"jobInfo":{"encryptId":"enc_target_001","jobName":"Java开发工程师","postDescription":"入职前需参加招转培实训课程。"}}}
                """;
        assertTrue(Boss.mergeBossDetailJsonIntoEntity(targetDetailJson, candidate, "enc_target_001"));
        assertTrue(worker.recheckAutoGreetBlocksBeforeClick(candidate).stream()
                        .anyMatch(r -> r.contains("招转培")),
                "黑名单版本未变化但岗位正文发生变化时，发送前复检绝不能短路放行");

        // 2. 其他岗位的 detail.json（encryptId 不一致）严禁覆盖目标岗位正文
        String foreignDetailJson = """
                {"zpData":{"jobInfo":{"encryptId":"enc_other_999","jobName":"前端开发","postDescription":"企业直招，无任何培训要求。"}}}
                """;
        assertFalse(Boss.mergeBossDetailJsonIntoEntity(foreignDetailJson, candidate, "enc_target_001"),
                "encryptId 不匹配的详情响应必须直接丢弃");
        assertTrue(candidate.getJobDescription().contains("招转培"), "目标岗位正文绝不能被其他岗位响应覆盖");
        assertTrue(worker.recheckAutoGreetBlocksBeforeClick(candidate).stream()
                .anyMatch(r -> r.contains("招转培")));
    }

    @Test
    void bossDeliveryVerificationPreservesActualTriggerPageAndDetachesSubTab() {
        BossService bossSvc = mock(BossService.class);
        PlaywrightManager pm = mock(PlaywrightManager.class);
        Page outerBlankPage = mock(Page.class);
        Page verifyDetailPage = mock(Page.class);
        when(verifyDetailPage.isClosed()).thenReturn(false);
        when(verifyDetailPage.url()).thenReturn("https://www.zhipin.com/web/user/safe/verify-slider?callback=foo");
        when(pm.openBackgroundReadOnlySubTab(eq("boss"), anyString())).thenReturn(verifyDetailPage);

        Boss worker = new Boss(bossSvc, mock(com.zeqi.application.service.AiService.class), mock(BossResumeImageService.class));
        ReflectionTestUtils.setField(worker, "workPageManager", pm);
        worker.setPage(outerBlankPage);
        worker.setConfig(new BossConfig());

        BossJobDataEntity entity = new BossJobDataEntity();
        entity.setId(91L);
        entity.setEncryptId("enc_verify_91");
        entity.setCompanyName("风控测试公司");
        entity.setJobName("运维工程师");
        entity.setJobUrl("https://www.zhipin.com/job_detail/enc_verify_91.html");

        Boss.SingleDeliverResult res = worker.deliverSingleJobWithResult(
                entity, "您好", false, false, null, null, null, false);

        assertFalse(res.success());
        assertTrue(res.block().riskPaused(), "命中滑块验证必须返回 riskPaused=true");
        verify(verifyDetailPage, never()).close();
        verify(pm, times(1)).detachReadOnlySubTab(verifyDetailPage);

        // 同时验证 BossChatNavigator.preservePage 只保留指定验证页，其余无关页仍正常关闭
        Page origin = mock(Page.class);
        Page verifyPopup = mock(Page.class);
        Page unrelatedPopup = mock(Page.class);
        when(origin.isClosed()).thenReturn(false);
        when(verifyPopup.isClosed()).thenReturn(false);
        when(unrelatedPopup.isClosed()).thenReturn(false);
        @SuppressWarnings("unchecked")
        var popupCaptor = org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
        try (BossChatNavigator nav = new BossChatNavigator(origin)) {
            verify(origin).onPopup(popupCaptor.capture());
            popupCaptor.getValue().accept(verifyPopup);
            popupCaptor.getValue().accept(unrelatedPopup);
            nav.preservePage(verifyPopup);
        }
        verify(verifyPopup, never()).close();
        verify(origin, times(1)).close();
        verify(unrelatedPopup, times(1)).close();
    }
}
