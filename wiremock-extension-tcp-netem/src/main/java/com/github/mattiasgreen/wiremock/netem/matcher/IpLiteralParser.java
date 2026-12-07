package com.github.mattiasgreen.wiremock.netem.matcher;

import java.util.Arrays;

/**
 * Pure, zero-{@code java.net} IPv4 and IPv6 literal parser.
 */
final class IpLiteralParser {

    sealed interface ParsedIp {
        record Valid(byte[] bytes) implements ParsedIp {
            public Valid {
                bytes = bytes.clone();
            }

            @Override
            public byte[] bytes() {
                return bytes.clone();
            }
        }

        record Invalid() implements ParsedIp {}
    }

    private static final ParsedIp INVALID = new ParsedIp.Invalid();

    private IpLiteralParser() {}

    static ParsedIp parse(String literal) {
        String trimmed = literal.trim();
        if (trimmed.isEmpty()) {
            return INVALID;
        }
        if (trimmed.indexOf(':') >= 0) {
            return parseIpv6(stripZoneId(trimmed));
        }
        return parseIpv4(trimmed);
    }

    private static String stripZoneId(String ipv6) {
        int zoneIdx = ipv6.indexOf('%');
        return zoneIdx >= 0 ? ipv6.substring(0, zoneIdx) : ipv6;
    }

    private static ParsedIp parseIpv4(String literal) {
        String[] parts = literal.split("\\.", -1);
        if (parts.length != 4) {
            return INVALID;
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            int octet = parseDecimalOctet(parts[i]);
            if (octet < 0) {
                return INVALID;
            }
            bytes[i] = (byte) octet;
        }
        return new ParsedIp.Valid(bytes);
    }

    private static int parseDecimalOctet(String segment) {
        if (segment.isEmpty() || segment.length() > 3) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (ch < '0' || ch > '9') {
                return -1;
            }
            value = value * 10 + (ch - '0');
        }
        return value <= 255 ? value : -1;
    }

    private static ParsedIp parseIpv6(String literal) {
        String normalized = expandEmbeddedIpv4(literal);
        if (normalized.isEmpty()) {
            return INVALID;
        }

        int doubleColon = normalized.indexOf("::");
        if (doubleColon < 0) {
            return parseUncompressedIpv6(normalized);
        }
        if (normalized.indexOf("::", doubleColon + 2) >= 0) {
            return INVALID;
        }
        return parseCompressedIpv6(normalized, doubleColon);
    }

    private static String expandEmbeddedIpv4(String literal) {
        if (literal.indexOf('.') < 0) {
            return literal;
        }
        int lastColon = literal.lastIndexOf(':');
        if (lastColon < 0) {
            return "";
        }
        ParsedIp v4 = parseIpv4(literal.substring(lastColon + 1));
        if (!(v4 instanceof ParsedIp.Valid valid)) {
            return "";
        }
        byte[] b = valid.bytes();
        int hi = ((b[0] & 0xFF) << 8) | (b[1] & 0xFF);
        int lo = ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
        return literal.substring(0, lastColon + 1) + Integer.toHexString(hi) + ":" + Integer.toHexString(lo);
    }

    private static ParsedIp parseUncompressedIpv6(String literal) {
        int[] groups = parseHextetGroups(literal);
        if (groups.length != 8) {
            return INVALID;
        }
        return new ParsedIp.Valid(toIpv6Bytes(groups));
    }

    private static ParsedIp parseCompressedIpv6(String literal, int doubleColon) {
        String leftPart = literal.substring(0, doubleColon);
        String rightPart = literal.substring(doubleColon + 2);

        int[] left = leftPart.isEmpty() ? new int[0] : parseHextetGroups(leftPart);
        int[] right = rightPart.isEmpty() ? new int[0] : parseHextetGroups(rightPart);

        if ((!leftPart.isEmpty() && left.length == 0) || (!rightPart.isEmpty() && right.length == 0)) {
            return INVALID;
        }
        if (left.length + right.length >= 8) {
            return INVALID;
        }

        int[] groups = new int[8];
        Arrays.fill(groups, 0);
        System.arraycopy(left, 0, groups, 0, left.length);
        System.arraycopy(right, 0, groups, 8 - right.length, right.length);
        return new ParsedIp.Valid(toIpv6Bytes(groups));
    }

    private static int[] parseHextetGroups(String part) {
        String[] segments = part.split(":", -1);
        int[] values = new int[segments.length];
        for (int i = 0; i < segments.length; i++) {
            int hextet = parseHextet(segments[i]);
            if (hextet < 0) {
                return new int[0];
            }
            values[i] = hextet;
        }
        return values;
    }

    private static int parseHextet(String segment) {
        if (segment.isEmpty() || segment.length() > 4) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < segment.length(); i++) {
            int digit = Character.digit(segment.charAt(i), 16);
            if (digit < 0) {
                return -1;
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    private static byte[] toIpv6Bytes(int[] groups) {
        byte[] bytes = new byte[16];
        for (int i = 0; i < 8; i++) {
            bytes[i * 2] = (byte) ((groups[i] >>> 8) & 0xFF);
            bytes[i * 2 + 1] = (byte) (groups[i] & 0xFF);
        }
        return bytes;
    }
}
