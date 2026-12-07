package com.github.mattiasgreen.wiremock.ui.core;

import java.util.Objects;

/**
 * Parsed journal query token classifying prefixed caller-source filters vs free-text tokens.
 */
public sealed interface JournalQueryToken
        permits JournalQueryToken.SourceAny,
                JournalQueryToken.SourceIp,
                JournalQueryToken.SourceHost,
                JournalQueryToken.FreeText {

    record SourceAny(String value) implements JournalQueryToken {
        public SourceAny {
            Objects.requireNonNull(value, "value must not be null");
        }
    }

    record SourceIp(String value) implements JournalQueryToken {
        public SourceIp {
            Objects.requireNonNull(value, "value must not be null");
        }
    }

    record SourceHost(String value) implements JournalQueryToken {
        public SourceHost {
            Objects.requireNonNull(value, "value must not be null");
        }
    }

    record FreeText(String value) implements JournalQueryToken {
        public FreeText {
            Objects.requireNonNull(value, "value must not be null");
        }
    }

    /**
     * Parses a lowercased query token into a typed {@link JournalQueryToken}.
     */
    static JournalQueryToken parse(String lowerToken) {
        Objects.requireNonNull(lowerToken, "lowerToken must not be null");
        if (lowerToken.startsWith("src:")) {
            return new SourceAny(lowerToken.substring(4).trim());
        }
        if (lowerToken.startsWith("src=")) {
            return new SourceAny(lowerToken.substring(4).trim());
        }
        if (lowerToken.startsWith("source:")) {
            return new SourceAny(lowerToken.substring(7).trim());
        }
        if (lowerToken.startsWith("source=")) {
            return new SourceAny(lowerToken.substring(7).trim());
        }
        if (lowerToken.startsWith("ip:") || lowerToken.startsWith("ip=")) {
            return new SourceIp(lowerToken.substring(3).trim());
        }
        if (lowerToken.startsWith("host:") || lowerToken.startsWith("host=")) {
            return new SourceHost(lowerToken.substring(5).trim());
        }
        return new FreeText(lowerToken);
    }
}
