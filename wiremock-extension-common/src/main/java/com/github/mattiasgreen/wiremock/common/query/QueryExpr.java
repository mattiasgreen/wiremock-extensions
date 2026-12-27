package com.github.mattiasgreen.wiremock.common.query;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Pure algebraic data type representing a parsed boolean search query expression.
 */
public sealed interface QueryExpr
        permits QueryExpr.MatchAll, QueryExpr.MatchNone, QueryExpr.Or, QueryExpr.And, QueryExpr.Not, QueryExpr.Term {

    /**
     * Returns the singleton expression that matches unconditionally.
     *
     * @return {@link MatchAll#INSTANCE}
     */
    static MatchAll matchAll() {
        return MatchAll.INSTANCE;
    }

    /**
     * Returns the singleton expression that never matches.
     *
     * @return {@link MatchNone#INSTANCE}
     */
    static MatchNone matchNone() {
        return MatchNone.INSTANCE;
    }

    /**
     * Evaluates this expression against a lowercased token predicate.
     *
     * @param tokenPredicate predicate tested against each normalized token
     * @return {@code true} if the expression is satisfied
     */
    default boolean evaluate(Predicate<String> tokenPredicate) {
        Objects.requireNonNull(tokenPredicate, "tokenPredicate must not be null");
        return switch (this) {
            case MatchAll ignored -> true;
            case MatchNone ignored -> false;
            case Term term -> tokenPredicate.test(term.token());
            case Not not -> !not.inner().evaluate(tokenPredicate);
            case And and -> evaluateAll(and.children(), tokenPredicate);
            case Or or -> evaluateAny(or.children(), tokenPredicate);
        };
    }

    private static boolean evaluateAll(List<QueryExpr> children, Predicate<String> tokenPredicate) {
        for (QueryExpr child : children) {
            if (!child.evaluate(tokenPredicate)) {
                return false;
            }
        }
        return true;
    }

    private static boolean evaluateAny(List<QueryExpr> children, Predicate<String> tokenPredicate) {
        for (QueryExpr child : children) {
            if (child.evaluate(tokenPredicate)) {
                return true;
            }
        }
        return false;
    }

    /** Expression that unconditionally matches. */
    record MatchAll() implements QueryExpr {
        public static final MatchAll INSTANCE = new MatchAll();
    }

    /** Expression that unconditionally rejects. */
    record MatchNone() implements QueryExpr {
        public static final MatchNone INSTANCE = new MatchNone();
    }

    /** Disjunction succeeding when any child expression matches. */
    record Or(List<QueryExpr> children) implements QueryExpr {
        public Or {
            children = List.copyOf(Objects.requireNonNull(children, "children must not be null"));
        }
    }

    /** Conjunction succeeding when every child expression matches. */
    record And(List<QueryExpr> children) implements QueryExpr {
        public And {
            children = List.copyOf(Objects.requireNonNull(children, "children must not be null"));
        }
    }

    /** Logical negation of an inner expression. */
    record Not(QueryExpr inner) implements QueryExpr {
        public Not {
            Objects.requireNonNull(inner, "inner must not be null");
        }
    }

    /** Leaf token normalized to lowercase with {@link Locale#ROOT}. */
    record Term(String token) implements QueryExpr {
        public Term {
            String normalized = Objects.requireNonNull(token, "token must not be null")
                    .trim()
                    .toLowerCase(Locale.ROOT);
            if (normalized.isEmpty()) {
                throw new IllegalArgumentException("token must not be blank");
            }
            token = normalized;
        }
    }
}
