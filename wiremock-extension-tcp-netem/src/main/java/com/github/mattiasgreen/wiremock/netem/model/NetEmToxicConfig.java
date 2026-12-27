package com.github.mattiasgreen.wiremock.netem.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

@JsonInclude(JsonInclude.Include.NON_NULL)
public final class NetEmToxicConfig {

    /**
     * Algebraic representation of a toxic's byte-stream filter pattern.
     */
    public sealed interface StreamPattern {
        record Any() implements StreamPattern {}

        record Ascii(String text) implements StreamPattern {
            public Ascii {
                Objects.requireNonNull(text, "text must not be null");
                if (text.isBlank()) {
                    throw new IllegalArgumentException("ASCII pattern text must not be blank");
                }
            }
        }

        record Hex(byte[] bytes) implements StreamPattern {
            public Hex {
                Objects.requireNonNull(bytes, "bytes must not be null");
                if (bytes.length == 0) {
                    throw new IllegalArgumentException("Hex pattern bytes must not be empty");
                }
                bytes = bytes.clone();
            }

            @Override
            public byte[] bytes() {
                return bytes.clone();
            }

            @Override
            public boolean equals(Object o) {
                return this == o || (o instanceof Hex other && Arrays.equals(bytes, other.bytes));
            }

            @Override
            public int hashCode() {
                return Arrays.hashCode(bytes);
            }

            @Override
            public String toString() {
                return "Hex[" + HexFormat.of().formatHex(bytes) + "]";
            }
        }
    }

    /**
     * Validated toxicity probability in {@code [0.0, 1.0]}.
     */
    public record ToxicityRate(double value) {
        public static final ToxicityRate ALWAYS = new ToxicityRate(1.0);
        public static final ToxicityRate NEVER = new ToxicityRate(0.0);

        public ToxicityRate {
            if (Double.isNaN(value) || value < 0.0 || value > 1.0) {
                throw new IllegalArgumentException("toxicity must be in [0.0, 1.0], got: " + value);
            }
        }

        public static ToxicityRate of(@Nullable Double value) {
            return value == null ? ALWAYS : new ToxicityRate(value);
        }
    }

    private final String name;
    private final NetEmToxicType type;
    private final NetEmStreamDirection stream;
    private final ToxicityRate toxicityRate;
    private final StreamPattern streamPattern;
    private final @Nullable String pattern;
    private final String patternType;
    private final @Nullable String clientIp;
    private final Map<String, Object> attributes;

