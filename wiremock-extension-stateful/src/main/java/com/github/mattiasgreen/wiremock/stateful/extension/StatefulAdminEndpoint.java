package com.github.mattiasgreen.wiremock.stateful.extension;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.mattiasgreen.wiremock.stateful.ast.AstJson;
import com.github.mattiasgreen.wiremock.stateful.engine.StateEngine;
import com.github.mattiasgreen.wiremock.stateful.engine.StatefulAdminCore;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.url.PathParams;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.AdminApiExtension;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.util.Objects;
import java.util.Optional;

public class StatefulAdminEndpoint implements AdminApiExtension {

    public static final String EXTENSION_NAME = "stateful-admin-endpoint";
    public static final String CORRELATION_HEADER = "x-correlation-id";

    private final StateEngine stateEngine;

    public StatefulAdminEndpoint(StateEngine stateEngine) {
        this.stateEngine = Objects.requireNonNull(stateEngine, "stateEngine must not be null");
    }

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(RequestMethod.POST, "/stateful/rules", this::handleRegisterRules);
        router.add(RequestMethod.GET, "/stateful/models", this::handleListModels);
        router.add(RequestMethod.DELETE, "/stateful/sessions/{correlationId}", this::handleClearSession);
        router.add(RequestMethod.DELETE, "/stateful/sessions", this::handleClearAllSessions);
        router.add(
                RequestMethod.GET, "/stateful/entities/{correlationId}/{entityType}/{entityId}", this::handleGetEntity);
    }

    private ResponseDefinition handleRegisterRules(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        Request request = serveEvent.getRequest();
        String headerCorrelationId = request.containsHeader(CORRELATION_HEADER)
                ? request.header(CORRELATION_HEADER).firstValue()
                : null;
        StatefulAdminCore.RegistrationOutcome outcome =
                StatefulAdminCore.parseRegistration(request.getBodyAsString(), headerCorrelationId);
        return switch (outcome) {
            case StatefulAdminCore.RegistrationOutcome.Valid valid -> {
                stateEngine.registerSessionModel(valid.correlationId(), valid.model());
                yield jsonResponse(
                        200, StatefulAdminCore.formatRegisteredResponse(valid.correlationId(), valid.model()));
            }
            case StatefulAdminCore.RegistrationOutcome.Invalid invalid -> jsonResponse(
                    400, StatefulAdminCore.formatErrorResponse(invalid.errorMessage()));
        };
    }

    private ResponseDefinition handleListModels(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        return jsonResponse(200, AstJson.toJson(stateEngine.getAllModels()));
    }

    private ResponseDefinition handleClearSession(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String correlationId = pathParams.get("correlationId");
        stateEngine.clearSession(correlationId);
        return jsonResponse(200, StatefulAdminCore.formatClearedSessionResponse(correlationId));
    }

    private ResponseDefinition handleClearAllSessions(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        stateEngine.clearAll();
        return jsonResponse(200, "{\"status\":\"CLEARED_ALL\"}");
    }

    private ResponseDefinition handleGetEntity(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        Optional<ObjectNode> entity = stateEngine
                .getStateStore()
                .getEntity(pathParams.get("correlationId"), pathParams.get("entityType"), pathParams.get("entityId"));
        return entity.map(node -> jsonResponse(200, node.toString()))
                .orElseGet(() -> jsonResponse(404, "{\"error\":\"Entity not found\"}"));
    }

    private static ResponseDefinition jsonResponse(int status, String body) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(body)
                .build();
    }
}
