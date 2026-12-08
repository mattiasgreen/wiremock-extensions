package com.github.mattiasgreen.wiremock.casual.core;

import java.util.Locale;

/**
 * Pure value object representing a validated Casual TCP endpoint ({@code casual://host:port}).
 */
public record CasualEndpointUri(String host, int port) {

    public static final String SCHEME_PREFIX = "casual://";
    public static final int MIN_PORT = 1;
    public static final int MAX_PORT = 65535;

    public CasualEndpointUri {
        String trimmedHost = host.trim();
        if (trimmedHost.isEmpty() || containsWhitespace(trimmedHost)) {
            throw new IllegalArgumentException("Casual endpoint host must be non-blank and contain no whitespace");
        }
        if (port < MIN_PORT || port > MAX_PORT) {
            throw new IllegalArgumentException(
                    "Casual endpoint port must be between " + MIN_PORT + " and " + MAX_PORT + ", got: " + port);
        }
        host = trimmedHost;
    }

    /**
     * Parses a strict {@code casual://host:port} URI without relying on {@code java.net.URI}.
     */
    public static CasualEndpointUri parse(String raw) {
        String trimmed = raw.trim();
        if (!trimmed.toLowerCase(Locale.ROOT).startsWith(SCHEME_PREFIX)) {
            throw new IllegalArgumentException("Casual endpoint URI must start with 'casual://': " + raw);
        }
        String authority = stripTrailingPath(trimmed.substring(SCHEME_PREFIX.length()));
        return parseAuthority(authority, -1);
    }

    /**
     * Parses a Casual endpoint allowing either {@code casual://host:port}, {@code casual://host},
     * {@code host:port}, or {@code host}, applying {@code defaultPort} when no port is specified.
     */
    public static CasualEndpointUri parseFlexible(String raw, int defaultPort) {
        if (defaultPort < MIN_PORT || defaultPort > MAX_PORT) {
            throw new IllegalArgumentException("Default port out of range: " + defaultPort);
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Casual endpoint must not be blank");
        }
        String authority = stripSchemeIfPresent(trimmed);
        return parseAuthority(stripTrailingPath(authority), defaultPort);
    }

    public String toUriString() {
        String formattedHost = host.contains(":") ? "[" + host + "]" : host;
        return SCHEME_PREFIX + formattedHost + ":" + port;
    }

    private static String stripSchemeIfPresent(String trimmed) {
        int schemeIdx = trimmed.indexOf("://");
        if (schemeIdx < 0) {
            return trimmed;
        }
        String scheme = trimmed.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
        if (!"casual".equals(scheme)) {
            throw new IllegalArgumentException("Unsupported Casual endpoint scheme: " + scheme);
        }
        return trimmed.substring(schemeIdx + 3);
    }

    private static String stripTrailingPath(String authority) {
        int slashIdx = authority.indexOf('/');
        return slashIdx >= 0 ? authority.substring(0, slashIdx) : authority;
    }

    private static CasualEndpointUri parseAuthority(String authority, int defaultPort) {
        if (authority.isEmpty()) {
            throw new IllegalArgumentException("Casual endpoint authority must not be empty");
        }
        if (authority.startsWith("[")) {
            return parseBracketedAuthority(authority, defaultPort);
        }
        int colonIdx = authority.lastIndexOf(':');
        if (colonIdx < 0) {
            if (defaultPort < MIN_PORT) {
                throw new IllegalArgumentException("Casual endpoint URI is missing required port: " + authority);
            }
            return new CasualEndpointUri(authority, defaultPort);
        }
        String hostPart = authority.substring(0, colonIdx);
        String portPart = authority.substring(colonIdx + 1);
        return new CasualEndpointUri(hostPart, parsePort(portPart));
    }

    private static CasualEndpointUri parseBracketedAuthority(String authority, int defaultPort) {
        int closeBracket = authority.indexOf(']');
        if (closeBracket <= 1) {
            throw new IllegalArgumentException("Invalid IPv6 host in Casual endpoint: " + authority);
        }
        String hostPart = authority.substring(1, closeBracket);
        String remainder = authority.substring(closeBracket + 1);
        if (remainder.isEmpty()) {
            if (defaultPort < MIN_PORT) {
                throw new IllegalArgumentException("Casual endpoint URI is missing required port: " + authority);
            }
            return new CasualEndpointUri(hostPart, defaultPort);
        }
        if (!remainder.startsWith(":")) {
            throw new IllegalArgumentException("Unexpected characters after IPv6 host: " + authority);
        }
        return new CasualEndpointUri(hostPart, parsePort(remainder.substring(1)));
    }

    private static int parsePort(String portPart) {
        if (portPart.isEmpty()) {
            throw new IllegalArgumentException("Casual endpoint port must not be empty");
        }
        try {
            return Integer.parseInt(portPart);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid Casual endpoint port: " + portPart, e);
        }
    }

    private static boolean containsWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }
}
