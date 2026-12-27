package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart;
import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.TxEffect;
import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.TxEvent;
import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.TxState;
import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.TxTransition;
import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.VoteOverrides;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.transaction.xa.Xid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * Humble shell coordinating two-phase commit (2PC) transactions across upstream Casual domains
 * and local synthetic WireMock mock stubs.
 *
 * <p>All 2PC state transitions, orphan-branch rollback decisions, and vote override precedence
 * are delegated to the pure {@link CasualTxStatechart}. Per-transaction state is stored in a
 * single {@link ConcurrentHashMap} updated atomically via {@code compute(...)}.
 */
public class CasualTransactionCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(CasualTransactionCoordinator.class);

    private final ConcurrentHashMap<Xid, TxEntry> transactions = new ConcurrentHashMap<>();
    private final Clock clock;
    private final Duration transactionTtl;
    private final int maxActiveTransactions;

    private record TxEntry(TxState state, Map<String, CasualClient> branches) {
        TxEntry withState(TxState nextState) {
            return new TxEntry(nextState, branches);
        }

        TxEntry withBranch(TxState nextState, String branchId, CasualClient client) {
            Map<String, CasualClient> updated = new LinkedHashMap<>(branches);
            updated.put(branchId, client);
            return new TxEntry(nextState, Map.copyOf(updated));
        }
    }

    private record StepResult(TxTransition transition, Map<String, CasualClient> branches, VoteOverrides overrides) {}

    public CasualTransactionCoordinator() {
        this(
                Clock.systemUTC(),
                CasualTxStatechart.DEFAULT_TRANSACTION_TTL,
                CasualTxStatechart.DEFAULT_MAX_ACTIVE_TRANSACTIONS);
    }

    public CasualTransactionCoordinator(Clock clock, Duration transactionTtl, int maxActiveTransactions) {
        this.clock = Objects.requireNonNullElse(clock, Clock.systemUTC());
        this.transactionTtl = (transactionTtl != null && !transactionTtl.isNegative())
                ? transactionTtl
                : CasualTxStatechart.DEFAULT_TRANSACTION_TTL;
        this.maxActiveTransactions = maxActiveTransactions;
    }

    public boolean isTransactional(Xid xid) {
        return xid != null && !XID.NULL_XID.equals(xid);
    }

    public void enlistUpstreamClient(Xid xid, CasualClient client) {
        if (!isTransactional(xid) || client == null) {
            return;
        }
        Instant now = clock.instant();
        ensureActiveCapacity(xid, now);
        transactions.compute(xid, (key, existing) -> {
            TxEntry entry = existing != null ? existing : new TxEntry(CasualTxStatechart.initial(now), Map.of());
            String branchId = resolveBranchId(entry.branches(), client);
            TxTransition transition = CasualTxStatechart.step(entry.state(), new TxEvent.EnlistBranch(branchId, now));
            return entry.withBranch(transition.nextState(), branchId, client);
        });
    }

    public void recordLocalCall(
            Xid xid,
            Optional<XAReturnCode> prepareVote,
            Optional<XAReturnCode> commitVote,
            Optional<XAReturnCode> rollbackVote) {
        if (!isTransactional(xid)) {
            return;
        }
        Instant now = clock.instant();
        ensureActiveCapacity(xid, now);
        XAReturnCode prep = prepareVote != null ? prepareVote.orElse(null) : null;
        XAReturnCode comm = commitVote != null ? commitVote.orElse(null) : null;
        XAReturnCode roll = rollbackVote != null ? rollbackVote.orElse(null) : null;
        transactions.compute(xid, (key, existing) -> {
            TxEntry entry = existing != null ? existing : new TxEntry(CasualTxStatechart.initial(now), Map.of());
            TxTransition transition =
                    CasualTxStatechart.step(entry.state(), new TxEvent.RecordLocalCall(prep, comm, roll, now));
            return entry.withState(transition.nextState());
        });
    }

    public CasualTransactionResourcePrepareReplyMessage prepare(CasualTransactionResourcePrepareRequestMessage req) {
        Xid xid = req.getXid();
        int resourceId = req.getResourceId();
        UUID execution = req.getExecution();

        StepResult step = applyTransition(xid, new TxEvent.PrepareRequested(clock.instant()));
        logVoteOverride("prepare", step.overrides().prepareVote(), xid);

        Optional<String> nextBranch = findPrepareBranch(step.transition().effects());
        while (nextBranch.isPresent()) {
            String branchId = nextBranch.get();
            XAReturnCode vote = invokePrepareBranch(
                    xid, resourceId, req.getFlags(), step.branches().get(branchId));
            step = applyTransition(xid, new TxEvent.BranchPrepared(branchId, vote, clock.instant()));
            nextBranch = findPrepareBranch(step.transition().effects());
        }

        executeRollbackEffects(xid, resourceId, Flag.of(XAFlags.TMNOFLAGS), step);
        XAReturnCode finalCode = extractPrepareReply(step.transition().effects());
        return CasualTransactionResourcePrepareReplyMessage.of(execution, xid, resourceId, finalCode);
    }

    public CasualTransactionResourceCommitReplyMessage commit(CasualTransactionResourceCommitRequestMessage req) {
        Xid xid = req.getXid();
        int resourceId = req.getResourceId();
        UUID execution = req.getExecution();
        boolean onePhase = req.getFlags() != null && req.getFlags().isSet(XAFlags.TMONEPHASE);

        StepResult step = applyTransition(xid, new TxEvent.CommitRequested(onePhase, clock.instant()));
        logVoteOverride("commit", step.overrides().commitVote(), xid);

        List<XAReturnCode> branchOutcomes = executeCommitEffects(xid, resourceId, req.getFlags(), step);
        XAReturnCode finalCode =
                CasualTxStatechart.resolveFinalOutcome(step.overrides().commitVote(), branchOutcomes);
        return CasualTransactionResourceCommitReplyMessage.of(execution, xid, resourceId, finalCode);
    }

    public CasualTransactionResourceRollbackReplyMessage rollback(CasualTransactionResourceRollbackRequestMessage req) {
        Xid xid = req.getXid();
        int resourceId = req.getResourceId();
        UUID execution = req.getExecution();

        StepResult step = applyTransition(xid, new TxEvent.RollbackRequested(clock.instant()));
        logVoteOverride("rollback", step.overrides().rollbackVote(), xid);

        List<XAReturnCode> branchOutcomes = executeRollbackEffects(xid, resourceId, req.getFlags(), step);
        XAReturnCode finalCode =
                CasualTxStatechart.resolveFinalOutcome(step.overrides().rollbackVote(), branchOutcomes);
        return CasualTransactionResourceRollbackReplyMessage.of(execution, xid, resourceId, finalCode);
    }

    public void cleanupTransactionState(Xid xid) {
        if (xid != null) {
            transactions.remove(xid);
        }
    }

    public boolean hasPendingTransactions() {
        return !transactions.isEmpty();
    }

    public int getActiveTransactionCount() {
        return transactions.size();
    }

    public int reapExpiredTransactions() {
        return reapExpiredTransactions(clock.instant(), transactionTtl);
    }

    public int reapExpiredTransactions(Instant now, Duration ttl) {
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(ttl, "ttl must not be null");
        AtomicInteger reaped = new AtomicInteger();
        for (Xid xid : List.copyOf(transactions.keySet())) {
            transactions.computeIfPresent(xid, (key, entry) -> {
                if (CasualTxStatechart.isExpired(entry.state(), now, ttl)) {
                    reaped.incrementAndGet();
                    LOG.warn(
                            "[CASUAL-2PC-REAPER] Reaping expired transaction Xid [{}] (ttl={})", sanitizeLog(xid), ttl);
                    return null;
                }
                return entry;
            });
        }
        return reaped.get();
    }

    private void ensureActiveCapacity(Xid xid, Instant now) {
        boolean tracked = transactions.containsKey(xid);
        if (!CasualTxStatechart.isActiveLimitExceeded(transactions.size(), tracked, maxActiveTransactions)) {
            return;
        }
        reapExpiredTransactions(now, transactionTtl);
        if (CasualTxStatechart.isActiveLimitExceeded(transactions.size(), tracked, maxActiveTransactions)) {
            throw new IllegalStateException("Active transaction limit exceeded (" + maxActiveTransactions + ")");
        }
    }

    private StepResult applyTransition(Xid xid, TxEvent event) {
        AtomicReference<StepResult> captured = new AtomicReference<>();
        transactions.compute(xid, (key, existing) -> {
            if (existing == null) {
                TxTransition transition = CasualTxStatechart.step(CasualTxStatechart.initial(event.now()), event);
                captured.set(new StepResult(transition, Map.of(), VoteOverrides.NONE));
                return null;
            }
            TxTransition transition = CasualTxStatechart.step(existing.state(), event);
            captured.set(new StepResult(
                    transition, existing.branches(), existing.state().voteOverrides()));
            return containsCleanup(transition.effects()) ? null : existing.withState(transition.nextState());
        });
        return captured.get();
    }

    private XAReturnCode invokePrepareBranch(Xid xid, int resourceId, Flag<XAFlags> flags, CasualClient client) {
        if (client == null) {
            return XAReturnCode.XA_RBROLLBACK;
        }
        try {
            CasualTransactionResourcePrepareReplyMessage reply = client.prepare(xid, resourceId, flags);
            XAReturnCode code = reply.getTransactionReturnCode();
            if (code != XAReturnCode.XA_OK && code != XAReturnCode.XA_RDONLY) {
                LOG.warn(
                        "[CASUAL-2PC-PREPARE] Upstream client voted abort/error [{}] on Xid [{}]",
                        code,
                        sanitizeLog(xid));
            }
            return code;
        } catch (Exception e) {
            LOG.error(
                    "[CASUAL-2PC-PREPARE-FAIL] Failed prepare against upstream on Xid [{}]: {}",
                    sanitizeLog(xid),
                    sanitizeLog(e.getMessage()));
            return XAReturnCode.XA_RBROLLBACK;
        }
    }

    private List<XAReturnCode> executeCommitEffects(Xid xid, int resourceId, Flag<XAFlags> flags, StepResult step) {
        List<XAReturnCode> outcomes = new ArrayList<>();
        for (TxEffect effect : step.transition().effects()) {
            if (effect instanceof TxEffect.CommitBranch commitBranch) {
                CasualClient client = step.branches().get(commitBranch.branchId());
                outcomes.add(invokeCommitBranch(xid, resourceId, flags, client));
            }
        }
        return outcomes;
    }

    private XAReturnCode invokeCommitBranch(Xid xid, int resourceId, Flag<XAFlags> flags, CasualClient client) {
        if (client == null) {
            return XAReturnCode.XAER_RMFAIL;
        }
        try {
            CasualTransactionResourceCommitReplyMessage reply = client.commit(xid, resourceId, flags);
            XAReturnCode code = reply.getTransactionReturnCode();
            if (code != XAReturnCode.XA_OK) {
                LOG.warn(
                        "[CASUAL-2PC-COMMIT] Upstream client returned non-OK [{}] on Xid [{}]", code, sanitizeLog(xid));
            }
            return code;
        } catch (Exception e) {
            LOG.error(
                    "[CASUAL-2PC-COMMIT-FAIL] Failed commit against upstream on Xid [{}]: {}",
                    sanitizeLog(xid),
                    sanitizeLog(e.getMessage()));
            return XAReturnCode.XAER_RMFAIL;
        }
    }

    private List<XAReturnCode> executeRollbackEffects(Xid xid, int resourceId, Flag<XAFlags> flags, StepResult step) {
        List<XAReturnCode> outcomes = new ArrayList<>();
        for (TxEffect effect : step.transition().effects()) {
            if (effect instanceof TxEffect.RollbackBranch rollbackBranch) {
                CasualClient client = step.branches().get(rollbackBranch.branchId());
                outcomes.add(invokeRollbackBranch(xid, resourceId, flags, client));
            }
        }
        return outcomes;
    }

    private XAReturnCode invokeRollbackBranch(Xid xid, int resourceId, Flag<XAFlags> flags, CasualClient client) {
        if (client == null) {
            return XAReturnCode.XAER_RMFAIL;
        }
        try {
            CasualTransactionResourceRollbackReplyMessage reply = client.rollback(xid, resourceId, flags);
            XAReturnCode code = reply.getTransactionReturnCode();
            if (code != XAReturnCode.XA_OK) {
                LOG.warn(
                        "[CASUAL-2PC-ROLLBACK] Upstream client returned non-OK [{}] on Xid [{}]",
                        code,
                        sanitizeLog(xid));
            }
            return code;
        } catch (Exception e) {
            LOG.error(
                    "[CASUAL-2PC-ROLLBACK-FAIL] Failed rollback against upstream on Xid [{}]: {}",
                    sanitizeLog(xid),
                    sanitizeLog(e.getMessage()));
            return XAReturnCode.XAER_RMFAIL;
        }
    }

    private static String resolveBranchId(Map<String, CasualClient> branches, CasualClient client) {
        for (Map.Entry<String, CasualClient> entry : branches.entrySet()) {
            if (entry.getValue().equals(client)) {
                return entry.getKey();
            }
        }
        return "branch-" + branches.size();
    }

    private static Optional<String> findPrepareBranch(List<TxEffect> effects) {
        for (TxEffect effect : effects) {
            if (effect instanceof TxEffect.PrepareBranch prepareBranch) {
                return Optional.of(prepareBranch.branchId());
            }
        }
        return Optional.empty();
    }

    private static XAReturnCode extractPrepareReply(List<TxEffect> effects) {
        for (TxEffect effect : effects) {
            if (effect instanceof TxEffect.ReplyPrepare replyPrepare) {
                return replyPrepare.returnCode();
            }
        }
        return XAReturnCode.XA_OK;
    }

    private static boolean containsCleanup(List<TxEffect> effects) {
        return effects.contains(TxEffect.CleanupTransaction.INSTANCE);
    }

    private static void logVoteOverride(String phase, XAReturnCode override, Xid xid) {
        if (override != null) {
            LOG.info(
                    "[CASUAL-2PC-OVERRIDE] Applying synthetic XA {} override [{}] for Xid [{}]",
                    sanitizeLog(phase),
                    override,
                    sanitizeLog(xid));
        }
    }

    private static String sanitizeLog(Object value) {
        return value == null ? "" : String.valueOf(value).replace('\r', ' ').replace('\n', ' ');
    }
}
