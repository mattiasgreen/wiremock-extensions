package com.github.mattiasgreen.wiremock.ui.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Immutable build and runtime provenance value object (Pure Functional Core).
 * Zero I/O, zero subprocesses, zero ambient clocks.
 */
public record BuildProvenance(
        String version, String commit, String branch, String buildTimestamp, String javaVersion, String osName) {

    public static final String UNKNOWN = "unknown";

    public BuildProvenance {
        version = normalize(version);
        commit = normalize(commit);
        branch = normalize(branch);
        buildTimestamp = normalize(buildTimestamp);
        javaVersion = normalize(javaVersion);
        osName = normalize(osName);
    }

    public static BuildProvenance fromProperties(Properties props, String javaVersion, String osName) {
        if (props == null) {
            return new BuildProvenance(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN, javaVersion, osName);
        }
        return new BuildProvenance(
                props.getProperty("version", UNKNOWN),
                props.getProperty("commit", UNKNOWN),
                props.getProperty("branch", UNKNOWN),
                props.getProperty("buildTimestamp", UNKNOWN),
                javaVersion,
                osName);
    }

    public Map<String, String> toMap() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("version", version);
        map.put("commit", commit);
        map.put("branch", branch);
        map.put("buildTimestamp", buildTimestamp);
        map.put("javaVersion", javaVersion);
        map.put("osName", osName);
        return Map.copyOf(map);
    }

    public String displayBadge() {
        return UNKNOWN.equals(commit) ? "v" + version : "v" + version + " · " + commit;
    }

    private static String normalize(String value) {
        return (value == null || value.isBlank()) ? UNKNOWN : value.trim();
    }
}
