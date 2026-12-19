package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;

/**
 * RFC 8628 device authorization polling loop (port of pi-ai
 * {@code auth/oauth/device-code.ts}).
 */
public final class OAuthDeviceCodePoller {

    public static final String CANCEL_MESSAGE = "Login cancelled";
    public static final String TIMEOUT_MESSAGE = "Device flow timed out";
    public static final String SLOW_DOWN_TIMEOUT_MESSAGE =
            "Device flow timed out after one or more slow_down responses. This is often caused by clock drift in WSL or VM environments. Please sync or restart the VM clock and try again.";

    private static final long MINIMUM_INTERVAL_MS = 1000;
    private static final long DEFAULT_POLL_INTERVAL_SECONDS = 5;
    private static final long SLOW_DOWN_INTERVAL_INCREMENT_MS = 5000;

    private OAuthDeviceCodePoller() {
    }

    public sealed interface PollResult<T> {
        record Pending<T>() implements PollResult<T> {
        }

        record SlowDown<T>(Long intervalSeconds) implements PollResult<T> {
        }

        record Failed<T>(String message) implements PollResult<T> {
        }

        record Complete<T>(T value) implements PollResult<T> {
        }
    }

    @FunctionalInterface
    public interface PollFunction<T> {
        PollResult<T> poll() throws Exception;
    }

    public record Options<T>(Long intervalSeconds, Long expiresInSeconds, boolean waitBeforeFirstPoll,
            PollFunction<T> poll, AbortSignal signal) {
    }

    public static <T> T poll(Options<T> options) throws Exception {
        long deadline = options.expiresInSeconds() == null
                ? Long.MAX_VALUE
                : System.currentTimeMillis() + options.expiresInSeconds() * 1000;
        long intervalMs = Math.max(MINIMUM_INTERVAL_MS,
                Math.floorDiv((options.intervalSeconds() == null
                        ? DEFAULT_POLL_INTERVAL_SECONDS : options.intervalSeconds()) * 1000, 1));
        int slowDownResponses = 0;

        if (options.waitBeforeFirstPoll()) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining > 0) {
                abortableSleep(Math.min(intervalMs, remaining), options.signal());
            }
        }

        while (System.currentTimeMillis() < deadline) {
            if (options.signal() != null && options.signal().isAborted()) {
                throw new DeviceCodeException(CANCEL_MESSAGE);
            }

            PollResult<T> result = options.poll().poll();
            if (result instanceof PollResult.Complete<T> complete) {
                return complete.value();
            }
            if (result instanceof PollResult.Failed<T> failed) {
                throw new DeviceCodeException(failed.message());
            }
            if (result instanceof PollResult.SlowDown<T> slowDown) {
                slowDownResponses++;
                if (slowDown.intervalSeconds() != null && slowDown.intervalSeconds() > 0) {
                    intervalMs = Math.max(MINIMUM_INTERVAL_MS, slowDown.intervalSeconds() * 1000);
                } else {
                    intervalMs = Math.max(MINIMUM_INTERVAL_MS, intervalMs + SLOW_DOWN_INTERVAL_INCREMENT_MS);
                }
            }

            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            abortableSleep(Math.min(intervalMs, remaining), options.signal());
        }

        throw new DeviceCodeException(slowDownResponses > 0 ? SLOW_DOWN_TIMEOUT_MESSAGE : TIMEOUT_MESSAGE);
    }

    private static void abortableSleep(long ms, AbortSignal signal) {
        if (ms <= 0) {
            return;
        }
        long deadline = System.currentTimeMillis() + ms;
        while (true) {
            if (signal != null && signal.isAborted()) {
                throw new DeviceCodeException(CANCEL_MESSAGE);
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return;
            }
            try {
                Thread.sleep(Math.min(50, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DeviceCodeException(CANCEL_MESSAGE);
            }
        }
    }

    public static final class DeviceCodeException extends RuntimeException {
        public DeviceCodeException(String message) {
            super(message);
        }
    }
}
