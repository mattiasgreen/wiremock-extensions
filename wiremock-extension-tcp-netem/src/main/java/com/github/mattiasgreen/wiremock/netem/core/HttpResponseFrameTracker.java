package com.github.mattiasgreen.wiremock.netem.core;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure state machine tracking HTTP/1.x downstream response framing across TCP chunks.
 */
public final class HttpResponseFrameTracker {

    private static final List<String> HTTP_REQUEST_PREFIXES =
            List.of("GET ", "POST ", "PUT ", "DELETE ", "PATCH ", "HEAD ", "OPTIONS ");

    private static final FrameState INITIAL = new FrameState.Initial();
    private static final FrameState CHUNKED = new FrameState.Chunked();
    private static final FrameState COMPLETE = new FrameState.Complete();

    /**
     * Algebraic state of an in-flight HTTP response frame.
     */
    public sealed interface FrameState {
        record Initial() implements FrameState {}

        record ContentLength(long remainingBytes) implements FrameState {
            public ContentLength {
                if (remainingBytes < 0) {
                    throw new IllegalArgumentException("remainingBytes must be >= 0, got: " + remainingBytes);
                }
            }
        }

        record Chunked() implements FrameState {}

        record Complete() implements FrameState {}
    }

    private HttpResponseFrameTracker() {}

    public static FrameState initial() {
        return INITIAL;
    }

    /**
     * Pure transition function advancing {@code current} upon observing a downstream TCP chunk.
     */
    public static FrameState advance(FrameState current, byte[] buffer, int length) {
        Objects.requireNonNull(current, "current must not be null");
        Objects.requireNonNull(buffer, "buffer must not be null");
        if (length <= 0) {
            return current;
        }
        if (isHttpResponseStart(buffer, length)) {
            return startResponse(buffer, length);
        }
        return switch (current) {
            case FrameState.Initial ignored -> current;
            case FrameState.Complete ignored -> INITIAL;
            case FrameState.ContentLength contentLength -> {
                long next = contentLength.remainingBytes() - length;
                yield next <= 0 ? COMPLETE : new FrameState.ContentLength(next);
            }
            case FrameState.Chunked ignored -> endsWithChunkedTerminator(buffer, length) ? COMPLETE : current;
        };
    }

    private static FrameState startResponse(byte[] buffer, int length) {
        long contentLength = parseContentLength(buffer, length);
        int headerEnd = findHeaderEnd(buffer, length);
        if (contentLength >= 0 && headerEnd >= 0) {
            long totalExpected = (headerEnd + 4L) + contentLength;
            long remaining = totalExpected - length;
            return remaining <= 0 ? COMPLETE : new FrameState.ContentLength(remaining);
        }
        if (isChunkedResponse(buffer, length)) {
            return endsWithChunkedTerminator(buffer, length) ? COMPLETE : CHUNKED;
        }
        return INITIAL;
    }

    public static boolean isNewHttpRequest(byte[] buffer, int length) {
        Objects.requireNonNull(buffer, "buffer must not be null");
        if (length < 3) {
            return false;
        }
        String prefix = new String(buffer, 0, Math.min(length, 10), StandardCharsets.US_ASCII);
        for (String methodPrefix : HTTP_REQUEST_PREFIXES) {
            if (prefix.startsWith(methodPrefix)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isHttpResponseStart(byte[] buffer, int length) {
        Objects.requireNonNull(buffer, "buffer must not be null");
        if (length < 8) {
            return false;
        }
        String prefix = new String(buffer, 0, Math.min(length, 12), StandardCharsets.US_ASCII);
        return prefix.startsWith("HTTP/1.0 ") || prefix.startsWith("HTTP/1.1 ");
    }

    static int findHeaderEnd(byte[] buffer, int length) {
        for (int i = 0; i <= length - 4; i++) {
            if (isCrLfCrLf(buffer, i)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isCrLfCrLf(byte[] buffer, int offset) {
        return buffer[offset] == '\r'
                && buffer[offset + 1] == '\n'
                && buffer[offset + 2] == '\r'
                && buffer[offset + 3] == '\n';
    }

    static long parseContentLength(byte[] buffer, int length) {
        int inspectLen = Math.min(length, 4096);
        String text = new String(buffer, 0, inspectLen, StandardCharsets.US_ASCII);
        int idx = text.toLowerCase(Locale.ROOT).indexOf("content-length:");
        if (idx < 0) {
            return -1;
        }
        int start = idx + "content-length:".length();
        int end = findLineEnd(text, start);
        try {
            return Long.parseLong(text.substring(start, end).trim());
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static int findLineEnd(String text, int start) {
        int cr = text.indexOf('\r', start);
        if (cr >= 0) {
            return cr;
        }
        int lf = text.indexOf('\n', start);
        return lf >= 0 ? lf : text.length();
    }

    static boolean isChunkedResponse(byte[] buffer, int length) {
        int inspectLen = Math.min(length, 4096);
        String text = new String(buffer, 0, inspectLen, StandardCharsets.US_ASCII);
        return text.toLowerCase(Locale.ROOT).contains("transfer-encoding: chunked");
    }

    static boolean endsWithChunkedTerminator(byte[] buffer, int length) {
        if (length < 5) {
            return false;
        }
        int start = Math.max(0, length - 16);
        String text = new String(buffer, start, length - start, StandardCharsets.US_ASCII);
        return text.contains("0\r\n\r\n");
    }
}
