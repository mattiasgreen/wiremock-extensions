package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualMediationRules;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.common.FileSource;
import com.github.tomakehurst.wiremock.core.Options;
import com.github.tomakehurst.wiremock.extension.Extension;
import com.github.tomakehurst.wiremock.extension.ExtensionDeclarations;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.extension.WireMockServices;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.store.Stores;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-process {@link CasualStorePort} adapter connecting the Casual gateway directly to WireMock
 * public store and extension contracts ({@link WireMockServices}, {@link WireMockServer},
 * {@link Options}, and {@link Stores}) with zero reflection or HTTP loopback calls.
 */
public final class WireMockStoreAdapter implements CasualStorePort {

    private static final Logger LOG = LoggerFactory.getLogger(WireMockStoreAdapter.class);

    private final WireMockServer wireMockServer;
    private final WireMockServices wireMockServices;
    private final String explicitBaseUrl;

    public WireMockStoreAdapter(WireMockServer wireMockServer) {
        this(Objects.requireNonNull(wireMockServer, "wireMockServer must not be null"), null, null);
    }

    public WireMockStoreAdapter(WireMockServices wireMockServices, String baseUrl) {
        this(null, Objects.requireNonNull(wireMockServices, "wireMockServices must not be null"), baseUrl);
    }

    public WireMockStoreAdapter(WireMockServer wireMockServer, WireMockServices wireMockServices, String baseUrl) {
        if (wireMockServer == null && wireMockServices == null) {
            throw new IllegalArgumentException(
                    "In-process WireMockStoreAdapter requires WireMockServer or WireMockServices (use HttpCasualStoreAdapter for remote URLs)");
        }
        this.wireMockServer = wireMockServer;
        this.wireMockServices = wireMockServices;
        this.explicitBaseUrl = baseUrl != null
                ? CasualMediationRules.normalizeOptionalBaseUrl(baseUrl).orElse(null)
                : null;
    }

    @Override
    public Optional<StubMapping> findMatchingStub(Request request) {
        if (request == null) {
            return Optional.empty();
        }
        return CasualMediationRules.findMatchingStub(getActiveStubMappings(), request);
    }

    @Override
    public List<StubMapping> getActiveStubMappings() {
        if (wireMockServer != null) {
            return excludeParkedStubs(wireMockServer.getStubMappings().stream());
        }
        Stores stores = resolveStores();
        if (stores != null && stores.getStubStore() != null) {
            try {
                return excludeParkedStubs(stores.getStubStore().getAll());
            } catch (RuntimeException e) {
                LOG.debug("Could not query StubStore directly: {}", sanitize(e.getMessage()));
            }
        }
        return Collections.emptyList();
    }

    private static List<StubMapping> excludeParkedStubs(Stream<StubMapping> stubs) {
        return stubs.filter(s -> s != null && CasualMediationRules.isActiveStub(s))
                .toList();
    }

    @Override
    public String readBodyFromFile(String bodyFileName) {
        if (bodyFileName == null || bodyFileName.isBlank()) {
            return null;
        }
        String fromBlob = readFromBlobStore(bodyFileName);
        return fromBlob != null ? fromBlob : readFromFileSource(bodyFileName);
    }

