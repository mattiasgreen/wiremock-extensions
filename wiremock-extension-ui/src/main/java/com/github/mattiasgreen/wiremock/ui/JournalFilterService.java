package com.github.mattiasgreen.wiremock.ui;

import com.github.mattiasgreen.wiremock.support.IndexedBodyLookup;
import com.github.mattiasgreen.wiremock.support.ServeEventTrafficSupport;
import com.github.mattiasgreen.wiremock.ui.core.JournalFilterCriteria;
import com.github.mattiasgreen.wiremock.ui.core.JournalVerdict;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Server-side filtering and projection service for WireMock request journal events.
 */
public class JournalFilterService {

    public record JournalFilterResult(List<ServeEvent> requests, int total, int filtered) {}

    public record EnrichedJournalFilterResult(
            List<ServeEvent> requests, Map<String, String> resolvedHosts, int total, int filtered) {}

    private record CandidateEvent(ServeEvent event, JournalVerdict verdict) {}

    private final ClientSourceResolver sourceResolver;
    private final IndexedBodyLookup indexedBodyLookup;

    public JournalFilterService() {
        this(new ClientSourceResolver(), null);
    }

    public JournalFilterService(ClientSourceResolver sourceResolver) {
        this(sourceResolver, null);
    }

    public JournalFilterService(ClientSourceResolver sourceResolver, IndexedBodyLookup indexedBodyLookup) {
        this.sourceResolver = Objects.requireNonNull(sourceResolver, "sourceResolver must not be null");
        this.indexedBodyLookup = indexedBodyLookup;
    }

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
        return filter(
                events, JournalFilterCriteria.fromLegacy(query, verdict, unmatchedOnly, status, since, until, limit));
    }

    /**
     * Filters a collection of serve events using typed {@link JournalFilterCriteria}.
     */
    public JournalFilterResult filter(List<ServeEvent> events, JournalFilterCriteria criteria) {
        EnrichedJournalFilterResult enriched = filterEnriched(events, criteria);
        return new JournalFilterResult(enriched.requests(), enriched.total(), enriched.filtered());
    }

    /**
     * Filters serve events and resolves caller DNS hostnames for matching entries.
     */
    public EnrichedJournalFilterResult filterEnriched(
            List<ServeEvent> events,
            String query,
            String verdict,
            boolean unmatchedOnly,
            Integer status,
            Instant since,
            Instant until,
            int limit) {
        return filterEnriched(
                events, JournalFilterCriteria.fromLegacy(query, verdict, unmatchedOnly, status, since, until, limit));
    }

    /**
     * Filters serve events using typed {@link JournalFilterCriteria} and resolves caller DNS hostnames.
     */
    public EnrichedJournalFilterResult filterEnriched(List<ServeEvent> events, JournalFilterCriteria criteria) {
        Objects.requireNonNull(criteria, "criteria must not be null");
        if (events == null || events.isEmpty()) {
            return new EnrichedJournalFilterResult(List.of(), Map.of(), 0, 0);
        }

        int totalCount = events.size();
        List<CandidateEvent> candidates = collectCandidates(events, criteria);

        if (!criteria.hasQuery()) {
            List<ServeEvent> paged = paginate(extractEvents(candidates), criteria.limit());
            return new EnrichedJournalFilterResult(paged, resolveHostsForEvents(paged), totalCount, candidates.size());
        }

        Map<String, String> hosts = resolveHostsForEvents(extractEvents(candidates));
        List<ServeEvent> matched = filterByQuery(candidates, criteria.query(), hosts);
        List<ServeEvent> paged = paginate(matched, criteria.limit());
        return new EnrichedJournalFilterResult(paged, hosts, totalCount, matched.size());
    }

    private List<CandidateEvent> collectCandidates(List<ServeEvent> events, JournalFilterCriteria criteria) {
        List<CandidateEvent> candidates = new ArrayList<>();
        for (ServeEvent event : events) {
            JournalVerdict eventVerdict = classify(event);
            if (matchesNonQueryCriteria(event, eventVerdict, criteria)) {
                candidates.add(new CandidateEvent(event, eventVerdict));
            }
        }
        return candidates;
    }

    private static boolean matchesNonQueryCriteria(
            ServeEvent event, JournalVerdict eventVerdict, JournalFilterCriteria criteria) {
        if (criteria.hasTimeBounds() && !criteria.matchesTimeRange(extractEventInstant(event))) {
            return false;
        }
        if (!criteria.matchesVerdict(eventVerdict)) {
            return false;
        }
        return criteria.status().isEmpty() || criteria.matchesStatus(resolveEventStatus(event));
    }

    private static Instant extractEventInstant(ServeEvent event) {
        if (event.getRequest() == null) {
            return null;
        }
        Date loggedDate = event.getRequest().getLoggedDate();
        return loggedDate != null ? loggedDate.toInstant() : null;
    }

    private static int resolveEventStatus(ServeEvent event) {
        if (event.getResponse() != null) {
            return event.getResponse().getStatus();
        }
        if (event.getResponseDefinition() != null) {
            return event.getResponseDefinition().getStatus();
        }
        return event.getWasMatched() ? 200 : 404;
    }

    private List<ServeEvent> filterByQuery(List<CandidateEvent> candidates, String query, Map<String, String> hosts) {
        List<ServeEvent> matched = new ArrayList<>();
        for (CandidateEvent candidate : candidates) {
            ServeEvent event = candidate.event();
            String srcIp = ClientSourceResolver.extractSourceIp(event.getRequest());
            String srcHost = srcIp.isEmpty() ? "" : hosts.getOrDefault(srcIp, "");
            if (JournalQueryMatcher.matches(event, query, candidate.verdict(), srcIp, srcHost, indexedBodyLookup)) {
                matched.add(event);
            }
        }
        return matched;
    }

    private static List<ServeEvent> extractEvents(List<CandidateEvent> candidates) {
        List<ServeEvent> result = new ArrayList<>(candidates.size());
        for (CandidateEvent candidate : candidates) {
            result.add(candidate.event());
        }
        return result;
    }

    private static List<ServeEvent> paginate(List<ServeEvent> items, int limit) {
        return items.size() > limit ? new ArrayList<>(items.subList(0, limit)) : items;
    }

    private Map<String, String> resolveHostsForEvents(List<ServeEvent> events) {
        if (events.isEmpty()) {
            return Map.of();
        }
        Set<String> sourceIps = new LinkedHashSet<>();
        for (ServeEvent event : events) {
            String srcIp = ClientSourceResolver.extractSourceIp(event.getRequest());
            if (!srcIp.isEmpty()) {
                sourceIps.add(srcIp);
            }
        }
        return sourceResolver.resolveHosts(sourceIps);
    }

    /**
     * Resolves a single caller IP address to its cached reverse-DNS hostname, or empty string if unresolvable.
     */
    public String resolveSourceHost(String sourceIp) {
        if (sourceIp == null || sourceIp.isBlank()) {
            return "";
        }
        return sourceResolver.resolveHosts(Set.of(sourceIp)).getOrDefault(sourceIp, "");
    }

    /**
     * Classifies a {@link ServeEvent} into a typed {@link JournalVerdict}.
     */
    public static JournalVerdict classify(ServeEvent event) {
        return JournalVerdict.fromClassifiedKey(ServeEventTrafficSupport.classifyJournalVerdict(event));
    }

    /**
     * Classifies a {@link ServeEvent} into one of the core verdicts:
     * {@code "unmatched"}, {@code "proxied"}, or {@code "stub"}.
     */
    public static String classifyVerdict(ServeEvent event) {
        return classify(event).key();
    }
}