    @JsonCreator
    public NetEmToxicConfig(
            @JsonProperty("name") String name,
            @JsonProperty("type") @Nullable Object type,
            @JsonProperty("stream") @Nullable NetEmStreamDirection stream,
            @JsonProperty("toxicity") @Nullable Double toxicity,
            @JsonProperty("pattern") @Nullable String pattern,
            @JsonProperty("patternType") @Nullable String patternType,
            @JsonProperty("clientIp") @Nullable String clientIp,
            @JsonProperty("correlationId") @Nullable String legacyCorrelationId,
            @JsonProperty("attributes") @Nullable Map<String, Object> attributes) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.type = resolveType(type);
        this.stream = stream != null ? stream : NetEmStreamDirection.DOWNSTREAM;
        this.toxicityRate = ToxicityRate.of(toxicity);
        this.pattern = resolvePatternText(pattern, legacyCorrelationId);
        this.patternType = resolvePatternType(pattern, legacyCorrelationId, patternType);
        this.streamPattern = resolveStreamPattern(this.pattern, this.patternType);
        this.clientIp = normalizeOptional(clientIp);
        this.attributes = attributes != null ? new HashMap<>(attributes) : new HashMap<>();
    }

    public NetEmToxicConfig(
            String name,
            @Nullable Object type,
            @Nullable NetEmStreamDirection stream,
            @Nullable Double toxicity,
            @Nullable String pattern,
            @Nullable String patternType,
            @Nullable String clientIp,
            @Nullable Map<String, Object> attributes) {
        this(name, type, stream, toxicity, pattern, patternType, clientIp, null, attributes);
    }

    private static NetEmToxicType resolveType(@Nullable Object type) {
        if (type instanceof NetEmToxicType toxicType) {
            return toxicType;
        }
        if (type instanceof String typeStr) {
            return NetEmToxicType.fromString(typeStr);
        }
        return NetEmToxicType.LATENCY;
    }

    private static @Nullable String resolvePatternText(@Nullable String pattern, @Nullable String legacyCorrelationId) {
        if (isNonBlank(pattern)) {
            return pattern;
        }
        return isNonBlank(legacyCorrelationId) ? legacyCorrelationId : null;
    }

    private static String resolvePatternType(
            @Nullable String pattern, @Nullable String legacyCorrelationId, @Nullable String patternType) {
        if (!isNonBlank(pattern) && isNonBlank(legacyCorrelationId)) {
            return "ASCII";
        }
        return patternType != null && !patternType.isBlank() ? patternType.toUpperCase(Locale.ROOT) : "ASCII";
    }

    private static StreamPattern resolveStreamPattern(@Nullable String patternText, String normalizedType) {
        if (patternText == null) {
            return new StreamPattern.Any();
        }
        if ("HEX".equals(normalizedType) || "BYTES".equals(normalizedType)) {
            return parseHexPattern(patternText);
        }
        return new StreamPattern.Ascii(patternText);
    }

    private static StreamPattern parseHexPattern(String patternText) {
        String sanitized = patternText.replaceAll("[^0-9a-fA-F]", "");
        if (sanitized.isEmpty()) {
            return new StreamPattern.Any();
        }
        if (sanitized.length() % 2 != 0) {
            throw new IllegalArgumentException("Hex pattern must contain an even number of hex digits: " + patternText);
        }
        return new StreamPattern.Hex(HexFormat.of().parseHex(sanitized));
    }

    private static boolean isNonBlank(@Nullable String value) {
        return value != null && !value.isBlank();
    }

    private static @Nullable String normalizeOptional(@Nullable String value) {
        return value != null && !value.isBlank() ? value.trim() : null;
    }

    public String getName() {
        return name;
    }

    public NetEmToxicType getType() {
        return type;
    }

    public NetEmStreamDirection getStream() {
        return stream;
    }

    public double getToxicity() {
        return toxicityRate.value();
    }

    @JsonIgnore
    public ToxicityRate getToxicityRate() {
        return toxicityRate;
    }

    @JsonIgnore
    public StreamPattern getStreamPattern() {
        return streamPattern;
    }

    public @Nullable String getPattern() {
        return pattern;
    }

    public String getPatternType() {
        return patternType;
    }

    public @Nullable String getClientIp() {
        return clientIp;
    }

    /**
     * @deprecated Use {@link #getPattern()} instead.
     */
    @Deprecated
    public @Nullable String getCorrelationId() {
        return pattern;
    }

    public Map<String, Object> getAttributes() {
        return Collections.unmodifiableMap(attributes);
    }

    public long getLongAttribute(String key, long defaultValue) {
        Object val = attributes.get(key);
        if (val instanceof Number number) {
            return number.longValue();
        }
        if (val instanceof String str) {
            return parseLongOrDefault(str, defaultValue);
        }
        return defaultValue;
    }

    public int getIntAttribute(String key, int defaultValue) {
        Object val = attributes.get(key);
        if (val instanceof Number number) {
            return number.intValue();
        }
        if (val instanceof String str) {
            return parseIntOrDefault(str, defaultValue);
        }
        return defaultValue;
    }

    private static long parseLongOrDefault(String value, long defaultValue) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static int parseIntOrDefault(String value, int defaultValue) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    public static Builder builder(String name, NetEmToxicType type) {
        return new Builder(name, type);
    }

    public static class Builder {
        private final String name;
        private final NetEmToxicType type;
        private NetEmStreamDirection stream = NetEmStreamDirection.DOWNSTREAM;
        private double toxicity = 1.0;
        private @Nullable String pattern;
        private String patternType = "ASCII";
        private @Nullable String clientIp;
        private final Map<String, Object> attributes = new HashMap<>();

        public Builder(String name, NetEmToxicType type) {
            this.name = name;
            this.type = type;
        }

        public Builder stream(NetEmStreamDirection stream) {
            this.stream = stream;
            return this;
        }

        public Builder toxicity(double toxicity) {
            this.toxicity = toxicity;
            return this;
        }

        public Builder pattern(@Nullable String pattern) {
            this.pattern = pattern;
            return this;
        }

        public Builder patternType(String patternType) {
            this.patternType = patternType;
            return this;
        }

        public Builder clientIp(@Nullable String clientIp) {
            this.clientIp = clientIp;
            return this;
        }

        /**
         * @deprecated Use {@link #pattern(String)} instead.
         */
        @Deprecated
        public Builder correlationId(@Nullable String correlationId) {
            this.pattern = correlationId;
            this.patternType = "ASCII";
            return this;
        }

        public Builder attribute(String key, Object value) {
            this.attributes.put(key, value);
            return this;
        }

        public Builder attributes(@Nullable Map<String, Object> attributes) {
            if (attributes != null) {
                this.attributes.putAll(attributes);
            }
            return this;
        }

        public NetEmToxicConfig build() {
            return new NetEmToxicConfig(name, type, stream, toxicity, pattern, patternType, clientIp, null, attributes);
        }
    }
}
