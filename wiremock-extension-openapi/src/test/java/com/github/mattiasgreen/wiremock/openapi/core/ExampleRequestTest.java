package com.github.mattiasgreen.wiremock.openapi.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ExampleRequestTest {

    @Test
    @DisplayName("toMap includes body when present and omits body when empty")
    void toMapSerializesConditionally() {
        ExampleRequest withBody = new ExampleRequest(
                "/orders/42?expand=true",
                Map.of("Content-Type", "application/json"),
                Map.of("expand", "true"),
                Optional.of("{\"id\":42}"));

        Map<String, Object> mapWithBody = withBody.toMap();
        assertThat(mapWithBody)
                .containsEntry("path", "/orders/42?expand=true")
                .containsEntry("headers", Map.of("Content-Type", "application/json"))
                .containsEntry("queryParams", Map.of("expand", "true"))
                .containsEntry("body", "{\"id\":42}");

        ExampleRequest withoutBody = new ExampleRequest("/orders/42", Map.of(), Map.of(), Optional.empty());
        Map<String, Object> mapWithoutBody = withoutBody.toMap();
        assertThat(mapWithoutBody)
                .containsEntry("path", "/orders/42")
                .containsEntry("headers", Map.of())
                .containsEntry("queryParams", Map.of())
                .doesNotContainKey("body");
    }

    @Test
    @DisplayName("Compact constructor defensively copies and freezes headers and queryParams")
    void defensivelyCopiesCollections() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Tenant", "acme");
        Map<String, String> query = new LinkedHashMap<>();
        query.put("limit", "10");

        ExampleRequest request = new ExampleRequest("/items", headers, query, Optional.empty());
        headers.put("X-Mutated", "bad");
        query.put("offset", "99");

        assertThat(request.headers()).containsExactly(Map.entry("X-Tenant", "acme"));
        assertThat(request.queryParams()).containsExactly(Map.entry("limit", "10"));
        assertThatThrownBy(() -> request.headers().put("X-Fail", "no"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.queryParams().put("fail", "no"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.toMap().put("extra", "no")).isInstanceOf(UnsupportedOperationException.class);
    }
}
