package com.github.mattiasgreen.wiremock.netem.model;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public final class NetEmPreset {

    public enum NetEmPresetKind {
        MOBILE_3G,
        FLAKY_WIFI,
        BLACK_HOLE,
        CHAOS_MONKEY
    }

    private static final Map<NetEmPresetKind, List<NetEmToxicConfig>> PRESET_TOXICS = buildPresetToxics();

    private static final Map<String, NetEmPresetKind> ALIASES = Map.ofEntries(
            Map.entry("3G_MOBILE", NetEmPresetKind.MOBILE_3G),
            Map.entry("MOBILE_3G", NetEmPresetKind.MOBILE_3G),
            Map.entry("3G", NetEmPresetKind.MOBILE_3G),
            Map.entry("FLAKY_WIFI", NetEmPresetKind.FLAKY_WIFI),
            Map.entry("WIFI", NetEmPresetKind.FLAKY_WIFI),
            Map.entry("BLACK_HOLE", NetEmPresetKind.BLACK_HOLE),
            Map.entry("TIMEOUT", NetEmPresetKind.BLACK_HOLE),
            Map.entry("CHAOS_MONKEY", NetEmPresetKind.CHAOS_MONKEY),
            Map.entry("CHAOS", NetEmPresetKind.CHAOS_MONKEY));

    private NetEmPreset() {}

    public static List<NetEmToxicConfig> getPresetToxics(@Nullable String presetName) {
        if (presetName == null) {
            return List.of();
        }
        String normalized = presetName.trim().toUpperCase(Locale.ROOT);
        NetEmPresetKind kind = ALIASES.get(normalized);
        if (kind == null) {
            throw new IllegalArgumentException("Unknown preset: " + presetName);
        }
        List<NetEmToxicConfig> toxics = PRESET_TOXICS.get(kind);
        return toxics != null ? toxics : List.of();
    }

    private static Map<NetEmPresetKind, List<NetEmToxicConfig>> buildPresetToxics() {
        Map<NetEmPresetKind, List<NetEmToxicConfig>> map = new EnumMap<>(NetEmPresetKind.class);
        map.put(
                NetEmPresetKind.MOBILE_3G,
                List.of(
                        NetEmToxicConfig.builder("mobile-latency", NetEmToxicType.LATENCY).stream(
                                        NetEmStreamDirection.DOWNSTREAM)
                                .attribute("latency", 250L)
                                .attribute("jitter", 50L)
                                .build(),
                        NetEmToxicConfig.builder("mobile-bandwidth", NetEmToxicType.BANDWIDTH).stream(
                                        NetEmStreamDirection.DOWNSTREAM)
                                .attribute("rate", 64L) // 64 KB/s
                                .build()));
        map.put(
                NetEmPresetKind.FLAKY_WIFI,
                List.of(
                        NetEmToxicConfig.builder("flaky-latency", NetEmToxicType.LATENCY).stream(
                                        NetEmStreamDirection.DOWNSTREAM)
                                .attribute("latency", 100L)
                                .attribute("jitter", 40L)
                                .build(),
                        NetEmToxicConfig.builder("flaky-resets", NetEmToxicType.RESET_PEER).stream(
                                        NetEmStreamDirection.DOWNSTREAM)
                                .toxicity(0.2) // 20% drops
                                .build()));
        map.put(
                NetEmPresetKind.BLACK_HOLE,
                List.of(NetEmToxicConfig.builder("blackhole-timeout", NetEmToxicType.TIMEOUT).stream(
                                NetEmStreamDirection.DOWNSTREAM)
                        .attribute("timeout", 30000L)
                        .build()));
        map.put(
                NetEmPresetKind.CHAOS_MONKEY,
                List.of(
                        NetEmToxicConfig.builder("chaos-latency", NetEmToxicType.LATENCY).stream(
                                        NetEmStreamDirection.BOTH)
                                .attribute("latency", 150L)
                                .attribute("jitter", 75L)
                                .build(),
                        NetEmToxicConfig.builder("chaos-slicer", NetEmToxicType.SLICER).stream(
                                        NetEmStreamDirection.DOWNSTREAM)
                                .attribute("average_size", 64)
                                .attribute("delay", 10L)
                                .build(),
                        NetEmToxicConfig.builder("chaos-resets", NetEmToxicType.RESET_PEER).stream(
                                        NetEmStreamDirection.DOWNSTREAM)
                                .toxicity(0.1)
                                .build()));
        return Map.copyOf(map);
    }
}
