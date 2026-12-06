package com.github.mattiasgreen.wiremock.ui;

import com.github.mattiasgreen.wiremock.ui.core.ProxyTargetResolver;
import com.github.mattiasgreen.wiremock.ui.core.UiAssetPolicy;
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
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Headless, zero-dependency reverse proxy &amp; asset server for WireMock Console UI.
 *
 * <p>Serves the official Vanilla JS Web UI at {@code /__admin/ui/}, and transparently forwards
 * all other administrative and application requests to the target WireMock instance.
 *
 * <p>Supports per-request dynamic routing via standard HTTP headers:
 * <ul>
 *   <li>{@code X-Forwarded-Host}: Remote WireMock host and optional port (e.g. {@code staging.corp:8443}).</li>
 *   <li>{@code X-Forwarded-Proto}: Remote scheme ({@code http} or {@code https}, defaults to {@code http}).</li>
 *   <li>{@code X-Forwarded-Prefix}: Optional base path prefix (e.g. {@code /test-envs/env123/wiremock}).</li>
 * </ul>
 */
public final class WireMockConsoleProxy {

    public static final String DEFAULT_TARGET_URL = "http://localhost:8080";
    public static final int DEFAULT_LOCAL_PORT = 19840;

    private static final String VERSION_JSON = "{\"version\":\"1.2.0\",\"commit\":\"HEAD\",\"branch\":\"standalone\"}";

    private static final List<String> DEV_ROOT_CANDIDATES = List.of(
            System.getProperty("wiremock.ui.dev.staticDir", ""),
            "wiremock-extension-ui/src/main/resources",
            "../wiremock-extension-ui/src/main/resources",
            "src/main/resources");

    private final HttpClient httpClient;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final String defaultTargetUrl;

    private HttpServer server;
    private int localPort;

    public WireMockConsoleProxy() {
        this(DEFAULT_TARGET_URL);
    }

    public WireMockConsoleProxy(String defaultTargetUrl) {
        this(defaultTargetUrl, 0);
    }

    public WireMockConsoleProxy(String defaultTargetUrl, int preferredPort) {
        this.defaultTargetUrl =
                ProxyTargetResolver.normalizeUrl(defaultTargetUrl != null ? defaultTargetUrl : DEFAULT_TARGET_URL);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        startServer(preferredPort);
    }

    public synchronized void startServer(int preferredPort) {
        if (running.get()) {
            return;
        }
        HttpServer bound = bindHttpServer(preferredPort > 0 ? preferredPort : DEFAULT_LOCAL_PORT);
        this.server = bound;
        this.localPort = server.getAddress().getPort();
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        this.server.createContext("/", new GatewayHandler());
        this.server.start();
        this.running.set(true);
    }

    public synchronized void stop() {
        if (!running.get()) {
            return;
        }
        running.set(false);
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    public int getLocalPort() {
        return localPort;
    }

    public String getLocalUiUrl() {
        return getLocalUiUrl(true);
    }

    public String getLocalUiUrl(boolean includeTargetParams) {
        if (!includeTargetParams || defaultTargetUrl == null || defaultTargetUrl.isBlank()) {
            return "http://localhost:" + localPort + "/__admin/ui/";
        }
        return "http://localhost:" + localPort + "/__admin/ui/?wiremock="
                + URLEncoder.encode(defaultTargetUrl, StandardCharsets.UTF_8)
                + "&strategy=proxy";
    }

    public String getDefaultTargetUrl() {
        return defaultTargetUrl;
    }

    private static HttpServer bindHttpServer(int port) {
        try {
            return HttpServer.create(new InetSocketAddress("localhost", port), 0);
        } catch (IOException ex) {
            try {
                return HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to bind local HTTP server: " + e.getMessage(), e);
            }
        }
    }

    private class GatewayHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if (UiAssetPolicy.isRootRedirectPath(path)) {
                exchange.getResponseHeaders().set("Location", "/__admin/ui/");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (path.startsWith("/__admin/ui/")) {
                handleStaticAsset(exchange, path.substring("/__admin/ui".length()));
                return;
            }
            handleProxyRequest(exchange);
        }
    }

    private void handleStaticAsset(HttpExchange exchange, String subPath) throws IOException {
        if (handleCorsPreflight(exchange)) {
            return;
        }

        String assetPath = UiAssetPolicy.normalizeAssetSubPath(subPath);
        if (!UiAssetPolicy.isSafeResourcePath(assetPath)) {
            sendError(exchange, 400, "Invalid asset path");
            return;
        }
        if ("/version".equals(assetPath)) {
            writeBytes(exchange, 200, "application/json; charset=utf-8", VERSION_JSON.getBytes(StandardCharsets.UTF_8));
            return;
        }

        Optional<byte[]> contentOpt = loadAssetBytes("/ui" + assetPath);
        if (contentOpt.isEmpty()) {
            sendError(exchange, 404, "Asset not found: " + assetPath);
            return;
        }
        writeBytes(exchange, 200, UiAssetPolicy.resolveContentType(assetPath), contentOpt.get());
    }

    private void handleProxyRequest(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) {
            return;
        }

