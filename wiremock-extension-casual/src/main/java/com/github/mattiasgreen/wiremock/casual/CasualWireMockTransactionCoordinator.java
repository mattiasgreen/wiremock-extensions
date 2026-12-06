package com.github.mattiasgreen.wiremock.casual;

import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import javax.transaction.xa.Xid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.network.protocol.messages.CasualNWMessage;
import se.laz.casual.api.network.protocol.messages.CasualNWMessageType;
import se.laz.casual.api.xa.XAReturnCode;
import se.laz.casual.api.xa.XID;
import se.laz.casual.client.CasualTcpClient;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackRequestMessage;

/**
 * Coordinates 2PC/XA transaction enlistment, synthetic vote overrides, and upstream forwarding
 * for {@link CasualWireMockGateway}.
 */
final class CasualWireMockTransactionCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(CasualWireMockTransactionCoordinator.class);

    @FunctionalInterface
    interface UpstreamClientSupplier {
        CasualTcpClient get() throws Exception;
    }

    private final Set<Xid> upstreamEnlistedXids = ConcurrentHashMap.newKeySet();
    private final Set<Xid> localMatchedXids = ConcurrentHashMap.newKeySet();
    private final Map<Xid, XAReturnCode> prepareVoteOverrides = new ConcurrentHashMap<>();
    private final Map<Xid, XAReturnCode> commitVoteOverrides = new ConcurrentHashMap<>();
    private final Map<Xid, XAReturnCode> rollbackVoteOverrides = new ConcurrentHashMap<>();

    static boolean isTransactional(Xid xid) {
        return xid != null && !XID.NULL_XID.equals(xid);
    }

    void recordLocalMatch(Xid xid) {
        if (isTransactional(xid) && !upstreamEnlistedXids.contains(xid)) {
            localMatchedXids.add(xid);
        }
    }

    void recordUpstreamEnlistment(Xid xid) {
        if (isTransactional(xid)) {
            upstreamEnlistedXids.add(xid);
        }
    }

    void recordVoteOverrides(HttpResponse<String> response, Xid xid) {
        if (!isTransactional(xid)) {
            return;
        }
        CasualWireMockMapper.parseVoteOverride(response, "X-Casual-XA-Prepare-Vote")
                .ifPresent(vote -> prepareVoteOverrides.put(xid, vote));
        CasualWireMockMapper.parseVoteOverride(response, "X-Casual-XA-Commit-Vote")
                .ifPresent(vote -> commitVoteOverrides.put(xid, vote));
        CasualWireMockMapper.parseVoteOverride(response, "X-Casual-XA-Rollback-Vote")
                .ifPresent(vote -> rollbackVoteOverrides.put(xid, vote));
    }

    CasualTransactionResourcePrepareReplyMessage prepare(
            CasualTransactionResourcePrepareRequestMessage req,
            boolean hasUpstream,
            UpstreamClientSupplier clientSupplier,
            int timeoutSeconds) {
        Xid xid = req.getXid();
        XAReturnCode override = (xid != null) ? prepareVoteOverrides.remove(xid) : null;
        if (override != null) {
            if (override != XAReturnCode.XA_OK && override != XAReturnCode.XA_RDONLY) {
                cleanupTransactionState(xid);
            }
            return CasualTransactionResourcePrepareReplyMessage.of(
                    req.getExecution(), xid, req.getResourceId(), override);
        }

        if (shouldForwardTransactionToUpstream(xid, hasUpstream)) {
            try {
                CasualTcpClient client = clientSupplier.get();
                CasualNWMessage<CasualTransactionResourcePrepareReplyMessage> reply = client.sendAndReceive(
                        CasualNWMessageType.PREPARE_REQUEST, req, timeoutSeconds, TimeUnit.SECONDS);
                return reply.getMessage();
            } catch (Exception e) {
                LOG.error("[CASUAL-GATEWAY-2PC] Failed to forward Casual 2PC prepare request to upstream", e);
                return CasualTransactionResourcePrepareReplyMessage.of(
                        req.getExecution(), xid, req.getResourceId(), XAReturnCode.XAER_RMERR);
            }
        }

        return CasualTransactionResourcePrepareReplyMessage.of(
                req.getExecution(), xid, req.getResourceId(), XAReturnCode.XA_OK);
    }

    CasualTransactionResourceCommitReplyMessage commit(
            CasualTransactionResourceCommitRequestMessage req,
            boolean hasUpstream,
            UpstreamClientSupplier clientSupplier,
            int timeoutSeconds) {
        Xid xid = req.getXid();
        boolean shouldForward = shouldForwardTransactionToUpstream(xid, hasUpstream);
        XAReturnCode override = (xid != null) ? commitVoteOverrides.remove(xid) : null;
        cleanupTransactionState(xid);

        if (override != null) {
            return CasualTransactionResourceCommitReplyMessage.of(
                    req.getExecution(), xid, req.getResourceId(), override);
        }

        if (shouldForward) {
            try {
                CasualTcpClient client = clientSupplier.get();
                CasualNWMessage<CasualTransactionResourceCommitReplyMessage> reply = client.sendAndReceive(
                        CasualNWMessageType.COMMIT_REQUEST, req, timeoutSeconds, TimeUnit.SECONDS);
                return reply.getMessage();
            } catch (Exception e) {
                LOG.error("[CASUAL-GATEWAY-2PC] Failed to forward Casual 2PC commit request to upstream", e);
                return CasualTransactionResourceCommitReplyMessage.of(
                        req.getExecution(), xid, req.getResourceId(), XAReturnCode.XAER_RMERR);
            }
        }

        return CasualTransactionResourceCommitReplyMessage.of(
                req.getExecution(), xid, req.getResourceId(), XAReturnCode.XA_OK);
    }

    CasualTransactionResourceRollbackReplyMessage rollback(
            CasualTransactionResourceRollbackRequestMessage req,
            boolean hasUpstream,
            UpstreamClientSupplier clientSupplier,
            int timeoutSeconds) {
        Xid xid = req.getXid();
        boolean shouldForward = shouldForwardTransactionToUpstream(xid, hasUpstream);
        XAReturnCode override = (xid != null) ? rollbackVoteOverrides.remove(xid) : null;
        cleanupTransactionState(xid);

        if (override != null) {
            return CasualTransactionResourceRollbackReplyMessage.of(
                    req.getExecution(), xid, req.getResourceId(), override);
        }

        if (shouldForward) {
            try {
                CasualTcpClient client = clientSupplier.get();
                CasualNWMessage<CasualTransactionResourceRollbackReplyMessage> reply = client.sendAndReceive(
                        CasualNWMessageType.REQUEST_ROLLBACK, req, timeoutSeconds, TimeUnit.SECONDS);
                return reply.getMessage();
            } catch (Exception e) {
                LOG.error("[CASUAL-GATEWAY-2PC] Failed to forward Casual 2PC rollback request to upstream", e);
                return CasualTransactionResourceRollbackReplyMessage.of(
                        req.getExecution(), xid, req.getResourceId(), XAReturnCode.XAER_RMERR);
            }
        }

        return CasualTransactionResourceRollbackReplyMessage.of(
                req.getExecution(), xid, req.getResourceId(), XAReturnCode.XA_OK);
    }

    int getPrepareVoteOverridesSize() {
        return prepareVoteOverrides.size();
    }

    int getCommitVoteOverridesSize() {
        return commitVoteOverrides.size();
    }

    int getRollbackVoteOverridesSize() {
        return rollbackVoteOverrides.size();
    }

    private boolean shouldForwardTransactionToUpstream(Xid xid, boolean hasUpstream) {
        if (!hasUpstream) {
            return false;
        }
        return upstreamEnlistedXids.contains(xid) || !localMatchedXids.contains(xid);
    }

    private void cleanupTransactionState(Xid xid) {
        if (xid != null) {
            upstreamEnlistedXids.remove(xid);
            localMatchedXids.remove(xid);
            prepareVoteOverrides.remove(xid);
            commitVoteOverrides.remove(xid);
            rollbackVoteOverrides.remove(xid);
        }
    }
}
