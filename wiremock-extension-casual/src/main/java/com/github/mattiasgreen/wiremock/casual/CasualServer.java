package com.github.mattiasgreen.wiremock.casual;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.Future;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import javax.transaction.xa.Xid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.flags.AtmiFlags;
import se.laz.casual.api.network.protocol.messages.CasualNWMessage;
import se.laz.casual.api.network.protocol.messages.CasualNWMessageType;
import se.laz.casual.api.network.protocol.messages.exception.CasualProtocolException;
import se.laz.casual.api.xa.XAReturnCode;
import se.laz.casual.api.xa.XID;
import se.laz.casual.network.CasualNWMessageDecoder;
import se.laz.casual.network.CasualNWMessageEncoder;
import se.laz.casual.network.ProtocolMatcher;
import se.laz.casual.network.ProtocolVersion;
import se.laz.casual.network.inbound.ProtocolVersionValueHolder;
import se.laz.casual.network.protocol.messages.CasualNWMessageImpl;
import se.laz.casual.network.protocol.messages.domain.CasualDomainConnectReplyMessage;
import se.laz.casual.network.protocol.messages.domain.CasualDomainConnectRequestMessage;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryReplyMessage;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryRequestMessage;
import se.laz.casual.network.protocol.messages.domain.Queue;
import se.laz.casual.network.protocol.messages.domain.Service;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueReplyMessage;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueRequestMessage;
import se.laz.casual.network.protocol.messages.queue.CasualEnqueueReplyMessage;
import se.laz.casual.network.protocol.messages.queue.CasualEnqueueRequestMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackRequestMessage;

/**
 * In-process Casual Domain Gateway server listening on a TCP port using Netty.
 */
