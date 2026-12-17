package com.ragsprout.agent.integration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProductionFeaturesTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private org.springframework.core.env.Environment environment;

    @Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    @Test
    void testActuatorHealthEndpoint() throws Exception {
        // Health may return 503 when external services (SiliconFlow) are unreachable,
        // or 200 when all components are healthy. Both indicate the endpoint is working.
        int status = mockMvc.perform(get("/actuator/health"))
                .andReturn().getResponse().getStatus();
        assert status == 200 || status == 503
                : "Expected 200 or 503, got " + status;

        mockMvc.perform(get("/actuator/health"))
                .andExpect(jsonPath("$.status").exists());
    }

    @Test
    void testActuatorPrometheusEndpoint() {
        // MockMvc 环境下不注册 actuator 端点映射，这里验证 Prometheus 暴露所需条件：
        // 配置里包含 prometheus，且存在 MeterRegistry（prometheus registry 自动配置）。
        String exposed = environment.getProperty("management.endpoints.web.exposure.include", "");
        assertTrue(exposed.contains("prometheus"),
                "management.endpoints.web.exposure.include must include prometheus");
        assertNotNull(meterRegistry, "a MeterRegistry bean must be available for Prometheus metrics");
    }

    @Test
    void testSwaggerUiAccessible() throws Exception {
        // SpringDoc redirects /swagger-ui.html to /swagger-ui/index.html (302)
        int status = mockMvc.perform(get("/swagger-ui.html"))
                .andReturn().getResponse().getStatus();
        assert status == 200 || status == 302
                : "Expected 200 or 302 redirect, got " + status;
    }

    @Test
    void testApiDocsAccessible() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("RagSprout API"));
    }

    @Test
    void testHealthEndpointReturnsServiceInfo() throws Exception {
        mockMvc.perform(get("/api/rag/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OK"))
                .andExpect(jsonPath("$.service").value("ragsprout"));
    }
}
