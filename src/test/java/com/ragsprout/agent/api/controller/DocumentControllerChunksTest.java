package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.config.RagProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.ChunkService;
import com.ragsprout.agent.service.document.DocumentService;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.knowledge.KnowledgeSearchService;
import com.ragsprout.agent.service.knowledge.KnowledgeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentControllerChunksTest {

    private MilvusVectorClient milvusClient;
    private DocumentRepository documentRepository;
    private EmbeddingService embeddingService;
    private KnowledgeService knowledgeService;
    private DocumentController controller;

    @BeforeEach
    void setUp() {
        DocumentService documentService = mock(DocumentService.class);
        ChunkService chunkService = mock(ChunkService.class);
        embeddingService = mock(EmbeddingService.class);
        milvusClient = mock(MilvusVectorClient.class);
        documentRepository = mock(DocumentRepository.class);
        FileStorageService fileStorageService = mock(FileStorageService.class);
        knowledgeService = mock(KnowledgeService.class);
        RagProperties ragConfig = new RagProperties();
        controller = new DocumentController(
                documentService, chunkService, embeddingService, milvusClient,
                documentRepository, ragConfig, fileStorageService,
                knowledgeService, mock(KnowledgeSearchService.class));
    }

    private Map<String, Object> entity(long id, String docId) {
        Map<String, Object> entity = new HashMap<>();
        entity.put("id", id);
        entity.put("doc_id", docId);
        entity.put("chunk_text", "text");
        entity.put("source", "doc.md");
        entity.put("source_url", "/knowledge/" + docId + "/chunks");
        return entity;
    }

    @Test
    void deleteChunkDecrementsActualDocumentFromEntityNotQueryParam() {
        when(milvusClient.queryByPrimaryKey(10L)).thenReturn(entity(10L, "doc-A"));

        ResponseEntity<Map<String, String>> response = controller.deleteChunk("10", "doc-B");

        assertEquals(200, response.getStatusCode().value());
        verify(milvusClient).deleteByPrimaryKey(10L);
        verify(documentRepository).decrementChunkCount("doc-A");
        verify(documentRepository, never()).decrementChunkCount("doc-B");
    }

    @Test
    void deleteChunkRejectsNonNumericId() {
        RagException ex = assertThrows(RagException.class,
                () -> controller.deleteChunk("notanumber", "doc-A"));

        assertEquals("INVALID_CHUNK_ID", ex.getErrorCode());
        verify(milvusClient, never()).queryByPrimaryKey(anyLong());
        verify(milvusClient, never()).deleteByPrimaryKey(anyLong());
    }

    @Test
    void updateChunkRejectsNonNumericIdBeforeEmbedding() {
        RagException ex = assertThrows(RagException.class,
                () -> controller.updateChunk("notanumber", Map.of("text", "new text")));

        assertEquals("INVALID_CHUNK_ID", ex.getErrorCode());
        verify(embeddingService, never()).embedBatch(anyList());
        verify(milvusClient, never()).updateByPrimaryKey(anyLong(), anyString(), any());
    }

    @Test
    void updateChunkRejectsOversizedTextWith400() {
        String tooLong = "汉".repeat(3000); // 9000 UTF-8 bytes

        ResponseEntity<Map<String, String>> response =
                controller.updateChunk("10", Map.of("text", tooLong));

        assertEquals(400, response.getStatusCode().value());
        assertEquals("CHUNK_TOO_LONG", response.getBody().get("error"));
        verify(embeddingService, never()).embedBatch(anyList());
        verify(milvusClient, never()).updateByPrimaryKey(anyLong(), anyString(), any());
    }

    @Test
    void addChunkRejectsOversizedTextWith400() {
        String tooLong = "汉".repeat(3000);

        ResponseEntity<Map<String, Object>> response =
                controller.addChunk("doc-A", Map.of("text", tooLong));

        assertEquals(400, response.getStatusCode().value());
        assertEquals("CHUNK_TOO_LONG", response.getBody().get("error"));
        verify(embeddingService, never()).embedBatch(anyList());
        verify(milvusClient, never()).insert(anyList());
        verify(documentRepository, never()).incrementChunkCount(anyString());
    }

    @Test
    void updateChunkEmbedsAndReturnsNewId() {
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(new double[]{0.1, 0.2}));
        when(milvusClient.updateByPrimaryKey(eq(10L), eq("new text"), any(float[].class)))
                .thenReturn(99L);

        ResponseEntity<Map<String, String>> response =
                controller.updateChunk("10", Map.of("text", "new text"));

        assertEquals(200, response.getStatusCode().value());
        assertEquals("99", response.getBody().get("milvusId"));
    }

    @Test
    void addChunkInsertsAndIncrementsChunkCount() {
        Map<String, Object> doc = new HashMap<>();
        doc.put("doc_id", "doc-A");
        doc.put("name", "notes.md");
        when(knowledgeService.requireDocument("doc-A")).thenReturn(doc);
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(new double[]{0.1, 0.2}));

        ResponseEntity<Map<String, Object>> response =
                controller.addChunk("doc-A", Map.of("text", "hello"));

        assertEquals(200, response.getStatusCode().value());
        verify(milvusClient).insert(anyList());
        verify(documentRepository).incrementChunkCount("doc-A");
    }

    @Test
    void updateChunkReplacesIdInStoredOrderAtSamePosition() {
        when(milvusClient.queryByPrimaryKey(10L)).thenReturn(entity(10L, "doc-A"));
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(new double[]{0.1, 0.2}));
        when(milvusClient.updateByPrimaryKey(eq(10L), eq("new text"), any(float[].class)))
                .thenReturn(99L);

        controller.updateChunk("10", Map.of("text", "new text"));

        verify(documentRepository).replaceChunkInOrder("doc-A", 10L, 99L);
    }

    @Test
    void deleteChunkRemovesIdFromStoredOrder() {
        when(milvusClient.queryByPrimaryKey(10L)).thenReturn(entity(10L, "doc-A"));

        controller.deleteChunk("10", "doc-A");

        verify(documentRepository).removeChunkFromOrder("doc-A", 10L);
    }

    @Test
    void addChunkAppendsNewChunkIdsToStoredOrder() {
        Map<String, Object> doc = new HashMap<>();
        doc.put("doc_id", "doc-A");
        doc.put("name", "notes.md");
        when(knowledgeService.requireDocument("doc-A")).thenReturn(doc);
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(new double[]{0.1, 0.2}));
        when(documentRepository.findChunkOrder("doc-A")).thenReturn(List.of(1L, 2L));
        when(milvusClient.queryByDocId("doc-A"))
                .thenReturn(List.of(queryResult(2L, "doc-A"), queryResult(3L, "doc-A")));

        controller.addChunk("doc-A", Map.of("text", "hello"));

        verify(documentRepository).appendChunksToOrder("doc-A", List.of(3L));
    }

    @Test
    void getChunksOrdersByStoredChunkOrderThenRemainingIds() {
        when(milvusClient.queryByDocId("doc-A")).thenReturn(List.of(
                queryResult(9L, "doc-A"), queryResult(5L, "doc-A"), queryResult(7L, "doc-A")));
        when(documentRepository.findChunkOrder("doc-A")).thenReturn(List.of(9L, 5L));

        ResponseEntity<Map<String, Object>> response = controller.getChunks("doc-A");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> chunks = (List<Map<String, Object>>) response.getBody().get("chunks");
        assertEquals(List.of("9", "5", "7"), chunks.stream().map(c -> c.get("milvusId")).toList());
        assertEquals(0, chunks.get(0).get("chunkIndex"));
        assertEquals(2, chunks.get(2).get("chunkIndex"));
    }

    @Test
    void updateChunkInitializesStoredOrderForLegacyDocumentBeforeUpsert() {
        when(milvusClient.queryByPrimaryKey(10L)).thenReturn(entity(10L, "doc-A"));
        when(documentRepository.findChunkOrder("doc-A")).thenReturn(List.of());
        when(milvusClient.queryByDocId("doc-A")).thenReturn(List.of(
                queryResult(20L, "doc-A"), queryResult(10L, "doc-A")));
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(new double[]{0.1}));
        when(milvusClient.updateByPrimaryKey(eq(10L), eq("new"), any(float[].class))).thenReturn(99L);

        controller.updateChunk("10", Map.of("text", "new"));

        verify(documentRepository).saveChunkOrder("doc-A", List.of(99L, 20L));
    }

    @Test
    void deleteChunkWorksWithoutDocIdQueryParamUsingEntityDocId() {
        when(milvusClient.queryByPrimaryKey(10L)).thenReturn(entity(10L, "doc-A"));

        controller.deleteChunk("10", null);

        verify(documentRepository).decrementChunkCount("doc-A");
        verify(documentRepository).removeChunkFromOrder("doc-A", 10L);
    }

    private static io.milvus.v2.service.vector.response.QueryResp.QueryResult queryResult(long id, String docId) {
        Map<String, Object> entity = new HashMap<>();
        entity.put("id", id);
        entity.put("doc_id", docId);
        entity.put("chunk_text", "chunk-" + id);
        entity.put("source", "doc.md");
        return io.milvus.v2.service.vector.response.QueryResp.QueryResult.builder()
                .entity(entity)
                .build();
    }
}
