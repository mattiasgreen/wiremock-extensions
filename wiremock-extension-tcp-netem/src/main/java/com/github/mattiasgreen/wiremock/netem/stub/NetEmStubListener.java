package com.github.mattiasgreen.wiremock.netem.stub;

import com.github.mattiasgreen.wiremock.netem.core.StubNetEmMetadataParser;
import com.github.mattiasgreen.wiremock.netem.engine.NetEmEngine;
import com.github.mattiasgreen.wiremock.netem.model.NetEmToxicConfig;
import com.github.tomakehurst.wiremock.common.Metadata;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * WireMock {@link ServeEventListener} that dynamically applies NetEm impairments
 * declared in stub mapping metadata ({@code metadata.netem}).
 *
 * <p>Supports:
 * <ul>
 *   <li>{@code metadata.netem.preset}: String name of a preset (e.g. {@code "MOBILE_3G"}, {@code "FLAKY_WIFI"})</li>
 *   <li>{@code metadata.netem.toxics}: List of custom toxic definitions</li>
 * </ul>
 * Impairments are scoped to the incoming request's {@code X-Correlation-Id} (if present),
 * ensuring zero blast radius to concurrent test sessions, and automatically cleaned up via {@link NetEmEngine.ToxicLease}.
 */
public class NetEmStubListener implements ServeEventListener {

    public static final String EXTENSION_NAME = "netem-stub-listener";
    private static final String CORRELATION_HEADER = "X-Correlation-Id";
    private static final Duration DEFAULT_TTL = Duration.ofMillis(2500);

    private final NetEmEngine engine;
    private final ConcurrentMap<String, NetEmEngine.ToxicLease> activeStubLeases = new ConcurrentHashMap<>();

    public NetEmStubListener() {
        this(NetEmEngine.getDefault());
    }

    public NetEmStubListener(NetEmEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
    }

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public boolean applyGlobally() {
        return true;
    }

    @Override
    public void beforeResponseSent(ServeEvent serveEvent, Parameters parameters) {
        Map<?, ?> netemMap = extractNetEmMetadata(serveEvent);
        if (netemMap == null) {
            return;
        }

        String correlationId = extractCorrelationId(serveEvent);
        String eventId = serveEvent.getId().toString();
        List<NetEmToxicConfig> toxicsToApply = StubNetEmMetadataParser.parseToxics(eventId, netemMap, correlationId);
        if (toxicsToApply.isEmpty()) {
            return;
        }

        NetEmEngine.ToxicLease lease = engine.applyTransientToxics(correlationId, toxicsToApply, DEFAULT_TTL);
        NetEmEngine.ToxicLease previous = activeStubLeases.put(eventId, lease);
        if (previous != null) {
            previous.close();
        }
    }

    @Override
    public void afterComplete(ServeEvent serveEvent, Parameters parameters) {
        if (serveEvent == null) {
            return;
        }

        NetEmEngine.ToxicLease lease =
                activeStubLeases.remove(serveEvent.getId().toString());
        if (lease != null) {
            lease.scheduleClose(Duration.ofMillis(1000));
        }
    }

    private static Map<?, ?> extractNetEmMetadata(ServeEvent serveEvent) {
        if (serveEvent == null) {
            return null;
        }
        StubMapping stubMapping = serveEvent.getStubMapping();
        if (stubMapping == null || stubMapping.getMetadata() == null) {
            return null;
        }
        Metadata metadata = stubMapping.getMetadata();
        Object netemObj = metadata.get("netem");
        return netemObj instanceof Map<?, ?> netemMap ? netemMap : null;
    }

    private static String extractCorrelationId(ServeEvent serveEvent) {
        if (serveEvent.getRequest() != null && serveEvent.getRequest().containsHeader(CORRELATION_HEADER)) {
            return serveEvent.getRequest().getHeader(CORRELATION_HEADER);
        }
        return null;
    }
}
