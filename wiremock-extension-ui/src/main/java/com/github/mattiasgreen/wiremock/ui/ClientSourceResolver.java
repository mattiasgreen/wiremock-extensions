package com.github.mattiasgreen.wiremock.ui;

import com.github.mattiasgreen.wiremock.support.ServeEventTrafficSupport;
import com.github.mattiasgreen.wiremock.ui.core.ClientSourceRules;
import com.github.tomakehurst.wiremock.http.Request;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Extracts effective caller source IPs from WireMock requests and performs non-blocking
 * reverse DNS ({@code PTR}) resolution on Java 21 virtual threads with an in-memory TTL cache.
 */
public final class ClientSourceResolver {

    static final long DEFAULT_BATCH_TIMEOUT_MS = 50L;
    static final Duration DEFAULT_CACHE_TTL = Duration.ofMinutes(15);
    static final int MAX_CACHE_SIZE = 2048;

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final Executor VIRTUAL_THREAD_EXECUTOR =
            task -> Thread.ofVirtual().name("wiremock-dns-", 0).start(task);

    private record CacheEntry(String hostname, long expiresAtNanos) {}

    private final Function<String, String> reverseDnsLookup;
    private final long batchTimeoutMillis;
    private final long cacheTtlNanos;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<String>> inFlight = new ConcurrentHashMap<>();

    public ClientSourceResolver() {
        this(ClientSourceResolver::jdkReverseLookup, DEFAULT_BATCH_TIMEOUT_MS, DEFAULT_CACHE_TTL);
    }

    public ClientSourceResolver(Function<String, String> reverseDnsLookup, long batchTimeoutMillis, Duration cacheTtl) {
        this.reverseDnsLookup = Objects.requireNonNull(reverseDnsLookup, "reverseDnsLookup must not be null");
        this.batchTimeoutMillis = Math.max(0L, batchTimeoutMillis);
        Duration effectiveTtl = cacheTtl != null ? cacheTtl : DEFAULT_CACHE_TTL;
        this.cacheTtlNanos = Math.max(0L, effectiveTtl.toNanos());
    }

    /**
     * Extracts the effective caller IP from a WireMock {@link Request}.
     * Precedence: {@code X-Forwarded-For} (first hop) -&gt; {@code X-Real-IP} -&gt; {@code request.getClientIp()}.
     */
    public static String extractSourceIp(Request request) {
        return ServeEventTrafficSupport.extractClientIp(request);
    }

    /**
     * Normalizes a raw IP or host token by stripping ports, IPv6 brackets/zones, and rejecting unsafe characters.
     */
    public static String normalizeSourceToken(String raw) {
        return ServeEventTrafficSupport.normalizeSourceToken(raw);
    }

    /**
     * Resolves hostnames for the given collection of normalized source IPs within the bounded batch timeout.
     * Cache misses are resolved asynchronously on virtual threads and cached (including negative results).
     */
    public Map<String, String> resolveHosts(Collection<String> sourceIps) {
        Set<String> uniqueTokens = collectUniqueTokens(sourceIps);
        if (uniqueTokens.isEmpty()) {
            return Map.of();
        }

        Map<String, String> resolved = new HashMap<>();
        List<Map.Entry<String, CompletableFuture<String>>> pending = partitionCachedAndPending(uniqueTokens, resolved);
        if (!pending.isEmpty()) {
            awaitPendingLookups(pending);
            collectPendingResults(pending, resolved);
        }
        return resolved;
    }

    private static Set<String> collectUniqueTokens(Collection<String> sourceIps) {
        if (sourceIps == null || sourceIps.isEmpty()) {
            return Set.of();
        }
        Set<String> uniqueTokens = new LinkedHashSet<>();
        for (String raw : sourceIps) {
            String normalized = normalizeSourceToken(raw);
            if (!normalized.isEmpty()) {
                uniqueTokens.add(normalized);
            }
        }
        return uniqueTokens;
    }

    private List<Map.Entry<String, CompletableFuture<String>>> partitionCachedAndPending(
            Set<String> uniqueTokens, Map<String, String> resolved) {
        List<Map.Entry<String, CompletableFuture<String>>> pending = new ArrayList<>();
        long now = System.nanoTime();
        for (String token : uniqueTokens) {
            if (isLoopbackToken(token)) {
                resolved.put(token, "localhost");
                continue;
            }
            CacheEntry cached = cache.get(token);
            if (cached != null && now < cached.expiresAtNanos()) {
                resolved.put(token, cached.hostname());
                continue;
            }
            pending.add(Map.entry(token, getOrStartLookup(token)));
        }
        return pending;
    }

