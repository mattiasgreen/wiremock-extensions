package com.github.mattiasgreen.wiremock.casual.core;

import java.util.Locale;

/**
 * Pure domain ADT classifying Casual XATMI transport buffer types.
 */
public sealed interface CasualBufferType
        permits CasualBufferType.Json,
                CasualBufferType.CString,
                CasualBufferType.Fielded,
                CasualBufferType.XOctet,
                CasualBufferType.Custom {

    record Json() implements CasualBufferType {
        public static final Json INSTANCE = new Json();
    }

    record CString() implements CasualBufferType {
        public static final CString INSTANCE = new CString();
    }

    record Fielded() implements CasualBufferType {
        public static final Fielded INSTANCE = new Fielded();
    }

    record XOctet() implements CasualBufferType {
        public static final XOctet INSTANCE = new XOctet();
    }

    record Custom(String rawType) implements CasualBufferType {
        public Custom {
            String trimmed = rawType.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException("Custom buffer type must not be blank");
            }
            rawType = trimmed;
        }
    }

    /**
     * Parses a non-blank Casual buffer type token into its canonical ADT variant.
     *
     * @throws IllegalArgumentException if {@code raw} is blank
     */
    static CasualBufferType parse(String raw) {
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Buffer type must not be blank");
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (isJsonToken(lower)) {
            return Json.INSTANCE;
        }
        if (isCStringToken(lower)) {
            return CString.INSTANCE;
        }
        if (isFieldedToken(lower)) {
            return Fielded.INSTANCE;
        }
        if (isXOctetToken(lower)) {
            return XOctet.INSTANCE;
        }
        return new Custom(trimmed);
    }

    private static boolean isJsonToken(String lower) {
        return lower.equals("json") || lower.equals(".json") || lower.startsWith(".json/") || lower.startsWith("json/");
    }

    private static boolean isCStringToken(String lower) {
        return lower.equals("cstring")
                || lower.startsWith("cstring/")
                || lower.equals("string")
                || lower.startsWith("string/")
                || lower.equals(".string")
                || lower.startsWith(".string/");
    }

    private static boolean isFieldedToken(String lower) {
        return lower.equals("fielded")
                || lower.equals(".fielded")
                || lower.startsWith(".fielded/")
                || lower.equals("cfield")
                || lower.startsWith("cfield/")
                || lower.equals("fml")
                || lower.equals("fml32");
    }

    private static boolean isXOctetToken(String lower) {
        return lower.equals("x_octet")
                || lower.equals(".x_octet")
                || lower.startsWith("x_octet/")
                || lower.startsWith(".x_octet/")
                || lower.equals("octet");
    }

    default boolean isJson() {
        return this instanceof Json;
    }

    default boolean isCString() {
        return this instanceof CString;
    }

    default boolean isFielded() {
        return this instanceof Fielded;
    }

    default boolean isTextPayload() {
        return this instanceof Json || this instanceof CString;
    }

    default boolean isBinary() {
        return this instanceof XOctet || this instanceof Custom;
    }

    default String canonicalWireType() {
        return switch (this) {
            case Json ignored -> "JSON";
            case CString ignored -> "CSTRING/";
            case Fielded ignored -> "CFIELD/";
            case XOctet ignored -> "X_OCTET";
            case Custom custom -> custom.rawType();
        };
    }

    default String defaultContentType() {
        return switch (this) {
            case Json ignored -> "application/json";
            case CString ignored -> "text/plain; charset=UTF-8";
            case Fielded ignored -> "application/octet-stream";
            case XOctet ignored -> "application/octet-stream";
            case Custom ignored -> "application/octet-stream";
        };
    }

    default String contentTypeForPayload(String payload) {
        if (this instanceof Fielded && payload.trim().startsWith("{")) {
            return "application/json";
        }
        return defaultContentType();
    }
}
