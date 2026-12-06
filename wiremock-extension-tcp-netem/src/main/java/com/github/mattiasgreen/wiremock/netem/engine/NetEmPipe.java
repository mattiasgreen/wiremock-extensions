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
        try (InputStream in = sourceSocket.getInputStream();
                OutputStream out = destinationSocket.getOutputStream()) {

            notifyConnectionOpen();
            ByteConsumer terminalWriter = (buf, off, len) -> {
                out.write(buf, off, len);
                out.flush();
            };

            pumpStream(in, terminalWriter);
            notifyEofAndShutdown(terminalWriter);
        } catch (SocketException ignored) {
            // Expected when client disconnects or reset_peer was injected
        } catch (IOException ignored) {
            // Expected on network interruptions or socket closure
        } finally {
            finalizePipe();
        }
    }

    private void notifyConnectionOpen() throws IOException {
        for (NetEmImpairment impairment : impairmentsSupplier.get()) {
            impairment.onConnectionOpen(context, direction);
        }
    }

    private void pumpStream(InputStream in, ByteConsumer terminalWriter) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        FrameState frameState = FrameState.INITIAL;
        int bytesRead;

        while ((bytesRead = in.read(buffer)) != -1) {
            ensureTransactionStarted(buffer, bytesRead);
            List<NetEmImpairment> activeImpairments = new ArrayList<>(impairmentsSupplier.get());
            scanStreamPatterns(activeImpairments, buffer, bytesRead);
            buildPipelineChain(activeImpairments, terminalWriter).accept(buffer, 0, bytesRead);
            frameState = recordStreamProgress(buffer, bytesRead, frameState);
        }
    }

    private void ensureTransactionStarted(byte[] buffer, int bytesRead) {
        if (direction == NetEmStreamDirection.UPSTREAM) {
            if (!context.isTransactionActive() || HttpResponseFrameTracker.isNewHttpRequest(buffer, bytesRead)) {
                if (journal != null && context.isTransactionActive()) {
                    context.completeTransaction(journal, "NORMAL_HTTP_RESPONSE");
                }
                context.startTransaction();
            }
            return;
        }
        if (!context.isTransactionActive()) {
            context.startTransaction();
        }
    }

    private void scanStreamPatterns(List<NetEmImpairment> activeImpairments, byte[] buffer, int bytesRead) {
        for (NetEmImpairment impairment : activeImpairments) {
            scanSingleImpairmentPattern(impairment.getConfig(), buffer, bytesRead);
        }
    }

    private void scanSingleImpairmentPattern(NetEmToxicConfig cfg, byte[] buffer, int bytesRead) {
        String pat = cfg.getPattern();
        if (pat == null || pat.isBlank() || context.hasMatchedToxic(cfg.getName())) {
            return;
        }
        ByteStreamMatcher.StreamScanner scanner = context.getOrCreateScanner(cfg.getName(), pat, cfg.getPatternType());
        if (scanner.update(buffer, 0, bytesRead)) {
            context.markPatternMatched(cfg.getName(), pat);
        }
    }

    private ByteConsumer buildPipelineChain(List<NetEmImpairment> activeImpairments, ByteConsumer terminalWriter) {
        ByteConsumer chain = terminalWriter;
        for (int i = activeImpairments.size() - 1; i >= 0; i--) {
            NetEmImpairment impairment = activeImpairments.get(i);
            ByteConsumer next = chain;
            chain = (b, off, len) -> impairment.intercept(b, off, len, context, direction, next);
        }
        return chain;
    }

    private FrameState recordStreamProgress(byte[] buffer, int bytesRead, FrameState frameState) {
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
        if (nextState.complete() && context.isTransactionActive()) {
            context.completeTransaction(journal, "NORMAL_HTTP_RESPONSE");
            return FrameState.INITIAL;
        }
        return nextState;
    }

    private void notifyEofAndShutdown(ByteConsumer terminalWriter) throws IOException {
        for (NetEmImpairment impairment : impairmentsSupplier.get()) {
            impairment.onEof(context, direction, terminalWriter);
        }
        try {
            if (!destinationSocket.isOutputShutdown()) {
                destinationSocket.shutdownOutput();
            }
        } catch (IOException ignored) {
            // Ignore if socket was already reset or closed
        }
    }

    private void finalizePipe() {
        if (journal != null && context.isTransactionActive()) {
            context.completeTransaction(journal, context.getTerminationReason());
        }
        closeQuietly(destinationSocket);
        closeQuietly(sourceSocket);
    }

    static boolean isNewHttpRequest(byte[] buffer, int length) {
        return HttpResponseFrameTracker.isNewHttpRequest(buffer, length);
    }

    static boolean isHttpResponseStart(byte[] buffer, int length) {
        return HttpResponseFrameTracker.isHttpResponseStart(buffer, length);
    }

    static int findHeaderEnd(byte[] buffer, int length) {
        return HttpResponseFrameTracker.findHeaderEnd(buffer, length);
    }

    static long parseContentLength(byte[] buffer, int length) {
        return HttpResponseFrameTracker.parseContentLength(buffer, length);
    }

    static boolean isChunkedResponse(byte[] buffer, int length) {
        return HttpResponseFrameTracker.isChunkedResponse(buffer, length);
    }

    static boolean endsWithChunkedTerminator(byte[] buffer, int length) {
        return HttpResponseFrameTracker.endsWithChunkedTerminator(buffer, length);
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
