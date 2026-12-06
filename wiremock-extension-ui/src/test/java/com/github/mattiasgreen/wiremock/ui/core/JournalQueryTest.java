package com.github.mattiasgreen.wiremock.ui.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class JournalQueryTest {

    @Test
    void parsesFilterCriteriaWithDefaultsAndClamping() {
        JournalQuery.FilterCriteria defaults =
                JournalQuery.FilterCriteria.parse(null, "  ", null, "bad", "not-a-date", "", "invalid");
        assertThat(defaults.query()).isEmpty();
        assertThat(defaults.verdict()).isEqualTo("all");
        assertThat(defaults.unmatchedOnly()).isFalse();
        assertThat(defaults.status()).isNull();
        assertThat(defaults.since()).isNull();
        assertThat(defaults.until()).isNull();
        assertThat(defaults.limit()).isEqualTo(100);

        Instant t1 = Instant.parse("2026-01-01T10:00:00Z");
        Instant t2 = Instant.ofEpochMilli(1700000000000L);
        JournalQuery.FilterCriteria parsed = JournalQuery.FilterCriteria.parse(
                "POST", " PROXIED ", "true", "201", t1.toString(), String.valueOf(t2.toEpochMilli()), "5000");
        assertThat(parsed.query()).isEqualTo("POST");
        assertThat(parsed.verdict()).isEqualTo("proxied");
        assertThat(parsed.unmatchedOnly()).isTrue();
        assertThat(parsed.status()).isEqualTo(201);
        assertThat(parsed.since()).isEqualTo(t1);
        assertThat(parsed.until()).isEqualTo(t2);
        assertThat(parsed.limit()).isEqualTo(1000);

        assertThat(JournalQuery.parseLimit("-5")).isEqualTo(1);
        assertThat(JournalQuery.clampLimit(0)).isEqualTo(100);
        assertThat(JournalQuery.clampLimit(1)).isEqualTo(1);
        assertThat(JournalQuery.clampLimit(1001)).isEqualTo(1000);
    }

    @Test
    void classifiesVerdictsInPrecedenceOrder() {
        assertThat(JournalQuery.classifyVerdict(true, false, true)).isEqualTo("stateful");
        assertThat(JournalQuery.classifyVerdict(false, false, true)).isEqualTo("unmatched");
        assertThat(JournalQuery.classifyVerdict(false, true, true)).isEqualTo("proxied");
        assertThat(JournalQuery.classifyVerdict(false, true, false)).isEqualTo("stub");
    }

    @Test
    void evaluatesCriteriaAcrossTimeVerdictUnmatchedAndStatus() {
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        Instant t1 = Instant.parse("2026-01-01T10:05:00Z");
        Instant t2 = Instant.parse("2026-01-01T10:10:00Z");

        JournalQuery.FilterCriteria criteria = new JournalQuery.FilterCriteria("", "stub", false, 200, t0, t2, 50);

        assertThat(JournalQuery.matchesCriteria(t1, "stub", 200, criteria)).isTrue();
        assertThat(JournalQuery.matchesCriteria(t0, "stub", 200, criteria)).isTrue();
        assertThat(JournalQuery.matchesCriteria(t2, "stub", 200, criteria)).isTrue();
        assertThat(JournalQuery.matchesCriteria(null, "stub", 200, criteria)).isTrue();
        assertThat(JournalQuery.matchesCriteria(t0.minusSeconds(1), "stub", 200, criteria))
                .isFalse();
        assertThat(JournalQuery.matchesCriteria(t2.plusSeconds(1), "stub", 200, criteria))
                .isFalse();
        assertThat(JournalQuery.matchesCriteria(t1, "proxied", 200, criteria)).isFalse();
        assertThat(JournalQuery.matchesCriteria(t1, "stub", 404, criteria)).isFalse();

        JournalQuery.FilterCriteria unmatchedOnly =
                new JournalQuery.FilterCriteria("", "all", true, null, null, null, 50);
        assertThat(JournalQuery.matchesCriteria(t1, "unmatched", 404, unmatchedOnly))
                .isTrue();
        assertThat(JournalQuery.matchesCriteria(t1, "stub", 200, unmatchedOnly)).isFalse();
    }

    @Test
    void evaluatesBooleanExpressions() {
        assertThat(JournalQuery.evaluateExpression(null, t -> false)).isTrue();
        assertThat(JournalQuery.evaluateExpression("   ", t -> false)).isTrue();
        assertThat(JournalQuery.evaluateExpression("foo AND bar", t -> t.equals("foo") || t.equals("bar")))
                .isTrue();
        assertThat(JournalQuery.evaluateExpression("foo AND bar", t -> t.equals("foo")))
                .isFalse();
        assertThat(JournalQuery.evaluateExpression("foo OR bar", t -> t.equals("bar")))
                .isTrue();
        assertThat(JournalQuery.evaluateExpression("foo OR bar", t -> t.equals("baz")))
                .isFalse();
        assertThat(JournalQuery.evaluateExpression("foo   bar", t -> t.equals("foo") || t.equals("bar")))
                .isTrue();
        assertThat(JournalQuery.evaluateExpression("OR foo AND ", t -> t.equals("foo")))
                .isTrue();
    }

    @Test
    void matchesShallowSnapshotAttributes() {
        JournalQuery.SearchSnapshot httpSnap = new JournalQuery.SearchSnapshot(
                "POST", "/api/orders/42", 201, "stub", "Create Order", "CORR-777", "svc-pay", null, "Order#42");

        assertThat(JournalQuery.matchesShallowTerm(null, "post")).isFalse();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, null)).isFalse();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "post")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "/api/orders")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "201")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "stub")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "create order")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "corr-777")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "svc-pay")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "order#42")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "casual")).isFalse();
        assertThat(JournalQuery.matchesShallowTerm(httpSnap, "missing")).isFalse();

        JournalQuery.SearchSnapshot casualSnap = new JournalQuery.SearchSnapshot(
                "POST", "/__casual/services/ECHO", 500, "stub", null, null, null, "TPESVCFAIL", null);
        assertThat(JournalQuery.matchesShallowTerm(casualSnap, "casual")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(casualSnap, "tpesvcfail")).isTrue();
        assertThat(JournalQuery.matchesShallowTerm(casualSnap, "unknown")).isFalse();
    }
}
