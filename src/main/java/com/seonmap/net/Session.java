package com.seonmap.net;

import com.seonmap.engine.Client;
import com.seonmap.engine.Engine;
import com.seonmap.engine.Reply;
import com.seonmap.store.Bytes;

import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.net.Socket;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * 연결 하나. 명령을 하나씩 주고받을 때는 읽는 스레드가 응답도 바로 쓴다.
 * 한꺼번에 온 명령의 응답과 구독 메시지는 대기열을 거쳐 전용 스레드가 쓴다. 상대가 응답을 읽지 않고
 * 계속 보내기만 할 때 읽는 스레드까지 쓰기에 묶이면 서로 기다리며 멈추기 때문이다.
 * 하나씩 온 명령의 큰 응답은 읽는 스레드가 바로 쓰므로, 상대가 읽지 않으면 그 연결은 멈춘다.
 * out 은 한 번에 한 스레드만 만져야 한다. 읽는 스레드는 구독한 적이 없고 pending 이 0 일 때만 쓴다.
 */
final class Session extends Client implements Runnable {

    private record Outgoing(Object reply, int protocol, long cost) {
    }

    private static final System.Logger LOGGER = System.getLogger("com.seonmap");
    private static final int AUTH_TIMEOUT_MS = 10_000;
    private static final long MAX_PUSHES = 32L * 1024 * 1024;
    /** 모든 연결의 합계에 대한 한도. 넘으면 share 보다 많이 쌓은 연결은 기다리고, 그중 오래 멈춘 연결은 끊긴다. */
    static final long MAX_QUEUED = Runtime.getRuntime().maxMemory() / 4;
    private static final long STALL_LIMIT = TimeUnit.SECONDS.toNanos(30);
    private static final long ROOM_CHECK = TimeUnit.MILLISECONDS.toNanos(1);
    /** JDK 가 소켓에 한 번에 넘기는 크기와 같아 쓰기 횟수가 늘지 않는다. */
    private static final int CHUNK = 128 * 1024;
    /** 대기열 노드와 Outgoing 을 합친 크기. */
    private static final long ITEM_COST = 128;
    private static final Outgoing END = new Outgoing(Reply.NONE, 0, 0);

    private final Engine engine;
    private final Socket socket;
    private final RespReader reader;
    private final OutputStream out;
    private final AtomicLong queued;
    /** 합계가 한도를 넘어도 이 연결이 쌓을 수 있는 양. */
    private final long share;
    private final Runnable onClose;
    private final BlockingQueue<Outgoing> waiting = new LinkedBlockingQueue<>();
    /** 대기열에 넣기 전에 더하고 다 보낸 뒤에 뺀다. 그래서 0 이면 flush 까지 끝난 것이다. */
    private final AtomicLong pending = new AtomicLong();
    /** pending 가운데 구독 메시지의 몫. 밀린 응답 때문에 구독 메시지가 한도에 걸리지 않게 따로 센다. */
    private final AtomicLong pushes = new AtomicLong();
    /** 마지막으로 소켓에 썼거나 빈 대기열에 처음 넣은 시각. 정리 스레드가 옛 시각을 보지 않게 pending 보다 먼저 바꾼다. */
    private volatile long lastSent;
    /** 끝낼 때 상대가 이만큼 아무것도 받지 않으면 포기한다. 테스트에서 줄일 수 있게 상수로 두지 않는다. */
    private long finishLimit = TimeUnit.SECONDS.toNanos(10);
    private boolean subscribed;
    private volatile Thread pusher;

    Session(long id, Engine engine, Socket socket, AtomicLong queued, long share, Runnable onClose) throws IOException {
        super(id);
        this.engine = engine;
        this.socket = socket;
        this.queued = queued;
        this.share = share;
        this.onClose = onClose;
        this.reader = new RespReader(socket.getInputStream());
        this.out = new BufferedOutputStream(timed(socket.getOutputStream()), 16 * 1024);
        this.authenticated = !engine.passwordRequired();
    }

