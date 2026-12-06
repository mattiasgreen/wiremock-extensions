package com.github.mattiasgreen.wiremock.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.ImmutableRequest;
import com.github.tomakehurst.wiremock.http.LoggedResponse;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ServeEventTrafficSupportTest {

    @Test
    @DisplayName("Should detect async protocol from canonical X-Async-Protocol and X-Async-Channel headers")
    void shouldDetectProtocolFromCanonicalAsyncHeaders() {
        ImmutableRequest req = ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl("http://localhost:8080/synthetic")
                .withHeaders(new HttpHeaders(
                        new HttpHeader("X-Async-Protocol", "ibmmq"), new HttpHeader("X-Async-Channel", "DEV.QUEUE.1")))
                .build();

        assertThat(ServeEventTrafficSupport.detectProtocol(req)).isEqualTo("ibmmq");
    }

    @Test
    @DisplayName("Should detect async protocol from legacy X-WireMock-Async-Protocol and X-Async-Destination headers")
    void shouldDetectProtocolFromLegacyAsyncHeaders() {
        ImmutableRequest req = ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl("http://localhost:8080/synthetic")
                .withHeaders(new HttpHeaders(
                        new HttpHeader("X-WireMock-Async-Protocol", "amqp"),
                        new HttpHeader("X-Async-Destination", "orders.inbound")))
                .build();

        assertThat(ServeEventTrafficSupport.detectProtocol(req)).isEqualTo("amqp");
    }

    @Test
    @DisplayName("Should detect explicit, casual, async URL, grpc, and default http protocols")
    void shouldDetectAllProtocolVariants() {
        assertThat(ServeEventTrafficSupport.detectProtocol(null)).isEqualTo("http");

        ImmutableRequest explicit = ImmutableRequest.create()
                .withMethod(RequestMethod.GET)
                .withAbsoluteUrl("http://localhost:8080/api")
                .withHeaders(new HttpHeaders(new HttpHeader("X-WireMock-Protocol", "  CustomProto  ")))
                .build();
        assertThat(ServeEventTrafficSupport.detectProtocol(explicit)).isEqualTo("customproto");

        ImmutableRequest casualByUrl = ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl("http://localhost:8080/__casual/services/echo")
                .build();
        assertThat(ServeEventTrafficSupport.detectProtocol(casualByUrl)).isEqualTo("casual");

        ImmutableRequest casualByHeader = ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl("http://localhost:8080/x")
                .withHeaders(new HttpHeaders(new HttpHeader("X-Casual-Service", "svc")))
                .build();
        assertThat(ServeEventTrafficSupport.detectProtocol(casualByHeader)).isEqualTo("casual");

        ImmutableRequest asyncByUrl = ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl("http://localhost:8080/__async/kafka/orders")
                .build();
        assertThat(ServeEventTrafficSupport.detectProtocol(asyncByUrl)).isEqualTo("kafka");

        ImmutableRequest asyncFallback = ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl("http://localhost:8080/__async/flat")
                .build();
        assertThat(ServeEventTrafficSupport.detectProtocol(asyncFallback)).isEqualTo("async");

        ImmutableRequest grpcByContentType = ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl("http://localhost:8080/pkg.Svc/Call")
                .withHeaders(new HttpHeaders(new HttpHeader("Content-Type", "application/grpc+proto")))
                .build();
        assertThat(ServeEventTrafficSupport.detectProtocol(grpcByContentType)).isEqualTo("grpc");

        ImmutableRequest grpcByHeader = ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl("http://localhost:8080/call")
                .withHeaders(new HttpHeaders(new HttpHeader("X-Grpc-Service", "pkg.Svc")))
                .build();
        assertThat(ServeEventTrafficSupport.detectProtocol(grpcByHeader)).isEqualTo("grpc");

        ImmutableRequest plainHttp = ImmutableRequest.create()
                .withMethod(RequestMethod.GET)
                .withAbsoluteUrl("http://localhost:8080/hello")
                .build();
        assertThat(ServeEventTrafficSupport.detectProtocol(plainHttp)).isEqualTo("http");
    }

    @Test
    @DisplayName("Should normalize IPv4, IPv6, bracketed ports, zones, and reject invalid tokens")
    void shouldNormalizeSourceTokens() {
        assertThat(ServeEventTrafficSupport.normalizeSourceToken(null)).isEmpty();
        assertThat(ServeEventTrafficSupport.normalizeSourceToken("   ")).isEmpty();
        assertThat(ServeEventTrafficSupport.normalizeSourceToken("unknown")).isEmpty();
        assertThat(ServeEventTrafficSupport.normalizeSourceToken("[::1]:8080")).isEqualTo("::1");
        assertThat(ServeEventTrafficSupport.normalizeSourceToken("[unclosed")).isEmpty();
        assertThat(ServeEventTrafficSupport.normalizeSourceToken("192.168.1.10:54321"))
                .isEqualTo("192.168.1.10");
        assertThat(ServeEventTrafficSupport.normalizeSourceToken("fe80::1%eth0"))
                .isEqualTo("fe80::1");
        assertThat(ServeEventTrafficSupport.normalizeSourceToken("0:0:0:0:0:0:0:1"))
                .isEqualTo("::1");
        assertThat(ServeEventTrafficSupport.normalizeSourceToken("bad host!")).isEmpty();
        assertThat(ServeEventTrafficSupport.normalizeSourceToken("client-01.internal"))
                .isEqualTo("client-01.internal");
    }

    @Test
    @DisplayName("Should extract client IP with X-Forwarded-For -> X-Real-IP -> socket precedence")
    void shouldExtractClientIpWithPrecedence() {
        assertThat(ServeEventTrafficSupport.extractClientIp(null)).isEmpty();
        assertThat(ServeEventTrafficSupport.extractClientIpOrRaw(null)).isNull();

        ImmutableRequest withXff = ImmutableRequest.create()
                .withMethod(RequestMethod.GET)
                .withAbsoluteUrl("http://localhost:8080/a")
                .withClientIp("10.0.0.1")
                .withHeaders(new HttpHeaders(
                        new HttpHeader("X-Forwarded-For", "203.0.113.5:1234, 10.0.0.2"),
                        new HttpHeader("X-Real-IP", "198.51.100.7")))
                .build();
        assertThat(ServeEventTrafficSupport.extractClientIp(withXff)).isEqualTo("203.0.113.5");
        assertThat(ServeEventTrafficSupport.extractClientIpOrRaw(withXff)).isEqualTo("203.0.113.5");

        ImmutableRequest withRealIp = ImmutableRequest.create()
                .withMethod(RequestMethod.GET)
                .withAbsoluteUrl("http://localhost:8080/a")
                .withClientIp("10.0.0.1")
                .withHeaders(new HttpHeaders(
                        new HttpHeader("X-Forwarded-For", "unknown"), new HttpHeader("X-Real-IP", "198.51.100.7")))
                .build();
        assertThat(ServeEventTrafficSupport.extractClientIp(withRealIp)).isEqualTo("198.51.100.7");

        ImmutableRequest socketOnly = ImmutableRequest.create()
                .withMethod(RequestMethod.GET)
                .withAbsoluteUrl("http://localhost:8080/a")
                .withClientIp("0:0:0:0:0:0:0:1")
                .build();
        assertThat(ServeEventTrafficSupport.extractClientIp(socketOnly)).isEqualTo("::1");

        ImmutableRequest unsafeRaw = ImmutableRequest.create()
                .withMethod(RequestMethod.GET)
                .withAbsoluteUrl("http://localhost:8080/a")
                .withClientIp("invalid client!")
                .build();
        assertThat(ServeEventTrafficSupport.extractClientIp(unsafeRaw)).isEmpty();
        assertThat(ServeEventTrafficSupport.extractClientIpOrRaw(unsafeRaw)).isEqualTo("invalid client!");
    }

    @Test
    @DisplayName("Should classify faults, proxied events, stubbed events, and unmatched events")
    void shouldClassifyServeEvents() {
        assertThat(ServeEventTrafficSupport.isFault(null)).isFalse();
        assertThat(ServeEventTrafficSupport.isProxied(null)).isFalse();
        assertThat(ServeEventTrafficSupport.extractTargetUpstream(null)).isNull();
        assertThat(ServeEventTrafficSupport.classifyTrafficType(null)).isEqualTo("unmatched");
        assertThat(ServeEventTrafficSupport.classifyJournalVerdict(null)).isEqualTo("unmatched");

        LoggedRequest loggedRequest = LoggedRequest.createFrom(ImmutableRequest.create()
                .withMethod(RequestMethod.GET)
                .withAbsoluteUrl("http://localhost:8080/items")
                .build());

        ServeEvent unmatched = new ServeEvent(
                UUID.randomUUID(), loggedRequest, null, ResponseDefinition.notConfigured(), null, false, null, null);
        assertThat(ServeEventTrafficSupport.classifyTrafficType(unmatched)).isEqualTo("unmatched");
        assertThat(ServeEventTrafficSupport.classifyJournalVerdict(unmatched)).isEqualTo("unmatched");
        assertThat(ServeEventTrafficSupport.extractTargetUpstream(unmatched)).isNull();

        StubMapping stubMapping = WireMock.get("/items")
                .willReturn(WireMock.aResponse().withStatus(200))
                .build();
        ServeEvent stubbed = new ServeEvent(
                UUID.randomUUID(),
                loggedRequest,
                stubMapping,
                ResponseDefinitionBuilder.okForJson("ok").build(),
                null,
                false,
                null,
                null);
        assertThat(ServeEventTrafficSupport.isFault(stubbed)).isFalse();
        assertThat(ServeEventTrafficSupport.isProxied(stubbed)).isFalse();
        assertThat(ServeEventTrafficSupport.classifyTrafficType(stubbed)).isEqualTo("stubbed");
        assertThat(ServeEventTrafficSupport.classifyJournalVerdict(stubbed)).isEqualTo("stub");

        ResponseDefinition proxyRespDef = ResponseDefinitionBuilder.responseDefinition()
                .proxiedFrom("https://upstream.example.com")
                .build();
        ServeEvent proxied =
                new ServeEvent(UUID.randomUUID(), loggedRequest, stubMapping, proxyRespDef, null, false, null, null);
        assertThat(ServeEventTrafficSupport.isProxied(proxied)).isTrue();
        assertThat(ServeEventTrafficSupport.extractTargetUpstream(proxied)).isEqualTo("https://upstream.example.com");
        assertThat(ServeEventTrafficSupport.classifyTrafficType(proxied)).isEqualTo("proxied");
        assertThat(ServeEventTrafficSupport.classifyJournalVerdict(proxied)).isEqualTo("proxied");

        StubMapping proxyStub = WireMock.get("/items")
                .willReturn(WireMock.aResponse().proxiedFrom("https://fallback.example.com"))
                .build();
        ServeEvent proxiedFromStub = new ServeEvent(
                UUID.randomUUID(), loggedRequest, proxyStub, ResponseDefinition.ok(), null, false, null, null);
        assertThat(ServeEventTrafficSupport.isProxied(proxiedFromStub)).isTrue();
        assertThat(ServeEventTrafficSupport.extractTargetUpstream(proxiedFromStub))
                .isEqualTo("https://fallback.example.com");

        ResponseDefinition faultRespDef = ResponseDefinitionBuilder.responseDefinition()
                .withFault(Fault.CONNECTION_RESET_BY_PEER)
                .build();
        ServeEvent faultEvent =
                new ServeEvent(UUID.randomUUID(), loggedRequest, stubMapping, faultRespDef, null, false, null, null);
        assertThat(ServeEventTrafficSupport.isFault(faultEvent)).isTrue();
        assertThat(ServeEventTrafficSupport.classifyTrafficType(faultEvent)).isEqualTo("fault");

        LoggedResponse loggedFault = LoggedResponse.from(
                Response.Builder.like(
                                Response.response().fault(Fault.EMPTY_RESPONSE).build())
                        .build(),
                null);
        ServeEvent responseFaultEvent = new ServeEvent(
                UUID.randomUUID(), loggedRequest, stubMapping, ResponseDefinition.ok(), loggedFault, false, null, null);
        assertThat(ServeEventTrafficSupport.isFault(responseFaultEvent)).isTrue();
    }
}
