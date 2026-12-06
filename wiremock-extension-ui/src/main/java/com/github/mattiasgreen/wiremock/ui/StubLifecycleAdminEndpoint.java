package com.github.mattiasgreen.wiremock.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecyclePolicy;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecyclePolicy.BulkAction;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecyclePolicy.ProjectMode;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.admin.model.SingleStubMappingResult;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.common.url.PathParams;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.AdminApiExtension;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Admin API Extension providing endpoints for stub lifecycle management:
 * enable, disable, toggle, bulk operations, and querying disabled stubs.
 *
 * <p>Routes:
 * <ul>
 *   <li>{@code POST /__admin/stubs/{id}/disable}</li>
 *   <li>{@code POST /__admin/stubs/{id}/enable}</li>
 *   <li>{@code POST /__admin/stubs/{id}/toggle}</li>
 *   <li>{@code GET  /__admin/stubs/disabled}</li>
 *   <li>{@code POST /__admin/stubs/bulk}</li>
 * </ul>
 */
public class StubLifecycleAdminEndpoint implements AdminApiExtension {

    public static final String EXTENSION_NAME = "stub-lifecycle-admin-endpoint";
    private final DisabledStubStore disabledStubStore;
    private final StubRecordingService recordingService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public StubLifecycleAdminEndpoint(DisabledStubStore disabledStubStore) {
        this.disabledStubStore = Objects.requireNonNull(disabledStubStore, "disabledStubStore must not be null");
        this.recordingService = new StubRecordingService(this.disabledStubStore, this.objectMapper);
    }

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(RequestMethod.GET, "/stubs/disabled", this::handleListDisabled);
        router.add(RequestMethod.POST, "/stubs/{id}/disable", this::handleDisableStub);
        router.add(RequestMethod.POST, "/stubs/{id}/enable", this::handleEnableStub);
        router.add(RequestMethod.POST, "/stubs/{id}/toggle", this::handleToggleStub);
        router.add(RequestMethod.PUT, "/stubs/{id}", this::handlePutStub);
        router.add(RequestMethod.DELETE, "/stubs/{id}", this::handleDeleteStub);
        router.add(RequestMethod.POST, "/stubs/bulk", this::handleBulkOperation);
        router.add(RequestMethod.POST, "/projects/{project}/recordings/snapshot", this::handleProjectSnapshot);
        router.add(RequestMethod.POST, "/stubs/snapshot-filtered", this::handleFilteredSnapshot);
        router.add(RequestMethod.POST, "/projects/{project}/mode", this::handleProjectMode);
    }

    private ResponseDefinition handleListDisabled(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        List<StubMapping> disabledList = new ArrayList<>(disabledStubStore.getAll());
        return ok(Map.of("mappings", disabledList, "meta", Map.of("total", disabledList.size())));
    }

    private ResponseDefinition handleDisableStub(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        Optional<UUID> idOpt = parseUuid(pathParams.get("id"));
        if (idOpt.isEmpty()) {
            return badRequest("Invalid UUID format");
        }
        UUID id = idOpt.get();

        SingleStubMappingResult result = admin.getStubMapping(id);
        if (result == null || !result.isPresent()) {
            return disabledStubStore.get(id) != null
                    ? ok(Map.of("status", "disabled", "id", id.toString()))
                    : notFound("Stub not found");
        }

        StubMapping stub = result.getItem();
        disabledStubStore.put(stub);
        admin.removeStubMapping(id);
        return ok(statusPayload("disabled", id, stub.getName()));
    }

    private ResponseDefinition handleEnableStub(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        Optional<UUID> idOpt = parseUuid(pathParams.get("id"));
        if (idOpt.isEmpty()) {
            return badRequest("Invalid UUID format");
        }
        UUID id = idOpt.get();

        StubMapping stub = disabledStubStore.remove(id);
        if (stub == null) {
            SingleStubMappingResult result = admin.getStubMapping(id);
            return (result != null && result.isPresent())
                    ? ok(Map.of("status", "enabled", "id", id.toString()))
                    : notFound("Disabled stub not found");
        }

        admin.addStubMapping(stub);
        return ok(statusPayload("enabled", id, stub.getName()));
    }

    private ResponseDefinition handleToggleStub(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        Optional<UUID> idOpt = parseUuid(pathParams.get("id"));
        if (idOpt.isEmpty()) {
            return badRequest("Invalid UUID format");
        }
        UUID id = idOpt.get();

        StubMapping disabledStub = disabledStubStore.remove(id);
        if (disabledStub != null) {
            admin.addStubMapping(disabledStub);
            return ok(statusPayload("enabled", id, disabledStub.getName()));
        }

        SingleStubMappingResult activeResult = admin.getStubMapping(id);
        if (activeResult != null && activeResult.isPresent()) {
            StubMapping stub = activeResult.getItem();
            disabledStubStore.put(stub);
            admin.removeStubMapping(id);
            return ok(statusPayload("disabled", id, stub.getName()));
        }
        return notFound("Stub not found");
    }

    private ResponseDefinition handlePutStub(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        Optional<UUID> idOpt = parseUuid(pathParams.get("id"));
        if (idOpt.isEmpty()) {
            return badRequest("Invalid UUID format");
        }
        String body = serveEvent.getRequest().getBodyAsString();
        if (body == null || body.isBlank()) {
            return badRequest("Request body is required");
        }

        StubMapping updatedStub;
        try {
            updatedStub = Json.read(body, StubMapping.class);
        } catch (Exception e) {
            return badRequest("Failed to deserialize StubMapping: " + e.getMessage());
        }
        return upsertStub(admin, idOpt.get(), updatedStub);
    }

    private ResponseDefinition upsertStub(Admin admin, UUID id, StubMapping updatedStub) {
        updatedStub.setId(id);
        if (disabledStubStore.get(id) != null) {
            disabledStubStore.put(updatedStub);
            return ok(updatedStub);
        }
        SingleStubMappingResult result = admin.getStubMapping(id);
        if (result != null && result.isPresent()) {
            admin.editStubMapping(updatedStub);
            return ok(updatedStub);
        }
        admin.addStubMapping(updatedStub);
        return ok(updatedStub);
    }

    private ResponseDefinition handleDeleteStub(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        Optional<UUID> idOpt = parseUuid(pathParams.get("id"));
        if (idOpt.isEmpty()) {
            return badRequest("Invalid UUID format");
        }
        UUID id = idOpt.get();
        disabledStubStore.remove(id);
        admin.removeStubMapping(id);
        return ok(Map.of("status", "deleted", "id", id.toString()));
    }

    private ResponseDefinition handleBulkOperation(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String body = serveEvent.getRequest().getBodyAsString();
        if (body == null || body.isBlank()) {
            return badRequest("Request body is required");
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            String action = root.path("action").asText("");
            JsonNode idsNode = root.path("ids");
            if (!idsNode.isArray()) {
                return badRequest("Missing or invalid 'ids' array");
            }
            return executeBulkAction(admin, action, idsNode);
        } catch (IOException | IllegalArgumentException e) {
            return badRequest("Failed to parse request: " + e.getMessage());
        }
    }

    private ResponseDefinition executeBulkAction(Admin admin, String rawAction, JsonNode idsNode) {
        Optional<BulkAction> actionOpt = StubLifecyclePolicy.parseBulkAction(rawAction);
        if (actionOpt.isEmpty()) {
            return badRequest("Unsupported action: " + rawAction);
        }
        BulkAction action = actionOpt.get();
        int processed = 0;
        for (JsonNode idNode : idsNode) {
            Optional<UUID> idOpt = parseUuid(idNode.asText());
            if (idOpt.isPresent() && applySingleBulkAction(admin, action, idOpt.get())) {
                processed++;
            }
        }
        return ok(Map.of("action", rawAction, "processed", processed));
    }

    private boolean applySingleBulkAction(Admin admin, BulkAction action, UUID id) {
        return switch (action) {
            case DISABLE -> disableIfActive(admin, id);
            case ENABLE -> enableIfDisabled(admin, id);
            case DELETE -> deleteFromBoth(admin, id);
        };
    }

    private boolean disableIfActive(Admin admin, UUID id) {
        SingleStubMappingResult res = admin.getStubMapping(id);
        if (res != null && res.isPresent()) {
            disabledStubStore.put(res.getItem());
            admin.removeStubMapping(id);
            return true;
        }
        return false;
    }

    private boolean enableIfDisabled(Admin admin, UUID id) {
        StubMapping stub = disabledStubStore.remove(id);
        if (stub != null) {
            admin.addStubMapping(stub);
            return true;
        }
        return false;
    }

    private boolean deleteFromBoth(Admin admin, UUID id) {
        admin.removeStubMapping(id);
        disabledStubStore.remove(id);
        return true;
    }

    private ResponseDefinition handleProjectSnapshot(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String targetProject = decodeProjectParam(pathParams.get("project"));
        List<StubMapping> createdStubs = recordingService.recordProjectSnapshot(admin, targetProject);
        return ok(Map.of(
                "project",
                targetProject,
                "totalRecorded",
                createdStubs.size(),
                "status",
                "disabled",
                "mappings",
                createdStubs));
    }

    private ResponseDefinition handleFilteredSnapshot(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        StubRecordingService.FilteredSnapshotRequest request;
        try {
            request = recordingService.parseFilteredSnapshotRequest(
                    serveEvent.getRequest().getBodyAsString());
        } catch (IOException e) {
            return badRequest("Failed to parse request JSON: " + e.getMessage());
        }
        List<StubMapping> createdStubs = recordingService.recordFilteredSnapshot(
                admin, request.targetIds(), request.project(), request.onlyProxied(), request.activate());
        return ok(Map.of(
                "project",
                request.project(),
                "totalRecorded",
                createdStubs.size(),
                "status",
                request.activate() ? "active" : "disabled",
                "mappings",
                createdStubs));
    }

    private ResponseDefinition handleProjectMode(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String targetProject = decodeProjectParam(pathParams.get("project"));
        if (targetProject.isBlank()) {
            return badRequest("Project name is required");
        }
        String rawMode =
                recordingService.extractRequestedMode(serveEvent.getRequest().getBodyAsString());
        Optional<ProjectMode> modeOpt = StubLifecyclePolicy.parseProjectMode(rawMode);
        if (modeOpt.isEmpty()) {
            return badRequest("Unsupported mode: " + rawMode + ". Use 'stubs' or 'proxy'.");
        }

        ProjectMode mode = modeOpt.get();
        StubRecordingService.ModeSwitchResult switchResult =
                recordingService.switchProjectMode(admin, targetProject, mode);
        return ok(Map.of(
                "project", targetProject,
                "activeMode", mode.wireValue(),
                "stubsEnabled", switchResult.enabledCount(),
                "stubsDisabled", switchResult.disabledCount()));
    }

    private static Optional<UUID> parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(raw));
        } catch (IllegalArgumentException ignored) {
            // Invalid UUID strings are handled by the caller
            return Optional.empty();
        }
    }

    private static String decodeProjectParam(String projectParam) {
        return projectParam != null ? URLDecoder.decode(projectParam, StandardCharsets.UTF_8) : "";
    }

    private static Map<String, Object> statusPayload(String status, UUID id, String name) {
        return Map.of("status", status, "id", id.toString(), "name", name != null ? name : "");
    }

    private static ResponseDefinition ok(Object body) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody(Json.write(body))
                .build();
    }

    private static ResponseDefinition badRequest(String message) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody(Json.write(Map.of("error", message)))
                .build();
    }

    private static ResponseDefinition notFound(String message) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(404)
                .withHeader("Content-Type", "application/json")
                .withBody(Json.write(Map.of("error", message)))
                .build();
    }
}
