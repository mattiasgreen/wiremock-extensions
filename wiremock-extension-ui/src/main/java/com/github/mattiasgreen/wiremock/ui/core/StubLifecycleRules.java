package com.github.mattiasgreen.wiremock.ui.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Pure domain rules for stub priority tiers, project derivation, and recorded stub conversion.
 */
public final class StubLifecycleRules {

    public static final int PRIORITY_ACTIVE_STUB = 5;
    public static final int PRIORITY_ACTIVE_PROXY = 10;
    public static final int PRIORITY_OFFLINE_GUARD = 50;
    public static final int PRIORITY_PARKED = 100;

    private static final Pattern VERSION_SEGMENT_PATTERN = Pattern.compile("(?i)^v\\d+$");
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    private static final Set<String> EXCLUDED_RESPONSE_HEADERS = Set.of(
            "transfer-encoding",
            "content-length",
            "content-encoding",
            "connection",
            "matched-stub-id",
            "matched-stub-name");

    private StubLifecycleRules() {}

    public static boolean isParkedPriority(@Nullable Integer priority) {
        return priority != null && priority >= PRIORITY_PARKED;
    }

    public static int priorityForActivation(boolean activate) {
        return activate ? PRIORITY_ACTIVE_STUB : PRIORITY_PARKED;
    }

    public static String statusLabel(boolean activate) {
        return activate ? "active" : "disabled";
    }

    public static boolean isOfflineGuardRole(@Nullable Object roleObj) {
        return roleObj instanceof String role
                && "offline-guard".equals(role.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean isProxyMode(@Nullable Object modeObj) {
        return modeObj instanceof String mode && "proxy".equals(mode.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Derives the canonical project bucket name from a URL path.
     */
    public static String deriveProjectFromUrl(@Nullable String url) {
        if (url == null || url.isBlank() || "/".equals(url)) {
            return "api-Root";
        }
        String clean = stripSchemeAndQuery(url);
        List<String> parts = nonBlankSegments(clean);
        if (parts.isEmpty()) {
            return "api-Root";
        }
        return "api-" + selectProjectSegment(parts).toLowerCase(Locale.ROOT);
    }

    private static String stripSchemeAndQuery(String url) {
        String clean = url.replaceFirst("^https?://[^/]+", "");
        int qIdx = clean.indexOf('?');
        return qIdx >= 0 ? clean.substring(0, qIdx) : clean;
    }

    private static List<String> nonBlankSegments(String path) {
        String[] rawParts = path.split("/");
        List<String> parts = new ArrayList<>();
        for (String p : rawParts) {
            if (!p.isBlank()) {
                parts.add(p);
            }
        }
        return parts;
    }

    private static String selectProjectSegment(List<String> parts) {
        if (!"api".equalsIgnoreCase(parts.get(0)) || parts.size() <= 1) {
            return parts.get(0);
        }
        if (VERSION_SEGMENT_PATTERN.matcher(parts.get(1)).matches() && parts.size() > 2) {
            return parts.get(2);
        }
        return parts.get(1);
    }

    /**
     * Checks whether a JSON leaf path or key is excluded by any rule in {@code rules}.
     */
    public static boolean isExcludedJsonPath(Set<String> rules, String fullPath, String key) {
        for (String rule : rules) {
            if (rule != null && !rule.isBlank() && matchesExclusionRule(rule.trim(), fullPath, key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesExclusionRule(String trimmedRule, String fullPath, String key) {
        if (!trimmedRule.startsWith("$")) {
            return trimmedRule.equalsIgnoreCase(key);
        }
        if (trimmedRule.equalsIgnoreCase(fullPath)) {
            return true;
        }
        if (trimmedRule.endsWith(".*")) {
            String prefix = trimmedRule.substring(0, trimmedRule.length() - 2);
            return fullPath.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT));
        }
        return false;
    }

    public static boolean isExcludedResponseHeader(@Nullable String headerName) {
        return headerName == null || EXCLUDED_RESPONSE_HEADERS.contains(headerName.toLowerCase(Locale.ROOT));
    }

    public static String childJsonPath(String parentPath, String propKey) {
        return IDENTIFIER_PATTERN.matcher(propKey).matches()
                ? parentPath + "." + propKey
                : parentPath + "['" + propKey + "']";
    }

    public static String buildRecordedStubName(
            boolean isCasual, String casualErrorState, String method, int status, String url) {
        if (isCasual) {
            return String.format(Locale.ROOT, "[RECORDED CASUAL %s] %s", casualErrorState, url);
        }
        return String.format(Locale.ROOT, "[RECORDED %s %d] %s", method, status, url);
    }
}
