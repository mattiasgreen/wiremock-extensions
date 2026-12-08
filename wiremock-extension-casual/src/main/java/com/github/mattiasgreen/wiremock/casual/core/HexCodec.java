package com.github.mattiasgreen.wiremock.casual.core;

import java.util.Locale;

/**
 * Pure hexadecimal parsing and diagnostic dump formatting utilities.
 */
public final class HexCodec {

    private HexCodec() {}

    /**
     * Parses a hex string tolerating whitespace, commas, and {@code 0x}/{@code 0X} prefixes.
     * Odd-length cleaned hex strings are left-padded with a single {@code 0}.
     */
    public static byte[] fromHexLenient(String hexString) {
        if (hexString.isBlank()) {
            return new byte[0];
        }
        String cleaned = hexString.replaceAll("(?:0x|0X|[^0-9a-fA-F])", "");
        if (cleaned.isEmpty()) {
            return new byte[0];
        }
        if (cleaned.length() % 2 != 0) {
            cleaned = "0" + cleaned;
        }
        return decodeCleanHex(cleaned);
    }

    /**
     * Strictly parses an even-length hexadecimal string containing only {@code [0-9a-fA-F]} characters.
     *
     * @throws IllegalArgumentException if the input contains invalid characters or has odd length
     */
    public static byte[] fromHexStrict(String hexString) {
        String trimmed = hexString.trim();
        if (trimmed.isEmpty()) {
            return new byte[0];
        }
        if (trimmed.length() % 2 != 0) {
            throw new IllegalArgumentException("Hex string must have even length, got " + trimmed.length());
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.digit(trimmed.charAt(i), 16) < 0) {
                throw new IllegalArgumentException("Invalid hexadecimal character at index " + i);
            }
        }
        return decodeCleanHex(trimmed);
    }

    /**
     * Encodes raw bytes as a lowercase hexadecimal string.
     */
    public static String toHexLower(byte[] bytes) {
        if (bytes.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    /**
     * Formats bytes as a canonical multi-line hex dump with byte offsets, hex pairs, and ASCII representation.
     *
     * @throws IllegalArgumentException if {@code maxBytes < 0}
     */
    public static String toCanonicalHexDump(byte[] bytes, int maxBytes) {
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must be >= 0, got: " + maxBytes);
        }
        if (bytes.length == 0) {
            return "<empty>";
        }
        int len = Math.min(bytes.length, maxBytes);
        StringBuilder sb = new StringBuilder();
        for (int offset = 0; offset < len; offset += 16) {
            appendCanonicalRow(sb, bytes, offset, Math.min(16, len - offset));
        }
        if (bytes.length > maxBytes) {
            sb.append(String.format(Locale.ROOT, "... [%d more bytes]%n", bytes.length - maxBytes));
        }
        return sb.toString();
    }

    /**
     * Formats bytes as a concise hex dump for TRACE-level diagnostic logging.
     *
     * @throws IllegalArgumentException if {@code maxBytes < 0}
     */
    public static String toHexDump(byte[] bytes, int maxBytes) {
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must be >= 0, got: " + maxBytes);
        }
        if (bytes.length == 0) {
            return "<empty>";
        }
        int len = Math.min(bytes.length, maxBytes);
        StringBuilder sb = new StringBuilder(len * 3 + 32);
        for (int i = 0; i < len; i++) {
            sb.append(String.format(Locale.ROOT, "%02X ", bytes[i]));
            if ((i + 1) % 16 == 0 && i + 1 < len) {
                sb.append('\n');
            }
        }
        if (bytes.length > maxBytes) {
            sb.append("... [").append(bytes.length - maxBytes).append(" more bytes]");
        }
        return sb.toString();
    }

    private static byte[] decodeCleanHex(String cleaned) {
        byte[] result = new byte[cleaned.length() / 2];
        for (int i = 0; i < cleaned.length(); i += 2) {
            result[i / 2] = (byte) Integer.parseInt(cleaned.substring(i, i + 2), 16);
        }
        return result;
    }

    private static void appendCanonicalRow(StringBuilder sb, byte[] bytes, int offset, int chunk) {
        sb.append(String.format(Locale.ROOT, "%08X  ", offset));
        for (int j = 0; j < 16; j++) {
            sb.append(j < chunk ? String.format(Locale.ROOT, "%02X ", bytes[offset + j]) : "   ");
            if (j == 7) {
                sb.append(' ');
            }
        }
        sb.append(" |");
        for (int j = 0; j < chunk; j++) {
            int val = bytes[offset + j] & 0xFF;
            sb.append(val >= 32 && val < 127 ? (char) val : '.');
        }
        sb.append(String.format(Locale.ROOT, "|%n"));
    }
}
