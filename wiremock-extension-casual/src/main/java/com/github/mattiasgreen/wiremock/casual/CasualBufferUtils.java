package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualBufferType;
import com.github.mattiasgreen.wiremock.casual.core.CasualCharsetRules;
import com.github.mattiasgreen.wiremock.casual.core.CasualCodecRules;
import com.github.mattiasgreen.wiremock.casual.core.CasualMediationRules;
import com.github.mattiasgreen.wiremock.casual.core.HexCodec;
import com.github.mattiasgreen.wiremock.casual.core.PseudoJsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.buffer.type.JsonBuffer;
import se.laz.casual.api.buffer.type.ServiceBuffer;

/**
 * Adapter utility functions for Casual {@link ServiceBuffer} instances, delegating pure
 * classification, charset, hex, and fielded codec rules to {@code com.github.mattiasgreen.wiremock.casual.core}
 * and {@link CasualFieldedBufferCodec}.
 */
public final class CasualBufferUtils {

    public static final String FIELD_KEY_PREFIX = CasualCodecRules.FIELD_KEY_PREFIX;
    public static final Pattern FIELD_KEY_PATTERN = Pattern.compile("^FLD_(\\d+)$");

    private static final Logger LOG = LoggerFactory.getLogger(CasualBufferUtils.class);

    private CasualBufferUtils() {}

    public static CasualBufferType parseBufferTypeOrJson(String bufferType) {
        if (bufferType == null || bufferType.isBlank()) {
            return CasualBufferType.Json.INSTANCE;
        }
        return CasualBufferType.parse(bufferType);
    }

    public static boolean isFieldTableAvailable() {
        return CasualFieldTableLoader.isFieldTableAvailable();
    }

    public static synchronized void reloadFieldTable() {
        CasualFieldTableLoader.reloadFieldTable();
    }

    public static boolean isJsonType(String bufferType) {
        return parseBufferTypeOrJson(bufferType).isJson();
    }

    public static boolean isCStringType(String bufferType) {
        return bufferType != null
                && !bufferType.isBlank()
                && CasualBufferType.parse(bufferType).isCString();
    }

    public static boolean isFieldedType(String bufferType) {
        return bufferType != null
                && !bufferType.isBlank()
                && CasualBufferType.parse(bufferType).isFielded();
    }

