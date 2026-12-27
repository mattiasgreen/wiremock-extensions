package com.github.mattiasgreen.wiremock.common.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class QueryExprAndParserTest {

    @Test
    @DisplayName("QueryExpr variants evaluate boolean algebra accurately")
    void queryExprVariantsEvaluateAccurately() {
        Set<String> corpus = Set.of("orders", "kafka", "200");

        assertThat(QueryExpr.matchAll().evaluate(token -> false)).isTrue();
        assertThat(QueryExpr.matchNone().evaluate(token -> true)).isFalse();
        assertThat(new QueryExpr.Term("  ORDERS ").evaluate(corpus::contains)).isTrue();
        assertThat(new QueryExpr.Term("missing").evaluate(corpus::contains)).isFalse();
        assertThat(new QueryExpr.Not(new QueryExpr.Term("missing")).evaluate(corpus::contains))
                .isTrue();
        assertThat(new QueryExpr.Not(new QueryExpr.Term("orders")).evaluate(corpus::contains))
                .isFalse();

        QueryExpr andExpr = new QueryExpr.And(List.of(new QueryExpr.Term("orders"), new QueryExpr.Term("kafka")));
        assertThat(andExpr.evaluate(corpus::contains)).isTrue();
        assertThat(new QueryExpr.And(List.of()).evaluate(token -> false)).isTrue();

        QueryExpr orExpr = new QueryExpr.Or(List.of(new QueryExpr.Term("missing"), new QueryExpr.Term("200")));
        assertThat(orExpr.evaluate(corpus::contains)).isTrue();
        assertThat(new QueryExpr.Or(List.of()).evaluate(token -> true)).isFalse();
    }

    @Test
    @DisplayName("QueryExpr enforces non-null, non-blank, and defensive copy invariants")
    void queryExprEnforcesInvariants() {
        assertThatThrownBy(() -> new QueryExpr.Term("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> QueryExpr.matchAll().evaluate(null)).isInstanceOf(NullPointerException.class);

        List<QueryExpr> mutable = new ArrayList<>();
        mutable.add(new QueryExpr.Term("orders"));
        QueryExpr.And andExpr = new QueryExpr.And(mutable);
        QueryExpr.Or orExpr = new QueryExpr.Or(mutable);
        mutable.clear();

        assertThat(andExpr.children()).containsExactly(new QueryExpr.Term("orders"));
        assertThat(orExpr.children()).containsExactly(new QueryExpr.Term("orders"));
    }

    @Test
    @DisplayName("BooleanQueryParser builds expected ASTs for blank, OR, AND, and implicit-AND queries")
    void booleanQueryParserBuildsExpectedAsts() {
        assertThat(BooleanQueryParser.parse("")).isEqualTo(QueryExpr.matchAll());
        assertThat(BooleanQueryParser.parse("  \t\n ")).isEqualTo(QueryExpr.matchAll());
        assertThat(BooleanQueryParser.parse("OR")).isEqualTo(QueryExpr.matchNone());
        assertThat(BooleanQueryParser.parse("OR OR")).isEqualTo(QueryExpr.matchNone());
        assertThat(BooleanQueryParser.parse("AND")).isEqualTo(QueryExpr.matchAll());
        assertThat(BooleanQueryParser.parse("Orders")).isEqualTo(new QueryExpr.Term("orders"));

        assertThat(BooleanQueryParser.parse("orders payment"))
                .isEqualTo(new QueryExpr.And(List.of(new QueryExpr.Term("orders"), new QueryExpr.Term("payment"))));

        assertThat(BooleanQueryParser.parse("missing OR kafka AND dlq"))
                .isEqualTo(new QueryExpr.Or(List.of(
                        new QueryExpr.Term("missing"),
                        new QueryExpr.And(List.of(new QueryExpr.Term("kafka"), new QueryExpr.Term("dlq"))))));
    }
}
