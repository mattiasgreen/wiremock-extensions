package com.github.mattiasgreen.wiremock.logging.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Pure parser for comma-separated {@code logger=LEVEL} log-level specifications.
 */
public final class LogbackDirectiveParser {

    public static final String ROOT_LOGGER_NAME = "ROOT";

    private static final Set<String> UNSET_TOKENS = Set.of("INHERITED", "NULL", "DEFAULT");
    private static final Set<String> VALID_LEVEL_NAMES = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF");

    private LogbackDirectiveParser() {}

    /**
     * Parses a comma-separated {@code logger=LEVEL} specification into an immutable list of directives.
     *
     * @throws IllegalArgumentException if the specification is blank or contains any invalid entry
     */
    public static List<LogLevelDirective> parseSpec(@Nullable String spec) {
        String normalized = stripQuotes(spec);
        if (normalized == null || normalized.isBlank()) {
            throw new IllegalArgumentException("Log level specification must not be empty");
        }
        String[] tokens = normalized.split(",");
        List<LogLevelDirective> directives = new ArrayList<>(tokens.length);
        for (String rawToken : tokens) {
            String token = rawToken.trim();
            if (token.isEmpty()) {
                throw new IllegalArgumentException("Log level specification contains an empty entry");
            }
            directives.add(parseDirective(token));
        }
        return Collections.unmodifiableList(directives);
    }

    /**
     * Parses a single {@code logger.name=LEVEL} directive token.
     *
     * @throws IllegalArgumentException if the token format or level name is invalid
     */
    public static LogLevelDirective parseDirective(String token) {
        int eqIdx = token.indexOf('=');
        if (!hasSingleMiddleEquals(token, eqIdx)) {
            throw invalidEntry(token);
        }

        String rawLogger = token.substring(0, eqIdx).trim();
        String rawLevel = token.substring(eqIdx + 1).trim();
        if (rawLogger.isEmpty() || rawLevel.isEmpty() || containsWhitespace(rawLogger)) {
            throw invalidEntry(token);
        }

        String loggerName = ROOT_LOGGER_NAME.equalsIgnoreCase(rawLogger) ? ROOT_LOGGER_NAME : rawLogger;
        return resolveLevelDirective(loggerName, rawLevel);
    }

    private static LogLevelDirective resolveLevelDirective(String loggerName, String rawLevel) {
        String upperLevel = rawLevel.toUpperCase(Locale.ROOT);
        if (UNSET_TOKENS.contains(upperLevel)) {
            if (ROOT_LOGGER_NAME.equals(loggerName)) {
                throw new IllegalArgumentException("ROOT logger level cannot be set to " + sanitize(upperLevel));
            }
            return new LogLevelDirective.UnsetLevel(loggerName);
        }
        if (!VALID_LEVEL_NAMES.contains(upperLevel)) {
            throw new IllegalArgumentException("Unsupported log level '"
                    + sanitize(rawLevel)
                    + "' for logger '"
                    + sanitize(loggerName)
                    + "' (allowed: TRACE, DEBUG, INFO, WARN, ERROR, OFF, INHERITED, NULL)");
        }
        return new LogLevelDirective.SetLevel(loggerName, upperLevel);
    }

    private static IllegalArgumentException invalidEntry(String token) {
        return new IllegalArgumentException(
                "Invalid entry '" + sanitize(token) + "' (expected format: logger.name=LEVEL)");
    }

    /** Strips one pair of matching surrounding single or double quotes and trims whitespace. */
    public static @Nullable String stripQuotes(@Nullable String input) {
        if (input == null) {
            return null;
        }
        String trimmed = input.trim();
        if (isQuoted(trimmed, '"') || isQuoted(trimmed, '\'')) {
            return trimmed.substring(1, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    /** Replaces CR/LF and Unicode line separators with spaces for safe logging and error messages. */
    public static String sanitize(@Nullable String input) {
        return HeaderRedactor.sanitizeJsonLine(input);
    }

    private static boolean hasSingleMiddleEquals(String token, int eqIdx) {
        return eqIdx > 0 && eqIdx < token.length() - 1 && token.indexOf('=', eqIdx + 1) == -1;
    }

    private static boolean isQuoted(String text, char quote) {
        return text.length() >= 2 && text.charAt(0) == quote && text.charAt(text.length() - 1) == quote;
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }
}
