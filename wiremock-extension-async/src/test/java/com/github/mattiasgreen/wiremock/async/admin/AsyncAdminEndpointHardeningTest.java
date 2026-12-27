package com.github.mattiasgreen.wiremock.async.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.async.amqp.AmqpMessageBroker;
import com.github.mattiasgreen.wiremock.async.connection.AsyncBrokerRegistry;
import com.github.mattiasgreen.wiremock.async.connection.BrokerConnection;
import com.github.mattiasgreen.wiremock.async.core.BrokerConfigRules;
import com.github.mattiasgreen.wiremock.async.core.InboundRoutingRules;
import com.github.mattiasgreen.wiremock.async.ibmmq.IbmMqConnectionConfig;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.mattiasgreen.wiremock.async.model.AsyncMetadata;
import com.github.tomakehurst.wiremock.common.Metadata;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AsyncAdminEndpointHardeningTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("BrokerConfigRules.maskEndpointUri redacts embedded userinfo and preserves non-credential URIs")
    void shouldMaskEndpointUriUserInfo() {
        assertThat(BrokerConfigRules.maskEndpointUri("amqps://user:secretPass@broker.corp:5671/vhost"))
                .isEqualTo("amqps://******@broker.corp:5671/vhost");
        assertThat(BrokerConfigRules.maskEndpointUri("amqp://admin@localhost:5672"))
                .isEqualTo("amqp://******@localhost:5672");
        assertThat(BrokerConfigRules.maskEndpointUri("amqp://localhost:5672/queue?owner=dev@corp"))
                .isEqualTo("amqp://localhost:5672/queue?owner=dev@corp");
        assertThat(BrokerConfigRules.maskEndpointUri("localhost:9092")).isEqualTo("localhost:9092");
    }

    @Test
    @DisplayName("BrokerConnection, IbmMqConnectionConfig toString() and exportSanitized() mask secrets")
    void shouldMaskSecretsInToStringAndSanitizedExport() {
        BrokerConnection conn = new BrokerConnection(
                "corp-amqp",
                "amqp",
                "Corp AMQP",
                "amqps://svc:TopSecret99@amqp.internal:5671",
                Map.of("password", "PlainPassword123", "sasl.jaas.config", "secret-jaas", "queues", "orders.in"));

        String connStr = conn.toString();
        assertThat(connStr)
                .doesNotContain("TopSecret99")
                .doesNotContain("PlainPassword123")
                .doesNotContain("secret-jaas");
        assertThat(connStr).contains("amqps://******@amqp.internal:5671").contains(BrokerConfigRules.MASKED_SECRET);

        try (AsyncBrokerRegistry registry = AsyncBrokerRegistry.createForTest()) {
            registry.register(conn);
            Map<String, Object> exported = registry.exportSanitized("corp-amqp");
            assertThat(exported.get("endpoint")).isEqualTo("amqps://******@amqp.internal:5671");
        }

        IbmMqConnectionConfig mqConfig = new IbmMqConnectionConfig(
                "mq-1",
                "MQ Primary",
                "mq.internal",
                1414,
                "QM1",
                "DEV.APP.SVRCONN",
                1208,
                "mqapp",
                "SuperSecretMqPass!",
                null,
                null,
                List.of("DEV.QUEUE.1"),
                false);
        String mqStr = mqConfig.toString();
        assertThat(mqStr).doesNotContain("SuperSecretMqPass!").contains("password=" + BrokerConfigRules.MASKED_SECRET);
    }

    @Test
    @DisplayName("AsyncAdminEndpoint.errorResponse and InboundRoutingRules.format*Body escape JSON control chars")
    void shouldEscapeJsonInAdminErrorsAndInboundRoutingBodies() throws Exception {
        String hostile = "Bad \"quote\" \\ backslash\nnewline\r\tcontrol\u0001end";

        ResponseDefinition errResp = AsyncAdminEndpoint.errorResponse(400, hostile);
        JsonNode errJson = MAPPER.readTree(errResp.getBody());
        assertThat(errJson.get("error").asText()).isEqualTo(hostile);

        JsonNode pubJson = MAPPER.readTree(InboundRoutingRules.formatPublishedBody(hostile));
        assertThat(pubJson.get("destination").asText()).isEqualTo(hostile);

        JsonNode bridgedJson = MAPPER.readTree(InboundRoutingRules.formatBridgedBody(hostile));
        assertThat(bridgedJson.get("destination").asText()).isEqualTo(hostile);

        JsonNode ackJson = MAPPER.readTree(InboundRoutingRules.formatAckBody("ACK", "kafka", hostile));
        assertThat(ackJson.get("destination").asText()).isEqualTo(hostile);

        JsonNode replyJson = MAPPER.readTree(InboundRoutingRules.formatReplyForwardedBody(hostile));
        assertThat(replyJson.get("destination").asText()).isEqualTo(hostile);

        JsonNode proxyErrJson =
                MAPPER.readTree(InboundRoutingRules.formatProxyErrorBody(hostile, "broker\"1", hostile));
        assertThat(proxyErrJson.get("targetChannel").asText()).isEqualTo(hostile);
        assertThat(proxyErrJson.get("targetBroker").asText()).isEqualTo("broker\"1");
        assertThat(proxyErrJson.get("detail").asText()).isEqualTo(hostile);
    }

    @Test
    @DisplayName("AsyncMetadata and directives safely coerce non-string JSON scalars without ClassCastException")
    void shouldCoerceNonStringScalarsInAsyncMetadata() {
        Metadata metadata = Metadata.metadata()
                .attr(
                        "async",
                        Map.of(
                                "protocol",
                                123,
                                "broker",
                                true,
                                "channel",
                                456,
                                "proxyBroker",
                                789,
                                "proxyChannel",
                                false,
                                "produce",
                                List.of(Map.of(
                                        "destination", 101,
                                        "protocol", 202,
                                        "key", 303,
                                        "payload", 404)),
                                "feed",
                                Map.of(
                                        "destination",
                                        505,
                                        "protocol",
                                        606,
                                        "trigger",
                                        true,
                                        "records",
                                        List.of(Map.of("key", 707, "payload", 808)))))
                .build();

        Optional<AsyncMetadata> parsed = AsyncMetadata.from(metadata);
        assertThat(parsed).isPresent();
        AsyncMetadata meta = parsed.get();
        assertThat(meta.protocol()).isEqualTo("123");
        assertThat(meta.broker()).isEqualTo("true");
        assertThat(meta.channel()).isEqualTo("456");
        assertThat(meta.proxyBroker()).isEqualTo("789");
        assertThat(meta.proxyChannel()).isEqualTo("false");

        assertThat(meta.produce()).hasSize(1);
        assertThat(meta.produce().get(0).destination()).isEqualTo("101");
        assertThat(meta.produce().get(0).key()).isEqualTo("303");
        assertThat(meta.produce().get(0).payload()).isEqualTo("404");

        assertThat(meta.feed()).isNotNull();
        assertThat(meta.feed().destination()).isEqualTo("505");
        assertThat(meta.feed().records()).hasSize(1);
        assertThat(meta.feed().records().get(0).key()).isEqualTo("707");
        assertThat(meta.feed().records().get(0).payload()).isEqualTo("808");
    }

    @Test
    @DisplayName("AmqpMessageBroker localQueues handle concurrent send/poll/peek safely and honor close()")
    void shouldHandleConcurrentLocalQueuesSafelyAndHonorClose() throws Exception {
        AmqpMessageBroker broker = new AmqpMessageBroker("concurrent-amqp");
        try (broker) {
            int threads = 8;
            int perThread = 50;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                List<Callable<Void>> tasks = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    int threadId = t;
                    tasks.add(() -> {
                        for (int i = 0; i < perThread; i++) {
                            broker.send(
                                    "orders.q",
                                    AsyncMessage.builder()
                                            .id("m-" + threadId + "-" + i)
                                            .payload("p-" + i)
                                            .build());
                            broker.peek("orders.q");
                        }
                        return null;
                    });
                }
                List<Future<Void>> futures = pool.invokeAll(tasks);
                for (Future<Void> f : futures) {
                    f.get();
                }
            } finally {
                pool.shutdownNow();
            }

            assertThat(broker.size("orders.q")).isEqualTo(threads * perThread);
            int drained = 0;
            while (broker.poll("orders.q") != null) {
                drained++;
            }
            assertThat(drained).isEqualTo(threads * perThread);
        }

        broker.send("orders.q", AsyncMessage.builder().payload("after-close").build());
        assertThat(broker.size("orders.q")).isZero();
        assertThat(broker.poll("orders.q")).isNull();
    }
}
