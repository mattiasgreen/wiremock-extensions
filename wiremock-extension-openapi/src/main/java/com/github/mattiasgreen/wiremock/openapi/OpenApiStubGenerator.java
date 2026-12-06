package com.github.mattiasgreen.wiremock.openapi;

import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathTemplate;

import com.github.mattiasgreen.wiremock.openapi.core.OpenApiOperationRules;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.Metadata;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import io.swagger.parser.OpenAPIParser;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Core engine to parse OpenAPI 3.0 / 3.1 specifications and synthesize WireMock StubMapping objects.
 */
public class OpenApiStubGenerator {

    private final OpenApiStubOptions options;
    private final SchemaDataSynthesizer dataSynthesizer;
    private final OpenApiExampleRequestBuilder exampleRequestBuilder;

    public OpenApiStubGenerator() {
        this(OpenApiStubOptions.defaults());
    }

    public OpenApiStubGenerator(OpenApiStubOptions options) {
        this.options = Objects.requireNonNull(options, "options must not be null");
        this.dataSynthesizer = new SchemaDataSynthesizer(options);
        this.exampleRequestBuilder = new OpenApiExampleRequestBuilder(this.dataSynthesizer);
    }

    /**
     * Parses OpenAPI content (YAML or JSON) and generates WireMock stubs.
     *
     * @param specContent Raw OpenAPI YAML or JSON specification string
     * @return List of synthesized WireMock StubMappings
     */
    public List<StubMapping> generateStubs(String specContent) {
        Objects.requireNonNull(specContent, "specContent must not be null");

        ParseOptions parseOptions = new ParseOptions();
        parseOptions.setResolve(true);
        parseOptions.setResolveFully(true);

        SwaggerParseResult parseResult = new OpenAPIParser().readContents(specContent, null, parseOptions);
        OpenAPI openAPI = parseResult.getOpenAPI();

        if (openAPI == null || openAPI.getPaths() == null) {
            if (parseResult.getMessages() != null && !parseResult.getMessages().isEmpty()) {
                throw new IllegalArgumentException(
                        "Failed to parse OpenAPI spec: " + String.join(", ", parseResult.getMessages()));
            }
            return Collections.emptyList();
        }

        return generateStubs(openAPI);
    }

    /**
     * Generates WireMock stubs from an already parsed OpenAPI object model.
     */
    public List<StubMapping> generateStubs(OpenAPI openAPI) {
        List<StubMapping> stubs = new ArrayList<>();
        if (openAPI.getPaths() == null) {
            return stubs;
        }
        for (Map.Entry<String, PathItem> pathEntry : openAPI.getPaths().entrySet()) {
            processPathItem(stubs, openAPI, pathEntry.getKey(), pathEntry.getValue());
        }
        return stubs;
    }

    private void processPathItem(List<StubMapping> stubs, OpenAPI openAPI, String path, PathItem pathItem) {
        processOperation(stubs, openAPI, path, RequestMethod.GET, pathItem.getGet(), pathItem);
        processOperation(stubs, openAPI, path, RequestMethod.POST, pathItem.getPost(), pathItem);
        processOperation(stubs, openAPI, path, RequestMethod.PUT, pathItem.getPut(), pathItem);
        processOperation(stubs, openAPI, path, RequestMethod.DELETE, pathItem.getDelete(), pathItem);
        processOperation(stubs, openAPI, path, RequestMethod.PATCH, pathItem.getPatch(), pathItem);
        processOperation(stubs, openAPI, path, RequestMethod.HEAD, pathItem.getHead(), pathItem);
        processOperation(stubs, openAPI, path, RequestMethod.OPTIONS, pathItem.getOptions(), pathItem);
        processOperation(stubs, openAPI, path, RequestMethod.TRACE, pathItem.getTrace(), pathItem);
    }

    private void processOperation(
            List<StubMapping> stubs,
            OpenAPI openAPI,
            String path,
            RequestMethod method,
            Operation operation,
            PathItem pathItem) {
        if (operation == null || operation.getResponses() == null) {
            return;
        }
        List<Parameter> allParams = OpenApiOperationRules.collectParameters(pathItem, operation);
        if (OpenApiOperationRules.isProxyMode(options)) {
            stubs.add(createProxyStub(openAPI, path, method, operation, allParams));
            return;
        }
        addSyntheticStubs(stubs, openAPI, path, method, operation, allParams);
    }

    private void addSyntheticStubs(
            List<StubMapping> stubs,
            OpenAPI openAPI,
            String path,
            RequestMethod method,
            Operation operation,
            List<Parameter> parameters) {
        for (Map.Entry<String, ApiResponse> responseEntry :
                operation.getResponses().entrySet()) {
            int statusCode = OpenApiOperationRules.parseStatusCode(responseEntry.getKey());
            if (OpenApiOperationRules.shouldIncludeStatusCode(options, statusCode)) {
                stubs.add(
                        createStub(openAPI, path, method, operation, parameters, statusCode, responseEntry.getValue()));
            }
        }
    }

