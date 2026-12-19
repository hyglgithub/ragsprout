package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.common.exception.RagException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SpeechControllerTest {

    private SiliconFlowClient client;
    private SpeechController controller;

    @BeforeEach
    void setUp() {
        client = mock(SiliconFlowClient.class);
        controller = new SpeechController(client);
    }

    @Test
    void transcribesUploadedAudio() {
        byte[] audio = "RIFF....WAVE".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile file = new MockMultipartFile("file", "recording.wav", "audio/wav", audio);
        when(client.transcribe(eq(audio), eq("recording.wav"), isNull())).thenReturn("你好");

        ResponseEntity<Map<String, Object>> response = controller.transcribe(file);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("你好", response.getBody().get("text"));
    }

    @Test
    void blankFileNameFallsBackToRecordingWav() {
        byte[] audio = new byte[]{1, 2, 3};
        MockMultipartFile file = new MockMultipartFile("file", "", "audio/wav", audio);
        when(client.transcribe(eq(audio), eq("recording.wav"), isNull())).thenReturn("text");

        ResponseEntity<Map<String, Object>> response = controller.transcribe(file);

        assertEquals(200, response.getStatusCode().value());
        verify(client).transcribe(eq(audio), eq("recording.wav"), isNull());
    }

    @Test
    void emptyAudioReturns400() {
        MockMultipartFile file = new MockMultipartFile("file", "recording.wav", "audio/wav", new byte[0]);

        ResponseEntity<Map<String, Object>> response = controller.transcribe(file);

        assertEquals(400, response.getStatusCode().value());
        assertEquals("INVALID_AUDIO", response.getBody().get("errorCode"));
        verify(client, never()).transcribe(any(), anyString(), any());
    }

    @Test
    void oversizedAudioReturns413() {
        byte[] tooLarge = new byte[SpeechController.MAX_AUDIO_BYTES + 1];
        MockMultipartFile file = new MockMultipartFile("file", "recording.wav", "audio/wav", tooLarge);

        ResponseEntity<Map<String, Object>> response = controller.transcribe(file);

        assertEquals(413, response.getStatusCode().value());
        assertEquals("FILE_TOO_LARGE", response.getBody().get("errorCode"));
        verify(client, never()).transcribe(any(), anyString(), any());
    }

    @Test
    void upstreamFailurePropagatesRagException() {
        MockMultipartFile file = new MockMultipartFile("file", "recording.wav", "audio/wav", new byte[]{1});
        when(client.transcribe(any(), anyString(), any()))
                .thenThrow(new RagException.GenerationException("Transcription API failed: HTTP 502"));

        assertThrows(RagException.class, () -> controller.transcribe(file));
    }
}
