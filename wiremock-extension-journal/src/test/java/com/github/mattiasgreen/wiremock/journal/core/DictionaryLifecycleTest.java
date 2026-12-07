package com.github.mattiasgreen.wiremock.journal.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class DictionaryLifecycleTest {

    @Test
    void fullLifecycleTransitionsCollectingTrainingReadyAndEviction() {
        byte[] sample1 = "payload-1".getBytes(StandardCharsets.UTF_8);
        byte[] sample2 = "payload-2".getBytes(StandardCharsets.UTF_8);

        DictionaryLifecycle.ClusterState state = DictionaryLifecycle.ClusterState.initial();

        // Empty sample is ignored
        DictionaryLifecycle.Transition emptyStep =
                DictionaryLifecycle.step(state, new DictionaryLifecycle.Event.SampleRecorded(new byte[0]), 2);
        assertThat(emptyStep.nextState()).isEqualTo(state);
        assertThat(emptyStep.effects()).isEmpty();

        // First sample stays in Collecting
        DictionaryLifecycle.Transition step1 =
                DictionaryLifecycle.step(state, new DictionaryLifecycle.Event.SampleRecorded(sample1), 2);
        assertThat(step1.nextState()).isInstanceOf(DictionaryLifecycle.ClusterState.Collecting.class);
        assertThat(((DictionaryLifecycle.ClusterState.Collecting) step1.nextState()).samples())
                .hasSize(1);
        assertThat(step1.effects()).isEmpty();

        // Second sample hits threshold -> transitions to Training with StartAsyncTraining effect
        DictionaryLifecycle.Transition step2 =
                DictionaryLifecycle.step(step1.nextState(), new DictionaryLifecycle.Event.SampleRecorded(sample2), 2);
        assertThat(step2.nextState()).isInstanceOf(DictionaryLifecycle.ClusterState.Training.class);
        assertThat(step2.effects()).hasSize(1);
        assertThat(step2.effects().get(0)).isInstanceOf(DictionaryLifecycle.Effect.StartAsyncTraining.class);

        // Samples and duplicate triggers during Training are ignored (no illegal buffer accumulation)
        DictionaryLifecycle.Transition duringTraining =
                DictionaryLifecycle.step(step2.nextState(), new DictionaryLifecycle.Event.SampleRecorded(sample1), 2);
        assertThat(duringTraining.nextState()).isInstanceOf(DictionaryLifecycle.ClusterState.Training.class);
        assertThat(duringTraining.effects()).isEmpty();

        // TrainingSucceeded -> Ready + NotifyListeners
        DictionaryLifecycle.Transition trained =
                DictionaryLifecycle.step(step2.nextState(), new DictionaryLifecycle.Event.TrainingSucceeded(), 2);
        assertThat(trained.nextState()).isInstanceOf(DictionaryLifecycle.ClusterState.Ready.class);
        assertThat(trained.effects()).containsExactly(new DictionaryLifecycle.Effect.NotifyListeners());

        // EvictedFromCache -> back to Collecting(empty)
        DictionaryLifecycle.Transition evicted =
                DictionaryLifecycle.step(trained.nextState(), new DictionaryLifecycle.Event.EvictedFromCache(), 2);
        assertThat(evicted.nextState()).isEqualTo(DictionaryLifecycle.ClusterState.initial());
        assertThat(evicted.effects()).isEmpty();
    }

    @Test
    void trainingFailureResetsClusterToCollecting() {
        DictionaryLifecycle.Transition failed = DictionaryLifecycle.step(
                new DictionaryLifecycle.ClusterState.Training(), new DictionaryLifecycle.Event.TrainingFailed(), 5);
        assertThat(failed.nextState()).isEqualTo(DictionaryLifecycle.ClusterState.initial());
        assertThat(failed.effects()).isEmpty();
    }

    @Test
    void effectiveDictionarySizeRespectsBounds() {
        assertThat(DictionaryLifecycle.effectiveDictionarySize(0, 32_768)).isZero();
        assertThat(DictionaryLifecycle.effectiveDictionarySize(100, 32_768)).isEqualTo(256);
        assertThat(DictionaryLifecycle.effectiveDictionarySize(4_000, 32_768)).isEqualTo(2_000);
        assertThat(DictionaryLifecycle.effectiveDictionarySize(100_000, 32_768)).isEqualTo(32_768);
    }
}
