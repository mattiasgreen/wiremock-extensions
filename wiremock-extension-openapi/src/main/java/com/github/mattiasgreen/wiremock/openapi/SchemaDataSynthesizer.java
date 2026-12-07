package com.github.mattiasgreen.wiremock.openapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.github.mattiasgreen.wiremock.openapi.core.GenerationStrategy;
import com.github.mattiasgreen.wiremock.openapi.core.SchemaPrimitiveSamples;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.examples.Example;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.BooleanSchema;
import io.swagger.v3.oas.models.media.DateSchema;
import io.swagger.v3.oas.models.media.DateTimeSchema;
import io.swagger.v3.oas.models.media.EmailSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.NumberSchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.media.UUIDSchema;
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

    private static final String SCHEMA_REF_PREFIX = "#/components/schemas/";

    private final ObjectMapper objectMapper;
    private final GenerationStrategy.Synthetic syntheticConfig;

    public SchemaDataSynthesizer(OpenApiStubOptions options) {
        this.syntheticConfig = options.strategy() instanceof GenerationStrategy.Synthetic synthetic
                ? synthetic
                : GenerationStrategy.Synthetic.defaults();
        this.objectMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    /**
     * Synthesizes a response body string (typically JSON) for a given MediaType definition.
     */
    public String synthesizeResponseBody(MediaType mediaType, OpenAPI openAPI) {
        if (mediaType == null) {
            return null;
        }

        Object directExample = extractMediaTypeExample(mediaType);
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
        Object directExample = extractParameterExample(param);
        if (directExample != null) {
            return String.valueOf(directExample);
        }
        String schemaValue = synthesizeParameterFromSchema(param.getSchema(), openAPI);
        if (schemaValue != null) {
            return schemaValue;
        }
        return param.getName() != null ? "sample-" + param.getName() : "sample";
    }

    private Object extractMediaTypeExample(MediaType mediaType) {
        if (mediaType.getExample() != null) {
            return mediaType.getExample();
        }
        return firstExampleValue(mediaType.getExamples());
    }

    private Object extractParameterExample(Parameter param) {
        if (param.getExample() != null) {
            return param.getExample();
        }
        return firstExampleValue(param.getExamples());
    }

    private Object firstExampleValue(Map<String, Example> examples) {
        if (examples == null || examples.isEmpty()) {
            return null;
        }
        for (Example ex : examples.values()) {
            if (ex != null && ex.getValue() != null) {
                return ex.getValue();
            }
        }
        return null;
    }

    private String synthesizeParameterFromSchema(Schema<?> rawSchema, OpenAPI openAPI) {
        if (rawSchema == null) {
            return null;
        }
        Schema<?> schema = resolveSchema(rawSchema, openAPI);
        if (schema.getExample() != null) {
            return String.valueOf(schema.getExample());
        }
        if (syntheticConfig.useDefaultValues() && schema.getDefault() != null) {
            return String.valueOf(schema.getDefault());
        }
        return String.valueOf(generatePrimitiveSample(schema));
    }

    private Object synthesizeSchemaValue(Schema<?> rawSchema, OpenAPI openAPI, Set<String> visitedRefs, int depth) {
        if (rawSchema == null || depth > 10) {
            return null;
        }

        Schema<?> schema = resolveSchema(rawSchema, openAPI);
        Object explicitOrDefault = resolveExplicitOrDefault(schema);
        if (explicitOrDefault != null) {
            return explicitOrDefault;
        }
        if (!syntheticConfig.useSyntheticExamples()) {
            return null;
        }
        if (schema.getEnum() != null && !schema.getEnum().isEmpty()) {
            return schema.getEnum().getFirst();
        }
        return synthesizeStructuredOrPrimitive(schema, openAPI, visitedRefs, depth);
    }

    private Object resolveExplicitOrDefault(Schema<?> schema) {
        if (schema.getExample() != null) {
            return schema.getExample();
        }
        if (syntheticConfig.useDefaultValues() && schema.getDefault() != null) {
            return schema.getDefault();
        }
        return null;
    }

    private Object synthesizeStructuredOrPrimitive(
            Schema<?> schema, OpenAPI openAPI, Set<String> visitedRefs, int depth) {
        if (schema instanceof ArraySchema arraySchema) {
            return synthesizeArraySchema(arraySchema, openAPI, visitedRefs, depth);
        }
        if (isObjectSchema(schema)) {
            return synthesizeObjectSchema(schema, openAPI, visitedRefs, depth);
        }
        return generatePrimitiveSample(schema);
    }

    private boolean isObjectSchema(Schema<?> schema) {
        return schema instanceof ObjectSchema
                || (schema.getProperties() != null && !schema.getProperties().isEmpty())
                || "object".equals(schema.getType());
    }

    private List<Object> synthesizeArraySchema(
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
    private Map<String, Object> synthesizeObjectSchema(
            Schema<?> schema, OpenAPI openAPI, Set<String> visitedRefs, int depth) {
        Map<String, Object> obj = new LinkedHashMap<>();
        Map<String, Schema> props = schema.getProperties();
        if (props == null) {
            return obj;
        }
        for (Map.Entry<String, Schema> entry : props.entrySet()) {
            Object propVal = synthesizePropertyValue(entry.getValue(), openAPI, visitedRefs, depth);
            obj.put(entry.getKey(), propVal);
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

    private Object generatePrimitiveSample(Schema<?> schema) {
        return SchemaPrimitiveSamples.sampleFor(resolveType(schema), resolveFormat(schema), schema.getName());
    }

    private String resolveFormat(Schema<?> schema) {
        if (schema.getFormat() != null && !schema.getFormat().isBlank()) {
            return schema.getFormat();
        }
        return switch (schema) {
            case UUIDSchema ignored -> "uuid";
            case DateTimeSchema ignored -> "date-time";
            case DateSchema ignored -> "date";
            case EmailSchema ignored -> "email";
            default -> null;
        };
    }

    private String resolveType(Schema<?> schema) {
        if (schema.getType() != null && !schema.getType().isBlank()) {
            return schema.getType();
        }
        return switch (schema) {
            case IntegerSchema ignored -> "integer";
            case NumberSchema ignored -> "number";
            case BooleanSchema ignored -> "boolean";
            case StringSchema ignored -> "string";
            default -> null;
        };
    }

    @SuppressWarnings("rawtypes")
    private Schema<?> resolveSchema(Schema<?> schema, OpenAPI openAPI) {
        String ref = schema.get$ref();
        if (ref == null || !ref.startsWith(SCHEMA_REF_PREFIX)) {
            return schema;
        }
        if (openAPI == null
                || openAPI.getComponents() == null
                || openAPI.getComponents().getSchemas() == null) {
            return schema;
        }
        String schemaName = ref.substring(SCHEMA_REF_PREFIX.length());
        Schema resolved = openAPI.getComponents().getSchemas().get(schemaName);
        return resolved != null ? resolved : schema;
    }

    private String serializeObject(Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof String str) {
            return SchemaPrimitiveSamples.isJsonContainer(str) ? str.trim() : "\"" + str + "\"";
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            return String.valueOf(obj);
        }
    }
}
