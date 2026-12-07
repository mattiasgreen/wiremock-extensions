package com.github.mattiasgreen.wiremock.ui;

import com.github.mattiasgreen.wiremock.support.BooleanQueryEvaluator;
import com.github.mattiasgreen.wiremock.support.IndexedBodyLookup;
import com.github.mattiasgreen.wiremock.ui.core.JournalQueryToken;
import com.github.mattiasgreen.wiremock.ui.core.JournalVerdict;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Evaluates search queries against WireMock {@link ServeEvent} instances with boolean AND / OR support.
 */
public final class JournalQueryMatcher {

    private JournalQueryMatcher() {}

    /**
     * Evaluates whether a {@link ServeEvent} satisfies the specified boolean query.
     */
    public static boolean matches(ServeEvent event, String query, String verdict) {
        String sourceIp = event != null ? ClientSourceResolver.extractSourceIp(event.getRequest()) : "";
        return matches(event, query, verdict, sourceIp, "", null);
    }

    /**
     * Evaluates whether a {@link ServeEvent} satisfies the specified boolean query, including
     * resolved caller source IP and hostname.
     */
    public static boolean matches(ServeEvent event, String query, String verdict, String sourceIp, String sourceHost) {
        return matches(event, query, verdict, sourceIp, sourceHost, null);
    }

    /**
     * Evaluates whether a {@link ServeEvent} satisfies the specified boolean query using a typed {@link JournalVerdict}.
     */
    public static boolean matches(
            ServeEvent event,
            String query,
            JournalVerdict verdict,
            String sourceIp,
            String sourceHost,
            IndexedBodyLookup indexedBodyLookup) {
        String verdictKey = verdict != null ? verdict.key() : null;
        return matches(event, query, verdictKey, sourceIp, sourceHost, indexedBodyLookup);
    }

    /**
     * Evaluates whether a {@link ServeEvent} satisfies the specified boolean query, using an optional
     * {@link IndexedBodyLookup} to avoid decompressing or scanning message bodies when indexed.
     */
    public static boolean matches(
            ServeEvent event,
            String query,
            String verdict,
            String sourceIp,
            String sourceHost,
            IndexedBodyLookup indexedBodyLookup) {
        if (query == null || query.isBlank()) {
            return true;
        }
        String safeIp = toLowerOrEmpty(sourceIp);
        String safeHost = toLowerOrEmpty(sourceHost);
        String safeVerdict = toLowerOrEmpty(verdict);
        String[] deepCache = new String[1];

        return evaluateExpression(
                query,
                token -> matchesToken(event, token, safeVerdict, safeIp, safeHost, indexedBodyLookup, deepCache));
    }

    /**
     * Core boolean expression evaluator.
     */
    public static boolean evaluateExpression(String query, Predicate<String> matcherFn) {
        return BooleanQueryEvaluator.evaluate(query, matcherFn);
    }

    private static boolean matchesToken(
            ServeEvent event,
            String token,
            String safeVerdict,
            String safeIp,
            String safeHost,
            IndexedBodyLookup indexedBodyLookup,
            String[] deepCache) {
        if (event == null || event.getRequest() == null) {
            return false;
        }
        return switch (JournalQueryToken.parse(token)) {
            case JournalQueryToken.SourceAny src -> !src.value().isEmpty()
                    && (safeIp.contains(src.value()) || safeHost.contains(src.value()));
            case JournalQueryToken.SourceIp ip -> !ip.value().isEmpty() && safeIp.contains(ip.value());
            case JournalQueryToken.SourceHost host -> !host.value().isEmpty() && safeHost.contains(host.value());
            case JournalQueryToken.FreeText free -> matchesFreeText(
                    event, free.value(), safeVerdict, safeIp, safeHost, indexedBodyLookup, deepCache);
        };
    }

    private static boolean matchesFreeText(
            ServeEvent event,
            String token,
            String safeVerdict,
            String safeIp,
            String safeHost,
            IndexedBodyLookup indexedBodyLookup,
            String[] deepCache) {
        if (matchesShallowFields(event, token, safeVerdict, safeIp, safeHost)) {
            return true;
        }
        if (matchesEventHeaders(event, token)) {
            return true;
        }
        return matchesEventBody(event, token, indexedBodyLookup, deepCache);
    }

