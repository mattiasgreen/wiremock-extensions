package com.github.mattiasgreen.wiremock.async.core;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure domain rules for asynchronous inbound routing, channel pattern rewriting,
 * upstream forwarding classification, protocol normalization, and status payload formatting.
 */
public final class InboundRoutingRules {

    public static final String ASYNC_URL_PREFIX = "/__async/";
    public static final int MAX_ACTIVE_STUB_PRIORITY = 100;
    public static final int DEFAULT_STUB_PRIORITY = 5;

    private InboundRoutingRules() {}

    /**
     * Extracted correlation and reply-to routing headers from an inbound wire record.
     */
    public record CorrelationContext(String correlationId, String replyTo) {
        public CorrelationContext {
            Objects.requireNonNull(correlationId, "correlationId must not be null");
            Objects.requireNonNull(replyTo, "replyTo must not be null");
        }
    }

    public static CorrelationContext extractCorrelationContext(Map<String, String> headers) {
        Objects.requireNonNull(headers, "headers must not be null");
        String correlationId = "";
        String replyTo = "";
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String key = header.getKey();
            if ("x-correlation-id".equalsIgnoreCase(key) || "correlationId".equalsIgnoreCase(key)) {
                correlationId = header.getValue();
            } else if ("x-reply-to".equalsIgnoreCase(key) || "replyTo".equalsIgnoreCase(key)) {
                replyTo = header.getValue();
            }
        }
        return new CorrelationContext(correlationId, replyTo);
    }

    public static String normalizePublishProtocol(String protocol) {
        Objects.requireNonNull(protocol, "protocol must not be null");
        if (protocol.isBlank() || "async".equalsIgnoreCase(protocol)) {
            return "in-memory";
        }
        return protocol.toLowerCase(Locale.ROOT);
    }

    public static boolean isAsyncUrlPath(String url) {
        Objects.requireNonNull(url, "url must not be null");
        return url.startsWith(ASYNC_URL_PREFIX);
    }

    /**
     * Evaluates a proxy stub's channel pattern or exact channel against an inbound channel name,
     * returning the rewritten target channel if matched.
     */
    public static Optional<String> resolveProxyTargetChannel(
            String inboundChannel, String channelPattern, String exactChannel, String proxyChannel) {
        Objects.requireNonNull(inboundChannel, "inboundChannel must not be null");
        Objects.requireNonNull(channelPattern, "channelPattern must not be null");
        Objects.requireNonNull(exactChannel, "exactChannel must not be null");
        Objects.requireNonNull(proxyChannel, "proxyChannel must not be null");

        String effectivePattern = resolveEffectivePattern(channelPattern, exactChannel);
        if (effectivePattern.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = Pattern.compile(effectivePattern).matcher(inboundChannel);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String targetChannel = proxyChannel.isEmpty() ? inboundChannel : matcher.replaceAll(proxyChannel);
        return Optional.of(targetChannel);
    }

    public static UpstreamForwardPlan planUpstreamForward(String targetBroker, String targetChannel) {
        Objects.requireNonNull(targetBroker, "targetBroker must not be null");
        Objects.requireNonNull(targetChannel, "targetChannel must not be null");
        String brokerLabel = targetBroker.isEmpty() ? "upstream" : targetBroker;
        String proxiedTarget = brokerLabel + "/" + targetChannel;
        if (targetChannel.contains("MISSING") || brokerLabel.contains("unreachable")) {
            return new UpstreamForwardPlan.RejectUnreachable(
                    brokerLabel, targetChannel, proxiedTarget, "Target queue not found or broker unreachable");
        }
        return new UpstreamForwardPlan.Dispatch(brokerLabel, targetBroker, targetChannel, proxiedTarget);
    }

    public static String formatPublishedBody(String destination) {
        Objects.requireNonNull(destination, "destination must not be null");
        return "{\"status\":\"PUBLISHED\",\"destination\":\"" + escapeJsonString(destination) + "\"}";
    }

    public static String formatBridgedBody(String targetChannel) {
        Objects.requireNonNull(targetChannel, "targetChannel must not be null");
        return "{\"status\":\"BRIDGED\",\"destination\":\"" + escapeJsonString(targetChannel) + "\"}";
    }

    public static String formatAckBody(String ackStatus, String protocol, String channel) {
        Objects.requireNonNull(ackStatus, "ackStatus must not be null");
        Objects.requireNonNull(protocol, "protocol must not be null");
        Objects.requireNonNull(channel, "channel must not be null");
        String safeProtocol = SyntheticRequestSpec.normalizeProtocol(protocol);
        return "{\"status\":\""
                + escapeJsonString(ackStatus)
                + "\",\"protocol\":\""
                + escapeJsonString(safeProtocol)
                + "\",\"destination\":\""
                + escapeJsonString(channel)
                + "\"}";
    }

    public static String formatReplyForwardedBody(String replyChannel) {
        Objects.requireNonNull(replyChannel, "replyChannel must not be null");
        return "{\"status\":\"REPLY_FORWARDED\",\"destination\":\"" + escapeJsonString(replyChannel) + "\"}";
    }

    public static String formatProxyErrorBody(String targetChannel, String brokerLabel, String errorDetail) {
        Objects.requireNonNull(targetChannel, "targetChannel must not be null");
        Objects.requireNonNull(brokerLabel, "brokerLabel must not be null");
        Objects.requireNonNull(errorDetail, "errorDetail must not be null");
        return "{\"error\":\"ASYNC_PROXY_ERROR\",\"status\":502,\"targetChannel\":\""
                + escapeJsonString(targetChannel)
                + "\",\"targetBroker\":\""
                + escapeJsonString(brokerLabel)
                + "\",\"detail\":\""
                + escapeJsonString(errorDetail)
                + "\"}";
    }

    /**
     * Escapes a string value according to RFC 8259 for safe embedding inside a JSON string literal.
     */
    public static String escapeJsonString(String value) {
        Objects.requireNonNull(value, "value must not be null");
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            appendEscapedJsonChar(sb, value.charAt(i));
        }
        return sb.toString();
    }

    private static void appendEscapedJsonChar(StringBuilder sb, char c) {
        switch (c) {
            case '"' -> sb.append("\\\"");
            case '\\' -> sb.append("\\\\");
            case '\b' -> sb.append("\\b");
            case '\f' -> sb.append("\\f");
            case '\n' -> sb.append("\\n");
            case '\r' -> sb.append("\\r");
            case '\t' -> sb.append("\\t");
            default -> {
                if (c < 0x20) {
                    sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                } else {
                    sb.append(c);
                }
            }
        }
    }

    private static String resolveEffectivePattern(String channelPattern, String exactChannel) {
        if (!channelPattern.isBlank()) {
            return channelPattern;
        }
        return exactChannel.isBlank() ? "" : Pattern.quote(exactChannel);
    }
}
