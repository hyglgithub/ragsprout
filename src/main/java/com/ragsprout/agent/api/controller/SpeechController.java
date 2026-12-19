package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.common.exception.RagException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/speech")
@RequiredArgsConstructor
@Tag(name = "Speech", description = "Speech transcription for voice input")
public class SpeechController {

    /** 单次录音上限：120 秒 16kHz 16-bit 单声道 WAV 约 3.8MB，留出余量 */
    static final int MAX_AUDIO_BYTES = 8 * 1024 * 1024;

    private final SiliconFlowClient siliconFlowClient;

    @PostMapping(value = "/transcribe", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Transcribe a recorded audio clip to text")
    public ResponseEntity<Map<String, Object>> transcribe(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("errorCode", "INVALID_AUDIO");
            error.put("errorMessage", "录音文件为空");
            return ResponseEntity.badRequest().body(error);
        }
        if (file.getSize() > MAX_AUDIO_BYTES) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("errorCode", "FILE_TOO_LARGE");
            error.put("errorMessage", "录音文件超过大小限制");
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(error);
        }
        byte[] audio;
        try {
            audio = file.getBytes();
        } catch (IOException e) {
            throw new RagException("INVALID_AUDIO", "读取录音文件失败");
        }
        String fileName = file.getOriginalFilename();
        if (fileName == null || fileName.isBlank()) {
            fileName = "recording.wav";
        }
        String text = siliconFlowClient.transcribe(audio, fileName, null);
        log.info("Transcribed {} bytes of audio into {} characters",
                audio.length, text == null ? 0 : text.length());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("text", text == null ? "" : text);
        return ResponseEntity.ok(result);
    }
}
