package com.github.mattiasgreen.wiremock.openapi.core;

import java.util.Locale;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Typed OpenAPI parameter location replacing raw string checks ({@code "path"}, {@code "query"},
 * {@code "header"}, {@code "cookie"}).
 */
public enum ParamLocation {
    PATH,
    QUERY,
    HEADER,
    COOKIE;

    public static Optional<ParamLocation> fromOpenApi(@Nullable String rawIn) {
        if (rawIn == null || rawIn.isBlank()) {
            return Optional.empty();
        }
        return switch (rawIn.trim().toLowerCase(Locale.ROOT)) {
            case "path" -> Optional.of(PATH);
            case "query" -> Optional.of(QUERY);
            case "header" -> Optional.of(HEADER);
            case "cookie" -> Optional.of(COOKIE);
            default -> Optional.empty();
        };
    }
}
