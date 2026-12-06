package com.github.mattiasgreen.wiremock.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpenApiAdminPayloadParserTest {

    private final OpenApiAdminPayloadParser parser = new OpenApiAdminPayloadParser(new ObjectMapper());

    @Test
    @DisplayName("Should treat raw YAML or unwrapped JSON as raw spec with default options")
    void shouldParseRawYamlPayload() {
        String yaml = "openapi: 3.0.3\ninfo:\n  title: Raw\n";

        assertThat(parser.extractSpecContent(yaml)).isEqualTo(yaml);
        OpenApiAdminPayloadParser.ImportPayload payload = parser.parseImportPayload(yaml);
        assertThat(payload.specContent()).isEqualTo(yaml);
        assertThat(payload.options()).isEqualTo(OpenApiStubOptions.defaults());
    }

    @Test
    @DisplayName("Should parse wrapped JSON payload with all option fields and headers")
    void shouldParseWrappedJsonPayloadWithAllOptions() {
        String body =
                """
                {
                  "spec": "openapi: 3.0.3",
                  "options": {
                    "includeOnlySuccessResponses": true,
                    "matchRequiredQueryParams": false,
                    "matchRequiredHeaders": false,
                    "useDefaultValues": false,
                    "useSyntheticExamples": false,
                    "generationMode": "proxy",
                    "proxyBaseUrl": "https://upstream.internal",
                    "targetProject": "Payments",
                    "additionalProxyHeaders": {
                      "X-Api-Key": "k-1",
                      "X-Tenant": "acme"
                    }
                  }
                }
                """;

        assertThat(parser.extractSpecContent(body)).isEqualTo("openapi: 3.0.3");
        OpenApiAdminPayloadParser.ImportPayload payload = parser.parseImportPayload(body);

        assertThat(payload.specContent()).isEqualTo("openapi: 3.0.3");
        assertThat(payload.options().includeOnlySuccessResponses()).isTrue();
        assertThat(payload.options().matchRequiredQueryParams()).isFalse();
        assertThat(payload.options().matchRequiredHeaders()).isFalse();
        assertThat(payload.options().useDefaultValues()).isFalse();
        assertThat(payload.options().useSyntheticExamples()).isFalse();
        assertThat(payload.options().generationMode()).isEqualTo(GenerationMode.PROXY);
        assertThat(payload.options().proxyBaseUrl()).isEqualTo("https://upstream.internal");
        assertThat(payload.options().targetProject()).isEqualTo("Payments");
        assertThat(payload.options().additionalProxyHeaders())
                .containsEntry("X-Api-Key", "k-1")
                .containsEntry("X-Tenant", "acme");
    }

    @Test
    @DisplayName("Should preserve default generationMode when invalid mode string is supplied")
    void shouldIgnoreUnknownGenerationMode() {
        String body =
                """
                {
                  "spec": "openapi: 3.0.3",
                  "options": {
                    "generationMode": "UNKNOWN_MODE"
                  }
                }
                """;

        OpenApiAdminPayloadParser.ImportPayload payload = parser.parseImportPayload(body);
        assertThat(payload.options().generationMode()).isEqualTo(GenerationMode.SYNTHETIC);
    }
}
