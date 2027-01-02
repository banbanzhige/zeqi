package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.AiEntity;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.controller.ResumeController;
import com.zeqi.application.scoring.dto.Phase3Models.ResumeKeywordAlignmentDto;
import com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto;
import com.zeqi.application.scoring.dto.Phase3Models.ResumeTailorPackDto;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeDraftDto;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeProjectDto;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.UserResumeEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.mapper.UserResumeMapper;
import com.zeqi.application.scoring.service.AiDeepAnalysisService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeDocumentExtractor;
import com.zeqi.application.scoring.service.ResumeParserService;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import com.zeqi.application.scoring.service.ResumeTailorService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.UserResumeService;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.worker.boss.Boss;
import com.microsoft.playwright.Page;
import org.apache.ibatis.mapping.Environment;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 简历档案中心 R1 全场景自动化测试：
 * - PDFBox 提取（文字型 / 扫描件判定 / 加密拒绝）
 * - JDK 原生 DOCX XML 提取（段落 / 表格 / 文本框 / mc:Fallback 去重）
 * - 魔数校验、.doc 拒绝、路径穿越 ZIP 防护、XXE DOCTYPE 防护、UTF-8 BOM 与 GB18030 解码
 * - ResumeSanitizer 增强脱敏（不误伤项目日期与技术词）
 * - ResumeParserService 双轨解析（AI JSON + 修复重试 + 枚举强校验 + 二次脱敏 + 0-Key 本地跨行业兜底）
 * - UserResumeService 端到端落盘、SHA-256 重复复用、不污染 profile_input_hash、安全删除保留 resume_text
 */
class ResumeCenterTest {

    @TempDir
    Path tempDir;

    private final ResumeDocumentExtractor extractor = new ResumeDocumentExtractor();

