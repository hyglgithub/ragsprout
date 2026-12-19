package dev.pi.ai.util;

import dev.pi.ai.AbortSignal;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * Provider request retry (port of pi-ai utils/retry.ts core).
 *
 * <p>Retries 429 and 5xx responses, honoring {@code Retry-After} (seconds),
 * capped at {@code maxRetryDelayMs} (default 60s; a longer server-requested
 * delay fails immediately so higher layers can surface it).</p>
 */
public final class Retry {

    public static final int DEFAULT_MAX_RETRIES = 2;
    private static final long DEFAULT_MAX_RETRY_DELAY_MS = 60_000;
    private static final long INITIAL_DELAY_MS = 500;
    private static final long MAX_DELAY_MS = 8_000;

    private Retry() {
    }

    /**
     * Runs {@code attempt} until it yields a non-retryable response.
     *
     * @param statusOf extracts the HTTP status from a response
     * @param close    releases a retryable response body
     */
    public static <T> T retryProviderRequest(
            Callable<T> attempt,
            ToIntFunction<T> statusOf,
            Function<T, String> retryAfterOf,
            Consumer<T> close,
            Integer maxRetries,
            Long maxRetryDelayMs,
            AbortSignal signal) throws Exception {
        int attempts = (maxRetries == null ? DEFAULT_MAX_RETRIES : maxRetries) + 1;
        long capMs = maxRetryDelayMs == null ? DEFAULT_MAX_RETRY_DELAY_MS : maxRetryDelayMs;
        Exception lastError = null;

        for (int tryIndex = 0; tryIndex < attempts; tryIndex++) {
            if (signal != null && signal.isAborted()) {
                throw new AbortSignal.AbortedException("Request was aborted");
            }
            T response;
            try {
                response = attempt.call();
            } catch (IOException networkError) {
                lastError = networkError;
                if (tryIndex == attempts - 1) {
                    throw networkError;
                }
                sleep(backoffMs(tryIndex));
                continue;
            }

            int status = statusOf.applyAsInt(response);
            if (status != 429 && status < 500) {
                return response;
            }
            if (tryIndex == attempts - 1) {
                return response;
            }
            close.accept(response);
            String retryAfter = retryAfterOf.apply(response);
            long delay = parseRetryAfterMs(retryAfter);
            if (delay > capMs) {
                throw new IOException("Server requested retry delay of " + delay
                        + "ms which exceeds the maximum of " + capMs + "ms");
            }
            sleep(delay > 0 ? delay : backoffMs(tryIndex));
        }
        throw lastError != null ? lastError : new IOException("Request failed");
    }

    private static long backoffMs(int attempt) {
        long delay = INITIAL_DELAY_MS * (1L << Math.min(attempt, 4));
        return Math.min(delay, MAX_DELAY_MS);
    }

    private static long parseRetryAfterMs(String value) {
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value.trim()) * 1000;
        } catch (NumberFormatException ignored) {
            // Fall through: may be an HTTP-date.
        }
        try {
            long epochMs = java.time.ZonedDateTime.parse(value.trim(),
                    java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli();
            return Math.max(0, epochMs - System.currentTimeMillis());
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AbortSignal.AbortedException("Request was aborted");
        }
    }
}
