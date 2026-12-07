package com.github.mattiasgreen.wiremock.journal.store;

import com.github.mattiasgreen.wiremock.journal.core.JournalConfigParser;
import com.github.mattiasgreen.wiremock.journal.engine.AdaptiveJournalCompactor;
import com.github.mattiasgreen.wiremock.journal.engine.DictionaryPool;
import com.github.mattiasgreen.wiremock.journal.engine.JournalConfig;
import com.github.mattiasgreen.wiremock.journal.engine.JournalMemoryGovernor;
import com.github.mattiasgreen.wiremock.journal.engine.JournalSearchIndex;
import com.github.mattiasgreen.wiremock.journal.engine.ZstdCodec;
import com.github.mattiasgreen.wiremock.journal.model.ClusterSignature;
import com.github.mattiasgreen.wiremock.journal.model.CompressedServeEvent;
import com.github.mattiasgreen.wiremock.journal.model.JournalStats;
import com.github.mattiasgreen.wiremock.support.IndexedBodyLookup;
import com.github.tomakehurst.wiremock.store.RequestJournalStore;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * High-density RequestJournalStore backed by in-memory Zstandard compression,
 * ingestion-time token indexing, and autonomous memory headroom governance.
 */
public final class CompressedRequestJournalStore implements RequestJournalStore, IndexedBodyLookup {

    private static final long REBALANCE_EVENT_THRESHOLD = 5_000L;
    private static final long REBALANCE_EVICTION_THRESHOLD = 1_000L;
    private static final long UNCOMPRESSED_OVERHEAD_BYTES = 512L;

    private final ConcurrentLinkedDeque<UUID> deque = new ConcurrentLinkedDeque<>();
    private final ConcurrentHashMap<UUID, ServeEvent> serveEvents = new ConcurrentHashMap<>();

    private final AdaptiveJournalCompactor compactor;
    private final JournalMemoryGovernor governor;
    private final JournalConfig config;

    private final AtomicLong rawBytesTotal = new AtomicLong(0);
    private final AtomicLong compressedBytesTotal = new AtomicLong(0);
    private final AtomicLong totalEvictions = new AtomicLong(0);
    private final Object evictionStatsLock = new Object();

    private final AtomicLong eventsSinceLastRebalance = new AtomicLong(0);
    private final AtomicLong evictionsSinceLastRebalance = new AtomicLong(0);
    private final AtomicBoolean isRebalancing = new AtomicBoolean(false);

    public CompressedRequestJournalStore() {
        this(JournalConfig.loadDefault());
    }

    public CompressedRequestJournalStore(JournalConfig config) {
        this(new AdaptiveJournalCompactor(config), new JournalMemoryGovernor(config));
    }

    public CompressedRequestJournalStore(
            ZstdCodec codec, DictionaryPool dictionaryPool, JournalMemoryGovernor governor) {
        this(codec, dictionaryPool, governor, JournalConfig.loadDefault());
    }

    public CompressedRequestJournalStore(
            ZstdCodec codec, DictionaryPool dictionaryPool, JournalMemoryGovernor governor, JournalConfig config) {
        this(new AdaptiveJournalCompactor(codec, dictionaryPool, new JournalSearchIndex(), config), governor);
    }

    public CompressedRequestJournalStore(AdaptiveJournalCompactor compactor, JournalMemoryGovernor governor) {
        this.compactor = Objects.requireNonNull(compactor, "compactor must not be null");
        this.governor = Objects.requireNonNull(governor, "governor must not be null");
        this.config = compactor.getConfig();

        this.governor.registerLowMemoryListener(reason -> pruneOldestBatch(20));

        if (config.compressionEnabled()) {
            this.compactor.getDictionaryPool().onDictionaryTrained(this::rebalanceClusterAsync);
        }
    }

    public JournalConfig getConfig() {
        return config;
    }

    public AdaptiveJournalCompactor getCompactor() {
        return compactor;
    }

    public JournalMemoryGovernor getGovernor() {
        return governor;
    }

    public JournalSearchIndex getSearchIndex() {
        return compactor.getSearchIndex();
    }

    public ZstdCodec getCodec() {
        return compactor.getCodec();
    }

    public DictionaryPool getDictionaryPool() {
        return compactor.getDictionaryPool();
    }

    public JournalMemoryGovernor getAntiOomGuard() {
        return governor;
    }

    public long getDecompressionCount() {
        return compactor.getSearchIndex().getTransientDecompressions();
    }

    @Override
    public Optional<Boolean> containsEventToken(UUID eventId, String token) {
        return compactor.getSearchIndex().containsEventToken(eventId, token);
    }

    @Override
    public void add(ServeEvent serveEvent) {
        if (serveEvent == null) {
            return;
        }

        ensureMemoryHeadroom();

        ServeEvent eventToStore = prepareEventForStorage(serveEvent);
        UUID id = eventToStore.getId();
        serveEvents.put(id, eventToStore);
        deque.addFirst(id);

        upgradeIfDictionaryBecameReady(id, eventToStore);

        rawBytesTotal.addAndGet(calculateRawSize(eventToStore));
        compressedBytesTotal.addAndGet(calculateStoredSize(eventToStore));

        if (config.compressionEnabled() && eventsSinceLastRebalance.incrementAndGet() >= REBALANCE_EVENT_THRESHOLD) {
            rebalanceAsync(false);
        }
    }

