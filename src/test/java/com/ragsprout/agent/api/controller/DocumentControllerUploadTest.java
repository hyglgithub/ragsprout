package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.config.RagProperties;
import com.ragsprout.agent.domain.Chunk;
import com.ragsprout.agent.domain.ParseResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.ChunkService;
import com.ragsprout.agent.service.document.DocumentService;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.knowledge.KnowledgeSearchService;
import com.ragsprout.agent.service.knowledge.KnowledgeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentControllerUploadTest {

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

    private MultipartFile file() {
        return new MockMultipartFile("file", "doc.txt", "text/plain",
                "hello".getBytes(StandardCharsets.UTF_8));
    }

    private void stubSuccessfulParseAndEmbed(MultipartFile file) {
        when(documentRepository.findByHash(anyString())).thenReturn(null);
        when(documentService.parseFile(file))
                .thenReturn(ParseResult.success("text/plain", "hello", Map.of()));
        Chunk chunk = new Chunk();
        chunk.setContent("hello");
        when(chunkService.chunkText(anyString(), anyInt(), anyInt(), anyString(), anyString()))
                .thenReturn(List.of(chunk));
        when(embeddingService.embedBatch(anyList()))
                .thenReturn(List.of(new double[]{0.1, 0.2}));
        when(fileStorageService.store(anyString(), eq("doc.txt"), any(byte[].class)))
                .thenReturn("2026/12/16/doc.txt");
        when(knowledgeService.nextTopSortOrder(isNull())).thenReturn(0);
    }

    @Test
    void cleansUpStoredFileWhenMilvusInsertFails() {
        MultipartFile file = file();
        stubSuccessfulParseAndEmbed(file);
        doThrow(new RuntimeException("milvus down"))
                .when(milvusClient).insert(anyList());

        ResponseEntity<Map<String, Object>> response = controller.uploadDocument(file, null, null);

        assertEquals(500, response.getStatusCode().value());
        verify(fileStorageService).delete("2026/12/16/doc.txt");
        verify(documentRepository, never()).save(anyString(), anyString(), anyString(), anyInt(),
                anyString(), anyString(), any(), anyInt());
    }

    @Test
    void cleansUpMilvusChunksAndFileWhenMetadataSaveFails() {
        MultipartFile file = file();
        stubSuccessfulParseAndEmbed(file);
        doThrow(new RuntimeException("db locked"))
                .when(documentRepository).save(anyString(), anyString(), anyString(), anyInt(),
                        anyString(), anyString(), any(), anyInt());

        ResponseEntity<Map<String, Object>> response = controller.uploadDocument(file, null, null);

        assertEquals(500, response.getStatusCode().value());
        verify(milvusClient).deleteByDocId(anyString());
        verify(documentRepository).deleteChunkOrder(anyString());
        verify(fileStorageService).delete("2026/12/16/doc.txt");
    }

    @Test
    void rejectsOverlongFileNameWith400() {
        String longName = "a".repeat(300) + ".txt";
        MockMultipartFile file = new MockMultipartFile("file", longName, "text/plain",
                "hello".getBytes(StandardCharsets.UTF_8));
        when(documentRepository.findByHash(anyString())).thenReturn(null);

        ResponseEntity<Map<String, Object>> response = controller.uploadDocument(file, null, null);

        assertEquals(400, response.getStatusCode().value());
        assertEquals("INVALID_NAME", response.getBody().get("error"));
        verify(fileStorageService, never()).store(anyString(), anyString(), any());
        verify(documentRepository, never()).save(anyString(), anyString(), anyString(), anyInt(),
                anyString(), anyString(), any(), anyInt());
    }

    @Test
    void rejectsUtf8OversizedChineseFileNameWith400() {
        String fileName = "汉".repeat(85) + ".txt";
        MockMultipartFile file = new MockMultipartFile("file", fileName, "text/plain",
                "hello".getBytes(StandardCharsets.UTF_8));

        ResponseEntity<Map<String, Object>> response = controller.uploadDocument(file, null, null);

        assertEquals(400, response.getStatusCode().value());
        assertEquals("INVALID_NAME", response.getBody().get("error"));
        verify(fileStorageService, never()).store(anyString(), anyString(), any());
    }

    @Test
    void duplicateUploadReturnsExistingDocumentWithoutSideEffects() {
        MultipartFile file = file();
        java.util.Map<String, Object> existing = new java.util.HashMap<>();
        existing.put("doc_id", "doc-existing");
        existing.put("name", "doc.txt");
        existing.put("source", "用户上传");
        existing.put("upload_time", "2026-12-16 10:00:00");
        existing.put("chunk_count", 3);
        existing.put("folder_id", null);
        existing.put("sort_order", 1000);
        when(documentRepository.findByHash(anyString())).thenReturn(existing);

        ResponseEntity<Map<String, Object>> response = controller.uploadDocument(file, null, null);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("doc-existing", response.getBody().get("id"));
        assertEquals(true, response.getBody().get("duplicate"));
        assertEquals(true, response.getBody().get("indexed"));
        assertEquals(3, response.getBody().get("chunkCount"));
        assertNotNull(response.getBody().get("warning"));
        verify(documentService, never()).parseFile(any());
        verify(milvusClient, never()).insert(anyList());
        verify(documentRepository, never()).save(anyString(), anyString(), anyString(), anyInt(),
                anyString(), anyString(), any(), anyInt());
        verify(fileStorageService, never()).store(anyString(), anyString(), any());
    }

    @Test
    void autoRenamesGenericUploadUsingParsedSuggestedTitle() {
        String originalName = "新建 Microsoft Excel 工作表.xlsx";
        MultipartFile file = new MockMultipartFile("file", originalName,
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "xlsx-bytes".getBytes(StandardCharsets.UTF_8));
        when(documentRepository.findByHash(anyString())).thenReturn(null);
        when(documentService.parseFile(file)).thenReturn(ParseResult.success(
                "text/markdown",
                "# 新建 Microsoft Excel 工作表.xlsx\n\n## 销售明细\n\n| 月份 | 销售额 |\n| --- | --- |\n| 1月 | 12000 |",
                Map.of("suggestedTitle", "销售明细")));
        Chunk chunk = new Chunk();
        chunk.setContent("销售明细");
        when(chunkService.chunkText(anyString(), anyInt(), anyInt(), anyString(), anyString()))
                .thenReturn(List.of(chunk));
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(new double[]{0.1}));
        when(fileStorageService.store(anyString(), eq(originalName), any(byte[].class)))
                .thenReturn("2026/12/18/doc.xlsx");
        when(knowledgeService.nextTopSortOrder(isNull())).thenReturn(0);

        ResponseEntity<Map<String, Object>> response = controller.uploadDocument(file, null, null);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("销售明细.xlsx", response.getBody().get("name"));
        assertEquals(originalName, response.getBody().get("originalName"));
        assertEquals(true, response.getBody().get("autoRenamed"));
        verify(documentRepository).save(anyString(), eq("销售明细.xlsx"), eq("用户上传"), eq(1),
                anyString(), eq("2026/12/18/doc.xlsx"), isNull(), anyInt());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> rowsCaptor = ArgumentCaptor.forClass(List.class);
        verify(milvusClient).insert(rowsCaptor.capture());
        assertEquals("销售明细.xlsx", rowsCaptor.getValue().get(0).get("source"));
        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        verify(chunkService).chunkText(contentCaptor.capture(), anyInt(), anyInt(), anyString(), anyString());
        assertTrue(contentCaptor.getValue().startsWith("# 销售明细.xlsx"), contentCaptor.getValue());
        assertFalse(contentCaptor.getValue().contains(originalName), contentCaptor.getValue());
    }

    @Test
    void autoRenamesGenericMarkdownUsingFirstHeading() {
        String originalName = "未命名.md";
        MultipartFile file = new MockMultipartFile("file", originalName, "text/markdown",
                "# 读书笔记\n正文".getBytes(StandardCharsets.UTF_8));
        when(documentRepository.findByHash(anyString())).thenReturn(null);
        when(documentService.parseFile(file)).thenReturn(ParseResult.success(
                "text/x-web-markdown", "```bash\n# fake\n```\n\n# 读书笔记\n正文", Map.of()));
        Chunk chunk = new Chunk();
        chunk.setContent("读书笔记");
        when(chunkService.chunkText(anyString(), anyInt(), anyInt(), anyString(), anyString()))
                .thenReturn(List.of(chunk));
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(new double[]{0.1}));
        when(fileStorageService.store(anyString(), eq(originalName), any(byte[].class)))
                .thenReturn("2026/12/18/doc.md");
        when(knowledgeService.nextTopSortOrder(isNull())).thenReturn(0);

        ResponseEntity<Map<String, Object>> response = controller.uploadDocument(file, null, null);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("读书笔记.md", response.getBody().get("name"));
        assertEquals(true, response.getBody().get("autoRenamed"));
    }

    @Test
    void autoRenamedImageUpdatesChunkFilePrefix() {
        String originalName = "IMG_20261218_101010.png";
        MultipartFile file = new MockMultipartFile("file", originalName, "image/png",
                new byte[]{1, 2, 3});
        when(documentRepository.findByHash(anyString())).thenReturn(null);
        when(documentService.parseFile(file)).thenReturn(ParseResult.success(
                "text/plain",
                "图片文件：" + originalName + "\n描述：会议通知",
                Map.of("suggestedTitle", "会议通知")));
        Chunk chunk = new Chunk();
        chunk.setContent("会议通知");
        when(chunkService.chunkText(anyString(), anyInt(), anyInt(), anyString(), anyString()))
                .thenReturn(List.of(chunk));
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(new double[]{0.1}));
        when(fileStorageService.store(anyString(), eq(originalName), any(byte[].class)))
                .thenReturn("2026/12/18/doc.png");
        when(knowledgeService.nextTopSortOrder(isNull())).thenReturn(0);

        ResponseEntity<Map<String, Object>> response = controller.uploadDocument(file, null, null);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("会议通知.png", response.getBody().get("name"));
        assertEquals(true, response.getBody().get("autoRenamed"));
        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        verify(chunkService).chunkText(contentCaptor.capture(), anyInt(), anyInt(), anyString(), anyString());
        assertEquals("图片文件：会议通知.png\n描述：会议通知", contentCaptor.getValue());
    }

    @Test
    void keepsUnparsedDocumentWithoutIndexing() {
        MultipartFile file = file();
        when(documentRepository.findByHash(anyString())).thenReturn(null);
        when(documentService.parseFile(file)).thenReturn(ParseResult.failure("unsupported"));
        when(fileStorageService.store(anyString(), eq("doc.txt"), any(byte[].class)))
                .thenReturn("2026/12/16/doc.txt");
        when(knowledgeService.nextTopSortOrder(isNull())).thenReturn(0);

        ResponseEntity<Map<String, Object>> response = controller.uploadDocument(file, null, null);

        assertEquals(200, response.getStatusCode().value());
        assertEquals(false, response.getBody().get("indexed"));
        assertNotNull(response.getBody().get("warning"));
        verify(embeddingService, never()).embedBatch(anyList());
        verify(milvusClient, never()).insert(anyList());
        verify(documentRepository).save(anyString(), eq("doc.txt"), eq("用户上传"), eq(0),
                anyString(), eq("2026/12/16/doc.txt"), isNull(), anyInt());
    }
}
