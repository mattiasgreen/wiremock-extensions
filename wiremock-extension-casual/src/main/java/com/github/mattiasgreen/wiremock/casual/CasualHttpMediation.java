package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualBufferType;
import com.github.mattiasgreen.wiremock.casual.core.CasualMediationRules;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.DataTruncationSettings;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.ImmutableRequest;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import se.laz.casual.api.buffer.type.ServiceBuffer;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.api.flags.TransactionState;
import se.laz.casual.api.xa.XAReturnCode;
import se.laz.casual.network.ProtocolVersion;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueRequestMessage;
import se.laz.casual.network.protocol.messages.queue.CasualEnqueueRequestMessage;
import se.laz.casual.network.protocol.messages.queue.EnqueueMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;

/**
 * Deep module encapsulating all translation and synthesis between binary Casual XATMI protocol
 * structures and WireMock HTTP requests, responses, headers, and {@link ServeEvent} instances.
 */
public final class CasualHttpMediation {

    private static final String DEFAULT_BASE_URL = "http://localhost:8080";

    private CasualHttpMediation() {}

    public static ImmutableRequest buildProbeRequest(String baseUrl, CasualServiceCallRequestMessage req) {
        return buildProbeRequest(baseUrl, req, null);
    }

    public static ImmutableRequest buildProbeRequest(
            String baseUrl, CasualServiceCallRequestMessage req, String clientIp) {
        String serviceName = req.getServiceName();
        ServiceBuffer requestBuffer = req.getServiceBuffer();
        String bufferType = CasualHeaderMediation.resolveBufferTypeName(requestBuffer);
        Charset requestCharset = CasualBufferUtils.detectBufferCharset(requestBuffer);
        String requestPayload = CasualBufferUtils.extractPayload(requestBuffer, requestCharset);
        String executionId = resolveExecutionId(req.getExecution());

        CasualBufferType parsedType = CasualBufferUtils.parseBufferTypeOrJson(bufferType);
        String contentType = parsedType.isJson()
                        || (parsedType.isFielded() && requestPayload.trim().startsWith("{"))
                ? "application/json"
                : "application/octet-stream";

        ImmutableRequest.Builder requestBuilder = ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl(resolveBaseUrl(baseUrl) + "/__casual/services/" + serviceName)
                .withHeader("Content-Type", contentType)
                .withHeader("X-WireMock-Protocol", "casual")
                .withHeader("X-Casual-Service", serviceName)
                .withHeader("X-Casual-Buffer-Type", bufferType)
                .withHeader("X-Casual-Execution", executionId);

        CasualHeaderMediation.attachClientAndCharsetHeaders(requestBuilder, clientIp, requestCharset);
        CasualHeaderMediation.attachXidHeaders(requestBuilder, req.getXid());
        CasualHeaderMediation.attachParentSpanHeader(requestBuilder, req);
        if (requestPayload.trim().startsWith("{")) {
            CasualHeaderMediation.extractJsonTracingHeaders(requestPayload, requestBuilder);
        }

        return requestBuilder
                .withBody(requestPayload.getBytes(StandardCharsets.UTF_8))
                .build();
    }

    public record ExecutionResult(
            CasualServiceCallReplyMessage reply,
            ServeEvent serveEvent,
            Optional<XAReturnCode> prepareVote,
            Optional<XAReturnCode> commitVote,
            Optional<XAReturnCode> rollbackVote) {}

    public static ExecutionResult translateOfflineStub(
            CasualServiceCallRequestMessage req, StubMapping stub, Request wiremockRequest, CasualStorePort storePort) {
        ResponseDefinition responseDef = stub.getResponse();
        HttpHeaders headers = responseDef.getHeaders();
        ErrorState errorState = CasualHeaderMediation.resolveErrorState(headers, responseDef.getStatus());
        long userSuppliedError = CasualHeaderMediation.resolveUserSuppliedError(headers);
        TransactionState transactionState = CasualHeaderMediation.resolveTransactionState(headers, errorState);

        Optional<XAReturnCode> prepareVote =
                CasualHeaderMediation.extractVoteOverride(headers, "X-Casual-XA-Prepare-Vote");
        Optional<XAReturnCode> commitVote =
                CasualHeaderMediation.extractVoteOverride(headers, "X-Casual-XA-Commit-Vote");
        Optional<XAReturnCode> rollbackVote =
                CasualHeaderMediation.extractVoteOverride(headers, "X-Casual-XA-Rollback-Vote");

        String respBody = resolveResponseBody(responseDef, storePort);
        String replyBufferType = CasualHeaderMediation.resolveReplyBufferType(headers, req.getServiceBuffer());
        Charset replyCharset = CasualHeaderMediation.resolveReplyCharset(headers);
        ServiceBuffer replyBuffer =
                buildReplyBuffer(replyBufferType, respBody, responseDef.getByteBody(), replyCharset);

        ServeEvent serveEvent = buildOfflineServeEvent(stub, wiremockRequest, responseDef, respBody);
        CasualServiceCallReplyMessage reply =
                buildReplyMessage(req, errorState, userSuppliedError, transactionState, replyBuffer);
        return new ExecutionResult(reply, serveEvent, prepareVote, commitVote, rollbackVote);
    }

