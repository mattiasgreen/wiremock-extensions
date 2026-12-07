package com.github.mattiasgreen.wiremock.journal.engine;

import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;
import com.github.mattiasgreen.wiremock.journal.core.DictionaryLifecycle;
import com.github.mattiasgreen.wiremock.journal.core.JournalConfigParser;
import com.github.mattiasgreen.wiremock.journal.model.ClusterSignature;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Humble Shell managing an LRU pool of cluster-specific Zstandard dictionaries and asynchronous
 * virtual-thread training, delegating per-cluster lifecycle transitions to {@link DictionaryLifecycle}.
 */
public final class DictionaryPool {

    public static final int DEFAULT_MAX_DICTIONARIES = 64;
    public static final int DEFAULT_TRAINING_SAMPLE_THRESHOLD = 20;
    public static final int DEFAULT_DICT_SIZE_BYTES = 32 * 1024;

    private static final System.Logger LOGGER = System.getLogger(DictionaryPool.class.getName());

    public record CompiledDictionary(ZstdDictCompress compressor, ZstdDictDecompress decompressor, byte[] rawDict) {}

    private final int maxDictionaries;
    private final int sampleThreshold;
    private final int targetDictSizeBytes;
    private final ZstdCodec codec;

    private final Map<ClusterSignature, CompiledDictionary> dictionaryCache;
    private final ConcurrentHashMap<ClusterSignature, DictionaryLifecycle.ClusterState> clusterStates =
            new ConcurrentHashMap<>();
    private final List<Consumer<ClusterSignature>> trainingListeners = new CopyOnWriteArrayList<>();

    public DictionaryPool() {
        this(JournalConfig.loadDefault());
    }

    public DictionaryPool(JournalConfig config) {
        this(
                Objects.requireNonNull(config, "config must not be null").maxDictionaries(),
                config.trainingSampleThreshold(),
                config.targetDictSizeBytes(),
                new ZstdCodec());
    }

    public DictionaryPool(int maxDictionaries, int sampleThreshold, int targetDictSizeBytes, ZstdCodec codec) {
        if (maxDictionaries < 1) {
            throw new IllegalArgumentException("maxDictionaries must be >= 1, got: " + maxDictionaries);
        }
        if (sampleThreshold < 1) {
            throw new IllegalArgumentException("sampleThreshold must be >= 1, got: " + sampleThreshold);
        }
        this.maxDictionaries = maxDictionaries;
        this.sampleThreshold = sampleThreshold;
        this.targetDictSizeBytes = targetDictSizeBytes;
        this.codec = Objects.requireNonNull(codec, "codec must not be null");
        this.dictionaryCache = Collections.synchronizedMap(new BoundedLruMap(maxDictionaries, this::onEvicted));
    }

    public int getMaxDictionaries() {
        return maxDictionaries;
    }

    private static final class BoundedLruMap extends LinkedHashMap<ClusterSignature, CompiledDictionary> {
        private static final long serialVersionUID = 1L;
        private final int maxCapacity;
        private final transient Consumer<ClusterSignature> evictionCallback;

        BoundedLruMap(int maxCapacity, Consumer<ClusterSignature> evictionCallback) {
            super(16, 0.75f, true);
            this.maxCapacity = maxCapacity;
            this.evictionCallback = evictionCallback;
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<ClusterSignature, CompiledDictionary> eldest) {
            if (size() > maxCapacity) {
                // Never call native .close() on evicted dictionaries; concurrent readers may still use them.
                evictionCallback.accept(eldest.getKey());
                return true;
            }
            return false;
        }

        private void readObject(java.io.ObjectInputStream in) throws java.io.NotSerializableException {
            throw new java.io.NotSerializableException("BoundedLruMap is not serializable");
        }
    }

    public void onDictionaryTrained(Consumer<ClusterSignature> listener) {
        if (listener != null) {
            trainingListeners.add(listener);
        }
    }

