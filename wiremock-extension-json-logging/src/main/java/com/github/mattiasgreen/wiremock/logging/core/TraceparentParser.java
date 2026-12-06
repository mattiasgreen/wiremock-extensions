package com.github.mattiasgreen.wiremock.logging.core;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure parser for W3C {@code traceparent} headers into trace/span identifiers.
 */
public final class TraceparentParser {

    private static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("^00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}$");

    private TraceparentParser() {}

    public record TraceContext(String traceId, String spanId) {}

    public static Optional<TraceContext> parse(String rawHeaderValue) {
        if (rawHeaderValue == null || rawHeaderValue.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = TRACEPARENT_PATTERN.matcher(rawHeaderValue.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }
        return Optional.of(new TraceContext(matcher.group(1), matcher.group(2)));
    }
}
