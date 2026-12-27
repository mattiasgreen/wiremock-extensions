package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualQueueRules;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import javax.transaction.xa.Xid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.buffer.type.ServiceBuffer;
import se.laz.casual.api.queue.QueueErrorCode;
import se.laz.casual.api.queue.QueueMessage;
import se.laz.casual.api.xa.XID;
import se.laz.casual.network.ProtocolVersion;
import se.laz.casual.network.protocol.messages.domain.Queue;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueReplyMessage;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueRequestMessage;
import se.laz.casual.network.protocol.messages.queue.CasualEnqueueReplyMessage;
import se.laz.casual.network.protocol.messages.queue.CasualEnqueueRequestMessage;
import se.laz.casual.network.protocol.messages.queue.DequeueMessage;
import se.laz.casual.network.protocol.messages.queue.EnqueueMessage;

/**
 * Thread-safe in-memory store for Casual Queue simulation.
 * Manages FIFO queues, dead letter queues (&lt;queue&gt;.error), retry counts,
 * rollback retry delays, and 2PC/XA transaction commit/rollback enlistment.
 */
public class CasualQueueStore {

    private static final Logger LOG = LoggerFactory.getLogger(CasualQueueStore.class);

    public static final long DEFAULT_RETRIES = 3L;
    public static final long DEFAULT_RETRY_DELAY_MS = 1000L;

    public static class QueueConfig {
        private final String name;
        private final long retries;
        private final long retryDelayMs;
        private final boolean enqueueEnabled;
        private final boolean dequeueEnabled;

        public QueueConfig(
                String name, long retries, long retryDelayMs, boolean enqueueEnabled, boolean dequeueEnabled) {
            this.name = Objects.requireNonNull(name, "name must not be null");
            this.retries = retries >= 0 ? retries : DEFAULT_RETRIES;
            this.retryDelayMs = retryDelayMs >= 0 ? retryDelayMs : DEFAULT_RETRY_DELAY_MS;
            this.enqueueEnabled = enqueueEnabled;
            this.dequeueEnabled = dequeueEnabled;
        }

        public String getName() {
            return name;
        }

        public long getRetries() {
            return retries;
        }

        public long getRetryDelayMs() {
            return retryDelayMs;
        }

        public boolean isEnqueueEnabled() {
            return enqueueEnabled;
        }

        public boolean isDequeueEnabled() {
            return dequeueEnabled;
        }
    }

    public static class StoredMessage {
        private final UUID id;
        private final String correlationInformation;
        private final String replyQueue;
        private final ServiceBuffer payload;
        private volatile Instant availableSince;
        private final AtomicLong redelivered = new AtomicLong(0);
        private final Instant timestamp;

        public StoredMessage(
                UUID id,
                String correlationInformation,
                String replyQueue,
                ServiceBuffer payload,
                Instant availableSince) {
            this.id = Objects.requireNonNullElseGet(id, UUID::randomUUID);
            this.correlationInformation = Objects.requireNonNullElse(correlationInformation, "");
            this.replyQueue = Objects.requireNonNullElse(replyQueue, "");
            this.payload = payload;
            this.availableSince = Objects.requireNonNullElseGet(availableSince, Instant::now);
            this.timestamp = Instant.now();
        }

        public UUID getId() {
            return id;
        }

        public String getCorrelationInformation() {
            return correlationInformation;
        }

        public String getReplyQueue() {
            return replyQueue;
        }

        public ServiceBuffer getPayload() {
            return payload;
        }

        public Instant getAvailableSince() {
            return availableSince;
        }

        public void setAvailableSince(Instant availableSince) {
            this.availableSince = availableSince;
        }

        public long getRedelivered() {
            return redelivered.get();
        }

        public void incrementRedelivered() {
            this.redelivered.incrementAndGet();
        }

        public Instant getTimestamp() {
            return timestamp;
        }

        public DequeueMessage toDequeueMessage() {
            QueueMessage qm = QueueMessage.createBuilder()
                    .withId(id)
                    .withCorrelationInformation(correlationInformation)
                    .withReplyQueue(replyQueue)
                    .withPayload(payload)
                    .withRedelivered(redelivered.get())
                    .withAvailableSince(availableSince)
                    .withTimestamp(timestamp)
                    .build();
            return DequeueMessage.of(qm);
        }
    }

    private record TxEnqueueEntry(String queueName, StoredMessage message) {}

