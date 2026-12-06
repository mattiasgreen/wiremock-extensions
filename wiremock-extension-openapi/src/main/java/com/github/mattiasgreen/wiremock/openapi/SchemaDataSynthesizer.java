package com.github.mattiasgreen.wiremock.openapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.github.mattiasgreen.wiremock.openapi.core.OpenApiSchemaHelpers;
import com.github.mattiasgreen.wiremock.openapi.core.PrimitiveSchemaSampler;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Synthesizes sample JSON data from OpenAPI MediaType and Schema definitions
 * following the Priority 1-3 hierarchy:
 * 1. Priority 1: Explicit example / examples defined on MediaType or Schema.
 * 2. Priority 2: Default values defined in Schema properties.
 * 3. Priority 3: Synthetic generation based on types and formats.
 */
public class SchemaDataSynthesizer {

    private static final int MAX_SYNTHESIS_DEPTH = 10;

    private final ObjectMapper objectMapper;
    private final OpenApiStubOptions options;

    public SchemaDataSynthesizer(OpenApiStubOptions options) {
        this.options = options;
        this.objectMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    /**
     * Synthesizes a response body string (typically JSON) for a given MediaType definition.
     */
    public String synthesizeResponseBody(MediaType mediaType, OpenAPI openAPI) {
        if (mediaType == null) {
            return null;
        }

        Object directExample = resolveMediaTypeExample(mediaType);
        if (directExample != null) {
            return serializeObject(directExample);
        }

        Schema<?> schema = mediaType.getSchema();
        if (schema == null) {
            return null;
        }

        Object sampleData = synthesizeSchemaValue(schema, openAPI, new HashSet<>(), 0);
        return serializeObject(sampleData);
    }

    /**
     * Synthesizes a request body string for an OpenAPI RequestBody definition.
     */
    public String synthesizeRequestBody(RequestBody requestBody, OpenAPI openAPI) {
        if (requestBody == null
                || requestBody.getContent() == null
                || requestBody.getContent().isEmpty()) {
            return null;
        }

        MediaType mediaType = requestBody.getContent().get("application/json");
        if (mediaType == null) {
            mediaType = requestBody.getContent().values().iterator().next();
        }

        return synthesizeResponseBody(mediaType, openAPI);
    }

    /**
     * Synthesizes a single parameter value (for path or query parameter replacement).
     */
    public String synthesizeParameterValue(Parameter param, OpenAPI openAPI) {
        if (param == null) {
            return "";
        }
        Object directExample = resolveParameterExample(param);
        if (directExample != null) {
            return String.valueOf(directExample);
        }
        Object schemaSample = resolveParameterSchemaSample(param.getSchema(), openAPI);
        if (schemaSample != null) {
            return String.valueOf(schemaSample);
        }
        return param.getName() != null ? "sample-" + param.getName() : "sample";
    }

    private Object resolveMediaTypeExample(MediaType mediaType) {
        if (mediaType.getExample() != null) {
            return mediaType.getExample();
        }
        return OpenApiSchemaHelpers.firstExampleValue(mediaType.getExamples());
    }

    private Object resolveParameterExample(Parameter param) {
        if (param.getExample() != null) {
            return param.getExample();
        }
        return OpenApiSchemaHelpers.firstExampleValue(param.getExamples());
    }

    private Object resolveParameterSchemaSample(Schema<?> rawSchema, OpenAPI openAPI) {
        if (rawSchema == null) {
            return null;
        }
        Schema<?> schema = OpenApiSchemaHelpers.resolveSchema(rawSchema, openAPI);
        Object explicit = resolveExplicitSchemaValue(schema);
        return explicit != null ? explicit : PrimitiveSchemaSampler.sample(schema);
    }

    private Object resolveExplicitSchemaValue(Schema<?> schema) {
        if (schema.getExample() != null) {
            return schema.getExample();
        }
        if (options.useDefaultValues() && schema.getDefault() != null) {
            return schema.getDefault();
        }
        return null;
    }

    private Object synthesizeSchemaValue(Schema<?> rawSchema, OpenAPI openAPI, Set<String> visitedRefs, int depth) {
        if (rawSchema == null || depth > MAX_SYNTHESIS_DEPTH) {
            return null;
        }

        Schema<?> schema = OpenApiSchemaHelpers.resolveSchema(rawSchema, openAPI);
        Object explicit = resolveExplicitSchemaValue(schema);
        if (explicit != null) {
            return explicit;
        }
        if (!options.useSyntheticExamples()) {
            return null;
        }
        if (schema.getEnum() != null && !schema.getEnum().isEmpty()) {
            return schema.getEnum().getFirst();
        }
        return synthesizeStructuredOrPrimitive(schema, openAPI, visitedRefs, depth);
    }

    private Object synthesizeStructuredOrPrimitive(
            Schema<?> schema, OpenAPI openAPI, Set<String> visitedRefs, int depth) {
        if (schema instanceof ArraySchema arraySchema) {
            return synthesizeArrayValue(arraySchema, openAPI, visitedRefs, depth);
        }
        if (OpenApiSchemaHelpers.isObjectSchema(schema)) {
            return synthesizeObjectValue(schema, openAPI, visitedRefs, depth);
        }
        return PrimitiveSchemaSampler.sample(schema);
    }

    private List<Object> synthesizeArrayValue(
            ArraySchema arraySchema, OpenAPI openAPI, Set<String> visitedRefs, int depth) {
        List<Object> items = new ArrayList<>();
        Schema<?> itemsSchema = arraySchema.getItems();
        if (itemsSchema != null) {
            Object item = synthesizeSchemaValue(itemsSchema, openAPI, visitedRefs, depth + 1);
            if (item != null) {
                items.add(item);
            }
        }
        return items;
    }

    @SuppressWarnings("rawtypes")
    private Map<String, Object> synthesizeObjectValue(
            Schema<?> schema, OpenAPI openAPI, Set<String> visitedRefs, int depth) {
        Map<String, Object> obj = new LinkedHashMap<>();
        Map<String, Schema> props = schema.getProperties();
        if (props == null) {
            return obj;
        }
        for (Map.Entry<String, Schema> entry : props.entrySet()) {
            obj.put(entry.getKey(), synthesizePropertyValue(entry.getValue(), openAPI, visitedRefs, depth));
        }
        return obj;
    }

    private Object synthesizePropertyValue(Schema<?> propSchema, OpenAPI openAPI, Set<String> visitedRefs, int depth) {
        if (propSchema == null || propSchema.get$ref() == null) {
            return synthesizeSchemaValue(propSchema, openAPI, visitedRefs, depth + 1);
        }
        String ref = propSchema.get$ref();
        if (!visitedRefs.add(ref)) {
            return null;
        }
        try {
            return synthesizeSchemaValue(propSchema, openAPI, visitedRefs, depth + 1);
        } finally {
            visitedRefs.remove(ref);
        }
    }

    private String serializeObject(Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof String str) {
            return serializeStringValue(str);
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            return String.valueOf(obj);
        }
    }

    private static String serializeStringValue(String str) {
        String trimmed = str.trim();
        boolean alreadyJson = (trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"));
        return alreadyJson ? trimmed : "\"" + str + "\"";
    }
}
