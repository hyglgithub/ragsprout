package com.ragsprout.agent.integration;

import com.ragsprout.agent.config.MilvusProperties;
import com.ragsprout.agent.common.exception.RagException;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.ConsistencyLevel;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.utility.request.FlushReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.index.request.CreateIndexReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.response.InsertResp;
import io.milvus.v2.service.vector.response.QueryResp;
import io.milvus.v2.service.vector.response.SearchResp;
import io.milvus.v2.service.vector.response.UpsertResp;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.request.data.EmbeddedText;
import io.milvus.common.clientenum.FunctionType;

import java.util.*;

@Slf4j
@Component
public class MilvusVectorClient {

    private final MilvusProperties config;
    private MilvusClientV2 client;

    @org.springframework.beans.factory.annotation.Autowired
    public MilvusVectorClient(MilvusProperties config) {
        this.config = config;
    }

    /** 测试用：注入已构造好的 Milvus 客户端 */
    MilvusVectorClient(MilvusProperties config, MilvusClientV2 client) {
        this.config = config;
        this.client = client;
    }

    @PostConstruct
    public void init() {
        try {
            ConnectConfig connectConfig = ConnectConfig.builder()
                    .uri(config.getUri())
                    .build();
            client = new MilvusClientV2(connectConfig);
            log.info("Connected to Milvus at {}", config.getUri());

            createCollectionIfNotExist();
        } catch (Exception e) {
            log.error("Failed to connect to Milvus", e);
            throw new RagException.RetrievalException("Failed to connect to Milvus", e);
        }
    }

    @PreDestroy
    public void close() {
        if (client != null) {
            client.close();
            log.info("Milvus connection closed");
        }
    }

    private void createCollectionIfNotExist() {
        try {
            Boolean exists = client.hasCollection(
                    HasCollectionReq.builder()
                            .collectionName(config.getCollectionName())
                            .build());

            if (!Boolean.TRUE.equals(exists)) {
                createCollection();
            } else {
                loadCollection();
            }
        } catch (Exception e) {
            log.error("Failed to check/create collection", e);
            throw new RagException.RetrievalException("Collection setup failed", e);
        }
    }

    private void createCollection() {
        CreateCollectionReq.CollectionSchema schema = client.createSchema();

        schema.addField(AddFieldReq.builder()
                .fieldName("id")
                .dataType(DataType.Int64)
                .isPrimaryKey(true)
                .autoID(true)
                .build());

        schema.addField(AddFieldReq.builder()
                .fieldName("chunk_text")
                .dataType(DataType.VarChar)
                .maxLength(8192)
                .enableAnalyzer(true)
                .build());

        schema.addField(AddFieldReq.builder()
                .fieldName("text_dense")
                .dataType(DataType.FloatVector)
                .dimension(config.getVectorDim())
                .build());

        schema.addField(AddFieldReq.builder()
                .fieldName("text_sparse")
                .dataType(DataType.SparseFloatVector)
                .build());

        schema.addFunction(CreateCollectionReq.Function.builder()
                .name("bm25_fn")
                .functionType(FunctionType.BM25)
                .inputFieldNames(List.of("chunk_text"))
                .outputFieldNames(List.of("text_sparse"))
                .build());

        schema.addField(AddFieldReq.builder()
                .fieldName("doc_id")
                .dataType(DataType.VarChar)
                .maxLength(64)
                .build());

        schema.addField(AddFieldReq.builder()
                .fieldName("source")
                .dataType(DataType.VarChar)
                .maxLength(256)
                .build());

        schema.addField(AddFieldReq.builder()
                .fieldName("source_url")
                .dataType(DataType.VarChar)
                .maxLength(512)
                .build());

        client.createCollection(CreateCollectionReq.builder()
                .collectionName(config.getCollectionName())
                .collectionSchema(schema)
                .build());

        IndexParam denseIndex = IndexParam.builder()
                .fieldName("text_dense")
                .indexType(IndexParam.IndexType.HNSW)
                .metricType(IndexParam.MetricType.COSINE)
                .extraParams(Map.of("M", 16, "efConstruction", 256))
                .build();

        IndexParam sparseIndex = IndexParam.builder()
                .fieldName("text_sparse")
                .indexType(IndexParam.IndexType.SPARSE_INVERTED_INDEX)
                .metricType(IndexParam.MetricType.BM25)
                .build();

        client.createIndex(CreateIndexReq.builder()
                .collectionName(config.getCollectionName())
                .indexParams(List.of(denseIndex, sparseIndex))
                .build());

        loadCollection();
        log.info("Collection {} created successfully", config.getCollectionName());
    }

