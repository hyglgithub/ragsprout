package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.config.RagProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.domain.Chunk;
import com.ragsprout.agent.domain.ParseResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.ChunkService;
import com.ragsprout.agent.service.document.DocumentService;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.knowledge.KnowledgeSearchService;
import com.ragsprout.agent.service.knowledge.KnowledgeService;
import io.milvus.v2.service.vector.response.QueryResp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentControllerReindexTest {

    private DocumentService documentService;
    private ChunkService chunkService;
    private EmbeddingService embeddingService;
    private MilvusVectorClient milvusClient;
    private DocumentRepository documentRepository;
    private FileStorageService fileStorageService;
    private KnowledgeService knowledgeService;
    private DocumentController controller;

    @BeforeEach
    void setUp() {
        documentService = mock(DocumentService.class);
        chunkService = mock(ChunkService.class);
        embeddingService = mock(EmbeddingService.class);
        milvusClient = mock(MilvusVectorClient.class);
        documentRepository = mock(DocumentRepository.class);
        fileStorageService = mock(FileStorageService.class);
        knowledgeService = mock(KnowledgeService.class);
        RagProperties ragConfig = new RagProperties();
        ragConfig.setChunkSize(500);
        ragConfig.setChunkOverlap(50);
        controller = new DocumentController(
                documentService, chunkService, embeddingService, milvusClient,
                documentRepository, ragConfig, fileStorageService,
                knowledgeService, mock(KnowledgeSearchService.class));
    }

    private void stubDocument(String docId) {
        when(knowledgeService.requireDocument(docId)).thenReturn(Map.of(
                "doc_id", docId,
                "name", "notes.md",
                "source", "用户上传",
                "file_path", "2026/12/16/" + docId + "-notes.md"));
        when(fileStorageService.readBytes("2026/12/16/" + docId + "-notes.md"))
                .thenReturn("hello world".getBytes(StandardCharsets.UTF_8));
    }

    private void stubChunks(int count) {
        List<Chunk> chunks = new java.util.ArrayList<>();
        List<double[]> embeddings = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            Chunk chunk = new Chunk();
            chunk.setContent("chunk-" + i);
            chunks.add(chunk);
            embeddings.add(new double[]{0.1, i});
        }
        when(chunkService.chunkText(anyString(), anyInt(), anyInt(), anyString(), anyString()))
                .thenReturn(chunks);
        when(embeddingService.embedBatch(anyList())).thenReturn(embeddings);
    }

    @Test
    void reindexReplacesChunksAndUpdatesChunkCount() {
        stubDocument("doc-1");
        when(documentService.parseDocument(eq("notes.md"), any(byte[].class)))
                .thenReturn(ParseResult.success("text/markdown", "hello world", Map.of()));
        stubChunks(2);
        when(milvusClient.queryByDocId("doc-1")).thenReturn(List.of());

        ResponseEntity<Map<String, Object>> response = controller.reindexDocument("doc-1");

        assertEquals(200, response.getStatusCode().value());
        assertEquals(true, response.getBody().get("indexed"));
        assertEquals(2, response.getBody().get("chunkCount"));
        verify(milvusClient).deleteByDocId("doc-1");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> rowsCaptor = ArgumentCaptor.forClass(List.class);
        verify(milvusClient).insert(rowsCaptor.capture());
        List<Map<String, Object>> rows = rowsCaptor.getValue();
        assertEquals(2, rows.size());
        assertEquals("doc-1", rows.get(0).get("doc_id"));
        assertEquals("chunk-0", rows.get(0).get("chunk_text"));
        assertEquals("notes.md", rows.get(0).get("source"));
        assertEquals("/knowledge/doc-1/chunks", rows.get(0).get("source_url"));
        assertNotNull(rows.get(0).get("text_dense"));
        verify(documentRepository).updateChunkCount("doc-1", 2);
    }

    @Test
    void reindexAutoRenamesGenericNameWhenParseYieldsTitle() {
        String docId = "doc-img";
        when(knowledgeService.requireDocument(docId)).thenReturn(Map.of(
                "doc_id", docId,
                "name", "IMG_20261218_101010.png",
                "source", "用户上传",
                "file_path", "2026/12/18/doc.png"));
        when(fileStorageService.readBytes("2026/12/18/doc.png")).thenReturn(new byte[]{1, 2, 3});
        when(documentService.parseDocument(eq("IMG_20261218_101010.png"), any(byte[].class)))
                .thenReturn(ParseResult.success("text/plain",
                        "图片文件：IMG_20261218_101010.png\n描述：会议通知",
                        Map.of("suggestedTitle", "会议通知")));
        stubChunks(1);
        when(milvusClient.queryByDocId(docId)).thenReturn(List.of());

        ResponseEntity<Map<String, Object>> response = controller.reindexDocument(docId);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("会议通知.png", response.getBody().get("name"));
        assertEquals(true, response.getBody().get("autoRenamed"));
        assertEquals("IMG_20261218_101010.png", response.getBody().get("originalName"));
        verify(documentRepository).updateName(docId, "会议通知.png");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> rowsCaptor = ArgumentCaptor.forClass(List.class);
        verify(milvusClient).insert(rowsCaptor.capture());
        assertEquals("会议通知.png", rowsCaptor.getValue().get(0).get("source"));
        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        verify(chunkService).chunkText(contentCaptor.capture(), anyInt(), anyInt(), anyString(), anyString());
        assertTrue(contentCaptor.getValue().startsWith("图片文件：会议通知.png"), contentCaptor.getValue());
    }

    @Test
    void reindexDoesNotRenameMeaningfulDocument() {
        stubDocument("doc-1");
        when(documentService.parseDocument(eq("notes.md"), any(byte[].class)))
                .thenReturn(ParseResult.success("text/markdown", "# 新标题\n内容", Map.of()));
        stubChunks(1);
        when(milvusClient.queryByDocId("doc-1")).thenReturn(List.of());

        ResponseEntity<Map<String, Object>> response = controller.reindexDocument("doc-1");

        assertEquals(200, response.getStatusCode().value());
        assertEquals("notes.md", response.getBody().get("name"));
        assertNull(response.getBody().get("autoRenamed"));
        verify(documentRepository, never()).updateName(anyString(), anyString());
    }

    @Test
    void reindexFailsWhenStoredFileUnreadable() {
        when(knowledgeService.requireDocument("doc-1")).thenReturn(Map.of(
                "doc_id", "doc-1", "name", "notes.md", "source", "用户上传",
                "file_path", "2026/12/16/missing.md"));
        when(fileStorageService.readBytes("2026/12/16/missing.md"))
                .thenThrow(new RagException("FILE_READ_ERROR", "missing"));

        assertThrows(RagException.class, () -> controller.reindexDocument("doc-1"));

        verify(milvusClient, never()).deleteByDocId(anyString());
        verify(milvusClient, never()).insert(anyList());
        verify(documentRepository, never()).updateChunkCount(anyString(), anyInt());
    }

    @Test
    void reindexFailsWhenParseFailsWithoutTouchingIndex() {
        stubDocument("doc-1");
        when(documentService.parseDocument(eq("notes.md"), any(byte[].class)))
                .thenReturn(ParseResult.failure("unsupported"));

        assertThrows(RagException.DocumentParseException.class,
                () -> controller.reindexDocument("doc-1"));

        verify(milvusClient, never()).deleteByDocId(anyString());
        verify(milvusClient, never()).insert(anyList());
        verify(embeddingService, never()).embedBatch(anyList());
        verify(documentRepository, never()).updateChunkCount(anyString(), anyInt());
    }

    @Test
    void reindexFailsWhenNoChunksExtracted() {
        stubDocument("doc-1");
        when(documentService.parseDocument(eq("notes.md"), any(byte[].class)))
                .thenReturn(ParseResult.success("text/markdown", "   ", Map.of()));
        when(chunkService.chunkText(anyString(), anyInt(), anyInt(), anyString(), anyString()))
                .thenReturn(List.of());

        assertThrows(RagException.DocumentParseException.class,
                () -> controller.reindexDocument("doc-1"));

        verify(milvusClient, never()).deleteByDocId(anyString());
        verify(documentRepository, never()).updateChunkCount(anyString(), anyInt());
    }

    @Test
    void reindexRestoresOldChunksWhenInsertFails() {
        stubDocument("doc-1");
        when(documentService.parseDocument(eq("notes.md"), any(byte[].class)))
                .thenReturn(ParseResult.success("text/markdown", "hello world", Map.of()));
        stubChunks(1);
        when(embeddingService.embedBatch(anyList()))
                .thenReturn(List.of(new double[]{0.1}))
                .thenReturn(List.of(new double[]{0.9}));

        QueryResp.QueryResult oldChunk = QueryResp.QueryResult.builder()
                .entity(new java.util.HashMap<>(Map.of(
                        "id", 1L,
                        "chunk_text", "old text",
                        "doc_id", "doc-1",
                        "source", "notes.md",
                        "source_url", "/knowledge/doc-1/chunks")))
                .build();
        when(milvusClient.queryByDocId("doc-1")).thenReturn(List.of(oldChunk));
        doThrow(new RuntimeException("milvus insert failed"))
                .doReturn(1L)
                .when(milvusClient).insert(anyList());

        assertThrows(RagException.class, () -> controller.reindexDocument("doc-1"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> rowsCaptor = ArgumentCaptor.forClass(List.class);
        verify(milvusClient, times(2)).insert(rowsCaptor.capture());
        List<Map<String, Object>> restored = rowsCaptor.getAllValues().get(1);
        assertEquals(1, restored.size());
        assertEquals("old text", restored.get(0).get("chunk_text"));
        assertEquals("doc-1", restored.get(0).get("doc_id"));
        verify(documentRepository, never()).updateChunkCount(anyString(), anyInt());
    }
}
