package com.github.mattiasgreen.wiremock.netem.engine;

import com.github.mattiasgreen.wiremock.netem.core.HttpResponseFrameTracker;
import com.github.mattiasgreen.wiremock.netem.core.HttpResponseFrameTracker.FrameState;
import com.github.mattiasgreen.wiremock.netem.impairments.ByteConsumer;
import com.github.mattiasgreen.wiremock.netem.impairments.NetEmContext;
import com.github.mattiasgreen.wiremock.netem.impairments.NetEmImpairment;
import com.github.mattiasgreen.wiremock.netem.journal.NetEmCircularJournal;
import com.github.mattiasgreen.wiremock.netem.matcher.ByteStreamMatcher;
import com.github.mattiasgreen.wiremock.netem.model.NetEmStreamDirection;
import com.github.mattiasgreen.wiremock.netem.model.NetEmToxicConfig;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

public class NetEmPipe implements Runnable {

    private static final int BUFFER_SIZE = 8192;

    private final Socket sourceSocket;
    private final Socket destinationSocket;
    private final NetEmStreamDirection direction;
    private final NetEmContext context;
    private final Supplier<Collection<NetEmImpairment>> impairmentsSupplier;
    private final NetEmCircularJournal journal;

    public NetEmPipe(
            Socket sourceSocket,
            Socket destinationSocket,
            NetEmStreamDirection direction,
            NetEmContext context,
            Supplier<Collection<NetEmImpairment>> impairmentsSupplier,
            NetEmCircularJournal journal) {
        this.sourceSocket = Objects.requireNonNull(sourceSocket, "sourceSocket must not be null");
        this.destinationSocket = Objects.requireNonNull(destinationSocket, "destinationSocket must not be null");
        this.direction = Objects.requireNonNull(direction, "direction must not be null");
        this.context = Objects.requireNonNull(context, "context must not be null");
        this.impairmentsSupplier = Objects.requireNonNull(impairmentsSupplier, "impairmentsSupplier must not be null");
        this.journal = journal;
    }

    public NetEmPipe(
            Socket sourceSocket,
            Socket destinationSocket,
            NetEmStreamDirection direction,
            NetEmContext context,
            Supplier<Collection<NetEmImpairment>> impairmentsSupplier) {
        this(sourceSocket, destinationSocket, direction, context, impairmentsSupplier, null);
    }

    public NetEmPipe(
            Socket sourceSocket,
            Socket destinationSocket,
            NetEmStreamDirection direction,
            NetEmContext context,
            List<NetEmImpairment> impairments) {
        this(
                sourceSocket,
                destinationSocket,
                direction,
                context,
                () -> impairments != null ? impairments : List.of(),
                null);
    }

    @Override
    public void run() {
        FrameState frameState = HttpResponseFrameTracker.initial();

        try (InputStream in = sourceSocket.getInputStream();
                OutputStream out = destinationSocket.getOutputStream()) {

            notifyOpen();

            byte[] buffer = new byte[BUFFER_SIZE];
            ByteConsumer terminalWriter = (buf, off, len) -> {
                out.write(buf, off, len);
                out.flush();
            };

            int bytesRead;
            while ((bytesRead = in.read(buffer)) != -1) {
                ensureTransactionStarted(buffer, bytesRead);
                List<NetEmImpairment> activeImpairments = new ArrayList<>(impairmentsSupplier.get());
                scanStreamPatterns(activeImpairments, buffer, bytesRead);
                buildPipeline(activeImpairments, terminalWriter).accept(buffer, 0, bytesRead);
                frameState = recordChunkProgress(buffer, bytesRead, frameState);
            }

            notifyEof(terminalWriter);
            shutdownOutputQuietly();

        } catch (SocketException ignored) {
            // Expected when client disconnects or reset_peer was injected
        } catch (IOException ignored) {
            // Expected on network interruptions or socket closure
        } finally {
            if (journal != null && context.isTransactionActive()) {
                context.completeTransaction(journal, context.getTerminationReason());
            }
            closeQuietly(destinationSocket);
            closeQuietly(sourceSocket);
        }
    }

    private void notifyOpen() throws IOException {
        for (NetEmImpairment impairment : impairmentsSupplier.get()) {
            impairment.onConnectionOpen(context, direction);
        }
    }

    private void ensureTransactionStarted(byte[] buffer, int bytesRead) {
        if (direction == NetEmStreamDirection.UPSTREAM) {
            if (!context.isTransactionActive() || HttpResponseFrameTracker.isNewHttpRequest(buffer, bytesRead)) {
                if (journal != null && context.isTransactionActive()) {
                    context.completeTransaction(journal, NetEmContext.TerminationReason.NORMAL_HTTP_RESPONSE);
                }
                context.startTransaction();
            }
        } else if (!context.isTransactionActive()) {
            context.startTransaction();
        }
    }

    private void scanStreamPatterns(List<NetEmImpairment> activeImpairments, byte[] buffer, int bytesRead) {
        for (NetEmImpairment impairment : activeImpairments) {
            NetEmToxicConfig cfg = impairment.getConfig();
            if (cfg.getStreamPattern() instanceof NetEmToxicConfig.StreamPattern.Any) {
                continue;
            }
            if (context.hasMatchedToxic(cfg.getName())) {
                continue;
            }
            String pat = cfg.getPattern();
            ByteStreamMatcher.StreamScanner scanner =
                    context.getOrCreateScanner(cfg.getName(), pat, cfg.getPatternType());
            if (scanner.update(buffer, 0, bytesRead)) {
                context.markPatternMatched(cfg.getName(), pat);
            }
        }
    }

    private ByteConsumer buildPipeline(List<NetEmImpairment> activeImpairments, ByteConsumer terminalWriter) {
        ByteConsumer chain = terminalWriter;
        for (int i = activeImpairments.size() - 1; i >= 0; i--) {
            NetEmImpairment impairment = activeImpairments.get(i);
            ByteConsumer next = chain;
            chain = (b, off, len) -> impairment.intercept(b, off, len, context, direction, next);
        }
        return chain;
    }

    private FrameState recordChunkProgress(byte[] buffer, int bytesRead, FrameState frameState) {
        if (direction == NetEmStreamDirection.UPSTREAM) {
            context.recordUpstreamBytes(buffer, 0, bytesRead);
            context.addBytesUpstream(bytesRead);
            return frameState;
        }
        context.addBytesDownstream(bytesRead);
        if (journal == null) {
            return frameState;
        }
        FrameState nextState = HttpResponseFrameTracker.advance(frameState, buffer, bytesRead);
        if (nextState instanceof FrameState.Complete && context.isTransactionActive()) {
            context.completeTransaction(journal, NetEmContext.TerminationReason.NORMAL_HTTP_RESPONSE);
            return HttpResponseFrameTracker.initial();
        }
        return nextState;
    }

    private void notifyEof(ByteConsumer terminalWriter) throws IOException {
        for (NetEmImpairment impairment : impairmentsSupplier.get()) {
            impairment.onEof(context, direction, terminalWriter);
        }
    }

    private void shutdownOutputQuietly() {
        try {
            if (!destinationSocket.isOutputShutdown()) {
                destinationSocket.shutdownOutput();
            }
        } catch (IOException ignored) {
            // Ignore if socket was already reset or closed
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException ignored) {
            // Quiet close
        }
    }
}
