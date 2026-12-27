package com.github.mattiasgreen.wiremock.common.security;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Immutable wrapper for personally identifiable information (PII) whose {@link #toString()} always
 * redacts the underlying value.
 *
 * @param <T> underlying non-null PII value type
 */
public final class Pii<T> {

    private static final String REDACTED_PII = "[REDACTED_PII]";

    private final T value;

    /**
     * Wraps a non-null PII value.
     *
     * @param value non-null PII value
     */
    public Pii(T value) {
        this.value = Objects.requireNonNull(value, "value must not be null");
    }

    /**
     * Factory method creating a {@link Pii} wrapper around a non-null value.
     *
     * @param value non-null PII value
     * @param <T> underlying value type
     * @return wrapped PII value
     */
    public static <T> Pii<T> of(T value) {
        return new Pii<>(value);
    }

    /**
     * Returns the wrapped PII value. Callers must ensure the exposed value is never logged in plain
     * text.
     *
     * @return underlying PII value
     */
    public T expose() {
        return value;
    }

    @Override
    public String toString() {
        return REDACTED_PII;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Pii<?> that)) {
            return false;
        }
        return Objects.equals(value, that.value);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(value);
    }
}
