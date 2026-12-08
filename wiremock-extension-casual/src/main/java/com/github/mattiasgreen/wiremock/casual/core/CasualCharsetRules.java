package com.github.mattiasgreen.wiremock.casual.core;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;

/**
 * Pure charset resolution and payload encoding detection rules (XML prolog and UTF-8 validation).
 */
public final class CasualCharsetRules {

    private CasualCharsetRules() {}

    /**
     * Resolves a {@link Charset} from an explicit charset name or HTTP Content-Type header value,
     * defaulting to {@link StandardCharsets#UTF_8} when unspecified or unsupported.
     */
    public static Charset resolveCharset(String charsetOrContentType) {
        String raw = extractCharsetToken(charsetOrContentType.trim());
        if (raw.isEmpty()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(raw);
        } catch (IllegalArgumentException ignored) {
            return StandardCharsets.UTF_8;
        }
    }

    /**
     * Detects the character set of raw payload bytes by inspecting XML prologs and validating
     * UTF-8 byte sequences, falling back to {@code ISO-8859-1} for non-UTF-8 single-byte payloads.
     */
    public static Charset detectCharset(byte[] bytes) {
        if (bytes.length == 0) {
            return StandardCharsets.UTF_8;
        }
        Optional<Charset> xmlCharset = detectXmlPrologCharset(bytes);
        if (xmlCharset.isPresent()) {
            return xmlCharset.get();
        }
        return isDecodableUtf8(bytes) ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
    }

    /**
     * Guesses whether raw bytes are valid UTF-8 (including UTF-8 BOM) or fall back to ISO-8859-1.
     */
    public static Charset guessCharset(byte[] bytes, Charset defaultCharset) {
        if (bytes.length == 0) {
            return defaultCharset;
        }
        if (hasUtf8Bom(bytes)) {
            return StandardCharsets.UTF_8;
        }
        return isValidUtf8Sequence(bytes) ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
    }

    private static String extractCharsetToken(String raw) {
        if (raw.isEmpty()) {
            return "";
        }
        String candidate = raw;
        int idx = candidate.toLowerCase(Locale.ROOT).indexOf("charset=");
        if (idx >= 0) {
            candidate = candidate.substring(idx + "charset=".length()).trim();
            int semi = candidate.indexOf(';');
            if (semi >= 0) {
                candidate = candidate.substring(0, semi).trim();
            }
        }
        return candidate.replace("\"", "").replace("'", "").trim();
    }

    private static boolean isDecodableUtf8(byte[] bytes) {
        try {
            StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return true;
        } catch (CharacterCodingException ignored) {
            return false;
        }
    }

    private static Optional<Charset> detectXmlPrologCharset(byte[] bytes) {
        int probeLen = Math.min(bytes.length, 256);
        String asciiProbe = new String(bytes, 0, probeLen, StandardCharsets.ISO_8859_1);
        int prologEnd = asciiProbe.indexOf("?>");
        if (!asciiProbe.startsWith("<?xml") || prologEnd <= 0) {
            return Optional.empty();
        }
        return extractXmlEncodingAttribute(asciiProbe.substring(0, prologEnd));
    }

    private static Optional<Charset> extractXmlEncodingAttribute(String prolog) {
        int encIdx = prolog.toLowerCase(Locale.ROOT).indexOf("encoding=");
        if (encIdx <= 0) {
            return Optional.empty();
        }
        String after = prolog.substring(encIdx + "encoding=".length()).trim();
        if (after.isEmpty()) {
            return Optional.empty();
        }
        char quote = after.charAt(0);
        if (quote != '"' && quote != '\'') {
            return Optional.empty();
        }
        int closeIdx = after.indexOf(quote, 1);
        return closeIdx > 1 ? Optional.of(resolveCharset(after.substring(1, closeIdx))) : Optional.empty();
    }

    private static boolean hasUtf8Bom(byte[] bytes) {
        return bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF;
    }

    private static boolean isValidUtf8Sequence(byte[] bytes) {
        int i = 0;
        while (i < bytes.length) {
            int step = utf8SequenceLength(bytes, i);
            if (step < 0) {
                return false;
            }
            i += step;
        }
        return true;
    }

    private static int utf8SequenceLength(byte[] bytes, int i) {
        int b = bytes[i] & 0xFF;
        if (b <= 0x7F) {
            return 1;
        }
        if (b >= 0xC2 && b <= 0xDF) {
            return hasContinuationBytes(bytes, i, 1) ? 2 : -1;
        }
        if (b >= 0xE0 && b <= 0xEF) {
            return isValidThreeByteUtf8(bytes, i, b) ? 3 : -1;
        }
        if (b >= 0xF0 && b <= 0xF4) {
            return hasContinuationBytes(bytes, i, 3) ? 4 : -1;
        }
        return -1;
    }

    private static boolean isValidThreeByteUtf8(byte[] bytes, int i, int leadByte) {
        if (!hasContinuationBytes(bytes, i, 2)) {
            return false;
        }
        return !(leadByte == 0xE0 && (bytes[i + 1] & 0xE0) == 0x80);
    }

    private static boolean hasContinuationBytes(byte[] bytes, int offset, int count) {
        if (offset + count >= bytes.length) {
            return false;
        }
        for (int k = 1; k <= count; k++) {
            if ((bytes[offset + k] & 0xC0) != 0x80) {
                return false;
            }
        }
        return true;
    }
}
