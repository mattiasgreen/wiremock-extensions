package com.github.mattiasgreen.wiremock.casual.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Pure recursive-descent parser for Java {@code Map.toString()} and semicolon-delimited
 * pseudo-JSON structures, guarded by a strict nesting depth limit.
 */
public final class PseudoJsonParser {

    public static final int MAX_DEPTH = 64;

    private final String text;
    private final int len;
    private int pos;
    private int depth;

    private PseudoJsonParser(String text) {
        this.text = text;
        this.len = text.length();
        this.pos = 0;
        this.depth = 0;
    }

    /**
     * Parses a pseudo-JSON object or array string into a {@link Map} or {@link List}.
     *
     * @throws IllegalArgumentException if nesting depth exceeds {@link #MAX_DEPTH}
     */
    public static Optional<Object> parse(String text) {
        String trimmed = text.trim();
        if (!looksLikeStructuredPseudoJson(trimmed)) {
            return Optional.empty();
        }
        Object parsed = new PseudoJsonParser(trimmed).parseRoot();
        return Optional.ofNullable(parsed);
    }

    private static boolean looksLikeStructuredPseudoJson(String trimmed) {
        return (trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"));
    }

    private @Nullable Object parseRoot() {
        skipWhitespace();
        if (pos >= len) {
            return null;
        }
        char c = text.charAt(pos);
        if (c == '{') {
            return parseObject();
        }
        if (c == '[') {
            return parseArray();
        }
        return null;
    }

    private void enterNested() {
        depth++;
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("Pseudo-JSON nesting exceeds maximum depth of " + MAX_DEPTH);
        }
    }

    private void exitNested() {
        depth--;
    }

    private void skipWhitespace() {
        while (pos < len && Character.isWhitespace(text.charAt(pos))) {
            pos++;
        }
    }

    private @Nullable Object parseValue() {
        skipWhitespace();
        if (pos >= len) {
            return null;
        }
        char c = text.charAt(pos);
        if (c == '{') {
            return parseObject();
        }
        if (c == '[') {
            return parseArray();
        }
        if (c == '"' || c == '\'') {
            return parseQuotedString(c);
        }
        return parseLiteral();
    }

    private Map<String, @Nullable Object> parseObject() {
        enterNested();
        try {
            pos++; // skip '{'
            Map<String, @Nullable Object> map = new LinkedHashMap<>();
            while (pos < len) {
                skipWhitespace();
                if (consumeIfChar('}') || pos >= len) {
                    break;
                }
                String key = parseKey();
                skipWhitespace();
                consumeKeyValueSeparator();
                map.put(key, parseValue());
                skipWhitespace();
                consumeEntrySeparator();
            }
            return map;
        } finally {
            exitNested();
        }
    }

    private List<@Nullable Object> parseArray() {
        enterNested();
        try {
            pos++; // skip '['
            List<@Nullable Object> list = new ArrayList<>();
            while (pos < len) {
                skipWhitespace();
                if (consumeIfChar(']') || pos >= len) {
                    break;
                }
                list.add(parseValue());
                skipWhitespace();
                consumeEntrySeparator();
            }
            return list;
        } finally {
            exitNested();
        }
    }

    private boolean consumeIfChar(char expected) {
        if (pos < len && text.charAt(pos) == expected) {
            pos++;
            return true;
        }
        return false;
    }

    private void consumeKeyValueSeparator() {
        if (pos < len && (text.charAt(pos) == '=' || text.charAt(pos) == ':')) {
            pos++;
        }
    }

    private void consumeEntrySeparator() {
        if (pos < len && (text.charAt(pos) == ',' || text.charAt(pos) == ';')) {
            pos++;
        }
    }

    private String parseKey() {
        skipWhitespace();
        if (pos < len && (text.charAt(pos) == '"' || text.charAt(pos) == '\'')) {
            return parseQuotedString(text.charAt(pos));
        }
        int start = pos;
        while (pos < len && !isKeyTerminator(text.charAt(pos))) {
            pos++;
        }
        return text.substring(start, pos).trim();
    }

    private static boolean isKeyTerminator(char c) {
        return c == '=' || c == ':' || c == '}' || c == ',' || c == ';' || Character.isWhitespace(c);
    }

    private String parseQuotedString(char quote) {
        pos++; // skip opening quote
        StringBuilder sb = new StringBuilder();
        while (pos < len) {
            char c = text.charAt(pos++);
            if (c == '\\' && pos < len) {
                sb.append(text.charAt(pos++));
            } else if (c == quote) {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private @Nullable Object parseLiteral() {
        int start = pos;
        while (pos < len && !isLiteralTerminator(text.charAt(pos))) {
            pos++;
        }
        String raw = text.substring(start, pos).trim();
        if ("null".equalsIgnoreCase(raw)) {
            return null;
        }
        if ("true".equalsIgnoreCase(raw)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(raw)) {
            return Boolean.FALSE;
        }
        return parseNumberOrString(raw);
    }

    private static boolean isLiteralTerminator(char c) {
        return c == ',' || c == ';' || c == '}' || c == ']' || c == '=' || c == ':';
    }

    private static Object parseNumberOrString(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            // Fall through to double or raw string
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException ignored) {
            return raw;
        }
    }
}
