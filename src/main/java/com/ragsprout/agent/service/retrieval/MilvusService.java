package com.ragsprout.agent.service.retrieval;

import com.ragsprout.agent.domain.SearchResult;

import java.util.List;
import java.util.Map;

public interface MilvusService {
    long insertChunks(List<Map<String, Object>> rows);
    List<SearchResult> search(double[] queryVector, int topK);
    /** 带过滤条件的稠密检索（filterExpr 为 Milvus 过滤表达式，null 表示不过滤） */
    List<SearchResult> search(double[] queryVector, int topK, String filterExpr);
    List<SearchResult> bm25Search(String queryText, int topK);
    List<SearchResult> bm25Search(String queryText, int topK, String filterExpr);
}
