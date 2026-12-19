package com.ragsprout.agent.service.embedding;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.ragsprout.agent.common.exception.RagException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

@Slf4j
@Service
@RequiredArgsConstructor
public class EmbeddingServiceImpl implements EmbeddingService {

    private static final int DEFAULT_BATCH_SIZE = 32;

    private final SiliconFlowClient client;
    private final SiliconFlowProperties config;

    @Override
    public double[] embed(String text) {
        if (text == null || text.isEmpty()) {
            throw new RagException.EmbeddingException("Text cannot be empty");
        }

        try {
            List<double[]> results = client.embed(List.of(text));
            return results.get(0);
        } catch (Exception e) {
            log.error("Failed to embed text", e);
            throw new RagException.EmbeddingException("Embedding failed", e);
        }
    }

    @Override
    public List<double[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            throw new RagException.EmbeddingException("Texts cannot be empty");
        }

        int batchSize = config.getEmbeddingBatchSize() > 0
                ? config.getEmbeddingBatchSize() : DEFAULT_BATCH_SIZE;
        try {
            List<List<String>> batches = new ArrayList<>();
            for (int i = 0; i < texts.size(); i += batchSize) {
                batches.add(texts.subList(i, Math.min(i + batchSize, texts.size())));
            }
            List<double[]> embeddings = new ArrayList<>(texts.size());
            if (batches.size() == 1) {
                embeddings.addAll(embedOneBatch(batches.get(0)));
            } else {
                // 批次间有界并行（全局限 4 并发），大文档向量化耗时显著降低
                List<Future<List<double[]>>> futures = new ArrayList<>(batches.size());
                for (List<String> batch : batches) {
                    futures.add(EMBED_POOL.submit(() -> embedOneBatch(batch)));
                }
                for (Future<List<double[]>> future : futures) {
                    embeddings.addAll(future.get());
                }
            }
            return embeddings;
        } catch (RagException e) {
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RagException re) {
                throw re;
            }
            log.error("Failed to embed batch", cause);
            throw new RagException.EmbeddingException("Batch embedding failed", cause);
        } catch (Exception e) {
            log.error("Failed to embed batch", e);
            throw new RagException.EmbeddingException("Batch embedding failed", e);
        }
    }

    private static final ExecutorService EMBED_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread thread = new Thread(r, "embed-batch");
        thread.setDaemon(true);
        return thread;
    });

    private List<double[]> embedOneBatch(List<String> batch) {
        List<double[]> vectors = client.embed(batch);
        if (vectors == null || vectors.size() != batch.size()) {
            throw new RagException.EmbeddingException(
                    "Embedding API returned " + (vectors == null ? 0 : vectors.size())
                            + " vectors for " + batch.size() + " inputs");
        }
        return vectors;
    }
}
