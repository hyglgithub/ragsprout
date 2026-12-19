package dev.pi.ai.auth;

/**
 * Auth/oauth failure with a machine-readable code (port of the auth-related
 * subset of pi-ai {@code ModelsError}).
 */
public class AuthException extends RuntimeException {

    private final String code;

    public AuthException(String code, String message) {
        super(message);
        this.code = code;
    }

    public AuthException(String code, String message, Throwable cause) {
        super(withCauseDetail(message, cause), cause);
        this.code = code;
    }

    public String code() {
        return code;
    }

    private static String withCauseDetail(String message, Throwable cause) {
        if (cause == null) {
            return message;
        }
        String detail = String.valueOf(cause.getMessage());
        if (detail == null || detail.isBlank() || message.contains(detail)) {
            return message;
        }
        return message + ": " + detail;
    }
}