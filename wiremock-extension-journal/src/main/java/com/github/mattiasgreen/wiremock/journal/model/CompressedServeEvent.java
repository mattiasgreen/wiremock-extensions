package com.github.mattiasgreen.wiremock.journal.model;

import com.github.mattiasgreen.wiremock.journal.core.StoredPayload;
import com.github.mattiasgreen.wiremock.journal.engine.DictionaryPool;
import com.github.mattiasgreen.wiremock.journal.engine.ZstdCodec;
import com.github.tomakehurst.wiremock.common.Limit;
import com.github.tomakehurst.wiremock.http.*;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Memory-efficient ServeEvent that retains request and response payloads as pure {@link StoredPayload}
 * sum types, decompressing transiently on-the-fly when getters are accessed without re-caching raw bytes
 * on the heap or retaining heavy engine references.
 */
public class CompressedServeEvent extends ServeEvent {

    @FunctionalInterface
    public interface PayloadDecompressor {
        byte[] decompress(byte[] compressed, int originalSize, ClusterSignature signature, boolean usedDictionary);
    }

    @FunctionalInterface
    public interface StoredPayloadDecompressor {
        byte[] decompress(StoredPayload payload);
    }

    private final ClusterSignature signature;
    private final StoredPayload requestPayload;
    private final StoredPayload responsePayload;
    private final StoredPayload.CompressionMode compressionMode;

    private final Request requestMetadata;
    private final int responseStatus;
    private final HttpHeaders responseHeaders;
    private final Fault responseFault;

    private final StoredPayloadDecompressor decompressor;

    /**
     * Primary ADT value constructor. Does not perform compression or side-effects.
     */
    public CompressedServeEvent(
            ServeEvent original,
            ClusterSignature signature,
            StoredPayload requestPayload,
            StoredPayload responsePayload,
            StoredPayload.CompressionMode compressionMode,
            StoredPayloadDecompressor decompressor) {
        super(
                original.getId(),
                createEmptyRequestShell(original.getRequest()),
                original.getStubMapping(),
                resolveResponseDefinition(original),
                createEmptyResponseShell(original.getResponse()),
                original.getResponseDefinition() != null && original.getWasMatched(),
                original.getTiming(),
                copySubEvents(original));

        this.signature = Objects.requireNonNull(signature, "signature must not be null");
        this.requestPayload = Objects.requireNonNull(requestPayload, "requestPayload must not be null");
        this.responsePayload = Objects.requireNonNull(responsePayload, "responsePayload must not be null");
        this.compressionMode = Objects.requireNonNull(compressionMode, "compressionMode must not be null");
        this.decompressor = decompressor != null ? decompressor : StoredPayload::copyStoredBytes;

        this.requestMetadata = original.getRequest();
        this.responseStatus = resolveResponseStatus(original);
        this.responseHeaders = resolveResponseHeaders(original);
        this.responseFault = resolveResponseFault(original);
    }

    /**
     * Backwards-compatible pure value constructor adapting raw byte/flag inputs into {@link StoredPayload}.
     */
    public CompressedServeEvent(
            ServeEvent original,
            ClusterSignature signature,
            byte[] compressedRequestBody,
            byte[] compressedResponseBody,
            int rawRequestSize,
            int rawResponseSize,
            boolean usedDictionary,
            PayloadDecompressor decompressor) {
        this(
                original,
                signature,
                toStoredPayload(compressedRequestBody, rawRequestSize, signature, usedDictionary),
                toStoredPayload(compressedResponseBody, rawResponseSize, signature, usedDictionary),
                usedDictionary
                        ? new StoredPayload.CompressionMode.DictionaryBacked(signature.key())
                        : new StoredPayload.CompressionMode.Baseline(),
                adaptLegacyDecompressor(decompressor, signature));
    }

