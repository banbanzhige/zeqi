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
    void r3TailoredResumeMarkdownAnchorsStructuredProjectsAndNeverFabricatesGapSkills() {
        BossJobDataEntity job = new BossJobDataEntity();
        job.setCompanyName("星澜智能");
        job.setJobName("AI 应用开发工程师");

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .userDegree("本科")
                .homeCity("南宁")
                .coreSkills(List.of("MySQL", "Java", "RAG"))
                .bonusSkills(List.of("Docker", "React"))
                .build();

        List<ParsedResumeProjectDto> structuredProjects = List.of(
                ParsedResumeProjectDto.builder()
                        .name("传统后台管理系统")
                        .period("2021.05 - 2022.08")
                        .role("后端开发")
                        .techStack(List.of("Java", "MySQL"))
                        .highlights(List.of("负责内部权限与报表模块维护"))
                        .build(),
                ParsedResumeProjectDto.builder()
                        .name("择栖智能岗位研判引擎")
                        .period("2024.01 - 2025.03")
                        .role("核心架构与开发")
                        .techStack(List.of("Java", "RAG", "Docker"))
                        .highlights(List.of("构建本地优先的 10 维匹配与证据溯源流水线"))
                        .build()
        );

        ResumeTailorPackDto pack = ResumeTailorPackDto.builder()
                .targetPositioning("AI 应用与 RAG 工程化开发工程师")
                .tailoredSummary("具备扎实 Java 工程化与 RAG 落地经验，擅长构建低延迟、可溯源的 AI 应用闭环。")
                .keywordAlignments(List.of(
                        ResumeKeywordAlignmentDto.builder().keyword("RAG").status("MATCHED").actionHint("已命中").build(),
                        ResumeKeywordAlignmentDto.builder().keyword("Docker").status("EMPHASIZE").actionHint("建议前置").build(),
                        ResumeKeywordAlignmentDto.builder().keyword("C++内核开发").status("GAP").actionHint("真实缺口严禁虚构").build()
                ))
                .rewriteSuggestions(List.of(
                        ResumeRewriteItemDto.builder()
                                .section("项目经历")
                                .projectName("择栖智能岗位研判引擎")
                                .originalFocus("构建本地匹配流水线")
                                .suggestedRewrite("主导择栖 AI 研判与 RAG 证据溯源引擎落地，覆盖 10 维打分与防幻觉校验（[待补充真实数据，如：日均处理岗位数]）。")
                                .rationale("直接命中 JD 的 RAG 工程化诉求")
                                .build()
                ))
                .build();

        String tailoredMd = AiDeepAnalysisService.buildTailoredResumeMarkdown(
                job,
                profile,
                "教育背景：本科 计算机科学（2017 - 2021）",
                pack,
                structuredProjects
        );

        assertTrue(tailoredMd.contains("# 个人简历 · AI 应用与 RAG 工程化开发工程师"));
        assertTrue(tailoredMd.contains("## 核心项目经历"));
        assertTrue(tailoredMd.contains("主导择栖 AI 研判与 RAG 证据溯源引擎落地"));
        assertTrue(tailoredMd.contains("教育背景：本科 计算机科学（2017 - 2021）"));
        // 定制版完整简历必须纯净可投，不得混入内部批注、修改建议提示或母版重复底稿
        assertFalse(tailoredMd.contains("定制优化表述"));
        assertFalse(tailoredMd.contains("请合并至对应履历位置"));
        assertFalse(tailoredMd.contains("母版已脱敏底稿"));
        assertFalse(tailoredMd.contains("投递前请补回"));
        assertFalse(tailoredMd.contains("目标岗位：星澜智能"));
        // 命中锚定改写的项目必须排在无关项目之前
        assertTrue(
                tailoredMd.indexOf("择栖智能岗位研判引擎") < tailoredMd.indexOf("传统后台管理系统"),
                "被 Stage 3 锚定改写的真实项目应自动前置展示"
        );
        // 真实技能按 JD 命中前置，绝不把 GAP 缺口词编造进核心技能
        int skillsIdx = tailoredMd.indexOf("## 核心技能");
        int projectsIdx = tailoredMd.indexOf("## 核心项目经历");
        String skillsSection = tailoredMd.substring(skillsIdx, projectsIdx);
        assertTrue(skillsSection.indexOf("RAG") < skillsSection.indexOf("MySQL"));
        assertFalse(skillsSection.contains("C++内核开发"), "严禁将 GAP 真实缺口编造进定制简历技能栏");
    }

    @Test
    void buildTailoredResumeMarkdownStripsAdviceToneWhilePreservingRealDataPlaceholders() {
        BossJobDataEntity job = new BossJobDataEntity();
        job.setJobName("运维工程师（长期夜班+可居家办公）");
        job.setCompanyName("某数科");

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .homeCity("成都")
                .coreSkills(List.of("Linux", "Shell", "Zabbix"))
                .build();

        List<ParsedResumeProjectDto> projects = List.of(
                ParsedResumeProjectDto.builder()
                        .name("Jenkins CI/CD 流水线")
                        .role("运维工程师")
                        .period("2026.11-2026.12")
                        .techStack(List.of("Jenkins", "Ansible", "Docker"))
                        .highlights(List.of("用Docker容器化部署Jenkins"))
                        .build(),
                ParsedResumeProjectDto.builder()
                        .name("神农监控平台")
                        .role("监控平台运维")
                        .period("2023.08-2026.11")
                        .highlights(List.of("负责告警研判", "建议团队引入自动化巡检脚本并主导落地"))
                        .build()
        );

        ResumeTailorPackDto pack = ResumeTailorPackDto.builder()
                .targetPositioning("3年监控值守运维工程师")
                .tailoredSummary("建议开篇直接突出核心卖点：“3年运维经验，熟悉 Zabbix 与 Prometheus 监控体系，可胜任长期夜班与异地居家值守。”")
                .rewriteSuggestions(List.of(
                        ResumeRewriteItemDto.builder()
                                .section("个人优势")
                                .projectName("")
                                .suggestedRewrite("建议在第一句先写明硬性条件：“3年运维经验，可长期固定夜班并异地居家办公”；最后一行写“可独立阅读英文技术文档（[待补充真实数据，如：英语四级/六级成绩]）”。")
                                .build(),
                        ResumeRewriteItemDto.builder()
                                .section("核心技能")
                                .projectName("")
                                .suggestedRewrite("建议按JD顺序重排为六组：【Linux与Shell】日常运维与脚本巡检（[待补充真实数据，如：CentOS版本]）；【监控】Zabbix/Prometheus+Grafana——按真实掌握程度如实写，勿夸大。")
                                .build(),
                        ResumeRewriteItemDto.builder()
                                .section("项目经历")
                                .projectName("Jenkins CI/CD 流水线")
                                .suggestedRewrite("建议保留流水线阶段，并补一句回滚结论：“- 标准化发布与回滚：参数化构建控制发布版本，可回退至任意历史版本；[待补充真实数据，如：单次发布耗时]”，Ansible部分点明“批量执行playbook推送jar并拉起服务”，对齐JD“Ansible批量执行”。")
                                .build(),
                        ResumeRewriteItemDto.builder()
                                .section("项目经历")
                                .projectName("神农监控平台")
                                .suggestedRewrite("建议改写结果导向：“- 独立承担夜班监控值守，覆盖20+政务云项目，日均研判告警200+条；[待补充真实数据，如：夜间响应时长]”，收敛策略合并为子项并精简，避免与“值守”主线并列。")
                                .build()
                ))
                .build();

        String md = AiDeepAnalysisService.buildTailoredResumeMarkdown(job, profile, "", pack, projects);
        assertFalse(md.contains("建议开篇直接突出"), "AI 生成的 tailoredSummary 指导前缀也应一并净化：\n" + md);
        assertTrue(md.contains("3年运维经验，熟悉 Zabbix 与 Prometheus 监控体系，可胜任长期夜班与异地居家值守。"), md);
        assertTrue(md.contains("建议团队引入自动化巡检脚本并主导落地"), "母版中用户真实履历包含“建议”二字不得被误删：\n" + md);
        assertFalse(md.contains("- 建议在第一句"), "导出定制简历不得夹带 AI 改写指导口吻：\n" + md);
        assertFalse(md.contains("- 建议按JD"), "导出定制简历不得夹带 AI 改写指导口吻：\n" + md);
        assertFalse(md.contains("- 建议保留"), "导出定制简历不得夹带 AI 改写指导口吻：\n" + md);
        assertFalse(md.contains("- 建议改写"), "导出定制简历不得夹带 AI 改写指导口吻：\n" + md);
        assertFalse(md.contains("对齐JD"), "不得保留“对齐JD”元指导语：\n" + md);
        assertFalse(md.contains("按真实掌握程度如实写"), "不得保留尾部编辑提醒：\n" + md);
        assertFalse(md.contains("避免与“值守”主线并列"), "不得保留结构调整批注：\n" + md);
        assertTrue(md.contains("3年运维经验，可长期固定夜班并异地居家办公"), md);
        assertTrue(md.contains("【Linux与Shell】日常运维与脚本巡检"), md);
        assertTrue(md.contains("标准化发布与回滚：参数化构建控制发布版本"), md);
        assertTrue(md.contains("批量执行playbook推送jar并拉起服务"), md);
        assertTrue(md.contains("独立承担夜班监控值守，覆盖20+政务云项目"), md);
        assertTrue(md.contains("[待补充真实数据，如：英语四级/六级成绩]"), "零编造占位符必须完整保留");
        assertTrue(md.contains("[待补充真实数据，如：单次发布耗时]"), "零编造占位符必须完整保留");
        assertTrue(md.contains("[待补充真实数据，如：夜间响应时长]"), "零编造占位符必须完整保留");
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

        // 6. 生成即自动落盘：无需二次点击保存，刷新/读取详情可直接恢复完整结构化优化建议看板
        Long tailoredId = tailorOut.getSavedResumeId();
        assertNotNull(tailoredId, "生成岗位优化建议后必须自动落盘并返回 savedResumeId");
        var persistedDetail = resumeService.getResumeDetail(tailoredId);
        assertEquals(ResumeModels.KIND_TAILORED, persistedDetail.resume().getResumeKind());
        assertEquals(999L, persistedDetail.resume().getTargetJobId());
        assertTrue(persistedDetail.resume().isHasTailorReport());
        assertEquals(1, persistedDetail.resume().getRewriteCount());
        assertNotNull(persistedDetail.tailorReport(), "详情接口必须完整恢复已持久化的结构化优化建议报告");
        assertEquals(3, persistedDetail.tailorReport().getKeywordAlignments().size());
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
    void resumeCenterTailorSynthesizesCompleteResumeForNewAndLegacyChecklistRecords() throws Exception {
        // 1. 当模型仅返回结构化改写建议（不含 tailoredMarkdown）时，后端零编造合成为完整定制版简历而非仅输出建议清单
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

        String synthesized = ResumeTailorService.buildSynthesizedTailoredResumeMarkdown(
                report, draft, draft.getStructuredMarkdown());
        assertFalse(ResumeTailorService.isChecklistOnlyMarkdown(synthesized));
        assertTrue(synthesized.contains("# 个人简历 · 高并发交易与中台架构方向 Java 工程师"));
        assertTrue(synthesized.contains("订单中台重构"));
        assertTrue(synthesized.contains("Redis 热点缓存治理"));
        assertTrue(synthesized.contains("上海大学 · 软件工程 本科"), "必须保留完整原简历教育与履历底稿");
        assertFalse(synthesized.contains("Rust"), "真实缺口 GAP 词绝不可写入定制版技能栏");
        assertFalse(synthesized.contains("母版已脱敏底稿"));
        assertFalse(synthesized.contains("请合并至对应履历位置"));
        assertFalse(synthesized.contains("定制优化表述"));

        // 验证母版已有「个人优势」「核心技能」「项目经历」章节不会被整段重复拼到文末，只保留教育背景与工作经历
        String richMasterMd = """
                # 个人简历
                ## 个人优势
                旧版泛泛介绍
                ## 核心技能
                Java、MySQL
                ## 工作经历
                2022.07 - 至今 · 星云科技 · 后端开发工程师
                - 负责核心交易链路稳定性治理
                ## 项目经历
                ### 订单中台重构
                - 支撑日均 50 万订单稳定履约
                ## 教育背景
                上海大学 · 软件工程 本科（2018 - 2022）
                """;
        String cleanSynthesized = ResumeTailorService.buildSynthesizedTailoredResumeMarkdown(report, draft, richMasterMd);
        assertTrue(cleanSynthesized.contains("星云科技 · 后端开发工程师"), "应保留母版未改写的工作经历");
        assertTrue(cleanSynthesized.contains("上海大学 · 软件工程 本科"), "应保留母版教育背景");
        assertFalse(cleanSynthesized.contains("旧版泛泛介绍"), "不应重复拼入已被定制版替换的旧个人优势");
        assertEquals(1, cleanSynthesized.split("## 个人优势", -1).length - 1, "个人优势章节不得重复出现");
        assertEquals(1, cleanSynthesized.split("## 核心技能", -1).length - 1, "核心技能章节不得重复出现");
        assertFalse(cleanSynthesized.contains("支撑日均 50 万订单稳定履约"), "已被锚定改写覆盖的旧项目亮点不应重复并列");

        // 1b. 非项目类改写（projectName 为空 / 工作经历 / 核心技能 / 未匹配项目名 / 无结构化项目）绝不可静默丢弃，
        // 且母版顶部 `# [已脱敏姓名]` + 联系方式块绝不可泄漏到个人优势下方，长定位语自动折叠进副标题避免 H1 过长
        var mixedReport = ResumeModels.ResumeTailorWorkbenchDto.builder()
                .targetCompanyName("星云智创")
                .targetJobTitle("Java 后端架构师")
                .targetPositioning("面向高并发交易中台的 Java 后端架构师（擅长缓存治理、分库分表与高可用落地）")
                .tailoredSummary("6 年高并发后端架构经验。")
                .rewriteSuggestions(List.of(
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                                .section("工作经历")
                                .projectName("")
                                .originalFocus("负责核心交易链路稳定性治理")
                                .suggestedRewrite("主导核心交易链路稳定性与容灾治理，保障大促高峰 99.99% 可用性。")
                                .build(),
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                                .section("核心技能")
                                .projectName("")
                                .suggestedRewrite("精通 Redis 热点 Key 治理、MySQL 分库分表与高并发限流降级。")
                                .build(),
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                                .section("项目经历")
                                .projectName("未收录风控引擎")
                                .suggestedRewrite("搭建实时风控规则引擎，规则热更新延迟控制在 200ms 内。")
                                .build(),
                        com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                                .section("")
                                .projectName("")
                                .suggestedRewrite("主导跨团队架构评审规范落地，故障平均恢复时间缩短 50%。")
                                .build()
                ))
                .build();
        String maskedHeaderMaster = """
                # [已脱敏姓名]

                电话：[已脱敏手机号] | 邮箱：[已脱敏邮箱] | 微信：[已脱敏微信]

                ## 个人优势
                旧版泛泛介绍

                ## 工作经历
                2022.07 - 至今 · 星云科技 · 后端开发工程师
                - 负责核心交易链路稳定性治理
                - 推动接口灰度发布体系落地

                ## 教育背景
                上海大学 · 软件工程 本科
                """;
        String mixedSynthesized = ResumeTailorService.buildSynthesizedTailoredResumeMarkdown(
                mixedReport,
                ParsedResumeDraftDto.builder().userDegree("本科").homeCity("上海").coreSkills(List.of("Java", "Redis")).build(),
                maskedHeaderMaster
        );
        assertTrue(mixedSynthesized.startsWith("# 个人简历 · Java 后端架构师\n"), "超长定位语应折叠进副标题，H1 保持简洁单行");
        assertTrue(mixedSynthesized.contains("核心定位：面向高并发交易中台的 Java 后端架构师"));
        assertTrue(mixedSynthesized.contains("主导核心交易链路稳定性与容灾治理"), "工作经历类无 projectName 改写必须保留并合入工作经历");
        assertFalse(mixedSynthesized.contains("负责核心交易链路稳定性治理"), "已被工作经历改写覆盖的原句不应重复保留");
        assertTrue(mixedSynthesized.contains("推动接口灰度发布体系落地"), "未改写的工作经历要点必须保留");
        assertTrue(mixedSynthesized.contains("精通 Redis 热点 Key 治理"), "核心技能类改写必须保留");
        assertTrue(mixedSynthesized.contains("未收录风控引擎") && mixedSynthesized.contains("实时风控规则引擎"), "未匹配结构化项目的项目改写必须保留");
        assertTrue(mixedSynthesized.contains("主导跨团队架构评审规范落地"), "空 section 且空 projectName 的改写必须保留在干净板块");
        assertFalse(mixedSynthesized.contains("## [已脱敏姓名]"), "母版顶部姓名 H1 严禁降级泄漏到正文中间");
        assertFalse(mixedSynthesized.contains("[已脱敏手机号]"), "母版顶部脱敏联系方式块严禁泄漏到正文中间");

        var hydratedClean = UserResumeService.hydrateMarkdownForLocalRender(
                mixedSynthesized,
                ResumeModels.LocalContactHeaderDto.builder()
                        .name("林知行").phone("13800138000").email("lin@example.com").wechat("wx_lin").city("上海").build()
        );
        assertTrue(hydratedClean.headerMetaItems().contains("林知行"), "正文干净无泄漏时姓名应稳定进入顶部 CONTACT_BAR");
        assertTrue(hydratedClean.headerMetaItems().contains("电话：13800138000"));
        assertTrue(hydratedClean.headerMetaItems().contains("邮箱：lin@example.com"));
        assertTrue(hydratedClean.headerMetaItems().contains("微信：wx_lin"));

        // 2. 历史仅存「建议清单」的定制记录在读取详情时自动 0-Token 合成完整定制版；用户手动微调保存后则优先展示用户修改版
        String checklistMd = ResumeTailorService.buildAdviceChecklistMarkdown(report);
        assertTrue(ResumeTailorService.isChecklistOnlyMarkdown(checklistMd));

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
            assertTrue(detailBeforeEdit.tailorReport().getTailoredMarkdown().contains("# 个人简历"),
                    "历史仅保存建议清单的记录读取时必须自动合成为完整定制版简历");
            assertTrue(detailBeforeEdit.tailorReport().getTailoredMarkdown().contains("上海大学 · 软件工程 本科"));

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

            // 3. 历史旧拼接稿（含「母版已脱敏底稿」）未手动编辑时，读取详情自动 0-Token 净化升级
            String legacyPollutedMd = "# 个人简历 · 旧版\n\n> 目标岗位：星图科技 · Java | 联系方式：[投递前请补回真实姓名 / 手机 / 邮箱]\n\n## 本岗重点微调表述（请合并至对应履历位置）\n- **[工作履历]** 测试\n\n---\n\n## 完整履历与教育背景（母版已脱敏底稿）\n" + draft.getStructuredMarkdown();
            UserResumeEntity legacyPolluted = new UserResumeEntity();
            legacyPolluted.setId(21L);
            legacyPolluted.setParentResumeId(10L);
            legacyPolluted.setTitle("星图科技·旧拼接稿");
            legacyPolluted.setResumeKind(ResumeModels.KIND_TAILORED);
            legacyPolluted.setStructuredMarkdown(legacyPollutedMd);
            legacyPolluted.setSanitizedText(legacyPollutedMd);
            report.setTailoredMarkdown(legacyPollutedMd);
            legacyPolluted.setTailorReportJson(new com.fasterxml.jackson.databind.ObjectMapper()
                    .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                    .writeValueAsString(report));
            legacyPolluted.setUpdatedAt(java.time.LocalDateTime.now().minusMinutes(30));
            store.put(21L, legacyPolluted);

            var upgradedDetail = service.getResumeDetail(21L);
            assertFalse(upgradedDetail.tailorReport().getTailoredMarkdown().contains("母版已脱敏底稿"));
            assertFalse(upgradedDetail.tailorReport().getTailoredMarkdown().contains("请合并至对应履历位置"));

            // 3b. 当母版缺少 parsed_profile_json 时，旧版污染子稿自动升级必须从母版 structuredMarkdown/sanitizedText 取材，
            // 绝不可误读子稿自身的污染正文
            UserResumeEntity masterWithoutParsed = new UserResumeEntity();
            masterWithoutParsed.setId(11L);
            masterWithoutParsed.setTitle("无解析JSON母版");
            masterWithoutParsed.setResumeKind(ResumeModels.KIND_MASTER);
            masterWithoutParsed.setParsedProfileJson(null);
            masterWithoutParsed.setStructuredMarkdown("# [已脱敏姓名]\n\n电话：[已脱敏手机号]\n\n## 工作经历\n2021 - 2025 · 蓝鲸云 · 架构师\n\n## 教育背景\n浙江大学 · 计算机 本科");
            masterWithoutParsed.setSanitizedText(masterWithoutParsed.getStructuredMarkdown());
            masterWithoutParsed.setUpdatedAt(java.time.LocalDateTime.now().minusHours(2));
            store.put(11L, masterWithoutParsed);

            UserResumeEntity legacyChildNoParentJson = new UserResumeEntity();
            legacyChildNoParentJson.setId(23L);
            legacyChildNoParentJson.setParentResumeId(11L);
            legacyChildNoParentJson.setTitle("旧污染子稿-母版无JSON");
            legacyChildNoParentJson.setResumeKind(ResumeModels.KIND_TAILORED);
            legacyChildNoParentJson.setStructuredMarkdown("# 定制简历 · 旧污染\n\n## 本岗重点微调表述（请合并至对应履历位置）\n- 污染条目\n\n## 完整履历与教育背景（母版已脱敏底稿）\n旧子稿自身内容");
            legacyChildNoParentJson.setSanitizedText(legacyChildNoParentJson.getStructuredMarkdown());
            legacyChildNoParentJson.setTailorReportJson(new com.fasterxml.jackson.databind.ObjectMapper()
                    .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                    .writeValueAsString(report));
            legacyChildNoParentJson.setUpdatedAt(java.time.LocalDateTime.now().minusMinutes(20));
            store.put(23L, legacyChildNoParentJson);

            var upgradedFromRawParent = service.getResumeDetail(23L);
            String upgradedRawParentMd = upgradedFromRawParent.tailorReport().getTailoredMarkdown();
            assertTrue(upgradedRawParentMd.contains("浙江大学 · 计算机 本科"), "母版缺 parsed_profile_json 时必须读取母版正文");
            assertTrue(upgradedRawParentMd.contains("蓝鲸云 · 架构师"));
            assertFalse(upgradedRawParentMd.contains("旧子稿自身内容"), "严禁把子稿自身污染正文回灌为母版来源");
            assertFalse(upgradedRawParentMd.contains("## [已脱敏姓名]"));
            assertFalse(upgradedRawParentMd.contains("母版已脱敏底稿"));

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

            // 5. 可选 AI 融合润色成稿：只输出纯净 Markdown 并落盘覆盖草稿
            ResumeTailorService tailorService = new ResumeTailorService(service, null, null);
            tailorService.setLlmCaller((sys, user, expectJson, timeout) -> {
                assertFalse(expectJson);
                assertTrue(user.contains("订单中台重构"));
                return new com.zeqi.application.service.AiService.AiChatResult(
                        "```markdown\n# 个人简历 · 资深 Java 后端工程师\n\n> 求职意向：资深 Java 后端工程师 | 学历：本科\n\n## 个人优势\n5 年高并发后端架构经验。\n\n## 核心项目经历\n### 订单中台重构\n- 主导核心链路重构与 Redis 热点缓存治理，日均稳定处理 50 万订单。\n\n## 教育背景\n上海大学 · 软件工程 本科\n```",
                        "",
                        "mock-model",
                        100,
                        120,
                        220,
                        50L
                );
            });
            var composed = tailorService.composeTailoredMarkdownWithAi(
                    21L,
                    ResumeModels.ComposeTailoredMarkdownRequest.builder().adoptedIndexes(List.of(0)).build()
            );
            assertTrue(composed.draft().getStructuredMarkdown().startsWith("# 个人简历 · 资深 Java 后端工程师"));
            assertFalse(composed.draft().getStructuredMarkdown().contains("```"));
            assertTrue(composed.tailorReport().getTailoredMarkdown().contains("Redis 热点缓存治理"));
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
    void cachedLegacyTailoredResumeWithAiAdviceUpgradesAndPersistsWhilePreservingManualEdits() throws Exception {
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

        // 1) 未手工编辑的 beta.2 旧缓存：读取时自动 0-Token 净化重合成并回写 SQLite（单调递增 updated_at）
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

        // 模拟自动升级前已存在一张旧渲染图片简历（文件修改时间早于净化升级），升级后必须标出 imagePredatesSuggestion=true
        Path oldImg = tempDir.resolve("data_legacy").resolve("resumes").resolve(autoCached.getId() + "/image.png");
        Files.createDirectories(oldImg.getParent());
        Files.write(oldImg, createTinyPngBytes());
        Files.setLastModifiedTime(oldImg, java.nio.file.attribute.FileTime.from(
                initialUpdatedAt.minusMinutes(10).atZone(java.time.ZoneId.systemDefault()).toInstant()));
        autoCached.setImageRelativePath(autoCached.getId() + "/image.png");
        resumeMapper.updateById(autoCached);

        assertTrue(ResumeTailorService.needsLegacySynthesisUpgrade(pollutedBeta2Md));
        assertFalse(AiDeepAnalysisService.containsAiAdviceBoilerplate("- 建议团队引入自动化巡检脚本并主导落地"),
                "用户真实履历中的“建议团队…”绝不可被误判为 AI 指导批注");

        var upgraded = service.getResumeDetail(autoCached.getId());
        String cleanedMd = upgraded.tailorReport().getTailoredMarkdown();
        assertFalse(cleanedMd.contains("- 建议"), "导出正文不得残留 AI 建议开头：\n" + cleanedMd);
        assertFalse(cleanedMd.contains("对齐JD"), "导出正文不得残留“对齐JD”：\n" + cleanedMd);
        assertFalse(cleanedMd.contains("勿夸大"), "导出正文不得残留“勿夸大”：\n" + cleanedMd);
        assertTrue(cleanedMd.contains("[待补充真实数据，如：英语等级]"), "防幻觉占位符必须完整保留：\n" + cleanedMd);
        assertTrue(cleanedMd.contains("[待补充真实数据，如：单次发布耗时]"), "防幻觉占位符必须完整保留：\n" + cleanedMd);
        assertTrue(cleanedMd.contains("电子科技大学"), "母版真实教育背景必须完整保留：\n" + cleanedMd);
        assertTrue(upgraded.resume().getUpdatedAt().isAfter(initialUpdatedAt), "持久化回写后 updated_at 必须严格单调递增");
        assertTrue(upgraded.resume().isImagePredatesSuggestion(), "净化落库后旧图片简历必须标为待刷新");
        assertTrue(service.getResumeDetail(autoCached.getId()).resume().isImagePredatesSuggestion(),
                "再次读取详情时旧图片简历过期标记必须持续生效");

        UserResumeEntity reloadedRow = resumeMapper.selectById(autoCached.getId());
        assertFalse(reloadedRow.getStructuredMarkdown().contains("- 建议"), "净化结果必须同步落库持久化");
        assertEquals(upgraded.resume().getUpdatedAt(), reloadedRow.getUpdatedAt());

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
        assertEquals(pollutedBeta2Md.trim(), manualDetail.tailorReport().getTailoredMarkdown());
        assertEquals(initialUpdatedAt, resumeMapper.selectById(manualEdited.getId()).getUpdatedAt());

        // 3) AI 面板原地净化路径同样清除批注并保留占位符
        String inPlace = AiDeepAnalysisService.sanitizeTailoredResumeMarkdownInPlace(pollutedBeta2Md);
        assertFalse(inPlace.contains("- 建议"), inPlace);
        assertFalse(inPlace.contains("对齐JD"), inPlace);
        assertFalse(inPlace.contains("勿夸大"), inPlace);
        assertTrue(inPlace.contains("[待补充真实数据，如：英语等级]"), inPlace);
    }

    @Test
    void legacyTailoredResumeNeverOverwritesWhenParentDeletedOrReplacedAndSanitizerProtectsPlaceholders() throws Exception {
        // 1) 净化器反例：括号内占位符冒号、无引号纯建议、真实履历「建议团队…」、多行批注、嵌套占位符与原始履历回退
        assertEquals("", AiDeepAnalysisService.sanitizeTailoredResumeText("建议补充监控项目的实际效果"),
                "无引号无冒号的纯编辑建议必须清除，不可裸露进简历正文");
        assertEquals("[待补充真实数据，如：生产环境部署的节点总数]",
                AiDeepAnalysisService.sanitizeTailoredResumeText("建议补充[待补充真实数据，如：生产环境部署的节点总数]"),
                "必须先保护完整占位符区间，严禁按占位符内部冒号截断");
        assertEquals("建议团队引入自动化巡检脚本并主导落地",
                AiDeepAnalysisService.sanitizeTailoredResumeText("建议团队引入自动化巡检脚本并主导落地"),
                "真实履历中的“建议团队…”必须原样保留");
        assertEquals("负责数据库集群的日常运维",
                AiDeepAnalysisService.sanitizeTailoredResumeText("建议在第一句写明：“负责数据库集群的日常运维”"));
        assertEquals("主导核心数据库巡检，管理[待补充真实数据，如：[主库/从库]生产节点总数]台",
                AiDeepAnalysisService.sanitizeTailoredResumeText(
                        "建议改为：主导核心数据库巡检，管理[待补充真实数据，如：[主库/从库]生产节点总数]台"));
        assertEquals("负责K8s集群日常巡检；编写自动化运维脚本",
                AiDeepAnalysisService.sanitizeTailoredResumeText(
                        "修改建议：\n- 负责K8s集群日常巡检\n- 编写自动化运维脚本（按真实掌握程度如实写，勿夸大）"));

        var pureCoachingRw = com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                .section("项目经历")
                .originalFocus("负责 Prometheus + Alertmanager 告警平台维护与日常巡检")
                .suggestedRewrite("建议补充监控项目的实际效果")
                .build();
        var placeholderCoachingRw = com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto.builder()
                .section("项目经历")
                .originalFocus("负责生产环境多节点容器运维")
                .suggestedRewrite("建议补充[待补充真实数据，如：生产环境部署的节点总数]")
                .build();
        assertEquals("负责 Prometheus + Alertmanager 告警平台维护与日常巡检",
                ReflectionTestUtils.invokeMethod(AiDeepAnalysisService.class, "resolveDeliverableRewriteText", pureCoachingRw),
                "纯编辑建议无法提纯正文时必须回退原始履历");
        assertEquals("负责生产环境多节点容器运维 [待补充真实数据，如：生产环境部署的节点总数]",
                ReflectionTestUtils.invokeMethod(AiDeepAnalysisService.class, "resolveDeliverableRewriteText", placeholderCoachingRw),
                "纯占位符建议回退原始履历时须同时保留完整防编造占位符");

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
        assertFalse(afterReplacedMd.contains("- 建议"), "母版替换时仍可保守原地净化可提取的批注行");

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
        assertFalse(afterDeletedMd.contains("- 建议"), afterDeletedMd);

        var checklistDetail = service.getResumeDetail(checklistForDeleted.getId());
        assertEquals(checklistOnlyOldMd.trim(), checklistDetail.tailorReport().getTailoredMarkdown(),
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
