package com.github.mattiasgreen.wiremock.journal.core;

import java.util.Objects;
import java.util.Optional;

/**
 * Pure structural traffic classifier producing canonical cluster keys for Zstandard dictionary training
 * without schema cross-contamination.
 */
public final class ClusterClassifier {

    private static final String ASYNC_PREFIX = "/__async/";
    private static final String DEFAULT_ASYNC_PROTOCOL = "generic";
    private static final String DEFAULT_HTTP_METHOD = "GET";

    private ClusterClassifier() {}

    /**
     * Normalized, null-free metadata extracted at the WireMock adapter boundary.
     */
    public record TrafficInput(
            boolean proxyResponse,
            Optional<String> proxyUrl,
            Optional<String> stubId,
            Optional<String> casualService,
            Optional<String> asyncChannel,
            Optional<String> asyncProtocol,
            Optional<String> requestUrl,
            Optional<String> httpMethod) {

        public TrafficInput {
            Objects.requireNonNull(proxyUrl, "proxyUrl must not be null");
            Objects.requireNonNull(stubId, "stubId must not be null");
            Objects.requireNonNull(casualService, "casualService must not be null");
            Objects.requireNonNull(asyncChannel, "asyncChannel must not be null");
            Objects.requireNonNull(asyncProtocol, "asyncProtocol must not be null");
            Objects.requireNonNull(requestUrl, "requestUrl must not be null");
            Objects.requireNonNull(httpMethod, "httpMethod must not be null");
        }
    }

    public sealed interface ClusterKind
            permits ClusterKind.CasualGateway,
                    ClusterKind.AsyncProxyChannel,
                    ClusterKind.AsyncProxyPath,
                    ClusterKind.HttpProxy,
                    ClusterKind.GenericProxy,
                    ClusterKind.ConcreteStub,
                    ClusterKind.CasualStub,
                    ClusterKind.AsyncQueueChannel,
                    ClusterKind.AsyncQueuePath,
                    ClusterKind.Unmatched,
                    ClusterKind.Unknown {

        record CasualGateway(String service) implements ClusterKind {}

        record AsyncProxyChannel(String protocol, String channel) implements ClusterKind {}

        record AsyncProxyPath(String normalizedPath) implements ClusterKind {}

        record HttpProxy(String host, String rootSegment) implements ClusterKind {}

        record GenericProxy() implements ClusterKind {}

        record ConcreteStub(String stubId) implements ClusterKind {}

        record CasualStub(String service) implements ClusterKind {}

        record AsyncQueueChannel(String protocol, String channel) implements ClusterKind {}

        record AsyncQueuePath(String normalizedPath) implements ClusterKind {}

        record Unmatched(String method) implements ClusterKind {}

        record Unknown() implements ClusterKind {}

        default String toKey() {
            return switch (this) {
                case CasualGateway c -> "casual-proxy:" + c.service();
                case AsyncProxyChannel a -> "async-proxy:" + a.protocol() + ":" + a.channel();
                case AsyncProxyPath a -> "async-proxy:" + a.normalizedPath();
                case HttpProxy h -> "proxy:" + h.host() + h.rootSegment();
                case GenericProxy ignored -> "proxy:generic";
                case ConcreteStub s -> "stub:" + s.stubId();
                case CasualStub c -> "casual-stub:" + c.service();
                case AsyncQueueChannel a -> "async-queue:" + a.protocol() + ":" + a.channel();
                case AsyncQueuePath a -> "async-queue:" + a.normalizedPath();
                case Unmatched u -> "unmatched:" + u.method();
                case Unknown ignored -> "unmatched:unknown";
            };
        }
    }

    public static ClusterKind classify(TrafficInput input) {
        Objects.requireNonNull(input, "input must not be null");
        if (input.proxyResponse()) {
            return classifyProxy(input);
        }
        return classifyLocal(input);
    }

