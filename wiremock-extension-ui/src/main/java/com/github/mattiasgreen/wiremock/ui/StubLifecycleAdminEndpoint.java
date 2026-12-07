package com.github.mattiasgreen.wiremock.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.ui.core.ProjectScope;
import com.github.mattiasgreen.wiremock.ui.core.SnapshotSelection;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecycleRules;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.AdminApiExtension;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Admin API Extension providing priority-tier stub lifecycle extensions:
 * capability status probe and serve event snapshot conversions.
 */
public class StubLifecycleAdminEndpoint implements AdminApiExtension {

    public static final String EXTENSION_NAME = "stub-lifecycle-admin-endpoint";
    private final StubLifecycleService service;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public StubLifecycleAdminEndpoint(StubLifecycleService service) {
        this.service = Objects.requireNonNull(service, "service must not be null");
    }

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(
                RequestMethod.GET, "/lifecycle/status", (admin, serveEvent, pathParams) -> ok(Map.of("status", "UP")));
        router.add(
                RequestMethod.POST,
                "/lifecycle/snapshots",
                (admin, serveEvent, pathParams) -> handleSnapshots(admin, serveEvent));
        router.add(
                RequestMethod.POST,
                "/lifecycle/snapshot-template",
                (admin, serveEvent, pathParams) -> handleSnapshotTemplate(admin, serveEvent));
    }

    private ResponseDefinition handleSnapshots(Admin admin, ServeEvent serveEvent) {
        String body = serveEvent.getRequest().getBodyAsString();
        if (body == null || body.isBlank()) {
            StubLifecycleService.SnapshotCommand defaultCmd = StubLifecycleService.SnapshotCommand.forScope(
                    new ProjectScope.All(), false, RecordedStubConverter.SnapshotOptions.defaults());
            return executeSnapshotCommand(admin, defaultCmd);
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            return executeSnapshotCommand(admin, parseSnapshotCommand(root));
        } catch (IOException e) {
            return badRequest("Failed to parse request JSON: " + e.getMessage());
        }
    }

    private ResponseDefinition executeSnapshotCommand(Admin admin, StubLifecycleService.SnapshotCommand cmd) {
        List<StubMapping> createdStubs = service.withAdmin(admin).snapshotRecordings(cmd);
        return ok(Map.of(
                "project",
                cmd.selection().responseProjectLabel(),
                "totalRecorded",
                createdStubs.size(),
                "status",
                StubLifecycleRules.statusLabel(cmd.activate()),
                "mappings",
                createdStubs));
    }

    private StubLifecycleService.SnapshotCommand parseSnapshotCommand(JsonNode root) {
        boolean activate = root.has("activate") && root.get("activate").asBoolean(false);
        RecordedStubConverter.SnapshotOptions options = parseSnapshotOptions(root);
        ProjectScope scope = parseProjectScope(root);

        if (root.hasNonNull("requestIds") && root.get("requestIds").isArray()) {
            Set<String> targetIds = extractStringSet(root.get("requestIds"));
            boolean onlyProxied =
                    !root.has("onlyProxied") || root.get("onlyProxied").asBoolean(true);
            return new StubLifecycleService.SnapshotCommand(
                    new SnapshotSelection.ByRequests(targetIds, scope, onlyProxied), activate, options);
        }
        return StubLifecycleService.SnapshotCommand.forScope(scope, activate, options);
    }

    private ResponseDefinition handleSnapshotTemplate(Admin admin, ServeEvent serveEvent) {
        String body = serveEvent.getRequest().getBodyAsString();
        if (body == null || body.isBlank()) {
            return badRequest("Missing request body with requestId");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (IOException e) {
            return badRequest("Failed to parse request JSON: " + e.getMessage());
        }

        String targetId = root.has("requestId") ? root.get("requestId").asText() : null;
        if (targetId == null || targetId.isBlank()) {
            return badRequest("requestId is required");
        }

        ProjectScope scope = parseProjectScope(root);
        RecordedStubConverter.SnapshotOptions options = parseSnapshotOptions(root);
        Optional<StubMapping> stub = service.withAdmin(admin).generateSnapshotTemplate(targetId, scope, options);
        if (stub.isEmpty()) {
            return notFound("Recorded request not found in journal for id: " + targetId);
        }
        return ok(stub.get());
    }

    private static ProjectScope parseProjectScope(JsonNode root) {
        String rawProject = root.hasNonNull("project") ? root.get("project").asText("") : "";
        return ProjectScope.parse(rawProject);
    }

    private static Set<String> extractStringSet(JsonNode arrayNode) {
        Set<String> values = new HashSet<>();
        for (JsonNode node : arrayNode) {
            values.add(node.asText());
        }
        return values;
    }

    private RecordedStubConverter.SnapshotOptions parseSnapshotOptions(JsonNode root) {
        if (root == null) {
            return RecordedStubConverter.SnapshotOptions.defaults();
        }
        Set<String> excluded = new HashSet<>(RecordedStubConverter.DEFAULT_EXCLUDED_JSON_PATHS);
        if (root.has("excludedJsonPaths") && root.get("excludedJsonPaths").isArray()) {
            addNonBlankStrings(root.get("excludedJsonPaths"), excluded);
        }
        boolean useEqualToJson =
                root.has("useEqualToJson") && root.get("useEqualToJson").asBoolean(false);
        return new RecordedStubConverter.SnapshotOptions(excluded, useEqualToJson);
    }

    private static void addNonBlankStrings(JsonNode arrayNode, Set<String> target) {
        for (JsonNode node : arrayNode) {
            if (node.isTextual() && !node.asText().isBlank()) {
                target.add(node.asText().trim());
            }
        }
    }

    private static ResponseDefinition ok(Object body) {
        return jsonResponse(200, Json.write(body));
    }

    private static ResponseDefinition badRequest(String message) {
        return jsonResponse(400, Json.write(Map.of("error", message)));
    }

    private static ResponseDefinition notFound(String message) {
        return jsonResponse(404, Json.write(Map.of("error", message)));
    }

    private static ResponseDefinition jsonResponse(int status, String body) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(body)
                .build();
    }
}
