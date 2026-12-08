package com.github.mattiasgreen.wiremock.casual;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.channel.embedded.EmbeddedChannel;
import java.net.ServerSocket;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.laz.casual.api.network.protocol.messages.CasualNWMessage;
import se.laz.casual.api.network.protocol.messages.CasualNWMessageType;
import se.laz.casual.api.network.protocol.messages.CasualNetworkTransmittable;

class CasualServerFailFastTest {

    @Test
    @DisplayName("Should immediately close channel when receiving unsupported or unhandled message type")
    void shouldCloseChannelImmediatelyOnUnsupportedMessageType() {
        CasualServer server = CasualServer.builder().serviceHandler(req -> null).build();

        EmbeddedChannel channel = new EmbeddedChannel(server.createInboundHandler());
        assertThat(channel.isOpen()).isTrue();

        // Send an unhandled frame type (e.g. ENQUEUE_REQUEST)
        CasualNWMessage<CasualNetworkTransmittable> unhandledMsg = new CasualNWMessage<>() {
            @Override
            public CasualNWMessageType getType() {
                return CasualNWMessageType.ENQUEUE_REQUEST;
            }

            @Override
            public UUID getCorrelationId() {
                return UUID.randomUUID();
            }

            @Override
            public CasualNetworkTransmittable getMessage() {
                return null;
            }

            @Override
            public List<byte[]> toNetworkBytes() {
                return List.of();
            }
        };

        channel.writeInbound(unhandledMsg);

        // Fail-fast guarantee: socket must be closed immediately to prevent client hanging
        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    @DisplayName("Should close channel on uncaught channel exception")
    void shouldCloseChannelOnUncaughtException() {
        CasualServer server = CasualServer.builder()
                .serviceHandler(req -> {
                    throw new RuntimeException("Unexpected internal failure");
                })
                .build();

        EmbeddedChannel channel = new EmbeddedChannel(server.createInboundHandler());
        assertThat(channel.isOpen()).isTrue();

        channel.pipeline().fireExceptionCaught(new RuntimeException("Simulated socket error"));

        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    @DisplayName("Should guard against double-start and transition ServerState cleanly on close")
    void shouldGuardDoubleStartAndTransitionServerStateCleanly() throws Exception {
        CasualServer server =
                CasualServer.builder().port(0).serviceHandler(req -> null).build();
        assertThat(server.getState()).isInstanceOf(CasualServer.ServerState.Stopped.class);
        assertThat(server.isRunning()).isFalse();

        try {
            server.start();
            assertThat(server.getState()).isInstanceOf(CasualServer.ServerState.Running.class);
            assertThat(server.isRunning()).isTrue();
            assertThat(server.getPort()).isPositive();

            assertThatThrownBy(server::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already running");
        } finally {
            server.close();
            // Idempotent second close must be safe
            server.close();
        }

        assertThat(server.getState()).isInstanceOf(CasualServer.ServerState.Stopped.class);
        assertThat(server.isRunning()).isFalse();
    }

    @Test
    @DisplayName("Should clean up Netty resources and stay Stopped when bind fails")
    void shouldCleanUpResourcesWhenBindFails() throws Exception {
        try (ServerSocket occupied = new ServerSocket(0)) {
            int busyPort = occupied.getLocalPort();
            CasualServer server = CasualServer.builder()
                    .port(busyPort)
                    .serviceHandler(req -> null)
                    .build();

            assertThatThrownBy(server::start).isInstanceOf(Throwable.class);
            assertThat(server.getState()).isInstanceOf(CasualServer.ServerState.Stopped.class);
            assertThat(server.isRunning()).isFalse();

            // close() after failed bind must remain safe
            server.close();
            assertThat(server.getState()).isInstanceOf(CasualServer.ServerState.Stopped.class);
        }
    }
}
