package com.github.mattiasgreen.wiremock.netem.impairments;

import com.github.mattiasgreen.wiremock.netem.engine.SourceIpMatcher;
import com.github.mattiasgreen.wiremock.netem.model.NetEmStreamDirection;
import com.github.mattiasgreen.wiremock.netem.model.NetEmToxicConfig;
import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;

public interface NetEmImpairment {

    NetEmToxicConfig getConfig();

    default boolean shouldApply(NetEmContext context, NetEmStreamDirection direction) {
        NetEmToxicConfig config = getConfig();
        return matchesDirection(config, direction)
                && matchesClientIp(config, context)
                && matchesStreamPattern(config, context)
                && matchesToxicity(config, context);
    }

    private static boolean matchesDirection(NetEmToxicConfig config, NetEmStreamDirection direction) {
        return config.getStream() == NetEmStreamDirection.BOTH || config.getStream() == direction;
    }

    private static boolean matchesClientIp(NetEmToxicConfig config, NetEmContext context) {
        String clientIp = config.getClientIp();
        if (clientIp == null || clientIp.isBlank()) {
            return true;
        }
        return SourceIpMatcher.matches(context.getClientSocket(), clientIp);
    }

    private static boolean matchesStreamPattern(NetEmToxicConfig config, NetEmContext context) {
        if (config.getStreamPattern() instanceof NetEmToxicConfig.StreamPattern.Any) {
            return true;
        }
        if (context.hasMatchedToxic(config.getName())) {
            return true;
        }
        String requiredPattern = config.getPattern();
        if (context.matchesUpstreamPrefix(requiredPattern, config.getPatternType())) {
            context.markPatternMatched(config.getName(), requiredPattern);
            return true;
        }
        return false;
    }

    private static boolean matchesToxicity(NetEmToxicConfig config, NetEmContext context) {
        double toxicity = config.getToxicity();
        if (toxicity >= 1.0) {
            return true;
        }
        if (toxicity <= 0.0) {
            return false;
        }
        return context.computeToxicityDecision(
                config.getName(), () -> ThreadLocalRandom.current().nextDouble() < toxicity);
    }

    default void onConnectionOpen(NetEmContext context, NetEmStreamDirection direction) throws IOException {}

    default void intercept(
            byte[] buffer,
            int offset,
            int length,
            NetEmContext context,
            NetEmStreamDirection direction,
            ByteConsumer forwarder)
            throws IOException {
        forwarder.accept(buffer, offset, length);
    }

    default void onEof(NetEmContext context, NetEmStreamDirection direction, ByteConsumer forwarder)
            throws IOException {}
}