    @Test
    void pdfExtractionDetectsTextPagesScannedImageAndEncryptedPdf() throws Exception {
        // 1. 合法 2 页文字 PDF
        Path textPdf = tempDir.resolve("text_resume.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int p = 1; p <= 2; p++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(font, 11);
                    cs.newLineAtOffset(50, 720);
                    cs.showText("Page " + p + " Senior Software Engineer - Java Spring Boot Python RAG Docker");
                    cs.newLineAtOffset(0, -18);
                    cs.showText("Project Experience 2022.06 - 2025.03 High-throughput microservice gateway");
                    cs.endText();
                }
            }
            doc.save(textPdf.toFile());
        }

        ResumeDocumentExtractor.ExtractionResult ok = extractor.validateAndExtract(textPdf, "sample.pdf");
        assertEquals(ResumeModels.EXT_PDF, ok.fileExt());
        assertEquals(2, ok.pageCount());
        assertEquals(ResumeModels.EXTRACT_OK, ok.extractionStatus());
        assertTrue(ok.effectiveCharCount() >= 50);
        assertTrue(ok.rawText().contains("Spring Boot"));
        assertTrue(ok.rawText().contains("Page 2"));

        // 2. 纯图形 / 无文字扫描件 PDF
        Path scannedPdf = tempDir.resolve("scanned.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.moveTo(40, 40);
                cs.lineTo(240, 240);
                cs.stroke();
            }
            doc.save(scannedPdf.toFile());
        }

        ResumeDocumentExtractor.ExtractionResult scanned = extractor.validateAndExtract(scannedPdf, "scanned.pdf");
        assertEquals(1, scanned.pageCount());
        assertEquals(ResumeModels.EXTRACT_SCANNED_IMAGE_ONLY, scanned.extractionStatus());
        assertTrue(scanned.effectiveCharCount() < 50);
        assertFalse(scanned.warnings().isEmpty());

        Path shortPdf = tempDir.resolve("short.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                cs.newLineAtOffset(50, 720);
                cs.showText("Qualified welder and technician");
                cs.endText();
            }
            doc.save(shortPdf.toFile());
        }
        var shortText = extractor.validateAndExtract(shortPdf, "short.pdf");
        assertEquals(ResumeModels.EXTRACT_OK, shortText.extractionStatus());
        assertTrue(shortText.rawText().contains("welder"));
        assertTrue(shortText.warnings().getFirst().contains("文字较少"));

        // 3. 加密受保护 PDF
        Path encryptedPdf = tempDir.resolve("encrypted.pdf");
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            StandardProtectionPolicy policy = new StandardProtectionPolicy("owner123", "user123", new AccessPermission());
            policy.setEncryptionKeyLength(128);
            doc.protect(policy);
            doc.save(encryptedPdf.toFile());
        }

        IllegalArgumentException encEx = assertThrows(
                IllegalArgumentException.class,
                () -> extractor.validateAndExtract(encryptedPdf, "encrypted.pdf")
        );
        assertTrue(encEx.getMessage().contains("加密"), "加密 PDF 应给出清晰提示: " + encEx.getMessage());
    }

    @Test
    void docxExtractionPreservesOrderAcrossParagraphTableTextboxAndDeduplicatesMcFallback() throws Exception {
        String documentXml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                            xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006"
                            xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"
                            xmlns:v="urn:schemas-microsoft-com:vml">
                  <w:body>
                    <w:p><w:r><w:t>求职意向：AI应用开发</w:t></w:r></w:p>
                    <w:tbl>
                      <w:tr>
                        <w:tc><w:p><w:r><w:t>2022.06 - 2025.03</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>择栖科技</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>高级后端工程师</w:t></w:r></w:p></w:tc>
                      </w:tr>
                    </w:tbl>
                    <w:p>
                      <w:r>
                        <mc:AlternateContent>
                          <mc:Choice Requires="wps">
                            <w:drawing>
                              <wps:txbx>
                                <w:txbxContent>
                                  <w:p><w:r><w:t>核心技能：Java Spring Boot RAG</w:t></w:r></w:p>
                                </w:txbxContent>
                              </wps:txbx>
                            </w:drawing>
                          </mc:Choice>
                          <mc:Fallback>
                            <w:pict>
                              <v:shape>
                                <v:textbox>
                                  <w:txbxContent>
                                    <w:p><w:r><w:t>核心技能：Java Spring Boot RAG</w:t></w:r></w:p>
                                  </w:txbxContent>
                                </v:textbox>
                              </v:shape>
                            </w:pict>
                          </mc:Fallback>
                        </mc:AlternateContent>
                      </w:r>
                    </w:p>
                    <w:p><w:r><w:t>教育背景：本科 计算机科学</w:t></w:r></w:p>
                  </w:body>
                </w:document>
                """;

        Path docx = tempDir.resolve("sample.docx");
        Files.write(docx, buildZipBytes("word/document.xml", documentXml.getBytes(StandardCharsets.UTF_8)));

        ResumeDocumentExtractor.ExtractionResult res = extractor.validateAndExtract(docx, "sample.docx");
        assertEquals(ResumeModels.EXT_DOCX, res.fileExt());
        assertEquals(ResumeModels.EXTRACT_OK, res.extractionStatus());
        String text = res.rawText();
        assertTrue(text.contains("求职意向：AI应用开发"));
        assertTrue(text.contains("2022.06 - 2025.03 | 择栖科技 | 高级后端工程师"));
        assertTrue(text.contains("教育背景：本科 计算机科学"));

        String textboxMarker = "核心技能：Java Spring Boot RAG";
        int first = text.indexOf(textboxMarker);
        int last = text.lastIndexOf(textboxMarker);
        assertTrue(first >= 0, "文本框内容不能丢失");
        assertEquals(first, last, "mc:Fallback 重复块必须被跳过，不能重复提取");
        assertTrue(text.indexOf("求职意向") < text.indexOf("择栖科技"));
        assertTrue(text.indexOf("择栖科技") < first);
        assertTrue(first < text.indexOf("教育背景"));
    }

    @Test
    void securityRejectsForgedMagicBytesLegacyDocPathTraversalXxeAndSupportsUtf8AndGb18030() throws Exception {
        // 1. 伪造 .pdf 后缀的 PE 可执行文件头
        Path fakePdf = tempDir.resolve("fake.pdf");
        Files.write(fakePdf, new byte[]{'M', 'Z', 0x50, 0x00, 0x01, 0x02});
        assertThrows(IllegalArgumentException.class, () -> extractor.validateAndExtract(fakePdf, "fake.pdf"));

        // 2. 老版 .doc 后缀 & OLE2 魔数
        Path oldDoc = tempDir.resolve("legacy.doc");
        Files.write(oldDoc, new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1});
        IllegalArgumentException docEx = assertThrows(
                IllegalArgumentException.class,
                () -> extractor.validateAndExtract(oldDoc, "legacy.doc")
        );
        assertTrue(docEx.getMessage().contains(".docx"));

        // 3. 路径穿越 ZIP
        Path traversalDocx = tempDir.resolve("traversal.docx");
        Files.write(traversalDocx, buildZipBytes("../evil.xml", "<a/>".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> extractor.validateAndExtract(traversalDocx, "traversal.docx"));

        // 4. XXE DOCTYPE 攻击载荷
        String xxeXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body>
                </w:document>
                """;
        Path xxeDocx = tempDir.resolve("xxe.docx");
        Files.write(xxeDocx, buildZipBytes("word/document.xml", xxeXml.getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> extractor.validateAndExtract(xxeDocx, "xxe.docx"));

        // 5. 含 NUL 字节的伪造 .txt
        Path binaryTxt = tempDir.resolve("bin.txt");
        Files.write(binaryTxt, new byte[]{'h', 'i', 0x00, 'x'});
        assertThrows(IllegalArgumentException.class, () -> extractor.validateAndExtract(binaryTxt, "bin.txt"));

        // 6. UTF-8 BOM Markdown 与 GB18030 纯文本正常提取
        Path bomMd = tempDir.resolve("bom.md");
        byte[] bomContent = ("\uFEFF# 个人简历\n5年数据分析与产品经理经验").getBytes(StandardCharsets.UTF_8);
        Files.write(bomMd, bomContent);
        ResumeDocumentExtractor.ExtractionResult mdRes = extractor.validateAndExtract(bomMd, "bom.md");
        assertEquals(ResumeModels.EXTRACT_OK, mdRes.extractionStatus());
        assertTrue(mdRes.rawText().startsWith("# 个人简历"));

        Path gbkTxt = tempDir.resolve("gbk.txt");
        Files.write(gbkTxt, "本科学历，熟悉财务分析、Excel 与 ERP 核算".getBytes(Charset.forName("GB18030")));
        ResumeDocumentExtractor.ExtractionResult txtRes = extractor.validateAndExtract(gbkTxt, "gbk.txt");
        assertEquals(ResumeModels.EXTRACT_OK, txtRes.extractionStatus());
        assertTrue(txtRes.rawText().contains("财务分析"));
    }

    @Test
    void enhancedSanitizerMasksResumePiiWithoutTouchingProjectDatesOrSectionTitles() {
        String raw = """
                林清远
                姓名：林清远  出生年月：1997.08  籍贯：广西南宁  政治面貌：中共党员
                手机：138-0013-8000 | 邮箱：linqy@example.com | 微信：linqy_dev99
                身份证：45010319970812345X | 现居地址：南宁市青秀区民族大道128号
                工作经历：
                2022.06 - 2025.03 择栖科技 Java 后端工程师
                负责 Spring Boot / Redis / RAG 高并发服务设计与落地，QPS 提升 300%。
                """;

        ResumeSanitizer.SanitizeReport report = ResumeSanitizer.sanitizeResumeWithReport(raw);
        String out = report.sanitizedText();
        assertFalse(out.contains("林清远"));
        assertFalse(out.contains("1997.08"));
        assertFalse(out.contains("广西南宁"));
        assertFalse(out.contains("中共党员"));
        assertFalse(out.contains("138-0013-8000"));
        assertFalse(out.contains("linqy@example.com"));
        assertFalse(out.contains("linqy_dev99"));
        assertFalse(out.contains("45010319970812345X"));
        assertFalse(out.contains("民族大道128号"));

        // 项目时间段与技术名词必须完好保留
        assertTrue(out.contains("2022.06 - 2025.03"), "项目时间段不能被误脱敏: " + out);
        assertTrue(out.contains("Spring Boot"));
        assertTrue(out.contains("RAG"));
        assertTrue(out.contains("300%"));

        assertTrue(report.summary().getTotalMasked() >= 8);
        assertEquals(1, report.summary().getPhoneCount());
        assertEquals(1, report.summary().getEmailCount());
        assertEquals(1, report.summary().getIdCardCount());
        assertEquals(1, report.summary().getMessagingCount());
        assertTrue(report.summary().getAddressCount() >= 1);
        assertTrue(report.summary().getPersonalInfoCount() >= 4);

        // 顶部常规标题（如“个人简历”）不应被误当作姓名脱敏
        ResumeSanitizer.SanitizeReport titleReport = ResumeSanitizer.sanitizeResumeWithReport("个人简历\n本科 3年产品经理经验");
        assertTrue(titleReport.sanitizedText().contains("个人简历"));
        assertEquals(0, titleReport.summary().getPersonalInfoCount());

        for (String header : List.of("# 林清远", "**林清远**", "| 姓名 | 林清远 |", "**姓名**：林清远", "姓名\t林清远")) {
            String sanitized = ResumeSanitizer.sanitizeForExternalAi(header + "\n## 工作经历\n焊接工艺");
            assertFalse(sanitized.contains("林清远"), header);
            assertTrue(sanitized.contains("[已脱敏姓名]"));
            assertTrue(sanitized.contains("焊接工艺"));
            assertEquals(sanitized, ResumeSanitizer.sanitizeForExternalAi(sanitized));
        }
        for (String skill : List.of("雅思", "托福", "焊接", "支教")) {
            assertEquals(skill, ResumeSanitizer.sanitizeField(skill));
        }
    }

    @Test
    void dualTrackParserEnforcesStrictEnumsRepairRetryResanitizationAndLocalFallback() {
        ConfigService configService = mock(ConfigService.class);
        when(configService.getConfigValue("BASE_URL")).thenReturn("https://api.example.com/v1");
        when(configService.getConfigValue("API_KEY")).thenReturn("sk-test");
        when(configService.getConfigValue("MODEL")).thenReturn("gpt-test");

        ResumeParserService parser = new ResumeParserService(null, configService);

        // 1. 首次返回损坏 JSON，重试 1 次后返回带代码块 + 非法枚举 + 重复技能 + 漏网手机号的 JSON
        AtomicInteger callCount = new AtomicInteger(0);
        parser.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            if (callCount.incrementAndGet() == 1) {
                return new AiService.AiChatResult("抱歉，解析如下（非合法JSON）", "gpt-test", "/chat/completions", 10, 10, 20, 50);
            }
            String fencedJson = """
                    ```json
                    {
                      "userDegree": "超级博士后",
                      "yearsOfExperience": 4,
                      "suggestedTargetLevels": ["INVALID_LEVEL", "MID", "mid"],
                      "suggestedTargetRoles": ["AI应用开发", "Java后端"],
                      "coreSkills": ["Java", "java", "Spring Boot", "RAG"],
                      "bonusSkills": ["spring boot", "Docker", "Kubernetes"],
                      "homeCity": "南宁市",
                      "expectedSalaryMinK": 25,
                      "expectedSalaryMaxK": 18,
                      "summaryText": "4年研发经验，联系13912345678",
                      "structuredMarkdown": "## 核心经历\\n负责 RAG 系统，邮箱 leak@test.com",
                      "projects": [
                        {
                          "name": "择栖智能匹配平台",
                          "period": "2024.01 - 2025.03",
                          "role": "核心开发",
                          "techStack": ["Java", "RAG"],
                          "highlights": ["支撑 5000+ 岗位预筛"]
                        }
                      ]
                    }
                    ```
                    """;
            return new AiService.AiChatResult(fencedJson, "gpt-test", "/chat/completions", 100, 100, 200, 120);
        });

        ResumeParserService.ParseResult aiResult = parser.parse("已脱敏简历正文", true);
        assertEquals(2, callCount.get(), "损坏 JSON 应自动触发 1 次修复重试");
        assertEquals(ResumeModels.PARSE_AI_STRUCTURED, aiResult.parseMode());
        ParsedResumeDraftDto draft = aiResult.draft();
        assertEquals("博士", draft.getUserDegree(), "含博士字样归一化为合法白名单值");
        assertEquals(List.of("MID"), draft.getSuggestedTargetLevels(), "非法枚举值必须过滤且去重");
        assertEquals(List.of("Java", "Spring Boot", "RAG"), draft.getCoreSkills(), "核心技能忽略大小写去重");
        assertEquals(List.of("Docker", "Kubernetes"), draft.getBonusSkills(), "加分技能自动剔除核心技能重复项");
        assertEquals("南宁", draft.getHomeCity());
        assertEquals(18, draft.getExpectedSalaryMinK());
        assertEquals(25, draft.getExpectedSalaryMaxK());
        assertFalse(draft.getSummaryText().contains("13912345678"), "summaryText 必须二次脱敏");
        assertFalse(draft.getStructuredMarkdown().contains("leak@test.com"), "structuredMarkdown 必须二次脱敏");
        assertEquals(1, draft.getProjects().size());

        // 2. AI 抛异常时自动无感降级为 LOCAL_RULE，且覆盖跨行业词典（非仅程序员）
        parser.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            throw new RuntimeException("simulated upstream timeout");
        });
        String crossIndustryResume = """
                求职意向：产品经理 / 商业分析
                期望城市：杭州
                学历：硕士研究生
                4年互联网产品与数据分析经验，熟练使用 Figma、Axure、SQL、Tableau，曾研究 Google 增长策略。
                """;
        ResumeParserService.ParseResult fallback = parser.parse(crossIndustryResume, true);
        assertEquals(ResumeModels.PARSE_LOCAL_RULE, fallback.parseMode());
        assertTrue(fallback.aiFailed());
        assertFalse(parser.parse(crossIndustryResume, false).aiFailed());
        assertEquals("硕士", fallback.draft().getUserDegree());
        assertEquals(4, fallback.draft().getYearsOfExperience());
        assertEquals(List.of("MID"), fallback.draft().getSuggestedTargetLevels());
        assertEquals("杭州", fallback.draft().getHomeCity());
        assertTrue(fallback.draft().getSuggestedTargetRoles().contains("产品经理"));
        assertTrue(fallback.draft().getCoreSkills().contains("Figma"));
        assertTrue(fallback.draft().getCoreSkills().contains("数据分析"));
        assertFalse(fallback.draft().getCoreSkills().contains("Go"), "Google 不应按子串误命中 Go 语言");
        assertFalse(fallback.warnings().isEmpty());
        var timeline = parser.parse("""
                工作经历
                2017.01–2018.01 焊接
                2020.01–2023.01 现场技术
                2021.01–2024.01 兼职培训
                教育经历
                2013.01–2017.01 本科
                """, false);
        assertEquals(5, timeline.draft().getYearsOfExperience());
        assertNull(parser.parse("工作经历\n教育经历\n2013–2017 本科", false).draft().getYearsOfExperience());
    }

    @Test
    void uploadDoesNotMutateProfileHashSupportsDuplicateReuseAndSafeDeletePreservesResumeText() throws Exception {
        Path dbFile = tempDir.resolve("resume_vault.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();
        initializer.ensureSchema(); // 幂等

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);

        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, null);
        ReflectionTestUtils.setField(profileService, "userResumeMapper", resumeMapper);

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("zeqi-data").toString());

        ResumeParserService parserService = new ResumeParserService(null, null); // 0-Key 本地模式
        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, extractor, parserService, runtimeProps
        );
        ReflectionTestUtils.setField(resumeService, "transactionManager", new DataSourceTransactionManager(ds));

        // 1. 先保存初始手填偏好档案
        PreferenceProfileDto initial = PreferenceProfileDto.builder()
                .targetRoles(List.of("Java后端"))
                .targetLevels(List.of("MID"))
                .coreSkills(List.of("Java", "Spring Boot"))
                .resumeText("已有手填个人背景，绝不能被上传或删除破坏")
                .expectedSalaryMinK(18)
                .expectedSalaryMaxK(28)
                .hardFloorSalaryK(15)
                .homeCity("南宁")
                .build();
        PreferenceProfileDto savedInitial = profileService.saveProfile(initial).profile();
        String originalHash = savedInitial.getProfileInputHash();
        assertNotNull(originalHash);

        // 2. 上传一份合法 .docx 简历
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:r><w:t>林清远</w:t></w:r></w:p>
                    <w:p><w:r><w:t>手机：13800138000 | 期望城市：深圳 | 本科 5年研发经验</w:t></w:r></w:p>
                    <w:p><w:r><w:t>熟悉 Java、Spring Boot、Python、RAG、Docker</w:t></w:r></w:p>
                  </w:body>
                </w:document>
                """;
        byte[] docxBytes = buildZipBytes("word/document.xml", xml.getBytes(StandardCharsets.UTF_8));
        MockMultipartFile multipart = new MockMultipartFile(
                "file",
                "张三_后端简历_2026.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                docxBytes
        );

        UserResumeService.UploadResumeResult upload = resumeService.uploadResume(multipart, null, true, false);
        assertFalse(upload.reusedExisting());
        assertEquals(ResumeModels.EXTRACT_OK, upload.extractionStatus());
        assertEquals(ResumeModels.PARSE_LOCAL_RULE, upload.parseMode());
        assertTrue(upload.sanitizeSummary().getTotalMasked() >= 2);
        assertFalse(upload.sanitizedText().contains("13800138000"));

        Long resumeId = upload.resume().getId();
        Path storedFile = runtimeProps.resolveResumeDir().resolve(resumeId + "/source.docx");
        assertTrue(Files.isRegularFile(storedFile), "原件应按 {resumeId}/source.{ext} 安全落盘");

        // 红线断言：上传行为绝不能修改偏好档案或 profile_input_hash
        PreferenceProfileDto afterUpload = profileService.getOrCreateActiveProfile();
        assertEquals(originalHash, afterUpload.getProfileInputHash());
        assertEquals("已有手填个人背景，绝不能被上传或删除破坏", afterUpload.getResumeText());
        assertNull(afterUpload.getActiveResumeId());

        // 3. 重复上传同内容文件，应自动命中 SHA-256 去重复用
        UserResumeService.UploadResumeResult dupUpload = resumeService.uploadResume(multipart, null, true, false);
        assertTrue(dupUpload.reusedExisting());
        assertNotNull(dupUpload.duplicateOf());
        assertEquals(resumeId, dupUpload.duplicateOf().getId());
        assertEquals(1L, resumeService.countResumes());

        // 4. 仅关联 activeResumeId 保存偏好档案时，profile_input_hash 保持不变，且 user_resume.is_active=1
        afterUpload.setActiveResumeId(resumeId);
        PreferenceProfileService.SaveProfileOutcome linkOutcome = profileService.saveProfile(afterUpload);
        assertEquals(originalHash, linkOutcome.profile().getProfileInputHash(), "active_resume_id 绝不能计入 profile_input_hash");
        assertEquals(resumeId, linkOutcome.profile().getActiveResumeId());
        UserResumeEntity activeRow = resumeMapper.selectById(resumeId);
        assertEquals(1, activeRow.getIsActive());

        // 5. 删除简历后：清理磁盘目录、清空 active_resume_id，但绝不清空用户已保存的 resume_text
        UserResumeService.DeleteResumeResult del = resumeService.deleteResume(resumeId);
        assertEquals(resumeId, del.deletedId());
        assertNull(del.activeResumeId());
        assertFalse(Files.exists(runtimeProps.resolveResumeDir().resolve(String.valueOf(resumeId))), "磁盘简历目录必须彻底清理");

        PreferenceProfileDto afterDelete = profileService.getOrCreateActiveProfile();
        assertNull(afterDelete.getActiveResumeId(), "删除关联简历后 active_resume_id 应置空");
        assertEquals("已有手填个人背景，绝不能被上传或删除破坏", afterDelete.getResumeText(), "删除简历绝不能清空用户已保存正文");
    }

    @Test
    void r2MultiVersionRenameActivateDualGranularityAndPdfToBossImageWorkEndToEnd() throws Exception {
        Path dbFile = tempDir.resolve("resume_r2.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);

        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);

        // Mock AiService 追踪 ai.introduce 双向边界
        AiEntity aiEntity = new AiEntity();
        aiEntity.setIntroduce("");
        AiService mockAi = mock(AiService.class);
        when(mockAi.getAiConfig()).thenAnswer(inv -> aiEntity);
        when(mockAi.saveOrUpdateAiConfig(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    String intro = inv.getArgument(0);
                    if (intro != null) aiEntity.setIntroduce(intro);
                    return aiEntity;
                });

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, mockAi, null);
        ReflectionTestUtils.setField(profileService, "userResumeMapper", resumeMapper);

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("zeqi-r2-data").toString());
        BossResumeImageService bossImageService = new BossResumeImageService(runtimeProps);

        ResumeParserService parserService = new ResumeParserService(null, null);
        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, extractor, parserService, runtimeProps
        );
        ReflectionTestUtils.setField(resumeService, "transactionManager", new DataSourceTransactionManager(ds));
        ReflectionTestUtils.setField(resumeService, "bossResumeImageService", bossImageService);

        // 1. 保存完整履历 + 独立打招呼精炼简介（双粒度）
        String fullResume = "## 完整履历\n5年全栈研发与 AI Agent 架构落地，主导多平台智能调度与高并发网关改造。";
        String shortGreeting = "5年研发经验，擅长 Java/Spring Boot 与 AI Agent 落地，看到贵司岗位非常契合，期待交流！";
        PreferenceProfileDto saved = profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("AI应用开发"))
                .targetLevels(List.of("MID"))
                .coreSkills(List.of("Java", "Spring Boot", "Agent"))
                .resumeText(fullResume)
                .greetingIntroduce(shortGreeting)
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(32)
                .hardFloorSalaryK(18)
                .homeCity("南宁")
                .build()).profile();
        String savedHash = saved.getProfileInputHash();
        assertEquals(shortGreeting, aiEntity.getIntroduce(), "有精炼打招呼简介时，ai.introduce 应同步精炼版");

        // 红线断言：在 AI 配置页修改 ai.introduce，绝不能反向覆盖完整履历 resume_text！
        boolean hashChanged = profileService.syncResumeFromAiIntroduce("用户在设置页临时改短的打招呼文案");
        assertFalse(hashChanged, "仅更新打招呼简介不应改变 profile_input_hash");
        PreferenceProfileDto afterAiEdit = profileService.getOrCreateActiveProfile();
        assertEquals("用户在设置页临时改短的打招呼文案", afterAiEdit.getGreetingIntroduce());
        assertEquals(fullResume, afterAiEdit.getResumeText(), "修改 ai.introduce 绝不能覆盖完整履历 resume_text");
        assertEquals(savedHash, afterAiEdit.getProfileInputHash());

        // 清空 greetingIntroduce 后，ai.introduce 自动回退读取完整履历 resume_text
        afterAiEdit.setGreetingIntroduce("");
        profileService.saveProfile(afterAiEdit);
        assertEquals(fullResume, aiEntity.getIntroduce(), "greetingIntroduce 留空时应自动回退同步完整履历");

        // 2. 多版本上传、重命名与切换激活
        MockMultipartFile mdResume = new MockMultipartFile(
                "file", "后端版.md", "text/markdown",
                "本科 5年Java Spring Boot Redis 微服务经验".getBytes(StandardCharsets.UTF_8)
        );
        Long id1 = resumeService.uploadResume(mdResume, null, false, false).resume().getId();

        // 生成 5 页真实 PDF 测试超过 4 页裁剪拼接 + 渲染同步 Boss 图片简历
        ByteArrayOutputStream pdfOut = new ByteArrayOutputStream();
        try (PDDocument doc = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int p = 1; p <= 5; p++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(font, 12);
                    cs.newLineAtOffset(50, 720);
                    cs.showText("Resume Page " + p + " - AI Application Engineer Java Python RAG Kubernetes");
                    cs.endText();
                }
            }
            doc.save(pdfOut);
        }
        MockMultipartFile pdfResume = new MockMultipartFile(
                "file", "AI方向_5页.pdf", "application/pdf", pdfOut.toByteArray()
        );
        Long id2 = resumeService.uploadResume(pdfResume, null, false, false).resume().getId();
        assertEquals(2L, resumeService.countResumes());

        ResumeModels.ResumeSummaryDto renamed = resumeService.renameResume(id2, "AI应用开发主投版");
        assertEquals("AI应用开发主投版", renamed.getTitle());

        UserResumeService.ResumeDetailResult activated = resumeService.activateResume(id2);
        assertTrue(activated.resume().isActive());
        assertEquals(id2, profileService.getOrCreateActiveProfile().getActiveResumeId());
        assertEquals(fullResume, profileService.getOrCreateActiveProfile().getResumeText(), "切换活跃版本绝不静默覆盖 resume_text");
        assertEquals(0, resumeMapper.selectById(id1).getIsActive());
        assertEquals(1, resumeMapper.selectById(id2).getIsActive());

        // 3. PDF 一键渲染高清长图并同步 Boss 图片简历（5 页裁剪至前 4 页，且 <= 10MB）
        UserResumeService.SyncBossImageResult imgRes = resumeService.syncPdfToBossImage(id2, 4);
        assertEquals(4, imgRes.renderedPages());
        assertEquals(5, imgRes.totalPages());
        assertTrue(imgRes.sizeBytes() > 0 && imgRes.sizeBytes() <= BossResumeImageService.MAX_FILE_SIZE);
        assertTrue(imgRes.width() > 0 && imgRes.width() <= 1400);
        assertTrue(imgRes.height() > 0);
        assertFalse(imgRes.warnings().isEmpty(), "超过 4 页时应提示已选取前 4 页拼接");
        assertEquals(Boolean.TRUE, bossImageService.getMetadata().get("exists"));
        assertTrue(bossImageService.getCurrentImagePath().isPresent());

        // 非 PDF（如 Markdown）应明确拒绝转换
        assertThrows(IllegalArgumentException.class, () -> resumeService.syncPdfToBossImage(id1, 4));
    }

    @Test
    void unifiedResumePackAndResolutionServiceIsolatesPerResumeImageAndGreetingAcrossPriorities() throws Exception {
        Path dbFile = tempDir.resolve("resume_resolution.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);

        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, null);
        ReflectionTestUtils.setField(profileService, "userResumeMapper", resumeMapper);
        profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("AI应用开发"))
                .targetLevels(List.of("SENIOR"))
                .coreSkills(List.of("Java", "Python"))
                .resumeText("历史兜底手填履历文本")
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(30)
                .hardFloorSalaryK(18)
                .homeCity("南宁")
                .build());

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("zeqi-unified-data").toString());
        BossResumeImageService bossImageService = new BossResumeImageService(runtimeProps);

        ResumeParserService parserService = new ResumeParserService(null, null);
        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, extractor, parserService, runtimeProps
        );
        ReflectionTestUtils.setField(resumeService, "transactionManager", new DataSourceTransactionManager(ds));
        ReflectionTestUtils.setField(resumeService, "bossResumeImageService", bossImageService);

        BossConfigEntity bossCfgEntity = new BossConfigEntity();
        BossService mockBossService = mock(BossService.class);
        when(mockBossService.getFirstConfig()).thenAnswer(inv -> bossCfgEntity);

        ResumeResolutionService resolutionService = new ResumeResolutionService(
                resumeMapper, resumeService, profileService
        );
        ReflectionTestUtils.setField(resolutionService, "bossService", mockBossService);
        ReflectionTestUtils.setField(resolutionService, "bossResumeImageService", bossImageService);

        // 0. 无简历档案时，走 LEGACY_FALLBACK
        var legacySnap = resolutionService.resolve(ResumeResolutionService.ResumeContext.forPlatform("boss", null, null));
        assertEquals(ResumeResolutionService.SOURCE_LEGACY_FALLBACK, legacySnap.source());
        assertTrue(legacySnap.sanitizedResumeText().contains("历史兜底手填履历文本"));

        // 1. 上传版本 #1（PDF）并渲染专属图片简历
        ByteArrayOutputStream pdfOut = new ByteArrayOutputStream();
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 720);
                cs.showText("AI Engineer Resume - Python LLM RAG Agent LangChain FastAPI Docker");
                cs.endText();
            }
            doc.save(pdfOut);
        }
        Long id1 = resumeService.uploadResume(
                new MockMultipartFile("file", "AI方向版.pdf", "application/pdf", pdfOut.toByteArray()),
                null, false, false
        ).resume().getId();
        var pdfSync = resumeService.syncPdfToBossImage(id1, 4);
        assertTrue(pdfSync.resume().isHasImageResume());
        assertEquals("/api/resumes/" + id1 + "/image", pdfSync.resume().getImageUrl());

        // 2. 上传版本 #2（MD），更新专属打招呼简介、方向标签并上传独立 PNG 图片简历
        Long id2 = resumeService.uploadResume(
                new MockMultipartFile("file", "Java后端版.md", "text/markdown",
                        "8年 Java Spring Cloud 微服务与高并发架构经验".getBytes(StandardCharsets.UTF_8)),
                null, false, false
        ).resume().getId();
        var before = resumeMapper.selectById(id2);
        var originalFile = resumeService.resolveReadableFile(id2).path();
        byte[] originalBytes = Files.readAllBytes(originalFile);
        resumeService.updateResumeContent(id2, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown("## 编辑后的正文\n维护机器人微服务")
                .draft(ParsedResumeDraftDto.builder()
                        .projects(List.of(ParsedResumeProjectDto.builder().name("支教").role("教师").build()))
                        .build())
                .build());
        assertArrayEquals(originalBytes, Files.readAllBytes(originalFile));
        assertEquals(before.getRawText(), resumeMapper.selectById(id2).getRawText());
        assertEquals(before.getFileSha256(), resumeMapper.selectById(id2).getFileSha256());
        assertEquals("支教", resumeService.reparseResume(id2, false).draft().getProjects().getFirst().getName());
        parserService.setLlmCallerForTesting((sys, prompt, json, timeout) -> {
            resumeService.updateResumeMetadata(id2, "另一个窗口刚保存的版本", null, null);
            return new AiService.AiChatResult("{\"structuredMarkdown\":\"迟到的识别结果\"}", "test", "stop", 0, 0, 0, 1L);
        });
        var reparseConflict = assertThrows(IllegalArgumentException.class, () -> resumeService.reparseResume(id2, true));
        assertTrue(reparseConflict.getMessage().contains("识别期间简历已更新"));
        assertEquals("另一个窗口刚保存的版本", resumeService.getResumeDetail(id2).resume().getTitle());
        var meta2 = resumeService.updateResumeMetadata(
                id2, "Java架构专版", "8年Java微服务与高并发实战，联系13800138000", List.of("Java后端", "架构师")
        );
        assertEquals("Java架构专版", meta2.getTitle());
        assertFalse(meta2.getSummaryText().contains("13800138000"), "专属打招呼简介必须自动脱敏");
        assertEquals(List.of("Java后端", "架构师"), meta2.getRoleTags());

        byte[] samplePng = createTinyPngBytes();
        var withImg2 = resumeService.uploadResumeImage(
                id2, new MockMultipartFile("file", "java_resume.png", "image/png", samplePng)
        );
        assertTrue(withImg2.isHasImageResume());

        // 3. 上传版本 #3（纯图片简历直接入库）
        var pureImgUpload = resumeService.uploadResume(
                new MockMultipartFile("file", "设计师作品集简历.png", "image/png", samplePng),
                null, false, false
        );
        assertEquals(ResumeModels.EXTRACT_IMAGE_ONLY, pureImgUpload.extractionStatus());
        assertTrue(pureImgUpload.resume().isHasImageResume());
        Long id3 = pureImgUpload.resume().getId();
        var imageSource = resumeService.resolveReadableFile(id3).path();
        var originalAttachment = resumeService.resolveReadableImage(id3).path();
        assertEquals("source.png", imageSource.getFileName().toString());
        assertEquals("image.png", originalAttachment.getFileName().toString());
        byte[] replacement = createTinyImageBytes("png", 0xff9933);
        var legacyRow = resumeMapper.selectById(id3);
        legacyRow.setRelativePath(legacyRow.getImageRelativePath());
        resumeMapper.updateById(legacyRow);
        resumeService.uploadResumeImage(id3, new MockMultipartFile("file", "updated.png", "image/png", replacement));
        assertArrayEquals(samplePng, Files.readAllBytes(resumeService.resolveReadableFile(id3).path()));
        assertArrayEquals(replacement, Files.readAllBytes(resumeService.resolveReadableImage(id3).path()));
        resumeService.uploadResumeImage(id3, new MockMultipartFile("file", "updated.jpg", "image/jpeg", createTinyImageBytes("jpg", 0xff9933)));
        assertArrayEquals(samplePng, Files.readAllBytes(resumeService.resolveReadableFile(id3).path()));

        // 4. 验证解析优先级与严格版本隔离
        // 4a. 平台默认绑定 id1
        bossCfgEntity.setDefaultResumeId(id1);
        var platformSnap = resolutionService.resolve(ResumeResolutionService.ResumeContext.forPlatform("boss", null, null));
        assertEquals(ResumeResolutionService.SOURCE_PLATFORM_DEFAULT, platformSnap.source());
        assertEquals(id1, platformSnap.resumeId());
        assertNotNull(platformSnap.imagePath());
        assertTrue(platformSnap.imagePath().toString().contains(id1 + java.io.File.separator + "image."));

        // 4b. 单次显式指定 id2，应拿到 id2 专属话术与 id2 专属图片，绝不串用 id1
        var explicitSnap = resolutionService.resolve(ResumeResolutionService.ResumeContext.ofExplicit(id2, "boss"));
        assertEquals(ResumeResolutionService.SOURCE_EXPLICIT, explicitSnap.source());
        assertEquals(id2, explicitSnap.resumeId());
        assertNull(explicitSnap.directGreetingText());
        assertTrue(explicitSnap.aiBackgroundIntroduce().contains("8年Java微服务"));
        var selection = explicitSnap.preview().selection();
        assertArrayEquals(Files.readAllBytes(explicitSnap.imagePath()), explicitSnap.confirmPreview(selection, true));
        assertThrows(IllegalArgumentException.class, () -> platformSnap.confirmPreview(selection, true));
        var stale = new ResumeResolutionService.ResolvedResumeSnapshot(id2,explicitSnap.title(),explicitSnap.source(),
                "已改正文",null,null,explicitSnap.trackId(),explicitSnap.imagePath(),explicitSnap.imageUrl(),List.of(),true);
        assertEquals(selection.imageSha256(),stale.preview().selection().imageSha256());
        assertThrows(IllegalArgumentException.class, () -> stale.confirmPreview(selection,true));
        assertNull(stale.confirmPreview(selection,false));
        assertArrayEquals(Files.readAllBytes(explicitSnap.imagePath()),stale.confirmPreview(stale.preview().selection(),true));
        assertNotNull(explicitSnap.imagePath());
        assertTrue(explicitSnap.imagePath().toString().contains(id2 + java.io.File.separator + "image."));
        assertNotEquals(platformSnap.imagePath(), explicitSnap.imagePath(), "两份简历必须使用各自独立图片路径");

        resumeService.uploadResumeImage(id2, new MockMultipartFile("file", "new.png", "image/png",
                createTinyImageBytes("png", 0x00c3a8)));
        var replaced = resolutionService.resolve(ResumeResolutionService.ResumeContext.ofExplicit(id2, "boss"));
        assertThrows(IllegalArgumentException.class, () -> replaced.confirmPreview(selection, true));

        // 4c. 移除 id2 的图片后，显式指定 id2 必须返回无图（严禁偷偷回退发 id1 或旧全局单图！）
        resumeService.deleteResumeImage(id2);
        var noImgSnap = resolutionService.resolve(ResumeResolutionService.ResumeContext.ofExplicit(id2, "boss"));
        assertFalse(noImgSnap.hasImage(), "显式指定无图版本时严禁串发其他版本或旧单图");

        // 4d. 清除平台默认绑定后，自动回退到全局活跃默认简历 id3
        bossCfgEntity.setDefaultResumeId(null);
        resumeService.activateResume(id3);
        var activeSnap = resolutionService.resolve(ResumeResolutionService.ResumeContext.forPlatform("boss", null, null));
        assertEquals(ResumeResolutionService.SOURCE_ACTIVE_RESUME, activeSnap.source());
        assertEquals(id3, activeSnap.resumeId());
        assertTrue(activeSnap.hasImage());
        assertEquals(activeSnap.preview(), resolutionService.previewPlatformDefault("boss", null).preview());
        assertThrows(ResumeResolutionService.SelectedResumeMissingException.class,
                () -> resolutionService.resolve(ResumeResolutionService.ResumeContext.ofExplicit(9_999L, "boss")));
        assertThrows(ResumeResolutionService.SelectedResumeMissingException.class,
                () -> resolutionService.resolve(ResumeResolutionService.ResumeContext.ofExplicit(0L, "boss")));
        Boss worker = new Boss(mockBossService, null, null);
        Page page = mock(Page.class);
        worker.setPage(page);
        ReflectionTestUtils.setField(worker, "resumeResolutionService", resolutionService);
        BossJobDataEntity target = new BossJobDataEntity();
        target.setId(50L);
        target.setJobUrl("https://example.invalid/fixture");
        assertThrows(ResumeResolutionService.SelectedResumeMissingException.class,
                () -> worker.deliverSingleJob(target, "测试开场白", true, false, 9_999L));
        verifyNoInteractions(page);
    }

    @Test
    void fullFreedomBlankDuplicateEditMarkdownImageAndTailorClosedLoopWorkEndToEnd() throws Exception {
        // 0. 验证增强脱敏不再误伤“店长 / 合伙人 / 电商运营”等行业头衔
        var roleHeaderCheck = ResumeSanitizer.sanitizeResumeWithReport("旗舰店长\n电商运营主管\n负责天猫与抖音投放");
        assertTrue(roleHeaderCheck.sanitizedText().contains("旗舰店长"), "行业岗位称谓不应被误脱敏为姓名");
        assertTrue(roleHeaderCheck.sanitizedText().contains("电商运营主管"));

        Path dbFile = tempDir.resolve("resume_closed_loop.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);

        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, null);
        ReflectionTestUtils.setField(profileService, "userResumeMapper", resumeMapper);
        profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("电商运营主管"))
                .targetLevels(List.of("SENIOR"))
                .coreSkills(List.of("天猫运营", "抖音投流"))
                .resumeText("基础履历")
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(25)
                .hardFloorSalaryK(12)
                .homeCity("杭州")
                .build());

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("zeqi-loop-data").toString());
        ResumeParserService parserService = new ResumeParserService(null, null);
        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, extractor, parserService, runtimeProps
        );
        ReflectionTestUtils.setField(resumeService, "transactionManager", new DataSourceTransactionManager(ds));

        // 1. 在线新建空白简历模板
        var blank = resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("2026 电商运营母版")
                .roleTags(List.of("电商运营", "天猫店长"))
                .build());
        Long masterId = blank.resume().getId();
        assertEquals(ResumeModels.KIND_MASTER, blank.resume().getResumeKind());
        assertEquals("md", blank.resume().getFileExt());
        assertTrue(blank.resume().isHasSourceFile());
        assertEquals(1L, resumeService.countMasterResumes());

        // 2. 自由编辑结构化画像、项目块与重排 Markdown（验证自动脱敏）
        var edited = resumeService.updateResumeContent(masterId, ResumeModels.UpdateResumeContentRequest.builder()
                .title("2026 全渠道电商运营主版")
                .summaryText("6年全渠道电商运营实战，联系 13900139000，单店半年 GMV 破千万。")
                .draft(ParsedResumeDraftDto.builder()
                        .userDegree("本科")
                        .yearsOfExperience(6)
                        .suggestedTargetLevels(List.of("SENIOR", "MANAGER"))
                        .homeCity("杭州")
                        .expectedSalaryMinK(18)
                        .expectedSalaryMaxK(28)
                        .coreSkills(List.of("天猫运营", "抖音千川", "选品定价"))
                        .bonusSkills(List.of("AI 视觉提效"))
                        .projects(List.of(ParsedResumeProjectDto.builder()
                                .name("神达康牧旗舰店")
                                .role("运营主管")
                                .period("2024.02 - 至今")
                                .techStack(List.of("选品定价", "直通车", "供应链"))
                                .highlights(List.of("从 0 孵化工厂品牌，半年 GMV 达 100 万，投产比稳定在 3.5+"))
                                .build()))
                        .build())
                .rebuildMarkdownFromDraft(true)
                .build());
        assertEquals("2026 全渠道电商运营主版", edited.resume().getTitle());
        assertFalse(edited.summaryText().contains("13900139000"), "编辑后的简介必须自动脱敏");
        assertEquals("杭州", edited.draft().getHomeCity());
        assertEquals(1, edited.draft().getProjects().size());
        assertEquals("运营主管", edited.draft().getProjects().get(0).getRole());
        assertTrue(edited.draft().getStructuredMarkdown().contains("神达康牧旗舰店"));

        // 3. 正文直接渲染为 Boss 图片简历
        var mdImg = resumeService.renderMarkdownToBossImage(masterId);
        assertTrue(mdImg.resume().isHasImageResume());
        assertTrue(mdImg.sizeBytes() > 0 && mdImg.width() == 1120 && mdImg.height() >= 760);
        assertTrue(resumeService.resolveReadableImage(masterId).size() > 0);

        // 4. 一键复制派生新版本（连带拷贝配套图片与项目块）
        var cloned = resumeService.duplicateResume(masterId, "抖音直播运营专版");
        assertEquals("抖音直播运营专版", cloned.resume().getTitle());
        assertEquals(masterId, cloned.resume().getParentResumeId());
        assertTrue(cloned.resume().isHasImageResume(), "复制版本应连带复制独立图片简历");
        assertEquals(2L, resumeService.countMasterResumes());

        // 4.1 源简历磁盘原件缺失时回退写出 source.md，必须同步更新 fileExt/fileSize/fileSha256 防止备份导出漂移
        UserResumeEntity clonedRow = resumeMapper.selectById(cloned.resume().getId());
        Files.deleteIfExists(runtimeProps.resolveResumeDir().resolve(clonedRow.getRelativePath()));
        var fallbackClone = resumeService.duplicateResume(cloned.resume().getId(), "缺原件回退副本");
        UserResumeEntity fallbackRow = resumeMapper.selectById(fallbackClone.resume().getId());
        Path fallbackFile = runtimeProps.resolveResumeDir().resolve(fallbackRow.getRelativePath());
        assertTrue(Files.isRegularFile(fallbackFile));
        assertEquals("md", fallbackRow.getFileExt());
        assertEquals(Files.size(fallbackFile), fallbackRow.getFileSize());
        assertEquals(
                java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(fallbackFile))),
                fallbackRow.getFileSha256(),
                "回退生成 source.md 时 fileSha256 必须与磁盘字节一致"
        );
        resumeService.deleteResume(fallbackClone.resume().getId());

        // 5. AI 岗位定制工作台闭环（Mock LLM + 绑定 Boss 岗位 #999）
        BossJobDataEntity mockJob = new BossJobDataEntity();
        mockJob.setId(999L);
        mockJob.setCompanyName("云帆电商");
        mockJob.setJobName("高级抖音电商运营主管");
        mockJob.setSalary("20-30K");
        mockJob.setLocation("杭州");
        mockJob.setJobDescription("负责抖音旗舰店与千川投流，要求具备从0到1孵化品牌经验、熟悉选品定价与ROI优化。");

        BossService mockBossService = mock(BossService.class);
        when(mockBossService.getBossJobById(999L)).thenReturn(mockJob);
        when(mockBossService.listAllBossJobs()).thenReturn(List.of(mockJob));
        when(mockBossService.getFirstConfig()).thenReturn(new BossConfigEntity());

        ResumeTailorService tailorService = new ResumeTailorService(resumeService, null, null);
        ReflectionTestUtils.setField(tailorService, "bossService", mockBossService);
        ReflectionTestUtils.setField(resumeService, "bossService", mockBossService);
        tailorService.setLlmCaller((sys, user, expectJson, timeout) -> new AiService.AiChatResult(
                """
                {
                  "targetPositioning": "高级抖音电商运营主管 · 千川投流与品牌0-1操盘",
                  "tailoredSummary": "6年电商运营主管经验，擅长从0到1孵化品牌与投流ROI优化，曾带领旗舰店半年实现百万GMV与3.5+投产比。",
                  "tailoredGreeting": "您好，看到贵司招聘高级抖音电商运营主管。我有6年品牌从0到1孵化与付费投流实战经验，曾实现投产比稳定3.5+，希望能进一步沟通！",
                  "priorityOrder": ["前置展示神达康牧旗舰店从0到1孵化与高ROI实战"],
                  "rewriteSuggestions": [
                    {
                      "section": "项目经历",
                      "projectName": "神达康牧旗舰店",
                      "originalFocus": "从0孵化工厂品牌，半年GMV达100万",
                      "suggestedRewrite": "主导神达康牧品牌从0到1全链路冷启动与选品定价，通过直通车/千川协同放量实现投产比3.5+、半年GMV破百万（[待补充真实数据，如：月均投放消耗]）。",
                      "rationale": "直接命中JD对从0到1孵化与ROI优化的核心要求"
                    }
                  ],
                  "keywordAlignments": [
                    {"keyword": "从0到1孵化", "status": "MATCHED", "actionHint": "已前置突出"},
                    {"keyword": "千川投流", "status": "EMPHASIZE", "actionHint": "建议补充月耗数据"},
                    {"keyword": "跨境独立站", "status": "GAP", "actionHint": "如实说明未涉及"}
                  ],
                  "trimSuggestions": ["弱化非电商类早期辅助经历"],
                  "tailoredMarkdown": "# 高级抖音电商运营主管 · 定制简历\\n\\n## 个人优势\\n6年电商运营主管经验，擅长品牌从0到1孵化与投流ROI优化。\\n\\n## 核心项目经历\\n### 神达康牧旗舰店（运营主管 · 2024.02 - 至今）\\n- 主导品牌冷启动与选品定价，半年GMV破百万，投产比稳定3.5+（[待补充真实数据，如：月均消耗]）。"
                }
                """,
                "mock-tailor-model",
                "stop",
                120,
                260,
                380,
                50L
        ));

        var tailorOut = tailorService.tailorResume(masterId, ResumeModels.TailorResumeRequest.builder()
                .platform("boss")
                .jobId(999L)
                .userFocusNote("重点突出品牌从0到1孵化与ROI")
                .build());
        assertEquals("云帆电商", tailorOut.getTargetCompanyName());
        assertEquals("高级抖音电商运营主管", tailorOut.getTargetJobTitle());
        assertTrue(tailorOut.getTailoredMarkdown().contains("神达康牧旗舰店"));
        assertTrue(tailorOut.getTailoredGreeting().contains("3.5+"));
        assertEquals(1, tailorOut.getRewriteSuggestions().size());
        assertEquals(3, tailorOut.getKeywordAlignments().size());

        // 候选持久化但不能提前参与投递。只有显式采纳后才有定稿。
        Long tailoredId = tailorOut.getSavedResumeId();
        assertNotNull(tailoredId, "生成岗位优化建议后必须自动落盘并返回 savedResumeId");
        var persistedDetail = resumeService.getResumeDetail(tailoredId);
        assertEquals(ResumeModels.KIND_TAILORED, persistedDetail.resume().getResumeKind());
        assertEquals(999L, persistedDetail.resume().getTargetJobId());
        assertTrue(persistedDetail.resume().isHasTailorReport());
        assertEquals(1, persistedDetail.resume().getRewriteCount());
        assertNull(persistedDetail.tailorReport());
        assertFalse(persistedDetail.resume().isHasAccepted());
        assertNotNull(persistedDetail.resume().getPendingCandidate());
        assertNull(resumeService.findTailoredResumeForJob("boss",999L));
        var accepted = resumeService.changeTailored(tailoredId, "accept",
                version(persistedDetail.resume().getUpdatedAt()));
        assertEquals(3, accepted.tailorReport().getKeywordAlignments().size());
        assertFalse(persistedDetail.resume().isTailorStale());
        String currentJd = mockJob.getJobDescription();
        mockJob.setJobDescription(currentJd + " 日常直播需要英文沟通。");
        assertTrue(resumeService.getResumeDetail(tailoredId).resume().isTailorStale());
        assertEquals(3, resumeService.getResumeDetail(tailoredId).tailorReport().getKeywordAlignments().size());
        mockJob.setJobDescription(currentJd);
        assertEquals(2L, resumeService.countMasterResumes(), "优化建议档案不应混入原版母版计数");
        assertEquals(1L, resumeService.countTailoredResumes());

        // 7. 候选岗位列表自动标记该岗位已存在优化建议
        var jobCandidates = tailorService.listTailorJobCandidates("boss", "云帆", 20);
        assertEquals(1, jobCandidates.size());
        assertEquals(tailoredId, jobCandidates.get(0).getExistingTailoredResumeId());
        BossJobDataEntity pinned = new BossJobDataEntity();
        pinned.setId(100L);
        pinned.setJobName("深链接岗位");
        when(mockBossService.getBossJobById(100L)).thenReturn(pinned);
        assertEquals(100L, tailorService.listTailorJobCandidates("boss", "云帆", 80, "boss", 100L).getFirst().getJobId());

        // 8. 闭环验证：ResumeResolutionService 对岗位 #999 自动命中 JOB_TAILORED，并平滑继承来源原版母版的图片简历
        resumeService.activateResume(masterId);
        ResumeResolutionService resolutionService = new ResumeResolutionService(resumeMapper, resumeService, profileService);
        ReflectionTestUtils.setField(resolutionService, "bossService", mockBossService);

        var job999Snap = resolutionService.resolve(
                ResumeResolutionService.ResumeContext.forJob("boss", 999L, "抖音运营", "高级抖音电商运营主管")
        );
        assertEquals(ResumeResolutionService.SOURCE_JOB_TAILORED, job999Snap.source());
        assertEquals(tailoredId, job999Snap.resumeId());
        assertTrue(job999Snap.directGreetingText().contains("高级抖音电商运营主管"));
        assertTrue(job999Snap.hasImage(), "未单独上传岗位专属定稿图时，应平滑继承来源原版母版的配套图片简历");

        var job888Snap = resolutionService.resolve(
                ResumeResolutionService.ResumeContext.forJob("boss", 888L, "电商运营", "其他电商岗位")
        );
        assertEquals(ResumeResolutionService.SOURCE_ACTIVE_RESUME, job888Snap.source());
        assertEquals(masterId, job888Snap.resumeId());

        // 9. 实时岗位状态注入（待投递 / 已停招）与批量清理验证
        ReflectionTestUtils.setField(resumeService, "bossService", mockBossService);
        var listActive = resumeService.listResumes();
        var tailoredItem = listActive.stream().filter(r -> tailoredId.equals(r.getId())).findFirst().orElseThrow();
        assertEquals("PENDING", tailoredItem.getTargetJobStatusBucket());
        assertEquals("待投递", tailoredItem.getTargetJobStatusLabel());
        assertFalse(tailoredItem.isTargetJobClosed());

        mockJob.setObservationStatus("CLOSED_CONFIRMED");
        var listClosed = resumeService.listResumes();
        var closedItem = listClosed.stream().filter(r -> tailoredId.equals(r.getId())).findFirst().orElseThrow();
        assertEquals("CLOSED", closedItem.getTargetJobStatusBucket());
        assertTrue(closedItem.isTargetJobClosed());

        var batchDeleted = resumeService.deleteResumesBatch(List.of(tailoredId));
        assertEquals(List.of(tailoredId), batchDeleted);
        assertEquals(0L, resumeService.countTailoredResumes());
        var historicalReq = ResumeModels.SaveTailoredResumeRequest.builder().targetPlatform("boss").targetJobId(999L)
                .tailoredMarkdown("# 历史建议\n这是一条测试建议").build();
        assertFalse(resumeService.importJobSuggestion(masterId, historicalReq));
        historicalReq.setTargetJobId(100L);
        var first = CompletableFuture.supplyAsync(() -> importSuggestion(resumeService, masterId, historicalReq));
        var second = CompletableFuture.supplyAsync(() -> importSuggestion(resumeService, masterId, historicalReq));
        assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        assertEquals(1L, resumeService.countTailoredResumes());

        // 历史诊断 Markdown 和已标记过期的完整报告均不得补录。
        var evalMapper = mock(JobEvaluationMapper.class);
        var diagnostic = new JobEvaluationEntity();
        diagnostic.setPlatform("boss");
        diagnostic.setSourceRowId(101L);
        diagnostic.setResumeTailorJson("{\"markdownExport\":\"# 旧诊断\"}");
        var stale = new JobEvaluationEntity();
        stale.setPlatform("boss");
        stale.setSourceRowId(102L);
        stale.setStaleFlag(1);
        stale.setResumeTailorJson("{\"tailoredResumeMarkdown\":\"# 完整稿\",\"keywordAlignments\":[{\"keyword\":\"直播\"}]}");
        when(mockBossService.getBossJobById(101L)).thenReturn(pinned);
        when(mockBossService.getBossJobById(102L)).thenReturn(pinned);
        when(evalMapper.selectList(any())).thenReturn(List.of(diagnostic, stale));
        ReflectionTestUtils.setField(tailorService, "evaluationMapper", evalMapper);
        assertEquals(0, tailorService.syncMissingAdvisorTailors());
    }

    @Test
    void failedSuggestionSaveReturnsGeneratedResultAndRetryDoesNotCallModelAgain() throws Exception {
        UserResumeService resumes = mock(UserResumeService.class);
        var mother = ResumeModels.ResumeSummaryDto.builder().id(3L).title("私人标签").build();
        var detail = new UserResumeService.ResumeDetailResult(mother, ParsedResumeDraftDto.builder()
                .structuredMarkdown("# 私人标签\n## 履历\n整理现场焊接流程").build(), "", "",
                ResumeModels.SanitizeSummaryDto.empty(), List.of(), null);
        when(resumes.getResumeDetail(3L)).thenReturn(detail);
        var saved = new UserResumeService.ResumeDetailResult(ResumeModels.ResumeSummaryDto.builder().id(5L).build(),
                detail.draft(), "", "", detail.sanitizeSummary(), List.of(), null);
        when(resumes.getResumeDetail(5L)).thenReturn(saved);
        doThrow(new IOException("synthetic write failure")).doReturn(saved).when(resumes).saveJobSuggestion(eq(3L), any());

        ResumeTailorService service = new ResumeTailorService(resumes, null, null);
        AtomicInteger calls = new AtomicInteger();
        service.setLlmCaller((system, prompt, json, timeout) -> {
            calls.incrementAndGet();
            assertFalse(prompt.contains("私人标签"));
            return new AiService.AiChatResult("{\"tailoredSummary\":\"整理现场焊接流程\",\"keywordAlignments\":[{\"keyword\":\"焊接\",\"status\":\"MATCHED\"}]}",
                    "test", "stop", 0, 0, 0, 1L);
        });
        ResumeController controller = new ResumeController(resumes);
        ReflectionTestUtils.setField(controller, "resumeTailorService", service);
        var failed = controller.tailorResume(3L, ResumeModels.TailorResumeRequest.builder()
                .customJdText("整理现场制造工艺流程并提供安全生产培训").build());
        assertEquals(500, failed.getStatusCode().value());
        assertEquals("SUGGESTION_SAVE_FAILED", failed.getBody().get("code"));
        var result = assertInstanceOf(ResumeModels.ResumeTailorWorkbenchDto.class, failed.getBody().get("tailor"));
        assertTrue(result.getTailoredMarkdown().contains("焊接"));
        var retried = controller.retryTailorSave(3L, result);
        assertEquals(200, retried.getStatusCode().value());
        assertEquals(5L, retried.getBody().get("savedResumeId"));
        assertEquals(1, calls.get());
    }

    @Test
    void legacyChecklistIsReadOnlyAndContactHydrationStaysLocal() throws Exception {
        var draft = ParsedResumeDraftDto.builder()
                .userDegree("本科")
                .homeCity("上海")
                .coreSkills(List.of("Java", "Spring Boot", "MySQL"))
                .bonusSkills(List.of("Redis"))
                .structuredMarkdown("# 后端开发简历\n## 教育背景\n上海大学 · 软件工程 本科")
                .projects(List.of(ParsedResumeProjectDto.builder()
                        .name("订单中台重构")
                        .role("后端负责人")
                        .period("2023.03 - 2025.06")
                        .techStack(List.of("Java", "Spring Boot", "Redis"))
                        .highlights(List.of("支撑日均 50 万订单稳定履约"))
                        .build()))
                .build();
        var report = ResumeModels.ResumeTailorWorkbenchDto.builder()
                .targetCompanyName("星图科技")
                .targetJobTitle("资深Java后端工程师")
                .targetPositioning("高并发交易与中台架构方向 Java 工程师")
                .tailoredSummary("5年 Java 后端研发经验，主导订单中台重构并保障高可用履约。")
                .keywordAlignments(List.of(
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeKeywordAlignmentDto.builder()
                                .keyword("Redis").status("EMPHASIZE").actionHint("前置突出缓存优化").build(),
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeKeywordAlignmentDto.builder()
                                .keyword("Rust").status("GAP").actionHint("如实说明未涉及").build()
                ))
                .rewriteSuggestions(List.of(
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                                .section("项目经历")
                                .projectName("订单中台重构")
                                .originalFocus("支撑日均50万订单")
                                .suggestedRewrite("主导订单中台核心链路重构与 Redis 热点缓存治理，日均稳定处理 50 万订单。")
                                .build()
                ))
                .build();

        String checklistMd = ResumeTailorService.buildAdviceChecklistMarkdown(report);
        Path tempDir = Files.createTempDirectory("zeqi-tailor-synth-test");
        try {
            UserResumeMapper resumeMapper = mock(UserResumeMapper.class);
            java.util.Map<Long, UserResumeEntity> store = new java.util.LinkedHashMap<>();
            when(resumeMapper.selectById(any())).thenAnswer(inv -> store.get(inv.getArgument(0)));
            when(resumeMapper.updateById(any(UserResumeEntity.class))).thenAnswer(inv -> {
                UserResumeEntity e = inv.getArgument(0);
                store.put(e.getId(), e);
                return 1;
            });

            ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
            runtimeProps.setDataDir(tempDir.toString());
            UserResumeService service = new UserResumeService(resumeMapper, null, null, null, runtimeProps);

            UserResumeEntity master = new UserResumeEntity();
            master.setId(10L);
            master.setTitle("Java母版");
            master.setResumeKind(ResumeModels.KIND_MASTER);
            master.setStructuredMarkdown(draft.getStructuredMarkdown());
            master.setSanitizedText(draft.getStructuredMarkdown());
            master.setParsedProfileJson(new com.fasterxml.jackson.databind.ObjectMapper()
                    .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                    .writeValueAsString(java.util.Map.of("draft", draft)));
            master.setUpdatedAt(java.time.LocalDateTime.now().minusHours(2));
            store.put(10L, master);

            report.setTailoredMarkdown(checklistMd);
            UserResumeEntity legacyTailored = new UserResumeEntity();
            legacyTailored.setId(20L);
            legacyTailored.setParentResumeId(10L);
            legacyTailored.setTitle("星图科技·资深Java后端工程师（优化建议）");
            legacyTailored.setResumeKind(ResumeModels.KIND_TAILORED);
            legacyTailored.setStructuredMarkdown(checklistMd);
            legacyTailored.setSanitizedText(checklistMd);
            legacyTailored.setTailorReportJson(new com.fasterxml.jackson.databind.ObjectMapper()
                    .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                    .writeValueAsString(report));
            legacyTailored.setUpdatedAt(java.time.LocalDateTime.now().minusHours(1));
            store.put(20L, legacyTailored);

            var detailBeforeEdit = service.getResumeDetail(20L);
            assertNotNull(detailBeforeEdit.tailorReport());
            assertEquals(checklistMd,detailBeforeEdit.tailorReport().getTailoredMarkdown());
            assertEquals(checklistMd,store.get(20L).getStructuredMarkdown());
            report.setTailoredGreeting("您好，我有 5 年订单中台高并发研发经验，期待沟通。");
            var editedDetail = service.updateResumeContent(20L, ResumeModels.UpdateResumeContentRequest.builder()
                    .structuredMarkdown("# 个人简历 · 手动微调终稿\n## 个人优势\n已补充真实线上指标与联系方式。")
                    .build());
            assertTrue(editedDetail.tailorReport().getTailoredMarkdown().contains("手动微调终稿"),
                    "用户手动微调保存后必须优先展示用户定稿正文");
            assertEquals("", editedDetail.summaryText(), "旧记录未含 tailoredGreeting 时保持空字符串");

            legacyTailored.setSummaryText(null);
            legacyTailored.setTailorReportJson(new com.fasterxml.jackson.databind.ObjectMapper()
                    .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                    .writeValueAsString(report));
            var editedKeepingGreeting = service.updateResumeContent(20L, ResumeModels.UpdateResumeContentRequest.builder()
                    .structuredMarkdown("# 个人简历 · 手动微调终稿 v2\n## 个人优势\n保留开场白。")
                    .build());
            assertEquals("您好，我有 5 年订单中台高并发研发经验，期待沟通。", editedKeepingGreeting.summaryText(),
                    "仅更新定制正文时绝不可将原本为 NULL 的 summaryText 写成空串而冲掉 tailorReport.tailoredGreeting");

            // 4. 渲染图片简历代入本机抬头资料（仅内存中生效，绝不落库覆盖脱敏正文）
            UserResumeEntity maskedResume = new UserResumeEntity();
            maskedResume.setId(22L);
            maskedResume.setTitle("脱敏测试简历");
            maskedResume.setResumeKind(ResumeModels.KIND_TAILORED);
            String maskedMd = "# 个人简历 · Java 后端\n\n> 求职意向：Java | 联系方式：[投递前请补回真实姓名 / 手机 / 邮箱]\n\n## 基本信息\n姓名：[已脱敏姓名]，手机：[已脱敏手机号]，QQ：[已脱敏即时通讯账号]，微信：[已脱敏微信]";
            maskedResume.setStructuredMarkdown(maskedMd);
            maskedResume.setSanitizedText(maskedMd);
            maskedResume.setRelativePath("22/tailored.md");
            maskedResume.setUpdatedAt(java.time.LocalDateTime.now().minusMinutes(10));
            store.put(22L, maskedResume);

            var contact = ResumeModels.LocalContactHeaderDto.builder()
                    .name("林知行")
                    .phone("13800138000")
                    .email("lin@example.com")
                    .wechat("wx_lin")
                    .city("杭州")
                    .build();
            var hydrated = UserResumeService.hydrateMarkdownForLocalRender(maskedMd, contact);
            assertTrue(hydrated.markdown().contains("林知行"));
            assertTrue(hydrated.markdown().contains("13800138000"));
            assertTrue(hydrated.markdown().contains("微信：wx_lin"));
            assertTrue(hydrated.markdown().contains("QQ：[已脱敏即时通讯账号]"), "QQ 占位符不得被微信覆盖");
            assertFalse(hydrated.markdown().contains("投递前请补回"), "旧版占位提示必须清理");
            assertTrue(hydrated.headerMetaItems().contains("邮箱：lin@example.com"));
            assertTrue(hydrated.headerMetaItems().contains("城市：杭州"));

            var renderedWithContact = service.renderMarkdownToBossImage(22L, contact);
            assertTrue(renderedWithContact.resume().isHasImageResume());
            assertTrue(renderedWithContact.sizeBytes() > 0);
            assertEquals(maskedMd, store.get(22L).getStructuredMarkdown(),
                    "渲染图片简历代入抬头资料绝不可污染数据库中的脱敏正文");

        } finally {
            org.springframework.util.FileSystemUtils.deleteRecursively(tempDir);
        }
    }

    @Test
    void replaceMasterFileUpgradesInPlacePreservingMetadataAndRejectsTailoredOrSynced() throws Exception {
        Path dbFile = tempDir.resolve("replace_master.db");
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + dbFile.toAbsolutePath());
        new ScoringSchemaInitializer(dataSource).ensureSchema();

        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(UserResumeMapper.class);
        config.addMapper(UserPreferenceProfileMapper.class);
        config.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), dataSource));
        var sqlSessionFactory = new MybatisSqlSessionFactoryBuilder().build(config);
        SqlSessionTemplate tpl = new SqlSessionTemplate(sqlSessionFactory);
        UserResumeMapper resumeMapper = tpl.getMapper(UserResumeMapper.class);
        UserPreferenceProfileMapper profileMapper = tpl.getMapper(UserPreferenceProfileMapper.class);

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("data").toString());
        ResumeParserService parser = new ResumeParserService(null, null);
        UserResumeService service = new UserResumeService(resumeMapper, profileMapper, extractor, parser, runtimeProps);
        ReflectionTestUtils.setField(service, "transactionManager", new DataSourceTransactionManager(dataSource));

        // 1. 先上传一份初始 Markdown 母版并自定义标题、打招呼简介与标签
        MockMultipartFile v1 = new MockMultipartFile(
                "file",
                "my_resume_v1.md",
                "text/markdown",
                "# 电商运营简历 v1\n本科 5年经验 天猫运营 拼多多运营".getBytes(StandardCharsets.UTF_8)
        );
        var uploaded = service.uploadResume(v1, "电商主母版", false, false);
        Long masterId = uploaded.resume().getId();
        service.updateResumeContent(masterId, ResumeModels.UpdateResumeContentRequest.builder()
                .summaryText("我的定制打招呼精炼简介")
                .roleTags(List.of("电商运营主管", "天猫店长"))
                .build());
        service.activateResume(masterId);
        Path oldDiskFile = tempDir.resolve("data").resolve("resumes").resolve(masterId + "/source.md");
        assertTrue(Files.exists(oldDiskFile));

        // 2. 用新版 PDF 原地升级替换该母版
        ByteArrayOutputStream pdfBytes = new ByteArrayOutputStream();
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                cs.newLineAtOffset(50, 720);
                cs.showText("Senior E-commerce Operations Lead 6 years GMV growth 2026 edition");
                cs.endText();
            }
            doc.save(pdfBytes);
        }
        MockMultipartFile v2 = new MockMultipartFile(
                "file",
                "my_resume_v2_2026.pdf",
                "application/pdf",
                pdfBytes.toByteArray()
        );
        var replaced = service.replaceMasterFile(masterId, v2, false);
        var res = replaced.upload().resume();
        assertEquals(masterId, res.getId(), "原地升级必须保留原母版 ID");
        assertEquals("电商主母版", res.getTitle(), "原地升级必须保留用户自定义标题");
        assertTrue(res.isActive(), "原地升级必须保留全局默认母版状态");
        assertEquals("pdf", res.getFileExt());
        assertEquals("my_resume_v2_2026.pdf", res.getFileName());
        assertEquals("我的定制打招呼精炼简介", res.getSummaryText(), "原地升级必须保留已填写的专属打招呼简介");
        assertEquals(List.of("电商运营主管", "天猫店长"), res.getRoleTags(), "原地升级必须保留备注标签");
        assertTrue(replaced.upload().sanitizedText().contains("2026 edition"));
        assertFalse(Files.exists(oldDiskFile), "切换后缀后应自动清理旧扩展名磁盘文件");
        assertTrue(Files.exists(tempDir.resolve("data").resolve("resumes").resolve(masterId + "/source.pdf")));

        // 3. 验证非 PDF 文档替换自动清除旧图片简历并持久化告警，纯图切换格式清理旧图片，PDF 刷新失败持久化告警
        service.syncPdfToBossImage(masterId, 1);
        Path renderedPng = tempDir.resolve("data").resolve("resumes").resolve(masterId + "/image.png");
        assertTrue(Files.exists(renderedPng), "PDF 渲染后应存在配套图片简历");

        // 3a. 替换为 Markdown：必须清空旧版图片简历（DB + 磁盘）并将告警持久化到详情
        MockMultipartFile v3Md = new MockMultipartFile(
                "file",
                "my_resume_v3.md",
                "text/markdown",
                "# 电商运营简历 v3\n本科 6年经验 品牌孵化 供应链协同".getBytes(StandardCharsets.UTF_8)
        );
        var replacedWithMd = service.replaceMasterFile(masterId, v3Md, false);
        assertTrue(replacedWithMd.staleImageCleared(), "非 PDF 替换有图母版必须标记 staleImageCleared=true");
        assertFalse(replacedWithMd.imageRefreshed());
        assertNull(replacedWithMd.upload().resume().getPageCount(), "PDF 替换为 Markdown 后不得残留旧 PDF 页数");
        assertFalse(replacedWithMd.upload().resume().isHasImageResume(), "替换为非 PDF 后 DB 不得继续指向旧版图片简历");
        assertFalse(Files.exists(renderedPng), "替换为非 PDF 后必须删除旧版图片文件防错发");
        var detailAfterMd = service.getResumeDetail(masterId);
        assertNull(detailAfterMd.resume().getPageCount(), "重新查询详情后 pageCount 亦应为空");
        assertTrue(detailAfterMd.warnings().stream().anyMatch(w -> w.contains("已自动清除旧版配套图片简历")),
                "非 PDF 替换清除旧图提示必须持久化，重新打开详情仍可见");

        // 3a-2. 原地替换后衔接脱敏核对弹窗 reparse(preserveSummary=true)：不得覆盖自定义打招呼简介与旧图清理告警
        String expectedUpdatedAt = detailAfterMd.resume().getUpdatedAt().toString();
        var reparsedAfterReplace = service.reparseResume(
                masterId, false, detailAfterMd.sanitizedText(), expectedUpdatedAt, true);
        assertEquals("我的定制打招呼精炼简介", reparsedAfterReplace.resume().getSummaryText(),
                "原地替换后走脱敏核对 reparse 必须保留用户打招呼简介");
        assertTrue(reparsedAfterReplace.warnings().stream().anyMatch(w -> w.contains("已自动清除旧版配套图片简历")),
                "原地替换后走脱敏核对 reparse 必须保留配套图片清除告警");

        // 3a-3. 扫描版（无文字）PDF 原地替换必须拒绝，不得清空现有正文与画像
        ByteArrayOutputStream scannedPdfBytes = new ByteArrayOutputStream();
        try (PDDocument blankDoc = new PDDocument()) {
            blankDoc.addPage(new PDPage());
            blankDoc.save(scannedPdfBytes);
        }
        MockMultipartFile scannedPdf = new MockMultipartFile(
                "file", "scanned_only.pdf", "application/pdf", scannedPdfBytes.toByteArray());
        assertThrows(IllegalArgumentException.class, () -> service.replaceMasterFile(masterId, scannedPdf, false),
                "扫描件 PDF 不得覆盖清空已有可编辑母版");
        var afterRejectedScan = service.getResumeDetail(masterId);
        assertEquals("md", afterRejectedScan.resume().getFileExt());
        assertTrue(afterRejectedScan.sanitizedText().contains("品牌孵化"), "拒绝扫描件替换后原正文必须完好保留");

        // 3a-4. 用户手动清空方向标签后，原地替换不得回填规则推断的新标签
        service.updateResumeContent(masterId, ResumeModels.UpdateResumeContentRequest.builder()
                .roleTags(List.of())
                .build());
        var replacedEmptyTags = service.replaceMasterFile(masterId, v3Md, false);
        assertTrue(replacedEmptyTags.upload().resume().getRoleTags().isEmpty(),
                "用户主动清空方向标签后，原地替换必须尊重清空结果");
        service.updateResumeContent(masterId, ResumeModels.UpdateResumeContentRequest.builder()
                .roleTags(List.of("电商运营主管", "天猫店长"))
                .build());

        // 3b. 纯图替换：PNG -> JPG 必须自动清理旧的 source.png 和 image.png
        MockMultipartFile pngFile = new MockMultipartFile("file", "portfolio.png", "image/png", createTinyImageBytes("png", 0x112233));
        var replacedPng = service.replaceMasterFile(masterId, pngFile, false);
        assertTrue(replacedPng.imageRefreshed());
        Path pngSource = tempDir.resolve("data").resolve("resumes").resolve(masterId + "/source.png");
        Path pngImg = tempDir.resolve("data").resolve("resumes").resolve(masterId + "/image.png");
        assertTrue(Files.exists(pngSource) && Files.exists(pngImg));

        MockMultipartFile jpgFile = new MockMultipartFile("file", "portfolio_v2.jpg", "image/jpeg", createTinyImageBytes("jpg", 0x445566));
        var replacedJpg = service.replaceMasterFile(masterId, jpgFile, false);
        assertTrue(replacedJpg.imageRefreshed());
        assertTrue(Files.exists(tempDir.resolve("data").resolve("resumes").resolve(masterId + "/source.jpg")));
        assertTrue(Files.exists(tempDir.resolve("data").resolve("resumes").resolve(masterId + "/image.jpg")));
        assertFalse(Files.exists(pngSource), "换图格式后必须清理旧 source.png");
        assertFalse(Files.exists(pngImg), "换图格式后必须清理旧 image.png");

        // 3c. PDF 自动重渲失败：必须清除旧图并把告警持久化到 parsed_profile_json
        service.replaceMasterFile(masterId, v2, false);
        service.syncPdfToBossImage(masterId, 1);
        assertTrue(Files.exists(renderedPng));
        UserResumeService spyService = spy(service);
        doThrow(new IOException("simulated pdf render failure"))
                .when(spyService).syncPdfToBossImage(eq(masterId), any());
        var replacedPdfRenderFailed = spyService.replaceMasterFile(masterId, v2, false);
        assertFalse(replacedPdfRenderFailed.imageRefreshed());
        assertTrue(replacedPdfRenderFailed.staleImageCleared());
        assertFalse(replacedPdfRenderFailed.upload().resume().isHasImageResume(), "PDF 自动刷新失败后不得残留旧图引用");
        assertFalse(Files.exists(renderedPng), "PDF 自动刷新失败后必须删除磁盘旧图");
        var detailAfterPdfFail = service.getResumeDetail(masterId);
        assertTrue(detailAfterPdfFail.warnings().stream().anyMatch(w -> w.contains("自动刷新配套图片简历失败")),
                "PDF 图片刷新失败告警必须持久化，重新加载详情仍可见");

        // 4. 数据库写入失败回滚：同扩展名原件必须无损恢复，换扩展名不得残留新文件与临时备份
        service.replaceMasterFile(masterId, v1, false);
        Path mdPath = tempDir.resolve("data").resolve("resumes").resolve(masterId + "/source.md");
        byte[] originalMdBytes = Files.readAllBytes(mdPath);

        UserResumeMapper failingMapper = mock(UserResumeMapper.class);
        when(failingMapper.selectById(masterId)).thenAnswer(inv -> resumeMapper.selectById(masterId));
        when(failingMapper.update(any(), any())).thenThrow(new RuntimeException("simulated sqlite write error"));
        UserResumeService failingService = new UserResumeService(failingMapper, profileMapper, extractor, parser, runtimeProps);

        // 4a. 同扩展名替换失败：恢复原 source.md 字节
        assertThrows(RuntimeException.class, () -> failingService.replaceMasterFile(masterId, v3Md, false));
        assertArrayEquals(originalMdBytes, Files.readAllBytes(mdPath), "同扩展名 DB 写入失败必须从备份完整恢复旧原件");

        // 4b. 换扩展名替换失败：删除新写入的 source.pdf，原 source.md 保持不变
        Path pdfPath = tempDir.resolve("data").resolve("resumes").resolve(masterId + "/source.pdf");
        assertFalse(Files.exists(pdfPath));
        assertThrows(RuntimeException.class, () -> failingService.replaceMasterFile(masterId, v2, false));
        assertFalse(Files.exists(pdfPath), "换扩展名 DB 写入失败必须清理新写入的目标文件");
        assertArrayEquals(originalMdBytes, Files.readAllBytes(mdPath));
        try (var files = Files.list(mdPath.getParent())) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "回滚完成后不得残留任何临时备份文件");
        }

        // 5. 拒绝替换平台在线同步副本与定制优化稿
        UserResumeEntity onlineMock = new UserResumeEntity();
        onlineMock.setTitle("Boss在线简历");
        onlineMock.setFileName("boss.md");
        onlineMock.setFileExt("md");
        onlineMock.setFileSize(10L);
        onlineMock.setFileSha256("mock-sha256-online");
        onlineMock.setRelativePath("online/source.md");
        onlineMock.setResumeKind(ResumeModels.KIND_MASTER);
        onlineMock.setPlatformSyncSource("boss");
        onlineMock.setExtractionStatus(ResumeModels.EXTRACT_OK);
        onlineMock.setParseMode(ResumeModels.PARSE_LOCAL_RULE);
        onlineMock.setCreatedAt(java.time.LocalDateTime.now());
        onlineMock.setUpdatedAt(java.time.LocalDateTime.now());
        resumeMapper.insert(onlineMock);
        assertThrows(IllegalArgumentException.class, () -> service.replaceMasterFile(onlineMock.getId(), v2, false));

        UserResumeEntity tailoredMock = new UserResumeEntity();
        tailoredMock.setTitle("某岗位定制优化稿");
        tailoredMock.setFileName("tailored.md");
        tailoredMock.setFileExt("md");
        tailoredMock.setFileSize(10L);
        tailoredMock.setFileSha256("mock-sha256-tailored");
        tailoredMock.setRelativePath("tailored/source.md");
        tailoredMock.setResumeKind(ResumeModels.KIND_TAILORED);
        tailoredMock.setParentResumeId(masterId);
        tailoredMock.setExtractionStatus(ResumeModels.EXTRACT_OK);
        tailoredMock.setParseMode(ResumeModels.PARSE_AI_STRUCTURED);
        tailoredMock.setCreatedAt(java.time.LocalDateTime.now());
        tailoredMock.setUpdatedAt(java.time.LocalDateTime.now());
        resumeMapper.insert(tailoredMock);
        assertThrows(IllegalArgumentException.class, () -> service.replaceMasterFile(tailoredMock.getId(), v2, false));
    }

    @Test
    void readingLegacyAdvicePreservesStoredTextAndVersion() throws Exception {
        Path dbFile = tempDir.resolve("resume_legacy_sanitize.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);

        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);
        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("data_legacy").toString());
        ResumeParserService parser = new ResumeParserService(null, null);
        UserResumeService service = new UserResumeService(resumeMapper, profileMapper, extractor, parser, runtimeProps);
        ReflectionTestUtils.setField(service, "transactionManager", new DataSourceTransactionManager(ds));

        String motherMd = """
                # 运维简历
                ## 教育背景
                电子科技大学 · 计算机科学与技术 本科
                ## 工作经历
                - 某政务云公司 · 运维工程师（2023-2026）
                """;
        MockMultipartFile motherFile = new MockMultipartFile(
                "file", "ops_mother.md", "text/markdown", motherMd.getBytes(StandardCharsets.UTF_8));
        var mother = service.uploadResume(motherFile, "运维母版", false, true);
        Long motherId = mother.resume().getId();

        var legacyReport = ResumeModels.ResumeTailorWorkbenchDto.builder()
                .sourceResumeId(motherId)
                .sourceResumeUpdatedAt(mother.resume().getUpdatedAt())
                .targetCompanyName("中软国际")
                .targetJobTitle("运维工程师（长期夜班+可居家办公）")
                .targetPositioning("3年监控值守运维工程师")
                .tailoredSummary("3年运维经验，熟悉 Zabbix 与 Prometheus，可长期固定夜班与异地居家办公。")
                .rewriteSuggestions(List.of(
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                                .section("个人优势")
                                .suggestedRewrite("建议在概要第一句先写明硬性条件：“3年运维经验，可长期固定夜班并异地居家办公”；最后一行写“可独立阅读英文技术文档（[待补充真实数据，如：英语等级]）”。")
                                .build(),
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                                .section("核心技能")
                                .suggestedRewrite("建议按JD顺序重排为六组：【Linux与Shell】日常运维与脚本巡检；【监控】Zabbix/Prometheus+Grafana——按真实掌握程度如实写，勿夸大。")
                                .build(),
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                                .section("项目经历")
                                .projectName("Jenkins CI/CD 流水线")
                                .suggestedRewrite("建议保留流水线阶段，并补一句结果：“- 标准化发布与回滚：参数化构建控制发布版本，[待补充真实数据，如：单次发布耗时]”，对齐JD“Ansible批量执行”。")
                                .build()
                ))
                .build();

        String pollutedBeta2Md = """
                # 个人简历 · 运维工程师（长期夜班+可居家办公）

                ## 个人优势

                - 建议在概要第一句先写明硬性条件：“3年运维经验，可长期固定夜班并异地居家办公”；最后一行写“可独立阅读英文技术文档（[待补充真实数据，如：英语等级]）”。

                ## 核心技能

                - 建议按JD顺序重排为六组：【Linux与Shell】日常运维与脚本巡检；【监控】Zabbix/Prometheus+Grafana——按真实掌握程度如实写，勿夸大。

                ## 核心项目经历

                ### Jenkins CI/CD 流水线
                - 建议保留流水线阶段，并补一句结果：“- 标准化发布与回滚：参数化构建控制发布版本，[待补充真实数据，如：单次发布耗时]”，对齐JD“Ansible批量执行”。
                """;

        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        legacyReport.setTailoredMarkdown(pollutedBeta2Md);
        java.time.LocalDateTime initialUpdatedAt = java.time.LocalDateTime.of(2026, 12, 23, 2, 9, 0);

        UserResumeEntity autoCached = new UserResumeEntity();
        autoCached.setTitle("定制简历_中软国际_运维工程师");
        autoCached.setFileName("tailored.md");
        autoCached.setFileExt("md");
        autoCached.setFileSize((long) pollutedBeta2Md.length());
        autoCached.setFileSha256("sha-legacy-auto");
        autoCached.setRelativePath("tailored/legacy_auto.md");
        autoCached.setResumeKind(ResumeModels.KIND_TAILORED);
        autoCached.setParentResumeId(motherId);
        autoCached.setTargetCompanyName("中软国际");
        autoCached.setTargetJobTitle("运维工程师（长期夜班+可居家办公）");
        autoCached.setExtractionStatus(ResumeModels.EXTRACT_OK);
        autoCached.setParseMode(ResumeModels.PARSE_AI_STRUCTURED);
        autoCached.setStructuredMarkdown(pollutedBeta2Md);
        autoCached.setSanitizedText(pollutedBeta2Md);
        autoCached.setTailorReportJson(mapper.writeValueAsString(legacyReport));
        autoCached.setParsedProfileJson("{\"manuallyEditedText\":false,\"draft\":{\"structuredMarkdown\":null}}");
        autoCached.setCreatedAt(initialUpdatedAt);
        autoCached.setUpdatedAt(initialUpdatedAt);
        resumeMapper.insert(autoCached);


        var read = service.getResumeDetail(autoCached.getId());
        assertEquals(pollutedBeta2Md,read.tailorReport().getTailoredMarkdown());
        assertEquals(pollutedBeta2Md,resumeMapper.selectById(autoCached.getId()).getStructuredMarkdown());
        assertEquals(initialUpdatedAt,resumeMapper.selectById(autoCached.getId()).getUpdatedAt());
        // 2) 已手工编辑过的定制稿：即使含「- 建议...」也必须 100% 原样保留，绝不覆盖
        UserResumeEntity manualEdited = new UserResumeEntity();
        manualEdited.setTitle("定制简历_手工稿");
        manualEdited.setFileName("manual.md");
        manualEdited.setFileExt("md");
        manualEdited.setFileSize((long) pollutedBeta2Md.length());
        manualEdited.setFileSha256("sha-legacy-manual");
        manualEdited.setRelativePath("tailored/legacy_manual.md");
        manualEdited.setResumeKind(ResumeModels.KIND_TAILORED);
        manualEdited.setParentResumeId(motherId);
        manualEdited.setExtractionStatus(ResumeModels.EXTRACT_OK);
        manualEdited.setParseMode(ResumeModels.PARSE_AI_STRUCTURED);
        manualEdited.setStructuredMarkdown(pollutedBeta2Md);
        manualEdited.setSanitizedText(pollutedBeta2Md);
        manualEdited.setTailorReportJson(mapper.writeValueAsString(legacyReport));
        manualEdited.setParsedProfileJson("{\"manuallyEditedText\":true}");
        manualEdited.setCreatedAt(initialUpdatedAt);
        manualEdited.setUpdatedAt(initialUpdatedAt);
        resumeMapper.insert(manualEdited);

        var manualDetail = service.getResumeDetail(manualEdited.getId());
        assertEquals(pollutedBeta2Md, manualDetail.tailorReport().getTailoredMarkdown());
        assertEquals(initialUpdatedAt, resumeMapper.selectById(manualEdited.getId()).getUpdatedAt());

    }

    @Test
    void legacyTailoredResumeNeverOverwritesWhenParentDeletedOrReplacedAndSanitizerProtectsPlaceholders() throws Exception {
        // 2) 独立 SQLite 验证母版删除与母版替换（tailorStale=true）下的防覆盖红线
        Path dbFile = tempDir.resolve("resume_stale_guard.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);
        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("data_stale_guard").toString());
        UserResumeService service = new UserResumeService(
                resumeMapper, profileMapper, extractor, new ResumeParserService(null, null), runtimeProps);
        ReflectionTestUtils.setField(service, "transactionManager", new DataSourceTransactionManager(ds));

        String origMotherMd = """
                # 运维简历
                ## 教育背景
                电子科技大学 · 计算机科学与技术 本科
                ## 工作经历
                - 某政务云公司 · 运维工程师（2023-2026）
                """;
        var mother = service.uploadResume(new MockMultipartFile(
                "file", "orig_mother.md", "text/markdown", origMotherMd.getBytes(StandardCharsets.UTF_8)), "原运维母版", false, true);
        Long motherId = mother.resume().getId();
        java.time.LocalDateTime origMotherUpdatedAt = mother.resume().getUpdatedAt();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();

        String fullOldTailoredMd = """
                # 个人简历 · 运维工程师

                ## 个人优势

                - 建议在第一句写明：“3年Linux运维与集群排障经验”

                ## 工作经历

                - 某政务云公司 · 运维工程师（2023-2026）

                ## 教育背景

                电子科技大学 · 计算机科学与技术 本科
                """;
        String checklistOnlyOldMd = """
                # 简历优化建议清单 · 运维工程师
                - 建议补充监控项目的实际效果
                """;
        var staleReport = ResumeModels.ResumeTailorWorkbenchDto.builder()
                .sourceResumeId(motherId)
                .sourceResumeUpdatedAt(origMotherUpdatedAt)
                .targetCompanyName("某云公司")
                .targetJobTitle("运维工程师")
                .tailoredSummary("3年运维经验")
                .tailoredMarkdown(fullOldTailoredMd)
                .build();
        java.time.LocalDateTime t0 = java.time.LocalDateTime.of(2026, 12, 23, 8, 0, 0);

        // 2a) 母版已更新/替换（tailorStale=true）：绝不可把新母版履历混入旧定制简历，仅保守净化原稿
        UserResumeEntity tailoredForReplaced = new UserResumeEntity();
        tailoredForReplaced.setTitle("旧定制稿_母版将被替换");
        tailoredForReplaced.setFileName("t1.md");
        tailoredForReplaced.setFileExt("md");
        tailoredForReplaced.setFileSize((long) fullOldTailoredMd.length());
        tailoredForReplaced.setFileSha256("sha-t1");
        tailoredForReplaced.setRelativePath("tailored/t1.md");
        tailoredForReplaced.setResumeKind(ResumeModels.KIND_TAILORED);
        tailoredForReplaced.setParentResumeId(motherId);
        tailoredForReplaced.setExtractionStatus(ResumeModels.EXTRACT_OK);
        tailoredForReplaced.setParseMode(ResumeModels.PARSE_AI_STRUCTURED);
        tailoredForReplaced.setStructuredMarkdown(fullOldTailoredMd);
        tailoredForReplaced.setSanitizedText(fullOldTailoredMd);
        tailoredForReplaced.setTailorReportJson(mapper.writeValueAsString(staleReport));
        tailoredForReplaced.setParsedProfileJson("{\"manuallyEditedText\":false}");
        tailoredForReplaced.setCreatedAt(t0);
        tailoredForReplaced.setUpdatedAt(t0);
        resumeMapper.insert(tailoredForReplaced);

        String newMotherMd = """
                # 金融投研简历
                ## 教育背景
                北京大学 · 金融学 硕士
                ## 工作经历
                - 华泰投资 · 行业研究经理（2021-2026）
                """;
        service.replaceMasterFile(motherId, new MockMultipartFile(
                "file", "new_mother.md", "text/markdown", newMotherMd.getBytes(StandardCharsets.UTF_8)), false);

        var afterReplaced = service.getResumeDetail(tailoredForReplaced.getId());
        assertTrue(afterReplaced.resume().isTailorStale(), "母版替换后应正确标出 tailorStale=true");
        String afterReplacedMd = afterReplaced.tailorReport().getTailoredMarkdown();
        assertTrue(afterReplacedMd.contains("电子科技大学"), "母版替换时必须保留旧定制稿原有教育背景");
        assertTrue(afterReplacedMd.contains("某政务云公司"), "母版替换时必须保留旧定制稿原有工作经历");
        assertFalse(afterReplacedMd.contains("北京大学"), "母版替换时绝不可混入新母版学历");
        assertFalse(afterReplacedMd.contains("华泰投资"), "母版替换时绝不可混入新母版工作经历");
        assertEquals(fullOldTailoredMd,afterReplacedMd);

        // 2b) 母版已删除（parent == null）：完整旧稿保留原有工作与教育背景；纯建议清单稿不可静默覆盖写库
        UserResumeEntity tailoredForDeleted = new UserResumeEntity();
        tailoredForDeleted.setTitle("旧定制稿_母版将被删除");
        tailoredForDeleted.setFileName("t2.md");
        tailoredForDeleted.setFileExt("md");
        tailoredForDeleted.setFileSize((long) fullOldTailoredMd.length());
        tailoredForDeleted.setFileSha256("sha-t2");
        tailoredForDeleted.setRelativePath("tailored/t2.md");
        tailoredForDeleted.setResumeKind(ResumeModels.KIND_TAILORED);
        tailoredForDeleted.setParentResumeId(motherId);
        tailoredForDeleted.setExtractionStatus(ResumeModels.EXTRACT_OK);
        tailoredForDeleted.setParseMode(ResumeModels.PARSE_AI_STRUCTURED);
        tailoredForDeleted.setStructuredMarkdown(fullOldTailoredMd);
        tailoredForDeleted.setSanitizedText(fullOldTailoredMd);
        tailoredForDeleted.setTailorReportJson(mapper.writeValueAsString(staleReport));
        tailoredForDeleted.setParsedProfileJson("{\"manuallyEditedText\":false}");
        tailoredForDeleted.setCreatedAt(t0);
        tailoredForDeleted.setUpdatedAt(t0);
        resumeMapper.insert(tailoredForDeleted);

        UserResumeEntity checklistForDeleted = new UserResumeEntity();
        checklistForDeleted.setTitle("旧建议清单_母版将被删除");
        checklistForDeleted.setFileName("t3.md");
        checklistForDeleted.setFileExt("md");
        checklistForDeleted.setFileSize((long) checklistOnlyOldMd.length());
        checklistForDeleted.setFileSha256("sha-t3");
        checklistForDeleted.setRelativePath("tailored/t3.md");
        checklistForDeleted.setResumeKind(ResumeModels.KIND_TAILORED);
        checklistForDeleted.setParentResumeId(motherId);
        checklistForDeleted.setExtractionStatus(ResumeModels.EXTRACT_OK);
        checklistForDeleted.setParseMode(ResumeModels.PARSE_AI_STRUCTURED);
        checklistForDeleted.setStructuredMarkdown(checklistOnlyOldMd);
        checklistForDeleted.setSanitizedText(checklistOnlyOldMd);
        checklistForDeleted.setTailorReportJson(mapper.writeValueAsString(staleReport));
        checklistForDeleted.setParsedProfileJson("{\"manuallyEditedText\":false}");
        checklistForDeleted.setCreatedAt(t0);
        checklistForDeleted.setUpdatedAt(t0);
        resumeMapper.insert(checklistForDeleted);

        resumeMapper.deleteById(motherId);

        var afterDeleted = service.getResumeDetail(tailoredForDeleted.getId());
        String afterDeletedMd = afterDeleted.tailorReport().getTailoredMarkdown();
        assertTrue(afterDeletedMd.contains("电子科技大学"), "母版删除后旧定制稿教育背景绝不可丢失");
        assertTrue(afterDeletedMd.contains("某政务云公司"), "母版删除后旧定制稿工作经历绝不可丢失");
        assertEquals(fullOldTailoredMd,afterDeletedMd);

        var checklistDetail = service.getResumeDetail(checklistForDeleted.getId());
        assertEquals(checklistOnlyOldMd, checklistDetail.tailorReport().getTailoredMarkdown(),
                "母版已删且无法保证完整性的旧建议清单稿必须保留原稿");
        assertEquals(t0, resumeMapper.selectById(checklistForDeleted.getId()).getUpdatedAt(),
                "无法保证完整性时严禁静默覆盖写库");
    }

    @Test
    void autoResumeResolutionNeverSelectsAnotherJobsTailoredResumeInSameTrack() throws Exception {
        Path dbFile = tempDir.resolve("resume_tailored_isolation.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.addMapper(com.zeqi.application.scoring.mapper.JobTrackMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        SqlSessionTemplate sql = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));

        UserResumeMapper resumeMapper = sql.getMapper(UserResumeMapper.class);
        UserPreferenceProfileMapper profileMapper = sql.getMapper(UserPreferenceProfileMapper.class);
        var trackMapper = sql.getMapper(com.zeqi.application.scoring.mapper.JobTrackMapper.class);

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, null);
        ReflectionTestUtils.setField(profileService, "userResumeMapper", resumeMapper);
        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("data_iso").toString());
        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, extractor, new ResumeParserService(null, null), runtimeProps);

        var master = resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("Boss直聘在线简历")
                .build());
        Long masterId = master.resume().getId();

        var track = new com.zeqi.application.scoring.entity.JobTrackEntity();
        track.setName("运维方向");
        track.setProfileId(1L);
        track.setResumeId(masterId);
        track.setEnabled(1);
        track.setPriority(1);
        track.setCreatedAt(java.time.LocalDateTime.now());
        track.setUpdatedAt(java.time.LocalDateTime.now());
        trackMapper.insert(track);

        UserResumeEntity otherJobTailored = new UserResumeEntity();
        otherJobTailored.setTitle("中软国际·运维工程师（长期夜班+可居家办公）（优化建议）");
        otherJobTailored.setFileName("tailored_438.md");
        otherJobTailored.setFileExt("md");
        otherJobTailored.setFileSize(20L);
        otherJobTailored.setFileSha256("sha-438");
        otherJobTailored.setRelativePath("tailored/438.md");
        otherJobTailored.setResumeKind(ResumeModels.KIND_TAILORED);
        otherJobTailored.setParentResumeId(masterId);
        otherJobTailored.setTargetPlatform("boss");
        otherJobTailored.setTargetJobId(438L);
        otherJobTailored.setTargetTrackId(track.getId());
        otherJobTailored.setTargetCompanyName("中软国际");
        otherJobTailored.setExtractionStatus(ResumeModels.EXTRACT_OK);
        otherJobTailored.setParseMode(ResumeModels.PARSE_AI_STRUCTURED);
        otherJobTailored.setStructuredMarkdown("# 针对中软国际的定制简历");
        otherJobTailored.setCreatedAt(java.time.LocalDateTime.now());
        otherJobTailored.setUpdatedAt(java.time.LocalDateTime.now());
        resumeMapper.insert(otherJobTailored);

        ResumeResolutionService resolver = new ResumeResolutionService(resumeMapper, resumeService, profileService);
        resolver.setJobTrackMapperForTesting(trackMapper);

        // 同轨道另一 Boss 岗位（id=1691）自动匹配：绝不可命中 438 的定制版，必须命中轨道母版
        var otherJobResolved = resolver.resolve(
                ResumeResolutionService.ResumeContext.forJobAndTrack("boss", 1691L, track.getId(), null, "云网络运维工程师"));
        assertEquals(masterId, otherJobResolved.resumeId(), "自动匹配绝不可把其他公司的定制简历分配给当前岗位");
        assertEquals(ResumeResolutionService.SOURCE_TRACK_BOUND, otherJobResolved.source());

        // 对应本岗（id=438）自动匹配：正常命中本岗定制版
        var ownJobResolved = resolver.resolve(
                ResumeResolutionService.ResumeContext.forJobAndTrack("boss", 438L, track.getId(), null, "运维工程师"));
        assertEquals(otherJobTailored.getId(), ownJobResolved.resumeId());
        assertEquals(ResumeResolutionService.SOURCE_JOB_TAILORED, ownJobResolved.source());
    }

    @Test
    void localResumeParserExtractsCandidateRolesFromSyncedMarkdownAndFiltersPlatformUiNoise() {
        ResumeParserService parser = new ResumeParserService(null, null);

        // 1. 平台同步简历标准 Markdown（## 求职意向 分节列表）应精准提取岗位名，同时过滤「求职偏好」但放行「求职顾问」
        String syncedMd = """
                # 智联招聘在线简历

                ## 基本信息
                - 学历：本科
                - 工作年限：4年
                - 所在城市：成都

                ## 求职意向
                - 运维工程师 · 成都 · 8-12K
                - 求职偏好 · 成都
                - 编辑 · 成都 · 9-14K
                - 求职顾问 · 成都 · 10-15K

                ## 工作经历
                ### 星云科技 · 系统运维（2022.06 - 2025.03）
                负责 Linux 集群、Docker 与 Kubernetes 日常运维和监控告警。
                """;
        var res1 = parser.parse(syncedMd, false);
        assertEquals(ResumeModels.PARSE_LOCAL_RULE, res1.parseMode());
        assertEquals(List.of("运维工程师", "编辑", "求职顾问"), res1.draft().getSuggestedTargetRoles(),
                "0-Key 规则解析应从「## 求职意向」分节提取候选岗位词，屏蔽 UI 泛词「求职偏好」，同时放行真实职业「编辑」与「求职顾问」");

        // 2. 无求职意向分节时，回退从工作经历「### 公司 · 岗位（时间）」提取候选方向
        String noExpectMd = """
                # 本地简历

                ## 工作经历
                ### 成都云智科技 · Linux运维工程师（2022.06 - 2025.03）
                负责 Prometheus 监控与容器编排自动化。
                ### 四川网安信息 · 实施工程师（2020.07 - 2022.05）
                负责政务项目现场部署。
                """;
        var res2 = parser.parse(noExpectMd, false);
        assertEquals(List.of("Linux运维工程师", "实施工程师"), res2.draft().getSuggestedTargetRoles(),
                "无求职意向段时应从工作经历抬头回退提取候选岗位方向");
    }

    @Test
    void blankTemplateAndCommonWorkHeadingsPreserveWorkExperienceAndAvoidPromotionMisdedup() throws Exception {
        Path dbFile = tempDir.resolve("work_exp_preserve.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        SqlSessionTemplate sqlSession = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        UserPreferenceProfileMapper profileMapper = sqlSession.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSession.getMapper(UserResumeMapper.class);

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("work-exp-data").toString());
        ResumeParserService parserService = new ResumeParserService(null, null);
        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, extractor, parserService, runtimeProps
        );
        ReflectionTestUtils.setField(resumeService, "transactionManager", new DataSourceTransactionManager(ds));

        // 1. 新建空白模板不应把默认占位示例污染进 projects 与 coreSkills，且骨架拆分工作经历与项目经历
        var blank = resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("空白母版")
                .build());
        assertTrue(blank.draft().getProjects().isEmpty(), "默认空白模板不得将占位示例解析进 projects");
        assertTrue(blank.draft().getCoreSkills().isEmpty(), "默认空白模板不得将占位示例解析进 coreSkills");
        assertTrue(blank.draft().getStructuredMarkdown().contains("## 工作经历"));
        assertTrue(blank.draft().getStructuredMarkdown().contains("## 项目经历"));

        // 7c. 新建空白模板仅填结构化画像并重排正文时，不得带出默认骨架中的虚假任职/学历占位块
        var freshProfileDraft = ParsedResumeDraftDto.builder()
                .userDegree("本科")
                .coreSkills(List.of("门店运营", "数据分析"))
                .projects(List.of(ParsedResumeProjectDto.builder()
                        .name("华东会员复购专项")
                        .role("项目负责人")
                        .period("2024.01 - 2024.12")
                        .highlights(List.of("会员复购率提升 24%"))
                        .build()))
                .build();
        String freshRebuilt = UserResumeService.buildStructuredMarkdownFromDraft("运营新模板", freshProfileDraft, blank.draft().getStructuredMarkdown());
        assertTrue(freshRebuilt.contains("华东会员复购专项"), "画像中填写的真实项目必须输出");
        assertFalse(freshRebuilt.contains("公司名称 · 职位（2023.01 - 至今）"), "未修改的空白模板默认任职占位块不得在重排时带出");
        assertFalse(freshRebuilt.contains("本科 / 专业（毕业年份）"), "未修改的空白模板默认学历占位行不得在重排时带出");

    }

    @Test
    void rebuildReplacesManagedHighlightsAndKeepsUnparsedProjects() {
        var draft = ParsedResumeDraftDto.builder().summaryText("新的简介").projects(List.of(ParsedResumeProjectDto.builder()
                .name("会员增长").role("运营").highlights(List.of("新的亮点")).build())).build();
        for (String section : List.of("项目经历","项目经验","核心项目经历")) {
            String md = "## 个人优势\n旧的简介\n## "+section+"\n### 会员增长（运营）\n- 旧的亮点\n"
                    +"### 另一项未解析项目\n- 手写内容\n## 教育背景\n\n## 工作经历\n";
            var result = UserResumeService.buildStructuredMarkdownFromDraft("运营",draft,md);
            assertTrue(result.contains("新的亮点") && result.contains("新的简介"),result);
            assertTrue(result.contains("另一项未解析项目") && result.contains("手写内容"),result);
            assertFalse(result.contains("旧的") || result.contains("## 个人优势") || result.contains("## 教育背景"),result);
            assertEquals(1,result.split("会员增长",-1).length-1);
            assertTrue(UserResumeService.buildStructuredMarkdownFromDraft("无画像",ParsedResumeDraftDto.builder().build(),md)
                    .contains("旧的亮点"));
        }
    }

    @Test
    void localParserRebuildKeepsBothRolesOutsideProjectsAndPreservesEducation() {
        String original = """
                # 个人简历
                ## 个人优势
                5 年电商运营经验。
                ## 工作经历
                ### 某电商公司 · 运营专员（2020.03 - 2022.02）
                - 负责商品上新、客服协同与日常数据复盘
                ### 某电商公司 · 运营主管（2022.03 - 至今）
                - 统筹旗舰店活动节奏与投放 ROI
                ## 项目经历
                ### 双11大促增长专项（项目负责人 · 2023.10 - 2023.11）
                - 单月销售额同比提升 60%
                ## 教育背景
                杭州师范大学 · 电子商务 本科
                """;
        var parsed = new ResumeParserService(null,null).parse(original,false).draft();
        String rebuilt = UserResumeService.buildStructuredMarkdownFromDraft("运营母版",parsed,original);
        int projects = rebuilt.indexOf("## 核心项目经历\n");
        int work = rebuilt.indexOf("## 工作经历\n");
        assertTrue(projects>=0 && work>projects,rebuilt);
        assertFalse(rebuilt.substring(projects,work).contains("某电商公司"),rebuilt);
        assertEquals(2,rebuilt.substring(work).split("某电商公司",-1).length-1,rebuilt);
        assertTrue(rebuilt.contains("双11大促增长专项") && rebuilt.contains("杭州师范大学"),rebuilt);
    }

    @Test
    void rebuildDoesNotDuplicatePlainUploadOrCollapsePromotions() {
        var draft = ParsedResumeDraftDto.builder().projects(List.of(
                ParsedResumeProjectDto.builder().name("青禾零售").role("店员").period("2020.01 - 2021.02").build(),
                ParsedResumeProjectDto.builder().name("青禾零售").role("店长").period("2021.03 - 2023.10")
                        .highlights(List.of("安排班次")).build())).build();
        String original = "工作经历\n2020/01—2021/02 青禾零售 店员\n带教新人\n教育背景\n城市学院";
        var result = UserResumeService.buildStructuredMarkdownFromDraft("运营",draft,original);
        assertEquals(2,result.split("青禾零售",-1).length-1,result);
        assertTrue(result.contains("安排班次") && result.contains("带教新人") && result.contains("城市学院"),result);
    }

    private static ResumeModels.VersionAction version(java.time.LocalDateTime at) {
        return new ResumeModels.VersionAction(at,null,null,null,null,null,null,null);
    }

    @Test
    void composeIntegrityGuardControllerTailorReportAndImageStalePreserveAcrossRenameWorkEndToEnd() throws Exception {
        Path dbFile = tempDir.resolve("compose_guard_and_edit.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        SqlSessionTemplate sqlSession = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        UserPreferenceProfileMapper profileMapper = sqlSession.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSession.getMapper(UserResumeMapper.class);

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("compose-guard-data").toString());
        ResumeParserService parserService = new ResumeParserService(null, null);
        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, extractor, parserService, runtimeProps
        );
        ReflectionTestUtils.setField(resumeService, "transactionManager", new DataSourceTransactionManager(ds));

        ResumeTailorService tailorService = new ResumeTailorService(resumeService, null, null);
        ResumeController controller = new ResumeController(resumeService);
        ReflectionTestUtils.setField(controller, "resumeTailorService", tailorService);

        String masterMd = """
                # 运营母版

                ## 个人优势
                5 年全渠道运营与客诉管理经验。

                ## 核心技能
                - 门店运营、数据分析、活动策划

                ## 工作经历
                ### 蓝海零售有限公司 · 门店主管（2020.04 - 2022.05）
                - 负责华东片区 3 家门店日常排班与业绩复盘
                ### 云帆商贸有限公司 · 运营经理（2022.06 - 至今）
                - 主导会员复购体系搭建与售后满意度提升

                ## 教育背景
                南京财经大学 · 工商管理 本科
                """;
        var master = resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("运营母版")
                .structuredMarkdown(masterMd)
                .build());
        Long masterId = master.resume().getId();

        // 连续优化两个不同岗位，工作经历均完整保留
        tailorService.setLlmCaller((sys, usr, expectJson, timeout) -> new AiService.AiChatResult(
                """
                {
                  "targetPositioning": "连锁门店运营与会员增长方向",
                  "tailoredSummary": "5年门店运营与会员复购实战经验。",
                  "tailoredGreeting": "您好，我有5年连锁运营经验，期待沟通。",
                  "priorityOrder": ["前置展示门店管理与会员增长成果"],
                  "rewriteSuggestions": [
                    {
                      "section": "个人优势",
                      "projectName": "",
                      "originalFocus": "5年全渠道运营经验",
                      "suggestedRewrite": "5年连锁门店统筹与会员复购运营实战，擅长排班提效与客诉闭环。",
                      "rationale": "对齐JD门店统筹诉求"
                    }
                  ],
                  "keywordAlignments": [{"keyword": "门店运营", "status": "MATCHED", "actionHint": "突出"}],
                  "trimSuggestions": ["精简早期非核心细节"]
                }
                """,
                "mock-tailor", "stop", 100, 100, 200, 50L
        ));

        var job1 = tailorService.tailorResume(masterId, ResumeModels.TailorResumeRequest.builder()
                .platform("custom")
                .customJobTitle("门店运营经理")
                .customCompanyName("公司甲")
                .customJdText("负责区域门店日常排班、业绩复盘、会员复购体系优化与售后满意度提升。")
                .build());
        var job2 = tailorService.tailorResume(masterId, ResumeModels.TailorResumeRequest.builder()
                .platform("custom")
                .customJobTitle("会员增长负责人")
                .customCompanyName("公司乙")
                .customJdText("负责连锁品牌会员复购率提升、门店协同运营及客诉管理闭环体系建设。")
                .build());
        assertTrue(job1.getTailoredMarkdown().contains("蓝海零售有限公司") && job1.getTailoredMarkdown().contains("云帆商贸有限公司"));
        assertTrue(job2.getTailoredMarkdown().contains("蓝海零售有限公司") && job2.getTailoredMarkdown().contains("云帆商贸有限公司"));

        Long tailoredId = job1.getSavedResumeId();

        assertNotEquals(tailoredId,job2.getSavedResumeId());
        assertEquals("LOCKED",job1.getGenerationMode());
        var firstDraft = resumeService.getResumeDetail(tailoredId);
        assertTrue(firstDraft.resume().isHasPendingCandidate());
        assertFalse(firstDraft.resume().isHasAccepted());
        assertTrue(firstDraft.draft().getStructuredMarkdown().isEmpty());
        var accepted = resumeService.changeTailored(tailoredId,"accept",version(firstDraft.resume().getUpdatedAt()));
        String composedMd = accepted.draft().getStructuredMarkdown();
        // 1d. 12200 字超长正文在写入入口必须直接拒绝（HTTP 400），绝不可静默截断后返回 200
        String overLimitMd = masterMd + "\n- " + "超长履历正文测试片段".repeat(1300);
        assertTrue(overLimitMd.length() > ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN);
        var overLimitResp = controller.updateResumeContent(tailoredId, ResumeModels.UpdateResumeContentRequest.builder()
                .expectedUpdatedAt(accepted.resume().getUpdatedAt()).structuredMarkdown(overLimitMd)
                .build());
        assertEquals(400, overLimitResp.getStatusCode().value(), "超出 12000 字上限的保存请求必须明确返回 400 拒绝而非静默截断");
        assertThrows(IllegalArgumentException.class,
                () -> resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                        .title("超长模板")
                        .structuredMarkdown(overLimitMd)
                        .build()),
                "新建超长简历模板同样必须拒绝而非静默截断");

        // 1f. 同岗重新生成与重试保存并发乐观锁：AI 生成等待期间用户保存了手改稿，接口必须返回 409 且保留最新手改
        com.zeqi.application.service.BossService mockBossService = mock(com.zeqi.application.service.BossService.class);
        com.zeqi.application.entity.BossJobDataEntity mockJob = new com.zeqi.application.entity.BossJobDataEntity();
        mockJob.setId(901L);
        mockJob.setJobName("区域运营经理");
        mockJob.setCompanyName("明途零售");
        mockJob.setJobDescription("负责华东区多家连锁门店运营、排班复盘与会员复购增长指标达成。");
        when(mockBossService.getBossJobById(901L)).thenReturn(mockJob);
        ResumeTailorService bossTailorService = new ResumeTailorService(resumeService, null, null);
        ReflectionTestUtils.setField(bossTailorService, "bossService", mockBossService);
        ResumeController bossTailorController = new ResumeController(resumeService);
        ReflectionTestUtils.setField(bossTailorController, "resumeTailorService", bossTailorService);
        bossTailorService.setLlmCaller((sys, usr, expectJson, timeout) -> new AiService.AiChatResult(
                "{\"targetPositioning\":\"区域运营经理\",\"tailoredSummary\":\"5年区域运营实战。\",\"tailoredGreeting\":\"您好，期待沟通\"}",
                "mock-init", "stop", 50, 50, 100, 20L));
        var initJobResp = bossTailorController.tailorResume(masterId, ResumeModels.TailorResumeRequest.builder()
                .platform("boss")
                .jobId(901L)
                .build());
        assertEquals(200, initJobResp.getStatusCode().value());
        Long bossTailoredId = (Long) initJobResp.getBody().get("savedResumeId");


        resumeService.changeTailored(bossTailoredId,"accept",
                version(resumeService.getResumeDetail(bossTailoredId).resume().getUpdatedAt()));
        bossTailorService.setLlmCaller((sys, usr, expectJson, timeout) -> {
            try {
                resumeService.updateResumeContent(bossTailoredId, ResumeModels.UpdateResumeContentRequest.builder()
                        .structuredMarkdown(masterMd + "\n- 重生成等待期间用户保存的手改稿")
                        .build());
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
            return new AiService.AiChatResult(
                    "{\"targetPositioning\":\"区域运营经理\",\"tailoredSummary\":\"稍后返回的旧重新生成结果。\",\"tailoredGreeting\":\"您好\"}",
                    "mock-regen-race", "stop", 50, 50, 100, 20L);
        });
        var regenConflictResp = bossTailorController.tailorResume(masterId, ResumeModels.TailorResumeRequest.builder()
                .workspaceId(bossTailoredId)
                .expectedUpdatedAt(resumeService.getResumeDetail(bossTailoredId).resume().getUpdatedAt())
                .platform("boss")
                .jobId(901L)
                .build());
        assertEquals(409, regenConflictResp.getStatusCode().value(), "同岗重新生成等待期间有新手改保存时，必须返回 409 拒绝覆盖");
        String preservedAfterRegen = resumeService.getResumeDetail(bossTailoredId).draft().getStructuredMarkdown();
        assertTrue(preservedAfterRegen.contains("重生成等待期间用户保存的手改稿"), "冲突拒绝后必须完整保留最新手改稿");
        var staleDto = (ResumeModels.ResumeTailorWorkbenchDto) regenConflictResp.getBody().get("tailor");
        var retryConflictResp = bossTailorController.retryTailorSave(masterId, staleDto);
        assertEquals(409, retryConflictResp.getStatusCode().value(), "携带过期版本戳的重试保存同样必须返回 409 拒绝覆盖");

        // 结构化画像独立保留，已删除的公司不进入新请求。
        String twoCompanyMasterMd = """
                # 零售运营母版

                ## 个人优势
                5 年零售管理经验。

                ## 工作经历
                ### 青屿商贸 · 门店主管（2020.04 - 2022.05）
                - 负责华东片区 3 家门店排班与业绩复盘

                ### 星野百货 · 运营经理（2022.06 - 至今）
                - 主导会员复购体系搭建与大促执行

                ## 教育背景
                南京财经大学 · 工商管理 本科
                """;
        var twoCompMaster = resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("双公司母版")
                .structuredMarkdown(twoCompanyMasterMd)
                .build());
        Long twoCompId = twoCompMaster.resume().getId();
        assertTrue(twoCompMaster.draft().getProjects().stream().anyMatch(p -> p.getName().contains("青屿商贸")),
                "初始解析后 draft.projects 含青屿商贸");

        String deletedQingyuMd = """
                # 零售运营母版

                ## 个人优势
                5 年零售管理经验。

                ## 工作经历
                ### 星野百货 · 运营经理（2022.06 - 至今）
                - 主导会员复购体系搭建与大促执行

                ## 教育背景
                南京财经大学 · 工商管理 本科
                """;
        var afterDeleteDetail = resumeService.updateResumeContent(twoCompId, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown(deletedQingyuMd)
                .build());
        assertEquals(twoCompMaster.draft().getProjects(), afterDeleteDetail.draft().getProjects());
        tailorService.setLlmCaller((sys,prompt,json,timeout) -> {
            assertFalse(prompt.contains("青屿商贸"),prompt);
            assertTrue(prompt.contains("星野百货"));
            return new AiService.AiChatResult("{\"tailoredSummary\":\"门店运营\"}","mock","stop",1,1,2,1L);
        });
        var next = tailorService.tailorResume(twoCompId,ResumeModels.TailorResumeRequest.builder().mode("GENERAL").build());
        assertFalse(next.getTailoredMarkdown().contains("青屿商贸"));
        assertFalse(afterDeleteDetail.summaryText().contains("青屿商贸"),
                "未手改简介时，正文删除青屿商贸后自动生成的 summaryText 也必须同步刷新");

        // 删公司后再点「从画像重排」，旧公司不得通过自动生成的个人概要回到母版
        var rebuiltAfterDelete = resumeService.updateResumeContent(twoCompId, ResumeModels.UpdateResumeContentRequest.builder()
                .draft(afterDeleteDetail.draft())
                .rebuildMarkdownFromDraft(true)
                .build());
        assertFalse(rebuiltAfterDelete.draft().getStructuredMarkdown().contains("青屿商贸"),
                "删除公司后再从画像重排，旧公司不得借自动概要复活回母版");

        // 删公司前先新增核心技能（且回传未改动的原 summaryText）并执行一次画像重排 -> 仍不应锁死自动简介刷新
        var twoCompWithSkill = resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("加技能重排母版")
                .structuredMarkdown(twoCompanyMasterMd)
                .build());
        Long skillMasterId = twoCompWithSkill.resume().getId();
        var skillsAddedDraft = ParsedResumeDraftDto.builder()
                .userDegree(twoCompWithSkill.draft().getUserDegree())
                .summaryText(twoCompWithSkill.summaryText())
                .coreSkills(List.of("门店运营", "会员增长"))
                .projects(twoCompWithSkill.draft().getProjects())
                .build();
        resumeService.updateResumeContent(skillMasterId, ResumeModels.UpdateResumeContentRequest.builder()
                .summaryText(twoCompWithSkill.summaryText())
                .draft(skillsAddedDraft)
                .rebuildMarkdownFromDraft(true)
                .build());
        var afterSkillAndDelete = resumeService.updateResumeContent(skillMasterId, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown(deletedQingyuMd)
                .build());
        assertFalse(afterSkillAndDelete.summaryText().contains("青屿商贸"),
                "仅新增核心技能或执行过画像重排（未手改简介）时，删公司后自动简介必须继续同步清除旧公司");
        var afterSkillDeleteRebuild = resumeService.updateResumeContent(skillMasterId, ResumeModels.UpdateResumeContentRequest.builder()
                .draft(afterSkillAndDelete.draft())
                .rebuildMarkdownFromDraft(true)
                .build());
        assertFalse(afterSkillDeleteRebuild.draft().getStructuredMarkdown().contains("青屿商贸"),
                "加技能/重排后再删公司并二次重排，旧公司不得通过个人概要复活");

        // 保护手工简介：若用户显式手改过 summaryText，后续修改正文不得覆盖用户手写简介
        resumeService.updateResumeContent(twoCompId, ResumeModels.UpdateResumeContentRequest.builder()
                .summaryText("我手写的专属打招呼简介，不可被自动刷新覆盖。")
                .build());
        var afterSecondMdEdit = resumeService.updateResumeContent(twoCompId, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown(deletedQingyuMd + "\n- 补充一条日常排班记录")
                .build());
        assertEquals("我手写的专属打招呼简介，不可被自动刷新覆盖。", afterSecondMdEdit.summaryText(),
                "用户手工维护过的简介在后续改正文时必须保留");

        var overLimitTxtParse = parserService.parseWithLocalRules(overLimitMd, null);
        assertTrue(overLimitTxtParse.warnings().stream().anyMatch(w -> w.contains("12000") && w.contains("上限")),
                "解析超过 12000 字的上传文本时必须在 warnings 中明确提示截断");

        // 1m. 代码审查 #2/#6/#8 回归：
        // (A) 0-Key 纯文本/英文标题简历：正文微调不得清空 AI 提炼或手工补充的非逐字亮点
        var plainTextMaster = resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("纯文本母版")
                .structuredMarkdown("Work Experience\nQingYu Retail 2021-2024 Store Lead\nManaged 3 stores")
                .draft(ParsedResumeDraftDto.builder()
                        .projects(List.of(ParsedResumeProjectDto.builder()
                                .name("QingYu Retail")
                                .role("Store Lead")
                                .period("2021-2024")
                                .highlights(List.of("AI提炼亮点：推动区域人效同比提升 22%"))
                                .build()))
                        .build())
                .build());
        var afterPlainEdit = resumeService.updateResumeContent(plainTextMaster.resume().getId(),
                ResumeModels.UpdateResumeContentRequest.builder()
                        .structuredMarkdown("Work Experience\nQingYu Retail 2021-2024 Store Lead\nManaged 4 flagship stores")
                        .build());
        assertEquals(1, afterPlainEdit.draft().getProjects().size());
        assertTrue(afterPlainEdit.draft().getProjects().get(0).getHighlights().contains("AI提炼亮点：推动区域人效同比提升 22%"),
                "原本不在旧正文里的 AI 提炼亮点不得因保存正文而被误清空");

        // (B) 择栖自有「### 名称（角色 · 时间）」+「- **关键词**：」+ 7 条以上亮点：保存正文不得拆坏名称或塞入关键词或截断第 7 条
        String ownFormatMd = """
                # 自有格式母版

                ## 核心项目经历
                ### 宏图商贸增长中台（运营专员 · 2020.05 - 2022.06）
                - **关键词**：数据分析、SQL、活动策划
                - 亮点一：建立日销监控看板
                - 亮点二：优化门店补货模型
                - 亮点三：推动会员复购提升 18%
                - 亮点四：落地大促预售分层触达
                - 亮点五：缩短售后响应时长至 15 分钟
                - 亮点六：编写区域巡店标准手册
                - 亮点七：带教 4 名新人主管快速独立上岗
                """;
        var ownFormatMaster = resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("自有格式母版")
                .structuredMarkdown(ownFormatMd)
                .build());
        var ownProj = ownFormatMaster.draft().getProjects().get(0);
        assertEquals("宏图商贸增长中台", ownProj.getName(), "括号内「角色 · 时间」不得残留在项目名称中");
        assertEquals("运营专员", ownProj.getRole(), "应正确拆出括号内的角色");
        assertEquals("2020.05 - 2022.06", ownProj.getPeriod(), "应正确拆出括号内的起止时间");
        assertTrue(ownProj.getHighlights().stream().noneMatch(h -> h.contains("关键词")), "「- **关键词**：」不得塞进亮点列表");
        assertEquals(7, ownProj.getHighlights().size(), "7 条职责亮点应完整保留，不得截断到 6 条");

        // (C) 同公司两段晋升同时修改其中一段的职位和时间：不得误删在位段
        String twoStintsInit = """
                # 晋升母版

                ## 工作经历
                ### 星辰电商 · 运营专员（2020.01 - 2021.12）
                - 负责日常上架与复盘
                ### 星辰电商 · 运营主管（2022.01 - 2023.12）
                - 统筹大促活动投放
                """;
        var stintMaster = resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("晋升母版")
                .structuredMarkdown(twoStintsInit)
                .build());
        var afterEditBothRoleAndPeriod = resumeService.updateResumeContent(stintMaster.resume().getId(),
                ResumeModels.UpdateResumeContentRequest.builder()
                        .structuredMarkdown("""
                                # 晋升母版

                                ## 工作经历
                                ### 星辰电商 · 运营专员（2020.01 - 2021.12）
                                - 负责日常上架与复盘
                                ### 星辰电商 · 高级运营经理（2022.03 - 至今）
                                - 统筹全域增长与大促活动投放
                                """)
                        .build());
        assertEquals(2, afterEditBothRoleAndPeriod.draft().getProjects().size(),
                "同公司两段同时改写其中一段的职位与时间时，不得把该在位段误删");

        // 3. 渲染旧图片简历 -> 手工微调保存（PUT /content 必须返回 tailorReport + manuallyEditedText=true）-> 再重命名 -> 图片依然提示过期
        resumeService.renderMarkdownToBossImage(tailoredId);
        assertFalse(resumeService.getResumeDetail(tailoredId).resume().isImagePredatesSuggestion(),
                "刚渲染完图片简历不应提示过期");

        String manualEditedMd = composedMd + "\n- 手工补充真实数据：年度复购率提升 18%";
        var putResp = controller.updateResumeContent(tailoredId, ResumeModels.UpdateResumeContentRequest.builder()
                .expectedUpdatedAt(resumeService.getResumeDetail(tailoredId).resume().getUpdatedAt())
                .structuredMarkdown(manualEditedMd)
                .build());
        assertEquals(200, putResp.getStatusCode().value());
        var putBody = putResp.getBody();
        assertNotNull(putBody);
        assertNotNull(putBody.get("tailorReport"), "PUT /{id}/content 必须返回最新 tailorReport 以同步前端保存态");
        var returnedReport = (ResumeModels.ResumeTailorWorkbenchDto) putBody.get("tailorReport");
        assertTrue(returnedReport.getTailoredMarkdown().contains("手工补充真实数据"));
        var returnedSummary = (ResumeModels.ResumeSummaryDto) putBody.get("resume");
        assertTrue(returnedSummary.isManuallyEditedText(), "手工微调正文后 manuallyEditedText 必须为 true");
        assertTrue(returnedSummary.isImagePredatesSuggestion(), "修改正文后旧图片简历必须立即标记过期");

        // 随后仅重命名标题（正文未变）-> markdownUpdatedAt 必须保留，图片过期状态不得被清掉
        var renamedResp = controller.updateResumeContent(tailoredId, ResumeModels.UpdateResumeContentRequest.builder()
                .expectedUpdatedAt(returnedSummary.getUpdatedAt()).title("公司甲·门店运营经理（定稿）")
                .build());
        assertEquals(200, renamedResp.getStatusCode().value());
        var afterRenameSummary = (ResumeModels.ResumeSummaryDto) renamedResp.getBody().get("resume");
        assertTrue(afterRenameSummary.isImagePredatesSuggestion(), "仅修改标题不得清掉已记录的图片过期状态");
        assertTrue(afterRenameSummary.isManuallyEditedText(), "仅修改标题不得丢失 manuallyEditedText 标记");
    }

    @Test
    void localParserSummaryStripsMarkdownHeadingAndEmphasisTokens() {
        ResumeParserService parser = new ResumeParserService(null, null);
        String md = """
                # 个人简历
                ## 个人优势
                - **6 年**国内电商运营经验，熟悉天猫与抖音小店从 0 到 1 孵化。
                ### 工作经历
                - 负责品牌旗舰店日常经营与大促复盘。
                """;
        var parsed = parser.parse(md, false);
        String summary = parsed.draft().getSummaryText();
        assertNotNull(summary);
        assertFalse(summary.contains("#"), "0-Key 本地打招呼简介不得混入 Markdown # 标题符号: " + summary);
        assertFalse(summary.contains("**"), "0-Key 本地打招呼简介不得混入 Markdown 粗体符号: " + summary);
    }

    private static boolean importSuggestion(UserResumeService service, Long parent, ResumeModels.SaveTailoredResumeRequest req) {
        try {
            return service.importJobSuggestion(parent, req);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static byte[] createTinyPngBytes() throws IOException {
        return createTinyImageBytes("png", 0);
    }

    private static byte[] createTinyImageBytes(String format, int rgb) throws IOException {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, rgb);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, format, baos);
        return baos.toByteArray();
    }

    private static byte[] buildZipBytes(String entryName, byte[] content) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content);
            zos.closeEntry();
        }
        return baos.toByteArray();
    }
}