    private record TxDequeueEntry(String queueName, StoredMessage message) {}

    private final int maxQueueDepth;
    private final int maxInFlightTransactions;
    private final Map<String, QueueConfig> queueConfigs = new ConcurrentHashMap<>();
    private final Map<String, Deque<StoredMessage>> queues = new ConcurrentHashMap<>();
    private final Map<Xid, List<TxEnqueueEntry>> uncommittedEnqueues = new ConcurrentHashMap<>();
    private final Map<Xid, List<TxDequeueEntry>> inFlightDequeues = new ConcurrentHashMap<>();
    private final Map<Xid, Instant> activeTransactionTimestamps = new ConcurrentHashMap<>();

    public CasualQueueStore() {
        this(CasualQueueRules.DEFAULT_MAX_QUEUE_DEPTH, CasualQueueRules.DEFAULT_MAX_IN_FLIGHT_TRANSACTIONS);
    }

    public CasualQueueStore(int maxQueueDepth, int maxInFlightTransactions) {
        this.maxQueueDepth = maxQueueDepth > 0 ? maxQueueDepth : CasualQueueRules.DEFAULT_MAX_QUEUE_DEPTH;
        this.maxInFlightTransactions = maxInFlightTransactions > 0
                ? maxInFlightTransactions
                : CasualQueueRules.DEFAULT_MAX_IN_FLIGHT_TRANSACTIONS;
    }

    public int getMaxQueueDepth() {
        return maxQueueDepth;
    }

    public int getMaxInFlightTransactions() {
        return maxInFlightTransactions;
    }

    public synchronized int getActiveTransactionCount() {
        return activeTransactionTimestamps.size();
    }

    public synchronized void createQueue(String name, long retries, long retryDelayMs) {
        queueConfigs.put(name, new QueueConfig(name, retries, retryDelayMs, true, true));
        queues.computeIfAbsent(name, k -> new ArrayDeque<>());
        // Auto-create DLQ (.error)
        String dlqName = name + ".error";
        queueConfigs.putIfAbsent(dlqName, new QueueConfig(dlqName, 0, 0, true, true));
        queues.computeIfAbsent(dlqName, k -> new ArrayDeque<>());
    }

    public synchronized QueueConfig getOrCreateConfig(String name) {
        QueueConfig config = queueConfigs.get(name);
        if (config == null) {
            createQueue(name, DEFAULT_RETRIES, DEFAULT_RETRY_DELAY_MS);
            return queueConfigs.get(name);
        }
        return config;
    }

    public synchronized CasualEnqueueReplyMessage enqueue(
            CasualEnqueueRequestMessage request, ProtocolVersion version) {
        String queueName = request.getQueueName();
        EnqueueMessage em = request.getMessage();
        QueueConfig config = getOrCreateConfig(queueName);

        if (!config.isEnqueueEnabled()) {
            return buildEnqueueReply(request.getExecution(), UUID.randomUUID(), version, QueueErrorCode.SYSTEM);
        }

        UUID messageId = Objects.requireNonNullElseGet(em.getId(), UUID::randomUUID);
        StoredMessage stored = new StoredMessage(
                messageId, em.getCorrelationInformation(), em.getReplyQueue(), em.getPayload(), em.getAvailableSince());

        Xid xid = request.getXid();
        Instant now = Instant.now();
        if (isTransactional(xid)) {
            if (!registerActiveTransaction(xid, now)) {
                LOG.warn(
                        "[CASUAL-QUEUE-STORE] In-flight transaction limit ({}) reached; rejecting transactional enqueue on queue={}",
                        maxInFlightTransactions,
                        sanitizeLog(queueName));
                return buildEnqueueReply(request.getExecution(), messageId, version, QueueErrorCode.SYSTEM);
            }
            uncommittedEnqueues
                    .computeIfAbsent(xid, k -> new CopyOnWriteArrayList<>())
                    .add(new TxEnqueueEntry(queueName, stored));
            LOG.debug(
                    "[CASUAL-QUEUE-STORE] Staged uncommitted enqueue id={} on queue={} tx={}",
                    messageId,
                    sanitizeLog(queueName),
                    sanitizeLog(String.valueOf(xid)));
        } else {
            Deque<StoredMessage> q = queues.computeIfAbsent(queueName, k -> new ArrayDeque<>());
            if (CasualQueueRules.isQueueCapacityExceeded(q.size(), maxQueueDepth)) {
                LOG.warn(
                        "[CASUAL-QUEUE-STORE] Queue [{}] reached max depth ({}); rejecting enqueue",
                        sanitizeLog(queueName),
                        maxQueueDepth);
                return buildEnqueueReply(request.getExecution(), messageId, version, QueueErrorCode.SYSTEM);
            }
            q.addLast(stored);
            LOG.debug("[CASUAL-QUEUE-STORE] Direct enqueue id={} on queue={}", messageId, sanitizeLog(queueName));
        }

        return buildEnqueueReply(request.getExecution(), messageId, version, QueueErrorCode.OK);
    }

