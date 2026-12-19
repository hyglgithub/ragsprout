package com.ragsprout.agent.eval;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.embedding.EmbeddingServiceImpl;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Test-only primary embedding bean that can be switched to fail for D3/D4 failure injection. */
@TestConfiguration
public class EvalFailureConfig {

    public static final AtomicBoolean FAIL_EMBEDDING = new AtomicBoolean(false);

    @Bean
    @Primary
    public EmbeddingService failingEmbeddingService(SiliconFlowClient client, SiliconFlowProperties config) {
        EmbeddingService delegate = new EmbeddingServiceImpl(client, config);
        return new EmbeddingService() {
            @Override
            public double[] embed(String text) {
                if (FAIL_EMBEDDING.get()) {
                    throw new RagException.EmbeddingException("模拟向量服务失败");
                }
                return delegate.embed(text);
            }

            @Override
            public List<double[]> embedBatch(List<String> texts) {
                if (FAIL_EMBEDDING.get()) {
                    throw new RagException.EmbeddingException("模拟向量服务失败");
                }
                return delegate.embedBatch(texts);
            }
        };
    }
}
