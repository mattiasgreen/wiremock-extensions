package com.github.mattiasgreen.wiremock.otel;

import com.github.mattiasgreen.wiremock.support.NetEmMetricsSource;
import com.github.mattiasgreen.wiremock.support.NetEmProxyMetricsSnapshot;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.WireMockServices;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.ObservableLongMeasurement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Package-private binder registering WireMock runtime health and TCP NetEm observable instruments
 * onto an OpenTelemetry {@link Meter}.
 */
final class OtelNetEmMetricsBinder {

    private static final AttributeKey<String> ATTR_STATUS = AttributeKey.stringKey("status");
    private static final AttributeKey<String> ATTR_PROXY = AttributeKey.stringKey("proxy");

    private OtelNetEmMetricsBinder() {}

    static void registerRuntimeGauges(Meter meter, Supplier<Admin> adminSupplier) {
        meter.gaugeBuilder("wiremock_journal_size_requests")
                .setDescription("Current count of requests in WireMock journal")
                .ofLongs()
                .buildWithCallback(m -> observeAdmin(adminSupplier, admin -> {
                    if (admin.getServeEvents() != null) {
                        m.record(admin.getServeEvents().getServeEvents().size());
                    }
                }));

        meter.gaugeBuilder("wiremock_journal_capacity")
                .setDescription("Maximum configured capacity for WireMock request journal (-1 if unbounded)")
                .ofLongs()
                .buildWithCallback(m -> observeAdmin(adminSupplier, admin -> {
                    if (admin.getOptions() != null && admin.getOptions().maxRequestJournalEntries() != null) {
                        m.record(admin.getOptions().maxRequestJournalEntries().orElse(-1));
                    }
                }));

        meter.gaugeBuilder("wiremock_stubs_total")
                .setDescription("Total number of stub mappings in WireMock")
                .ofLongs()
                .buildWithCallback(m -> observeAdmin(adminSupplier, admin -> {
                    if (admin.listAllStubMappings() != null) {
                        m.record(
                                admin.listAllStubMappings().getMappings().size(), Attributes.of(ATTR_STATUS, "active"));
                    }
                }));
    }

    static void registerNetEmInstruments(Meter meter, Supplier<Collection<NetEmProxyMetricsSnapshot>> netEmSupplier) {
        if (netEmSupplier == null) {
            return;
        }
        meter.gaugeBuilder("wiremock_netem_connections_active")
                .setDescription("Active client connections on NetEm proxy")
                .ofLongs()
                .buildWithCallback(m -> observeNetEm(netEmSupplier, proxy -> recordActiveConnections(m, proxy)));

        meter.counterBuilder("wiremock_netem_transfers_total")
                .setDescription("Total transfers processed through NetEm proxy")
                .buildWithCallback(m -> observeNetEm(netEmSupplier, proxy -> recordTransfers(m, proxy)));

        meter.counterBuilder("wiremock_netem_bytes_transferred_total")
                .setDescription("Total bytes transferred through NetEm proxy")
                .buildWithCallback(m -> observeNetEm(netEmSupplier, proxy -> recordBytes(m, proxy)));
    }

    static Supplier<Collection<NetEmProxyMetricsSnapshot>> serviceNetEmSupplier(WireMockServices services) {
        Supplier<Collection<NetEmProxyMetricsSnapshot>> fallback = defaultNetEmSupplier();
        return () -> collectServiceNetEmSnapshots(services, fallback);
    }

    private static Collection<NetEmProxyMetricsSnapshot> collectServiceNetEmSnapshots(
            WireMockServices services, Supplier<Collection<NetEmProxyMetricsSnapshot>> fallback) {
        if (services == null || services.getExtensions() == null) {
            return fallback.get();
        }
        Collection<NetEmMetricsSource> sources =
                services.getExtensions().ofType(NetEmMetricsSource.class).values();
        if (sources.isEmpty()) {
            return fallback.get();
        }
        List<NetEmProxyMetricsSnapshot> snapshots = new ArrayList<>();
        for (NetEmMetricsSource source : sources) {
            List<NetEmProxyMetricsSnapshot> items = source.snapshotProxies();
            if (items != null) {
                snapshots.addAll(items);
            }
        }
        return snapshots;
    }

    static Supplier<Collection<NetEmProxyMetricsSnapshot>> defaultNetEmSupplier() {
        return () -> {
            try {
                List<NetEmProxyMetricsSnapshot> snapshots = new ArrayList<>();
                for (NetEmMetricsSource source : ServiceLoader.load(NetEmMetricsSource.class)) {
                    List<NetEmProxyMetricsSnapshot> items = source.snapshotProxies();
                    if (items != null) {
                        snapshots.addAll(items);
                    }
                }
                return snapshots;
            } catch (ServiceConfigurationError | LinkageError | RuntimeException ignored) {
                return List.of();
            }
        };
    }

    private static void observeAdmin(Supplier<Admin> adminSupplier, Consumer<Admin> observer) {
        try {
            Admin currentAdmin = adminSupplier.get();
            if (currentAdmin != null) {
                observer.accept(currentAdmin);
            }
        } catch (RuntimeException ignored) {
            // Admin may be unavailable during shutdown
        }
    }

    private static void observeNetEm(
            Supplier<Collection<NetEmProxyMetricsSnapshot>> supplier, Consumer<NetEmProxyMetricsSnapshot> observer) {
        try {
            Collection<NetEmProxyMetricsSnapshot> proxies = supplier.get();
            if (proxies == null || proxies.isEmpty()) {
                return;
            }
            for (NetEmProxyMetricsSnapshot proxy : proxies) {
                observer.accept(proxy);
            }
        } catch (LinkageError | RuntimeException ignored) {
            // NetEm module is optional at runtime
        }
    }

    private static void recordActiveConnections(ObservableLongMeasurement m, NetEmProxyMetricsSnapshot proxy) {
        m.record(proxy.activeConnections(), Attributes.of(ATTR_PROXY, proxyName(proxy)));
    }

    private static void recordTransfers(ObservableLongMeasurement m, NetEmProxyMetricsSnapshot proxy) {
        String name = proxyName(proxy);
        m.record(proxy.normalTransfers(), transferAttrs(name, "normal", "none"));
        m.record(proxy.impairedTransfers(), transferAttrs(name, "impaired", "any"));
        proxy.toxicCounters().forEach((toxic, count) -> m.record(count, transferAttrs(name, "impaired", toxic)));
    }

    private static void recordBytes(ObservableLongMeasurement m, NetEmProxyMetricsSnapshot proxy) {
        String name = proxyName(proxy);
        m.record(proxy.bytesUpstreamNormal(), bytesAttrs(name, "upstream", "normal"));
        m.record(proxy.bytesDownstreamNormal(), bytesAttrs(name, "downstream", "normal"));
        m.record(proxy.bytesUpstreamImpaired(), bytesAttrs(name, "upstream", "impaired"));
        m.record(proxy.bytesDownstreamImpaired(), bytesAttrs(name, "downstream", "impaired"));
    }

    private static String proxyName(NetEmProxyMetricsSnapshot proxy) {
        return proxy.name() != null ? proxy.name() : "default";
    }

    private static Attributes transferAttrs(String proxy, String outcome, String toxic) {
        return Attributes.builder()
                .put("proxy", proxy)
                .put("outcome", outcome)
                .put("toxic", toxic)
                .build();
    }

    private static Attributes bytesAttrs(String proxy, String direction, String outcome) {
        return Attributes.builder()
                .put("proxy", proxy)
                .put("direction", direction)
                .put("outcome", outcome)
                .build();
    }
}