    private void loadCollection() {
        client.loadCollection(LoadCollectionReq.builder()
                .collectionName(config.getCollectionName())
                .build());
        log.info("Collection {} loaded", config.getCollectionName());
    }

    private final Gson gson = new Gson();

    public long insert(List<Map<String, Object>> rows) {
        try {
            List<JsonObject> jsonRows = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                jsonRows.add(gson.toJsonTree(row).getAsJsonObject());
            }

            InsertResp resp = client.insert(InsertReq.builder()
                    .collectionName(config.getCollectionName())
                    .data(jsonRows)
                    .build());
            // 搜索/查询统一使用 STRONG 一致性，无需每次写入后手动 flush；
            // 手动 flush 会触发 Milvus 的 flush rate limiter 并拖慢上传/删除
            return resp.getInsertCnt();
        } catch (Exception e) {
            throw new RagException.RetrievalException("Failed to insert data", e);
        }
    }

    public List<SearchResp.SearchResult> search(List<Float> queryVector, int topK) {
        return search(queryVector, topK, null);
    }

    /** 稠密向量检索；filter 非空时只在这些文档/条件下检索（如附件文档优先） */
    public List<SearchResp.SearchResult> search(List<Float> queryVector, int topK, String filter) {
        try {
            SearchReq searchReq = SearchReq.builder()
                    .collectionName(config.getCollectionName())
                    .data(List.of(new FloatVec(queryVector)))
                    .topK(topK)
                    .outputFields(List.of("chunk_text", "doc_id", "source", "source_url"))
                    .annsField("text_dense")
                    .searchParams(Map.of("ef", 128))
                    .consistencyLevel(ConsistencyLevel.STRONG)
                    .build();
            if (filter != null && !filter.isBlank()) {
                searchReq.setFilter(filter);
            }

            SearchResp resp = client.search(searchReq);
            return resp.getSearchResults().get(0);
        } catch (Exception e) {
            throw new RagException.RetrievalException("Search failed", e);
        }
    }

    public List<SearchResp.SearchResult> bm25Search(String queryText, int topK) {
        return bm25Search(queryText, topK, null);
    }

    public List<SearchResp.SearchResult> bm25Search(String queryText, int topK, String filter) {
        try {
            SearchReq searchReq = SearchReq.builder()
                    .collectionName(config.getCollectionName())
                    .data(List.of(new EmbeddedText(queryText)))
                    .topK(topK)
                    .outputFields(List.of("chunk_text", "doc_id", "source", "source_url"))
                    .annsField("text_sparse")
                    .consistencyLevel(ConsistencyLevel.STRONG)
                    .build();
            if (filter != null && !filter.isBlank()) {
                setFilter(searchReq, filter);
            }

            SearchResp resp = client.search(searchReq);
            return resp.getSearchResults().get(0);
        } catch (Exception e) {
            throw new RagException.RetrievalException("BM25 search failed", e);
        }
    }

    private static void setFilter(SearchReq searchReq, String filter) {
        searchReq.setFilter(filter);
    }

    /** 文档 ID 会拼进 Milvus 过滤表达式，必须严格校验，防止表达式注入 */
    private static final java.util.regex.Pattern SAFE_DOC_ID =
            java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,64}");

    static String requireSafeDocId(String docId) {
        if (docId == null || !SAFE_DOC_ID.matcher(docId).matches()) {
            throw new RagException("INVALID_DOC_ID", "无效的文档 ID");
        }
        return docId;
    }

    public void deleteByDocId(String docId) {
        String safeId = requireSafeDocId(docId);
        try {
            String expr = "doc_id == \"" + safeId + "\"";
            client.delete(DeleteReq.builder()
                    .collectionName(config.getCollectionName())
                    .filter(expr)
                    .build());
            log.info("Deleted Milvus chunks for doc_id: {}", safeId);
        } catch (Exception e) {
            throw new RagException.RetrievalException("Failed to delete chunks for doc_id: " + safeId, e);
        }
    }

    public List<QueryResp.QueryResult> queryByDocId(String docId) {
        String safeId = requireSafeDocId(docId);
        try {
            String expr = "doc_id == \"" + safeId + "\"";
            QueryResp resp = client.query(QueryReq.builder()
                    .collectionName(config.getCollectionName())
                    .filter(expr)
                    .outputFields(List.of("id", "chunk_text", "doc_id", "source", "source_url"))
                    .consistencyLevel(ConsistencyLevel.STRONG)
                    .build());
            return resp.getQueryResults();
        } catch (Exception e) {
            throw new RagException.RetrievalException("Failed to query chunks for doc_id: " + safeId, e);
        }
    }

    public void deleteByPrimaryKey(long id) {
        try {
            String expr = "id == " + id;
            client.delete(DeleteReq.builder()
                    .collectionName(config.getCollectionName())
                    .filter(expr)
                    .build());
            log.info("Deleted Milvus chunk id={}", id);
        } catch (Exception e) {
            throw new RagException.RetrievalException("Failed to delete chunk id=" + id, e);
        }
    }

    public Map<String, Object> queryByPrimaryKey(long id) {
        try {
            QueryResp resp = client.query(QueryReq.builder()
                    .collectionName(config.getCollectionName())
                    .ids(List.of(id))
                    .outputFields(List.of("id", "chunk_text", "doc_id", "source", "source_url"))
                    .consistencyLevel(ConsistencyLevel.STRONG)
                    .build());
            if (resp.getQueryResults().isEmpty()) {
                throw new RagException("CHUNK_NOT_FOUND", "切片不存在：" + id);
            }
            return resp.getQueryResults().get(0).getEntity();
        } catch (RagException e) {
            throw e;
        } catch (Exception e) {
            throw new RagException.RetrievalException("Failed to query chunk id=" + id, e);
        }
    }

    /**
     * 按主键批量查询切片；ids 只接受数字，过滤表达式不存在注入风险。
     */
    public List<QueryResp.QueryResult> queryByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        try {
            String expr = "id in [" + ids.stream()
                    .filter(java.util.Objects::nonNull)
                    .map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining(", ")) + "]";
            QueryResp resp = client.query(QueryReq.builder()
                    .collectionName(config.getCollectionName())
                    .filter(expr)
                    .outputFields(List.of("id", "chunk_text", "doc_id", "source", "source_url"))
                    .consistencyLevel(ConsistencyLevel.STRONG)
                    .build());
            return resp.getQueryResults();
        } catch (Exception e) {
            throw new RagException.RetrievalException("Failed to query chunks by ids", e);
        }
    }

    /**
     * 更新切片文本与向量。自增主键集合 upsert 会生成新主键，
     * 返回新主键供调用方替换旧 id（否则后续再次编辑 / 删除会指向不存在的旧 id）。
     */
    public long updateByPrimaryKey(long id, String chunkText, float[] vector) {
        try {
            Map<String, Object> existing = queryByPrimaryKey(id);

            JsonObject row = new JsonObject();
            row.addProperty("id", id);
            row.addProperty("chunk_text", chunkText);
            row.add("text_dense", gson.toJsonTree(vector));
            row.addProperty("doc_id", String.valueOf(existing.get("doc_id")));
            row.addProperty("source", String.valueOf(existing.get("source")));
            row.addProperty("source_url", String.valueOf(existing.getOrDefault("source_url", "")));

            UpsertResp resp = client.upsert(UpsertReq.builder()
                    .collectionName(config.getCollectionName())
                    .data(List.of(row))
                    .build());
            long newId = id;
            if (resp.getPrimaryKeys() != null && !resp.getPrimaryKeys().isEmpty()
                    && resp.getPrimaryKeys().get(0) != null) {
                newId = Long.parseLong(String.valueOf(resp.getPrimaryKeys().get(0)));
            }
            log.info("Updated Milvus chunk id={} -> newId={}", id, newId);
            return newId;
        } catch (RagException e) {
            throw e;
        } catch (Exception e) {
            throw new RagException.RetrievalException("Failed to update chunk id=" + id, e);
        }
    }

    public MilvusClientV2 getClient() {
        return client;
    }

    public boolean isHealthy() {
        try {
            Boolean exists = client.hasCollection(
                    HasCollectionReq.builder()
                            .collectionName(config.getCollectionName())
                            .build());
            return Boolean.TRUE.equals(exists);
        } catch (Exception e) {
            log.warn("Milvus health check failed: {}", e.getMessage());
            return false;
        }
    }
}
