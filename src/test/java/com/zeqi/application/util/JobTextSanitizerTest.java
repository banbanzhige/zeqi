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
}
