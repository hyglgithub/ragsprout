package com.ragsprout.agent.controller;

import com.ragsprout.agent.client.MilvusClientWrapper;
import com.ragsprout.agent.config.RagConfig;
import com.ragsprout.agent.model.Chunk;
import com.ragsprout.agent.model.ParseResult;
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
    private MilvusClientWrapper milvusClient;
    private DocumentRepository documentRepository;
    private FileStorageService fileStorageService;
    private KnowledgeService knowledgeService;
    private DocumentController controller;

    @BeforeEach
    void setUp() {
        documentService = mock(DocumentService.class);
        chunkService = mock(ChunkService.class);
        embeddingService = mock(EmbeddingService.class);
        milvusClient = mock(MilvusClientWrapper.class);
        documentRepository = mock(DocumentRepository.class);
        fileStorageService = mock(FileStorageService.class);
        knowledgeService = mock(KnowledgeService.class);
        RagConfig ragConfig = new RagConfig();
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
        verify(fileStorageService).delete("2026/12/16/doc.txt");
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
