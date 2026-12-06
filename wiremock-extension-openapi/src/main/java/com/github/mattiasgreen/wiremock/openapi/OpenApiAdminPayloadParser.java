package com.github.mattiasgreen.wiremock.openapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * Edge parser for {@link OpenApiAdminEndpoint} request payloads, supporting either raw OpenAPI
 * YAML/JSON documents or wrapped JSON envelopes {@code { "spec": "...", "options": { ... } }}.
 */
final class OpenApiAdminPayloadParser {

    record ImportPayload(String specContent, OpenApiStubOptions options) {}

    private final ObjectMapper objectMapper;

    OpenApiAdminPayloadParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    String extractSpecContent(String requestBody) {
        JsonNode wrapped = tryParseWrappedEnvelope(requestBody);
        return wrapped != null ? wrapped.get("spec").asText() : requestBody;
    }

    ImportPayload parseImportPayload(String requestBody) {
        JsonNode wrapped = tryParseWrappedEnvelope(requestBody);
        if (wrapped == null) {
            return new ImportPayload(requestBody, OpenApiStubOptions.defaults());
        }
        String specContent = wrapped.get("spec").asText();
        OpenApiStubOptions options = parseOptionsNode(wrapped.get("options"));
        return new ImportPayload(specContent, options);
    }

    private JsonNode tryParseWrappedEnvelope(String requestBody) {
        if (!requestBody.trim().startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(requestBody);
            return node.has("spec") && node.get("spec").isTextual() ? node : null;
        } catch (JsonProcessingException ignored) {
            // Not a wrapped JSON envelope; caller treats raw body as OpenAPI YAML or JSON
            return null;
        }
    }

    private OpenApiStubOptions parseOptionsNode(JsonNode opts) {
        if (opts == null || !opts.isObject()) {
            return OpenApiStubOptions.defaults();
        }
        OpenApiStubOptions.Builder builder = OpenApiStubOptions.builder();
        applyBooleanOptions(opts, builder);
        applyModeAndTargets(opts, builder);
        applyAdditionalProxyHeaders(opts.get("additionalProxyHeaders"), builder);
        return builder.build();
    }

    private void applyBooleanOptions(JsonNode opts, OpenApiStubOptions.Builder builder) {
        if (opts.has("includeOnlySuccessResponses")) {
            builder.includeOnlySuccessResponses(
                    opts.get("includeOnlySuccessResponses").asBoolean());
        }
        if (opts.has("matchRequiredQueryParams")) {
            builder.matchRequiredQueryParams(
                    opts.get("matchRequiredQueryParams").asBoolean());
        }
        if (opts.has("matchRequiredHeaders")) {
            builder.matchRequiredHeaders(opts.get("matchRequiredHeaders").asBoolean());
        }
        if (opts.has("useDefaultValues")) {
            builder.useDefaultValues(opts.get("useDefaultValues").asBoolean());
        }
        if (opts.has("useSyntheticExamples")) {
            builder.useSyntheticExamples(opts.get("useSyntheticExamples").asBoolean());
        }
    }

    private void applyModeAndTargets(JsonNode opts, OpenApiStubOptions.Builder builder) {
        if (opts.has("generationMode")) {
            parseGenerationMode(opts.get("generationMode").asText(), builder);
        }
        if (opts.has("proxyBaseUrl") && !opts.get("proxyBaseUrl").isNull()) {
            builder.proxyBaseUrl(opts.get("proxyBaseUrl").asText());
        }
        if (opts.has("targetProject") && !opts.get("targetProject").isNull()) {
            builder.targetProject(opts.get("targetProject").asText());
        }
    }

    private void parseGenerationMode(String rawMode, OpenApiStubOptions.Builder builder) {
        try {
            builder.generationMode(GenerationMode.valueOf(rawMode.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException ignored) {
            // Preserve default generation mode when an unknown mode string is supplied
        }
    }

    private void applyAdditionalProxyHeaders(JsonNode headersNode, OpenApiStubOptions.Builder builder) {
        if (headersNode == null || !headersNode.isObject()) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = headersNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            builder.additionalProxyHeader(entry.getKey(), entry.getValue().asText());
        }
    }
}
