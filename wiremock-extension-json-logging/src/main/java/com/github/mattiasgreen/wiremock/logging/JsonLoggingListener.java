package com.github.mattiasgreen.wiremock.logging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.github.mattiasgreen.wiremock.logging.core.TrafficClassifier;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.LoggedResponse;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Formats every served request/response into a clean, single-line structured JSON log event,
 * with verbose payload formatting and MDC integration.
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
                event.setMdcTags(new HashMap<>(mdcContext));
            }

            try {
                String jsonOutput = OBJECT_MAPPER.writeValueAsString(event);
                String sanitizedJson = jsonOutput.replace('\r', ' ').replace('\n', ' ');
                LOG.info("{}", sanitizedJson);
            } catch (JsonProcessingException e) {
                LOG.error("Failed to serialize WireMockLogEvent to JSON", e);
            }
        } finally {
            MDC.clear();
        }
    }

    private WireMockLogEvent buildLogEvent(ServeEvent serveEvent) {
        WireMockLogEvent event = new WireMockLogEvent();
        if (serveEvent.getTiming() != null) {
            event.setDurationMs(serveEvent.getTiming().getTotalTime());
        }

        boolean matched = serveEvent.getWasMatched();
        event.setMatched(matched);
        populateStubInfo(event, serveEvent.getStubMapping());
        populateTrafficMetadata(event, serveEvent, matched);
        populateMdcTraceContext(event);

        Request request = serveEvent.getRequest();
        event.setProtocol(resolveProtocol(request));
        if (request != null) {
            event.setRequest(buildRequestDetails(request));
        }

        LoggedResponse response = serveEvent.getResponse();
        if (response != null) {
            event.setResponse(buildResponseDetails(response));
        }

        if (!matched) {
            event.setUnmatchedReason("No stub mapping matched the incoming request");
        }
        return event;
    }

    private static void populateStubInfo(WireMockLogEvent event, StubMapping stubMapping) {
        if (stubMapping == null) {
            return;
        }
        if (stubMapping.getId() != null) {
            event.setStubId(stubMapping.getId().toString());
        }
        event.setStubName(stubMapping.getName());
    }

    private static void populateTrafficMetadata(WireMockLogEvent event, ServeEvent serveEvent, boolean matched) {
        ResponseDefinition respDef = serveEvent.getResponseDefinition();
        LoggedResponse response = serveEvent.getResponse();
        StubMapping stubMapping = serveEvent.getStubMapping();
        ResponseDefinition stubResponse = stubMapping != null ? stubMapping.getResponse() : null;

        boolean isFault =
                (respDef != null && respDef.getFault() != null) || (response != null && response.getFault() != null);
        boolean isProxied = (respDef != null && respDef.isProxyResponse())
                || (stubResponse != null && stubResponse.isProxyResponse());
        String targetUpstream = TrafficClassifier.firstNonBlank(
                respDef != null ? respDef.getProxyBaseUrl() : null,
                stubResponse != null ? stubResponse.getProxyBaseUrl() : null);

        event.setTrafficType(TrafficClassifier.resolveTrafficType(isFault, isProxied, matched));
        event.setTargetUpstream(targetUpstream);
    }

    private static void populateMdcTraceContext(WireMockLogEvent event) {
        String mdcTraceId = MDC.get("trace_id");
        if (mdcTraceId != null && !mdcTraceId.isBlank()) {
            event.setTraceId(mdcTraceId);
        }
        String mdcSpanId = MDC.get("span_id");
        if (mdcSpanId != null && !mdcSpanId.isBlank()) {
            event.setSpanId(mdcSpanId);
        }
    }

    private static String resolveProtocol(Request request) {
        if (request == null) {
            return "http";
        }
        String explicitProtocol = firstHeaderValue(request, "X-WireMock-Protocol");
        String contentType = firstHeaderValue(request, "Content-Type");
        return TrafficClassifier.resolveProtocol(
                explicitProtocol,
                request.header("X-Casual-Service").isPresent(),
                request.getUrl(),
                contentType,
                request.header("X-Grpc-Service").isPresent());
    }

    private static String firstHeaderValue(Request request, String name) {
        HttpHeader header = request.header(name);
        return header.isPresent() ? header.firstValue() : null;
    }

    private WireMockLogEvent.RequestDetails buildRequestDetails(Request request) {
        WireMockLogEvent.RequestDetails reqDetails = new WireMockLogEvent.RequestDetails();
        reqDetails.setMethod(request.getMethod().getName());
        reqDetails.setUrl(request.getUrl());
        reqDetails.setClientIp(request.getClientIp());
        if (verbose) {
            reqDetails.setHeaders(extractHeadersMap(request.getHeaders()));
            reqDetails.setBody(request.getBodyAsString());
        }
        return reqDetails;
    }

    private WireMockLogEvent.ResponseDetails buildResponseDetails(LoggedResponse response) {
        WireMockLogEvent.ResponseDetails respDetails = new WireMockLogEvent.ResponseDetails();
        respDetails.setStatus(response.getStatus());
        if (verbose) {
            respDetails.setHeaders(extractHeadersMap(response.getHeaders()));
            respDetails.setBody(response.getBodyAsString());
        }
        return respDetails;
    }

    private Map<String, String> extractHeadersMap(HttpHeaders httpHeaders) {
        if (httpHeaders == null) {
            return Map.of();
        }
        Map<String, String> map = new HashMap<>();
        for (HttpHeader header : httpHeaders.all()) {
            map.put(header.key(), header.firstValue());
        }
        return map;
    }

    public boolean isVerbose() {
        return verbose;
    }
}
