package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.zeqi.application.config.CorsConfig;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.controller.OfferIntelController;
import com.zeqi.application.scoring.dto.M3DecisionModels.*;
import com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto;
import com.zeqi.application.scoring.dto.Phase3Models.RejectionReviewDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.PlatformCommSnapshotEntity;
import com.zeqi.application.scoring.mapper.*;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter;
import com.zeqi.application.scoring.service.*;
import com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommBatch;
import com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem;
import com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedJobDetail;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import com.zeqi.worker.manager.PlaywrightManager;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PlatformCommSyncTest {

    private static final String WPIN_APPLY_URL = "https://www.wpinjobs.com/personal/jobs_apply.htm";
    private static final String WPIN_INTERVIEW_URL = "https://www.wpinjobs.com/personal/jobs_interview.htm";
    private static final String WPIN_ATTENTION_URL = "https://www.wpinjobs.com/personal/attention_me.htm";

    @Test
    void schemaCreatesCommTablesIdempotently(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("comm-schema.db").toAbsolutePath().toString().replace('\\', '/'));
        ScoringSchemaInitializer init = new ScoringSchemaInitializer(ds);
        init.ensureSchema();
        init.ensureSchema(); // 幂等重复初始化

        Set<String> tables = new HashSet<>();
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        assertTrue(tables.contains("platform_comm_snapshot"), "应创建 platform_comm_snapshot 表");
        assertTrue(tables.contains("platform_comm_sync_state"), "应创建 platform_comm_sync_state 表");
    }

    @Test
    void parsersHandleAllFourPlatformsAccurately() {
        // 1. Boss直聘：面试名单 + HR回复 + 不合适 + 仅打招呼
        String bossJson = """
            {
              "code": 0,
              "zpData": {
                "result": [
                  {
                    "encryptJobId": "job-boss-1",
                    "encryptBossId": "boss-iv-1",
                    "uid": 9001,
                    "brandName": "星云数科",
                    "jobName": "产品经理",
                    "salaryDesc": "15-20K",
                    "name": "陈女士",
                    "title": "招聘负责人",
                    "unreadMsgCount": 2,
                    "lastTime": "14:20",
                    "lastMessageInfo": {"fromId": 9001, "showText": "方便约一下明天下午面试吗？", "msgTime": 1765000000000}
                  },
                  {
                    "encryptJobId": "job-boss-2",
                    "encryptBossId": "boss-re-2",
                    "uid": 9002,
                    "brandName": "青禾互动",
                    "jobName": "运营主管",
                    "name": "周先生",
                    "title": "HRBP",
                    "unreadMsgCount": 1,
                    "lastMessageInfo": {"fromId": 9002, "showText": "你好，可以发一份简历看看吗", "msgTime": 1765000100000}
                  },
                  {
                    "encryptJobId": "job-boss-3",
                    "encryptBossId": "boss-ap-3",
                    "uid": 9003,
                    "brandName": "海岚科技",
                    "jobName": "数据分析",
                    "name": "林女士",
                    "unreadMsgCount": 0,
                    "lastMessageInfo": {"fromId": 10001, "showText": "您好，我对贵司岗位很感兴趣", "msgTime": 1765000200000}
                  },
                  {
                    "encryptJobId": "job-boss-4",
                    "encryptBossId": "boss-rj-4",
                    "uid": 9004,
                    "brandName": "远航物流",
                    "jobName": "项目专员",
                    "filtered": true,
                    "unreadMsgCount": 0,
                    "lastMessageInfo": {"fromId": 9004, "showText": "感谢关注", "msgTime": 1765000300000}
                  }
                ]
              }
            }
            """;
        List<FetchedCommItem> bossItems = PlaywrightPlatformCommFetcher.parseBossFriendListJson(bossJson, Set.of("boss-iv-1"));
        assertEquals(4, bossItems.size());
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, bossItems.get(0).commStatus());
        assertEquals(2, bossItems.get(0).unreadCount());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, bossItems.get(1).commStatus());
        assertTrue(bossItems.get(1).lastMessageFromHr());
        assertEquals(PlatformCommSyncService.COMM_APPLIED, bossItems.get(2).commStatus());
        assertFalse(bossItems.get(2).lastMessageFromHr());
        assertEquals(PlatformCommSyncService.COMM_REJECTED, bossItems.get(3).commStatus());

        // 2. 智联招聘：投递反馈 + 面试邀请 + IM 会话 + 未读数
        String zlFeedback = """
            {"code":200,"data":{"list":[
              {"jobNumber":"CC123456","companyName":"邕城云链","jobName":"JAVA工程师","salary60":"12-18K","feedbackStatusName":"被查看","updateTime":"2026-11-30 10:15:00"},
              {"jobNumber":"CC654321","companyName":"绿城数智","jobName":"实施顾问","salary60":"10-14K","feedbackStatusName":"有意向","updateTime":"2026-12-01 09:00:00"}
            ]}}
            """;
        List<FetchedCommItem> zlFbItems = PlaywrightPlatformCommFetcher.parseZhilianFeedbackJson(zlFeedback);
        assertEquals(2, zlFbItems.size());
        assertEquals(PlatformCommSyncService.COMM_VIEWED, zlFbItems.get(0).commStatus());
        assertEquals(PlatformCommSyncService.COMM_INTERESTED, zlFbItems.get(1).commStatus());

        String zlInterview = """
            {"code":200,"data":{"list":[
              {"jobNumber":"CC123456","companyName":"邕城云链","jobName":"JAVA工程师","interviewTime":"2026-12-03 14:30","interviewAddress":"青秀区金湖路"}
            ]}}
            """;
        List<FetchedCommItem> zlIvItems = PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(zlInterview);
        assertEquals(1, zlIvItems.size());
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, zlIvItems.get(0).commStatus());
        assertTrue(zlIvItems.get(0).lastMessagePreview().contains("青秀区金湖路"));

        String zlTalk = """
            {"code":200,"data":{"list":[
              {"jobNumber":"CC999","companyName":"东盟科创","jobName":"测试工程师","hrName":"李经理","unreadCount":3,"lastMsg":"请问下周一方便线上面试吗？","lastSenderRole":"HR"}
            ]}}
            """;
        List<FetchedCommItem> zlTalkItems = PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(zlTalk);
        assertEquals(1, zlTalkItems.size());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, zlTalkItems.get(0).commStatus(), "疑问句不能当作确认的邀约");
        assertEquals(3, zlTalkItems.get(0).unreadCount());

        assertEquals(5, PlaywrightPlatformCommFetcher.parseZhilianUnreadCountJson(
                "{\"code\":200,\"data\":{\"totalCount\":5,\"communicationMsgCount\":3,\"greetMsgCount\":2}}"));

        // 3. 51job：全部申请 + 邀面试标签合并
        List<Map<String, Object>> job51All = List.of(
                Map.of("href", "https://jobs.51job.com/nanning/159812345.html", "jobName", "电商运营",
                        "companyName", "桂林优品", "salary", "8-12千", "statusText", "HR已查阅", "timeText", "2026-12-01"),
                Map.of("href", "https://jobs.51job.com/nanning/159867890.html", "jobName", "客服主管",
                        "companyName", "桂南电商", "salary", "7-10千", "statusText", "HR感兴趣", "timeText", "2026-12-01")
        );
        List<Map<String, Object>> job51Iv = List.of(
                Map.of("href", "https://jobs.51job.com/nanning/159812345.html", "jobName", "电商运营",
                        "companyName", "桂林优品", "salary", "8-12千", "statusText", "邀面试", "timeText", "2026-12-01")
        );
        List<FetchedCommItem> j51Items = PlaywrightPlatformCommFetcher.parseJob51ApplyRows(job51All, job51Iv);
        assertEquals(2, j51Items.size());
        assertEquals("159812345", j51Items.get(0).externalJobKey());
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, j51Items.get(0).commStatus());
        assertEquals(PlatformCommSyncService.COMM_INTERESTED, j51Items.get(1).commStatus());

        // 4. 猎聘：超级聊卡片 + 明确发件人判定 + DOM + 未读接口
        String lpJson = """
            {
              "flag": 1,
              "data": {
                "list": [
                  {"jobId": "68012345", "imId": "im_01", "compName": "华南智造", "jobTitle": "项目经理", "recruiterName": "赵顾问", "unreadCount": 1, "fromRecruiter": true, "lastMsg": "您好，看您背景很匹配"},
                  {"jobId": "68054321", "imId": "im_02", "compName": "北部湾数能", "jobTitle": "商务拓展", "recruiterName": "王女士", "unreadCount": 0, "fromRecruiter": false, "lastMsg": "您好，已投递简历"}
                ]
              }
            }
            """;
        List<FetchedCommItem> lpItems = PlaywrightPlatformCommFetcher.parseLiepinSuperchatJson(lpJson);
        assertEquals(2, lpItems.size());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, lpItems.get(0).commStatus());
        assertEquals(PlatformCommSyncService.COMM_APPLIED, lpItems.get(1).commStatus());

        List<FetchedCommItem> lpDom = PlaywrightPlatformCommFetcher.parseLiepinDomConversations(List.of(
                Map.of("hrName", "孙猎头", "companyName", "广西文旅数科", "jobName", "产品总监",
                        "preview", "方便安排这周四一面吗", "unreadText", "2", "href", "https://www.liepin.com/job/1968001122.shtml"),
                Map.of("hrName", "吴HR", "companyName", "普通科技", "jobName", "文案策划",
                        "preview", "您好我已发简历", "unreadText", "", "threadId", "t-88")
        ));
        assertEquals(2, lpDom.size());
        assertEquals("1968001122", lpDom.get(0).externalJobKey());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, lpDom.get(0).commStatus());
        assertEquals(PlatformCommSyncService.COMM_APPLIED, lpDom.get(1).commStatus());
        assertEquals(4, PlaywrightPlatformCommFetcher.parseLiepinUnreadCountJson("{\"flag\":1,\"data\":{\"count\":4}}"));
    }

    @Test
    void syncServiceAntiClutterTriageOneWayAdvanceAndNeverResurrect(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);

        BossJobDataEntity jobA = sampleJob(101L, "boss", "enc-a", "星云数科", "产品经理", "15-20K");
        BossJobDataEntity jobB = sampleJob(102L, "boss", "enc-b", "青禾互动", "运营主管", "12-16K");
        BossJobDataEntity jobC = sampleJob(103L, "boss", "enc-c", "海岚科技", "数据分析", "10-14K");
        BossJobDataEntity jobD = sampleJob(104L, "boss", "enc-d", "远航物流", "项目专员", "9-12K");
        h.registerPlatformJobs("boss", jobA, jobB, jobC, jobD);

        // 预设：jobB 已人工推进到 OFFER；jobD 曾被用户主动移出跟进
        h.trackerService.upsertJobTracker("boss", 102L, ApplicationTrackerService.STAGE_OFFER, "终面", null, null, null, true);
        h.trackerService.upsertJobTracker("boss", 104L, ApplicationTrackerService.STAGE_REPLIED, null, null, null, null, true);
        assertTrue(h.trackerService.removeJobTracker("boss", 104L));

        LocalDateTime t1 = LocalDateTime.now().minusMinutes(20);
        h.setBatch("boss", new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 3, List.of(
                // jobA: 本地未跟进 + HR已回复 -> 应自动建轨进入主列表 (REPLIED)
                new FetchedCommItem("boss", "enc-a:b1", "enc-a", "星云数科", "产品经理", "15-20K",
                        "陈女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR 已回复", 2,
                        "你好，方便聊聊吗", true, t1, "14:00", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST"),
                // jobB: 已是 OFFER + HR消息 -> 绝不降级，保持 OFFER 并挂载动态
                new FetchedCommItem("boss", "enc-b:b2", "enc-b", "青禾互动", "运营主管", "12-16K",
                        "周先生", "HRBP", PlatformCommSyncService.COMM_REPLIED, "HR 已回复", 1,
                        "Offer邮件已发", true, t1, "14:05", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST"),
                // jobC: 本地未跟进 + 仅已投递 -> 防刷屏，不进主列表，落入待认领收件箱
                new FetchedCommItem("boss", "enc-c:b3", "enc-c", "海岚科技", "数据分析", "10-14K",
                        "林女士", "招聘", PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                        "您好，我对贵司岗位很感兴趣", false, t1, "13:00", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST"),
                // jobD: 用户已主动移出 -> 绝不自动复活回主列表
                new FetchedCommItem("boss", "enc-d:b4", "enc-d", "远航物流", "项目专员", "9-12K",
                        "郑先生", "主管", PlatformCommSyncService.COMM_REPLIED, "HR 已回复", 0,
                        "看看简历", true, t1, "13:30", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST")
        )));

        PlatformCommSyncResultDto res1 = h.syncService.syncPlatforms(List.of("boss"));
        assertEquals(4, res1.getTotalFetchedCount());
        assertEquals(1, res1.getTotalAutoAdvancedCount(), "仅 jobA 应被自动新建入轨");
        assertEquals(3, res1.getTotalUnreadCount());

        // 核验 jobA 自动推进到 REPLIED
        ApplicationTrackerDto trA = h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(jobA));
        assertNotNull(trA);
        assertEquals(ApplicationTrackerService.STAGE_REPLIED, trA.getStage());

        // 核验 jobB 绝未降级
        ApplicationTrackerDto trB = h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(jobB));
        assertNotNull(trB);
        assertEquals(ApplicationTrackerService.STAGE_OFFER, trB.getStage());

        // 核验 jobC 未自动建轨，而是进入待认领收件箱
        assertNull(h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(jobC)));
        List<PlatformCommSnapshotDto> pending1 = h.syncService.loadPendingInboxItems();
        assertTrue(pending1.stream().anyMatch(p -> "海岚科技".equals(p.getCompanyName())), "仅投递的本地岗应进待认领收件箱");

        // 核验 jobD 未被自动复活
        assertNull(h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(jobD)));

        // 第二轮同步：jobA 升级为邀面试 -> 单向推进 REPLIED -> INTERVIEW_SCHEDULED
        h.setBatch("boss", new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 2, List.of(
                new FetchedCommItem("boss", "enc-a:b1", "enc-a", "星云数科", "产品经理", "15-20K",
                        "陈女士", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试", 2,
                        "约您周三下午两点面试", true, LocalDateTime.now(), "15:00", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST")
        )));
        PlatformCommSyncResultDto res2 = h.syncService.syncPlatforms(List.of("boss"));
        assertEquals(1, res2.getTotalAutoAdvancedCount());
        ApplicationTrackerDto trAAfter = h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(jobA));
        assertNotNull(trAAfter);
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED, trAAfter.getStage());
    }

    @Test
    void offDbClaimUpdateAdvanceDismissAndRemoveFlow(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        h.registerPlatformJobs("zhilian"); // 本地智联库为空，模拟手机直投库外岗位

        LocalDateTime now = LocalDateTime.now().minusMinutes(5);
        String offDbKey1 = "CC100000001J90000000001";
        String offDbKey2 = "CC100000002J90000000002";
        h.setBatch("zhilian", new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 2, List.of(
                new FetchedCommItem("zhilian", offDbKey1, offDbKey1, "南宁绿城科技", "运营经理", "11-15K",
                        "黄经理", "招聘主管", PlatformCommSyncService.COMM_REPLIED, "HR 已回复", 2,
                        "看了简历，方便电话沟通吗", true, now, "今天 10:20", "https://www.zhaopin.com/jobdetail/" + offDbKey1 + ".htm", "ZHILIAN_IM"),
                new FetchedCommItem("zhilian", offDbKey2, offDbKey2, "桂象商贸", "行政专员", "5-7K",
                        null, null, PlatformCommSyncService.COMM_VIEWED, "已查看", 0,
                        "HR 已查看简历", false, now, "今天 09:00", "https://www.zhaopin.com/jobdetail/" + offDbKey2 + ".htm", "ZHILIAN_FEEDBACK")
        )));

        h.syncService.syncPlatforms(List.of("zhilian"));
        List<PlatformCommSnapshotDto> pending = h.syncService.loadPendingInboxItems();
        assertEquals(2, pending.size());
        // 强进展排在前面
        PlatformCommSnapshotDto first = pending.get(0);
        PlatformCommSnapshotDto second = pending.get(1);
        assertEquals("南宁绿城科技", first.getCompanyName());
        assertEquals("桂象商贸", second.getCompanyName());

        // 1. 忽略第二条，重扫同状态不会再次弹出
        assertTrue(h.syncService.dismissSnapshot(second.getId()));
        h.syncService.syncPlatforms(List.of("zhilian"));
        assertEquals(1, h.syncService.loadPendingInboxItems().size());

        // 2. 认领第一条库外岗进入「面试与 Offer」主工作台
        ApplicationTrackerDto claimed = h.syncService.claimSnapshot(first.getId());
        assertNotNull(claimed.getId());
        assertEquals("comm:" + offDbKey1, claimed.getJobKey());
        assertEquals(ApplicationTrackerService.STAGE_REPLIED, claimed.getStage());

        OfferWorkspaceResponse ws = h.offerDecisionService.getOfferWorkspace("ALL");
        assertEquals(1, ws.getTotalCount());
        assertEquals(2, ws.getTotalUnreadCommCount());
        assertEquals(PlatformCommSyncService.ALL_PLATFORMS.size(), ws.getCommSyncStates().size());
        OfferWorkspaceItemDto item = ws.getItems().get(0);
        assertNull(item.getJobId(), "库外岗 jobId 应为 null");
        assertEquals("11-15K", item.getListedSalary(), "库外岗薪资应从平台动态回填");
        assertNotNull(item.getLatestComm());
        assertEquals("黄经理", item.getLatestComm().getHrName());
        assertEquals("https://www.zhaopin.com/jobdetail/" + offDbKey1 + ".htm", item.getExternalUrl());

        // 3. 更新库外岗备忘与排期
        ApplicationTrackerDto updated = h.trackerService.updateTrackerById(
                claimed.getId(), null, "电话初面", "周五 15:00", "HR 透露 13 薪", "双休、交通便利");
        assertEquals("电话初面", updated.getInterviewRound());
        assertEquals("HR 透露 13 薪", updated.getSalaryNotes());

        // 4. 后续同步该库外岗收到邀面试 -> 自动单向推进到 INTERVIEW_SCHEDULED；同时已忽略的第二条若升级为邀面试，可重新提示
        h.setBatch("zhilian", new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 3, List.of(
                new FetchedCommItem("zhilian", offDbKey1, offDbKey1, "南宁绿城科技", "运营经理", "11-15K",
                        "黄经理", "招聘主管", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试", 2,
                        "正式邀请您下周一复试", true, LocalDateTime.now(), "今天 11:00", "https://www.zhaopin.com/jobdetail/" + offDbKey1 + ".htm", "ZHILIAN_INTERVIEW"),
                new FetchedCommItem("zhilian", offDbKey2, offDbKey2, "桂象商贸", "行政专员", "5-7K",
                        "陆女士", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试", 1,
                        "邀请面试", true, LocalDateTime.now(), "今天 11:10", "https://www.zhaopin.com/jobdetail/" + offDbKey2 + ".htm", "ZHILIAN_INTERVIEW")
        )));
        PlatformCommSyncResultDto upRes = h.syncService.syncPlatforms(List.of("zhilian"));
        assertEquals(1, upRes.getTotalAutoAdvancedCount(), "已认领库外岗收到邀面试应自动单向推进");
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED,
                h.trackerService.getTrackerByJobKey("zhilian", "comm:" + offDbKey1).getStage());
        assertEquals(1, h.syncService.loadPendingInboxItems().size(), "曾忽略项升级为邀面试后应重新提醒");

        // 5. 移出该库外岗后，后续同级别重扫绝不再复活
        assertTrue(h.trackerService.removeTrackerById(claimed.getId()));
        assertEquals(0, h.offerDecisionService.getOfferWorkspace("ALL").getTotalCount());
        h.syncService.syncPlatforms(List.of("zhilian"));
        assertEquals(0, h.offerDecisionService.getOfferWorkspace("ALL").getTotalCount(), "已移出的库外岗绝不应被自动复活");
    }

    @Test
    void cooldownGuardAlsoAppliesToPublicForceParameter(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        h.syncService.setCooldownSecondsForTest(PlatformCommSyncService.DEFAULT_COOLDOWN_SECONDS);
        h.registerPlatformJobs("job51");
        h.setBatch("job51", new FetchedCommBatch("job51", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 0, List.of()));

        PlatformCommSyncResultDto first = h.syncService.syncPlatforms(List.of("job51"));
        assertEquals(1, h.fetchCalls.get());
        assertEquals(1, first.getSyncedPlatformsCount());
        PlatformCommSyncStateDto firstState = first.getPlatformStates().stream()
                .filter(s -> "job51".equals(s.getPlatform())).findFirst().orElseThrow();
        assertEquals(PlatformCommFetcher.STATUS_SUCCESS, firstState.getLastStatus());

        PlatformCommSyncResultDto cooled = h.syncService.syncPlatforms(List.of("job51"));
        assertEquals(1, h.fetchCalls.get(), "冷却期内不应再次调用抓取器");
        assertEquals(0, cooled.getSyncedPlatformsCount(), "冷却期内实际同步平台数应为 0");
        assertTrue(cooled.getSummaryMessage().contains("冷却中"), "汇总文案应提示冷却中");
        PlatformCommSyncStateDto cooledState = cooled.getPlatformStates().stream()
                .filter(s -> "job51".equals(s.getPlatform())).findFirst().orElseThrow();
        assertTrue(cooledState.getCooldownRemainingSeconds() > 0);

        OfferIntelController controller = new OfferIntelController(null, h.offerDecisionService, null, h.trackerService, h.syncService);
        assertEquals(HttpStatus.OK, controller.syncPlatformComm(Map.of("platforms", List.of("job51"), "force", true)).getStatusCode());
        assertEquals(1, h.fetchCalls.get(), "旧客户端传 force 也不能绕过冷却");
    }

    @Test
    void failuresKeepPreviousUnreadAndCoolDownButLoginCanRetryImmediately(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        h.setBatch("boss", new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 4, List.of()));
        h.syncService.syncPlatforms(List.of("boss"));
        var previous = stateFor(h, "boss");

        h.setBatch("boss", FetchedCommBatch.riskPaused("boss", "请完成安全验证"));
        h.syncService.syncPlatforms(List.of("boss"));
        var paused = stateFor(h, "boss");
        assertEquals(4, paused.getUnreadTotal());
        assertEquals(previous.getLastSyncedAt(), paused.getLastSyncedAt());
        assertTrue(paused.getCooldownRemainingSeconds() > 0 && paused.getCooldownRemainingSeconds() <= 30);
        h.syncService.syncPlatforms(List.of("boss"));
        assertEquals(2, h.fetchCalls.get());

        h.setBatch("zhilian", FetchedCommBatch.skippedNotLoggedIn("zhilian", "请登录"));
        h.syncService.syncPlatforms(List.of("zhilian"));
        assertEquals(0, stateFor(h, "zhilian").getCooldownRemainingSeconds());
        h.setBatch("zhilian", new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 0, List.of()));
        assertEquals(1, h.syncService.syncPlatforms(List.of("zhilian")).getSyncedPlatformsCount());
        assertEquals(4, h.fetchCalls.get());
    }

    private static PlatformCommSyncStateDto stateFor(TestHarness h, String platform) {
        return h.syncService.loadSyncStates().stream().filter(state -> platform.equals(state.getPlatform())).findFirst().orElseThrow();
    }

    @Test
    void conflictingPlatformJobOrBossRecruiterStaysPending(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity bossJob = sampleJob(201L, "boss", "same-job", "同名科技", "产品经理", "15-20K");
        bossJob.setEncryptUserId("another-hr");
        h.registerPlatformJobs("boss", bossJob);
        h.registerPlatformJobs("zhilian", sampleJob(202L, "zhilian", "CC-A", "同名科技", "产品经理", "15-20K"));
        LocalDateTime now = LocalDateTime.now();
        ingest(h, comm("boss", "same-job:target-hr", "same-job", PlatformCommSyncService.COMM_REPLIED, now, "已回复"), now);
        ingest(h, comm("zhilian", "CC-B", "CC-B", PlatformCommSyncService.COMM_REPLIED, now, "已回复"), now);
        assertEquals(0, h.offerDecisionService.getOfferWorkspace("ALL").getTotalCount());
        assertEquals(2, h.syncService.loadPendingInboxItems().size());
        assertTrue(h.syncService.loadPendingInboxItems().stream().noneMatch(PlatformCommSnapshotDto::isMatchedLocalJob));
    }

    @Test
    void removedOffDbTrackSurvivesImportAndOnlyNewReadReplyReturnsToInbox(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        h.registerPlatformJobs("zhilian");
        LocalDateTime now = LocalDateTime.now().minusMinutes(3);
        FetchedCommItem initial = comm("zhilian", "CC-TRACK", "CC-TRACK", PlatformCommSyncService.COMM_REPLIED, now, "第一条回复");
        ingest(h, initial, now);
        Long snapshotId = h.syncService.loadPendingInboxItems().get(0).getId();
        ApplicationTrackerDto tracker = h.syncService.claimSnapshot(snapshotId);
        h.trackerService.updateTrackerById(tracker.getId(), ApplicationTrackerService.STAGE_OFFER, null, null, null, "已记下条款");
        assertTrue(h.trackerService.removeTrackerById(tracker.getId()));
        assertTrue(h.syncService.restoreSnapshot(snapshotId), "页面中因移出而显示已忽略的记录也应可恢复");
        assertEquals(ApplicationTrackerService.STAGE_OFFER, h.syncService.claimSnapshot(snapshotId).getStage());
        assertTrue(h.trackerService.removeTrackerById(tracker.getId()));

        h.registerPlatformJobs("zhilian", sampleJob(203L, "zhilian", "CC-TRACK", "同名科技", "产品经理", "15-20K"));
        ingest(h, initial, now.plusMinutes(1));
        assertEquals(0, h.offerDecisionService.getOfferWorkspace("ALL").getTotalCount());
        assertTrue(h.syncService.loadPendingInboxItems().isEmpty());

        FetchedCommItem newer = comm("zhilian", "CC-TRACK", "CC-TRACK", PlatformCommSyncService.COMM_REPLIED,
                now.plusMinutes(2), "重新发来的回复");
        ingest(h, newer, now.plusMinutes(2));
        ingest(h, newer, now.plusMinutes(3));
        assertEquals(0, h.offerDecisionService.getOfferWorkspace("ALL").getTotalCount());
        assertEquals(snapshotId, h.syncService.loadPendingInboxItems().get(0).getId());
        var reclaimed = h.syncService.claimSnapshot(snapshotId);
        assertEquals(tracker.getId(), reclaimed.getId());
        assertEquals(ApplicationTrackerService.STAGE_OFFER, reclaimed.getStage());
        assertEquals("已记下条款", reclaimed.getUserNotes());
    }

    @Test
    void rejectionKeepsLocalLinkAndClaimPreservesTerminalStage(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        h.registerPlatformJobs("zhilian", sampleJob(204L, "zhilian", "CC-LOCAL", "同名科技", "产品经理", "15-20K"));
        LocalDateTime now = LocalDateTime.now().minusMinutes(2);
        ingest(h, comm("zhilian", "CC-LOCAL", "CC-LOCAL", PlatformCommSyncService.COMM_APPLIED, now, "已投递"), now);
        Long snapshotId = h.syncService.loadPendingInboxItems().get(0).getId();
        var tracker = h.trackerService.joinJobTracker("zhilian", 204L);
        h.trackerService.updateTrackerById(tracker.getId(), ApplicationTrackerService.STAGE_WITHDRAWN, null, null, null, "主动放弃");
        assertEquals(ApplicationTrackerService.STAGE_WITHDRAWN, h.syncService.claimSnapshot(snapshotId).getStage());
        ingest(h, comm("zhilian", "CC-LOCAL", "CC-LOCAL", PlatformCommSyncService.COMM_REJECTED,
                now.plusMinutes(1), "不合适"), now.plusMinutes(1));
        assertTrue(h.syncService.loadPendingInboxItems().isEmpty());
        assertEquals(1, h.syncService.loadSnapshotFeed("zhilian", "LINKED").items().size());
        assertEquals(ApplicationTrackerService.STAGE_WITHDRAWN, h.trackerService.getTrackerByJobKey("zhilian", "CC-LOCAL").getStage());
    }

    @Test
    void offersRequiresLoopbackAndAllowsOnlyTrustedCrossOriginClients() throws Exception {
        var service = mock(PlatformCommSyncService.class);
        var controller = new OfferIntelController(null, null, null, null, service);
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new CorsConfig().corsFilter(new ZeQiRuntimeProperties())).build();
        String path = "/api/scoring/offers/comm/status";
        for (String origin : List.of("http://localhost:6866", "http://127.0.0.1:6866", "http://[::1]:6866",
                "tauri://localhost", "https://tauri.localhost")) {
            mvc.perform(get(path).header("Origin", origin))
                    .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", origin));
        }
        mvc.perform(get(path).header("Origin", "https://external.test")).andExpect(status().isForbidden());
        mvc.perform(get(path).with(request -> {
            request.setRemoteAddr("192.0.2.10");
            return request;
        })).andExpect(status().isForbidden());
        mvc.perform(get(path).with(request -> {
            request.setServerName("external.test");
            return request;
        })).andExpect(status().isForbidden());
    }

    @Test
    void offDbClaimLaterScrapedIntoLocalDbDoesNotDuplicateTracker(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        h.registerPlatformJobs("boss"); // 初始本地库为空

        LocalDateTime t1 = LocalDateTime.now().minusMinutes(10);
        h.setBatch("boss", new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 1, List.of(
                new FetchedCommItem("boss", "enc-dup:b1", "enc-dup", "东盟智联", "后端开发", "14-18K",
                        "林女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 1,
                        "你好方便聊聊吗", true, t1, "10:00", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST")
        )));
        h.syncService.syncPlatforms(List.of("boss"));
        PlatformCommSnapshotDto pending = h.syncService.loadPendingInboxItems().get(0);
        ApplicationTrackerDto claimed = h.syncService.claimSnapshot(pending.getId());
        assertEquals("comm:enc-dup:b1", claimed.getJobKey());

        // 随后该岗位被采入本地库，再收到邀面试同步 -> 应沿用原 comm:... 轨并单向推进，绝不新建第二条重复轨
        BossJobDataEntity scraped = sampleJob(888L, "boss", "enc-dup", "东盟智联", "后端开发", "14-18K");
        h.registerPlatformJobs("boss", scraped);
        h.setBatch("boss", new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 1, List.of(
                new FetchedCommItem("boss", "enc-dup:b1", "enc-dup", "东盟智联", "后端开发", "14-18K",
                        "林女士", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试", 1,
                        "邀请你参加面试", true, LocalDateTime.now(), "11:00", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST")
        )));
        h.syncService.syncPlatforms(List.of("boss"));

        OfferWorkspaceResponse ws = h.offerDecisionService.getOfferWorkspace("ALL");
        assertEquals(1, ws.getTotalCount(), "同一岗位被采入本地库后不应生成重复跟进轨");
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED, ws.getItems().get(0).getStage());
    }

    @Test
    void claimSnapshotFallsBackToOffDbWhenLocalJobDeleted(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity localJob = sampleJob(501L, "boss", "enc-del", "南宁数科", "数据运营", "10-14K");
        h.registerPlatformJobs("boss", localJob);

        // 先以仅投递落入待认领收件箱（绑定 matched_source_row_id=501）
        h.setBatch("boss", new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 0, List.of(
                new FetchedCommItem("boss", "enc-del:b1", "enc-del", "南宁数科", "数据运营", "10-14K",
                        "王先生", "HR", PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                        "您好已投递", false, LocalDateTime.now(), "09:30", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST")
        )));
        h.syncService.syncPlatforms(List.of("boss"));
        PlatformCommSnapshotDto pending = h.syncService.loadPendingInboxItems().get(0);
        assertTrue(pending.isMatchedLocalJob());

        // 模拟本地岗位记录被清理后再点击「纳入跟进」
        h.registerPlatformJobs("boss");
        ApplicationTrackerDto claimed = h.syncService.claimSnapshot(pending.getId());
        assertNotNull(claimed.getId());
        assertEquals("comm:enc-del:b1", claimed.getJobKey());
        assertEquals(1, h.offerDecisionService.getOfferWorkspace("ALL").getTotalCount());
    }

    @Test
    void loginUrlDetectionValidatesHostAndPathNotQueryString() {
        assertFalse(PlaywrightPlatformCommFetcher.isZhilianLoginOrVerifyUrl("https://i.zhaopin.com/schedule?next=/login"));
        assertTrue(PlaywrightPlatformCommFetcher.isZhilianLoginOrVerifyUrl("https://passport.zhaopin.com/org/login"));
        assertFalse(PlaywrightPlatformCommFetcher.isLiepinLoginOrVerifyUrl("https://c.liepin.com/im/?from=passport.liepin.com"));
        assertTrue(PlaywrightPlatformCommFetcher.isLiepinLoginOrVerifyUrl("https://passport.liepin.com/account/login"));
        assertTrue(PlaywrightPlatformCommFetcher.isLiepinLoginOrVerifyUrl("https://safe.liepin.com/v/intercept/verifysms"));
        assertFalse(PlaywrightPlatformCommFetcher.isJob51LoginOrVerifyUrl("https://i.51job.com/userset/my_apply.php?ref=/login"));
        assertTrue(PlaywrightPlatformCommFetcher.isJob51LoginOrVerifyUrl("https://login.51job.com/login.php"));
        assertFalse(PlaywrightPlatformCommFetcher.isBossLoginOrVerifyUrl("https://www.zhipin.com/web/geek/chat?next=/web/user/"));
        assertTrue(PlaywrightPlatformCommFetcher.isBossLoginOrVerifyUrl("https://www.zhipin.com/web/user/?ka=header-login"));
    }

    @Test
    void controllerReturns409OnRemovedTrackerAnd503WhenServiceMissing(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        OfferIntelController noCommController = new OfferIntelController(null, h.offerDecisionService, null, h.trackerService);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, noCommController.getCommSyncStatus().getStatusCode());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, noCommController.syncPlatformComm(Map.of()).getStatusCode());

        ApplicationTrackerDto tr = h.trackerService.upsertOffDbTracker("boss", "comm:t-1", "演示公司", "演示岗位", ApplicationTrackerService.STAGE_REPLIED);
        assertTrue(h.trackerService.removeTrackerById(tr.getId()));
        var resp = noCommController.updateTrackerById(tr.getId(), Map.of("stage", "INTERVIEWING"));
        assertEquals(HttpStatus.CONFLICT, resp.getStatusCode());
    }

    @Test
    void snapshotFeedFiltersByClaimAndPlatformAndRestoresDismissed(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        h.registerPlatformJobs("boss");
        h.registerPlatformJobs("zhilian");

        LocalDateTime now = LocalDateTime.now();
        h.setBatch("boss", new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 1, List.of(
                new FetchedCommItem("boss", "b-1", "jb-1", "青瓷数科", "产品经理", "15-20K",
                        "林女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 1,
                        "方便聊聊吗", true, now, "今天 10:00", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST"),
                new FetchedCommItem("boss", "b-2", "jb-2", "海风科技", "运营", "10-14K",
                        "陈先生", "HR", PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                        "已投递", false, now.minusHours(1), "今天 09:00", "https://www.zhipin.com/web/geek/chat", "BOSS_FRIEND_LIST")
        )));
        h.setBatch("zhilian", new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 0, List.of(
                new FetchedCommItem("zhilian", "z-1", "jz-1", "绿城云", "测试", "9-12K",
                        null, null, PlatformCommSyncService.COMM_VIEWED, "HR已查看", 0,
                        "已查看", false, now.minusHours(2), "今天 08:00", "https://i.zhaopin.com/schedule", "ZHILIAN_FEEDBACK")
        )));
        h.syncService.syncPlatforms(List.of("boss", "zhilian"));

        var initialFeed = h.syncService.loadSnapshotFeed("ALL", "PENDING");
        assertEquals(3, initialFeed.items().size());
        assertEquals(3, initialFeed.statusCounts().get("PENDING"));
        assertEquals(2, initialFeed.platformCounts().get("boss"));
        assertEquals(1, initialFeed.platformCounts().get("zhilian"));

        // 认领 b-1 -> 进入 LINKED；忽略 b-2 -> 进入 DISMISSED
        PlatformCommSnapshotDto b1 = initialFeed.items().stream().filter(i -> "b-1".equals(i.getExternalThreadKey())).findFirst().orElseThrow();
        PlatformCommSnapshotDto b2 = initialFeed.items().stream().filter(i -> "b-2".equals(i.getExternalThreadKey())).findFirst().orElseThrow();
        ApplicationTrackerDto claimed = h.syncService.claimSnapshot(b1.getId());
        assertTrue(h.syncService.dismissSnapshot(b2.getId()));

        assertEquals(1, h.syncService.loadSnapshotFeed("ALL", "LINKED").items().size());
        assertEquals(1, h.syncService.loadSnapshotFeed("ALL", "DISMISSED").items().size());
        assertEquals(1, h.syncService.loadSnapshotFeed("zhilian", "PENDING").items().size());

        // 移回待认领：仅允许 DISMISSED -> PENDING，不会误改动已 LINKED 的记录
        assertFalse(h.syncService.restoreSnapshot(b1.getId()));
        assertTrue(h.syncService.restoreSnapshot(b2.getId()));
        assertEquals(2, h.syncService.loadSnapshotFeed("ALL", "PENDING").items().size());

        // 若用户从跟进页移出 b-1，平台动态视图实时核对活跃轨，不再把它标成可跳转的 LINKED
        assertTrue(h.trackerService.removeTrackerById(claimed.getId()));
        assertEquals(0, h.syncService.loadSnapshotFeed("ALL", "LINKED").items().size());
        assertEquals(1, h.syncService.loadSnapshotFeed("ALL", "DISMISSED").items().size());
    }

    @Test
    void singleJobDetailParsersUrlGuardAndBossCompositeKeyMatch(@TempDir Path tempDir) {
        // 1. 域名白名单防 SSRF + Boss 聊天页链接自动升级为真实详情页
        assertTrue(PlaywrightPlatformCommFetcher.isAllowedDetailUrl("boss", "https://www.zhipin.com/job_detail/abc123.html"));
        assertFalse(PlaywrightPlatformCommFetcher.isAllowedDetailUrl("boss", "https://evil.example.com/job_detail/abc123.html"));
        assertFalse(PlaywrightPlatformCommFetcher.isAllowedDetailUrl("boss", "javascript:alert(1)"));
        assertEquals(
                "https://www.zhipin.com/job_detail/abc123.html",
                PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl("boss", "https://www.zhipin.com/web/geek/chat", "abc123")
        );

        // 2. Boss 详情 JSON 解析（正常在招 & 已关闭）
        String okJson = """
            {
              "code": 0,
              "zpData": {
                "jobInfo": {
                  "encryptId": "eid-100",
                  "encryptUserId": "uid-200",
                  "jobName": "电商运营主管",
                  "salaryDesc": "10-15K",
                  "locationName": "南宁",
                  "areaDistrict": "青秀区",
                  "experienceName": "3-5年",
                  "degreeName": "本科",
                  "postDescription": "负责店铺日常运营与投放优化，双休五险一金",
                  "showSkills": ["电商运营", "千川投放"],
                  "jobStatus": 1,
                  "invalidStatus": 0
                },
                "brandComInfo": {"brandName": "永信康", "industryName": "电商", "scaleName": "100-499人"},
                "bossInfo": {"name": "罗女士", "title": "人事", "activeTimeDesc": "刚刚活跃"}
              }
            }
            """;
        var parsedOk = PlaywrightPlatformCommFetcher.parseBossJobDetailJson(okJson, "https://www.zhipin.com/job_detail/eid-100.html");
        assertNotNull(parsedOk);
        assertEquals(PlatformCommFetcher.STATUS_SUCCESS, parsedOk.status());
        assertNull(PlaywrightPlatformCommFetcher.parseBossJobDetailJson(okJson, "https://www.zhipin.com/job_detail/another.html"));
        assertEquals("电商运营主管", parsedOk.jobName());
        assertEquals("南宁·青秀区", parsedOk.location());
        assertEquals("电商运营,千川投放", parsedOk.jobLabels());

        String closedJson = """
            {"code": 0, "zpData": {"jobInfo": {"encryptId": "eid-999", "jobStatus": 0, "invalidStatus": 1}}}
            """;
        var parsedClosed = PlaywrightPlatformCommFetcher.parseBossJobDetailJson(closedJson, "https://www.zhipin.com/job_detail/eid-999.html");
        assertNotNull(parsedClosed);
        assertEquals(PlatformCommFetcher.STATUS_CLOSED, parsedClosed.status());

        // 3. Boss 本地库包含 encryptId + encryptUserId 复合键时，也能精准命中本地岗
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity bossWithUid = sampleJob(701L, "boss", "eid-comp", "青瓷智算", "产品经理", "16-22K");
        bossWithUid.setEncryptUserId("boss-u701");
        h.registerPlatformJobs("boss", bossWithUid);

        h.setBatch("boss", new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 1, List.of(
                new FetchedCommItem("boss", "eid-comp:boss-u701", "eid-comp", "青瓷智算", null, null,
                        "陈女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 1,
                        "方便聊聊吗", true, LocalDateTime.now(), "10:00",
                        "https://www.zhipin.com/job_detail/eid-comp.html", "BOSS_FRIEND_LIST")
        )));
        PlatformCommSyncResultDto res = h.syncService.syncPlatforms(List.of("boss"));
        assertEquals(1, res.getTotalAutoAdvancedCount(), "含 encryptUserId 的 Boss 本地岗应被精准匹配并自动推进");
    }

    @Test
    void localBossJobBackfillsItsMissingJd(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        var job = sampleJob(206L, "boss", "origin-job", "同名科技", "产品经理", "15-20K");
        job.setEncryptUserId("target-hr");
        h.registerPlatformJobs("boss", job);
        LocalDateTime now = LocalDateTime.now();
        ingest(h, comm("boss", "origin-job:target-hr", "origin-job", PlatformCommSyncService.COMM_APPLIED,
                now, "已沟通"), now);
        Long snapshotId = h.syncService.loadPendingInboxItems().get(0).getId();
        h.detailFetcher = () -> detail("origin-job", "target-hr", "https://www.zhipin.com/job_detail/origin-job.html");
        var result = h.syncService.enrichSnapshotJobDetail(snapshotId);
        assertEquals(206L, result.sourceRowId());
        assertTrue(result.fetchedFromPlatform());
        assertEquals(0, result.rescoredCount());
        verify(h.bossService).fillMissingJobDescription(206L, "负责调研与产品迭代，推进需求落地");
        verify(h.bossService, never()).insertBossJob(any());
    }

    @Test
    void jdEnrichmentBindsConcurrentlyClaimedTrackAndPreservesHistory(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        h.registerPlatformJobs("zhilian");
        var importer = mock(ZhilianService.class);
        when(importer.upsertObservedJob(any(), isNull(), eq(false))).thenAnswer(inv -> {
            ZhilianJobDataEntity entity = inv.getArgument(0);
            assertEquals("已投递", entity.getDeliveryStatus());
            assertNull(entity.getDeliveredAt(), "历史投递没有已知日期");
            entity.setId(205L);
            h.registerPlatformJobs("zhilian", ZhilianPlatformJobAdapter.toCanonical(entity).toScoringView());
            return new ZhilianService.UpsertObservationResult(entity, true, false, null);
        });
        ReflectionTestUtils.setField(h.syncService, "zhilianService", importer);
        var scoring = mock(PreScreenScoringService.class);
        var profiles = mock(PreferenceProfileService.class);
        var profile = ScoringModels.PreferenceProfileDto.builder().build();
        when(profiles.getOrCreateActiveProfile()).thenReturn(profile);
        when(scoring.rescoreJob("zhilian", 205L, profile)).thenReturn(1);
        ReflectionTestUtils.setField(h.syncService, "preScreenScoringService", scoring);
        ReflectionTestUtils.setField(h.syncService, "preferenceProfileService", profiles);

        LocalDateTime now = LocalDateTime.now();
        ingest(h, comm("zhilian", "CC-MOVE", "CC-MOVE", PlatformCommSyncService.COMM_APPLIED, now, "已投递"), now);
        Long snapshotId = h.syncService.loadPendingInboxItems().get(0).getId();
        AtomicReference<Long> claimedId = new AtomicReference<>();
        // 在远端详情返回前认领。写入阶段必须使用认领后的快照。
        h.detailFetcher = () -> {
            var claimed = h.syncService.claimSnapshot(snapshotId);
            claimedId.set(claimed.getId());
            h.trackerService.updateTrackerById(claimed.getId(), ApplicationTrackerService.STAGE_OFFER, "二面",
                    null, "谈薪草稿", "现场笔记");
            return detail("CC-MOVE", null, "https://www.zhaopin.com/jobdetail/CC-MOVE.htm");
        };

        var result = h.syncService.enrichSnapshotJobDetail(snapshotId);
        assertEquals(1, result.rescoredCount());
        assertEquals("CC-MOVE", result.snapshot().getMatchedJobKey());
        assertEquals(205L, result.snapshot().getMatchedSourceRowId());
        var tracker = h.trackerService.joinJobTracker("zhilian", 205L);
        assertEquals(claimedId.get(), tracker.getId());
        assertEquals(ApplicationTrackerService.STAGE_OFFER, tracker.getStage());
        assertEquals("现场笔记", tracker.getUserNotes());
        assertEquals("谈薪草稿", tracker.getSalaryNotes());
        assertEquals("二面", tracker.getInterviewRound());
        var workspace = h.offerDecisionService.getOfferWorkspace("ALL");
        assertEquals(1, workspace.getTotalCount());
        assertEquals(205L, workspace.getItems().get(0).getJobId());
    }

    @Test
    void activeCommClaimStaysActiveWhenMergedWithPreviouslyRemovedLocalTrackerAndUpgradesZhilianInterviewUrl(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        String mergeKey = "CC100000207J90000000207";
        BossJobDataEntity existingLocal = sampleJob(207L, "zhilian", mergeKey, "同名科技", "产品经理", "15-20K");
        existingLocal.setJobDescription(null);
        h.registerPlatformJobs("zhilian", existingLocal);

        // 先创建本地跟进并主动移出（duplicate.removedAt != null）
        var oldLocal = h.trackerService.joinJobTracker("zhilian", 207L);
        h.trackerService.updateTrackerById(oldLocal.getId(), ApplicationTrackerService.STAGE_REPLIED, null, null, null, "旧笔记");
        assertTrue(h.trackerService.removeJobTracker("zhilian", 207L));

        // 模拟库外历史快照（带旧 /interview 列表链接），尚未关联本地岗时先认领形成活跃 comm: 轨
        h.registerPlatformJobs("zhilian");
        LocalDateTime now = LocalDateTime.now();
        ingest(h, new FetchedCommItem("zhilian", mergeKey, mergeKey, "同名科技", "产品经理", "15-20K",
                null, null, PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试", 0,
                "面试邀请", true, now, now.toString(), "https://i.zhaopin.com/interview", "ZHILIAN_INTERVIEW"), now);
        PlatformCommSnapshotDto pending = h.syncService.loadPendingInboxItems().get(0);
        assertEquals("https://www.zhaopin.com/jobdetail/" + mergeKey + ".htm", pending.getExternalUrl(),
                "旧 /interview 列表链接带正式岗位 ID 时应自动升级为详情页 URL");
        var claimed = h.syncService.claimSnapshot(pending.getId());
        h.trackerService.updateTrackerById(claimed.getId(), ApplicationTrackerService.STAGE_INTERVIEWING, "一面", null, null, "新笔记");

        // 补抓 JD 命中已存在的本地岗 207L 并触发双轨合并 -> 活跃认领轨绝不能被旧已移出轨覆盖成已移出
        var importer = mock(ZhilianService.class);
        when(importer.upsertObservedJob(any(), isNull(), eq(false))).thenAnswer(inv -> {
            ZhilianJobDataEntity entity = inv.getArgument(0);
            entity.setId(207L);
            h.registerPlatformJobs("zhilian", ZhilianPlatformJobAdapter.toCanonical(entity).toScoringView());
            return new ZhilianService.UpsertObservationResult(entity, false, false, null);
        });
        ReflectionTestUtils.setField(h.syncService, "zhilianService", importer);
        h.detailFetcher = () -> detail(mergeKey, null, "https://www.zhaopin.com/jobdetail/" + mergeKey + ".htm");

        h.syncService.enrichSnapshotJobDetail(pending.getId());

        var merged = h.trackerService.getTrackerByJobKey("zhilian", mergeKey);
        assertNotNull(merged, "活跃 comm 轨合并历史已移出的本地轨后仍应保持活跃状态");
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEWING, merged.getStage());
        assertTrue(merged.getUserNotes().contains("新笔记") && merged.getUserNotes().contains("旧笔记"));
        assertEquals(1, h.offerDecisionService.getOfferWorkspace("ALL").getTotalCount());
    }

    @Test
    void detailUrlsRequireExpectedJobAndActualDescription() {
        String validZlKey = "CC100000123J90000000123";
        String otherZlKey = "CC100000999J90000000999";
        assertEquals("https://www.zhaopin.com/jobdetail/" + validZlKey + ".htm",
                PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl("zhilian", "https://i.zhaopin.com/interview", validZlKey));
        assertNull(PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl("zhilian",
                "https://www.zhaopin.com/jobdetail/CCL15310927014090186014.htm", "CCL15310927014090186014"),
                "缺少 J 分隔符的畸形智联编号与坏链严禁解析为详情页");
        assertEquals("https://jobs.51job.com/all/123.html",
                PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl("job51", "/pc/jobdetail?jobId=123", "123"));
        assertNull(PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl("job51", "https://i.51job.com/userset/my_apply.php", null));
        var redirected = PlaywrightPlatformCommFetcher.parseSingleJobDetailDom("zhilian",
                Map.of("jobName", "另一个岗位", "jobDescription", "与原岗无关的正文"),
                "https://www.zhaopin.com/jobdetail/" + otherZlKey + ".htm", validZlKey);
        assertEquals(PlatformCommFetcher.STATUS_ERROR, redirected.status());
        var headerOnly = PlaywrightPlatformCommFetcher.parseSingleJobDetailDom("zhilian",
                Map.of("jobName", "测试岗位", "jobDescription", "职位描述"),
                "https://www.zhaopin.com/jobdetail/" + validZlKey + ".htm", validZlKey);
        assertEquals(PlatformCommFetcher.STATUS_ERROR, headerOnly.status());
    }

    @Test
    void messageDirectionAndRejectionsCannotTurnIntoInvitations() {
        String applicant = """
                {"code":200,"data":{"list":[{"jobNumber":"CC123","lastSenderRole":"CANDIDATE",
                "lastMsg":"能安排面试吗？","unreadCount":2}]}}
                """;
        var talk = PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(applicant).get(0);
        assertFalse(talk.lastMessageFromHr());
        assertEquals(PlatformCommSyncService.COMM_APPLIED, talk.commStatus());
        assertEquals(PlatformCommSyncService.COMM_REJECTED, PlaywrightPlatformCommFetcher.classifyZhilianFeedbackStatus("面试未通过"));
        assertEquals(PlatformCommSyncService.COMM_REJECTED, PlaywrightPlatformCommFetcher.classifyJob51Status("取消面试", true));
        var previouslyRead = PlaywrightPlatformCommFetcher.parseJob51ApplyRows(List.of(), List.of(
                Map.of("href", "/pc/jobdetail?jobId=123", "jobName", "测试岗位", "statusText", "邀面试"))).get(0);
        assertEquals(0, previouslyRead.unreadCount());
    }

    @Test
    void liepinSourcesDedupAndKeepTheLatestMessageFieldsTogether() {
        LocalDateTime time = LocalDateTime.of(2026, 11, 25, 10, 0);
        FetchedCommItem api = comm("liepin", "im1:123", "123", PlatformCommSyncService.COMM_REPLIED, time.plusHours(1), "最新回复");
        FetchedCommItem dom = comm("liepin", "123", "123", PlatformCommSyncService.COMM_INTERVIEW_INVITED, time, "旧邀约");
        FetchedCommItem other = comm("liepin", "im2:123", "123", PlatformCommSyncService.COMM_REPLIED, time, "另一位招聘者");
        var merged = PlaywrightPlatformCommFetcher.mergeLiepinSources(List.of(api), List.of(dom, other));
        assertEquals(2, merged.size());
        assertEquals("im1:123", merged.get(0).externalThreadKey());
        assertEquals("最新回复", merged.get(0).lastMessagePreview());
        assertEquals(api.lastActivityAt(), merged.get(0).lastActivityAt());
        assertEquals(api.lastActivityLabel(), merged.get(0).lastActivityLabel());
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, merged.get(0).commStatus(), "进展等级独立于最新聊天内容");
    }

    @Test
    void platformVerificationStopsFurtherRequestsAndUnknownDomIsAnError() {
        Page bossVerification = mock(Page.class);
        when(bossVerification.url()).thenReturn("https://www.zhipin.com/web/passport/zp/verify.html");
        assertEquals(PlatformCommFetcher.STATUS_RISK_PAUSED, fetcherOnPage("boss", bossVerification).fetchPlatformComm("boss").status());
        verify(bossVerification, never()).evaluate(anyString());

        Page unknownApplicationPage = mock(Page.class);
        when(unknownApplicationPage.url()).thenReturn("https://i.51job.com/userset/my_apply.php");
        assertEquals(PlatformCommFetcher.STATUS_ERROR, fetcherOnPage("51job", unknownApplicationPage).fetchPlatformComm("job51").status());
        verify(unknownApplicationPage).navigate(anyString(), any(Page.NavigateOptions.class));
    }

    @Test
    void wpinMatchesLegacyExternalIdForEnrichmentAndClaiming(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity local = sampleJob(33L, "wpin", "wpin:10415", "海榕工程", "设备维护", "12-15K");
        local.setJobDescription("负责设备维护和故障诊断");
        h.registerPlatformJobs("wpin", local);
        var item = PlaywrightPlatformCommFetcher.parseWpinApplyHtml(
                wpinJobCommRow("apply_jobs_list", "10415", "企业已查看", "2026-12-06 12:00")).getFirst();
        assertEquals("10415", item.externalJobKey());
        ingest(h, item, LocalDateTime.now());

        var snapshot = h.syncService.loadSnapshotFeed("wpin", "ALL").items().getFirst();
        assertEquals(33L, snapshot.getMatchedSourceRowId());
        assertEquals("wpin:10415", snapshot.getMatchedJobKey());
        assertFalse(h.syncService.enrichSnapshotJobDetail(snapshot.getId()).fetchedFromPlatform());
        assertEquals("wpin:10415", h.syncService.claimSnapshot(snapshot.getId()).getJobKey());
        assertEquals(WPIN_APPLY_URL, snapshot.getChatUrl());
        assertEquals("https://www.wpinjobs.com/jobs/jobs-show-10415-.htm",
                PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl("wpin", WPIN_INTERVIEW_URL, "wpin:10415"));
        assertTrue(PlaywrightPlatformCommFetcher.isMatchingPlatformDetailKey("wpin", "wpin:10415", "10415"));
        assertFalse(PlaywrightPlatformCommFetcher.isMatchingPlatformDetailKey("wpin", "wpin:10416", "10415"));
    }

    @Test
    void wpinPassiveEventsStayOutOfUnreadAndReplyBadges(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        var application = PlaywrightPlatformCommFetcher.parseWpinApplyHtml(
                wpinJobCommRow("apply_jobs_list", "10415", "合适", "2026-12-06 12:00")).getFirst();
        var attention = PlaywrightPlatformCommFetcher.parseWpinAttentionHtml("""
                <div class="attention_me_th"></div>
                <div class="attention_me_list J_hoverbut">
                  <a href="/company/company-show-122-.htm">海榕工程</a> 已下载简历
                </div>
                """).getFirst();
        for (FetchedCommItem item : List.of(application, attention)) {
            assertEquals(0, item.unreadCount());
            assertFalse(item.lastMessageFromHr());
            ingest(h, item, LocalDateTime.now());
        }

        var mapper = (PlatformCommSnapshotMapper) ReflectionTestUtils.getField(h.syncService, "snapshotMapper");
        var stored = mapper.selectList(null);
        assertEquals(2, stored.size());
        for (var row : stored) {
            assertEquals(-1, row.getLastMessageFromHr());
            // 已保存的旧版快照可能把简历反馈当作 HR 新消息。
            row.setUnreadCount(1);
            row.setLastMessageFromHr(1);
            row.setFollowupState(PlatformCommSyncService.FOLLOWUP_AWAITING_YOU);
            mapper.updateById(row);
            assertFalse(PlatformCommSyncService.isConfirmedIncoming(row));
            row.setLastMessageFromHr(0);
            row.setUnreadCount(0);
            assertFalse(PlatformCommSyncService.isConfirmedOutgoing(row));
        }
        var snapshots = h.syncService.loadSnapshotFeed("wpin", "ALL").items();
        assertTrue(snapshots.stream().allMatch(row -> row.getUnreadCount() == 0 && !row.isLastMessageFromHr()
                && PlatformCommSyncService.FOLLOWUP_NONE.equals(row.getFollowupState())));
        assertEquals(WPIN_ATTENTION_URL, snapshots.stream().filter(row -> "WPIN_ATTENTION".equals(row.getRawSource()))
                .findFirst().orElseThrow().getChatUrl());
        var badge = h.syncService.getBadgeSummary();
        assertEquals(0, badge.getAwaitingReplyCount());
        assertEquals(0, badge.getHighPriorityCount());
    }

    @Test
    void wpinRejectsOnlyTheInterviewWithAnEqualOrOlderTimestamp() {
        Page page = wpinApplyPage(wpinJobCommRow("apply_jobs_list", "10415", "不合适", "2026-12-06 12:00:30")
                + wpinJobCommRow("apply_jobs_list", "10416", "不合适", "2026-12-06 10:00")
                + wpinJobCommRow("apply_jobs_list", "10417", "不合适", ""));
        stubWpinSubpage(page, WPIN_INTERVIEW_URL, 200, WPIN_INTERVIEW_URL,
                wpinJobCommRow("interview_list", "10415", "未查看", "2026-12-06 12:00:20")
                        + wpinJobCommRow("interview_list", "10416", "未查看", "2026-12-06 11:00")
                        + wpinJobCommRow("interview_list", "10416", "已查看", "2026-12-06 09:00")
                        + wpinJobCommRow("interview_list", "10417", "已查看", "2026-12-06 11:00"));
        stubWpinSubpage(page, WPIN_ATTENTION_URL, 200, WPIN_ATTENTION_URL, "<div class='list_empty'></div>");

        var batch = fetcherOnPage("wpin", page).fetchPlatformComm("wpin");
        assertEquals(PlatformCommFetcher.STATUS_SUCCESS, batch.status());
        assertEquals(3, batch.items().size());
        assertEquals(1, batch.unreadTotal());
        for (FetchedCommItem item : batch.items()) {
            String expected = "10416".equals(item.externalJobKey())
                    ? PlatformCommSyncService.COMM_INTERVIEW_INVITED : PlatformCommSyncService.COMM_REJECTED;
            assertEquals(expected, item.commStatus(), item.externalJobKey());
        }
        var invite = new PlatformCommSnapshotEntity();
        invite.setPlatform("wpin");
        invite.setRawSource("WPIN_INTERVIEW");
        assertEquals(WPIN_INTERVIEW_URL, PlatformCommSyncService.resolveChatUrl(invite));
    }

    @Test
    void wpinSubpageHttpFailureKeepsLastSuccessfulSyncAndSnapshots(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        Page page = wpinApplyPage(wpinJobCommRow("apply_jobs_list", "10415", "合适", "2026-12-06 12:00"));
        stubWpinSubpage(page, WPIN_INTERVIEW_URL, 200, WPIN_INTERVIEW_URL, "<div class='list_empty'></div>");
        stubWpinSubpage(page, WPIN_ATTENTION_URL, 200, WPIN_ATTENTION_URL, "<div class='list_empty'></div>");
        var fetcher = fetcherOnPage("wpin", page);
        h.syncService.setCommFetcher(fetcher);
        assertEquals(1, h.syncService.syncPlatforms(List.of("wpin")).getSyncedPlatformsCount());
        var mapper = (PlatformCommSyncStateMapper) ReflectionTestUtils.getField(h.syncService, "syncStateMapper");
        LocalDateTime previousSync = mapper.selectById("wpin").getLastSyncedAt();

        when(page.content()).thenReturn(wpinJobCommRow("apply_jobs_list", "10415", "不合适", "2026-12-06 13:00"));
        stubWpinSubpage(page, WPIN_ATTENTION_URL, 503, WPIN_ATTENTION_URL, "<div class='list_empty'></div>");
        assertEquals(0, h.syncService.syncPlatforms(List.of("wpin")).getSyncedPlatformsCount());
        var state = mapper.selectById("wpin");
        assertEquals(PlatformCommFetcher.STATUS_ERROR, state.getLastStatus());
        assertEquals(previousSync, state.getLastSyncedAt());
        assertEquals(PlatformCommSyncService.COMM_INTERESTED,
                h.syncService.loadSnapshotFeed("wpin", "ALL").items().getFirst().getCommStatus());
    }

    @Test
    void wpinSubpageRiskTakesPriorityOverLoginAndStopsFurtherReads() {
        Page page = wpinApplyPage("<div class='list_empty'></div>");
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        var fetcher = fetcherOnPage("wpin", page);
        ReflectionTestUtils.setField(fetcher, "platformRiskCooldown", cooldown);
        String loginUrl = "https://www.wpinjobs.com/members/login.htm";
        stubWpinSubpage(page, WPIN_INTERVIEW_URL, 403, loginUrl, "<div>请完成安全验证</div>");

        assertEquals(PlatformCommFetcher.STATUS_RISK_PAUSED, fetcher.fetchPlatformComm("wpin").status());
        verify(cooldown).recordPause(eq("wpin"), any());
        verify(page, never()).evaluate(anyString(), eq(WPIN_ATTENTION_URL));

        stubWpinSubpage(page, WPIN_INTERVIEW_URL, 200, loginUrl, "<div>手机号登录</div>");
        assertEquals(PlatformCommFetcher.STATUS_NOT_LOGGED_IN, fetcher.fetchPlatformComm("wpin").status());
        verifyNoMoreInteractions(cooldown);
        verify(page, never()).evaluate(anyString(), eq(WPIN_ATTENTION_URL));
    }

    private static String wpinJobCommRow(String listClass, String jid, String label, String timestamp) {
        return """
                <div class="%s J_hoverbut">
                  <a href="/jobs/jobs-show-%s-.htm">设备维护</a>
                  <a href="/company/company-show-122-.htm">海榕工程</a>
                  <span>%s</span> %s
                </div>
                """.formatted(listClass, jid, label, timestamp);
    }

    private static Page wpinApplyPage(String html) {
        Page page = mock(Page.class);
        Response response = response(WPIN_APPLY_URL, html);
        when(response.ok()).thenReturn(true);
        when(page.navigate(eq(WPIN_APPLY_URL), any(Page.NavigateOptions.class))).thenReturn(response);
        when(page.url()).thenReturn(WPIN_APPLY_URL);
        when(page.content()).thenReturn(html);
        return page;
    }

    private static void stubWpinSubpage(Page page, String url, int status, String finalUrl, String html) {
        when(page.evaluate(anyString(), eq(url)))
                .thenReturn(Map.of("ok", status == 200, "statusCode", status, "finalUrl", finalUrl, "html", html));
    }

    @Test
    void zhilianDispatchesDelayedInterviewAndKeepsReportedZeroUnread() {
        Page page = mock(Page.class);
        AtomicReference<Consumer<Response>> listener = new AtomicReference<>();
        AtomicReference<String> url = new AtomicReference<>();
        when(page.url()).thenAnswer(inv -> url.get());
        doAnswer(inv -> { listener.set(inv.getArgument(0)); return null; }).when(page).onResponse(any());
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            url.set(target);
            if (target.endsWith("/schedule")) {
                listener.get().accept(response("https://i.zhaopin.com/schedule/feedback", "{\"code\":200,\"data\":[]}"));
            } else if (target.endsWith("/im")) {
                listener.get().accept(response("https://i.zhaopin.com/imV2/getTalkList", """
                        {"code":200,"data":[{"jobNumber":"CC123","unreadCount":3,"lastSenderRole":"HR","lastMsg":"感谢关注"}]}
                        """));
                listener.get().accept(response("https://i.zhaopin.com/feedback/notify/countUnread", "{\"code\":200,\"data\":{\"totalCount\":0}}"));
            }
            return null;
        });
        doAnswer(inv -> {
            assertEquals("https://i.zhaopin.com/schedule?component=interview", url.get());
            listener.get().accept(response("https://cgate.zhaopin.com/feedback/interview/listInterview", """
                    {"code":200,"data":[{"jobNumber":"CC123","interviewTime":"2026-12-03 14:30"}]}
                    """));
            return null;
        }).when(page).waitForTimeout(250);
        var result = fetcherOnPage("zhilian", page).fetchPlatformComm("zhilian");
        assertEquals(PlatformCommFetcher.STATUS_SUCCESS, result.status());
        assertEquals(0, result.unreadTotal());
        assertEquals(1, result.items().size());
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, result.items().get(0).commStatus());
        verify(page).waitForTimeout(250);
    }

    @Test
    void zhilianNumericFeedbackRequiresOneCorroboratingFullJobNumber(@TempDir Path tempDir) {
        Page page = mock(Page.class);
        AtomicReference<Consumer<Response>> listener = new AtomicReference<>();
        AtomicReference<String> url = new AtomicReference<>();
        when(page.url()).thenAnswer(inv -> url.get());
        doAnswer(inv -> { listener.set(inv.getArgument(0)); return null; }).when(page).onResponse(any());
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            url.set(target);
            if (target.endsWith("/schedule")) {
                listener.get().accept(response("https://i.zhaopin.com/schedule/feedback", """
                        {"code":200,"data":[
                          {"jobId":12345678901,"jobName":"数据分析师"},
                          {"jobId":12345678902,"jobName":"项目经理"},
                          {"jobId":12345678903,"jobName":"财务专员"},
                          {"jobId":12345678904,"jobName":"销售代表","companyName":"甲公司"}]}
                        """));
            } else if (target.endsWith("/im")) {
                listener.get().accept(response("https://i.zhaopin.com/imV2/getTalkList", """
                        {"code":200,"data":[
                          {"jobNumber":"CCL1111111111J12345678901","jobName":"数据分析师","companyName":"示例公司","unreadCount":2},
                          {"jobNumber":"CC222222222J12345678909","jobName":"数据分析师","companyName":"另一公司"},
                          {"jobNumber":"CCL1111111111J12345678902","jobName":"项目经理"},
                          {"jobNumber":"CC222222222J12345678902","jobName":"项目经理"},
                          {"jobNumber":"CC111111111J12345678903","jobName":"文员"},
                          {"jobNumber":"CC111111111J12345678904","jobName":"销售代表","companyName":"乙公司"}]}
                        """));
            } else if (target.endsWith("component=interview")) {
                listener.get().accept(response("https://cgate.zhaopin.com/feedback/interview/listInterview",
                        "{\"code\":200,\"data\":[]}"));
            }
            return null;
        });
        var batch = fetcherOnPage("zhilian", page).fetchPlatformComm("zhilian");
        assertEquals(PlatformCommFetcher.STATUS_SUCCESS, batch.status());
        assertEquals(9, batch.items().size(), "只合并一对有唯一编号和一致岗位名的反馈与会话");
        var local = sampleJob(901L, "zhilian", "CCL1111111111J12345678901", "示例公司", "数据分析师", "面议");
        local.setDeliveryStatus("未投递");
        var other = sampleJob(902L, "zhilian", "CC222222222J12345678909", "另一公司", "数据分析师", "面议");
        other.setDeliveryStatus("未投递");
        var merged = batch.items().stream().filter(i -> local.getEncryptId().equals(i.externalJobKey()))
                .findFirst().orElseThrow();
        assertEquals("ZHILIAN_FEEDBACK", merged.rawSource());
        assertEquals(local.getEncryptId(), merged.externalThreadKey());
        assertEquals("https://www.zhaopin.com/jobdetail/" + local.getEncryptId() + ".htm", merged.externalUrl());
        assertEquals("示例公司", merged.companyName());
        assertEquals(2, merged.unreadCount());
        assertEquals(5, batch.items().stream().filter(i -> "ZHILIAN_IM".equals(i.rawSource())).count());
        TestHarness h = createHarness(tempDir);
        h.registerPlatformJobs("zhilian", local, other);
        var jobs = mock(ZhilianService.class);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", jobs);
        h.syncService.ingestPlatformBatch("zhilian", batch, LocalDateTime.now());
        verify(jobs).syncAlreadyDeliveredById(901L);
        verify(jobs, never()).syncAlreadyDeliveredById(902L);
    }

    @Test
    void zhilianInterviewUrlLiveTalkListSchemaAndConservativeDeliveryBackfill(@TempDir Path tempDir) {
        // 1. 无 jobNumber 的智联面邀回退链接必须指向 /schedule?component=interview（不再是 404 的 /interview）
        String noJobInterview = """
                {"statusCode":200,"data":{"list":[{"interviewId":"iv-1","companyName":"测试数科","jobName":"Java工程师","interviewTime":"2026-12-12 10:00"}]}}
                """;
        var ivItems = PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(noJobInterview);
        assertEquals(1, ivItems.size());
        assertEquals("https://i.zhaopin.com/schedule?component=interview", ivItems.get(0).externalUrl());

        // 2. 现网 cgate /imapi/imV2/getTalkList 字段映射 + jobResumeId 保守分层
        String deliveredKey = "CC100000301J90000000301";
        String prechatKey = "CC100000302J90000000302";
        String rejectedKey = "CC100000303J90000000303";
        String liveTalkJson = """
                {
                  "code": 200,
                  "data": [
                    {
                      "sessionid": "s-delivered",
                      "jobNumber": "%s",
                      "jobResumeId": 987654321,
                      "companyName": "已投科技",
                      "jobName": "后端工程师",
                      "hrName": "王女士",
                      "staffJob": "招聘经理",
                      "senderType": 1,
                      "unreadCount": 1,
                      "text": "你好，看到你的简历了",
                      "sendTime": 1765000000000
                    },
                    {
                      "sessionid": "s-prechat",
                      "jobNumber": "%s",
                      "jobResumeId": 0,
                      "companyName": "先聊聊科技",
                      "jobName": "系统架构师",
                      "hrName": "李先生",
                      "staffJob": "HRBP",
                      "senderType": 1,
                      "unreadCount": 0,
                      "text": "您好，看您背景不错，方便聊下吗",
                      "sendTime": 1765000100000
                    },
                    {
                      "sessionid": "s-rejected",
                      "jobNumber": "%s",
                      "jobResumeId": 12345,
                      "companyName": "筛掉科技",
                      "jobName": "运维开发",
                      "senderType": 1,
                      "inappropriateC": true,
                      "text": "感谢关注"
                    }
                  ]
                }
                """.formatted(deliveredKey, prechatKey, rejectedKey);
        var talkItems = PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(liveTalkJson);
        assertEquals(3, talkItems.size());
        assertEquals("ZHILIAN_IM_DELIVERED", talkItems.get(0).rawSource());
        assertEquals("招聘经理", talkItems.get(0).hrTitle());
        assertTrue(talkItems.get(0).lastMessageFromHr());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, talkItems.get(0).commStatus());
        assertEquals("ZHILIAN_IM", talkItems.get(1).rawSource());
        assertEquals(PlatformCommSyncService.COMM_REJECTED, talkItems.get(2).commStatus());

        // 3. 保守回写本地已投递：仅 ZHILIAN_FEEDBACK / ZHILIAN_INTERVIEW / ZHILIAN_IM_DELIVERED 触发，普通 ZHILIAN_IM 绝不误标
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity localDelivered = sampleJob(301L, "zhilian", deliveredKey, "已投科技", "后端工程师", "15-20K");
        localDelivered.setDeliveryStatus("未投递");
        BossJobDataEntity localPrechat = sampleJob(302L, "zhilian", prechatKey, "先聊聊科技", "系统架构师", "20-30K");
        localPrechat.setDeliveryStatus("未投递");
        h.registerPlatformJobs("zhilian", localDelivered, localPrechat);

        ZhilianService zlSvc = mock(ZhilianService.class);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", zlSvc);
        h.setBatch("zhilian", new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "同步成功", 1,
                List.of(talkItems.get(0), talkItems.get(1))));
        h.syncService.syncPlatforms(List.of("zhilian"));

        verify(zlSvc, times(1)).syncAlreadyDeliveredById(301L);
        verify(zlSvc, never()).syncAlreadyDeliveredById(302L);

        // 4. 腾讯云 EdgeOne 安全验证特征识别
        assertTrue(PlaywrightPlatformCommFetcher.isZhilianEdgeOneChallenge("Security Verification", ""));
        assertTrue(PlaywrightPlatformCommFetcher.isZhilianEdgeOneChallenge("", "Protected by Tencent Cloud EdgeOne"));
        assertFalse(PlaywrightPlatformCommFetcher.isZhilianEdgeOneChallenge("智联招聘", "职位详情"));
    }

    @Test
    void fetchLocalJobOriginalJdUpdatesActiveJobAndMarksClosedJob(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity localLiepin = sampleJob(77001L, "liepin", "77001", "示例数科", "AI方案经理", "15-22K");
        localLiepin.setJobDescription("");
        localLiepin.setJobUrl("https://www.liepin.com/job/77001.shtml");
        h.registerPlatformJobs("liepin", localLiepin);

        com.zeqi.application.service.LiepinService lpSvc = mock(com.zeqi.application.service.LiepinService.class);
        PreScreenScoringService preScreen = mock(PreScreenScoringService.class);
        PreferenceProfileService prefSvc = mock(PreferenceProfileService.class);
        ScoringModels.PreferenceProfileDto profile = ScoringModels.PreferenceProfileDto.builder().build();
        when(prefSvc.getOrCreateActiveProfile()).thenReturn(profile);
        when(preScreen.rescoreJob("liepin", 77001L, profile)).thenReturn(1);
        ReflectionTestUtils.setField(h.syncService, "liepinService", lpSvc);
        ReflectionTestUtils.setField(h.syncService, "preScreenScoringService", preScreen);
        ReflectionTestUtils.setField(h.syncService, "preferenceProfileService", prefSvc);

        // 1. 原岗正常拉回完整 JD -> 回填并重算初筛
        h.detailFetcher = () -> new FetchedJobDetail(
                PlatformCommFetcher.STATUS_SUCCESS, "已拉取", "77001", null,
                "AI方案经理", "示例数科", "15-22K", "成都", "3-5年", "本科",
                "人工智能", "100-499人", "B轮", "高新区", null, null, null,
                "负责行业大模型方案规划与客户交付，熟练掌握政企项目推进与跨团队协作。", "[\"五险一金\"]",
                "https://www.liepin.com/job/77001.shtml");
        var fetched = h.syncService.fetchLocalJobOriginalJd("liepin", 77001L, null);
        assertTrue(fetched.fetched());
        assertFalse(fetched.closed());
        assertEquals(1, fetched.rescoredCount());
        verify(lpSvc).updateDetailFields(eq(77001L), contains("行业大模型方案规划"), eq("高新区"), isNull(),
                eq("[\"五险一金\"]"), eq("人工智能"), eq("100-499人"), eq("B轮"));
        verify(preScreen).rescoreJob("liepin", 77001L, profile);

        // 2. 原岗已暂停招聘 -> 调用平台专用停招方法（不走 user_archived 手动归档），且必须校验落库成功
        when(lpSvc.markLiepinJobClosedWithoutTouchingUpdatedAt(77001L)).thenReturn(true);
        h.detailFetcher = () -> FetchedJobDetail.closed("该职位已暂停招聘");
        var closed = h.syncService.fetchLocalJobOriginalJd("liepin", 77001L, null);
        assertTrue(closed.closed());
        assertFalse(closed.fetched());
        verify(lpSvc).markLiepinJobClosedWithoutTouchingUpdatedAt(77001L);
        verify(h.adapters.get("liepin"), never()).updateObservationStatus(anyLong(), anyString());

        // 3. 若停招状态落库返回 false，必须抛错而非假报成功
        when(lpSvc.markLiepinJobClosedWithoutTouchingUpdatedAt(77001L)).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> h.syncService.fetchLocalJobOriginalJd("liepin", 77001L, null));
    }

    @Test
    void zhilianTabVerificationStopsNavigationUnparsedNonEmptyFailsAndDeliveredEvidencePersistsAcrossSyncs(@TempDir Path tempDir) {
        // 1. 智联分栏切换遇到安全验证 -> 立即返回 RISK_PAUSED，绝不继续导航到 /im
        Page verifyPage = mock(Page.class);
        AtomicReference<Consumer<Response>> listener1 = new AtomicReference<>();
        AtomicReference<String> url1 = new AtomicReference<>();
        when(verifyPage.url()).thenAnswer(inv -> url1.get());
        doAnswer(inv -> { listener1.set(inv.getArgument(0)); return null; }).when(verifyPage).onResponse(any());
        when(verifyPage.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            url1.set(target);
            if (target.endsWith("/schedule")) {
                listener1.get().accept(response("https://fe-api.zhaopin.com/c/i/schedule/feedback", "{\"code\":200,\"data\":[]}"));
            }
            return null;
        });
        com.microsoft.playwright.Locator viewedTab = mock(com.microsoft.playwright.Locator.class);
        when(viewedTab.first()).thenReturn(viewedTab);
        when(viewedTab.count()).thenReturn(1);
        when(viewedTab.isVisible()).thenReturn(true);
        doAnswer(inv -> {
            url1.set("https://www.zhaopin.com/security-check");
            return null;
        }).when(viewedTab).click(any(com.microsoft.playwright.Locator.ClickOptions.class));
        com.microsoft.playwright.Locator emptyLoc = mock(com.microsoft.playwright.Locator.class);
        when(emptyLoc.first()).thenReturn(emptyLoc);
        when(emptyLoc.count()).thenReturn(0);
        when(verifyPage.locator(anyString())).thenReturn(emptyLoc);
        when(verifyPage.locator(contains("被查看"))).thenReturn(viewedTab);

        var verifyResult = fetcherOnPage("zhilian", verifyPage).fetchPlatformComm("zhilian");
        assertEquals(PlatformCommFetcher.STATUS_RISK_PAUSED, verifyResult.status());
        verify(verifyPage, never()).navigate(eq("https://i.zhaopin.com/im"), any(Page.NavigateOptions.class));

        // 2. 投递反馈返回非空数组但无法解析出记录时，绝不被空的聊天/面邀列表掩盖成成功
        Page parseFailPage = mock(Page.class);
        AtomicReference<Consumer<Response>> listener2 = new AtomicReference<>();
        AtomicReference<String> url2 = new AtomicReference<>();
        when(parseFailPage.url()).thenAnswer(inv -> url2.get());
        when(parseFailPage.locator(anyString())).thenReturn(emptyLoc);
        doAnswer(inv -> { listener2.set(inv.getArgument(0)); return null; }).when(parseFailPage).onResponse(any());
        when(parseFailPage.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            url2.set(target);
            if (target.endsWith("/schedule")) {
                listener2.get().accept(response("https://fe-api.zhaopin.com/c/i/schedule/feedback",
                        "{\"code\":200,\"data\":{\"list\":[{\"unrecognizedField\":\"broken\"}]}}"));
            } else if (target.endsWith("/im")) {
                listener2.get().accept(response("https://cgate.zhaopin.com/imapi/imV2/getTalkList",
                        "{\"code\":200,\"data\":[]}"));
            } else if (target.contains("component=interview")) {
                listener2.get().accept(response("https://cgate.zhaopin.com/feedback/interview/listInterview",
                        "{\"statusCode\":200,\"statusDescription\":\"成功\"}"));
            }
            return null;
        });
        var parseFailResult = fetcherOnPage("zhilian", parseFailPage).fetchPlatformComm("zhilian");
        assertEquals(PlatformCommFetcher.STATUS_ERROR, parseFailResult.status());

        // 3. 跨次同步时普通 ZHILIAN_IM 不得覆盖快照里已核实的 ZHILIAN_IM_DELIVERED 投递凭证
        TestHarness h = createHarness(tempDir);
        h.registerPlatformJobs("zhilian");
        LocalDateTime t1 = LocalDateTime.now().minusMinutes(5);
        String keepDelivKey = "CC100000801J90000000801";
        ingest(h, new FetchedCommItem("zhilian", keepDelivKey, keepDelivKey, "保留凭证科技", "后端开发", "15-20K",
                "王女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR 已回复", 1,
                "看到你的简历了", true, t1, "刚刚", "https://www.zhaopin.com/jobdetail/" + keepDelivKey + ".htm",
                "ZHILIAN_IM_DELIVERED"), t1);
        ingest(h, new FetchedCommItem("zhilian", keepDelivKey, keepDelivKey, "保留凭证科技", "后端开发", "15-20K",
                "王女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR 已回复", 0,
                "你好方便聊聊吗", true, t1.plusMinutes(2), "刚刚", "https://www.zhaopin.com/jobdetail/" + keepDelivKey + ".htm",
                "ZHILIAN_IM"), t1.plusMinutes(2));

        var snap = h.syncService.loadSnapshotFeed("zhilian", "ALL").items().stream()
                .filter(s -> keepDelivKey.equals(s.getExternalThreadKey())).findFirst().orElseThrow();
        assertEquals("ZHILIAN_IM_DELIVERED", snap.getRawSource(), "普通聊天不得覆盖已确认的智联投递凭证");

        // 4. 该岗位后来采入本地库（仍未投递）后，下一次仅同步到普通 ZHILIAN_IM 时，应复用快照里已核实的投递凭证回写已投递
        BossJobDataEntity laterScraped = sampleJob(801L, "zhilian", keepDelivKey, "保留凭证科技", "后端开发", "15-20K");
        laterScraped.setDeliveryStatus("未投递");
        h.registerPlatformJobs("zhilian", laterScraped);
        ZhilianService zlSvc2 = mock(ZhilianService.class);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", zlSvc2);
        ingest(h, new FetchedCommItem("zhilian", keepDelivKey, keepDelivKey, "保留凭证科技", "后端开发", "15-20K",
                "王女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR 已回复", 0,
                "再聊一下", true, t1.plusMinutes(4), "刚刚", "https://www.zhaopin.com/jobdetail/" + keepDelivKey + ".htm",
                "ZHILIAN_IM"), t1.plusMinutes(4));
        verify(zlSvc2, times(1)).syncAlreadyDeliveredById(801L);

        // 5. 51job 翻页点击跳到登录页后超时抛错，必须立即返回 NOT_LOGGED_IN，绝不继续导航面试页
        Page j51Page = mock(Page.class);
        AtomicReference<String> j51Url = new AtomicReference<>("https://i.51job.com/userset/my_apply.php?type=sh&lang=c");
        when(j51Page.url()).thenAnswer(inv -> j51Url.get());
        when(j51Page.locator(anyString())).thenReturn(emptyLoc);
        when(j51Page.evaluate(anyString())).thenReturn(List.of(
                Map.of("href", "https://jobs.51job.com/all/174130299.html", "jobName", "后端", "companyName", "测试", "statusText", "已投递")
        ));
        com.microsoft.playwright.Locator nextBtn = mock(com.microsoft.playwright.Locator.class);
        when(nextBtn.first()).thenReturn(nextBtn);
        when(nextBtn.count()).thenReturn(1);
        when(nextBtn.isVisible()).thenReturn(true);
        doAnswer(inv -> {
            j51Url.set("https://login.51job.com/login.php");
            throw new com.microsoft.playwright.TimeoutError("pagination click timeout after redirect");
        }).when(nextBtn).click(any(com.microsoft.playwright.Locator.ClickOptions.class));
        when(j51Page.locator(contains("下一页"))).thenReturn(nextBtn);

        var j51Res = fetcherOnPage("51job", j51Page).fetchPlatformComm("job51");
        assertEquals(PlatformCommFetcher.STATUS_NOT_LOGGED_IN, j51Res.status());
        verify(j51Page, never()).navigate(contains("tagType=ms"), any(Page.NavigateOptions.class));
    }

    @Test
    void badgeSummaryGradesUrgentVsNormalAndIncludesUpcomingInterviews(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        LocalDateTime now = LocalDateTime.now();

        // 初始无动态 -> none
        OffersBadgeSummaryDto empty = h.syncService.getBadgeSummary();
        assertEquals("none", empty.getBadgeTone());
        assertEquals(0, empty.getBadgeNumber());

        // 1 条已读待认领 -> normal(1)
        ingest(h, new FetchedCommItem("boss", "t-normal", "job-n", "青松家居", "拼多多运营", "8-12K",
                "林女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 0,
                "你好，我们这边在招拼多多运营专员", true, now.minusHours(3), "今天", null, "BOSS_CHAT"), now);
        OffersBadgeSummaryDto normal = h.syncService.getBadgeSummary();
        assertEquals("normal", normal.getBadgeTone());
        assertEquals(1, normal.getBadgeNumber());
        assertEquals(1, normal.getPendingCount());

        // 新增 1 条未读 HR 回复 + 1 条面试邀请 -> urgent(2)
        ingest(h, new FetchedCommItem("boss", "t-unread", "job-u", "青禾互动", null, "15-20K",
                "周先生", "HRBP", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 2,
                "方便发份简历吗", true, now.minusMinutes(20), "刚刚", null, "BOSS_CHAT"), now);
        ingest(h, new FetchedCommItem("boss", "t-invite", "job-i", "星云数科", "运营经理", "18-25K",
                "陈女士", "招聘负责人", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试", 1,
                "方便约一下明天下午面试吗", true, now.minusMinutes(5), "刚刚", null, "BOSS_CHAT"), now);

        OffersBadgeSummaryDto urgent = h.syncService.getBadgeSummary();
        assertEquals("urgent", urgent.getBadgeTone());
        assertEquals(2, urgent.getHighPriorityCount());
        assertEquals(2, urgent.getBadgeNumber());
        assertEquals(1, urgent.getInterviewInviteCount());
        assertEquals(2, urgent.getUnreadThreadCount());

        // 再增加 1 场未来 24 小时内的已排期面试 -> highPriorityCount 增至 3
        var tracker = h.trackerService.upsertOffDbTracker("boss", "comm:manual-iv", "远景科技", "高级运营",
                ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED);
        String tomorrow = now.plusHours(24).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        h.trackerService.updateTrackerById(tracker.getId(), ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED,
                "一面", tomorrow, null, null);

        OffersBadgeSummaryDto withInterview = h.syncService.getBadgeSummary();
        assertEquals(1, withInterview.getUpcomingInterviewCount());
        assertEquals(3, withInterview.getHighPriorityCount());
        assertEquals(3, withInterview.getBadgeNumber());
        assertTrue(withInterview.getTooltipSummary().contains("72h 内面试"));
    }

    @Test
    void unreadExplicitSpamIsFlaggedAsNoiseWhileRealUnreadReplyStaysUrgent(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        LocalDateTime now = LocalDateTime.now();

        ingest(h, new FetchedCommItem("boss", "t-unread-spam", null, "星海互娱科技", null, null,
                "杜女士", "人事经理", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 2,
                "哈喽，我司正在招聘不露脸语音男主播，零基础可培训，包住日结", true, now.minusMinutes(10), "刚刚", null, "BOSS_CHAT"), now);
        ingest(h, new FetchedCommItem("boss", "t-unread-real", null, "青禾互动", null, "15-20K",
                "周先生", "HRBP", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 1,
                "我们公司的电话销售岗位需要补一份简历，方便发给我吗", true, now.minusMinutes(5), "刚刚", null, "BOSS_CHAT"), now);

        var feed = h.syncService.loadSnapshotFeed("boss", "PENDING");
        assertEquals(2, feed.items().size());
        var realItem = feed.items().stream().filter(i -> "青禾互动".equals(i.getCompanyName())).findFirst().orElseThrow();
        var spamItem = feed.items().stream().filter(i -> "星海互娱科技".equals(i.getCompanyName())).findFirst().orElseThrow();
        assertFalse(realItem.isSuspectedNoise());
        assertTrue(spamItem.isSuspectedNoise());

        OffersBadgeSummaryDto badge = h.syncService.getBadgeSummary();
        assertEquals("urgent", badge.getBadgeTone());
        assertEquals(1, badge.getHighPriorityCount());
        assertEquals(1, badge.getUnreadThreadCount());
        assertEquals(1, badge.getSuspectedNoiseCount());
    }

    @Test
    void noiseTriageBoostsTrackMatchedOpportunitiesAndBatchDismissClearsSpam(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        // 注入活跃求职方向「拼多多运营」
        JobTrackMapper trackMapper = mock(JobTrackMapper.class);
        var pddTrack = new com.zeqi.application.scoring.entity.JobTrackEntity();
        pddTrack.setId(10L);
        pddTrack.setName("拼多多运营");
        pddTrack.setSearchKeywordsJson("[\"拼多多运营\",\"电商运营\"]");
        pddTrack.setEnabled(1);
        when(trackMapper.selectList(any())).thenReturn(List.of(pddTrack));
        ReflectionTestUtils.setField(h.syncService, "jobTrackMapper", trackMapper);

        LocalDateTime now = LocalDateTime.now();
        // 1. 疑似群发：不露脸语音男主播
        ingest(h, new FetchedCommItem("boss", "t-spam-host", null, "星海互娱科技", null, null,
                "杜女士", "人事经理", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 0,
                "哈喽，我司正在招聘不露脸语音男主播，零基础可培训，包住日结", true, now.minusDays(5), "11月28日", null, "BOSS_CHAT"), now);
        // 2. 疑似群发：18 天前通用模板问候
        ingest(h, new FetchedCommItem("boss", "t-stale-cold", null, "云杉科技", null, null,
                "陆女士", "人事专员", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 0,
                "你好，在考虑新的工作机会吗？[微笑]", true, now.minusDays(18), "11月13日", null, "BOSS_CHAT"), now);
        // 3. 精准方向匹配机会：拼多多运营专员
        ingest(h, new FetchedCommItem("boss", "t-real-pdd", null, "青松家居", null, null,
                "林女士", "人力资源岗", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 0,
                "你好，我们这边正在招聘拼多多运营专员，非常希望能进一步沟通", true, now.minusDays(6), "11月26日", null, "BOSS_CHAT"), now);

        var feed = h.syncService.loadSnapshotFeed("ALL", "PENDING");
        assertEquals(3, feed.items().size());
        // 精准匹配机会应自动置顶排第 1，且标出匹配方向
        PlatformCommSnapshotDto first = feed.items().get(0);
        assertEquals("青松家居", first.getCompanyName());
        assertTrue(first.isMatchesTrackKeyword());
        assertEquals("拼多多运营", first.getMatchedTrackName());
        assertFalse(first.isSuspectedNoise());

        // 其余两条应被识别为疑似群发并沉底
        assertTrue(feed.items().get(1).isSuspectedNoise());
        assertTrue(feed.items().get(2).isSuspectedNoise());

        OffersBadgeSummaryDto badgeBefore = h.syncService.getBadgeSummary();
        assertEquals(3, badgeBefore.getPendingCount());
        assertEquals(1, badgeBefore.getActionablePendingCount());
        assertEquals(2, badgeBefore.getSuspectedNoiseCount());

        // 一键批量忽略疑似群发 -> 仅忽略 2 条噪音，保留「青松家居」
        int dismissed = h.syncService.batchDismissSnapshots(BatchDismissCommRequest.builder()
                .mode("SUSPECTED_NOISE")
                .platform("ALL")
                .build());
        assertEquals(2, dismissed);

        var afterFeed = h.syncService.loadSnapshotFeed("ALL", "PENDING");
        assertEquals(1, afterFeed.items().size());
        assertEquals("青松家居", afterFeed.items().get(0).getCompanyName());
    }

    @Test
    void quietAutoSyncSkipsDormantSavedSessionsAndRespectsIntervalCooldown(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        AtomicInteger bossCalls = new AtomicInteger(0);
        AtomicInteger zhilianCalls = new AtomicInteger(0);

        // boss 热态在线，zhilian 仅保存凭证（待命休眠态）
        h.syncService.setCommFetcher(new PlatformCommFetcher() {
            @Override
            public boolean isPlatformLoggedIn(String platform) {
                return "boss".equals(ScoringModels.normalizePlatform(platform));
            }

            @Override
            public boolean hasPlatformSavedSession(String platform) {
                String p = ScoringModels.normalizePlatform(platform);
                return "boss".equals(p) || "zhilian".equals(p);
            }

            @Override
            public boolean isPlatformHot(String platform) {
                return isPlatformLoggedIn(platform);
            }

            @Override
            public FetchedCommBatch fetchPlatformComm(String platform) {
                throw new AssertionError("automatic sync used a path that may wake the browser");
            }

            @Override
            public FetchedCommBatch fetchPlatformCommHot(String platform) {
                String p = ScoringModels.normalizePlatform(platform);
                if ("boss".equals(p)) {
                    bossCalls.incrementAndGet();
                    return new FetchedCommBatch("boss", STATUS_SUCCESS, "ok", 0, List.of());
                }
                if ("zhilian".equals(p)) {
                    zhilianCalls.incrementAndGet();
                    return new FetchedCommBatch("zhilian", STATUS_SUCCESS, "ok", 0, List.of());
                }
                return FetchedCommBatch.skippedNotLoggedIn(p, "未登录");
            }

            @Override
            public FetchedJobDetail fetchSingleJobDetail(String platform, String jobUrl, String externalJobKey) {
                return FetchedJobDetail.error("unused");
            }
        });

        // 1. 首次自动拉取：只拉热态在线的 boss，绝不唤醒待命的 zhilian
        var first = h.syncService.syncPlatformsQuietAuto(null, 30, "后台定时拉取");
        assertNotNull(first);
        assertEquals(1, first.getSyncedPlatformsCount());
        assertEquals(1, bossCalls.get());
        assertEquals(0, zhilianCalls.get(), "后台自动拉取绝不应唤醒待命休眠态平台");

        // 2. 间隔内再次触发自动拉取：被 30 分钟最小间隔拦截
        var second = h.syncService.syncPlatformsQuietAuto(null, 30, "进页自动补拉");
        assertNull(second);
        assertEquals(1, bossCalls.get());

        // 3. 自动同步配置区间边界保护（15~240 分钟）
        var clampedLow = h.syncService.saveAutoSyncConfig(CommAutoSyncConfigDto.builder()
                .syncAfterScan(true).syncOnPageOpen(true).periodicEnabled(true).intervalMinutes(3).build());
        assertEquals(15, clampedLow.getIntervalMinutes());
        var clampedHigh = h.syncService.saveAutoSyncConfig(CommAutoSyncConfigDto.builder()
                .syncAfterScan(true).syncOnPageOpen(false).periodicEnabled(false).intervalMinutes(999).build());
        assertEquals(240, clampedHigh.getIntervalMinutes());
        assertFalse(clampedHigh.isSyncOnPageOpen());
    }

    @Test
    void quietAutoSyncRespectsSharedRiskAndFailedAttemptInterval(@TempDir Path tempDir) {
        var h = createHarness(tempDir);
        PlatformCommFetcher fetcher = mock(PlatformCommFetcher.class);
        when(fetcher.isPlatformHot("boss")).thenReturn(true);
        when(fetcher.fetchPlatformCommHot("boss")).thenThrow(new IllegalStateException("fetch failed"));
        h.syncService.setCommFetcher(fetcher);
        PlatformRiskCooldown risk = mock(PlatformRiskCooldown.class);
        ReflectionTestUtils.setField(h.syncService, "platformRiskCooldown", risk);
        when(risk.isActive(eq("boss"), any())).thenReturn(true);
        assertTrue(h.syncService.findEligibleAutoSyncPlatforms(List.of("boss"), 30).isEmpty());
        verify(fetcher, never()).fetchPlatformCommHot("boss");

        when(risk.isActive(eq("boss"), any())).thenReturn(false);
        h.syncService.syncPlatformsQuietAuto(List.of("boss"), 30, "test");
        h.syncService.syncPlatformsQuietAuto(List.of("boss"), 30, "test");
        verify(fetcher).fetchPlatformCommHot("boss");
        verify(fetcher, never()).fetchPlatformComm(anyString());
    }

    @Test
    void batchIdsDismissOnlyPendingRowsOnTheSelectedPlatform(@TempDir Path tempDir) {
        var h = createHarness(tempDir);
        var now = LocalDateTime.now();
        ingest(h, comm("boss", "b", "boss-b", PlatformCommSyncService.COMM_REPLIED, now, "你好"), now);
        ingest(h, comm("boss", "b2", "boss-b2", PlatformCommSyncService.COMM_REPLIED, now, "你好"), now);
        ingest(h, comm("liepin", "l", "liepin-l", PlatformCommSyncService.COMM_REPLIED, now, "你好"), now);
        var bossRows = h.syncService.loadSnapshotFeed("boss", "PENDING").items();
        var claimed = bossRows.getFirst();
        var pending = bossRows.getLast();
        var otherPlatform = h.syncService.loadSnapshotFeed("liepin", "PENDING").items().getFirst();
        h.syncService.claimSnapshot(claimed.getId());

        int dismissed = h.syncService.batchDismissSnapshots(BatchDismissCommRequest.builder()
                .mode("IDS").platform("boss")
                .ids(List.of(claimed.getId(), pending.getId(), otherPlatform.getId())).build());
        assertEquals(1, dismissed);
        assertEquals(claimed.getId(), h.syncService.loadSnapshotFeed("boss", "LINKED").items().getFirst().getId());
        assertEquals(otherPlatform.getId(), h.syncService.loadSnapshotFeed("liepin", "PENDING").items().getFirst().getId());
    }

    @Test
    void changingAnAutoIntervalPreservesTheSavedFlags(@TempDir Path tempDir) {
        var h = createHarness(tempDir);
        var defaults = h.syncService.loadAutoSyncConfig();
        assertTrue(defaults.isSyncAfterScan());
        assertTrue(defaults.isSyncOnPageOpen());
        assertTrue(defaults.isPeriodicEnabled());
        assertEquals(60, defaults.getIntervalMinutes());
        assertEquals("08:00-23:00", defaults.getActiveHours());
        assertTrue(defaults.isAvoidInterruptingUser());

        h.syncService.patchAutoSyncConfig(new CommAutoSyncConfigPatch(false, false, null, null, null, false));
        var saved = h.syncService.patchAutoSyncConfig(new CommAutoSyncConfigPatch(null, null, null, 120, null));
        assertEquals(120, saved.getIntervalMinutes());
        assertFalse(saved.isSyncAfterScan());
        assertFalse(saved.isSyncOnPageOpen());
        assertTrue(saved.isPeriodicEnabled());
        assertFalse(saved.isAvoidInterruptingUser());
    }

    @Test
    void favoriteDetailDistinguishesVerificationFromLoginAndPersistsOnlyVerification() {
        Page page = mock(Page.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        PlaywrightPlatformCommFetcher fetcher = fetcherOnPage("zhilian", page);
        ReflectionTestUtils.setField(fetcher, "platformRiskCooldown", cooldown);
        String jobKey = "CCL1000000123J90000000123";
        String jobUrl = "https://www.zhaopin.com/jobdetail/" + jobKey + ".html";

        when(page.url()).thenReturn("https://passport.zhaopin.com/login");
        var login = fetcher.fetchSingleJobDetail("zhilian", jobUrl, jobKey);
        assertEquals(PlatformCommFetcher.STATUS_NOT_LOGGED_IN, login.status());
        verifyNoInteractions(cooldown);

        when(page.url()).thenReturn("https://www.zhaopin.com/security-check");
        when(page.navigate(eq(jobUrl), any(Page.NavigateOptions.class)))
                .thenThrow(new com.microsoft.playwright.PlaywrightException("timeout after redirect"));
        var verify = fetcher.fetchSingleJobDetail("zhilian", jobUrl, jobKey);
        assertEquals(PlatformCommFetcher.STATUS_RISK_PAUSED, verify.status());
        verify(cooldown).recordPause(eq("zhilian"), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bindingLocalTrackerKeepsRejectionReview(boolean claimHasReview, @TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        var job = sampleJob(502L, "boss", "enc502", "示例公司", "后端开发", "10-15K");
        h.registerPlatformJobs("boss", job);
        var claimed = h.trackerService.upsertOffDbTracker("boss", "comm:enc502", job.getCompanyName(),
                job.getJobName(), ApplicationTrackerService.STAGE_REPLIED);
        var local = h.trackerService.upsertRejectionReviewByJob("boss", job.getId(),
                RejectionReviewDto.builder().stoppedRound("ROUND_1").reasonTags(List.of("项目深度"))
                        .stumbledQuestions("如何验证性能提升").reflectionSummary("补齐指标").build());
        var expected = local.getRejectionReview();
        if (claimHasReview) {
            expected = h.trackerService.upsertRejectionReviewByTrackerId(claimed.getId(),
                    RejectionReviewDto.builder().reflectionSummary("认领时已填写").build()).getRejectionReview();
        }
        assertNotNull(expected);

        ReflectionTestUtils.invokeMethod(h.trackerService, "bindCommTrackerToLocalJob",
                "boss", claimed.getJobKey(), local.getJobKey(), job.getId(), job.getCompanyName(), job.getJobName());

        var merged = h.trackerService.getTrackerByJobKey("boss", local.getJobKey());
        assertEquals(claimed.getId(), merged.getId());
        assertEquals(expected, merged.getRejectionReview(), "合并时应保留复盘内容与原更新时间");
    }

    @Test
    void deliveryUndoKeepsReviewAfterMovingBackToApplied(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        var job = sampleJob(503L, "boss", "enc503", "示例公司", "产品经理", "10-15K");
        h.registerPlatformJobs("boss", job);
        var tracked = h.trackerService.upsertRejectionReviewByJob("boss", job.getId(),
                RejectionReviewDto.builder().reflectionSummary("下次补充业务背景").build());
        h.trackerService.updateTrackerById(tracked.getId(), ApplicationTrackerService.STAGE_APPLIED,
                null, null, null, null);

        assertEquals(ApplicationTrackerService.UndoTrackerOutcome.PRESERVED_HAS_PROGRESS,
                h.trackerService.cleanupTrackerForDeliveryUndo("boss", job.getId()));
        assertEquals(tracked.getRejectionReview(),
                h.trackerService.getTrackerByJobKey("boss", tracked.getJobKey()).getRejectionReview());

        h.trackerService.upsertRejectionReviewByJob("boss", job.getId(), null);
        assertEquals(ApplicationTrackerService.UndoTrackerOutcome.DELETED,
                h.trackerService.cleanupTrackerForDeliveryUndo("boss", job.getId()), "清空复盘后可正常撤销空记录");
    }

    @Test
    void bindCommTrackerToLocalJobPreservesHigherResumeSentStatus(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity localJob = new BossJobDataEntity();
        localJob.setId(501L);
        localJob.setEncryptId("enc501");
        localJob.setEncryptUserId("usr501");
        localJob.setCompanyName("栖木科技");
        localJob.setJobName("后端架构师");
        h.registerPlatformJobs("boss", localJob);

        // 本地先打过招呼并附带了图片简历（IMAGE_SENT）
        h.trackerService.ensureAppliedForBossJob(localJob, ApplicationTrackerService.RESUME_IMAGE_SENT);
        // 用独立 commKey 模拟认领合并冲突场景
        var claimed = h.trackerService.upsertOffDbTracker("boss", "comm:enc501:usr501",
                "栖木科技", "后端架构师", ApplicationTrackerService.STAGE_REPLIED);
        assertNull(claimed.getResumeSentStatus());

        ReflectionTestUtils.invokeMethod(h.trackerService, "bindCommTrackerToLocalJob",
                "boss", "comm:enc501:usr501", "enc501:usr501", 501L, "栖木科技", "后端架构师");
        var merged = h.trackerService.getTrackerByJobKey("boss", "enc501:usr501");
        assertNotNull(merged);
        assertEquals(ApplicationTrackerService.RESUME_IMAGE_SENT, merged.getResumeSentStatus(),
                "合并库外认领记录与本地记录时，必须保留较高的 resume_sent_status");
    }

    @Test
    void notifyScanCompletedReschedulesWhenUserIsActive(@TempDir Path tempDir) throws Exception {
        TestHarness h = createHarness(tempDir);
        PlaywrightManager pm = mock(PlaywrightManager.class);
        when(pm.isAnyPlatformLoggingIn()).thenReturn(false);
        when(pm.isUserActiveInControlledBrowser()).thenReturn(true, false);

        var scheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(h.syncService);
        ReflectionTestUtils.setField(scheduler, "playwrightManager", pm);
        try {
            // 1. 正常扫岗结束的默认 5 秒延迟（未遇用户活跃）绝不能误报为不打扰顺延
            ReflectionTestUtils.invokeMethod(scheduler, "scheduleAfterScanSync", "boss", 0, 60L);
            assertFalse(scheduler.hasAnyDeferredSync(), "正常扫岗后 5 秒默认延迟绝不能误报 hasAnyDeferredSync=true");
            assertNull(scheduler.getDeferredHint(), "正常扫岗后延迟绝不能误报用户活跃顺延提示");

            // 2. 直接触发调度内部方法（0 秒首轮触发，遇用户活跃后应重排延后任务，而非直接丢弃，且正确标记顺延状态）
            ReflectionTestUtils.invokeMethod(scheduler, "scheduleAfterScanSync", "boss", 0, 0L);
            Thread.sleep(300L);
            @SuppressWarnings("unchecked")
            Map<String, ?> pending = (Map<String, ?>) ReflectionTestUtils.getField(scheduler, "pendingAfterScan");
            assertNotNull(pending);
            assertTrue(pending.containsKey("boss"), "扫岗后同步遇用户活跃时应保留延迟重试任务而非直接丢弃");
            assertTrue(scheduler.hasAnyDeferredSync(), "真实遇用户活跃延后重排后应标记 hasAnyDeferredSync=true");
            assertNotNull(scheduler.getDeferredHint(), "真实遇用户活跃延后后应暴露顺延轻提示");
        } finally {
            ReflectionTestUtils.invokeMethod(scheduler, "shutdown");
        }
    }

    @Test
    void deliveryUndoAllowsReTrackingWhileExplicitRemoveStillBlocksAutoResurrect(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(601L);
        job.setEncryptId("enc601");
        job.setEncryptUserId("usr601");
        job.setCompanyName("清河科技");
        job.setJobName("增长运营");
        h.registerPlatformJobs("boss", job);

        // 1. 首次标记已打招呼 -> 创建跟进
        assertNotNull(h.trackerService.ensureAppliedForBossJob(job, ApplicationTrackerService.RESUME_NOT_SENT));
        assertNotNull(h.trackerService.getTrackerByJobKey("boss", "enc601:usr601"));

        // 2. 撤销误标投递（deleteTrackerForDeliveryUndo）-> 物理清理，不留 removed_at 墓碑
        assertTrue(h.trackerService.deleteTrackerForDeliveryUndo("boss", 601L));
        assertNull(h.trackerService.getTrackerByJobKey("boss", "enc601:usr601"));

        // 3. 重新标记或后续真实投递 -> 正常恢复跟进记录
        var restored = h.trackerService.ensureAppliedForBossJob(job, ApplicationTrackerService.RESUME_UNCONFIRMED);
        assertNotNull(restored, "撤销误标投递后再次标记/真实投递必须能正常恢复跟进记录");
        assertEquals(ApplicationTrackerService.RESUME_UNCONFIRMED, restored.getResumeSentStatus());

        // 3b. P2-2：先沟通平台（Boss）已有图简待核对 / 含图简 / 已发简历状态 -> 撤销投递时必须保留跟进档案
        assertEquals(ApplicationTrackerService.UndoTrackerOutcome.PRESERVED_HAS_PROGRESS,
                h.trackerService.cleanupTrackerForDeliveryUndo("boss", 601L),
                "Boss 图简待核对（UNCONFIRMED）属于有效简历发送证据，撤销时应保留跟进记录");
        h.trackerService.ensureAppliedForBossJob(job, ApplicationTrackerService.RESUME_IMAGE_SENT);
        assertEquals(ApplicationTrackerService.UndoTrackerOutcome.PRESERVED_HAS_PROGRESS,
                h.trackerService.cleanupTrackerForDeliveryUndo("boss", 601L),
                "Boss 含图简（IMAGE_SENT）记录撤销时应保留跟进记录");
        assertNotNull(h.trackerService.getTrackerByJobKey("boss", "enc601:usr601"));

        // 3c. 对照：智联默认自带 RESUME_SENT，纯初始 APPLIED 无笔记时撤销仍应正常清理误触空记录
        BossJobDataEntity zlJob = new BossJobDataEntity();
        zlJob.setId(701L);
        zlJob.setEncryptId("zl701");
        zlJob.setCompanyName("云舟数科");
        zlJob.setJobName("产品专家");
        h.registerPlatformJobs("zhilian", zlJob);
        var zlTracked = h.trackerService.ensureAppliedForJob("zhilian", zlJob);
        assertEquals(ApplicationTrackerService.RESUME_SENT, zlTracked.getResumeSentStatus());
        assertEquals(ApplicationTrackerService.UndoTrackerOutcome.DELETED,
                h.trackerService.cleanupTrackerForDeliveryUndo("zhilian", 701L),
                "智联默认自带 RESUME_SENT，纯初始误触记录撤销时仍应正常清理");
        assertNull(h.trackerService.getTrackerByJobKey("zhilian", "zl701"));

        // 4. 已有面试进展与笔记的岗位撤销投递 -> 绝不删除投后记录，保留面试轮次和笔记
        h.trackerService.upsertJobTracker(
                "boss", 601L,
                ApplicationTrackerService.STAGE_INTERVIEWING,
                "二面", null, null, "面试官重点追问了分布式事务与稳定性", true);
        var guardOutcome = h.trackerService.cleanupTrackerForDeliveryUndo("boss", 601L);
        assertEquals(ApplicationTrackerService.UndoTrackerOutcome.PRESERVED_HAS_PROGRESS, guardOutcome,
                "已有面试阶段/笔记的岗位撤销投递时必须保留投后记录，严禁物理删除");
        var keptAfterUndo = h.trackerService.getTrackerByJobKey("boss", "enc601:usr601");
        assertNotNull(keptAfterUndo);
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEWING, keptAfterUndo.getStage());
        assertEquals("二面", keptAfterUndo.getInterviewRound());
        assertEquals("面试官重点追问了分布式事务与稳定性", keptAfterUndo.getUserNotes());

        // 5. 对比：用户主动点击「移出跟进（removeJobTracker）」仍保留防自动拉回保护
        assertTrue(h.trackerService.removeJobTracker("boss", 601L));
        assertNull(h.trackerService.ensureAppliedForBossJob(job, ApplicationTrackerService.RESUME_NOT_SENT),
                "用户主动移出跟进后仍应保持防自动拉回保护");
    }

    @Test
    void pageOpenSyncQueuesDeferredRetryWhenUserIsActive(@TempDir Path tempDir) throws Exception {
        TestHarness h = createHarness(tempDir);
        PlatformCommFetcher hotFetcher = mock(PlatformCommFetcher.class);
        when(hotFetcher.isPlatformHot("boss")).thenReturn(true);
        when(hotFetcher.fetchPlatformCommHot("boss")).thenReturn(
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of()));
        h.syncService.setCommFetcher(hotFetcher);
        PlaywrightManager pm = mock(PlaywrightManager.class);
        when(pm.isAnyPlatformLoggingIn()).thenReturn(false);
        when(pm.isUserActiveInControlledBrowser()).thenReturn(true);

        var scheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(h.syncService);
        ReflectionTestUtils.setField(scheduler, "playwrightManager", pm);
        try {
            boolean immediate = scheduler.triggerOnPageOpenAsync();
            assertFalse(immediate, "用户活跃时不应立即抢占执行");
            assertTrue(scheduler.hasDeferredPageOpenSync(), "用户活跃时应标记存在顺延排队中的进页补拉");
            @SuppressWarnings("unchecked")
            Map<String, ?> pending = (Map<String, ?>) ReflectionTestUtils.getField(scheduler, "pendingAfterScan");
            assertNotNull(pending);
            assertTrue(pending.containsKey("__PAGE_OPEN__"), "进页自动补拉遇用户活跃时应排队顺延而非直接丢弃");

            // 验证控制器正确向前端暴露 deferred=true 与 deferredPageOpen=true，确保页面等待顺延同步完成后自动刷新
            var controller = new OfferIntelController(null, null, null, null, h.syncService);
            ReflectionTestUtils.setField(controller, "commAutoSyncScheduler", scheduler);
            var triggerResp = controller.triggerCommAutoSyncOnPageOpen();
            assertEquals(true, triggerResp.getBody().get("deferred"));
            assertEquals(false, triggerResp.getBody().get("triggered"));
            assertEquals(true, triggerResp.getBody().get("hasDeferredSync"));
            assertTrue(String.valueOf(triggerResp.getBody().get("deferredHint")).contains("已顺延"),
                    "顺延排队时应返回清晰可读的避让顺延轻提示");
            var statusResp = controller.getCommSyncStatus(true);
            assertEquals(true, statusResp.getBody().get("deferredPageOpen"));
            assertEquals(true, statusResp.getBody().get("hasDeferredSync"));
            assertTrue(String.valueOf(statusResp.getBody().get("deferredHint")).contains("已顺延"));

            // P2-1 回归：入队检查时用户非活跃，但异步执行期用户开始操作 -> 执行期触发避让后必须自动重排重试队列，不能丢任务
            PlaywrightManager racePm = mock(PlaywrightManager.class);
            when(racePm.isAnyPlatformLoggingIn()).thenReturn(false);
            when(racePm.isUserActiveInControlledBrowser()).thenReturn(false, true);
            var raceScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(h.syncService);
            ReflectionTestUtils.setField(raceScheduler, "playwrightManager", racePm);
            try {
                boolean submitted = raceScheduler.triggerOnPageOpenAsync();
                assertTrue(submitted, "入队瞬间用户非活跃时应正常提交异步任务");
                long deadline = System.currentTimeMillis() + 3_000L;
                while (System.currentTimeMillis() < deadline && !raceScheduler.hasDeferredPageOpenSync()) {
                    Thread.sleep(25L);
                }
                assertTrue(raceScheduler.hasDeferredPageOpenSync(),
                        "执行期才检测到用户活跃时，必须重新排入顺延重试队列，不能空留顺延提示却丢弃同步任务");
                assertTrue(raceScheduler.hasAnyDeferredSync());
                assertNotNull(raceScheduler.getDeferredHint());
            } finally {
                ReflectionTestUtils.invokeMethod(raceScheduler, "shutdown");
            }
        } finally {
            ReflectionTestUtils.invokeMethod(scheduler, "shutdown");
        }
    }

    @Test
    void autoFetchLocalJobJdEnforcesRiskCooldownOnlineBusyAndQuotaGuards(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("comm-sync-test.db").toAbsolutePath().toString().replace('\\', '/'));
        BossJobDataEntity job = sampleJob(801L, "boss", "fav_auto_1", "风控测试公司", "运维工程师", "15-20K");
        job.setEncryptUserId("hr_1");
        job.setJobUrl("https://www.zhipin.com/job_detail/fav_auto_1.html");
        h.registerPlatformJobs("boss", job);

        PlatformCommFetcher mockFetcher = mock(PlatformCommFetcher.class);
        when(mockFetcher.isPlatformHot("boss")).thenReturn(true);
        when(mockFetcher.fetchSingleJobDetailHot(anyString(), any(), any(), any())).thenCallRealMethod();
        h.syncService.setCommFetcher(mockFetcher);

        var stableProps = new java.util.Properties();
        stableProps.setProperty("version", "1.2.4");
        var basicDiag = new com.zeqi.application.diagnostics.BrowserDiagnosticsService(
                new com.zeqi.application.diagnostics.DiagnosticLogSanitizer(),
                Optional.of(new org.springframework.boot.info.BuildProperties(stableProps)));
        ReflectionTestUtils.setField(h.syncService, "diagnosticsService", basicDiag);

        PlatformRiskCooldown cooldown = new PlatformRiskCooldown(ds);
        ReflectionTestUtils.setField(h.syncService, "platformRiskCooldown", cooldown);
        PlatformExpectationService expSvc = mock(PlatformExpectationService.class);
        when(expSvc.reserveDetailAttemptForAutoFavoriteJd("boss")).thenReturn(true);
        ReflectionTestUtils.setField(h.syncService, "platformExpectationService", expSvc);
        com.zeqi.worker.scheduler.PlatformMonitorCoordinator coord = new com.zeqi.worker.scheduler.PlatformMonitorCoordinator();
        ReflectionTestUtils.setField(h.syncService, "monitorCoordinator", coord);

        // 1. 平台处于风控冷却期 -> autoTriggered=true 必须直接静默跳过，绝不调用 commFetcher，且基础诊断留痕
        cooldown.recordPause("boss", java.time.Instant.now());
        var riskSkipped = h.syncService.fetchLocalJobOriginalJd("boss", job.getId(), null, true);
        assertTrue(riskSkipped.autoSkipped());
        assertEquals("RISK_COOLDOWN", riskSkipped.skipReason());
        verifyNoInteractions(mockFetcher);
        assertTrue(basicDiag.getRecentEvents(10).stream().anyMatch(ev -> "FAVORITE_JD_AUTO_SKIP".equals(ev.code())
                && Long.valueOf(1L).equals(ev.meta().get("reasonCode"))),
                "基础诊断模式下应记录 FAVORITE_JD_AUTO_SKIP 数值计数");

        // 2. 解除冷却后，若浏览器抓取槽位或浏览器维护锁被占用 -> 原子获取槽位失败跳过，且不扣配额
        cooldown.clear("boss");
        assertTrue(coord.tryAcquireBrowserSlot("zhilian"));
        var busySkipped = h.syncService.fetchLocalJobOriginalJd("boss", job.getId(), null, true);
        assertTrue(busySkipped.autoSkipped());
        assertEquals("BROWSER_BUSY", busySkipped.skipReason());
        coord.releaseBrowserSlot("zhilian");

        assertTrue(coord.tryAcquireBrowserMaintenanceLock());
        var maintSkipped = h.syncService.fetchLocalJobOriginalJd("boss", job.getId(), null, true);
        assertTrue(maintSkipped.autoSkipped());
        assertEquals("BROWSER_BUSY", maintSkipped.skipReason());
        coord.releaseBrowserMaintenanceLock();
        verify(mockFetcher, never()).fetchSingleJobDetail(anyString(), any(), any());
        verify(expSvc, never()).reserveDetailAttemptForAutoFavoriteJd(anyString());

        // 3. 浏览器空闲但平台未在线 -> 跳过
        when(mockFetcher.isPlatformHot("boss")).thenReturn(false);
        var offlineSkipped = h.syncService.fetchLocalJobOriginalJd("boss", job.getId(), null, true);
        assertTrue(offlineSkipped.autoSkipped());
        assertEquals("NOT_ONLINE", offlineSkipped.skipReason());
        verify(mockFetcher, never()).fetchSingleJobDetail(anyString(), any(), any());

        // 4. 在线但配额已耗尽 -> 跳过，且释放已占浏览器槽位
        when(mockFetcher.isPlatformHot("boss")).thenReturn(true);
        when(expSvc.reserveDetailAttemptForAutoFavoriteJd("boss")).thenReturn(false);
        var quotaSkipped = h.syncService.fetchLocalJobOriginalJd("boss", job.getId(), null, true);
        assertTrue(quotaSkipped.autoSkipped());
        assertEquals("QUOTA_EXHAUSTED", quotaSkipped.skipReason());
        assertNull(coord.getActiveBrowserPlatform(), "配额不足跳过后必须释放浏览器槽位");
        verify(mockFetcher, never()).fetchSingleJobDetail(anyString(), any(), any());

        // 5. 自动补拉执行期间必须持有浏览器槽位，命中安全验证时落盘冷却并在 finally 释放槽位
        when(expSvc.reserveDetailAttemptForAutoFavoriteJd("boss")).thenReturn(true);
        AtomicReference<String> slotDuringFetch = new AtomicReference<>();
        when(mockFetcher.fetchSingleJobDetail(eq("boss"), any(), any())).thenAnswer(inv -> {
            slotDuringFetch.set(coord.getActiveBrowserPlatform());
            return FetchedJobDetail.riskPaused("命中滑块安全验证");
        });
        assertThrows(PlatformCommSyncService.PlatformAccessBlockedException.class,
                () -> h.syncService.fetchLocalJobOriginalJd("boss", job.getId(), null, true));
        assertEquals("boss", slotDuringFetch.get(), "自动补拉访问浏览器期间必须持有浏览器互斥槽位");
        assertNull(coord.getActiveBrowserPlatform(), "自动补拉异常退出后也必须释放浏览器互斥槽位");
        assertTrue(cooldown.isActive("boss", java.time.Instant.now()), "命中风控暂停后必须落盘平台冷却期");
        var afterRiskSkipped = h.syncService.fetchLocalJobOriginalJd("boss", job.getId(), null, true);
        assertTrue(afterRiskSkipped.autoSkipped());
        assertEquals("RISK_COOLDOWN", afterRiskSkipped.skipReason());
        verify(mockFetcher, times(1)).fetchSingleJobDetail(eq("boss"), any(), any());

        // 6. 对照：手动点击（autoTriggered=false）仍允许用户按需拉取，且绝不自动解除风控冷却
        when(mockFetcher.fetchSingleJobDetail(eq("boss"), any(), any()))
                .thenReturn(detail("fav_auto_1", "hr_1", "https://www.zhipin.com/job_detail/fav_auto_1.html"));
        var manualRes = h.syncService.fetchLocalJobOriginalJd("boss", job.getId(), null, false);
        assertFalse(manualRes.autoSkipped());
        assertTrue(manualRes.fetched());
        assertTrue(cooldown.isActive("boss", java.time.Instant.now()), "手动点击补拉绝不能私自解除真实风控冷却期");
        verify(mockFetcher, times(2)).fetchSingleJobDetail(eq("boss"), any(), any());

        // 7. 严格后台入口（PlaywrightPlatformCommFetcher.fetchSingleJobDetailHot）：后台页创建失败时不抢焦点、不空扣配额
        PlaywrightManager pm = mock(PlaywrightManager.class);
        when(pm.callWithHotReadOnlyTab(eq("boss"), any())).thenReturn(Optional.empty());
        PlaywrightPlatformCommFetcher realFetcher = new PlaywrightPlatformCommFetcher(pm);
        AtomicInteger budgetChecks = new AtomicInteger(0);
        FetchedJobDetail hotBusy = realFetcher.fetchSingleJobDetailHot(
                "boss", "https://www.zhipin.com/job_detail/fav_auto_1.html", "fav_auto_1",
                () -> {
                    budgetChecks.incrementAndGet();
                    return true;
                });
        assertEquals(PlatformCommFetcher.STATUS_BROWSER_BUSY, hotBusy.status(),
                "后台页无法创建时应返回 BROWSER_BUSY 而非回退前台页");
        assertEquals(0, budgetChecks.get(), "后台页未创建成功时绝不能空扣详情配额");
        verify(pm, never()).callWithReadOnlyTab(anyString(), any());
    }

    private static Response response(String url, String body) {
        Response response = mock(Response.class);
        when(response.status()).thenReturn(200);
        when(response.url()).thenReturn(url);
        when(response.text()).thenReturn(body);
        return response;
    }

    private static PlaywrightPlatformCommFetcher fetcherOnPage(String managerPlatform, Page page) {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        when(manager.isLoggedIn(managerPlatform)).thenReturn(true);
        when(manager.<FetchedCommBatch>callWithReadOnlyTab(eq(managerPlatform), any()))
                .thenAnswer(inv -> inv.<Function<Page, FetchedCommBatch>>getArgument(1).apply(page));
        return new PlaywrightPlatformCommFetcher(manager);
    }

    private static FetchedJobDetail detail(String jobKey, String recruiter, String url) {
        return new FetchedJobDetail(PlatformCommFetcher.STATUS_SUCCESS, "已拉取", jobKey, recruiter, "产品经理", "同名科技",
                "15-20K", "南宁", null, null, null, null, null, null, null, null, null,
                "负责调研与产品迭代，推进需求落地", null, url);
    }

    private static FetchedCommItem comm(String platform, String threadKey, String jobKey, String status, LocalDateTime time, String text) {
        return new FetchedCommItem(platform, threadKey, jobKey, "同名科技", "产品经理", "15-20K", null, null,
                status, PlatformCommSyncService.commStatusLabel(status), 0, text,
                PlatformCommSyncService.isStrongProgress(status), time, time.toString(), null,
                "zhilian".equals(platform) ? "ZHILIAN_FEEDBACK" : "FIXTURE");
    }

    private static void ingest(TestHarness h, FetchedCommItem item, LocalDateTime now) {
        h.syncService.ingestPlatformBatch(item.platform(),
                new FetchedCommBatch(item.platform(), PlatformCommFetcher.STATUS_SUCCESS, "成功", 0, List.of(item)), now);
    }

    // ==================== 测试夹具 ====================

    private static final class TestHarness {
        final PlatformCommSyncService syncService;
        final ApplicationTrackerService trackerService;
        final OfferDecisionService offerDecisionService;
        final BossService bossService;
        final Map<String, PlatformJobAdapter> adapters = new LinkedHashMap<>();
        final Map<String, FetchedCommBatch> stubBatches;
        final AtomicInteger fetchCalls;
        Supplier<FetchedJobDetail> detailFetcher = () -> FetchedJobDetail.error("未提供测试详情");

        TestHarness(
                PlatformCommSyncService syncService,
                ApplicationTrackerService trackerService,
                OfferDecisionService offerDecisionService,
                BossService bossService,
                Map<String, FetchedCommBatch> stubBatches,
                AtomicInteger fetchCalls
        ) {
            this.syncService = syncService;
            this.trackerService = trackerService;
            this.offerDecisionService = offerDecisionService;
            this.bossService = bossService;
            this.stubBatches = stubBatches;
            this.fetchCalls = fetchCalls;
        }

        void registerPlatformJobs(String platform, BossJobDataEntity... jobs) {
            String p = ScoringModels.normalizePlatform(platform);
            PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
            when(adapter.platform()).thenReturn(p);
            List<BossJobDataEntity> list = Arrays.asList(jobs);
            when(adapter.listAllJobs()).thenReturn(list.stream()
                    .map(j -> {
                        CanonicalJob cj = CanonicalJob.fromBossEntity(j);
                        cj.setPlatform(p);
                        return cj;
                    })
                    .toList());
            for (BossJobDataEntity j : list) {
                CanonicalJob cj = CanonicalJob.fromBossEntity(j);
                cj.setPlatform(p);
                when(adapter.getJobById(j.getId())).thenReturn(cj);
            }
            adapters.put(p, adapter);
            PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(new ArrayList<>(adapters.values()));
            trackerService.setAdapterRegistry(registry);
            syncService.setAdapterRegistry(registry);
            offerDecisionService.setAdapterRegistry(registry);
        }

        void setBatch(String platform, FetchedCommBatch batch) {
            stubBatches.put(ScoringModels.normalizePlatform(platform), batch);
        }
    }

    private static TestHarness createHarness(Path tempDir) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("comm-sync-test.db").toAbsolutePath().toString().replace('\\', '/'));
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setEnvironment(new Environment("comm-test", new SpringManagedTransactionFactory(), ds));
        config.addMapper(JobApplicationTrackerMapper.class);
        config.addMapper(JobIntelLogMapper.class);
        config.addMapper(JobEvaluationMapper.class);
        config.addMapper(JobEvaluationHistoryMapper.class);
        config.addMapper(PlatformCommSnapshotMapper.class);
        config.addMapper(PlatformCommSyncStateMapper.class);
        SqlSessionTemplate sql = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));

        JobApplicationTrackerMapper trackerMapper = sql.getMapper(JobApplicationTrackerMapper.class);
        JobIntelLogMapper intelMapper = sql.getMapper(JobIntelLogMapper.class);
        JobEvaluationHistoryMapper historyMapper = sql.getMapper(JobEvaluationHistoryMapper.class);
        JobEvaluationMapper evalMapper = sql.getMapper(JobEvaluationMapper.class);
        PlatformCommSnapshotMapper snapMapper = sql.getMapper(PlatformCommSnapshotMapper.class);
        PlatformCommSyncStateMapper stateMapper = sql.getMapper(PlatformCommSyncStateMapper.class);

        ApplicationTrackerService trackerService = new ApplicationTrackerService(trackerMapper, null, evalMapper);
        JobIntelService intelService = new JobIntelService(intelMapper, historyMapper, evalMapper, null);

        Map<String, FetchedCommBatch> batches = new HashMap<>();
        AtomicInteger calls = new AtomicInteger(0);
        BossService bossService = mock(BossService.class);
        PlatformCommSyncService syncService = new PlatformCommSyncService(
                snapMapper, stateMapper, trackerService, bossService);
        syncService.setCooldownSecondsForTest(0);
        var tx = new DataSourceTransactionManager(ds);
        ReflectionTestUtils.setField(trackerService, "transactionManager", tx);
        ReflectionTestUtils.setField(syncService, "transactionManager", tx);
        OfferDecisionService offerDecisionService = new OfferDecisionService(
                intelService, trackerMapper, evalMapper, null);
        offerDecisionService.setPlatformCommSyncService(syncService);
        TestHarness h = new TestHarness(syncService, trackerService, offerDecisionService, bossService, batches, calls);
        PlatformCommFetcher stubFetcher = new PlatformCommFetcher() {
            @Override
            public boolean isPlatformLoggedIn(String platform) {
                return batches.containsKey(ScoringModels.normalizePlatform(platform));
            }

            @Override
            public boolean hasPlatformSavedSession(String platform) {
                return isPlatformLoggedIn(platform);
            }

            @Override
            public FetchedCommBatch fetchPlatformComm(String platform) {
                calls.incrementAndGet();
                String p = ScoringModels.normalizePlatform(platform);
                return batches.getOrDefault(p, FetchedCommBatch.skippedNotLoggedIn(p, "未登录"));
            }

            @Override
            public FetchedJobDetail fetchSingleJobDetail(String platform, String jobUrl, String externalJobKey) {
                return h.detailFetcher.get();
            }
        };
        syncService.setCommFetcher(stubFetcher);
        return h;
    }

    @Test
    void zhilianNumericJobIdGovernanceDomReconcileAndDuplicateMerge(@TempDir Path tempDir) {
        // 1. 纯 11 位数字 jobId 绝不拼接为必 404 的 /jobdetail/{digits}.htm，且已有完整链接绝不被数字 jobId 覆盖
        String numericFeedback = """
                {"code":200,"data":{"list":[
                  {"jobId":90000000001,"jobName":"测试运维岗A","salary60":"10-15K","feedbackStatusName":"投递成功"}
                ]}}
                """;
        var parsed = PlaywrightPlatformCommFetcher.parseZhilianFeedbackJson(numericFeedback);
        assertEquals(1, parsed.size());
        assertEquals("90000000001", parsed.get(0).externalJobKey());
        assertEquals("https://i.zhaopin.com/schedule", parsed.get(0).externalUrl(),
                "纯数字 jobId 绝不可拼成必 404 的 /jobdetail/90000000001.htm");

        assertEquals(
                "https://www.zhaopin.com/jobdetail/CCL1234567890J90000000001.htm",
                PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl(
                        "zhilian",
                        "https://www.zhaopin.com/jobdetail/CCL1234567890J90000000001.htm",
                        "90000000001"),
                "已有合法完整官网链接时绝不可被纯数字 jobId 替换成错误数字链接");
        assertNull(
                PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl(
                        "zhilian",
                        "https://www.zhaopin.com/jobdetail/90000000001.htm",
                        "90000000001"),
                "纯数字错误链接不可当成合法详情页链接使用");

        // 2. 官网反馈页 DOM 卡片提取的完整编号与公司名可直接原地升级纯数字反馈
        Map<String, FetchedCommItem> domMerged = new LinkedHashMap<>();
        domMerged.put(parsed.get(0).externalThreadKey(), parsed.get(0));
        PlaywrightPlatformCommFetcher.reconcileZhilianFeedbackWithDomHints(
                domMerged,
                List.of(new PlaywrightPlatformCommFetcher.ZhilianFeedbackDomHint(
                        "CCL1234567890J90000000001",
                        "测试运维岗A",
                        "示例运维科技",
                        "https://www.zhaopin.com/jobdetail/CCL1234567890J90000000001.htm")));
        assertEquals(1, domMerged.size());
        FetchedCommItem upgraded = domMerged.get("CCL1234567890J90000000001");
        assertNotNull(upgraded);
        assertEquals("示例运维科技", upgraded.companyName());
        assertEquals("https://www.zhaopin.com/jobdetail/CCL1234567890J90000000001.htm", upgraded.externalUrl());

        // 3. 同一岗位先后收到纯数字编号与完整 CC/CCL…J… 编号时必须原子去重合并，绝不生成两条平台动态
        TestHarness h = createHarness(tempDir);
        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 10, 0);
        // 第一次：先收到纯数字反馈（尚未采入本地库）
        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0,
                List.of(new FetchedCommItem(
                        "zhilian", "90000000001", "90000000001", null, "测试运维岗A", "10-15K",
                        null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                        "投递成功", false, now.minusHours(2), "2小时前",
                        "https://www.zhaopin.com/jobdetail/90000000001.htm", "ZHILIAN_FEEDBACK"))
        ), now.minusHours(1));
        var afterFirst = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
        assertEquals(1, afterFirst.size());
        assertEquals("https://i.zhaopin.com/schedule", afterFirst.get(0).getExternalUrl(),
                "错误纯数字链接入库与返回时必须自动清洗为求职进展列表页");
        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, afterFirst.get(0).getJobAvailabilityStatus());
        assertFalse(afterFirst.get(0).isHasDirectDetailUrl());

        // 随后本地采到完整编号岗位，第二次同步收到完整编号 -> 原地升级合并为 1 条，绝不产生重复动态
        BossJobDataEntity localFull = sampleJob(701L, "zhilian", "CCL1234567890J90000000001",
                "示例运维科技", "测试运维岗A", "10-15K");
        localFull.setJobUrl("https://www.zhaopin.com/jobdetail/CCL1234567890J90000000001.htm");
        localFull.setJobDescription("负责虚构服务器集群维护与自动化脚本开发。");
        h.registerPlatformJobs("zhilian", localFull);

        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 1,
                List.of(new FetchedCommItem(
                        "zhilian", "CCL1234567890J90000000001", "CCL1234567890J90000000001",
                        "示例运维科技", "测试运维岗A", "10-15K",
                        "王经理", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复", 1,
                        "您好，方便约个面试吗", true, now, "刚刚",
                        "https://www.zhaopin.com/jobdetail/CCL1234567890J90000000001.htm", "ZHILIAN_IM"))
        ), now);

        var afterSecond = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
        assertEquals(1, afterSecond.size(), "同一智联岗位绝不允许出现纯数字与完整编号两条重复动态");
        var mergedDto = afterSecond.get(0);
        assertEquals("CCL1234567890J90000000001", mergedDto.getExternalThreadKey());
        assertEquals("示例运维科技", mergedDto.getCompanyName());
        assertEquals("https://www.zhaopin.com/jobdetail/CCL1234567890J90000000001.htm", mergedDto.getExternalUrl());
        assertTrue(mergedDto.isMatchedLocalJob());
        assertTrue(mergedDto.isHasLocalJd());
        assertTrue(mergedDto.isHasDirectDetailUrl());
        assertEquals("ZHILIAN_FEEDBACK", mergedDto.getRawSource(), "归并后必须保留原反馈投递来源凭证");
    }

    @Test
    void snapshotAvailabilityDistinguishesEmptyJdStaleFoldedClosedAndLinkInvalid(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 11, 0);

        // 1. 本地岗位匹配但 JD 正文为空，且 user_archived=2（近期未见本地暂收起）：绝不能标为「含本地 JD」或「原岗已停招」
        BossJobDataEntity emptyJdFolded = sampleJob(801L, "zhilian", "CC111111111J90000000021",
                "空正文公司", "测试运维岗1", "8-10K");
        emptyJdFolded.setJobDescription("   ");
        emptyJdFolded.setUserArchived(BossService.ARCHIVE_STALE_FOLDED);
        emptyJdFolded.setObservationStatus(BossService.OBS_ACTIVE);

        // 2. 用户手动标停招（user_archived=1）：单独展示 MANUAL_CLOSED，不与官网客观停招混淆
        BossJobDataEntity manualClosed = sampleJob(802L, "zhilian", "CC111111111J90000000022",
                "手标停招公司", "测试运维岗2", "9-12K");
        manualClosed.setJobDescription("已有正文");
        manualClosed.setUserArchived(BossService.ARCHIVE_MANUAL_CLOSED);
        manualClosed.setObservationStatus(BossService.OBS_ACTIVE);

        h.registerPlatformJobs("zhilian", emptyJdFolded, manualClosed);

        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0,
                List.of(
                        new FetchedCommItem(
                                "zhilian", "CC111111111J90000000021", "CC111111111J90000000021",
                                "空正文公司", "测试运维岗1", "8-10K", null, null,
                                PlatformCommSyncService.COMM_APPLIED, "已投递", 0, "已投递", false,
                                now, "刚刚", "https://www.zhaopin.com/jobdetail/CC111111111J90000000021.htm", "ZHILIAN_FEEDBACK"),
                        new FetchedCommItem(
                                "zhilian", "CC111111111J90000000022", "CC111111111J90000000022",
                                "手标停招公司", "测试运维岗2", "9-12K", null, null,
                                PlatformCommSyncService.COMM_APPLIED, "已投递", 0, "已投递", false,
                                now, "刚刚", "https://www.zhaopin.com/jobdetail/CC111111111J90000000022.htm", "ZHILIAN_FEEDBACK"),
                        new FetchedCommItem(
                                "zhilian", "CC111111111J90000000023", "CC111111111J90000000023",
                                "库外停招公司", "测试停招岗", "10-12K", null, null,
                                PlatformCommSyncService.COMM_APPLIED, "已投递", 0, "已投递", false,
                                now, "刚刚", "https://www.zhaopin.com/jobdetail/CC111111111J90000000023.htm", "ZHILIAN_FEEDBACK"),
                        new FetchedCommItem(
                                "zhilian", "CC111111111J90000000024", "CC111111111J90000000024",
                                "库外404公司", "测试404岗", "10-12K", null, null,
                                PlatformCommSyncService.COMM_APPLIED, "已投递", 0, "已投递", false,
                                now, "刚刚", "https://www.zhaopin.com/jobdetail/CC111111111J90000000024.htm", "ZHILIAN_FEEDBACK")
                )), now);

        var feed = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
        var dtoFolded = feed.stream().filter(d -> "CC111111111J90000000021".equals(d.getExternalThreadKey())).findFirst().orElseThrow();
        assertTrue(dtoFolded.isMatchedLocalJob());
        assertFalse(dtoFolded.isHasLocalJd(), "本地岗位 JD 正文为空时绝不可标记 hasLocalJd=true");
        assertEquals(PlatformCommSyncService.AVAIL_UNKNOWN, dtoFolded.getJobAvailabilityStatus(),
                "user_archived=2（久未见暂收起）绝不可被当成官网停招或手动标停招");

        var dtoManual = feed.stream().filter(d -> "CC111111111J90000000022".equals(d.getExternalThreadKey())).findFirst().orElseThrow();
        assertTrue(dtoManual.isHasLocalJd());
        assertEquals(PlatformCommSyncService.AVAIL_MANUAL_CLOSED, dtoManual.getJobAvailabilityStatus());

        // 3. 库外岗拉取原岗 JD 实测停招 -> 持久化 CLOSED_CONFIRMED，再次非强制拉取直接短路 0 次请求浏览器
        var dtoClosed = feed.stream().filter(d -> "CC111111111J90000000023".equals(d.getExternalThreadKey())).findFirst().orElseThrow();
        AtomicInteger detailCalls = new AtomicInteger();
        h.detailFetcher = () -> {
            detailCalls.incrementAndGet();
            return PlatformCommFetcher.FetchedJobDetail.closed(
                    "原平台显示该职位已失效", "CC111111111J90000000023",
                    "https://www.zhaopin.com/jobdetail/CC111111111J90000000023.htm");
        };
        var firstClosedRes = h.syncService.enrichSnapshotJobDetail(dtoClosed.getId());
        assertTrue(firstClosedRes.jobClosed());
        assertEquals(1, detailCalls.get());
        assertEquals(PlatformCommSyncService.AVAIL_CLOSED_CONFIRMED, firstClosedRes.snapshot().getJobAvailabilityStatus());

        var secondClosedRes = h.syncService.enrichSnapshotJobDetail(dtoClosed.getId());
        assertTrue(secondClosedRes.jobClosed());
        assertFalse(secondClosedRes.fetchedFromPlatform(), "已确认停招的快照再次非强制拉取不得重复打开浏览器请求");
        assertEquals(1, detailCalls.get());

        // 4. 库外岗拉取原岗 JD 返回 404 (STATUS_LINK_INVALID) -> 持久化 LINK_INVALID，绝不误标停招
        var dto404 = feed.stream().filter(d -> "CC111111111J90000000024".equals(d.getExternalThreadKey())).findFirst().orElseThrow();
        h.detailFetcher = () -> PlatformCommFetcher.FetchedJobDetail.linkInvalid("原平台链接返回 404");
        var res404 = h.syncService.enrichSnapshotJobDetail(dto404.getId());
        assertFalse(res404.jobClosed());
        assertTrue(res404.linkInvalid());
        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, res404.snapshot().getJobAvailabilityStatus());
    }

    @Test
    void zhilianFeedbackWithoutJobIdNeverBackfillsDeliveryStatus(@TempDir Path tempDir) {
        // 独立验收反例 #2：反馈无岗位 ID，仅公司和职位名与一条本地记录相同 -> 仅展示候选，已投回写必须为 0 次
        TestHarness h = createHarness(tempDir);
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", zhilianSvc);

        BossJobDataEntity local = sampleJob(901L, "zhilian", "CC900000001J90000000031",
                "虚构甲科技", "测试系统岗", "12-16K");
        local.setDeliveryStatus("未投递");
        h.registerPlatformJobs("zhilian", local);

        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 12, 0);
        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0,
                List.of(new FetchedCommItem(
                        "zhilian", "fb-no-id-31", null, "虚构甲科技", "测试系统岗", "12-16K",
                        null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                        "投递成功", false, now, "刚刚",
                        "https://i.zhaopin.com/schedule", "ZHILIAN_FEEDBACK"))
        ), now);

        verify(zhilianSvc, never()).syncAlreadyDeliveredById(anyLong());
        var feed = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
        assertEquals(1, feed.size());
        assertEquals("fb-no-id-31", feed.get(0).getExternalThreadKey(),
                "缺少原始岗位 ID 时绝不可用本地推断编号覆盖外部线程键");
        assertNull(feed.get(0).getExternalJobKey(),
                "缺少原始岗位 ID 时绝不可将本地岗位编号当作外部岗位凭证回填");
    }

    @Test
    void zhilianAmbiguousNumericSuffixNeverMergesOrBackfillsInEitherOrder(@TempDir Path tempDir) {
        // 独立验收反例 #3：数字反馈后出现同后缀、同名同公司的两个完整会话（均无投递凭证）-> 保持待确认，交换顺序仍 0 次已投回写
        for (boolean reverseOrder : new boolean[]{false, true}) {
            Path subDir = tempDir.resolve(reverseOrder ? "order-ba" : "order-ab");
            assertTrue(subDir.toFile().mkdirs());
            TestHarness h = createHarness(subDir);
            ZhilianService zhilianSvc = mock(ZhilianService.class);
            ReflectionTestUtils.setField(h.syncService, "zhilianService", zhilianSvc);

            BossJobDataEntity jobA = sampleJob(911L, "zhilian", "CCL9000000001J90000000041",
                    "虚构双岗科技", "测试平台岗", "14-18K");
            jobA.setDeliveryStatus("未投递");
            BossJobDataEntity jobB = sampleJob(912L, "zhilian", "CC900000002J90000000041",
                    "虚构双岗科技", "测试平台岗", "14-18K");
            jobB.setDeliveryStatus("未投递");
            h.registerPlatformJobs("zhilian", jobA, jobB);

            LocalDateTime now = LocalDateTime.of(2026, 12, 20, 12, 30);
            // 先同步历史数字反馈（携带投递凭证）
            h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                    "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0,
                    List.of(new FetchedCommItem(
                            "zhilian", "90000000041", "90000000041", "虚构双岗科技", "测试平台岗", "14-18K",
                            null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                            "投递成功", false, now.minusHours(1), "1小时前",
                            "https://i.zhaopin.com/schedule", "ZHILIAN_FEEDBACK"))
            ), now.minusMinutes(30));

            // 再同步两个共享同一数字后缀、均无投递凭证的完整 IM 会话
            FetchedCommItem imA = new FetchedCommItem(
                    "zhilian", "CCL9000000001J90000000041", "CCL9000000001J90000000041",
                    "虚构双岗科技", "测试平台岗", "14-18K", "张经理", "HR",
                    PlatformCommSyncService.COMM_REPLIED, "HR已回复", 1,
                    "你好，了解一下", true, now, "刚刚",
                    "https://www.zhaopin.com/jobdetail/CCL9000000001J90000000041.htm", "ZHILIAN_IM");
            FetchedCommItem imB = new FetchedCommItem(
                    "zhilian", "CC900000002J90000000041", "CC900000002J90000000041",
                    "虚构双岗科技", "测试平台岗", "14-18K", "李经理", "HR",
                    PlatformCommSyncService.COMM_REPLIED, "HR已回复", 1,
                    "您好，沟通一下", true, now, "刚刚",
                    "https://www.zhaopin.com/jobdetail/CC900000002J90000000041.htm", "ZHILIAN_IM");

            List<FetchedCommItem> secondBatch = reverseOrder ? List.of(imB, imA) : List.of(imA, imB);
            h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                    "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 2, secondBatch
            ), now);

            verify(zhilianSvc, never()).syncAlreadyDeliveredById(anyLong());
            var feed = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
            assertEquals(3, feed.size(), "数字后缀存在多候选冲突时不得误合并旧数字反馈 (reverseOrder=" + reverseOrder + ")");
            assertTrue(feed.stream().anyMatch(d -> "90000000041".equals(d.getExternalThreadKey())));
            assertTrue(feed.stream().filter(d -> "CCL9000000001J90000000041".equals(d.getExternalThreadKey()))
                    .allMatch(d -> "ZHILIAN_IM".equals(d.getRawSource())));
            assertTrue(feed.stream().filter(d -> "CC900000002J90000000041".equals(d.getExternalThreadKey()))
                    .allMatch(d -> "ZHILIAN_IM".equals(d.getRawSource())));
        }
    }

    @Test
    void zhilianLinkInvalidPreservedOnSameUrlResyncAndClearedWhenUrlChanges(@TempDir Path tempDir) {
        // 独立验收反例 #4：完整链接返回 404 后原样再同步一次必须保留 LINK_INVALID，仅在链接实际更换时才重置
        TestHarness h = createHarness(tempDir);
        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 13, 0);
        String originalUrl = "https://www.zhaopin.com/jobdetail/CC900000003J90000000051.htm";
        FetchedCommItem originalItem = new FetchedCommItem(
                "zhilian", "CC900000003J90000000051", "CC900000003J90000000051",
                "虚构失链科技", "测试失链岗", "11-14K", null, null,
                PlatformCommSyncService.COMM_APPLIED, "已投递", 0, "已投递", false,
                now, "刚刚", originalUrl, "ZHILIAN_FEEDBACK");
        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(originalItem)), now);

        Long snapshotId = h.syncService.loadSnapshotFeed("zhilian", "ALL").items().get(0).getId();
        h.detailFetcher = () -> PlatformCommFetcher.FetchedJobDetail.linkInvalid("原平台链接返回 404");
        var res404 = h.syncService.enrichSnapshotJobDetail(snapshotId);
        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, res404.snapshot().getJobAvailabilityStatus());

        // 原样再次同步同一完整链接 -> LINK_INVALID 绝不可退回 UNKNOWN
        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(originalItem)), now.plusMinutes(10));
        var afterSameUrlSync = h.syncService.loadSnapshotFeed("zhilian", "ALL").items().get(0);
        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, afterSameUrlSync.getJobAvailabilityStatus(),
                "原链接未变化时再次同步不得清除 404 LINK_INVALID 状态");

        // 换成新的不同完整链接 -> 才允许清除旧 LINK_INVALID 并回到待核验
        FetchedCommItem changedUrlItem = new FetchedCommItem(
                "zhilian", "CC900000003J90000000051", "CC900000003J90000000051",
                "虚构失链科技", "测试失链岗", "11-14K", null, null,
                PlatformCommSyncService.COMM_APPLIED, "已投递", 0, "已投递", false,
                now.plusMinutes(20), "刚刚",
                "https://www.zhaopin.com/jobdetail/CC900000003J90000000052.htm", "ZHILIAN_FEEDBACK");
        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(changedUrlItem)), now.plusMinutes(20));
        var afterChangedUrlSync = h.syncService.loadSnapshotFeed("zhilian", "ALL").items().get(0);
        assertEquals(PlatformCommSyncService.AVAIL_UNKNOWN, afterChangedUrlSync.getJobAvailabilityStatus(),
                "更换为新的完整链接后应清除旧的 404 LINK_INVALID 状态");
    }

    @Test
    void zhilianFeedbackWithoutJobIdStrongProgressDoesNotAutoTrackOrBlockBatchDeliver(@TempDir Path tempDir) throws Exception {
        // 跨模块回归 #1：无编号反馈即使状态为「有意向」(strongProgress=true)，也仅展示为待认领候选，
        // 既不回写已投递也不自动建跟进轨，绝不导致批量投递误跳过；仅在用户手动认领确认身份后才继续推进跟进。
        TestHarness h = createHarness(tempDir);
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", zhilianSvc);

        BossJobDataEntity local = sampleJob(921L, "zhilian", "CC900000001J90000000061",
                "虚构甲科技", "测试系统岗", "12-16K");
        local.setDeliveryStatus("未投递");
        h.registerPlatformJobs("zhilian", local);

        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 14, 0);
        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 1,
                List.of(new FetchedCommItem(
                        "zhilian", "fb-no-id-61", null, "虚构甲科技", "测试系统岗", "12-16K",
                        "王经理", "HR", PlatformCommSyncService.COMM_INTERESTED, "对方有意向", 1,
                        "您好，岗位很匹配", true, now, "刚刚",
                        "https://i.zhaopin.com/schedule", "ZHILIAN_FEEDBACK"))
        ), now);

        verify(zhilianSvc, never()).syncAlreadyDeliveredById(anyLong());
        assertNull(h.trackerService.getTrackerByJobKey("zhilian", "CC900000001J90000000061"),
                "无岗位编号的弱匹配反馈不得自动创建跟进轨");
        var pending = h.syncService.loadPendingInboxItems();
        assertEquals(1, pending.size(), "无编号弱匹配应留在待认领候选收件箱");
        assertEquals(PlatformCommSyncService.CLAIM_PENDING, pending.get(0).getClaimStatus());

        // 跨模块验证：同步后批量投递跳过原因为 null（绝不报「岗位已进入投后跟进，未重复发送」）
        var registry = new PlatformJobAdapterRegistry(new ArrayList<>(h.adapters.values()));
        var batchSvc = new com.zeqi.worker.service.ManualBatchDeliverService(
                List.of(), registry, h.trackerService);
        var candidate = registry.getRequired("zhilian").getJobById(921L);
        try {
            String skipReasonBeforeClaim = ReflectionTestUtils.invokeMethod(batchSvc, "skipReason", "zhilian", candidate, false);
            assertNull(skipReasonBeforeClaim, "无编号弱匹配反馈同步后，未投岗位绝不应被批量投递误跳过");

            // 用户人工点击「纳入跟进」确认身份后，批量投递才会按已进入投后跟进跳过，且后续同步邀面试可正常单向推进
            var claimed = h.syncService.claimSnapshot(pending.get(0).getId());
            assertEquals(ApplicationTrackerService.STAGE_REPLIED, claimed.getStage());
            String skipReasonAfterClaim = ReflectionTestUtils.invokeMethod(batchSvc, "skipReason", "zhilian", candidate, false);
            assertNotNull(skipReasonAfterClaim);
            assertTrue(skipReasonAfterClaim.contains("已进入投后跟进"));
        } finally {
            batchSvc.shutdown();
        }

        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 1,
                List.of(new FetchedCommItem(
                        "zhilian", "fb-no-id-61", null, "虚构甲科技", "测试系统岗", "12-16K",
                        "王经理", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试", 1,
                        "约您明天下午面试", true, now.plusHours(1), "刚刚",
                        "https://i.zhaopin.com/schedule", "ZHILIAN_FEEDBACK"))
        ), now.plusHours(1));
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED,
                h.trackerService.getTrackerByJobKey("zhilian", "CC900000001J90000000061").getStage());
    }

    @Test
    void zhilianFetcherPrematureMergeUndoneWhenLocalDbHasAmbiguousNumericSuffix(@TempDir Path tempDir) {
        // 跨模块回归 #2：抓取层本批仅见 1 条无投递凭证 IM + 1 条纯数字反馈，但本地库存在同后缀两个完整编号候选 ->
        // 入库层必须识别多候选冲突并无损拆回，保留 2 条独立记录、IM 来源保持 ZHILIAN_IM、已投回写为 0 次。
        Page page = mock(Page.class);
        AtomicReference<Consumer<Response>> listener = new AtomicReference<>();
        AtomicReference<String> url = new AtomicReference<>();
        when(page.url()).thenAnswer(inv -> url.get());
        doAnswer(inv -> { listener.set(inv.getArgument(0)); return null; }).when(page).onResponse(any());
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            url.set(target);
            if (target.endsWith("/schedule")) {
                listener.get().accept(response("https://i.zhaopin.com/schedule/feedback", """
                        {"code":200,"data":[{"jobId":90000000071,"jobName":"测试平台岗","feedbackStatusName":"投递成功"}]}
                        """));
            } else if (target.endsWith("/im")) {
                listener.get().accept(response("https://i.zhaopin.com/imV2/getTalkList", """
                        {"code":200,"data":[{"jobNumber":"CCL9000000001J90000000071","jobName":"测试平台岗","companyName":"虚构双岗科技","unreadCount":1}]}
                        """));
            } else if (target.endsWith("component=interview")) {
                listener.get().accept(response("https://cgate.zhaopin.com/feedback/interview/listInterview",
                        "{\"code\":200,\"data\":[]}"));
            }
            return null;
        });

        var batch = fetcherOnPage("zhilian", page).fetchPlatformComm("zhilian");
        assertEquals(PlatformCommFetcher.STATUS_SUCCESS, batch.status());

        TestHarness h = createHarness(tempDir);
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", zhilianSvc);
        BossJobDataEntity jobA = sampleJob(941L, "zhilian", "CCL9000000001J90000000071",
                "虚构双岗科技", "测试平台岗", "14-18K");
        jobA.setDeliveryStatus("未投递");
        BossJobDataEntity jobB = sampleJob(942L, "zhilian", "CC900000002J90000000071",
                "虚构双岗科技", "测试平台岗", "14-18K");
        jobB.setDeliveryStatus("未投递");
        h.registerPlatformJobs("zhilian", jobA, jobB);

        h.syncService.ingestPlatformBatch("zhilian", batch, LocalDateTime.of(2026, 12, 20, 14, 30));

        verify(zhilianSvc, never()).syncAlreadyDeliveredById(anyLong());
        var feed = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
        assertEquals(2, feed.size(), "本地库存在同后缀多候选时必须拆回抓取层提前合并的反馈与 IM");
        var fbRow = feed.stream().filter(d -> "90000000071".equals(d.getExternalThreadKey())).findFirst().orElseThrow();
        var imRow = feed.stream().filter(d -> "CCL9000000001J90000000071".equals(d.getExternalThreadKey())).findFirst().orElseThrow();
        assertEquals("ZHILIAN_FEEDBACK", fbRow.getRawSource());
        assertEquals("ZHILIAN_IM", imRow.getRawSource(), "拆回后 IM 来源必须保持 ZHILIAN_IM 而非 ZHILIAN_FEEDBACK");
    }

    @Test
    void localJobJdFetchSuccessRecoversSnapshotFromLinkInvalidToActive(@TempDir Path tempDir) {
        // 跨模块回归 #3：Offer 端拉取返回 404 标为 LINK_INVALID 后，从岗位列表成功补拉原岗 JD 必须同步将 Offer 快照恢复为 ACTIVE
        TestHarness h = createHarness(tempDir);
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", zhilianSvc);

        String jobKey = "CC900000003J90000000081";
        String jobUrl = "https://www.zhaopin.com/jobdetail/" + jobKey + ".htm";
        BossJobDataEntity local = sampleJob(951L, "zhilian", jobKey, "虚构恢复科技", "测试恢复岗", "13-17K");
        local.setJobUrl(jobUrl);
        local.setJobDescription("");
        h.registerPlatformJobs("zhilian", local);

        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 15, 0);
        h.syncService.ingestPlatformBatch("zhilian", new FetchedCommBatch(
                "zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0,
                List.of(new FetchedCommItem(
                        "zhilian", jobKey, jobKey, "虚构恢复科技", "测试恢复岗", "13-17K",
                        null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                        "已投递", false, now, "刚刚", jobUrl, "ZHILIAN_FEEDBACK"))
        ), now);

        Long snapshotId = h.syncService.loadSnapshotFeed("zhilian", "ALL").items().get(0).getId();
        h.detailFetcher = () -> PlatformCommFetcher.FetchedJobDetail.linkInvalid("原平台链接返回 404");
        var res404 = h.syncService.enrichSnapshotJobDetail(snapshotId);
        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, res404.snapshot().getJobAvailabilityStatus());

        // 从岗位列表成功补拉原岗 JD
        doAnswer(inv -> {
            local.setJobDescription(inv.getArgument(1, String.class));
            h.registerPlatformJobs("zhilian", local);
            return null;
        }).when(zhilianSvc).updateDetailFields(eq(951L), any(), any(), any(), any(), any(), any(), any(), any(), any());
        h.detailFetcher = () -> new PlatformCommFetcher.FetchedJobDetail(
                PlatformCommFetcher.STATUS_SUCCESS, "ok", jobKey, null,
                "测试恢复岗", "虚构恢复科技", "13-17K", "示例市", "3-5年", "本科",
                "软件服务", "100-499人", "B轮", "示例路 1 号", "张经理", "HR", "刚刚活跃",
                "完整岗位描述：负责虚构测试系统设计与运维保障。", "Linux,K8s", jobUrl);

        var fetchRes = h.syncService.fetchLocalJobOriginalJd("zhilian", 951L, null);
        assertTrue(fetchRes.fetched());

        var afterRecover = h.syncService.loadSnapshotFeed("zhilian", "ALL").items().get(0);
        assertTrue(afterRecover.isHasLocalJd());
        assertEquals(PlatformCommSyncService.AVAIL_ACTIVE, afterRecover.getJobAvailabilityStatus(),
                "岗位列表补拉 JD 成功后必须将关联 Offer 快照从 LINK_INVALID 恢复为 ACTIVE");
        assertNull(afterRecover.getJobAvailabilityNote());
    }

    @Test
    void zhilianInferredMergeWithConflictingCompanyNeverBackfillsDelivery(@TempDir Path tempDir) {
        // 边界回归 A：纯数字反馈明确属甲公司 + 同后缀缺公司名 IM + 本地完整编号属乙公司 ->
        // 入库前必须识别公司名明确冲突并拆回，乙公司岗位绝不可被回写已投递。
        Page page = mock(Page.class);
        AtomicReference<Consumer<Response>> listener = new AtomicReference<>();
        AtomicReference<String> url = new AtomicReference<>();
        when(page.url()).thenAnswer(inv -> url.get());
        doAnswer(inv -> { listener.set(inv.getArgument(0)); return null; }).when(page).onResponse(any());
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            url.set(target);
            if (target.endsWith("/schedule")) {
                listener.get().accept(response("https://i.zhaopin.com/schedule/feedback", """
                        {"code":200,"data":[{"jobId":90000000091,"jobName":"测试运维岗","companyName":"虚构甲公司","feedbackStatusName":"投递成功"}]}
                        """));
            } else if (target.endsWith("/im")) {
                listener.get().accept(response("https://i.zhaopin.com/imV2/getTalkList", """
                        {"code":200,"data":[{"jobNumber":"CCL9000000001J90000000091","jobName":"测试运维岗","unreadCount":1}]}
                        """));
            } else if (target.endsWith("component=interview")) {
                listener.get().accept(response("https://cgate.zhaopin.com/feedback/interview/listInterview",
                        "{\"code\":200,\"data\":[]}"));
            }
            return null;
        });

        var batch = fetcherOnPage("zhilian", page).fetchPlatformComm("zhilian");
        assertEquals(PlatformCommFetcher.STATUS_SUCCESS, batch.status());

        TestHarness h = createHarness(tempDir);
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", zhilianSvc);
        BossJobDataEntity localCompanyB = sampleJob(961L, "zhilian", "CCL9000000001J90000000091",
                "虚构乙公司", "测试运维岗", "13-16K");
        localCompanyB.setDeliveryStatus("未投递");
        h.registerPlatformJobs("zhilian", localCompanyB);

        h.syncService.ingestPlatformBatch("zhilian", batch, LocalDateTime.of(2026, 12, 20, 15, 30));

        verify(zhilianSvc, never()).syncAlreadyDeliveredById(anyLong());
        var feed = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
        assertEquals(2, feed.size(), "推断合并遇公司名明确冲突时必须拆回为独立反馈与 IM");
        var fbRow = feed.stream().filter(d -> "90000000091".equals(d.getExternalThreadKey())).findFirst().orElseThrow();
        var imRow = feed.stream().filter(d -> "CCL9000000001J90000000091".equals(d.getExternalThreadKey())).findFirst().orElseThrow();
        assertEquals("虚构甲公司", fbRow.getCompanyName());
        assertEquals("ZHILIAN_FEEDBACK", fbRow.getRawSource());
        assertEquals("ZHILIAN_IM", imRow.getRawSource());
    }

    @Test
    void commPreviewDecodesHtmlEntitiesSinglePassAndDoesNotFalselyUnlockDoneThread(@TempDir Path tempDir) {
        assertEquals("岗位标签写的\"企业内部IT技术支持\"多？",
                PlatformCommSyncService.decodeBasicHtmlEntities("岗位标签写的&quot;企业内部IT技术支持&quot;多？"));
        assertEquals("A & B < C > D 'E' F",
                PlatformCommSyncService.decodeBasicHtmlEntities("A&nbsp;&amp;&nbsp;B &lt; C &gt; D &#39;E&#x27; F"));
        assertEquals("&quot;",
                PlatformCommSyncService.decodeBasicHtmlEntities("&amp;quot;"),
                "必须单遍解码，禁止将 &amp;quot; 二次解码为双引号");

        LocalDateTime ts = LocalDateTime.of(2026, 12, 21, 10, 30);
        PlatformCommSnapshotEntity existing = new PlatformCommSnapshotEntity();
        existing.setLastMessagePreview("还是岗位标签写的&quot;企业内部IT技术支持&quot;多？");
        existing.setLastActivityAt(ts);
        existing.setFollowupState(PlatformCommSyncService.FOLLOWUP_DONE);
        existing.setManualFollowupLocked(1);

        FetchedCommItem sameAfterDecode = new FetchedCommItem(
                "boss", "t-entity", null, "测试公司", "运维助理", "8-10K",
                "丁先生", "人事专员", "REPLIED", "HR已回复",
                0, "还是岗位标签写的\"企业内部IT技术支持\"多？", true,
                ts, "昨天", null, "BOSS_IM", PlatformCommSyncService.CARD_NONE
        );
        var res = PlatformCommSyncService.resolveFollowupOnSync(existing, sameAfterDecode, "REPLIED", ts.plusMinutes(5));
        assertEquals(PlatformCommSyncService.FOLLOWUP_DONE, res.followupState(),
                "旧库中未解码实体与解码后相同文本不得误判为新消息并解锁已收尾会话");
        assertTrue(res.manualLocked());
    }

    @Test
    void chatKeywordsDoNotFalselyTriggerInterviewStatusOrCardAcrossPlatforms() {
        // 1. Boss：HR 自由文本提“现场面试 / 线上面试”且不在官方有面试集合中，绝不可判为邀面试或面试卡片
        String bossJson = """
                {
                  "code": 0,
                  "zpData": {
                    "result": [
                      {
                        "encryptJobId": "job-ops-1",
                        "encryptBossId": "boss-ops-1",
                        "uid": 5001,
                        "brandName": "星河信息",
                        "jobName": "运维工程师",
                        "name": "夏先生",
                        "unreadMsgCount": 1,
                        "lastMessageInfo": {"fromId": 5001, "type": 1, "showText": "您好，我们的运维岗位是常驻客户项目现场的，需要现场面试。如果职位的要求您符合请提供简历，谢谢！", "msgTime": 1797832380000}
                      },
                      {
                        "encryptJobId": "job-ops-2",
                        "encryptBossId": "boss-ops-2",
                        "uid": 5002,
                        "brandName": "北辰商贸",
                        "jobName": "Linux运维工程师",
                        "name": "杨先生",
                        "unreadMsgCount": 1,
                        "lastMessageInfo": {"fromId": 5002, "type": 1, "showText": "你好！在招，可以线上面试。您可以先发一份简历过来让我们的技术看看。", "msgTime": 1797836520000}
                      },
                      {
                        "encryptJobId": "job-real-card",
                        "encryptBossId": "boss-real-card",
                        "uid": 5003,
                        "brandName": "云帆数据",
                        "jobName": "平台研发",
                        "name": "周女士",
                        "unreadMsgCount": 1,
                        "lastMessageInfo": {"fromId": 5003, "type": 8, "showText": "向您发起了面试邀请", "msgTime": 1797836600000}
                      },
                      {
                        "encryptJobId": "job-cancel-card",
                        "encryptBossId": "boss-cancel-card",
                        "uid": 5004,
                        "brandName": "远景科技",
                        "jobName": "系统运维",
                        "name": "陈女士",
                        "unreadMsgCount": 1,
                        "lastMessageInfo": {"fromId": 5004, "type": 8, "showText": "对方已取消面试", "msgTime": 1797836700000}
                      }
                    ]
                  }
                }
                """;
        List<FetchedCommItem> bossItems = PlaywrightPlatformCommFetcher.parseBossFriendListJson(bossJson, Set.of());
        assertEquals(4, bossItems.size());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, bossItems.get(0).commStatus());
        assertEquals(PlatformCommSyncService.CARD_NONE, bossItems.get(0).cardType());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, bossItems.get(1).commStatus());
        assertEquals(PlatformCommSyncService.CARD_RESUME_REQUEST, bossItems.get(1).cardType());
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, bossItems.get(2).commStatus());
        assertEquals(PlatformCommSyncService.CARD_INTERVIEW_CARD, bossItems.get(2).cardType());
        assertEquals(PlatformCommSyncService.COMM_REJECTED, bossItems.get(3).commStatus());
        assertEquals(PlatformCommSyncService.CARD_NONE, bossItems.get(3).cardType());

        // 2. 智联 IM：自由文本及宽泛 preTitle 不误判；官方布尔标记与严格系统标签生效
        String zlTalk = """
                {"code":200,"data":{"list":[
                  {"jobNumber":"CC100000001J00000000001","companyName":"测试甲司","jobName":"运维","hrName":"张HR","unreadCount":1,"lastSenderRole":"HR","lastSentencePreTitle":"面试沟通","lastMsg":"你好，需要现场面试，请先发一份简历过来"},
                  {"jobNumber":"CC100000001J00000000002","companyName":"测试乙司","jobName":"研发","hrName":"李HR","unreadCount":1,"lastSenderRole":"HR","showInterviewInviteStatus":true,"lastMsg":"期待与您交流"},
                  {"jobNumber":"CC100000001J00000000003","companyName":"测试丙司","jobName":"测试","hrName":"王HR","unreadCount":1,"lastSenderRole":"HR","lastSentencePreTitle":"[面试邀请]","lastMsg":"明天下午两点"}
                ]}}
                """;
        List<FetchedCommItem> zlItems = PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(zlTalk);
        assertEquals(3, zlItems.size());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, zlItems.get(0).commStatus());
        assertEquals(PlatformCommSyncService.CARD_RESUME_REQUEST, zlItems.get(0).cardType());
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, zlItems.get(1).commStatus());
        assertEquals(PlatformCommSyncService.CARD_INTERVIEW_CARD, zlItems.get(1).cardType());
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, zlItems.get(2).commStatus());

        // 3. 猎聘 IM：自由聊天正文（含“[面试邀请] …”文本）不推定面试邀请，也不误标面试卡片，保持状态与卡片一致
        String lpJson = """
                {"flag":1,"data":{"list":[
                  {"jobId":"880011","imId":"im_lp_1","compName":"测试猎企","jobTitle":"运维工程师","recruiterName":"赵顾问","unreadCount":1,"fromRecruiter":true,"lastMsg":"可以线上面试，您先发份简历我看下"},
                  {"jobId":"880012","imId":"im_lp_2","compName":"测试猎企乙","jobTitle":"系统工程师","recruiterName":"钱顾问","unreadCount":1,"fromRecruiter":true,"lastMsg":"[面试邀请] 明天下午两点"}
                ]}}
                """;
        List<FetchedCommItem> lpItems = PlaywrightPlatformCommFetcher.parseLiepinSuperchatJson(lpJson);
        assertEquals(2, lpItems.size());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, lpItems.get(0).commStatus());
        assertEquals(PlatformCommSyncService.CARD_RESUME_REQUEST, lpItems.get(0).cardType());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, lpItems.get(1).commStatus());
        assertEquals(PlatformCommSyncService.CARD_NONE, lpItems.get(1).cardType());

        // 4. 51job：状态列为空时不拿 fullText 推定面试邀请，但保留明确“HR已回复”
        List<FetchedCommItem> j51Items = PlaywrightPlatformCommFetcher.parseJob51ApplyRows(
                List.of(
                        Map.of(
                                "href", "https://jobs.51job.com/wuxi/160099999.html",
                                "jobName", "运维工程师",
                                "companyName", "测试无忧公司",
                                "statusText", "",
                                "fullText", "运维工程师 测试无忧公司 可线上面试/现场面试 2026-12-21"
                        ),
                        Map.of(
                                "href", "https://jobs.51job.com/wuxi/160099998.html",
                                "jobName", "系统运维",
                                "companyName", "测试无忧公司乙",
                                "statusText", "",
                                "fullText", "系统运维 测试无忧公司乙 HR已回复 2026-12-21"
                        )
                ),
                List.of()
        );
        assertEquals(2, j51Items.size());
        assertEquals(PlatformCommSyncService.COMM_APPLIED, j51Items.get(0).commStatus());
        assertEquals(PlatformCommSyncService.COMM_REPLIED, j51Items.get(1).commStatus());

        // 5. 卡片只读识别：不凭自由文本推定面试卡片；且发件人为求职者本人时不误标索要简历/换联系方式
        assertEquals(PlatformCommSyncService.CARD_NONE,
                PlaywrightPlatformCommFetcher.detectReadOnlyCardType("如果简历合适我们会发面试邀请", 1, false));
        assertEquals(PlatformCommSyncService.CARD_NONE,
                PlaywrightPlatformCommFetcher.detectReadOnlyCardType("通过初筛后会发送面试通知", 1, false));
        assertEquals(PlatformCommSyncService.CARD_NONE,
                PlaywrightPlatformCommFetcher.detectReadOnlyCardType("[面试邀请] 明天下午2点", 1, false));
        assertEquals(PlatformCommSyncService.CARD_INTERVIEW_CARD,
                PlaywrightPlatformCommFetcher.detectReadOnlyCardType("[面试邀请] 明天下午2点", 8, false, true));
        assertEquals(PlatformCommSyncService.CARD_NONE,
                PlaywrightPlatformCommFetcher.detectReadOnlyCardType("[面试邀请] 明天下午2点", 8, false, false));
        assertEquals(PlatformCommSyncService.CARD_NONE,
                PlaywrightPlatformCommFetcher.detectReadOnlyCardType("方便的话我发份简历给你看看？", 1, false, false));
        assertEquals(PlatformCommSyncService.CARD_RESUME_REQUEST,
                PlaywrightPlatformCommFetcher.detectReadOnlyCardType("方便的话发份简历给我看看", 1, false, true));
    }

    @Test
    void manualStageChangeLocksAgainstAutoSyncWhileNotesAndInitialApplyStayUnlocked(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity jobA = sampleJob(701L, "boss", "job-lock-a", "星河信息", "运维工程师", "6-9K");
        jobA.setEncryptUserId("boss-a");
        BossJobDataEntity jobB = sampleJob(702L, "boss", "job-lock-b", "北辰商贸", "Linux运维", "8-12K");
        jobB.setEncryptUserId("boss-b");
        h.registerPlatformJobs("boss", jobA, jobB);

        LocalDateTime t1 = LocalDateTime.of(2026, 12, 21, 13, 53);
        // 1. jobA 经官方结构化面试邀约自动推进到 INTERVIEW_SCHEDULED（未锁定，来源 AUTO_SYNC）
        FetchedCommItem officialInviteA = new FetchedCommItem(
                "boss", "job-lock-a:boss-a", "job-lock-a", "星河信息", "运维工程师", "6-9K",
                "夏先生", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "向您发起了面试邀请", true, t1, "13:53",
                "https://www.zhipin.com/job_detail/job-lock-a.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        );
        var stats1 = h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(officialInviteA), true),
                t1.plusMinutes(2));
        assertEquals(1, stats1.autoAdvancedCount());
        var trA1 = h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(jobA));
        assertNotNull(trA1);
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED, trA1.getStage());
        assertFalse(trA1.isManualStageLocked());
        assertEquals(ApplicationTrackerService.SOURCE_AUTO_SYNC, trA1.getStageUpdatedSource());

        // 2. 用户手动把 jobA 改回 REPLIED（已沟通），自动上锁并记 MANUAL
        var trAManual = h.trackerService.upsertJobTracker("boss", jobA.getId(),
                ApplicationTrackerService.STAGE_REPLIED, null, null, null, "对方仅询问是否接受现场面");
        assertEquals(ApplicationTrackerService.STAGE_REPLIED, trAManual.getStage());
        assertTrue(trAManual.isManualStageLocked());
        assertEquals(ApplicationTrackerService.SOURCE_MANUAL, trAManual.getStageUpdatedSource());
        LocalDateTime manualStageTs = trAManual.getStageUpdatedAt();

        // 3. 下一轮自动同步仍拉到 INTERVIEW_INVITED，绝不得覆盖用户手动改过的阶段，也不再亮面试邀请红点
        var stats2 = h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(officialInviteA), true),
                t1.plusMinutes(20));
        assertEquals(0, stats2.autoAdvancedCount(), "已手动锁定阶段的岗位不得再被定时同步自动推进");
        var trAAfterSync = h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(jobA));
        assertEquals(ApplicationTrackerService.STAGE_REPLIED, trAAfterSync.getStage());
        assertTrue(trAAfterSync.isManualStageLocked());
        assertEquals(manualStageTs, trAAfterSync.getStageUpdatedAt(), "stage_updated_at 不得被同步回写成旧消息时间");
        assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                "用户已手动锁定改回沟通阶段后，侧边栏不得继续残留未处理面试邀请提醒");

        // 4. jobB：用户新建“+ 标记已打招呼”（APPLIED）后仅补备注不改阶段 -> 保持未锁定，后续 HR 回复仍能自动推进到 REPLIED
        var trBInit = h.trackerService.upsertJobTracker("boss", jobB.getId(),
                ApplicationTrackerService.STAGE_APPLIED, null, null, null, null);
        assertFalse(trBInit.isManualStageLocked(), "首次标记已打招呼/已投递不应锁死后续自动推进");
        var trBNoteOnly = h.trackerService.upsertJobTracker("boss", jobB.getId(),
                ApplicationTrackerService.STAGE_APPLIED, null, null, null, "补充个人备注");
        assertFalse(trBNoteOnly.isManualStageLocked(), "仅更新备注且阶段未变化时不得误锁");

        FetchedCommItem replyB = new FetchedCommItem(
                "boss", "job-lock-b:boss-b", "job-lock-b", "北辰商贸", "Linux运维", "8-12K",
                "杨先生", "招聘者", PlatformCommSyncService.COMM_REPLIED, "HR已回复",
                1, "你好！在招，可以线上面试。", true, t1.plusMinutes(30), "14:23",
                "https://www.zhipin.com/job_detail/job-lock-b.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_NONE
        );
        var stats3 = h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 1, List.of(replyB), true),
                t1.plusMinutes(35));
        assertEquals(1, stats3.autoAdvancedCount());
        var trBAfter = h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(jobB));
        assertEquals(ApplicationTrackerService.STAGE_REPLIED, trBAfter.getStage());
        assertFalse(trBAfter.isManualStageLocked());
        assertEquals(ApplicationTrackerService.SOURCE_AUTO_SYNC, trBAfter.getStageUpdatedSource());

        // 5. 库外认领岗位通过 updateTrackerById 手动改回 REPLIED 后同样上锁，advanceExistingTrackerOneWay 绝不覆盖
        var offDb = h.trackerService.upsertOffDbTracker("boss", "comm:off-1", "外域公司", "运维岗",
                ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED);
        assertFalse(offDb.isManualStageLocked());
        var offDbManual = h.trackerService.updateTrackerById(offDb.getId(),
                ApplicationTrackerService.STAGE_REPLIED, null, null, null, null);
        assertTrue(offDbManual.isManualStageLocked());
        var offDbOutcome = h.trackerService.advanceExistingTrackerOneWay("boss", "comm:off-1",
                ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED, t1.plusMinutes(40));
        assertEquals(ApplicationTrackerService.OneWayAdvanceOutcome.ALREADY_TRACKED_UNCHANGED, offDbOutcome);
        assertEquals(ApplicationTrackerService.STAGE_REPLIED,
                h.trackerService.getTrackerByJobKey("boss", "comm:off-1").getStage());
    }

    @Test
    void bossAuthoritativeInterviewSetHealsLegacyFalseInterviewSnapshotsAndGuardsOnFailure(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        LocalDateTime t1 = LocalDateTime.of(2026, 12, 21, 13, 53);

        // 模拟 v1.2.6 历史库中两条已被文本误标为 INTERVIEW_INVITED + INTERVIEW_CARD 的 Boss 快照
        FetchedCommItem legacyFalse1 = new FetchedCommItem(
                "boss", "legacy-1:b1", "legacy-1", "星河信息", "运维工程师", "6-9K",
                "夏先生", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "需要现场面试。如果职位的要求您符合请提供简历", true, t1, "13:53",
                "https://www.zhipin.com/job_detail/legacy-1.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        );
        FetchedCommItem legacyFalse2 = new FetchedCommItem(
                "boss", "legacy-2:b2", "legacy-2", "北辰商贸", "Linux运维", "8-12K",
                "杨先生", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "可以线上面试，先发一份简历过来", true, t1, "15:02",
                "https://www.zhipin.com/job_detail/legacy-2.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "legacy", 0, List.of(legacyFalse1, legacyFalse2), false),
                t1);

        // 场景 A：labelId=4 接口请求失败（authoritativeInterviewSet=false）且用户刚发过回复（APPLIED）-> 保守保留原态不误清
        FetchedCommItem userReplied2 = new FetchedCommItem(
                "boss", "legacy-2:b2", "legacy-2", "北辰商贸", "Linux运维", "8-12K",
                "杨先生", "HR", PlatformCommSyncService.COMM_APPLIED, "已投递",
                0, "好的，简历已发您", false, t1.plusMinutes(5), "15:07",
                "https://www.zhipin.com/job_detail/legacy-2.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_NONE
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "no-auth", 0, List.of(userReplied2), false),
                t1.plusMinutes(6));
        var snap2Guarded = h.syncService.loadSnapshotFeed("boss", "ALL").items().stream()
                .filter(s -> "legacy-2:b2".equals(s.getExternalThreadKey())).findFirst().orElseThrow();
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, snap2Guarded.getCommStatus(),
                "当官方 labelId=4 接口未权威返回时，不应误清既有面试状态");

        // 场景 B：官方 labelId=4 权威返回成功（authoritativeInterviewSet=true）且两条都不在官方面试集合中 -> 原地自愈纠偏
        FetchedCommItem fixed1 = new FetchedCommItem(
                "boss", "legacy-1:b1", "legacy-1", "星河信息", "运维工程师", "6-9K",
                "夏先生", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复",
                0, "需要现场面试。如果职位的要求您符合请提供简历", true, t1, "13:53",
                "https://www.zhipin.com/job_detail/legacy-1.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_NONE
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "auth-ok", 0, List.of(fixed1, userReplied2), true),
                t1.plusMinutes(10));

        var feedAfterHeal = h.syncService.loadSnapshotFeed("boss", "ALL").items();
        var healed1 = feedAfterHeal.stream().filter(s -> "legacy-1:b1".equals(s.getExternalThreadKey())).findFirst().orElseThrow();
        var healed2 = feedAfterHeal.stream().filter(s -> "legacy-2:b2".equals(s.getExternalThreadKey())).findFirst().orElseThrow();
        assertEquals(PlatformCommSyncService.COMM_REPLIED, healed1.getCommStatus());
        assertEquals(PlatformCommSyncService.CARD_NONE, healed1.getCardType());
        assertEquals(PlatformCommSyncService.COMM_APPLIED, healed2.getCommStatus());
        assertEquals(PlatformCommSyncService.CARD_NONE, healed2.getCardType());
    }

    @Test
    void manualStageLockDoesNotMuteFutureRealInterviewInviteAndSupportsUnlock(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity job = sampleJob(801L, "boss", "job-future-iv", "示例科技A", "平台运维", "10-15K");
        job.setEncryptUserId("boss-f1");
        h.registerPlatformJobs("boss", job);
        LocalDateTime t1 = LocalDateTime.of(2026, 12, 21, 10, 0);

        // 1. 用户先手动把阶段从已投递改为已沟通（触发手动锁定）
        h.trackerService.upsertJobTracker("boss", job.getId(),
                ApplicationTrackerService.STAGE_APPLIED, null, null, null, null);
        var locked = h.trackerService.upsertJobTracker("boss", job.getId(),
                ApplicationTrackerService.STAGE_REPLIED, null, null, null, null);
        assertTrue(locked.isManualStageLocked());

        // 2. 随后 HR 发来新的正式面试邀请，且用户在手机端已读（unread=0）
        FetchedCommItem newInvite = new FetchedCommItem(
                "boss", "job-future-iv:boss-f1", "job-future-iv", "示例科技A", "平台运维", "10-15K",
                "李女士", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "向您发起了面试邀请", true, t1.plusHours(1), "11:00",
                "https://www.zhipin.com/job_detail/job-future-iv.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(newInvite), true),
                t1.plusHours(1).plusMinutes(1));

        // 保留用户手动锁定阶段 REPLIED，同时新面试邀请绝不能被漏报
        var tr = h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(job));
        assertEquals(ApplicationTrackerService.STAGE_REPLIED, tr.getStage());
        assertTrue(tr.isManualStageLocked());
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                "早先手动锁定阶段绝不可吞掉后续到来的真实面试邀请提醒");

        // 3. 若用户再次手动切回已沟通确认已知晓旧邀请 -> 提醒归 0；相同旧邀请复扫不重复提醒，但更新一轮面试邀请重新提醒
        h.trackerService.upsertJobTracker("boss", job.getId(),
                ApplicationTrackerService.STAGE_APPLIED, null, null, null, null);
        assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(newInvite), true),
                t1.plusHours(1).plusMinutes(15));
        assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount(), "已确认的同条旧邀请不应反复弹窗/亮红点");

        FetchedCommItem userOutgoing = new FetchedCommItem(
                "boss", "job-future-iv:boss-f1", "job-future-iv", "示例科技A", "平台运维", "10-15K",
                "李女士", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "好的收到，谢谢", false, t1.plusHours(1).plusMinutes(20), "11:20",
                "https://www.zhipin.com/job_detail/job-future-iv.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(userOutgoing), true),
                t1.plusHours(1).plusMinutes(21));
        assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount(), "用户自己发的消息不应重新点亮已确认邀请");

        FetchedCommItem round2Invite = new FetchedCommItem(
                "boss", "job-future-iv:boss-f1", "job-future-iv", "示例科技A", "平台运维", "10-15K",
                "李女士", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "向您发起了二面视频面试邀请", true, t1.plusHours(3), "13:00",
                "https://www.zhipin.com/job_detail/job-future-iv.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        ).withInterviewEvidence(PlatformCommSyncService.EVIDENCE_STRUCTURED_CARD);
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(round2Invite), true),
                t1.plusHours(3).plusMinutes(1));
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount(), "HR 发出更新一轮正式面试邀请后应重新触发提醒");

        // 4. 解除手动锁定后，下一轮自动同步恢复自动推进到已约面并消除未处理提醒
        var unlocked = h.trackerService.upsertJobTracker("boss", job.getId(),
                null, null, null, null, null, false, null, true);
        assertFalse(unlocked.isManualStageLocked());
        assertEquals(ApplicationTrackerService.STAGE_APPLIED, unlocked.getStage());

        var statsAfterUnlock = h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(round2Invite), true),
                t1.plusHours(3).plusMinutes(10));
        assertEquals(1, statsAfterUnlock.autoAdvancedCount());
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED,
                h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(job)).getStage());
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                "已自动推进到待面试但尚未登记排期时间前，仍应保持面试提醒");
        // 用户登记面试排期时间后（不改阶段不误锁），未处理面试提醒归 0
        var scheduled = h.trackerService.upsertJobTracker("boss", job.getId(),
                null, "二面视频面", "2026-12-22 14:30", null, null, false, null, false);
        assertFalse(scheduled.isManualStageLocked());
        assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());
    }

    @Test
    void notesOnlyUpdateOmittingStagePreservesBackgroundSyncedInterviewStage(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity job = sampleJob(802L, "boss", "job-notes-race", "示例科技B", "Linux运维", "12-16K");
        job.setEncryptUserId("boss-f2");
        h.registerPlatformJobs("boss", job);
        LocalDateTime t1 = LocalDateTime.of(2026, 12, 21, 14, 0);

        // 打开详情时原阶段为 APPLIED，未锁定
        h.trackerService.upsertJobTracker("boss", job.getId(),
                ApplicationTrackerService.STAGE_APPLIED, null, null, null, null);

        // 后台同步期间自动推进到 INTERVIEW_SCHEDULED
        FetchedCommItem invite = new FetchedCommItem(
                "boss", "job-notes-race:boss-f2", "job-notes-race", "示例科技B", "Linux运维", "12-16K",
                "王女士", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "向您发起了面试邀请", true, t1, "14:00",
                "https://www.zhipin.com/job_detail/job-notes-race.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(invite), true),
                t1.plusMinutes(1));

        // 前端仅保存笔记（不传 stage），不得回退已约面阶段也不得误锁
        var saved = h.trackerService.upsertJobTracker("boss", job.getId(),
                null, null, null, "预算15K", "仅补充个人笔记", false, null, false);
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED, saved.getStage());
        assertFalse(saved.isManualStageLocked());
        assertEquals("仅补充个人笔记", saved.getUserNotes());
        assertEquals("预算15K", saved.getSalaryNotes());
    }

    @Test
    void bossAuthoritativeHealAlsoCorrectsAutoAdvancedFalseInterviewTrackerSafely(@TempDir Path tempDir) throws Exception {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity jobAuto = sampleJob(803L, "boss", "job-heal-auto", "示例甲司", "运维岗A", "8-10K");
        jobAuto.setEncryptUserId("b-auto");
        BossJobDataEntity jobLegacyAuto = sampleJob(804L, "boss", "job-heal-leg", "示例乙司", "运维岗B", "9-12K");
        jobLegacyAuto.setEncryptUserId("b-leg");
        BossJobDataEntity jobUnknownSource = sampleJob(805L, "boss", "job-heal-unk", "示例丙司", "运维岗C", "10-14K");
        jobUnknownSource.setEncryptUserId("b-unk");
        BossJobDataEntity jobWithRound = sampleJob(806L, "boss", "job-heal-rnd", "示例丁司", "运维岗D", "11-15K");
        jobWithRound.setEncryptUserId("b-rnd");
        h.registerPlatformJobs("boss", jobAuto, jobLegacyAuto, jobUnknownSource, jobWithRound);

        LocalDateTime t1 = LocalDateTime.of(2026, 12, 21, 13, 53);
        List<FetchedCommItem> legacyFalseBatch = List.of(
                new FetchedCommItem("boss", "job-heal-auto:b-auto", "job-heal-auto", "示例甲司", "运维岗A", "8-10K",
                        "张HR", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                        0, "需要现场面试，请提供简历", true, t1, "13:53",
                        "https://www.zhipin.com/job_detail/job-heal-auto.html", "BOSS_FRIEND_LIST",
                        PlatformCommSyncService.CARD_INTERVIEW_CARD),
                new FetchedCommItem("boss", "job-heal-leg:b-leg", "job-heal-leg", "示例乙司", "运维岗B", "9-12K",
                        "李HR", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                        0, "可以线上面试，先发份简历", true, t1, "13:53",
                        "https://www.zhipin.com/job_detail/job-heal-leg.html", "BOSS_FRIEND_LIST",
                        PlatformCommSyncService.CARD_INTERVIEW_CARD),
                new FetchedCommItem("boss", "job-heal-unk:b-unk", "job-heal-unk", "示例丙司", "运维岗C", "10-14K",
                        "王HR", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                        0, "可以线上面试", true, t1, "13:53",
                        "https://www.zhipin.com/job_detail/job-heal-unk.html", "BOSS_FRIEND_LIST",
                        PlatformCommSyncService.CARD_INTERVIEW_CARD),
                new FetchedCommItem("boss", "job-heal-rnd:b-rnd", "job-heal-rnd", "示例丁司", "运维岗D", "11-15K",
                        "周HR", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                        0, "需要现场面试", true, t1, "13:53",
                        "https://www.zhipin.com/job_detail/job-heal-rnd.html", "BOSS_FRIEND_LIST",
                        PlatformCommSyncService.CARD_INTERVIEW_CARD)
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "legacy", 0, legacyFalseBatch, false),
                t1.plusMinutes(1));

        // 模拟 jobLegacyAuto（旧版自动推进：source 为空且 stage_updated_at 与旧快照一致）
        // 与 jobUnknownSource（来源无法确认：source 为空且 stage_updated_at 不等于快照时间，如旧版手动改过）
        try (Connection conn = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:" + tempDir.resolve("comm-sync-test.db").toAbsolutePath().toString().replace('\\', '/'));
             Statement st = conn.createStatement()) {
            st.executeUpdate("UPDATE job_application_tracker SET stage_updated_source = NULL WHERE job_key = 'job-heal-leg:b-leg'");
            st.executeUpdate("UPDATE job_application_tracker SET stage_updated_source = NULL, stage_updated_at = '2026-12-21T16:30:00' WHERE job_key = 'job-heal-unk:b-unk'");
        }
        // jobWithRound 已由用户补录面试轮次 -> 绝不可误回退
        h.trackerService.upsertJobTracker("boss", jobWithRound.getId(),
                null, "一面技术面", null, null, null, false, null, false);

        // 下一轮官方 labelId=4 完整权威返回，4 条均不在面试集合中
        List<FetchedCommItem> healedBatch = List.of(
                new FetchedCommItem("boss", "job-heal-auto:b-auto", "job-heal-auto", "示例甲司", "运维岗A", "8-10K",
                        "张HR", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复",
                        0, "需要现场面试，请提供简历", true, t1, "13:53",
                        "https://www.zhipin.com/job_detail/job-heal-auto.html", "BOSS_FRIEND_LIST",
                        PlatformCommSyncService.CARD_NONE),
                new FetchedCommItem("boss", "job-heal-leg:b-leg", "job-heal-leg", "示例乙司", "运维岗B", "9-12K",
                        "李HR", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复",
                        0, "可以线上面试，先发份简历", true, t1, "13:53",
                        "https://www.zhipin.com/job_detail/job-heal-leg.html", "BOSS_FRIEND_LIST",
                        PlatformCommSyncService.CARD_RESUME_REQUEST),
                new FetchedCommItem("boss", "job-heal-unk:b-unk", "job-heal-unk", "示例丙司", "运维岗C", "10-14K",
                        "王HR", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复",
                        0, "可以线上面试", true, t1, "13:53",
                        "https://www.zhipin.com/job_detail/job-heal-unk.html", "BOSS_FRIEND_LIST",
                        PlatformCommSyncService.CARD_NONE),
                new FetchedCommItem("boss", "job-heal-rnd:b-rnd", "job-heal-rnd", "示例丁司", "运维岗D", "11-15K",
                        "周HR", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复",
                        0, "需要现场面试", true, t1, "13:53",
                        "https://www.zhipin.com/job_detail/job-heal-rnd.html", "BOSS_FRIEND_LIST",
                        PlatformCommSyncService.CARD_NONE)
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "auth-ok", 0, healedBatch, true),
                t1.plusMinutes(10));

        assertEquals(ApplicationTrackerService.STAGE_REPLIED,
                h.trackerService.getTrackerByJobKey("boss", "job-heal-auto:b-auto").getStage(),
                "确认由自动同步误推的已约面应随权威纠偏回正为已沟通");
        assertEquals(ApplicationTrackerService.STAGE_REPLIED,
                h.trackerService.getTrackerByJobKey("boss", "job-heal-leg:b-leg").getStage(),
                "旧版存量自动同步记录（source 为空且时间戳与误标快照一致）应安全纠偏为已沟通");
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED,
                h.trackerService.getTrackerByJobKey("boss", "job-heal-unk:b-unk").getStage(),
                "来源无法确认的历史记录应保留不动，避免误伤人工标记的真实面试");
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED,
                h.trackerService.getTrackerByJobKey("boss", "job-heal-rnd:b-rnd").getStage(),
                "已填写面试轮次的记录绝不可被自动纠偏回退");
    }

    @Test
    void bossNonAuthoritativeSyncProtectsInterviewInviteFromNormalHrReplyAndOutOfOrderCard(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        LocalDateTime t1 = LocalDateTime.of(2026, 12, 21, 14, 0);

        FetchedCommItem realInvite = new FetchedCommItem(
                "boss", "job-p2:b-p2", "job-p2", "示例保护公司", "后端开发", "15-20K",
                "陈女士", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "向您发起了面试邀请", true, t1, "14:00",
                "https://www.zhipin.com/job_detail/job-p2.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(realInvite), true),
                t1.plusMinutes(1));
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());

        // P2-1：labelId=4 获取失败（authoritativeInterviewSet=false），HR 发了普通后续回复 -> 不得降级既有面试邀约
        FetchedCommItem followUpReply = new FetchedCommItem(
                "boss", "job-p2:b-p2", "job-p2", "示例保护公司", "后端开发", "15-20K",
                "陈女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复",
                0, "请问明天下午两点方便吗", true, t1.plusMinutes(10), "14:10",
                "https://www.zhipin.com/job_detail/job-p2.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_NONE
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "no-auth", 0, List.of(followUpReply), false),
                t1.plusMinutes(11));
        var afterNonAuth = h.syncService.loadSnapshotFeed("boss", "ALL").items().get(0);
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, afterNonAuth.getCommStatus());
        assertEquals(PlatformCommSyncService.CARD_INTERVIEW_CARD, afterNonAuth.getCardType());
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());

        // P2-3：乱序更早的消息（携带索要简历卡片）即使在 authoritativeInterviewSet=true 时也不得覆盖更新的面试卡片
        FetchedCommItem olderResumeReq = new FetchedCommItem(
                "boss", "job-p2:b-p2", "job-p2", "示例保护公司", "后端开发", "15-20K",
                "陈女士", "HR", PlatformCommSyncService.COMM_REPLIED, "HR已回复",
                0, "想要一份您的简历", true, t1.minusMinutes(30), "13:30",
                "https://www.zhipin.com/job_detail/job-p2.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_RESUME_REQUEST
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "auth-old", 0, List.of(olderResumeReq), true),
                t1.plusMinutes(12));
        var afterOlder = h.syncService.loadSnapshotFeed("boss", "ALL").items().get(0);
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, afterOlder.getCommStatus());
        assertEquals(PlatformCommSyncService.CARD_INTERVIEW_CARD, afterOlder.getCardType(),
                "乱序旧消息绝不可把较新的面试卡片覆盖为旧的索要简历卡片");
        assertEquals("请问明天下午两点方便吗", afterOlder.getLastMessagePreview());
    }

    @Test
    void bossCollectInterviewIdsValidatesCompletenessAndCleansLegacyOutgoingResumeTag(@TempDir Path tempDir) throws Exception {
        // P2-2：不完整或缺少有效 ID 的 labelId=4 响应不可判定为权威完整集合
        Set<String> sink1 = new HashSet<>();
        assertFalse(PlaywrightPlatformCommFetcher.collectBossInterviewIds(
                """
                {"code":0,"zpData":{"hasMore":true,"friendList":[{"encryptJobId":"j1","encryptBossId":"b1"}]}}
                """, sink1));
        assertTrue(sink1.contains("j1:b1"), "未截断部分的有效面试 ID 仍应提取");

        Set<String> sink2 = new HashSet<>();
        assertFalse(PlaywrightPlatformCommFetcher.collectBossInterviewIds(
                """
                {"code":0,"zpData":{"hasMore":false,"totalCount":3,"friendList":[{"encryptJobId":"j1","encryptBossId":"b1"}]}}
                """, sink2));

        Set<String> sink3 = new HashSet<>();
        assertFalse(PlaywrightPlatformCommFetcher.collectBossInterviewIds(
                """
                {"code":0,"zpData":{"hasMore":false,"friendList":[{"encryptJobId":"j1"}]}}
                """, sink3));
        assertTrue(sink3.isEmpty());

        Set<String> sink4 = new HashSet<>();
        assertTrue(PlaywrightPlatformCommFetcher.collectBossInterviewIds(
                """
                {"code":0,"zpData":{"hasMore":false,"totalCount":1,"friendList":[{"encryptJobId":"j1","encryptBossId":"b1"}]}}
                """, sink4));
        assertEquals(Set.of("j1:b1"), sink4);

        Set<String> sinkEmpty = new HashSet<>();
        assertTrue(PlaywrightPlatformCommFetcher.collectBossInterviewIds(
                """
                {"code":0,"zpData":{"hasMore":false,"totalCount":0,"friendList":[]}}
                """, sinkEmpty));

        // 截图 6 回归：求职者自己发出的“方便的话我发份简历给你看看？”绝不标索要简历，历史存量误标在读取时也自动清洗
        TestHarness h = createHarness(tempDir);
        LocalDateTime t1 = LocalDateTime.of(2026, 12, 21, 15, 0);
        FetchedCommItem userGreeting = new FetchedCommItem(
                "boss", "job-out:b-out", "job-out", "示例测试公司", "测试岗", "9-11K",
                "沈女士", "人事", PlatformCommSyncService.COMM_APPLIED, "已投递",
                0, "你好，方便的话我发份简历给你看看？", false, t1, "15:00",
                "https://www.zhipin.com/job_detail/job-out.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_RESUME_REQUEST
        );
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(userGreeting), true),
                t1.plusMinutes(1));
        var dto1 = h.syncService.loadSnapshotFeed("boss", "ALL").items().get(0);
        assertEquals(PlatformCommSyncService.CARD_NONE, dto1.getCardType());

        // 即使历史库里已经存了 card_type = RESUME_REQUEST 且 last_message_from_hr = 0，读取 DTO 时也清洗为 NONE
        try (Connection conn = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:" + tempDir.resolve("comm-sync-test.db").toAbsolutePath().toString().replace('\\', '/'));
             Statement st = conn.createStatement()) {
            st.executeUpdate("UPDATE platform_comm_snapshot SET card_type = 'RESUME_REQUEST' WHERE external_thread_key = 'job-out:b-out'");
        }
        var dto2 = h.syncService.loadSnapshotFeed("boss", "ALL").items().get(0);
        assertEquals(PlatformCommSyncService.CARD_NONE, dto2.getCardType(),
                "存量求职者发出的打招呼语在读取视图时也不得继续误标索要简历");
    }

    @Test
    void multiRoundInterviewAlertsAndOrdinaryBossRepliesBehaveAccurately(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity job = sampleJob(901L, "boss", "job-multi-iv", "示例多轮科技", "运维开发", "14-20K");
        job.setEncryptUserId("boss-m1");
        h.registerPlatformJobs("boss", job);

        // 1. HR 发出一面正式 type=8 面试邀请卡片（此时 Boss labelId=4 含该会话）
        String round1Json = """
                {"code":0,"zpData":{"friendList":[{
                  "encryptJobId":"job-multi-iv","encryptBossId":"boss-m1","uid":9101,
                  "brandName":"示例多轮科技","jobName":"运维开发","name":"林女士","unreadMsgCount":0,
                  "lastMessageInfo":{"fromId":9101,"type":8,"showText":"向您发起了面试邀请","msgTime":1797645600000}
                }]}}
                """;
        var round1Items = PlaywrightPlatformCommFetcher.parseBossFriendListJson(round1Json, Set.of("job-multi-iv:boss-m1"));
        assertEquals(PlatformCommSyncService.EVIDENCE_STRUCTURED_CARD, round1Items.get(0).interviewEvidence());
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "r1", 0, round1Items, true),
                LocalDateTime.of(2026, 12, 19, 10, 5));
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());

        // 2. 用户登记一面时间（2026-12-20 14:00）-> 一面邀请提醒归 0
        var scheduled1 = h.trackerService.upsertJobTracker("boss", job.getId(),
                null, "一面技术面", "2026-12-20 14:00", null, null, false, null, false);
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED, scheduled1.getStage());
        assertFalse(scheduled1.isManualStageLocked());
        assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

        // 3. P2-1：Boss 常驻 labelId=4 下，HR 回复普通文字「好的，谢谢」（type=1 -> OFFICIAL_LABEL）-> 绝不误重亮红点
        String ordinaryReplyJson = """
                {"code":0,"zpData":{"friendList":[{
                  "encryptJobId":"job-multi-iv","encryptBossId":"boss-m1","uid":9101,
                  "brandName":"示例多轮科技","jobName":"运维开发","name":"林女士","unreadMsgCount":0,
                  "lastMessageInfo":{"fromId":9101,"type":1,"showText":"好的，谢谢","msgTime":1797660000000}
                }]}}
                """;
        var ordinaryItems = PlaywrightPlatformCommFetcher.parseBossFriendListJson(ordinaryReplyJson, Set.of("job-multi-iv:boss-m1"));
        assertEquals(PlatformCommSyncService.EVIDENCE_OFFICIAL_LABEL, ordinaryItems.get(0).interviewEvidence());
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "reply", 0, ordinaryItems, true),
                LocalDateTime.of(2026, 12, 19, 14, 5));
        assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                "Boss 常驻面试标签下 HR 的普通客套回复不得反复重亮已确认的面试提醒");

        // 4. P1-1：一面时间已过，HR 发出正式二面 type=8 面试卡片 -> 必须重新触发提醒（提醒 = 1）
        String round2Json = """
                {"code":0,"zpData":{"friendList":[{
                  "encryptJobId":"job-multi-iv","encryptBossId":"boss-m1","uid":9101,
                  "brandName":"示例多轮科技","jobName":"运维开发","name":"林女士","unreadMsgCount":0,
                  "lastMessageInfo":{"fromId":9101,"type":8,"showText":"向您发起了二面复试面试邀请","msgTime":1797818400000}
                }]}}
                """;
        var round2Items = PlaywrightPlatformCommFetcher.parseBossFriendListJson(round2Json, Set.of("job-multi-iv:boss-m1"));
        assertEquals(PlatformCommSyncService.EVIDENCE_STRUCTURED_CARD, round2Items.get(0).interviewEvidence());
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "r2", 0, round2Items, true),
                LocalDateTime.of(2026, 12, 21, 10, 5));
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                "一面已登记排期并结束后，HR 新发二面正式卡片必须重新触发提醒");

        // 5. 用户登记二面排期时间 -> 提醒再次归 0；切到终态 OFFER 后即使再来新卡片也不再提醒
        h.trackerService.upsertJobTracker("boss", job.getId(),
                null, "二面复试", "2026-12-22 15:00", null, null, false, null, false);
        assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

        h.trackerService.upsertJobTracker("boss", job.getId(),
                ApplicationTrackerService.STAGE_OFFER, null, null, null, null);
        String round3Json = """
                {"code":0,"zpData":{"friendList":[{
                  "encryptJobId":"job-multi-iv","encryptBossId":"boss-m1","uid":9101,
                  "brandName":"示例多轮科技","jobName":"运维开发","name":"林女士","unreadMsgCount":0,
                  "lastMessageInfo":{"fromId":9101,"type":8,"showText":"向您发起了终面邀请","msgTime":1797904800000}
                }]}}
                """;
        var round3Items = PlaywrightPlatformCommFetcher.parseBossFriendListJson(round3Json, Set.of("job-multi-iv:boss-m1"));
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "r3", 0, round3Items, true),
                LocalDateTime.of(2026, 12, 22, 10, 5));
        assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                "已进入终态（Offer/拒绝/放弃）的岗位不再触发面试提醒");
    }

    @Test
    void structuredBossCardIsNeverDowngradedWhenLabelSetIsEmptyAndLiepinLegacyFalseHeals(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity bossJob = sampleJob(902L, "boss", "job-card-guard", "示例保护甲司", "系统运维", "12-18K");
        bossJob.setEncryptUserId("boss-cg");
        BossJobDataEntity lpJob = sampleJob(903L, "liepin", "lp-legacy-1", "示例猎企乙司", "平台运维", "15-22K");
        h.registerPlatformJobs("boss", bossJob);
        h.registerPlatformJobs("liepin", lpJob);

        // P1-2：HR 发出 type=8 正式面试卡片，此时 Boss 官方 labelId=4 标签集合返回为空
        String cardJson = """
                {"code":0,"zpData":{"friendList":[{
                  "encryptJobId":"job-card-guard","encryptBossId":"boss-cg","uid":9201,
                  "brandName":"示例保护甲司","jobName":"系统运维","name":"陈女士","unreadMsgCount":0,
                  "lastMessageInfo":{"fromId":9201,"type":8,"showText":"向您发起了面试邀请","msgTime":1797832800000}
                }]}}
                """;
        var cardItems = PlaywrightPlatformCommFetcher.parseBossFriendListJson(cardJson, Set.of());
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "card", 0, cardItems, true),
                LocalDateTime.of(2026, 12, 21, 14, 1));
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED,
                h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(bossJob)).getStage());
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());

        // 求职者回复「好的，我会准时参加」，且 labelId=4 标签集合仍返回为空 -> 绝不得把真实面试降级为已打招呼
        String userReplyJson = """
                {"code":0,"zpData":{"friendList":[{
                  "encryptJobId":"job-card-guard","encryptBossId":"boss-cg","uid":9201,
                  "brandName":"示例保护甲司","jobName":"系统运维","name":"陈女士","unreadMsgCount":0,
                  "lastMessageInfo":{"fromId":88888,"type":1,"showText":"好的，我会准时参加","msgTime":1797833400000}
                }]}}
                """;
        var userReplyItems = PlaywrightPlatformCommFetcher.parseBossFriendListJson(userReplyJson, Set.of());
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "reply", 0, userReplyItems, true),
                LocalDateTime.of(2026, 12, 21, 14, 11));
        var bossSnap = h.syncService.loadSnapshotFeed("boss", "ALL").items().get(0);
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, bossSnap.getCommStatus(),
                "已获 type=8 正式面试卡片证实的记录，不得仅因用户回了一句普通话且 labelId=4 为空就被自愈降级");
        assertEquals(PlatformCommSyncService.CARD_INTERVIEW_CARD, bossSnap.getCardType());
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED,
                h.trackerService.getTrackerByJobKey("boss", BossService.buildBossJobKey(bossJob)).getStage());
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());

        // P2-2：猎聘历史旧版纯文本误判（interview_evidence 为空）升级后经新解析返回 REPLIED/NONE 时原地自愈
        LocalDateTime lpTime = LocalDateTime.of(2026, 12, 21, 15, 0);
        FetchedCommItem legacyLiepinFalse = new FetchedCommItem(
                "liepin", "im_lp:lp-legacy-1", "lp-legacy-1", "示例猎企乙司", "平台运维", "15-22K",
                "赵顾问", "猎头", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "[面试邀请] 明天下午两点", true, lpTime, "15:00",
                "https://www.liepin.com/job/lp-legacy-1.shtml", "LIEPIN_IM",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        );
        h.syncService.ingestPlatformBatch("liepin",
                new FetchedCommBatch("liepin", PlatformCommFetcher.STATUS_SUCCESS, "legacy-lp", 0, List.of(legacyLiepinFalse), false),
                lpTime.plusMinutes(1));
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED,
                h.trackerService.getTrackerByJobKey("liepin", BossService.buildBossJobKey(lpJob)).getStage());

        long lpEpochMs = lpTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        String lpNextJson = """
                {"flag":1,"data":{"list":[
                  {"jobId":"lp-legacy-1","imId":"im_lp","compName":"示例猎企乙司","jobTitle":"平台运维","recruiterName":"赵顾问","unreadCount":0,"fromRecruiter":true,"lastMsg":"[面试邀请] 明天下午两点","lastMsgTime":%d}
                ]}}
                """.formatted(lpEpochMs);
        var lpNextItems = PlaywrightPlatformCommFetcher.parseLiepinSuperchatJson(lpNextJson);
        h.syncService.ingestPlatformBatch("liepin",
                new FetchedCommBatch("liepin", PlatformCommFetcher.STATUS_SUCCESS, "fixed-lp", 0, lpNextItems, false),
                lpTime.plusMinutes(10));
        var lpSnap = h.syncService.loadSnapshotFeed("liepin", "ALL").items().get(0);
        assertEquals(PlatformCommSyncService.COMM_REPLIED, lpSnap.getCommStatus(),
                "无结构化证据的猎聘历史纯文本误判记录应原地自愈为 HR已回复");
        assertEquals(PlatformCommSyncService.CARD_NONE, lpSnap.getCardType());
        assertEquals(ApplicationTrackerService.STAGE_REPLIED,
                h.trackerService.getTrackerByJobKey("liepin", BossService.buildBossJobKey(lpJob)).getStage());
    }

    @Test
    void fieldLevelNoteSaveOnUntrackedOrSyncedJobNeverRevertsStageOrClearsSchedule(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        BossJobDataEntity jobNew = sampleJob(904L, "boss", "job-note-new", "示例笔记甲司", "运维岗", "10-14K");
        jobNew.setEncryptUserId("b-nn");
        BossJobDataEntity jobRace = sampleJob(905L, "boss", "job-note-race2", "示例笔记乙司", "SRE", "16-22K");
        jobRace.setEncryptUserId("b-nr2");
        h.registerPlatformJobs("boss", jobNew, jobRace);

        // 1. 确实未建轨时，前端仅发 userNotes（不传 stage）-> 后端在事务内默认建轨 APPLIED 且不锁
        var createdFromNotes = h.trackerService.upsertJobTracker("boss", jobNew.getId(),
                null, null, null, null, "首次补充个人笔记", true, null, false);
        assertEquals(ApplicationTrackerService.STAGE_APPLIED, createdFromNotes.getStage());
        assertFalse(createdFromNotes.isManualStageLocked());
        assertEquals("首次补充个人笔记", createdFromNotes.getUserNotes());

        // 2. P1-3：打开尚未建轨的详情 -> 期间后台同步推进为 INTERVIEW_SCHEDULED 且另一入口已填排期 -> 旧页仅发变动字段 userNotes（不传 stage 和排期）
        LocalDateTime t1 = LocalDateTime.of(2026, 12, 21, 16, 0);
        FetchedCommItem invite = new FetchedCommItem(
                "boss", "job-note-race2:b-nr2", "job-note-race2", "示例笔记乙司", "SRE", "16-22K",
                "周女士", "HR", PlatformCommSyncService.COMM_INTERVIEW_INVITED, "邀面试",
                0, "向您发起了面试邀请", true, t1, "16:00",
                "https://www.zhipin.com/job_detail/job-note-race2.html", "BOSS_FRIEND_LIST",
                PlatformCommSyncService.CARD_INTERVIEW_CARD
        ).withInterviewEvidence(PlatformCommSyncService.EVIDENCE_STRUCTURED_CARD);
        h.syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of(invite), true),
                t1.plusMinutes(1));
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());

        // 旧页未感知后台建轨，点击保存笔记仅提交 userNotes（不传 stage，其他未编辑字段为 null）
        var savedNoRevert = h.trackerService.upsertJobTracker("boss", jobRace.getId(),
                null, null, null, null, "记录沟通要点", true, null, false);
        assertEquals(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED, savedNoRevert.getStage(),
                "首次保存笔记不传 stage，绝不得将后台刚建的已约面回退成已打招呼");
        assertFalse(savedNoRevert.isManualStageLocked());
        assertEquals("记录沟通要点", savedNoRevert.getUserNotes());
        assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                "仅保存个人笔记不得误消面试邀请提醒");

        // 另一入口补充了排期后，旧页再仅修改 salaryNotes（其他字段传 null）-> 不得清空既有排期与笔记
        h.trackerService.upsertJobTracker("boss", jobRace.getId(),
                null, "一面技术面", "2026-12-23 10:00", null, null, false, null, false);
        var savedSalaryOnly = h.trackerService.upsertJobTracker("boss", jobRace.getId(),
                null, null, null, "预算 20K*14", null, false, null, false);
        assertEquals("一面技术面", savedSalaryOnly.getInterviewRound());
        assertEquals("2026-12-23 10:00", savedSalaryOnly.getNextActionAt());
        assertEquals("记录沟通要点", savedSalaryOnly.getUserNotes());
        assertEquals("预算 20K*14", savedSalaryOnly.getSalaryNotes());
    }

    @Test
    void zhilianMergedInterviewAndChatMatrixDetectsRound2WithoutFalseRetrigger(@TempDir Path tempDir) throws Exception {
        String jobNum = "CC100000099J00000000999";
        String ivRound1Json = """
                {"code":200,"data":{"list":[{
                  "interviewId":"iv-r1","jobNumber":"CC100000099J00000000999",
                  "companyName":"示例智联科技","jobName":"运维工程师","hrName":"张HR",
                  "interviewTime":"2026-12-20 14:00","interviewAddress":"高新区A座",
                  "updateTime":"2026-12-19 10:00:00"
                }]}}
                """;
        String ivRound2Json = """
                {"code":200,"data":{"list":[{
                  "interviewId":"iv-r2","jobNumber":"CC100000099J00000000999",
                  "companyName":"示例智联科技","jobName":"运维工程师","hrName":"张HR",
                  "interviewTime":"2026-12-23 10:00","interviewAddress":"高新区A座",
                  "updateTime":"2026-12-21 10:00:00"
                }]}}
                """;
        String talkHrOrdinaryJson = """
                {"code":200,"data":{"list":[{
                  "jobNumber":"CC100000099J00000000999","companyName":"示例智联科技","jobName":"运维工程师",
                  "hrName":"张HR","unreadCount":0,"lastSenderRole":"HR","showInterviewInviteStatus":true,
                  "lastMsg":"好的，谢谢","lastMsgTime":"2026-12-21 10:05:00"
                }]}}
                """;
        String talkUserOrdinaryJson = """
                {"code":200,"data":{"list":[{
                  "jobNumber":"CC100000099J00000000999","companyName":"示例智联科技","jobName":"运维工程师",
                  "hrName":"张HR","unreadCount":0,"lastSenderRole":"USER","showInterviewInviteStatus":true,
                  "lastMsg":"好的，谢谢","lastMsgTime":"2026-12-21 10:05:00"
                }]}}
                """;

        // 4 组完整矩阵（独立隔离库）：一面已登记排期后，测试 面试列表 x 聊天列表 的 4 种组合
        // Case 1：旧一面邀请 + HR 普通回复「好的，谢谢」 -> 预期 0
        {
            Path c1 = java.nio.file.Files.createDirectories(tempDir.resolve("case1"));
            TestHarness h = createHarness(c1);
            BossJobDataEntity job = sampleJob(951L, "zhilian", jobNum, "示例智联科技", "运维工程师", "12-16K");
            h.registerPlatformJobs("zhilian", job);
            var r1 = PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(ivRound1Json);
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "r1", 0, r1, false),
                    LocalDateTime.of(2026, 12, 19, 10, 5));
            assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());
            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "一面", "2026-12-20 14:00", null, null, false, null, false);
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

            var merged = PlaywrightPlatformCommFetcher.mergeZhilianSourcesForTest(
                    List.of(),
                    PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(talkHrOrdinaryJson),
                    PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(ivRound1Json));
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "m1", 0, merged, false),
                    LocalDateTime.of(2026, 12, 21, 10, 10));
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                    "旧一面 + HR 普通回复绝不得误亮提醒");

            // P2-1：仅靠智联常驻 showInterviewInviteStatus=true 且 HR 普通回复，也不得误重亮
            var talkOnly = PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(talkHrOrdinaryJson);
            assertEquals(PlatformCommSyncService.EVIDENCE_OFFICIAL_LABEL, talkOnly.get(0).interviewEvidence());
            assertNull(talkOnly.get(0).interviewEventKey());
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "t1", 0, talkOnly, false),
                    LocalDateTime.of(2026, 12, 21, 10, 15));
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                    "智联常驻 showInterviewInviteStatus 下 HR 普通回复不得重亮旧提醒");
        }

        // Case 2：旧一面邀请 + 求职者普通回复「好的，谢谢」 -> 预期 0
        {
            Path c2 = java.nio.file.Files.createDirectories(tempDir.resolve("case2"));
            TestHarness h = createHarness(c2);
            BossJobDataEntity job = sampleJob(952L, "zhilian", jobNum, "示例智联科技", "运维工程师", "12-16K");
            h.registerPlatformJobs("zhilian", job);
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "r1", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(ivRound1Json), false),
                    LocalDateTime.of(2026, 12, 19, 10, 5));
            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "一面", "2026-12-20 14:00", null, null, false, null, false);

            var merged = PlaywrightPlatformCommFetcher.mergeZhilianSourcesForTest(
                    List.of(),
                    PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(talkUserOrdinaryJson),
                    PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(ivRound1Json));
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "m2", 0, merged, false),
                    LocalDateTime.of(2026, 12, 21, 10, 10));
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());
        }

        // Case 3：新二面邀请 + HR 普通回复「好的，谢谢」 -> 预期 1
        {
            Path c3 = java.nio.file.Files.createDirectories(tempDir.resolve("case3"));
            TestHarness h = createHarness(c3);
            BossJobDataEntity job = sampleJob(953L, "zhilian", jobNum, "示例智联科技", "运维工程师", "12-16K");
            h.registerPlatformJobs("zhilian", job);
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "r1", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(ivRound1Json), false),
                    LocalDateTime.of(2026, 12, 19, 10, 5));
            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "一面", "2026-12-20 14:00", null, null, false, null, false);

            var merged = PlaywrightPlatformCommFetcher.mergeZhilianSourcesForTest(
                    List.of(),
                    PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(talkHrOrdinaryJson),
                    PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(ivRound2Json));
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "m3", 0, merged, false),
                    LocalDateTime.of(2026, 12, 21, 10, 10));
            assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());
        }

        // Case 4（关键）：新二面邀请 + 求职者普通回复「好的，谢谢」（更晚于面试更新时间） -> 预期 1；重复同步与单独同步二面均保持 1
        {
            Path c4 = java.nio.file.Files.createDirectories(tempDir.resolve("case4"));
            TestHarness h = createHarness(c4);
            BossJobDataEntity job = sampleJob(954L, "zhilian", jobNum, "示例智联科技", "运维工程师", "12-16K");
            h.registerPlatformJobs("zhilian", job);
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "r1", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(ivRound1Json), false),
                    LocalDateTime.of(2026, 12, 19, 10, 5));
            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "一面", "2026-12-20 14:00", null, null, false, null, false);
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

            var merged = PlaywrightPlatformCommFetcher.mergeZhilianSourcesForTest(
                    List.of(),
                    PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(talkUserOrdinaryJson),
                    PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(ivRound2Json));
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "m4", 0, merged, false),
                    LocalDateTime.of(2026, 12, 21, 10, 10));
            assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                    "新二面 + 求职者紧接着回复普通消息，绝不得漏报二面提醒");

            // 重复同步相同合并数据，提醒仍为 1
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "m4-dup", 0, merged, false),
                    LocalDateTime.of(2026, 12, 21, 10, 20));
            assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());

            // 单独重新同步二面邀请（面试更新时间早于已有聊天时间），提醒仍为 1；登记二面排期后归 0
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "iv-only", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(ivRound2Json), false),
                    LocalDateTime.of(2026, 12, 21, 10, 25));
            assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());

            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "二面", "2026-12-23 10:00", null, null, false, null, false);
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());
        }
    }

    @Test
    void legacyDatabaseUpgradeBackfillsAckedScheduledInterviewsIdempotently(@TempDir Path tempDir) throws Exception {
        // P2-2：真实模拟缺少 invite_acked / interview_evidence / interview_event_key / interview_event_at 的旧版 SQLite 数据库
        Path dbFile = tempDir.resolve("legacy-v126.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile.toAbsolutePath().toString().replace('\\', '/'));
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate("""
                    CREATE TABLE job_application_tracker (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        platform TEXT NOT NULL,
                        job_key TEXT NOT NULL,
                        source_row_id INTEGER,
                        company_name TEXT,
                        job_name TEXT,
                        stage TEXT NOT NULL,
                        interview_round TEXT,
                        next_action_at TEXT,
                        salary_notes TEXT,
                        user_notes TEXT,
                        applied_at TEXT NOT NULL,
                        stage_updated_at TEXT NOT NULL,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL,
                        removed_at TEXT
                    )
                    """);
            st.executeUpdate("""
                    CREATE TABLE platform_comm_snapshot (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        platform TEXT NOT NULL,
                        external_thread_key TEXT NOT NULL,
                        external_job_key TEXT,
                        matched_job_key TEXT,
                        matched_source_row_id INTEGER,
                        company_name TEXT,
                        job_name TEXT,
                        salary_text TEXT,
                        hr_name TEXT,
                        hr_title TEXT,
                        comm_status TEXT NOT NULL,
                        comm_status_label TEXT,
                        unread_count INTEGER NOT NULL DEFAULT 0,
                        last_message_preview TEXT,
                        last_message_from_hr INTEGER NOT NULL DEFAULT 0,
                        last_activity_at TEXT,
                        last_activity_label TEXT,
                        external_url TEXT,
                        claim_status TEXT NOT NULL DEFAULT 'PENDING',
                        raw_source TEXT,
                        card_type TEXT NOT NULL DEFAULT 'NONE',
                        followup_state TEXT NOT NULL DEFAULT 'NONE',
                        manual_followup_locked INTEGER NOT NULL DEFAULT 0,
                        last_synced_at TEXT NOT NULL,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )
                    """);
            // 插入一条旧版已完成一面排期（2026-12-20 14:00）的 Boss 面试记录 + 一条未填排期的待确认记录
            st.executeUpdate("""
                    INSERT INTO job_application_tracker
                    (platform, job_key, source_row_id, company_name, job_name, stage, interview_round, next_action_at, applied_at, stage_updated_at, created_at, updated_at)
                    VALUES
                    ('boss', 'job-leg-ack:b-la', 961, '示例旧库甲司', '运维岗', 'INTERVIEW_SCHEDULED', '一面', '2026-12-20 14:00', '2026-12-19 09:00:00', '2026-12-19 10:00:00', '2026-12-19 09:00:00', '2026-12-19 10:00:00'),
                    ('boss', 'job-leg-unack:b-lu', 962, '示例旧库乙司', '开发岗', 'INTERVIEW_SCHEDULED', NULL, NULL, '2026-12-19 09:00:00', '2026-12-19 10:00:00', '2026-12-19 09:00:00', '2026-12-19 10:00:00')
                    """);
            st.executeUpdate("""
                    INSERT INTO platform_comm_snapshot
                    (platform, external_thread_key, external_job_key, matched_job_key, matched_source_row_id, company_name, job_name,
                     comm_status, comm_status_label, unread_count, last_message_preview, last_message_from_hr, last_activity_at,
                     claim_status, raw_source, card_type, last_synced_at, created_at, updated_at)
                    VALUES
                    ('boss', 'job-leg-ack:b-la', 'job-leg-ack', 'job-leg-ack:b-la', 961, '示例旧库甲司', '运维岗',
                     'INTERVIEW_INVITED', '邀面试', 0, '向您发起了面试邀请', 1, '2026-12-19 10:00:00',
                     'AUTO_LINKED', 'BOSS_FRIEND_LIST', 'INTERVIEW_CARD', '2026-12-19 10:05:00', '2026-12-19 10:05:00', '2026-12-19 10:05:00'),
                    ('boss', 'job-leg-unack:b-lu', 'job-leg-unack', 'job-leg-unack:b-lu', 962, '示例旧库乙司', '开发岗',
                     'INTERVIEW_INVITED', '邀面试', 0, '向您发起了面试邀请', 1, '2026-12-19 10:00:00',
                     'AUTO_LINKED', 'BOSS_FRIEND_LIST', 'INTERVIEW_CARD', '2026-12-19 10:05:00', '2026-12-19 10:05:00', '2026-12-19 10:05:00')
                    """);
        }

        // 连续执行两次真实迁移（验证幂等）
        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();
        initializer.ensureSchema();

        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setEnvironment(new Environment("legacy-mig", new SpringManagedTransactionFactory(), ds));
        config.addMapper(JobApplicationTrackerMapper.class);
        config.addMapper(JobEvaluationMapper.class);
        config.addMapper(PlatformCommSnapshotMapper.class);
        config.addMapper(PlatformCommSyncStateMapper.class);
        SqlSessionTemplate sql = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));

        JobApplicationTrackerMapper trackerMapper = sql.getMapper(JobApplicationTrackerMapper.class);
        JobEvaluationMapper evalMapper = sql.getMapper(JobEvaluationMapper.class);
        PlatformCommSnapshotMapper snapMapper = sql.getMapper(PlatformCommSnapshotMapper.class);
        PlatformCommSyncStateMapper stateMapper = sql.getMapper(PlatformCommSyncStateMapper.class);

        BossService bossService = mock(BossService.class);
        BossJobDataEntity jobAck = sampleJob(961L, "boss", "job-leg-ack", "示例旧库甲司", "运维岗", "10-14K");
        jobAck.setEncryptUserId("b-la");
        BossJobDataEntity jobUnack = sampleJob(962L, "boss", "job-leg-unack", "示例旧库乙司", "开发岗", "12-16K");
        jobUnack.setEncryptUserId("b-lu");

        ApplicationTrackerService trackerService = new ApplicationTrackerService(trackerMapper, bossService, evalMapper);
        PlatformCommSyncService syncService = new PlatformCommSyncService(snapMapper, stateMapper, trackerService, bossService);
        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn("boss");
        CanonicalJob cjAck = CanonicalJob.fromBossEntity(jobAck);
        CanonicalJob cjUnack = CanonicalJob.fromBossEntity(jobUnack);
        when(bossAdapter.listAllJobs()).thenReturn(List.of(cjAck, cjUnack));
        when(bossAdapter.getJobById(961L)).thenReturn(cjAck);
        when(bossAdapter.getJobById(962L)).thenReturn(cjUnack);
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(bossAdapter));
        trackerService.setAdapterRegistry(registry);
        syncService.setAdapterRegistry(registry);
        var tx = new DataSourceTransactionManager(ds);
        ReflectionTestUtils.setField(trackerService, "transactionManager", tx);
        ReflectionTestUtils.setField(syncService, "transactionManager", tx);

        // 迁移后：已填排期的甲司自动回填 invite_acked=1（不提醒），未填排期的乙司保持提醒 1
        assertEquals(1, syncService.getBadgeSummary().getInterviewInviteCount());

        // 一面时间（12-20 14:00）过去后，甲司在官方标签仍在时收到 HR 普通回复 -> 绝不重新亮起（总提醒仍只有乙司的 1）
        String hrOrdinaryAfterPast = """
                {"code":0,"zpData":{"friendList":[{
                  "encryptJobId":"job-leg-ack","encryptBossId":"b-la","uid":9601,
                  "brandName":"示例旧库甲司","jobName":"运维岗","name":"林HR","unreadMsgCount":0,
                  "lastMessageInfo":{"fromId":9601,"type":1,"showText":"好的，谢谢","msgTime":1797818400000}
                }]}}
                """;
        syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "hr-reply", 0,
                        PlaywrightPlatformCommFetcher.parseBossFriendListJson(hrOrdinaryAfterPast, Set.of("job-leg-ack:b-la")), true),
                LocalDateTime.of(2026, 12, 21, 10, 5));
        assertEquals(1, syncService.getBadgeSummary().getInterviewInviteCount(),
                "旧库升级后一面过期，HR 普通回复不得点亮已排期的旧一面提醒");

        // 求职者再回普通文字 -> 仍不得点亮甲司（总提醒仍只有乙司的 1）
        String userOrdinaryAfterPast = """
                {"code":0,"zpData":{"friendList":[{
                  "encryptJobId":"job-leg-ack","encryptBossId":"b-la","uid":9601,
                  "brandName":"示例旧库甲司","jobName":"运维岗","name":"林HR","unreadMsgCount":0,
                  "lastMessageInfo":{"fromId":88888,"type":1,"showText":"收到，感谢安排","msgTime":1797822000000}
                }]}}
                """;
        syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "u-reply", 0,
                        PlaywrightPlatformCommFetcher.parseBossFriendListJson(userOrdinaryAfterPast, Set.of("job-leg-ack:b-la")), true),
                LocalDateTime.of(2026, 12, 21, 11, 5));
        assertEquals(1, syncService.getBadgeSummary().getInterviewInviteCount(),
                "旧库升级后求职者再回复普通文字，也不得点亮已排期的旧一面提醒");

        // 但若 HR 发来真正的新二面 type=8 卡片 -> 甲司立刻重新触发提醒（总提醒变为 2）
        String round2Card = """
                {"code":0,"zpData":{"friendList":[{
                  "encryptJobId":"job-leg-ack","encryptBossId":"b-la","uid":9601,
                  "brandName":"示例旧库甲司","jobName":"运维岗","name":"林HR","unreadMsgCount":0,
                  "lastMessageInfo":{"fromId":9601,"type":8,"showText":"向您发起了二面复试邀请","msgTime":1797825600000}
                }]}}
                """;
        syncService.ingestPlatformBatch("boss",
                new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "r2-card", 0,
                        PlaywrightPlatformCommFetcher.parseBossFriendListJson(round2Card, Set.of("job-leg-ack:b-la")), true),
                LocalDateTime.of(2026, 12, 21, 12, 5));
        assertEquals(2, syncService.getBadgeSummary().getInterviewInviteCount(),
                "旧库升级后真正收到新二面正式卡片必须重新触发提醒");
    }

    @Test
    void extendedInterviewEventEdgeCasesCoverRescheduleMergeCrossSourceAndLegacyChatOrder(@TempDir Path tempDir) throws Exception {
        String jobNum = "CC100000100J00000001000";

        // 1. P1-1：智联聊天收到更新的二面结构化卡片（12-21 10:00），同时面试列表仍延迟返回旧一面（12-19 10:00）-> 合并后新卡片胜出
        {
            Path dir = java.nio.file.Files.createDirectories(tempDir.resolve("p1-1"));
            TestHarness h = createHarness(dir);
            BossJobDataEntity job = sampleJob(971L, "zhilian", jobNum, "示例边界甲司", "平台运维", "14-20K");
            h.registerPlatformJobs("zhilian", job);
            String oldIvJson = """
                    {"code":200,"data":{"list":[{
                      "interviewId":"iv-old-1","jobNumber":"CC100000100J00000001000",
                      "companyName":"示例边界甲司","jobName":"平台运维","hrName":"王HR",
                      "interviewTime":"2026-12-20 14:00","updateTime":"2026-12-19 10:00:00"
                    }]}}
                    """;
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "r1", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(oldIvJson), false),
                    LocalDateTime.of(2026, 12, 19, 10, 5));
            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "一面", "2026-12-20 14:00", null, null, false, null, false);
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

            String newCardTalkJson = """
                    {"code":200,"data":{"list":[{
                      "jobNumber":"CC100000100J00000001000","companyName":"示例边界甲司","jobName":"平台运维",
                      "hrName":"王HR","unreadCount":0,"lastSenderRole":"HR",
                      "lastSentencePreTitle":"[面试邀请]","lastMsg":"诚邀您参加二面复试",
                      "lastMsgTime":"2026-12-21 10:00:00"
                    }]}}
                    """;
            var merged = PlaywrightPlatformCommFetcher.mergeZhilianSourcesForTest(
                    List.of(),
                    PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(newCardTalkJson),
                    PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(oldIvJson));
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "m-new-card", 0, merged, false),
                    LocalDateTime.of(2026, 12, 21, 10, 5));
            assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                    "更新的二面聊天卡片不得被延迟未刷新的旧一面列表压过");

            // 重复同步相同混合数据，提醒仍为 1
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "m-dup", 0, merged, false),
                    LocalDateTime.of(2026, 12, 21, 10, 10));
            assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount());
        }

        // 2. P1-2：同一面试 ID 改期提前（11-10 -> 11-09 无 updateTime）及原缺 updateTime -> 新带 updateTime 改至 11-11
        {
            Path dir = java.nio.file.Files.createDirectories(tempDir.resolve("p1-2a"));
            TestHarness h = createHarness(dir);
            BossJobDataEntity job = sampleJob(972L, "zhilian", jobNum, "示例边界乙司", "系统运维", "12-16K");
            h.registerPlatformJobs("zhilian", job);
            String nov10NoUpdate = """
                    {"code":200,"data":{"list":[{
                      "interviewId":"iv-resched-1","jobNumber":"CC100000100J00000001000",
                      "companyName":"示例边界乙司","jobName":"系统运维","hrName":"李HR",
                      "interviewTime":"2026-11-10 14:00"
                    }]}}
                    """;
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "n10", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(nov10NoUpdate), false),
                    LocalDateTime.of(2026, 11, 8, 10, 0));
            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "一面", "2026-11-10 14:00", null, null, false, null, false);
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

            // 提前改期到 11 月 9 日（同样无 updateTime）
            String nov09Earlier = """
                    {"code":200,"data":{"list":[{
                      "interviewId":"iv-resched-1","jobNumber":"CC100000100J00000001000",
                      "companyName":"示例边界乙司","jobName":"系统运维","hrName":"李HR",
                      "interviewTime":"2026-11-09 14:00"
                    }]}}
                    """;
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "n09", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(nov09Earlier), false),
                    LocalDateTime.of(2026, 11, 8, 12, 0));
            assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                    "面试时间提前改期绝不可被误判为乱序旧通知而漏提醒");
        }
        {
            Path dir = java.nio.file.Files.createDirectories(tempDir.resolve("p1-2b"));
            TestHarness h = createHarness(dir);
            BossJobDataEntity job = sampleJob(973L, "zhilian", jobNum, "示例边界乙司", "系统运维", "12-16K");
            h.registerPlatformJobs("zhilian", job);
            String nov10NoUpdate = """
                    {"code":200,"data":{"list":[{
                      "interviewId":"iv-resched-2","jobNumber":"CC100000100J00000001000",
                      "companyName":"示例边界乙司","jobName":"系统运维","hrName":"李HR",
                      "interviewTime":"2026-11-10 14:00"
                    }]}}
                    """;
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "n10", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(nov10NoUpdate), false),
                    LocalDateTime.of(2026, 11, 8, 10, 0));
            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "一面", "2026-11-10 14:00", null, null, false, null, false);
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

            // 原无 updateTime，新记录带 updateTime（11-08 15:00，早于原举行时间 11-10）并改期至 11-11
            String nov11WithUpdate = """
                    {"code":200,"data":{"list":[{
                      "interviewId":"iv-resched-2","jobNumber":"CC100000100J00000001000",
                      "companyName":"示例边界乙司","jobName":"系统运维","hrName":"李HR",
                      "interviewTime":"2026-11-11 10:00","updateTime":"2026-11-08 15:00:00"
                    }]}}
                    """;
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "n11", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(nov11WithUpdate), false),
                    LocalDateTime.of(2026, 11, 8, 15, 5));
            assertEquals(1, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                    "原缺更新时间、新带更新时间改期时不得因与原举行时间比较而漏提醒");
        }

        // 3. P1-3：旧库迁移完成后，先同步一条更晚的普通聊天消息（12-21 10:05），再同步新二面列表（12-21 10:00）-> 冻结基准未被改写，二面照常提醒
        {
            Path dbFile = tempDir.resolve("p1-3-legacy.db");
            SQLiteDataSource ds = new SQLiteDataSource();
            ds.setUrl("jdbc:sqlite:" + dbFile.toAbsolutePath().toString().replace('\\', '/'));
            try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
                st.executeUpdate("""
                        CREATE TABLE job_application_tracker (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            platform TEXT NOT NULL, job_key TEXT NOT NULL, source_row_id INTEGER,
                            company_name TEXT, job_name TEXT, stage TEXT NOT NULL,
                            interview_round TEXT, next_action_at TEXT, salary_notes TEXT, user_notes TEXT,
                            applied_at TEXT NOT NULL, stage_updated_at TEXT NOT NULL,
                            created_at TEXT NOT NULL, updated_at TEXT NOT NULL, removed_at TEXT
                        )
                        """);
                st.executeUpdate("""
                        CREATE TABLE platform_comm_snapshot (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            platform TEXT NOT NULL, external_thread_key TEXT NOT NULL, external_job_key TEXT,
                            matched_job_key TEXT, matched_source_row_id INTEGER,
                            company_name TEXT, job_name TEXT, salary_text TEXT, hr_name TEXT, hr_title TEXT,
                            comm_status TEXT NOT NULL, comm_status_label TEXT, unread_count INTEGER NOT NULL DEFAULT 0,
                            last_message_preview TEXT, last_message_from_hr INTEGER NOT NULL DEFAULT 0,
                            last_activity_at TEXT, last_activity_label TEXT, external_url TEXT,
                            claim_status TEXT NOT NULL DEFAULT 'PENDING', raw_source TEXT,
                            card_type TEXT NOT NULL DEFAULT 'NONE', followup_state TEXT NOT NULL DEFAULT 'NONE',
                            manual_followup_locked INTEGER NOT NULL DEFAULT 0,
                            last_synced_at TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL
                        )
                        """);
                st.executeUpdate("""
                        INSERT INTO job_application_tracker
                        (platform, job_key, source_row_id, company_name, job_name, stage, interview_round, next_action_at, applied_at, stage_updated_at, created_at, updated_at)
                        VALUES ('zhilian', 'CC100000100J00000001000', 974, '示例旧库丙司', '运维', 'INTERVIEW_SCHEDULED', '一面', '2026-12-20 14:00',
                                '2026-12-19 09:00:00', '2026-12-19 10:00:00', '2026-12-19 09:00:00', '2026-12-19 10:00:00')
                        """);
                st.executeUpdate("""
                        INSERT INTO platform_comm_snapshot
                        (platform, external_thread_key, external_job_key, matched_job_key, matched_source_row_id, company_name, job_name,
                         comm_status, comm_status_label, unread_count, last_message_preview, last_message_from_hr, last_activity_at,
                         claim_status, raw_source, card_type, last_synced_at, created_at, updated_at)
                        VALUES ('zhilian', 'CC100000100J00000001000', 'CC100000100J00000001000', 'CC100000100J00000001000', 974, '示例旧库丙司', '运维',
                         'INTERVIEW_INVITED', '邀面试', 0, '面试邀请 · 时间：2026-12-20 14:00', 1, '2026-12-19 10:00:00',
                         'AUTO_LINKED', 'ZHILIAN_INTERVIEW', 'INTERVIEW_CARD', '2026-12-19 10:05:00', '2026-12-19 10:05:00', '2026-12-19 10:05:00')
                        """);
            }
            ScoringSchemaInitializer init = new ScoringSchemaInitializer(ds);
            init.ensureSchema();
            init.ensureSchema();

            MybatisConfiguration cfg = new MybatisConfiguration();
            cfg.setMapUnderscoreToCamelCase(true);
            cfg.setEnvironment(new Environment("p1-3", new SpringManagedTransactionFactory(), ds));
            cfg.addMapper(JobApplicationTrackerMapper.class);
            cfg.addMapper(JobEvaluationMapper.class);
            cfg.addMapper(PlatformCommSnapshotMapper.class);
            cfg.addMapper(PlatformCommSyncStateMapper.class);
            SqlSessionTemplate sql = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
            BossService bossService = mock(BossService.class);
            ApplicationTrackerService trackerService = new ApplicationTrackerService(
                    sql.getMapper(JobApplicationTrackerMapper.class), bossService, sql.getMapper(JobEvaluationMapper.class));
            PlatformCommSyncService syncService = new PlatformCommSyncService(
                    sql.getMapper(PlatformCommSnapshotMapper.class), sql.getMapper(PlatformCommSyncStateMapper.class), trackerService, bossService);
            BossJobDataEntity zlJob = sampleJob(974L, "zhilian", jobNum, "示例旧库丙司", "运维", "12-16K");
            PlatformJobAdapter zlAdapter = mock(PlatformJobAdapter.class);
            when(zlAdapter.platform()).thenReturn("zhilian");
            CanonicalJob cj = CanonicalJob.fromBossEntity(zlJob);
            cj.setPlatform("zhilian");
            when(zlAdapter.listAllJobs()).thenReturn(List.of(cj));
            when(zlAdapter.getJobById(974L)).thenReturn(cj);
            PlatformJobAdapterRegistry reg = new PlatformJobAdapterRegistry(List.of(zlAdapter));
            trackerService.setAdapterRegistry(reg);
            syncService.setAdapterRegistry(reg);
            var tx = new DataSourceTransactionManager(ds);
            ReflectionTestUtils.setField(trackerService, "transactionManager", tx);
            ReflectionTestUtils.setField(syncService, "transactionManager", tx);

            assertEquals(0, syncService.getBadgeSummary().getInterviewInviteCount());

            // 先同步普通聊天消息（12-21 10:05，晚于随后到达的二面邀请 12-21 10:00）
            String ordinaryChat = """
                    {"code":200,"data":{"list":[{
                      "jobNumber":"CC100000100J00000001000","companyName":"示例旧库丙司","jobName":"运维",
                      "hrName":"周HR","unreadCount":0,"lastSenderRole":"USER","showInterviewInviteStatus":true,
                      "lastMsg":"好的，我会按时到","lastMsgTime":"2026-12-21 10:05:00"
                    }]}}
                    """;
            syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "chat", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(ordinaryChat), false),
                    LocalDateTime.of(2026, 12, 21, 10, 6));
            assertEquals(0, syncService.getBadgeSummary().getInterviewInviteCount());

            // 再同步正式二面列表（12-21 10:00）-> 冻结的历史基准是 12-19 10:00，绝不被 10:05 的聊天吞掉
            String round2List = """
                    {"code":200,"data":{"list":[{
                      "interviewId":"iv-leg-r2","jobNumber":"CC100000100J00000001000",
                      "companyName":"示例旧库丙司","jobName":"运维","hrName":"周HR",
                      "interviewTime":"2026-12-23 15:00","updateTime":"2026-12-21 10:00:00"
                    }]}}
                    """;
            syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "r2", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(round2List), false),
                    LocalDateTime.of(2026, 12, 21, 10, 10));
            assertEquals(1, syncService.getBadgeSummary().getInterviewInviteCount(),
                    "旧库迁移后先同步普通聊天再同步二面列表，二面邀请绝不得被普通聊天时间吞掉");
        }

        // 4. P2-1：同一场面试跨来源双向回显（聊天卡片 <-> 官方面试列表，同时间窗内）不重复提醒
        String sameChatCard = """
                {"code":200,"data":{"list":[{
                  "jobNumber":"CC100000100J00000001000","companyName":"示例跨源丁司","jobName":"后端",
                  "hrName":"陈HR","unreadCount":0,"lastSenderRole":"HR",
                  "lastSentencePreTitle":"[面试邀请]","lastMsg":"明天下午两点面试",
                  "lastMsgTime":"2026-12-21 10:00:00"
                }]}}
                """;
        String sameOfficialList = """
                {"code":200,"data":{"list":[{
                  "interviewId":"iv-same-1","jobNumber":"CC100000100J00000001000",
                  "companyName":"示例跨源丁司","jobName":"后端","hrName":"陈HR",
                  "interviewTime":"2026-12-22 14:00","updateTime":"2026-12-21 10:01:00"
                }]}}
                """;
        // 方向 A：先聊天卡片确认 -> 后官方面试列表回显 -> 0
        {
            Path dir = java.nio.file.Files.createDirectories(tempDir.resolve("p2-1a"));
            TestHarness h = createHarness(dir);
            BossJobDataEntity job = sampleJob(975L, "zhilian", jobNum, "示例跨源丁司", "后端", "15-20K");
            h.registerPlatformJobs("zhilian", job);
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "c", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(sameChatCard), false),
                    LocalDateTime.of(2026, 12, 21, 10, 2));
            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "一面", "2026-12-22 14:00", null, null, false, null, false);
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "iv", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(sameOfficialList), false),
                    LocalDateTime.of(2026, 12, 21, 10, 5));
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                    "已确认聊天卡片后，同一场官方面试列表回显不应重复提醒");
        }
        // 方向 B：先官方面试列表确认 -> 后聊天卡片回显 -> 0
        {
            Path dir = java.nio.file.Files.createDirectories(tempDir.resolve("p2-1b"));
            TestHarness h = createHarness(dir);
            BossJobDataEntity job = sampleJob(976L, "zhilian", jobNum, "示例跨源丁司", "后端", "15-20K");
            h.registerPlatformJobs("zhilian", job);
            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "iv", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianInterviewJson(sameOfficialList), false),
                    LocalDateTime.of(2026, 12, 21, 10, 2));
            h.trackerService.upsertJobTracker("zhilian", job.getId(),
                    null, "一面", "2026-12-22 14:00", null, null, false, null, false);
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount());

            h.syncService.ingestPlatformBatch("zhilian",
                    new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "c", 0,
                            PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(sameChatCard), false),
                    LocalDateTime.of(2026, 12, 21, 10, 5));
            assertEquals(0, h.syncService.getBadgeSummary().getInterviewInviteCount(),
                    "已确认官方面试列表后，同一场聊天结构化卡片回显不应重复提醒");
        }
    }

    @Test
    void zhilianFeedbackAndImMergePersistsHasImChatAcrossSyncs(@TempDir Path tempDir) throws Exception {
        TestHarness h = createHarness(tempDir);
        var snapshotMapper = (PlatformCommSnapshotMapper) ReflectionTestUtils.getField(h.syncService, "snapshotMapper");
        assertNotNull(snapshotMapper);
        String jobNum = "CC100000188J00000001888";
        BossJobDataEntity job = sampleJob(988L, "zhilian", jobNum, "示例多源戊司", "系统运维", "12-16K");
        h.registerPlatformJobs("zhilian", job);
        LocalDateTime t1 = LocalDateTime.of(2026, 12, 22, 10, 0);

        // 先入库纯投递反馈 -> has_im_chat 应为 0
        h.syncService.ingestPlatformBatch("zhilian",
                new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "fb", 0,
                        List.of(new FetchedCommItem("zhilian", jobNum, jobNum, "示例多源戊司", "系统运维", "12-16K",
                                "林HR", "HR", PlatformCommSyncService.COMM_VIEWED, "已查看", 0, "已查看", false,
                                t1, "10:00", "https://www.zhaopin.com/jobdetail/" + jobNum + ".htm", "ZHILIAN_FEEDBACK")),
                        false), t1);
        PlatformCommSnapshotEntity afterFb = snapshotMapper.selectList(null).getFirst();
        assertEquals("ZHILIAN_FEEDBACK", afterFb.getRawSource());
        assertEquals(0, afterFb.getHasImChat());
        assertFalse(PlatformCommSyncService.hasRealZhilianImChat(afterFb));

        // 再同步同岗位真实 IM 会话 -> rawSource 保持 ZHILIAN_FEEDBACK，但 has_im_chat 升为 1 且 resolveChatUrl 返回 /im
        h.syncService.ingestPlatformBatch("zhilian",
                new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "im", 1,
                        List.of(new FetchedCommItem("zhilian", jobNum, jobNum, "示例多源戊司", "系统运维", "12-16K",
                                "林HR", "HR", PlatformCommSyncService.COMM_REPLIED, "已回复", 1, "方便聊一下吗", true,
                                t1.plusMinutes(5), "10:05", "https://www.zhaopin.com/jobdetail/" + jobNum + ".htm", "ZHILIAN_IM")),
                        false), t1.plusMinutes(6));
        PlatformCommSnapshotEntity afterIm = snapshotMapper.selectList(null).getFirst();
        assertEquals("ZHILIAN_FEEDBACK", afterIm.getRawSource());
        assertEquals(1, afterIm.getHasImChat());
        assertTrue(PlatformCommSyncService.hasRealZhilianImChat(afterIm));
        assertEquals("https://i.zhaopin.com/im", PlatformCommSyncService.resolveChatUrl(afterIm));

        // 后续再次同步仅含 ZHILIAN_FEEDBACK 时，has_im_chat 仍必须保留为 1
        h.syncService.ingestPlatformBatch("zhilian",
                new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "fb2", 0,
                        List.of(new FetchedCommItem("zhilian", jobNum, jobNum, "示例多源戊司", "系统运维", "12-16K",
                                "林HR", "HR", PlatformCommSyncService.COMM_VIEWED, "已查看", 0, "已查看", false,
                                t1.plusMinutes(1), "10:01", "https://www.zhaopin.com/jobdetail/" + jobNum + ".htm", "ZHILIAN_FEEDBACK")),
                        false), t1.plusMinutes(10));
        PlatformCommSnapshotEntity afterSecondFb = snapshotMapper.selectList(null).getFirst();
        assertEquals(1, afterSecondFb.getHasImChat());
        assertEquals("https://i.zhaopin.com/im", PlatformCommSyncService.resolveChatUrl(afterSecondFb));
    }

    @Test
    @SuppressWarnings("unchecked")
    void transientAutoSyncFailureDoesNotLockOutFullIntervalAndDeferredTaskRequeuesWhenBusy(@TempDir Path tempDir) throws Exception {
        TestHarness h = createHarness(tempDir);
        PlatformCommFetcher fetcher = mock(PlatformCommFetcher.class);
        when(fetcher.isPlatformHot("boss")).thenReturn(true);
        AtomicInteger attempts = new AtomicInteger(0);
        when(fetcher.fetchPlatformCommHot("boss")).thenAnswer(inv -> {
            int n = attempts.incrementAndGet();
            if (n == 1) {
                throw new IllegalStateException("wake-up transient network disconnect");
            }
            return new FetchedCommBatch("boss", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of());
        });
        h.syncService.setCommFetcher(fetcher);

        // 1) 首次唤醒瞬断失败：30 秒短冷却内不重复刷，但绝不写入 30 分钟完整周期 lastAutoAttemptAt
        h.syncService.syncPlatformsQuietAuto(List.of("boss"), 30, "后台定时拉取");
        assertEquals(1, attempts.get());
        assertTrue(h.syncService.findEligibleAutoSyncPlatforms(List.of("boss"), 30).isEmpty(),
                "30 秒短失败冷却内应防刷");

        // 模拟 35 秒后（短失败冷却过期，但远未到 30 分钟完整间隔）即可立即恢复重试并成功
        Map<String, LocalDateTime> failedMap =
                (Map<String, LocalDateTime>) ReflectionTestUtils.getField(h.syncService, "lastFailedAttempt");
        assertNotNull(failedMap);
        failedMap.put("boss", LocalDateTime.now().minusSeconds(35));
        assertEquals(List.of("boss"), h.syncService.findEligibleAutoSyncPlatforms(List.of("boss"), 30),
                "瞬断失败不应锁死整个 30 分钟自动同步周期");
        var recovered = h.syncService.syncPlatformsQuietAuto(List.of("boss"), 30, "后台定时拉取");
        assertNotNull(recovered);
        assertEquals(1, recovered.getSyncedPlatformsCount());
        assertEquals(2, attempts.get());
        assertTrue(h.syncService.findEligibleAutoSyncPlatforms(List.of("boss"), 30).isEmpty(),
                "成功后必须严格进入 30 分钟完整同步间隔");

        // 2) 顺延任务到期时若并发同步在跑，必须自动重排，不得静默丢弃顺延或清空 deferredKeys
        PlatformCommSyncService busySync = mock(PlatformCommSyncService.class);
        when(busySync.loadAutoSyncConfig()).thenReturn(CommAutoSyncConfigDto.builder()
                .syncAfterScan(true).syncOnPageOpen(true).periodicEnabled(true)
                .intervalMinutes(15).avoidInterruptingUser(true).build());
        when(busySync.isSyncRunning()).thenReturn(true);
        var scheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(busySync);
        try {
            ReflectionTestUtils.invokeMethod(scheduler, "scheduleDeferredPageOpenSync", 1, 0L);
            Thread.sleep(150L);
            assertTrue(scheduler.hasDeferredPageOpenSync(), "到期撞忙时顺延任务应自动重排，不能静默丢失");
            assertTrue(scheduler.hasAnyDeferredSync());
        } finally {
            ReflectionTestUtils.invokeMethod(scheduler, "shutdown");
        }

        // 3) 回调开始前检查通过、进入 runQuietSyncSafely 后浏览器槽位被占（tryAcquireBrowserSlot=false）的竞态：必须重排而不静默丢弃
        PlatformCommSyncService slotRaceSync = mock(PlatformCommSyncService.class);
        when(slotRaceSync.loadAutoSyncConfig()).thenReturn(CommAutoSyncConfigDto.builder()
                .syncAfterScan(true).syncOnPageOpen(true).periodicEnabled(true)
                .intervalMinutes(15).avoidInterruptingUser(true).build());
        when(slotRaceSync.isSyncRunning()).thenReturn(false);
        when(slotRaceSync.findEligibleAutoSyncPlatforms(isNull(), eq(15))).thenReturn(List.of("boss"));
        var coordinator = mock(com.zeqi.worker.scheduler.PlatformMonitorCoordinator.class);
        when(coordinator.isMaintenanceFrozen()).thenReturn(false);
        when(coordinator.isBrowserInUse()).thenReturn(false);
        when(coordinator.tryAcquireBrowserSlot("boss")).thenReturn(false);
        var slotScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(slotRaceSync);
        ReflectionTestUtils.setField(slotScheduler, "monitorCoordinator", coordinator);
        try {
            ReflectionTestUtils.invokeMethod(slotScheduler, "scheduleDeferredPageOpenSync", 1, 0L);
            Thread.sleep(150L);
            assertTrue(slotScheduler.hasDeferredPageOpenSync(), "槽位获取失败竞态必须重排顺延任务");
            assertTrue(slotScheduler.hasAnyDeferredSync());
            verify(coordinator, atLeastOnce()).tryAcquireBrowserSlot("boss");
        } finally {
            ReflectionTestUtils.invokeMethod(slotScheduler, "shutdown");
        }

        // 4) 回调开始前检查通过、进入 runQuietSyncSafely 后 isSyncRunning 变忙的竞态：必须重排；
        //    而正常冷却期内返回 null 且未在同步（DONE）不得误重排
        PlatformCommSyncService midBusySync = mock(PlatformCommSyncService.class);
        when(midBusySync.loadAutoSyncConfig()).thenReturn(CommAutoSyncConfigDto.builder()
                .syncAfterScan(true).syncOnPageOpen(true).periodicEnabled(true)
                .intervalMinutes(15).avoidInterruptingUser(true).build());
        when(midBusySync.isSyncRunning()).thenReturn(false, true);
        when(midBusySync.findEligibleAutoSyncPlatforms(isNull(), eq(15))).thenReturn(List.of("boss"));
        var midBusyScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(midBusySync);
        try {
            ReflectionTestUtils.invokeMethod(midBusyScheduler, "scheduleDeferredPageOpenSync", 1, 0L);
            Thread.sleep(150L);
            assertTrue(midBusyScheduler.hasDeferredPageOpenSync(), "检查通过后中途同步变忙必须重排");
        } finally {
            ReflectionTestUtils.invokeMethod(midBusyScheduler, "shutdown");
        }

        PlatformCommSyncService idleSkipSync = mock(PlatformCommSyncService.class);
        when(idleSkipSync.loadAutoSyncConfig()).thenReturn(CommAutoSyncConfigDto.builder()
                .syncAfterScan(true).syncOnPageOpen(true).periodicEnabled(true)
                .intervalMinutes(15).avoidInterruptingUser(true).build());
        when(idleSkipSync.isSyncRunning()).thenReturn(false);
        when(idleSkipSync.findEligibleAutoSyncPlatforms(isNull(), eq(15))).thenReturn(List.of("boss"));
        when(idleSkipSync.syncPlatformsQuietAuto(eq(List.of("boss")), eq(15), anyString())).thenReturn(null);
        var idleScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(idleSkipSync);
        try {
            ReflectionTestUtils.invokeMethod(idleScheduler, "scheduleDeferredPageOpenSync", 1, 0L);
            Thread.sleep(150L);
            assertFalse(idleScheduler.hasDeferredPageOpenSync(), "冷却期内正常返回 null 且无并发同步时不得误重排");
        } finally {
            ReflectionTestUtils.invokeMethod(idleScheduler, "shutdown");
        }
    }

    @Test
    void applyDetailToExistingJob51LocalJobForwardsJobUrlAndMissingMeta(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        com.zeqi.application.service.Job51Service job51Service = mock(com.zeqi.application.service.Job51Service.class);
        ReflectionTestUtils.setField(h.syncService, "job51Service", job51Service);
        FetchedJobDetail detail = new FetchedJobDetail(
                PlatformCommFetcher.STATUS_SUCCESS, "ok", "174563375", null,
                "研发专家", "阿里云计算", "3-5万", "杭州-余杭区", "5年", "本科",
                "云计算", "10000人以上", "已上市", "杭州市余杭区", "王女士", "招聘经理",
                "今日活跃", "完整 JD 正文", "[\"OSS\"]",
                "https://jobs.51job.com/hangzhou/174563375.html"
        );
        ReflectionTestUtils.invokeMethod(h.syncService, "applyDetailToExistingLocalJob",
                ScoringModels.PLATFORM_JOB51, 174563375L, "174563375", detail);
        verify(job51Service).updateDetailFields(
                174563375L, "完整 JD 正文", "杭州市余杭区", null, "[\"OSS\"]",
                "https://jobs.51job.com/hangzhou/174563375.html", "3-5万", "杭州-余杭区", "王女士", "招聘经理", "今日活跃",
                "5年", "本科");
    }

    @Test
    @SuppressWarnings("unchecked")
    void autoSyncTransientFailureBacksOffExponentiallyAndPageOpenQueuesWhenBrowserBusy(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        PlatformCommFetcher fetcher = mock(PlatformCommFetcher.class);
        when(fetcher.isPlatformHot("zhilian")).thenReturn(true);
        AtomicInteger calls = new AtomicInteger(0);
        when(fetcher.fetchPlatformCommHot("zhilian")).thenAnswer(inv -> {
            int n = calls.incrementAndGet();
            if (n <= 4) {
                throw new IllegalStateException("offline network failure #" + n);
            }
            return new FetchedCommBatch("zhilian", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of());
        });
        h.syncService.setCommFetcher(fetcher);

        Map<String, LocalDateTime> failedMap =
                (Map<String, LocalDateTime>) ReflectionTestUtils.getField(h.syncService, "lastFailedAttempt");
        assertNotNull(failedMap);

        // 第 1 次瞬断：30s 后允许快速重试（保障休眠唤醒恢复）
        h.syncService.syncPlatformsQuietAuto(List.of("zhilian"), 15, "后台定时拉取");
        assertEquals(1, calls.get());
        failedMap.put("zhilian", LocalDateTime.now().minusSeconds(35));
        assertEquals(List.of("zhilian"), h.syncService.findEligibleAutoSyncPlatforms(List.of("zhilian"), 15));

        // 第 2 次连续失败：退避升至 180s，60s 后绝不再狂刷
        h.syncService.syncPlatformsQuietAuto(List.of("zhilian"), 15, "后台定时拉取");
        assertEquals(2, calls.get());
        failedMap.put("zhilian", LocalDateTime.now().minusSeconds(65));
        assertTrue(h.syncService.findEligibleAutoSyncPlatforms(List.of("zhilian"), 15).isEmpty(),
                "连续 2 次瞬断后 65 秒内必须处于 180 秒退避窗，杜绝 60 秒死循环狂刷");
        failedMap.put("zhilian", LocalDateTime.now().minusSeconds(185));
        assertEquals(List.of("zhilian"), h.syncService.findEligibleAutoSyncPlatforms(List.of("zhilian"), 15));

        // 第 3 次连续失败：退避升至 600s
        h.syncService.syncPlatformsQuietAuto(List.of("zhilian"), 15, "后台定时拉取");
        assertEquals(3, calls.get());
        failedMap.put("zhilian", LocalDateTime.now().minusSeconds(300));
        assertTrue(h.syncService.findEligibleAutoSyncPlatforms(List.of("zhilian"), 15).isEmpty(),
                "连续 3 次瞬断后 300 秒内必须处于 600 秒退避窗");
        failedMap.put("zhilian", LocalDateTime.now().minusSeconds(605));
        assertEquals(List.of("zhilian"), h.syncService.findEligibleAutoSyncPlatforms(List.of("zhilian"), 15));

        // 第 4 次连续失败：封顶回落到完整 intervalMinutes（15 分钟 = 900s）
        h.syncService.syncPlatformsQuietAuto(List.of("zhilian"), 15, "后台定时拉取");
        assertEquals(4, calls.get());
        failedMap.put("zhilian", LocalDateTime.now().minusSeconds(700));
        assertTrue(h.syncService.findEligibleAutoSyncPlatforms(List.of("zhilian"), 15).isEmpty(),
                "连续 4 次瞬断后必须回落到完整 15 分钟周期");
        failedMap.put("zhilian", LocalDateTime.now().minusSeconds(905));
        assertEquals(List.of("zhilian"), h.syncService.findEligibleAutoSyncPlatforms(List.of("zhilian"), 15));

        // 恢复成功后连败计数清零
        var ok = h.syncService.syncPlatformsQuietAuto(List.of("zhilian"), 15, "后台定时拉取");
        assertNotNull(ok);
        assertEquals(1, ok.getSyncedPlatformsCount());
        Map<String, Integer> failCounts =
                (Map<String, Integer>) ReflectionTestUtils.getField(h.syncService, "consecutiveAutoTransientFailures");
        assertNotNull(failCounts);
        assertFalse(failCounts.containsKey("zhilian"), "恢复成功后应清零连续失败计数");

        // 进页自动补拉遇浏览器忙碌：自动排队顺延而非直接丢弃；维护冻结期不排队
        PlatformCommSyncService busyPageSync = mock(PlatformCommSyncService.class);
        when(busyPageSync.loadAutoSyncConfig()).thenReturn(CommAutoSyncConfigDto.builder()
                .syncAfterScan(true).syncOnPageOpen(true).periodicEnabled(true)
                .intervalMinutes(15).avoidInterruptingUser(true).build());
        when(busyPageSync.isSyncRunning()).thenReturn(false);
        when(busyPageSync.findEligibleAutoSyncPlatforms(isNull(), eq(15))).thenReturn(List.of("zhilian"));
        var coord = mock(com.zeqi.worker.scheduler.PlatformMonitorCoordinator.class);
        when(coord.isMaintenanceFrozen()).thenReturn(false);
        when(coord.isBrowserInUse()).thenReturn(true);
        var busyScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(busyPageSync);
        ReflectionTestUtils.setField(busyScheduler, "monitorCoordinator", coord);
        try {
            assertFalse(busyScheduler.triggerOnPageOpenAsync());
            assertTrue(busyScheduler.hasDeferredPageOpenSync(), "浏览器忙碌时进页补拉必须排队顺延，不能静默丢弃");
            assertNotNull(busyScheduler.getDeferredHint());
            assertTrue(busyScheduler.getDeferredHint().contains("正忙"), busyScheduler.getDeferredHint());
        } finally {
            ReflectionTestUtils.invokeMethod(busyScheduler, "shutdown");
        }

        when(coord.isMaintenanceFrozen()).thenReturn(true);
        var frozenScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(busyPageSync);
        ReflectionTestUtils.setField(frozenScheduler, "monitorCoordinator", coord);
        try {
            assertFalse(frozenScheduler.triggerOnPageOpenAsync());
            assertFalse(frozenScheduler.hasDeferredPageOpenSync(), "维护冻结期不应新排顺延任务");
        } finally {
            ReflectionTestUtils.invokeMethod(frozenScheduler, "shutdown");
        }
    }

    @Test
    void zhilianMalformedDetailUrlFallsBackToImOrScheduleInsteadOfBrokenJobdetail(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        LocalDateTime now = LocalDateTime.now().minusMinutes(3);
        String malformedKey = "CCL15310927014090186014";
        ingest(h, new FetchedCommItem("zhilian", malformedKey, malformedKey, "畸形测试科技", "运维工程师", "10-15K",
                "陈女士", "HR", PlatformCommSyncService.COMM_REPLIED, "已回复", 1,
                "你好", true, now, "刚刚", "https://www.zhaopin.com/jobdetail/" + malformedKey + ".htm", "ZHILIAN_IM"), now);
        ingest(h, new FetchedCommItem("zhilian", "fb-" + malformedKey, malformedKey, "畸形反馈科技", "网络运维", "8-12K",
                null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已投递", false, now, "刚刚", "https://www.zhaopin.com/jobdetail/" + malformedKey + ".htm", "ZHILIAN_FEEDBACK"), now);

        var items = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
        var imItem = items.stream().filter(i -> "畸形测试科技".equals(i.getCompanyName())).findFirst().orElseThrow();
        var fbItem = items.stream().filter(i -> "畸形反馈科技".equals(i.getCompanyName())).findFirst().orElseThrow();
        assertEquals("https://i.zhaopin.com/im", imItem.getExternalUrl(), "畸形编号 IM 必须回退智联聊天页");
        assertEquals("https://i.zhaopin.com/schedule", fbItem.getExternalUrl(), "畸形编号反馈必须回退智联求职进展页");
    }

    @Test
    void bossFriendListAndResolveChatUrlBuildVerifiedDeepLinksWithoutUsingEncryptJobId() {
        String json = """
                {
                  "code": 0,
                  "zpData": {
                    "result": [
                      {
                        "uid": 10001,
                        "encryptBossId": "a1b2c3d4e5f6g7h8i9j0k1l2m3n~",
                        "encryptJobId": "jobEnc11223344556677889900a~",
                        "brandName": "示例云科",
                        "jobName": "Linux运维",
                        "name": "陈女士",
                        "title": "招聘主管",
                        "unreadMsgCount": 0,
                        "lastMessageInfo": {"showText": "方便发下简历吗", "fromId": 10001, "msgTime": 1798080000000}
                      },
                      {
                        "uid": 10002,
                        "encryptBossId": "z9y8x7w6v5u4t3s2r1q0p9o8n7m~",
                        "encryptJobId": "",
                        "brandName": "示例数智",
                        "name": "林先生",
                        "title": "技术总监",
                        "unreadMsgCount": 1,
                        "lastMessageInfo": {"showText": "你好", "fromId": 10002, "msgTime": 1798080060000}
                      }
                    ]
                  }
                }
                """;
        List<FetchedCommItem> items = PlaywrightPlatformCommFetcher.parseBossFriendListJson(json, Set.of());
        assertEquals(2, items.size());

        FetchedCommItem withJob = items.get(0);
        assertEquals("jobEnc11223344556677889900a~:a1b2c3d4e5f6g7h8i9j0k1l2m3n~", withJob.externalThreadKey());
        assertEquals("https://www.zhipin.com/job_detail/jobEnc11223344556677889900a~.html", withJob.externalUrl());

        PlatformCommSnapshotEntity snapWithJob = new PlatformCommSnapshotEntity();
        snapWithJob.setPlatform(ScoringModels.PLATFORM_BOSS);
        snapWithJob.setExternalThreadKey(withJob.externalThreadKey());
        snapWithJob.setExternalJobKey(withJob.externalJobKey());
        snapWithJob.setExternalUrl(withJob.externalUrl());
        assertEquals("https://www.zhipin.com/web/geek/chat?id=a1b2c3d4e5f6g7h8i9j0k1l2m3n~",
                PlatformCommSyncService.resolveChatUrl(snapWithJob));
        assertTrue(PlatformCommSyncService.isBossChatDeepLinkUrl(PlatformCommSyncService.resolveChatUrl(snapWithJob)));

        FetchedCommItem bossOnly = items.get(1);
        assertEquals("boss:z9y8x7w6v5u4t3s2r1q0p9o8n7m~", bossOnly.externalThreadKey());
        assertEquals("https://www.zhipin.com/web/geek/chat?id=z9y8x7w6v5u4t3s2r1q0p9o8n7m~", bossOnly.externalUrl());

        // 无招聘者 ID 的旧快照仅退回聊天列表，不得误用 encryptJobId
        PlatformCommSnapshotEntity jobIdOnly = new PlatformCommSnapshotEntity();
        jobIdOnly.setPlatform(ScoringModels.PLATFORM_BOSS);
        jobIdOnly.setExternalThreadKey("jobEncOnly123456");
        jobIdOnly.setExternalJobKey("jobEncOnly123456");
        jobIdOnly.setExternalUrl("https://www.zhipin.com/job_detail/jobEncOnly123456.html");
        assertEquals("https://www.zhipin.com/web/geek/chat", PlatformCommSyncService.resolveChatUrl(jobIdOnly));
        assertFalse(PlatformCommSyncService.isBossChatDeepLinkUrl(PlatformCommSyncService.resolveChatUrl(jobIdOnly)));

        // 反例：任意伪前缀（如 row:12345）、旧 URL 误把岗位 ID 填进 ?id=、非官方域名或错误路径均必须拒绝
        PlatformCommSnapshotEntity pseudoRowKey = new PlatformCommSnapshotEntity();
        pseudoRowKey.setPlatform(ScoringModels.PLATFORM_BOSS);
        pseudoRowKey.setExternalThreadKey("row:12345");
        assertEquals("https://www.zhipin.com/web/geek/chat", PlatformCommSyncService.resolveChatUrl(pseudoRowKey),
                "row:12345 绝不可被误转为 ?id=12345");

        PlatformCommSnapshotEntity pollutedJobIdUrl = new PlatformCommSnapshotEntity();
        pollutedJobIdUrl.setPlatform(ScoringModels.PLATFORM_BOSS);
        pollutedJobIdUrl.setExternalJobKey("encJobWrong8899");
        pollutedJobIdUrl.setExternalUrl("https://www.zhipin.com/web/geek/chat?id=encJobWrong8899");
        assertFalse(PlatformCommSyncService.isBossChatDeepLinkUrl(pollutedJobIdUrl.getExternalUrl(), "encJobWrong8899"));
        assertEquals("https://www.zhipin.com/web/geek/chat", PlatformCommSyncService.resolveChatUrl(pollutedJobIdUrl),
                "旧链接误把 externalJobKey 填进 ?id= 时不得继续透出");

        assertFalse(PlatformCommSyncService.isBossChatDeepLinkUrl("https://evil.example.com/web/geek/chat?id=encBoss12345"));
        assertFalse(PlatformCommSyncService.isBossChatDeepLinkUrl("https://www.zhipin.com/web/geek/jobs?id=encBoss12345"));
    }

    @Test
    void zhilianLinkInvalidInCommCenterUnifiedWithBriefAndPageOpenDeferralCoalescesRepeatedTriggers(@TempDir Path tempDir) throws Exception {
        TestHarness h = createHarness(tempDir);
        LocalDateTime now = LocalDateTime.now().minusMinutes(5);
        String deadKeyIm = "CCL1530910270J40901860014";
        String deadKeyFb = "CCL1530910270J40901860015";
        ingest(h, new FetchedCommItem("zhilian", deadKeyIm, deadKeyIm, "已删IM公司", "运维工程师", "10-15K",
                "李女士", "HR", PlatformCommSyncService.COMM_REPLIED, "已回复", 1,
                "方便沟通吗", true, now, "刚刚", "https://www.zhaopin.com/jobdetail/" + deadKeyIm + ".htm", "ZHILIAN_IM"), now);
        ingest(h, new FetchedCommItem("zhilian", deadKeyFb, deadKeyFb, "已删反馈公司", "系统运维", "10-15K",
                null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已投递", false, now, "刚刚", "https://www.zhaopin.com/jobdetail/" + deadKeyFb + ".htm", "ZHILIAN_FEEDBACK"), now);

        // 模拟核验 404 后标记 LINK_INVALID（区别于客观停招 CLOSED_CONFIRMED）
        PlatformCommSnapshotMapper snapMapper = (PlatformCommSnapshotMapper) ReflectionTestUtils.getField(h.syncService, "snapshotMapper");
        assertNotNull(snapMapper);
        snapMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<PlatformCommSnapshotEntity>()
                .in("external_job_key", List.of(deadKeyIm, deadKeyFb))
                .set("job_availability_status", PlatformCommSyncService.AVAIL_LINK_INVALID)
                .set("job_availability_note", "该智联原岗链接返回 404（待核对）"));

        var items = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
        var imDto = items.stream().filter(i -> "已删IM公司".equals(i.getCompanyName())).findFirst().orElseThrow();
        var fbDto = items.stream().filter(i -> "已删反馈公司".equals(i.getCompanyName())).findFirst().orElseThrow();

        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, imDto.getJobAvailabilityStatus());
        assertFalse(imDto.isHasDirectDetailUrl(), "已标记 LINK_INVALID 的智联 IM 在沟通中心不得再标 hasDirectDetailUrl=true");
        assertEquals("https://i.zhaopin.com/im", imDto.getExternalUrl(), "已标记 LINK_INVALID 的智联 IM 必须统一回退聊天页");

        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, fbDto.getJobAvailabilityStatus());
        assertFalse(fbDto.isHasDirectDetailUrl());
        assertEquals("https://i.zhaopin.com/schedule", fbDto.getExternalUrl(), "已标记 LINK_INVALID 的非 IM 智联记录必须统一回退求职进展");

        // 重复进页触发顺延任务时必须合并到最早任务，不可取消重置倒计时
        PlatformCommSyncService busySync = mock(PlatformCommSyncService.class);
        when(busySync.loadAutoSyncConfig()).thenReturn(CommAutoSyncConfigDto.builder()
                .syncOnPageOpen(true).periodicEnabled(true).intervalMinutes(15).avoidInterruptingUser(true).build());
        when(busySync.isSyncRunning()).thenReturn(true);
        when(busySync.findEligibleAutoSyncPlatforms(isNull(), eq(15))).thenReturn(List.of("boss"));
        var scheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(busySync);
        try {
            assertFalse(scheduler.triggerOnPageOpenAsync());
            @SuppressWarnings("unchecked")
            Map<String, java.util.concurrent.ScheduledFuture<?>> pending =
                    (Map<String, java.util.concurrent.ScheduledFuture<?>>) ReflectionTestUtils.getField(scheduler, "pendingAfterScan");
            assertNotNull(pending);
            var firstFuture = pending.get("__PAGE_OPEN__");
            assertNotNull(firstFuture);

            assertFalse(scheduler.triggerOnPageOpenAsync());
            var secondFuture = pending.get("__PAGE_OPEN__");
            assertSame(firstFuture, secondFuture, "重复进页触发必须合并已有待执行顺延任务，不得取消重置倒计时");
            assertFalse(firstFuture.isCancelled());

            // 重试达上限时必须清空滞留提示，交还定时巡检
            ReflectionTestUtils.invokeMethod(scheduler, "scheduleDeferredPageOpenSync", 4, 0L);
            Thread.sleep(150L);
            assertNull(scheduler.getDeferredHint(), "顺延重试达上限后必须清除界面顺延提示，避免持续承诺空闲即补拉");
        } finally {
            ReflectionTestUtils.invokeMethod(scheduler, "shutdown");
        }
    }

    @Test
    void zhilianLocalJdForceReverify404AndManualCloseBothFallbackFromDetailUrl(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        LocalDateTime now = LocalDateTime.now().minusMinutes(10);
        String key404 = "CCL1530910270J40901860014";
        String keyManualClosed = "CCL1530910270J40901860015";

        BossJobDataEntity local404 = sampleJob(801L, "zhilian", key404, "星脉测试科技", "运维工程师", "1.1-1.5万");
        local404.setJobUrl("https://www.zhaopin.com/jobdetail/" + key404 + ".htm");
        local404.setJobDescription("负责机房巡检与服务器运维管理。");
        BossJobDataEntity localClosed = sampleJob(802L, "zhilian", keyManualClosed, "已关测试科技", "系统运维", "10-14K");
        localClosed.setJobUrl("https://www.zhaopin.com/jobdetail/" + keyManualClosed + ".htm");
        localClosed.setJobDescription("负责企业内部系统维护。");
        localClosed.setUserArchived(BossService.ARCHIVE_MANUAL_CLOSED);
        h.registerPlatformJobs("zhilian", local404, localClosed);

        ingest(h, new FetchedCommItem("zhilian", key404, key404, "星脉测试科技", "运维工程师", "1.1-1.5万",
                null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已发送附件简历", false, now, "刚刚", "https://www.zhaopin.com/jobdetail/" + key404 + ".htm", "ZHILIAN_FEEDBACK"), now);
        ingest(h, new FetchedCommItem("zhilian", keyManualClosed, keyManualClosed, "已关测试科技", "系统运维", "10-14K",
                null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已投递", false, now, "刚刚", "https://www.zhaopin.com/jobdetail/" + keyManualClosed + ".htm", "ZHILIAN_FEEDBACK"), now);

        var feed = h.syncService.loadSnapshotFeed("zhilian", "ALL").items();
        var dto404 = feed.stream().filter(i -> key404.equals(i.getExternalJobKey())).findFirst().orElseThrow();
        var dtoClosed = feed.stream().filter(i -> keyManualClosed.equals(i.getExternalJobKey())).findFirst().orElseThrow();

        // 1) 本地已手动标停招的智联岗位必须直接回退求职进展，不再输出旧 jobdetail
        assertEquals(PlatformCommSyncService.AVAIL_MANUAL_CLOSED, dtoClosed.getJobAvailabilityStatus());
        assertFalse(dtoClosed.isHasDirectDetailUrl(), "手动标停招的智联岗位不得继续输出直达原岗链");
        assertEquals("https://i.zhaopin.com/schedule", dtoClosed.getExternalUrl());

        // 2) 含本地 JD 的智联老岗：非强制不触发浏览器，强制核验命中 404 后落库 LINK_INVALID 并回退求职进展
        AtomicInteger fetchCalls = new AtomicInteger();
        h.detailFetcher = () -> {
            fetchCalls.incrementAndGet();
            return PlatformCommFetcher.FetchedJobDetail.linkInvalid("原平台链接返回 404（页面不存在）");
        };
        var cachedRes = h.syncService.enrichSnapshotJobDetail(dto404.getId(), false);
        assertEquals(0, fetchCalls.get(), "非强制调用命中完整本地 JD 时应零请求短路");
        assertFalse(cachedRes.linkInvalid());

        var forcedRes = h.syncService.enrichSnapshotJobDetail(dto404.getId(), true);
        assertEquals(1, fetchCalls.get(), "强制核验应穿透本地 JD 实测原页");
        assertTrue(forcedRes.linkInvalid());
        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, forcedRes.snapshot().getJobAvailabilityStatus());
        assertFalse(forcedRes.snapshot().isHasDirectDetailUrl());
        assertEquals("https://i.zhaopin.com/schedule", forcedRes.snapshot().getExternalUrl());

        // 3) 回归 #1：已确认 LINK_INVALID 后再点「标记已停招」和「取消手动归档」，绝不可洗回 ACTIVE 暴露 404 链接
        h.syncService.markSnapshotsManualClosedForLocalJob("zhilian", local404.getId(), "用户手动标停招");
        h.syncService.clearManualClosedAvailabilityForLocalJob("zhilian", local404.getId());
        var afterArchiveRoundtrip = h.syncService.loadSnapshotFeed("zhilian", "ALL").items().stream()
                .filter(i -> key404.equals(i.getExternalJobKey())).findFirst().orElseThrow();
        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, afterArchiveRoundtrip.getJobAvailabilityStatus(),
                "已实证的 404/LINK_INVALID 证据不得被手动归档再取消归档洗回 ACTIVE");
        assertFalse(afterArchiveRoundtrip.isHasDirectDetailUrl());
        assertEquals("https://i.zhaopin.com/schedule", afterArchiveRoundtrip.getExternalUrl());
    }

    @Test
    void forceReverifyExistingLocalJobUpdatesDetailOnlyWithoutUpsertSideEffects(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        LocalDateTime now = LocalDateTime.now().minusMinutes(5);
        String zlKey = "CCL1530910270J40901860022";
        String j51Key = "174563999";
        String wpinKey = "wpin:998877";

        BossJobDataEntity zlLocal = sampleJob(811L, "zhilian", zlKey, "清风测试科技", "运维工程师", "1.2-1.6万");
        zlLocal.setJobUrl("https://www.zhaopin.com/jobdetail/" + zlKey + ".htm");
        zlLocal.setJobDescription("原有智联 JD");
        zlLocal.setDeliveryStatus("未投递");
        BossJobDataEntity j51Local = sampleJob(174563999L, "job51", j51Key, "江南测试信息", "Java工程师", "1.5-2万");
        j51Local.setJobUrl("https://jobs.51job.com/hangzhou/174563999.html");
        j51Local.setJobDescription("原有 51job JD");
        j51Local.setDeliveryStatus("未投递");
        BossJobDataEntity wpinLocal = sampleJob(813L, "wpin", wpinKey, "桂聘测试科技", "运维专员", "8-10K");
        wpinLocal.setJobUrl("https://www.wpinjobs.com/jobs/jobs-show-998877-.htm");
        wpinLocal.setJobDescription("原有桂聘 JD");
        wpinLocal.setDeliveryStatus("未投递");

        h.registerPlatformJobs("zhilian", zlLocal);
        h.registerPlatformJobs("job51", j51Local);
        h.registerPlatformJobs("wpin", wpinLocal);

        ZhilianService zhilianService = mock(ZhilianService.class);
        com.zeqi.application.service.Job51Service job51Service = mock(com.zeqi.application.service.Job51Service.class);
        com.zeqi.application.wpin.service.WpinService wpinService = mock(com.zeqi.application.wpin.service.WpinService.class);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", zhilianService);
        ReflectionTestUtils.setField(h.syncService, "job51Service", job51Service);
        ReflectionTestUtils.setField(h.syncService, "wpinService", wpinService);

        ingest(h, new FetchedCommItem("zhilian", zlKey, zlKey, "清风测试科技", "运维工程师", "1.2-1.6万",
                "王HR", "招聘经理", PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已投递", false, now, "刚刚", "https://www.zhaopin.com/jobdetail/" + zlKey + ".htm", "ZHILIAN_FEEDBACK"), now);
        ingest(h, new FetchedCommItem("job51", j51Key, j51Key, "江南测试信息", "Java工程师", "1.5-2万",
                "李HR", "HRBP", PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已投递", false, now, "刚刚", "https://jobs.51job.com/hangzhou/174563999.html", "JOB51_APPLY"), now);
        ingest(h, new FetchedCommItem("wpin", wpinKey, wpinKey, "桂聘测试科技", "运维专员", "8-10K",
                null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已投递", false, now, "刚刚", "https://www.wpinjobs.com/jobs/jobs-show-998877-.htm", "WPIN_APPLY"), now);

        Long zlSnapId = h.syncService.loadSnapshotFeed("zhilian", "ALL").items().getFirst().getId();
        Long j51SnapId = h.syncService.loadSnapshotFeed("job51", "ALL").items().getFirst().getId();
        Long wpinSnapId = h.syncService.loadSnapshotFeed("wpin", "ALL").items().getFirst().getId();

        h.detailFetcher = () -> new FetchedJobDetail(
                PlatformCommFetcher.STATUS_SUCCESS, "ok", zlKey, null,
                "运维工程师", "清风测试科技", "1.2-1.6万", "杭州", "3-5年", "本科",
                "互联网", "100-499人", "A轮", "杭州市滨江区", "王HR", "招聘经理",
                "今日活跃", "更新后的智联完整 JD", "[\"五险一金\"]",
                "https://www.zhaopin.com/jobdetail/" + zlKey + ".htm");
        h.syncService.enrichSnapshotJobDetail(zlSnapId, true);
        verify(zhilianService).updateDetailFields(eq(811L), eq("更新后的智联完整 JD"), eq("杭州市滨江区"),
                isNull(), eq("王HR"), eq("招聘经理"), eq("[\"五险一金\"]"), eq("A轮"), eq("互联网"), eq("100-499人"));
        verify(zhilianService, never()).upsertObservedJob(any(), any(), anyBoolean());

        h.detailFetcher = () -> new FetchedJobDetail(
                PlatformCommFetcher.STATUS_SUCCESS, "ok", j51Key, null,
                "Java工程师", "江南测试信息", "1.5-2万", "杭州-萧山区", "3-4年", "本科",
                "软件", "500-999人", null, "杭州市萧山区", "李HR", "HRBP",
                "今日活跃", "更新后的 51job 完整 JD", "[\"Java\"]",
                "https://jobs.51job.com/hangzhou/174563999.html");
        h.syncService.enrichSnapshotJobDetail(j51SnapId, true);
        verify(job51Service).updateDetailFields(eq(174563999L), eq("更新后的 51job 完整 JD"), eq("杭州市萧山区"),
                isNull(), eq("[\"Java\"]"), eq("https://jobs.51job.com/hangzhou/174563999.html"),
                eq("1.5-2万"), eq("杭州-萧山区"), eq("李HR"), eq("HRBP"), eq("今日活跃"),
                eq("3-4年"), eq("本科"));
        verify(job51Service, never()).upsertObservedJob(any(), any(), anyBoolean());

        h.detailFetcher = () -> new FetchedJobDetail(
                PlatformCommFetcher.STATUS_SUCCESS, "ok", "998877", null,
                "运维专员", "桂聘测试科技", "8-10K", "南宁", "1-3年", "大专",
                "信息服务", "50-99人", null, "南宁市青秀区", null, null,
                "今日活跃", "更新后的桂聘完整 JD", "[\"双休\"]",
                "https://www.wpinjobs.com/jobs/jobs-show-998877-.htm");
        h.syncService.enrichSnapshotJobDetail(wpinSnapId, true);
        verify(wpinService).fillMissingFavoriteJobDetail(eq(813L), any(FetchedJobDetail.class));
        verify(wpinService, never()).upsertJob(any(), anyBoolean(), anyList(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void pageOpenAutoSyncDefersDuringRealColdStartAndIsolatesPerPlatformTransientRetries(@TempDir Path tempDir) throws Exception {
        // 1) 回归 #2：真实冷启动懒初始化时（未占浏览器槽位，isBrowserInUse=false，hasSavedSession 被 initializingPlatforms 短路为 false）
        // 必须仍识别 persisted session 并顺延排队，绝不返回 NO_ELIGIBLE_PLATFORM 静默丢弃
        Path coldInitDir = java.nio.file.Files.createDirectories(tempDir.resolve("cold-init"));
        TestHarness hInit = createHarness(coldInitDir);
        PlaywrightManager initPm = mock(PlaywrightManager.class);
        when(initPm.isInitialized()).thenReturn(true);
        when(initPm.isAnyPlatformInitializing()).thenReturn(true);
        when(initPm.getInitializingPlatforms()).thenReturn(Set.of("51job"));
        when(initPm.isLoggedIn("51job")).thenReturn(false);
        when(initPm.hasSavedSession("51job")).thenReturn(false);
        when(initPm.hasPersistedSessionCookie("51job")).thenReturn(true);
        hInit.syncService.setCommFetcher(new PlaywrightPlatformCommFetcher(initPm));
        hInit.syncService.saveAutoSyncConfig(CommAutoSyncConfigDto.builder()
                .syncOnPageOpen(true).periodicEnabled(true).intervalMinutes(15).avoidInterruptingUser(true).build());
        var freeCoordinator = new com.zeqi.worker.scheduler.PlatformMonitorCoordinator();
        assertFalse(freeCoordinator.isBrowserInUse(), "冷唤醒前未占浏览器槽位");
        var coldScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(hInit.syncService);
        ReflectionTestUtils.setField(coldScheduler, "monitorCoordinator", freeCoordinator);
        ReflectionTestUtils.setField(coldScheduler, "playwrightManager", initPm);
        try {
            var coldRes = coldScheduler.triggerOnPageOpenAsyncDetailed();
            assertFalse(coldRes.triggered());
            assertTrue(coldRes.deferred(), "未占槽位但平台处于懒初始化且本地有持久化凭证时必须顺延排队");
            assertEquals("DEFERRED_BROWSER_BUSY", coldRes.reason());
            assertTrue(coldScheduler.hasDeferredPageOpenSync());
            assertTrue(String.valueOf(coldScheduler.getDeferredHint()).contains("抓岗浏览器当前正忙"));
        } finally {
            ReflectionTestUtils.invokeMethod(coldScheduler, "shutdown");
        }

        // 对照：无持久化凭证的首次登录初始化不应误顺延
        when(initPm.hasPersistedSessionCookie("51job")).thenReturn(false);
        var noCookieScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(hInit.syncService);
        ReflectionTestUtils.setField(noCookieScheduler, "monitorCoordinator", freeCoordinator);
        ReflectionTestUtils.setField(noCookieScheduler, "playwrightManager", initPm);
        try {
            var noCookieRes = noCookieScheduler.triggerOnPageOpenAsyncDetailed();
            assertFalse(noCookieRes.deferred());
            assertEquals("NO_ELIGIBLE_PLATFORM", noCookieRes.reason());
        } finally {
            ReflectionTestUtils.invokeMethod(noCookieScheduler, "shutdown");
        }

        // 2) 回归 #3：Boss 主标签页关闭但会话仍热态在线，CDP 后台页创建失败时应返回 BROWSER_BUSY 并走 30s 瞬时退避，绝不误判 NOT_LOGGED_IN 锁死整周期
        Path bgBusyDir = java.nio.file.Files.createDirectories(tempDir.resolve("bg-tab-busy"));
        TestHarness hBusy = createHarness(bgBusyDir);
        PlaywrightManager busyPm = mock(PlaywrightManager.class);
        when(busyPm.isInitialized()).thenReturn(true);
        when(busyPm.isLoggedIn("boss")).thenReturn(true);
        when(busyPm.isPlatformReady("boss")).thenReturn(false);
        when(busyPm.callWithHotPlatformPage(eq("boss"), any())).thenReturn(Optional.empty());
        when(busyPm.callWithHotReadOnlyTab(eq("boss"), any())).thenReturn(Optional.empty());
        var hotFetcher = new PlaywrightPlatformCommFetcher(busyPm);
        FetchedCommBatch bgUnavailable = hotFetcher.fetchPlatformCommHot("boss");
        assertEquals(PlatformCommFetcher.STATUS_BROWSER_BUSY, bgUnavailable.status(),
                "已登录热态下后台临时页暂不可用必须返回 BROWSER_BUSY，而非 SKIPPED_NOT_LOGGED_IN");
        hBusy.syncService.setCommFetcher(hotFetcher);
        hBusy.syncService.setCooldownSecondsForTest(0L);
        assertNull(hBusy.syncService.syncPlatformsQuietAuto(List.of("boss"), 30, "进页自动补拉"));
        assertEquals(30L, hBusy.syncService.consumeRecentTransientRetryDelaySeconds("boss"),
                "后台页不可用应进入 30 秒瞬时退避");
        assertEquals("FAILURE_BACKOFF",
                hBusy.syncService.inspectAutoSyncEligibility(List.of("boss"), 30).skippedReasons().get("boss"),
                "不应写入整周期 WITHIN_INTERVAL 锁死 30 分钟");

        // 3) 回归 #5 + #6：瞬时失败提示不误报“用户正在操作浏览器”，且跨平台进页触发绝不误杀其他平台的退避重试任务
        Path multiDir = java.nio.file.Files.createDirectories(tempDir.resolve("multi-retry"));
        TestHarness hMulti = createHarness(multiDir);
        PlatformCommFetcher multiFetcher = mock(PlatformCommFetcher.class);
        when(multiFetcher.isPlatformLoggedIn("boss")).thenReturn(true);
        when(multiFetcher.isPlatformHot("boss")).thenReturn(true);
        when(multiFetcher.fetchPlatformCommHot("boss"))
                .thenReturn(FetchedCommBatch.error("boss", "net::ERR_NETWORK_CHANGED"));
        when(multiFetcher.isPlatformLoggedIn("job51")).thenReturn(false);
        when(multiFetcher.isPlatformHot("job51")).thenReturn(false);
        hMulti.syncService.setCommFetcher(multiFetcher);
        hMulti.syncService.setCooldownSecondsForTest(0L);
        hMulti.syncService.saveAutoSyncConfig(CommAutoSyncConfigDto.builder()
                .syncOnPageOpen(true).periodicEnabled(true).intervalMinutes(15).avoidInterruptingUser(false).build());

        var multiScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(hMulti.syncService);
        try {
            var r1 = multiScheduler.triggerOnPageOpenAsyncDetailed();
            assertTrue(r1.triggered());
            long deadline = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < deadline && !multiScheduler.hasDeferredPageOpenSync()) {
                Thread.sleep(25L);
            }
            assertTrue(multiScheduler.hasDeferredPageOpenSync());
            String hint = multiScheduler.getDeferredHint();
            assertNotNull(hint);
            assertTrue(hint.contains("波动") || hint.contains("自动重试"), "瞬时失败提示应如实说明波动重试：" + hint);
            assertFalse(hint.contains("正在招聘浏览器中编辑或浏览"), "未开防打扰/未操作浏览器时绝不可误报用户活跃：" + hint);

            Map<String, java.util.concurrent.ScheduledFuture<?>> pending =
                    (Map<String, java.util.concurrent.ScheduledFuture<?>>) ReflectionTestUtils.getField(multiScheduler, "pendingAfterScan");
            assertNotNull(pending);
            var bossRetryFuture = pending.get("__PAGE_OPEN_RETRY__:boss");
            assertNotNull(bossRetryFuture, "Boss 瞬时失败应挂在专属平台重试 key 下");
            assertFalse(bossRetryFuture.isCancelled());

            // 随后 51job 变为可用并进页成功，绝不能取消 Boss 的待重试任务
            when(multiFetcher.isPlatformLoggedIn("job51")).thenReturn(true);
            when(multiFetcher.isPlatformHot("job51")).thenReturn(true);
            when(multiFetcher.fetchPlatformCommHot("job51"))
                    .thenReturn(new FetchedCommBatch("job51", PlatformCommFetcher.STATUS_SUCCESS, "ok", 0, List.of()));
            var r2 = multiScheduler.triggerOnPageOpenAsyncDetailed();
            assertTrue(r2.triggered());
            assertEquals(List.of("job51"), r2.eligiblePlatforms());
            long waitJob51 = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < waitJob51 && multiScheduler.isAutoSyncRunning()) {
                Thread.sleep(25L);
            }
            assertFalse(bossRetryFuture.isCancelled(), "51job 进页补拉成功绝不可取消 Boss 尚未到期的退避重试");
            assertTrue(multiScheduler.hasDeferredPageOpenSync(), "Boss 仍在退避重试中时仍应保持待补拉标记");
        } finally {
            ReflectionTestUtils.invokeMethod(multiScheduler, "shutdown");
        }

        // 4) 回归 #5b：同轮 Boss（30s）与智联（180s）同时瞬时失败时，分别挂独立平台重试 key 且延迟互不覆盖
        Path dualDir = java.nio.file.Files.createDirectories(tempDir.resolve("dual-backoff"));
        TestHarness hDual = createHarness(dualDir);
        PlatformCommFetcher dualFetcher = mock(PlatformCommFetcher.class);
        when(dualFetcher.isPlatformLoggedIn("boss")).thenReturn(true);
        when(dualFetcher.isPlatformHot("boss")).thenReturn(true);
        when(dualFetcher.isPlatformLoggedIn("zhilian")).thenReturn(true);
        when(dualFetcher.isPlatformHot("zhilian")).thenReturn(true);
        when(dualFetcher.fetchPlatformCommHot("boss"))
                .thenReturn(FetchedCommBatch.error("boss", "net::ERR_TIMED_OUT"));
        when(dualFetcher.fetchPlatformCommHot("zhilian"))
                .thenReturn(FetchedCommBatch.error("zhilian", "net::ERR_TIMED_OUT"));
        hDual.syncService.setCommFetcher(dualFetcher);
        hDual.syncService.setCooldownSecondsForTest(0L);
        hDual.syncService.saveAutoSyncConfig(CommAutoSyncConfigDto.builder()
                .syncOnPageOpen(true).periodicEnabled(true).intervalMinutes(15).avoidInterruptingUser(false).build());
        // 预设智联已连续失败 1 次，使本轮退避升至 180s，而 Boss 为首次失败 30s
        Map<String, Integer> failCounts =
                (Map<String, Integer>) ReflectionTestUtils.getField(hDual.syncService, "consecutiveAutoTransientFailures");
        assertNotNull(failCounts);
        failCounts.put("zhilian", 1);

        var dualScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(hDual.syncService);
        try {
            var dualRes = dualScheduler.triggerOnPageOpenAsyncDetailed();
            assertTrue(dualRes.triggered());
            Map<String, java.util.concurrent.ScheduledFuture<?>> dualPending =
                    (Map<String, java.util.concurrent.ScheduledFuture<?>>) ReflectionTestUtils.getField(dualScheduler, "pendingAfterScan");
            assertNotNull(dualPending);
            long dualDeadline = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < dualDeadline
                    && (!dualPending.containsKey("__PAGE_OPEN_RETRY__:boss")
                    || !dualPending.containsKey("__PAGE_OPEN_RETRY__:zhilian"))) {
                Thread.sleep(25L);
            }
            var fBoss = dualPending.get("__PAGE_OPEN_RETRY__:boss");
            var fZl = dualPending.get("__PAGE_OPEN_RETRY__:zhilian");
            assertNotNull(fBoss, "Boss 应拥有独立进页退避重试任务");
            assertNotNull(fZl, "智联应拥有独立进页退避重试任务");
            long bossSec = fBoss.getDelay(java.util.concurrent.TimeUnit.SECONDS);
            long zlSec = fZl.getDelay(java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(bossSec > 0 && bossSec <= 35, "Boss 首次瞬断退避应约为 30s，实际=" + bossSec);
            assertTrue(zlSec >= 120 && zlSec <= 185, "智联连续第 2 次瞬断退避应约为 180s，实际=" + zlSec);
        } finally {
            ReflectionTestUtils.invokeMethod(dualScheduler, "shutdown");
        }
    }

    @Test
    void localZhilian404PersistsAcrossArchiveUnarchiveAndListAndDrawerFallback(@TempDir Path tempDir) {
        TestHarness h = createHarness(tempDir);
        String keyApplied = "CCL1416523550J40890683611";
        String keyUnapplied = "CCL1416523550J40890683699";

        BossJobDataEntity appliedJob = sampleJob(112L, "zhilian", keyApplied, "四川聚优测试科技", "运维工程师", "6000-8000元");
        appliedJob.setJobUrl("https://www.zhaopin.com/jobdetail/" + keyApplied + ".htm");
        appliedJob.setJobDescription("负责系统日常运维管理。");
        BossJobDataEntity unappliedJob = sampleJob(113L, "zhilian", keyUnapplied, "未投测试科技", "系统运维", "7000-9000元");
        unappliedJob.setJobUrl("https://www.zhaopin.com/jobdetail/" + keyUnapplied + ".htm");
        unappliedJob.setJobDescription("负责服务器维护。");
        unappliedJob.setDeliveryStatus("未投递");
        h.registerPlatformJobs("zhilian", appliedJob, unappliedJob);

        // 构造真实 DataSource 驱动的 BossRecommendationService，验证岗位列表与单岗抽屉全出口
        SQLiteDataSource ds = (SQLiteDataSource) ((DataSourceTransactionManager)
                ReflectionTestUtils.getField(h.syncService, "transactionManager")).getDataSource();
        PreferenceProfileService prefSvc = mock(PreferenceProfileService.class);
        when(prefSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder().build());
        PreScreenScoringService preSvc = mock(PreScreenScoringService.class);
        JobEvaluationMapper evalMapper = mock(JobEvaluationMapper.class);
        when(evalMapper.selectList(any())).thenReturn(List.of());
        BossRecommendationService recSvc = new BossRecommendationService(null, prefSvc, preSvc, evalMapper);
        recSvc.setAdapterRegistry((PlatformJobAdapterRegistry) ReflectionTestUtils.getField(h.syncService, "adapterRegistry"));
        recSvc.setDataSourceForTesting(ds);
        ReflectionTestUtils.setField(h.syncService, "bossRecommendationService", recSvc);

        // 1) 已投递带沟通快照的智联岗：在岗位列表抽屉点「核验原页」命中 404 -> 返回 linkInvalid=true 且落库 job_link_status + snapshot
        LocalDateTime now = LocalDateTime.now().minusMinutes(5);
        ingest(h, new FetchedCommItem("zhilian", keyApplied, keyApplied, "四川聚优测试科技", "运维工程师", "6000-8000元",
                null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已投递", false, now, "刚刚", "https://www.zhaopin.com/jobdetail/" + keyApplied + ".htm", "ZHILIAN_FEEDBACK"), now);

        h.detailFetcher = () -> FetchedJobDetail.linkInvalid("原平台链接返回 404（页面不存在），未能确认停招，请前往智联核对");
        var resApplied = h.syncService.fetchLocalJobOriginalJd("zhilian", 112L, null, false);
        assertTrue(resApplied.linkInvalid(), "fetchLocalJobOriginalJd 命中 404 应返回结构化 linkInvalid=true 而非仅抛临时异常");
        assertNotNull(resApplied.item());
        assertTrue(resApplied.item().isLinkInvalid());
        assertTrue(resApplied.item().isLinkFallback());
        assertEquals("https://i.zhaopin.com/schedule", resApplied.item().getFallbackExternalUrl());

        // 2) 执行「标记已停招归档」→「取消手动归档」：重开抽屉与岗位列表仍持久保持 404 失效提示与回退链接，绝不暴露 404 原岗页
        appliedJob.setUserArchived(BossService.ARCHIVE_MANUAL_CLOSED);
        h.syncService.markSnapshotsManualClosedForLocalJob("zhilian", 112L, "手动停招");
        appliedJob.setUserArchived(BossService.ARCHIVE_NONE);
        h.syncService.clearManualClosedAvailabilityForLocalJob("zhilian", 112L);

        var reopened = recSvc.getRecommendationById("zhilian", 112L, null);
        assertNotNull(reopened);
        assertTrue(reopened.isLinkInvalid(), "取消手动归档后重开抽屉仍必须持久展示 404 失效状态");
        assertTrue(reopened.getLinkInvalidNote().contains("404"));
        assertTrue(reopened.isLinkFallback(), "取消手动归档后重开抽屉外链仍必须走回退态");
        assertEquals("https://i.zhaopin.com/schedule", reopened.getFallbackExternalUrl());

        var listItems = recSvc.listPlatformRecommendations("zhilian", null, null, null, null, null, null, null,
                false, null, "ALL", false, false, false, false, "score", 1, 20, null, null, null).getItems();
        var row112 = listItems.stream().filter(i -> Long.valueOf(112L).equals(i.getId())).findFirst().orElseThrow();
        assertTrue(row112.isLinkInvalid());
        assertTrue(row112.isLinkFallback());
        assertEquals("https://i.zhaopin.com/schedule", row112.getFallbackExternalUrl());

        // 3) 无 platform_comm_snapshot 的未投递智联岗：核验 404 同样独立落库 job_link_status 并持久生效
        var resUnapplied = h.syncService.fetchLocalJobOriginalJd("zhilian", 113L, null, false);
        assertTrue(resUnapplied.linkInvalid());
        var reopened113 = recSvc.getRecommendationById("zhilian", 113L, null);
        assertTrue(reopened113.isLinkInvalid());
        assertTrue(reopened113.isLinkFallback());
        assertEquals("https://i.zhaopin.com/schedule", reopened113.getFallbackExternalUrl());

        // 4) 自动补拉收藏 JD（autoTriggered=true）必须跳过已落库 LINK_INVALID 的岗位，不发起真浏览器请求
        java.util.concurrent.atomic.AtomicInteger autoFetchCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        h.detailFetcher = () -> {
            autoFetchCalls.incrementAndGet();
            return FetchedJobDetail.linkInvalid("should not be called");
        };
        var autoSkip = h.syncService.fetchLocalJobOriginalJd("zhilian", 113L, null, true);
        assertTrue(autoSkip.autoSkipped());
        assertEquals("LINK_INVALID", autoSkip.skipReason());
        assertEquals(0, autoFetchCalls.get(), "已持久化 404 的岗位在自动补拉时绝不应重复调用浏览器");

        // 5) 先核验 404 后新同步入库的沟通快照（以及历史 ZHILIAN_IM_DELIVERED / /im 聊天回退）必须继承 job_link_status
        ingest(h, new FetchedCommItem("zhilian", keyUnapplied, keyUnapplied, "未投测试科技", "系统运维", "7000-9000元",
                null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已投递", false, now.plusMinutes(2), "刚刚", "https://i.zhaopin.com/im?job=" + keyUnapplied, "ZHILIAN_IM_DELIVERED"), now.plusMinutes(2));
        var snap113 = h.syncService.loadLatestCommByCompositeKey().values().stream()
                .filter(s -> Long.valueOf(113L).equals(s.getMatchedSourceRowId())).findFirst().orElseThrow();
        assertEquals(PlatformCommSyncService.AVAIL_LINK_INVALID, snap113.getJobAvailabilityStatus(),
                "先核验 404 后新同步入库的沟通快照必须继承既有 job_link_status");
        assertEquals("https://i.zhaopin.com/im", snap113.getExternalUrl());
        assertFalse(snap113.isHasDirectDetailUrl());
        var reopened113WithIm = recSvc.getRecommendationById("zhilian", 113L, null);
        assertEquals("https://i.zhaopin.com/im", reopened113WithIm.getFallbackExternalUrl(),
                "ZHILIAN_IM_DELIVERED / /im 历史快照在岗位列表与抽屉同样应回退至智联聊天页");

        // 6) LINK_INVALID 岗位后续确认客观停招（STATUS_CLOSED）：必须清理 job_link_status，不再残留矛盾的「原链失效(404)」态
        com.zeqi.application.service.ZhilianService mockZlSvc = mock(com.zeqi.application.service.ZhilianService.class);
        when(mockZlSvc.markZhilianJobClosedWithoutTouchingUpdatedAt(112L)).thenReturn(true);
        ReflectionTestUtils.setField(h.syncService, "zhilianService", mockZlSvc);
        h.detailFetcher = () -> FetchedJobDetail.closed("原平台确认已停招");
        var closedRes = h.syncService.fetchLocalJobOriginalJd("zhilian", 112L, null, false);
        assertTrue(closedRes.closed());
        appliedJob.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        h.registerPlatformJobs("zhilian", appliedJob, unappliedJob);
        recSvc.setAdapterRegistry((PlatformJobAdapterRegistry) ReflectionTestUtils.getField(h.syncService, "adapterRegistry"));
        var afterClosed112 = recSvc.getRecommendationById("zhilian", 112L, null);
        assertFalse(afterClosed112.isLinkInvalid(), "确认停招后应清除 404 失效态，避免与已关闭文案矛盾");
        assertNull(afterClosed112.getLinkInvalidNote());
        assertTrue(afterClosed112.isLinkFallback(), "客观停招智联岗仍应保持回退外链");
        assertEquals("https://i.zhaopin.com/schedule", afterClosed112.getFallbackExternalUrl());

        // 7) 仅快照侧残缺纯数字键不应污染本地完好直链岗位；智联快照链接补齐自愈在写事务内同步清理 job_link_status 无自锁
        String keyHealthy = "CCL1416523550J40890683777";
        BossJobDataEntity healthyJob = sampleJob(114L, "zhilian", keyHealthy, "完好测试科技", "研发工程师", "10000-15000元");
        healthyJob.setJobUrl("https://www.zhaopin.com/jobdetail/" + keyHealthy + ".htm");
        healthyJob.setJobDescription(null);
        h.registerPlatformJobs("zhilian", appliedJob, unappliedJob, healthyJob);
        recSvc.setAdapterRegistry((PlatformJobAdapterRegistry) ReflectionTestUtils.getField(h.syncService, "adapterRegistry"));
        PlatformCommSnapshotMapper snapMapper = (PlatformCommSnapshotMapper) ReflectionTestUtils.getField(h.syncService, "snapshotMapper");
        assertNotNull(snapMapper);
        PlatformCommSnapshotEntity brokenSnap = new PlatformCommSnapshotEntity();
        brokenSnap.setPlatform("zhilian");
        brokenSnap.setExternalThreadKey("40890683777");
        brokenSnap.setExternalJobKey("40890683777");
        brokenSnap.setExternalUrl("https://www.zhaopin.com/jobdetail/40890683777.htm");
        brokenSnap.setMatchedSourceRowId(114L);
        brokenSnap.setMatchedJobKey(keyHealthy);
        brokenSnap.setCompanyName("完好测试科技");
        brokenSnap.setJobName("研发工程师");
        brokenSnap.setSalaryText("10000-15000元");
        brokenSnap.setCommStatus(PlatformCommSyncService.COMM_APPLIED);
        brokenSnap.setCommStatusLabel("已投递");
        brokenSnap.setClaimStatus(PlatformCommSyncService.CLAIM_AUTO_LINKED);
        brokenSnap.setRawSource("ZHILIAN_FEEDBACK");
        brokenSnap.setLastSyncedAt(now.plusMinutes(3));
        brokenSnap.setCreatedAt(now.plusMinutes(3));
        brokenSnap.setUpdatedAt(now.plusMinutes(3));
        snapMapper.insert(brokenSnap);
        h.detailFetcher = () -> FetchedJobDetail.linkInvalid("该智联记录缺少完整职位编号");
        var enrichBroken = h.syncService.enrichSnapshotJobDetail(brokenSnap.getId(), true);
        assertTrue(enrichBroken.linkInvalid());
        var healthyDto = recSvc.getRecommendationById("zhilian", 114L, null);
        assertFalse(healthyDto.isLinkInvalid(), "仅快照侧残缺纯数字键触发的 LINK_INVALID 绝不能污染拥有合法详情链的本地岗位");

        // 模拟历史迁移把 114 写入了 job_link_status，随后沟通同步拿到完整 CC...J... 编号在写事务内升级 -> 必须无死锁清掉 job_link_status
        com.zeqi.application.scoring.platform.SqlPlatformTableHelper.upsertJobLinkInvalid(ds, "zhilian", 114L, "历史纯数字编号不可打开");
        assertTrue(com.zeqi.application.scoring.platform.SqlPlatformTableHelper.loadJobLinkStatusForJob(ds, "zhilian", 114L).linkInvalid());
        ingest(h, new FetchedCommItem("zhilian", "40890683777", keyHealthy, "完好测试科技", "研发工程师", "10000-15000元",
                null, null, PlatformCommSyncService.COMM_APPLIED, "已投递", 0,
                "已投递", false, now.plusMinutes(4), "刚刚", "https://www.zhaopin.com/jobdetail/" + keyHealthy + ".htm", "ZHILIAN_FEEDBACK"), now.plusMinutes(4));
        assertFalse(com.zeqi.application.scoring.platform.SqlPlatformTableHelper.loadJobLinkStatusForJob(ds, "zhilian", 114L).linkInvalid(),
                "智联快照在写事务内补齐完整编号自愈时应同步清理 job_link_status 且不发生 SQLite 跨连接自锁");
    }

    @Test
    void pageOpenAutoSyncDefersDuringLazyInitOrConcurrentCasAndRetriesTransientFailure(@TempDir Path tempDir) throws Exception {
        // 1) 浏览器忙碌且正在懒初始化目标平台（eligible 暂为空）-> 必须排队顺延而非直接丢弃
        PlatformCommSyncService sync = mock(PlatformCommSyncService.class);
        when(sync.loadAutoSyncConfig()).thenReturn(CommAutoSyncConfigDto.builder()
                .syncOnPageOpen(true).periodicEnabled(true).intervalMinutes(15).avoidInterruptingUser(true).build());
        when(sync.isSyncRunning()).thenReturn(false);
        when(sync.findEligibleAutoSyncPlatforms(isNull(), eq(15))).thenReturn(List.of());
        var coordinator = new com.zeqi.worker.scheduler.PlatformMonitorCoordinator();
        assertTrue(coordinator.tryAcquireBrowserSlot("job51"));
        var pm = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        when(pm.isAnyPlatformInitializing()).thenReturn(true);

        var initScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(sync);
        ReflectionTestUtils.setField(initScheduler, "monitorCoordinator", coordinator);
        ReflectionTestUtils.setField(initScheduler, "playwrightManager", pm);
        try {
            var res = initScheduler.triggerOnPageOpenAsyncDetailed();
            assertFalse(res.triggered());
            assertTrue(res.deferred(), "平台正在懒初始化导致浏览器忙碌时必须顺延排队");
            assertEquals("DEFERRED_BROWSER_BUSY", res.reason());
            assertTrue(initScheduler.hasDeferredPageOpenSync());
        } finally {
            coordinator.releaseBrowserSlot("job51");
            ReflectionTestUtils.invokeMethod(initScheduler, "shutdown");
        }

        // 2) autoTaskActive CAS 竞争失败 -> 必须顺延排队并返回明确原因，不得静默丢弃
        PlatformCommSyncService casSync = mock(PlatformCommSyncService.class);
        when(casSync.loadAutoSyncConfig()).thenReturn(CommAutoSyncConfigDto.builder()
                .syncOnPageOpen(true).periodicEnabled(true).intervalMinutes(15).avoidInterruptingUser(false).build());
        when(casSync.isSyncRunning()).thenReturn(false);
        when(casSync.findEligibleAutoSyncPlatforms(isNull(), eq(15))).thenReturn(List.of("boss"));
        var casScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(casSync);
        ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(casScheduler, "autoTaskActive")).set(true);
        try {
            var res = casScheduler.triggerOnPageOpenAsyncDetailed();
            assertFalse(res.triggered());
            assertTrue(res.deferred(), "并发自动同步占用 autoTaskActive 时必须顺延排队");
            assertEquals("DEFERRED_CONCURRENT_AUTO_SYNC", res.reason());
            assertTrue(casScheduler.hasDeferredPageOpenSync());
        } finally {
            ReflectionTestUtils.invokeMethod(casScheduler, "shutdown");
        }

        // 3) 真实服务遇到瞬时网络失败 -> 暴露 30s 首次退避且调度器不吞成 DONE
        TestHarness h = createHarness(tempDir);
        PlatformCommFetcher flakyFetcher = mock(PlatformCommFetcher.class);
        when(flakyFetcher.isPlatformLoggedIn("job51")).thenReturn(true);
        when(flakyFetcher.isPlatformHot("job51")).thenReturn(true);
        when(flakyFetcher.fetchPlatformCommHot("job51"))
                .thenReturn(PlatformCommFetcher.FetchedCommBatch.error("job51", "net::ERR_INTERNET_DISCONNECTED"));
        h.syncService.setCommFetcher(flakyFetcher);
        h.syncService.setCooldownSecondsForTest(0L);
        h.syncService.saveAutoSyncConfig(CommAutoSyncConfigDto.builder()
                .syncOnPageOpen(true).periodicEnabled(true).intervalMinutes(15).avoidInterruptingUser(false).build());

        var retryScheduler = new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler(h.syncService);
        try {
            var res = retryScheduler.triggerOnPageOpenAsyncDetailed();
            assertTrue(res.triggered());
            assertEquals("TRIGGERED", res.reason());
            long deadline = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < deadline && !retryScheduler.hasDeferredPageOpenSync()) {
                Thread.sleep(25L);
            }
            assertTrue(retryScheduler.hasDeferredPageOpenSync(), "瞬时网络失败不得被调度器吞成 DONE，必须按退避排队重试");
        } finally {
            ReflectionTestUtils.invokeMethod(retryScheduler, "shutdown");
        }

        // 4) 热态口径（选项 1）：浏览器运行且已登录即视为热态（即使主标签页已关闭），待命未登录平台绝不放行
        var livePm = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        when(livePm.isInitialized()).thenReturn(true);
        when(livePm.isLoggedIn("boss")).thenReturn(true);
        when(livePm.isPlatformReady("boss")).thenReturn(false);
        when(livePm.isLoggedIn("zhilian")).thenReturn(false);
        var realFetcher = new com.zeqi.worker.comm.PlaywrightPlatformCommFetcher(livePm);
        assertTrue(realFetcher.isPlatformHot("boss"), "浏览器运行且已登录时，关掉主标签页仍应保持自动只读热态");
        assertFalse(realFetcher.isPlatformHot("zhilian"), "待命未登录平台绝不可被自动拉取唤醒");
    }

    private static BossJobDataEntity sampleJob(long id, String platform, String encryptId, String company, String title, String salary) {
        BossJobDataEntity j = new BossJobDataEntity();
        j.setId(id);
        j.setEncryptId(encryptId);
        j.setCompanyName(company);
        j.setJobName(title);
        j.setSalary(salary);
        j.setLocation("南宁·青秀");
        j.setObservationStatus(BossService.OBS_ACTIVE);
        j.setDeliveryStatus("已投递");
        j.setFirstSeenAt(LocalDateTime.now().minusDays(2));
        return j;
    }
}
