package com.github.mattiasgreen.wiremock.casual;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.transaction.xa.Xid;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.laz.casual.api.flags.Flag;
import se.laz.casual.api.flags.XAFlags;
import se.laz.casual.api.xa.XAReturnCode;
import se.laz.casual.api.xa.XID;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackRequestMessage;

/**
 * Unit tests for the humble-shell {@link CasualTransactionCoordinator}, verifying real branch
 * rollback on partial prepare failure, vote overrides, one-phase commit, and TTL reaping.
 */
class CasualTransactionCoordinatorTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");

    @Test
    @DisplayName("Rolls back already-prepared branch #1 when branch #2 fails during prepare()")
    void prepareFailureOnSecondBranchRollsBackFirstBranch() {
        CasualTransactionCoordinator coordinator = new CasualTransactionCoordinator();
        Xid xid = xid("orphan-fix-1");

        FakeBranchClient branch1 = new FakeBranchClient(XAReturnCode.XA_OK, false);
        FakeBranchClient branch2 = new FakeBranchClient(XAReturnCode.XA_RBROLLBACK, false);

        coordinator.enlistUpstreamClient(xid, branch1);
        coordinator.enlistUpstreamClient(xid, branch2);
        assertThat(coordinator.getActiveTransactionCount()).isEqualTo(1);

        CasualTransactionResourcePrepareRequestMessage req = CasualTransactionResourcePrepareRequestMessage.of(
                UUID.randomUUID(), xid, 1, Flag.of(XAFlags.TMNOFLAGS));
        CasualTransactionResourcePrepareReplyMessage reply = coordinator.prepare(req);

        assertThat(reply.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_RBROLLBACK);
        assertThat(branch1.prepareCalls.get()).isEqualTo(1);
        assertThat(branch2.prepareCalls.get()).isEqualTo(1);
        assertThat(branch1.rollbackCalls.get()).isEqualTo(1);
        assertThat(branch2.rollbackCalls.get()).isZero();
        assertThat(coordinator.hasPendingTransactions()).isFalse();
        assertThat(coordinator.getActiveTransactionCount()).isZero();
    }

    @Test
    @DisplayName("Rolls back already-prepared branch #1 when branch #2 throws a network exception during prepare()")
    void prepareExceptionOnSecondBranchRollsBackFirstBranch() {
        CasualTransactionCoordinator coordinator = new CasualTransactionCoordinator();
        Xid xid = xid("orphan-fix-exception");

        FakeBranchClient branch1 = new FakeBranchClient(XAReturnCode.XA_OK, false);
        FakeBranchClient branch2 = new FakeBranchClient(XAReturnCode.XA_OK, true);

        coordinator.enlistUpstreamClient(xid, branch1);
        coordinator.enlistUpstreamClient(xid, branch2);

        CasualTransactionResourcePrepareRequestMessage req = CasualTransactionResourcePrepareRequestMessage.of(
                UUID.randomUUID(), xid, 1, Flag.of(XAFlags.TMNOFLAGS));
        CasualTransactionResourcePrepareReplyMessage reply = coordinator.prepare(req);

        assertThat(reply.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_RBROLLBACK);
        assertThat(branch1.prepareCalls.get()).isEqualTo(1);
        assertThat(branch1.rollbackCalls.get()).isEqualTo(1);
        assertThat(coordinator.hasPendingTransactions()).isFalse();
    }

    @Test
    @DisplayName("One-phase commit (TMONEPHASE) commits enlisted branches directly and cleans up state")
    void onePhaseCommitWithoutPriorPrepare() {
        CasualTransactionCoordinator coordinator = new CasualTransactionCoordinator();
        Xid xid = xid("one-phase-tx");
        FakeBranchClient branch = new FakeBranchClient(XAReturnCode.XA_OK, false);
        coordinator.enlistUpstreamClient(xid, branch);

        CasualTransactionResourceCommitRequestMessage req = CasualTransactionResourceCommitRequestMessage.of(
                UUID.randomUUID(), xid, 1, Flag.of(XAFlags.TMONEPHASE));
        CasualTransactionResourceCommitReplyMessage reply = coordinator.commit(req);

        assertThat(reply.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_OK);
        assertThat(branch.prepareCalls.get()).isZero();
        assertThat(branch.commitCalls.get()).isEqualTo(1);
        assertThat(coordinator.hasPendingTransactions()).isFalse();
    }

    @Test
    @DisplayName("TTL reaper evicts expired transactions and capacity guard reaps before enforcing maxActive")
    void ttlReaperEvictsExpiredTransactionsAndEnforcesCap() {
        MutableClock clock = new MutableClock(T0);
        CasualTransactionCoordinator coordinator = new CasualTransactionCoordinator(clock, Duration.ofSeconds(60), 2);

        Xid tx1 = xid("ttl-tx-1");
        Xid tx2 = xid("ttl-tx-2");
        Xid tx3 = xid("ttl-tx-3");

        coordinator.recordLocalCall(tx1, Optional.empty(), Optional.empty(), Optional.empty());
        clock.advance(Duration.ofSeconds(30));
        coordinator.recordLocalCall(tx2, Optional.empty(), Optional.empty(), Optional.empty());
        assertThat(coordinator.getActiveTransactionCount()).isEqualTo(2);

        // At T0 + 30s, neither tx1 nor tx2 is expired -> tx3 hits maxActiveTransactions=2
        assertThatThrownBy(() -> coordinator.recordLocalCall(tx3, Optional.empty(), Optional.empty(), Optional.empty()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Active transaction limit exceeded");

        // Advance to T0 + 65s -> tx1 (age 65s) is expired, tx2 (age 35s) is still fresh
        clock.advance(Duration.ofSeconds(35));
        int reaped = coordinator.reapExpiredTransactions(clock.instant(), Duration.ofSeconds(60));
        assertThat(reaped).isEqualTo(1);
        assertThat(coordinator.getActiveTransactionCount()).isEqualTo(1);

        // Now tx3 succeeds
        coordinator.recordLocalCall(tx3, Optional.empty(), Optional.empty(), Optional.empty());
        assertThat(coordinator.getActiveTransactionCount()).isEqualTo(2);

        // Cleanup via rollback removes tx2 cleanly
        CasualTransactionResourceRollbackRequestMessage rbReq = CasualTransactionResourceRollbackRequestMessage.of(
                UUID.randomUUID(), tx2, 1, Flag.of(XAFlags.TMNOFLAGS));
        CasualTransactionResourceRollbackReplyMessage rbReply = coordinator.rollback(rbReq);
        assertThat(rbReply.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_OK);
        assertThat(coordinator.getActiveTransactionCount()).isEqualTo(1);
    }

    private static Xid xid(String id) {
        return XID.of(id.getBytes(StandardCharsets.UTF_8), "bqual".getBytes(StandardCharsets.UTF_8), 42);
    }

    private static final class FakeBranchClient extends CasualClient {
        private final XAReturnCode prepareVote;
        private final boolean throwOnPrepare;
        final AtomicInteger prepareCalls = new AtomicInteger();
        final AtomicInteger commitCalls = new AtomicInteger();
        final AtomicInteger rollbackCalls = new AtomicInteger();

        FakeBranchClient(XAReturnCode prepareVote, boolean throwOnPrepare) {
            super("127.0.0.1", 0);
            this.prepareVote = prepareVote;
            this.throwOnPrepare = throwOnPrepare;
        }

        @Override
        public CasualTransactionResourcePrepareReplyMessage prepare(Xid xid, int resourceId, Flag<XAFlags> flags)
                throws Exception {
            prepareCalls.incrementAndGet();
            if (throwOnPrepare) {
                throw new RuntimeException("Simulated upstream TCP reset\r\n");
            }
            return CasualTransactionResourcePrepareReplyMessage.of(UUID.randomUUID(), xid, resourceId, prepareVote);
        }

        @Override
        public CasualTransactionResourceCommitReplyMessage commit(Xid xid, int resourceId, Flag<XAFlags> flags) {
            commitCalls.incrementAndGet();
            return CasualTransactionResourceCommitReplyMessage.of(
                    UUID.randomUUID(), xid, resourceId, XAReturnCode.XA_OK);
        }

        @Override
        public CasualTransactionResourceRollbackReplyMessage rollback(Xid xid, int resourceId, Flag<XAFlags> flags) {
            rollbackCalls.incrementAndGet();
            return CasualTransactionResourceRollbackReplyMessage.of(
                    UUID.randomUUID(), xid, resourceId, XAReturnCode.XA_OK);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
