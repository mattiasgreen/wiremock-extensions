package com.github.mattiasgreen.wiremock.ui.core;

import java.util.Locale;
import java.util.Set;

/**
 * Pure URL normalization, forwarded-header target resolution, and hop-by-hop header policies
 * for the headless console reverse proxy.
 */
public final class ProxyTargetResolver {

    private static final Set<String> HOP_BY_HOP_HEADERS = Set.of(
            "connection",
            "content-length",
            "host",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade");

    private ProxyTargetResolver() {}

    public static boolean isForwardableRequestHeader(String headerName) {
        if (headerName == null) {
            return false;
        }
        String lower = headerName.toLowerCase(Locale.ROOT);
        return !HOP_BY_HOP_HEADERS.contains(lower) && !lower.startsWith("x-forwarded-");
    }

    public static boolean isForwardableResponseHeader(String headerName) {
        if (headerName == null) {
            return false;
        }
        return !HOP_BY_HOP_HEADERS.contains(headerName.toLowerCase(Locale.ROOT));
    }

    public static String normalizeUrl(String url) {
        String trimmed = stripTrailingSlashes(url == null ? "" : url.trim());
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return "http://" + trimmed;
        }
        return trimmed;
    }

    public static String resolveTargetBase(
            String forwardedHost, String forwardedProto, String forwardedPrefix, String defaultTargetUrl) {
        if (forwardedHost == null || forwardedHost.isBlank()) {
            return defaultTargetUrl;
        }
        String proto = (forwardedProto != null && !forwardedProto.isBlank())
                ? forwardedProto.trim().toLowerCase(Locale.ROOT)
                : "http";
        String host = stripScheme(stripTrailingSlashes(forwardedHost.trim()));
        String prefix = normalizePrefix(forwardedPrefix);
        return proto + "://" + host + prefix;
    }

    public static String sanitizeErrorMessage(String message) {
        if (message == null) {
            return "Unknown error";
        }
        return message.replace("\r", " ").replace("\n", " ");
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    private static String stripScheme(String host) {
        if (host.startsWith("http://")) {
            return host.substring("http://".length());
        }
        if (host.startsWith("https://")) {
            return host.substring("https://".length());
        }
        return host;
    }

    private static String normalizePrefix(String rawPrefix) {
        String prefix = stripTrailingSlashes(rawPrefix != null ? rawPrefix.trim() : "");
        if (!prefix.isEmpty() && !prefix.startsWith("/")) {
            return "/" + prefix;
        }
        return prefix;
    }
}
