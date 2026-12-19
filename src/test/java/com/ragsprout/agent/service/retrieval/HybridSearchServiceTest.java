package com.ragsprout.agent.service.retrieval;

import com.ragsprout.agent.config.RagProperties;
import com.ragsprout.agent.domain.SearchResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HybridSearchServiceTest {

    private MilvusService milvusService;
    private RerankerService rerankerService;
    private RagProperties ragConfig;
    private HybridSearchService hybridSearchService;

    @BeforeEach
    void setUp() {
        milvusService = mock(MilvusService.class);
        rerankerService = mock(RerankerService.class);
        ragConfig = new RagProperties();
        ragConfig.setTopK(3);
        ragConfig.setDenseRecallTopK(20);
        ragConfig.setSparseRecallTopK(20);
        ragConfig.setRrfK(60);
        ragConfig.setRerankCandidateTopK(8);
        hybridSearchService = new HybridSearchService(milvusService, rerankerService, ragConfig);
    }

    private SearchResult result(String id) {
        SearchResult result = new SearchResult();
        result.setChunkId(id);
        result.setContent("content-" + id);
        return result;
    }

    @Test
    void passesLargerCandidatePoolToRerankerThenLimitToTopK() {
        List<SearchResult> dense = List.of(
                result("d1"), result("d2"), result("d3"), result("d4"), result("d5"));
        List<SearchResult> sparse = List.of(
                result("s1"), result("s2"), result("s3"), result("s4"), result("s5"));
        when(milvusService.search(any(), eq(20))).thenReturn(dense);
        when(milvusService.bm25Search(anyString(), eq(20))).thenReturn(sparse);
        when(rerankerService.rerank(anyString(), anyList(), eq(3)))
                .thenAnswer(inv -> ((List<SearchResult>) inv.getArgument(1)).subList(0, 3));

        List<SearchResult> results = hybridSearchService.hybridSearch(new double[]{0.1}, "query");

        ArgumentCaptor<List<SearchResult>> candidates = ArgumentCaptor.forClass(List.class);
        verify(rerankerService).rerank(eq("query"), candidates.capture(), eq(3));
        // topK is 3, but reranker must receive the configured candidate pool (8), not just 3
        assertEquals(8, candidates.getValue().size());
        assertEquals(3, results.size());
    }

    @Test
    void candidatePoolDoesNotExceedAvailableFusedResults() {
        when(milvusService.search(any(), eq(20))).thenReturn(List.of(result("d1"), result("d2")));
        when(milvusService.bm25Search(anyString(), eq(20))).thenReturn(List.of());
        when(rerankerService.rerank(anyString(), anyList(), eq(3)))
                .thenAnswer(inv -> inv.getArgument(1));

        List<SearchResult> results = hybridSearchService.hybridSearch(new double[]{0.1}, "query");

        verify(rerankerService).rerank(eq("query"), argThat(list -> list.size() == 2), eq(3));
        assertEquals(2, results.size());
    }

    @Test
    void filteredSearchPassesFilterToDenseAndSparseRecall() {
        when(milvusService.search(any(), eq(20), eq("doc_id in [\"d1\"]")))
                .thenReturn(List.of(result("d1")));
        when(milvusService.bm25Search(eq("query"), eq(20), eq("doc_id in [\"d1\"]")))
                .thenReturn(List.of(result("d2")));
        when(rerankerService.rerank(anyString(), anyList(), eq(3)))
                .thenAnswer(inv -> inv.getArgument(1));

        List<SearchResult> results = hybridSearchService.hybridSearch(
                new double[]{0.1}, "query", "doc_id in [\"d1\"]");

        assertEquals(2, results.size());
        verify(milvusService).search(any(), eq(20), eq("doc_id in [\"d1\"]"));
        verify(milvusService).bm25Search("query", 20, "doc_id in [\"d1\"]");
        verify(milvusService, never()).search(any(), anyInt());
    }
}
