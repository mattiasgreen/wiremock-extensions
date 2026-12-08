package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualMediationRules;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.transaction.xa.Xid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.xa.XID;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueReplyMessage;
import se.laz.casual.network.protocol.messages.queue.DequeueMessage;

/**
 * Isolated protocol adapter seam encapsulating non-destructive queue message inspection
 * against remote Casual domains via transactional dequeue and rollback.
 *
 * <p><b>Note:</b> This implementation serves as an interim bridge until upstream Casual
 * protocol formally introduces a non-destructive browse frame (e.g. {@code CASUAL_QUEUE_BROWSE}).
 */
public class CasualRemoteQueueInspector {

    public static final int DEFAULT_MAX_PURGE_MESSAGES = 10_000;

    private static final Logger LOG = LoggerFactory.getLogger(CasualRemoteQueueInspector.class);
    private static final byte[] PEEK_BQUAL = "peek".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PURGE_BQUAL = "purge".getBytes(StandardCharsets.UTF_8);

    private final CasualClient client;

    public CasualRemoteQueueInspector(CasualClient client) {
        this.client = Objects.requireNonNull(client, "client must not be null");
    }

    /**
     * Peeks up to {@code maxMessages} from a remote Casual queue by performing a transactional dequeue
     * followed immediately by a transaction rollback.
     */
    public List<CasualRemoteMessage> peekMessages(String queueName, int maxMessages) {
        if (queueName == null || queueName.isBlank() || maxMessages <= 0) {
            return Collections.emptyList();
        }
        Xid xid = createXid(PEEK_BQUAL);
        List<CasualRemoteMessage> peeked = new ArrayList<>();
        try {
            for (int i = 0; i < maxMessages; i++) {
                CasualDequeueReplyMessage reply = client.dequeue(queueName, xid);
                List<DequeueMessage> messages = reply.getMessages();
                if (messages == null || messages.isEmpty()) {
                    break;
                }
                appendPeekedMessages(peeked, queueName, messages);
            }
        } catch (Exception e) {
            LOG.warn(
                    "[CASUAL-INSPECTOR] Error during transactional peek on queue {}: {}",
                    sanitize(queueName),
                    sanitize(e.getMessage()));
        } finally {
            rollbackQuietly(queueName, xid);
        }
        return Collections.unmodifiableList(peeked);
    }

    /**
     * Purges up to {@value #DEFAULT_MAX_PURGE_MESSAGES} messages from the specified remote Casual queue
     * by dequeuing and committing in bounded iterations.
     */
    public int purgeQueue(String queueName) {
        return purgeQueue(queueName, DEFAULT_MAX_PURGE_MESSAGES);
    }

    /**
     * Purges up to {@code maxMessages} from the specified remote Casual queue by dequeuing and committing.
     */
    public int purgeQueue(String queueName, int maxMessages) {
        if (queueName == null || queueName.isBlank() || maxMessages <= 0) {
            return 0;
        }
        int count = 0;
        try {
            while (count < maxMessages) {
                Xid xid = createXid(PURGE_BQUAL);
                CasualDequeueReplyMessage reply = client.dequeue(queueName, xid);
                List<DequeueMessage> messages = reply.getMessages();
                if (messages == null || messages.isEmpty()) {
                    break;
                }
                client.commit(xid, 1, true);
                count += messages.size();
            }
            if (count >= maxMessages) {
                LOG.warn(
                        "[CASUAL-INSPECTOR] Reached purge limit of {} messages on remote queue {}",
                        maxMessages,
                        sanitize(queueName));
            }
            LOG.info("[CASUAL-INSPECTOR] Purged {} messages from remote queue {}", count, sanitize(queueName));
        } catch (Exception e) {
            LOG.error(
                    "[CASUAL-INSPECTOR] Error purging remote queue {}: {}",
                    sanitize(queueName),
                    sanitize(e.getMessage()));
        }
        return count;
    }

    private static void appendPeekedMessages(
            List<CasualRemoteMessage> peeked, String queueName, List<DequeueMessage> messages) {
        for (DequeueMessage dm : messages) {
            String payload = CasualBufferUtils.extractPayload(dm.getPayload());
            String bufferType = dm.getPayload() != null ? dm.getPayload().getType() : "JSON";
            peeked.add(new CasualRemoteMessage(
                    dm.getId(),
                    queueName,
                    dm.getCorrelationInformation(),
                    dm.getReplyQueue(),
                    bufferType,
                    payload,
                    dm.getNumberOfRedelivered(),
                    dm.getTimestamp() != null ? dm.getTimestamp() : Instant.now()));
        }
    }

    private void rollbackQuietly(String queueName, Xid xid) {
        try {
            // Rollback guarantees messages remain on the remote queue
            client.rollback(xid, 1);
            LOG.debug("[CASUAL-INSPECTOR] Rolled back inspect transaction for queue {}", sanitize(queueName));
        } catch (Exception rollbackEx) {
            LOG.error(
                    "[CASUAL-INSPECTOR] Failed to rollback inspect transaction for queue {}: {}",
                    sanitize(queueName),
                    sanitize(rollbackEx.getMessage()));
        }
    }

    private static Xid createXid(byte[] bqual) {
        byte[] gtrid = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
        return XID.of(gtrid, bqual, 42);
    }

    private static String sanitize(String value) {
        return value != null ? CasualMediationRules.sanitizeLogValue(value) : "";
    }
}
