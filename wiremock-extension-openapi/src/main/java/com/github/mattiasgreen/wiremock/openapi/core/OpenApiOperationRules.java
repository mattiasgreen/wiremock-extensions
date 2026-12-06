package com.github.mattiasgreen.wiremock.openapi.core;

import com.github.mattiasgreen.wiremock.openapi.GenerationMode;
import com.github.mattiasgreen.wiremock.openapi.OpenApiStubOptions;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.parameters.Parameter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pure domain rules for OpenAPI operation naming, status filtering, parameter collection,
 * project resolution, and proxy URL selection.
 */
public final class OpenApiOperationRules {

    private static final Pattern PATH_PARAM_PATTERN = Pattern.compile("\\{[^}]+}");

    private OpenApiOperationRules() {}

    public static boolean hasPathParameters(String path) {
        return path != null && PATH_PARAM_PATTERN.matcher(path).find();
    }

    public static boolean isProxyMode(OpenApiStubOptions options) {
        return options.generationMode() == GenerationMode.PROXY
                || (options.proxyBaseUrl() != null && !options.proxyBaseUrl().isBlank());
    }

    public static boolean shouldIncludeStatusCode(OpenApiStubOptions options, int statusCode) {
        return !options.includeOnlySuccessResponses() || (statusCode >= 200 && statusCode < 300);
    }

    public static List<Parameter> collectParameters(PathItem pathItem, Operation operation) {
        List<Parameter> allParams = new ArrayList<>();
        if (pathItem != null && pathItem.getParameters() != null) {
            allParams.addAll(pathItem.getParameters());
        }
        if (operation != null && operation.getParameters() != null) {
            allParams.addAll(operation.getParameters());
        }
        return allParams;
    }

    public static String resolveProject(OpenApiStubOptions options, OpenAPI openAPI) {
        if (options.targetProject() != null && !options.targetProject().isBlank()) {
            return options.targetProject();
        }
        if (openAPI.getInfo() != null && openAPI.getInfo().getTitle() != null) {
            return openAPI.getInfo().getTitle();
        }
        return "Ungrouped";
    }

    public static String resolveProxyBaseUrl(OpenApiStubOptions options, OpenAPI openAPI) {
        String targetBaseUrl = options.proxyBaseUrl();
        if (isBlank(targetBaseUrl)
                && openAPI.getServers() != null
                && !openAPI.getServers().isEmpty()) {
            targetBaseUrl = openAPI.getServers().getFirst().getUrl();
        }
        if (isBlank(targetBaseUrl)) {
            throw new IllegalArgumentException("proxyBaseUrl must be specified for PROXY mode");
        }
        return targetBaseUrl;
    }

    public static String buildSyntheticStubName(Operation operation, String methodName, String path, int statusCode) {
        if (operation.getSummary() != null && !operation.getSummary().isBlank()) {
            return String.format("[%s %d] %s", methodName, statusCode, operation.getSummary());
        }
        if (operation.getOperationId() != null && !operation.getOperationId().isBlank()) {
            return String.format("[%s %d] %s", methodName, statusCode, operation.getOperationId());
        }
        return String.format("[%s %d] %s", methodName, statusCode, path);
    }

    public static String buildProxyStubName(Operation operation, String methodName, String path) {
        String label =
                operation.getSummary() != null && !operation.getSummary().isBlank() ? operation.getSummary() : path;
        return "[PROXY " + methodName + "] " + label;
    }

    public static int parseStatusCode(String codeStr) {
        if (codeStr == null || "default".equals(codeStr.toLowerCase(Locale.ROOT))) {
            return 200;
        }
        try {
            return Integer.parseInt(codeStr);
        } catch (NumberFormatException e) {
            return 200;
        }
    }

    public static String appendQueryString(String path, Map<String, String> queryParams) {
        if (queryParams == null || queryParams.isEmpty()) {
            return path;
        }
        StringBuilder queryBuilder = new StringBuilder(path);
        char separator = '?';
        for (Map.Entry<String, String> entry : queryParams.entrySet()) {
            queryBuilder.append(separator).append(entry.getKey()).append('=').append(entry.getValue());
            separator = '&';
        }
        return queryBuilder.toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
