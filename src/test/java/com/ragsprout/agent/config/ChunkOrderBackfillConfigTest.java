package com.ragsprout.agent.config;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.repository.DocumentRepository;
import io.milvus.v2.service.vector.response.QueryResp;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChunkOrderBackfillConfigTest {

    private static QueryResp.QueryResult result(long id) {
        Map<String, Object> entity = new HashMap<>();
        entity.put("id", id);
        return QueryResp.QueryResult.builder().entity(entity).build();
    }

    @Test
    void backfillsOrderOnlyForDocumentsMissingIt() throws Exception {
        DocumentRepository repository = mock(DocumentRepository.class);
        MilvusVectorClient milvus = mock(MilvusVectorClient.class);
        Map<String, Object> legacy = new HashMap<>();
        legacy.put("doc_id", "legacy-doc");
        legacy.put("chunk_count", 2);
        Map<String, Object> covered = new HashMap<>();
        covered.put("doc_id", "covered-doc");
        covered.put("chunk_count", 1);
        Map<String, Object> empty = new HashMap<>();
        empty.put("doc_id", "empty-doc");
        empty.put("chunk_count", 0);
        when(repository.findAll()).thenReturn(List.of(legacy, covered, empty));
        when(repository.findChunkOrder("legacy-doc")).thenReturn(List.of());
        when(repository.findChunkOrder("covered-doc")).thenReturn(List.of(5L));
        when(milvus.queryByDocId("legacy-doc")).thenReturn(List.of(result(20L), result(10L)));

        new ChunkOrderBackfillConfig(repository, milvus).backfillChunkOrder().run(null);

        verify(repository).saveChunkOrder("legacy-doc", List.of(10L, 20L));
        verify(repository, never()).saveChunkOrder(eq("covered-doc"), anyList());
        verify(repository, never()).saveChunkOrder(eq("empty-doc"), anyList());
    }
}
