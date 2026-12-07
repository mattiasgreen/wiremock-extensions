package com.github.mattiasgreen.wiremock.journal.engine;

import com.github.mattiasgreen.wiremock.journal.core.SearchTokenizer;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Humble Shell maintaining an in-memory inverted token index for sub-millisecond zero-decompression
 * search, delegating tokenization and query planning to {@link SearchTokenizer}.
 */
public class JournalSearchIndex {

    private final ConcurrentHashMap<String, Set<UUID>> tokenToEvents = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<String>> eventToTokens = new ConcurrentHashMap<>();
    private final Set<UUID> completeEvents = ConcurrentHashMap.newKeySet();

    private final AtomicLong totalSearches = new AtomicLong(0);
    private final AtomicLong indexHits = new AtomicLong(0);
    private final AtomicLong transientDecompressions = new AtomicLong(0);

    public void index(UUID id, ServeEvent event) {
        if (id == null || event == null) {
            return;
        }

        List<String> segments = new ArrayList<>();
        boolean oversized = collectSegments(event, segments);
        SearchTokenizer.ExtractionResult extracted = SearchTokenizer.extractFromSegments(segments, oversized);

        updateCompleteness(id, extracted.complete());
        if (extracted.tokens().isEmpty()) {
            return;
        }

        eventToTokens.put(id, extracted.tokens());
        for (String token : extracted.tokens()) {
            tokenToEvents
                    .computeIfAbsent(token, k -> ConcurrentHashMap.newKeySet())
                    .add(id);
        }
    }

    public void remove(UUID id) {
        if (id == null) {
            return;
        }
        completeEvents.remove(id);
        Set<String> tokens = eventToTokens.remove(id);
        if (tokens == null) {
            return;
        }
        for (String token : tokens) {
            removeEventFromToken(token, id);
        }
    }

    public void clear() {
        tokenToEvents.clear();
        eventToTokens.clear();
        completeEvents.clear();
    }

    public Optional<Boolean> containsEventToken(UUID eventId, String rawToken) {
        if (eventId == null || rawToken == null) {
            return Optional.empty();
        }
        Optional<String> normalizedOpt = SearchTokenizer.normalizeLookupToken(rawToken);
        if (normalizedOpt.isEmpty()) {
            return Optional.empty();
        }

        Set<String> tokens = eventToTokens.getOrDefault(eventId, Collections.emptySet());
        SearchTokenizer.TokenMatchDecision decision =
                SearchTokenizer.evaluateEventToken(normalizedOpt.get(), tokens, completeEvents.contains(eventId));
        if (!(decision instanceof SearchTokenizer.TokenMatchDecision.Undecidable)) {
            indexHits.incrementAndGet();
        }
        return decision.toOptionalBoolean();
    }

    public Optional<Set<UUID>> search(String query) {
        totalSearches.incrementAndGet();
        if (query == null) {
            return Optional.of(Collections.emptySet());
        }
        return switch (SearchTokenizer.planQuery(query)) {
            case SearchTokenizer.QueryPlan.EmptyQuery ignored -> Optional.of(Collections.emptySet());
            case SearchTokenizer.QueryPlan.FallbackRequired ignored -> Optional.empty();
            case SearchTokenizer.QueryPlan.IndexedTokens indexed -> intersectTokens(indexed.tokens());
        };
    }

    public void recordTransientDecompression() {
        transientDecompressions.incrementAndGet();
    }

    public long getTotalSearches() {
        return totalSearches.get();
    }

    public long getIndexHits() {
        return indexHits.get();
    }

    public long getTransientDecompressions() {
        return transientDecompressions.get();
    }

    public int getIndexedTokenCount() {
        return tokenToEvents.size();
    }

    public int getIndexedEventCount() {
        return eventToTokens.size();
    }

    private Optional<Set<UUID>> intersectTokens(List<String> validTokens) {
        Set<UUID> intersection = null;
        for (String token : validTokens) {
            Set<UUID> matches = tokenToEvents.get(token);
            if (matches == null || matches.isEmpty()) {
                indexHits.incrementAndGet();
                return Optional.of(Collections.emptySet());
            }
            intersection = mergeIntersection(intersection, matches);
            if (intersection.isEmpty()) {
                indexHits.incrementAndGet();
                return Optional.of(Collections.emptySet());
            }
        }
        indexHits.incrementAndGet();
        return Optional.of(intersection != null ? intersection : Collections.emptySet());
    }

    private static Set<UUID> mergeIntersection(Set<UUID> current, Set<UUID> matches) {
        if (current == null) {
            return new HashSet<>(matches);
        }
        current.retainAll(matches);
        return current;
    }

    private void updateCompleteness(UUID id, boolean complete) {
        if (complete) {
            completeEvents.add(id);
        } else {
            completeEvents.remove(id);
        }
    }

    private void removeEventFromToken(String token, UUID id) {
        Set<UUID> events = tokenToEvents.get(token);
        if (events != null) {
            events.remove(id);
            if (events.isEmpty()) {
                tokenToEvents.remove(token, Collections.emptySet());
            }
        }
    }

    private boolean collectSegments(ServeEvent event, List<String> segments) {
        boolean oversized = false;
        if (event.getRequest() != null) {
            if (event.getRequest().getUrl() != null) {
                segments.add(event.getRequest().getUrl());
            }
            collectHeaderSegments(event.getRequest().getHeaders(), segments);
            oversized |= collectBodySegment(event.getRequest().getBody(), segments);
        }
        if (event.getResponse() != null) {
            oversized |= collectBodySegment(event.getResponse().getBody(), segments);
        }
        return oversized;
    }

    private void collectHeaderSegments(
            com.github.tomakehurst.wiremock.http.HttpHeaders headers, List<String> segments) {
        if (headers == null) {
            return;
        }
        for (HttpHeader header : headers.all()) {
            if (SearchTokenizer.isIndexableHeaderKey(header.key())) {
                segments.addAll(header.values());
            }
        }
    }

    private boolean collectBodySegment(byte[] body, List<String> segments) {
        if (body == null || body.length == 0) {
            return false;
        }
        if (body.length > SearchTokenizer.MAX_INDEXABLE_BODY_BYTES) {
            return true;
        }
        segments.add(new String(body, StandardCharsets.UTF_8));
        return false;
    }
}
