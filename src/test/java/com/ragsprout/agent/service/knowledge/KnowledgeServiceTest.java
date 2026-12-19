package com.ragsprout.agent.service.knowledge;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.repository.FolderRepository;
import com.ragsprout.agent.service.document.FileStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeServiceTest {

    private FolderRepository folderRepository;
    private DocumentRepository documentRepository;
    private MilvusVectorClient milvusClient;
    private FileStorageService fileStorageService;
    private KnowledgeService knowledgeService;

    @BeforeEach
    void setUp() {
        folderRepository = mock(FolderRepository.class);
        documentRepository = mock(DocumentRepository.class);
        milvusClient = mock(MilvusVectorClient.class);
        fileStorageService = mock(FileStorageService.class);
        knowledgeService = new KnowledgeService(
                folderRepository, documentRepository, milvusClient, fileStorageService);
    }

    private Map<String, Object> folderRow(String id, String name, int sortOrder) {
        Map<String, Object> row = new HashMap<>();
        row.put("folder_id", id);
        row.put("name", name);
        row.put("sort_order", sortOrder);
        return row;
    }

    private Map<String, Object> docRow(String id, String name, String folderId, int sortOrder) {
        Map<String, Object> row = new HashMap<>();
        row.put("doc_id", id);
        row.put("name", name);
        row.put("source", "用户上传");
        row.put("upload_time", "2026-12-16 10:00:00");
        row.put("chunk_count", 2);
        row.put("file_hash", "");
        row.put("file_path", "2026/12/16/" + id + "-" + name);
        row.put("folder_id", folderId);
        row.put("sort_order", sortOrder);
        return row;
    }

    @Test
    void createFolderPlacesItBeforeExistingFolders() {
        when(folderRepository.minSortOrder()).thenReturn(2000);

        Map<String, Object> created = knowledgeService.createFolder("  产品文档  ");

        ArgumentCaptor<Integer> sortCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(folderRepository).insert(anyString(), eq("产品文档"), sortCaptor.capture());
        assertEquals(1000, sortCaptor.getValue());
        assertEquals("产品文档", created.get("name"));
        assertEquals(1000, created.get("sortOrder"));
    }

    @Test
    void updateFolderReordersFoldersWithStep() {
        when(folderRepository.exists("f3")).thenReturn(true);
        when(folderRepository.findAll()).thenReturn(List.of(
                folderRow("f1", "A", 1000),
                folderRow("f2", "B", 2000),
                folderRow("f3", "C", 3000)
        ));
        when(folderRepository.findById("f3")).thenReturn(folderRow("f3", "C", 1000));

        knowledgeService.updateFolder("f3", null, 0);

        verify(folderRepository).updateSortOrder("f3", 1000);
        verify(folderRepository).updateSortOrder("f1", 2000);
        verify(folderRepository).updateSortOrder("f2", 3000);
    }

    @Test
    void moveDocumentRenumbersTargetScope() {
        when(documentRepository.findById("d2")).thenReturn(docRow("d2", "b.md", "f1", 2000));
        when(folderRepository.exists("f1")).thenReturn(true);
        when(documentRepository.listByFolderOrdered("f1")).thenReturn(List.of(
                docRow("d1", "a.md", "f1", 1000),
                docRow("d2", "b.md", "f1", 2000)
        ));

        knowledgeService.moveDocument("d2", "f1", 0);

        verify(documentRepository).updateFolderAndSortOrder("d2", "f1", 1000);
        verify(documentRepository).updateFolderAndSortOrder("d1", "f1", 2000);
    }

    @Test
    void copyDocumentCopiesFileAndDoesNotReindex() {
        Map<String, Object> original = docRow("d1", "方案.md", null, 1000);
        when(documentRepository.findById(anyString())).thenReturn(original);
        when(fileStorageService.readBytes(original.get("file_path").toString())).thenReturn("hello".getBytes());
        when(fileStorageService.store(anyString(), anyString(), any())).thenReturn("2026/12/16/copy");
        when(documentRepository.listByFolderOrdered(null)).thenReturn(List.of(
                docRow("d1", "方案.md", null, 1000),
                docRow("d2", "其他.md", null, 2000)
        ));

        knowledgeService.copyDocument("d1", null, 0);

        ArgumentCaptor<String> nameCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> pathCaptor = ArgumentCaptor.forClass(String.class);
        verify(documentRepository).save(anyString(), nameCaptor.capture(), eq("用户上传"),
                eq(0), eq(""), pathCaptor.capture(), isNull(), anyInt());
        assertTrue(nameCaptor.getValue().startsWith("方案 (副本"));
        assertTrue(nameCaptor.getValue().endsWith(".md"));
        verifiesNoEmbedding();
    }

    private void verifiesNoEmbedding() {
        verify(milvusClient, never()).insert(any());
    }

    @Test
    void buildCopyNameAvoidsExistingCopies() {
        when(documentRepository.listByFolderOrdered(null)).thenReturn(List.of(
                docRow("d1", "方案.md", null, 1000),
                docRow("d2", "方案 (副本).md", null, 2000)
        ));

        assertEquals("方案 (副本2).md", knowledgeService.buildCopyName("方案.md", null));
    }

    @Test
    void deleteFolderDeletesDocumentsThenFolder() {
        when(folderRepository.exists("f1")).thenReturn(true);
        when(documentRepository.listByFolderOrdered("f1")).thenReturn(List.of(
                docRow("d1", "a.md", "f1", 1000),
                docRow("d2", "b.md", "f1", 2000)
        ));
        when(documentRepository.findFilePath(anyString())).thenAnswer(inv -> "2026/12/16/" + inv.getArgument(0));

        Map<String, Object> result = knowledgeService.deleteFolder("f1");

        verify(milvusClient).deleteByDocId("d1");
        verify(milvusClient).deleteByDocId("d2");
        verify(fileStorageService, times(2)).delete(anyString());
        verify(documentRepository).delete("d1");
        verify(documentRepository).delete("d2");
        verify(folderRepository).delete("f1");
        assertEquals(2, result.get("deletedDocuments"));
        assertEquals("ok", result.get("status"));
    }

    @Test
    void treeGroupsDocumentsByFolder() {
        when(folderRepository.findAll()).thenReturn(List.of(folderRow("f1", "产品", 1000)));
        when(documentRepository.listByFolderOrdered("f1")).thenReturn(List.of(
                docRow("d1", "a.md", "f1", 1000)));
        when(documentRepository.listByFolderOrdered(null)).thenReturn(List.of(
                docRow("d2", "root.md", null, 1000)));

        Map<String, Object> tree = knowledgeService.tree();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> folders = (List<Map<String, Object>>) tree.get("folders");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rootDocs = (List<Map<String, Object>>) tree.get("rootDocuments");
        assertEquals(1, folders.size());
        assertEquals("产品", folders.get(0).get("name"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> folderDocs = (List<Map<String, Object>>) folders.get(0).get("documents");
        assertEquals(1, folderDocs.size());
        assertEquals("d1", folderDocs.get(0).get("id"));
        assertEquals(1, rootDocs.size());
        assertEquals("d2", rootDocs.get(0).get("id"));
    }

    @Test
    void validateNameRejectsBlankAndLongNames() {
        assertThrows(RuntimeException.class, () -> knowledgeService.createFolder("   "));
        assertThrows(RuntimeException.class, () -> knowledgeService.createFolder("a".repeat(101)));
        assertThrows(RuntimeException.class, () -> knowledgeService.createFolder("汉".repeat(100)));
    }

    @Test
    void buildCopyNameKeepsUtf8ByteLimit() {
        when(documentRepository.listByFolderOrdered(null)).thenReturn(List.of());
        String base = "汉".repeat(90); // 270 UTF-8 bytes
        String copy = knowledgeService.buildCopyName(base + ".md", null);
        assertTrue(copy.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 250,
                "copy name must fit 250 UTF-8 bytes, got "
                        + copy.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        assertTrue(copy.endsWith(" (副本).md"));
    }
}