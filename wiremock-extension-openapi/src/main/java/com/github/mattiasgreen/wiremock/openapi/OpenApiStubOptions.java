package com.github.mattiasgreen.wiremock.openapi;

import com.github.mattiasgreen.wiremock.openapi.core.GenerationStrategy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Options configuring how OpenAPI specifications are converted into WireMock stub mappings.
 *
 * <p>{@link GenerationStrategy} is the single source of truth for mode-specific settings,
 * preventing cross-mode illegal state combinations.
 */
public record OpenApiStubOptions(
        GenerationStrategy strategy,
        boolean matchRequiredQueryParams,
        boolean matchRequiredHeaders,
        String targetProject) {

    public OpenApiStubOptions {
        Objects.requireNonNull(strategy, "strategy must not be null");
    }

    /**
     * Backwards-compatible constructor defaulting to SYNTHETIC mode without proxy.
     */
    public OpenApiStubOptions(
            boolean includeOnlySuccessResponses,
            boolean matchRequiredQueryParams,
            boolean matchRequiredHeaders,
            boolean useDefaultValues,
            boolean useSyntheticExamples) {
        this(
                new GenerationStrategy.Synthetic(includeOnlySuccessResponses, useDefaultValues, useSyntheticExamples),
                matchRequiredQueryParams,
                matchRequiredHeaders,
                null);
    }

    public GenerationMode generationMode() {
        return switch (strategy) {
            case GenerationStrategy.Synthetic ignored -> GenerationMode.SYNTHETIC;
            case GenerationStrategy.Proxy ignored -> GenerationMode.PROXY;
        };
    }

    public boolean includeOnlySuccessResponses() {
        return strategy instanceof GenerationStrategy.Synthetic s && s.includeOnlySuccessResponses();
    }

    public boolean useDefaultValues() {
        return strategy instanceof GenerationStrategy.Synthetic s && s.useDefaultValues();
    }

    public boolean useSyntheticExamples() {
        return strategy instanceof GenerationStrategy.Synthetic s && s.useSyntheticExamples();
    }

    public String proxyBaseUrl() {
        return strategy instanceof GenerationStrategy.Proxy p ? p.baseUrl().orElse(null) : null;
    }

    public Map<String, String> additionalProxyHeaders() {
        return strategy instanceof GenerationStrategy.Proxy p ? p.additionalHeaders() : Collections.emptyMap();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static OpenApiStubOptions defaults() {
        return builder().build();
    }

    public static class Builder {
        private GenerationStrategy explicitStrategy = null;
        private boolean includeOnlySuccessResponses = false;
        private boolean matchRequiredQueryParams = true;
        private boolean matchRequiredHeaders = true;
        private boolean useDefaultValues = true;
        private boolean useSyntheticExamples = true;
        private GenerationMode generationMode = GenerationMode.SYNTHETIC;
        private String proxyBaseUrl = null;
        private String targetProject = null;
        private final Map<String, String> additionalProxyHeaders = new LinkedHashMap<>();

        public Builder strategy(GenerationStrategy strategy) {
            this.explicitStrategy = Objects.requireNonNull(strategy, "strategy must not be null");
            return this;
        }

        public Builder includeOnlySuccessResponses(boolean includeOnlySuccessResponses) {
            this.includeOnlySuccessResponses = includeOnlySuccessResponses;
            return this;
        }

        public Builder matchRequiredQueryParams(boolean matchRequiredQueryParams) {
            this.matchRequiredQueryParams = matchRequiredQueryParams;
            return this;
        }

        public Builder matchRequiredHeaders(boolean matchRequiredHeaders) {
            this.matchRequiredHeaders = matchRequiredHeaders;
            return this;
        }

        public Builder useDefaultValues(boolean useDefaultValues) {
            this.useDefaultValues = useDefaultValues;
            return this;
        }

        public Builder useSyntheticExamples(boolean useSyntheticExamples) {
            this.useSyntheticExamples = useSyntheticExamples;
            return this;
        }

        public Builder generationMode(GenerationMode generationMode) {
            this.generationMode = generationMode != null ? generationMode : GenerationMode.SYNTHETIC;
            return this;
        }

        public Builder proxyBaseUrl(String proxyBaseUrl) {
            this.proxyBaseUrl = proxyBaseUrl;
            return this;
        }

        public Builder targetProject(String targetProject) {
            this.targetProject = targetProject;
            return this;
        }

        public Builder additionalProxyHeaders(Map<String, String> additionalProxyHeaders) {
            if (additionalProxyHeaders != null) {
                this.additionalProxyHeaders.putAll(additionalProxyHeaders);
            }
            return this;
        }

        public Builder additionalProxyHeader(String name, String value) {
            if (name != null && value != null) {
                this.additionalProxyHeaders.put(name, value);
            }
            return this;
        }

        public OpenApiStubOptions build() {
            GenerationStrategy resolvedStrategy = resolveStrategy();
            return new OpenApiStubOptions(
                    resolvedStrategy, matchRequiredQueryParams, matchRequiredHeaders, targetProject);
        }

        private GenerationStrategy resolveStrategy() {
            if (explicitStrategy != null) {
                return explicitStrategy;
            }
            if (generationMode == GenerationMode.PROXY) {
                return GenerationStrategy.Proxy.of(proxyBaseUrl, additionalProxyHeaders);
            }
            return new GenerationStrategy.Synthetic(
                    includeOnlySuccessResponses, useDefaultValues, useSyntheticExamples);
        }
    }
}
