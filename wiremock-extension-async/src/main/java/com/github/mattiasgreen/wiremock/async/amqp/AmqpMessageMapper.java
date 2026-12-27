package com.github.mattiasgreen.wiremock.async.amqp;

import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.qpid.protonj2.client.ConnectionOptions;
import org.apache.qpid.protonj2.client.Message;
import org.apache.qpid.protonj2.client.exceptions.ClientException;

/**
 * Package-private mapping and option helpers for {@link AmqpMessageBroker}.
 */
final class AmqpMessageMapper {

    private AmqpMessageMapper() {}

    static List<String> parseConfiguredQueues(Map<String, String> properties) {
        if (properties == null) {
            return Collections.emptyList();
        }
        String raw = properties.getOrDefault("queues", "");
        if (raw.isBlank()) {
            return Collections.emptyList();
        }
        List<String> parsed = new ArrayList<>();
        for (String token : raw.split(",")) {
            String q = token.trim();
            if (!q.isEmpty()) {
                parsed.add(q);
            }
        }
        return Collections.unmodifiableList(parsed);
    }

    static ConnectionOptions buildConnectionOptions(URI uri) {
        ConnectionOptions options = new ConnectionOptions();
        String userInfo = uri.getUserInfo();
        if (userInfo != null) {
            String[] parts = userInfo.split(":", 2);
            options.user(parts[0]);
            if (parts.length > 1) {
                options.password(parts[1]);
            }
        }
        return options;
    }

    static Message<byte[]> buildProtonMessage(String channel, AsyncMessage message) throws ClientException {
        byte[] payloadBytes =
                message.payload() != null ? message.payload().getBytes(StandardCharsets.UTF_8) : new byte[0];
        Message<byte[]> protonMsg = Message.create(payloadBytes);
        if (isNotBlank(message.id())) {
            protonMsg.messageId(message.id());
        }
        if (isNotBlank(message.correlationId())) {
            protonMsg.correlationId(message.correlationId());
        }
        if (isNotBlank(message.replyTo())) {
            protonMsg.replyTo(message.replyTo());
        }
        protonMsg.to(channel);
        applyProtonProperties(protonMsg, message.headers());
        return protonMsg;
    }

    private static void applyProtonProperties(Message<byte[]> protonMsg, Map<String, String> headers) {
        if (headers == null) {
            return;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            try {
                protonMsg.property(entry.getKey(), entry.getValue());
            } catch (ClientException ignored) {
                // Skip non-encodable header value
            }
        }
    }

    static AsyncMessage toAsyncMessage(String channel, Message<?> msg) throws ClientException {
        Map<String, String> headers = new ConcurrentHashMap<>();
        msg.forEachProperty((k, v) -> headers.put(k, String.valueOf(v)));
        return AsyncMessage.builder()
                .id(msg.messageId() != null ? String.valueOf(msg.messageId()) : null)
                .correlationId(msg.correlationId() != null ? String.valueOf(msg.correlationId()) : null)
                .replyTo(msg.replyTo())
                .destination(channel)
                .protocol("amqp")
                .payload(extractBody(msg.body()))
                .headers(headers)
                .build();
    }

    private static String extractBody(Object body) {
        if (body instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return body != null ? String.valueOf(body) : "";
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }
}
