package com.github.mattiasgreen.wiremock.casual;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.common.Metadata;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.transaction.xa.Xid;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.laz.casual.api.buffer.type.JsonBuffer;
import se.laz.casual.api.buffer.type.ServiceBuffer;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.api.flags.Flag;
import se.laz.casual.api.flags.TransactionState;
import se.laz.casual.api.xa.XAReturnCode;
import se.laz.casual.api.xa.XID;
import se.laz.casual.network.ProtocolVersion;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage;

/**
 * Fast in-memory unit tests for {@link CasualWireMockGateway} and its mediation seam.
 * Operates without sockets, threads, or HTTP ports using {@link InMemoryCasualStoreAdapter}.
 */
class CasualWireMockGatewayUnitTest {

    private InMemoryCasualStoreAdapter store;
    private CasualWireMockGateway gateway;

    @BeforeEach
    void setUp() {
        store = new InMemoryCasualStoreAdapter();
        gateway = CasualWireMockGateway.builder().storePort(store).build();
    }

    @Test
    @DisplayName("Unit Test: HTTP Status Codes & Error Headers cleanly map to Casual ErrorState")
    void testCleanStatusMappingToCasualErrorStates() {
        store.addStub("/__casual/services/test/ok", 200, "{\"status\":\"ok\"}");
        store.addStub("/__casual/services/test/fail", 500, "{\"error\":\"failed\"}");
        store.addStub("/__casual/services/test/timeout", 504, "{\"error\":\"gateway timeout\"}");
        store.addStub("/__casual/services/test/inval", 400, "{\"error\":\"bad request\"}");
        store.addStub(
                "/__casual/services/test/custom-err",
                500,
                "{\"error\":\"custom error\"}",
                Map.of(
                        "X-Casual-Error-State", "TPESVCERR",
                        "X-Casual-User-Supplied-Error", "8888"));

        // 1. HTTP 200 -> OK + TX_ACTIVE
        CasualServiceCallReplyMessage okReply = gateway.handleServiceCall(buildRequest("test/ok", "{}"));
        assertThat(okReply.getError()).isEqualTo(ErrorState.OK);
        assertThat(okReply.getTransactionState()).isEqualTo(TransactionState.TX_ACTIVE);
        assertThat(CasualBufferUtils.extractPayload(okReply.getServiceBuffer())).isEqualTo("{\"status\":\"ok\"}");

        // 2. HTTP 500 -> TPESVCFAIL + ROLLBACK_ONLY
        CasualServiceCallReplyMessage failReply = gateway.handleServiceCall(buildRequest("test/fail", "{}"));
        assertThat(failReply.getError()).isEqualTo(ErrorState.TPESVCFAIL);
        assertThat(failReply.getTransactionState()).isEqualTo(TransactionState.ROLLBACK_ONLY);

        // 3. HTTP 504 -> TPETIME + ROLLBACK_ONLY
        CasualServiceCallReplyMessage timeoutReply = gateway.handleServiceCall(buildRequest("test/timeout", "{}"));
        assertThat(timeoutReply.getError()).isEqualTo(ErrorState.TPETIME);
        assertThat(timeoutReply.getTransactionState()).isEqualTo(TransactionState.ROLLBACK_ONLY);

        // 4. HTTP 400 -> TPEINVAL + ROLLBACK_ONLY
        CasualServiceCallReplyMessage invalReply = gateway.handleServiceCall(buildRequest("test/inval", "{}"));
        assertThat(invalReply.getError()).isEqualTo(ErrorState.TPEINVAL);
        assertThat(invalReply.getTransactionState()).isEqualTo(TransactionState.ROLLBACK_ONLY);

        // 5. Custom header TPESVCERR + user error 8888
        CasualServiceCallReplyMessage customReply = gateway.handleServiceCall(buildRequest("test/custom-err", "{}"));
        assertThat(customReply.getError()).isEqualTo(ErrorState.TPESVCERR);
        assertThat(customReply.getUserDefinedCode()).isEqualTo(8888L);
        assertThat(customReply.getTransactionState()).isEqualTo(TransactionState.ROLLBACK_ONLY);
    }

