package com.github.mattiasgreen.wiremock.casual;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.casual.core.CasualCodecRules;
import com.github.mattiasgreen.wiremock.casual.core.CasualMediationRules;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.buffer.type.fielded.Constants;
import se.laz.casual.api.buffer.type.fielded.FieldType;
import se.laz.casual.api.buffer.type.fielded.json.CasualField;
import se.laz.casual.api.buffer.type.fielded.json.CasualFieldedLookup;

/**
 * Package-private FML32 (.FIELDED / CFIELD/) binary-to-JSON and JSON-to-binary codec adapter.
 */
final class CasualFieldedBufferCodec {

    private static final Logger LOG = LoggerFactory.getLogger(CasualFieldedBufferCodec.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private CasualFieldedBufferCodec() {}

    static String extractFieldedPayload(byte[] bytes, Charset effectiveCharset) {
        if (bytes.length == 0) {
            return "{}";
        }
        try {
            Map<String, Object> jsonMap = decodeFieldedBufferToJsonMap(bytes, effectiveCharset);
            if (!jsonMap.isEmpty()) {
                return OBJECT_MAPPER.writeValueAsString(jsonMap);
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug(
                    "[CASUAL-FIELDED-DECODE-FAIL] Failed to decode fielded buffer, falling back to Base64: {}",
                    e.getMessage() != null ? CasualMediationRules.sanitizeLogValue(e.getMessage()) : "unknown");
        }
        return Base64.getEncoder().encodeToString(bytes);
    }

    static byte[] encodeJsonToFieldedBytes(String trimmedJson, Charset effectiveCharset) throws IOException {
        Map<?, ?> jsonMap = OBJECT_MAPPER.readValue(trimmedJson, Map.class);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (Map.Entry<?, ?> entry : jsonMap.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            Optional<ResolvedField> resolved =
                    resolveFieldForEncoding(String.valueOf(entry.getKey()).trim());
            if (resolved.isPresent()) {
                writeFieldValueOrList(baos, resolved.get(), entry.getValue(), effectiveCharset);
            }
        }
        return baos.toByteArray();
    }

    private record ResolvedField(String name, long realId, FieldType type) {}

    private static Map<String, Object> decodeFieldedBufferToJsonMap(byte[] bytes, Charset effectiveCharset) {
        Map<String, List<Object>> multiMap = new LinkedHashMap<>();
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        int currentIndex = 0;

        while (currentIndex + 16 <= bytes.length) {
            long realFieldId = buf.getLong(currentIndex);
            long fieldSizeLong = buf.getLong(currentIndex + 8);
            currentIndex += 16;
            if (fieldSizeLong < 0 || fieldSizeLong > (bytes.length - currentIndex)) {
                throw new IllegalArgumentException("Invalid fielded buffer size: " + fieldSizeLong);
            }
            byte[] fieldData = new byte[(int) fieldSizeLong];
            buf.position(currentIndex);
            buf.get(fieldData);
            currentIndex += fieldData.length;

            ResolvedField field = resolveFieldDescriptor(realFieldId);
            Object value = decodeFieldValueWithJsonUnnesting(field.type(), fieldData, effectiveCharset);
            multiMap.computeIfAbsent(field.name(), k -> new ArrayList<>()).add(value);
        }
        return flattenMultiMap(multiMap);
    }

    private static ResolvedField resolveFieldDescriptor(long realFieldId) {
        Optional<CasualField> fieldOpt = lookupFieldById(realFieldId);
        if (fieldOpt.isPresent()) {
            CasualField cf = fieldOpt.get();
            return new ResolvedField(cf.getName(), realFieldId, cf.getType());
        }
        int typeVal = (int) (realFieldId / Constants.CASUAL_FIELD_TYPE_BASE);
        return new ResolvedField(
                CasualCodecRules.FIELD_KEY_PREFIX + realFieldId, realFieldId, FieldType.unmarshall(typeVal));
    }

    private static Optional<CasualField> lookupFieldById(long realFieldId) {
        if (!CasualFieldTableLoader.isFieldTableAvailable()) {
            return Optional.empty();
        }
        try {
            return CasualFieldedLookup.forRealId(realFieldId);
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private static Object decodeFieldValueWithJsonUnnesting(FieldType type, byte[] data, Charset charset) {
        if (type == FieldType.CASUAL_FIELD_BINARY) {
            Object parsedJson = tryParseJsonPayload(data, charset);
            return parsedJson != null ? parsedJson : Base64.getEncoder().encodeToString(data);
        }
        return CasualCodecRules.decodeFieldValue(type, data, charset);
    }

    private static Map<String, Object> flattenMultiMap(Map<String, List<Object>> multiMap) {
        Map<String, Object> jsonMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<Object>> entry : multiMap.entrySet()) {
            List<Object> list = entry.getValue();
            jsonMap.put(entry.getKey(), list.size() == 1 ? list.get(0) : list);
        }
        return jsonMap;
    }

    private static Optional<ResolvedField> resolveFieldForEncoding(String key) {
        Optional<Long> schemaLessId = CasualCodecRules.parseSchemaLessFieldId(key);
        if (schemaLessId.isPresent()) {
            try {
                long realId = schemaLessId.get();
                FieldType type = FieldType.unmarshall((int) (realId / Constants.CASUAL_FIELD_TYPE_BASE));
                return Optional.of(new ResolvedField(key, realId, type));
            } catch (IllegalArgumentException e) {
                LOG.warn(
                        "[CASUAL-FIELDED-UNKNOWN] Field [{}] has invalid numeric ID or type. Skipping.",
                        CasualMediationRules.sanitizeLogValue(key));
                return Optional.empty();
            }
        }
        if (CasualFieldTableLoader.isFieldTableAvailable()) {
            Optional<CasualField> fieldOpt = CasualFieldedLookup.forName(key);
            if (fieldOpt.isPresent()) {
                CasualField cf = fieldOpt.get();
                return Optional.of(new ResolvedField(key, cf.getRealId(), cf.getType()));
            }
        }
        LOG.warn(
                "[CASUAL-FIELDED-UNKNOWN] Field [{}] not recognized. Skipping.",
                CasualMediationRules.sanitizeLogValue(key));
        return Optional.empty();
    }

    private static void writeFieldValueOrList(
            ByteArrayOutputStream baos, ResolvedField field, Object val, Charset charset) throws IOException {
        if (val instanceof List<?> list) {
            for (Object item : list) {
                writeFieldItem(baos, field.realId(), field.type(), item, charset);
            }
            return;
        }
        writeFieldItem(baos, field.realId(), field.type(), val, charset);
    }

    private static void writeFieldItem(
            ByteArrayOutputStream baos, long realFieldId, FieldType fieldType, Object val, Charset effectiveCharset)
            throws IOException {
        if (val == null) {
            return;
        }
        byte[] valueBytes = encodeFieldValueBytes(fieldType, val, effectiveCharset);
        ByteBuffer header = ByteBuffer.allocate(16 + valueBytes.length);
        header.putLong(realFieldId);
        header.putLong(valueBytes.length);
        header.put(valueBytes);
        baos.write(header.array());
    }

    private static byte[] encodeFieldValueBytes(FieldType fieldType, Object val, Charset effectiveCharset)
            throws IOException {
        if (fieldType == FieldType.CASUAL_FIELD_STRING) {
            String s = (val instanceof Map || val instanceof List)
                    ? OBJECT_MAPPER.writeValueAsString(val)
                    : String.valueOf(val);
            return CasualCodecRules.encodeNullTerminatedString(s, effectiveCharset);
        }
        if (fieldType == FieldType.CASUAL_FIELD_BINARY) {
            return encodeBinaryFieldValue(val, effectiveCharset);
        }
        return CasualCodecRules.encodeNumericOrCharFieldValue(fieldType, val);
    }

    private static byte[] encodeBinaryFieldValue(Object val, Charset effectiveCharset) throws IOException {
        if (val instanceof byte[] b) {
            return b;
        }
        if (val instanceof String s) {
            try {
                return Base64.getDecoder().decode(s.trim());
            } catch (IllegalArgumentException ignored) {
                return s.getBytes(effectiveCharset);
            }
        }
        if (val instanceof Map || val instanceof List) {
            return OBJECT_MAPPER.writeValueAsString(val).getBytes(effectiveCharset);
        }
        return String.valueOf(val).getBytes(effectiveCharset);
    }

    private static Object tryParseJsonPayload(byte[] bytes, Charset charset) {
        if (bytes.length == 0) {
            return null;
        }
        Charset effectiveCharset = CasualBufferUtils.guessCharset(bytes, charset);
        String str = new String(bytes, effectiveCharset).trim();
        Object direct = tryParseJsonOrPseudoJson(str);
        return direct != null ? direct : tryParseBase64EncodedJson(str, effectiveCharset);
    }

    private static Object tryParseJsonOrPseudoJson(String str) {
        if (!looksLikeJsonStructure(str)) {
            return null;
        }
        try {
            return OBJECT_MAPPER.readValue(str, Object.class);
        } catch (IOException ignored) {
            try {
                return CasualBufferUtils.tryParsePseudoJson(str);
            } catch (IllegalArgumentException depthExceeded) {
                return null;
            }
        }
    }

    private static Object tryParseBase64EncodedJson(String str, Charset fallbackCharset) {
        try {
            byte[] decoded = Base64.getDecoder().decode(str);
            String decodedStr = new String(decoded, CasualBufferUtils.guessCharset(decoded, fallbackCharset)).trim();
            return tryParseJsonOrPseudoJson(decodedStr);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean looksLikeJsonStructure(String str) {
        return (str.startsWith("{") && str.endsWith("}")) || (str.startsWith("[") && str.endsWith("]"));
    }
}
