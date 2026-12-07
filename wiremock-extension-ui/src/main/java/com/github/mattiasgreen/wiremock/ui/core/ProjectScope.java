package com.github.mattiasgreen.wiremock.ui.core;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Sealed ADT representing a project filter/target scope for stub lifecycle operations.
 *
 * <p>Replaces magic sentinel strings ({@code ""}, {@code "*"}, {@code "_all"}, {@code "all"},
 * {@code "default"}) with an explicit sum type.
 */
public sealed interface ProjectScope permits ProjectScope.All, ProjectScope.Named {

    String DEFAULT_RECORDED_PROJECT = "Recorded Traffic";
    String ALL_WIRE_TOKEN = "_all";

    /** Matches all projects without filtering; preserves each event's derived project name. */
    record All() implements ProjectScope {}

    /** Targets a single non-blank project name. */
    record Named(String project) implements ProjectScope {
        public Named {
            Objects.requireNonNull(project, "project must not be null");
            project = project.trim();
            if (project.isEmpty()) {
                throw new IllegalArgumentException("project must not be blank");
            }
        }
    }

    /**
     * Parses a raw project identifier into {@link All} (for {@code null}, blank, {@code "*"},
     * {@code "_all"}, {@code "all"}, or {@code "default"}) or {@link Named}.
     */
    static ProjectScope parse(@Nullable String raw) {
        if (raw == null) {
            return new All();
        }
        String trimmed = raw.trim();
        if (isAllSentinel(trimmed)) {
            return new All();
        }
        return new Named(trimmed);
    }

    private static boolean isAllSentinel(String trimmed) {
        return trimmed.isEmpty()
                || "*".equals(trimmed)
                || "_all".equalsIgnoreCase(trimmed)
                || "all".equalsIgnoreCase(trimmed)
                || "default".equalsIgnoreCase(trimmed);
    }

    /** Returns {@code true} if this scope includes {@code eventProject}. */
    default boolean matches(String eventProject) {
        return switch (this) {
            case All ignored -> true;
            case Named named -> named.project().equals(eventProject);
        };
    }

    /** Returns the effective project tag for a recorded event under this scope. */
    default String resolveForEvent(String eventProject) {
        return switch (this) {
            case All ignored -> eventProject;
            case Named named -> named.project();
        };
    }

    /** Returns the named project or {@code fallback} when this scope is {@link All}. */
    default String resolveOrDefault(String fallback) {
        return switch (this) {
            case All ignored -> fallback;
            case Named named -> named.project();
        };
    }

    /** Returns the Admin API wire label ({@code "_all"} or the named project). */
    default String wireLabel() {
        return switch (this) {
            case All ignored -> ALL_WIRE_TOKEN;
            case Named named -> named.project();
        };
    }
}
