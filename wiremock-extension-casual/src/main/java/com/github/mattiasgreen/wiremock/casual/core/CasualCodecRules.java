package com.github.mattiasgreen.wiremock.casual.core;

import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import se.laz.casual.api.buffer.type.fielded.FieldType;

/**
 * Pure encoding, decoding, null-termination, and JSON escaping rules for Casual XATMI payloads.
 */
public final class CasualCodecRules {

    public static final String FIELD_KEY_PREFIX = "FLD_";

    private CasualCodecRules() {}

    /**
     * Strips any trailing C-style null terminator characters ({@code '\0'}) from a decoded string.
     */
    public static String stripTrailingNulls(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '\0') {
            end--;
        }
        return end == text.length() ? text : text.substring(0, end);
    }

    /**
     * Ensures a CSTRING payload ends with a single null terminator ({@code '\0'}).
     */
    public static String ensureTrailingNull(String text) {
        return text.endsWith("\0") ? text : text + "\0";
    }

    /**
     * Parses a schema-less fielded key of the form {@code FLD_<digits>} into its numeric field ID.
     */
    public static Optional<Long> parseSchemaLessFieldId(String key) {
        if (!key.startsWith(FIELD_KEY_PREFIX)) {
            return Optional.empty();
        }
        String suffix = key.substring(FIELD_KEY_PREFIX.length());
        if (suffix.isEmpty() || !isDigitsOnly(suffix)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(suffix));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    /**
     * Decodes a single Casual fielded value with explicit byte-length bounds checks before reading
     * primitive values from {@link ByteBuffer}.
     *
     * @throws IllegalArgumentException if {@code data} is shorter than the fixed wire size of {@code type}
     */
    public static Object decodeFieldValue(FieldType type, byte[] data, Charset charset) {
        ByteBuffer bb = ByteBuffer.wrap(data);
        return switch (type) {
            case CASUAL_FIELD_SHORT -> {
                requireMinBytes(type, data.length, 2);
                yield bb.getShort();
            }
            case CASUAL_FIELD_LONG -> {
                requireMinBytes(type, data.length, 8);
                yield bb.getLong();
            }
            case CASUAL_FIELD_CHAR -> {
                requireMinBytes(type, data.length, 1);
                yield String.valueOf((char) Byte.toUnsignedInt(bb.get()));
            }
            case CASUAL_FIELD_FLOAT -> {
                requireMinBytes(type, data.length, 4);
                yield bb.getFloat();
            }
            case CASUAL_FIELD_DOUBLE -> {
                requireMinBytes(type, data.length, 8);
                yield bb.getDouble();
            }
            case CASUAL_FIELD_STRING -> decodeNullTerminatedString(data, charset);
            case CASUAL_FIELD_BINARY -> Base64.getEncoder().encodeToString(data);
        };
    }

    /**
     * Encodes a primitive Casual fielded value ({@code SHORT}, {@code LONG}, {@code CHAR},
     * {@code FLOAT}, {@code DOUBLE}) to big-endian wire bytes.
     */
    public static byte[] encodeNumericOrCharFieldValue(FieldType type, Object val) {
        return switch (type) {
            case CASUAL_FIELD_SHORT -> ByteBuffer.allocate(2)
                    .putShort(toShort(val))
                    .array();
            case CASUAL_FIELD_LONG -> ByteBuffer.allocate(8)
                    .putLong(toLong(val))
                    .array();
            case CASUAL_FIELD_CHAR -> new byte[] {(byte) toChar(val)};
            case CASUAL_FIELD_FLOAT -> ByteBuffer.allocate(4)
                    .putFloat(toFloat(val))
                    .array();
            case CASUAL_FIELD_DOUBLE -> ByteBuffer.allocate(8)
                    .putDouble(toDouble(val))
                    .array();
            default -> throw new IllegalArgumentException("Not a numeric or char field type: " + type);
        };
    }

    /**
     * Encodes a string value into a null-terminated byte array using the specified charset.
     */
    public static byte[] encodeNullTerminatedString(String value, Charset charset) {
        byte[] encoded = value.getBytes(charset);
        byte[] result = new byte[encoded.length + 1];
        System.arraycopy(encoded, 0, result, 0, encoded.length);
        result[encoded.length] = 0;
        return result;
    }

    /**
     * Escapes a string for safe inclusion inside a JSON string literal (RFC 8259).
     */
    public static String escapeJsonString(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            appendEscapedJsonChar(sb, raw.charAt(i));
        }
        return sb.toString();
    }

    /**
     * Formats an error message as a valid JSON object {@code {"error":"..."}}.
     */
    public static String formatJsonError(String message) {
        return "{\"error\":\"" + escapeJsonString(message) + "\"}";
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

    private static void requireMinBytes(FieldType type, int actualLength, int requiredLength) {
        if (actualLength < requiredLength) {
            throw new IllegalArgumentException("Truncated fielded value for "
                    + type
                    + ": expected at least "
                    + requiredLength
                    + " bytes, got "
                    + actualLength);
        }
    }

    private static String decodeNullTerminatedString(byte[] data, Charset charset) {
        int len = data.length;
        while (len > 0 && data[len - 1] == 0) {
            len--;
        }
        return new String(data, 0, len, charset);
    }

    private static short toShort(Object val) {
        return val instanceof Number n
                ? n.shortValue()
                : Short.parseShort(String.valueOf(val).trim());
    }

    private static long toLong(Object val) {
        return val instanceof Number n
                ? n.longValue()
                : Long.parseLong(String.valueOf(val).trim());
    }

    private static float toFloat(Object val) {
        return val instanceof Number n
                ? n.floatValue()
                : Float.parseFloat(String.valueOf(val).trim());
    }

    private static double toDouble(Object val) {
        return val instanceof Number n
                ? n.doubleValue()
                : Double.parseDouble(String.valueOf(val).trim());
    }

    private static char toChar(Object val) {
        if (val instanceof Character ch) {
            return ch;
        }
        if (val instanceof Number n) {
            return (char) n.intValue();
        }
        String str = String.valueOf(val);
        return str.isEmpty() ? ' ' : str.charAt(0);
    }

    private static boolean isDigitsOnly(String str) {
        for (int i = 0; i < str.length(); i++) {
            if (!Character.isDigit(str.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
