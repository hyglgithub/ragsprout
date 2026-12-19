package com.ragsprout.agent.service.retrieval;

import com.ragsprout.agent.integration.MilvusVectorClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

class MilvusServiceTest {

    @Test
    void createsServiceWithVectorClient() {
        MilvusService milvusService = new MilvusServiceImpl(mock(MilvusVectorClient.class));
        assertNotNull(milvusService);
    }
}
