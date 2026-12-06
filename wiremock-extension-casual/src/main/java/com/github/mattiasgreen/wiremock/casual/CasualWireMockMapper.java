package com.github.mattiasgreen.wiremock.casual;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.net.http.HttpResponse;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import se.laz.casual.api.buffer.CasualBufferUtils;
import se.laz.casual.api.buffer.type.JsonBuffer;
import se.laz.casual.api.buffer.type.ServiceBuffer;
import se.laz.casual.api.flags.AtmiFlags;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.api.flags.Flag;
import se.laz.casual.api.flags.TransactionState;
import se.laz.casual.api.network.protocol.messages.CasualNWMessageType;
import se.laz.casual.api.network.protocol.messages.exception.CasualProtocolException;
import se.laz.casual.api.xa.XAReturnCode;
import se.laz.casual.api.xa.XID;
import se.laz.casual.jca.SpanId;
import se.laz.casual.network.ProtocolVersion;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;

/**
 * Pure protocol and HTTP/WireMock translation helpers for {@link CasualWireMockGateway}.
 */
final class CasualWireMockMapper {

    static final String CASUAL_SERVICE_PREFIX = "/__casual/services/";

    private CasualWireMockMapper() {}

    static ProtocolVersion determineProtocolVersion(CasualServiceCallRequestMessage req) {
        if (req != null && req.getType() == CasualNWMessageType.SERVICE_CALL_REQUEST_V_1_3) {
            return ProtocolVersion.VERSION_1_3;
        }
        return ProtocolVersion.VERSION_1_0;
    }

    static String resolveBufferType(ServiceBuffer buffer) {
        return (buffer != null && !buffer.isEmpty()) ? buffer.getType() : "JSON";
    }

    static CasualServiceCallRequestMessage normalizeRequestForVersion(
            CasualServiceCallRequestMessage req, ProtocolVersion upstreamVersion) {
        if (upstreamVersion == null || !needsRequestRebuild(req, upstreamVersion)) {
            return req;
        }
        CasualServiceCallRequestMessage.Builder builder = CasualServiceCallRequestMessage.createBuilder()
                .setProtocolVersion(upstreamVersion)
                .setExecution(req.getExecution())
                .setServiceName(req.getServiceName())
                .setTimeout(req.getTimeout())
                .setParentName(req.getParentName())
                .setXid(req.getXid())
                .setXatmiFlags(req.getXatmiFlags())
                .setServiceBuffer(req.getServiceBuffer());
        SpanId parentSpan = resolveParentSpan(req, upstreamVersion);
        if (parentSpan != null) {
            builder.setParentSpan(parentSpan);
        }
        return builder.build();
    }

    private static boolean needsRequestRebuild(CasualServiceCallRequestMessage req, ProtocolVersion upstreamVersion) {
        CasualNWMessageType expectedType = upstreamVersion.isGreaterThanOrEqualTo(ProtocolVersion.VERSION_1_3)
                ? CasualNWMessageType.SERVICE_CALL_REQUEST_V_1_3
                : CasualNWMessageType.SERVICE_CALL_REQUEST;
        return req.getType() != expectedType;
    }

    private static SpanId resolveParentSpan(CasualServiceCallRequestMessage req, ProtocolVersion upstreamVersion) {
        SpanId span = null;
        try {
            span = req.getParentSpan();
        } catch (CasualProtocolException ignored) {
            // Protocol 1.0 requests do not carry a parent span
        }
        if (span == null && upstreamVersion.isGreaterThanOrEqualTo(ProtocolVersion.VERSION_1_3)) {
            return SpanId.of();
        }
        return span;
    }

    static CasualServiceCallRequestMessage buildSyntheticRequest(
            String domainName, String serviceName, String requestPayload) {
        return CasualServiceCallRequestMessage.createBuilder()
                .setProtocolVersion(ProtocolVersion.VERSION_1_0)
                .setExecution(UUID.randomUUID())
                .setServiceName(serviceName)
                .setTimeout(10000L)
                .setParentName(domainName)
                .setParentSpan(SpanId.of())
                .setXid(XID.NULL_XID)
                .setXatmiFlags(Flag.of(AtmiFlags.NOFLAG))
                .setServiceBuffer(ServiceBuffer.of(JsonBuffer.of(requestPayload)))
                .build();
    }

    static String resolveServiceName(ServeEvent serveEvent) {
        String serviceName = serveEvent.getRequest().getHeader("X-Casual-Service");
        if (serviceName != null && !serviceName.isBlank()) {
            return serviceName;
        }
        String url = serveEvent.getRequest().getUrl();
        if (url != null && url.startsWith(CASUAL_SERVICE_PREFIX)) {
            return url.substring(CASUAL_SERVICE_PREFIX.length());
        }
        return "casual/default";
    }

    static ResponseDefinition toResponseDefinition(CasualServiceCallReplyMessage upstreamReply) {
        ErrorState errorState = upstreamReply.getError();
        int statusCode = toProxyHttpStatus(errorState);
        String replyPayload = CasualBufferUtils.extractPayload(upstreamReply.getServiceBuffer());
        ResponseDefinitionBuilder builder = ResponseDefinitionBuilder.responseDefinition()
                .withStatus(statusCode)
                .withHeader("Content-Type", "application/json")
                .withHeader("X-Casual-Error-State", errorState.name())
                .withHeader(
                        "X-Casual-Transaction-State",
                        upstreamReply.getTransactionState().name())
                .withBody(replyPayload);

        if (upstreamReply.getUserDefinedCode() != 0) {
            builder.withHeader("X-Casual-User-Supplied-Error", String.valueOf(upstreamReply.getUserDefinedCode()));
        }
        return builder.build();
    }

