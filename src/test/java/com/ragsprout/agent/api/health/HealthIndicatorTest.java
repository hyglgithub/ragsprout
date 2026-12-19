package com.ragsprout.agent.api.health;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.SiliconFlowProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HealthIndicatorTest {

    @Test
    void testMilvusHealthUp() {
        MilvusVectorClient client = mock(MilvusVectorClient.class);
        when(client.isHealthy()).thenReturn(true);

        MilvusHealthIndicator indicator = new MilvusHealthIndicator(client);
        Health health = indicator.health();

        assertEquals(Status.UP, health.getStatus());
    }

    @Test
    void testMilvusHealthDown() {
        MilvusVectorClient client = mock(MilvusVectorClient.class);
        when(client.isHealthy()).thenReturn(false);

        MilvusHealthIndicator indicator = new MilvusHealthIndicator(client);
        Health health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());
    }

    @Test
    void testMilvusHealthException() {
        MilvusVectorClient client = mock(MilvusVectorClient.class);
        when(client.isHealthy()).thenThrow(new RuntimeException("Connection refused"));

        MilvusHealthIndicator indicator = new MilvusHealthIndicator(client);
        Health health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());
    }

    @Test
    void testSiliconFlowHealthIndicatorConstructs() {
        SiliconFlowClient client = mock(SiliconFlowClient.class);
        SiliconFlowProperties config = new SiliconFlowProperties();
        config.setBaseUrl("https://api.siliconflow.cn/v1");
        config.setApiKey("test-key");

        SiliconFlowHealthIndicator indicator = new SiliconFlowHealthIndicator(client, config);
        assertNotNull(indicator);
    }
}
