package com.github.mattiasgreen.wiremock.logging.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class LogbackDirectiveParserTest {

    @Test
    void shouldParseValidSpecWithQuotesAndUnsetDirectives() {
        List<LogLevelDirective> directives =
                LogbackDirectiveParser.parseSpec("\"root=info, com.example=TRACE, se.laz.casual=INHERITED\"");

        assertThat(directives)
                .containsExactly(
                        new LogLevelDirective.SetLevel("ROOT", "INFO"),
                        new LogLevelDirective.SetLevel("com.example", "TRACE"),
                        new LogLevelDirective.UnsetLevel("se.laz.casual"));
    }

    @Test
    void shouldStripSingleOrDoubleQuotes() {
        assertThat(LogbackDirectiveParser.stripQuotes(" 'com.example=DEBUG' ")).isEqualTo("com.example=DEBUG");
        assertThat(LogbackDirectiveParser.stripQuotes("\"com.example=WARN\"")).isEqualTo("com.example=WARN");
        assertThat(LogbackDirectiveParser.stripQuotes(null)).isNull();
    }

    @Test
    void shouldSanitizeDynamicTokensInErrorMessages() {
        assertThatThrownBy(() -> LogbackDirectiveParser.parseDirective("com.example=BOGUS\r\nFAKE_LOG"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported log level 'BOGUS  FAKE_LOG'")
                .hasMessageNotContaining("\r")
                .hasMessageNotContaining("\n");

        assertThatThrownBy(() -> LogbackDirectiveParser.parseDirective("bad\nentry"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("\n");
    }

    @Test
    void shouldRejectRootUnsetAndEmptySpecs() {
        assertThatThrownBy(() -> LogbackDirectiveParser.parseDirective("ROOT=NULL"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ROOT logger level cannot be set to NULL");

        assertThatThrownBy(() -> LogbackDirectiveParser.parseSpec("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be empty");

        assertThatThrownBy(() -> LogbackDirectiveParser.parseSpec("com.a=INFO,,com.b=DEBUG"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty entry");
    }
}
