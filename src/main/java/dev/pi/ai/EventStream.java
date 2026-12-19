package dev.pi.ai;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Push-based async event stream with a final result.
 *
 * <p>Port of pi-ai {@code EventStream<T, R>}. Producers {@link #push} events
 * from any thread; consumers iterate (blocking) and may await {@link #result()}
 * which completes when a terminal event (per {@code isComplete}) is pushed or
 * {@link #end(Object)} supplies a value.</p>
 *
 * @param <T> event type
 * @param <R> final result type
 */
public class EventStream<T, R> implements Iterable<T> {

    private static final Object END = new Object();

    private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private final CompletableFuture<R> resultFuture = new CompletableFuture<>();
    private final Predicate<T> isComplete;
    private final Function<T, R> extractResult;
    private volatile boolean done;

    public EventStream(Predicate<T> isComplete, Function<T, R> extractResult) {
        this.isComplete = isComplete;
        this.extractResult = extractResult;
    }

    public void push(T event) {
        if (done) {
            return;
        }
        if (isComplete.test(event)) {
            done = true;
            resultFuture.complete(extractResult.apply(event));
        }
        queue.add(event);
    }

    /** Mark the stream finished; optionally supplies the final result if not already set. */
    public void end(R result) {
        done = true;
        if (result != null) {
            resultFuture.complete(result);
        }
        queue.add(END);
    }

    public CompletableFuture<R> result() {
        return resultFuture;
    }

    public boolean isDone() {
        return done;
    }

    @Override
    public Iterator<T> iterator() {
        return new Iterator<>() {
            private Object next;

            @Override
            public boolean hasNext() {
                if (next == null) {
                    try {
                        next = queue.take();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return next != END;
            }

            @Override
            @SuppressWarnings("unchecked")
            public T next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                Object value = next;
                next = null;
                return (T) value;
            }
        };
    }
}
