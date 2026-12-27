package com.github.mattiasgreen.wiremock.async.kafka;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.apache.kafka.common.compress.Compression;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.message.ApiVersionsResponseData;
import org.apache.kafka.common.protocol.ApiKeys;
import org.apache.kafka.common.protocol.ApiMessage;
import org.apache.kafka.common.protocol.ByteBufferAccessor;
import org.apache.kafka.common.protocol.MessageUtil;
import org.apache.kafka.common.record.MemoryRecords;
import org.apache.kafka.common.record.MemoryRecordsBuilder;
import org.apache.kafka.common.record.RecordBatch;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.requests.RequestHeader;
import org.apache.kafka.common.requests.ResponseHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thin Netty ChannelHandler that decodes Kafka wire protocol frames and delegates all topic-log
 * and consumer-group state to a shared {@link KafkaTopicLogCoordinator}.
 */
public class KafkaWireCodec extends ByteToMessageDecoder {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaWireCodec.class);
    private static final int MAX_FRAME_BYTES = 64 * 1024 * 1024;
    private static final int BATCH_HEADER_OVERHEAD = 128;
    private static final int PER_RECORD_OVERHEAD = 64;
    private static final int PER_HEADER_OVERHEAD = 12;

    @FunctionalInterface
    interface FrameHandler {
        ApiMessage handle(ByteBufferAccessor accessor, short version);
    }

    private record EncodedRecord(
            long offset, long timestamp, byte[] keyBytes, byte[] valueBytes, Header[] headers, int estimatedBytes) {}

    private final KafkaTopicLogCoordinator coordinator;
    private final Map<ApiKeys, FrameHandler> handlers;

    public KafkaWireCodec(int port, Consumer<KafkaProduceRecord> recordConsumer) {
        this(port, new KafkaTopicLogCoordinator(), recordConsumer);
    }

    public KafkaWireCodec(int port, KafkaTopicLogCoordinator coordinator, Consumer<KafkaProduceRecord> recordConsumer) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        Consumer<KafkaProduceRecord> safeConsumer = Objects.requireNonNullElse(recordConsumer, r -> {});
        KafkaWireHandlers wireHandlers = new KafkaWireHandlers(port, this.coordinator, safeConsumer);
        this.handlers = wireHandlers.buildDispatchTable();
    }

    public void stageRecord(KafkaProduceRecord record) {
        coordinator.stage(record);
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        while (in.readableBytes() >= 4) {
            in.markReaderIndex();
            int messageLength = in.readInt();
            if (messageLength < 0 || messageLength > MAX_FRAME_BYTES) {
                ctx.close();
                return;
            }
            if (in.readableBytes() < messageLength) {
                in.resetReaderIndex();
                return;
            }
            byte[] frameBytes = new byte[messageLength];
            in.readSlice(messageLength).readBytes(frameBytes);
            processFrame(ctx, ByteBuffer.wrap(frameBytes));
        }
    }

    private void processFrame(ChannelHandlerContext ctx, ByteBuffer buffer) {
        RequestHeader header = RequestHeader.parse(buffer);
        ByteBufferAccessor accessor = new ByteBufferAccessor(buffer);
        FrameHandler handler = handlers.get(header.apiKey());
        if (handler != null) {
            sendResponse(ctx, header, handler.handle(accessor, header.apiVersion()));
            return;
        }
        LOG.debug("[KAFKA-CODEC] Unhandled apiKeyId={} version={}", header.apiKey().id, header.apiVersion());
        sendResponse(ctx, header, new ApiVersionsResponseData().setErrorCode((short) 35));
    }

    private void sendResponse(ChannelHandlerContext ctx, RequestHeader header, ApiMessage message) {
        short headerVersion = header.apiKey() == ApiKeys.API_VERSIONS
                ? 0
                : header.apiKey().responseHeaderVersion(header.apiVersion());
        ResponseHeader responseHeader = new ResponseHeader(header.correlationId(), headerVersion);
        ByteBuffer headerBytes = MessageUtil.toByteBuffer(responseHeader.data(), headerVersion);
        ByteBuffer bodyBytes = MessageUtil.toByteBuffer(message, header.apiVersion());

        int totalLen = headerBytes.remaining() + bodyBytes.remaining();
        ByteBuf out = ctx.alloc().buffer(totalLen + 4);
        out.writeInt(totalLen);
        out.writeBytes(headerBytes);
        out.writeBytes(bodyBytes);
        ctx.writeAndFlush(out);
    }

    static MemoryRecords buildMemoryRecords(List<KafkaProduceRecord> records) {
        long baseOffset = records.get(0).offset();
        List<EncodedRecord> encoded = new ArrayList<>(records.size());
        int totalCapacity = BATCH_HEADER_OVERHEAD;
        for (KafkaProduceRecord r : records) {
            EncodedRecord item = encodeRecord(r);
            encoded.add(item);
            totalCapacity += item.estimatedBytes();
        }
        try (MemoryRecordsBuilder builder = MemoryRecords.builder(
                ByteBuffer.allocate(totalCapacity),
                RecordBatch.CURRENT_MAGIC_VALUE,
                Compression.NONE,
                TimestampType.CREATE_TIME,
                baseOffset)) {
            for (EncodedRecord item : encoded) {
                builder.appendWithOffset(
                        item.offset(), item.timestamp(), item.keyBytes(), item.valueBytes(), item.headers());
            }
            return builder.build();
        }
    }

    private static EncodedRecord encodeRecord(KafkaProduceRecord r) {
        byte[] keyBytes = r.key().getBytes(StandardCharsets.UTF_8);
        byte[] valBytes = r.value().getBytes(StandardCharsets.UTF_8);
        Map<String, String> rawHeaders = r.headers();
        Header[] headers = new Header[rawHeaders.size()];
        int headerBytesTotal = 0;
        int idx = 0;
        for (Map.Entry<String, String> h : rawHeaders.entrySet()) {
            byte[] hKeyBytes = h.getKey().getBytes(StandardCharsets.UTF_8);
            byte[] hValBytes = h.getValue() != null ? h.getValue().getBytes(StandardCharsets.UTF_8) : new byte[0];
            headers[idx++] = new RecordHeader(h.getKey(), hValBytes);
            headerBytesTotal += PER_HEADER_OVERHEAD + hKeyBytes.length + hValBytes.length;
        }
        int estimated = PER_RECORD_OVERHEAD + keyBytes.length + valBytes.length + headerBytesTotal;
        return new EncodedRecord(r.offset(), r.timestamp(), keyBytes, valBytes, headers, estimated);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        String remote = sanitizeLog(String.valueOf(ctx.channel().remoteAddress()));
        LOG.error("[KAFKA-CODEC] Frame error from {}: {}", remote, sanitizeLog(cause.getMessage()));
        ctx.close();
    }

    static String sanitizeLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }
}
