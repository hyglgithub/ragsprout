package com.ragsprout.agent.service.document;

import com.ragsprout.agent.domain.ParseResult;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class StructuredDocumentParserTest {

    private final StructuredDocumentParser parser = new StructuredDocumentParser();

    private static byte[] xlsxBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var sheet = wb.createSheet("销售明细");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("月份");
            header.createCell(1).setCellValue("销售额");
            header.createCell(2).setCellValue("备注");
            var r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue("1月");
            r1.createCell(1).setCellValue(12000);
            r1.createCell(2).setCellValue("含税 | 已核对");
            var r2 = sheet.createRow(2);
            r2.createCell(0).setCellValue("2月");
            r2.createCell(1).setCellValue(15000);

            var summary = wb.createSheet("汇总");
            var sh = summary.createRow(0);
            sh.createCell(0).setCellValue("指标");
            sh.createCell(1).setCellValue("值");
            var sr = summary.createRow(1);
            sr.createCell(0).setCellValue("合计");
            sr.createCell(1).setCellFormula("12000+15000");

            wb.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void parsesXlsxSheetsAsMarkdownTablesWithFormattedValues() throws Exception {
        ParseResult result = parser.parse("销售.xlsx", xlsxBytes());

        assertNotNull(result);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        assertEquals("text/markdown", result.getMimeType());
        String md = result.getContent();
        assertTrue(md.contains("# 销售.xlsx"), md);
        assertTrue(md.contains("## 销售明细"), md);
        assertTrue(md.contains("| 月份 | 销售额 | 备注 |"), md);
        assertTrue(md.contains("| --- | --- | --- |"), md);
        assertTrue(md.contains("| 1月 | 12000 | 含税 \\| 已核对 |"), md);
        assertTrue(md.contains("| 2月 | 15000 |"), md);
        assertTrue(md.contains("## 汇总"), md);
        assertTrue(md.contains("| 合计 | 27000 |"), md);
        assertEquals("销售明细", result.getMetadata().get("suggestedTitle"));
    }

    @Test
    void spreadsheetWithoutTextHeaderGeneratesColumnNamesAndKeepsFirstRow() throws Exception {
        byte[] bytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var sheet = wb.createSheet("Sheet1");
            var r0 = sheet.createRow(0);
            r0.createCell(0).setCellValue(1);
            r0.createCell(1).setCellValue(2);
            var r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue(3);
            r1.createCell(1).setCellValue(4);
            wb.write(out);
            bytes = out.toByteArray();
        }

        ParseResult result = parser.parse("numbers.xlsx", bytes);

        assertNotNull(result);
        assertTrue(result.isSuccess());
        String md = result.getContent();
        assertTrue(md.contains("| 列1 | 列2 |"), md);
        assertTrue(md.contains("| 1 | 2 |"), md);
        assertTrue(md.contains("| 3 | 4 |"), md);
        assertNull(result.getMetadata().get("suggestedTitle"), "default Sheet1 should not be suggested as title");
    }

    @Test
    void parsesCsvWithQuotedFieldsAndBom() {
        byte[] bytes = ("﻿姓名,部门,备注\n\"张三\",研发,\"负责 \"\"知芽\"\" 项目, 一期\"\n李四,产品,按时交付\n")
                .getBytes(StandardCharsets.UTF_8);

        ParseResult result = parser.parse("团队.csv", bytes);

        assertNotNull(result);
        assertTrue(result.isSuccess());
        assertEquals("text/markdown", result.getMimeType());
        String md = result.getContent();
        assertTrue(md.contains("| 姓名 | 部门 | 备注 |"), md);
        assertTrue(md.contains("| 张三 | 研发 | 负责 \"知芽\" 项目, 一期 |"), md);
        assertTrue(md.contains("| 李四 | 产品 | 按时交付 |"), md);
        assertFalse(md.startsWith("﻿"), "BOM must be stripped");
    }

    @Test
    void decodesGbkCsv() {
        byte[] bytes = "姓名,部门\n张三,研发\n".getBytes(Charset.forName("GBK"));

        ParseResult result = parser.parse("gbk.csv", bytes);

        assertNotNull(result);
        assertTrue(result.isSuccess());
        assertTrue(result.getContent().contains("| 姓名 | 部门 |"), result.getContent());
        assertTrue(result.getContent().contains("| 张三 | 研发 |"), result.getContent());
    }

    @Test
    void delimitedFileWithoutDelimitersFallsBackToPlainText() {
        ParseResult result = parser.parse("notes.csv", "第一行\n第二行".getBytes(StandardCharsets.UTF_8));

        assertNotNull(result);
        assertTrue(result.isSuccess());
        assertEquals("text/plain", result.getMimeType());
        assertTrue(result.getContent().contains("第一行"));
    }

    @Test
    void parsesDocxHeadingsListsAndTables() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var title = doc.createParagraph();
            title.setStyle("Heading1");
            title.createRun().setText("项目使用手册");

            var intro = doc.createParagraph();
            intro.createRun().setText("这是开头的简介。");

            var sub = doc.createParagraph();
            sub.setStyle("2");
            sub.createRun().setText("安装步骤");

            var step = doc.createParagraph();
            step.createRun().setText("下载并解压压缩包");
            step.setNumID(java.math.BigInteger.ONE);

            XWPFTable table = doc.createTable(2, 2);
            table.getRow(0).getCell(0).setText("步骤");
            table.getRow(0).getCell(1).setText("说明");
            table.getRow(1).getCell(0).setText("1");
            table.getRow(1).getCell(1).setText("启动服务");

            doc.write(out);
            bytes = out.toByteArray();
        }

        ParseResult result = parser.parse("manual.docx", bytes);

        assertNotNull(result);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        assertEquals("text/markdown", result.getMimeType());
        String md = result.getContent();
        assertTrue(md.contains("# 项目使用手册"), md);
        assertTrue(md.contains("这是开头的简介。"), md);
        assertTrue(md.contains("## 安装步骤"), md);
        assertTrue(md.contains("- 下载并解压压缩包"), md);
        assertTrue(md.contains("| 步骤 | 说明 |"), md);
        assertTrue(md.contains("| 1 | 启动服务 |"), md);
        assertEquals("项目使用手册", result.getMetadata().get("suggestedTitle"));
    }

    @Test
    void parsesDocxListStylesWithoutDirectNumbering() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var p1 = doc.createParagraph();
            p1.setStyle("ListBullet");
            p1.createRun().setText("下载并解压安装包");
            var p2 = doc.createParagraph();
            p2.setStyle("ListNumber");
            p2.createRun().setText("运行初始化脚本");
            var p3 = doc.createParagraph();
            p3.setStyle("列表段落");
            p3.createRun().setText("检查服务状态");
            doc.write(out);
            bytes = out.toByteArray();
        }

        ParseResult result = parser.parse("list.docx", bytes);

        assertNotNull(result);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        String md = result.getContent();
        assertTrue(md.contains("- 下载并解压安装包"), md);
        assertTrue(md.contains("- 运行初始化脚本"), md);
        assertTrue(md.contains("- 检查服务状态"), md);
    }

    @Test
    void keepsLongDocxCoreTitleForDownstreamAutoTitleTruncation() throws Exception {
        byte[] bytes;
        String longTitle = "项目部署指南".repeat(20);
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.getProperties().getCoreProperties().setTitle(longTitle);
            doc.createParagraph().createRun().setText("正文内容");
            doc.write(out);
            bytes = out.toByteArray();
        }

        ParseResult result = parser.parse("新建 Microsoft Word 文档.docx", bytes);

        assertNotNull(result);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        String title = result.getMetadata().get("suggestedTitle");
        assertNotNull(title, "long core title should be kept for truncation downstream");
        assertTrue(title.length() > 60, "title length: " + title.length());
        String resolved = DocumentTitleService.resolveName("新建 Microsoft Word 文档.docx", title);
        assertNotNull(resolved);
        assertTrue(resolved.endsWith(".docx"), resolved);
        assertTrue(resolved.length() < 80, "resolved title should be truncated: " + resolved);
    }

    @Test
    void ignoresEmptySheetNameForSuggestedTitle() throws Exception {
        byte[] bytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.createSheet("空表");
            var data = wb.createSheet("Sheet1");
            var r0 = data.createRow(0);
            r0.createCell(0).setCellValue("名称");
            r0.createCell(1).setCellValue("值");
            var r1 = data.createRow(1);
            r1.createCell(0).setCellValue("a");
            r1.createCell(1).setCellValue(1);
            wb.write(out);
            bytes = out.toByteArray();
        }

        ParseResult result = parser.parse("data.xlsx", bytes);

        assertNotNull(result);
        assertTrue(result.isSuccess());
        assertNull(result.getMetadata().get("suggestedTitle"));
    }

    @Test
    void returnsNullForUnhandledTypes() {
        assertNull(parser.parse("report.pdf", new byte[]{1, 2, 3}));
    }
}
