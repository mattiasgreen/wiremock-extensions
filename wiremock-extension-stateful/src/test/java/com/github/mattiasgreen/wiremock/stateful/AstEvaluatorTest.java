package com.github.mattiasgreen.wiremock.stateful;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.mattiasgreen.wiremock.stateful.ast.AstExpression;
import com.github.mattiasgreen.wiremock.stateful.ast.AstJson;
import com.github.mattiasgreen.wiremock.stateful.engine.AstEvaluator;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AstEvaluatorTest {

    @Test
    void evaluatesFieldRefAcrossTypesAndPaths() throws Exception {
        JsonNode context = AstJson.readTree(
                """
                {
                  "status": "OPEN",
                  "active": true,
                  "count": 42,
                  "ratio": 3.5,
                  "empty": null,
                  "nested": { "flag": false, "label": "inner" },
                  "meta": { "k": "v" }
                }
                """);

        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("status"), context, Map.of()))
                .isEqualTo("OPEN");
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("entity.active"), context, Map.of()))
                .isEqualTo(true);
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("item.count"), context, Map.of()))
                .isEqualTo(42L);
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("ratio"), context, Map.of()))
                .isEqualTo(3.5d);
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("empty"), context, Map.of()))
                .isNull();
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("nested.flag"), context, Map.of()))
                .isEqualTo(false);
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("nested.label"), context, Map.of()))
                .isEqualTo("inner");
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("meta"), context, Map.of()))
                .isEqualTo("");
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("missing.path"), context, Map.of()))
                .isNull();
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.FieldRef("status"), null, Map.of()))
                .isNull();
    }

    @Test
    void evaluateCoercesBooleansAndNullability() throws Exception {
        JsonNode context = AstJson.readTree("{\"flagTrue\":true,\"flagFalse\":false,\"text\":\"ok\",\"nil\":null}");

        assertThat(AstEvaluator.evaluate(new AstExpression.FieldRef("flagTrue"), context, Map.of()))
                .isTrue();
        assertThat(AstEvaluator.evaluate(new AstExpression.FieldRef("flagFalse"), context, Map.of()))
                .isFalse();
        assertThat(AstEvaluator.evaluate(new AstExpression.FieldRef("text"), context, Map.of()))
                .isTrue();
        assertThat(AstEvaluator.evaluate(new AstExpression.FieldRef("nil"), context, Map.of()))
                .isFalse();
        assertThat(AstEvaluator.evaluate(new AstExpression.Literal(null), context, Map.of()))
                .isFalse();
        assertThat(AstEvaluator.evaluate(new AstExpression.Literal("non-null"), context, Map.of()))
                .isTrue();
    }

    @Test
    void evaluatesCollectionSize() throws Exception {
        JsonNode context = AstJson.readTree("{\"tasks\":[1,2,3],\"empty\":[],\"notArray\":\"x\"}");

        assertThat(AstEvaluator.evaluateExpression(new AstExpression.CollectionSize("tasks"), context, Map.of()))
                .isEqualTo(3);
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.CollectionSize("empty"), context, Map.of()))
                .isEqualTo(0);
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.CollectionSize("notArray"), context, Map.of()))
                .isEqualTo(0);
        assertThat(AstEvaluator.evaluateExpression(new AstExpression.CollectionSize("missing"), context, Map.of()))
                .isEqualTo(0);
    }

    @Test
    void evaluatesAllBinaryComparisonOperatorsAndBoundaries() throws Exception {
        JsonNode context = AstJson.readTree("{\"n\":10,\"s\":\"abc\"}");

        // EQUALS & NOT_EQUALS with numeric normalization
        assertThat(evalBinOp(AstExpression.Operator.EQUALS, new AstExpression.FieldRef("n"), 10.0d, context))
                .isTrue();
        assertThat(evalBinOp(AstExpression.Operator.EQUALS, new AstExpression.FieldRef("n"), 11, context))
                .isFalse();
        assertThat(evalBinOp(AstExpression.Operator.NOT_EQUALS, new AstExpression.FieldRef("s"), "xyz", context))
                .isTrue();
        assertThat(evalBinOp(AstExpression.Operator.NOT_EQUALS, new AstExpression.FieldRef("s"), "abc", context))
                .isFalse();

        // GREATER_THAN
        assertThat(evalBinOp(AstExpression.Operator.GREATER_THAN, new AstExpression.FieldRef("n"), 9, context))
                .isTrue();
        assertThat(evalBinOp(AstExpression.Operator.GREATER_THAN, new AstExpression.FieldRef("n"), 10, context))
                .isFalse();

        // GREATER_THAN_OR_EQUAL
        assertThat(evalBinOp(
                        AstExpression.Operator.GREATER_THAN_OR_EQUAL, new AstExpression.FieldRef("n"), 10, context))
                .isTrue();
        assertThat(evalBinOp(
                        AstExpression.Operator.GREATER_THAN_OR_EQUAL, new AstExpression.FieldRef("n"), 11, context))
                .isFalse();

        // LESS_THAN
        assertThat(evalBinOp(AstExpression.Operator.LESS_THAN, new AstExpression.FieldRef("n"), 11, context))
                .isTrue();
        assertThat(evalBinOp(AstExpression.Operator.LESS_THAN, new AstExpression.FieldRef("n"), 10, context))
                .isFalse();

        // LESS_THAN_OR_EQUAL
        assertThat(evalBinOp(AstExpression.Operator.LESS_THAN_OR_EQUAL, new AstExpression.FieldRef("n"), 10, context))
                .isTrue();
        assertThat(evalBinOp(AstExpression.Operator.LESS_THAN_OR_EQUAL, new AstExpression.FieldRef("n"), 9, context))
                .isFalse();

        // Non-numeric operands on numeric comparisons return false
        assertThat(evalBinOp(AstExpression.Operator.GREATER_THAN, new AstExpression.FieldRef("s"), 10, context))
                .isFalse();
        assertThat(evalBinOp(AstExpression.Operator.LESS_THAN, new AstExpression.FieldRef("n"), "10", context))
                .isFalse();
    }

    @Test
    void evaluatesCollectionAllMatchAndAnyMatch() throws Exception {
        JsonNode context = AstJson.readTree(
                """
                {
                  "allDone": [{"status":"DONE"},{"status":"DONE"}],
                  "mixed": [{"status":"DONE"},{"status":"PENDING"}],
                  "noneDone": [{"status":"PENDING"}],
                  "empty": [],
                  "notArray": "nope"
                }
                """);
        AstExpression isDone = new AstExpression.BinaryOp(
                AstExpression.Operator.EQUALS,
                new AstExpression.FieldRef("item.status"),
                new AstExpression.Literal("DONE"));

        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAllMatch("allDone", isDone), context, Map.of()))
                .isTrue();
        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAllMatch("mixed", isDone), context, Map.of()))
                .isFalse();
        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAllMatch("empty", isDone), context, Map.of()))
                .isTrue();
        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAllMatch("notArray", isDone), context, Map.of()))
                .isTrue();
        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAllMatch("missing", isDone), context, Map.of()))
                .isTrue();

        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAnyMatch("mixed", isDone), context, Map.of()))
                .isTrue();
        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAnyMatch("noneDone", isDone), context, Map.of()))
                .isFalse();
        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAnyMatch("empty", isDone), context, Map.of()))
                .isFalse();
        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAnyMatch("notArray", isDone), context, Map.of()))
                .isFalse();
        assertThat(AstEvaluator.evaluate(new AstExpression.CollectionAnyMatch("missing", isDone), context, Map.of()))
                .isFalse();
    }

    private static boolean evalBinOp(
            AstExpression.Operator op, AstExpression left, Object rightLiteral, JsonNode context) {
        return AstEvaluator.evaluate(
                new AstExpression.BinaryOp(op, left, new AstExpression.Literal(rightLiteral)), context, Map.of());
    }
}
