package com.github.mattiasgreen.wiremock.async.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.async.connection.AsyncBrokerRegistry;
import com.github.mattiasgreen.wiremock.async.connection.BrokerConnection;
import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.github.mattiasgreen.wiremock.async.engine.AsyncEngine;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.mattiasgreen.wiremock.async.model.AsyncMetadata;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.url.PathParams;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.AdminApiExtension;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Humble AdminApiExtension contributing Admin API routes for asynchronous messaging status,
 * in-process Kafka wire sink management, broker connection management, and destination inspection.
 *
 * <p><b>Note:</b> This is Beta functionality subject to evolution.
 */
public class AsyncAdminEndpoint implements AdminApiExtension {

    public static final String EXTENSION_NAME = "async-admin-endpoint";
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private final AsyncEngine engine;
    private final AsyncBrokerRegistry brokerRegistry;

    public AsyncAdminEndpoint() {
        this(AsyncEngine.create());
    }

    public AsyncAdminEndpoint(AsyncEngine engine) {
        this(engine, Objects.requireNonNull(engine, "engine must not be null").getBrokerRegistry());
    }

    public AsyncAdminEndpoint(AsyncEngine engine, AsyncBrokerRegistry brokerRegistry) {
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
        this.brokerRegistry = Objects.requireNonNull(brokerRegistry, "brokerRegistry must not be null");
    }

    public AsyncEngine getEngine() {
        return engine;
    }

    public AsyncBrokerRegistry getBrokerRegistry() {
        return brokerRegistry;
    }

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void stop() {
        engine.close();
        if (brokerRegistry != engine.getBrokerRegistry()) {
            brokerRegistry.close();
        }
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(RequestMethod.GET, "/async/status", this::handleStatus);
        router.add(RequestMethod.POST, "/async/publish", this::handlePublish);
        router.add(RequestMethod.POST, "/async/sinks/kafka", this::handleKafkaSink);
        router.add(RequestMethod.GET, "/async/connections", this::handleListConnections);
        router.add(RequestMethod.POST, "/async/connections", this::handleRegisterConnections);
        router.add(RequestMethod.DELETE, "/async/connections/{id}", this::handleDeleteConnection);
        router.add(RequestMethod.GET, "/async/destinations", this::handleListDestinations);
        router.add(RequestMethod.GET, "/async/destinations/{protocol}/{name}/messages", this::handlePeekMessages);
        router.add(
                RequestMethod.DELETE, "/async/destinations/{protocol}/{name}/messages/{id}", this::handleDeleteMessage);
        router.add(RequestMethod.DELETE, "/async/destinations/{protocol}/{name}", this::handlePurgeDestination);
        router.add(
                RequestMethod.POST, "/async/destinations/{protocol}/{name}/messages", this::handlePublishToDestination);
    }

    private ResponseDefinition handleStatus(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        Map<String, Object> resp = new HashMap<>();
        resp.put("status", "UP");
        resp.put("beta", true);
        resp.put("kafkaSinkRunning", engine.isKafkaSinkRunning());
        resp.put("kafkaSinkPort", engine.getKafkaSinkPort());
        resp.put("messagesConsumed", engine.getMessagesConsumed());
        resp.put("messagesProduced", engine.getMessagesProduced());
        resp.put("messagesProxied", engine.getMessagesProxied());
        resp.put("asyncStubCount", countAsyncStubs(admin));
        return jsonResponse(200, resp);
    }

    private static long countAsyncStubs(Admin admin) {
        if (admin == null
                || admin.listAllStubMappings() == null
                || admin.listAllStubMappings().getMappings() == null) {
            return 0L;
        }
        return admin.listAllStubMappings().getMappings().stream()
                .filter(s -> s != null && AsyncMetadata.from(s.getMetadata()).isPresent())
                .count();
    }

    private ResponseDefinition handlePublish(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        try {
            JsonNode json = MAPPER.readTree(serveEvent.getRequest().getBodyAsString());
            AsyncMessage message = parseAsyncMessage(json, "kafka", "");
            engine.publish(message.destination(), message);
            Map<String, Object> resp = Map.of(
                    "published", true,
                    "id", message.id(),
                    "destination", message.destination(),
                    "protocol", message.protocol());
            return jsonResponse(200, resp);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return errorResponse(400, e.getMessage());
        }
    }

    private ResponseDefinition handleKafkaSink(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        try {
            JsonNode json = MAPPER.readTree(serveEvent.getRequest().getBodyAsString());
            String action = json.has("action") ? json.get("action").asText() : "start";
            int port = json.has("port") ? json.get("port").asInt() : 0;
            if ("stop".equalsIgnoreCase(action)) {
                engine.stopKafkaSink();
            } else {
                engine.startKafkaSink(port, null);
            }
            Map<String, Object> resp = Map.of(
                    "kafkaSinkRunning", engine.isKafkaSinkRunning(),
                    "kafkaSinkPort", engine.getKafkaSinkPort());
            return jsonResponse(200, resp);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errorResponse(500, "Kafka sink operation interrupted");
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return errorResponse(500, e.getMessage());
        }
    }

    private ResponseDefinition handleListConnections(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        List<Map<String, Object>> list = brokerRegistry.listSanitized();
        return jsonResponse(200, Map.of("count", list.size(), "connections", list));
    }

