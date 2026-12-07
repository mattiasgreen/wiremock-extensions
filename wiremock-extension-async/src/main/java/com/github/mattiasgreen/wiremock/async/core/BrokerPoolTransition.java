package com.github.mattiasgreen.wiremock.async.core;

/**
 * Closed algebraic sum type representing the lifecycle transition for a pooled broker entry
 * inside {@code AsyncBrokerRegistry}.
 */
public sealed interface BrokerPoolTransition {

    /**
     * Reuse the currently pooled broker unchanged.
     */
    record KeepExisting() implements BrokerPoolTransition {}

    /**
     * Close and evict any existing pooled broker without creating a replacement.
     */
    record EvictOnly() implements BrokerPoolTransition {}

    /**
     * Close the existing pooled broker (if present) and instantiate a fresh one from the factory.
     */
    record CreateOrReplace(boolean closeExisting) implements BrokerPoolTransition {}

    static BrokerPoolTransition decide(
            boolean hasValidConnection, boolean hasExisting, boolean connectionMatchesExisting, boolean hasFactory) {
        if (!hasValidConnection) {
            return new EvictOnly();
        }
        if (hasExisting && connectionMatchesExisting) {
            return new KeepExisting();
        }
        if (!hasFactory) {
            return new EvictOnly();
        }
        return new CreateOrReplace(hasExisting);
    }
}
