package com.github.mattiasgreen.wiremock.async.ibmmq;

import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.jms.BytesMessage;
import javax.jms.Destination;
import javax.jms.JMSContext;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.Queue;
import javax.jms.TextMessage;

/**
 * Bidirectional mapper between IBM MQ JMS/MQMD messages and WireMock async message models.
 */
final class IbmMqMessageMapper {

    private static final String QUEUE_URI_SCHEME = "queue://";
    static final int MAX_BYTES_PAYLOAD = 16 * 1024 * 1024;

    private IbmMqMessageMapper() {}

    static AsyncMessage toAsyncMessage(String destination, Message jmsMessage) throws JMSException {
        Objects.requireNonNull(jmsMessage, "jmsMessage must not be null");
        long timestampMs = jmsMessage.getJMSTimestamp();
        Instant ts = timestampMs > 0 ? Instant.ofEpochMilli(timestampMs) : Instant.now();

        return AsyncMessage.builder()
                .id(normalizeMessageId(jmsMessage.getJMSMessageID()))
                .protocol("ibmmq")
                .destination(destination)
                .correlationId(jmsMessage.getJMSCorrelationID())
                .replyTo(extractQueueName(jmsMessage.getJMSReplyTo()))
                .payload(extractPayload(jmsMessage))
                .headers(extractHeaders(jmsMessage))
                .timestamp(ts)
                .build();
    }

    static TextMessage toJmsTextMessage(JMSContext context, AsyncMessage asyncMessage) throws JMSException {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(asyncMessage, "asyncMessage must not be null");
        TextMessage jmsMessage = context.createTextMessage(Objects.requireNonNullElse(asyncMessage.payload(), ""));

        if (isNotBlank(asyncMessage.correlationId())) {
            jmsMessage.setJMSCorrelationID(asyncMessage.correlationId());
        }
        if (isNotBlank(asyncMessage.replyTo())) {
            jmsMessage.setJMSReplyTo(context.createQueue(normalizeQueueName(asyncMessage.replyTo())));
        }
        applyHeaders(jmsMessage, asyncMessage.headers());
        return jmsMessage;
    }

    private static void applyHeaders(TextMessage jmsMessage, Map<String, String> headers) throws JMSException {
        if (headers == null) {
            return;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = toValidJmsPropertyName(entry.getKey());
            String value = entry.getValue();
            if (key != null && value != null && !isReadOnlyJmsProperty(key)) {
                jmsMessage.setStringProperty(key, value);
            }
        }
    }

    static String normalizeQueueName(String queueName) {
        if (queueName == null) {
            return "";
        }
        String trimmed = queueName.trim();
        if (trimmed.startsWith(QUEUE_URI_SCHEME)) {
            int slashIdx = trimmed.indexOf('/', QUEUE_URI_SCHEME.length());
            trimmed = slashIdx >= 0 ? trimmed.substring(slashIdx + 1) : trimmed.substring(QUEUE_URI_SCHEME.length());
        }
        int queryIdx = trimmed.indexOf('?');
        return queryIdx >= 0 ? trimmed.substring(0, queryIdx) : trimmed;
    }

    static String extractPayload(Message message) throws JMSException {
        if (message instanceof TextMessage textMessage) {
            return Objects.requireNonNullElse(textMessage.getText(), "");
        }
        if (message instanceof BytesMessage bytesMessage) {
            return readBytesPayload(bytesMessage);
        }
        return Objects.toString(message.getBody(Object.class), "");
    }

    private static String readBytesPayload(BytesMessage bytesMessage) throws JMSException {
        bytesMessage.reset();
        long length = bytesMessage.getBodyLength();
        if (length <= 0) {
            return "";
        }
        if (length > MAX_BYTES_PAYLOAD) {
            throw new JMSException(
                    "BytesMessage exceeds max supported buffer size (" + MAX_BYTES_PAYLOAD + " bytes): " + length);
        }
        byte[] data = new byte[(int) length];
        int read = bytesMessage.readBytes(data);
        return read > 0 ? new String(data, 0, read, StandardCharsets.UTF_8) : "";
    }

    static Map<String, String> extractHeaders(Message message) throws JMSException {
        Map<String, String> headers = new LinkedHashMap<>();
        Enumeration<?> names = message.getPropertyNames();
        if (names == null) {
            return Collections.emptyMap();
        }
        while (names.hasMoreElements()) {
            copyPropertyIfPresent(message, names.nextElement(), headers);
        }
        return Collections.unmodifiableMap(headers);
    }

    private static void copyPropertyIfPresent(Message message, Object rawName, Map<String, String> headers)
            throws JMSException {
        if (rawName == null) {
            return;
        }
        String propName = rawName.toString();
        Object val = message.getObjectProperty(propName);
        if (val != null) {
            headers.put(propName, val.toString());
        }
    }

    static String escapeSelectorLiteral(String value) {
        return Objects.requireNonNullElse(value, "").replace("'", "''");
    }

    /**
     * Normalizes HTTP/Kafka hyphenated header names (e.g. {@code x-tenant-id}) into valid JMS
     * Java-identifier property names ({@code x_tenant_id}) required by the JMS specification.
     */
    static String toValidJmsPropertyName(String rawName) {
        if (!isNotBlank(rawName)) {
            return null;
        }
        StringBuilder sb = new StringBuilder(rawName.length());
        appendFirstIdentifierChar(sb, rawName.charAt(0));
        for (int i = 1; i < rawName.length(); i++) {
            char c = rawName.charAt(i);
            sb.append(Character.isJavaIdentifierPart(c) ? c : '_');
        }
        return sb.toString();
    }

    private static void appendFirstIdentifierChar(StringBuilder sb, char first) {
        if (Character.isJavaIdentifierStart(first)) {
            sb.append(first);
            return;
        }
        sb.append('_');
        if (Character.isJavaIdentifierPart(first)) {
            sb.append(first);
        }
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String normalizeMessageId(String rawId) {
        return isNotBlank(rawId) ? rawId : UUID.randomUUID().toString();
    }

    private static String extractQueueName(Destination destination) throws JMSException {
        return destination instanceof Queue queue ? normalizeQueueName(queue.getQueueName()) : null;
    }

    private static boolean isReadOnlyJmsProperty(String key) {
        return key.startsWith("JMSXDeliveryCount")
                || key.startsWith("JMS_IBM_PutDate")
                || key.startsWith("JMS_IBM_PutTime")
                || key.startsWith("JMS_IBM_MsgType");
    }
}
