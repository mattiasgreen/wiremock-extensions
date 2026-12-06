package com.github.mattiasgreen.wiremock.stateful.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.mattiasgreen.wiremock.stateful.ast.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

public final class StateEngine {

    private static final Map<String, String> JSON_HEADERS = Map.of("Content-Type", "application/json");

    public record ExecutionResult(
            int status,
            String body,
            Map<String, String> headers,
            @Nullable String entityType,
            @Nullable String matchedRoute,
            boolean invariantsPassed,
            @Nullable String invariantMessage) {
        public ExecutionResult(int status, String body, Map<String, String> headers) {
            this(status, body, headers, null, null, true, null);
        }
    }

    private final SessionStateStore stateStore = new SessionStateStore();
    private final Map<String, List<CompiledRule>> rulesByCorrelation = new ConcurrentHashMap<>();
    private final Map<String, List<AstModelDefinition>> modelsByCorrelation = new ConcurrentHashMap<>();
    private final List<CompiledRule> globalRules = new CopyOnWriteArrayList<>();
    private final List<AstModelDefinition> globalModels = new CopyOnWriteArrayList<>();
    private final AtomicLong idGenerator = new AtomicLong(100);

    private record CompiledRule(AstModelDefinition model, AstRuleDefinition rule, RouteMatcher matcher) {}

    private sealed interface BodyParseOutcome {
        record Empty() implements BodyParseOutcome {}

        record Parsed(JsonNode body) implements BodyParseOutcome {}

        record Invalid(ExecutionResult error) implements BodyParseOutcome {}
    }

    private sealed interface EntityOutcome {
        record None() implements EntityOutcome {}

        record Resolved(String entityId, ObjectNode entity) implements EntityOutcome {}

        record NotFound(ExecutionResult error) implements EntityOutcome {}
    }

    public void registerGlobalModel(AstModelDefinition model) {
        globalModels.add(model);
        for (AstRuleDefinition rule : model.rules()) {
            globalRules.add(new CompiledRule(
                    model,
                    rule,
                    new RouteMatcher(rule.route().method(), rule.route().pathPattern())));
        }
    }

    public void registerSessionModel(String correlationId, AstModelDefinition model) {
        modelsByCorrelation
                .computeIfAbsent(correlationId, k -> new CopyOnWriteArrayList<>())
                .add(model);
        List<CompiledRule> compiled = rulesByCorrelation.computeIfAbsent(correlationId, k -> new ArrayList<>());
        for (AstRuleDefinition rule : model.rules()) {
            compiled.add(new CompiledRule(
                    model,
                    rule,
                    new RouteMatcher(rule.route().method(), rule.route().pathPattern())));
        }
    }

    public List<AstModelDefinition> getAllModels() {
        Set<AstModelDefinition> distinct = new LinkedHashSet<>(globalModels);
        modelsByCorrelation.values().forEach(distinct::addAll);
        return List.copyOf(distinct);
    }

