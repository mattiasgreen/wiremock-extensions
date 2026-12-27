package com.github.mattiasgreen.wiremock.otel.core;

import org.jspecify.annotations.Nullable;

/**
 * Pure ADT representing whether distributed tracing is enabled for a telemetry engine instance.
 */
public sealed interface TracingState permits TracingState.Disabled, TracingState.Enabled {

    /** Tracing is disabled; no {@code SdkTracerProvider} should be allocated or spans classified. */
    record Disabled() implements TracingState {}

    /** Tracing is enabled, optionally exporting spans to an OTLP gRPC endpoint. */
    record Enabled(@Nullable String otlpEndpoint) implements TracingState {}

    default boolean isEnabled() {
        return this instanceof Enabled;
    }

    /** Constructs the canonical {@link TracingState} from configuration inputs. */
    static TracingState of(boolean enabled, @Nullable String otlpEndpoint) {
        if (!enabled) {
            return new Disabled();
        }
        String normalized = (otlpEndpoint != null && !otlpEndpoint.isBlank()) ? otlpEndpoint.trim() : null;
        return new Enabled(normalized);
    }
}
