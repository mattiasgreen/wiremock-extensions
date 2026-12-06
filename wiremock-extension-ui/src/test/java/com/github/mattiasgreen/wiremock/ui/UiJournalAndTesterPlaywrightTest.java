package com.github.mattiasgreen.wiremock.ui;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * E2E Playwright tests for HTTP Request Tester, presets/history, Request Journal filtering,
 * lazy progressive rendering, resolution pills, and deep-linking.
 */
public class UiJournalAndTesterPlaywrightTest extends AbstractUiPlaywrightTest {

    @Test
    @DisplayName("Scenario 3: HTTP Request Tester execution with dual view, permanent headers, and history")
    void testHttpRequestTesterExecution() {
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#tester");

        page.waitForSelector("#tab-tester.active");

        Locator responseHeaders = page.locator("#tester-response-headers");
        assertThat(responseHeaders.isVisible()).isTrue();

        page.locator("#tester-url").fill("/api/v1/users");
        page.locator("#btn-tester-send").click();

        page.waitForSelector("#tester-response-status:has-text('200')");
        Locator statusEl = page.locator("#tester-response-status");
        assertThat(statusEl.textContent()).contains("200");

        Locator bodyEl = page.locator("#tester-response-body");
        assertThat(bodyEl.textContent()).contains("Alice");
        assertThat(bodyEl.locator(".json-key").count())
                .as("Response body JSON keys")
                .isGreaterThan(0);
        assertThat(bodyEl.locator(".json-string").count())
                .as("Response body JSON strings")
                .isGreaterThan(0);
        assertThat(bodyEl.locator(".json-number").count())
                .as("Response body JSON numbers")
                .isGreaterThan(0);
        assertThat(bodyEl.locator(".json-punct").count())
                .as("Response body JSON punctuation")
                .isGreaterThan(0);

        Locator sizeEl = page.locator("#tester-response-size");
        assertThat(sizeEl.textContent()).contains("B");

        assertThat(responseHeaders.textContent().toLowerCase()).contains("content-type");

        page.locator("#btn-tester-tab-request").click();
        assertThat(page.locator("#tester-sent-url").textContent()).isEqualTo("/api/v1/users");
        assertThat(page.locator("#tester-sent-method").textContent()).isEqualTo("GET");

        page.locator("#btn-tester-tab-both").click();
        assertThat(page.locator("#tester-view-response").isVisible()).isTrue();
        assertThat(page.locator("#tester-view-request").isVisible()).isTrue();

        Locator historyItems = page.locator(".history-item");
        assertThat(historyItems.count()).isGreaterThanOrEqualTo(1);
        Locator firstHistoryItem = historyItems.first();
        assertThat(firstHistoryItem.textContent()).contains("GET");
        assertThat(firstHistoryItem.textContent()).contains("200");
        assertThat(firstHistoryItem.textContent()).contains("/api/v1/users");

        page.locator("#btn-tester-tab-response").click();

        assertThat(pageErrors).isEmpty();
    }

    @Test
    @DisplayName("Scenario 8: Tester header presets, auto Content-Type, and history restore/clear")
    void testTesterPresetsAndHistoryRestore() {
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#tester");
        page.waitForSelector("#tab-tester.active");

        page.locator("#btn-preset-json").click();
        assertThat(page.locator("#tester-headers").inputValue()).contains("Content-Type: application/json");

        page.locator("#btn-preset-bearer").click();
        assertThat(page.locator("#tester-headers").inputValue()).contains("Authorization: Bearer <token>");

        // Edit and Prettify JSON inside Document Workspace
        page.locator("#btn-tester-edit-workspace").click();
        waitForStubEditorOpen();
        if (page.locator("#workspace-editor-pane").isHidden()) {
            page.locator("#btn-workspace-edit-root").click();
            page.waitForSelector("#workspace-editor-pane:not(.hidden)");
        }
        setCodeEditorContent("{\"name\":\"TestItem\",\"count\":5}");
        page.locator("#btn-workspace-format").click();
        assertThat(getCodeEditorContent()).contains("  \"name\": \"TestItem\"");
        saveStubWorkspaceAndWaitClosed();
        assertThat(page.locator("#tester-request-viewer").textContent()).contains("TestItem");

        // Verify on-click share link builds shareable deep link
        page.locator("#tester-method").selectOption("POST");
        page.locator("#tester-url").fill("/api/v1/orders");
        setTesterRequestBodyViaWorkspace("{\"item\": \"Widget\"}");
        page.locator("#btn-tester-share-link").click();
        String shareUrl = (String) page.evaluate("() => navigator.clipboard.readText()");
        assertThat(shareUrl).contains("#tester?");
        assertThat(shareUrl).contains("m=POST");

        page.locator("#btn-tester-send").click();

        page.waitForSelector("#tester-response-status:has-text('201')");

        page.locator("#btn-tester-reset-form").click();
        assertThat(page.locator("#tester-method").inputValue()).isEqualTo("GET");
        assertThat(page.locator("#tester-url").inputValue()).isEqualTo("/api/v1/users");
        assertThat(page.locator("#tester-headers").inputValue()).isEmpty();

        page.locator(".history-item:has-text('POST')").first().click();
        assertThat(page.locator("#tester-method").inputValue()).isEqualTo("POST");
        assertThat(page.locator("#tester-url").inputValue()).isEqualTo("/api/v1/orders");
        assertThat(page.locator("#tester-response-status").textContent()).contains("201");

        Locator historyPanel = page.locator("#tester-history-panel");
        assertThat(historyPanel.getAttribute("class")).doesNotContain("collapsed");

        page.locator("#btn-toggle-tester-history").click();
        assertThat(historyPanel.getAttribute("class")).contains("collapsed");
        assertThat(page.locator("#tester-history-collapsed-bar").isVisible()).isTrue();

        page.locator("#btn-expand-tester-history").click();
        assertThat(historyPanel.getAttribute("class")).doesNotContain("collapsed");

        page.locator("#btn-tester-clear-history").click();
        acceptConfirmModal();
        assertThat(page.locator(".history-item").count()).isEqualTo(0);

        assertThat(pageErrors).isEmpty();
    }

