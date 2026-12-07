package com.github.mattiasgreen.wiremock.async.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure, immutable envelope combining a {@link SyntheticRequestSpec} with its typed
 * {@link MediationOutcome}, replacing flat 13-parameter mediation calls.
 */
public record SyntheticMediationEnvelope(SyntheticRequestSpec request, MediationOutcome outcome) {

    public static final String HEADER_ASYNC_BRIDGED_TO = "X-Async-Bridged-To";
    public static final String HEADER_ASYNC_ERROR = "X-Async-Error";

    public SyntheticMediationEnvelope {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(outcome, "outcome must not be null");
    }

    public int statusCode() {
        return outcome.statusCode();
    }

    public String responseBody() {
        return outcome.responseBody();
    }

    public Optional<String> proxiedFrom() {
        return switch (outcome) {
            case MediationOutcome.Direct ignored -> Optional.empty();
            case MediationOutcome.Bridged bridged -> Optional.of(bridged.proxiedFrom());
            case MediationOutcome.ProxyError error -> error.proxiedFrom().isBlank()
                    ? Optional.empty()
                    : Optional.of(error.proxiedFrom());
        };
    }

    public Optional<String> asyncError() {
        return switch (outcome) {
            case MediationOutcome.Direct ignored -> Optional.empty();
            case MediationOutcome.Bridged ignored -> Optional.empty();
            case MediationOutcome.ProxyError error -> Optional.of(error.errorDetail());
        };
    }

    public List<Map.Entry<String, String>> toResponseHeaderEntries() {
        List<Map.Entry<String, String>> headers = new ArrayList<>();
        headers.add(Map.entry("Content-Type", SyntheticRequestSpec.contentTypeForBody(outcome.responseBody())));
        headers.add(Map.entry(SyntheticRequestSpec.HEADER_ASYNC_PROTOCOL, request.protocol()));
        headers.add(Map.entry(SyntheticRequestSpec.HEADER_ASYNC_CHANNEL, request.destination()));
        headers.add(Map.entry(SyntheticRequestSpec.HEADER_LEGACY_PROTOCOL, request.protocol()));
        headers.add(Map.entry(SyntheticRequestSpec.HEADER_LEGACY_DESTINATION, request.destination()));
        if (!request.messageId().isBlank()) {
            headers.add(Map.entry(SyntheticRequestSpec.HEADER_ASYNC_MESSAGE_ID, request.messageId()));
        }
        proxiedFrom().ifPresent(target -> headers.add(Map.entry(HEADER_ASYNC_BRIDGED_TO, target)));
        asyncError().ifPresent(err -> headers.add(Map.entry(HEADER_ASYNC_ERROR, err)));
        return Collections.unmodifiableList(headers);
    }
}
