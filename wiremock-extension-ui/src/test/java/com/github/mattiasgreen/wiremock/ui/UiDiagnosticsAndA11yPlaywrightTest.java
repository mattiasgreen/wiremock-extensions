package com.github.mattiasgreen.wiremock.ui;

import static org.assertj.core.api.Assertions.assertThat;

import com.deque.html.axecore.playwright.AxeBuilder;
import com.deque.html.axecore.results.AxeResults;
import com.deque.html.axecore.results.Rule;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * E2E verification for Golden Path build provenance, 1-click anonymized diagnostic export,
 * and automated WCAG accessibility gate via axe-core.
 */
public class UiDiagnosticsAndA11yPlaywrightTest extends AbstractUiPlaywrightTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("Provenance badge & 1-click anonymized diagnostic report export")
    void testProvenanceAndDiagnosticExport() throws Exception {
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/");
        page.waitForSelector(".stub-card");

        // Provenance badge must reflect live build-provenance.properties (not hardcoded stale v1.2.0)
        page.waitForFunction(
                "() => { const el = document.getElementById('app-version-badge'); return el && el.textContent.includes('@'); }");
        String badgeText = page.locator("#app-version-badge").textContent();
        assertThat(badgeText).contains("@").doesNotContain("27d3381");

        // 1-click anonymized diagnostic export
        page.locator("#btn-copy-diagnostics").click();
        page.waitForFunction("() => document.getElementById('btn-copy-diagnostics').textContent.includes('Copied')");

        String clipboard = (String) page.evaluate("() => navigator.clipboard.readText()");
        JsonNode report = objectMapper.readTree(clipboard);
        assertThat(report.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(report.has("generatedAt")).isTrue();
        assertThat(report.path("provenance").path("version").asText()).isNotBlank();
        assertThat(report.path("recentEvents").isArray()).isTrue();
        assertThat(report.path("recentErrors").isArray()).isTrue();
    }

    @Test
    @DisplayName("WCAG accessibility gate (zero critical axe-core violations)")
    void testAccessibilityHasZeroCriticalViolations() {
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/");
        page.waitForSelector(".stub-card");

        AxeResults results = new AxeBuilder(page).analyze();
        List<String> critical = results.getViolations().stream()
                .filter(v -> "critical".equalsIgnoreCase(v.getImpact()))
                .map(Rule::getId)
                .toList();

        assertThat(critical)
                .as("Critical WCAG accessibility violations detected by axe-core")
                .isEmpty();
    }
}
