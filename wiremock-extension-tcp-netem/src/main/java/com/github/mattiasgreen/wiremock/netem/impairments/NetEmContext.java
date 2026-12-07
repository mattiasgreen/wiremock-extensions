package com.github.mattiasgreen.wiremock.netem.impairments;

import com.github.mattiasgreen.wiremock.netem.journal.NetEmCircularJournal;
import com.github.mattiasgreen.wiremock.netem.journal.NetEmJournalEntry;
import com.github.mattiasgreen.wiremock.netem.matcher.ByteStreamMatcher;
import com.github.mattiasgreen.wiremock.netem.model.NetEmStats;
import com.github.mattiasgreen.wiremock.netem.model.NetEmStreamDirection;
import java.net.Socket;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

public class NetEmContext {

    /**
     * Strongly-typed connection/transaction termination reason.
     */
    public sealed interface TerminationReason {
        TerminationReason NORMAL_EOF = new NormalEof();
        TerminationReason NORMAL_HTTP_RESPONSE = new NormalHttpResponse();
        TerminationReason RESET_PEER = new ResetPeer();
        TerminationReason LIMIT_DATA = new LimitData();
        TerminationReason SLOW_CLOSE = new SlowClose();
        TerminationReason TIMEOUT = new Timeout();

        String label();

        record NormalEof() implements TerminationReason {
            @Override
            public String label() {
                return "NORMAL_EOF";
            }
        }

        record NormalHttpResponse() implements TerminationReason {
            @Override
            public String label() {
                return "NORMAL_HTTP_RESPONSE";
            }
        }

        record ResetPeer() implements TerminationReason {
            @Override
            public String label() {
                return "RESET_PEER";
            }
        }

        record LimitData() implements TerminationReason {
            @Override
            public String label() {
                return "LIMIT_DATA";
            }
        }

        record SlowClose() implements TerminationReason {
            @Override
            public String label() {
                return "SLOW_CLOSE";
            }
        }

        record Timeout() implements TerminationReason {
            @Override
            public String label() {
                return "TIMEOUT";
            }
        }

        record ConnectFailed(String detail) implements TerminationReason {
            public ConnectFailed {
                detail = detail != null ? detail : "";
            }

            @Override
            public String label() {
                return "CONNECT_FAILED: " + detail;
            }
        }
    }

    /**
     * Algebraic per-HTTP transaction lifecycle state (eliminates scattered mutable {@code tx*} fields).
     */
    public sealed interface TxState {
        record Idle() implements TxState {}

        final class Active implements TxState {
            private final long startTimeEpochMs;
            private final AtomicLong bytesUpstream = new AtomicLong(0);
            private final AtomicLong bytesDownstream = new AtomicLong(0);
            private final Set<String> appliedToxics = ConcurrentHashMap.newKeySet();
            private volatile String scope;
            private volatile TerminationReason terminationReason = TerminationReason.NORMAL_EOF;

            Active(long startTimeEpochMs, String initialScope) {
                this.startTimeEpochMs = startTimeEpochMs;
                this.scope = initialScope;
            }

            long startTimeEpochMs() {
                return startTimeEpochMs;
            }

            void addBytesUpstream(long bytes) {
                bytesUpstream.addAndGet(bytes);
            }

            void addBytesDownstream(long bytes) {
                bytesDownstream.addAndGet(bytes);
            }

            long bytesUpstream() {
                return bytesUpstream.get();
            }

            long bytesDownstream() {
                return bytesDownstream.get();
            }

            void markToxicApplied(String toxicName) {
                appliedToxics.add(toxicName);
            }

            boolean isImpaired() {
                return !appliedToxics.isEmpty();
            }

            String appliedToxicsString() {
                return String.join(", ", appliedToxics);
            }

            String scope() {
                return scope;
            }

            void setScope(String scope) {
                this.scope = scope;
            }

            TerminationReason terminationReason() {
                return terminationReason;
            }

            void setTerminationReason(TerminationReason reason) {
                this.terminationReason = reason;
            }
        }
    }

    private static final TxState IDLE = new TxState.Idle();

    private final long connectionId;
    private final String proxyName;
    private final Socket clientSocket;
    private final Socket targetSocket;
    private final NetEmStats stats;
    private final ConcurrentMap<String, Boolean> toxicityDecisions = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, AtomicLong> byteCounters = new ConcurrentHashMap<>();
    private final Set<String> appliedToxics = ConcurrentHashMap.newKeySet();
    private final AtomicLong bytesUpstream = new AtomicLong(0);
    private final AtomicLong bytesDownstream = new AtomicLong(0);
    private final long startTimeEpochMs = System.currentTimeMillis();
    private volatile String scope = "";
    private volatile TerminationReason terminationReason = TerminationReason.NORMAL_EOF;

