package com.github.mattiasgreen.wiremock.casual.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import se.laz.casual.api.xa.XAReturnCode;

/**
 * Pure, immutable 2PC/XA transaction statechart for {@code CasualTransactionCoordinator}.
 *
 * <p>Operates solely on opaque branch identifiers and explicit timestamps with zero I/O,
 * zero Netty/WireMock dependencies, and deterministic state transitions:
 * {@code step(TxState, TxEvent) -> TxTransition(nextState, effects)}.
 */
public final class CasualTxStatechart {

    public static final Duration DEFAULT_TRANSACTION_TTL = Duration.ofMinutes(5);
    public static final int DEFAULT_MAX_ACTIVE_TRANSACTIONS = 1_000;

    private CasualTxStatechart() {}

    public enum TxPhase {
        ACTIVE,
        PREPARING,
        PREPARED,
        COMMITTED,
        ROLLED_BACK
    }

    /**
     * Optional synthetic XA vote overrides configured by local WireMock stubs.
     */
    public record VoteOverrides(
            @Nullable XAReturnCode prepareVote,
            @Nullable XAReturnCode commitVote,
            @Nullable XAReturnCode rollbackVote) {

        public static final VoteOverrides NONE = new VoteOverrides(null, null, null);

        public VoteOverrides merge(
                @Nullable XAReturnCode nextPrepare,
                @Nullable XAReturnCode nextCommit,
                @Nullable XAReturnCode nextRollback) {
            return new VoteOverrides(
                    nextPrepare != null ? nextPrepare : prepareVote,
                    nextCommit != null ? nextCommit : commitVote,
                    nextRollback != null ? nextRollback : rollbackVote);
        }
    }

    /**
     * Immutable per-transaction state snapshot.
     */
    public record TxState(
            TxPhase phase,
            List<String> enlistedBranches,
            Set<String> preparedBranches,
            Set<String> readOnlyBranches,
            int nextPrepareIndex,
            boolean localMatched,
            VoteOverrides voteOverrides,
            Instant createdAt,
            Instant lastUpdatedAt) {

        public TxState {
            Objects.requireNonNull(phase, "phase must not be null");
            Objects.requireNonNull(enlistedBranches, "enlistedBranches must not be null");
            Objects.requireNonNull(preparedBranches, "preparedBranches must not be null");
            Objects.requireNonNull(readOnlyBranches, "readOnlyBranches must not be null");
            Objects.requireNonNull(voteOverrides, "voteOverrides must not be null");
            Objects.requireNonNull(createdAt, "createdAt must not be null");
            Objects.requireNonNull(lastUpdatedAt, "lastUpdatedAt must not be null");
            enlistedBranches = List.copyOf(enlistedBranches);
            preparedBranches = Set.copyOf(preparedBranches);
            readOnlyBranches = Set.copyOf(readOnlyBranches);
        }

        public boolean isTerminal() {
            return phase == TxPhase.COMMITTED || phase == TxPhase.ROLLED_BACK;
        }
    }

    /**
     * Pure domain events driving 2PC/XA state transitions.
     */
    public sealed interface TxEvent
            permits TxEvent.EnlistBranch,
                    TxEvent.RecordLocalCall,
                    TxEvent.PrepareRequested,
                    TxEvent.BranchPrepared,
                    TxEvent.CommitRequested,
                    TxEvent.RollbackRequested {

        Instant now();

        record EnlistBranch(String branchId, Instant now) implements TxEvent {
            public EnlistBranch {
                Objects.requireNonNull(branchId, "branchId must not be null");
                Objects.requireNonNull(now, "now must not be null");
            }
        }

        record RecordLocalCall(
                @Nullable XAReturnCode prepareVote,
                @Nullable XAReturnCode commitVote,
                @Nullable XAReturnCode rollbackVote,
                Instant now)
                implements TxEvent {
            public RecordLocalCall {
                Objects.requireNonNull(now, "now must not be null");
            }
        }

        record PrepareRequested(Instant now) implements TxEvent {
            public PrepareRequested {
                Objects.requireNonNull(now, "now must not be null");
            }
        }

        record BranchPrepared(String branchId, XAReturnCode vote, Instant now) implements TxEvent {
            public BranchPrepared {
                Objects.requireNonNull(branchId, "branchId must not be null");
                Objects.requireNonNull(vote, "vote must not be null");
                Objects.requireNonNull(now, "now must not be null");
            }
        }

        record CommitRequested(boolean onePhase, Instant now) implements TxEvent {
            public CommitRequested {
                Objects.requireNonNull(now, "now must not be null");
            }
        }

        record RollbackRequested(Instant now) implements TxEvent {
            public RollbackRequested {
                Objects.requireNonNull(now, "now must not be null");
            }
        }
    }

