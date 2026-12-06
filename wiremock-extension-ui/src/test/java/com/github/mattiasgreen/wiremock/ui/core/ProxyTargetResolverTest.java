package com.github.mattiasgreen.wiremock.ui.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ProxyTargetResolverTest {

    @Test
    void filtersHopByHopAndForwardedRequestHeaders() {
        assertThat(ProxyTargetResolver.isForwardableRequestHeader(null)).isFalse();
        assertThat(ProxyTargetResolver.isForwardableRequestHeader("Host")).isFalse();
        assertThat(ProxyTargetResolver.isForwardableRequestHeader("Connection")).isFalse();
        assertThat(ProxyTargetResolver.isForwardableRequestHeader("X-Forwarded-Host"))
                .isFalse();
        assertThat(ProxyTargetResolver.isForwardableRequestHeader("X-Correlation-Id"))
                .isTrue();
        assertThat(ProxyTargetResolver.isForwardableRequestHeader("Content-Type"))
                .isTrue();
    }

    @Test
    void filtersHopByHopResponseHeadersOnly() {
        assertThat(ProxyTargetResolver.isForwardableResponseHeader(null)).isFalse();
        assertThat(ProxyTargetResolver.isForwardableResponseHeader("Transfer-Encoding"))
                .isFalse();
        assertThat(ProxyTargetResolver.isForwardableResponseHeader("X-Forwarded-For"))
                .isTrue();
        assertThat(ProxyTargetResolver.isForwardableResponseHeader("Content-Type"))
                .isTrue();
    }

    @Test
    void normalizesTargetUrls() {
        assertThat(ProxyTargetResolver.normalizeUrl("localhost:8080///")).isEqualTo("http://localhost:8080");
        assertThat(ProxyTargetResolver.normalizeUrl("  https://staging.corp:8443/  "))
                .isEqualTo("https://staging.corp:8443");
        assertThat(ProxyTargetResolver.normalizeUrl("http://example.com")).isEqualTo("http://example.com");
        assertThat(ProxyTargetResolver.normalizeUrl(null)).isEqualTo("http://");
    }

    @Test
    void resolvesTargetBaseFromForwardedHeaders() {
        assertThat(ProxyTargetResolver.resolveTargetBase(null, null, null, "http://localhost:8080"))
                .isEqualTo("http://localhost:8080");
        assertThat(ProxyTargetResolver.resolveTargetBase("   ", "https", "/p", "http://localhost:8080"))
                .isEqualTo("http://localhost:8080");
        assertThat(ProxyTargetResolver.resolveTargetBase(
                        "staging.corp:8443/", "HTTPS", "env/wiremock///", "http://localhost:8080"))
                .isEqualTo("https://staging.corp:8443/env/wiremock");
        assertThat(ProxyTargetResolver.resolveTargetBase("http://remote:9090/", " ", "/api/", "http://localhost:8080"))
                .isEqualTo("http://remote:9090/api");
        assertThat(ProxyTargetResolver.resolveTargetBase(
                        "https://secure.local", "https", null, "http://localhost:8080"))
                .isEqualTo("https://secure.local");
    }

    @Test
    void sanitizesErrorMessages() {
        assertThat(ProxyTargetResolver.sanitizeErrorMessage(null)).isEqualTo("Unknown error");
        assertThat(ProxyTargetResolver.sanitizeErrorMessage("line1\r\nline2")).isEqualTo("line1  line2");
    }
}
