package com.github.mattiasgreen.wiremock.netem.matcher;

import java.util.Arrays;
import java.util.Objects;

/**
 * Pure, zero-{@code java.net} IPv4/IPv6 exact address and CIDR subnet matcher.
 */
public final class CidrMatcher {

    private CidrMatcher() {}

    /**
     * Checks if raw IPv4 (4-byte) or IPv6 (16-byte) address bytes match the configured IP literal or CIDR block.
     * Blank {@code configured} values match all addresses.
     */
    public static boolean matches(byte[] addressBytes, String configured) {
        Objects.requireNonNull(addressBytes, "addressBytes must not be null");
        Objects.requireNonNull(configured, "configured must not be null");
        if (configured.isBlank()) {
            return true;
        }
        if (addressBytes.length != 4 && addressBytes.length != 16) {
            return false;
        }
        String target = configured.trim();
        if (target.indexOf('/') >= 0) {
            return matchesCidr(addressBytes, target);
        }
        return IpLiteralParser.parse(target) instanceof IpLiteralParser.ParsedIp.Valid valid
                && Arrays.equals(addressBytes, valid.bytes());
    }

    /**
     * Checks if an IPv4 or IPv6 address literal matches the configured IP literal or CIDR block.
     * Blank {@code configured} values match all valid addresses.
     */
    public static boolean matchesLiteral(String addressLiteral, String configured) {
        Objects.requireNonNull(addressLiteral, "addressLiteral must not be null");
        Objects.requireNonNull(configured, "configured must not be null");
        if (configured.isBlank()) {
            return true;
        }
        if (!(IpLiteralParser.parse(addressLiteral) instanceof IpLiteralParser.ParsedIp.Valid valid)) {
            return false;
        }
        return matches(valid.bytes(), configured);
    }

    private static boolean matchesCidr(byte[] addressBytes, String cidr) {
        String[] parts = cidr.split("/", -1);
        if (parts.length != 2) {
            return false;
        }
        if (!(IpLiteralParser.parse(parts[0]) instanceof IpLiteralParser.ParsedIp.Valid valid)) {
            return false;
        }
        byte[] subnetBytes = valid.bytes();
        if (addressBytes.length != subnetBytes.length) {
            return false;
        }
        int prefixLen = parsePrefixLength(parts[1].trim(), addressBytes.length * 8);
        if (prefixLen < 0) {
            return false;
        }
        return matchesPrefix(addressBytes, subnetBytes, prefixLen);
    }

    private static int parsePrefixLength(String rawPrefix, int maxBits) {
        if (rawPrefix.isEmpty()) {
            return -1;
        }
        try {
            int prefixLen = Integer.parseInt(rawPrefix);
            return (prefixLen >= 0 && prefixLen <= maxBits) ? prefixLen : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static boolean matchesPrefix(byte[] addrBytes, byte[] subnetBytes, int prefixLen) {
        int fullBytes = prefixLen / 8;
        int remainingBits = prefixLen % 8;

        for (int i = 0; i < fullBytes; i++) {
            if (addrBytes[i] != subnetBytes[i]) {
                return false;
            }
        }
        if (remainingBits > 0) {
            int mask = (0xFF << (8 - remainingBits)) & 0xFF;
            return (addrBytes[fullBytes] & mask) == (subnetBytes[fullBytes] & mask);
        }
        return true;
    }
}
