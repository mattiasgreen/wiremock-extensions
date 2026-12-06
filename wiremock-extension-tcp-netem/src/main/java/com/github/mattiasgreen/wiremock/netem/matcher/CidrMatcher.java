package com.github.mattiasgreen.wiremock.netem.matcher;

import java.util.Arrays;
import java.util.Optional;

/**
 * Pure IPv4/IPv6 literal and CIDR subnet matcher using string and byte arithmetic only.
 * Zero {@code java.net.*} or I/O dependencies.
 */
public final class CidrMatcher {

    private CidrMatcher() {}

    /**
     * Checks if the given client IP literal matches the configured IP literal or CIDR block.
     *
     * @param clientIp   client IPv4 or IPv6 address literal
     * @param configured target IP or CIDR (e.g., {@code "127.0.0.1"}, {@code "10.0.0.0/8"},
     *                   {@code "2001:db8::/32"}). If {@code null} or blank, matches all.
     * @return {@code true} if the client IP matches or if {@code configured} is blank
     */
    public static boolean matches(String clientIp, String configured) {
        if (configured == null || configured.isBlank()) {
            return true;
        }
        Optional<byte[]> clientBytes = IpLiteralParser.parse(clientIp);
        return clientBytes.isPresent() && matches(clientBytes.get(), configured);
    }

    /**
     * Checks if the given raw IP address bytes (4-byte IPv4 or 16-byte IPv6) match the
     * configured IP literal or CIDR block.
     *
     * @param addressBytes raw network-order IP address bytes (length 4 or 16)
     * @param configured   target IP or CIDR. If {@code null} or blank, matches all.
     * @return {@code true} if the address matches or if {@code configured} is blank
     */
    public static boolean matches(byte[] addressBytes, String configured) {
        if (configured == null || configured.isBlank()) {
            return true;
        }
        if (addressBytes == null
                || (addressBytes.length != IpLiteralParser.IPV4_BYTE_LENGTH
                        && addressBytes.length != IpLiteralParser.IPV6_BYTE_LENGTH)) {
            return false;
        }
        String target = configured.trim();
        if (target.indexOf('/') >= 0) {
            return matchesCidr(addressBytes, target);
        }
        Optional<byte[]> targetBytes = IpLiteralParser.parse(target);
        return targetBytes.isPresent() && Arrays.equals(addressBytes, targetBytes.get());
    }

    /**
     * Parses an IPv4 or IPv6 literal into its raw network-order bytes.
     *
     * @param literal IPv4 or IPv6 literal string
     * @return 4-byte (IPv4) or 16-byte (IPv6) array, or empty if the literal is invalid
     */
    public static Optional<byte[]> parseIp(String literal) {
        return IpLiteralParser.parse(literal);
    }

    private static boolean matchesCidr(byte[] addressBytes, String cidr) {
        int slashIdx = cidr.indexOf('/');
        if (slashIdx <= 0 || cidr.indexOf('/', slashIdx + 1) >= 0) {
            return false;
        }
        Optional<byte[]> subnetOpt = IpLiteralParser.parse(cidr.substring(0, slashIdx));
        int prefixLen = parsePrefixLength(cidr.substring(slashIdx + 1).trim());
        if (subnetOpt.isEmpty() || addressBytes.length != subnetOpt.get().length) {
            return false;
        }
        int maxBits = addressBytes.length * 8;
        if (prefixLen < 0 || prefixLen > maxBits) {
            return false;
        }
        return matchesPrefix(addressBytes, subnetOpt.get(), prefixLen);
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

    private static int parsePrefixLength(String raw) {
        if (raw.isEmpty() || raw.length() > 3) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
        }
        return value;
    }
}
