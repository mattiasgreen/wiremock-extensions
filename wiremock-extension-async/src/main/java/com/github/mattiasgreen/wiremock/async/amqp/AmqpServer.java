package com.github.mattiasgreen.wiremock.async.amqp;

import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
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
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
import org.apache.qpid.protonj2.types.messaging.Source;
import org.apache.qpid.protonj2.types.messaging.Target;
import org.apache.qpid.protonj2.types.transport.AMQPHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-process AMQP 1.0 mock server powered by Apache Qpid Proton-J2 and Netty.
 * Provides SASL anonymous authentication, credit flow control, and settlement tracking.
 */
public class AmqpServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AmqpServer.class);

    private final int port;
    private final Consumer<AsyncMessage> messageConsumer;
    private final Map<String, Deque<AsyncMessage>> stagedFeeds = new ConcurrentHashMap<>();
    private final List<Sender> activeSenders = new CopyOnWriteArrayList<>();
    private final List<String> settlementAudit = new CopyOnWriteArrayList<>();
    private final AtomicLong deliveryTagCounter = new AtomicLong(1);

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private ChannelFuture channelFuture;
    private volatile int boundPort = -1;

    public AmqpServer(int port, Consumer<AsyncMessage> messageConsumer) {
        this.port = port;
        this.messageConsumer = messageConsumer;
    }

    public synchronized void start() throws InterruptedException {
        if (boundPort > 0) {
            return;
        }

        bossGroup = new NioEventLoopGroup(
                1, Thread.ofPlatform().daemon(true).name("amqp-server-boss-", 0).factory());
        workerGroup = new NioEventLoopGroup(
                2,
                Thread.ofPlatform().daemon(true).name("amqp-server-worker-", 0).factory());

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

        channelFuture = bootstrap.bind(port).sync();
        InetSocketAddress localAddress =
                (InetSocketAddress) channelFuture.channel().localAddress();
        boundPort = localAddress.getPort();
        LOG.info("[AMQP-SERVER] In-process AMQP 1.0 server listening on port {}", boundPort);
    }

    public synchronized int getPort() {
        return boundPort;
    }

    public synchronized List<String> listQueues() {
        return Collections.unmodifiableList(new ArrayList<>(stagedFeeds.keySet()));
    }

    public synchronized List<AsyncMessage> peekQueue(String queue) {
        if (queue == null) {
            return Collections.emptyList();
        }
        Deque<AsyncMessage> q = stagedFeeds.get(queue);
        return q != null ? Collections.unmodifiableList(new ArrayList<>(q)) : Collections.emptyList();
    }

    public synchronized boolean deleteMessage(String queue, String messageId) {
        if (queue == null || messageId == null) {
            return false;
        }
        Deque<AsyncMessage> q = stagedFeeds.get(queue);
        return q != null && q.removeIf(m -> messageId.equals(m.id()));
    }

    public synchronized void purgeQueue(String queue) {
        if (queue == null) {
            return;
        }
        Deque<AsyncMessage> q = stagedFeeds.get(queue);
        if (q != null) {
            q.clear();
        }
    }

    public synchronized boolean isRunning() {
        return boundPort > 0 && channelFuture != null && channelFuture.channel().isActive();
    }

    public synchronized void stageFeedMessage(String queue, AsyncMessage message) {
        if (queue == null || message == null) {
            return;
        }
        stagedFeeds.computeIfAbsent(queue, k -> new ArrayDeque<>()).add(message);
        dispatchFeedsToMatchingSenders(queue);
    }

    public List<String> getSettlementAudit() {
        return Collections.unmodifiableList(settlementAudit);
    }

    private synchronized void dispatchFeedsToMatchingSenders(String queue) {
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

    private synchronized void drainQueueToSender(Sender sender, String queue) {
        Deque<AsyncMessage> feedQueue = stagedFeeds.get(queue);
        if (feedQueue == null) {
            return;
        }
        while (sender.getCredit() > 0 && !feedQueue.isEmpty()) {
            AsyncMessage msg = feedQueue.poll();
            if (msg == null) {
                break;
            }
            sendStagedMessage(sender, queue, msg);
        }
    }

    private void sendStagedMessage(Sender sender, String queue, AsyncMessage msg) {
        try {
            ProtonBuffer encoded = encodeOutboundMessage(queue, msg);
            OutgoingDelivery delivery = sender.next();
            byte[] tag = ("tag-" + deliveryTagCounter.getAndIncrement()).getBytes(StandardCharsets.UTF_8);
            delivery.setTag(tag);
            delivery.streamBytes(encoded, true);
            delivery.deliveryStateUpdatedHandler(d -> recordDeliveryDisposition(queue, d));
        } catch (ClientException e) {
            LOG.error(
                    "[AMQP-SERVER] Failed to encode and send AMQP message to queue {}: {}",
                    sanitizeForLog(queue),
                    sanitizeForLog(e.getMessage()),
                    e);
        }
    }

    private void recordDeliveryDisposition(String queue, OutgoingDelivery delivery) {
        String state = String.valueOf(
                        delivery.getRemoteState() != null
                                ? delivery.getRemoteState().getType()
                                : "SETTLED")
                .toUpperCase(Locale.ROOT);
        settlementAudit.add("DISPOSITION:" + queue + ":" + state);
        LOG.debug("[AMQP-SERVER] Delivery disposition updated for queue {}: {}", sanitizeForLog(queue), state);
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
    public synchronized void close() {
        stagedFeeds.clear();
        activeSenders.clear();
        settlementAudit.clear();
        boundPort = -1;

        if (channelFuture != null) {
            channelFuture.channel().close().syncUninterruptibly();
            channelFuture = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
            workerGroup = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
            bossGroup = null;
        }
        LOG.info("[AMQP-SERVER] AMQP 1.0 server stopped");
    }

    private static String sanitizeForLog(String value) {
        return Objects.toString(value, "").replaceAll("[\r\n]", "");
    }

    private class AmqpNettyHandler extends SimpleChannelInboundHandler<ByteBuf> {

        private Engine engine;

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            initEngine(ctx);
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            initEngine(ctx);
        }

        private synchronized void initEngine(ChannelHandlerContext ctx) {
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
            activeSenders.add(sender);

            sender.creditStateUpdateHandler(this::drainIfCreditAvailable);
            drainIfCreditAvailable(sender);

            sender.localDetachHandler(activeSenders::remove);
            sender.detachHandler(s -> {
                activeSenders.remove(s);
                s.detach();
            });
            sender.closeHandler(s -> {
                activeSenders.remove(s);
                s.close();
            });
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
            if (delivery.isPartial()) {
                return;
            }
            ProtonBuffer buffer = delivery.readAll();
            try {
                AsyncMessage asyncMsg = decodeInboundMessage(receiver, buffer);
                if (messageConsumer != null) {
                    messageConsumer.accept(asyncMsg);
                }
                delivery.disposition(Accepted.getInstance(), true);
                receiver.addCredit(1);
            } catch (ClientException e) {
                LOG.error("[AMQP-SERVER] Failed to decode inbound AMQP message: {}", sanitizeForLog(e.getMessage()), e);
            }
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
            if (engine != null) {
                engine.shutdown();
                engine = null;
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.error(
                    "[AMQP-SERVER] Connection error from {}: {}",
                    ctx.channel().remoteAddress(),
                    sanitizeForLog(cause.getMessage()));
            ctx.close();
        }
    }
}
