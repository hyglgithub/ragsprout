package com.ragsprout.agent.service.retrieval;

import com.ragsprout.agent.config.RagProperties;
import com.ragsprout.agent.domain.SearchResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class HybridSearchService {

    private final MilvusService milvusService;
    private final RerankerService rerankerService;
    private final RagProperties ragConfig;

    public List<SearchResult> hybridSearch(double[] queryVector, String queryText) {
        return hybridSearch(queryVector, queryText, null);
    }

    /**
     * 混合检索；filterExpr 非空时稠密与稀疏召回都限定在该过滤条件内（例如仅附件文档）。
     */
    public List<SearchResult> hybridSearch(double[] queryVector, String queryText, String filterExpr) {
        boolean filtered = filterExpr != null && !filterExpr.isBlank();

        // Dense recall (vector search)
        List<SearchResult> denseResults = filtered
                ? milvusService.search(queryVector, ragConfig.getDenseRecallTopK(), filterExpr)
                : milvusService.search(queryVector, ragConfig.getDenseRecallTopK());

        // Sparse recall (BM25 full-text search)
        List<SearchResult> sparseResults = filtered
                ? milvusService.bm25Search(queryText, ragConfig.getSparseRecallTopK(), filterExpr)
                : milvusService.bm25Search(queryText, ragConfig.getSparseRecallTopK());

        // RRF fusion: keep a larger candidate pool for the reranker, only truncate to topK after rerank
        List<SearchResult> fusedResults = rrfFusion(
                List.of(denseResults, sparseResults), ragConfig.getRrfK());
        int candidateLimit = Math.max(ragConfig.getTopK(), ragConfig.getRerankCandidateTopK());
        if (fusedResults.size() > candidateLimit) {
            fusedResults = new ArrayList<>(fusedResults.subList(0, candidateLimit));
        }

        // Rerank (RerankerService falls back to the fused order if rerank fails)
        return rerankerService.rerank(queryText, fusedResults, ragConfig.getTopK());
    }

    public List<SearchResult> rrfFusion(List<List<SearchResult>> resultLists, int k) {
        Map<String, Double> scoreMap = new HashMap<>();
        Map<String, SearchResult> resultMap = new HashMap<>();

        for (List<SearchResult> results : resultLists) {
            for (int rank = 0; rank < results.size(); rank++) {
                SearchResult result = results.get(rank);
                String key = result.getChunkId();

                double rrfScore = 1.0 / (k + rank + 1);
                scoreMap.merge(key, rrfScore, Double::sum);

                resultMap.putIfAbsent(key, result);
            }
        }

        return scoreMap.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .map(entry -> {
                    SearchResult result = resultMap.get(entry.getKey());
                    result.setScore(entry.getValue());
                    return result;
                })
                .collect(Collectors.toList());
    }
}
