package com.github.mattiasgreen.wiremock.openapi;

import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathTemplate;

import com.github.mattiasgreen.wiremock.openapi.core.ExampleRequest;
import com.github.mattiasgreen.wiremock.openapi.core.GenerationStrategy;
import com.github.mattiasgreen.wiremock.openapi.core.OpenApiStubRules;
import com.github.mattiasgreen.wiremock.openapi.core.ParamLocation;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.Metadata;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import io.swagger.parser.OpenAPIParser;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Core engine to parse OpenAPI 3.0 / 3.1 specifications and synthesize WireMock StubMapping objects.
 */
public class OpenApiStubGenerator {

    private final OpenApiStubOptions options;
    private final SchemaDataSynthesizer dataSynthesizer;

    public OpenApiStubGenerator() {
        this(OpenApiStubOptions.defaults());
    }

    public OpenApiStubGenerator(OpenApiStubOptions options) {
        this.options = Objects.requireNonNull(options, "options must not be null");
        this.dataSynthesizer = new SchemaDataSynthesizer(options);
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

        List<Parameter> allParams = collectParameters(pathItem, operation);
        switch (options.strategy()) {
            case GenerationStrategy.Proxy proxy -> stubs.add(
                    createProxyStub(openAPI, path, method, operation, allParams, proxy));
            case GenerationStrategy.Synthetic synthetic -> addSyntheticStubs(
                    stubs, openAPI, path, method, operation, allParams, synthetic);
        }
    }

    private void addSyntheticStubs(
            List<StubMapping> stubs,
            OpenAPI openAPI,
            String path,
            RequestMethod method,
            Operation operation,
            List<Parameter> allParams,
            GenerationStrategy.Synthetic synthetic) {
        for (Map.Entry<String, ApiResponse> responseEntry :
                operation.getResponses().entrySet()) {
            int statusCode = OpenApiStubRules.parseStatusCode(responseEntry.getKey());
            if (!OpenApiStubRules.shouldIncludeStatus(synthetic, statusCode)) {
                continue;
            }
            stubs.add(createSyntheticStub(
                    openAPI, path, method, operation, allParams, statusCode, responseEntry.getValue()));
        }
    }

    private StubMapping createSyntheticStub(
            OpenAPI openAPI,
            String path,
            RequestMethod method,
            Operation operation,
            List<Parameter> parameters,
            int statusCode,
            ApiResponse apiResponse) {
        RequestPatternBuilder requestBuilder = buildRequestPattern(path, method, parameters);
        ResponseDefinitionBuilder responseBuilder = buildSyntheticResponse(openAPI, statusCode, apiResponse);

        String stubName = OpenApiStubRules.buildSyntheticStubName(
                method.getName(), path, statusCode, operation.getSummary(), operation.getOperationId());
        StubMapping stubMapping = new StubMapping(requestBuilder.build(), responseBuilder.build());
        stubMapping.setId(UUID.randomUUID());
        stubMapping.setName(stubName);

        Metadata.Builder metadataBuilder = buildBaseMetadata(openAPI, path, method, operation, parameters, "synthetic")
                .attr("statusCode", statusCode);
        stubMapping.setMetadata(metadataBuilder.build());
        return stubMapping;
    }

    private StubMapping createProxyStub(
            OpenAPI openAPI,
            String path,
            RequestMethod method,
            Operation operation,
            List<Parameter> parameters,
            GenerationStrategy.Proxy proxy) {
        RequestPatternBuilder requestBuilder = buildRequestPattern(path, method, parameters);
        String targetBaseUrl = OpenApiStubRules.resolveProxyBaseUrl(proxy, extractServerUrls(openAPI));

        ResponseDefinitionBuilder.ProxyResponseDefinitionBuilder responseBuilder =
                ResponseDefinitionBuilder.responseDefinition().proxiedFrom(targetBaseUrl);
        for (Map.Entry<String, String> header : proxy.additionalHeaders().entrySet()) {
            responseBuilder.withAdditionalRequestHeader(header.getKey(), header.getValue());
        }

        String stubName = OpenApiStubRules.buildProxyStubName(method.getName(), path, operation.getSummary());
        StubMapping stubMapping = new StubMapping(requestBuilder.build(), responseBuilder.build());
        stubMapping.setId(UUID.randomUUID());
        stubMapping.setName(stubName);
        stubMapping.setPriority(10);

        Metadata.Builder metadataBuilder = buildBaseMetadata(openAPI, path, method, operation, parameters, "proxy")
                .attr("proxyBaseUrl", targetBaseUrl);
        stubMapping.setMetadata(metadataBuilder.build());
        return stubMapping;
    }

    private RequestPatternBuilder buildRequestPattern(String path, RequestMethod method, List<Parameter> parameters) {
        RequestPatternBuilder requestBuilder = OpenApiStubRules.hasPathParameters(path)
                ? RequestPatternBuilder.newRequestPattern(method, urlPathTemplate(path))
                : RequestPatternBuilder.newRequestPattern(method, urlEqualTo(path));

        for (Parameter param : parameters) {
            applyRequiredParamMatcher(requestBuilder, param);
        }
        return requestBuilder;
    }

