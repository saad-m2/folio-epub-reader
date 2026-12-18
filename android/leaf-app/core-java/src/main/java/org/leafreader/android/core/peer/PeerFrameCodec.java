package org.leafreader.android.core.peer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

public final class PeerFrameCodec {
    public enum ErrorCode {
        EMPTY_FRAME,
        FRAME_TOO_LARGE,
        TRUNCATED_FRAME,
        INVALID_UTF8
    }

    public static final class FrameException extends Exception {
        private static final long serialVersionUID = 1L;
        private final ErrorCode code;

        public FrameException(ErrorCode code, String message) {
            super(message);
            this.code = code;
        }

        public ErrorCode code() {
            return code;
        }
    }

    private PeerFrameCodec() {
    }

    public static byte[] encodeUtf8Frame(String jsonPayload, int maxFrameBytes) throws FrameException {
        if (jsonPayload == null) {
            throw new FrameException(ErrorCode.EMPTY_FRAME, "Payload is null");
        }
        byte[] body = jsonPayload.getBytes(StandardCharsets.UTF_8);
        if (body.length == 0) {
            throw new FrameException(ErrorCode.EMPTY_FRAME, "Empty frame payload");
        }
        if (body.length > maxFrameBytes) {
            throw new FrameException(
                ErrorCode.FRAME_TOO_LARGE,
                "Frame size " + body.length + " exceeds limit " + maxFrameBytes
            );
        }
        byte[] frame = new byte[4 + body.length];
        frame[0] = (byte) ((body.length >>> 24) & 0xFF);
        frame[1] = (byte) ((body.length >>> 16) & 0xFF);
        frame[2] = (byte) ((body.length >>> 8) & 0xFF);
        frame[3] = (byte) (body.length & 0xFF);
        System.arraycopy(body, 0, frame, 4, body.length);
        return frame;
    }

    public static int parseLengthHeader(byte[] header, int maxFrameBytes) throws FrameException {
        if (header == null || header.length != 4) {
            throw new FrameException(ErrorCode.TRUNCATED_FRAME, "Frame header must be 4 bytes");
        }
        long length = ((header[0] & 0xFFL) << 24)
            | ((header[1] & 0xFFL) << 16)
            | ((header[2] & 0xFFL) << 8)
            | (header[3] & 0xFFL);
        if (length == 0L) {
            throw new FrameException(ErrorCode.EMPTY_FRAME, "Frame length is zero");
        }
        if (length > maxFrameBytes) {
            throw new FrameException(
                ErrorCode.FRAME_TOO_LARGE,
                "Frame length " + length + " exceeds limit " + maxFrameBytes
            );
        }
        return (int) length;
    }

    public static String decodeUtf8Payload(byte[] body, int maxFrameBytes) throws FrameException {
        if (body == null || body.length == 0) {
            throw new FrameException(ErrorCode.EMPTY_FRAME, "Empty payload");
        }
        if (body.length > maxFrameBytes) {
            throw new FrameException(ErrorCode.FRAME_TOO_LARGE, "Payload exceeds max frame bytes");
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer decoded = decoder.decode(ByteBuffer.wrap(body));
            return decoded.toString();
        } catch (CharacterCodingException ex) {
            throw new FrameException(ErrorCode.INVALID_UTF8, "Frame contains invalid UTF-8");
        }
    }

    public static String decodeUtf8Frame(byte[] frame, int maxFrameBytes) throws FrameException {
        if (frame == null || frame.length < 4) {
            throw new FrameException(ErrorCode.TRUNCATED_FRAME, "Frame shorter than 4-byte header");
        }
        byte[] header = new byte[4];
        System.arraycopy(frame, 0, header, 0, 4);
        int length = parseLengthHeader(header, maxFrameBytes);
        if (frame.length != 4 + length) {
            throw new FrameException(
                ErrorCode.TRUNCATED_FRAME,
                "Expected " + (4 + length) + " bytes, got " + frame.length
            );
        }
        byte[] body = new byte[length];
        System.arraycopy(frame, 4, body, 0, length);
        return decodeUtf8Payload(body, maxFrameBytes);
    }

    public static String readUtf8Frame(InputStream input, int maxFrameBytes) throws IOException, FrameException {
        byte[] header = readExact(input, 4);
        int length = parseLengthHeader(header, maxFrameBytes);
        byte[] body = readExact(input, length);
        return decodeUtf8Payload(body, maxFrameBytes);
    }

    private static byte[] readExact(InputStream input, int count) throws IOException, FrameException {
        byte[] buf = new byte[count];
        int offset = 0;
        while (offset < count) {
            int read = input.read(buf, offset, count - offset);
            if (read < 0) {
                throw new FrameException(ErrorCode.TRUNCATED_FRAME, "Unexpected EOF after " + offset + " bytes");
            }
            offset += read;
        }
        return buf;
    }
}