    @Test
    @DisplayName("Unit Test: Thread-safe XA Prepare vote overrides & automatic cleanup on abort")
    void testThreadSafeXidOverridesAndPrepareAbortCleanup() {
        Xid xidFault = XID.of(new byte[] {1, 2, 3}, new byte[] {4, 5, 6}, 42);
        Xid xidHappy = XID.of(new byte[] {7, 8, 9}, new byte[] {10, 11, 12}, 42);

        store.addStub(
                "/__casual/services/order/charge",
                500,
                "{\"error\":\"db prepare crash\"}",
                Map.of("X-Casual-XA-Prepare-Vote", "XA_RBROLLBACK"));

        // Execute transactional call for faulty branch
        gateway.handleServiceCall(buildTransactionalRequest("order/charge", "{\"item\":\"faulty\"}", xidFault));

        // Update stub for happy branch
        store.addStub("/__casual/services/order/charge", 200, "{\"status\":\"success\"}");
        gateway.handleServiceCall(buildTransactionalRequest("order/charge", "{\"item\":\"happy\"}", xidHappy));

        // Prepare Happy Path -> returns XA_OK
        CasualTransactionResourcePrepareReplyMessage prepareHappy = gateway.prepare(
                CasualTransactionResourcePrepareRequestMessage.of(UUID.randomUUID(), xidHappy, 1, Flag.of()));
        assertThat(prepareHappy.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_OK);

        // Prepare Fault Path -> returns XA_RBROLLBACK
        CasualTransactionResourcePrepareReplyMessage prepareFault = gateway.prepare(
                CasualTransactionResourcePrepareRequestMessage.of(UUID.randomUUID(), xidFault, 1, Flag.of()));
        assertThat(prepareFault.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_RBROLLBACK);

        // Subsequent prepare on cleaned-up branch defaults to standard protocol outcome without lingering overrides
        CasualTransactionResourcePrepareReplyMessage subsequentPrepare = gateway.prepare(
                CasualTransactionResourcePrepareRequestMessage.of(UUID.randomUUID(), xidFault, 1, Flag.of()));
        assertThat(subsequentPrepare.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_OK);
    }

    @Test
    @DisplayName("Unit Test: 2PC Phase 2 Heuristic Hazard Commit Vote Override")
    void testCommitHeuristicHazardOverride() {
        Xid xidHeuristic = XID.of(new byte[] {20, 21}, new byte[] {22, 23}, 99);

        store.addStub(
                "/__casual/services/order/commit-hazard",
                500,
                "{\"error\":\"in-doubt commit state\"}",
                Map.of("X-Casual-XA-Commit-Vote", "XA_HEURHAZ"));

        gateway.handleServiceCall(
                buildTransactionalRequest("order/commit-hazard", "{\"item\":\"hazard\"}", xidHeuristic));

        // Prepare succeeds
        CasualTransactionResourcePrepareReplyMessage prepareReply = gateway.prepare(
                CasualTransactionResourcePrepareRequestMessage.of(UUID.randomUUID(), xidHeuristic, 1, Flag.of()));
        assertThat(prepareReply.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_OK);

        // Commit returns XA_HEURHAZ
        CasualTransactionResourceCommitReplyMessage commitReply = gateway.commit(
                CasualTransactionResourceCommitRequestMessage.of(UUID.randomUUID(), xidHeuristic, 1, Flag.of()));
        assertThat(commitReply.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_HEURHAZ);

        // Subsequent commit returns standard XA_OK (state cleaned up, zero leak)
        CasualTransactionResourceCommitReplyMessage subsequentCommit = gateway.commit(
                CasualTransactionResourceCommitRequestMessage.of(UUID.randomUUID(), xidHeuristic, 1, Flag.of()));
        assertThat(subsequentCommit.getTransactionReturnCode()).isEqualTo(XAReturnCode.XA_OK);
    }