    @Test
    @DisplayName("Scenario 5: Request journal filtering and inline accordion details")
    void testRequestJournalFilteringAndAccordion() {
        page.navigate(wireMockServer.baseUrl() + "/api/v1/users");
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#journal");

        page.waitForSelector("#journal-list tr");
        Locator rows = page.locator("#journal-list tr.journal-row");
        assertThat(rows.count()).isGreaterThanOrEqualTo(1);

        rows.first().click();

        Locator detailRow = page.locator("tr.journal-detail-row");
        assertThat(detailRow.count()).isEqualTo(1);
        assertThat(detailRow.isVisible()).isTrue();

        page.locator("#journal-search").fill("users");
        page.waitForResponse(r -> r.url().contains("/__admin/ui/api/requests"), () -> page.locator("#journal-search")
                .press("Enter"));
        page.waitForFunction("() => document.querySelectorAll('#journal-list tr.journal-row').length >= 1");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isGreaterThanOrEqualTo(1);

        page.locator("#journal-search").fill("nonexistent-endpoint-xyz");
        page.waitForResponse(r -> r.url().contains("/__admin/ui/api/requests"), () -> page.locator("#journal-search")
                .press("Enter"));
        page.waitForFunction("() => document.querySelectorAll('#journal-list tr.journal-row').length === 0");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isEqualTo(0);

        page.locator("#journal-search").fill("users AND 200");
        page.waitForResponse(r -> r.url().contains("/__admin/ui/api/requests"), () -> page.locator("#journal-search")
                .press("Enter"));
        page.waitForFunction("() => document.querySelectorAll('#journal-list tr.journal-row').length >= 1");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isGreaterThanOrEqualTo(1);

        page.locator("#journal-search").fill("users AND 500");
        page.waitForResponse(r -> r.url().contains("/__admin/ui/api/requests"), () -> page.locator("#journal-search")
                .press("Enter"));
        page.waitForFunction("() => document.querySelectorAll('#journal-list tr.journal-row').length === 0");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isEqualTo(0);

        page.locator("#journal-search").fill("users OR nonexistent");
        page.waitForResponse(r -> r.url().contains("/__admin/ui/api/requests"), () -> page.locator("#journal-search")
                .press("Enter"));
        page.waitForFunction("() => document.querySelectorAll('#journal-list tr.journal-row').length >= 1");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isGreaterThanOrEqualTo(1);

        page.locator("#journal-search").fill("");
        page.waitForResponse(r -> r.url().contains("/__admin/ui/api/requests"), () -> page.locator("#journal-search")
                .press("Enter"));
        page.waitForFunction("() => document.querySelectorAll('#journal-list tr.journal-row').length >= 1");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isGreaterThanOrEqualTo(1);

        assertThat(pageErrors).isEmpty();
    }

    @Test
    @DisplayName("Scenario 6: Deep linking direct navigation with query params")
    void testDeepLinkingDirectNavigation() {
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#tester?m=POST&p=%2Fcustom%2Fdeep-link");

        page.waitForSelector("#tab-tester.active");

        assertThat(page.locator("#tester-method").inputValue()).isEqualTo("POST");
        assertThat(page.locator("#tester-url").inputValue()).isEqualTo("/custom/deep-link");

        assertThat(pageErrors).isEmpty();
    }

    @Test
    @DisplayName("Should display contextual pre-fill banner in tester and dismissible filter chip in journal")
    void testContextualTesterAndJournalWorkflow() {
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#stubs");
        page.waitForSelector(".stub-card:has-text('/api/v1/users')");

        page.locator(".stub-card:has-text('/api/v1/users')").first().click();
        page.locator("#btn-test-stub").click();

        page.waitForSelector("#tab-tester.active");
        Locator testerBanner = page.locator("#tester-context-banner");
        assertThat(testerBanner.isVisible()).isTrue();
        assertThat(page.locator("#tester-context-title").textContent()).contains("/api/v1/users");
        assertThat(page.locator("#tester-method").inputValue()).isEqualTo("GET");
        assertThat(page.locator("#tester-url").inputValue()).isEqualTo("/api/v1/users");

        page.locator("#btn-tester-clear-context").click();
        assertThat(testerBanner.isVisible()).isFalse();

        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#stubs");
        page.waitForSelector(".stub-card:has-text('/api/v1/users')");
        page.locator(".stub-card:has-text('/api/v1/users')").first().click();
        page.locator("#btn-view-stub-in-journal").click();

        page.waitForSelector("#tab-journal.active");
        Locator journalBanner = page.locator("#journal-context-banner");
        assertThat(journalBanner.isVisible()).isTrue();
        assertThat(page.locator("#journal-filter-chip-text").textContent()).contains("/api/v1/users");

        page.locator("#btn-journal-clear-stub-filter").click();
        assertThat(journalBanner.isVisible()).isFalse();
        assertThat(page.locator("#journal-search").inputValue()).isEmpty();

        assertThat(pageErrors).isEmpty();
    }

