package com.ragsprout.agent.config;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.repository.DocumentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 为升级前已存在的文档补建 chunk_order 记录（按 Milvus 主键升序，即原有显示顺序），
 * 使编辑旧文档的切片时也能保持位置不变。
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class ChunkOrderBackfillConfig {

    private final DocumentRepository documentRepository;
    private final MilvusVectorClient milvusClient;

    @Bean
    public ApplicationRunner backfillChunkOrder() {
        return args -> {
            int backfilled = 0;
            try {
                for (Map<String, Object> doc : documentRepository.findAll()) {
                    String docId = String.valueOf(doc.get("doc_id"));
                    int chunkCount = doc.get("chunk_count") instanceof Number n ? n.intValue() : 0;
                    if (chunkCount <= 0 || !documentRepository.findChunkOrder(docId).isEmpty()) {
                        continue;
                    }
                    List<Long> ids = new ArrayList<>();
                    for (var result : milvusClient.queryByDocId(docId)) {
                        Object rawId = result.getEntity() != null ? result.getEntity().get("id") : null;
                        if (rawId == null) {
                            continue;
                        }
                        try {
                            ids.add(Long.parseLong(String.valueOf(rawId)));
                        } catch (NumberFormatException ignored) {
                            // 忽略异常主键
                        }
                    }
                    if (!ids.isEmpty()) {
                        ids.sort(Long::compareTo);
                        documentRepository.saveChunkOrder(docId, ids);
                        backfilled++;
                    }
                }
                if (backfilled > 0) {
                    log.info("Backfilled chunk order for {} pre-existing documents", backfilled);
                }
            } catch (Exception e) {
                log.warn("Chunk order backfill skipped: {}", e.getMessage());
            }
        };
    }
}
