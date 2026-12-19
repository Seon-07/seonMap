package com.seonmap.net;

import com.seonmap.engine.Numbers;
import com.seonmap.engine.Reply;
import com.seonmap.store.Bytes;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;

/** 응답 객체를 RESP2 또는 RESP3 로 쓴다. */
public final class RespWriter {

    private static final byte[] CRLF = {'\r', '\n'};

    private RespWriter() {
    }

    public static void write(OutputStream out, Object reply, int protocol) throws IOException {
        boolean resp3 = protocol == 3;
        switch (reply) {
            case null -> line(out, resp3 ? "_" : "$-1");
            case Bytes b -> bulk(out, b.array());
            case String s -> bulk(out, s.getBytes(StandardCharsets.UTF_8));
            case Long n -> line(out, ":" + n);
            case Integer n -> line(out, ":" + n);
            case Double d when resp3 -> line(out, "," + Numbers.format(d));
            case Double d -> bulk(out, Numbers.format(d).getBytes(StandardCharsets.UTF_8));
            case Reply.Simple s -> line(out, "+" + s.text());
            case Reply.Failure f -> line(out, "-" + f.message().replace('\r', ' ').replace('\n', ' '));
            case Reply.NullArray ignored -> line(out, resp3 ? "_" : "*-1");
            case Reply.Pairs p -> {
                line(out, resp3 ? "%" + p.flat().size() / 2 : "*" + p.flat().size());
                all(out, p.flat(), protocol);
            }
            case Reply.Members m -> {
                line(out, (resp3 ? "~" : "*") + m.items().size());
                all(out, m.items(), protocol);
            }
            case Reply.Push p -> {
                line(out, (resp3 ? ">" : "*") + p.items().size());
                all(out, p.items(), protocol);
            }
            case Collection<?> c -> {
                line(out, "*" + c.size());
                all(out, c, protocol);
            }
            default -> throw new IllegalStateException("unsupported reply type " + reply.getClass());
        }
    }

    public static void command(OutputStream out, Bytes... args) throws IOException {
        line(out, "*" + args.length);
        for (Bytes arg : args) {
            bulk(out, arg.array());
        }
    }

    private static void all(OutputStream out, Collection<?> items, int protocol) throws IOException {
        for (Object item : items) {
            write(out, item, protocol);
        }
    }

    private static void bulk(OutputStream out, byte[] data) throws IOException {
        line(out, "$" + data.length);
        out.write(data);
        out.write(CRLF);
    }

    private static void line(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.write(CRLF);
    }
}
