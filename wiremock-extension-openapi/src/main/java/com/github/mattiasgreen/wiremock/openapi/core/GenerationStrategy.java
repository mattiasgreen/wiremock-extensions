package com.github.mattiasgreen.wiremock.openapi.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Sealed ADT representing the mutually exclusive stub generation strategies for OpenAPI imports.
 * Eliminates cross-mode illegal state combinations between synthetic mock generation and live
 * upstream proxy generation.
 */
public sealed interface GenerationStrategy permits GenerationStrategy.Synthetic, GenerationStrategy.Proxy {

    /**
     * Synthesizes offline static response bodies and schemas with example/synthetic data.
     */
    record Synthetic(boolean includeOnlySuccessResponses, boolean useDefaultValues, boolean useSyntheticExamples)
            implements GenerationStrategy {

        public static Synthetic defaults() {
            return new Synthetic(false, true, true);
        }
    }

    /**
     * Synthesizes live proxy stubs forwarding requests to an upstream server.
     */
    record Proxy(Optional<String> baseUrl, Map<String, String> additionalHeaders) implements GenerationStrategy {

        public Proxy {
            Objects.requireNonNull(baseUrl, "baseUrl must not be null");
            Objects.requireNonNull(additionalHeaders, "additionalHeaders must not be null");
            baseUrl = baseUrl.filter(url -> !url.isBlank());
            additionalHeaders = Collections.unmodifiableMap(new LinkedHashMap<>(additionalHeaders));
        }

        public static Proxy of(@Nullable String baseUrl, Map<String, String> additionalHeaders) {
            Optional<String> normalizedUrl =
                    (baseUrl != null && !baseUrl.isBlank()) ? Optional.of(baseUrl) : Optional.empty();
            return new Proxy(normalizedUrl, additionalHeaders);
        }
    }
}
