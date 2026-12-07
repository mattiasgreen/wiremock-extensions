package com.github.mattiasgreen.wiremock.openapi.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpenApiStubRulesTest {

    @Test
    @DisplayName("hasPathParameters detects braced template segments")
    void detectsPathParameters() {
        assertThat(OpenApiStubRules.hasPathParameters("/users/{id}")).isTrue();
        assertThat(OpenApiStubRules.hasPathParameters("/users/{id}/orders/{orderId}"))
                .isTrue();
        assertThat(OpenApiStubRules.hasPathParameters("/users")).isFalse();
        assertThat(OpenApiStubRules.hasPathParameters("/users/{}")).isFalse();
    }

    @Test
    @DisplayName("parseStatusCode parses numeric codes and defaults invalid/default strings to 200")
    void parsesStatusCodes() {
        assertThat(OpenApiStubRules.parseStatusCode("201")).isEqualTo(201);
        assertThat(OpenApiStubRules.parseStatusCode("404")).isEqualTo(404);
        assertThat(OpenApiStubRules.parseStatusCode("default")).isEqualTo(200);
        assertThat(OpenApiStubRules.parseStatusCode("DEFAULT")).isEqualTo(200);
        assertThat(OpenApiStubRules.parseStatusCode("2XX")).isEqualTo(200);
        assertThat(OpenApiStubRules.parseStatusCode(null)).isEqualTo(200);
    }

    @Test
    @DisplayName("shouldIncludeStatus filters non-2xx only when includeOnlySuccessResponses is enabled")
    void filtersSuccessStatuses() {
        GenerationStrategy.Synthetic allResponses = new GenerationStrategy.Synthetic(false, true, true);
        GenerationStrategy.Synthetic successOnly = new GenerationStrategy.Synthetic(true, true, true);

        assertThat(OpenApiStubRules.shouldIncludeStatus(allResponses, 500)).isTrue();
        assertThat(OpenApiStubRules.shouldIncludeStatus(successOnly, 199)).isFalse();
        assertThat(OpenApiStubRules.shouldIncludeStatus(successOnly, 200)).isTrue();
        assertThat(OpenApiStubRules.shouldIncludeStatus(successOnly, 299)).isTrue();
        assertThat(OpenApiStubRules.shouldIncludeStatus(successOnly, 300)).isFalse();
        assertThat(OpenApiStubRules.shouldIncludeStatus(successOnly, 404)).isFalse();
    }

    @Test
    @DisplayName("buildSyntheticStubName prioritizes summary, then operationId, then path")
    void buildsSyntheticStubNames() {
        assertThat(OpenApiStubRules.buildSyntheticStubName("GET", "/pets", 200, "List pets", "listPets"))
                .isEqualTo("[GET 200] List pets");
        assertThat(OpenApiStubRules.buildSyntheticStubName("GET", "/pets", 200, "  ", "listPets"))
                .isEqualTo("[GET 200] listPets");
        assertThat(OpenApiStubRules.buildSyntheticStubName("GET", "/pets", 200, null, null))
                .isEqualTo("[GET 200] /pets");
    }

    @Test
    @DisplayName("buildProxyStubName prioritizes summary over path")
    void buildsProxyStubNames() {
        assertThat(OpenApiStubRules.buildProxyStubName("POST", "/orders", "Create order"))
                .isEqualTo("[PROXY POST] Create order");
        assertThat(OpenApiStubRules.buildProxyStubName("POST", "/orders", " ")).isEqualTo("[PROXY POST] /orders");
    }

    @Test
    @DisplayName("resolveProjectName prioritizes targetProject, then specTitle, then Ungrouped")
    void resolvesProjectName() {
        assertThat(OpenApiStubRules.resolveProjectName("Custom", "Spec Title")).isEqualTo("Custom");
        assertThat(OpenApiStubRules.resolveProjectName(" ", "Spec Title")).isEqualTo("Spec Title");
        assertThat(OpenApiStubRules.resolveProjectName(null, null)).isEqualTo("Ungrouped");
    }

    @Test
    @DisplayName("resolveProxyBaseUrl prefers explicit strategy baseUrl, falls back to spec servers, else throws")
    void resolvesProxyBaseUrl() {
        GenerationStrategy.Proxy explicit = GenerationStrategy.Proxy.of("https://override.local", Map.of());
        assertThat(OpenApiStubRules.resolveProxyBaseUrl(explicit, List.of("https://spec.local")))
                .isEqualTo("https://override.local");

        GenerationStrategy.Proxy fallback = GenerationStrategy.Proxy.of(null, Map.of());
        assertThat(OpenApiStubRules.resolveProxyBaseUrl(fallback, List.of(" ", "https://spec.local")))
                .isEqualTo("https://spec.local");

        assertThatThrownBy(() -> OpenApiStubRules.resolveProxyBaseUrl(fallback, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("proxyBaseUrl must be specified");
    }

    @Test
    @DisplayName("substitutePathParam and appendQueryParams format resolved example URLs")
    void formatsPathsAndQueryParams() {
        String path = OpenApiStubRules.substitutePathParam("/users/{id}/orders", "id", "42");
        assertThat(path).isEqualTo("/users/42/orders");

        assertThat(OpenApiStubRules.appendQueryParams(path, Map.of())).isEqualTo("/users/42/orders");

        Map<String, String> query = new LinkedHashMap<>();
        query.put("status", "open");
        query.put("limit", "25");
        assertThat(OpenApiStubRules.appendQueryParams(path, query)).isEqualTo("/users/42/orders?status=open&limit=25");
    }
}