    public static ServeEvent buildOfflineServeEvent(
            StubMapping stub, Request wiremockRequest, ResponseDefinition responseDef, String body) {
        Response.Builder responseBuilder =
                Response.response().status(responseDef.getStatus()).headers(responseDef.getHeaders());
        if (responseDef.getBody() != null) {
            responseBuilder.body(responseDef.getBody());
        } else if (responseDef.getByteBody() != null) {
            responseBuilder.body(responseDef.getByteBody());
        } else {
            responseBuilder.body(body != null ? body : "");
        }
        return completeServeEvent(
                ServeEvent.of(wiremockRequest).withStubMapping(stub).withResponseDefinition(responseDef),
                responseBuilder.build());
    }

    public static ServeEvent buildProxiedServeEvent(
            StubMapping stub, Request wiremockRequest, String targetUrl, CasualServiceCallReplyMessage upstreamReply) {
        ErrorState errorState = upstreamReply.getError();
        int statusCode = CasualMediationRules.mapErrorStateToHttpStatus(errorState);
        ServiceBuffer replyBuffer = upstreamReply.getServiceBuffer();
        byte[] rawBytes = CasualBufferUtils.toByteArray(replyBuffer);
        String replyPayload = CasualBufferUtils.extractPayload(replyBuffer);
        String replyBufferType = CasualHeaderMediation.resolveBufferTypeName(replyBuffer);

        CasualBufferType parsedType = CasualBufferUtils.parseBufferTypeOrJson(replyBufferType);
        HttpHeaders headers = new HttpHeaders(
                new HttpHeader("Content-Type", parsedType.contentTypeForPayload(replyPayload)),
                new HttpHeader("X-Casual-Error-State", errorState.name()),
                new HttpHeader(
                        "X-Casual-Transaction-State",
                        upstreamReply.getTransactionState().name()),
                new HttpHeader("X-Casual-Buffer-Type", replyBufferType));

        ResponseDefinition responseDef = ResponseDefinitionBuilder.responseDefinition()
                .proxiedFrom(targetUrl)
                .withStatus(statusCode)
                .withHeaders(headers)
                .withBody(replyPayload)
                .build();

        byte[] bodyForResponse = isTextualServeEventBody(parsedType, replyPayload)
                ? replyPayload.getBytes(StandardCharsets.UTF_8)
                : rawBytes;
        Response response = Response.response()
                .status(statusCode)
                .headers(headers)
                .body(bodyForResponse)
                .build();
        return completeServeEvent(
                ServeEvent.of(wiremockRequest).withStubMapping(stub).withResponseDefinition(responseDef), response);
    }

    public static ServeEvent buildUnmatchedServeEvent(Request wiremockRequest, ErrorState errorState) {
        String errName = errorState != null ? errorState.name() : "TPENOENT";
        int status = errorState == ErrorState.TPEITYPE ? 415 : 404;
        Response response = Response.response()
                .status(status)
                .headers(new HttpHeaders(
                        new HttpHeader("Content-Type", "application/json"),
                        new HttpHeader("X-Casual-Error-State", errName),
                        new HttpHeader("X-Casual-Service", wiremockRequest.getHeader("X-Casual-Service"))))
                .body(String.format(
                        Locale.ROOT,
                        "{\"error\": \"%s\", \"message\": \"Service unmatched in WireMock stubs\"}",
                        errName))
                .build();
        return completeServeEvent(
                ServeEvent.of(wiremockRequest).withResponseDefinition(ResponseDefinition.notConfigured()), response);
    }

    public static CasualServiceCallReplyMessage buildErrorReply(
            CasualServiceCallRequestMessage req, ErrorState errorState) {
        CasualServiceCallReplyMessage.Builder replyBuilder = CasualServiceCallReplyMessage.createBuilder()
                .setProtocolVersion(ProtocolVersion.VERSION_1_0)
                .setExecution(req != null ? req.getExecution() : UUID.randomUUID())
                .setError(errorState)
                .setTransactionState(TransactionState.TX_ACTIVE)
                .setServiceBuffer(ServiceBuffer.empty());
        if (req != null && req.getXid() != null) {
            replyBuilder.setXid(req.getXid());
        }
        return replyBuilder.build();
    }

