package com.github.mattiasgreen.wiremock.ui;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class WireMockConsoleProxyTest {

    private WireMockServer defaultWireMock;
    private WireMockConsoleProxy proxy;
    private HttpClient client;

    @BeforeEach
    void setUp() {
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        defaultWireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        defaultWireMock.start();

        defaultWireMock.stubFor(
                get(urlEqualTo("/api/cases")).willReturn(okJson("{\"cases\": [{\"id\": 101, \"status\": \"OPEN\"}]}")));

        proxy = new WireMockConsoleProxy(defaultWireMock.baseUrl(), 0);
    }

    @AfterEach
    void tearDown() {
        if (proxy != null) {
            proxy.stop();
        }
        if (defaultWireMock != null && defaultWireMock.isRunning()) {
            defaultWireMock.stop();
        }
    }

    @Test
    @DisplayName("Root URL redirects (302) to /__admin/ui/")
    void shouldRedirectRootToWebUi() throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/"))
                .GET()
                .build();

        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(302);
        assertThat(resp.headers().firstValue("Location").orElse("")).contains("/__admin/ui/");
    }

    @Test
    @DisplayName("Serves Web UI static assets directly with CORS headers")
    void shouldServeWebUiStaticAssets() throws Exception {
        // 1. HTML index
        HttpRequest htmlReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/__admin/ui/"))
                .GET()
                .build();
        HttpResponse<String> htmlResp = client.send(htmlReq, HttpResponse.BodyHandlers.ofString());
        assertThat(htmlResp.statusCode()).isEqualTo(200);
        assertThat(htmlResp.body()).contains("<!DOCTYPE html>");
        assertThat(htmlResp.body()).contains("WireMock Console");
        assertThat(htmlResp.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
                .contains("*");

        // 2. CSS stylesheet
        HttpRequest cssReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/__admin/ui/style.css"))
                .GET()
                .build();
        HttpResponse<String> cssResp = client.send(cssReq, HttpResponse.BodyHandlers.ofString());
        assertThat(cssResp.statusCode()).isEqualTo(200);
        assertThat(cssResp.headers().firstValue("Content-Type").orElse("")).contains("text/css");

        // 3. JS module
        HttpRequest jsReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/__admin/ui/app.js"))
                .GET()
                .build();
        HttpResponse<String> jsResp = client.send(jsReq, HttpResponse.BodyHandlers.ofString());
        assertThat(jsResp.statusCode()).isEqualTo(200);
        assertThat(jsResp.headers().firstValue("Content-Type").orElse("")).contains("javascript");
    }

    @Test
    @DisplayName("Transparently proxies /__admin/mappings to default upstream target")
    void shouldProxyAdminMappingsToDefaultTarget() throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/__admin/mappings"))
                .GET()
                .build();

        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("/api/cases");
        assertThat(resp.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
                .contains("*");
    }

    @Test
    @DisplayName("Routes dynamically per-request using X-Forwarded-Host and X-Forwarded-Proto")
    void shouldRouteDynamicallyViaForwardedHeaders() throws Exception {
        WireMockServer secondary =
                new WireMockServer(WireMockConfiguration.options().dynamicPort());
        secondary.start();
        try {
            secondary.stubFor(
                    get(urlEqualTo("/api/staging/users")).willReturn(okJson("{\"users\": [\"Alice\", \"Bob\"]}")));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/api/staging/users"))
                    .header("X-Forwarded-Host", "localhost:" + secondary.port())
                    .header("X-Forwarded-Proto", "http")
                    .GET()
                    .build();

            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).contains("Alice");
            assertThat(resp.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
                    .contains("*");
        } finally {
            secondary.stop();
        }
    }

    @Test
    @DisplayName("Supports remote base path prefix via X-Forwarded-Prefix")
    void shouldSupportForwardedPrefix() throws Exception {
        WireMockServer ingressServer =
                new WireMockServer(WireMockConfiguration.options().dynamicPort());
        ingressServer.start();
        try {
            // Remote WireMock is mounted behind a gateway at /test-envs/env123/wiremock
            ingressServer.stubFor(get(urlEqualTo("/test-envs/env123/wiremock/__admin/mappings"))
                    .willReturn(okJson("{\"mappings\": [{\"name\": \"Ingress Stub\"}]}")));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/__admin/mappings"))
                    .header("X-Forwarded-Host", "localhost:" + ingressServer.port())
                    .header("X-Forwarded-Proto", "http")
                    .header("X-Forwarded-Prefix", "/test-envs/env123/wiremock")
                    .GET()
                    .build();

            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).contains("Ingress Stub");
            assertThat(resp.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
                    .contains("*");
        } finally {
            ingressServer.stop();
        }
    }

    @Test
    @DisplayName("Serves UI build-info.json statically with commit, ISO buildTimestamp, and CORS headers")
    void shouldServeUiBuildInfo() throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/__admin/ui/build-info.json"))
                .GET()
                .build();

        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).contains("\"commit\"").contains("\"buildTimestamp\"");
        assertThat(resp.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
                .contains("*");
    }

    @Test
    @DisplayName("Proxies /__admin/ui/version to target backend so UI detects backend plugin versions")
    void shouldProxyBackendVersionInfo() throws Exception {
        // Against vanilla WireMock without wiremock-extension-ui, /__admin/ui/version is proxied and returns 404
        HttpRequest vanillaReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/__admin/ui/version"))
                .GET()
                .build();
        HttpResponse<String> vanillaResp = client.send(vanillaReq, HttpResponse.BodyHandlers.ofString());
        assertThat(vanillaResp.statusCode()).isEqualTo(404);

        // Against a WireMock server with UiAdminApiEndpoint, /__admin/ui/version returns backend commit & extensions
        WireMockServer extServer =
                new WireMockServer(WireMockConfiguration.options().dynamicPort().extensions(new UiAdminApiEndpoint()));
        extServer.start();
        try {
            HttpRequest extReq = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/__admin/ui/version"))
                    .header("X-Forwarded-Host", "localhost:" + extServer.port())
                    .header("X-Forwarded-Proto", "http")
                    .GET()
                    .build();
            HttpResponse<String> extResp = client.send(extReq, HttpResponse.BodyHandlers.ofString());
            assertThat(extResp.statusCode()).isEqualTo(200);
            assertThat(extResp.body())
                    .contains("\"commit\"")
                    .contains("\"buildTimestamp\"")
                    .contains("\"extensions\"")
                    .contains("wiremock-extension-ui");
            assertThat(extResp.headers()
                            .firstValue("Access-Control-Allow-Origin")
                            .orElse(""))
                    .contains("*");
        } finally {
            extServer.stop();
        }
    }

    @Test
    @DisplayName("Outputs complete local URI with target url and proxy mode pre-built")
    void shouldGenerateUiUrlWithPrebuiltTargetAndProxyStrategy() {
        String urlWithParams = proxy.getLocalUiUrl();
        assertThat(urlWithParams).startsWith("http://localhost:" + proxy.getLocalPort() + "/__admin/ui/?wiremock=");
        assertThat(urlWithParams).contains("&strategy=proxy");
        assertThat(urlWithParams)
                .contains(java.net.URLEncoder.encode(defaultWireMock.baseUrl(), StandardCharsets.UTF_8));

        String rawUrl = proxy.getLocalUiUrl(false);
        assertThat(rawUrl).isEqualTo("http://localhost:" + proxy.getLocalPort() + "/__admin/ui/");
    }

    @Test
    @DisplayName(
            "Proxies /__admin/ui/api/requests upstream and preserves X-Forwarded-For while stripping routing headers")
    void shouldProxyUiApiRequestsAndPreserveXForwardedFor() throws Exception {
        WireMockServer uiEnabledServer =
                new WireMockServer(WireMockConfiguration.options().dynamicPort().extensions(new UiAdminApiEndpoint()));
        uiEnabledServer.start();
        try {
            uiEnabledServer.stubFor(get(urlEqualTo("/api/proxied")).willReturn(ok("proxied-ok")));

            // 1. Send traffic through proxy routed via X-Forwarded-Host/Proto/Prefix while passing X-Forwarded-For
            HttpResponse<String> trafficResp = client.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/api/proxied"))
                            .header("X-Forwarded-For", "203.0.113.55")
                            .header("X-Forwarded-Host", "localhost:" + uiEnabledServer.port())
                            .header("X-Forwarded-Proto", "http")
                            .header("X-Forwarded-Prefix", "")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(trafficResp.statusCode()).isEqualTo(200);
            assertThat(trafficResp.body()).isEqualTo("proxied-ok");

            uiEnabledServer.verify(getRequestedFor(urlEqualTo("/api/proxied"))
                    .withHeader("X-Forwarded-For", equalTo("203.0.113.55"))
                    .withoutHeader("X-Forwarded-Host")
                    .withoutHeader("X-Forwarded-Proto")
                    .withoutHeader("X-Forwarded-Prefix"));

            // 2. Query /__admin/ui/api/requests via proxy (must NOT be intercepted as a static UI asset)
            HttpResponse<String> apiResp = client.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + proxy.getLocalPort() + "/__admin/ui/api/requests"))
                            .header("X-Forwarded-Host", "localhost:" + uiEnabledServer.port())
                            .header("X-Forwarded-Proto", "http")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(apiResp.statusCode()).isEqualTo(200);
            assertThat(apiResp.body()).contains("\"sourceIp\" : \"203.0.113.55\"");
        } finally {
            uiEnabledServer.stop();
        }
    }

    @Test
    @DisplayName("Exposes sealed ProxyServerState transitions between Running and Stopped")
    void shouldTransitionProxyServerStateCleanly() {
        assertThat(proxy.getServerState()).isInstanceOf(WireMockConsoleProxy.ProxyServerState.Running.class);
        assertThat(proxy.isRunning()).isTrue();
        assertThat(proxy.getLocalPort()).isGreaterThan(0);

        proxy.stop();

        assertThat(proxy.getServerState()).isInstanceOf(WireMockConsoleProxy.ProxyServerState.Stopped.class);
        assertThat(proxy.isRunning()).isFalse();
        assertThat(proxy.getLocalPort()).isZero();
    }
}
