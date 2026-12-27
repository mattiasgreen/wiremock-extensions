package com.github.mattiasgreen.wiremock.logging.core;

import org.jspecify.annotations.Nullable;

/**
 * Pure ADT modeling whether an incoming request matched a WireMock stub mapping.
 */
public sealed interface MatchOutcome permits MatchOutcome.Matched, MatchOutcome.Unmatched {

    String DEFAULT_UNMATCHED_REASON = "No stub mapping matched the incoming request";

    /** Request matched a stub mapping. */
    record Matched(@Nullable String stubId, @Nullable String stubName) implements MatchOutcome {}

    /** Request did not match any stub mapping. */
    record Unmatched(String reason) implements MatchOutcome {}

    /** Creates the appropriate {@link MatchOutcome} from WireMock match metadata. */
    static MatchOutcome of(boolean matched, @Nullable String stubId, @Nullable String stubName) {
        if (matched) {
            return new Matched(stubId, stubName);
        }
        return new Unmatched(DEFAULT_UNMATCHED_REASON);
    }
}
