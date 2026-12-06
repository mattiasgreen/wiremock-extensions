package com.github.mattiasgreen.wiremock.ui;

import com.github.mattiasgreen.wiremock.ui.core.JournalQuery;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Server-side filtering and projection service for WireMock request journal events.
 */
public class JournalFilterService {

    public record JournalFilterResult(List<ServeEvent> requests, int total, int filtered) {}

    /**
     * Filters a collection of serve events according to query string, verdict, unmatched flag, and limit.
     */
    public JournalFilterResult filter(
            List<ServeEvent> events, String query, String verdict, boolean unmatchedOnly, Integer status, int limit) {
        return filter(events, query, verdict, unmatchedOnly, status, null, null, limit);
    }

    /**
     * Filters a collection of serve events according to query string, verdict, unmatched flag, datetime range, and limit.
     */
    public JournalFilterResult filter(
            List<ServeEvent> events,
            String query,
            String verdict,
            boolean unmatchedOnly,
            Integer status,
            Instant since,
            Instant until,
            int limit) {
        JournalQuery.FilterCriteria criteria =
                new JournalQuery.FilterCriteria(query, verdict, unmatchedOnly, status, since, until, limit);
        return filter(events, criteria);
    }

    /**
     * Filters a collection of serve events according to pre-parsed {@link JournalQuery.FilterCriteria}.
     */
    public JournalFilterResult filter(List<ServeEvent> events, JournalQuery.FilterCriteria criteria) {
        if (events == null || events.isEmpty()) {
            return new JournalFilterResult(List.of(), 0, 0);
        }

        List<ServeEvent> matched = new ArrayList<>();
        for (ServeEvent event : events) {
            if (matchesEvent(event, criteria)) {
                matched.add(event);
            }
        }

        int safeLimit = criteria.limit();
        List<ServeEvent> paged = matched.size() > safeLimit ? matched.subList(0, safeLimit) : matched;
        return new JournalFilterResult(paged, events.size(), matched.size());
    }

    /**
     * Classifies a {@link ServeEvent} into one of the 4 core verdicts:
     * {@code "stateful"}, {@code "unmatched"}, {@code "proxied"}, or {@code "stub"}.
     */
    public static String classifyVerdict(ServeEvent event) {
        if (event == null) {
            return "unmatched";
        }
        return JournalQuery.classifyVerdict(hasStatefulHeader(event), event.getWasMatched(), isProxyEvent(event));
    }

    static int resolveEventStatus(ServeEvent event) {
        if (event.getResponse() != null) {
            return event.getResponse().getStatus();
        }
        if (event.getResponseDefinition() != null) {
            return event.getResponseDefinition().getStatus();
        }
        return event.getWasMatched() ? 200 : 404;
    }

    private static boolean matchesEvent(ServeEvent event, JournalQuery.FilterCriteria criteria) {
        String eventVerdict = classifyVerdict(event);
        Instant loggedAt = extractLoggedInstant(event);
        int eventStatus = resolveEventStatus(event);
        return JournalQuery.matchesCriteria(loggedAt, eventVerdict, eventStatus, criteria)
                && JournalQueryMatcher.matches(event, criteria.query(), eventVerdict);
    }

    private static Instant extractLoggedInstant(ServeEvent event) {
        Date loggedDate = event.getRequest() != null ? event.getRequest().getLoggedDate() : null;
        return loggedDate != null ? loggedDate.toInstant() : null;
    }

    private static boolean hasStatefulHeader(ServeEvent event) {
        HttpHeaders resHeaders = resolveResponseHeaders(event);
        if (resHeaders == null) {
            return false;
        }
        HttpHeader stateful = resHeaders.getHeader("X-WireMock-Stateful");
        return stateful != null && stateful.isPresent() && "true".equalsIgnoreCase(stateful.firstValue());
    }

    private static HttpHeaders resolveResponseHeaders(ServeEvent event) {
        if (event.getResponse() != null && event.getResponse().getHeaders() != null) {
            return event.getResponse().getHeaders();
        }
        return event.getResponseDefinition() != null
                ? event.getResponseDefinition().getHeaders()
                : null;
    }

    private static boolean isProxyEvent(ServeEvent event) {
        boolean defProxy = event.getResponseDefinition() != null
                && (event.getResponseDefinition().isProxyResponse()
                        || event.getResponseDefinition().getProxyBaseUrl() != null);
        boolean stubProxy = event.getStubMapping() != null
                && event.getStubMapping().getResponse() != null
                && event.getStubMapping().getResponse().isProxyResponse();
        return defProxy || stubProxy;
    }
}
