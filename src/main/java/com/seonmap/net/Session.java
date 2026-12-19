package com.seonmap.net;

import com.seonmap.engine.Client;
import com.seonmap.engine.Engine;
import com.seonmap.engine.Reply;
import com.seonmap.store.Bytes;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.net.Socket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 연결 하나. 평소에는 읽는 스레드가 응답도 쓴다.
 * 구독을 시작하면 그때부터 모든 출력은 대기열을 거쳐 전용 스레드 하나가 쓴다.
 */
final class Session extends Client implements Runnable {

    private record Outgoing(Object reply, int protocol) {
    }

    private static final System.Logger LOGGER = System.getLogger("com.seonmap");
    private static final int AUTH_TIMEOUT_MS = 10_000;
    private static final int MAX_WAITING = 10_000;

    private final Engine engine;
    private final Socket socket;
    private final RespReader reader;
    private final OutputStream out;
    private final Runnable onClose;
    private volatile BlockingQueue<Outgoing> waiting;
    private volatile Thread pusher;

    Session(long id, Engine engine, Socket socket, Runnable onClose) throws IOException {
        super(id);
        this.engine = engine;
        this.socket = socket;
        this.onClose = onClose;
        this.reader = new RespReader(socket.getInputStream());
        this.out = new BufferedOutputStream(socket.getOutputStream(), 16 * 1024);
        this.authenticated = !engine.passwordRequired();
    }

    @Override
    public void run() {
        try {
            serve();
        } catch (RespReader.ProtocolException e) {
            fail("ERR Protocol error: " + e.getMessage());
        } catch (IOException e) {
            LOGGER.log(Level.DEBUG, "연결이 끊겼습니다: " + id, e);
        } finally {
            close();
            engine.disconnect(this);
            onClose.run();
        }
    }

    private void serve() throws IOException {
        while (!closing) {
            reader.restrict(!authenticated);
            socket.setSoTimeout(authenticated ? 0 : AUTH_TIMEOUT_MS);
            Bytes[] args = reader.read();
            if (args == null) {
                return;
            }
            if (args.length == 0) {
                continue;
            }
            Object reply = engine.execute(this, args);
            if (reply != Reply.NONE) {
                send(reply);
            }
            // 한꺼번에 보낸 명령이 더 남았으면 응답을 모아서 보낸다
            if (waiting == null && (closing || !reader.hasBuffered())) {
                out.flush();
            }
        }
    }

    private void send(Object reply) throws IOException {
        if (waiting == null) {
            RespWriter.write(out, reply, protocol);
        } else {
            enqueue(reply);
        }
    }

    /** 첫 호출은 항상 이 연결의 구독 명령에서 오므로 읽는 스레드가 전용 스레드를 만든다. */
    @Override
    protected void push(Object message) {
        if (waiting == null) {
            waiting = new LinkedBlockingQueue<>(MAX_WAITING);
            pusher = Thread.ofVirtual().name("seonmap-push-" + id).start(this::drain);
        }
        enqueue(message);
    }

    private void enqueue(Object message) {
        if (!waiting.offer(new Outgoing(message, protocol))) {
            LOGGER.log(Level.WARNING, "구독 메시지를 제때 받지 않는 연결을 끊습니다: " + id);
            close();
        }
    }

    private void drain() {
        try {
            while (true) {
                Outgoing next = waiting.take();
                RespWriter.write(out, next.reply(), next.protocol());
                if (waiting.isEmpty()) {
                    out.flush();
                }
            }
        } catch (IOException | InterruptedException e) {
            close();
        }
    }

    private void fail(String message) {
        try {
            if (waiting == null) {
                RespWriter.write(out, new Reply.Failure(message), protocol);
                out.flush();
            }
        } catch (IOException ignored) {
            // 어차피 끊을 연결
        }
    }

    void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // 이미 닫힌 소켓
        }
        Thread thread = pusher;
        if (thread != null) {
            thread.interrupt();
        }
    }
}
