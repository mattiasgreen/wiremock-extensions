package com.github.mattiasgreen.wiremock.common.traffic;

/**
 * Bounded traffic classification categories shared across OTel metrics, JSON logging, and UI.
 */
public enum TrafficType {
    STUBBED("stubbed"),
    PROXIED("proxied"),
    UNMATCHED("unmatched"),
    FAULT("fault");

    private final String wireLabel;

    TrafficType(String wireLabel) {
        this.wireLabel = wireLabel;
    }

    /**
     * Returns the canonical lowercase wire/telemetry label for this traffic type.
     *
     * @return lowercase traffic type label
     */
    public String wireLabel() {
        return wireLabel;
    }
}
