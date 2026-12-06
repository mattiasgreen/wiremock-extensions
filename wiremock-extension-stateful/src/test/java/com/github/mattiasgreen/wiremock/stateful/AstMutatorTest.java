package com.github.mattiasgreen.wiremock.stateful;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.mattiasgreen.wiremock.stateful.ast.AstJson;
import com.github.mattiasgreen.wiremock.stateful.ast.AstMutation;
import com.github.mattiasgreen.wiremock.stateful.ast.AstValueSource;
import com.github.mattiasgreen.wiremock.stateful.engine.AstMutator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class AstMutatorTest {

    @Test
    void initEntitySetsIdWhenPresentAndPopulatesDefaultFields() {
        ObjectNode entity = AstJson.createObjectNode();
        AstMutation.InitEntity init = new AstMutation.InitEntity("caseId", Map.of("status", "OPEN", "priority", 1));

        AstMutator.MutationResult result =
                AstMutator.apply(init, entity, null, Map.of("caseId", "case-42"), new AtomicLong(1));

        assertThat(result.entity().get("id").asText()).isEqualTo("case-42");
        assertThat(result.entity().get("status").asText()).isEqualTo("OPEN");
        assertThat(result.entity().get("priority").asInt()).isEqualTo(1);
        assertThat(result.affectedItem()).isSameAs(entity);

        ObjectNode entityWithoutId = AstJson.createObjectNode();
        AstMutator.apply(init, entityWithoutId, null, Map.of(), new AtomicLong(1));
        assertThat(entityWithoutId.has("id")).isFalse();
        assertThat(entityWithoutId.get("status").asText()).isEqualTo("OPEN");
    }

    @Test
    void setFieldResolvesAllValueSources() throws Exception {
        ObjectNode entity = AstJson.createObjectNode();
        AtomicLong idGen = new AtomicLong(10);
        JsonNode body = AstJson.readTree("{\"title\":\"Original\"}");

        AstMutator.apply(
                new AstMutation.SetField("literal", new AstValueSource.LiteralValue("hello")),
                entity,
                body,
                Map.of(),
                idGen);
        assertThat(entity.get("literal").asText()).isEqualTo("hello");

        AstMutator.apply(
                new AstMutation.SetField("paramVal", new AstValueSource.PathParam("userId")),
                entity,
                body,
                Map.of("userId", "u-9"),
                idGen);
        assertThat(entity.get("paramVal").asText()).isEqualTo("u-9");

        AstMutator.apply(
                new AstMutation.SetField("payload", new AstValueSource.RequestBody()), entity, body, Map.of(), idGen);
        assertThat(entity.get("payload").get("title").asText()).isEqualTo("Original");

        AstMutator.apply(
                new AstMutation.SetField("emptyPayload", new AstValueSource.RequestBody()),
                entity,
                null,
                Map.of(),
                idGen);
        assertThat(entity.get("emptyPayload").isObject()).isTrue();
        assertThat(entity.get("emptyPayload").size()).isZero();

        AstMutator.apply(
                new AstMutation.SetField("generated", new AstValueSource.RequestBodyWithGeneratedId("id", "item-")),
                entity,
                body,
                Map.of(),
                idGen);
        assertThat(entity.get("generated").get("id").asText()).isEqualTo("item-11");

        JsonNode bodyWithExistingId = AstJson.readTree("{\"id\":\"custom-1\",\"title\":\"Keep\"}");
        AstMutator.apply(
                new AstMutation.SetField("preserved", new AstValueSource.RequestBodyWithGeneratedId("id", "item-")),
                entity,
                bodyWithExistingId,
                Map.of(),
                idGen);
        assertThat(entity.get("preserved").get("id").asText()).isEqualTo("custom-1");

        JsonNode nonObjectBody = AstJson.readTree("[1,2]");
        AstMutator.apply(
                new AstMutation.SetField("fromArray", new AstValueSource.RequestBodyWithGeneratedId("id", "gen-")),
                entity,
                nonObjectBody,
                Map.of(),
                idGen);
        assertThat(entity.get("fromArray").get("id").asText()).isEqualTo("gen-12");
    }

    @Test
    void appendToListCreatesArrayWhenMissingOrNonArray() throws Exception {
        ObjectNode entity = (ObjectNode) AstJson.readTree("{\"tasks\":\"not-an-array\"}");
        AtomicLong idGen = new AtomicLong(1);

        AstMutator.MutationResult first = AstMutator.apply(
                new AstMutation.AppendToList("tasks", new AstValueSource.LiteralValue("t1")),
                entity,
                null,
                Map.of(),
                idGen);
        assertThat(entity.get("tasks").isArray()).isTrue();
        assertThat(entity.get("tasks").size()).isEqualTo(1);
        assertThat(first.affectedItem().asText()).isEqualTo("t1");

        AstMutator.apply(
                new AstMutation.AppendToList("tasks", new AstValueSource.LiteralValue("t2")),
                entity,
                null,
                Map.of(),
                idGen);
        assertThat(entity.get("tasks").size()).isEqualTo(2);
    }

    @Test
    void updateListItemHandlesMatchingMissingAndNonArrayCollections() throws Exception {
        ObjectNode entity = (ObjectNode)
                AstJson.readTree(
                        """
                {
                  "tasks": [
                    "non-object-entry",
                    {"other": "no-id"},
                    {"id": "t-1", "status": "OPEN"},
                    {"id": "t-2", "status": "OPEN"}
                  ],
                  "scalar": "x"
                }
                """);
        AtomicLong idGen = new AtomicLong(1);

        AstMutator.MutationResult updated = AstMutator.apply(
                new AstMutation.UpdateListItem(
                        "tasks", "id", "taskId", "status", new AstValueSource.LiteralValue("DONE")),
                entity,
                null,
                Map.of("taskId", "t-2"),
                idGen);
        assertThat(updated.affectedItem()).isNotNull();
        assertThat(updated.affectedItem().get("id").asText()).isEqualTo("t-2");
        assertThat(updated.affectedItem().get("status").asText()).isEqualTo("DONE");

        AstMutator.MutationResult notFound = AstMutator.apply(
                new AstMutation.UpdateListItem(
                        "tasks", "id", "taskId", "status", new AstValueSource.LiteralValue("DONE")),
                entity,
                null,
                Map.of("taskId", "t-999"),
                idGen);
        assertThat(notFound.affectedItem()).isNull();

        AstMutator.MutationResult missingCollection = AstMutator.apply(
                new AstMutation.UpdateListItem(
                        "missing", "id", "taskId", "status", new AstValueSource.LiteralValue("DONE")),
                entity,
                null,
                Map.of("taskId", "t-1"),
                idGen);
        assertThat(missingCollection.affectedItem()).isNull();

        AstMutator.MutationResult nonArrayCollection = AstMutator.apply(
                new AstMutation.UpdateListItem(
                        "scalar", "id", "taskId", "status", new AstValueSource.LiteralValue("DONE")),
                entity,
                null,
                Map.of("taskId", "t-1"),
                idGen);
        assertThat(nonArrayCollection.affectedItem()).isNull();
    }
}
