package com.github.mattiasgreen.wiremock.openapi.core;

import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Pure deterministic sample value lookup for primitive OpenAPI schema types and formats.
 */
public final class SchemaPrimitiveSamples {

    private static final Map<String, Object> FORMAT_SAMPLES = Map.of(
            "uuid", "3fa85f64-5717-4562-b3fc-2c963f66afa6",
            "date-time", "2026-10-04T12:00:00Z",
            "date", "2026-10-04",
            "email", "user@example.com",
            "uri", "https://example.com/resource",
            "ipv4", "192.168.1.1");

    private static final Map<String, Object> TYPE_SAMPLES = Map.of("integer", 1, "number", 9.99, "boolean", true);

    private SchemaPrimitiveSamples() {}

    public static Object sampleFor(@Nullable String type, @Nullable String format, @Nullable String schemaName) {
        String normalizedFormat = normalize(format);
        Object formatSample = FORMAT_SAMPLES.get(normalizedFormat);
        if (formatSample != null) {
            return formatSample;
        }

        String normalizedType = normalize(type);
        Object typeSample = TYPE_SAMPLES.get(normalizedType);
        if (typeSample != null) {
            return typeSample;
        }

        if ("string".equals(normalizedType)) {
            return schemaName != null ? schemaName : "string";
        }
        return "sample";
    }

    public static boolean isJsonContainer(String value) {
        String trimmed = value.trim();
        return (trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"));
    }

    private static String normalize(@Nullable String value) {
        return value != null ? value.toLowerCase(Locale.ROOT) : "";
    }
}
