package com.github.mattiasgreen.wiremock.ui.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.mattiasgreen.wiremock.ui.core.StubLifecyclePolicy.BulkAction;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecyclePolicy.ProjectMode;
import org.junit.jupiter.api.Test;

class StubLifecyclePolicyTest {

    @Test
    void parsesBulkActions() {
        assertThat(StubLifecyclePolicy.parseBulkAction("disable")).contains(BulkAction.DISABLE);
        assertThat(StubLifecyclePolicy.parseBulkAction(" ENABLE ")).contains(BulkAction.ENABLE);
        assertThat(StubLifecyclePolicy.parseBulkAction("Delete")).contains(BulkAction.DELETE);
        assertThat(StubLifecyclePolicy.parseBulkAction("unknown")).isEmpty();
        assertThat(StubLifecyclePolicy.parseBulkAction("   ")).isEmpty();
        assertThat(StubLifecyclePolicy.parseBulkAction(null)).isEmpty();
    }

    @Test
    void parsesProjectModes() {
        assertThat(StubLifecyclePolicy.parseProjectMode(null)).contains(ProjectMode.STUBS);
        assertThat(StubLifecyclePolicy.parseProjectMode("  ")).contains(ProjectMode.STUBS);
        assertThat(StubLifecyclePolicy.parseProjectMode("stubs")).contains(ProjectMode.STUBS);
        assertThat(StubLifecyclePolicy.parseProjectMode(" PROXY ")).contains(ProjectMode.PROXY);
        assertThat(StubLifecyclePolicy.parseProjectMode("invalid")).isEmpty();
        assertThat(ProjectMode.STUBS.wireValue()).isEqualTo("stubs");
        assertThat(ProjectMode.PROXY.wireValue()).isEqualTo("proxy");
    }

    @Test
    void matchesAndNormalizesProjects() {
        assertThat(StubLifecyclePolicy.isAllProjects(null)).isTrue();
        assertThat(StubLifecyclePolicy.isAllProjects("  ")).isTrue();
        assertThat(StubLifecyclePolicy.isAllProjects("*")).isTrue();
        assertThat(StubLifecyclePolicy.isAllProjects("_ALL")).isTrue();
        assertThat(StubLifecyclePolicy.isAllProjects("Warehouse")).isFalse();

        assertThat(StubLifecyclePolicy.matchesProject("*", "Warehouse")).isTrue();
        assertThat(StubLifecyclePolicy.matchesProject("warehouse", "Warehouse")).isTrue();
        assertThat(StubLifecyclePolicy.matchesProject("Billing", "Warehouse")).isFalse();

        assertThat(StubLifecyclePolicy.normalizeStubProject(null)).isEqualTo("Ungrouped");
        assertThat(StubLifecyclePolicy.normalizeStubProject("  ")).isEqualTo("Ungrouped");
        assertThat(StubLifecyclePolicy.normalizeStubProject("Warehouse")).isEqualTo("Warehouse");

        assertThat(StubLifecyclePolicy.resolveSnapshotProject("_all")).isEqualTo("Recorded Traffic");
        assertThat(StubLifecyclePolicy.resolveSnapshotProject("Warehouse")).isEqualTo("Warehouse");

        assertThat(StubLifecyclePolicy.resolveAssignedProject("Warehouse", "Fallback"))
                .isEqualTo("Warehouse");
        assertThat(StubLifecyclePolicy.resolveAssignedProject("Ungrouped", "Fallback"))
                .isEqualTo("Fallback");
        assertThat(StubLifecyclePolicy.resolveAssignedProject(" ", "Fallback")).isEqualTo("Fallback");
        assertThat(StubLifecyclePolicy.resolveAssignedProject(null, "  ")).isEqualTo("Recorded Traffic");
        assertThat(StubLifecyclePolicy.resolveAssignedProject(null, null)).isEqualTo("Recorded Traffic");
    }

    @Test
    void decidesActiveAndDisabledTransitionsPerMode() {
        assertThat(StubLifecyclePolicy.shouldDisableActiveStub(ProjectMode.STUBS, true))
                .isTrue();
        assertThat(StubLifecyclePolicy.shouldDisableActiveStub(ProjectMode.STUBS, false))
                .isFalse();
        assertThat(StubLifecyclePolicy.shouldDisableActiveStub(ProjectMode.PROXY, true))
                .isFalse();
        assertThat(StubLifecyclePolicy.shouldDisableActiveStub(ProjectMode.PROXY, false))
                .isTrue();

        assertThat(StubLifecyclePolicy.shouldEnableDisabledStub(ProjectMode.STUBS, false))
                .isTrue();
        assertThat(StubLifecyclePolicy.shouldEnableDisabledStub(ProjectMode.STUBS, true))
                .isFalse();
        assertThat(StubLifecyclePolicy.shouldEnableDisabledStub(ProjectMode.PROXY, true))
                .isTrue();
        assertThat(StubLifecyclePolicy.shouldEnableDisabledStub(ProjectMode.PROXY, false))
                .isFalse();
    }

    @Test
    void filtersRecordedHeadersAndFormatsNamesAndSignatures() {
        assertThat(StubLifecyclePolicy.isExcludedRecordedHeader(null)).isTrue();
        assertThat(StubLifecyclePolicy.isExcludedRecordedHeader("Content-Length"))
                .isTrue();
        assertThat(StubLifecyclePolicy.isExcludedRecordedHeader("Transfer-Encoding"))
                .isTrue();
        assertThat(StubLifecyclePolicy.isExcludedRecordedHeader("Matched-Stub-Id"))
                .isTrue();
        assertThat(StubLifecyclePolicy.isExcludedRecordedHeader("Content-Type")).isFalse();

        assertThat(StubLifecyclePolicy.recordingSignature("GET", "/api/x", 200)).isEqualTo("GET:/api/x:200");

        assertThat(StubLifecyclePolicy.isCasualUrl("/__casual/services/ECHO")).isTrue();
        assertThat(StubLifecyclePolicy.isCasualUrl("/api/orders")).isFalse();
        assertThat(StubLifecyclePolicy.isCasualUrl(null)).isFalse();

        assertThat(StubLifecyclePolicy.formatRecordedStubName("GET", "/api/orders", 200, null))
                .isEqualTo("[RECORDED GET 200] /api/orders");
        assertThat(StubLifecyclePolicy.formatRecordedStubName("POST", "/__casual/services/ECHO", 200, null))
                .isEqualTo("[RECORDED CASUAL OK] /__casual/services/ECHO");
        assertThat(StubLifecyclePolicy.formatRecordedStubName("POST", "/__casual/services/ECHO", 500, "  "))
                .isEqualTo("[RECORDED CASUAL TPESVCFAIL] /__casual/services/ECHO");
        assertThat(StubLifecyclePolicy.formatRecordedStubName("POST", "/__casual/services/ECHO", 200, "TPETIME"))
                .isEqualTo("[RECORDED CASUAL TPETIME] /__casual/services/ECHO");
        assertThat(StubLifecyclePolicy.formatRecordedStubName("POST", "/__casual/services/ECHO", 199, null))
                .isEqualTo("[RECORDED CASUAL TPESVCFAIL] /__casual/services/ECHO");
        assertThat(StubLifecyclePolicy.formatRecordedStubName("POST", "/__casual/services/ECHO", 300, null))
                .isEqualTo("[RECORDED CASUAL TPESVCFAIL] /__casual/services/ECHO");
    }
}