    @Test
    @DisplayName("Verify Request Journal displays Resolution column with STUBBED, PROXIED, and UNMATCHED pills")
    void testJournalResolutionPills() throws Exception {
        WireMockServer upstreamServer =
                new WireMockServer(WireMockConfiguration.options().dynamicPort());
        upstreamServer.start();
        try {
            wireMockServer.resetRequests();

            upstreamServer.stubFor(get(urlEqualTo("/api/v1/remote-service"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"source\":\"upstream\"}")));
            wireMockServer.stubFor(get(urlEqualTo("/api/v1/remote-service"))
                    .willReturn(aResponse().proxiedFrom(upstreamServer.baseUrl())));

            HttpClient client = HttpClient.newHttpClient();
            client.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(wireMockServer.baseUrl() + "/api/v1/users"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.discarding());
            client.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(wireMockServer.baseUrl() + "/api/v1/remote-service"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.discarding());
            client.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(wireMockServer.baseUrl() + "/api/v1/nonexistent-404-endpoint"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.discarding());

            page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#journal");
            page.waitForSelector("#tab-journal.active");

            assertThat(page.locator("#journal-table thead").textContent()).contains("Resolution");
            assertThat(page.locator("#journal-table thead").textContent()).doesNotContain("Matched");

            page.waitForSelector("#journal-list tr.journal-row:has-text('/api/v1/users')");
            page.waitForSelector("#journal-list tr.journal-row:has-text('/api/v1/remote-service')");
            page.waitForSelector("#journal-list tr.journal-row:has-text('/api/v1/nonexistent-404-endpoint')");

            Locator stubbedRow = page.locator("#journal-list tr.journal-row:has-text('/api/v1/users')")
                    .first();
            assertThat(stubbedRow.locator(".pill-stubbed").textContent()).contains("STUB");

            Locator proxiedRow = page.locator("#journal-list tr.journal-row:has-text('/api/v1/remote-service')")
                    .first();
            assertThat(proxiedRow.locator(".pill-proxied").textContent()).contains("PROXIED");

            Locator unmatchedRow = page.locator(
                            "#journal-list tr.journal-row:has-text('/api/v1/nonexistent-404-endpoint')")
                    .first();
            assertThat(unmatchedRow.locator(".pill-unmatched").textContent()).contains("UNMATCHED");

            proxiedRow.click();
            page.waitForSelector("tr.journal-detail-row");
            assertThat(page.locator("tr.journal-detail-row").textContent()).contains(upstreamServer.baseUrl());

            page.locator("#journal-search").fill("proxied");
            assertThat(page.locator("#journal-list tr.journal-row:not(.journal-detail-row)")
                            .count())
                    .isEqualTo(1);
            assertThat(page.locator("#journal-list").textContent()).contains("/api/v1/remote-service");

            page.locator("#journal-search").fill("stubbed");
            assertThat(page.locator("#journal-list tr.journal-row:not(.journal-detail-row)")
                            .count())
                    .isEqualTo(1);
            assertThat(page.locator("#journal-list").textContent()).contains("/api/v1/users");

            assertThat(pageErrors).isEmpty();
        } finally {
            if (upstreamServer.isRunning()) {
                upstreamServer.stop();
            }
            resetDefaultStubs();
        }
    }

    @Test
    @DisplayName(
            "Scenario 28: Request Journal lazy progressive rendering, custom limit input, and server-side unmatched filter")
    void testRequestJournalPaginationAndUnmatchedFilter() throws Exception {
        wireMockServer.resetRequests();

        HttpClient client = HttpClient.newHttpClient();
        for (int i = 0; i < 55; i++) {
            client.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(wireMockServer.baseUrl() + "/api/v1/users"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.discarding());
        }
        client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(wireMockServer.baseUrl() + "/missing-resource-alpha"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.discarding());
        client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(wireMockServer.baseUrl() + "/missing-resource-beta"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.discarding());

        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/");
        page.waitForSelector("#stub-list");

        openJournalTab();

        page.waitForSelector("#journal-filtered-count:has-text('Showing 50 of 57')");
        assertThat(page.locator("#journal-filtered-count").textContent()).contains("Showing 50 of 57");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isEqualTo(50);

        page.evaluate(
                "() => { const c = document.querySelector('#tab-journal .table-container'); if (c) { c.scrollTop ="
                        + " c.scrollHeight; c.dispatchEvent(new Event('scroll')); } }");
        page.waitForSelector("#journal-filtered-count:has-text('Showing 57 of 57')");
        assertThat(page.locator("#journal-filtered-count").textContent()).contains("Showing 57 of 57");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isEqualTo(57);

        page.locator("#journal-limit-input").fill("15");
        page.locator("#journal-limit-input").press("Enter");
        page.waitForSelector("#journal-filtered-count:has-text('Showing 15 of 15')");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isEqualTo(15);

        page.locator("#filter-unmatched-only").check();
        page.waitForSelector("#journal-filtered-count:has-text('Showing 2 of 2')");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isEqualTo(2);
        assertThat(page.locator("#journal-list").textContent()).contains("missing-resource-alpha");
        assertThat(page.locator("#journal-list").textContent()).contains("missing-resource-beta");

        page.locator("#journal-search").fill("alpha");
        page.waitForSelector("#journal-filtered-count:has-text('Showing 1 of 1')");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isEqualTo(1);
        assertThat(page.locator("#journal-list").textContent()).contains("missing-resource-alpha");

        page.locator("#journal-search").fill("");
        page.locator("#filter-unmatched-only").uncheck();
        page.locator("#journal-limit-input").fill("100");
        page.locator("#journal-limit-input").press("Enter");
        page.waitForSelector("#journal-list tr.journal-row:has-text('/api/v1/users')");
        page.waitForSelector("#journal-filtered-count:has-text('Showing 50 of 57')");
        assertThat(page.locator("#journal-list tr.journal-row").count()).isEqualTo(50);

        assertThat(pageErrors).isEmpty();
    }

