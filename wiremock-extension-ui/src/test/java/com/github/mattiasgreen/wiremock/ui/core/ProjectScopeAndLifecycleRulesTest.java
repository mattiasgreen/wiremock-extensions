package com.github.mattiasgreen.wiremock.ui.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ProjectScopeAndLifecycleRulesTest {

    @Test
    @DisplayName("ProjectScope.parse maps magic sentinel strings to All and non-blank names to Named")
    void shouldParseProjectScopeSentinelsAndNames() {
        for (String sentinel :
                new String[] {null, "", "   ", "*", "_all", "_ALL", "all", "ALL", "default", "DEFAULT"}) {
            ProjectScope scope = ProjectScope.parse(sentinel);
            assertThat(scope).isInstanceOf(ProjectScope.All.class);
            assertThat(scope.matches("Billing")).isTrue();
            assertThat(scope.resolveForEvent("Billing")).isEqualTo("Billing");
            assertThat(scope.resolveOrDefault("Recorded Traffic")).isEqualTo("Recorded Traffic");
            assertThat(scope.wireLabel()).isEqualTo("_all");
        }

        ProjectScope named = ProjectScope.parse("  Warehouse  ");
        assertThat(named).isEqualTo(new ProjectScope.Named("Warehouse"));
        assertThat(named.matches("Warehouse")).isTrue();
        assertThat(named.matches("Billing")).isFalse();
        assertThat(named.resolveForEvent("Billing")).isEqualTo("Warehouse");
        assertThat(named.resolveOrDefault("Recorded Traffic")).isEqualTo("Warehouse");
        assertThat(named.wireLabel()).isEqualTo("Warehouse");

        assertThatThrownBy(() -> new ProjectScope.Named("   ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("SnapshotSelection enforces ByProject vs ByRequests matching and project resolution")
    void shouldEvaluateSnapshotSelectionVariants() {
        SnapshotSelection byProject = new SnapshotSelection.ByProject(new ProjectScope.Named("Billing"));
        assertThat(byProject.matchesEvent("id-1", true, "Billing")).isTrue();
        assertThat(byProject.matchesEvent("id-1", false, "Billing")).isFalse();
        assertThat(byProject.matchesEvent("id-1", true, "Orders")).isFalse();
        assertThat(byProject.resolveProjectForEvent("Orders")).isEqualTo("Billing");
        assertThat(byProject.responseProjectLabel()).isEqualTo("Billing");

        SnapshotSelection byAllProjects = new SnapshotSelection.ByProject(new ProjectScope.All());
        assertThat(byAllProjects.matchesEvent("id-1", true, "Orders")).isTrue();
        assertThat(byAllProjects.resolveProjectForEvent("Orders")).isEqualTo("Orders");
        assertThat(byAllProjects.responseProjectLabel()).isEqualTo("_all");

        SnapshotSelection byRequests = new SnapshotSelection.ByRequests(Set.of("req-1"), new ProjectScope.All(), false);
        assertThat(byRequests.matchesEvent("req-1", false, "Orders")).isTrue();
        assertThat(byRequests.matchesEvent("req-2", true, "Orders")).isFalse();
        assertThat(byRequests.resolveProjectForEvent("Orders")).isEqualTo("Recorded Traffic");
        assertThat(byRequests.responseProjectLabel()).isEqualTo("Recorded Traffic");
    }

    @Test
    @DisplayName("StubLifecycleRules derives project names, exclusion rules, headers, and stub names")
    void shouldEvaluateStubLifecycleRules() {
        assertThat(StubLifecycleRules.deriveProjectFromUrl(null)).isEqualTo("api-Root");
        assertThat(StubLifecycleRules.deriveProjectFromUrl("/")).isEqualTo("api-Root");
        assertThat(StubLifecycleRules.deriveProjectFromUrl("/api/v2/orders/42?expand=true"))
                .isEqualTo("api-orders");
        assertThat(StubLifecycleRules.deriveProjectFromUrl("https://host.internal/api/billing/charge"))
                .isEqualTo("api-billing");
        assertThat(StubLifecycleRules.deriveProjectFromUrl("/health")).isEqualTo("api-health");

        assertThat(StubLifecycleRules.isParkedPriority(100)).isTrue();
        assertThat(StubLifecycleRules.isParkedPriority(5)).isFalse();
        assertThat(StubLifecycleRules.isParkedPriority(null)).isFalse();
        assertThat(StubLifecycleRules.priorityForActivation(true)).isEqualTo(5);
        assertThat(StubLifecycleRules.priorityForActivation(false)).isEqualTo(100);
        assertThat(StubLifecycleRules.statusLabel(true)).isEqualTo("active");
        assertThat(StubLifecycleRules.statusLabel(false)).isEqualTo("disabled");

        Set<String> rules = Set.of("$.meta.*", "$.traceId", "CORRELATION_ID");
        assertThat(StubLifecycleRules.isExcludedJsonPath(rules, "$.meta.timestamp", "timestamp"))
                .isTrue();
        assertThat(StubLifecycleRules.isExcludedJsonPath(rules, "$.traceId", "traceId"))
                .isTrue();
        assertThat(StubLifecycleRules.isExcludedJsonPath(rules, "$.body.CORRELATION_ID", "CORRELATION_ID"))
                .isTrue();
        assertThat(StubLifecycleRules.isExcludedJsonPath(rules, "$.customerId", "customerId"))
                .isFalse();

        assertThat(StubLifecycleRules.isExcludedResponseHeader("Transfer-Encoding"))
                .isTrue();
        assertThat(StubLifecycleRules.isExcludedResponseHeader("Content-Type")).isFalse();
        assertThat(StubLifecycleRules.childJsonPath("$", "customerId")).isEqualTo("$.customerId");
        assertThat(StubLifecycleRules.childJsonPath("$", "x-header")).isEqualTo("$['x-header']");
        assertThat(StubLifecycleRules.buildRecordedStubName(true, "OK", "POST", 200, "/__casual/services/foo"))
                .isEqualTo("[RECORDED CASUAL OK] /__casual/services/foo");
        assertThat(StubLifecycleRules.buildRecordedStubName(false, "OK", "GET", 200, "/api/orders"))
                .isEqualTo("[RECORDED GET 200] /api/orders");
    }
}
