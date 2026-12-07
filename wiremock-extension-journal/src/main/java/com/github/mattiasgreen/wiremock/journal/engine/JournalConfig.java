package com.github.mattiasgreen.wiremock.journal.engine;

import com.github.mattiasgreen.wiremock.journal.core.GovernancePolicy;
import com.github.mattiasgreen.wiremock.journal.core.JournalConfigParser;

/**
 * Global configuration options for the adaptive request journal extension.
 * Supports environment variables and Java system properties, enforcing domain invariants at construction.
 */
public record JournalConfig(
        boolean compressionEnabled,
        boolean adaptivePruningEnabled,
        int maxDictionaries,
        int trainingSampleThreshold,
        int targetDictSizeBytes,
        long maxJournalMemoryBytes,
        long minHeadroomBytes) {

    public static final String ENV_COMPRESSION_ENABLED = "WIREMOCK_JOURNAL_COMPRESSION_ENABLED";
    public static final String PROP_COMPRESSION_ENABLED = "wiremock.journal.compression.enabled";

    public static final String ENV_ADAPTIVE_PRUNING_ENABLED = "WIREMOCK_JOURNAL_ADAPTIVE_PRUNING_ENABLED";
    public static final String PROP_ADAPTIVE_PRUNING_ENABLED = "wiremock.journal.adaptive.pruning.enabled";

    public static final String ENV_MAX_DICTIONARIES = "WIREMOCK_JOURNAL_MAX_DICTIONARIES";
    public static final String PROP_MAX_DICTIONARIES = "wiremock.journal.max.dictionaries";

    public static final String ENV_MAX_MEMORY_MB = "WIREMOCK_JOURNAL_MAX_MEMORY_MB";
    public static final String PROP_MAX_MEMORY_MB = "wiremock.journal.max.memory.mb";

    public static final int DEFAULT_MAX_DICTIONARIES = 64;
    public static final int DEFAULT_TRAINING_SAMPLE_THRESHOLD = 20;
    public static final int DEFAULT_DICT_SIZE_BYTES = 32 * 1024;
    public static final int MIN_DICT_SIZE_BYTES = 256;
    public static final long DEFAULT_MIN_HEADROOM_BYTES = JournalConfigParser.DEFAULT_MIN_HEADROOM_BYTES;
    public static final double DEFAULT_MIN_HEADROOM_RATIO = JournalConfigParser.DEFAULT_MIN_HEADROOM_RATIO;

    public JournalConfig {
        if (maxDictionaries < 1) {
            throw new IllegalArgumentException("maxDictionaries must be >= 1, got: " + maxDictionaries);
        }
        if (trainingSampleThreshold < 1) {
            throw new IllegalArgumentException("trainingSampleThreshold must be >= 1, got: " + trainingSampleThreshold);
        }
        if (targetDictSizeBytes < MIN_DICT_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "targetDictSizeBytes must be >= " + MIN_DICT_SIZE_BYTES + ", got: " + targetDictSizeBytes);
        }
        if (maxJournalMemoryBytes < 0) {
            throw new IllegalArgumentException("maxJournalMemoryBytes must be >= 0, got: " + maxJournalMemoryBytes);
        }
        if (minHeadroomBytes < 0) {
            throw new IllegalArgumentException("minHeadroomBytes must be >= 0, got: " + minHeadroomBytes);
        }
    }

    public GovernancePolicy toGovernancePolicy() {
        return GovernancePolicy.of(adaptivePruningEnabled, minHeadroomBytes, maxJournalMemoryBytes);
    }

    public static JournalConfig loadDefault() {
        boolean compression =
                JournalConfigParser.parseBoolean(env(ENV_COMPRESSION_ENABLED), prop(PROP_COMPRESSION_ENABLED), true);
        boolean pruning = JournalConfigParser.parseBoolean(
                env(ENV_ADAPTIVE_PRUNING_ENABLED), prop(PROP_ADAPTIVE_PRUNING_ENABLED), true);
        int maxDicts = JournalConfigParser.parsePositiveInt(
                env(ENV_MAX_DICTIONARIES), prop(PROP_MAX_DICTIONARIES), DEFAULT_MAX_DICTIONARIES);
        long maxMemoryBytes =
                JournalConfigParser.parseNonNegativeMbToBytes(env(ENV_MAX_MEMORY_MB), prop(PROP_MAX_MEMORY_MB), 256L);
        long minHeadroom =
                JournalConfigParser.resolveMinHeadroomBytes(Runtime.getRuntime().maxMemory());

        return new JournalConfig(
                compression,
                pruning,
                maxDicts,
                DEFAULT_TRAINING_SAMPLE_THRESHOLD,
                DEFAULT_DICT_SIZE_BYTES,
                maxMemoryBytes,
                minHeadroom);
    }

    private static String env(String key) {
        String val = System.getenv(key);
        return val != null ? val : "";
    }

    private static String prop(String key) {
        String val = System.getProperty(key);
        return val != null ? val : "";
    }
}