    public static byte[] toByteArray(ServiceBuffer buffer) {
        if (buffer == null || buffer.isEmpty()) {
            return new byte[0];
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (byte[] part : buffer.getBytes()) {
            if (part != null && part.length > 0) {
                baos.write(part, 0, part.length);
            }
        }
        return baos.toByteArray();
    }

    public static Charset resolveCharset(String charsetOrContentType) {
        if (charsetOrContentType == null || charsetOrContentType.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        return CasualCharsetRules.resolveCharset(charsetOrContentType);
    }

    public static Charset resolveCharset(String explicitCasualCharset, String contentTypeHeader) {
        if (explicitCasualCharset != null && !explicitCasualCharset.isBlank()) {
            return CasualCharsetRules.resolveCharset(explicitCasualCharset);
        }
        return resolveCharset(contentTypeHeader);
    }

    public static Charset detectBufferCharset(ServiceBuffer buffer) {
        if (buffer == null || buffer.isEmpty()) {
            return StandardCharsets.UTF_8;
        }
        return CasualCharsetRules.detectCharset(toByteArray(buffer));
    }

    public static String extractPayload(ServiceBuffer buffer) {
        return extractPayload(buffer, StandardCharsets.UTF_8);
    }

    public static String extractPayload(ServiceBuffer buffer, Charset charset) {
        if (buffer == null || buffer.isEmpty()) {
            return "";
        }
        Charset effectiveCharset = charset != null ? charset : StandardCharsets.UTF_8;
        CasualBufferType bufferType = parseBufferTypeOrJson(buffer.getType());
        byte[] bytes = toByteArray(buffer);
        if (bufferType.isJson()) {
            return new String(bytes, effectiveCharset);
        }
        if (bufferType.isCString()) {
            return CasualCodecRules.stripTrailingNulls(new String(bytes, effectiveCharset));
        }
        if (bufferType.isFielded()) {
            return CasualFieldedBufferCodec.extractFieldedPayload(bytes, effectiveCharset);
        }
        return Base64.getEncoder().encodeToString(bytes);
    }

    public static ServiceBuffer wrapPayload(String bufferType, String payload) {
        return wrapPayload(bufferType, payload, StandardCharsets.UTF_8);
    }

    public static ServiceBuffer wrapPayload(String bufferType, String payload, Charset charset) {
        Charset effectiveCharset = charset != null ? charset : StandardCharsets.UTF_8;
        String rawType = (bufferType != null && !bufferType.isBlank()) ? bufferType.trim() : "JSON";
        CasualBufferType parsedType = CasualBufferType.parse(rawType);
        if (parsedType.isJson()) {
            return wrapJsonPayload(rawType, payload, effectiveCharset);
        }
        if (payload == null || payload.isBlank()) {
            return ServiceBuffer.of(rawType, List.of());
        }
        if (parsedType.isCString()) {
            return ServiceBuffer.of(
                    "CSTRING/",
                    List.of(CasualCodecRules.ensureTrailingNull(payload).getBytes(effectiveCharset)));
        }
        if (parsedType.isFielded()) {
            return wrapFieldedPayload(payload, effectiveCharset);
        }
        return wrapBinaryPayload(rawType, payload, effectiveCharset);
    }

    public static ServiceBuffer wrapPayload(String bufferType, byte[] binaryData) {
        String rawType = (bufferType != null && !bufferType.isBlank()) ? bufferType.trim() : "X_OCTET";
        CasualBufferType parsedType = CasualBufferType.parse(rawType);
        if (parsedType.isJson()) {
            String json = (binaryData != null && binaryData.length > 0)
                    ? new String(binaryData, StandardCharsets.UTF_8)
                    : "{}";
            return ServiceBuffer.of(JsonBuffer.of(json));
        }
        if (binaryData == null || binaryData.length == 0) {
            return ServiceBuffer.of(rawType, List.of());
        }
        if (parsedType.isFielded()) {
            return wrapBinaryFieldedPayload(rawType, binaryData);
        }
        return ServiceBuffer.of(rawType, List.of(binaryData));
    }

    public static byte[] fromHex(String hexString) {
        return hexString == null ? new byte[0] : HexCodec.fromHexLenient(hexString);
    }

    public static String toCanonicalHexDump(byte[] bytes, int maxBytes) {
        return HexCodec.toCanonicalHexDump(bytes != null ? bytes : new byte[0], maxBytes);
    }

    public static String toHexDump(byte[] bytes, int maxBytes) {
        return HexCodec.toHexDump(bytes != null ? bytes : new byte[0], maxBytes);
    }

    public static Charset guessCharset(byte[] bytes, Charset defaultCharset) {
        Charset fallback = defaultCharset != null ? defaultCharset : StandardCharsets.UTF_8;
        return bytes == null ? fallback : CasualCharsetRules.guessCharset(bytes, fallback);
    }

    public static Object tryParsePseudoJson(String text) {
        return text == null ? null : PseudoJsonParser.parse(text).orElse(null);
    }

    private static ServiceBuffer wrapJsonPayload(String rawType, String payload, Charset charset) {
        String json = (payload != null && !payload.isBlank()) ? payload : "{}";
        if (!StandardCharsets.UTF_8.equals(charset)) {
            return ServiceBuffer.of(rawType, List.of(json.getBytes(charset)));
        }
        return ServiceBuffer.of(JsonBuffer.of(json));
    }

    private static ServiceBuffer wrapFieldedPayload(String payload, Charset effectiveCharset) {
        String trimmed = payload.trim();
        if (trimmed.startsWith("{")) {
            try {
                return ServiceBuffer.of(
                        "CFIELD/",
                        List.of(CasualFieldedBufferCodec.encodeJsonToFieldedBytes(trimmed, effectiveCharset)));
            } catch (IOException | RuntimeException e) {
                LOG.error(
                        "[CASUAL-FIELDED-ENCODE-FAIL] Failed to encode JSON payload into .FIELDED (FML) buffer: {}",
                        e.getMessage() != null ? CasualMediationRules.sanitizeLogValue(e.getMessage()) : "unknown",
                        e);
            }
        }
        try {
            return ServiceBuffer.of("CFIELD/", List.of(Base64.getDecoder().decode(trimmed)));
        } catch (IllegalArgumentException e) {
            LOG.error(
                    "[CASUAL-FIELDED-INVALID-PAYLOAD] Payload for CFIELD/ is neither valid JSON nor valid Base64 binary buffer. Returning empty buffer.");
            return ServiceBuffer.of("CFIELD/", List.of(new byte[0]));
        }
    }

    private static ServiceBuffer wrapBinaryPayload(String rawType, String payload, Charset effectiveCharset) {
        try {
            return ServiceBuffer.of(rawType, List.of(Base64.getDecoder().decode(payload.trim())));
        } catch (IllegalArgumentException e) {
            return ServiceBuffer.of(rawType, List.of(payload.getBytes(effectiveCharset)));
        }
    }

    private static ServiceBuffer wrapBinaryFieldedPayload(String rawType, byte[] binaryData) {
        String str = new String(binaryData, StandardCharsets.UTF_8).trim();
        if (str.startsWith("{")) {
            return wrapPayload(rawType, str, StandardCharsets.UTF_8);
        }
        try {
            return ServiceBuffer.of("CFIELD/", List.of(Base64.getDecoder().decode(str)));
        } catch (IllegalArgumentException ignored) {
            return ServiceBuffer.of(rawType, List.of(binaryData));
        }
    }
}
