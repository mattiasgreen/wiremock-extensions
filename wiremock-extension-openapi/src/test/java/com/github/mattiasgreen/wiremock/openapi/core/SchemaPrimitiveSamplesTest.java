package com.github.mattiasgreen.wiremock.openapi.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SchemaPrimitiveSamplesTest {

    @ParameterizedTest
    @CsvSource({
        "string, uuid, 3fa85f64-5717-4562-b3fc-2c963f66afa6",
        "string, UUID, 3fa85f64-5717-4562-b3fc-2c963f66afa6",
        "string, date-time, 2026-10-04T12:00:00Z",
        "string, date, 2026-10-04",
        "string, email, user@example.com",
        "string, uri, https://example.com/resource",
        "string, ipv4, 192.168.1.1"
    })
    @DisplayName("sampleFor returns deterministic samples for known formats")
    void returnsFormatSamples(String type, String format, String expected) {
        assertThat(SchemaPrimitiveSamples.sampleFor(type, format, null)).isEqualTo(expected);
    }

    @Test
    @DisplayName("sampleFor handles primitive types, string schemaName fallback, and unknown types")
    void returnsTypeAndFallbackSamples() {
        assertThat(SchemaPrimitiveSamples.sampleFor("integer", null, null)).isEqualTo(1);
        assertThat(SchemaPrimitiveSamples.sampleFor("number", null, null)).isEqualTo(9.99);
        assertThat(SchemaPrimitiveSamples.sampleFor("boolean", null, null)).isEqualTo(true);
        assertThat(SchemaPrimitiveSamples.sampleFor("string", null, "customerName"))
                .isEqualTo("customerName");
        assertThat(SchemaPrimitiveSamples.sampleFor("string", null, null)).isEqualTo("string");
        assertThat(SchemaPrimitiveSamples.sampleFor(null, null, null)).isEqualTo("sample");
    }

    @Test
    @DisplayName("isJsonContainer identifies JSON object and array strings")
    void detectsJsonContainers() {
        assertThat(SchemaPrimitiveSamples.isJsonContainer("{\"a\":1}")).isTrue();
        assertThat(SchemaPrimitiveSamples.isJsonContainer("  [1, 2, 3]  ")).isTrue();
        assertThat(SchemaPrimitiveSamples.isJsonContainer("plain text")).isFalse();
        assertThat(SchemaPrimitiveSamples.isJsonContainer("{unclosed")).isFalse();
    }
}
