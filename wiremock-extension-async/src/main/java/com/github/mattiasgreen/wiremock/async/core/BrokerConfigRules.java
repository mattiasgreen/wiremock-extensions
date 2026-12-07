package com.github.mattiasgreen.wiremock.async.core;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure domain rules for broker connection URI construction and credential masking.
 * Preserves declarative {@code ${VAR_NAME}} tokens while masking plaintext secrets.
 */
public final class BrokerConfigRules {

    public static final String MASKED_SECRET = "******";
    private static final Set<String> SENSITIVE_KEYS =
            Set.of("password", "secret", "sasl.jaas.config", "key", "token", "credential");

    private BrokerConfigRules() {}

    public static String buildAmqpUri(String rawEndpoint, Map<String, String> properties) {
        Objects.requireNonNull(rawEndpoint, "rawEndpoint must not be null");
        Objects.requireNonNull(properties, "properties must not be null");

        String endpoint = rawEndpoint.trim();
        if (endpoint.isEmpty() || endpoint.contains("://")) {
            return endpoint;
        }
        String user = properties.getOrDefault("username", "");
        String pass = properties.getOrDefault("password", "");
        if (!user.isBlank()) {
            String encUser = URLEncoder.encode(user, StandardCharsets.UTF_8);
            String auth = !pass.isEmpty() ? encUser + ":" + URLEncoder.encode(pass, StandardCharsets.UTF_8) : encUser;
            return "amqp://" + auth + "@" + endpoint;
        }
        return "amqp://" + endpoint;
    }

    public static Map<String, String> maskSensitiveProperties(Map<String, String> properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        if (properties.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> sanitized = new LinkedHashMap<>(properties.size());
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            sanitized.put(entry.getKey(), maskValue(entry.getKey(), entry.getValue()));
        }
        return Collections.unmodifiableMap(sanitized);
    }

    public static boolean isSensitiveKey(String key) {
        Objects.requireNonNull(key, "key must not be null");
        String lower = key.toLowerCase(Locale.ROOT);
        for (String sensitive : SENSITIVE_KEYS) {
            if (lower.contains(sensitive)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isEnvToken(String value) {
        Objects.requireNonNull(value, "value must not be null");
        return value.startsWith("${") && value.endsWith("}");
    }

    private static String maskValue(String key, String value) {
        if (isSensitiveKey(key) && !isEnvToken(value)) {
            return MASKED_SECRET;
        }
        return value;
    }
}