    @Override
    public Stream<ServeEvent> getAll() {
        return deque.stream().map(serveEvents::get).filter(Objects::nonNull);
    }

    @Override
    public void removeLast() {
        UUID id = deque.pollLast();
        if (id == null) {
            return;
        }
        ServeEvent removed = removeAndCountEviction(id);
        if (removed == null) {
            return;
        }
        decrementCountersAndIndex(id, removed);
        if (config.compressionEnabled()
                && evictionsSinceLastRebalance.incrementAndGet() >= REBALANCE_EVICTION_THRESHOLD) {
            rebalanceAsync(false);
        }
    }

    @Override
    public Stream<UUID> getAllKeys() {
        return deque.stream();
    }

    @Override
    public Optional<ServeEvent> get(UUID id) {
        return Optional.ofNullable(serveEvents.get(id));
    }

    @Override
    public void put(UUID id, ServeEvent serveEvent) {
        if (serveEvent == null || id == null) {
            return;
        }

        ServeEvent old = serveEvents.get(id);
        if (old != null) {
            decrementCountersAndIndex(id, old);
        }

        ServeEvent eventToStore = config.compressionEnabled() ? compactor.compact(serveEvent) : serveEvent;
        serveEvents.put(id, eventToStore);

        rawBytesTotal.addAndGet(calculateRawSize(eventToStore));
        compressedBytesTotal.addAndGet(calculateStoredSize(eventToStore));

        if (!deque.contains(id)) {
            deque.addFirst(id);
        }
    }

    @Override
    public void remove(UUID id) {
        if (id == null) {
            return;
        }
        deque.remove(id);
        ServeEvent removed = serveEvents.remove(id);
        if (removed != null) {
            decrementCountersAndIndex(id, removed);
        }
    }

    @Override
    public void clear() {
        deque.clear();
        serveEvents.clear();
        rawBytesTotal.set(0);
        compressedBytesTotal.set(0);
        compactor.clear();
    }

    public void pruneOldestBatch(int count) {
        for (int i = 0; i < count && !deque.isEmpty(); i++) {
            removeLast();
        }
    }

    public void rebalanceClusterAsync(ClusterSignature signature) {
        if (!config.compressionEnabled() || signature == null) {
            return;
        }
        Thread.ofVirtual().name("rebalance-" + signature.key()).start(() -> runClusterRebalancePasses(signature));
    }

    public void rebalanceAsync(boolean full) {
        if (!config.compressionEnabled() || !isRebalancing.compareAndSet(false, true)) {
            return;
        }
        eventsSinceLastRebalance.set(0);
        evictionsSinceLastRebalance.set(0);

        Thread.ofVirtual().name("rebalance-all").start(() -> {
            try {
                rebalanceAllEvents(full);
            } finally {
                isRebalancing.set(false);
            }
        });
    }

    public JournalStats getStats() {
        long raw = Math.max(0L, rawBytesTotal.get());
        long comp = Math.max(1L, compressedBytesTotal.get());
        double ratio = JournalConfigParser.compressionRatio(raw, comp);

        Runtime runtime = Runtime.getRuntime();
        long maxMem = runtime.maxMemory();
        long usedMem = runtime.totalMemory() - runtime.freeMemory();

        int retainedEvents;
        long evictions;
        synchronized (evictionStatsLock) {
            retainedEvents = serveEvents.size();
            evictions = totalEvictions.get();
        }

        return new JournalStats(
                retainedEvents,
                raw,
                comp,
                ratio,
                compactor.getDictionaryPool().getActiveDictionaryCount(),
                evictions,
                usedMem,
                maxMem);
    }

    /**
     * Resolves queries via the inverted token index with zero decompression on hits.
     * Falls back to transient decompression only when the query cannot be resolved via token index.
     */
    public List<UUID> search(String query) {
        if (query == null || query.isBlank()) {
            return new ArrayList<>(deque);
        }

        Optional<Set<UUID>> indexedMatches = compactor.getSearchIndex().search(query);
        if (indexedMatches.isPresent()) {
            return orderIndexedMatches(indexedMatches.get());
        }
        return fallbackLinearSearch(query);
    }

    private ServeEvent prepareEventForStorage(ServeEvent serveEvent) {
        if (config.compressionEnabled()) {
            return compactor.compact(serveEvent);
        }
        compactor.getSearchIndex().index(serveEvent.getId(), serveEvent);
        return serveEvent;
    }

    private void upgradeIfDictionaryBecameReady(UUID id, ServeEvent stored) {
        if (stored instanceof CompressedServeEvent c
                && !c.isUsedDictionary()
                && compactor.getDictionaryPool().hasDictionary(c.getSignature())) {
            upgradeEvent(id, c, c.getSignature());
        }
    }

