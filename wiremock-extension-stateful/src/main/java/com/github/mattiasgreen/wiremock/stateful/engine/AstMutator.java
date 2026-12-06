package com.github.mattiasgreen.wiremock.stateful.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.mattiasgreen.wiremock.stateful.ast.AstJson;
import com.github.mattiasgreen.wiremock.stateful.ast.AstMutation;
import com.github.mattiasgreen.wiremock.stateful.ast.AstValueSource;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

public final class AstMutator {

    private AstMutator() {}

    public record MutationResult(ObjectNode entity, @Nullable JsonNode affectedItem) {}

    public static MutationResult apply(
            AstMutation mutation,
            ObjectNode entity,
            @Nullable JsonNode requestBody,
            Map<String, String> pathParams,
            AtomicLong idGenerator) {
        return switch (mutation) {
            case AstMutation.InitEntity init -> applyInitEntity(init, entity, pathParams);
            case AstMutation.SetField setField -> applySetField(setField, entity, requestBody, pathParams, idGenerator);
            case AstMutation.AppendToList append -> applyAppendToList(
                    append, entity, requestBody, pathParams, idGenerator);
            case AstMutation.UpdateListItem update -> applyUpdateListItem(
                    update, entity, requestBody, pathParams, idGenerator);
        };
    }

    private static MutationResult applyInitEntity(
            AstMutation.InitEntity init, ObjectNode entity, Map<String, String> pathParams) {
        String entityId = pathParams.get(init.idParam());
        if (entityId != null) {
            entity.put("id", entityId);
        }
        init.defaultFields().forEach((k, v) -> entity.set(k, AstJson.valueToTree(v)));
        return new MutationResult(entity, entity);
    }

    private static MutationResult applySetField(
            AstMutation.SetField setField,
            ObjectNode entity,
            @Nullable JsonNode requestBody,
            Map<String, String> pathParams,
            AtomicLong idGenerator) {
        JsonNode valNode = resolveValueSource(setField.value(), requestBody, pathParams, idGenerator);
        entity.set(setField.path(), valNode);
        return new MutationResult(entity, entity);
    }

    private static MutationResult applyAppendToList(
            AstMutation.AppendToList append,
            ObjectNode entity,
            @Nullable JsonNode requestBody,
            Map<String, String> pathParams,
            AtomicLong idGenerator) {
        ArrayNode listNode = getOrCreateArray(entity, append.collectionPath());
        JsonNode itemNode = resolveValueSource(append.item(), requestBody, pathParams, idGenerator);
        listNode.add(itemNode);
        return new MutationResult(entity, itemNode);
    }

    private static ArrayNode getOrCreateArray(ObjectNode entity, String collectionPath) {
        JsonNode existing = entity.get(collectionPath);
        if (existing != null && existing.isArray()) {
            return (ArrayNode) existing;
        }
        return entity.putArray(collectionPath);
    }

    private static MutationResult applyUpdateListItem(
            AstMutation.UpdateListItem update,
            ObjectNode entity,
            @Nullable JsonNode requestBody,
            Map<String, String> pathParams,
            AtomicLong idGenerator) {
        JsonNode collection = entity.get(update.collectionPath());
        if (collection == null || !collection.isArray()) {
            return new MutationResult(entity, null);
        }
        String expectedId = pathParams.get(update.idParam());
        if (expectedId == null) {
            return new MutationResult(entity, null);
        }
        Optional<ObjectNode> matched = findListItem((ArrayNode) collection, update.idField(), expectedId);
        if (matched.isEmpty()) {
            return new MutationResult(entity, null);
        }
        JsonNode valNode = resolveValueSource(update.value(), requestBody, pathParams, idGenerator);
        matched.get().set(update.targetField(), valNode);
        return new MutationResult(entity, matched.get());
    }

    private static Optional<ObjectNode> findListItem(ArrayNode array, String idField, String expectedId) {
        for (Iterator<JsonNode> it = array.elements(); it.hasNext(); ) {
            JsonNode element = it.next();
            if (element.isObject()
                    && element.has(idField)
                    && element.get(idField).asText().equals(expectedId)) {
                return Optional.of((ObjectNode) element);
            }
        }
        return Optional.empty();
    }

    private static JsonNode resolveValueSource(
            AstValueSource source,
            @Nullable JsonNode requestBody,
            Map<String, String> pathParams,
            AtomicLong idGenerator) {
        return switch (source) {
            case AstValueSource.RequestBody ignored -> requestBody != null
                    ? requestBody.deepCopy()
                    : AstJson.createObjectNode();
            case AstValueSource.RequestBodyWithGeneratedId withId -> copyWithGeneratedId(
                    withId, requestBody, idGenerator);
            case AstValueSource.LiteralValue literal -> AstJson.valueToTree(literal.value());
            case AstValueSource.PathParam pathParam -> {
                String paramValue = pathParams.get(pathParam.paramName());
                yield paramValue != null ? AstJson.valueToTree(paramValue) : NullNode.getInstance();
            }
        };
    }

    private static ObjectNode copyWithGeneratedId(
            AstValueSource.RequestBodyWithGeneratedId withId, @Nullable JsonNode requestBody, AtomicLong idGenerator) {
        ObjectNode node = (requestBody != null && requestBody.isObject())
                ? ((ObjectNode) requestBody).deepCopy()
                : AstJson.createObjectNode();
        if (!node.has(withId.idField())) {
            String generatedId = withId.idPrefix() + idGenerator.incrementAndGet();
            node.put(withId.idField(), generatedId);
        }
        return node;
    }
}
