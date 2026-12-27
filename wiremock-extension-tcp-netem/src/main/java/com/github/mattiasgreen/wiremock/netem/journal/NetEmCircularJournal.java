package com.github.mattiasgreen.wiremock.netem.journal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Thread-safe circular ring buffer journal for TCP NetEm proxy events.
 *
 * <p><strong>Memory &amp; Heap Sizing:</strong>
 * Designed for central mock servers handling concurrent high-volume CI/CD test suites.
 * Uses a pre-allocated ring buffer of {@link NetEmJournalEntry} records.
 * <ul>
 *   <li>Each entry shallow size: ~80-120 bytes.</li>
 *   <li>Default capacity: 10,000 entries (~1.2 MB heap).</li>
 *   <li>50,000 entries: ~6.1 MB heap.</li>
 *   <li>100,000 entries: ~12.2 MB heap.</li>
 * </ul>
 * Ring-buffer overwrites are O(1) with zero ongoing allocation overhead in steady state.
 */
public class NetEmCircularJournal {

    public static final int DEFAULT_CAPACITY = 10_000;
    public static final String CAPACITY_PROPERTY = "wiremock.netem.journal.capacity";

    private final Object lock = new Object();
    private final int capacity;
    private final NetEmJournalEntry[] ringBuffer;
    private long sequence;

    public NetEmCircularJournal() {
        this(resolveConfiguredCapacity());
    }

    public NetEmCircularJournal(int capacity) {
        this.capacity = Math.clamp(capacity, 100, 1_000_000);
        this.ringBuffer = new NetEmJournalEntry[this.capacity];
    }

    private static int resolveConfiguredCapacity() {
        String prop = System.getProperty(CAPACITY_PROPERTY);
        if (prop != null && !prop.isBlank()) {
            try {
                return Integer.parseInt(prop.trim());
            } catch (NumberFormatException ignored) {
                // fallback to default
            }
        }
        return DEFAULT_CAPACITY;
    }

    /**
     * Appends an entry to the circular journal ring buffer in O(1) time.
     */
    public void record(NetEmJournalEntry entry) {
        if (entry == null) {
            return;
        }
        synchronized (lock) {
            long seq = sequence++;
            int slot = (int) (seq % capacity);
            ringBuffer[slot] = entry;
        }
    }

    /**
     * Retrieves up to {@code limit} recent entries in reverse chronological order (newest first),
     * applying optional filters.
     */
    public List<NetEmJournalEntry> query(int limit, String proxyName, String scopeFilter, Boolean impaired) {
        int effectiveLimit = Math.clamp(limit <= 0 ? 100 : limit, 1, 1000);
        String normalizedProxy = normalizeFilter(proxyName);
        String normalizedScope = normalizeFilter(scopeFilter);

        List<NetEmJournalEntry> results = new ArrayList<>();
        synchronized (lock) {
            long minSeq = Math.max(0, sequence - capacity);
            for (long seq = sequence - 1; seq >= minSeq && results.size() < effectiveLimit; seq--) {
                NetEmJournalEntry entry = ringBuffer[(int) (seq % capacity)];
                if (entry != null
                        && entry.id() == seq
                        && matchesFilter(entry, normalizedProxy, normalizedScope, impaired)) {
                    results.add(entry);
                }
            }
        }
        return results;
    }

    /**
     * Atomically clears all entries in the ring buffer and resets the sequence counter.
     */
    public void clear() {
        synchronized (lock) {
            Arrays.fill(ringBuffer, null);
            sequence = 0;
        }
    }

    public int getCapacity() {
        return capacity;
    }

    public long getTotalRecordedCount() {
        synchronized (lock) {
            return sequence;
        }
    }

    private static String normalizeFilter(String value) {
        return value != null && !value.isBlank() ? value.toLowerCase(Locale.ROOT) : null;
    }

    private static boolean matchesFilter(
            NetEmJournalEntry entry, String normalizedProxy, String normalizedScope, Boolean impaired) {
        if (normalizedProxy != null
                && !entry.proxyName().toLowerCase(Locale.ROOT).contains(normalizedProxy)) {
            return false;
        }
        if (normalizedScope != null && !entry.scope().toLowerCase(Locale.ROOT).contains(normalizedScope)) {
            return false;
        }
        return impaired == null || entry.impaired() == impaired.booleanValue();
    }
}
