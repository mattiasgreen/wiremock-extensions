package com.github.mattiasgreen.wiremock.ui;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Headless, zero-dependency reverse proxy &amp; asset server for WireMock Console UI.
 *
 * <p>Serves the official Vanilla JS Web UI at {@code /__admin/ui/}, and transparently forwards
 * all other administrative and application requests to the target WireMock instance.
 *
 * <p>Self-contained JDK 21 source file supporting JEP 330 direct launch:
 * <pre>{@code
 * java WireMockConsoleProxy.java [default-target-url] [local-port]
 * }</pre>
 */
public final class WireMockConsoleProxy {

    public static final String DEFAULT_TARGET_URL = "http://localhost:8080";
    public static final int DEFAULT_LOCAL_PORT = 19840;

    private static final Set<String> HOP_BY_HOP_HEADERS = Set.of(
            "connection",
            "content-length",
            "host",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade");

    private static final Set<String> PROXY_ROUTING_HEADERS =
            Set.of("x-forwarded-host", "x-forwarded-proto", "x-forwarded-prefix");

    /**
     * Sealed lifecycle ADT for the embedded HTTP server.
     * Eliminates impossible states such as {@code running == true} with a {@code null} server or port {@code 0}.
     */
    public sealed interface ProxyServerState permits ProxyServerState.Stopped, ProxyServerState.Running {

        record Stopped() implements ProxyServerState {}

        record Running(HttpServer server, int localPort) implements ProxyServerState {
            public Running {
                Objects.requireNonNull(server, "server must not be null");
                if (localPort <= 0) {
                    throw new IllegalArgumentException("localPort must be positive");
                }
            }
        }

        default boolean isRunning() {
            return this instanceof Running;
        }

        default int portOrZero() {
            return switch (this) {
                case Stopped ignored -> 0;
                case Running running -> running.localPort();
            };
        }
    }

    public record StaticAsset(
            int status, String contentType, String cacheControl, String servedFrom, byte[] bodyBytes) {
        public String bodyAsString() {
            return bodyBytes != null ? new String(bodyBytes, StandardCharsets.UTF_8) : "";
        }
    }

    private final HttpClient httpClient;
    private final AtomicReference<ProxyServerState> serverState = new AtomicReference<>(new ProxyServerState.Stopped());
    private final String defaultTargetUrl;

    public WireMockConsoleProxy() {
        this(DEFAULT_TARGET_URL);
    }

    public WireMockConsoleProxy(String defaultTargetUrl) {
        this(defaultTargetUrl, 0);
    }

    public WireMockConsoleProxy(String defaultTargetUrl, int preferredPort) {
        this.defaultTargetUrl =
                ProxyAssetSupport.normalizeUrl(defaultTargetUrl != null ? defaultTargetUrl : DEFAULT_TARGET_URL);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        startServer(preferredPort);
    }

    public synchronized void startServer(int preferredPort) {
        if (serverState.get().isRunning()) {
            return;
        }
        HttpServer server = bindHttpServer(preferredPort);
        int boundPort = server.getAddress().getPort();
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", new GatewayHandler());
        server.start();
        serverState.set(new ProxyServerState.Running(server, boundPort));
    }

    private static HttpServer bindHttpServer(int preferredPort) {
        int port = preferredPort > 0 ? preferredPort : DEFAULT_LOCAL_PORT;
        try {
            return HttpServer.create(new InetSocketAddress("localhost", port), 0);
        } catch (IOException ex) {
            return bindEphemeralServer();
        }
    }

    private static HttpServer bindEphemeralServer() {
        try {
            return HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to bind local HTTP server: " + e.getMessage(), e);
        }
    }

    public synchronized void stop() {
        ProxyServerState previous = serverState.getAndSet(new ProxyServerState.Stopped());
        if (previous instanceof ProxyServerState.Running running) {
            running.server().stop(0);
        }
    }

    public ProxyServerState getServerState() {
        return serverState.get();
    }

    public boolean isRunning() {
        return serverState.get().isRunning();
    }

    public int getLocalPort() {
        return serverState.get().portOrZero();
    }

    public String getLocalUiUrl() {
        return getLocalUiUrl(true);
    }

    public String getLocalUiUrl(boolean includeTargetParams) {
        int port = getLocalPort();
        if (!includeTargetParams || defaultTargetUrl == null || defaultTargetUrl.isBlank()) {
            return "http://localhost:" + port + "/__admin/ui/";
        }
        return "http://localhost:" + port + "/__admin/ui/?wiremock="
                + URLEncoder.encode(defaultTargetUrl, StandardCharsets.UTF_8)
                + "&strategy=proxy";
    }

    public String getDefaultTargetUrl() {
        return defaultTargetUrl;
    }

    public static StaticAsset loadStaticAsset(String resourcePath) {
        return ProxyAssetSupport.loadStaticAsset(resourcePath);
    }

    public static String resolveVersionJson() {
        return ProxyAssetSupport.resolveVersionJson();
    }

    private class GatewayHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if (ProxyAssetSupport.isRootRedirectPath(path)) {
                exchange.getResponseHeaders().set("Location", "/__admin/ui/");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (ProxyAssetSupport.isStaticUiAssetPath(path)) {
                handleStaticAsset(exchange, path.substring("/__admin/ui".length()));
                return;
            }
            handleProxyRequest(exchange);
        }
    }

