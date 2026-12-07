package com.github.mattiasgreen.wiremock.openapi.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ParamLocationTest {

    @ParameterizedTest
    @CsvSource({
        "path, PATH",
        "PATH, PATH",
        "  Path  , PATH",
        "query, QUERY",
        "QUERY, QUERY",
        "header, HEADER",
        "Header, HEADER",
        "cookie, COOKIE",
        "COOKIE, COOKIE"
    })
    @DisplayName("fromOpenApi parses valid OpenAPI parameter locations case-insensitively")
    void parsesValidLocations(String raw, ParamLocation expected) {
        assertThat(ParamLocation.fromOpenApi(raw)).contains(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "body", "formData", "unknown"})
    @DisplayName("fromOpenApi returns empty for null, blank, or unknown locations")
    void returnsEmptyForInvalidLocations(String raw) {
        assertThat(ParamLocation.fromOpenApi(raw)).isEmpty();
    }

    @Test
    @DisplayName("Enum covers all four OpenAPI 3.x parameter locations")
    void coversAllFourLocations() {
        assertThat(ParamLocation.values())
                .containsExactly(ParamLocation.PATH, ParamLocation.QUERY, ParamLocation.HEADER, ParamLocation.COOKIE);
    }
}
