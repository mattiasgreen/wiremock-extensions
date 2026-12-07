package com.github.mattiasgreen.wiremock.openapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.AdminApiExtension;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Admin API Extension providing endpoints to ingest OpenAPI specifications
 * and register generated WireMock stubs dynamically.
 *
 * Route: POST /__admin/openapi/import
 */
public class OpenApiAdminEndpoint implements AdminApiExtension {

    public static final String EXTENSION_NAME = "openapi-admin-endpoint";
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(
                RequestMethod.POST, "/openapi/inspect", (admin, serveEvent, pathParams) -> handleInspect(serveEvent));
        router.add(
                RequestMethod.POST,
                "/openapi/import",
                (admin, serveEvent, pathParams) -> handleImport(admin, serveEvent));
    }

    private ResponseDefinition handleInspect(ServeEvent serveEvent) {
        String requestBody = serveEvent.getRequest().getBodyAsString();
        if (requestBody == null || requestBody.isBlank()) {
            return errorResponse("Request body cannot be empty");
        }

        String specContent = extractSpecContent(requestBody);
        try {
            OpenApiSpecInfo info = new OpenApiSpecInspector().inspect(specContent);
            return jsonResponse(200, Json.write(info));
        } catch (Exception e) {
            return errorResponse(e.getMessage());
        }
    }

    private ResponseDefinition handleImport(Admin admin, ServeEvent serveEvent) {
        String requestBody = serveEvent.getRequest().getBodyAsString();
        if (requestBody == null || requestBody.isBlank()) {
            return errorResponse("Request body cannot be empty");
        }

        ImportPayload payload = parseImportPayload(requestBody);
        try {
            List<StubMapping> generatedStubs =
                    new OpenApiStubGenerator(payload.options()).generateStubs(payload.specContent());
            List<OpenApiImportResult.StubSummary> summaries = registerStubs(admin, generatedStubs);
            OpenApiImportResult result = new OpenApiImportResult(summaries.size(), summaries, List.of());
            return jsonResponse(200, Json.write(result));
        } catch (Exception e) {
            return errorResponse(e.getMessage());
        }
    }

    private List<OpenApiImportResult.StubSummary> registerStubs(Admin admin, List<StubMapping> generatedStubs) {
        List<OpenApiImportResult.StubSummary> summaries = new ArrayList<>();
        for (StubMapping stub : generatedStubs) {
            admin.addStubMapping(stub);
            summaries.add(toStubSummary(stub));
        }
        return summaries;
    }

    private OpenApiImportResult.StubSummary toStubSummary(StubMapping stub) {
        int status = (stub.getResponse() != null && stub.getResponse().getStatus() > 0)
                ? stub.getResponse().getStatus()
                : 200;
        return new OpenApiImportResult.StubSummary(
                stub.getId() != null ? stub.getId().toString() : null,
                stub.getName(),
                stub.getRequest().getMethod().getName(),
                stub.getRequest().getUrl(),
                stub.getRequest().getUrlPathTemplate(),
                status);
    }

    private String extractSpecContent(String requestBody) {
        JsonNode wrapper = tryParseJsonWrapper(requestBody);
        if (wrapper != null) {
            return wrapper.get("spec").asText();
        }
        return requestBody;
    }

    private ImportPayload parseImportPayload(String requestBody) {
        JsonNode wrapper = tryParseJsonWrapper(requestBody);
        if (wrapper == null) {
            return new ImportPayload(requestBody, OpenApiStubOptions.defaults());
        }
        String specContent = wrapper.get("spec").asText();
        JsonNode opts = wrapper.get("options");
        OpenApiStubOptions options =
                (opts != null && opts.isObject()) ? parseOptions(opts) : OpenApiStubOptions.defaults();
        return new ImportPayload(specContent, options);
    }

    private JsonNode tryParseJsonWrapper(String requestBody) {
        if (!requestBody.trim().startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(requestBody);
            return (node.has("spec") && node.get("spec").isTextual()) ? node : null;
        } catch (JsonProcessingException ignored) {
            // Not a wrapped JSON, treat whole body as raw YAML or JSON spec
            return null;
        }
    }

    private OpenApiStubOptions parseOptions(JsonNode opts) {
        OpenApiStubOptions.Builder builder = OpenApiStubOptions.builder();
        applyBooleanOptions(builder, opts);
        applyModeAndProxyOptions(builder, opts);
        return builder.build();
    }

    private void applyBooleanOptions(OpenApiStubOptions.Builder builder, JsonNode opts) {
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

    private void applyModeAndProxyOptions(OpenApiStubOptions.Builder builder, JsonNode opts) {
        if (opts.has("generationMode")) {
            parseGenerationMode(opts.get("generationMode").asText(), builder);
        }
        if (opts.has("proxyBaseUrl") && !opts.get("proxyBaseUrl").isNull()) {
            builder.proxyBaseUrl(opts.get("proxyBaseUrl").asText());
        }
        if (opts.has("targetProject") && !opts.get("targetProject").isNull()) {
            builder.targetProject(opts.get("targetProject").asText());
        }
        if (opts.has("additionalProxyHeaders")
                && opts.get("additionalProxyHeaders").isObject()) {
            applyAdditionalProxyHeaders(builder, opts.get("additionalProxyHeaders"));
        }
    }

    private void parseGenerationMode(String rawMode, OpenApiStubOptions.Builder builder) {
        try {
            builder.generationMode(GenerationMode.valueOf(rawMode.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException ignored) {
            // Keep default generation mode when unknown mode string is provided
        }
    }

    private void applyAdditionalProxyHeaders(OpenApiStubOptions.Builder builder, JsonNode headersNode) {
        Iterator<Map.Entry<String, JsonNode>> fields = headersNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            builder.additionalProxyHeader(entry.getKey(), entry.getValue().asText());
        }
    }

    private ResponseDefinition jsonResponse(int status, String body) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(body)
                .build();
    }

    private ResponseDefinition errorResponse(String message) {
        return jsonResponse(400, "{\"error\":" + Json.write(message) + "}");
    }

    private record ImportPayload(String specContent, OpenApiStubOptions options) {}
}