    /**
     * Legacy constructor preserved for backwards-compatibility.
     */
    public CompressedServeEvent(
            ServeEvent original, ClusterSignature signature, ZstdCodec codec, DictionaryPool dictionaryPool) {
        this(original, signature, createCompacted(original, signature, codec, dictionaryPool));
    }

    private record CompactedData(
            StoredPayload req,
            StoredPayload resp,
            StoredPayload.CompressionMode mode,
            StoredPayloadDecompressor decompressor) {}

    private CompressedServeEvent(ServeEvent original, ClusterSignature signature, CompactedData data) {
        this(original, signature, data.req(), data.resp(), data.mode(), data.decompressor());
    }

    private static CompactedData createCompacted(
            ServeEvent original, ClusterSignature signature, ZstdCodec codec, DictionaryPool dictionaryPool) {
        byte[] rawReq = extractRequestBytes(original);
        byte[] rawResp = extractResponseBytes(original);
        DictionaryPool.CompiledDictionary dict =
                dictionaryPool != null ? dictionaryPool.getDictionary(signature) : null;

        StoredPayload reqPayload = compressOne(rawReq, signature, codec, dict);
        StoredPayload respPayload = compressOne(rawResp, signature, codec, dict);
        StoredPayload.CompressionMode mode = dict != null
                ? new StoredPayload.CompressionMode.DictionaryBacked(signature.key())
                : new StoredPayload.CompressionMode.Baseline();

        StoredPayloadDecompressor decoder = payload -> decompressWithPool(payload, codec, dictionaryPool);
        return new CompactedData(reqPayload, respPayload, mode, decoder);
    }

    private static StoredPayload compressOne(
            byte[] raw, ClusterSignature signature, ZstdCodec codec, DictionaryPool.CompiledDictionary dict) {
        if (raw.length == 0) {
            return new StoredPayload.Empty();
        }
        if (dict != null) {
            return StoredPayload.fromDictionary(
                    codec.compressWithDict(raw, dict.compressor()), raw.length, signature.key());
        }
        return StoredPayload.fromBaseline(codec.compressBaseline(raw), raw.length);
    }

    private static byte[] decompressWithPool(StoredPayload payload, ZstdCodec codec, DictionaryPool dictionaryPool) {
        return switch (payload) {
            case StoredPayload.Empty ignored -> StoredPayload.EMPTY_BYTES;
            case StoredPayload.Raw raw -> raw.bytes();
            case StoredPayload.ZstdBaseline b -> codec.decompressBaseline(b.compressedBytes(), b.originalSize());
            case StoredPayload.ZstdDictionary d -> {
                DictionaryPool.CompiledDictionary dict = dictionaryPool != null
                        ? dictionaryPool.getDictionary(new ClusterSignature(d.clusterKey()))
                        : null;
                yield dict != null
                        ? codec.decompressWithDict(d.compressedBytes(), dict.decompressor(), d.originalSize())
                        : codec.decompressBaseline(d.compressedBytes(), d.originalSize());
            }
        };
    }

    private static StoredPayload toStoredPayload(
            byte[] bytes, int rawSize, ClusterSignature signature, boolean usedDictionary) {
        byte[] safeBytes = bytes != null ? bytes : StoredPayload.EMPTY_BYTES;
        if (usedDictionary) {
            return StoredPayload.fromDictionary(safeBytes, rawSize, signature.key());
        }
        return StoredPayload.fromBaseline(safeBytes, rawSize);
    }

    private static StoredPayloadDecompressor adaptLegacyDecompressor(
            PayloadDecompressor legacy, ClusterSignature signature) {
        if (legacy == null) {
            return StoredPayload::copyStoredBytes;
        }
        return payload -> switch (payload) {
            case StoredPayload.Empty ignored -> StoredPayload.EMPTY_BYTES;
            case StoredPayload.Raw raw -> raw.bytes();
            case StoredPayload.ZstdBaseline b -> legacy.decompress(
                    b.compressedBytes(), b.originalSize(), signature, false);
            case StoredPayload.ZstdDictionary d -> legacy.decompress(
                    d.compressedBytes(), d.originalSize(), new ClusterSignature(d.clusterKey()), true);
        };
    }

