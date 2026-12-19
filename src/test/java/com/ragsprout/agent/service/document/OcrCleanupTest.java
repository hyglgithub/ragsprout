package com.ragsprout.agent.service.document;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OcrCleanupTest {

    @Test
    void cleansCommonWindowsOcrArtifacts() {
        String raw = "发 布 日 期 2026 年 6 月\n"
                + "lnvoice No. GZ · 2026-0417\n"
                + "联系电话 0759 一 8800123\n"
                + "日期 2026 ． 04 ． 17\n"
                + "学年 2023 · 2024\n"
                + "金额 48，650 元\n";
        String cleaned = OcrService.cleanOcrText(raw);
        assertTrue(cleaned.contains("发布日期2026年6月"), cleaned);
        assertTrue(cleaned.contains("GZ-2026-0417"), cleaned);
        assertTrue(cleaned.contains("0759-8800123"), cleaned);
        assertTrue(cleaned.contains("2026-04-17"), cleaned);
        assertTrue(cleaned.contains("2023-2024"), cleaned);
        assertTrue(cleaned.contains("48,650"), cleaned);
    }

    @Test
    void keepsNewlinesSeparateFromCjkSpaceCleanup() {
        String cleaned = OcrService.cleanOcrText("第 一 章\n总 体 目 标");
        assertEquals("第一章\n总体目标", cleaned);
    }
}