    private ResponseDefinition handleRegisterConnections(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        try {
            JsonNode node = MAPPER.readTree(serveEvent.getRequest().getBodyAsString());
            List<BrokerConnection> registered = brokerRegistry.registerFromJson(node);
            if (registered.isEmpty()) {
                return errorResponse(400, "No valid connection objects found (id is required)");
            }
            List<Map<String, Object>> sanitizedList = new ArrayList<>(registered.size());
            for (BrokerConnection conn : registered) {
                sanitizedList.add(brokerRegistry.exportSanitized(conn.id()));
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("count", sanitizedList.size());
            resp.put("connections", sanitizedList);
            return jsonResponse(201, resp);
        } catch (IOException | IllegalArgumentException e) {
            return errorResponse(400, e.getMessage());
        }
    }

    private ResponseDefinition handleDeleteConnection(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String id = decodePathParam(pathParams.get("id"));
        if (brokerRegistry.remove(id)) {
            return noContentResponse();
        }
        return errorResponse(404, "Connection not found: " + id);
    }

    private ResponseDefinition handleListDestinations(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        List<AsyncDestination> destinations = engine.listAllDestinations();
        return jsonResponse(200, Map.of("count", destinations.size(), "destinations", destinations));
    }

    private ResponseDefinition handlePeekMessages(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String protocol = decodePathParam(pathParams.get("protocol"));
        String name = decodePathParam(pathParams.get("name"));
        List<AsyncMessage> messages = engine.peekMessages(protocol, name, 50);
        Map<String, Object> resp = Map.of(
                "protocol", protocol,
                "destination", name,
                "count", messages.size(),
                "messages", messages);
        return jsonResponse(200, resp);
    }

    private ResponseDefinition handleDeleteMessage(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String protocol = decodePathParam(pathParams.get("protocol"));
        String name = decodePathParam(pathParams.get("name"));
        String id = decodePathParam(pathParams.get("id"));
        if (engine.deleteMessage(protocol, name, id)) {
            return noContentResponse();
        }
        return errorResponse(404, "Message not found: " + id);
    }

    private ResponseDefinition handlePurgeDestination(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        String protocol = decodePathParam(pathParams.get("protocol"));
        String name = decodePathParam(pathParams.get("name"));
        engine.purgeDestination(protocol, name);
        return noContentResponse();
    }

    private ResponseDefinition handlePublishToDestination(Admin admin, ServeEvent serveEvent, PathParams pathParams) {
        try {
            String protocol = decodePathParam(pathParams.get("protocol"));
            String name = decodePathParam(pathParams.get("name"));
            JsonNode json = MAPPER.readTree(serveEvent.getRequest().getBodyAsString());
            AsyncMessage msg = parseAsyncMessage(json, protocol, name);
            if (engine.publishMessage(protocol, name, msg)) {
                return jsonResponse(201, msg);
            }
            return errorResponse(400, "Failed to publish message to " + protocol + "/" + name);
        } catch (IOException | IllegalArgumentException e) {
            return errorResponse(400, e.getMessage());
        }
    }

    private static ResponseDefinition jsonResponse(int status, Object body) {
        try {
            return ResponseDefinitionBuilder.responseDefinition()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/json")
                    .withBody(MAPPER.writeValueAsString(body))
                    .build();
        } catch (JsonProcessingException e) {
            return ResponseDefinitionBuilder.responseDefinition()
                    .withStatus(500)
                    .build();
        }
    }

    private static ResponseDefinition errorResponse(int status, String message) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"error\":\"" + message + "\"}")
                .build();
    }

    private static ResponseDefinition noContentResponse() {
        return ResponseDefinitionBuilder.responseDefinition().withStatus(204).build();
    }

    private static AsyncMessage parseAsyncMessage(JsonNode json, String defaultProtocol, String defaultDestination) {
        String id = textOrDefault(json, "id", UUID.randomUUID().toString());
        String destination = defaultDestination.isEmpty()
                ? textOrDefault(json, "destination", defaultDestination)
                : defaultDestination;
        String protocol =
                defaultDestination.isEmpty() ? textOrDefault(json, "protocol", defaultProtocol) : defaultProtocol;

        return AsyncMessage.builder()
                .id(id)
                .protocol(protocol)
                .destination(destination)
                .key(textOrDefault(json, "key", ""))
                .correlationId(textOrDefault(json, "correlationId", ""))
                .replyTo(textOrDefault(json, "replyTo", ""))
                .payload(textOrDefault(json, "payload", ""))
                .headers(parseHeaders(json))
                .timestamp(Instant.now())
                .build();
    }

    private static String textOrDefault(JsonNode json, String field, String fallback) {
        return json.hasNonNull(field) ? json.get(field).asText() : fallback;
    }

    private static Map<String, String> parseHeaders(JsonNode json) {
        Map<String, String> headers = new HashMap<>();
        if (json.has("headers") && json.get("headers").isObject()) {
            json.get("headers")
                    .fields()
                    .forEachRemaining(entry ->
                            headers.put(entry.getKey(), entry.getValue().asText()));
        }
        return headers;
    }

    private static String decodePathParam(String raw) {
        if (raw == null || !raw.contains("%")) {
            return raw;
        }
        try {
            return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }
}
