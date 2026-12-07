package com.github.mattiasgreen.wiremock.journal.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.mattiasgreen.wiremock.journal.engine.JournalConfig;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ClusterClassifierAndTokenizerTest {

    @Test
    void classifiesProxyAndLocalTrafficIntoCanonicalKeys() {
        ClusterClassifier.TrafficInput httpProxy = new ClusterClassifier.TrafficInput(
                true,
                Optional.of("https://api.partner.example/v2/orders/123"),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.of("/orders"),
                Optional.of("POST"));
        assertThat(ClusterClassifier.classify(httpProxy).toKey()).isEqualTo("proxy:api.partner.example/v2");

        ClusterClassifier.TrafficInput badProxy = new ClusterClassifier.TrafficInput(
                true,
                Optional.of("not a valid uri :::"),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
        assertThat(ClusterClassifier.classify(badProxy).toKey()).isEqualTo("proxy:generic");

        ClusterClassifier.TrafficInput casualStub = new ClusterClassifier.TrafficInput(
                false,
                Optional.empty(),
                Optional.empty(),
                Optional.of("BILLING_SVC"),
                Optional.empty(),
                Optional.empty(),
                Optional.of("/casual"),
                Optional.of("POST"));
        assertThat(ClusterClassifier.classify(casualStub).toKey()).isEqualTo("casual-stub:BILLING_SVC");
    }

    @Test
    void tokenizerPlansQueriesAndEvaluatesCompleteness() {
        assertThat(SearchTokenizer.planQuery("   ")).isInstanceOf(SearchTokenizer.QueryPlan.EmptyQuery.class);
        assertThat(SearchTokenizer.planQuery("ab")).isInstanceOf(SearchTokenizer.QueryPlan.FallbackRequired.class);
        assertThat(SearchTokenizer.planQuery("CASE-1234 order"))
                .isEqualTo(new SearchTokenizer.QueryPlan.IndexedTokens(List.of("case-1234", "order")));

        assertThat(SearchTokenizer.evaluateEventToken("case", Set.of("case-1234"), true))
                .isInstanceOf(SearchTokenizer.TokenMatchDecision.Hit.class);
        assertThat(SearchTokenizer.evaluateEventToken("absent", Set.of("case-1234"), true))
                .isInstanceOf(SearchTokenizer.TokenMatchDecision.DefiniteMiss.class);
        assertThat(SearchTokenizer.evaluateEventToken("absent", Set.of("case-1234"), false))
                .isInstanceOf(SearchTokenizer.TokenMatchDecision.Undecidable.class);

        SearchTokenizer.ExtractionResult oversized = SearchTokenizer.extractFromSegments(List.of("hello world"), true);
        assertThat(oversized.complete()).isFalse();
        assertThat(oversized.tokens()).contains("hello", "world");
    }

    @Test
    void configParserAndJournalConfigEnforceInvariants() {
        assertThat(JournalConfigParser.parseBoolean(Optional.of("false"), Optional.of("true"), true))
                .isFalse();
        assertThat(JournalConfigParser.parsePositiveInt(Optional.of("invalid"), Optional.of("12"), 64))
                .isEqualTo(12);
        assertThat(JournalConfigParser.parseNonNegativeMbToBytes(Optional.of("-5"), Optional.empty(), 256L))
                .isEqualTo(256L * 1024L * 1024L);
        assertThat(JournalConfigParser.sanitizeLogMessage("line1\r\nline2")).isEqualTo("line1  line2");

        assertThatThrownBy(() -> new JournalConfig(true, true, 0, 20, 32_768, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JournalConfig(true, true, 16, 0, 32_768, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JournalConfig(true, true, 16, 20, 128, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JournalConfig(true, true, 16, 20, 32_768, -1L, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JournalConfig(true, true, 16, 20, 32_768, 0L, -1L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