    private ServeEvent removeAndCountEviction(UUID id) {
        synchronized (evictionStatsLock) {
            ServeEvent removed = serveEvents.remove(id);
            if (removed != null) {
                totalEvictions.incrementAndGet();
            }
            return removed;
        }
    }

    private void decrementCountersAndIndex(UUID id, ServeEvent removed) {
        rawBytesTotal.addAndGet(-calculateRawSize(removed));
        compressedBytesTotal.addAndGet(-calculateStoredSize(removed));
        compactor.getSearchIndex().remove(id);
    }

    private void ensureMemoryHeadroom() {
        int eventCount = deque.size();
        if (eventCount == 0) {
            return;
        }
        long currentMem = Math.max(0L, compressedBytesTotal.get());
        long avgSize = JournalConfigParser.averageEventSizeBytes(currentMem, eventCount);
        governor.ensureHeadroom(currentMem, avgSize, eventCount, this::pruneOldestBatch);
    }

    private void runClusterRebalancePasses(ClusterSignature signature) {
        for (int pass = 0; pass < 2; pass++) {
            upgradeClusterEvents(signature);
            if (pass == 0) {
                sleepQuietly(15L);
            }
        }
    }

    private void upgradeClusterEvents(ClusterSignature signature) {
        if (!compactor.getDictionaryPool().hasDictionary(signature)) {
            return;
        }
        for (UUID id : deque) {
            ServeEvent current = serveEvents.get(id);
            if (current instanceof CompressedServeEvent c
                    && !c.isUsedDictionary()
                    && signature.equals(c.getSignature())) {
                upgradeEvent(id, c, signature);
            }
        }
    }

    private void rebalanceAllEvents(boolean full) {
        for (UUID id : deque) {
            ServeEvent current = serveEvents.get(id);
            if (current instanceof CompressedServeEvent c) {
                rebalanceSingleEvent(id, c, full);
            }
        }
    }

    private void rebalanceSingleEvent(UUID id, CompressedServeEvent event, boolean full) {
        ClusterSignature targetSig = full ? ClusterSignature.of(event) : event.getSignature();
        boolean needsDictUpgrade =
                !event.isUsedDictionary() && compactor.getDictionaryPool().hasDictionary(targetSig);
        boolean signatureChanged = full && !targetSig.equals(event.getSignature());
        if (needsDictUpgrade || signatureChanged) {
            upgradeEvent(id, event, targetSig);
        }
    }

    private void upgradeEvent(UUID id, CompressedServeEvent oldEvent, ClusterSignature targetSig) {
        CompressedServeEvent upgraded = compactor.recompact(oldEvent, targetSig);
        ServeEvent previous = serveEvents.computeIfPresent(id, (k, existing) -> upgraded);
        if (previous != null) {
            long delta = upgraded.getStoredMemorySizeBytes() - oldEvent.getStoredMemorySizeBytes();
            compressedBytesTotal.addAndGet(delta);
        }
    }

    private List<UUID> orderIndexedMatches(Set<UUID> hitSet) {
        if (hitSet.isEmpty()) {
            return Collections.emptyList();
        }
        List<UUID> ordered = new ArrayList<>(hitSet.size());
        for (UUID id : deque) {
            if (hitSet.contains(id)) {
                ordered.add(id);
            }
        }
        return ordered;
    }

    private List<UUID> fallbackLinearSearch(String query) {
        List<UUID> matches = new ArrayList<>();
        for (UUID id : deque) {
            ServeEvent event = serveEvents.get(id);
            if (matchesUnindexedEvent(event, query)) {
                matches.add(id);
            }
        }
        return matches;
    }

    private boolean matchesUnindexedEvent(ServeEvent event, String query) {
        if (event instanceof CompressedServeEvent c) {
            compactor.getSearchIndex().recordTransientDecompression();
            return c.matchesText(query);
        }
        if (event == null) {
            return false;
        }
        String reqStr = event.getRequest() != null ? event.getRequest().getBodyAsString() : "";
        String respStr = event.getResponse() != null ? event.getResponse().getBodyAsString() : "";
        return reqStr.contains(query) || respStr.contains(query);
    }

    private long calculateRawSize(ServeEvent event) {
        if (event instanceof CompressedServeEvent c) {
            return (long) c.getRawRequestSize() + (long) c.getRawResponseSize();
        }
        return bodyLength(
                        event != null && event.getRequest() != null
                                ? event.getRequest().getBody()
                                : null)
                + bodyLength(
                        event != null && event.getResponse() != null
                                ? event.getResponse().getBody()
                                : null);
    }

    private long calculateStoredSize(ServeEvent event) {
        if (event instanceof CompressedServeEvent c) {
            return c.getStoredMemorySizeBytes();
        }
        return calculateRawSize(event) + UNCOMPRESSED_OVERHEAD_BYTES;
    }

    private static long bodyLength(byte[] body) {
        return body != null ? body.length : 0L;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
