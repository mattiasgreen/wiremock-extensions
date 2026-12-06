package com.github.mattiasgreen.wiremock.netem.matcher;

import java.util.Optional;

/**
 * Pure IPv4 and IPv6 address literal parser using string and byte arithmetic only.
 * Zero {@code java.net.*} or I/O dependencies.
 */
final class IpLiteralParser {

    static final int IPV4_BYTE_LENGTH = 4;
    static final int IPV6_BYTE_LENGTH = 16;

    private IpLiteralParser() {}

    static Optional<byte[]> parse(String literal) {
        if (literal == null || literal.isBlank()) {
            return Optional.empty();
        }
        String trimmed = literal.trim();
        if (trimmed.indexOf(':') >= 0) {
            return parseIpv6(trimmed);
        }
        return parseIpv4(trimmed);
    }

    private static Optional<byte[]> parseIpv4(String literal) {
        String[] parts = literal.split("\\.", -1);
        if (parts.length != IPV4_BYTE_LENGTH) {
            return Optional.empty();
        }
        byte[] result = new byte[IPV4_BYTE_LENGTH];
        for (int i = 0; i < IPV4_BYTE_LENGTH; i++) {
            int octet = parseIpv4Octet(parts[i]);
            if (octet < 0) {
                return Optional.empty();
            }
            result[i] = (byte) octet;
        }
        return Optional.of(result);
    }

    private static int parseIpv4Octet(String part) {
        if (part.isEmpty() || part.length() > 3) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
        }
        return value <= 255 ? value : -1;
    }

    private static Optional<byte[]> parseIpv6(String literal) {
        int zoneIdx = literal.indexOf('%');
        String addr = zoneIdx > 0 ? literal.substring(0, zoneIdx) : literal;
        int compressIdx = addr.indexOf("::");
        if (compressIdx >= 0) {
            return parseCompressedIpv6(addr, compressIdx);
        }
        return parseFullIpv6(addr);
    }

    private static Optional<byte[]> parseCompressedIpv6(String addr, int compressIdx) {
        if (addr.indexOf("::", compressIdx + 2) >= 0) {
            return Optional.empty();
        }
        Optional<byte[]> leftOpt =
                compressIdx == 0 ? Optional.of(new byte[0]) : parseIpv6Segment(addr.substring(0, compressIdx), false);
        Optional<byte[]> rightOpt = compressIdx + 2 == addr.length()
                ? Optional.of(new byte[0])
                : parseIpv6Segment(addr.substring(compressIdx + 2), true);
        if (leftOpt.isEmpty() || rightOpt.isEmpty()) {
            return Optional.empty();
        }
        byte[] left = leftOpt.get();
        byte[] right = rightOpt.get();
        if (left.length + right.length >= IPV6_BYTE_LENGTH) {
            return Optional.empty();
        }
        byte[] result = new byte[IPV6_BYTE_LENGTH];
        System.arraycopy(left, 0, result, 0, left.length);
        System.arraycopy(right, 0, result, IPV6_BYTE_LENGTH - right.length, right.length);
        return Optional.of(result);
    }

    private static Optional<byte[]> parseFullIpv6(String addr) {
        return parseIpv6Segment(addr, true).filter(bytes -> bytes.length == IPV6_BYTE_LENGTH);
    }

    private static Optional<byte[]> parseIpv6Segment(String segment, boolean allowTrailingIpv4) {
        String[] parts = segment.split(":", -1);
        byte[] trailingIpv4 = null;
        int hextetCount = parts.length;
        if (allowTrailingIpv4 && parts[parts.length - 1].indexOf('.') >= 0) {
            Optional<byte[]> ipv4Opt = parseIpv4(parts[parts.length - 1]);
            if (ipv4Opt.isEmpty()) {
                return Optional.empty();
            }
            trailingIpv4 = ipv4Opt.get();
            hextetCount--;
        }
        int totalBytes = hextetCount * 2 + (trailingIpv4 != null ? IPV4_BYTE_LENGTH : 0);
        if (totalBytes > IPV6_BYTE_LENGTH) {
            return Optional.empty();
        }
        return assembleIpv6Segment(parts, hextetCount, trailingIpv4, totalBytes);
    }

    private static Optional<byte[]> assembleIpv6Segment(
            String[] parts, int hextetCount, byte[] trailingIpv4, int totalBytes) {
        byte[] result = new byte[totalBytes];
        for (int i = 0; i < hextetCount; i++) {
            int hextet = parseHextet(parts[i]);
            if (hextet < 0) {
                return Optional.empty();
            }
            result[i * 2] = (byte) (hextet >> 8);
            result[i * 2 + 1] = (byte) hextet;
        }
        if (trailingIpv4 != null) {
            System.arraycopy(trailingIpv4, 0, result, hextetCount * 2, IPV4_BYTE_LENGTH);
        }
        return Optional.of(result);
    }

    private static int parseHextet(String part) {
        if (part.isEmpty() || part.length() > 4) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < part.length(); i++) {
            int digit = hexValue(part.charAt(i));
            if (digit < 0) {
                return -1;
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return 10 + (c - 'a');
        }
        if (c >= 'A' && c <= 'F') {
            return 10 + (c - 'A');
        }
        return -1;
    }
}
