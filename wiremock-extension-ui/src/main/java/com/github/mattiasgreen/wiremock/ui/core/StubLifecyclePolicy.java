package com.github.mattiasgreen.wiremock.ui.core;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Pure domain rules for stub lifecycle actions, project mode switching,
 * and recorded-traffic snapshot naming/filtering.
 */
public final class StubLifecyclePolicy {

    public static final String UNGROUPED_PROJECT = "Ungrouped";
    public static final String RECORDED_TRAFFIC_PROJECT = "Recorded Traffic";

    private static final Set<String> EXCLUDED_RECORDED_HEADERS = Set.of(
            "transfer-encoding",
            "content-length",
            "content-encoding",
            "connection",
            "matched-stub-id",
            "matched-stub-name");

    private StubLifecyclePolicy() {}

    public enum BulkAction {
        DISABLE,
        ENABLE,
        DELETE
    }

    public enum ProjectMode {
        STUBS("stubs"),
        PROXY("proxy");

        private final String wireValue;

        ProjectMode(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }
    }

    public static Optional<BulkAction> parseBulkAction(String rawAction) {
        if (rawAction == null || rawAction.isBlank()) {
            return Optional.empty();
        }
        return switch (rawAction.trim().toLowerCase(Locale.ROOT)) {
            case "disable" -> Optional.of(BulkAction.DISABLE);
            case "enable" -> Optional.of(BulkAction.ENABLE);
            case "delete" -> Optional.of(BulkAction.DELETE);
            default -> Optional.empty();
        };
    }

    public static Optional<ProjectMode> parseProjectMode(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) {
            return Optional.of(ProjectMode.STUBS);
        }
        return switch (rawMode.trim().toLowerCase(Locale.ROOT)) {
            case "stubs" -> Optional.of(ProjectMode.STUBS);
            case "proxy" -> Optional.of(ProjectMode.PROXY);
            default -> Optional.empty();
        };
    }

    public static boolean isAllProjects(String project) {
        return project == null || project.isBlank() || "*".equals(project) || "_all".equalsIgnoreCase(project);
    }

    public static boolean matchesProject(String targetProject, String stubProject) {
        return isAllProjects(targetProject) || targetProject.equalsIgnoreCase(stubProject);
    }

    public static String normalizeStubProject(String project) {
        return (project != null && !project.isBlank()) ? project : UNGROUPED_PROJECT;
    }

    public static String resolveSnapshotProject(String rawProject) {
        return isAllProjects(rawProject) ? RECORDED_TRAFFIC_PROJECT : rawProject;
    }

    public static String resolveAssignedProject(String matchedStubProject, String fallbackProject) {
        if (matchedStubProject != null
                && !matchedStubProject.isBlank()
                && !UNGROUPED_PROJECT.equals(matchedStubProject)) {
            return matchedStubProject;
        }
        if (fallbackProject != null && !fallbackProject.isBlank()) {
            return fallbackProject;
        }
        return RECORDED_TRAFFIC_PROJECT;
    }

    public static boolean shouldDisableActiveStub(ProjectMode mode, boolean isProxyStub) {
        return mode == ProjectMode.STUBS ? isProxyStub : !isProxyStub;
    }

    public static boolean shouldEnableDisabledStub(ProjectMode mode, boolean isProxyStub) {
        return mode == ProjectMode.STUBS ? !isProxyStub : isProxyStub;
    }

    public static boolean isExcludedRecordedHeader(String headerName) {
        return headerName == null || EXCLUDED_RECORDED_HEADERS.contains(headerName.toLowerCase(Locale.ROOT));
    }

    public static String recordingSignature(String method, String url, int status) {
        return method + ":" + url + ":" + status;
    }

    public static boolean isCasualUrl(String url) {
        return url != null && url.startsWith(JournalQuery.CASUAL_URL_PREFIX);
    }

    public static String formatRecordedStubName(String method, String url, int status, String casualErrorState) {
        if (isCasualUrl(url)) {
            String err = (casualErrorState != null && !casualErrorState.isBlank())
                    ? casualErrorState
                    : (status >= 200 && status < 300 ? "OK" : "TPESVCFAIL");
            return String.format(Locale.ROOT, "[RECORDED CASUAL %s] %s", err, url);
        }
        return String.format(Locale.ROOT, "[RECORDED %s %d] %s", method, status, url);
    }
}
