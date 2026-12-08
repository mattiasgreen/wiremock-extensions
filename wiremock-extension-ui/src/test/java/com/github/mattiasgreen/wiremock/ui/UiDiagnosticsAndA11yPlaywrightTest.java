package com.github.mattiasgreen.wiremock.ui;

import static org.assertj.core.api.Assertions.assertThat;

import com.deque.html.axecore.playwright.AxeBuilder;
import com.deque.html.axecore.results.AxeResults;
import com.deque.html.axecore.results.Rule;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Response;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * Golden-path Playwright verification for strict CSP headers, anonymized 1-click diagnostic export,
 * global error boundary, and axe-core WCAG accessibility compliance.
 */
class UiDiagnosticsAndA11yPlaywrightTest extends AbstractUiPlaywrightTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void testStrictCspHeadersAndZeroViolationsOnLoad() {
        Response navResponse = page.navigate(wireMockServer.baseUrl() + "/__admin/ui/");
        assertThat(navResponse).isNotNull();
        assertThat(navResponse.status()).isEqualTo(200);
        page.waitForSelector("#stub-list");

        String csp = navResponse.headers().get("content-security-policy");
        assertThat(csp).as("Strict CSP header must be present on HTML").isNotBlank();
        assertThat(csp).contains("default-src 'self'");
        assertThat(csp).contains("script-src 'self'");
        assertThat(csp).doesNotContain("script-src 'self' 'unsafe-inline'");

        assertThat(navResponse.headers().get("x-content-type-options")).isEqualTo("nosniff");
        assertThat(navResponse.headers().get("referrer-policy")).isEqualTo("no-referrer");

        assertThat(pageErrors).isEmpty();
        assertThat(consoleErrors).isEmpty();
    }

    @Test
    void testOneClickAnonymizedDiagnosticExportAndErrorBoundary() throws Exception {
        openUi();
        openJournalTab();
        openStubsTab();

        // Trigger a synthetic error with sensitive tokens, IPv4, and home path to verify redaction + banner
        expectErrorMatching("Synthetic diagnostic fault");
        page.evaluate(
                "() => { setTimeout(() => { throw new Error('Synthetic diagnostic fault Bearer secret_tok_12345 from 10.20.30.40 at /Users/alice/project?api_key=abc999'); }, 0); }");
        page.waitForSelector("#global-error-banner:not(.hidden)");

        String bannerText = page.locator("#global-error-message").textContent();
        assertThat(bannerText).contains("Synthetic diagnostic fault");
        assertThat(bannerText).contains("Bearer [REDACTED]");
        assertThat(bannerText).contains("[REDACTED_IP]");
        assertThat(bannerText).contains("[REDACTED_HOME]");
        assertThat(bannerText).doesNotContain("secret_tok_12345");
        assertThat(bannerText).doesNotContain("10.20.30.40");
        assertThat(bannerText).doesNotContain("alice");
        assertThat(bannerText).doesNotContain("abc999");

        // 1-click diagnostic copy button writes anonymized JSON report to clipboard
        page.locator("#btn-copy-diagnostics").click();
        page.waitForSelector("[data-testid='toast-item']");

        String clipboardText = (String) page.evaluate("() => navigator.clipboard.readText()");
        assertThat(clipboardText).isNotBlank();

        JsonNode report = objectMapper.readTree(clipboardText);
        assertThat(report.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(report.has("provenance")).isTrue();
        assertThat(report.get("provenance").get("app").asText()).isEqualTo("wiremock-extension-ui");
        assertThat(report.get("recentEvents").isArray()).isTrue();
        assertThat(report.get("recentEvents").size()).isGreaterThanOrEqualTo(2);
        assertThat(report.get("recentErrors").isArray()).isTrue();
        assertThat(report.get("recentErrors").size()).isGreaterThanOrEqualTo(1);

        String serialized = report.toString();
        assertThat(serialized).doesNotContain("secret_tok_12345");
        assertThat(serialized).doesNotContain("10.20.30.40");
        assertThat(serialized).doesNotContain("/Users/alice");
        assertThat(serialized).doesNotContain("abc999");
    }

    @Test
    void testZeroCriticalWcagAccessibilityViolations() {
        openUi();

        AxeResults results = new AxeBuilder(page).analyze();
        List<Rule> criticalViolations = results.getViolations().stream()
                .filter(v -> "critical".equalsIgnoreCase(v.getImpact() == null ? "" : v.getImpact()))
                .toList();

        assertThat(criticalViolations)
                .as(
                        "Critical WCAG violations detected: %s",
                        criticalViolations.stream()
                                .map(v -> String.format(
                                        Locale.ROOT,
                                        "%s (%s, nodes=%d)",
                                        v.getId(),
                                        v.getDescription(),
                                        v.getNodes().size()))
                                .toList())
                .isEmpty();
    }

    @Test
    void testZeroCriticalOrSeriousWcagViolationsInDocumentWorkspace() {
        openUi();
        openNewStubModal();
        page.waitForSelector("#modal-document-workspace:not(.hidden)");
        page.waitForSelector("#workspace-viewer-pane:not(.hidden)");

        assertZeroCriticalOrSeriousWorkspaceViolations("Document Workspace Viewer mode");

        page.locator("#btn-workspace-edit-root").click();
        page.waitForSelector("#workspace-editor-pane:not(.hidden)");
        page.waitForSelector("[data-testid='code-editor-input']");

        assertZeroCriticalOrSeriousWorkspaceViolations("Document Workspace Editor mode");
    }

    private void assertZeroCriticalOrSeriousWorkspaceViolations(String contextLabel) {
        AxeResults results =
                new AxeBuilder(page).include("#modal-document-workspace").analyze();
        List<Rule> severeViolations = results.getViolations().stream()
                .filter(v -> {
                    String impact = v.getImpact() == null ? "" : v.getImpact().toLowerCase(Locale.ROOT);
                    return "critical".equals(impact) || "serious".equals(impact);
                })
                .toList();

        assertThat(severeViolations)
                .as(
                        "Critical/serious WCAG violations in %s: %s",
                        contextLabel,
                        severeViolations.stream()
                                .map(v -> String.format(
                                        Locale.ROOT,
                                        "%s [%s] (%s, nodes=%d)",
                                        v.getId(),
                                        v.getImpact(),
                                        v.getDescription(),
                                        v.getNodes().size()))
                                .toList())
                .isEmpty();
    }
}
