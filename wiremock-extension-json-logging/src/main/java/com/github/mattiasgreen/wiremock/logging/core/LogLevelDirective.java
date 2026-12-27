package com.github.mattiasgreen.wiremock.logging.core;

/**
 * Pure ADT representing a parsed Logback logger-level directive.
 */
public sealed interface LogLevelDirective permits LogLevelDirective.SetLevel, LogLevelDirective.UnsetLevel {

    String loggerName();

    /** Assigns an explicit canonical level ({@code TRACE..OFF}) to {@code loggerName}. */
    record SetLevel(String loggerName, String levelName) implements LogLevelDirective {}

    /** Unsets {@code loggerName} so it inherits from its parent logger. */
    record UnsetLevel(String loggerName) implements LogLevelDirective {}
}
