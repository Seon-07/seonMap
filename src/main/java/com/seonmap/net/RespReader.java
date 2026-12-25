package com.seonmap.net;

import com.seonmap.store.Bytes;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** 클라이언트 명령(벌크 문자열 배열) 해석. 저장 파일도 같은 형식이라 복구할 때도 쓴다. */
public final class RespReader {

    public static final class ProtocolException extends IOException {
        public ProtocolException(String message) {
            super(message);
        }
    }

    public static final int MAX_BULK = 512 * 1024 * 1024;
    private static final int MAX_ARGS = 1024 * 1024;

    private static final class Buffer extends BufferedInputStream {
        Buffer(InputStream in) {
            super(in, 16 * 1024);
        }

        int remaining() {
            return count - pos;
        }
    }

    private final Buffer in;
    private int maxBulk = MAX_BULK;
    private int maxArgs = MAX_ARGS;

    public RespReader(InputStream in) {
        this.in = new Buffer(in);
    }

    /** 인증 전에는 큰 요청으로 메모리를 쓰지 못하게 줄인다. */
    public void restrict(boolean restricted) {
        maxBulk = restricted ? 16 * 1024 : MAX_BULK;
        maxArgs = restricted ? 10 : MAX_ARGS;
    }

    /** available 은 시스템 호출이라 읽어 둔 것이 없을 때만 부른다. */
    public boolean hasBuffered() throws IOException {
        return in.remaining() > 0 || in.available() > 0;
    }

    /** 입력에서 미리 읽었지만 아직 해석하지 않은 바이트 수. */
    public int buffered() {
        return in.remaining();
    }

    /** 다음 명령. 명령 경계에서 입력이 끝나면 null, 중간에 끊기면 EOFException. 빈 명령은 길이 0 배열. */
    public Bytes[] read() throws IOException {
        int type = in.read();
        if (type < 0) {
            return null;
        }
        if (type != '*') {
            throw new ProtocolException("expected '*', got byte " + type);
        }
        int count = readLength("multibulk");
        if (count > maxArgs) {
            throw new ProtocolException("invalid multibulk length");
        }
        List<Bytes> args = new ArrayList<>(Math.min(count, 64));
        for (int i = 0; i < count; i++) {
            int marker = readByte();
            if (marker != '$') {
                throw new ProtocolException("expected '$', got byte " + marker);
            }
            int length = readLength("bulk");
            if (length > maxBulk) {
                throw new ProtocolException("invalid bulk length");
            }
            byte[] data = in.readNBytes(length);
            if (data.length < length) {
                throw new EOFException();
            }
            if (readByte() != '\r' || readByte() != '\n') {
                throw new ProtocolException("bulk string is not terminated by CRLF");
            }
            args.add(new Bytes(data));
        }
        return args.toArray(new Bytes[0]);
    }

    private int readLength(String what) throws IOException {
        long value = 0;
        int digits = 0;
        while (true) {
            int b = readByte();
            if (b == '\r') {
                if (readByte() != '\n' || digits == 0) {
                    throw new ProtocolException("invalid " + what + " length");
                }
                return (int) value;
            }
            if (b < '0' || b > '9' || ++digits > 9) {
                throw new ProtocolException("invalid " + what + " length");
            }
            value = value * 10 + (b - '0');
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new EOFException();
        }
        return b;
    }
}