    /**
     * Pure side-effect commands emitted by {@link #step(TxState, TxEvent)} for the humble shell to execute.
     */
    public sealed interface TxEffect
            permits TxEffect.PrepareBranch,
                    TxEffect.CommitBranch,
                    TxEffect.RollbackBranch,
                    TxEffect.CleanupTransaction,
                    TxEffect.ReplyPrepare,
                    TxEffect.ReplyCommit,
                    TxEffect.ReplyRollback {

        record PrepareBranch(String branchId) implements TxEffect {
            public PrepareBranch {
                Objects.requireNonNull(branchId, "branchId must not be null");
            }
        }

        record CommitBranch(String branchId) implements TxEffect {
            public CommitBranch {
                Objects.requireNonNull(branchId, "branchId must not be null");
            }
        }

        record RollbackBranch(String branchId) implements TxEffect {
            public RollbackBranch {
                Objects.requireNonNull(branchId, "branchId must not be null");
            }
        }

        record CleanupTransaction() implements TxEffect {
            public static final CleanupTransaction INSTANCE = new CleanupTransaction();
        }

        record ReplyPrepare(XAReturnCode returnCode) implements TxEffect {
            public ReplyPrepare {
                Objects.requireNonNull(returnCode, "returnCode must not be null");
            }
        }

        record ReplyCommit(XAReturnCode returnCode) implements TxEffect {
            public ReplyCommit {
                Objects.requireNonNull(returnCode, "returnCode must not be null");
            }
        }

        record ReplyRollback(XAReturnCode returnCode) implements TxEffect {
            public ReplyRollback {
                Objects.requireNonNull(returnCode, "returnCode must not be null");
            }
        }
    }

    /**
     * Immutable result of a single statechart transition.
     */
    public record TxTransition(TxState nextState, List<TxEffect> effects) {
        public TxTransition {
            Objects.requireNonNull(nextState, "nextState must not be null");
            Objects.requireNonNull(effects, "effects must not be null");
            effects = List.copyOf(effects);
        }
    }

    public static TxState initial(Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        return new TxState(TxPhase.ACTIVE, List.of(), Set.of(), Set.of(), 0, false, VoteOverrides.NONE, now, now);
    }

    public static TxTransition step(TxState state, TxEvent event) {
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(event, "event must not be null");
        return switch (event) {
            case TxEvent.EnlistBranch e -> onEnlistBranch(state, e);
            case TxEvent.RecordLocalCall e -> onRecordLocalCall(state, e);
            case TxEvent.PrepareRequested e -> onPrepareRequested(state, e);
            case TxEvent.BranchPrepared e -> onBranchPrepared(state, e);
            case TxEvent.CommitRequested e -> onCommitRequested(state, e);
            case TxEvent.RollbackRequested e -> onRollbackRequested(state, e);
        };
    }

    /**
     * Resolves the final commit or rollback outcome with deterministic override precedence.
     */
    public static XAReturnCode resolveFinalOutcome(
            @Nullable XAReturnCode overrideVote, List<XAReturnCode> branchOutcomes) {
        Objects.requireNonNull(branchOutcomes, "branchOutcomes must not be null");
        if (overrideVote != null) {
            return overrideVote;
        }
        XAReturnCode result = XAReturnCode.XA_OK;
        for (XAReturnCode code : branchOutcomes) {
            if (code != XAReturnCode.XA_OK) {
                result = code;
            }
        }
        return result;
    }

