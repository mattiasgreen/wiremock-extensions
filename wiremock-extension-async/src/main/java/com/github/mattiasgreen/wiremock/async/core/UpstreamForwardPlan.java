package com.github.mattiasgreen.wiremock.async.core;

import java.util.Objects;

/**
 * Closed algebraic sum type representing the decision of whether an upstream bridge forward
 * should be dispatched or immediately rejected with a structured 502 error.
 */
public sealed interface UpstreamForwardPlan {

    String brokerLabel();

    String targetChannel();

    String proxiedTarget();

    record Dispatch(String brokerLabel, String targetBroker, String targetChannel, String proxiedTarget)
            implements UpstreamForwardPlan {
        public Dispatch {
            Objects.requireNonNull(brokerLabel, "brokerLabel must not be null");
            Objects.requireNonNull(targetBroker, "targetBroker must not be null");
            Objects.requireNonNull(targetChannel, "targetChannel must not be null");
            Objects.requireNonNull(proxiedTarget, "proxiedTarget must not be null");
        }
    }

    record RejectUnreachable(String brokerLabel, String targetChannel, String proxiedTarget, String errorDetail)
            implements UpstreamForwardPlan {
        public RejectUnreachable {
            Objects.requireNonNull(brokerLabel, "brokerLabel must not be null");
            Objects.requireNonNull(targetChannel, "targetChannel must not be null");
            Objects.requireNonNull(proxiedTarget, "proxiedTarget must not be null");
            Objects.requireNonNull(errorDetail, "errorDetail must not be null");
        }
    }
}
