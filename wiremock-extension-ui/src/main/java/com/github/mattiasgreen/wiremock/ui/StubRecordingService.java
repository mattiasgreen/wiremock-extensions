package com.github.mattiasgreen.wiremock.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecyclePolicy;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecyclePolicy.ProjectMode;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.common.Gzip;
import com.github.tomakehurst.wiremock.common.Metadata;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Package-private adapter executing recorded-traffic snapshot conversion and project mode
 * transitions against WireMock {@link Admin} and {@link DisabledStubStore}.
 */
final class StubRecordingService {

    record ModeSwitchResult(int enabledCount, int disabledCount) {}

    record FilteredSnapshotRequest(Set<String> targetIds, String project, boolean activate, boolean onlyProxied) {}

    private final DisabledStubStore disabledStubStore;
    private final ObjectMapper objectMapper;

    StubRecordingService(DisabledStubStore disabledStubStore, ObjectMapper objectMapper) {
        this.disabledStubStore = Objects.requireNonNull(disabledStubStore, "disabledStubStore must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    FilteredSnapshotRequest parseFilteredSnapshotRequest(String body) throws IOException {
        Set<String> targetIds = new HashSet<>();
        String targetProject = StubLifecyclePolicy.RECORDED_TRAFFIC_PROJECT;
        boolean activate = false;
        boolean onlyProxied = true;

        if (body != null && !body.isBlank()) {
            JsonNode root = objectMapper.readTree(body);
            collectRequestIds(root.get("requestIds"), targetIds);
            if (root.has("project")) {
                targetProject = StubLifecyclePolicy.resolveSnapshotProject(
                        root.get("project").asText());
            }
            activate = root.path("activate").asBoolean(false);
            onlyProxied = root.path("onlyProxied").asBoolean(true);
        }
        return new FilteredSnapshotRequest(targetIds, targetProject, activate, onlyProxied);
    }

    String extractRequestedMode(String body) {
        if (body == null || body.isBlank()) {
            return "stubs";
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            return root.has("mode") ? root.get("mode").asText("stubs") : "stubs";
        } catch (IOException ignored) {
            // Fall back to default stubs mode when optional body cannot be parsed
            return "stubs";
        }
    }

    private static void collectRequestIds(JsonNode requestIdsNode, Set<String> targetIds) {
        if (requestIdsNode == null || !requestIdsNode.isArray()) {
            return;
        }
        for (JsonNode idNode : requestIdsNode) {
            targetIds.add(idNode.asText());
        }
    }

    List<StubMapping> recordProjectSnapshot(Admin admin, String targetProject) {
        String fallbackProject = StubLifecyclePolicy.resolveSnapshotProject(targetProject);
        return recordEvents(
                admin.getServeEvents().getServeEvents(), targetProject, fallbackProject, Set.of(), true, false, admin);
    }

    List<StubMapping> recordFilteredSnapshot(
            Admin admin, Set<String> targetIds, String targetProject, boolean onlyProxied, boolean activate) {
        return recordEvents(
                admin.getServeEvents().getServeEvents(), "*", targetProject, targetIds, onlyProxied, activate, admin);
    }

    ModeSwitchResult switchProjectMode(Admin admin, String targetProject, ProjectMode mode) {
        int disabledCount = disableMatchingActiveStubs(admin, targetProject, mode);
        int enabledCount = enableMatchingDisabledStubs(admin, targetProject, mode);
        return new ModeSwitchResult(enabledCount, disabledCount);
    }

    private List<StubMapping> recordEvents(
            List<ServeEvent> serveEvents,
            String projectFilter,
            String fallbackProject,
            Set<String> targetIds,
            boolean onlyProxied,
            boolean activate,
            Admin admin) {
        List<StubMapping> createdStubs = new ArrayList<>();
        Set<String> seenSignatures = new HashSet<>();

        for (ServeEvent event : serveEvents) {
            if (!isRecordableEvent(event, projectFilter, targetIds, onlyProxied, seenSignatures)) {
                continue;
            }
            StubMapping recordedStub = convertEventToRecordedStub(event, fallbackProject);
            if (recordedStub != null) {
                storeRecordedStub(recordedStub, activate, admin);
                createdStubs.add(recordedStub);
            }
        }
        return createdStubs;
    }

    private boolean isRecordableEvent(
            ServeEvent event,
            String projectFilter,
            Set<String> targetIds,
            boolean onlyProxied,
            Set<String> seenSignatures) {
        if (event.getResponse() == null || event.getResponse().getStatus() <= 0) {
            return false;
        }
        if (!targetIds.isEmpty() && !targetIds.contains(event.getId().toString())) {
            return false;
        }
        if (!StubLifecyclePolicy.matchesProject(projectFilter, getStubProject(event.getStubMapping()))) {
            return false;
        }
        if (onlyProxied && !wasProxiedEvent(event)) {
            return false;
        }
        String signature = StubLifecyclePolicy.recordingSignature(
                event.getRequest().getMethod().getName(),
                event.getRequest().getUrl(),
                event.getResponse().getStatus());
        return seenSignatures.add(signature);
    }

    private void storeRecordedStub(StubMapping recordedStub, boolean activate, Admin admin) {
        if (activate) {
            admin.addStubMapping(recordedStub);
        } else {
            disabledStubStore.put(recordedStub);
        }
    }

    private int disableMatchingActiveStubs(Admin admin, String targetProject, ProjectMode mode) {
        int count = 0;
        for (StubMapping stub : List.copyOf(admin.listAllStubMappings().getMappings())) {
            if (StubLifecyclePolicy.matchesProject(targetProject, getStubProject(stub))
                    && StubLifecyclePolicy.shouldDisableActiveStub(mode, isProxyStub(stub))) {
                disabledStubStore.put(stub);
                admin.removeStubMapping(stub.getId());
                count++;
            }
        }
        return count;
    }

    private int enableMatchingDisabledStubs(Admin admin, String targetProject, ProjectMode mode) {
        int count = 0;
        for (StubMapping stub : List.copyOf(disabledStubStore.getAll())) {
            if (StubLifecyclePolicy.matchesProject(targetProject, getStubProject(stub))
                    && StubLifecyclePolicy.shouldEnableDisabledStub(mode, isProxyStub(stub))) {
                disabledStubStore.remove(stub.getId());
                admin.addStubMapping(stub);
                count++;
            }
        }
        return count;
    }

    private boolean wasProxiedEvent(ServeEvent event) {
        return isProxyStub(event.getStubMapping())
                || (event.getResponseDefinition() != null
                        && event.getResponseDefinition().getProxyBaseUrl() != null);
    }

    private boolean isProxyStub(StubMapping stub) {
        if (stub == null) {
            return false;
        }
        boolean hasProxyUrl = stub.getResponse() != null
                && stub.getResponse().getProxyBaseUrl() != null
                && !stub.getResponse().getProxyBaseUrl().isBlank();
        boolean hasProxyMetadata = stub.getMetadata() != null
                && "proxy".equalsIgnoreCase(stub.getMetadata().getString("mode"));
        return hasProxyUrl || hasProxyMetadata;
    }

    private String getStubProject(StubMapping stub) {
        String project = (stub != null && stub.getMetadata() != null)
                ? stub.getMetadata().getString("project")
                : null;
        return StubLifecyclePolicy.normalizeStubProject(project);
    }

    private StubMapping convertEventToRecordedStub(ServeEvent event, String fallbackProject) {
        if (event.getResponse() == null || event.getResponse().getStatus() <= 0) {
            return null;
        }
        RequestPatternBuilder reqPattern = RequestPatternBuilder.newRequestPattern(
                event.getRequest().getMethod(),
                WireMock.urlEqualTo(event.getRequest().getUrl()));
        ResponseDefinitionBuilder respDef = buildRecordedResponseDefinition(event);
        String url = event.getRequest().getUrl();
        String assignedProject =
                StubLifecyclePolicy.resolveAssignedProject(getStubProject(event.getStubMapping()), fallbackProject);
        String stubName = StubLifecyclePolicy.formatRecordedStubName(
                event.getRequest().getMethod().getName(),
                url,
                event.getResponse().getStatus(),
                extractHeaderValue(event.getResponse().getHeaders(), "X-Casual-Error-State"));

        StubMapping recordedStub = new StubMapping(reqPattern.build(), respDef.build());
        recordedStub.setId(UUID.randomUUID());
        recordedStub.setName(stubName);
        recordedStub.setPriority(5);
        recordedStub.setMetadata(buildRecordedMetadata(assignedProject, StubLifecyclePolicy.isCasualUrl(url)));
        return recordedStub;
    }

    private static ResponseDefinitionBuilder buildRecordedResponseDefinition(ServeEvent event) {
        ResponseDefinitionBuilder respDef = ResponseDefinitionBuilder.responseDefinition()
                .withStatus(event.getResponse().getStatus());
        String bodyString = extractResponseBody(event);
        if (bodyString != null && !bodyString.isEmpty()) {
            respDef.withBody(bodyString);
        }
        copyRecordedHeaders(event.getResponse().getHeaders(), respDef);
        return respDef;
    }

    private static String extractResponseBody(ServeEvent event) {
        byte[] bodyBytes = event.getResponse().getBody();
        if (bodyBytes == null || bodyBytes.length == 0) {
            return null;
        }
        return Gzip.isGzipped(bodyBytes)
                ? Gzip.unGzipToString(bodyBytes)
                : event.getResponse().getBodyAsString();
    }

    private static void copyRecordedHeaders(HttpHeaders headers, ResponseDefinitionBuilder respDef) {
        if (headers == null) {
            return;
        }
        for (HttpHeader header : headers.all()) {
            if (!StubLifecyclePolicy.isExcludedRecordedHeader(header.key())) {
                respDef.withHeader(header.key(), header.firstValue());
            }
        }
    }

    private static Metadata buildRecordedMetadata(String assignedProject, boolean isCasualReq) {
        Metadata.Builder builder = Metadata.metadata()
                .attr("source", "recorded-proxy")
                .attr("project", assignedProject)
                .attr("mode", "static")
                .attr("recordedAt", Instant.now().toString());
        if (isCasualReq) {
            builder.attr("protocol", "casual");
        }
        return builder.build();
    }

    private static String extractHeaderValue(HttpHeaders headers, String name) {
        if (headers == null) {
            return null;
        }
        HttpHeader header = headers.getHeader(name);
        return (header != null && header.isPresent()) ? header.firstValue() : null;
    }
}
