package com.github.mattiasgreen.wiremock.casual.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.TxEffect;
import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.TxEvent;
import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.TxPhase;
import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.TxState;
import com.github.mattiasgreen.wiremock.casual.core.CasualTxStatechart.TxTransition;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.laz.casual.api.xa.XAReturnCode;

/**
 * Deterministic Simulation Tests (DSTs) for {@link CasualTxStatechart}, exercising hundreds of
 * seeded multi-branch 2PC/XA interleavings and asserting strict safety and cleanup invariants.
 */
class CasualTxStatechartDstTest {

    private static final long SIMULATION_SEED = 0xCA50A12026L;
    private static final int SIMULATION_RUNS = 500;
    private static final Instant BASE_TIME = Instant.parse("2026-01-01T00:00:00Z");
    private static final XAReturnCode[] ABORT_CODES = {
        XAReturnCode.XA_RBROLLBACK, XAReturnCode.XAER_RMERR, XAReturnCode.XA_RBDEADLOCK
    };
    private static final XAReturnCode[] COMMIT_OVERRIDES = {
        null, null, null, XAReturnCode.XA_HEURHAZ, XAReturnCode.XA_HEURRB
    };
    private static final XAReturnCode[] ROLLBACK_OVERRIDES = {null, null, null, XAReturnCode.XAER_RMERR};

    @Test
    @DisplayName("Seeded DST: 500 randomized multi-branch 2PC interleavings uphold all 3 invariants")
    void deterministicSimulationUpholdsAll2pcInvariants() {
        Random rng = new Random(SIMULATION_SEED);
        Map<String, TxState> activeStore = new HashMap<>();

        for (int run = 0; run < SIMULATION_RUNS; run++) {
            String txId = "tx-" + run;
            Instant t = BASE_TIME.plusSeconds(run * 10L);
            TxState state = CasualTxStatechart.initial(t);
            activeStore.put(txId, state);

            int branchCount = rng.nextInt(6); // 0..5 branches
            List<String> branches = new ArrayList<>();
            for (int b = 0; b < branchCount; b++) {
                String branchId = "branch-" + b;
                branches.add(branchId);
                t = t.plusMillis(10);
                state = apply(activeStore, txId, state, new TxEvent.EnlistBranch(branchId, t))
                        .nextState();
                // Occasionally enlist duplicate branch ID to verify idempotent enlistment
                if (rng.nextInt(4) == 0) {
                    t = t.plusMillis(5);
                    state = apply(activeStore, txId, state, new TxEvent.EnlistBranch(branchId, t))
                            .nextState();
                }
            }
            assertThat(state.enlistedBranches()).containsExactlyElementsOf(branches);

            boolean includeLocal = branchCount == 0 || rng.nextBoolean();
            XAReturnCode prepOverride = null;
            XAReturnCode commitOverride = null;
            XAReturnCode rollbackOverride = null;
            if (includeLocal) {
                prepOverride = pickPrepareOverride(rng);
                commitOverride = COMMIT_OVERRIDES[rng.nextInt(COMMIT_OVERRIDES.length)];
                rollbackOverride = ROLLBACK_OVERRIDES[rng.nextInt(ROLLBACK_OVERRIDES.length)];
                t = t.plusMillis(10);
                state = apply(
                                activeStore,
                                txId,
                                state,
                                new TxEvent.RecordLocalCall(prepOverride, commitOverride, rollbackOverride, t))
                        .nextState();
            }

            int flow = rng.nextInt(10);
            if (flow < 2) {
                // Direct rollback-only (no prepare)
                simulateDirectRollback(activeStore, txId, state, rollbackOverride, t, rng);
            } else if (flow < 4) {
                // One-phase commit (no prior prepare)
                simulateOnePhaseCommit(activeStore, txId, state, commitOverride, t, rng);
            } else {
                // Full 2PC prepare -> (commit | rollback | duplicate prepare | mid-prepare abort)
                simulateTwoPhaseCommit(
                        activeStore, txId, state, prepOverride, commitOverride, rollbackOverride, t, rng);
            }

            // Invariant 2 (Atomic Cleanup): after terminal state, zero residual state remains in store
            assertThat(activeStore).doesNotContainKey(txId);
        }

        assertThat(activeStore).isEmpty();
    }

