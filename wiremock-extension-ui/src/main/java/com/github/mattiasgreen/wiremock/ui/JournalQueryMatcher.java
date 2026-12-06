package com.github.mattiasgreen.wiremock.ui;

import com.github.mattiasgreen.wiremock.ui.core.JournalQuery;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Evaluates search queries against WireMock {@link ServeEvent} instances with boolean AND / OR support.
 * Delegates expression parsing and shallow matching to pure {@link JournalQuery}.
 */
public final class JournalQueryMatcher {

    private JournalQueryMatcher() {}

    /**
     * Evaluates whether a {@link ServeEvent} satisfies the specified boolean query.
     */
    public static boolean matches(ServeEvent event, String query, String verdict) {
        if (query == null || query.isBlank()) {
            return true;
        }
        if (event == null || event.getRequest() == null) {
            return false;
        }
        JournalQuery.SearchSnapshot snapshot = toSnapshot(event, verdict);
        String[] deepCache = new String[1];
        return JournalQuery.evaluateExpression(query, term -> matchesTerm(event, snapshot, term, deepCache));
    }

    /**
     * Core boolean expression evaluator.
     */
    public static boolean evaluateExpression(String query, Predicate<String> matcherFn) {
        return JournalQuery.evaluateExpression(query, matcherFn);
    }

    private static boolean matchesTerm(
            ServeEvent event, JournalQuery.SearchSnapshot snapshot, String term, String[] deepCache) {
        if (JournalQuery.matchesShallowTerm(snapshot, term)) {
            return true;
        }
        if (deepCache[0] == null) {
            deepCache[0] = buildDeepSearchableText(event);
        }
        return deepCache[0].contains(term);
    }

    private static JournalQuery.SearchSnapshot toSnapshot(ServeEvent event, String verdict) {
        HttpHeaders reqHeaders = event.getRequest().getHeaders();
        HttpHeaders resHeaders =
                event.getResponse() != null ? event.getResponse().getHeaders() : null;
        String stubName =
                event.getStubMapping() != null ? event.getStubMapping().getName() : null;

        return new JournalQuery.SearchSnapshot(
                event.getRequest().getMethod().getName(),
                event.getRequest().getUrl(),
                JournalFilterService.resolveEventStatus(event),
                verdict,
                stubName,
                firstHeaderValue(reqHeaders, "X-Correlation-Id"),
                firstHeaderValue(reqHeaders, "X-Casual-Service"),
                firstHeaderValue(resHeaders, "X-Casual-Error-State"),
                firstHeaderValue(resHeaders, "X-WireMock-Stateful-Entity"));
    }

    private static String firstHeaderValue(HttpHeaders headers, String name) {
        if (headers == null) {
            return null;
        }
        HttpHeader header = headers.getHeader(name);
        return (header != null && header.isPresent()) ? header.firstValue() : null;
    }

    private static String buildDeepSearchableText(ServeEvent event) {
        StringBuilder sb = new StringBuilder();
        if (event.getRequest() != null) {
            appendLower(sb, event.getRequest().getBodyAsString());
            appendHeaders(sb, event.getRequest().getHeaders());
        }
        if (event.getResponse() != null) {
            appendLower(sb, event.getResponse().getBodyAsString());
            appendHeaders(sb, event.getResponse().getHeaders());
        }
        return sb.toString();
    }

    private static void appendLower(StringBuilder sb, String value) {
        if (value != null) {
            sb.append(value.toLowerCase(Locale.ROOT)).append(' ');
        }
    }

    private static void appendHeaders(StringBuilder sb, HttpHeaders headers) {
        if (headers == null) {
            return;
        }
        for (HttpHeader h : headers.all()) {
            sb.append(h.key().toLowerCase(Locale.ROOT))
                    .append(':')
                    .append(h.values().toString().toLowerCase(Locale.ROOT))
                    .append(' ');
        }
    }
}
