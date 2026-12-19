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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReadDocumentToolTest {

    @Mock
    private DocumentRepository documentRepository;
    @Mock
    private MilvusClientWrapper milvusClient;

    private ReadDocumentTool tool;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        tool = new ReadDocumentTool(new ToolRegistry(), documentRepository, milvusClient);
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
    void pagesChunksInChunkOrder() {
        when(documentRepository.findById("doc-1")).thenReturn(Map.of("doc_id", "doc-1", "name", "手册.md"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(40L, 10L, 30L, 20L));
        QueryResp.QueryResult r10 = queryResult(10L, "第二片");
        QueryResp.QueryResult r30 = queryResult(30L, "第三片");
        when(milvusClient.queryByIds(List.of(10L, 30L))).thenReturn(List.of(r10, r30));

        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"docId\":\"doc-1\",\"offset\":1,\"limit\":2}"), new ToolContext("q", List.of(), false, null))).getAsJsonObject();

        assertEquals("手册.md", json.get("docName").getAsString());
        assertEquals(4, json.get("totalChunks").getAsInt());
        assertEquals(1, json.get("offset").getAsInt());
        assertEquals(2, json.getAsJsonArray("chunks").size());
        assertEquals("10", json.getAsJsonArray("chunks").get(0).getAsJsonObject().get("chunkId").getAsString());
        assertEquals(1, json.getAsJsonArray("chunks").get(0).getAsJsonObject().get("index").getAsInt());
        assertEquals("第二片", json.getAsJsonArray("chunks").get(0).getAsJsonObject().get("content").getAsString());
        assertEquals("30", json.getAsJsonArray("chunks").get(1).getAsJsonObject().get("chunkId").getAsString());
        assertEquals(2, json.getAsJsonArray("chunks").get(1).getAsJsonObject().get("index").getAsInt());
    }

    @Test
    void fallsBackToPrimaryKeyOrderAndClampsLimit() {
        when(documentRepository.findById("doc-1")).thenReturn(Map.of("doc_id", "doc-1", "name", "手册.md"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of());
        QueryResp.QueryResult r10 = queryResult(10L, "a");
        QueryResp.QueryResult r20 = queryResult(20L, "b");
        QueryResp.QueryResult r30 = queryResult(30L, "c");
        when(milvusClient.queryByDocId("doc-1")).thenReturn(List.of(r30, r10, r20));
        when(milvusClient.queryByIds(anyList())).thenReturn(List.of(r10, r20, r30));

        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"docId\":\"doc-1\",\"limit\":999}"), null)).getAsJsonObject();
        assertEquals(3, json.getAsJsonArray("chunks").size());
        assertEquals("10", json.getAsJsonArray("chunks").get(0).getAsJsonObject().get("chunkId").getAsString());
        assertEquals("30", json.getAsJsonArray("chunks").get(2).getAsJsonObject().get("chunkId").getAsString());
        // limit 上限 20
        assertEquals(20, json.get("limit").getAsInt());
    }

    @Test
    void offsetBeyondEndReturnsEmptyChunks() {
        when(documentRepository.findById("doc-1")).thenReturn(Map.of("doc_id", "doc-1", "name", "手册.md"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(1L));
        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"docId\":\"doc-1\",\"offset\":10}"), null)).getAsJsonObject();
        assertEquals(0, json.getAsJsonArray("chunks").size());
        verify(milvusClient, never()).queryByIds(anyList());
    }

    @Test
    void registersReturnedChunksInSourceRegistryForCitations() {
        when(documentRepository.findById("doc-1")).thenReturn(Map.of("doc_id", "doc-1", "name", "手册.md"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(10L, 20L));
        QueryResp.QueryResult r10 = queryResult(10L, "第一片");
        QueryResp.QueryResult r20 = queryResult(20L, "第二片");
        when(milvusClient.queryByIds(List.of(10L, 20L))).thenReturn(List.of(r10, r20));
        SourceRegistry registry = new SourceRegistry();

        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"docId\":\"doc-1\"}"),
                        new ToolContext("q", List.of(), false, registry))).getAsJsonObject();

        JsonObject first = json.getAsJsonArray("chunks").get(0).getAsJsonObject();
        JsonObject second = json.getAsJsonArray("chunks").get(1).getAsJsonObject();
        assertEquals(1, first.get("refIndex").getAsInt());
        assertEquals(1, second.get("refIndex").getAsInt(), "same document shares one refIndex");
        assertEquals(1, registry.documentCount());
        assertEquals(2, registry.toChunks().size());
        assertEquals("/knowledge/doc-1/chunks", registry.toChunks().get(0).getSourceUrl());
    }

    @Test
    void invalidDocIdMissingDocAndMissingParamReturnErrors() {
        assertTrue(JsonParser.parseString(tool.execute(args("{\"docId\":\"../bad id\"}"), null))
                .getAsJsonObject().has("error"));
        assertTrue(JsonParser.parseString(tool.execute(new JsonObject(), null))
                .getAsJsonObject().has("error"));
        when(documentRepository.findById("doc-x")).thenReturn(null);
        JsonObject missing = JsonParser.parseString(tool.execute(args("{\"docId\":\"doc-x\"}"), null)).getAsJsonObject();
        assertTrue(missing.get("error").getAsString().contains("文档不存在"));
    }

    @Test
    void invalidDocIdTypeAndMilvusQueryFailureReturnStructuredErrors() {
        JsonObject invalid = JsonParser.parseString(
                tool.execute(args("{\"docId\":{}}"), null)).getAsJsonObject();
        assertEquals("docId 参数格式无效", invalid.get("error").getAsString());

        when(documentRepository.findById("doc-1")).thenReturn(Map.of("doc_id", "doc-1", "name", "手册.md"));
        when(documentRepository.findChunkOrder("doc-1")).thenReturn(List.of(10L, 20L));
        when(milvusClient.queryByIds(anyList())).thenThrow(new RuntimeException("milvus down"));
        JsonObject error = JsonParser.parseString(tool.execute(args("{\"docId\":\"doc-1\"}"), null)).getAsJsonObject();
        assertTrue(error.get("error").getAsString().contains("读取文档失败"));
        assertTrue(error.get("error").getAsString().contains("milvus down"));
    }

}