    public static boolean isExpired(TxState state, Instant now, Duration ttl) {
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(ttl, "ttl must not be null");
        if (ttl.isNegative()) {
            throw new IllegalArgumentException("Transaction TTL must not be negative: " + ttl);
        }
        return !now.isBefore(state.lastUpdatedAt().plus(ttl));
    }

    public static boolean isActiveLimitExceeded(int activeCount, boolean alreadyTracked, int maxActiveTransactions) {
        return !alreadyTracked && maxActiveTransactions > 0 && activeCount >= maxActiveTransactions;
    }

    private static TxTransition onEnlistBranch(TxState state, TxEvent.EnlistBranch event) {
        if (state.phase() != TxPhase.ACTIVE) {
            return new TxTransition(state, List.of());
        }
        List<String> updated = state.enlistedBranches();
        if (!updated.contains(event.branchId())) {
            List<String> next = new ArrayList<>(updated.size() + 1);
            next.addAll(updated);
            next.add(event.branchId());
            updated = next;
        }
        TxState nextState = new TxState(
                state.phase(),
                updated,
                state.preparedBranches(),
                state.readOnlyBranches(),
                state.nextPrepareIndex(),
                state.localMatched(),
                state.voteOverrides(),
                state.createdAt(),
                event.now());
        return new TxTransition(nextState, List.of());
    }

    private static TxTransition onRecordLocalCall(TxState state, TxEvent.RecordLocalCall event) {
        if (state.phase() != TxPhase.ACTIVE) {
            return new TxTransition(state, List.of());
        }
        VoteOverrides merged =
                state.voteOverrides().merge(event.prepareVote(), event.commitVote(), event.rollbackVote());
        TxState nextState = new TxState(
                state.phase(),
                state.enlistedBranches(),
                state.preparedBranches(),
                state.readOnlyBranches(),
                state.nextPrepareIndex(),
                true,
                merged,
                state.createdAt(),
                event.now());
        return new TxTransition(nextState, List.of());
    }

    private static TxTransition onPrepareRequested(TxState state, TxEvent.PrepareRequested event) {
        return switch (state.phase()) {
            case PREPARED, COMMITTED -> new TxTransition(
                    withUpdatedAt(state, event.now()), List.of(new TxEffect.ReplyPrepare(XAReturnCode.XA_OK)));
            case ROLLED_BACK -> new TxTransition(
                    withUpdatedAt(state, event.now()), List.of(new TxEffect.ReplyPrepare(XAReturnCode.XA_RBROLLBACK)));
            case PREPARING -> new TxTransition(state, List.of());
            case ACTIVE -> startPrepare(state, event.now());
        };
    }

    private static TxTransition startPrepare(TxState state, Instant now) {
        XAReturnCode override = state.voteOverrides().prepareVote();
        if (override != null && isAbortVote(override)) {
            return abortBeforePrepare(state, override, now);
        }
        if (state.enlistedBranches().isEmpty()) {
            return finishPrepare(state, Set.of(), Set.of(), now);
        }
        TxState preparing = new TxState(
                TxPhase.PREPARING,
                state.enlistedBranches(),
                Set.of(),
                Set.of(),
                0,
                state.localMatched(),
                state.voteOverrides(),
                state.createdAt(),
                now);
        return new TxTransition(
                preparing,
                List.of(new TxEffect.PrepareBranch(state.enlistedBranches().get(0))));
    }

