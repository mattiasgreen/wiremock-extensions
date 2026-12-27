package com.github.mattiasgreen.wiremock.async.ibmmq;

import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.ibm.mq.MQException;
import com.ibm.mq.MQQueueManager;
import com.ibm.mq.constants.CMQC;
import com.ibm.mq.constants.CMQCFC;
import com.ibm.mq.headers.MQDataException;
import com.ibm.mq.headers.pcf.PCFException;
import com.ibm.mq.headers.pcf.PCFMessage;
import com.ibm.mq.headers.pcf.PCFMessageAgent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Package-private IBM MQ PCF management query operations backing {@link IbmMqMessageBroker}.
 */
final class IbmMqPcfOperations {

    private static final Logger LOG = LoggerFactory.getLogger(IbmMqPcfOperations.class);

    private IbmMqPcfOperations() {}

    static int queryQueueDepth(IbmMqConnectionConfig config, String normalizedQueue) {
        MQQueueManager qmgr = null;
        PCFMessageAgent agent = null;
        try {
            qmgr = IbmMqClientFactory.openQueueManager(config);
            agent = IbmMqClientFactory.openPcfAgent(qmgr);
            PCFMessage request = new PCFMessage(CMQCFC.MQCMD_INQUIRE_Q);
            request.addParameter(CMQC.MQCA_Q_NAME, normalizedQueue);
            request.addParameter(CMQC.MQIA_Q_TYPE, CMQC.MQQT_LOCAL);
            request.addParameter(CMQCFC.MQIACF_Q_ATTRS, new int[] {CMQC.MQIA_CURRENT_Q_DEPTH});

            PCFMessage[] responses = agent.send(request);
            if (responses != null && responses.length > 0) {
                return responses[0].getIntParameterValue(CMQC.MQIA_CURRENT_Q_DEPTH);
            }
        } catch (MQException | MQDataException | IOException e) {
            LOG.debug(
                    "[IBMMQ-BROKER] PCF size fallback to QueueBrowser for [{}]: {}",
                    sanitizeForLog(normalizedQueue),
                    sanitizeForLog(e.getMessage()));
        } finally {
            closeQuietly(agent, qmgr);
        }
        return -1;
    }

    static List<String> listQueueNames(IbmMqConnectionConfig config) {
        MQQueueManager qmgr = null;
        PCFMessageAgent agent = null;
        try {
            qmgr = IbmMqClientFactory.openQueueManager(config);
            agent = IbmMqClientFactory.openPcfAgent(qmgr);
            PCFMessage request = new PCFMessage(CMQCFC.MQCMD_INQUIRE_Q_NAMES);
            request.addParameter(CMQC.MQCA_Q_NAME, "*");
            request.addParameter(CMQC.MQIA_Q_TYPE, CMQC.MQQT_LOCAL);
            return extractDiscoveredQueueNames(config, agent.send(request));
        } catch (MQException | MQDataException | IOException e) {
            LOG.debug(
                    "[IBMMQ-BROKER] PCF queue inquiry unavailable, using configured fallback: {}",
                    sanitizeForLog(e.getMessage()));
            return config.configuredQueues();
        } finally {
            closeQuietly(agent, qmgr);
        }
    }

    static Optional<List<AsyncDestination>> discoverDestinations(IbmMqConnectionConfig config) {
        MQQueueManager qmgr = null;
        PCFMessageAgent agent = null;
        try {
            qmgr = IbmMqClientFactory.openQueueManager(config);
            agent = IbmMqClientFactory.openPcfAgent(qmgr);
            PCFMessage request = new PCFMessage(CMQCFC.MQCMD_INQUIRE_Q);
            request.addParameter(CMQC.MQCA_Q_NAME, "*");
            request.addParameter(CMQC.MQIA_Q_TYPE, CMQC.MQQT_LOCAL);
            request.addParameter(CMQCFC.MQIACF_Q_ATTRS, new int[] {CMQC.MQCA_Q_NAME, CMQC.MQIA_CURRENT_Q_DEPTH});
            return Optional.of(parseDiscoveredDestinations(config, agent.send(request)));
        } catch (MQException | MQDataException | IOException e) {
            LOG.debug(
                    "[IBMMQ-BROKER] PCF inquiry unavailable for [{}], using fallback queues: {}",
                    sanitizeForLog(config.connectionId()),
                    sanitizeForLog(e.getMessage()));
            return Optional.empty();
        } finally {
            closeQuietly(agent, qmgr);
        }
    }

