package dev.pi.agent.harness;

/**
 * Result of a fallible operation (port of harness result.ts / Result).
 * Expected failures are returned as {@link Err} instead of thrown.
 */
public sealed interface Result<T, E> permits Result.Ok, Result.Err {

    boolean isOk();

    record Ok<T, E>(T value) implements Result<T, E> {
        @Override
        public boolean isOk() {
            return true;
        }
    }

    record Err<T, E>(E error) implements Result<T, E> {
        @Override
        public boolean isOk() {
            return false;
        }
    }

    static <T, E> Result<T, E> ok(T value) {
        return new Ok<>(value);
    }

    static <T, E> Result<T, E> err(E error) {
        return new Err<>(error);
    }

    /** Returns the success value or throws the failure error. */
    default T getOrThrow() {
        if (this instanceof Ok<T, E> ok) {
            return ok.value();
        }
        throw new IllegalStateException(String.valueOf(((Err<?, ?>) this).error()));
    }
}
