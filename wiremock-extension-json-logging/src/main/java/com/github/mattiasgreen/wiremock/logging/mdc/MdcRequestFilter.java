package com.github.mattiasgreen.wiremock.logging.mdc;

import com.github.mattiasgreen.wiremock.logging.core.HeaderRedactor;
import com.github.mattiasgreen.wiremock.logging.core.HeaderRedactor.TraceParent;
import com.github.tomakehurst.wiremock.extension.requestfilter.RequestFilterAction;
import com.github.tomakehurst.wiremock.extension.requestfilter.RequestFilterV2;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import org.slf4j.MDC;

/**
 * Intercepts incoming requests, extracts corporate headers,
 * normalizes keys into snake_case, sanitizes values, and stores them in SLF4J MDC.
 */
public class MdcRequestFilter implements RequestFilterV2 {

    public static final String FILTER_NAME = "mdc-request-filter";

    private static final ThreadLocal<Set<String>> TRACKED_KEYS = new ThreadLocal<>();

    private final HeaderNormalizer headerNormalizer;

    public MdcRequestFilter() {
        this(new HeaderNormalizer());
    }

    public MdcRequestFilter(HeaderNormalizer headerNormalizer) {
        this.headerNormalizer = Objects.requireNonNull(headerNormalizer, "headerNormalizer must not be null");
    }

    @Override
    public String getName() {
        return FILTER_NAME;
    }

    @Override
    public boolean applyToStubs() {
        return true;
    }

    @Override
    public boolean applyToAdmin() {
        return true;
    }

    @Override
    public RequestFilterAction filter(Request request, ServeEvent serveEvent) {
        if (request == null || request.getHeaders() == null) {
            return RequestFilterAction.continueWith(request);
        }
        extractConfiguredHeaders(request);
        extractTraceParent(request);
        return RequestFilterAction.continueWith(request);
    }

    /**
     * Removes only the MDC keys added by {@link MdcRequestFilter} on the current thread,
     * preserving any unrelated caller-managed MDC entries.
     */
    public static void clearTrackedKeys() {
        Set<String> keys = TRACKED_KEYS.get();
        if (keys == null) {
            return;
        }
        try {
            for (String key : keys) {
                MDC.remove(key);
            }
        } finally {
            TRACKED_KEYS.remove();
        }
    }

    private void extractConfiguredHeaders(Request request) {
        for (HttpHeader header : request.getHeaders().all()) {
            if (!headerNormalizer.shouldExtract(header.key())) {
                continue;
            }
            String normalizedKey = headerNormalizer.normalize(header.key());
            String value = header.firstValue();
            if (value != null && !HeaderRedactor.isReservedJsonKey(normalizedKey)) {
                putTracked(normalizedKey, HeaderRedactor.sanitizeMdcValue(value));
            }
        }
    }

    private static void extractTraceParent(Request request) {
        HttpHeader traceparentHeader = request.header("traceparent");
        if (traceparentHeader == null || !traceparentHeader.isPresent()) {
            return;
        }
        TraceParent parsed = HeaderRedactor.parseTraceParent(traceparentHeader.firstValue());
        if (parsed != null) {
            putTracked("trace_id", parsed.traceId());
            putTracked("span_id", parsed.spanId());
        }
    }

    private static void putTracked(String key, String value) {
        Set<String> keys = TRACKED_KEYS.get();
        if (keys == null) {
            keys = new HashSet<>();
            TRACKED_KEYS.set(keys);
        }
        keys.add(key);
        MDC.put(key, value);
    }
}
