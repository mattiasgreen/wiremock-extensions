package com.github.mattiasgreen.wiremock.async.amqp;

import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.apache.qpid.protonj2.buffer.ProtonBuffer;
import org.apache.qpid.protonj2.buffer.ProtonBufferAllocator;
import org.apache.qpid.protonj2.client.AdvancedMessage;
import org.apache.qpid.protonj2.client.Message;
import org.apache.qpid.protonj2.client.exceptions.ClientException;
import org.apache.qpid.protonj2.client.impl.ClientMessageSupport;
import org.apache.qpid.protonj2.engine.Connection;
import org.apache.qpid.protonj2.engine.Engine;
import org.apache.qpid.protonj2.engine.EngineFactory;
import org.apache.qpid.protonj2.engine.IncomingDelivery;
import org.apache.qpid.protonj2.engine.OutgoingDelivery;
import org.apache.qpid.protonj2.engine.Receiver;
import org.apache.qpid.protonj2.engine.Sender;
import org.apache.qpid.protonj2.engine.Session;
import org.apache.qpid.protonj2.engine.sasl.SaslOutcome;
import org.apache.qpid.protonj2.engine.sasl.SaslServerContext;
import org.apache.qpid.protonj2.engine.sasl.SaslServerListener;
import org.apache.qpid.protonj2.types.Symbol;
import org.apache.qpid.protonj2.types.messaging.Accepted;
import org.apache.qpid.protonj2.types.messaging.ApplicationProperties;
import org.apache.qpid.protonj2.types.messaging.Data;
import org.apache.qpid.protonj2.types.messaging.Properties;
import org.apache.qpid.protonj2.types.messaging.Rejected;
import org.apache.qpid.protonj2.types.messaging.Source;
import org.apache.qpid.protonj2.types.messaging.Target;
import org.apache.qpid.protonj2.types.transport.AMQPHeader;
import org.apache.qpid.protonj2.types.transport.AmqpError;
import org.apache.qpid.protonj2.types.transport.ErrorCondition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-process AMQP 1.0 mock server powered by Apache Qpid Proton-J2 and Netty.
 * Provides SASL anonymous authentication, credit flow control, and settlement tracking.
 */