    private void awaitPendingLookups(List<Map.Entry<String, CompletableFuture<String>>> pending) {
        if (batchTimeoutMillis <= 0L) {
            return;
        }
        CompletableFuture<?>[] all = pending.stream().map(Map.Entry::getValue).toArray(CompletableFuture[]::new);
        try {
            CompletableFuture.allOf(all).get(batchTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignored) {
            // Slow lookups finish asynchronously on their virtual thread and warm the cache
        }
    }

    private static void collectPendingResults(
            List<Map.Entry<String, CompletableFuture<String>>> pending, Map<String, String> resolved) {
        for (Map.Entry<String, CompletableFuture<String>> entry : pending) {
            CompletableFuture<String> future = entry.getValue();
            String value = future.isDone() && !future.isCompletedExceptionally()
                    ? ClientSourceRules.sanitizeHostResult(future.getNow(""))
                    : "";
            resolved.put(entry.getKey(), value);
        }
    }

    private CompletableFuture<String> getOrStartLookup(String token) {
        CompletableFuture<String> created = new CompletableFuture<>();
        CompletableFuture<String> existing = inFlight.putIfAbsent(token, created);
        if (existing != null) {
            return existing;
        }
        VIRTUAL_THREAD_EXECUTOR.execute(() -> executeLookup(token, created));
        return created;
    }

    private void executeLookup(String token, CompletableFuture<String> created) {
        String safeHost = "";
        try {
            safeHost = ClientSourceRules.sanitizeHostResult(reverseDnsLookup.apply(token));
        } catch (RuntimeException ignored) {
            // Treat lookup exceptions as unresolved
        } finally {
            putInCache(token, safeHost);
            inFlight.remove(token, created);
            created.complete(safeHost);
        }
    }

    private void putInCache(String token, String host) {
        if (cacheTtlNanos <= 0L) {
            return;
        }
        long now = System.nanoTime();
        evictIfCacheFull(now);
        cache.put(token, new CacheEntry(host, now + cacheTtlNanos));
    }

    private void evictIfCacheFull(long now) {
        if (cache.size() < MAX_CACHE_SIZE) {
            return;
        }
        cache.entrySet().removeIf(entry -> now >= entry.getValue().expiresAtNanos());
        if (cache.size() >= MAX_CACHE_SIZE) {
            cache.clear();
        }
    }

    static boolean isLoopbackToken(String token) {
        return ClientSourceRules.isLoopbackToken(token);
    }

    static String jdkReverseLookup(String token) {
        if (token == null || token.isBlank()) {
            return "";
        }
        if (isLoopbackToken(token)) {
            return "localhost";
        }
        Optional<byte[]> ipBytes = ClientSourceRules.parseIpLiteral(token);
        if (ipBytes.isPresent()) {
            return resolveIpAddress(token, ipBytes.get());
        }
        return ClientSourceRules.normalizeDirectHostname(token).orElse("");
    }

    private static String resolveIpAddress(String token, byte[] ipBytes) {
        try {
            InetAddress addr = InetAddress.getByAddress(ipBytes);
            if (addr.isLoopbackAddress()) {
                return "localhost";
            }
            return normalizeReverseHost(token, addr.getHostAddress(), addr.getHostName());
        } catch (UnknownHostException e) {
            return "";
        }
    }

    private static String normalizeReverseHost(String token, String hostAddress, String hostName) {
        if (hostName == null || hostName.isBlank()) {
            return "";
        }
        String normalizedHost = normalizeSourceToken(hostName);
        boolean isEchoedIp = normalizedHost.isEmpty()
                || normalizedHost.equalsIgnoreCase(normalizeSourceToken(token))
                || normalizedHost.equalsIgnoreCase(hostAddress);
        return isEchoedIp ? "" : normalizedHost;
    }

    static byte[] parseIpLiteral(String token) {
        return ClientSourceRules.parseIpLiteral(token).orElse(EMPTY_BYTES);
    }
}
