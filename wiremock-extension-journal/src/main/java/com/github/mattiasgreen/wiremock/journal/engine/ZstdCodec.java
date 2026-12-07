package com.github.mattiasgreen.wiremock.journal.engine;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;
import com.github.luben.zstd.ZstdDictTrainer;
import com.github.mattiasgreen.wiremock.journal.core.DictionaryLifecycle;
import com.github.mattiasgreen.wiremock.journal.core.JournalConfigParser;
import java.util.Collection;

/**
 * High-performance Zstandard codec adapter supporting baseline and dictionary-backed operations.
 */
public class ZstdCodec {

    private static final int DEFAULT_LEVEL = 3;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final System.Logger LOGGER = System.getLogger(ZstdCodec.class.getName());

    public byte[] compressBaseline(byte[] src) {
        if (src == null || src.length == 0) {
            return EMPTY_BYTES;
        }
        return Zstd.compress(src, DEFAULT_LEVEL);
    }

    public byte[] decompressBaseline(byte[] compressed, int originalSize) {
        if (compressed == null || compressed.length == 0 || originalSize <= 0) {
            return EMPTY_BYTES;
        }
        return Zstd.decompress(compressed, originalSize);
    }

    public byte[] compressWithDict(byte[] src, ZstdDictCompress dictCompress) {
        if (src == null || src.length == 0) {
            return EMPTY_BYTES;
        }
        if (dictCompress == null) {
            return compressBaseline(src);
        }
        return Zstd.compress(src, dictCompress);
    }

    public byte[] decompressWithDict(byte[] compressed, ZstdDictDecompress dictDecompress, int originalSize) {
        if (compressed == null || compressed.length == 0 || originalSize <= 0) {
            return EMPTY_BYTES;
        }
        if (dictDecompress == null) {
            return decompressBaseline(compressed, originalSize);
        }
        return Zstd.decompress(compressed, dictDecompress, originalSize);
    }

    /**
     * Trains a compact Zstandard dictionary from representative payload samples.
     */
    public byte[] trainDictionary(Collection<byte[]> samples, int targetDictSizeBytes) {
        if (samples == null || samples.isEmpty()) {
            return EMPTY_BYTES;
        }

        int totalSampleSize = computeTotalSampleSize(samples);
        int effectiveDictSize = DictionaryLifecycle.effectiveDictionarySize(totalSampleSize, targetDictSizeBytes);
        if (effectiveDictSize <= 0) {
            return EMPTY_BYTES;
        }

        ZstdDictTrainer trainer = new ZstdDictTrainer(totalSampleSize, effectiveDictSize);
        addNonEmptySamples(trainer, samples);

        try {
            return trainer.trainSamples();
        } catch (RuntimeException e) {
            String sanitized = JournalConfigParser.sanitizeLogMessage(
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            LOGGER.log(System.Logger.Level.DEBUG, "Dictionary training failed: {0}", sanitized);
            return EMPTY_BYTES;
        }
    }

    private static int computeTotalSampleSize(Collection<byte[]> samples) {
        int total = 0;
        for (byte[] sample : samples) {
            if (sample != null) {
                total += sample.length;
            }
        }
        return total;
    }

    private static void addNonEmptySamples(ZstdDictTrainer trainer, Collection<byte[]> samples) {
        for (byte[] sample : samples) {
            if (sample != null && sample.length > 0) {
                trainer.addSample(sample);
            }
        }
    }
}
