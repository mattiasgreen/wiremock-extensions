package com.github.mattiasgreen.wiremock.common.traffic;

import java.util.Locale;
import java.util.Objects;

/**
 * Bounded enumeration of recognized traffic protocols across WireMock extensions.
 *
 * <p>Bounding protocol identifiers to a closed enum prevents unbounded metric cardinality and
 * header-spoofing attacks from arbitrary caller-supplied headers.
 */
public enum TrafficProtocol {
    HTTP("http"),
    CASUAL("casual"),
    KAFKA("kafka"),
    AMQP("amqp"),
    IBMMQ("ibmmq"),
    IN_MEMORY("in-memory"),
    ASYNC("async"),
    GRPC("grpc"),
    UNKNOWN("unknown");

    private final String wireLabel;

    TrafficProtocol(String wireLabel) {
        this.wireLabel = wireLabel;
    }

    /**
     * Returns the canonical lowercase wire/telemetry label for this protocol.
     *
     * @return lowercase wire label (e.g. {@code "http"}, {@code "in-memory"}, {@code "unknown"})
     */
    public String wireLabel() {
        return wireLabel;
    }

    /**
     * Parses a raw protocol token into a bounded {@link TrafficProtocol}.
     *
     * <p>Unrecognized or blank values map to {@link #UNKNOWN}.
     *
     * @param raw raw protocol string
     * @return recognized {@link TrafficProtocol}, or {@link #UNKNOWN}
     */
    public static TrafficProtocol parse(String raw) {
        Objects.requireNonNull(raw, "raw must not be null");
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "http" -> HTTP;
            case "casual" -> CASUAL;
            case "kafka" -> KAFKA;
            case "amqp" -> AMQP;
            case "ibmmq" -> IBMMQ;
            case "in-memory", "in_memory", "inmemory" -> IN_MEMORY;
            case "async" -> ASYNC;
            case "grpc" -> GRPC;
            default -> UNKNOWN;
        };
    }
}