    private StubMapping createStub(
            OpenAPI openAPI,
            String path,
            RequestMethod method,
            Operation operation,
            List<Parameter> parameters,
            int statusCode,
            ApiResponse apiResponse) {
        RequestPatternBuilder requestBuilder = buildRequestPattern(path, method, parameters);
        ResponseDefinition response = buildSyntheticResponse(statusCode, apiResponse, openAPI);

        StubMapping stubMapping = new StubMapping(requestBuilder.build(), response);
        stubMapping.setId(UUID.randomUUID());
        stubMapping.setName(
                OpenApiOperationRules.buildSyntheticStubName(operation, method.getName(), path, statusCode));

        Metadata.Builder metadata = buildCommonMetadata(openAPI, path, method, operation, parameters, "synthetic")
                .attr("statusCode", statusCode);
        stubMapping.setMetadata(metadata.build());
        return stubMapping;
    }

    private StubMapping createProxyStub(
            OpenAPI openAPI, String path, RequestMethod method, Operation operation, List<Parameter> parameters) {
        RequestPatternBuilder requestBuilder = buildRequestPattern(path, method, parameters);
        String targetBaseUrl = OpenApiOperationRules.resolveProxyBaseUrl(options, openAPI);
        ResponseDefinition response = buildProxyResponse(targetBaseUrl);

        StubMapping stubMapping = new StubMapping(requestBuilder.build(), response);
        stubMapping.setId(UUID.randomUUID());
        stubMapping.setName(OpenApiOperationRules.buildProxyStubName(operation, method.getName(), path));
        stubMapping.setPriority(10);

        Metadata.Builder metadata = buildCommonMetadata(openAPI, path, method, operation, parameters, "proxy")
                .attr("proxyBaseUrl", targetBaseUrl);
        stubMapping.setMetadata(metadata.build());
        return stubMapping;
    }

    private RequestPatternBuilder buildRequestPattern(String path, RequestMethod method, List<Parameter> parameters) {
        RequestPatternBuilder requestBuilder = OpenApiOperationRules.hasPathParameters(path)
                ? RequestPatternBuilder.newRequestPattern(method, urlPathTemplate(path))
                : RequestPatternBuilder.newRequestPattern(method, urlEqualTo(path));
        for (Parameter param : parameters) {
            applyRequiredParameterMatcher(requestBuilder, param);
        }
        return requestBuilder;
    }

    private void applyRequiredParameterMatcher(RequestPatternBuilder requestBuilder, Parameter param) {
        if (!Boolean.TRUE.equals(param.getRequired())) {
            return;
        }
        String paramIn = param.getIn() != null ? param.getIn().toLowerCase(Locale.ROOT) : "";
        if ("query".equals(paramIn) && options.matchRequiredQueryParams()) {
            requestBuilder.withQueryParam(param.getName(), matching(".+"));
        } else if ("header".equals(paramIn) && options.matchRequiredHeaders()) {
            requestBuilder.withHeader(param.getName(), matching(".+"));
        }
    }

    private ResponseDefinition buildSyntheticResponse(int statusCode, ApiResponse apiResponse, OpenAPI openAPI) {
        ResponseDefinitionBuilder responseBuilder =
                ResponseDefinitionBuilder.responseDefinition().withStatus(statusCode);
        Map.Entry<String, MediaType> selectedMedia = selectResponseMediaType(apiResponse);
        if (selectedMedia != null) {
            responseBuilder.withHeader("Content-Type", selectedMedia.getKey());
            String body = dataSynthesizer.synthesizeResponseBody(selectedMedia.getValue(), openAPI);
            if (body != null) {
                responseBuilder.withBody(body);
            }
        }
        return responseBuilder.build();
    }

    private Map.Entry<String, MediaType> selectResponseMediaType(ApiResponse apiResponse) {
        if (apiResponse.getContent() == null || apiResponse.getContent().isEmpty()) {
            return null;
        }
        MediaType jsonMedia = apiResponse.getContent().get("application/json");
        if (jsonMedia != null) {
            return Map.entry("application/json", jsonMedia);
        }
        return apiResponse.getContent().entrySet().iterator().next();
    }

    private ResponseDefinition buildProxyResponse(String targetBaseUrl) {
        ResponseDefinitionBuilder.ProxyResponseDefinitionBuilder responseBuilder =
                ResponseDefinitionBuilder.responseDefinition().proxiedFrom(targetBaseUrl);
        for (Map.Entry<String, String> header : options.additionalProxyHeaders().entrySet()) {
            responseBuilder.withAdditionalRequestHeader(header.getKey(), header.getValue());
        }
        return responseBuilder.build();
    }

    private Metadata.Builder buildCommonMetadata(
            OpenAPI openAPI,
            String path,
            RequestMethod method,
            Operation operation,
            List<Parameter> parameters,
            String mode) {
        String project = OpenApiOperationRules.resolveProject(options, openAPI);
        Metadata.Builder metadataBuilder = Metadata.metadata()
                .attr("source", "openapi")
                .attr("mode", mode)
                .attr("path", path)
                .attr("method", method.getName())
                .attr("project", project);

        if (operation.getOperationId() != null) {
            metadataBuilder.attr("operationId", operation.getOperationId());
        }
        if (operation.getTags() != null && !operation.getTags().isEmpty()) {
            metadataBuilder.attr("tags", operation.getTags());
            metadataBuilder.attr("api", operation.getTags().getFirst());
        }

        Map<String, Object> exampleRequest =
                exampleRequestBuilder.build(path, parameters, operation.getRequestBody(), openAPI);
        metadataBuilder.attr("exampleRequest", exampleRequest);
        return metadataBuilder;
    }
}