    private void applyRequiredParamMatcher(RequestPatternBuilder requestBuilder, Parameter param) {
        if (!Boolean.TRUE.equals(param.getRequired())) {
            return;
        }
        ParamLocation.fromOpenApi(param.getIn()).ifPresent(location -> {
            if (location == ParamLocation.QUERY && options.matchRequiredQueryParams()) {
                requestBuilder.withQueryParam(param.getName(), matching(".+"));
            } else if (location == ParamLocation.HEADER && options.matchRequiredHeaders()) {
                requestBuilder.withHeader(param.getName(), matching(".+"));
            }
        });
    }

    private ResponseDefinitionBuilder buildSyntheticResponse(OpenAPI openAPI, int statusCode, ApiResponse apiResponse) {
        ResponseDefinitionBuilder responseBuilder =
                ResponseDefinitionBuilder.responseDefinition().withStatus(statusCode);
        Map<String, MediaType> content = apiResponse.getContent();
        if (content == null || content.isEmpty()) {
            return responseBuilder;
        }

        Map.Entry<String, MediaType> selected = selectMediaType(content);
        responseBuilder.withHeader("Content-Type", selected.getKey());
        String body = dataSynthesizer.synthesizeResponseBody(selected.getValue(), openAPI);
        if (body != null) {
            responseBuilder.withBody(body);
        }
        return responseBuilder;
    }

    private Map.Entry<String, MediaType> selectMediaType(Map<String, MediaType> content) {
        MediaType jsonMedia = content.get("application/json");
        if (jsonMedia != null) {
            return Map.entry("application/json", jsonMedia);
        }
        return content.entrySet().iterator().next();
    }

    private Metadata.Builder buildBaseMetadata(
            OpenAPI openAPI,
            String path,
            RequestMethod method,
            Operation operation,
            List<Parameter> parameters,
            String mode) {
        String specTitle = openAPI.getInfo() != null ? openAPI.getInfo().getTitle() : null;
        String project = OpenApiStubRules.resolveProjectName(options.targetProject(), specTitle);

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
            metadataBuilder.attr("api", operation.getTags().get(0));
        }

        ExampleRequest exampleRequest = buildExampleRequest(path, parameters, operation.getRequestBody(), openAPI);
        metadataBuilder.attr("exampleRequest", exampleRequest.toMap());
        return metadataBuilder;
    }

    private ExampleRequest buildExampleRequest(
            String pathTemplate, List<Parameter> parameters, RequestBody requestBody, OpenAPI openAPI) {
        String resolvedPath = pathTemplate;
        Map<String, String> exampleHeaders = new LinkedHashMap<>();
        Map<String, String> exampleQueryParams = new LinkedHashMap<>();

        for (Parameter param : parameters) {
            Optional<ParamLocation> location = ParamLocation.fromOpenApi(param.getIn());
            if (location.isEmpty()) {
                continue;
            }
            String sampleVal = dataSynthesizer.synthesizeParameterValue(param, openAPI);
            resolvedPath = applyExampleParameter(
                    resolvedPath, location.get(), param, sampleVal, exampleHeaders, exampleQueryParams);
        }

        resolvedPath = OpenApiStubRules.appendQueryParams(resolvedPath, exampleQueryParams);
        Optional<String> body = synthesizeExampleBody(requestBody, openAPI, exampleHeaders);
        return new ExampleRequest(resolvedPath, exampleHeaders, exampleQueryParams, body);
    }

    private String applyExampleParameter(
            String currentPath,
            ParamLocation location,
            Parameter param,
            String sampleVal,
            Map<String, String> exampleHeaders,
            Map<String, String> exampleQueryParams) {
        return switch (location) {
            case PATH -> OpenApiStubRules.substitutePathParam(currentPath, param.getName(), sampleVal);
            case QUERY -> {
                if (Boolean.TRUE.equals(param.getRequired())) {
                    exampleQueryParams.put(param.getName(), sampleVal);
                }
                yield currentPath;
            }
            case HEADER -> {
                if (Boolean.TRUE.equals(param.getRequired())) {
                    exampleHeaders.put(param.getName(), sampleVal);
                }
                yield currentPath;
            }
            case COOKIE -> currentPath;
        };
    }

    private Optional<String> synthesizeExampleBody(
            RequestBody requestBody, OpenAPI openAPI, Map<String, String> exampleHeaders) {
        if (requestBody == null) {
            return Optional.empty();
        }
        exampleHeaders.putIfAbsent("Content-Type", "application/json");
        return Optional.ofNullable(dataSynthesizer.synthesizeRequestBody(requestBody, openAPI));
    }

    private List<Parameter> collectParameters(PathItem pathItem, Operation operation) {
        List<Parameter> allParams = new ArrayList<>();
        if (pathItem.getParameters() != null) {
            allParams.addAll(pathItem.getParameters());
        }
        if (operation.getParameters() != null) {
            allParams.addAll(operation.getParameters());
        }
        return allParams;
    }

    private List<String> extractServerUrls(OpenAPI openAPI) {
        if (openAPI.getServers() == null) {
            return Collections.emptyList();
        }
        List<String> urls = new ArrayList<>();
        for (Server server : openAPI.getServers()) {
            if (server != null && server.getUrl() != null) {
                urls.add(server.getUrl());
            }
        }
        return urls;
    }
}
