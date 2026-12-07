package com.github.mattiasgreen.wiremock.openapi.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Typed representation of a synthesized ready-to-fire HTTP example request stored in WireMock
 * stub metadata for the Web UI HTTP Tester.
 */
public record ExampleRequest(
        String path, Map<String, String> headers, Map<String, String> queryParams, Optional<String> body) {

    public ExampleRequest {
        Objects.requireNonNull(path, "path must not be null");
        Objects.requireNonNull(headers, "headers must not be null");
        Objects.requireNonNull(queryParams, "queryParams must not be null");
        Objects.requireNonNull(body, "body must not be null");
        headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        queryParams = Collections.unmodifiableMap(new LinkedHashMap<>(queryParams));
    }

    /**
     * Serializes this typed example request to the map structure expected by WireMock stub metadata.
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("path", path);
        map.put("headers", headers);
        map.put("queryParams", queryParams);
        body.ifPresent(value -> map.put("body", value));
        return Collections.unmodifiableMap(map);
    }
}
