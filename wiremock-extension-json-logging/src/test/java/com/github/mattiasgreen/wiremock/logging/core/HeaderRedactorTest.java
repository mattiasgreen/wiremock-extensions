package com.github.mattiasgreen.wiremock.logging.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.mattiasgreen.wiremock.logging.WireMockLogEvent;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HeaderRedactorTest {

    @Test
    void shouldRedactSensitiveHeadersCaseInsensitively() {
        Map<String, String> raw = new LinkedHashMap<>();
        raw.put("Authorization", "Bearer eyJhbGciOiJIUzI1NiJ9.secret");
        raw.put("proxy-authorization", "Basic dXNlcjpwYXNz");
        raw.put("Cookie", "SESSIONID=abc123");
        raw.put("SET-COOKIE", "JSESSIONID=xyz789; HttpOnly");
        raw.put("X-Api-Key", "sk-live-99999");
        raw.put("api-key", "ak-12345");
        raw.put("X-Auth-Token", "tok-secret");
        raw.put("Content-Type", "application/json");
        raw.put("X-Correlation-Id", "corr-123");

        Map<String, String> redacted = HeaderRedactor.redactHeaders(raw);

        assertThat(redacted)
                .containsEntry("Authorization", HeaderRedactor.REDACTED)
                .containsEntry("proxy-authorization", HeaderRedactor.REDACTED)
                .containsEntry("Cookie", HeaderRedactor.REDACTED)
                .containsEntry("SET-COOKIE", HeaderRedactor.REDACTED)
                .containsEntry("X-Api-Key", HeaderRedactor.REDACTED)
                .containsEntry("api-key", HeaderRedactor.REDACTED)
                .containsEntry("X-Auth-Token", HeaderRedactor.REDACTED)
                .containsEntry("Content-Type", "application/json")
                .containsEntry("X-Correlation-Id", "corr-123");
    }

    @Test
    void shouldSanitizeMdcValueByStrippingLineBreaksAndCappingLength() {
        String injected = "tenant-1\r\n{\"event\":\"spoofed\"}\u2028line\u2029break";
        String sanitized = HeaderRedactor.sanitizeMdcValue(injected);

        assertThat(sanitized)
                .doesNotContain("\r")
                .doesNotContain("\n")
                .doesNotContain("\u2028")
                .doesNotContain("\u2029")
                .isEqualTo("tenant-1{\"event\":\"spoofed\"}linebreak");

        String oversized = "a".repeat(HeaderRedactor.MAX_MDC_VALUE_LENGTH + 200);
        assertThat(HeaderRedactor.sanitizeMdcValue(oversized)).hasSize(HeaderRedactor.MAX_MDC_VALUE_LENGTH);
        assertThat(HeaderRedactor.sanitizeMdcValue(null)).isEmpty();
    }

    @Test
    void shouldSanitizeJsonLineReplacingAllLineSeparators() {
        String raw = "{\"msg\":\"a\rb\nc\u2028d\u2029e\"}";
        assertThat(HeaderRedactor.sanitizeJsonLine(raw)).isEqualTo("{\"msg\":\"a b c d e\"}");
    }

    @Test
    void shouldBlockReservedTopLevelJsonKeysFromMdcTags() {
        Map<String, String> mdc = new LinkedHashMap<>();
        mdc.put("timestamp", "spoofed-ts");
        mdc.put("event", "spoofed-event");
        mdc.put("trafficType", "spoofed-type");
        mdc.put("traffic_type", "spoofed-type-snake");
        mdc.put("protocol", "spoofed-proto");
        mdc.put("matched", "false");
        mdc.put("status", "200");
        mdc.put("url", "/spoofed");
        mdc.put("method", "DELETE");
        mdc.put("x_correlation_id", "corr-safe\r\n");
        mdc.put("x_corp_region", "eu-north-1");

        Map<String, String> filtered = HeaderRedactor.filterMdcTags(mdc);

        assertThat(filtered)
                .containsOnlyKeys("x_correlation_id", "x_corp_region")
                .containsEntry("x_correlation_id", "corr-safe")
                .containsEntry("x_corp_region", "eu-north-1");

        WireMockLogEvent logEvent = new WireMockLogEvent();
        logEvent.setMdcTags(mdc);
        logEvent.addMdcTag("event", "overwritten");
        assertThat(logEvent.getMdcTags()).containsOnlyKeys("x_correlation_id", "x_corp_region");
    }

    @Test
    void shouldModelMatchOutcomeCleanly() {
        MatchOutcome matched = MatchOutcome.of(true, "id-1", "My Stub");
        assertThat(matched).isInstanceOf(MatchOutcome.Matched.class);
        MatchOutcome.Matched m = (MatchOutcome.Matched) matched;
        assertThat(m.stubId()).isEqualTo("id-1");
        assertThat(m.stubName()).isEqualTo("My Stub");

        MatchOutcome unmatched = MatchOutcome.of(false, null, null);
        assertThat(unmatched).isInstanceOf(MatchOutcome.Unmatched.class);
        assertThat(((MatchOutcome.Unmatched) unmatched).reason()).isEqualTo(MatchOutcome.DEFAULT_UNMATCHED_REASON);
    }
}
