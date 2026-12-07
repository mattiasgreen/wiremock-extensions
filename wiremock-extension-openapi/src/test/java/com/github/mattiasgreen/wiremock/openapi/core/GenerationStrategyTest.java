package com.github.mattiasgreen.wiremock.openapi.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.mattiasgreen.wiremock.openapi.GenerationMode;
import com.github.mattiasgreen.wiremock.openapi.OpenApiStubOptions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GenerationStrategyTest {

    @Test
    @DisplayName("Synthetic.defaults() uses expected default flags")
    void syntheticDefaults() {
        GenerationStrategy.Synthetic defaults = GenerationStrategy.Synthetic.defaults();
        assertThat(defaults.includeOnlySuccessResponses()).isFalse();
        assertThat(defaults.useDefaultValues()).isTrue();
        assertThat(defaults.useSyntheticExamples()).isTrue();
    }

    @Test
    @DisplayName("Proxy normalizes blank baseUrl to empty and defensively copies headers")
    void proxyNormalizesAndCopiesHeaders() {
        Map<String, String> mutable = new LinkedHashMap<>();
        mutable.put("X-Api-Key", "abc");

        GenerationStrategy.Proxy proxy = new GenerationStrategy.Proxy(Optional.of("   "), mutable);
        mutable.put("X-Mutated", "nope");

        assertThat(proxy.baseUrl()).isEmpty();
        assertThat(proxy.additionalHeaders()).containsExactly(Map.entry("X-Api-Key", "abc"));
        assertThatThrownBy(() -> proxy.additionalHeaders().put("X-New", "fail"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("Proxy.of handles null, blank, and non-blank baseUrls")
    void proxyOfNormalization() {
        assertThat(GenerationStrategy.Proxy.of(null, Map.of()).baseUrl()).isEmpty();
        assertThat(GenerationStrategy.Proxy.of("  ", Map.of()).baseUrl()).isEmpty();
        assertThat(GenerationStrategy.Proxy.of("https://api.example.com", Map.of())
                        .baseUrl())
                .contains("https://api.example.com");
    }

    @Test
    @DisplayName("Builder.proxyBaseUrl does not silently flip SYNTHETIC mode to PROXY")
    void builderProxyBaseUrlDoesNotSilentlyFlipMode() {
        OpenApiStubOptions options = OpenApiStubOptions.builder()
                .proxyBaseUrl("https://upstream.internal")
                .additionalProxyHeader("X-Token", "secret")
                .build();

        assertThat(options.strategy()).isInstanceOf(GenerationStrategy.Synthetic.class);
        assertThat(options.generationMode()).isEqualTo(GenerationMode.SYNTHETIC);
        assertThat(options.proxyBaseUrl()).isNull();
        assertThat(options.additionalProxyHeaders()).isEmpty();
    }

    @Test
    @DisplayName("PROXY mode eliminates cross-mode synthetic booleans")
    void proxyModeEliminatesSyntheticBooleans() {
        OpenApiStubOptions options = OpenApiStubOptions.builder()
                .includeOnlySuccessResponses(true)
                .useDefaultValues(true)
                .useSyntheticExamples(true)
                .generationMode(GenerationMode.PROXY)
                .proxyBaseUrl("https://orders.internal")
                .additionalProxyHeader("X-Auth", "token")
                .build();

        assertThat(options.strategy()).isInstanceOf(GenerationStrategy.Proxy.class);
        assertThat(options.generationMode()).isEqualTo(GenerationMode.PROXY);
        assertThat(options.proxyBaseUrl()).isEqualTo("https://orders.internal");
        assertThat(options.additionalProxyHeaders()).containsEntry("X-Auth", "token");
        assertThat(options.includeOnlySuccessResponses()).isFalse();
        assertThat(options.useDefaultValues()).isFalse();
        assertThat(options.useSyntheticExamples()).isFalse();
    }

    @Test
    @DisplayName("Explicit Builder.strategy takes precedence over legacy flags")
    void explicitStrategyTakesPrecedence() {
        GenerationStrategy.Proxy proxy =
                GenerationStrategy.Proxy.of("https://explicit.internal", Map.of("X-Env", "stage"));
        OpenApiStubOptions options = OpenApiStubOptions.builder()
                .generationMode(GenerationMode.SYNTHETIC)
                .strategy(proxy)
                .build();

        assertThat(options.strategy()).isEqualTo(proxy);
        assertThat(options.generationMode()).isEqualTo(GenerationMode.PROXY);
        assertThat(options.proxyBaseUrl()).isEqualTo("https://explicit.internal");
    }

    @Test
    @DisplayName("Backwards-compatible 5-arg constructor creates Synthetic strategy")
    void backwardsCompatibleConstructor() {
        OpenApiStubOptions options = new OpenApiStubOptions(true, false, true, false, true);

        assertThat(options.strategy()).isEqualTo(new GenerationStrategy.Synthetic(true, false, true));
        assertThat(options.generationMode()).isEqualTo(GenerationMode.SYNTHETIC);
        assertThat(options.matchRequiredQueryParams()).isFalse();
        assertThat(options.matchRequiredHeaders()).isTrue();
    }
}
