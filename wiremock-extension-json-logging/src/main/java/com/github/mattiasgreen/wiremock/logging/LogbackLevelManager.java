package com.github.mattiasgreen.wiremock.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import com.github.mattiasgreen.wiremock.logging.core.LogLevelDirective;
import com.github.mattiasgreen.wiremock.logging.core.LogbackDirectiveParser;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;

/**
 * Manages runtime inspection, dynamic updates, and startup environment configuration of Logback logger levels.
 */
public final class LogbackLevelManager {

    public static final String PROP_LOG_LEVEL = "log.level";
    public static final String PROP_WIREMOCK_LOG_LEVEL = "wiremock.log.level";
    public static final String ENV_LOG_LEVEL = "LOG_LEVEL";

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(LogbackLevelManager.class);

    private static final Map<String, Level> BASELINE_LEVELS = captureCurrentLevels();

    private final Function<String, String> envProvider;
    private volatile Map<String, Level> startupLevels;

    public LogbackLevelManager() {
        this(System::getenv);
    }

    public LogbackLevelManager(Function<String, String> envProvider) {
        this.envProvider = Objects.requireNonNull(envProvider, "envProvider must not be null");
        initializeFromEnvironment();
    }

    /**
     * Applies startup log level overrides from {@code -Dlog.level}, {@code -Dwiremock.log.level},
     * or {@code LOG_LEVEL} on top of the current Logback configuration and snapshots the startup state.
     */
    public synchronized void initializeFromEnvironment() {
        String startupSpec = resolveStartupSpec();
        if (startupSpec != null && !startupSpec.isBlank()) {
            applyStartupLevels(startupSpec);
        }
        this.startupLevels = captureCurrentLevels();
    }

    /**
     * Atomically validates and applies a comma-separated {@code logger=LEVEL} specification.
     *
     * @param spec comma-separated {@code logger=LEVEL} string (e.g. {@code "com.github.mattiasgreen=TRACE,se.laz.casual=TRACE"})
     * @return formatted string of all currently configured logger levels
     * @throws IllegalArgumentException if the specification is blank or contains any invalid entry
     */
    public synchronized String applyLevels(String spec) {
        List<LogLevelDirective> directives = LogbackDirectiveParser.parseSpec(spec);
        LoggerContext context = getLoggerContext();
        if (context != null) {
            for (LogLevelDirective directive : directives) {
                applyDirective(context, directive);
            }
            LOG.info("Updated Logback log levels: {}", sanitize(LogbackDirectiveParser.stripQuotes(spec)));
        }
        return formatConfiguredLevels();
    }

    /**
     * Best-effort application of startup log level overrides. Invalid entries are logged as warnings
     * without aborting startup or skipping valid entries.
     */
    void applyStartupLevels(String spec) {
        String normalized = LogbackDirectiveParser.stripQuotes(spec);
        LoggerContext context = getLoggerContext();
        if (context == null || normalized == null || normalized.isBlank()) {
            return;
        }
        for (String rawToken : normalized.split(",")) {
            applyStartupToken(context, rawToken.trim());
        }
    }

    /**
     * Resets all Logback logger levels back to the initial startup snapshot (including any {@code LOG_LEVEL} overrides).
     *
     * @return formatted string of all configured logger levels after reset
     */
    public synchronized String reset() {
        restoreSnapshot(this.startupLevels);
        LOG.info("Reset Logback log levels to startup state");
        return formatConfiguredLevels();
    }

    /**
     * Restores Logback logger levels to the original baseline captured before any runtime or startup overrides.
     */
    public synchronized void restoreBaseline() {
        restoreSnapshot(BASELINE_LEVELS);
        this.startupLevels = new LinkedHashMap<>(BASELINE_LEVELS);
    }

    /**
     * Formats all loggers with an explicitly configured level as a comma-separated {@code logger=LEVEL} string,
     * with {@code ROOT} first followed by remaining configured loggers in alphabetical order.
     */
    public synchronized String formatConfiguredLevels() {
        LoggerContext context = getLoggerContext();
        if (context == null) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        Logger root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Level rootLevel = root.getLevel() != null ? root.getLevel() : root.getEffectiveLevel();
        sb.append(org.slf4j.Logger.ROOT_LOGGER_NAME).append('=').append(rootLevel);

        Map<String, Level> configured = collectExplicitLevels(context);
        for (Map.Entry<String, Level> entry : configured.entrySet()) {
            sb.append(',').append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    static String sanitize(String input) {
        return LogbackDirectiveParser.sanitize(input);
    }

    private void applyStartupToken(LoggerContext context, String token) {
        if (token.isEmpty()) {
            return;
        }
        try {
            applyDirective(context, LogbackDirectiveParser.parseDirective(token));
        } catch (IllegalArgumentException e) {
            LOG.warn("Ignoring invalid startup LOG_LEVEL entry '{}': {}", sanitize(token), sanitize(e.getMessage()));
        }
    }

    private static void applyDirective(LoggerContext context, LogLevelDirective directive) {
        Logger logger = context.getLogger(directive.loggerName());
        switch (directive) {
            case LogLevelDirective.SetLevel set -> logger.setLevel(Level.toLevel(set.levelName()));
            case LogLevelDirective.UnsetLevel unset -> logger.setLevel(null);
        }
    }

    private String resolveStartupSpec() {
        String prop = firstNonBlank(System.getProperty(PROP_LOG_LEVEL), System.getProperty(PROP_WIREMOCK_LOG_LEVEL));
        return prop != null ? prop : firstNonBlank(envProvider.apply(ENV_LOG_LEVEL), null);
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return (second != null && !second.isBlank()) ? second.trim() : null;
    }

    private static Map<String, Level> collectExplicitLevels(LoggerContext context) {
        Map<String, Level> configured = new TreeMap<>(Comparator.naturalOrder());
        for (Logger logger : context.getLoggerList()) {
            if (!org.slf4j.Logger.ROOT_LOGGER_NAME.equals(logger.getName()) && logger.getLevel() != null) {
                configured.put(logger.getName(), logger.getLevel());
            }
        }
        return configured;
    }

    private static void restoreSnapshot(Map<String, Level> snapshot) {
        LoggerContext context = getLoggerContext();
        if (context == null || snapshot == null) {
            return;
        }
        for (Logger logger : context.getLoggerList()) {
            String name = logger.getName();
            if (snapshot.containsKey(name)) {
                logger.setLevel(snapshot.get(name));
            } else if (!org.slf4j.Logger.ROOT_LOGGER_NAME.equals(name)) {
                logger.setLevel(null);
            }
        }
        for (Map.Entry<String, Level> entry : snapshot.entrySet()) {
            context.getLogger(entry.getKey()).setLevel(entry.getValue());
        }
    }

    private static Map<String, Level> captureCurrentLevels() {
        LoggerContext context = getLoggerContext();
        if (context == null) {
            return Map.of();
        }
        Map<String, Level> map = new LinkedHashMap<>();
        for (Logger logger : context.getLoggerList()) {
            if (logger.getLevel() != null) {
                map.put(logger.getName(), logger.getLevel());
            } else if (org.slf4j.Logger.ROOT_LOGGER_NAME.equals(logger.getName())) {
                map.put(logger.getName(), logger.getEffectiveLevel());
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static LoggerContext getLoggerContext() {
        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        return factory instanceof LoggerContext loggerContext ? loggerContext : null;
    }
}
