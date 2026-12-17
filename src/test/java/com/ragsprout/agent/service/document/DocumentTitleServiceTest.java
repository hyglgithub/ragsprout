package com.ragsprout.agent.service.document;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DocumentTitleServiceTest {

    @Test
    void renamesGenericImageNameFromSuggestedTitle() {
        assertEquals("季度销售报表.jpg",
                DocumentTitleService.resolveName("IMG_20260918_123456.jpg", "季度销售报表"));
        assertEquals("收据发票.png",
                DocumentTitleService.resolveName("微信图片_20260918101010.png", "收据发票"));
        assertEquals("项目截图.png",
                DocumentTitleService.resolveName("Screenshot 2026-09-18 at 10.22.33.png", "项目截图"));
    }

    @Test
    void renamesGenericOfficeNames() {
        assertEquals("销售明细.xlsx",
                DocumentTitleService.resolveName("新建 Microsoft Excel 工作表.xlsx", "销售明细"));
        assertEquals("项目使用手册.docx",
                DocumentTitleService.resolveName("新建 Microsoft Word 文档.docx", "项目使用手册"));
        assertEquals("读书笔记.md",
                DocumentTitleService.resolveName("未命名.md", "读书笔记"));
        assertEquals("旧笔记.txt",
                DocumentTitleService.resolveName("新建文本文档.txt", "旧笔记"));
    }

    @Test
    void keepsMeaningfulFileNames() {
        assertEquals("2026销售计划.xlsx", DocumentTitleService.resolveName("2026销售计划.xlsx", "销售明细"));
        assertEquals("聊天记录.md", DocumentTitleService.resolveName("聊天记录.md", "其他标题"));
        assertEquals("team.csv", DocumentTitleService.resolveName("team.csv", "团队名单"));
    }

    @Test
    void rejectsUnsafeOrEmptyTitles() {
        assertEquals("img_001.png", DocumentTitleService.resolveName("img_001.png", "!"));
        assertEquals("img_001.png", DocumentTitleService.resolveName("img_001.png", "a"));
        assertEquals("img_001.png", DocumentTitleService.resolveName("img_001.png", "   "));
        assertEquals("img_001.png", DocumentTitleService.resolveName("img_001.png", null));
        assertEquals("img_001.png", DocumentTitleService.resolveName("img_001.png", "Sheet1"));
    }

    @Test
    void sanitizesInvalidFileSystemCharacters() {
        assertEquals("Q1 Q2 销售 汇报.xlsx",
                DocumentTitleService.resolveName("新建 Microsoft Excel 工作表.xlsx", " Q1/Q2: 销售*汇报? "));
    }

    @Test
    void truncatesLongTitlesWithinNameLimits() {
        String title = "很长的标题".repeat(30);
        String resolved = DocumentTitleService.resolveName("image.png", title);
        assertNotNull(resolved);
        assertTrue(resolved.endsWith(".png"));
        assertTrue(resolved.length() <= 80, resolved);
        assertTrue(resolved.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 250);
    }

    @Test
    void extractsMarkdownHeadingSkippingCodeFences() {
        String md = "```bash\n# 注释不是标题\n```\n\n## **项目 指南**\n\n正文";

        assertEquals("项目 指南", DocumentTitleService.extractHeading(md));
        assertEquals("结论", DocumentTitleService.extractHeading("# 结论\n正文"));
        assertNull(DocumentTitleService.extractHeading("只有正文，没有标题"));
        assertNull(DocumentTitleService.extractHeading("# " + "很长的标题".repeat(20)));
    }
}