    public synchronized CasualDequeueReplyMessage dequeue(
            CasualDequeueRequestMessage request, ProtocolVersion version) {
        String queueName = request.getQueueName();
        QueueConfig config = getOrCreateConfig(queueName);

        if (!config.isDequeueEnabled()) {
            return buildDequeueReply(request.getExecution(), Collections.emptyList(), version, QueueErrorCode.SYSTEM);
        }

        Xid xid = request.getXid();
        Instant now = Instant.now();
        if (isTransactional(xid) && !registerActiveTransaction(xid, now)) {
            LOG.warn(
                    "[CASUAL-QUEUE-STORE] In-flight transaction limit ({}) reached; rejecting transactional dequeue on queue={}",
                    maxInFlightTransactions,
                    sanitizeLog(queueName));
            return buildDequeueReply(request.getExecution(), Collections.emptyList(), version, QueueErrorCode.SYSTEM);
        }

        Deque<StoredMessage> q = queues.computeIfAbsent(queueName, k -> new ArrayDeque<>());
        StoredMessage selected = findNextAvailable(q, now);
        if (selected == null) {
            return buildDequeueReply(
                    request.getExecution(), Collections.emptyList(), version, QueueErrorCode.NO_MESSAGE);
        }

        q.remove(selected);
        if (isTransactional(xid)) {
            inFlightDequeues
                    .computeIfAbsent(xid, k -> new CopyOnWriteArrayList<>())
                    .add(new TxDequeueEntry(queueName, selected));
            LOG.debug(
                    "[CASUAL-QUEUE-STORE] In-flight transactional dequeue id={} on queue={} tx={}",
                    selected.getId(),
                    sanitizeLog(queueName),
                    sanitizeLog(String.valueOf(xid)));
        } else {
            LOG.debug(
                    "[CASUAL-QUEUE-STORE] Direct dequeue id={} on queue={}", selected.getId(), sanitizeLog(queueName));
        }

        List<DequeueMessage> messages = List.of(selected.toDequeueMessage());
        return buildDequeueReply(request.getExecution(), messages, version, QueueErrorCode.OK);
    }

    private static StoredMessage findNextAvailable(Deque<StoredMessage> queue, Instant now) {
        for (StoredMessage candidate : queue) {
            if (!candidate.getAvailableSince().isAfter(now)) {
                return candidate;
            }
        }
        return null;
    }

    private boolean registerActiveTransaction(Xid xid, Instant now) {
        boolean alreadyTracked = activeTransactionTimestamps.containsKey(xid);
        if (CasualQueueRules.isInFlightTransactionLimitExceeded(
                activeTransactionTimestamps.size(), alreadyTracked, maxInFlightTransactions)) {
            reapExpiredTransactions(now, CasualQueueRules.DEFAULT_TRANSACTION_TTL);
            if (CasualQueueRules.isInFlightTransactionLimitExceeded(
                    activeTransactionTimestamps.size(), false, maxInFlightTransactions)) {
                return false;
            }
        }
        activeTransactionTimestamps.putIfAbsent(xid, now);
        return true;
    }

