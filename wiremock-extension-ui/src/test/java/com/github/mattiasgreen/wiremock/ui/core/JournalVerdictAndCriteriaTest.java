package com.github.mattiasgreen.wiremock.ui.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class JournalVerdictAndCriteriaTest {

    @Test
    @DisplayName("JournalVerdict.parse handles canonical keys, all/blank sentinels, and case-insensitivity")
    void shouldParseJournalVerdicts() {
        assertThat(JournalVerdict.parse("stub")).contains(JournalVerdict.STUB);
        assertThat(JournalVerdict.parse("  PROXIED ")).contains(JournalVerdict.PROXIED);
        assertThat(JournalVerdict.parse("Unmatched")).contains(JournalVerdict.UNMATCHED);
        assertThat(JournalVerdict.parse("all")).isEmpty();
        assertThat(JournalVerdict.parse("ALL")).isEmpty();
        assertThat(JournalVerdict.parse("")).isEmpty();
        assertThat(JournalVerdict.parse("   ")).isEmpty();
        assertThat(JournalVerdict.parse(null)).isEmpty();
        assertThat(JournalVerdict.parse("unknown")).isEmpty();
    }

    @Test
    @DisplayName("JournalVerdict.resolveFilter collapses contradictory (verdict, unmatchedOnly) products")
    void shouldResolveLegacyVerdictAndUnmatchedFlag() {
        assertThat(JournalVerdict.resolveFilter("stub", true)).contains(JournalVerdict.UNMATCHED);
        assertThat(JournalVerdict.resolveFilter("all", true)).contains(JournalVerdict.UNMATCHED);
        assertThat(JournalVerdict.resolveFilter(null, true)).contains(JournalVerdict.UNMATCHED);
        assertThat(JournalVerdict.resolveFilter("proxied", false)).contains(JournalVerdict.PROXIED);
        assertThat(JournalVerdict.resolveFilter("all", false)).isEmpty();
    }

    @Test
    @DisplayName("JournalVerdict.fromClassifiedKey and matchesQueryToken map all wire keys")
    void shouldClassifyAndMatchTokens() {
        assertThat(JournalVerdict.fromClassifiedKey("proxied")).isEqualTo(JournalVerdict.PROXIED);
        assertThat(JournalVerdict.fromClassifiedKey("stub")).isEqualTo(JournalVerdict.STUB);
        assertThat(JournalVerdict.fromClassifiedKey("unmatched")).isEqualTo(JournalVerdict.UNMATCHED);
        assertThat(JournalVerdict.fromClassifiedKey(null)).isEqualTo(JournalVerdict.UNMATCHED);
        assertThat(JournalVerdict.PROXIED.matchesQueryToken("prox")).isTrue();
        assertThat(JournalVerdict.STUB.matchesQueryToken("prox")).isFalse();
    }

    @Test
    @DisplayName("JournalFilterCriteria clamps limits and evaluates time, verdict, and status predicates")
    void shouldEvaluateJournalFilterCriteria() {
        Instant t1 = Instant.parse("2026-01-01T10:00:00Z");
        Instant t2 = Instant.parse("2026-01-01T12:00:00Z");

        JournalFilterCriteria criteria = JournalFilterCriteria.of("  orders  ", JournalVerdict.STUB, 200, t1, t2, 5000);

        assertThat(criteria.query()).isEqualTo("orders");
        assertThat(criteria.hasQuery()).isTrue();
        assertThat(criteria.limit()).isEqualTo(JournalFilterCriteria.MAX_LIMIT);
        assertThat(criteria.matchesVerdict(JournalVerdict.STUB)).isTrue();
        assertThat(criteria.matchesVerdict(JournalVerdict.PROXIED)).isFalse();
        assertThat(criteria.matchesStatus(200)).isTrue();
        assertThat(criteria.matchesStatus(404)).isFalse();
        assertThat(criteria.matchesTimeRange(t1)).isTrue();
        assertThat(criteria.matchesTimeRange(t2)).isTrue();
        assertThat(criteria.matchesTimeRange(t1.minusSeconds(1))).isFalse();
        assertThat(criteria.matchesTimeRange(t2.plusSeconds(1))).isFalse();
        assertThat(criteria.matchesTimeRange(null)).isTrue();
    }

    @Test
    @DisplayName("JournalFilterCriteria parses limits, optional integers, and ISO/epoch instants")
    void shouldParseEdgeQueryValues() {
        assertThat(JournalFilterCriteria.clampLimit(0)).isEqualTo(JournalFilterCriteria.DEFAULT_LIMIT);
        assertThat(JournalFilterCriteria.clampLimit(-5)).isEqualTo(JournalFilterCriteria.DEFAULT_LIMIT);
        assertThat(JournalFilterCriteria.clampLimit(9999)).isEqualTo(JournalFilterCriteria.MAX_LIMIT);
        assertThat(JournalFilterCriteria.parseLimit("25")).isEqualTo(25);
        assertThat(JournalFilterCriteria.parseLimit("bad")).isEqualTo(JournalFilterCriteria.DEFAULT_LIMIT);
        assertThat(JournalFilterCriteria.parseOptionalInt("404")).contains(404);
        assertThat(JournalFilterCriteria.parseOptionalInt("nope")).isEmpty();
        assertThat(JournalFilterCriteria.parseInstant("2026-01-01T00:00:00Z"))
                .contains(Instant.parse("2026-01-01T00:00:00Z"));
        assertThat(JournalFilterCriteria.parseInstant("1700000000000")).contains(Instant.ofEpochMilli(1700000000000L));
        assertThat(JournalFilterCriteria.parseInstant("invalid")).isEmpty();
    }

    @Test
    @DisplayName("JournalQueryToken parses source prefixes and free-text tokens")
    void shouldParseQueryTokens() {
        assertThat(JournalQueryToken.parse("src:10.0.0.1")).isEqualTo(new JournalQueryToken.SourceAny("10.0.0.1"));
        assertThat(JournalQueryToken.parse("src=app-01")).isEqualTo(new JournalQueryToken.SourceAny("app-01"));
        assertThat(JournalQueryToken.parse("source:10.0.0.2")).isEqualTo(new JournalQueryToken.SourceAny("10.0.0.2"));
        assertThat(JournalQueryToken.parse("source=app-02")).isEqualTo(new JournalQueryToken.SourceAny("app-02"));
        assertThat(JournalQueryToken.parse("ip:127.0.0.1")).isEqualTo(new JournalQueryToken.SourceIp("127.0.0.1"));
        assertThat(JournalQueryToken.parse("ip=127.0.0.2")).isEqualTo(new JournalQueryToken.SourceIp("127.0.0.2"));
        assertThat(JournalQueryToken.parse("host:billing")).isEqualTo(new JournalQueryToken.SourceHost("billing"));
        assertThat(JournalQueryToken.parse("host=checkout")).isEqualTo(new JournalQueryToken.SourceHost("checkout"));
        assertThat(JournalQueryToken.parse("orders")).isEqualTo(new JournalQueryToken.FreeText("orders"));
    }
}
