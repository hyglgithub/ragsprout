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
}