    @Test
    @DisplayName("Orphan prepared branches: failure at branch #2 rolls back branch #0 and #1, skips XA_RDONLY")
    void partialPrepareFailureRollsBackAllAlreadyPreparedBranches() {
        Instant t = BASE_TIME;
        TxState s = CasualTxStatechart.initial(t);
        s = CasualTxStatechart.step(s, new TxEvent.EnlistBranch("b0", t)).nextState();
        s = CasualTxStatechart.step(s, new TxEvent.EnlistBranch("b1", t)).nextState();
        s = CasualTxStatechart.step(s, new TxEvent.EnlistBranch("b2", t)).nextState();
        s = CasualTxStatechart.step(s, new TxEvent.EnlistBranch("b3", t)).nextState();

        TxTransition start = CasualTxStatechart.step(s, new TxEvent.PrepareRequested(t.plusMillis(1)));
        assertThat(start.nextState().phase()).isEqualTo(TxPhase.PREPARING);
        assertThat(start.effects()).containsExactly(new TxEffect.PrepareBranch("b0"));

        // b0 votes XA_OK
        TxTransition afterB0 =
                CasualTxStatechart.step(start.nextState(), new TxEvent.BranchPrepared("b0", XAReturnCode.XA_OK, t));
        assertThat(afterB0.effects()).containsExactly(new TxEffect.PrepareBranch("b1"));
        assertThat(afterB0.nextState().preparedBranches()).containsExactly("b0");

        // b1 votes XA_RDONLY (already completed read-only, must NOT be rolled back)
        TxTransition afterB1 = CasualTxStatechart.step(
                afterB0.nextState(), new TxEvent.BranchPrepared("b1", XAReturnCode.XA_RDONLY, t));
        assertThat(afterB1.effects()).containsExactly(new TxEffect.PrepareBranch("b2"));

        // b2 votes XA_RBROLLBACK -> must rollback b0 (prepared) and b3 (enlisted), skip b1 (RDONLY) and b2 (failed)
        TxTransition afterB2 = CasualTxStatechart.step(
                afterB1.nextState(), new TxEvent.BranchPrepared("b2", XAReturnCode.XA_RBROLLBACK, t));
        assertThat(afterB2.nextState().phase()).isEqualTo(TxPhase.ROLLED_BACK);
        assertThat(afterB2.nextState().preparedBranches()).isEmpty();
        assertThat(afterB2.effects())
                .containsExactly(
                        new TxEffect.RollbackBranch("b0"),
                        new TxEffect.RollbackBranch("b3"),
                        TxEffect.CleanupTransaction.INSTANCE,
                        new TxEffect.ReplyPrepare(XAReturnCode.XA_RBROLLBACK));
    }

    @Test
    @DisplayName("Chaos prepare abort override rolls back enlisted branches without preparing them")
    void chaosPrepareOverrideAbortsBeforePreparingUpstreams() {
        Instant t = BASE_TIME;
        TxState s = CasualTxStatechart.initial(t);
        s = CasualTxStatechart.step(s, new TxEvent.EnlistBranch("b0", t)).nextState();
        s = CasualTxStatechart.step(s, new TxEvent.EnlistBranch("b1", t)).nextState();
        s = CasualTxStatechart.step(s, new TxEvent.RecordLocalCall(XAReturnCode.XAER_RMERR, null, null, t))
                .nextState();

        TxTransition prep = CasualTxStatechart.step(s, new TxEvent.PrepareRequested(t.plusMillis(1)));
        assertThat(prep.nextState().phase()).isEqualTo(TxPhase.ROLLED_BACK);
        assertThat(prep.nextState().preparedBranches()).isEmpty();
        assertThat(prep.effects())
                .containsExactly(
                        new TxEffect.RollbackBranch("b0"),
                        new TxEffect.RollbackBranch("b1"),
                        TxEffect.CleanupTransaction.INSTANCE,
                        new TxEffect.ReplyPrepare(XAReturnCode.XAER_RMERR));
    }

