package com.github.mattiasgreen.wiremock.netem.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import org.junit.jupiter.api.Test;

class TcpNetEmAdminEndpointTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void errorResponseHandlesNullMessageWithoutNpe() throws Exception {
        ResponseDefinition resp = TcpNetEmAdminEndpoint.errorResponse(500, null);
        assertThat(resp.getStatus()).isEqualTo(500);
        JsonNode node = MAPPER.readTree(resp.getBody());
        assertThat(node.get("error").asText()).isEqualTo("Unexpected error");
    }

    @Test
    void errorResponseSafelyEscapesQuotesBackslashesAndNewlines() throws Exception {
        String tricky = "bad \"quoted\" \\path\nline2\rline3";
        ResponseDefinition resp = TcpNetEmAdminEndpoint.errorResponse(400, tricky);
        assertThat(resp.getStatus()).isEqualTo(400);
        JsonNode node = MAPPER.readTree(resp.getBody());
        assertThat(node.get("error").asText()).isEqualTo(tricky);
    }
}
