package com.github.mattiasgreen.wiremock.ui.core;

import java.util.Locale;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Canonical classification of a WireMock request journal entry.
 *
 * <p>Replaces stringly-typed verdict keys ({@code "all"}, {@code "stub"}, {@code "proxied"},
 * {@code "unmatched"}) and contradictory {@code (verdict, unmatchedOnly)} boolean products with a
 * closed enum and {@link Optional}{@code <JournalVerdict>} filter representation.
 */
public enum JournalVerdict {
    STUB("stub"),
    PROXIED("proxied"),
    UNMATCHED("unmatched");

    private final String key;

    JournalVerdict(String key) {
        this.key = key;
    }

    /** Returns the canonical lowercase wire key ({@code "stub"}, {@code "proxied"}, or {@code "unmatched"}). */
    public String key() {
        return key;
    }

    /**
     * Parses a raw filter verdict parameter into an optional {@link JournalVerdict}.
     * {@code null}, blank, {@code "all"}, or unrecognized values return {@link Optional#empty()}.
     */
    public static Optional<JournalVerdict> parse(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "stub" -> Optional.of(STUB);
            case "proxied" -> Optional.of(PROXIED);
            case "unmatched" -> Optional.of(UNMATCHED);
            default -> Optional.empty();
        };
    }

    /**
     * Resolves legacy {@code (verdict, unmatchedOnly)} inputs into a single non-contradictory
     * {@link Optional}{@code <JournalVerdict>} filter.
     *
     * <p>When {@code unmatchedOnly} is {@code true}, {@link #UNMATCHED} takes precedence so
     * contradictory combinations (e.g. {@code verdict="stub"} + {@code unmatchedOnly=true})
     * collapse into a single canonical state.
     */
    public static Optional<JournalVerdict> resolveFilter(@Nullable String rawVerdict, boolean unmatchedOnly) {
        if (unmatchedOnly) {
            return Optional.of(UNMATCHED);
        }
        return parse(rawVerdict);
    }

    /**
     * Converts a classified verdict key produced by {@code ServeEventTrafficSupport} into a
     * {@link JournalVerdict}, defaulting to {@link #UNMATCHED}.
     */
    public static JournalVerdict fromClassifiedKey(@Nullable String key) {
        if (key == null) {
            return UNMATCHED;
        }
        return switch (key.trim().toLowerCase(Locale.ROOT)) {
            case "proxied" -> PROXIED;
            case "stub" -> STUB;
            default -> UNMATCHED;
        };
    }

    /** Returns {@code true} if this verdict's wire key contains the lowercased query token. */
    public boolean matchesQueryToken(String lowerToken) {
        return key.contains(lowerToken);
    }
}
