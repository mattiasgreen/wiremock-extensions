package com.github.mattiasgreen.wiremock.casual.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.casual.CasualBufferUtils;
import com.github.mattiasgreen.wiremock.casual.CasualCallResult;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.laz.casual.api.buffer.type.fielded.FieldType;
import se.laz.casual.api.flags.ErrorState;

class CasualCoreHardeningTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Test
    @DisplayName("CasualBufferType classifies canonical types accurately without substring false positives")
    void casualBufferTypeClassifiesAccurately() {
        assertThat(CasualBufferType.parse("JSON")).isEqualTo(CasualBufferType.Json.INSTANCE);
        assertThat(CasualBufferType.parse(".json/")).isEqualTo(CasualBufferType.Json.INSTANCE);
        assertThat(CasualBufferType.parse(".json/jscd")).isEqualTo(CasualBufferType.Json.INSTANCE);

        assertThat(CasualBufferType.parse("CSTRING/")).isEqualTo(CasualBufferType.CString.INSTANCE);
        assertThat(CasualBufferType.parse("STRING")).isEqualTo(CasualBufferType.CString.INSTANCE);

        assertThat(CasualBufferType.parse(".FIELDED")).isEqualTo(CasualBufferType.Fielded.INSTANCE);
        assertThat(CasualBufferType.parse("CFIELD/")).isEqualTo(CasualBufferType.Fielded.INSTANCE);
        assertThat(CasualBufferType.parse("FML32")).isEqualTo(CasualBufferType.Fielded.INSTANCE);

        assertThat(CasualBufferType.parse("X_OCTET")).isEqualTo(CasualBufferType.XOctet.INSTANCE);
        assertThat(CasualBufferType.parse(".X_OCTET/")).isEqualTo(CasualBufferType.XOctet.INSTANCE);

        // Must NOT false-positive on arbitrary substrings containing "json" or "field"
        assertThat(CasualBufferType.parse("custom_json_wrapper"))
                .isEqualTo(new CasualBufferType.Custom("custom_json_wrapper"));
        assertThat(CasualBufferType.parse("cornfield_v1")).isEqualTo(new CasualBufferType.Custom("cornfield_v1"));
        assertThat(CasualBufferType.parse("my_cstring_ext")).isEqualTo(new CasualBufferType.Custom("my_cstring_ext"));

        assertThatThrownBy(() -> CasualBufferType.parse("   ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("CasualEndpointUri parses and validates casual:// URIs without java.net.URI")
    void casualEndpointUriParsesAndValidates() {
        CasualEndpointUri uri = CasualEndpointUri.parse("casual://127.0.0.1:7772");
        assertThat(uri.host()).isEqualTo("127.0.0.1");
        assertThat(uri.port()).isEqualTo(7772);
        assertThat(uri.toUriString()).isEqualTo("casual://127.0.0.1:7772");

        CasualEndpointUri ipv6 = CasualEndpointUri.parse("casual://[::1]:8888/");
        assertThat(ipv6.host()).isEqualTo("::1");
        assertThat(ipv6.port()).isEqualTo(8888);
        assertThat(ipv6.toUriString()).isEqualTo("casual://[::1]:8888");

        CasualEndpointUri flexHostOnly = CasualEndpointUri.parseFlexible("casual-backend.local", 7772);
        assertThat(flexHostOnly).isEqualTo(new CasualEndpointUri("casual-backend.local", 7772));

        CasualEndpointUri flexHostPort = CasualEndpointUri.parseFlexible("10.0.0.5:9001", 7772);
        assertThat(flexHostPort).isEqualTo(new CasualEndpointUri("10.0.0.5", 9001));

        assertThatThrownBy(() -> CasualEndpointUri.parse("http://localhost:7772"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CasualEndpointUri.parse("casual://localhost"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CasualEndpointUri.parse("casual://localhost:0"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CasualEndpointUri.parse("casual://localhost:65536"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CasualEndpointUri.parse("casual:// :7772"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CasualEndpointUri.parse("casual://host name:7772"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("CasualCallResult.getBytes preserves UTF-8 for CSTRING/JSON even when text is valid Base64")
    void casualCallResultGetBytesDoesNotCorruptCStringPayloads() {
        CasualCallResult cstringTest =
                new CasualCallResult("echoSvc", ErrorState.OK, 0, UUID.randomUUID(), "CSTRING/", "test", 5L);
        assertThat(cstringTest.getBytes()).isEqualTo("test".getBytes(StandardCharsets.UTF_8));

        CasualCallResult cstringAaaa =
                new CasualCallResult("echoSvc", ErrorState.OK, 0, UUID.randomUUID(), "CSTRING/", "AAAA", 5L);
        assertThat(cstringAaaa.getBytes()).isEqualTo("AAAA".getBytes(StandardCharsets.UTF_8));

        CasualCallResult jsonAaaa =
                new CasualCallResult("jsonSvc", ErrorState.OK, 0, UUID.randomUUID(), "JSON", "AAAA", 5L);
        assertThat(jsonAaaa.getBytes()).isEqualTo("AAAA".getBytes(StandardCharsets.UTF_8));

        byte[] rawBinary = new byte[] {0x00, 0x01, (byte) 0xFE, (byte) 0xFF};
        CasualCallResult binaryResult = new CasualCallResult(
                "binSvc",
                ErrorState.OK,
                0,
                UUID.randomUUID(),
                "X_OCTET",
                Base64.getEncoder().encodeToString(rawBinary),
                5L);
        assertThat(binaryResult.getBytes()).isEqualTo(rawBinary);
    }

    @Test
    @DisplayName("PseudoJsonParser throws IllegalArgumentException when nesting exceeds MAX_DEPTH")
    void pseudoJsonParserGuardsMaxRecursionDepth() {
        StringBuilder deepObject = new StringBuilder();
        for (int i = 0; i <= PseudoJsonParser.MAX_DEPTH + 1; i++) {
            deepObject.append("{a=");
        }
        deepObject.append("1");
        for (int i = 0; i <= PseudoJsonParser.MAX_DEPTH + 1; i++) {
            deepObject.append("}");
        }

        String deepInput = deepObject.toString();
        assertThatThrownBy(() -> PseudoJsonParser.parse(deepInput))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum depth");

        StringBuilder deepArray = new StringBuilder();
        for (int i = 0; i <= PseudoJsonParser.MAX_DEPTH + 1; i++) {
            deepArray.append('[');
        }
        for (int i = 0; i <= PseudoJsonParser.MAX_DEPTH + 1; i++) {
            deepArray.append(']');
        }
        String deepArrayInput = deepArray.toString();
        assertThatThrownBy(() -> PseudoJsonParser.parse(deepArrayInput))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum depth");
    }

    @Test
    @DisplayName(
            "CasualCodecRules.decodeFieldValue rejects truncated fixed-width buffers with IllegalArgumentException")
    void decodeFieldValueRejectsTruncatedBuffers() {
        assertThatThrownBy(() -> CasualCodecRules.decodeFieldValue(
                        FieldType.CASUAL_FIELD_SHORT, new byte[] {0x01}, StandardCharsets.UTF_8))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Truncated");

        assertThatThrownBy(() -> CasualCodecRules.decodeFieldValue(
                        FieldType.CASUAL_FIELD_LONG, new byte[] {1, 2, 3, 4}, StandardCharsets.UTF_8))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Truncated");

        assertThatThrownBy(() -> CasualCodecRules.decodeFieldValue(
                        FieldType.CASUAL_FIELD_CHAR, new byte[0], StandardCharsets.UTF_8))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Truncated");

        assertThatThrownBy(() -> CasualCodecRules.decodeFieldValue(
                        FieldType.CASUAL_FIELD_FLOAT, new byte[] {1, 2}, StandardCharsets.UTF_8))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Truncated");

        assertThatThrownBy(() -> CasualCodecRules.decodeFieldValue(
                        FieldType.CASUAL_FIELD_DOUBLE, new byte[] {1, 2, 3, 4, 5, 6, 7}, StandardCharsets.UTF_8))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Truncated");

        byte[] validShort = ByteBuffer.allocate(2).putShort((short) 42).array();
        assertThat(CasualCodecRules.decodeFieldValue(FieldType.CASUAL_FIELD_SHORT, validShort, StandardCharsets.UTF_8))
                .isEqualTo((short) 42);
    }

    @Test
    @DisplayName("HexCodec guards negative maxBytes and supports strict hex validation")
    void hexCodecGuardsNegativeMaxBytesAndValidatesStrictHex() {
        byte[] sample = new byte[] {0x0A, 0x0B};

        assertThatThrownBy(() -> HexCodec.toCanonicalHexDump(sample, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HexCodec.toHexDump(sample, -5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CasualBufferUtils.toCanonicalHexDump(sample, -1))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(HexCodec.fromHexStrict("0A0bFF")).isEqualTo(new byte[] {0x0A, 0x0B, (byte) 0xFF});
        assertThatThrownBy(() -> HexCodec.fromHexStrict("0A0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HexCodec.fromHexStrict("0A GG")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("CasualCodecRules.formatJsonError escapes quotes, backslashes, newlines, and control chars")
    void formatJsonErrorEscapesControlCharsProperly() throws Exception {
        String tricky = "Bad input: \"quote\" \\ path\nline2\r\t\u0001end";
        String json = CasualCodecRules.formatJsonError(tricky);
        JsonNode parsed = OBJECT_MAPPER.readTree(json);
        assertThat(parsed.get("error").asText()).isEqualTo(tricky);
    }
}
