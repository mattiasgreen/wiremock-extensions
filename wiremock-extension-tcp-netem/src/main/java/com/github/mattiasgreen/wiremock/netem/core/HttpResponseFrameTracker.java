package com.github.mattiasgreen.wiremock.netem.core;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Pure HTTP/1.x downstream response frame tracker and header inspection helpers.
 * Tracks Content-Length and chunked transfer completion without I/O or mutable state.
 */
public final class HttpResponseFrameTracker {

    private HttpResponseFrameTracker() {}

    public record FrameState(long remainingBytes, boolean chunked, boolean complete) {
        public static final FrameState INITIAL = new FrameState(-1, false, false);
    }

    public static FrameState advance(FrameState current, byte[] buffer, int length) {
        long remaining = current.remainingBytes();
        boolean chunked = current.chunked();

        if (isHttpResponseStart(buffer, length)) {
            FrameState started = startResponseFrame(buffer, length);
            remaining = started.remainingBytes();
            chunked = started.chunked();
        } else if (remaining > 0) {
            remaining -= length;
        }

        boolean complete =
                (remaining <= 0 && remaining != -1) || (chunked && endsWithChunkedTerminator(buffer, length));
        return complete ? new FrameState(-1, false, true) : new FrameState(remaining, chunked, false);
    }

    private static FrameState startResponseFrame(byte[] buffer, int length) {
        long contentLength = parseContentLength(buffer, length);
        int headerEnd = findHeaderEnd(buffer, length);
        if (contentLength >= 0 && headerEnd != -1) {
            long totalExpected = (headerEnd + 4L) + contentLength;
            return new FrameState(totalExpected - length, false, false);
        }
        if (isChunkedResponse(buffer, length)) {
            return new FrameState(-1, true, false);
        }
        return FrameState.INITIAL;
    }

    public static boolean isNewHttpRequest(byte[] buffer, int length) {
        if (length < 3) {
            return false;
        }
        String prefix = new String(buffer, 0, Math.min(length, 10), StandardCharsets.US_ASCII);
        return prefix.startsWith("GET ")
                || prefix.startsWith("POST ")
                || prefix.startsWith("PUT ")
                || prefix.startsWith("DELETE ")
                || prefix.startsWith("PATCH ")
                || prefix.startsWith("HEAD ")
                || prefix.startsWith("OPTIONS ");
    }

    public static boolean isHttpResponseStart(byte[] buffer, int length) {
        if (length < 8) {
            return false;
        }
        String prefix = new String(buffer, 0, Math.min(length, 12), StandardCharsets.US_ASCII);
        return prefix.startsWith("HTTP/1.0 ") || prefix.startsWith("HTTP/1.1 ");
    }

    public static int findHeaderEnd(byte[] buffer, int length) {
        for (int i = 0; i <= length - 4; i++) {
            if (buffer[i] == '\r' && buffer[i + 1] == '\n' && buffer[i + 2] == '\r' && buffer[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    public static long parseContentLength(byte[] buffer, int length) {
        int inspectLen = Math.min(length, 4096);
        String text = new String(buffer, 0, inspectLen, StandardCharsets.US_ASCII);
        int idx = text.toLowerCase(Locale.ROOT).indexOf("content-length:");
        if (idx == -1) {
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
        int end = text.indexOf('\r', start);
        if (end == -1) {
            end = text.indexOf('\n', start);
        }
        return end == -1 ? text.length() : end;
    }

    public static boolean isChunkedResponse(byte[] buffer, int length) {
        int inspectLen = Math.min(length, 4096);
        String text = new String(buffer, 0, inspectLen, StandardCharsets.US_ASCII);
        return text.toLowerCase(Locale.ROOT).contains("transfer-encoding: chunked");
    }

    public static boolean endsWithChunkedTerminator(byte[] buffer, int length) {
        if (length < 5) {
            return false;
        }
        String text = new String(buffer, Math.max(0, length - 16), Math.min(length, 16), StandardCharsets.US_ASCII);
        return text.contains("0\r\n\r\n");
    }
}
