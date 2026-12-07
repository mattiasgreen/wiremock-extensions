package com.github.mattiasgreen.wiremock.journal.core;

import java.util.Objects;

/**
 * Pure algebraic representation of a stored request or response payload.
 * Collapses the product state (bytes x originalSize x usedDictionary x clusterKey) into a sum type
 * so invalid combinations (e.g., empty bytes with positive originalSize, or dictionary flag without cluster key)
 * are unrepresentable.
 */
public sealed interface StoredPayload
        permits StoredPayload.Empty, StoredPayload.Raw, StoredPayload.ZstdBaseline, StoredPayload.ZstdDictionary {

    byte[] EMPTY_BYTES = new byte[0];

    record Empty() implements StoredPayload {}

    record Raw(byte[] bytes) implements StoredPayload {
        public Raw {
            Objects.requireNonNull(bytes, "bytes must not be null");
            if (bytes.length == 0) {
                throw new IllegalArgumentException("Raw payload must not be empty; use StoredPayload.Empty");
            }
        }
    }

    record ZstdBaseline(byte[] compressedBytes, int originalSize) implements StoredPayload {
        public ZstdBaseline {
            Objects.requireNonNull(compressedBytes, "compressedBytes must not be null");
            if (compressedBytes.length == 0) {
                throw new IllegalArgumentException("compressedBytes must not be empty; use StoredPayload.Empty");
            }
            if (originalSize <= 0) {
                throw new IllegalArgumentException("originalSize must be positive, got: " + originalSize);
            }
        }
    }

    record ZstdDictionary(byte[] compressedBytes, int originalSize, String clusterKey) implements StoredPayload {
        public ZstdDictionary {
            Objects.requireNonNull(compressedBytes, "compressedBytes must not be null");
            Objects.requireNonNull(clusterKey, "clusterKey must not be null");
            if (compressedBytes.length == 0) {
                throw new IllegalArgumentException("compressedBytes must not be empty; use StoredPayload.Empty");
            }
            if (originalSize <= 0) {
                throw new IllegalArgumentException("originalSize must be positive, got: " + originalSize);
            }
            if (clusterKey.isBlank()) {
                throw new IllegalArgumentException("clusterKey must not be blank");
            }
        }
    }

    /**
     * Event-level compression mode capturing whether an event is uncompressed, baseline-compressed,
     * or dictionary-compressed under a specific cluster key.
     */
    sealed interface CompressionMode
            permits CompressionMode.Uncompressed, CompressionMode.Baseline, CompressionMode.DictionaryBacked {

        record Uncompressed() implements CompressionMode {}

        record Baseline() implements CompressionMode {}

        record DictionaryBacked(String clusterKey) implements CompressionMode {
            public DictionaryBacked {
                Objects.requireNonNull(clusterKey, "clusterKey must not be null");
                if (clusterKey.isBlank()) {
                    throw new IllegalArgumentException("clusterKey must not be blank");
                }
            }
        }

        default boolean usesDictionary() {
            return this instanceof DictionaryBacked;
        }
    }

    /**
     * Pure decision for whether an already-stored event should be recompacted into a target cluster dictionary.
     */
    sealed interface RecompactionPlan permits RecompactionPlan.Skip, RecompactionPlan.Upgrade {
        record Skip() implements RecompactionPlan {}

        record Upgrade(String targetClusterKey) implements RecompactionPlan {
            public Upgrade {
                Objects.requireNonNull(targetClusterKey, "targetClusterKey must not be null");
                if (targetClusterKey.isBlank()) {
                    throw new IllegalArgumentException("targetClusterKey must not be blank");
                }
            }
        }
    }

    static StoredPayload fromRaw(byte[] raw) {
        Objects.requireNonNull(raw, "raw must not be null");
        return raw.length == 0 ? new Empty() : new Raw(raw);
    }

    static StoredPayload fromBaseline(byte[] compressed, int originalSize) {
        Objects.requireNonNull(compressed, "compressed must not be null");
        if (compressed.length == 0 || originalSize <= 0) {
            return new Empty();
        }
        return new ZstdBaseline(compressed, originalSize);
    }

    static StoredPayload fromDictionary(byte[] compressed, int originalSize, String clusterKey) {
        Objects.requireNonNull(compressed, "compressed must not be null");
        Objects.requireNonNull(clusterKey, "clusterKey must not be null");
        if (compressed.length == 0 || originalSize <= 0) {
            return new Empty();
        }
        return new ZstdDictionary(compressed, originalSize, clusterKey);
    }

    static RecompactionPlan planRecompaction(
            CompressionMode currentMode,
            String currentClusterKey,
            String targetClusterKey,
            boolean compressionEnabled,
            boolean targetDictionaryAvailable) {
        Objects.requireNonNull(currentMode, "currentMode must not be null");
        Objects.requireNonNull(currentClusterKey, "currentClusterKey must not be null");
        Objects.requireNonNull(targetClusterKey, "targetClusterKey must not be null");

        if (!compressionEnabled || !targetDictionaryAvailable || targetClusterKey.isBlank()) {
            return new RecompactionPlan.Skip();
        }
        if (currentMode instanceof CompressionMode.DictionaryBacked && targetClusterKey.equals(currentClusterKey)) {
            return new RecompactionPlan.Skip();
        }
        return new RecompactionPlan.Upgrade(targetClusterKey);
    }

    default int originalSize() {
        return switch (this) {
            case Empty ignored -> 0;
            case Raw raw -> raw.bytes().length;
            case ZstdBaseline baseline -> baseline.originalSize();
            case ZstdDictionary dict -> dict.originalSize();
        };
    }

    default int storedSize() {
        return switch (this) {
            case Empty ignored -> 0;
            case Raw raw -> raw.bytes().length;
            case ZstdBaseline baseline -> baseline.compressedBytes().length;
            case ZstdDictionary dict -> dict.compressedBytes().length;
        };
    }

    default boolean usesDictionary() {
        return this instanceof ZstdDictionary;
    }

    default byte[] copyStoredBytes() {
        return switch (this) {
            case Empty ignored -> EMPTY_BYTES;
            case Raw raw -> raw.bytes().clone();
            case ZstdBaseline baseline -> baseline.compressedBytes().clone();
            case ZstdDictionary dict -> dict.compressedBytes().clone();
        };
    }
}
