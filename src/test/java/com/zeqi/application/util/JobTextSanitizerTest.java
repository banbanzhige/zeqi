package com.zeqi.application.util;

import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import com.zeqi.worker.zhilian.ZhiLian;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JobTextSanitizerTest {

    @Test
    void cleansZhilianHtmlTagsMalformedClosingTagsAndTablesWhilePreservingParagraphs() {
        String raw = "<div> 需要有xxx经验，具备xxx能力。< /div>"
                + "<p class=\"desc\">1. 熟悉 Linux<br/>2. 熟悉&nbsp;Docker &amp; K8s</p>"
                + "<ul><li><b>加粗要求</b>：支持 7x24 值守</li></ul>"
                + "<table><tr><th>岗位</th><th>技能</th></tr><tr><td>运维</td><td>Linux</td></tr></table>"
                + "<style>.x{color:red}</style><script>alert(1)</script><!-- comment -->";

        String cleaned = JobTextSanitizer.cleanRichText(raw);

        assertEquals(
                "需要有xxx经验，具备xxx能力。\n\n1. 熟悉 Linux\n2. 熟悉 Docker & K8s\n\n加粗要求：支持 7x24 值守\n\n岗位 技能\n\n运维 Linux",
                cleaned
        );
        assertEquals(cleaned, JobTextSanitizer.cleanRichText(cleaned));
    }

    @Test
    void preservesTechnicalAngleBracketsAndComparisons() {
        String technical = "需要熟悉 List<String>、Map<K,V>、C++ <T>，接口延迟 < 50ms，经验 <= 3年，满足 a < b > c";
        assertEquals(technical, JobTextSanitizer.cleanRichText(technical));
    }

    @Test
    void singlePassZhilianPipelinePreservesEscapedHtmlTagsAndCleansLegacyDbRows() {
        // P2-5 回归：原文含转义 HTML 标签示例（如前端岗位 JD 写「熟悉 &lt;span&gt;、&lt;div&gt; 标签」），
        // 经 parseDetailInitialState -> 存储 -> ZhilianPlatformJobAdapter.toCanonical 全链路仅清洗一次，绝不因二次清洗丢字
        String initialStateJson = """
                {
                  "detailedPosition": {
                    "description": "<div> 负责前端页面开发，熟悉 &lt;span&gt;、&lt;div&gt; 标签< /div><p>熟悉&nbsp;Linux<br>与容器化</p>"
                  },
                  "detailedCompany": {
                    "companyDescription": "<p>专注企业级云服务</p>"
                  }
                }
                """;
        ZhiLian.ZhilianDetailDraft draft = ZhiLian.parseDetailInitialState(initialStateJson);
        assertNotNull(draft);

        String zhilianJobNumber = "CC123456789J90000000001";
        String zhilianDetailUrl = "https://www.zhaopin.com/jobdetail/" + zhilianJobNumber + ".htm";

        ZhilianJobDataEntity stored = new ZhilianJobDataEntity();
        stored.setId(9L);
        stored.setJobId(zhilianJobNumber);
        stored.setJobTitle("前端开发工程师");
        stored.setCompanyName("测试科技");
        stored.setJobDescription(draft.jobDescription());
        stored.setIntroduce(draft.introduce());

        var canonical = ZhilianPlatformJobAdapter.toCanonical(stored);
        assertEquals("负责前端页面开发，熟悉 <span>、<div> 标签\n\n熟悉 Linux\n与容器化", canonical.getJobDescription());
        assertEquals("专注企业级云服务", canonical.getIntroduce());

        // 单岗按需拉取空 HTML 占位（仅含空 div）必须被判为无有效正文；正常 HTML 正文经 Adapter 统一单次清洗
        var emptyHtmlDetail = PlaywrightPlatformCommFetcher.parseSingleJobDetailDom(
                ScoringModels.PLATFORM_ZHILIAN,
                Map.of("jobName", "运维工程师", "jobDescription", "<div> &nbsp; < /div>"),
                zhilianDetailUrl,
                zhilianJobNumber
        );
        assertNotEquals("SUCCESS", emptyHtmlDetail.status());
        assertTrue(emptyHtmlDetail.message().contains("有效的 JD 正文"), emptyHtmlDetail.message());

        var validDetail = PlaywrightPlatformCommFetcher.parseSingleJobDetailDom(
                ScoringModels.PLATFORM_ZHILIAN,
                Map.of("jobName", "运维工程师", "jobDescription", "<div> 熟悉 &lt;div&gt; 排查。< /div>"),
                zhilianDetailUrl,
                zhilianJobNumber
        );
        assertEquals("SUCCESS", validDetail.status());
        ZhilianJobDataEntity fetchedRow = new ZhilianJobDataEntity();
        fetchedRow.setId(10L);
        fetchedRow.setJobId(zhilianJobNumber);
        fetchedRow.setJobDescription(validDetail.jobDescription());
        assertEquals("熟悉 <div> 排查。", ZhilianPlatformJobAdapter.toCanonical(fetchedRow).getJobDescription());
    }

    @Test
    void zhilianUpdateDetailFieldsNeverOverwritesValidJdWithEmptyHtmlContainer() {
        var configMapper = org.mockito.Mockito.mock(com.zeqi.application.mapper.ZhilianConfigMapper.class);
        var optionMapper = org.mockito.Mockito.mock(com.zeqi.application.mapper.ZhilianOptionMapper.class);
        var jobMapper = org.mockito.Mockito.mock(com.zeqi.application.mapper.ZhilianJobDataMapper.class);
        var service = new com.zeqi.application.service.ZhilianService(configMapper, optionMapper, jobMapper, null);

        ZhilianJobDataEntity existing = new ZhilianJobDataEntity();
        existing.setId(42L);
        existing.setJobId("CC999999");
        existing.setJobDescription("<p>原有有效岗位职责描述，要求熟悉 Linux 与容器化</p>");
        existing.setIntroduce("<p>原有公司简介</p>");
        org.mockito.Mockito.when(jobMapper.selectById(42L)).thenReturn(existing);

        // 新抓回空 HTML 占位容器 -> 绝不能覆盖已有有效 JD，也不应误标为已核验活跃
        service.updateDetailFields(42L, "<div>&nbsp;<br/></div>", null, "<p>&nbsp;</p>",
                null, null, null, null, null, null);

        var captor = org.mockito.ArgumentCaptor.forClass(ZhilianJobDataEntity.class);
        org.mockito.Mockito.verify(jobMapper).updateById(captor.capture());
        ZhilianJobDataEntity upd = captor.getValue();
        assertNull(upd.getJobDescription(), "空 HTML 容器绝不能覆盖已有有效岗位描述");
        assertNull(upd.getIntroduce(), "空 HTML 容器绝不能覆盖已有有效公司简介");
        assertNull(upd.getLastVerifiedActiveAt(), "仅有空 HTML 占位时不应将岗位误标为已核验活跃");
    }

    @Test
    void decodesGxrcNumericHtmlEntitiesInCollectorAndLegacyDbRows() {
        assertEquals("5-10K·13薪", com.zeqi.worker.gxrc.GxrcCollector.stripHtml("5-10K&#183;13薪"));
        assertEquals("8-12K·14薪", JobTextSanitizer.decodeHtmlEntities("8-12K&middot;14薪"));

        var entity = new com.zeqi.application.gxrc.entity.GxrcJobEntity();
        entity.setId(7L);
        entity.setJobKey("gxrc:abc123");
        entity.setJobName("平台运营&#183;电商");
        entity.setCompanyName("A&amp;B 科技");
        entity.setSalary("5-10K&#183;13薪");
        entity.setLocation("南宁&#183;良庆区");
        var canonical = com.zeqi.application.scoring.platform.GxrcPlatformJobAdapter.toCanonical(entity);
        assertEquals("平台运营·电商", canonical.getJobName());
        assertEquals("A&B 科技", canonical.getCompanyName());
        assertEquals("5-10K·13薪", canonical.getSalary());
        assertEquals("南宁·良庆区", canonical.getLocation());

        // 51job 等其他平台历史数据中的 &amp; 实体也在适配器层单遍解码
        var job51 = new com.zeqi.application.entity.Job51Entity();
        job51.setJobId(89L);
        job51.setCompName("测试餐饮&amp;零售");
        job51.setJobTitle("市场运营");
        job51.setJobDescription("负责咖啡饮品&amp;DP 业务增长");
        var job51Canonical = com.zeqi.application.scoring.platform.Job51PlatformJobAdapter.toCanonical(job51);
        assertEquals("测试餐饮&零售", job51Canonical.getCompanyName());
        assertEquals("负责咖啡饮品&DP 业务增长", job51Canonical.getJobDescription());
    }

    @Test
    void normalizesDirtyDistrictBuildingAndFalseRedactedProjectRole() {
        // 重复行政区与纯行业短词清洗
        assertEquals(
                "桃源路69号广西自治区财政大厦",
                com.zeqi.application.scoring.service.GeoLocationService.extractBuildingOrLandmark(
                        "南宁青秀区青秀区桃源路69号广西自治区财政大厦", "南宁", "青秀区"
                )
        );
        assertEquals(
                "",
                com.zeqi.application.scoring.service.GeoLocationService.extractBuildingOrLandmark(
                        "日化", "广州", "天河区"
                )
        );
        // 城市后缀归一：南宁市 -> 南宁
        var gxrcCityOnly = new com.zeqi.application.entity.BossJobDataEntity();
        gxrcCityOnly.setLocation("南宁市");
        assertEquals("南宁", com.zeqi.application.scoring.service.MarketInsightService.extractDistrict(gxrcCityOnly));

        // 简历项目角色误脱敏占位符清理
        assertEquals("", com.zeqi.application.scoring.service.ResumeParserService.sanitizeProjectRole("[已脱敏姓名]"));
        assertEquals("电商店长", com.zeqi.application.scoring.service.ResumeParserService.sanitizeProjectRole("电商店长"));
    }
}