    @Test
    @DisplayName(
            "Scenario 30: Journal 4-verdict taxonomy (PROXIED, STUB, UNMATCHED), Copy Java stubFor(), and Create Stub from Unmatched Request")
    void testJournalVerdictTaxonomyAndTriageWorkflow() {
        expectErrorMatching("/api/v1/missing-endpoint");
        // Spin up a simulated upstream ERP server so proxyBaseUrl requests succeed
        WireMockServer upstreamErp =
                new WireMockServer(WireMockConfiguration.options().dynamicPort());
        upstreamErp.start();
        try {
            upstreamErp.stubFor(get(urlEqualTo("/api/v1/erp/invoices"))
                    .willReturn(okJson("{\"invoices\":[{\"id\":\"INV-100\",\"amount\":2500}]}")));

            wireMockServer.stubFor(any(urlMatching("/api/v1/erp/.*"))
                    .withName("Live Service Proxy (ERP System)")
                    .atPriority(10)
                    .withMetadata(Map.of("project", "ERP System", "mode", "proxy"))
                    .willReturn(aResponse().proxiedFrom(upstreamErp.baseUrl())));

            // 1. Verify Copy Java on Stub Detail
            page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#stubs");
            page.waitForSelector(".stub-card");
            page.locator(".stub-card", new Page.LocatorOptions().setHasText("/api/v1/users"))
                    .click();
            openStubCopyMenu();
            page.locator("#btn-copy-java").click();
            String javaSnippet = (String) page.evaluate("() => navigator.clipboard.readText()");
            assertThat(javaSnippet).contains("stubFor(get(urlEqualTo(\"/api/v1/users\"))");
            assertThat(javaSnippet).contains(".willReturn(aResponse()");

            // 2. Dispatch 3 requests: STUB (/api/v1/users), PROXIED (/api/v1/erp/invoices), UNMATCHED
            // (/api/v1/missing-endpoint)
            page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#tester");
            page.locator("#tester-method").selectOption("GET");
            page.locator("#tester-url").fill("/api/v1/users");
            page.locator("#btn-tester-send").click();
            page.waitForSelector("#tester-response-status:has-text('200')");

            page.locator("#tester-url").fill("/api/v1/erp/invoices");
            page.locator("#btn-tester-send").click();
            page.waitForSelector("#tester-response-status:has-text('200')");
            assertThat(page.locator("#tester-response-body").textContent()).contains("INV-100");

            page.locator("#tester-url").fill("/api/v1/missing-endpoint");
            page.locator("#btn-tester-send").click();
            page.waitForSelector("#tester-response-status:has-text('404')");

            // 3. Inspect Journal Verdicts
            openJournalTab();

            assertThat(page.locator("#journal-list tr[data-verdict='unmatched']")
                            .first()
                            .textContent())
                    .contains("UNMATCHED");
            assertThat(page.locator("#journal-list tr[data-verdict='proxied']")
                            .first()
                            .textContent())
                    .contains("PROXIED");
            assertThat(page.locator("#journal-list tr[data-verdict='stub']")
                            .first()
                            .textContent())
                    .contains("STUB");

            // 4. Filter by 🌐 Proxied verdict pill
            page.locator("#btn-journal-verdict-proxied").click();
            assertThat(page.locator("#journal-list tr[data-testid='journal-row']")
                            .count())
                    .isEqualTo(1);
            assertThat(page.locator("#journal-list tr[data-testid='journal-row']")
                            .first()
                            .textContent())
                    .contains("/api/v1/erp/invoices");

            // 5. Filter by ⚠️ Unmatched verdict pill and expand row
            page.locator("#btn-journal-verdict-unmatched").click();
            page.waitForSelector("#journal-list tr[data-verdict='unmatched']");
            Locator unmatchedRow =
                    page.locator("#journal-list tr[data-verdict='unmatched']").first();
            assertThat(unmatchedRow.textContent()).contains("/api/v1/missing-endpoint");
            unmatchedRow.click();
            page.waitForSelector("tr[data-testid='journal-detail-row']");

            // Ensure Snapshot Stub is NOT offered on an unmatched 404 request, and Create Stub IS offered
            assertThat(page.locator("tr[data-testid='journal-detail-row'] .btn-snapshot-req")
                            .count())
                    .isEqualTo(0);
            Locator createStubBtn =
                    page.locator("tr[data-testid='journal-detail-row'] [data-testid='btn-create-stub-from-req']");
            assertThat(createStubBtn.isVisible()).isTrue();

            // Click Create Stub from Request -> verify Document Workspace opens pre-filled
            createStubBtn.click();
            waitForStubEditorOpen();
            assertThat(page.locator("#workspace-title").textContent()).contains("Create Stub from Journal Request");
            assertThat(page.locator("#workspace-viewer-pane").innerText()).contains("/api/v1/missing-endpoint");
            assertThat(page.locator("#workspace-viewer-pane").innerText()).contains("200");
            page.locator("#btn-close-workspace").click();
            page.waitForSelector(
                    "#modal-document-workspace",
                    new com.microsoft.playwright.Page.WaitForSelectorOptions()
                            .setState(com.microsoft.playwright.options.WaitForSelectorState.HIDDEN));
        } finally {
            upstreamErp.stop();
        }
    }