        String targetBase = resolveTargetBase(exchange);
        URI targetUri = buildTargetUri(targetBase, exchange.getRequestURI());
        HttpRequest upstreamRequest = buildUpstreamRequest(exchange, targetUri);

        try {
            HttpResponse<byte[]> response = httpClient.send(upstreamRequest, HttpResponse.BodyHandlers.ofByteArray());
            forwardUpstreamResponse(exchange, response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendError(exchange, 502, "Proxy request interrupted");
        } catch (Exception e) {
            String sanitized = ProxyTargetResolver.sanitizeErrorMessage(e.getMessage());
            sendError(
                    exchange, 502, "Bad Gateway: Failed to connect to upstream " + targetBase + " (" + sanitized + ")");
        }
    }

    private HttpRequest buildUpstreamRequest(HttpExchange exchange, URI targetUri) throws IOException {
        byte[] requestBody = exchange.getRequestBody().readAllBytes();
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder().uri(targetUri).timeout(Duration.ofSeconds(30));
        copyInboundHeaders(exchange, reqBuilder);
        applyMethodAndBody(reqBuilder, exchange.getRequestMethod().toUpperCase(Locale.ROOT), requestBody);
        return reqBuilder.build();
    }

    private static void copyInboundHeaders(HttpExchange exchange, HttpRequest.Builder reqBuilder) {
        for (Map.Entry<String, List<String>> header :
                exchange.getRequestHeaders().entrySet()) {
            if (ProxyTargetResolver.isForwardableRequestHeader(header.getKey())) {
                addHeaderValues(reqBuilder, header.getKey(), header.getValue());
            }
        }
    }

    private static void addHeaderValues(HttpRequest.Builder reqBuilder, String name, List<String> values) {
        for (String val : values) {
            try {
                reqBuilder.header(name, val);
            } catch (IllegalArgumentException ignored) {
                // Ignore restricted headers rejected by java.net.http.HttpRequest
            }
        }
    }

    private static void applyMethodAndBody(HttpRequest.Builder reqBuilder, String method, byte[] requestBody) {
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

    private static void forwardUpstreamResponse(HttpExchange exchange, HttpResponse<byte[]> response)
            throws IOException {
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
            if (ProxyTargetResolver.isForwardableResponseHeader(header.getKey())) {
                for (String val : header.getValue()) {
                    exchange.getResponseHeaders().add(header.getKey(), val);
                }
            }
        }
    }

    private String resolveTargetBase(HttpExchange exchange) {
        return ProxyTargetResolver.resolveTargetBase(
                exchange.getRequestHeaders().getFirst("X-Forwarded-Host"),
                exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"),
                exchange.getRequestHeaders().getFirst("X-Forwarded-Prefix"),
                defaultTargetUrl);
    }

    private static URI buildTargetUri(String targetBase, URI requestUri) {
        String rawQuery = requestUri.getRawQuery();
        String fullPath = requestUri.getRawPath() + (rawQuery != null ? "?" + rawQuery : "");
        return URI.create(targetBase + fullPath);
    }

    private static boolean handleCorsPreflight(HttpExchange exchange) throws IOException {
        addCorsHeaders(exchange);
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return true;
        }
        return false;
    }

    private static void addCorsHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders()
                .set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, PATCH, OPTIONS, HEAD");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "*");
        exchange.getResponseHeaders().set("Access-Control-Expose-Headers", "*");
    }

    private static void writeBytes(HttpExchange exchange, int status, String contentType, byte[] content)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-store, must-revalidate");
        exchange.sendResponseHeaders(status, content.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(content);
        }
    }

    private static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        byte[] body = String.format("{\"error\":\"%s\"}", message).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private Optional<byte[]> loadAssetBytes(String resourcePath) {
        Optional<byte[]> devBytes = loadFromDevFilesystem(UiAssetPolicy.toRelativePath(resourcePath));
        return devBytes.isPresent() ? devBytes : loadFromClasspath(resourcePath);
    }

    private static Optional<byte[]> loadFromDevFilesystem(String relativePath) {
        for (String candidate : DEV_ROOT_CANDIDATES) {
            Optional<byte[]> bytes = readCandidateFile(candidate, relativePath);
            if (bytes.isPresent()) {
                return bytes;
            }
        }
        return Optional.empty();
    }

    private static Optional<byte[]> readCandidateFile(String candidate, String relativePath) {
        if (candidate == null || candidate.isBlank()) {
            return Optional.empty();
        }
        Path filePath = Path.of(candidate, relativePath);
        if (!Files.isRegularFile(filePath)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readAllBytes(filePath));
        } catch (IOException ignored) {
            // Fall through to next candidate or classpath resource
            return Optional.empty();
        }
    }

    private static Optional<byte[]> loadFromClasspath(String resourcePath) {
        try (InputStream in = WireMockConsoleProxy.class.getResourceAsStream(resourcePath)) {
            return in != null ? Optional.of(in.readAllBytes()) : Optional.empty();
        } catch (IOException ignored) {
            // Missing or unreadable classpath asset yields 404
            return Optional.empty();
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
