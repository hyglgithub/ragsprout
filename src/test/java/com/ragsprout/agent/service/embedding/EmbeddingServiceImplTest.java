package com.ragsprout.agent.service.embedding;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.SiliconFlowProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class EmbeddingServiceImplTest {

    private SiliconFlowClient client;
    private EmbeddingServiceImpl embeddingService;

    @BeforeEach
    void setUp() {
        client = mock(SiliconFlowClient.class);
        embeddingService = new EmbeddingServiceImpl(client, new SiliconFlowProperties());
    }

    @Test
    void embedBatchSplitsLargeInputIntoBatchesAndPreservesOrder() {
        List<String> texts = IntStream.range(0, 70)
                .mapToObj(i -> "text-" + i)
                .collect(Collectors.toList());
        when(client.embed(anyList())).thenAnswer(inv -> {
            List<String> input = inv.getArgument(0);
            List<double[]> vectors = new ArrayList<>();
            for (String text : input) {
                vectors.add(new double[]{Integer.parseInt(text.substring("text-".length()))});
            }
            return vectors;
        });

        List<double[]> result = embeddingService.embedBatch(texts);

        assertEquals(70, result.size());
        for (int i = 0; i < 70; i++) {
            assertEquals(i, result.get(i)[0], 0.0001);
        }
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> batches = ArgumentCaptor.forClass(List.class);
        verify(client, times(3)).embed(batches.capture());
        // 批次并行提交，mock 记录到的调用顺序不固定；按大小排序后校验批次切分
        assertEquals(List.of(6, 32, 32),
                batches.getAllValues().stream().map(List::size).sorted().collect(Collectors.toList()));
    }

    @Test
    void embedBatchWithSmallInputCallsApiOnce() {
        when(client.embed(anyList())).thenReturn(List.of(new double[]{0.5}));

        List<double[]> result = embeddingService.embedBatch(List.of("only text"));

        assertEquals(1, result.size());
        verify(client, times(1)).embed(anyList());
    }
}