    @Test
    @DisplayName("Scenario 11: Request Journal datetime filtering and 1-click snapshot of filtered proxied requests")
    void testJournalTimeRangeAndFilteredStubSnapshot() throws Exception {
        WireMockServer upstreamOrders =
                new WireMockServer(WireMockConfiguration.options().dynamicPort());
        upstreamOrders.start();

        try {
            upstreamOrders.stubFor(get(urlEqualTo("/api/v1/orders/101"))
                    .willReturn(aResponse().withStatus(200).withBody("{\"orderId\":101,\"status\":\"NEW\"}")));
            upstreamOrders.stubFor(get(urlEqualTo("/api/v1/orders/102"))
                    .willReturn(aResponse().withStatus(200).withBody("{\"orderId\":102,\"status\":\"SHIPPED\"}")));

            wireMockServer.stubFor(get(urlMatching("/api/v1/orders/.*"))
                    .willReturn(aResponse().proxiedFrom(upstreamOrders.baseUrl())));

            // Execute proxied traffic
            HttpClient httpClient = HttpClient.newHttpClient();
            httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(wireMockServer.baseUrl() + "/api/v1/orders/101"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(wireMockServer.baseUrl() + "/api/v1/orders/102"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#journal");
            page.waitForSelector("#journal-table");

            // Verify time range selector exists
            Locator timeRangeSelect = page.locator("#journal-time-range");
            assertThat(timeRangeSelect.isVisible()).isTrue();
            assertThat(timeRangeSelect.inputValue()).isEqualTo("all");

            // Verify snapshot button exists
            Locator snapshotBtn = page.locator("#btn-journal-snapshot-filtered");
            assertThat(snapshotBtn.isVisible()).isTrue();

            // Filter journal by "101"
            page.locator("#journal-search").fill("101");
            page.locator("#journal-search").press("Enter");

            page.waitForSelector("#journal-list tr[data-testid='journal-row']");
            assertThat(page.locator("#journal-list tr[data-testid='journal-row']")
                            .count())
                    .isEqualTo(1);
            assertThat(page.locator("#journal-proxied-count").textContent()).isEqualTo("1");
            assertThat(snapshotBtn.isEnabled()).isTrue();

            // Click snapshot button
            snapshotBtn.click();
            page.waitForSelector("#btn-journal-snapshot-filtered:has-text('Snapshotted')");

            // Verify parked priority-100 snapshot stub in WireMock mappings
            assertThat(wireMockServer.listAllStubMappings().getMappings().stream()
                            .anyMatch(s -> StubLifecycleService.isParked(s)
                                    && "/api/v1/orders/101"
                                            .equals(s.getRequest().getUrl())))
                    .isTrue();

        } finally {
            upstreamOrders.stop();
        }
    }

    @Test
    @DisplayName(
            "Scenario 12: Tester persistent corporate headers in browser localStorage, visual chips, macro expansion, and precedence")
    void testTesterPersistentLocalHeaders() {
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#tester");
        page.waitForSelector("#tab-tester.active");

        // Verify local headers container is visible
        Locator container = page.locator("#tester-local-headers-container");
        assertThat(container.isVisible()).isTrue();

        // Initially 2 default corporate headers configured
        Locator countEl = page.locator("#tester-local-headers-count");
        assertThat(countEl.textContent().trim()).isEqualTo("2");

        // Open Manage Local Headers -> opens merged #modal-settings on headers tab
        page.locator("#btn-manage-local-headers").click();
        page.waitForSelector("#modal-settings:not(.hidden)");
        page.waitForSelector("#settings-panel-headers:not(.hidden)");

        // Table body
        Locator tbody = page.locator("#local-headers-tbody");
        Locator rows = tbody.locator(".local-header-row");
        // Ensure we have at least 3 rows
        while (rows.count() < 3) {
            page.locator("#btn-add-local-header-row").click();
        }

        // Fill row 0: X-Tenant-Id: corp-dev-tenant
        rows.nth(0).locator(".header-row-name").fill("X-Tenant-Id");
        rows.nth(0).locator(".header-row-value").fill("corp-dev-tenant");

        // Fill row 1: X-Correlation-Id: {{uuid}}
        rows.nth(1).locator(".header-row-name").fill("X-Correlation-Id");
        rows.nth(1).locator(".header-row-value").fill("{{uuid}}");

        // Fill row 2: X-User-Role: Developer
        rows.nth(2).locator(".header-row-name").fill("X-User-Role");
        rows.nth(2).locator(".header-row-value").fill("Developer");

        // Save
        page.locator("#btn-save-local-headers").click();
        page.waitForFunction(
                "() => document.getElementById('modal-settings') && document.getElementById('modal-settings').classList.contains('hidden')");

        // Verify count and chips
        assertThat(countEl.textContent().trim()).isEqualTo("3");
        Locator chips = page.locator("#tester-local-headers-chips .local-header-chip");
        assertThat(chips.count()).isEqualTo(3);
        assertThat(page.locator("#tester-local-headers-chips").textContent()).contains("X-Tenant-Id");
        assertThat(page.locator("#tester-local-headers-chips").textContent()).contains("corp-dev-tenant");
        assertThat(page.locator("#tester-local-headers-chips").textContent()).contains("X-Correlation-Id");
        assertThat(page.locator("#tester-local-headers-chips").textContent()).contains("{{uuid}}");
        assertThat(page.locator("#tester-local-headers-chips").textContent()).contains("X-User-Role");

        // Send request
        page.locator("#tester-url").fill("/api/v1/users");
        page.locator("#btn-tester-send").click();
        page.waitForSelector("#tester-response-status:has-text('200')");

        // Inspect Sent Request pane
        page.locator("#btn-tester-tab-request").click();
        Locator sentHeaders = page.locator("#tester-sent-headers");
        assertThat(sentHeaders.textContent()).contains("X-Tenant-Id: corp-dev-tenant");
        assertThat(sentHeaders.textContent()).contains("X-User-Role: Developer");
        // Verify {{uuid}} was resolved to a valid UUID
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("X-Correlation-Id:\\s+([0-9a-fA-F-]+)")
                .matcher(sentHeaders.textContent());
        assertThat(m.find()).as("Resolved UUID in sent headers").isTrue();
        assertThat(m.group(1)).matches("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

        // Now test override: type into textarea #tester-headers: "X-Tenant-Id: overridden-tenant"
        page.locator("#tester-headers").fill("X-Tenant-Id: overridden-tenant");
        // Chip should now show overridden state
        Locator tenantChip = page.locator(".local-header-chip[data-header-name='X-Tenant-Id']");
        assertThat(tenantChip.getAttribute("class")).contains("overridden");
        assertThat(tenantChip.textContent()).contains("(overridden)");

        // Send request again with override
        page.locator("#btn-tester-send").click();
        page.waitForSelector("#tester-response-status:has-text('200')");
        assertThat(page.locator("#tester-sent-headers").textContent()).contains("X-Tenant-Id: overridden-tenant");
        assertThat(page.locator("#tester-sent-headers").textContent()).doesNotContain("X-Tenant-Id: corp-dev-tenant");

        // Test toggle persistent headers off
        page.locator("#tester-local-headers-toggle").uncheck();
        assertThat(page.locator("#tester-local-headers-chips").textContent()).contains("Persistent headers paused");

        // Clear textarea and send request: no persistent headers should be sent
        page.locator("#tester-headers").fill("");
        page.locator("#btn-tester-send").click();
        page.waitForSelector("#tester-response-status:has-text('200')");
        assertThat(page.locator("#tester-sent-headers").textContent()).doesNotContain("X-User-Role");
        assertThat(page.locator("#tester-sent-headers").textContent()).doesNotContain("X-Tenant-Id");

        // Re-enable toggle
        page.locator("#tester-local-headers-toggle").check();
        assertThat(page.locator("#tester-local-headers-chips .local-header-chip")
                        .count())
                .isEqualTo(3);
    }

    @Test
    @DisplayName(
            "Scenario 30: Nested JSON/XML payload unnesting, Truncated Preview chips, inline expand, and focused Lens modal")
    void testNestedPayloadLensInspectionAndTesterExecution() {
        // Create a stub returning 3-level nested payload: root JSON -> escaped JSON -> escaped SOAP XML
        String innerXml =
                "<soap:Envelope xmlns:soap=\"http://schemas.xmlsoap.org/soap/envelope/\"><soap:Body><account>ACC-7788</account><balance>9400.50</balance></soap:Body></soap:Envelope>";
        String middleJson = com.github.tomakehurst.wiremock.common.Json.write(
                Map.of("coreBankingXml", innerXml, "service", "cbs-mock"));
        String rootJson = com.github.tomakehurst.wiremock.common.Json.write(
                Map.of("transactionId", "TXN-9012", "payload", middleJson));

        wireMockServer.stubFor(get(urlEqualTo("/api/v1/nested-banking"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(rootJson)));

        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#tester");
        page.waitForSelector("#tab-tester.active");

        page.locator("#tester-url").fill("/api/v1/nested-banking");
        page.locator("#btn-tester-send").click();

        page.waitForSelector("#tester-response-status:has-text('200')");

        // Response should render Foldable Polyglot Tree cards, expanded by default
        Locator nestedBlock = page.locator("#tester-response-body .nested-payload-block");
        assertThat(nestedBlock.count()).isGreaterThan(0);
        assertThat(nestedBlock.first().textContent()).contains("JSON");
        assertThat(page.locator("#tester-response-body button[disabled]").count())
                .isEqualTo(0);

        // It is expanded by default
        Locator toggleBtn = nestedBlock.first().locator("> .nested-payload-header > .btn-nested-toggle");
        Locator blockBody = nestedBlock.first().locator("> .nested-payload-body");
        assertThat(blockBody.isVisible()).isTrue();

        // Test collapse toggle
        toggleBtn.click();
        assertThat(blockBody.isHidden()).isTrue();
        assertThat(nestedBlock.first().getAttribute("class")).contains("collapsed");

        // Expand again
        toggleBtn.click();
        assertThat(blockBody.isVisible()).isTrue();

        // Open in Document Workspace from nested block
        Locator openWorkspaceBtn = nestedBlock
                .first()
                .locator("> .nested-payload-header > .nested-payload-actions > .btn-nested-open-workspace");
        openWorkspaceBtn.click();

        waitForStubEditorOpen();
        Locator modal = page.locator("#modal-document-workspace");
        assertThat(modal.isVisible()).isTrue();
        assertThat(page.locator("#workspace-title").textContent()).contains("Tester Response");
        assertThat(page.locator("#workspace-viewer-pane").innerText()).contains("coreBankingXml");
        assertThat(page.locator("#workspace-viewer-pane").innerText()).contains("ACC-7788");
        assertThat(page.locator("#btn-workspace-edit-root").isHidden()).isTrue();

        // Close workspace
        page.locator("#btn-close-workspace").click();
        assertThat(modal.isHidden()).isTrue();
    }

    @Test
    @DisplayName("Should render custom CONSUME, ENQUEUE, DEQUEUE badges and PROXY_ERROR amber verdict pill")
    void testAsyncAndQueueJournalRendering() throws Exception {
        // Setup 1: 502 proxy error with x-async-error
        wireMockServer.stubFor(post(urlEqualTo("/api/v1/async-failed"))
                .willReturn(aResponse()
                        .withStatus(502)
                        .withHeader("X-Async-Error", "Destination queue [orders.dlq] missing on remote broker")
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"ASYNC_PROXY_ERROR\",\"status\":502}")));

        // Setup 2: Casual enqueue route
        wireMockServer.stubFor(post(urlEqualTo("/__casual/queues/billing.q/enqueue"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("X-WireMock-Protocol", "casual")
                        .withHeader("X-Casual-Queue", "billing.q")
                        .withHeader("X-Casual-Operation", "enqueue")
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":\"msg-101\",\"status\":\"ENQUEUED\"}")));

        // Setup 3: Casual dequeue route
        wireMockServer.stubFor(post(urlEqualTo("/__casual/queues/billing.q/dequeue"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("X-WireMock-Protocol", "casual")
                        .withHeader("X-Casual-Queue", "billing.q")
                        .withHeader("X-Casual-Operation", "dequeue")
                        .withHeader("Content-Type", "application/json")
                        .withBody("[{\"id\":\"msg-101\",\"payload\":{\"invoiceId\":\"INV-9\"}}]")));

        // Setup 4: Async Kafka channel route
        wireMockServer.stubFor(post(urlEqualTo("/__async/kafka/orders.events"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("X-Async-Channel", "orders.events")
                        .withHeader("X-Async-Protocol", "kafka")
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"COMMITTED\",\"orderId\":\"ORD-KAFKA-1\"}")));

        // Setup 5: Bridged async route
        wireMockServer.stubFor(post(urlEqualTo("/__async/kafka/payments.bridged"))
                .willReturn(aResponse()
                        .proxiedFrom("http://upstream-broker:9092")
                        .withHeader("X-WireMock-Async-Protocol", "kafka")
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"BRIDGED_OK\"}")));

        // Trigger HTTP calls
        HttpClient client = HttpClient.newHttpClient();
        client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(wireMockServer.baseUrl() + "/api/v1/async-failed"))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"amount\":100}"))
                        .build(),
                HttpResponse.BodyHandlers.discarding());

