package com.ragsprout.agent.service.knowledge;

import com.ragsprout.agent.domain.SearchResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.retrieval.MilvusService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeSearchServiceTest {

    private DocumentRepository documentRepository;
    private MilvusService milvusService;
    private KnowledgeSearchService service;

    @BeforeEach
    void setUp() {
        documentRepository = mock(DocumentRepository.class);
        milvusService = mock(MilvusService.class);
        service = new KnowledgeSearchService(documentRepository, milvusService);
    }

    private Map<String, Object> docRow(String id, String name, String folderId) {
        Map<String, Object> row = new HashMap<>();
        row.put("doc_id", id);
        row.put("name", name);
        row.put("folder_id", folderId);
        return row;
    }

    private SearchResult result(String docId, String content, double score) {
        SearchResult result = new SearchResult();
        result.setContent(content);
        result.setScore(score);
        result.setMetadata(Map.of("doc_id", docId));
        return result;
    }

    @Test
    void emptyQueryReturnsEmptyResult() {
        Map<String, Object> response = service.search("   ", 20);

        assertEquals(0, response.get("total"));
        assertTrue(((List<?>) response.get("results")).isEmpty());
        verifyNoInteractions(milvusService);
    }

    @Test
    void titleMatchesComeBeforeContentMatches() {
        when(documentRepository.searchByName("部署")).thenReturn(List.of(
                docRow("d1", "部署指南.md", null)));
        when(milvusService.bm25Search("部署", 20)).thenReturn(List.of(
                result("d1", "部署指南 正文", 0.9),
                result("d2", "服务器部署步骤说明", 0.8)));
        when(documentRepository.findById("d2")).thenReturn(docRow("d2", "运维手册.md", "f1"));

        Map<String, Object> response = service.search("部署", 20);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
        assertEquals(2, results.size());
        assertEquals(2, response.get("total"));
        assertEquals("d1", results.get(0).get("docId"));
        assertEquals("title", results.get(0).get("matchedIn"));
        assertEquals("d2", results.get(1).get("docId"));
        assertEquals("content", results.get(1).get("matchedIn"));
        assertEquals("f1", results.get(1).get("folderId"));
        assertTrue(results.get(1).get("snippet").toString().contains("部署"));
    }

    @Test
    void contentSearchFailureFallsBackToTitleMatches() {
        when(documentRepository.searchByName("部署")).thenReturn(List.of(
                docRow("d1", "部署指南.md", null)));
        when(milvusService.bm25Search("部署", 20)).thenThrow(new RuntimeException("milvus down"));

        Map<String, Object> response = service.search("部署", 20);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
        assertEquals(1, results.size());
        assertEquals("d1", results.get(0).get("docId"));
    }

    @Test
    void contentMatchesAreSortedByScoreAndLimited() {
        when(documentRepository.searchByName("x")).thenReturn(List.of());
        when(milvusService.bm25Search("x", 20)).thenReturn(List.of(
                result("d1", "score low x", 0.2),
                result("d2", "score high x", 0.9),
                result("d1", "score higher x", 0.5)));
        when(documentRepository.findById(anyString())).thenAnswer(inv ->
                docRow(inv.getArgument(0), inv.getArgument(0) + ".md", null));

        Map<String, Object> response = service.search("x", 1);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
        assertEquals(1, results.size());
        assertEquals("d2", results.get(0).get("docId"));
        assertEquals(2, response.get("total"));
    }

    @Test
    void buildSnippetCentersOnQuery() {
        String text = "a".repeat(100) + "关键字" + "b".repeat(100);
        String snippet = KnowledgeSearchService.buildSnippet(text, "关键字");

        assertTrue(snippet.contains("关键字"));
        assertTrue(snippet.startsWith("…"));
        assertTrue(snippet.endsWith("…"));
        assertTrue(snippet.length() <= 82);
    }

    @Test
    void escapeLikeEscapesWildcards() {
        assertEquals("100\\%\\_a\\\\b", KnowledgeSearchService.escapeLike("100%_a\\b"));
    }
}
