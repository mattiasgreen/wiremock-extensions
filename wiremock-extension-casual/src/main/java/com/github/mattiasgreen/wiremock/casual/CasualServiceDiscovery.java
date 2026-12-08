package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualEndpointUri;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.network.messages.domain.TransactionType;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryReplyMessage;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryRequestMessage;
import se.laz.casual.network.protocol.messages.domain.Service;

/**
 * Coordinates split-horizon domain service discovery and stub target URL resolution
 * for {@link CasualWireMockGateway}.
 */
final class CasualServiceDiscovery {

    private static final Logger LOG = LoggerFactory.getLogger(CasualServiceDiscovery.class);
    private static final String SERVICE_PATH_PREFIX = "/__casual/services/";
    private static final String REGEX_META_CHARS = "*.([+?^$";

    private final CasualStorePort storePort;
    private final CasualUpstreamClientPool clientPool;
    private final Set<UUID> inFlightExecutions = ConcurrentHashMap.newKeySet();

    CasualServiceDiscovery(CasualStorePort storePort, CasualUpstreamClientPool clientPool) {
        this.storePort = Objects.requireNonNull(storePort, "storePort must not be null");
        this.clientPool = Objects.requireNonNull(clientPool, "clientPool must not be null");
    }

    private record DiscoverySources(
            Set<String> upstreamTargets, Set<String> localStubNames, List<StubMapping> nonProxyStubs) {}

    List<Service> discover(List<String> requestedNames) {
        return discover(null, null, requestedNames);
    }

    List<Service> discover(CasualDomainDiscoveryRequestMessage req) {
        if (req == null) {
            return Collections.emptyList();
        }
        return discover(req.getExecution(), req.getDomainId(), req.getServiceNames());
    }

    private List<Service> discover(UUID execution, UUID requesterDomainId, List<String> requestedNames) {
        if (execution != null && !inFlightExecutions.add(execution)) {
            LOG.debug("[CASUAL-GATEWAY-DISCOVERY] Suppressing cyclic discovery probe (execution={})", execution);
            return Collections.emptyList();
        }
        try {
            DiscoverySources sources = collectSources();
            List<String> namesToQuery = Objects.requireNonNullElse(requestedNames, Collections.emptyList());
            Map<String, Service> aggregated = new LinkedHashMap<>();

            for (String targetUrl : sources.upstreamTargets()) {
                querySingleUpstream(targetUrl, execution, requesterDomainId, namesToQuery, aggregated);
            }
            mergeLocalStubServices(sources.localStubNames(), sources.nonProxyStubs(), namesToQuery, aggregated);
            return new ArrayList<>(aggregated.values());
        } finally {
            if (execution != null) {
                inFlightExecutions.remove(execution);
            }
        }
    }

    private DiscoverySources collectSources() {
        Set<String> upstreamTargets = new LinkedHashSet<>();
        Set<String> localStubNames = new LinkedHashSet<>();
        List<StubMapping> nonProxyStubs = new ArrayList<>();
        for (StubMapping stub : storePort.getActiveStubMappings()) {
            String target = extractCasualTargetUrl(stub);
            if (target != null && target.startsWith(CasualEndpointUri.SCHEME_PREFIX)) {
                upstreamTargets.add(target);
            } else {
                nonProxyStubs.add(stub);
                extractLocalStubServiceName(stub).ifPresent(localStubNames::add);
            }
        }
        return new DiscoverySources(upstreamTargets, localStubNames, nonProxyStubs);
    }

    private void querySingleUpstream(
            String targetUrl,
            UUID execution,
            UUID requesterDomainId,
            List<String> namesToQuery,
            Map<String, Service> aggregated) {
        try {
            CasualEndpointUri endpoint = CasualEndpointUri.parse(targetUrl);
            CasualClient client = clientPool.getOrConnect(endpoint);
            UUID remoteDomainId = client.getRemoteDomainId();
            if (requesterDomainId != null && requesterDomainId.equals(remoteDomainId)) {
                LOG.debug(
                        "[CASUAL-GATEWAY-DISCOVERY] Skipping split-horizon upstream discovery to [{}] (domainId={})",
                        sanitizeLog(targetUrl),
                        remoteDomainId);
                return;
            }
            CasualDomainDiscoveryReplyMessage upstreamReply =
                    execution != null ? client.discover(execution, namesToQuery) : client.discover(namesToQuery);
            if (upstreamReply != null && upstreamReply.getServices() != null) {
                for (Service service : upstreamReply.getServices()) {
                    aggregated.put(service.getName(), service);
                }
            }
        } catch (Exception e) {
            LOG.warn(
                    "[CASUAL-GATEWAY-DISCOVERY] Failed to query upstream [{}] for domain discovery: {}",
                    sanitizeLog(targetUrl),
                    sanitizeLog(e.getMessage()));
        }
    }

