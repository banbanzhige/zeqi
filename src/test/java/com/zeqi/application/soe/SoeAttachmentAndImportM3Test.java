package com.zeqi.application.soe;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.ResumeDocumentExtractor;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.ExtractedSoeRowDto;
import com.zeqi.application.soe.dto.SoeModels.NoticeImportSelectedRequest;
import com.zeqi.application.soe.dto.SoeModels.TableImportResultDto;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.mapper.SoeJobMapper;
import com.zeqi.application.soe.service.*;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SOE-M3 外部只读 CSV/XLSX 导入、DOCX/HTML 岗位表解析、0-Key 按简历筛岗与 XXE 防护单元测试。
 */
class SoeAttachmentAndImportM3Test {

    @Test
    void nativeXlsxParserHandlesTitleRowMergedCompanySerialDateAndRiskFlags() throws Exception {
        byte[] xlsx = buildSampleXlsx();
        SoeTableImportService.ParsedTable parsed = SoeTableImportService.parseSpreadsheetFile(xlsx, "广西某国企2026招聘计划表.xlsx");
        assertEquals(3, parsed.rows().size(), "应跳过标题行和合计行，准确提取 3 个岗位");

        ExtractedSoeRowDto r1 = parsed.rows().get(0);
        assertEquals("广西投资集团有限公司", r1.getCompanyName());
        assertEquals("软件开发岗", r1.getJobName());
        assertEquals("南宁", r1.getLocation());
        assertEquals("本科", r1.getDegree());
        assertEquals("计算机类", r1.getMajorRequirements());
        assertEquals("2026-12-25", r1.getDeadlineText(), "Excel 序列日期 46381 应自动转为 ISO 日期");

        ExtractedSoeRowDto r2 = parsed.rows().get(1);
        assertEquals("广西投资集团有限公司", r2.getCompanyName(), "空单位列应继承上一行合并单元格单位名");
        assertEquals("法务合规岗", r2.getJobName());
        assertEquals("硕士", r2.getDegree());

        ExtractedSoeRowDto r3 = parsed.rows().get(2);
        assertTrue(r3.getRiskFlags().contains("劳务派遣"), "官方表中若含劳务派遣备注必须自动标红警示");
    }