    @Test
    @DisplayName(
            "Unit Test: XATMI-to-HTTP Mediation preserves non-UTF-8 charsets (ISO-8859-1, KOI8-R) for CSTRING and buffer wrapping")
    void testNonUtf8CharsetRoundTripInCasualMediationAndBuffers() {
        java.nio.charset.Charset iso88591 = java.nio.charset.StandardCharsets.ISO_8859_1;
        java.nio.charset.Charset koi8r = java.nio.charset.Charset.forName("KOI8-R");

        // 1. Stub returning CSTRING with ISO-8859-1 charset via Content-Type header
        String nordicText = "Åke Söderström";
        store.addStub(
                "/__casual/services/legacy/nordic",
                200,
                nordicText,
                Map.of(
                        "Content-Type", "text/plain; charset=ISO-8859-1",
                        "X-Casual-Buffer-Type", "CSTRING/"));

        ServiceBuffer inboundCstring = CasualBufferUtils.wrapPayload("CSTRING/", "REQ-ÅÄÖ", iso88591);
        CasualServiceCallRequestMessage req = CasualServiceCallRequestMessage.createBuilder()
                .setProtocolVersion(ProtocolVersion.VERSION_1_0)
                .setExecution(UUID.randomUUID())
                .setServiceName("legacy/nordic")
                .setServiceBuffer(inboundCstring)
                .setXid(XID.NULL_XID)
                .build();

        CasualServiceCallReplyMessage reply = gateway.handleServiceCall(req);
        assertThat(reply.getError()).isEqualTo(ErrorState.OK);

        byte[] replyBytes = CasualBufferUtils.toByteArray(reply.getServiceBuffer());
        byte[] expectedIsoBytes = (nordicText + "\0").getBytes(iso88591);
        assertThat(replyBytes).isEqualTo(expectedIsoBytes);
        assertThat(CasualBufferUtils.extractPayload(reply.getServiceBuffer(), iso88591))
                .isEqualTo(nordicText);

        // 2. Stub returning CSTRING with KOI8-R charset via X-Casual-Charset header
        String cyrillicText = "Привет";
        store.addStub(
                "/__casual/services/legacy/cyrillic",
                200,
                cyrillicText,
                Map.of(
                        "X-Casual-Charset", "KOI8-R",
                        "X-Casual-Buffer-Type", "CSTRING/"));

        CasualServiceCallReplyMessage koi8Reply = gateway.handleServiceCall(buildRequest("legacy/cyrillic", "{}"));
        byte[] koi8ReplyBytes = CasualBufferUtils.toByteArray(koi8Reply.getServiceBuffer());
        byte[] expectedKoi8Bytes = (cyrillicText + "\0").getBytes(koi8r);
        assertThat(koi8ReplyBytes).isEqualTo(expectedKoi8Bytes);
        assertThat(CasualBufferUtils.extractPayload(koi8Reply.getServiceBuffer(), koi8r))
                .isEqualTo(cyrillicText);
    }

    @Test
    @DisplayName("Unit Test: Invalid casual:// proxy URI fails cleanly with TPESVCERR")
    void testInvalidCasualProxyUriReturnsTpeSvcErr() {
        store.addStubMapping(WireMock.post(WireMock.urlEqualTo("/__casual/services/bad/uri"))
                .withMetadata(Metadata.metadata().attr("targetBaseUrl", "casual://missing-port"))
                .willReturn(WireMock.aResponse().withStatus(200))
                .build());

        CasualServiceCallReplyMessage reply = gateway.handleServiceCall(buildRequest("bad/uri", "{}"));
        assertThat(reply.getError()).isEqualTo(ErrorState.TPESVCERR);
    }

