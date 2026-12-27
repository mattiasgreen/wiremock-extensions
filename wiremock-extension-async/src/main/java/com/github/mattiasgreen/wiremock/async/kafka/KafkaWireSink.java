package com.github.mattiasgreen.wiremock.async.kafka;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * In-process Netty TCP server hosting an ultra-lightweight Kafka wire sink (API versions, Metadata,
 * InitProducerId, Produce, Fetch, ListOffsets, consumer group coordination) with zero external
 * broker daemons.
 *
 * <p>Owns a single shared {@link KafkaTopicLogCoordinator} injected into every per-connection
 * {@link KafkaWireCodec}, and runs Netty {@link NioEventLoopGroup}s on daemon platform threads.
 *
 * <p><b>Note:</b> This is Beta functionality subject to evolution.
 */
public class KafkaWireSink implements AutoCloseable {

    private sealed interface SinkState {
        record Stopped() implements SinkState {}

        record Running(EventLoopGroup bossGroup, EventLoopGroup workerGroup, Channel serverChannel, int boundPort)
                implements SinkState {}
    }

    private static final SinkState STOPPED = new SinkState.Stopped();

    private final int requestedPort;
    private final Consumer<KafkaProduceRecord> recordConsumer;
    private final KafkaTopicLogCoordinator coordinator = new KafkaTopicLogCoordinator();
    private final AtomicReference<SinkState> state = new AtomicReference<>(STOPPED);

    public KafkaWireSink(int port, Consumer<KafkaProduceRecord> recordConsumer) {
        this.requestedPort = port;
        this.recordConsumer = Objects.requireNonNullElse(recordConsumer, r -> {});
    }

    public void stageRecord(KafkaProduceRecord record) {
        coordinator.stage(record);
    }

    public List<KafkaProduceRecord> getStagedRecords() {
        return coordinator.getAllRecords();
    }

    public boolean deleteStagedRecord(String topic, String keyOrId) {
        return coordinator.deleteRecord(topic, keyOrId);
    }

    public void purgeTopic(String topic) {
        coordinator.purgeTopic(topic);
    }

    public void start() throws InterruptedException {
        if (isRunning()) {
            return;
        }

        EventLoopGroup bossGroup = new NioEventLoopGroup(
                1, Thread.ofPlatform().daemon(true).name("kafka-sink-boss-", 0).factory());
        EventLoopGroup workerGroup = new NioEventLoopGroup(
                2,
                Thread.ofPlatform().daemon(true).name("kafka-sink-worker-", 0).factory());

        Channel boundChannel = null;
        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            InetSocketAddress localAddress = ch.localAddress();
                            int effectivePort = localAddress != null && localAddress.getPort() > 0
                                    ? localAddress.getPort()
                                    : getPort();
                            ch.pipeline().addLast(new KafkaWireCodec(effectivePort, coordinator, recordConsumer));
                        }
                    });

            boundChannel = bootstrap.bind(requestedPort).sync().channel();
            int actualPort = ((InetSocketAddress) boundChannel.localAddress()).getPort();
            SinkState.Running running = new SinkState.Running(bossGroup, workerGroup, boundChannel, actualPort);
            if (!state.compareAndSet(STOPPED, running)) {
                shutdownResources(boundChannel, workerGroup, bossGroup);
            }
        } catch (InterruptedException e) {
            shutdownResources(boundChannel, workerGroup, bossGroup);
            throw e;
        } catch (RuntimeException | Error e) {
            shutdownResources(boundChannel, workerGroup, bossGroup);
            throw e;
        }
    }

    public int getPort() {
        return state.get() instanceof SinkState.Running running ? running.boundPort() : 0;
    }

    public boolean isRunning() {
        return state.get() instanceof SinkState.Running running
                && running.serverChannel().isActive();
    }

    boolean isEventLoopVirtual() throws InterruptedException, ExecutionException, TimeoutException {
        if (!(state.get() instanceof SinkState.Running running)) {
            return false;
        }
        boolean bossVirtual = running.bossGroup()
                .submit(() -> Thread.currentThread().isVirtual())
                .get(5, TimeUnit.SECONDS);
        boolean workerVirtual = running.workerGroup()
                .submit(() -> Thread.currentThread().isVirtual())
                .get(5, TimeUnit.SECONDS);
        return bossVirtual || workerVirtual;
    }

    @Override
    public void close() {
        SinkState previous = state.getAndSet(STOPPED);
        coordinator.clear();
        if (previous instanceof SinkState.Running running) {
            shutdownResources(running.serverChannel(), running.workerGroup(), running.bossGroup());
        }
    }

    private static void shutdownResources(Channel channel, EventLoopGroup workerGroup, EventLoopGroup bossGroup) {
        if (channel != null) {
            try {
                channel.close().sync();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
        }
    }
}
