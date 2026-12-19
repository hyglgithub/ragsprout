package com.ragsprout.agent.service.rag;

import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.core.PiAgentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagServiceTest {

    @Mock
    private PiAgentService piAgentService;

    private RagService pipeline;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        pipeline = new RagService(piAgentService);
    }

    @Test
    void executeOverloadsDelegateToPiCore() {
        RagResponse expected = new RagResponse();
        expected.setAnswer("pi");
        when(piAgentService.execute("q")).thenReturn(expected);
        when(piAgentService.execute("q", "s")).thenReturn(expected);
        when(piAgentService.execute(eq("q"), eq("s"), eq(true), eq(true), any(), eq(true), any()))
                .thenReturn(expected);

        assertSame(expected, pipeline.execute("q"));
        assertSame(expected, pipeline.execute("q", "s"));
        assertSame(expected, pipeline.execute("q", "s", true, true, List.of("d1"), true, List.of()));

        verify(piAgentService).execute("q");
        verify(piAgentService).execute("q", "s");
        verify(piAgentService).execute(eq("q"), eq("s"), eq(true), eq(true), eq(List.of("d1")),
                eq(true), any());
    }

    @Test
    void executeStreamingOverloadsDelegateToPiCore() {
        RagService.StreamCallback callback = new RagService.StreamCallback() {
            @Override
            public void onToken(String token) {
            }

            @Override
            public void onComplete(RagResponse response) {
            }

            @Override
            public void onError(Exception e) {
            }
        };
        pipeline.executeStreaming("q", "s", callback);
        pipeline.executeStreaming("q", "s", true, callback);
        pipeline.executeStreaming("q", "s", true, true, callback);
        pipeline.executeStreaming("q", "s", false, false, List.of("d1"), callback);
        pipeline.executeStreaming("q", "s", false, false, List.of("d1"), true, List.of(), callback);

        verify(piAgentService).executeStreaming("q", "s", false, false, null, false, null, callback);
        verify(piAgentService).executeStreaming("q", "s", true, false, null, false, null, callback);
        verify(piAgentService).executeStreaming("q", "s", true, true, null, false, null, callback);
        verify(piAgentService).executeStreaming(eq("q"), eq("s"), eq(false), eq(false),
                eq(List.of("d1")), eq(false), eq(null), any());
        verify(piAgentService).executeStreaming(eq("q"), eq("s"), eq(false), eq(false),
                eq(List.of("d1")), eq(true), any(), any());
    }
}
