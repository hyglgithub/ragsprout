package dev.pi.ai;

/** Port of pi-ai StopReason. */
public enum StopReason {
    PENDING("pending"),
    STOP("stop"),
    LENGTH("length"),
    TOOL_USE("toolUse"),
    ERROR("error"),
    ABORTED("aborted"),
    DEFERRED("deferred");

    private final String wireName;

    StopReason(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static StopReason fromWire(String value) {
        for (StopReason reason : values()) {
            if (reason.wireName.equals(value)) {
                return reason;
            }
        }
        throw new IllegalArgumentException("Unhandled stop reason: " + value);
    }
}
