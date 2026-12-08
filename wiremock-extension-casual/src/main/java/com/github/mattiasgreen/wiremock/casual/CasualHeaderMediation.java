package com.github.mattiasgreen.wiremock.casual;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.mattiasgreen.wiremock.casual.core.CasualMediationRules;
import com.github.mattiasgreen.wiremock.casual.core.HexCodec;
import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.ImmutableRequest;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import javax.transaction.xa.Xid;
import se.laz.casual.api.buffer.type.ServiceBuffer;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.api.flags.TransactionState;
import se.laz.casual.api.network.protocol.messages.CasualNWMessageType;
import se.laz.casual.api.xa.XAReturnCode;
import se.laz.casual.api.xa.XID;
import se.laz.casual.jca.SpanId;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;

/**
 * Package-private header extraction and attachment helpers for {@link CasualHttpMediation}.
 */
final class CasualHeaderMediation {

    private CasualHeaderMediation() {}

    static ErrorState resolveErrorState(HttpHeaders headers, int statusCode) {
        Optional<String> headerVal = firstHeaderValue(headers, "X-Casual-Error-State");
        if (headerVal.isPresent()) {
            try {
                return ErrorState.valueOf(headerVal.get().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return (statusCode >= 200 && statusCode < 300) ? ErrorState.OK : ErrorState.TPESVCFAIL;
            }
        }
        return CasualMediationRules.mapHttpStatusToErrorState(statusCode);
    }

    static long resolveUserSuppliedError(HttpHeaders headers) {
        Optional<String> val = firstHeaderValue(headers, "X-Casual-User-Supplied-Error")
                .or(() -> firstHeaderValue(headers, "X-Casual-User-Code"))
                .or(() -> firstHeaderValue(headers, "X-Casual-User-Defined-Code"));
        if (val.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(val.get().trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static TransactionState resolveTransactionState(HttpHeaders headers, ErrorState errorState) {
        Optional<String> txVal = firstHeaderValue(headers, "X-Casual-Transaction-State");
        if (txVal.isPresent()) {
            try {
                return TransactionState.valueOf(txVal.get().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return TransactionState.TX_ACTIVE;
            }
        }
        return errorState != ErrorState.OK ? TransactionState.ROLLBACK_ONLY : TransactionState.TX_ACTIVE;
    }

    static String resolveReplyBufferType(HttpHeaders headers, ServiceBuffer requestBuffer) {
        return firstHeaderValue(headers, "X-Casual-Buffer-Type").orElseGet(() -> resolveBufferTypeName(requestBuffer));
    }

    static Charset resolveReplyCharset(HttpHeaders headers) {
        if (headers == null) {
            return StandardCharsets.UTF_8;
        }
        return CasualBufferUtils.resolveCharset(
                firstHeaderValue(headers, "X-Casual-Charset").orElse(null),
                firstHeaderValue(headers, "Content-Type").orElse(null));
    }

    static Optional<XAReturnCode> extractVoteOverride(HttpHeaders headers, String headerName) {
        Optional<String> val = firstHeaderValue(headers, headerName);
        if (val.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(XAReturnCode.valueOf(val.get().trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }

    static void attachClientAndCharsetHeaders(
            ImmutableRequest.Builder builder, String clientIp, Charset requestCharset) {
        if (clientIp != null && !clientIp.isBlank()) {
            builder.withClientIp(clientIp).withHeader("X-Forwarded-For", clientIp);
        }
        if (!StandardCharsets.UTF_8.equals(requestCharset)) {
            builder.withHeader("X-Casual-Charset", requestCharset.name());
        }
    }

    static void attachXidHeaders(ImmutableRequest.Builder builder, Xid xid) {
        if (xid == null || XID.NULL_XID.equals(xid)) {
            return;
        }
        builder.withHeader("X-Casual-Xid", formatXid(xid));
        builder.withHeader("X-Casual-Gtrid", toHex(xid.getGlobalTransactionId()));
        builder.withHeader("X-Casual-Bqual", toHex(xid.getBranchQualifier()));
        builder.withHeader("X-Casual-Format-Id", String.valueOf(xid.getFormatId()));
    }

    static void attachSimpleXidHeader(ImmutableRequest.Builder builder, Xid xid) {
        if (xid != null && !XID.NULL_XID.equals(xid)) {
            builder.withHeader("X-Casual-Xid", formatXid(xid));
        }
    }

    static void attachParentSpanHeader(ImmutableRequest.Builder builder, CasualServiceCallRequestMessage req) {
        if (req.getType() == CasualNWMessageType.SERVICE_CALL_REQUEST) {
            return;
        }
        SpanId parentSpan = req.getParentSpan();
        if (parentSpan != null) {
            builder.withHeader("X-Casual-Parent-Span", parentSpan.toString());
        }
    }

    static void extractJsonTracingHeaders(String json, ImmutableRequest.Builder requestBuilder) {
        try {
            JsonNode root = Json.read(json, JsonNode.class);
            if (root == null) {
                return;
            }
            copyJsonFieldToHeader(root, "traceparent", "traceparent", requestBuilder);
            copyJsonFieldToHeader(root, "tracestate", "tracestate", requestBuilder);
            if (!copyJsonFieldToHeader(root, "X-Correlation-Id", "X-Correlation-Id", requestBuilder)) {
                copyJsonFieldToHeader(root, "CORRELATION_ID", "X-Correlation-Id", requestBuilder);
            }
        } catch (RuntimeException ignored) {
            // Non-JSON payloads do not contribute tracing headers
        }
    }

    static String resolveBufferTypeName(ServiceBuffer buffer) {
        return (buffer != null && !buffer.isEmpty()) ? buffer.getType() : "JSON";
    }

    private static boolean copyJsonFieldToHeader(
            JsonNode root, String fieldName, String headerName, ImmutableRequest.Builder builder) {
        if (root.has(fieldName)) {
            builder.withHeader(headerName, root.get(fieldName).asText());
            return true;
        }
        return false;
    }

    private static Optional<String> firstHeaderValue(HttpHeaders headers, String name) {
        if (headers == null) {
            return Optional.empty();
        }
        HttpHeader header = headers.getHeader(name);
        return (header != null && header.isPresent()) ? Optional.of(header.firstValue()) : Optional.empty();
    }

    private static String formatXid(Xid xid) {
        return String.format(
                Locale.ROOT,
                "%d:%s:%s",
                xid.getFormatId(),
                toHex(xid.getGlobalTransactionId()),
                toHex(xid.getBranchQualifier()));
    }

    private static String toHex(byte[] bytes) {
        return bytes == null ? "" : HexCodec.toHexLower(bytes);
    }
}
