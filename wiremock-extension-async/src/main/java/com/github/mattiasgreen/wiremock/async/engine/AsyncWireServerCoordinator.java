package com.github.mattiasgreen.wiremock.async.engine;

import com.github.mattiasgreen.wiremock.async.amqp.AmqpServer;
import com.github.mattiasgreen.wiremock.async.core.InboundRoutingRules;
import com.github.mattiasgreen.wiremock.async.kafka.KafkaProduceRecord;
import com.github.mattiasgreen.wiremock.async.kafka.KafkaWireSink;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import java.util.function.Consumer;

/**
 * Package-private coordinator managing the in-process {@link KafkaWireSink} and
 * {@link AmqpServer} wire servers and their inbound virtual-thread dispatch for {@link AsyncEngine}.
 */
final class AsyncWireServerCoordinator {

    private final Object sinkLifecycleLock = new Object();
    private final AsyncEngine engine;
    private final AsyncInboundMediator inboundMediator;

    private volatile KafkaWireSink kafkaSink;
    private volatile AmqpServer amqpServer;

    AsyncWireServerCoordinator(AsyncEngine engine, AsyncInboundMediator inboundMediator) {
        this.engine = engine;
        this.inboundMediator = inboundMediator;
    }

    KafkaWireSink getKafkaSink() {
        return kafkaSink;
    }

    AmqpServer getAmqpServer() {
        return amqpServer;
    }

    void startKafkaSink(int port, Consumer<KafkaProduceRecord> recordConsumer) throws InterruptedException {
        synchronized (sinkLifecycleLock) {
            if (kafkaSink != null && kafkaSink.isRunning()) {
                kafkaSink.close();
            }
            KafkaWireSink sink = new KafkaWireSink(port, record -> handleKafkaInboundRecord(record, recordConsumer));
            sink.start();
            kafkaSink = sink;
        }
    }

    void stopKafkaSink() {
        synchronized (sinkLifecycleLock) {
            if (kafkaSink != null) {
                kafkaSink.close();
                kafkaSink = null;
            }
        }
    }

    boolean isKafkaSinkRunning() {
        KafkaWireSink sink = kafkaSink;
        return sink != null && sink.isRunning();
    }

    int getKafkaSinkPort() {
        KafkaWireSink sink = kafkaSink;
        return sink != null ? sink.getPort() : -1;
    }

    void stageKafkaFeed(KafkaProduceRecord record) {
        KafkaWireSink sink = kafkaSink;
        if (sink != null && record != null) {
            sink.stageRecord(record);
        }
    }

    void startAmqpServer(int port, Consumer<AsyncMessage> messageConsumer) throws InterruptedException {
        synchronized (sinkLifecycleLock) {
            if (amqpServer != null && amqpServer.isRunning()) {
                amqpServer.close();
            }
            AmqpServer server = new AmqpServer(port, msg -> handleAmqpInboundMessage(msg, messageConsumer));
            server.start();
            amqpServer = server;
        }
    }

    void stopAmqpServer() {
        synchronized (sinkLifecycleLock) {
            if (amqpServer != null) {
                amqpServer.close();
                amqpServer = null;
            }
        }
    }

    boolean isAmqpServerRunning() {
        AmqpServer server = amqpServer;
        return server != null && server.isRunning();
    }

    int getAmqpServerPort() {
        AmqpServer server = amqpServer;
        return server != null ? server.getPort() : -1;
    }

    void stageAmqpFeed(String queue, AsyncMessage message) {
        AmqpServer server = amqpServer;
        if (server != null && queue != null && message != null) {
            server.stageFeedMessage(queue, message);
        }
    }

    private void handleKafkaInboundRecord(KafkaProduceRecord record, Consumer<KafkaProduceRecord> recordConsumer) {
        InboundRoutingRules.CorrelationContext ctx = InboundRoutingRules.extractCorrelationContext(record.headers());
        AsyncMessage inbound = AsyncMessage.builder()
                .id(record.recordId())
                .protocol("kafka")
                .destination(record.topic())
                .key(record.key())
                .correlationId(ctx.correlationId())
                .replyTo(ctx.replyTo())
                .payload(record.value())
                .headers(record.headers())
                .partition(record.partition())
                .offset(record.offset())
                .build();
        if (recordConsumer != null) {
            recordConsumer.accept(record);
        }
        Thread.ofVirtual()
                .name("async-kafka-inbound-", 0)
                .start(() -> inboundMediator.mediateInboundMessage(inbound, false, "ACKNOWLEDGED"));
    }

    private void handleAmqpInboundMessage(AsyncMessage msg, Consumer<AsyncMessage> messageConsumer) {
        Thread.ofVirtual().name("async-amqp-inbound-", 0).start(() -> {
            boolean mediated = inboundMediator.mediateInboundMessage(msg, false, "SETTLED");
            if (!mediated) {
                engine.getTestBroker().send(msg.destination(), msg);
            }
            if (messageConsumer != null) {
                messageConsumer.accept(msg);
            }
        });
    }
}
