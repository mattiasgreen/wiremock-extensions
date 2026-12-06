package com.github.mattiasgreen.wiremock.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.common.url.PathParams;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.AdminApiExtension;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.ArrayList;
import java.util.List;

/**
 * Admin API Extension providing endpoints to inspect and ingest OpenAPI specifications
 * and register generated WireMock stubs dynamically.
 *
 * <p>Routes: {@code POST /__admin/openapi/inspect}, {@code POST /__admin/openapi/import}
 */
public class OpenApiAdminEndpoint implements AdminApiExtension {

    public static final String EXTENSION_NAME = "openapi-admin-endpoint";
    private final OpenApiAdminPayloadParser payloadParser = new OpenApiAdminPayloadParser(new ObjectMapper());
    private final OpenApiSpecInspector specInspector = new OpenApiSpecInspector();

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(RequestMethod.POST, "/openapi/inspect", this::handleInspect);
        router.add(RequestMethod.POST, "/openapi/import", this::handleImport);
    }

    private ResponseDefinition handleInspect(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String requestBody = serveEvent.getRequest().getBodyAsString();
        if (requestBody == null || requestBody.isBlank()) {
            return errorResponse(400, "Request body cannot be empty");
        }
        String specContent = payloadParser.extractSpecContent(requestBody);
        try {
            OpenApiSpecInfo info = specInspector.inspect(specContent);
            return jsonResponse(200, Json.write(info));
        } catch (Exception e) {
            return errorResponse(400, e.getMessage());
        }
    }

    private ResponseDefinition handleImport(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String requestBody = serveEvent.getRequest().getBodyAsString();
        if (requestBody == null || requestBody.isBlank()) {
            return errorResponse(400, "Request body cannot be empty");
        }
        OpenApiAdminPayloadParser.ImportPayload payload = payloadParser.parseImportPayload(requestBody);
        try {
            OpenApiStubGenerator generator = new OpenApiStubGenerator(payload.options());
            List<StubMapping> generatedStubs = generator.generateStubs(payload.specContent());
            List<OpenApiImportResult.StubSummary> summaries = registerStubs(admin, generatedStubs);
            OpenApiImportResult result = new OpenApiImportResult(summaries.size(), summaries, List.of());
            return jsonResponse(200, Json.write(result));
        } catch (Exception e) {
            return errorResponse(400, e.getMessage());
        }
    }

    private List<OpenApiImportResult.StubSummary> registerStubs(Admin admin, List<StubMapping> generatedStubs) {
        List<OpenApiImportResult.StubSummary> summaries = new ArrayList<>(generatedStubs.size());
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
        String id = stub.getId() != null ? stub.getId().toString() : null;
        return new OpenApiImportResult.StubSummary(
                id,
                stub.getName(),
                stub.getRequest().getMethod().getName(),
                stub.getRequest().getUrl(),
                stub.getRequest().getUrlPathTemplate(),
                status);
    }

    private ResponseDefinition jsonResponse(int status, String jsonBody) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(jsonBody)
                .build();
    }

    private ResponseDefinition errorResponse(int status, String message) {
        return jsonResponse(status, "{\"error\":" + Json.write(message) + "}");
    }
}
