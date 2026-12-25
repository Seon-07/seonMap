package com.seonmap;

import com.seonmap.net.RespWriter;
import com.seonmap.store.Bytes;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 응답을 String, Long, List, null 로 바꿔 주는 테스트용 클라이언트. 오류는 "-" 로 시작하는 문자열. */
final class RawClient implements AutoCloseable {

    private final Socket socket;
    private final InputStream in;

    RawClient(int port) throws IOException {
        socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(5000);
        in = new BufferedInputStream(socket.getInputStream());
    }

    Object call(String... args) throws IOException {
        send(args);
        return read();
    }

    void send(String... args) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        encode(buffer, args);
        sendRaw(buffer.toByteArray());
    }

    /** 여러 명령을 모아 sendRaw 로 한꺼번에 보낼 때 쓴다. */
    static void encode(ByteArrayOutputStream buffer, String... args) throws IOException {
        RespWriter.command(buffer, Arrays.stream(args).map(Bytes::of).toArray(Bytes[]::new));
    }

    void sendRaw(byte[] data) throws IOException {
        socket.getOutputStream().write(data);
    }

    /** 보내는 쪽만 닫는다. 응답은 계속 읽을 수 있다. */
    void finishSending() throws IOException {
        socket.shutdownOutput();
    }

    void skip(long bytes) throws IOException {
        in.skipNBytes(bytes);
    }

    Object read() throws IOException {
        String line = line();
        String rest = line.substring(1);
        return switch (line.charAt(0)) {
            case '+', ',' -> rest;
            case '-' -> line;
            case ':' -> Long.parseLong(rest);
            case '_' -> null;
            case '$' -> rest.equals("-1") ? null : bulk(Integer.parseInt(rest));
            case '*', '>', '~' -> rest.equals("-1") ? null : items(Integer.parseInt(rest));
            case '%' -> items(Integer.parseInt(rest) * 2);
            default -> throw new IOException("unexpected " + line);
        };
    }

    private String bulk(int length) throws IOException {
        String text = new String(in.readNBytes(length), StandardCharsets.UTF_8);
        line();
        return text;
    }

    private List<Object> items(int count) throws IOException {
        List<Object> items = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            items.add(read());
        }
        return items;
    }

    private String line() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != '\r') {
            if (b < 0) {
                throw new EOFException();
            }
            line.write(b);
        }
        in.read();
        return line.toString(StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