    private String readFromBlobStore(String bodyFileName) {
        Stores stores = resolveStores();
        if (stores == null || stores.getFilesBlobStore() == null) {
            return null;
        }
        try {
            Optional<InputStream> streamOpt = stores.getFilesBlobStore().getStream(bodyFileName);
            if (streamOpt.isEmpty()) {
                return null;
            }
            try (InputStream in = streamOpt.get()) {
                byte[] bytes = in.readAllBytes();
                return bytes.length > 0 ? new String(bytes, StandardCharsets.UTF_8) : null;
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug(
                    "Could not read body file '{}' from BlobStore: {}",
                    sanitize(bodyFileName),
                    sanitize(e.getMessage()));
            return null;
        }
    }

    private String readFromFileSource(String bodyFileName) {
        FileSource filesRoot = resolveFilesRoot();
        if (filesRoot == null) {
            return null;
        }
        try {
            byte[] bytes = filesRoot.getBinaryFileNamed(bodyFileName).readContents();
            return (bytes != null && bytes.length > 0) ? new String(bytes, StandardCharsets.UTF_8) : null;
        } catch (RuntimeException e) {
            LOG.debug(
                    "Could not read body file '{}' from FileSource: {}",
                    sanitize(bodyFileName),
                    sanitize(e.getMessage()));
            return null;
        }
    }

    @Override
    public void recordServeEvent(ServeEvent serveEvent) {
        if (serveEvent == null) {
            return;
        }
        recordServeEventInJournal(serveEvent);
        notifyServeEventListeners(serveEvent);
    }

    private void recordServeEventInJournal(ServeEvent serveEvent) {
        if (isRequestJournalDisabled()) {
            return;
        }
        Stores stores = resolveStores();
        if (stores != null && stores.getRequestJournalStore() != null) {
            try {
                stores.getRequestJournalStore().add(serveEvent);
            } catch (RuntimeException e) {
                LOG.debug("Could not add ServeEvent to RequestJournalStore: {}", sanitize(e.getMessage()));
            }
        }
    }

    private boolean isRequestJournalDisabled() {
        return wireMockServer != null
                && wireMockServer.getOptions() != null
                && wireMockServer.getOptions().requestJournalDisabled();
    }

    private void notifyServeEventListeners(ServeEvent serveEvent) {
        for (ServeEventListener listener : resolveServeEventListeners()) {
            try {
                listener.afterComplete(serveEvent, Parameters.empty());
            } catch (RuntimeException e) {
                LOG.warn(
                        "Failed to notify ServeEventListener [{}]: {}",
                        sanitize(listener.getName()),
                        sanitize(e.getMessage()));
            }
        }
    }

    private List<ServeEventListener> resolveServeEventListeners() {
        List<ServeEventListener> ordered = new ArrayList<>();
        Set<ServeEventListener> seenInstances = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> seenNames = new HashSet<>();

        collectFromServices(wireMockServices, ordered, seenInstances, seenNames);
        if (wireMockServer != null && wireMockServer.getOptions() != null) {
            Options options = wireMockServer.getOptions();
            CasualRegistry.getInstance()
                    .getWireMockServices(options.getStores())
                    .ifPresent(s -> collectFromServices(s, ordered, seenInstances, seenNames));
            collectDeclaredListeners(options.getDeclaredExtensions(), ordered, seenInstances, seenNames);
        }
        return ordered;
    }

    private static void collectFromServices(
            WireMockServices services,
            List<ServeEventListener> ordered,
            Set<ServeEventListener> seenInstances,
            Set<String> seenNames) {
        if (services == null || services.getExtensions() == null) {
            return;
        }
        for (ServeEventListener listener :
                services.getExtensions().ofType(ServeEventListener.class).values()) {
            registerUniqueListener(listener, ordered, seenInstances, seenNames);
        }
    }

    private static void collectDeclaredListeners(
            ExtensionDeclarations declarations,
            List<ServeEventListener> ordered,
            Set<ServeEventListener> seenInstances,
            Set<String> seenNames) {
        if (declarations == null || declarations.getInstances() == null) {
            return;
        }
        for (Extension ext : declarations.getInstances().values()) {
            if (ext instanceof ServeEventListener listener) {
                registerUniqueListener(listener, ordered, seenInstances, seenNames);
            }
        }
    }

    private static void registerUniqueListener(
            ServeEventListener listener,
            List<ServeEventListener> ordered,
            Set<ServeEventListener> seenInstances,
            Set<String> seenNames) {
        if (listener == null || !seenInstances.add(listener)) {
            return;
        }
        String name = listener.getName();
        if (name != null && !seenNames.add(name)) {
            return;
        }
        ordered.add(listener);
    }

    private Stores resolveStores() {
        if (wireMockServices != null && wireMockServices.getStores() != null) {
            return wireMockServices.getStores();
        }
        if (wireMockServer != null
                && wireMockServer.getOptions() != null
                && wireMockServer.getOptions().getStores() != null) {
            return wireMockServer.getOptions().getStores();
        }
        return CasualRegistry.getInstance()
                .getWireMockServices()
                .map(WireMockServices::getStores)
                .orElse(null);
    }

    private FileSource resolveFilesRoot() {
        if (wireMockServices != null && wireMockServices.getFiles() != null) {
            return wireMockServices.getFiles();
        }
        if (wireMockServer != null && wireMockServer.getOptions() != null) {
            return wireMockServer.getOptions().filesRoot();
        }
        return CasualRegistry.getInstance()
                .getWireMockServices()
                .map(WireMockServices::getFiles)
                .orElse(null);
    }

    @Override
    public String getBaseUrl() {
        if (explicitBaseUrl != null) {
            return explicitBaseUrl;
        }
        if (wireMockServer != null && wireMockServer.isRunning()) {
            try {
                return wireMockServer.baseUrl();
            } catch (IllegalStateException ignored) {
                // Fall back when HTTP listener is disabled
            }
        }
        return "http://localhost:8080";
    }

    private static String sanitize(String value) {
        return value != null ? CasualMediationRules.sanitizeLogValue(value) : "";
    }
}
