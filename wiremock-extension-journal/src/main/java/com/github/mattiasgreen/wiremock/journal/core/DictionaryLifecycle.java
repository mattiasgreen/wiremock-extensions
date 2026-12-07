package com.github.mattiasgreen.wiremock.journal.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure per-cluster dictionary training statechart.
 * Scopes buffered samples strictly inside {@link ClusterState.Collecting} so samples cannot accumulate
 * while training is in progress or after a dictionary is compiled and ready.
 */
public final class DictionaryLifecycle {

    public static final int MIN_EFFECTIVE_DICT_SIZE_BYTES = 256;

    private DictionaryLifecycle() {}

    public sealed interface ClusterState permits ClusterState.Collecting, ClusterState.Training, ClusterState.Ready {

        record Collecting(List<byte[]> samples) implements ClusterState {
            public Collecting {
                Objects.requireNonNull(samples, "samples must not be null");
                samples = List.copyOf(samples);
            }
        }

        record Training() implements ClusterState {}

        record Ready() implements ClusterState {}

        static ClusterState initial() {
            return new Collecting(List.of());
        }
    }

    public sealed interface Event
            permits Event.SampleRecorded,
                    Event.TriggerTraining,
                    Event.TrainingSucceeded,
                    Event.TrainingFailed,
                    Event.EvictedFromCache {

        record SampleRecorded(byte[] payload) implements Event {
            public SampleRecorded {
                Objects.requireNonNull(payload, "payload must not be null");
            }
        }

        record TriggerTraining() implements Event {}

        record TrainingSucceeded() implements Event {}

        record TrainingFailed() implements Event {}

        record EvictedFromCache() implements Event {}
    }

    public sealed interface Effect permits Effect.StartAsyncTraining, Effect.NotifyListeners {

        record StartAsyncTraining(List<byte[]> samples) implements Effect {
            public StartAsyncTraining {
                Objects.requireNonNull(samples, "samples must not be null");
                if (samples.isEmpty()) {
                    throw new IllegalArgumentException("StartAsyncTraining requires at least one sample");
                }
                samples = List.copyOf(samples);
            }
        }

        record NotifyListeners() implements Effect {}
    }

    public record Transition(ClusterState nextState, List<Effect> effects) {
        public Transition {
            Objects.requireNonNull(nextState, "nextState must not be null");
            Objects.requireNonNull(effects, "effects must not be null");
            effects = List.copyOf(effects);
        }

        static Transition stay(ClusterState state) {
            return new Transition(state, List.of());
        }
    }

    public static Transition step(ClusterState state, Event event, int sampleThreshold) {
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(event, "event must not be null");
        if (sampleThreshold < 1) {
            throw new IllegalArgumentException("sampleThreshold must be >= 1, got: " + sampleThreshold);
        }

        return switch (state) {
            case ClusterState.Collecting collecting -> stepCollecting(collecting, event, sampleThreshold);
            case ClusterState.Training training -> stepTraining(training, event);
            case ClusterState.Ready ready -> stepReady(ready, event);
        };
    }

    private static Transition stepCollecting(ClusterState.Collecting collecting, Event event, int sampleThreshold) {
        return switch (event) {
            case Event.SampleRecorded recorded -> handleSample(collecting, recorded.payload(), sampleThreshold);
            case Event.TriggerTraining ignored -> triggerFromCollecting(collecting);
            case Event.TrainingSucceeded ignored -> new Transition(
                    new ClusterState.Ready(), List.of(new Effect.NotifyListeners()));
            case Event.TrainingFailed ignored -> Transition.stay(collecting);
            case Event.EvictedFromCache ignored -> Transition.stay(collecting);
        };
    }

    private static Transition handleSample(ClusterState.Collecting collecting, byte[] payload, int sampleThreshold) {
        if (payload.length == 0) {
            return Transition.stay(collecting);
        }
        List<byte[]> updated = new ArrayList<>(collecting.samples().size() + 1);
        updated.addAll(collecting.samples());
        updated.add(payload);

        if (updated.size() >= sampleThreshold) {
            return new Transition(new ClusterState.Training(), List.of(new Effect.StartAsyncTraining(updated)));
        }
        return new Transition(new ClusterState.Collecting(updated), List.of());
    }

    private static Transition triggerFromCollecting(ClusterState.Collecting collecting) {
        if (collecting.samples().isEmpty()) {
            return Transition.stay(collecting);
        }
        return new Transition(
                new ClusterState.Training(), List.of(new Effect.StartAsyncTraining(collecting.samples())));
    }

    private static Transition stepTraining(ClusterState.Training training, Event event) {
        return switch (event) {
            case Event.TrainingSucceeded ignored -> new Transition(
                    new ClusterState.Ready(), List.of(new Effect.NotifyListeners()));
            case Event.TrainingFailed ignored -> new Transition(ClusterState.initial(), List.of());
            case Event.SampleRecorded ignored -> Transition.stay(training);
            case Event.TriggerTraining ignored -> Transition.stay(training);
            case Event.EvictedFromCache ignored -> Transition.stay(training);
        };
    }

    private static Transition stepReady(ClusterState.Ready ready, Event event) {
        return switch (event) {
            case Event.EvictedFromCache ignored -> new Transition(ClusterState.initial(), List.of());
            case Event.SampleRecorded ignored -> Transition.stay(ready);
            case Event.TriggerTraining ignored -> Transition.stay(ready);
            case Event.TrainingSucceeded ignored -> Transition.stay(ready);
            case Event.TrainingFailed ignored -> Transition.stay(ready);
        };
    }

    /**
     * Computes an effective Zstandard dictionary size bounded by available sample volume.
     */
    public static int effectiveDictionarySize(int totalSampleSize, int targetDictSizeBytes) {
        if (totalSampleSize <= 0 || targetDictSizeBytes <= 0) {
            return 0;
        }
        return Math.min(targetDictSizeBytes, Math.max(MIN_EFFECTIVE_DICT_SIZE_BYTES, totalSampleSize / 2));
    }
}