    public synchronized void commit(Xid xid) {
        if (!isTransactional(xid)) {
            return;
        }
        activeTransactionTimestamps.remove(xid);

        List<TxEnqueueEntry> enqueues = uncommittedEnqueues.remove(xid);
        if (enqueues != null) {
            for (TxEnqueueEntry entry : enqueues) {
                Deque<StoredMessage> targetQueue = queues.computeIfAbsent(entry.queueName, k -> new ArrayDeque<>());
                if (CasualQueueRules.isQueueCapacityExceeded(targetQueue.size(), maxQueueDepth)) {
                    LOG.warn(
                            "[CASUAL-QUEUE-STORE] Queue [{}] reached max depth ({}) during commit; dropping id={}",
                            sanitizeLog(entry.queueName),
                            maxQueueDepth,
                            entry.message.getId());
                    continue;
                }
                targetQueue.addLast(entry.message);
                LOG.debug(
                        "[CASUAL-QUEUE-STORE] Committed enqueue id={} to queue={}",
                        entry.message.getId(),
                        sanitizeLog(entry.queueName));
            }
        }

        List<TxDequeueEntry> dequeues = inFlightDequeues.remove(xid);
        if (dequeues != null) {
            for (TxDequeueEntry entry : dequeues) {
                LOG.debug(
                        "[CASUAL-QUEUE-STORE] Committed dequeue (permanently consumed) id={} from queue={}",
                        entry.message.getId(),
                        sanitizeLog(entry.queueName));
            }
        }
    }

    public synchronized void rollback(Xid xid) {
        rollbackAt(xid, Instant.now());
    }

    public synchronized int reapExpiredTransactions(Instant now, Duration ttl) {
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(ttl, "ttl must not be null");
        List<Xid> expired = new ArrayList<>();
        for (Map.Entry<Xid, Instant> entry : activeTransactionTimestamps.entrySet()) {
            if (CasualQueueRules.isTransactionExpired(entry.getValue(), now, ttl)) {
                expired.add(entry.getKey());
            }
        }
        for (Xid xid : expired) {
            LOG.warn(
                    "[CASUAL-QUEUE-STORE] Reaping expired transaction tx={} (ttl={})",
                    sanitizeLog(String.valueOf(xid)),
                    ttl);
            rollbackAt(xid, now);
        }
        return expired.size();
    }

    private void rollbackAt(Xid xid, Instant now) {
        if (!isTransactional(xid)) {
            return;
        }
        activeTransactionTimestamps.remove(xid);

        List<TxEnqueueEntry> enqueues = uncommittedEnqueues.remove(xid);
        if (enqueues != null) {
            LOG.debug(
                    "[CASUAL-QUEUE-STORE] Rolled back and discarded {} uncommitted enqueue(s) for tx={}",
                    enqueues.size(),
                    sanitizeLog(String.valueOf(xid)));
        }

        List<TxDequeueEntry> dequeues = inFlightDequeues.remove(xid);
        if (dequeues != null) {
            restoreRolledBackDequeues(dequeues, now);
        }
    }

    private void restoreRolledBackDequeues(List<TxDequeueEntry> dequeues, Instant now) {
        List<TxDequeueEntry> toRequeue = new ArrayList<>();
        for (TxDequeueEntry entry : dequeues) {
            QueueConfig config = getOrCreateConfig(entry.queueName);
            entry.message.incrementRedelivered();
            CasualQueueRules.RollbackDisposition disposition = CasualQueueRules.decideRollbackDisposition(
                    entry.queueName,
                    entry.message.getRedelivered(),
                    config.getRetries(),
                    config.getRetryDelayMs(),
                    now);
            if (disposition instanceof CasualQueueRules.RollbackDisposition.RouteToDlq dlq) {
                routeMessageToDlq(entry, config, dlq.dlqName());
            } else if (disposition instanceof CasualQueueRules.RollbackDisposition.RequeueWithDelay requeue) {
                entry.message.setAvailableSince(requeue.availableSince());
                toRequeue.add(entry);
            }
        }
        // Push back onto queue head in reverse order so original FIFO order (M1, M2, M3) is preserved.
        for (TxDequeueEntry entry : CasualQueueRules.reverseForHeadReinsertion(toRequeue)) {
            QueueConfig config = getOrCreateConfig(entry.queueName);
            queues.computeIfAbsent(entry.queueName, k -> new ArrayDeque<>()).addFirst(entry.message);
            LOG.info(
                    "[CASUAL-QUEUE-STORE] Rolled back dequeue id={}. Retry count {}/{}, delayed until {}",
                    entry.message.getId(),
                    entry.message.getRedelivered(),
                    config.getRetries(),
                    entry.message.getAvailableSince());
        }
    }

    private void routeMessageToDlq(TxDequeueEntry entry, QueueConfig config, String dlqName) {
        getOrCreateConfig(dlqName);
        queues.computeIfAbsent(dlqName, k -> new ArrayDeque<>()).addLast(entry.message);
        LOG.warn(
                "[CASUAL-QUEUE-STORE] Message id={} exceeded max retries ({} >= {}). Routed to DLQ queue [{}]",
                entry.message.getId(),
                entry.message.getRedelivered(),
                config.getRetries(),
                sanitizeLog(dlqName));
    }

