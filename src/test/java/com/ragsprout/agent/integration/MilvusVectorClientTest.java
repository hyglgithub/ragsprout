package com.ragsprout.agent.integration;

import com.ragsprout.agent.config.MilvusProperties;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.response.InsertResp;
import io.milvus.v2.service.vector.response.QueryResp;
import io.milvus.v2.service.vector.response.UpsertResp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MilvusVectorClientTest {

    private MilvusClientV2 client;
    private MilvusVectorClient wrapper;

    @BeforeEach
    void setUp() {
        client = mock(MilvusClientV2.class);
        MilvusProperties config = new MilvusProperties();
        config.setCollectionName("test_chunks");
        config.setUri("http://localhost:19530");
        config.setVectorDim(8);
        wrapper = new MilvusVectorClient(config, client);
    }

    @Test
    void insertReliesOnStrongConsistencyWithoutManualFlush() {
        InsertResp resp = mock(InsertResp.class);
        when(resp.getInsertCnt()).thenReturn(2L);
        when(client.insert(any(InsertReq.class))).thenReturn(resp);

        long count = wrapper.insert(List.of(Map.of(
                "chunk_text", "a", "text_dense", new double[]{0.1},
                "doc_id", "d", "source", "s", "source_url", "u")));

        assertEquals(2L, count);
        verify(client).insert(any(InsertReq.class));
        verify(client, never()).flush(any());
    }

    @Test
    void deleteByDocIdDoesNotFlush() {
        wrapper.deleteByDocId("doc-1");

        verify(client).delete(any(DeleteReq.class));
        verify(client, never()).flush(any());
    }

    @Test
    void deleteByDocIdRejectsMaliciousDocIdBeforeCallingMilvus() {
        com.ragsprout.agent.common.exception.RagException ex = assertThrows(
                com.ragsprout.agent.common.exception.RagException.class,
                () -> wrapper.deleteByDocId("x\" or doc_id >= \""));

        assertEquals("INVALID_DOC_ID", ex.getErrorCode());
        verify(client, never()).delete(any(DeleteReq.class));
    }

    @Test
    void queryByDocIdRejectsMaliciousDocIdBeforeCallingMilvus() {
        com.ragsprout.agent.common.exception.RagException ex = assertThrows(
                com.ragsprout.agent.common.exception.RagException.class,
                () -> wrapper.queryByDocId("x\" or doc_id >= \""));

        assertEquals("INVALID_DOC_ID", ex.getErrorCode());
        verify(client, never()).query(any(QueryReq.class));
    }

    @Test
    void queryByDocIdUsesExactFilterForValidId() {
        QueryResp resp = mock(QueryResp.class);
        when(resp.getQueryResults()).thenReturn(List.of());
        when(client.query(any(QueryReq.class))).thenReturn(resp);

        wrapper.queryByDocId("11111111-2222-3333-4444-555555555555");

        org.mockito.ArgumentCaptor<QueryReq> captor = org.mockito.ArgumentCaptor.forClass(QueryReq.class);
        verify(client).query(captor.capture());
        assertEquals("doc_id == \"11111111-2222-3333-4444-555555555555\"",
                captor.getValue().getFilter());
    }

    @Test
    void deleteByPrimaryKeyDoesNotFlush() {
        wrapper.deleteByPrimaryKey(42L);

        verify(client).delete(any(DeleteReq.class));
        verify(client, never()).flush(any());
    }

    @Test
    void searchAppliesFilterWhenProvided() {
        io.milvus.v2.service.vector.response.SearchResp resp =
                mock(io.milvus.v2.service.vector.response.SearchResp.class);
        when(resp.getSearchResults()).thenReturn(List.of(List.of()));
        when(client.search(any(io.milvus.v2.service.vector.request.SearchReq.class))).thenReturn(resp);

        wrapper.search(List.of(0.1f), 5, "doc_id in [\"d1\"]");

        org.mockito.ArgumentCaptor<io.milvus.v2.service.vector.request.SearchReq> captor =
                org.mockito.ArgumentCaptor.forClass(io.milvus.v2.service.vector.request.SearchReq.class);
        verify(client).search(captor.capture());
        assertEquals("doc_id in [\"d1\"]", captor.getValue().getFilter());
    }

    @Test
    void bm25SearchAppliesFilterWhenProvided() {
        io.milvus.v2.service.vector.response.SearchResp resp =
                mock(io.milvus.v2.service.vector.response.SearchResp.class);
        when(resp.getSearchResults()).thenReturn(List.of(List.of()));
        when(client.search(any(io.milvus.v2.service.vector.request.SearchReq.class))).thenReturn(resp);

        wrapper.bm25Search("query", 5, "doc_id in [\"d1\"]");

        org.mockito.ArgumentCaptor<io.milvus.v2.service.vector.request.SearchReq> captor =
                org.mockito.ArgumentCaptor.forClass(io.milvus.v2.service.vector.request.SearchReq.class);
        verify(client).search(captor.capture());
        assertEquals("doc_id in [\"d1\"]", captor.getValue().getFilter());
    }

    @Test
    void searchWithoutFilterLeavesFilterUnset() {
        io.milvus.v2.service.vector.response.SearchResp resp =
                mock(io.milvus.v2.service.vector.response.SearchResp.class);
        when(resp.getSearchResults()).thenReturn(List.of(List.of()));
        when(client.search(any(io.milvus.v2.service.vector.request.SearchReq.class))).thenReturn(resp);

        wrapper.search(List.of(0.1f), 5);

        org.mockito.ArgumentCaptor<io.milvus.v2.service.vector.request.SearchReq> captor =
                org.mockito.ArgumentCaptor.forClass(io.milvus.v2.service.vector.request.SearchReq.class);
        verify(client).search(captor.capture());
        assertNull(captor.getValue().getFilter());
    }

    @Test
    void queryByPrimaryKeyThrowsChunkNotFoundForMissingChunk() {
        QueryResp resp = mock(QueryResp.class);
        when(resp.getQueryResults()).thenReturn(List.of());
        when(client.query(any(QueryReq.class))).thenReturn(resp);

        com.ragsprout.agent.common.exception.RagException ex = assertThrows(
                com.ragsprout.agent.common.exception.RagException.class,
                () -> wrapper.queryByPrimaryKey(999L));

        assertEquals("CHUNK_NOT_FOUND", ex.getErrorCode());
    }

    @Test
    void updateByPrimaryKeyRethrowsChunkNotFoundWithoutUpserting() {
        QueryResp resp = mock(QueryResp.class);
        when(resp.getQueryResults()).thenReturn(List.of());
        when(client.query(any(QueryReq.class))).thenReturn(resp);

        com.ragsprout.agent.common.exception.RagException ex = assertThrows(
                com.ragsprout.agent.common.exception.RagException.class,
                () -> wrapper.updateByPrimaryKey(999L, "new text", new float[]{0.1f}));

        assertEquals("CHUNK_NOT_FOUND", ex.getErrorCode());
        verify(client, never()).upsert(any(UpsertReq.class));
    }

    @Test
    void updateByPrimaryKeyDoesNotFlushAndReturnsNewId() {
        QueryResp queryResp = mock(QueryResp.class);
        QueryResp.QueryResult result = QueryResp.QueryResult.builder()
                .entity(new HashMap<>(Map.of(
                        "id", 1L, "chunk_text", "old", "doc_id", "d",
                        "source", "s", "source_url", "u")))
                .build();
        when(queryResp.getQueryResults()).thenReturn(List.of(result));
        when(client.query(any(QueryReq.class))).thenReturn(queryResp);

        UpsertResp upsertResp = mock(UpsertResp.class);
        when(upsertResp.getPrimaryKeys()).thenReturn(List.of(5L));
        when(client.upsert(any(UpsertReq.class))).thenReturn(upsertResp);

        long newId = wrapper.updateByPrimaryKey(1L, "new", new float[]{0.1f});

        assertEquals(5L, newId);
        verify(client, never()).flush(any());
    }
}
