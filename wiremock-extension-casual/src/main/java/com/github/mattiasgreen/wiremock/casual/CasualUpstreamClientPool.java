package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualEndpointUri;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-endpoint synchronized pool of outbound {@link CasualClient} connections.
 * Isolates blocking connects per {@code host:port} so a slow upstream never stalls other endpoints,
 * and always closes replaced inactive clients.
 */
final class CasualUpstreamClientPool implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CasualUpstreamClientPool.class);

    private final UUID domainId;
    private final String domainName;
    private final int upstreamTimeoutSeconds;
    private final ConcurrentHashMap<String, CasualClient> clients = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> endpointLocks = new ConcurrentHashMap<>();

    CasualUpstreamClientPool(UUID domainId, String domainName, int upstreamTimeoutSeconds) {
        this.domainId = Objects.requireNonNull(domainId, "domainId must not be null");
        this.domainName = Objects.requireNonNull(domainName, "domainName must not be null");
        this.upstreamTimeoutSeconds = upstreamTimeoutSeconds;
    }

    CasualClient getOrConnect(CasualEndpointUri endpoint) {
        String key = endpoint.host() + ":" + endpoint.port();
        CasualClient existing = clients.get(key);
        if (existing != null && existing.isConnected()) {
            return existing;
        }
        Object lock = endpointLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            CasualClient current = clients.get(key);
            if (current != null && current.isConnected()) {
                return current;
            }
            CasualClient replacement =
                    new CasualClient(endpoint.host(), endpoint.port(), domainId, domainName, upstreamTimeoutSeconds);
            replacement.connect();
            CasualClient previous = clients.put(key, replacement);
            if (previous != null && previous != replacement) {
                closeQuietly(key, previous);
            }
            return replacement;
        }
    }

    @Override
    public void close() {
        for (Map.Entry<String, CasualClient> entry : clients.entrySet()) {
            closeQuietly(entry.getKey(), entry.getValue());
        }
        clients.clear();
        endpointLocks.clear();
    }

    private static void closeQuietly(String endpointKey, CasualClient client) {
        try {
            client.close();
        } catch (Exception e) {
            LOG.debug(
                    "Error closing pooled upstream client [{}]: {}",
                    Objects.requireNonNullElse(endpointKey, "")
                            .replace('\r', ' ')
                            .replace('\n', ' '),
                    Objects.requireNonNullElse(e.getMessage(), "")
                            .replace('\r', ' ')
                            .replace('\n', ' '));
        }
    }
}
