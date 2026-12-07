package com.github.mattiasgreen.wiremock.async.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Pure template interpolation engine for HTTP-triggered async produce and feed directives.
 * Evaluates {@code {{jsonPath response.body '$.field'}}} and {@code {{jsonPath request.body '$.field'}}}
 * placeholders without I/O or JSON parser coupling.
 */
public final class TriggerTemplateEvaluator {

    public static final String RESPONSE_BODY_PREFIX = "response.body";
    public static final String REQUEST_BODY_PREFIX = "request.body";

    private TriggerTemplateEvaluator() {}

    public static String interpolate(
            String template,
            Function<String, Optional<String>> responseLookup,
            Function<String, Optional<String>> requestLookup) {
        Objects.requireNonNull(template, "template must not be null");
        Objects.requireNonNull(responseLookup, "responseLookup must not be null");
        Objects.requireNonNull(requestLookup, "requestLookup must not be null");
        if (template.isBlank()) {
            return "";
        }
        String afterResponse = replacePlaceholders(template, RESPONSE_BODY_PREFIX, responseLookup);
        return replacePlaceholders(afterResponse, REQUEST_BODY_PREFIX, requestLookup);
    }

    public static Map<String, String> interpolateHeaders(
            Map<String, String> headers,
            Function<String, Optional<String>> responseLookup,
            Function<String, Optional<String>> requestLookup) {
        Objects.requireNonNull(headers, "headers must not be null");
        Objects.requireNonNull(responseLookup, "responseLookup must not be null");
        Objects.requireNonNull(requestLookup, "requestLookup must not be null");
        if (headers.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> evaluated = new LinkedHashMap<>(headers.size());
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            evaluated.put(entry.getKey(), interpolate(entry.getValue(), responseLookup, requestLookup));
        }
        return Collections.unmodifiableMap(evaluated);
    }

    public static String replacePlaceholders(
            String text, String prefix, Function<String, Optional<String>> fieldLookup) {
        Objects.requireNonNull(text, "text must not be null");
        Objects.requireNonNull(prefix, "prefix must not be null");
        Objects.requireNonNull(fieldLookup, "fieldLookup must not be null");

        String placeholderPrefix = "{{jsonPath " + prefix + " '$.";
        int idx = text.indexOf(placeholderPrefix);
        String current = text;
        while (idx != -1) {
            int fieldStart = idx + placeholderPrefix.length();
            int endQuote = current.indexOf('\'', fieldStart);
            int endBrace = endQuote != -1 ? current.indexOf("}}", endQuote) : -1;
            if (endQuote == -1 || endBrace == -1) {
                break;
            }
            String fieldName = current.substring(fieldStart, endQuote);
            String replacement = fieldLookup.apply(fieldName).orElse("");
            int nextSearchStart = idx + replacement.length();
            current = current.substring(0, idx) + replacement + current.substring(endBrace + 2);
            idx = current.indexOf(placeholderPrefix, nextSearchStart);
        }
        return current;
    }
}