        client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(wireMockServer.baseUrl() + "/__casual/queues/billing.q/enqueue"))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"invoiceId\":\"INV-9\"}"))
                        .build(),
                HttpResponse.BodyHandlers.discarding());

        client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(wireMockServer.baseUrl() + "/__casual/queues/billing.q/dequeue"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.discarding());

        client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(wireMockServer.baseUrl() + "/__async/kafka/orders.events"))
                        .header("X-Async-Channel", "orders.events")
                        .header("X-Async-Protocol", "kafka")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"orderId\":\"ORD-KAFKA-1\",\"action\":\"CREATE\"}"))
                        .build(),
                HttpResponse.BodyHandlers.discarding());

        client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(wireMockServer.baseUrl() + "/__async/kafka/payments.bridged"))
                        .header("X-WireMock-Async-Protocol", "kafka")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"payment\":\"P-100\"}"))
                        .build(),
                HttpResponse.BodyHandlers.discarding());

        // Navigate to Request Journal in UI
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#journal");
        page.waitForSelector("#journal-table");

        // Verify PROXY_ERROR row
        page.waitForSelector("#journal-list tr.journal-row:has-text('/api/v1/async-failed')");
        Locator errorRow = page.locator("#journal-list tr.journal-row:has-text('/api/v1/async-failed')")
                .first();
        assertThat(errorRow.locator(".pill-proxy-error").textContent()).contains("PROXY_ERROR");

        // Verify ENQUEUE badge and DEQUEUE badge
        Locator enqueueRow = page.locator("#journal-list tr.journal-row:has-text('/__casual/queues/billing.q/enqueue')")
                .first();
        assertThat(enqueueRow.locator(".badge-ENQUEUE").textContent()).isEqualTo("ENQUEUE");

        Locator dequeueRow = page.locator("#journal-list tr.journal-row:has-text('/__casual/queues/billing.q/dequeue')")
                .first();
        assertThat(dequeueRow.locator(".badge-DEQUEUE").textContent()).isEqualTo("DEQUEUE");

        // Click to expand and inspect response body
        dequeueRow.click();
        String reqId = dequeueRow.getAttribute("data-request-id");
        page.waitForSelector("#jrn-res-body-" + reqId);
        Locator resBody = page.locator("#jrn-res-body-" + reqId);
        assertThat(resBody.textContent()).contains("INV-9");

        // Verify Async Kafka row and badge
        Locator asyncRow = page.locator("#journal-list tr.journal-row:has-text('/__async/kafka/orders.events')")
                .first();
        assertThat(asyncRow.locator(".badge-KAFKA").textContent()).isEqualTo("KAFKA");

        // Click to expand async Kafka row
        asyncRow.click();
        String asyncReqId = asyncRow.getAttribute("data-request-id");
        page.waitForSelector("#jrn-res-body-" + asyncReqId);
        Locator asyncResBody = page.locator("#jrn-res-body-" + asyncReqId);
        assertThat(asyncResBody.textContent()).contains("COMMITTED");

        // Click 📸 Snapshot Stub on async journal entry
        Locator snapshotBtn = page.locator(
                "tr[data-testid='journal-detail-row'][data-request-id='" + asyncReqId + "'] .btn-snapshot-req");
        assertThat(snapshotBtn.isVisible()).isTrue();
        snapshotBtn.click();

        // Verify Document Workspace opens pre-filled for async snapshot stub
        waitForStubEditorOpen();
        Locator modalTitle = page.locator("#workspace-title");
        assertThat(modalTitle.textContent()).isEqualTo("Snapshot Stub from Journal");
        assertThat(page.locator("#workspace-viewer-pane").innerText()).contains("/__async/kafka/orders.events");
        assertThat(page.locator("#workspace-viewer-pane").innerText()).contains("COMMITTED");

        // Save snapshot stub and verify it persists
        saveStubWorkspaceAndWaitClosed();

        assertThat(wireMockServer.listAllStubMappings().getMappings().stream()
                        .anyMatch(s -> "/__async/kafka/orders.events"
                                .equals(s.getRequest().getUrl())))
                .isTrue();

        // Verify Bridged async row and badge
        Locator bridgedRow = page.locator("#journal-list tr.journal-row:has-text('/__async/kafka/payments.bridged')")
                .first();
        assertThat(bridgedRow.locator(".pill-bridged").textContent()).contains("BRIDGED");
    }

    @Test
    @DisplayName("Should render live AsyncEngine 502 PROXY_ERROR badge and X-Async-Error detail in Request Journal")
    void testLiveAsyncEngine502BridgeErrorInJournal() {
        wireMockServer.resetRequests();

        asyncEngine.addBridgeRule(
                "Bridge Missing Upstream", 100, "orders\\.bridge\\..*", "missing-upstream-broker", "remote.orders");

        AsyncMessage inbound = AsyncMessage.builder()
                .id("msg-bridge-502-e2e")
                .protocol("kafka")
                .destination("orders.bridge.inbound")
                .key("ORD-BRIDGE-502")
                .payload("{\"orderId\":\"ORD-BRIDGE-502\",\"amount\":420}")
                .build();
        asyncEngine.getTestBroker().send("orders.bridge.inbound", inbound);
        boolean processed = asyncEngine.processInbound("orders.bridge.inbound");
        assertThat(processed).isTrue();

        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#journal");
        page.waitForSelector("#tab-journal.active");
        page.waitForSelector("#journal-list tr.journal-row:has-text('orders.bridge.inbound')");

        Locator errorRow = page.locator("#journal-list tr.journal-row:has-text('orders.bridge.inbound')")
                .first();
        assertThat(errorRow.locator(".badge-KAFKA").textContent()).isEqualTo("KAFKA");
        assertThat(errorRow.locator(".pill-proxy-error").textContent()).contains("PROXY_ERROR");
        assertThat(errorRow.textContent()).contains("502");

        errorRow.click();
        String reqId = errorRow.getAttribute("data-request-id");
        page.waitForSelector("tr.journal-detail-row[data-request-id='" + reqId + "']");

        Locator detailRow = page.locator("tr.journal-detail-row[data-request-id='" + reqId + "']");
        assertThat(detailRow.textContent())
                .contains("X-Async-Error")
                .contains("missing-upstream-broker")
                .contains("X-Async-Channel")
                .contains("orders.bridge.inbound")
                .contains("ASYNC_PROXY_ERROR");
    }

    @Test
    @DisplayName("Scenario 20: Unified Multi-Protocol Tester protocol picker, quick templates, and address bars")
    void testUnifiedMultiProtocolTesterWorkbench() {
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#tester");
        page.waitForSelector("#tab-tester.active");

        // Verify top nav title
        assertThat(page.locator("#nav-tab-tester").textContent()).contains("Tester");

        // Verify HTTP default
        page.waitForSelector("#btn-tester-proto-http");
        assertThat(page.locator("#btn-tester-proto-http").getAttribute("class")).contains("active");
        page.waitForSelector("#tester-bar-http");
        assertThat(page.locator("#tester-bar-http").isVisible()).isTrue();
        assertThat(page.locator("#tester-bar-kafka").isVisible()).isFalse();
        assertThat(page.locator("#tester-bar-amqp").isVisible()).isFalse();
        assertThat(page.locator("#tester-bar-casual").isVisible()).isFalse();

        // Switch to Kafka
        page.locator("#btn-tester-proto-kafka").click();
        assertThat(page.locator("#btn-tester-proto-kafka").getAttribute("class"))
                .contains("active");
        assertThat(page.locator("#tester-bar-kafka").isVisible()).isTrue();
        assertThat(page.locator("#tester-bar-http").isVisible()).isFalse();
        assertThat(page.locator("#tester-headers").isVisible()).isTrue();
        assertThat(page.locator("#tester-body-label").textContent()).isEqualTo("Event Payload");

        // Switch to AMQP
        page.locator("#btn-tester-proto-amqp").click();
        assertThat(page.locator("#btn-tester-proto-amqp").getAttribute("class")).contains("active");
        assertThat(page.locator("#tester-bar-amqp").isVisible()).isTrue();
        assertThat(page.locator("#tester-bar-kafka").isVisible()).isFalse();
        assertThat(page.locator("#tester-headers").isVisible()).isTrue();
        assertThat(page.locator("#tester-body-label").textContent()).isEqualTo("Message Payload");

        // Switch to Casual
        page.locator("#btn-tester-proto-casual").click();
        assertThat(page.locator("#btn-tester-proto-casual").getAttribute("class"))
                .contains("active");
        assertThat(page.locator("#tester-bar-casual").isVisible()).isTrue();
        assertThat(page.locator("#tester-headers").isVisible()).isTrue();
        assertThat(page.locator("#tester-body-label").textContent()).isEqualTo("Buffer Payload");

        // Test Quick Templates: Kafka
        page.locator("#tester-quick-templates").selectOption("kafka-order-event");
        assertThat(page.locator("#btn-tester-proto-kafka").getAttribute("class"))
                .contains("active");
        assertThat(page.locator("#tester-kafka-topic").inputValue()).isEqualTo("orders.events");
        assertThat(page.locator("#tester-kafka-key").inputValue()).isEqualTo("ORD-1001");
        assertThat(page.locator("#tester-request-viewer").textContent()).contains("ORDER_CREATED");

        // Test Quick Templates: AMQP
        page.locator("#tester-quick-templates").selectOption("amqp-orders-inbound");
        assertThat(page.locator("#btn-tester-proto-amqp").getAttribute("class")).contains("active");
        assertThat(page.locator("#tester-amqp-dest").inputValue()).isEqualTo("orders.inbound");
        assertThat(page.locator("#tester-amqp-correlation").inputValue()).isEqualTo("corr-amqp-01");
        assertThat(page.locator("#tester-request-viewer").textContent()).contains("alice@example.com");

        // Test Quick Templates: Casual
        page.locator("#tester-quick-templates").selectOption("casual-echo");
        assertThat(page.locator("#btn-tester-proto-casual").getAttribute("class"))
                .contains("active");
        assertThat(page.locator("#tester-casual-service").inputValue()).isEqualTo("echoService");
        assertThat(page.locator("#tester-casual-buffer").inputValue()).isEqualTo("JSON");

        // Test History filter pills
        page.locator("#btn-tester-hist-kafka").click();
        assertThat(page.locator("#btn-tester-hist-kafka").getAttribute("class")).contains("active");
        page.locator("#btn-tester-hist-all").click();
        assertThat(page.locator("#btn-tester-hist-all").getAttribute("class")).contains("active");

        assertThat(pageErrors).isEmpty();
    }

    @Test
    @DisplayName(
            "Request Journal displays caller Source column, expanded detail section, and supports click & query filtering")
    void testJournalSourceColumnDetailAndFiltering() throws Exception {
        wireMockServer.stubFor(get("/api/v1/source-alpha").willReturn(ok("alpha")));
        wireMockServer.stubFor(get("/api/v1/source-beta").willReturn(ok("beta")));

        HttpClient client = HttpClient.newHttpClient();
        client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(wireMockServer.baseUrl() + "/api/v1/source-alpha"))
                        .header("X-Forwarded-For", "198.51.100.42, 10.0.0.1")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.discarding());
        client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(wireMockServer.baseUrl() + "/api/v1/source-beta"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.discarding());

        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/#journal");
        page.waitForSelector("#tab-journal.active");
        page.waitForSelector("[data-testid='journal-source-cell']");

        Locator sourceCells = page.locator("[data-testid='journal-source-cell']");
        assertThat(sourceCells.count()).isGreaterThanOrEqualTo(2);

        Locator alphaRow =
                page.locator("tr.journal-row:has-text('/api/v1/source-alpha')").first();
        Locator betaRow =
                page.locator("tr.journal-row:has-text('/api/v1/source-beta')").first();
        assertThat(alphaRow.locator("[data-testid='journal-source-cell']")
                        .textContent()
                        .trim())
                .isEqualTo("198.51.100.42");
        assertThat(betaRow.locator("[data-testid='journal-source-cell']")
                        .textContent()
                        .trim())
                .isEqualTo("localhost");

        // Expand row and inspect Source Caller detail section
        alphaRow.click();
        Locator sourceDetail =
                page.locator("[data-testid='journal-source-detail']").first();
        sourceDetail.waitFor();
        assertThat(sourceDetail.textContent()).contains("198.51.100.42");

        // 1-click filter via Source chip activates context banner and filters journal rows
        alphaRow.locator(".btn-journal-filter-source").click();
        page.waitForSelector("#journal-context-banner:not(.hidden)");
        assertThat(page.locator("#journal-search").inputValue()).contains("198.51.100.42");
        page.waitForFunction("() => document.querySelectorAll('tr.journal-row').length === 1");
        assertThat(page.locator("tr.journal-row").first().textContent()).contains("/api/v1/source-alpha");

        // Clear source filter and search via host:localhost
        page.locator("#btn-journal-clear-stub-filter").click();
        page.locator("#journal-search").fill("host:localhost");
        page.waitForFunction(
                "() => Array.from(document.querySelectorAll('tr.journal-row')).some(r => r.textContent.includes('/api/v1/source-beta'))");
        assertThat(page.locator("tr.journal-row:has-text('/api/v1/source-alpha')")
                        .count())
                .isZero();
    }
}
