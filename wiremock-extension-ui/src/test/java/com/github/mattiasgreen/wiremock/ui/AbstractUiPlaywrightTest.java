package com.github.mattiasgreen.wiremock.ui;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.WaitForSelectorState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.TestInstance;

/**
 * Shared Playwright + WireMock test harness reusing a single headless Chromium browser,
 * BrowserContext, Page, and WireMockServer across all UI E2E domain test suites.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class AbstractUiPlaywrightTest {

    protected static WireMockServer wireMockServer;
    protected static Playwright playwright;
    protected static Browser browser;
    protected static BrowserContext context;
    protected static Page page;

    protected static final List<String> consoleLogs = Collections.synchronizedList(new ArrayList<>());
    protected static final List<String> consoleErrors = Collections.synchronizedList(new ArrayList<>());
    protected static final List<String> pageErrors = Collections.synchronizedList(new ArrayList<>());
    protected static final List<String> httpErrors = Collections.synchronizedList(new ArrayList<>());
    protected final List<String> expectedErrorPatterns = Collections.synchronizedList(new ArrayList<>());
    protected static com.github.mattiasgreen.wiremock.async.engine.AsyncEngine asyncEngine;

    private static boolean initialized = false;
    private UiDevToolsProfiler activeProfiler;

    static synchronized Browser getSharedBrowser() {
        if (browser == null) {
            playwright = Playwright.create();
            browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    if (context != null) context.close();
                } catch (Exception ignored) {
                }
                try {
                    if (browser != null) browser.close();
                } catch (Exception ignored) {
                }
                try {
                    if (playwright != null) playwright.close();
                } catch (Exception ignored) {
                }
                try {
                    if (wireMockServer != null && wireMockServer.isRunning()) wireMockServer.stop();
                } catch (Exception ignored) {
                }
            }));
        }
        return browser;
    }

    @BeforeAll
    synchronized void ensureSharedEnvironmentStarted() {
        if (initialized) {
            return;
        }
        asyncEngine = com.github.mattiasgreen.wiremock.async.engine.AsyncEngine.create();
        wireMockServer = new WireMockServer(WireMockConfiguration.options()
                .dynamicPort()
                .extensions(
                        new UiAdminApiEndpoint(),
                        new StubLifecycleAdminEndpoint(new StubLifecycleService()),
                        new com.github.mattiasgreen.wiremock.openapi.OpenApiAdminEndpoint(),
                        new com.github.mattiasgreen.wiremock.netem.admin.TcpNetEmAdminEndpoint(),
                        new com.github.mattiasgreen.wiremock.casual.CasualAdminEndpoint())
                .extensions(new com.github.mattiasgreen.wiremock.async.admin.AsyncExtensionFactory(asyncEngine)));
        wireMockServer.start();
        resetDefaultStubs();

        browser = getSharedBrowser();
        initialized = true;
    }

    @BeforeEach
    void setUpEach(TestInfo testInfo) {
        consoleLogs.clear();
        consoleErrors.clear();
        pageErrors.clear();
        httpErrors.clear();
        expectedErrorPatterns.clear();

        context = browser.newContext(new Browser.NewContextOptions()
                .setBypassCSP(true)
                .setPermissions(List.of("clipboard-read", "clipboard-write")));
        page = context.newPage();

        String profileTestId = testInfo.getTestClass().map(Class::getSimpleName).orElse("UnknownSuite")
                + "."
                + testInfo.getTestMethod()
                        .map(java.lang.reflect.Method::getName)
                        .orElse("test");
        activeProfiler = UiDevToolsProfiler.startIfEnabled(context, page, profileTestId);

        page.onConsoleMessage(msg -> {
            String text = "[" + msg.type() + "] " + msg.text();
            consoleLogs.add(text);
            if ("error".equalsIgnoreCase(msg.type())
                    && !msg.text().contains("Failed to load resource:")
                    && !msg.text().contains("404 (Not Found)")) {
                System.err.println("BROWSER CONSOLE ERROR: " + msg.text());
                consoleErrors.add(msg.text());
            }
        });

        page.onPageError(error -> {
            System.err.println("BROWSER UNCAUGHT ERROR: " + error);
            pageErrors.add(error);
        });

        page.onResponse(response -> {
            if (response.status() >= 400
                    && !response.url().contains("favicon.ico")
                    && !response.url().contains("nonexistent")
                    && !response.url().contains("/__admin/tcp-netem/")
                    && !response.url().contains("/__admin/metrics/")
                    && !response.url().contains("/__admin/async/")
                    && !response.url().contains("/__admin/journal/")
                    && !response.url().contains("/__admin/lifecycle/")) {
                System.err.println("HTTP ERROR RESPONSE: " + response.status() + " " + response.url());
                httpErrors.add(response.status() + " " + response.url());
            }
        });
    }

    /**
     * Narrow per-test opt-out allowing expected HTTP/page/console errors matching a substring
     * (for example tests that intentionally trigger a 404/409 or synthetic error boundary).
     */
    protected void expectErrorMatching(String substring) {
        if (substring != null && !substring.isBlank()) {
            expectedErrorPatterns.add(substring);
        }
    }

    private List<String> filterUnexpected(List<String> errors) {
        List<String> unexpected = new ArrayList<>();
        synchronized (errors) {
            for (String err : errors) {
                boolean allowed = false;
                synchronized (expectedErrorPatterns) {
                    for (String pattern : expectedErrorPatterns) {
                        if (err != null && err.contains(pattern)) {
                            allowed = true;
                            break;
                        }
                    }
                }
                if (!allowed) {
                    unexpected.add(err);
                }
            }
        }
        return unexpected;
    }

    @AfterEach
    void tearDownEach() {
        try {
            assertThat(filterUnexpected(pageErrors))
                    .as("Uncaught page errors in test")
                    .isEmpty();
            assertThat(filterUnexpected(consoleErrors))
                    .as("Browser console errors in test")
                    .isEmpty();
            assertThat(filterUnexpected(httpErrors))
                    .as("Unexpected HTTP >= 400 errors in test")
                    .isEmpty();
        } finally {
            if (activeProfiler != null) {
                activeProfiler.stopAndRecord();
                activeProfiler = null;
            }
            if (context != null) {
                context.close();
                context = null;
            }
            resetDefaultStubs();
        }
    }

    protected static void resetDefaultStubs() {
        wireMockServer.resetAll();
        wireMockServer.stubFor(
                get(urlEqualTo("/__admin/metrics/prometheus")).willReturn(ok("# HELP wiremock_requests_total\n")));
        wireMockServer.stubFor(get(urlEqualTo("/api/v1/users"))
                .withName("List Users API")
                .willReturn(okJson("{\"users\": [{\"id\": 1, \"name\": \"Alice\"}, {\"id\": 2, \"name\": \"Bob\"}]}")));

        wireMockServer.stubFor(post(urlEqualTo("/api/v1/orders"))
                .withName("Create Order API")
                .withRequestBody(matchingJsonPath("$.item"))
                .willReturn(created()
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"orderId\": \"ORD-99\", \"status\": \"CREATED\"}")));

        wireMockServer.stubFor(get(urlEqualTo("/favicon.ico")).willReturn(ok().withBody(new byte[0])));

        wireMockServer.stubFor(post(urlEqualTo("/api/v1/cases"))
                .withName("Create Case")
                .inScenario("Case-FSM")
                .whenScenarioStateIs("Started")
                .willSetStateTo("OPEN")
                .willReturn(
                        created().withHeader("Content-Type", "application/json").withBody("{\"status\": \"OPEN\"}")));

        wireMockServer.stubFor(post(urlEqualTo("/api/v1/cases/1/close"))
                .withName("Close Case")
                .inScenario("Case-FSM")
                .whenScenarioStateIs("OPEN")
                .willSetStateTo("CLOSED")
                .willReturn(okJson("{\"status\": \"CLOSED\"}")));
    }

    // =========================================================================
    // UI Domain Driver Seam: High-level operations over raw DOM selectors/sleeps
    // =========================================================================

    protected void openUi() {
        openUi("");
    }

    protected void openUi(String pathOrHash) {
        String target = wireMockServer.baseUrl() + "/__admin/ui/" + (pathOrHash != null ? pathOrHash : "");
        page.navigate(target);
        page.waitForSelector("#stub-list");
    }

    protected void switchTab(String tabId) {
        String normalized = tabId == null ? "stubs" : tabId.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("nav-")) {
            normalized = normalized.substring(4);
        }
        String key = normalized.startsWith("tab-") ? normalized.substring(4) : normalized;
        if ("stub-detail".equals(key)) {
            key = "stubs";
        }
        String navSelector = "#nav-tab-" + key;
        String panelSelector = "stubs".equals(key) ? "#tab-stub-detail.active" : "#tab-" + key + ".active";
        page.locator(navSelector).click();
        page.waitForSelector(panelSelector);
    }

    protected void openStubsTab() {
        switchTab("stubs");
        page.waitForSelector("#stub-list");
    }

    protected void openTesterTab() {
        switchTab("tester");
    }

    protected void openTesterTab(String protocol) {
        openTesterTab();
        page.locator("#btn-tester-proto-" + protocol.toLowerCase(Locale.ROOT)).click();
    }

    protected void openScenariosTab() {
        switchTab("scenarios");
    }

    protected void openNetEmTab() {
        switchTab("netem");
    }

    protected void openQueuesTab() {
        switchTab("queues");
    }

    protected void openNewStubModal() {
        page.locator("#btn-create-stub").click();
        waitForStubEditorOpen();
    }

    protected void waitForStubEditorOpen() {
        page.waitForSelector("#modal-document-workspace:not(.hidden)");
    }

    protected void saveStubWorkspaceAndWaitClosed() {
        if (!page.locator("#workspace-editor-pane").isHidden()) {
            page.locator("#btn-workspace-apply-section").click();
            page.waitForSelector("#workspace-viewer-pane:not(.hidden)");
        }
        page.locator("#btn-workspace-save").click();
        page.waitForSelector(
                "#modal-document-workspace", new Page.WaitForSelectorOptions().setState(WaitForSelectorState.HIDDEN));
    }

    protected void saveStubEditorAndWaitClosed() {
        saveStubWorkspaceAndWaitClosed();
    }

    protected void setCodeEditorContent(String text) {
        Locator input = page.locator("#workspace-code-editor-host [data-testid='code-editor-input']");
        input.waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.VISIBLE));
        String tag = (String) input.evaluate("el => el.tagName");
        if ("TEXTAREA".equals(tag)) {
            input.fill(text);
        } else {
            input.evaluate(
                    "(el, val) => { el.textContent = val; el.dispatchEvent(new Event('input', { bubbles: true })); }",
                    text);
        }
    }

    protected String getCodeEditorContent() {
        Locator input = page.locator("#workspace-code-editor-host [data-testid='code-editor-input']");
        input.waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.VISIBLE));
        String tag = (String) input.evaluate("el => el.tagName");
        if ("TEXTAREA".equals(tag)) {
            return input.inputValue();
        }
        return (String) input.evaluate("el => el.textContent || ''");
    }

    protected void editWorkspaceRootJson(String json) {
        if (page.locator("#workspace-editor-pane").isHidden()) {
            page.locator("#btn-workspace-edit-root").click();
            page.waitForSelector("#workspace-editor-pane:not(.hidden)");
        }
        setCodeEditorContent(json);
        page.locator("#btn-workspace-apply-section").click();
        page.waitForSelector("#workspace-viewer-pane:not(.hidden)");
    }

    protected void setTesterRequestBodyViaWorkspace(String body) {
        page.locator("#btn-tester-edit-workspace").click();
        page.waitForSelector("#modal-document-workspace:not(.hidden)");
        if (page.locator("#workspace-editor-pane").isHidden()) {
            page.locator("#btn-workspace-edit-root").click();
            page.waitForSelector("#workspace-editor-pane:not(.hidden)");
        }
        setCodeEditorContent(body);
        saveStubWorkspaceAndWaitClosed();
    }

    protected void setOpenApiSpecViaWorkspace(String spec) {
        page.locator("#btn-openapi-edit-workspace").click();
        page.waitForSelector("#modal-document-workspace:not(.hidden)");
        if (page.locator("#workspace-editor-pane").isHidden()) {
            page.locator("#btn-workspace-edit-root").click();
            page.waitForSelector("#workspace-editor-pane:not(.hidden)");
        }
        setCodeEditorContent(spec);
        saveStubWorkspaceAndWaitClosed();
    }

    protected void acceptConfirmModal() {
        page.waitForSelector("#modal-confirm:not(.hidden)");
        page.locator("#btn-confirm-accept").click();
        page.waitForSelector("#modal-confirm", new Page.WaitForSelectorOptions().setState(WaitForSelectorState.HIDDEN));
    }

    protected void openStubCopyMenu() {
        if (page.locator("#stub-copy-menu").isHidden()) {
            page.locator("#btn-stub-copy-menu").click();
            page.waitForSelector("#stub-copy-menu:not(.hidden)");
        }
    }

    protected void openSettingsModal(String tabName) {
        String norm = tabName == null ? "target" : tabName.trim().toLowerCase(Locale.ROOT);
        if ("target".equals(norm)) {
            page.locator("#btn-target-host").click();
        } else {
            page.locator("#btn-open-settings").click();
        }
        page.waitForSelector("#modal-settings:not(.hidden)");
        if (!"target".equals(norm) && !"headers".equals(norm)) {
            page.locator("#settings-tab-" + norm).click();
        } else if ("headers".equals(norm)) {
            page.locator("#settings-tab-headers").click();
        }
        page.waitForSelector("#settings-panel-" + norm + ":not(.hidden)");
    }

    protected void openOpenApiModal() {
        page.waitForSelector("#btn-open-openapi-modal");
        page.locator("#btn-open-openapi-modal").click();
        page.waitForSelector("#openapi-modal:not(.hidden)");
    }

    protected void waitForOpenApiModalClosed() {
        page.waitForSelector("#openapi-modal", new Page.WaitForSelectorOptions().setState(WaitForSelectorState.HIDDEN));
    }

    protected void filterStubs(String query) {
        page.locator("#search-box").fill(query);
    }

    protected void selectStubCard(String textMatch) {
        page.locator(".stub-card:has-text('" + textMatch + "')").first().click();
    }

    protected void selectProject(String projectName) {
        page.locator("#search-box").fill(projectName == null ? "" : projectName);
    }

    protected void selectStatusFilter(String status) {
        page.locator("#btn-filter-" + status).click();
    }

    protected void openJournalTab() {
        switchTab("tab-journal");
        page.waitForSelector("#journal-table");
    }

    protected void assertDualLayerGeometry(Locator wrapperLocator, boolean isRichMode) {
        Locator textarea = wrapperLocator.locator("textarea");
        Locator backdrop = wrapperLocator.locator(".dual-layer-backdrop");

        assertThat(textarea.isVisible()).isTrue();
        assertThat(backdrop.isVisible()).isTrue();

        if (isRichMode) {
            String color = (String) textarea.evaluate("el => window.getComputedStyle(el).color");
            assertThat(color).isIn("rgba(0, 0, 0, 0)", "transparent");
        }

        String taFont = (String) textarea.evaluate("el => window.getComputedStyle(el).fontFamily");
        String bdFont = (String) backdrop.evaluate("el => window.getComputedStyle(el).fontFamily");
        assertThat(taFont).isEqualTo(bdFont);

        String taSize = (String) textarea.evaluate("el => window.getComputedStyle(el).fontSize");
        String bdSize = (String) backdrop.evaluate("el => window.getComputedStyle(el).fontSize");
        assertThat(taSize).isEqualTo(bdSize);

        String taLineHeight = (String) textarea.evaluate("el => window.getComputedStyle(el).lineHeight");
        String bdLineHeight = (String) backdrop.evaluate("el => window.getComputedStyle(el).lineHeight");
        assertThat(taLineHeight).isEqualTo(bdLineHeight);
    }

    protected void filterJournal(String query) {
        page.locator("#journal-search").fill(query);
    }
}
