package com.github.mattiasgreen.wiremock.logging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.github.mattiasgreen.wiremock.logging.core.HeaderRedactor;
import com.github.mattiasgreen.wiremock.logging.core.MatchOutcome;
import com.github.mattiasgreen.wiremock.logging.mdc.MdcRequestFilter;
import com.github.mattiasgreen.wiremock.support.ServeEventTrafficSupport;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.LoggedResponse;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Formats every served request/response into a clean, single-line structured JSON log event,
 * with verbose payload formatting, sensitive header redaction, and MDC integration.
 */
public class JsonLoggingListener implements ServeEventListener {

    public static final String LISTENER_NAME = "json-logging-listener";
    private static final Logger LOG = LoggerFactory.getLogger("wiremock.traffic");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    private final boolean verbose;

    public JsonLoggingListener() {
        this(resolveVerboseSetting());
    }

    public JsonLoggingListener(boolean verbose) {
        this.verbose = verbose;
    }

    private static boolean resolveVerboseSetting() {
        String prop = System.getProperty("wiremock.verbose.json");
        if (prop != null) {
            return Boolean.parseBoolean(prop);
        }
        String env = System.getenv("WIREMOCK_VERBOSE_JSON");
        if (env != null) {
            return Boolean.parseBoolean(env);
        }
        String genericProp = System.getProperty("wiremock.verbose");
        return genericProp != null && Boolean.parseBoolean(genericProp);
    }

    @Override
    public String getName() {
        return LISTENER_NAME;
    }

    @Override
    public boolean applyGlobally() {
        return true;
    }

    @Override
    public void afterComplete(ServeEvent serveEvent, Parameters parameters) {
        try {
            WireMockLogEvent event = buildLogEvent(serveEvent);
            Map<String, String> mdcContext = MDC.getCopyOfContextMap();
            if (mdcContext != null) {
                event.setMdcTags(mdcContext);
            }
            emitJson(event);
        } finally {
            MdcRequestFilter.clearTrackedKeys();
        }
    }

    private void emitJson(WireMockLogEvent event) {
        try {
            String jsonOutput = OBJECT_MAPPER.writeValueAsString(event);
            LOG.info("{}", HeaderRedactor.sanitizeJsonLine(jsonOutput));
        } catch (JsonProcessingException e) {
            LOG.error("Failed to serialize WireMockLogEvent to JSON", e);
        }
    }

    private WireMockLogEvent buildLogEvent(ServeEvent serveEvent) {
        WireMockLogEvent event = new WireMockLogEvent();

        if (serveEvent.getTiming() != null) {
            event.setDurationMs(serveEvent.getTiming().getTotalTime());
        }

        applyMatchOutcome(event, serveEvent);
        event.setTrafficType(ServeEventTrafficSupport.classifyTrafficType(serveEvent));
        event.setTargetUpstream(ServeEventTrafficSupport.extractTargetUpstream(serveEvent));
        applyTraceContext(event);

        Request request = serveEvent.getRequest();
        event.setProtocol(ServeEventTrafficSupport.detectProtocol(request));
        if (request != null) {
            event.setRequest(buildRequestDetails(request));
        }

        LoggedResponse response = serveEvent.getResponse();
        if (response != null) {
            event.setResponse(buildResponseDetails(response));
        }

        return event;
    }

    private static void applyMatchOutcome(WireMockLogEvent event, ServeEvent serveEvent) {
        StubMapping stubMapping = serveEvent.getStubMapping();
        String stubId = (stubMapping != null && stubMapping.getId() != null)
                ? stubMapping.getId().toString()
                : null;
        String stubName = stubMapping != null ? stubMapping.getName() : null;

        MatchOutcome outcome = MatchOutcome.of(serveEvent.getWasMatched(), stubId, stubName);
        switch (outcome) {
            case MatchOutcome.Matched matched -> {
                event.setMatched(true);
                event.setStubId(matched.stubId());
                event.setStubName(matched.stubName());
            }
            case MatchOutcome.Unmatched unmatched -> {
                event.setMatched(false);
                event.setUnmatchedReason(unmatched.reason());
            }
        }
    }

    private static void applyTraceContext(WireMockLogEvent event) {
        String mdcTraceId = MDC.get("trace_id");
        if (mdcTraceId != null && !mdcTraceId.isBlank()) {
            event.setTraceId(HeaderRedactor.sanitizeMdcValue(mdcTraceId));
        }
        String mdcSpanId = MDC.get("span_id");
        if (mdcSpanId != null && !mdcSpanId.isBlank()) {
            event.setSpanId(HeaderRedactor.sanitizeMdcValue(mdcSpanId));
        }
    }

    private WireMockLogEvent.RequestDetails buildRequestDetails(Request request) {
        WireMockLogEvent.RequestDetails details = new WireMockLogEvent.RequestDetails();
        details.setMethod(request.getMethod().getName());
        details.setUrl(request.getUrl());
        details.setClientIp(ServeEventTrafficSupport.extractClientIpOrRaw(request));
        if (verbose) {
            details.setHeaders(extractRedactedHeaders(request.getHeaders()));
            details.setBody(HeaderRedactor.encodeSafeBody(request.getBody(), request.getBodyAsString()));
        }
        return details;
    }

    private WireMockLogEvent.ResponseDetails buildResponseDetails(LoggedResponse response) {
        WireMockLogEvent.ResponseDetails details = new WireMockLogEvent.ResponseDetails();
        details.setStatus(response.getStatus());
        if (verbose) {
            details.setHeaders(extractRedactedHeaders(response.getHeaders()));
            details.setBody(HeaderRedactor.encodeSafeBody(response.getBody(), response.getBodyAsString()));
        }
        return details;
    }

    private static Map<String, String> extractRedactedHeaders(HttpHeaders httpHeaders) {
        if (httpHeaders == null) {
            return Map.of();
        }
        Map<String, String> raw = new LinkedHashMap<>();
        for (HttpHeader header : httpHeaders.all()) {
            raw.put(header.key(), header.firstValue());
        }
        return HeaderRedactor.redactHeaders(raw);
    }

    public boolean isVerbose() {
        return verbose;
    }
}
