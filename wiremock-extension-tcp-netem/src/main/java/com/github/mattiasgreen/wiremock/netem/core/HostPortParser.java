package com.github.mattiasgreen.wiremock.netem.core;

import org.jspecify.annotations.Nullable;

/**
 * Pure parser for TCP {@code host:port} endpoints (IPv4, hostnames, and bracketed IPv6).
 */
public final class HostPortParser {

    private static final int MIN_EPHEMERAL_PORT = 0;
    private static final int MIN_UPSTREAM_PORT = 1;
    private static final int MAX_PORT = 65535;

    private HostPortParser() {}

    /**
     * Validated host and TCP port pair.
     */
    public record HostPort(String host, int port) {
        public HostPort {
            if (host.isBlank()) {
                throw new IllegalArgumentException("Host must not be blank");
            }
            if (port < MIN_EPHEMERAL_PORT || port > MAX_PORT) {
                throw new IllegalArgumentException("Port out of range [0, 65535]: " + port);
            }
        }
    }

    /**
     * Parses a required {@code host:port} or {@code [ipv6]:port} upstream endpoint.
     *
     * @param raw raw upstream address string
     * @return parsed {@link HostPort} with port in {@code [1, 65535]}
     * @throws IllegalArgumentException if syntax or port range is invalid
     */
    public static HostPort parseUpstream(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Upstream address must not be blank");
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("[")) {
            return parseBracketedIpv6(trimmed, MIN_UPSTREAM_PORT);
        }
        return parseStandardHostPort(trimmed, MIN_UPSTREAM_PORT);
    }

    /**
     * Parses a listen address ({@code port}, {@code :port}, {@code host:port}, or {@code [ipv6]:port}).
     *
     * @param raw raw listen address string
     * @return listen port in {@code [0, 65535]} (0 denotes ephemeral port)
     * @throws IllegalArgumentException if syntax or port range is invalid
     */
    public static int parseListenPort(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Listen address must not be blank");
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("[")) {
            return parseBracketedIpv6(trimmed, MIN_EPHEMERAL_PORT).port();
        }
        int colonIdx = trimmed.lastIndexOf(':');
        String portStr = colonIdx >= 0 ? trimmed.substring(colonIdx + 1).trim() : trimmed;
        return parsePortValue(portStr, MIN_EPHEMERAL_PORT, raw);
    }

    private static HostPort parseBracketedIpv6(String trimmed, int minPort) {
        int closeBracket = trimmed.indexOf(']');
        if (closeBracket <= 1) {
            throw new IllegalArgumentException("Invalid IPv6 host:port (missing or empty brackets): " + trimmed);
        }
        if (closeBracket + 1 >= trimmed.length() || trimmed.charAt(closeBracket + 1) != ':') {
            throw new IllegalArgumentException("Invalid IPv6 host:port (missing ':port'): " + trimmed);
        }
        String host = trimmed.substring(1, closeBracket).trim();
        String portStr = trimmed.substring(closeBracket + 2).trim();
        if (host.isBlank()) {
            throw new IllegalArgumentException("IPv6 host must not be blank: " + trimmed);
        }
        int port = parsePortValue(portStr, minPort, trimmed);
        return new HostPort(host, port);
    }

    private static HostPort parseStandardHostPort(String trimmed, int minPort) {
        int firstColon = trimmed.indexOf(':');
        int lastColon = trimmed.lastIndexOf(':');
        if (firstColon <= 0 || firstColon != lastColon) {
            throw new IllegalArgumentException("Invalid host:port (expected host:port or [ipv6]:port): " + trimmed);
        }
        String host = trimmed.substring(0, firstColon).trim();
        String portStr = trimmed.substring(firstColon + 1).trim();
        if (host.isBlank()) {
            throw new IllegalArgumentException("Host must not be blank: " + trimmed);
        }
        int port = parsePortValue(portStr, minPort, trimmed);
        return new HostPort(host, port);
    }

    private static int parsePortValue(String portStr, int minPort, String original) {
        if (portStr.isEmpty()) {
            throw new IllegalArgumentException("Missing port in address: " + original);
        }
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid numeric port in address: " + original, e);
        }
        if (port < minPort || port > MAX_PORT) {
            throw new IllegalArgumentException("Port out of range [" + minPort + ", " + MAX_PORT + "]: " + port);
        }
        return port;
    }
}