    static boolean tryClearQueue(IbmMqConnectionConfig config, String queueName) {
        MQQueueManager qmgr = null;
        PCFMessageAgent agent = null;
        try {
            qmgr = IbmMqClientFactory.openQueueManager(config);
            agent = IbmMqClientFactory.openPcfAgent(qmgr);
            PCFMessage request = new PCFMessage(CMQCFC.MQCMD_CLEAR_Q);
            request.addParameter(CMQC.MQCA_Q_NAME, queueName);
            agent.send(request);
            return true;
        } catch (MQException | MQDataException | IOException e) {
            LOG.debug(
                    "[IBMMQ-BROKER] PCF CLEAR_Q fallback to JMS drain for [{}]: {}",
                    sanitizeForLog(queueName),
                    sanitizeForLog(e.getMessage()));
            return false;
        } finally {
            closeQuietly(agent, qmgr);
        }
    }

    static AsyncDestination toDestination(IbmMqConnectionConfig config, String qName, int depth, String source) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("type", "QUEUE");
        metadata.put("queueManager", config.queueManager());
        metadata.put("channel", config.channel());
        metadata.put("discovery", source);
        return new AsyncDestination(
                "ibmmq:" + config.connectionId() + ":" + qName,
                "ibmmq",
                qName,
                config.connectionId(),
                depth,
                Collections.unmodifiableMap(metadata));
    }

    static void closeQuietly(PCFMessageAgent agent, MQQueueManager qmgr) {
        if (agent != null) {
            try {
                agent.disconnect();
            } catch (MQDataException ignored) {
                // ignore disconnect cleanup failure
            }
        }
        if (qmgr != null) {
            try {
                qmgr.disconnect();
            } catch (MQException ignored) {
                // ignore disconnect cleanup failure
            }
        }
    }

    private static List<String> extractDiscoveredQueueNames(IbmMqConnectionConfig config, PCFMessage[] responses)
            throws PCFException {
        if (responses == null || responses.length == 0) {
            return Collections.emptyList();
        }
        String[] names = responses[0].getStringListParameterValue(CMQCFC.MQCACF_Q_NAMES);
        if (names == null) {
            return Collections.emptyList();
        }
        List<String> discovered = new ArrayList<>();
        for (String q : names) {
            String trimmed = q != null ? q.trim() : "";
            if (!trimmed.isEmpty() && shouldIncludeQueue(config, trimmed)) {
                discovered.add(trimmed);
            }
        }
        return Collections.unmodifiableList(discovered);
    }

    private static List<AsyncDestination> parseDiscoveredDestinations(
            IbmMqConnectionConfig config, PCFMessage[] responses) throws PCFException {
        if (responses == null) {
            return Collections.emptyList();
        }
        List<AsyncDestination> result = new ArrayList<>();
        for (PCFMessage resp : responses) {
            String rawName = resp.getStringParameterValue(CMQC.MQCA_Q_NAME);
            if (rawName == null) {
                continue;
            }
            String qName = rawName.trim();
            if (qName.isEmpty() || !shouldIncludeQueue(config, qName)) {
                continue;
            }
            int depth = resp.getIntParameterValue(CMQC.MQIA_CURRENT_Q_DEPTH);
            result.add(toDestination(config, qName, depth, "PCF"));
        }
        return Collections.unmodifiableList(result);
    }

    private static boolean shouldIncludeQueue(IbmMqConnectionConfig config, String queueName) {
        return config.includeSystemQueues() || !IbmMqConnectionConfig.isSystemQueue(queueName);
    }

    private static String sanitizeForLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }
}
