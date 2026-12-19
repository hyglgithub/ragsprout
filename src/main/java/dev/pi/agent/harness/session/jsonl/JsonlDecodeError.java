package dev.pi.agent.harness.session.jsonl;

/** Port of jsonl/errors.ts JsonlDecodeError. */
public class JsonlDecodeError extends RuntimeException {

    public enum Kind { SYNTAX, SCHEMA }

    private final Kind kind;

    public JsonlDecodeError(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public JsonlDecodeError(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