public class AmqpServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AmqpServer.class);

    static final int MAX_DELIVERY_BYTES = 16 * 1024 * 1024;
    static final int MAX_SETTLEMENT_AUDIT_SIZE = 10_000;

    private sealed interface ServerState {
        record Stopped() implements ServerState {}

        record Running(EventLoopGroup bossGroup, EventLoopGroup workerGroup, Channel serverChannel, int boundPort)
                implements ServerState {}
    }

    private static final ServerState STOPPED = new ServerState.Stopped();

    private final int port;
    private final Consumer<AsyncMessage> messageConsumer;
    private final Map<String, Deque<AsyncMessage>> stagedFeeds = new ConcurrentHashMap<>();
    private final List<Sender> activeSenders = new CopyOnWriteArrayList<>();
    private final Deque<String> settlementAudit = new ArrayDeque<>();
    private final Object auditLock = new Object();
    private final AtomicLong deliveryTagCounter = new AtomicLong(1);
    private final AtomicReference<ServerState> state = new AtomicReference<>(STOPPED);

    public AmqpServer(int port, Consumer<AsyncMessage> messageConsumer) {
        this.port = port;
        this.messageConsumer = messageConsumer;
    }

    public void start() throws InterruptedException {
        if (state.get() instanceof ServerState.Running) {
            return;
        }

        EventLoopGroup bossGroup = new NioEventLoopGroup(
                1, Thread.ofPlatform().daemon(true).name("amqp-server-boss-", 0).factory());
        EventLoopGroup workerGroup = new NioEventLoopGroup(
                2,
                Thread.ofPlatform().daemon(true).name("amqp-server-worker-", 0).factory());

        Channel boundChannel = null;
        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new AmqpNettyHandler());
                        }
                    });

            boundChannel = bootstrap.bind(port).sync().channel();
            int actualPort = ((InetSocketAddress) boundChannel.localAddress()).getPort();
            ServerState.Running running = new ServerState.Running(bossGroup, workerGroup, boundChannel, actualPort);
            if (!state.compareAndSet(STOPPED, running)) {
                shutdownResources(boundChannel, workerGroup, bossGroup);
                return;
            }
            LOG.info("[AMQP-SERVER] In-process AMQP 1.0 server listening on port {}", actualPort);
        } catch (InterruptedException e) {
            shutdownResources(boundChannel, workerGroup, bossGroup);
            throw e;
        } catch (RuntimeException | Error e) {
            shutdownResources(boundChannel, workerGroup, bossGroup);
            throw e;
        }
    }

    public int getPort() {
        return state.get() instanceof ServerState.Running running ? running.boundPort() : -1;
    }

    public List<String> listQueues() {
        return Collections.unmodifiableList(new ArrayList<>(stagedFeeds.keySet()));
    }

    public List<AsyncMessage> peekQueue(String queue) {
        if (queue == null) {
            return Collections.emptyList();
        }
        Deque<AsyncMessage> q = stagedFeeds.get(queue);
        return q != null ? Collections.unmodifiableList(new ArrayList<>(q)) : Collections.emptyList();
    }

    public boolean deleteMessage(String queue, String messageId) {
        if (queue == null || messageId == null) {
            return false;
        }
        Deque<AsyncMessage> q = stagedFeeds.get(queue);
        return q != null && q.removeIf(m -> messageId.equals(m.id()));
    }

    public void purgeQueue(String queue) {
        if (queue == null) {
            return;
        }
        Deque<AsyncMessage> q = stagedFeeds.get(queue);
        if (q != null) {
            q.clear();
        }
    }

    public boolean isRunning() {
        return state.get() instanceof ServerState.Running running
                && running.boundPort() > 0
                && running.serverChannel().isActive();
    }

    public void stageFeedMessage(String queue, AsyncMessage message) {
        if (queue == null || message == null) {
            return;
        }
        stagedFeeds.computeIfAbsent(queue, k -> new ConcurrentLinkedDeque<>()).add(message);
        dispatchFeedsToMatchingSenders(queue);
    }

    public List<String> getSettlementAudit() {
        synchronized (auditLock) {
            return List.copyOf(settlementAudit);
        }
    }

    private void recordAuditEntry(String entry) {
        synchronized (auditLock) {
            while (settlementAudit.size() >= MAX_SETTLEMENT_AUDIT_SIZE) {
                settlementAudit.pollFirst();
            }
            settlementAudit.addLast(entry);
        }
    }

    private void dispatchFeedsToMatchingSenders(String queue) {
        for (Sender sender : activeSenders) {
            if (isSenderSubscribedTo(sender, queue)) {
                drainQueueToSender(sender, queue);
            }
        }
    }

    private static boolean isSenderSubscribedTo(Sender sender, String queue) {
        return sender.isSendable()
                && sender.getRemoteSource() != null
                && queue.equals(sender.getRemoteSource().getAddress());
    }

    private void drainQueueToSender(Sender sender, String queue) {
        Deque<AsyncMessage> feedQueue = stagedFeeds.get(queue);
        if (feedQueue == null) {
            return;
        }
        synchronized (feedQueue) {
            while (sender.getCredit() > 0) {
                AsyncMessage msg = feedQueue.peek();
                if (msg == null) {
                    break;
                }
                ProtonBuffer encoded = tryEncodeOutboundMessage(queue, msg);
                if (encoded == null) {
                    break;
                }
                feedQueue.poll();
                dispatchEncodedMessage(sender, queue, encoded);
            }
        }
    }

    private ProtonBuffer tryEncodeOutboundMessage(String queue, AsyncMessage msg) {
        try {
            return encodeOutboundMessage(queue, msg);
        } catch (ClientException e) {
            LOG.error(
                    "[AMQP-SERVER] Failed to encode AMQP message for queue {}: {}",
                    sanitizeForLog(queue),
                    sanitizeForLog(e.getMessage()));
            return null;
        }
    }

    private void dispatchEncodedMessage(Sender sender, String queue, ProtonBuffer encoded) {
        OutgoingDelivery delivery = sender.next();
        byte[] tag = ("tag-" + deliveryTagCounter.getAndIncrement()).getBytes(StandardCharsets.UTF_8);
        delivery.setTag(tag);
        delivery.streamBytes(encoded, true);
        delivery.deliveryStateUpdatedHandler(d -> recordDeliveryDisposition(queue, d));
    }

    private void recordDeliveryDisposition(String queue, OutgoingDelivery delivery) {
        String stateLabel = String.valueOf(
                        delivery.getRemoteState() != null
                                ? delivery.getRemoteState().getType()
                                : "SETTLED")
                .toUpperCase(Locale.ROOT);
        recordAuditEntry("DISPOSITION:" + queue + ":" + stateLabel);
        LOG.debug(
                "[AMQP-SERVER] Delivery disposition updated for queue {}: {}",
                sanitizeForLog(queue),
                sanitizeForLog(stateLabel));
    }

    private static ProtonBuffer encodeOutboundMessage(String queue, AsyncMessage msg) throws ClientException {
        AdvancedMessage<byte[]> advMsg = AdvancedMessage.create();
        advMsg.properties(buildAmqpProperties(queue, msg));
        if (msg.headers() != null && !msg.headers().isEmpty()) {
            advMsg.applicationProperties(new ApplicationProperties(new HashMap<>(msg.headers())));
        }
        byte[] payloadBytes = msg.payload() != null ? msg.payload().getBytes(StandardCharsets.UTF_8) : new byte[0];
        advMsg.addBodySection(new Data(payloadBytes));
        return ClientMessageSupport.encodeMessage(advMsg, null, ProtonBufferAllocator.defaultAllocator());
    }

    private static Properties buildAmqpProperties(String queue, AsyncMessage msg) {
        Properties props = new Properties();
        if (msg.id() != null && !msg.id().isBlank()) {
            props.setMessageId(msg.id());
        }
        if (msg.correlationId() != null && !msg.correlationId().isBlank()) {
            props.setCorrelationId(msg.correlationId());
        }
        if (msg.replyTo() != null && !msg.replyTo().isBlank()) {
            props.setReplyTo(msg.replyTo());
        }
        props.setTo(queue);
        return props;
    }

    @Override
    public void close() {
        ServerState previous = state.getAndSet(STOPPED);
        stagedFeeds.clear();
        activeSenders.clear();
        synchronized (auditLock) {
            settlementAudit.clear();
        }
        if (previous instanceof ServerState.Running running) {
            shutdownResources(running.serverChannel(), running.workerGroup(), running.bossGroup());
        }
        LOG.info("[AMQP-SERVER] AMQP 1.0 server stopped");
    }

    private static void shutdownResources(Channel channel, EventLoopGroup workerGroup, EventLoopGroup bossGroup) {
        if (channel != null) {
            channel.close().syncUninterruptibly();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
        }
    }

    private static String sanitizeForLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }

    private class AmqpNettyHandler extends SimpleChannelInboundHandler<ByteBuf> {

        private final List<Sender> connectionSenders = new ArrayList<>();
        private Engine engine;

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            initEngine(ctx);
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            initEngine(ctx);
        }

        private void initEngine(ChannelHandlerContext ctx) {
            if (engine != null) {
                return;
            }
            engine = EngineFactory.PROTON.createEngine();
            configureSasl(engine);
            configureOutputHandler(engine, ctx);
            configureConnectionLifecycle(engine.start());
        }

        private void configureSasl(Engine protonEngine) {
            protonEngine.saslDriver().server().setListener(new SaslServerListener() {
                @Override
                public void handleSaslHeader(SaslServerContext context, AMQPHeader header) {
                    context.sendMechanisms(
                            new Symbol[] {Symbol.getSASLSymbol("ANONYMOUS"), Symbol.getSASLSymbol("PLAIN")});
                }

                @Override
                public void handleSaslInit(SaslServerContext context, Symbol mechanism, ProtonBuffer initResponse) {
                    context.sendOutcome(SaslOutcome.SASL_OK, null);
                }

                @Override
                public void handleSaslResponse(SaslServerContext context, ProtonBuffer response) {
                    context.sendOutcome(SaslOutcome.SASL_OK, null);
                }
            });
        }

        private void configureOutputHandler(Engine protonEngine, ChannelHandlerContext ctx) {
            protonEngine.outputHandler(buffer -> {
                int readable = buffer.getReadableBytes();
                byte[] bytes = new byte[readable];
                buffer.copyInto(buffer.getReadOffset(), bytes, 0, readable);
                ctx.writeAndFlush(Unpooled.wrappedBuffer(bytes));
            });
        }

        private void configureConnectionLifecycle(Connection connection) {
            connection.openHandler(c -> {
                c.setContainerId("wiremock-amqp-server");
                c.open();
            });
            connection.closeHandler(Connection::close);
            connection.sessionOpenHandler(session -> {
                session.closeHandler(Session::close);
                session.open();
            });
            connection.senderOpenHandler(this::handleSenderOpen);
            connection.receiverOpenHandler(this::handleReceiverOpen);
        }

        private void handleSenderOpen(Sender sender) {
            Source remoteSource = sender.getRemoteSource();
            if (remoteSource != null) {
                sender.setSource(remoteSource.copy());
            }
            sender.open();
            connectionSenders.add(sender);
            activeSenders.add(sender);

            sender.creditStateUpdateHandler(this::drainIfCreditAvailable);
            drainIfCreditAvailable(sender);

            sender.localDetachHandler(this::removeSender);
            sender.detachHandler(s -> {
                removeSender(s);
                s.detach();
            });
            sender.closeHandler(s -> {
                removeSender(s);
                s.close();
            });
        }

        private void removeSender(Sender sender) {
            connectionSenders.remove(sender);
            activeSenders.remove(sender);
        }

        private void drainIfCreditAvailable(Sender sender) {
            if (sender.getCredit() > 0 && sender.getRemoteSource() != null) {
                drainQueueToSender(sender, sender.getRemoteSource().getAddress());
            }
        }

        private void handleReceiverOpen(Receiver receiver) {
            Target remoteTarget = receiver.getRemoteTarget();
            if (remoteTarget != null) {
                receiver.setTarget(remoteTarget.copy());
            }
            receiver.open();
            receiver.addCredit(100);
            receiver.detachHandler(Receiver::detach);
            receiver.closeHandler(Receiver::close);
            receiver.deliveryReadHandler(delivery -> handleInboundDelivery(receiver, delivery));
        }

        private void handleInboundDelivery(Receiver receiver, IncomingDelivery delivery) {
            if (delivery.available() > MAX_DELIVERY_BYTES) {
                rejectAndReplenish(receiver, delivery, AmqpError.RESOURCE_LIMIT_EXCEEDED, "Delivery exceeds max size");
                return;
            }
            if (delivery.isPartial()) {
                return;
            }
            ProtonBuffer buffer = delivery.readAll();
            if (buffer.getReadableBytes() > MAX_DELIVERY_BYTES) {
                rejectAndReplenish(receiver, delivery, AmqpError.RESOURCE_LIMIT_EXCEEDED, "Delivery exceeds max size");
                return;
            }
            try {
                AsyncMessage asyncMsg = decodeInboundMessage(receiver, buffer);
                if (messageConsumer != null) {
                    messageConsumer.accept(asyncMsg);
                }
                delivery.disposition(Accepted.getInstance(), true);
                receiver.addCredit(1);
            } catch (ClientException | RuntimeException e) {
                String safeMsg = e.getMessage() == null
                        ? ""
                        : e.getMessage().replace('\r', '_').replace('\n', '_');
                LOG.error("[AMQP-SERVER] Failed to decode inbound AMQP message: {}", safeMsg);
                rejectAndReplenish(receiver, delivery, AmqpError.DECODE_ERROR, "Malformed AMQP delivery");
            }
        }

        private void rejectAndReplenish(
                Receiver receiver, IncomingDelivery delivery, Symbol errorCondition, String description) {
            delivery.disposition(new Rejected(new ErrorCondition(errorCondition, description)), true);
            receiver.addCredit(1);
        }

        private AsyncMessage decodeInboundMessage(Receiver receiver, ProtonBuffer buffer) throws ClientException {
            Message<?> decoded = ClientMessageSupport.decodeMessage(buffer, null);
            String destination = resolveInboundDestination(receiver, decoded);
            String correlationId = decoded.correlationId() != null ? String.valueOf(decoded.correlationId()) : null;
            String messageId = decoded.messageId() != null
                    ? String.valueOf(decoded.messageId())
                    : UUID.randomUUID().toString();
            Map<String, String> headers = new HashMap<>();
            decoded.forEachProperty((k, v) -> headers.put(k, String.valueOf(v)));

            return AsyncMessage.builder()
                    .id(messageId)
                    .correlationId(correlationId)
                    .replyTo(decoded.replyTo())
                    .destination(destination)
                    .protocol("amqp")
                    .payload(extractBodyAsString(decoded.body()))
                    .headers(headers)
                    .build();
        }

        private String resolveInboundDestination(Receiver receiver, Message<?> decoded) throws ClientException {
            if (receiver.getRemoteTarget() instanceof Target target && target.getAddress() != null) {
                return target.getAddress();
            }
            return decoded.to() != null ? decoded.to() : "default";
        }

        private String extractBodyAsString(Object body) {
            if (body instanceof byte[] bytes) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
            if (body instanceof String text) {
                return text;
            }
            return body != null ? String.valueOf(body) : "";
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
            initEngine(ctx);
            if (engine != null && engine.isRunning()) {
                byte[] bytes = new byte[msg.readableBytes()];
                msg.readBytes(bytes);
                engine.ingest(ProtonBufferAllocator.defaultAllocator().copy(bytes));
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            activeSenders.removeAll(connectionSenders);
            connectionSenders.clear();
            if (engine != null) {
                engine.shutdown();
                engine = null;
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            String remote = String.valueOf(ctx.channel().remoteAddress())
                    .replace('\r', '_')
                    .replace('\n', '_');
            String err = cause.getMessage() == null
                    ? ""
                    : cause.getMessage().replace('\r', '_').replace('\n', '_');
            LOG.error("[AMQP-SERVER] Connection error from {}: {}", remote, err);
            ctx.close();
        }
    }
}