    // Retain initial upstream bytes (up to 8192 bytes) for late-binding declarative stub toxic matching
    private final java.io.ByteArrayOutputStream upstreamBuffer = new java.io.ByteArrayOutputStream(8192);

    // Dynamic stream pattern scanners and match state
    private final ConcurrentMap<String, ByteStreamMatcher.StreamScanner> scanners = new ConcurrentHashMap<>();
    private final Set<String> matchedToxicNames = ConcurrentHashMap.newKeySet();

    // Per-HTTP transaction tracking (for keep-alive connection reuse)
    private final AtomicReference<TxState> txState = new AtomicReference<>(IDLE);

    public NetEmContext(long connectionId, Socket clientSocket, Socket targetSocket, NetEmStats stats) {
        this(connectionId, "default", clientSocket, targetSocket, stats);
    }

    public NetEmContext(
            long connectionId, String proxyName, Socket clientSocket, Socket targetSocket, NetEmStats stats) {
        this.connectionId = connectionId;
        this.proxyName = proxyName != null ? proxyName : "default";
        this.clientSocket = Objects.requireNonNull(clientSocket, "clientSocket must not be null");
        this.targetSocket = Objects.requireNonNull(targetSocket, "targetSocket must not be null");
        this.stats = Objects.requireNonNull(stats, "stats must not be null");
    }

    public long getConnectionId() {
        return connectionId;
    }

    public String getProxyName() {
        return proxyName;
    }

    public Socket getClientSocket() {
        return clientSocket;
    }

    public Socket getTargetSocket() {
        return targetSocket;
    }

    public NetEmStats getStats() {
        return stats;
    }

    public String getScope() {
        return scope;
    }

    public void setScope(String scope) {
        String normalized = scope != null ? scope : "";
        this.scope = normalized;
        if (txState.get() instanceof TxState.Active active) {
            active.setScope(normalized);
        }
    }

    /**
     * @deprecated Use {@link #getScope()} instead.
     */
    @Deprecated
    public String getCorrelationId() {
        return scope;
    }

    /**
     * @deprecated Use {@link #setScope(String)} instead.
     */
    @Deprecated
    public void setCorrelationId(String correlationId) {
        setScope(correlationId);
    }

    public long getStartTimeEpochMs() {
        return startTimeEpochMs;
    }

    public long getDurationMs() {
        return Math.max(0, System.currentTimeMillis() - startTimeEpochMs);
    }

    public void addBytesUpstream(long bytes) {
        bytesUpstream.addAndGet(bytes);
        stats.addBytesUpstream(bytes);
        if (txState.get() instanceof TxState.Active active) {
            active.addBytesUpstream(bytes);
        }
    }

    public void addBytesDownstream(long bytes) {
        bytesDownstream.addAndGet(bytes);
        stats.addBytesDownstream(bytes);
        if (txState.get() instanceof TxState.Active active) {
            active.addBytesDownstream(bytes);
        }
    }

    public long getBytesUpstream() {
        return bytesUpstream.get();
    }

    public long getBytesDownstream() {
        return bytesDownstream.get();
    }

    public void markToxicApplied(String toxicName) {
        if (toxicName != null && !toxicName.isBlank()) {
            appliedToxics.add(toxicName);
            stats.incrementImpairmentsInjected(toxicName);
            if (txState.get() instanceof TxState.Active active) {
                active.markToxicApplied(toxicName);
            }
        }
    }

    public boolean isImpaired() {
        return !appliedToxics.isEmpty();
    }

    public Set<String> getAppliedToxics() {
        return Collections.unmodifiableSet(appliedToxics);
    }

    public String getAppliedToxicsString() {
        return String.join(", ", appliedToxics);
    }

    public TerminationReason getTerminationReason() {
        return terminationReason;
    }

    public void setTerminationReason(TerminationReason terminationReason) {
        if (terminationReason != null) {
            this.terminationReason = terminationReason;
            if (txState.get() instanceof TxState.Active active) {
                active.setTerminationReason(terminationReason);
            }
        }
    }

    // --- Stream Pattern Matching State ---

    public ByteStreamMatcher.StreamScanner getOrCreateScanner(String toxicName, String pattern, String patternType) {
        return scanners.computeIfAbsent(toxicName, k -> new ByteStreamMatcher(pattern, patternType).createScanner());
    }

