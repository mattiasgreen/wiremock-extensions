package com.github.mattiasgreen.wiremock.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class BooleanQueryEvaluatorTest {

    @Test
    @DisplayName("Null or blank queries match unconditionally")
    void nullOrBlankQueriesMatchUnconditionally() {
        assertThat(BooleanQueryEvaluator.evaluate(null, token -> false)).isTrue();
        assertThat(BooleanQueryEvaluator.evaluate("", token -> false)).isTrue();
        assertThat(BooleanQueryEvaluator.evaluate("   \t\n ", token -> false)).isTrue();
    }

    @Test
    @DisplayName("Null predicate throws NullPointerException for non-blank query")
    void nullPredicateThrowsForNonBlankQuery() {
        assertThatThrownBy(() -> BooleanQueryEvaluator.evaluate("orders", null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("Supports implicit whitespace AND and explicit AND with case-insensitive lowercasing")
    void supportsImplicitAndExplicitAnd() {
        Set<String> corpus = Set.of("orders", "payment", "200");

        assertThat(BooleanQueryEvaluator.evaluate("ORDERS payment", corpus::contains))
                .isTrue();
        assertThat(BooleanQueryEvaluator.evaluate("orders AND PAYMENT AND 200", corpus::contains))
                .isTrue();
        assertThat(BooleanQueryEvaluator.evaluate("orders AND missing", corpus::contains))
                .isFalse();
        assertThat(BooleanQueryEvaluator.evaluate("orders missing", corpus::contains))
                .isFalse();
    }

    @Test
    @DisplayName("Supports OR branches and ignores empty OR/AND segments")
    void supportsOrBranchesAndEmptySegments() {
        Set<String> corpus = Set.of("kafka", "dlq");

        assertThat(BooleanQueryEvaluator.evaluate("missing OR kafka", corpus::contains))
                .isTrue();
        assertThat(BooleanQueryEvaluator.evaluate("missing or kafka AND dlq", corpus::contains))
                .isTrue();
        assertThat(BooleanQueryEvaluator.evaluate("missing OR absent", corpus::contains))
                .isFalse();
        assertThat(BooleanQueryEvaluator.evaluate("OR kafka OR", corpus::contains))
                .isTrue();
        assertThat(BooleanQueryEvaluator.evaluate("AND kafka AND", corpus::contains))
                .isTrue();
        assertThat(BooleanQueryEvaluator.evaluate("OR", corpus::contains)).isFalse();
    }
}
