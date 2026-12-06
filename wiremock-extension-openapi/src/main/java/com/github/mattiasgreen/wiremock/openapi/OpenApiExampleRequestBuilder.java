package com.github.mattiasgreen.wiremock.openapi;

import com.github.mattiasgreen.wiremock.openapi.core.OpenApiOperationRules;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds ready-to-fire {@code exampleRequest} metadata maps for the Web UI HTTP Tester.
 */
final class OpenApiExampleRequestBuilder {

    private final SchemaDataSynthesizer dataSynthesizer;

    OpenApiExampleRequestBuilder(SchemaDataSynthesizer dataSynthesizer) {
        this.dataSynthesizer = dataSynthesizer;
    }

    Map<String, Object> build(
            String pathTemplate, List<Parameter> parameters, RequestBody requestBody, OpenAPI openAPI) {
        String resolvedPath = pathTemplate;
        Map<String, String> exampleHeaders = new LinkedHashMap<>();
        Map<String, String> exampleQueryParams = new LinkedHashMap<>();

        for (Parameter param : parameters) {
            resolvedPath = applyParameter(param, openAPI, resolvedPath, exampleHeaders, exampleQueryParams);
        }

        String fullPath = OpenApiOperationRules.appendQueryString(resolvedPath, exampleQueryParams);
        String requestBodySample = resolveRequestBodySample(requestBody, openAPI, exampleHeaders);

        Map<String, Object> example = new LinkedHashMap<>();
        example.put("path", fullPath);
        example.put("headers", exampleHeaders);
        example.put("queryParams", exampleQueryParams);
        if (requestBodySample != null) {
            example.put("body", requestBodySample);
        }
        return example;
    }

    private String applyParameter(
            Parameter param,
            OpenAPI openAPI,
            String resolvedPath,
            Map<String, String> exampleHeaders,
            Map<String, String> exampleQueryParams) {
        String paramIn = param.getIn() != null ? param.getIn().toLowerCase(Locale.ROOT) : "";
        String sampleVal = dataSynthesizer.synthesizeParameterValue(param, openAPI);
        if ("path".equals(paramIn)) {
            return resolvedPath.replace("{" + param.getName() + "}", sampleVal);
        }
        if ("query".equals(paramIn) && Boolean.TRUE.equals(param.getRequired())) {
            exampleQueryParams.put(param.getName(), sampleVal);
        } else if ("header".equals(paramIn) && Boolean.TRUE.equals(param.getRequired())) {
            exampleHeaders.put(param.getName(), sampleVal);
        }
        return resolvedPath;
    }

    private String resolveRequestBodySample(
            RequestBody requestBody, OpenAPI openAPI, Map<String, String> exampleHeaders) {
        if (requestBody == null) {
            return null;
        }
        exampleHeaders.putIfAbsent("Content-Type", "application/json");
        return dataSynthesizer.synthesizeRequestBody(requestBody, openAPI);
    }
}
