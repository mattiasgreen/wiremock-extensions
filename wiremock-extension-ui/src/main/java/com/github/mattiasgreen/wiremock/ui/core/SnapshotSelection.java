package com.github.mattiasgreen.wiremock.ui.core;

import java.util.Objects;
import java.util.Set;

/**
 * Sealed ADT representing how serve events are selected for snapshot conversion.
 *
 * <p>Eliminates illegal product states from flat {@code (requestIds, allProjects, filterByProject,
 * onlyProxied)} boolean/nullable flags.
 */
public sealed interface SnapshotSelection permits SnapshotSelection.ByProject, SnapshotSelection.ByRequests {

    /** Snapshots all proxied traffic matching {@link ProjectScope}. */
    record ByProject(ProjectScope scope) implements SnapshotSelection {
        public ByProject {
            Objects.requireNonNull(scope, "scope must not be null");
        }
    }

    /** Snapshots an explicit set of request IDs with an optional project override and proxy filter. */
    record ByRequests(Set<String> requestIds, ProjectScope projectOverride, boolean onlyProxied)
            implements SnapshotSelection {
        public ByRequests {
            Objects.requireNonNull(requestIds, "requestIds must not be null");
            Objects.requireNonNull(projectOverride, "projectOverride must not be null");
            requestIds = Set.copyOf(requestIds);
        }
    }

    /** Returns {@code true} if an event with the given attributes matches this selection. */
    default boolean matchesEvent(String eventId, boolean proxied, String eventProject) {
        return switch (this) {
            case ByProject byProject -> proxied && byProject.scope().matches(eventProject);
            case ByRequests byRequests -> (!byRequests.onlyProxied() || proxied)
                    && byRequests.requestIds().contains(eventId);
        };
    }

    /** Returns the target project metadata value for a matched event. */
    default String resolveProjectForEvent(String eventProject) {
        return switch (this) {
            case ByProject byProject -> byProject.scope().resolveForEvent(eventProject);
            case ByRequests byRequests -> byRequests
                    .projectOverride()
                    .resolveOrDefault(ProjectScope.DEFAULT_RECORDED_PROJECT);
        };
    }

    /** Returns the Admin API response project label for this selection. */
    default String responseProjectLabel() {
        return switch (this) {
            case ByProject byProject -> byProject.scope().wireLabel();
            case ByRequests byRequests -> byRequests
                    .projectOverride()
                    .resolveOrDefault(ProjectScope.DEFAULT_RECORDED_PROJECT);
        };
    }
}