    private void handleStaticAsset(HttpExchange exchange, String subPath) throws IOException {
        addCorsHeaders(exchange);
        if (handleCorsPreflight(exchange)) {
            return;
        }
        String assetPath = (subPath == null || subPath.isEmpty() || "/".equals(subPath)) ? "/index.html" : subPath;
        if (assetPath.contains("..")) {
            sendError(exchange, 400, "Invalid asset path");
            return;
        }
        writeStaticAssetResponse(exchange, loadStaticAsset("/ui" + assetPath));
    }

    private static void writeStaticAssetResponse(HttpExchange exchange, StaticAsset asset) throws IOException {
        if (asset.status() != 200) {
            sendError(exchange, asset.status(), asset.bodyAsString());
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", asset.contentType());
        exchange.getResponseHeaders().set("Cache-Control", asset.cacheControl());
        if (asset.servedFrom() != null) {
            exchange.getResponseHeaders().set("X-Served-From", asset.servedFrom());
        }
        exchange.sendResponseHeaders(200, asset.bodyBytes().length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(asset.bodyBytes());
        }
    }

    private void handleProxyRequest(HttpExchange exchange) throws IOException {
        addCorsHeaders(exchange);
        if (handleCorsPreflight(exchange)) {
            return;
        }
        String targetBase = ProxyAssetSupport.resolveTargetBase(exchange, defaultTargetUrl);
        HttpRequest upstreamRequest = buildUpstreamRequest(exchange, targetBase);
        forwardToUpstream(exchange, targetBase, upstreamRequest);
    }

    private static boolean handleCorsPreflight(HttpExchange exchange) throws IOException {
        if (!"OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            return false;
        }
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
        return true;
    }

    private static HttpRequest buildUpstreamRequest(HttpExchange exchange, String targetBase) throws IOException {
        String rawQuery = exchange.getRequestURI().getRawQuery();
        String fullPath = exchange.getRequestURI().getRawPath() + (rawQuery != null ? "?" + rawQuery : "");
        HttpRequest.Builder reqBuilder =
                HttpRequest.newBuilder().uri(URI.create(targetBase + fullPath)).timeout(Duration.ofSeconds(30));

        copyInboundHeaders(exchange, reqBuilder);
        byte[] requestBody = exchange.getRequestBody().readAllBytes();
        applyRequestMethod(reqBuilder, exchange.getRequestMethod().toUpperCase(Locale.ROOT), requestBody);
        return reqBuilder.build();
    }

    private static void copyInboundHeaders(HttpExchange exchange, HttpRequest.Builder reqBuilder) {
        for (Map.Entry<String, List<String>> header :
                exchange.getRequestHeaders().entrySet()) {
            String lowerName = header.getKey().toLowerCase(Locale.ROOT);
            if (!HOP_BY_HOP_HEADERS.contains(lowerName) && !PROXY_ROUTING_HEADERS.contains(lowerName)) {
                addHeaderValues(reqBuilder, header.getKey(), header.getValue());
            }
        }
    }

    private static void addHeaderValues(HttpRequest.Builder reqBuilder, String name, List<String> values) {
        for (String val : values) {
            try {
                reqBuilder.header(name, val);
            } catch (IllegalArgumentException ignored) {
                // Ignore restricted headers
            }
        }
    }

    private static void applyRequestMethod(HttpRequest.Builder reqBuilder, String method, byte[] requestBody) {
        HttpRequest.BodyPublisher publisher = (requestBody.length > 0)
                ? HttpRequest.BodyPublishers.ofByteArray(requestBody)
                : HttpRequest.BodyPublishers.noBody();
        switch (method) {
            case "GET" -> reqBuilder.GET();
            case "POST" -> reqBuilder.POST(publisher);
            case "PUT" -> reqBuilder.PUT(publisher);
            case "DELETE" -> reqBuilder.DELETE();
            default -> reqBuilder.method(method, publisher);
        }
    }

    private void forwardToUpstream(HttpExchange exchange, String targetBase, HttpRequest upstreamRequest)
            throws IOException {
        try {
            HttpResponse<byte[]> response = httpClient.send(upstreamRequest, HttpResponse.BodyHandlers.ofByteArray());
            writeUpstreamResponse(exchange, response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendError(exchange, 502, "Proxy request interrupted");
        } catch (Exception e) {
            sendError(
                    exchange,
                    502,
                    "Bad Gateway: Failed to connect to upstream "
                            + targetBase
                            + " ("
                            + ProxyAssetSupport.sanitizeError(e)
                            + ")");
        }
    }

    private static void writeUpstreamResponse(HttpExchange exchange, HttpResponse<byte[]> response) throws IOException {
        copyOutboundHeaders(exchange, response);
        byte[] body = response.body();
        boolean hasBody = body != null && body.length > 0;
        exchange.sendResponseHeaders(response.statusCode(), hasBody ? body.length : -1);
        if (hasBody) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private static void copyOutboundHeaders(HttpExchange exchange, HttpResponse<byte[]> response) {
        for (Map.Entry<String, List<String>> header : response.headers().map().entrySet()) {
            if (!HOP_BY_HOP_HEADERS.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                for (String val : header.getValue()) {
                    exchange.getResponseHeaders().add(header.getKey(), val);
                }
            }
        }
    }

    private static void addCorsHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders()
                .set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, PATCH, OPTIONS, HEAD");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "*");
        exchange.getResponseHeaders().set("Access-Control-Expose-Headers", "*");
    }

    private static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        byte[] body = String.format(Locale.ROOT, "{\"error\":\"%s\"}", message).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    public static void main(String[] args) {
        String target = (args.length > 0 && !args[0].isBlank()) ? args[0] : DEFAULT_TARGET_URL;
        int port = (args.length > 1) ? Integer.parseInt(args[1]) : DEFAULT_LOCAL_PORT;

        WireMockConsoleProxy proxy = new WireMockConsoleProxy(target, port);
        System.out.println(proxy.getLocalUiUrl());

        Runtime.getRuntime().addShutdownHook(new Thread(proxy::stop));
    }
}

/**
 * Self-contained helper co-located in {@code WireMockConsoleProxy.java} to preserve JEP 330
 * single-file source execution while keeping {@link WireMockConsoleProxy} focused on HTTP proxying.
 */
final class ProxyAssetSupport {

    private static final String DEFAULT_CONTENT_TYPE = "text/plain; charset=utf-8";

    private static final List<String> DEV_ROOT_CANDIDATES = List.of(
            System.getProperty("wiremock.ui.dev.staticDir", ""),
            "wiremock-extension-ui/src/main/resources",
            "../wiremock-extension-ui/src/main/resources",
            "src/main/resources");

    private static final Map<String, String> EXTENSION_CONTENT_TYPES = Map.of(
            ".html", "text/html; charset=utf-8",
            ".js", "application/javascript; charset=utf-8",
            ".mjs", "application/javascript; charset=utf-8",
            ".css", "text/css; charset=utf-8",
            ".json", "application/json; charset=utf-8",
            ".svg", "image/svg+xml",
            ".png", "image/png",
            ".gif", "image/gif",
            ".ico", "image/x-icon");

    private ProxyAssetSupport() {}

    static boolean isRootRedirectPath(String path) {
        return path.isEmpty()
                || "/".equals(path)
                || "/ui".equals(path)
                || "/ui/".equals(path)
                || "/__admin/ui".equals(path);
    }

    static boolean isStaticUiAssetPath(String path) {
        return path.startsWith("/__admin/ui/")
                && !"/__admin/ui/version".equals(path)
                && !path.startsWith("/__admin/ui/api/");
    }

    static String resolveTargetBase(HttpExchange exchange, String defaultTargetUrl) {
        String forwardedHost = exchange.getRequestHeaders().getFirst("X-Forwarded-Host");
        if (forwardedHost == null || forwardedHost.isBlank()) {
            return defaultTargetUrl;
        }
        String rawProto = exchange.getRequestHeaders().getFirst("X-Forwarded-Proto");
        String proto =
                (rawProto != null && !rawProto.isBlank()) ? rawProto.trim().toLowerCase(Locale.ROOT) : "http";
        String prefix = normalizePrefix(exchange.getRequestHeaders().getFirst("X-Forwarded-Prefix"));
        String host = normalizeForwardedHost(forwardedHost);
        return proto + "://" + host + prefix;
    }

    static String normalizeUrl(String url) {
        String trimmed = stripTrailingSlashes(url.trim());
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return "http://" + trimmed;
        }
        return trimmed;
    }

    static String sanitizeError(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur.getMessage() != null && !cur.getMessage().isBlank()) {
                return cur.getMessage().replace("\r", " ").replace("\n", " ");
            }
            cur = cur.getCause();
        }
        return t.getClass().getSimpleName();
    }

    static WireMockConsoleProxy.StaticAsset loadStaticAsset(String resourcePath) {
        if (resourcePath == null || resourcePath.contains("..")) {
            return errorAsset(400, "Invalid resource path");
        }
        String contentType = resolveContentType(resourcePath);
        String relativePath = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;

        return loadFromDevRoots(relativePath, contentType)
                .orElseGet(() -> loadFromClasspath(resourcePath, contentType));
    }

    static String resolveVersionJson() {
        WireMockConsoleProxy.StaticAsset asset = loadStaticAsset("/ui/version.json");
        if (asset.status() == 200 && asset.bodyBytes() != null && asset.bodyBytes().length > 0) {
            String json = new String(asset.bodyBytes(), StandardCharsets.UTF_8).trim();
            if (json.startsWith("{") && json.contains("\"version\"")) {
                return json;
            }
        }
        String version = resolveVersion();
        String commit = resolveGitCommit();
        String branch = resolveGitBranch();
        return String.format(
                Locale.ROOT, "{\"version\":\"%s\",\"commit\":\"%s\",\"branch\":\"%s\"}", version, commit, branch);
    }

    private static String normalizePrefix(String rawPrefix) {
        String prefix = rawPrefix != null ? stripTrailingSlashes(rawPrefix.trim()) : "";
        if (!prefix.isEmpty() && !prefix.startsWith("/")) {
            return "/" + prefix;
        }
        return prefix;
    }

    private static String normalizeForwardedHost(String rawHost) {
        String host = stripTrailingSlashes(rawHost.trim());
        if (host.startsWith("http://")) {
            return host.substring("http://".length());
        }
        if (host.startsWith("https://")) {
            return host.substring("https://".length());
        }
        return host;
    }

    private static String stripTrailingSlashes(String value) {
        String result = value;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static Optional<WireMockConsoleProxy.StaticAsset> loadFromDevRoots(
            String relativePath, String contentType) {
        for (String candidate : DEV_ROOT_CANDIDATES) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            Path filePath = Path.of(candidate, relativePath);
            if (Files.isRegularFile(filePath)) {
                return Optional.of(readDevFile(filePath, contentType));
            }
        }
        return Optional.empty();
    }

    private static WireMockConsoleProxy.StaticAsset readDevFile(Path filePath, String contentType) {
        try {
            byte[] bytes = Files.readAllBytes(filePath);
            return new WireMockConsoleProxy.StaticAsset(
                    200, contentType, "no-cache, no-store, must-revalidate", "dev-filesystem", bytes);
        } catch (IOException e) {
            return errorAsset(500, "Error reading dev resource from disk: " + e.getMessage());
        }
    }

    private static WireMockConsoleProxy.StaticAsset loadFromClasspath(String resourcePath, String contentType) {
        try (InputStream in = WireMockConsoleProxy.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return errorAsset(404, "Asset not found: " + resourcePath);
            }
            return new WireMockConsoleProxy.StaticAsset(
                    200, contentType, "public, max-age=3600", "classpath", in.readAllBytes());
        } catch (IOException e) {
            return errorAsset(500, "Error reading resource: " + e.getMessage());
        }
    }

    private static WireMockConsoleProxy.StaticAsset errorAsset(int status, String message) {
        return new WireMockConsoleProxy.StaticAsset(
                status, "text/plain", "no-cache", null, message.getBytes(StandardCharsets.UTF_8));
    }

    private static String resolveContentType(String path) {
        int dotIdx = path.lastIndexOf('.');
        if (dotIdx < 0) {
            return DEFAULT_CONTENT_TYPE;
        }
        return EXTENSION_CONTENT_TYPES.getOrDefault(
                path.substring(dotIdx).toLowerCase(Locale.ROOT), DEFAULT_CONTENT_TYPE);
    }

    private static String resolveVersion() {
        String ver = WireMockConsoleProxy.class.getPackage().getImplementationVersion();
        return (ver != null && !ver.isBlank()) ? ver : "dev";
    }

    private static String resolveGitCommit() {
        try {
            return readGitOutput(new ProcessBuilder("git", "rev-parse", "--short", "HEAD").start(), "unknown");
        } catch (IOException | RuntimeException ignored) {
            return "unknown";
        }
    }

    private static String resolveGitBranch() {
        try {
            return readGitOutput(new ProcessBuilder("git", "rev-parse", "--abbrev-ref", "HEAD").start(), "main");
        } catch (IOException | RuntimeException ignored) {
            return "main";
        }
    }

    private static String readGitOutput(Process process, String fallback) throws IOException {
        try (InputStream in = process.getInputStream()) {
            String output = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!output.isBlank() && !output.contains("fatal")) {
                return output;
            }
        }
        return fallback;
    }
}
