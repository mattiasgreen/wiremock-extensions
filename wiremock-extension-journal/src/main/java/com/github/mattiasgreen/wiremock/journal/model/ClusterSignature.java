package com.github.mattiasgreen.wiremock.journal.model;

import com.github.mattiasgreen.wiremock.journal.core.ClusterClassifier;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.Objects;
import java.util.Optional;

/**
 * Structural classification signature identifying the payload schema cluster.
 * Humble adapter translating WireMock {@link ServeEvent} metadata into {@link ClusterClassifier}.
 */
public record ClusterSignature(String key) {

    public ClusterSignature {
        Objects.requireNonNull(key, "key must not be null");
    }

    public static ClusterSignature of(ServeEvent event) {
        if (event == null) {
            return new ClusterSignature(new ClusterClassifier.ClusterKind.Unknown().toKey());
        }
        ClusterClassifier.TrafficInput input = extractInput(event);
        return new ClusterSignature(ClusterClassifier.classify(input).toKey());
    }

    private static ClusterClassifier.TrafficInput extractInput(ServeEvent event) {
        ResponseDefinition respDef = event.getResponseDefinition();
        Request request = event.getRequest();
        StubMapping stub = event.getStubMapping();

        boolean proxyResponse = respDef != null && respDef.isProxyResponse();
        return new ClusterClassifier.TrafficInput(
                proxyResponse,
                resolveProxyUrl(respDef, stub),
                resolveStubId(stub),
                optionalHeader(request, "X-Casual-Service"),
                optionalHeader(request, "X-Async-Channel"),
                optionalHeader(request, "X-Async-Protocol"),
                request != null ? Optional.ofNullable(request.getUrl()) : Optional.empty(),
                resolveMethod(request));
    }

    private static Optional<String> resolveProxyUrl(ResponseDefinition respDef, StubMapping stub) {
        if (respDef != null && respDef.getProxyUrl() != null) {
            return Optional.of(respDef.getProxyUrl());
        }
        if (stub != null && stub.getResponse() != null) {
            return Optional.ofNullable(stub.getResponse().getProxyUrl());
        }
        return Optional.empty();
    }

    private static Optional<String> resolveStubId(StubMapping stub) {
        return stub != null && stub.getId() != null ? Optional.of(stub.getId().toString()) : Optional.empty();
    }

    private static Optional<String> optionalHeader(Request request, String name) {
        if (request == null || !request.containsHeader(name)) {
            return Optional.empty();
        }
        return Optional.ofNullable(request.getHeader(name));
    }

    private static Optional<String> resolveMethod(Request request) {
        return request != null && request.getMethod() != null
                ? Optional.ofNullable(request.getMethod().getName())
                : Optional.empty();
    }
}
