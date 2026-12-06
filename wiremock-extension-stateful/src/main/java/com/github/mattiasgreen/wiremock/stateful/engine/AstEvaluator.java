package com.github.mattiasgreen.wiremock.stateful.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.github.mattiasgreen.wiremock.stateful.ast.AstExpression;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

public final class AstEvaluator {

    private AstEvaluator() {}

    public static boolean evaluate(
            AstExpression expression, @Nullable JsonNode context, Map<String, String> pathParams) {
        Object val = evaluateExpression(expression, context, pathParams);
        if (val instanceof Boolean b) {
            return b;
        }
        return val != null;
    }

    public static @Nullable Object evaluateExpression(
            AstExpression expression, @Nullable JsonNode context, Map<String, String> pathParams) {
        return switch (expression) {
            case AstExpression.FieldRef fieldRef -> extractValue(context, fieldRef.path());
            case AstExpression.Literal literal -> literal.value();
            case AstExpression.CollectionSize collectionSize -> evaluateCollectionSize(context, collectionSize.path());
            case AstExpression.BinaryOp binaryOp -> evaluateBinaryOp(binaryOp, context, pathParams);
            case AstExpression.CollectionAllMatch allMatch -> evaluateCollectionAllMatch(allMatch, context, pathParams);
            case AstExpression.CollectionAnyMatch anyMatch -> evaluateCollectionAnyMatch(anyMatch, context, pathParams);
        };
    }

    private static int evaluateCollectionSize(@Nullable JsonNode context, String path) {
        return extractJsonNode(context, path)
                .filter(JsonNode::isArray)
                .map(JsonNode::size)
                .orElse(0);
    }

    private static boolean evaluateBinaryOp(
            AstExpression.BinaryOp binaryOp, @Nullable JsonNode context, Map<String, String> pathParams) {
        Object left = evaluateExpression(binaryOp.left(), context, pathParams);
        Object right = evaluateExpression(binaryOp.right(), context, pathParams);
        return compare(binaryOp.operator(), left, right);
    }

    private static boolean evaluateCollectionAllMatch(
            AstExpression.CollectionAllMatch allMatch, @Nullable JsonNode context, Map<String, String> pathParams) {
        Optional<JsonNode> nodeOpt = extractJsonNode(context, allMatch.collectionPath());
        if (nodeOpt.isEmpty() || !nodeOpt.get().isArray() || nodeOpt.get().isEmpty()) {
            return true;
        }
        ArrayNode arrayNode = (ArrayNode) nodeOpt.get();
        for (Iterator<JsonNode> it = arrayNode.elements(); it.hasNext(); ) {
            if (!evaluate(allMatch.predicate(), it.next(), pathParams)) {
                return false;
            }
        }
        return true;
    }

    private static boolean evaluateCollectionAnyMatch(
            AstExpression.CollectionAnyMatch anyMatch, @Nullable JsonNode context, Map<String, String> pathParams) {
        Optional<JsonNode> nodeOpt = extractJsonNode(context, anyMatch.collectionPath());
        if (nodeOpt.isEmpty() || !nodeOpt.get().isArray() || nodeOpt.get().isEmpty()) {
            return false;
        }
        ArrayNode arrayNode = (ArrayNode) nodeOpt.get();
        for (Iterator<JsonNode> it = arrayNode.elements(); it.hasNext(); ) {
            if (evaluate(anyMatch.predicate(), it.next(), pathParams)) {
                return true;
            }
        }
        return false;
    }

    private static Optional<JsonNode> extractJsonNode(@Nullable JsonNode context, @Nullable String path) {
        if (context == null || path == null) {
            return Optional.empty();
        }
        String[] parts = path.split("\\.");
        JsonNode current = context;
        for (String part : parts) {
            if (part.equals("item") || part.equals("entity")) {
                continue;
            }
            if (current == null || !current.has(part)) {
                return Optional.empty();
            }
            current = current.get(part);
        }
        return Optional.ofNullable(current);
    }

    private static @Nullable Object extractValue(@Nullable JsonNode context, @Nullable String path) {
        Optional<JsonNode> nodeOpt = extractJsonNode(context, path);
        if (nodeOpt.isEmpty() || nodeOpt.get().isNull()) {
            return null;
        }
        JsonNode node = nodeOpt.get();
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isFloatingPointNumber()) {
            return node.asDouble();
        }
        return node.asText();
    }

    private static boolean compare(AstExpression.Operator operator, @Nullable Object left, @Nullable Object right) {
        return switch (operator) {
            case EQUALS -> Objects.equals(normalize(left), normalize(right));
            case NOT_EQUALS -> !Objects.equals(normalize(left), normalize(right));
            case GREATER_THAN, GREATER_THAN_OR_EQUAL, LESS_THAN, LESS_THAN_OR_EQUAL -> compareNumbers(
                    operator, left, right);
        };
    }

    private static boolean compareNumbers(
            AstExpression.Operator operator, @Nullable Object left, @Nullable Object right) {
        if (!(left instanceof Number numLeft) || !(right instanceof Number numRight)) {
            return false;
        }
        double dLeft = numLeft.doubleValue();
        double dRight = numRight.doubleValue();
        return switch (operator) {
            case GREATER_THAN -> dLeft > dRight;
            case GREATER_THAN_OR_EQUAL -> dLeft >= dRight;
            case LESS_THAN -> dLeft < dRight;
            case LESS_THAN_OR_EQUAL -> dLeft <= dRight;
            case EQUALS, NOT_EQUALS -> false;
        };
    }

    private static @Nullable Object normalize(@Nullable Object val) {
        if (val instanceof Number n) {
            return n.doubleValue();
        }
        return val;
    }
}
