package com.ragsprout.agent.api.handler;

import com.ragsprout.agent.common.exception.RagException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.junit.jupiter.api.Assertions.*;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void notFoundRagExceptionMapsTo404() {
        ResponseEntity<GlobalExceptionHandler.ErrorResponse> response =
                handler.handleRagException(new RagException("DOCUMENT_NOT_FOUND", "文档不存在"));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals("DOCUMENT_NOT_FOUND", response.getBody().getErrorCode());
        assertEquals("文档不存在", response.getBody().getErrorMessage());
    }

    @Test
    void otherRagExceptionMapsTo400() {
        ResponseEntity<GlobalExceptionHandler.ErrorResponse> response =
                handler.handleRagException(new RagException("INVALID_NAME", "文件名不能为空"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("INVALID_NAME", response.getBody().getErrorCode());
    }

    @Test
    void upstreamModelErrorsMapTo502() {
        assertEquals(HttpStatus.BAD_GATEWAY,
                handler.handleRagException(new RagException.EmbeddingException("Embedding failed"))
                        .getStatusCode());
        assertEquals(HttpStatus.BAD_GATEWAY,
                handler.handleRagException(new RagException.RetrievalException("Search failed"))
                        .getStatusCode());
        assertEquals(HttpStatus.BAD_GATEWAY,
                handler.handleRagException(new RagException.GenerationException("Generation failed"))
                        .getStatusCode());
    }

    @Test
    void documentParseErrorStays400() {
        ResponseEntity<GlobalExceptionHandler.ErrorResponse> response =
                handler.handleRagException(new RagException.DocumentParseException("无法解析"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("DOCUMENT_PARSE_ERROR", response.getBody().getErrorCode());
    }

    @Test
    void malformedJsonBodyMapsTo400() {
        ResponseEntity<GlobalExceptionHandler.ErrorResponse> response =
                handler.handleBadRequest(new HttpMessageNotReadableException("bad json"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("BAD_REQUEST", response.getBody().getErrorCode());
    }

    @Test
    void uploadTooLargeMapsTo413() {
        ResponseEntity<GlobalExceptionHandler.ErrorResponse> response =
                handler.handleUploadTooLarge(new MaxUploadSizeExceededException(1024));

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, response.getStatusCode());
        assertEquals("FILE_TOO_LARGE", response.getBody().getErrorCode());
    }

    @Test
    void unknownPathMapsTo404() {
        ResponseEntity<GlobalExceptionHandler.ErrorResponse> response =
                handler.handleNotFound(new NoResourceFoundException(HttpMethod.GET, "/missing"));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals("NOT_FOUND", response.getBody().getErrorCode());
    }

    @Test
    void unexpectedExceptionMapsTo500WithoutLeakingDetails() {
        ResponseEntity<GlobalExceptionHandler.ErrorResponse> response =
                handler.handleException(new RuntimeException("secret internal detail"));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertEquals("INTERNAL_ERROR", response.getBody().getErrorCode());
        assertFalse(response.getBody().getErrorMessage().contains("secret"));
    }
}
