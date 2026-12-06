package com.github.mattiasgreen.wiremock.openapi.core;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.examples.Example;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Pure helper utilities for resolving OpenAPI schema references and extracting explicit examples.
 */
public final class OpenApiSchemaHelpers {

    private static final String COMPONENT_SCHEMA_PREFIX = "#/components/schemas/";

    private OpenApiSchemaHelpers() {}

    @SuppressWarnings("rawtypes")
    public static Schema<?> resolveSchema(Schema<?> schema, OpenAPI openAPI) {
        if (schema.get$ref() == null
                || openAPI == null
                || openAPI.getComponents() == null
                || openAPI.getComponents().getSchemas() == null) {
            return schema;
        }
        String ref = schema.get$ref();
        if (!ref.startsWith(COMPONENT_SCHEMA_PREFIX)) {
            return schema;
        }
        String schemaName = ref.substring(COMPONENT_SCHEMA_PREFIX.length());
        Schema resolved = openAPI.getComponents().getSchemas().get(schemaName);
        return resolved != null ? resolved : schema;
    }

    public static @Nullable Object firstExampleValue(@Nullable Map<String, Example> examples) {
        if (examples == null || examples.isEmpty()) {
            return null;
        }
        for (Example example : examples.values()) {
            if (example != null && example.getValue() != null) {
                return example.getValue();
            }
        }
        return null;
    }

    public static boolean isObjectSchema(Schema<?> schema) {
        return schema instanceof ObjectSchema
                || (schema.getProperties() != null && !schema.getProperties().isEmpty())
                || "object".equals(schema.getType());
    }
}
