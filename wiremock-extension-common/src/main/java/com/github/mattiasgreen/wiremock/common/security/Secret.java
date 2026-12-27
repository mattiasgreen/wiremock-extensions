package com.github.mattiasgreen.wiremock.common.security;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Immutable wrapper for sensitive secret values (tokens, passwords, keys) whose {@link #toString()}
 * always redacts the underlying value.
 *
 * @param <T> underlying non-null secret value type
 */
public final class Secret<T> {

    private static final String REDACTED = "[REDACTED]";

    private final T value;

    /**
     * Wraps a non-null secret value.
     *
     * @param value non-null secret value
     */
    public Secret(T value) {
        this.value = Objects.requireNonNull(value, "value must not be null");
    }

    /**
     * Factory method creating a {@link Secret} wrapper around a non-null value.
     *
     * @param value non-null secret value
     * @param <T> underlying value type
     * @return wrapped secret
     */
    public static <T> Secret<T> of(T value) {
        return new Secret<>(value);
    }

    /**
     * Returns the wrapped secret value. Callers must ensure the exposed value is never logged.
     *
     * @return underlying secret value
     */
    public T expose() {
        return value;
    }

    @Override
    public String toString() {
        return REDACTED;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Secret<?> that)) {
            return false;
        }
        return Objects.equals(value, that.value);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(value);
    }
}
