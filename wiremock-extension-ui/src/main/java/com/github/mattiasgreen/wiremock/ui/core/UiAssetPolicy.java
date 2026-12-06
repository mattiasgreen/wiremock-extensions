package com.github.mattiasgreen.wiremock.ui.core;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure static-asset path validation, MIME type resolution, and security header policies
 * shared by the embedded UI endpoint and standalone console proxy.
 */
public final class UiAssetPolicy {

    public static final String UI_CSP_HEADER =
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self' http: https:";

    private static final String DEFAULT_CONTENT_TYPE = "text/plain; charset=utf-8";

    private static final Set<String> ROOT_REDIRECT_PATHS = Set.of("", "/", "/ui", "/ui/", "/__admin/ui");

    private static final Map<String, String> EXTENSION_CONTENT_TYPES = Map.of(
            ".html", "text/html; charset=utf-8",
            ".js", "application/javascript; charset=utf-8",
            ".mjs", "application/javascript; charset=utf-8",
            ".css", "text/css; charset=utf-8",
            ".json", "application/json; charset=utf-8",
            ".svg", "image/svg+xml",
            ".png", "image/png",
            ".gif", "image/gif",
            ".ico", "image/x-icon");

    private UiAssetPolicy() {}

    public static boolean isSafeResourcePath(String resourcePath) {
        return resourcePath != null && !resourcePath.contains("..");
    }

    public static String toRelativePath(String resourcePath) {
        if (resourcePath == null) {
            return "";
        }
        return resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
    }

    public static boolean requiresCsp(String resourcePath) {
        return resourcePath != null && resourcePath.endsWith(".html");
    }

    public static boolean isRootRedirectPath(String path) {
        return path == null || ROOT_REDIRECT_PATHS.contains(path);
    }

    public static String normalizeAssetSubPath(String subPath) {
        if (subPath == null || subPath.isEmpty() || "/".equals(subPath)) {
            return "/index.html";
        }
        return subPath;
    }

    public static String resolveContentType(String path) {
        if (path == null) {
            return DEFAULT_CONTENT_TYPE;
        }
        int lastDot = path.lastIndexOf('.');
        if (lastDot < 0) {
            return DEFAULT_CONTENT_TYPE;
        }
        String ext = path.substring(lastDot).toLowerCase(Locale.ROOT);
        return EXTENSION_CONTENT_TYPES.getOrDefault(ext, DEFAULT_CONTENT_TYPE);
    }
}