    public static ImmutableRequest buildQueueEnqueueProbeRequest(String baseUrl, CasualEnqueueRequestMessage req) {
        String queueName = req.getQueueName();
        EnqueueMessage em = req.getMessage();
        ServiceBuffer payloadBuffer = em != null ? em.getPayload() : null;
        String bufferType = CasualHeaderMediation.resolveBufferTypeName(payloadBuffer);
        String requestPayload = CasualBufferUtils.extractPayload(payloadBuffer);

        ImmutableRequest.Builder builder = ImmutableRequest.create()
                .withMethod(RequestMethod.fromString("ENQUEUE"))
                .withAbsoluteUrl(resolveBaseUrl(baseUrl) + "/__casual/queues/" + queueName + "/enqueue")
                .withHeader("Content-Type", "application/json")
                .withHeader("X-WireMock-Protocol", "casual")
                .withHeader("X-Casual-Queue", queueName)
                .withHeader("X-Casual-Operation", "enqueue")
                .withHeader("X-Casual-Buffer-Type", bufferType)
                .withHeader("X-Casual-Execution", resolveExecutionId(req.getExecution()));

        CasualHeaderMediation.attachSimpleXidHeader(builder, req.getXid());
        return builder.withBody(requestPayload.getBytes(StandardCharsets.UTF_8)).build();
    }

    public static ImmutableRequest buildQueueDequeueProbeRequest(String baseUrl, CasualDequeueRequestMessage req) {
        String queueName = req.getQueueName();
        ImmutableRequest.Builder builder = ImmutableRequest.create()
                .withMethod(RequestMethod.fromString("DEQUEUE"))
                .withAbsoluteUrl(resolveBaseUrl(baseUrl) + "/__casual/queues/" + queueName + "/dequeue")
                .withHeader("Content-Type", "application/json")
                .withHeader("X-WireMock-Protocol", "casual")
                .withHeader("X-Casual-Queue", queueName)
                .withHeader("X-Casual-Operation", "dequeue")
                .withHeader("X-Casual-Execution", resolveExecutionId(req.getExecution()));

        CasualHeaderMediation.attachSimpleXidHeader(builder, req.getXid());
        return builder.withBody(new byte[0]).build();
    }

    public static ServeEvent buildQueueServeEvent(
            Request wiremockRequest, int statusCode, String messageJson, String queueName, String operation) {
        Response response = Response.response()
                .status(statusCode)
                .headers(new HttpHeaders(
                        new HttpHeader("Content-Type", "application/json"),
                        new HttpHeader("X-WireMock-Protocol", "casual"),
                        new HttpHeader("X-Casual-Queue", queueName),
                        new HttpHeader("X-Casual-Operation", operation)))
                .body(messageJson.getBytes(StandardCharsets.UTF_8))
                .build();
        return completeServeEvent(
                ServeEvent.of(wiremockRequest).withResponseDefinition(ResponseDefinition.ok()), response);
    }

    private static ServeEvent completeServeEvent(ServeEvent serveEvent, Response response) {
        serveEvent.beforeSend();
        serveEvent.afterSend();
        return serveEvent.complete(response, DataTruncationSettings.DEFAULTS);
    }

    private static boolean isTextualServeEventBody(CasualBufferType type, String replyPayload) {
        return type.isTextPayload() || (type.isFielded() && replyPayload.trim().startsWith("{"));
    }

    private static String resolveResponseBody(ResponseDefinition responseDef, CasualStorePort storePort) {
        if (responseDef.getBody() != null) {
            return responseDef.getBody();
        }
        if (responseDef.getBase64Body() != null) {
            return responseDef.getBase64Body();
        }
        if (responseDef.getReponseBody() != null) {
            return responseDef.getReponseBody().asString();
        }
        if (responseDef.getBodyFileName() != null && storePort != null) {
            return storePort.readBodyFromFile(responseDef.getBodyFileName());
        }
        return null;
    }

    private static ServiceBuffer buildReplyBuffer(
            String replyBufferType, String respBody, byte[] rawByteBody, Charset replyCharset) {
        if (respBody != null && !respBody.isBlank()) {
            return CasualBufferUtils.wrapPayload(replyBufferType, respBody, replyCharset);
        }
        if (rawByteBody != null && rawByteBody.length > 0) {
            return CasualBufferUtils.wrapPayload(replyBufferType, rawByteBody);
        }
        return ServiceBuffer.empty();
    }

    private static CasualServiceCallReplyMessage buildReplyMessage(
            CasualServiceCallRequestMessage req,
            ErrorState errorState,
            long userSuppliedError,
            TransactionState transactionState,
            ServiceBuffer replyBuffer) {
        CasualServiceCallReplyMessage.Builder replyBuilder = CasualServiceCallReplyMessage.createBuilder()
                .setProtocolVersion(ProtocolVersion.VERSION_1_0)
                .setExecution(req.getExecution())
                .setError(errorState)
                .setUserSuppliedError(userSuppliedError)
                .setTransactionState(transactionState)
                .setServiceBuffer(replyBuffer);
        if (req.getXid() != null) {
            replyBuilder.setXid(req.getXid());
        }
        return replyBuilder.build();
    }

    private static String resolveExecutionId(UUID execution) {
        return (execution != null ? execution : UUID.randomUUID()).toString();
    }

    private static String resolveBaseUrl(String baseUrl) {
        return (baseUrl != null && !baseUrl.isBlank()) ? baseUrl : DEFAULT_BASE_URL;
    }
}