    @Test
    @DisplayName("Duplicate prepare on PREPARED transaction is idempotent and does not re-prepare branches")
    void duplicatePrepareIsIdempotent() {
        Instant t = BASE_TIME;
        TxState s = CasualTxStatechart.initial(t);
        s = CasualTxStatechart.step(s, new TxEvent.EnlistBranch("b0", t)).nextState();
        s = CasualTxStatechart.step(s, new TxEvent.PrepareRequested(t)).nextState();
        s = CasualTxStatechart.step(s, new TxEvent.BranchPrepared("b0", XAReturnCode.XA_OK, t))
                .nextState();
        assertThat(s.phase()).isEqualTo(TxPhase.PREPARED);

        TxTransition dup = CasualTxStatechart.step(s, new TxEvent.PrepareRequested(t.plusSeconds(1)));
        assertThat(dup.nextState().phase()).isEqualTo(TxPhase.PREPARED);
        assertThat(dup.effects()).containsExactly(new TxEffect.ReplyPrepare(XAReturnCode.XA_OK));
    }

    @Test
    @DisplayName("TTL expiration and active transaction capacity bounds behave deterministically")
    void ttlExpirationAndCapacityBounds() {
        Instant created = BASE_TIME;
        TxState state = CasualTxStatechart.initial(created);
        Duration ttl = Duration.ofSeconds(30);

        assertThat(CasualTxStatechart.isExpired(state, created.plusSeconds(29), ttl))
                .isFalse();
        assertThat(CasualTxStatechart.isExpired(state, created.plusSeconds(30), ttl))
                .isTrue();
        assertThat(CasualTxStatechart.isExpired(state, created.plusSeconds(31), ttl))
                .isTrue();

        assertThatThrownBy(() -> CasualTxStatechart.isExpired(state, created, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(CasualTxStatechart.isActiveLimitExceeded(10, false, 10)).isTrue();
        assertThat(CasualTxStatechart.isActiveLimitExceeded(10, true, 10)).isFalse();
        assertThat(CasualTxStatechart.isActiveLimitExceeded(9, false, 10)).isFalse();
        assertThat(CasualTxStatechart.isActiveLimitExceeded(100, false, 0)).isFalse();
    }

    private void simulateDirectRollback(
            Map<String, TxState> store,
            String txId,
            TxState state,
            XAReturnCode rollbackOverride,
            Instant t,
            Random rng) {
        TxTransition tr = apply(store, txId, state, new TxEvent.RollbackRequested(t.plusMillis(10)));
        assertThat(tr.nextState().phase()).isEqualTo(TxPhase.ROLLED_BACK);
        assertThat(tr.nextState().preparedBranches()).isEmpty();

        List<XAReturnCode> branchOutcomes = new ArrayList<>();
        Set<String> rolledBack = new HashSet<>();
        for (TxEffect effect : tr.effects()) {
            if (effect instanceof TxEffect.RollbackBranch rb) {
                rolledBack.add(rb.branchId());
                branchOutcomes.add(rng.nextInt(5) == 0 ? XAReturnCode.XAER_RMFAIL : XAReturnCode.XA_OK);
            }
        }
        assertThat(rolledBack).containsExactlyInAnyOrderElementsOf(state.enlistedBranches());
        XAReturnCode finalCode = CasualTxStatechart.resolveFinalOutcome(rollbackOverride, branchOutcomes);
        if (rollbackOverride != null) {
            assertThat(finalCode).isEqualTo(rollbackOverride);
        }
    }

    private void simulateOnePhaseCommit(
            Map<String, TxState> store,
            String txId,
            TxState state,
            XAReturnCode commitOverride,
            Instant t,
            Random rng) {
        TxTransition tr = apply(store, txId, state, new TxEvent.CommitRequested(true, t.plusMillis(10)));
        assertThat(tr.nextState().phase()).isEqualTo(TxPhase.COMMITTED);
        assertThat(tr.nextState().preparedBranches()).isEmpty();

        List<XAReturnCode> branchOutcomes = new ArrayList<>();
        Set<String> committed = new HashSet<>();
        for (TxEffect effect : tr.effects()) {
            if (effect instanceof TxEffect.CommitBranch cb) {
                committed.add(cb.branchId());
                branchOutcomes.add(rng.nextInt(5) == 0 ? XAReturnCode.XAER_RMFAIL : XAReturnCode.XA_OK);
            }
        }
        assertThat(committed).containsExactlyInAnyOrderElementsOf(state.enlistedBranches());
        XAReturnCode finalCode = CasualTxStatechart.resolveFinalOutcome(commitOverride, branchOutcomes);
        if (commitOverride != null) {
            assertThat(finalCode).isEqualTo(commitOverride);
        }
    }

    private void simulateTwoPhaseCommit(
            Map<String, TxState> store,
            String txId,
            TxState state,
            XAReturnCode prepOverride,
            XAReturnCode commitOverride,
            XAReturnCode rollbackOverride,
            Instant t,
            Random rng) {
        Set<String> votedOk = new HashSet<>();
        Set<String> votedRdOnly = new HashSet<>();
        Set<String> rolledBackBranches = new HashSet<>();

        t = t.plusMillis(10);
        TxTransition tr = apply(store, txId, state, new TxEvent.PrepareRequested(t));
        state = tr.nextState();

        while (true) {
            String nextBranch = findPrepareBranch(tr.effects());
            if (nextBranch == null) {
                break;
            }
            XAReturnCode vote = pickBranchPrepareVote(rng);
            if (vote == XAReturnCode.XA_OK) {
                votedOk.add(nextBranch);
            } else if (vote == XAReturnCode.XA_RDONLY) {
                votedRdOnly.add(nextBranch);
            }
            t = t.plusMillis(10);
            tr = apply(store, txId, state, new TxEvent.BranchPrepared(nextBranch, vote, t));
            state = tr.nextState();
        }

        for (TxEffect effect : tr.effects()) {
            if (effect instanceof TxEffect.RollbackBranch rb) {
                rolledBackBranches.add(rb.branchId());
            }
        }

        XAReturnCode prepReply = extractPrepareReply(tr.effects());
        if (prepOverride != null && prepOverride != XAReturnCode.XA_OK && prepOverride != XAReturnCode.XA_RDONLY) {
            // Invariant 3: chaos prepare abort override always wins deterministically
            assertThat(prepReply).isEqualTo(prepOverride);
            assertThat(state.phase()).isEqualTo(TxPhase.ROLLED_BACK);
        }

        if (state.phase() == TxPhase.ROLLED_BACK) {
            // Invariant 1 (Zero Orphan Prepared Branches): every XA_OK branch received RollbackBranch
            assertThat(state.preparedBranches()).isEmpty();
            assertThat(rolledBackBranches).containsAll(votedOk);
            assertThat(votedRdOnly)
                    .allSatisfy(b -> assertThat(rolledBackBranches).doesNotContain(b));
            return;
        }

        if (state.phase() == TxPhase.COMMITTED) {
            // Read-only prepare completion already cleaned up atomically
            assertThat(prepReply).isEqualTo(XAReturnCode.XA_RDONLY);
            assertThat(store).doesNotContainKey(txId);
            return;
        }

        // Now in PREPARED state: optionally send a duplicate prepare
        if (rng.nextInt(4) == 0) {
            t = t.plusMillis(5);
            TxTransition dup = apply(store, txId, state, new TxEvent.PrepareRequested(t));
            assertThat(dup.nextState().phase()).isEqualTo(TxPhase.PREPARED);
            assertThat(findPrepareBranch(dup.effects())).isNull();
            state = dup.nextState();
        }

        // Phase 2: randomly commit or rollback
        t = t.plusMillis(10);
        if (rng.nextBoolean()) {
            TxTransition commitTr = apply(store, txId, state, new TxEvent.CommitRequested(false, t));
            assertThat(commitTr.nextState().phase()).isEqualTo(TxPhase.COMMITTED);
            assertThat(commitTr.nextState().preparedBranches()).isEmpty();

            Set<String> committed = new HashSet<>();
            List<XAReturnCode> outcomes = new ArrayList<>();
            for (TxEffect effect : commitTr.effects()) {
                if (effect instanceof TxEffect.CommitBranch cb) {
                    committed.add(cb.branchId());
                    outcomes.add(rng.nextInt(5) == 0 ? XAReturnCode.XAER_RMFAIL : XAReturnCode.XA_OK);
                }
            }
            assertThat(committed).containsExactlyInAnyOrderElementsOf(votedOk);
            assertThat(votedRdOnly).allSatisfy(b -> assertThat(committed).doesNotContain(b));

            XAReturnCode finalCode = CasualTxStatechart.resolveFinalOutcome(commitOverride, outcomes);
            if (commitOverride != null) {
                assertThat(finalCode).isEqualTo(commitOverride);
            }
        } else {
            TxTransition rbTr = apply(store, txId, state, new TxEvent.RollbackRequested(t));
            assertThat(rbTr.nextState().phase()).isEqualTo(TxPhase.ROLLED_BACK);
            assertThat(rbTr.nextState().preparedBranches()).isEmpty();

            Set<String> rolledBack = new HashSet<>();
            List<XAReturnCode> outcomes = new ArrayList<>();
            for (TxEffect effect : rbTr.effects()) {
                if (effect instanceof TxEffect.RollbackBranch rb) {
                    rolledBack.add(rb.branchId());
                    outcomes.add(rng.nextInt(5) == 0 ? XAReturnCode.XAER_RMFAIL : XAReturnCode.XA_OK);
                }
            }
            assertThat(rolledBack).containsAll(votedOk);
            assertThat(votedRdOnly).allSatisfy(b -> assertThat(rolledBack).doesNotContain(b));

            XAReturnCode finalCode = CasualTxStatechart.resolveFinalOutcome(rollbackOverride, outcomes);
            if (rollbackOverride != null) {
                assertThat(finalCode).isEqualTo(rollbackOverride);
            }
        }
    }

    private static TxTransition apply(Map<String, TxState> store, String txId, TxState state, TxEvent event) {
        TxTransition tr = CasualTxStatechart.step(state, event);
        if (tr.effects().contains(TxEffect.CleanupTransaction.INSTANCE)) {
            store.remove(txId);
        } else {
            store.put(txId, tr.nextState());
        }
        return tr;
    }

    private static XAReturnCode pickPrepareOverride(Random rng) {
        int roll = rng.nextInt(10);
        if (roll < 6) {
            return null;
        }
        if (roll == 6) {
            return XAReturnCode.XA_OK;
        }
        if (roll == 7) {
            return XAReturnCode.XA_RDONLY;
        }
        return ABORT_CODES[rng.nextInt(ABORT_CODES.length)];
    }

    private static XAReturnCode pickBranchPrepareVote(Random rng) {
        int roll = rng.nextInt(10);
        if (roll < 5) {
            return XAReturnCode.XA_OK;
        }
        if (roll < 7) {
            return XAReturnCode.XA_RDONLY;
        }
        return ABORT_CODES[rng.nextInt(ABORT_CODES.length)];
    }

    private static String findPrepareBranch(List<TxEffect> effects) {
        for (TxEffect effect : effects) {
            if (effect instanceof TxEffect.PrepareBranch pb) {
                return pb.branchId();
            }
        }
        return null;
    }

    private static XAReturnCode extractPrepareReply(List<TxEffect> effects) {
        for (TxEffect effect : effects) {
            if (effect instanceof TxEffect.ReplyPrepare rp) {
                return rp.returnCode();
            }
        }
        throw new AssertionError("Missing ReplyPrepare effect in " + effects);
    }
}
