package com.ragsprout.agent.util;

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
        List<com.ragsprout.agent.model.ChatMessage> history = List.of(
                new com.ragsprout.agent.model.ChatMessage("user", "第一问"),
                new com.ragsprout.agent.model.ChatMessage("assistant", "第一答"),
                new com.ragsprout.agent.model.ChatMessage("user", "第二问"));

        String text = TextUtil.formatHistory(history, 1000, 200);

        assertEquals("用户：第一问\n助手：第一答\n用户：第二问\n", text);
    }

    @Test
    void formatHistoryTruncatesLongMessagesAndDropsOldestWithinBudget() {
        List<com.ragsprout.agent.model.ChatMessage> history = List.of(
                new com.ragsprout.agent.model.ChatMessage("user", "很早之前的提问"),
                new com.ragsprout.agent.model.ChatMessage("assistant", "长".repeat(10_000)),
                new com.ragsprout.agent.model.ChatMessage("user", "最近的问题"));

        String text = TextUtil.formatHistory(history, 220, 200);

        assertTrue(text.length() <= 400, "formatted history must stay within budget: " + text.length());
        assertTrue(text.contains("最近的问题"));
        assertFalse(text.contains("很早之前的提问"));
        assertTrue(text.contains("…"));
    }

    @Test
    void formatHistoryKeepsNewestMessageEvenWhenItAloneExceedsBudget() {
        List<com.ragsprout.agent.model.ChatMessage> history = List.of(
                new com.ragsprout.agent.model.ChatMessage("user", "问".repeat(1000)));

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
