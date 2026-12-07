package com.github.mattiasgreen.wiremock.journal.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure tokenization, query planning, and token-match evaluation for the inverted journal search index.
 */
public final class SearchTokenizer {

    public static final int MAX_TOKENS_PER_EVENT = 256;
    public static final int MIN_TOKEN_LENGTH = 3;
    public static final int MAX_TOKEN_LENGTH = 64;
    public static final int MAX_INDEXABLE_BODY_BYTES = 1024 * 1024;

    private static final Pattern TOKEN_SPLIT_PATTERN = Pattern.compile("[^a-zA-Z0-9_-]+");

    private SearchTokenizer() {}

    public record ExtractionResult(Set<String> tokens, boolean complete) {
        public ExtractionResult {
            Objects.requireNonNull(tokens, "tokens must not be null");
            tokens = Set.copyOf(tokens);
        }
    }

    public sealed interface QueryPlan
            permits QueryPlan.EmptyQuery, QueryPlan.IndexedTokens, QueryPlan.FallbackRequired {

        record EmptyQuery() implements QueryPlan {}

        record IndexedTokens(List<String> tokens) implements QueryPlan {
            public IndexedTokens {
                Objects.requireNonNull(tokens, "tokens must not be null");
                if (tokens.isEmpty()) {
                    throw new IllegalArgumentException("IndexedTokens requires at least one token");
                }
                tokens = List.copyOf(tokens);
            }
        }

        record FallbackRequired(String rawQuery) implements QueryPlan {
            public FallbackRequired {
                Objects.requireNonNull(rawQuery, "rawQuery must not be null");
            }
        }
    }

    public sealed interface TokenMatchDecision
            permits TokenMatchDecision.Hit, TokenMatchDecision.DefiniteMiss, TokenMatchDecision.Undecidable {

        record Hit() implements TokenMatchDecision {}

        record DefiniteMiss() implements TokenMatchDecision {}

        record Undecidable() implements TokenMatchDecision {}

        default Optional<Boolean> toOptionalBoolean() {
            return switch (this) {
                case Hit ignored -> Optional.of(true);
                case DefiniteMiss ignored -> Optional.of(false);
                case Undecidable ignored -> Optional.empty();
            };
        }
    }

    public static QueryPlan planQuery(String query) {
        Objects.requireNonNull(query, "query must not be null");
        if (query.isBlank()) {
            return new QueryPlan.EmptyQuery();
        }
        String normalized = query.trim().toLowerCase(Locale.ROOT);
        String[] split = TOKEN_SPLIT_PATTERN.split(normalized);
        List<String> validTokens = new ArrayList<>();
        for (String token : split) {
            if (isValidTokenLength(token)) {
                validTokens.add(token);
            }
        }
        if (validTokens.isEmpty()) {
            return new QueryPlan.FallbackRequired(query);
        }
        return new QueryPlan.IndexedTokens(validTokens);
    }

    public static Optional<String> normalizeLookupToken(String rawToken) {
        Objects.requireNonNull(rawToken, "rawToken must not be null");
        String token = rawToken.trim().toLowerCase(Locale.ROOT);
        if (!isValidTokenLength(token) || TOKEN_SPLIT_PATTERN.matcher(token).find()) {
            return Optional.empty();
        }
        return Optional.of(token);
    }

    public static TokenMatchDecision evaluateEventToken(
            String normalizedToken, Set<String> indexedTokens, boolean eventComplete) {
        Objects.requireNonNull(normalizedToken, "normalizedToken must not be null");
        Objects.requireNonNull(indexedTokens, "indexedTokens must not be null");

        if (containsExactOrSubstring(indexedTokens, normalizedToken)) {
            return new TokenMatchDecision.Hit();
        }
        if (eventComplete) {
            return new TokenMatchDecision.DefiniteMiss();
        }
        return new TokenMatchDecision.Undecidable();
    }

    public static ExtractionResult extractFromSegments(List<String> textSegments, boolean hasOversizedBody) {
        Objects.requireNonNull(textSegments, "textSegments must not be null");
        Set<String> tokens = new HashSet<>();
        boolean complete = !hasOversizedBody;

        for (String segment : textSegments) {
            complete &= tokenizeInto(segment, tokens);
        }
        return new ExtractionResult(tokens, complete);
    }

    public static boolean isIndexableHeaderKey(String headerKey) {
        Objects.requireNonNull(headerKey, "headerKey must not be null");
        String lower = headerKey.toLowerCase(Locale.ROOT);
        return lower.contains("correlation")
                || lower.contains("tenant")
                || lower.contains("id")
                || lower.contains("service");
    }

    private static boolean containsExactOrSubstring(Set<String> indexedTokens, String normalizedToken) {
        if (indexedTokens.contains(normalizedToken)) {
            return true;
        }
        for (String candidate : indexedTokens) {
            if (candidate.contains(normalizedToken)) {
                return true;
            }
        }
        return false;
    }

    private static boolean tokenizeInto(String text, Set<String> target) {
        if (text.isBlank()) {
            return true;
        }
        boolean complete = true;
        for (String raw : TOKEN_SPLIT_PATTERN.split(text)) {
            if (raw.length() > MAX_TOKEN_LENGTH) {
                complete = false;
                continue;
            }
            if (raw.length() >= MIN_TOKEN_LENGTH && !tryAddToken(raw.toLowerCase(Locale.ROOT), target)) {
                return false;
            }
        }
        return complete;
    }

    private static boolean tryAddToken(String normalized, Set<String> target) {
        if (target.contains(normalized)) {
            return true;
        }
        if (target.size() >= MAX_TOKENS_PER_EVENT) {
            return false;
        }
        target.add(normalized);
        return true;
    }

    private static boolean isValidTokenLength(String token) {
        return token.length() >= MIN_TOKEN_LENGTH && token.length() <= MAX_TOKEN_LENGTH;
    }
}