    /** 큰 응답은 나눠 쓰며 조각마다 시각을 남긴다. 느려도 읽고 있는 상대를 멈춘 상대와 구별하기 위해서다. */
    private OutputStream timed(OutputStream raw) {
        return new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] data, int offset, int length) throws IOException {
                int end = offset + length;
                for (int from = offset; from < end; from += CHUNK) {
                    raw.write(data, from, Math.min(CHUNK, end - from));
                    lastSent = System.nanoTime();
                }
            }
        };
    }

    @Override
    public void run() {
        try {
            try {
                serve();
            } catch (EOFException ignored) {
                // 마지막 명령이 잘린 채 끝났다. 앞 명령의 응답은 마저 보낸다
            } catch (RespReader.ProtocolException e) {
                send(new Reply.Failure("ERR Protocol error: " + e.getMessage()), true);
            }
            finish();
        } catch (IOException e) {
            LOGGER.log(Level.DEBUG, "연결이 끊겼습니다: " + id, e);
        } finally {
            try {
                close();
                engine.disconnect(this);
            } finally {
                try {
                    onClose.run();
                } finally {
                    releaseQueued();
                }
            }
        }
    }

    /** 보내지 못한 몫을 합계에서 뺀다. 남기면 서버를 다시 켤 때까지 모든 연결의 한도가 그만큼 줄어든다. */
    private void releaseQueued() {
        Thread thread = pusher;
        while (thread != null && thread.isAlive()) { // 살아 있으면 같은 몫을 또 뺄 수 있다
            try {
                thread.join();
            } catch (InterruptedException ignored) {
                // 곧 끝날 스레드이므로 다시 기다린다
            }
        }
        queued.addAndGet(-pending.get());
    }

    private void serve() throws IOException {
        boolean batched = false; // 앞 명령과 한꺼번에 왔는지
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
            boolean more = reader.hasBuffered();
            if (reply != Reply.NONE) {
                send(reply, !batched && !more);
            }
            batched = more;
        }
    }

    private void send(Object reply, boolean alone) throws IOException {
        // 비밀번호를 모르는 상대가 메모리를 채우지 못하게 인증 전에는 쌓지 않는다
        if ((alone || !authenticated) && !subscribed && pending.get() == 0) {
            RespWriter.write(out, reply, protocol);
            out.flush();
        } else {
            awaitRoom();
            enqueue(reply, cost(reply));
        }
    }

    /** 응답이 너무 많이 쌓였으면 줄어들 때까지 다음 명령을 읽지 않는다. */
    private void awaitRoom() {
        while (queued.get() > MAX_QUEUED && pending.get() > share && !socket.isClosed()) {
            LockSupport.parkNanos(ROOM_CHECK);
        }
    }

    /** 명령을 다 보내고 읽지 않는 연결은 awaitRoom 에 오지 않으므로 정리 스레드가 부른다. */
    void closeIfStalled() {
        if (pending.get() > share && System.nanoTime() - lastSent > STALL_LIMIT && !socket.isClosed()) {
            LOGGER.log(Level.WARNING, "응답을 읽지 않는 연결을 끊습니다: " + id);
            close();
        }
    }

    /** 엔진 락 안에서 불리므로 기다리지 않는다. 첫 호출은 항상 이 연결의 구독 명령에서 오므로 읽는 스레드가 한다. */
    @Override
    protected void push(Object message) {
        if (socket.isClosed()) {
            return;
        }
        subscribed = true;
        long cost = cost(message);
        long before = pushes.get();
        if (before > 0 && before + cost > MAX_PUSHES) {
            LOGGER.log(Level.WARNING, "구독 메시지를 제때 받지 않는 연결을 끊습니다: " + id);
            close();
            return;
        }
        pushes.addAndGet(cost);
        enqueue(message, cost);
    }

    /** 저장된 값을 참조하는 응답도 크기로 센다. 그 값을 지우거나 덮어쓰면 대기열만 붙들고 있게 된다. */
    private static long cost(Object reply) {
        return switch (reply) {
            case Bytes bytes -> ITEM_COST + bytes.length();
            case String text -> ITEM_COST + text.length();
            case Reply.Failure failure -> ITEM_COST + failure.message().length();
            case Reply.Pairs pairs -> cost(pairs.flat());
            case Reply.Members members -> cost(members.items());
            case Reply.Push push -> cost(push.items());
            case Collection<?> items -> {
                long cost = ITEM_COST;
                for (Object item : items) {
                    cost += cost(item);
                }
                yield cost;
            }
            case null, default -> ITEM_COST;
        };
    }

    private void enqueue(Object message, long cost) {
        if (pusher == null) {
            startPusher();
        }
        if (pending.get() == 0) {
            lastSent = System.nanoTime();
        }
        pending.addAndGet(cost);
        queued.addAndGet(cost);
        waiting.add(new Outgoing(message, protocol, cost));
    }

    /** Acceptor 와 같은 이유로 가상 스레드를 쓰지 않는다. */
    private void startPusher() {
        try {
            pusher = Thread.ofPlatform().daemon().name("seonmap-push-" + id).start(this::drain);
        } catch (Throwable e) {
            close(); // 열어 두면 다음 구독 메시지를 보내는 쪽에서 또 실패한다
            throw e;
        }
    }

    private void drain() {
        try {
            for (Outgoing next = waiting.take(); next != END; next = waiting.take()) {
                RespWriter.write(out, next.reply(), next.protocol());
                if (waiting.isEmpty()) {
                    out.flush();
                }
                if (next.reply() instanceof Reply.Push) {
                    pushes.addAndGet(-next.cost());
                }
                queued.addAndGet(-next.cost());
                pending.addAndGet(-next.cost());
            }
            out.flush();
        } catch (IOException | InterruptedException ignored) {
            // 끊긴 연결
        } finally {
            close();
        }
    }

    /** 대기열에 남은 응답을 다 보낼 때까지 기다린다. 오래 걸려도 상대가 받고 있으면 끊지 않는다. */
    private void finish() {
        if (pusher == null) {
            return;
        }
        engine.disconnect(this); // 구독 메시지가 더 들어오지 않게 한다
        waiting.add(END);
        long started = System.nanoTime();
        long left = finishLimit;
        try {
            while (left > 0 && !pusher.join(Duration.ofNanos(left))) {
                long now = System.nanoTime();
                left = finishLimit - Math.min(now - started, now - lastSent);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
