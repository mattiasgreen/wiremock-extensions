package com.github.mattiasgreen.wiremock.netem.core;

import com.github.mattiasgreen.wiremock.netem.model.NetEmPreset;
import com.github.mattiasgreen.wiremock.netem.model.NetEmStreamDirection;
import com.github.mattiasgreen.wiremock.netem.model.NetEmToxicConfig;
import com.github.mattiasgreen.wiremock.netem.model.NetEmToxicType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Pure parser for declarative {@code metadata.netem} stub configurations.
 */
public final class StubNetEmMetadataParser {

    private StubNetEmMetadataParser() {}

    /**
     * Parses preset and explicit toxic definitions from a stub's {@code metadata.netem} map.
     *
     * @param eventId unique serve event identifier used to namespace transient toxic names
     * @param netemMap raw {@code metadata.netem} map
     * @param correlationId optional request correlation identifier used as default stream pattern
     * @return immutable list of parsed {@link NetEmToxicConfig} instances
     * @throws IllegalArgumentException if a preset name, toxic type, or stream direction is invalid
     */
    public static List<NetEmToxicConfig> parseToxics(
            String eventId, Map<?, ?> netemMap, @Nullable String correlationId) {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(netemMap, "netemMap must not be null");

        List<NetEmToxicConfig> toxics = new ArrayList<>();
        appendPresetToxics(eventId, netemMap.get("preset"), correlationId, toxics);
        appendExplicitToxics(eventId, netemMap.get("toxics"), correlationId, toxics);
        return List.copyOf(toxics);
    }

    private static void appendPresetToxics(
            String eventId, @Nullable Object presetObj, @Nullable String correlationId, List<NetEmToxicConfig> target) {
        if (!(presetObj instanceof String presetName)) {
            return;
        }
        for (NetEmToxicConfig presetToxic : NetEmPreset.getPresetToxics(presetName)) {
            String dynamicName = "stub-" + eventId + "-" + presetToxic.getName();
            String pattern = correlationId != null ? correlationId : presetToxic.getPattern();
            target.add(new NetEmToxicConfig(
                    dynamicName,
                    presetToxic.getType(),
                    presetToxic.getStream(),
                    presetToxic.getToxicity(),
                    pattern,
                    presetToxic.getPatternType(),
                    presetToxic.getClientIp(),
                    presetToxic.getAttributes()));
        }
    }

    private static void appendExplicitToxics(
            String eventId, @Nullable Object toxicsObj, @Nullable String correlationId, List<NetEmToxicConfig> target) {
        if (!(toxicsObj instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> toxicMap) {
                target.add(parseToxicConfig(eventId, toxicMap, correlationId));
            }
        }
    }

    private static NetEmToxicConfig parseToxicConfig(
            String eventId, Map<?, ?> map, @Nullable String defaultCorrelationId) {
        String baseName = stringOrDefault(map.get("name"), "toxic");
        String uniqueName = "stub-" + eventId + "-" + baseName;
        NetEmToxicType type = NetEmToxicType.fromString(stringOrDefault(map.get("type"), "latency"));
        NetEmStreamDirection stream = NetEmStreamDirection.fromString(stringOrDefault(map.get("stream"), "downstream"));
        double toxicity = map.get("toxicity") instanceof Number n ? n.doubleValue() : 1.0;
        String pattern = resolvePattern(map, defaultCorrelationId);
        String patternType = stringOrDefault(map.get("patternType"), "ASCII");
        String clientIp = nonBlankStringOrNull(map.get("clientIp"));
        Map<String, Object> attributes = extractAttributes(map.get("attributes"));

        return new NetEmToxicConfig(uniqueName, type, stream, toxicity, pattern, patternType, clientIp, attributes);
    }

    private static @Nullable String resolvePattern(Map<?, ?> map, @Nullable String defaultCorrelationId) {
        String pattern = nonBlankStringOrNull(map.get("pattern"));
        if (pattern != null) {
            return pattern;
        }
        String correlation = nonBlankStringOrNull(map.get("correlationId"));
        if (correlation != null) {
            return correlation;
        }
        return nonBlankStringOrNull(defaultCorrelationId);
    }

    private static Map<String, Object> extractAttributes(@Nullable Object rawAttributes) {
        if (!(rawAttributes instanceof Map<?, ?> attrMap) || attrMap.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>(attrMap.size());
        for (Map.Entry<?, ?> entry : attrMap.entrySet()) {
            if (entry.getKey() instanceof String key && entry.getValue() != null) {
                result.put(key, entry.getValue());
            }
        }
        return result;
    }

    private static String stringOrDefault(@Nullable Object value, String defaultValue) {
        return value instanceof String s && !s.isBlank() ? s : defaultValue;
    }

    private static @Nullable String nonBlankStringOrNull(@Nullable Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }
}
