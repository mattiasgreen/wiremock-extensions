package com.github.mattiasgreen.wiremock.async.core;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HexFormat;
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
    private static final HexFormat UPPER_HEX = HexFormat.of().withUpperCase();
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
            String encUser = encodeFormUtf8(user);
            String auth = !pass.isEmpty() ? encUser + ":" + encodeFormUtf8(pass) : encUser;
            return "amqp://" + auth + "@" + endpoint;
        }
        return "amqp://" + endpoint;
    }

    private static String encodeFormUtf8(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            int unsigned = b & 0xFF;
            if (isUnreservedFormChar(unsigned)) {
                out.append((char) unsigned);
            } else if (unsigned == ' ') {
                out.append('+');
            } else {
                out.append('%').append(UPPER_HEX.toHexDigits(b));
            }
        }
        return out.toString();
    }

    private static boolean isUnreservedFormChar(int ch) {
        return (ch >= 'a' && ch <= 'z')
                || (ch >= 'A' && ch <= 'Z')
                || (ch >= '0' && ch <= '9')
                || ch == '-'
                || ch == '_'
                || ch == '.'
                || ch == '*';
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

    /**
     * Masks embedded userinfo credentials in URI-style endpoints
     * (e.g. {@code amqps://user:pass@host:5671} -> {@code amqps://******@host:5671}).
     */
    public static String maskEndpointUri(String endpoint) {
        Objects.requireNonNull(endpoint, "endpoint must not be null");
        int schemeIdx = endpoint.indexOf("://");
        if (schemeIdx < 0) {
            return endpoint;
        }
        int authorityStart = schemeIdx + 3;
        int authorityEnd = findAuthorityEnd(endpoint, authorityStart);
        int atIdx = endpoint.lastIndexOf('@', authorityEnd - 1);
        if (atIdx < authorityStart) {
            return endpoint;
        }
        return endpoint.substring(0, authorityStart) + MASKED_SECRET + endpoint.substring(atIdx);
    }

    private static int findAuthorityEnd(String endpoint, int start) {
        int end = endpoint.length();
        for (int i = start; i < endpoint.length(); i++) {
            char c = endpoint.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        return end;
    }

    private static String maskValue(String key, String value) {
        if (isSensitiveKey(key) && !isEnvToken(value)) {
            return MASKED_SECRET;
        }
        return value;
    }
}
