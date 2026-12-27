package com.github.mattiasgreen.wiremock.async.engine;

import com.github.mattiasgreen.wiremock.async.bridge.MessageBroker;
import com.github.mattiasgreen.wiremock.async.connection.AsyncBrokerRegistry;
import com.github.mattiasgreen.wiremock.async.connection.BrokerConnection;
import com.github.mattiasgreen.wiremock.async.core.InboundRoutingRules;
import com.github.mattiasgreen.wiremock.async.core.MediationOutcome;
import com.github.mattiasgreen.wiremock.async.core.SyntheticMediationEnvelope;
import com.github.mattiasgreen.wiremock.async.core.SyntheticRequestSpec;
import com.github.mattiasgreen.wiremock.async.core.UpstreamForwardPlan;
import com.github.mattiasgreen.wiremock.async.model.AsyncFeedRecord;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.mattiasgreen.wiremock.async.model.AsyncMetadata;
import com.github.mattiasgreen.wiremock.async.model.AsyncMode;
import com.github.mattiasgreen.wiremock.async.model.AsyncProduceDirective;
import com.github.tomakehurst.wiremock.http.ImmutableRequest;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Package-private mediator handling inbound async message routing, mock reply delivery,
 * trigger dispatch, upstream proxy forwarding, and 502 failure journaling for {@link AsyncEngine}.
 */
