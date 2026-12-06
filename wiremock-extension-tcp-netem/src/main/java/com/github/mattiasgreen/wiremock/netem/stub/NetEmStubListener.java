package com.github.mattiasgreen.wiremock.netem.stub;

import com.github.mattiasgreen.wiremock.netem.engine.TcpNetEmProxy;
import com.github.mattiasgreen.wiremock.netem.engine.TcpNetEmRegistry;
import com.github.mattiasgreen.wiremock.netem.model.NetEmPreset;
import com.github.mattiasgreen.wiremock.netem.model.NetEmStreamDirection;
import com.github.mattiasgreen.wiremock.netem.model.NetEmToxicConfig;
import com.github.mattiasgreen.wiremock.netem.model.NetEmToxicType;
import com.github.tomakehurst.wiremock.common.Metadata;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * ensuring zero blast radius to concurrent test sessions, and automatically cleaned up in {@link #afterComplete}.
 */
public class NetEmStubListener implements ServeEventListener {

    public static final String EXTENSION_NAME = "netem-stub-listener";
    private static final String CORRELATION_HEADER = "X-Correlation-Id";

    // Maps serveEvent ID to list of added toxic names for auto-cleanup
    private final ConcurrentMap<String, List<String>> activeStubToxics = new ConcurrentHashMap<>();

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
        Map<?, ?> netemMap = extractNetemMap(serveEvent);
        if (netemMap == null) {
            return;
        }

        String correlationId = extractCorrelationId(serveEvent);
        List<NetEmToxicConfig> toxicsToApply = collectToxics(serveEvent.getId(), netemMap, correlationId);
        if (toxicsToApply.isEmpty()) {
            return;
        }

        List<String> addedNames = applyToxicsToAllProxies(toxicsToApply);
        String eventKey = serveEvent.getId().toString();
        activeStubToxics.put(eventKey, addedNames);

        // Schedule guaranteed TTL cleanup in case Jetty aborts or fails to call afterComplete
        // (e.g. during reset_peer or client disconnections where the servlet lifecycle aborts)
        scheduleToxicCleanup("netem-stub-ttl-" + serveEvent.getId(), 1500, eventKey, addedNames);
    }

    @Override
    public void afterComplete(ServeEvent serveEvent, Parameters parameters) {
        if (serveEvent == null) {
            return;
        }
        List<String> addedNames = activeStubToxics.remove(serveEvent.getId().toString());
        if (addedNames != null && !addedNames.isEmpty()) {
            scheduleToxicCleanup("netem-stub-cleanup-" + serveEvent.getId(), 1000, null, addedNames);
        }
    }

    private static Map<?, ?> extractNetemMap(ServeEvent serveEvent) {
        if (serveEvent == null) {
            return null;
        }
        StubMapping stubMapping = serveEvent.getStubMapping();
        if (stubMapping == null || stubMapping.getMetadata() == null) {
            return null;
        }
        Metadata metadata = stubMapping.getMetadata();
        return metadata.get("netem") instanceof Map<?, ?> netemMap ? netemMap : null;
    }

    private static String extractCorrelationId(ServeEvent serveEvent) {
        if (serveEvent.getRequest() != null && serveEvent.getRequest().containsHeader(CORRELATION_HEADER)) {
            return serveEvent.getRequest().getHeader(CORRELATION_HEADER);
        }
        return null;
    }

    private List<NetEmToxicConfig> collectToxics(Object eventId, Map<?, ?> netemMap, String correlationId) {
        List<NetEmToxicConfig> toxics = new ArrayList<>();
        collectPresetToxics(eventId, netemMap.get("preset"), correlationId, toxics);
        collectExplicitToxics(eventId, netemMap.get("toxics"), correlationId, toxics);
        return toxics;
    }

    private static void collectPresetToxics(
            Object eventId, Object presetObj, String correlationId, List<NetEmToxicConfig> target) {
        if (!(presetObj instanceof String presetName)) {
            return;
        }
        for (NetEmToxicConfig preset : NetEmPreset.getPresetToxics(presetName)) {
            String dynamicName = "stub-" + eventId + "-" + preset.getName();
            String pattern = correlationId != null ? correlationId : preset.getPattern();
            target.add(new NetEmToxicConfig(
                    dynamicName,
                    preset.getType(),
                    preset.getStream(),
                    preset.getToxicity(),
                    pattern,
                    preset.getPatternType(),
                    preset.getClientIp(),
                    preset.getAttributes()));
        }
    }

    private void collectExplicitToxics(
            Object eventId, Object toxicsObj, String correlationId, List<NetEmToxicConfig> target) {
        if (!(toxicsObj instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> tMap) {
                target.add(parseToxicConfig(eventId, tMap, correlationId));
            }
        }
    }

    private static List<String> applyToxicsToAllProxies(List<NetEmToxicConfig> toxicsToApply) {
        List<String> addedNames = new ArrayList<>();
        for (TcpNetEmProxy proxy : TcpNetEmRegistry.getInstance().list()) {
            for (NetEmToxicConfig toxic : toxicsToApply) {
                proxy.addToxic(toxic);
                addedNames.add(toxic.getName());
            }
        }
        return addedNames;
    }

    private void scheduleToxicCleanup(String threadName, long delayMs, String eventKey, List<String> addedNames) {
        Thread.ofVirtual().name(threadName).start(() -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (eventKey != null) {
                activeStubToxics.remove(eventKey);
            }
            removeToxicsFromAllProxies(addedNames);
        });
    }

    private static void removeToxicsFromAllProxies(List<String> toxicNames) {
        for (TcpNetEmProxy proxy : TcpNetEmRegistry.getInstance().list()) {
            for (String name : toxicNames) {
                proxy.removeToxic(name);
            }
        }
    }

    private NetEmToxicConfig parseToxicConfig(Object eventId, Map<?, ?> map, String defaultCorrelationId) {
        String baseName = stringOrDefault(map.get("name"), "toxic");
        String uniqueName = "stub-" + eventId + "-" + baseName;
        NetEmToxicType type = parseToxicType(map.get("type"));
        NetEmStreamDirection stream = parseStreamDirection(map.get("stream"));
        double toxicity = map.get("toxicity") instanceof Number n ? n.doubleValue() : 1.0;
        String pattern = resolvePattern(map, defaultCorrelationId);
        String patternType = stringOrDefault(map.get("patternType"), "ASCII");
        String clientIp = map.get("clientIp") instanceof String cip ? cip : null;
        Map<String, Object> attributes = extractAttributes(map.get("attributes"));

        return new NetEmToxicConfig(uniqueName, type, stream, toxicity, pattern, patternType, clientIp, attributes);
    }

    private static String stringOrDefault(Object value, String defaultValue) {
        return value instanceof String s ? s : defaultValue;
    }

    private static NetEmToxicType parseToxicType(Object rawType) {
        try {
            return NetEmToxicType.fromString(stringOrDefault(rawType, "latency"));
        } catch (IllegalArgumentException e) {
            return NetEmToxicType.LATENCY;
        }
    }

    private static NetEmStreamDirection parseStreamDirection(Object rawStream) {
        try {
            return NetEmStreamDirection.fromString(stringOrDefault(rawStream, "downstream"));
        } catch (IllegalArgumentException e) {
            return NetEmStreamDirection.DOWNSTREAM;
        }
    }

    private static String resolvePattern(Map<?, ?> map, String defaultCorrelationId) {
        if (map.get("pattern") instanceof String p && !p.isBlank()) {
            return p;
        }
        if (map.get("correlationId") instanceof String c && !c.isBlank()) {
            return c;
        }
        return defaultCorrelationId != null && !defaultCorrelationId.isBlank() ? defaultCorrelationId : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractAttributes(Object rawAttributes) {
        return rawAttributes instanceof Map<?, ?> attrMap ? (Map<String, Object>) attrMap : Map.of();
    }
}
