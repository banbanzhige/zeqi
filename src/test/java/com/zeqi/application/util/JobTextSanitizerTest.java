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
    void cleansZhilianHtmlTagsAndMalformedClosingTagsWhilePreservingParagraphs() {
        String raw = "<div> 需要有xxx经验，具备xxx能力。< /div>"
                + "<p class=\"desc\">1. 熟悉 Linux<br/>2. 熟悉&nbsp;Docker &amp; K8s</p>"
                + "<ul><li><b>加粗要求</b>：支持 7x24 值守</li></ul>"
                + "<style>.x{color:red}</style><script>alert(1)</script><!-- comment -->";

        String cleaned = JobTextSanitizer.cleanRichText(raw);

        assertEquals(
                "需要有xxx经验，具备xxx能力。\n\n1. 熟悉 Linux\n2. 熟悉 Docker & K8s\n\n加粗要求：支持 7x24 值守",
                cleaned
        );
        // 幂等性校验
        assertEquals(cleaned, JobTextSanitizer.cleanRichText(cleaned));
    }

    @Test
    void preservesTechnicalAngleBracketsAndComparisons() {
        String technical = "需要熟悉 List<String>、Map<K,V>、C++ <T>，接口延迟 < 50ms，经验 <= 3年，满足 a < b > c";
        assertEquals(technical, JobTextSanitizer.cleanRichText(technical));
    }

    @Test
    void zhilianInitialStateDetailAndHistoricalAdapterReadPathBothCleanHtml() {
        String initialStateJson = """
                {
                  "detailedPosition": {
                    "description": "<div> 负责核心系统运维< /div><p>熟悉&nbsp;Linux<br>与容器化</p>"
                  },
                  "detailedCompany": {
                    "companyDescription": "<p>专注企业级云服务</p>"
                  }
                }
                """;
        ZhiLian.ZhilianDetailDraft draft = ZhiLian.parseDetailInitialState(initialStateJson);
        assertNotNull(draft);
        assertEquals("负责核心系统运维\n\n熟悉 Linux\n与容器化", draft.jobDescription());
        assertEquals("专注企业级云服务", draft.introduce());

        // 单岗按需拉取 DOM 回退路径同样清洗 HTML
        var detail = PlaywrightPlatformCommFetcher.parseSingleJobDetailDom(
                ScoringModels.PLATFORM_ZHILIAN,
                Map.of(
                        "jobName", "运维工程师",
                        "jobDescription", "<div> 具备排查能力。< /div>"
                ),
                "https://www.zhaopin.com/jobdetail/CC123456.htm",
                "CC123456"
        );
        assertEquals("SUCCESS", detail.status());
        assertEquals("具备排查能力。", detail.jobDescription());

        // 历史库已存的带 HTML 老记录在读取转换为 CanonicalJob 时自动清洗，不改数据库
        ZhilianJobDataEntity legacy = new ZhilianJobDataEntity();
        legacy.setId(9L);
        legacy.setJobId("CC123456");
        legacy.setJobTitle("运维工程师");
        legacy.setCompanyName("测试科技");
        legacy.setJobDescription("<div> 老库未清洗 JD< /div>");
        legacy.setIntroduce("<p>老库简介</p>");
        var canonical = ZhilianPlatformJobAdapter.toCanonical(legacy);
        assertEquals("老库未清洗 JD", canonical.getJobDescription());
        assertEquals("老库简介", canonical.getIntroduce());
    }
}
