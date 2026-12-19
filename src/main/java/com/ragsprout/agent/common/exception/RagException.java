package com.ragsprout.agent.common.exception;

import lombok.Getter;

@Getter
public class RagException extends RuntimeException {
    private final String errorCode;
    private final String errorMessage;
    /** 是否值得重试（网络抖动、429、5xx 为 true；4xx 参数/鉴权错误为 false） */
    private final boolean retryable;

    public RagException(String errorCode, String errorMessage) {
        this(errorCode, errorMessage, null, true);
    }

    public RagException(String errorCode, String errorMessage, Throwable cause) {
        this(errorCode, errorMessage, cause, true);
    }

    public RagException(String errorCode, String errorMessage, Throwable cause, boolean retryable) {
        super(errorMessage, cause);
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.retryable = retryable;
    }

    public static class DocumentParseException extends RagException {
        public DocumentParseException(String message) {
            super("DOCUMENT_PARSE_ERROR", message);
        }

        public DocumentParseException(String message, Throwable cause) {
            super("DOCUMENT_PARSE_ERROR", message, cause);
        }
    }

    public static class EmbeddingException extends RagException {
        public EmbeddingException(String message) {
            super("EMBEDDING_ERROR", message);
        }

        public EmbeddingException(String message, Throwable cause) {
            super("EMBEDDING_ERROR", message, cause);
        }

        public EmbeddingException(String message, boolean retryable) {
            super("EMBEDDING_ERROR", message, null, retryable);
        }
    }

    public static class RetrievalException extends RagException {
        public RetrievalException(String message) {
            super("RETRIEVAL_ERROR", message);
        }

        public RetrievalException(String message, Throwable cause) {
            super("RETRIEVAL_ERROR", message, cause);
        }

        public RetrievalException(String message, boolean retryable) {
            super("RETRIEVAL_ERROR", message, null, retryable);
        }
    }

    public static class GenerationException extends RagException {
        public GenerationException(String message) {
            super("GENERATION_ERROR", message);
        }

        public GenerationException(String message, Throwable cause) {
            super("GENERATION_ERROR", message, cause);
        }

        public GenerationException(String message, boolean retryable) {
            super("GENERATION_ERROR", message, null, retryable);
        }
    }
}
