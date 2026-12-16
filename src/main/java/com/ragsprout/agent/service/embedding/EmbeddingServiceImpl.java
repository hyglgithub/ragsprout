package com.ragsprout.agent.service.embedding;

import com.ragsprout.agent.client.SiliconFlowClient;
import com.ragsprout.agent.config.SiliconFlowConfig;
import com.ragsprout.agent.exception.RagException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class EmbeddingServiceImpl implements EmbeddingService {

    private static final int DEFAULT_BATCH_SIZE = 32;

    private final SiliconFlowClient client;
    private final SiliconFlowConfig config;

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
            List<double[]> embeddings = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i += batchSize) {
                List<String> batch = texts.subList(i, Math.min(i + batchSize, texts.size()));
                List<double[]> vectors = client.embed(batch);
                if (vectors == null || vectors.size() != batch.size()) {
                    throw new RagException.EmbeddingException(
                            "Embedding API returned " + (vectors == null ? 0 : vectors.size())
                                    + " vectors for " + batch.size() + " inputs");
                }
                embeddings.addAll(vectors);
            }
            return embeddings;
        } catch (RagException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to embed batch", e);
            throw new RagException.EmbeddingException("Batch embedding failed", e);
        }
    }
}
