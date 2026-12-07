package com.github.mattiasgreen.wiremock.netem.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.mattiasgreen.wiremock.netem.core.HttpResponseFrameTracker.FrameState;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class HttpResponseFrameTrackerTest {

    @Test
    @DisplayName("Single-chunk Content-Length response transitions directly to Complete")
    void shouldCompleteSingleChunkContentLengthResponse() {
        byte[] resp = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello".getBytes(StandardCharsets.US_ASCII);
        FrameState next = HttpResponseFrameTracker.advance(HttpResponseFrameTracker.initial(), resp, resp.length);
        assertThat(next).isInstanceOf(FrameState.Complete.class);
    }

    @Test
    @DisplayName("Multi-chunk Content-Length response tracks remaining bytes until Complete")
    void shouldTrackMultiChunkContentLengthResponse() {
        byte[] chunk1 = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n1234".getBytes(StandardCharsets.US_ASCII);
        byte[] chunk2 = "567".getBytes(StandardCharsets.US_ASCII);
        byte[] chunk3 = "890".getBytes(StandardCharsets.US_ASCII);

        FrameState s1 = HttpResponseFrameTracker.advance(HttpResponseFrameTracker.initial(), chunk1, chunk1.length);
        assertThat(s1).isEqualTo(new FrameState.ContentLength(6));

        FrameState s2 = HttpResponseFrameTracker.advance(s1, chunk2, chunk2.length);
        assertThat(s2).isEqualTo(new FrameState.ContentLength(3));

        FrameState s3 = HttpResponseFrameTracker.advance(s2, chunk3, chunk3.length);
        assertThat(s3).isInstanceOf(FrameState.Complete.class);
    }

    @Test
    @DisplayName("Chunked response stays Chunked until 0\\r\\n\\r\\n terminator arrives")
    void shouldTrackChunkedResponse() {
        byte[] chunk1 = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n"
                .getBytes(StandardCharsets.US_ASCII);
        byte[] chunk2 = "0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

        FrameState s1 = HttpResponseFrameTracker.advance(HttpResponseFrameTracker.initial(), chunk1, chunk1.length);
        assertThat(s1).isInstanceOf(FrameState.Chunked.class);

        FrameState s2 = HttpResponseFrameTracker.advance(s1, chunk2, chunk2.length);
        assertThat(s2).isInstanceOf(FrameState.Complete.class);
    }

    @Test
    @DisplayName("Single-chunk chunked response completes immediately")
    void shouldCompleteSingleChunkChunkedResponse() {
        byte[] resp =
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        FrameState next = HttpResponseFrameTracker.advance(HttpResponseFrameTracker.initial(), resp, resp.length);
        assertThat(next).isInstanceOf(FrameState.Complete.class);
    }

    @Test
    @DisplayName("Non-HTTP payload stays in Initial")
    void shouldStayInitialForNonHttpTraffic() {
        byte[] raw = "raw-tcp-payload".getBytes(StandardCharsets.US_ASCII);
        FrameState next = HttpResponseFrameTracker.advance(HttpResponseFrameTracker.initial(), raw, raw.length);
        assertThat(next).isInstanceOf(FrameState.Initial.class);
    }

    @Test
    @DisplayName("Rejects negative remainingBytes in FrameState.ContentLength")
    void shouldRejectNegativeRemainingBytes() {
        assertThatThrownBy(() -> new FrameState.ContentLength(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Detects HTTP request method prefixes")
    void shouldDetectHttpRequests() {
        byte[] get = "GET /api HTTP/1.1\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] post = "POST /items HTTP/1.1\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] raw = "HELLO WORLD".getBytes(StandardCharsets.US_ASCII);

        assertThat(HttpResponseFrameTracker.isNewHttpRequest(get, get.length)).isTrue();
        assertThat(HttpResponseFrameTracker.isNewHttpRequest(post, post.length)).isTrue();
        assertThat(HttpResponseFrameTracker.isNewHttpRequest(raw, raw.length)).isFalse();
    }
}