    public List<AstModelDefinition> getModelsForCorrelation(String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            return getAllModels();
        }
        List<AstModelDefinition> sessionModels = modelsByCorrelation.get(correlationId);
        if (sessionModels == null) {
            return List.copyOf(globalModels);
        }
        Set<AstModelDefinition> merged = new LinkedHashSet<>(globalModels);
        merged.addAll(sessionModels);
        return List.copyOf(merged);
    }

    public void clearSession(String correlationId) {
        rulesByCorrelation.remove(correlationId);
        modelsByCorrelation.remove(correlationId);
        stateStore.clearSession(correlationId);
    }

    public void clearAll() {
        rulesByCorrelation.clear();
        modelsByCorrelation.clear();
        globalRules.clear();
        globalModels.clear();
        stateStore.clearAll();
    }

    public SessionStateStore getStateStore() {
        return stateStore;
    }

    public @Nullable ExecutionResult execute(
            @Nullable String correlationId,
            String method,
            String path,
            @Nullable String requestBodyJson,
            Map<String, String> headers) {
        String effectiveCorrelation = (correlationId != null && !correlationId.isBlank()) ? correlationId : "DEFAULT";
        for (CompiledRule candidate : collectCandidateRules(effectiveCorrelation)) {
            Optional<Map<String, String>> matchResult = candidate.matcher().match(method, path);
            if (matchResult.isPresent()) {
                Map<String, String> pathParams = new HashMap<>(matchResult.get());
                return handleRuleExecution(
                        effectiveCorrelation, candidate.model(), candidate.rule(), pathParams, requestBodyJson);
            }
        }
        return null;
    }

    private List<CompiledRule> collectCandidateRules(String correlationId) {
        List<CompiledRule> candidateRules = new ArrayList<>();
        List<CompiledRule> sessionRules = rulesByCorrelation.get(correlationId);
        if (sessionRules != null) {
            candidateRules.addAll(sessionRules);
        }
        candidateRules.addAll(globalRules);
        return candidateRules;
    }

    private ExecutionResult handleRuleExecution(
            String correlationId,
            AstModelDefinition model,
            AstRuleDefinition rule,
            Map<String, String> pathParams,
            @Nullable String requestBodyJson) {
        BodyParseOutcome bodyOutcome = parseRequestBody(requestBodyJson);
        if (bodyOutcome instanceof BodyParseOutcome.Invalid invalid) {
            return invalid.error();
        }
        @Nullable JsonNode requestBody = bodyOutcome instanceof BodyParseOutcome.Parsed parsed ? parsed.body() : null;

        EntityOutcome entityOutcome = resolveOrCreateEntity(correlationId, model, rule, pathParams);
        if (entityOutcome instanceof EntityOutcome.NotFound notFound) {
            return notFound.error();
        }
        if (entityOutcome instanceof EntityOutcome.None) {
            Optional<ExecutionResult> invariantFailure = evaluateInvariants(model, rule, null, pathParams);
            if (invariantFailure.isPresent()) {
                return invariantFailure.get();
            }
            return buildSuccessResponse(model, rule, null, null);
        }
        EntityOutcome.Resolved resolved = (EntityOutcome.Resolved) entityOutcome;

        Optional<ExecutionResult> invariantFailure = evaluateInvariants(model, rule, resolved.entity(), pathParams);
        if (invariantFailure.isPresent()) {
            return invariantFailure.get();
        }

        AstMutator.MutationResult mutationResult = applyMutations(rule, resolved.entity(), requestBody, pathParams);
        stateStore.putEntity(correlationId, model.entity(), resolved.entityId(), mutationResult.entity());

        return buildSuccessResponse(model, rule, mutationResult.entity(), mutationResult.affectedItem());
    }

    private BodyParseOutcome parseRequestBody(@Nullable String requestBodyJson) {
        if (requestBodyJson == null || requestBodyJson.isBlank()) {
            return new BodyParseOutcome.Empty();
        }
        try {
            return new BodyParseOutcome.Parsed(AstJson.readTree(requestBodyJson));
        } catch (JsonProcessingException e) {
            return new BodyParseOutcome.Invalid(
                    new ExecutionResult(400, "{\"error\":\"Invalid JSON request body\"}", JSON_HEADERS));
        }
    }

    private EntityOutcome resolveOrCreateEntity(
            String correlationId, AstModelDefinition model, AstRuleDefinition rule, Map<String, String> pathParams) {
        String idParam = model.idPathParam();
        boolean isCreateRule = rule.route().method().equalsIgnoreCase("POST") && !pathParams.containsKey(idParam);
        String entityId = pathParams.get(idParam);
        if (isCreateRule && entityId == null) {
            entityId = model.idPrefix() + idGenerator.incrementAndGet();
            pathParams.put(idParam, entityId);
        }
        if (entityId == null) {
            return new EntityOutcome.None();
        }
        return loadOrInitializeEntity(correlationId, model.entity(), entityId, isCreateRule);
    }

    private EntityOutcome loadOrInitializeEntity(
            String correlationId, String entityType, String entityId, boolean isCreateRule) {
        Optional<ObjectNode> existing = stateStore.getEntity(correlationId, entityType, entityId);
        if (existing.isPresent()) {
            return new EntityOutcome.Resolved(entityId, existing.get());
        }
        if (isCreateRule) {
            ObjectNode entity = AstJson.createObjectNode();
            entity.put("id", entityId);
            stateStore.putEntity(correlationId, entityType, entityId, entity);
            return new EntityOutcome.Resolved(entityId, entity);
        }
        return new EntityOutcome.NotFound(new ExecutionResult(
                404, "{\"error\":\"" + entityType + " not found with id: " + entityId + "\"}", JSON_HEADERS));
    }

    private Optional<ExecutionResult> evaluateInvariants(
            AstModelDefinition model,
            AstRuleDefinition rule,
            @Nullable ObjectNode entity,
            Map<String, String> pathParams) {
        String matchedRoute = rule.route().method() + " " + rule.route().pathPattern();
        for (AstInvariant inv : rule.invariants()) {
            if (!AstEvaluator.evaluate(inv.condition(), entity, pathParams)) {
                String errorJson = "{\"status\":" + inv.failStatus() + ",\"error\":\"" + inv.failMessage() + "\"}";
                return Optional.of(new ExecutionResult(
                        inv.failStatus(),
                        errorJson,
                        JSON_HEADERS,
                        model.entity(),
                        matchedRoute,
                        false,
                        inv.failMessage()));
            }
        }
        return Optional.empty();
    }

    private AstMutator.MutationResult applyMutations(
            AstRuleDefinition rule,
            ObjectNode initialEntity,
            @Nullable JsonNode requestBody,
            Map<String, String> pathParams) {
        ObjectNode entity = initialEntity;
        @Nullable JsonNode lastAffectedItem = null;
        for (AstMutation mutation : rule.mutations()) {
            AstMutator.MutationResult res = AstMutator.apply(mutation, entity, requestBody, pathParams, idGenerator);
            entity = res.entity();
            if (res.affectedItem() != null) {
                lastAffectedItem = res.affectedItem();
            }
        }
        return new AstMutator.MutationResult(entity, lastAffectedItem);
    }

    private ExecutionResult buildSuccessResponse(
            AstModelDefinition model,
            AstRuleDefinition rule,
            @Nullable ObjectNode entity,
            @Nullable JsonNode lastAffectedItem) {
        AstResponse responseSpec = rule.response();
        String responseBody = formatResponseBody(responseSpec.source(), entity, lastAffectedItem);

        Map<String, String> responseHeaders = new HashMap<>(responseSpec.headers());
        if (!responseHeaders.containsKey("Content-Type") && !responseBody.isEmpty()) {
            responseHeaders.put("Content-Type", "application/json");
        }

        return new ExecutionResult(
                responseSpec.status(),
                responseBody,
                Collections.unmodifiableMap(responseHeaders),
                model.entity(),
                rule.route().method() + " " + rule.route().pathPattern(),
                true,
                null);
    }

    private String formatResponseBody(
            AstResponseSource source, @Nullable ObjectNode entity, @Nullable JsonNode affectedItem) {
        return switch (source) {
            case AstResponseSource.Entity ignored -> serializeOrEmptyObject(entity);
            case AstResponseSource.LastAppendedItem ignored -> serializeOrEmptyObject(affectedItem);
            case AstResponseSource.UpdatedItem ignored -> serializeOrEmptyObject(affectedItem);
            case AstResponseSource.SubPath subPath -> formatSubPath(entity, subPath.path());
            case AstResponseSource.Empty ignored -> "";
        };
    }

    private static String serializeOrEmptyObject(@Nullable JsonNode node) {
        return node != null ? node.toString() : "{}";
    }

    private static String formatSubPath(@Nullable ObjectNode entity, String path) {
        if (entity != null && entity.has(path)) {
            return entity.get(path).toString();
        }
        return "[]";
    }
}