    @Test
    void csvAndDocxTableParsingAndLegacyOle2RejectionWork() throws Exception {
        String csv = "招聘单位,岗位名称,工作地点,学历要求,专业要求,备注\n"
                + "中储粮广西分公司,\"财务会计岗,南宁\",南宁,本科,会计学/财务管理,正式编制\n"
                + "广西绿城水务,给排水技术员,南宁,本科,专业不限,校园招聘\n";
        SoeTableImportService.ParsedTable csvRes = SoeTableImportService.parseSpreadsheetFile(
                csv.getBytes(StandardCharsets.UTF_8), "jobs.csv");
        assertEquals(2, csvRes.rows().size());
        assertEquals("财务会计岗,南宁", csvRes.rows().get(0).getJobName());

        byte[] docx = buildSampleDocx();
        SoeTableImportService.ParsedTable docxRes = SoeTableImportService.parseDocxTables(docx, "某央企招聘公告");
        assertEquals(2, docxRes.rows().size());
        assertEquals("电网运维工程师", docxRes.rows().get(0).getJobName());
        assertEquals("电气工程及其自动化", docxRes.rows().get(0).getMajorRequirements());

        // 旧版 OLE2 .xls 必须友好拦截
        byte[] fakeXls = new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1, 0, 0};
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> SoeTableImportService.parseSpreadsheetFile(fakeXls, "old.xls"));
        assertTrue(ex.getMessage().contains("另存为 .xlsx"));
    }

    @Test
    void xlsxParserRejectsXxeDoctypePayload() throws Exception {
        String xxeSheet = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <worksheet><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>&xxe;</t></is></c></row></sheetData></worksheet>
                """;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            zos.write(xxeSheet.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertThrows(Exception.class, () -> SoeTableImportService.parseSpreadsheetFile(baos.toByteArray(), "evil.xlsx"));
    }

    @Test
    void zeroKeyResumeScreeningClassifiesEligibleMaybeIneligibleAccurately() {
        List<ExtractedSoeRowDto> rows = List.of(
                ExtractedSoeRowDto.builder().rowIndex(1).companyName("广西电网").jobName("信息系统开发岗")
                        .location("南宁").degree("本科或硕士").majorRequirements("计算机类").build(),
                ExtractedSoeRowDto.builder().rowIndex(2).companyName("中储粮").jobName("综合管理岗")
                        .location("南宁").degree("本科").majorRequirements("专业不限").build(),
                ExtractedSoeRowDto.builder().rowIndex(3).companyName("广西投资").jobName("战略研究岗")
                        .location("南宁").degree("硕士").majorRequirements("计算机类").build(),
                ExtractedSoeRowDto.builder().rowIndex(4).companyName("北部湾投资").jobName("法务专员")
                        .location("南宁").degree("本科").majorRequirements("法学类").build(),
                ExtractedSoeRowDto.builder().rowIndex(5).companyName("某研究院").jobName("研究员")
                        .location("南宁").degree("学历不限").majorRequirements("计算机类")
                        .notes("须具有全日制硕士及以上学历。").build()
        );

        SoeNoticeAttachmentService.UserScreeningContext ctx = new SoeNoticeAttachmentService.UserScreeningContext(
                "本科", "软件工程", "南宁", List.of("Java", "后端开发"), "本人本科毕业于软件工程专业", "主简历"
        );

        List<ExtractedSoeRowDto> screened = SoeNoticeAttachmentService.screenRowsAgainstProfile(rows, ctx);
        Map<String, ExtractedSoeRowDto> byJob = new LinkedHashMap<>();
        for (ExtractedSoeRowDto r : screened) byJob.put(r.getJobName(), r);

        assertEquals(SoeModels.ELIGIBILITY_ELIGIBLE, byJob.get("信息系统开发岗").getEligibility(),
                "软件工程应通过国标学科大类命中计算机类");
        assertEquals(SoeModels.ELIGIBILITY_ELIGIBLE, byJob.get("综合管理岗").getEligibility(),
                "专业不限必须自动放行");
        assertEquals(SoeModels.ELIGIBILITY_INELIGIBLE, byJob.get("战略研究岗").getEligibility(),
                "要求硕士但本人本科必须判定为不符合");
        assertEquals(SoeModels.ELIGIBILITY_INELIGIBLE, byJob.get("法务专员").getEligibility(),
                "法学类与软件工程不匹配应判定为不符合");
        assertEquals(SoeModels.ELIGIBILITY_INELIGIBLE, byJob.get("研究员").getEligibility(),
                "原标不限但备注要求硕士应判为不符合");
        assertEquals("学历不限", byJob.get("研究员").getDegree(), "附件行原始 degree 应保留");
        assertEquals("硕士", byJob.get("研究员").getEffectiveDegree(), "附件行必须透出有效学历供界面展示一致");
        // 排序检查：ELIGIBLE 必须排在 INELIGIBLE 前面
        assertEquals(SoeModels.ELIGIBILITY_ELIGIBLE, screened.get(0).getEligibility());
        assertEquals(SoeModels.ELIGIBILITY_ELIGIBLE, screened.get(1).getEligibility());
        assertEquals(SoeModels.ELIGIBILITY_INELIGIBLE, screened.get(2).getEligibility());
    }

    @Test
    void workbookMergesSheetsAndKeepsPositionCodesAndDeadlineTimes() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            writeXml(zip, "xl/worksheets/sheet1.xml", """
                    <worksheet><sheetData><row><c t="inlineStr"><is><t>填表说明</t></is></c></row></sheetData></worksheet>
                    """);
            writeXml(zip, "xl/worksheets/sheet2.xml", positionSheet("A01", "<v>46381.7083333333</v>", ""));
            writeXml(zip, "xl/worksheets/sheet3.xml", positionSheet("B02", "<is><t>2026-12-25 17:30</t></is>", "t=\"inlineStr\""));
            writeXml(zip, "xl/styles.xml", """
                    <styleSheet><cellXfs><xf numFmtId="0"/><xf numFmtId="22"/></cellXfs></styleSheet>
                    """);
            writeXml(zip, "xl/worksheets/sheet4.xml", positionSheet("C03", "<v>46381</v>", "s=\"1\""));
        }
        var parsed = SoeTableImportService.parseSpreadsheetFile(bytes.toByteArray(), "岗位表.xlsx");
        assertEquals(List.of("A01", "B02", "C03"), parsed.rows().stream().map(ExtractedSoeRowDto::getPositionCode).toList());
        assertEquals(List.of(1, 2, 3), parsed.rows().stream().map(ExtractedSoeRowDto::getRowIndex).toList());
        var first = SoeTableImportService.toCollectedItem(parsed.rows().getFirst(), "表", null, null, SoeModels.ENGINE_FILE_IMPORT);
        var second = SoeTableImportService.toCollectedItem(parsed.rows().get(1), "表", null, null, SoeModels.ENGINE_FILE_IMPORT);
        var midnight = SoeTableImportService.toCollectedItem(parsed.rows().getLast(), "表", null, null, SoeModels.ENGINE_FILE_IMPORT);
        assertNotEquals(first.getJobKey(), second.getJobKey());
        assertEquals(LocalDateTime.of(2026, 12, 25, 17, 0), first.getDeadlineAt());
        assertEquals(LocalDateTime.of(2026, 12, 25, 17, 30), second.getDeadlineAt());
        assertEquals(LocalDateTime.of(2026, 12, 25, 0, 0), midnight.getDeadlineAt());
    }

    @Test
    void attachmentUsesSelectedDirectionAndFallsBackLocallyWhenAiFails() throws Exception {
        var screening = new SoeNoticeAttachmentService(null, null);
        var tracks = mock(JobTrackService.class);
        var resume = mock(ResumeResolutionService.class);
        var config = mock(ConfigService.class);
        var extractor = mock(ResumeDocumentExtractor.class);
        var ai = mock(AiService.class);
        ReflectionTestUtils.setField(screening, "jobTrackService", tracks);
        ReflectionTestUtils.setField(screening, "resumeResolutionService", resume);
        ReflectionTestUtils.setField(screening, "configService", config);
        ReflectionTestUtils.setField(screening, "resumeDocumentExtractor", extractor);
        ReflectionTestUtils.setField(screening, "aiService", ai);
        when(tracks.getTrackEntityById(7L)).thenReturn(new JobTrackEntity());
        when(tracks.getProfileForTrack(7L)).thenReturn(ScoringModels.PreferenceProfileDto.builder()
                .userDegree("本科").homeCity("南宁").build());
        var snapshot = mock(ResumeResolutionService.ResolvedResumeSnapshot.class);
        when(snapshot.title()).thenReturn("方向专属简历");
        when(snapshot.sanitizedResumeText()).thenReturn("专业：会计学");
        when(resume.resolve(any(ResumeResolutionService.ResumeContext.class))).thenReturn(snapshot);
        when(config.getConfigValue(anyString())).thenReturn("configured");
        var extracted = mock(ResumeDocumentExtractor.ExtractionResult.class);
        when(extracted.rawText()).thenReturn("招聘单位|岗位名称|学历要求|专业要求\n示例单位|财务|本科或硕士|会计学");
        when(extractor.validateAndExtract(any(Path.class), anyString())).thenReturn(extracted);
        when(ai.sendChatCompletion(anyString(), anyString(), eq(true), eq(60))).thenThrow(new IllegalStateException("offline"));

        var output = screening.screenAttachment(new byte[]{1}, "附件 hr@example.test 13800138000.pdf",
                null, 7L, true, null, null, null);
        assertEquals(1, output.getEligibleCount());
        assertFalse(output.isAiUsed());
        assertTrue(output.getUserProfileSummary().contains("方向专属简历"));
        var resumeContext = ArgumentCaptor.forClass(ResumeResolutionService.ResumeContext.class);
        verify(resume).resolve(resumeContext.capture());
        assertEquals("7", resumeContext.getValue().trackId());
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(ai).sendChatCompletion(anyString(), prompt.capture(), eq(true), eq(60));
        assertFalse(prompt.getValue().contains("hr@example.test"));
        assertFalse(prompt.getValue().contains("13800138000"));
    }

    @Test
    void nationwideTargetCityDoesNotFlagConcreteCityAsMismatchInNoticeScreening() throws Exception {
        var screening = new SoeNoticeAttachmentService(null, null);
        var tracks = mock(JobTrackService.class);
        var extractor = mock(ResumeDocumentExtractor.class);
        ReflectionTestUtils.setField(screening, "jobTrackService", tracks);
        ReflectionTestUtils.setField(screening, "resumeDocumentExtractor", extractor);
        when(tracks.getTrackEntityById(8L)).thenReturn(new JobTrackEntity());
        when(tracks.getProfileForTrack(8L)).thenReturn(ScoringModels.PreferenceProfileDto.builder()
                .userDegree("本科").homeCity("全国").build());
        var extracted = mock(ResumeDocumentExtractor.ExtractionResult.class);
        when(extracted.rawText()).thenReturn("招聘单位|岗位名称|工作地点|学历要求|专业要求\n示例央企|软件研发|北京|本科|不限");
        when(extractor.validateAndExtract(any(Path.class), anyString())).thenReturn(extracted);

        var output = screening.screenAttachment(new byte[]{1}, "nationwide.pdf", null, 8L, false, null, null, null);
        assertEquals(1, output.getEligibleCount());
        assertEquals(1, output.getRows().size());
        assertTrue(output.getRows().getFirst().getMismatchReasons().isEmpty(),
                "意向城市为「全国」时不应把具体城市岗位标记为非意向城: " + output.getRows().getFirst().getMismatchReasons());
    }

    private static String positionSheet(String code, String deadline, String type) {
        return """
                <worksheet><sheetData>
                  <row>
                    <c r="A1" t="inlineStr"><is><t>岗位代码</t></is></c>
                    <c r="B1" t="inlineStr"><is><t>岗位名称</t></is></c>
                    <c r="C1" t="inlineStr"><is><t>截止时间</t></is></c>
                  </row>
                  <row>
                    <c r="A2" t="inlineStr"><is><t>%s</t></is></c>
                    <c r="B2" t="inlineStr"><is><t>同名岗位</t></is></c>
                    <c r="C2" %s>%s</c>
                  </row>
                </sheetData></worksheet>
                """.formatted(code, type, deadline);
    }

    private static void writeXml(ZipOutputStream zip, String entry, String xml) throws Exception {
        zip.putNextEntry(new ZipEntry(entry));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    @Test
    void noticeHtmlExtractionAndSelectedBatchImportWorkEndToEnd() throws Exception {
        String noticeHtml = """
                <html><body>
                  <h2>广西交通投资集团2026招聘公告</h2>
                  <p>请下载附件：<a href="./attach/2026_jobs.xlsx">岗位计划表.xlsx</a></p>
                  <table>
                    <tr><th>招聘单位</th><th>岗位名称</th><th>工作地点</th><th>学历</th><th>专业</th></tr>
                    <tr><td>广西交投科技公司</td><td>后端研发工程师</td><td>南宁</td><td>本科</td><td>计算机相关专业</td></tr>
                  </table>
                </body></html>
                """;
        List<String> attachments = SoeNoticeAttachmentService.extractAttachmentLinks(
                noticeHtml, URI.create("http://gzw.gxzf.gov.cn/zwgk/tzgg/202612/t01.html"));
        assertEquals(1, attachments.size());
        assertEquals("http://gzw.gxzf.gov.cn/zwgk/tzgg/202612/attach/2026_jobs.xlsx", attachments.get(0));

        List<List<List<String>>> tables = SoeNoticeAttachmentService.parseHtmlTables(noticeHtml);
        assertEquals(1, tables.size());
        SoeTableImportService.ParsedTable parsed = SoeTableImportService.mapGridToRows(tables.get(0), "广西交投");
        assertEquals(1, parsed.rows().size());

        // 测试一键导入选中岗位
        Map<Long, SoeJobEntity> store = new ConcurrentHashMap<>();
        AtomicLong idGen = new AtomicLong(1);
        SoeJobMapper jobMapper = Mockito.mock(SoeJobMapper.class);
        when(jobMapper.selectOne(any())).thenReturn(null);
        when(jobMapper.insert(any(SoeJobEntity.class))).thenAnswer(inv -> {
            SoeJobEntity e = inv.getArgument(0);
            e.setId(idGen.getAndIncrement());
            store.put(e.getId(), e);
            return 1;
        });

        SoeService soeService = new SoeService(null, jobMapper, null);
        SoeCollectionService collectionService = new SoeCollectionService(soeService, null, jobMapper, new SoeTrackMatcher(), List.of());
        SoeNoticeAttachmentService attachmentService = new SoeNoticeAttachmentService(jobMapper, collectionService);

        TableImportResultDto importRes = attachmentService.importSelectedRows(NoticeImportSelectedRequest.builder()
                .sourceTitle("广西交投2026公告")
                .sourceUrl("http://gzw.gxzf.gov.cn/zwgk/tzgg/202612/t01.html")
                .officialDomain("gzw.gxzf.gov.cn")
                .rows(parsed.rows())
                .build());
        assertEquals(1, importRes.getImportedNewCount());
        assertEquals(1, store.size());
        assertEquals("后端研发工程师", store.get(1L).getJobName());
    }

    // ==================== 构造测试用标准 XLSX / DOCX 字节流 ====================

    private static byte[] buildSampleXlsx() throws Exception {
        String sharedStrings = """
                <?xml version="1.0" encoding="UTF-8"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="15" uniqueCount="15">
                  <si><t>广西投资集团2026年公开招聘岗位表</t></si>
                  <si><t>招聘单位</t></si>
                  <si><t>岗位名称</t></si>
                  <si><t>工作地点</t></si>
                  <si><t>学历要求</t></si>
                  <si><t>专业要求</t></si>
                  <si><t>报名截止</t></si>
                  <si><t>备注</t></si>
                  <si><t>广西投资集团有限公司</t></si>
                  <si><t>软件开发岗</t></si>
                  <si><t>南宁</t></si>
                  <si><t>本科</t></si>
                  <si><t>计算机类</t></si>
                  <si><t>法务合规岗</t></si>
                  <si><t>硕士</t></si>
                </sst>
                """;
        // 46381 = 1899-12-30 + 46381 days = 2026-12-25
        String sheet1 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1"><c r="A1" t="s"><v>0</v></c></row>
                    <row r="2">
                      <c r="A2" t="s"><v>1</v></c>
                      <c r="B2" t="s"><v>2</v></c>
                      <c r="C2" t="s"><v>3</v></c>
                      <c r="D2" t="s"><v>4</v></c>
                      <c r="E2" t="s"><v>5</v></c>
                      <c r="F2" t="s"><v>6</v></c>
                      <c r="G2" t="s"><v>7</v></c>
                    </row>
                    <row r="3">
                      <c r="A3" t="s"><v>8</v></c>
                      <c r="B3" t="s"><v>9</v></c>
                      <c r="C3" t="s"><v>10</v></c>
                      <c r="D3" t="s"><v>11</v></c>
                      <c r="E3" t="s"><v>12</v></c>
                      <c r="F3"><v>46381</v></c>
                      <c r="G3" t="inlineStr"><is><t>正式直签</t></is></c>
                    </row>
                    <row r="4">
                      <c r="B4" t="s"><v>13</v></c>
                      <c r="C4" t="s"><v>10</v></c>
                      <c r="D4" t="s"><v>14</v></c>
                      <c r="E4" t="inlineStr"><is><t>法学类</t></is></c>
                    </row>
                    <row r="5">
                      <c r="A5" t="inlineStr"><is><t>下属物业公司</t></is></c>
                      <c r="B5" t="inlineStr"><is><t>行政前台</t></is></c>
                      <c r="C5" t="s"><v>10</v></c>
                      <c r="D5" t="s"><v>11</v></c>
                      <c r="E5" t="inlineStr"><is><t>专业不限</t></is></c>
                      <c r="G5" t="inlineStr"><is><t>本岗位为劳务派遣用工</t></is></c>
                    </row>
                    <row r="6">
                      <c r="A6" t="inlineStr"><is><t>合计</t></is></c>
                    </row>
                  </sheetData>
                </worksheet>
                """;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("xl/sharedStrings.xml"));
            zos.write(sharedStrings.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            zos.write(sheet1.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static byte[] buildSampleDocx() throws Exception {
        String documentXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:tbl>
                      <w:tr>
                        <w:tc><w:p><w:r><w:t>招聘单位</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>岗位名称</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>学历要求</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>专业要求</w:t></w:r></w:p></w:tc>
                      </w:tr>
                      <w:tr>
                        <w:tc><w:p><w:r><w:t>广西电网南宁供电局</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>电网运维工程师</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>本科</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>电气工程及其自动化</w:t></w:r></w:p></w:tc>
                      </w:tr>
                      <w:tr>
                        <w:tc><w:p><w:r><w:t>广西电网南宁供电局</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>财务资产岗</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>本科</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>会计学</w:t></w:r></w:p></w:tc>
                      </w:tr>
                    </w:tbl>
                  </w:body>
                </w:document>
                """;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("word/document.xml"));
            zos.write(documentXml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }
}
