package com.github.mattiasgreen.wiremock.stateful.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.mattiasgreen.wiremock.stateful.ast.AstJson;
import com.github.mattiasgreen.wiremock.stateful.ast.AstModelDefinition;
import java.util.Locale;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

public final class StatefulAdminCore {

    public static final String DEFAULT_CORRELATION_ID = "DEFAULT";

    private StatefulAdminCore() {}

    public sealed interface RegistrationOutcome {
        record Valid(String correlationId, AstModelDefinition model) implements RegistrationOutcome {}

        record Invalid(String errorMessage) implements RegistrationOutcome {}
    }

    public static RegistrationOutcome parseRegistration(
            @Nullable String requestBody, @Nullable String headerCorrelationId) {
        if (requestBody == null || requestBody.isBlank()) {
            return new RegistrationOutcome.Invalid("Request body cannot be empty");
        }
        try {
            JsonNode rootNode = AstJson.readTree(requestBody);
            if (isWrappedModel(rootNode)) {
                Optional<String> bodyCorrelationId = extractBodyCorrelationId(rootNode);
                AstModelDefinition model = AstJson.treeToValue(rootNode.get("model"), AstModelDefinition.class);
                return new RegistrationOutcome.Valid(
                        resolveCorrelationId(headerCorrelationId, bodyCorrelationId), model);
            }
            AstModelDefinition model = AstJson.fromJson(requestBody, AstModelDefinition.class);
            return new RegistrationOutcome.Valid(resolveCorrelationId(headerCorrelationId, Optional.empty()), model);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return new RegistrationOutcome.Invalid("Failed to register stateful model: " + e.getMessage());
        }
    }

    public static String formatRegisteredResponse(String correlationId, AstModelDefinition model) {
        return String.format(
                Locale.ROOT,
                "{\"status\":\"REGISTERED\",\"correlationId\":\"%s\",\"entity\":\"%s\",\"rulesCount\":%d}",
                correlationId,
                model.entity(),
                model.rules().size());
    }

    public static String formatClearedSessionResponse(String correlationId) {
        return "{\"status\":\"CLEARED\",\"correlationId\":\"" + correlationId + "\"}";
    }

    public static String formatErrorResponse(@Nullable String message) {
        String safeMessage = message == null ? "" : message.replace("\"", "\\\"");
        return "{\"error\":\"" + safeMessage + "\"}";
    }

    private static boolean isWrappedModel(@Nullable JsonNode rootNode) {
        return rootNode != null
                && rootNode.has("model")
                && rootNode.get("model").isObject();
    }

    private static Optional<String> extractBodyCorrelationId(JsonNode rootNode) {
        return rootNode.has("correlationId")
                ? Optional.of(rootNode.get("correlationId").asText())
                : Optional.empty();
    }

    private static String resolveCorrelationId(
            @Nullable String headerCorrelationId, Optional<String> bodyCorrelationId) {
        if (headerCorrelationId != null && !headerCorrelationId.isBlank()) {
            return headerCorrelationId;
        }
        if (bodyCorrelationId.isPresent() && !bodyCorrelationId.get().isBlank()) {
            return bodyCorrelationId.get();
        }
        return DEFAULT_CORRELATION_ID;
    }
}
