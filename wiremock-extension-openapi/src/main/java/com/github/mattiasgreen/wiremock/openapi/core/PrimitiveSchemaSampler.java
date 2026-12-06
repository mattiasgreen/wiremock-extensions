package com.github.mattiasgreen.wiremock.openapi.core;

import io.swagger.v3.oas.models.media.BooleanSchema;
import io.swagger.v3.oas.models.media.DateSchema;
import io.swagger.v3.oas.models.media.DateTimeSchema;
import io.swagger.v3.oas.models.media.EmailSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.NumberSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.media.UUIDSchema;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Pure deterministic sampler for primitive OpenAPI schema types and formats.
 */
public final class PrimitiveSchemaSampler {

    private static final Map<String, String> FORMAT_SAMPLES = Map.of(
            "uuid", "3fa85f64-5717-4562-b3fc-2c963f66afa6",
            "date-time", "2026-10-04T12:00:00Z",
            "date", "2026-10-04",
            "email", "user@example.com",
            "uri", "https://example.com/resource",
            "ipv4", "192.168.1.1");

    private PrimitiveSchemaSampler() {}

    public static Object sample(Schema<?> schema) {
        return sampleByFormat(schema).or(() -> sampleByType(schema)).orElse("sample");
    }

    private static Optional<Object> sampleByFormat(Schema<?> schema) {
        String format = schema.getFormat() != null ? schema.getFormat().toLowerCase(Locale.ROOT) : "";
        String byFormatName = FORMAT_SAMPLES.get(format);
        if (byFormatName != null) {
            return Optional.of(byFormatName);
        }
        return sampleByFormattedSubclass(schema);
    }

    private static Optional<Object> sampleByFormattedSubclass(Schema<?> schema) {
        if (schema instanceof UUIDSchema) {
            return Optional.ofNullable(FORMAT_SAMPLES.get("uuid"));
        }
        if (schema instanceof DateTimeSchema) {
            return Optional.ofNullable(FORMAT_SAMPLES.get("date-time"));
        }
        if (schema instanceof DateSchema) {
            return Optional.ofNullable(FORMAT_SAMPLES.get("date"));
        }
        if (schema instanceof EmailSchema) {
            return Optional.ofNullable(FORMAT_SAMPLES.get("email"));
        }
        return Optional.empty();
    }

    private static Optional<Object> sampleByType(Schema<?> schema) {
        String type = schema.getType() != null ? schema.getType().toLowerCase(Locale.ROOT) : "";
        if (schema instanceof IntegerSchema || "integer".equals(type)) {
            return Optional.of(1);
        }
        if (schema instanceof NumberSchema || "number".equals(type)) {
            return Optional.of(9.99);
        }
        if (schema instanceof BooleanSchema || "boolean".equals(type)) {
            return Optional.of(true);
        }
        if (schema instanceof StringSchema || "string".equals(type)) {
            return Optional.of(schema.getName() != null ? schema.getName() : "string");
        }
        return Optional.empty();
    }
}
