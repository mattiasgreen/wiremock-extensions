package com.github.mattiasgreen.wiremock.ui;

import com.github.mattiasgreen.wiremock.ui.core.ProjectScope;
import com.github.mattiasgreen.wiremock.ui.core.SnapshotSelection;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecycleRules;
import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.matching.RequestPattern;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Canonical domain service managing native priority-tier stub lifecycle operations
 * and deduplicated ServeEvent snapshot conversions.
 */
public class StubLifecycleService {

    public static final int PRIORITY_ACTIVE_STUB = StubLifecycleRules.PRIORITY_ACTIVE_STUB;
    public static final int PRIORITY_ACTIVE_PROXY = StubLifecycleRules.PRIORITY_ACTIVE_PROXY;
    public static final int PRIORITY_OFFLINE_GUARD = StubLifecycleRules.PRIORITY_OFFLINE_GUARD;
    public static final int PRIORITY_PARKED = StubLifecycleRules.PRIORITY_PARKED;

    public record SnapshotCommand(
            SnapshotSelection selection, boolean activate, RecordedStubConverter.SnapshotOptions options) {

        public SnapshotCommand {
            Objects.requireNonNull(selection, "selection must not be null");
            options = options != null ? options : RecordedStubConverter.SnapshotOptions.defaults();
        }

        public static SnapshotCommand forScope(
                ProjectScope scope, boolean activate, RecordedStubConverter.SnapshotOptions options) {
            return new SnapshotCommand(new SnapshotSelection.ByProject(scope), activate, options);
        }

        public static SnapshotCommand forProject(String targetProject, RecordedStubConverter.SnapshotOptions options) {
            return forProject(targetProject, false, options);
        }

        public static SnapshotCommand forProject(
                String targetProject, boolean activate, RecordedStubConverter.SnapshotOptions options) {
            return forScope(ProjectScope.parse(targetProject), activate, options);
        }

        public static SnapshotCommand forRequests(
                Set<String> requestIds,
                String targetProject,
                boolean activate,
                boolean onlyProxied,
                RecordedStubConverter.SnapshotOptions options) {
            Set<String> safeIds = requestIds != null ? requestIds : Set.of();
            return new SnapshotCommand(
                    new SnapshotSelection.ByRequests(safeIds, ProjectScope.parse(targetProject), onlyProxied),
                    activate,
                    options);
        }
    }

    private final Admin admin;

    public StubLifecycleService() {
        this(null);
    }

    public StubLifecycleService(Admin admin) {
        this.admin = admin;
    }

    /**
     * Returns a new service instance bound to the given {@link Admin} seam.
     */
    public StubLifecycleService withAdmin(Admin admin) {
        return new StubLifecycleService(admin);
    }

    /**
     * Returns {@code true} if the stub is parked at priority {@value #PRIORITY_PARKED} or higher.
     */
    public static boolean isParked(StubMapping stub) {
        return stub != null && StubLifecycleRules.isParkedPriority(stub.getPriority());
    }

    /**
     * Returns {@code true} if the stub declares {@code metadata.role = "offline-guard"}.
     */
    public static boolean isOfflineGuard(StubMapping stub) {
        return stub != null
                && stub.getMetadata() != null
                && StubLifecycleRules.isOfflineGuardRole(stub.getMetadata().get("role"));
    }

    /**
     * Returns {@code true} if the stub forwards traffic to an upstream base URL
     * or declares {@code metadata.mode = "proxy"} (e.g. Casual 2PC proxy rules).
     */
    public static boolean isProxyStub(StubMapping stub) {
        if (stub == null) {
            return false;
        }
        if (hasProxyResponse(stub)) {
            return true;
        }
        return stub.getMetadata() != null
                && StubLifecycleRules.isProxyMode(stub.getMetadata().get("mode"));
    }

    private static boolean hasProxyResponse(StubMapping stub) {
        if (stub.getResponse() == null) {
            return false;
        }
        String baseUrl = stub.getResponse().getProxyBaseUrl();
        return stub.getResponse().isProxyResponse() || (baseUrl != null && !baseUrl.isBlank());
    }

    /**
     * Derives the canonical project name from {@code metadata.project} or the URL base path segment.
     */
    public static String getStubProject(StubMapping stub) {
        if (stub == null) {
            return "Ungrouped";
        }
        if (stub.getMetadata() != null && stub.getMetadata().get("project") instanceof String p && !p.isBlank()) {
            return p.trim();
        }
        return StubLifecycleRules.deriveProjectFromUrl(extractStubUrl(stub.getRequest()));
    }

    public List<StubMapping> snapshotRecordings(SnapshotCommand cmd) {
        return snapshotRecordings(requireAdmin(), cmd);
    }

    public List<StubMapping> snapshotRecordings(Admin targetAdmin, SnapshotCommand cmd) {
        Objects.requireNonNull(targetAdmin, "admin must not be null");
        Objects.requireNonNull(cmd, "SnapshotCommand must not be null");

        Set<String> seenSignatures = collectExistingStaticSignatures(targetAdmin);
        List<StubMapping> created = new ArrayList<>();
        int targetPriority = StubLifecycleRules.priorityForActivation(cmd.activate());

        for (ServeEvent event : targetAdmin.getServeEvents().getServeEvents()) {
            Optional<StubMapping> converted = convertMatchingEvent(event, cmd, targetPriority);
            if (converted.isPresent() && seenSignatures.add(buildRequestSignature(converted.get()))) {
                targetAdmin.addStubMapping(converted.get());
                created.add(converted.get());
            }
        }
        return created;
    }