    public void markPatternMatched(String toxicName, String pattern) {
        if (toxicName != null) {
            matchedToxicNames.add(toxicName);
        }
        if (pattern != null && !pattern.isBlank() && (this.scope == null || this.scope.isBlank())) {
            this.scope = pattern;
            if (txState.get() instanceof TxState.Active active) {
                active.setScope(pattern);
            }
        }
    }

    public boolean hasMatchedToxic(String toxicName) {
        return toxicName != null && matchedToxicNames.contains(toxicName);
    }

    public synchronized void recordUpstreamBytes(byte[] buffer, int offset, int length) {
        if (upstreamBuffer.size() < 8192 && buffer != null && length > 0) {
            int toWrite = Math.min(length, 8192 - upstreamBuffer.size());
            upstreamBuffer.write(buffer, offset, toWrite);
        }
    }

    public synchronized boolean matchesUpstreamPrefix(String pattern, String patternType) {
        if (pattern == null || pattern.isBlank()) {
            return true;
        }
        byte[] bytes = upstreamBuffer.toByteArray();
        if (bytes.length == 0) {
            return false;
        }
        ByteStreamMatcher matcher = new ByteStreamMatcher(pattern, patternType);
        return matcher.matches(bytes, 0, bytes.length);
    }

    // --- Per-transaction lifecycle methods ---

    public void startTransaction() {
        startTransaction("");
    }

    public void startTransaction(String initialScope) {
        String normalizedScope = initialScope != null ? initialScope : "";
        if (!normalizedScope.isBlank()) {
            this.scope = normalizedScope;
        }
        txState.set(new TxState.Active(System.currentTimeMillis(), normalizedScope));
        matchedToxicNames.clear();
        synchronized (this) {
            upstreamBuffer.reset();
        }
        for (ByteStreamMatcher.StreamScanner scanner : scanners.values()) {
            scanner.reset();
        }
    }

    /**
     * Ensures a transaction is active for downstream/server-first traffic without clearing
     * upstream pattern-match state or buffered request bytes (prevents keep-alive races).
     */
    public void ensureTransactionActive() {
        txState.compareAndSet(IDLE, new TxState.Active(System.currentTimeMillis(), ""));
    }

    public TxState getTxState() {
        return txState.get();
    }

    public boolean isTransactionActive() {
        return txState.get() instanceof TxState.Active;
    }

    public void completeTransaction(NetEmCircularJournal journal, TerminationReason defaultReason) {
        TxState previous = txState.getAndSet(IDLE);
        if (!(previous instanceof TxState.Active active)) {
            return;
        }
        long duration = Math.max(0, System.currentTimeMillis() - active.startTimeEpochMs());
        long up = active.bytesUpstream();
        long down = active.bytesDownstream();
        boolean impaired = active.isImpaired();
        if (up == 0 && down == 0 && !impaired) {
            return;
        }
        TerminationReason reason = active.terminationReason() instanceof TerminationReason.NormalEof
                ? defaultReason
                : active.terminationReason();

        stats.recordTransferCompletion(impaired, up, down);

        String clientAddr = clientSocket.getRemoteSocketAddress() != null
                ? clientSocket.getRemoteSocketAddress().toString()
                : "unknown";
        String recordedScope = !active.scope().isBlank() ? active.scope() : scope;

        NetEmJournalEntry entry = new NetEmJournalEntry(
                journal.getTotalRecordedCount(),
                active.startTimeEpochMs(),
                proxyName,
                clientAddr,
                recordedScope,
                duration,
                up,
                down,
                impaired,
                active.appliedToxicsString(),
                reason.label());
        journal.record(entry);
    }

    public Socket getSourceSocket(NetEmStreamDirection direction) {
        return direction == NetEmStreamDirection.UPSTREAM ? clientSocket : targetSocket;
    }

    public Socket getDestinationSocket(NetEmStreamDirection direction) {
        return direction == NetEmStreamDirection.UPSTREAM ? targetSocket : clientSocket;
    }

    public boolean computeToxicityDecision(String toxicName, BooleanSupplier decision) {
        Objects.requireNonNull(toxicName, "toxicName must not be null");
        Objects.requireNonNull(decision, "decision must not be null");
        return toxicityDecisions.computeIfAbsent(toxicName, k -> decision.getAsBoolean());
    }

    public AtomicLong getOrCreateByteCounter(String key) {
        Objects.requireNonNull(key, "key must not be null");
        return byteCounters.computeIfAbsent(key, k -> new AtomicLong(0));
    }

    public boolean isClosed() {
        return clientSocket.isClosed() || targetSocket.isClosed();
    }
}
