package com.github.mattiasgreen.wiremock.logging.core;

import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Pure redaction and sanitization rules for HTTP headers, MDC values, JSON log lines, and bodies.
 */
public final class HeaderRedactor {

    public static final String REDACTED = "[REDACTED]";
    public static final int MAX_MDC_VALUE_LENGTH = 512;

    private static final int BINARY_SNIFF_LIMIT = 512;

    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key", "api-key", "x-auth-token");

    private static final Set<String> RESERVED_JSON_KEYS = Set.of(
            "timestamp",
            "event",
            "duration_ms",
            "durationms",
            "matched",
            "trace_id",
            "traceid",
            "span_id",
            "spanid",
            "stub_id",
            "stubid",
            "stub_name",
            "stubname",
            "request",
            "response",
            "traffic_type",
            "traffictype",
            "protocol",
            "target_upstream",
            "targetupstream",
            "unmatched_reason",
            "unmatchedreason",
            "status",
            "url",
            "method");

    private static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("^00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}$");

    private HeaderRedactor() {}

    /** Returns {@code true} if the header name carries sensitive credentials or tokens. */
    public static boolean isSensitiveHeader(@Nullable String headerName) {
        if (headerName == null || headerName.isBlank()) {
            return false;
        }
        return SENSITIVE_HEADERS.contains(headerName.trim().toLowerCase(Locale.ROOT));
    }

    /** Redacts the value to {@value #REDACTED} if the header is sensitive; otherwise returns the value. */
    public static String redactHeaderValue(String headerName, String value) {
        return isSensitiveHeader(headerName) ? REDACTED : value;
    }

    /** Returns a new unmodifiable map with all sensitive header values replaced by {@value #REDACTED}. */
    public static Map<String, String> redactHeaders(Map<String, String> headers) {
        if (headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> redacted = new LinkedHashMap<>(headers.size());
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            redacted.put(key, redactHeaderValue(key, value));
        }
        return Collections.unmodifiableMap(redacted);
    }

    /**
     * Strips line-breaking characters ({@code \r}, {@code \n}, {@code \u2028}, {@code \u2029}) from
     * an MDC value and caps its length to {@value #MAX_MDC_VALUE_LENGTH} characters.
     */
    public static String sanitizeMdcValue(@Nullable String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(value.length(), MAX_MDC_VALUE_LENGTH));
        for (int i = 0; i < value.length() && sb.length() < MAX_MDC_VALUE_LENGTH; i++) {
            char c = value.charAt(i);
            if (!isLineBreak(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Replaces line-breaking characters ({@code \r}, {@code \n}, {@code \u2028}, {@code \u2029})
     * with spaces so serialized JSON log events remain strictly single-line.
     */
    public static String sanitizeJsonLine(@Nullable String json) {
        if (json == null || json.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(json.length());
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            sb.append(isLineBreak(c) ? ' ' : c);
        }
        return sb.toString();
    }

    /** Returns {@code true} if the key collides with a reserved top-level JSON schema field. */
    public static boolean isReservedJsonKey(@Nullable String key) {
        if (key == null || key.isBlank()) {
            return true;
        }
        return RESERVED_JSON_KEYS.contains(key.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Filters an MDC map to exclude reserved top-level JSON schema keys and sanitize all retained values.
     */
    public static Map<String, String> filterMdcTags(Map<String, String> mdcContext) {
        if (mdcContext.isEmpty()) {
            return Map.of();
        }
        Map<String, String> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : mdcContext.entrySet()) {
            String key = entry.getKey();
            if (!isReservedJsonKey(key)) {
                filtered.put(key, sanitizeMdcValue(entry.getValue()));
            }
        }
        return Collections.unmodifiableMap(filtered);
    }

    /**
     * Encodes binary payloads (containing null or non-whitespace ASCII control characters within
     * the first {@value #BINARY_SNIFF_LIMIT} bytes) as Base64; otherwise returns {@code bodyAsString}.
     */
    public static @Nullable String encodeSafeBody(byte @Nullable [] bytes, @Nullable String bodyAsString) {
        if (bytes == null || bytes.length == 0) {
            return bodyAsString;
        }
        int limit = Math.min(bytes.length, BINARY_SNIFF_LIMIT);
        for (int i = 0; i < limit; i++) {
            byte b = bytes[i];
            if (isBinaryControlByte(b)) {
                return Base64.getEncoder().encodeToString(bytes);
            }
        }
        return bodyAsString;
    }

    /** Parses a W3C {@code traceparent} header into {@link TraceParent}, or {@code null} if invalid. */
    public static @Nullable TraceParent parseTraceParent(@Nullable String rawTraceParent) {
        if (rawTraceParent == null || rawTraceParent.isBlank()) {
            return null;
        }
        Matcher matcher = TRACEPARENT_PATTERN.matcher(rawTraceParent.trim());
        if (!matcher.matches()) {
            return null;
        }
        return new TraceParent(matcher.group(1), matcher.group(2));
    }

    private static boolean isLineBreak(char c) {
        return c == '\r' || c == '\n' || c == '\u2028' || c == '\u2029';
    }

    private static boolean isBinaryControlByte(byte b) {
        return b == 0 || (b < 32 && b != '\t' && b != '\r' && b != '\n');
    }

    /** Parsed W3C traceparent identifiers. */
    public record TraceParent(String traceId, String spanId) {}
}