    public synchronized List<Queue> getDiscoveredQueues(List<String> requestedNames, ProtocolVersion version) {
        List<Queue> result = new ArrayList<>();
        ProtocolVersion ver = Objects.requireNonNullElse(version, ProtocolVersion.VERSION_1_0);
        List<String> filter = Objects.requireNonNullElse(requestedNames, Collections.emptyList());

        for (QueueConfig config : queueConfigs.values()) {
            if (filter.isEmpty() || filter.contains(config.getName())) {
                Queue q = Queue.createBuilder()
                        .withName(config.getName())
                        .withProtocolVersion(ver)
                        .withRetries(config.getRetries())
                        .withRetryDelay(config.getRetryDelayMs())
                        .withEnqueueEnabled(config.isEnqueueEnabled())
                        .withDequeueEnabled(config.isDequeueEnabled())
                        .build();
                result.add(q);
            }
        }
        return result;
    }

    public synchronized int getQueueSize(String queueName) {
        return queues.getOrDefault(queueName, new ArrayDeque<>()).size();
    }

    public synchronized List<StoredMessage> peekMessages(String queueName) {
        return new ArrayList<>(queues.getOrDefault(queueName, new ArrayDeque<>()));
    }

    public synchronized boolean deleteMessage(String queueName, UUID messageId) {
        Deque<StoredMessage> q = queues.get(queueName);
        return q != null && messageId != null && q.removeIf(m -> messageId.equals(m.getId()));
    }

    public synchronized void purgeQueue(String queueName) {
        queues.getOrDefault(queueName, new ArrayDeque<>()).clear();
    }

    public synchronized List<String> listQueues() {
        return new ArrayList<>(queueConfigs.keySet());
    }

    public synchronized void clear() {
        queues.clear();
        uncommittedEnqueues.clear();
        inFlightDequeues.clear();
        activeTransactionTimestamps.clear();
    }

    public synchronized UUID enqueueDirect(
            String queueName, UUID messageId, String correlationInformation, String replyQueue, ServiceBuffer payload) {
        UUID id = Objects.requireNonNullElseGet(messageId, UUID::randomUUID);
        getOrCreateConfig(queueName);
        Deque<StoredMessage> q = queues.computeIfAbsent(queueName, k -> new ArrayDeque<>());
        if (CasualQueueRules.isQueueCapacityExceeded(q.size(), maxQueueDepth)) {
            throw new IllegalStateException("Queue [" + queueName + "] reached max depth of " + maxQueueDepth);
        }
        q.addLast(new StoredMessage(id, correlationInformation, replyQueue, payload, Instant.now()));
        return id;
    }

    private static String sanitizeLog(String value) {
        return Objects.requireNonNullElse(value, "").replaceAll("[\r\n]", "");
    }

    private boolean isTransactional(Xid xid) {
        return xid != null && !XID.NULL_XID.equals(xid);
    }

    private CasualEnqueueReplyMessage buildEnqueueReply(
            UUID execution, UUID messageId, ProtocolVersion version, QueueErrorCode code) {
        ProtocolVersion ver = Objects.requireNonNullElse(version, ProtocolVersion.VERSION_1_0);
        CasualEnqueueReplyMessage.Builder b = CasualEnqueueReplyMessage.createBuilder()
                .withExecution(execution)
                .withId(messageId)
                .withProtocolVersion(ver);

        if (ver.isGreaterThanOrEqualTo(ProtocolVersion.VERSION_1_3)) {
            b.withCode(code);
        }
        return b.build();
    }

    private CasualDequeueReplyMessage buildDequeueReply(
            UUID execution, List<DequeueMessage> messages, ProtocolVersion version, QueueErrorCode code) {
        ProtocolVersion ver = Objects.requireNonNullElse(version, ProtocolVersion.VERSION_1_0);
        CasualDequeueReplyMessage.Builder b = CasualDequeueReplyMessage.createBuilder()
                .withExecution(execution)
                .withMessages(messages)
                .withProtocolVersion(ver);

        if (ver.isGreaterThanOrEqualTo(ProtocolVersion.VERSION_1_3)) {
            b.withCode(code);
        }
        return b.build();
    }
}
