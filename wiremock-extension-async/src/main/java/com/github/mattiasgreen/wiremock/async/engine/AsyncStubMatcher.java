package com.github.mattiasgreen.wiremock.async.engine;

import com.github.mattiasgreen.wiremock.async.core.InboundRoutingRules;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.mattiasgreen.wiremock.async.model.AsyncMetadata;
import com.github.mattiasgreen.wiremock.async.model.AsyncMode;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.ImmutableRequest;
import com.github.tomakehurst.wiremock.matching.ContentPattern;
import com.github.tomakehurst.wiremock.matching.MultiValuePattern;
import com.github.tomakehurst.wiremock.matching.RequestPattern;
import com.github.tomakehurst.wiremock.matching.StringValuePattern;
import com.github.tomakehurst.wiremock.store.StubMappingStore;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Package-private helper encapsulating WireMock {@link StubMapping} filtering, priority sorting,
 * and request/channel matching for {@link AsyncEngine}.
 */
final class AsyncStubMatcher {

    private AsyncStubMatcher() {}

    static List<StubMapping> findSortedAsyncStubs(StubMappingStore stubStore) {
        return stubStore
                .getAll()
                .filter(AsyncStubMatcher::isActiveAsyncStub)
                .sorted(Comparator.comparingInt(AsyncStubMatcher::stubPriority)
                        .thenComparingInt(AsyncStubMatcher::stubModeOrder))
                .toList();
    }

    static boolean isActiveAsyncStub(StubMapping stub) {
        return stub != null
                && (stub.getPriority() == null || stub.getPriority() <= InboundRoutingRules.MAX_ACTIVE_STUB_PRIORITY)
                && AsyncMetadata.from(stub.getMetadata()).isPresent();
    }

    static int stubPriority(StubMapping stub) {
        return stub.getPriority() != null ? stub.getPriority() : InboundRoutingRules.DEFAULT_STUB_PRIORITY;
    }

    static int stubModeOrder(StubMapping stub) {
        return AsyncMetadata.from(stub.getMetadata())
                .map(m -> m.mode() == AsyncMode.MOCK ? 0 : 1)
                .orElse(2);
    }

    static boolean isAsyncRoutableStub(StubMapping stub, AsyncMetadata meta) {
        return meta.mode() == AsyncMode.PROXY
                || !meta.channel().isBlank()
                || !meta.channelPattern().isBlank()
                || isAsyncUrl(stub.getRequest());
    }

    static boolean matchesCommonCriteria(
            StubMapping stub, AsyncMetadata meta, String channel, AsyncMessage msg, ImmutableRequest syntheticRequest) {
        if (!meta.channel().isBlank() && !meta.channel().equals(channel)) {
            return false;
        }
        RequestPattern req = stub.getRequest();
        return matchesRequestHeaders(req, syntheticRequest) && matchesRequestBody(req, msg.payload());
    }

    static boolean matchesMockChannelAndUrl(
            StubMapping stub, AsyncMetadata meta, String channel, ImmutableRequest syntheticRequest) {
        if (!meta.channelPattern().isBlank() && !Pattern.matches(meta.channelPattern(), channel)) {
            return false;
        }
        if (!meta.channel().isBlank() || !meta.channelPattern().isBlank() || stub.getRequest() == null) {
            return true;
        }
        return matchesRequestUrl(stub.getRequest(), channel, syntheticRequest.getUrl());
    }

    static String resolveMockReplyBody(StubMapping stub, AsyncMetadata meta) {
        if (stub.getResponse() != null && stub.getResponse().getBody() != null) {
            return stub.getResponse().getBody();
        }
        if (!meta.produce().isEmpty() && meta.produce().get(0).payload() != null) {
            return meta.produce().get(0).payload();
        }
        return "";
    }

    static int resolveMockStatus(StubMapping stub) {
        return stub.getResponse() != null && stub.getResponse().getStatus() > 0
                ? stub.getResponse().getStatus()
                : 200;
    }

    private static boolean isAsyncUrl(RequestPattern req) {
        if (req == null) {
            return false;
        }
        return startsWithAsyncPrefix(req.getUrl())
                || startsWithAsyncPrefix(req.getUrlPath())
                || startsWithAsyncPrefix(req.getUrlPattern())
                || startsWithAsyncPrefix(req.getUrlPathPattern());
    }

    private static boolean startsWithAsyncPrefix(String url) {
        return url != null && InboundRoutingRules.isAsyncUrlPath(url);
    }

