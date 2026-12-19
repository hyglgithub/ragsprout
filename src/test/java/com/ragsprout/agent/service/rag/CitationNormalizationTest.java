package com.ragsprout.agent.service.rag;

import com.ragsprout.agent.model.Chunk;
import com.ragsprout.agent.service.generation.PromptService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CitationNormalizationTest {

    private static RagPipeline pipeline() {
        RagPipeline pipeline = Mockito.mock(RagPipeline.class, Mockito.CALLS_REAL_METHODS);
        PromptService promptService = new PromptService();
        ReflectionTestUtils.setField(pipeline, "promptService", promptService);
        return pipeline;
    }

    private static String normalize(RagPipeline pipeline, String answer, List<Chunk> chunks) throws Exception {
        Method m = RagPipeline.class.getDeclaredMethod("normalizeAnswerCitations", String.class, List.class);
        m.setAccessible(true);
        return (String) m.invoke(pipeline, answer, chunks);
    }

    @Test
    void remapsCitationToDocumentThatSupportsTheSentence() throws Exception {
        Chunk handbook = new Chunk("1", "# 团队知识库手册\n\n| 文档类型 | 切片要求 | 负责人 |\n| --- | --- | --- |\n| 接口文档 | 保留代码块 | 王强 |\n",
                "团队知识库手册.md", "/knowledge/d1/chunks", null, null);
        Chunk acceptance = new Chunk("2", "# 知识库验收规范\n\n所有上传文档需要保留原始结构与标题层级。\n表格切片必须保留表头。\n",
                "知识库验收规范.docx", "/knowledge/d2/chunks", null, null);
        String answer = "[2]\n\n接口文档的切片要求是保留代码块。具体来说，需要在更新接口文档时保留原有的代码块格式，确保代码示例的完整性。[2]";
        String normalized = normalize(pipeline(), answer, List.of(handbook, acceptance));
        assertTrue(normalized.endsWith("[1]"), "Expected remapped citation, got: " + normalized);
        assertFalse(normalized.contains("[2]"), "Leading marker should also be remapped: " + normalized);
    }

    @Test
    void remapsOutOfRangeCitationToBestMatchingDocument() throws Exception {
        Chunk first = new Chunk("1", "# 报销制度\n\n差旅报销需在出差结束后 15 个工作日内提交。", "报销制度.md",
                "/knowledge/d1/chunks", null, null);
        Chunk second = new Chunk("2", "# 考勤制度\n\n每日上下班需打卡，迟到超过 30 分钟按旷工处理。", "考勤制度.md",
                "/knowledge/d2/chunks", null, null);
        String answer = "差旅报销需在出差结束后 15 个工作日内提交[5]。";
        String normalized = normalize(pipeline(), answer, List.of(first, second));
        assertTrue(normalized.contains("[1]"), "Expected out-of-range marker mapped to [1], got: " + normalized);
        assertFalse(normalized.contains("[5]"));
    }

    @Test
    void collapsesStackedAdjacentCitationsToBestDocument() throws Exception {
        Chunk handbook = new Chunk("1", "# 团队知识库手册\n\n接口文档的切片要求是保留代码块。", "团队知识库手册.md",
                "/knowledge/d1/chunks", null, null);
        Chunk acceptance = new Chunk("2", "# 知识库验收规范\n\n所有上传文档需要保留原始结构与标题层级。", "知识库验收规范.docx",
                "/knowledge/d2/chunks", null, null);
        String answer = "接口文档的切片要求是保留代码块。[1][2]";
        String normalized = normalize(pipeline(), answer, List.of(handbook, acceptance));
        assertTrue(normalized.endsWith("[1]"), "Expected single best citation [1], got: " + normalized);
        assertFalse(normalized.contains("[2]"));
    }

    @Test
    void doesNotRewrampWhenCitedDocumentIsEquallySupported() throws Exception {
        Chunk a = new Chunk("1", "文档需要保留原有格式。", "a.md", "/knowledge/d1/chunks", null, null);
        Chunk b = new Chunk("2", "文档需要保留原有格式。", "b.md", "/knowledge/d2/chunks", null, null);
        String answer = "文档需要保留原有格式[2]。";
        String normalized = normalize(pipeline(), answer, List.of(a, b));
        assertEquals(answer, normalized);
    }
}
