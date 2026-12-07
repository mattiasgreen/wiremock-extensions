package com.github.mattiasgreen.wiremock.async.trigger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.async.core.TriggerTemplateEvaluator;
import com.github.mattiasgreen.wiremock.async.model.AsyncFeedDirective;
import com.github.mattiasgreen.wiremock.async.model.AsyncFeedRecord;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.mattiasgreen.wiremock.async.model.AsyncMetadata;
import com.github.mattiasgreen.wiremock.async.model.AsyncProduceDirective;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Humble WireMock {@link ServeEventListener} that intercepts completed HTTP requests, inspects
 * {@code metadata.async.produce} and {@code metadata.async.feed} directives, delegates template
 * evaluation to {@link TriggerTemplateEvaluator}, and dispatches asynchronous messages.
 *
 * <p><b>Note:</b> This is Beta functionality subject to evolution.
 */
public class AsyncMessagePublishingListener implements ServeEventListener {

    public static final String LISTENER_NAME = "async-message-publisher";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Function<String, Optional<String>> EMPTY_LOOKUP = field -> Optional.empty();

    private final BiConsumer<String, AsyncMessage> messagePublisher;

    public AsyncMessagePublishingListener() {
        this((dest, msg) -> {});
    }

    public AsyncMessagePublishingListener(BiConsumer<String, AsyncMessage> messagePublisher) {
        this.messagePublisher = Objects.requireNonNullElse(messagePublisher, (dest, msg) -> {});
    }

    @Override
    public String getName() {
        return LISTENER_NAME;
    }

    @Override
    public boolean applyGlobally() {
        return true;
    }

    @Override
    public void afterComplete(ServeEvent serveEvent, Parameters parameters) {
        Optional<AsyncMetadata> maybeMetadata = extractMetadata(serveEvent);
        if (maybeMetadata.isEmpty()) {
            return;
        }
        AsyncMetadata metadata = maybeMetadata.get();
        Function<String, Optional<String>> requestLookup = buildJsonLookup(extractRequestBody(serveEvent));
        Function<String, Optional<String>> responseLookup = buildJsonLookup(extractResponseBody(serveEvent));

        dispatchCallTriggeredFeed(metadata.feed(), responseLookup, requestLookup);
        for (AsyncProduceDirective directive : metadata.produce()) {
            dispatchProduceDirective(directive, responseLookup, requestLookup);
        }
    }

    private void dispatchCallTriggeredFeed(
            AsyncFeedDirective feed,
            Function<String, Optional<String>> responseLookup,
            Function<String, Optional<String>> requestLookup) {
        if (feed == null || !"call-triggered".equalsIgnoreCase(feed.trigger())) {
            return;
        }
        for (AsyncFeedRecord rec : feed.records()) {
            AsyncMessage message = AsyncMessage.builder()
                    .destination(feed.destination())
                    .protocol(feed.protocol())
                    .key(interpolate(rec.key(), responseLookup, requestLookup))
                    .payload(interpolate(rec.payload(), responseLookup, requestLookup))
                    .headers(interpolateHeaders(rec.headers(), responseLookup, requestLookup))
                    .build();
            messagePublisher.accept(feed.destination(), message);
        }
    }

    private void dispatchProduceDirective(
            AsyncProduceDirective directive,
            Function<String, Optional<String>> responseLookup,
            Function<String, Optional<String>> requestLookup) {
        Thread.ofVirtual().name("async-produce-", 0).start(() -> {
            try {
                if (directive.delayMs() > 0) {
                    Thread.sleep(directive.delayMs());
                }
                AsyncMessage message = AsyncMessage.builder()
                        .id(UUID.randomUUID().toString())
                        .destination(directive.destination())
                        .protocol(directive.protocol())
                        .key(interpolate(directive.key(), responseLookup, requestLookup))
                        .payload(interpolate(directive.payload(), responseLookup, requestLookup))
                        .headers(interpolateHeaders(directive.headers(), responseLookup, requestLookup))
                        .timestamp(Instant.now())
                        .build();
                messagePublisher.accept(directive.destination(), message);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException ignored) {
                // Swallow publisher errors on background trigger thread to keep HTTP completion isolated
            }
        });
    }

    private static Optional<AsyncMetadata> extractMetadata(ServeEvent serveEvent) {
        if (serveEvent == null || serveEvent.getStubMapping() == null) {
            return Optional.empty();
        }
        return AsyncMetadata.from(serveEvent.getStubMapping().getMetadata());
    }

    private static String extractRequestBody(ServeEvent serveEvent) {
        return serveEvent.getRequest() != null ? serveEvent.getRequest().getBodyAsString() : "";
    }

    private static String extractResponseBody(ServeEvent serveEvent) {
        return serveEvent.getResponse() != null ? serveEvent.getResponse().getBodyAsString() : "";
    }

    private static Function<String, Optional<String>> buildJsonLookup(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return EMPTY_LOOKUP;
        }
        try {
            JsonNode root = MAPPER.readTree(rawJson);
            if (root == null || root.isMissingNode() || root.isNull()) {
                return EMPTY_LOOKUP;
            }
            return field -> readFieldAsString(root, field);
        } catch (JsonProcessingException ignored) {
            return EMPTY_LOOKUP;
        }
    }

    private static Optional<String> readFieldAsString(JsonNode root, String fieldName) {
        JsonNode val = root.get(fieldName);
        if (val == null) {
            return Optional.empty();
        }
        return Optional.of(val.isValueNode() ? val.asText() : val.toString());
    }

    private static String interpolate(
            String template,
            Function<String, Optional<String>> responseLookup,
            Function<String, Optional<String>> requestLookup) {
        return TriggerTemplateEvaluator.interpolate(
                Objects.requireNonNullElse(template, ""), responseLookup, requestLookup);
    }

    private static Map<String, String> interpolateHeaders(
            Map<String, String> headers,
            Function<String, Optional<String>> responseLookup,
            Function<String, Optional<String>> requestLookup) {
        return TriggerTemplateEvaluator.interpolateHeaders(
                Objects.requireNonNullElse(headers, Map.of()), responseLookup, requestLookup);
    }
}
