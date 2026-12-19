package com.ragsprout.agent.service.document;

import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.domain.ParseResult;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ImageDocumentParsingTest {

    @Test
    void imageUploadUsesRecognitionDescriptionAsIndexableText() {
        ImageRecognitionService recognizer = mock(ImageRecognitionService.class);
        when(recognizer.describe(any(byte[].class), eq("chart.png")))
                .thenReturn(new ImageRecognitionService.ImageDescription(
                        "图片文件：chart.png\n描述：季度销售柱状图\n文字：销售额 12000", "季度销售柱状图"));
        DocumentServiceImpl service = new DocumentServiceImpl(recognizer);
        MockMultipartFile file = new MockMultipartFile(
                "file", "chart.png", "image/png", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47});

        ParseResult result = service.parseFile(file);

        assertTrue(result.isSuccess(), result.getErrorMessage());
        assertEquals("text/plain", result.getMimeType());
        assertTrue(result.getContent().contains("季度销售柱状图"));
        assertEquals("季度销售柱状图", result.getMetadata().get("suggestedTitle"));
    }

    @Test
    void imageRecognitionFailureIsReportedWithoutLeakingUpstreamBody() {
        ImageRecognitionService recognizer = mock(ImageRecognitionService.class);
        when(recognizer.describe(any(byte[].class), anyString()))
                .thenThrow(new RagException.GenerationException("Vision API failed: HTTP 500 - secret internal trace"));
        DocumentServiceImpl service = new DocumentServiceImpl(recognizer);
        MockMultipartFile file = new MockMultipartFile(
                "file", "photo.jpg", "image/jpeg", new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});

        ParseResult result = service.parseFile(file);

        assertFalse(result.isSuccess());
        assertFalse(result.getErrorMessage().contains("secret internal trace"), result.getErrorMessage());
        assertTrue(result.getErrorMessage().contains("图片"), result.getErrorMessage());
    }

    @Test
    void nonImageFilesDoNotInvokeImageRecognition() {
        ImageRecognitionService recognizer = mock(ImageRecognitionService.class);
        DocumentServiceImpl service = new DocumentServiceImpl(recognizer);
        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.txt", "text/plain", "hello".getBytes());

        ParseResult result = service.parseFile(file);

        assertTrue(result.isSuccess());
        verifyNoInteractions(recognizer);
    }
}