    private static byte[] extractRequestBytes(ServeEvent original) {
        if (original.getRequest() != null && original.getRequest().getBody() != null) {
            return original.getRequest().getBody();
        }
        return StoredPayload.EMPTY_BYTES;
    }

    private static byte[] extractResponseBytes(ServeEvent original) {
        if (original.getResponse() != null && original.getResponse().getBody() != null) {
            return original.getResponse().getBody();
        }
        return StoredPayload.EMPTY_BYTES;
    }

    private static ResponseDefinition resolveResponseDefinition(ServeEvent original) {
        return original.getResponseDefinition() != null
                ? original.getResponseDefinition()
                : ResponseDefinition.notConfigured();
    }

    private static Queue<com.github.tomakehurst.wiremock.stubbing.SubEvent> copySubEvents(ServeEvent original) {
        return original.getSubEvents() != null ? new LinkedList<>(original.getSubEvents()) : new LinkedList<>();
    }

    private static int resolveResponseStatus(ServeEvent original) {
        return original.getResponse() != null ? original.getResponse().getStatus() : 200;
    }

    private static HttpHeaders resolveResponseHeaders(ServeEvent original) {
        return original.getResponse() != null ? original.getResponse().getHeaders() : new HttpHeaders();
    }

    private static Fault resolveResponseFault(ServeEvent original) {
        return original.getResponse() != null ? original.getResponse().getFault() : null;
    }

    private static LoggedRequest createEmptyRequestShell(LoggedRequest req) {
        if (req == null) {
            return null;
        }
        return LoggedRequest.createFrom(new DelegatingRequest(req, StoredPayload.EMPTY_BYTES));
    }

    private static LoggedResponse createEmptyResponseShell(LoggedResponse resp) {
        if (resp == null) {
            return null;
        }
        return new LoggedResponse(resp.getStatus(), resp.getHeaders(), null, resp.getFault(), "");
    }

    @Override
    public LoggedRequest getRequest() {
        if (requestMetadata == null) {
            return null;
        }
        byte[] decompressed = decompressor.decompress(requestPayload);
        return LoggedRequest.createFrom(new DelegatingRequest(requestMetadata, decompressed));
    }

    @Override
    public LoggedResponse getResponse() {
        byte[] decompressed = decompressor.decompress(responsePayload);
        Response response = Response.response()
                .status(responseStatus)
                .headers(responseHeaders)
                .body(decompressed)
                .fault(responseFault)
                .build();
        return LoggedResponse.from(response, Limit.UNLIMITED);
    }

    public ClusterSignature getSignature() {
        return signature;
    }

    public StoredPayload getRequestPayload() {
        return requestPayload;
    }

    public StoredPayload getResponsePayload() {
        return responsePayload;
    }

    public StoredPayload.CompressionMode getCompressionMode() {
        return compressionMode;
    }

    public boolean isUsedDictionary() {
        return compressionMode.usesDictionary();
    }

    public int getRawRequestSize() {
        return requestPayload.originalSize();
    }

    public int getRawResponseSize() {
        return responsePayload.originalSize();
    }

    public int getCompressedRequestSize() {
        return requestPayload.storedSize();
    }

    public int getCompressedResponseSize() {
        return responsePayload.storedSize();
    }

    public byte[] getCompressedRequestBody() {
        return requestPayload.copyStoredBytes();
    }

    public byte[] getCompressedResponseBody() {
        return responsePayload.copyStoredBytes();
    }

    public long getStoredMemorySizeBytes() {
        return (long) requestPayload.storedSize() + (long) responsePayload.storedSize();
    }

    /**
     * Fast free-text matching testing URL, headers, and transiently decompressed payload.
     */
    public boolean matchesText(String searchTerm) {
        if (searchTerm == null || searchTerm.isBlank()) {
            return true;
        }
        return matchesRequestMetadata(searchTerm)
                || matchesPayload(requestPayload, searchTerm)
                || matchesPayload(responsePayload, searchTerm);
    }

