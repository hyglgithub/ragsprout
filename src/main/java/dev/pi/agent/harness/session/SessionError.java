package dev.pi.agent.harness.session;

/** Port of session/types.ts SessionError. */
public class SessionError extends RuntimeException {

    private final String code;

    public SessionError(String code, String message) {
        super(message);
        this.code = code;
    }

    public SessionError(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