    static CasualServiceCallReplyMessage buildMatchedReply(
            CasualServiceCallRequestMessage req, HttpResponse<String> response) {
        ErrorState errorState = resolveErrorState(response);
        long userSuppliedError = parseUserSuppliedError(response);
        TransactionState transactionState = resolveTransactionState(response, errorState);
        ServiceBuffer replyBuffer = buildReplyBuffer(response);

        ProtocolVersion version = determineProtocolVersion(req);
        CasualServiceCallReplyMessage.Builder replyBuilder = CasualServiceCallReplyMessage.createBuilder()
                .setProtocolVersion(version)
                .setExecution(req.getExecution())
                .setError(errorState)
                .setUserSuppliedError(userSuppliedError)
                .setTransactionState(transactionState)
                .setServiceBuffer(replyBuffer);
        if (version.isLessThan(ProtocolVersion.VERSION_1_3)) {
            replyBuilder.setXid(req.getXid());
        }
        return replyBuilder.build();
    }

    static CasualServiceCallReplyMessage buildErrorReply(CasualServiceCallRequestMessage req, ErrorState errorState) {
        ProtocolVersion version = determineProtocolVersion(req);
        CasualServiceCallReplyMessage.Builder replyBuilder = CasualServiceCallReplyMessage.createBuilder()
                .setProtocolVersion(version)
                .setExecution(req != null ? req.getExecution() : UUID.randomUUID())
                .setError(errorState)
                .setTransactionState(TransactionState.TX_ACTIVE)
                .setServiceBuffer(ServiceBuffer.empty());
        if (version.isLessThan(ProtocolVersion.VERSION_1_3) && req != null) {
            replyBuilder.setXid(req.getXid());
        }
        return replyBuilder.build();
    }

    static Optional<XAReturnCode> parseVoteOverride(HttpResponse<String> response, String headerName) {
        Optional<String> voteHeader = response.headers().firstValue(headerName);
        if (voteHeader.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(XAReturnCode.valueOf(voteHeader.get().trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException ignored) {
            // Ignore unrecognised XA vote override header values
            return Optional.empty();
        }
    }

    private static ErrorState resolveErrorState(HttpResponse<String> response) {
        int statusCode = response.statusCode();
        Optional<String> customErrorHeader = response.headers().firstValue("X-Casual-Error-State");
        if (customErrorHeader.isPresent()) {
            try {
                return ErrorState.valueOf(customErrorHeader.get().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return isSuccessStatus(statusCode) ? ErrorState.OK : ErrorState.TPESVCFAIL;
            }
        }
        if (isSuccessStatus(statusCode)) {
            return ErrorState.OK;
        }
        return mapHttpStatusToErrorState(statusCode);
    }

    private static ErrorState mapHttpStatusToErrorState(int statusCode) {
        return switch (statusCode) {
            case 400 -> ErrorState.TPEINVAL;
            case 404 -> ErrorState.TPENOENT;
            case 408, 504 -> ErrorState.TPETIME;
            case 429 -> ErrorState.TPELIMIT;
            case 502, 503 -> ErrorState.TPESVCERR;
            default -> ErrorState.TPESVCFAIL;
        };
    }

    private static boolean isSuccessStatus(int statusCode) {
        return statusCode >= 200 && statusCode < 300;
    }

    private static int toProxyHttpStatus(ErrorState errorState) {
        return switch (errorState) {
            case OK -> 200;
            case TPENOENT -> 404;
            case TPEINVAL -> 400;
            case TPETIME -> 504;
            case TPESVCERR -> 502;
            default -> 500;
        };
    }

    private static long parseUserSuppliedError(HttpResponse<String> response) {
        Optional<String> userErrorHeader = response.headers()
                .firstValue("X-Casual-User-Supplied-Error")
                .or(() -> response.headers().firstValue("X-Casual-User-Code"))
                .or(() -> response.headers().firstValue("X-Casual-User-Defined-Code"));
        if (userErrorHeader.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(userErrorHeader.get().trim());
        } catch (NumberFormatException ignored) {
            // Default to 0 when user-supplied error header is non-numeric
            return 0L;
        }
    }

    private static TransactionState resolveTransactionState(HttpResponse<String> response, ErrorState errorState) {
        Optional<String> txStateHeader = response.headers().firstValue("X-Casual-Transaction-State");
        if (txStateHeader.isPresent()) {
            try {
                return TransactionState.valueOf(txStateHeader.get().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                // Fall back to default TX_ACTIVE when header is unrecognised
                return TransactionState.TX_ACTIVE;
            }
        }
        return errorState != ErrorState.OK ? TransactionState.ROLLBACK_ONLY : TransactionState.TX_ACTIVE;
    }

    private static ServiceBuffer buildReplyBuffer(HttpResponse<String> response) {
        String respBody = response.body();
        if (respBody == null || respBody.isBlank()) {
            return ServiceBuffer.empty();
        }
        String bufferType =
                response.headers().firstValue("X-Casual-Buffer-Type").orElse("JSON");
        return CasualBufferUtils.wrapPayload(bufferType, respBody);
    }
}