    public CompiledDictionary getDictionary(ClusterSignature signature) {
        return dictionaryCache.get(signature);
    }

    public int getActiveDictionaryCount() {
        return dictionaryCache.size();
    }

    public boolean hasDictionary(ClusterSignature signature) {
        return dictionaryCache.containsKey(signature);
    }

    /**
     * Offers a payload sample to train a specialized dictionary for this cluster.
     * When sampleThreshold is reached, training triggers asynchronously on a virtual thread.
     */
    public void recordSample(ClusterSignature signature, byte[] payload) {
        if (signature == null || payload == null || payload.length == 0) {
            return;
        }
        applyEvent(signature, new DictionaryLifecycle.Event.SampleRecorded(payload));
    }

    public void triggerAsyncTraining(ClusterSignature signature) {
        if (signature == null) {
            return;
        }
        applyEvent(signature, new DictionaryLifecycle.Event.TriggerTraining());
    }

    public void clear() {
        clusterStates.clear();
        synchronized (dictionaryCache) {
            dictionaryCache.clear();
        }
    }

    private void onEvicted(ClusterSignature signature) {
        applyEvent(signature, new DictionaryLifecycle.Event.EvictedFromCache());
    }

    private void applyEvent(ClusterSignature signature, DictionaryLifecycle.Event event) {
        AtomicReference<List<DictionaryLifecycle.Effect>> effectsRef = new AtomicReference<>(List.of());
        clusterStates.compute(signature, (sig, current) -> {
            DictionaryLifecycle.ClusterState state =
                    current != null ? current : DictionaryLifecycle.ClusterState.initial();
            DictionaryLifecycle.Transition transition = DictionaryLifecycle.step(state, event, sampleThreshold);
            effectsRef.set(transition.effects());
            return transition.nextState();
        });
        executeEffects(signature, effectsRef.get());
    }

    private void executeEffects(ClusterSignature signature, List<DictionaryLifecycle.Effect> effects) {
        for (DictionaryLifecycle.Effect effect : effects) {
            switch (effect) {
                case DictionaryLifecycle.Effect.StartAsyncTraining start -> spawnTrainer(signature, start.samples());
                case DictionaryLifecycle.Effect.NotifyListeners ignored -> notifyListeners(signature);
            }
        }
    }

    private void spawnTrainer(ClusterSignature signature, List<byte[]> samples) {
        Thread.ofVirtual().name("zstd-trainer-" + signature.key()).start(() -> trainAndInstall(signature, samples));
    }

    private void trainAndInstall(ClusterSignature signature, List<byte[]> samples) {
        try {
            byte[] dictBytes = codec.trainDictionary(samples, targetDictSizeBytes);
            if (dictBytes != null && dictBytes.length > 0) {
                ZstdDictCompress compress = new ZstdDictCompress(dictBytes, 3);
                ZstdDictDecompress decompress = new ZstdDictDecompress(dictBytes);
                dictionaryCache.put(signature, new CompiledDictionary(compress, decompress, dictBytes));
                applyEvent(signature, new DictionaryLifecycle.Event.TrainingSucceeded());
                return;
            }
            applyEvent(signature, new DictionaryLifecycle.Event.TrainingFailed());
        } catch (RuntimeException e) {
            String sanitized = JournalConfigParser.sanitizeLogMessage(
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            LOGGER.log(System.Logger.Level.DEBUG, "Async training failed: {0}", sanitized);
            applyEvent(signature, new DictionaryLifecycle.Event.TrainingFailed());
        }
    }

    private void notifyListeners(ClusterSignature signature) {
        for (Consumer<ClusterSignature> listener : trainingListeners) {
            try {
                listener.accept(signature);
            } catch (RuntimeException e) {
                String sanitized = JournalConfigParser.sanitizeLogMessage(
                        e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                LOGGER.log(System.Logger.Level.DEBUG, "Dictionary training listener threw exception: {0}", sanitized);
            }
        }
    }
}
