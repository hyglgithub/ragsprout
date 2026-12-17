package com.ragsprout.agent.integration;

import com.ragsprout.agent.model.RagResponse;
import com.ragsprout.agent.service.rag.RagPipeline;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 真实链路集成测试：使用 test profile（独立 SQLite / Milvus 测试集合），
 * 需要 SILICONFLOW_API_KEY 环境变量；未配置时跳过而不是虚假通过。
 */
@SpringBootTest
@ActiveProfiles("test")
class RagIntegrationTest {

    @Autowired
    private RagPipeline ragPipeline;

    @Test
    void testEndToEndRagFlow() {
        String apiKey = System.getenv("SILICONFLOW_API_KEY");
        assumeTrue(apiKey != null && !apiKey.isBlank() && !apiKey.equals("your-api-key"),
                "SILICONFLOW_API_KEY not set, skipping integration test");

        RagResponse response = ragPipeline.execute("What is the return policy?");

        assertNotNull(response);
        assertNotNull(response.getAnswer());
        assertFalse(response.getAnswer().isBlank(), "RAG pipeline must return a non-empty answer");
        assertNotNull(response.getCitations());
    }
}
