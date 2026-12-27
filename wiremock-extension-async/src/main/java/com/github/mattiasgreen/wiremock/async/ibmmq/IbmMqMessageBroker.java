package com.github.mattiasgreen.wiremock.async.ibmmq;

import com.github.mattiasgreen.wiremock.async.bridge.MessageBroker;
import com.github.mattiasgreen.wiremock.async.connection.BrokerConnection;
import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.ibm.mq.MQQueueManager;
import com.ibm.mq.constants.CMQC;
import com.ibm.mq.headers.pcf.PCFException;
import com.ibm.mq.headers.pcf.PCFMessageAgent;
import com.ibm.mq.jms.MQConnectionFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import javax.jms.JMSConsumer;
import javax.jms.JMSContext;
import javax.jms.JMSException;
import javax.jms.JMSRuntimeException;
import javax.jms.Message;
import javax.jms.Queue;
import javax.jms.QueueBrowser;
import javax.jms.TextMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * IBM MQ {@link MessageBroker} bridging WireMock async channels to a live IBM MQ Queue Manager
 * over native {@code SVRCONN} TCP channels using JMS 2.0 and PCF management queries.
 *
 * <p><b>Note:</b> Beta functionality subject to evolution.
 */
public class IbmMqMessageBroker implements MessageBroker, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(IbmMqMessageBroker.class);
    private static final int MAX_DRAIN_SAFETY = 10_000;

    private final IbmMqConnectionConfig config;
    private volatile MQConnectionFactory cachedFactory;

    public IbmMqMessageBroker(BrokerConnection connection) {
        this(IbmMqConnectionConfig.from(connection));
    }

    public IbmMqMessageBroker(IbmMqConnectionConfig config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
    }

    public IbmMqConnectionConfig getConfig() {
        return config;
    }

    @Override
    public void send(String channel, AsyncMessage message) {
        if (isBlank(channel) || message == null) {
            return;
        }
        String normalizedQueue = IbmMqMessageMapper.normalizeQueueName(channel);
        try (JMSContext context = openContext()) {
            Queue destination = context.createQueue(normalizedQueue);
            TextMessage jmsMsg = IbmMqMessageMapper.toJmsTextMessage(context, message);
            context.createProducer().send(destination, jmsMsg);
        } catch (JMSException | JMSRuntimeException e) {
            String safeDest = sanitizeForLog(normalizedQueue);
            LOG.error(
                    "[IBMMQ-BROKER] Failed to send message to queue [{}]: {}",
                    safeDest,
                    sanitizeForLog(e.getMessage()));
            throw new IllegalStateException("Failed to send message to IBM MQ queue: " + safeDest, e);
        }
    }

    @Override
    public AsyncMessage poll(String channel) {
        if (isBlank(channel)) {
            return null;
        }
        String normalizedQueue = IbmMqMessageMapper.normalizeQueueName(channel);
        try (JMSContext context = openContext();
                JMSConsumer consumer = context.createConsumer(context.createQueue(normalizedQueue))) {
            Message received = consumer.receiveNoWait();
            return received != null ? IbmMqMessageMapper.toAsyncMessage(normalizedQueue, received) : null;
        } catch (JMSException | JMSRuntimeException e) {
            LOG.warn(
                    "[IBMMQ-BROKER] Poll error on queue [{}]: {}",
                    sanitizeForLog(normalizedQueue),
                    sanitizeForLog(e.getMessage()));
            return null;
        }
    }

    @Override
    public int size(String channel) {
        if (isBlank(channel)) {
            return 0;
        }
        String normalizedQueue = IbmMqMessageMapper.normalizeQueueName(channel);
        int pcfDepth = IbmMqPcfOperations.queryQueueDepth(config, normalizedQueue);
        return pcfDepth >= 0 ? pcfDepth : peek(normalizedQueue).size();
    }

    @Override
    public List<String> listChannels() {
        return IbmMqPcfOperations.listQueueNames(config);
    }

    @Override
    public List<AsyncMessage> peek(String channel) {
        return peek(channel, 0);
    }

    @Override
    public List<AsyncMessage> peek(String channel, int limit) {
        if (isBlank(channel)) {
            return Collections.emptyList();
        }
        String normalizedQueue = IbmMqMessageMapper.normalizeQueueName(channel);
        List<AsyncMessage> result = new ArrayList<>();
        try (JMSContext context = openContext();
                QueueBrowser browser = context.createBrowser(context.createQueue(normalizedQueue))) {
            collectBrowsedMessages(normalizedQueue, browser.getEnumeration(), limit, result);
        } catch (JMSException | JMSRuntimeException e) {
            LOG.warn(
                    "[IBMMQ-BROKER] Failed to browse queue [{}]: {}",
                    sanitizeForLog(normalizedQueue),
                    sanitizeForLog(e.getMessage()));
        }
        return Collections.unmodifiableList(result);
    }

    private static void collectBrowsedMessages(
            String normalizedQueue, Enumeration<?> enumeration, int limit, List<AsyncMessage> result)
            throws JMSException {
        if (enumeration == null) {
            return;
        }
        int count = 0;
        while (enumeration.hasMoreElements() && (limit <= 0 || count < limit)) {
            Object next = enumeration.nextElement();
            if (next instanceof Message msg) {
                result.add(IbmMqMessageMapper.toAsyncMessage(normalizedQueue, msg));
                count++;
            }
        }
    }

    @Override
    public boolean delete(String channel, String messageId) {
        if (isBlank(channel) || isBlank(messageId)) {
            return false;
        }
        String normalizedQueue = IbmMqMessageMapper.normalizeQueueName(channel);
        String selector = "JMSMessageID = '" + IbmMqMessageMapper.escapeSelectorLiteral(messageId) + "'";
        try (JMSContext context = openContext();
                JMSConsumer consumer = context.createConsumer(context.createQueue(normalizedQueue), selector)) {
            return consumer.receiveNoWait() != null;
        } catch (JMSException | JMSRuntimeException e) {
            LOG.warn(
                    "[IBMMQ-BROKER] Failed to delete message on queue [{}]: {}",
                    sanitizeForLog(normalizedQueue),
                    sanitizeForLog(e.getMessage()));
            return false;
        }
    }

    @Override
    public void purge(String channel) {
        if (isBlank(channel)) {
            return;
        }
        String normalizedQueue = IbmMqMessageMapper.normalizeQueueName(channel);
        if (IbmMqPcfOperations.tryClearQueue(config, normalizedQueue)) {
            return;
        }
        drainViaJms(normalizedQueue);
    }

    private void drainViaJms(String normalizedQueue) {
        try (JMSContext context = openContext();
                JMSConsumer consumer = context.createConsumer(context.createQueue(normalizedQueue))) {
            int drained = 0;
            while (drained < MAX_DRAIN_SAFETY && consumer.receiveNoWait() != null) {
                drained++;
            }
        } catch (JMSException | JMSRuntimeException e) {
            LOG.warn(
                    "[IBMMQ-BROKER] Failed to purge queue [{}]: {}",
                    sanitizeForLog(normalizedQueue),
                    sanitizeForLog(e.getMessage()));
        }
    }

    @Override
    public boolean ownsDestination(String destination) {
        if (isBlank(destination)) {
            return false;
        }
        return config.configuredQueues().contains(IbmMqMessageMapper.normalizeQueueName(destination));
    }

    @Override
    public List<AsyncDestination> discoverDestinations() {
        return IbmMqPcfOperations.discoverDestinations(config).orElseGet(this::fallbackConfiguredDestinations);
    }

    private List<AsyncDestination> fallbackConfiguredDestinations() {
        if (config.configuredQueues().isEmpty()) {
            return Collections.emptyList();
        }
        List<AsyncDestination> result = new ArrayList<>();
        try (JMSContext context = openContext()) {
            for (String qName : config.configuredQueues()) {
                result.add(
                        IbmMqPcfOperations.toDestination(config, qName, countViaBrowser(context, qName), "CONFIGURED"));
            }
        } catch (JMSException | JMSRuntimeException e) {
            for (String qName : config.configuredQueues()) {
                result.add(IbmMqPcfOperations.toDestination(config, qName, 0, "OFFLINE"));
            }
        }
        return Collections.unmodifiableList(result);
    }

    private int countViaBrowser(JMSContext context, String queueName) {
        try (QueueBrowser browser = context.createBrowser(context.createQueue(queueName))) {
            Enumeration<?> enumeration = browser.getEnumeration();
            int count = 0;
            while (enumeration != null && enumeration.hasMoreElements()) {
                enumeration.nextElement();
                count++;
            }
            return count;
        } catch (JMSException | JMSRuntimeException e) {
            return 0;
        }
    }

    @Override
    public void close() {
        cachedFactory = null;
    }

    private JMSContext openContext() throws JMSException {
        MQConnectionFactory factory = cachedFactory;
        if (factory == null) {
            factory = IbmMqClientFactory.createConnectionFactory(config);
            cachedFactory = factory;
        }
        if (config.username() != null && config.password() != null) {
            return factory.createContext(config.username(), config.password(), JMSContext.AUTO_ACKNOWLEDGE);
        }
        return factory.createContext(JMSContext.AUTO_ACKNOWLEDGE);
    }

    static void closeQuietly(PCFMessageAgent agent, MQQueueManager qmgr) {
        IbmMqPcfOperations.closeQuietly(agent, qmgr);
    }

    static boolean isNotAuthorized(Throwable err) {
        return err instanceof PCFException pcf && pcf.reasonCode == CMQC.MQRC_NOT_AUTHORIZED;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String sanitizeForLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }
}