    private static void mergeLocalStubServices(
            Set<String> localStubNames,
            List<StubMapping> nonProxyStubs,
            List<String> namesToQuery,
            Map<String, Service> aggregated) {
        for (String stubName : localStubNames) {
            aggregated.putIfAbsent(stubName, Service.of(stubName, "wiremock-stub", TransactionType.AUTOMATIC));
        }
        for (String name : namesToQuery) {
            if (name != null && !aggregated.containsKey(name) && matchesAnyLocalStub(nonProxyStubs, name)) {
                aggregated.put(name, Service.of(name, "wiremock-stub", TransactionType.AUTOMATIC));
            }
        }
    }

    private static boolean matchesAnyLocalStub(List<StubMapping> nonProxyStubs, String serviceName) {
        String serviceUrl = SERVICE_PATH_PREFIX + serviceName;
        for (StubMapping stub : nonProxyStubs) {
            if (stub.getRequest() != null
                    && stub.getRequest().getUrlMatcher() != null
                    && stub.getRequest().getUrlMatcher().match(serviceUrl).isExactMatch()) {
                return true;
            }
        }
        return false;
    }

    static boolean isCasualTargetStub(StubMapping stub) {
        String target = extractCasualTargetUrl(stub);
        return target != null && target.startsWith(CasualEndpointUri.SCHEME_PREFIX);
    }

    static String extractCasualTargetUrl(StubMapping stub) {
        if (stub == null) {
            return null;
        }
        String metadataTarget = readMetadataTarget(stub.getMetadata());
        if (metadataTarget != null) {
            return metadataTarget;
        }
        if (stub.getResponse() != null && stub.getResponse().getProxyBaseUrl() != null) {
            String proxyBaseUrl = stub.getResponse().getProxyBaseUrl().trim();
            if (proxyBaseUrl.startsWith(CasualEndpointUri.SCHEME_PREFIX)) {
                return proxyBaseUrl;
            }
        }
        return null;
    }

    private static String readMetadataTarget(Map<String, Object> metadata) {
        if (metadata == null) {
            return null;
        }
        String target = readNonBlankString(metadata.get("targetBaseUrl"));
        return target != null ? target : readNonBlankString(metadata.get("proxyBaseUrl"));
    }

    private static String readNonBlankString(Object value) {
        if (value == null) {
            return null;
        }
        String str = value.toString().trim();
        return str.isEmpty() ? null : str;
    }

    private static Optional<String> extractLocalStubServiceName(StubMapping stub) {
        if (stub == null || stub.getRequest() == null) {
            return Optional.empty();
        }
        Optional<String> exact = extractExactServiceName(stub);
        return exact.isPresent() ? exact : extractPatternServiceName(stub);
    }

    private static Optional<String> extractExactServiceName(StubMapping stub) {
        String exactUrl = stub.getRequest().getUrl() != null
                ? stub.getRequest().getUrl()
                : stub.getRequest().getUrlPath();
        if (exactUrl == null || !exactUrl.startsWith(SERVICE_PATH_PREFIX)) {
            return Optional.empty();
        }
        String candidate = exactUrl.substring(SERVICE_PATH_PREFIX.length());
        int queryIdx = candidate.indexOf('?');
        if (queryIdx >= 0) {
            candidate = candidate.substring(0, queryIdx);
        }
        return candidate.isBlank() ? Optional.empty() : Optional.of(candidate);
    }

    private static Optional<String> extractPatternServiceName(StubMapping stub) {
        String patternUrl = stub.getRequest().getUrlPattern() != null
                ? stub.getRequest().getUrlPattern()
                : stub.getRequest().getUrlPathPattern();
        if (patternUrl == null || !patternUrl.startsWith(SERVICE_PATH_PREFIX)) {
            return Optional.empty();
        }
        String candidate = patternUrl.substring(SERVICE_PATH_PREFIX.length());
        if (candidate.isBlank() || containsRegexMeta(candidate)) {
            return Optional.empty();
        }
        return Optional.of(candidate);
    }

    private static boolean containsRegexMeta(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (REGEX_META_CHARS.indexOf(value.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static String sanitizeLog(String value) {
        return Objects.requireNonNullElse(value, "").replaceAll("[\r\n]", "");
    }
}
