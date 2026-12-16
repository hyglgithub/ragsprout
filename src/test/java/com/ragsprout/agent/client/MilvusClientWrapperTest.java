package com.ragsprout.agent.client;

import com.ragsprout.agent.config.MilvusConfig;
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

class MilvusClientWrapperTest {

    private MilvusClientV2 client;
    private MilvusClientWrapper wrapper;

    @BeforeEach
    void setUp() {
        client = mock(MilvusClientV2.class);
        MilvusConfig config = new MilvusConfig();
        config.setCollectionName("test_chunks");
        config.setUri("http://localhost:19530");
        config.setVectorDim(8);
        wrapper = new MilvusClientWrapper(config, client);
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
    void deleteByPrimaryKeyDoesNotFlush() {
        wrapper.deleteByPrimaryKey(42L);

        verify(client).delete(any(DeleteReq.class));
        verify(client, never()).flush(any());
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
