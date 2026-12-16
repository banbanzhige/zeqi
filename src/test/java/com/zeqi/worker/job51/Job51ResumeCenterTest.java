package com.zeqi.worker.job51;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.diagnostics.DiagnosticMode;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.ExpectationDetectionResult;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.PlatformWebReadUtils.CapturedJson;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Job51ResumeCenterTest {
    private static final String URL = "https://www.51job.com/pc/open/resumes/new";
    private static final String INTRO = "具有良好的学习能力和团队合作意识，在校期间组织多次班级活动，熟悉数据整理、办公软件与文档归档。";
    private static final String INTENTIONS = """
            [{"expectFunctionName":"招聘专员/助理","expectFunctionString":"人事","expectAreaString":"广州,深圳",
              "expectArea":"030200","salaryString":"6千-9千 × 12薪"},
             {"expectFunctionString":"物流专员/助理","expectAreaString":"广州,深圳","salaryString":"8千-1.2万"},
             {"expectFunctionName":"社区/社群运营","expectAreaString":"广州","salaryString":"面议"}]
            """;

    private static CapturedJson payload(String... items) {
        return new CapturedJson(URL, """
                {"status":"1","resultbody":{"defaultResumeId":"main","items":[%s],"total":%d}}
                """.formatted(String.join(",", items), items.length));
    }

    @Test
    void graduateWithThreeIntentionsNeedsNoEmploymentHistory() {
        var capture = payload("""
                {"resumeId":"main","accountInfo":{"topDegree":"6","topDegreeString":"本科","workYearString":"暂无工作经验",
                    "areaString":"广州","currentSituationString":"离职-周内到岗","email":"secret@example.invalid"},
                 "selfIntroduction":{"selfIntroduction":"%s"},"intentions":%s,"works":[],"projects":[],"educations":[]}
                """.formatted(INTRO, INTENTIONS));
        var resume = Job51PlatformResumeProvider.pickBestResume(List.of(capture));
        assertNotNull(resume);
        assertTrue(resume.markdown().contains("学历：本科"));
        assertTrue(resume.markdown().contains("暂无工作经验"));
        assertTrue(resume.markdown().contains("所在城市：广州"));
        assertTrue(resume.markdown().contains(INTRO));
        assertTrue(resume.markdown().contains("招聘专员/助理 · 广州,深圳 · 6千-9千 × 12薪"));
        assertFalse(resume.markdown().contains("secret"));
        assertFalse(resume.markdown().contains("## 工作经历"));

        var snapshot = Job51PlatformFeedProvider.parseExpectationResponse(capture);
        assertNotNull(snapshot);
        assertEquals(3, snapshot.items().size());
        assertFalse(snapshot.authoritativeComplete());
        var first = snapshot.items().getFirst();
        assertEquals("广州", first.cityName());
        assertEquals("job51:招聘专员/助理@广州", first.expectId());
        assertEquals(6, first.salaryMinK());
        assertEquals(9, first.salaryMaxK());
        assertEquals(8, snapshot.items().get(1).salaryMinK());
        assertEquals(12, snapshot.items().get(1).salaryMaxK());
        assertNull(snapshot.items().getLast().salaryMinK());
    }

    @Test
    void workProjectsEducationAndSkillLabelsAreReadFromSelectedResumeOnly() {
        var capture = payload("""
                {"resumeId":"other","selfIntroduction":{"selfIntroduction":"%s"},"intentions":%s}
                """.formatted(INTRO.repeat(5), INTENTIONS), """
                {"resumeId":"main","intentions":[{"expectFunctionName":"采购","expectAreaString":"成都"}],
                 "works":[{"companyName":"示例企业","position":"采购","startTime":"2021-04","endTime":"2024-08",
                            "workDescription":"负责供应商管理与采购计划"}],
                 "projects":[{"projectName":"采购流程改进","projectDescription":"统一部门采购单据"}],
                 "educations":[{"schoolName":"示例学院","degree":"5","degreeString":"本科","majorString":"物流管理"}],
                 "skills":[{"skillName":"","skillTypeString":"表格处理"}],"itSkills":[{"skillTypeString":"表格处理"}]}
                """);
        var resume = Job51PlatformResumeProvider.pickBestResume(List.of(capture));
        assertNotNull(resume);
        assertEquals("main", resume.resumeId());
        String text = resume.markdown();
        assertTrue(text.contains("示例企业 · 采购（2021-04 - 2024-08）"));
        assertTrue(text.contains("负责供应商管理与采购计划"));
        assertTrue(text.contains("统一部门采购单据"));
        assertTrue(text.contains("示例学院 · 物流管理 · 本科"));
        assertTrue(text.contains("表格处理"));
        assertEquals(text.indexOf("表格处理"), text.lastIndexOf("表格处理"));
        assertFalse(text.contains("社群运营"));
        var result = Job51PlatformFeedProvider.parseExpectationResponse(capture);
        assertEquals(1, result.items().size());
        assertEquals("采购", result.items().getFirst().positionName());
        assertFalse(result.authoritativeComplete());
    }

    @Test
    void resumeTotalsCannotRemoveDirectionsAndEmptyDefaultCannotImportOtherResume() {
        var only = payload("""
                {"resumeId":"main","intentions":[{"expectFunctionName":"店员","expectAreaString":"南宁"}]}
                """);
        var partial = Job51PlatformFeedProvider.parseExpectationResponse(only);
        assertEquals(1, partial.items().size());
        assertFalse(partial.authoritativeComplete());
        assertNull(Job51PlatformResumeProvider.pickBestResume(List.of(only)));
        var empty = payload("{\"resumeId\":\"main\",\"intentions\":[]}", "{\"intentions\":" + INTENTIONS + "}");
        var result = Job51PlatformFeedProvider.parseExpectationResponse(empty);
        assertTrue(result.isEmpty());
        assertFalse(result.authoritativeComplete());
        assertNull(Job51PlatformResumeProvider.pickBestResume(List.of(empty)));
        assertNull(Job51PlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://we.51job.com/api/recommend", only.body())));
        assertNull(Job51PlatformFeedProvider.parseExpectationResponse(new CapturedJson(URL,
                only.body().replace("\"status\":\"1\"", "\"status\":\"0\""))));
        assertNull(Job51PlatformResumeProvider.parseResumeResponse(new CapturedJson(URL,
                "{\"status\":\"1\",\"resultbody\":{\"status\":\"0\",\"items\":[{\"works\":[{\"position\":\"文员\"}]}]}}")));
    }

    @Test
    void visibleCardsPreserveTitlesAndHandleLineBreaksWithoutFieldLabels() {
        var items = Job51ResumePage.parseCards("""
                招聘专员/助理 全职
                6千-9千 × 12薪　广州,深圳　行业不限
                物流专员/助理
                全职
                7千-8千 × 12薪
                广州,深圳
                货运/物流/仓储
                社区/社群运营全职
                7千-8千 × 12薪 广州,深圳 零售
                """);
        assertEquals(3, items.size());
        assertEquals("招聘专员/助理", items.getFirst().positionName());
        assertEquals(9, items.getFirst().salaryMaxK());
        assertEquals("广州", items.get(1).cityName());
        assertEquals("社区/社群运营", items.getLast().positionName());
        var alias = Job51ResumePage.parseCards("门店采购助理（采购助理）\n全职\n6千-9千 × 12薪\n广州").getFirst();
        assertEquals("job51:采购助理@广州", alias.expectId());
        assertTrue(alias.expectLabel().contains("门店采购助理（采购助理）"));
        assertTrue(Job51ResumePage.parseCards("求职意向\n工作经历\n添加\n推荐职位(北京)").isEmpty());
    }

    @Test
    void redirectToModernCenterUsesModernContainersAndRejectsForeignPages() {
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.51job.com/resume/center?lang=c", "https://www.51job.com/resume/center");
        when(page.evaluate(anyString(), anyList())).thenAnswer(invocation -> {
            List<String> selectors = invocation.getArgument(1);
            return selectors.contains("#app") ? List.of(List.of("2021.04 - 2024.08", "负责日常采购业务，" + INTRO)) : List.of();
        });
        assertNotNull(Job51ResumePage.readText(page));
        when(page.url()).thenReturn("https://example.invalid/resume/center");
        assertNull(Job51ResumePage.readText(page));
        when(page.url()).thenReturn("https://www.51job.com/pc/search");
        assertNull(Job51ResumePage.readText(page));
    }

    @Test
    void challengeOnFallbackStopsWithoutTryingTheNextPage() {
        var manager = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        var location = new AtomicReference<>("about:blank");
        when(manager.isLoggedIn("51job")).thenReturn(true);
        when(page.url()).thenAnswer(invocation -> location.get());
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(invocation -> {
            String url = invocation.getArgument(0);
            if (url.contains("/resume/center")) location.set("https://www.51job.com/captcha");
            throw new PlaywrightException("navigation timeout");
        });
        when(manager.<ExpectationDetectionResult>callWithReadOnlyTab(eq("51job"), any()))
                .thenAnswer(invocation -> invocation.<Function<Page, ExpectationDetectionResult>>getArgument(1).apply(page));
        var provider = new Job51PlatformFeedProvider(manager);
        var cooldown = mock(PlatformRiskCooldown.class);
        ReflectionTestUtils.setField(provider, "platformRiskCooldown", cooldown);
        assertEquals("RISK_PAUSED", provider.detectExpectations("job51").status());
        verify(page, times(2)).navigate(anyString(), any(Page.NavigateOptions.class));
        verify(cooldown).recordPause(eq("job51"), any());
    }

    @Test
    void resumeDiagnosticsOnlyContainCountersInDetailedMode() throws Exception {
        var diagnostics = new BrowserDiagnosticsService();
        var provider = new Job51PlatformResumeProvider(null);
        ReflectionTestUtils.setField(provider, "diagnosticsService", diagnostics);
        ReflectionTestUtils.invokeMethod(provider, "recordReadResult", "DOM", 2, INTRO);
        assertTrue(diagnostics.getRecentEvents(1).isEmpty());
        diagnostics.setMode(DiagnosticMode.DETAILED);
        ReflectionTestUtils.invokeMethod(provider, "recordReadResult", "DOM", 2, INTRO);
        var event = diagnostics.getRecentEvents(1).getFirst();
        assertEquals("JOB51_RESUME_DOM", event.code());
        assertFalse(event.toString().contains(INTRO));
        assertEquals(2, event.meta().size());
    }
}