    private static boolean matchesRequestUrl(RequestPattern req, String channel, String syntheticUrl) {
        String exactUrl = req.getUrl() != null ? req.getUrl() : req.getUrlPath();
        if (exactUrl != null && !exactUrl.equals(syntheticUrl) && !exactUrl.equals("/__async/" + channel)) {
            return false;
        }
        String urlPattern = req.getUrlPattern() != null ? req.getUrlPattern() : req.getUrlPathPattern();
        return urlPattern == null || Pattern.matches(urlPattern, syntheticUrl);
    }

    private static boolean matchesRequestHeaders(RequestPattern req, ImmutableRequest syntheticRequest) {
        if (req == null || req.getHeaders() == null || req.getHeaders().isEmpty()) {
            return true;
        }
        for (Map.Entry<String, MultiValuePattern> entry : req.getHeaders().entrySet()) {
            HttpHeader header = syntheticRequest.header(entry.getKey());
            if (!entry.getValue().match(header).isExactMatch()) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesRequestBody(RequestPattern req, String payload) {
        List<ContentPattern<?>> bodyPatterns = req != null ? req.getBodyPatterns() : null;
        if (bodyPatterns == null || bodyPatterns.isEmpty()) {
            return true;
        }
        String safePayload = Objects.requireNonNullElse(payload, "");
        for (ContentPattern<?> pattern : bodyPatterns) {
            if (pattern instanceof StringValuePattern stringPattern
                    && !stringPattern.match(safePayload).isExactMatch()) {
                return false;
            }
        }
        return true;
    }

    static StubMapping addMockStub(
            StubMappingStore stubStore, String channel, String payloadKeyword, String replyPayload) {
        Objects.requireNonNull(payloadKeyword, "payloadKeyword must not be null");
        Objects.requireNonNull(replyPayload, "replyPayload must not be null");
        Map<String, Object> asyncMap = new LinkedHashMap<>();
        asyncMap.put("mode", "mock");
        asyncMap.put("protocol", "in-memory");
        if (channel != null && !channel.isBlank()) {
            asyncMap.put("channel", channel);
        }
        StubMapping mapping = WireMock.post(WireMock.urlMatching("/__async/.*"))
                .withName("async-mock:" + payloadKeyword)
                .atPriority(InboundRoutingRules.DEFAULT_STUB_PRIORITY)
                .withRequestBody(WireMock.containing(payloadKeyword))
                .willReturn(WireMock.aResponse().withStatus(200).withBody(replyPayload))
                .withMetadata(Map.of("async", Collections.unmodifiableMap(asyncMap)))
                .build();
        stubStore.add(mapping);
        return mapping;
    }

    static StubMapping addBridgeRule(
            StubMappingStore stubStore,
            String name,
            int priority,
            String channelPattern,
            String proxyBroker,
            String proxyChannel) {
        if (channelPattern == null || channelPattern.isBlank()) {
            return null;
        }
        Pattern.compile(channelPattern);
        String safeName = Objects.requireNonNullElse(name, "BridgeRule");
        String safeBroker = Objects.requireNonNullElse(proxyBroker, "");
        String safeChannel = Objects.requireNonNullElse(proxyChannel, "");
        String upstreamTarget = "async://" + (safeBroker.isEmpty() ? "upstream" : safeBroker);
        Map<String, Object> asyncMap = Map.of(
                "mode", "proxy",
                "channelPattern", channelPattern,
                "proxyBroker", safeBroker,
                "proxyChannel", safeChannel);
        Map<String, Object> metaMap = Map.of("mode", "proxy", "async", asyncMap);
        StubMapping mapping = WireMock.any(WireMock.urlMatching("/__async/.*"))
                .withName(safeName)
                .atPriority(priority)
                .willReturn(WireMock.aResponse().proxiedFrom(upstreamTarget))
                .withMetadata(metaMap)
                .build();
        stubStore.add(mapping);
        return mapping;
    }

    static void harvestReplyStub(StubMappingStore stubStore, String originalMatchKeyword, AsyncMessage reply) {
        String stubName = "async-harvested:" + originalMatchKeyword;
        stubStore
                .getAll()
                .filter(s -> s != null && stubName.equals(s.getName()))
                .toList()
                .forEach(stubStore::remove);
        StubMapping harvested = WireMock.post(WireMock.urlMatching("/__async/.*"))
                .withName(stubName)
                .atPriority(InboundRoutingRules.DEFAULT_STUB_PRIORITY)
                .withRequestBody(WireMock.containing(originalMatchKeyword))
                .willReturn(
                        WireMock.aResponse().withStatus(200).withBody(Objects.requireNonNullElse(reply.payload(), "")))
                .withMetadata(Map.of(
                        "async", Map.of("mode", "mock", "harvested", true, "matchKeyword", originalMatchKeyword)))
                .build();
        stubStore.add(harvested);
    }
}
