package com.github.mattiasgreen.wiremock.support;

import com.github.mattiasgreen.wiremock.common.query.BooleanQueryParser;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Shared boolean search-query evaluator supporting {@code OR}, {@code AND}, and whitespace-delimited
 * implicit-AND semantics.
 *
 * <p>Tokens passed to the supplied predicate are normalized to lowercase using {@link Locale#ROOT}.
 */
public final class BooleanQueryEvaluator {

    private BooleanQueryEvaluator() {}

    /**
     * Evaluates a boolean query string against a token predicate.
     *
     * <p>Top-level {@code OR} branches succeed when any branch matches; within each branch, explicit
     * {@code AND} operators and whitespace-separated terms require every non-blank token to match.
     *
     * @param query raw search query; {@code null} or blank queries match unconditionally
     * @param tokenPredicate predicate tested against each lowercased query token
     * @return {@code true} if the query is {@code null}/blank or satisfied by {@code tokenPredicate}
     */
    public static boolean evaluate(String query, Predicate<String> tokenPredicate) {
        if (query == null || query.isBlank()) {
            return true;
        }
        Objects.requireNonNull(tokenPredicate, "tokenPredicate must not be null");
        return BooleanQueryParser.parse(query).evaluate(tokenPredicate);
    }
}
