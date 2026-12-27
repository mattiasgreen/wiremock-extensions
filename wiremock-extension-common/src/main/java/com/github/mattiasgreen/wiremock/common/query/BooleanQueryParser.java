package com.github.mattiasgreen.wiremock.common.query;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Pure parser converting raw search query strings into immutable {@link QueryExpr} trees with
 * {@code OR}, {@code AND}, and whitespace-delimited implicit-AND semantics.
 */
public final class BooleanQueryParser {

    private static final Pattern OR_SPLIT = Pattern.compile("\\bOR\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern AND_SPLIT = Pattern.compile("\\bAND\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHITESPACE_SPLIT = Pattern.compile("\\s+");

    private BooleanQueryParser() {}

    /**
     * Parses a non-null query string into a {@link QueryExpr}.
     *
     * <p>Blank queries parse to {@link QueryExpr#matchAll()}. Queries consisting solely of empty
     * {@code OR} separators (such as {@code "OR"}) parse to {@link QueryExpr#matchNone()}.
     *
     * @param query raw query string
     * @return parsed immutable {@link QueryExpr}
     */
    public static QueryExpr parse(String query) {
        Objects.requireNonNull(query, "query must not be null");
        if (query.isBlank()) {
            return QueryExpr.matchAll();
        }

        List<QueryExpr> branches = new ArrayList<>();
        for (String orClause : OR_SPLIT.split(query)) {
            String trimmedOr = orClause.trim();
            if (!trimmedOr.isEmpty()) {
                branches.add(parseAndClause(trimmedOr));
            }
        }

        if (branches.isEmpty()) {
            return QueryExpr.matchNone();
        }
        return branches.size() == 1 ? branches.get(0) : new QueryExpr.Or(branches);
    }

    private static QueryExpr parseAndClause(String orClause) {
        List<QueryExpr> terms = new ArrayList<>();
        for (String andPart : AND_SPLIT.split(orClause)) {
            String trimmedAnd = andPart.trim();
            if (!trimmedAnd.isEmpty()) {
                collectTerms(trimmedAnd, terms);
            }
        }
        if (terms.isEmpty()) {
            return QueryExpr.matchAll();
        }
        return terms.size() == 1 ? terms.get(0) : new QueryExpr.And(terms);
    }

    private static void collectTerms(String segment, List<QueryExpr> terms) {
        for (String token : WHITESPACE_SPLIT.split(segment)) {
            if (!token.isBlank()) {
                terms.add(new QueryExpr.Term(token));
            }
        }
    }
}
