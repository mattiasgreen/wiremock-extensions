package com.github.mattiasgreen.wiremock.stateful;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.mattiasgreen.wiremock.stateful.ast.AstJson;
import com.github.mattiasgreen.wiremock.stateful.ast.AstModelDefinition;
import com.github.mattiasgreen.wiremock.stateful.ast.AstResponse;
import com.github.mattiasgreen.wiremock.stateful.ast.AstResponseSource;
import com.github.mattiasgreen.wiremock.stateful.ast.AstRoute;
import com.github.mattiasgreen.wiremock.stateful.ast.AstRuleDefinition;
import com.github.mattiasgreen.wiremock.stateful.dsl.ResponseSource;
import com.github.mattiasgreen.wiremock.stateful.dsl.SimulatorModel;
import com.github.mattiasgreen.wiremock.stateful.engine.RouteMatcher;
import com.github.mattiasgreen.wiremock.stateful.engine.SessionStateStore;
import com.github.mattiasgreen.wiremock.stateful.engine.StateEngine;
import com.github.mattiasgreen.wiremock.stateful.engine.StatefulAdminCore;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StateEngineEdgeCasesTest {

    @Test
    void stateEngineHandlesSessionModelsClearingAndErrorPaths() {
        StateEngine engine = new StateEngine();
        AstModelDefinition globalModel = SimulatorModel.forEntity("orders")
                .idFromPath("/orders/{orderId}")
                .onPost("/orders")
                .initialState(Map.of("status", "NEW"))
                .respondWith(201, ResponseSource.entity())
                .onGet("/orders/{orderId}")
                .respondWith(200, ResponseSource.entity())
                .onGet("/orders/{orderId}/missingField")
                .respondWith(200, ResponseSource.field("missing"))
                .onDelete("/orders/{orderId}")
                .respondWith(204, ResponseSource.empty())
                .build();

        AstModelDefinition sessionModel = new AstModelDefinition(
                "notes",
                "noteId",
                "note-",
                List.of(new AstRuleDefinition(
                        new AstRoute("GET", "/notes/ping"),
                        List.of(),
                        List.of(),
                        new AstResponse(200, new AstResponseSource.Empty(), Map.of("X-Custom", "yes")))));

        engine.registerGlobalModel(globalModel);
        engine.registerSessionModel("corr-1", sessionModel);

        assertThat(engine.getAllModels()).containsExactlyInAnyOrder(globalModel, sessionModel);
        assertThat(engine.getModelsForCorrelation(null)).containsExactlyInAnyOrder(globalModel, sessionModel);
        assertThat(engine.getModelsForCorrelation("  ")).containsExactlyInAnyOrder(globalModel, sessionModel);
        assertThat(engine.getModelsForCorrelation("unknown-corr")).containsExactly(globalModel);
        assertThat(engine.getModelsForCorrelation("corr-1")).containsExactlyInAnyOrder(globalModel, sessionModel);

        // Unmatched route returns null
        assertThat(engine.execute("corr-1", "GET", "/does-not-exist", null, Map.of()))
                .isNull();

        // Invalid JSON body returns 400
        StateEngine.ExecutionResult invalidJson =
                engine.execute("corr-1", "POST", "/orders", "{not-valid-json", Map.of());
        assertThat(invalidJson.status()).isEqualTo(400);
        assertThat(invalidJson.body()).contains("Invalid JSON");

        // Missing entity returns 404
        StateEngine.ExecutionResult notFound = engine.execute("corr-1", "GET", "/orders/missing-id", null, Map.of());
        assertThat(notFound.status()).isEqualTo(404);
        assertThat(notFound.body()).contains("orders not found with id: missing-id");

        // Blank correlation uses DEFAULT session
        StateEngine.ExecutionResult created = engine.execute(" ", "POST", "/orders", "{}", Map.of());
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.entityType()).isEqualTo("orders");
        assertThat(created.matchedRoute()).isEqualTo("POST /orders");
        assertThat(created.invariantsPassed()).isTrue();
        assertThat(created.headers()).containsEntry("Content-Type", "application/json");
        String orderId = AstJson.fromJson(created.body(), Map.class).get("id").toString();

        // Missing SubPath returns "[]"
        StateEngine.ExecutionResult missingSubPath =
                engine.execute(null, "GET", "/orders/" + orderId + "/missingField", null, Map.of());
        assertThat(missingSubPath.status()).isEqualTo(200);
        assertThat(missingSubPath.body()).isEqualTo("[]");

        // Empty response does not inject Content-Type header
        StateEngine.ExecutionResult deleted = engine.execute("", "DELETE", "/orders/" + orderId, "", Map.of());
        assertThat(deleted.status()).isEqualTo(204);
        assertThat(deleted.body()).isEmpty();
        assertThat(deleted.headers()).doesNotContainKey("Content-Type");

        // Custom headers preserved on empty response
        StateEngine.ExecutionResult ping = engine.execute("corr-1", "GET", "/notes/ping", null, Map.of());
        assertThat(ping.status()).isEqualTo(200);
        assertThat(ping.headers()).containsEntry("X-Custom", "yes").doesNotContainKey("Content-Type");

        // Clear session and clearAll
        engine.clearSession("corr-1");
        assertThat(engine.getModelsForCorrelation("corr-1")).containsExactly(globalModel);
        engine.clearAll();
        assertThat(engine.getAllModels()).isEmpty();
        assertThat(engine.getStateStore().activeSessionsCount()).isZero();
    }

    @Test
    void sessionStateStoreTracksRemovesAndClearsEntities() {
        SessionStateStore store = new SessionStateStore();
        ObjectNode node = AstJson.createObjectNode();
        node.put("id", "e-1");

        assertThat(store.getEntity("c1", "cases", "e-1")).isEmpty();
        store.putEntity("c1", "cases", "e-1", node);
        assertThat(store.activeSessionsCount()).isEqualTo(1);
        assertThat(store.getEntity("c1", "cases", "e-1")).contains(node);
        assertThat(store.getEntity("c1", "other", "e-1")).isEmpty();

        store.removeEntity("missing-corr", "cases", "e-1");
        store.removeEntity("c1", "missing-type", "e-1");
        store.removeEntity("c1", "cases", "e-1");
        assertThat(store.getEntity("c1", "cases", "e-1")).isEmpty();

        store.clearSession("c1");
        assertThat(store.activeSessionsCount()).isZero();
    }

    @Test
    void routeMatcherHandlesMethodsParamsAndNonMatches() {
        RouteMatcher matcher = new RouteMatcher("post", "/api/{org}/items/{itemId}");

        assertThat(matcher.getMethod()).isEqualTo("POST");
        assertThat(matcher.getPathPattern()).isEqualTo("/api/{org}/items/{itemId}");
        assertThat(matcher.match("GET", "/api/acme/items/99")).isEmpty();
        assertThat(matcher.match("POST", "/api/acme/other/99")).isEmpty();
        assertThat(matcher.match("POST", "/api/acme/items/99"))
                .hasValueSatisfying(params ->
                        assertThat(params).containsEntry("org", "acme").containsEntry("itemId", "99"));
    }

    @Test
    void statefulAdminCoreParsesWrappedDirectAndInvalidRegistrations() {
        AstModelDefinition model = SimulatorModel.forEntity("cases")
                .idFromPath("/cases/{caseId}")
                .onPost("/cases")
                .respondWith(201, ResponseSource.entity())
                .build();
        String modelJson = AstJson.toJson(model);

        assertThat(StatefulAdminCore.parseRegistration(null, null))
                .isInstanceOf(StatefulAdminCore.RegistrationOutcome.Invalid.class);
        assertThat(StatefulAdminCore.parseRegistration("   ", "c1"))
                .isInstanceOf(StatefulAdminCore.RegistrationOutcome.Invalid.class);
        assertThat(StatefulAdminCore.parseRegistration("{bad-json", "c1"))
                .isInstanceOf(StatefulAdminCore.RegistrationOutcome.Invalid.class);

        // Wrapped model: body correlationId used when header absent
        String wrapped = "{\"correlationId\":\"body-corr\",\"model\":" + modelJson + "}";
        StatefulAdminCore.RegistrationOutcome fromBody = StatefulAdminCore.parseRegistration(wrapped, null);
        assertThat(fromBody).isInstanceOf(StatefulAdminCore.RegistrationOutcome.Valid.class);
        assertThat(((StatefulAdminCore.RegistrationOutcome.Valid) fromBody).correlationId())
                .isEqualTo("body-corr");

        // Header correlationId takes precedence over body
        StatefulAdminCore.RegistrationOutcome fromHeader = StatefulAdminCore.parseRegistration(wrapped, "header-corr");
        assertThat(((StatefulAdminCore.RegistrationOutcome.Valid) fromHeader).correlationId())
                .isEqualTo("header-corr");

        // Direct model without header defaults to DEFAULT
        StatefulAdminCore.RegistrationOutcome directDefault = StatefulAdminCore.parseRegistration(modelJson, "  ");
        assertThat(((StatefulAdminCore.RegistrationOutcome.Valid) directDefault).correlationId())
                .isEqualTo("DEFAULT");

        assertThat(StatefulAdminCore.formatRegisteredResponse("c1", model))
                .isEqualTo(
                        "{\"status\":\"REGISTERED\",\"correlationId\":\"c1\",\"entity\":\"cases\",\"rulesCount\":1}");
        assertThat(StatefulAdminCore.formatClearedSessionResponse("c1"))
                .isEqualTo("{\"status\":\"CLEARED\",\"correlationId\":\"c1\"}");
        assertThat(StatefulAdminCore.formatErrorResponse("bad \"quote\""))
                .isEqualTo("{\"error\":\"bad \\\"quote\\\"\"}");
        assertThat(StatefulAdminCore.formatErrorResponse(null)).isEqualTo("{\"error\":\"\"}");
    }
}
