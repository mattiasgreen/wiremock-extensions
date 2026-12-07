package com.github.mattiasgreen.wiremock.openapi.core;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Pure domain rules for OpenAPI stub naming, status filtering, path/query formatting, and
 * upstream proxy URL resolution.
 */
public final class OpenApiStubRules {

    private static final Pattern PATH_PARAM_PATTERN = Pattern.compile("\\{[^}]+}");
    private static final String DEFAULT_PROJECT_NAME = "Ungrouped";

    private OpenApiStubRules() {}

    public static boolean hasPathParameters(String path) {
        return PATH_PARAM_PATTERN.matcher(path).find();
    }

    public static int parseStatusCode(@Nullable String codeStr) {
        if (codeStr == null || "default".equals(codeStr.toLowerCase(Locale.ROOT))) {
            return 200;
        }
        try {
            return Integer.parseInt(codeStr);
        } catch (NumberFormatException e) {
            return 200;
        }
    }

    public static boolean shouldIncludeStatus(GenerationStrategy.Synthetic synthetic, int statusCode) {
        return !synthetic.includeOnlySuccessResponses() || (statusCode >= 200 && statusCode < 300);
    }

    public static String buildSyntheticStubName(
            String method, String path, int statusCode, @Nullable String summary, @Nullable String operationId) {
        String label = firstNonBlank(summary, operationId, path);
        return String.format("[%s %d] %s", method, statusCode, label);
    }

    public static String buildProxyStubName(String method, String path, @Nullable String summary) {
        String label = (summary != null && !summary.isBlank()) ? summary : path;
        return "[PROXY " + method + "] " + label;
    }

    public static String resolveProjectName(@Nullable String targetProject, @Nullable String specTitle) {
        return firstNonBlank(targetProject, specTitle, DEFAULT_PROJECT_NAME);
    }

    public static String resolveProxyBaseUrl(GenerationStrategy.Proxy proxy, List<String> specServerUrls) {
        if (proxy.baseUrl().isPresent()) {
            return proxy.baseUrl().get();
        }
        for (String serverUrl : specServerUrls) {
            if (!serverUrl.isBlank()) {
                return serverUrl;
            }
        }
        throw new IllegalArgumentException("proxyBaseUrl must be specified for PROXY mode");
    }

    public static String substitutePathParam(String path, String paramName, String sampleValue) {
        return path.replace("{" + paramName + "}", sampleValue);
    }

    public static String appendQueryParams(String path, Map<String, String> queryParams) {
        if (queryParams.isEmpty()) {
            return path;
        }
        StringJoiner joiner = new StringJoiner("&", "?", "");
        for (Map.Entry<String, String> entry : queryParams.entrySet()) {
            joiner.add(entry.getKey() + "=" + entry.getValue());
        }
        return path + joiner;
    }

    private static String firstNonBlank(@Nullable String first, @Nullable String second, String fallback) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return fallback;
    }
}