    private static TxTransition abortBeforePrepare(TxState state, XAReturnCode abortCode, Instant now) {
        List<TxEffect> effects = new ArrayList<>(state.enlistedBranches().size() + 2);
        for (String branchId : state.enlistedBranches()) {
            effects.add(new TxEffect.RollbackBranch(branchId));
        }
        effects.add(TxEffect.CleanupTransaction.INSTANCE);
        effects.add(new TxEffect.ReplyPrepare(abortCode));
        TxState rolledBack = new TxState(
                TxPhase.ROLLED_BACK,
                state.enlistedBranches(),
                Set.of(),
                state.readOnlyBranches(),
                state.nextPrepareIndex(),
                state.localMatched(),
                state.voteOverrides(),
                state.createdAt(),
                now);
        return new TxTransition(rolledBack, effects);
    }

    private static TxTransition onBranchPrepared(TxState state, TxEvent.BranchPrepared event) {
        if (state.phase() != TxPhase.PREPARING) {
            return new TxTransition(state, List.of());
        }
        int idx = state.nextPrepareIndex();
        if (idx >= state.enlistedBranches().size()
                || !state.enlistedBranches().get(idx).equals(event.branchId())) {
            return new TxTransition(state, List.of());
        }
        if (isAbortVote(event.vote())) {
            return abortMidPrepare(state, idx, event.vote(), event.now());
        }
        Set<String> nextPrepared = new LinkedHashSet<>(state.preparedBranches());
        Set<String> nextReadOnly = new LinkedHashSet<>(state.readOnlyBranches());
        if (event.vote() == XAReturnCode.XA_RDONLY) {
            nextReadOnly.add(event.branchId());
        } else {
            nextPrepared.add(event.branchId());
        }
        int nextIdx = idx + 1;
        if (nextIdx < state.enlistedBranches().size()) {
            TxState continuing = new TxState(
                    TxPhase.PREPARING,
                    state.enlistedBranches(),
                    nextPrepared,
                    nextReadOnly,
                    nextIdx,
                    state.localMatched(),
                    state.voteOverrides(),
                    state.createdAt(),
                    event.now());
            return new TxTransition(
                    continuing,
                    List.of(new TxEffect.PrepareBranch(state.enlistedBranches().get(nextIdx))));
        }
        return finishPrepare(state, nextPrepared, nextReadOnly, event.now());
    }

    private static TxTransition finishPrepare(
            TxState state, Set<String> preparedBranches, Set<String> readOnlyBranches, Instant now) {
        XAReturnCode outcome = resolveSuccessfulPrepareOutcome(state, preparedBranches);
        boolean readOnlyTerminal = outcome == XAReturnCode.XA_RDONLY;
        TxPhase nextPhase = readOnlyTerminal ? TxPhase.COMMITTED : TxPhase.PREPARED;
        TxState nextState = new TxState(
                nextPhase,
                state.enlistedBranches(),
                readOnlyTerminal ? Set.of() : preparedBranches,
                readOnlyBranches,
                state.enlistedBranches().size(),
                state.localMatched(),
                state.voteOverrides(),
                state.createdAt(),
                now);
        List<TxEffect> effects = readOnlyTerminal
                ? List.of(TxEffect.CleanupTransaction.INSTANCE, new TxEffect.ReplyPrepare(outcome))
                : List.of(new TxEffect.ReplyPrepare(outcome));
        return new TxTransition(nextState, effects);
    }

    private static TxTransition abortMidPrepare(TxState state, int failedIndex, XAReturnCode abortCode, Instant now) {
        List<TxEffect> effects = new ArrayList<>();
        List<String> enlisted = state.enlistedBranches();
        for (int i = 0; i < enlisted.size(); i++) {
            String branchId = enlisted.get(i);
            boolean alreadyPrepared = state.preparedBranches().contains(branchId);
            boolean unpreparedRemaining = i > failedIndex;
            if (alreadyPrepared || unpreparedRemaining) {
                effects.add(new TxEffect.RollbackBranch(branchId));
            }
        }
        effects.add(TxEffect.CleanupTransaction.INSTANCE);
        effects.add(new TxEffect.ReplyPrepare(abortCode));
        TxState rolledBack = new TxState(
                TxPhase.ROLLED_BACK,
                enlisted,
                Set.of(),
                state.readOnlyBranches(),
                failedIndex,
                state.localMatched(),
                state.voteOverrides(),
                state.createdAt(),
                now);
        return new TxTransition(rolledBack, effects);
    }

