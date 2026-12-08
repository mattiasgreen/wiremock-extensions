package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualBufferType;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import se.laz.casual.api.flags.ErrorState;

/**
 * Result of a Casual service call (tpcall), encapsulating execution metadata,
 * ATMI error state, user return code, and payload.
 */
public record CasualCallResult(
        String serviceName,
        ErrorState errorState,
        long userCode,
        UUID execution,
        String bufferType,
        String payload,
        long durationMs) {

    public CasualCallResult {
        Objects.requireNonNull(serviceName, "serviceName must not be null");
        Objects.requireNonNull(errorState, "errorState must not be null");
    }

    /**
     * Returns true if the service call succeeded (ATMI error state is OK).
     */
    public boolean isSuccess() {
        return errorState == ErrorState.OK;
    }

    /**
     * Returns the parsed {@link CasualBufferType} ADT, defaulting blank/null to {@link CasualBufferType.Json}.
     */
    public CasualBufferType resolvedBufferType() {
        return CasualBufferUtils.parseBufferTypeOrJson(bufferType);
    }

    /**
     * Returns true if this reply is a JSON buffer.
     */
    public boolean isJson() {
        return resolvedBufferType().isJson();
    }

    /**
     * Returns the raw payload bytes:
     * <ul>
     *   <li>UTF-8 bytes for JSON and CSTRING text buffers (never speculatively Base64-decoded)</li>
     *   <li>UTF-8 bytes for decoded JSON Fielded payloads, or Base64-decoded bytes for raw Fielded payloads</li>
     *   <li>Base64-decoded bytes for binary ({@code X_OCTET} / custom) buffers when valid Base64, else UTF-8</li>
     * </ul>
     */
    public byte[] getBytes() {
        if (payload == null || payload.isEmpty()) {
            return new byte[0];
        }
        CasualBufferType type = resolvedBufferType();
        if (type.isTextPayload()) {
            return payload.getBytes(StandardCharsets.UTF_8);
        }
        if (type.isFielded() && payload.trim().startsWith("{")) {
            return payload.getBytes(StandardCharsets.UTF_8);
        }
        try {
            return Base64.getDecoder().decode(payload.trim());
        } catch (IllegalArgumentException e) {
            return payload.getBytes(StandardCharsets.UTF_8);
        }
    }

    /**
     * Returns a formatted canonical hex dump of the payload bytes.
     */
    public String toHexDump(int maxBytes) {
        return CasualBufferUtils.toCanonicalHexDump(getBytes(), maxBytes);
    }
}
