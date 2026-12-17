package com.ragsprout.agent.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WebConfigTest {

    @Test
    void backendPathsAreNotRewrittenToSpaIndex() {
        assertTrue(WebConfig.isBackendPath("api/does-not-exist"));
        assertTrue(WebConfig.isBackendPath("/api/documents/missing"));
        assertTrue(WebConfig.isBackendPath("actuator/unknown"));
        assertTrue(WebConfig.isBackendPath("v3/api-docs/missing"));
        assertTrue(WebConfig.isBackendPath("swagger-ui/index.html"));
    }

    @Test
    void staticAndFrontendPathsKeepSpaFallback() {
        assertFalse(WebConfig.isBackendPath(""));
        assertFalse(WebConfig.isBackendPath("static/js/main.js"));
        assertFalse(WebConfig.isBackendPath("assets/favicon.png"));
        assertFalse(WebConfig.isBackendPath("index.html"));
    }
}