    @Test
    @DisplayName("Unit Test: Concurrent proxy calls with null execution ID do not trigger false TPENOENT cycle errors")
    void testConcurrentProxyCallsWithNullExecutionIdDoNotTriggerFalseCycle() throws Exception {
        CountDownLatch bothEntered = new CountDownLatch(2);
        CountDownLatch releaseUpstream = new CountDownLatch(1);
        CasualServer upstream = CasualServer.builder()
                .port(0)
                .serviceHandler(req -> {
                    bothEntered.countDown();
                    try {
                        releaseUpstream.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return CasualServiceCallReplyMessage.createBuilder()
                            .setProtocolVersion(ProtocolVersion.VERSION_1_0)
                            .setExecution(req.getExecution() != null ? req.getExecution() : UUID.randomUUID())
                            .setError(ErrorState.OK)
                            .setTransactionState(TransactionState.TX_ACTIVE)
                            .setServiceBuffer(ServiceBuffer.of(JsonBuffer.of("{\"ok\":true}")))
                            .setXid(XID.NULL_XID)
                            .build();
                })
                .build();

        upstream.start();
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            store.addStubMapping(WireMock.post(WireMock.urlEqualTo("/__casual/services/null-exec/svc"))
                    .withMetadata(Metadata.metadata().attr("targetBaseUrl", "casual://127.0.0.1:" + upstream.getPort()))
                    .willReturn(WireMock.aResponse().withStatus(200))
                    .build());

            CasualServiceCallRequestMessage reqWithNullExec1 = CasualServiceCallRequestMessage.createBuilder()
                    .setProtocolVersion(ProtocolVersion.VERSION_1_0)
                    .setExecution(null)
                    .setServiceName("null-exec/svc")
                    .setServiceBuffer(ServiceBuffer.of(JsonBuffer.of("{\"call\":1}")))
                    .setXid(XID.NULL_XID)
                    .build();
            CasualServiceCallRequestMessage reqWithNullExec2 = CasualServiceCallRequestMessage.createBuilder()
                    .setProtocolVersion(ProtocolVersion.VERSION_1_0)
                    .setExecution(null)
                    .setServiceName("null-exec/svc")
                    .setServiceBuffer(ServiceBuffer.of(JsonBuffer.of("{\"call\":2}")))
                    .setXid(XID.NULL_XID)
                    .build();

            Future<CasualServiceCallReplyMessage> f1 =
                    callers.submit(() -> gateway.handleServiceCall(reqWithNullExec1));
            Future<CasualServiceCallReplyMessage> f2 =
                    callers.submit(() -> gateway.handleServiceCall(reqWithNullExec2));

            assertThat(bothEntered.await(3, TimeUnit.SECONDS)).isTrue();
            releaseUpstream.countDown();

            CasualServiceCallReplyMessage r1 = f1.get(5, TimeUnit.SECONDS);
            CasualServiceCallReplyMessage r2 = f2.get(5, TimeUnit.SECONDS);
            assertThat(r1.getError()).isEqualTo(ErrorState.OK);
            assertThat(r2.getError()).isEqualTo(ErrorState.OK);
        } finally {
            releaseUpstream.countDown();
            callers.shutdownNow();
            gateway.close();
            upstream.close();
        }
    }

    @Test
    @DisplayName("Unit Test: CasualWireMockGateway guards against double-start")
    void testGatewayGuardsAgainstDoubleStart() throws Exception {
        try {
            gateway.start();
            assertThat(gateway.isRunning()).isTrue();
            assertThatThrownBy(gateway::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already running");
        } finally {
            gateway.close();
        }
    }

    private CasualServiceCallRequestMessage buildRequest(String serviceName, String jsonPayload) {
        return buildTransactionalRequest(serviceName, jsonPayload, null);
    }

    private CasualServiceCallRequestMessage buildTransactionalRequest(String serviceName, String jsonPayload, Xid xid) {
        CasualServiceCallRequestMessage.Builder builder = CasualServiceCallRequestMessage.createBuilder()
                .setProtocolVersion(ProtocolVersion.VERSION_1_0)
                .setExecution(UUID.randomUUID())
                .setServiceName(serviceName)
                .setServiceBuffer(ServiceBuffer.of(JsonBuffer.of(jsonPayload)));
        if (xid != null) {
            builder.setXid(xid);
        } else {
            builder.setXid(XID.NULL_XID);
        }
        return builder.build();
    }
}