    private static boolean matchesShallowFields(
            ServeEvent event, String token, String safeVerdict, String safeIp, String safeHost) {
        if (containsNonEmpty(safeIp, token) || containsNonEmpty(safeHost, token)) {
            return true;
        }
        String method = event.getRequest().getMethod() != null
                ? event.getRequest().getMethod().getName().toLowerCase(Locale.ROOT)
                : "";
        String url = toLowerOrEmpty(event.getRequest().getUrl());
        if (method.contains(token)
                || url.contains(token)
                || String.valueOf(resolveStatus(event)).contains(token)) {
            return true;
        }
        if (safeVerdict.contains(token) || (url.startsWith("/__casual/services/") && "casual".contains(token))) {
            return true;
        }
        return matchesStubName(event, token);
    }

    private static boolean matchesStubName(ServeEvent event, String token) {
        return event.getStubMapping() != null
                && event.getStubMapping().getName() != null
                && event.getStubMapping().getName().toLowerCase(Locale.ROOT).contains(token);
    }

    private static int resolveStatus(ServeEvent event) {
        if (event.getResponse() != null) {
            return event.getResponse().getStatus();
        }
        if (event.getResponseDefinition() != null) {
            return event.getResponseDefinition().getStatus();
        }
        return event.getWasMatched() ? 200 : 404;
    }

    private static boolean matchesEventHeaders(ServeEvent event, String token) {
        if (headersContainToken(event.getRequest().getHeaders(), token)) {
            return true;
        }
        HttpHeaders resHeaders =
                event.getResponse() != null ? event.getResponse().getHeaders() : null;
        return headersContainToken(resHeaders, token);
    }

    private static boolean matchesEventBody(
            ServeEvent event, String token, IndexedBodyLookup indexedBodyLookup, String[] deepCache) {
        if (indexedBodyLookup != null && event.getId() != null) {
            Optional<Boolean> indexed = indexedBodyLookup.containsEventToken(event.getId(), token);
            if (indexed.isPresent()) {
                return indexed.get();
            }
        }
        if (deepCache[0] == null) {
            deepCache[0] = buildDeepBodyText(event);
        }
        return deepCache[0].contains(token);
    }

    private static boolean headersContainToken(HttpHeaders headers, String token) {
        if (headers == null) {
            return false;
        }
        for (HttpHeader header : headers.all()) {
            if (headerMatchesToken(header, token)) {
                return true;
            }
        }
        return false;
    }

    private static boolean headerMatchesToken(HttpHeader header, String token) {
        String key = toLowerOrEmpty(header.key());
        if (key.contains(token)) {
            return true;
        }
        if (header.values() == null) {
            return false;
        }
        String joinedValues = header.values().toString().toLowerCase(Locale.ROOT);
        if (!key.isEmpty() && (key + ":" + joinedValues).contains(token)) {
            return true;
        }
        return headerValuesContainToken(key, header.values(), token);
    }

    private static boolean headerValuesContainToken(String lowerKey, Iterable<String> values, String token) {
        for (String value : values) {
            if (value == null) {
                continue;
            }
            String lowerVal = value.toLowerCase(Locale.ROOT);
            if (lowerVal.contains(token) || (!lowerKey.isEmpty() && (lowerKey + ":" + lowerVal).contains(token))) {
                return true;
            }
        }
        return false;
    }

    private static String buildDeepBodyText(ServeEvent event) {
        StringBuilder sb = new StringBuilder();
        appendBodyLower(sb, event.getRequest() != null ? event.getRequest().getBodyAsString() : null);
        appendBodyLower(sb, event.getResponse() != null ? event.getResponse().getBodyAsString() : null);
        return sb.toString();
    }

    private static void appendBodyLower(StringBuilder sb, String body) {
        if (body != null) {
            sb.append(body.toLowerCase(Locale.ROOT)).append(' ');
        }
    }

    private static boolean containsNonEmpty(String value, String token) {
        return !value.isEmpty() && value.contains(token);
    }

    private static String toLowerOrEmpty(String value) {
        return value != null ? value.toLowerCase(Locale.ROOT) : "";
    }
}