    private static ClusterKind classifyProxy(TrafficInput input) {
        if (input.casualService().isPresent()) {
            return new ClusterKind.CasualGateway(input.casualService().get());
        }
        if (input.asyncChannel().isPresent()) {
            String protocol = input.asyncProtocol().orElse(DEFAULT_ASYNC_PROTOCOL);
            return new ClusterKind.AsyncProxyChannel(
                    protocol, input.asyncChannel().get());
        }
        String requestUrl = input.requestUrl().orElse("");
        if (isAsyncPath(requestUrl)) {
            return new ClusterKind.AsyncProxyPath(cleanAsyncPath(requestUrl));
        }
        return parseHttpProxy(input.proxyUrl().orElse(""));
    }

    private static ClusterKind classifyLocal(TrafficInput input) {
        if (input.stubId().isPresent()) {
            return new ClusterKind.ConcreteStub(input.stubId().get());
        }
        if (input.casualService().isPresent()) {
            return new ClusterKind.CasualStub(input.casualService().get());
        }
        if (input.asyncChannel().isPresent()) {
            String protocol = input.asyncProtocol().orElse(DEFAULT_ASYNC_PROTOCOL);
            return new ClusterKind.AsyncQueueChannel(
                    protocol, input.asyncChannel().get());
        }
        String requestUrl = input.requestUrl().orElse("");
        if (isAsyncPath(requestUrl)) {
            return new ClusterKind.AsyncQueuePath(cleanAsyncPath(requestUrl));
        }
        return new ClusterKind.Unmatched(input.httpMethod().orElse(DEFAULT_HTTP_METHOD));
    }

    private static boolean isAsyncPath(String requestUrl) {
        return requestUrl.startsWith(ASYNC_PREFIX);
    }

    private static ClusterKind parseHttpProxy(String proxyUrl) {
        if (proxyUrl.isBlank() || proxyUrl.indexOf(' ') >= 0) {
            return new ClusterKind.GenericProxy();
        }
        int schemeEnd = proxyUrl.indexOf("://");
        if (schemeEnd <= 0) {
            return new ClusterKind.GenericProxy();
        }
        String afterScheme = proxyUrl.substring(schemeEnd + 3);
        int pathStart = afterScheme.indexOf('/');
        String authority = pathStart >= 0 ? afterScheme.substring(0, pathStart) : afterScheme;
        String host = stripAuthorityHost(authority);
        String rawPath = pathStart >= 0 ? afterScheme.substring(pathStart) : "/";
        String rootSegment = extractRootSegment(rawPath);
        return new ClusterKind.HttpProxy(host.isEmpty() ? "upstream" : host, rootSegment);
    }

    private static String stripAuthorityHost(String authority) {
        int atIdx = authority.lastIndexOf('@');
        String hostPort = atIdx >= 0 ? authority.substring(atIdx + 1) : authority;
        if (hostPort.startsWith("[")) {
            int closeBracket = hostPort.indexOf(']');
            return closeBracket > 0 ? hostPort.substring(0, closeBracket + 1) : hostPort;
        }
        int colonIdx = hostPort.indexOf(':');
        return colonIdx >= 0 ? hostPort.substring(0, colonIdx) : hostPort;
    }

    private static String extractRootSegment(String rawPath) {
        int queryOrFrag = rawPath.indexOf('?');
        String pathOnly = queryOrFrag >= 0 ? rawPath.substring(0, queryOrFrag) : rawPath;
        if (pathOnly.isEmpty() || "/".equals(pathOnly)) {
            return "/";
        }
        int secondSlash = pathOnly.indexOf('/', 1);
        return secondSlash > 0 ? pathOnly.substring(0, secondSlash) : pathOnly;
    }

    public static String cleanAsyncPath(String url) {
        Objects.requireNonNull(url, "url must not be null");
        String path = url.substring(ASYNC_PREFIX.length());
        int queryIdx = path.indexOf('?');
        if (queryIdx >= 0) {
            path = path.substring(0, queryIdx);
        }
        return path.replace('/', ':');
    }
}
