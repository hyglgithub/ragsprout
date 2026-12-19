package dev.pi.ai;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Cooperative cancellation token (port of AbortSignal usage in pi-ai).
 * Producers check {@link #isAborted()} and HTTP layers abort on wake.
 */
public final class AbortSignal {

    private volatile boolean aborted;
    private final List<Consumer<AbortSignal>> listeners = new CopyOnWriteArrayList<>();

    public boolean isAborted() {
        return aborted;
    }

    public void abort() {
        aborted = true;
        for (Consumer<AbortSignal> listener : listeners) {
            listener.accept(this);
        }
    }

    /** Throws if aborted; the message mirrors the TS "Request was aborted". */
    public void check() {
        if (aborted) {
            throw new AbortedException("Request was aborted");
        }
    }

    public void addListener(Consumer<AbortSignal> listener) {
        listeners.add(listener);
    }

    public static final class AbortedException extends RuntimeException {
        public AbortedException(String message) {
            super(message);
        }
    }
}
