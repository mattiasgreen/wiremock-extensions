package com.github.mattiasgreen.wiremock.journal.engine;

import com.github.mattiasgreen.wiremock.journal.core.StoredPayload;
import com.github.mattiasgreen.wiremock.journal.model.ClusterSignature;
import com.github.mattiasgreen.wiremock.journal.model.CompressedServeEvent;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.util.Objects;

/**
 * Humble Shell coordinating Zstandard payload compression, dictionary training sample collection,
 * search token indexing, and transient payload decompression over {@link StoredPayload} ADTs.
 */
public class AdaptiveJournalCompactor {

    private final ZstdCodec codec;
    private final DictionaryPool dictionaryPool;
    private final JournalSearchIndex searchIndex;
    private final JournalConfig config;

    public AdaptiveJournalCompactor() {
        this(JournalConfig.loadDefault());
    }

    public AdaptiveJournalCompactor(JournalConfig config) {
        this(new ZstdCodec(), new DictionaryPool(config), new JournalSearchIndex(), config);
    }

    public AdaptiveJournalCompactor(
            ZstdCodec codec, DictionaryPool dictionaryPool, JournalSearchIndex searchIndex, JournalConfig config) {
        this.codec = Objects.requireNonNull(codec, "codec must not be null");
        this.dictionaryPool = Objects.requireNonNull(dictionaryPool, "dictionaryPool must not be null");
        this.searchIndex = Objects.requireNonNull(searchIndex, "searchIndex must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
    }

    public ZstdCodec getCodec() {
        return codec;
    }

    public DictionaryPool getDictionaryPool() {
        return dictionaryPool;
    }

    public JournalSearchIndex getSearchIndex() {
        return searchIndex;
    }

    public JournalConfig getConfig() {
        return config;
    }

    /**
     * Compacts an incoming ServeEvent into a pure CompressedServeEvent value object.
     * Indexes search tokens while raw payloads are in hand and offers response samples for training.
     */
    public CompressedServeEvent compact(ServeEvent original) {
        if (original instanceof CompressedServeEvent c) {
            return c;
        }

        ClusterSignature signature = ClusterSignature.of(original);
        byte[] rawReq = extractBody(
                original.getRequest() != null ? original.getRequest().getBody() : null);
        byte[] rawResp = extractBody(
                original.getResponse() != null ? original.getResponse().getBody() : null);

        searchIndex.index(original.getId(), original);

        if (!config.compressionEnabled()) {
            return new CompressedServeEvent(
                    original,
                    signature,
                    StoredPayload.fromRaw(rawReq),
                    StoredPayload.fromRaw(rawResp),
                    new StoredPayload.CompressionMode.Uncompressed(),
                    this::decompressStoredPayload);
        }

        DictionaryPool.CompiledDictionary dict = resolveOrTrainDictionary(signature, rawResp);
        return buildCompressedEvent(original, signature, rawReq, rawResp, dict);
    }

    /**
     * Upgrades an existing baseline event to a specialized dictionary compression format.
     */
    public CompressedServeEvent recompact(CompressedServeEvent oldEvent, ClusterSignature targetSig) {
        if (oldEvent == null || targetSig == null) {
            return oldEvent;
        }

        DictionaryPool.CompiledDictionary dict = dictionaryPool.getDictionary(targetSig);
        StoredPayload.RecompactionPlan plan = StoredPayload.planRecompaction(
                oldEvent.getCompressionMode(),
                oldEvent.getSignature().key(),
                targetSig.key(),
                config.compressionEnabled(),
                dict != null);

        return switch (plan) {
            case StoredPayload.RecompactionPlan.Skip ignored -> oldEvent;
            case StoredPayload.RecompactionPlan.Upgrade ignored -> upgradeWithDictionary(oldEvent, targetSig, dict);
        };
    }

    /**
     * Transiently decompresses a {@link StoredPayload} ADT on demand.
     */
    public byte[] decompressStoredPayload(StoredPayload payload) {
        if (payload == null) {
            return StoredPayload.EMPTY_BYTES;
        }
        return switch (payload) {
            case StoredPayload.Empty ignored -> StoredPayload.EMPTY_BYTES;
            case StoredPayload.Raw raw -> raw.bytes();
            case StoredPayload.ZstdBaseline baseline -> codec.decompressBaseline(
                    baseline.compressedBytes(), baseline.originalSize());
            case StoredPayload.ZstdDictionary dictPayload -> decompressDictionaryPayload(dictPayload);
        };
    }

    /**
     * Backwards-compatible payload decompression entry point.
     */
    public byte[] decompressPayload(
            byte[] compressedBytes, int originalSize, ClusterSignature signature, boolean usedDictionary) {
        if (!config.compressionEnabled()) {
            return compressedBytes != null ? compressedBytes : StoredPayload.EMPTY_BYTES;
        }
        byte[] safeBytes = compressedBytes != null ? compressedBytes : StoredPayload.EMPTY_BYTES;
        StoredPayload payload = usedDictionary && signature != null
                ? StoredPayload.fromDictionary(safeBytes, originalSize, signature.key())
                : StoredPayload.fromBaseline(safeBytes, originalSize);
        return decompressStoredPayload(payload);
    }

    public void clear() {
        dictionaryPool.clear();
        searchIndex.clear();
    }

    private DictionaryPool.CompiledDictionary resolveOrTrainDictionary(ClusterSignature signature, byte[] rawResp) {
        DictionaryPool.CompiledDictionary dict = dictionaryPool.getDictionary(signature);
        if (dict != null) {
            return dict;
        }
        if (rawResp.length > 0) {
            dictionaryPool.recordSample(signature, rawResp);
        }
        return dictionaryPool.getDictionary(signature);
    }

    private CompressedServeEvent buildCompressedEvent(
            ServeEvent original,
            ClusterSignature signature,
            byte[] rawReq,
            byte[] rawResp,
            DictionaryPool.CompiledDictionary dict) {
        StoredPayload reqPayload = compressPayload(rawReq, signature, dict);
        StoredPayload respPayload = compressPayload(rawResp, signature, dict);
        StoredPayload.CompressionMode mode = dict != null
                ? new StoredPayload.CompressionMode.DictionaryBacked(signature.key())
                : new StoredPayload.CompressionMode.Baseline();

        return new CompressedServeEvent(
                original, signature, reqPayload, respPayload, mode, this::decompressStoredPayload);
    }

    private CompressedServeEvent upgradeWithDictionary(
            CompressedServeEvent oldEvent, ClusterSignature targetSig, DictionaryPool.CompiledDictionary dict) {
        byte[] rawReq = extractBody(
                oldEvent.getRequest() != null ? oldEvent.getRequest().getBody() : null);
        byte[] rawResp = extractBody(
                oldEvent.getResponse() != null ? oldEvent.getResponse().getBody() : null);
        return buildCompressedEvent(oldEvent, targetSig, rawReq, rawResp, dict);
    }

    private StoredPayload compressPayload(
            byte[] raw, ClusterSignature signature, DictionaryPool.CompiledDictionary dict) {
        if (raw.length == 0) {
            return new StoredPayload.Empty();
        }
        if (dict != null) {
            return StoredPayload.fromDictionary(
                    codec.compressWithDict(raw, dict.compressor()), raw.length, signature.key());
        }
        return StoredPayload.fromBaseline(codec.compressBaseline(raw), raw.length);
    }

    private byte[] decompressDictionaryPayload(StoredPayload.ZstdDictionary dictPayload) {
        DictionaryPool.CompiledDictionary dict =
                dictionaryPool.getDictionary(new ClusterSignature(dictPayload.clusterKey()));
        if (dict != null) {
            return codec.decompressWithDict(
                    dictPayload.compressedBytes(), dict.decompressor(), dictPayload.originalSize());
        }
        return codec.decompressBaseline(dictPayload.compressedBytes(), dictPayload.originalSize());
    }

    private static byte[] extractBody(byte[] body) {
        return body != null ? body : StoredPayload.EMPTY_BYTES;
    }
}