    private boolean matchesRequestMetadata(String searchTerm) {
        if (requestMetadata == null) {
            return false;
        }
        if (requestMetadata.getUrl() != null && requestMetadata.getUrl().contains(searchTerm)) {
            return true;
        }
        return matchesHeaders(requestMetadata.getHeaders(), searchTerm);
    }

    private static boolean matchesHeaders(HttpHeaders headers, String searchTerm) {
        if (headers == null) {
            return false;
        }
        for (HttpHeader header : headers.all()) {
            if (header.key().contains(searchTerm) || headerValuesContain(header, searchTerm)) {
                return true;
            }
        }
        return false;
    }

    private static boolean headerValuesContain(HttpHeader header, String searchTerm) {
        for (String value : header.values()) {
            if (value.contains(searchTerm)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesPayload(StoredPayload payload, String searchTerm) {
        if (payload.originalSize() == 0) {
            return false;
        }
        byte[] bytes = decompressor.decompress(payload);
        return new String(bytes, StandardCharsets.UTF_8).contains(searchTerm);
    }

    private static class DelegatingRequest implements Request {
        private final Request delegate;
        private final byte[] body;

        DelegatingRequest(Request delegate, byte[] body) {
            this.delegate = delegate;
            this.body = body != null ? body : StoredPayload.EMPTY_BYTES;
        }

        @Override
        public String getUrl() {
            return delegate.getUrl();
        }

        @Override
        public String getAbsoluteUrl() {
            return delegate.getAbsoluteUrl();
        }

        @Override
        public RequestMethod getMethod() {
            return delegate.getMethod();
        }

        @Override
        public String getScheme() {
            return delegate.getScheme();
        }

        @Override
        public String getHost() {
            return delegate.getHost();
        }

        @Override
        public int getPort() {
            return delegate.getPort();
        }

        @Override
        public String getClientIp() {
            return delegate.getClientIp();
        }

        @Override
        public String getHeader(String key) {
            return delegate.getHeader(key);
        }

        @Override
        public HttpHeader header(String key) {
            return delegate.header(key);
        }

        @Override
        public ContentTypeHeader contentTypeHeader() {
            return delegate.contentTypeHeader();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public boolean containsHeader(String key) {
            return delegate.containsHeader(key);
        }

        @Override
        public Set<String> getAllHeaderKeys() {
            return delegate.getAllHeaderKeys();
        }

        @Override
        public Map<String, Cookie> getCookies() {
            return delegate.getCookies();
        }

        @Override
        public QueryParameter queryParameter(String key) {
            return delegate.queryParameter(key);
        }

        @Override
        public FormParameter formParameter(String key) {
            return delegate.formParameter(key);
        }

        @Override
        public Map<String, FormParameter> formParameters() {
            return delegate.formParameters();
        }

        @Override
        public byte[] getBody() {
            return body.clone();
        }

        @Override
        public String getBodyAsString() {
            return new String(body, StandardCharsets.UTF_8);
        }

        @Override
        public String getBodyAsBase64() {
            return Base64.getEncoder().encodeToString(body);
        }

        @Override
        public boolean isBrowserProxyRequest() {
            return delegate.isBrowserProxyRequest();
        }

        @Override
        public Optional<Request> getOriginalRequest() {
            return Optional.ofNullable(delegate);
        }

        @Override
        public String getProtocol() {
            return delegate.getProtocol();
        }

        @Override
        public com.github.tomakehurst.wiremock.common.url.PathParams getPathParameters() {
            return delegate.getPathParameters();
        }

        @Override
        public boolean isMultipart() {
            return delegate.isMultipart();
        }

        @Override
        public Collection<Part> getParts() {
            return delegate.getParts();
        }

        @Override
        public Part getPart(String name) {
            return delegate.getPart(name);
        }
    }
}