    private static Set<String> collectExistingStaticSignatures(Admin targetAdmin) {
        Set<String> seenSignatures = new HashSet<>();
        for (StubMapping existing : targetAdmin.listAllStubMappings().getMappings()) {
            if (!isProxyStub(existing)) {
                seenSignatures.add(buildRequestSignature(existing));
            }
        }
        return seenSignatures;
    }

    private static Optional<StubMapping> convertMatchingEvent(
            ServeEvent event, SnapshotCommand cmd, int targetPriority) {
        if (event == null || !event.getWasMatched()) {
            return Optional.empty();
        }
        String eventId = event.getId().toString();
        String eventProject = deriveEventProject(event);
        if (!cmd.selection().matchesEvent(eventId, isProxiedEvent(event), eventProject)) {
            return Optional.empty();
        }
        String resolvedProject = cmd.selection().resolveProjectForEvent(eventProject);
        StubMapping converted = RecordedStubConverter.convert(event, resolvedProject, cmd.options());
        if (converted == null) {
            return Optional.empty();
        }
        converted.setPriority(targetPriority);
        return Optional.of(converted);
    }

    public Optional<StubMapping> generateSnapshotTemplate(
            String requestId, String targetProject, RecordedStubConverter.SnapshotOptions options) {
        return generateSnapshotTemplate(requireAdmin(), requestId, ProjectScope.parse(targetProject), options);
    }

    public Optional<StubMapping> generateSnapshotTemplate(
            String requestId, ProjectScope projectScope, RecordedStubConverter.SnapshotOptions options) {
        return generateSnapshotTemplate(requireAdmin(), requestId, projectScope, options);
    }

    public Optional<StubMapping> generateSnapshotTemplate(
            Admin targetAdmin, String requestId, String targetProject, RecordedStubConverter.SnapshotOptions options) {
        return generateSnapshotTemplate(targetAdmin, requestId, ProjectScope.parse(targetProject), options);
    }

    public Optional<StubMapping> generateSnapshotTemplate(
            Admin targetAdmin,
            String requestId,
            ProjectScope projectScope,
            RecordedStubConverter.SnapshotOptions options) {
        Objects.requireNonNull(targetAdmin, "admin must not be null");
        if (requestId == null || requestId.isBlank()) {
            return Optional.empty();
        }
        Optional<ServeEvent> foundEvent = findServeEventById(targetAdmin, requestId);
        if (foundEvent.isEmpty()) {
            return Optional.empty();
        }

        ProjectScope effectiveScope = projectScope != null ? projectScope : new ProjectScope.All();
        String project = effectiveScope.resolveOrDefault(ProjectScope.DEFAULT_RECORDED_PROJECT);
        RecordedStubConverter.SnapshotOptions opts =
                options != null ? options : RecordedStubConverter.SnapshotOptions.defaults();

        StubMapping stub = RecordedStubConverter.convert(foundEvent.get(), project, opts);
        if (stub != null) {
            stub.setPriority(PRIORITY_PARKED);
        }
        return Optional.ofNullable(stub);
    }

    private static Optional<ServeEvent> findServeEventById(Admin targetAdmin, String requestId) {
        for (ServeEvent event : targetAdmin.getServeEvents().getServeEvents()) {
            if (requestId.equals(event.getId().toString())) {
                return Optional.of(event);
            }
        }
        return Optional.empty();
    }

    private Admin requireAdmin() {
        if (this.admin == null) {
            throw new IllegalStateException(
                    "StubLifecycleService was not initialized with an Admin instance. Use withAdmin(admin).");
        }
        return this.admin;
    }

    private static boolean isProxiedEvent(ServeEvent event) {
        if (event == null) {
            return false;
        }
        if (hasProxyResponseDefinition(event)) {
            return true;
        }
        return event.getStubMapping() != null && isProxyStub(event.getStubMapping());
    }

    private static boolean hasProxyResponseDefinition(ServeEvent event) {
        if (event.getResponseDefinition() == null) {
            return false;
        }
        String baseUrl = event.getResponseDefinition().getProxyBaseUrl();
        return event.getResponseDefinition().isProxyResponse() || (baseUrl != null && !baseUrl.isBlank());
    }

    private static String deriveEventProject(ServeEvent event) {
        if (event.getStubMapping() != null) {
            return getStubProject(event.getStubMapping());
        }
        if (event.getRequest() != null) {
            return StubLifecycleRules.deriveProjectFromUrl(event.getRequest().getUrl());
        }
        return "Ungrouped";
    }

    private static String extractStubUrl(RequestPattern req) {
        if (req == null) {
            return "/";
        }
        if (req.getUrl() != null) return req.getUrl();
        if (req.getUrlPath() != null) return req.getUrlPath();
        if (req.getUrlPathTemplate() != null) return req.getUrlPathTemplate();
        if (req.getUrlPattern() != null) return req.getUrlPattern();
        if (req.getUrlPathPattern() != null) return req.getUrlPathPattern();
        return "/";
    }

    private static String buildRequestSignature(StubMapping stub) {
        if (stub == null || stub.getRequest() == null) {
            return "";
        }
        return Json.write(stub.getRequest());
    }
}
