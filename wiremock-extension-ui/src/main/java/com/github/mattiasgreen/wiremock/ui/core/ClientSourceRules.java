package com.github.mattiasgreen.wiremock.ui.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Pure domain rules for caller source IP literal parsing, loopback detection, and hostname
 * sanitization.
 */
public final class ClientSourceRules {

    private static final Pattern SAFE_SOURCE_PATTERN = Pattern.compile("^[a-zA-Z0-9.:_-]{1,253}$");
    private static final Pattern HOSTNAME_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}$");

    private ClientSourceRules() {}

    public static boolean isLoopbackToken(@Nullable String token) {
        return "127.0.0.1".equals(token)
                || "::1".equals(token)
                || "0:0:0:0:0:0:0:1".equals(token)
                || "localhost".equalsIgnoreCase(token);
    }

    public static String sanitizeHostResult(@Nullable String host) {
        if (host == null) {
            return "";
        }
        String trimmed = host.trim();
        if (trimmed.isEmpty() || !SAFE_SOURCE_PATTERN.matcher(trimmed).matches()) {
            return "";
        }
        return trimmed;
    }

    public static Optional<String> normalizeDirectHostname(@Nullable String token) {
        if (token != null && HOSTNAME_PATTERN.matcher(token).matches() && containsAsciiLetter(token)) {
            return Optional.of(token.toLowerCase(Locale.ROOT));
        }
        return Optional.empty();
    }

    private static boolean containsAsciiLetter(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses an IPv4 or IPv6 literal into its raw network byte representation without triggering DNS.
     */
    public static Optional<byte[]> parseIpLiteral(@Nullable String token) {
        if (token == null || token.isEmpty()) {
            return Optional.empty();
        }
        return token.indexOf(':') >= 0 ? parseIpv6Literal(token) : parseIpv4Literal(token);
    }

    private static Optional<byte[]> parseIpv4Literal(String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 4) {
            return Optional.empty();
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            int octet = parseIpv4Octet(parts[i]);
            if (octet < 0) {
                return Optional.empty();
            }
            bytes[i] = (byte) octet;
        }
        return Optional.of(bytes);
    }

    private static int parseIpv4Octet(String part) {
        if (part.isEmpty() || part.length() > 3 || !isAllAsciiDigits(part)) {
            return -1;
        }
        int val = Integer.parseInt(part);
        return val <= 255 ? val : -1;
    }

    private static boolean isAllAsciiDigits(String part) {
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static Optional<byte[]> parseIpv6Literal(String token) {
        if (!hasOnlyIpv6Chars(token)) {
            return Optional.empty();
        }
        int doubleColonIdx = token.indexOf("::");
        if (doubleColonIdx >= 0 && token.indexOf("::", doubleColonIdx + 2) >= 0) {
            return Optional.empty();
        }
        String headSegment = doubleColonIdx >= 0 ? token.substring(0, doubleColonIdx) : token;
        String tailSegment = doubleColonIdx >= 0 ? token.substring(doubleColonIdx + 2) : "";

        Optional<List<Integer>> headGroups = parseIpv6Groups(headSegment, doubleColonIdx < 0);
        Optional<List<Integer>> tailGroups =
                tailSegment.isEmpty() ? Optional.of(List.of()) : parseIpv6Groups(tailSegment, true);
        if (headGroups.isEmpty() || tailGroups.isEmpty()) {
            return Optional.empty();
        }
        return assembleIpv6Bytes(headGroups.get(), tailGroups.get(), doubleColonIdx >= 0);
    }

    private static Optional<byte[]> assembleIpv6Bytes(
            List<Integer> headGroups, List<Integer> tailGroups, boolean hasCompression) {
        int totalGroups = headGroups.size() + tailGroups.size();
        boolean validCount = hasCompression ? totalGroups < 8 : totalGroups == 8;
        if (!validCount) {
            return Optional.empty();
        }
        byte[] result = new byte[16];
        int outIdx = writeGroups(result, 0, headGroups);
        int zeroGroups = hasCompression ? (8 - totalGroups) : 0;
        writeGroups(result, outIdx + zeroGroups * 2, tailGroups);
        return Optional.of(result);
    }

    private static int writeGroups(byte[] target, int offset, List<Integer> groups) {
        int idx = offset;
        for (int group : groups) {
            target[idx++] = (byte) ((group >>> 8) & 0xFF);
            target[idx++] = (byte) (group & 0xFF);
        }
        return idx;
    }

    private static boolean hasOnlyIpv6Chars(String token) {
        for (int i = 0; i < token.length(); i++) {
            if (!isIpv6Char(token.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIpv6Char(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
    }

    private static Optional<List<Integer>> parseIpv6Groups(String segment, boolean allowTrailingIpv4) {
        if (segment.isEmpty()) {
            return Optional.of(List.of());
        }
        String[] parts = segment.split(":", -1);
        List<Integer> groups = new ArrayList<>(parts.length);
        for (int i = 0; i < parts.length; i++) {
            boolean isLast = i == parts.length - 1;
            if (!appendIpv6Part(parts[i], allowTrailingIpv4 && isLast, groups)) {
                return Optional.empty();
            }
        }
        return Optional.of(groups);
    }

    private static boolean appendIpv6Part(String part, boolean allowIpv4, List<Integer> groups) {
        if (part.isEmpty()) {
            return false;
        }
        if (part.indexOf('.') >= 0) {
            if (!allowIpv4) {
                return false;
            }
            Optional<byte[]> ipv4 = parseIpv4Literal(part);
            if (ipv4.isEmpty()) {
                return false;
            }
            byte[] b = ipv4.get();
            groups.add(((b[0] & 0xFF) << 8) | (b[1] & 0xFF));
            groups.add(((b[2] & 0xFF) << 8) | (b[3] & 0xFF));
            return true;
        }
        if (part.length() > 4) {
            return false;
        }
        groups.add(Integer.parseInt(part, 16));
        return true;
    }
}
