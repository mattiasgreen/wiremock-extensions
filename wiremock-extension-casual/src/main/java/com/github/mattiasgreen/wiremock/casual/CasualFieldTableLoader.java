package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualMediationRules;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.buffer.type.fielded.json.CasualField;
import se.laz.casual.api.buffer.type.fielded.json.CasualFielded;
import se.laz.casual.api.buffer.type.fielded.json.CasualFieldedLookup;
import se.laz.casual.config.ConfigurationOptions;
import se.laz.casual.config.ConfigurationService;

/**
 * Package-private loader managing runtime discovery and reloading of {@code CASUAL_FIELD_TABLE} definitions.
 */
final class CasualFieldTableLoader {

    private static final Logger LOG = LoggerFactory.getLogger(CasualFieldTableLoader.class);
    private static volatile String lastLoadedTablePath = null;

    private CasualFieldTableLoader() {}

    static boolean isFieldTableAvailable() {
        String configuredPath = resolveEnvOrPropertyFieldTable();
        if (configuredPath != null) {
            return verifyAndReloadFieldTable(configuredPath, true);
        }
        String serviceConf = ConfigurationService.getConfiguration(ConfigurationOptions.CASUAL_FIELD_TABLE);
        if (serviceConf != null && !serviceConf.isBlank()) {
            return verifyAndReloadFieldTable(serviceConf, false);
        }
        return hasClasspathFieldTable();
    }

    static synchronized void reloadFieldTable() {
        String rawPath = resolveAnyConfiguredFieldTablePath();
        if (rawPath == null) {
            lastLoadedTablePath = null;
            return;
        }
        try {
            Path path = Path.of(rawPath.trim());
            if (!Files.exists(path)) {
                lastLoadedTablePath = null;
                return;
            }
            int loadedCount = applyFieldTableReflectionReload(path.toUri().toURL());
            lastLoadedTablePath = path.toAbsolutePath().normalize().toString();
            LOG.info(
                    "[CASUAL-FIELDED-RELOADED] Successfully loaded {} field definitions from {}",
                    loadedCount,
                    CasualMediationRules.sanitizeLogValue(lastLoadedTablePath));
        } catch (Exception | LinkageError t) {
            LOG.warn(
                    "[CASUAL-FIELDED-RELOAD-FAIL] Failed to reload field table: {}",
                    t.getMessage() != null ? CasualMediationRules.sanitizeLogValue(t.getMessage()) : "null");
        }
    }

    private static String resolveEnvOrPropertyFieldTable() {
        String envFile = System.getenv("CASUAL_FIELD_TABLE");
        if (envFile != null && !envFile.isBlank()) {
            return envFile;
        }
        String propFile = System.getProperty("CASUAL_FIELD_TABLE");
        return (propFile != null && !propFile.isBlank()) ? propFile : null;
    }

    private static String resolveAnyConfiguredFieldTablePath() {
        String envOrProp = resolveEnvOrPropertyFieldTable();
        if (envOrProp != null) {
            return envOrProp;
        }
        String conf = ConfigurationService.getConfiguration(ConfigurationOptions.CASUAL_FIELD_TABLE);
        return (conf != null && !conf.isBlank()) ? conf : null;
    }

    private static boolean verifyAndReloadFieldTable(String rawPath, boolean updateConfigService) {
        try {
            Path path = Path.of(rawPath.trim());
            if (!Files.exists(path)) {
                lastLoadedTablePath = null;
                return false;
            }
            String canonical = path.toAbsolutePath().normalize().toString();
            if (updateConfigService) {
                ConfigurationService.setConfiguration(ConfigurationOptions.CASUAL_FIELD_TABLE, canonical);
            }
            if (!canonical.equals(lastLoadedTablePath)
                    || CasualFieldedLookup.getNames().isEmpty()) {
                reloadFieldTable();
            }
            return true;
        } catch (InvalidPathException | SecurityException ignored) {
            lastLoadedTablePath = null;
            return false;
        }
    }

    private static boolean hasClasspathFieldTable() {
        ClassLoader cl = CasualFieldTableLoader.class.getClassLoader();
        if (cl != null && cl.getResource("casual-fields.json") != null) {
            return true;
        }
        ClassLoader ccl = Thread.currentThread().getContextClassLoader();
        return ccl != null && ccl.getResource("casual-fields.json") != null;
    }

    private static int applyFieldTableReflectionReload(URL url) throws ReflectiveOperationException {
        Field stringToFieldField = CasualFieldedLookup.class.getDeclaredField("stringToField");
        stringToFieldField.setAccessible(true);
        Field realIdToFieldField = CasualFieldedLookup.class.getDeclaredField("realIdToField");
        realIdToFieldField.setAccessible(true);
        Field jsonURLField = CasualFieldedLookup.class.getDeclaredField("jsonURL");
        jsonURLField.setAccessible(true);
        jsonURLField.set(null, url);

        Method slurpMethod = CasualFieldedLookup.class.getDeclaredMethod("slurpJSON", URL.class);
        slurpMethod.setAccessible(true);
        Object casualFielded = slurpMethod.invoke(null, url);

        Map<String, CasualField> newStringToField = new HashMap<>();
        Map<Long, CasualField> newRealIdToField = new HashMap<>();
        stringToFieldField.set(null, newStringToField);
        realIdToFieldField.set(null, newRealIdToField);

        Method initMethod = CasualFieldedLookup.class.getDeclaredMethod("initializeData", CasualFielded.class);
        initMethod.setAccessible(true);
        initMethod.invoke(null, casualFielded);

        stringToFieldField.set(null, Collections.unmodifiableMap(newStringToField));
        realIdToFieldField.set(null, Collections.unmodifiableMap(newRealIdToField));
        return newStringToField.size();
    }
}
