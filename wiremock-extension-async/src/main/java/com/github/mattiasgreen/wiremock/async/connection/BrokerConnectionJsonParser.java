package com.github.mattiasgreen.wiremock.async.connection;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Package-private JSON parser for single, array, or envelope {@link BrokerConnection} payloads.
 */
final class BrokerConnectionJsonParser {

    private BrokerConnectionJsonParser() {}

    static List<BrokerConnection> parseAll(JsonNode root) {
        List<JsonNode> nodes = extractConnectionNodes(root);
        List<BrokerConnection> parsed = new ArrayList<>(nodes.size());
        for (JsonNode node : nodes) {
            parseConnectionNode(node).ifPresent(parsed::add);
        }
        return Collections.unmodifiableList(parsed);
    }

    private static List<JsonNode> extractConnectionNodes(JsonNode root) {
        if (root == null || root.isNull()) {
            return Collections.emptyList();
        }
        List<JsonNode> nodes = new ArrayList<>();
        if (root.isArray()) {
            root.forEach(nodes::add);
        } else if (root.hasNonNull("connections") && root.get("connections").isArray()) {
            root.get("connections").forEach(nodes::add);
        } else if (root.isObject() && root.hasNonNull("id")) {
            nodes.add(root);
        }
        return nodes;
    }

    private static Optional<BrokerConnection> parseConnectionNode(JsonNode node) {
        String id = node.hasNonNull("id") ? node.get("id").asText().trim() : "";
        if (id.isEmpty()) {
            return Optional.empty();
        }
        String protocol =
                node.hasNonNull("protocol") ? node.get("protocol").asText().toLowerCase(Locale.ROOT) : "kafka";
        String name = node.hasNonNull("name") ? node.get("name").asText() : id;
        String endpoint = node.hasNonNull("endpoint") ? node.get("endpoint").asText() : "";
        return Optional.of(new BrokerConnection(id, protocol, name, endpoint, extractProperties(node)));
    }

    private static Map<String, String> extractProperties(JsonNode node) {
        Map<String, String> properties = new LinkedHashMap<>();
        if (node.hasNonNull("properties") && node.get("properties").isObject()) {
            node.get("properties")
                    .fields()
                    .forEachRemaining(entry ->
                            properties.put(entry.getKey(), entry.getValue().asText()));
        }
        return properties;
    }
}