public class CasualServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CasualServer.class);

    static {
        CasualProtocolConfig.ensureInitialized();
    }

    @FunctionalInterface
    public interface ServiceHandler {
        CasualServiceCallReplyMessage handle(CasualServiceCallRequestMessage request);

        default CasualServiceCallReplyMessage handle(
                CasualServiceCallRequestMessage request, java.net.SocketAddress remoteAddress) {
            return handle(request);
        }
    }

    @FunctionalInterface
    public interface DiscoveryHandler {
        List<Service> discover(List<String> serviceNames);

        default List<Service> discover(CasualDomainDiscoveryRequestMessage request) {
            return discover(request != null ? request.getServiceNames() : Collections.emptyList());
        }
    }

    public interface QueueHandler {
        CasualEnqueueReplyMessage enqueue(CasualEnqueueRequestMessage request, ProtocolVersion version);

        CasualDequeueReplyMessage dequeue(CasualDequeueRequestMessage request, ProtocolVersion version);
    }

    @FunctionalInterface
    public interface QueueDiscoveryHandler {
        List<Queue> discover(List<String> queueNames, ProtocolVersion version);
    }

    public interface TransactionHandler {
        CasualTransactionResourcePrepareReplyMessage prepare(CasualTransactionResourcePrepareRequestMessage request);

        CasualTransactionResourceCommitReplyMessage commit(CasualTransactionResourceCommitRequestMessage request);

        CasualTransactionResourceRollbackReplyMessage rollback(CasualTransactionResourceRollbackRequestMessage request);
    }

    private static final long SHUTDOWN_DRAIN_SECONDS = 2L;

    /**
     * Sealed lifecycle state for {@link CasualServer}, replacing scattered nullable fields.
     */
    public sealed interface ServerState permits ServerState.Stopped, ServerState.Running {

        record Stopped() implements ServerState {}

        record Running(
                EventLoopGroup bossGroup,
                EventLoopGroup workerGroup,
                ExecutorService requestExecutor,
                Channel channel,
                int boundPort)
                implements ServerState {
            public Running {
                Objects.requireNonNull(bossGroup, "bossGroup must not be null");
                Objects.requireNonNull(workerGroup, "workerGroup must not be null");
                Objects.requireNonNull(requestExecutor, "requestExecutor must not be null");
                Objects.requireNonNull(channel, "channel must not be null");
            }
        }
    }

    private final int port;
    private final UUID domainId;
    private final String domainName;
    private final ServiceHandler serviceHandler;
    private final DiscoveryHandler discoveryHandler;
    private final TransactionHandler transactionHandler;
    private final QueueHandler queueHandler;
    private final QueueDiscoveryHandler queueDiscoveryHandler;
    private final int workerThreads;

    private final AtomicReference<ServerState> state = new AtomicReference<>(new ServerState.Stopped());

    public CasualServer(
            int port,
            UUID domainId,
            String domainName,
            ServiceHandler serviceHandler,
            DiscoveryHandler discoveryHandler) {
        this(port, domainId, domainName, serviceHandler, discoveryHandler, null, null, null);
    }

    public CasualServer(
            int port,
            UUID domainId,
            String domainName,
            ServiceHandler serviceHandler,
            DiscoveryHandler discoveryHandler,
            TransactionHandler transactionHandler) {
        this(port, domainId, domainName, serviceHandler, discoveryHandler, transactionHandler, null, null);
    }

    public CasualServer(
            int port,
            UUID domainId,
            String domainName,
            ServiceHandler serviceHandler,
            DiscoveryHandler discoveryHandler,
            TransactionHandler transactionHandler,
            QueueHandler queueHandler,
            QueueDiscoveryHandler queueDiscoveryHandler) {
        this(
                port,
                domainId,
                domainName,
                serviceHandler,
                discoveryHandler,
                transactionHandler,
                queueHandler,
                queueDiscoveryHandler,
                0);
    }

    public CasualServer(
            int port,
            UUID domainId,
            String domainName,
            ServiceHandler serviceHandler,
            DiscoveryHandler discoveryHandler,
            TransactionHandler transactionHandler,
            QueueHandler queueHandler,
            QueueDiscoveryHandler queueDiscoveryHandler,
            int workerThreads) {
        this.port = port;
        this.domainId = Objects.requireNonNull(domainId, "domainId must not be null");
        this.domainName = Objects.requireNonNull(domainName, "domainName must not be null");
        this.serviceHandler = Objects.requireNonNull(serviceHandler, "serviceHandler must not be null");
        this.discoveryHandler = discoveryHandler;
        this.transactionHandler = transactionHandler;
        this.queueHandler = queueHandler;
        this.queueDiscoveryHandler = queueDiscoveryHandler;
        this.workerThreads = Math.max(0, workerThreads);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private int port = 0;
        private UUID domainId = UUID.randomUUID();
        private String domainName = "casual-server";
        private ServiceHandler serviceHandler;
        private DiscoveryHandler discoveryHandler;
        private TransactionHandler transactionHandler;
        private QueueHandler queueHandler;
        private QueueDiscoveryHandler queueDiscoveryHandler;
        private int workerThreads = 0;

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder domainId(UUID domainId) {
            this.domainId = domainId;
            return this;
        }

        public Builder domainName(String domainName) {
            this.domainName = domainName;
            return this;
        }

        public Builder serviceHandler(ServiceHandler serviceHandler) {
            this.serviceHandler = serviceHandler;
            return this;
        }

        public Builder discoveryHandler(DiscoveryHandler discoveryHandler) {
            this.discoveryHandler = discoveryHandler;
            return this;
        }

        public Builder transactionHandler(TransactionHandler transactionHandler) {
            this.transactionHandler = transactionHandler;
            return this;
        }

        public Builder queueHandler(QueueHandler queueHandler) {
            this.queueHandler = queueHandler;
            return this;
        }

        public Builder queueDiscoveryHandler(QueueDiscoveryHandler queueDiscoveryHandler) {
            this.queueDiscoveryHandler = queueDiscoveryHandler;
            return this;
        }

        public Builder workerThreads(int workerThreads) {
            this.workerThreads = Math.max(0, workerThreads);
            return this;
        }

        public CasualServer build() {
            return new CasualServer(
                    port,
                    domainId,
                    domainName,
                    serviceHandler,
                    discoveryHandler,
                    transactionHandler,
                    queueHandler,
                    queueDiscoveryHandler,
                    workerThreads);
        }
    }

    public synchronized void start() throws InterruptedException {
        if (state.get() instanceof ServerState.Running running) {
            throw new IllegalStateException("CasualServer is already running on port " + running.boundPort());
        }

        EventLoopGroup bossGroup = new NioEventLoopGroup(1);
        EventLoopGroup workerGroup = workerThreads > 0 ? new NioEventLoopGroup(workerThreads) : new NioEventLoopGroup();
        ExecutorService requestExecutor = Executors.newVirtualThreadPerTaskExecutor();
        Channel channel = null;
        try {
            ServerBootstrap bootstrap = createBootstrap(bossGroup, workerGroup);
            ChannelFuture channelFuture = bootstrap.bind(port).sync();
            channel = channelFuture.channel();
            InetSocketAddress socketAddress = (InetSocketAddress) channel.localAddress();
            int boundPort = socketAddress.getPort();
            state.set(new ServerState.Running(bossGroup, workerGroup, requestExecutor, channel, boundPort));
            LOG.info("CasualServer listening on TCP port {}", boundPort);
        } catch (Throwable t) {
            shutdownResources(channel, bossGroup, workerGroup, requestExecutor);
            throw t;
        }
    }

    private ServerBootstrap createBootstrap(EventLoopGroup bossGroup, EventLoopGroup workerGroup) {
        ServerBootstrap bootstrap = new ServerBootstrap();
        return bootstrap
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ProtocolVersionValueHolder protocolHolder = ProtocolVersionValueHolder.of();
                        ch.pipeline().addLast(CasualNWMessageDecoder.of(protocolHolder));
                        ch.pipeline().addLast(CasualNWMessageEncoder.of());
                        ch.pipeline().addLast(new ServerInboundHandler(protocolHolder));
                    }
                });
    }

    public ServerState getState() {
        return state.get();
    }

    public int getPort() {
        return state.get() instanceof ServerState.Running running ? running.boundPort() : port;
    }

    public boolean isRunning() {
        return state.get() instanceof ServerState.Running running
                && running.channel().isOpen();
    }

    @Override
    public synchronized void close() {
        ServerState previous = state.getAndSet(new ServerState.Stopped());
        if (!(previous instanceof ServerState.Running running)) {
            return;
        }
        shutdownResources(running.channel(), running.bossGroup(), running.workerGroup(), running.requestExecutor());
        LOG.info("CasualServer stopped");
    }

    private static void shutdownResources(
            Channel channel, EventLoopGroup bossGroup, EventLoopGroup workerGroup, ExecutorService requestExecutor) {
        if (channel != null) {
            channel.close().awaitUninterruptibly(SHUTDOWN_DRAIN_SECONDS, TimeUnit.SECONDS);
        }
        drainExecutor(requestExecutor);
        Future<?> workerShutdown = workerGroup.shutdownGracefully(0, SHUTDOWN_DRAIN_SECONDS, TimeUnit.SECONDS);
        Future<?> bossShutdown = bossGroup.shutdownGracefully(0, SHUTDOWN_DRAIN_SECONDS, TimeUnit.SECONDS);
        workerShutdown.awaitUninterruptibly(SHUTDOWN_DRAIN_SECONDS, TimeUnit.SECONDS);
        bossShutdown.awaitUninterruptibly(SHUTDOWN_DRAIN_SECONDS, TimeUnit.SECONDS);
    }

    private static void drainExecutor(ExecutorService executor) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_DRAIN_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public ServerInboundHandler createInboundHandler() {
        return new ServerInboundHandler(ProtocolVersionValueHolder.of());
    }

    public ServerInboundHandler createInboundHandler(ProtocolVersionValueHolder protocolHolder) {
        return new ServerInboundHandler(protocolHolder);
    }

    public class ServerInboundHandler extends SimpleChannelInboundHandler<CasualNWMessage<?>> {

        private final ProtocolVersionValueHolder protocolHolder;
        private final Map<CasualNWMessageType, BiConsumer<ChannelHandlerContext, CasualNWMessage<?>>> frameHandlers;

        public ServerInboundHandler() {
            this(ProtocolVersionValueHolder.of());
        }

        public ServerInboundHandler(ProtocolVersionValueHolder protocolHolder) {
            this.protocolHolder = Objects.requireNonNull(protocolHolder, "protocolHolder cannot be null");
            this.frameHandlers = buildFrameHandlers();
        }

        @SuppressWarnings("unchecked")
        private Map<CasualNWMessageType, BiConsumer<ChannelHandlerContext, CasualNWMessage<?>>> buildFrameHandlers() {
            Map<CasualNWMessageType, BiConsumer<ChannelHandlerContext, CasualNWMessage<?>>> handlers =
                    new EnumMap<>(CasualNWMessageType.class);
            handlers.put(
                    CasualNWMessageType.DOMAIN_CONNECT_REQUEST,
                    (ctx, msg) -> handleDomainConnect(ctx, (CasualNWMessage<CasualDomainConnectRequestMessage>) msg));
            handlers.put(
                    CasualNWMessageType.DOMAIN_DISCOVERY_REQUEST,
                    (ctx, msg) -> dispatch(
                            ctx,
                            () -> handleDomainDiscovery(
                                    ctx, (CasualNWMessage<CasualDomainDiscoveryRequestMessage>) msg)));
            BiConsumer<ChannelHandlerContext, CasualNWMessage<?>> serviceCallDispatcher = (ctx, msg) ->
                    dispatch(ctx, () -> handleServiceCall(ctx, (CasualNWMessage<CasualServiceCallRequestMessage>) msg));
            handlers.put(CasualNWMessageType.SERVICE_CALL_REQUEST, serviceCallDispatcher);
            handlers.put(CasualNWMessageType.SERVICE_CALL_REQUEST_V_1_3, serviceCallDispatcher);
            handlers.put(CasualNWMessageType.SERVICE_CALL_REQUEST_V_1_5, serviceCallDispatcher);
            handlers.put(
                    CasualNWMessageType.PREPARE_REQUEST,
                    (ctx, msg) -> dispatch(
                            ctx,
                            () -> handlePrepare(
                                    ctx, (CasualNWMessage<CasualTransactionResourcePrepareRequestMessage>) msg)));
            handlers.put(
                    CasualNWMessageType.COMMIT_REQUEST,
                    (ctx, msg) -> dispatch(
                            ctx,
                            () -> handleCommit(
                                    ctx, (CasualNWMessage<CasualTransactionResourceCommitRequestMessage>) msg)));
            handlers.put(
                    CasualNWMessageType.REQUEST_ROLLBACK,
                    (ctx, msg) -> dispatch(
                            ctx,
                            () -> handleRollback(
                                    ctx, (CasualNWMessage<CasualTransactionResourceRollbackRequestMessage>) msg)));
            handlers.put(
                    CasualNWMessageType.ENQUEUE_REQUEST,
                    (ctx, msg) -> handleEnqueue(ctx, (CasualNWMessage<CasualEnqueueRequestMessage>) msg));
            handlers.put(
                    CasualNWMessageType.DEQUEUE_REQUEST,
                    (ctx, msg) -> handleDequeue(ctx, (CasualNWMessage<CasualDequeueRequestMessage>) msg));
            return handlers;
        }

        @Override
        public void channelRead0(ChannelHandlerContext ctx, CasualNWMessage<?> msg) {
            CasualNWMessageType type = msg.getType();
            if (LOG.isDebugEnabled()) {
                LOG.debug(
                        "[CASUAL-SERVER-INBOUND] Received frame type={} correlationId={} from={}",
                        sanitizeLog(type),
                        sanitizeLog(msg.getCorrelationId()),
                        sanitizeLog(ctx.channel().remoteAddress()));
            }
            BiConsumer<ChannelHandlerContext, CasualNWMessage<?>> handler =
                    type != null ? frameHandlers.get(type) : null;
            if (handler != null) {
                handler.accept(ctx, msg);
                return;
            }
            LOG.error(
                    "[CASUAL-SERVER-UNSUPPORTED] Unhandled Casual message type [{}] (correlationId={}) from [{}]. Closing channel immediately to fail fast and prevent client hang.",
                    sanitizeLog(type),
                    sanitizeLog(msg.getCorrelationId()),
                    sanitizeLog(ctx.channel().remoteAddress()));
            ctx.close();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.error(
                    "[CASUAL-SERVER-ERROR] Netty channel error from [{}]: {}",
                    sanitizeLog(ctx.channel().remoteAddress()),
                    sanitizeLog(cause != null ? cause.getMessage() : null),
                    cause);
            ctx.close();
        }

        private ProtocolVersion resolveProtocolVersion(String operation) {
            try {
                ProtocolVersion version = protocolHolder.get();
                return version != null ? version : ProtocolVersion.VERSION_1_0;
            } catch (CasualProtocolException e) {
                LOG.debug(
                        "Protocol version not yet available on {}: {}",
                        sanitizeLog(operation),
                        sanitizeLog(e.getMessage()));
                return ProtocolVersion.VERSION_1_0;
            }
        }

        private void handleDomainConnect(
                ChannelHandlerContext ctx, CasualNWMessage<CasualDomainConnectRequestMessage> msg) {
            CasualDomainConnectRequestMessage req = msg.getMessage();
            long matchedVersion = ProtocolMatcher.match(req.getProtocols());
            ProtocolVersion negotiated = ProtocolVersion.unmarshall(matchedVersion);
            try {
                protocolHolder.accept(negotiated);
            } catch (CasualProtocolException e) {
                LOG.debug("Protocol version already accepted: {}", sanitizeLog(e.getMessage()));
            }

            if (LOG.isInfoEnabled()) {
                LOG.info(
                        "[CASUAL-SERVER-CONNECT] Client from [{}] requested protocols {} -> negotiated version: {}",
                        sanitizeLog(ctx.channel().remoteAddress()),
                        sanitizeLog(req.getProtocols()),
                        sanitizeLog(negotiated));
            }

            CasualDomainConnectReplyMessage reply = CasualDomainConnectReplyMessage.createBuilder()
                    .withExecution(req.getExecution())
                    .withDomainId(domainId)
                    .withDomainName(domainName)
                    .withProtocolVersion(matchedVersion)
                    .build();

            ctx.writeAndFlush(CasualNWMessageImpl.of(msg.getCorrelationId(), reply));
        }

        private void handleDomainDiscovery(
                ChannelHandlerContext ctx, CasualNWMessage<CasualDomainDiscoveryRequestMessage> msg) {
            CasualDomainDiscoveryRequestMessage req = msg.getMessage();
            ProtocolVersion version = resolveProtocolVersion("discovery");
            CasualDomainDiscoveryReplyMessage reply =
                    CasualDomainDiscoveryReplyMessage.of(req.getExecution(), domainId, domainName, version);

            List<Service> services =
                    discoveryHandler != null ? discoveryHandler.discover(req) : Collections.emptyList();
            reply.setServices(services);

            List<Queue> queues = queueDiscoveryHandler != null
                    ? queueDiscoveryHandler.discover(req.getQueueNames(), version)
                    : Collections.emptyList();
            reply.setQueues(queues);

            ctx.writeAndFlush(CasualNWMessageImpl.of(msg.getCorrelationId(), reply));
        }

        private void dispatch(ChannelHandlerContext ctx, Runnable task) {
            ExecutorService executor =
                    state.get() instanceof ServerState.Running running ? running.requestExecutor() : null;
            if (executor == null || executor.isShutdown()) {
                runSafely(ctx, task);
                return;
            }
            executor.execute(() -> runSafely(ctx, task));
        }

        private void runSafely(ChannelHandlerContext ctx, Runnable task) {
            try {
                task.run();
            } catch (Throwable t) {
                LOG.error(
                        "[CASUAL-SERVER-WORKER-ERROR] Unhandled error processing Casual request from [{}]: {}",
                        sanitizeLog(ctx.channel().remoteAddress()),
                        sanitizeLog(t.getMessage()),
                        t);
                ctx.close();
            }
        }

        private static String sanitizeLog(Object value) {
            return value == null ? "" : String.valueOf(value).replace('\r', ' ').replace('\n', ' ');
        }

        private void handleEnqueue(ChannelHandlerContext ctx, CasualNWMessage<CasualEnqueueRequestMessage> msg) {
            if (queueHandler == null) {
                LOG.error(
                        "[CASUAL-SERVER-QUEUE] Enqueue request received but no QueueHandler registered. Closing connection.");
                ctx.close();
                return;
            }
            dispatch(ctx, () -> {
                ProtocolVersion version = resolveProtocolVersion("enqueue");
                CasualEnqueueReplyMessage reply = queueHandler.enqueue(msg.getMessage(), version);
                ctx.writeAndFlush(CasualNWMessageImpl.of(msg.getCorrelationId(), reply));
            });
        }

        private void handleDequeue(ChannelHandlerContext ctx, CasualNWMessage<CasualDequeueRequestMessage> msg) {
            if (queueHandler == null) {
                LOG.error(
                        "[CASUAL-SERVER-QUEUE] Dequeue request received but no QueueHandler registered. Closing connection.");
                ctx.close();
                return;
            }
            dispatch(ctx, () -> {
                ProtocolVersion version = resolveProtocolVersion("dequeue");
                CasualDequeueReplyMessage reply = queueHandler.dequeue(msg.getMessage(), version);
                ctx.writeAndFlush(CasualNWMessageImpl.of(msg.getCorrelationId(), reply));
            });
        }

        private void handleServiceCall(
                ChannelHandlerContext ctx, CasualNWMessage<CasualServiceCallRequestMessage> msg) {
            CasualServiceCallRequestMessage req = msg.getMessage();
            CasualServiceCallReplyMessage reply =
                    serviceHandler.handle(req, ctx.channel().remoteAddress());
            if (CasualProtocolConfig.safeXatmiFlags(req).isSet(AtmiFlags.TPNOREPLY)) {
                // TPNOREPLY is fire-and-forget on the wire: never send a SERVICE_CALL_REPLY back.
                return;
            }
            ProtocolVersion connVersion = resolveProtocolVersion("service call");
            CasualServiceCallReplyMessage normalized = normalizeReplyForVersion(reply, req, connVersion);
            ctx.writeAndFlush(CasualNWMessageImpl.of(msg.getCorrelationId(), normalized));
        }

        private CasualServiceCallReplyMessage normalizeReplyForVersion(
                CasualServiceCallReplyMessage reply, CasualServiceCallRequestMessage req, ProtocolVersion connVersion) {
            if (reply.getType() == expectedReplyType(connVersion)) {
                return reply;
            }
            CasualServiceCallReplyMessage.Builder builder = CasualServiceCallReplyMessage.createBuilder()
                    .setProtocolVersion(connVersion)
                    .setExecution(reply.getExecution())
                    .setError(reply.getError())
                    .setUserSuppliedError(reply.getUserDefinedCode())
                    .setTransactionState(reply.getTransactionState())
                    .setServiceBuffer(reply.getServiceBuffer());
            if (connVersion.isLessThan(ProtocolVersion.VERSION_1_3)) {
                builder.setXid(resolveLegacyReplyXid(reply, req));
            }
            return builder.build();
        }

        private CasualNWMessageType expectedReplyType(ProtocolVersion connVersion) {
            if (connVersion.isGreaterThanOrEqualTo(ProtocolVersion.VERSION_1_5)) {
                return CasualNWMessageType.SERVICE_CALL_REPLY_V_1_5;
            }
            if (connVersion.isGreaterThanOrEqualTo(ProtocolVersion.VERSION_1_3)) {
                return CasualNWMessageType.SERVICE_CALL_REPLY_V_1_3;
            }
            return CasualNWMessageType.SERVICE_CALL_REPLY;
        }

        private Xid resolveLegacyReplyXid(CasualServiceCallReplyMessage reply, CasualServiceCallRequestMessage req) {
            Xid replyXid = reply.getType() == CasualNWMessageType.SERVICE_CALL_REPLY ? reply.getXid() : null;
            if (replyXid != null) {
                return replyXid;
            }
            Xid reqXid = req != null ? req.getXid() : null;
            return reqXid != null ? reqXid : XID.NULL_XID;
        }

        private void handlePrepare(
                ChannelHandlerContext ctx, CasualNWMessage<CasualTransactionResourcePrepareRequestMessage> msg) {
            CasualTransactionResourcePrepareRequestMessage req = msg.getMessage();
            CasualTransactionResourcePrepareReplyMessage reply = transactionHandler != null
                    ? transactionHandler.prepare(req)
                    : CasualTransactionResourcePrepareReplyMessage.of(
                            req.getExecution(), req.getXid(), req.getResourceId(), XAReturnCode.XA_OK);
            ctx.writeAndFlush(CasualNWMessageImpl.of(msg.getCorrelationId(), reply));
        }

        private void handleCommit(
                ChannelHandlerContext ctx, CasualNWMessage<CasualTransactionResourceCommitRequestMessage> msg) {
            CasualTransactionResourceCommitRequestMessage req = msg.getMessage();
            CasualTransactionResourceCommitReplyMessage reply = transactionHandler != null
                    ? transactionHandler.commit(req)
                    : CasualTransactionResourceCommitReplyMessage.of(
                            req.getExecution(), req.getXid(), req.getResourceId(), XAReturnCode.XA_OK);
            ctx.writeAndFlush(CasualNWMessageImpl.of(msg.getCorrelationId(), reply));
        }

        private void handleRollback(
                ChannelHandlerContext ctx, CasualNWMessage<CasualTransactionResourceRollbackRequestMessage> msg) {
            CasualTransactionResourceRollbackRequestMessage req = msg.getMessage();
            CasualTransactionResourceRollbackReplyMessage reply = transactionHandler != null
                    ? transactionHandler.rollback(req)
                    : CasualTransactionResourceRollbackReplyMessage.of(
                            req.getExecution(), req.getXid(), req.getResourceId(), XAReturnCode.XA_OK);
            ctx.writeAndFlush(CasualNWMessageImpl.of(msg.getCorrelationId(), reply));
        }
    }
}
