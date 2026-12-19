package com.ragsprout.agent.service.tool;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.client.MilvusClientWrapper;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.agent.SourceRegistry;
import com.ragsprout.agent.service.agent.ToolContext;
import io.milvus.v2.service.vector.response.QueryResp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class GetChunkContextToolTest {

    @Mock
    private DocumentRepository documentRepository;
    @Mock
    private MilvusClientWrapper milvusClient;

    private GetChunkContextTool tool;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        tool = new GetChunkContextTool(new ToolRegistry(), documentRepository, milvusClient);
    }

    private static QueryResp.QueryResult queryResult(long id, String text) {
        QueryResp.QueryResult result = mock(QueryResp.QueryResult.class);
        when(result.getEntity()).thenReturn(Map.of("id", id, "chunk_text", text, "doc_id", "doc-1"));
        return result;
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void returnsNeighboursInChunkOrder() {
        when(milvusClient.queryByPrimaryKey(3L)).thenReturn(Map.of(
                "id", 3L, "chunk_text", "内容3", "doc_id", "doc-1"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(1L, 2L, 3L, 4L, 5L));
        QueryResp.QueryResult r2 = queryResult(2L, "内容2");
        QueryResp.QueryResult r3 = queryResult(3L, "内容3");
        QueryResp.QueryResult r4 = queryResult(4L, "内容4");
        when(milvusClient.queryByIds(List.of(2L, 3L, 4L))).thenReturn(List.of(r2, r3, r4));

        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"chunkId\":\"3\"}"), null)).getAsJsonObject();
        assertEquals("3", json.get("chunkId").getAsString());
        assertEquals("doc-1", json.get("docId").getAsString());
        assertEquals(3, json.getAsJsonArray("chunks").size());
        assertEquals("2", json.getAsJsonArray("chunks").get(0).getAsJsonObject().get("chunkId").getAsString());
        assertFalse(json.getAsJsonArray("chunks").get(0).getAsJsonObject().get("isCurrent").getAsBoolean());
        assertEquals("3", json.getAsJsonArray("chunks").get(1).getAsJsonObject().get("chunkId").getAsString());
        assertTrue(json.getAsJsonArray("chunks").get(1).getAsJsonObject().get("isCurrent").getAsBoolean());
        assertEquals("内容4", json.getAsJsonArray("chunks").get(2).getAsJsonObject().get("content").getAsString());
    }

    @Test
    void clampsRadiusAndBoundaryAtEdges() {
        when(milvusClient.queryByPrimaryKey(1L)).thenReturn(Map.of(
                "id", 1L, "chunk_text", "内容1", "doc_id", "doc-1"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(1L, 2L, 3L));
        QueryResp.QueryResult r1 = queryResult(1L, "内容1");
        QueryResp.QueryResult r2 = queryResult(2L, "内容2");
        QueryResp.QueryResult r3 = queryResult(3L, "内容3");
        when(milvusClient.queryByIds(List.of(1L, 2L, 3L))).thenReturn(List.of(r1, r2, r3));

        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"chunkId\":\"1\",\"before\":99,\"after\":99}"), null)).getAsJsonObject();
        assertEquals(3, json.getAsJsonArray("chunks").size());
        verify(milvusClient).queryByIds(List.of(1L, 2L, 3L));
    }

    @Test
    void registersContextChunksInSourceRegistry() {
        when(milvusClient.queryByPrimaryKey(2L)).thenReturn(Map.of(
                "id", 2L, "chunk_text", "内容2", "doc_id", "doc-1", "source", "手册.md"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(1L, 2L, 3L));
        QueryResp.QueryResult r1 = queryResult(1L, "内容1");
        QueryResp.QueryResult r2 = queryResult(2L, "内容2");
        QueryResp.QueryResult r3 = queryResult(3L, "内容3");
        when(milvusClient.queryByIds(List.of(1L, 2L, 3L))).thenReturn(List.of(r1, r2, r3));
        SourceRegistry registry = new SourceRegistry();

        JsonObject json = JsonParser.parseString(tool.execute(args("{\"chunkId\":\"2\"}"),
                new ToolContext("q", List.of(), false, registry))).getAsJsonObject();

        assertEquals(1, json.getAsJsonArray("chunks").get(1).getAsJsonObject().get("refIndex").getAsInt());
        assertEquals(1, registry.documentCount());
        assertEquals(3, registry.toChunks().size());
    }

    @Test
    void missingChunkAndInvalidArgsReturnErrors() {
        when(milvusClient.queryByPrimaryKey(9L)).thenThrow(new RuntimeException("CHUNK_NOT_FOUND"));
        JsonObject missing = JsonParser.parseString(tool.execute(args("{\"chunkId\":\"9\"}"), null)).getAsJsonObject();
        assertTrue(missing.get("error").getAsString().contains("切片不存在"));

        assertTrue(JsonParser.parseString(tool.execute(args("{\"chunkId\":\"abc\"}"), null))
                .getAsJsonObject().has("error"));
        assertTrue(JsonParser.parseString(tool.execute(new JsonObject(), null))
                .getAsJsonObject().has("error"));
    }

    @Test
    void fallsBackToCurrentChunkWhenOrderMissing() {
        when(milvusClient.queryByPrimaryKey(5L)).thenReturn(Map.of(
                "id", 5L, "chunk_text", "当前内容", "doc_id", "doc-1"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of());
        QueryResp.QueryResult r5 = queryResult(5L, "当前内容");
        when(milvusClient.queryByDocId("doc-1")).thenReturn(List.of(r5));
        when(milvusClient.queryByIds(anyList())).thenReturn(List.of(r5));

        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"chunkId\":\"5\",\"before\":0,\"after\":0}"), null)).getAsJsonObject();
        assertEquals(1, json.getAsJsonArray("chunks").size());
        assertTrue(json.getAsJsonArray("chunks").get(0).getAsJsonObject().get("isCurrent").getAsBoolean());
    }

    @Test
    void invalidChunkIdTypeAndMilvusQueryFailureReturnStructuredErrors() {
        JsonObject invalid = JsonParser.parseString(
                tool.execute(args("{\"chunkId\":[]}"), null)).getAsJsonObject();
        assertEquals("chunkId 参数格式无效", invalid.get("error").getAsString());

        when(milvusClient.queryByPrimaryKey(3L)).thenReturn(Map.of(
                "id", 3L, "chunk_text", "内容3", "doc_id", "doc-1", "source", "旧名称.md"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(1L, 2L, 3L));
        when(milvusClient.queryByIds(anyList())).thenThrow(new RuntimeException("milvus down"));
        JsonObject error = JsonParser.parseString(tool.execute(args("{\"chunkId\":\"3\"}"), null)).getAsJsonObject();
        assertTrue(error.get("error").getAsString().contains("读取切片上下文失败"));
        assertTrue(error.get("error").getAsString().contains("milvus down"));
    }

    @Test
    void prefersLatestSqliteDocumentNameWhenRegisteringSource() {
        when(milvusClient.queryByPrimaryKey(3L)).thenReturn(Map.of(
                "id", 3L, "chunk_text", "内容3", "doc_id", "doc-1", "source", "旧名称.md"));
        when(documentRepository.findNameByDocId("doc-1")).thenReturn("新名称.md");
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(3L));
        SourceRegistry registry = new SourceRegistry();
        QueryResp.QueryResult r3 = queryResult(3L, "内容3");
        when(milvusClient.queryByIds(List.of(3L))).thenReturn(List.of(r3));

        tool.execute(args("{\"chunkId\":\"3\",\"before\":0,\"after\":0}"),
                new ToolContext("q", List.of(), false, registry));

        assertEquals("新名称.md", registry.toChunks().get(0).getSource());
    }


    @Test
    void malformedRadiusDoesNotDiscardValidOtherRadius() {
        when(milvusClient.queryByPrimaryKey(3L)).thenReturn(Map.of(
                "id", 3L, "chunk_text", "内容3", "doc_id", "doc-1"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(1L, 2L, 3L, 4L, 5L));
        QueryResp.QueryResult r1 = queryResult(1L, "内容1");
        QueryResp.QueryResult r2 = queryResult(2L, "内容2");
        QueryResp.QueryResult r3 = queryResult(3L, "内容3");
        QueryResp.QueryResult r4 = queryResult(4L, "内容4");
        when(milvusClient.queryByIds(List.of(1L, 2L, 3L, 4L))).thenReturn(List.of(r1, r2, r3, r4));

        JsonObject json = JsonParser.parseString(tool.execute(
                args("{\"chunkId\":\"3\",\"before\":2,\"after\":\"bad\"}"), null)).getAsJsonObject();
        assertEquals(4, json.getAsJsonArray("chunks").size());
        assertEquals("1", json.getAsJsonArray("chunks").get(0).getAsJsonObject().get("chunkId").getAsString());
        assertEquals("4", json.getAsJsonArray("chunks").get(3).getAsJsonObject().get("chunkId").getAsString());
    }

}
