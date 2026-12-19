package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.config.ApiKeyProperties;
import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.service.auth.AuthTokenService;
import com.ragsprout.agent.service.rag.RagService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(RagController.class)
@Import(ApiKeyProperties.class)
class RagControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private RagService ragPipeline;

    @MockBean
    private AuthTokenService authTokenService;

    @Test
    void testQueryEndpoint() throws Exception {
        RagResponse mockResponse = new RagResponse();
        mockResponse.setAnswer("Test answer");
        mockResponse.setCitations(List.of());

        when(ragPipeline.execute(anyString(), any(), anyBoolean(), anyBoolean(), any(), anyBoolean(),
                any())).thenReturn(mockResponse);

        mockMvc.perform(post("/api/rag/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"Test question\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value("Test answer"));
    }

    @Test
    void blankQuestionReturns400() throws Exception {
        mockMvc.perform(post("/api/rag/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_QUESTION"));

        mockMvc.perform(post("/api/rag/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_QUESTION"));

        org.mockito.Mockito.verify(ragPipeline, org.mockito.Mockito.never())
                .execute(anyString(), any(), anyBoolean(), anyBoolean(), any(), anyBoolean(), any());
    }

    @Test
    void testQueryEndpointWithSessionId() throws Exception {
        RagResponse mockResponse = new RagResponse();
        mockResponse.setAnswer("Test answer");
        mockResponse.setSessionId("session-1");
        mockResponse.setCitations(List.of());

        when(ragPipeline.execute(anyString(), any(), anyBoolean(), anyBoolean(), any(), anyBoolean(),
                any())).thenReturn(mockResponse);

        mockMvc.perform(post("/api/rag/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"Test question\", \"sessionId\": \"session-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value("Test answer"))
                .andExpect(jsonPath("$.sessionId").value("session-1"));
    }

    @Test
    void testQueryForwardsAgentOptionsAndReturnsStepsWebSources() throws Exception {
        RagResponse mockResponse = new RagResponse();
        mockResponse.setAnswer("Agent answer");
        mockResponse.setIntent("agent");
        mockResponse.setSteps(List.of(new com.ragsprout.agent.domain.AgentStep(
                0, "call_1", "search_knowledge", "退货", Map.of("query", "退货"),
                "success", "命中 1 条切片", 1, List.of("退货制度.md"), null, null, 12L, "思考")));
        mockResponse.setWebSources(List.of(new com.ragsprout.agent.domain.WebSource(
                "网页", "https://example.com", "Example", null, "摘要", null)));

        when(ragPipeline.execute(eq("q"), eq("s1"), eq(true), eq(true), eq(List.of("d1")),
                eq(true), any())).thenReturn(mockResponse);

        mockMvc.perform(post("/api/rag/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"sessionId\":\"s1\",\"thinking\":true,"
                                + "\"search\":true,\"docIds\":[\"d1\"],\"replaceLastTurn\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intent").value("agent"))
                .andExpect(jsonPath("$.steps[0].tool").value("search_knowledge"))
                .andExpect(jsonPath("$.steps[0].hitSources[0]").value("退货制度.md"))
                .andExpect(jsonPath("$.webSources[0].url").value("https://example.com"));
    }

}