final class AsyncInboundMediator {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncInboundMediator.class);

    private final AsyncEngine engine;
    private final AsyncDestinationCoordinator destinations;

    AsyncInboundMediator(AsyncEngine engine, AsyncDestinationCoordinator destinations) {
        this.engine = engine;
        this.destinations = destinations;
    }

    boolean mediateInboundMessage(AsyncMessage msg, boolean fallbackToDefaultUpstream, String defaultAckStatus) {
        String channel = Objects.requireNonNullElse(msg.destination(), "");
        engine.incrementConsumed();
        ImmutableRequest syntheticRequest = AsyncServeEventMediation.buildSyntheticRequest(msg);

        for (StubMapping stub : AsyncStubMatcher.findSortedAsyncStubs(engine.getStubStore())) {
            AsyncMetadata meta = AsyncMetadata.from(stub.getMetadata()).orElseThrow();
            if (tryMediateWithStub(stub, meta, channel, msg, syntheticRequest)) {
                return true;
            }
        }
        if (fallbackToDefaultUpstream) {
            forwardUpstreamOrRecord502("default", channel, "", channel, msg, null);
            return true;
        }
        recordUnmatchedAck(msg, channel, defaultAckStatus);
        return false;
    }

    private boolean tryMediateWithStub(
            StubMapping stub, AsyncMetadata meta, String channel, AsyncMessage msg, ImmutableRequest syntheticRequest) {
        if (!AsyncStubMatcher.isAsyncRoutableStub(stub, meta)
                || !AsyncStubMatcher.matchesCommonCriteria(stub, meta, channel, msg, syntheticRequest)) {
            return false;
        }
        if (meta.mode() == AsyncMode.PROXY) {
            return tryMediateProxyStub(stub, meta, channel, msg);
        }
        if (AsyncStubMatcher.matchesMockChannelAndUrl(stub, meta, channel, syntheticRequest)) {
            executeMockStub(stub, meta, channel, msg);
            return true;
        }
        return false;
    }

    private boolean tryMediateProxyStub(StubMapping stub, AsyncMetadata meta, String channel, AsyncMessage msg) {
        Optional<String> targetChannelOpt = InboundRoutingRules.resolveProxyTargetChannel(
                channel, meta.channelPattern(), meta.channel(), meta.proxyChannel());
        if (targetChannelOpt.isEmpty()) {
            return false;
        }
        String targetChannel = targetChannelOpt.get();
        AsyncMessage forwarded = rewriteDestinationIfNeeded(msg, targetChannel);
        String ruleName = !isBlank(stub.getName()) ? stub.getName() : "BridgeRule";
        forwardUpstreamOrRecord502(ruleName, channel, meta.proxyBroker(), targetChannel, forwarded, stub);
        return true;
    }

    private static AsyncMessage rewriteDestinationIfNeeded(AsyncMessage msg, String targetChannel) {
        if (msg.destination().equals(targetChannel)) {
            return msg;
        }
        return AsyncMessage.builder()
                .id(msg.id())
                .correlationId(msg.correlationId())
                .replyTo(msg.replyTo())
                .destination(targetChannel)
                .protocol(msg.protocol())
                .key(msg.key())
                .payload(msg.payload())
                .headers(msg.headers())
                .timestamp(msg.timestamp())
                .build();
    }

    private void executeMockStub(StubMapping stub, AsyncMetadata meta, String channel, AsyncMessage msg) {
        String replyBody = AsyncStubMatcher.resolveMockReplyBody(stub, meta);
        int status = AsyncStubMatcher.resolveMockStatus(stub);
        SyntheticRequestSpec spec = AsyncServeEventMediation.toRequestSpec(msg, channel);
        SyntheticMediationEnvelope envelope =
                new SyntheticMediationEnvelope(spec, new MediationOutcome.Direct(status, replyBody));
        engine.recordServeEvent(AsyncServeEventMediation.buildServeEvent(envelope, stub));
        deliverMockReply(msg, replyBody);
        dispatchInboundTriggers(meta);
    }

    private void recordUnmatchedAck(AsyncMessage msg, String channel, String defaultAckStatus) {
        String ackBody = InboundRoutingRules.formatAckBody(
                defaultAckStatus, Objects.requireNonNullElse(msg.protocol(), ""), channel);
        ServeEvent se = AsyncServeEventMediation.fromAsyncMessage(msg, 200, ackBody, null, null);
        engine.recordServeEvent(se);
    }

    private void deliverMockReply(AsyncMessage requestMsg, String replyBody) {
        if (isBlank(requestMsg.replyTo())) {
            return;
        }
        String proto =
                InboundRoutingRules.normalizePublishProtocol(Objects.requireNonNullElse(requestMsg.protocol(), ""));
        Map<String, String> replyHeaders = new LinkedHashMap<>();
        if (!isBlank(requestMsg.correlationId())) {
            replyHeaders.put("x-correlation-id", requestMsg.correlationId());
        }
        AsyncMessage reply = AsyncMessage.builder()
                .protocol(proto)
                .key(requestMsg.key())
                .correlationId(requestMsg.correlationId())
                .destination(requestMsg.replyTo())
                .headers(replyHeaders)
                .payload(replyBody)
                .build();
        engine.incrementProduced();
        if (!destinations.deliverViaAdapters(proto, requestMsg.replyTo(), reply)) {
            engine.getTestBroker().send(requestMsg.replyTo(), reply);
        }
    }

    private void dispatchInboundTriggers(AsyncMetadata meta) {
        if (meta.feed() != null && "call-triggered".equalsIgnoreCase(meta.feed().trigger())) {
            for (AsyncFeedRecord rec : meta.feed().records()) {
                AsyncMessage feedMsg = AsyncMessage.builder()
                        .destination(meta.feed().destination())
                        .protocol(meta.feed().protocol())
                        .key(rec.key())
                        .payload(rec.payload())
                        .headers(rec.headers())
                        .build();
                String dest = meta.feed().destination();
                Thread.ofVirtual().name("async-inbound-feed-", 0).start(() -> engine.publish(dest, feedMsg));
            }
        }
        for (AsyncProduceDirective directive : meta.produce()) {
            if (!directive.destination().isBlank()) {
                AsyncMessage produced = AsyncMessage.builder()
                        .destination(directive.destination())
                        .protocol(directive.protocol())
                        .key(directive.key())
                        .payload(directive.payload())
                        .headers(directive.headers())
                        .build();
                String dest = directive.destination();
                Thread.ofVirtual().name("async-inbound-produce-", 0).start(() -> engine.publish(dest, produced));
            }
        }
    }

    private void forwardUpstreamOrRecord502(
            String ruleName,
            String sourceChannel,
            String targetBroker,
            String targetChannel,
            AsyncMessage forwarded,
            StubMapping matchedStub) {
        UpstreamForwardPlan plan = InboundRoutingRules.planUpstreamForward(
                Objects.requireNonNullElse(targetBroker, ""), Objects.requireNonNullElse(targetChannel, ""));
        switch (plan) {
            case UpstreamForwardPlan.RejectUnreachable reject -> recordUpstream502(
                    ruleName, sourceChannel, reject, forwarded, matchedStub, reject.errorDetail());
            case UpstreamForwardPlan.Dispatch dispatch -> executeUpstreamDispatch(
                    ruleName, sourceChannel, dispatch, forwarded, matchedStub);
        }
    }

    private void executeUpstreamDispatch(
            String ruleName,
            String sourceChannel,
            UpstreamForwardPlan.Dispatch dispatch,
            AsyncMessage forwarded,
            StubMapping matchedStub) {
        try {
            MessageBroker resolvedBroker = resolveUpstreamBroker(dispatch.targetBroker());
            SyntheticRequestSpec spec = AsyncServeEventMediation.toRequestSpec(forwarded, sourceChannel);
            MediationOutcome outcome = new MediationOutcome.Bridged(
                    200, InboundRoutingRules.formatBridgedBody(dispatch.targetChannel()), dispatch.proxiedTarget());
            ServeEvent bridgedEvent = AsyncServeEventMediation.buildServeEvent(
                    new SyntheticMediationEnvelope(spec, outcome), matchedStub);
            resolvedBroker.send(dispatch.targetChannel(), forwarded);
            engine.incrementProxied();
            engine.recordServeEvent(bridgedEvent);
        } catch (RuntimeException e) {
            String safeErr =
                    sanitizeForLog(Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
            recordUpstream502(ruleName, sourceChannel, dispatch, forwarded, matchedStub, safeErr);
        }
    }

    private MessageBroker resolveUpstreamBroker(String targetBroker) {
        if (isBlank(targetBroker)) {
            return engine.getUpstreamBroker();
        }
        Optional<MessageBroker> registered = findRegisteredBroker(targetBroker);
        if (registered.isPresent()) {
            return registered.get();
        }
        if (engine.isUsingDefaultUpstreamBroker()) {
            throw new IllegalStateException(
                    "Unknown proxyBroker '" + sanitizeForLog(targetBroker) + "': not found in AsyncBrokerRegistry");
        }
        return engine.getUpstreamBroker();
    }

    private Optional<MessageBroker> findRegisteredBroker(String targetBroker) {
        AsyncBrokerRegistry registry = engine.getBrokerRegistry();
        if (registry == null) {
            return Optional.empty();
        }
        Optional<MessageBroker> byId = registry.getOrCreateBroker(targetBroker);
        if (byId.isPresent()) {
            return byId;
        }
        for (BrokerConnection conn : registry.listConnections()) {
            if (targetBroker.equals(conn.name()) || targetBroker.equals(conn.endpoint())) {
                Optional<MessageBroker> byAlias = registry.getOrCreateBroker(conn.id());
                if (byAlias.isPresent()) {
                    return byAlias;
                }
            }
        }
        return Optional.empty();
    }

    private void recordUpstream502(
            String ruleName,
            String sourceChannel,
            UpstreamForwardPlan plan,
            AsyncMessage msg,
            StubMapping matchedStub,
            String errorDetail) {
        String errorBody =
                InboundRoutingRules.formatProxyErrorBody(plan.targetChannel(), plan.brokerLabel(), errorDetail);
        SyntheticRequestSpec spec = AsyncServeEventMediation.toRequestSpec(msg, sourceChannel);
        MediationOutcome outcome = MediationOutcome.ProxyError.badGateway(plan.proxiedTarget(), errorDetail, errorBody);
        engine.recordServeEvent(
                AsyncServeEventMediation.buildServeEvent(new SyntheticMediationEnvelope(spec, outcome), matchedStub));
        engine.incrementProxyErrors();
        LOG.error(
                "[ASYNC-PROXY-ERROR] Bridge [{}] failed forwarding [{}] to [{}]: {}",
                sanitizeForLog(ruleName),
                sanitizeForLog(plan.targetChannel()),
                sanitizeForLog(plan.brokerLabel()),
                sanitizeForLog(errorDetail));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String sanitizeForLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }

    void runSubscriptionLoop(String channel, Consumer<AsyncMessage> consumer, AtomicBoolean running) {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            AsyncMessage msg = engine.getTestBroker().poll(channel);
            if (msg != null) {
                mediateInboundMessage(msg, false, "CONSUMED");
                invokeSubscriberSafely(channel, consumer, msg);
            } else if (!sleepQuietly(10)) {
                break;
            }
        }
    }

    private void invokeSubscriberSafely(String channel, Consumer<AsyncMessage> consumer, AsyncMessage msg) {
        try {
            consumer.accept(msg);
        } catch (Exception e) {
            LOG.error(
                    "[ASYNC-ENGINE] Subscriber error on channel {}: {}",
                    sanitizeForLog(channel),
                    sanitizeForLog(e.getMessage()));
        }
    }

    private static boolean sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
