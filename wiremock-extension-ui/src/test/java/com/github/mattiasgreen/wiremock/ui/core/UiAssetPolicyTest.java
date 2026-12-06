package com.github.mattiasgreen.wiremock.ui.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class UiAssetPolicyTest {

    @Test
    void rejectsNullAndTraversalPaths() {
        assertThat(UiAssetPolicy.isSafeResourcePath(null)).isFalse();
        assertThat(UiAssetPolicy.isSafeResourcePath("/ui/../secret")).isFalse();
        assertThat(UiAssetPolicy.isSafeResourcePath("..")).isFalse();
        assertThat(UiAssetPolicy.isSafeResourcePath("/ui/index.html")).isTrue();
        assertThat(UiAssetPolicy.isSafeResourcePath("/ui/modules/core/state.js"))
                .isTrue();
    }

    @Test
    void convertsToRelativePath() {
        assertThat(UiAssetPolicy.toRelativePath(null)).isEmpty();
        assertThat(UiAssetPolicy.toRelativePath("/ui/app.js")).isEqualTo("ui/app.js");
        assertThat(UiAssetPolicy.toRelativePath("ui/app.js")).isEqualTo("ui/app.js");
    }

    @Test
    void requiresCspOnlyForHtml() {
        assertThat(UiAssetPolicy.requiresCsp("/ui/index.html")).isTrue();
        assertThat(UiAssetPolicy.requiresCsp("/ui/app.js")).isFalse();
        assertThat(UiAssetPolicy.requiresCsp(null)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/", "/ui", "/ui/", "/__admin/ui"})
    void identifiesRootRedirectPaths(String path) {
        assertThat(UiAssetPolicy.isRootRedirectPath(path)).isTrue();
    }

    @Test
    void rejectsNonRootRedirectPathsAndHandlesNull() {
        assertThat(UiAssetPolicy.isRootRedirectPath(null)).isTrue();
        assertThat(UiAssetPolicy.isRootRedirectPath("/__admin/ui/")).isFalse();
        assertThat(UiAssetPolicy.isRootRedirectPath("/__admin/mappings")).isFalse();
    }

    @Test
    void normalizesAssetSubPath() {
        assertThat(UiAssetPolicy.normalizeAssetSubPath(null)).isEqualTo("/index.html");
        assertThat(UiAssetPolicy.normalizeAssetSubPath("")).isEqualTo("/index.html");
        assertThat(UiAssetPolicy.normalizeAssetSubPath("/")).isEqualTo("/index.html");
        assertThat(UiAssetPolicy.normalizeAssetSubPath("/app.js")).isEqualTo("/app.js");
    }

    @ParameterizedTest
    @CsvSource({
        "/ui/index.html, text/html; charset=utf-8",
        "/ui/app.js, application/javascript; charset=utf-8",
        "/ui/mod.mjs, application/javascript; charset=utf-8",
        "/ui/style.css, text/css; charset=utf-8",
        "/ui/data.json, application/json; charset=utf-8",
        "/ui/logo.svg, image/svg+xml",
        "/ui/icon.png, image/png",
        "/ui/demo.gif, image/gif",
        "/ui/favicon.ico, image/x-icon",
        "/ui/README.txt, text/plain; charset=utf-8",
        "/ui/noext, text/plain; charset=utf-8"
    })
    void resolvesContentTypes(String path, String expected) {
        assertThat(UiAssetPolicy.resolveContentType(path)).isEqualTo(expected);
    }

    @Test
    void resolvesNullPathToPlainText() {
        assertThat(UiAssetPolicy.resolveContentType(null)).isEqualTo("text/plain; charset=utf-8");
    }
}
