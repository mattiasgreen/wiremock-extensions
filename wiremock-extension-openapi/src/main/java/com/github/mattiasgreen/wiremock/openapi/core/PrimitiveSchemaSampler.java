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
        Object formatted = sampleByFormat(schema);
        if (formatted != null) {
            return formatted;
        }
        Object typed = sampleByType(schema);
        return typed != null ? typed : "sample";
    }

    private static Object sampleByFormat(Schema<?> schema) {
        String format = schema.getFormat() != null ? schema.getFormat().toLowerCase(Locale.ROOT) : "";
        String byFormatName = FORMAT_SAMPLES.get(format);
        if (byFormatName != null) {
            return byFormatName;
        }
        return sampleByFormattedSubclass(schema);
    }

    private static Object sampleByFormattedSubclass(Schema<?> schema) {
        if (schema instanceof UUIDSchema) {
            return FORMAT_SAMPLES.get("uuid");
        }
        if (schema instanceof DateTimeSchema) {
            return FORMAT_SAMPLES.get("date-time");
        }
        if (schema instanceof DateSchema) {
            return FORMAT_SAMPLES.get("date");
        }
        if (schema instanceof EmailSchema) {
            return FORMAT_SAMPLES.get("email");
        }
        return null;
    }

    private static Object sampleByType(Schema<?> schema) {
        String type = schema.getType() != null ? schema.getType().toLowerCase(Locale.ROOT) : "";
        if (schema instanceof IntegerSchema || "integer".equals(type)) {
            return 1;
        }
        if (schema instanceof NumberSchema || "number".equals(type)) {
            return 9.99;
        }
        if (schema instanceof BooleanSchema || "boolean".equals(type)) {
            return true;
        }
        if (schema instanceof StringSchema || "string".equals(type)) {
            return schema.getName() != null ? schema.getName() : "string";
        }
        return null;
    }
}
