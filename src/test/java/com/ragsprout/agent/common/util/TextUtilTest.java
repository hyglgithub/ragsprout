package com.ragsprout.agent.common.util;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class TextUtilTest {

    @Test
    void testCleanText() {
        String dirty = "  Hello   World  \n\n\n\n  Test  ";
        String cleaned = TextUtil.cleanText(dirty);
        assertEquals("Hello World\n\nTest", cleaned);
    }

    @Test
    void testEstimateTokens() {
        String chineseText = "你好世界";
        String englishText = "Hello World";

        assertTrue(TextUtil.estimateTokens(chineseText) > 0);
        assertTrue(TextUtil.estimateTokens(englishText) > 0);
    }

    @Test
    void testRecursiveChunking() {
        String text = "First paragraph.\n\nSecond paragraph.\n\nThird paragraph.";
        List<String> chunks = TextUtil.recursiveChunk(text, 30, 5);

        assertFalse(chunks.isEmpty());
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 35);
        }
    }

    @Test
    void markdownChunkSplitsLongSingleHeadingSectionWithinBudget() {
        String body = "汉".repeat(3000);
        String md = "# 中文标题\n\n" + body;

        List<String> chunks = TextUtil.markdownChunk(md, 500, 0);

        assertTrue(chunks.size() > 1, "long markdown section must be split into multiple chunks");
        int contentChars = 0;
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 500, "chunk exceeds chunkSize: " + chunk.length());
            assertTrue(chunk.startsWith("# 中文标题"), "chunk keeps heading prefix: " + chunk.substring(0, Math.min(20, chunk.length())));
            contentChars += chunk.replace("# 中文标题", "").trim().length();
        }
        assertEquals(3000, contentChars, "all body characters must be preserved");
    }

    @Test
    void markdownChunkSplitsLongCodeSectionWithNestedHeadings() {
        String code = "```\n" + "int x = 1;\n".repeat(1500) + "```";
        String md = "# Guide\n\n## Setup\n\n" + code;

        List<String> chunks = TextUtil.markdownChunk(md, 500, 50);

        assertTrue(chunks.size() > 5);
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 500, "chunk exceeds chunkSize: " + chunk.length());
        }
        String joined = String.join("\n", chunks);
        assertTrue(joined.contains("# Guide"));
        assertTrue(joined.contains("## Setup"));
        assertTrue(joined.contains("int x = 1;"));
    }

    @Test
    void formatHistoryKeepsAllShortMessagesInOrder() {
        List<com.ragsprout.agent.domain.ChatMessage> history = List.of(
                new com.ragsprout.agent.domain.ChatMessage("user", "第一问"),
                new com.ragsprout.agent.domain.ChatMessage("assistant", "第一答"),
                new com.ragsprout.agent.domain.ChatMessage("user", "第二问"));

        String text = TextUtil.formatHistory(history, 1000, 200);

        assertEquals("用户：第一问\n助手：第一答\n用户：第二问\n", text);
    }

    @Test
    void formatHistoryTruncatesLongMessagesAndDropsOldestWithinBudget() {
        List<com.ragsprout.agent.domain.ChatMessage> history = List.of(
                new com.ragsprout.agent.domain.ChatMessage("user", "很早之前的提问"),
                new com.ragsprout.agent.domain.ChatMessage("assistant", "长".repeat(10_000)),
                new com.ragsprout.agent.domain.ChatMessage("user", "最近的问题"));

        String text = TextUtil.formatHistory(history, 220, 200);

        assertTrue(text.length() <= 400, "formatted history must stay within budget: " + text.length());
        assertTrue(text.contains("最近的问题"));
        assertFalse(text.contains("很早之前的提问"));
        assertTrue(text.contains("…"));
    }

    @Test
    void formatHistoryKeepsNewestMessageEvenWhenItAloneExceedsBudget() {
        List<com.ragsprout.agent.domain.ChatMessage> history = List.of(
                new com.ragsprout.agent.domain.ChatMessage("user", "问".repeat(1000)));

        String text = TextUtil.formatHistory(history, 120, 80);

        assertTrue(text.length() <= 120);
        assertTrue(text.startsWith("用户："));
    }

    @Test
    void formatHistoryHandlesNullAndEmpty() {
        assertEquals("", TextUtil.formatHistory(null, 100, 50));
        assertEquals("", TextUtil.formatHistory(List.of(), 100, 50));
    }

    @Test
    void truncateUtf8RespectsByteLimitWithoutSplittingCharacters() {
        assertEquals("abc", TextUtil.truncateUtf8("abc", 10));
        assertEquals("", TextUtil.truncateUtf8(null, 10));
        String truncated = TextUtil.truncateUtf8("汉字" + "a".repeat(10), 8);
        assertEquals("汉字aa", truncated);
        assertTrue(truncated.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 8);
        assertEquals("汉a", TextUtil.truncateUtf8("汉a" + "字".repeat(5), 5));
    }

    @Test
    void markdownChunkSplitsLongTableWithRepeatedHeaderAndRowsIntact() {
        StringBuilder sb = new StringBuilder("# 销售报表\n\n## 2025 明细\n\n| 月份 | 产品 | 销售额 |\n| --- | --- | --- |\n");
        for (int i = 1; i <= 60; i++) {
            sb.append("| ").append(i).append("月 | 产品").append(i % 5).append(" | ").append(1000 + i).append(" |\n");
        }

        List<String> chunks = TextUtil.markdownChunk(sb.toString(), 260, 0);

        assertTrue(chunks.size() > 3, "long table must split into several chunks");
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 260, "chunk exceeds chunkSize: " + chunk.length());
            assertTrue(chunk.contains("# 销售报表"), "chunk keeps parent heading: " + chunk);
            assertTrue(chunk.contains("## 2025 明细"), "chunk keeps section heading: " + chunk);
            assertTrue(chunk.contains("| 月份 | 产品 | 销售额 |"), "chunk repeats table header: " + chunk);
            assertTrue(chunk.contains("| --- | --- | --- |"), "chunk repeats table separator: " + chunk);
        }
        String joined = String.join("\n", chunks);
        for (int i = 1; i <= 60; i++) {
            String row = "| " + i + "月 | 产品" + (i % 5) + " | " + (1000 + i) + " |";
            assertEquals(1, countOccurrences(joined, row), "row must appear exactly once: " + row);
        }
    }

    @Test
    void markdownChunkSplitsOversizedTableRowWithoutLosingContent() {
        String bigCell = "字".repeat(160);
        String md = "# T\n\n| 列A | 列B |\n| --- | --- |\n| " + bigCell + " | x |\n| short | y |\n";

        List<String> chunks = TextUtil.markdownChunk(md, 120, 0);

        assertTrue(chunks.size() >= 2);
        int preserved = 0;
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 120, "chunk exceeds chunkSize: " + chunk.length() + " -> " + chunk);
            preserved += countOccurrences(chunk, "字");
        }
        assertEquals(160, preserved, "oversized row content must be preserved");
        String shortRowChunk = chunks.stream().filter(c -> c.contains("short")).findFirst().orElseThrow();
        assertTrue(shortRowChunk.contains("| 列A | 列B |"));
        assertTrue(shortRowChunk.contains("| --- | --- |"));
    }

    @Test
    void markdownChunkKeepsParagraphsAndTablesTogether() {
        StringBuilder sb = new StringBuilder("## 说明\n\n这是表格前的说明文字。\n\n| 键 | 值 |\n| --- | --- |\n");
        for (int i = 1; i <= 30; i++) {
            sb.append("| key").append(i).append(" | value").append(i).append(" |\n");
        }
        sb.append("\n表格后的总结段落。\n");

        List<String> chunks = TextUtil.markdownChunk(sb.toString(), 220, 0);

        String joined = String.join("\n---\n", chunks);
        assertTrue(joined.contains("这是表格前的说明文字。"));
        assertTrue(joined.contains("表格后的总结段落。"));
        assertTrue(joined.contains("| key30 | value30 |"));
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 220, "chunk exceeds chunkSize: " + chunk.length());
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int index = 0;
        while ((index = haystack.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    @Test
    void markdownChunkSplitsSiblingSectionsIntoSeparateCleanChunks() {
        String md = "# 文档\n\n简介\n\n## 第一节\n\n内容一\n\n## 第二节\n\n内容二";

        List<String> chunks = TextUtil.markdownChunk(md, 500, 0);

        assertEquals(3, chunks.size(), "parent intro and each sibling section should be separate chunks: " + chunks);
        assertEquals("# 文档\n简介", chunks.get(0));
        assertEquals("# 文档\n## 第一节\n内容一", chunks.get(1));
        assertEquals("# 文档\n## 第二节\n内容二", chunks.get(2));
        for (String chunk : chunks) {
            assertFalse(chunk.contains("# 文档\n# 文档"), "duplicate parent heading: " + chunk);
        }
    }

    @Test
    void markdownChunkSiblingTablesEachKeepTheirOwnHeadingAndHeader() {
        String md = "# 报表.xlsx\n\n## 明细\n\n| 月 | 额 |\n| --- | --- |\n| 1月 | 100 |\n\n"
                + "## 汇总\n\n| 区 | 额 |\n| --- | --- |\n| 华东 | 200 |";

        List<String> chunks = TextUtil.markdownChunk(md, 500, 0);

        assertEquals(2, chunks.size(), chunks.toString());
        assertTrue(chunks.get(0).contains("## 明细") && chunks.get(0).contains("| 月 | 额 |"), chunks.get(0));
        assertTrue(chunks.get(0).contains("| 1月 | 100 |"));
        assertFalse(chunks.get(0).contains("汇总"));
        assertTrue(chunks.get(1).contains("## 汇总") && chunks.get(1).contains("| 区 | 额 |"), chunks.get(1));
        assertFalse(chunks.get(1).contains("| 1月 | 100 |"));
    }

    @Test
    void markdownChunkSplitsWideTableIntoValidColumnGroups() {
        int cols = 20;
        StringBuilder header = new StringBuilder("|");
        StringBuilder sep = new StringBuilder("|");
        StringBuilder row1 = new StringBuilder("|");
        StringBuilder row2 = new StringBuilder("|");
        for (int i = 1; i <= cols; i++) {
            header.append(" 列标题").append(i).append("说明 |");
            sep.append(" --- |");
            row1.append(" 甲值").append(i).append(" |");
            row2.append(" 乙值").append(i).append(" |");
        }
        String md = "# 宽表\n\n" + header + "\n" + sep + "\n" + row1 + "\n" + row2;

        List<String> chunks = TextUtil.markdownChunk(md, 220, 0);

        assertTrue(chunks.size() >= 3, "wide table must split into column groups: " + chunks.size());
        String joined = String.join("\n", chunks);
        for (int i = 1; i <= cols; i++) {
            assertTrue(joined.contains("列标题" + i + "说明"), "header cell missing: " + i);
            assertTrue(joined.contains("甲值" + i), "row1 cell missing: " + i);
            assertTrue(joined.contains("乙值" + i), "row2 cell missing: " + i);
        }
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 220, "chunk exceeds chunkSize: " + chunk.length());
            assertTrue(chunk.startsWith("# 宽表"), "chunk missing heading: " + chunk);
            String[] lines = chunk.split("\n");
            // 每个表格片段都应有完整表头行 + 分隔行，且列数一致
            assertTrue(lines.length >= 4, "chunk should contain heading, header, separator and data: " + chunk);
            String[] headerCells = splitTableCells(lines[1]);
            String[] sepCells = splitTableCells(lines[2]);
            assertEquals(headerCells.length, sepCells.length, "separator cells must match header: " + chunk);
            assertTrue(headerCells.length > 0);
            for (String sepCell : sepCells) {
                assertEquals("---", sepCell.trim(), "invalid separator cell: " + chunk);
            }
            for (int i = 3; i < lines.length; i++) {
                assertTrue(lines[i].startsWith("|"), "row line must be valid table row: " + lines[i]);
                assertEquals(headerCells.length, splitTableCells(lines[i]).length, "row width must match header: " + lines[i]);
            }
        }
    }

    private static String[] splitTableCells(String line) {
        String s = line.trim();
        if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|")) s = s.substring(0, s.length() - 1);
        return s.split("\\|", -1);
    }

    private static String buildTableMarkdown(String heading, int cols, int rows) {
        StringBuilder header = new StringBuilder("|");
        StringBuilder sep = new StringBuilder("|");
        for (int i = 1; i <= cols; i++) {
            header.append(" 列标题").append(i).append("说明 |");
            sep.append(" --- |");
        }
        StringBuilder md = new StringBuilder(heading).append("\n\n").append(header).append("\n").append(sep);
        for (int r = 1; r <= rows; r++) {
            StringBuilder row = new StringBuilder("|");
            for (int i = 1; i <= cols; i++) {
                row.append(" 值").append(r).append('_').append(i).append(" |");
            }
            md.append("\n").append(row);
        }
        return md.toString();
    }

    private static void assertValidTableChunks(List<String> chunks, String heading, int maxLen) {
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= maxLen, "chunk exceeds chunkSize: " + chunk.length());
            String[] lines = chunk.split("\n");
            assertEquals(heading, lines[0], "chunk heading: " + chunk);
            int headerIndex = 1;
            while (headerIndex < lines.length && !lines[headerIndex].startsWith("|")) {
                headerIndex++;
            }
            assertTrue(headerIndex + 1 < lines.length, "missing header/separator: " + chunk);
            String headerLine = lines[headerIndex];
            String sepLine = lines[headerIndex + 1];
            int width = splitTableCells(headerLine).length;
            assertEquals(width, splitTableCells(sepLine).length, "separator width mismatch: " + chunk);
            for (int i = headerIndex + 2; i < lines.length; i++) {
                if (lines[i].isEmpty()) continue;
                assertTrue(lines[i].startsWith("|"), "row must start with |: " + lines[i]);
                assertEquals(width, splitTableCells(lines[i]).length, "row width mismatch: " + lines[i]);
            }
        }
    }

    @Test
    void markdownChunkGroupsColumnsWhenHeaderFitsButRowsAreTooWide() {
        String md = buildTableMarkdown("# 宽表", 25, 2);

        List<String> chunks = TextUtil.markdownChunk(md, 500, 0);

        assertTrue(chunks.size() >= 2, "25-col table should use column groups: " + chunks.size());
        assertValidTableChunks(chunks, "# 宽表", 500);
        String joined = String.join("\n", chunks);
        for (int i = 1; i <= 25; i++) {
            assertTrue(joined.contains("列标题" + i + "说明"), "header missing: " + i);
            assertTrue(joined.contains("值1_" + i), "row1 cell missing: " + i);
            assertTrue(joined.contains("值2_" + i), "row2 cell missing: " + i);
        }
    }

    @Test
    void markdownChunkGroupsColumnsForModerateTableWithOversizedRow() {
        StringBuilder header = new StringBuilder("|");
        StringBuilder sep = new StringBuilder("|");
        StringBuilder row = new StringBuilder("|");
        StringBuilder expectedValues = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            header.append(" 列").append((char) ('A' + i)).append(" |");
            sep.append(" --- |");
            String value = "列" + (char) ('A' + i) + "数据" + "内容".repeat(36);
            expectedValues.append(value).append("\n");
            row.append(' ').append(value).append(" |");
        }
        String md = "# 中等表\n\n" + header + "\n" + sep + "\n" + row;

        List<String> chunks = TextUtil.markdownChunk(md, 500, 0);

        assertTrue(chunks.size() >= 2, "wide-ish row should split into column groups");
        assertValidTableChunks(chunks, "# 中等表", 500);
        String joined = String.join("\n", chunks);
        for (String value : expectedValues.toString().split("\n")) {
            assertTrue(joined.contains(value), "cell value must stay intact: " + value.length());
        }
    }

    @Test
    void markdownChunkEmitsHeaderOnlyTables() {
        StringBuilder header = new StringBuilder("|");
        StringBuilder sep = new StringBuilder("|");
        for (int i = 1; i <= 30; i++) {
            header.append(" 列标题").append(i).append("说明 |");
            sep.append(" --- |");
        }
        String md = "# 仅表头\n\n" + header + "\n" + sep;

        List<String> chunks = TextUtil.markdownChunk(md, 400, 0);

        assertFalse(chunks.isEmpty(), "header-only table must not be dropped");
        assertValidTableChunks(chunks, "# 仅表头", 400);
        String joined = String.join("\n", chunks);
        for (int i = 1; i <= 30; i++) {
            assertTrue(joined.contains("列标题" + i + "说明"), "header cell missing: " + i);
        }
        assertTrue(chunks.stream().anyMatch(chunk -> chunk.contains("| --- |")), "separator must be preserved");
    }

    @Test
    void markdownChunkIgnoresHeadingsInsideFencedCodeBlocks() {
        String code = "```bash\n# 1. Clone repo\n# 2. Run app\n" + "x".repeat(600) + "\n```";
        String md = "# Title\n\n" + code + "\n\n## After\n\nAfter text.";

        List<String> chunks = TextUtil.markdownChunk(md, 300, 0);

        assertFalse(chunks.isEmpty());
        for (String chunk : chunks) {
            assertFalse(chunk.startsWith("# 1. Clone repo"), "code comment treated as heading: " + chunk);
            assertFalse(chunk.startsWith("# 2. Run app"), "code comment treated as heading: " + chunk);
            assertFalse(chunk.contains("# 1. Clone repo\n# Title"), chunk);
        }
        String joined = String.join("\n", chunks);
        assertTrue(joined.contains("# 1. Clone repo"));
        assertTrue(joined.contains("## After"));
    }
}
