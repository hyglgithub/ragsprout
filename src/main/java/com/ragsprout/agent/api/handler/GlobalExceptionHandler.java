package com.ragsprout.agent.api.handler;

import com.ragsprout.agent.common.exception.RagException;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(RagException.class)
    public ResponseEntity<ErrorResponse> handleRagException(RagException e) {
        HttpStatus status = resolveStatus(e);
        if (status.is5xxServerError()) {
            log.error("RAG request failed [{}]: {}", e.getErrorCode(), e.getErrorMessage(), e);
        } else {
            log.warn("RAG request rejected [{}] ({}): {}", e.getErrorCode(), status.value(), e.getErrorMessage());
        }
        ErrorResponse error = new ErrorResponse(e.getErrorCode(), e.getErrorMessage());
        return ResponseEntity.status(status).body(error);
    }

    private HttpStatus resolveStatus(RagException e) {
        String code = e.getErrorCode();
        if (code == null) {
            return HttpStatus.BAD_REQUEST;
        }
        if (code.endsWith("NOT_FOUND")) {
            return HttpStatus.NOT_FOUND;
        }
        // 上游模型/向量服务失败属于网关类错误，而不是客户端请求错误
        if ("EMBEDDING_ERROR".equals(code) || "RETRIEVAL_ERROR".equals(code)
                || "GENERATION_ERROR".equals(code)) {
            return HttpStatus.BAD_GATEWAY;
        }
        return HttpStatus.BAD_REQUEST;
    }

    @ExceptionHandler({HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ErrorResponse> handleBadRequest(Exception e) {
        log.warn("Bad request: {}", e.getMessage());
        return ResponseEntity.badRequest()
                .body(new ErrorResponse("BAD_REQUEST", "请求参数格式错误"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponse> handleUploadTooLarge(MaxUploadSizeExceededException e) {
        log.warn("Upload too large: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(new ErrorResponse("FILE_TOO_LARGE", "上传文件超过大小限制"));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNotFound(NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ErrorResponse("NOT_FOUND", "资源不存在"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleException(Exception e) {
        log.error("Unhandled request exception", e);
        ErrorResponse error = new ErrorResponse("INTERNAL_ERROR", "Internal server error");
        return ResponseEntity.internalServerError().body(error);
    }

    @Data
    public static class ErrorResponse {
        private final String errorCode;
        private final String errorMessage;
    }
}
