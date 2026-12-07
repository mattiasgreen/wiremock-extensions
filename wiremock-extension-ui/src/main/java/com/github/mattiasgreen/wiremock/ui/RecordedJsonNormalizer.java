package com.github.mattiasgreen.wiremock.ui;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ValueNode;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecycleRules;
import java.io.IOException;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Package-private JSON normalization, Base64 unfolding, leaf-path extraction, and volatile-field
 * pruning helper for {@link RecordedStubConverter}.
 */
final class RecordedJsonNormalizer {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private RecordedJsonNormalizer() {}

    static JsonNode tryParseAndNormalizeJson(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        try {
            JsonNode node = OBJECT_MAPPER.readTree(bytes);
            if (node != null && node.isContainerNode()) {
                return deepUnfoldBase64(node);
            }
            return null;
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    static String prettyPrintOrRaw(JsonNode node) {
        return prettyPrintOrFallback(node, node.toString());
    }

    static String prettyPrintOrFallback(JsonNode node, String fallback) {
        try {
            return OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return fallback;
        }
    }

    static void collectLeafPaths(
            JsonNode node,
            String path,
            String key,
            RecordedStubConverter.SnapshotOptions options,
            List<RecordedStubConverter.LeafPath> leaves) {
        if (key != null && !key.isEmpty() && options.isExcluded(path, key)) {
            return;
        }
        if (node == null || node.isNull()) {
            leaves.add(new RecordedStubConverter.LeafPath(path, "null"));
        } else if (node instanceof ValueNode vn) {
            leaves.add(new RecordedStubConverter.LeafPath(path, vn.asText()));
        } else if (node instanceof ArrayNode arr) {
            collectArrayLeaves(arr, path, options, leaves);
        } else if (node instanceof ObjectNode obj) {
            collectObjectLeaves(obj, path, options, leaves);
        }
    }

    static JsonNode pruneExcludedProperties(JsonNode node, RecordedStubConverter.SnapshotOptions options, String path) {
        if (node instanceof ObjectNode obj) {
            return pruneObjectNode(obj, options, path);
        }
        if (node instanceof ArrayNode arr) {
            return pruneArrayNode(arr, options, path);
        }
        return node;
    }

    private static JsonNode deepUnfoldBase64(JsonNode node) {
        if (node instanceof ObjectNode objNode) {
            ObjectNode unfolded = OBJECT_MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = objNode.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                unfolded.set(field.getKey(), unfoldValue(field.getValue()));
            }
            return unfolded;
        }
        if (node instanceof ArrayNode arrNode) {
            ArrayNode unfoldedArr = OBJECT_MAPPER.createArrayNode();
            for (JsonNode item : arrNode) {
                unfoldedArr.add(unfoldValue(item));
            }
            return unfoldedArr;
        }
        return node;
    }

    private static JsonNode unfoldValue(JsonNode value) {
        if (value.isTextual()) {
            JsonNode nestedJson = tryDecodeBase64Json(value.asText());
            return nestedJson != null ? deepUnfoldBase64(nestedJson) : value;
        }
        return value.isContainerNode() ? deepUnfoldBase64(value) : value;
    }

    private static JsonNode tryDecodeBase64Json(String text) {
        if (text == null || text.length() < 4) {
            return null;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(text.trim());
            if (decoded.length < 2) {
                return null;
            }
            JsonNode candidate = OBJECT_MAPPER.readTree(decoded);
            return (candidate != null && candidate.isContainerNode()) ? candidate : null;
        } catch (IllegalArgumentException | IOException ignored) {
            return null;
        }
    }

    private static void collectArrayLeaves(
            ArrayNode arr,
            String path,
            RecordedStubConverter.SnapshotOptions options,
            List<RecordedStubConverter.LeafPath> leaves) {
        if (arr.isEmpty()) {
            leaves.add(new RecordedStubConverter.LeafPath(path, "[]"));
            return;
        }
        for (int i = 0; i < arr.size(); i++) {
            collectLeafPaths(arr.get(i), path + "[" + i + "]", String.valueOf(i), options, leaves);
        }
    }

    private static void collectObjectLeaves(
            ObjectNode obj,
            String path,
            RecordedStubConverter.SnapshotOptions options,
            List<RecordedStubConverter.LeafPath> leaves) {
        if (obj.isEmpty()) {
            leaves.add(new RecordedStubConverter.LeafPath(path, "{}"));
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = obj.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String propKey = field.getKey();
            String childPath = StubLifecycleRules.childJsonPath(path, propKey);
            collectLeafPaths(field.getValue(), childPath, propKey, options, leaves);
        }
    }

    private static ObjectNode pruneObjectNode(
            ObjectNode obj, RecordedStubConverter.SnapshotOptions options, String path) {
        ObjectNode cleaned = OBJECT_MAPPER.createObjectNode();
        Iterator<Map.Entry<String, JsonNode>> fields = obj.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String propKey = field.getKey();
            String childPath = StubLifecycleRules.childJsonPath(path, propKey);
            if (!options.isExcluded(childPath, propKey)) {
                cleaned.set(propKey, pruneExcludedProperties(field.getValue(), options, childPath));
            }
        }
        return cleaned;
    }

    private static ArrayNode pruneArrayNode(ArrayNode arr, RecordedStubConverter.SnapshotOptions options, String path) {
        ArrayNode cleanedArr = OBJECT_MAPPER.createArrayNode();
        for (int i = 0; i < arr.size(); i++) {
            cleanedArr.add(pruneExcludedProperties(arr.get(i), options, path + "[" + i + "]"));
        }
        return cleanedArr;
    }
}
