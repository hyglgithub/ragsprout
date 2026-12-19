package com.ragsprout.agent.service.retrieval;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.domain.SearchResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RerankerServiceTest {

    private SiliconFlowClient client;
    private RerankerService rerankerService;

    @BeforeEach
    void setUp() {
        client = mock(SiliconFlowClient.class);
        rerankerService = new RerankerService(client);
    }

    private SearchResult result(String id) {
        SearchResult result = new SearchResult();
        result.setChunkId(id);
        result.setContent("content-" + id);
        return result;
    }

    @Test
    void fallsBackToFusedOrderWhenRerankApiFails() {
        when(client.rerank(anyString(), anyList(), anyInt()))
                .thenThrow(new RuntimeException("rerank service down"));

        List<SearchResult> results = rerankerService.rerank("query",
                List.of(result("a"), result("b"), result("c")), 2);

        assertEquals(2, results.size());
        assertEquals("a", results.get(0).getChunkId());
        assertEquals("b", results.get(1).getChunkId());
    }

    @Test
    void fallsBackToFusedOrderWhenRerankReturnsNoResults() {
        when(client.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of());

        List<SearchResult> results = rerankerService.rerank("query",
                List.of(result("a"), result("b")), 5);

        assertEquals(2, results.size());
        assertEquals("a", results.get(0).getChunkId());
        assertEquals("b", results.get(1).getChunkId());
    }

    @Test
    void reordersCandidatesByRerankScore() {
        SiliconFlowClient.RerankResult second = new SiliconFlowClient.RerankResult();
        second.setIndex(1);
        second.setScore(0.9);
        SiliconFlowClient.RerankResult first = new SiliconFlowClient.RerankResult();
        first.setIndex(0);
        first.setScore(0.2);
        when(client.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of(second, first));

        List<SearchResult> results = rerankerService.rerank("query",
                List.of(result("a"), result("b")), 2);

        assertEquals(2, results.size());
        assertEquals("b", results.get(0).getChunkId());
        assertEquals("a", results.get(1).getChunkId());
        assertEquals(0.9, results.get(0).getScore());
    }
}