    private static TxTransition onCommitRequested(TxState state, TxEvent.CommitRequested event) {
        XAReturnCode override = state.voteOverrides().commitVote();
        if (state.phase() == TxPhase.ROLLED_BACK) {
            XAReturnCode code = override != null ? override : XAReturnCode.XA_RBROLLBACK;
            return new TxTransition(
                    withUpdatedAt(state, event.now()),
                    List.of(TxEffect.CleanupTransaction.INSTANCE, new TxEffect.ReplyCommit(code)));
        }
        List<TxEffect> effects = new ArrayList<>();
        if (state.phase() != TxPhase.COMMITTED) {
            for (String branchId : selectBranchesToCommit(state)) {
                effects.add(new TxEffect.CommitBranch(branchId));
            }
        }
        effects.add(TxEffect.CleanupTransaction.INSTANCE);
        effects.add(new TxEffect.ReplyCommit(override != null ? override : XAReturnCode.XA_OK));
        TxState committed = new TxState(
                TxPhase.COMMITTED,
                state.enlistedBranches(),
                Set.of(),
                state.readOnlyBranches(),
                state.nextPrepareIndex(),
                state.localMatched(),
                state.voteOverrides(),
                state.createdAt(),
                event.now());
        return new TxTransition(committed, effects);
    }

    private static TxTransition onRollbackRequested(TxState state, TxEvent.RollbackRequested event) {
        XAReturnCode override = state.voteOverrides().rollbackVote();
        List<TxEffect> effects = new ArrayList<>();
        if (state.phase() != TxPhase.ROLLED_BACK) {
            for (String branchId : state.enlistedBranches()) {
                if (!state.readOnlyBranches().contains(branchId)) {
                    effects.add(new TxEffect.RollbackBranch(branchId));
                }
            }
        }
        effects.add(TxEffect.CleanupTransaction.INSTANCE);
        effects.add(new TxEffect.ReplyRollback(override != null ? override : XAReturnCode.XA_OK));
        TxState rolledBack = new TxState(
                TxPhase.ROLLED_BACK,
                state.enlistedBranches(),
                Set.of(),
                state.readOnlyBranches(),
                state.nextPrepareIndex(),
                state.localMatched(),
                state.voteOverrides(),
                state.createdAt(),
                event.now());
        return new TxTransition(rolledBack, effects);
    }

    private static List<String> selectBranchesToCommit(TxState state) {
        if (state.phase() == TxPhase.ACTIVE) {
            return state.enlistedBranches();
        }
        List<String> targets = new ArrayList<>(state.preparedBranches().size());
        for (String branchId : state.enlistedBranches()) {
            if (state.preparedBranches().contains(branchId)) {
                targets.add(branchId);
            }
        }
        return targets;
    }

    private static XAReturnCode resolveSuccessfulPrepareOutcome(TxState state, Set<String> preparedBranches) {
        XAReturnCode override = state.voteOverrides().prepareVote();
        if (override != null) {
            return override;
        }
        if (!state.enlistedBranches().isEmpty() && preparedBranches.isEmpty() && !state.localMatched()) {
            return XAReturnCode.XA_RDONLY;
        }
        return XAReturnCode.XA_OK;
    }

    private static boolean isAbortVote(XAReturnCode code) {
        return code != XAReturnCode.XA_OK && code != XAReturnCode.XA_RDONLY;
    }

    private static TxState withUpdatedAt(TxState state, Instant now) {
        return new TxState(
                state.phase(),
                state.enlistedBranches(),
                state.preparedBranches(),
                state.readOnlyBranches(),
                state.nextPrepareIndex(),
                state.localMatched(),
                state.voteOverrides(),
                state.createdAt(),
                now);
    }
}
