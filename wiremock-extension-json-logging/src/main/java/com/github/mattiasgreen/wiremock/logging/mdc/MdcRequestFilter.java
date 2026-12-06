package com.github.mattiasgreen.wiremock.logging.mdc;

import com.github.mattiasgreen.wiremock.logging.core.TraceparentParser;
import com.github.tomakehurst.wiremock.extension.requestfilter.RequestFilterAction;
import com.github.tomakehurst.wiremock.extension.requestfilter.RequestFilterV2;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.util.Objects;
import org.slf4j.MDC;

/**
 * Intercepts incoming requests, extracts corporate headers,
 * normalizes keys into snake_case, and stores them in SLF4J MDC.
 */
public class MdcRequestFilter implements RequestFilterV2 {

    public static final String FILTER_NAME = "mdc-request-filter";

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
        extractCorporateHeaders(request);
        extractTraceparent(request);
        return RequestFilterAction.continueWith(request);
    }

    private void extractCorporateHeaders(Request request) {
        for (HttpHeader header : request.getHeaders().all()) {
            putHeaderIfExtracted(header);
        }
    }

    private void putHeaderIfExtracted(HttpHeader header) {
        if (!headerNormalizer.shouldExtract(header.key())) {
            return;
        }
        String value = header.firstValue();
        if (value != null) {
            MDC.put(headerNormalizer.normalize(header.key()), value);
        }
    }

    private void extractTraceparent(Request request) {
        HttpHeader traceparentHeader = request.header("traceparent");
        if (traceparentHeader == null || !traceparentHeader.isPresent()) {
            return;
        }
        TraceparentParser.parse(traceparentHeader.firstValue()).ifPresent(ctx -> {
            MDC.put("trace_id", ctx.traceId());
            MDC.put("span_id", ctx.spanId());
        });
    }
}
