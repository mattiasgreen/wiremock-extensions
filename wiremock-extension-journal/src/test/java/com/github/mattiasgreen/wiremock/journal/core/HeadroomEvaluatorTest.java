package com.github.mattiasgreen.wiremock.journal.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class HeadroomEvaluatorTest {

    @Test
    void disabledPolicyNeverRequiresEviction() {
        GovernancePolicy policy = GovernancePolicy.of(false, 10_000L, 5_000L);
        assertThat(policy).isInstanceOf(GovernancePolicy.Disabled.class);
        assertThat(policy.isEnabled()).isFalse();

        HeadroomEvaluator.MemorySnapshot snapshot = new HeadroomEvaluator.MemorySnapshot(100_000L, 500L, 50, 0L, true);

        assertThat(HeadroomEvaluator.evaluateStatus(policy, snapshot))
                .isInstanceOf(HeadroomStatus.GovernanceDisabled.class);
        assertThat(HeadroomEvaluator.planEviction(policy, snapshot)).isInstanceOf(EvictionPlan.Retain.class);
    }

    @Test
    void healthyStatusWhenWithinQuotaAndAboveHeadroom() {
        GovernancePolicy policy = GovernancePolicy.of(true, 10_000L, 50_000L);
        HeadroomEvaluator.MemorySnapshot snapshot =
                new HeadroomEvaluator.MemorySnapshot(20_000L, 500L, 40, 25_000L, false);

        HeadroomStatus status = HeadroomEvaluator.evaluateStatus(policy, snapshot);
        assertThat(status).isEqualTo(new HeadroomStatus.Healthy(25_000L));
        assertThat(status.requiresEviction()).isFalse();
        assertThat(HeadroomEvaluator.planEviction(policy, snapshot)).isEqualTo(new EvictionPlan.Retain());
    }

    @Test
    void quotaExceededCalculatesExactDeficitBatch() {
        GovernancePolicy policy = GovernancePolicy.of(true, 10_000L, 5_000L);
        // Deficit = 10_000 - 5_000 = 5_000; avg = 1_000 => 5 evictions
        HeadroomEvaluator.MemorySnapshot snapshot =
                new HeadroomEvaluator.MemorySnapshot(10_000L, 1_000L, 20, 50_000L, false);

        EvictionPlan plan = HeadroomEvaluator.planEviction(policy, snapshot);
        assertThat(plan).isInstanceOf(EvictionPlan.EvictBatch.class);
        EvictionPlan.EvictBatch batch = (EvictionPlan.EvictBatch) plan;
        assertThat(batch.count()).isEqualTo(5);
        assertThat(batch.reason()).isEqualTo(new HeadroomStatus.QuotaExceeded(5_000L, 5_000L));
    }

    @Test
    void lowHeadroomPlansBoundedProportionalBatch() {
        GovernancePolicy policy = GovernancePolicy.of(true, 20_000L, 0L);
        assertThat(((GovernancePolicy.Active) policy).quota())
                .isInstanceOf(GovernancePolicy.MemoryQuota.Unlimited.class);

        // 100 events -> 20% = 20 events
        HeadroomEvaluator.MemorySnapshot snapshot =
                new HeadroomEvaluator.MemorySnapshot(50_000L, 500L, 100, 5_000L, false);
        EvictionPlan plan = HeadroomEvaluator.planEviction(policy, snapshot);
        assertThat(plan).isEqualTo(new EvictionPlan.EvictBatch(20, new HeadroomStatus.LowHeadroom(5_000L, 20_000L)));

        // 1000 events -> 20% = 200, capped at 50
        HeadroomEvaluator.MemorySnapshot largeSnapshot =
                new HeadroomEvaluator.MemorySnapshot(500_000L, 500L, 1000, 5_000L, false);
        assertThat(HeadroomEvaluator.planEviction(policy, largeSnapshot).countOrZero())
                .isEqualTo(50);

        // 5 events -> min(5, max(10, 1)) = 5
        HeadroomEvaluator.MemorySnapshot tinySnapshot =
                new HeadroomEvaluator.MemorySnapshot(2_500L, 500L, 5, 5_000L, false);
        assertThat(HeadroomEvaluator.planEviction(policy, tinySnapshot).countOrZero())
                .isEqualTo(5);
    }

    @Test
    void gcCriticalPressureTriggersEvictionEvenWithHealthyHeadroom() {
        GovernancePolicy policy = GovernancePolicy.of(true, 10_000L, 0L);
        HeadroomEvaluator.MemorySnapshot snapshot =
                new HeadroomEvaluator.MemorySnapshot(10_000L, 500L, 100, 50_000L, true);

        EvictionPlan plan = HeadroomEvaluator.planEviction(policy, snapshot);
        assertThat(plan).isEqualTo(new EvictionPlan.EvictBatch(20, new HeadroomStatus.GcCriticalPressure(50_000L)));
    }

    @Test
    void emptyJournalAlwaysRetains() {
        GovernancePolicy policy = GovernancePolicy.of(true, 10_000L, 1_000L);
        HeadroomEvaluator.MemorySnapshot snapshot = new HeadroomEvaluator.MemorySnapshot(5_000L, 500L, 0, 0L, true);

        assertThat(HeadroomEvaluator.planEviction(policy, snapshot)).isEqualTo(new EvictionPlan.Retain());
    }

    @Test
    void rejectsIllegalPolicyAndPlanInvariants() {
        assertThatThrownBy(() -> GovernancePolicy.of(true, -1L, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GovernancePolicy.of(true, 0L, -5L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GovernancePolicy.MemoryQuota.Bounded(0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EvictionPlan.EvictBatch(0, new HeadroomStatus.Healthy(100L)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
